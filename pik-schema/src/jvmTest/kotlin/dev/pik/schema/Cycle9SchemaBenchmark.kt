package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 9 `:pik-schema` optimizations:
 * 1) `dag_union_compile_d18`: Compile depth-18 shared `$defs` diamond `anyOf`/`oneOf` schema + 100 checks
 * 2) `dag_union_compile_d20`: Compile depth-20 shared `$defs` diamond `anyOf`/`oneOf` schema + 100 checks
 * 3) `bounds_and_union_validate_50k`: 50k validations over type-bucketed union + 64-bit numeric bounds (regression guard)
 */
object Cycle9SchemaBenchmark {
    private data class Result4(
        val workCount: Long,
        val errors: Long,
        val checksum: Long,
    )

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

    private fun buildDiamondUnionSchema(depth: Int): JsonElement {
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"anyOf":[$next,$next]}""")
            }
            append(
                ""","L$depth":{"oneOf":[{"type":"string","minLength":1},{"type":"integer","minimum":0}]}""",
            )
        }
        return Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
    }

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> Result4,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            bh = bh * 31L + block().checksum
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val r = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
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
        val sortedWall = samples.map { it.wallMs }.sorted()
        val sortedCpu = samples.map { it.cpuMs }.sorted()
        val sortedAlloc = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val totalErr = samples.sumOf { it.errors }
        val totalGc = samples.sumOf { it.gcCount }
        println(
            String.format(
                Locale.US,
                "C9_BENCH|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name,
                label,
                runs,
                sortedWall[mid],
                sortedWall.first(),
                sortedWall.last(),
                sortedCpu[mid],
                sortedAlloc[mid],
                totalGc,
                samples.last().workCount,
                totalErr,
                samples.last().checksum,
                bh,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.firstOrNull() ?: "run"
        val runs = args.getOrNull(1)?.toIntOrNull() ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull() ?: 2

        val schema18 = buildDiamondUnionSchema(18)
        val schema20 = buildDiamondUnionSchema(20)
        val probePayloads = listOf(
            JsonPrimitive("hello"),
            JsonPrimitive(42),
            JsonPrimitive(""),
            JsonPrimitive(-1),
            JsonPrimitive(true),
        )

        bench("dag_union_compile_d18", label, warmup, runs) {
            val v = compileSchema(schema18)
            var chk = 0L
            var errs = 0L
            for (i in 0 until 100) {
                val p = probePayloads[i % probePayloads.size]
                val ok = v.check(p)
                val expected = (i % 5) < 2
                if (ok != expected) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            Result4(workCount = 101L, errors = errs, checksum = chk)
        }

        bench("dag_union_compile_d20", label, warmup, runs) {
            val v = compileSchema(schema20)
            var chk = 0L
            var errs = 0L
            for (i in 0 until 100) {
                val p = probePayloads[i % probePayloads.size]
                val ok = v.check(p)
                val expected = (i % 5) < 2
                if (ok != expected) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            Result4(workCount = 101L, errors = errs, checksum = chk)
        }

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
        bench("bounds_and_union_validate_50k", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            for (i in 0 until 50_000) {
                val ok = compiledNormal.check(normalPayloads[i and 15])
                if (!ok) errs++
                chk = chk * 31L + if (ok) 1L else 0L
            }
            Result4(workCount = 50_000L, errors = errs, checksum = chk)
        }
    }
}
