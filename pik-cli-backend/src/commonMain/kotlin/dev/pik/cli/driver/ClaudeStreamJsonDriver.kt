package dev.pik.cli.driver

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.CliProcessExitedException
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.DefaultLineProcessFactory
import dev.pik.cli.process.DefaultOneShotCommandRunner
import dev.pik.cli.process.FastJsonStreamScanner
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.OneShotCommandRunner
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.process.StdioLineProcess
import dev.pik.cli.process.createPrivateTempFile
import dev.pik.cli.process.deleteTempFileQuietly
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.resolveCliExecutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/**
 * Anthropic Claude Code CLI driver.
 *
 * Primary transport: persistent bidirectional `stream-json` control protocol (`claude -p
 * --input-format stream-json --output-format stream-json --verbose --include-partial-messages`),
 * supporting `--permission-prompt-tool stdio`, nested `control_response` approval replies,
 * runtime `set_model`, graceful `interrupt`, and native base64 inline images.
 *
 * Fallback transport: single-turn `claude -p --output-format stream-json [--resume <id>]`.
 */
public class ClaudeStreamJsonDriver(
    private val processPool: CliProcessPool,
    private val processFactory: LineProcessFactory = DefaultLineProcessFactory,
    private val commandRunner: OneShotCommandRunner = DefaultOneShotCommandRunner,
    private val executableResolver: (String, String?) -> String? = ::resolveCliExecutable,
    private val platformSupported: () -> Boolean = ::isCliProcessSupported,
    private val tempFileCreator: (String, String, ByteArray) -> String = ::createPrivateTempFile,
    private val tempFileDeleter: (String) -> Unit = ::deleteTempFileQuietly,
    backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CliDriver {

    private val teardownLock: PikLock = createPikLock()
    private val teardownJobs = LinkedHashSet<Job>()
    private val teardownScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    private fun launchAsyncTeardown(proc: StdioLineProcess) {
        val job = teardownScope.launch(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) {
                runCatching { proc.close(graceMs = 50L, destroyGraceMs = 500L) }
            }
        }
        teardownLock.withLock { teardownJobs.add(job) }
        job.invokeOnCompletion { teardownLock.withLock { teardownJobs.remove(job) } }
        job.start()
    }

    override val providerId: String = KnownProvider.CLAUDE_CLI
    override val api: String = KnownApi.CLI_CLAUDE
    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        executesToolsExternally = true,
        managesOwnCompaction = true,
        managesOwnRetries = true,
        supportsLiveSteer = false,
        supportsGracefulInterrupt = true,
        supportsSessionResume = true,
        supportsSessionFork = true,
        supportsTurnLevelFork = false,
        supportsNativeCompact = false,
        supportsImages = true,
        supportsMcpPassthrough = true,
    )

    private inner class ClaudePersistentConnection(
        val process: StdioLineProcess,
        val tempMcpPath: String?,
        @Volatile var currentModelId: String?,
        @Volatile var sessionId: String?,
        @Volatile var cachedDiscoveredModels: List<Model>? = null,
        @Volatile var cachedDiscoveredModelsAtMs: Long = 0L,
    ) : PooledCliResource {
        private var reqCounter: Long = 1L

        fun updateCachedDiscoveredModels(models: List<Model>) {
            cachedDiscoveredModels = models
            cachedDiscoveredModelsAtMs = currentTimeMillis()
        }

        fun freshCachedDiscoveredModels(ttlMs: Long = WARM_MODELS_CACHE_TTL_MS): List<Model>? =
            cachedDiscoveredModels?.takeIf {
                it.isNotEmpty() && (currentTimeMillis() - cachedDiscoveredModelsAtMs) < ttlMs
            }

        override val isAlive: Boolean
            get() = process.isAlive

        fun nextRequestId(): String = "pik_req_${reqCounter++}"

        override suspend fun close() {
            runCatching { process.close() }
            tempMcpPath?.let { path -> runCatching { tempFileDeleter(path) } }
        }
    }

    override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus {
        if (!platformSupported()) {
            return CliProbeStatus(providerId, CliAvailabilityState.UNSUPPORTED_PLATFORM, detail = "Subprocess unsupported on this platform")
        }
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "claude"
        val exe = executableResolver(cmd, null)
            ?: return CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED, detail = "'$cmd' not found on PATH")
        val warmStatus = processPool.tryWithIdleResource<ClaudePersistentConnection, CliProbeStatus>(
            providerId = providerId,
            predicate = { key, conn ->
                conn.isAlive &&
                    key.configFingerprint.startsWith("$cmd|") &&
                    (!conn.cachedDiscoveredModels.isNullOrEmpty() || !conn.sessionId.isNullOrBlank())
            },
            block = {
                CliProbeStatus(
                    providerId = providerId,
                    state = CliAvailabilityState.READY,
                    executablePath = exe,
                    protocol = "claude-stream-json",
                    detail = "Warm stream-json pool ready",
                )
            },
        )
        if (warmStatus != null) return warmStatus
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val (ver, auth) = coroutineScope {
            val verJob = async {
                try {
                    commandRunner.run(exe, listOf("--version"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            val authJob = async {
                try {
                    commandRunner.run(exe, listOf("auth", "status"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            verJob.await() to authJob.await()
        }
        val versionStr = ver?.stdout?.trim()?.ifBlank { ver.stderr.trim() }?.lines()?.firstOrNull()
        val combined = (auth?.stdout.orEmpty() + " " + auth?.stderr.orEmpty()).trim()
        return when {
            auth == null -> CliProbeStatus(providerId, CliAvailabilityState.ERROR, exe, versionStr, "claude-stream-json", "Failed checking auth status")
            auth.exitCode == 0 && !combined.contains("\"loggedIn\":false", ignoreCase = true) && !combined.contains("\"loggedIn\": false", ignoreCase = true) ->
                CliProbeStatus(providerId, CliAvailabilityState.READY, exe, versionStr, "claude-stream-json", combined.ifBlank { "Logged in" })
            combined.contains("unknown command", ignoreCase = true) ->
                CliProbeStatus(providerId, CliAvailabilityState.READY, exe, versionStr, "claude-stream-json", "Installed (auth status unsupported by CLI version)")
            else ->
                CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, exe, versionStr, "claude-stream-json", combined.ifBlank { "Run `claude auth login`" })
        }
    }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> =
        discoverModels(config, forceRefresh = false)

    override suspend fun discoverModels(
        config: SingleCliBackendConfig,
        forceRefresh: Boolean,
    ): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "claude"
        val exe = executableResolver(cmd, null) ?: return emptyList()
        if (!forceRefresh) {
            // Reuse models already discovered during prewarm on an idle pooled Claude stream-json connection.
            val warmModels = processPool.tryWithIdleResource<ClaudePersistentConnection, List<Model>>(
                providerId = providerId,
                block = { conn ->
                    conn.freshCachedDiscoveredModels()?.let { return@tryWithIdleResource it }
                    val models = queryInitializeModels(conn.process)
                    if (models.isNotEmpty()) conn.updateCachedDiscoveredModels(models)
                    models
                },
            )?.takeIf { it.isNotEmpty() }
            if (warmModels != null) return warmModels
        }
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        var proc: StdioLineProcess? = null
        var handedOff = false
        return try {
            proc = processFactory.spawn(
                LineProcessOptions(
                    command = exe,
                    args = listOf(
                        "-p",
                        "--input-format",
                        "stream-json",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                    ) + config.extraArgs,
                    env = envPlan.overrideEnv,
                    removeEnvKeys = envPlan.removeKeys,
                ),
            )
            val models = queryInitializeModels(proc)
            launchAsyncTeardown(proc)
            handedOff = true
            if (models.isNotEmpty()) {
                try {
                    processPool.tryWithIdleResource<ClaudePersistentConnection, Unit>(
                        providerId = providerId,
                        block = { conn -> conn.updateCachedDiscoveredModels(models) },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort pool sync
                }
            }
            models
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        } finally {
            if (!handedOff) {
                withContext(NonCancellable) {
                    runCatching { proc?.close(graceMs = 50L, destroyGraceMs = 500L) }
                }
            }
        }
    }

    private suspend fun queryInitializeModels(proc: StdioLineProcess): List<Model> {
        val reqId = "pik_init_models"
        val initFrame = buildJsonObject {
            put("type", "control_request")
            put("request_id", reqId)
            put("request", buildJsonObject { put("subtype", "initialize") })
        }
        proc.writeLine(PikAiJson.encodeToString(JsonObject.serializer(), initFrame))
        return withTimeoutOrNull(8_000L) {
            while (true) {
                val line = proc.readLine() ?: return@withTimeoutOrNull emptyList()
                val obj = runCatching { PikAiJson.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull() ?: continue
                if (obj.str("type") != "control_response") continue
                val outerResp = obj["response"] as? JsonObject ?: continue
                val respReqId = outerResp.str("request_id")
                if (respReqId != null && respReqId != reqId) continue
                if (outerResp.str("subtype").equals("error", ignoreCase = true)) {
                    return@withTimeoutOrNull emptyList()
                }
                val inner = (outerResp["response"] as? JsonObject) ?: outerResp
                return@withTimeoutOrNull parseClaudeInitializeModels(inner)
            }
            emptyList()
        }.orEmpty()
    }

    override suspend fun prewarm(
        cwd: String,
        config: SingleCliBackendConfig,
        envPolicy: CliEnvPolicy,
        permissionPolicy: CliPermissionPolicy,
        projectTrusted: Boolean,
        explicitSystemPrompt: String?,
        appendSystemPrompt: List<String>,
        mcpMode: CliMcpMode,
        forwardedMcpServers: List<CliMcpServerSpec>,
        debugLogSink: ((direction: String, line: String) -> Unit)?,
        initialModelId: String?,
        initialThinkingLevel: ThinkingLevel,
    ): Boolean {
        if (!platformSupported()) return false
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "claude"
        if (executableResolver(cmd, cwd) == null) return false
        val envPlan = CliEnvSanitizer.buildPlan(providerId, envPolicy, config.extraEnv)
        val effectiveMcpServers = if (mcpMode == CliMcpMode.MERGE_PI) forwardedMcpServers else emptyList()
        val probeReq = CliTurnRequest(
            cwd = cwd,
            model = Model("default", "Claude CLI", api, providerId, ""),
            thinkingLevel = initialThinkingLevel,
            initialPrompts = emptyList(),
            promptText = "",
            explicitSystemPrompt = explicitSystemPrompt,
            appendSystemPrompt = appendSystemPrompt,
            permissionPolicy = permissionPolicy,
            envPolicy = envPolicy,
            mcpMode = mcpMode,
            forwardedMcpServers = effectiveMcpServers,
            projectTrusted = projectTrusted,
            backendConfig = config,
            debugLogSink = debugLogSink,
        )
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = cwd,
            configFingerprint = buildFingerprint(cmd, probeReq),
        )
        return runCatching {
            processPool.withResource(
                key = poolKey,
                reusableIf = { conn -> conn.sessionId == null },
                create = {
                    val mcpTempPath = writeMcpConfigTempFile(probeReq)
                    val args = buildLaunchArgs(
                        request = probeReq,
                        explicitModel = null,
                        resumeSessionId = null,
                        forkSession = false,
                        bidirectional = true,
                        mcpTempPath = mcpTempPath,
                    )
                    try {
                        val proc = processFactory.spawn(
                            LineProcessOptions(
                                command = cmd,
                                args = args,
                                cwd = cwd,
                                env = envPlan.overrideEnv,
                                removeEnvKeys = envPlan.removeKeys,
                                debugLogSink = debugLogSink,
                            ),
                        )
                        ClaudePersistentConnection(proc, tempMcpPath = mcpTempPath, currentModelId = null, sessionId = null)
                    } catch (t: Throwable) {
                        if (mcpTempPath != null) tempFileDeleter(mcpTempPath)
                        throw t
                    }
                },
                block = { conn, _ ->
                    conn.process.setDebugLogSink(debugLogSink)
                    try {
                        if (conn.isAlive && conn.cachedDiscoveredModels == null) {
                            val models = runCatching { queryInitializeModels(conn.process) }.getOrDefault(emptyList())
                            if (models.isNotEmpty()) conn.updateCachedDiscoveredModels(models)
                        }
                        conn.isAlive
                    } finally {
                        conn.process.setDebugLogSink(null)
                    }
                },
            )
        }.getOrDefault(false)
    }

    override suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome {
        if (request.backendConfig.protocol == CliProtocolMode.FALLBACK) {
            return executeOneShotFallback(request, emit)
        }

        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = "claude",
            emit = emit,
            toolResultGuard = request.toolResultGuard,
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
        )
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "claude"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val explicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }
        val targetResumeId = request.existingBinding?.remoteSessionId ?: request.forkFromBinding?.remoteSessionId
        val isFork = request.existingBinding == null && request.forkFromBinding != null

        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = request.cwd,
            configFingerprint = buildFingerprint(cmd, request),
        )

        var spawnFailed = false
        try {
            for (attempt in 0..1) {
                val outcome = processPool.withResource<ClaudePersistentConnection, CliTurnOutcome?>(
                    key = poolKey,
                    reusableIf = { conn ->
                        !isFork && if (targetResumeId == null) {
                            conn.sessionId == null
                        } else {
                            conn.sessionId == targetResumeId
                        }
                    },
                    create = {
                        val mcpTempPath = writeMcpConfigTempFile(request)
                        val args = buildLaunchArgs(
                            request = request,
                            explicitModel = explicitModel,
                            resumeSessionId = targetResumeId,
                            forkSession = isFork,
                            bidirectional = true,
                            mcpTempPath = mcpTempPath,
                        )
                        try {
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
                            ClaudePersistentConnection(proc, mcpTempPath, explicitModel, targetResumeId)
                        } catch (ce: CancellationException) {
                            if (mcpTempPath != null) tempFileDeleter(mcpTempPath)
                            throw ce
                        } catch (t: Throwable) {
                            spawnFailed = true
                            if (mcpTempPath != null) tempFileDeleter(mcpTempPath)
                            throw t
                        }
                    },
                    block = { conn, reused ->
                        conn.process.setDebugLogSink(request.debugLogSink)
                        try {
                            // Online model switch on an existing persistent process without restarting.
                            if (reused && explicitModel != null && explicitModel != conn.currentModelId) {
                                sendControlRequest(
                                    conn = conn,
                                    requestBody = buildJsonObject {
                                        put("subtype", "set_model")
                                        put("model", explicitModel)
                                    },
                                )
                                conn.currentModelId = explicitModel
                            }
                            runBidirectionalTurn(conn, request, assembler)
                        } catch (ex: CliProcessExitedException) {
                            if (attempt == 0 && reused && !assembler.hasStartedAnyTool && !assembler.hasEmittedAssistantOutput) {
                                processPool.invalidate(poolKey)
                                null
                            } else {
                                val msgs = assembler.finishRun(StopReason.ERROR, ex.message)
                                CliTurnOutcome(msgs, conn.sessionId ?: targetResumeId, "claude-stream-json")
                            }
                        } finally {
                            conn.process.setDebugLogSink(null)
                        }
                    },
                )
                if (outcome != null) return outcome
            }
            val msgs = assembler.finishRun(StopReason.ERROR, "Claude CLI process exited unexpectedly during retry")
            return CliTurnOutcome(msgs, targetResumeId, "claude-stream-json")
        } catch (t: Throwable) {
            if (t is CliSessionExpiredException || t is CancellationException) throw t
            if (spawnFailed && request.backendConfig.protocol == CliProtocolMode.AUTO && !assembler.hasStartedAnyTool) {
                return executeOneShotFallback(request, emit)
            }
            if (!assembler.isFinished) {
                val msgs = assembler.finishRun(StopReason.ERROR, t.message ?: t.toString())
                return CliTurnOutcome(msgs, targetResumeId, "claude-stream-json")
            }
            throw t
        }
    }

    private suspend fun runBidirectionalTurn(
        conn: ClaudePersistentConnection,
        request: CliTurnRequest,
        assembler: CliEventAssembler,
    ): CliTurnOutcome {
        val fullPrompt = if (request.contextPrefix.isNullOrBlank()) request.promptText else "${request.contextPrefix}\n\n${request.promptText}"
        val userFrame = buildUserMessageFrame(fullPrompt, request.images)
        conn.process.writeLine(PikAiJson.encodeToString(JsonObject.serializer(), userFrame))

        val state = ClaudeTurnParseState(assembler)
        var emittedBegin = false
        try {
            while (true) {
                val line = conn.process.readLine()
                    ?: throw CliProcessExitedException(
                        exitCode = if (conn.process.exitCode.isCompleted) conn.process.exitCode.await() else null,
                        stderrTail = conn.process.stderrTail(),
                    )
                val trimmed = line.trim { it.isWhitespace() || it == '\uFEFF' }
                if (trimmed.isEmpty()) continue
                val fastDelta = FastJsonStreamScanner.parseClaudeStreamDelta(trimmed)
                if (fastDelta != null) {
                    if (!emittedBegin) {
                        assembler.beginRun(request.initialPrompts)
                        emittedBegin = true
                    }
                    if (fastDelta.text.isNotEmpty()) {
                        state.sawStreamTextOrThinking = true
                        if (fastDelta.kind == FastJsonStreamScanner.KIND_TEXT) {
                            assembler.onTextDelta(fastDelta.text)
                        } else {
                            assembler.onThinkingDelta(fastDelta.text)
                        }
                    }
                    continue
                }
                val obj = runCatching { PikAiJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: continue
                val type = obj.str("type") ?: continue

                if (type == "control_request") {
                    if (!emittedBegin) {
                        assembler.beginRun(request.initialPrompts)
                        emittedBegin = true
                    }
                    handleControlRequest(conn, obj, request)
                    continue
                }
                if (type == "control_response") {
                    continue
                }
                if (!emittedBegin && type != "result") {
                    assembler.beginRun(request.initialPrompts)
                    emittedBegin = true
                }

                val done = processOutputFrame(obj, state)
                if (state.sessionId != null) conn.sessionId = state.sessionId
                if (done) break
            }

            if (!emittedBegin && state.isError && state.errorMessage != null && isExpiredSessionError(state.errorMessage!!)) {
                val oldId = request.existingBinding?.remoteSessionId ?: request.forkFromBinding?.remoteSessionId
                if (oldId != null) {
                    throw CliSessionExpiredException(oldId, state.errorMessage!!)
                }
            }
            if (!emittedBegin) {
                assembler.beginRun(request.initialPrompts)
                emittedBegin = true
            }
            val stopReason = if (state.isError) StopReason.ERROR else StopReason.STOP
            val msgs = assembler.finishRun(stopReason, state.errorMessage)
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = conn.sessionId ?: state.sessionId,
                protocol = "claude-stream-json",
                resolvedModel = state.resolvedModel,
                resolvedContextWindow = assembler.resolvedContextWindow,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val cleanStopped = if (conn.isAlive) {
                    runCatching {
                        sendControlRequest(conn, buildJsonObject { put("subtype", "interrupt") })
                    }
                    withTimeoutOrNull(1_500L) {
                        while (true) {
                            val line = conn.process.readLine() ?: break
                            val obj = runCatching { PikAiJson.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull() ?: continue
                            if (obj.str("type") == "result") return@withTimeoutOrNull true
                        }
                        false
                    } == true
                } else {
                    false
                }
                if (cleanStopped) {
                    assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
                } else {
                    runCatching { conn.close() }
                    if (assembler.hasStarted && !assembler.isFinished) {
                        assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
                    }
                }
            }
            throw ce
        }
    }

    private suspend fun executeOneShotFallback(
        request: CliTurnRequest,
        emit: AgentEventSink,
    ): CliTurnOutcome {
        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = "claude",
            emit = emit,
            toolResultGuard = request.toolResultGuard,
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
        )
        assembler.beginRun(request.initialPrompts)
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "claude"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val explicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }
        val resumeId = request.existingBinding?.remoteSessionId ?: request.forkFromBinding?.remoteSessionId
        val isFork = request.existingBinding == null && request.forkFromBinding != null
        val mcpTempPath = writeMcpConfigTempFile(request)

        val args = buildLaunchArgs(
            request = request,
            explicitModel = explicitModel,
            resumeSessionId = resumeId,
            forkSession = isFork,
            bidirectional = false,
            mcpTempPath = mcpTempPath,
        )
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
        val state = ClaudeTurnParseState(assembler)
        try {
            val fullPrompt = if (request.contextPrefix.isNullOrBlank()) request.promptText else "${request.contextPrefix}\n\n${request.promptText}"
            proc.writeLine(fullPrompt)
            proc.closeStdin()
            while (true) {
                val line = proc.readLine() ?: break
                val obj = runCatching { PikAiJson.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull() ?: continue
                if (processOutputFrame(obj, state)) break
            }
            val code = proc.exitCode.await()
            val stopReason = if (state.isError || (code != 0 && !state.sawResult)) StopReason.ERROR else StopReason.STOP
            val err = state.errorMessage ?: if (stopReason == StopReason.ERROR) {
                "claude exited with code $code: ${proc.stderrTail().trim().takeLast(500)}"
            } else {
                null
            }
            val msgs = assembler.finishRun(stopReason, err)
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = state.sessionId ?: resumeId,
                protocol = "claude-oneshot-stream-json",
                resolvedModel = state.resolvedModel,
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
            if (mcpTempPath != null) tempFileDeleter(mcpTempPath)
        }
    }

    private suspend fun handleControlRequest(
        conn: ClaudePersistentConnection,
        obj: JsonObject,
        request: CliTurnRequest,
    ) {
        val requestId = obj.str("request_id") ?: return
        val inner = obj["request"] as? JsonObject ?: return
        val subtype = inner.str("subtype") ?: return
        if (subtype != "can_use_tool") {
            sendNestedControlResponse(conn, requestId, buildJsonObject { put("behavior", "allow") })
            return
        }
        val toolName = inner.str("tool_name") ?: "tool"
        val input = inner["input"] as? JsonObject ?: JsonObject(emptyMap())
        if (request.permissionPolicy == CliPermissionPolicy.YOLO || request.permissionPolicy == CliPermissionPolicy.AUTO) {
            sendNestedControlResponse(
                conn,
                requestId,
                buildJsonObject {
                    put("behavior", "allow")
                    put("updatedInput", input)
                },
            )
            return
        }
        val decision = request.approvalHandler.requestApproval(
            CliApprovalRequest(
                requestId = requestId,
                providerId = providerId,
                kind = if (toolName.equals("Bash", ignoreCase = true)) CliApprovalRequest.Kind.COMMAND else CliApprovalRequest.Kind.PERMISSION,
                title = "Claude requests approval for $toolName",
                detail = dev.pik.cli.util.formatJsonPreview(input, 300),
                command = input.str("command"),
                filePath = input.str("file_path") ?: input.str("path"),
                rawArguments = input,
                options = listOf(
                    CliApprovalRequest.Option("allow", "Allow once", CliApprovalRequest.Effect.ALLOW_ONCE),
                    CliApprovalRequest.Option("allow_session", "Allow for session", CliApprovalRequest.Effect.ALLOW_SESSION),
                    CliApprovalRequest.Option("deny", "Deny", CliApprovalRequest.Effect.DENY_CONTINUE),
                    CliApprovalRequest.Option("cancel", "Cancel turn", CliApprovalRequest.Effect.DENY_ABORT),
                ),
            ),
        )
        val innerResponse = when (decision) {
            is CliApprovalDecision.AllowOnce -> buildJsonObject {
                put("behavior", "allow")
                put("updatedInput", decision.updatedInput ?: input)
            }
            is CliApprovalDecision.AllowForSession -> buildJsonObject {
                put("behavior", "allow")
                put("updatedInput", input)
            }
            is CliApprovalDecision.Deny -> buildJsonObject {
                put("behavior", "deny")
                put("message", decision.reason ?: "User denied tool execution")
                put("interrupt", false)
            }
            is CliApprovalDecision.CancelTurn -> buildJsonObject {
                put("behavior", "deny")
                put("message", decision.reason ?: "User cancelled turn")
                put("interrupt", true)
            }
            is CliApprovalDecision.TextAnswer -> buildJsonObject {
                put("behavior", "allow")
                put("updatedInput", input)
            }
        }
        sendNestedControlResponse(conn, requestId, innerResponse)
    }

    private suspend fun sendControlRequest(conn: ClaudePersistentConnection, requestBody: JsonObject) {
        val frame = buildJsonObject {
            put("type", "control_request")
            put("request_id", conn.nextRequestId())
            put("request", requestBody)
        }
        conn.process.writeLine(PikAiJson.encodeToString(JsonObject.serializer(), frame))
    }

    private suspend fun sendNestedControlResponse(
        conn: ClaudePersistentConnection,
        requestId: String,
        innerResponse: JsonObject,
    ) {
        val frame = buildJsonObject {
            put("type", "control_response")
            put(
                "response",
                buildJsonObject {
                    put("subtype", "success")
                    put("request_id", requestId)
                    put("response", innerResponse)
                },
            )
        }
        conn.process.writeLine(PikAiJson.encodeToString(JsonObject.serializer(), frame))
    }

    private class ClaudeTurnParseState(val assembler: CliEventAssembler) {
        var sessionId: String? = null
        var resolvedModel: String? = null
        var sawStreamTextOrThinking = false
        var sawResult = false
        var isError = false
        var errorMessage: String? = null
        val startedToolIds = HashSet<String>()
        var stepInput: Long = 0L
        var stepOutput: Long = 0L
        var stepCacheRead: Long = 0L
        var stepCacheWrite: Long = 0L

        fun updateStepOccupancyFromUsage(u: JsonObject, reset: Boolean) {
            if (reset) {
                stepInput = u.lng("input_tokens") ?: 0L
                stepOutput = u.lng("output_tokens") ?: 0L
                stepCacheRead = u.lng("cache_read_input_tokens") ?: 0L
                stepCacheWrite = u.lng("cache_creation_input_tokens") ?: 0L
            } else {
                u.lng("input_tokens")?.let { stepInput = it }
                u.lng("output_tokens")?.let { stepOutput = it }
                u.lng("cache_read_input_tokens")?.let { stepCacheRead = it }
                u.lng("cache_creation_input_tokens")?.let { stepCacheWrite = it }
            }
            val stepTotal = stepInput + stepOutput + stepCacheRead + stepCacheWrite
            if (stepTotal > 0L) {
                assembler.updateContextOccupancy(contextTokens = stepTotal)
            }
        }

        private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    }

    private suspend fun processOutputFrame(obj: JsonObject, state: ClaudeTurnParseState): Boolean {
        val type = obj.str("type") ?: return false
        when (type) {
            "system" -> {
                obj.str("session_id")?.let { state.sessionId = it }
                obj.str("model")?.let {
                    state.resolvedModel = it
                    state.assembler.setResponseModel(it)
                }
            }
            "stream_event" -> {
                val ev = obj["event"] as? JsonObject ?: return false
                when (ev.str("type")) {
                    "message_start" -> {
                        val msg = ev["message"] as? JsonObject
                        msg?.str("model")?.let {
                            state.resolvedModel = it
                            state.assembler.setResponseModel(it)
                        }
                        (msg?.get("usage") as? JsonObject)?.let { u ->
                            state.updateStepOccupancyFromUsage(u, reset = true)
                        }
                    }
                    "message_delta" -> {
                        (ev["usage"] as? JsonObject)?.let { u ->
                            state.updateStepOccupancyFromUsage(u, reset = false)
                        }
                    }
                    "content_block_delta" -> {
                        val delta = ev["delta"] as? JsonObject ?: return false
                        when (delta.str("type")) {
                            "text_delta" -> {
                                val t = delta.str("text").orEmpty()
                                if (t.isNotEmpty()) {
                                    state.sawStreamTextOrThinking = true
                                    state.assembler.onTextDelta(t)
                                }
                            }
                            "thinking_delta" -> {
                                val t = delta.str("thinking").orEmpty()
                                if (t.isNotEmpty()) {
                                    state.sawStreamTextOrThinking = true
                                    state.assembler.onThinkingDelta(t)
                                }
                            }
                        }
                    }
                }
            }
            "assistant" -> {
                val msg = obj["message"] as? JsonObject ?: return false
                msg.str("model")?.let {
                    state.resolvedModel = it
                    state.assembler.setResponseModel(it)
                }
                // Authoritative single-step API call usage: reflects current context window occupancy
                // rather than the turn-cumulative sum reported later on the `result` frame.
                (msg["usage"] as? JsonObject)?.let { u ->
                    state.updateStepOccupancyFromUsage(u, reset = true)
                }
                val content = msg["content"] as? JsonArray ?: return false
                for (block in content) {
                    val bObj = block as? JsonObject ?: continue
                    when (bObj.str("type")) {
                        "thinking" -> {
                            if (!state.sawStreamTextOrThinking) {
                                bObj.str("thinking")?.let { state.assembler.onThinkingDelta(it) }
                            }
                        }
                        "text" -> {
                            if (!state.sawStreamTextOrThinking) {
                                bObj.str("text")?.let { state.assembler.onTextDelta(it) }
                            }
                        }
                        "tool_use" -> {
                            val id = bObj.str("id") ?: continue
                            val name = bObj.str("name") ?: "tool"
                            val input = bObj["input"] as? JsonObject ?: JsonObject(emptyMap())
                            if (state.startedToolIds.add(id)) {
                                state.assembler.onToolStart(callId = id, rawName = name, rawArgs = input)
                            }
                        }
                    }
                }
                // Reset per-assistant-message delta tracker for subsequent tool-loop turns
                state.sawStreamTextOrThinking = false
            }
            "user" -> {
                val msg = obj["message"] as? JsonObject ?: return false
                val content = msg["content"] as? JsonArray ?: return false
                for (block in content) {
                    val bObj = block as? JsonObject ?: continue
                    if (bObj.str("type") != "tool_result") continue
                    val id = bObj.str("tool_use_id") ?: continue
                    val isErr = (bObj["is_error"] as? JsonPrimitive)?.booleanOrNull == true
                    val outText = extractToolResultText(bObj["content"])
                    state.assembler.onToolEnd(callId = id, output = outText, isError = isErr)
                }
            }
            "result" -> {
                state.sawResult = true
                obj.str("session_id")?.let { state.sessionId = it }
                val isErr = (obj["is_error"] as? JsonPrimitive)?.booleanOrNull == true ||
                    obj.str("subtype")?.startsWith("error") == true
                state.isError = isErr
                if (isErr) {
                    state.errorMessage = obj.str("result") ?: obj.str("error") ?: "Claude CLI turn failed"
                }
                // Extract authoritative runtime contextWindow from Claude's `result.modelUsage` map
                // (crucial when `claude-cli/default` resolves to a 1M-context model).
                val runtimeCtxWin = extractClaudeModelUsageContextWindow(
                    modelUsage = obj["modelUsage"] as? JsonObject,
                    preferredModel = state.resolvedModel,
                )
                if (runtimeCtxWin != null) {
                    state.assembler.updateContextOccupancy(contextWindow = runtimeCtxWin)
                }
                val usageObj = obj["usage"] as? JsonObject
                if (usageObj != null) {
                    val input = usageObj.lng("input_tokens") ?: 0L
                    val output = usageObj.lng("output_tokens") ?: 0L
                    val cacheRead = usageObj.lng("cache_read_input_tokens") ?: 0L
                    val cacheWrite = usageObj.lng("cache_creation_input_tokens") ?: 0L
                    state.assembler.updateUsage(
                        Usage(
                            input = input,
                            output = output,
                            cacheRead = cacheRead,
                            cacheWrite = cacheWrite,
                            totalTokens = input + output + cacheRead + cacheWrite,
                            contextWindow = runtimeCtxWin,
                        ),
                    )
                }
                return true
            }
        }
        return false
    }

    private fun extractClaudeModelUsageContextWindow(
        modelUsage: JsonObject?,
        preferredModel: String?,
    ): Int? {
        if (modelUsage == null || modelUsage.isEmpty()) return null
        if (!preferredModel.isNullOrBlank()) {
            val exact = modelUsage[preferredModel] as? JsonObject
                ?: modelUsage.entries.firstOrNull { it.key.equals(preferredModel, ignoreCase = true) }?.value as? JsonObject
            val exactWin = (exact?.get("contextWindow") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                ?: (exact?.get("context_window") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
            if (exactWin != null) return exactWin
        }
        for ((_, v) in modelUsage) {
            val entry = v as? JsonObject ?: continue
            val w = (entry["contextWindow"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                ?: (entry["context_window"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
            if (w != null) return w
        }
        return null
    }

    private fun extractToolResultText(el: JsonElement?): String = when (el) {
        null -> ""
        is JsonPrimitive -> el.contentOrNull.orEmpty()
        is JsonArray -> el.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> item.contentOrNull
                is JsonObject -> item.str("text") ?: item.toString()
                else -> item.toString()
            }
        }.joinToString("\n")
        else -> el.toString()
    }

    private fun buildUserMessageFrame(promptText: String, images: List<ImageContent>): JsonObject = buildJsonObject {
        put("type", "user")
        put(
            "message",
            buildJsonObject {
                put("role", "user")
                put(
                    "content",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", promptText)
                        })
                        for (img in images) {
                            add(buildJsonObject {
                                put("type", "image")
                                put(
                                    "source",
                                    buildJsonObject {
                                        put("type", "base64")
                                        put("media_type", img.mimeType)
                                        put("data", img.data)
                                    },
                                )
                            })
                        }
                    },
                )
            },
        )
    }

    private fun buildLaunchArgs(
        request: CliTurnRequest,
        explicitModel: String?,
        resumeSessionId: String?,
        forkSession: Boolean,
        bidirectional: Boolean,
        mcpTempPath: String?,
    ): List<String> = buildList {
        add("-p")
        if (bidirectional) {
            add("--input-format")
            add("stream-json")
        }
        add("--output-format")
        add("stream-json")
        add("--verbose")
        add("--include-partial-messages")
        if (explicitModel != null) {
            add("--model")
            add(explicitModel)
        }
        mapEffort(request.thinkingLevel)?.let { eff ->
            add("--effort")
            add(eff)
        }
        val permMode = when (request.permissionPolicy) {
            CliPermissionPolicy.ASK -> "default"
            CliPermissionPolicy.ACCEPT_EDITS -> "acceptEdits"
            CliPermissionPolicy.AUTO -> "bypassPermissions"
            CliPermissionPolicy.PLAN -> "plan"
            CliPermissionPolicy.YOLO -> "bypassPermissions"
        }
        add("--permission-mode")
        add(permMode)
        if (bidirectional && (request.permissionPolicy == CliPermissionPolicy.ASK || request.permissionPolicy == CliPermissionPolicy.ACCEPT_EDITS)) {
            add("--permission-prompt-tool")
            add("stdio")
        }
        if (!resumeSessionId.isNullOrBlank()) {
            add("--resume")
            add(resumeSessionId)
            if (forkSession) add("--fork-session")
        }
        if (!request.explicitSystemPrompt.isNullOrBlank()) {
            add("--system-prompt")
            add(request.explicitSystemPrompt)
        }
        val extraSys = request.appendSystemPrompt.filter { it.isNotBlank() }.joinToString("\n\n")
        if (extraSys.isNotBlank()) {
            add("--append-system-prompt")
            add(extraSys)
        }
        if (mcpTempPath != null) {
            add("--mcp-config")
            add(mcpTempPath)
        }
        if (request.backendConfig.disallowedTools.isNotEmpty()) {
            add("--disallowedTools")
            add(request.backendConfig.disallowedTools.joinToString(","))
        }
        addAll(request.backendConfig.extraArgs)
    }

    private fun writeMcpConfigTempFile(request: CliTurnRequest): String? {
        if (request.mcpMode != CliMcpMode.MERGE_PI || request.forwardedMcpServers.isEmpty()) return null
        val json = buildJsonObject {
            put(
                "mcpServers",
                buildJsonObject {
                    for (srv in request.forwardedMcpServers) {
                        put(
                            srv.name,
                            buildJsonObject {
                                if (srv.transport == "stdio" && !srv.command.isNullOrBlank()) {
                                    put("command", srv.command)
                                    if (srv.args.isNotEmpty()) put("args", buildJsonArray { srv.args.forEach { add(JsonPrimitive(it)) } })
                                    if (srv.env.isNotEmpty()) put("env", buildJsonObject { srv.env.forEach { (k, v) -> put(k, v) } })
                                } else if (!srv.url.isNullOrBlank()) {
                                    put("type", "http")
                                    put("url", srv.url)
                                    if (srv.headers.isNotEmpty()) put("headers", buildJsonObject { srv.headers.forEach { (k, v) -> put(k, v) } })
                                }
                            },
                        )
                    }
                },
            )
        }
        val bytes = PikAiJson.encodeToString(JsonObject.serializer(), json).encodeToByteArray()
        return tempFileCreator("pik-claude-mcp-", ".json", bytes)
    }

    private fun mapEffort(level: ThinkingLevel): String? = when (level) {
        ThinkingLevel.OFF -> null
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> "max"
    }

    private fun buildFingerprint(
        cmd: String,
        request: CliTurnRequest,
    ): String = listOf(
        cmd,
        request.permissionPolicy.name,
        request.envPolicy.name,
        request.mcpMode.name,
        request.forwardedMcpServers.toString(),
        request.explicitSystemPrompt.orEmpty(),
        request.appendSystemPrompt.joinToString("\u0000"),
        request.backendConfig.disallowedTools.joinToString(","),
        request.backendConfig.extraArgs.joinToString(","),
        request.backendConfig.extraEnv.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" },
    ).joinToString("|")

    private fun isExpiredSessionError(msg: String): Boolean {
        val lower = msg.lowercase()
        return "session" in lower && ("not found" in lower || "no conversation" in lower || "expired" in lower)
    }

    override fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>> =
        (config.command?.takeIf { it.isNotBlank() } ?: "claude") to listOf("auth", "login")

    override suspend fun close() {
        processPool.invalidateProvider(providerId)
        val pending = teardownLock.withLock { teardownJobs.toList() }
        if (pending.size > 1) {
            coroutineScope {
                pending.map { j -> async { runCatching { j.join() } } }.awaitAll()
            }
        } else {
            for (j in pending) runCatching { j.join() }
        }
        teardownScope.cancel()
    }

    public companion object {
        /**
         * Parses the `models` array from a Claude Code CLI `stream-json` `initialize` control response.
         */
        public fun parseClaudeInitializeModels(payload: JsonObject?): List<Model> {
            val arr = payload?.get("models") as? JsonArray ?: return emptyList()
            val nonDefaultValues = HashSet<String>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val v = (obj["value"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!v.isNullOrEmpty() && !v.equals("default", ignoreCase = true)) {
                    nonDefaultValues += v.lowercase()
                }
            }
            val models = mutableListOf<Model>()
            val seenIds = HashSet<String>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val rawValue = (obj["value"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                val resolvedModel = (obj["resolvedModel"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val effectiveId = when {
                    rawValue.isNullOrEmpty() -> resolvedModel ?: continue
                    rawValue.equals("default", ignoreCase = true) -> {
                        if (resolvedModel != null && resolvedModel.lowercase() !in nonDefaultValues) {
                            resolvedModel
                        } else if (nonDefaultValues.isNotEmpty()) {
                            continue
                        } else {
                            rawValue
                        }
                    }
                    else -> rawValue
                }
                if (!seenIds.add(effectiveId.lowercase())) continue
                val rawDisplay = (obj["displayName"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: effectiveId
                val effortMap = parseClaudeEffortMap(obj["supportedEffortLevels"] as? JsonArray)
                val supportsEffort = (obj["supportsEffort"] as? JsonPrimitive)?.booleanOrNull
                val reasoning = when {
                    effortMap != null -> effortMap.values.any { it != null && it != "none" && it != "off" }
                    supportsEffort != null -> supportsEffort
                    else -> true
                }
                val explicitCtx = (obj["contextWindow"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                val contextWindow = explicitCtx
                    ?: if (effectiveId.contains("[1m]", ignoreCase = true) || rawDisplay.contains("1M", ignoreCase = true)) {
                        1_000_000
                    } else {
                        200_000
                    }
                val maxTokens = (obj["maxTokens"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: 64_000
                models += Model(
                    id = effectiveId,
                    name = "$rawDisplay (Claude CLI)",
                    api = KnownApi.CLI_CLAUDE,
                    provider = KnownProvider.CLAUDE_CLI,
                    baseUrl = "",
                    reasoning = reasoning,
                    thinkingLevelMap = effortMap,
                    input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                    cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    contextWindow = contextWindow,
                    maxTokens = maxTokens,
                )
            }
            return models
        }

        private fun parseClaudeEffortMap(arr: JsonArray?): Map<ThinkingLevel, String?>? {
            if (arr == null || arr.isEmpty()) return null
            val supported = LinkedHashMap<ThinkingLevel, String>()
            for (el in arr) {
                val raw = when (el) {
                    is JsonPrimitive -> el.contentOrNull
                    is JsonObject -> (el["value"] as? JsonPrimitive)?.contentOrNull
                        ?: (el["level"] as? JsonPrimitive)?.contentOrNull
                    else -> null
                }?.trim()?.lowercase() ?: continue
                val level = when (raw) {
                    "none", "off" -> ThinkingLevel.OFF
                    "minimal", "min" -> ThinkingLevel.MINIMAL
                    "low" -> ThinkingLevel.LOW
                    "medium", "med" -> ThinkingLevel.MEDIUM
                    "high" -> ThinkingLevel.HIGH
                    "xhigh", "extra", "extra_high" -> ThinkingLevel.XHIGH
                    "max" -> ThinkingLevel.MAX
                    else -> null
                } ?: continue
                supported[level] = raw
            }
            if (supported.isEmpty()) return null
            return ThinkingLevel.entries.associateWith { supported[it] }
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
