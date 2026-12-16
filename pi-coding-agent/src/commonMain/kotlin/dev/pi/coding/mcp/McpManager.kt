package dev.pi.coding.mcp

import dev.pi.agent.AgentTool
import dev.pi.agent.AgentToolResult
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.TextContent
import dev.pi.coding.cli.PI_KMP_VERSION
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import dev.pi.mcp.client.McpClient
import dev.pi.mcp.client.McpClientOptions
import dev.pi.mcp.client.McpRequestOptions
import dev.pi.mcp.config.McpExposure
import dev.pi.mcp.config.McpHttpServerConfig
import dev.pi.mcp.config.McpServerConfig
import dev.pi.mcp.config.McpStdioServerConfig
import dev.pi.mcp.config.createMcpToolName
import dev.pi.mcp.config.mcpNamespace
import dev.pi.mcp.config.mcpServerSummary
import dev.pi.mcp.config.normalizeMcpInputSchema
import dev.pi.mcp.oauth.BearerTokenAuthProvider
import dev.pi.mcp.oauth.McpAuthProvider
import dev.pi.mcp.oauth.McpOAuthAuthorizationRequiredError
import dev.pi.mcp.oauth.McpOAuthStateStore
import dev.pi.mcp.oauth.StoredMcpOAuthProvider
import dev.pi.mcp.protocol.McpAuthRequiredError
import dev.pi.mcp.protocol.McpRoot
import dev.pi.mcp.protocol.McpSessionExpiredError
import dev.pi.mcp.protocol.McpTool
import dev.pi.mcp.protocol.limitMcpContent
import dev.pi.mcp.protocol.toMcpModelContent
import dev.pi.mcp.transport.McpTransport
import dev.pi.mcp.transport.StdioTransportOptions
import dev.pi.mcp.transport.StreamableHttpTransport
import dev.pi.mcp.transport.StreamableHttpTransportOptions
import dev.pi.mcp.transport.createStdioTransport
import dev.pi.schema.schemaObject
import dev.pi.schema.schemaString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

public enum class McpConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    NEEDS_AUTH,
    FAILED,
    CLOSED,
}

public data class McpServerSnapshot(
    val name: String,
    val config: McpServerConfig,
    val status: McpConnectionStatus,
    val tools: List<McpTool> = emptyList(),
    val hasResources: Boolean = false,
    val instructions: String? = null,
    val errorMessage: String? = null,
)

/**
 * Manages MCP server connections for a coding-agent session, bridging MCP tools & resources
 * into [AgentTool]s with deterministic `mcp__<server>__<tool>` naming, output limits, and reconnects.
 */
