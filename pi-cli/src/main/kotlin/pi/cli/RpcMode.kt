package pi.cli

import java.io.InputStream
import kotlin.text.CharacterCodingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.ToolRegistry
import pi.ai.Message
import pi.ai.ModelProvider
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.runtime.AgentSession
import pi.runtime.CompactionResult
import pi.runtime.SessionEvent
import pi.runtime.SessionPromptResult
import pi.runtime.SessionSettled
import pi.session.ContextBudget
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionRecord

internal data class RpcModelConfiguration(
    val provider: OpenAiChatCompletionsProvider,
    val compactionBudget: ContextBudget?,
    val overflowRecovery: Boolean = false,
) {
    val model get() = provider.model

    fun toJson(): JsonObject = buildJsonObject {
        put("provider", model.id.provider)
        put("id", model.id.id)
        put("api", "openai-completions")
        put("maxTokens", model.maxOutputTokens)
        compactionBudget?.let { put("contextWindow", it.contextWindow) }
    }
}

internal suspend fun runRpc(
    session: CliSession,
    persistent: AgentSession?,
    provider: OpenAiChatCompletionsProvider,
    tools: ToolRegistry,
    compactionBudget: ContextBudget?,
    output: JsonOutput,
    stdin: InputStream,
    models: List<RpcModelConfiguration> = listOf(RpcModelConfiguration(provider, compactionBudget)),
): CliResult = coroutineScope {
    require(models.isNotEmpty()) { "RPC mode requires at least one model configuration." }
    val records = output.startRpc()
    try {
        launch { output.await() }
        val frames = readRpcInput(stdin)
        try {
            val agent = RpcAgent(this, session, persistent, models.first(), tools, models)
            val connection = RpcConnection(this, agent, records::send)
            session.recovery?.let { records.send(it.toJson()) }
            for (frame in frames) connection.handle(frame)
            connection.abort()
            if (connection.persistenceFailed) CliResult(1, diagnostic = REOPEN_SESSION) else CliResult(0)
        } finally {
            frames.cancel()
        }
    } finally {
        records.close()
    }
}

