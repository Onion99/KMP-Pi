package dev.pi.ai

import dev.pi.ai.api.ApiRegistry
import dev.pi.ai.auth.ApiKeyCredential
import dev.pi.ai.auth.AuthCheckStatus
import dev.pi.ai.auth.AuthEvent
import dev.pi.ai.auth.AuthInteraction
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.AuthPrompt
import dev.pi.ai.auth.AuthType
import dev.pi.ai.auth.GoogleVertexAuthHandler
import dev.pi.ai.auth.InMemoryCredentialStore
import dev.pi.ai.auth.OAuthCredential
import dev.pi.ai.auth.OpenAiChatGptOAuthHandler
import dev.pi.ai.auth.OpenAiCodexOAuthHandler
import dev.pi.ai.auth.ProviderAuthDefinition
import dev.pi.ai.auth.constantTimeEquals
import dev.pi.ai.auth.extractChatGptAccountIdFromJwt
import dev.pi.ai.auth.generatePkce
import dev.pi.ai.auth.isSafeBrowserUrl
import dev.pi.ai.auth.parseChatGptManualCallback
import dev.pi.ai.auth.parseCodexManualInput
import dev.pi.ai.auth.renderOAuthCallbackHtml
import dev.pi.ai.auth.requireLoopbackOAuthHost
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.Context
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.SimpleStreamOptions
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Tool
import dev.pi.ai.model.UserMessage
import dev.pi.ai.model.availableThinkingLevels
import dev.pi.ai.util.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthManagerTest {

    private class ScriptedInteraction(
        private val answers: ArrayDeque<String>,
    ) : AuthInteraction {
        val events = mutableListOf<AuthEvent>()
        val prompts = mutableListOf<AuthPrompt>()

        override suspend fun prompt(prompt: AuthPrompt): String {
            prompts += prompt
            return answers.removeFirstOrNull() ?: ""
        }

        override fun notify(event: AuthEvent) {
            events += event
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun fakeCodexJwt(accountId: String): String {
        val header = Base64.UrlSafe.encode("""{"alg":"RS256","typ":"JWT"}""".encodeToByteArray()).trimEnd('=')
        val payload = Base64.UrlSafe.encode(
            """{"sub":"user_1","https://api.openai.com/auth":{"chatgpt_account_id":"$accountId"}}""".encodeToByteArray(),
        ).trimEnd('=')
        return "$header.$payload.sig"
    }

    @Test
    fun pkceAndJwtAccountExtractionWork() {
        val pkce1 = generatePkce()
        val pkce2 = generatePkce()
        assertTrue(pkce1.verifier.length >= 43)
        assertTrue(pkce1.challenge.isNotEmpty())
        assertFalse('=' in pkce1.verifier)
        assertFalse('=' in pkce1.challenge)
        assertNotEquals(pkce1.verifier, pkce2.verifier)

        val jwt = fakeCodexJwt("acct_codex_123")
        assertEquals("acct_codex_123", extractChatGptAccountIdFromJwt(jwt))
        assertNull(extractChatGptAccountIdFromJwt("not-a-jwt"))
    }

    @Test
    fun providerAliasesAndGeminiApiKeyLoginLogoutWork() = runTest {
        val store = InMemoryCredentialStore()
        val auth = AuthManager(credentialStore = store)

        assertEquals(KnownProvider.OPENAI, auth.resolveProviderId("gpt"))
        assertEquals(KnownProvider.OPENAI, auth.resolveProviderId("chatgpt"))
        assertEquals(KnownProvider.OPENAI_CODEX, auth.resolveProviderId("codex"))
        assertEquals(KnownProvider.GOOGLE, auth.resolveProviderId("gemini"))
        assertEquals(KnownProvider.GOOGLE_VERTEX, auth.resolveProviderId("vertex"))

        val interaction = ScriptedInteraction(ArrayDeque(listOf("AIza-test-gemini-key")))
        val (def, saved) = auth.login("gemini", interaction)
        assertEquals(KnownProvider.GOOGLE, def.id)
        val savedKey = assertIs<ApiKeyCredential>(saved)
        assertEquals("AIza-test-gemini-key", savedKey.key)

        // Stored credential wins over env override
        val resolved = auth.resolveAuth("google", envOverride = mapOf("GEMINI_API_KEY" to "env-fallback-key"))
        assertNotNull(resolved)
        assertEquals("AIza-test-gemini-key", resolved.auth.apiKey)
        assertEquals(AuthType.API_KEY, resolved.authType)
        assertEquals("stored credential", resolved.source)

        val check = auth.checkAuth("gemini")
        assertEquals(AuthCheckStatus.READY, check.status)
        assertEquals(KnownProvider.GOOGLE, check.provider)

        assertTrue(auth.logout("gemini"))
        assertNull(store.read(KnownProvider.GOOGLE))

        // After logout, falls back to env var
        val envResolved = auth.resolveAuth("google", envOverride = mapOf("GEMINI_API_KEY" to "env-fallback-key"))
        assertNotNull(envResolved)
        assertEquals("env-fallback-key", envResolved.auth.apiKey)
        assertEquals("GEMINI_API_KEY", envResolved.source)
    }

    @Test
    fun googleVertexSupportsApiKeyAndServiceAccountModes() = runTest {
        val store = InMemoryCredentialStore()
        val vertexDef = ProviderAuthDefinition(
            id = KnownProvider.GOOGLE_VERTEX,
            name = "Google Vertex AI",
            apiKey = GoogleVertexAuthHandler(fileExists = { path -> path == "/tmp/sa.json" }),
        )
        val auth = AuthManager(credentialStore = store, providers = listOf(vertexDef))

        // 1) Service Account mode with project + location + service account JSON path
        val saInteraction = ScriptedInteraction(
            ArrayDeque(listOf("service-account", "my-gcp-project", "us-central1", "/tmp/sa.json")),
        )
        auth.login("vertex", saInteraction)
        val saRes = auth.resolveAuth("google-vertex")
        assertNotNull(saRes)
        assertNull(saRes.auth.apiKey)
        assertEquals("my-gcp-project", saRes.env?.get("GOOGLE_CLOUD_PROJECT"))
        assertEquals("us-central1", saRes.env?.get("GOOGLE_CLOUD_LOCATION"))
        assertEquals("/tmp/sa.json", saRes.env?.get("GOOGLE_APPLICATION_CREDENTIALS"))

        // 2) Vertex Express API key mode
        val keyInteraction = ScriptedInteraction(ArrayDeque(listOf("api-key", "vertex-api-key-123")))
        auth.login("google-vertex", keyInteraction)
        val keyRes = auth.resolveAuth("google-vertex")
        assertNotNull(keyRes)
        assertEquals(AuthType.API_KEY, keyRes.authType)
        assertEquals("vertex-api-key-123", keyRes.auth.apiKey)
    }

    @Test
    fun openAiChatGptOAuthExchangeAndRefreshWork() = runTest {
        var refreshCalled = false
        val mockClient = HttpClient(MockEngine { req ->
            val url = req.url.toString()
            val body = req.body.toByteArray().decodeToString()
            when {
                url.endsWith("/oauth/token") && "grant_type=authorization_code" in body -> {
                    assertTrue("client_id=dyn_client_42" in body)
                    assertTrue("code=auth_code_99" in body)
                    respond(
                        content = """{
                            "access_token": "oa_access_1",
                            "refresh_token": "oa_refresh_1",
                            "id_token": "hdr.pay.sig",
                            "scope": "openid offline_access chatgpt.tokens.use.direct",
                            "expires_in": 3600
                        }""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                url.endsWith("/oauth/token") && "grant_type=refresh_token" in body -> {
                    refreshCalled = true
                    assertTrue("refresh_token=oa_refresh_1" in body)
                    respond(
                        content = """{
                            "access_token": "oa_access_refreshed",
                            "refresh_token": "oa_refresh_2",
                            "scope": "openid offline_access chatgpt.tokens.use.direct",
                            "expires_in": 7200
                        }""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                else -> respond("unexpected $url", HttpStatusCode.BadRequest)
            }
        })

        val store = InMemoryCredentialStore()
        val handler = OpenAiChatGptOAuthHandler(
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            tokenUrl = "https://mock.auth/oauth/token",
            enableLocalCallbackServer = false,
        )
        val auth = AuthManager(
            credentialStore = store,
            providers = listOf(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENAI,
                    name = "OpenAI",
                    oauth = handler,
                ),
            ),
            deviceIdProvider = { "11111111-2222-3333-4444-555555555555" },
        )

        val dynamicInteraction = object : AuthInteraction {
            var lastAuthUrl: String = ""
            override fun notify(event: AuthEvent) {
                if (event is AuthEvent.AuthUrl) lastAuthUrl = event.url
            }

            override suspend fun prompt(prompt: AuthPrompt): String {
                val state = lastAuthUrl.substringAfter("state=").substringBefore('&')
                return "http://127.0.0.1:1455/auth/callback?code=auth_code_99&state=$state&client_id=dyn_client_42"
            }
        }

        val (_, cred) = auth.login(KnownProvider.OPENAI, dynamicInteraction)
        val oauth = assertIs<OAuthCredential>(cred)
        assertEquals("oa_access_1", oauth.access)
        assertEquals("dyn_client_42", oauth.clientId)
        assertTrue("code_challenge_method=S256" in dynamicInteraction.lastAuthUrl)
        assertTrue("client_id=dynamic_agent_client" in dynamicInteraction.lastAuthUrl)

        // Force expiry in store, then verify resolveAuth automatically refreshes and persists new token
        store.modify(KnownProvider.OPENAI) { oauth.copy(expires = currentTimeMillis() - 1000L) }
        val refreshed = auth.resolveAuth(KnownProvider.OPENAI)
        assertTrue(refreshCalled)
        assertNotNull(refreshed)
        assertEquals("oa_access_refreshed", refreshed.auth.apiKey)
        assertEquals(AuthType.OAUTH, refreshed.authType)
        val persisted = assertIs<OAuthCredential>(store.read(KnownProvider.OPENAI))
        assertEquals("oa_refresh_2", persisted.refresh)

        mockClient.close()
    }

    @Test
    fun openAiCodexDeviceCodeFlowAndHeaderPropagationWork() = runTest {
        val jwt1 = fakeCodexJwt("acct_codex_first")
        val jwt2 = fakeCodexJwt("acct_codex_refreshed")
        var pollAttempts = 0

        val mockClient = HttpClient(MockEngine { req ->
            val url = req.url.toString()
            val body = req.body.toByteArray().decodeToString()
            when {
                url.endsWith("/deviceauth/usercode") -> respond(
                    content = """{"device_auth_id":"da_1","user_code":"ABCD-1234","interval":"0"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                url.endsWith("/deviceauth/token") -> {
                    pollAttempts++
                    if (pollAttempts == 1) {
                        respond("pending", HttpStatusCode.Forbidden)
                    } else {
                        respond(
                            content = """{"authorization_code":"dev_code_1","code_verifier":"dev_verifier_1"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
                url.endsWith("/oauth/token") && "grant_type=authorization_code" in body -> respond(
                    content = """{"access_token":"$jwt1","refresh_token":"codex_rt_1","expires_in":3600}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                url.endsWith("/oauth/token") && "grant_type=refresh_token" in body -> respond(
                    content = """{"access_token":"$jwt2","refresh_token":"codex_rt_2","expires_in":3600}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("unexpected $url", HttpStatusCode.BadRequest)
            }
        })

        val store = InMemoryCredentialStore()
        val codexHandler = OpenAiCodexOAuthHandler(
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            tokenUrl = "https://mock.codex/oauth/token",
            deviceUserCodeUrl = "https://mock.codex/deviceauth/usercode",
            deviceTokenUrl = "https://mock.codex/deviceauth/token",
        )
        val auth = AuthManager(
            credentialStore = store,
            providers = listOf(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENAI_CODEX,
                    name = "OpenAI Codex",
                    oauth = codexHandler,
                ),
            ),
        )

        val interaction = ScriptedInteraction(ArrayDeque(listOf("device_code")))
        auth.login("codex", interaction)
        assertTrue(interaction.events.any { it is AuthEvent.DeviceCode && it.userCode == "ABCD-1234" })
        assertEquals(2, pollAttempts)

        val resolved = auth.resolveAuth("openai-codex")
        assertNotNull(resolved)
        assertEquals(jwt1, resolved.auth.apiKey)
        assertEquals("acct_codex_first", resolved.auth.headers?.get("chatgpt-account-id"))

        // Verify refresh updates accountId header too
        val stored = assertIs<OAuthCredential>(store.read(KnownProvider.OPENAI_CODEX))
        store.modify(KnownProvider.OPENAI_CODEX) { stored.copy(expires = currentTimeMillis() - 5000L) }
        val refreshed = auth.resolveAuth("codex")
        assertNotNull(refreshed)
        assertEquals(jwt2, refreshed.auth.apiKey)
        assertEquals("acct_codex_refreshed", refreshed.auth.headers?.get("chatgpt-account-id"))

        mockClient.close()
    }

    @Test
    fun openAiCodexResponsesApiSendsCodexHeadersAndStreams() = runTest {
        val jwt = fakeCodexJwt("acct_live_9")
        var capturedUrl = ""
        var capturedAccountId: String? = null
        var capturedBeta: String? = null
        var capturedStore: Boolean? = null

        val sseBody = listOf(
            """data: {"type":"response.created","response":{"id":"resp_codex_1","model":"gpt-5.3-codex"}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"m1"}}""",
            """data: {"type":"response.output_text.delta","delta":"Codex "}""",
            """data: {"type":"response.output_text.delta","delta":"ready"}""",
            """data: {"type":"response.output_text.done","text":"Codex ready"}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":15,"output_tokens":5,"total_tokens":20}}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine { req ->
            capturedUrl = req.url.toString()
            capturedAccountId = req.headers["chatgpt-account-id"]
            capturedBeta = req.headers["OpenAI-Beta"]
            val bodyJson = PiAiJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
            capturedStore = bodyJson["store"]?.jsonPrimitive?.booleanOrNull
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })

        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            id = "gpt-5.3-codex",
            name = "GPT-5.3 Codex",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://mock.chatgpt.com/backend-api",
        )
        val msg = registry.complete(
            model,
            Context(systemPrompt = "Code carefully", messages = listOf(UserMessage("Ping"))),
            SimpleStreamOptions(apiKey = jwt),
        )

        assertEquals("https://mock.chatgpt.com/backend-api/codex/responses", capturedUrl)
        assertEquals("acct_live_9", capturedAccountId)
        assertEquals("responses=experimental", capturedBeta)
        assertEquals(false, capturedStore)
        assertEquals(StopReason.STOP, msg.stopReason)
        assertEquals("Codex ready", msg.textContent())
        assertEquals("resp_codex_1", msg.responseId)
        client.close()
    }

    @Test
    fun modelRegistryRecognizesStoredOAuthAndVertexAdcViaAuthManager() = runTest {
        val store = InMemoryCredentialStore()
        val auth = AuthManager(
            credentialStore = store,
            providers = AuthManager.defaultProviderAuthDefinitions().map { def ->
                if (def.id == KnownProvider.GOOGLE_VERTEX) {
                    def.copy(apiKey = GoogleVertexAuthHandler(fileExists = { it == "/tmp/adc.json" }))
                } else def
            },
        )
        val codexModel = Model(
            id = "gpt-5.3-codex",
            name = "GPT-5.3 Codex",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
        )
        val vertexModel = Model(
            id = "gemini-2.5-pro",
            name = "Gemini 2.5 Pro (Vertex)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
        )
        val registry = ModelRegistry(
            initialModels = listOf(codexModel, vertexModel),
            authAvailabilityChecker = auth::isProviderConfiguredSync,
        )

        assertFalse(registry.isProviderAvailable(KnownProvider.OPENAI_CODEX))
        assertFalse(registry.isProviderAvailable(KnownProvider.GOOGLE_VERTEX))
        assertTrue(registry.getAvailable().isEmpty())

        store.modify(KnownProvider.OPENAI_CODEX) {
            OAuthCredential(
                access = "codex-access",
                refresh = "codex-refresh",
                expires = currentTimeMillis() + 3_600_000L,
            )
        }
        assertTrue(registry.isProviderAvailable(KnownProvider.OPENAI_CODEX))
        assertEquals(listOf(codexModel), registry.getAvailable())

        store.modify(KnownProvider.GOOGLE_VERTEX) {
            ApiKeyCredential(
                key = null,
                env = mapOf(
                    "GOOGLE_CLOUD_PROJECT" to "demo-proj",
                    "GOOGLE_CLOUD_LOCATION" to "us-central1",
                    "GOOGLE_APPLICATION_CREDENTIALS" to "/tmp/adc.json",
                ),
            )
        }
        assertTrue(registry.isProviderAvailable(KnownProvider.GOOGLE_VERTEX))
        assertEquals(listOf(codexModel, vertexModel), registry.getAvailable())

        assertTrue(auth.logout(KnownProvider.OPENAI_CODEX))
        assertFalse(registry.isProviderAvailable(KnownProvider.OPENAI_CODEX))
        assertEquals(listOf(vertexModel), registry.getAvailable())
    }

    @Test
    fun oauthSecurityHelpersEscapeHtmlValidateLoopbackAndCompareConstantTime() {
        val html = renderOAuthCallbackHtml("Err <1>", "<img src=x onerror=\"alert('pwn')\" & />")
        assertFalse("<img" in html)
        assertFalse("<1>" in html)
        assertTrue("&lt;img src=x onerror=&quot;alert(&#39;pwn&#39;)&quot; &amp; /&gt;" in html)

        requireLoopbackOAuthHost("127.0.0.1")
        requireLoopbackOAuthHost("localhost")
        requireLoopbackOAuthHost("::1")
        requireLoopbackOAuthHost("[::1]")
        assertFailsWith<IllegalArgumentException> { requireLoopbackOAuthHost("0.0.0.0") }
        assertFailsWith<IllegalArgumentException> { requireLoopbackOAuthHost("192.168.1.5") }
        assertFailsWith<IllegalArgumentException> { requireLoopbackOAuthHost("example.com") }

        assertTrue(constantTimeEquals("secret_state_123", "secret_state_123"))
        assertFalse(constantTimeEquals("secret_state_123", "secret_state_124"))
        assertFalse(constantTimeEquals("secret_state_123", "secret_state_12"))
        assertFalse(constantTimeEquals("secret_state_123", null))

        assertTrue(isSafeBrowserUrl("https://auth.openai.com/authorize"))
        assertTrue(isSafeBrowserUrl("http://127.0.0.1:1455/callback"))
        assertFalse(isSafeBrowserUrl("javascript:alert(1)"))
        assertFalse(isSafeBrowserUrl("file:///etc/passwd"))

        // Spoofed redirect prefix (e.g. callback.evil.com) and state mismatch must be rejected
        assertFailsWith<IllegalArgumentException> {
            parseChatGptManualCallback("http://127.0.0.1:1455/auth/callback.evil.com?code=abc&state=st1", "st1")
        }
        assertFailsWith<IllegalArgumentException> {
            parseChatGptManualCallback("http://127.0.0.1:1455/auth/callback?code=abc&state=wrong", "st1")
        }
        val validCb = parseChatGptManualCallback("http://127.0.0.1:1455/auth/callback?code=abc&state=st1", "st1")
        assertEquals("abc", validCb["code"])
        assertFailsWith<IllegalStateException> {
            parseCodexManualInput("http://localhost:1455/auth/callback?code=abc&state=wrong", "st1")
        }
    }

    @Test
    fun zaiAndZaiCodingCnApiKeyLoginAliasesCatalogAndWireCompatWork() = runTest {
        val store = InMemoryCredentialStore()
        val auth = AuthManager(credentialStore = store)

        // 1. Aliases map cleanly to zai (global) and zai-coding-cn (China)
        assertEquals(KnownProvider.ZAI, auth.resolveProviderId("zai"))
        assertEquals(KnownProvider.ZAI, auth.resolveProviderId("glm"))
        assertEquals(KnownProvider.ZAI, auth.resolveProviderId("z-ai"))
        assertEquals(KnownProvider.ZAI, auth.resolveProviderId("z.ai"))
        assertEquals(KnownProvider.ZAI, auth.resolveProviderId("zai-coding-plan"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("zai-coding-cn"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("glm-cn"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("zhipu"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("zhipuai"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("bigmodel"))
        assertEquals(KnownProvider.ZAI_CODING_CN, auth.resolveProviderId("zai-cn"))

        // 2. Interactive login notifies endpoint info and saves ApiKeyCredential
        val cnInteraction = ScriptedInteraction(ArrayDeque(listOf("cn-glm-key-123")))
        val (cnDef, cnCred) = auth.login("zhipu", cnInteraction)
        assertEquals(KnownProvider.ZAI_CODING_CN, cnDef.id)
        assertEquals("cn-glm-key-123", assertIs<ApiKeyCredential>(cnCred).key)
        assertTrue(
            cnInteraction.events.any { it is AuthEvent.Info && "open.bigmodel.cn/api/coding/paas/v4" in it.message },
            "China GLM login should display endpoint guidance",
        )

        // Stored credential wins over env override; logout falls back to ZAI_CODING_CN_API_KEY
        val cnResolved = auth.resolveAuth("bigmodel", envOverride = mapOf("ZAI_CODING_CN_API_KEY" to "env-cn-key"))
        assertEquals("cn-glm-key-123", cnResolved?.auth?.apiKey)
        assertEquals("stored credential", cnResolved?.source)
        assertEquals(AuthCheckStatus.READY, auth.checkAuth("glm-cn").status)

        // 3. BuiltInModels & ModelRegistry prefer authenticated region for bare `glm-5.4`
        val registry = ModelRegistry(authAvailabilityChecker = auth::isProviderConfiguredSync)
        assertTrue(BuiltInModels.zai.map { it.id }.containsAll(listOf("glm-5.4", "glm-5.3", "glm-5.3-flash")))
        assertTrue(BuiltInModels.zaiCodingCn.map { it.id }.containsAll(listOf("glm-5.4", "glm-5.3", "glm-5.3-flash")))
        val resolvedBare = registry.resolve("glm-5.4")
        assertNotNull(resolvedBare)
        assertEquals(KnownProvider.ZAI_CODING_CN, resolvedBare.provider)
        assertEquals("https://open.bigmodel.cn/api/coding/paas/v4", resolvedBare.baseUrl)
        assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX), availableThinkingLevels(resolvedBare))

        // Custom/older model ID under zai-coding-cn gets default China coding plan baseUrl
        val customGlm = registry.resolve("zai-coding-cn/glm-4.7")
        assertNotNull(customGlm)
        assertEquals("https://open.bigmodel.cn/api/coding/paas/v4", customGlm.baseUrl)

        assertTrue(auth.logout("zhipu"))
        assertNull(store.read(KnownProvider.ZAI_CODING_CN))
        val envFallback = auth.resolveAuth("zai-coding-cn", envOverride = mapOf("ZAI_CODING_CN_API_KEY" to "env-cn-key"))
        assertEquals("env-cn-key", envFallback?.auth?.apiKey)
        assertEquals("ZAI_CODING_CN_API_KEY", envFallback?.source)

        // Global ZAI login
        val globalInteraction = ScriptedInteraction(ArrayDeque(listOf("global-glm-key-456")))
        val (globalDef, globalCred) = auth.login("zai", globalInteraction)
        assertEquals(KnownProvider.ZAI, globalDef.id)
        assertEquals("global-glm-key-456", assertIs<ApiKeyCredential>(globalCred).key)
        assertTrue(
            globalInteraction.events.any { it is AuthEvent.Info && "api.z.ai/api/coding/paas/v4" in it.message },
            "Global GLM login should display endpoint guidance",
        )
        assertEquals(KnownProvider.ZAI, registry.resolve("glm-5.4")?.provider)

        // 4. OpenAiCompletionsApi (Ktor) emits Z.AI thinking, reasoning_effort, tool_stream, and max_tokens
        val capturedPayloads = mutableListOf<kotlinx.serialization.json.JsonObject>()
        val sse = listOf(
            """data: {"id":"cmpl-glm-1","model":"glm-5.4","choices":[{"index":0,"delta":{"reasoning_content":"step 1"},"finish_reason":null}]}""",
            """data: {"id":"cmpl-glm-1","model":"glm-5.4","choices":[{"index":0,"delta":{"content":"hello"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
        val mockClient = HttpClient(MockEngine { req ->
            capturedPayloads += PiAiJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
            respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        try {
            val apiRegistry = ApiRegistry(httpClient = mockClient, scope = this, useOfficialSdks = false)
            val glmModel = BuiltInModels.zai.first { it.id == "glm-5.4" }
            val pingTool = Tool(
                name = "ping",
                description = "Ping",
                parameters = buildJsonObject { put("type", "object") },
            )

            // Reasoning MEDIUM clamps to HIGH + tools enables tool_stream=true
            val msg1 = apiRegistry.complete(
                glmModel,
                Context(messages = listOf(UserMessage("hi")), tools = listOf(pingTool)),
                SimpleStreamOptions(apiKey = "global-glm-key-456", reasoning = ThinkingLevel.MEDIUM),
            )
            assertEquals("hello", msg1.textContent())
            assertEquals("step 1", msg1.thinkingContent())
            val req1 = capturedPayloads[0]
            assertEquals(true, req1["tool_stream"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("enabled", req1["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertEquals(false, req1["thinking"]?.jsonObject?.get("clear_thinking")?.jsonPrimitive?.booleanOrNull)
            assertEquals("high", req1["reasoning_effort"]?.jsonPrimitive?.content)
            assertNotNull(req1["max_tokens"])
            assertNull(req1["max_completion_tokens"])

            // Reasoning OFF without tools -> thinking.type=disabled, no reasoning_effort, no tool_stream
            apiRegistry.complete(
                glmModel,
                Context(messages = listOf(UserMessage("hi"))),
                SimpleStreamOptions(apiKey = "global-glm-key-456", reasoning = ThinkingLevel.OFF),
            )
            val req2 = capturedPayloads[1]
            assertEquals("disabled", req2["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertNull(req2["reasoning_effort"])
            assertNull(req2["tool_stream"])
        } finally {
            mockClient.close()
        }
    }
}
