package dev.pi.cli.driver

import dev.pi.agent.AgentEventSink
import dev.pi.agent.AgentMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelCost
import dev.pi.ai.model.ModelInputModality
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Usage
import dev.pi.ai.model.clampThinkingLevel
import dev.pi.cli.config.CliEnvPolicy
import dev.pi.cli.config.CliEnvSanitizer
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.CliProtocolMode
import dev.pi.cli.config.SingleCliBackendConfig
import dev.pi.cli.normalize.CliEventAssembler
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.process.DefaultLineProcessFactory
import dev.pi.cli.process.DefaultOneShotCommandRunner
import dev.pi.cli.process.LineProcessFactory
import dev.pi.cli.process.LineProcessOptions
import dev.pi.cli.process.OneShotCommandRunner
import dev.pi.cli.process.createPrivateTempFile
import dev.pi.cli.process.deleteTempFileQuietly
import dev.pi.cli.process.isCliProcessSupported
import dev.pi.cli.process.resolveCliExecutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Google Antigravity CLI (`agy`) driver.
 *
 * Primary transport: `agy acp --stdio` via [AcpCliDriver] (`AUTO` keeps `--sandbox` enabled alongside
 * `--dangerously-skip-permissions`; only `YOLO` removes `--sandbox`).
 *
 * Fallback transport: `agy -p --input-format stream-json --output-format stream-json`.
 *
 * Also supports `agy login --status` authentication probing and dynamic `agy models` discovery.
 */
