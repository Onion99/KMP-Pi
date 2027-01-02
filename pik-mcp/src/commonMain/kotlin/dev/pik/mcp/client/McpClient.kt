package dev.pik.mcp.client

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.mcp.protocol.CallToolResult
import dev.pik.mcp.protocol.DiscoverResult
import dev.pik.mcp.protocol.InitializeParams
import dev.pik.mcp.protocol.InitializeResult
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.JsonRpcErrorObject
import dev.pik.mcp.protocol.JsonRpcErrorResponse
import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.ListPromptsResult
import dev.pik.mcp.protocol.ListResourceTemplatesResult
import dev.pik.mcp.protocol.ListResourcesResult
import dev.pik.mcp.protocol.ListToolsResult
import dev.pik.mcp.protocol.McpAbortError
import dev.pik.mcp.protocol.McpClientCapabilities
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.McpError
import dev.pik.mcp.protocol.McpHttpError
import dev.pik.mcp.protocol.McpImplementation
import dev.pik.mcp.protocol.McpInitializeRejectedError
import dev.pik.mcp.protocol.McpLoggingLevel
import dev.pik.mcp.protocol.McpPrompt
import dev.pik.mcp.protocol.McpProtocolMode
import dev.pik.mcp.protocol.McpResource
import dev.pik.mcp.protocol.McpResourceTemplate
import dev.pik.mcp.protocol.McpRoot
import dev.pik.mcp.protocol.McpServerCapabilities
import dev.pik.mcp.protocol.McpTimeoutError
import dev.pik.mcp.protocol.McpTool
import dev.pik.mcp.protocol.ProgressNotification
import dev.pik.mcp.protocol.ReadResourceResult
import dev.pik.mcp.protocol.RootsCapability
import dev.pik.mcp.protocol.STATELESS_PROTOCOL_VERSION
import dev.pik.mcp.protocol.SUPPORTED_PROTOCOL_VERSIONS
import dev.pik.mcp.protocol.StatelessResult
import dev.pik.mcp.protocol.ToolHeaderBinding
import dev.pik.mcp.protocol.ToolHeaderBindingsResult
import dev.pik.mcp.protocol.GetPromptResult
import dev.pik.mcp.protocol.readStatelessResult
import dev.pik.mcp.protocol.toolHeaderBindings
import dev.pik.mcp.protocol.toolParamHeaders
import dev.pik.mcp.protocol.withStatelessMetaPreEncoded
import dev.pik.mcp.transport.McpSendOptions
import dev.pik.mcp.transport.McpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

public const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000L
public const val MAX_REQUEST_TIMEOUT_MS: Long = 3_600_000L
public const val DISCOVER_AFTER_INITIALIZE_TIMEOUT_MS: Long = 10_000L
public const val MAX_LIST_PAGES: Int = 1_000
public const val MAX_INPUT_ROUNDS: Int = 16
private const val SEND_DRAIN_KEEPALIVE_MS: Long = 250L

public enum class McpClientState {
    IDLE,
    CONNECTING,
    CONNECTED,
    CLOSED,
}

public data class McpClientOptions(
    val name: String = "pik",
    val version: String = "1.1.0",
    val title: String? = null,
    val capabilities: McpClientCapabilities = McpClientCapabilities(),
    val protocolVersion: String = LATEST_PROTOCOL_VERSION,
    val protocol: McpProtocolMode = McpProtocolMode.AUTO,
    val logLevel: McpLoggingLevel? = null,
    val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val connectTimeoutMs: Long = requestTimeoutMs,
    val roots: List<McpRoot>? = null,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
)

public data class McpRequestOptions(
    val timeoutMs: Long? = null,
    val onProgress: ((ProgressNotification) -> Unit)? = null,
    val headers: Map<String, String> = emptyMap(),
)

public typealias McpRequestHandler = suspend (params: JsonObject?) -> JsonElement
public typealias McpNotificationHandler = (params: JsonObject?) -> Unit

/**
 * Multiplatform Model Context Protocol (MCP) client supporting stateful (`2025-11-25`..`2024-11-05`)
 * and stateless (`2026-07-28`) negotiation, pagination, progress, cancellation, and bidirectional requests.
 * Mirrors TS `@earendil-works/pik-mcp` `client.ts`.
 */
