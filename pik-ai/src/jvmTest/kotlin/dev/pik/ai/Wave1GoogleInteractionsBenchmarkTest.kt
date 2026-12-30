package dev.pik.ai

import dev.pik.ai.api.GoogleInteractionsApi
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.UserMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 1 `:pik-ai` `GoogleInteractionsApi` optimizations (Axis 2).
 * Run with `-Dpi.wave1.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave1GoogleInteractionsBenchmarkTest {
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
                "W1_AI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    @Test
    fun runWave1GoogleInteractionsBenchmarks() {
        if (System.getenv("PIK_WAVE1_BENCH") != "true" && System.getProperty("pik.wave1.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        val sigChunk = "A".repeat(64)
        val ssePayload = buildString(256 * 1024) {
            append("data: {\"event_type\":\"step.start\",\"index\":0,\"step\":{\"type\":\"thought\"}}\n\n")
            repeat(1_500) {
                append("data: {\"event_type\":\"step.delta\",\"index\":0,\"delta\":{\"type\":\"thought_signature\",\"signature\":\"")
                append(sigChunk)
                append("\"}}\n\n")
            }
            append("data: {\"event_type\":\"step.stop\",\"index\":0}\n\n")
            append("data: {\"event_type\":\"interaction.completed\",\"interaction\":{\"id\":\"int-1\",\"status\":\"completed\"}}\n\n")
        }
        val model = Model(
            id = "gemini-4-neon",
            name = "Gemini 4 Neon",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
        )
        val ctx = TranscriptContext(messages = listOf(UserMessage("hi")))
        val opts = SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer test-token"))
        val expectedSigLen = 1_500 * 64

        bench("google_interactions_thought_sig_1500_deltas", label, warmup = 2, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val client = HttpClient(
                    MockEngine {
                        respond(
                            content = ssePayload,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                        )
                    },
                )
                try {
                    val api = GoogleInteractionsApi(client, scope)
                    val msg = api.stream(model, ctx, opts).result()
                    val sig = (msg.content.firstOrNull() as? ThinkingContent)?.thinkingSignature.orEmpty()
                    if (sig.length != expectedSigLen) errs++
                    chk = sig.length.toLong()
                } finally {
                    client.close()
                    scope.cancel()
                }
            }
            WorkResult(workCount = 1_500L, errors = errs, checksum = chk)
        }
    }
}
