package dev.pik.coding.mcp

import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.coding.cli.PIK_VERSION
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.client.McpRequestOptions
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.config.McpServerConfig
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.config.createMcpToolName
import dev.pik.mcp.config.mcpNamespace
import dev.pik.mcp.config.mcpServerSummary
import dev.pik.mcp.config.normalizeMcpInputSchema
import dev.pik.mcp.oauth.BearerTokenAuthProvider
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.oauth.McpOAuthAuthorizationRequiredError
import dev.pik.mcp.oauth.McpOAuthStateStore
import dev.pik.mcp.oauth.StoredMcpOAuthProvider
import dev.pik.mcp.protocol.GetPromptResult
import dev.pik.mcp.protocol.MCP_OUTPUT_MAX_BYTES
import dev.pik.mcp.protocol.McpAuthRequiredError
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.protocol.McpPrompt
import dev.pik.mcp.protocol.McpRoot
import dev.pik.mcp.protocol.McpSessionExpiredError
import dev.pik.mcp.protocol.McpTool
import dev.pik.mcp.protocol.limitMcpContent
import dev.pik.mcp.protocol.toMcpModelContent
import dev.pik.mcp.transport.McpSharedHttpClient
import dev.pik.mcp.transport.McpTransport
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.createStdioTransport
import dev.pik.schema.schemaArray
import dev.pik.schema.schemaObject
import dev.pik.schema.schemaString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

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
    val prompts: List<McpPrompt> = emptyList(),
    val hasResources: Boolean = false,
    val instructions: String? = null,
    val errorMessage: String? = null,
)

