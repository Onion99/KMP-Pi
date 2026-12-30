package dev.pik.mcp

import com.sun.net.httpserver.HttpServer
import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.beginMcpOAuthSignIn
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.transport.McpSharedHttpClient
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Cycle3JvmMcpKeepAliveTest {

    @Test
    fun streamableHttpReusesSingleTcpConnectionAcrossJsonSseAndErrorRpcs() = runBlocking {
        val sockets = ConcurrentHashMap.newKeySet<String>()
        val mode = AtomicInteger(0) // 0 = JSON, 1 = SSE, 2 = JSON-RPC error (JSON), 3 = JSON-RPC error (SSE)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/mcp") { ex ->
            sockets.add("${ex.remoteAddress.address.hostAddress}:${ex.remoteAddress.port}")
            val body = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            val idMatch = Regex("\"id\"\\s*:\\s*(\"[^\"]+\"|\\d+)").find(body)
            val idRaw = idMatch?.groupValues?.get(1) ?: "1"
            when {
                body.contains("\"method\":\"notifications/initialized\"") -> {
                    ex.sendResponseHeaders(202, -1)
                    ex.close()
                }
                body.contains("\"method\":\"initialize\"") -> {
                    val resp = """{"jsonrpc":"2.0","id":$idRaw,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{"tools":{}},"serverInfo":{"name":"ka","version":"1.0"}}}"""
                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                mode.get() == 1 -> {
                    val sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$idRaw,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"sse-ok\"}]}}\n\n"
                    val bytes = sse.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                mode.get() == 2 -> {
                    val err = """{"jsonrpc":"2.0","id":$idRaw,"error":{"code":-32601,"message":"not found"}}"""
                    val bytes = err.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                mode.get() == 3 -> {
                    val errSse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$idRaw,\"error\":{\"code\":-32601,\"message\":\"sse not found\"}}\n\n"
                    val bytes = errSse.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                else -> {
                    val resp = """{"jsonrpc":"2.0","id":$idRaw,"result":{"content":[{"type":"text","text":"json-ok"}]}}"""
                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            }
        }
        server.start()

        val shared = McpSharedHttpClient()
        try {
            val transport = StreamableHttpTransport(
                options = StreamableHttpTransportOptions(
                    url = "http://127.0.0.1:${server.address.port}/mcp",
                    httpClient = shared.client,
                    openGetStream = false,
                    scope = this,
                ),
            )
            val client = McpClient(McpClientOptions(requestTimeoutMs = 5_000L, scope = this))
            client.connect(transport)

            // 15 JSON calls
            mode.set(0)
            repeat(15) { i ->
                val res = client.callTool("ping", buildJsonObject { put("i", i) })
                assertTrue(res.isError != true)
            }

            // 15 SSE calls
            mode.set(1)
            repeat(15) { i ->
                val res = client.callTool("ping", buildJsonObject { put("i", i) })
                assertTrue(res.isError != true)
            }

            // 5 JSON-RPC error calls over JSON
            mode.set(2)
            repeat(5) {
                assertFailsWith<Exception> {
                    client.callTool("missing", buildJsonObject {})
                }
            }

            // 5 JSON-RPC error calls over SSE (verifies McpError drain runs inside coroutineScope)
            mode.set(3)
            repeat(5) {
                assertFailsWith<Exception> {
                    client.callTool("missing-sse", buildJsonObject {})
                }
            }

            client.close()
            assertEquals(
                1,
                sockets.size,
                "Expected all 42 sequential JSON/SSE/error RPCs to share 1 keep-alive TCP socket, got ${sockets.size}: $sockets",
            )
        } finally {
            shared.close()
            server.stop(0)
            exec.shutdownNow()
        }
    }

    @Test
    fun oauthDefaultOkHttpClientDoesNotFollowRedirects() = runBlocking {
        val targetHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/.well-known") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/redirected-secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/redirected-secret") { ex ->
            targetHits.incrementAndGet()
            val body = """{"issuer":"http://127.0.0.1:${server.address.port}","authorization_endpoint":"http://127.0.0.1:${server.address.port}/auth","token_endpoint":"http://127.0.0.1:${server.address.port}/token"}"""
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            assertFailsWith<IllegalStateException> {
                beginMcpOAuthSignIn(
                    stateKey = "redir-test",
                    serverUrl = "http://127.0.0.1:${server.address.port}/mcp",
                    store = InMemoryOAuthStateStore(),
                    redirectUri = "http://127.0.0.1:8765/callback",
                    clientId = "cid",
                    httpClient = null, // exercises real default OkHttp client wrapped with followRedirects = false
                )
            }
            assertEquals(0, targetHits.get(), "Redirect target must never be requested by OAuth discovery")
        } finally {
            server.stop(0)
            exec.shutdownNow()
        }
    }
}
