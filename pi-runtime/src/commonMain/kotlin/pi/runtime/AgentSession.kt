package pi.runtime

import kotlin.text.CharacterCodingException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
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
import pi.agent.core.RunStopReason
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
import pi.session.RunEndMetadata
import pi.session.RunOutcome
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
    provider: ModelProvider,
    model: ModelId,
    private val tools: ToolRegistry,
    automaticCompactionBudget: ContextBudget?,
    private val clock: () -> Long,
) {
    private var usageAfter = initial.position
    private var position: SessionPosition = initial.position
    private var intentId: String? = null
    private val writeFailure = MutableStateFlow<SessionLogException?>(null)
    private val admission = Mutex()
    private val compacting = MutableStateFlow(false)
    private val changingSession = MutableStateFlow(false)
    private val configuration = MutableStateFlow(ModelConfiguration(provider, model, automaticCompactionBudget))
    private var currentRunId = 0L
    private var runStartId: String? = null
    private val journal = object : AgentRunJournal {
        override suspend fun started(runId: Long) {
            currentRunId = runId
            runStartId = null
        }

        override suspend fun append(message: Message) = this@AgentSession.append(message)

        override suspend fun finished(result: RunResult) {
            checkWritable()
            val outcome = when (result.reason) {
                RunStopReason.Completed -> RunOutcome.COMPLETED
                RunStopReason.Cancelled -> RunOutcome.CANCELLED
                RunStopReason.Length -> RunOutcome.LENGTH
                RunStopReason.TurnLimit -> RunOutcome.TURN_LIMIT
                is RunStopReason.ModelError -> RunOutcome.MODEL_ERROR
                is RunStopReason.InternalError -> RunOutcome.INTERNAL_ERROR
            }
            val end = RunEndMetadata(
                startEntryId = checkNotNull(runStartId),
                outcome = outcome,
                turns = result.turns,
                modelFailure = (result.reason as? RunStopReason.ModelError)?.failure,
                internalError = (result.reason as? RunStopReason.InternalError)?.message,
                pendingSteering = result.pendingInputs.steering,
                pendingFollowUp = result.pendingInputs.followUp,
            )
            try {
                position = log.appendRunEnd(position, Uuid.random().toString(), clock(), end)
            } catch (cause: Exception) {
                throw failedWrite(cause)
            }
        }
    }

    private val runner = AgentRunner(
        scope = scope,
        provider = ModelProvider { request ->
            flow {
                val selected = configuration.value
                emitAll(selected.provider.stream(request.copy(model = selected.model, messages = log.project().messages)))
            }
        },
        model = model,
        tools = tools,
        initialMessages = SessionProjector.project(initial).messages,
        clock = clock,
    )

    /** The write failure that requires reopening the log, if any. */
    val persistenceFailure: SessionLogException? get() = writeFailure.value

    /** The host-selected request model, published only after a model change is persisted. */
    val model: ModelId get() = configuration.value.model

    /** The current host-supplied budget; null disables automatic compaction. */
    val automaticCompactionBudget: ContextBudget? get() = configuration.value.automaticCompactionBudget

    /**
     * Persists an explicit selection while idle, then publishes its host-owned provider and budget together.
     * Supply the new model's budget explicitly; omitting it disables automatic compaction.
     */
    suspend fun setModel(
        model: ModelId,
        provider: ModelProvider,
        automaticCompactionBudget: ContextBudget? = null,
    ): SessionPosition {
        validateModel(model)
        admission.withLock {
            check(!changingSession.value && !compacting.value) { "A session operation is in progress." }
            val activeRunId = runner.activeRunId()
            checkWritable()
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            check(activeRunId == null) { "The model can only be changed between runs." }
            changingSession.value = true
        }
        try {
            val id = Uuid.random().toString()
            val timestamp = clock()
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            return withContext(NonCancellable) {
                position = try {
                    log.appendModelChange(position, id, timestamp, model)
                } catch (cause: Exception) {
                    throw failedWrite(cause)
                }
                configuration.value = ModelConfiguration(provider, model, automaticCompactionBudget)
                position
            }
        } finally {
            changingSession.value = false
        }
    }

    /**
     * Selects an existing entry, or an empty branch with null, between runs.
     * Persists the selection before refreshing the transcript; the host's model configuration is retained.
     */
    suspend fun setLeaf(leafId: String?): SessionPosition {
        admission.withLock {
            check(!changingSession.value && !compacting.value) { "A session operation is in progress." }
            val activeRunId = runner.activeRunId()
            checkWritable()
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            check(activeRunId == null) { "The branch can only be changed between runs." }
            val snapshot = log.snapshot()
            if (snapshot.position != position) {
                throw failedWrite(SessionLogException(SessionLogException.Code.CONFLICT, "The active session position changed."))
            }
            require(leafId == null || snapshot.entries.any { it.id == leafId }) { "The selected leaf does not exist." }
            changingSession.value = true
        }
        try {
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            return withContext(NonCancellable) {
                position = try {
                    log.setLeaf(position, leafId)
                } catch (cause: Exception) {
                    throw failedWrite(cause)
                }
                // The selected branch may predate a provider change outside its own parent chain.
                usageAfter = position
                intentId = null
                runner.replaceIdleMessages(log.project().messages)
                position
            }
        } finally {
            changingSession.value = false
        }
    }

    suspend fun prompt(text: String): PromptResult = prompt(Message.User(text))

    suspend fun prompt(message: Message.User): PromptResult = startPrompt(message, pendingEventLimit = null).result

    suspend fun promptWithOrderedEvents(message: Message.User, pendingEventLimit: Int = 64): PromptResult =
        startPrompt(message, pendingEventLimit).result

    /** Starts the same prompt with a stream that ends at the session's settlement boundary. */
    suspend fun promptWithSessionEvents(
        message: Message.User,
        pendingEventLimit: Int? = null,
    ): SessionPromptResult {
        val (prompt, compaction) = startPrompt(message, pendingEventLimit)
        return when (prompt) {
            is PromptResult.Accepted -> SessionPromptResult.Accepted(SessionRun(prompt.run, compaction))
            is PromptResult.Busy -> SessionPromptResult.Busy(prompt.runId)
            PromptResult.ScopeClosed -> SessionPromptResult.ScopeClosed
        }
    }

    suspend fun steer(runId: Long, message: Message.User): Boolean = runner.steer(runId, message)

    suspend fun followUp(runId: Long, message: Message.User): Boolean = runner.followUp(runId, message)

    suspend fun abortAndJoin(runId: Long): RunResult? = runner.abortAndJoin(runId)

    suspend fun agentState(): AgentState = runner.snapshot()

    suspend fun snapshot(): SessionSnapshot = log.snapshot()

    suspend fun project(): SessionProjection = log.project()

    /** Estimates the next request; rejects planning while a model or branch change is being committed. */
    suspend fun planContext(budget: ContextBudget): ContextPlan = admission.withLock {
        check(!changingSession.value) { "A session change is in progress." }
        log.planContext(budget, tools.definitions, usageAfter = usageAfter)
    }

    /** Summarizes a complete-turn prefix while idle and persists it against the planned position. */
    suspend fun compact(
        budget: ContextBudget,
        summaryProvider: ModelProvider? = null,
        summaryModel: ModelId? = null,
    ): CompactionResult {
        summaryModel?.let { validateModel(it) }
        val selected = admission.withLock {
            val activeRunId = runner.activeRunId()
            checkWritable()
            scope.coroutineContext.ensureActive()
            if (changingSession.value || compacting.value || activeRunId != null) return CompactionResult.Busy
            val selected = configuration.value
            validateModel(summaryModel ?: selected.model)
            compacting.value = true
            selected
        }
        try {
            return compactInSessionScope(budget, summaryProvider ?: selected.provider, summaryModel ?: selected.model)
        } finally {
            compacting.value = false
        }
    }

    private suspend fun startPrompt(message: Message.User, pendingEventLimit: Int?): PromptAdmission {
        require(pendingEventLimit == null || pendingEventLimit > 0) { "pendingEventLimit must be positive" }
        val budget = admission.withLock {
            check(!changingSession.value) { "A session change is in progress." }
            check(!compacting.value) { "Session compaction is in progress." }
            // An idle runner has finished publishing any journal failure for its last run.
            val activeRunId = runner.activeRunId()
            checkWritable()
            currentCoroutineContext().ensureActive()
            if (activeRunId != null) return PromptAdmission(PromptResult.Busy(activeRunId))
            val budget = automaticCompactionBudget ?: return PromptAdmission(startRun(message, pendingEventLimit))
            if (!scope.isActive) return PromptAdmission(PromptResult.ScopeClosed)
            compacting.value = true
            budget
        }
        try {
            val selected = configuration.value
            val compaction = compactInSessionScope(budget, selected.provider, selected.model)
            return admission.withLock {
                currentCoroutineContext().ensureActive()
                PromptAdmission(startRun(message, pendingEventLimit), compaction)
            }
        } finally {
            compacting.value = false
        }
    }

    private suspend fun startRun(message: Message.User, pendingEventLimit: Int?): PromptResult =
        if (pendingEventLimit == null) runner.prompt(message, journal)
        else runner.promptWithOrderedEvents(message, journal, pendingEventLimit)

    private suspend fun compactInSessionScope(
        budget: ContextBudget,
        summaryProvider: ModelProvider,
        summaryModel: ModelId,
    ): CompactionResult = coroutineScope {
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
            withContext(NonCancellable) { owner.cancelAndJoin() }
        }
    }

    private data class PromptAdmission(val result: PromptResult, val compaction: CompactionResult? = null)

    private class ModelConfiguration(
        val provider: ModelProvider,
        val model: ModelId,
        val automaticCompactionBudget: ContextBudget?,
    )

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
        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        var received: Message.Assistant? = null
        try {
            flow { coroutineScope { emitAll(summaryProvider.stream(request)) } }
                .onEach { event -> if (event is ModelEvent.Finished) received = event.message }
                .filterIsInstance<ModelEvent.Finished>()
                .firstOrNull()
        } catch (cause: Exception) {
            // Capture the reply before flow cleanup or child joins can fail, as in the agent loop.
            if (received == null) {
                if (cause is CancellationException) throw cause
                return CompactionResult.Failed(ModelFailure.Stream("The summary model stream failed."))
            }
        }
        // A summary is optional work: cancellation before the commit still discards it and its pending prompt.
        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        val reply = received ?: return CompactionResult.Failed(ModelFailure.MissingTerminal)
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
                runStartId == null && message is Message.User -> log.appendRunStart(
                    position, id, time, message, currentRunId,
                ).also {
                    runStartId = id
                    intentId = null
                }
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
        ): AgentSession = attach(scope, log, provider, model, tools, automaticCompactionBudget = null, clock = clock)

        /** Enables one automatic compaction check per new prompt when a budget is supplied. */
        suspend fun attach(
            scope: CoroutineScope,
            log: SessionLog,
            provider: ModelProvider,
            model: ModelId,
            tools: ToolRegistry = ToolRegistry(),
            automaticCompactionBudget: ContextBudget?,
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): AgentSession {
            validateModel(model)
            return AgentSession(scope, log, log.snapshot(), provider, model, tools, automaticCompactionBudget, clock)
        }

        private fun validateModel(model: ModelId) {
            require(model.provider.isNotBlank() && model.id.isNotBlank()) {
                "The provider and model ID must be non-blank."
            }
            try {
                model.provider.encodeToByteArray(throwOnInvalidSequence = true)
                model.id.encodeToByteArray(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("The provider and model ID must be valid Unicode.")
            }
        }
    }
}
