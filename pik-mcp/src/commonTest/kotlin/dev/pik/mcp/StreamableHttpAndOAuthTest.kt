package dev.pik.mcp

import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.oauth.AuthorizationServerMetadata
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.mcp.oauth.OAuthClientInfo
import dev.pik.mcp.oauth.OAuthTokens
import dev.pik.mcp.oauth.StoredMcpOAuthProvider
import dev.pik.mcp.oauth.UnauthorizedContext
import dev.pik.mcp.oauth.buildAuthorizationUrl
import dev.pik.mcp.oauth.discoverMcpOAuthServerInfo
import dev.pik.mcp.oauth.isHttpsOrLoopback
import dev.pik.mcp.oauth.parseWwwAuthenticate
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.protocol.McpSessionExpiredError
import dev.pik.mcp.protocol.McpTimeoutError
import dev.pik.mcp.protocol.ProgressNotification
import dev.pik.mcp.transport.StreamableHttpReconnectOptions
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamableHttpAndOAuthTest {

    @Test
    fun streamableHttpHandlesJsonSseAuthRetrySessionIdAndDelete() = runTest {
        var authVersion = 0
        var deleteCalled = false
        val seenSessions = mutableListOf<String?>()

        val engine = MockEngine { req ->
            val authHeader = req.headers[HttpHeaders.Authorization]
            if (req.method == HttpMethod.Delete) {
                deleteCalled = req.headers["Mcp-Session-Id"] == "sess-123"
                return@MockEngine respond("", HttpStatusCode.NoContent)
            }
            if (req.method == HttpMethod.Get) {
                return@MockEngine respond("", HttpStatusCode.MethodNotAllowed)
            }

            // Require refreshed token on first attempt
            if (authHeader != "Bearer fresh-token") {
                return@MockEngine respond(
                    content = "unauthorized",
                    status = HttpStatusCode.Unauthorized,
                    headers = headersOf(
                        HttpHeaders.WWWAuthenticate,
                        """Bearer realm="mcp", resource_metadata="https://mcp.test/.well-known/oauth-protected-resource"""",
                    ),
                )
            }

            seenSessions += req.headers["Mcp-Session-Id"]
            val bodyText = req.body.toByteArray().decodeToString()
            when {
                "\"method\":\"initialize\"" in bodyText -> respond(
                    content = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{"tools":{}},"serverInfo":{"name":"http-mcp","version":"1.0"}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                        "Mcp-Session-Id" to listOf("sess-123"),
                    ),
                )
                "\"method\":\"notifications/initialized\"" in bodyText -> respond(
                    content = "",
                    status = HttpStatusCode.Accepted,
                )
                "\"method\":\"tools/call\"" in bodyText && "\"name\":\"stream_echo\"" in bodyText -> {
                    val sse = buildString {
                        append("id: evt-1\n")
                        append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":2,\"progress\":1,\"total\":2,\"message\":\"halfway\"}}\n\n")
                        append("id: evt-2\n")
                        append("data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"streamed-ok\"}]}}\n\n")
                    }
                    respond(
                        content = sse,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                    )
                }
                "\"method\":\"tools/call\"" in bodyText && "\"name\":\"expired\"" in bodyText -> respond(
                    content = "session expired",
                    status = HttpStatusCode.NotFound,
                )
                else -> respond(
                    content = """{"jsonrpc":"2.0","id":99,"result":{}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }

        val authProvider = object : McpAuthProvider {
            override suspend fun token(): String = if (authVersion == 0) "stale-token" else "fresh-token"
            override suspend fun onUnauthorized(context: UnauthorizedContext) {
                assertEquals(401, context.status)
                assertNotNull(parseWwwAuthenticate(context.wwwAuthenticate)?.resourceMetadata)
                authVersion++
            }
        }

        val httpClient = HttpClient(engine)
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/mcp",
                httpClient = httpClient,
                authProvider = authProvider,
                openGetStream = false,
            ),
        )
        val client = McpClient(McpClientOptions())
        client.connect(transport)
        assertEquals(1, authVersion)
        assertEquals("sess-123", transport.getSessionId())

        val progress = mutableListOf<ProgressNotification>()
        val result = client.callTool(
            "stream_echo",
            buildJsonObject { put("msg", "hi") },
            dev.pik.mcp.client.McpRequestOptions(onProgress = { progress += it }),
        )
        assertEquals("streamed-ok", (result.content.first() as McpContentBlock.Text).text)
        assertEquals(1, progress.size)
        assertEquals("halfway", progress.first().message)

        assertFailsWith<McpSessionExpiredError> {
            client.callTool("expired")
        }

        // Re-set session id check via initialize on a second client to verify DELETE on close
        client.close()
        httpClient.close()
        assertTrue(seenSessions.contains("sess-123"))
        // Session expired cleared sessionId before close; verify normal close sends DELETE
        val engine2 = MockEngine { req ->
            if (req.method == HttpMethod.Delete) {
                deleteCalled = req.headers["Mcp-Session-Id"] == "sess-del"
                return@MockEngine respond("", HttpStatusCode.NoContent)
            }
            val bodyText = req.body.toByteArray().decodeToString()
            if ("\"method\":\"initialize\"" in bodyText) {
                respond(
                    content = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                        "Mcp-Session-Id" to listOf("sess-del"),
                    ),
                )
            } else {
                respond("", HttpStatusCode.Accepted)
            }
        }
        val hc2 = HttpClient(engine2)
        val t2 = StreamableHttpTransport(
            StreamableHttpTransportOptions(url = "https://mcp.test/mcp", httpClient = hc2, openGetStream = false),
        )
        val c2 = McpClient(McpClientOptions())
        c2.connect(t2)
        c2.close()
        hc2.close()
        assertTrue(deleteCalled, "Expected DELETE session teardown on close")
    }

    @Test
    fun oauthDiscoveryWwwAuthenticateAndProactiveRefresh() = runTest {
        val challenge = parseWwwAuthenticate(
            """Bearer error="insufficient_scope", scope="mcp:read mcp:write", resource_metadata="https://api.test/.well-known/oauth-protected-resource"""",
        )
        assertNotNull(challenge)
        assertEquals("Bearer", challenge.scheme)
        assertEquals("insufficient_scope", challenge.error)
        assertEquals("mcp:read mcp:write", challenge.scope)

        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/.well-known/oauth-protected-resource/mcp" -> respond(
                    content = """{"resource":"https://api.test/mcp","authorization_servers":["https://auth.test"],"scopes_supported":["mcp:read"]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "/.well-known/oauth-authorization-server" -> respond(
                    content = """{"issuer":"https://auth.test","authorization_endpoint":"https://auth.test/authorize","token_endpoint":"https://auth.test/token","registration_endpoint":"https://auth.test/register"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "/token" -> respond(
                    content = """{"access_token":"rotated-access","refresh_token":"rotated-refresh","expires_in":3600}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val httpClient = HttpClient(engine)
        val info = discoverMcpOAuthServerInfo("https://api.test/mcp", httpClient = httpClient)
        assertEquals("https://api.test/mcp", info.resource)
        assertEquals("https://auth.test/token", info.authServer.tokenEndpoint)

        val authUrl = buildAuthorizationUrl(
            metadata = info.authServer,
            clientId = "cid-1",
            redirectUri = "http://127.0.0.1:9999/callback",
            codeChallenge = "ch",
            state = "st",
            resource = info.resource,
            scope = "openid offline_access",
        )
        assertTrue("code_challenge_method=S256" in authUrl)
        assertTrue("prompt=consent" in authUrl)

        val store = InMemoryOAuthStateStore()
        store.save(
            "k1",
            McpOAuthState(
                serverUrl = "https://api.test/mcp",
                clientInfo = OAuthClientInfo("cid-1"),
                tokens = OAuthTokens(accessToken = "old-access", refreshToken = "old-refresh", expiresIn = 1),
                tokensExpireAt = 1L, // expired -> triggers proactive refresh
                resource = "https://api.test/mcp",
                authServerMetadata = AuthorizationServerMetadata(
                    issuer = "https://auth.test",
                    authorizationEndpoint = "https://auth.test/authorize",
                    tokenEndpoint = "https://auth.test/token",
                ),
            ),
        )
        val provider = StoredMcpOAuthProvider(
            stateKey = "k1",
            serverUrl = "https://api.test/mcp",
            store = store,
            httpClientFactory = { httpClient },
            ownsHttpClient = false,
        )
        assertEquals("rotated-access", provider.token())
        assertEquals("rotated-refresh", store.load("k1")?.tokens?.refreshToken)
        httpClient.close()
    }

    @Test
    fun httpRequestTimeoutCancelsHungPostPromptly() = runTest {
        val engine = MockEngine { req ->
            val bodyText = req.body.toByteArray().decodeToString()
            when {
                "\"method\":\"initialize\"" in bodyText -> respond(
                    content = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{"tools":{}}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "\"method\":\"notifications/initialized\"" in bodyText -> respond("", HttpStatusCode.Accepted)
                "\"method\":\"tools/call\"" in bodyText -> {
                    delay(60_000L)
                    respond("""{"jsonrpc":"2.0","id":2,"result":{"content":[]}}""", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.Accepted)
            }
        }
        val httpClient = HttpClient(engine)
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/mcp",
                httpClient = httpClient,
                openGetStream = false,
            ),
        )
        val client = McpClient(McpClientOptions())
        client.connect(transport)

        assertFailsWith<McpTimeoutError> {
            client.callTool(
                "hung_tool",
                buildJsonObject {},
                dev.pik.mcp.client.McpRequestOptions(timeoutMs = 80L),
            )
        }
        client.close()
        httpClient.close()
    }

    @Test
    fun getStreamEmptyEofStopsAfterMaxRetriesWithBackoff() = runTest {
        var getCalls = 0
        val engine = MockEngine { req ->
            if (req.method == HttpMethod.Get) {
                getCalls++
                return@MockEngine respond(
                    content = "",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                )
            }
            val bodyText = req.body.toByteArray().decodeToString()
            if ("\"method\":\"initialize\"" in bodyText) {
                respond(
                    content = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                        "Mcp-Session-Id" to listOf("sess-get"),
                    ),
                )
            } else {
                respond("", HttpStatusCode.Accepted)
            }
        }
        val httpClient = HttpClient(engine)
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/mcp",
                httpClient = httpClient,
                openGetStream = true,
                reconnect = StreamableHttpReconnectOptions(initialDelayMs = 15L, maxDelayMs = 60L, maxRetries = 2),
            ),
        )
        val client = McpClient(McpClientOptions())
        client.connect(transport)
        withContext(Dispatchers.Default) {
            delay(250L)
        }
        assertEquals(3, getCalls, "Expected 1 initial GET + 2 retries before disabling GET stream")
        client.close()
        httpClient.close()
    }

    @Test
    fun concurrentOAuthRefreshCallsTokenEndpointOnlyOnce() = runTest {
        var tokenCalls = 0
        val engine = MockEngine { req ->
            if (req.url.encodedPath == "/token") {
                tokenCalls++
                delay(50L)
                respond(
                    content = """{"access_token":"single-rotated","refresh_token":"single-refresh","expires_in":3600}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond("not found", HttpStatusCode.NotFound)
            }
        }
        val httpClient = HttpClient(engine)
        val store = InMemoryOAuthStateStore()
        store.save(
            "k-concurrent",
            McpOAuthState(
                serverUrl = "https://api.test/mcp",
                clientInfo = OAuthClientInfo("cid-1"),
                tokens = OAuthTokens(accessToken = "expired-access", refreshToken = "old-refresh", expiresIn = 1),
                tokensExpireAt = 1L,
                resource = "https://api.test/mcp",
                authServerMetadata = AuthorizationServerMetadata(
                    issuer = "https://auth.test",
                    authorizationEndpoint = "https://auth.test/authorize",
                    tokenEndpoint = "https://auth.test/token",
                ),
            ),
        )
        val provider = StoredMcpOAuthProvider(
            stateKey = "k-concurrent",
            serverUrl = "https://api.test/mcp",
            store = store,
            httpClientFactory = { httpClient },
            ownsHttpClient = false,
        )

        val tokens = (1..5).map { async { provider.token() } }.awaitAll()
        assertEquals(1, tokenCalls, "Concurrent refreshes must coalesce to a single /token call")
        assertTrue(tokens.all { it == "single-rotated" }, "All callers should receive the refreshed token: $tokens")
        httpClient.close()
    }

    @Test
    fun oauthUrlSecurityRejectsInsecureAuthEndpointAndUserinfoSpoofing() {
        assertTrue(isHttpsOrLoopback("https://auth.example.com/authorize"))
        assertTrue(isHttpsOrLoopback("http://127.0.0.1:8080/mcp"))
        assertTrue(isHttpsOrLoopback("http://localhost:3000/mcp"))
        assertTrue(isHttpsOrLoopback("http://[::1]:8080/mcp"))

        assertFalse(isHttpsOrLoopback("http://evil.com/mcp"))
        assertFalse(isHttpsOrLoopback("http://localhost@evil.com/mcp"))
        assertFalse(isHttpsOrLoopback("http://127.0.0.1@evil.com/mcp"))
        assertFalse(isHttpsOrLoopback("https://user@evil.com/mcp"))
        assertFalse(isHttpsOrLoopback("javascript:alert(1)"))

        assertFailsWith<IllegalArgumentException> {
            buildAuthorizationUrl(
                metadata = AuthorizationServerMetadata(
                    issuer = "https://auth.test",
                    authorizationEndpoint = "http://evil.com/authorize",
                    tokenEndpoint = "https://auth.test/token",
                ),
                clientId = "cid",
                redirectUri = "http://127.0.0.1:9999/callback",
                codeChallenge = "ch",
                state = "st",
                resource = "https://api.test/mcp",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            buildAuthorizationUrl(
                metadata = AuthorizationServerMetadata(
                    issuer = "https://auth.test",
                    authorizationEndpoint = "javascript:alert(1)",
                    tokenEndpoint = "https://auth.test/token",
                ),
                clientId = "cid",
                redirectUri = "http://127.0.0.1:9999/callback",
                codeChallenge = "ch",
                state = "st",
                resource = "https://api.test/mcp",
            )
        }
    }
}
