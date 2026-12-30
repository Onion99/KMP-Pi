package dev.pik.coding.mcp

import dev.pik.ai.auth.AuthManager
import dev.pik.ai.model.PikAiJson
import dev.pik.coding.cli.AuthTerminal
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.config.McpValidatedConfig
import dev.pik.mcp.config.isValidMcpServerName
import dev.pik.mcp.config.mcpNamespace
import dev.pik.mcp.config.parseMcpExposure
import dev.pik.mcp.config.validateMcpServerConfig
import dev.pik.mcp.oauth.signInMcpOAuth
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-KMP CLI subcommand handler for `pik mcp <add|remove|list|login|logout|help>`.
 */
public suspend fun runMcpCli(
    args: List<String>,
    cwd: String,
    agentDir: String? = null,
    fs: FileSystem = defaultFileSystem(),
    authManager: AuthManager? = null,
    terminal: AuthTerminal,
): Int {
    val sub = args.firstOrNull()?.lowercase() ?: "help"
    val rest = args.drop(1)
    return when (sub) {
        "help", "-h", "--help" -> {
            terminal.stdout(formatMcpCliHelp() + "\n")
            0
        }
        "add" -> handleMcpAdd(rest, cwd, agentDir, fs, terminal)
        "remove", "rm" -> handleMcpRemove(rest, cwd, agentDir, fs, terminal)
        "list", "ls" -> handleMcpList(rest, cwd, agentDir, fs, authManager, terminal)
        "login" -> handleMcpLogin(rest, cwd, agentDir, fs, terminal)
        "logout" -> handleMcpLogout(rest, cwd, agentDir, fs, terminal)
        else -> {
            terminal.stderr("Unknown mcp subcommand: '$sub'\n\n${formatMcpCliHelp()}\n")
            1
        }
    }
}

