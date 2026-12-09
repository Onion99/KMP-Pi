package pi.agent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import pi.ai.Message

class AgentRunJournalTest {
    @Test
    fun lifecycleHooksWrapMessagesAndAFailedTerminalHookStillPublishesOneRunEnd() = runTest {
        val calls = mutableListOf<String>()
        var recorded: RunResult? = null
        val journal = object : AgentRunJournal {
            override suspend fun started(runId: Long) {
                calls.add("start-$runId")
            }

            override suspend fun append(message: Message) {
                calls.add(message.role.name)
            }

            override suspend fun finished(result: RunResult) {
                calls.add("end")
                recorded = result
                error("Terminal persistence failed")
            }
        }
        val runner = AgentRunner(this, ScriptedProvider { finalAnswer("Done") }, testModel)
        val run = runner.prompt(Message.User("Start"), journal).accepted()
        val result = run.awaitResult()
        assertEquals(listOf("start-1", "USER", "ASSISTANT", "end"), calls)
        assertEquals(RunStopReason.Completed, recorded?.reason)
        assertIs<RunStopReason.InternalError>(result.reason)
        assertEquals(recorded?.messages, result.messages)
        assertNull(runner.activeRunId())
        assertEquals(listOf(result), run.events.toList().filterIsInstance<AgentEvent.RunEnded>().map { it.result })
    }

    @Test
    fun failedStartOrAppendSkipsTheTerminalHookAndPreventsModelWork() = runTest {
        for (failStart in listOf(false, true)) {
            var started = false
            var finished = false
            val provider = ScriptedProvider { error("A failed journal must prevent model work") }
            val journal = object : AgentRunJournal {
                override suspend fun started(runId: Long) {
                    started = true
                    if (failStart) error("Start failed")
                }

                override suspend fun append(message: Message) {
                    error("Append failed")
                }

                override suspend fun finished(result: RunResult) {
                    finished = true
                }
            }
            val runner = AgentRunner(this, provider, testModel)
            val result = runner.prompt(Message.User("Start"), journal).accepted().awaitResult()
            assertIs<RunStopReason.InternalError>(result.reason)
            assertTrue(started)
            assertEquals(false, finished)
            assertTrue(provider.requests.isEmpty())
        }
    }
}
