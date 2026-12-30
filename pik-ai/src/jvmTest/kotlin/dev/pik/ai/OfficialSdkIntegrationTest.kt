package dev.pik.ai

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.GoogleGenAiSdkApi
import dev.pik.ai.api.GoogleGenerativeAiApi
import dev.pik.ai.api.OpenAiSdkCompletionsApi
import dev.pik.ai.api.OpenAiSdkResponsesApi
import dev.pik.ai.api.SdkClientPool
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.FileCredentialStore
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.openBrowserUrl
import dev.pik.ai.auth.raceCallbackOrManual
import dev.pik.ai.auth.renderOAuthHtml
import dev.pik.ai.auth.startOAuthCallbackServer
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCompat
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolChoice
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * End-to-end integration tests exercising the REAL official JVM SDKs
 * (`com.openai:openai-java` and `com.google.genai:google-genai`),
 * real JDK loopback HTTP servers, [FileCredentialStore] (`auth.json`), and [startOAuthCallbackServer].
 */
class OfficialSdkIntegrationTest {

    private suspend fun <T> withLoopbackServer(
        handler: (path: String, query: String?, headers: Map<String, String>, body: String) -> Pair<Int, String>,
        block: suspend (baseUrl: String) -> T,
    ): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery
            val hdrs = ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(", ") }
            val body = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            val (status, ssePayload) = handler(path, query, hdrs, body)
            val bytes = ssePayload.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun defaultJvmApiRegistryRegistersOfficialSdkProviders() {
        val registry = ApiRegistry()
        try {
            assertIs<OpenAiSdkCompletionsApi>(registry.get(KnownApi.OPENAI_COMPLETIONS))
            assertIs<OpenAiSdkResponsesApi>(registry.get(KnownApi.OPENAI_RESPONSES))
            assertIs<GoogleGenAiSdkApi>(registry.get(KnownApi.GOOGLE_GENERATIVE_AI))
            assertIs<GoogleGenAiSdkApi>(registry.get(KnownApi.GOOGLE_VERTEX))
            assertNotNull(registry.get(KnownApi.OPENAI_CODEX_RESPONSES))
        } finally {
            registry.close()
        }
    }

    @Test
    fun officialOpenAiSdkStreamsChatCompletionsWithReasoningAndToolCalls() = runBlocking {
        var capturedPath = ""
        var capturedAuth = ""
        var capturedCustomHeader = ""
        var capturedBody = ""

        val sse = listOf(
            """data: {"id":"chatcmpl-sdk-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Checking README. "},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-sdk-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"content":"Opening file."},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-sdk-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_sdk_1","type":"function","function":{"name":"read","arguments":"{\"path\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-sdk-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"type":"function","function":{"arguments":"\"README.md\"}"}}]},"finish_reason":"tool_calls"}]}""",
            """data: {"id":"chatcmpl-sdk-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130,"prompt_tokens_details":{"cached_tokens":20}}}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(
            handler = { path, _, headers, body ->
                capturedPath = path
                capturedAuth = headers["authorization"].orEmpty()
                capturedCustomHeader = headers["x-pik-trace"].orEmpty()
                capturedBody = body
                200 to sse
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model(
                    id = "gpt-4.1",
                    name = "GPT-4.1",
                    api = KnownApi.OPENAI_COMPLETIONS,
                    provider = KnownProvider.OPENAI,
                    baseUrl = "$baseUrl/v1",
                    cost = ModelCost(input = 2.0, output = 8.0, cacheRead = 0.5),
                )
                val readTool = Tool(
                    name = "read",
                    description = "Read a file",
                    parameters = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject { put("path", buildJsonObject { put("type", "string") }) })
                    },
                )
                val events = mutableListOf<AssistantMessageEvent>()
                val stream = registry.stream(
                    model = model,
                    context = Context(
                        systemPrompt = "Be concise",
                        messages = listOf(UserMessage("Read README.md")),
                        tools = listOf(readTool),
                    ),
                    options = SimpleStreamOptions(
                        apiKey = "sk-real-sdk-test",
                        headers = mapOf("X-Pik-Trace" to "trace-99"),
                        toolChoice = ToolChoice.AUTO,
                    ),
                )
                stream.collect { events += it }
                val msg = stream.result()

                assertEquals("/v1/chat/completions", capturedPath)
                assertEquals("Bearer sk-real-sdk-test", capturedAuth)
                assertEquals("trace-99", capturedCustomHeader)
                val reqJson = PikAiJson.parseToJsonElement(capturedBody).jsonObject
                assertEquals("gpt-4.1", reqJson["model"]?.jsonPrimitive?.content)
                assertEquals("read", reqJson["tools"]?.jsonArray?.first()?.jsonObject?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content)

                assertEquals(StopReason.TOOL_USE, msg.stopReason, "Unexpected error: ${msg.errorMessage}")
                assertEquals("chatcmpl-sdk-1", msg.responseId)
                assertEquals("Checking README. ", msg.thinkingContent())
                assertEquals("Opening file.", msg.textContent())
                val tc = msg.toolCalls().single()
                assertEquals("call_sdk_1", tc.id)
                assertEquals("read", tc.name)
                assertEquals("README.md", tc.arguments["path"]?.jsonPrimitive?.content)
                assertEquals(80L, msg.usage.input)
                assertEquals(20L, msg.usage.cacheRead)
                assertEquals(30L, msg.usage.output)
                assertTrue(msg.usage.cost.total > 0.0)
                assertTrue(events.any { it is AssistantMessageEvent.TextDelta })
                assertTrue(events.any { it is AssistantMessageEvent.ToolCallEnd })
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun officialOpenAiSdkStreamsResponsesApiWithReasoningAndFunctionCall() = runBlocking {
        var capturedPath = ""
        var capturedBody = ""

        val sse = listOf(
            """event: response.created
data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_sdk_42","object":"response","created_at":1700000000,"status":"in_progress","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[]}}""",
            """event: response.output_item.added
data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"id":"rs_1","type":"reasoning","summary":[]}}""",
            """event: response.reasoning_summary_text.delta
