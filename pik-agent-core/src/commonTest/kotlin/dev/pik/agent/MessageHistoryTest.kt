package dev.pik.agent

import dev.pik.ai.model.UserMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MessageHistoryTest {
    @Test
    fun oldSnapshotsRemainIndependentAcrossBlockBoundariesAndResets() {
        val source = MutableList(13) { UserMessage("initial-$it").toAgentMessage() }
        val expected = source.toMutableList()
        val agent = Agent(AgentOptions(streamFn = { _, _, _ -> error("unexpected provider") }))
        agent.messages = source
        source.clear()
        val retained = mutableListOf(agent.messages)
        repeat(4097) { i ->
            val msg = UserMessage("added-$i").toAgentMessage()
            agent.appendMessage(msg)
            expected.add(msg)
            if (i % 127 == 0 || i in 30..33) retained.add(agent.state.messages)
        }
        for (snapshot in retained) {
            assertTrue(isMessageHistoryExtension(snapshot, agent.messages))
            assertEquals(expected.take(snapshot.size), snapshot)
            assertFailsWith<IndexOutOfBoundsException> { snapshot[snapshot.size] }
        }
        for (i in expected.indices) assertSame(expected[i], agent.messages[i])
        val full = agent.messages
        agent.messages = full
        assertFalse(isMessageHistoryExtension(full, agent.messages))
        agent.reset()
        assertEquals(expected, full)
        assertFalse(isMessageHistoryExtension(full, agent.messages))
    }
}
