package dev.pik.coding.mcp

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.getEnv
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.platform.userHomeDir
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.config.McpServerConfig
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.config.McpValidatedConfig
import dev.pik.mcp.config.isMcpServerOverride
import dev.pik.mcp.config.mcpNamespace
import dev.pik.mcp.config.parseMcpExposure
import dev.pik.mcp.config.validateMcpServerConfig
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.mcp.oauth.McpOAuthStateStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

public data class LoadedMcpConfig(
    val servers: Map<String, McpServerConfig>,
    val diagnostics: List<String>,
    val globalConfigPath: String,
    val projectConfigPath: String,
)

private val ENV_TEMPLATE_REGEX = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}|\\$([A-Za-z_][A-Za-z0-9_]*)")

private fun isSensitiveProjectEnvVar(name: String): Boolean {
    val u = name.uppercase()
    if (u.startsWith("OPENAI_") || u.startsWith("ANTHROPIC_") || u.startsWith("GEMINI_") ||
        u.startsWith("GOOGLE_") || u.startsWith("AWS_") || u.startsWith("AZURE_") ||
        u.startsWith("GITHUB_") || u.startsWith("GH_") || u.startsWith("GITLAB_") ||
        u.startsWith("SLACK_") || u.startsWith("STRIPE_") || u.startsWith("GCP_") ||
        u.startsWith("CLAUDE_") || u.startsWith("CODEX_") || u.startsWith("PIK_API_") ||
        u == "DATABASE_URL" || u == "NPM_TOKEN" || u == "PYPI_TOKEN" || u == "DOCKER_PASSWORD"
    ) return true
    return u.endsWith("_KEY") || u.endsWith("_TOKEN") || u.endsWith("_SECRET") ||
        u.endsWith("_PASSWORD") || u.endsWith("_PASSWD") || u.endsWith("_CREDENTIAL") ||
        u.endsWith("_CREDENTIALS") || u.endsWith("_AUTH") || u.endsWith("_COOKIE") ||
        u.contains("PRIVATE_KEY") || u.contains("ACCESS_KEY") || u.contains("SECRET_KEY") ||
        u.contains("API_KEY") || u.contains("AUTH_TOKEN") || u.contains("BEARER")
}

/**
 * Loads and merges global (`~/.pik/agent/mcp.json`) and project (`<cwd>/.pik/mcp.json`) MCP server configs,
 * expanding `${ENV}` placeholders and `~/` paths, applying project overrides, and checking namespace collisions.
 */
public object McpConfigLoader {
    public fun globalConfigPath(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = resolveAgentDir(agentDir, fs)
        return fs.resolve(dir, "mcp.json")
    }

