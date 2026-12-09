package pi.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import pi.agent.core.AgentEvent
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.session.ContextBudget
import pi.session.RunOutcome
import pi.session.SessionFile
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage

class AgentSessionTerminationTest {
    @Test
    fun waitsForTheTerminalCommitBeforeEventsSettlementNewWorkAndAbortReturn() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val entering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        storage.beforeAccess = {
            if (++writes == 3) {
                entering.complete(Unit)
                release.await()
            }
        }
        val provider = ModelProvider { flowOf(answer("Done")) }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"), 1)).run
        val events = async { run.events.toList() }
        val settled = async { run.awaitSettled() }
        entering.await()
        try {
            assertFalse(events.isCompleted)
            assertFalse(settled.isCompleted)
            assertEquals(PromptResult.Busy(run.id), session.prompt("Busy"))
            assertFalse(session.followUp(run.id, Message.User("Too late")))
            assertFalse(session.steer(run.id, Message.User("Too late")))
            assertFailsWith<IllegalStateException> { session.setModel(fixtureModel, provider) }
            assertFailsWith<IllegalStateException> { session.setLeaf(null) }
            assertEquals(CompactionResult.Busy, session.compact(ContextBudget(100, 0, 0)))
            val abort = async(start = CoroutineStart.UNDISPATCHED) { session.abortAndJoin(run.id) }
            assertFalse(abort.isCompleted)
            release.complete(Unit)
            // Cancellation after the terminal result is frozen cannot change its recorded outcome.
            assertEquals(RunStopReason.Completed, abort.await()?.reason)
            val end = assertNotNull(session.snapshot().entries.last().runEnd)
            assertEquals(RunOutcome.COMPLETED, end.outcome)
            assertEquals(session.snapshot().entries.first().id, end.startEntryId)
            assertEquals(settled.await(), events.await().last())
            assertEquals(1, events.await().filterIsInstance<SessionSettled>().size)
            assertEquals(1, events.await().filterIsInstance<SessionEvent.Agent>().count { it.event is AgentEvent.RunEnded })
            assertEquals(session.snapshot(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun cancellationPersistsPendingQueuesButRestorationDoesNotConsumeOrReplayThem() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val streaming = CompletableDeferred<Unit>()
        val session = AgentSession.attach(this, log, ModelProvider {
            flow {
                streaming.complete(Unit)
                awaitCancellation()
            }
        }, fixtureModel)
        val run = session.prompt("Start").accepted()
        streaming.await()
        val steering = Message.User("Steering 字🙂")
        val followUp = Message.User("Follow-up")
        assertTrue(session.steer(run.id, steering))
        assertTrue(session.followUp(run.id, followUp))
        val result = assertNotNull(session.abortAndJoin(run.id))
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val diagnostic = restored.project().runDiagnostics.single()
        val end = assertNotNull(diagnostic.termination)
        assertEquals(RunOutcome.CANCELLED, end.outcome)
        assertEquals(result.pendingInputs.steering, end.pendingSteering)
        assertEquals(result.pendingInputs.followUp, end.pendingFollowUp)
        assertEquals(1L, diagnostic.runId)
        val resumed = AgentSession.attach(this, restored, ModelProvider { request ->
            assertEquals(listOf(Message.User("Start"), Message.User("Resume")), request.messages)
            flowOf(answer("Resumed"))
        }, fixtureModel)
        assertEquals(1L, resumed.prompt("Resume").accepted().also { it.awaitResult() }.id)
        assertEquals(listOf(diagnostic), resumed.project().runDiagnostics)
    }

    @Test
    fun recordsProviderOutcomesAndTheTurnLimitUsingTheSameSettlementPath() = runTest {
        val failure = ModelFailure.Provider("Unavailable", "test-code")
        for ((stop, expected) in listOf(
            StopReason.Stop to RunOutcome.COMPLETED,
            StopReason.Aborted to RunOutcome.CANCELLED,
            StopReason.Length to RunOutcome.LENGTH,
            StopReason.Error(failure) to RunOutcome.MODEL_ERROR,
            StopReason.ToolUse to RunOutcome.TURN_LIMIT,
        )) {
            val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
            val tools = ToolRegistry(listOf(recordTool { ToolResult(emptyList()) }))
            val session = AgentSession.attach(this, log, ModelProvider {
                flowOf(ModelEvent.Finished(Message.Assistant(if (stop == StopReason.ToolUse) listOf(call("call")) else emptyList(), stop)))
            }, fixtureModel, tools)
            val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
            val result = run.awaitSettled().result
            val end = assertNotNull(log.snapshot().entries.last().runEnd)
            assertEquals(expected, end.outcome)
            assertEquals(result.turns, end.turns)
            assertEquals(if (stop == StopReason.ToolUse) 32 else 1, end.turns)
            assertEquals(if (stop is StopReason.Error) failure else null, end.modelFailure)
            assertNull(session.persistenceFailure)
            assertEquals(if (expected == RunOutcome.COMPLETED) 0 else 1, log.project().runDiagnostics.size)
        }
    }

    @Test
    fun terminalWriteFailuresRequireReopenAndRecoveryUsesOnlyCompleteRecords() = runTest {
        for (afterAppend in listOf(false, true)) {
            val backing = MemoryStorage()
            var accesses = 0
            val storage = object : SessionStorage {
                override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                    val terminalWrite = ++accesses == 4
                    if (terminalWrite && !afterAppend) throw SessionLogException(SessionLogException.Code.IO, "Before append")
                    val value = backing.withExclusiveFile(create, action)
                    if (terminalWrite) throw SessionLogException(SessionLogException.Code.IO, "Sync outcome unknown")
                    return value
                }
            }
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val provider = ModelProvider { flowOf(answer("Received")) }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
            assertIs<RunStopReason.InternalError>(run.awaitSettled().result.reason)
            assertNotNull(session.persistenceFailure)
            assertNull(session.agentState().activeRun)
            assertEquals(if (afterAppend) Kind.RUN_END else Kind.MESSAGE, session.snapshot().entries.last().kind)
            assertFailsWith<SessionLogException> { session.prompt("Blocked") }
            assertFailsWith<SessionLogException> { session.setLeaf(null) }
            val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(backing)).log
            assertEquals(listOf(Message.User("Start"), answer("Received").message), restored.project().messages)
            if (afterAppend) {
                assertEquals(RunOutcome.COMPLETED, restored.snapshot().entries.last().runEnd?.outcome)
                assertTrue(restored.project().runDiagnostics.isEmpty())
            } else {
                assertNull(restored.project().runDiagnostics.single().termination)
            }
        }
    }
}
