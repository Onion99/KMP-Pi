package pi.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import pi.agent.core.AgentEvent
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.session.ContextBudget
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionRecord.Kind

class AgentSessionLifecycleTest {
    private val budget = ContextBudget(120, 20, 20)
    private val recent = Message.User("Most recent task")

    @Test
    fun commitsAutomaticCompactionBeforePromptAndSettlesAfterQueuedInputAndFinalWrite() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val summaryStarted = CompletableDeferred<Unit>()
        val releaseSummary = CompletableDeferred<Unit>()
        val regularStarted = CompletableDeferred<Unit>()
        val releaseAnswer = CompletableDeferred<Unit>()
        val finalWrite = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val requests = mutableListOf<ModelRequest>()
        val tool = recordTool { error("The model did not request a tool") }
        val provider = ModelProvider { request ->
            flow {
                requests.add(request)
                when (requests.size) {
                    1 -> {
                        summaryStarted.complete(Unit)
                        releaseSummary.await()
                        emit(answer("Earlier decisions"))
                    }
                    2 -> {
                        regularStarted.complete(Unit)
                        releaseAnswer.await()
                        emit(answer("First reply"))
                    }
                    3 -> {
                        storage.beforeAccess = {
                            finalWrite.complete(Unit)
                            releaseWrite.await()
                        }
                        emit(answer("Follow-up reply"))
                    }
                    else -> error("Unexpected request $request")
                }
            }
        }
        val session = AgentSession.attach(
            this, log, provider, fixtureModel, ToolRegistry(listOf(tool)), automaticCompactionBudget = budget,
        )
        val prompt = Message.User("New prompt")
        val followUp = Message.User("Follow up")
        val submitted = async { session.promptWithSessionEvents(prompt, pendingEventLimit = 1).accepted() }
        val events = mutableListOf<SessionEvent>()
        try {
            summaryStarted.await()
            assertTrue(requests.single().tools.isEmpty())
            assertEquals(fixtureModel, requests.single().model)
            val transcript = assertIs<Message.User>(requests.single().messages.last()).text
            assertTrue("Older history" in transcript)
            assertFalse(prompt.text in transcript)
            assertFalse(recent.text in transcript)
            assertEquals(before, session.snapshot())
            assertNull(session.agentState().activeRun)
            assertEquals(CompactionResult.Busy, session.compact(budget))
            assertFailsWith<IllegalStateException> { session.prompt("Another prompt") }

            releaseSummary.complete(Unit)
            val run = submitted.await()
            val collected = launch { run.events.toList(events) }
            regularStarted.await()
            val afterCompaction = session.snapshot().entries.drop(before.entries.size)
            val applied = assertIs<CompactionResult.Applied>(run.compaction)
            assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE), afterCompaction.map { it.kind })
            assertEquals(afterCompaction.first().id, applied.position.leafId)
            assertEquals(prompt, afterCompaction.last().payload)
            val context = listOf(Message.User("Summary of earlier conversation\n\nEarlier decisions"), recent)
            assertEquals(context + prompt, requests[1].messages)
            assertEquals(listOf(tool.definition), requests[1].tools)
            assertEquals(PromptResult.Busy(run.id), session.prompt("Busy"))
            assertEquals(SessionPromptResult.Busy(run.id), session.promptWithSessionEvents(Message.User("Also busy")))
            assertTrue(session.followUp(run.id, followUp))

            val settlement = async { run.awaitSettled() }
            releaseAnswer.complete(Unit)
            finalWrite.await()
            assertFalse(settlement.isCompleted)
            assertTrue(events.none { it is SessionSettled })
            assertTrue(events.filterIsInstance<SessionEvent.Agent>().none { it.event is AgentEvent.RunEnded })
            releaseWrite.complete(Unit)
            collected.join()
            val result = settlement.await()
            val coreEvents = events.filterIsInstance<SessionEvent.Agent>().map { it.event }
            assertEquals((1L..coreEvents.size.toLong()).toList(), coreEvents.map { it.metadata.sequence })
            assertIs<AgentEvent.RunStarted>(coreEvents.first())
            assertEquals(assertIs<AgentEvent.RunEnded>(coreEvents.last()).result, result.result)
            assertEquals(listOf(result), events.filterIsInstance<SessionSettled>())
            assertEquals(result, events.last())
            assertEquals(RunStopReason.Completed, result.result.reason)
            assertFalse(result.aborted)
            assertTrue(result.result.pendingInputs.followUp.isEmpty())
            assertEquals(context + listOf(prompt, answer("First reply").message, followUp), requests[2].messages)
            assertEquals(answer("Follow-up reply").message, session.snapshot().entries.dropLast(1).last().payload)
        } finally {
            releaseSummary.complete(Unit)
            releaseAnswer.complete(Unit)
            releaseWrite.complete(Unit)
        }
    }

    @Test
    fun continuesThePromptWithOriginalHistoryAfterAFailedOrProviderAbortedSummary() = runTest {
        val failure = ModelFailure.Provider("Summary unavailable", "unavailable")
        val outcomes = listOf(
            StopReason.Error(failure) to CompactionResult.Failed(failure),
            StopReason.Aborted to CompactionResult.Aborted,
        )
        for ((stop, expected) in outcomes) {
            val log = seed(MemoryStorage())
            val before = log.snapshot()
            val previous = log.project().messages
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                if (requests.size == 1) flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), stop)))
                else flowOf(answer("Continuing"))
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
            val prompt = Message.User("Continue with my prompt")
            val run = session.promptWithSessionEvents(prompt).accepted()
            assertEquals(expected, run.compaction)
            assertEquals(RunStopReason.Completed, run.awaitSettled().result.reason)
            assertEquals(2, requests.size)
            assertEquals(previous + prompt, requests.last().messages)
            val after = log.snapshot()
            assertEquals(before.entries, after.entries.dropLast(3))
            assertEquals(listOf(prompt, answer("Continuing").message), after.entries.dropLast(1).takeLast(2).map { it.payload })
            assertNull(session.persistenceFailure)
        }
    }

    @Test
    fun skipsAutomaticCompactionWithASingleTurnOrWithinTheInputLimit() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        log.append(log.snapshot().position, "only-turn", 2, Message.User("Older history ".repeat(100)))
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Reply"))
        }
        val small = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val first = small.promptWithSessionEvents(Message.User("Next turn")).accepted()
        assertTrue(assertIs<CompactionResult.Skipped>(first.compaction).plan.estimate.exceedsInputLimit)
        assertEquals(RunStopReason.Completed, first.awaitSettled().result.reason)

        val large = AgentSession.attach(
            this, log, provider, fixtureModel, automaticCompactionBudget = budget.copy(contextWindow = 10_000),
        )
        val second = large.promptWithSessionEvents(Message.User("Another turn")).accepted()
        assertFalse(assertIs<CompactionResult.Skipped>(second.compaction).plan.estimate.exceedsInputLimit)
        assertEquals(RunStopReason.Completed, second.awaitSettled().result.reason)
        assertTrue(log.snapshot().entries.none { it.kind == Kind.COMPACTION })
        assertEquals(2, requests.size)
    }

    @Test
    fun cancelsTheSubmittingCoroutineWithoutCommittingOrStartingItsPrompt() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val bytes = storage.bytes
        val summaryStarted = CompletableDeferred<Unit>()
        val summaryClosed = CompletableDeferred<Unit>()
        var requests = 0
        val provider = ModelProvider {
            when (++requests) {
                1 -> flow {
                    try {
                        summaryStarted.complete(Unit)
                        awaitCancellation()
                    } finally {
                        summaryClosed.complete(Unit)
                    }
                }
                2 -> flowOf(answer("Earlier decisions"))
                else -> flowOf(answer("Ready"))
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val cancelled = launch { session.prompt("Discard this prompt") }
        summaryStarted.await()
        cancelled.cancelAndJoin()
        assertTrue(summaryClosed.isCompleted)
        assertEquals(1, requests)
        assertEquals(before, session.snapshot())
        assertContentEquals(bytes, storage.bytes)

        val next = session.prompt("Try again").accepted()
        assertEquals(1L, next.id)
        assertEquals(RunStopReason.Completed, next.awaitResult().reason)
        assertEquals(3, requests)
        assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END), log.snapshot().entries.drop(2).map { it.kind })
    }

    @Test
    fun closesAnInFlightPrePromptSummaryWhenTheAttachmentCloses() = runTest {
        val log = seed(MemoryStorage())
        val before = log.snapshot()
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    closed.complete(Unit)
                }
            }
        }
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val session = AgentSession.attach(owner, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val submitting = launch { session.promptWithSessionEvents(Message.User("Scope is closing")) }
        try {
            started.await()
            owner.cancel()
            submitting.join()
            assertTrue(submitting.isCancelled)
            assertTrue(closed.isCompleted)
            assertEquals(before, log.snapshot())
            assertEquals(SessionPromptResult.ScopeClosed, session.promptWithSessionEvents(Message.User("Too late")))
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun keepsACommittedSummaryButDiscardsThePromptCancelledDuringTheWrite() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val writeStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        storage.beforeAccess = {
            writeStarted.complete(Unit)
            release.await()
        }
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer(if (requests.size == 1) "Earlier decisions" else "Ready"))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val submitting = launch { session.prompt("Discard during the write") }
        try {
            writeStarted.await()
            submitting.cancel()
            assertFalse(submitting.isCompleted)
            assertFailsWith<IllegalStateException> { session.prompt("Wait for the write") }
        } finally {
            release.complete(Unit)
        }
        submitting.join()
        assertTrue(submitting.isCancelled)
        val compacted = log.snapshot()
        assertEquals(before.entries, compacted.entries.dropLast(1))
        assertEquals(Kind.COMPACTION, compacted.entries.last().kind)
        val projection = session.project().messages
        assertEquals(projection, session.agentState().messages)
        assertEquals(1, requests.size)

        val prompt = Message.User("Send next")
        val run = session.promptWithOrderedEvents(prompt, pendingEventLimit = 1).accepted()
        val events = run.events.toList()
        assertEquals(1L, run.id)
        assertEquals(RunStopReason.Completed, assertIs<AgentEvent.RunEnded>(events.last()).result.reason)
        assertEquals(projection + prompt, requests[1].messages)
    }

    @Test
    fun rejectsThePromptAfterAnAutomaticSummaryCommitFails() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val original = storage.bytes
        var requests = 0
        val session = AgentSession.attach(this, log, ModelProvider {
            requests++
            flowOf(answer("Earlier decisions"))
        }, fixtureModel, automaticCompactionBudget = budget)
        storage.beforeAccess = { throw SessionLogException(SessionLogException.Code.IO, "fixture write failure") }
        val failure = assertFailsWith<SessionLogException> { session.promptWithSessionEvents(Message.User("Send")) }
        assertEquals(SessionLogException.Code.IO, failure.code)
        assertEquals(failure, session.persistenceFailure)
        assertEquals(failure, assertFailsWith<SessionLogException> { session.prompt("Reopen first") })
        assertEquals(1, requests)
        assertEquals(before, log.snapshot())
        assertContentEquals(original, storage.bytes)
        assertNull(session.agentState().lastRun)
    }

    @Test
    fun settlesAnAbortedRunAfterTheJournalAndReportsItsPendingInputs() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val streaming = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                emit(ModelEvent.TextDelta(0, "Partial"))
                streaming.complete(Unit)
                awaitCancellation()
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val run = session.promptWithSessionEvents(Message.User("Send")).accepted()
        streaming.await()
        val pending = Message.User("Queued")
        assertTrue(session.followUp(run.id, pending))
        val cancelled = session.abortAndJoin(run.id)
        val events = run.events.toList()
        val settlement = assertIs<SessionSettled>(events.last())
        val lastAgentEvent = assertIs<SessionEvent.Agent>(events[events.lastIndex - 1]).event
        assertEquals(assertIs<AgentEvent.RunEnded>(lastAgentEvent).result, settlement.result)
        assertEquals(cancelled, settlement.result)
        assertTrue(settlement.aborted)
        assertEquals(listOf(pending), settlement.result.pendingInputs.followUp)
        val saved = assertIs<Message.Assistant>(log.snapshot().entries.dropLast(1).last().payload)
        assertEquals(StopReason.Aborted, saved.stopReason)
        assertTrue(log.snapshot().entries.none { it.kind == Kind.COMPACTION })
    }

    private suspend fun seed(storage: MemoryStorage): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val older = log.append(log.snapshot().position, "earlier", 2, Message.User("Older history ".repeat(100)))
        log.append(older, "recent", 3, recent)
        return log
    }

    private fun SessionPromptResult.accepted(): SessionRun = assertIs<SessionPromptResult.Accepted>(this).run
}
