package dev.pi.coding.resources

import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelCompat
import dev.pi.ai.model.ModelCost
import dev.pi.ai.model.ModelInputModality
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.getEnv
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

public data class LoadedModelsConfig(
    val models: List<Model> = emptyList(),
    val providerApiKeys: Map<String, String> = emptyMap(),
    val sources: List<String> = emptyList(),
    val diagnostics: List<String> = emptyList(),
)

/**
 * Loads custom provider and model definitions from `models.json` files:
 * 1. `<agentDir>/models.json` (default `~/.pi/agent/models.json`)
 * 2. `<cwd>/.pi/models.json` (when [includeProjectConfig] is true)
 * 3. Optional explicit `--models <path>` file
 *
 * Supports `${ENV_VAR}` and `$ENV_VAR` expansion in `apiKey`, `baseUrl`, and `headers`.
 */
public object ModelsConfigLoader {
    public fun globalConfigPath(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
        return fs.resolve(dir, "models.json")
    }

    public fun projectConfigPath(cwd: String, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(cwd, ".pi/models.json")

    public fun load(
        cwd: String,
        agentDir: String? = null,
        explicitPath: String? = null,
        includeProjectConfig: Boolean = true,
        fs: FileSystem = defaultFileSystem(),
        envLookup: (String) -> String? = ::getEnv,
    ): LoadedModelsConfig {
        val candidates = buildList {
            add(globalConfigPath(agentDir, fs))
            if (includeProjectConfig) {
                add(projectConfigPath(cwd, fs))
            }
            if (!explicitPath.isNullOrBlank()) {
                add(fs.resolve(cwd, explicitPath))
            }
        }.distinct()

        val modelsByKey = LinkedHashMap<Pair<String, String>, Model>()
        val apiKeys = LinkedHashMap<String, String>()
        val sources = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()

        for (path in candidates) {
            if (!fs.exists(path) || !fs.isFile(path)) {
                if (explicitPath != null && path == fs.resolve(cwd, explicitPath)) {
                    diagnostics += "Custom models file not found: $path"
                }
                continue
            }
            val parsed = parseModelsFile(path, fs, envLookup)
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
    ): LoadedModelsConfig {
        val root = runCatching { PiAiJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return LoadedModelsConfig(diagnostics = listOf("Invalid JSON object in $sourceLabel"))

        val models = mutableListOf<Model>()
        val apiKeys = LinkedHashMap<String, String>()
        val diagnostics = mutableListOf<String>()

        // 1. Nested providers map: { "providers": { "<provider>": { baseUrl, apiKey, api, headers, models: [...] } } }
        val providersObj = root["providers"] as? JsonObject
        if (providersObj != null) {
            for ((providerId, providerElem) in providersObj) {
                val pObj = providerElem as? JsonObject ?: continue
                val baseUrl = pObj.str("baseUrl")?.let { expandEnvRefs(it, envLookup) } ?: ""
                val defaultApi = pObj.str("api") ?: KnownApi.OPENAI_COMPLETIONS
                val providerHeaders = parseHeaders(pObj["headers"], envLookup)
                val rawApiKey = pObj.str("apiKey")
                if (!rawApiKey.isNullOrBlank()) {
                    val resolvedKey = expandEnvRefs(rawApiKey, envLookup)
                    if (resolvedKey.isNotBlank()) {
                        apiKeys[providerId] = resolvedKey
                    }
                }
                val modelArr = pObj["models"] as? JsonArray ?: continue
                for (mElem in modelArr) {
                    val mObj = mElem as? JsonObject ?: continue
                    val parsed = parseSingleModel(
                        obj = mObj,
                        defaultProvider = providerId,
                        defaultApi = defaultApi,
                        defaultBaseUrl = baseUrl,
                        defaultHeaders = providerHeaders,
                        envLookup = envLookup,
                    )
                    if (parsed != null) {
                        models += parsed
                    } else {
                        diagnostics += "Skipped invalid model entry under provider '$providerId' in $sourceLabel"
                    }
                }
            }
        }

        // 2. Flat models array: { "models": [ { id, provider, api, baseUrl, ... } ] }
        val flatArr = root["models"] as? JsonArray
        if (flatArr != null) {
            for (mElem in flatArr) {
                val mObj = mElem as? JsonObject ?: continue
                val parsed = parseSingleModel(
                    obj = mObj,
                    defaultProvider = mObj.str("provider") ?: "custom",
                    defaultApi = mObj.str("api") ?: KnownApi.OPENAI_COMPLETIONS,
                    defaultBaseUrl = mObj.str("baseUrl")?.let { expandEnvRefs(it, envLookup) } ?: "",
                    defaultHeaders = emptyMap(),
                    envLookup = envLookup,
                )
                if (parsed != null) {
                    models += parsed
                } else {
                    diagnostics += "Skipped invalid flat model entry in $sourceLabel"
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
    ): LoadedModelsConfig {
        val text = runCatching { fs.readText(path) }.getOrElse { err ->
            return LoadedModelsConfig(diagnostics = listOf("Failed to read $path: ${err.message}"))
        }
        return parseModelsJson(text, sourceLabel = path, envLookup = envLookup)
    }

    private fun parseSingleModel(
        obj: JsonObject,
        defaultProvider: String,
        defaultApi: String,
        defaultBaseUrl: String,
        defaultHeaders: Map<String, String>,
        envLookup: (String) -> String?,
    ): Model? {
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: id
        val provider = obj.str("provider")?.takeIf { it.isNotBlank() } ?: defaultProvider
        val api = obj.str("api")?.takeIf { it.isNotBlank() } ?: defaultApi
        val baseUrl = obj.str("baseUrl")?.let { expandEnvRefs(it, envLookup) } ?: defaultBaseUrl
        val reasoning = obj["reasoning"]?.jsonPrimitive?.booleanOrNull ?: false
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
                input = costObj["input"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                output = costObj["output"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                cacheRead = costObj["cacheRead"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                cacheWrite = costObj["cacheWrite"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            )
        } else {
            ModelCost()
        }

        val contextWindow = obj["contextWindow"]?.jsonPrimitive?.intOrNull ?: 128_000
        val maxTokens = obj["maxTokens"]?.jsonPrimitive?.intOrNull ?: 16_384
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
            runCatching { PiAiJson.decodeFromJsonElement(ModelCompat.serializer(), c) }.getOrNull()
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

    private fun parseHeaders(elem: JsonElement?, envLookup: (String) -> String?): Map<String, String> {
        val obj = elem as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in obj) {
            val raw = (v as? JsonPrimitive)?.contentOrNull ?: continue
            out[k] = expandEnvRefs(raw, envLookup)
        }
        return out
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal fun expandEnvRefs(raw: String, envLookup: (String) -> String?): String {
        if ('$' !in raw) return raw
        val braced = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}")
        val step1 = braced.replace(raw) { m -> envLookup(m.groupValues[1]) ?: "" }
        val bare = Regex("^\\$([A-Za-z_][A-Za-z0-9_]*)$")
        return bare.matchEntire(step1)?.let { m -> envLookup(m.groupValues[1]) ?: "" } ?: step1
    }
}
