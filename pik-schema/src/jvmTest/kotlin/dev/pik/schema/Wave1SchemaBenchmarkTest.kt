package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 1 `:pik-schema` optimizations (Axis 1).
 * Run with `-Dpi.wave1.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave1SchemaBenchmarkTest {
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
                "W1_SCHEMA|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    private fun buildAllOfDiamondSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"allOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"integer","minimum":10}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun buildCyclicOuterAnyOfDiamond(depth: Int): JsonElement {
        val defs = buildString {
            // Outer self-referential node wrapping a D-level anyOf diamond on the SAME value
            append(""""Outer":{"anyOf":[{"${'$'}ref":"#/${'$'}defs/L0"},{"${'$'}ref":"#/${'$'}defs/Outer"}]}""")
            for (i in 0 until depth) {
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""","L$i":{"anyOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"string","minLength":5}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/Outer"}""")
    }

    private fun buildIfThenElseDiamond(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"if":$next,"then":{"type":"string"},"else":$next}""")
            }
            append(""","L$depth":{"type":"integer","minimum":100}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun buildNotAnyOfDiamond(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"anyOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"integer","minimum":10}""")
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"not":{"${'$'}ref":"#/${'$'}defs/L0"}}""")
    }

    @Test
    fun runWave1SchemaBenchmarks() {
        if (System.getenv("PIK_WAVE1_BENCH") != "true" && System.getProperty("pik.wave1.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. validateCompiled / errors() on D=15 allOf diamond
        val allOfV = compileSchema(buildAllOfDiamondSchema(15))
        val badVal = JsonPrimitive(3)
        bench("schema_errors_allof_diamond_d15", label) {
            val errsList = allOfV.errors(badVal)
            val errCount = if (errsList.isNotEmpty() && errsList.first().keyword == "minimum") 0L else 1L
            WorkResult(workCount = 1L, errors = errCount, checksum = errsList.first().keyword.length.toLong())
        }

        // 2. check() on outer cyclic $ref wrapping D=15 anyOf diamond (activeRefsOnValue non-empty)
        val cyclicV = compileSchema(buildCyclicOuterAnyOfDiamond(15))
        val missStr = JsonPrimitive("no")
        bench("schema_check_cyclic_outer_diamond_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                // Outer self-cycle cuts to true on second hop, wait: L0 fails first (2^15 without memo), then Outer cuts!
                val ok = cyclicV.check(missStr)
                if (!ok) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 3. check() on D=15 if/then/else diamond
        val iteV = compileSchema(buildIfThenElseDiamond(15))
        val iteBad = JsonPrimitive(5)
        bench("schema_check_if_then_else_diamond_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val ok = iteV.check(iteBad)
                if (ok) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 4. parse(coerce=true) on `not` wrapping D=15 anyOf diamond (nonStrictMemo=null bypass)
        val notCoerceV = compileSchema(buildNotAnyOfDiamond(15), CompileOptions(coerce = true))
        val notPassVal = JsonPrimitive("hello")
        bench("schema_parse_coerce_not_diamond_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val res = notCoerceV.parse(notPassVal)
                if (res !is ParseResult.Ok) errs++
                chk = chk * 31L + if (res is ParseResult.Ok) 1L else 0L
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 5. coerce() on D=15 allOf diamond
        val allOfCoerceV = compileSchema(buildAllOfDiamondSchema(15), CompileOptions(coerce = true))
        val strNum = JsonPrimitive("42")
        bench("schema_coerce_allof_diamond_d15", label) {
            var chk = 0L
            var errs = 0L
            repeat(5) {
                val out = allOfCoerceV.coerce(strNum)
                if (out != JsonPrimitive(42)) errs++
                chk = chk * 31L + out.toString().length
            }
            WorkResult(workCount = 5L, errors = errs, checksum = chk)
        }

        // 6. StandardFormats email ReDoS on 8,000-char failing input
        val emailCheck = StandardFormats.all.getValue("email")
        val badEmail = "a@" + ".".repeat(8_000) + " "
        val goodEmail = "user.name+tag@sub.example.com"
        bench("schema_format_email_redos_8k", label) {
            var chk = 0L
            var errs = 0L
            if (emailCheck(badEmail)) errs++
            if (!emailCheck(goodEmail)) errs++
            chk = 1L
            WorkResult(workCount = 2L, errors = errs, checksum = chk)
        }

        // 7. Regression guard: 50k simple acyclic checks (must stay zero-allocation & fast)
        val normalSchema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["id", "count", "payload"],
              "additionalProperties": false,
              "properties": {
                "id": { "type": "string", "pattern": "^[A-Za-z0-9_-]+$" },
                "count": { "type": "integer", "minimum": 0, "maximum": 1000000 },
                "payload": {
                  "oneOf": [
                    { "type": "string", "minLength": 1 },
                    { "type": "integer", "minimum": 1 },
                    { "type": "boolean" },
                    { "type": "null" }
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val normalPayloads = Array(16) { i ->
            when (i % 4) {
                0 -> Json.parseToJsonElement("""{"id":"req_$i","count":$i,"payload":"ok-$i"}""")
                1 -> Json.parseToJsonElement("""{"id":"req_$i","count":$i,"payload":${i + 1}}""")
                2 -> Json.parseToJsonElement("""{"id":"req_$i","count":$i,"payload":true}""")
                else -> Json.parseToJsonElement("""{"id":"req_$i","count":$i,"payload":null}""")
            }
        }
        val compiledNormal = compileSchema(normalSchema)
        bench("schema_normal_validate_50k_guard", label) {
            var chk = 0L
            var errs = 0L
            for (i in 0 until 50_000) {
                val ok = compiledNormal.check(normalPayloads[i and 15])
                if (!ok) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            WorkResult(workCount = 50_000L, errors = errs, checksum = chk)
        }
    }
}
