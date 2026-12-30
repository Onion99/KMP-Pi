package dev.pik.ai.auth

import dev.pik.ai.model.KnownProvider
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getEnv
import kotlinx.coroutines.CancellationException

private const val DEFAULT_OAUTH_MIN_VALIDITY_MS: Long = 5 * 60 * 1000L
private const val MAX_OAUTH_VALIDITY_WINDOW_MS: Long = 365L * 24L * 60L * 60L * 1000L
private const val VERTEX_DEFAULT_ADC_PATH: String = "~/.config/gcloud/application_default_credentials.json"

/**
 * Standard API-key handler: stored credential wins over environment variables.
 */
public class EnvApiKeyAuthHandler(
    override val name: String,
    private val envVars: List<String>,
    private val infoMessage: String? = null,
    private val links: List<Pair<String, String>> = emptyList(),
) : ApiKeyAuthHandler {
    override suspend fun login(interaction: AuthInteraction): ApiKeyCredential {
        if (!infoMessage.isNullOrBlank() || links.isNotEmpty()) {
            interaction.notify(AuthEvent.Info(message = infoMessage.orEmpty(), links = links))
        }
        val key = interaction.prompt(AuthPrompt.Secret("Enter $name")).trim()
        require(key.isNotEmpty()) { "$name cannot be empty" }
        return ApiKeyCredential(key = key)
    }

    override fun hasAuthSync(credential: ApiKeyCredential?, envOverride: Map<String, String>?): Boolean {
        if (!credential?.key.isNullOrBlank()) return true
        return envVars.any { envVar ->
            !envOverride?.get(envVar).isNullOrBlank() || !getEnv(envVar).isNullOrBlank()
        }
    }

    override suspend fun resolve(credential: ApiKeyCredential?, envOverride: Map<String, String>?): AuthResult? {
        val storedKey = credential?.key?.takeIf { it.isNotBlank() }
        if (storedKey != null) {
            return AuthResult(
                auth = ModelAuth(apiKey = storedKey),
                env = credential.env,
                source = "stored credential",
                authType = AuthType.API_KEY,
            )
        }
        for (envVar in envVars) {
            val value = envOverride?.get(envVar)?.takeIf { it.isNotBlank() }
                ?: getEnv(envVar)?.takeIf { it.isNotBlank() }
            if (value != null) {
                return AuthResult(
                    auth = ModelAuth(apiKey = value),
                    source = envVar,
                    authType = AuthType.API_KEY,
                )
            }
        }
        return null
    }
}

/**
 * Google Vertex AI authentication handler supporting Google Cloud API Key,
 * Application Default Credentials (`gcloud auth application-default login`), and Service Account JSON.
 * Mirrors TS `packages/ai/src/providers/google-vertex.ts`.
 */
