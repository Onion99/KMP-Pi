package pi.agent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage

class AgentRunnerTest {
    @Test
    fun streamsOrderedDeltasAndCommitsTheTerminalMessage() = runTest {
        val deltas = listOf(ModelEvent.ThinkingDelta(0, "draft"), ModelEvent.TextDelta(1, "streamed text"))
        val terminal = Message.Assistant(
            listOf(ContentBlock.Thinking("final thought"), ContentBlock.Text("final answer")),
            StopReason.Stop,
            Usage(inputTokens = 0),
        )
        var processedAfterTerminal = false
        val provider = ScriptedProvider {
            flow {
                deltas.forEach { emit(it) }
                emit(ModelEvent.Finished(terminal))
                processedAfterTerminal = true
                emit(ModelEvent.TextDelta(1, "late"))
            }
        }
        val system = Message.System("Answer the question")
        val user = Message.User("What is the result?")
        val runner = AgentRunner(this, provider, testModel, initialMessages = listOf(system), clock = { 1234L })

        val run = runner.prompt(user).accepted()
        val events = run.events.toList()
        val result = run.awaitResult()

        assertEquals(
            listOf(
                AgentEvent.RunStarted::class,
                AgentEvent.TurnStarted::class,
                AgentEvent.MessageStarted::class,
                AgentEvent.MessageEnded::class,
                AgentEvent.MessageStarted::class,
                AgentEvent.MessageUpdated::class,
                AgentEvent.MessageUpdated::class,
                AgentEvent.MessageEnded::class,
                AgentEvent.TurnEnded::class,
                AgentEvent.RunEnded::class,
            ),
            events.map { it::class },
        )
        assertEquals(deltas, events.filterIsInstance<AgentEvent.MessageUpdated>().map { it.delta })
        assertEquals(events.indices.map { it + 1L }, events.map { it.metadata.sequence })
        assertTrue(events.all { it.runId == run.id && it.metadata.timestampMillis == 1234L })
        assertFalse(processedAfterTerminal)
        assertEquals(listOf(system, user), provider.requests.single().messages)
        assertEquals(RunStopReason.Completed, result.reason)
        assertEquals(listOf(user, terminal), result.messages)
        assertEquals(AgentState(listOf(system, user, terminal), null, result), runner.snapshot())
    }

    // The multi-call, truncated and steering scenarios follow the pinned Pi agent-loop behavior fixtures.
    @Test
    fun executesSameNameCallsSequentiallyAndFeedsBackTheirIds() = runTest {
        val first = toolCall("left", "first")
        val second = toolCall("right", "second")
        val tool = echoTool { value, context ->
            context.reportProgress(textResult("echoing $value"))
            ToolResult(listOf(ContentBlock.Text(value)), buildJsonObject { put("received", value) })
        }
        val provider = ScriptedProvider { index ->
            if (index == 0) flowOf(toolAnswer(first, second)) else finalAnswer("both finished")
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))

        val run = runner.prompt("Run both tools").accepted()
        val events = run.events.toList()