public class McpManager(
    public val cwd: String,
    initialServers: Map<String, McpServerConfig> = emptyMap(),
    private val authManager: AuthManager? = null,
    private val oauthStateStore: McpOAuthStateStore? = null,
    private val fs: FileSystem = defaultFileSystem(),
    private val transportFactory: ((name: String, config: McpServerConfig, authProvider: McpAuthProvider?) -> McpTransport)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val mutex = Mutex()
    private val configs = LinkedHashMap(initialServers)
    private val connections = LinkedHashMap<String, ManagedConnection>()
    private val changeListeners = LinkedHashSet<() -> Unit>()

    private class ManagedConnection(
        val name: String,
        val config: McpServerConfig,
        var status: McpConnectionStatus = McpConnectionStatus.DISCONNECTED,
        var client: McpClient? = null,
        var authProvider: McpAuthProvider? = null,
        var tools: List<McpTool> = emptyList(),
        var hasResources: Boolean = false,
        var instructions: String? = null,
        var errorMessage: String? = null,
    )

    public fun onToolsChanged(listener: () -> Unit): () -> Unit {
        changeListeners += listener
        return { changeListeners.remove(listener) }
    }

    public fun getConfiguredServers(): Map<String, McpServerConfig> = LinkedHashMap(configs)

    public fun registerServer(name: String, config: McpServerConfig) {
        configs[name] = config
    }

    public fun getSnapshots(): List<McpServerSnapshot> = configs.map { (name, cfg) ->
        val conn = connections[name]
        if (conn == null) {
            McpServerSnapshot(name = name, config = cfg, status = McpConnectionStatus.DISCONNECTED)
        } else {
            McpServerSnapshot(
                name = name,
                config = conn.config,
                status = conn.status,
                tools = conn.tools,
                hasResources = conn.hasResources,
                instructions = conn.instructions,
                errorMessage = conn.errorMessage,
            )
        }
    }

    public suspend fun connectAll(): List<McpServerSnapshot> {
        val names = configs.entries.filter { it.value.enabled }.map { it.key }
        coroutineScope {
            names.map { name -> async { connectServer(name) } }.awaitAll()
        }
        return getSnapshots()
    }

    public suspend fun connectServer(name: String): McpServerSnapshot {
        val cfg = configs[name] ?: throw IllegalArgumentException("Unknown MCP server: $name")
        val conn = mutex.withLock {
            connections[name]?.client?.let { old -> runCatching { old.close() } }
            ManagedConnection(name = name, config = cfg, status = McpConnectionStatus.CONNECTING).also {
                connections[name] = it
            }
        }

        val authProvider = buildAuthProvider(name, cfg)
        conn.authProvider = authProvider
        val transport = createTransport(name, cfg, authProvider)
        val timeoutMs = (cfg.timeoutSeconds * 1000.0).toLong().coerceAtLeast(1_000L)
        val rootUri = "file:///${cwd.replace('\\', '/').trimStart('/')}"
        val client = McpClient(
            McpClientOptions(
                name = "pi-kmp",
                version = PI_KMP_VERSION,
                protocol = cfg.protocol,
                requestTimeoutMs = timeoutMs,
                connectTimeoutMs = minOf(timeoutMs, 15_000L),
                roots = listOf(McpRoot(uri = rootUri, name = fs.fileName(cwd))),
                scope = scope,
            ),
        )

        return try {
            client.connect(transport)
            val tools = runCatching { client.listTools() }.getOrDefault(emptyList())
            conn.client = client
            conn.tools = tools
            conn.hasResources = client.serverCapabilities.resources != null
            conn.instructions = client.instructions
            conn.status = McpConnectionStatus.CONNECTED
            conn.errorMessage = null

            client.onNotification("notifications/tools/list_changed") {
                scope.launch {
                    runCatching {
                        val updated = client.listTools()
                        conn.tools = updated
                        notifyChanged()
                    }
                }
            }
            client.onClose {
                if (conn.status == McpConnectionStatus.CONNECTED) {
                    conn.status = McpConnectionStatus.DISCONNECTED
                }
            }
            notifyChanged()
            snapshotOf(conn)
        } catch (e: McpOAuthAuthorizationRequiredError) {
            conn.status = McpConnectionStatus.NEEDS_AUTH
            conn.errorMessage = e.message
            runCatching { client.close() }
            snapshotOf(conn)
        } catch (e: McpAuthRequiredError) {
            conn.status = McpConnectionStatus.NEEDS_AUTH
            conn.errorMessage = e.message
            runCatching { client.close() }
            snapshotOf(conn)
        } catch (e: CancellationException) {
            runCatching { client.close() }
            throw e
        } catch (e: Throwable) {
            conn.status = McpConnectionStatus.FAILED
            conn.errorMessage = e.message ?: e.toString()
            runCatching { client.close() }
            snapshotOf(conn)
        }
    }

    /**
     * Builds all currently active [AgentTool]s across connected MCP servers (including resource tools
     * if any connected server advertises `resources` capability).
     */
    public fun buildAgentTools(): List<AgentTool> {
        val result = mutableListOf<AgentTool>()
        val usedNames = HashSet<String>()
        var anyResources = false

        for ((serverName, conn) in connections) {
            if (conn.status != McpConnectionStatus.CONNECTED) continue
            if (!conn.config.enabled || conn.config.exposure == McpExposure.HIDDEN) continue
            if (conn.hasResources) anyResources = true

            for (tool in conn.tools) {
                val toolExp = resolveToolExposure(conn.config, tool.name)
                if (toolExp == McpExposure.HIDDEN) continue
                val agentToolName = createMcpToolName(serverName, tool.name) { it in usedNames }
                usedNames += agentToolName
                result += McpAgentToolAdapter(
                    serverName = serverName,
                    mcpTool = tool,
                    registeredName = agentToolName,
                    manager = this,
                    fs = fs,
                )
            }
        }

        if (anyResources) {
            result += ListMcpResourcesTool(this)
            result += ListMcpResourceTemplatesTool(this)
            result += ReadMcpResourceTool(this)
        }
        return result
    }

    public fun formatPromptSummary(): String? {
        val lines = mutableListOf<String>()
        for (snap in getSnapshots()) {
            if (!snap.config.enabled || snap.config.exposure == McpExposure.HIDDEN) continue
            val ns = mcpNamespace(snap.name)
            val summary = mcpServerSummary(snap.config.description, snap.instructions)?.take(200)
            val statusStr = when (snap.status) {
                McpConnectionStatus.CONNECTED -> "${snap.tools.size} tool(s)"
                McpConnectionStatus.NEEDS_AUTH -> "needs auth (`pi mcp login ${snap.name}`)"
                McpConnectionStatus.FAILED -> "failed: ${snap.errorMessage?.take(80)}"
                else -> snap.status.name.lowercase()
            }
            lines += buildString {
                append("- $ns ($statusStr)")
                if (!summary.isNullOrBlank()) append(": $summary")
            }
        }
        return if (lines.isEmpty()) null else lines.joinToString("\n").take(4096)
    }

    public suspend fun <T> withClient(serverName: String, block: suspend (McpClient) -> T): T {
        val conn = connections[serverName] ?: run {
            connectServer(serverName)
            connections[serverName] ?: throw IllegalArgumentException("Unknown MCP server: $serverName")
        }
        val active = conn.client ?: run {
            connectServer(serverName)
            connections[serverName]?.client
                ?: throw IllegalStateException(
                    "MCP server '$serverName' is not connected (${connections[serverName]?.errorMessage ?: connections[serverName]?.status})",
                )
        }
        return try {
            block(active)
        } catch (_: McpSessionExpiredError) {
            // Reconnect once with a fresh session on HTTP 404
            connectServer(serverName)
            val fresh = connections[serverName]?.client
                ?: throw IllegalStateException("Failed to reconnect MCP server '$serverName' after session expiry")
            block(fresh)
        }
    }

    public fun getConnectedResourceServers(): List<String> =
        connections.values
            .filter { it.status == McpConnectionStatus.CONNECTED && it.hasResources && it.config.exposure != McpExposure.HIDDEN }
            .map { it.name }

    public suspend fun closeAll() {
        val all = mutex.withLock {
            val copy = connections.values.toList()
            connections.clear()
            copy
        }
        for (conn in all) {
            conn.status = McpConnectionStatus.CLOSED
            runCatching { conn.client?.close() }
            runCatching { conn.authProvider?.settled() }
        }
    }

    private fun buildAuthProvider(name: String, cfg: McpServerConfig): McpAuthProvider? {
        if (cfg !is McpHttpServerConfig) return null
        cfg.auth?.provider?.let { providerRef ->
            val am = authManager ?: return null
            return BearerTokenAuthProvider { am.resolveAuth(providerRef)?.auth?.apiKey }
        }
        if (cfg.oauth != null || oauthStateStore != null) {
            val store = oauthStateStore ?: return null
            val key = "${mcpNamespace(name)}|${cfg.url}"
            return StoredMcpOAuthProvider(stateKey = key, serverUrl = cfg.url, store = store)
        }
        return null
    }

    private fun createTransport(
        name: String,
        cfg: McpServerConfig,
        authProvider: McpAuthProvider?,
    ): McpTransport {
        transportFactory?.let { return it(name, cfg, authProvider) }
        return when (cfg) {
            is McpStdioServerConfig -> createStdioTransport(
                StdioTransportOptions(
                    command = cfg.command,
                    args = cfg.args,
                    env = cfg.env,
                    cwd = cfg.cwd ?: cwd,
                ),
            )
            is McpHttpServerConfig -> StreamableHttpTransport(
                StreamableHttpTransportOptions(
                    url = cfg.url,
                    headers = cfg.headers,
                    authProvider = authProvider,
                    scope = scope,
                ),
            )
        }
    }

    private fun resolveToolExposure(cfg: McpServerConfig, toolName: String): McpExposure {
        cfg.toolExposure[toolName]?.let { return it }
        for ((pattern, exp) in cfg.toolExposure) {
            if ('*' in pattern && matchSimpleGlob(pattern, toolName)) return exp
        }
        return cfg.exposure
    }

    private fun matchSimpleGlob(pattern: String, text: String): Boolean {
        val regex = Regex("^" + pattern.split('*').joinToString(".*") { Regex.escape(it) } + "$")
        return regex.matches(text)
    }

    private fun snapshotOf(conn: ManagedConnection): McpServerSnapshot = McpServerSnapshot(
        name = conn.name,
        config = conn.config,
        status = conn.status,
        tools = conn.tools,
        hasResources = conn.hasResources,
        instructions = conn.instructions,
        errorMessage = conn.errorMessage,
    )

    private fun notifyChanged() {
        for (l in changeListeners.toList()) runCatching { l() }
    }

    public companion object {
        public fun defaultOAuthStore(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): FileMcpOAuthStateStore {
            val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
            return FileMcpOAuthStateStore(fs.resolve(dir, "mcp-auth.json"), fs)
        }
    }
}

