package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ClientIdentity
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.schema.schemaObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave2AgentCoreTest {
    private val testModel = Model(
        id = "mock-model",
        name = "Mock Model",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://mock.local",
    )

    @Test
    fun afterToolCallSyncsIsErrorAndStreamsProviderEventsAndIdentity() = runTest {
        var capturedIdentity: ClientIdentity? = null
        val rawProviderEvents = mutableListOf<AssistantMessageEvent>()
        val agentEvents = mutableListOf<AgentEvent>()
        var turn = 0

        val streamFn: StreamFn = { model, _, opts ->
            capturedIdentity = opts.identity
            turn++
            AssistantMessageEventStream().apply {
                val msg = if (turn == 1) {
                    AssistantMessage(
                        content = listOf(
                            ToolCall(id = "tc1", name = "ok_tool", arguments = buildJsonObject {}),
                            ToolCall(id = "tc2", name = "missing_tool", arguments = buildJsonObject {}),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.TOOL_USE,
                    )
                } else {
                    AssistantMessage(
                        content = listOf(TextContent("finished")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.STOP,
                    )
                }
                push(AssistantMessageEvent.Start(msg))
                push(AssistantMessageEvent.Done(msg.stopReason, msg))
                end(msg)
            }
        }

        val okTool = object : AgentTool {
            override val name = "ok_tool"
            override val label = "ok_tool"
            override val description = "returns ok"
            override val parameters: JsonObject = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("raw ok")), isError = false)
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = testModel, tools = listOf(okTool)),
                streamFn = streamFn,
                identity = ClientIdentity("pik-agent-test", "2.0"),
                onProviderStreamEvent = { rawProviderEvents += it },
                missingToolError = { tc -> "Custom missing error for ${tc.name}" },
                afterToolCall = { ctx ->
                    if (ctx.toolCall.name == "ok_tool") {
                        AfterToolCallResult(isError = true, content = listOf(TextContent("overridden error")))
                    } else {
                        null
                    }
                },
            ),
        )
        agent.subscribe { agentEvents += it }
        agent.prompt("run tools")

        assertEquals("pik-agent-test", capturedIdentity?.name)
        assertTrue(rawProviderEvents.any { it is AssistantMessageEvent.Start })
        assertTrue(rawProviderEvents.any { it is AssistantMessageEvent.Done })

        val okEnd = agentEvents.filterIsInstance<AgentEvent.ToolExecutionEnd>().first { it.toolName == "ok_tool" }
        assertTrue(okEnd.isError, "ToolExecutionEnd.isError should reflect afterToolCall override")
        assertTrue(okEnd.result.isError, "ToolExecutionEnd.result.isError must be synced with override")

        val toolResults = agent.messages.mapNotNull { it.asToolResultOrNull() }
        val okMsg = toolResults.first { it.toolName == "ok_tool" }
        assertTrue(okMsg.isError)
        assertEquals("overridden error", (okMsg.content.first() as TextContent).text)

        val missingMsg = toolResults.first { it.toolName == "missing_tool" }
        assertTrue(missingMsg.isError)
        assertEquals("Custom missing error for missing_tool", (missingMsg.content.first() as TextContent).text)
    }

    @Test
    fun afterToolCallRethrowsCancellationException() = runTest {
        val tool = object : AgentTool {
            override val name = "echo"
            override val label = "echo"
            override val description = "echo"
            override val parameters: JsonObject = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("hi")))
        }
        val streamFn: StreamFn = { model, _, _ ->
            AssistantMessageEventStream().apply {
                val msg = AssistantMessage(
                    content = listOf(ToolCall(id = "tc1", name = "echo", arguments = buildJsonObject {})),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
                push(AssistantMessageEvent.Done(StopReason.TOOL_USE, msg))
                end(msg)
            }
        }
        val config = AgentLoopConfig(
            model = testModel,
            afterToolCall = { throw CancellationException("cancelled hook") },
        )
        assertFailsWith<CancellationException> {
            runAgentLoop(
                prompts = listOf(UserMessage(text = "go").toAgentMessage()),
                context = AgentContext(messages = mutableListOf(), tools = listOf(tool)),
                config = config,
                streamFn = streamFn,
                emit = {},
            )
        }
    }

    @Test
    fun earlyTurnOneCancellationEmitsBalancedTurnEndAndReplayHookWorks() = runTest {
        val started = CompletableDeferred<Unit>()
        val events = mutableListOf<AgentEvent>()

        val streamFn: StreamFn = { _, _, _ ->
            started.complete(Unit)
            CompletableDeferred<Nothing>().await()
        }
        val job = launch {
            runAgentLoop(
                prompts = listOf(UserMessage(text = "hello").toAgentMessage()),
                context = AgentContext(messages = mutableListOf(), tools = emptyList()),
                config = AgentLoopConfig(model = testModel),
                streamFn = streamFn,
                emit = { events += it },
            )
        }
        started.await()
        job.cancel(CancellationException("user cancelled"))
        job.join()

        val turnStarts = events.count { it is AgentEvent.TurnStart }
        val turnEnds = events.count { it is AgentEvent.TurnEnd }
        assertEquals(turnStarts, turnEnds, "TurnStart ($turnStarts) and TurnEnd ($turnEnds) must be balanced on early cancel")

        var replayed = false
        val replayableTool = object : AgentTool {
            override val name = "replay_test"
            override val label = "replay_test"
            override val description = "test"
            override val parameters: JsonObject = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("ok")))

            override fun replay(params: JsonObject, result: AgentToolResult): AgentToolResult {
                replayed = true
                return result
            }
        }
        replayableTool.replay(buildJsonObject {}, AgentToolResult(content = listOf(TextContent("ok"))))
        assertTrue(replayed)
    }
}