        val lifecycle = events.mapNotNull { event ->
            when (event) {
                is AgentEvent.ToolStarted -> "start:${event.call.id}"
                is AgentEvent.ToolUpdated -> "update:${event.toolCallId}"
                is AgentEvent.ToolEnded -> "end:${event.result.toolCallId}"
                else -> null
            }
        }
        assertEquals(listOf("start:left", "update:left", "end:left", "start:right", "update:right", "end:right"), lifecycle)
        assertEquals(2, provider.requests.size)
        assertEquals(listOf(tool.definition), provider.requests.first().tools)
        val feedback = provider.requests[1].messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf(first.id, second.id), feedback.map { it.toolCallId })
        assertEquals(listOf("first", "second"), feedback.map { it.content.single().text })
        assertTrue(feedback.all { (it.durationMs ?: -1L) >= 0 })
        assertEquals(feedback, events.filterIsInstance<AgentEvent.ToolEnded>().map { it.result })
        assertEquals(RunStopReason.Completed, run.awaitResult().reason)
    }

    @Test
    fun turnsToolFailuresIntoResultsAndContinuesTheRun() = runTest {
        val executed = mutableListOf<String>()
        val tool = echoTool { value, _ ->
            executed.add(value)
            error("echo unavailable")
        }
        val calls = arrayOf(
            toolCall("missing").copy(name = "other"),
            toolCall("parse").copy(argumentsError = "expected a JSON object"),
            toolCall("invalid").copy(arguments = buildJsonObject { put("value", 1) }),
            toolCall("thrown", "executed"),
        )
        val provider = ScriptedProvider { index ->
            if (index == 0) flowOf(toolAnswer(*calls)) else finalAnswer("handled failures")
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))

        val run = runner.prompt("Attempt the calls").accepted()
        val events = run.events.toList()

        val feedback = provider.requests[1].messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf("executed"), executed)
        assertEquals(calls.map { it.id }, feedback.map { it.toolCallId })
        assertEquals(
            listOf(
                ToolFailure.Kind.UNKNOWN_TOOL,
                ToolFailure.Kind.INVALID_ARGUMENTS,
                ToolFailure.Kind.INVALID_ARGUMENTS,
                ToolFailure.Kind.EXECUTION,
            ),
            feedback.map { it.failure?.kind },
        )
        assertTrue(feedback.all { it.isError && it.content.single().text == it.failure?.message })
        assertTrue(feedback.dropLast(1).all { it.durationMs == null })
        assertTrue((feedback.last().durationMs ?: -1L) >= 0)
        assertEquals(feedback, events.filterIsInstance<AgentEvent.ToolEnded>().map { it.result })
        assertEquals(RunStopReason.Completed, run.awaitResult().reason)
    }

    @Test
    fun reportsProviderErrorsStreamExceptionsAndMissingTerminals() = runTest {
        val explicitFailure = ModelFailure.Provider("unavailable", "overloaded")
        val cases = listOf(
            explicitFailure to ModelProvider { flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(explicitFailure)))) },
            ModelFailure.Stream("before collection") to ModelProvider { error("before collection") },
            ModelFailure.Stream("during collection") to ModelProvider {
                flow {
                    emit(ModelEvent.TextDelta(0, "incomplete"))
                    error("during collection")
                }
            },
            ModelFailure.MissingTerminal to ModelProvider { flowOf(ModelEvent.TextDelta(0, "incomplete")) },
        )

        for ((expected, provider) in cases) {
            val runner = AgentRunner(this, provider, testModel)
            val run = runner.prompt("A request that fails").accepted()
            val events = run.events.toList()
            val result = run.awaitResult()

            assertEquals(RunStopReason.ModelError(expected), result.reason)
            val assistant = assertIs<Message.Assistant>(result.messages.last())
            assertEquals(StopReason.Error(expected), assistant.stopReason)
            if (expected == ModelFailure.Stream("during collection") || expected == ModelFailure.MissingTerminal) {
                assertEquals(listOf(ContentBlock.Text("incomplete")), assistant.content)
            }
            assertEquals(result, events.filterIsInstance<AgentEvent.RunEnded>().single().result)
            assertEquals(result, runner.snapshot().lastRun)
            assertNull(runner.snapshot().activeRun)
        }
    }

    @Test
    fun keepsInterruptedRepliesAndSkipsTheirPartialToolCalls() = runTest {
        val failure = ModelFailure.Provider("unavailable", "overloaded")
        val interruptedReplies = listOf(
            Message.Assistant(listOf(toolCall("valid")), StopReason.Error(failure)) to RunStopReason.ModelError(failure),
            Message.Assistant(listOf(toolCall("").copy(name = "")), StopReason.Aborted) to RunStopReason.Cancelled,
        )
        for ((message, reason) in interruptedReplies) {
            val runner = AgentRunner(this, ScriptedProvider { flowOf(ModelEvent.Finished(message)) }, testModel)
            val run = runner.prompt("Request a tool").accepted()
            val events = run.events.toList()
            val result = run.awaitResult()

            assertEquals(reason, result.reason)
            assertEquals(listOf(Message.User("Request a tool"), message), result.messages)
            assertTrue(events.none { it is AgentEvent.ToolStarted || it is AgentEvent.ToolEnded })
            assertEquals(result, events.filterIsInstance<AgentEvent.RunEnded>().single().result)
        }
    }

    @Test
    fun reportsToolLocalTimeoutAndContinuesTheBatch() = runTest {
        val tool = echoTool { value, _ ->
            if (value == "slow") withTimeout(1) { awaitCancellation() }
            textResult(value)
        }
        val provider = ScriptedProvider { index ->
            if (index == 0) flowOf(toolAnswer(toolCall("slow"), toolCall("fast"))) else finalAnswer("done")
        }
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))

        val result = runner.prompt("Try both tools").accepted().awaitResult()

        assertEquals(RunStopReason.Completed, result.reason)
        val feedback = provider.requests[1].messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf("slow", "fast"), feedback.map { it.toolCallId })
        assertEquals(ToolFailure.Kind.EXECUTION, feedback[0].failure?.kind)
        assertNull(feedback[1].failure)
    }

    @Test
    fun rejectsAmbiguousToolIdsBeforeStartingAnyTool() = runTest {
        val provider = ScriptedProvider { flowOf(toolAnswer(toolCall("duplicate"), toolCall("duplicate"))) }
        val runner = AgentRunner(this, provider, testModel)

        val run = runner.prompt("Request ambiguous calls").accepted()
        val events = run.events.toList()

        val reason = assertIs<RunStopReason.ModelError>(run.awaitResult().reason)
        assertIs<ModelFailure.InvalidResponse>(reason.failure)
        assertTrue(events.none { it is AgentEvent.ToolStarted })
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun executesToolCallsReturnedWithStopAndRejectsEmptyToolUseWithPartialContent() = runTest {
        val executed = mutableListOf<String>()
        val tool = echoTool { value, _ ->
            executed.add(value)
            textResult("ok:$value")
        }
        val stopWithTools = ScriptedProvider { index ->
            if (index == 0) {
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(toolCall("stop-call", "done")), StopReason.Stop)))
            } else {
                finalAnswer("after tool")
            }
        }
        val runner = AgentRunner(this, stopWithTools, testModel, ToolRegistry(listOf(tool)))
        val completed = runner.prompt("run stop tool").accepted().awaitResult()
        assertEquals(RunStopReason.Completed, completed.reason)
        assertEquals(listOf("done"), executed)
        assertEquals(2, stopWithTools.requests.size)

        val emptyToolUse = ScriptedProvider {
            flow {
                emit(ModelEvent.TextDelta(0, "partial"))
                emit(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.ToolUse)))
            }
        }
        val failingRunner = AgentRunner(this, emptyToolUse, testModel)
        val failed = failingRunner.prompt("empty tool use").accepted().awaitResult()
        val reason = assertIs<RunStopReason.ModelError>(failed.reason)
        assertIs<ModelFailure.InvalidResponse>(reason.failure)
        val assistant = assertIs<Message.Assistant>(failed.messages.last())
        assertEquals(listOf(ContentBlock.Text("partial")), assistant.content)
    }

    @Test
    fun rejectsDuplicateToolNamesWhenBuildingRegistry() {
        val tool = echoTool { value, _ -> textResult(value) }
        assertFailsWith<IllegalArgumentException> { ToolRegistry(listOf(tool, tool)) }
    }

    @Test
    fun continuesIdleTranscriptWithoutDuplicatingUserPromptAndCarriesPendingInputs() = runTest {
        val provider = ScriptedProvider { index ->
            when (index) {
                0 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(ModelFailure.Provider("overflow", "context_length_exceeded")))))
                1 -> finalAnswer("retried reply")
                else -> finalAnswer("follow-up reply")
            }
        }
        val runner = AgentRunner(this, provider, testModel)
        assertFailsWith<IllegalStateException> { runner.continueRun() }
        runner.replaceIdleMessages(listOf(Message.System("keep")))
        assertFailsWith<IllegalStateException> { runner.continueRun() }

        val first = runner.prompt("start").accepted().awaitResult()
        assertIs<RunStopReason.ModelError>(first.reason)
        assertFailsWith<IllegalStateException> { runner.continueRun() }

        runner.replaceIdleMessages(listOf(Message.User("start")))
        val pending = PendingInputs(
            steering = listOf(Message.User("steer")),
            followUp = listOf(Message.User("follow-up")),
        )
        val continued = runner.continueRunWithOrderedEvents(pendingEventLimit = 16, pendingInputs = pending).accepted()
        assertEquals(first.runId + 1, continued.id)
        val events = continued.events.toList()
        val result = continued.awaitResult()
        assertEquals(RunStopReason.Completed, result.reason)
        assertEquals(2, result.turns)
        assertEquals(listOf(Message.User("start"), Message.User("steer")), provider.requests[1].messages)
        assertEquals(
            listOf(
                Message.User("start"),
                Message.User("steer"),
                answer("retried reply").message,
                Message.User("follow-up"),
            ),
            provider.requests[2].messages,
        )
        assertEquals(result, assertIs<AgentEvent.RunEnded>(events.last()).result)
    }
}
