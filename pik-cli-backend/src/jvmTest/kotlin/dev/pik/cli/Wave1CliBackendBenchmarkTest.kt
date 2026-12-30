package dev.pik.cli

import dev.pik.agent.AgentMessage
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.driver.CodexExecJsonlParser
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.NdjsonLineReader
import dev.pik.cli.session.CliHandoffBuilder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 1 `:pik-cli-backend` optimizations (Axis 2).
 * Run with `-Dpi.wave1.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave1CliBackendBenchmarkTest {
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

    private fun bench(name: String, label: String, warmup: Int = 2, runs: Int = 5, block: () -> WorkResult) {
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
                "W1_CLI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    @Test
    fun runWave1CliBackendBenchmarks() {
        if (System.getenv("PIK_WAVE1_BENCH") != "true" && System.getProperty("pik.wave1.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"
        val model = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)

        // 1. CopyCreditTextAcc post-4MiB streaming cliff (500 x 1 KiB deltas after 4 MiB fill)
        val fillChunk = "x".repeat(64 * 1024)
        val smallDelta = "y".repeat(1024)
        bench("copy_credit_acc_post_4mb_500_deltas", label, warmup = 1, runs = 5) {
            var evCount = 0L
            var chk = 0L
            runBlocking {
                val asm = CliEventAssembler(model = model, thinkingLevel = ThinkingLevel.MEDIUM, vendor = "codex", emit = { evCount++ })
                asm.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                // Fill past 4 MiB cap
                repeat(65) { asm.onTextDelta(fillChunk) }
                // Now stream 500 x 1 KiB deltas while over cap
                repeat(500) { asm.onTextDelta(smallDelta) }
                val msgs = asm.finishRun(StopReason.STOP)
                chk = msgs.size.toLong() + evCount
            }
            WorkResult(workCount = 565L, errors = 0L, checksum = chk)
        }

        // 2. CodexExecJsonlParser cumulative aggregated_output (250 frames growing to 250 KiB)
        val codexFrames = buildList<String>(252) {
            val sb = StringBuilder(260_000)
            val stepStr = "0123456789abcdef".repeat(64) // 1024 bytes per update
            for (i in 1..250) {
                sb.append(stepStr)
                add("""{"type":"item.updated","item":{"id":"cmd1","type":"command_execution","command":"build","aggregated_output":"${sb}"}}""")
            }
            add("""{"type":"item.completed","item":{"id":"cmd1","type":"command_execution","command":"build","status":"completed","exit_code":0,"aggregated_output":"${sb}"}}""")
        }
        bench("codex_exec_cumulative_agg_250_updates", label, warmup = 1, runs = 5) {
            var evCount = 0L
            var chk = 0L
            runBlocking {
                val asm = CliEventAssembler(model = model, thinkingLevel = ThinkingLevel.MEDIUM, vendor = "codex", emit = { evCount++ })
                asm.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                val parser = CodexExecJsonlParser(asm)
                for (line in codexFrames) parser.feedLine(line)
                val msgs = asm.finishRun(StopReason.STOP)
                chk = msgs.size.toLong() * 1000L + evCount
            }
            WorkResult(workCount = codexFrames.size.toLong(), errors = 0L, checksum = chk)
        }

        // 3. CliHandoffBuilder huge JsonObject tool arguments preview (2 MiB x 20 calls)
        val hugePayload = "a".repeat(2 * 1024 * 1024)
        val hugeArgs = buildJsonObject {
            put("path", "src/App.kt")
            put("content", hugePayload)
        }
        val handoffHistory: List<AgentMessage> = listOf(
            UserMessage("write huge file").toAgentMessage(),
            AssistantMessage(
                content = listOf(ToolCall(id = "tc1", name = "write", arguments = hugeArgs)),
                api = KnownApi.CLI_CODEX,
                provider = KnownProvider.CODEX_CLI,
                model = "default",
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        bench("handoff_huge_json_preview_2mb_x20", label, warmup = 2, runs = 5) {
            var chk = 0L
            repeat(20) {
                val prompt = CliHandoffBuilder.buildHandoffPrefix(handoffHistory, maxChars = 4096).orEmpty()
                chk += prompt.length
            }
            WorkResult(workCount = 20L, errors = 0L, checksum = chk)
        }

        // 4. NdjsonLineReader stderr 5,000 chunks past 16 KiB + stdout 4 MiB line peak
        val stderrChunk = "WARN: noisy cli stderr diagnostic line 0123456789abcdef\n"
        val bigLine = "z".repeat(4 * 1024 * 1024) + "\n"
        bench("ndjson_stderr_5k_and_big_stdout_line", label, warmup = 2, runs = 7) {
            var lines = 0L
            val reader = NdjsonLineReader(onLine = { lines++ })
            reader.feedStdout(bigLine)
            repeat(5_000) { reader.feedStderr(stderrChunk) }
            val tail = reader.stderrTail()
            val errs = if (lines == 1L && tail.isNotEmpty()) 0L else 1L
            WorkResult(workCount = 5_001L, errors = errs, checksum = tail.length.toLong())
        }
    }
}
