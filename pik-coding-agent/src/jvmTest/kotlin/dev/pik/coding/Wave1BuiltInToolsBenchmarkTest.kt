package dev.pik.coding

import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.globToRegex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 1 `BuiltInTools` optimizations (Axis 1).
 * Run with `-Dpi.wave1.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave1BuiltInToolsBenchmarkTest {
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
                "W1_TOOLS|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    @Test
    fun runWave1BuiltInToolsBenchmarks() {
        if (System.getenv("PIK_WAVE1_BENCH") != "true" && System.getProperty("pik.wave1.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. Glob ReDoS: FindTool on single file with 9x "*a" pattern against 24 "a"s
        val globFs = InMemoryFileSystem()
        val targetName = "a".repeat(24)
        globFs.writeText("/repo/$targetName", "hello")
        val findGlobTool = FindTool("/repo", globFs)
        val redosPattern = "*a*a*a*a*a*a*a*a*a*b"
        bench("tools_glob_redos_9xa_24chars", label, warmup = 1, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val res = findGlobTool.execute(
                    "tc",
                    buildJsonObject { put("pattern", redosPattern) },
                ) {}
                val cnt = (res.details as? JsonObject)?.get("count")?.jsonPrimitive?.intOrNull ?: -1
                if (cnt != 0) errs++
                chk = cnt.toLong() + 1L
            }
            WorkResult(workCount = 1L, errors = errs, checksum = chk)
        }

        // 2. FindTool literal prefix pruning on 5,000 files (50 packages x 100 files)
        val treeFs = InMemoryFileSystem()
        for (p in 0 until 50) {
            for (f in 0 until 100) {
                treeFs.writeText("/repo/packages/pkg$p/src/File$f.kt", "package p$p\n")
            }
        }
        val findTreeTool = FindTool("/repo", treeFs)
        bench("tools_find_prefix_5k_files", label, warmup = 2, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val res = findTreeTool.execute(
                    "tc",
                    buildJsonObject { put("pattern", "packages/pkg25/src/*.kt") },
                ) {}
                val cnt = (res.details as? JsonObject)?.get("count")?.jsonPrimitive?.intOrNull ?: -1
                if (cnt != 100) errs++
                chk = cnt.toLong()
            }
            WorkResult(workCount = 100L, errors = errs, checksum = chk)
        }

        // 3. GrepTool >256KB non-matching files (20 x 400KB = 8MB total)
        val largeFs = InMemoryFileSystem()
        val bigLine = "INFO 2026-12-29 request processed cleanly without matching token here 0123456789\n"
        val bigFile = bigLine.repeat(5_200) // ~410 KB (>256 KB streaming threshold)
        for (i in 0 until 20) {
            largeFs.writeText("/large/log_$i.txt", bigFile)
        }
        val grepLargeTool = GrepTool("/large", largeFs)
        bench("tools_grep_large_20x410kb_nomatch", label, warmup = 1, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val res = grepLargeTool.execute(
                    "tc",
                    buildJsonObject {
                        put("pattern", "FATAL_UNMATCHED_NEEDLE_XYZ")
                        put("literal", true)
                    },
                ) {}
                val m = (res.details as? JsonObject)?.get("matches")?.jsonPrimitive?.intOrNull ?: -1
                if (m != 0) errs++
                chk = m.toLong() + 1L
            }
            WorkResult(workCount = 20L, errors = errs, checksum = chk)
        }

        // 4. GrepTool adversarial containsRawBytes (10 x 200KB 'a's searching 'a'*63 + 'a')
        val advFs = InMemoryFileSystem()
        val advText = "a".repeat(200_000)
        for (i in 0 until 10) {
            advFs.writeText("/adv/f_$i.txt", advText)
        }
        val grepAdvTool = GrepTool("/adv", advFs)
        val advNeedle = "a".repeat(60) + "b" + "a" // first=='a' && last=='a' -> O(N*M) in naive loop!
        bench("tools_grep_rawbytes_adversarial_2mb", label, warmup = 1, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val res = grepAdvTool.execute(
                    "tc",
                    buildJsonObject {
                        put("pattern", advNeedle)
                        put("literal", true)
                    },
                ) {}
                val m = (res.details as? JsonObject)?.get("matches")?.jsonPrimitive?.intOrNull ?: -1
                if (m != 0) errs++
                chk = m.toLong() + 1L
            }
            WorkResult(workCount = 10L, errors = errs, checksum = chk)
        }
    }
}
