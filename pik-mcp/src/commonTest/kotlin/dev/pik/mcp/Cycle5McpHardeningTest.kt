package dev.pik.mcp

import dev.pik.mcp.oauth.AuthorizationServerMetadata
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.mcp.oauth.OAuthClientInfo
import dev.pik.mcp.oauth.OAuthTokens
import dev.pik.mcp.oauth.UnauthorizedContext
import dev.pik.mcp.oauth.beginMcpOAuthSignIn
import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.McpHttpError
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cycle5McpHardeningTest {

    @Test
    fun streamableHttpRejects202OnRequestMatchesNormalizedSseIdSkipsNonMessageEventsAndRetries401Sse() = runTest {
        // 1. HTTP 202 on a JsonRpcRequest must throw instead of silently hanging until timeout
        val client202 = HttpClient(MockEngine { respond("", HttpStatusCode.Accepted) })
        val t202 = StreamableHttpTransport(
            StreamableHttpTransportOptions(url = "https://mcp.test/rpc", httpClient = client202, scope = this),
        )
        t202.start()
        assertFailsWith<McpHttpError> {
            t202.send(JsonRpcRequest(id = JsonRpcId.NumberId(1), method = "tools/list"))
        }
        t202.close()
        client202.close()

        // 2. Stringified numeric ID in SSE + non-message event skipped + GET SSE started on 200 OK with 401 retry
        var getAttempts = 0
        var unauthorizedCalls = 0
        val received = mutableListOf<JsonRpcMessage>()
        val gotPush = CompletableDeferred<Unit>()
        val sseClient = HttpClient(
            MockEngine { req ->
                when (req.method) {
                    HttpMethod.Post -> {
                        val body = req.body.toString()
                        if ("notifications/initialized" in body) {
                            respond("", HttpStatusCode.OK, headersOf("Mcp-Session-Id", "sess-1"))
                        } else {
                            val ssePayload = listOf(
                                "event: ping",
                                "data: keepalive",
                                "",
                                "event: message",
                                """data: {"jsonrpc":"2.0","id":"42","result":{"ok":true}}""",
                                "",
                            ).joinToString("\n") + "\n"
                            respond(
                                ssePayload,
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, listOf("text/event-stream")),
                            )
                        }
                    }
                    HttpMethod.Get -> {
                        getAttempts++
                        if (getAttempts == 1) {
                            respond("unauthorized", HttpStatusCode.Unauthorized)
                        } else {
                            val push = """data: {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}""" + "\n\n"
                            respond(push, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, listOf("text/event-stream")))
                        }
                    }
                    else -> respond("", HttpStatusCode.OK)
                }
            },
        )
        val auth = object : McpAuthProvider {
            override suspend fun token(): String = "tok-$unauthorizedCalls"
            override suspend fun onUnauthorized(context: UnauthorizedContext) {
                unauthorizedCalls++
            }
        }
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/rpc",
                httpClient = sseClient,
                authProvider = auth,
                scope = this,
            ),
        )
        transport.onMessage { msg ->
            received += msg
            if (msg is JsonRpcNotification && msg.method == "notifications/tools/list_changed") {
                gotPush.complete(Unit)
            }
        }
        transport.start()
        transport.send(JsonRpcRequest(id = JsonRpcId.NumberId(42), method = "tools/list"))
        assertTrue(received.any { it is JsonRpcSuccessResponse }, "Stringified numeric SSE ID must match request")

        // Sending notifications/initialized receiving 200 OK starts GET SSE, retries 401 once, and receives notification
        transport.send(JsonRpcNotification(method = "notifications/initialized"))
        gotPush.await()
        assertEquals(1, unauthorizedCalls)
        assertEquals(2, getAttempts)

        transport.close()
        sseClient.close()
    }

    @Test
    fun beginMcpOAuthSignInPreservesExistingTokensWhenPendingPkceStarts() = runTest {
        val store = InMemoryOAuthStateStore()
        val existingTokens = OAuthTokens(accessToken = "existing-valid-token", refreshToken = "existing-refresh")
        store.save(
            "srv",
            McpOAuthState(
                serverUrl = "https://mcp.example.com/rpc",
                tokens = existingTokens,
                tokensExpireAt = 9_999_999_999_999L,
                clientInfo = OAuthClientInfo(clientId = "cid-1"),
                authServerMetadata = AuthorizationServerMetadata(
                    issuer = "https://auth.example.com",
                    authorizationEndpoint = "https://auth.example.com/authorize",
                    tokenEndpoint = "https://auth.example.com/token",
                ),
            ),
        )
        val mockHttp = HttpClient(
            MockEngine { req ->
                when (req.url.toString()) {
                    "https://mcp.example.com/.well-known/oauth-authorization-server" -> respond(
                        content = """{"issuer":"https://mcp.example.com","authorization_endpoint":"https://mcp.example.com/authorize","token_endpoint":"https://mcp.example.com/token","code_challenge_methods_supported":["S256"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
            },
        )
        beginMcpOAuthSignIn(
            stateKey = "srv",
            serverUrl = "https://mcp.example.com/rpc",
            redirectUri = "http://127.0.0.1:8765/callback",
            clientId = "cid-1",
            store = store,
            httpClient = mockHttp,
        )
        mockHttp.close()

        val saved = assertNotNull(store.load("srv"))
        assertNotNull(saved.codeVerifier, "Pending PKCE state must be stored")
        assertEquals("existing-valid-token", saved.tokens?.accessToken, "Existing valid tokens must NOT be wiped before re-login completes")
        assertEquals(9_999_999_999_999L, saved.tokensExpireAt)
    }

    @Test
    fun streamableHttpRejectsEmpty200OnRequestAndStopsGetSseOnOAuthRequiredError() = runTest {
        // 1. Empty 200 OK body on JsonRpcRequest must throw McpHttpError instead of silently hanging
        val empty200Client = HttpClient(MockEngine { respond("", HttpStatusCode.OK) })
        val tEmpty = StreamableHttpTransport(
            StreamableHttpTransportOptions(url = "https://mcp.test/rpc", httpClient = empty200Client, scope = this),
        )
        tEmpty.start()
        assertFailsWith<McpHttpError> {
            tEmpty.send(JsonRpcRequest(id = JsonRpcId.NumberId(99), method = "tools/list"))
        }
        tEmpty.close()
        empty200Client.close()

        // 2. GET SSE 401 whose onUnauthorized throws McpOAuthAuthorizationRequiredError disables GET SSE immediately (1 attempt, not 6)
        var getHits = 0
        val authInvoked = CompletableDeferred<Unit>()
        val oauthClient = HttpClient(
            MockEngine { req ->
                when (req.method) {
                    HttpMethod.Post -> respond("", HttpStatusCode.Accepted, headersOf("Mcp-Session-Id", "sess-oauth"))
                    HttpMethod.Get -> {
                        getHits++
                        respond("unauthorized", HttpStatusCode.Unauthorized)
                    }
                    else -> respond("", HttpStatusCode.OK)
                }
            },
        )
        val failingAuth = object : McpAuthProvider {
            override suspend fun token(): String? = null
            override suspend fun onUnauthorized(context: UnauthorizedContext) {
                authInvoked.complete(Unit)
                throw dev.pik.mcp.oauth.McpOAuthAuthorizationRequiredError(
                    serverUrl = "https://mcp.test/rpc",
                )
            }
        }
        val tGet = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/rpc",
                httpClient = oauthClient,
                authProvider = failingAuth,
                reconnect = dev.pik.mcp.transport.StreamableHttpReconnectOptions(initialDelayMs = 1L, maxDelayMs = 5L, maxRetries = 5),
                scope = this,
            ),
        )
        tGet.start()
        tGet.send(JsonRpcNotification(method = "notifications/initialized"))
        authInvoked.await()
        kotlinx.coroutines.delay(100L)
        assertEquals(1, getHits, "McpOAuthAuthorizationRequiredError in GET SSE must disable stream immediately without retry storm")
        tGet.close()
        oauthClient.close()
    }
}
