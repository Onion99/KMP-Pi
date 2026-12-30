package dev.pik.cli

import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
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
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2 `:pik-cli-backend` optimizations (Axis A).
 * Run with `-Dpi.wave2.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2CliBackendBenchmarkTest {
    private data class WorkResult(val workCount: Long, val errors: Long, val checksum: Long)
    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val workCount: Long,
        val errors: Long,
        val checksum: Long,
    )

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun bench(name: String, label: String, warmup: Int = 1, runs: Int = 5, block: () -> WorkResult) {
        val tb = ManagementFactory.getThreadMXBean()
        if (tb.isThreadCpuTimeSupported && !tb.isThreadCpuTimeEnabled) runCatching { tb.isThreadCpuTimeEnabled = true }
        var bh = 0L
        repeat(warmup) { bh = bh * 31L + block().checksum }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()
            val r = block()
            val t1 = System.nanoTime()
            val cpu1 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + r.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = r.workCount,
                errors = r.errors,
                checksum = r.checksum,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val errs = samples.sumOf { it.errors }
        val gcs = samples.sumOf { it.gcCount }
        println(
            String.format(
                Locale.US,
                "W2_CLI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    private class ReplayLineProcess(private val lines: List<String>) : StdioLineProcess {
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
    fun runWave2CliBackendBenchmarks() {
        if (System.getenv("PIK_WAVE2_BENCH") != "true" && System.getProperty("pik.wave2.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"
        val codexModel = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val agyModel = Model("default", "Agy CLI", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)

        // 1. CodexExecJsonlParser cumulative command_execution aggregated_output (250 frames -> 250 KiB)
        val codexAggFrames = buildList<String>(252) {
            val sb = StringBuilder(260_000)
            val stepStr = "0123456789abcdef".repeat(64)
            for (i in 1..250) {
                sb.append(stepStr)
                add("""{"type":"item.updated","item":{"id":"cmd1","type":"command_execution","command":"build","aggregated_output":"${sb}"}}""")
            }
            add("""{"type":"item.completed","item":{"id":"cmd1","type":"command_execution","command":"build","status":"completed","exit_code":0,"aggregated_output":"${sb}"}}""")
        }
        bench("cli_w2_codex_exec_cumulative_agg_250", label) {
            var evCount = 0L
            var chk = 0L
            runBlocking {
                val asm = CliEventAssembler(model = codexModel, thinkingLevel = ThinkingLevel.MEDIUM, vendor = "codex", emit = { evCount++ })
                asm.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                val parser = CodexExecJsonlParser(asm)
                for (line in codexAggFrames) parser.feedLine(line)
                val msgs = asm.finishRun(StopReason.STOP)
                chk = msgs.size.toLong() * 1000L + evCount
            }
            WorkResult(workCount = codexAggFrames.size.toLong(), errors = 0L, checksum = chk)
        }

        // 2. CodexExecJsonlParser cumulative agent_message text (250 frames -> 250 KiB)
        val codexMsgFrames = buildList<String>(252) {
            val sb = StringBuilder(260_000)
            val stepStr = "hello world token stream 0123456789 ".repeat(28)
            for (i in 1..250) {
                sb.append(stepStr)
                add("""{"type":"item.updated","item":{"id":"msg1","type":"agent_message","text":"${sb}"}}""")
            }
            add("""{"type":"item.completed","item":{"id":"msg1","type":"agent_message","text":"${sb}"}}""")
        }
        bench("cli_w2_codex_exec_cumulative_msg_250", label) {
            var evCount = 0L
            var chk = 0L
            runBlocking {
                val asm = CliEventAssembler(model = codexModel, thinkingLevel = ThinkingLevel.MEDIUM, vendor = "codex", emit = { evCount++ })
                asm.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                val parser = CodexExecJsonlParser(asm)
                for (line in codexMsgFrames) parser.feedLine(line)
                val msgs = asm.finishRun(StopReason.STOP)
                chk = msgs.size.toLong() * 1000L + evCount
            }
            WorkResult(workCount = codexMsgFrames.size.toLong(), errors = 0L, checksum = chk)
        }

        // 3. AgyCliDriver stream-json cumulative tool output (250 frames -> 250 KiB)
        val agyFrames = buildList<String>(255) {
            add("""{"event":"init","conversation_id":"conv1","model":"gemini-2.5-pro"}""")
            val sb = StringBuilder(260_000)
            val stepStr = "0123456789abcdef".repeat(64)
            for (i in 1..250) {
                sb.append(stepStr)
                add("""{"event":"step_update","step_update":{"conversation_id":"conv1","step_type":"tool","state":"RUNNING","step_index":1,"tool_name":"bash","tool_info":{"tool_call_id":"tc1","name":"bash","parameters":{"command":"build"},"output":"${sb}"}}}""")
            }
            add("""{"event":"step_update","step_update":{"conversation_id":"conv1","step_type":"tool","state":"DONE","step_index":1,"tool_name":"bash","tool_info":{"tool_call_id":"tc1","name":"bash","parameters":{"command":"build"},"output":"${sb}"}}}""")
            add("""{"event":"result","result":{"status":"success"}}""")
        }
        val pool = CliProcessPool()
        val driver = AgyCliDriver(
            processPool = pool,
            processFactory = LineProcessFactory { ReplayLineProcess(agyFrames) },
            executableResolver = { cmd, _ -> cmd },
            platformSupported = { true },
        )
        val req = CliTurnRequest(
            cwd = "/repo",
            model = agyModel,
            thinkingLevel = ThinkingLevel.MEDIUM,
            initialPrompts = listOf(UserMessage("bench").toAgentMessage()),
            promptText = "bench",
            backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.STREAM_JSON),
        )
        bench("cli_w2_agy_stream_cumulative_tool_250", label) {
            var evCount = 0L
            var chk = 0L
            runBlocking {
                val outcome = driver.executeTurn(req, emit = { evCount++ }, onLiveSteerSink = {})
                chk = outcome.messages.size.toLong() * 1000L + evCount
            }
            WorkResult(workCount = agyFrames.size.toLong(), errors = 0L, checksum = chk)
        }
    }
}
