package dev.pik.ai

import dev.pik.ai.api.GoogleGenerativeAiApi
import dev.pik.ai.api.OpenAiCompletionsApi
import dev.pik.ai.api.OpenAiResponsesApi
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.auth.LoginOptions
import dev.pik.ai.auth.ModelAuth
import dev.pik.ai.auth.OAuthAuthHandler
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.ProviderAuthDefinition
import dev.pik.ai.auth.isSafeBrowserUrl
import dev.pik.ai.auth.normalizeOAuthBindHost
import dev.pik.ai.auth.parseChatGptManualCallback
import dev.pik.ai.auth.parseOAuthQueryParams
import dev.pik.ai.auth.requireValidOAuthPort
import dev.pik.ai.auth.sanitizeOAuthErrorText
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.isContextOverflow
import dev.pik.ai.util.parseStreamingJson
import dev.pik.ai.util.parseToolCallArguments
import dev.pik.ai.util.transformMessages
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent as KtorTextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cycle4AiHardeningTest {

    @Test
    fun openAiCompletionsHandlesInBandSseErrorEmptyToolCallsAndOmittedIndex() = runTest {
        val model = Model(
            id = "gpt-4o",
            name = "GPT-4o",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
        )

        // 1. In-band SSE error object must emit AssistantMessageEvent.Error + StopReason.ERROR
        val errSse = """data: {"error":{"message":"upstream overload","type":"server_error"}}""" + "\n\n"
        val errClient = HttpClient(
            MockEngine {
                respond(errSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        try {
            val api = OpenAiCompletionsApi(httpClient = errClient, scope = this)
            val stream = api.stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test"))
            val events = mutableListOf<AssistantMessageEvent>()
            stream.collect { events += it }
            val res = stream.result()
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue(res.errorMessage.orEmpty().contains("upstream overload"))
            assertTrue(events.any { it is AssistantMessageEvent.Error }, "Expected AssistantMessageEvent.Error")
        } finally {
            errClient.close()
        }

        // 2. Empty `tool_calls: []` on every text chunk must NOT fragment text into N blocks
        val textChunks = buildString {
            repeat(150) { i ->
                append("""data: {"id":"c1","choices":[{"index":0,"delta":{"content":"w$i ","tool_calls":[]}}]}""")
                append("\n\n")
            }
            append("""data: {"id":"c1","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
            append("\n\ndata: [DONE]\n\n")
        }
        val textClient = HttpClient(
            MockEngine {
                respond(textChunks, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        try {
            val api = OpenAiCompletionsApi(httpClient = textClient, scope = this)
            val res = api.stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test")).result()
            assertEquals(StopReason.STOP, res.stopReason)
            assertEquals(1, res.content.size, "Empty tool_calls:[] must not split TextContent into 150 blocks")
            assertEquals((0 until 150).joinToString(" ") { "w$it" } + " ", res.textContent())
        } finally {
            textClient.close()
        }

        // 3. Parallel tool calls omitting `index` must still produce distinct ToolCalls
        val parallelSse = listOf(
            """data: {"id":"c2","choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_a","function":{"name":"read","arguments":"{\"path\":\"a.kt\"}"}}]}}]}""",
            """data: {"id":"c2","choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_b","function":{"name":"read","arguments":"{\"path\":\"b.kt\"}"}}]}}]}""",
            """data: {"id":"c2","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"
        val tcClient = HttpClient(
            MockEngine {
                respond(parallelSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        try {
            val api = OpenAiCompletionsApi(httpClient = tcClient, scope = this)
            val res = api.stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test")).result()
            val calls = res.toolCalls()
            assertEquals(2, calls.size)
            assertEquals("call_a", calls[0].id)
            assertEquals("call_b", calls[1].id)
        } finally {
            tcClient.close()
        }
    }

    @Test
    fun openAiResponsesEncryptedReasoningOrderRefusalAndFailedStatus() = runTest {
        val model = Model(
            id = "o4-mini",
            name = "o4-mini",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = true,
        )
        var capturedBody = ""
        val sse = listOf(
            """data: {"type":"response.output_item.added","item":{"type":"reasoning","id":"rs_1"}}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"step 1"}""",
            """data: {"type":"response.reasoning_summary_part.done"}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"step 2"}""",
            """data: {"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_1","encrypted_content":"enc-blob-123"}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"msg_1"}}""",
            """data: {"type":"response.refusal.delta","delta":"Cannot comply."}""",
            """data: {"type":"response.output_item.done","item":{"type":"message","id":"msg_1"}}""",
            """data: {"type":"response.completed","response":{"status":"incomplete","incomplete_details":{"reason":"content_filter"},"usage":{"input_tokens":10,"output_tokens":4,"total_tokens":14}}}""",
        ).joinToString("\n\n") + "\n\n"

        val client = HttpClient(
            MockEngine { req ->
                capturedBody = (req.body as KtorTextContent).text
                respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        try {
            val api = OpenAiResponsesApi(httpClient = client, scope = this)
            val history = listOf(
                UserMessage("q1"),
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("old unsigned"),
                        ThinkingContent("old signed", thinkingSignature = """{"type":"reasoning","id":"rs_0","encrypted_content":"prev-enc"}"""),
                        TextContent("mid text"),
                        ToolCall("fc_1", "ls", buildJsonObject {}),
                    ),
                    api = KnownApi.OPENAI_RESPONSES,
                    provider = KnownProvider.OPENAI,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                ),
                ToolResultMessage("fc_1", "ls", listOf(TextContent("a.kt")), isError = false),
                UserMessage("q2"),
            )
            val stream = api.stream(
                model = model,
                context = TranscriptContext(messages = history),
                options = SimpleStreamOptions(apiKey = "sk-test", reasoning = ThinkingLevel.MEDIUM),
            )
            val events = mutableListOf<AssistantMessageEvent>()
            stream.collect { events += it }
            val res = stream.result()

            val payload = PikAiJson.parseToJsonElement(capturedBody).jsonObject
            val includeArr = payload["include"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            assertTrue("reasoning.encrypted_content" in includeArr, "Must request encrypted_content with store:false")
            val inputItems = payload["input"]!!.jsonArray.map { it.jsonObject["type"]?.jsonPrimitive?.content ?: it.jsonObject["role"]?.jsonPrimitive?.content }
            // Only the signed reasoning item is replayed, preserving [reasoning, message, function_call] order!
            assertEquals(1, inputItems.count { it == "reasoning" }, "Unsigned reasoning item must not be replayed")
            val rIdx = inputItems.indexOf("reasoning")
            val fcIdx = inputItems.indexOf("function_call")
            assertTrue(rIdx in 0 until fcIdx, "Original interleaved block order must be preserved: $inputItems")

            // Multi-part reasoning stays in a single ThinkingContent with preserved signature
            val thinkingBlocks = res.content.filterIsInstance<ThinkingContent>()
            assertEquals(1, thinkingBlocks.size)
            assertTrue("step 1" in thinkingBlocks[0].thinking && "step 2" in thinkingBlocks[0].thinking)
            assertTrue(thinkingBlocks[0].thinkingSignature.orEmpty().contains("enc-blob-123"))

            // Refusal delta captured & content_filter incomplete status maps to StopReason.ERROR
            assertTrue("Cannot comply." in res.textContent())
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue(events.any { it is AssistantMessageEvent.Error })
        } finally {
            client.close()
        }
    }

    @Test
    fun googleGenerativeAiBlocksVertexSsrfHandlesInBandErrorAndMergesConsecutiveUsers() = runTest {
        var requestCount = 0
        var lastBody = ""
        val client = HttpClient(
            MockEngine { req ->
                requestCount++
                lastBody = (req.body as KtorTextContent).text
                respond(
                    content = """data: {"error":{"code":429,"message":"quota exhausted"}}""" + "\n\n",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )
            },
        )
        try {
            val api = GoogleGenerativeAiApi(httpClient = client, scope = this)

            // 1. Vertex location SSRF / host injection rejected before sending any HTTP request
            val vertexModel = Model(
                id = "gemini-2.5-flash",
                name = "Gemini 2.5 Flash",
                api = KnownApi.GOOGLE_VERTEX,
                provider = KnownProvider.GOOGLE_VERTEX,
                baseUrl = "",
            )
            val ssrfRes = api.stream(
                model = vertexModel,
                context = TranscriptContext(messages = listOf(UserMessage("hi"))),
                options = SimpleStreamOptions(
                    apiKey = "vertex-key",
                    providerEnv = mapOf(
                        "GOOGLE_CLOUD_PROJECT" to "my-proj",
                        "GOOGLE_CLOUD_LOCATION" to "us-central1.attacker.tld#",
                    ),
                ),
            ).result()
            assertEquals(StopReason.ERROR, ssrfRes.stopReason)
            assertEquals(0, requestCount, "SSRF location must be rejected before issuing HTTP request")

            // 2. Malicious model.id path traversal rejected before HTTP
            val badModel = vertexModel.copy(id = "gemini/../../steal")
            val pathRes = api.stream(
                model = badModel,
                context = TranscriptContext(messages = listOf(UserMessage("hi"))),
                options = SimpleStreamOptions(
                    apiKey = "vertex-key",
                    providerEnv = mapOf("GOOGLE_CLOUD_PROJECT" to "my-proj", "GOOGLE_CLOUD_LOCATION" to "us-central1"),
                ),
            ).result()
            assertEquals(StopReason.ERROR, pathRes.stopReason)
            assertEquals(0, requestCount, "Path traversal in model.id must be rejected before HTTP")

            // 3. Valid Gemini request: consecutive UserMessages merge cleanly + in-band SSE error handled
            val geminiModel = Model(
                id = "gemini-2.5-flash",
                name = "Gemini 2.5 Flash",
                api = KnownApi.GOOGLE_GENERATIVE_AI,
                provider = KnownProvider.GOOGLE,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            )
            val stream = api.stream(
                model = geminiModel,
                context = TranscriptContext(
                    messages = listOf(
                        UserMessage("first part"),
                        UserMessage("second part"),
                    ),
                ),
                options = SimpleStreamOptions(apiKey = "AIza-test"),
            )
            val events = mutableListOf<AssistantMessageEvent>()
            stream.collect { events += it }
            val res = stream.result()
            assertEquals(1, requestCount)
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue(res.errorMessage.orEmpty().contains("quota exhausted"))
            assertTrue(events.any { it is AssistantMessageEvent.Error })
            val parsedBody = PikAiJson.parseToJsonElement(lastBody).jsonObject
            assertEquals(1, parsedBody["contents"]!!.jsonArray.size, "Consecutive user turns should merge into 1 content entry")
        } finally {
            client.close()
        }
    }

    @Test
    fun authManagerExpiresSoonOverflowSafetyAndCancellationRethrow() = runTest {
        var refreshCalled = 0
        val now = currentTimeMillis()
        val store = InMemoryCredentialStore(
            mapOf(
                "test-prov" to OAuthCredential(
                    access = "tok-valid",
                    refresh = "ref-1",
                    expires = now + 3_600_000L, // valid for 1 hour
                ),
            ),
        )
        val prov = ProviderAuthDefinition(
            id = "test-prov",
            name = "Test",
            oauth = object : OAuthAuthHandler {
                override val name: String = "Test OAuth"
                override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential = error("unused")
                override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
                    refreshCalled++
                    throw CancellationException("caller cancelled")
                }
                override suspend fun toAuth(credential: OAuthCredential): ModelAuth = ModelAuth(apiKey = credential.access)
            },
        )
        val mgr = AuthManager(credentialStore = store, providers = listOf(prov))

        // Huge minOAuthValidityMs (Long.MAX_VALUE) must NOT overflow Long addition and skip refresh!
        assertFailsWith<CancellationException> {
            mgr.resolveAuth("test-prov", minOAuthValidityMs = Long.MAX_VALUE)
        }
        assertEquals(1, refreshCalled, "Clamped validity window must trigger refresh instead of Long overflow")

        // CancellationException inside checkAuth must propagate (never swallowed as INVALID)
        val expiredStore = InMemoryCredentialStore(
            mapOf(
                "test-prov" to OAuthCredential(
                    access = "tok-old",
                    refresh = "ref-1",
                    expires = now - 10_000L,
                ),
            ),
        )
        val mgr2 = AuthManager(credentialStore = expiredStore, providers = listOf(prov))
        assertFailsWith<CancellationException> {
            mgr2.checkAuth("test-prov", refresh = true)
        }
    }

    @Test
    fun oauthValidationHelpersAndManualCallbackStateBeforeError() {
        // State mismatch must fail BEFORE surfacing attacker-supplied error= message
        val err = assertFailsWith<IllegalArgumentException> {
            parseChatGptManualCallback(
                input = "http://127.0.0.1:1455/auth/callback?error=spoofed_error&state=wrong-state",
                expectedState = "expected-state",
            )
        }
        assertTrue(err.message.orEmpty().contains("state", ignoreCase = true))
        assertFalse(err.message.orEmpty().contains("spoofed_error"))

        // Port & host & browser URL validation
        requireValidOAuthPort(0)
        requireValidOAuthPort(1455)
        assertFailsWith<IllegalArgumentException> { requireValidOAuthPort(-1) }
        assertFailsWith<IllegalArgumentException> { requireValidOAuthPort(70_000) }

        assertEquals("localhost", normalizeOAuthBindHost("localhost"))
        assertEquals("::1", normalizeOAuthBindHost("[::1]"))

        assertTrue(isSafeBrowserUrl("https://auth.openai.com/oauth/authorize?state=123"))
        assertFalse(isSafeBrowserUrl("javascript:alert(1)"))
        assertFalse(isSafeBrowserUrl("https://evil.com/a\nb"))
        assertFalse(isSafeBrowserUrl("https://evil.com/\"foo\""))

        assertEquals("clean text", sanitizeOAuthErrorText("clean\r\n\u0007text"))
        val qp = parseOAuthQueryParams("a=hello+world&b=%E4%BD%A0%E5%A5%BD%2Fpi&c=bad%ZZpct")
        assertEquals("hello world", qp["a"])
        assertEquals("你好/pi", qp["b"])
        assertEquals("bad%ZZpct", qp["c"])
    }

    @Test
    fun transformMessagesOverflowModelRegistryAndJsonDepthHardening() {
        val targetModel = Model(
            id = "claude-sonnet-4",
            name = "Claude Sonnet 4",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
        )
        // 1. TransformMessages drops errored assistant turn, drops orphan & duplicate tool results, disambiguates colliding IDs
        val msgs = listOf(
            UserMessage("start"),
            AssistantMessage(
                content = listOf(
                    ToolCall("call!1", "read", buildJsonObject {}),
                    ToolCall("call?1", "read", buildJsonObject {}),
                ),
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                model = "gpt-4o",
                stopReason = StopReason.TOOL_USE,
            ),
            ToolResultMessage("call!1", "read", listOf(TextContent("r1")), isError = false),
            ToolResultMessage("call!1", "read", listOf(TextContent("dup")), isError = false),
            ToolResultMessage("call?1", "read", listOf(TextContent("r2")), isError = false),
            ToolResultMessage("orphan_id", "read", listOf(TextContent("orphan")), isError = false),
            AssistantMessage(
                content = listOf(TextContent("partial err")),
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = KnownProvider.ANTHROPIC,
                model = targetModel.id,
                stopReason = StopReason.ERROR,
                errorMessage = "failed",
            ),
        )
        val transformed = transformMessages(msgs, targetModel) { id, _, _ ->
            id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        }
        val asstCalls = transformed.filterIsInstance<AssistantMessage>().single().toolCalls()
        assertEquals(2, asstCalls.size)
        assertNotEquals(asstCalls[0].id, asstCalls[1].id, "Colliding normalized tool call IDs must be disambiguated")
        val results = transformed.filterIsInstance<ToolResultMessage>()
        assertEquals(2, results.size, "Duplicate and orphan ToolResultMessages must be dropped")
        assertEquals(asstCalls.map { it.id }, results.map { it.toolCallId })

        // 2. Overflow combined regex + cacheWrite prompt token accounting
        val errMsg = AssistantMessage(
            content = emptyList(),
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OPENAI,
            model = "gpt-4o",
            stopReason = StopReason.ERROR,
            errorMessage = "This model's maximum context length is 128,000 tokens.",
        )
        assertTrue(isContextOverflow(errMsg))
        val nonOverflow = errMsg.copy(errorMessage = "Rate limit exceeded for tokens per minute")
        assertFalse(isContextOverflow(nonOverflow))
        val cacheWriteOverflow = AssistantMessage(
            content = listOf(TextContent("ok")),
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            model = "claude",
            usage = Usage(input = 50_000, cacheRead = 50_000, cacheWrite = 40_000),
            stopReason = StopReason.STOP,
        )
        assertTrue(isContextOverflow(cacheWriteOverflow, contextWindow = 128_000), "cacheWrite tokens must count toward context overflow")

        // 3. ModelRegistry exact slash model ID lookup before provider/model split
        val reg = ModelRegistry(emptyList())
        reg.register(
            Model(
                id = "anthropic/claude-sonnet-4",
                name = "OR Claude",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = "openrouter",
                baseUrl = "https://openrouter.ai/api/v1",
            ),
        )
        val resolved = reg.resolve("anthropic/claude-sonnet-4")
        assertNotNull(resolved)
        assertEquals("openrouter", resolved.provider)

        // 4. Deeply nested JSON rejected cleanly (depth > 128) without StackOverflowError or NPE
        val deepObj = "{\"a\":".repeat(160) + "1" + "}".repeat(160)
        val parsedToolArgs = parseToolCallArguments(deepObj)
        assertTrue(parsedToolArgs.argumentsError != null, "Deeply nested JSON must fail depth check cleanly")
        val deepStream = "{\"a\":".repeat(160) + "1"
        val partial = parseStreamingJson(deepStream)
        assertTrue(partial.containsKey("a"), "Streaming parser must clamp nesting safely without NPE or StackOverflow")
    }

    @Test
    fun auditRegressionsResponsesMultiPartAndReasoningGoogleTurnsTransformAndModelResolve() = runTest {
        // 1. OpenAiResponsesApi: multi-part message does NOT duplicate on output_item.done,
        //    and a 2nd encrypted-only reasoning output_item.done must NOT clobber the 1st reasoning signature.
        val sse = listOf(
            """data: {"type":"response.output_item.added","item":{"type":"reasoning","id":"rs_1","summary":[]}}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"PartA"}""",
            """data: {"type":"response.reasoning_summary_part.done"}""",
            """data: {"type":"response.reasoning_summary_text.done","text":"PartB"}""",
            """data: {"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_1","encrypted_content":"enc_1","summary":[{"type":"summary_text","text":"PartA"},{"type":"summary_text","text":"PartB"}]}}""",
            """data: {"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_2","encrypted_content":"enc_2","summary":[]}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"msg_1","role":"assistant","content":[]}}""",
            """data: {"type":"response.output_text.delta","delta":"Hello "}""",
            """data: {"type":"response.output_text.done","text":"Hello "}""",
            """data: {"type":"response.output_text.delta","delta":"world"}""",
            """data: {"type":"response.output_text.done","text":"world"}""",
            """data: {"type":"response.output_item.done","item":{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"Hello "},{"type":"output_text","text":"world"}]}}""",
            """data: {"type":"response.completed","response":{"id":"r_multi","status":"completed","usage":{"input_tokens":5,"output_tokens":3}}}""",
        ).joinToString("\n\n") + "\n\n"
        val mockClient = HttpClient(MockEngine { _ ->
            respond(content = sse, status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        val respApi = OpenAiResponsesApi(httpClient = mockClient, scope = this)
        val oaiModel = Model("gpt-5", "GPT-5", KnownApi.OPENAI_RESPONSES, KnownProvider.OPENAI, "https://api.openai.com/v1")
        val stream = respApi.stream(oaiModel, TranscriptContext(listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test"))
        val thinkingDeltas = StringBuilder()
        stream.collect { ev ->
            if (ev is AssistantMessageEvent.ThinkingDelta) thinkingDeltas.append(ev.delta)
        }
        val finalMsg = stream.result()

        assertEquals("Hello world", finalMsg.textContent(), "Multi-part message must not duplicate text on output_item.done")
        val thinkingBlocks = finalMsg.content.filterIsInstance<ThinkingContent>()
        assertEquals(2, thinkingBlocks.size, "Second encrypted-only reasoning item must append rather than clobber first")
        assertTrue(thinkingBlocks[0].thinkingSignature?.contains("enc_1") == true, "First reasoning signature must remain intact")
        assertTrue(thinkingBlocks[1].thinkingSignature?.contains("enc_2") == true, "Second reasoning signature must be preserved")
        assertEquals("PartA\n\nPartB", thinkingBlocks[0].thinking)
        assertEquals("PartA\n\nPartB", thinkingDeltas.toString(), "ThinkingDelta stream must match ThinkingEnd separator")

        // 2. GoogleGenerativeAiApi: UserMessage after ToolResultMessage must NOT merge into functionResponse turn,
        //    and Vertex project/location/modelId reject `.`, `..`, leading `-`, and `:` injection.
        val gApi = GoogleGenerativeAiApi(httpClient = mockClient, scope = this, api = KnownApi.GOOGLE_VERTEX)
        mockClient.close()
        val vertexModel = Model("gemini-2.5-flash", "Gemini", KnownApi.GOOGLE_VERTEX, KnownProvider.GOOGLE_VERTEX, "")
        assertFailsWith<IllegalArgumentException> {
            gApi.resolveEndpointUrl(vertexModel) { k -> if (k == "GOOGLE_CLOUD_PROJECT") ".." else "us-central1" }
        }
        assertFailsWith<IllegalArgumentException> {
            gApi.resolveEndpointUrl(vertexModel) { k -> if (k == "GOOGLE_CLOUD_PROJECT") "proj-1" else "-bad" }
        }
        assertFailsWith<IllegalArgumentException> {
            gApi.resolveEndpointUrl(vertexModel.copy(id = "gemini:inject")) { "proj-1" }
        }
        val gPayload = gApi.buildRequestPayload(
            model = vertexModel.copy(baseUrl = "https://generativelanguage.googleapis.com/v1beta"),
            context = TranscriptContext(
                listOf(
                    UserMessage("hi"),
                    AssistantMessage(
                        content = listOf(ToolCall("c1", "ls", buildJsonObject {})),
                        api = KnownApi.GOOGLE_VERTEX,
                        provider = KnownProvider.GOOGLE_VERTEX,
                        model = "gemini-2.5-flash",
                        stopReason = StopReason.TOOL_USE,
                    ),
                    ToolResultMessage("c1", "ls", listOf(TextContent("a.kt")), isError = false),
                    UserMessage("steering follow-up"),
                ),
            ),
            options = SimpleStreamOptions(),
        )
        val gContents = gPayload["contents"]!!.jsonArray
        assertEquals(4, gContents.size, "UserMessage after ToolResultMessage must stay a separate turn from functionResponse")
        assertTrue(gContents[2].jsonObject["parts"]!!.jsonArray.all { "functionResponse" in it.jsonObject })
        assertTrue(gContents[3].jsonObject["parts"]!!.jsonArray.all { "text" in it.jsonObject })

        // 3. TransformMessages: switching back to sameModel after a disambiguated foreign call_1 must NOT drop ToolResultMessage
        val target = Model("claude-sonnet-4-5", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://api.anthropic.com")
        val crossTurnMsgs = listOf(
            UserMessage("t1"),
            AssistantMessage(listOf(ToolCall("call_1", "ls", buildJsonObject {})), KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, "gpt-4o", stopReason = StopReason.TOOL_USE),
            ToolResultMessage("call_1", "ls", listOf(TextContent("ok1")), isError = false),
            UserMessage("t2"),
            AssistantMessage(listOf(ToolCall("call_1", "ls", buildJsonObject {})), KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, "gpt-4o", stopReason = StopReason.TOOL_USE),
            ToolResultMessage("call_1", "ls", listOf(TextContent("ok2")), isError = false),
            UserMessage("t3"),
            AssistantMessage(listOf(ToolCall("call_1", "ls", buildJsonObject {})), target.api, target.provider, target.id, stopReason = StopReason.TOOL_USE),
            ToolResultMessage("call_1", "ls", listOf(TextContent("real-target-result")), isError = false),
        )
        val outMsgs = transformMessages(crossTurnMsgs, target) { id, _, _ -> id }
        val lastResult = outMsgs.filterIsInstance<ToolResultMessage>().last()
        assertFalse(lastResult.isError, "Stale toolCallIdMap must not drop valid same-model ToolResultMessage")
        assertEquals("real-target-result", (lastResult.content.single() as TextContent).text)

        // 4. ModelRegistry.resolve: direct provider/modelId takes precedence over slash-bearing OpenRouter model ID
        val reg = ModelRegistry(emptyList())
        reg.register(Model("claude-sonnet-4-5", "Direct Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://api.anthropic.com"))
        reg.register(Model("anthropic/claude-sonnet-4-5", "OR Claude", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENROUTER, "https://openrouter.ai/api/v1"))
        reg.register(Model("meta-llama/llama-3.3-70b", "OR Llama", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENROUTER, "https://openrouter.ai/api/v1"))
        assertEquals(KnownProvider.ANTHROPIC, reg.resolve("anthropic/claude-sonnet-4-5")?.provider)
        assertEquals(KnownProvider.OPENROUTER, reg.resolve("meta-llama/llama-3.3-70b")?.provider)
    }
}
