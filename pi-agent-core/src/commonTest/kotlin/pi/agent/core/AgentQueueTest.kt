package pi.agent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure

class AgentQueueTest {
    @Test
    fun drainsSteeringAfterTheToolBatchAndFollowUpsInFifoOrder() = runTest {
        for (mode in QueueMode.entries) {
            val firstToolStarted = CompletableDeferred<Unit>()
            val finishFirstTool = CompletableDeferred<Unit>()
            val executions = mutableListOf<String>()
            val tool = echoTool { value, context ->
                executions.add(context.toolCallId)
                if (context.toolCallId == "first") {
                    firstToolStarted.complete(Unit)
                    finishFirstTool.await()
                }
                textResult(value)
            }
            val provider = ScriptedProvider { index ->
                if (index == 0) flowOf(toolAnswer(toolCall("first"), toolCall("second"))) else finalAnswer("done")
            }
            val runner = AgentRunner(
                this,
                provider,
                testModel,
                ToolRegistry(listOf(tool)),
                steeringMode = mode,
                followUpMode = mode,
                clock = { 1L },
            )
            val run = runner.prompt("start").accepted()
            firstToolStarted.await()

            assertEquals(PromptResult.Busy(run.id), runner.prompt("ordinary prompt"))
            assertTrue(runner.followUp(run.id, Message.User("follow first")))
            assertTrue(runner.steer(run.id, Message.User("steer first")))
            assertTrue(runner.followUp(run.id, Message.User("follow second")))
            assertTrue(runner.steer(run.id, Message.User("steer second")))
            finishFirstTool.complete(Unit)

            val events = run.events.toList()
            val result = run.awaitResult()
            val expectedUsers = listOf("start", "steer first", "steer second", "follow first", "follow second")
            val expectedRequests = when (mode) {
                QueueMode.ONE_AT_A_TIME -> (1..expectedUsers.size).map { expectedUsers.take(it) }
                QueueMode.ALL -> listOf(expectedUsers.take(1), expectedUsers.take(3), expectedUsers)
            }
            assertEquals(expectedRequests, provider.requests.map { it.userTexts() })
            assertEquals(listOf("first", "second"), executions)
            val feedback = provider.requests[1].messages.drop(2).take(2).filterIsInstance<Message.ToolResult>()
            assertEquals(executions, feedback.map { it.toolCallId })
            val lastTool = events.indexOfLast { it is AgentEvent.ToolEnded }
            val firstSteering = events.indexOfFirst { it is AgentEvent.MessageStarted && it.message == Message.User("steer first") }
            assertTrue(firstSteering > lastTool)
            assertEquals(RunStopReason.Completed, result.reason)
            assertEquals(PendingInputs(emptyList(), emptyList()), result.pendingInputs)
        }
    }

    @Test
    fun takesFollowUpAfterTheToolResultRequest() = runTest {
        val begin = CompletableDeferred<Unit>()
        val provider = ScriptedProvider { index ->
            if (index == 0) {
                flow {
                    begin.await()
                    emit(toolAnswer(toolCall("work")))
                }
            } else {
                finalAnswer("done")
            }
        }
        val tool = echoTool { value, _ -> textResult(value) }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val run = runner.prompt("start").accepted()
        assertTrue(runner.followUp(run.id, Message.User("later")))
        begin.complete(Unit)

        assertEquals(RunStopReason.Completed, run.awaitResult().reason)
        assertEquals(listOf(listOf("start"), listOf("start"), listOf("start", "later")), provider.requests.map { it.userTexts() })
    }

    @Test
    fun lengthStopDescribesTruncatedCallsAndReturnsQueuedInputs() = runTest {
        val calls = listOf(toolCall("incomplete"), toolCall("also-incomplete"))
        var executed = false
        val tool = echoTool { value, _ ->
            executed = true
            textResult(value)
        }
        val provider = ScriptedProvider { flowOf(ModelEvent.Finished(Message.Assistant(calls, StopReason.Length))) }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))

        val run = runner.prompt("start").accepted()
        val queued = Message.User("resume later")
        assertTrue(runner.steer(run.id, queued))
        val events = run.events.toList()
        val result = run.awaitResult()

        assertEquals(RunStopReason.Length, result.reason)
        assertEquals(PendingInputs(listOf(queued), emptyList()), result.pendingInputs)
        assertEquals(1, provider.requests.size)
        assertEquals(false, executed)
        val feedback = result.messages.filterIsInstance<Message.ToolResult>()
        assertEquals(calls.map { it.id }, feedback.map { it.toolCallId })
        assertTrue(feedback.all { it.failure?.kind == ToolFailure.Kind.TRUNCATED_ARGUMENTS })
        assertEquals(feedback, events.filterIsInstance<AgentEvent.ToolEnded>().map { it.result })
    }

    @Test
    fun turnLimitKeepsCompletedToolResultsAndReturnsUnconsumedInputs() = runTest {
        val begin = CompletableDeferred<Unit>()
        val provider = ScriptedProvider { index ->
            flow {
                begin.await()
                if (index == 0) emit(toolAnswer(toolCall("work"))) else emitAll(finalAnswer("done"))
            }
        }
        val tool = echoTool { value, _ -> textResult(value) }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)), maxTurns = 1)
        val run = runner.prompt("start").accepted()
        val steering = Message.User("new direction")
        val followUp = Message.User("later")
        assertTrue(runner.steer(run.id, steering))
        assertTrue(runner.followUp(run.id, followUp))
        begin.complete(Unit)

        val result = run.awaitResult()

        assertEquals(RunStopReason.TurnLimit, result.reason)
        assertEquals(PendingInputs(listOf(steering), listOf(followUp)), result.pendingInputs)
        assertEquals(1, result.turns)
        assertEquals(1, provider.requests.size)
        assertEquals("work", result.messages.filterIsInstance<Message.ToolResult>().single().content.single().text)
    }

    private fun ModelRequest.userTexts(): List<String> = messages.filterIsInstance<Message.User>().map { it.text }
}
