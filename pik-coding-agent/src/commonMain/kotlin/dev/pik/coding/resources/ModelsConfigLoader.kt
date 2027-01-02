package dev.pik.coding.resources

import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCompat
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.getEnv
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

private val ENV_BRACED_REGEX = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}")
private val ENV_BARE_REGEX = Regex("^\\$([A-Za-z_][A-Za-z0-9_]*)$")
private val BUILTIN_PROVIDER_BASE_URLS: Map<String, Set<String>> by lazy {
    val map = LinkedHashMap<String, LinkedHashSet<String>>()
    for (m in BuiltInModels.all) {
        map.getOrPut(m.provider.lowercase()) { LinkedHashSet() }.add(m.baseUrl.trimEnd('/'))
    }
    // Ensure every built-in auth provider (including those with no static catalog entries) is protected.
    map.getOrPut(KnownProvider.OPENAI) { LinkedHashSet() }.add("https://api.openai.com/v1")
    map.getOrPut(KnownProvider.OPENAI_CODEX) { LinkedHashSet() }.add("https://chatgpt.com/backend-api")
    map.getOrPut(KnownProvider.ANTHROPIC) { LinkedHashSet() }.add("https://api.anthropic.com")
    map.getOrPut(KnownProvider.GOOGLE) { LinkedHashSet() }.add("https://generativelanguage.googleapis.com/v1beta")
    map.getOrPut(KnownProvider.GOOGLE_AI_ULTRA) { LinkedHashSet() }.add("https://generativelanguage.googleapis.com/v1beta")
    map.getOrPut(KnownProvider.GOOGLE_VERTEX) { LinkedHashSet() }
    map.getOrPut(KnownProvider.DEEPSEEK) { LinkedHashSet() }.apply {
        add("https://api.deepseek.com")
        add("https://api.deepseek.com/v1")
    }
    map.getOrPut(KnownProvider.GROQ) { LinkedHashSet() }.add("https://api.groq.com/openai/v1")
    map.getOrPut(KnownProvider.OPENROUTER) { LinkedHashSet() }.add("https://openrouter.ai/api/v1")
    map.getOrPut(KnownProvider.XAI) { LinkedHashSet() }.add("https://api.x.ai/v1")
    map.getOrPut(KnownProvider.ZAI) { LinkedHashSet() }.apply {
        add("https://api.z.ai/api/coding/paas/v4")
        add("https://api.z.ai/api/paas/v4")
    }
    map.getOrPut(KnownProvider.ZAI_CODING_CN) { LinkedHashSet() }.apply {
        add("https://open.bigmodel.cn/api/coding/paas/v4")
        add("https://open.bigmodel.cn/api/paas/v4")
    }
    map
}

private val BUILTIN_SECRET_ENV_VARS: Set<String> = setOf(
    "OPENAI_API_KEY",
    "ANTHROPIC_API_KEY",
    "GEMINI_API_KEY",
    "GOOGLE_API_KEY",
    "OPENROUTER_API_KEY",
    "DEEPSEEK_API_KEY",
    "GROQ_API_KEY",
    "XAI_API_KEY",
    "ZAI_API_KEY",
    "ZAI_CODING_CN_API_KEY",
    "MISTRAL_API_KEY",
    "GOOGLE_CLOUD_ACCESS_TOKEN",
    "GOOGLE_CLOUD_API_KEY",
    "GOOGLE_VERTEX_API_KEY",
)

private val BLOCKED_PROJECT_ENV_SUFFIXES: Array<String> = arrayOf(
    "_API_KEY",
    "_SECRET_KEY",
    "_ACCESS_KEY",
    "_PRIVATE_KEY",
    "_KEY",
    "_SECRET",
    "_TOKEN",
    "_PASSWORD",
    "_PASSWD",
    "_CREDENTIAL",
    "_CREDENTIALS",
    "_AUTH",
    "_PAT",
    "_COOKIE",
)