private class RpcConnection(
    private val scope: CoroutineScope,
    private var agent: RpcAgent,
    private val send: suspend (JsonObject) -> Unit,
) {
    private var prompt: RpcPrompt? = null
    private var compaction: RpcCompaction? = null
    private var previousPersistenceFailed = false

    private val isBusy: Boolean get() = prompt?.isBusy == true || compaction?.isBusy == true
    val persistenceFailed: Boolean get() = previousPersistenceFailed || agent.persistenceFailed

    suspend fun handle(frame: ByteArray) {
        val fields = frame.rpcObject()
        val name = fields?.string("type")?.takeUnless(String::isBlank)
        val request = RpcRequest(name ?: "parse", fields?.string("id"))
        val response = when {
            fields == null -> request.failure("Expected a UTF-8 JSON command object.")
            "id" in fields && request.id == null -> request.failure("The command id must be a string.")
            name == null -> request.failure("The command type must be a non-blank string.")
            else -> when (name) {
                "prompt" -> handleInput(request, fields)
                "steer" -> handleInput(request, fields, RpcInputQueue.STEERING)
                "follow_up" -> handleInput(request, fields, RpcInputQueue.FOLLOW_UP)
                "compact" -> handleCompaction(request, fields)
                "new_session" -> handleNewSession(request, fields)
                "switch_session" -> handleSwitchSession(request, fields)
                "set_model" -> handleSetModel(request, fields)
                "get_entries" -> handleGetEntries(request, fields)
                "set_leaf" -> handleSetLeaf(request, fields)
                "get_available_models" -> request.success(buildJsonObject {
                    put("models", buildJsonArray { agent.models.forEach { add(it.toJson()) } })
                })
                "abort" -> {
                    abort()
                    request.success()
                }
                "get_state" -> {
                    val compacting = compaction?.isBusy == true ||
                        (agent.hasCompactionBudget && prompt?.isAdmitting == true) ||
                        agent.isCompacting
                    request.success(agent.state(compacting))
                }
                else -> request.failure("Unknown command: $name")
            }
        }
        response?.let { send(it) }
    }

    suspend fun abort() {
        prompt?.abort()
        compaction?.abort()
        prompt = null
        compaction = null
    }

    private suspend fun awaitSettledOutput() {
        prompt?.awaitOutput()
        compaction?.awaitOutput()
        prompt = null
        compaction = null
    }

    private suspend fun handleInput(
        request: RpcRequest,
        fields: JsonObject,
        queue: RpcInputQueue? = null,
    ): JsonObject? {
        val text = fields.string("message")
        if (text.isNullOrBlank()) return request.failure("The ${request.name} message must be a non-blank string.")
        if ("images" in fields) return request.failure("RPC input commands accept only a text message.")
        val message = Message.User(text)
        if (queue != null) {
            if ("streamingBehavior" in fields) return request.failure("Only prompt accepts streamingBehavior.")
            return enqueueInput(request, queue, message)
        }
        val behavior = if ("streamingBehavior" in fields) {
            when (fields.string("streamingBehavior")) {
                "steer" -> RpcInputQueue.STEERING
                "followUp" -> RpcInputQueue.FOLLOW_UP
                else -> return request.failure("The streamingBehavior must be 'steer' or 'followUp'.")
            }
        } else null
        if (compaction?.isBusy == true) return request.failure("Session compaction is in progress.")
        if (prompt?.isBusy == true) {
            if (behavior == null) return request.failure("The session is busy.")
            return enqueueInput(request, behavior, message)
        }
        awaitSettledOutput()
        prompt = RpcPrompt(scope, agent, request, message, send)
        return null
    }

    private suspend fun handleCompaction(request: RpcRequest, fields: JsonObject): JsonObject? {
        if ("customInstructions" in fields) return request.failure("Compact uses the session's fixed summary instructions.")
        if (!agent.hasCompactionBudget) return request.failure("Compact requires a persistent session and a configured context window.")
        if (isBusy) return request.failure("The session is busy.")
        if (agent.persistenceFailed) return request.failure(REOPEN_SESSION)
        awaitSettledOutput()
        compaction = agent.startCompaction(request, send)
        return null
    }

    private suspend fun handleNewSession(request: RpcRequest, fields: JsonObject): JsonObject {
        if ("parentSession" in fields) return request.failure("Omit parentSession when starting a KMP session.")
        if (isBusy) return request.failure("The session is busy.")
        awaitSettledOutput()
        val next = try {
            agent.createNextSession()
        } catch (_: SessionLogException) {
            return request.failure("Could not create the new session file.")
        }
        return replaceSession(request, next)
    }

    private suspend fun handleSetModel(request: RpcRequest, fields: JsonObject): JsonObject {
        val provider = fields.string("provider")
        val modelId = fields.string("modelId")
        if (provider.isNullOrBlank() || modelId.isNullOrBlank()) {
            return request.failure("The provider and modelId must be non-blank strings.")
        }
        if (fields.keys.any { it !in setOf("id", "type", "provider", "modelId") }) {
            return request.failure("Set_model accepts only a configured provider and modelId.")
        }
        val selected = agent.models.singleOrNull { it.model.id.provider == provider && it.model.id.id == modelId }
            ?: return request.failure("The requested model is not configured for this connection.")
        if (isBusy) return request.failure("The session is busy.")
        if (agent.persistenceFailed) return request.failure(REOPEN_SESSION)
        awaitSettledOutput()
        try {
            agent.setModel(selected)
        } catch (_: SessionLogException) {
            return request.failure(REOPEN_SESSION)
        }
        return request.success(selected.toJson())
    }

    private suspend fun handleGetEntries(request: RpcRequest, fields: JsonObject): JsonObject {
        if (fields.keys.any { it !in setOf("id", "type", "since") }) {
            return request.failure("Get_entries accepts only an optional since entry ID.")
        }
        val since = fields.string("since")
        if ("since" in fields && since.isNullOrBlank()) {
            return request.failure("The since cursor must be a non-blank entry ID string.")
        }
        if (!agent.isPersistent) return request.failure("Get_entries requires a persistent session.")
        val entries = agent.entries(since)
            ?: return request.failure("The since entry does not exist in this session.")
        return request.success(entries)
    }

    private suspend fun handleSetLeaf(request: RpcRequest, fields: JsonObject): JsonObject? {
        if (fields.keys.any { it !in setOf("id", "type", "leafId") }) {
            return request.failure("Set_leaf accepts only a leafId entry ID or null.")
        }
        val leafId = fields.string("leafId")
        if ("leafId" !in fields || (fields["leafId"] != JsonNull && leafId.isNullOrBlank())) {
            return request.failure("The leafId must be an entry ID string or explicit null.")
        }
        if (!agent.isPersistent) return request.failure("Set_leaf requires a persistent session.")
        if (isBusy) return request.failure("The session is busy.")
        if (agent.persistenceFailed) return request.failure(REOPEN_SESSION)
        awaitSettledOutput()
        val position = try {
            agent.setLeaf(leafId)
        } catch (_: IllegalArgumentException) {
            return request.failure("The selected leaf does not exist in this session.")
        } catch (_: SessionLogException) {
            return request.failure(REOPEN_SESSION)
        }
        send(request.success(position))
        agent.branchRecovery()?.let { send(it.toJson()) }
        return null
    }

    private suspend fun handleSwitchSession(request: RpcRequest, fields: JsonObject): JsonObject? {
        val path = fields.string("sessionPath")
        if (path.isNullOrBlank()) return request.failure("The sessionPath must be a non-blank string.")
        if (isBusy) return request.failure("The session is busy.")
        awaitSettledOutput()
        val next = try {
            agent.switchSession(path)
        } catch (failure: UsageError) {
            return request.failure(failure.message)
        } catch (failure: SessionLogException) {
            val error = when (failure.code) {
                SessionLogException.Code.CONFLICT -> "The session file is in use. Try opening it again."
                SessionLogException.Code.NOT_FOUND -> "The session file or its directory does not exist."
                else -> "Could not open the session file."
            }
            return request.failure(error)
        }
        send(replaceSession(request, next))
        next.recovery?.let { send(it.toJson()) }
        return null
    }

    private fun replaceSession(request: RpcRequest, next: RpcAgent): JsonObject {
        previousPersistenceFailed = persistenceFailed
        agent = next
        return request.success(buildJsonObject { put("cancelled", false) })
    }

    private suspend fun enqueueInput(request: RpcRequest, queue: RpcInputQueue, message: Message.User): JsonObject =
        if (prompt?.enqueue(queue, message) == true) {
            request.accepted("queued")
        } else {
            request.failure("There is no active run accepting queued input.")
        }
}

