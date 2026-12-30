package dev.pik.coding

import com.sun.net.httpserver.HttpServer
import dev.pik.agent.Agent
import dev.pik.agent.AgentInitialState
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentOptions
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.GoogleGenAiSdkApi
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.SseDecoder
import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.transport.McpSharedHttpClient
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import dev.pik.mcp.transport.createInMemoryTransportPair
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.compileSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reproducible JVM benchmark harness for Cycle 3 core modules (pik-mcp, pik-ai, pik-agent-core, pik-schema):
 * 1) MCP Streamable HTTP JSON & SSE keep-alive connection pooling across 50 sequential RPCs
 * 2) McpClient high-frequency in-memory RPC throughput (5,000 tool calls)
 * 3) GoogleGenAiSdkApi client-pool reuse under varying per-request headers (30 requests)
 * 4) SseDecoder 10 MB UTF-8 stream in 256-byte chunks & 4 KB chunks (with bounded maxEventBytes)
 * 5) MessageHistory.Snapshot iteration/copy over 20,000 messages (50 passes) + 50,000 sequential appends
 * 6) SchemaValidator numeric/multipleOf/mixed-enum validation (25k), uniqueItems 2k strings (200x), and flat coercion (25k)
 */
object Cycle3CoreBenchmark {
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
        block: () -> Pair<Triple<Long, Long, Long>, String>, // ((workCount, errors, checksum), extra)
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
                "CYCLE3_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d%s",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, last.workCount, totalErr, bh, extraPart,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val label = args.getOrElse(0) { "baseline" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()

        // -----------------------------------------------------------------
        // 1. MCP Streamable HTTP keep-alive connection pooling (JSON + SSE)
        // -----------------------------------------------------------------
        val distinctSockets = ConcurrentHashMap.newKeySet<Int>()
        val mcpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mcpExec = Executors.newCachedThreadPool()
        mcpServer.executor = mcpExec
        mcpServer.createContext("/mcp") { ex ->
            distinctSockets.add(ex.remoteAddress.port)
            if (ex.requestMethod.equals("GET", ignoreCase = true)) {
                ex.sendResponseHeaders(405, -1)
                ex.responseBody.close()
                return@createContext
            }
            if (ex.requestMethod.equals("DELETE", ignoreCase = true)) {
                ex.sendResponseHeaders(204, -1)
                ex.responseBody.close()
                return@createContext
            }
            val body = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            val idMatch = Regex("\"id\":(\\d+)").find(body)
            val id = idMatch?.groupValues?.get(1)?.toLongOrNull() ?: 1L
            when {
                "\"method\":\"initialize\"" in body -> {
                    val payload = """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{"tools":{}},"serverInfo":{"name":"bench","version":"1.0"}}}"""
                    val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.responseHeaders.add("Mcp-Session-Id", "bench-sess")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                "\"method\":\"notifications/initialized\"" in body -> {
                    ex.sendResponseHeaders(202, -1)
                    ex.responseBody.close()
                }
                "\"name\":\"sse_echo\"" in body -> {
                    val sse = "id: e-$id\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"sse-ok-$id\"}]}}\n\n"
                    val bytes = sse.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                else -> {
                    val payload = """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"json-ok-$id"}]}}"""
                    val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            }
        }
        mcpServer.start()
        val mcpUrl = "http://127.0.0.1:${mcpServer.address.port}/mcp"

        try {
            bench("mcp_http_keepalive_50_json", label, warmup, runs) {
                runBlocking {
                    distinctSockets.clear()
                    val shared = McpSharedHttpClient()
                    val transport = shared.createTransport(url = mcpUrl)
                    val client = McpClient(McpClientOptions())
                    var err = 0L
                    var chk = 0L
                    try {
                        client.connect(transport)
                        repeat(50) { i ->
                            val res = client.callTool("json_echo", buildJsonObject { put("n", i) })
                            val txt = (res.content.firstOrNull() as? McpContentBlock.Text)?.text.orEmpty()
                            if (!txt.startsWith("json-ok-")) err++
                            chk = chk * 31L + txt.length
                        }
                    } finally {
                        client.close()
                        shared.close()
                    }
                    Triple(50L, err, chk) to "tcpConns=${distinctSockets.size}"
                }
            }

            bench("mcp_http_keepalive_50_sse", label, warmup, runs) {
                runBlocking {
                    distinctSockets.clear()
                    val shared = McpSharedHttpClient()
                    val transport = shared.createTransport(url = mcpUrl)
                    val client = McpClient(McpClientOptions())
                    var err = 0L
                    var chk = 0L
                    try {
                        client.connect(transport)
                        repeat(50) { i ->
                            val res = client.callTool("sse_echo", buildJsonObject { put("n", i) })
                            val txt = (res.content.firstOrNull() as? McpContentBlock.Text)?.text.orEmpty()
                            if (!txt.startsWith("sse-ok-")) err++
                            chk = chk * 31L + txt.length
                        }
                    } finally {
                        client.close()
                        shared.close()
                    }
                    Triple(50L, err, chk) to "tcpConns=${distinctSockets.size}"
                }
            }
        } finally {
            mcpServer.stop(0)
            mcpExec.shutdownNow()
        }

        // -----------------------------------------------------------------
        // 2. McpClient in-memory RPC throughput (3,000 tool calls)
        // -----------------------------------------------------------------
        bench("mcp_client_inmemory_3000_rpcs", label, warmup, runs) {
            runBlocking {
                val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val (clientTr, serverTr) = createInMemoryTransportPair(rpcScope)
                serverTr.onMessage { msg ->
                    if (msg is JsonRpcRequest) {
                        val reply = when (msg.method) {
                            "initialize" -> buildJsonObject {
                                put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                            }
                            else -> buildJsonObject {
                                put("content", JsonArray(listOf(buildJsonObject {
                                    put("type", "text")
                                    put("text", "ok")
                                })))
                            }
                        }
                        rpcScope.launch {
                            serverTr.send(JsonRpcSuccessResponse(id = msg.id, result = reply))
                        }
                    }
                }
                serverTr.start()
                val client = McpClient(McpClientOptions(scope = rpcScope))
                var err = 0L
                var chk = 0L
                try {
                    client.connect(clientTr)
                    val emptyArgs = buildJsonObject { put("k", "v") }
                    repeat(3_000) {
                        val res = client.callTool("fast", emptyArgs)
                        val txt = (res.content.firstOrNull() as? McpContentBlock.Text)?.text.orEmpty()
                        if (txt != "ok") err++
                        chk = chk * 31L + txt.length
                    }
                } finally {
                    client.close()
                    serverTr.close()
                    rpcScope.cancel()
                }
                Triple(3_000L, err, chk) to ""
            }
        }

        // -----------------------------------------------------------------
        // 3. GoogleGenAiSdkApi client-pool reuse under varying per-request headers (30 calls)
        // -----------------------------------------------------------------
        val geminiSockets = ConcurrentHashMap.newKeySet<Int>()
        val geminiReqs = AtomicInteger(0)
        val geminiServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val geminiExec = Executors.newCachedThreadPool()
        geminiServer.executor = geminiExec
        val geminiSseBytes = (
            """data: {"responseId":"g_bench","candidates":[{"content":{"role":"model","parts":[{"text":"pong"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":4,"totalTokenCount":14}}""" + "\n\n"
            ).toByteArray(StandardCharsets.UTF_8)
        geminiServer.createContext("/") { ex ->
            geminiSockets.add(ex.remoteAddress.port)
            geminiReqs.incrementAndGet()
            ex.requestBody.readAllBytes()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, geminiSseBytes.size.toLong())
            ex.responseBody.use { it.write(geminiSseBytes) }
        }
        geminiServer.start()
        val geminiBase = "http://127.0.0.1:${geminiServer.address.port}/v1beta"
        try {
            val geminiModel = Model(
                id = "gemini-2.5-flash",
                name = "Gemini 2.5 Flash",
                api = KnownApi.GOOGLE_GENERATIVE_AI,
                provider = KnownProvider.GOOGLE,
                baseUrl = geminiBase,
            )
            val geminiCtx = Context(messages = listOf(UserMessage("ping")))
            bench("google_sdk_pool_varying_headers_24", label, warmup = 1, runs = runs) {
                runBlocking {
                    geminiSockets.clear()
                    geminiReqs.set(0)
                    val registry = ApiRegistry(scope = this, useOfficialSdks = true)
                    val api = registry.get(KnownApi.GOOGLE_GENERATIVE_AI) as GoogleGenAiSdkApi
                    val poolField = GoogleGenAiSdkApi::class.java.declaredFields.first { it.name == "clientPool" }.apply { isAccessible = true }
                    val poolObj = poolField.get(api)
                    val poolSizeMethod = poolObj.javaClass.declaredMethods.first { it.name == "size" || it.name.startsWith("size$") }.apply { isAccessible = true }
                    var err = 0L
                    var chk = 0L
                    val poolSize: Int
                    try {
                        repeat(24) { i ->
                            val msg = registry.complete(
                                model = geminiModel,
                                context = geminiCtx,
                                options = SimpleStreamOptions(
                                    apiKey = "AIza-bench-key",
                                    headers = mapOf("X-Trace-Id" to "trace-$i"),
                                ),
                            )
                            if (msg.stopReason != StopReason.STOP || msg.textContent() != "pong") err++
                            chk = chk * 31L + msg.textContent().length
                        }
                        poolSize = poolSizeMethod.invoke(poolObj) as Int
                    } finally {
                        registry.close()
                    }
                    Triple(24L, err, chk) to "poolSize=$poolSize|tcpConns=${geminiSockets.size}"
                }
            }
        } finally {
            geminiServer.stop(0)
            geminiExec.shutdownNow()
        }

        // -----------------------------------------------------------------
        // 4. SseDecoder 10 MB UTF-8 stream (256-byte chunks & 4 KB chunks)
        // -----------------------------------------------------------------
        val sseBytes = buildString(10_500_000) {
            for (i in 1..45_000) {
                append("event: content_block_delta\n")
                append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"token_").append(i).append("_你好世界_streaming_payload_0123456789\"}}\n\n")
            }
        }.encodeToByteArray()

        bench("sse_decode_10mb_256b_bounded", label, warmup, runs) {
            val decoder = SseDecoder(captureRaw = false, maxEventBytes = 1024 * 1024)
            var events = 0L
            var chk = 0L
            val buf = ByteArray(256)
            var pos = 0
            while (pos < sseBytes.size) {
                val len = minOf(buf.size, sseBytes.size - pos)
                sseBytes.copyInto(buf, 0, pos, pos + len)
                for (ev in decoder.push(buf, len)) {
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
            Triple(events, err, chk) to ""
        }

        bench("sse_decode_10mb_4kb_bounded", label, warmup, runs) {
            val decoder = SseDecoder(captureRaw = false, maxEventBytes = 1024 * 1024)
            var events = 0L
            var chk = 0L
            val buf = ByteArray(4096)
            var pos = 0
            while (pos < sseBytes.size) {
                val len = minOf(buf.size, sseBytes.size - pos)
                sseBytes.copyInto(buf, 0, pos, pos + len)
                for (ev in decoder.push(buf, len)) {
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
            Triple(events, err, chk) to ""
        }

        // -----------------------------------------------------------------
        // 5. MessageHistory.Snapshot iteration/copy (20k msgs x 50) & 50k appends
        // -----------------------------------------------------------------
        val prebuiltAgent = Agent(AgentOptions(streamFn = { _, _, _ -> error("unused") }))
        val sampleMessages = Array<AgentMessage>(20_000) { i ->
            UserMessage("message-payload-$i").toAgentMessage()
        }
        for (m in sampleMessages) prebuiltAgent.appendMessage(m)
        val snap20k = prebuiltAgent.messages

        bench("msg_history_snapshot_iter_copy_20k_x50", label, warmup, runs) {
            var chk = 0L
            var err = 0L
            repeat(50) {
                val copy = snap20k.toMutableList()
                if (copy.size != 20_000) err++
                var count = 0
                for (msg in snap20k) {
                    count++
                    chk += msg.role.length
                }
                if (count != 20_000) err++
                chk += copy.last().role.length
            }
            Triple(50L * 20_000L, err, chk) to ""
        }

        bench("msg_history_append_20k", label, warmup, runs) {
            val agent = Agent(AgentOptions(streamFn = { _, _, _ -> error("unused") }))
            for (m in sampleMessages) {
                agent.appendMessage(m)
            }
            val s = agent.messages
            val err = if (s.size == 20_000) 0L else 1L
            Triple(20_000L, err, s.size.toLong() * 31L + s.last().role.length) to ""
        }

        // -----------------------------------------------------------------
        // 6. SchemaValidator numeric/multipleOf/mixed-enum, uniqueItems, & flat coercion
        // -----------------------------------------------------------------
        val mixedSchema = PikAiJson.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["price", "qty", "mode", "tags"],
              "additionalProperties": false,
              "properties": {
                "price": { "type": "number", "minimum": 0, "maximum": 1000000, "multipleOf": 0.01 },
                "qty": { "type": "integer", "minimum": 1, "maximum": 10000, "multipleOf": 5 },
                "mode": { "enum": ["auto", "none", "fast", "strict", null, 0, 1, 2, 10, 50, 100] },
                "flag": { "type": "boolean" },
                "tags": { "type": "array", "items": { "type": "string" }, "uniqueItems": true }
              }
            }
            """.trimIndent(),
        )
        val mixedValidator = compileSchema(mixedSchema)
        val mixedValid = PikAiJson.parseToJsonElement(
            """{"price": 199.95, "qty": 25, "mode": 50, "flag": true, "tags": ["alpha", "beta", "gamma", "delta"]}""",
        )
        val mixedInvalid = PikAiJson.parseToJsonElement(
            """{"price": 199.955, "qty": 23, "mode": 999, "flag": true, "tags": ["alpha", "alpha"]}""",
        )

        bench("schema_numeric_mixed_enum_25k", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(25_000) { i ->
                val isValid = i % 20 != 0
                val ok = mixedValidator.check(if (isValid) mixedValid else mixedInvalid)
                if (ok != isValid) err++
                chk += if (ok) 1L else 2L
            }
            Triple(25_000L, err, chk) to ""
        }

        val uniqueStringsSchema = compileSchema(
            PikAiJson.parseToJsonElement("""{"type": "array", "items": {"type": "string"}, "uniqueItems": true}"""),
        )
        val unique2k = JsonArray(List(2_000) { JsonPrimitive("tag-item-$it") })
        bench("schema_unique_items_2k_strings_x200", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(200) {
                val ok = uniqueStringsSchema.check(unique2k)
                if (!ok) err++
                chk += if (ok) 1L else 0L
            }
            Triple(200L * 2_000L, err, chk) to ""
        }

        val coerceSchema = compileSchema(
            PikAiJson.parseToJsonElement(
                """
                {
                  "type": "object",
                  "required": ["path", "limit"],
                  "properties": {
                    "path": { "type": "string", "minLength": 1 },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 1000 },
                    "recursive": { "type": "boolean" },
                    "offset": { "type": "integer", "minimum": 0 }
                  }
                }
                """.trimIndent(),
            ),
            CompileOptions(coerce = true),
        )
        val coerceInput = PikAiJson.parseToJsonElement(
            """{"path": "src/App.kt", "limit": "50", "recursive": "true", "offset": null}""",
        )
        bench("schema_coerce_flat_25k", label, warmup, runs) {
            var err = 0L
            var chk = 0L
            repeat(25_000) {
                val r = coerceSchema.parse(coerceInput)
                if (r !is ParseResult.Ok) err++ else chk += 1L
            }
            Triple(25_000L, err, chk) to ""
        }
    }
}
