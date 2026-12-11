package pi.runtime

import kotlin.concurrent.Volatile
import kotlin.text.CharacterCodingException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pi.agent.core.AgentEvent
import pi.agent.core.AgentRun
import pi.agent.core.AgentRunJournal
import pi.agent.core.AgentRunner
import pi.agent.core.AgentState
import pi.agent.core.PendingInputs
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
import pi.ai.isContextOverflow
import pi.ai.isRecoverableLength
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
    overflowRecovery: Boolean,
    maxOutputTokens: Int?,
    private val clock: () -> Long,
) {
    private var usageAfter = initial.position
    private var position: SessionPosition = initial.position
    private var intentId: String? = null
    private val writeFailure = MutableStateFlow<SessionLogException?>(null)
    private val admission = Mutex()
    private val compacting = MutableStateFlow(false)
    private val changingSession = MutableStateFlow(false)
    private val configuration = MutableStateFlow(
        ModelConfiguration(provider, model, automaticCompactionBudget, overflowRecovery, maxOutputTokens),
    )
    @Volatile
    private var activeSessionRun: ActiveSessionRun? = null
    @Volatile
    private var lastSettled: RunResult? = null
    private var currentRunId = 0L
    private var runStartId: String? = null
    private var lastAssistantEntryId: String? = null

    private val journal = object : AgentRunJournal {
        override suspend fun started(runId: Long) {
            lastAssistantEntryId = null
            if (activeSessionRun?.inRetryAttempt != true) {
                currentRunId = runId
                runStartId = null
            }
        }

        override suspend fun append(message: Message) = this@AgentSession.append(message)

        override suspend fun finished(result: RunResult) {
            checkWritable()
            val sessionRun = activeSessionRun
            if (sessionRun != null && !sessionRun.inRetryAttempt &&
                sessionRun.shouldDeferRunEnd(result, lastAssistantEntryId)
            ) {
                sessionRun.failedAssistantEntryId = lastAssistantEntryId
                return
            }
            val combinedTurns = (sessionRun?.takeIf { it.inRetryAttempt }?.attempt1Turns ?: 0) + result.turns
            val metadata = buildRunEndMetadata(result.copy(turns = combinedTurns))
            try {
                position = log.appendRunEnd(position, Uuid.random().toString(), clock(), metadata)
                sessionRun?.runEndCommitted = true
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

    /** Whether host-enabled single-attempt overflow recovery is active for the current model. */
    val overflowRecoveryEnabled: Boolean get() = configuration.value.overflowRecovery

    /** Whether explicit, pre-prompt, or post-overflow compaction is currently in progress. */
    val isCompacting: Boolean get() = compacting.value

    /**
     * Persists an explicit selection while idle, then publishes its host-owned provider and budget together.
     * Supply the new model's budget and overflow recovery flag explicitly; omitting them disables automatic compaction.
     */
    suspend fun setModel(
        model: ModelId,
        provider: ModelProvider,
        automaticCompactionBudget: ContextBudget? = null,
        overflowRecovery: Boolean = false,
        maxOutputTokens: Int? = automaticCompactionBudget?.reservedOutputTokens?.takeIf { it > 0 },
    ): SessionPosition {
        validateModel(model)
        validateCompactionPolicy(automaticCompactionBudget, overflowRecovery, maxOutputTokens)
        admission.withLock {
            check(!changingSession.value && !compacting.value) { "A session operation is in progress." }
            val activeRunId = runner.activeRunId()
            checkWritable()
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            check(activeSessionRun == null && activeRunId == null) { "The model can only be changed between runs." }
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
                configuration.value = ModelConfiguration(
                    provider, model, automaticCompactionBudget, overflowRecovery, maxOutputTokens,
                )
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
            check(activeSessionRun == null && activeRunId == null) { "The branch can only be changed between runs." }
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

    suspend fun prompt(message: Message.User): PromptResult =
        startPrompt(message, pendingEventLimit = null, enableOverflowRecovery = false).result

    suspend fun promptWithOrderedEvents(message: Message.User, pendingEventLimit: Int = 64): PromptResult =
        startPrompt(message, pendingEventLimit, enableOverflowRecovery = false).result

    /** Starts a prompt whose stream ends at the session's settlement boundary, including any overflow retry. */
    suspend fun promptWithSessionEvents(
        message: Message.User,
        pendingEventLimit: Int? = null,
    ): SessionPromptResult {
        val admission = startPrompt(message, pendingEventLimit, enableOverflowRecovery = true)
        return when (val prompt = admission.result) {
            is PromptResult.Accepted -> SessionPromptResult.Accepted(
                admission.sessionRun ?: SessionRun(prompt.run, admission.compaction),
            )
            is PromptResult.Busy -> SessionPromptResult.Busy(prompt.runId)
            PromptResult.ScopeClosed -> SessionPromptResult.ScopeClosed
        }
    }

    suspend fun steer(runId: Long, message: Message.User): Boolean =
        enqueueInput(runId, message, isSteering = true)

    suspend fun followUp(runId: Long, message: Message.User): Boolean =
        enqueueInput(runId, message, isSteering = false)

    private suspend fun enqueueInput(runId: Long, message: Message.User, isSteering: Boolean): Boolean {
        val sessionRun = activeSessionRun
        if (sessionRun != null) {
            return sessionRun.enqueue(runId, message, isSteering)
        }
        return if (isSteering) runner.steer(runId, message) else runner.followUp(runId, message)
    }

    suspend fun abortAndJoin(runId: Long): RunResult? {
        activeSessionRun?.takeIf { it.id == runId }?.let { return it.abortAndJoin() }
        lastSettled?.takeIf { it.runId == runId }?.let { return it }
        return runner.abortAndJoin(runId)
    }

    suspend fun agentState(): AgentState {
        val state = runner.snapshot()
        val sessionRun = activeSessionRun
        val active = if (sessionRun != null && sessionRun.id != 0L) {
            state.activeRun?.let { activeRun ->
                val priorTurns = if (activeRun.runId != sessionRun.id) sessionRun.attempt1Turns else 0
                activeRun.copy(runId = sessionRun.id, turn = activeRun.turn + priorTurns)
            }
        } else {
            state.activeRun
        }
        return state.copy(activeRun = active, lastRun = lastSettled ?: state.lastRun)
    }

    /** Counts pending steering and follow-up inputs across active runs and recovery compaction. */
    suspend fun pendingInputCount(): Int {
        activeSessionRun?.bufferedPendingCount()?.let { return it }
        return runner.snapshot().activeRun?.pendingInputs?.let { it.steering.size + it.followUp.size } ?: 0
    }

    suspend fun snapshot(): SessionSnapshot = log.snapshot()

    suspend fun project(): SessionProjection = log.project()

    /** Estimates the next request; rejects planning while a model or branch change is being committed. */
    suspend fun planContext(budget: ContextBudget): ContextPlan = planContext(budget, requireOverLimit = true)

    private suspend fun planContext(budget: ContextBudget, requireOverLimit: Boolean): ContextPlan = admission.withLock {
        check(!changingSession.value) { "A session change is in progress." }
        log.planContext(budget, tools.definitions, usageAfter = usageAfter, requireOverLimit = requireOverLimit)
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
            if (changingSession.value || compacting.value || activeSessionRun != null || activeRunId != null) {
                return CompactionResult.Busy
            }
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

    private suspend fun startPrompt(
        message: Message.User,
        pendingEventLimit: Int?,
        enableOverflowRecovery: Boolean,
    ): PromptAdmission {
        require(pendingEventLimit == null || pendingEventLimit > 0) { "pendingEventLimit must be positive" }
        val budget = admission.withLock {
            check(!changingSession.value) { "A session change is in progress." }
            val currentSessionRun = activeSessionRun
            if (currentSessionRun != null) {
                checkWritable()
                currentCoroutineContext().ensureActive()
                return PromptAdmission(PromptResult.Busy(currentSessionRun.id))
            }
            check(!compacting.value) { "Session compaction is in progress." }
            // An idle runner has finished publishing any journal failure for its last run.
            val activeRunId = runner.activeRunId()
            checkWritable()
            currentCoroutineContext().ensureActive()
            if (activeRunId != null) return PromptAdmission(PromptResult.Busy(activeRunId))
            val budget = automaticCompactionBudget ?: run {
                lastSettled = null
                return PromptAdmission(startRun(message, pendingEventLimit))
            }
            if (!scope.isActive) return PromptAdmission(PromptResult.ScopeClosed)
            compacting.value = true
            budget
        }
        var prePromptCompacting = true
        try {
            val selected = configuration.value
            val compaction = compactInSessionScope(budget, selected.provider, selected.model)
            return admission.withLock {
                currentCoroutineContext().ensureActive()
                if (!scope.isActive) return@withLock PromptAdmission(PromptResult.ScopeClosed)
                val current = configuration.value
                lastSettled = null
                if (!enableOverflowRecovery || !current.overflowRecovery) {
                    val result = startRun(message, pendingEventLimit)
                    compacting.value = false
                    prePromptCompacting = false
                    PromptAdmission(result, compaction)
                } else {
                    val runState = ActiveSessionRun(current, pendingEventLimit, compaction)
                    activeSessionRun = runState
                    val first = startRun(message, pendingEventLimit)
                    if (first !is PromptResult.Accepted) {
                        activeSessionRun = null
                        return@withLock PromptAdmission(first, compaction)
                    }
                    // Clear pre-prompt compacting before launching execute(), which can enter recovery compaction immediately.
                    compacting.value = false
                    prePromptCompacting = false
                    runState.launch(first.run)
                    PromptAdmission(first, compaction, runState.handle)
                }
            }
        } finally {
            if (prePromptCompacting) compacting.value = false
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
            val plan = planContext(budget, requireOverLimit = true)
            if (plan.position != position) {
                throw failedWrite(SessionLogException(SessionLogException.Code.CONFLICT, "The active session position changed."))
            }
            val cut = plan.cut ?: return@coroutineScope CompactionResult.Skipped(plan)
            summarizeAndCommit(plan, cut.messagesToSummarize, summaryProvider, summaryModel)
        } finally {
            withContext(NonCancellable) { owner.cancelAndJoin() }
        }
    }

    private suspend fun summarizeAndCommit(
        plan: ContextPlan,
        messagesToSummarize: List<Message>,
        summaryProvider: ModelProvider,
        summaryModel: ModelId,
        isAborted: () -> Boolean = { false },
        onCommitted: (CompactionResult.Applied) -> Unit = {},
    ): CompactionResult {
        val request = summaryRequest(summaryModel, messagesToSummarize)
        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        if (isAborted()) throw CancellationException("Compaction was cancelled.")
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
        if (isAborted()) throw CancellationException("Compaction was cancelled.")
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
        if (isAborted()) throw CancellationException("Compaction was cancelled.")
        return withContext(NonCancellable) {
            position = try {
                log.appendCompaction(plan, Uuid.random().toString(), clock(), summary, summaryModel)
            } catch (cause: Exception) {
                throw failedWrite(cause)
            }
            runner.replaceIdleMessages(log.project().messages)
            CompactionResult.Applied(position).also(onCommitted)
        }
    }

    private fun invalidSummary(message: String) = CompactionResult.Failed(ModelFailure.InvalidResponse(message))

    private fun checkWritable() {
        persistenceFailure?.let { throw it }
    }

    private fun buildRunEndMetadata(result: RunResult): RunEndMetadata {
        val outcome = when (result.reason) {
            RunStopReason.Completed -> RunOutcome.COMPLETED
            RunStopReason.Cancelled -> RunOutcome.CANCELLED
            RunStopReason.Length -> RunOutcome.LENGTH
            RunStopReason.TurnLimit -> RunOutcome.TURN_LIMIT
            is RunStopReason.ModelError -> RunOutcome.MODEL_ERROR
            is RunStopReason.InternalError -> RunOutcome.INTERNAL_ERROR
        }
        return RunEndMetadata(
            startEntryId = checkNotNull(runStartId),
            outcome = outcome,
            turns = result.turns,
            modelFailure = (result.reason as? RunStopReason.ModelError)?.failure,
            internalError = (result.reason as? RunStopReason.InternalError)?.message,
            pendingSteering = result.pendingInputs.steering,
            pendingFollowUp = result.pendingInputs.followUp,
        )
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
                    log.appendToolIntent(position, id, time, message).also {
                        intentId = id
                        lastAssistantEntryId = id
                    }
                }
                else -> log.append(position, id, time, message).also {
                    if (message !is Message.System) intentId = null
                    if (message is Message.Assistant) lastAssistantEntryId = id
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

    private inner class ActiveSessionRun(
        val configuration: ModelConfiguration,
        private val pendingEventLimit: Int?,
        private val prePromptCompaction: CompactionResult?,
    ) {
        var id: Long = 0L
            private set
        lateinit var attempt1: AgentRun
            private set
        var attempt2: AgentRun? = null
        var phase = RunPhase.ATTEMPT_1
        var inRetryAttempt = false
        var runEndCommitted = false
        var failedAssistantEntryId: String? = null
        @Volatile
        var attempt1Turns = 0
        var attempt1Messages: List<Message> = emptyList()
        var attempt1Pending = PendingInputs(emptyList(), emptyList())
        @Volatile
        var recoveryCompaction: CompactionResult? = null
        var compactionEventPublished = false
        val abortRequested = MutableStateFlow(false)
        private val queueMutex = Mutex()
        private val recoverySteering = ArrayDeque<Message.User>()
        private val recoveryFollowUp = ArrayDeque<Message.User>()
        private var recoveryJob: Job? = null
        private val settlement = CompletableDeferred<SessionSettled>()
        private val orderedEvents = pendingEventLimit?.let { OrderedSessionEvents(it, abortRequested) }
        private val replayEvents = if (orderedEvents == null) {
            MutableSharedFlow<SessionEvent>(replay = 256, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        } else {
            null
        }
        private val events: Flow<SessionEvent> = orderedEvents?.asFlow { requestAbortFromCollector() }
            ?: checkNotNull(replayEvents).transformWhile { event ->
                emit(event)
                event !is SessionSettled
            }

        lateinit var handle: SessionRun
            private set

        fun launch(first: AgentRun) {
            id = first.id
            attempt1 = first
            handle = SessionRun(id, prePromptCompaction, events, settlement::await) { recoveryCompaction }
            scope.launch(start = CoroutineStart.UNDISPATCHED) { execute() }
        }

        fun shouldDeferRunEnd(result: RunResult, assistantEntryId: String?): Boolean =
            !abortRequested.value && assistantEntryId != null && isOverflowEligible(result, configuration)

        suspend fun bufferedPendingCount(): Int? = queueMutex.withLock {
            when (phase) {
                RunPhase.RECOVERY_COMPACTION, RunPhase.FINISHING -> recoverySteering.size + recoveryFollowUp.size
                else -> null
            }
        }

        suspend fun enqueue(runId: Long, message: Message.User, isSteering: Boolean): Boolean {
            if (runId != id) return false
            val targetRunnerId = queueMutex.withLock {
                when (phase) {
                    RunPhase.ATTEMPT_1 -> attempt1.id
                    RunPhase.RECOVERY_COMPACTION -> {
                        if (abortRequested.value) return false
                        if (isSteering) recoverySteering.add(message) else recoveryFollowUp.add(message)
                        return true
                    }
                    RunPhase.ATTEMPT_2 -> checkNotNull(attempt2).id
                    RunPhase.FINISHING, RunPhase.SETTLED -> return false
                }
            }
            return if (isSteering) runner.steer(targetRunnerId, message) else runner.followUp(targetRunnerId, message)
        }

        suspend fun abortAndJoin(): RunResult {
            val (currentPhase, runnerId, jobToCancel) = queueMutex.withLock {
                abortRequested.value = true
                val targetId = when (phase) {
                    RunPhase.ATTEMPT_1 -> attempt1.id
                    RunPhase.ATTEMPT_2 -> attempt2?.id
                    else -> null
                }
                Triple(phase, targetId, recoveryJob)
            }
            jobToCancel?.cancel()
            if (currentPhase == RunPhase.ATTEMPT_1 || currentPhase == RunPhase.ATTEMPT_2) {
                runnerId?.let { runner.abortAndJoin(it) }
            }
            return settlement.await().result
        }

        private fun requestAbortFromCollector() {
            abortRequested.value = true
            if (scope.isActive) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { abortAndJoin() }
            }
        }

        private suspend fun execute() {
            val scopeWatcher = scope.coroutineContext.job.invokeOnCompletion { abortRequested.value = true }
            var settled: SessionSettled? = null
            try {
                val firstResult = withContext(NonCancellable) { collectAttempt(attempt1) }
                attempt1Turns = firstResult.turns
                attempt1Messages = firstResult.messages
                attempt1Pending = firstResult.pendingInputs

                if (abortRequested.value || !scope.isActive || !shouldAttemptRecoveryAfter(firstResult)) {
                    withContext(NonCancellable) {
                        settled = if (!runEndCommitted && persistenceFailure == null) {
                            val reason = if (abortRequested.value || !scope.isActive) RunStopReason.Cancelled else firstResult.reason
                            SessionSettled(commitTerminalRunEnd(firstResult.copy(reason = reason)))
                        } else {
                            SessionSettled(firstResult.copy(reason = persistenceReasonOr(firstResult.reason)))
                        }
                    }
                    return
                }

                val enteredRecovery = withContext(NonCancellable) {
                    queueMutex.withLock {
                        if (abortRequested.value || !scope.isActive) {
                            phase = RunPhase.FINISHING
                            false
                        } else {
                            phase = RunPhase.RECOVERY_COMPACTION
                            recoverySteering.addAll(firstResult.pendingInputs.steering)
                            recoveryFollowUp.addAll(firstResult.pendingInputs.followUp)
                            compacting.value = true
                            true
                        }
                    }
                }
                if (!enteredRecovery) {
                    withContext(NonCancellable) {
                        settled = SessionSettled(commitTerminalRunEnd(firstResult.copy(reason = RunStopReason.Cancelled)))
                    }
                    return
                }

                val recovery = runRecovery()
                recoveryCompaction = recovery.compaction

                if (!recovery.shouldRetry) {
                    withContext(NonCancellable) {
                        val frozen = freezeRecoveryQueues()
                        compacting.value = false
                        publishCompaction(recovery.compaction, willRetry = false)
                        val reason = when {
                            persistenceFailure != null -> RunStopReason.InternalError("Reopen the session log after a failed write.")
                            recovery.aborted || abortRequested.value || !scope.isActive -> RunStopReason.Cancelled
                            else -> firstResult.reason
                        }
                        settled = SessionSettled(commitTerminalRunEnd(firstResult.copy(reason = reason, pendingInputs = frozen)))
                    }
                    return
                }

                val startResult = withContext(NonCancellable) { startAttempt2(recovery.compaction) }
                when (startResult) {
                    is Attempt2Start.Cancelled -> withContext(NonCancellable) {
                        publishCompaction(recovery.compaction, willRetry = false)
                        settled = SessionSettled(
                            commitTerminalRunEnd(firstResult.copy(reason = RunStopReason.Cancelled, pendingInputs = startResult.pending)),
                        )
                    }
                    is Attempt2Start.Started -> {
                        if (!abortRequested.value) orderedEvents?.awaitCapacity()
                        val secondResult = withContext(NonCancellable) { collectAttempt(startResult.run) }
                        val combined = secondResult.copy(
                            runId = id,
                            turns = attempt1Turns + secondResult.turns,
                            messages = attempt1Messages + secondResult.messages,
                            reason = persistenceReasonOr(secondResult.reason),
                        )
                        settled = SessionSettled(combined)
                    }
                }
            } catch (_: CancellationException) {
                settled = withContext(NonCancellable) { settleAfterScopeCancellation() }
            } finally {
                withContext(NonCancellable) {
                    scopeWatcher.dispose()
                    compacting.value = false
                    inRetryAttempt = false
                    val finalSettled = settled ?: SessionSettled(
                        RunResult(
                            id,
                            persistenceReasonOr(RunStopReason.InternalError("The session run could not complete.")),
                            maxOf(1, attempt1Turns),
                            attempt1Messages,
                            PendingInputs(emptyList(), emptyList()),
                        ),
                    )
                    lastSettled = finalSettled.result
                    queueMutex.withLock { phase = RunPhase.SETTLED }
                    admission.withLock {
                        if (activeSessionRun === this@ActiveSessionRun) activeSessionRun = null
                    }
                    publish(finalSettled)
                    settlement.complete(finalSettled)
                }
            }
        }

        private suspend fun collectAttempt(run: AgentRun): RunResult {
            try {
                run.events.collect { event ->
                    publish(SessionEvent.Agent(event))
                    if (event !is AgentEvent.RunEnded && !abortRequested.value) {
                        orderedEvents?.awaitCapacity()
                    }
                }
            } catch (_: CancellationException) {
                // Ordered collector closed early; awaitResult() completes once the runner finishes cleanup.
            }
            return run.awaitResult()
        }

        private fun shouldAttemptRecoveryAfter(firstResult: RunResult): Boolean =
            !runEndCommitted && persistenceFailure == null &&
                failedAssistantEntryId != null && isOverflowEligible(firstResult, configuration)

        private suspend fun runRecovery(): RecoveryOutcome {
            val budget = checkNotNull(configuration.automaticCompactionBudget)
            val initialPlan = try {
                log.planContext(budget, tools.definitions, usageAfter = usageAfter, requireOverLimit = false)
            } catch (cause: Exception) {
                if (cause is CancellationException) throw cause
                return RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream(cause.message ?: "Context planning failed.")),
                    shouldRetry = false,
                )
            }
            if (initialPlan.position != position) {
                failedWrite(SessionLogException(SessionLogException.Code.CONFLICT, "The active session position changed."))
                return RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream("The active session position changed.")),
                    shouldRetry = false,
                )
            }
            if (initialPlan.cut == null) {
                return RecoveryOutcome(CompactionResult.Skipped(initialPlan), shouldRetry = false)
            }
            if (abortRequested.value || !scope.isActive) {
                return RecoveryOutcome(CompactionResult.Aborted, shouldRetry = false, aborted = true)
            }

            val assistantId = checkNotNull(failedAssistantEntryId)
            try {
                withContext(NonCancellable) {
                    position = try {
                        log.appendContextEdit(position, Uuid.random().toString(), clock(), assistantId, replacement = null)
                    } catch (cause: Exception) {
                        throw failedWrite(cause)
                    }
                    runner.replaceIdleMessages(log.project().messages)
                }
            } catch (failure: SessionLogException) {
                return RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream(failure.message ?: "Could not omit the failed reply.")),
                    shouldRetry = false,
                )
            }

            val recoveryPlan = try {
                log.planContext(budget, tools.definitions, usageAfter = usageAfter, requireOverLimit = false)
            } catch (cause: Exception) {
                if (cause is CancellationException) throw cause
                return RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream(cause.message ?: "Context planning failed.")),
                    shouldRetry = false,
                )
            }
            if (recoveryPlan.position != position) {
                failedWrite(SessionLogException(SessionLogException.Code.CONFLICT, "The active session position changed."))
                return RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream("The active session position changed.")),
                    shouldRetry = false,
                )
            }
            val cut = recoveryPlan.cut ?: return RecoveryOutcome(CompactionResult.Skipped(recoveryPlan), shouldRetry = false)
            if (abortRequested.value || !scope.isActive) {
                return RecoveryOutcome(CompactionResult.Aborted, shouldRetry = false, aborted = true)
            }

            var committed: CompactionResult.Applied? = null
            return try {
                val result = coroutineScope {
                    val summaryJob = coroutineContext.job
                    queueMutex.withLock {
                        if (abortRequested.value || !scope.isActive) throw CancellationException("Compaction was cancelled.")
                        recoveryJob = summaryJob
                    }
                    try {
                        summarizeAndCommit(
                            recoveryPlan,
                            cut.messagesToSummarize,
                            configuration.provider,
                            configuration.model,
                            isAborted = { abortRequested.value },
                            onCommitted = { committed = it },
                        )
                    } finally {
                        withContext(NonCancellable) { queueMutex.withLock { recoveryJob = null } }
                    }
                }
                val retry = result is CompactionResult.Applied && !abortRequested.value && scope.isActive
                RecoveryOutcome(result, shouldRetry = retry, aborted = result == CompactionResult.Aborted || !retry && result is CompactionResult.Applied)
            } catch (_: CancellationException) {
                val applied = committed
                if (applied != null) {
                    RecoveryOutcome(applied, shouldRetry = false, aborted = true)
                } else {
                    RecoveryOutcome(CompactionResult.Aborted, shouldRetry = false, aborted = true)
                }
            } catch (failure: SessionLogException) {
                RecoveryOutcome(
                    CompactionResult.Failed(ModelFailure.Stream(failure.message ?: "Could not commit recovery compaction.")),
                    shouldRetry = false,
                )
            }
        }

        private suspend fun freezeRecoveryQueues(): PendingInputs = queueMutex.withLock {
            phase = RunPhase.FINISHING
            val frozen = PendingInputs(recoverySteering.toList(), recoveryFollowUp.toList())
            recoverySteering.clear()
            recoveryFollowUp.clear()
            frozen
        }

        private suspend fun startAttempt2(compaction: CompactionResult): Attempt2Start = queueMutex.withLock {
            val pending = PendingInputs(recoverySteering.toList(), recoveryFollowUp.toList())
            recoverySteering.clear()
            recoveryFollowUp.clear()
            if (abortRequested.value || !scope.isActive) {
                phase = RunPhase.FINISHING
                compacting.value = false
                return@withLock Attempt2Start.Cancelled(pending)
            }
            inRetryAttempt = true
            val next = if (pendingEventLimit == null) {
                runner.continueRun(journal, pending)
            } else {
                runner.continueRunWithOrderedEvents(journal, pendingEventLimit, pending)
            }
            when (next) {
                is PromptResult.Accepted -> {
                    attempt2 = next.run
                    phase = RunPhase.ATTEMPT_2
                    compacting.value = false
                    publishCompaction(compaction, willRetry = true)
                    Attempt2Start.Started(next.run)
                }
                PromptResult.ScopeClosed -> {
                    inRetryAttempt = false
                    phase = RunPhase.FINISHING
                    compacting.value = false
                    Attempt2Start.Cancelled(pending)
                }
                is PromptResult.Busy -> error("Unexpected busy runner during session overflow retry.")
            }
        }

        private suspend fun settleAfterScopeCancellation(): SessionSettled {
            abortRequested.value = true
            val (currentPhase, activeAttempt2, frozen) = queueMutex.withLock {
                val p = phase
                if (p == RunPhase.RECOVERY_COMPACTION) phase = RunPhase.FINISHING
                val queued = if (p == RunPhase.ATTEMPT_1) {
                    attempt1Pending
                } else {
                    PendingInputs(recoverySteering.toList(), recoveryFollowUp.toList()).also {
                        recoverySteering.clear()
                        recoveryFollowUp.clear()
                    }
                }
                Triple(p, attempt2, queued)
            }
            if (currentPhase == RunPhase.ATTEMPT_2 && activeAttempt2 != null) {
                val second = collectAttempt(activeAttempt2)
                val reason = persistenceReasonOr(second.reason)
                return SessionSettled(
                    second.copy(
                        runId = id,
                        turns = attempt1Turns + second.turns,
                        messages = attempt1Messages + second.messages,
                        reason = reason,
                    ),
                )
            }
            val compaction = recoveryCompaction ?: CompactionResult.Aborted.takeIf { currentPhase == RunPhase.RECOVERY_COMPACTION }
            if (compaction != null) {
                if (recoveryCompaction == null) recoveryCompaction = compaction
                publishCompaction(compaction, willRetry = false)
            }
            val base = RunResult(
                id,
                RunStopReason.Cancelled,
                maxOf(1, attempt1Turns),
                attempt1Messages,
                frozen,
            )
            return SessionSettled(commitTerminalRunEnd(base))
        }

        private fun publishCompaction(compaction: CompactionResult, willRetry: Boolean) {
            if (!compactionEventPublished) {
                compactionEventPublished = true
                publish(SessionEvent.Compaction(compaction, willRetry = willRetry))
            }
        }

        private suspend fun commitTerminalRunEnd(result: RunResult): RunResult {
            if (!runEndCommitted && persistenceFailure == null) {
                val metadata = buildRunEndMetadata(result)
                try {
                    position = log.appendRunEnd(position, Uuid.random().toString(), clock(), metadata)
                    runEndCommitted = true
                } catch (cause: Exception) {
                    failedWrite(cause)
                }
            }
            return result.copy(reason = persistenceReasonOr(result.reason))
        }

        private fun persistenceReasonOr(reason: RunStopReason): RunStopReason =
            if (persistenceFailure != null) RunStopReason.InternalError("Reopen the session log after a failed write.") else reason

        private fun publish(event: SessionEvent) {
            if (orderedEvents != null) orderedEvents.publish(event) else checkNotNull(replayEvents).tryEmit(event)
        }
    }

    private enum class RunPhase { ATTEMPT_1, RECOVERY_COMPACTION, ATTEMPT_2, FINISHING, SETTLED }

    private data class RecoveryOutcome(
        val compaction: CompactionResult,
        val shouldRetry: Boolean,
        val aborted: Boolean = false,
    )

    private sealed interface Attempt2Start {
        data class Started(val run: AgentRun) : Attempt2Start
        data class Cancelled(val pending: PendingInputs) : Attempt2Start
    }

    private data class PromptAdmission(
        val result: PromptResult,
        val compaction: CompactionResult? = null,
        val sessionRun: SessionRun? = null,
    )

    private class ModelConfiguration(
        val provider: ModelProvider,
        val model: ModelId,
        val automaticCompactionBudget: ContextBudget?,
        val overflowRecovery: Boolean,
        val maxOutputTokens: Int?,
    )

    companion object {
        /** Attaches to an open log. Use the returned session as this log handle's writer. */
        suspend fun attach(
            scope: CoroutineScope,
            log: SessionLog,
            provider: ModelProvider,
            model: ModelId,
            tools: ToolRegistry = ToolRegistry(),
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): AgentSession = attach(
            scope, log, provider, model, tools,
            automaticCompactionBudget = null, overflowRecovery = false, maxOutputTokens = null, clock = clock,
        )

        /** Enables one automatic compaction check per new prompt when a budget is supplied. */
        suspend fun attach(
            scope: CoroutineScope,
            log: SessionLog,
            provider: ModelProvider,
            model: ModelId,
            tools: ToolRegistry = ToolRegistry(),
            automaticCompactionBudget: ContextBudget?,
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): AgentSession = attach(
            scope, log, provider, model, tools,
            automaticCompactionBudget = automaticCompactionBudget,
            overflowRecovery = false,
            maxOutputTokens = automaticCompactionBudget?.reservedOutputTokens?.takeIf { it > 0 },
            clock = clock,
        )

        /** Enables automatic pre-prompt compaction and optional single-attempt context overflow recovery. */
        suspend fun attach(
            scope: CoroutineScope,
            log: SessionLog,
            provider: ModelProvider,
            model: ModelId,
            tools: ToolRegistry = ToolRegistry(),
            automaticCompactionBudget: ContextBudget?,
            overflowRecovery: Boolean,
            maxOutputTokens: Int? = automaticCompactionBudget?.reservedOutputTokens?.takeIf { it > 0 },
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): AgentSession {
            validateModel(model)
            validateCompactionPolicy(automaticCompactionBudget, overflowRecovery, maxOutputTokens)
            return AgentSession(
                scope, log, log.snapshot(), provider, model, tools,
                automaticCompactionBudget, overflowRecovery, maxOutputTokens, clock,
            )
        }

        private fun isOverflowEligible(result: RunResult, selected: ModelConfiguration): Boolean {
            if (!selected.overflowRecovery) return false
            val budget = selected.automaticCompactionBudget ?: return false
            val assistant = result.messages.lastOrNull { it is Message.Assistant } as? Message.Assistant ?: return false
            return when (val reason = result.reason) {
                is RunStopReason.ModelError -> reason.failure.isContextOverflow()
                RunStopReason.Length -> assistant.isRecoverableLength(budget.contextWindow, selected.maxOutputTokens)
                else -> false
            }
        }

        private fun validateCompactionPolicy(
            budget: ContextBudget?,
            overflowRecovery: Boolean,
            maxOutputTokens: Int?,
        ) {
            require(!overflowRecovery || budget != null) {
                "Overflow recovery requires an automatic compaction budget."
            }
            require(maxOutputTokens == null || (budget != null && maxOutputTokens in 1..budget.contextWindow)) {
                "maxOutputTokens must fit within the automatic compaction budget's context window."
            }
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