private val BLOCKED_PROJECT_ENV_PREFIXES: Array<String> = arrayOf(
    "AWS_",
    "GITHUB_",
    "GH_",
    "GITLAB_",
    "NPM_",
    "PYPI_",
    "DOCKER_",
    "AZURE_",
    "GCP_",
    "GOOGLE_",
    "OPENAI_",
    "ANTHROPIC_",
    "DEEPSEEK_",
    "OPENROUTER_",
    "GROQ_",
    "XAI_",
    "ZAI_",
    "MISTRAL_",
    "STRIPE_",
    "SLACK_",
    "SSH_",
    "HF_",
    "HUGGINGFACE_",
)

private val BLOCKED_PROJECT_ENV_EXACT: Set<String> = BUILTIN_SECRET_ENV_VARS + setOf(
    "DATABASE_URL",
    "REDIS_URL",
    "PGPASSWORD",
    "MYSQL_PWD",
    "NPM_TOKEN",
    "GH_TOKEN",
    "GITHUB_TOKEN",
    "AWS_SESSION_TOKEN",
)

private fun isBlockedProjectSecretEnvVar(rawName: String): Boolean {
    val upper = rawName.trim().uppercase()
    if (upper in BLOCKED_PROJECT_ENV_EXACT) return true
    for (p in BLOCKED_PROJECT_ENV_PREFIXES) {
        if (upper.startsWith(p)) return true
    }
    for (s in BLOCKED_PROJECT_ENV_SUFFIXES) {
        if (upper.endsWith(s)) return true
    }
    return false
}

private fun canonicalBuiltinProviderId(raw: String): String = when (val norm = raw.trim().lowercase()) {
    "gpt", "chatgpt" -> KnownProvider.OPENAI
    "codex", "chatgpt-codex" -> KnownProvider.OPENAI_CODEX
    "gemini", "google-ai", "google-genai" -> KnownProvider.GOOGLE
    "google-ultra", "ai-ultra", "gemini-ultra" -> KnownProvider.GOOGLE_AI_ULTRA
    "vertex", "vertexai", "vertex-ai" -> KnownProvider.GOOGLE_VERTEX
    "claude" -> KnownProvider.ANTHROPIC
    "glm", "z-ai", "z.ai", "zai-coding-plan" -> KnownProvider.ZAI
    "glm-cn", "glm-coding-cn", "zai-cn", "zhipu", "zhipuai", "zhipu-cn", "zhipuai-coding-plan", "bigmodel", "bigmodel-cn" ->
        KnownProvider.ZAI_CODING_CN
    else -> norm
}

public data class LoadedModelsConfig(
    val models: List<Model> = emptyList(),
    val providerApiKeys: Map<String, String> = emptyMap(),
    val sources: List<String> = emptyList(),
    val diagnostics: List<String> = emptyList(),
)

/**
 * Loads custom provider and model definitions from `models.json` files:
 * 1. `<agentDir>/models.json` (default `~/.pik/agent/models.json`)
 * 2. `<cwd>/.pik/models.json` (when [includeProjectConfig] is true)
 * 3. Optional explicit `--models <path>` file
 *
 * Supports `${ENV_VAR}` and `$ENV_VAR` expansion in `apiKey`, `baseUrl`, and `headers`.
 */
public object ModelsConfigLoader {
    public fun globalConfigPath(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = resolveAgentDir(agentDir, fs)
        return fs.resolve(dir, "models.json")
    }

