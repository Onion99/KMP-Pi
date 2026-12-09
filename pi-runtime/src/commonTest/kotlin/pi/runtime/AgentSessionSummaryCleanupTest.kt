package pi.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import pi.agent.core.AgentEvent
import pi.agent.core.RunStopReason
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.session.ContextBudget
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind

class AgentSessionSummaryCleanupTest {
    private val budget = ContextBudget(80, 8, 0)

    @Test
    fun retainsTheFirstSummaryWhenStreamCleanupFails() = runTest {
        val log = seed()
        val session = AgentSession.attach(this, log, ModelProvider { flowOf(answer("Ready")) }, fixtureModel)
        val provider = ModelProvider {
            flow {
                try {
                    emit(ModelEvent.TextDelta(0, "Draft"))
                    emit(answer(" Complete summary "))
                    emit(answer("Must not replace the first reply"))
                } finally {
                    error("Sensitive cleanup failure")
                }
            }
        }
        assertIs<CompactionResult.Applied>(session.compact(budget, provider))
        assertEquals(Message.User("Complete summary"), log.snapshot().entries.last().payload)
        assertEquals(log.project().messages, session.agentState().messages)
        assertNull(session.persistenceFailure)
    }

    @Test
    fun validatesTheReceivedSummaryInsteadOfReplacingItWithACleanupError() = runTest {
        val failure = ModelFailure.Provider("Summary unavailable", "unavailable")
        for ((reply, expected) in listOf(
            Message.Assistant(emptyList(), StopReason.Error(failure)) to CompactionResult.Failed(failure),
            Message.Assistant(emptyList(), StopReason.Aborted) to CompactionResult.Aborted,
            Message.Assistant(listOf(ContentBlock.Text("Partial")), StopReason.Length) to
                CompactionResult.Failed(ModelFailure.InvalidResponse("The summary reached the model's output limit.")),
            Message.Assistant(listOf(call("unexpected")), StopReason.Stop) to
                CompactionResult.Failed(ModelFailure.InvalidResponse("The summary response requested tools.")),
            answer("  ").message to CompactionResult.Failed(ModelFailure.InvalidResponse("The model returned a blank summary.")),
        )) {
            val log = seed()
            val before = log.snapshot()
            val provider = ModelProvider {
                flow {
                    try {
                        emit(ModelEvent.Finished(reply))
                    } finally {
                        error("Sensitive cleanup failure")
                    }
                }
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            assertEquals(expected, session.compact(budget))
            assertEquals(before, session.snapshot())
            assertNull(session.persistenceFailure)
        }
    }

    @Test
    fun distinguishesProviderCleanupCancellationFromCancellationBeforeAReply() = runTest {
        for (terminalReceived in listOf(true, false)) {
            val log = seed()
            val before = log.snapshot()
            val provider = ModelProvider {
                flow {
                    try {
                        if (terminalReceived) emit(answer("Complete summary"))
                    } finally {
                        throw CancellationException("Provider cleanup cancelled locally")
                    }
                }
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            if (terminalReceived) {
                assertIs<CompactionResult.Applied>(session.compact(budget))
            } else {
                assertFailsWith<CancellationException> { session.compact(budget) }
                assertEquals(before, session.snapshot())
            }
            assertNull(session.persistenceFailure)
        }
    }

    @Test
    fun waitsForProviderChildrenBeforeCommittingAndAcceptingNewWork() = runTest {
        val log = seed()
        val before = log.snapshot()
        val cleanupStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cleanedUp = false
        val provider = ModelProvider {
            flow {
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleanupStarted.complete(Unit)
                            release.await()
                            cleanedUp = true
                        }
                    }
                }
                emit(answer("Summary"))
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val compact = async { session.compact(budget) }
        try {
            cleanupStarted.await()
            assertFalse(compact.isCompleted)
            assertFalse(cleanedUp)
            assertEquals(before, session.snapshot())
            assertEquals(CompactionResult.Busy, session.compact(budget))
            assertFailsWith<IllegalStateException> { session.prompt("Wait") }
            assertFailsWith<IllegalStateException> { session.setModel(fixtureModel, provider) }
            assertFailsWith<IllegalStateException> { session.setLeaf(null) }
        } finally {
            release.complete(Unit)
        }
        assertIs<CompactionResult.Applied>(compact.await())
        assertTrue(cleanedUp)
        assertEquals(Kind.COMPACTION, session.snapshot().entries.last().kind)
    }

    @Test
    fun isolatesChildCleanupFailuresAndKeepsTheReceivedReply() = runTest {
        for (terminalReceived in listOf(true, false)) {
            val log = seed()
            val before = log.snapshot()
            val provider = ModelProvider {
                flow {
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            error("Sensitive child cleanup failure")
                        }
                    }
                    if (terminalReceived) emit(answer("Complete summary")) else error("Stream failed before its reply")
                }
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            val result = session.compact(budget)
            if (terminalReceived) {
                assertIs<CompactionResult.Applied>(result)
            } else {
                assertEquals(CompactionResult.Failed(ModelFailure.Stream("The summary model stream failed.")), result)
                assertEquals(before, session.snapshot())
            }
            assertNull(session.persistenceFailure)
        }
    }