data: {"type":"response.reasoning_summary_text.delta","sequence_number":2,"item_id":"rs_1","output_index":0,"summary_index":0,"delta":"Analyzing request."}""",
            """event: response.reasoning_summary_text.done
data: {"type":"response.reasoning_summary_text.done","sequence_number":3,"item_id":"rs_1","output_index":0,"summary_index":0,"text":"Analyzing request."}""",
            """event: response.output_item.added
data: {"type":"response.output_item.added","sequence_number":4,"output_index":1,"item":{"id":"msg_1","type":"message","status":"in_progress","role":"assistant","content":[]}}""",
            """event: response.output_text.delta
data: {"type":"response.output_text.delta","sequence_number":5,"item_id":"msg_1","output_index":1,"content_index":0,"delta":"Hello "}""",
            """event: response.output_text.delta
data: {"type":"response.output_text.delta","sequence_number":6,"item_id":"msg_1","output_index":1,"content_index":0,"delta":"from GPT-5!"}""",
            """event: response.output_text.done
data: {"type":"response.output_text.done","sequence_number":7,"item_id":"msg_1","output_index":1,"content_index":0,"text":"Hello from GPT-5!"}""",
            """event: response.output_item.added
data: {"type":"response.output_item.added","sequence_number":8,"output_index":2,"item":{"id":"fc_item_7","type":"function_call","call_id":"call_77","name":"ls","arguments":""}}""",
            """event: response.function_call_arguments.delta
data: {"type":"response.function_call_arguments.delta","sequence_number":9,"item_id":"fc_item_7","output_index":2,"delta":"{\"path\":\".\"}"}""",
            """event: response.function_call_arguments.done
data: {"type":"response.function_call_arguments.done","sequence_number":10,"item_id":"fc_item_7","output_index":2,"arguments":"{\"path\":\".\"}"}""",
            """event: response.completed
