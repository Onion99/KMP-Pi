package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2B `:pik-schema` optimizations (Axis 1).
 * Run with `-Dpi.wave2b.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2BSchemaBenchmarkTest {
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
                "W2B_SCHEMA|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    /**
     * `$ref` + sibling keywords DAG: each level L_i has `$ref -> L_{i+1}` AND `allOf: [{$ref -> L_{i+1}}]`
     * plus a sibling `minimum`, causing 2^D traversal in convert/coerceTypes when `$ref`+siblings isn't memoized.
     */
    private fun buildRefSiblingsDagSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                append(
                    """"L$i":{"${'$'}ref":"#/${'$'}defs/L${i + 1}","minimum":$i,"allOf":[{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}]}""",
                )
            }
            append(""","L$depth":{"type":"integer","minimum":0}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    /**
     * `dropOptionalNullsInUnion` with non-empty `extraRequired` (outer `required: ["keep"]`):
     * each level L_i has `anyOf` branching twice into L_{i+1} with failing branches so union search runs.
     */
    private fun buildDropUnionExtraReqDagSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                append(
                    """"L$i":{"type":"object","anyOf":[{"minProperties":99,"${'$'}ref":"#/${'$'}defs/L${i + 1}"},{"minProperties":98,"${'$'}ref":"#/${'$'}defs/L${i + 1}"}]}""",
                )
            }
            append(""","L$depth":{"type":"object","properties":{"keep":{"type":"string"},"opt":{"type":"integer"}},"required":["keep"]}""")
        }
        return Json.parseToJsonElement(
            """{"${'$'}defs":{$defs},"type":"object","required":["keep"],"${'$'}ref":"#/${'$'}defs/L0"}""",
        )
    }

    /**
     * `items` + `contains` array DAG: each level A_i validates an array element via BOTH `items -> A_{i+1}`
     * and `contains -> A_{i+1}`.
     */
    private fun buildItemsContainsDagSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                append(
                    """"A$i":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/A${i + 1}"},"contains":{"${'$'}ref":"#/${'$'}defs/A${i + 1}"}}""",
                )
            }
            append(""","A$depth":{"type":"integer","minimum":0}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/A0"}""")
    }

    private fun buildNestedArray(depth: Int, leaf: JsonElement): JsonElement {
        var cur = leaf
        repeat(depth) {
            cur = kotlinx.serialization.json.JsonArray(listOf(cur))
        }
        return cur
    }

    @Test
    fun runWave2BSchemaBenchmarks() {
        if (System.getenv("PIK_WAVE2B_BENCH") != "true" && System.getProperty("pik.wave2b.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. $ref + sibling keywords DAG (depth=14 -> 2^14 = 16,384 paths without memoization)
        run {
            val v = compileSchema(buildRefSiblingsDagSchema(14), CompileOptions(coerce = true))
            val input = JsonPrimitive("42")
            val expected = JsonPrimitive(42)
            bench("schema_w2b_ref_siblings_dag_d14", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(5) {
                    val coerced = v.coerce(input)
                    if (coerced != expected || !v.check(coerced)) errs++
                    chk = chk * 31L + (coerced as? JsonPrimitive)?.content.hashCode()
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }

        // 2. dropOptionalNullsInUnion with non-empty extraRequired (depth=14)
        run {
            val v = compileSchema(buildDropUnionExtraReqDagSchema(14), CompileOptions(coerce = true))
            val input = Json.parseToJsonElement("""{"keep":"ok","opt":null}""")
            bench("schema_w2b_drop_union_extrareq_d14", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(3) {
                    val coerced = v.coerce(input)
                    if (v.check(coerced)) errs++
                    val obj = coerced as? JsonObject
                    chk = chk * 31L + (obj?.size ?: -1)
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }

        // 3. items + contains array DAG (depth=14 -> 2^14 = 16,384 checks without shared CheckMemo)
        run {
            val v = compileSchema(buildItemsContainsDagSchema(14))
            val input = buildNestedArray(14, JsonPrimitive(7))
            bench("schema_w2b_items_contains_dag_d14", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(5) {
                    val ok = v.check(input)
                    val es = v.errors(input)
                    if (!ok || es.isNotEmpty()) errs++
                    chk = chk * 31L + es.size
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }
    }
}
