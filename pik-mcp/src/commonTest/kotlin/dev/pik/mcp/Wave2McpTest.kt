package dev.pik.mcp

import dev.pik.mcp.oauth.AuthorizationServerMetadata
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.OAuthClientInfo
import dev.pik.mcp.oauth.ProtectedResourceMetadata
import dev.pik.mcp.oauth.beginMcpOAuthSignIn
import dev.pik.mcp.oauth.completeMcpOAuthSignIn
import dev.pik.mcp.oauth.exchangeOAuthCode
import dev.pik.mcp.oauth.refreshOAuthTokens
import dev.pik.mcp.oauth.selectResource
import dev.pik.mcp.oauth.signInMcpOAuth
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave2McpTest {
    @Test
    fun selectResourceValidatesOriginAndPathPrefix() {
        val serverUrl = "https://mcp.example.com/api/v1/tools?foo=1#frag"

        // Valid prefix on same origin
        assertEquals(
            "https://mcp.example.com/api",
            selectResource(serverUrl, ProtectedResourceMetadata(resource = "https://mcp.example.com/api")),
        )
        // Root prefix on same origin
        assertEquals(
            "https://mcp.example.com",
            selectResource(serverUrl, ProtectedResourceMetadata(resource = "https://mcp.example.com")),
        )
        // Different origin rejected -> fallback to canonical serverUrl
        assertEquals(
            "https://mcp.example.com/api/v1/tools",
            selectResource(serverUrl, ProtectedResourceMetadata(resource = "https://evil.example.com/api")),
        )
        // Non-matching path prefix rejected -> fallback to canonical serverUrl
        assertEquals(
            "https://mcp.example.com/api/v1/tools",
            selectResource(serverUrl, ProtectedResourceMetadata(resource = "https://mcp.example.com/other")),
        )
        // Partial segment prefix (/ap is NOT a path prefix of /api) rejected
        assertEquals(
            "https://mcp.example.com/api/v1/tools",
            selectResource(serverUrl, ProtectedResourceMetadata(resource = "https://mcp.example.com/ap")),
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun oauthSupportsClientSecretBasicForExchangeAndRefresh() = runTest {
        val seenAuthHeaders = mutableListOf<String?>()
        val seenBodies = mutableListOf<String>()

        val client = HttpClient(MockEngine { req ->
            seenAuthHeaders += req.headers["Authorization"]
            seenBodies += (req.body as TextContent).text
            respond(
                content = """{"access_token":"tok-123","refresh_token":"ref-456","expires_in":3600}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        try {
            val meta = AuthorizationServerMetadata(
                issuer = "https://auth.example.com",
                authorizationEndpoint = "https://auth.example.com/authorize",
                tokenEndpoint = "https://auth.example.com/token",
                tokenEndpointAuthMethodsSupported = listOf("client_secret_basic"),
            )
            val clientInfo = OAuthClientInfo(clientId = "cid+1", clientSecret = "sec/2")
            val tok1 = exchangeOAuthCode(
                metadata = meta,
                clientInfo = clientInfo,
                code = "code-abc",
                codeVerifier = "verifier-xyz",
                redirectUri = "http://127.0.0.1:8765/callback",
                resource = "https://mcp.example.com",
                httpClient = client,
            )
            assertEquals("tok-123", tok1.accessToken)
            val tok2 = refreshOAuthTokens(
                metadata = meta,
                clientInfo = clientInfo,
                refreshToken = "ref-456",
                resource = "https://mcp.example.com",
                httpClient = client,
            )
            assertEquals("tok-123", tok2.accessToken)

            assertEquals(2, seenAuthHeaders.size)
            for (hdr in seenAuthHeaders) {
                assertNotNull(hdr)
                assertTrue(hdr.startsWith("Basic "))
                val decoded = Base64.decode(hdr.removePrefix("Basic ")).decodeToString()
                assertEquals("cid%2B1:sec%2F2", decoded)
            }
            for (body in seenBodies) {
                assertFalse("client_secret=" in body, "client_secret must not be sent in form body under client_secret_basic")
                assertFalse("client_id=" in body, "client_id must not be sent in form body under client_secret_basic")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun twoStageAndManualCallbackMcpOAuthFlowSucceedsAndRejectsBadState() = runTest {
        val store = InMemoryOAuthStateStore()
        val client = HttpClient(MockEngine { req ->
            when (req.url.encodedPath) {
                "/.well-known/oauth-protected-resource" -> respond(
                    content = """{"resource":"https://mcp.example.com","authorization_servers":["https://auth.example.com"]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "/.well-known/oauth-authorization-server" -> respond(
                    content = """{"issuer":"https://auth.example.com","authorization_endpoint":"https://auth.example.com/authorize","token_endpoint":"https://auth.example.com/token"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "/token" -> respond(
                    content = """{"access_token":"manual-access-token","refresh_token":"manual-refresh","expires_in":1800}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        })

        try {
            // 1. Split 2-stage flow
            val pending = beginMcpOAuthSignIn(
                stateKey = "srv|https://mcp.example.com",
                serverUrl = "https://mcp.example.com",
                store = store,
                redirectUri = "http://127.0.0.1:8765/callback",
                clientId = "my-client",
                httpClient = client,
            )
            assertTrue(pending.authorizationUrl.startsWith("https://auth.example.com/authorize?"))
            assertFailsWith<IllegalArgumentException> {
                completeMcpOAuthSignIn(
                    stateKey = "srv|https://mcp.example.com",
                    redirectUri = pending.redirectUri,
                    callbackInput = "http://127.0.0.1:8765/callback?code=abc&state=wrong-state",
                    store = store,
                    httpClient = client,
                )
            }
            val tokens = completeMcpOAuthSignIn(
                stateKey = "srv|https://mcp.example.com",
                redirectUri = pending.redirectUri,
                callbackInput = "http://127.0.0.1:8765/callback?code=abc&state=${pending.state}",
                store = store,
                httpClient = client,
            )
            assertEquals("manual-access-token", tokens.accessToken)

            // 2. Manual callback fallback in signInMcpOAuth
            var capturedAuthUrl = ""
            val manualTokens = signInMcpOAuth(
                serverName = "demo",
                stateKey = "demo|https://mcp.example.com",
                serverUrl = "https://mcp.example.com",
                store = store,
                clientId = "my-client",
                preferManualCallback = true,
                httpClient = client,
                onAuthorizationUrl = { capturedAuthUrl = it },
                onManualCallbackPrompt = { redirectUri ->
                    val stateParam = capturedAuthUrl.substringAfter("state=").substringBefore("&")
                    "$redirectUri?code=manual-code&state=$stateParam"
                },
            )
            assertEquals("manual-access-token", manualTokens.accessToken)
        } finally {
            client.close()
        }
    }
}
