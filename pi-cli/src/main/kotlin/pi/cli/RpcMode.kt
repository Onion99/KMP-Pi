package pi.cli

import java.io.InputStream
import kotlin.text.CharacterCodingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.ToolRegistry
import pi.ai.Message
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.runtime.AgentSession
import pi.runtime.CompactionResult
import pi.runtime.SessionEvent
import pi.runtime.SessionPromptResult
import pi.runtime.SessionSettled
import pi.session.SessionLogException

internal suspend fun runRpc(
    session: CliSession,
    persistent: AgentSession?,
    provider: OpenAiChatCompletionsProvider,
    tools: ToolRegistry,
    autoCompactionEnabled: Boolean,
    output: JsonOutput,
    stdin: InputStream,
): CliResult = coroutineScope {
    val records = output.startRpc()
    try {
        launch { output.await() }
        val frames = readRpcInput(stdin)
        try {
            val agent = RpcAgent(this, session, persistent, provider, tools, autoCompactionEnabled)
            val connection = RpcConnection(this, agent, records::send)
            session.recovery?.let { records.send(it.toJson()) }
            for (frame in frames) connection.handle(frame)
            connection.abort()
            if (agent.persistenceFailed) CliResult(1, diagnostic = REOPEN_SESSION) else CliResult(0)
        } finally {
            frames.cancel()
        }
    } finally {
        records.close()
    }
}

private class RpcConnection(
    private val scope: CoroutineScope,
    private val agent: RpcAgent,
    private val send: suspend (JsonObject) -> Unit,
) {
    private var prompt: RpcPrompt? = null

    suspend fun handle(frame: ByteArray) {
        val fields = frame.rpcObject()
        val name = fields?.string("type")?.takeUnless(String::isBlank)
        val request = RpcRequest(name ?: "parse", fields?.string("id"))
        val response = when {
            fields == null -> request.failure("Expected a UTF-8 JSON command object.")
            "id" in fields && request.id == null -> request.failure("The command id must be a string.")
            name == null -> request.failure("The command type must be a non-blank string.")
            else -> when (name) {
                "prompt" -> startPrompt(request, fields)
                "abort" -> {
                    abort()
                    request.success()
                }
                "get_state" -> request.success(agent.state(prompt?.isAdmitting == true))
                else -> request.failure("Unknown command: $name")
            }
        }
        response?.let { send(it) }
    }

    suspend fun abort() {
        prompt?.abort()
        prompt = null
    }

    private suspend fun startPrompt(request: RpcRequest, fields: JsonObject): JsonObject? {
        val message = fields.string("message")
        if (message.isNullOrBlank()) return request.failure("The prompt message must be a non-blank string.")
        if ("images" in fields || "streamingBehavior" in fields) {
            return request.failure("RPC prompts accept only a text message.")
        }
        val previous = prompt
        if (previous?.isBusy == true) return request.failure("The session is busy.")
        previous?.awaitOutput()
        prompt = RpcPrompt(scope, agent, request, Message.User(message), send)
        return null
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
                send(request.success(buildJsonObject { put("disposition", "started") }))
                val projection = JsonEventProjection(agent.model.id, send)
                outcome.run.compaction?.toJson()?.let { send(it) }
                outcome.run.events.collect { event ->
                    when (event) {
                        is SessionEvent.Agent -> projection.emit(event.event)
                        is SessionSettled -> {
                            val error = if (agent.persistenceFailed) REOPEN_SESSION else event.result.jsonDiagnostic()
                            terminal = true
                            send(agentSettledRecord(event.aborted, error))
                        }
                    }
                }
            }
        }
    }

    val isAdmitting: Boolean get() = !admission.isCompleted
    val isBusy: Boolean get() = !terminal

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

private class RpcAgent(
    scope: CoroutineScope,
    private val session: CliSession,
    private val persistent: AgentSession?,
    provider: OpenAiChatCompletionsProvider,
    tools: ToolRegistry,
    private val autoCompactionEnabled: Boolean,
) {
    val model = provider.model
    private val memory = if (persistent == null) AgentRunner(scope, provider, model.id, tools) else null
    val persistenceFailed: Boolean get() = persistent?.persistenceFailure != null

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

    suspend fun state(admitting: Boolean): JsonObject {
        val state = persistent?.agentState() ?: checkNotNull(memory).snapshot()
        val run = state.activeRun
        return buildJsonObject {
            put("sessionId", session.id)
            session.file?.let { put("sessionFile", it.toString()) }
            putJsonObject("model") {
                put("provider", model.id.provider)
                put("id", model.id.id)
                put("api", "openai-completions")
                put("maxTokens", model.maxOutputTokens)
                if (autoCompactionEnabled) put("contextWindow", model.contextWindow)
            }
            put("isStreaming", run != null)
            put("isCompacting", autoCompactionEnabled && admitting && run == null)
            put("autoCompactionEnabled", autoCompactionEnabled)
            put("messageCount", state.messages.size)
            put("pendingMessageCount", run?.pendingInputs?.let { it.steering.size + it.followUp.size } ?: 0)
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

private data class RpcRequest(val name: String, val id: String?) {
    fun success(data: JsonObject? = null): JsonObject = response(success = true, data = data)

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
