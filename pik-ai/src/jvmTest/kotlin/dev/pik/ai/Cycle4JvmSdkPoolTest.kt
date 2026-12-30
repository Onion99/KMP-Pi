package dev.pik.ai

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.OpenAiSdkCompletionsApi
import dev.pik.ai.api.OpenAiSdkResponsesApi
import dev.pik.ai.auth.startOAuthCallbackServer
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.UserMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle4JvmSdkPoolTest {

    @Test
    fun openAiSdkCompletionsAndResponsesReuseSingleClientAcrossAuthTimeoutAndRetryChanges() = runBlocking {
        val observedAuths = ConcurrentHashMap.newKeySet<String>()
        val duplicateAuthHeaders = ConcurrentHashMap.newKeySet<String>()
        val completionsSockets = ConcurrentHashMap.newKeySet<String>()
        val responsesSockets = ConcurrentHashMap.newKeySet<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/v1/chat/completions") { ex ->
            completionsSockets.add("${ex.remoteAddress.address.hostAddress}:${ex.remoteAddress.port}")
            val authList = ex.requestHeaders["Authorization"].orEmpty()
            if (authList.size != 1) duplicateAuthHeaders.add("completions:${authList.size}")
            authList.firstOrNull()?.let { observedAuths.add("comp:$it") }
            ex.requestBody.readAllBytes()
            val sse = listOf(
                """data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"role":"assistant","content":"hi"},"finish_reason":null}]}""",
                """data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                "data: [DONE]",
            ).joinToString("\n\n") + "\n\n"
            val bytes = sse.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/responses") { ex ->
            responsesSockets.add("${ex.remoteAddress.address.hostAddress}:${ex.remoteAddress.port}")
            val authList = ex.requestHeaders["Authorization"].orEmpty()
            if (authList.size != 1) duplicateAuthHeaders.add("responses:${authList.size}")
            authList.firstOrNull()?.let { observedAuths.add("resp:$it") }
            ex.requestBody.readAllBytes()
            val sse = listOf(
                """data: {"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"msg_1","status":"in_progress","role":"assistant","content":[]}}""",
                """data: {"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"ok"}""",
                """data: {"type":"response.completed","response":{"id":"resp_1","object":"response","created_at":1,"status":"completed","model":"gpt-4o","output":[],"usage":{"input_tokens":4,"input_tokens_details":{"cached_tokens":0},"output_tokens":1,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":5}}}""",
            ).joinToString("\n\n") + "\n\n"
            val bytes = sse.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val registry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            val compModel = Model(
                id = "gpt-4o",
                name = "GPT-4o",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                baseUrl = baseUrl,
            )
            val respModel = compModel.copy(api = KnownApi.OPENAI_RESPONSES)
            val ctx = Context(messages = listOf(UserMessage("ping")))

            for (i in 1..12) {
                val cRes = registry.complete(
                    model = compModel,
                    context = ctx,
                    options = SimpleStreamOptions(
                        apiKey = "sk-comp-$i",
                        timeoutMs = 3_000L + i * 500L,
                        maxRetries = i % 3,
                    ),
                )
                assertEquals(StopReason.STOP, cRes.stopReason)
                assertEquals("hi", cRes.textContent())

                val rRes = registry.complete(
                    model = respModel,
                    context = ctx,
                    options = SimpleStreamOptions(
                        apiKey = "sk-resp-$i",
                        timeoutMs = 3_000L + i * 500L,
                        maxRetries = i % 3,
                    ),
                )
                assertEquals(StopReason.STOP, rRes.stopReason)
                assertEquals("ok", rRes.textContent())
            }

            // Verify non-Bearer Authorization (e.g. Basic) succeeds without crashing SDK credential validation,
            // emits ONLY the single custom header, and shares the same pooled client & TCP connection.
            val basicComp = registry.complete(
                model = compModel,
                context = ctx,
                options = SimpleStreamOptions(headers = mapOf("Authorization" to "Basic dXNlcjpwYXNz")),
            )
            assertEquals(StopReason.STOP, basicComp.stopReason)
            assertEquals("hi", basicComp.textContent())

            val basicResp = registry.complete(
                model = respModel,
                context = ctx,
                options = SimpleStreamOptions(headers = mapOf("Authorization" to "Basic dXNlcjpwYXNz")),
            )
            assertEquals(StopReason.STOP, basicResp.stopReason)
            assertEquals("ok", basicResp.textContent())

            assertTrue(duplicateAuthHeaders.isEmpty(), "Duplicate Authorization headers observed: $duplicateAuthHeaders")
            assertEquals(26, observedAuths.size, "Every distinct per-request apiKey/custom auth must reach server cleanly")
            assertTrue("comp:Basic dXNlcjpwYXNz" in observedAuths)
            assertTrue("resp:Basic dXNlcjpwYXNz" in observedAuths)
            assertEquals(1, completionsSockets.size, "Completions SDK pool must reuse 1 TCP connection across varying keys/auth/timeouts")
            assertEquals(1, responsesSockets.size, "Responses SDK pool must reuse 1 TCP connection across varying keys/auth/timeouts")

            val compApi = registry.get(KnownApi.OPENAI_COMPLETIONS) as OpenAiSdkCompletionsApi
            val respApi = registry.get(KnownApi.OPENAI_RESPONSES) as OpenAiSdkResponsesApi
            assertEquals(1, inspectPoolSize(compApi), "Completions clientPool must hold exactly 1 shared client")
            assertEquals(1, inspectPoolSize(respApi), "Responses clientPool must hold exactly 1 shared client")
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun oauthCallbackServerVerifiesStateBeforeErrorAndRejectsBadHostOrPort() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            startOAuthCallbackServer(providerName = "Test", host = "0.0.0.0", port = 0, path = "/cb", expectedState = "st-1")
        }
        assertFailsWith<IllegalArgumentException> {
            startOAuthCallbackServer(providerName = "Test", host = "127.0.0.1", port = 70_000, path = "/cb", expectedState = "st-1")
        }

        val server = startOAuthCallbackServer(providerName = "Test", host = "127.0.0.1", port = 0, path = "/cb", expectedState = "secret-state")
        try {
            val callbackWaiter = async { server.awaitCallback() }
            val baseUri = server.redirectUri

            // 1. Forged error without matching state must return 400 and NOT poison/complete callback
            val badConn = URI.create("$baseUri?error=forged_attack").toURL().openConnection() as HttpURLConnection
            assertEquals(400, badConn.responseCode)
            badConn.disconnect()
            assertFalse(callbackWaiter.isCompleted, "Unauthenticated error query without matching state must not resolve callback")

            // 2. Wrong path must return 404
            val wrongPath = URI.create("$baseUri/extra?code=abc&state=secret-state").toURL().openConnection() as HttpURLConnection
            assertEquals(404, wrongPath.responseCode)
            wrongPath.disconnect()
            assertFalse(callbackWaiter.isCompleted)

            // 3. Valid state + code completes cleanly
            val okConn = URI.create("$baseUri?code=auth-code-99&state=secret-state").toURL().openConnection() as HttpURLConnection
            assertEquals(200, okConn.responseCode)
            okConn.disconnect()

            val result = callbackWaiter.await()
            assertEquals("auth-code-99", result["code"])
            assertEquals("secret-state", result["state"])
        } finally {
            server.close()
        }
    }

    private fun inspectPoolSize(api: Any): Int {
        val poolField = api.javaClass.getDeclaredField("clientPool").apply { isAccessible = true }
        val poolObj = poolField.get(api)
        val sizeMethod = poolObj.javaClass.declaredMethods.first { it.name == "size" || it.name.startsWith("size$") }
            .apply { isAccessible = true }
        return sizeMethod.invoke(poolObj) as Int
    }
}
