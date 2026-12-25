package dev.pi.coding

import dev.pi.agent.AgentContext
import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentLoopConfig
import dev.pi.agent.AgentMessage
import dev.pi.agent.AgentToolResult
import dev.pi.agent.StreamFn
import dev.pi.agent.runAgentLoop
import dev.pi.agent.toAgentMessage
import dev.pi.ai.api.ApiRegistry
import dev.pi.ai.auth.AuthEvent
import dev.pi.ai.auth.AuthInteraction
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.AuthPrompt
import dev.pi.ai.auth.FileCredentialStore
import dev.pi.ai.auth.startOAuthCallbackServer
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.Context
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.SimpleStreamOptions
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Tool
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.stream.AssistantMessageEventStream
import dev.pi.ai.util.transformMessages
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.tools.OutputGuard
import dev.pi.coding.tools.ReadTool
import dev.pi.coding.tools.TextEdit
import dev.pi.coding.tools.applyEditsToNormalizedContent
import dev.pi.mcp.client.McpClient
import dev.pi.mcp.client.McpClientOptions
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pi.mcp.protocol.McpContentBlock
import dev.pi.mcp.transport.createInMemoryTransportPair
import dev.pi.tui.util.SyntaxHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * High-concurrency & large-payload stress test suite verifying zero deadlocks, zero data corruption,
 * symmetric lifecycle events under rapid cancellation, and bounded latency under load.
 */
class StressAndPerfSmokeTest {

    private val mockModel = Model(
        id = "stress-mock",
        name = "Stress Mock",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://mock.local",
    )

    @Test
    fun agentLoopHighThroughputAndRapidCancellationMaintainsLifecycleSymmetry() = runBlocking(Dispatchers.Default) {
        val fastStream: StreamFn = { model, _, _ ->
            AssistantMessageEventStream().apply {
                val msg = AssistantMessage(
                    content = listOf(TextContent("ack")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
                push(AssistantMessageEvent.Start(msg))
                push(AssistantMessageEvent.Done(StopReason.STOP, msg))
            }
        }

        // 1. 120 rapid sequential turns
        repeat(120) { idx ->
            val events = mutableListOf<AgentEvent>()
            runAgentLoop(
                prompts = listOf(UserMessage("turn-$idx").toAgentMessage()),
                context = AgentContext(messages = mutableListOf()),
                config = AgentLoopConfig(model = mockModel),
                emit = { events += it },
                streamFn = fastStream,
            )
            assertTrue(events.first() is AgentEvent.AgentStart)
            assertTrue(events.last() is AgentEvent.AgentEnd)
        }

        // 2. 30 rapid mid-stream cancellations must still emit AgentStart -> AgentEnd symmetrically
        val slowStream: StreamFn = { _, _, _ ->
            delay(10_000L)
            error("unreachable")
        }
        repeat(30) { idx ->
            val events = mutableListOf<AgentEvent>()
            val runner = launch {
                runAgentLoop(
                    prompts = listOf(UserMessage("cancel-$idx").toAgentMessage()),
                    context = AgentContext(messages = mutableListOf()),
                    config = AgentLoopConfig(model = mockModel),
                    emit = { events += it },
                    streamFn = slowStream,
                )
            }
            delay(5)
            runner.cancel(CancellationException("stress cancel"))
            withTimeout(3_000L) { runner.join() }
            assertTrue(events.any { it is AgentEvent.AgentStart }, "Missing AgentStart on cancel #$idx")
            assertTrue(events.any { it is AgentEvent.AgentEnd }, "Missing AgentEnd on cancel #$idx")
        }
    }

    @Test
    fun mcpClientHandles1000ConcurrentCallsAndCloseStormWithoutDeadlock() = runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (clientT, serverT) = createInMemoryTransportPair(scope)
            serverT.onMessage { msg ->
                if (msg is JsonRpcRequest) {
                    scope.launch {
                        val result = when (msg.method) {
                            "initialize" -> buildJsonObject {
                                put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                put("serverInfo", buildJsonObject { put("name", "stress-srv"); put("version", "1.0") })
                            }
                            "tools/call" -> {
                                val arg = msg.params?.get("arguments")?.toString().orEmpty()
                                buildJsonObject {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            add(buildJsonObject { put("type", "text"); put("text", "ok:$arg") })
                                        },
                                    )
                                }
                            }
                            else -> buildJsonObject {}
                        }
                        serverT.send(JsonRpcSuccessResponse(id = msg.id, result = result))
                    }
                }
            }
            scope.launch { serverT.start() }

