package pi.agent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage

class AgentCancellationTest {
    @Test
    fun joinsProviderChildrenBeforeCommittingAReceivedReplyAfterCancellation() = runTest {
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var cleanedUp = false
        val terminal = answer("Authoritative reply")
        val provider = ScriptedProvider {
            flow {
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleanupStarted.complete(Unit)
                            releaseCleanup.await()
                            cleanedUp = true
                        }
                    }
                }
                emit(terminal)
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        val run = runner.prompt("Start").accepted()
        cleanupStarted.await()
        val abort = async(start = CoroutineStart.UNDISPATCHED) { runner.abortAndJoin(run.id) }
        assertFalse(abort.isCompleted)
        releaseCleanup.complete(Unit)
        val result = assertNotNull(abort.await())
        assertTrue(cleanedUp)
        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(terminal.message, result.messages.last())
        assertEquals(result, run.events.toList().filterIsInstance<AgentEvent.RunEnded>().single().result)
    }

    @Test
    fun retainsTheFirstTerminalReplyAfterProviderCleanupFails() = runTest {
        val terminal = Message.Assistant(listOf(ContentBlock.Text("Complete")), StopReason.Stop, Usage(totalTokens = 19))
        val provider = ScriptedProvider {
            flow {
                try {
                    emit(ModelEvent.Finished(terminal))
                } finally {
                    error("Provider cleanup failed after delivering the reply")
                }
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        val run = runner.prompt("Start").accepted()
        val result = run.awaitResult()
        assertEquals(RunStopReason.Completed, result.reason)
        assertEquals(terminal, result.messages.last())
        assertEquals(terminal, run.events.toList().filterIsInstance<AgentEvent.MessageEnded>().last().message)
        assertNull(runner.snapshot().activeRun)
    }

    @Test
    fun preservesReceivedTerminalRepliesWhenCancelledDuringProviderCleanup() = runTest {
        for (stop in listOf(StopReason.Stop, StopReason.ToolUse, StopReason.Length,
            StopReason.Aborted, StopReason.Error(ModelFailure.Stream("Remote failure")))) {
            val cleanupStarted = CompletableDeferred<Unit>()
            val allowCleanup = CompletableDeferred<Unit>()
            var cleanedUp = false
            val terminal = Message.Assistant(
                listOf(ContentBlock.Text("Final reply"), toolCall("received")), stop, Usage(totalTokens = 37),
            )
            val provider = ScriptedProvider {
                flow {
                    try {
                        emit(ModelEvent.TextDelta(0, "Earlier draft"))
                        emit(ModelEvent.Finished(terminal))
                    } finally {
                        withContext(NonCancellable) {
                            cleanupStarted.complete(Unit)
                            allowCleanup.await()
                            cleanedUp = true
                        }
                    }
                }
            }
            val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(echoTool { _, _ ->
                error("Cancellation must prevent tool execution")
            })))
            val run = runner.prompt("Start").accepted()
            cleanupStarted.await()
            val abort = async(start = CoroutineStart.UNDISPATCHED) { runner.abortAndJoin(run.id) }
            assertFalse(abort.isCompleted)
            assertEquals(PromptResult.Busy(run.id), runner.prompt("Wait for cleanup"))
            allowCleanup.complete(Unit)

            val result = assertNotNull(abort.await())
            assertTrue(cleanedUp)
            assertEquals(RunStopReason.Cancelled, result.reason)
            assertEquals(terminal, result.messages.filterIsInstance<Message.Assistant>().single())
            val feedback = result.messages.filterIsInstance<Message.ToolResult>()
            if (stop == StopReason.Aborted || stop is StopReason.Error) {
                assertTrue(feedback.isEmpty())
            } else {
                assertEquals("received", feedback.single().toolCallId)
                assertEquals(ToolFailure.Kind.CANCELLED, feedback.single().failure?.kind)
                assertNull(feedback.single().durationMs)
            }
            val events = run.events.toList()
            assertEquals(result, events.filterIsInstance<AgentEvent.RunEnded>().single().result)
            assertEquals(terminal, events.filterIsInstance<AgentEvent.MessageEnded>()
                .map { it.message }.filterIsInstance<Message.Assistant>().single())
            assertNull(runner.snapshot().activeRun)
        }
    }

    @Test
    fun abortWaitsForProviderCleanupAndReturnsPendingInputs() = runTest {
        val streamStarted = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val allowCleanup = CompletableDeferred<Unit>()
        val provider = ScriptedProvider {
            flow {
                try {
                    emit(ModelEvent.ThinkingDelta(0, "draft"))
                    emit(ModelEvent.TextDelta(1, "partial"))
                    emit(ModelEvent.TextDelta(1, " answer"))
                    streamStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanupStarted.complete(Unit)
                        allowCleanup.await()
                    }
                }
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        val run = runner.prompt("start").accepted()
        streamStarted.await()
        val steer = Message.User("steering")
        val followUp = Message.User("follow up")
        assertTrue(runner.steer(run.id, steer))
        assertTrue(runner.followUp(run.id, followUp))

        val abort = async { runner.abortAndJoin(run.id) }
        cleanupStarted.await()
        assertFalse(abort.isCompleted)
        assertEquals(PromptResult.Busy(run.id), runner.prompt("while cleaning up"))
        allowCleanup.complete(Unit)

        val result = assertNotNull(abort.await())
        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(PendingInputs(listOf(steer), listOf(followUp)), result.pendingInputs)
        assertEquals(
            Message.Assistant(listOf(ContentBlock.Thinking("draft"), ContentBlock.Text("partial answer")), StopReason.Aborted),
            result.messages.last(),
        )
        assertEquals(result, run.events.toList().filterIsInstance<AgentEvent.RunEnded>().single().result)
        assertEquals(AgentState(result.messages, null, result), runner.snapshot())
    }

    @Test
    fun abortPairsEveryCommittedCallAndDropsUpdatesFromTheOldRun() = runTest {
        val toolStarted = CompletableDeferred<ToolContext>()
        val finishNextRun = CompletableDeferred<Unit>()
        val executed = mutableListOf<String>()
        val tool = echoTool { value, context ->
            executed.add(context.toolCallId)
            if (context.toolCallId == "slow") {
                context.reportProgress(textResult("working"))
                toolStarted.complete(context)
                awaitCancellation()
            }
            textResult(value)
        }
        val provider = ScriptedProvider { index ->
            if (index == 0) {
                flowOf(toolAnswer(toolCall("first"), toolCall("slow"), toolCall("third")))
            } else {
                flow {
                    finishNextRun.await()
                    emit(answer("next run"))
                }
            }
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val run = runner.prompt("start the batch").accepted()
        val oldContext = toolStarted.await()
        val snapshot = assertNotNull(runner.snapshot().activeRun)
        assertEquals(ActiveToolState(toolCall("slow"), textResult("working")), snapshot.activeTool)

        val result = assertNotNull(runner.abortAndJoin(run.id))
        val newRun = runner.prompt("start a new run").accepted()
        oldContext.reportProgress(textResult("late update"))
        assertFalse(runner.steer(run.id, Message.User("stale steering")))
        assertEquals(result, runner.abortAndJoin(run.id))
        assertEquals(newRun.id, runner.snapshot().activeRun?.runId)
        finishNextRun.complete(Unit)

        val events = run.events.toList()
        assertEquals(listOf("first", "slow"), executed)
        assertEquals(RunStopReason.Cancelled, result.reason)
        val feedback = result.messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf("first", "slow", "third"), feedback.map { it.toolCallId })
        assertEquals(listOf(null, ToolFailure.Kind.CANCELLED, ToolFailure.Kind.CANCELLED), feedback.map { it.failure?.kind })
        assertTrue(feedback.take(2).all { (it.durationMs ?: -1L) >= 0 })
        assertNull(feedback.last().durationMs)
        assertEquals(feedback.map { it.toolCallId }, events.filterIsInstance<AgentEvent.ToolStarted>().map { it.call.id })
        assertEquals(feedback, events.filterIsInstance<AgentEvent.ToolEnded>().map { it.result })
        assertEquals(textResult("working"), events.filterIsInstance<AgentEvent.ToolUpdated>().single().progress)
        assertIs<AgentEvent.RunEnded>(events.last())
        assertTrue(newRun.events.toList().all { it.runId == newRun.id && it !is AgentEvent.ToolUpdated })
        assertEquals(RunStopReason.Completed, newRun.awaitResult().reason)
    }

    @Test
    fun waitsForToolChildCoroutinesBeforeEndingTheRun() = runTest {
        val toolReturned = CompletableDeferred<Unit>()
        val childCleanedUp = CompletableDeferred<Unit>()
        val tool = echoTool { value, _ ->
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    childCleanedUp.complete(Unit)
                }
            }
            toolReturned.complete(Unit)
            textResult(value)
        }
        val provider = ScriptedProvider { index ->
            if (index == 0) flowOf(toolAnswer(toolCall("child"))) else finalAnswer("done")
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val run = runner.prompt("start the tool").accepted()
        toolReturned.await()

        assertEquals("child", runner.snapshot().activeRun?.activeTool?.call?.id)
        val result = assertNotNull(runner.abortAndJoin(run.id))

        assertTrue(childCleanedUp.isCompleted)
        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(ToolFailure.Kind.CANCELLED, result.messages.filterIsInstance<Message.ToolResult>().single().failure?.kind)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun slowCollectorCanRecoverFromSnapshotWhileCancellationCompletes() = runTest {
        val collectorWaiting = CompletableDeferred<Unit>()
        val releaseCollector = CompletableDeferred<Unit>()
        val burstComplete = CompletableDeferred<Unit>()
        val deltas = List(32) { ModelEvent.TextDelta(0, "$it ") }
        val provider = ScriptedProvider {
            flow {
                collectorWaiting.await()
                deltas.forEach { emit(it) }
                burstComplete.complete(Unit)
                awaitCancellation()
            }
        }
        val runner = AgentRunner(this, provider, testModel, eventReplay = 8)
        val run = runner.prompt("start").accepted()
        val listener = async {
            run.events.onEach { event ->
                if (event is AgentEvent.RunStarted) {
                    collectorWaiting.complete(Unit)
                    releaseCollector.await()
                }
            }.toList()
        }
        burstComplete.await()

        val active = assertNotNull(runner.snapshot().activeRun)
        assertEquals(deltas, active.assistantDeltas)
        val result = assertNotNull(runner.abortAndJoin(run.id))
        assertFalse(listener.isCompleted)
        assertEquals(RunStopReason.Cancelled, result.reason)
        assertNull(runner.snapshot().activeRun)
        releaseCollector.complete(Unit)

        val observed = listener.await()
        assertTrue(observed.zipWithNext().any { (a, b) -> b.metadata.sequence - a.metadata.sequence > 1 })
        assertEquals(result, observed.filterIsInstance<AgentEvent.RunEnded>().single().result)
        assertEquals(result, run.events.toList().filterIsInstance<AgentEvent.RunEnded>().single().result)
    }

    @Test
    fun ownerCancellationBeforeDispatchStillSettlesTheAcceptedRun() = runTest {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        val provider = ScriptedProvider { finalAnswer("unreachable") }
        val runner = AgentRunner(scope, provider, testModel)
        val run = runner.prompt("accepted before shutdown").accepted()
        owner.cancel()

        val result = run.awaitResult()

        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(Message.User("accepted before shutdown"), result.messages.first())
        assertTrue(provider.requests.isEmpty())
        assertEquals(result, run.events.toList().filterIsInstance<AgentEvent.RunEnded>().single().result)
        assertNull(runner.snapshot().activeRun)
        assertEquals(PromptResult.ScopeClosed, runner.prompt("after shutdown"))
    }
}
