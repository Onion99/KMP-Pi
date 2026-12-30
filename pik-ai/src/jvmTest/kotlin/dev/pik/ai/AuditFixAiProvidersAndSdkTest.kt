package dev.pik.ai

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.OpenAiCompletionsApi
import dev.pik.ai.api.expandGoogleCredsHomePath
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuditFixAiProvidersAndSdkTest {

    @Test
    fun allFourProviderAdaptersTreatPrematureEofAsError() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/v1/chat/completions") { ex ->
            ex.requestBody.readAllBytes()
            val body = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"truncated\"},\"finish_reason\":null}]}\n\n"
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val body = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"truncated\"}]}}]}\n\n"
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val port = server.address.port

        val sdkRegistry = ApiRegistry(scope = this, useOfficialSdks = true)
        val ktorRegistry = ApiRegistry(scope = this, useOfficialSdks = false)
        try {
            val openAiModel = Model("gpt-4o", "GPT-4o", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, "http://127.0.0.1:$port/v1")
            val googleModel = Model("gemini-2.5-flash", "Gemini", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "http://127.0.0.1:$port")
            val ctx = Context(messages = listOf(UserMessage("hi")))
            val opts = SimpleStreamOptions(apiKey = "sk-test", maxRetries = 0)

            for ((name, reg, model) in listOf(
                Triple("OpenAiCompletionsApi (Ktor)", ktorRegistry, openAiModel),
                Triple("OpenAiSdkCompletionsApi (JVM SDK)", sdkRegistry, openAiModel),
                Triple("GoogleGenerativeAiApi (Ktor)", ktorRegistry, googleModel),
                Triple("GoogleGenAiSdkApi (JVM SDK)", sdkRegistry, googleModel),
            )) {
                val events = mutableListOf<AssistantMessageEvent>()
                reg.stream(model, ctx, opts).collect { events += it }
                val terminal = assertIs<AssistantMessageEvent.Error>(
                    events.last(),
                    "$name must emit Error on premature EOF without finish_reason (got ${events.last()})",
                )
                assertEquals(StopReason.ERROR, terminal.reason, "$name stopReason must be ERROR")
                assertTrue(
                    terminal.error.errorMessage?.contains("prematurely", ignoreCase = true) == true,
                    "$name error message should mention premature termination: ${terminal.error.errorMessage}",
                )
            }
        } finally {
            sdkRegistry.close()
            ktorRegistry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun officialSdksEnforceHeaderOnlyTimeoutNotTotalStreamCallTimeout() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/v1/chat/completions") { ex ->
            val req = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            if ("stall-headers" in req) {
                runCatching { Thread.sleep(1_200L) }
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0L)
            ex.responseBody.use { out ->
                out.write("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello-\"},\"finish_reason\":null}]}\n\n".toByteArray())
                out.flush()
                Thread.sleep(350L) // exceeds timeoutMs=150ms during healthy streaming
                out.write("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray())
                out.flush()
            }
        }
        server.createContext("/") { ex ->
            val req = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            if ("stall-headers" in req) {
                runCatching { Thread.sleep(1_200L) }
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0L)
            ex.responseBody.use { out ->
                out.write("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"g1-\"}]}}]}\n\n".toByteArray())
                out.flush()
                Thread.sleep(350L) // exceeds timeoutMs=150ms during healthy streaming
                out.write("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"g2\"}]},\"finishReason\":\"STOP\"}]}\n\n".toByteArray())
                out.flush()
            }
        }
        server.start()
        val port = server.address.port
        val registry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val openAiModel = Model("gpt-4o", "GPT-4o", KnownApi.OPENAI_COMPLETIONS, KnownProvider.OPENAI, "http://127.0.0.1:$port/v1")
            val googleModel = Model("gemini-2.5-flash", "Gemini", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "http://127.0.0.1:$port")

            // OpenAI SDK healthy long stream succeeds, stalled headers time out
            val oaiOk = registry.complete(openAiModel, Context(messages = listOf(UserMessage("ok"))), SimpleStreamOptions(apiKey = "sk-test", timeoutMs = 150L, maxRetries = 0))
            assertEquals(StopReason.STOP, oaiOk.stopReason, "OpenAI SDK killed healthy stream: ${oaiOk.errorMessage}")
            assertEquals("hello-world", oaiOk.textContent())

            val oaiTimeout = registry.complete(openAiModel, Context(messages = listOf(UserMessage("stall-headers"))), SimpleStreamOptions(apiKey = "sk-test", timeoutMs = 150L, maxRetries = 0))
            assertEquals(StopReason.ERROR, oaiTimeout.stopReason)
            assertTrue(oaiTimeout.errorMessage?.contains("timed out", ignoreCase = true) == true)

            // Google GenAI SDK healthy long stream succeeds, stalled headers time out
            val gOk = registry.complete(googleModel, Context(messages = listOf(UserMessage("ok"))), SimpleStreamOptions(apiKey = "g-test", timeoutMs = 150L, maxRetries = 0))
            assertEquals(StopReason.STOP, gOk.stopReason, "Google SDK killed healthy stream: ${gOk.errorMessage}")
            assertEquals("g1-g2", gOk.textContent())

            val gTimeout = registry.complete(googleModel, Context(messages = listOf(UserMessage("stall-headers"))), SimpleStreamOptions(apiKey = "g-test", timeoutMs = 150L, maxRetries = 0))
            assertEquals(StopReason.ERROR, gTimeout.stopReason)
            assertTrue(gTimeout.errorMessage?.contains("timed out", ignoreCase = true) == true)
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun googleSdkHonorsMaxRetriesAndExpandsTildeCredsPath() = runBlocking {
        // 1. Tilde expansion
        val home = System.getProperty("user.home")
        assertEquals(home.trimEnd('/', '\\') + File.separator + "sa.json", expandGoogleCredsHomePath("~/sa.json"))
        assertEquals(home.trimEnd('/', '\\') + File.separator + "sa.json", expandGoogleCredsHomePath("~\\sa.json"))

        // 2. Retry policy respects options.maxRetries (SDK internal 5x retry disabled)
        val attempts = AtomicInteger(0)
        val failUntil = AtomicInteger(10)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val n = attempts.incrementAndGet()
            if (n <= failUntil.get()) {
                val err = """{"error":{"code":429,"message":"rate limited","status":"RESOURCE_EXHAUSTED"}}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(429, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val sse = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"recovered\"}]},\"finishReason\":\"STOP\"}]}\n\n".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                ex.sendResponseHeaders(200, sse.size.toLong())
                ex.responseBody.use { it.write(sse) }
            }
        }
        server.start()
        val registry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val model = Model("gemini-2.5-flash", "Gemini", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "http://127.0.0.1:${server.address.port}")

            // maxRetries = 0 -> strictly 1 attempt (not 5!)
            attempts.set(0)
            failUntil.set(10)
            val failed = registry.complete(model, Context(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "g-test", maxRetries = 0))
            assertEquals(StopReason.ERROR, failed.stopReason)
            assertEquals(1, attempts.get(), "maxRetries=0 must issue strictly 1 HTTP attempt")

            // maxRetries = 2 with 2 failures -> succeeds on 3rd attempt
            attempts.set(0)
            failUntil.set(2)
            val ok = registry.complete(model, Context(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "g-test", maxRetries = 2, maxRetryDelayMs = 50L))
            assertEquals(StopReason.STOP, ok.stopReason, "Expected retry recovery: ${ok.errorMessage}")
            assertEquals("recovered", ok.textContent())
            assertEquals(3, attempts.get())
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun openAiSdkHandlesMissingToolCallIndexAndReplaysRequiredReasoningContent() = runBlocking {
        val capturedRequestBody = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/v1/chat/completions") { ex ->
            capturedRequestBody.set(ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8))
            // Two parallel tool calls with omitted `index` field (common on compatible gateways)
            val sse = listOf(
                """data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"call_a","type":"function","function":{"name":"read","arguments":"{\"path\":\"a.kt\"}"}}]},"finish_reason":null}]}""",
                """data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_b","type":"function","function":{"name":"read","arguments":"{\"path\":\"b.kt\"}"}}]},"finish_reason":null}]}""",
                """data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
                """data: [DONE]""",
            ).joinToString("\n\n") + "\n\n"
            val bytes = sse.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val dsV4Template = BuiltInModels.all.first { it.id == "deepseek-v4-pro" }
        assertTrue(dsV4Template.compat?.requiresReasoningContentOnAssistantMessages == true)
        val dsModel = dsV4Template.copy(baseUrl = "http://127.0.0.1:${server.address.port}/v1")

        // Cross-model history: assistant message from another model with no ThinkingContent
        val crossModelAssistant = AssistantMessage(
            content = listOf(TextContent("previous answer from claude")),
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            model = "claude-sonnet-4-6",
            stopReason = StopReason.STOP,
        )
        val ctx = Context(
            messages = listOf(
                UserMessage("turn 1"),
                crossModelAssistant,
                UserMessage("turn 2"),
            ),
        )

        val sdkRegistry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val res = sdkRegistry.complete(dsModel, ctx, SimpleStreamOptions(apiKey = "ds-test", maxRetries = 0))
            assertEquals(StopReason.TOOL_USE, res.stopReason, "Expected TOOL_USE: ${res.errorMessage}")
            val toolCalls = res.content.filterIsInstance<ToolCall>()
            assertEquals(2, toolCalls.size, "Missing tool_calls[].index must not merge parallel calls into slot 0: $toolCalls")
            assertEquals("call_a", toolCalls[0].id)
            assertEquals("a.kt", toolCalls[0].arguments["path"]?.jsonPrimitive?.contentOrNull)
            assertEquals("call_b", toolCalls[1].id)
            assertEquals("b.kt", toolCalls[1].arguments["path"]?.jsonPrimitive?.contentOrNull)

            // Verify JVM SDK sent reasoning_content: "" on cross-model assistant message
            val sdkBody = assertNotNull(capturedRequestBody.get())
            val sdkJson = PikAiJson.parseToJsonElement(sdkBody).jsonObject
            val sdkAsst = sdkJson["messages"]!!.jsonArray.first { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "assistant" }.jsonObject
            assertEquals("", sdkAsst["reasoning_content"]?.jsonPrimitive?.contentOrNull, "JVM SDK must emit empty reasoning_content when requiresReasoningContentOnAssistantMessages=true")

            // Verify Ktor OpenAiCompletionsApi also sends reasoning_content: ""
            val ktorClient = HttpClient(MockEngine { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
            try {
                val ktorPayload = OpenAiCompletionsApi(ktorClient, this).buildRequestPayload(
                    dsModel,
                    dev.pik.ai.util.resolveTranscript(dev.pik.ai.util.normalizeContext(ctx), dsModel.compat?.supportsMidConvoSystemMessages),
                    SimpleStreamOptions(apiKey = "ds-test"),
                )
                val ktorAsst = ktorPayload["messages"]!!.jsonArray.first { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "assistant" }.jsonObject
                assertEquals("", ktorAsst["reasoning_content"]?.jsonPrimitive?.contentOrNull, "Ktor OpenAiCompletionsApi must emit empty reasoning_content when requiresReasoningContentOnAssistantMessages=true")
            } finally {
                ktorClient.close()
            }
        } finally {
            sdkRegistry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }
}
