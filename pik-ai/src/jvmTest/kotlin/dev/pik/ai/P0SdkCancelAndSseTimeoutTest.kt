package dev.pik.ai

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.UserMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class P0SdkCancelAndSseTimeoutTest {

    @Test
    fun openAiSdkCompletionsCancelsPromptlyBeforeResponseHeadersArrive() = runBlocking {
        verifyPreHeaderCancel(
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OPENAI,
            modelId = "gpt-4o",
            pathPrefix = "/v1",
            useOfficialSdks = true,
        )
    }

    @Test
    fun openAiSdkResponsesCancelsPromptlyBeforeResponseHeadersArrive() = runBlocking {
        verifyPreHeaderCancel(
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            modelId = "gpt-4o",
            pathPrefix = "/v1",
            useOfficialSdks = true,
        )
    }

    @Test
    fun googleGenAiSdkCancelsPromptlyBeforeResponseHeadersArrive() = runBlocking {
        verifyPreHeaderCancel(
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            modelId = "gemini-2.5-flash",
            pathPrefix = "",
            useOfficialSdks = true,
        )
    }

    @Test
    fun openAiSdkCancelsPromptlyDuringRetryBackoff() = runBlocking(Dispatchers.Default) {
        val hitDeferred = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            attempts.incrementAndGet()
            hitDeferred.complete(Unit)
            val body = """{"error":{"message":"rate limited"}}""".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Retry-After", "60")
            ex.sendResponseHeaders(429, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val registry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val model = Model(
                id = "gpt-4o",
                name = "GPT-4o",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            )
            val stream = registry.stream(
                model = model,
                context = Context(messages = listOf(UserMessage("hi"))),
                options = SimpleStreamOptions(apiKey = "sk-test", maxRetries = 3),
            )
            withTimeout(5_000L) { hitDeferred.await() }
            delay(150L) // allow client to enter 60s retry sleep

            val startNs = System.nanoTime()
            stream.cancel()
            val res = withTimeout(2_000L) { stream.result() }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertEquals(StopReason.ABORTED, res.stopReason)
            assertTrue(elapsedMs < 1_500L, "Cancel during 60s retry backoff took ${elapsedMs}ms")
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun ktorSsePostTimeoutAppliesOnlyToHeadersNotLongRunningHealthyStream() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/v1/chat/completions") { ex ->
            val reqBody = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            if ("stall-headers" in reqBody) {
                try {
                    Thread.sleep(1_500L)
                } catch (_: InterruptedException) {
                }
                val err = "{}".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(200, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0L) // chunked streaming
            ex.responseBody.use { out ->
                val chunk1 = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"part1-\"},\"finish_reason\":null}]}\n\n"
                out.write(chunk1.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                // Deliberately exceed timeoutMs (150ms) while streaming healthy body chunks
                Thread.sleep(350L)
                val chunk2 = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"part2\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                out.write(chunk2.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
        }
        server.start()

        val registry = ApiRegistry(scope = this, useOfficialSdks = false)
        try {
            val model = Model(
                id = "gpt-4o",
                name = "GPT-4o",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OPENAI,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            )

            // 1. Healthy long stream (> 350ms total) with 150ms header timeout MUST succeed
            val ok = registry.complete(
                model = model,
                context = Context(messages = listOf(UserMessage("healthy-stream"))),
                options = SimpleStreamOptions(apiKey = "sk-test", timeoutMs = 150L, maxRetries = 0),
            )
            assertEquals(StopReason.STOP, ok.stopReason, "Healthy long SSE stream was killed by timeoutMs! err=${ok.errorMessage}")
            assertEquals("part1-part2", ok.textContent())

            // 2. Stalled response headers (> 150ms) MUST still time out promptly
            val timedOut = registry.complete(
                model = model,
                context = Context(messages = listOf(UserMessage("stall-headers"))),
                options = SimpleStreamOptions(apiKey = "sk-test", timeoutMs = 150L, maxRetries = 0),
            )
            assertEquals(StopReason.ERROR, timedOut.stopReason)
            assertTrue(
                timedOut.errorMessage?.contains("timed out", ignoreCase = true) == true,
                "Expected timeout error message, got: ${timedOut.errorMessage}",
            )
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    private suspend fun verifyPreHeaderCancel(
        api: String,
        provider: String,
        modelId: String,
        pathPrefix: String,
        useOfficialSdks: Boolean,
    ) {
        val requestArrived = CompletableDeferred<Unit>()
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            requestArrived.complete(Unit)
            // Hold without sending response headers to simulate stalled TTFB
            releaseServer.await(15, TimeUnit.SECONDS)
            runCatching { ex.close() }
        }
        server.start()

        val registryScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val registry = ApiRegistry(scope = registryScope, useOfficialSdks = useOfficialSdks)
        try {
            val model = Model(
                id = modelId,
                name = modelId,
                api = api,
                provider = provider,
                baseUrl = "http://127.0.0.1:${server.address.port}$pathPrefix",
            )
            val stream = registry.stream(
                model = model,
                context = Context(messages = listOf(UserMessage("hello"))),
                options = SimpleStreamOptions(apiKey = "sk-cancel-test", maxRetries = 0),
            )
            withTimeout(5_000L) { requestArrived.await() }

            val startNs = System.nanoTime()
            stream.cancel()
            val msg = withTimeout(2_000L) { stream.result() }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertEquals(StopReason.ABORTED, msg.stopReason, "Expected ABORTED for $api, got ${msg.stopReason}: ${msg.errorMessage}")
            assertTrue(elapsedMs < 1_500L, "Cancelling $api before headers took ${elapsedMs}ms")
        } finally {
            releaseServer.countDown()
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }
}
