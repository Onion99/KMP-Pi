package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.getCurrentTools
import dev.pik.schema.schemaObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Cycle5AgentCoreHardeningTest {

    private val model = Model(
        id = "test-model",
        name = "Test",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://example.test",
    )

    @Test
    fun prepareRequestToolAdditionIsImmediatelyVisibleOnCurrentTurn() = runTest {
        val dynamicTool = object : AgentTool {
            override val name = "late_added_tool"
            override val label = "late_added_tool"
            override val description = "Added inside prepareRequest"
            override val parameters = schemaObject {}
            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ): AgentToolResult = AgentToolResult(listOf(TextContent("ok")))
        }

        val seenToolNames = mutableListOf<String>()
        val config = AgentLoopConfig(
            model = model,
            prepareRequest = { req ->
                if (req.context.tools.none { it.name == dynamicTool.name }) {
                    AgentRequestUpdate(context = req.context.copy(tools = req.context.tools + dynamicTool))
                } else {
                    null
                }
            },
        )
        val ctx = AgentContext(messages = mutableListOf(), tools = emptyList())
        val stream = agentLoop(
            prompts = listOf(UserMessage("go").toAgentMessage()),
            context = ctx,
            config = config,
            streamFn = { m, llmCtx, _ ->
                seenToolNames += getCurrentTools(llmCtx.messages).map { it.name }
                AssistantMessageEventStream().also { s ->
                    val msg = AssistantMessage(
                        content = listOf(TextContent("done")),
                        api = m.api,
                        provider = m.provider,
                        model = m.id,
                        stopReason = StopReason.STOP,
                    )
                    s.push(AssistantMessageEvent.Start(msg))
                    s.push(AssistantMessageEvent.Done(StopReason.STOP, msg))
                    s.end(msg)
                }
            },
        )
        stream.result()
        assertTrue("late_added_tool" in seenToolNames, "Tool added in prepareRequest must be visible on the same turn: $seenToolNames")
    }

    @Test
    fun agentFailurePreservesPromptMessagesInAgentEndAndRejectsConcurrentContinueRun() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var failNext = true

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { m, _, _ ->
                    if (failNext) {
                        throw IllegalStateException("transport boom")
                    }
                    AssistantMessageEventStream().also { s ->
                        started.complete(Unit)
                        release.await()
                        val msg = AssistantMessage(
                            content = listOf(TextContent("ok")),
                            api = m.api,
                            provider = m.provider,
                            model = m.id,
                            stopReason = StopReason.STOP,
                        )
                        s.push(AssistantMessageEvent.Done(StopReason.STOP, msg))
                        s.end(msg)
                    }
                },
            ),
        )
        val endEvents = mutableListOf<AgentEvent.AgentEnd>()
        agent.subscribe { ev -> if (ev is AgentEvent.AgentEnd) endEvents += ev }

        // 1. Failing prompt preserves the UserMessage + error AssistantMessage in AgentEnd.messages
        agent.prompt("first prompt")
        val end1 = endEvents.last()
        assertTrue(end1.messages.any { it.role == "user" }, "AgentEnd after failure must preserve user prompt")
        assertTrue(end1.messages.any { it.role == "assistant" }, "AgentEnd after failure must include error assistant message")

        // 2. Setters update stateFlow cleanly without losing concurrent state
        agent.thinkingLevel = ThinkingLevel.HIGH
        assertEquals(ThinkingLevel.HIGH, agent.stateFlow.value.thinkingLevel)

        // 3. Concurrent continueRun while active rejects atomically without draining queued messages
        failNext = false
        agent.followUp(UserMessage("queued-1").toAgentMessage())
        val run1 = launch { agent.continueRun() }
        started.await()
        agent.followUp(UserMessage("queued-2").toAgentMessage())
        assertFailsWith<IllegalStateException> { agent.continueRun() }
        assertEquals(1, agent.pendingQueueCount(), "Rejected concurrent continueRun must NOT drain queued messages")
        release.complete(Unit)
        run1.join()
    }

    @Test
    fun sequentialAbortInAfterToolCallEmitsToolEndAndPreCancelledContinueRunPreservesQueue() = runTest {
        val tool = object : AgentTool {
            override val name = "echo"
            override val label = "echo"
            override val description = "echo"
            override val parameters = schemaObject {}
            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ): AgentToolResult = AgentToolResult(listOf(TextContent("ran")))
        }
        val inAfterHook = CompletableDeferred<Unit>()
        val events = mutableListOf<AgentEvent>()
        val config = AgentLoopConfig(
            model = model,
            toolExecution = ToolExecutionMode.SEQUENTIAL,
            afterToolCall = {
                inAfterHook.complete(Unit)
                CompletableDeferred<AfterToolCallResult?>().await()
            },
        )
        val loopJob = launch {
            runAgentLoop(
                prompts = listOf(UserMessage("run").toAgentMessage()),
                context = AgentContext(messages = mutableListOf(), tools = listOf(tool)),
                config = config,
                streamFn = { m, _, _ ->
                    AssistantMessageEventStream().also { s ->
                        val msg = AssistantMessage(
                            content = listOf(dev.pik.ai.model.ToolCall("tc_abort_1", "echo", JsonObject(emptyMap()))),
                            api = m.api,
                            provider = m.provider,
                            model = m.id,
                            stopReason = StopReason.TOOL_USE,
                        )
                        s.push(AssistantMessageEvent.Done(StopReason.TOOL_USE, msg))
                        s.end(msg)
                    }
                },
                emit = { events += it },
            )
        }
        inAfterHook.await()
        loopJob.cancel()
        loopJob.join()

        assertTrue(events.any { it is AgentEvent.ToolExecutionStart && it.toolCallId == "tc_abort_1" })
        assertTrue(events.any { it is AgentEvent.ToolExecutionEnd && it.toolCallId == "tc_abort_1" }, "Abort inside afterToolCall must still emit ToolExecutionEnd: $events")
        assertTrue(events.any { it is AgentEvent.TurnEnd })
        assertTrue(events.any { it is AgentEvent.AgentEnd })

        // Pre-cancelled coroutine calling continueRun() must NOT drain queued follow-up messages
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { _, _, _ -> error("should not be called when pre-cancelled") },
            ),
        )
        agent.followUp(UserMessage("must-stay-queued").toAgentMessage())
        val cancelledJob = kotlinx.coroutines.Job().apply { cancel() }
        val caught = runCatching {
            kotlinx.coroutines.withContext(cancelledJob) {
                agent.continueRun()
            }
        }
        assertTrue(caught.isFailure)
        assertEquals(1, agent.pendingQueueCount(), "Pre-cancelled continueRun must not drain queued messages")
    }
}
