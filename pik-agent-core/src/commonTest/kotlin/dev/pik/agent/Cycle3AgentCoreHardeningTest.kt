package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Cycle3AgentCoreHardeningTest {

    private val testModel = Model(
        id = "test-model",
        name = "Test",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://example.test",
    )

    @Test
    fun messageHistoryIteratorsAndListIteratorsMatchReferenceAcrossBoundaries() {
        val initial = (0 until 7).map { UserMessage("init-$it").toAgentMessage() }
        val expected = initial.toMutableList()
        val history = MessageHistory(initial)

        // Check empty / base-only snapshot first
        assertEquals(expected, history.snapshot.toMutableList())

        // Append across exact 32, 64, 96, 128, 137 boundaries
        val checkpoints = mutableListOf<Pair<List<AgentMessage>, List<AgentMessage>>>()
        for (i in 0 until 260) {
            val msg = UserMessage("msg-$i").toAgentMessage()
            history.add(msg)
            expected.add(msg)
            if (i in listOf(0, 31, 32, 63, 64, 95, 127, 128, 259)) {
                checkpoints += expected.toList() to history.snapshot
            }
        }

        for ((ref, snap) in checkpoints) {
            assertEquals(ref.size, snap.size)
            assertEquals(ref, snap.toMutableList())

            // Forward Iterator
            val fwd = mutableListOf<AgentMessage>()
            for (m in snap) fwd += m
            assertEquals(ref, fwd)

            // Reverse ListIterator from end
            val rev = mutableListOf<AgentMessage>()
            val liEnd = snap.listIterator(snap.size)
            assertFalse(liEnd.hasNext())
            while (liEnd.hasPrevious()) rev += liEnd.previous()
            assertEquals(ref.asReversed(), rev)

            // Midpoint ping-pong ListIterator
            val mid = snap.size / 2
            val liMid = snap.listIterator(mid)
            assertEquals(mid, liMid.nextIndex())
            assertEquals(mid - 1, liMid.previousIndex())
            if (liMid.hasNext()) {
                val n = liMid.next()
                assertEquals(ref[mid], n)
                assertEquals(n, liMid.previous())
            }
        }
    }

    @Test
    fun agentLoopAbortPreservesThrottledStreamDeltasViaLatestPartial() = runTest {
        val streamStarted = CompletableDeferred<Unit>()
        val neverFinishes = CompletableDeferred<Unit>()
        val events = mutableListOf<AgentEvent>()

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = testModel),
                streamFn = { model, _, _ ->
                    val stream = AssistantMessageEventStream()
                    // Simulate throttled streaming: Delta events reuse the stale snapshot while carrying incremental deltas
                    val stale = AssistantMessage(
                        content = listOf(ThinkingContent(""), TextContent("")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.STOP,
                    )
                    stream.push(AssistantMessageEvent.Start(stale))
                    stream.push(AssistantMessageEvent.ThinkingDelta(contentIndex = 0, delta = "deep thought", partial = stale))
                    stream.push(AssistantMessageEvent.TextDelta(contentIndex = 1, delta = "partial answer", partial = stale))
                    streamStarted.complete(Unit)
                    stream
                },
            ),
        )
        agent.subscribe { events += it }

        val job = launch {
            agent.prompt("hello")
            neverFinishes.complete(Unit)
        }
        streamStarted.await()
        // Give loop one tick to receive Start + throttled deltas
        delay(20L)
        agent.abort()
        job.join()

        val endEvent = events.filterIsInstance<AgentEvent.AgentEnd>().single()
        val assistant = endEvent.messages
            .filterIsInstance<AgentMessage.Llm>()
            .map { it.message }
            .filterIsInstance<AssistantMessage>()
            .single()
        assertEquals(StopReason.ABORTED, assistant.stopReason)
        assertEquals("partial answer", assistant.textContent())
        assertEquals("deep thought", assistant.thinkingContent())
    }

    @Test
    fun agentLoopCancellationDuringPrepareRequestEmitsBalancedLifecycleAndPreservesMessages() = runTest {
        val events = mutableListOf<AgentEvent>()
        var finishTurnCalled = false

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = testModel),
                prepareRequest = {
                    throw CancellationException("aborted during prepareRequest")
                },
                finishTurn = {
                    finishTurnCalled = true
                    null
                },
                streamFn = { _, _, _ -> error("streamFn should not be called") },
            ),
        )
        agent.subscribe { events += it }

        agent.prompt("first prompt")

        assertTrue(finishTurnCalled, "finishTurn must run even when cancelled during prepareRequest")
        val msgStarts = events.filterIsInstance<AgentEvent.MessageStart>()
        val msgEnds = events.filterIsInstance<AgentEvent.MessageEnd>()
        assertEquals(msgStarts.size, msgEnds.size, "Every MessageStart must have a matching MessageEnd")
        assertTrue(events.any { it is AgentEvent.TurnEnd })
        val agentEnd = events.filterIsInstance<AgentEvent.AgentEnd>().single()
        assertTrue(agentEnd.messages.isNotEmpty(), "AgentEnd must include prompt and aborted assistant message")
        val aborted = agentEnd.messages
            .filterIsInstance<AgentMessage.Llm>()
            .map { it.message }
            .filterIsInstance<AssistantMessage>()
            .single()
        assertEquals(StopReason.ABORTED, aborted.stopReason)
    }

    @Test
    fun agentLoopParallelToolCancellationCompletesCleanly() = runTest {
        val toolStarted = CompletableDeferred<Unit>()
        val events = mutableListOf<AgentEvent>()
        var turn = 0

        val slowTool = object : AgentTool {
            override val name = "slow"
            override val description = "Slow tool"
            override val parameters = buildJsonObject { }
            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ): AgentToolResult {
                toolStarted.complete(Unit)
                delay(60_000L)
                return AgentToolResult(content = listOf(TextContent("never")))
            }
        }
        val fastTool = object : AgentTool {
            override val name = "fast"
            override val description = "Fast tool"
            override val parameters = buildJsonObject { }
            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ): AgentToolResult = AgentToolResult(content = listOf(TextContent("fast-ok")))
        }

        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = testModel, tools = listOf(slowTool, fastTool)),
                toolExecution = ToolExecutionMode.PARALLEL,
                streamFn = { model, _, _ ->
                    turn++
                    val stream = AssistantMessageEventStream()
                    val msg = AssistantMessage(
                        content = listOf(
                            ToolCall(id = "tc-1", name = "fast", arguments = buildJsonObject {}),
                            ToolCall(id = "tc-2", name = "slow", arguments = buildJsonObject {}),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.TOOL_USE,
                    )
                    stream.push(AssistantMessageEvent.Start(msg))
                    stream.push(AssistantMessageEvent.Done(StopReason.TOOL_USE, msg))
                    stream.end(msg)
                    stream
                },
            ),
        )
        agent.subscribe { events += it }

        val job = launch { agent.prompt("run both") }
        toolStarted.await()
        agent.abort()
        job.join()

        assertTrue(events.any { it is AgentEvent.AgentEnd })
        val endEvt = assertIs<AgentEvent.AgentEnd>(events.last())
        assertTrue(endEvt.messages.isNotEmpty())
        assertEquals(1, turn)
    }

    @Test
    fun agentLoopCancellationDuringFinishTurnPreservesMessagesAndEmitsBalancedEnd() = runTest {
        val events = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = testModel),
                finishTurn = {
                    throw CancellationException("aborted during finishTurn")
                },
                streamFn = { model, _, _ ->
                    val stream = AssistantMessageEventStream()
                    val msg = AssistantMessage(
                        content = listOf(TextContent("completed reply")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.STOP,
                    )
                    stream.push(AssistantMessageEvent.Start(msg))
                    stream.push(AssistantMessageEvent.Done(StopReason.STOP, msg))
                    stream.end(msg)
                    stream
                },
            ),
        )
        agent.subscribe { events += it }

        agent.prompt("hello")

        val turnEnds = events.filterIsInstance<AgentEvent.TurnEnd>()
        val agentEnds = events.filterIsInstance<AgentEvent.AgentEnd>()
        assertEquals(1, turnEnds.size, "Expected exactly one TurnEnd")
        assertEquals(1, agentEnds.size, "Expected exactly one AgentEnd")
        val assistant = agentEnds.single().messages
            .filterIsInstance<AgentMessage.Llm>()
            .map { it.message }
            .filterIsInstance<AssistantMessage>()
            .single()
        assertEquals("completed reply", assistant.textContent())
        assertEquals(StopReason.STOP, assistant.stopReason)
    }
}
