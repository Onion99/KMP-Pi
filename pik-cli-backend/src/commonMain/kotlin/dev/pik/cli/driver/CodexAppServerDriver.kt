package dev.pik.cli.driver

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asUserOrNull
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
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
import dev.pik.cli.process.JsonRpcRemoteException
import dev.pik.cli.process.JsonRpcStdioClient
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.OneShotCommandRunner
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.process.createPrivateTempFile
import dev.pik.cli.process.deleteTempFileQuietly
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.resolveCliExecutable
import dev.pik.cli.session.CliSessionBinding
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * OpenAI Codex CLI backend driver.
 *
 * Primary transport: persistent `codex app-server --stdio` JSON-RPC v2 (omits `"jsonrpc"` field,
 * passes `approvalsReviewer = "user"` so interactive prompts route to Pi, distinguishes kebab-case
 * `ThreadStartParams.sandbox` vs camelCase `TurnStartParams.sandboxPolicy.type`, supports live
 * `turn/steer`, `turn/interrupt`, `thread/fork(lastTurnId)`, and `thread/compact/start`).
 *
 * Fallback transport: single-turn `codex exec --json` / `codex exec resume --json`.
 */
@OptIn(ExperimentalEncodingApi::class)
public class CodexAppServerDriver(
    private val processPool: CliProcessPool,
    private val processFactory: LineProcessFactory = DefaultLineProcessFactory,
    private val commandRunner: OneShotCommandRunner = DefaultOneShotCommandRunner,
    private val executableResolver: (String, String?) -> String? = ::resolveCliExecutable,
    private val platformSupported: () -> Boolean = ::isCliProcessSupported,
    private val tempFileCreator: (String, String, ByteArray) -> String = ::createPrivateTempFile,
    private val tempFileDeleter: (String) -> Unit = ::deleteTempFileQuietly,
    private val clientVersion: String = "1.1.0",
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CliDriver {

    override val providerId: String = KnownProvider.CODEX_CLI
    override val api: String = KnownApi.CLI_CODEX
    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        executesToolsExternally = true,
        managesOwnCompaction = true,
        managesOwnRetries = true,
        supportsLiveSteer = true,
        supportsGracefulInterrupt = true,
        supportsSessionResume = true,
        supportsSessionFork = true,
        supportsTurnLevelFork = true,
        supportsNativeCompact = true,
        supportsImages = true,
        supportsMcpPassthrough = true,
    )

    private data class TokenCounters(
        val rawInput: Long = 0L,
        val cached: Long = 0L,
        val cacheWrite: Long = 0L,
        val output: Long = 0L,
        val reasoning: Long = 0L,
        val total: Long = 0L,
    ) {
        companion object {
            val ZERO: TokenCounters = TokenCounters()
        }
    }

    private class ActiveTurnSink(
        val assembler: CliEventAssembler,
        val approvalHandler: CliApprovalHandler,
        val permissionPolicy: CliPermissionPolicy,
        val completed: CompletableDeferred<Pair<StopReason, String?>> = CompletableDeferred(),
    ) {
        @Volatile var activeTurnId: String? = null
        @Volatile var activeThreadId: String? = null
        @Volatile var resolvedModel: String? = null
        var turnBaselineTotal: TokenCounters? = null
        var latestThreadTotal: TokenCounters? = null
    }

    private class CodexAppServerConnection(
        val client: JsonRpcStdioClient,
        val scope: CoroutineScope,
    ) : PooledCliResource {
        @Volatile var activeTurn: ActiveTurnSink? = null
        @Volatile var compactSignal: CompletableDeferred<Boolean>? = null
        @Volatile var cachedDiscoveredModels: List<Model>? = null
        @Volatile var cachedDiscoveredModelsAtMs: Long = 0L
        @Volatile var serverVersion: String? = null

        fun updateCachedDiscoveredModels(models: List<Model>) {
            cachedDiscoveredModels = models
            cachedDiscoveredModelsAtMs = currentTimeMillis()
        }

        fun freshCachedDiscoveredModels(ttlMs: Long = WARM_MODELS_CACHE_TTL_MS): List<Model>? =
            cachedDiscoveredModels?.takeIf {
                it.isNotEmpty() && (currentTimeMillis() - cachedDiscoveredModelsAtMs) < ttlMs
            }
        val loadedThreads: MutableSet<String> = LinkedHashSet()
        val threadModels: MutableMap<String, String> = LinkedHashMap()
        val threadUsageBaselines: MutableMap<String, TokenCounters> = LinkedHashMap()

        override val isAlive: Boolean
            get() = !client.isClosed

        override suspend fun close() {
            val turn = activeTurn
            activeTurn = null
            val compact = compactSignal
            compactSignal = null
            val err = client.terminalFailure ?: CliProcessExitedException(null, "", "Codex app-server connection closed")
            turn?.completed?.completeExceptionally(err)
            compact?.complete(false)
            runCatching { client.close() }
            scope.cancel()
        }
    }

    override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus {
        if (!platformSupported()) {
            return CliProbeStatus(providerId, CliAvailabilityState.UNSUPPORTED_PLATFORM, detail = "Subprocess unsupported on this platform")
        }
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "codex"
        val exe = executableResolver(cmd, null)
            ?: return CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED, detail = "'$cmd' not found on PATH")
        val warmStatus = processPool.tryWithIdleResource<CodexAppServerConnection, CliProbeStatus>(
            providerId = providerId,
            predicate = { key, conn ->
                key.configFingerprint.startsWith("$cmd|") &&
                    conn.isAlive &&
                    (!conn.cachedDiscoveredModels.isNullOrEmpty() || conn.loadedThreads.isNotEmpty())
            },
            block = { conn ->
                CliProbeStatus(
                    providerId = providerId,
                    state = CliAvailabilityState.READY,
                    executablePath = exe,
                    version = conn.serverVersion,
                    protocol = "codex-app-server",
                    detail = "Warm app-server pool ready",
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
                    commandRunner.run(exe, listOf("login", "status"), null, envPlan.overrideEnv, envPlan.removeKeys, 5_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            verJob.await() to loginJob.await()
        }
        val versionStr = ver?.stdout?.trim()?.ifBlank { ver.stderr.trim() }?.lines()?.firstOrNull()
        val loginOut = (login?.stdout.orEmpty() + " " + login?.stderr.orEmpty()).trim()
        return when {
            login == null -> CliProbeStatus(providerId, CliAvailabilityState.ERROR, exe, versionStr, "codex-app-server", "Failed running login status")
            login.exitCode == 0 -> CliProbeStatus(providerId, CliAvailabilityState.READY, exe, versionStr, "codex-app-server", loginOut.ifBlank { "Logged in" })
            else -> CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, exe, versionStr, "codex-app-server", loginOut.ifBlank { "Run `codex login`" })
        }
    }

    private val teardownLock: PikLock = createPikLock()
    private val teardownJobs = LinkedHashSet<Job>()
    private val teardownScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    private fun launchAsyncTeardown(client: JsonRpcStdioClient, clientScope: CoroutineScope) {
        val job = teardownScope.launch(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) {
                runCatching { client.close(graceMs = 50L, destroyGraceMs = 500L) }
                clientScope.cancel()
            }
        }
        teardownLock.withLock { teardownJobs.add(job) }
        job.invokeOnCompletion { teardownLock.withLock { teardownJobs.remove(job) } }
        job.start()
    }

    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> =
        discoverModels(config, forceRefresh = false)

    override suspend fun discoverModels(
        config: SingleCliBackendConfig,
        forceRefresh: Boolean,
    ): List<Model> {
        if (!platformSupported()) return emptyList()
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "codex"
        val exe = executableResolver(cmd, null) ?: return emptyList()

        // Fast path: reuse models already cached on a warm idle `codex app-server` connection
        // (0 RPCs / <0.05 ms), or query live over the warm connection and update the cache.
        val warmModels = try {
            processPool.tryWithIdleResource<CodexAppServerConnection, List<Model>>(
                providerId = providerId,
                predicate = { key, _ -> key.configFingerprint.startsWith("$cmd|") },
                block = { conn ->
                    if (!forceRefresh) {
                        conn.freshCachedDiscoveredModels()?.let { return@tryWithIdleResource it }
                    }
                    val queried = queryModelList(conn.client)
                    if (queried.isNotEmpty()) conn.updateCachedDiscoveredModels(queried)
                    queried
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (!warmModels.isNullOrEmpty()) return warmModels

        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, config.extraEnv)
        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
        var client: JsonRpcStdioClient? = null
        var handedOff = false
        return try {
            val proc = processFactory.spawn(
                LineProcessOptions(
                    command = exe,
                    args = listOf("app-server", "--stdio") + config.extraArgs,
                    env = envPlan.overrideEnv,
                    removeEnvKeys = envPlan.removeKeys,
                ),
            )
            client = JsonRpcStdioClient(process = proc, scope = scope, includeJsonRpcVersion = false)
            initializeHandshake(client)
            val discovered = queryModelList(client)
            launchAsyncTeardown(client, scope)
            handedOff = true
            discovered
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

    private suspend fun queryModelList(client: JsonRpcStdioClient): List<Model> {
        val defaultModels = mutableListOf<Model>()
        val otherModels = mutableListOf<Model>()
        val seenIds = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        while (pages < 5) {
            pages++
            val params = buildJsonObject {
                if (cursor != null) put("cursor", cursor)
            }
            val res = client.request("model/list", params, timeoutMs = 8_000L) as? JsonObject ?: break
            val data = res["data"] as? JsonArray ?: break
            for (el in data) {
                val mObj = el as? JsonObject ?: continue
                if ((mObj["hidden"] as? JsonPrimitive)?.booleanOrNull == true) continue
                val id = mObj.str("id") ?: mObj.str("model") ?: continue
                if (!seenIds.add(id.lowercase())) continue
                val display = mObj.str("displayName") ?: id
                val modalities = (mObj["inputModalities"] as? JsonArray)?.mapNotNull { mod ->
                    when (mod.jsonPrimitive.contentOrNull?.lowercase()) {
                        "image" -> ModelInputModality.IMAGE
                        "text" -> ModelInputModality.TEXT
                        else -> null
                    }
                }.orEmpty().ifEmpty { listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE) }
                val effortMap = parseCodexEffortMap(mObj["supportedReasoningEfforts"] as? JsonArray)
                val supportsReasoning = effortMap == null || effortMap.values.any { it != null && it != "none" }
                val ctxWindow = mObj.intVal("contextWindow")?.takeIf { it > 0 }
                    ?: mObj.intVal("maxContextWindow")?.takeIf { it > 0 }
                    ?: mObj.intVal("context_window")?.takeIf { it > 0 }
                    ?: mObj.intVal("max_context_window")?.takeIf { it > 0 }
                    ?: 272_000
                val maxTok = mObj.intVal("maxOutputTokens")?.takeIf { it > 0 }
                    ?: mObj.intVal("maxTokens")?.takeIf { it > 0 }
                    ?: 128_000
                val model = Model(
                    id = id,
                    name = "$display (Codex CLI)",
                    api = api,
                    provider = providerId,
                    baseUrl = "",
                    reasoning = supportsReasoning,
                    thinkingLevelMap = effortMap,
                    input = modalities,
                    cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    contextWindow = ctxWindow,
                    maxTokens = maxTok,
                )
                if ((mObj["isDefault"] as? JsonPrimitive)?.booleanOrNull == true) {
                    defaultModels += model
                } else {
                    otherModels += model
                }
            }
            cursor = res.str("nextCursor")?.takeIf { it.isNotBlank() }
            if (cursor == null) break
        }
        return defaultModels + otherModels
    }

    override suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome {
        val useFallbackOnly = request.backendConfig.protocol == CliProtocolMode.FALLBACK ||
            request.backendConfig.protocol == CliProtocolMode.EXEC
        if (useFallbackOnly) {
            return executeFallbackExec(request, emit)
        }

        val tempFiles = mutableListOf<String>()
        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = "codex",
            emit = emit,
            toolResultGuard = request.toolResultGuard,
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
        )
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "codex"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = request.cwd,
            configFingerprint = buildFingerprint(cmd, request),
        )

        var handshakeFailed = false
        try {
            for (attempt in 0..1) {
                val outcome = processPool.withResource<CodexAppServerConnection, CliTurnOutcome?>(
                    key = poolKey,
                    create = {
                        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
                        var holder: CodexAppServerConnection? = null
                        val proc = processFactory.spawn(
                            LineProcessOptions(
                                command = cmd,
                                args = listOf("app-server", "--stdio") + request.backendConfig.extraArgs,
                                cwd = request.cwd,
                                env = envPlan.overrideEnv,
                                removeEnvKeys = envPlan.removeKeys,
                                debugLogSink = request.debugLogSink,
                            ),
                        )
                        val client = JsonRpcStdioClient(
                            process = proc,
                            scope = scope,
                            includeJsonRpcVersion = false,
                            onNotification = { method, params ->
                                val pObj = params as? JsonObject
                                if (method == "thread/compacted") {
                                    holder?.compactSignal?.complete(true)
                                    val compactedTid = pObj?.str("threadId")
                                    if (compactedTid != null) {
                                        holder?.threadUsageBaselines?.remove(compactedTid)
                                    } else {
                                        holder?.threadUsageBaselines?.clear()
                                    }
                                    val activeSink = holder?.activeTurn
                                    if (activeSink != null && (compactedTid == null || compactedTid == activeSink.activeThreadId)) {
                                        activeSink.turnBaselineTotal = null
                                        activeSink.latestThreadTotal = null
                                        activeSink.assembler.notifyRemoteCompacted()
                                    }
                                }
                                holder?.activeTurn?.let { sink ->
                                    handleNotification(method, pObj, sink)
                                }
                            },
                            onServerRequest = { _, method, params ->
                                val sink = holder?.activeTurn
                                    ?: throw JsonRpcRemoteException(-32000, "No active turn for server request $method")
                                handleServerRequest(method, params as? JsonObject, sink)
                            },
                            onRawLineFastPath = { trimmed ->
                                val sink = holder?.activeTurn ?: return@JsonRpcStdioClient false
                                val fast = FastJsonStreamScanner.parseCodexDeltaNotification(trimmed, sink.activeThreadId)
                                    ?: return@JsonRpcStdioClient false
                                when (fast.kind) {
                                    FastJsonStreamScanner.KIND_TEXT -> if (fast.text.isNotEmpty()) sink.assembler.onTextDelta(fast.text)
                                    FastJsonStreamScanner.KIND_THINKING -> if (fast.text.isNotEmpty()) sink.assembler.onThinkingDelta(fast.text)
                                    else -> Unit
                                }
                                true
                            },
                            onClose = { err ->
                                holder?.activeTurn?.completed?.completeExceptionally(err)
                                holder?.compactSignal?.complete(false)
                            },
                        )
                        val conn = CodexAppServerConnection(client, scope)
                        holder = conn
                        try {
                            conn.serverVersion = initializeHandshake(client)
                        } catch (ce: CancellationException) {
                            withContext(NonCancellable) { runCatching { conn.close() } }
                            throw ce
                        } catch (t: Throwable) {
                            handshakeFailed = true
                            withContext(NonCancellable) { runCatching { conn.close() } }
                            throw t
                        }
                        conn
                    },
                    block = { conn, reused ->
                        conn.client.setDebugLogSink(request.debugLogSink)
                        try {
                            runAppServerTurn(conn, request, assembler, tempFiles, onLiveSteerSink)
                        } catch (ex: CliProcessExitedException) {
                            // Safe single retry when a reused warm process died before emitting any output or starting a tool.
                            if (attempt == 0 && reused && !assembler.hasStartedAnyTool && !assembler.hasEmittedAssistantOutput) {
                                processPool.invalidate(poolKey)
                                null
                            } else {
                                val msgs = assembler.finishRun(StopReason.ERROR, ex.message)
                                CliTurnOutcome(
                                    messages = msgs,
                                    remoteSessionId = request.existingBinding?.remoteSessionId,
                                    protocol = "codex-app-server",
                                    lastTurnId = request.existingBinding?.lastTurnId,
                                )
                            }
                        } finally {
                            conn.client.setDebugLogSink(null)
                        }
                    },
                )
                if (outcome != null) return outcome
            }
            val msgs = assembler.finishRun(StopReason.ERROR, "Codex app-server exited unexpectedly during retry")
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = request.existingBinding?.remoteSessionId,
                protocol = "codex-app-server",
                lastTurnId = request.existingBinding?.lastTurnId,
            )
        } catch (t: Throwable) {
            if (t is CliSessionExpiredException || t is CancellationException) throw t
            if (handshakeFailed && request.backendConfig.protocol == CliProtocolMode.AUTO && !assembler.hasStartedAnyTool) {
                return executeFallbackExec(request, emit)
            }
            if (!assembler.isFinished) {
                val msgs = assembler.finishRun(StopReason.ERROR, t.message ?: t.toString())
                return CliTurnOutcome(
                    messages = msgs,
                    remoteSessionId = request.existingBinding?.remoteSessionId,
                    protocol = "codex-app-server",
                    lastTurnId = request.existingBinding?.lastTurnId,
                )
            }
            throw t
        } finally {
            onLiveSteerSink(null)
            for (path in tempFiles) tempFileDeleter(path)
        }
    }

    private suspend fun runAppServerTurn(
        conn: CodexAppServerConnection,
        request: CliTurnRequest,
        assembler: CliEventAssembler,
        tempFiles: MutableList<String>,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome {
        // Keep activeTurn detached during ensureThread (thread/resume or thread/fork) so replay/stray
        // notifications cannot fire before assembler.beginRun(initialPrompts) and an exception in
        // ensureThread can never leak a stale ActiveTurnSink onto the pooled connection.
        conn.activeTurn = null
        val sink = ActiveTurnSink(
            assembler = assembler,
            approvalHandler = request.approvalHandler,
            permissionPolicy = request.permissionPolicy,
        )

        val mapping = mapPermissionPolicy(request.permissionPolicy)
        val explicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }

        val threadId = try {
            ensureThread(conn, request, explicitModel, mapping)
        } catch (re: JsonRpcRemoteException) {
            val expiredId = request.existingBinding?.remoteSessionId ?: request.forkFromBinding?.remoteSessionId
            if (expiredId != null && isMissingThreadError(re.remoteMessage)) {
                throw CliSessionExpiredException(expiredId, re.remoteMessage)
            }
            throw re
        }
        sink.activeThreadId = threadId
        sink.turnBaselineTotal = conn.threadUsageBaselines[threadId]
        conn.loadedThreads += threadId
        conn.threadModels[threadId]?.let { resolved ->
            sink.resolvedModel = resolved
            assembler.setResponseModel(resolved)
        }
        assembler.beginRun(request.initialPrompts)

        val fullPrompt = buildPromptWithPrefix(request.contextPrefix, request.promptText)
        val inputArray = buildUserInputArray(fullPrompt, request.images, tempFiles)
        val effort = mapEffort(request.thinkingLevel)

        val turnParams = buildJsonObject {
            put("threadId", threadId)
            put("input", inputArray)
            if (explicitModel != null) put("model", explicitModel)
            if (effort != null) put("effort", effort)
            put("cwd", request.cwd)
            put("approvalPolicy", mapping.approvalPolicy)
            put("approvalsReviewer", mapping.approvalsReviewer)
            put("sandboxPolicy", buildJsonObject { put("type", mapping.turnSandboxType) })
        }

        // Register non-blocking live steer callback backed by `turn/steer`.
        onLiveSteerSink { steerMsg ->
            val expectedTurn = sink.activeTurnId ?: return@onLiveSteerSink false
            val steerText = steerMsg.asUserOrNull()?.let { contentText(it.content) } ?: return@onLiveSteerSink false
            if (steerText.isBlank()) return@onLiveSteerSink false
            val steerParams = buildJsonObject {
                put("threadId", threadId)
                put("expectedTurnId", expectedTurn)
                put(
                    "input",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", steerText)
                        })
                    },
                )
            }
            runCatching { conn.client.request("turn/steer", steerParams, timeoutMs = 5_000L) }.isSuccess
        }

        conn.activeTurn = sink
        try {
            val startRes = conn.client.request("turn/start", turnParams, timeoutMs = 15_000L) as? JsonObject
            val turnObj = startRes?.get("turn") as? JsonObject
            val startedId = turnObj?.str("id") ?: startRes?.str("turnId")
            if (startedId != null) sink.activeTurnId = startedId
            if (conn.client.isClosed) {
                throw conn.client.terminalFailure ?: CliProcessExitedException(null, "", "Codex app-server exited during turn")
            }

            val (stopReason, errMsg) = sink.completed.await()
            sink.latestThreadTotal?.let { conn.threadUsageBaselines[threadId] = it }
            val msgs = assembler.finishRun(stopReason, errMsg)
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = threadId,
                protocol = "codex-app-server",
                lastTurnId = sink.activeTurnId,
                resolvedModel = sink.resolvedModel,
                resolvedContextWindow = assembler.resolvedContextWindow,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val activeId = sink.activeTurnId
                val cleanStopped = if (activeId != null && conn.isAlive) {
                    runCatching {
                        conn.client.request(
                            "turn/interrupt",
                            buildJsonObject {
                                put("threadId", threadId)
                                put("turnId", activeId)
                            },
                            timeoutMs = 1_500L,
                        )
                    }
                    withTimeoutOrNull(1_500L) { sink.completed.await() } != null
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
        } finally {
            conn.activeTurn = null
        }
    }

    private fun recordResolvedModel(conn: CodexAppServerConnection, threadId: String, model: String?) {
        val clean = model?.takeIf { it.isNotBlank() && !it.equals("default", ignoreCase = true) } ?: return
        conn.threadModels[threadId] = clean
        conn.activeTurn?.resolvedModel = clean
        conn.activeTurn?.assembler?.setResponseModel(clean)
    }

    private suspend fun ensureThread(
        conn: CodexAppServerConnection,
        request: CliTurnRequest,
        explicitModel: String?,
        mapping: CodexPolicyMapping,
    ): String {
        val existing = request.existingBinding
        if (existing != null && existing.remoteSessionId.isNotBlank()) {
            if (existing.remoteSessionId in conn.loadedThreads) {
                recordResolvedModel(
                    conn,
                    existing.remoteSessionId,
                    explicitModel ?: conn.threadModels[existing.remoteSessionId] ?: existing.modelId,
                )
                return existing.remoteSessionId
            }
            val resumeParams = buildJsonObject {
                put("threadId", existing.remoteSessionId)
                put("cwd", request.cwd)
                if (explicitModel != null) put("model", explicitModel)
                put("approvalPolicy", mapping.approvalPolicy)
                put("approvalsReviewer", mapping.approvalsReviewer)
                put("sandbox", mapping.threadSandbox)
            }
            val res = conn.client.request("thread/resume", resumeParams, timeoutMs = 15_000L) as? JsonObject
            val threadObj = res?.get("thread") as? JsonObject
            val resumedId = threadObj?.str("id") ?: existing.remoteSessionId
            val resolvedModel = res?.str("model") ?: threadObj?.str("model") ?: explicitModel ?: existing.modelId
            recordResolvedModel(conn, resumedId, resolvedModel)
            return resumedId
        }

        val forkBinding = request.forkFromBinding
        if (forkBinding != null && forkBinding.remoteSessionId.isNotBlank()) {
            val forkParams = buildJsonObject {
                put("threadId", forkBinding.remoteSessionId)
                forkBinding.lastTurnId?.takeIf { it.isNotBlank() }?.let { put("lastTurnId", it) }
                put("cwd", request.cwd)
                if (explicitModel != null) put("model", explicitModel)
                put("approvalPolicy", mapping.approvalPolicy)
                put("approvalsReviewer", mapping.approvalsReviewer)
                put("sandbox", mapping.threadSandbox)
            }
            val res = conn.client.request("thread/fork", forkParams, timeoutMs = 15_000L) as? JsonObject
            val threadObj = res?.get("thread") as? JsonObject
            val forkedId = threadObj?.str("id")
            if (!forkedId.isNullOrBlank()) {
                val resolvedModel = res.str("model") ?: threadObj.str("model") ?: explicitModel ?: forkBinding.modelId
                recordResolvedModel(conn, forkedId, resolvedModel)
                return forkedId
            }
        }

        val devInstructions = buildDeveloperInstructions(request)
        val startParams = buildJsonObject {
            put("cwd", request.cwd)
            if (explicitModel != null) put("model", explicitModel)
            put("approvalPolicy", mapping.approvalPolicy)
            put("approvalsReviewer", mapping.approvalsReviewer)
            put("sandbox", mapping.threadSandbox)
            if (!devInstructions.isNullOrBlank()) put("developerInstructions", devInstructions)
            if (request.mcpMode == CliMcpMode.MERGE_PI && request.forwardedMcpServers.isNotEmpty()) {
                put("config", buildCodexMcpConfigOverride(request.forwardedMcpServers))
            }
        }
        val res = conn.client.request("thread/start", startParams, timeoutMs = 15_000L) as? JsonObject
        val threadObj = res?.get("thread") as? JsonObject
        val startedId = threadObj?.str("id")
            ?: throw IllegalStateException("Codex thread/start response missing thread.id")
        conn.threadUsageBaselines[startedId] = TokenCounters.ZERO
        val resolvedModel = res.str("model") ?: threadObj.str("model") ?: explicitModel
        recordResolvedModel(conn, startedId, resolvedModel)
        return startedId
    }

    private suspend fun handleNotification(method: String, params: JsonObject?, sink: ActiveTurnSink) {
        if (params == null) return
        val notifThreadId = params.str("threadId")
        val activeThreadId = sink.activeThreadId
        if (notifThreadId != null && activeThreadId != null && notifThreadId != activeThreadId) {
            return
        }
        when (method) {
            "turn/started" -> {
                val turn = params["turn"] as? JsonObject
                turn?.str("id")?.let { sink.activeTurnId = it }
            }
            "item/reasoning/textDelta", "item/reasoning/summaryTextDelta" -> {
                params.str("delta")?.let { sink.assembler.onThinkingDelta(it) }
            }
            "item/agentMessage/delta" -> {
                params.str("delta")?.let { sink.assembler.onTextDelta(it) }
            }
            "item/started" -> {
                val item = params["item"] as? JsonObject ?: return
                val id = item.str("id") ?: return
                val type = item.str("type") ?: return
                when (type) {
                    "commandExecution" -> {
                        val args = buildJsonObject {
                            item.str("command")?.let { put("command", it) }
                            item.str("cwd")?.let { put("cwd", it) }
                        }
                        sink.assembler.onToolStart(id, "commandExecution", args)
                    }
                    "fileChange" -> {
                        val args = buildJsonObject {
                            item["changes"]?.let { put("changes", it) }
                        }
                        sink.assembler.onToolStart(id, "fileChange", args)
                    }
                    "mcpToolCall" -> {
                        val args = buildJsonObject {
                            item.str("server")?.let { put("server", it) }
                            item.str("tool")?.let { put("tool", it) }
                            item["arguments"]?.let { put("arguments", it) }
                        }
                        sink.assembler.onToolStart(id, "mcpToolCall", args)
                    }
                    "webSearch", "imageView", "collabAgentToolCall" -> {
                        sink.assembler.onToolStart(id, type, item)
                    }
                }
            }
            "item/commandExecution/outputDelta" -> {
                val id = params.str("itemId") ?: return
                sink.assembler.onToolUpdate(id, outputDelta = params.str("delta"))
            }
            "item/fileChange/outputDelta" -> {
                val id = params.str("itemId") ?: return
                sink.assembler.onToolUpdate(id, outputDelta = params.str("delta"))
            }
            "item/fileChange/patchUpdated" -> {
                val id = params.str("itemId") ?: return
                val diff = params.str("patch") ?: params.str("diff") ?: params.str("delta")
                sink.assembler.onToolUpdate(id, diff = diff)
            }
            "item/mcpToolCall/progress" -> {
                val id = params.str("itemId") ?: return
                sink.assembler.onToolUpdate(id, outputDelta = params.str("message"))
            }
            "item/completed" -> {
                val item = params["item"] as? JsonObject ?: return
                val id = item.str("id") ?: return
                val type = item.str("type") ?: return
                when (type) {
                    "commandExecution" -> {
                        val exitCode = item.intVal("exitCode")
                        val status = item.str("status")
                        val isErr = status == "failed" || status == "declined" || (exitCode != null && exitCode != 0)
                        sink.assembler.onToolEnd(
                            callId = id,
                            output = item.str("aggregatedOutput"),
                            isError = isErr,
                            exitCode = exitCode,
                        )
                    }
                    "fileChange" -> {
                        val status = item.str("status")
                        val changes = item["changes"] as? JsonArray
                        val diffText = changes?.mapNotNull { (it as? JsonObject)?.str("diff") }
                            ?.filter { it.isNotBlank() }
                            ?.joinToString("\n")
                        val summary = changes?.joinToString("\n") { el ->
                            val c = el as? JsonObject
                            "${c?.str("kind") ?: "edit"} ${c?.str("path") ?: ""}"
                        }
                        sink.assembler.onToolEnd(
                            callId = id,
                            output = summary,
                            isError = status == "failed" || status == "declined",
                            diff = diffText,
                        )
                    }
                    "mcpToolCall", "webSearch", "imageView", "collabAgentToolCall" -> {
                        val status = item.str("status")
                        val out = item["result"]?.toString() ?: item["error"]?.toString() ?: item.str("query")
                        sink.assembler.onToolEnd(
                            callId = id,
                            output = out,
                            isError = status == "failed" || status == "declined",
                        )
                    }
                }
            }
            "thread/tokenUsage/updated" -> {
                val tokenUsage = params["tokenUsage"] as? JsonObject ?: return
                val last = tokenUsage["last"] as? JsonObject ?: return
                val lastCounters = parseCodexCounters(last)
                val ctxWindow = tokenUsage.intVal("modelContextWindow")?.takeIf { it > 0 }
                    ?: tokenUsage.intVal("contextWindow")?.takeIf { it > 0 }
                    ?: last.intVal("modelContextWindow")?.takeIf { it > 0 }

                // Point-in-time context occupancy always comes from `last` + `modelContextWindow`.
                sink.assembler.updateContextOccupancy(
                    contextTokens = lastCounters.total.takeIf { it > 0L },
                    contextWindow = ctxWindow,
                )

                // Cumulative turn billing comes from `total` delta against the pre-turn baseline
                // (falling back cleanly to `last` when `total` is omitted or reset by compaction).
                val totalObj = tokenUsage["total"] as? JsonObject
                val billingCounters = if (totalObj != null) {
                    val curTotal = parseCodexCounters(totalObj)
                    sink.latestThreadTotal = curTotal
                    val existingBase = sink.turnBaselineTotal
                    val base = when {
                        existingBase == null -> {
                            // First update on a resumed thread: infer pre-turn baseline = total - last.
                            TokenCounters(
                                rawInput = (curTotal.rawInput - lastCounters.rawInput).coerceAtLeast(0L),
                                cached = (curTotal.cached - lastCounters.cached).coerceAtLeast(0L),
                                cacheWrite = (curTotal.cacheWrite - lastCounters.cacheWrite).coerceAtLeast(0L),
                                output = (curTotal.output - lastCounters.output).coerceAtLeast(0L),
                                reasoning = (curTotal.reasoning - lastCounters.reasoning).coerceAtLeast(0L),
                                total = (curTotal.total - lastCounters.total).coerceAtLeast(0L),
                            ).also { sink.turnBaselineTotal = it }
                        }
                        curTotal.total < existingBase.total -> {
                            // Thread counters dropped (e.g. compaction); rebase cleanly.
                            TokenCounters(
                                rawInput = (curTotal.rawInput - lastCounters.rawInput).coerceAtLeast(0L),
                                cached = (curTotal.cached - lastCounters.cached).coerceAtLeast(0L),
                                cacheWrite = (curTotal.cacheWrite - lastCounters.cacheWrite).coerceAtLeast(0L),
                                output = (curTotal.output - lastCounters.output).coerceAtLeast(0L),
                                reasoning = (curTotal.reasoning - lastCounters.reasoning).coerceAtLeast(0L),
                                total = (curTotal.total - lastCounters.total).coerceAtLeast(0L),
                            ).also { sink.turnBaselineTotal = it }
                        }
                        else -> existingBase
                    }
                    TokenCounters(
                        rawInput = (curTotal.rawInput - base.rawInput).coerceAtLeast(0L),
                        cached = (curTotal.cached - base.cached).coerceAtLeast(0L),
                        cacheWrite = (curTotal.cacheWrite - base.cacheWrite).coerceAtLeast(0L),
                        output = (curTotal.output - base.output).coerceAtLeast(0L),
                        reasoning = (curTotal.reasoning - base.reasoning).coerceAtLeast(0L),
                        total = (curTotal.total - base.total).coerceAtLeast(0L),
                    )
                } else {
                    lastCounters
                }

                // Normalize `Usage.input` to uncached input tokens (matching OpenAiResponsesApi /
                // GoogleGenerativeAiApi / AnthropicMessagesApi so SessionStats never double-counts cacheRead).
                val uncachedInput = normalizeInclusiveInput(
                    rawInput = billingCounters.rawInput,
                    cacheRead = billingCounters.cached,
                    cacheWrite = billingCounters.cacheWrite,
                    output = billingCounters.output,
                    total = billingCounters.total,
                )
                sink.assembler.updateUsage(
                    Usage(
                        input = uncachedInput,
                        output = billingCounters.output,
                        cacheRead = billingCounters.cached,
                        cacheWrite = billingCounters.cacheWrite,
                        reasoning = billingCounters.reasoning.takeIf { it > 0L },
                        totalTokens = billingCounters.total,
                        contextTokens = lastCounters.total.takeIf { it > 0L },
                        contextWindow = ctxWindow,
                    ),
                )
            }
            "turn/completed" -> {
                val turn = params["turn"] as? JsonObject
                turn?.str("id")?.let { sink.activeTurnId = it }
                val status = turn?.str("status") ?: "completed"
                val errObj = turn?.get("error") as? JsonObject
                val errMsg = errObj?.str("message")
                val stopReason = when (status) {
                    "interrupted" -> StopReason.ABORTED
                    "failed" -> StopReason.ERROR
                    else -> StopReason.STOP
                }
                sink.completed.complete(stopReason to errMsg)
            }
            "error" -> {
                val errObj = params["error"] as? JsonObject
                val msg = errObj?.str("message") ?: params.str("message") ?: "Codex app-server error"
                val willRetry = (params["willRetry"] as? JsonPrimitive)?.contentOrNull == "true"
                if (!willRetry) {
                    sink.completed.complete(StopReason.ERROR to msg)
                }
            }
        }
    }

    private suspend fun handleServerRequest(
        method: String,
        params: JsonObject?,
        sink: ActiveTurnSink,
    ): JsonElement {
        val p = params ?: JsonObject(emptyMap())
        return when (method) {
            "item/commandExecution/requestApproval" -> {
                val decision = when (sink.permissionPolicy) {
                    CliPermissionPolicy.YOLO -> CliApprovalDecision.AllowForSession()
                    CliPermissionPolicy.AUTO -> CliApprovalDecision.AllowOnce()
                    else -> {
                        val cmd = p.str("command") ?: p.str("reason") ?: "Execute command"
                        sink.approvalHandler.requestApproval(
                            CliApprovalRequest(
                                requestId = p.str("itemId") ?: "cmd",
                                providerId = providerId,
                                kind = CliApprovalRequest.Kind.COMMAND,
                                title = "Codex requests command approval",
                                detail = p.str("reason") ?: cmd,
                                command = cmd,
                                rawArguments = p,
                                options = defaultCodexApprovalOptions(),
                            ),
                        )
                    }
                }
                buildJsonObject { put("decision", mapCodexDecision(decision)) }
            }
            "item/fileChange/requestApproval" -> {
                val reason = p.str("reason") ?: "Apply file changes"
                val decision = when (sink.permissionPolicy) {
                    CliPermissionPolicy.YOLO -> CliApprovalDecision.AllowForSession()
                    CliPermissionPolicy.AUTO, CliPermissionPolicy.ACCEPT_EDITS -> CliApprovalDecision.AllowOnce()
                    else -> sink.approvalHandler.requestApproval(
                        CliApprovalRequest(
                            requestId = p.str("itemId") ?: "file",
                            providerId = providerId,
                            kind = CliApprovalRequest.Kind.FILE_CHANGE,
                            title = "Codex requests file change approval",
                            detail = reason,
                            filePath = p.str("grantRoot"),
                            rawArguments = p,
                            options = defaultCodexApprovalOptions(),
                        ),
                    )
                }
                buildJsonObject { put("decision", mapCodexDecision(decision)) }
            }
            "item/permissions/requestApproval" -> {
                if (sink.permissionPolicy == CliPermissionPolicy.YOLO) {
                    return buildJsonObject {
                        put("permissions", p["permissions"] ?: JsonObject(emptyMap()))
                        put("scope", "session")
                    }
                }
                val decision = sink.approvalHandler.requestApproval(
                    CliApprovalRequest(
                        requestId = p.str("itemId") ?: "perm",
                        providerId = providerId,
                        kind = CliApprovalRequest.Kind.PERMISSION,
                        title = "Codex requests additional permissions",
                        detail = p.str("reason") ?: "Additional sandbox permissions",
                        rawArguments = p,
                        options = defaultCodexApprovalOptions(),
                    ),
                )
                val granted = decision is CliApprovalDecision.AllowOnce || decision is CliApprovalDecision.AllowForSession
                buildJsonObject {
                    put("permissions", if (granted) (p["permissions"] ?: JsonObject(emptyMap())) else JsonObject(emptyMap()))
                    put("scope", if (decision is CliApprovalDecision.AllowForSession) "session" else "turn")
                }
            }
            "item/tool/requestUserInput" -> {
                val questions = p["questions"] as? JsonArray ?: JsonArray(emptyList())
                val summary = questions.joinToString("\n") { q ->
                    (q as? JsonObject)?.str("question").orEmpty()
                }.ifBlank { "Codex requests input" }
                val decision = sink.approvalHandler.requestApproval(
                    CliApprovalRequest(
                        requestId = p.str("itemId") ?: "input",
                        providerId = providerId,
                        kind = CliApprovalRequest.Kind.USER_INPUT,
                        title = "Codex asks for input",
                        detail = summary,
                        rawArguments = p,
                    ),
                )
                val answersObj = buildJsonObject {
                    if (decision is CliApprovalDecision.TextAnswer) {
                        for ((k, v) in decision.answers) {
                            put(k, buildJsonObject { put("answers", buildJsonArray { add(JsonPrimitive(v)) }) })
                        }
                    }
                }
                buildJsonObject { put("answers", answersObj) }
            }
            else -> throw JsonRpcRemoteException(-32601, "Unsupported Codex server request: $method")
        }
    }

    private suspend fun executeFallbackExec(
        request: CliTurnRequest,
        emit: AgentEventSink,
    ): CliTurnOutcome {
        val tempFiles = mutableListOf<String>()
        val assembler = CliEventAssembler(
            model = request.model,
            thinkingLevel = request.thinkingLevel,
            vendor = "codex",
            emit = emit,
            toolResultGuard = request.toolResultGuard,
            onContextUpdate = request.onContextUpdate,
            onRemoteCompacted = request.onRemoteCompacted,
        )
        assembler.beginRun(request.initialPrompts)
        val cmd = request.backendConfig.command?.takeIf { it.isNotBlank() } ?: "codex"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, request.envPolicy, request.backendConfig.extraEnv)
        val mapping = mapPermissionPolicy(request.permissionPolicy)
        val explicitModel = request.model.id.takeUnless { it.equals("default", ignoreCase = true) }
        val effort = mapEffort(request.thinkingLevel)

        val imagePaths = request.images.mapIndexed { idx, img ->
            val ext = extensionForMime(img.mimeType)
            val path = tempFileCreator("pik-codex-img-$idx-", ext, Base64.decode(img.data))
            tempFiles += path
            path
        }

        val existingTid = request.existingBinding?.remoteSessionId?.takeIf { it.isNotBlank() }
        val args = buildList {
            add("exec")
            if (existingTid != null) {
                add("resume")
                add("--json")
                if (explicitModel != null) {
                    add("-m")
                    add(explicitModel)
                }
                if (request.permissionPolicy == CliPermissionPolicy.YOLO) {
                    add("--dangerously-bypass-approvals-and-sandbox")
                }
                if (effort != null) {
                    add("-c")
                    add("model_reasoning_effort=$effort")
                }
                for (imgPath in imagePaths) {
                    add("-i")
                    add(imgPath)
                }
                add("--skip-git-repo-check")
                if (!request.projectTrusted) add("--ignore-rules")
                addAll(request.backendConfig.extraArgs)
                add(existingTid)
                add("-")
            } else {
                add("--json")
                add("-C")
                add(request.cwd)
                if (explicitModel != null) {
                    add("-m")
                    add(explicitModel)
                }
                add("-s")
                add(mapping.threadSandbox)
                if (request.permissionPolicy == CliPermissionPolicy.YOLO) {
                    add("--dangerously-bypass-approvals-and-sandbox")
                }
                if (effort != null) {
                    add("-c")
                    add("model_reasoning_effort=$effort")
                }
                for (imgPath in imagePaths) {
                    add("-i")
                    add(imgPath)
                }
                add("--skip-git-repo-check")
                if (!request.projectTrusted) add("--ignore-rules")
                addAll(request.backendConfig.extraArgs)
                add("-")
            }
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
        val parser = CodexExecJsonlParser(assembler)
        try {
            val fullPrompt = buildPromptWithPrefix(request.contextPrefix, request.promptText)
            proc.writeLine(fullPrompt)
            proc.closeStdin()
            while (true) {
                val line = proc.readLine() ?: break
                parser.feedLine(line)
            }
            val code = proc.exitCode.await()
            val stopReason = parser.terminalStopReason ?: if (code == 0) StopReason.STOP else StopReason.ERROR
            val err = parser.terminalError ?: if (code != 0) {
                "codex exec exited with code $code: ${proc.stderrTail().trim().takeLast(500)}"
            } else {
                null
            }
            val msgs = assembler.finishRun(stopReason, err)
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = parser.threadId ?: existingTid,
                protocol = "codex-exec-json",
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching { proc.close() }
                assembler.finishRun(StopReason.ABORTED, ce.message ?: "Aborted")
            }
            throw ce
        } finally {
            withContext(NonCancellable) {
                runCatching { proc.close() }
            }
            for (path in tempFiles) tempFileDeleter(path)
        }
    }

    override suspend fun compactSession(
        binding: CliSessionBinding,
        cwd: String,
        config: SingleCliBackendConfig,
        envPolicy: CliEnvPolicy,
    ): Boolean {
        if (binding.remoteSessionId.isBlank()) return false
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "codex"
        val envPlan = CliEnvSanitizer.buildPlan(providerId, envPolicy, config.extraEnv)
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = cwd,
            configFingerprint = buildFingerprint(cmd, envPolicy, config.extraArgs, config.extraEnv),
        )
        return try {
            processPool.withResource(
                key = poolKey,
                create = {
                    spawnAppServerConnection(cmd, cwd, envPlan, config.extraArgs, debugLogSink = null)
                },
                block = { conn, _ ->
                    val compacted = CompletableDeferred<Boolean>()
                    conn.compactSignal = compacted
                    try {
                        if (binding.remoteSessionId !in conn.loadedThreads) {
                            conn.client.request(
                                "thread/resume",
                                buildJsonObject {
                                    put("threadId", binding.remoteSessionId)
                                    put("cwd", cwd)
                                },
                                timeoutMs = 10_000L,
                            )
                            conn.loadedThreads += binding.remoteSessionId
                        }
                        conn.client.request(
                            "thread/compact/start",
                            buildJsonObject { put("threadId", binding.remoteSessionId) },
                            timeoutMs = 15_000L,
                        )
                        withTimeoutOrNull(30_000L) { compacted.await() } == true
                    } finally {
                        if (conn.compactSignal === compacted) conn.compactSignal = null
                    }
                },
            )
        } catch (_: Throwable) {
            false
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
        val cmd = config.command?.takeIf { it.isNotBlank() } ?: "codex"
        if (executableResolver(cmd, cwd) == null) return false
        val envPlan = CliEnvSanitizer.buildPlan(providerId, envPolicy, config.extraEnv)
        val poolKey = ProcessKey(
            providerId = providerId,
            normalizedCwd = cwd,
            configFingerprint = buildFingerprint(cmd, envPolicy, config.extraArgs, config.extraEnv),
        )
        return runCatching {
            processPool.withResource(
                key = poolKey,
                create = { spawnAppServerConnection(cmd, cwd, envPlan, config.extraArgs, debugLogSink = debugLogSink) },
                block = { conn, _ ->
                    conn.client.setDebugLogSink(debugLogSink)
                    try {
                        if (conn.isAlive && conn.cachedDiscoveredModels == null) {
                            val models = runCatching { queryModelList(conn.client) }.getOrNull()
                            if (!models.isNullOrEmpty()) conn.updateCachedDiscoveredModels(models)
                        }
                        conn.isAlive
                    } finally {
                        conn.client.setDebugLogSink(null)
                    }
                },
            )
        }.getOrDefault(false)
    }

    private suspend fun spawnAppServerConnection(
        cmd: String,
        cwd: String,
        envPlan: dev.pik.cli.config.SanitizedEnvPlan,
        extraArgs: List<String>,
        debugLogSink: ((String, String) -> Unit)?,
    ): CodexAppServerConnection {
        val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
        var holder: CodexAppServerConnection? = null
        val proc = processFactory.spawn(
            LineProcessOptions(
                command = cmd,
                args = listOf("app-server", "--stdio") + extraArgs,
                cwd = cwd,
                env = envPlan.overrideEnv,
                removeEnvKeys = envPlan.removeKeys,
                debugLogSink = debugLogSink,
            ),
        )
        val client = JsonRpcStdioClient(
            process = proc,
            scope = scope,
            includeJsonRpcVersion = false,
            onNotification = { method, params ->
                val pObj = params as? JsonObject
                if (method == "thread/compacted") {
                    holder?.compactSignal?.complete(true)
                    val compactedTid = pObj?.str("threadId")
                    if (compactedTid != null) {
                        holder?.threadUsageBaselines?.remove(compactedTid)
                    } else {
                        holder?.threadUsageBaselines?.clear()
                    }
                    val activeSink = holder?.activeTurn
                    if (activeSink != null && (compactedTid == null || compactedTid == activeSink.activeThreadId)) {
                        activeSink.turnBaselineTotal = null
                        activeSink.latestThreadTotal = null
                        activeSink.assembler.notifyRemoteCompacted()
                    }
                }
                holder?.activeTurn?.let { sink ->
                    handleNotification(method, pObj, sink)
                }
            },
            onServerRequest = { _, method, params ->
                val sink = holder?.activeTurn
                    ?: throw JsonRpcRemoteException(-32000, "No active turn for server request $method")
                handleServerRequest(method, params as? JsonObject, sink)
            },
            onRawLineFastPath = { trimmed ->
                val sink = holder?.activeTurn ?: return@JsonRpcStdioClient false
                val fast = FastJsonStreamScanner.parseCodexDeltaNotification(trimmed, sink.activeThreadId)
                    ?: return@JsonRpcStdioClient false
                when (fast.kind) {
                    FastJsonStreamScanner.KIND_TEXT -> if (fast.text.isNotEmpty()) sink.assembler.onTextDelta(fast.text)
                    FastJsonStreamScanner.KIND_THINKING -> if (fast.text.isNotEmpty()) sink.assembler.onThinkingDelta(fast.text)
                    else -> Unit
                }
                true
            },
            onClose = { err ->
                holder?.activeTurn?.completed?.completeExceptionally(err)
                holder?.compactSignal?.complete(false)
            },
        )
        val conn = CodexAppServerConnection(client, scope)
        holder = conn
        try {
            conn.serverVersion = initializeHandshake(client)
        } catch (t: Throwable) {
            withContext(NonCancellable) { runCatching { conn.close() } }
            throw t
        }
        return conn
    }

    override fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>> =
        (config.command?.takeIf { it.isNotBlank() } ?: "codex") to listOf("login")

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

    private suspend fun initializeHandshake(client: JsonRpcStdioClient): String? {
        val initParams = buildJsonObject {
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", "pik")
                    put("title", "Pik")
                    put("version", clientVersion)
                },
            )
        }
        val initRes = client.request("initialize", initParams, timeoutMs = 15_000L) as? JsonObject
        client.notify("initialized")
        return initRes?.str("userAgent")?.takeIf { it.isNotBlank() }
            ?: (initRes?.get("serverInfo") as? JsonObject)?.str("version")?.takeIf { it.isNotBlank() }
            ?: (initRes?.get("agentInfo") as? JsonObject)?.str("version")?.takeIf { it.isNotBlank() }
    }

    private data class CodexPolicyMapping(
        val approvalPolicy: String,
        val approvalsReviewer: String,
        val threadSandbox: String,
        val turnSandboxType: String,
    )

    private fun mapPermissionPolicy(policy: CliPermissionPolicy): CodexPolicyMapping = when (policy) {
        CliPermissionPolicy.ASK -> CodexPolicyMapping("untrusted", "user", "workspace-write", "workspaceWrite")
        CliPermissionPolicy.ACCEPT_EDITS -> CodexPolicyMapping("on-request", "user", "workspace-write", "workspaceWrite")
        CliPermissionPolicy.AUTO -> CodexPolicyMapping("never", "user", "workspace-write", "workspaceWrite")
        CliPermissionPolicy.PLAN -> CodexPolicyMapping("never", "user", "read-only", "readOnly")
        CliPermissionPolicy.YOLO -> CodexPolicyMapping("never", "user", "danger-full-access", "dangerFullAccess")
    }

    private fun mapEffort(level: ThinkingLevel): String? = when (level) {
        ThinkingLevel.OFF -> null
        ThinkingLevel.MINIMAL -> "minimal"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhigh"
        ThinkingLevel.MAX -> "max"
    }

    private fun mapCodexDecision(decision: CliApprovalDecision): String = when (decision) {
        is CliApprovalDecision.AllowOnce -> "accept"
        is CliApprovalDecision.AllowForSession -> "acceptForSession"
        is CliApprovalDecision.Deny -> "decline"
        is CliApprovalDecision.CancelTurn -> "cancel"
        is CliApprovalDecision.TextAnswer -> "accept"
    }

    private fun defaultCodexApprovalOptions(): List<CliApprovalRequest.Option> = listOf(
        CliApprovalRequest.Option("accept", "Allow once", CliApprovalRequest.Effect.ALLOW_ONCE),
        CliApprovalRequest.Option("acceptForSession", "Allow for session", CliApprovalRequest.Effect.ALLOW_SESSION),
        CliApprovalRequest.Option("decline", "Deny", CliApprovalRequest.Effect.DENY_CONTINUE),
        CliApprovalRequest.Option("cancel", "Cancel turn", CliApprovalRequest.Effect.DENY_ABORT),
    )

    private fun buildUserInputArray(
        promptText: String,
        images: List<ImageContent>,
        tempFiles: MutableList<String>,
    ): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", promptText)
        })
        for ((idx, img) in images.withIndex()) {
            val path = tempFileCreator("pik-codex-img-$idx-", extensionForMime(img.mimeType), Base64.decode(img.data))
            tempFiles += path
            add(buildJsonObject {
                put("type", "localImage")
                put("path", path)
            })
        }
    }

    private fun buildDeveloperInstructions(request: CliTurnRequest): String? = buildList {
        request.explicitSystemPrompt?.takeIf { it.isNotBlank() }?.let { add(it) }
        for (extra in request.appendSystemPrompt) {
            if (extra.isNotBlank()) add(extra)
        }
    }.joinToString("\n\n").takeIf { it.isNotBlank() }

    private fun buildCodexMcpConfigOverride(servers: List<CliMcpServerSpec>): JsonObject = buildJsonObject {
        put(
            "mcp_servers",
            buildJsonObject {
                for (srv in servers) {
                    put(
                        srv.name,
                        buildJsonObject {
                            if (srv.transport == "stdio" && !srv.command.isNullOrBlank()) {
                                put("command", srv.command)
                                if (srv.args.isNotEmpty()) put("args", buildJsonArray { srv.args.forEach { add(JsonPrimitive(it)) } })
                                if (srv.env.isNotEmpty()) put("env", buildJsonObject { srv.env.forEach { (k, v) -> put(k, v) } })
                            } else if (!srv.url.isNullOrBlank()) {
                                put("url", srv.url)
                                if (srv.headers.isNotEmpty()) {
                                    put("http_headers", buildJsonObject { srv.headers.forEach { (k, v) -> put(k, v) } })
                                }
                            }
                        },
                    )
                }
            },
        )
    }

    private fun buildFingerprint(cmd: String, request: CliTurnRequest): String =
        buildFingerprint(cmd, request.envPolicy, request.backendConfig.extraArgs, request.backendConfig.extraEnv)

    private fun buildFingerprint(
        cmd: String,
        envPolicy: CliEnvPolicy,
        extraArgs: List<String>,
        extraEnv: Map<String, String>,
    ): String =
        "$cmd|$envPolicy|${extraArgs.joinToString(",")}|${extraEnv.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"

    private fun buildPromptWithPrefix(prefix: String?, text: String): String =
        if (prefix.isNullOrBlank()) text else "$prefix\n\n$text"

    private fun isMissingThreadError(message: String): Boolean {
        val m = message.lowercase()
        return "not found" in m || "no such thread" in m || "unknown thread" in m || "does not exist" in m
    }

    private fun extensionForMime(mime: String): String = when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        else -> ".png"
    }

    private fun parseCodexEffortMap(arr: JsonArray?): Map<ThinkingLevel, String?>? {
        if (arr == null || arr.isEmpty()) return null
        val supported = LinkedHashMap<ThinkingLevel, String>()
        for (el in arr) {
            val raw = when (el) {
                is JsonObject -> el.str("reasoningEffort")
                is JsonPrimitive -> el.contentOrNull
                else -> null
            }?.trim()?.lowercase() ?: continue
            val level = when (raw) {
                "none", "off" -> ThinkingLevel.OFF
                "minimal" -> ThinkingLevel.MINIMAL
                "low" -> ThinkingLevel.LOW
                "medium" -> ThinkingLevel.MEDIUM
                "high" -> ThinkingLevel.HIGH
                "xhigh" -> ThinkingLevel.XHIGH
                "max" -> ThinkingLevel.MAX
                else -> null
            } ?: continue
            supported[level] = raw
        }
        if (supported.isEmpty()) return null
        return ThinkingLevel.entries.associateWith { supported[it] }
    }

    private fun parseCodexCounters(obj: JsonObject): TokenCounters {
        val rawIn = obj.lng("inputTokens") ?: 0L
        val cached = obj.lng("cachedInputTokens") ?: 0L
        val cacheWrite = obj.lng("cacheWriteInputTokens") ?: 0L
        val out = obj.lng("outputTokens") ?: 0L
        val reasoning = obj.lng("reasoningOutputTokens") ?: 0L
        val total = obj.lng("totalTokens") ?: (rawIn + out)
        return TokenCounters(
            rawInput = rawIn,
            cached = cached,
            cacheWrite = cacheWrite,
            output = out,
            reasoning = reasoning,
            total = total,
        )
    }

    private fun normalizeInclusiveInput(
        rawInput: Long,
        cacheRead: Long,
        cacheWrite: Long,
        output: Long,
        total: Long,
    ): Long {
        if (rawInput <= 0L) return 0L
        val deductWrite = if (cacheWrite > 0L && rawInput >= cacheRead + cacheWrite && rawInput + output == total) {
            cacheWrite
        } else {
            0L
        }
        return (rawInput - cacheRead - deductWrite).coerceAtLeast(0L)
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
