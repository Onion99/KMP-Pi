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
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.process.closeCliDebugLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2B `:pik-cli-backend` optimizations (Axis 1 + AsyncDebugLogManager).
 * Run with `-Dpi.wave2b.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2BCliBackendBenchmarkTest {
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
                "W2B_CLI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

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
    fun runWave2BCliBenchmarks() {
        if (System.getenv("PIK_WAVE2B_BENCH") != "true" && System.getProperty("pik.wave2b.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. CodexExecJsonlParser key-order adversarial: `aggregated_output` BEFORE `id` and `type` (250 frames -> ~30MB raw)
        run {
            val chunk = "log line 0123456789 abcdefghijklmnopqrstuvwxyz 0123456789\\n".repeat(16)
            val acc = StringBuilder(260 * chunk.length)
            val frames = ArrayList<String>(252)
            repeat(250) {
                acc.append(chunk)
                // `aggregated_output` comes BEFORE `id` and `type`!
                frames += """{"type":"item.updated","item":{"aggregated_output":"$acc","id":"cmd_rev_1","type":"command_execution","command":"./gradlew test"}}"""
            }
            frames += """{"type":"item.completed","item":{"aggregated_output":"$acc","id":"cmd_rev_1","type":"command_execution","command":"./gradlew test","exit_code":0,"status":"completed"}}"""

            bench("cli_w2b_codex_keyorder_agg_250", label, warmup = 1, runs = 5) {
                var evCount = 0L
                var chk = 0L
                runBlocking {
                    val asm = CliEventAssembler(model = codexModel, thinkingLevel = ThinkingLevel.MEDIUM, vendor = "codex", emit = { evCount++ })
                    asm.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                    val parser = CodexExecJsonlParser(asm)
                    for (line in frames) parser.feedLine(line)
                    val msgs = asm.finishRun(StopReason.STOP)
                    chk = msgs.size.toLong() * 1000L + evCount
                }
                WorkResult(frames.size.toLong(), 0L, chk)
            }
        }

        // 2. AgyCliDriver key-order adversarial: `output` BEFORE `tool_call_id` (250 frames -> ~30MB raw)
        run {
            val chunk = "agy tool output line 0123456789 abcdefghijklmnopqrstuvwxyz\\n".repeat(16)
            val acc = StringBuilder(260 * chunk.length)
            val frames = ArrayList<String>(255)
            frames += """{"event":"init","conversation_id":"conv-rev-1","model":"agy-model"}"""
            repeat(250) {
                acc.append(chunk)
                // `output` comes BEFORE `tool_call_id`!
                frames += """{"event":"step_update","step_update":{"step_type":"tool","state":"RUNNING","tool_name":"run_command","tool_info":{"output":"$acc","tool_call_id":"tc_rev_1"}}}"""
            }
            frames += """{"event":"step_update","step_update":{"step_type":"tool","state":"DONE","tool_name":"run_command","tool_info":{"output":"$acc","tool_call_id":"tc_rev_1"}}}"""
            frames += """{"event":"result","result":{"status":"SUCCESS","conversation_id":"conv-rev-1"}}"""

            val pool = CliProcessPool()
            val driver = AgyCliDriver(
                processPool = pool,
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
            bench("cli_w2b_agy_keyorder_tool_250", label, warmup = 1, runs = 5) {
                var evCount = 0L
                var errs = 0L
                var chk = 0L
                runBlocking {
                    val outcome = driver.executeTurn(req, emit = { evCount++ }, onLiveSteerSink = {})
                    if (outcome.remoteSessionId != "conv-rev-1") errs++
                    chk = outcome.messages.size.toLong() * 1000L + evCount
                }
                WorkResult(frames.size.toLong(), errs, chk)
            }
        }

        // 3. AsyncDebugLogManager.append hot-path syscall benchmark (5,000 lines)
        run {
            val tmpDir = Files.createTempDirectory("pik-w2b-dbg-bench").toFile()
            val logFile = tmpDir.resolve("wire.log").absolutePath
            try {
                bench("cli_w2b_async_debug_log_5000", label, warmup = 1, runs = 5) {
                    var count = 0L
                    repeat(5_000) { i ->
                        appendDebugLogLine(logFile, """{"seq":$i,"event":"delta","text":"hello world"}""")
                        count++
                    }
                    closeCliDebugLog(logFile)
                    val exists = tmpDir.resolve("wire.log").length()
                    val errs = if (exists <= 0L) 1L else 0L
                    WorkResult(count, errs, count * 31L + if (exists > 0) 1L else 0L)
                }
            } finally {
                runCatching { closeCliDebugLog(logFile) }
                runCatching { tmpDir.deleteRecursively() }
            }
        }
    }
}
