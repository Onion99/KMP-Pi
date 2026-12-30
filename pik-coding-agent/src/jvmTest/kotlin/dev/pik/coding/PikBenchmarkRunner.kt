package dev.pik.coding

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.parseStreamingJson
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.platform.ClipboardImage
import dev.pik.coding.platform.ClipboardPayload
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.normalizeImageForModel
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.resources.ImageSniffResult
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import dev.pik.coding.resources.extractPastedFilePaths
import dev.pik.coding.resources.parseImageDimensions
import dev.pik.coding.resources.sniffImageFormat
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.AppliedEditsResult
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.ReadTool
import dev.pik.coding.tools.TextEdit
import dev.pik.coding.tools.truncateTail
import dev.pik.coding.tools.utf8ByteLength
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.transport.JsonRpcLineReader
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.compileSchema
import dev.pik.tui.components.Editor
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.Text
import dev.pik.tui.components.sanitizePastedText
import dev.pik.tui.core.Component
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Reproducible JVM benchmark runner binary-compatible with both baseline (`dc81a17`) and current HEAD.
 *
 * Usage:
 *   --prepare <datasetDir>
 *   --run <datasetDir> <label> <warmupIters> <measureIters>
 */
public fun main(args: Array<String>) {
    require(args.size >= 2) { "Usage: --prepare <dir> | --run <dir> <label> [warmup] [measure]" }
    when (args[0]) {
        "--prepare" -> prepareDataset(File(args[1]))
        "--run" -> {
            val dir = File(args[1])
            val label = args.getOrElse(2) { "run" }
            val warmup = args.getOrElse(3) { "2" }.toInt()
            val measure = args.getOrElse(4) { "5" }.toInt()
            runAllBenchmarks(dir, label, warmup, measure)
        }
        "--run-paste" -> {
            val label = args.getOrElse(1) { "paste" }
            val warmup = args.getOrElse(2) { "3" }.toInt()
            val measure = args.getOrElse(3) { "7" }.toInt()
            runPasteAndMultimodalBenchmarks(label, warmup, measure)
        }
        else -> error("Unknown mode: ${args[0]}")
    }
}

private fun prepareDataset(root: File) {
    if (root.exists()) root.deleteRecursively()
    root.mkdirs()

    // 1. 100,000-line (~7.6 MB) real log/source file for ReadTool pagination benchmark
    val bigFile = File(root, "huge_100k.kt")
    bigFile.bufferedWriter(StandardCharsets.UTF_8).use { w ->
        for (i in 1..100_000) {
            w.write("val entry_$i = \"payload-record-$i-abcdefghij0123456789-benchmark-line\"\n")
        }
    }

    // 2. 80 session JSONL files (~260 KB each ~= 21 MB total) for SessionManager.continueRecent
    val sessDir = File(root, "sessions").apply { mkdirs() }
    val targetCwd = File(root, "workspace").apply { mkdirs() }.absolutePath
    val jsonEscapedCwd = targetCwd.replace("\\", "\\\\")
    val filler = "x".repeat(220)
    for (s in 1..80) {
        val f = File(sessDir, "2026-12-17T08-00-${s.toString().padStart(2, '0')}_sess-$s.jsonl")
        val cwdForFile = if (s == 80) jsonEscapedCwd else "C:\\\\other\\\\repo-$s"
        f.bufferedWriter(StandardCharsets.UTF_8).use { w ->
            w.write("""{"type":"session","version":3,"id":"sess-$s","timestamp":"2026-12-17T08:00:00Z","cwd":"$cwdForFile"}""")
            w.write("\n")
            val msgCount = if (s == 80) 40 else 800
            var parentId: String? = null
            for (m in 1..msgCount) {
                val id = "m${s}_$m"
                val parentJson = if (parentId == null) "null" else "\"$parentId\""
                w.write(
                    """{"type":"message","id":"$id","parentId":$parentJson,"timestamp":"2026-12-17T08:00:01Z","message":{"role":"user","content":[{"type":"text","text":"msg-$m-$filler"}],"timestamp":1765958401000}}""",
                )
                w.write("\n")
                parentId = id
            }
        }
        // Ensure sess-80 has the latest lastModified timestamp
        f.setLastModified(1_765_958_400_000L + s * 1000L)
    }

    // 3. 300 source files + .gitignore for GrepTool end-to-end benchmark
    val grepDir = File(root, "grep_repo").apply { mkdirs() }
    File(grepDir, ".gitignore").writeText("*.ignored\nbuild/\n", StandardCharsets.UTF_8)
    val srcDir = File(grepDir, "src/main/kotlin/demo").apply { mkdirs() }
    val buildDir = File(grepDir, "build").apply { mkdirs() }
    File(buildDir, "generated.kt").writeText("val TARGET_TOKEN_999 = true\n".repeat(500), StandardCharsets.UTF_8)
    for (i in 1..300) {
        val f = File(srcDir, "Module$i.kt")
        val sb = StringBuilder(4096)
        sb.append("package demo\n")
        for (line in 1..80) {
            if (i % 15 == 0 && line == 42) {
                sb.append("fun handle$i() = \"TARGET_TOKEN_999_HIT_$i\"\n")
            } else {
                sb.append("fun helper_${i}_$line(x: Int): Int = x * $line + $i // filler comment abcdef\n")
            }
        }
        f.writeText(sb.toString(), StandardCharsets.UTF_8)
        if (i % 10 == 0) {
            File(srcDir, "skip_$i.ignored").writeText("TARGET_TOKEN_999\n".repeat(50), StandardCharsets.UTF_8)
        }
    }

    println("DATASET_READY|${root.absolutePath}|bigBytes=${bigFile.length()}|sessions=80|grepFiles=300")
}

private data class SampleMetrics(
    val wallMs: Double,
    val cpuMs: Double,
    val allocMB: Double,
    val gcCount: Long,
    val gcMs: Long,
    val workCount: Long,
    val bytesProcessed: Long,
    val errors: Long,
    val checksum: Long,
)

private fun currentThreadAllocatedBytes(): Long {
    val bean = ManagementFactory.getThreadMXBean()
    val sunBean = bean as? com.sun.management.ThreadMXBean ?: return -1L
    if (!sunBean.isThreadAllocatedMemorySupported) return -1L
    if (!sunBean.isThreadAllocatedMemoryEnabled) {
        runCatching { sunBean.isThreadAllocatedMemoryEnabled = true }
    }
    return sunBean.getThreadAllocatedBytes(Thread.currentThread().id)
}

