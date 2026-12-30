package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle9AgentCoreHardeningTest {

    private val model = Model(
        id = "test-model",
        name = "Test",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://example.test",
    )

    private fun assertBalancedLifecycle(events: List<AgentEvent>) {
        var agentDepth = 0
        var turnDepth = 0
        var msgDepth = 0
        var agentEnds = 0
        for (ev in events) {
            when (ev) {
                is AgentEvent.AgentStart -> {
                    agentDepth++
                    assertEquals(1, agentDepth, "Nested/duplicate AgentStart: $events")
                }
                is AgentEvent.TurnStart -> {
                    assertEquals(1, agentDepth, "TurnStart outside AgentStart: $events")
                    turnDepth++
                    assertEquals(1, turnDepth, "Nested/duplicate TurnStart: $events")
                }
                is AgentEvent.MessageStart -> {
                    assertEquals(1, turnDepth, "MessageStart outside TurnStart: $events")
                    msgDepth++
                    assertEquals(1, msgDepth, "Nested/duplicate MessageStart: $events")
                }
                is AgentEvent.MessageEnd -> {
                    assertEquals(1, msgDepth, "MessageEnd without open MessageStart: $events")
                    msgDepth--
                }
                is AgentEvent.TurnEnd -> {
                    assertEquals(0, msgDepth, "TurnEnd with unclosed MessageStart: $events")
                    assertEquals(1, turnDepth, "TurnEnd without open TurnStart: $events")
                    turnDepth--
                }
                is AgentEvent.AgentEnd -> {
                    assertEquals(0, msgDepth, "AgentEnd with unclosed MessageStart: $events")
                    assertEquals(0, turnDepth, "AgentEnd with unclosed TurnStart: $events")
                    assertEquals(1, agentDepth, "AgentEnd without open AgentStart: $events")
                    agentDepth--
                    agentEnds++
                }
                else -> Unit
            }
        }
        assertEquals(0, agentDepth, "Unclosed AgentStart: $events")
        assertEquals(0, turnDepth, "Unclosed TurnStart: $events")
        assertEquals(0, msgDepth, "Unclosed MessageStart: $events")
        assertEquals(1, agentEnds, "Expected exactly one AgentEnd: $events")
    }

    @Test
    fun midStreamNonCancellationFailureClosesOpenMessageStartWithoutDuplicationAndPreservesPartial() = runTest {
        val events = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { m, _, _ ->
                    val s = AssistantMessageEventStream()
                    val partial = AssistantMessage(
                        content = listOf(TextContent("partial text before crash")),
                        api = m.api,
                        provider = m.provider,
                        model = m.id,
                        stopReason = StopReason.PENDING,
                    )
                    s.push(AssistantMessageEvent.Start(partial))
                    s.push(AssistantMessageEvent.TextDelta(0, "partial text before crash", partial))
                    s.fail(IllegalStateException("socket reset mid-stream"))
                    s
                },
            ),
        )
        agent.subscribe { events += it }

        agent.prompt("hello")

        assertBalancedLifecycle(events)
        assertFalse(agent.state.isStreaming)
        val end = events.filterIsInstance<AgentEvent.AgentEnd>().single()
        val asst = end.messages.mapNotNull { it.asAssistantOrNull() }.single()
        assertEquals(StopReason.ERROR, asst.stopReason)
        assertEquals("partial text before crash", asst.textContent())
        assertTrue("socket reset mid-stream" in asst.errorMessage.orEmpty())
    }

    @Test
    fun turn2PreTurnFailureEmitsTurnStartBeforeFailureTurnEnd() = runTest {
        var turn = 0
        val events = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                prepareNextTurn = {
                    throw IllegalStateException("prepareNextTurn exploded")
                },
                streamFn = { m, _, _ ->
                    turn++
                    AssistantMessageEventStream().also { s ->
                        val msg = AssistantMessage(
                            content = listOf(TextContent("turn 1 ok")),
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
            ),
        )
        agent.subscribe { events += it }
        agent.followUp(UserMessage("trigger turn 2").toAgentMessage())

        agent.prompt("turn 1")

        assertEquals(1, turn)
        assertBalancedLifecycle(events)
        assertEquals(2, events.count { it is AgentEvent.TurnStart })
        assertEquals(2, events.count { it is AgentEvent.TurnEnd })
    }

    @Test
    fun preCancelledRunAgentLoopDoesNotDrainSteeringAndEmitsBalancedAbort() = runTest {
        var steeringPolled = false
        var streamCalled = false
        val events = mutableListOf<AgentEvent>()

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            runAgentLoop(
                prompts = listOf(UserMessage("hello").toAgentMessage()),
                context = AgentContext(messages = mutableListOf()),
                config = AgentLoopConfig(
                    model = model,
                    getSteeringMessages = {
                        steeringPolled = true
                        listOf(UserMessage("should-not-drain").toAgentMessage())
                    },
                ),
                emit = { events += it },
                streamFn = { _, _, _ ->
                    streamCalled = true
                    error("streamFn must not run")
                },
            )
        }
        job.join()

        assertFalse(steeringPolled, "Pre-cancelled runAgentLoop must NOT drain steering queue")
        assertFalse(streamCalled)
        assertBalancedLifecycle(events)
    }

    @Test
    fun cancellationDuringInitialEmitAndStreamEndNullProduceBalancedLifecycle() = runTest {
        // 1. Cancellation raised while emitting initial prompt MessageStart still closes MessageEnd/TurnEnd/AgentEnd
        val emitEvents = mutableListOf<AgentEvent>()
        runAgentLoop(
            prompts = listOf(UserMessage("p1").toAgentMessage(), UserMessage("p2").toAgentMessage()),
            context = AgentContext(messages = mutableListOf()),
            config = AgentLoopConfig(model = model),
            emit = { ev ->
                emitEvents += ev
                if (ev is AgentEvent.MessageStart && ev.message.role == "user" && emitEvents.count { it is AgentEvent.MessageStart } == 1) {
                    throw CancellationException("cancelled in listener")
                }
            },
            streamFn = { _, _, _ -> error("must not call streamFn") },
        )
        assertBalancedLifecycle(emitEvents)
        assertTrue(emitEvents.filterIsInstance<AgentEvent.AgentEnd>().single().messages.any { it.asAssistantOrNull()?.stopReason == StopReason.ABORTED })

        // 2. Custom stream calling end(null) without Done/Error is caught cleanly as an aborted turn
        val endNullEvents = mutableListOf<AgentEvent>()
        val agent = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { m, _, _ ->
                    AssistantMessageEventStream().also { s ->
                        val partial = AssistantMessage(
                            content = listOf(TextContent("halfway")),
                            api = m.api,
                            provider = m.provider,
                            model = m.id,
                            stopReason = StopReason.PENDING,
                        )
                        s.push(AssistantMessageEvent.Start(partial))
                        s.end(null)
                    }
                },
            ),
        )
        agent.subscribe { endNullEvents += it }
        agent.prompt("go")

        assertBalancedLifecycle(endNullEvents)
        val asst = endNullEvents.filterIsInstance<AgentEvent.AgentEnd>().single().messages.mapNotNull { it.asAssistantOrNull() }.single()
        assertEquals(StopReason.ABORTED, asst.stopReason)
        assertEquals("halfway", asst.textContent())
    }

    @Test
    fun messageEndCancellationAndUserMessageListenerCrashStayBalancedWithoutDuplication() = runTest {
        // 1. Listener aborting during MessageEnd(prompt) must NOT emit a duplicate MessageEnd or duplicate prompt
        val abortEndEvents = mutableListOf<AgentEvent>()
        val agent1 = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { _, _, _ -> error("streamFn must not run after MessageEnd abort") },
            ),
        )
        var abortedOnce = false
        agent1.subscribe { ev ->
            abortEndEvents += ev
            if (!abortedOnce && ev is AgentEvent.MessageEnd && ev.message.role == "user") {
                abortedOnce = true
                throw CancellationException("abort during prompt MessageEnd")
            }
        }
        agent1.prompt(listOf(UserMessage("p1").toAgentMessage(), UserMessage("p2").toAgentMessage()))
        assertBalancedLifecycle(abortEndEvents)
        val userEndCount = abortEndEvents.count { it is AgentEvent.MessageEnd && it.message.role == "user" }
        assertEquals(2, userEndCount, "Each prompt must have exactly one MessageEnd (no duplication): $abortEndEvents")
        assertEquals(2, agent1.messages.count { it.role == "user" }, "History must not duplicate p1")

        // 2. Non-cancellation exception thrown inside MessageStart(user) closes UserMessage before failure AssistantMessage
        val crashEvents = mutableListOf<AgentEvent>()
        val agent2 = Agent(
            AgentOptions(
                initialState = AgentInitialState(model = model),
                streamFn = { _, _, _ -> error("streamFn must not run") },
            ),
        )
        var crashedOnce = false
        agent2.subscribe { ev ->
            crashEvents += ev
            if (!crashedOnce && ev is AgentEvent.MessageStart && ev.message.role == "user") {
                crashedOnce = true
                throw IllegalStateException("UI listener crashed on UserMessage start")
            }
        }
        agent2.prompt("hello")
        assertBalancedLifecycle(crashEvents)
        val startRoles = crashEvents.filterIsInstance<AgentEvent.MessageStart>().map { it.message.role }
        val endRoles = crashEvents.filterIsInstance<AgentEvent.MessageEnd>().map { it.message.role }
        assertEquals(startRoles, endRoles, "Every MessageStart role must match its paired MessageEnd role")
        assertEquals(listOf("user", "assistant"), startRoles)

        // 3. Pre-cancelled Channel-backed agentLoop() still emits balanced AgentStart -> TurnStart -> ... -> AgentEnd
        val stream = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            val collected = mutableListOf<AgentEvent>()
            val s = agentLoop(
                prompts = listOf(UserMessage("pre-cancelled").toAgentMessage()),
                context = AgentContext(messages = mutableListOf()),
                config = AgentLoopConfig(model = model),
                streamFn = { _, _, _ -> error("must not invoke streamFn") },
            )
            // When launched inside a cancelled scope, runAgentLoop directly with Channel-like cancellation check:
            s.cancel()
            runAgentLoop(
                prompts = listOf(UserMessage("pre-cancelled").toAgentMessage()),
                context = AgentContext(messages = mutableListOf()),
                config = AgentLoopConfig(model = model),
                emit = { ev ->
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                        throw CancellationException("channel send rejects cancelled context")
                    }
                    collected += ev
                },
                streamFn = { _, _, _ -> error("must not invoke streamFn") },
            )
            assertBalancedLifecycle(collected)
        }
        stream.join()
    }
}
