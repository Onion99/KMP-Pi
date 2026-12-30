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
 * Vetted JVM benchmark harness for Wave 2 `:pik-schema` optimizations (Axis A).
 * Run with `-Dpi.wave2.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2SchemaBenchmarkTest {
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
                "W2_SCHEMA|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    private fun buildIntAllOfDiamondSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                // Two distinct sibling-bearing wrappers around L_{i+1} so direct allOf dedup cannot collapse them
                append(""""L$i":{"type":"integer","allOf":[{"minimum":0,"${'$'}ref":"#/${'$'}defs/L${i + 1}"},{"maximum":100000,"${'$'}ref":"#/${'$'}defs/L${i + 1}"}]}""")
            }
            append(""","L$depth":{"type":"integer","minimum":10}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun buildDropNullsRequiredDiamondSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                append(""""L$i":{"type":"object","required":["req"],"allOf":[{"minProperties":1,"${'$'}ref":"#/${'$'}defs/L${i + 1}"},{"maxProperties":100,"${'$'}ref":"#/${'$'}defs/L${i + 1}"}]}""")
            }
            append(""","L$depth":{"type":"object","properties":{"req":{"type":"string"},"opt":{"type":"string"}}}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun buildOverlapPropsPatternPropsSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"type":"object","properties":{"a":$next},"patternProperties":{"^a${'$'}":$next}}""")
            }
            append(""","L$depth":{"type":"integer","minimum":1}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun buildNestedAObject(depth: Int, leaf: Int): JsonElement {
        var cur: JsonElement = JsonPrimitive(leaf)
        repeat(depth) { cur = JsonObject(mapOf("a" to cur)) }
        return cur
    }

    private fun buildTreeCycleWithSameValDiamondSchema(depth: Int): JsonElement {
        // Recursive tree via child property `child` (child-edge cycle, NOT same-value cycle!)
        // combined with a D-level anyOf diamond on `tag`
        val defs = buildString {
            append(""""Node":{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/Node"},"tag":{"${'$'}ref":"#/${'$'}defs/L0"}}}""")
            for (i in 0 until depth) {
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""","L$i":{"anyOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"string","minLength":5}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/Node"}""")
    }

    @Test
    fun runWave2SchemaBenchmarks() {
        if (System.getenv("PIK_WAVE2_BENCH") != "true" && System.getProperty("pik.wave2.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // S1: tryToInteger identity break on D=15 allOf diamond with already-integer JsonPrimitive(42)
        val intDiamondV = compileSchema(buildIntAllOfDiamondSchema(15), CompileOptions(coerce = true))
        val intVal = JsonPrimitive(42)
        bench("schema_w2_coerce_int_identity_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(3) {
                val out = intDiamondV.coerce(intVal)
                if (out != intVal) errs++
                chk = chk * 31L + out.toString().length
            }
            WorkResult(workCount = 3L, errors = errs, checksum = chk)
        }

        // S2: dropOptionalNulls extraRequired non-empty memo bypass on D=15 allOf diamond
        val dropReqV = compileSchema(buildDropNullsRequiredDiamondSchema(15), CompileOptions(coerce = true))
        val dropObj = Json.parseToJsonElement("""{"req":"ok","opt":null}""")
        val expectedDropped = Json.parseToJsonElement("""{"req":"ok"}""")
        bench("schema_w2_drop_nulls_extra_req_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(3) {
                val out = dropReqV.coerce(dropObj)
                if (out != expectedDropped) errs++
                chk = chk * 31L + (out as JsonObject).size
            }
            WorkResult(workCount = 3L, errors = errs, checksum = chk)
        }

        // S3: Overlapping properties + patternProperties O(2^D) cliff (D=14 nested 150-byte object)
        val overlapV = compileSchema(buildOverlapPropsPatternPropsSchema(14), CompileOptions(coerce = true))
        val nestedOk = buildNestedAObject(14, 7)
        val nestedBad = buildNestedAObject(14, 0)
        bench("schema_w2_overlap_props_patprops_check_d14", label) {
            var chk = 0L
            var errs = 0L
            repeat(3) {
                if (!overlapV.check(nestedOk)) errs++
                if (overlapV.check(nestedBad)) errs++
                val es = overlapV.errors(nestedBad)
                if (es.isEmpty()) errs++
                val coerced = overlapV.coerce(nestedOk)
                if (coerced != nestedOk) errs++
                chk = chk * 31L + es.size.toLong()
            }
            WorkResult(workCount = 12L, errors = errs, checksum = chk)
        }

        // S4: Tree-recursive schema with child-edge cycle + D=15 same-value anyOf diamond
        val treeV = compileSchema(buildTreeCycleWithSameValDiamondSchema(15))
        val treeVal = Json.parseToJsonElement("""{"tag":"no","child":{"tag":"no","child":{"tag":"no"}}}""")
        bench("schema_w2_tree_cycle_noncyclic_sameval_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val ok = treeV.check(treeVal)
                if (ok) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }
    }
}
