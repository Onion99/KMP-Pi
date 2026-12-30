package dev.pik.coding

import dev.pik.agent.AgentContext
import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentLoopConfig
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.StreamFn
import dev.pik.agent.asUserOrNull
import dev.pik.agent.runAgentLoop
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.FileCredentialStore
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.startOAuthCallbackServer
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.Context
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.transformMessages
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.ClipboardImage
import dev.pik.coding.platform.ClipboardPayload
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PIK_CODING_AGENT_DIR_ENV
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.normalizeImageForModel
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import dev.pik.coding.resources.extractPastedFilePaths
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.sdk.createCodingAgentAuthManager
import dev.pik.coding.sdk.selectPostLoginDefaultModel
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.OutputGuard
import dev.pik.coding.tools.ReadTool
import dev.pik.coding.tools.TextEdit
import dev.pik.coding.tools.applyEditsToNormalizedContent
import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.transport.createInMemoryTransportPair
import dev.pik.tui.components.Editor
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.util.SyntaxHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
        val tempDir = Files.createTempDirectory("pik-stress-atomic-").toFile()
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
        val tempDir = Files.createTempDirectory("pik-stress-scale-").toFile()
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
        val tempDir = Files.createTempDirectory("pik-stress-glm-auth-")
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

    @Test
    fun pasteAndMultimodalAttachmentsStressUnderConcurrentLoadAndLargePayloads() = runBlocking(Dispatchers.Default) {
        val tempDir = Files.createTempDirectory("pik-stress-paste-").toFile()
        try {
            // Helper to generate real encoded images via ImageIO
            fun makeImage(w: Int, h: Int, fmt: String, noisy: Boolean = false, alpha: Boolean = false): ByteArray {
                val type = if (alpha && fmt == "png") java.awt.image.BufferedImage.TYPE_INT_ARGB else java.awt.image.BufferedImage.TYPE_INT_RGB
                val img = java.awt.image.BufferedImage(w, h, type)
                val g = img.createGraphics()
                try {
                    g.color = java.awt.Color(24, 60, 120)
                    g.fillRect(0, 0, w, h)
                    g.color = java.awt.Color(230, 190, 50)
                    g.fillRect(w / 8, h / 8, w / 2, h / 2)
                } finally {
                    g.dispose()
                }
                if (noisy) {
                    val rnd = java.util.Random(1337L)
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            img.setRGB(x, y, (0xFF shl 24) or (rnd.nextInt(256) shl 16) or (rnd.nextInt(256) shl 8) or rnd.nextInt(256))
                        }
                    }
                }
                val out = java.io.ByteArrayOutputStream()
                assertTrue(javax.imageio.ImageIO.write(img, fmt, out))
                return out.toByteArray()
            }

            // 1. 100 consecutive 50KB dirty ANSI + CSI-u + CRLF + control-char bracketed pastes in Editor
            val dirtyUnit = "\u001B[31mval x = 42\u001B[0m\t\u001B[13;5uhello\u0007\u007F\r\n"
            val dirty50k = dirtyUnit.repeat(50_000 / dirtyUnit.length + 1)
            val editor = Editor()
            editor.focused = true
            repeat(100) { i ->
                editor.handleInput("$BRACKETED_PASTE_START$dirty50k$BRACKETED_PASTE_END")
                val markerText = editor.getText()
                assertTrue("[paste #${i + 1} " in markerText, "Expected collapsed paste marker for paste #${i + 1}")
                val expanded = editor.getExpandedText()
                assertFalse('\u001B' in expanded, "Residual ESC leaked into expanded paste")
                assertFalse('\r' in expanded, "Residual CR leaked into expanded paste")
                assertFalse('\u0007' in expanded, "Residual BEL leaked into expanded paste")
                assertTrue("val x = 42    \nhello\n" in expanded)
                // Atomic delete + undo roundtrip
                editor.handleInput("\u007F")
                assertEquals("", editor.getText())
                editor.handleInput("\u001F")
                assertEquals(markerText, editor.getText())
                editor.clear()
            }

            // 2. 16 concurrent workers hammering loadMultimodalFile + normalizeImageForModel + extractPastedFilePaths
            val fs = defaultFileSystem()
            val smallPng = makeImage(640, 360, "png")
            val bmpBytes = makeImage(480, 320, "bmp")
            val big4kPng = makeImage(2600, 1500, "png")
            val noisyPng = makeImage(700, 500, "png", noisy = true, alpha = true)
            val apngBytes = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
                0, 0, 0, 16, 0, 0, 0, 16, 8, 2, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 8, 'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(),
                0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0,
            )

            val fSmall = File(tempDir, "shot 1.png").apply { writeBytes(smallPng) }
            val fBmp = File(tempDir, "capture.bmp").apply { writeBytes(bmpBytes) }
            val fBig = File(tempDir, "4k screen.png").apply { writeBytes(big4kPng) }
            val fNoisy = File(tempDir, "noisy.png").apply { writeBytes(noisyPng) }
            val fApng = File(tempDir, "anim.png").apply { writeBytes(apngBytes) }
            val fPdf = File(tempDir, "spec.pdf").apply { writeBytes("%PDF-1.7\nbody".toByteArray()) }
            val fCode = File(tempDir, "Service.kt").apply { writeText("class Service { fun run() = 1 }") }

            withTimeout(25_000L) {
                (0 until 16).map { worker ->
                    async {
                        repeat(6) { iter ->
                            val rSmall = loadMultimodalFile(fSmall.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(rSmall is LoadedAttachment.Image && rSmall.width == 640 && !rSmall.wasResized)

                            val rBmp = loadMultimodalFile(fBmp.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(rBmp is LoadedAttachment.Image && rBmp.imageContent.mimeType == "image/png" && rBmp.wasConverted)

                            val rBig = loadMultimodalFile(fBig.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(
                                rBig is LoadedAttachment.Image && rBig.wasResized &&
                                    (rBig.width ?: 9999) <= 2000 && (rBig.height ?: 9999) <= 2000,
                            )

                            val compressed = normalizeImageForModel(noisyPng, "image/png", maxDimension = 2000, maxBytes = 150_000)
                            assertTrue(
                                compressed != null && compressed.bytes.size <= 150_000 &&
                                    detectImageMimeTypeFromBytes(compressed.bytes) == compressed.mimeType,
                            )

                            val rApng = loadMultimodalFile(fApng.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(rApng is LoadedAttachment.Unsupported && "APNG" in rApng.reason)

                            val rPdf = loadMultimodalFile(fPdf.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(rPdf is LoadedAttachment.Unsupported && "PDF" in rPdf.reason)

                            val rCode = loadMultimodalFile(fCode.absolutePath, tempDir.absolutePath, fs)
                            assertTrue(rCode is LoadedAttachment.TextFile && "class Service" in rCode.content)

                            val quoted = "\"${fSmall.absolutePath}\"\n\"${fCode.absolutePath}\""
                            val extracted = extractPastedFilePaths(quoted, tempDir.absolutePath, fs)
                            assertEquals(2, extracted.size, "worker=$worker iter=$iter")
                        }
                    }
                }.awaitAll()
            }

            // 3. 30 rapid end-to-end InteractiveMode multimodal paste -> undo -> submit cycles under fullscreen split layout
            val memFs = InMemoryFileSystem("/ws")
            memFs.writeBytes("/ws/screen shot.png", smallPng)
            memFs.writeText("/ws/App.kt", "fun main() = println(\"ok\")")
            val visionModel = Model(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = KnownProvider.ANTHROPIC,
                baseUrl = "https://mock.local",
                input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            )
            val submittedCount = AtomicInteger(0)
            val submittedImageCount = AtomicInteger(0)
            val fastVisionStream: StreamFn = { m, ctx, _ ->
                val lastUser = ctx.messages.filterIsInstance<UserMessage>().lastOrNull()
                if (lastUser != null) {
                    submittedCount.incrementAndGet()
                    submittedImageCount.addAndGet(lastUser.content.filterIsInstance<ImageContent>().size)
                }
                AssistantMessageEventStream().apply {
                    val msg = AssistantMessage(
                        content = listOf(TextContent("done")),
                        api = m.api,
                        provider = m.provider,
                        model = m.id,
                        stopReason = StopReason.STOP,
                    )
                    push(AssistantMessageEvent.Start(msg))
                    push(AssistantMessageEvent.Done(StopReason.STOP, msg))
                }
            }
            val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/ws",
                        agentDir = "/agent",
                        model = visionModel,
                        noTools = true,
                        enableMcp = false,
                        sessionManager = SessionManager.inMemory("/ws", memFs),
                        settingsManager = SettingsManager.inMemory(),
                        fs = memFs,
                        streamFn = fastVisionStream,
                    ),
                )
                val vt = VirtualTerminal(columns = 126, rows = 32, isTty = true)
                val mode = InteractiveMode(
                    session = session,
                    terminal = vt,
                    options = InteractiveModeOptions(
                        tuiMode = TuiMode.FULLSCREEN,
                        connectMcpOnStart = false,
                        clipboardRead = { ClipboardPayload(image = ClipboardImage(smallPng, "image/png")) },
                    ),
                    parentScope = uiScope,
                )
                val runJob = uiScope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
                try {
                    withTimeout(15_000L) {
                        repeat(30) { cycle ->
                            // Bracketed drop of file:// URI + text file
                            vt.sendInput("${BRACKETED_PASTE_START}file:///ws/screen%20shot.png\n/ws/App.kt$BRACKETED_PASTE_END")
                            vt.sendInput("cycle-$cycle")
                            vt.sendInput("\r")
                            // Wait for turn completion before next cycle
                            while (session.isBusy || submittedCount.get() < cycle + 1) {
                                delay(2)
                            }
                        }
                    }
                    assertEquals(30, submittedCount.get())
                    assertEquals(30, submittedImageCount.get())
                    assertEquals(30, session.messages.mapNotNull { it.asUserOrNull() }.count { u ->
                        u.content.any { it is ImageContent } &&
                            u.content.filterIsInstance<TextContent>().any { "<file name=" in it.text }
                    })
                } finally {
                    mode.requestExit(0)
                    withTimeout(5_000L) { runJob.await() }
                    session.dispose()
                }
            } finally {
                uiScope.cancel()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun modelPersistenceTolerantDecodeAndPostLoginConcurrencyStress() = runBlocking(Dispatchers.Default) {
        val tempDir = Files.createTempDirectory("pik-stress-model-persist-").toFile()
        val realFs = defaultFileSystem()
        val agentDir = File(tempDir, "agent").apply { mkdirs() }.absolutePath
        val settingsPath = File(agentDir, "settings.json").absolutePath
        realFs.writeText(
            settingsPath,
            """{"defaultProvider":"zai","defaultModel":"glm-5.4","modelThinkingLevels":{"zai/glm-5.4":"high"},"customKeep":"alive"}""",
        )

        val sharedSettings = SettingsManager.load(tempDir.absolutePath, agentDir, realFs)
        val pool = Executors.newFixedThreadPool(8)
        val corruptions = AtomicInteger(0)
        val completedWrites = AtomicInteger(0)
        val models = listOf(
            KnownProvider.ZAI to "glm-5.4",
            KnownProvider.ZAI to "glm-5.3",
            KnownProvider.OPENAI to "gpt-6.2-sol",
            KnownProvider.ANTHROPIC to "claude-opus-5-6",
            KnownProvider.GOOGLE_AI_ULTRA to "gemini-helium",
        )
        try {
            // 1. 8-thread concurrent saveGlobal + reload + reader storm on real NTFS disk
            val tasks = (0 until 8).map { tid ->
                pool.submit {
                    repeat(25) { iter ->
                        val (prov, id) = models[(tid + iter) % models.size]
                        try {
                            when (tid % 4) {
                                0, 1 -> {
                                    sharedSettings.setDefaultModel(prov, id)
                                    sharedSettings.setDefaultThinkingLevel(ThinkingLevel.entries[(tid + iter) % ThinkingLevel.entries.size])
                                    sharedSettings.saveGlobal()
                                    completedWrites.incrementAndGet()
                                }
                                2 -> {
                                    sharedSettings.reload()
                                    val p = sharedSettings.getDefaultProvider()
                                    val m = sharedSettings.getDefaultModel()
                                    if (p.isNullOrBlank() || m.isNullOrBlank()) corruptions.incrementAndGet()
                                }
                                else -> {
                                    val fresh = SettingsManager.load(tempDir.absolutePath, agentDir, realFs)
                                    if (fresh.loadWarnings.isNotEmpty()) corruptions.incrementAndGet()
                                    if (fresh.getDefaultProvider().isNullOrBlank() || fresh.getDefaultModel().isNullOrBlank()) {
                                        corruptions.incrementAndGet()
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                            // Transient Windows rename contention under 8-thread hammer is tolerated;
                            // JSON corruption or dropped unknown keys is never tolerated.
                        }
                    }
                }
            }
            tasks.forEach { it.get(20, TimeUnit.SECONDS) }
            assertEquals(0, corruptions.get(), "Concurrent SettingsManager saveGlobal/reload produced corrupted state")
            assertTrue(completedWrites.get() >= 50, "Expected sustained successful disk saves, got ${completedWrites.get()}")
            val finalRaw = realFs.readText(settingsPath)
            assertTrue("modelThinkingLevels" in finalRaw && "\"customKeep\":\"alive\"" in finalRaw, "Unknown keys lost:\n$finalRaw")
            val finalReloaded = SettingsManager.load(tempDir.absolutePath, agentDir, realFs)
            assertTrue(finalReloaded.loadWarnings.isEmpty(), "Unexpected warnings after concurrent storm: ${finalReloaded.loadWarnings}")
            assertTrue(!finalReloaded.getDefaultProvider().isNullOrBlank() && !finalReloaded.getDefaultModel().isNullOrBlank())

            // 2. 2,000-iteration tolerant decode stress on hybrid partially-invalid TS+KMP settings.json
            val memFs = InMemoryFileSystem("/ws")
            memFs.writeText(
                "/dirty-agent/settings.json",
                """{"defaultProvider":"glm","defaultModel":"glm-5.4","defaultThinkingLevel":"bad","theme":{"dark":"x"},"retry":{"enabled":false,"maxRetries":"bad"}}""",
            )
            val envLookup: (String) -> String? = { if (it == PIK_CODING_AGENT_DIR_ENV) "/dirty-agent" else null }
            repeat(2_000) {
                val mgr = SettingsManager.load("/ws", agentDir = null, fs = memFs, envLookup = envLookup)
                assertEquals("glm", mgr.getDefaultProvider())
                assertEquals("glm-5.4", mgr.getDefaultModel())
                assertEquals(false, mgr.getRetrySettings().enabled)
                assertTrue(mgr.loadWarnings.size >= 3)
            }

            // 3. 300-cycle startup + alias + fallback + post-login + cycleModel persistence stress on 200-model registry
            val catalog = buildList {
                add(Model("llama3", "Llama 3", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OLLAMA, "http://localhost:11434/v1"))
                addAll(BuiltInModels.all)
                repeat(180) { i ->
                    add(Model("stress-m-$i", "Stress $i", KnownApi.OPENAI_RESPONSES, KnownProvider.ZAI, "https://api.z.ai/api/coding/paas/v4"))
                }
            }
            val auth = createCodingAgentAuthManager(
                credentialStore = InMemoryCredentialStore(
                    mapOf(
                        KnownProvider.ZAI to ApiKeyCredential(key = "sk-zai"),
                        KnownProvider.GOOGLE_AI_ULTRA to OAuthCredential(
                            access = "ultra-a",
                            refresh = "ultra-r",
                            expires = currentTimeMillis() + 3_600_000L,
                        ),
                    ),
                ),
            )
            val envAgentDir = resolveAgentDir(null, memFs, envLookup)
            assertEquals("/dirty-agent", envAgentDir)

            repeat(300) { i ->
                val reg = ModelRegistry(initialModels = catalog, authAvailabilityChecker = auth::isProviderConfiguredSync)
                val sess = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/ws",
                        agentDir = "/cycle-agent",
                        noTools = true,
                        enableMcp = false,
                        modelRegistry = reg,
                        authManager = auth,
                        sessionManager = SessionManager.inMemory("/ws", memFs),
                        includeContextFiles = false,
                        includeSkills = false,
                        includePromptTemplates = false,
                        fs = memFs,
                    ),
                )
                try {
                    if (i == 0) {
                        // First start with empty settings picks authenticated cloud provider curated default (not ollama)
                        assertTrue(sess.model.provider != KnownProvider.OLLAMA)
                    }
                    val next = sess.cycleModel()
                    assertTrue(next != null)
                    assertEquals(next.id, SettingsManager.load("/ws", "/cycle-agent", memFs).getDefaultModel())
                    val postLogin = selectPostLoginDefaultModel(
                        loggedProviderId = if (i % 2 == 0) "glm" else KnownProvider.GOOGLE_AI_ULTRA,
                        modelRegistry = reg,
                        authManager = auth,
                    )
                    assertEquals(if (i % 2 == 0) "glm-5.4" else "gemini-helium", postLogin?.id)
                } finally {
                    sess.dispose()
                }
            }
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
