package dev.pik.cli.driver

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.model.clampThinkingLevel
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.DefaultLineProcessFactory
import dev.pik.cli.process.DefaultOneShotCommandRunner
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.OneShotCommandRunner
import dev.pik.cli.process.createPrivateTempFile
import dev.pik.cli.process.deleteTempFileQuietly
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.resolveCliExecutable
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
    clientVersion: String = "1.1.0",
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
            val rawEntries = ArrayList<Triple<String, String, Int?>>(avail.size)
            for (el in avail) {
                val obj = el as? JsonObject ?: continue
                val id = (obj.str("modelId") ?: obj.str("id") ?: obj.str("value"))?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val display = (obj.str("name") ?: obj.str("displayName"))?.trim()?.takeIf { it.isNotEmpty() } ?: id
                val explicitCtx = AcpProtocol.extractContextWindow(obj)
                rawEntries += Triple(id, display, explicitCtx)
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
            val isClaude1m = isClaude && (m.id.contains("[1m]", ignoreCase = true) || m.name.contains("1M", ignoreCase = true))
            val resolvedCtx = if (m.contextWindow != 128_000) {
                m.contextWindow
            } else if (isClaude1m) {
                1_000_000
            } else if (isClaude) {
                200_000
            } else {
                1_048_576
            }
            m.copy(
                contextWindow = resolvedCtx,
                maxTokens = if (isClaude) 64_000 else 65_536,
            )
        }
    }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> =
        discoverModels(config, forceRefresh = false)

    override suspend fun discoverModels(
        config: SingleCliBackendConfig,
        forceRefresh: Boolean,
    ): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "agy"
        val exe = executableResolver(cmd, null) ?: return emptyList()
        if (!forceRefresh) {
            // If a background `prewarm()` is already bootstrapping `agy acp --stdio`, await it so
            // discovery borrows the warm pooled connection (0 extra spawns) instead of racing a ~2.1s
            // throwaway `agy models` subprocess.
            awaitInFlightPrewarm()
            val warmModels = processPool.tryWithIdleResource<AcpConnection, List<Model>>(
                providerId = providerId,
                block = { conn -> conn.freshCachedDiscoveredModels().orEmpty() },
            )?.takeIf { it.isNotEmpty() }
            if (warmModels != null) return warmModels
        }
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val res = try {
            commandRunner.run(exe, listOf("models"), null, envPlan.overrideEnv, envPlan.removeKeys, 8_000L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return emptyList()
        }
        if (res.exitCode != 0) return emptyList()
        val parsed = parseAgyModelsOutput(res.stdout)
        if (parsed.isNotEmpty()) {
            // Keep any idle pooled ACP connection synchronized with freshly discovered models.
            try {
                processPool.tryWithIdleResource<AcpConnection, Unit>(
                    providerId = providerId,
                    block = { conn -> conn.updateCachedDiscoveredModels(parsed) },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort pool sync
            }
        }
        return parsed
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
                if (request.backendConfig.sandbox) {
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
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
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
            } else if (request.permissionPolicy == CliPermissionPolicy.PLAN || request.backendConfig.sandbox) {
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
                val p = tempFileCreator("pik-agy-img-$idx-", ext, Base64.decode(img.data))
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
        val fastEmittedStepToolIds = HashSet<String>()
        val rawStepToolRawLen = HashMap<String, Int>()
        val rawStepToolHead = HashMap<String, String>()
        val rawStepToolTail = HashMap<String, String>()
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
            proc.writeLine(PikAiJson.encodeToString(JsonObject.serializer(), userFrame))
            proc.closeStdin()

            while (true) {
                val line = proc.readLine() ?: break
                // Zero-DOM fast path for repeated cumulative RUNNING tool step_updates already started:
                if (startedStepTools.isNotEmpty() && tryFastAgyRunningToolUpdate(
                        line = line,
                        startedStepTools = startedStepTools,
                        seenStepToolOutput = seenStepToolOutput,
                        fastEmittedStepToolIds = fastEmittedStepToolIds,
                        rawLenById = rawStepToolRawLen,
                        headById = rawStepToolHead,
                        tailById = rawStepToolTail,
                        onConversationId = { cid -> convId = cid },
                        assembler = assembler,
                    )
                ) {
                    continue
                }
                val obj = runCatching { PikAiJson.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull() ?: continue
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
                                    (step["usage"] as? JsonObject)?.let { parseStreamJsonUsage(it) }?.let { stepUsage ->
                                        // Per-step usage reflects point-in-time context window occupancy.
                                        val stepCtx = stepUsage.totalTokens.takeIf { it > 0L }
                                        if (stepCtx != null) {
                                            assembler.updateContextOccupancy(contextTokens = stepCtx, contextWindow = stepUsage.contextWindow)
                                        }
                                        assembler.updateUsage(stepUsage)
                                    }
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
                                            fastEmittedStepToolIds.remove(id)
                                            rawStepToolRawLen.remove(id)
                                            rawStepToolHead.remove(id)
                                            rawStepToolTail.remove(id)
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
                                                // Seed raw cursor from current raw line if possible so subsequent RUNNING frames skip DOM parsing
                                                seedAgyRawCursorIfPresent(line, id, rawStepToolRawLen, rawStepToolHead, rawStepToolTail)
                                                val prev = seenStepToolOutput[id]
                                                val wasFastEmitted = fastEmittedStepToolIds.remove(id)
                                                if (prev == null && !wasFastEmitted) {
                                                    seenStepToolOutput[id] = out
                                                    assembler.onToolUpdate(callId = id, outputDelta = out)
                                                } else if (prev != null && out.length > prev.length &&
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
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = convId,
                protocol = "agy-stream-json",
                resolvedModel = resolvedModel,
                resolvedContextWindow = assembler.resolvedContextWindow,
            )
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
            var explicitContextWindow: Int? = null,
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
            val rawInput = obj.lng("input_tokens") ?: obj.lng("inputTokens")
            val output = obj.lng("output_tokens") ?: obj.lng("outputTokens")
            val hasExclusiveCacheKey = obj["cache_read_tokens"] != null || obj["cache_read_input_tokens"] != null
            val cached = obj.lng("cache_read_tokens") ?: obj.lng("cache_read_input_tokens") ?: obj.lng("cached_tokens") ?: obj.lng("cachedReadTokens") ?: 0L
            val reasoning = obj.lng("thinking_tokens") ?: obj.lng("thoughtTokens")
            val total = obj.lng("total_tokens") ?: obj.lng("totalTokens")
            val ctxWin = AcpProtocol.extractContextWindow(obj)
            if (rawInput == null && output == null && total == null) return null
            val inVal = rawInput ?: 0L
            val outVal = output ?: 0L
            // Detect whether rawInput excludes cached tokens (agy 1.6.4 stream-json where
            // input_tokens + cache_read_tokens + output_tokens == total_tokens) vs includes cached
            // tokens (Google/ACP semantics where inputTokens + outputTokens == totalTokens).
            val inputIsExclusive = when {
                cached <= 0L -> true
                total != null -> {
                    val sumExclusive = inVal + outVal + cached
                    val sumInclusive = inVal + outVal
                    kotlin.math.abs(sumExclusive - total) < kotlin.math.abs(sumInclusive - total)
                }
                else -> hasExclusiveCacheKey
            }
            val uncachedInput = if (inputIsExclusive) inVal else (inVal - cached).coerceAtLeast(0L)
            val computedTotal = total ?: if (inputIsExclusive) (inVal + outVal + cached) else (inVal + outVal)
            return Usage(
                input = uncachedInput,
                output = outVal,
                cacheRead = cached,
                reasoning = reasoning,
                totalTokens = computedTotal,
                contextWindow = ctxWin,
            )
        }

        private fun groupAgyModelEntries(
            entries: List<Triple<String, String, Int?>>,
            currentModelId: String? = null,
        ): List<Model> {
            val groups = LinkedHashMap<String, AgyModelGroup>()
            for ((rawId, rawDisplay, explicitCtx) in entries) {
                val (baseId, suffixLevel) = splitEffortSuffix(rawId)
                val cleanDisplay = if (suffixLevel != null) stripEffortFromDisplayName(rawDisplay) else rawDisplay
                val group = groups.getOrPut(baseId.lowercase()) {
                    AgyModelGroup(baseId = baseId, displayName = cleanDisplay, explicitContextWindow = explicitCtx)
                }
                if (group.explicitContextWindow == null && explicitCtx != null) {
                    group.explicitContextWindow = explicitCtx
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
                val isClaude1m = isClaude && (group.baseId.contains("[1m]", ignoreCase = true) || group.displayName.contains("1M", ignoreCase = true))
                val resolvedCtx = group.explicitContextWindow
                    ?: if (isClaude1m) 1_000_000 else if (isClaude) 200_000 else 1_048_576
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
                    contextWindow = resolvedCtx,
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
            val entries = mutableListOf<Triple<String, String, Int?>>()
            for (rawLine in stdout.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("Fetching", ignoreCase = true)) continue
                val parts = line.split('\t')
                if (parts.size < 2) continue
                val rawId = parts[0].trim()
                val rawDisplay = parts[1].trim()
                if (rawId.isEmpty() || ' ' in rawId) continue
                entries += Triple(rawId, rawDisplay, null)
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

        private data class AgyRawToolStep(
            val id: String,
            val isRunningState: Boolean,
            val payloadStart: Int,
            val payloadEnd: Int,
            val conversationId: String? = null,
        )

        private fun parseAgyRawToolStep(
            line: String,
            fallbackSize: Int,
            rawLenById: HashMap<String, Int>? = null,
            headById: HashMap<String, String>? = null,
            tailById: HashMap<String, String>? = null,
        ): AgyRawToolStep? {
            val start = skipJsonWs(line, 0, line.length)
            var end = line.length
            while (end > start && isJsonWs(line[end - 1])) end--
            if (start >= end || line[start] != '{') return null

            var isStepUpdateEvent = false
            var sawStepObj = false
            var isToolType = false
            var isRunningState = true
            var stepIdx: Int? = null
            var stepToolId: String? = null
            var stepConversationId: String? = null
            var sawToolInfo = false
            var toolCallId: String? = null
            var toolInfoId: String? = null
            var outputStart = -1
            var outputEnd = -1
            var resultStart = -1
            var resultEnd = -1

            fun resolveCurrentId(): String? = toolCallId ?: toolInfoId ?: stepToolId
            fun probeJumpLen(pStart: Int): Int {
                if (rawLenById == null || headById == null || tailById == null || rawLenById.isEmpty()) return -1
                val curId = resolveCurrentId()
                if (curId != null) {
                    val prevLen = rawLenById[curId] ?: return -1
                    val head = headById[curId] ?: return -1
                    val tail = tailById[curId] ?: return -1
                    if (prevLen > 0 && pStart + prevLen < end &&
                        line.regionMatches(pStart, head, 0, head.length) &&
                        line.regionMatches(pStart + prevLen - tail.length, tail, 0, tail.length)
                    ) return prevLen
                    return -1
                }
                for ((cid, prevLen) in rawLenById) {
                    val head = headById[cid] ?: continue
                    val tail = tailById[cid] ?: continue
                    if (prevLen > 0 && pStart + prevLen < end &&
                        line.regionMatches(pStart, head, 0, head.length) &&
                        line.regionMatches(pStart + prevLen - tail.length, tail, 0, tail.length)
                    ) return prevLen
                }
                return -1
            }

            var pos = skipJsonWs(line, start + 1, end)
            if (pos >= end || line[pos] == '}') return null
            while (pos < end) {
                if (line[pos] != '"') return null
                val kStart = pos + 1
                val kEnd = findRawJsonStringEnd(line, kStart, end)
                if (kEnd < 0) return null
                val kLen = kEnd - kStart
                val colon = skipJsonWs(line, kEnd + 1, end)
                if (colon >= end || line[colon] != ':') return null
                val vStart = skipJsonWs(line, colon + 1, end)
                if (vStart >= end) return null

                val vEnd: Int
                if (kLen == 5 && line.regionMatches(kStart, "event", 0, 5)) {
                    if (line[vStart] != '"') return null
                    val qEnd = findRawJsonStringEnd(line, vStart + 1, end)
                    if (qEnd < 0) return null
                    vEnd = qEnd + 1
                    val vLen = qEnd - (vStart + 1)
                    if (vLen != 11 || !line.regionMatches(vStart + 1, "step_update", 0, 11)) return null
                    isStepUpdateEvent = true
                } else if (kLen == 11 && line.regionMatches(kStart, "step_update", 0, 11)) {
                    if (line[vStart] != '{') return null
                    sawStepObj = true
                    var spos = skipJsonWs(line, vStart + 1, end)
                    if (spos >= end || line[spos] == '}') return null
                    var stepClosedAt = -1
                    while (spos < end) {
                        if (line[spos] != '"') return null
                        val skStart = spos + 1
                        val skEnd = findRawJsonStringEnd(line, skStart, end)
                        if (skEnd < 0) return null
                        val skLen = skEnd - skStart
                        val scolon = skipJsonWs(line, skEnd + 1, end)
                        if (scolon >= end || line[scolon] != ':') return null
                        val svStart = skipJsonWs(line, scolon + 1, end)
                        if (svStart >= end) return null

                        val svEnd: Int
                        if (skLen == 9 && line.regionMatches(skStart, "tool_info", 0, 9) && line[svStart] == '{') {
                            sawToolInfo = true
                            var tpos = skipJsonWs(line, svStart + 1, end)
                            if (tpos >= end || line[tpos] == '}') return null
                            var toolClosedAt = -1
                            while (tpos < end) {
                                if (line[tpos] != '"') return null
                                val tkStart = tpos + 1
                                val tkEnd = findRawJsonStringEnd(line, tkStart, end)
                                if (tkEnd < 0) return null
                                val tkLen = tkEnd - tkStart
                                val tcolon = skipJsonWs(line, tkEnd + 1, end)
                                if (tcolon >= end || line[tcolon] != ':') return null
                                val tvStart = skipJsonWs(line, tcolon + 1, end)
                                if (tvStart >= end) return null

                                val tvEnd: Int
                                val isOutputKey = tkLen == 6 && line.regionMatches(tkStart, "output", 0, 6)
                                val isResultKey = tkLen == 6 && line.regionMatches(tkStart, "result", 0, 6)
                                if ((isOutputKey || isResultKey) && line[tvStart] == '"') {
                                    val pStart = tvStart + 1
                                    val jumpLen = probeJumpLen(pStart)
                                    val qEnd = if (jumpLen > 0) {
                                        // O(1) jump over already-seen prefix; scan ONLY the new delta!
                                        findRawJsonStringEnd(line, pStart + jumpLen, end)
                                    } else {
                                        findRawJsonStringEnd(line, pStart, end)
                                    }
                                    if (qEnd < 0) return null
                                    if (isOutputKey) {
                                        outputStart = pStart
                                        outputEnd = qEnd
                                    } else {
                                        resultStart = pStart
                                        resultEnd = qEnd
                                    }
                                    tvEnd = qEnd + 1
                                } else {
                                    tvEnd = skipJsonValue(line, tvStart, end)
                                    if (tvEnd < 0) return null
                                    when {
                                        tkLen == 12 && line.regionMatches(tkStart, "tool_call_id", 0, 12) && line[tvStart] == '"' -> {
                                            toolCallId = unescapeJsonSlice(line, tvStart + 1, tvEnd - 1)
                                        }
                                        tkLen == 2 && line.regionMatches(tkStart, "id", 0, 2) && line[tvStart] == '"' -> {
                                            toolInfoId = unescapeJsonSlice(line, tvStart + 1, tvEnd - 1)
                                        }
                                    }
                                }

                                tpos = skipJsonWs(line, tvEnd, end)
                                if (tpos >= end) return null
                                when (line[tpos]) {
                                    ',' -> tpos = skipJsonWs(line, tpos + 1, end)
                                    '}' -> {
                                        toolClosedAt = tpos + 1
                                        break
                                    }
                                    else -> return null
                                }
                            }
                            if (toolClosedAt < 0) return null
                            svEnd = toolClosedAt
                        } else {
                            svEnd = skipJsonValue(line, svStart, end)
                            if (svEnd < 0) return null
                            when {
                                skLen == 9 && line.regionMatches(skStart, "step_type", 0, 9) && line[svStart] == '"' -> {
                                    val vLen = (svEnd - 1) - (svStart + 1)
                                    if (vLen != 4 || !line.regionMatches(svStart + 1, "tool", 0, 4, ignoreCase = true)) return null
                                    isToolType = true
                                }
                                skLen == 5 && line.regionMatches(skStart, "state", 0, 5) && line[svStart] == '"' -> {
                                    val st = unescapeJsonSlice(line, svStart + 1, svEnd - 1).uppercase()
                                    isRunningState = st != "DONE" && st != "COMPLETED" && st != "ERROR" &&
                                        st != "FAILED" && st != "CANCELLED" && st != "CANCELED"
                                }
                                skLen == 10 && line.regionMatches(skStart, "step_index", 0, 10) -> {
                                    stepIdx = line.substring(svStart, svEnd).trim().toIntOrNull()
                                }
                                skLen == 7 && line.regionMatches(skStart, "tool_id", 0, 7) && line[svStart] == '"' -> {
                                    stepToolId = unescapeJsonSlice(line, svStart + 1, svEnd - 1)
                                }
                                skLen == 15 && line.regionMatches(skStart, "conversation_id", 0, 15) && line[svStart] == '"' -> {
                                    stepConversationId = unescapeJsonSlice(line, svStart + 1, svEnd - 1)
                                }
                            }
                        }

                        spos = skipJsonWs(line, svEnd, end)
                        if (spos >= end) return null
                        when (line[spos]) {
                            ',' -> spos = skipJsonWs(line, spos + 1, end)
                            '}' -> {
                                stepClosedAt = spos + 1
                                break
                            }
                            else -> return null
                        }
                    }
                    if (stepClosedAt < 0) return null
                    vEnd = stepClosedAt
                } else {
                    vEnd = skipJsonValue(line, vStart, end)
                    if (vEnd < 0) return null
                }

                pos = skipJsonWs(line, vEnd, end)
                if (pos >= end) return null
                when (line[pos]) {
                    ',' -> pos = skipJsonWs(line, pos + 1, end)
                    '}' -> {
                        pos = skipJsonWs(line, pos + 1, end)
                        if (pos != end) return null
                        break
                    }
                    else -> return null
                }
            }
            if (!isStepUpdateEvent || !sawStepObj || !isToolType || !isRunningState || !sawToolInfo) return null

            val id = toolCallId ?: toolInfoId ?: stepToolId ?: "agy_step_${stepIdx ?: fallbackSize}"
            val pStart = if (outputStart >= 0) outputStart else resultStart
            val pEnd = if (outputStart >= 0) outputEnd else resultEnd
            if (pStart < 0 || pEnd < pStart) return null
            return AgyRawToolStep(
                id = id,
                isRunningState = true,
                payloadStart = pStart,
                payloadEnd = pEnd,
                conversationId = stepConversationId,
            )
        }

        private fun seedAgyRawCursorIfPresent(
            line: String,
            id: String,
            rawLenById: HashMap<String, Int>,
            headById: HashMap<String, String>,
            tailById: HashMap<String, String>,
        ) {
            val parsed = parseAgyRawToolStep(line, fallbackSize = 0) ?: return
            if (parsed.id != id) return
            val rawLen = parsed.payloadEnd - parsed.payloadStart
            if (rawLen <= 0) return
            val anchor = minOf(64, rawLen)
            rawLenById[id] = rawLen
            headById[id] = line.substring(parsed.payloadStart, parsed.payloadStart + anchor)
            tailById[id] = line.substring(parsed.payloadEnd - anchor, parsed.payloadEnd)
        }

        private suspend fun tryFastAgyRunningToolUpdate(
            line: String,
            startedStepTools: HashSet<String>,
            seenStepToolOutput: HashMap<String, String>,
            fastEmittedStepToolIds: HashSet<String>,
            rawLenById: HashMap<String, Int>,
            headById: HashMap<String, String>,
            tailById: HashMap<String, String>,
            onConversationId: (String) -> Unit,
            assembler: CliEventAssembler,
        ): Boolean {
            val parsed = parseAgyRawToolStep(
                line = line,
                fallbackSize = startedStepTools.size,
                rawLenById = rawLenById,
                headById = headById,
                tailById = tailById,
            ) ?: return false
            val id = parsed.id
            if (id !in startedStepTools) return false
            val prevRawLen = rawLenById[id] ?: return false
            val head = headById[id] ?: return false
            val tail = tailById[id] ?: return false

            val pStart = parsed.payloadStart
            val pEnd = parsed.payloadEnd
            val rawLen = pEnd - pStart
            if (rawLen < prevRawLen) {
                rawLenById.remove(id)
                headById.remove(id)
                tailById.remove(id)
                return false
            }
            if (prevRawLen > 0) {
                val matchesPrefix = line.regionMatches(pStart, head, 0, head.length) &&
                    line.regionMatches(pStart + prevRawLen - tail.length, tail, 0, tail.length)
                if (!matchesPrefix) {
                    rawLenById.remove(id)
                    headById.remove(id)
                    tailById.remove(id)
                    return false
                }
            }
            parsed.conversationId?.let(onConversationId)
            if (rawLen > prevRawLen) {
                val delta = unescapeJsonSlice(line, pStart + prevRawLen, pEnd)
                val anchor = minOf(64, rawLen)
                rawLenById[id] = rawLen
                if (head.length < anchor) {
                    headById[id] = line.substring(pStart, pStart + anchor)
                }
                tailById[id] = line.substring(pEnd - anchor, pEnd)
                seenStepToolOutput.remove(id)
                fastEmittedStepToolIds.add(id)
                if (delta.isNotEmpty()) {
                    assembler.onToolUpdate(callId = id, outputDelta = delta)
                }
            }
            return true
        }
    }
}