data: {"type":"response.completed","sequence_number":11,"response":{"id":"resp_sdk_42","object":"response","created_at":1700000000,"status":"completed","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[],"usage":{"input_tokens":50,"input_tokens_details":{"cached_tokens":10},"output_tokens":25,"output_tokens_details":{"reasoning_tokens":8},"total_tokens":75}}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(
            handler = { path, _, _, body ->
                capturedPath = path
                capturedBody = body
                200 to sse
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model(
                    id = "gpt-5",
                    name = "GPT-5",
                    api = KnownApi.OPENAI_RESPONSES,
                    provider = KnownProvider.OPENAI,
                    baseUrl = "$baseUrl/v1",
                    reasoning = true,
                )
                val lsTool = Tool(
                    name = "ls",
                    description = "List dir",
                    parameters = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject { put("path", buildJsonObject { put("type", "string") }) })
                    },
                )
                val msg = registry.complete(
                    model = model,
                    context = Context(
                        systemPrompt = "Act as coder",
                        messages = listOf(UserMessage("List files")),
                        tools = listOf(lsTool),
                    ),
                    options = SimpleStreamOptions(apiKey = "sk-resp-sdk", reasoning = ThinkingLevel.MEDIUM),
                )

                assertEquals("/v1/responses", capturedPath)
                val reqJson = PikAiJson.parseToJsonElement(capturedBody).jsonObject
                assertEquals("gpt-5", reqJson["model"]?.jsonPrimitive?.content)
                assertEquals("Act as coder", reqJson["instructions"]?.jsonPrimitive?.content)

                assertEquals(StopReason.TOOL_USE, msg.stopReason, "Unexpected error: ${msg.errorMessage}")
                assertEquals("resp_sdk_42", msg.responseId)
                assertEquals("Analyzing request.", msg.thinkingContent())
                assertEquals("Hello from GPT-5!", msg.textContent())
                val tc = msg.toolCalls().single()
                assertEquals("call_77", tc.id)
                assertEquals("ls", tc.name)
                assertEquals(".", tc.arguments["path"]?.jsonPrimitive?.content)
                assertEquals(40L, msg.usage.input)
                assertEquals(10L, msg.usage.cacheRead)
                assertEquals(25L, msg.usage.output)
                assertEquals(8L, msg.usage.reasoning)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun officialGoogleGenAiSdkStreamsDeveloperApiWithThoughtAndToolCall() = runBlocking {
        var capturedPath = ""
        var capturedQuery = ""
        var capturedApiKey = ""
        var capturedBody = ""

        val sigBytes = Base64.getEncoder().encodeToString("sig-gemini-1".toByteArray(StandardCharsets.UTF_8))
        val sse = listOf(
            """data: {"responseId":"gem_resp_1","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"Planning steps...","thought":true,"thoughtSignature":"$sigBytes"}]}}]}""",
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Running grep."},{"functionCall":{"id":"gfc_1","name":"grep","args":{"pattern":"TODO"}},"thoughtSignature":"$sigBytes"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":60,"cachedContentTokenCount":15,"candidatesTokenCount":18,"thoughtsTokenCount":12,"totalTokenCount":90}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(
            handler = { path, query, headers, body ->
                capturedPath = path
                capturedQuery = query.orEmpty()
                capturedApiKey = headers["x-goog-api-key"].orEmpty()
                capturedBody = body
                200 to sse
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model(
                    id = "gemini-2.5-pro",
                    name = "Gemini 2.5 Pro",
                    api = KnownApi.GOOGLE_GENERATIVE_AI,
                    provider = KnownProvider.GOOGLE,
                    baseUrl = "$baseUrl/v1beta",
                    reasoning = true,
                    cost = ModelCost(input = 1.25, output = 10.0, cacheRead = 0.3125),
                )
                val grepTool = Tool(
                    name = "grep",
                    description = "Search text",
                    parameters = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject { put("pattern", buildJsonObject { put("type", "string") }) })
                    },
                )
                val msg = registry.complete(
                    model = model,
                    context = Context(
                        systemPrompt = "Search cleanly",
                        messages = listOf(UserMessage("Find TODOs")),
                        tools = listOf(grepTool),
                    ),
                    options = SimpleStreamOptions(
                        apiKey = "AIza-sdk-real-test",
                        reasoning = ThinkingLevel.LOW,
                        toolChoice = ToolChoice.AUTO,
                    ),
                )

                assertTrue(capturedPath.endsWith("/v1beta/models/gemini-2.5-pro:streamGenerateContent"), "Unexpected path: $capturedPath")
                assertTrue("alt=sse" in capturedQuery)
                assertEquals("AIza-sdk-real-test", capturedApiKey)
                val reqJson = PikAiJson.parseToJsonElement(capturedBody).jsonObject
                assertNotNull(reqJson["systemInstruction"])
                assertNotNull(reqJson["tools"])

                assertEquals(StopReason.TOOL_USE, msg.stopReason, "Unexpected error: ${msg.errorMessage}")
                assertEquals("gem_resp_1", msg.responseId)
                assertEquals("Planning steps...", msg.thinkingContent())
                assertEquals("Running grep.", msg.textContent())
                val tc = msg.toolCalls().single()
                assertEquals("gfc_1", tc.id)
                assertEquals("grep", tc.name)
                assertEquals("TODO", tc.arguments["pattern"]?.jsonPrimitive?.content)
                assertEquals(sigBytes, tc.thoughtSignature)
                assertEquals(45L, msg.usage.input)
                assertEquals(15L, msg.usage.cacheRead)
                assertEquals(30L, msg.usage.output)
                assertEquals(12L, msg.usage.reasoning)
                assertTrue(msg.usage.cost.total > 0.0)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun officialGoogleGenAiSdkStreamsVertexAiExpressMode() = runBlocking {
        var capturedPath = ""
        val sse = """data: {"responseId":"vtx_1","candidates":[{"content":{"role":"model","parts":[{"text":"Hello from Vertex AI!"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":6,"totalTokenCount":18}}""" + "\n\n"

        withLoopbackServer(
            handler = { path, _, _, _ ->
                capturedPath = path
                200 to sse
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model(
                    id = "gemini-2.5-flash",
                    name = "Gemini 2.5 Flash (Vertex)",
                    api = KnownApi.GOOGLE_VERTEX,
                    provider = KnownProvider.GOOGLE_VERTEX,
                    baseUrl = "$baseUrl/v1beta1",
                )
                val msg = registry.complete(
                    model = model,
                    context = Context(messages = listOf(UserMessage("Say hi"))),
                    options = SimpleStreamOptions(apiKey = "vertex-express-key"),
                )

                assertTrue(capturedPath.contains("gemini-2.5-flash:streamGenerateContent"), "Unexpected path: $capturedPath")
                assertEquals(StopReason.STOP, msg.stopReason)
                assertEquals("Hello from Vertex AI!", msg.textContent())
                assertEquals(12L, msg.usage.input)
                assertEquals(6L, msg.usage.output)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun fileCredentialStoreRoundTripsAndPreservesUnknownEntries() = runBlocking {
        val tempDir = Files.createTempDirectory("pik-auth-test-")
        try {
            val authFile = tempDir.resolve("auth.json")
            Files.writeString(
                authFile,
                """{"custom-provider":{"type":"api_key","key":"keep-me","extra":"preserved"}}""",
                StandardCharsets.UTF_8,
            )

            val store = FileCredentialStore(authFile)
            store.modify("google") { ApiKeyCredential(key = "AIza-saved") }
            store.modify("openai-codex") {
                OAuthCredential(
                    access = "acc_1",
                    refresh = "ref_1",
                    expires = 1999999999999L,
                    accountId = "acct_9",
                )
            }

            // Reload from disk in fresh instance
            val reloaded = FileCredentialStore(authFile)
            val googleCred = assertIs<ApiKeyCredential>(reloaded.read("google"))
            assertEquals("AIza-saved", googleCred.key)
            val codexCred = assertIs<OAuthCredential>(reloaded.read("openai-codex"))
            assertEquals("acc_1", codexCred.access)
            assertEquals("acct_9", codexCred.accountId)

            // Verify unknown provider entry survived untouched on disk
            val rawJson = PikAiJson.parseToJsonElement(Files.readString(authFile)).jsonObject
            assertEquals("preserved", rawJson["custom-provider"]?.jsonObject?.get("extra")?.jsonPrimitive?.content)

            reloaded.delete("google")
            assertNull(FileCredentialStore(authFile).read("google"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun localOAuthCallbackServerReceivesCodeAndState() = runBlocking {
        val freePort = ServerSocket(0).use { it.localPort }
        val handle = startOAuthCallbackServer(
            providerName = "OpenAI",
            host = "127.0.0.1",
            port = freePort,
            path = "/auth/callback",
            expectedState = "state-xyz",
        )
        try {
            val deferred = async(Dispatchers.IO) { handle.awaitCallback() }
            val conn = URL("http://127.0.0.1:$freePort/auth/callback?code=code_ok_123&state=state-xyz")
                .openConnection() as HttpURLConnection
            val status = conn.responseCode
            val html = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            conn.disconnect()

            val params = deferred.await()
            assertEquals(200, status)
            assertTrue("Authentication successful" in html || "OpenAI" in html)
            assertEquals("code_ok_123", params["code"])
            assertEquals("state-xyz", params["state"])
        } finally {
            handle.close()
        }
    }

    @Test
    fun oauthCallbackWinsImmediatelyEvenWhenManualStdinBlocksForever() = runBlocking {
        val freePort = ServerSocket(0).use { it.localPort }
        val handle = startOAuthCallbackServer(
            providerName = "OpenAI",
            host = "127.0.0.1",
            port = freePort,
            path = "/auth/callback",
            expectedState = "st_block",
        )
        val neverCompletingLatch = java.util.concurrent.CountDownLatch(1)
        val blockingInteraction = object : AuthInteraction {
            override suspend fun prompt(prompt: AuthPrompt): String = withContext(Dispatchers.IO) {
                // Simulates non-interruptible blocking Windows System.in.readLine()
                while (true) {
                    try {
                        neverCompletingLatch.await()
                        break
                    } catch (_: InterruptedException) {
                        // Windows ReadFile ignores thread interrupt
                    }
                }
                ""
            }

            override fun notify(event: AuthEvent) = Unit
        }
        try {
            val raceDeferred = async {
                raceCallbackOrManual(
                    callbackServer = handle,
                    interaction = blockingInteraction,
                    prompt = AuthPrompt.ManualCode("Paste URL"),
                    parseManual = { error("should not parse") },
                )
            }
            delay(50)
            val conn = URL("http://127.0.0.1:$freePort/auth/callback?code=cb_fast_1&state=st_block&client_id=cid_1")
                .openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            conn.inputStream.close()
            conn.disconnect()

            val params = withTimeout(3_000) { raceDeferred.await() }
            assertEquals("cb_fast_1", params["code"])
            assertEquals("cid_1", params["client_id"])
        } finally {
            neverCompletingLatch.countDown()
            handle.close()
        }
    }

    @Test
    fun oauthCallbackSurvivesImmediateStdinEofUnderGradlePipe() = runBlocking {
        val freePort = ServerSocket(0).use { it.localPort }
        val handle = startOAuthCallbackServer(
            providerName = "OpenAI",
            host = "127.0.0.1",
            port = freePort,
            path = "/auth/callback",
            expectedState = "st_eof",
        )
        val eofInteraction = object : AuthInteraction {
            override suspend fun prompt(prompt: AuthPrompt): String = "" // immediate EOF
            override fun notify(event: AuthEvent) = Unit
        }
        try {
            val raceDeferred = async {
                raceCallbackOrManual(
                    callbackServer = handle,
                    interaction = eofInteraction,
                    prompt = AuthPrompt.ManualCode("Paste URL"),
                    parseManual = { error("EOF must not trigger parse failure") },
                )
            }
            delay(100)
            val conn = URL("http://127.0.0.1:$freePort/auth/callback?code=cb_eof_1&state=st_eof&client_id=cid_2")
                .openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            conn.inputStream.close()
            conn.disconnect()

            val params = withTimeout(3_000) { raceDeferred.await() }
            assertEquals("cb_eof_1", params["code"])
            assertEquals("cid_2", params["client_id"])
        } finally {
            handle.close()
        }
    }

    @Test
    fun sdkClientPoolReusesClientsDefersCloseWhileInFlightAndApiRegistryCleansUp() = runBlocking {
        val closed = mutableListOf<String>()
        var counter = 0
        val pool = SdkClientPool<String, String>(maxEntries = 2) { closed += it }

        val leaseA1 = pool.acquire("a") { "client-${++counter}" }
        val leaseA2 = pool.acquire("a") { "client-${++counter}" }
        assertSame(leaseA1.client, leaseA2.client)
        assertEquals(1, counter)
        assertEquals(1, pool.size())
        pool.release(leaseA2) // leaseA1 still active (refCount == 1)

        val leaseB = pool.acquire("b") { "client-${++counter}" }
        pool.release(leaseB) // idle in pool

        // Adding "c" evicts LRU ("a"), which is still held by leaseA1 -> must NOT close yet
        val leaseC = pool.acquire("c") { "client-${++counter}" }
        assertEquals(2, pool.size())
        assertTrue(closed.isEmpty(), "Evicted in-flight client must not be closed before release: $closed")

        pool.release(leaseA1)
        assertEquals(listOf("client-1"), closed)

        pool.release(leaseC)
        pool.closeAll()
        assertEquals(0, pool.size())
        assertEquals(setOf("client-1", "client-2", "client-3"), closed.toSet())

        // Verify real OpenAiSdkCompletionsApi pools client across turns and releases on registry.close()
        val sse = listOf(
            """data: {"id":"chatcmpl-pool","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(handler = { _, _, _, _ -> 200 to sse }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            val api = assertIs<OpenAiSdkCompletionsApi>(registry.get(KnownApi.OPENAI_COMPLETIONS))
            val model = Model(
                id = "gpt-4.1",
                name = "GPT-4.1",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                baseUrl = "$baseUrl/v1",
            )
            repeat(2) {
                val msg = registry.complete(
                    model = model,
                    context = Context(messages = listOf(UserMessage("ping $it"))),
                    options = SimpleStreamOptions(apiKey = "sk-pool-test"),
                )
                assertEquals("ok", msg.textContent())
            }
            assertEquals(1, api.clientPool.size())
            registry.close()
            assertEquals(0, api.clientPool.size())
        }
    }

    @Test
    fun openAiSdkCompletionsHonorsModelCompatAndCustomReasoningField() = runBlocking {
        val capturedBodies = mutableListOf<String>()
        val sse = listOf(
            """data: {"id":"chatcmpl-compat","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"thought_delta":"Step 1. "},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-compat","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"content":"Done."},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(
            handler = { _, _, _, body ->
                capturedBodies += body
                200 to sse
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                // 1) Third-party OpenAI-compatible reasoning model with custom reasoningField & stream_options disabled
                val deepSeekLike = Model(
                    id = "deepseek-reasoner",
                    name = "DeepSeek Reasoner",
                    api = KnownApi.OPENAI_COMPLETIONS,
                    provider = KnownProvider.DEEPSEEK,
                    baseUrl = "$baseUrl/v1",
                    reasoning = true,
                    maxTokens = 256,
                    compat = ModelCompat(
                        supportsStreamUsage = false,
                        reasoningField = "thought_delta",
                    ),
                )
                val msg1 = registry.complete(
                    model = deepSeekLike,
                    context = Context(systemPrompt = "Be precise", messages = listOf(UserMessage("Solve"))),
                    options = SimpleStreamOptions(apiKey = "ds-key", reasoning = ThinkingLevel.HIGH),
                )
                assertEquals("Step 1. ", msg1.thinkingContent())
                assertEquals("Done.", msg1.textContent())

                val req1 = PikAiJson.parseToJsonElement(capturedBodies[0]).jsonObject
                assertEquals("system", req1["messages"]?.jsonArray?.first()?.jsonObject?.get("role")?.jsonPrimitive?.content)
                assertEquals("256", req1["max_tokens"]?.jsonPrimitive?.content)
                assertNull(req1["max_completion_tokens"])
                assertNull(req1["stream_options"])
                assertNull(req1["reasoning_effort"])
                assertNull(req1["thought_delta"])

                // 2) Explicit ModelCompat enabling developer role, max_completion_tokens, stream_options, reasoning_effort
                val compatEnabled = deepSeekLike.copy(
                    compat = ModelCompat(
                        supportsDeveloperRole = true,
                        maxTokensField = "max_completion_tokens",
                        supportsStreamUsage = true,
                        supportsReasoningEffort = true,
                    ),
                )
                registry.complete(
                    model = compatEnabled,
                    context = Context(systemPrompt = "Be precise", messages = listOf(UserMessage("Solve"))),
                    options = SimpleStreamOptions(apiKey = "ds-key", reasoning = ThinkingLevel.MEDIUM),
                )
                val req2 = PikAiJson.parseToJsonElement(capturedBodies[1]).jsonObject
                assertEquals("developer", req2["messages"]?.jsonArray?.first()?.jsonObject?.get("role")?.jsonPrimitive?.content)
                assertEquals("256", req2["max_completion_tokens"]?.jsonPrimitive?.content)
                assertNull(req2["max_tokens"])
                assertNotNull(req2["stream_options"])
                assertEquals("medium", req2["reasoning_effort"]?.jsonPrimitive?.content)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun oauthCallbackServerEscapesXssRejectsNonLoopbackAndValidatesBrowserUrl() = runBlocking {
        // 1) HTML escaping helper prevents reflected XSS
        val rendered = renderOAuthHtml("Auth <Failed>", "<script>alert('xss')</script>")
        assertFalse("<script>" in rendered)
        assertTrue("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;" in rendered)

        // 2) Non-loopback host binding is rejected
        assertFailsWith<IllegalArgumentException> {
            startOAuthCallbackServer(
                providerName = "OpenAI",
                host = "0.0.0.0",
                port = 0,
                path = "/auth/callback",
                expectedState = "st",
            )
        }

        // 3) Unsafe browser URL schemes are rejected before OS dispatch
        assertFalse(openBrowserUrl("file:///etc/passwd"))
        assertFalse(openBrowserUrl("javascript:alert(1)"))

        // 4) Live callback error response escapes HTML and emits security headers
        val freePort = ServerSocket(0).use { it.localPort }
        val handle = startOAuthCallbackServer(
            providerName = "OpenAI",
            host = "127.0.0.1",
            port = freePort,
            path = "/auth/callback",
            expectedState = "st_xss",
        )
        try {
            // Unauthenticated error without matching state must be rejected with state mismatch (CSRF DoS protection)
            val csrfConn = URL("http://127.0.0.1:$freePort/auth/callback?error=access_denied&error_description=%3Cimg+src%3Dx+onerror%3Dalert(1)%3E")
                .openConnection() as HttpURLConnection
            assertEquals(400, csrfConn.responseCode)
            val csrfBody = csrfConn.errorStream.readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue("OAuth state mismatch" in csrfBody, "Expected state mismatch before trusting error: $csrfBody")
            csrfConn.disconnect()

            // Authenticated error with matching state escapes HTML and emits security headers
            val conn = URL("http://127.0.0.1:$freePort/auth/callback?state=st_xss&error=access_denied&error_description=%3Cimg+src%3Dx+onerror%3Dalert(1)%3E")
                .openConnection() as HttpURLConnection
            assertEquals(400, conn.responseCode)
            assertEquals("nosniff", conn.getHeaderField("X-Content-Type-Options"))
            assertTrue(conn.getHeaderField("Content-Security-Policy").orEmpty().contains("default-src 'none'"))
            val body = conn.errorStream.readAllBytes().toString(StandardCharsets.UTF_8)
            assertFalse("<img" in body, "Raw HTML tag must not appear in callback error page: $body")
            assertTrue("&lt;img src=x onerror=alert(1)&gt;" in body, "Expected escaped error_description in: $body")
            conn.disconnect()
        } finally {
            handle.close()
        }
    }

    @Test
    fun officialOpenAiAndGoogleSdksHandleMultimodalParallelToolResults() = runBlocking {
        val samplePngB64 = Base64.getEncoder().encodeToString("PNGDATA".toByteArray(StandardCharsets.UTF_8))
        val capturedBodies = mutableListOf<String>()

        val chatSse = listOf(
            """data: {"id":"chatcmpl-mm","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4.1","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
        val respSse = listOf(
            """event: response.created
data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_mm","object":"response","created_at":1700000000,"status":"in_progress","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[]}}""",
            """event: response.output_item.added
data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"id":"m1","type":"message","status":"in_progress","role":"assistant","content":[]}}""",
            """event: response.output_text.delta
data: {"type":"response.output_text.delta","sequence_number":2,"item_id":"m1","output_index":0,"content_index":0,"delta":"ok"}""",
            """event: response.output_text.done
data: {"type":"response.output_text.done","sequence_number":3,"item_id":"m1","output_index":0,"content_index":0,"text":"ok"}""",
            """event: response.completed
data: {"type":"response.completed","sequence_number":4,"response":{"id":"resp_mm","object":"response","created_at":1700000000,"status":"completed","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[]}}""",
        ).joinToString("\n\n", postfix = "\n\n")
        val geminiSse = """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""" + "\n\n"

        withLoopbackServer(
            handler = { path, _, _, body ->
                capturedBodies += body
                when {
                    "/chat/completions" in path -> 200 to chatSse
                    "/responses" in path -> 200 to respSse
                    else -> 200 to geminiSse
                }
            },
        ) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val asst = AssistantMessage(
                    content = listOf(
                        ToolCall("c1", "read", buildJsonObject { put("path", "shot.png") }),
                        ToolCall("c2", "read", buildJsonObject { put("path", "info.txt") }),
                    ),
                    api = KnownApi.OPENAI_COMPLETIONS,
                    provider = KnownProvider.OPENAI,
                    model = "gpt-4.1",
                    usage = Usage.empty(),
                    stopReason = StopReason.TOOL_USE,
                )
                val tr1 = ToolResultMessage("c1", "read", listOf(TextContent("img"), ImageContent(samplePngB64, "image/png")), isError = false)
                val tr2 = ToolResultMessage("c2", "read", listOf(TextContent("txt")), isError = false)
                val ctx = Context(messages = listOf(UserMessage("Inspect"), asst, tr1, tr2))

                val visionInput = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE)
                // 1) OpenAI SDK Chat Completions: contiguous tool messages followed by single user image message
                registry.complete(
                    Model("gpt-4.1", "GPT-4.1", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, "$baseUrl/v1", input = visionInput),
                    ctx,
                    SimpleStreamOptions(apiKey = "sk-test"),
                )
                val chatJson = PikAiJson.parseToJsonElement(capturedBodies[0]).jsonObject
                val chatRoles = chatJson["messages"]!!.jsonArray.map { it.jsonObject["role"]!!.jsonPrimitive.content }
                assertEquals(listOf("user", "assistant", "tool", "tool", "user"), chatRoles)

                // 2) OpenAI SDK Responses: function_call_output with image uses array output
                registry.complete(
                    Model("gpt-5", "GPT-5", KnownApi.OPENAI_RESPONSES, KnownProvider.OPENAI, "$baseUrl/v1", input = visionInput),
                    ctx,
                    SimpleStreamOptions(apiKey = "sk-test"),
                )
                val respInput = PikAiJson.parseToJsonElement(capturedBodies[1]).jsonObject["input"]!!.jsonArray
                val fnOutputs = respInput.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "function_call_output" }
                assertEquals(2, fnOutputs.size)
                val outArr = assertIs<JsonArray>(fnOutputs[0].jsonObject["output"])
                assertTrue(outArr.any { it.jsonObject["type"]?.jsonPrimitive?.content == "input_image" })
                assertEquals("txt", fnOutputs[1].jsonObject["output"]?.jsonPrimitive?.content)

                // 3) Google GenAI SDK Gemini 2.5 vs Gemini 3
                val googleApi = assertIs<GoogleGenAiSdkApi>(registry.get(KnownApi.GOOGLE_GENERATIVE_AI))
                val contents25 = googleApi.convertContents(
                    ctx.messages,
                    Model("gemini-2.5-pro", "Gemini 2.5", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "$baseUrl/v1beta", input = visionInput),
                )
                assertEquals(4, contents25.size)
                assertEquals(2, contents25[2].parts().get().size)
                assertTrue(contents25[3].parts().get().any { it.inlineData().isPresent })

                val contents3 = googleApi.convertContents(
                    ctx.messages,
                    Model("gemini-3.0-pro", "Gemini 3", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "$baseUrl/v1beta", input = visionInput),
                )
                assertEquals(3, contents3.size)
                val fnResp3 = contents3[2].parts().get()[0].functionResponse().get()
                assertTrue(fnResp3.parts().isPresent && fnResp3.parts().get().size == 1)
                assertEquals("image/png", fnResp3.parts().get()[0].inlineData().get().mimeType().get())
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun kmpFallbackRegistryOnJvmIncludesGoogleVertex() {
        val registry = ApiRegistry(useOfficialSdks = false)
        try {
            assertIs<GoogleGenerativeAiApi>(registry.get(KnownApi.GOOGLE_GENERATIVE_AI))
            assertIs<GoogleGenerativeAiApi>(registry.get(KnownApi.GOOGLE_VERTEX))
        } finally {
            registry.close()
        }
    }

    @Test
    fun officialSdkAuditHardeningNoProxyIpv6CidrReplayOrderAndGoogleBearerAuth() = runBlocking {
        // 1. NO_PROXY IPv6 unbracketed/bracketed, *.wildcard, and IPv4/IPv6 CIDR matching
        val noProxy = dev.pik.ai.util.parseNoProxyList("::1, [fe80::1]:8080, *.internal.corp, 10.0.0.0/8, fc00::/7")
        assertTrue(dev.pik.ai.util.shouldBypassProxy("::1", 443, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("[::1]", 80, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("0:0:0:0:0:0:0:1", 443, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("fe80::1", 8080, noProxy))
        assertFalse(dev.pik.ai.util.shouldBypassProxy("fe80::1", 443, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("api.internal.corp", 443, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("10.25.0.7", 443, noProxy))
        assertFalse(dev.pik.ai.util.shouldBypassProxy("11.25.0.7", 443, noProxy))
        assertTrue(dev.pik.ai.util.shouldBypassProxy("fd12:3456::1", 443, noProxy))

        // 2. OpenAiSdkCompletionsApi captures thinkingSignature = "reasoning_content" and replays it
        val capturedChatBodies = mutableListOf<String>()
        val chatSse = listOf(
            """data: {"id":"cmpl-r1","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"deep step"},"finish_reason":null}]}""",
            """data: {"id":"cmpl-r1","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"content":"answer"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
        withLoopbackServer(handler = { _, _, _, body ->
            capturedChatBodies += body
            200 to chatSse
        }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model("deepseek-reasoner", "DeepSeek", KnownApi.OPENAI_COMPLETIONS, "deepseek", "$baseUrl/v1", reasoning = true)
                val first = registry.complete(model, Context(messages = listOf(UserMessage("q1"))), SimpleStreamOptions(apiKey = "sk-ds"))
                val th = first.content.filterIsInstance<dev.pik.ai.model.ThinkingContent>().single()
                assertEquals("reasoning_content", th.thinkingSignature)

                registry.complete(
                    model,
                    Context(messages = listOf(UserMessage("q1"), first, UserMessage("q2"))),
                    SimpleStreamOptions(apiKey = "sk-ds"),
                )
                val replayJson = PikAiJson.parseToJsonElement(capturedChatBodies[1]).jsonObject
                val asstTurn = replayJson["messages"]!!.jsonArray[1].jsonObject
                assertEquals("deep step", asstTurn["reasoning_content"]?.jsonPrimitive?.content)
            } finally {
                registry.close()
            }
        }

        // 3. OpenAiSdkResponsesApi preserves interleaved replay order and skips unencrypted reasoning safely
        var capturedRespBody = ""
        val respSse = listOf(
            """event: response.created
data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_ord","object":"response","created_at":1700000000,"status":"in_progress","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[]}}""",
            """event: response.output_text.done
data: {"type":"response.output_text.done","sequence_number":1,"item_id":"msg_1","output_index":0,"content_index":0,"text":"Standalone done text"}""",
            """event: response.completed
data: {"type":"response.completed","sequence_number":2,"response":{"id":"resp_ord","object":"response","created_at":1700000000,"status":"completed","model":"gpt-5","output":[],"parallel_tool_calls":true,"tool_choice":"auto","tools":[]}}""",
        ).joinToString("\n\n", postfix = "\n\n")
        withLoopbackServer(handler = { _, _, _, body ->
            capturedRespBody = body
            200 to respSse
        }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model("gpt-5", "GPT-5", KnownApi.OPENAI_RESPONSES, KnownProvider.OPENAI, "$baseUrl/v1", reasoning = true)
                val prevAsst = AssistantMessage(
                    content = listOf(
                        dev.pik.ai.model.ThinkingContent(
                            thinking = "encrypted thought",
                            thinkingSignature = """{"type":"reasoning","id":"rs_enc_1","encrypted_content":"gAAAA_cipher","summary":[{"type":"summary_text","text":"encrypted thought"}]}""",
                        ),
                        dev.pik.ai.model.ThinkingContent(
                            thinking = "unencrypted thought",
                            thinkingSignature = """{"type":"reasoning","id":"rs_plain"}""",
                        ),
                        TextContent("before call"),
                        ToolCall("call_ord_1", "ls", buildJsonObject { put("path", ".") }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
                val msg = registry.complete(
                    model,
                    Context(
                        messages = listOf(
                            UserMessage("go"),
                            prevAsst,
                            ToolResultMessage("call_ord_1", "ls", listOf(TextContent("ok"))),
                        ),
                    ),
                    SimpleStreamOptions(apiKey = "sk-resp"),
                )
                assertEquals("Standalone done text", msg.textContent())
                val inputArr = PikAiJson.parseToJsonElement(capturedRespBody).jsonObject["input"]!!.jsonArray
                val types = inputArr.map { it.jsonObject["type"]?.jsonPrimitive?.content ?: it.jsonObject["role"]?.jsonPrimitive?.content }
                val rsIdx = types.indexOf("reasoning")
                val asstMsgIdx = types.lastIndexOf("message")
                val fcIdx = types.indexOf("function_call")
                assertTrue(rsIdx in 1 until asstMsgIdx && asstMsgIdx < fcIdx, "Expected user < reasoning < assistant message < function_call order, got: $types")
                assertEquals(1, types.count { it == "reasoning" }, "Unencrypted reasoning without encrypted_content must be skipped")
            } finally {
                registry.close()
            }
        }

        // 4. GoogleGenAiSdkApi supports bearer-only gateway auth (no bogus apiKey) & standalone thoughtSignature type safety
        var capturedGoogleAuth = ""
        var capturedGoogleKeyHeader: String? = null
        val sigBytes = Base64.getEncoder().encodeToString("sig-standalone".toByteArray(StandardCharsets.UTF_8))
        val googleSse = listOf(
            """data: {"responseId":"gem_auth_1","candidates":[{"content":{"role":"model","parts":[{"text":"Thinking...","thought":true}]}}]}""",
            """data: {"candidates":[{"content":{"role":"model","parts":[{"thoughtSignature":"$sigBytes"}]},"finishReason":"STOP"}]}""",
        ).joinToString("\n\n", postfix = "\n\n")
        withLoopbackServer(handler = { _, _, headers, _ ->
            capturedGoogleAuth = headers["authorization"].orEmpty()
            capturedGoogleKeyHeader = headers["x-goog-api-key"]
            200 to googleSse
        }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = Model(
                    id = "gemini-2.5-pro",
                    name = "Gemini 2.5 Pro",
                    api = KnownApi.GOOGLE_GENERATIVE_AI,
                    provider = KnownProvider.GOOGLE,
                    baseUrl = "$baseUrl/v1beta",
                    headers = mapOf("x-goog-api-key" to "should-be-removed"),
                )
                val msg = registry.complete(
                    model = model,
                    context = Context(messages = listOf(UserMessage("hi"))),
                    options = SimpleStreamOptions(
                        headers = mapOf(
                            "x-goog-api-key" to null,
                            "Authorization" to "Bearer gw-custom-token",
                        ),
                    ),
                )
                assertEquals(StopReason.STOP, msg.stopReason, "Bearer-only custom gateway failed: ${msg.errorMessage}")
                assertEquals("Bearer gw-custom-token", capturedGoogleAuth)
                assertTrue(capturedGoogleKeyHeader.isNullOrEmpty(), "Must not send bogus x-goog-api-key header, got: '$capturedGoogleKeyHeader'")
                // Standalone thoughtSignature without thought=true must NOT attach to ThinkingContent; it creates TextContent
                assertEquals(1, msg.content.filterIsInstance<dev.pik.ai.model.ThinkingContent>().size)
                assertNull(msg.content.filterIsInstance<dev.pik.ai.model.ThinkingContent>().single().thinkingSignature)
                assertEquals(sigBytes, msg.content.filterIsInstance<TextContent>().single().textSignature)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun officialOpenAiSdkCompletionsSupportsZaiGlmThinkingAndToolStream() = runBlocking {
        val capturedBodies = mutableListOf<String>()
        val sse = listOf(
            """data: {"id":"cmpl-zai-sdk","object":"chat.completion.chunk","created":1700000000,"model":"glm-5.4","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"zai sdk thought"},"finish_reason":null}]}""",
            """data: {"id":"cmpl-zai-sdk","object":"chat.completion.chunk","created":1700000000,"model":"glm-5.4","choices":[{"index":0,"delta":{"content":"zai sdk ok"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        withLoopbackServer(handler = { _, _, _, body ->
            capturedBodies += body
            200 to sse
        }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                val model = dev.pik.ai.model.BuiltInModels.zaiCodingCn.first { it.id == "glm-5.4" }.copy(
                    baseUrl = "$baseUrl/api/coding/paas/v4",
                )
                val tool = dev.pik.ai.model.Tool(
                    name = "ping",
                    description = "Ping tool",
                    parameters = buildJsonObject { put("type", "object") },
                )

                val msg1 = registry.complete(
                    model = model,
                    context = Context(messages = listOf(UserMessage("hi")), tools = listOf(tool)),
                    options = SimpleStreamOptions(apiKey = "cn-sdk-key", reasoning = dev.pik.ai.model.ThinkingLevel.MAX),
                )
                assertEquals("zai sdk ok", msg1.textContent())
                assertEquals("zai sdk thought", msg1.thinkingContent())
                val req1 = PikAiJson.parseToJsonElement(capturedBodies[0]).jsonObject
                assertEquals(true, req1["tool_stream"]?.jsonPrimitive?.booleanOrNull)
                assertEquals("enabled", req1["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
                assertEquals(false, req1["thinking"]?.jsonObject?.get("clear_thinking")?.jsonPrimitive?.booleanOrNull)
                assertEquals("max", req1["reasoning_effort"]?.jsonPrimitive?.content)
                assertNotNull(req1["max_tokens"])

                // Off reasoning omits reasoning_effort and sends thinking.type=disabled
                registry.complete(
                    model = model,
                    context = Context(messages = listOf(UserMessage("hi"))),
                    options = SimpleStreamOptions(apiKey = "cn-sdk-key", reasoning = dev.pik.ai.model.ThinkingLevel.OFF),
                )
                val req2 = PikAiJson.parseToJsonElement(capturedBodies[1]).jsonObject
                assertEquals("disabled", req2["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
                assertNull(req2["reasoning_effort"])
                assertNull(req2["tool_stream"])
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun officialSdksSupportNewTsPiCatalogModelsDeepSeekV4Grok47AndGeminiHelium() = runBlocking {
        val capturedBodies = mutableListOf<String>()
        val completionsSse = listOf(
            """data: {"id":"cmpl-ds","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"ds step"},"finish_reason":null}]}""",
            """data: {"id":"cmpl-ds","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"ds ok"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
        val responsesSse = listOf(
            """data: {"type":"response.created","response":{"id":"resp_grok","model":"grok-4.7"}}""",
            """data: {"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress","content":[]}}""",
            """data: {"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"grok ok"}""",
            """data: {"type":"response.output_text.done","item_id":"msg_1","output_index":0,"content_index":0,"text":"grok ok"}""",
            """data: {"type":"response.completed","response":{"id":"resp_grok","status":"completed","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        ).joinToString("\n\n", postfix = "\n\n")
        val geminiSse = """data: {"responseId":"gem_he","modelVersion":"gemini-helium","candidates":[{"content":{"role":"model","parts":[{"text":"helium ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5,"totalTokenCount":15}}""" + "\n\n"

        withLoopbackServer(handler = { path, _, _, body ->
            capturedBodies += body
            when {
                "/chat/completions" in path -> 200 to completionsSse
                "/responses" in path -> 200 to responsesSse
                else -> 200 to geminiSse
            }
        }) { baseUrl ->
            val registry = ApiRegistry(scope = this, useOfficialSdks = true)
            try {
                // 1. DeepSeek V4 Pro via OpenAI Java SDK
                val dsPro = dev.pik.ai.model.BuiltInModels.all
                    .first { it.provider == KnownProvider.DEEPSEEK && it.id == "deepseek-v4-pro" }
                    .copy(baseUrl = baseUrl)
                val dsMsg = registry.complete(
                    dsPro,
                    Context(messages = listOf(UserMessage("hi"))),
                    SimpleStreamOptions(apiKey = "ds-key", reasoning = dev.pik.ai.model.ThinkingLevel.MAX),
                )
                assertEquals("ds ok", dsMsg.textContent())
                val dsReq = PikAiJson.parseToJsonElement(capturedBodies[0]).jsonObject
                assertEquals("enabled", dsReq["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
                assertEquals("max", dsReq["reasoning_effort"]?.jsonPrimitive?.content)

                // 2. xAI Grok 4.7 via OpenAI Responses SDK
                val grok47 = dev.pik.ai.model.BuiltInModels.all
                    .first { it.provider == KnownProvider.XAI && it.id == "grok-4.7" }
                    .copy(baseUrl = "$baseUrl/v1")
                val grokMsg = registry.complete(
                    grok47,
                    Context(messages = listOf(UserMessage("hi"))),
                    SimpleStreamOptions(apiKey = "xai-key", reasoning = dev.pik.ai.model.ThinkingLevel.XHIGH),
                )
                assertEquals("grok ok", grokMsg.textContent())
                val grokReq = PikAiJson.parseToJsonElement(capturedBodies[1]).jsonObject
                assertEquals("xhigh", grokReq["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

                // 3. Google Gemini Helium via Google GenAI SDK sends thinkingLevel = XHIGH
                val helium = dev.pik.ai.model.BuiltInModels.all
                    .first { it.provider == KnownProvider.GOOGLE && it.id == "gemini-helium" }
                    .copy(baseUrl = "$baseUrl/v1beta")
                val gemMsg = registry.complete(
                    helium,
                    Context(messages = listOf(UserMessage("hi"))),
                    SimpleStreamOptions(apiKey = "gem-key", reasoning = dev.pik.ai.model.ThinkingLevel.XHIGH),
                )
                assertEquals("helium ok", gemMsg.textContent())
                val gemReq = PikAiJson.parseToJsonElement(capturedBodies[2]).jsonObject
                val gemThinking = gemReq["generationConfig"]?.jsonObject?.get("thinkingConfig")?.jsonObject
                assertEquals("XHIGH", gemThinking?.get("thinkingLevel")?.jsonPrimitive?.content)
                assertNull(gemThinking?.get("thinkingBudget"))
            } finally {
                registry.close()
            }
        }
    }
}
