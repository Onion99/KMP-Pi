package pi.agent.core

import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure

class AgentRunner(
    private val scope: CoroutineScope,
    private val provider: ModelProvider,
    private val model: ModelId,
    private val tools: ToolRegistry = ToolRegistry(),
    initialMessages: List<Message> = emptyList(),
    private val maxTurns: Int = 32,
    private val steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    private val followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    private val eventReplay: Int = 128,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    init {
        require(maxTurns > 0) { "maxTurns must be positive" }
        require(eventReplay > 0) { "eventReplay must be positive" }
    }

    private val mutex = Mutex()
    private val transcript = initialMessages.toMutableList()
    private var nextRunId = 1L
    private var activeRun: ActiveRun? = null
    private var lastRun: RunResult? = null

    suspend fun prompt(text: String): PromptResult = prompt(Message.User(text))

    suspend fun prompt(message: Message.User): PromptResult = startPrompt(message, orderedEvents = null, journal = null)

    suspend fun prompt(message: Message.User, journal: AgentRunJournal): PromptResult =
        startPrompt(message, orderedEvents = null, journal = journal)

    /**
     * Starts a run whose event flow delivers every event in order to one collector.
     * Start collecting promptly. Slow collection pauses production, and leaving the flow early cancels the run.
     */
    suspend fun promptWithOrderedEvents(message: Message.User, pendingEventLimit: Int = 64): PromptResult =
        startPrompt(message, OrderedRunEvents(pendingEventLimit), journal = null)

    suspend fun promptWithOrderedEvents(
        message: Message.User,
        journal: AgentRunJournal,
        pendingEventLimit: Int = 64,
    ): PromptResult = startPrompt(message, OrderedRunEvents(pendingEventLimit), journal)

    /** Continues a new run from the current idle transcript without duplicating the prompt message. */
    suspend fun continueRun(
        pendingInputs: PendingInputs = PendingInputs(emptyList(), emptyList()),
    ): PromptResult = startContinuation(orderedEvents = null, journal = null, pendingInputs = pendingInputs)

    suspend fun continueRun(
        journal: AgentRunJournal,
        pendingInputs: PendingInputs = PendingInputs(emptyList(), emptyList()),
    ): PromptResult = startContinuation(orderedEvents = null, journal = journal, pendingInputs = pendingInputs)

    suspend fun continueRunWithOrderedEvents(
        pendingEventLimit: Int = 64,
        pendingInputs: PendingInputs = PendingInputs(emptyList(), emptyList()),
    ): PromptResult = startContinuation(OrderedRunEvents(pendingEventLimit), journal = null, pendingInputs = pendingInputs)

    suspend fun continueRunWithOrderedEvents(
        journal: AgentRunJournal,
        pendingEventLimit: Int = 64,
        pendingInputs: PendingInputs = PendingInputs(emptyList(), emptyList()),
    ): PromptResult = startContinuation(OrderedRunEvents(pendingEventLimit), journal = journal, pendingInputs = pendingInputs)

    private suspend fun startPrompt(
        message: Message.User,
        orderedEvents: OrderedRunEvents?,
        journal: AgentRunJournal?,
    ): PromptResult = launchRun(orderedEvents, journal) { listOf(message) to null }

    private suspend fun startContinuation(
        orderedEvents: OrderedRunEvents?,
        journal: AgentRunJournal?,
        pendingInputs: PendingInputs,
    ): PromptResult = launchRun(orderedEvents, journal) {
        val last = transcript.lastOrNull()
        check(last != null && transcript.any { it !is Message.System }) { "No messages to continue from." }
        val remainingSteering = ArrayDeque(pendingInputs.steering)
        val remainingFollowUp = ArrayDeque(pendingInputs.followUp)
        val initialInputs = when {
            remainingSteering.isNotEmpty() -> remainingSteering.takeBatch(steeringMode)
            last is Message.Assistant -> {
                check(remainingFollowUp.isNotEmpty()) { "Cannot continue from an assistant message without queued input." }
                remainingFollowUp.takeBatch(followUpMode)
            }
            else -> emptyList()
        }
        initialInputs to PendingInputs(remainingSteering.toList(), remainingFollowUp.toList())
    }

    private suspend fun launchRun(
        orderedEvents: OrderedRunEvents?,
        journal: AgentRunJournal?,
        prepareTurn: () -> Pair<List<Message.User>, PendingInputs?>,
    ): PromptResult = mutex.withLock {
        activeRun?.let { return@withLock PromptResult.Busy(it.id) }
        if (!scope.isActive) return@withLock PromptResult.ScopeClosed

        val (initialInputs, carriedInputs) = prepareTurn()
        val run = ActiveRun(nextRunId++, transcript.size, eventReplay, orderedEvents, journal)
        carriedInputs?.let {
            run.steering.addAll(it.steering)
            run.followUp.addAll(it.followUp)
        }
        activeRun = run
        run.publish { AgentEvent.RunStarted(it) }
        run.beginTurn(initialInputs)
        // Enter runLoop even if the parent is cancelled before the first dispatch.
        run.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { run.runLoop() }
        PromptResult.Accepted(run.handle)
    }

    suspend fun steer(runId: Long, message: Message.User): Boolean = mutex.withLock {
        queueTarget(runId)?.steering?.add(message) ?: false
    }

    suspend fun followUp(runId: Long, message: Message.User): Boolean = mutex.withLock {
        queueTarget(runId)?.followUp?.add(message) ?: false
    }

    /** Requests cancellation of this run and waits for its cleanup. */
    suspend fun abortAndJoin(runId: Long): RunResult? {
        val run = mutex.withLock {
            activeRun?.takeIf { it.id == runId }
                ?: return lastRun?.takeIf { it.runId == runId }
        }
        run.job.cancelAndJoin()
        return run.handle.awaitResult()
    }

    /** Reads the current run ID without copying the transcript or active progress. */
    suspend fun activeRunId(): Long? = mutex.withLock { activeRun?.id }

    suspend fun snapshot(): AgentState = mutex.withLock {
        AgentState(transcript.toList(), activeRun?.snapshot(), lastRun)
    }

    /** Replaces the transcript between runs, preserving the last result and run ID sequence. */
    suspend fun replaceIdleMessages(messages: List<Message>) {
        mutex.withLock {
            check(activeRun == null) { "The transcript can only be replaced between runs." }
            transcript.clear()
            transcript.addAll(messages)
        }
    }

    private fun queueTarget(runId: Long): ActiveRun? =
        activeRun?.takeIf { it.id == runId && !it.job.isCancelled && !it.finishing }

    private suspend fun ActiveRun.runLoop() {
        var interrupted: RunStopReason = RunStopReason.Cancelled
        try {
            try {
                withContext(NonCancellable) { journal?.started(id) }
            } catch (failure: Exception) {
                journalFailed = true
                throw IllegalStateException("The agent run could not be started in the journal.", failure)
            }
            while (true) {
                journalNewMessages()
                val request = mutex.withLock {
                    job.ensureActive()
                    ModelRequest(model, transcript.toList(), tools.definitions)
                }
                val message = readAssistant(request)
                val calls = if (message.stopReason.isInterrupted) {
                    emptyList()
                } else {
                    message.content.filterIsInstance<ContentBlock.ToolCall>()
                }
                // Commit an already received reply even when events are backed up or cancellation has arrived.
                withContext(NonCancellable) {
                    mutex.withLock { endAssistant(message) }
                    journalNewMessages()
                    if (calls.isNotEmpty()) mutex.withLock { pendingCalls.addAll(calls) }
                }

                if (message.stopReason == StopReason.ToolUse || message.stopReason == StopReason.Stop) {
                    for (call in calls) executeTool(call)
                }

                val continued = withEventCapacity {
                    job.ensureActive()
                    advance(message.stopReason, calls.isNotEmpty())
                }
                if (!continued) return
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            interrupted = failure.runError()
        } finally {
            finishInterrupted(terminalReason ?: interrupted)
        }
    }

    private suspend fun ActiveRun.journalNewMessages() {
        val writer = journal ?: return
        try {
            withContext(NonCancellable) {
                val messages = mutex.withLock { transcript.subList(nextJournalIndex, transcript.size).toList() }
                for (message in messages) writer.append(message)
                nextJournalIndex += messages.size
            }
        } catch (failure: Exception) {
            journalFailed = true
            throw IllegalStateException("The agent transcript could not be persisted.", failure)
        }
    }

    private suspend fun ActiveRun.finishInterrupted(reason: RunStopReason) = withContext(NonCancellable) {
        mutex.withLock {
            if (activeRun !== this@finishInterrupted) return@withContext
            finishing = true
            closeAssistantDraft()
        }

        val finalReason = if (journalFailed) reason else try {
            journalNewMessages()
            reason
        } catch (failure: Exception) {
            failure.runError()
        }
        val result = mutex.withLock { prepareResult(finalReason) }
        val persisted = if (journalFailed) result else try {
            journal?.finished(result)
            result
        } catch (failure: Exception) {
            result.copy(reason = failure.runError())
        }
        mutex.withLock {
            lastRun = persisted
            activeRun = null
            publish { AgentEvent.RunEnded(it, persisted) }
            completion.complete(persisted)
        }
    }

    private suspend fun ActiveRun.readAssistant(request: ModelRequest): Message.Assistant {
        var received: Message.Assistant? = null
        try {
            flow { coroutineScope { emitAll(provider.stream(request)) } }
                .onEach { event ->
                    when (event) {
                        is ModelEvent.Finished -> received = event.message
                        is ModelEvent.Delta -> withEventCapacity {
                            val draft = assistantDeltas
                            if (activeRun === this@readAssistant && !job.isCancelled && draft != null) {
                                draft.add(event)
                                publish { AgentEvent.MessageUpdated(it, event) }
                            }
                        }
                    }
                }
                .filterIsInstance<ModelEvent.Finished>()
                .firstOrNull()
        } catch (failure: Exception) {
            // A terminal reply is authoritative before stream cleanup and child joins finish.
            // Still wait for that cleanup, then retain the reply if cancellation wins delivery.
            if (received == null) {
                if (failure is CancellationException) throw failure
                return modelError(ModelFailure.Stream(failure.message ?: "The model stream failed"))
            }
        }
        val terminal = received ?: return modelError(ModelFailure.MissingTerminal)

        if (terminal.stopReason.isInterrupted) return terminal
        val calls = terminal.content.filterIsInstance<ContentBlock.ToolCall>()
        val seenIds = mutableSetOf<String>()
        if (calls.any { it.id.isBlank() || it.name.isBlank() || !seenIds.add(it.id) }) {
            return modelError(ModelFailure.InvalidResponse("Tool calls require names and unique, non-blank IDs"))
        }
        if (terminal.stopReason == StopReason.ToolUse && calls.isEmpty()) {
            return modelError(ModelFailure.InvalidResponse("Tool use stopped without any tool calls"))
        }
        return terminal
    }

    private suspend fun ActiveRun.executeTool(call: ContentBlock.ToolCall) {
        val execution = withEventCapacity {
            job.ensureActive()
            startTool(call)
        }
        val context = ToolContext(id, call.id) { progress ->
            val isCurrentTool = { activeTool === execution && !job.isCancelled }
            withEventCapacity(skipWait = { !isCurrentTool() }) {
                if (activeRun === this@executeTool && isCurrentTool()) {
                    execution.progress = progress
                    publish { AgentEvent.ToolUpdated(it, call.id, progress) }
                }
            }
        }
        val result = invokeTool(execution, context)
        // Keep a completed result even when cancellation arrives as the tool returns.
        withContext(NonCancellable) {
            mutex.withLock { endTool(result) }
            journalNewMessages()
        }
    }

    private suspend fun invokeTool(execution: ToolExecution, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        val call = execution.call
        call.argumentsError?.let { return toolError(ToolFailure.Kind.INVALID_ARGUMENTS, it) }
        val tool = tools[call.name]
            ?: return toolError(ToolFailure.Kind.UNKNOWN_TOOL, "Unknown tool '${call.name}'")
        return try {
            val error = tool.validate(call.arguments)
            if (error != null) return toolError(ToolFailure.Kind.INVALID_ARGUMENTS, error)
            coroutineScope {
                ensureActive()
                val started = TimeSource.Monotonic.markNow()
                try {
                    tool.execute(call.arguments, context)
                } finally {
                    execution.durationMs = started.elapsedNow().inWholeMilliseconds
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            toolError(ToolFailure.Kind.EXECUTION, "Tool '${call.name}' timed out")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            toolError(ToolFailure.Kind.EXECUTION, failure.message ?: "Tool '${call.name}' failed")
        }
    }

    // Conversation state, queue selection and event publication use the same mutex.
    private fun ActiveRun.beginTurn(inputs: List<Message.User>) {
        turn++
        publish { AgentEvent.TurnStarted(it, turn) }
        inputs.forEach { appendMessage(it) }
        assistantDeltas = mutableListOf()
        publish { AgentEvent.MessageStarted(it, Message.Role.ASSISTANT) }
    }

    private fun ActiveRun.endAssistant(message: Message.Assistant) {
        val committed = if (message.stopReason.isInterrupted && message.content.isEmpty()) {
            message.copy(content = assistantDeltas.orEmpty().toPartialContent())
        } else {
            message
        }
        assistantDeltas = null
        transcript.add(committed)
        publish { AgentEvent.MessageEnded(it, committed) }
    }

    private fun ActiveRun.startTool(call: ContentBlock.ToolCall): ToolExecution {
        val execution = ToolExecution(call)
        activeTool = execution
        publish { AgentEvent.ToolStarted(it, call) }
        return execution
    }

    private fun ActiveRun.endTool(result: ToolResult) {
        val call = pendingCalls.removeFirst()
        val message = Message.ToolResult(
            toolCallId = call.id,
            toolName = call.name,
            content = result.content,
            details = result.details,
            failure = result.failure,
            durationMs = activeTool?.durationMs,
        )
        activeTool = null
        publish { AgentEvent.ToolEnded(it, message) }
        appendMessage(message)
    }

    private fun ActiveRun.appendMessage(message: Message) {
        transcript.add(message)
        publish { AgentEvent.MessageStarted(it, message.role, message) }
        publish { AgentEvent.MessageEnded(it, message) }
    }

    private fun ActiveRun.advance(stop: StopReason, hadToolCalls: Boolean): Boolean {
        val reason = when (stop) {
            StopReason.Aborted -> RunStopReason.Cancelled
            StopReason.Length -> RunStopReason.Length
            is StopReason.Error -> RunStopReason.ModelError(stop.failure)
            StopReason.Stop, StopReason.ToolUse -> when {
                !hadToolCalls && steering.isEmpty() && followUp.isEmpty() -> RunStopReason.Completed
                turn >= maxTurns -> RunStopReason.TurnLimit
                else -> null
            }
        }
        if (reason != null) {
            finishing = true
            terminalReason = reason
            return false
        }

        val inputs = when {
            steering.isNotEmpty() -> steering.takeBatch(steeringMode)
            hadToolCalls -> emptyList()
            else -> followUp.takeBatch(followUpMode)
        }
        publish { AgentEvent.TurnEnded(it, turn) }
        beginTurn(inputs)
        return true
    }

    private fun ActiveRun.closeAssistantDraft() {
        if (assistantDeltas != null) endAssistant(Message.Assistant(emptyList(), StopReason.Aborted))
    }

    private fun ActiveRun.prepareResult(reason: RunStopReason): RunResult {
        closeAssistantDraft()
        if (pendingCalls.isNotEmpty()) {
            val error = when (reason) {
                RunStopReason.Length -> toolError(
                    ToolFailure.Kind.TRUNCATED_ARGUMENTS,
                    "The response reached the output limit and tool arguments may be incomplete",
                )
                RunStopReason.Cancelled -> toolError(ToolFailure.Kind.CANCELLED, "The run was cancelled")
                else -> toolError(ToolFailure.Kind.SKIPPED, "The run stopped before the tool completed")
            }
            while (pendingCalls.isNotEmpty()) {
                if (activeTool == null) startTool(pendingCalls.first())
                endTool(error)
            }
        }
        publish { AgentEvent.TurnEnded(it, turn) }

        return RunResult(id, reason, turn, transcript.subList(startIndex, transcript.size).toList(), pendingInputs())
    }

    private fun ArrayDeque<Message.User>.takeBatch(mode: QueueMode): List<Message.User> = when (mode) {
        QueueMode.ONE_AT_A_TIME -> listOf(removeFirst())
        QueueMode.ALL -> toList().also { clear() }
    }

    private fun ActiveRun.publish(event: (AgentEvent.Metadata) -> AgentEvent) {
        val value = event(AgentEvent.Metadata(id, ++eventSequence, clock()))
        if (orderedEvents != null) orderedEvents.publish(value) else checkNotNull(replayEvents).tryEmit(value)
    }

    private suspend fun <T> ActiveRun.withEventCapacity(skipWait: () -> Boolean = { false }, action: () -> T): T {
        val ordered = orderedEvents ?: return mutex.withLock(action = action)
        while (true) {
            val sequence = mutex.withLock {
                if (activeRun !== this || skipWait() || ordered.hasCapacity(eventSequence)) return action()
                eventSequence
            }
            ordered.awaitCapacity(sequence)
        }
    }

    private class ActiveRun(
        val id: Long,
        val startIndex: Int,
        eventReplay: Int,
        val orderedEvents: OrderedRunEvents?,
        val journal: AgentRunJournal?,
    ) {
        val replayEvents = if (orderedEvents == null) {
            MutableSharedFlow<AgentEvent>(replay = eventReplay, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        } else {
            null
        }
        val completion = CompletableDeferred<RunResult>()
        val eventFlow = orderedEvents?.asFlow { job.cancel() } ?: checkNotNull(replayEvents).transformWhile { event ->
            emit(event)
            event !is AgentEvent.RunEnded
        }
        val handle = AgentRun(id, eventFlow, completion)

        lateinit var job: Job
        var nextJournalIndex = startIndex
        var journalFailed = false
        var finishing = false
        var terminalReason: RunStopReason? = null
        var turn = 0
        var eventSequence = 0L
        var assistantDeltas: MutableList<ModelEvent.Delta>? = null
        var activeTool: ToolExecution? = null
        val pendingCalls = ArrayDeque<ContentBlock.ToolCall>()
        val steering = ArrayDeque<Message.User>()
        val followUp = ArrayDeque<Message.User>()

        fun pendingInputs(): PendingInputs = PendingInputs(steering.toList(), followUp.toList())

        fun snapshot(): ActiveRunState = ActiveRunState(
            id,
            turn,
            eventSequence,
            pendingInputs(),
            assistantDeltas?.toList(),
            activeTool?.let { ActiveToolState(it.call, it.progress) },
        )
    }

    private class ToolExecution(val call: ContentBlock.ToolCall) {
        var progress: ToolResult? = null
        var durationMs: Long? = null
    }
}

private val StopReason.isInterrupted: Boolean get() = this == StopReason.Aborted || this is StopReason.Error

private fun Exception.runError() = RunStopReason.InternalError(message ?: "The agent run failed")

private fun List<ModelEvent.Delta>.toPartialContent(): List<ContentBlock> =
    groupBy { it.contentIndex }.entries.sortedBy { it.key }.map { (_, block) ->
        val text = block.joinToString(separator = "") { it.delta }
        when (block.first()) {
            is ModelEvent.TextDelta -> ContentBlock.Text(text)
            is ModelEvent.ThinkingDelta -> ContentBlock.Thinking(text)
        }
    }

private fun modelError(failure: ModelFailure): Message.Assistant =
    Message.Assistant(emptyList(), StopReason.Error(failure))

private fun toolError(kind: ToolFailure.Kind, message: String): ToolResult =
    ToolResult(listOf(ContentBlock.Text(message)), failure = ToolFailure(kind, message))
