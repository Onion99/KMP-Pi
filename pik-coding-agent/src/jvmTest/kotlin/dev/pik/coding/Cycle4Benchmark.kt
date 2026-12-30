package dev.pik.coding

import com.sun.net.httpserver.HttpServer
import dev.pik.agent.AgentMessage
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.OpenAiCompletionsApi
import dev.pik.ai.api.OpenAiSdkCompletionsApi
import dev.pik.ai.api.OpenAiSdkResponsesApi
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.isContextOverflow
import dev.pik.coding.messages.BashExecutionMessage
import dev.pik.coding.messages.CustomAppMessage
import dev.pik.coding.messages.convertCodingMessagesToLlm
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.exportSessionToHtml
import dev.pik.coding.tools.ReadTool
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.core.Component
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.agent.toAgentMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Reproducible JVM benchmark harness for Cycle 4 optimizations (binary-compatible with baseline `2ff8d2d`):
 * 1) OpenAI Java SDK client-pool & TCP keep-alive reuse under varying per-request apiKey/timeoutMs/maxRetries (24 requests)
 * 2) OpenAiCompletionsApi SSE stream with 2,000 chunks carrying empty `tool_calls: []`
 * 3) isContextOverflow combined regex scan across 10,000 non-matching 2 KB error messages
 * 4) ScrollView + ScrollHistory lazy ABSOLUTE mode scrolling across 4,000 entries (40 PageDown frames)
 * 5) Markdown code-block padding fast path (`paddingX = 2`) over 600-line fenced code block (20 renders)
 * 6) IndexedLineReader / ReadTool small-file memory & speed across 1,000 real 2 KB files
 * 7) SessionHtmlExport streaming zero-intermediate escaping on a 500-turn session (10 exports)
 * 8) convertCodingMessagesToLlm memoization over 500 custom messages x 20 turns
 */
