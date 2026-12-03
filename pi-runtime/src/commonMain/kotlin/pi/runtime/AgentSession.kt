package pi.runtime

import kotlin.text.CharacterCodingException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pi.agent.core.AgentRunJournal
import pi.agent.core.AgentRunner
import pi.agent.core.AgentState
import pi.agent.core.PromptResult
import pi.agent.core.RunResult
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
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
    private val scope: CoroutineScope,
    private val log: SessionLog,
    initial: SessionSnapshot,
    private val provider: ModelProvider,
    private val model: ModelId,
    private val tools: ToolRegistry,
    private val clock: () -> Long,
) {
    private val attachedAt = initial.position
    private var position: SessionPosition = attachedAt
    private var intentId: String? = null
    private val writeFailure = MutableStateFlow<SessionLogException?>(null)
    private val admission = Mutex()
    private val compacting = MutableStateFlow(false)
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

    suspend fun prompt(message: Message.User): PromptResult = startPrompt { runner.prompt(message, journal) }

    suspend fun promptWithOrderedEvents(message: Message.User, pendingEventLimit: Int = 64): PromptResult =
        startPrompt { runner.promptWithOrderedEvents(message, journal, pendingEventLimit) }

    suspend fun steer(runId: Long, message: Message.User): Boolean = runner.steer(runId, message)

    suspend fun followUp(runId: Long, message: Message.User): Boolean = runner.followUp(runId, message)

    suspend fun abortAndJoin(runId: Long): RunResult? = runner.abortAndJoin(runId)

    suspend fun agentState(): AgentState = runner.snapshot()

    suspend fun snapshot(): SessionSnapshot = log.snapshot()

    suspend fun project(): SessionProjection = log.project()

    /** Estimates the next request from the latest committed branch and the attached tool definitions. */
    suspend fun planContext(budget: ContextBudget): ContextPlan =
        log.planContext(budget, tools.definitions, usageAfter = attachedAt)

    /** Summarizes a complete-turn prefix while idle and persists it against the planned position. */
    suspend fun compact(
        budget: ContextBudget,
        summaryProvider: ModelProvider = provider,
        summaryModel: ModelId = model,
    ): CompactionResult {
        require(summaryModel.provider.isNotBlank() && summaryModel.id.isNotBlank()) {
            "The summary provider and model ID must be non-blank."
        }
        admission.withLock {
            checkWritable()
            scope.coroutineContext.ensureActive()
            if (compacting.value || runner.snapshot().activeRun != null) return CompactionResult.Busy
            compacting.value = true
        }
        try {
            return coroutineScope {
                val operation = coroutineContext.job
                val owner = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!scope.isActive) operation.cancel()
                    }
                }
                try {
                    compactBranch(budget, summaryProvider, summaryModel)
                } finally {
                    owner.cancel()
                }
            }
        } finally {
            compacting.value = false
        }
    }

    private suspend fun startPrompt(start: suspend () -> PromptResult): PromptResult = admission.withLock {
        check(!compacting.value) { "Session compaction is in progress." }
        checkWritable()
        start()
    }

    private suspend fun compactBranch(
        budget: ContextBudget,
        summaryProvider: ModelProvider,
        summaryModel: ModelId,
    ): CompactionResult {
        val plan = planContext(budget)
        if (plan.position != position) {
            throw failedWrite(SessionLogException(SessionLogException.Code.CONFLICT, "The active session position changed."))
        }
        val cut = plan.cut ?: return CompactionResult.Skipped(plan)
        val request = summaryRequest(summaryModel, cut.messagesToSummarize)
        val reply = try {
            summaryProvider.stream(request).filterIsInstance<ModelEvent.Finished>().firstOrNull()?.message
                ?: return CompactionResult.Failed(ModelFailure.MissingTerminal)
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            return CompactionResult.Failed(ModelFailure.Stream("The summary model stream failed."))
        }
        when (val stop = reply.stopReason) {
            StopReason.Stop -> Unit
            StopReason.Aborted -> return CompactionResult.Aborted
            StopReason.Length -> return invalidSummary("The summary reached the model's output limit.")
            StopReason.ToolUse -> return invalidSummary("The summary response requested tools.")
            is StopReason.Error -> return CompactionResult.Failed(stop.failure)
        }
        if (reply.content.any { it is ContentBlock.ToolCall }) return invalidSummary("The summary response requested tools.")
        val summary = reply.content.filterIsInstance<ContentBlock.Text>().joinToString("") { it.text }.trim()
        if (summary.isEmpty()) return invalidSummary("The model returned a blank summary.")
        try {
            summary.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return invalidSummary("The model returned an invalid Unicode summary.")
        }

        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        return withContext(NonCancellable) {
            position = try {
                log.appendCompaction(plan, Uuid.random().toString(), clock(), summary, summaryModel)
            } catch (cause: Exception) {
                throw failedWrite(cause)
            }
            runner.replaceIdleMessages(log.project().messages)
            CompactionResult.Applied(position)
        }
    }

    private fun invalidSummary(message: String) = CompactionResult.Failed(ModelFailure.InvalidResponse(message))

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
            throw failedWrite(cause)
        }
    }

    private fun failedWrite(cause: Exception): SessionLogException {
        val code = (cause as? SessionLogException)?.code ?: SessionLogException.Code.IO
        return SessionLogException(code, "Reopen the session log after a failed write.", cause).also {
            writeFailure.value = it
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
