package dev.pik.coding.modes

import dev.pik.agent.AgentMessage
import dev.pik.agent.QueueMode
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.model.isCliProvider
import dev.pik.ai.util.createPikLock
import dev.pik.coding.compaction.CompactionResult
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.extensions.ExtensionUiNotifyLevel
import dev.pik.coding.loop.DirectiveMode
import dev.pik.coding.loop.LoadedLoopPlan
import dev.pik.coding.loop.LoopLedgerStore
import dev.pik.coding.loop.LoopOrchestrator
import dev.pik.coding.loop.LoopPlan
import dev.pik.coding.loop.LoopPlanLoader
import dev.pik.coding.loop.LoopRunHandle
import dev.pik.coding.loop.LoopRunSnapshot
import dev.pik.coding.loop.LoopRuntimeHost
import dev.pik.coding.loop.LoopStartOptions
import dev.pik.coding.loop.toJsonWireString
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.NavigateTreeOptions
import dev.pik.coding.runtime.NavigateTreeResult
import dev.pik.coding.runtime.PromptOptions
import dev.pik.coding.runtime.SessionStats
import dev.pik.coding.runtime.toJsonWireObject
import dev.pik.coding.runtime.toJsonWireString
import dev.pik.coding.session.SessionEntry
import dev.pik.coding.session.SessionTreeNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

@Serializable
public data class RpcSessionState(
    val model: Model,
    val thinkingLevel: ThinkingLevel,
    val isStreaming: Boolean,
    val isCompacting: Boolean,
    val steeringMode: QueueMode,
    val followUpMode: QueueMode,
    val sessionFile: String? = null,
    val sessionId: String,
    val sessionName: String? = null,
    val autoCompactionEnabled: Boolean,
    val messageCount: Int,
    val pendingMessageCount: Int,
)

/**
 * Headless JSONL RPC mode compatible with TS `packages/coding-agent/src/modes/rpc/rpc-mode.ts`.
 * Reads one JSON command per line from [readLine] and writes JSON responses & session events to [writeLine].
 */