public class GoogleVertexAuthHandler(
    private val fileExists: (String) -> Boolean = ::localFileExists,
) : ApiKeyAuthHandler {
    override val name: String = "Google Cloud credentials"

    override suspend fun login(interaction: AuthInteraction): ApiKeyCredential {
        val method = interaction.prompt(
            AuthPrompt.Select(
                message = "Select Google Vertex AI authentication method:",
                options = listOf(
                    AuthSelectOption("api-key", "Google Cloud API key"),
                    AuthSelectOption("adc", "Application Default Credentials (gcloud)"),
                    AuthSelectOption("service-account", "Service account credentials JSON file"),
                ),
            ),
        )
        if (method == "api-key") {
            val key = interaction.prompt(AuthPrompt.Secret("Enter Google Cloud API key")).trim()
            require(key.isNotEmpty()) { "Google Cloud API key cannot be empty" }
            return ApiKeyCredential(key = key)
        }
        require(method == "adc" || method == "service-account") { "Unknown Google Vertex AI auth method: $method" }
        interaction.notify(
            AuthEvent.Info(
                message = if (method == "adc") {
                    "Run `gcloud auth application-default login`, then enter your project ID and location."
                } else {
                    "Provide your Google Cloud service account credentials JSON file, project ID, and location."
                },
                links = listOf(
                    "Application Default Credentials" to "https://cloud.google.com/docs/authentication/provide-credentials-adc",
                ),
            ),
        )
        val project = interaction.prompt(AuthPrompt.Text("Enter Google Cloud project ID")).trim()
        val location = interaction.prompt(AuthPrompt.Text("Enter Google Cloud location", placeholder = "us-central1")).trim()
            .ifEmpty { "us-central1" }
        val credPath = if (method == "service-account") {
            interaction.prompt(AuthPrompt.Text("Enter service account credentials file path")).trim()
        } else {
            null
        }
        val envMap = buildMap {
            put("GOOGLE_CLOUD_PROJECT", project)
            put("GOOGLE_CLOUD_LOCATION", location)
            if (!credPath.isNullOrBlank()) put("GOOGLE_APPLICATION_CREDENTIALS", credPath)
        }
        return ApiKeyCredential(env = envMap)
    }

    override fun hasAuthSync(credential: ApiKeyCredential?, envOverride: Map<String, String>?): Boolean {
        fun envVal(key: String): String? =
            envOverride?.get(key)?.takeIf { it.isNotBlank() }
                ?: credential?.env?.get(key)?.takeIf { it.isNotBlank() }
                ?: getEnv(key)?.takeIf { it.isNotBlank() }

        if (!credential?.key.isNullOrBlank() || envVal("GOOGLE_CLOUD_API_KEY") != null) {
            return true
        }
        val adcPath = envVal("GOOGLE_APPLICATION_CREDENTIALS") ?: VERTEX_DEFAULT_ADC_PATH
        val project = envVal("GOOGLE_CLOUD_PROJECT") ?: envVal("GCLOUD_PROJECT")
        val location = envVal("GOOGLE_CLOUD_LOCATION")
        return project != null && location != null && fileExists(adcPath)
    }

    override suspend fun resolve(credential: ApiKeyCredential?, envOverride: Map<String, String>?): AuthResult? {
        fun envVal(key: String): String? =
            envOverride?.get(key)?.takeIf { it.isNotBlank() }
                ?: credential?.env?.get(key)?.takeIf { it.isNotBlank() }
                ?: getEnv(key)?.takeIf { it.isNotBlank() }

        val key = credential?.key?.takeIf { it.isNotBlank() } ?: envVal("GOOGLE_CLOUD_API_KEY")
        if (key != null) {
            return AuthResult(
                auth = ModelAuth(apiKey = key),
                env = credential?.env,
                source = if (!credential?.key.isNullOrBlank()) "stored credential" else "GOOGLE_CLOUD_API_KEY",
                authType = AuthType.API_KEY,
            )
        }

        val adcPath = envVal("GOOGLE_APPLICATION_CREDENTIALS") ?: VERTEX_DEFAULT_ADC_PATH
        val project = envVal("GOOGLE_CLOUD_PROJECT") ?: envVal("GCLOUD_PROJECT")
        val location = envVal("GOOGLE_CLOUD_LOCATION")
        if (project != null && location != null && fileExists(adcPath)) {
            val resolvedEnv = buildMap {
                put("GOOGLE_CLOUD_PROJECT", project)
                put("GOOGLE_CLOUD_LOCATION", location)
                envVal("GOOGLE_APPLICATION_CREDENTIALS")?.let { put("GOOGLE_APPLICATION_CREDENTIALS", it) }
            }
            return AuthResult(
                auth = ModelAuth(),
                env = resolvedEnv,
                source = if (credential != null) "stored credential" else "gcloud application default credentials",
                authType = AuthType.API_KEY,
            )
        }
        return null
    }
}

/**
 * Coordinates provider login, logout, status checks, credential resolution, and locked OAuth refresh.
 * Stored credentials live in [credentialStore] (`~/.pik/agent/auth.json` by default on JVM).
 */