object Cycle4Benchmark {
    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val workCount: Long,
        val errors: Long,
        val checksum: Long,
        val extra: String = "",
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
        block: () -> Pair<Triple<Long, Long, Long>, String>,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            val (r, _) = block()
            bh = bh * 31L + r.third
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val (res, extra) = block()
            val (work, err, chk) = res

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
                extra = extra,
            )
        }
        val sorted = samples.map { it.wallMs }.sorted()
        val medianWall = sorted[sorted.size / 2]
        val minWall = sorted.first()
        val maxWall = sorted.last()
        val medianCpu = samples.map { it.cpuMs }.sorted()[samples.size / 2]
        val medianAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
        val totalGc = samples.sumOf { it.gcCount }
        val totalErr = samples.sumOf { it.errors }
        val last = samples.last()
        val extraPart = if (last.extra.isNotEmpty()) "|${last.extra}" else ""
        println(
            String.format(
                Locale.US,
                "CYCLE4_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d%s",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, last.workCount, totalErr, bh, extraPart,
            ),
        )
    }

    private fun inspectPoolSize(api: Any): Int {
        val poolField = api.javaClass.getDeclaredField("clientPool").apply { isAccessible = true }
        val poolObj = poolField.get(api)
        val sizeMethod = poolObj.javaClass.declaredMethods.first { it.name == "size" || it.name.startsWith("size$") }
            .apply { isAccessible = true }
        return sizeMethod.invoke(poolObj) as Int
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val label = args.getOrElse(0) { "cycle4" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()

        // 1. OpenAI SDK pool & TCP keep-alive reuse across varying apiKey / timeoutMs / maxRetries
        val compSockets = ConcurrentHashMap.newKeySet<Int>()
        val respSockets = ConcurrentHashMap.newKeySet<Int>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        val compBytes = (
            """data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}""" + "\n\n" +
                """data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val respBytes = (
            """data: {"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m1","status":"in_progress","role":"assistant","content":[]}}""" + "\n\n" +
                """data: {"type":"response.output_text.delta","item_id":"m1","output_index":0,"content_index":0,"delta":"ok"}""" + "\n\n" +
                """data: {"type":"response.completed","response":{"id":"r1","object":"response","created_at":1,"status":"completed","model":"gpt-4o","output":[],"usage":{"input_tokens":3,"input_tokens_details":{"cached_tokens":0},"output_tokens":1,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":4}}}""" + "\n\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val emptyToolCallsBytes = buildString(256_000) {
            repeat(2_000) { i ->
                append("""data: {"id":"c1","choices":[{"index":0,"delta":{"content":"tok$i ","tool_calls":[]}}]}""")
                append("\n\n")
            }
            append("""data: {"id":"c1","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
            append("\n\ndata: [DONE]\n\n")
        }.toByteArray(StandardCharsets.UTF_8)
        server.createContext("/v1/chat/completions") { ex ->
            compSockets.add(ex.remoteAddress.port)
            ex.requestBody.readAllBytes()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, compBytes.size.toLong())
            ex.responseBody.use { it.write(compBytes) }
        }
        server.createContext("/v1/responses") { ex ->
            respSockets.add(ex.remoteAddress.port)
            ex.requestBody.readAllBytes()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, respBytes.size.toLong())
            ex.responseBody.use { it.write(respBytes) }
        }
        server.createContext("/empty-tc/chat/completions") { ex ->
            ex.requestBody.readAllBytes()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, emptyToolCallsBytes.size.toLong())
            ex.responseBody.use { it.write(emptyToolCallsBytes) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            val compModel = Model("gpt-4o", "GPT-4o", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, baseUrl)
            val respModel = compModel.copy(api = KnownApi.OPENAI_RESPONSES)
            val ctx = Context(messages = listOf(UserMessage("hi")))

            bench("openai_sdk_pool_varying_auth_timeout_24", label, warmup, runs) {
                runBlocking {
                    compSockets.clear()
                    respSockets.clear()
                    val reg = ApiRegistry(scope = this, useOfficialSdks = true)
                    var err = 0L
                    var chk = 0L
                    var poolTotal = 0
                    try {
                        for (i in 1..12) {
                            val r1 = reg.complete(compModel, ctx, SimpleStreamOptions(apiKey = "sk-a-$i", timeoutMs = 4000L + i * 250L, maxRetries = i % 3))
                            if (r1.stopReason != StopReason.STOP) err++
                            chk = chk * 31L + r1.textContent().length
                            val r2 = reg.complete(respModel, ctx, SimpleStreamOptions(apiKey = "sk-b-$i", timeoutMs = 4000L + i * 250L, maxRetries = i % 3))
                            if (r2.stopReason != StopReason.STOP) err++
                            chk = chk * 31L + r2.textContent().length
                        }
                        poolTotal = inspectPoolSize(reg.get(KnownApi.OPENAI_COMPLETIONS) as OpenAiSdkCompletionsApi) +
                            inspectPoolSize(reg.get(KnownApi.OPENAI_RESPONSES) as OpenAiSdkResponsesApi)
                    } finally {
                        reg.close()
                    }
                    Triple(24L, err, chk) to "poolTotal=$poolTotal|tcpConns=${compSockets.size + respSockets.size}"
                }
            }

            // 2. OpenAiCompletionsApi SSE stream with 2,000 chunks containing empty `tool_calls: []`
            val ktorReg = ApiRegistry(scope = this, useOfficialSdks = false)
            val emptyTcModel = Model(
                id = "gpt-4o",
                name = "GPT-4o",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                baseUrl = "http://127.0.0.1:${server.address.port}/empty-tc",
            )
            try {
                bench("openai_completions_empty_tool_calls_2k", label, warmup, runs) {
                    runBlocking {
                        val res = ktorReg.complete(emptyTcModel, ctx, SimpleStreamOptions(apiKey = "sk-bench"))
                        val err = if (res.stopReason != StopReason.STOP) 1L else 0L
                        val txt = res.textContent()
                        Triple(2_000L, err, txt.length.toLong()) to "blocks=${res.content.size}"
                    }
                }
            } finally {
                ktorReg.close()
            }
        } finally {
            server.stop(0)
            exec.shutdownNow()
        }

        // 3. isContextOverflow regex scan on 10,000 non-matching 2 KB provider error strings
        val nonMatchErrors = List(64) { i ->
            AssistantMessage(
                content = emptyList(),
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                model = "gpt-4o",
                stopReason = StopReason.ERROR,
                errorMessage = "Transient gateway error #$i: upstream worker timed out while streaming chunk payload " + "x".repeat(1800),
            )
        }
        bench("overflow_regex_non_match_10k_x2kb", label, warmup, runs) {
            var chk = 0L
            var err = 0L
            repeat(10_000) { i ->
                val matched = isContextOverflow(nonMatchErrors[i and 63])
                if (matched) err++
                chk = chk * 31L + if (matched) 1L else 2L
            }
            Triple(10_000L, err, chk) to ""
        }

        // 4. ScrollView + ScrollHistory ABSOLUTE mode scrolling over 4,000 entries (40 frames)
        bench("scroll_view_absolute_4k_entries_40f", label, warmup, runs) {
            var itemRenders = 0L
            val history = ScrollHistory()
            repeat(4_000) { idx ->
                history.addChild(
                    object : Component {
                        override fun render(width: Int): List<String> {
                            itemRenders++
                            return listOf("entry-$idx: conversation turn payload line for scrolling benchmark")
                        }
                    },
                )
            }
            val sv = ScrollView(child = history, follow = ScrollFollow.END)
            sv.scrollToStart()
            var chk = 0L
            repeat(40) { _ ->
                val lines = renderLayoutFrame(sv, width = 90, height = 28).lines
                chk = chk * 31L + lines.size + lines.first().length + lines.last().length
                sv.scrollBy(20)
            }
            Triple(40L, 0L, chk) to "itemRenders=$itemRenders"
        }

        // 5. Markdown code-block padding fast path (`paddingX = 2`) over 600-line fenced code block
        val bigCodeMd = buildString(64_000) {
            appendLine("```kotlin")
            repeat(600) { i ->
                appendLine("fun computeRecord$i(input: Int, offset: Int): Long = (input.toLong() * $i + offset) xor 0x5A5AL")
            }
            appendLine("```")
        }
        bench("markdown_code_pad_padding2_600l", label, warmup, runs) {
            var chk = 0L
            val md = Markdown(text = bigCodeMd, paddingX = 2)
            repeat(20) { i ->
                md.invalidate()
                val lines = md.render(100 + (i % 5))
                chk = chk * 31L + lines.size + lines[10].length
            }
            Triple(12_000L, 0L, chk) to ""
        }

        // 6. IndexedLineReader / ReadTool small-file alloc & speed across 1,000 real 2 KB files
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "pik-cycle4-bench-${System.nanoTime()}").apply { mkdirs() }
        val smallFiles = List(1_000) { i ->
            val f = File(tmpDir, "small_$i.kt")
            f.writeText((1..30).joinToString("\n") { ln -> "val line_${i}_$ln = \"small-file-benchmark-row-$ln\"" }, StandardCharsets.UTF_8)
            f.name
        }
        try {
            val fs = defaultFileSystem()
            val readTool = ReadTool(tmpDir.absolutePath, fs)
            bench("indexed_line_reader_small_1k_files", label, warmup, runs) {
                runBlocking {
                    var chk = 0L
                    var err = 0L
                    for (name in smallFiles) {
                        val res = readTool.execute("r", buildJsonObject { put("path", name); put("offset", 1); put("limit", 30) }) {}
                        if (res.isError) err++
                        val text = (res.content.firstOrNull() as? TextContent)?.text.orEmpty()
                        chk = chk * 31L + text.length
                    }
                    Triple(1_000L, err, chk) to ""
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }

        // 7. SessionHtmlExport streaming zero-intermediate escaping on a 500-turn session (10 exports)
        val htmlSession = SessionManager.inMemory("/bench/workspace")
        repeat(250) { i ->
            htmlSession.appendMessage(UserMessage("Inspect <Component id=\"$i\"> & check a < b && c > d").toAgentMessage())
            htmlSession.appendMessage(
                AssistantMessage(
                    content = listOf(TextContent("Updated `Widget<$i>` with `x < y && z > 0` & verified output \"ok\".")),
                    api = KnownApi.OPENAI_COMPLETIONS,
                    provider = KnownProvider.OPENAI,
                    model = "gpt-4o",
                    usage = Usage(input = 100, output = 40),
                    stopReason = StopReason.STOP,
                ).toAgentMessage(),
            )
        }
        bench("html_export_500_turns_x10", label, warmup, runs) {
            var chk = 0L
            repeat(10) {
                val html = exportSessionToHtml(htmlSession, title = "Bench <500>")
                chk = chk * 31L + html.length
            }
            Triple(5_000L, 0L, chk) to ""
        }

        // 8. convertCodingMessagesToLlm memoization over 500 custom messages x 20 turns
        val customTranscript = ArrayList<AgentMessage>(500)
        repeat(250) { i ->
            customTranscript += BashExecutionMessage(
                command = "echo step-$i",
                output = "output-line-$i\n".repeat(12),
                exitCode = 0,
                timestamp = 1_700_000_000_000L + i * 2L,
            ).toAgentMessage()
            customTranscript += CustomAppMessage(
                customType = "note",
                content = listOf(TextContent("Extension note #$i with payload details")),
                timestamp = 1_700_000_000_001L + i * 2L,
            ).toAgentMessage()
        }
        bench("coding_messages_convert_500_custom_x20", label, warmup, runs) {
            var chk = 0L
            repeat(20) {
                val llm = convertCodingMessagesToLlm(customTranscript)
                chk = chk * 31L + llm.size + llm.first().timestamp + llm.last().timestamp
            }
            Triple(10_000L, 0L, chk) to ""
        }
    }
}
