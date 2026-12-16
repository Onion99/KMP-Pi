package dev.pi.agent

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.getCurrentTools
import dev.pi.schema.schemaInteger
import dev.pi.schema.schemaObject
import dev.pi.schema.schemaString
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentLoopTest {
    private val fauxModel = Model(
        id = "faux-1",
        name = "Faux",
        api = KnownApi.FAUX,
        provider = KnownProvider.FAUX,
        baseUrl = "faux://local",
    )

    @Test
    fun runsMultiTurnToolCallingWithCoercionAndHooks() = runTest {
        var turn = 0
        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            turn++
            if (turn == 1) {
                AssistantMessage(
                    content = listOf(
                        TextContent("Calling add"),
                        ToolCall(
                            id = "tc_1",
                            name = "add",
                            arguments = buildJsonObject {
                                put("a", "2") // coerced to integer 2!
                                put("b", 3)
                            },
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                val lastToolText = (ctx.messages.last() as dev.pi.ai.model.ToolResultMessage)
                    .content.filterIsInstance<TextContent>().joinToString("") { it.text }
                AssistantMessage(
                    content = listOf(TextContent("Answer is $lastToolText")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val addTool = object : AgentTool {
            override val name = "add"
            override val description = "Add two ints"
            override val parameters = schemaObject {
                required("a", schemaInteger())
                required("b", schemaInteger())
            }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                val sum = params["a"]!!.jsonPrimitive.int + params["b"]!!.jsonPrimitive.int
                return AgentToolResult(content = listOf(TextContent("$sum")))
            }
        }

        val events = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(
                    systemPrompt = "Math helper",
                    model = fauxModel,
                    tools = listOf(addTool),
                ),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                afterToolCall = { ctx ->
                    val orig = ctx.result.content.filterIsInstance<TextContent>().first().text
                    AfterToolCallResult(content = listOf(TextContent("$orig (verified)")))
                },
            ),
        )
        agent.subscribe { events += it }

        agent.prompt("What is 2 + 3?")

        assertFalse(agent.state.isStreaming)
        assertEquals(2, turn)
        val lastAssistant = agent.messages.last().asAssistantOrNull()!!
        assertEquals("Answer is 5 (verified)", lastAssistant.textContent())
        assertTrue(events.any { it is AgentEvent.ToolExecutionStart && it.toolCallId == "tc_1" })
        assertTrue(events.any { it is AgentEvent.ToolExecutionEnd && it.toolCallId == "tc_1" && !it.isError })
    }

    @Test
    fun parallelToolsEmitEndInCompletionOrderAndResultsInSourceOrder() = runTest {
        var turn = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            turn++
            if (turn == 1) {
                AssistantMessage(
                    content = listOf(
                        ToolCall("tc_slow", "echo", buildJsonObject { put("label", "slow"); put("ms", 80) }),
                        ToolCall("tc_fast", "echo", buildJsonObject { put("label", "fast"); put("ms", 10) }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                AssistantMessage(
                    content = listOf(TextContent("done")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val echoTool = object : AgentTool {
            override val name = "echo"
            override val description = "Delayed echo"
            override val parameters = schemaObject {
                required("label", schemaString())
                required("ms", schemaInteger())
            }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                delay(params["ms"]!!.jsonPrimitive.int.toLong())
                return AgentToolResult(content = listOf(TextContent(params["label"]!!.jsonPrimitive.content)))
            }
        }

        val endOrder = mutableListOf<String>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel, tools = listOf(echoTool)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                toolExecution = ToolExecutionMode.PARALLEL,
            ),
        )
        agent.subscribe { ev ->
            if (ev is AgentEvent.ToolExecutionEnd) endOrder += ev.toolCallId
        }

        agent.prompt("Run both")

        assertEquals(listOf("tc_fast", "tc_slow"), endOrder)
        val resultIds = agent.messages.mapNotNull { it.asToolResultOrNull()?.toolCallId }
        assertEquals(listOf("tc_slow", "tc_fast"), resultIds)
    }

    @Test
    fun truncatedLengthStopFailsToolCallsWithoutExecutingThem() = runTest {
        var executed = false
        var turn = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            turn++
            if (turn == 1) {
                AssistantMessage(
                    content = listOf(ToolCall("tc_trunc", "danger", buildJsonObject { put("x", "partial") })),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.LENGTH,
                )
            } else {
                AssistantMessage(
                    content = listOf(TextContent("Retried cleanly")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val dangerTool = object : AgentTool {
            override val name = "danger"
            override val description = "Should not run on length stop"
            override val parameters = schemaObject { required("x", schemaString()) }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                executed = true
                return AgentToolResult(content = listOf(TextContent("ran")))
            }
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel, tools = listOf(dangerTool)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )
        agent.prompt("Go")

        assertFalse(executed)
        val toolResult = agent.messages.firstNotNullOf { it.asToolResultOrNull() }
        assertTrue(toolResult.isError)
        assertTrue((toolResult.content.first() as TextContent).text.contains("output token limit"))
    }

    @Test
    fun supportsSteeringFollowUpQueuesAndDynamicToolDeclaration() = runTest {
        val seenToolNamesPerTurn = mutableListOf<List<String>>()
        var turn = 0
        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            turn++
            seenToolNamesPerTurn += getCurrentTools(ctx.messages).map { it.name }
            AssistantMessage(
                content = listOf(TextContent("Turn $turn")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }

        val toolA = object : AgentTool {
            override val name = "alpha"
            override val description = "A"
            override val parameters = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("a")))
        }
        val toolB = object : AgentTool {
            override val name = "beta"
            override val description = "B"
            override val parameters = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("b")))
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(systemPrompt = "Sys", model = fauxModel, tools = listOf(toolA)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )
        // Queue a follow-up before prompt starts; it runs after turn 1 completes
        agent.followUp(UserMessage("Follow up!").toAgentMessage())
        agent.prompt("Hello")
        assertEquals(2, turn)
        assertEquals(listOf(listOf("alpha"), listOf("alpha")), seenToolNamesPerTurn)

        // Now change tool set dynamically and send a new prompt; loop should declare toolsAdded/toolsRemoved
        agent.tools = listOf(toolB)
        agent.prompt("Second prompt")
        assertEquals(3, turn)
        assertEquals(listOf("beta"), seenToolNamesPerTurn[2])
    }

    @Test
    fun beforeToolCallBlockWithTerminateEndsBatchEarly() = runTest {
        var calls = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            calls++
            AssistantMessage(
                content = listOf(ToolCall("tc_blk", "op", JsonObject(emptyMap()))),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            )
        }
        val opTool = object : AgentTool {
            override val name = "op"
            override val description = "Op"
            override val parameters = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("ok")))
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel, tools = listOf(opTool)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                beforeToolCall = { BeforeToolCallResult(block = true, reason = "Denied by policy", terminate = true) },
            ),
        )
        agent.prompt("Do op")

        assertEquals(1, calls) // Terminated early without calling model again
        val tr = agent.messages.firstNotNullOf { it.asToolResultOrNull() }
        assertTrue(tr.isError)
        assertEquals("Denied by policy", (tr.content.first() as TextContent).text)
    }
}
