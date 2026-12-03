package pi.runtime

import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import pi.agent.core.AgentRunJournal
import pi.agent.core.AgentRunner
import pi.agent.core.AgentState
import pi.agent.core.PromptResult
import pi.agent.core.RunResult
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.session.ContextBudget
import pi.session.ContextPlan
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionPosition
import pi.session.SessionProjection
import pi.session.SessionProjector
import pi.session.SessionSnapshot

/** Runs an agent on the active branch of a host-owned session log. */
class AgentSession private constructor(
    scope: CoroutineScope,
    private val log: SessionLog,
    initial: SessionSnapshot,
    provider: ModelProvider,
    model: ModelId,
    private val tools: ToolRegistry,
    private val clock: () -> Long,
) {
    private val attachedAt = initial.position
    private var position: SessionPosition = attachedAt
    private var intentId: String? = null
    private val writeFailure = MutableStateFlow<SessionLogException?>(null)
    private val journal = AgentRunJournal { message -> append(message) }

    private val runner = AgentRunner(
        scope = scope,
        provider = ModelProvider { request ->
            flow { emitAll(provider.stream(request.copy(messages = log.project().messages))) }
        },
        model = model,
        tools = tools,
        initialMessages = SessionProjector.project(initial).messages,
        clock = clock,
    )

    /** The write failure that requires reopening the log, if any. */
    val persistenceFailure: SessionLogException? get() = writeFailure.value

    suspend fun prompt(text: String): PromptResult = prompt(Message.User(text))

    suspend fun prompt(message: Message.User): PromptResult {
        checkWritable()
        return runner.prompt(message, journal)
    }

    suspend fun promptWithOrderedEvents(message: Message.User, pendingEventLimit: Int = 64): PromptResult {
        checkWritable()
        return runner.promptWithOrderedEvents(message, journal, pendingEventLimit)
    }

    suspend fun steer(runId: Long, message: Message.User): Boolean = runner.steer(runId, message)

    suspend fun followUp(runId: Long, message: Message.User): Boolean = runner.followUp(runId, message)

    suspend fun abortAndJoin(runId: Long): RunResult? = runner.abortAndJoin(runId)

    suspend fun agentState(): AgentState = runner.snapshot()

    suspend fun snapshot(): SessionSnapshot = log.snapshot()

    suspend fun project(): SessionProjection = log.project()

    /** Estimates the next request from the latest committed branch and the attached tool definitions. */
    suspend fun planContext(budget: ContextBudget): ContextPlan =
        log.planContext(budget, tools.definitions, usageAfter = attachedAt)

    private fun checkWritable() {
        persistenceFailure?.let { throw it }
    }

    private suspend fun append(message: Message) {
        checkWritable()
        try {
            val id = Uuid.random().toString()
            val time = clock()
            position = when {
                message is Message.ToolResult -> log.appendToolResult(
                    position,
                    id,
                    time,
                    checkNotNull(intentId),
                    message,
                )
                message is Message.Assistant &&
                    (message.stopReason == StopReason.Stop || message.stopReason == StopReason.ToolUse) &&
                    message.content.any { it is ContentBlock.ToolCall } -> {
                    log.appendToolIntent(position, id, time, message).also { intentId = id }
                }
                else -> log.append(position, id, time, message).also {
                    if (message !is Message.System) intentId = null
                }
            }
        } catch (cause: Exception) {
            val code = (cause as? SessionLogException)?.code ?: SessionLogException.Code.IO
            val failure = SessionLogException(code, "Reopen the session log after a failed write.", cause)
            writeFailure.value = failure
            throw failure
        }
    }

    companion object {
        /** Attaches to an open log. Use the returned session as this log handle's writer. */
        suspend fun attach(
            scope: CoroutineScope,
            log: SessionLog,
            provider: ModelProvider,
            model: ModelId,
            tools: ToolRegistry = ToolRegistry(),
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): AgentSession = AgentSession(scope, log, log.snapshot(), provider, model, tools, clock)
    }
}