private class RpcPrompt(
    scope: CoroutineScope,
    private val agent: RpcAgent,
    request: RpcRequest,
    message: Message.User,
    send: suspend (JsonObject) -> Unit,
) {
    private val admission = CompletableDeferred<RpcAdmission>()
    private val submission = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val outcome = try {
            val run = agent.start(message)
            if (run == null) {
                RpcAdmission.Rejected("The session could not accept the prompt.")
            } else {
                RpcAdmission.Accepted(run)
            }
        } catch (_: CancellationException) {
            RpcAdmission.Rejected("The prompt was cancelled before acceptance.")
        } catch (_: SessionLogException) {
            RpcAdmission.Rejected(REOPEN_SESSION)
        }
        admission.complete(outcome)
    }

    @Volatile
    private var terminal = false

    private val output = scope.launch {
        when (val outcome = admission.await()) {
            is RpcAdmission.Rejected -> {
                terminal = true
                send(request.failure(outcome.error))
            }
            is RpcAdmission.Accepted -> {
                send(request.accepted("started"))
                val projection = JsonEventProjection(agent.model.id, send)
                outcome.run.compaction?.toJson()?.let { send(it) }
                outcome.run.events.collect { event ->
                    when (event) {
                        is SessionEvent.Agent -> projection.emit(event.event)
                        is SessionEvent.Compaction -> event.toJson()?.let { send(it) }
                        is SessionSettled -> {
                            val error = if (agent.persistenceFailed) REOPEN_SESSION else event.result.jsonDiagnostic()
                            terminal = true
                            send(agentSettledRecord(event.aborted, error, event.result.pendingInputs))
                        }
                    }
                }
            }
        }
    }

    val isAdmitting: Boolean get() = !admission.isCompleted
    val isBusy: Boolean get() = !terminal

    suspend fun enqueue(queue: RpcInputQueue, message: Message.User): Boolean {
        if (isAdmitting) return false
        val accepted = admission.await() as? RpcAdmission.Accepted ?: return false
        return agent.enqueue(accepted.run.id, queue, message)
    }

    suspend fun awaitOutput() = output.join()

    suspend fun abort() {
        // During preflight, cancellation belongs to the submitting coroutine. Once accepted,
        // the runtime owns the run and its event collector must deliver the settled record.
        submission.cancelAndJoin()
        val accepted = admission.await() as? RpcAdmission.Accepted
        accepted?.let { agent.abort(it.run.id) }
        awaitOutput()
    }
}