public data class DeferredMcpToolInfo(
    val serverName: String,
    val toolName: String,
    val registeredName: String,
    val description: String?,
    val activated: Boolean,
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
    private val stateLock: PikLock = createPikLock()
    private val configs = LinkedHashMap(initialServers)
    private val connections = LinkedHashMap<String, ManagedConnection>()
    private var closeEpoch: Long = 0L
    private val activatedDeferredTools = HashSet<String>()
    private val changeListeners = LinkedHashSet<() -> Unit>()
    @Volatile
    private var changeListenersSnapshot: List<() -> Unit> = emptyList()
    @Volatile
    private var cachedSnapshots: List<McpServerSnapshot> = buildSnapshotsLocked()
    @Volatile
    private var cachedConnectedCount: Int = 0
    @Volatile
    private var cachedTotalCount: Int = initialServers.size
    private var sharedHttpClient: McpSharedHttpClient? = null

    private class CompiledToolExposure(
        val exact: Map<String, McpExposure>,
        val globs: List<Pair<String, McpExposure>>,
        val fallback: McpExposure,
    ) {
        fun resolve(toolName: String): McpExposure {
            exact[toolName]?.let { return it }
            for (i in globs.indices) {
                val (pattern, exp) = globs[i]
                if (wildcardStarMatches(pattern, toolName)) return exp
            }
            return fallback
        }

        /** Linear-time O(N*M) wildcard matcher supporting `*`, immune to regex catastrophic backtracking. */
        private fun wildcardStarMatches(pattern: String, text: String): Boolean {
            var pi = 0
            var ti = 0
            var starIdx = -1
            var matchIdx = 0
            val pLen = pattern.length
            val tLen = text.length
            while (ti < tLen) {
                if (pi < pLen && pattern[pi] == '*') {
                    starIdx = pi++
                    matchIdx = ti
                } else if (pi < pLen && pattern[pi] == text[ti]) {
                    pi++
                    ti++
                } else if (starIdx >= 0) {
                    pi = starIdx + 1
                    matchIdx++
                    ti = matchIdx
                } else {
                    return false
                }
            }
            while (pi < pLen && pattern[pi] == '*') pi++
            return pi == pLen
        }
    }

    private class ManagedConnection(
        val name: String,
        val config: McpServerConfig,
        val exposureMatcher: CompiledToolExposure,
        var status: McpConnectionStatus = McpConnectionStatus.DISCONNECTED,
        var client: McpClient? = null,
        var connectingClient: McpClient? = null,
        var connectingTransport: McpTransport? = null,
        var authProvider: McpAuthProvider? = null,
        var tools: List<McpTool> = emptyList(),
        var prompts: List<McpPrompt> = emptyList(),
        var hasResources: Boolean = false,
        var instructions: String? = null,
        var errorMessage: String? = null,
    )

    public fun onToolsChanged(listener: () -> Unit): () -> Unit {
        stateLock.withLock {
            changeListeners += listener
            changeListenersSnapshot = changeListeners.toList()
        }
        return {
            stateLock.withLock {
                changeListeners.remove(listener)
                changeListenersSnapshot = changeListeners.toList()
            }
        }
    }

    public fun getConfiguredServers(): Map<String, McpServerConfig> =
        stateLock.withLock { LinkedHashMap(configs) }

    public fun registerServer(name: String, config: McpServerConfig) {
        stateLock.withLock {
            configs[name] = config
            refreshSnapshotsCache()
        }
    }

    /**
     * Returns an immutable volatile snapshot list without allocating per frame or racing with background connects.
     */
    public fun getSnapshots(): List<McpServerSnapshot> = cachedSnapshots

    /**
     * Zero-allocation `(connected, total)` counts for TUI header/footer status badges.
     */
    public fun getStatusCounts(): Pair<Int, Int> = cachedConnectedCount to cachedTotalCount

    private fun buildSnapshotsLocked(): List<McpServerSnapshot> = configs.map { (name, cfg) ->
        val conn = connections[name]
        if (conn == null) {
            McpServerSnapshot(name = name, config = cfg, status = McpConnectionStatus.DISCONNECTED)
        } else {
            snapshotOf(conn)
        }
    }

    private fun refreshSnapshotsCache() {
        stateLock.withLock {
            val snaps = buildSnapshotsLocked()
            var connected = 0
            for (i in snaps.indices) {
                if (snaps[i].status == McpConnectionStatus.CONNECTED) connected++
            }
            cachedConnectedCount = connected
            cachedTotalCount = snaps.size
            cachedSnapshots = snaps
        }
    }

    public suspend fun connectAll(): List<McpServerSnapshot> {
        val names = stateLock.withLock { configs.entries.filter { it.value.enabled }.map { it.key } }
        if (names.isEmpty()) return getSnapshots()
        var anyConnected = false
        coroutineScope {
            val results = names.map { name -> async { connectServerInternal(name, notify = false) } }.awaitAll()
            anyConnected = results.any { it.status == McpConnectionStatus.CONNECTED }
        }
        refreshSnapshotsCache()
        if (anyConnected) notifyChanged()
        return getSnapshots()
    }

    public suspend fun connectServer(name: String): McpServerSnapshot =
        connectServerInternal(name, notify = true)

    private suspend fun connectServerInternal(name: String, notify: Boolean): McpServerSnapshot {
        val cfg = stateLock.withLock { configs[name] }
            ?: throw IllegalArgumentException("Unknown MCP server: $name")
        val compiledExposure = compileToolExposure(cfg)
        var startEpoch = 0L
        var prevClient: McpClient? = null
        var prevConnectingClient: McpClient? = null
        var prevConnectingTransport: McpTransport? = null
        var prevAuth: McpAuthProvider? = null
        val conn = mutex.withLock {
            stateLock.withLock {
                startEpoch = closeEpoch
                val prev = connections[name]
                if (prev != null) {
                    prevClient = prev.client
                    prevConnectingClient = prev.connectingClient
                    prevConnectingTransport = prev.connectingTransport
                    prevAuth = prev.authProvider
                    prev.client = null
                    prev.connectingClient = null
                    prev.connectingTransport = null
                    prev.status = McpConnectionStatus.CLOSED
                }
                val nextConn = ManagedConnection(
                    name = name,
                    config = cfg,
                    exposureMatcher = compiledExposure,
                    status = McpConnectionStatus.CONNECTING,
                )
                connections[name] = nextConn
                refreshSnapshotsCache()
                nextConn
            }
        }
        prevClient?.let { runCatching { it.close() } }
        if (prevConnectingClient != null && prevConnectingClient !== prevClient) {
            runCatching { prevConnectingClient!!.close() }
        }
        prevConnectingTransport?.let { runCatching { it.close() } }
        prevAuth?.let { runCatching { it.settled() } }

        if (stateLock.withLock { closeEpoch != startEpoch || connections[name] !== conn }) {
            return lockedSnapshotOf(conn)
        }

        val authProvider = buildAuthProvider(name, cfg, startEpoch)
        val transport = createTransport(name, cfg, authProvider, startEpoch)
        if (transport == null) {
            stateLock.withLock { conn.status = McpConnectionStatus.CLOSED }
            withContext(NonCancellable) {
                runCatching { authProvider?.settled() }
            }
            return lockedSnapshotOf(conn)
        }
        val timeoutMs = (cfg.timeoutSeconds * 1000.0).toLong().coerceAtLeast(1_000L)
        val rootUri = "file:///${cwd.replace('\\', '/').trimStart('/')}"
        val client = McpClient(
            McpClientOptions(
                name = "pik",
                version = PIK_VERSION,
                protocol = cfg.protocol,
                requestTimeoutMs = timeoutMs,
                connectTimeoutMs = minOf(timeoutMs, 15_000L),
                roots = listOf(McpRoot(uri = rootUri, name = fs.fileName(cwd))),
                scope = scope,
            ),
        )

        val stillActiveBeforeConnect = stateLock.withLock {
            if (closeEpoch != startEpoch || connections[name] !== conn) {
                conn.status = McpConnectionStatus.CLOSED
                false
            } else {
                conn.authProvider = authProvider
                conn.connectingClient = client
                conn.connectingTransport = transport
                true
            }
        }
        if (!stillActiveBeforeConnect) {
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { transport.close() }
                runCatching { authProvider?.settled() }
            }
            return lockedSnapshotOf(conn)
        }

        return try {
            client.connect(transport)
            val (tools, prompts) = coroutineScope {
                val toolsDeferred = async { runCatching { client.listTools() }.getOrDefault(emptyList()) }
                val promptsDeferred = if (client.serverCapabilities.prompts != null) {
                    async { runCatching { client.listPrompts() }.getOrDefault(emptyList()) }
                } else {
                    null
                }
                toolsDeferred.await() to (promptsDeferred?.await() ?: emptyList())
            }
            val committed = stateLock.withLock {
                conn.connectingClient = null
                conn.connectingTransport = null
                if (closeEpoch != startEpoch || connections[name] !== conn) {
                    conn.status = McpConnectionStatus.CLOSED
                    false
                } else {
                    conn.client = client
                    conn.tools = tools
                    conn.prompts = prompts
                    conn.hasResources = client.serverCapabilities.resources != null
                    conn.instructions = client.instructions
                    conn.status = McpConnectionStatus.CONNECTED
                    conn.errorMessage = null
                    refreshSnapshotsCache()
                    true
                }
            }
            if (!committed) {
                // Manager was closed or connection superseded while connect/listTools was in-flight:
                // immediately close client & transport so no stdio subprocess leaks.
                withContext(NonCancellable) {
                    runCatching { client.close() }
                    runCatching { transport.close() }
                    runCatching { authProvider?.settled() }
                }
                return lockedSnapshotOf(conn)
            }

            client.onNotification("notifications/tools/list_changed") {
                scope.launch {
                    runCatching {
                        val updated = client.listTools()
                        val changed = stateLock.withLock {
                            if (conn.client === client && connections[name] === conn) {
                                conn.tools = updated
                                refreshSnapshotsCache()
                                true
                            } else {
                                false
                            }
                        }
                        if (changed) notifyChanged()
                    }
                }
            }
            client.onNotification("notifications/prompts/list_changed") {
                scope.launch {
                    runCatching {
                        val updated = client.listPrompts()
                        val changed = stateLock.withLock {
                            if (conn.client === client && connections[name] === conn) {
                                conn.prompts = updated
                                refreshSnapshotsCache()
                                true
                            } else {
                                false
                            }
                        }
                        if (changed) notifyChanged()
                    }
                }
            }
            client.onClose {
                stateLock.withLock {
                    if (conn.client === client) {
                        conn.client = null
                        if (conn.status == McpConnectionStatus.CONNECTED) {
                            conn.status = McpConnectionStatus.DISCONNECTED
                        }
                        refreshSnapshotsCache()
                    }
                }
            }
            if (notify) notifyChanged()
            lockedSnapshotOf(conn)
        } catch (e: McpOAuthAuthorizationRequiredError) {
            stateLock.withLock {
                conn.connectingClient = null
                conn.connectingTransport = null
                if (closeEpoch == startEpoch && connections[name] === conn) {
                    conn.status = McpConnectionStatus.NEEDS_AUTH
                    conn.errorMessage = e.message
                    refreshSnapshotsCache()
                }
            }
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { transport.close() }
            }
            lockedSnapshotOf(conn)
        } catch (e: McpAuthRequiredError) {
            stateLock.withLock {
                conn.connectingClient = null
                conn.connectingTransport = null
                if (closeEpoch == startEpoch && connections[name] === conn) {
                    conn.status = McpConnectionStatus.NEEDS_AUTH
                    conn.errorMessage = e.message
                    refreshSnapshotsCache()
                }
            }
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { transport.close() }
            }
            lockedSnapshotOf(conn)
        } catch (e: CancellationException) {
            stateLock.withLock {
                conn.connectingClient = null
                conn.connectingTransport = null
                if (closeEpoch == startEpoch && connections[name] === conn) {
                    conn.status = McpConnectionStatus.DISCONNECTED
                    refreshSnapshotsCache()
                }
            }
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { transport.close() }
                runCatching { authProvider?.settled() }
            }
            throw e
        } catch (e: Throwable) {
            stateLock.withLock {
                conn.connectingClient = null
                conn.connectingTransport = null
                if (closeEpoch == startEpoch && connections[name] === conn) {
                    conn.status = McpConnectionStatus.FAILED
                    conn.errorMessage = e.message ?: e.toString()
                    refreshSnapshotsCache()
                }
            }
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { transport.close() }
                runCatching { authProvider?.settled() }
            }
            lockedSnapshotOf(conn)
        }
    }

    /**
     * Searches deferred MCP tools across connected servers.
     */
    public fun searchDeferredTools(
        query: String? = null,
        server: String? = null,
    ): List<DeferredMcpToolInfo> {
        val needle = query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val serverFilter = server?.trim()?.takeIf { it.isNotEmpty() }
        val usedNames = HashSet<String>()
        val out = mutableListOf<DeferredMcpToolInfo>()
        val (connEntries, activatedCopy) = stateLock.withLock {
            connections.entries.map { it.key to it.value } to HashSet(activatedDeferredTools)
        }
        for ((serverName, conn) in connEntries) {
            if (conn.status != McpConnectionStatus.CONNECTED) continue
            if (!conn.config.enabled || conn.config.exposure == McpExposure.HIDDEN) continue
            val exposureMatcher = conn.exposureMatcher
            for (tool in conn.tools) {
                val toolExp = exposureMatcher.resolve(tool.name)
                if (toolExp == McpExposure.HIDDEN) continue
                val agentToolName = createMcpToolName(serverName, tool.name) { it in usedNames }
                usedNames += agentToolName
                if (toolExp != McpExposure.DEFERRED) continue
                if (serverFilter != null && !serverName.equals(serverFilter, ignoreCase = true) &&
                    !mcpNamespace(serverName).equals(serverFilter, ignoreCase = true)
                ) {
                    continue
                }
                if (needle != null) {
                    val haystack = "${serverName} ${tool.name} ${agentToolName} ${tool.title ?: ""} ${tool.description ?: ""}".lowercase()
                    if (needle !in haystack) continue
                }
                val isActivated = agentToolName in activatedCopy || "$serverName::${tool.name}" in activatedCopy
                out += DeferredMcpToolInfo(
                    serverName = serverName,
                    toolName = tool.name,
                    registeredName = agentToolName,
                    description = tool.description,
                    activated = isActivated,
                )
            }
        }
        return out
    }

    /**
     * Activates one or more deferred MCP tools by registered name (`mcp__...`), `server/tool`, or raw tool name.
     * Triggers [onToolsChanged] listeners so active sessions receive the newly loaded tools immediately.
     */
    public fun activateDeferredTools(identifiers: Collection<String>): List<String> {
        if (identifiers.isEmpty()) return emptyList()
        val wanted = identifiers.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()

        val allDeferred = searchDeferredTools()
        val matched = mutableListOf<String>()
        var changed = false
        stateLock.withLock {
            for (info in allDeferred) {
                val hits = info.registeredName in wanted ||
                    info.toolName in wanted ||
                    "${info.serverName}/${info.toolName}" in wanted ||
                    "${info.serverName}::${info.toolName}" in wanted
                if (hits) {
                    matched += info.registeredName
                    val key = "${info.serverName}::${info.toolName}"
                    if (activatedDeferredTools.add(key) || activatedDeferredTools.add(info.registeredName)) {
                        changed = true
                    }
                }
            }
        }
        if (changed) notifyChanged()
        return matched
    }

    public fun getAvailablePrompts(): List<Pair<String, McpPrompt>> = stateLock.withLock {
        val out = mutableListOf<Pair<String, McpPrompt>>()
        for ((serverName, conn) in connections) {
            if (conn.status != McpConnectionStatus.CONNECTED) continue
            if (!conn.config.enabled || conn.config.exposure == McpExposure.HIDDEN) continue
            for (p in conn.prompts) {
                out += serverName to p
            }
        }
        out
    }

    public suspend fun getPrompt(
        serverName: String,
        promptName: String,
        arguments: Map<String, String>? = null,
    ): GetPromptResult = withClient(serverName) { client ->
        client.getPrompt(name = promptName, arguments = arguments)
    }

    /**
     * Builds all currently active [AgentTool]s across connected MCP servers (including resource tools,
     * `mcp_load_tools` for deferred tools, and `get_mcp_prompt` for advertised MCP prompts).
     */
    public fun buildAgentTools(): List<AgentTool> {
        val result = mutableListOf<AgentTool>()
        val usedNames = HashSet<String>()
        var anyResources = false
        var anyPrompts = false
        var anyUnactivatedDeferred = false
        val (connEntries, activatedCopy) = stateLock.withLock {
            connections.entries.map { it.key to it.value } to HashSet(activatedDeferredTools)
        }

        for ((serverName, conn) in connEntries) {
            if (conn.status != McpConnectionStatus.CONNECTED) continue
            if (!conn.config.enabled || conn.config.exposure == McpExposure.HIDDEN) continue
            if (conn.hasResources) anyResources = true
            if (conn.prompts.isNotEmpty()) anyPrompts = true

            val exposureMatcher = conn.exposureMatcher
            for (tool in conn.tools) {
                val toolExp = exposureMatcher.resolve(tool.name)
                if (toolExp == McpExposure.HIDDEN) continue
                val agentToolName = createMcpToolName(serverName, tool.name) { it in usedNames }
                usedNames += agentToolName
                if (toolExp == McpExposure.DEFERRED) {
                    val isActivated = agentToolName in activatedCopy || "$serverName::${tool.name}" in activatedCopy
                    if (!isActivated) {
                        anyUnactivatedDeferred = true
                        continue
                    }
                }
                result += McpAgentToolAdapter(
                    serverName = serverName,
                    mcpTool = tool,
                    registeredName = agentToolName,
                    manager = this,
                    fs = fs,
                )
            }
        }

        if (anyUnactivatedDeferred) {
            result += LoadMcpToolsTool(this)
        }
        if (anyResources) {
            result += ListMcpResourcesTool(this)
            result += ListMcpResourceTemplatesTool(this)
            result += ReadMcpResourceTool(this, fs)
        }
        if (anyPrompts) {
            result += GetMcpPromptTool(this)
        }
        return result
    }

    public fun formatPromptSummary(): String? {
        val lines = mutableListOf<String>()
        val deferredByServer = searchDeferredTools().groupBy { it.serverName }
        for (snap in getSnapshots()) {
            if (!snap.config.enabled || snap.config.exposure == McpExposure.HIDDEN) continue
            val ns = mcpNamespace(snap.name)
            val summary = mcpServerSummary(snap.config.description, snap.instructions)?.take(200)
            val statusStr = when (snap.status) {
                McpConnectionStatus.CONNECTED -> {
                    val deferredList = deferredByServer[snap.name].orEmpty()
                    val unactivated = deferredList.count { !it.activated }
                    val directCount = (snap.tools.size - unactivated).coerceAtLeast(0)
                    buildList {
                        add("$directCount active tool(s)")
                        if (unactivated > 0) add("$unactivated deferred — load via mcp_load_tools")
                        if (snap.prompts.isNotEmpty()) add("${snap.prompts.size} prompt(s)")
                    }.joinToString(", ")
                }
                McpConnectionStatus.NEEDS_AUTH -> "needs auth (`pik mcp login ${snap.name}`)"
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

    private val reconnectLocks = HashMap<String, Mutex>()

    private suspend fun ensureReconnected(serverName: String, failedClient: McpClient?): McpClient? {
        val lock = stateLock.withLock {
            if (serverName !in configs && serverName !in connections) {
                null
            } else {
                reconnectLocks.getOrPut(serverName) { Mutex() }
            }
        } ?: return null
        return lock.withLock {
            val current = stateLock.withLock { connections[serverName]?.client }
            if (current != null && current !== failedClient) {
                return@withLock current
            }
            connectServer(serverName)
            stateLock.withLock { connections[serverName]?.client }
        }
    }

    public suspend fun <T> withClient(serverName: String, block: suspend (McpClient) -> T): T {
        val active = stateLock.withLock { connections[serverName]?.client }
            ?: ensureReconnected(serverName, failedClient = null)
            ?: run {
                val conn = stateLock.withLock { connections[serverName] }
                    ?: throw IllegalArgumentException("Unknown MCP server: $serverName")
                throw IllegalStateException(
                    "MCP server '$serverName' is not connected (${stateLock.withLock { conn.errorMessage ?: conn.status }})",
                )
            }
        return try {
            block(active)
        } catch (_: McpSessionExpiredError) {
            // Single-flight reconnect once with a fresh session on HTTP 404
            val fresh = ensureReconnected(serverName, failedClient = active)
                ?: throw IllegalStateException("Failed to reconnect MCP server '$serverName' after session expiry")
            block(fresh)
        } catch (_: McpConnectionClosedError) {
            // Single-flight reconnect once if transport closed between checks and send
            val fresh = ensureReconnected(serverName, failedClient = active)
                ?: throw IllegalStateException("Failed to reconnect MCP server '$serverName' after connection close")
            block(fresh)
        }
    }

    public fun getConnectedResourceServers(): List<String> = stateLock.withLock {
        connections.values
            .filter { it.status == McpConnectionStatus.CONNECTED && it.hasResources && it.config.exposure != McpExposure.HIDDEN }
            .map { it.name }
    }

    public suspend fun closeAll() {
        val (all, httpToClose) = mutex.withLock {
            val copy = stateLock.withLock {
                closeEpoch++
                val list = connections.values.toList()
                connections.clear()
                reconnectLocks.clear()
                refreshSnapshotsCache()
                list
            }
            val hc = sharedHttpClient
            sharedHttpClient = null
            copy to hc
        }
        suspend fun closeConn(conn: ManagedConnection) {
            val (c1, c2, t, auth) = stateLock.withLock {
                conn.status = McpConnectionStatus.CLOSED
                val client = conn.client
                val inflightClient = conn.connectingClient
                val inflightTransport = conn.connectingTransport
                val provider = conn.authProvider
                conn.client = null
                conn.connectingClient = null
                conn.connectingTransport = null
                listOf(client, inflightClient, inflightTransport, provider)
            }
            val client = c1 as? McpClient
            val inflightClient = c2 as? McpClient
            val inflightTransport = t as? McpTransport
            val provider = auth as? McpAuthProvider
            runCatching { client?.close() }
            if (inflightClient != null && inflightClient !== client) {
                runCatching { inflightClient.close() }
            }
            runCatching { inflightTransport?.close() }
            runCatching { provider?.settled() }
        }
        if (all.size <= 1) {
            for (conn in all) closeConn(conn)
        } else {
            coroutineScope {
                all.map { conn -> async { closeConn(conn) } }.awaitAll()
            }
        }
        runCatching { httpToClose?.close() }
    }

    private suspend fun getOrCreateSharedHttpClient(expectedEpoch: Long): McpSharedHttpClient? = mutex.withLock {
        if (stateLock.withLock { closeEpoch != expectedEpoch }) return@withLock null
        sharedHttpClient ?: McpSharedHttpClient().also { sharedHttpClient = it }
    }

    private suspend fun buildAuthProvider(name: String, cfg: McpServerConfig, expectedEpoch: Long): McpAuthProvider? {
        if (cfg !is McpHttpServerConfig) return null
        cfg.auth?.provider?.let { providerRef ->
            val am = authManager ?: return null
            return BearerTokenAuthProvider { am.resolveAuth(providerRef)?.auth?.apiKey }
        }
        if (cfg.oauth != null || oauthStateStore != null) {
            val store = oauthStateStore ?: return null
            val key = "${mcpNamespace(name)}|${cfg.url}"
            return if (transportFactory == null) {
                getOrCreateSharedHttpClient(expectedEpoch)?.createOAuthProvider(stateKey = key, serverUrl = cfg.url, store = store)
            } else {
                StoredMcpOAuthProvider(stateKey = key, serverUrl = cfg.url, store = store)
            }
        }
        return null
    }

    private suspend fun createTransport(
        name: String,
        cfg: McpServerConfig,
        authProvider: McpAuthProvider?,
        expectedEpoch: Long,
    ): McpTransport? {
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
            is McpHttpServerConfig -> getOrCreateSharedHttpClient(expectedEpoch)?.createTransport(
                url = cfg.url,
                headers = cfg.headers,
                authProvider = authProvider,
                scope = scope,
            )
        }
    }

    private fun compileToolExposure(cfg: McpServerConfig): CompiledToolExposure {
        val exact = HashMap<String, McpExposure>()
        val globs = ArrayList<Pair<String, McpExposure>>()
        for ((pattern, exp) in cfg.toolExposure) {
            if ('*' in pattern) {
                globs.add(pattern to exp)
            } else {
                exact[pattern] = exp
            }
        }
        return CompiledToolExposure(exact = exact, globs = globs, fallback = cfg.exposure)
    }

    private fun lockedSnapshotOf(conn: ManagedConnection): McpServerSnapshot =
        stateLock.withLock { snapshotOf(conn) }

    private fun snapshotOf(conn: ManagedConnection): McpServerSnapshot = McpServerSnapshot(
        name = conn.name,
        config = conn.config,
        status = conn.status,
        tools = conn.tools,
        prompts = conn.prompts,
        hasResources = conn.hasResources,
        instructions = conn.instructions,
        errorMessage = conn.errorMessage,
    )

    private fun notifyChanged() {
        val snap = changeListenersSnapshot
        for (i in snap.indices) runCatching { snap[i]() }
    }

    public companion object {
        public fun defaultOAuthStore(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): FileMcpOAuthStateStore {
            val dir = resolveAgentDir(agentDir, fs)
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
        val rawResult = coroutineScope {
            val progressChannel = Channel<String>(Channel.CONFLATED)
            val progressForwarder = launch {
                for (label in progressChannel) {
                    try {
                        onUpdate(AgentToolResult(content = listOf(TextContent(label))))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Ignore UI progress callback failures so tool execution continues cleanly
                    }
                }
            }
            try {
                manager.withClient(serverName) { client ->
                    client.callTool(
                        name = mcpTool.name,
                        arguments = params,
                        requestOptions = McpRequestOptions(
                            onProgress = { progress ->
                                val label = buildString {
                                    append(progress.message?.takeIf { it.isNotBlank() } ?: "Running ${mcpTool.name}")
                                    val total = progress.total
                                    if (total != null && total > 0.0) {
                                        val pct = ((progress.progress / total) * 100.0).toInt().coerceIn(0, 100)
                                        append(" ($pct%)")
                                    } else if (progress.progress > 0.0) {
                                        append(" (${progress.progress})")
                                    }
                                }
                                progressChannel.trySend(label)
                            },
                        ),
                    )
                }
            } finally {
                progressChannel.close()
                progressForwarder.cancel()
            }
        }
        val modelContent = toMcpModelContent(
            server = serverName,
            result = rawResult,
            saveOutput = { bytes, ext ->
                val p = fs.createTempFile("pik-mcp-", ext)
                fs.writeBytes(p, bytes)
                p
            },
        )
        val limited = limitMcpContent(
            content = modelContent,
            saveOutput = { text, ext ->
                val p = fs.createTempFile("pik-mcp-", ext)
                fs.writePrivateText(p, text)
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
        val fetched = if (targets.size <= 1) {
            targets.map { srv -> srv to manager.withClient(srv) { it.listResources() } }
        } else {
            coroutineScope {
                targets.map { srv ->
                    async { srv to manager.withClient(srv) { it.listResources() } }
                }.awaitAll()
            }
        }
        val lines = mutableListOf<String>()
        val itemsArr = buildJsonArray {
            for ((srv, resources) in fetched) {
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
        val fetched = if (targets.size <= 1) {
            targets.map { srv ->
                srv to runCatching { manager.withClient(srv) { it.listResourceTemplates() } }.getOrDefault(emptyList())
            }
        } else {
            coroutineScope {
                targets.map { srv ->
                    async {
                        srv to runCatching { manager.withClient(srv) { it.listResourceTemplates() } }.getOrDefault(emptyList())
                    }
                }.awaitAll()
            }
        }
        val lines = mutableListOf<String>()
        for ((srv, templates) in fetched) {
            for (t in templates) {
                lines += "[$srv] ${t.uriTemplate} — ${t.title ?: t.name}"
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(if (lines.isEmpty()) "No MCP resource templates found." else lines.joinToString("\n"))),
        )
    }
}

private class LoadMcpToolsTool(
    private val manager: McpManager,
) : AgentTool {
    override val name: String = "mcp_load_tools"
    override val label: String = "mcp_load_tools"
    override val description: String =
        "Search or activate deferred MCP tools so they become directly callable in subsequent turns."
    override val parameters: JsonObject = schemaObject {
        optional("query", schemaString("Optional keyword filter to search available deferred MCP tools"))
        optional("server", schemaString("Optional MCP server name to filter deferred tools"))
        optional("tools", schemaArray(schemaString(), "Tool names (mcp__..., server/tool, or raw tool name) to activate"))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val query = params["query"]?.jsonPrimitive?.contentOrNull
        val server = params["server"]?.jsonPrimitive?.contentOrNull
        val toActivate = (params["tools"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()

        val activated = if (toActivate.isNotEmpty()) {
            manager.activateDeferredTools(toActivate)
        } else {
            emptyList()
        }
        val matches = manager.searchDeferredTools(query = query, server = server)
        val lines = mutableListOf<String>()
        if (toActivate.isNotEmpty()) {
            if (activated.isEmpty()) {
                lines += "No matching deferred tools found for: ${toActivate.joinToString(", ")}"
            } else {
                lines += "Activated ${activated.size} MCP tool(s): ${activated.joinToString(", ")}"
            }
        }
        if (matches.isEmpty()) {
            lines += "No deferred MCP tools match the current filter."
        } else {
            lines += "Deferred MCP tools (${matches.size}):"
            for (m in matches) {
                val badge = if (m.activated) "[active]" else "[deferred]"
                val desc = m.description?.take(120)?.let { " — $it" }.orEmpty()
                lines += "- $badge ${m.registeredName} (${m.serverName}/${m.toolName})$desc"
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(lines.joinToString("\n"))),
            details = buildJsonObject {
                put("activated", JsonArray(activated.map(::JsonPrimitive)))
                put("matchedCount", matches.size)
            },
        )
    }
}

private class GetMcpPromptTool(
    private val manager: McpManager,
) : AgentTool {
    override val name: String = "get_mcp_prompt"
    override val label: String = "get_mcp_prompt"
    override val description: String =
        "Retrieve and render a prompt template advertised by a connected MCP server. Omit server/name to list available prompts."
    override val parameters: JsonObject = schemaObject {
        optional("server", schemaString("MCP server name"))
        optional("name", schemaString("Prompt name on the MCP server"))
        optional("arguments", schemaObject {
            description = "Optional string arguments for the prompt"
            additionalProperties = true
        })
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val server = params["server"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val promptName = params["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (server == null || promptName == null) {
            val all = manager.getAvailablePrompts()
            if (all.isEmpty()) {
                return AgentToolResult(content = listOf(TextContent("No MCP prompts available.")))
            }
            val text = all.joinToString("\n") { (srv, p) ->
                val argsDesc = p.arguments.orEmpty().joinToString(", ") { arg ->
                    if (arg.required == true) "${arg.name}*" else arg.name
                }.let { if (it.isNotEmpty()) " ($it)" else "" }
                val desc = p.description?.let { " — $it" }.orEmpty()
                "- /mcp:$srv:${p.name}$argsDesc$desc"
            }
            return AgentToolResult(content = listOf(TextContent(text)))
        }
        val argMap = (params["arguments"] as? JsonObject)?.entries
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
        val result = manager.getPrompt(server, promptName, argMap)
        val rendered = formatMcpPromptResult(result)
        return AgentToolResult(
            content = listOf(TextContent(rendered.ifEmpty { "(empty prompt)" })),
            details = buildJsonObject {
                put("server", server)
                put("name", promptName)
                put("messageCount", result.messages.size)
            },
        )
    }
}

public fun formatMcpPromptResult(result: GetPromptResult): String = buildString {
    result.description?.takeIf { it.isNotBlank() }?.let {
        append(it)
        if (result.messages.isNotEmpty()) append("\n\n")
    }
    result.messages.forEachIndexed { idx, msg ->
        if (idx > 0) append("\n\n")
        val contentText = when (val block = msg.content) {
            is McpContentBlock.Text -> block.text
            is McpContentBlock.Image -> "[image ${block.mimeType}]"
            is McpContentBlock.Audio -> "[audio ${block.mimeType}]"
            is McpContentBlock.ResourceLink -> "[resource ${block.uri}: ${block.title ?: block.name}]"
            is McpContentBlock.EmbeddedResource -> block.resource.text ?: "[binary resource ${block.resource.uri}]"
        }
        if (result.messages.size > 1) {
            append("[${msg.role}]\n")
        }
        append(contentText)
    }
}

private class ReadMcpResourceTool(
    private val manager: McpManager,
    private val fs: FileSystem,
) : AgentTool {
    override val name: String = "read_mcp_resource"
    override val label: String = "read_mcp_resource"
    override val description: String = "Read a specific resource URI from a connected MCP server."
    override val parameters: JsonObject = schemaObject {
        required("server", schemaString("MCP server name"))
        required("uri", schemaString("Resource URI to read"))
    }

    @OptIn(ExperimentalEncodingApi::class)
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
        val blocks = mutableListOf<ContentBlock>()
        for (item in res.contents) {
            when {
                item.text != null -> blocks += TextContent(item.text!!)
                item.blob != null && item.mimeType?.startsWith("image/", ignoreCase = true) == true -> {
                    blocks += ImageContent(data = item.blob!!, mimeType = item.mimeType!!)
                }
                item.blob != null -> {
                    val mime = item.mimeType ?: "application/octet-stream"
                    val isTextMime = mime.startsWith("text/", ignoreCase = true) ||
                        mime.equals("application/json", ignoreCase = true) ||
                        mime.endsWith("+json", ignoreCase = true) ||
                        mime.endsWith("+xml", ignoreCase = true) ||
                        mime.equals("application/xml", ignoreCase = true)
                    val decoded = runCatching { Base64.decode(item.blob!!) }.getOrNull()
                    if (decoded != null && isTextMime) {
                        blocks += TextContent(decoded.decodeToString())
                    } else if (decoded != null) {
                        val spillPath = fs.createTempFile("pik-mcp-res-", ".bin")
                        fs.writeBytes(spillPath, decoded)
                        blocks += TextContent("[Binary resource ${item.uri} ($mime, ${decoded.size} bytes) saved to $spillPath]")
                    } else {
                        blocks += TextContent("[binary resource ${item.uri} ($mime)]")
                    }
                }
            }
        }
        val limited = limitMcpContent(
            content = blocks.ifEmpty { listOf(TextContent("(empty resource)")) },
            maxBytes = MCP_OUTPUT_MAX_BYTES,
            saveOutput = { text, ext ->
                val p = fs.createTempFile("pik-mcp-res-", ext)
                fs.writePrivateText(p, text)
                p
            },
        )
        return AgentToolResult(
            content = limited,
            details = buildJsonObject {
                put("server", server)
                put("uri", uri)
                put("parts", res.contents.size)
            },
        )
    }
}
