package dev.pik.cli.driver

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.CliProcessExitedException
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.DefaultLineProcessFactory
import dev.pik.cli.process.FastJsonStreamScanner
import dev.pik.cli.process.JsonRpcRemoteException
import dev.pik.cli.process.JsonRpcStdioClient
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.process.cliCurrentWorkingDir
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.resolveCliExecutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/**
 * Generic Agent Client Protocol (ACP) JSON-RPC 2.0 CLI driver.
 * Used directly for custom ACP backends (`cliBackends.customAcp`) and extended by [AgyCliDriver].
 */
public open class AcpCliDriver(
    override val providerId: String = KnownProvider.ACP_CLI,
    override val api: String = KnownApi.CLI_ACP,
    protected val defaultCommand: String = "acp",
    protected val defaultLaunchArgs: List<String> = emptyList(),
    protected val protocolLabel: String = "acp",
    protected val processPool: CliProcessPool,
    protected val processFactory: LineProcessFactory = DefaultLineProcessFactory,
    protected val executableResolver: (String, String?) -> String? = ::resolveCliExecutable,
    protected val platformSupported: () -> Boolean = ::isCliProcessSupported,
    protected val clientVersion: String = "1.1.0",
    protected val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    supportsSessionForkCapability: Boolean = false,
) : CliDriver {

    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        executesToolsExternally = true,
        managesOwnCompaction = true,
        managesOwnRetries = true,
        supportsLiveSteer = false,
        supportsGracefulInterrupt = true,
        supportsSessionResume = true,
        supportsSessionFork = supportsSessionForkCapability,
        supportsTurnLevelFork = false,
        supportsNativeCompact = false,
        supportsImages = true,
        supportsMcpPassthrough = true,
    )

    protected class ActiveAcpSink(
        val assembler: CliEventAssembler,
        val request: CliTurnRequest,
        val sessionId: String,
    )

    protected data class PrewarmedAcpSession(
        val sessionId: String,
        val cwd: String,
        val mcpFingerprint: String,
        val systemPromptFingerprint: String,
        val currentModel: String?,
        val configOptions: Map<String, AcpProtocol.AcpConfigOption>,
    )

    protected class AcpConnection(
        val client: JsonRpcStdioClient,
        val scope: CoroutineScope,
        val supportsLoadSession: Boolean,
        val supportsResumeSession: Boolean = false,
        val supportsForkSession: Boolean = false,
        val supportsCloseSession: Boolean = false,
        val supportsNativeSystemPromptAppend: Boolean = false,
        val serverVersion: String? = null,
    ) : PooledCliResource {
        @Volatile var activeSink: ActiveAcpSink? = null
        @Volatile var prewarmedSession: PrewarmedAcpSession? = null
        @Volatile var cachedDiscoveredModels: List<Model>? = null
        @Volatile var cachedDiscoveredModelsAtMs: Long = 0L

        fun updateCachedDiscoveredModels(models: List<Model>) {
            cachedDiscoveredModels = models
            cachedDiscoveredModelsAtMs = currentTimeMillis()
        }

        fun freshCachedDiscoveredModels(ttlMs: Long = WARM_MODELS_CACHE_TTL_MS): List<Model>? =
            cachedDiscoveredModels?.takeIf {
                it.isNotEmpty() && (currentTimeMillis() - cachedDiscoveredModelsAtMs) < ttlMs
            }
        val liveSessions: MutableSet<String> = LinkedHashSet()
        val sessionModels: MutableMap<String, String> = LinkedHashMap()
        val sessionConfigOptions: MutableMap<String, Map<String, AcpProtocol.AcpConfigOption>> = LinkedHashMap()

        override val isAlive: Boolean
            get() = !client.isClosed

        override suspend fun close() {
            activeSink = null
            val unclaimed = prewarmedSession
            prewarmedSession = null
            if (unclaimed != null && supportsCloseSession && !client.isClosed) {
                runCatching {
                    withTimeoutOrNull(400L) {
                        client.request(
                            "session/close",
                            buildJsonObject { put("sessionId", unclaimed.sessionId) },
                            timeoutMs = 400L,
                        )
                    }
                }
            }
            runCatching { client.close() }
            scope.cancel()
        }
    }

    override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus {
        if (!platformSupported()) {
            return CliProbeStatus(providerId, CliAvailabilityState.UNSUPPORTED_PLATFORM, detail = "Subprocess unsupported on this platform")
        }
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: defaultCommand
        val exe = executableResolver(cmd, null)
            ?: return CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED, detail = "'$cmd' not found on PATH")
        return CliProbeStatus(providerId, CliAvailabilityState.READY, exe, protocol = protocolLabel, detail = "ACP executable found")
    }

    private val teardownLock: PikLock = createPikLock()
    private val teardownJobs = LinkedHashSet<Job>()
    private val teardownScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
    private val prewarmLock: PikLock = createPikLock()
    private var inFlightPrewarm: CompletableDeferred<Boolean>? = null

    /**
     * If a background [prewarm] is currently bootstrapping an ACP process for this driver,
     * awaits its completion so concurrent [discoverModels] / [probeStatus] callers share that
     * single process instead of spawning a second CLI subprocess.
     */
    protected suspend fun awaitInFlightPrewarm() {
        val pending = prewarmLock.withLock { inFlightPrewarm } ?: return
        runCatching { pending.await() }
    }

    private fun combineSystemPrompts(
        explicitSystemPrompt: String?,
        appendSystemPrompt: List<String>,
    ): String? {
        val parts = buildList {
            explicitSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            for (item in appendSystemPrompt) {
                item.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("\n\n")
    }

    private fun fingerprintMcpServers(servers: List<CliMcpServerSpec>): String {
        if (servers.isEmpty()) return ""
        return servers.joinToString(";") { srv ->
            val envStr = if (srv.env.isEmpty()) "" else srv.env.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            val hdrStr = if (srv.headers.isEmpty()) "" else srv.headers.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            "${srv.name}|${srv.transport}|${srv.command.orEmpty()}|${srv.args.joinToString(",")}|${srv.url.orEmpty()}|$envStr|$hdrStr"
        }
    }

    private fun createAcpJsonRpcClient(
        process: dev.pik.cli.process.StdioLineProcess,
        scope: CoroutineScope,
        holderProvider: () -> AcpConnection?,
    ): JsonRpcStdioClient = JsonRpcStdioClient(
        process = process,
        scope = scope,
        includeJsonRpcVersion = true,
        onNotification = { method, params ->
            if (method == "session/update") {
                val obj = params as? JsonObject
                if (obj != null) {
                    val conn = holderProvider()
                    val notifSid = obj.str("sessionId")
                    val update = obj["update"] as? JsonObject ?: obj
                    if (update.str("sessionUpdate") == "config_option_update" && notifSid != null && conn != null) {
                        val updatedCfg = AcpProtocol.parseConfigOptions(update)
                        if (updatedCfg.isNotEmpty()) {
                            conn.sessionConfigOptions[notifSid] = updatedCfg
                        }
                    }
                    val sink = conn?.activeSink
                    if (sink != null && (notifSid == null || notifSid == sink.sessionId)) {
                        AcpProtocol.handleSessionUpdate(obj, sink.assembler)
                    }
                }
            }
        },
        onServerRequest = { _, method, params ->
            val sink = holderProvider()?.activeSink
                ?: throw JsonRpcRemoteException(-32000, "No active ACP turn for $method")
            handleAcpServerRequest(method, params as? JsonObject, sink)
        },
        onRawLineFastPath = { trimmed ->
            val sink = holderProvider()?.activeSink
            if (sink == null) {
                FastJsonStreamScanner.isIgnorableIdleAcpNotification(trimmed)
            } else {
                val fast = FastJsonStreamScanner.parseAcpDeltaNotification(trimmed, sink.sessionId)
                    ?: return@JsonRpcStdioClient false
                when (fast.kind) {
                    FastJsonStreamScanner.KIND_TEXT -> if (fast.text.isNotEmpty()) sink.assembler.onTextDelta(fast.text)
                    FastJsonStreamScanner.KIND_THINKING -> if (fast.text.isNotEmpty()) sink.assembler.onThinkingDelta(fast.text)
                    else -> Unit // valid notification for another sessionId -> ignore
                }
                true
            }
        },
    )

    private fun launchAsyncTeardown(
        client: JsonRpcStdioClient,
        clientScope: CoroutineScope,
        pendingCloseJob: Job? = null,
    ) {
        val job = teardownScope.launch(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) {
                if (pendingCloseJob != null) {
                    runCatching { withTimeoutOrNull(500L) { pendingCloseJob.join() } }
                }
                runCatching { client.close(graceMs = 50L, destroyGraceMs = 500L) }
                clientScope.cancel()
            }
        }
        teardownLock.withLock { teardownJobs.add(job) }
        job.invokeOnCompletion { teardownLock.withLock { teardownJobs.remove(job) } }
        job.start()
    }

    private fun buildPoolFingerprint(
        cmd: String,
        launchArgs: List<String>,
        envPolicy: CliEnvPolicy,
        permissionPolicy: CliPermissionPolicy,
        extraEnv: Map<String, String>,
    ): String {
        val envSuffix = if (extraEnv.isEmpty()) "" else extraEnv.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        return "$cmd|${launchArgs.joinToString(",")}|$envPolicy|$permissionPolicy|$envSuffix"
    }

    protected open fun parseModelsFromAcpSession(sessionPayload: JsonObject?): List<Model> {
        val label = providerId.removePrefix("acp-").ifBlank { protocolLabel }
        return AcpProtocol.parseDiscoveredModels(
            sessionPayload = sessionPayload,
            providerId = providerId,
            api = api,
            displaySuffix = "$label (ACP CLI)",
        )
    }

    protected suspend fun tryDiscoverModelsFromWarmPool(forceRefresh: Boolean = false): List<Model>? =
        processPool.tryWithIdleResource<AcpConnection, List<Model>>(
            providerId = providerId,
            block = { conn ->
                if (!forceRefresh) {
                    conn.freshCachedDiscoveredModels()?.let { return@tryWithIdleResource it }
                }
                val discoveryCwd = cliCurrentWorkingDir()
                val sessionRes = runCatching {
                    conn.client.request(
                        "session/new",
                        AcpProtocol.buildSessionNewParams(discoveryCwd, emptyList()),
                        timeoutMs = 8_000L,
                    ) as? JsonObject
                }.getOrNull() ?: return@tryWithIdleResource emptyList()
                val models = parseModelsFromAcpSession(sessionRes)
                if (models.isNotEmpty()) conn.updateCachedDiscoveredModels(models)
                val sid = sessionRes.str("sessionId")
                if (sid != null) {
                    val parsedCfg = AcpProtocol.parseConfigOptions(sessionRes)
                    if (conn.prewarmedSession == null && conn.liveSessions.isEmpty()) {
                        val curModel = (sessionRes["models"] as? JsonObject)?.str("currentModelId")
                            ?: parsedCfg["model"]?.currentValue
                        conn.prewarmedSession = PrewarmedAcpSession(
                            sessionId = sid,
                            cwd = discoveryCwd,
                            mcpFingerprint = "",
                            systemPromptFingerprint = "",
                            currentModel = curModel,
                            configOptions = parsedCfg,
                        )
                    } else if (conn.supportsCloseSession) {
                        runCatching {
                            conn.client.request(
                                "session/close",
                                buildJsonObject { put("sessionId", sid) },
                                timeoutMs = 1_000L,
                            )
                        }
                    }
                }
                models
            },
        )?.takeIf { it.isNotEmpty() }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> =
        discoverModels(config, forceRefresh = false)

    override suspend fun discoverModels(
        config: SingleCliBackendConfig,
        forceRefresh: Boolean,
    ): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: defaultCommand
        val exe = executableResolver(cmd, null) ?: return emptyList()
        tryDiscoverModelsFromWarmPool(forceRefresh = forceRefresh)?.let { return it }
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
        var client: JsonRpcStdioClient? = null
        var handedOff = false
        return try {
            val proc = processFactory.spawn(
                LineProcessOptions(
                    command = exe,
                    args = defaultLaunchArgs + config.extraArgs,
                    env = envPlan.overrideEnv,
                    removeEnvKeys = envPlan.removeKeys,
                ),
            )
            client = JsonRpcStdioClient(process = proc, scope = scope, includeJsonRpcVersion = true)
            val initRes = client.request(
                "initialize",
                AcpProtocol.buildInitializeParams("pik", clientVersion),
                timeoutMs = 8_000L,
            ) as? JsonObject
            val discoveryCwd = cliCurrentWorkingDir()
            val sessionRes = client.request(
                "session/new",
                AcpProtocol.buildSessionNewParams(discoveryCwd, emptyList()),
                timeoutMs = 8_000L,
            ) as? JsonObject
            val sessionId = sessionRes?.str("sessionId")
            val models = parseModelsFromAcpSession(sessionRes)
            val closeJob = if (sessionId != null && AcpProtocol.supportsCloseSession(initRes)) {
                // UNDISPATCHED flushes `session/close` to stdin before returning without stalling on reply.
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        client.request(
                            "session/close",
                            buildJsonObject { put("sessionId", sessionId) },
                            timeoutMs = 1_000L,
                        )
                    }
                }
            } else {
                null
            }
            launchAsyncTeardown(client, scope, closeJob)
            handedOff = true
            models
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        } finally {
            if (!handedOff) {
                withContext(NonCancellable) {
                    runCatching { client?.close(graceMs = 50L, destroyGraceMs = 500L) }
                    scope.cancel()
                }
            }
        }
    }

    protected open fun buildAcpLaunchArgs(request: CliTurnRequest): List<String> =
        defaultLaunchArgs + request.backendConfig.extraArgs

    override suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome = executeAcpTurn(request, emit)

    protected suspend fun executeAcpTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onHandshakeFailure: (suspend () -> CliTurnOutcome)? = null,
    ): CliTurnOutcome {
        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = providerId.removeSuffix("-cli"),
            emit = emit,
            toolResultGuard = request.toolResultGuard,
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
        )
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: defaultCommand
        val launchArgs = buildAcpLaunchArgs(request)
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = request.cwd,
            configFingerprint = buildPoolFingerprint(cmd, launchArgs, request.envPolicy, request.permissionPolicy, request.backendConfig.extraEnv),
        )

        var handshakeFailed = false
        try {
            for (attempt in 0..1) {
                val outcome = processPool.withResource<AcpConnection, CliTurnOutcome?>(
                    key = poolKey,
                    create = {
                        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
                        var holder: AcpConnection? = null
                        val proc = processFactory.spawn(
                            LineProcessOptions(
                                command = cmd,
                                args = launchArgs,
                                cwd = request.cwd,
                                env = envPlan.overrideEnv,
                                removeEnvKeys = envPlan.removeKeys,
                                debugLogSink = request.debugLogSink,
                            ),
                        )
                        val client = createAcpJsonRpcClient(proc, scope) { holder }
                        val initRes = try {
                            client.request(
                                "initialize",
                                AcpProtocol.buildInitializeParams("pik", clientVersion),
                                timeoutMs = 15_000L,
                            ) as? JsonObject
                        } catch (ce: CancellationException) {
                            withContext(NonCancellable) { runCatching { client.close() } }
                            scope.cancel()
                            throw ce
                        } catch (t: Throwable) {
                            handshakeFailed = true
                            withContext(NonCancellable) { runCatching { client.close() } }
                            scope.cancel()
                            throw t
                        }
                        val conn = AcpConnection(
                            client = client,
                            scope = scope,
                            supportsLoadSession = AcpProtocol.supportsLoadSession(initRes),
                            supportsResumeSession = AcpProtocol.supportsResumeSession(initRes),
                            supportsForkSession = AcpProtocol.supportsForkSession(initRes),
                            supportsCloseSession = AcpProtocol.supportsCloseSession(initRes),
                            supportsNativeSystemPromptAppend = AcpProtocol.supportsAntigravitySystemPromptAppend(initRes),
                            serverVersion = parseInitServerVersion(initRes),
                        )
                        holder = conn
                        conn
                    },
                    block = { conn, reused ->
                        conn.client.setDebugLogSink(request.debugLogSink)
                        try {
                            runAcpSessionTurn(conn, request, assembler)
                        } catch (ex: CliProcessExitedException) {
                            if (attempt == 0 && reused && !assembler.hasStartedAnyTool && !assembler.hasEmittedAssistantOutput) {
                                processPool.invalidate(poolKey)
                                null
                            } else {
                                val msgs = assembler.finishRun(StopReason.ERROR, ex.message)
                                CliTurnOutcome(msgs, request.existingBinding?.remoteSessionId, protocolLabel)
                            }
                        } finally {
                            conn.client.setDebugLogSink(null)
                        }
                    },
                )
                if (outcome != null) return outcome
            }
            val msgs = assembler.finishRun(StopReason.ERROR, "ACP process exited unexpectedly during retry")
            return CliTurnOutcome(msgs, request.existingBinding?.remoteSessionId, protocolLabel)
        } catch (t: Throwable) {
            if (t is CliSessionExpiredException || t is CancellationException) throw t
            if (handshakeFailed && onHandshakeFailure != null && !assembler.hasStartedAnyTool) {
                return onHandshakeFailure()
            }
            if (!assembler.isFinished) {
                val msgs = assembler.finishRun(StopReason.ERROR, t.message ?: t.toString())
                return CliTurnOutcome(msgs, request.existingBinding?.remoteSessionId, protocolLabel)
            }
            throw t
        }
    }

    /**
     * Subclasses (such as [AgyCliDriver]) can normalize legacy effort-suffixed model IDs
     * (e.g. `gemini-4-neon-xhigh` -> `"gemini-4-neon" to ThinkingLevel.XHIGH`) before issuing
     * ACP `session/set_config_option` calls.
     */
    protected open fun normalizeRequestedModelAndEffort(
        modelId: String?,
        requestedLevel: ThinkingLevel,
    ): Pair<String?, ThinkingLevel?> = modelId to null

    private suspend fun applyAcpSessionConfig(
        conn: AcpConnection,
        sessionId: String,
        rawModelId: String?,
        requestedThinkingLevel: ThinkingLevel,
        modelReasoning: Boolean,
        permissionPolicy: CliPermissionPolicy,
        fallbackCurrentModel: String?,
        allowLegacySetModelFallback: Boolean,
    ): String? {
        val rawExplicitModel = rawModelId?.takeUnless { it.isBlank() || it.equals("default", ignoreCase = true) }
        val (normalizedModel, explicitSuffixEffort) = normalizeRequestedModelAndEffort(rawExplicitModel, requestedThinkingLevel)
        var configOptions = conn.sessionConfigOptions[sessionId].orEmpty()

        // 1. Apply model selection via standard ACP `session/set_config_option` when supported,
        //    falling back to `session/set_model` for agents that only advertise `models`.
        if (normalizedModel != null) {
            val modelOpt = configOptions["model"]
            if (modelOpt != null) {
                if (!normalizedModel.equals(modelOpt.currentValue, ignoreCase = true)) {
                    val res = runCatching {
                        conn.client.request(
                            "session/set_config_option",
                            AcpProtocol.buildSetConfigOptionParams(sessionId, "model", normalizedModel),
                            timeoutMs = 5_000L,
                        ) as? JsonObject
                    }.getOrNull()
                    val updated = AcpProtocol.parseConfigOptions(res)
                    if (updated.isNotEmpty()) {
                        configOptions = updated
                        conn.sessionConfigOptions[sessionId] = updated
                    }
                }
            } else if (allowLegacySetModelFallback) {
                val targetLegacyModel = rawExplicitModel ?: normalizedModel
                if (!targetLegacyModel.equals(conn.sessionModels[sessionId], ignoreCase = true)) {
                    val ok = runCatching {
                        conn.client.request(
                            "session/set_model",
                            buildJsonObject {
                                put("sessionId", sessionId)
                                put("modelId", targetLegacyModel)
                            },
                            timeoutMs = 5_000L,
                        )
                    }.isSuccess
                    if (ok) conn.sessionModels[sessionId] = targetLegacyModel
                }
            }
        }

        // 2. Apply thinking / reasoning effort via ACP `session/set_config_option(configId="thought_level")`.
        //    When `requestedThinkingLevel == OFF` (no explicit `--thinking` flag), ONLY send `off`/`none`
        //    if the server explicitly advertises an off/none option; never clamp OFF upward to `low`
        //    and clobber the agent's server default (e.g. AGY's default `high`).
        val thoughtOpt = configOptions["thought_level"]
        val desiredEffortLevel: ThinkingLevel? = when {
            explicitSuffixEffort != null -> explicitSuffixEffort
            requestedThinkingLevel != ThinkingLevel.OFF -> requestedThinkingLevel
            normalizedModel != null && modelReasoning && thoughtOpt != null &&
                AcpProtocol.supportsExplicitOffThoughtLevel(thoughtOpt.optionValues) -> ThinkingLevel.OFF
            else -> null
        }
        if (thoughtOpt != null && desiredEffortLevel != null) {
            val targetEffort = AcpProtocol.resolveThoughtLevelValue(desiredEffortLevel, thoughtOpt.optionValues)
            if (targetEffort != null && !targetEffort.equals(thoughtOpt.currentValue, ignoreCase = true)) {
                val res = runCatching {
                    conn.client.request(
                        "session/set_config_option",
                        AcpProtocol.buildSetConfigOptionParams(sessionId, "thought_level", targetEffort),
                        timeoutMs = 5_000L,
                    ) as? JsonObject
                }.getOrNull()
                val updated = AcpProtocol.parseConfigOptions(res)
                if (updated.isNotEmpty()) {
                    configOptions = updated
                    conn.sessionConfigOptions[sessionId] = updated
                }
            }
        }

        // 3. Sync ACP session execution mode (`plan` / `accept-edits` / `default` / `yolo`) when supported.
        val modeOpt = configOptions["mode"]
        if (modeOpt != null) {
            val mapped = AcpProtocol.mapPermissionPolicyToAcpMode(permissionPolicy, modeOpt.optionValues)
            val targetMode = mapped ?: if (
                (permissionPolicy == CliPermissionPolicy.YOLO || permissionPolicy == CliPermissionPolicy.AUTO) &&
                modeOpt.currentValue.equals("plan", ignoreCase = true)
            ) {
                modeOpt.optionValues.firstOrNull { it.equals("accept-edits", ignoreCase = true) }
                    ?: modeOpt.optionValues.firstOrNull { it.equals("default", ignoreCase = true) }
            } else {
                null
            }
            if (targetMode != null && !targetMode.equals(modeOpt.currentValue, ignoreCase = true)) {
                val res = runCatching {
                    conn.client.request(
                        "session/set_config_option",
                        AcpProtocol.buildSetConfigOptionParams(sessionId, "mode", targetMode),
                        timeoutMs = 5_000L,
                    ) as? JsonObject
                }.getOrNull()
                val updated = AcpProtocol.parseConfigOptions(res)
                if (updated.isNotEmpty()) {
                    configOptions = updated
                    conn.sessionConfigOptions[sessionId] = updated
                }
            }
        }

        val activeBaseModel = configOptions["model"]?.currentValue
        val activeThought = configOptions["thought_level"]?.currentValue
        return when {
            activeBaseModel != null && activeThought != null -> "$activeBaseModel-$activeThought"
            activeBaseModel != null -> activeBaseModel
            normalizedModel != null -> normalizedModel
            else -> fallbackCurrentModel
        }
    }

    private suspend fun runAcpSessionTurn(
        conn: AcpConnection,
        request: CliTurnRequest,
        assembler: CliEventAssembler,
    ): CliTurnOutcome {
        // Keep activeSink detached during ensureAcpSession / config setup so historical replay
        // notifications from session/load can never pollute the new turn or swallow initialPrompts.
        conn.activeSink = null

        val mcpServers = if (request.mcpMode == CliMcpMode.MERGE_PI) request.forwardedMcpServers else emptyList()
        val combinedSystemPrompt = combineSystemPrompts(request.explicitSystemPrompt, request.appendSystemPrompt)
        val nativeSystemPromptAppend = if (conn.supportsNativeSystemPromptAppend) combinedSystemPrompt else null
        val (sessionId, sessionCurrentModel) = ensureAcpSession(conn, request, mcpServers, nativeSystemPromptAppend)
        conn.liveSessions += sessionId

        val effectiveResolvedModel = applyAcpSessionConfig(
            conn = conn,
            sessionId = sessionId,
            rawModelId = request.model.id,
            requestedThinkingLevel = request.thinkingLevel,
            modelReasoning = request.model.reasoning,
            permissionPolicy = request.permissionPolicy,
            fallbackCurrentModel = sessionCurrentModel,
            allowLegacySetModelFallback = true,
        )
        if (effectiveResolvedModel != null) {
            conn.sessionModels[sessionId] = effectiveResolvedModel
            assembler.setResponseModel(effectiveResolvedModel)
        }
        assembler.beginRun(request.initialPrompts)

        val fullPrompt = buildString {
            if (!conn.supportsNativeSystemPromptAppend && combinedSystemPrompt != null && request.existingBinding == null) {
                append("<system_instructions>\n")
                append(combinedSystemPrompt)
                append("\n</system_instructions>\n\n")
            }
            if (!request.contextPrefix.isNullOrBlank()) {
                append(request.contextPrefix)
                append("\n\n")
            }
            append(request.promptText)
        }

        conn.activeSink = ActiveAcpSink(assembler, request, sessionId)
        val promptDeferred = conn.scope.async {
            conn.client.request(
                "session/prompt",
                AcpProtocol.buildPromptParams(sessionId, fullPrompt, request.images),
            ) as? JsonObject
        }
        try {
            val res = promptDeferred.await()
            AcpProtocol.parseUsageFromPayload(res)?.let { assembler.updateUsage(it) }
            val stopReason = AcpProtocol.mapStopReason(res?.str("stopReason"))
            val msgs = assembler.finishRun(stopReason, null)
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = sessionId,
                protocol = protocolLabel,
                resolvedModel = effectiveResolvedModel,
                resolvedContextWindow = assembler.resolvedContextWindow,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val settledCleanly = if (conn.isAlive) {
                    runCatching {
                        conn.client.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) })
                    }
                    // Wait for the in-flight `session/prompt` RPC to actually settle so a late response
                    // can never desync subsequent turns on the pooled connection.
                    withTimeoutOrNull(1_500L) {
                        runCatching { promptDeferred.await() }
                        true
                    } == true
                } else {
                    false
                }
                if (settledCleanly && conn.isAlive) {
                    assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
                } else {
                    promptDeferred.cancel()
                    runCatching { conn.close() }
                    if (assembler.hasStarted && !assembler.isFinished) {
                        assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
                    }
                }
            }
            throw ce
        } finally {
            conn.activeSink = null
        }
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
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: defaultCommand
        if (executableResolver(cmd, cwd) == null) return false

        val (flight, isOwner) = prewarmLock.withLock {
            val existing = inFlightPrewarm
            if (existing != null && !existing.isCompleted) {
                existing to false
            } else {
                val created = CompletableDeferred<Boolean>()
                inFlightPrewarm = created
                created to true
            }
        }
        if (!isOwner) {
            return runCatching { flight.await() }.getOrDefault(false)
        }

        val envPlan = CliEnvSanitizer.buildPlan(providerId, envPolicy, config.extraEnv)
        val launchArgs = buildAcpLaunchArgs(
            CliTurnRequest(
                cwd = cwd,
                model = dev.pik.ai.model.Model("default", providerId, api, providerId, ""),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = emptyList(),
                promptText = "",
                permissionPolicy = permissionPolicy,
                envPolicy = envPolicy,
                projectTrusted = projectTrusted,
                backendConfig = config,
                debugLogSink = debugLogSink,
            ),
        )
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = cwd,
            configFingerprint = buildPoolFingerprint(cmd, launchArgs, envPolicy, permissionPolicy, config.extraEnv),
        )
        val mcpServers = if (mcpMode == CliMcpMode.MERGE_PI) forwardedMcpServers else emptyList()
        val mcpFp = fingerprintMcpServers(mcpServers)
        val combinedSysPrompt = combineSystemPrompts(explicitSystemPrompt, appendSystemPrompt)

        var result = false
        try {
            result = runCatching {
                processPool.withResource(
                    key = poolKey,
                    create = {
                        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
                        var holder: AcpConnection? = null
                        val proc = processFactory.spawn(
                            LineProcessOptions(
                                command = cmd,
                                args = launchArgs,
                                cwd = cwd,
                                env = envPlan.overrideEnv,
                                removeEnvKeys = envPlan.removeKeys,
                                debugLogSink = debugLogSink,
                            ),
                        )
                        val client = createAcpJsonRpcClient(proc, scope) { holder }
                        val initRes = try {
                            client.request(
                                "initialize",
                                AcpProtocol.buildInitializeParams("pik", clientVersion),
                                timeoutMs = 15_000L,
                            ) as? JsonObject
                        } catch (t: Throwable) {
                            withContext(NonCancellable) { runCatching { client.close() } }
                            scope.cancel()
                            throw t
                        }
                        AcpConnection(
                            client = client,
                            scope = scope,
                            supportsLoadSession = AcpProtocol.supportsLoadSession(initRes),
                            supportsResumeSession = AcpProtocol.supportsResumeSession(initRes),
                            supportsForkSession = AcpProtocol.supportsForkSession(initRes),
                            supportsCloseSession = AcpProtocol.supportsCloseSession(initRes),
                            supportsNativeSystemPromptAppend = AcpProtocol.supportsAntigravitySystemPromptAppend(initRes),
                            serverVersion = parseInitServerVersion(initRes),
                        ).also { holder = it }
                    },
                    block = { conn, _ ->
                        conn.client.setDebugLogSink(debugLogSink)
                        try {
                            val nativeSysPrompt = if (conn.supportsNativeSystemPromptAppend) combinedSysPrompt else null
                            val sysPromptFp = nativeSysPrompt.orEmpty()
                            if (conn.isAlive && conn.prewarmedSession == null && conn.liveSessions.isEmpty()) {
                                // Pre-create one fully-configured ACP session (with real MCP servers,
                                // native systemPrompt, model, thought_level, and mode) so Turn 1 claims
                                // it in <1ms and issues ONLY `session/prompt` (0 local setup RPCs).
                                val sessionRes = runCatching {
                                    conn.client.request(
                                        "session/new",
                                        AcpProtocol.buildSessionNewParams(cwd, mcpServers, nativeSysPrompt),
                                        timeoutMs = 10_000L,
                                    ) as? JsonObject
                                }.getOrNull()
                                val sid = sessionRes?.str("sessionId")
                                if (!sid.isNullOrBlank()) {
                                    val parsedCfg = AcpProtocol.parseConfigOptions(sessionRes)
                                    if (parsedCfg.isNotEmpty()) {
                                        conn.sessionConfigOptions[sid] = parsedCfg
                                    }
                                    val curModel = (sessionRes["models"] as? JsonObject)?.str("currentModelId")
                                        ?: parsedCfg["model"]?.currentValue
                                    val discovered = parseModelsFromAcpSession(sessionRes)
                                    if (discovered.isNotEmpty()) {
                                        conn.updateCachedDiscoveredModels(discovered)
                                    }
                                    val effectiveModel = applyAcpSessionConfig(
                                        conn = conn,
                                        sessionId = sid,
                                        rawModelId = initialModelId,
                                        requestedThinkingLevel = initialThinkingLevel,
                                        modelReasoning = initialThinkingLevel != ThinkingLevel.OFF,
                                        permissionPolicy = permissionPolicy,
                                        fallbackCurrentModel = curModel,
                                        allowLegacySetModelFallback = false,
                                    )
                                    conn.prewarmedSession = PrewarmedAcpSession(
                                        sessionId = sid,
                                        cwd = cwd,
                                        mcpFingerprint = mcpFp,
                                        systemPromptFingerprint = sysPromptFp,
                                        currentModel = effectiveModel ?: curModel,
                                        configOptions = conn.sessionConfigOptions[sid] ?: parsedCfg,
                                    )
                                }
                            } else if (conn.isAlive && conn.prewarmedSession != null) {
                                // Keep an idle prewarmed session synchronized with updated model/thinking.
                                val pre = conn.prewarmedSession!!
                                if (pre.cwd == cwd && pre.mcpFingerprint == mcpFp && pre.systemPromptFingerprint == sysPromptFp) {
                                    if (pre.configOptions.isNotEmpty() && pre.sessionId !in conn.sessionConfigOptions) {
                                        conn.sessionConfigOptions[pre.sessionId] = pre.configOptions
                                    }
                                    val effectiveModel = applyAcpSessionConfig(
                                        conn = conn,
                                        sessionId = pre.sessionId,
                                        rawModelId = initialModelId,
                                        requestedThinkingLevel = initialThinkingLevel,
                                        modelReasoning = initialThinkingLevel != ThinkingLevel.OFF,
                                        permissionPolicy = permissionPolicy,
                                        fallbackCurrentModel = pre.currentModel,
                                        allowLegacySetModelFallback = false,
                                    )
                                    conn.prewarmedSession = pre.copy(
                                        currentModel = effectiveModel ?: pre.currentModel,
                                        configOptions = conn.sessionConfigOptions[pre.sessionId] ?: pre.configOptions,
                                    )
                                }
                            }
                            conn.isAlive
                        } finally {
                            conn.client.setDebugLogSink(null)
                        }
                    },
                )
            }.getOrDefault(false)
            return result
        } finally {
            prewarmLock.withLock {
                if (inFlightPrewarm === flight) {
                    inFlightPrewarm = null
                }
            }
            flight.complete(result)
        }
    }

    private suspend fun ensureAcpSession(
        conn: AcpConnection,
        request: CliTurnRequest,
        mcpServers: List<CliMcpServerSpec>,
        nativeSystemPromptAppend: String?,
    ): Pair<String, String?> {
        val existingId = request.existingBinding?.remoteSessionId?.takeIf { it.isNotBlank() }
        if (existingId != null) {
            val fallbackModel = request.existingBinding.modelId.takeUnless { it.equals("default", ignoreCase = true) }
            if (existingId in conn.liveSessions) return existingId to (conn.sessionModels[existingId] ?: fallbackModel)
            if (conn.supportsResumeSession) {
                try {
                    val resumed = conn.client.request(
                        "session/resume",
                        AcpProtocol.buildSessionResumeParams(existingId, request.cwd, mcpServers, nativeSystemPromptAppend),
                        timeoutMs = 15_000L,
                    ) as? JsonObject
                    val parsedCfg = AcpProtocol.parseConfigOptions(resumed)
                    if (parsedCfg.isNotEmpty()) conn.sessionConfigOptions[existingId] = parsedCfg
                    val curModel = (resumed?.get("models") as? JsonObject)?.str("currentModelId")
                        ?: parsedCfg["model"]?.currentValue
                        ?: fallbackModel
                    return existingId to curModel
                } catch (re: JsonRpcRemoteException) {
                    if (isMissingSessionError(re.remoteMessage)) {
                        throw CliSessionExpiredException(existingId, re.remoteMessage)
                    }
                    if (!conn.supportsLoadSession) {
                        throw CliSessionExpiredException(existingId, re.remoteMessage)
                    }
                }
            }
            if (conn.supportsLoadSession) {
                try {
                    val loaded = conn.client.request(
                        "session/load",
                        AcpProtocol.buildSessionLoadParams(existingId, request.cwd, mcpServers, nativeSystemPromptAppend),
                        timeoutMs = 15_000L,
                    ) as? JsonObject
                    val parsedCfg = AcpProtocol.parseConfigOptions(loaded)
                    if (parsedCfg.isNotEmpty()) conn.sessionConfigOptions[existingId] = parsedCfg
                    val curModel = (loaded?.get("models") as? JsonObject)?.str("currentModelId")
                        ?: parsedCfg["model"]?.currentValue
                        ?: fallbackModel
                    return existingId to curModel
                } catch (re: JsonRpcRemoteException) {
                    if (isMissingSessionError(re.remoteMessage)) {
                        throw CliSessionExpiredException(existingId, re.remoteMessage)
                    }
                }
            } else {
                // Server does not advertise resume or loadSession; force cold-start handoff in CliTurnRunner.
                throw CliSessionExpiredException(existingId, "ACP agent does not support session/resume or session/load")
            }
        }

        val forkId = request.forkFromBinding?.remoteSessionId?.takeIf { it.isNotBlank() }
        if (forkId != null) {
            if (conn.supportsForkSession) {
                try {
                    val forked = conn.client.request(
                        "session/fork",
                        AcpProtocol.buildSessionForkParams(forkId, request.cwd, mcpServers, nativeSystemPromptAppend),
                        timeoutMs = 15_000L,
                    ) as? JsonObject
                    val forkedSid = forked?.str("sessionId")
                    if (!forkedSid.isNullOrBlank()) {
                        val parsedCfg = AcpProtocol.parseConfigOptions(forked)
                        if (parsedCfg.isNotEmpty()) conn.sessionConfigOptions[forkedSid] = parsedCfg
                        val curModel = (forked["models"] as? JsonObject)?.str("currentModelId")
                            ?: parsedCfg["model"]?.currentValue
                            ?: request.forkFromBinding.modelId.takeUnless { it.equals("default", ignoreCase = true) }
                        return forkedSid to curModel
                    }
                } catch (re: JsonRpcRemoteException) {
                    throw CliSessionExpiredException(forkId, re.remoteMessage)
                }
            }
            throw CliSessionExpiredException(forkId, "ACP agent does not support session/fork")
        }

        // Claim a prewarmed blank session when cwd, MCP server list, and native systemPrompt match.
        // If a prewarmed session exists but does not match, close it asynchronously so it never leaks.
        val reqMcpFp = fingerprintMcpServers(mcpServers)
        val reqSysFp = nativeSystemPromptAppend.orEmpty()
        val pre = conn.prewarmedSession
        if (pre != null) {
            conn.prewarmedSession = null
            if (pre.cwd == request.cwd && pre.mcpFingerprint == reqMcpFp && pre.systemPromptFingerprint == reqSysFp) {
                if (pre.configOptions.isNotEmpty()) {
                    conn.sessionConfigOptions[pre.sessionId] = pre.configOptions
                }
                return pre.sessionId to pre.currentModel
            } else if (conn.supportsCloseSession && conn.isAlive) {
                conn.scope.launch {
                    runCatching {
                        conn.client.request(
                            "session/close",
                            buildJsonObject { put("sessionId", pre.sessionId) },
                            timeoutMs = 1_000L,
                        )
                    }
                }
            }
        }

        val res = conn.client.request(
            "session/new",
            AcpProtocol.buildSessionNewParams(request.cwd, mcpServers, nativeSystemPromptAppend),
            timeoutMs = 15_000L,
        ) as? JsonObject
        val sid = res?.str("sessionId")
            ?: throw IllegalStateException("ACP session/new response missing sessionId")
        val parsedCfg = AcpProtocol.parseConfigOptions(res)
        if (parsedCfg.isNotEmpty()) conn.sessionConfigOptions[sid] = parsedCfg
        if (conn.cachedDiscoveredModels.isNullOrEmpty()) {
            val discovered = parseModelsFromAcpSession(res)
            if (discovered.isNotEmpty()) conn.updateCachedDiscoveredModels(discovered)
        }
        val curModel = (res["models"] as? JsonObject)?.str("currentModelId")
            ?: parsedCfg["model"]?.currentValue
        return sid to curModel
    }

    private suspend fun handleAcpServerRequest(
        method: String,
        params: JsonObject?,
        sink: ActiveAcpSink,
    ): JsonElement {
        if (method != "session/request_permission") {
            throw JsonRpcRemoteException(-32601, "Unsupported ACP client method: $method")
        }
        val p = params ?: JsonObject(emptyMap())
        val (approvalReq, options) = AcpProtocol.parsePermissionRequest(providerId, p)
        val policy = sink.request.permissionPolicy

        val chosenOptionId: String? = when (policy) {
            CliPermissionPolicy.YOLO ->
                options.firstOrNull { it.acpKind == "allow_always" }?.optionId
                    ?: options.firstOrNull { it.acpKind == "allow_once" }?.optionId
                    ?: options.firstOrNull {
                        it.effect == CliApprovalRequest.Effect.ALLOW_SESSION ||
                            it.effect == CliApprovalRequest.Effect.ALLOW_ONCE
                    }?.optionId
            CliPermissionPolicy.AUTO ->
                options.firstOrNull { it.acpKind == "allow_once" }?.optionId
                    ?: options.firstOrNull { it.acpKind == "allow_always" }?.optionId
                    ?: options.firstOrNull {
                        it.effect == CliApprovalRequest.Effect.ALLOW_ONCE ||
                            it.effect == CliApprovalRequest.Effect.ALLOW_SESSION
                    }?.optionId
            CliPermissionPolicy.PLAN -> {
                val toolKind = ((p["toolCall"] as? JsonObject)?.str("kind"))?.lowercase()
                if (toolKind in setOf("read", "search", "think")) {
                    options.firstOrNull { it.acpKind == "allow_once" }?.optionId
                        ?: options.firstOrNull { it.acpKind == "allow_always" }?.optionId
                } else {
                    options.firstOrNull { it.acpKind == "reject_once" }?.optionId
                        ?: options.firstOrNull { it.acpKind == "reject_always" }?.optionId
                }
            }
            CliPermissionPolicy.ACCEPT_EDITS -> {
                val toolKind = ((p["toolCall"] as? JsonObject)?.str("kind"))?.lowercase()
                if (toolKind in setOf("read", "edit", "search", "think")) {
                    options.firstOrNull { it.acpKind == "allow_once" }?.optionId
                } else {
                    resolveViaHandler(sink.request.approvalHandler, approvalReq, options)
                }
            }
            CliPermissionPolicy.ASK -> resolveViaHandler(sink.request.approvalHandler, approvalReq, options)
        }
        return AcpProtocol.buildPermissionResponse(chosenOptionId)
    }

    private suspend fun resolveViaHandler(
        handler: CliApprovalHandler,
        request: CliApprovalRequest,
        options: List<AcpProtocol.ParsedAcpOption>,
    ): String? {
        val decision = handler.requestApproval(request)
        return when (decision) {
            is CliApprovalDecision.AllowOnce -> decision.optionId
                ?: options.firstOrNull { it.acpKind == "allow_once" }?.optionId
                ?: options.firstOrNull { it.effect == CliApprovalRequest.Effect.ALLOW_ONCE }?.optionId
            is CliApprovalDecision.AllowForSession -> decision.optionId
                ?: options.firstOrNull { it.acpKind == "allow_always" }?.optionId
                ?: options.firstOrNull { it.acpKind == "allow_once" }?.optionId
            is CliApprovalDecision.Deny -> decision.optionId
                ?: options.firstOrNull { it.acpKind == "reject_once" }?.optionId
            is CliApprovalDecision.CancelTurn -> null
            is CliApprovalDecision.TextAnswer -> options.firstOrNull { it.acpKind == "allow_once" }?.optionId
        }
    }

    override fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>> =
        (config.command?.takeIf { it.isNotBlank() } ?: defaultCommand) to listOf("login")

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

    private fun parseInitServerVersion(initRes: JsonObject?): String? {
        if (initRes == null) return null
        val agentInfo = initRes["agentInfo"] as? JsonObject
        val serverInfo = initRes["serverInfo"] as? JsonObject
        return agentInfo?.str("version")?.takeIf { it.isNotBlank() }
            ?: serverInfo?.str("version")?.takeIf { it.isNotBlank() }
    }

    private fun isMissingSessionError(msg: String): Boolean {
        val lower = msg.lowercase()
        return "not found" in lower || "unknown session" in lower || "does not exist" in lower
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
