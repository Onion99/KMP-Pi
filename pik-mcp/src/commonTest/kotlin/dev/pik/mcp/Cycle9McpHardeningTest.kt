package dev.pik.mcp

import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.client.McpRequestOptions
import dev.pik.mcp.oauth.AuthorizationServerMetadata
import dev.pik.mcp.oauth.InMemoryOAuthStateStore
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.mcp.oauth.OAuthClientInfo
import dev.pik.mcp.oauth.completeMcpOAuthSignIn
import dev.pik.mcp.oauth.exchangeOAuthCode
import dev.pik.mcp.oauth.extractOrigin
import dev.pik.mcp.oauth.extractPath
import dev.pik.mcp.oauth.parseWwwAuthenticate
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpError
import dev.pik.mcp.protocol.McpHttpError
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cycle9McpHardeningTest {

    @Test
    fun streamableHttpFailsFastOn4xxAnd200MismatchedJsonRpcIdsInsteadOfHanging() = runTest {
        val engine = MockEngine { req ->
            val body = req.body.toByteArray().decodeToString()
            when {
                "\"method\":\"initialize\"" in body -> respond(
                    content = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$LATEST_PROTOCOL_VERSION","capabilities":{"tools":{}}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "\"method\":\"notifications/initialized\"" in body -> respond("", HttpStatusCode.Accepted)
                "\"name\":\"mismatch_400\"" in body -> respond(
                    // Gateway returns HTTP 400 with wrong JSON-RPC id (0 instead of client's id 2)
                    content = """{"jsonrpc":"2.0","id":0,"error":{"code":-32600,"message":"Bad gateway request"}}""",
                    status = HttpStatusCode.BadRequest,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "\"name\":\"matching_400\"" in body -> respond(
                    // Matching stringified numeric id on HTTP 400 resolves cleanly to McpError
                    content = """{"jsonrpc":"2.0","id":"3","error":{"code":-32602,"message":"Invalid arg"}}""",
                    status = HttpStatusCode.BadRequest,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "\"name\":\"mismatch_200\"" in body -> respond(
                    // HTTP 200 JSON response with mismatched id must fail fast instead of hanging
                    content = """{"jsonrpc":"2.0","id":999,"result":{"content":[]}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("", HttpStatusCode.Accepted)
            }
        }
        val httpClient = HttpClient(engine)
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.test/rpc",
                httpClient = httpClient,
                openGetStream = false,
            ),
        )
        val client = McpClient(McpClientOptions(requestTimeoutMs = 30_000L))
        client.connect(transport)

        // 1. 400 with mismatched ID must throw McpHttpError immediately (NOT hang for 30s!)
        val err400 = withContext(Dispatchers.Default) {
            withTimeout(2_000L) {
                assertFailsWith<McpHttpError> {
                    client.callTool("mismatch_400", buildJsonObject {}, McpRequestOptions(timeoutMs = 30_000L))
                }
            }
        }
        assertEquals(400, err400.status)

        // 2. 400 with matching (normalized) ID emits JsonRpcErrorResponse -> McpError
        val mcpErr = withContext(Dispatchers.Default) {
            withTimeout(2_000L) {
                assertFailsWith<McpError> {
                    client.callTool("matching_400", buildJsonObject {}, McpRequestOptions(timeoutMs = 30_000L))
                }
            }
        }
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, mcpErr.code)
        assertEquals("Invalid arg", mcpErr.message)

        // 3. 200 JSON with mismatched ID fails fast with McpHttpError instead of hanging
        val err200 = withContext(Dispatchers.Default) {
            withTimeout(2_000L) {
                assertFailsWith<McpHttpError> {
                    client.callTool("mismatch_200", buildJsonObject {}, McpRequestOptions(timeoutMs = 30_000L))
                }
            }
        }
        assertEquals(200, err200.status)

        // 4. 400 JSON-RPC error on a notification must throw McpHttpError rather than silently succeeding
        val notifClient = HttpClient(MockEngine {
            respond(
                content = """{"jsonrpc":"2.0","id":0,"error":{"code":-32600,"message":"Bad notif"}}""",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val notifTransport = StreamableHttpTransport(
            StreamableHttpTransportOptions(url = "https://mcp.test/rpc", httpClient = notifClient, openGetStream = false, scope = this),
        )
        notifTransport.start()
        assertFailsWith<McpHttpError> {
            notifTransport.send(JsonRpcNotification(method = "notifications/test"))
        }
        notifTransport.close()
        notifClient.close()

        client.close()
        httpClient.close()
    }

    @Test
    fun mcpOAuthFixesExtractOriginMultiChallengeWwwAuthStateBeforeErrorSsrfAndSanitization() = runTest {
        // 1. extractOrigin & extractPath strip query & fragment even without a path slash
        assertEquals("https://mcp.example.com", extractOrigin("https://mcp.example.com?foo=bar"))
        assertEquals("https://mcp.example.com", extractOrigin("https://mcp.example.com#section"))
        assertEquals("https://mcp.example.com:8443", extractOrigin("https://mcp.example.com:8443?x=1"))
        assertEquals("https://mcp.example.com", extractOrigin("https://mcp.example.com/v1/mcp?x=1"))
        assertEquals("/", extractPath("https://mcp.example.com?redirect=https://evil.com/pwn"))
        assertEquals("/", extractPath("https://mcp.example.com#frag/path"))
        assertEquals("/v1/mcp", extractPath("https://mcp.example.com/v1/mcp?x=/bar"))

        // 2. Multi-challenge WWW-Authenticate prefers Bearer and preserves all parameters
        val multi1 = assertNotNull(
            parseWwwAuthenticate(
                """DPoP algs="ES256", Bearer realm="mcp", error="insufficient_scope", scope="mcp:read mcp:write", resource_metadata="https://mcp.example.com/.well-known/oauth-protected-resource"""",
            ),
        )
        assertEquals("Bearer", multi1.scheme)
        assertEquals("insufficient_scope", multi1.error)
        assertEquals("mcp:read mcp:write", multi1.scope)
        assertEquals("https://mcp.example.com/.well-known/oauth-protected-resource", multi1.resourceMetadata)

        val multi2 = assertNotNull(
            parseWwwAuthenticate("""Basic realm="admin", Bearer error="invalid_token", error_description="expired""""),
        )
        assertEquals("Bearer", multi2.scheme)
        assertEquals("invalid_token", multi2.error)
        assertEquals("expired", multi2.errorDescription)

        // 3. completeMcpOAuthSignIn enforces CSRF state BEFORE error even when state is omitted
        val store = InMemoryOAuthStateStore()
        store.save(
            "srv",
            McpOAuthState(
                serverUrl = "https://mcp.example.com/rpc",
                clientInfo = OAuthClientInfo("cid-1"),
                codeVerifier = "verifier-1",
                oauthState = "expected-state-123",
                redirectUri = "http://127.0.0.1:8765/callback",
                authServerMetadata = AuthorizationServerMetadata(
                    issuer = "https://auth.example.com",
                    authorizationEndpoint = "https://auth.example.com/authorize",
                    tokenEndpoint = "https://auth.example.com/token",
                ),
            ),
        )
        val noStateErr = assertFailsWith<IllegalArgumentException> {
            completeMcpOAuthSignIn(
                stateKey = "srv",
                redirectUri = "http://127.0.0.1:8765/callback",
                callbackInput = "error=spoofed&error_description=%1B%5B31mINJECTED",
                store = store,
            )
        }
        assertTrue("state mismatch" in noStateErr.message.orEmpty().lowercase())

        // Valid state + ANSI error description is sanitized cleanly
        val validStateErr = assertFailsWith<IllegalStateException> {
            completeMcpOAuthSignIn(
                stateKey = "srv",
                redirectUri = "http://127.0.0.1:8765/callback",
                callbackInput = "state=expected-state-123&error=access_denied&error_description=%1B%5B31mdenied%0Ahere",
                store = store,
            )
        }
        assertFalse("\u001B" in validStateErr.message.orEmpty())
        assertTrue("access_denied" in validStateErr.message.orEmpty())

        // 4. Stored remote server state with tampered loopback tokenEndpoint is rejected (SSRF guard)
        store.save(
            "tampered",
            McpOAuthState(
                serverUrl = "https://mcp.example.com/rpc",
                clientInfo = OAuthClientInfo("cid-1"),
                codeVerifier = "verifier-1",
                oauthState = "st-1",
                redirectUri = "http://127.0.0.1:8765/callback",
                authServerMetadata = AuthorizationServerMetadata(
                    issuer = "https://auth.example.com",
                    authorizationEndpoint = "https://auth.example.com/authorize",
                    tokenEndpoint = "http://127.0.0.1:9222/token",
                ),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            completeMcpOAuthSignIn(
                stateKey = "tampered",
                redirectUri = "http://127.0.0.1:8765/callback",
                callbackInput = "code=abc&state=st-1",
                store = store,
            )
        }

        // 5. Token endpoint HTTP error sanitizes ANSI & redacts echoed secrets (including JSON-quoted & Bearer)
        val errHttp = HttpClient(MockEngine {
            respond(
                content = "\u001B[31m{\"client_secret\":\"my_secret_999\",\"access_token\":\"tok_secret_888\"} raw=my_secret_999 Bearer bearer_tok_secret_777",
                status = HttpStatusCode.BadRequest,
            )
        })
        val tokenErr = assertFailsWith<IllegalStateException> {
            exchangeOAuthCode(
                metadata = AuthorizationServerMetadata(
                    issuer = "https://auth.example.com",
                    authorizationEndpoint = "https://auth.example.com/authorize",
                    tokenEndpoint = "https://auth.example.com/token",
                ),
                clientInfo = OAuthClientInfo("cid-1", "my_secret_999"),
                code = "c1",
                codeVerifier = "v1",
                redirectUri = "http://127.0.0.1:8765/callback",
                resource = "https://mcp.example.com/rpc",
                httpClient = errHttp,
            )
        }
        val tMsg = tokenErr.message.orEmpty()
        assertFalse("\u001B" in tMsg)
        assertFalse("my_secret_999" in tMsg)
        assertFalse("tok_secret_888" in tMsg)
        assertFalse("bearer_tok_secret_777" in tMsg)
        errHttp.close()
    }
}