private class McpAgentToolAdapter(
    private val serverName: String,
    private val mcpTool: McpTool,
    registeredName: String,
    private val manager: McpManager,
    private val fs: FileSystem,
) : AgentTool {
    override val name: String = registeredName
    override val label: String = "${serverName}/${mcpTool.title ?: mcpTool.name}"
    override val description: String = mcpTool.description ?: "MCP tool '${mcpTool.name}' from server '$serverName'"
    override val parameters: JsonObject = normalizeMcpInputSchema(mcpTool.inputSchema)

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val rawResult = manager.withClient(serverName) { client ->
            client.callTool(
                name = mcpTool.name,
                arguments = params,
                requestOptions = McpRequestOptions(),
            )
        }
        val modelContent = toMcpModelContent(
            server = serverName,
            result = rawResult,
            saveOutput = { bytes, ext ->
                val p = fs.createTempFile("pi-mcp-", ext)
                fs.writeBytes(p, bytes)
                p
            },
        )
        val limited = limitMcpContent(
            content = modelContent,
            saveOutput = { text, ext ->
                val p = fs.createTempFile("pi-mcp-", ext)
                fs.writeText(p, text)
                p
            },
        )
        val details = buildJsonObject {
            put("server", serverName)
            put("tool", mcpTool.name)
            rawResult.structuredContent?.let { put("structuredContent", it) }
        }
        return AgentToolResult(
            content = limited.ifEmpty { listOf(TextContent("(empty MCP tool output)")) },
            details = details,
            isError = rawResult.isError == true,
        )
    }
}

