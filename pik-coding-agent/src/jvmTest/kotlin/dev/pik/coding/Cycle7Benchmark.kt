package dev.pik.coding

import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.SseDecoder
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.transport.JsonRpcLineReader
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.compileSchema
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 7 optimizations:
 * 1) `schema_ref_allof_tagged_union_10k`: zero-CoercionState + zero-iterator `propKeys` parse(coerce=true)
 * 2) `schema_large_enum_coerce_10k`: cached enum error messages + zero-CoercionState
 * 3) `schema_validate_25k_ascii_pattern`: zero-alloc ASCII char-class bitmask + zero-iterator object check
 * 4) `mcp_line_reader_25k`: zero-envelope direct JSON-RPC parser + Single/TwoJsonObjectMap + zero-substring range path
 * 5) `sse_decode_10mb_utf8_cjk`: reusable CharArray RFC-3629 UTF-8 decoder + single-data-line slot
 * 6) `tui_fullscreen_overlay_noop_500f`: fullscreen split-workspace overlay steady-state no-op frame cost
 * 7) `tui_fullscreen_overlay_keystroke_200f`: fullscreen split-workspace /model modal live typing + navigation
 */
object Cycle7Benchmark {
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

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> Triple<Long, Long, Long>,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            val r = block()
            bh = bh * 31L + r.third
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val (work, err, chk) = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + chk
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = work,
                errors = err,
                checksum = chk,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val med = walls[walls.size / 2]
        val minW = walls.first()
        val maxW = walls.last()
        val medAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
        val totalGc = samples.sumOf { it.gcCount }
        val totalErr = samples.sumOf { it.errors }
        val last = samples.last()
        println(
            String.format(
                Locale.US,
                "CYCLE7_BENCH|{\"name\":\"%s\",\"label\":\"%s\",\"runs\":%d,\"medianMs\":%.3f,\"minMs\":%.3f,\"maxMs\":%.3f,\"allocMB\":%.2f,\"gcCount\":%d,\"workCount\":%d,\"errors\":%d,\"checksum\":%d}",
                name,
                label,
                runs,
                med,
                minW,
                maxW,
                medAlloc,
                totalGc,
                last.workCount,
                totalErr,
                last.checksum,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrElse(0) { "cycle7" }
        val warmup = args.getOrElse(1) { "3" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()

        // 1. schema_ref_allof_tagged_union_10k
        val refDefs = (0 until 80).joinToString(",") { i ->
            """"V$i":{"allOf":[{"${'$'}ref":"#/${'$'}defs/Base"},{"properties":{"kind":{"const":"k$i"},"n":{"type":"integer"}},"required":["kind","n"]}]}"""
        }
        val refBranches = (0 until 80).joinToString(",") { i -> """{"${'$'}ref":"#/${'$'}defs/V$i"}""" }
        val refUnionSchema = PikAiJson.parseToJsonElement(
            """{"${'$'}defs":{"Base":{"type":"object","properties":{"id":{"type":"string"}},"required":["id"]},$refDefs},"oneOf":[$refBranches]}""",
        )
        val refUnionValidator = compileSchema(refUnionSchema, CompileOptions(coerce = true))
        val refUnionPayloads = List(80) { i ->
            PikAiJson.parseToJsonElement("""{"id":"req-$i","kind":"k$i","n":"$i"}""")
        }
        val refUnionBadPayload = PikAiJson.parseToJsonElement("""{"id":"req-x","kind":"unknown","n":1}""")
        bench("schema_ref_allof_tagged_union_10k", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(10_000) { i ->
                if (i % 10 == 0) {
                    val errs = refUnionValidator.errors(refUnionBadPayload)
                    if (errs.isEmpty()) err++
                    chk += errs.size
                } else {
                    val res = refUnionValidator.parse(refUnionPayloads[i % 80])
                    if (res !is ParseResult.Ok) err++
                    chk += 1L
                }
            }
            Triple(10_000L, err, chk)
        }

        // 2. schema_large_enum_coerce_10k
        val enum1kSchema = JsonObject(mapOf("enum" to JsonArray((0 until 1_000).map { JsonPrimitive(it.toString()) })))
        val enum1kValidator = compileSchema(enum1kSchema, CompileOptions(coerce = true))
        val enumHitInputs = List(1_000) { JsonPrimitive(it) }
        val enumMissInput = JsonPrimitive(999_999)
        bench("schema_large_enum_coerce_10k", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(10_000) { i ->
                val r = if (i % 2 == 0) enum1kValidator.parse(enumHitInputs[i % 1_000]) else enum1kValidator.parse(enumMissInput)
                if ((r is ParseResult.Ok) != (i % 2 == 0)) err++
                chk += if (r is ParseResult.Ok) 1L else 2L
            }
            Triple(10_000L, err, chk)
        }

        // 3. schema_validate_25k_ascii_pattern
        val toolSchema = PikAiJson.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["path", "edits", "mode"],
              "additionalProperties": false,
              "properties": {
                "path": { "type": "string", "minLength": 1, "pattern": "^[A-Za-z0-9_./-]+$" },
                "mode": { "type": "string", "enum": ["replace", "append", "patch"] },
                "dryRun": { "type": "boolean" },
                "maxLines": { "type": "integer", "minimum": 1, "maximum": 10000 },
                "edits": {
                  "type": "array",
                  "minItems": 1,
                  "maxItems": 10,
                  "items": {
                    "type": "object",
                    "required": ["oldText", "newText"],
                    "properties": {
                      "oldText": { "type": "string", "minLength": 1 },
                      "newText": { "type": "string" }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val validPayload = PikAiJson.parseToJsonElement(
            """{"path":"src/main/kotlin/App.kt","mode":"replace","dryRun":false,"maxLines":500,"edits":[{"oldText":"a","newText":"b"},{"oldText":"c","newText":"d"}]}""",
        )
        val invalidPayload = PikAiJson.parseToJsonElement("""{"path":"","mode":"bad","edits":[]}""")
        val compiledToolSchema = compileSchema(toolSchema)
        bench("schema_validate_25k_ascii_pattern", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(25_000) { i ->
                val r = compiledToolSchema.validate(if (i % 100 == 0) invalidPayload else validPayload)
                if ((r is ParseResult.Ok) != (i % 100 != 0)) err++
                chk += if (r is ParseResult.Ok) 1L else 2L
            }
            Triple(25_000L, err, chk)
        }

        // 4. mcp_line_reader_25k
        val mcpChunks = List(250) { batch ->
            buildString(16_384) {
                for (j in 0 until 100) {
                    val id = batch * 100 + j + 1
                    append("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"mcp-payload-$id-你好-0123456789abcdef"}]}}""")
                    append('\n')
                }
            }
        }
        val stderrChunk = "stderr-warning-line-0123456789abcdef-abcdefghijklmnopqrstuvwxyz\n".repeat(256)
        bench("mcp_line_reader_25k", label, warmup, runs) {
            var count = 0L
            var err = 0L
            var chk = 0L
            val reader = JsonRpcLineReader(
                maxMessageBytes = 16 * 1024 * 1024,
                maxStderrBytes = 64 * 1024,
                onMessage = { m: JsonRpcMessage ->
                    count++
                    chk += m.hashCode()
                },
                onError = { err++ },
            )
            for (c in mcpChunks) {
                reader.feedStdout(c)
                reader.feedStderr(stderrChunk)
            }
            reader.end()
            val tail = reader.getStderrTail()
            if (count != 25_000L || tail.isEmpty() || tail.length > 64 * 1024) err++
            Triple(count, err, chk xor tail.length.toLong())
        }

        // 5. sse_decode_10mb_utf8_cjk
        val sseBytes = buildString(10_500_000) {
            for (i in 1..45_000) {
                append("event: content_block_delta\n")
                append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"token_").append(i).append("_你好世界_streaming_payload_0123456789\"}}\n\n")
            }
        }.encodeToByteArray()
        bench("sse_decode_10mb_utf8_cjk", label, warmup, runs) {
            val dec = SseDecoder(captureRaw = false, maxEventBytes = Int.MAX_VALUE)
            var events = 0L
            var chk = 0L
            val buf = ByteArray(256)
            var pos = 0
            while (pos < sseBytes.size) {
                val len = minOf(256, sseBytes.size - pos)
                sseBytes.copyInto(buf, 0, pos, pos + len)
                for (ev in dec.push(buf, len)) {
                    events++
                    chk += ev.data.length
                }
                pos += len
            }
            for (ev in dec.end()) {
                events++
                chk += ev.data.length
            }
            Triple(events, if (events == 45_000L) 0L else 1L, chk)
        }

        // 6 & 7. Fullscreen split-workspace overlay steady-state & keystroke benchmarks
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val memFs = InMemoryFileSystem("/bench")
            val settings = SettingsManager.load("/bench", "/agent", memFs)
            val baseModel = Model(
                id = "gpt-6.2-sol",
                name = "GPT-6.2 Sol",
                api = KnownApi.OPENAI_RESPONSES,
                provider = "openai",
                baseUrl = "https://bench.local",
                reasoning = true,
                contextWindow = 272_000,
                maxTokens = 128_000,
            )
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/bench",
                    agentDir = "/agent",
                    model = baseModel,
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/bench", memFs),
                    settingsManager = settings,
                    fs = memFs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val vt = VirtualTerminal(columns = 126, rows = 32, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = benchScope,
            )
            val job = benchScope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            try {
                mode.editor.setText("/model")
                vt.sendInput("\r")

                bench("tui_fullscreen_overlay_noop_500f", label, warmup, runs) {
                    vt.clearWrites()
                    var chk = 0L
                    repeat(500) {
                        mode.tui.renderNow(false)
                        chk += vt.getRenderedLines().size
                    }
                    val err = if (vt.writes.isEmpty() && chk == 500L * 32L) 0L else 1L
                    Triple(500L, err, chk)
                }

                val keySeq = arrayOf("o", "p", "u", "s", "\u001B[C", "\u001B[D", "\u007F", "\u007F", "\u007F", "\u007F")
                bench("tui_fullscreen_overlay_keystroke_200f", label, warmup, runs) {
                    vt.clearWrites()
                    var chk = 0L
                    repeat(200) { f ->
                        vt.sendInput(keySeq[f % keySeq.size])
                        chk += vt.getRenderedLines().size
                    }
                    val err = if (vt.writes.isNotEmpty() && chk == 200L * 32L) 0L else 1L
                    Triple(200L, err, chk)
                }
            } finally {
                mode.requestExit(0)
                runBlocking { job.await() }
                session.dispose()
            }
        } finally {
            benchScope.cancel()
        }
    }
}