public class McpClient(
    private val options: McpClientOptions = McpClientOptions(),
) {
    private val clientJob = SupervisorJob(options.scope.coroutineContext[Job])
    private val scope = CoroutineScope(options.scope.coroutineContext + clientJob)
    private val stateLock: PikLock = createPikLock()
    private val validatedRequestTimeoutMs: Long = validateTimeoutMs(options.requestTimeoutMs, "requestTimeoutMs")
    private val validatedConnectTimeoutMs: Long = validateTimeoutMs(options.connectTimeoutMs, "connectTimeoutMs")

    @Volatile
    private var _state: McpClientState = McpClientState.IDLE
    @Volatile
    private var transport: McpTransport? = null
    private var unsubTransport: List<() -> Unit> = emptyList()
    private var nextId: Long = 1L

    @Volatile
    private var _protocolVersion: String? = null
    @Volatile
    private var _serverInfo: McpImplementation? = null
    @Volatile
    private var _serverCapabilities: McpServerCapabilities = McpServerCapabilities()
    @Volatile
    private var _instructions: String? = null

    private val clientInfo = McpImplementation(options.name, options.version, options.title)
    private val effectiveCapabilities: McpClientCapabilities =
        if (options.roots != null && options.capabilities.roots == null) {
            options.capabilities.copy(roots = RootsCapability())
        } else {
            options.capabilities
        }
    // Pre-encoded once so stateless 2026-07-28 requests avoid re-serializing static client metadata every call
    private val clientInfoJson: JsonElement =
        PikAiJson.encodeToJsonElement(McpImplementation.serializer(), clientInfo)
    private val effectiveCapabilitiesJson: JsonElement =
        PikAiJson.encodeToJsonElement(McpClientCapabilities.serializer(), effectiveCapabilities)
    private val logLevelName: String? = options.logLevel?.name?.lowercase()

    private data class PendingRequest(
        val id: JsonRpcId,
        val deferred: CompletableDeferred<JsonElement>,
        val onProgress: ((ProgressNotification) -> Unit)?,
        val timeoutMs: Long,
        val allowCancelNotification: Boolean,
        var timeoutJob: Job?,
        var sendJob: Job? = null,
    )

    private val pending = LinkedHashMap<JsonRpcId, PendingRequest>()
    private val incomingJobs = LinkedHashMap<JsonRpcId, Job>()
    private val requestHandlers = LinkedHashMap<String, McpRequestHandler>()
    private val notificationHandlers = LinkedHashMap<String, MutableSet<McpNotificationHandler>>()
    private val errorListeners = LinkedHashSet<(Throwable) -> Unit>()
    private val closeListeners = LinkedHashSet<() -> Unit>()
    private val toolHeadersCache = LinkedHashMap<String, List<ToolHeaderBinding>>()
    private var closeEmitted = false

    public val state: McpClientState get() = _state
    public val protocolVersion: String? get() = _protocolVersion
    public val isStateless: Boolean get() = _protocolVersion == STATELESS_PROTOCOL_VERSION
    public val serverInfo: McpImplementation? get() = _serverInfo
    public val serverCapabilities: McpServerCapabilities get() = _serverCapabilities
    public val instructions: String? get() = _instructions

    init {
        setRequestHandler("ping") { JsonObject(emptyMap()) }
        if (options.roots != null) {
            val rootsList = options.roots
            setRequestHandler("roots/list") {
                buildJsonObject {
                    put(
                        "roots",
                        buildJsonArray {
                            for (r in rootsList) {
                                add(PikAiJson.encodeToJsonElement(McpRoot.serializer(), r))
                            }
                        },
                    )
                }
            }
        }
    }

    public fun setRequestHandler(method: String, handler: McpRequestHandler) {
        stateLock.withLock { requestHandlers[method] = handler }
    }

    public fun onNotification(method: String, handler: McpNotificationHandler): () -> Unit {
        stateLock.withLock {
            notificationHandlers.getOrPut(method) { LinkedHashSet() }.add(handler)
        }
        return {
            stateLock.withLock { notificationHandlers[method]?.remove(handler) }
        }
    }

    public fun onError(listener: (Throwable) -> Unit): () -> Unit {
        stateLock.withLock { errorListeners.add(listener) }
        return { stateLock.withLock { errorListeners.remove(listener) } }
    }

    public fun onClose(listener: () -> Unit): () -> Unit {
        stateLock.withLock { closeListeners.add(listener) }
        return { stateLock.withLock { closeListeners.remove(listener) } }
    }

    public suspend fun connect(transport: McpTransport) {
        stateLock.withLock {
            check(_state == McpClientState.IDLE) { "McpClient can only connect from IDLE state (current: $_state)" }
            _state = McpClientState.CONNECTING
            this.transport = transport
        }

        val u1 = transport.onMessage { handleIncomingMessage(it) }
        val u2 = transport.onError { emitError(it) }
        val u3 = transport.onClose { markClosed() }
        stateLock.withLock { unsubTransport = listOf(u1, u2, u3) }

        try {
            transport.start()
            when (options.protocol) {
                McpProtocolMode.STATELESS_2026_07_28 -> discoverStateless(transport, validatedConnectTimeoutMs)
                McpProtocolMode.AUTO -> connectAuto(transport)
            }
            stateLock.withLock {
                if (_state == McpClientState.CLOSED) throw McpConnectionClosedError()
                _state = McpClientState.CONNECTED
            }
        } catch (e: Throwable) {
            runCatching { close() }
            throw e
        }
    }

    private suspend fun connectAuto(transport: McpTransport) {
        val initParams = PikAiJson.encodeToJsonElement(
            InitializeParams.serializer(),
            InitializeParams(
                protocolVersion = options.protocolVersion,
                capabilities = effectiveCapabilities,
                clientInfo = clientInfo,
            ),
        ).jsonObject

        try {
            val raw = sendRawRequest(
                method = "initialize",
                params = initParams,
                timeoutMs = validatedConnectTimeoutMs,
                allowCancelNotification = false,
            )
            val initResult = PikAiJson.decodeFromJsonElement(InitializeResult.serializer(), raw)
            if (initResult.protocolVersion == STATELESS_PROTOCOL_VERSION) {
                discoverStateless(transport, DISCOVER_AFTER_INITIALIZE_TIMEOUT_MS)
                return
            }
            if (initResult.protocolVersion !in SUPPORTED_PROTOCOL_VERSIONS) {
                throw McpError(
                    JsonRpcErrorCodes.INVALID_REQUEST,
                    "Unsupported MCP protocol version from server: ${initResult.protocolVersion}",
                )
            }
            _protocolVersion = initResult.protocolVersion
            _serverInfo = initResult.serverInfo
            _serverCapabilities = initResult.capabilities
            _instructions = initResult.instructions
            transport.setProtocolVersion(initResult.protocolVersion)
            notify("notifications/initialized")
        } catch (initErr: Throwable) {
            val shouldTryStateless = initErr is McpError ||
                (initErr is McpHttpError && initErr.status == 400)
            if (!shouldTryStateless) throw initErr
            try {
                discoverStateless(transport, DISCOVER_AFTER_INITIALIZE_TIMEOUT_MS)
            } catch (discoverErr: Throwable) {
                throw McpInitializeRejectedError(
                    message = "MCP initialize rejected (${initErr.message}) and stateless server/discover also failed (${discoverErr.message})",
                    rejection = initErr,
                    discoverError = discoverErr,
                )
            }
        }
    }

    private suspend fun discoverStateless(transport: McpTransport, timeoutMs: Long) {
        transport.setProtocolVersion(STATELESS_PROTOCOL_VERSION)
        val metaParams = withStatelessMetaPreEncoded(
            params = null,
            protocolVersion = STATELESS_PROTOCOL_VERSION,
            clientInfoJson = clientInfoJson,
            clientCapabilitiesJson = effectiveCapabilitiesJson,
            logLevelName = logLevelName,
        )
        val raw = sendRawRequest(
            method = "server/discover",
            params = metaParams,
            timeoutMs = timeoutMs,
            allowCancelNotification = false,
        )
        val discovered = PikAiJson.decodeFromJsonElement(DiscoverResult.serializer(), raw)
        if (STATELESS_PROTOCOL_VERSION !in discovered.supportedVersions) {
            throw McpError(
                JsonRpcErrorCodes.INVALID_REQUEST,
                "Server does not advertise stateless version $STATELESS_PROTOCOL_VERSION (supported: ${discovered.supportedVersions})",
            )
        }
        _protocolVersion = STATELESS_PROTOCOL_VERSION
        _serverCapabilities = discovered.capabilities
        _instructions = discovered.instructions
        discovered.meta?.get("io.modelcontextprotocol/serverInfo")?.let { infoElem ->
            _serverInfo = runCatching { PikAiJson.decodeFromJsonElement(McpImplementation.serializer(), infoElem) }.getOrNull()
        }
    }

    public suspend fun ping(requestOptions: McpRequestOptions = McpRequestOptions()) {
        if (isStateless) {
            request("server/discover", null, requestOptions)
        } else {
            request("ping", null, requestOptions)
        }
    }

    public suspend fun listTools(requestOptions: McpRequestOptions = McpRequestOptions()): List<McpTool> {
        val all = mutableListOf<McpTool>()
        val seenCursors = HashSet<String>()
        var cursor: String? = null
        var pages = 0

        while (pages < MAX_LIST_PAGES) {
            pages++
            val params = cursor?.let { buildJsonObject { put("cursor", it) } }
            val raw = request("tools/list", params, requestOptions)
            val page = PikAiJson.decodeFromJsonElement(ListToolsResult.serializer(), raw)
            for (tool in page.tools) {
                if (isStateless && transport?.sendsHeaders == true) {
                    when (val bindings = toolHeaderBindings(tool.inputSchema)) {
                        is ToolHeaderBindingsResult.Valid -> {
                            if (bindings.bindings.isNotEmpty()) {
                                stateLock.withLock { toolHeadersCache[tool.name] = bindings.bindings }
                            }
                            all += tool
                        }
                        is ToolHeaderBindingsResult.Invalid -> {
                            emitError(IllegalArgumentException("Excluding tool '${tool.name}': ${bindings.reason}"))
                        }
                    }
                } else {
                    all += tool
                }
            }
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seenCursors.add(next)) break
            cursor = next
        }
        return all
    }

    public suspend fun callTool(
        name: String,
        arguments: JsonObject? = null,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): CallToolResult {
        suspend fun invokeOnce(): CallToolResult {
            val params = buildJsonObject {
                put("name", name)
                if (arguments != null) put("arguments", arguments)
            }
            val extraHeaders = if (isStateless && transport?.sendsHeaders == true) {
                val bindings = stateLock.withLock { toolHeadersCache[name].orEmpty() }
                requestOptions.headers + toolParamHeaders(bindings, arguments)
            } else {
                requestOptions.headers
            }
            val raw = request("tools/call", params, requestOptions.copy(headers = extraHeaders))
            return PikAiJson.decodeFromJsonElement(CallToolResult.serializer(), raw)
        }

        return try {
            invokeOnce()
        } catch (e: McpError) {
            if (isStateless && e.code == JsonRpcErrorCodes.HEADER_MISMATCH) {
                listTools(McpRequestOptions(timeoutMs = requestOptions.timeoutMs))
                invokeOnce()
            } else {
                throw e
            }
        }
    }

    public suspend fun listResourcesPage(
        cursor: String? = null,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): ListResourcesResult {
        val params = cursor?.let { buildJsonObject { put("cursor", it) } }
        val raw = request("resources/list", params, requestOptions)
        val page = PikAiJson.decodeFromJsonElement(ListResourcesResult.serializer(), raw)
        return page.copy(
            resources = page.resources.map { r -> if (r.name.isBlank()) r.copy(name = r.uri) else r },
        )
    }

    public suspend fun listResources(requestOptions: McpRequestOptions = McpRequestOptions()): List<McpResource> {
        val all = mutableListOf<McpResource>()
        val seen = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        while (pages < MAX_LIST_PAGES) {
            pages++
            val page = listResourcesPage(cursor, requestOptions)
            all += page.resources
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seen.add(next)) break
            cursor = next
        }
        return all
    }

    public suspend fun listResourceTemplatesPage(
        cursor: String? = null,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): ListResourceTemplatesResult {
        val params = cursor?.let { buildJsonObject { put("cursor", it) } }
        val raw = request("resources/templates/list", params, requestOptions)
        val page = PikAiJson.decodeFromJsonElement(ListResourceTemplatesResult.serializer(), raw)
        return page.copy(
            resourceTemplates = page.resourceTemplates.map { t ->
                if (t.name.isBlank()) t.copy(name = t.uriTemplate) else t
            },
        )
    }

    public suspend fun listResourceTemplates(
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): List<McpResourceTemplate> {
        val all = mutableListOf<McpResourceTemplate>()
        val seen = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        while (pages < MAX_LIST_PAGES) {
            pages++
            val page = listResourceTemplatesPage(cursor, requestOptions)
            all += page.resourceTemplates
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seen.add(next)) break
            cursor = next
        }
        return all
    }

    public suspend fun readResource(
        uri: String,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): ReadResourceResult {
        val raw = request("resources/read", buildJsonObject { put("uri", uri) }, requestOptions)
        return PikAiJson.decodeFromJsonElement(ReadResourceResult.serializer(), raw)
    }

    public suspend fun listPrompts(requestOptions: McpRequestOptions = McpRequestOptions()): List<McpPrompt> {
        val all = mutableListOf<McpPrompt>()
        val seen = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        while (pages < MAX_LIST_PAGES) {
            pages++
            val params = cursor?.let { buildJsonObject { put("cursor", it) } }
            val raw = request("prompts/list", params, requestOptions)
            val page = PikAiJson.decodeFromJsonElement(ListPromptsResult.serializer(), raw)
            all += page.prompts
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seen.add(next)) break
            cursor = next
        }
        return all
    }

    public suspend fun getPrompt(
        name: String,
        arguments: Map<String, String>? = null,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): GetPromptResult {
        val params = buildJsonObject {
            put("name", name)
            if (arguments != null) {
                put("arguments", buildJsonObject { arguments.forEach { (k, v) -> put(k, v) } })
            }
        }
        val raw = request("prompts/get", params, requestOptions)
        return PikAiJson.decodeFromJsonElement(GetPromptResult.serializer(), raw)
    }

    public suspend fun notify(method: String, params: JsonObject? = null) {
        val activeTransport = transport ?: throw McpConnectionClosedError("MCP client is not connected")
        if (_state == McpClientState.CLOSED) throw McpConnectionClosedError()
        val effectiveParams = if (isStateless) {
            withStatelessMetaPreEncoded(
                params = params,
                protocolVersion = STATELESS_PROTOCOL_VERSION,
                clientInfoJson = clientInfoJson,
                clientCapabilitiesJson = effectiveCapabilitiesJson,
                logLevelName = logLevelName,
            )
        } else {
            params
        }
        activeTransport.send(JsonRpcNotification(method = method, params = effectiveParams))
    }

    public suspend fun request(
        method: String,
        params: JsonObject? = null,
        requestOptions: McpRequestOptions = McpRequestOptions(),
    ): JsonElement {
        check(_state == McpClientState.CONNECTED) { "McpClient is not connected (state=$_state)" }
        val timeout = requestOptions.timeoutMs?.let { validateTimeoutMs(it, "requestOptions.timeoutMs") }
            ?: validatedRequestTimeoutMs
        if (!isStateless) {
            return sendRawRequest(
                method = method,
                params = params,
                timeoutMs = timeout,
                onProgress = requestOptions.onProgress,
                headers = requestOptions.headers,
                allowCancelNotification = true,
            )
        }

        // Stateless 2026-07-28 multi-round input_required loop
        var currentParams = withStatelessMetaPreEncoded(
            params = params,
            protocolVersion = STATELESS_PROTOCOL_VERSION,
            clientInfoJson = clientInfoJson,
            clientCapabilitiesJson = effectiveCapabilitiesJson,
            logLevelName = logLevelName,
        )
        repeat(MAX_INPUT_ROUNDS) {
            val raw = sendRawRequest(
                method = method,
                params = currentParams,
                timeoutMs = timeout,
                onProgress = requestOptions.onProgress,
                headers = requestOptions.headers,
                allowCancelNotification = false,
            )
            when (val sr = readStatelessResult(raw)) {
                is StatelessResult.Complete -> return sr.result
                is StatelessResult.Extension -> return sr.result
                is StatelessResult.InputRequired -> {
                    val responses = buildJsonObject {
                        for ((key, req) in sr.inputRequests) {
                            val handler = stateLock.withLock { requestHandlers[req.method] }
                                ?: throw McpError(
                                    JsonRpcErrorCodes.METHOD_NOT_FOUND,
                                    "No client handler for stateless input request '${req.method}'",
                                )
                            val resElem = handler(req.params)
                            put(key, resElem)
                        }
                    }
                    currentParams = buildJsonObject {
                        currentParams.forEach { (k, v) ->
                            if (k != "inputResponses" && k != "requestState") put(k, v)
                        }
                        put("inputResponses", responses)
                        sr.requestState?.let { put("requestState", it) }
                    }
                }
            }
        }
        throw McpError(JsonRpcErrorCodes.INTERNAL_ERROR, "Exceeded $MAX_INPUT_ROUNDS stateless input_required rounds")
    }

    private suspend fun sendRawRequest(
        method: String,
        params: JsonObject?,
        timeoutMs: Long,
        onProgress: ((ProgressNotification) -> Unit)? = null,
        headers: Map<String, String> = emptyMap(),
        allowCancelNotification: Boolean = true,
    ): JsonElement {
        val activeTransport = transport ?: throw McpConnectionClosedError()
        val id = stateLock.withLock {
            if (_state == McpClientState.CLOSED) throw McpConnectionClosedError()
            JsonRpcId.NumberId(nextId++)
        }

        val finalParams = if (onProgress != null) {
            val existingMeta = params?.get("_meta") as? JsonObject
            val meta = buildJsonObject {
                existingMeta?.forEach { (k, v) -> put(k, v) }
                put("progressToken", id.value)
            }
            buildJsonObject {
                params?.forEach { (k, v) -> if (k != "_meta") put(k, v) }
                put("_meta", meta)
            }
        } else {
            params
        }

        val deferred = CompletableDeferred<JsonElement>()
        val entry = PendingRequest(
            id = id,
            deferred = deferred,
            onProgress = onProgress,
            timeoutMs = timeoutMs,
            allowCancelNotification = allowCancelNotification,
            timeoutJob = null,
        )
        stateLock.withLock {
            if (_state == McpClientState.CLOSED) throw McpConnectionClosedError()
            pending[id] = entry
            armTimeoutLocked(entry)
        }

        var activeSendJob: Job? = null
        try {
            return coroutineScope {
                val sendJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        activeTransport.send(JsonRpcRequest(id = id, method = method, params = finalParams), McpSendOptions(headers))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        deferred.completeExceptionally(t)
                    }
                }
                activeSendJob = sendJob
                stateLock.withLock {
                    if (pending[id] === entry) {
                        entry.sendJob = sendJob
                    }
                }
                // Catch McpError inside coroutineScope so structured concurrency does not cancel
                // sendJob before the HTTP transport finishes EOF teardown and returns the socket to the pool.
                val outcome = try {
                    Result.success(deferred.await())
                } catch (e: McpError) {
                    Result.failure(e)
                }
                if (sendJob.isActive) {
                    withContext(Dispatchers.Default) {
                        withTimeoutOrNull(SEND_DRAIN_KEEPALIVE_MS) { sendJob.join() }
                    }
                    if (sendJob.isActive) {
                        sendJob.cancel()
                    }
                }
                outcome.getOrThrow()
            }
        } catch (e: CancellationException) {
            val removed = stateLock.withLock {
                pending.remove(id)
            }
            removed?.timeoutJob?.cancel()
            (removed?.sendJob ?: activeSendJob)?.cancel()
            if (removed != null && allowCancelNotification) {
                sendCancelledNotificationBestEffort(id, e.message ?: "Request cancelled")
            }
            throw e
        } catch (e: Throwable) {
            val removed = stateLock.withLock {
                pending.remove(id)
            }
            removed?.timeoutJob?.cancel()
            val sj = removed?.sendJob ?: activeSendJob
            if (sj != null && sj.isActive) {
                sj.cancel()
            }
            throw e
        }
    }

    private fun armTimeoutLocked(entry: PendingRequest) {
        entry.timeoutJob?.cancel()
        if (entry.timeoutMs <= 0L) return
        entry.timeoutJob = scope.launch {
            delay(entry.timeoutMs)
            val removed = stateLock.withLock { pending.remove(entry.id) } ?: return@launch
            removed.deferred.completeExceptionally(McpTimeoutError(entry.timeoutMs))
            removed.sendJob?.cancel(CancellationException("Request timed out after ${entry.timeoutMs}ms"))
            if (entry.allowCancelNotification) {
                sendCancelledNotificationBestEffort(entry.id, "Request timed out after ${entry.timeoutMs}ms")
            }
        }
    }

    private suspend fun sendCancelledNotificationNow(id: JsonRpcId, reason: String) {
        val activeTransport = transport ?: return
        if (_state == McpClientState.CLOSED || isStateless) return
        runCatching {
            val params = buildJsonObject {
                when (id) {
                    is JsonRpcId.NumberId -> put("requestId", id.value)
                    is JsonRpcId.StringId -> put("requestId", id.value)
                }
                put("reason", reason)
            }
            activeTransport.send(JsonRpcNotification("notifications/cancelled", params))
        }
    }

    private fun sendCancelledNotificationBestEffort(id: JsonRpcId, reason: String) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(2_000L) {
                sendCancelledNotificationNow(id, reason)
            }
        }
    }

    private fun handleIncomingMessage(message: JsonRpcMessage) {
        when (message) {
            is JsonRpcSuccessResponse -> {
                val normalizedId = JsonRpcId.normalizeOwnRequestId(message.id)
                val req = stateLock.withLock {
                    pending.remove(normalizedId)
                }
                if (req != null) {
                    req.timeoutJob?.cancel()
                    req.deferred.complete(message.result)
                }
            }
            is JsonRpcErrorResponse -> {
                val normalizedId = JsonRpcId.normalizeOwnRequestId(message.id)
                val req = stateLock.withLock {
                    pending.remove(normalizedId)
                }
                if (req != null) {
                    req.timeoutJob?.cancel()
                    req.deferred.completeExceptionally(
                        McpError(message.error.code, message.error.message, message.error.data),
                    )
                }
            }
            is JsonRpcNotification -> handleIncomingNotification(message)
            is JsonRpcRequest -> handleIncomingRequest(message)
        }
    }

    private fun handleIncomingNotification(notification: JsonRpcNotification) {
        when (notification.method) {
            "notifications/progress" -> {
                val params = notification.params ?: return
                val prog = runCatching {
                    PikAiJson.decodeFromJsonElement(ProgressNotification.serializer(), params)
                }.getOrNull() ?: return
                val tokenId = JsonRpcId.normalizeOwnRequestId(prog.progressToken)
                val callback = stateLock.withLock {
                    val entry = pending[tokenId]
                    if (entry != null) {
                        armTimeoutLocked(entry)
                        entry.onProgress
                    } else {
                        null
                    }
                }
                callback?.invoke(prog)
            }
            "notifications/cancelled" -> {
                val rawId = notification.params?.get("requestId") ?: return
                val id = when {
                    rawId is JsonPrimitive && rawId.isString -> JsonRpcId.StringId(rawId.content)
                    rawId is JsonPrimitive -> rawId.content.toLongOrNull()?.let { JsonRpcId.NumberId(it) } ?: return
                    else -> return
                }
                val job = stateLock.withLock { incomingJobs.remove(id) }
                job?.cancel(CancellationException("Cancelled by server"))
            }
        }
        val listeners = stateLock.withLock { notificationHandlers[notification.method]?.toList().orEmpty() }
        for (l in listeners) {
            runCatching { l(notification.params) }.onFailure { emitError(it) }
        }
    }

    private fun handleIncomingRequest(request: JsonRpcRequest) {
        val activeTransport = transport ?: return
        val handler = stateLock.withLock { requestHandlers[request.method] }
        if (handler == null) {
            scope.launch {
                runCatching {
                    activeTransport.send(
                        JsonRpcErrorResponse(
                            id = request.id,
                            error = JsonRpcErrorObject(
                                code = JsonRpcErrorCodes.METHOD_NOT_FOUND,
                                message = "Method not found: ${request.method}",
                            ),
                        ),
                    )
                }
            }
            return
        }
        lateinit var handlerJob: Job
        handlerJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val res = handler(request.params)
                activeTransport.send(JsonRpcSuccessResponse(id = request.id, result = res))
            } catch (_: CancellationException) {
                // Server cancelled the request; no response needed
            } catch (e: McpError) {
                runCatching {
                    activeTransport.send(
                        JsonRpcErrorResponse(
                            id = request.id,
                            error = JsonRpcErrorObject(code = e.code, message = e.message ?: "MCP error", data = e.data),
                        ),
                    )
                }
            } catch (e: Throwable) {
                runCatching {
                    activeTransport.send(
                        JsonRpcErrorResponse(
                            id = request.id,
                            error = JsonRpcErrorObject(
                                code = JsonRpcErrorCodes.INTERNAL_ERROR,
                                message = e.message ?: e.toString(),
                            ),
                        ),
                    )
                }
            } finally {
                stateLock.withLock {
                    if (incomingJobs[request.id] === handlerJob) {
                        incomingJobs.remove(request.id)
                    }
                }
            }
        }
        val registered = stateLock.withLock {
            if (_state == McpClientState.CLOSED) {
                false
            } else {
                incomingJobs[request.id] = handlerJob
                true
            }
        }
        if (registered) {
            handlerJob.start()
        } else {
            handlerJob.cancel()
        }
    }

    public suspend fun close() {
        val (t, unsubs, toFail, jobsToCancel) = stateLock.withLock {
            val prevTransport = transport
            val prevUnsubs = unsubTransport
            _state = McpClientState.CLOSED
            transport = null
            unsubTransport = emptyList()
            val pendingList = pending.values.toList()
            pending.clear()
            val jobList = incomingJobs.values.toList()
            incomingJobs.clear()
            Quad(prevTransport, prevUnsubs, pendingList, jobList)
        }
        unsubs.forEach { runCatching { it() } }

        val err = McpConnectionClosedError()
        withContext(NonCancellable) {
            for (j in jobsToCancel) j.cancel()
            for (req in toFail) {
                req.timeoutJob?.cancel()
                req.sendJob?.cancel(CancellationException("MCP connection closed"))
                req.deferred.completeExceptionally(err)
            }
            emitCloseOnce()
            if (t != null) {
                runCatching { t.close() }
            }
            clientJob.cancel()
        }
    }

    private fun markClosed() {
        var oldTransport: McpTransport? = null
        val (toFail, jobsToCancel) = stateLock.withLock {
            _state = McpClientState.CLOSED
            oldTransport = transport
            transport = null
            val pendingList = pending.values.toList()
            pending.clear()
            val jobList = incomingJobs.values.toList()
            incomingJobs.clear()
            pendingList to jobList
        }
        val err = McpConnectionClosedError()
        for (j in jobsToCancel) j.cancel()
        for (req in toFail) {
            req.timeoutJob?.cancel()
            req.sendJob?.cancel(CancellationException("MCP connection closed"))
            req.deferred.completeExceptionally(err)
        }
        emitCloseOnce()
        val t = oldTransport
        if (t != null) {
            // Ensure underlying stdio child process / HTTP client is reaped even on natural EOF.
            options.scope.launch(NonCancellable) {
                runCatching { t.close() }
            }
        }
        clientJob.cancel()
    }

    private fun emitCloseOnce() {
        val listeners = stateLock.withLock {
            if (closeEmitted) {
                null
            } else {
                closeEmitted = true
                closeListeners.toList()
            }
        } ?: return
        for (l in listeners) runCatching { l() }
    }

    private fun emitError(t: Throwable) {
        val listeners = stateLock.withLock { errorListeners.toList() }
        for (l in listeners) runCatching { l(t) }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private companion object {
        fun validateTimeoutMs(timeoutMs: Long, label: String): Long {
            require(timeoutMs >= 0L) { "$label must be >= 0ms (got $timeoutMs)" }
            return if (timeoutMs == 0L) 0L else timeoutMs.coerceAtMost(MAX_REQUEST_TIMEOUT_MS)
        }
    }
}
