package dev.pik.agent

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.getCurrentTools
import dev.pik.schema.schemaInteger
import dev.pik.schema.schemaObject
import dev.pik.schema.schemaString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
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
                val lastToolText = (ctx.messages.last() as dev.pik.ai.model.ToolResultMessage)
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

    @Test
    fun messageUpdateReusesCachedSnapshotReferences() = runTest {
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(systemPrompt = "Keep refs", model = fauxModel),
                streamFn = { model, _, _ ->
                    val stream = dev.pik.ai.stream.AssistantMessageEventStream()
                    val chunks = listOf("Hello ", "streaming ", "world ", "with ", "chunks!")
                    var acc = ""
                    val base = AssistantMessage(
                        content = listOf(TextContent("")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.STOP,
                    )
                    stream.push(dev.pik.ai.stream.AssistantMessageEvent.Start(base))
                    for (c in chunks) {
                        acc += c
                        val partial = base.copy(content = listOf(TextContent(acc)))
                        stream.push(dev.pik.ai.stream.AssistantMessageEvent.TextDelta(0, c, partial))
                    }
                    val finalMsg = base.copy(content = listOf(TextContent(acc)))
                    stream.push(dev.pik.ai.stream.AssistantMessageEvent.Done(StopReason.STOP, finalMsg))
                    stream
                },
            ),
        )
        var initialMessagesRef: List<AgentMessage>? = null
        var initialToolsRef: List<AgentTool>? = null
        var updateCount = 0
        agent.subscribe { ev ->
            if (ev is AgentEvent.MessageUpdate) {
                updateCount++
                val snap = agent.state
                if (initialMessagesRef == null) {
                    initialMessagesRef = snap.messages
                    initialToolsRef = snap.tools
                } else {
                    assertSame(initialMessagesRef, snap.messages)
                    assertSame(initialToolsRef, snap.tools)
                }
            }
        }

        agent.prompt("Stream please")
        assertTrue(updateCount >= 3, "Expected multiple MessageUpdate events, got $updateCount")
    }

    @Test
    fun mixedParallelAndSequentialToolsRespectSequentialBarriers() = runTest {
        var turn = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            turn++
            if (turn == 1) {
                AssistantMessage(
                    content = listOf(
                        ToolCall("p1", "par", buildJsonObject { put("id", "p1"); put("ms", 60) }),
                        ToolCall("p2", "par", buildJsonObject { put("id", "p2"); put("ms", 10) }),
                        ToolCall("s1", "seq", buildJsonObject { put("id", "s1"); put("ms", 20) }),
                        ToolCall("p3", "par", buildJsonObject { put("id", "p3"); put("ms", 50) }),
                        ToolCall("p4", "par", buildJsonObject { put("id", "p4"); put("ms", 10) }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                AssistantMessage(
                    content = listOf(TextContent("all done")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val timeline = mutableListOf<String>()
        val parTool = object : AgentTool {
            override val name = "par"
            override val description = "Parallel tool"
            override val executionMode = ToolExecutionMode.PARALLEL
            override val parameters = schemaObject {
                required("id", schemaString())
                required("ms", schemaInteger())
            }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                val id = params["id"]!!.jsonPrimitive.content
                timeline += "start:$id"
                delay(params["ms"]!!.jsonPrimitive.int.toLong())
                timeline += "end:$id"
                return AgentToolResult(content = listOf(TextContent(id)))
            }
        }
        val seqTool = object : AgentTool {
            override val name = "seq"
            override val description = "Sequential barrier tool"
            override val executionMode = ToolExecutionMode.SEQUENTIAL
            override val parameters = schemaObject {
                required("id", schemaString())
                required("ms", schemaInteger())
            }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                val id = params["id"]!!.jsonPrimitive.content
                timeline += "start:$id"
                delay(params["ms"]!!.jsonPrimitive.int.toLong())
                timeline += "end:$id"
                return AgentToolResult(content = listOf(TextContent(id)))
            }
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel, tools = listOf(parTool, seqTool)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                toolExecution = ToolExecutionMode.PARALLEL,
            ),
        )
        agent.prompt("Run mixed batch")

        assertEquals(listOf("p1", "p2", "s1", "p3", "p4"), agent.messages.mapNotNull { it.asToolResultOrNull()?.toolCallId })
        assertTrue(timeline.indexOf("end:p2") < timeline.indexOf("end:p1"), "p2 should finish before p1: $timeline")
        assertTrue(timeline.indexOf("end:p1") < timeline.indexOf("start:s1"), "p1 must finish before s1 barrier: $timeline")
        assertTrue(timeline.indexOf("end:s1") < timeline.indexOf("start:p3"), "s1 barrier must finish before p3: $timeline")
        assertTrue(timeline.indexOf("end:s1") < timeline.indexOf("start:p4"), "s1 barrier must finish before p4: $timeline")
        assertTrue(timeline.indexOf("end:p4") < timeline.indexOf("end:p3"), "p4 should finish before p3: $timeline")
    }

    @Test
    fun abortDuringParallelToolExecutionStopsLoopWithoutOrphanedToolCalls() = runTest {
        var llmTurns = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            llmTurns++
            AssistantMessage(
                content = listOf(
                    ToolCall("tc_a", "slow", buildJsonObject { put("id", "a") }),
                    ToolCall("tc_b", "slow", buildJsonObject { put("id", "b") }),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            )
        }
        val toolStarted = CompletableDeferred<Unit>()
        val slowTool = object : AgentTool {
            override val name = "slow"
            override val description = "Suspends until aborted"
            override val parameters = schemaObject { required("id", schemaString()) }
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                toolStarted.complete(Unit)
                delay(60_000)
                return AgentToolResult(content = listOf(TextContent("should not finish")))
            }
        }

        val events = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel, tools = listOf(slowTool)),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                toolExecution = ToolExecutionMode.PARALLEL,
            ),
        )
        agent.subscribe { events += it }

        val runJob = launch { agent.prompt("Start slow tools") }
        toolStarted.await()
        agent.abort()
        runJob.join()

        assertEquals(1, llmTurns, "Abort during tool execution must not start another LLM turn")
        assertFalse(agent.state.isStreaming)
        assertTrue(agent.state.pendingToolCalls.isEmpty())
        val toolResults = agent.messages.mapNotNull { it.asToolResultOrNull() }
        assertEquals(listOf("tc_a", "tc_b"), toolResults.map { it.toolCallId })
        assertTrue(toolResults.all { it.isError })
        assertTrue(events.any { it is AgentEvent.AgentEnd })
    }

    @Test
    fun agentLoopStreamFailsCleanlyOnExceptionWithoutHanging() = runTest {
        val stream = agentLoop(
            prompts = listOf(UserMessage("boom").toAgentMessage()),
            context = AgentContext(messages = mutableListOf()),
            config = AgentLoopConfig(model = fauxModel),
            streamFn = { _, _, _ -> throw IllegalStateException("stream exploded") },
        )
        val err = assertFailsWith<IllegalStateException> {
            stream.result()
        }
        assertEquals("stream exploded", err.message)
    }

    @Test
    fun wave0ConcurrentPromptIsAtomicallyRejectedWhileQueuesStayThreadSafe() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = fauxModel),
                streamFn = { model, _, _ ->
                    val s = dev.pik.ai.stream.AssistantMessageEventStream()
                    launch {
                        started.complete(Unit)
                        release.await()
                        val msg = AssistantMessage(
                            content = listOf(TextContent("first done")),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            stopReason = StopReason.STOP,
                        )
                        s.push(dev.pik.ai.stream.AssistantMessageEvent.Start(msg))
                        s.push(dev.pik.ai.stream.AssistantMessageEvent.Done(StopReason.STOP, msg))
                        s.end(msg)
                    }
                    s
                },
            ),
        )

        val job1 = launch { agent.prompt("run 1") }
        started.await()
        assertFailsWith<IllegalStateException> {
            agent.prompt("run 2 overlapping")
        }
        agent.steer(UserMessage("steer msg").toAgentMessage())
        agent.followUp(UserMessage("followup msg").toAgentMessage())
        assertEquals(2, agent.pendingQueueCount())
        release.complete(Unit)
        job1.join()
        assertFalse(agent.state.isStreaming)
        assertEquals(0, agent.pendingQueueCount())
    }
}