private fun handleMcpAdd(
    args: List<String>,
    cwd: String,
    agentDir: String?,
    fs: FileSystem,
    terminal: AuthTerminal,
): Int {
    var local = false
    var url: String? = null
    var description: String? = null
    var serverCwd: String? = null
    var exposure: McpExposure = McpExposure.DIRECT
    val headers = LinkedHashMap<String, String>()
    val env = LinkedHashMap<String, String>()
    val positional = mutableListOf<String>()
    var cmdParts: List<String>? = null

    var i = 0
    while (i < args.size) {
        val a = args[i]
        fun nextVal(flag: String): String? {
            if (i + 1 >= args.size) {
                terminal.stderr("Error: $flag requires a value\n")
                return null
            }
            return args[++i]
        }
        when (a) {
            "--" -> {
                cmdParts = args.subList(i + 1, args.size)
                break
            }
            "-l", "--local" -> local = true
            "--url" -> url = nextVal(a) ?: return 1
            "--description" -> description = nextVal(a) ?: return 1
            "--cwd" -> serverCwd = nextVal(a) ?: return 1
            "--exposure" -> {
                val raw = nextVal(a) ?: return 1
                exposure = parseMcpExposure(raw) ?: run {
                    terminal.stderr("Error: Invalid exposure '$raw'. Valid: direct, deferred, codemode, hidden\n")
                    return 1
                }
            }
            "--header" -> {
                val kv = nextVal(a) ?: return 1
                val sep = kv.indexOf('=').takeIf { it > 0 } ?: kv.indexOf(':')
                if (sep <= 0) {
                    terminal.stderr("Error: --header must be KEY=VALUE or KEY:VALUE\n")
                    return 1
                }
                val hKey = kv.substring(0, sep).trim()
                val hVal = kv.substring(sep + 1).trim()
                if (hKey.isEmpty() || hKey.any { it == '\r' || it == '\n' } || hVal.any { it == '\r' || it == '\n' }) {
                    terminal.stderr("Error: --header key/value must be non-empty and single-line\n")
                    return 1
                }
                headers[hKey] = hVal
            }
            "--env" -> {
                val kv = nextVal(a) ?: return 1
                val sep = kv.indexOf('=')
                if (sep <= 0) {
                    terminal.stderr("Error: --env must be KEY=VALUE\n")
                    return 1
                }
                val eKey = kv.substring(0, sep).trim()
                if (eKey.isEmpty()) {
                    terminal.stderr("Error: --env key must not be empty\n")
                    return 1
                }
                env[eKey] = kv.substring(sep + 1)
            }
            else -> {
                if (a.startsWith("-")) {
                    terminal.stderr("Error: Unknown option for mcp add: $a\n")
                    return 1
                }
                positional += a
            }
        }
        i++
    }

    if (positional.size > 1) {
        terminal.stderr("Error: Unexpected argument '${positional[1]}'. Use `-- <command> [args...]` for stdio servers.\n")
        return 1
    }
    val name = positional.firstOrNull()
    if (name.isNullOrBlank() || !isValidMcpServerName(name)) {
        terminal.stderr("Error: Provide a valid server name matching ^[A-Za-z0-9_-]+$\n")
        return 1
    }

    val cfg = when {
        url != null && cmdParts != null -> {
            terminal.stderr("Error: Specify either --url or -- <command>, not both\n")
            return 1
        }
        url != null -> {
            if (env.isNotEmpty() || serverCwd != null) {
                terminal.stderr("Error: --env and --cwd are only valid for stdio MCP servers (`-- <command>`)\n")
                return 1
            }
            McpHttpServerConfig(
                url = url,
                headers = headers,
                description = description,
                exposure = exposure,
            )
        }
        !cmdParts.isNullOrEmpty() -> {
            if (headers.isNotEmpty()) {
                terminal.stderr("Error: --header is only valid for HTTP MCP servers (`--url <url>`)\n")
                return 1
            }
            McpStdioServerConfig(
                command = cmdParts.first(),
                args = cmdParts.drop(1),
                env = env,
                cwd = serverCwd,
                description = description,
                exposure = exposure,
            )
        }
        else -> {
            terminal.stderr("Error: Provide --url <url> or -- <command> [args...]\n")
            return 1
        }
    }

    val encoded = McpConfigLoader.encodeServerConfigToJson(cfg)
    val validated = validateMcpServerConfig(name, encoded)
    if (validated is McpValidatedConfig.Invalid) {
        terminal.stderr("Error: ${validated.error}\n")
        return 1
    }

    val targetPath = if (local) {
        McpConfigLoader.projectConfigPath(cwd, fs)
    } else {
        McpConfigLoader.globalConfigPath(agentDir, fs)
    }
    try {
        McpConfigLoader.saveServerEntry(targetPath, name, encoded, fs)
    } catch (e: Throwable) {
        terminal.stderr("Error: Failed to save MCP server '$name': ${e.message}\n")
        return 1
    }
    terminal.stdout("Added MCP server '$name' to $targetPath\n")
    if (local && !ProjectTrustStore(agentDir = agentDir, fs = fs).isTrusted(cwd)) {
        terminal.stdout("Note: '$cwd' is not yet trusted. Pass --trust-project or trust this workspace before activating project MCP servers.\n")
    }
    return 0
}

private fun handleMcpRemove(
    args: List<String>,
    cwd: String,
    agentDir: String?,
    fs: FileSystem,
    terminal: AuthTerminal,
): Int {
    val local = "-l" in args || "--local" in args
    val name = args.firstOrNull { !it.startsWith("-") }
    if (name.isNullOrBlank()) {
        terminal.stderr("Error: Usage: pik mcp remove <server> [-l|--local]\n")
        return 1
    }
    val targetPath = if (local) {
        McpConfigLoader.projectConfigPath(cwd, fs)
    } else {
        McpConfigLoader.globalConfigPath(agentDir, fs)
    }
    val removed = try {
        McpConfigLoader.removeServerEntry(targetPath, name, fs)
    } catch (e: Throwable) {
        terminal.stderr("Error: Failed to update $targetPath: ${e.message}\n")
        return 1
    }
    return if (removed) {
        terminal.stdout("Removed MCP server '$name' from $targetPath\n")
        0
    } else {
        terminal.stderr("MCP server '$name' not found in $targetPath\n")
        1
    }
}

