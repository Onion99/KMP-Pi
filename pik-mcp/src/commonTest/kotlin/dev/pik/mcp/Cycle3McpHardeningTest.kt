package dev.pik.mcp

import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.client.McpRequestOptions
import dev.pik.mcp.oauth.AuthorizationServerMetadata
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.mcp.oauth.OAuthClientInfo
import dev.pik.mcp.oauth.OAuthTokens
import dev.pik.mcp.oauth.beginMcpOAuthSignIn
import dev.pik.mcp.oauth.completeMcpOAuthSignIn
import dev.pik.mcp.oauth.discoverMcpOAuthServerInfo
import dev.pik.mcp.oauth.isAllowedOAuthEndpoint
import dev.pik.mcp.oauth.isHttpsOrLoopback
import dev.pik.mcp.oauth.isValidOAuthRedirectUri
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.transport.createInMemoryTransportPair
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle3McpHardeningTest {

    @Test
    fun oauthUrlValidatorsBlockSsrfMetadataAndInvalidRedirects() {
        // Allowed
        assertTrue(isHttpsOrLoopback("https://mcp.example.com/v1"))
        assertTrue(isHttpsOrLoopback("http://127.0.0.1:8765/callback"))
        assertTrue(isHttpsOrLoopback("http://localhost:8080/mcp"))
        assertTrue(isHttpsOrLoopback("http://[::1]:8080/mcp"))

        // Blocked metadata, unspecified, link-local, userinfo, control chars, plain HTTP remote
        assertFalse(isHttpsOrLoopback("http://mcp.example.com/v1"))
        assertFalse(isHttpsOrLoopback("https://169.254.169.254/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://metadata.google.internal/computeMetadata/v1"))
        assertFalse(isHttpsOrLoopback("https://0.0.0.0/"))
        assertFalse(isHttpsOrLoopback("https://[::]/"))
        assertFalse(isHttpsOrLoopback("https://[fe80::1]/"))
        assertFalse(isHttpsOrLoopback("https://[::ffff:a9fe:a9fe]/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://[::ffff:0:0]/"))
        assertFalse(isHttpsOrLoopback("https://[fd00:ec2::254]/"))
        assertFalse(isHttpsOrLoopback("https://100.100.100.200/"))
        assertFalse(isHttpsOrLoopback("https://user:pass@mcp.example.com/"))
        assertFalse(isHttpsOrLoopback("https://mcp.example.com:99999/"))
        assertFalse(isHttpsOrLoopback("https://mcp.example.com/\r\nX-Inject: 1"))

        // Remote server MUST NOT pivot OAuth endpoints to loopback
        assertFalse(isAllowedOAuthEndpoint("https://127.0.0.1:8443/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("http://127.0.0.1:8080/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://localhost/authorize", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://sub.localhost/authorize", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://[::1]/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://[::ffff:7f00:1]/token", allowLoopback = false))
        assertTrue(isAllowedOAuthEndpoint("https://auth.example.com/token", allowLoopback = false))
        assertTrue(isAllowedOAuthEndpoint("http://127.0.0.1:8080/token", allowLoopback = true))

        // Redirect URI rejects query/fragment and plain remote HTTP
        assertTrue(isValidOAuthRedirectUri("http://127.0.0.1:8765/callback"))
        assertTrue(isValidOAuthRedirectUri("https://app.example.com/oauth/cb"))
        assertFalse(isValidOAuthRedirectUri("http://127.0.0.1:8765/callback?foo=bar"))
        assertFalse(isValidOAuthRedirectUri("https://app.example.com/oauth/cb#frag"))
        assertFalse(isValidOAuthRedirectUri("http://app.example.com/oauth/cb"))
    }

    @Test
    fun oauthDiscoveryBlocksCrossOriginResourceMetadataLoopbackPivotRedirectsAndMissingPkceS256() = runTest {
        // 1. Cross-origin resource_metadata URL must be ignored/rejected rather than fetched
        val fetchedUrls = mutableListOf<String>()
        val crossOriginClient = HttpClient(
            MockEngine { req ->
                val url = req.url.toString()
                fetchedUrls += url
                when (url) {
                    "https://mcp.example.com/.well-known/oauth-protected-resource" -> respond(
                        content = """{"resource":"https://mcp.example.com/mcp","authorization_servers":["https://auth.example.com"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    "https://auth.example.com/.well-known/oauth-authorization-server" -> respond(
                        content = """{"issuer":"https://auth.example.com","authorization_endpoint":"https://auth.example.com/auth","token_endpoint":"https://auth.example.com/token","code_challenge_methods_supported":["S256"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
            },
        )
        try {
            val info = discoverMcpOAuthServerInfo(
                serverUrl = "https://mcp.example.com/mcp",
                resourceMetadataUrl = "https://evil.attacker.example/meta",
                httpClient = crossOriginClient,
            )
            assertEquals("https://auth.example.com/token", info.authServer.tokenEndpoint)
            assertTrue(fetchedUrls.none { it.contains("evil.attacker.example") })
        } finally {
            crossOriginClient.close()
        }

        // 2. Remote MCP server pointing authorization_server to loopback must be blocked
        val pivotClient = HttpClient(
            MockEngine { req ->
                when (req.url.toString()) {
                    "https://mcp.example.com/.well-known/oauth-protected-resource" -> respond(
                        content = """{"resource":"https://mcp.example.com/mcp","authorization_servers":["http://127.0.0.1:9999"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
            },
        )
        try {
            assertFailsWith<IllegalArgumentException> {
                discoverMcpOAuthServerInfo("https://mcp.example.com/mcp", httpClient = pivotClient)
            }
        } finally {
            pivotClient.close()
        }

        // 3. Auth server advertising only plain PKCE (no S256) must be rejected
        val noS256Client = HttpClient(
            MockEngine { req ->
                when (req.url.toString()) {
                    "https://mcp.example.com/.well-known/oauth-authorization-server" -> respond(
                        content = """{"issuer":"https://mcp.example.com","authorization_endpoint":"https://mcp.example.com/auth","token_endpoint":"https://mcp.example.com/token","code_challenge_methods_supported":["plain"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
            },
        )
        try {
            assertFailsWith<IllegalStateException> {
                discoverMcpOAuthServerInfo("https://mcp.example.com/mcp", httpClient = noS256Client)
            }
        } finally {
            noS256Client.close()
        }

        // 4. HTTP 302 redirect on discovery must be refused EVEN WHEN caller passes default redirect-following HttpClient
        var redirectTargetHits = 0
        val defaultRedirectingClient = HttpClient(
            MockEngine { req ->
                if (req.url.host == "169.254.169.254") {
                    redirectTargetHits++
                    respond("secret-metadata", HttpStatusCode.OK)
                } else {
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data"),
                    )
                }
            },
        ) // default followRedirects = true!
        try {
            assertFailsWith<IllegalStateException> {
                discoverMcpOAuthServerInfo("https://mcp.example.com/mcp", httpClient = defaultRedirectingClient)
            }
            assertEquals(0, redirectTargetHits, "Must never follow 302 redirect even with caller's default HttpClient")
        } finally {
            defaultRedirectingClient.close()
        }
    }

    @Test
    fun oauthSignInValidatesStateBeforeErrorEnforcesRedirectUriClampsExpiresInAndRedactsSecrets() = runTest {
        val store = InMemoryOAuthStateStore()
        var tokenStatus = HttpStatusCode.OK
        var tokenBody = """{"access_token":"secret_access_123","refresh_token":"secret_refresh_456","expires_in":999999999999}"""
        val mockClient = HttpClient(
            MockEngine { req ->
                when (req.url.toString()) {
                    "https://mcp.example.com/.well-known/oauth-authorization-server" -> respond(
                        content = """{"issuer":"https://mcp.example.com","authorization_endpoint":"https://mcp.example.com/auth","token_endpoint":"https://mcp.example.com/token","code_challenge_methods_supported":["S256"]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    "https://mcp.example.com/token" -> respond(
                        content = tokenBody,
                        status = tokenStatus,
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            HttpHeaders.Location to listOf("https://evil.example/steal"),
                        ),
                    )
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
            },
        ) { followRedirects = false }

        try {
            // Invalid timeoutMs rejected
            assertFailsWith<IllegalArgumentException> {
                beginMcpOAuthSignIn(
                    stateKey = "srv",
                    serverUrl = "https://mcp.example.com/mcp",
                    store = store,
                    redirectUri = "http://127.0.0.1:8765/callback",
                    clientId = "cid-1",
                    httpClient = mockClient,
                    timeoutMs = 0L,
                )
            }

            val pending = beginMcpOAuthSignIn(
                stateKey = "srv",
                serverUrl = "https://mcp.example.com/mcp",
                store = store,
                redirectUri = "http://127.0.0.1:8765/callback",
                clientId = "cid-1",
                clientSecret = "super_secret_client",
                httpClient = mockClient,
            )

            // Mismatched redirectUri rejected
            assertFailsWith<IllegalArgumentException> {
                completeMcpOAuthSignIn(
                    stateKey = "srv",
                    redirectUri = "http://127.0.0.1:9999/other",
                    callbackInput = "code=abc&state=${pending.state}",
                    store = store,
                    httpClient = mockClient,
                )
            }

            // CSRF state mismatch rejected EVEN WHEN callback contains an error parameter
            val stateErr = assertFailsWith<IllegalArgumentException> {
                completeMcpOAuthSignIn(
                    stateKey = "srv",
                    redirectUri = "http://127.0.0.1:8765/callback",
                    callbackInput = "error=access_denied&state=wrong-state",
                    store = store,
                    httpClient = mockClient,
                )
            }
            assertTrue(stateErr.message.orEmpty().contains("state mismatch", ignoreCase = true))

            // Token endpoint 302 redirect rejected
            tokenStatus = HttpStatusCode.Found
            assertFailsWith<IllegalStateException> {
                completeMcpOAuthSignIn(
                    stateKey = "srv",
                    redirectUri = "http://127.0.0.1:8765/callback",
                    callbackInput = "code=abc&state=${pending.state}",
                    store = store,
                    httpClient = mockClient,
                )
            }

            // Valid completion succeeds and clamps huge expires_in to 365 days
            tokenStatus = HttpStatusCode.OK
            val tokens = completeMcpOAuthSignIn(
                stateKey = "srv",
                redirectUri = "http://127.0.0.1:8765/callback",
                callbackInput = "http://127.0.0.1:8765/callback?code=valid_code&state=${pending.state}",
                store = store,
                httpClient = mockClient,
            )
            assertEquals("secret_access_123", tokens.accessToken)
            assertEquals(365L * 86_400L, tokens.expiresIn)

            // toString() redacts all secrets across OAuthTokens, OAuthClientInfo, McpOAuthState
            val saved = store.load("srv")!!
            val combinedStr = listOf(
                tokens.toString(),
                OAuthClientInfo("cid-1", "super_secret_client").toString(),
                saved.toString(),
                McpOAuthState(
                    serverUrl = "https://mcp.example.com",
                    clientInfo = OAuthClientInfo("cid-1", "super_secret_client"),
                    tokens = tokens,
                    codeVerifier = "pkce_verifier_secret",
                    oauthState = "csrf_state_secret",
                    authServerMetadata = AuthorizationServerMetadata(
                        issuer = "https://mcp.example.com",
                        authorizationEndpoint = "https://mcp.example.com/auth",
                        tokenEndpoint = "https://mcp.example.com/token",
                    ),
                ).toString(),
            ).joinToString("\n")
            assertFalse(combinedStr.contains("secret_access_123"))
            assertFalse(combinedStr.contains("secret_refresh_456"))
            assertFalse(combinedStr.contains("super_secret_client"))
            assertFalse(combinedStr.contains("pkce_verifier_secret"))
            assertFalse(combinedStr.contains("csrf_state_secret"))
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun mcpClientValidatesTimeoutBoundsAndEmitsCloseOnce() = runTest {
        val (clientTransport, serverTransport) = createInMemoryTransportPair(this)
        serverTransport.onMessage { msg ->
            if (msg is JsonRpcRequest && msg.method == "initialize") {
                launch {
                    serverTransport.send(
                        JsonRpcSuccessResponse(
                            id = msg.id,
                            result = buildJsonObject {
                                put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                put("capabilities", buildJsonObject {})
                                put(
                                    "serverInfo",
                                    buildJsonObject {
                                        put("name", "test-srv")
                                        put("version", "1.0")
                                    },
                                )
                            },
                        ),
                    )
                }
            }
        }
        serverTransport.start()

        val client = McpClient(
            options = McpClientOptions(requestTimeoutMs = 5_000L, scope = this),
        )
        var closeCount = 0
        client.onClose { closeCount++ }
        client.connect(clientTransport)

        // Negative timeout rejected
        assertFailsWith<IllegalArgumentException> {
            client.listTools(requestOptions = McpRequestOptions(timeoutMs = -1L))
        }

        // Concurrent / repeated close emits onClose exactly once
        client.close()
        client.close()
        assertEquals(1, closeCount)
        serverTransport.close()
    }
}