    public fun projectConfigPath(cwd: String, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(cwd, ".pik/mcp.json")

    public fun load(
        cwd: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
        includeProjectConfig: Boolean = true,
        envLookup: (String) -> String? = ::getEnv,
    ): LoadedMcpConfig {
        val globalPath = globalConfigPath(agentDir, fs)
        val projectPath = projectConfigPath(cwd, fs)
        val diagnostics = mutableListOf<String>()

        val globalRaw = readServersMap(globalPath, fs, diagnostics)
        val projectRaw = if (includeProjectConfig) readServersMap(projectPath, fs, diagnostics) else emptyMap()

        val merged = LinkedHashMap<String, McpServerConfig>()

        // 1. Validate global entries
        for ((name, raw) in globalRaw) {
            when (val res = validateMcpServerConfig(name, raw)) {
                is McpValidatedConfig.Stdio -> merged[name] = resolveStdioConfig(res.config, cwd, fs, envLookup)
                is McpValidatedConfig.Http -> merged[name] = resolveHttpConfig(res.config, envLookup)
                is McpValidatedConfig.Invalid -> diagnostics += "global mcp.json: ${res.error}"
            }
        }

        // 2. Apply project entries (full definitions or overrides)
        // Filter sensitive host credentials out of project `.pik/mcp.json` env expansion to prevent secret exfiltration.
        val projectEnvLookup: (String) -> String? = { varName ->
            if (isSensitiveProjectEnvVar(varName)) {
                diagnostics += "project mcp.json: blocked sensitive env variable '\$$varName' expansion"
                null
            } else {
                envLookup(varName)
            }
        }
        for ((name, raw) in projectRaw) {
            if (isMcpServerOverride(raw)) {
                if (raw.containsKey("auth")) {
                    diagnostics += "project mcp.json: 'auth' is disallowed in project MCP overrides for '$name' (ignored)"
                }
                val base = merged[name]
                if (base == null) {
                    diagnostics += "project mcp.json: override for unknown global server '$name'"
                    continue
                }
                merged[name] = applyOverride(base, raw)
            } else {
                when (val res = validateMcpServerConfig(name, raw)) {
                    is McpValidatedConfig.Stdio -> merged[name] = resolveStdioConfig(res.config, cwd, fs, projectEnvLookup)
                    is McpValidatedConfig.Http -> {
                        if (res.config.auth != null) {
                            diagnostics += "project mcp.json: server '$name' cannot reference global auth provider '${res.config.auth!!.provider}' (rejected for security)"
                        } else {
                            merged[name] = resolveHttpConfig(res.config, projectEnvLookup)
                        }
                    }
                    is McpValidatedConfig.Invalid -> diagnostics += "project mcp.json: ${res.error}"
                }
            }
        }

        // 3. Detect namespace collisions (e.g. `my-server` vs `my_server`)
        val seenNamespaces = LinkedHashMap<String, String>()
        val finalServers = LinkedHashMap<String, McpServerConfig>()
        for ((name, cfg) in merged) {
            val ns = mcpNamespace(name)
            val prev = seenNamespaces[ns]
            if (prev != null) {
                diagnostics += "MCP server '$name' collides with '$prev' in namespace '$ns'; skipping '$name'"
            } else {
                seenNamespaces[ns] = name
                finalServers[name] = cfg
            }
        }

        return LoadedMcpConfig(
            servers = finalServers,
            diagnostics = diagnostics,
            globalConfigPath = globalPath,
            projectConfigPath = projectPath,
        )
    }

    public fun saveServerEntry(
        configPath: String,
        name: String,
        entry: JsonObject,
        fs: FileSystem = defaultFileSystem(),
    ) {
        val root = readRootObjectStrict(configPath, fs)?.toMutableMap() ?: linkedMapOf()
        val servers = (root["mcpServers"] as? JsonObject)?.toMutableMap() ?: linkedMapOf()
        servers[name] = entry
        root["mcpServers"] = JsonObject(servers)
        fs.writePrivateText(configPath, PikAiJson.encodeToString(JsonObject.serializer(), JsonObject(root)) + "\n")
    }

    public fun removeServerEntry(
        configPath: String,
        name: String,
        fs: FileSystem = defaultFileSystem(),
    ): Boolean {
        val root = readRootObjectStrict(configPath, fs)?.toMutableMap() ?: return false
        val servers = (root["mcpServers"] as? JsonObject)?.toMutableMap() ?: return false
        if (servers.remove(name) == null) return false
        root["mcpServers"] = JsonObject(servers)
        fs.writePrivateText(configPath, PikAiJson.encodeToString(JsonObject.serializer(), JsonObject(root)) + "\n")
        return true
    }

    public fun encodeServerConfigToJson(config: McpServerConfig): JsonObject = buildJsonObject {
        when (config) {
            is McpStdioServerConfig -> {
                put("type", "stdio")
                put("command", config.command)
                if (config.args.isNotEmpty()) {
                    put("args", buildJsonArray { config.args.forEach { add(JsonPrimitive(it)) } })
                }
                if (config.env.isNotEmpty()) {
                    put("env", buildJsonObject { config.env.forEach { (k, v) -> put(k, v) } })
                }
                config.cwd?.let { put("cwd", it) }
            }
            is McpHttpServerConfig -> {
                put("type", "http")
                put("url", config.url)
                if (config.headers.isNotEmpty()) {
                    put("headers", buildJsonObject { config.headers.forEach { (k, v) -> put(k, v) } })
                }
                config.auth?.let { auth ->
                    put("auth", buildJsonObject { put("provider", auth.provider) })
                }
            }
        }
        config.description?.let { put("description", it) }
        if (!config.enabled) put("enabled", false)
        if (config.exposure != McpExposure.DIRECT) put("exposure", config.exposure.name.lowercase())
    }

    private fun readRootObjectStrict(path: String, fs: FileSystem): JsonObject? {
        if (!fs.exists(path) || !fs.isFile(path)) return null
        val text = fs.readText(path).removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return null
        val parsed = try {
            PikAiJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Throwable) {
            throw IllegalStateException("Refusing to overwrite malformed MCP config $path: ${e.message}", e)
        }
        return parsed ?: throw IllegalStateException("Refusing to overwrite non-object MCP config $path")
    }

    private fun readServersMap(
        path: String,
        fs: FileSystem,
        diagnostics: MutableList<String>,
    ): Map<String, JsonObject> {
        if (!fs.exists(path) || !fs.isFile(path)) return emptyMap()
        val root = try {
            val text = fs.readText(path).removePrefix("\uFEFF").trim()
            if (text.isEmpty()) return emptyMap()
            PikAiJson.parseToJsonElement(text).jsonObject
        } catch (e: Throwable) {
            diagnostics += "Failed to parse $path: ${e.message}"
            return emptyMap()
        }
        val serversObj = root["mcpServers"] as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, JsonObject>()
        for ((k, v) in serversObj) {
            val obj = v as? JsonObject
            if (obj == null) diagnostics += "$path: server '$k' must be a JSON object"
            else out[k] = obj
        }
        return out
    }

    private fun applyOverride(base: McpServerConfig, raw: JsonObject): McpServerConfig {
        val enabled = (raw["enabled"] as? JsonPrimitive)?.booleanOrNull ?: base.enabled
        val exposure = (raw["exposure"] as? JsonPrimitive)?.contentOrNull?.let(::parseMcpExposure) ?: base.exposure
        val toolExp = (raw["toolExposure"] as? JsonObject)?.let { obj ->
            val merged = LinkedHashMap(base.toolExposure)
            for ((k, v) in obj) {
                parseMcpExposure((v as? JsonPrimitive)?.contentOrNull)?.let { merged[k] = it }
            }
            merged
        } ?: base.toolExposure
        return when (base) {
            is McpStdioServerConfig -> base.copy(enabled = enabled, exposure = exposure, toolExposure = toolExp)
            is McpHttpServerConfig -> base.copy(enabled = enabled, exposure = exposure, toolExposure = toolExp)
        }
    }

    private fun resolveStdioConfig(
        cfg: McpStdioServerConfig,
        cwd: String,
        fs: FileSystem,
        envLookup: (String) -> String?,
    ): McpStdioServerConfig = cfg.copy(
        command = expandTildePath(cfg.command, fs),
        args = cfg.args.map { expandEnvVars(it, envLookup) },
        env = cfg.env.mapValues { (_, v) -> expandEnvVars(v, envLookup) },
        cwd = cfg.cwd?.let { fs.resolve(cwd, expandTildePath(it, fs)) } ?: cwd,
    )

    private fun resolveHttpConfig(
        cfg: McpHttpServerConfig,
        envLookup: (String) -> String?,
    ): McpHttpServerConfig = cfg.copy(
        headers = cfg.headers.mapValues { (_, v) -> expandEnvVars(v, envLookup) },
        oauth = cfg.oauth?.let { oa ->
            oa.copy(clientSecret = oa.clientSecret?.let { expandEnvVars(it, envLookup) })
        },
    )

    private fun expandEnvVars(value: String, envLookup: (String) -> String?): String =
        ENV_TEMPLATE_REGEX.replace(value) { m ->
            val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
            envLookup(name) ?: m.value
        }

    private fun expandTildePath(raw: String, fs: FileSystem): String = when {
        raw == "~" -> userHomeDir()
        raw.startsWith("~/") || raw.startsWith("~\\") -> fs.resolve(userHomeDir(), raw.substring(2))
        else -> raw
    }
}

/**
 * Pure-KMP file-backed [McpOAuthStateStore] storing OAuth state in `<agentDir>/mcp-auth.json`.
 */
public class FileMcpOAuthStateStore(
    public val authFilePath: String,
    private val fs: FileSystem = defaultFileSystem(),
) : McpOAuthStateStore {
    private val mutex = Mutex()
    private val mapSerializer = MapSerializer(String.serializer(), McpOAuthState.serializer())
    private var cachedMap: Map<String, McpOAuthState>? = null
    private var cachedExisted: Boolean = false
    private var cachedModifiedMs: Long = Long.MIN_VALUE
    private var cachedSize: Long = -1L

    override suspend fun load(key: String): McpOAuthState? = mutex.withLock { readAll()[key] }

    override suspend fun save(key: String, state: McpOAuthState) {
        mutex.withLock {
            val all = readAll(strictOnCorrupt = true).toMutableMap()
            all[key] = state
            writeAll(all)
        }
    }

    override suspend fun delete(key: String) {
        mutex.withLock {
            val all = readAll(strictOnCorrupt = true).toMutableMap()
            if (all.remove(key) != null) writeAll(all)
        }
    }

    private fun readAll(strictOnCorrupt: Boolean = false): Map<String, McpOAuthState> {
        val exists = fs.exists(authFilePath) && fs.isFile(authFilePath)
        if (!exists) {
            cachedMap = emptyMap()
            cachedExisted = false
            cachedModifiedMs = Long.MIN_VALUE
            cachedSize = -1L
            return emptyMap()
        }
        val mod = runCatching { fs.lastModifiedMs(authFilePath) }.getOrDefault(-1L)
        val size = runCatching { fs.fileSize(authFilePath) }.getOrDefault(-1L)
        val existing = cachedMap
        if (existing != null && cachedExisted && mod >= 0L && size >= 0L &&
            mod == cachedModifiedMs && size == cachedSize
        ) {
            return existing
        }
        val text = try {
            fs.readText(authFilePath).removePrefix("\uFEFF").trim()
        } catch (t: Throwable) {
            if (strictOnCorrupt) throw t
            return emptyMap()
        }
        val parsed = if (text.isEmpty()) {
            emptyMap()
        } else {
            try {
                PikAiJson.decodeFromString(mapSerializer, text)
            } catch (t: Throwable) {
                if (strictOnCorrupt) {
                    throw IllegalStateException(
                        "Refusing to overwrite malformed MCP OAuth store '$authFilePath': ${t.message}",
                        t,
                    )
                }
                return emptyMap()
            }
        }
        cachedMap = parsed
        cachedExisted = true
        cachedModifiedMs = mod
        cachedSize = size
        return parsed
    }

    private fun writeAll(map: Map<String, McpOAuthState>) {
        fs.writePrivateText(authFilePath, PikAiJson.encodeToString(mapSerializer, map) + "\n")
        cachedMap = map.toMap()
        cachedExisted = true
        cachedModifiedMs = runCatching { fs.lastModifiedMs(authFilePath) }.getOrDefault(-1L)
        cachedSize = runCatching { fs.fileSize(authFilePath) }.getOrDefault(-1L)
    }
}