public class AuthManager(
    public val credentialStore: CredentialStore = defaultCredentialStore(),
    providers: List<ProviderAuthDefinition> = defaultProviderAuthDefinitions(),
    private val deviceIdProvider: () -> String = { defaultDeviceId() },
) {
    private val providersById = LinkedHashMap<String, ProviderAuthDefinition>()

    init {
        providers.forEach { providersById[it.id] = it }
    }

    public fun registerProvider(def: ProviderAuthDefinition) {
        providersById[def.id] = def
    }

    public fun getProviders(): List<ProviderAuthDefinition> = providersById.values.toList()

    public fun resolveProviderId(ref: String): String? {
        val norm = ref.trim().lowercase()
        if (norm in providersById) return norm
        return when (norm) {
            "gpt", "chatgpt" -> KnownProvider.OPENAI
            "codex", "chatgpt-codex" -> KnownProvider.OPENAI_CODEX
            "gemini", "google-ai", "google-genai" -> KnownProvider.GOOGLE
            "google-ultra", "ai-ultra", "gemini-ultra" -> KnownProvider.GOOGLE_AI_ULTRA
            "vertex", "vertexai", "vertex-ai" -> KnownProvider.GOOGLE_VERTEX
            "claude" -> KnownProvider.ANTHROPIC
            "glm", "z-ai", "z.ai", "zai-coding-plan" -> KnownProvider.ZAI
            "glm-cn", "glm-coding-cn", "zai-cn", "zhipu", "zhipuai", "zhipu-cn", "zhipuai-coding-plan", "bigmodel", "bigmodel-cn" ->
                KnownProvider.ZAI_CODING_CN
            "codex-cli", "cli-codex" -> KnownProvider.CODEX_CLI
            "claude-cli", "cli-claude", "claude-code" -> KnownProvider.CLAUDE_CLI
            "agy-cli", "cli-agy", "antigravity-cli" -> KnownProvider.AGY_CLI
            "acp-cli", "cli-acp" -> KnownProvider.ACP_CLI
            else -> providersById.keys.firstOrNull { it.equals(norm, ignoreCase = true) }
        }
    }

    public fun getProvider(ref: String): ProviderAuthDefinition? =
        resolveProviderId(ref)?.let { providersById[it] }

    /**
     * Interactively logs into [providerRef] (OAuth by default when available unless [preferApiKey] is true)
     * and persists the credential in [credentialStore].
     */
    public suspend fun login(
        providerRef: String,
        interaction: AuthInteraction,
        preferApiKey: Boolean = false,
        preferBrowser: Boolean = true,
        agentName: String = "Pik",
    ): Pair<ProviderAuthDefinition, Credential> {
        val provider = getProvider(providerRef)
            ?: throw IllegalArgumentException(
                "Unknown provider \"$providerRef\". Supported: ${providersById.keys.sorted().joinToString(", ")}",
            )

        val authType = when {
            !preferApiKey && provider.oauth != null -> AuthType.OAUTH
            provider.apiKey != null -> AuthType.API_KEY
            preferApiKey && provider.oauth != null ->
                throw IllegalArgumentException("${provider.name} only supports account OAuth login (omit --api-key).")
            else -> throw IllegalArgumentException("${provider.name} has no interactive login configured.")
        }

        val credential: Credential = when (authType) {
            AuthType.OAUTH -> provider.oauth!!.login(
                interaction = interaction,
                options = LoginOptions(
                    getDeviceId = deviceIdProvider,
                    agentName = agentName,
                    preferBrowser = preferBrowser,
                ),
            )
            AuthType.API_KEY -> provider.apiKey!!.login(interaction)
            AuthType.CLI_DELEGATED -> throw IllegalArgumentException(
                "${provider.name} delegates login to its official CLI.",
            )
        }

        credentialStore.modify(provider.id) { credential }
        return provider to credential
    }

    public suspend fun logout(providerRef: String): Boolean {
        val id = resolveProviderId(providerRef) ?: providerRef
        val existed = credentialStore.read(id) != null
        credentialStore.delete(id)
        return existed
    }

    /**
     * Resolves request-ready authentication for [providerRef]:
     * 1. Explicit [apiKeyOverride] if supplied
     * 2. Stored credential in [credentialStore] (auto-refreshing OAuth under lock if expiring soon)
     * 3. Ambient env vars / gcloud ADC
     */
    public suspend fun resolveAuth(
        providerRef: String,
        apiKeyOverride: String? = null,
        envOverride: Map<String, String>? = null,
        minOAuthValidityMs: Long = DEFAULT_OAUTH_MIN_VALIDITY_MS,
        allowRefresh: Boolean = true,
    ): AuthResult? {
        val id = resolveProviderId(providerRef) ?: providerRef
        val provider = providersById[id]

        if (!apiKeyOverride.isNullOrBlank()) {
            return AuthResult(
                auth = ModelAuth(apiKey = apiKeyOverride),
                env = envOverride,
                source = "explicit override",
                authType = AuthType.API_KEY,
            )
        }

        val stored = credentialStore.read(id)
        if (stored != null) {
            return when (stored) {
                is OAuthCredential -> {
                    val oauth = provider?.oauth ?: return AuthResult(
                        auth = ModelAuth(
                            apiKey = stored.access,
                            headers = stored.accountId?.let { mapOf("chatgpt-account-id" to it) },
                        ),
                        source = "OAuth",
                        authType = AuthType.OAUTH,
                    )
                    val validityWindow = minOAuthValidityMs
                        .coerceIn(0L, MAX_OAUTH_VALIDITY_WINDOW_MS)
                        .coerceAtLeast(DEFAULT_OAUTH_MIN_VALIDITY_MS)
                    val expiresSoon: (OAuthCredential) -> Boolean = { cred ->
                        val now = currentTimeMillis()
                        cred.expires <= now || (cred.expires - now) <= validityWindow
                    }
                    val active = if (allowRefresh && expiresSoon(stored)) {
                        val refreshed = credentialStore.modify(id) { current ->
                            if (current !is OAuthCredential) return@modify null
                            if (!expiresSoon(current)) return@modify null
                            oauth.refresh(current)
                        }
                        refreshed as? OAuthCredential ?: return null
                    } else {
                        stored
                    }
                    AuthResult(
                        auth = oauth.toAuth(active),
                        source = "OAuth",
                        authType = AuthType.OAUTH,
                    )
                }
                is ApiKeyCredential -> {
                    val mergedEnv = if (envOverride != null) (stored.env.orEmpty() + envOverride) else stored.env
                    val cred = stored.copy(env = mergedEnv)
                    provider?.apiKey?.resolve(cred, envOverride)
                        ?: cred.key?.takeIf { it.isNotBlank() }?.let {
                            AuthResult(ModelAuth(apiKey = it), env = mergedEnv, source = "stored credential", authType = AuthType.API_KEY)
                        }
                }
            }
        }

        // Ambient env / ADC fallback when nothing is stored for this provider
        return provider?.apiKey?.resolve(null, envOverride)
    }

    /**
     * Synchronous check for whether [providerRef] has stored credentials (OAuth or API key)
     * or ambient environment / ADC credentials available.
     * Used by non-suspending callers such as [dev.pik.ai.model.ModelRegistry.getAvailable].
     */
    public fun isProviderConfiguredSync(
        providerRef: String,
        envOverride: Map<String, String>? = null,
    ): Boolean {
        val id = resolveProviderId(providerRef) ?: providerRef
        val provider = providersById[id]
        val stored = credentialStore.readSyncOrNull(id)
        if (stored != null) {
            return when (stored) {
                is OAuthCredential -> stored.access.isNotBlank() || stored.refresh.isNotBlank()
                is ApiKeyCredential -> {
                    val mergedEnv = if (envOverride != null) (stored.env.orEmpty() + envOverride) else stored.env
                    val cred = stored.copy(env = mergedEnv)
                    provider?.apiKey?.hasAuthSync(cred, envOverride) ?: !cred.key.isNullOrBlank()
                }
            }
        }
        return provider?.apiKey?.hasAuthSync(null, envOverride) == true
    }

    public suspend fun checkAuth(providerRef: String, refresh: Boolean = false): AuthCheckResult {
        val id = resolveProviderId(providerRef) ?: return AuthCheckResult(
            status = AuthCheckStatus.NOT_READY,
            provider = providerRef,
            reason = "provider_not_found",
        )
        return try {
            val resolved = resolveAuth(id, allowRefresh = refresh)
            if (resolved == null) {
                AuthCheckResult(
                    status = AuthCheckStatus.NOT_READY,
                    provider = id,
                    reason = "credentials_not_configured",
                )
            } else {
                AuthCheckResult(
                    status = AuthCheckStatus.READY,
                    provider = id,
                    authType = resolved.authType,
                    source = resolved.source,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AuthCheckResult(
                status = AuthCheckStatus.INVALID,
                provider = id,
                reason = e.message ?: "invalid_state",
            )
        }
    }

    public companion object {
        public fun defaultProviderAuthDefinitions(
            openAiChatGptOAuth: OAuthAuthHandler = OpenAiChatGptOAuthHandler(),
            openAiCodexOAuth: OAuthAuthHandler = OpenAiCodexOAuthHandler(),
            googleAiUltraClient: GoogleAiUltraClient? = null,
            googleAiUltraOAuth: OAuthAuthHandler? = googleAiUltraClient?.let { GoogleAiUltraOAuthHandler(it) },
        ): List<ProviderAuthDefinition> = buildList {
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENAI,
                    name = "OpenAI",
                    apiKey = EnvApiKeyAuthHandler("OpenAI API key", listOf("OPENAI_API_KEY")),
                    oauth = openAiChatGptOAuth,
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENAI_CODEX,
                    name = "OpenAI Codex",
                    oauth = openAiCodexOAuth,
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.GOOGLE,
                    name = "Google Gemini",
                    apiKey = EnvApiKeyAuthHandler("Gemini API key", listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")),
                ),
            )
            if (googleAiUltraOAuth != null) {
                add(
                    ProviderAuthDefinition(
                        id = KnownProvider.GOOGLE_AI_ULTRA,
                        name = "Google AI Ultra plan",
                        oauth = googleAiUltraOAuth,
                    ),
                )
            }
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.GOOGLE_VERTEX,
                    name = "Google Vertex AI",
                    apiKey = GoogleVertexAuthHandler(),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.ANTHROPIC,
                    name = "Anthropic",
                    apiKey = EnvApiKeyAuthHandler("Anthropic API key", listOf("ANTHROPIC_API_KEY")),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.DEEPSEEK,
                    name = "DeepSeek",
                    apiKey = EnvApiKeyAuthHandler("DeepSeek API key", listOf("DEEPSEEK_API_KEY")),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.GROQ,
                    name = "Groq",
                    apiKey = EnvApiKeyAuthHandler("Groq API key", listOf("GROQ_API_KEY")),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.OPENROUTER,
                    name = "OpenRouter",
                    apiKey = EnvApiKeyAuthHandler("OpenRouter API key", listOf("OPENROUTER_API_KEY")),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.XAI,
                    name = "xAI",
                    apiKey = EnvApiKeyAuthHandler("xAI API key", listOf("XAI_API_KEY")),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.ZAI,
                    name = "Z.AI (GLM)",
                    apiKey = EnvApiKeyAuthHandler(
                        name = "Z.AI API key",
                        envVars = listOf("ZAI_API_KEY"),
                        infoMessage = "Global GLM Coding Plan (https://api.z.ai/api/coding/paas/v4 · env: ZAI_API_KEY). For China open.bigmodel.cn, use provider zai-coding-cn.",
                    ),
                ),
            )
            add(
                ProviderAuthDefinition(
                    id = KnownProvider.ZAI_CODING_CN,
                    name = "Z.AI Coding CN (GLM)",
                    apiKey = EnvApiKeyAuthHandler(
                        name = "Z.AI Coding CN API key",
                        envVars = listOf("ZAI_CODING_CN_API_KEY"),
                        infoMessage = "China GLM Coding Plan (https://open.bigmodel.cn/api/coding/paas/v4 · env: ZAI_CODING_CN_API_KEY). For Global api.z.ai, use provider zai.",
                    ),
                ),
            )
        }
    }
}
