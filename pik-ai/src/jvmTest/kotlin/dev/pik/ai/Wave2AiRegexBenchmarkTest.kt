package dev.pik.ai

import dev.pik.ai.api.classifyGoogleInteractionsError
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.StopReason
import dev.pik.ai.util.isContextOverflow
import dev.pik.ai.util.isRetryableProviderErrorMessage
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2 `:pik-ai` O(N^2) error regex optimizations (Axis A).
 * Run with `-Dpi.wave2.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2AiRegexBenchmarkTest {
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

    private fun bench(name: String, label: String, warmup: Int = 2, runs: Int = 7, block: () -> WorkResult) {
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
                "W2_AI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    @Test
    fun runWave2AiRegexBenchmarks() {
        if (System.getenv("PIK_WAVE2_BENCH") != "true" && System.getProperty("pik.wave2.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. Retry.kt NON_RETRYABLE_PROVIDER_LIMIT_ERROR_REGEX O(N^2) on repeated "reached today's "
        val advRetryMsg = "reached today's ".repeat(2_500) + "transient 503"
        bench("ai_w2_retry_nonretryable_redos_40k", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val retryable = isRetryableProviderErrorMessage(advRetryMsg)
                if (!retryable) errs++
                chk = chk * 31L + if (retryable) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 2. GoogleInteractionsErrors.kt ALLOWANCE_MESSAGE_REGEX O(N^2)
        val advGoogleBody = "reached today's ".repeat(2_500) + "please retry"
        bench("ai_w2_google_interactions_allowance_redos_40k", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val res = classifyGoogleInteractionsError(429, emptyMap(), advGoogleBody, "gemini-2.5-pro")
                if (res.final) errs++
                chk = chk * 31L + res.message.length
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 3. Overflow.kt PAT_INPUT_TOKEN_COUNT_EXCEEDS O(N^2)
        val advOverflowMsg = "input token count ".repeat(2_200) + "exceeds bar"
        val overflowCandidate = AssistantMessage(
            content = emptyList(),
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            model = "gpt-4o",
            stopReason = StopReason.ERROR,
            errorMessage = advOverflowMsg,
        )
        bench("ai_w2_overflow_input_token_redos_40k", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val ov = isContextOverflow(overflowCandidate)
                if (ov) errs++
                chk = chk * 31L + if (ov) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }
    }
}
