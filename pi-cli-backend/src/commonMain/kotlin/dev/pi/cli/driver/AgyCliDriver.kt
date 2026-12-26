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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
) {

    override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus {
        if (!platformSupported()) {
            return CliProbeStatus(providerId, CliAvailabilityState.UNSUPPORTED_PLATFORM, detail = "Subprocess unsupported on this platform")
        }
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "agy"
        val exe = executableResolver(cmd, null)
            ?: return CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED, detail = "'$cmd' not found on PATH")
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val ver = runCatching {
            commandRunner.run(exe, listOf("--version"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
        }.getOrNull()
        val versionStr = ver?.stdout?.trim()?.ifBlank { ver.stderr.trim() }?.lines()?.firstOrNull()
        val login = runCatching {
            commandRunner.run(exe, listOf("login", "--status"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
        }.getOrNull()
        val detail = (login?.stdout.orEmpty() + " " + login?.stderr.orEmpty()).trim()
        return when {
            login == null -> CliProbeStatus(providerId, CliAvailabilityState.ERROR, exe, versionStr, "agy-acp", "Failed running agy login --status")
            login.exitCode == 0 -> CliProbeStatus(providerId, CliAvailabilityState.READY, exe, versionStr, "agy-acp", detail.ifBlank { "Signed in" })
            else -> CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, exe, versionStr, "agy-acp", detail.ifBlank { "Run `agy login`" })
        }
    }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "agy"
        val exe = executableResolver(cmd, null) ?: return emptyList()
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val res = runCatching {
            commandRunner.run(exe, listOf("models"), null, envPlan.overrideEnv, envPlan.removeKeys, 8_000L)
        }.getOrNull() ?: return emptyList()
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
        )
        assembler.beginRun(request.initialPrompts)
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "agy"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val explicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }
        val existingConv = request.existingBinding?.remoteSessionId?.takeIf { it.isNotBlank() }

        val args = buildList {
            add("-p")
            add("--input-format")
            add("stream-json")
            add("--output-format")
            add("stream-json")
            add("--disable-slash-commands")
            if (explicitModel != null) {
                add("--model")
                add(explicitModel)
            }
            mapAgyEffort(request.thinkingLevel)?.let { eff ->
                add("--effort")
                add(eff)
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
        try {
            val promptBody = buildString {
                if (!request.contextPrefix.isNullOrBlank()) {
                    append(request.contextPrefix)
                    append("\n\n")
                }
                append(request.promptText)
                append(imageNote)
            }
            val userFrame = buildJsonObject {
                put("type", "user")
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
                        assembler.onToolEnd(id, output = out, isError = status == "error" || status == "failed")
                    }
                    "result" -> {
                        convId = obj.str("conversation_id") ?: obj.str("session_id") ?: convId
                        val stats = obj["stats"] as? JsonObject
                        if (stats != null) {
                            val input = stats.lng("input_tokens") ?: 0L
                            val output = stats.lng("output_tokens") ?: 0L
                            val cached = stats.lng("cached_tokens") ?: 0L
                            assembler.updateUsage(
                                Usage(input = input, output = output, cacheRead = cached, totalTokens = input + output),
                            )
                        }
                        if (obj.str("status") == "error") {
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
        /**
         * Parses `agy models` tab-separated output (`<model_id>\t<display_name>`) into Pi [Model] entries,
         * inferring [Model.thinkingLevelMap] from `-low`/`-medium`/`-high`/`-xhigh` model ID suffixes.
         */
        public fun parseAgyModelsOutput(stdout: String): List<Model> {
            val out = mutableListOf<Model>()
            for (rawLine in stdout.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("Fetching", ignoreCase = true)) continue
                val parts = line.split('\t')
                if (parts.size < 2) continue
                val id = parts[0].trim()
                val display = parts[1].trim()
                if (id.isEmpty() || ' ' in id) continue
                val inferredLevel = inferThinkingLevelFromModelId(id)
                val levelMap = inferredLevel?.let { lvl ->
                    mapOf(
                        ThinkingLevel.OFF to null,
                        ThinkingLevel.MINIMAL to null,
                        ThinkingLevel.LOW to if (lvl == ThinkingLevel.LOW) "low" else null,
                        ThinkingLevel.MEDIUM to if (lvl == ThinkingLevel.MEDIUM) "medium" else null,
                        ThinkingLevel.HIGH to if (lvl == ThinkingLevel.HIGH) "high" else null,
                        ThinkingLevel.XHIGH to if (lvl == ThinkingLevel.XHIGH) "xhigh" else null,
                        ThinkingLevel.MAX to null,
                    )
                }
                val isClaude = id.startsWith("claude", ignoreCase = true)
                out += Model(
                    id = id,
                    name = "$display (AGY CLI)",
                    api = KnownApi.CLI_AGY,
                    provider = KnownProvider.AGY_CLI,
                    baseUrl = "",
                    reasoning = true,
                    thinkingLevelMap = levelMap,
                    input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                    cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    contextWindow = if (isClaude) 200_000 else 1_048_576,
                    maxTokens = if (isClaude) 64_000 else 65_536,
                )
            }
            return out
        }

        private fun inferThinkingLevelFromModelId(id: String): ThinkingLevel? {
            val lower = id.lowercase()
            return when {
                lower.endsWith("-xhigh") -> ThinkingLevel.XHIGH
                lower.endsWith("-high") -> ThinkingLevel.HIGH
                lower.endsWith("-medium") -> ThinkingLevel.MEDIUM
                lower.endsWith("-low") -> ThinkingLevel.LOW
                else -> null
            }
        }

        private fun mapAgyEffort(level: ThinkingLevel): String? = when (level) {
            ThinkingLevel.OFF -> "none"
            ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            ThinkingLevel.XHIGH -> "xhigh"
            ThinkingLevel.MAX -> "max"
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
