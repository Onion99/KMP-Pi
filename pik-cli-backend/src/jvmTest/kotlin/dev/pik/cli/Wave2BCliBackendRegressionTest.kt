package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexExecJsonlParser
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.StdioLineProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave2BCliBackendRegressionTest {
    private val codexModel = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
    private val agyModel = Model("default", "Agy CLI", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)

    private class ScriptedProcess(private val lines: List<String>) : StdioLineProcess {
        private var idx = 0
        private val done = CompletableDeferred(0)
        override val isAlive: Boolean get() = idx < lines.size
        override val exitCode: Deferred<Int> = done
        override suspend fun readLine(): String? = if (idx < lines.size) lines[idx++] else null
        override suspend fun writeLine(line: String) {}
        override fun closeStdin() {}
        override fun stderrTail(): String = ""
        override suspend fun close(graceMs: Long, destroyGraceMs: Long) {}
    }

    @Test
    fun `codex raw cursor fallback after non-monotonic rewrite replaces output instead of duplicating`() = runBlocking {
        val toolUpdates = mutableListOf<String>()
        val asm = CliEventAssembler(
            model = codexModel,
            thinkingLevel = ThinkingLevel.MEDIUM,
            vendor = "codex",
            toolUpdateThrottleMs = 0L,
            emit = { ev ->
                if (ev is AgentEvent.ToolExecutionUpdate) {
                    val txt = ev.partialResult.content.filterIsInstance<TextContent>().joinToString("") { it.text }
                    toolUpdates += txt
                }
            },
        )
        asm.beginRun(listOf(UserMessage("hi").toAgentMessage()))
        val parser = CodexExecJsonlParser(asm)
        parser.feedLine("""{"type":"item.updated","item":{"id":"c1","type":"command_execution","command":"echo","aggregated_output":"hello world"}}""")
        // Non-monotonic rewrite: replaces earlier prefix completely instead of extending it
        parser.feedLine("""{"type":"item.updated","item":{"id":"c1","type":"command_execution","command":"echo","aggregated_output":"rewritten output"}}""")
        parser.feedLine("""{"type":"item.completed","item":{"id":"c1","type":"command_execution","command":"echo","aggregated_output":"rewritten output","exit_code":0,"status":"completed"}}""")
        asm.finishRun(StopReason.STOP)

        assertTrue(toolUpdates.size >= 2)
        assertEquals("hello world", toolUpdates[0])
        assertEquals("rewritten output", toolUpdates.last(), "Fallback after fast-path emission must replace instead of duplicating")
    }

    @Test
    fun `agy fast path preserves conversation_id and avoids duplicating output on non-monotonic rewrite`() = runBlocking {
        val frames = listOf(
            """{"event":"step_update","step_update":{"step_type":"tool","state":"RUNNING","tool_name":"bash","conversation_id":"conv-fast-42","tool_info":{"tool_call_id":"t1","output":"part1"}}}""",
            """{"event":"step_update","step_update":{"step_type":"tool","state":"RUNNING","tool_name":"bash","conversation_id":"conv-fast-42","tool_info":{"tool_call_id":"t1","output":"part1+part2"}}}""",
            """{"event":"step_update","step_update":{"step_type":"tool","state":"RUNNING","tool_name":"bash","conversation_id":"conv-fast-42","tool_info":{"tool_call_id":"t1","output":"fresh-output"}}}""",
            """{"event":"step_update","step_update":{"step_type":"tool","state":"DONE","tool_name":"bash","tool_info":{"tool_call_id":"t1"}}}""",
            """{"event":"result","result":{"status":"SUCCESS"}}""",
        )
        var finalToolOutput = ""
        val driver = AgyCliDriver(
            processPool = CliProcessPool(),
            processFactory = LineProcessFactory { ScriptedProcess(frames) },
            executableResolver = { cmd, _ -> cmd },
            platformSupported = { true },
        )
        val req = CliTurnRequest(
            cwd = "/repo",
            model = agyModel,
            thinkingLevel = ThinkingLevel.MEDIUM,
            initialPrompts = listOf(UserMessage("run").toAgentMessage()),
            promptText = "run",
            backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.STREAM_JSON),
        )
        val outcome = driver.executeTurn(
            req,
            emit = { ev ->
                if (ev is AgentEvent.ToolExecutionEnd) {
                    finalToolOutput = ev.result.content.filterIsInstance<TextContent>().joinToString("") { it.text }
                }
            },
            onLiveSteerSink = {},
        )
        assertEquals("conv-fast-42", outcome.remoteSessionId, "conversation_id from fast-path step_update must be retained")
        assertEquals("fresh-output", finalToolOutput, "Non-monotonic rewrite must replace output rather than concatenate")
    }
}