private class RpcCompaction(
    scope: CoroutineScope,
    private val session: AgentSession,
    private val log: SessionLog,
    private val budget: ContextBudget,
    private val previousLeafId: String?,
    private val request: RpcRequest,
    send: suspend (JsonObject) -> Unit,
) {
    private val submission = scope.async {
        try {
            Result.success(session.compact(budget))
        } catch (failure: SessionLogException) {
            Result.failure(failure)
        }
    }

    @Volatile
    private var terminal = false

    private val output = scope.launch {
        val response = response()
        terminal = true
        send(response)
    }

    val isBusy: Boolean get() = !terminal

    suspend fun awaitOutput() = output.join()

    suspend fun abort() {
        submission.cancelAndJoin()
        awaitOutput()
    }

    private suspend fun response(): JsonObject = try {
        when (val result = submission.await().getOrThrow()) {
            is CompactionResult.Applied -> {
                val entry = checkNotNull(log.activeLeaf())
                check(entry.id == result.position.leafId)
                appliedResponse(entry)
            }
            is CompactionResult.Skipped -> request.success(buildJsonObject { put("status", "skipped") })
            is CompactionResult.Failed -> request.failure("Compaction failed. ${result.failure.diagnostic()}")
            CompactionResult.Aborted -> request.failure("The summary model aborted compaction.")
            CompactionResult.Busy -> request.failure("The session is busy.")
        }
    } catch (_: SessionLogException) {
        request.failure(REOPEN_SESSION)
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (session.persistenceFailure != null) {
            request.failure(REOPEN_SESSION)
        } else {
            // Cancellation can win delivery of the result after the summary has committed.
            val entry = log.activeLeaf()?.takeIf { it.id != previousLeafId && it.compaction != null }
            if (entry == null) request.failure("Compaction was cancelled.") else appliedResponse(entry)
        }
    }

    private suspend fun appliedResponse(entry: SessionRecord.Entry): JsonObject {
        val metadata = checkNotNull(entry.compaction)
        val estimatedTokensAfter = session.planContext(budget).estimate.contextTokens
        return request.success(buildJsonObject {
            put("status", "applied")
            put("summary", (entry.payload as Message.User).text)
            put("firstKeptEntryId", metadata.firstKeptEntryId)
            put("tokensBefore", metadata.tokensBefore)
            put("estimatedTokensAfter", estimatedTokensAfter)
        })
    }
}