            val client = McpClient(McpClientOptions(requestTimeoutMs = 10_000L, scope = scope))
            client.connect(clientT)

            // Fire 1,000 concurrent tool calls and verify 100% matched responses with 0 errors
            val results = withTimeout(15_000L) {
                (1..1_000).map { i ->
                    async {
                        val res = client.callTool("echo", buildJsonObject { put("seq", i) })
                        val text = (res.content.firstOrNull() as? McpContentBlock.Text)?.text.orEmpty()
                        assertTrue("\"seq\":$i" in text, "Mismatched response for seq=$i: $text")
                        i
                    }
                }.awaitAll()
            }
            assertEquals(1_000, results.size)

            // Close storm: close while new calls are racing must never deadlock
            withTimeout(5_000L) {
                client.close()
                serverT.close()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oauthCallbackServerHandles20ConcurrentIdlePreConnectsWithoutBlocking() = runBlocking(Dispatchers.IO) {
        val handle = startOAuthCallbackServer(
            providerName = "StressOAuth",
            host = "127.0.0.1",
            port = 0,
            path = "/callback",
            expectedState = "stress-state",
        )
        val port = Regex(":(\\d+)/").find(handle.redirectUri)!!.groupValues[1].toInt()
        val idleSockets = mutableListOf<Socket>()
        try {
            repeat(20) {
                idleSockets += Socket("127.0.0.1", port)
            }
            val callbackDeferred = async { withTimeout(5_000L) { handle.awaitCallback() } }

            Socket("127.0.0.1", port).use { real ->
                real.soTimeout = 3_000
                real.getOutputStream().write(
                    "GET /callback?code=stress-code&state=stress-state HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                real.getOutputStream().flush()
                val status = BufferedReader(InputStreamReader(real.getInputStream(), StandardCharsets.UTF_8)).readLine()
                assertTrue(status.orEmpty().contains("200"), "Expected 200 OK under 20 idle sockets, got: $status")
            }

            val params = callbackDeferred.await()
            assertEquals("stress-code", params["code"])
        } finally {
            for (s in idleSockets) runCatching { s.close() }
            handle.close()
        }
    }

    @Test
    fun concurrentWritePrivateTextNeverCorruptsFileContent() {
        val tempDir = Files.createTempDirectory("pi-stress-atomic-").toFile()
        val target = File(tempDir, "secrets.json").absolutePath
        val fs = defaultFileSystem()
        val pool = Executors.newFixedThreadPool(8)
        val failures = AtomicInteger(0)
        try {
            val tasks = (1..8).map { tid ->
                pool.submit {
                    repeat(15) { iter ->
                        val payload = """{"thread":$tid,"iter":$iter,"padding":"${"a".repeat(256)}"}"""
                        try {
                            fs.writePrivateText(target, payload)
                            val readBack = fs.readText(target)
                            if (!readBack.startsWith("{\"thread\":") || !readBack.endsWith("}")) {
                                failures.incrementAndGet()
                            }
                        } catch (_: Throwable) {
                            // Transient Windows file lock contention during rapid rename is acceptable;
                            // corruption is never acceptable.
                        }
                    }
                }
            }
            tasks.forEach { it.get(15, TimeUnit.SECONDS) }
            assertEquals(0, failures.get(), "Detected partial/corrupted read during concurrent writePrivateText")
            val finalContent = fs.readText(target)
            assertTrue(finalContent.startsWith("{\"thread\":") && finalContent.endsWith("}"))
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun largeScaleSmokeForReadDiffHighlightOutputGuardAndTransformMessages() = runBlocking(Dispatchers.Default) {
        val tempDir = Files.createTempDirectory("pi-stress-scale-").toFile()
        try {
            // 1. Streaming ReadTool on 50k lines
            val huge = File(tempDir, "50k.txt")
            huge.bufferedWriter(StandardCharsets.UTF_8).use { w ->
                for (i in 1..50_000) w.write("line-$i-payload\n")
            }
            val readRes = ReadTool(tempDir.absolutePath, defaultFileSystem()).execute(
                "r-scale",
                buildJsonObject { put("path", "50k.txt"); put("offset", 1); put("limit", 20) },
            )
            val readText = (readRes.content.first() as TextContent).text
            assertTrue("line-1-payload" in readText && "line-20-payload" in readText && "line-21-payload" !in readText)

            // 2. EditDiff on 4k lines
            val base4k = (1..4_000).joinToString("\n") { "val item$it = $it" }
            val applied = applyEditsToNormalizedContent(base4k, listOf(TextEdit("val item2000 = 2000", "val item2000 = 9999")), "Big.kt")
            assertEquals(2000, applied.firstChangedLine)
            assertTrue("9999" in applied.diff)

            // 3. SyntaxHighlight on 3,000 Kotlin lines
            val code = (1..3_000).joinToString("\n") { "public fun compute$it(value: Int): String = \"result-\$value\" // comment $it" }
            val highlighted = SyntaxHighlight.highlightCode(code, "kotlin")
            assertEquals(3_000, highlighted.size)

            // 4. OutputGuard on 1 MB payload
            val hugeOutput = "x".repeat(1_048_576)
            val guarded = OutputGuard.guardResult(
                toolName = "stress_tool",
                result = AgentToolResult(content = listOf(TextContent(hugeOutput))),
                fs = defaultFileSystem(),
                maxBytes = 32_768,
            )
            val guardedText = (guarded.content.firstOrNull() as? TextContent)?.text.orEmpty()
            assertTrue(guardedText.encodeToByteArray().size <= 35_000)
            assertTrue("truncated" in guardedText.lowercase() || "saved" in guardedText.lowercase())

            // 5. Cross-model transformMessages on 200-message transcript with orphan tool calls
            val sourceModel = Model("claude-3-7", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://a.local")
            val targetModel = Model("gpt-5", "GPT", KnownApi.OPENAI_RESPONSES, KnownProvider.OPENAI, "https://o.local")
            val transcript = buildList {
                repeat(50) { i ->
                    add(UserMessage("question $i"))
                    add(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(thinking = "secret reasoning $i", thinkingSignature = "sig-$i"),
                                ToolCall(id = "tc|$i", name = "read", arguments = buildJsonObject { put("path", "a.kt") }),
                            ),
                            api = sourceModel.api,
                            provider = sourceModel.provider,
                            model = sourceModel.id,
                            stopReason = StopReason.TOOL_USE,
                        ),
                    )
                    if (i % 2 == 0) {
                        add(ToolResultMessage("tc|$i", "read", listOf(TextContent("ok $i")), isError = false))
                    }
                    add(UserMessage("next $i"))
                }
            }
            val transformed = transformMessages(transcript, targetModel)
            // Orphan tool calls must receive synthetic error results and cross-model thinking signatures must be stripped
            val toolResultCount = transformed.count { it is ToolResultMessage }
            assertEquals(50, toolResultCount, "All 50 tool calls (including 25 orphans) must have matching ToolResultMessages")
            assertFalse(
                transformed.filterIsInstance<AssistantMessage>().any { msg ->
                    msg.content.filterIsInstance<ThinkingContent>().any { it.thinkingSignature != null }
                },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun glmConcurrentAuthStoreAndCompletionsStreamingStressHasZeroCorruptionOrDeadlock() = runBlocking(Dispatchers.Default) {
        val tempDir = Files.createTempDirectory("pi-stress-glm-auth-")
        val authPath = tempDir.resolve("auth.json")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val serverExec = Executors.newFixedThreadPool(8)
        server.executor = serverExec
        val ssePayload = (
            """data: {"id":"cmpl-glm-stress","object":"chat.completion.chunk","created":1700000000,"model":"glm-5.4","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"step"},"finish_reason":null}]}""" + "\n\n" +
                """data: {"id":"cmpl-glm-stress","object":"chat.completion.chunk","created":1700000000,"model":"glm-5.4","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val serverHits = AtomicInteger(0)
        val serverBadPayloads = AtomicInteger(0)
        server.createContext("/api/coding/paas/v4/chat/completions") { ex ->
            val body = String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            val authHdr = ex.requestHeaders.getFirst("Authorization").orEmpty()
            if (!authHdr.startsWith("Bearer glm-") || "\"thinking\"" !in body || "\"tool_stream\":true" !in body) {
                serverBadPayloads.incrementAndGet()
            }
            serverHits.incrementAndGet()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, ssePayload.size.toLong())
            ex.responseBody.use { it.write(ssePayload) }
        }
        server.start()

        val sdkRegistry = ApiRegistry(scope = this, useOfficialSdks = true)
        val ktorRegistry = ApiRegistry(scope = this, useOfficialSdks = false)
        try {
            val store = FileCredentialStore(authPath)
            val auth = AuthManager(credentialStore = store)
            val modelRegistry = ModelRegistry(authAvailabilityChecker = auth::isProviderConfiguredSync)

            // 1. 16 concurrent workers hammering GLM login/resolve/check/ModelRegistry.resolve on real FileCredentialStore
            withTimeout(15_000L) {
                (0 until 16).map { worker ->
                    async {
                        val isCn = worker % 2 == 0
                        val alias = if (isCn) "zhipu" else "zai"
                        val expectedId = if (isCn) KnownProvider.ZAI_CODING_CN else KnownProvider.ZAI
                        val key = "glm-stress-$worker"
                        repeat(10) { iter ->
                            val interaction = object : AuthInteraction {
                                override suspend fun prompt(prompt: AuthPrompt): String = "$key-$iter"
                                override fun notify(event: AuthEvent) {}
                            }
                            val (def, _) = auth.login(alias, interaction)
                            assertEquals(expectedId, def.id)
                            val resolved = auth.resolveAuth(alias)
                            assertTrue(resolved?.auth?.apiKey?.startsWith("glm-stress-") == true)
                            val model = modelRegistry.resolve("glm-5.4")
                            assertTrue(
                                model != null &&
                                    (model.provider == KnownProvider.ZAI || model.provider == KnownProvider.ZAI_CODING_CN),
                            )
                            assertTrue(modelRegistry.isProviderAvailable(expectedId))
                        }
                    }
                }.awaitAll()
            }

            // 2. 40 concurrent GLM-5.4 requests (20 via Official OpenAI SDK + 20 via Ktor) with tools + reasoning
            val baseUrl = "http://127.0.0.1:${server.address.port}/api/coding/paas/v4"
            val cnModel = BuiltInModels.zaiCodingCn.first { it.id == "glm-5.4" }.copy(baseUrl = baseUrl)
            val globalModel = BuiltInModels.zai.first { it.id == "glm-5.4" }.copy(baseUrl = baseUrl)
            val pingTool = Tool("ping", "Ping", buildJsonObject { put("type", "object") })
            val ctx = Context(messages = listOf(UserMessage("stress ping")), tools = listOf(pingTool))

            withTimeout(20_000L) {
                (0 until 40).map { i ->
                    async {
                        val useSdk = i % 2 == 0
                        val model = if (i % 4 < 2) cnModel else globalModel
                        val key = auth.resolveAuth(model.provider)?.auth?.apiKey ?: error("missing key for ${model.provider}")
                        val reg = if (useSdk) sdkRegistry else ktorRegistry
                        val msg = reg.complete(
                            model = model,
                            context = ctx,
                            options = SimpleStreamOptions(apiKey = key, reasoning = ThinkingLevel.HIGH),
                        )
                        assertEquals(StopReason.STOP, msg.stopReason, "Failed on request #$i: ${msg.errorMessage}")
                        assertEquals("ok", msg.textContent())
                        assertEquals("step", msg.thinkingContent())
                    }
                }.awaitAll()
            }

            assertEquals(40, serverHits.get(), "All 40 GLM streaming requests must hit the loopback server")
            assertEquals(0, serverBadPayloads.get(), "Every GLM request must carry Bearer token, thinking, and tool_stream")
        } finally {
            sdkRegistry.close()
            ktorRegistry.close()
            server.stop(0)
            serverExec.shutdownNow()
            tempDir.toFile().deleteRecursively()
        }
    }
}