private fun gcSnapshot(): Pair<Long, Long> {
    var count = 0L
    var timeMs = 0L
    for (gc in ManagementFactory.getGarbageCollectorMXBeans()) {
        if (gc.collectionCount >= 0) count += gc.collectionCount
        if (gc.collectionTime >= 0) timeMs += gc.collectionTime
    }
    return count to timeMs
}

private inline fun measureBenchmark(
    name: String,
    label: String,
    warmup: Int,
    measure: Int,
    byteMetric: String = "workload",
    crossinline block: () -> Triple<Long, Long, Pair<Long, Long>>, // (workCount, bytesProcessed, errors to checksum)
) {
    require(warmup >= 0 && measure > 0)
    val threadBean = ManagementFactory.getThreadMXBean()
    if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
        runCatching { threadBean.isThreadCpuTimeEnabled = true }
    }

    var blackhole = 0L
    repeat(warmup) {
        val r = block()
        blackhole = blackhole * 31 + r.third.second
    }

    val samples = ArrayList<SampleMetrics>(measure)
    repeat(measure) {
        val (gcCount0, gcMs0) = gcSnapshot()
        val alloc0 = currentThreadAllocatedBytes()
        val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
        val t0 = System.nanoTime()

        val (workCount, bytesProcessed, errCheck) = block()

        val t1 = System.nanoTime()
        val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
        val alloc1 = currentThreadAllocatedBytes()
        val (gcCount1, gcMs1) = gcSnapshot()

        val wallMs = (t1 - t0) / 1_000_000.0
        val cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0
        val allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0
        blackhole = blackhole * 31 + errCheck.second

        samples += SampleMetrics(
            wallMs = wallMs,
            cpuMs = cpuMs,
            allocMB = allocMB,
            gcCount = gcCount1 - gcCount0,
            gcMs = gcMs1 - gcMs0,
            workCount = workCount,
            bytesProcessed = bytesProcessed,
            errors = errCheck.first,
            checksum = errCheck.second,
        )
    }

    val sortedWall = samples.map { it.wallMs }.sorted()
    val medianWall = sortedWall[sortedWall.size / 2]
    val minWall = sortedWall.first()
    val maxWall = sortedWall.last()
    val medianCpu = samples.map { it.cpuMs }.sorted()[samples.size / 2]
    val medianAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
    val totalGcCount = samples.sumOf { it.gcCount }
    val totalGcMs = samples.sumOf { it.gcMs }
    val totalErrors = samples.sumOf { it.errors }
    val workPerIter = samples.last().workCount
    val bytesPerIter = samples.last().bytesProcessed
    val wallList = samples.joinToString(",") { String.format(Locale.US, "%.3f", it.wallMs) }

    println(
        String.format(
            Locale.US,
            "BENCH_RESULT|{\"name\":\"%s\",\"label\":\"%s\",\"runs\":%d,\"medianMs\":%.3f,\"minMs\":%.3f,\"maxMs\":%.3f,\"cpuMs\":%.3f,\"allocMB\":%.2f,\"gcCount\":%d,\"gcMs\":%d,\"workCount\":%d,\"bytes\":%d,\"byteMetric\":\"%s\",\"errors\":%d,\"checksum\":%d,\"samples\":[%s]}",
            name,
            label,
            measure,
            medianWall,
            minWall,
            maxWall,
            medianCpu,
            medianAlloc,
            totalGcCount,
            totalGcMs,
            workPerIter,
            bytesPerIter,
            byteMetric,
            totalErrors,
            blackhole,
            wallList,
        ),
    )
}