private class RpcAgent(
    private val scope: CoroutineScope,
    private val session: CliSession,
    private val persistent: AgentSession?,
    initialModel: RpcModelConfiguration,
    private val tools: ToolRegistry,
    val models: List<RpcModelConfiguration>,
) {
    private val configuration = MutableStateFlow(initialModel)
    val model get() = configuration.value.model
    private val memory = if (persistent == null) AgentRunner(
        scope,
        ModelProvider { request ->
            flow {
                val selected = configuration.value
                emitAll(selected.provider.stream(request.copy(model = selected.model.id)))
            }
        },
        model.id,
        tools,
    ) else null
    private val compactionBudget get() = configuration.value.compactionBudget
    private val overflowRecovery get() = configuration.value.overflowRecovery
    val hasCompactionBudget: Boolean get() = persistent != null && compactionBudget != null
    val hasOverflowRecovery: Boolean get() = persistent != null && overflowRecovery
    val isCompacting: Boolean get() = persistent?.isCompacting == true
    val persistenceFailed: Boolean get() = persistent?.persistenceFailure != null
    val isPersistent: Boolean get() = persistent != null
    val recovery: SessionRecovery? get() = session.recovery

    suspend fun createNextSession(): RpcAgent = attach(session.createNext())

    suspend fun switchSession(path: String): RpcAgent = attach(resumeCliSession(session.cwd, path, "sessionPath"))

    suspend fun setModel(selected: RpcModelConfiguration) = withContext(NonCancellable) {
        persistent?.setModel(
            selected.model.id,
            selected.provider,
            selected.compactionBudget,
            selected.overflowRecovery && selected.compactionBudget != null,
            selected.compactionBudget?.let { selected.model.maxOutputTokens },
        )
        configuration.value = selected
    }

    suspend fun entries(since: String?): JsonObject? = checkNotNull(persistent).snapshot().entriesJson(since)

    suspend fun setLeaf(leafId: String?): JsonObject = withContext(NonCancellable) {
        val position = checkNotNull(persistent).setLeaf(leafId)
        buildJsonObject {
            put("leafId", position.leafId?.let(::JsonPrimitive) ?: JsonNull)
            put("seq", position.seq)
        }
    }

    suspend fun branchRecovery(): SessionRecovery? {
        return checkNotNull(persistent).project().recovery()
    }

    private suspend fun attach(next: CliSession): RpcAgent {
        val selected = configuration.value
        val runtime = next.attach(scope, selected.provider, tools, selected.compactionBudget, selected.overflowRecovery)
        return RpcAgent(scope, next, runtime, selected, tools, models)
    }

    suspend fun startCompaction(request: RpcRequest, send: suspend (JsonObject) -> Unit): RpcCompaction {
        val log = checkNotNull(session.log)
        val previousLeafId = log.activeLeaf()?.id
        return RpcCompaction(scope, checkNotNull(persistent), log, checkNotNull(compactionBudget), previousLeafId, request, send)
    }

    suspend fun start(message: Message.User): RpcRun? {
        if (persistent != null) {
            val result = persistent.promptWithSessionEvents(message, pendingEventLimit = 64) as? SessionPromptResult.Accepted
            val run = result?.run ?: return null
            return RpcRun(run.id, run.events, run.compaction)
        }
        val result = checkNotNull(memory).promptWithOrderedEvents(message) as? PromptResult.Accepted
        val run = result?.run ?: return null
        val events = flow {
            run.events.collect { emit(SessionEvent.Agent(it)) }
            emit(SessionSettled(run.awaitResult()))
        }
        return RpcRun(run.id, events)
    }

    suspend fun abort(runId: Long) {
        if (persistent != null) persistent.abortAndJoin(runId) else checkNotNull(memory).abortAndJoin(runId)
    }

    suspend fun enqueue(runId: Long, queue: RpcInputQueue, message: Message.User): Boolean = when (queue) {
        RpcInputQueue.STEERING -> persistent?.steer(runId, message) ?: checkNotNull(memory).steer(runId, message)
        RpcInputQueue.FOLLOW_UP -> persistent?.followUp(runId, message) ?: checkNotNull(memory).followUp(runId, message)
    }

    suspend fun state(compacting: Boolean): JsonObject {
        val state = persistent?.agentState() ?: checkNotNull(memory).snapshot()
        val run = state.activeRun
        val pendingCount = run?.pendingInputs?.let { it.steering.size + it.followUp.size }
            ?: persistent?.pendingInputCount()
            ?: 0
        return buildJsonObject {
            put("sessionId", session.id)
            session.file?.let { put("sessionFile", it.toString()) }
            put("model", configuration.value.toJson())
            put("isStreaming", run != null)
            put("isCompacting", compacting && run == null)
            put("autoCompactionEnabled", hasCompactionBudget)
            put("overflowRecoveryEnabled", hasOverflowRecovery)
            put("messageCount", state.messages.size)
            put("pendingMessageCount", pendingCount)
            run?.let {
                put("runId", it.runId)
                put("turn", it.turn)
            }
        }
    }
}

private sealed interface RpcAdmission {
    data class Accepted(val run: RpcRun) : RpcAdmission
    data class Rejected(val error: String) : RpcAdmission
}

private data class RpcRun(val id: Long, val events: Flow<SessionEvent>, val compaction: CompactionResult? = null)

private enum class RpcInputQueue { STEERING, FOLLOW_UP }

private data class RpcRequest(val name: String, val id: String?) {
    fun success(data: JsonObject? = null): JsonObject = response(success = true, data = data)

    fun accepted(disposition: String): JsonObject = success(buildJsonObject { put("disposition", disposition) })

    fun failure(error: String): JsonObject = response(success = false, error = error)

    private fun response(success: Boolean, data: JsonObject? = null, error: String? = null): JsonObject = jsonRecord("response") {
        put("command", name)
        id?.let { put("id", it) }
        put("success", success)
        data?.let { put("data", it) }
        error?.let { put("error", it) }
    }
}

private fun ByteArray.rpcObject(): JsonObject? = try {
    Json.parseToJsonElement(decodeToString(throwOnInvalidSequence = true)) as? JsonObject
} catch (_: SerializationException) {
    null
} catch (_: CharacterCodingException) {
    null
}

private fun JsonObject.string(key: String): String? {
    val value = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return try {
        value.encodeToByteArray(throwOnInvalidSequence = true)
        value
    } catch (_: CharacterCodingException) {
        null
    }
}