public suspend fun runRpcMode(
    session: AgentSession,
    readLine: suspend () -> String?,
    writeLine: suspend (String) -> Unit,
    refreshCliModelsOnStart: Boolean = false,
): Unit = coroutineScope {
    val writeMutex = Mutex()
    suspend fun emitLine(line: String) = writeMutex.withLock { writeLine(line) }
    suspend fun emitJson(obj: JsonObject) = emitLine(PikAiJson.encodeToString(obj))

    val unsub = session.subscribe { event ->
        emitLine(event.toJsonWireString())
    }

    val uiBridge = RpcExtensionUiContext(scope = this, emit = ::emitJson)
    val previousUiContext = session.uiContext
    session.uiContext = uiBridge

    val activeAsyncJobs = mutableListOf<Job>()
    val abortableCommandJobs = mutableListOf<AbortableRpcCommand>()
    val loopState = RpcLoopHolder()
    // Background non-blocking CLI pre-warm & model discovery so RPC answers `get_state` / `prompt` / `set_model`
    // immediately without stalling startup, pre-warms active CLI backends (eliminating ~1.2s AGY cold start),
    // and lets `refreshCliModels` borrow the warm pooled connection instead of spawning a second subprocess.
    val cliRefreshJob: Job? = if (refreshCliModelsOnStart && session.cliBackendRegistry != null) {
        launch {
            try {
                if (session.model.isCliBackend) {
                    try {
                        session.prewarmActiveCliBackend()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort warm-up
                    }
                }
                session.refreshCliModels(forceRefresh = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep cached / fallback `default` CLI models on transient discovery errors.
            }
        }
    } else {
        null
    }

    try {
        while (true) {
            val rawLine = readLine() ?: break
            val trimmed = rawLine.trim { it.isWhitespace() || it == '\uFEFF' }
            if (trimmed.isEmpty()) continue

            val cmdObj = try {
                PikAiJson.parseToJsonElement(trimmed).jsonObject
            } catch (e: Exception) {
                emitJson(rpcError(null, "parse", "Failed to parse JSON command: ${e.message}"))
                continue
            }

            val rawId = cmdObj["id"]
            if (rawId != null && rawId !is JsonPrimitive) {
                emitJson(rpcError(null, "parse", "Invalid command id"))
                continue
            }
            val id = rawId?.contentOrNull
            val type = (cmdObj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (type.isNullOrEmpty()) {
                emitJson(rpcError(id, "unknown", "Missing required 'type' field"))
                continue
            }

            if (type == "extension_ui_response") {
                uiBridge.handleResponse(cmdObj)
                continue
            }

            try {
                if (type == "get_tree") {
                    emitLine(encodeTreeResponse(id, session.sessionManager.getTree(), session.sessionManager.getLeafId()))
                    continue
                }
                if (type == "get_entries") {
                    emitLine(encodeEntriesResponse(id, session.sessionManager.getEntries(), session.sessionManager.getLeafId()))
                    continue
                }
                if (type == "get_messages") {
                    emitLine(encodeMessagesResponse(id, session.messages))
                    continue
                }
                handleRpcCommand(
                    scope = this,
                    session = session,
                    id = id,
                    type = type,
                    cmd = cmdObj,
                    activeAsyncJobs = activeAsyncJobs,
                    abortableCommandJobs = abortableCommandJobs,
                    cliRefreshJob = cliRefreshJob,
                    loopHolder = loopState,
                    emit = ::emitJson,
                    emitRawLine = ::emitLine,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                emitJson(rpcError(id, type, e.message ?: e.toString()))
            }
        }
        // EOF on stdin: no further `extension_ui_response` can arrive, so cancel pending UI dialogs,
        // stop any long-running autonomous loop, and cancel background CLI discovery before joining
        // finite in-flight async commands so crashed parent clients never hang RPC mode forever.
        cliRefreshJob?.cancel()
        uiBridge.cancelAllPending("RPC input stream closed")
        runCatching { loopState.stopAndClear("RPC input stream closed") }
        activeAsyncJobs.forEach { it.join() }
        uiBridge.flushPendingNotifications()
    } finally {
        withContext(NonCancellable) {
            cliRefreshJob?.cancel()
            uiBridge.cancelAllPending("RPC mode stopped")
            runCatching { loopState.stopAndClear("RPC mode stopped") }
            if (session.uiContext === uiBridge) {
                session.uiContext = previousUiContext
            }
            unsub()
        }
    }
}

/**
 * Bidirectional JSONL `extension_ui_request` / `extension_ui_response` bridge for [runRpcMode],
 * matching TS `@earendil-works/pik-coding-agent` RPC extension UI protocol.
 */
private class RpcExtensionUiContext(
    private val scope: CoroutineScope,
    private val emit: suspend (JsonObject) -> Unit,
) : ExtensionUiContext {
    override val hasUi: Boolean = true

    private val lock = createPikLock()
    private val pending = LinkedHashMap<String, CompletableDeferred<JsonObject>>()
    private val fireAndForgetJobs = mutableListOf<Job>()
    private var seq: Long = 0L
    private var closed: Boolean = false

    private fun nextId(): String = lock.withLock { "ext-ui-${++seq}" }

    fun handleResponse(response: JsonObject) {
        val id = (response["id"] as? JsonPrimitive)?.contentOrNull ?: return
        val deferred = lock.withLock { pending.remove(id) } ?: return
        deferred.complete(response)
    }

    fun cancelAllPending(reason: String) {
        val toCancel = lock.withLock {
            closed = true
            val copy = pending.values.toList()
            pending.clear()
            copy
        }
        for (d in toCancel) {
            d.cancel(CancellationException(reason))
        }
    }

    suspend fun flushPendingNotifications() {
        val jobs = lock.withLock {
            val copy = fireAndForgetJobs.toList()
            fireAndForgetJobs.clear()
            copy
        }
        for (j in jobs) {
            runCatching { j.join() }
        }
    }

    private suspend fun requestDialog(
        method: String,
        timeoutMs: Long?,
        buildFields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject? {
        val id = nextId()
        val deferred = CompletableDeferred<JsonObject>()
        val registered = lock.withLock {
            if (closed) {
                false
            } else {
                pending[id] = deferred
                true
            }
        }
        if (!registered) return null

        val payload = buildJsonObject {
            put("type", "extension_ui_request")
            put("id", id)
            put("method", method)
            buildFields()
            if (timeoutMs != null && timeoutMs > 0L) {
                put("timeout", timeoutMs)
            }
        }
        return try {
            emit(payload)
            if (timeoutMs != null && timeoutMs > 0L) {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } else {
                deferred.await()
            }
        } catch (ce: CancellationException) {
            // Distinguish closed/cancelled dialog from caller coroutine cancellation
            val isBridgeClosed = lock.withLock { closed }
            if (isBridgeClosed && currentCoroutineContext().isActive) null else throw ce
        } finally {
            lock.withLock { pending.remove(id) }
        }
    }

    private fun emitFireAndForget(
        method: String,
        buildFields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) {
        val isClosed = lock.withLock { closed }
        if (isClosed) return
        val id = nextId()
        val payload = buildJsonObject {
            put("type", "extension_ui_request")
            put("id", id)
            put("method", method)
            buildFields()
        }
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatching { emit(payload) }
        }
        if (!job.isCompleted) {
            lock.withLock {
                fireAndForgetJobs.removeAll { it.isCompleted }
                fireAndForgetJobs += job
            }
        }
    }

    private fun isCancelledResponse(resp: JsonObject): Boolean =
        (resp["cancelled"] as? JsonPrimitive)?.booleanOrNull == true

    private fun stringValue(resp: JsonObject): String? =
        (resp["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content

    override suspend fun select(title: String, options: List<String>, timeoutMs: Long?): String? {
        val resp = requestDialog("select", timeoutMs) {
            put("title", title)
            put("options", JsonArray(options.map(::JsonPrimitive)))
        } ?: return null
        if (isCancelledResponse(resp)) return null
        return stringValue(resp)
    }

    override suspend fun confirm(title: String, message: String, timeoutMs: Long?): Boolean {
        val resp = requestDialog("confirm", timeoutMs) {
            put("title", title)
            put("message", message)
        } ?: return false
        if (isCancelledResponse(resp)) return false
        return (resp["confirmed"] as? JsonPrimitive)?.booleanOrNull == true
    }

    override suspend fun input(title: String, placeholder: String?, timeoutMs: Long?): String? {
        val resp = requestDialog("input", timeoutMs) {
            put("title", title)
            placeholder?.let { put("placeholder", it) }
        } ?: return null
        if (isCancelledResponse(resp)) return null
        return stringValue(resp)
    }

    override suspend fun editor(title: String, prefill: String?): String? {
        val resp = requestDialog("editor", timeoutMs = null) {
            put("title", title)
            prefill?.let { put("prefill", it) }
        } ?: return null
        if (isCancelledResponse(resp)) return null
        return stringValue(resp)
    }

    override fun notify(message: String, level: ExtensionUiNotifyLevel) {
        val notifyType = when (level) {
            ExtensionUiNotifyLevel.INFO -> "info"
            ExtensionUiNotifyLevel.WARNING -> "warning"
            ExtensionUiNotifyLevel.ERROR -> "error"
        }
        emitFireAndForget("notify") {
            put("message", message)
            put("notifyType", notifyType)
        }
    }

    override fun setStatus(key: String, text: String?) {
        emitFireAndForget("setStatus") {
            put("statusKey", key)
            put("statusText", text?.let(::JsonPrimitive) ?: JsonNull)
        }
    }

    override fun setWidget(key: String, lines: List<String>?) {
        emitFireAndForget("setWidget") {
            put("widgetKey", key)
            put("widgetLines", if (lines != null) JsonArray(lines.map(::JsonPrimitive)) else JsonNull)
        }
    }

    override fun setTitle(title: String) {
        emitFireAndForget("setTitle") {
            put("title", title)
        }
    }

    override fun setEditorText(text: String) {
        emitFireAndForget("setEditorText") {
            put("text", text)
        }
    }
}

// Build the nested wire shape directly. Even a stack-safe JsonElement builder would still
// overflow in the recursive JSON encoder for long linear histories.
private fun encodeTreeResponse(id: String?, roots: List<SessionTreeNode>, leafId: String?): String = buildString {
    append(PikAiJson.encodeToString(rpcSuccess(id, "get_tree")).dropLast(1))
    append(",\"data\":{\"tree\":[")
    val stack = ArrayDeque<Iterator<SessionTreeNode>>()
    stack.addLast(roots.iterator())
    while (stack.isNotEmpty()) {
        val siblings = stack.last()
        if (siblings.hasNext()) {
            val node = siblings.next()
            append("{\"entry\":").append(PikAiJson.encodeToString(SessionEntry.serializer(), node.entry))
            node.label?.let { append(",\"label\":").append(PikAiJson.encodeToString(it)) }
            node.labelTimestamp?.let { append(",\"labelTimestamp\":").append(PikAiJson.encodeToString(it)) }
            append(",\"children\":[")
            stack.addLast(node.children.iterator())
        } else {
            stack.removeLast()
            append(']')
            if (stack.isNotEmpty()) {
                append('}')
                if (stack.last().hasNext()) append(',')
            }
        }
    }
    append(",\"leafId\":").append(PikAiJson.encodeToString(leafId)).append("}}")
}

private fun encodeEntriesResponse(id: String?, entries: List<SessionEntry>, leafId: String?): String = buildString(entries.size * 256 + 128) {
    append(PikAiJson.encodeToString(rpcSuccess(id, "get_entries")).dropLast(1))
    append(",\"data\":{\"entries\":[")
    for (i in entries.indices) {
        if (i > 0) append(',')
        append(PikAiJson.encodeToString(SessionEntry.serializer(), entries[i]))
    }
    append("],\"leafId\":").append(PikAiJson.encodeToString(leafId)).append("}}")
}

private fun encodeMessagesResponse(id: String?, messages: List<AgentMessage>): String = buildString(messages.size * 256 + 128) {
    append(PikAiJson.encodeToString(rpcSuccess(id, "get_messages")).dropLast(1))
    append(",\"data\":{\"messages\":[")
    for (i in messages.indices) {
        if (i > 0) append(',')
        append(PikAiJson.encodeToString(AgentMessage.serializer(), messages[i]))
    }
    append("]}}")
}

private fun rpcSuccess(id: String?, command: String, data: JsonElement? = null): JsonObject = buildJsonObject {
    id?.let { put("id", it) }
    put("type", "response")
    put("command", command)
    put("success", true)
    if (data != null) put("data", data)
}

private fun rpcError(id: String?, command: String, message: String): JsonObject = buildJsonObject {
    id?.let { put("id", it) }
    put("type", "response")
    put("command", command)
    put("success", false)
    put("error", message)
}

private class AbortableRpcCommand {
    @Volatile
    var abortedByRpc: Boolean = false
    var job: Job? = null
}

private class RpcLoopHolder {
    private val mutex = Mutex()
    @Volatile
    var handle: LoopRunHandle? = null
    @Volatile
    var forwardJob: Job? = null

    /**
     * Checks single-active-run exclusivity under [mutex] BEFORE invoking [factory] so a rejected
     * `loop_start` / `loop_resume` can never launch an orphaned rogue [LoopOrchestrator].
     */
    suspend fun startLocked(
        scope: CoroutineScope,
        emitRawLine: suspend (String) -> Unit,
        factory: suspend () -> LoopRunHandle,
    ): LoopRunHandle = mutex.withLock {
        val prev = handle
        if (prev != null && prev.isActive) {
            throw IllegalStateException("A loop run '${prev.runId}' is already active; stop it first.")
        }
        forwardJob?.cancel()
        val newHandle = factory()
        handle = newHandle
        forwardJob = scope.launch {
            newHandle.eventFlow(replayLifecycle = true).collect { ev ->
                emitRawLine(ev.toJsonWireString())
            }
        }
        newHandle
    }

    /**
     * Stops the active loop and awaits its teardown + event-stream drain so an immediate subsequent
     * `loop_start` never races against a still-terminating run, while keeping the final snapshot readable.
     */
    suspend fun stopActive(reason: String): String? = mutex.withLock {
        val cur = handle ?: return@withLock null
        val runId = cur.runId
        if (cur.isActive) {
            runCatching { cur.stop(reason) }
            runCatching { cur.awaitCompletion() }
        }
        val fj = forwardJob
        if (fj != null) {
            val drained = withTimeoutOrNull(5_000L) { runCatching { fj.join() } }
            if (drained == null) fj.cancel()
        }
        forwardJob = null
        runId
    }

    suspend fun stopAndClear(reason: String) = mutex.withLock {
        val cur = handle
        if (cur != null && cur.isActive) {
            runCatching { cur.stop(reason) }
            runCatching { cur.awaitCompletion() }
        }
        forwardJob?.cancel()
        forwardJob = null
        handle = null
    }
}

private suspend fun handleRpcCommand(
    scope: CoroutineScope,
    session: AgentSession,
    id: String?,
    type: String,
    cmd: JsonObject,
    activeAsyncJobs: MutableList<Job>,
    abortableCommandJobs: MutableList<AbortableRpcCommand>,
    cliRefreshJob: Job? = null,
    loopHolder: RpcLoopHolder,
    emit: suspend (JsonObject) -> Unit,
    emitRawLine: suspend (String) -> Unit,
) {
    when (type) {
        "prompt" -> {
            val message = cmd["message"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'message'"))
            val images = parseImages(cmd["images"])
            val streamingBehavior = cmd["streamingBehavior"]?.jsonPrimitive?.contentOrNull

            if (session.isBusy) {
                // Launch async with UNDISPATCHED so steering/follow-up completes immediately when
                // no hook suspends, yet an onInput hook calling ctx.ui.* never deadlocks stdin!
                activeAsyncJobs.removeAll { it.isCompleted }
                abortableCommandJobs.removeAll { it.job?.isCompleted != false }
                val cmdHandle = AbortableRpcCommand()
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val disposition = session.prompt(
                            message,
                            PromptOptions(images = images, streamingBehavior = streamingBehavior),
                        )
                        emit(rpcSuccess(id, type, buildJsonObject { put("disposition", disposition) }))
                    } catch (e: CancellationException) {
                        if (cmdHandle.abortedByRpc && scope.isActive) {
                            withContext(NonCancellable) {
                                emit(rpcError(id, type, e.message ?: "Prompt aborted"))
                            }
                        } else {
                            throw e
                        }
                    } catch (e: Throwable) {
                        emit(rpcError(id, type, e.message ?: e.toString()))
                    }
                }
                cmdHandle.job = job
                activeAsyncJobs += job
                abortableCommandJobs += cmdHandle
            } else {
                emit(rpcSuccess(id, type, buildJsonObject { put("disposition", "started") }))
                activeAsyncJobs.removeAll { it.isCompleted }
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        session.prompt(message, PromptOptions(images = images))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        emit(
                            buildJsonObject {
                                id?.let { put("id", it) }
                                put("type", "prompt_error")
                                put("error", e.message ?: e.toString())
                            },
                        )
                    }
                }
                activeAsyncJobs += job
            }
        }
        "steer" -> {
            val message = cmd["message"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'message'"))
            session.steer(message, parseImages(cmd["images"]))
            emit(rpcSuccess(id, type, buildJsonObject { put("disposition", "queued") }))
        }
        "follow_up" -> {
            val message = cmd["message"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'message'"))
            session.followUp(message, parseImages(cmd["images"]))
            emit(rpcSuccess(id, type, buildJsonObject { put("disposition", "queued") }))
        }
        "abort" -> {
            abortableCommandJobs.removeAll { it.job?.isCompleted != false }
            // Mark active RPC commands BEFORE session.abort() so CancellationException("Aborted")
            // from session.abort() and platform ProcessExecutor cancellation messages are recognized.
            abortableCommandJobs.forEach { it.abortedByRpc = true }
            session.abort()
            abortableCommandJobs.forEach { it.job?.cancel(CancellationException("Aborted via RPC")) }
            emit(rpcSuccess(id, type))
        }
        "clear_queue" -> {
            val (steering, followUp) = session.clearQueue()
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("steering", JsonArray(steering.map(::JsonPrimitive)))
                        put("followUp", JsonArray(followUp.map(::JsonPrimitive)))
                    },
                ),
            )
        }
        "new_session" -> {
            val parentSession = cmd["parentSession"]?.jsonPrimitive?.contentOrNull
            session.newSession(parentSession)
            emit(rpcSuccess(id, type, buildJsonObject { put("cancelled", false) }))
        }
        "get_state" -> {
            val state = RpcSessionState(
                model = session.model,
                thinkingLevel = session.thinkingLevel,
                isStreaming = session.isStreaming,
                isCompacting = session.isCompacting,
                steeringMode = session.steeringMode,
                followUpMode = session.followUpMode,
                sessionFile = session.sessionFile,
                sessionId = session.sessionId,
                sessionName = session.sessionName,
                autoCompactionEnabled = session.autoCompactionEnabled,
                messageCount = session.messages.size,
                pendingMessageCount = session.pendingMessageCount,
            )
            emit(rpcSuccess(id, type, PikAiJson.encodeToJsonElement(RpcSessionState.serializer(), state)))
        }
        "set_model" -> {
            val provider = cmd["provider"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'provider'"))
            val modelId = cmd["modelId"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'modelId'"))
            val model = session.modelRegistry.find(provider, modelId)
                ?: (if (isCliProvider(provider)) session.modelRegistry.resolve(modelId, providerHint = provider) else null)
                ?: return emit(rpcError(id, type, "Model not found: $provider/$modelId"))
            session.setModel(model)
            emit(rpcSuccess(id, type, PikAiJson.encodeToJsonElement(Model.serializer(), model)))
        }
        "cycle_model" -> {
            val next = session.cycleModel()
            val data = if (next == null) JsonNull else buildJsonObject {
                put("model", PikAiJson.encodeToJsonElement(Model.serializer(), next))
                put("thinkingLevel", PikAiJson.encodeToJsonElement(ThinkingLevel.serializer(), session.thinkingLevel))
                put("isScoped", false)
            }
            emit(rpcSuccess(id, type, data))
        }
        "get_available_models" -> {
            if (cliRefreshJob != null && cliRefreshJob.isActive) {
                cliRefreshJob.join()
            }
            val models = session.modelRegistry.getAvailable()
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("models", PikAiJson.encodeToJsonElement(ListSerializer(Model.serializer()), models))
                    },
                ),
            )
        }
        "set_thinking_level" -> {
            val raw = cmd["level"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'level'"))
            val level = ThinkingLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: return emit(rpcError(id, type, "Invalid thinking level: $raw"))
            session.setThinkingLevel(level)
            emit(rpcSuccess(id, type))
        }
        "cycle_thinking_level" -> {
            val next = session.cycleThinkingLevel()
            val data = if (next == null) JsonNull else buildJsonObject {
                put("level", PikAiJson.encodeToJsonElement(ThinkingLevel.serializer(), next))
            }
            emit(rpcSuccess(id, type, data))
        }
        "get_available_thinking_levels" -> {
            val levels = session.getAvailableThinkingLevels()
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("levels", PikAiJson.encodeToJsonElement(ListSerializer(ThinkingLevel.serializer()), levels))
                    },
                ),
            )
        }
        "set_steering_mode" -> {
            val mode = parseQueueMode(cmd["mode"]?.jsonPrimitive?.contentOrNull)
                ?: return emit(rpcError(id, type, "Invalid mode"))
            session.setSteeringMode(mode)
            emit(rpcSuccess(id, type))
        }
        "set_follow_up_mode" -> {
            val mode = parseQueueMode(cmd["mode"]?.jsonPrimitive?.contentOrNull)
                ?: return emit(rpcError(id, type, "Invalid mode"))
            session.setFollowUpMode(mode)
            emit(rpcSuccess(id, type))
        }
        "compact" -> {
            val instructions = cmd["customInstructions"]?.jsonPrimitive?.contentOrNull
            activeAsyncJobs.removeAll { it.isCompleted }
            abortableCommandJobs.removeAll { it.job?.isCompleted != false }
            val cmdHandle = AbortableRpcCommand()
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val result = session.compact(customInstructions = instructions)
                    emit(rpcSuccess(id, type, PikAiJson.encodeToJsonElement(CompactionResult.serializer(), result)))
                } catch (e: CancellationException) {
                    if (cmdHandle.abortedByRpc && scope.isActive) {
                        withContext(NonCancellable) {
                            emit(rpcError(id, type, e.message ?: "Compaction aborted"))
                        }
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    emit(rpcError(id, type, e.message ?: e.toString()))
                }
            }
            cmdHandle.job = job
            activeAsyncJobs += job
            abortableCommandJobs += cmdHandle
        }
        "set_auto_compaction" -> {
            val enabled = cmd["enabled"]?.jsonPrimitive?.booleanOrNull
                ?: return emit(rpcError(id, type, "Missing boolean 'enabled'"))
            session.setAutoCompactionEnabled(enabled)
            emit(rpcSuccess(id, type))
        }
        "set_auto_retry" -> {
            val enabled = cmd["enabled"]?.jsonPrimitive?.booleanOrNull
                ?: return emit(rpcError(id, type, "Missing boolean 'enabled'"))
            session.setAutoRetryEnabled(enabled)
            emit(rpcSuccess(id, type))
        }
        "bash" -> {
            val command = cmd["command"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'command'"))
            val exclude = cmd["excludeFromContext"]?.jsonPrimitive?.booleanOrNull == true
            activeAsyncJobs.removeAll { it.isCompleted }
            abortableCommandJobs.removeAll { it.job?.isCompleted != false }
            val cmdHandle = AbortableRpcCommand()
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val res = session.executeBash(command, excludeFromContext = exclude)
                    emit(
                        rpcSuccess(
                            id,
                            type,
                            buildJsonObject {
                                put("output", res.output)
                                res.exitCode?.let { put("exitCode", it) }
                                put("cancelled", res.cancelled)
                                put("truncated", res.truncated)
                            },
                        ),
                    )
                } catch (e: CancellationException) {
                    if (cmdHandle.abortedByRpc && scope.isActive) {
                        withContext(NonCancellable) {
                            emit(
                                rpcSuccess(
                                    id,
                                    type,
                                    buildJsonObject {
                                        put("output", "")
                                        put("cancelled", true)
                                        put("truncated", false)
                                    },
                                ),
                            )
                        }
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    emit(rpcError(id, type, e.message ?: e.toString()))
                }
            }
            cmdHandle.job = job
            activeAsyncJobs += job
            abortableCommandJobs += cmdHandle
        }
        "get_session_stats" -> {
            val stats = session.getSessionStats()
            emit(rpcSuccess(id, type, PikAiJson.encodeToJsonElement(SessionStats.serializer(), stats)))
        }
        "switch_session" -> {
            val path = cmd["sessionPath"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'sessionPath'"))
            session.switchSession(path)
            emit(rpcSuccess(id, type, buildJsonObject { put("cancelled", false) }))
        }
        "fork" -> {
            val entryId = cmd["entryId"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'entryId'"))
            val text = session.fork(entryId) ?: ""
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("text", text)
                        put("cancelled", false)
                    },
                ),
            )
        }
        "get_entries" -> {
            val entries = session.sessionManager.getEntries()
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("entries", PikAiJson.encodeToJsonElement(ListSerializer(SessionEntry.serializer()), entries))
                        put("leafId", session.sessionManager.getLeafId()?.let(::JsonPrimitive) ?: JsonNull)
                    },
                ),
            )
        }
        "get_last_assistant_text" -> {
            val txt = session.getLastAssistantText()
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject { put("text", txt?.let(::JsonPrimitive) ?: JsonNull) },
                ),
            )
        }
        "set_session_name" -> {
            val name = cmd["name"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'name'"))
            session.setSessionName(name)
            emit(rpcSuccess(id, type))
        }
        "get_messages" -> {
            val msgs = session.messages
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("messages", PikAiJson.encodeToJsonElement(ListSerializer(AgentMessage.serializer()), msgs))
                    },
                ),
            )
        }
        "get_commands" -> {
            val commands = buildJsonArray {
                for (tpl in session.resources.promptTemplates) {
                    add(buildJsonObject {
                        put("name", tpl.name)
                        put("description", tpl.description)
                        put("source", "prompt")
                    })
                }
                for (skill in session.resources.skills) {
                    add(buildJsonObject {
                        put("name", "skill:${skill.name}")
                        put("description", skill.description)
                        put("source", "skill")
                    })
                }
                for ((serverName, prompt) in session.mcpManager?.getAvailablePrompts().orEmpty()) {
                    add(buildJsonObject {
                        put("name", "mcp:$serverName:${prompt.name}")
                        put("description", prompt.description ?: "MCP prompt from $serverName")
                        put("source", "mcp")
                    })
                }
                for (extCmd in session.extensionCommands) {
                    add(buildJsonObject {
                        put("name", extCmd.name)
                        put("description", extCmd.description)
                        put("source", "extension")
                    })
                }
            }
            emit(rpcSuccess(id, type, buildJsonObject { put("commands", commands) }))
        }
        "navigate_tree" -> {
            val targetId = cmd["targetId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val summarize = cmd["summarize"]?.jsonPrimitive?.booleanOrNull ?: false
            val customInstructions = cmd["customInstructions"]?.jsonPrimitive?.contentOrNull
            val replaceInstructions = cmd["replaceInstructions"]?.jsonPrimitive?.booleanOrNull ?: false
            val label = cmd["label"]?.jsonPrimitive?.contentOrNull
            activeAsyncJobs.removeAll { it.isCompleted }
            abortableCommandJobs.removeAll { it.job?.isCompleted != false }
            val cmdHandle = AbortableRpcCommand()
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val res = session.navigateTree(
                        targetId = targetId,
                        options = NavigateTreeOptions(
                            summarize = summarize,
                            customInstructions = customInstructions,
                            replaceInstructions = replaceInstructions,
                            label = label,
                        ),
                    )
                    emit(rpcSuccess(id, type, PikAiJson.encodeToJsonElement(NavigateTreeResult.serializer(), res).jsonObject))
                } catch (e: CancellationException) {
                    if (cmdHandle.abortedByRpc && scope.isActive) {
                        withContext(NonCancellable) {
                            emit(rpcError(id, type, e.message ?: "Tree navigation aborted"))
                        }
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    emit(rpcError(id, type, e.message ?: e.toString()))
                }
            }
            cmdHandle.job = job
            activeAsyncJobs += job
            abortableCommandJobs += cmdHandle
        }
        "set_label" -> {
            val targetId = cmd["targetId"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'targetId'"))
            val label = cmd["label"]?.jsonPrimitive?.contentOrNull
            val entryId = session.setEntryLabel(targetId, label)
            emit(rpcSuccess(id, type, buildJsonObject { put("entryId", entryId) }))
        }
        "run_extension_command" -> {
            val name = cmd["name"]?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'name'"))
            val args = cmd["args"]?.jsonPrimitive?.contentOrNull ?: ""
            // Launch async so extension commands invoking `ctx.ui.confirm/select/input` never deadlock stdin!
            activeAsyncJobs.removeAll { it.isCompleted }
            abortableCommandJobs.removeAll { it.job?.isCompleted != false }
            val cmdHandle = AbortableRpcCommand()
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val output = session.executeExtensionCommand(name, args)
                    emit(
                        rpcSuccess(
                            id,
                            type,
                            buildJsonObject { put("output", output?.let(::JsonPrimitive) ?: JsonNull) },
                        ),
                    )
                } catch (e: CancellationException) {
                    if (cmdHandle.abortedByRpc && scope.isActive) {
                        withContext(NonCancellable) {
                            emit(rpcError(id, type, e.message ?: "Extension command aborted"))
                        }
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    emit(rpcError(id, type, e.message ?: e.toString()))
                }
            }
            cmdHandle.job = job
            activeAsyncJobs += job
            abortableCommandJobs += cmdHandle
        }
        "loop_start" -> {
            val planElem = cmd["plan"]
            val spec = cmd["spec"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val goal = cmd["goal"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val maxIter = cmd["maxIterations"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val verifier = cmd["verifier"]?.jsonPrimitive?.contentOrNull
            val startPaused = cmd["startPaused"]?.jsonPrimitive?.booleanOrNull ?: false
            val debugSessionParams = cmd["debugSessionParams"]?.jsonPrimitive?.booleanOrNull
            val explicitRunId = cmd["runId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

            val loadedFromSpec: LoadedLoopPlan?
            val (plan, fromProject) = when {
                planElem != null && planElem !is JsonNull -> {
                    loadedFromSpec = null
                    PikAiJson.decodeFromJsonElement(LoopPlan.serializer(), planElem) to false
                }
                spec != null -> {
                    val loaded = LoopPlanLoader.resolve(
                        spec = spec,
                        goal = goal,
                        cwd = session.cwd,
                        agentDir = session.agentDir,
                        projectTrusted = session.isProjectTrusted,
                        maxIterationsOverride = maxIter,
                        verifierCommandOverride = verifier,
                        fs = session.fs,
                    )
                    loadedFromSpec = loaded
                    loaded.plan to loaded.fromProjectConfig
                }
                else -> return emit(rpcError(id, type, "Missing 'plan' or 'spec'"))
            }

            val host = LoopRuntimeHost.fromExistingSession(session)
            val options = LoopStartOptions(
                runId = explicitRunId ?: LoopStartOptions().runId,
                fromProjectConfig = fromProject,
                startPaused = startPaused,
                debugSessionParamsOverride = debugSessionParams,
            )
            val handle = loopHolder.startLocked(scope, emitRawLine) {
                LoopOrchestrator.start(host = host, plan = plan, options = options, scope = scope)
            }
            if (spec != null && loadedFromSpec != null && (!fromProject || session.isProjectTrusted)) {
                val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                    spec = spec,
                    loaded = loadedFromSpec,
                    cwd = session.cwd,
                    agentDir = session.agentDir,
                    fs = session.fs,
                )
                if (session.settingsManager.setLoopLastTemplate(canonicalSpec)) {
                    runCatching { session.settingsManager.saveGlobal() }
                }
            }
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put("runId", handle.runId)
                        put("planId", plan.id)
                        put("status", handle.snapshot.value.status.name)
                    },
                ),
            )
        }
        "loop_resume" -> {
            val runId = cmd["runId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val current = loopHolder.handle
            if (runId == null && current != null && current.isActive) {
                current.resume()
                emit(rpcSuccess(id, type, buildJsonObject { put("runId", current.runId) }))
            } else if (runId != null) {
                val startPaused = cmd["startPaused"]?.jsonPrimitive?.booleanOrNull ?: false
                val debugSessionParams = cmd["debugSessionParams"]?.jsonPrimitive?.booleanOrNull
                val host = LoopRuntimeHost.fromExistingSession(session)
                val handle = loopHolder.startLocked(scope, emitRawLine) {
                    LoopOrchestrator.resume(
                        host = host,
                        runId = runId,
                        startPaused = startPaused,
                        scope = scope,
                        debugSessionParamsOverride = debugSessionParams,
                    )
                }
                emit(rpcSuccess(id, type, buildJsonObject { put("runId", handle.runId) }))
            } else {
                emit(rpcError(id, type, "No active paused loop and no 'runId' provided"))
            }
        }
        "loop_pause" -> {
            val handle = loopHolder.handle ?: return emit(rpcError(id, type, "No active loop"))
            val reason = cmd["reason"]?.jsonPrimitive?.contentOrNull ?: "Paused via RPC"
            handle.pause(reason)
            emit(rpcSuccess(id, type, buildJsonObject { put("runId", handle.runId) }))
        }
        "loop_step_once" -> {
            val handle = loopHolder.handle ?: return emit(rpcError(id, type, "No active loop"))
            val trackId = cmd["trackId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            handle.stepOnce(trackId)
            emit(rpcSuccess(id, type, buildJsonObject { put("runId", handle.runId) }))
        }
        "loop_steer", "loop_inject" -> {
            val handle = loopHolder.handle ?: return emit(rpcError(id, type, "No active loop"))
            val text = (cmd["text"] ?: cmd["message"])?.jsonPrimitive?.contentOrNull
                ?: return emit(rpcError(id, type, "Missing 'text' or 'message'"))
            val trackId = cmd["trackId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val modeRaw = cmd["mode"]?.jsonPrimitive?.contentOrNull?.lowercase()
            val mode = if (modeRaw == "steer_now" || modeRaw == "steer") DirectiveMode.STEER_NOW else DirectiveMode.NEXT_STEP_NOTE
            val directive = handle.injectDirective(text, trackId, mode)
            emit(rpcSuccess(id, type, buildJsonObject { put("directiveId", directive.id) }))
        }
        "loop_stop" -> {
            val reason = cmd["reason"]?.jsonPrimitive?.contentOrNull ?: "Stopped via RPC"
            val runId = loopHolder.stopActive(reason)
                ?: return emit(rpcError(id, type, "No active loop"))
            emit(rpcSuccess(id, type, buildJsonObject { put("runId", runId) }))
        }
        "loop_get_state" -> {
            val handle = loopHolder.handle
            if (handle != null) {
                emit(
                    rpcSuccess(
                        id,
                        type,
                        PikAiJson.encodeToJsonElement(LoopRunSnapshot.serializer(), handle.snapshot.value),
                    ),
                )
            } else {
                emit(rpcSuccess(id, type, buildJsonObject { put("active", false) }))
            }
        }
        "loop_list" -> {
            val runs = LoopLedgerStore.listRuns(
                cwd = session.cwd,
                fs = session.fs,
                agentDir = session.agentDir,
                sessionDir = session.sessionManager.getSessionDir(),
            )
            emit(
                rpcSuccess(
                    id,
                    type,
                    buildJsonObject {
                        put(
                            "runs",
                            buildJsonArray {
                                for (r in runs) {
                                    add(
                                        buildJsonObject {
                                            put("runId", r.runId)
                                            put("planId", r.planId)
                                            put("planName", r.planName)
                                            put("goal", r.goal)
                                            put("status", r.status.name)
                                            put("totalSteps", r.totalSteps)
                                            put("updatedAtMs", r.updatedAtMs)
                                        },
                                    )
                                }
                            },
                        )
                    },
                ),
            )
        }
        else -> emit(rpcError(id, type, "Unknown command: $type"))
    }
}

private fun parseImages(elem: JsonElement?): List<ImageContent> {
    if (elem !is JsonArray) return emptyList()
    return elem.mapNotNull { item ->
        runCatching { PikAiJson.decodeFromJsonElement(ImageContent.serializer(), item) }.getOrNull()
    }
}

private fun parseQueueMode(raw: String?): QueueMode? = when (raw) {
    "all" -> QueueMode.ALL
    "one-at-a-time" -> QueueMode.ONE_AT_A_TIME
    else -> null
}