private fun runAllBenchmarks(root: File, label: String, warmup: Int, measure: Int) = runBlocking {
    val fs = defaultFileSystem()

    // 1. ReadTool paginated read on 100k-line file (25 reads per iteration)
    val positioned = requireNotNull(fs.positionedFiles())
    val measuredFs = object : FileSystem by fs, PositionedFiles by positioned {
        var bytes = 0L
        override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
            positioned.readChunks(path, offset, buffer) { count ->
                bytes += count
                consume(count)
            }
        }
    }
    val readTool = ReadTool(root.absolutePath, measuredFs)
    val readParams = buildJsonObject {
        put("path", "huge_100k.kt")
        put("offset", 1)
        put("limit", 50)
    }
    measureBenchmark("read_tool_100k_page", label, warmup, measure, "positionedReadBytes") {
        measuredFs.bytes = 0L
        var err = 0L
        var chk = 0L
        runBlocking {
            repeat(25) {
                val res = readTool.execute("r-$it", readParams) {}
                val text = (res.content.firstOrNull() as? TextContent)?.text.orEmpty()
                if ("entry_1 =" !in text || "entry_50 =" !in text || "entry_51 =" in text) err++
                chk = chk * 31L + text.length
            }
        }
        Triple(25L, measuredFs.bytes, err to chk)
    }

    // 2. SessionManager.continueRecent across 80 real JSONL session files (5 scans per iteration)
    val sessDir = File(root, "sessions").absolutePath
    val workspaceDir = File(root, "workspace").absolutePath
    val sessionSizes = File(sessDir).listFiles().orEmpty().associate { it.absolutePath to it.length() }
    measureBenchmark("session_continue_recent_80", label, warmup, measure, "openedJsonlBytes") {
        var openedBytes = 0L
        var err = 0L
        var chk = 0L
        repeat(5) {
            val sm = SessionManager.continueRecent(workspaceDir, sessDir, fs)
            val msgs = sm.buildSessionContext().messages
            if (msgs.size != 40 || sm.getSessionId() != "sess-80") err++
            openedBytes += sessionSizes.getValue(requireNotNull(sm.getSessionFile()))
            chk = chk * 31L + msgs.size
        }
        Triple(5L, openedBytes, err to chk)
    }

    // 3. applyEditsToNormalizedContent on 5,000-line file with 2 localized edits (20 ops per iteration)
    val base5k = (1..5_000).joinToString("\n") { "fun computedValue$it(input: Int): Int = input + $it // line-padding-0123456789" }
    val edits5k = listOf(
        TextEdit("fun computedValue25(input: Int): Int = input + 25 // line-padding-0123456789", "fun computedValue25(input: Int): Int = input * 25 // edited"),
        TextEdit("fun computedValue4200(input: Int): Int = input + 4200 // line-padding-0123456789", "fun computedValue4200(input: Int): Int = input * 4200 // edited\nval addedLine = 4200"),
    )
    val editDiffClass = Class.forName("dev.pik.coding.tools.EditDiffKt")
    val editMethod4 = runCatching {
        editDiffClass.getMethod("applyEditsToNormalizedContent", String::class.java, List::class.java, String::class.java, Boolean::class.javaPrimitiveType)
    }.getOrNull()
    val editMethod3 = if (editMethod4 == null) {
        editDiffClass.getMethod("applyEditsToNormalizedContent", String::class.java, List::class.java, String::class.java)
    } else {
        null
    }
    measureBenchmark("edit_diff_5k_lines", label, warmup, measure) {
        var err = 0L
        var chk = 0L
        repeat(20) {
            val applied = (if (editMethod4 != null) {
                editMethod4.invoke(null, base5k, edits5k, "LargeFile.kt", true)
            } else {
                editMethod3!!.invoke(null, base5k, edits5k, "LargeFile.kt")
            }) as AppliedEditsResult
            if (applied.firstChangedLine != 25 || "addedLine" !in applied.diff) err++
            chk = chk * 31L + applied.diff.length
        }
        Triple(20L, base5k.length.toLong() * 20L, err to chk)
    }

    // 4. truncateTail on 5 MB (~60,000-line) output string (10 ops per iteration)
    val bigTail = buildString(5_200_000) {
        for (i in 1..60_000) {
            append("log-line-").append(i).append("-0123456789abcdefghijklmnopqrstuvwxyz-状态正常🚀-tail-bench\n")
        }
    }
    val bigTailBytes = bigTail.encodeToByteArray().size.toLong()
    measureBenchmark("truncate_tail_5mb", label, warmup, measure) {
        var err = 0L
        var chk = 0L
        repeat(10) {
            val tr = truncateTail(bigTail, 2000, 50_000)
            if (tr.totalLines != 60_000 || tr.outputBytes > 50_000 || "log-line-60000-" !in tr.content) err++
            chk = chk * 31L + tr.outputBytes + tr.outputLines
        }
        Triple(10L, bigTailBytes * 10L, err to chk)
    }

    // 5. GrepTool across 300 real files with .gitignore (5 searches per iteration)
    val grepRepo = File(root, "grep_repo").absolutePath
    val grepTool = GrepTool(grepRepo, fs)
    val grepParams = buildJsonObject {
        put("pattern", "TARGET_TOKEN_999")
        put("literal", true)
        put("context", 2)
    }
    val grepBytes = File(root, "grep_repo/src/main/kotlin/demo").listFiles()?.sumOf { it.length() } ?: 0L
    measureBenchmark("grep_300_files", label, warmup, measure, "sourceDatasetBytes") {
        var err = 0L
        var chk = 0L
        runBlocking {
            repeat(5) {
                val res = grepTool.execute("g-$it", grepParams) {}
                val text = (res.content.firstOrNull() as? TextContent)?.text.orEmpty()
                if ("TARGET_TOKEN_999_HIT_15" !in text || "skip_" in text || "generated.kt" in text) err++
                chk = chk * 31L + text.length
            }
        }
        Triple(5L * 300L, grepBytes * 5L, err to chk)
    }

    // 6. SchemaValidator validating 25,000 complex nested tool-call payloads
    val schema = PikAiJson.parseToJsonElement(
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
        """
        {
          "path": "src/main/kotlin/App.kt",
          "mode": "replace",
          "dryRun": false,
          "maxLines": 500,
          "edits": [
            { "oldText": "val a = 1", "newText": "val a = 2" },
            { "oldText": "val b = 3", "newText": "val b = 4" }
          ]
        }
        """.trimIndent(),
    )
    val invalidPayload = PikAiJson.parseToJsonElement("""{"path":"","mode":"bad","edits":[]}""")
    val compiledSchema = compileSchema(schema)
    val payloadBytes = 24750L * validPayload.toString().length + 250L * invalidPayload.toString().length
    measureBenchmark("schema_validate_25k", label, warmup, measure, "compactJsonBytes") {
        var err = 0L
        var chk = 0L
        repeat(25_000) { i ->
            val r = compiledSchema.validate(if (i % 100 == 0) invalidPayload else validPayload)
            val expectOk = i % 100 != 0
            if ((r is ParseResult.Ok) != expectOk) err++
            chk += if (r is ParseResult.Ok) 1L else 2L
        }
        Triple(25_000L, payloadBytes, err to chk)
    }

    // 7. SseDecoder streaming ~10 MB of realistic SSE events in 256-byte chunks
    val sseStreamBytes = buildString(10_500_000) {
        for (i in 1..45_000) {
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"token_").append(i).append("_你好世界_streaming_payload_0123456789\"}}\n\n")
        }
    }.encodeToByteArray()
    val sseCtor2 = runCatching {
        SseDecoder::class.java.getConstructor(Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    }.getOrNull()
    val sseCtor1 = if (sseCtor2 == null) {
        SseDecoder::class.java.getConstructor(Boolean::class.javaPrimitiveType)
    } else {
        null
    }
    measureBenchmark("sse_decode_10mb", label, warmup, measure) {
        val decoder = if (sseCtor2 != null) sseCtor2.newInstance(false, Int.MAX_VALUE) else sseCtor1!!.newInstance(false)
        var events = 0L
        var chk = 0L
        val chunkSize = 256
        val buf = ByteArray(chunkSize)
        var pos = 0
        while (pos < sseStreamBytes.size) {
            val len = minOf(chunkSize, sseStreamBytes.size - pos)
            sseStreamBytes.copyInto(buf, 0, pos, pos + len)
            val out = decoder.push(buf, len)
            for (ev in out) {
                events++
                chk += ev.data.length
            }
            pos += len
        }
        for (ev in decoder.end()) {
            events++
            chk += ev.data.length
        }
        val err = if (events == 45_000L) 0L else 1L
        Triple(events, sseStreamBytes.size.toLong(), err to chk)
    }

    // 8. parseStreamingJson progressive preview across 200 checkpoints of a 30 KB tool-call JSON
    val bigToolJson = buildString(32_000) {
        append("{\"path\":\"src/Service.kt\",\"content\":\"")
        repeat(600) { append("line $it: val x = \\\"hello world $it\\\"\\n") }
        append("\",\"mode\":\"overwrite\"}")
    }
    val prefixes = (1..200).map { step ->
        val cut = ((bigToolJson.length.toLong() * step) / 200L).toInt().coerceAtLeast(1)
        bigToolJson.substring(0, cut)
    }
    measureBenchmark("streaming_json_preview", label, warmup, measure) {
        var err = 0L
        var chk = 0L
        for (p in prefixes) {
            val obj = parseStreamingJson(p)
            chk += obj.size
            if (p.length == bigToolJson.length && obj["mode"]?.toString() != "\"overwrite\"") err++
        }
        Triple(prefixes.size.toLong(), prefixes.sumOf { it.length.toLong() }, err to chk)
    }

    // 9. JsonRpcLineReader feeding 25,000 JSON-RPC responses + 4 MB stderr bursts
    val mcpChunks = List(250) { batch ->
        buildString(16_384) {
            for (j in 0 until 100) {
                val id = batch * 100 + j + 1
                append("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"mcp-payload-$id-你好-0123456789abcdef"}]}}""")
                append('\n')
            }
        }
    }
    val stderrChunk = "stderr-warning-line-0123456789abcdef-abcdefghijklmnopqrstuvwxyz\n".repeat(256) // ~16 KB
    val mcpTotalBytes = mcpChunks.sumOf { it.encodeToByteArray().size.toLong() } + stderrChunk.length.toLong() * 250L
    measureBenchmark("mcp_line_reader_25k", label, warmup, measure) {
        var msgCount = 0L
        var err = 0L
        var chk = 0L
        val reader = JsonRpcLineReader(
            maxMessageBytes = 16 * 1024 * 1024,
            maxStderrBytes = 64 * 1024,
            onMessage = { m: JsonRpcMessage ->
                msgCount++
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
        if (msgCount != 25_000L || tail.length > 64 * 1024 || tail.isEmpty()) err++
        Triple(msgCount, mcpTotalBytes, err to (chk xor tail.length.toLong()))
    }

    // 10. TUI 1,000-frame live differential render + ANSI width/wrap stress
    val baseLines = List(38) { idx ->
        "${AnsiColors.fg256(39)}[line-$idx]${AnsiColors.RESET} ${AnsiColors.bold("Status")}: processing 中文内容 & ANSI 🚀 padding $idx"
    }
    val wrapSample = "${AnsiColors.fg256(214)}Warning:${AnsiColors.RESET} This is a styled multi-word paragraph with 中文字符 and 🚀 emoji that wraps cleanly across 100 terminal columns without losing active ANSI colors."
    measureBenchmark("tui_diff_render_1000f", label, warmup, measure, "terminalUtf8Bytes") {
        val termScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var err = 0L
        var chk = 0L
        try {
            val vt = VirtualTerminal(120, 40, true)
            val tui = TUI(vt, TuiMode.REGULAR, false, termScope)
            var frame = 0
            val comp = object : Component {
                override fun render(width: Int): List<String> {
                    val out = ArrayList<String>(40)
                    out.addAll(baseLines)
                    out.addAll(wrapTextWithAnsi("$wrapSample [frame=$frame]", width).take(2))
                    return out
                }
            }
            tui.addChild(comp)
            tui.start()
            repeat(1_000) { f ->
                frame = f
                tui.renderNow(false)
                chk += visibleWidth(baseLines[f % baseLines.size])
            }
            val writtenLen = vt.writes.sumOf { utf8ByteLength(it).toLong() }
            if (writtenLen == 0L) err++
            chk = chk xor writtenLen
            tui.stop()
            Triple(1_000L, writtenLen, err to chk)
        } finally {
            termScope.cancel()
        }
    }

    // 11. Wave 1: Markdown live streaming 500 deltas + render(100) after every delta
    val mdDeltas = buildList(500) {
        for (i in 1..500) {
            when {
                i % 50 == 1 -> add("\n## Section $i — 架构与性能分析\n\n")
                i % 25 == 0 -> add("\n```kotlin\nfun step$i(x: Int) = x * $i\n```\n\n")
                i % 5 == 0 -> add("- Bullet item $i: streaming **Markdown** chunk with `inlineCode($i)` and 中文说明.\n")
                else -> add("Token $i explains incremental block caching and ANSI wrapping behavior. ")
            }
        }
    }
    val mdTotalBytes = mdDeltas.sumOf { it.encodeToByteArray().size.toLong() }
    val mdDefaultTheme = run {
        val ctor = MarkdownTheme::class.java.declaredConstructors.first {
            it.parameterTypes.lastOrNull()?.name == "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        val params = Array<Any?>(ctor.parameterCount) { null }
        params[ctor.parameterCount - 2] = -1
        ctor.newInstance(*params) as MarkdownTheme
    }
    val mdAppendMethod = runCatching {
        Markdown::class.java.getMethod("appendText", String::class.java)
    }.getOrNull()
    measureBenchmark("markdown_stream_500_deltas", label, warmup, measure) {
        val md = Markdown("", 0, 0, mdDefaultTheme, null)
        var err = 0L
        var chk = 0L
        var lastLineCount = 0
        if (mdAppendMethod != null) {
            for (d in mdDeltas) {
                mdAppendMethod.invoke(md, d)
                val rendered = md.render(100)
                lastLineCount = rendered.size
                chk += lastLineCount
            }
        } else {
            val sb = StringBuilder(mdTotalBytes.toInt())
            for (d in mdDeltas) {
                sb.append(d)
                md.setText(sb.toString())
                val rendered = md.render(100)
                lastLineCount = rendered.size
                chk += lastLineCount
            }
        }
        if (lastLineCount < 200) err++
        Triple(mdDeltas.size.toLong(), mdTotalBytes, err to chk)
    }

    // 12. Wave 1: Incremental 100 KB tool-call JSON streaming preview across 500 chunks
    val toolJson100k = buildString(105_000) {
        append("{\"path\":\"src/LargeService.kt\",\"content\":\"")
        repeat(2_000) { append("line $it: val v$it = \\\"payload-$it-0123456789\\\"\\n") }
        append("\",\"mode\":\"overwrite\"}")
    }
    val jsonChunks500 = buildList(500) {
        val step = (toolJson100k.length + 499) / 500
        var pos = 0
        while (pos < toolJson100k.length) {
            val end = minOf(toolJson100k.length, pos + step)
            add(toolJson100k.substring(pos, end))
            pos = end
        }
    }
    val streamingParserClass = runCatching { Class.forName("dev.pik.ai.util.StreamingJsonParser") }.getOrNull()
    val parserAppend = streamingParserClass?.getMethod("append", String::class.java)
    val parserSnap = streamingParserClass?.getMethod("snapshotObject", Boolean::class.javaPrimitiveType)
    measureBenchmark("streaming_tool_json_100kb", label, warmup, measure) {
        var err = 0L
        var chk = 0L
        var lastObj: JsonObject = JsonObject(emptyMap())
        if (streamingParserClass != null && parserAppend != null && parserSnap != null) {
            val parser = streamingParserClass.getDeclaredConstructor().newInstance()
            for (chunk in jsonChunks500) {
                parserAppend.invoke(parser, chunk)
                lastObj = parserSnap.invoke(parser, false) as JsonObject
                chk += lastObj.size
            }
            lastObj = parserSnap.invoke(parser, true) as JsonObject
        } else {
            val sb = StringBuilder(toolJson100k.length)
            for (chunk in jsonChunks500) {
                sb.append(chunk)
                lastObj = parseStreamingJson(sb.toString())
                chk += lastObj.size
            }
        }
        if (lastObj["mode"]?.toString() != "\"overwrite\"") err++
        Triple(jsonChunks500.size.toLong(), toolJson100k.length.toLong(), err to chk)
    }

    // 13. Wave 1: SessionManager.list() repeated metadata listing across 80 real JSONL files
    val primed = SessionManager.list(sessDir, fs).associateBy { it.path }
    measureBenchmark("session_list_80_cached", label, warmup, measure, "reparsedJsonlBytes") {
        var reparsed = 0L
        var err = 0L
        var chk = 0L
        repeat(10) {
            val list = SessionManager.list(sessDir, fs)
            if (list.size != 80) err++
            for (info in list) if (info !== primed[info.path]) reparsed += sessionSizes.getValue(info.path)
            chk = chk * 31L + list.size
        }
        Triple(10L, reparsed, err to chk)
    }

    // 14. Batch 1: Adversarial unterminated ANSI CSI/OSC burst (15,000 repeats each)
    val oscBurst15k = "\u001B]".repeat(15_000)
    val csiBurst15k = "\u001B[".repeat(15_000)
    val ansiBurstBytes = (oscBurst15k.length + csiBurst15k.length).toLong()
    measureBenchmark("ansi_unterminated_burst_15k", label, warmup, measure) {
        val w1 = visibleWidth(oscBurst15k)
        val w2 = visibleWidth(csiBurst15k)
        val err = if (w1 <= 0 || w2 <= 0) 1L else 0L
        Triple(30_000L, ansiBurstBytes, err to (w1.toLong() * 31L + w2.toLong()))
    }

    // 15. Batch 1: Adversarial unmatched '[' Markdown inline bracket bomb (10,000 repeats)
    val bracketBomb10k = "[".repeat(10_000) + "]"
    measureBenchmark("markdown_unmatched_brackets_10k", label, warmup, measure) {
        val lines = Markdown(bracketBomb10k, 0, 0, mdDefaultTheme, null).render(100)
        val err = if (lines.isEmpty()) 1L else 0L
        Triple(10_000L, bracketBomb10k.length.toLong(), err to lines.size.toLong())
    }

    // 16. Batch 2: Streaming 400-delta Markdown bullet list containing '|' (pipe list cliff)
    val pipeListDeltas = List(400) { i -> "- step ${i + 1}: run `cmd | grep ${i + 1}` or check alpha | beta\n" }
    val pipeListBytes = pipeListDeltas.sumOf { it.length.toLong() }
    measureBenchmark("markdown_stream_pipes_list_400", label, warmup, measure) {
        val md = Markdown("", 1, 0, mdDefaultTheme, null)
        var chk = 0L
        var lastCount = 0
        if (mdAppendMethod != null) {
            for (d in pipeListDeltas) {
                mdAppendMethod.invoke(md, d)
                val r = md.render(100)
                lastCount = r.size
                chk += lastCount
            }
        } else {
            val sb = StringBuilder(pipeListBytes.toInt())
            for (d in pipeListDeltas) {
                sb.append(d)
                md.setText(sb.toString())
                val r = md.render(100)
                lastCount = r.size
                chk += lastCount
            }
        }
        val err = if (lastCount < 400) 1L else 0L
        Triple(400L, pipeListBytes, err to chk)
    }

    // 17. Batch 2: TUI REGULAR 150-frame live stream beneath 200 historical children (~4,000 lines)
    val histTexts = List(200) { idx ->
        (1..20).joinToString("\n") { j -> "history-msg-$idx-line-$j: payload 0123456789abcdef" }
    }
    val histBytes = histTexts.sumOf { it.length.toLong() }
    measureBenchmark("tui_regular_4k_history_stream_150f", label, warmup, measure, "initialHistoryBytes") {
        val termScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var err = 0L
        var chk = 0L
        try {
            val vt = VirtualTerminal(100, 30, true)
            val tui = TUI(vt, TuiMode.REGULAR, false, termScope)
            for (h in histTexts) tui.addChild(Text(h))
            val live = Markdown("", 1, 0, mdDefaultTheme, null)
            tui.addChild(live)
            tui.start()
            tui.renderNow(false)
            val liveBuf = StringBuilder()
            repeat(150) { f ->
                val d = "- streaming token frame $f: incremental regular diff\n"
                if (mdAppendMethod != null) {
                    mdAppendMethod.invoke(live, d)
                } else {
                    liveBuf.append(d)
                    live.setText(liveBuf.toString())
                }
                tui.renderNow(false)
                chk += vt.getRenderedLines().size
            }
            if (vt.getRenderedLines().size < 4_000) err++
            tui.stop()
            Triple(150L, histBytes, err to chk)
        } finally {
            termScope.cancel()
        }
    }

    // 18. Batch 2: Editor 30k-char ASCII nav/backspace + 30k-line bracketed paste + 2k-line windowed render
    val editorLongLine = "a".repeat(30_000)
    val editorHugePaste = "\u001B[200~" + (1..30_000).joinToString("\n") { "line-$it" } + "\u001B[201~"
    val editor2kDoc = (1..2_000).joinToString("\n") { "row-$it: sample editor content" }
    val editorBytes = (editorLongLine.length + editorHugePaste.length + editor2kDoc.length).toLong()
    measureBenchmark("editor_30k_line_nav_and_paste", label, warmup, measure) {
        val editor = Editor().apply { focused = true }
        var err = 0L
        var chk = 0L
        editor.setText(editorLongLine)
        repeat(200) {
            editor.handleInput("\u001B[D")
            editor.handleInput("\u007F")
        }
        if (editor.getText().length != 29_800) err++
        chk += editor.getText().length
        editor.clear()
        editor.handleInput(editorHugePaste)
        if (!editor.getText().startsWith("[paste #1 +30000 lines]")) err++
        chk += editor.getText().length
        editor.setText(editor2kDoc)
        repeat(25) {
            editor.handleInput("\u001B[A")
            chk += editor.render(80).size
        }
        Triple(226L, editorBytes, err to chk)
    }

    // 19. Batch 2: SchemaValidator 10k parse(coerce=true) + errors() on 80-variant $ref+allOf tagged oneOf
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
    val unionBytes = (0 until 80).sumOf { i ->
        (if (i % 10 == 0) refUnionBadPayload else refUnionPayloads[i]).toString().length.toLong()
    } * 125
    measureBenchmark("schema_ref_allof_tagged_union_10k", label, warmup, measure, "compactJsonBytes") {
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
        Triple(10_000L, unionBytes, err to chk)
    }

    // 20. Batch 2: SchemaValidator 10k parse(coerce=true) on 1,000-member enum
    val enum1kSchema = JsonObject(mapOf("enum" to JsonArray((0 until 1_000).map { JsonPrimitive(it.toString()) })))
    val enum1kValidator = compileSchema(enum1kSchema, CompileOptions(coerce = true))
    val enumHitInputs = List(1_000) { JsonPrimitive(it) }
    val enumMissInput = JsonPrimitive(999_999)
    val enumBytes = enumHitInputs.indices.sumOf { i ->
        (if (i % 2 == 0) enumHitInputs[i] else enumMissInput).toString().length.toLong()
    } * 10
    measureBenchmark("schema_large_enum_coerce_10k", label, warmup, measure, "compactJsonBytes") {
        var err = 0L
        var chk = 0L
        repeat(10_000) { i ->
            val r = if (i % 2 == 0) {
                enum1kValidator.parse(enumHitInputs[i % 1_000])
            } else {
                enum1kValidator.parse(enumMissInput)
            }
            val expectOk = i % 2 == 0
            if ((r is ParseResult.Ok) != expectOk) err++
            chk += if (r is ParseResult.Ok) 1L else 2L
        }
        Triple(10_000L, enumBytes, err to chk)
    }

    // 21. Batch 1: Collapsed 10,000-line diff rendering (50 ops per iteration)
    val hugeDiff10k = buildString(650_000) {
        append("@@ -1,5000 +1,5000 @@\n")
        for (i in 1..5_000) {
            append("-val oldItem_$i = computeLegacyValue($i, \"alpha_beta_gamma\")\n")
            append("+val newItem_$i = computeOptimizedValue($i, \"alpha_delta_gamma\")\n")
        }
    }
    measureBenchmark("tool_diff_collapsed_10k_lines", label, warmup, measure) {
        var err = 0L
        var chk = 0L
        repeat(50) {
            val out = ToolRenderers.renderInlineColoredDiff(hugeDiff10k, maxLines = 12)
            if (out.isEmpty() || "more diff lines" !in out) err++
            chk = chk * 31L + out.length
        }
        Triple(50L, hugeDiff10k.length.toLong() * 50L, err to chk)
    }

    // 22. ModelSelectorModal 500-model fuzzy search + Effort slider sweep + 200 rendered frames
    val selectorItems500 = List(500) { i ->
        val (prov, id, api, reasoning) = when (i % 4) {
            0 -> listOf("openai", "gpt-6.2-sol-$i", KnownApi.OPENAI_RESPONSES, true)
            1 -> listOf("anthropic", "claude-opus-4-6-$i", KnownApi.ANTHROPIC_MESSAGES, true)
            2 -> listOf("google", "gemini-2.5-pro-$i", KnownApi.GOOGLE_GENERATIVE_AI, true)
            else -> listOf("openai", "gpt-4.1-std-$i", KnownApi.OPENAI_RESPONSES, false)
        }
        ModelSelectorItem(
            model = Model(
                id = id as String,
                name = "Model $id",
                api = api as String,
                provider = prov as String,
                baseUrl = "https://bench.local",
                reasoning = reasoning as Boolean,
                contextWindow = 200_000,
                maxTokens = 64_000,
            ),
            isCurrent = i == 0,
            isDefault = i == 1,
            isAvailable = i % 2 == 0,
        )
    }
    measureBenchmark("model_selector_500_effort_200f", label, warmup, measure, "renderedUtf8Bytes") {
        var err = 0L
        var chk = 0L
        var renderedBytes = 0L
        val modal = ModelSelectorModal(
            items = selectorItems500,
            initialEffort = ThinkingLevel.MEDIUM,
            maxVisibleProvider = { 8 },
            onApply = { _, _ -> },
            onSaveDefault = { _, _ -> },
            onCancel = {},
        )
        val benchWidths = intArrayOf(44, 60, 80, 100)
        repeat(200) { f ->
            when (f % 10) {
                0 -> modal.handleInput("o")
                1 -> modal.handleInput("p")
                2 -> modal.handleInput("u")
                3 -> modal.handleInput("s")
                4 -> modal.handleInput("\u001B[C") // Effort right
                5 -> modal.handleInput("\u001B[D") // Effort left
                6 -> modal.handleInput("\u001B[B") // Down
                7 -> modal.handleInput("\t") // Scope toggle
                8 -> modal.handleInput("\u001B[Z") // Shift+Tab effort cycle
                else -> {
                    modal.handleInput("\u0015") // Ctrl+U clear
                    if (modal.getScope().name != "ALL") modal.handleInput("\t")
                }
            }
            val w = benchWidths[f % benchWidths.size]
            val lines = modal.render(w)
            if (lines.size < 6) err++
            for (ln in lines) {
                renderedBytes += utf8ByteLength(ln)
                chk = chk * 31L + ln.length
            }
        }
        Triple(200L, renderedBytes, err to chk)
    }

    // 23. End-to-end InteractiveMode /model open -> filter -> Effort sweep -> Enter/Ctrl+S (25 full cycles on 126x32 split workspace)
    measureBenchmark("interactive_model_selector_e2e_25", label, warmup, measure, "terminalUtf8Bytes") {
        var err = 0L
        var chk = 0L
        var writtenBytes = 0L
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
                repeat(25) { cycle ->
                    mode.editor.setText("/model")
                    vt.sendInput("\r")
                    if (cycle % 2 == 0) {
                        vt.sendText("opus-4-6")
                        vt.sendInput("\u001B[C") // Effort right
                        vt.sendInput("\r") // Apply
                        if (session.model.id != "claude-opus-4-6") err++
                    } else {
                        vt.sendText("gpt-6.2-sol")
                        vt.sendInput("\u001B[D") // Effort left
                        vt.sendInput("\u0013") // Ctrl+S save default
                        if (session.model.id != "gpt-6.2-sol" || settings.getDefaultModel() != "gpt-6.2-sol") err++
                    }
                    chk = chk * 31L + session.thinkingLevel.ordinal + vt.getRenderedLines().size
                }
            } finally {
                mode.requestExit()
                runBlocking { job.await() }
                session.dispose()
            }
            writtenBytes = vt.writes.sumOf { utf8ByteLength(it).toLong() }
            if (writtenBytes == 0L) err++
        } finally {
            benchScope.cancel()
        }
        Triple(25L, writtenBytes, err to chk)
    }
}

private fun runPasteAndMultimodalBenchmarks(label: String, warmup: Int, measure: Int) {
    // 1. Paste sanitizer on 200 x 50KB dirty ANSI + CSI-u + CRLF + control-char payloads (~10 MB/iter)
    val dirtyLine = "\u001B[38;5;208mfun handle(x: Int)\u001B[0m = x\t\u001B[13;5u// note\u0007\u007F\r\n"
    val dirty50k = dirtyLine.repeat(50_000 / dirtyLine.length + 1)
    val dirtyBytes = dirty50k.encodeToByteArray().size.toLong()
    measureBenchmark("paste_sanitize_dirty_50kb_200", label, warmup, measure, "inputUtf8Bytes") {
        var err = 0L
        var chk = 0L
        repeat(200) {
            val clean = sanitizePastedText(dirty50k, multiline = true)
            if (clean.isEmpty() || '\u001B' in clean || '\r' in clean || '\u0007' in clean) err++
            chk = chk * 31L + clean.length
        }
        Triple(200L, dirtyBytes * 200L, err to chk)
    }

    // 2. Paste sanitizer on 200 x 50KB clean UTF-8 source text (~10 MB/iter)
    val cleanLine = "val recordItem = computePipelineValue(input = \"alpha_beta_gamma\", count = 42)\n"
    val clean50k = cleanLine.repeat(50_000 / cleanLine.length + 1)
    val cleanBytes = clean50k.encodeToByteArray().size.toLong()
    measureBenchmark("paste_sanitize_clean_50kb_200", label, warmup, measure, "inputUtf8Bytes") {
        var err = 0L
        var chk = 0L
        repeat(200) {
            val clean = sanitizePastedText(clean50k, multiline = true)
            if (clean.length != clean50k.length) err++
            chk = chk * 31L + clean.length
        }
        Triple(200L, cleanBytes * 200L, err to chk)
    }

    // 3. Multimodal path extraction (2,000 mixed Explorer/PowerShell/POSIX/file:// URI/prose queries)
    val pathFs = InMemoryFileSystem("/ws").apply {
        writeBytes("/ws/My Shot.png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        writeText("/ws/notes 1.kt", "fun main() = Unit")
        writeBytes("/ws/截图 1.png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        writeText("/ws/README", "readme")
    }
    val pathInputs = arrayOf(
        "\"/ws/My Shot.png\"\n\"/ws/notes 1.kt\"",
        "& '/ws/My Shot.png'",
        "/ws/My\\ Shot.png /ws/notes\\ 1.kt",
        "file:///ws/%E6%88%AA%E5%9B%BE%201.png\nfile:///ws/notes%201.kt",
        "plain prose mentioning README and /ws/My Shot.png",
    )
    val pathBytesPerCycle = pathInputs.sumOf { it.encodeToByteArray().size.toLong() }
    measureBenchmark("multimodal_path_extract_2k", label, warmup, measure, "inputUtf8Bytes") {
        var err = 0L
        var chk = 0L
        repeat(400) {
            for (idx in pathInputs.indices) {
                val res = extractPastedFilePaths(pathInputs[idx], "/ws", pathFs, homeDir = "/home/user")
                val expectedSize = when (idx) {
                    0, 2, 3 -> 2
                    1 -> 1
                    else -> 0
                }
                if (res.size != expectedSize) err++
                chk = chk * 31L + res.size
            }
        }
        Triple(2_000L, pathBytesPerCycle * 400L, err to chk)
    }

    // 4. Pure-Kotlin magic-byte sniffing + dimension parsing (50,000 mixed headers)
    val hdrPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
        0, 0, 5, 0, 0, 0, 2, 0xD0.toByte(), 8, 2, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0,
    )
    val hdrJpg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, 2, 0x58, 3, 0x20, 1, 1, 0x11, 0,
        0xFF.toByte(), 0xD9.toByte(),
    )
    val hdrWebp = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 22, 0, 0, 0,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
        'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'X'.code.toByte(), 10, 0, 0, 0,
        0, 0, 0, 0, 0xFF.toByte(), 0x03, 0, 0xFF.toByte(), 0x02, 0,
    )
    val hdrBmp = byteArrayOf(
        'B'.code.toByte(), 'M'.code.toByte(), 54, 0, 0, 0, 0, 0, 0, 0, 54, 0, 0, 0,
        40, 0, 0, 0, 0x80.toByte(), 0x02, 0, 0, 0xE0.toByte(), 0x01, 0, 0, 1, 0, 24, 0,
    )
    val hdrPdf = "%PDF-1.7\n1 0 obj".encodeToByteArray()
    val hdrCorpus = arrayOf(hdrPng, hdrJpg, hdrWebp, hdrBmp, hdrPdf)
    val hdrBytesPerCycle = hdrCorpus.sumOf { it.size.toLong() }
    measureBenchmark("image_sniff_dims_50k", label, warmup, measure, "headerBytes") {
        var err = 0L
        var chk = 0L
        repeat(10_000) {
            for (idx in hdrCorpus.indices) {
                val sniff = sniffImageFormat(hdrCorpus[idx])
                if (idx < 4) {
                    val sup = sniff as? ImageSniffResult.Supported
                    val dims = sup?.let { parseImageDimensions(hdrCorpus[idx], it.mimeType) }
                    if (sup == null || dims == null || dims.first <= 0 || dims.second <= 0) err++
                    chk = chk * 31L + (dims?.first ?: 0) + (dims?.second ?: 0)
                } else {
                    if (sniff !is ImageSniffResult.Unsupported) err++
                    chk = chk * 31L + 7L
                }
            }
        }
        Triple(50_000L, hdrBytesPerCycle * 10_000L, err to chk)
    }

    // Generate real JVM BufferedImage payloads for normalization benchmarks
    fun makeRealImage(w: Int, h: Int, fmt: String, noisy: Boolean = false, alpha: Boolean = false): ByteArray {
        val type = if (alpha && fmt == "png") java.awt.image.BufferedImage.TYPE_INT_ARGB else java.awt.image.BufferedImage.TYPE_INT_RGB
        val img = java.awt.image.BufferedImage(w, h, type)
        val g = img.createGraphics()
        try {
            g.color = java.awt.Color(20, 48, 96)
            g.fillRect(0, 0, w, h)
            g.color = java.awt.Color(240, 180, 40)
            g.fillOval(w / 6, h / 6, w / 2, h / 2)
        } finally {
            g.dispose()
        }
        if (noisy) {
            val rnd = java.util.Random(42L)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    img.setRGB(x, y, (0xFF shl 24) or (rnd.nextInt(256) shl 16) or (rnd.nextInt(256) shl 8) or rnd.nextInt(256))
                }
            }
        }
        val out = java.io.ByteArrayOutputStream()
        check(javax.imageio.ImageIO.write(img, fmt, out))
        return out.toByteArray()
    }

    val png720p = makeRealImage(1280, 720, "png")
    val bmp720p = makeRealImage(1280, 720, "bmp")
    val png4k = makeRealImage(3840, 2160, "png")
    val noisyAlphaPng = makeRealImage(800, 600, "png", noisy = true, alpha = true)

    // 5. Zero-copy fast path: 1,000 x 1280x720 PNGs through normalizeImageForModel
    measureBenchmark("image_normalize_fast_png_1k", label, warmup, measure, "imageBytes") {
        var err = 0L
        var chk = 0L
        repeat(1_000) {
            val res = normalizeImageForModel(png720p, "image/png")
            if (res == null || res.wasResized || res.wasConverted || res.width != 1280 || res.height != 720) err++
            chk = chk * 31L + (res?.bytes?.size ?: 0)
        }
        Triple(1_000L, png720p.size.toLong() * 1_000L, err to chk)
    }

    // 6. Heavy path: 5x (BMP 720p -> PNG + 4K 3840x2160 PNG -> 2000x1125 + noisy alpha PNG -> <=180KB JPEG)
    val heavyInputBytes = bmp720p.size.toLong() + png4k.size.toLong() + noisyAlphaPng.size.toLong()
    measureBenchmark("image_normalize_bmp_4k_jpeg_5", label, warmup, measure, "inputImageBytes") {
        var err = 0L
        var chk = 0L
        repeat(5) {
            val rBmp = normalizeImageForModel(bmp720p, "image/bmp")
            if (rBmp == null || rBmp.mimeType != "image/png" || !rBmp.wasConverted || rBmp.width != 1280) err++
            val r4k = normalizeImageForModel(png4k, "image/png", maxDimension = 2000)
            if (r4k == null || !r4k.wasResized || r4k.width != 2000 || r4k.height != 1125) err++
            val rComp = normalizeImageForModel(noisyAlphaPng, "image/png", maxDimension = 2000, maxBytes = 180_000)
            if (rComp == null || rComp.mimeType != "image/jpeg" || rComp.bytes.size > 180_000 || detectImageMimeTypeFromBytes(rComp.bytes) != "image/jpeg") err++
            chk = chk * 31L + (rBmp?.bytes?.size ?: 0) + (r4k?.bytes?.size ?: 0) + (rComp?.bytes?.size ?: 0)
        }
        Triple(15L, heavyInputBytes * 5L, err to chk)
    }

    // 7. End-to-end InteractiveMode multimodal paste (40 cycles: drag-drop PNG + text file + submit + render on 126x32 split)
    measureBenchmark("interactive_multimodal_paste_e2e_40", label, warmup, measure, "terminalUtf8Bytes") {
        var err = 0L
        var chk = 0L
        var writtenBytes = 0L
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val memFs = InMemoryFileSystem("/bench").apply {
                writeBytes("/bench/shot.png", png720p)
                writeText("/bench/App.kt", "fun render() = \"ok\"\n".repeat(12))
            }
            val visionModel = Model(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = "anthropic",
                baseUrl = "https://bench.local",
                reasoning = true,
                input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                contextWindow = 200_000,
                maxTokens = 8192,
            )
            var deliveredImages = 0
            var deliveredTurns = 0
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/bench",
                    agentDir = "/agent",
                    model = visionModel,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/bench", memFs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = memFs,
                    streamFn = { m, ctx, _ ->
                        val u = ctx.messages.filterIsInstance<UserMessage>().lastOrNull()
                        if (u != null) {
                            deliveredTurns++
                            deliveredImages += u.content.filterIsInstance<ImageContent>().size
                        }
                        AssistantMessageEventStream().apply {
                            val reply = AssistantMessage(
                                content = listOf(TextContent("ok")),
                                api = m.api,
                                provider = m.provider,
                                model = m.id,
                                stopReason = StopReason.STOP,
                            )
                            push(AssistantMessageEvent.Start(reply))
                            push(AssistantMessageEvent.Done(StopReason.STOP, reply))
                        }
                    },
                ),
            )
            val vt = VirtualTerminal(columns = 126, rows = 32, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    clipboardRead = { ClipboardPayload(image = ClipboardImage(png720p, "image/png")) },
                ),
                parentScope = benchScope,
            )
            val job = benchScope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            try {
                repeat(40) { i ->
                    vt.sendInput("${BRACKETED_PASTE_START}file:///bench/shot.png\n/bench/App.kt$BRACKETED_PASTE_END")
                    vt.sendInput("inspect-$i")
                    vt.sendInput("\r")
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while ((session.isBusy || deliveredTurns < i + 1) && System.nanoTime() < deadline) {
                        Thread.sleep(0, 200_000)
                    }
                    if (deliveredTurns < i + 1) err++
                    chk = chk * 31L + deliveredImages + vt.getRenderedLines().size
                }
                if (deliveredImages != 40) err++
            } finally {
                mode.requestExit(0)
                runBlocking { job.await() }
                session.dispose()
            }
            writtenBytes = vt.writes.sumOf { utf8ByteLength(it).toLong() }
            if (writtenBytes == 0L) err++
        } finally {
            benchScope.cancel()
        }
        Triple(40L, writtenBytes, err to chk)
    }
}