@OptIn(ExperimentalEncodingApi::class)
public class AgyCliDriver(
    processPool: CliProcessPool,
    processFactory: LineProcessFactory = DefaultLineProcessFactory,
    private val commandRunner: OneShotCommandRunner = DefaultOneShotCommandRunner,
    executableResolver: (String, String?) -> String? = ::resolveCliExecutable,
    platformSupported: () -> Boolean = ::isCliProcessSupported,
    private val tempFileCreator: (String, String, ByteArray) -> String = ::createPrivateTempFile,
    private val tempFileDeleter: (String) -> Unit = ::deleteTempFileQuietly,
    clientVersion: String = "0.1.0-kmp",
    backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AcpCliDriver(
    providerId = KnownProvider.AGY_CLI,
    api = KnownApi.CLI_AGY,
    defaultCommand = "agy",
    defaultLaunchArgs = listOf("acp", "--stdio"),
    protocolLabel = "agy-acp",
    processPool = processPool,
    processFactory = processFactory,
    executableResolver = executableResolver,
    platformSupported = platformSupported,
    clientVersion = clientVersion,
    backgroundDispatcher = backgroundDispatcher,
    supportsSessionForkCapability = true,
) {

    override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus {
        if (!platformSupported()) {
            return CliProbeStatus(providerId, CliAvailabilityState.UNSUPPORTED_PLATFORM, detail = "Subprocess unsupported on this platform")
        }
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "agy"
        val exe = executableResolver(cmd, null)
            ?: return CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED, detail = "'$cmd' not found on PATH")
        awaitInFlightPrewarm()
        val warmStatus = processPool.tryWithIdleResource<AcpConnection, CliProbeStatus>(
            providerId = providerId,
            predicate = { _, conn ->
                conn.isAlive && (!conn.cachedDiscoveredModels.isNullOrEmpty() || conn.prewarmedSession != null || conn.liveSessions.isNotEmpty())
            },
            block = { conn ->
                CliProbeStatus(
                    providerId = providerId,
                    state = CliAvailabilityState.READY,
                    executablePath = exe,
                    version = conn.serverVersion,
                    protocol = "agy-acp",
                    detail = "Warm ACP pool ready",
                )
            },
        )
        if (warmStatus != null) return warmStatus
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val (ver, login) = coroutineScope {
            val verJob = async {
                try {
                    commandRunner.run(exe, listOf("--version"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            val loginJob = async {
                try {
                    commandRunner.run(exe, listOf("login", "--status"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            verJob.await() to loginJob.await()
        }
        val versionStr = ver?.stdout?.trim()?.ifBlank { ver.stderr.trim() }?.lines()?.firstOrNull()
        val detail = (login?.stdout.orEmpty() + " " + login?.stderr.orEmpty()).trim()
        return when {
            login == null -> CliProbeStatus(providerId, CliAvailabilityState.ERROR, exe, versionStr, "agy-acp", "Failed running agy login --status")
            login.exitCode == 0 -> CliProbeStatus(providerId, CliAvailabilityState.READY, exe, versionStr, "agy-acp", detail.ifBlank { "Signed in" })
            else -> CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, exe, versionStr, "agy-acp", detail.ifBlank { "Run `agy login`" })
        }
    }

    override fun parseModelsFromAcpSession(sessionPayload: JsonObject?): List<Model> {
        // Prefer `models.availableModels` when advertised by `agy acp --stdio`, because it carries
        // exact per-model effort variants (e.g. Claude `[low, medium, high]`, Neon `[low..xhigh]`,
        // Orchestrator `reasoning=false`), whereas `configOptions["thought_level"]` only reflects
        // the currently selected model and would otherwise bleed across unrelated models.
        val modelsObj = sessionPayload?.get("models") as? JsonObject
        val avail = modelsObj?.get("availableModels") as? JsonArray
        if (avail != null && avail.isNotEmpty()) {
            val rawEntries = ArrayList<Pair<String, String>>(avail.size)
            for (el in avail) {
                val obj = el as? JsonObject ?: continue
                val id = (obj.str("modelId") ?: obj.str("id") ?: obj.str("value"))?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val display = (obj.str("name") ?: obj.str("displayName"))?.trim()?.takeIf { it.isNotEmpty() } ?: id
                rawEntries += id to display
            }
            if (rawEntries.isNotEmpty()) {
                val currentId = modelsObj.str("currentModelId")
                    ?: AcpProtocol.parseConfigOptions(sessionPayload)["model"]?.currentValue
                return groupAgyModelEntries(rawEntries, currentId)
            }
        }
        val raw = AcpProtocol.parseDiscoveredModels(
            sessionPayload = sessionPayload,
            providerId = providerId,
            api = api,
            displaySuffix = "AGY CLI",
        )
        return raw.map { m ->
            val isClaude = m.id.startsWith("claude", ignoreCase = true)
            m.copy(
                contextWindow = if (isClaude) 200_000 else 1_048_576,
                maxTokens = if (isClaude) 64_000 else 65_536,
            )
        }
    }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "agy"
        val exe = executableResolver(cmd, null) ?: return emptyList()
        // If a background `prewarm()` is already bootstrapping `agy acp --stdio`, await it so
        // discovery borrows the warm pooled connection (0 extra spawns) instead of racing a ~2.1s
        // throwaway `agy models` subprocess.
        awaitInFlightPrewarm()
        val warmModels = processPool.tryWithIdleResource<AcpConnection, List<Model>>(
            providerId = providerId,
            block = { conn -> conn.cachedDiscoveredModels.orEmpty() },
        )?.takeIf { it.isNotEmpty() }
        if (warmModels != null) return warmModels
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val res = try {
            commandRunner.run(exe, listOf("models"), null, envPlan.overrideEnv, envPlan.removeKeys, 8_000L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return emptyList()
        }
        if (res.exitCode != 0) return emptyList()
        return parseAgyModelsOutput(res.stdout)
    }

    override fun buildAcpLaunchArgs(request: CliTurnRequest): List<String> = buildList {
        add("acp")
        add("--stdio")
        when (request.permissionPolicy) {
            CliPermissionPolicy.AUTO -> {
                add("--sandbox")
                add("--dangerously-skip-permissions")
            }
            CliPermissionPolicy.PLAN -> {
                add("--sandbox")
            }
            CliPermissionPolicy.YOLO -> {
                add("--dangerously-skip-permissions")
            }
            CliPermissionPolicy.ASK, CliPermissionPolicy.ACCEPT_EDITS -> {
                if (request.backendConfig.sandbox || !request.projectTrusted) {
                    add("--sandbox")
                }
            }
        }
        addAll(request.backendConfig.extraArgs)
    }

    override fun normalizeRequestedModelAndEffort(
        modelId: String?,
        requestedLevel: ThinkingLevel,
    ): Pair<String?, ThinkingLevel?> {
        if (modelId == null) return null to null
        return splitEffortSuffix(modelId)
    }

    override suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome {
        val forceStreamJson = request.backendConfig.protocol == CliProtocolMode.FALLBACK ||
            request.backendConfig.protocol == CliProtocolMode.STREAM_JSON
        if (forceStreamJson) {
            return executeStreamJsonFallback(request, emit)
        }
        return executeAcpTurn(
            request = request,
            emit = emit,
            onHandshakeFailure = if (request.backendConfig.protocol == CliProtocolMode.AUTO) {
                { executeStreamJsonFallback(request, emit) }
            } else {
                null
            },
        )
    }

    private suspend fun executeStreamJsonFallback(
        request: CliTurnRequest,
        emit: AgentEventSink,
    ): CliTurnOutcome {
        val tempFiles = mutableListOf<String>()
        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = "agy",
            emit = emit,
            toolResultGuard = request.toolResultGuard,
        )
        assembler.beginRun(request.initialPrompts)
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "agy"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val rawExplicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }
        val (explicitModel, suffixEffort) = if (rawExplicitModel != null) {
            splitEffortSuffix(rawExplicitModel)
        } else {
            null to null
        }
        val effectiveEffortLevel = suffixEffort
            ?: if (request.model.reasoning) clampThinkingLevel(request.model, request.thinkingLevel) else null
        val existingConv = request.existingBinding?.remoteSessionId?.takeIf { it.isNotBlank() }

        val args = buildList {
            add("--input-format")
            add("stream-json")
            add("--output-format")
            add("stream-json")
            add("--disable-slash-commands")
            if (explicitModel != null) {
                add("--model")
                add(explicitModel)
            }
            val shouldPassEffort = suffixEffort != null || request.thinkingLevel != ThinkingLevel.OFF
            if (shouldPassEffort && effectiveEffortLevel != null) {
                mapAgyEffort(effectiveEffortLevel)?.let { eff ->
                    add("--effort")
                    add(eff)
                }
            }
            val agyMode = when (request.permissionPolicy) {
                CliPermissionPolicy.PLAN -> "plan"
                CliPermissionPolicy.ASK, CliPermissionPolicy.ACCEPT_EDITS -> "accept-edits"
                CliPermissionPolicy.AUTO, CliPermissionPolicy.YOLO -> "auto"
            }
            add("--mode")
            add(agyMode)
            if (existingConv != null) {
                add("--conversation")
                add(existingConv)
            }
            if (request.permissionPolicy == CliPermissionPolicy.AUTO) {
                add("--sandbox")
                add("--dangerously-skip-permissions")
            } else if (request.permissionPolicy == CliPermissionPolicy.YOLO) {
                add("--dangerously-skip-permissions")
            } else if (request.permissionPolicy == CliPermissionPolicy.PLAN || request.backendConfig.sandbox || !request.projectTrusted) {
                add("--sandbox")
            }
            if (request.backendConfig.noServer) {
                add("--no-server")
            }
            addAll(request.backendConfig.extraArgs)
        }

        val imageNote = if (request.images.isNotEmpty()) {
            val paths = request.images.mapIndexed { idx, img ->
                val ext = when (img.mimeType.lowercase()) {
                    "image/jpeg", "image/jpg" -> ".jpg"
                    "image/webp" -> ".webp"
                    else -> ".png"
                }
                val p = tempFileCreator("pi-agy-img-$idx-", ext, Base64.decode(img.data))
                tempFiles += p
                p
            }
            "\n\n[Attached images saved at: ${paths.joinToString(", ")}]"
        } else {
            ""
        }

        val proc = processFactory.spawn(
            LineProcessOptions(
                command = cmd,
                args = args,
                cwd = request.cwd,
                env = envPlan.overrideEnv,
                removeEnvKeys = envPlan.removeKeys,
                debugLogSink = request.debugLogSink,
            ),
        )

        var convId: String? = existingConv
        var resolvedModel: String? = explicitModel
        var terminalStop = StopReason.STOP
        var terminalErr: String? = null
        val startedStepTools = HashSet<String>()
        val seenStepToolOutput = HashMap<String, String>()
        try {
            val promptBody = buildString {
                val sysParts = buildList {
                    request.explicitSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    request.appendSystemPrompt.map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
                }
                if (sysParts.isNotEmpty() && existingConv == null) {
                    append("<system_instructions>\n")
                    append(sysParts.joinToString("\n\n"))
                    append("\n</system_instructions>\n\n")
                }
                if (!request.contextPrefix.isNullOrBlank()) {
                    append(request.contextPrefix)
                    append("\n\n")
                }
                append(request.promptText)
                append(imageNote)
            }
            // agy 1.6.4 `--input-format stream-json` requires `{"event":"user","message":{"role":"user","content":"..."}}`.
            val userFrame = buildJsonObject {
                put("event", "user")
                put(
                    "message",
                    buildJsonObject {
                        put("role", "user")
                        put("content", promptBody)
                    },
                )
            }
            proc.writeLine(PiAiJson.encodeToString(JsonObject.serializer(), userFrame))
            proc.closeStdin()

            while (true) {
                val line = proc.readLine() ?: break
                val obj = runCatching { PiAiJson.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull() ?: continue
                val eventKind = obj.str("event")
                if (eventKind != null) {
                    when (eventKind) {
                        "init" -> {
                            convId = obj.str("conversation_id") ?: obj.str("session_id") ?: convId
                            val initObj = obj["init"] as? JsonObject
                            val m = initObj?.str("model") ?: obj.str("model")
                            if (!m.isNullOrBlank()) {
                                resolvedModel = m
                                assembler.setResponseModel(m)
                            }
                        }
                        "step_update" -> {
                            val step = obj["step_update"] as? JsonObject ?: continue
                            convId = step.str("conversation_id") ?: convId
                            val stepType = step.str("step_type")?.lowercase()
                            val state = step.str("state")?.uppercase()
                            when (stepType) {
                                "agent_response", "response" -> {
                                    step.str("thinking_delta")?.takeIf { it.isNotEmpty() }?.let { assembler.onThinkingDelta(it) }
                                    step.str("text_delta")?.takeIf { it.isNotEmpty() }?.let { assembler.onTextDelta(it) }
                                    (step["usage"] as? JsonObject)?.let { parseStreamJsonUsage(it) }?.let { assembler.updateUsage(it) }
                                }
                                "thinking", "thought" -> {
                                    val t = step.str("thinking_delta") ?: step.str("text_delta") ?: step.str("delta")
                                    if (!t.isNullOrEmpty()) assembler.onThinkingDelta(t)
                                }
                                "tool" -> {
                                    val stepIdx = (step["step_index"] as? JsonPrimitive)?.intOrNull
                                    val toolInfo = step["tool_info"] as? JsonObject
                                    val id = toolInfo?.str("tool_call_id")
                                        ?: toolInfo?.str("id")
                                        ?: step.str("tool_id")
                                        ?: "agy_step_${stepIdx ?: startedStepTools.size}"
                                    val name = step.str("tool_name") ?: toolInfo?.str("name") ?: "tool"
                                    val params = (toolInfo?.get("parameters") as? JsonObject)
                                        ?: (toolInfo?.get("input") as? JsonObject)
                                        ?: JsonObject(emptyMap())
                                    if (startedStepTools.add(id)) {
                                        assembler.onToolStart(id, name, params)
                                    }
                                    val out = toolInfo?.str("output") ?: toolInfo?.str("result").orEmpty()
                                    val errMsg = toolInfo?.str("error") ?: step.str("error")
                                    when (state) {
                                        "DONE", "COMPLETED", "ERROR", "FAILED", "CANCELLED", "CANCELED" -> {
                                            seenStepToolOutput.remove(id)
                                            val isShell = assembler.isShellTool(id)
                                            val exitCode = if (isShell) AcpProtocol.extractExitCodeFromShellOutput(out) else null
                                            val failed = state == "ERROR" || state == "FAILED" || state == "CANCELLED" || state == "CANCELED" ||
                                                !errMsg.isNullOrBlank() || (isShell && exitCode != null && exitCode != 0)
                                            assembler.onToolEnd(
                                                callId = id,
                                                output = out.ifBlank { errMsg.orEmpty() },
                                                isError = failed,
                                                exitCode = exitCode,
                                            )
                                        }
                                        else -> {
                                            if (out.isNotEmpty()) {
                                                val prev = seenStepToolOutput[id]
                                                if (prev == null) {
                                                    seenStepToolOutput[id] = out
                                                    assembler.onToolUpdate(callId = id, outputDelta = out)
                                                } else if (out.length > prev.length &&
                                                    (prev.length <= 128 && out.startsWith(prev) ||
                                                        prev.length > 128 && out.regionMatches(0, prev, 0, 64) &&
                                                        out.regionMatches(prev.length - 64, prev, prev.length - 64, 64))
                                                ) {
                                                    val delta = out.substring(prev.length)
                                                    seenStepToolOutput[id] = out
                                                    assembler.onToolUpdate(callId = id, outputDelta = delta)
                                                } else if (out != prev) {
                                                    seenStepToolOutput[id] = out
                                                    assembler.onToolUpdate(callId = id, outputDelta = out, replaceOutput = true)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        "result" -> {
                            val resObj = obj["result"] as? JsonObject ?: obj
                            convId = resObj.str("conversation_id") ?: obj.str("conversation_id") ?: convId
                            (resObj["usage"] as? JsonObject)?.let { parseStreamJsonUsage(it) }?.let { assembler.updateUsage(it) }
                            val status = resObj.str("status")?.uppercase()
                            if (status == "ERROR" || status == "FAILED") {
                                terminalStop = StopReason.ERROR
                                terminalErr = resObj.str("error") ?: "AGY stream-json failed"
                            } else {
                                val respText = resObj.str("response")
                                if (!respText.isNullOrEmpty() && !assembler.hasEmittedAssistantOutput) {
                                    assembler.onTextDelta(respText)
                                }
                            }
                        }
                        "error" -> {
                            terminalStop = StopReason.ERROR
                            terminalErr = obj.str("error") ?: obj.str("message") ?: "AGY stream-json error"
                        }
                    }
                    continue
                }
                // Legacy `type`-keyed stream-json compatibility
                when (obj.str("type")) {
                    "init" -> {
                        convId = obj.str("conversation_id") ?: obj.str("session_id") ?: convId
                        obj.str("model")?.let {
                            resolvedModel = it
                            assembler.setResponseModel(it)
                        }
                    }
                    "message" -> {
                        if (obj.str("role") == "assistant") {
                            obj.str("thinking")?.takeIf { it.isNotEmpty() }?.let { assembler.onThinkingDelta(it) }
                            val text = obj.str("content") ?: obj.str("text")
                            if (!text.isNullOrEmpty()) assembler.onTextDelta(text)
                        }
                    }
                    "thinking", "thought" -> {
                        val t = obj.str("delta") ?: obj.str("text") ?: obj.str("content")
                        if (!t.isNullOrEmpty()) assembler.onThinkingDelta(t)
                    }
                    "tool_use" -> {
                        val id = obj.str("tool_id") ?: obj.str("id") ?: "agy_tool"
                        val name = obj.str("tool_name") ?: obj.str("name") ?: "tool"
                        val params = (obj["parameters"] as? JsonObject) ?: (obj["input"] as? JsonObject) ?: JsonObject(emptyMap())
                        assembler.onToolStart(id, name, params)
                    }
                    "tool_result" -> {
                        val id = obj.str("tool_id") ?: obj.str("id") ?: "agy_tool"
                        val status = obj.str("status")
                        val out = obj.str("output") ?: obj.str("result").orEmpty()
                        val isShell = assembler.isShellTool(id)
                        val exitCode = if (isShell) AcpProtocol.extractExitCodeFromShellOutput(out) else null
                        val failed = status == "error" || status == "failed" || (isShell && exitCode != null && exitCode != 0)
                        assembler.onToolEnd(id, output = out, isError = failed, exitCode = exitCode)
                    }
                    "result" -> {
                        convId = obj.str("conversation_id") ?: obj.str("session_id") ?: convId
                        val stats = (obj["stats"] as? JsonObject) ?: (obj["usage"] as? JsonObject)
                        if (stats != null) {
                            parseStreamJsonUsage(stats)?.let { assembler.updateUsage(it) }
                        }
                        if (obj.str("status")?.equals("error", ignoreCase = true) == true) {
                            terminalStop = StopReason.ERROR
                            terminalErr = obj.str("error") ?: "AGY stream-json failed"
                        }
                    }
                    "error" -> {
                        terminalStop = StopReason.ERROR
                        terminalErr = obj.str("message") ?: obj.str("error") ?: "AGY stream-json error"
                    }
                }
            }
            val code = proc.exitCode.await()
            if (code != 0 && terminalStop != StopReason.ERROR) {
                terminalStop = StopReason.ERROR
                terminalErr = "agy exited with code $code: ${proc.stderrTail().trim().takeLast(500)}"
            }
            val msgs = assembler.finishRun(terminalStop, terminalErr)
            return CliTurnOutcome(msgs, convId, "agy-stream-json", resolvedModel = resolvedModel)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching { proc.close() }
                assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
            }
            throw ce
        } finally {
            withContext(NonCancellable) { runCatching { proc.close() } }
            for (p in tempFiles) tempFileDeleter(p)
        }
    }

    public companion object {
        private data class AgyModelGroup(
            val baseId: String,
            var displayName: String,
            val supportedLevels: LinkedHashSet<ThinkingLevel> = LinkedHashSet(),
        )

        /**
         * Splits legacy/raw AGY effort-suffixed model IDs (e.g. `gemini-4-neon-xhigh`,
         * `claude-opus-5-5-low`) into canonical `(baseModelId, ThinkingLevel?)`.
         * Non-effort suffixes such as `gemini-pro-orchestrator-neon` remain intact with `null` effort.
         */
        public fun splitEffortSuffix(rawId: String): Pair<String, ThinkingLevel?> {
            val trimmed = rawId.trim()
            val lower = trimmed.lowercase()
            val suffixes = listOf(
                "-xhigh" to ThinkingLevel.XHIGH,
                "-high" to ThinkingLevel.HIGH,
                "-medium" to ThinkingLevel.MEDIUM,
                "-low" to ThinkingLevel.LOW,
                "-minimal" to ThinkingLevel.MINIMAL,
                "-max" to ThinkingLevel.MAX,
            )
            for ((suffix, level) in suffixes) {
                if (lower.endsWith(suffix) && trimmed.length > suffix.length) {
                    return trimmed.substring(0, trimmed.length - suffix.length) to level
                }
            }
            return trimmed to null
        }

        private fun stripEffortFromDisplayName(display: String): String {
            val trimmed = display.trim()
            val parenSuffixes = listOf("(XHigh)", "(Extra)", "(High)", "(Medium)", "(Low)", "(Minimal)", "(Max)")
            for (tag in parenSuffixes) {
                if (trimmed.endsWith(tag, ignoreCase = true) && trimmed.length > tag.length) {
                    return trimmed.substring(0, trimmed.length - tag.length).trimEnd()
                }
            }
            return trimmed
        }

        private fun parseStreamJsonUsage(obj: JsonObject): Usage? {
            val input = obj.lng("input_tokens") ?: obj.lng("inputTokens")
            val output = obj.lng("output_tokens") ?: obj.lng("outputTokens")
            val cached = obj.lng("cache_read_tokens") ?: obj.lng("cached_tokens") ?: obj.lng("cachedReadTokens") ?: 0L
            val reasoning = obj.lng("thinking_tokens") ?: obj.lng("thoughtTokens")
            val total = obj.lng("total_tokens") ?: obj.lng("totalTokens")
            if (input == null && output == null && total == null) return null
            val inVal = input ?: 0L
            val outVal = output ?: 0L
            return Usage(
                input = inVal,
                output = outVal,
                cacheRead = cached,
                reasoning = reasoning,
                totalTokens = total ?: (inVal + outVal + cached),
            )
        }

        private fun groupAgyModelEntries(
            entries: List<Pair<String, String>>,
            currentModelId: String? = null,
        ): List<Model> {
            val groups = LinkedHashMap<String, AgyModelGroup>()
            for ((rawId, rawDisplay) in entries) {
                val (baseId, suffixLevel) = splitEffortSuffix(rawId)
                val cleanDisplay = if (suffixLevel != null) stripEffortFromDisplayName(rawDisplay) else rawDisplay
                val group = groups.getOrPut(baseId.lowercase()) {
                    AgyModelGroup(baseId = baseId, displayName = cleanDisplay)
                }
                if (suffixLevel != null) {
                    group.supportedLevels.add(suffixLevel)
                }
            }

            val currentBase = currentModelId?.trim()?.takeIf { it.isNotEmpty() }?.let { splitEffortSuffix(it).first }
            val firstList = mutableListOf<Model>()
            val restList = mutableListOf<Model>()
            for (group in groups.values) {
                val isClaude = group.baseId.startsWith("claude", ignoreCase = true)
                val hasAdjustableEffort = group.supportedLevels.isNotEmpty()
                val levelMap = if (hasAdjustableEffort) {
                    ThinkingLevel.entries.associateWith { lvl ->
                        if (lvl in group.supportedLevels) lvl.name.lowercase() else null
                    }
                } else {
                    null
                }
                val model = Model(
                    id = group.baseId,
                    name = "${group.displayName} (AGY CLI)",
                    api = KnownApi.CLI_AGY,
                    provider = KnownProvider.AGY_CLI,
                    baseUrl = "",
                    reasoning = hasAdjustableEffort,
                    thinkingLevelMap = levelMap,
                    input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                    cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    contextWindow = if (isClaude) 200_000 else 1_048_576,
                    maxTokens = if (isClaude) 64_000 else 65_536,
                )
                if (currentBase != null && group.baseId.equals(currentBase, ignoreCase = true)) {
                    firstList += model
                } else {
                    restList += model
                }
            }
            return firstList + restList
        }

        /**
         * Parses `agy models` tab-separated output (`<model_id>\t<display_name>`) and groups
         * effort-suffixed variants (`-low`/`-medium`/`-high`/`-xhigh`) into canonical base models
         * with merged [Model.thinkingLevelMap], matching `google-ai-ultra` and ACP `models.availableModels`.
         */
        public fun parseAgyModelsOutput(stdout: String): List<Model> {
            val entries = mutableListOf<Pair<String, String>>()
            for (rawLine in stdout.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("Fetching", ignoreCase = true)) continue
                val parts = line.split('\t')
                if (parts.size < 2) continue
                val rawId = parts[0].trim()
                val rawDisplay = parts[1].trim()
                if (rawId.isEmpty() || ' ' in rawId) continue
                entries += rawId to rawDisplay
            }
            return groupAgyModelEntries(entries)
        }

        private fun mapAgyEffort(level: ThinkingLevel): String? = when (level) {
            ThinkingLevel.OFF -> "none"
            ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            ThinkingLevel.XHIGH -> "xhigh"
            ThinkingLevel.MAX -> "max"
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    }
}