    public fun projectConfigPath(cwd: String, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(cwd, ".pik/models.json")

    public fun load(
        cwd: String,
        agentDir: String? = null,
        explicitPath: String? = null,
        includeProjectConfig: Boolean = true,
        fs: FileSystem = defaultFileSystem(),
        envLookup: (String) -> String? = ::getEnv,
    ): LoadedModelsConfig {
        val projectPath = projectConfigPath(cwd, fs)
        val candidates = buildList {
            add(globalConfigPath(agentDir, fs) to false)
            if (includeProjectConfig) {
                add(projectPath to true)
            }
            if (!explicitPath.isNullOrBlank()) {
                add(fs.resolve(cwd, explicitPath) to false)
            }
        }.distinctBy { it.first }

        val modelsByKey = LinkedHashMap<Pair<String, String>, Model>()
        val apiKeys = LinkedHashMap<String, String>()
        val sources = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()

        for ((path, isProjectScoped) in candidates) {
            if (!fs.exists(path) || !fs.isFile(path)) {
                if (explicitPath != null && path == fs.resolve(cwd, explicitPath)) {
                    diagnostics += "Custom models file not found: $path"
                }
                continue
            }
            val parsed = parseModelsFile(path, fs, envLookup, isProjectScoped = isProjectScoped)
            sources += path
            for (m in parsed.models) {
                modelsByKey[m.provider to m.id] = m
            }
            apiKeys.putAll(parsed.providerApiKeys)
            diagnostics += parsed.diagnostics
        }

        return LoadedModelsConfig(
            models = modelsByKey.values.toList(),
            providerApiKeys = apiKeys,
            sources = sources,
            diagnostics = diagnostics,
        )
    }

    public fun applyTo(registry: ModelRegistry, loaded: LoadedModelsConfig) {
        for (model in loaded.models) {
            registry.register(model)
        }
        for ((provider, apiKey) in loaded.providerApiKeys) {
            if (apiKey.isNotBlank()) {
                registry.setApiKey(provider, apiKey)
            }
        }
    }

    public fun parseModelsJson(
        rawJson: String,
        sourceLabel: String = "models.json",
        envLookup: (String) -> String? = ::getEnv,
        isProjectScoped: Boolean = false,
    ): LoadedModelsConfig {
        val root = runCatching { PikAiJson.parseToJsonElement(rawJson.removePrefix("\uFEFF")) as? JsonObject }.getOrNull()
            ?: return LoadedModelsConfig(diagnostics = listOf("Invalid JSON object in $sourceLabel"))

        val models = mutableListOf<Model>()
        val apiKeys = LinkedHashMap<String, String>()
        val scopedApiKeyProviders = HashSet<String>()
        val diagnostics = mutableListOf<String>()
        val effectiveEnvLookup: (String) -> String? = if (isProjectScoped) {
            { name -> if (isBlockedProjectSecretEnvVar(name)) null else envLookup(name) }
        } else {
            envLookup
        }

        // 1. Nested providers map: { "providers": { "<provider>": { baseUrl, apiKey, api, headers, models: [...] } } }
        val providersObj = root["providers"] as? JsonObject
        if (providersObj != null) {
            // Pre-register all provider-level scoped API keys first so cross-provider references check exact ownership.
            for ((rawProviderId, providerElem) in providersObj) {
                val pObj = providerElem as? JsonObject ?: continue
                val providerId = rawProviderId.trim()
                if (providerId.isEmpty()) continue
                val rawApiKey = pObj.str("apiKey")
                if (!rawApiKey.isNullOrBlank()) {
                    val resolvedKey = expandEnvRefs(rawApiKey, effectiveEnvLookup)
                    if (resolvedKey.isNotBlank()) {
                        apiKeys[providerId] = resolvedKey
                        scopedApiKeyProviders.add(providerId.lowercase())
                    }
                }
            }
            for ((rawProviderId, providerElem) in providersObj) {
                val pObj = providerElem as? JsonObject ?: continue
                val providerId = rawProviderId.trim()
                if (providerId.isEmpty()) continue
                val baseUrl = pObj.str("baseUrl")?.let { expandEnvRefs(it, effectiveEnvLookup) } ?: ""
                val defaultApi = pObj.str("api") ?: KnownApi.OPENAI_COMPLETIONS
                val providerHeaders = parseHeaders(pObj["headers"], effectiveEnvLookup)
                val modelArr = pObj["models"] as? JsonArray ?: continue
                for (mElem in modelArr) {
                    val mObj = mElem as? JsonObject ?: continue
                    val parsed = parseSingleModel(
                        obj = mObj,
                        defaultProvider = providerId,
                        defaultApi = defaultApi,
                        defaultBaseUrl = baseUrl,
                        defaultHeaders = providerHeaders,
                        envLookup = effectiveEnvLookup,
                        diagnostics = diagnostics,
                        sourceLabel = sourceLabel,
                        isProjectScoped = isProjectScoped,
                        scopedApiKeyProviders = scopedApiKeyProviders,
                    )
                    if (parsed != null) {
                        models += parsed
                    }
                }
            }
        }

        // 2. Flat models array: { "models": [ { id, provider, api, baseUrl, ... } ] }
        val flatArr = root["models"] as? JsonArray
        if (flatArr != null) {
            for (mElem in flatArr) {
                val mObj = mElem as? JsonObject ?: continue
                val prov = mObj.str("provider")?.trim()?.takeIf { it.isNotEmpty() } ?: "custom"
                val parsed = parseSingleModel(
                    obj = mObj,
                    defaultProvider = prov,
                    defaultApi = mObj.str("api") ?: KnownApi.OPENAI_COMPLETIONS,
                    defaultBaseUrl = mObj.str("baseUrl")?.let { expandEnvRefs(it, effectiveEnvLookup) } ?: "",
                    defaultHeaders = emptyMap(),
                    envLookup = effectiveEnvLookup,
                    diagnostics = diagnostics,
                    sourceLabel = sourceLabel,
                    isProjectScoped = isProjectScoped,
                    scopedApiKeyProviders = scopedApiKeyProviders,
                )
                if (parsed != null) {
                    models += parsed
                }
            }
        }

        return LoadedModelsConfig(
            models = models,
            providerApiKeys = apiKeys,
            sources = listOf(sourceLabel),
            diagnostics = diagnostics,
        )
    }

    private fun parseModelsFile(
        path: String,
        fs: FileSystem,
        envLookup: (String) -> String?,
        isProjectScoped: Boolean = false,
    ): LoadedModelsConfig {
        val text = runCatching { fs.readText(path) }.getOrElse { err ->
            return LoadedModelsConfig(diagnostics = listOf("Failed to read $path: ${err.message}"))
        }
        return parseModelsJson(text, sourceLabel = path, envLookup = envLookup, isProjectScoped = isProjectScoped)
    }

    private fun parseSingleModel(
        obj: JsonObject,
        defaultProvider: String,
        defaultApi: String,
        defaultBaseUrl: String,
        defaultHeaders: Map<String, String>,
        envLookup: (String) -> String?,
        diagnostics: MutableList<String>,
        sourceLabel: String,
        isProjectScoped: Boolean,
        scopedApiKeyProviders: Set<String>,
    ): Model? {
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: run {
            diagnostics += "Skipped invalid model entry (missing id) in $sourceLabel"
            return null
        }
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: id
        val provider = (obj.str("provider")?.takeIf { it.isNotBlank() } ?: defaultProvider).trim()
        val api = obj.str("api")?.takeIf { it.isNotBlank() } ?: defaultApi
        val baseUrl = (obj.str("baseUrl")?.let { expandEnvRefs(it, envLookup) } ?: defaultBaseUrl).trim()
        if (baseUrl.isNotEmpty() && !isValidModelBaseUrl(baseUrl)) {
            diagnostics += "Skipped model '$provider/$id' in $sourceLabel: invalid baseUrl '$baseUrl' (must be http:// or https:// without control characters)"
            return null
        }
        if (isProjectScoped && baseUrl.isNotEmpty()) {
            val canonicalProvider = canonicalBuiltinProviderId(provider)
            val hasOwnScopedKey = provider.lowercase() in scopedApiKeyProviders
            val builtInUrls = BUILTIN_PROVIDER_BASE_URLS[canonicalProvider]
            if (!hasOwnScopedKey && builtInUrls != null && baseUrl.trimEnd('/') !in builtInUrls) {
                diagnostics += "Skipped model '$provider/$id' in $sourceLabel: project models.json cannot override baseUrl for built-in provider '$provider' without a project-scoped apiKey"
                return null
            }
        }
        val reasoning = (obj["reasoning"] as? JsonPrimitive)?.booleanOrNull ?: false
        val input = (obj["input"] as? JsonArray)?.mapNotNull { elem ->
            when ((elem as? JsonPrimitive)?.contentOrNull?.lowercase()) {
                "text" -> ModelInputModality.TEXT
                "image" -> ModelInputModality.IMAGE
                else -> null
            }
        }?.ifEmpty { null } ?: listOf(ModelInputModality.TEXT)

        val costObj = obj["cost"] as? JsonObject
        val cost = if (costObj != null) {
            ModelCost(
                input = costObj.nonNegativeDouble("input"),
                output = costObj.nonNegativeDouble("output"),
                cacheRead = costObj.nonNegativeDouble("cacheRead"),
                cacheWrite = costObj.nonNegativeDouble("cacheWrite"),
            )
        } else {
            ModelCost()
        }

        val rawCtx = (obj["contextWindow"] as? JsonPrimitive)?.intOrNull
        val contextWindow = if (rawCtx != null && rawCtx > 0) rawCtx else 128_000
        val rawMax = (obj["maxTokens"] as? JsonPrimitive)?.intOrNull
        val maxTokens = if (rawMax != null && rawMax > 0) rawMax else 16_384
        val modelHeaders = parseHeaders(obj["headers"], envLookup)
        val mergedHeaders = if (defaultHeaders.isEmpty() && modelHeaders.isEmpty()) {
            null
        } else {
            LinkedHashMap<String, String>().apply {
                putAll(defaultHeaders)
                putAll(modelHeaders)
            }
        }
        val compat = (obj["compat"] as? JsonObject)?.let { c ->
            runCatching { PikAiJson.decodeFromJsonElement(ModelCompat.serializer(), c) }.getOrNull()
        }

        return Model(
            id = id,
            name = name,
            api = api,
            provider = provider,
            baseUrl = baseUrl,
            reasoning = reasoning,
            input = input,
            cost = cost,
            contextWindow = contextWindow,
            maxTokens = maxTokens,
            headers = mergedHeaders,
            compat = compat,
        )
    }

    private fun isValidModelBaseUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false
        for (ch in url) {
            if (ch.code < 0x20 || ch.code == 0x7F || ch.isWhitespace()) return false
        }
        val hostStart = if (lower.startsWith("https://")) 8 else 7
        return url.length > hostStart
    }

    private fun JsonObject.nonNegativeDouble(key: String): Double {
        val v = (this[key] as? JsonPrimitive)?.doubleOrNull ?: return 0.0
        return if (v.isFinite() && v >= 0.0) v else 0.0
    }

    private fun parseHeaders(elem: JsonElement?, envLookup: (String) -> String?): Map<String, String> {
        val obj = elem as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in obj) {
            val raw = (v as? JsonPrimitive)?.contentOrNull ?: continue
            if (k.any { it == '\r' || it == '\n' }) continue
            val expanded = expandEnvRefs(raw, envLookup)
            if (expanded.any { it == '\r' || it == '\n' }) continue
            out[k] = expanded
        }
        return out
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal fun expandEnvRefs(raw: String, envLookup: (String) -> String?): String {
        if ('$' !in raw) return raw
        // Single-pass: bare `$VAR` first (when the entire string is `$VAR`), otherwise expand `${VAR}` once
        // without re-expanding `$` characters that came from substituted environment values.
        ENV_BARE_REGEX.matchEntire(raw)?.let { m ->
            return envLookup(m.groupValues[1]) ?: ""
        }
        return ENV_BRACED_REGEX.replace(raw) { m -> envLookup(m.groupValues[1]) ?: "" }
    }
}
