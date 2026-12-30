package dev.pik.ai

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.GoogleGenAiSdkApi
import dev.pik.ai.api.SdkClientPool
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.UserMessage
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Cycle3JvmSdkPoolTest {

    @Test
    fun googleGenAiSdkReusesSingleClientAndDeliversPerRequestHeadersAndTimeout() = runBlocking {
        val observedTraces = ConcurrentHashMap.newKeySet<String>()
        val sockets = ConcurrentHashMap.newKeySet<String>()
        val stall = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/") { ex ->
            sockets.add("${ex.remoteAddress.address.hostAddress}:${ex.remoteAddress.port}")
            ex.requestHeaders.getFirst("X-Trace-Id")?.let { observedTraces.add(it) }
            ex.requestBody.readAllBytes()
            if (stall.get() == 1) {
                try {
                    Thread.sleep(2500L)
                } catch (_: InterruptedException) {
                }
            }
            val sse = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":1,\"totalTokenCount\":6}}\n\n"
            val bytes = sse.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val registry = ApiRegistry(scope = this, useOfficialSdks = true)
        try {
            val api = registry.get(KnownApi.GOOGLE_GENERATIVE_AI) as GoogleGenAiSdkApi
            val model = Model(
                id = "gemini-2.5-flash",
                name = "Gemini 2.5 Flash",
                api = KnownApi.GOOGLE_GENERATIVE_AI,
                provider = KnownProvider.GOOGLE,
                baseUrl = "http://127.0.0.1:${server.address.port}",
            )
            val ctx = Context(messages = listOf(UserMessage("hi")))

            for (i in 1..10) {
                val res = registry.complete(
                    model = model,
                    context = ctx,
                    options = SimpleStreamOptions(
                        apiKey = "AIza-cycle3-test",
                        headers = mapOf("X-Trace-Id" to "req-$i"),
                    ),
                )
                assertEquals(StopReason.STOP, res.stopReason)
                assertEquals("ok", res.textContent())
            }

            assertEquals(10, observedTraces.size, "Every unique X-Trace-Id must reach the server")
            assertEquals(1, sockets.size, "Pooled Google SDK client must reuse 1 TCP connection")

            // Inspect clientPool size via reflection to guarantee zero thrashing
            val poolField = GoogleGenAiSdkApi::class.java.getDeclaredField("clientPool").apply { isAccessible = true }
            val poolObj = poolField.get(api)
            val sizeMethod = poolObj.javaClass.declaredMethods.first { it.name == "size" || it.name.startsWith("size$") }
                .apply { isAccessible = true }
            assertEquals(1, sizeMethod.invoke(poolObj) as Int)

            // Per-request timeoutMs fires cleanly on stalled endpoint without poisoning the pool
            stall.set(1)
            val timedOut = registry.complete(
                model = model,
                context = ctx,
                options = SimpleStreamOptions(
                    apiKey = "AIza-cycle3-test",
                    timeoutMs = 300L,
                ),
            )
            assertEquals(StopReason.ERROR, timedOut.stopReason)

            // Subsequent normal request still reuses the pooled client cleanly
            stall.set(0)
            val recovered = registry.complete(
                model = model,
                context = ctx,
                options = SimpleStreamOptions(apiKey = "AIza-cycle3-test", timeoutMs = 5_000L),
            )
            assertEquals(StopReason.STOP, recovered.stopReason)
            assertEquals(1, sizeMethod.invoke(poolObj) as Int)
        } finally {
            registry.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun sdkClientPoolDoesNotLeakClientConstructedConcurrentlyWithCloseAll() {
        val enteredFactory = CountDownLatch(1)
        val allowFactoryFinish = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        val pool = SdkClientPool<String, AutoCloseable>(
            maxEntries = 4,
            closeClient = { it.close() },
        )

        var leaseHolder: SdkClientPool.Lease<AutoCloseable>? = null
        val worker = thread {
            leaseHolder = pool.acquire("k1") {
                enteredFactory.countDown()
                assertTrue(allowFactoryFinish.await(5, TimeUnit.SECONDS))
                AutoCloseable { closedCount.incrementAndGet() }
            }
        }

        assertTrue(enteredFactory.await(5, TimeUnit.SECONDS))
        pool.closeAll()
        allowFactoryFinish.countDown()
        worker.join(5_000L)

        assertEquals(0, pool.size(), "Pool must remain empty after closeAll() even if factory finished concurrently")
        val lease = requireNotNull(leaseHolder)
        assertEquals(0, closedCount.get(), "In-flight leased client must stay open until caller releases it")
        pool.release(lease)
        assertEquals(1, closedCount.get(), "Detached post-closeAll client must close immediately on release()")
    }
}
