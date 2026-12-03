package pi.agent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage

class OrderedRunEventsTest {
    @Test
    fun aSlowCollectorReceivesTheFullSequence() = runTest {
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val deltas = List(200) { ModelEvent.TextDelta(0, "$it ") }
        val provider = ScriptedProvider {
            flow {
                deltas.forEachIndexed { index, delta ->
                    emit(delta)
                    if (index == 2) full.complete(Unit)
                }
                emit(answer(deltas.joinToString("") { it.delta }))
            }
        }
        val runner = AgentRunner(this, provider, testModel, eventReplay = 2)
        val run = runner.promptWithOrderedEvents(Message.User("start"), pendingEventLimit = 8).accepted()
        val observed = async {
            buildList {
                run.events.collect { event ->
                    if (event is AgentEvent.RunStarted) release.await()
                    add(event)
                }
            }
        }

        full.await()
        assertEquals(deltas.take(3), assertNotNull(runner.snapshot().activeRun).assistantDeltas)
        assertFalse(observed.isCompleted)
        release.complete(Unit)

        val events = observed.await()
        assertEquals((1L..events.size.toLong()).toList(), events.map { it.metadata.sequence })
        assertEquals(deltas, events.filterIsInstance<AgentEvent.MessageUpdated>().map { it.delta })
        assertEquals(run.awaitResult(), assertIs<AgentEvent.RunEnded>(events.last()).result)
    }

    @Test
    fun cancellationPublishesTheTailEvenWithAFullQueue() = runTest {
        val full = CompletableDeferred<Unit>()
        val cleanedUp = CompletableDeferred<Unit>()
        val provider = ScriptedProvider {
            flow {
                try {
                    emit(ModelEvent.TextDelta(0, "partial"))
                    full.complete(Unit)
                    emit(ModelEvent.TextDelta(0, " queued upstream"))
                } finally {
                    cleanedUp.complete(Unit)
                }
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        val run = runner.promptWithOrderedEvents(Message.User("start"), pendingEventLimit = 6).accepted()

        full.await()
        val result = assertNotNull(runner.abortAndJoin(run.id))
        assertTrue(cleanedUp.isCompleted)
        assertNull(runner.snapshot().activeRun)
        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(Message.Assistant(listOf(ContentBlock.Text("partial")), StopReason.Aborted), result.messages.last())

        val events = run.events.toList()
        assertEquals((1L..events.size.toLong()).toList(), events.map { it.metadata.sequence })
        assertEquals(1, events.filterIsInstance<AgentEvent.MessageUpdated>().size)
        assertEquals(result, assertIs<AgentEvent.RunEnded>(events.last()).result)
    }

    @Test
    fun cancellationKeepsTheFinalReplyReceivedWhileEventsAreBackedUp() = runTest {
        val responseClosed = CompletableDeferred<Unit>()
        val call = toolCall("queued")
        val reply = Message.Assistant(listOf(ContentBlock.Text("complete"), call), StopReason.ToolUse, Usage(outputTokens = 7))
        val provider = ScriptedProvider {
            flow {
                try {
                    emit(ModelEvent.Finished(reply))
                } finally {
                    responseClosed.complete(Unit)
                }
            }
        }
        var executions = 0
        val tool = echoTool { _, _ ->
            executions++
            textResult("executed")
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val run = runner.promptWithOrderedEvents(Message.User("start"), pendingEventLimit = 1).accepted()

        responseClosed.await()
        val result = assertNotNull(runner.abortAndJoin(run.id))
        val events = run.events.toList()

        assertEquals(RunStopReason.Cancelled, result.reason)
        assertEquals(0, executions)
        assertEquals(reply, result.messages.filterIsInstance<Message.Assistant>().single())
        val feedback = assertIs<Message.ToolResult>(result.messages.last())
        assertEquals(call.id, feedback.toolCallId)
        assertEquals(ToolFailure.Kind.CANCELLED, feedback.failure?.kind)
        assertEquals((1L..events.size.toLong()).toList(), events.map { it.metadata.sequence })
        assertEquals(feedback, events.filterIsInstance<AgentEvent.ToolEnded>().single().result)
        assertEquals(result, assertIs<AgentEvent.RunEnded>(events.last()).result)
    }

    @Test
    fun leavingTheOnlyCollectorCancelsTheRun() = runTest {
        val cleanedUp = CompletableDeferred<Unit>()
        val provider = ScriptedProvider {
            flow {
                try {
                    emit(ModelEvent.TextDelta(0, "partial"))
                    awaitCancellation()
                } finally {
                    cleanedUp.complete(Unit)
                }
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        val run = runner.promptWithOrderedEvents(Message.User("start")).accepted()

        run.events.first { it is AgentEvent.MessageUpdated }

        assertEquals(RunStopReason.Cancelled, run.awaitResult().reason)
        assertTrue(cleanedUp.isCompleted)
        assertNull(runner.snapshot().activeRun)
    }
}
