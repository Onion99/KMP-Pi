package dev.pi.coding

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.auth.ApiKeyCredential
import dev.pi.ai.auth.AuthInteraction
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.GoogleVertexAuthHandler
import dev.pi.ai.auth.InMemoryCredentialStore
import dev.pi.ai.auth.LoginOptions
import dev.pi.ai.auth.ModelAuth
import dev.pi.ai.auth.OAuthAuthHandler
import dev.pi.ai.auth.OAuthCredential
import dev.pi.ai.auth.ProviderAuthDefinition
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.SimpleStreamOptions
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.ai.util.currentTimeMillis
import dev.pi.coding.cli.AuthTerminal
import dev.pi.coding.cli.parseDurationMs
import dev.pi.coding.cli.runAuthCli
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthCliTest {

    private class FakeTerminal(
        private val inputs: ArrayDeque<String> = ArrayDeque(),
        override val isInteractive: Boolean = true,
    ) : AuthTerminal {
        val out = StringBuilder()
        val err = StringBuilder()
        val openedUrls = mutableListOf<String>()

        override fun stdout(text: String) {
            out.append(text)
        }

        override fun stderr(text: String) {
            err.append(text)
        }

        override suspend fun readLine(prompt: String): String? = inputs.removeFirstOrNull()

        override suspend fun readSecret(prompt: String): String? = inputs.removeFirstOrNull()

        override fun openBrowser(url: String): Boolean {
            openedUrls += url
            return true
        }
    }

    @Test
    fun parseDurationMsHandlesCommonUnits() {
        assertEquals(30_000L, parseDurationMs("30s"))
        assertEquals(300_000L, parseDurationMs("5m"))
        assertEquals(3_600_000L, parseDurationMs("1h"))
        assertEquals(500L, parseDurationMs("500ms"))
        assertEquals(60_000L, parseDurationMs("60"))
        assertNull(parseDurationMs("invalid"))
    }

    @Test
    fun authCliLoginCheckPrintAndLogoutForGeminiAndGpt() = runTest {
        val store = InMemoryCredentialStore()
        val auth = AuthManager(credentialStore = store)

        // 1. Login to Gemini via alias `gemini`
        val loginTerm = FakeTerminal(ArrayDeque(listOf("AIza-cli-gemini-key")))
        assertEquals(0, runAuthCli(listOf("login", "gemini"), auth, terminal = loginTerm))
        assertTrue("Successfully logged in to google" in loginTerm.out.toString())

        // 2. Login to OpenAI via alias `gpt --api-key`
        val gptTerm = FakeTerminal(ArrayDeque(listOf("sk-cli-gpt-key")))
        assertEquals(0, runAuthCli(listOf("login", "gpt", "--api-key"), auth, terminal = gptTerm))
        assertTrue("Successfully logged in to openai" in gptTerm.out.toString())

        // 3. `auth check --provider gpt --json --credentials`
        val checkTerm = FakeTerminal()
        assertEquals(
            0,
            runAuthCli(listOf("check", "--provider", "gpt", "--json", "--credentials"), auth, terminal = checkTerm),
        )
        val checkJson = PiAiJson.parseToJsonElement(checkTerm.out.toString().trim()).jsonObject
        assertEquals("openai", checkJson["provider"]?.jsonPrimitive?.content)
        assertEquals("ready", checkJson["status"]?.jsonPrimitive?.content)
        assertEquals(true, checkJson["authenticated"]?.jsonPrimitive?.boolean)
        assertEquals("api_key", checkJson["authType"]?.jsonPrimitive?.content)
        assertEquals("sk-cli-gpt-key", checkJson["credentials"]?.jsonObject?.get("apiKey")?.jsonPrimitive?.content)

        // 4. `auth print-api-key --model gemini-2.5-pro`
        val printKeyTerm = FakeTerminal()
        assertEquals(0, runAuthCli(listOf("print-api-key", "--model", "gemini-2.5-pro"), auth, terminal = printKeyTerm))
        assertEquals("AIza-cli-gemini-key", printKeyTerm.out.toString().trim())

        // 5. `auth status`
        val statusTerm = FakeTerminal()
        assertEquals(0, runAuthCli(listOf("status"), auth, terminal = statusTerm))
        assertTrue("openai" in statusTerm.out.toString())
        assertTrue("google" in statusTerm.out.toString())

        // 6. `auth logout gemini` -> clears stored credential
        val logoutTerm = FakeTerminal()
        assertEquals(0, runAuthCli(listOf("logout", "gemini"), auth, terminal = logoutTerm))
        assertNull(store.read(KnownProvider.GOOGLE))
    }

    @Test
    fun authCliPrintBearerTokenRefreshesExpiringOAuthToken() = runTest {
        val store = InMemoryCredentialStore(
            mapOf(
                KnownProvider.OPENAI_CODEX to OAuthCredential(
                    access = "old_access_token",
                    refresh = "rt_1",
                    expires = currentTimeMillis() + 10_000L, // expires in 10s
                    accountId = "acct_1",
                ),
            ),
        )

        val stubOAuth = object : OAuthAuthHandler {
            override val name: String = "Stub Codex OAuth"
            override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential =
                error("not used")

            override suspend fun refresh(credential: OAuthCredential): OAuthCredential =
                credential.copy(
                    access = "fresh_access_token",
                    refresh = "rt_2",
                    expires = currentTimeMillis() + 3_600_000L,
                )

            override suspend fun toAuth(credential: OAuthCredential): ModelAuth =
                ModelAuth(
                    apiKey = credential.access,
                    headers = mapOf("chatgpt-account-id" to (credential.accountId ?: "")),
                )
        }

        val auth = AuthManager(
            credentialStore = store,
            providers = listOf(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENAI_CODEX,
                    name = "OpenAI Codex",
                    oauth = stubOAuth,
                ),
            ),
        )

        val term = FakeTerminal()
        // min-expiry 5m > remaining 10s -> triggers refresh
        val code = runAuthCli(
            listOf("print-bearer-token", "--provider", "codex", "--min-expiry", "5m"),
            auth,
            terminal = term,
        )
        assertEquals(0, code)
        assertEquals("fresh_access_token", term.out.toString().trim())
    }

    @Test
    fun agentSessionPropagatesAuthHeadersAndVertexProviderEnvToStreamFn() = runTest {
        val fs = InMemoryFileSystem()
        val store = InMemoryCredentialStore(
            mapOf(
                KnownProvider.GOOGLE_VERTEX to ApiKeyCredential(
                    key = null,
                    env = mapOf(
                        "GOOGLE_CLOUD_PROJECT" to "proj-demo",
                        "GOOGLE_CLOUD_LOCATION" to "us-central1",
                        "GOOGLE_APPLICATION_CREDENTIALS" to "/tmp/sa.json",
                    ),
                ),
                KnownProvider.OPENAI_CODEX to OAuthCredential(
                    access = "codex-access-99",
                    refresh = "codex-rt-99",
                    expires = currentTimeMillis() + 3_600_000L,
                    accountId = "acct_session_7",
                ),
            ),
        )
        val auth = AuthManager(
            credentialStore = store,
            providers = AuthManager.defaultProviderAuthDefinitions().map { def ->
                if (def.id == KnownProvider.GOOGLE_VERTEX) {
                    def.copy(apiKey = GoogleVertexAuthHandler(fileExists = { it == "/tmp/sa.json" }))
                } else def
            },
        )

        var capturedOpts: SimpleStreamOptions? = null
        val faux = FauxProvider(scope = this) { model, _, opts ->
            capturedOpts = opts
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage.empty(),
                stopReason = StopReason.STOP,
            )
        }

        // 1) Codex OAuth propagates Bearer access token + chatgpt-account-id header
        val codexModel = Model(
            id = "gpt-5.3-codex",
            name = "GPT-5.3 Codex",
            api = KnownApi.FAUX,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "",
        )
        val codexSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                model = codexModel,
                noTools = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                authManager = auth,
                streamFn = { m, ctx, opts -> faux.stream(m, ctx, opts) },
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        codexSession.prompt("Hi Codex")
        assertEquals("codex-access-99", capturedOpts?.apiKey)
        assertEquals("acct_session_7", capturedOpts?.headers?.get("chatgpt-account-id"))
        codexSession.dispose()

        // 2) Vertex AI ADC propagates providerEnv (project + location + service account path)
        capturedOpts = null
        val vertexModel = Model(
            id = "gemini-2.5-pro",
            name = "Gemini Vertex",
            api = KnownApi.FAUX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
        )
        val vertexSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                model = vertexModel,
                noTools = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                authManager = auth,
                streamFn = { m, ctx, opts -> faux.stream(m, ctx, opts) },
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        vertexSession.prompt("Hi Vertex")
        assertNotNull(capturedOpts)
        assertEquals("proj-demo", capturedOpts?.providerEnv?.get("GOOGLE_CLOUD_PROJECT"))
        assertEquals("us-central1", capturedOpts?.providerEnv?.get("GOOGLE_CLOUD_LOCATION"))
        assertEquals("/tmp/sa.json", capturedOpts?.providerEnv?.get("GOOGLE_APPLICATION_CREDENTIALS"))
        vertexSession.dispose()
    }

    @Test
    fun createAgentSessionAutoSelectsOAuthAuthenticatedModelAndSupportsCycling() = runTest {
        val fs = InMemoryFileSystem()
        val store = InMemoryCredentialStore(
            mapOf(
                KnownProvider.OPENAI_CODEX to OAuthCredential(
                    access = "codex-token",
                    refresh = "codex-refresh",
                    expires = currentTimeMillis() + 3_600_000L,
                ),
            ),
        )
        val auth = AuthManager(credentialStore = store)
        val unconfiguredModel = Model(
            id = "unconfigured-model",
            name = "Unconfigured",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = "unconfigured-provider",
            baseUrl = "https://example.invalid/v1",
        )
        val codexModel1 = Model(
            id = "gpt-5.3-codex",
            name = "GPT-5.3 Codex",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
        )
        val codexModel2 = Model(
            id = "gpt-5.4-codex",
            name = "GPT-5.4 Codex",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
        )
        val registry = ModelRegistry(initialModels = listOf(unconfiguredModel, codexModel1, codexModel2))

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                noTools = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                modelRegistry = registry,
                authManager = auth,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        try {
            assertEquals("gpt-5.3-codex", session.model.id)
            assertEquals(KnownProvider.OPENAI_CODEX, session.model.provider)
            val cycled = session.cycleModel()
            assertNotNull(cycled)
            assertEquals("gpt-5.4-codex", cycled.id)
        } finally {
            session.dispose()
        }
    }
}