private class ListMcpResourcesTool(
    private val manager: McpManager,
) : AgentTool {
    override val name: String = "list_mcp_resources"
    override val label: String = "list_mcp_resources"
    override val description: String = "List available resources from connected MCP servers."
    override val parameters: JsonObject = schemaObject {
        optional("server", schemaString("Optional MCP server name to filter resources"))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val filterServer = params["server"]?.jsonPrimitive?.contentOrNull
        val targets = if (filterServer != null) listOf(filterServer) else manager.getConnectedResourceServers()
        val lines = mutableListOf<String>()
        val itemsArr = buildJsonArray {
            for (srv in targets) {
                val resources = manager.withClient(srv) { it.listResources() }
                for (r in resources) {
                    if (r.uri.startsWith("ui://")) continue
                    lines += "[$srv] ${r.uri} — ${r.title ?: r.name}${r.mimeType?.let { " ($it)" }.orEmpty()}"
                    add(buildJsonObject {
                        put("server", srv)
                        put("uri", r.uri)
                        put("name", r.name)
                        r.mimeType?.let { put("mimeType", it) }
                    })
                }
            }
        }
        val text = if (lines.isEmpty()) "No MCP resources found." else lines.joinToString("\n")
        return AgentToolResult(
            content = listOf(TextContent(text)),
            details = buildJsonObject { put("resources", itemsArr) },
        )
    }
}

private class ListMcpResourceTemplatesTool(
    private val manager: McpManager,
) : AgentTool {
    override val name: String = "list_mcp_resource_templates"
    override val label: String = "list_mcp_resource_templates"
    override val description: String = "List URI resource templates advertised by connected MCP servers."
    override val parameters: JsonObject = schemaObject {
        optional("server", schemaString("Optional MCP server name"))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val filterServer = params["server"]?.jsonPrimitive?.contentOrNull
        val targets = if (filterServer != null) listOf(filterServer) else manager.getConnectedResourceServers()
        val lines = mutableListOf<String>()
        for (srv in targets) {
            val templates = runCatching { manager.withClient(srv) { it.listResourceTemplates() } }.getOrDefault(emptyList())
            for (t in templates) {
                lines += "[$srv] ${t.uriTemplate} — ${t.title ?: t.name}"
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(if (lines.isEmpty()) "No MCP resource templates found." else lines.joinToString("\n"))),
        )
    }
}

private class ReadMcpResourceTool(
    private val manager: McpManager,
) : AgentTool {
    override val name: String = "read_mcp_resource"
    override val label: String = "read_mcp_resource"
    override val description: String = "Read a specific resource URI from a connected MCP server."
    override val parameters: JsonObject = schemaObject {
        required("server", schemaString("MCP server name"))
        required("uri", schemaString("Resource URI to read"))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val server = params["server"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: server")
        val uri = params["uri"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: uri")
        val res = manager.withClient(server) { it.readResource(uri) }
        val text = res.contents.joinToString("\n\n") { item ->
            item.text ?: "[binary resource ${item.uri} (${item.mimeType ?: "application/octet-stream"})]"
        }
        return AgentToolResult(
            content = listOf(TextContent(text.ifEmpty { "(empty resource)" })),
            details = buildJsonObject {
                put("server", server)
                put("uri", uri)
                put("parts", res.contents.size)
            },
        )
    }
}