    @Test
    fun cancellationDuringCleanupDiscardsTheSummaryAndWaitsForChildren() = runTest {
        for (closeOwner in listOf(false, true)) {
            val log = seed()
            val before = log.snapshot()
            val cleanupStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var cleanedUp = false
            val provider = ModelProvider {
                flow {
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleanupStarted.complete(Unit)
                                release.await()
                                cleanedUp = true
                            }
                        }
                    }
                    emit(answer("Do not commit after cancellation"))
                }
            }
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            val session = AgentSession.attach(owner, log, provider, fixtureModel)
            val compact = async { session.compact(budget) }
            try {
                cleanupStarted.await()
                if (closeOwner) owner.cancel() else compact.cancel()
                assertFalse(compact.isCompleted)
                if (!closeOwner) assertEquals(CompactionResult.Busy, session.compact(budget))
            } finally {
                release.complete(Unit)
                compact.join()
                owner.cancel()
            }
            assertTrue(compact.isCancelled)
            assertTrue(cleanedUp)
            assertEquals(before, session.snapshot())
            assertNull(session.persistenceFailure)
        }
    }

    @Test
    fun automaticCompactionWaitsForCleanupThenSettlesThePersistedRun() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val cleanupStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val provider = ModelProvider { request ->
            if (++requests == 1) flow {
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleanupStarted.complete(Unit)
                            release.await()
                        }
                        error("Sensitive cleanup failure after the summary")
                    }
                }
                emit(answer("Complete summary"))
            } else {
                assertEquals(listOf(Message.User("Summary of earlier conversation\n\nComplete summary"),
                    Message.User("Current task"), Message.User("Continue")), request.messages)
                flowOf(answer("Ready"))
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val submission = async { session.promptWithSessionEvents(Message.User("Continue"), 1) }
        try {
            cleanupStarted.await()
            assertFalse(submission.isCompleted)
            assertEquals(before, log.snapshot())
            assertNull(session.agentState().activeRun)
            assertEquals(1, requests)
        } finally {
            release.complete(Unit)
        }
        val run = assertIs<SessionPromptResult.Accepted>(submission.await()).run
        assertIs<CompactionResult.Applied>(run.compaction)
        val events = run.events.toList()
        val settled = assertIs<SessionSettled>(events.last())
        assertEquals(RunStopReason.Completed, settled.result.reason)
        assertEquals(settled, run.awaitSettled())
        assertEquals(1, events.filterIsInstance<SessionEvent.Agent>().count { it.event is AgentEvent.RunEnded })
        assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END),
            log.snapshot().entries.drop(before.entries.size).map { it.kind })
        assertEquals(1L, log.snapshot().entries.first { it.runStart != null }.runStart?.runId)
        assertEquals(log.snapshot(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
    }

    @Test
    fun automaticCompactionCancellationAfterAReplyNeverAdmitsThePendingPrompt() = runTest {
        val log = seed()
        val before = log.snapshot()
        val cleanupStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val provider = ModelProvider {
            if (++requests == 1) flow {
                try {
                    emit(answer("Cancelled summary"))
                } finally {
                    withContext(NonCancellable) {
                        cleanupStarted.complete(Unit)
                        release.await()
                    }
                }
            } else flowOf(answer("Ready"))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        val submission = async { session.promptWithSessionEvents(Message.User("Discard this prompt")) }
        try {
            cleanupStarted.await()
            submission.cancel()
            assertFalse(submission.isCompleted)
            assertFailsWith<IllegalStateException> { session.prompt("Still cleaning up") }
        } finally {
            release.complete(Unit)
            submission.join()
        }
        assertTrue(submission.isCancelled)
        assertEquals(before, log.snapshot())
        assertNull(session.agentState().lastRun)
        assertEquals(1, requests)
        val next = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Continue"))).run
        assertEquals(1L, next.id)
        assertEquals(RunStopReason.Completed, next.awaitSettled().result.reason)
        assertEquals(3, requests)
        assertTrue(log.project().runDiagnostics.isEmpty())
    }

    private suspend fun seed(storage: MemoryStorage = MemoryStorage()): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.append(log.snapshot().position, "earlier", 2, Message.User("History ".repeat(100)))
        log.append(log.snapshot().position, "current", 3, Message.User("Current task"))
        return log
    }
}