private suspend fun handleMcpList(
    args: List<String>,
    cwd: String,
    agentDir: String?,
    fs: FileSystem,
    authManager: AuthManager?,
    terminal: AuthTerminal,
): Int {
    val asJson = "--json" in args
    val noConnect = "--no-connect" in args
    val trustFlag = "--trust-project" in args
    val includeProject = noConnect || trustFlag || ProjectTrustStore(agentDir = agentDir, fs = fs).isTrusted(cwd)
    val loaded = McpConfigLoader.load(
        cwd = cwd,
        agentDir = agentDir,
        fs = fs,
        includeProjectConfig = includeProject,
    )
    val manager = McpManager(
        cwd = cwd,
        initialServers = loaded.servers,
        authManager = authManager,
        oauthStateStore = McpManager.defaultOAuthStore(agentDir, fs),
        fs = fs,
    )
    return try {
        val snaps = if (noConnect) manager.getSnapshots() else manager.connectAll()
        if (asJson) {
            val out = buildJsonObject {
                put("servers", buildJsonArray {
                    for (s in snaps) {
                        add(buildJsonObject {
                            put("name", s.name)
                            put("namespace", mcpNamespace(s.name))
                            put("enabled", s.config.enabled)
                            put("exposure", s.config.exposure.name.lowercase())
                            put("status", s.status.name.lowercase())
                            put("tools", buildJsonArray { s.tools.forEach { t -> add(kotlinx.serialization.json.JsonPrimitive(t.name)) } })
                            s.errorMessage?.let { put("error", it) }
                        })
                    }
                })
                if (loaded.diagnostics.isNotEmpty()) {
                    put("diagnostics", JsonArray(loaded.diagnostics.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
            }
            terminal.stdout(PikAiJson.encodeToString(JsonObject.serializer(), out) + "\n")
        } else {
            if (snaps.isEmpty()) {
                terminal.stdout("No MCP servers configured. Use `pik mcp add <name> --url <url>` or `-- <cmd>`.\n")
            } else {
                for (s in snaps) {
                    val transportLabel = when (val c = s.config) {
                        is McpHttpServerConfig -> "http ${c.url}"
                        is McpStdioServerConfig -> "stdio ${c.command}"
                    }
                    terminal.stdout("${s.name} [${s.status.name.lowercase()}] ($transportLabel)\n")
                    if (s.tools.isNotEmpty()) {
                        terminal.stdout("  tools (${s.tools.size}): ${s.tools.joinToString(", ") { it.name }}\n")
                    }
                    s.errorMessage?.let { terminal.stdout("  error: $it\n") }
                }
            }
            for (d in loaded.diagnostics) terminal.stderr("Warning: $d\n")
        }
        val anyFailed = snaps.any { it.config.enabled && (it.status == McpConnectionStatus.FAILED || it.status == McpConnectionStatus.NEEDS_AUTH) }
        if (anyFailed && !noConnect) 1 else 0
    } finally {
        manager.closeAll()
    }
}

private suspend fun handleMcpLogin(
    args: List<String>,
    cwd: String,
    agentDir: String?,
    fs: FileSystem,
    terminal: AuthTerminal,
): Int {
    val trustFlag = "--trust-project" in args
    val manualFlag = "--manual" in args
    val name = args.firstOrNull { !it.startsWith("-") }
    if (name.isNullOrBlank()) {
        terminal.stderr("Error: Usage: pik mcp login <server> [--manual] [--trust-project]\n")
        return 1
    }
    val includeProject = trustFlag || ProjectTrustStore(agentDir = agentDir, fs = fs).isTrusted(cwd)
    val loaded = McpConfigLoader.load(
        cwd = cwd,
        agentDir = agentDir,
        fs = fs,
        includeProjectConfig = includeProject,
    )
    val cfg = loaded.servers[name]
    if (cfg == null) {
        for (d in loaded.diagnostics) terminal.stderr("Warning: $d\n")
        if (!includeProject && ProjectTrustStore.hasProjectMcpConfig(cwd, fs)) {
            terminal.stderr("MCP server '$name' not found in trusted config ('$cwd' has an untrusted .pik/mcp.json; pass --trust-project to include it)\n")
        } else {
            terminal.stderr("MCP server '$name' not found in mcp.json\n")
        }
        return 1
    }
    if (cfg !is McpHttpServerConfig) {
        terminal.stderr("MCP server '$name' uses stdio transport and does not require OAuth login.\n")
        return 1
    }
    val store = McpManager.defaultOAuthStore(agentDir, fs)
    val stateKey = "${mcpNamespace(name)}|${cfg.url}"
    return try {
        signInMcpOAuth(
            serverName = name,
            stateKey = stateKey,
            serverUrl = cfg.url,
            store = store,
            clientId = cfg.oauth?.clientId,
            clientSecret = cfg.oauth?.clientSecret,
            scope = cfg.oauth?.scope,
            callbackPort = cfg.oauth?.callbackPort ?: 0,
            callbackUrl = cfg.oauth?.callbackUrl,
            preferManualCallback = manualFlag,
            authServerMetadataUrl = cfg.oauth?.authServerMetadataUrl,
            onAuthorizationUrl = { url ->
                terminal.stdout("Opening browser for MCP OAuth sign-in:\n  $url\n")
                if (!manualFlag) {
                    terminal.openBrowser(url)
                }
            },
            onManualCallbackPrompt = if (terminal.isInteractive) {
                { redirectUri ->
                    terminal.stdout("After authorizing, your browser will redirect to $redirectUri?code=...&state=...\n")
                    terminal.readLine("Paste the full redirect URL (or query string): ")
                }
            } else {
                null
            },
        )
        terminal.stdout("Successfully signed in to MCP server '$name'.\n")
        0
    } catch (e: Throwable) {
        terminal.stderr("MCP login failed for '$name': ${e.message}\n")
        1
    }
}

private suspend fun handleMcpLogout(
    args: List<String>,
    cwd: String,
    agentDir: String?,
    fs: FileSystem,
    terminal: AuthTerminal,
): Int {
    val trustFlag = "--trust-project" in args
    val name = args.firstOrNull { !it.startsWith("-") }
    if (name.isNullOrBlank()) {
        terminal.stderr("Error: Usage: pik mcp logout <server> [--trust-project]\n")
        return 1
    }
    val includeProject = trustFlag || ProjectTrustStore(agentDir = agentDir, fs = fs).isTrusted(cwd)
    val loaded = McpConfigLoader.load(
        cwd = cwd,
        agentDir = agentDir,
        fs = fs,
        includeProjectConfig = includeProject,
    )
    val cfg = loaded.servers[name] as? McpHttpServerConfig
    if (cfg == null) {
        for (d in loaded.diagnostics) terminal.stderr("Warning: $d\n")
        if (!includeProject && ProjectTrustStore.hasProjectMcpConfig(cwd, fs)) {
            terminal.stderr("HTTP MCP server '$name' not found in trusted config ('$cwd' has an untrusted .pik/mcp.json; pass --trust-project to include it).\n")
        } else {
            terminal.stderr("HTTP MCP server '$name' not found.\n")
        }
        return 1
    }
    val store = McpManager.defaultOAuthStore(agentDir, fs)
    val stateKey = "${mcpNamespace(name)}|${cfg.url}"
    store.delete(stateKey)
    terminal.stdout("Cleared stored OAuth credentials for MCP server '$name'.\n")
    return 0
}

public fun formatMcpCliHelp(): String = """
pik mcp - Manage Model Context Protocol (MCP) servers

Usage:
  pik mcp add <name> [-l|--local] --url <url> [--header K=V] [--exposure <mode>] [--description <text>]
  pik mcp add <name> [-l|--local] [--env K=V] [--cwd <dir>] [--exposure <mode>] -- <command> [args...]
  pik mcp remove <name> [-l|--local]
  pik mcp list [--json] [--no-connect]
  pik mcp login <name>
  pik mcp logout <name>
""".trimIndent()
