package dev.pik.mcp.transport

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.SseEventTooLargeException
import dev.pik.ai.util.createDefaultHttpClient
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.oauth.McpOAuthAuthorizationRequiredError
import dev.pik.mcp.oauth.McpOAuthStateStore
import dev.pik.mcp.oauth.StoredMcpOAuthProvider
import dev.pik.mcp.oauth.UnauthorizedContext
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.JsonRpcErrorObject
import dev.pik.mcp.protocol.JsonRpcErrorResponse
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcResponse
import dev.pik.mcp.protocol.McpAuthRequiredError
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.McpHttpError
import dev.pik.mcp.protocol.McpSessionExpiredError
import dev.pik.mcp.protocol.STATELESS_PROTOCOL_VERSION
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
import dev.pik.mcp.protocol.parseJsonRpcMessage
import dev.pik.mcp.protocol.standardRequestHeaders
import dev.pik.mcp.protocol.utf8ByteLength
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.delete
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

public data class StreamableHttpReconnectOptions(
    val initialDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 30_000L,
    val maxRetries: Int = 5,
)

public data class StreamableHttpTransportOptions(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val httpClient: HttpClient? = null,
    val openGetStream: Boolean = true,
    val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    val authProvider: McpAuthProvider? = null,
    val reconnect: StreamableHttpReconnectOptions = StreamableHttpReconnectOptions(),
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
)

/**
 * Reusable shared HTTP client handle for multiple [StreamableHttpTransport] and [StoredMcpOAuthProvider]
 * instances without exposing Ktor types to higher-level modules.
 */
public class McpSharedHttpClient {
    private val baseClient: HttpClient = createDefaultHttpClient()
    internal val client: HttpClient = HttpClient(baseClient.engine) { followRedirects = false }
    internal val oauthClient: HttpClient get() = client

    public fun createTransport(
        url: String,
        headers: Map<String, String> = emptyMap(),
        authProvider: McpAuthProvider? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ): StreamableHttpTransport = StreamableHttpTransport(
        StreamableHttpTransportOptions(
            url = url,
            headers = headers,
            httpClient = client,
            authProvider = authProvider,
            scope = scope,
        ),
    )

    public fun createOAuthProvider(
        stateKey: String,
        serverUrl: String,
        store: McpOAuthStateStore,
    ): StoredMcpOAuthProvider = StoredMcpOAuthProvider(
        stateKey = stateKey,
        serverUrl = serverUrl,
        store = store,
        sharedHttpClient = oauthClient,
    )

    public fun close() {
        runCatching { client.close() }
        runCatching { baseClient.close() }
    }
}

/**
 * Pure KMP Streamable HTTP transport for MCP (`2025-11-25` stateful & `2026-07-28` stateless).
 * Mirrors TS `@earendil-works/pik-mcp` `transports/streamable-http.ts`.
 */
public class StreamableHttpTransport(
    private val options: StreamableHttpTransportOptions,
) : TransportEvents() {
    override val sendsHeaders: Boolean = true

    private val ownsClient: Boolean = options.httpClient == null
    private val ownedBaseClient: HttpClient? = if (ownsClient) createDefaultHttpClient() else null
    private val wrappedExternalClient: Boolean = options.httpClient != null && options.httpClient.pluginOrNull(HttpRedirect) != null
    private val httpClient: HttpClient = when {
        ownsClient -> HttpClient(ownedBaseClient!!.engine) { followRedirects = false }
        wrappedExternalClient -> HttpClient(options.httpClient!!.engine) { followRedirects = false }
        else -> options.httpClient!!
    }
    private val transportJob = SupervisorJob(options.scope.coroutineContext[Job])
    private val scope = CoroutineScope(options.scope.coroutineContext + transportJob)

    @Volatile
    private var started = false
    @Volatile
    private var closed = false
    @Volatile
    private var sessionId: String? = null
    @Volatile
    private var protocolVersion: String? = null
    @Volatile
    private var lastToken: String? = null
    @Volatile
    private var lastEventId: String? = null
    @Volatile
    private var serverRetryMs: Long? = null
    @Volatile
    private var getStreamDisabled = false
    @Volatile
    private var getStreamJob: Job? = null

    public fun getSessionId(): String? = sessionId

    override fun setProtocolVersion(version: String) {
        protocolVersion = version
    }

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StreamableHttpTransport already closed")
        started = true
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StreamableHttpTransport is closed")
        if (!started) start()

        val isStateless = protocolVersion == STATELESS_PROTOCOL_VERSION
        if (isStateless && message is JsonRpcNotification && message.method == "notifications/cancelled") {
            return
        }

        val bodyText = encodeJsonRpcMessageToString(message)
        val extraHeaders = buildMap<String, String> {
            putAll(this@StreamableHttpTransport.options.headers)
            if (!isStateless) {
                sessionId?.let { put("Mcp-Session-Id", it) }
            }
            protocolVersion?.let { put("MCP-Protocol-Version", it) }
            if (isStateless && message is JsonRpcRequest) {
                putAll(standardRequestHeaders(message.method, message.params))
            }
            putAll(options.headers)
        }

        executeAuthorizedPost(message, bodyText, extraHeaders, retriedAuth = false)
    }

    private suspend fun executeAuthorizedPost(
        message: JsonRpcMessage,
        bodyText: String,
        extraHeaders: Map<String, String>,
        retriedAuth: Boolean,
    ) {
        val token = options.authProvider?.token()?.also { lastToken = it }
        var retryWithFreshAuth = false

        httpClient.preparePost(options.url) {
            contentType(ContentType.Application.Json)
            headers {
                append("Accept", "application/json, text/event-stream")
                extraHeaders.forEach { (k, v) ->
                    require(isSafeHttpHeaderToken(k) && isSafeHttpHeaderValue(v)) {
                        "Invalid HTTP header name or value containing control characters"
                    }
                    remove(k)
                    append(k, v)
                }
                if (!token.isNullOrBlank()) {
                    require(isSafeHttpHeaderValue(token)) { "Invalid Bearer token containing control characters" }
                    remove("Authorization")
                    append("Authorization", "Bearer $token")
                }
            }
            setBody(bodyText)
        }.execute { response ->
            val status = response.status.value
            val wwwAuth = response.headers["WWW-Authenticate"]
            val isInsufficientScope = status == 403 && wwwAuth?.contains("insufficient_scope", ignoreCase = true) == true
            if ((status == 401 || isInsufficientScope) && !retriedAuth && options.authProvider != null) {
                options.authProvider.onUnauthorized(
                    UnauthorizedContext(
                        status = status,
                        wwwAuthenticate = wwwAuth,
                        serverUrl = options.url,
                        token = token,
                    ),
                )
                retryWithFreshAuth = true
                return@execute
            }

            if (status == 401 || isInsufficientScope) {
                throw McpAuthRequiredError(status = status, wwwAuthenticate = wwwAuth)
            }

            if (status == 404 && sessionId != null) {
                sessionId = null
                throw McpSessionExpiredError()
            }

            if (protocolVersion != STATELESS_PROTOCOL_VERSION) {
                response.headers["Mcp-Session-Id"]?.takeIf { it.isNotBlank() && isSafeHttpHeaderValue(it) }?.let {
                    sessionId = it
                }
            }

            if (status == 202 || status == 204) {
                if (message is JsonRpcRequest) {
                    throw McpHttpError(status = status, message = "MCP server returned HTTP $status for JSON-RPC request '${message.method}'")
                }
                if (message is JsonRpcNotification && message.method == "notifications/initialized") {
                    maybeStartGetStream()
                }
                return@execute
            }

            if (status !in 200..299) {
                val errBody = readBoundedText(response.bodyAsChannel(), maxBytes = 8192, throwOnOverflow = false)
                val expectedId = (message as? JsonRpcRequest)?.id
                if (status in 400..499 && tryEmitJsonRpcErrorBody(errBody, expectedId)) {
                    return@execute
                }
                val snippet = errBody.take(500)
                throw McpHttpError(status = status, message = "MCP HTTP error ($status): $snippet", body = errBody)
            }

            if (message is JsonRpcNotification && message.method == "notifications/initialized") {
                maybeStartGetStream()
            }

            val contentTypeHeader = response.headers["Content-Type"].orEmpty().lowercase()
            val expectedRequestId = (message as? JsonRpcRequest)?.id
            if (contentTypeHeader.contains("text/event-stream")) {
                consumeSseResponse(response, expectedRequestId = expectedRequestId)
            } else {
                val respText = readBoundedText(response.bodyAsChannel(), maxBytes = options.maxMessageBytes, throwOnOverflow = true)
                if (respText.isNotBlank()) {
                    parseAndEmitJsonPayload(respText, status = status, expectedRequestId = expectedRequestId)
                } else if (message is JsonRpcRequest) {
                    throw McpHttpError(
                        status = status,
                        message = "MCP server returned empty HTTP $status body for JSON-RPC request '${message.method}'",
                    )
                }
            }
        }

        if (retryWithFreshAuth) {
            executeAuthorizedPost(message, bodyText, extraHeaders, retriedAuth = true)
        }
    }

    private fun tryEmitJsonRpcErrorBody(
        body: String,
        expectedRequestId: dev.pik.mcp.protocol.JsonRpcId?,
    ): Boolean {
        // Only suppress McpHttpError when the response carries a JSON-RPC error matching our outgoing
        // request ID; otherwise McpClient would hang until requestTimeoutMs waiting for a mismatched ID.
        if (expectedRequestId == null) return false
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return false
        val parsed = runCatching { parseJsonRpcMessage(trimmed) }.getOrNull() ?: return false
        if (parsed is JsonRpcErrorResponse &&
            (parsed.id == expectedRequestId ||
                dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(parsed.id) ==
                dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(expectedRequestId))
        ) {
            emitMessage(parsed)
            return true
        }
        return false
    }

    private fun parseAndEmitJsonPayload(
        rawText: String,
        status: Int = 200,
        expectedRequestId: dev.pik.mcp.protocol.JsonRpcId? = null,
    ) {
        if (utf8ByteLength(rawText) > options.maxMessageBytes) {
            val err = McpHttpError(413, "MCP HTTP payload exceeds maxMessageBytes (${options.maxMessageBytes})")
            emitError(err)
            throw err
        }
        val expectedNorm = expectedRequestId?.let { dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(it) }
        var matchedExpected = expectedRequestId == null
        fun emitAndTrack(msg: JsonRpcMessage) {
            if (!matchedExpected && msg is JsonRpcResponse &&
                (msg.id == expectedRequestId || dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(msg.id) == expectedNorm)
            ) {
                matchedExpected = true
            }
            emitMessage(msg)
        }
        val elem = PikAiJson.parseToJsonElement(rawText)
        when (elem) {
            is JsonArray -> {
                for (item in elem) {
                    emitAndTrack(parseJsonRpcMessage(item))
                }
            }
            is JsonObject -> {
                emitAndTrack(parseJsonRpcMessage(elem))
            }
            else -> throw McpHttpError(500, "Unexpected non-object JSON-RPC HTTP response")
        }
        if (!matchedExpected) {
            throw McpHttpError(
                status = status,
                message = "MCP server returned HTTP $status JSON response without matching id $expectedRequestId",
            )
        }
    }

    private suspend fun readBoundedText(
        channel: ByteReadChannel,
        maxBytes: Int,
        throwOnOverflow: Boolean,
    ): String {
        val buf = ByteArray(minOf(8192, maxBytes.coerceAtLeast(1)))
        val chunks = ArrayList<ByteArray>()
        var total = 0
        while (!channel.isClosedForRead) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            if (n == 0) continue
            if (total + n > maxBytes) {
                if (throwOnOverflow) {
                    runCatching { channel.cancel() }
                    val err = McpHttpError(413, "MCP HTTP payload exceeds maxMessageBytes ($maxBytes)")
                    emitError(err)
                    throw err
                }
                val keep = (maxBytes - total).coerceAtLeast(0)
                if (keep > 0) {
                    chunks.add(buf.copyOf(keep))
                    total += keep
                }
                runCatching { channel.cancel() }
                break
            }
            chunks.add(buf.copyOf(n))
            total += n
        }
        if (total == 0) return ""
        if (chunks.size == 1) return chunks[0].decodeToString()
        val combined = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            c.copyInto(combined, pos)
            pos += c.size
        }
        return combined.decodeToString()
    }

    private suspend fun consumeSseResponse(
        response: HttpResponse,
        expectedRequestId: dev.pik.mcp.protocol.JsonRpcId?,
    ): Int {
        val channel = response.bodyAsChannel()
        val decoder = SseDecoder(maxEventBytes = options.maxMessageBytes)
        val buf = ByteArray(8192)
        var gotExpectedResponse = expectedRequestId == null
        var receivedEvents = 0

        fun emitOversizedSseError() {
            val err = McpHttpError(413, "MCP SSE event exceeds maxMessageBytes (${options.maxMessageBytes})")
            emitError(err)
            if (expectedRequestId != null && !gotExpectedResponse) {
                gotExpectedResponse = true
                emitMessage(
                    JsonRpcErrorResponse(
                        id = expectedRequestId,
                        error = JsonRpcErrorObject(
                            code = JsonRpcErrorCodes.INVALID_REQUEST,
                            message = err.message ?: "SSE payload too large",
                        ),
                    ),
                )
            }
        }

        fun handleEvent(ev: dev.pik.ai.util.ServerSentEvent) {
            ev.id?.takeIf { isSafeHttpHeaderValue(it) }?.let { lastEventId = it }
            ev.retryMs?.let { if (it >= 0L) serverRetryMs = it }
            if (ev.event != null && ev.event != "message") return
            val data = ev.data.trim()
            if (data.isEmpty()) return
            if (utf8ByteLength(data) > options.maxMessageBytes) {
                emitOversizedSseError()
                return
            }
            try {
                val msg = parseJsonRpcMessage(data)
                receivedEvents++
                if (msg is JsonRpcResponse && expectedRequestId != null &&
                    (msg.id == expectedRequestId || dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(msg.id) == dev.pik.mcp.protocol.JsonRpcId.normalizeOwnRequestId(expectedRequestId))
                ) {
                    gotExpectedResponse = true
                }
                emitMessage(msg)
            } catch (t: Throwable) {
                emitError(t)
            }
        }

        try {
            while (!channel.isClosedForRead && !closed) {
                val n = channel.readAvailable(buf, 0, buf.size)
                if (n > 0) {
                    val events = try {
                        decoder.push(buf, n)
                    } catch (_: SseEventTooLargeException) {
                        runCatching { channel.cancel() }
                        emitOversizedSseError()
                        return receivedEvents
                    }
                    for (ev in events) {
                        handleEvent(ev)
                        if (expectedRequestId != null && gotExpectedResponse) {
                            // Drain clean EOF quickly so the HTTP client returns the TCP/TLS socket to the
                            // keep-alive pool; only cancel if the server holds the POST SSE stream open.
                            if (!channel.isClosedForRead) {
                                val drainedCleanly = try {
                                    withContext(Dispatchers.Default) {
                                        withTimeoutOrNull(50L) {
                                            var extraRead = 0
                                            while (!channel.isClosedForRead && extraRead < 4096) {
                                                val r = channel.readAvailable(buf, 0, minOf(buf.size, 4096 - extraRead))
                                                if (r < 0) return@withTimeoutOrNull true
                                                if (r == 0) break
                                                extraRead += r
                                            }
                                            channel.isClosedForRead
                                        }
                                    } == true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    false
                                }
                                if (!drainedCleanly) {
                                    runCatching { channel.cancel() }
                                }
                            }
                            return receivedEvents
                        }
                    }
                } else if (n < 0) {
                    break
                }
            }
            val trailing = try {
                decoder.end()
            } catch (_: SseEventTooLargeException) {
                emitOversizedSseError()
                return receivedEvents
            }
            for (ev in trailing) {
                handleEvent(ev)
            }
            if (!gotExpectedResponse && expectedRequestId != null && !closed) {
                emitMessage(
                    JsonRpcErrorResponse(
                        id = expectedRequestId,
                        error = JsonRpcErrorObject(
                            code = JsonRpcErrorCodes.INTERNAL_ERROR,
                            message = "SSE response stream ended before receiving response",
                        ),
                    ),
                )
            }
            return receivedEvents
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!gotExpectedResponse && expectedRequestId != null) {
                emitMessage(
                    JsonRpcErrorResponse(
                        id = expectedRequestId,
                        error = JsonRpcErrorObject(
                            code = JsonRpcErrorCodes.INTERNAL_ERROR,
                            message = "SSE response stream interrupted: ${e.message ?: e}",
                        ),
                    ),
                )
                return receivedEvents
            }
            emitError(e)
            if (expectedRequestId == null) {
                throw e
            }
            return receivedEvents
        }
    }

    private fun maybeStartGetStream() {
        if (closed || !options.openGetStream || getStreamDisabled || protocolVersion == STATELESS_PROTOCOL_VERSION) {
            return
        }
        if (getStreamJob?.isActive == true) return
        getStreamJob = scope.launch {
            var attempt = 0
            var totalSuccessfulReconnects = 0
            val maxSuccessfulReconnects = 64
            var retriedGetAuth = false
            while (!closed && !getStreamDisabled) {
                var receivedEvents = 0
                var connected = false
                var refreshAuthAndRetry = false
                try {
                    val token = options.authProvider?.token()?.also { lastToken = it }
                    httpClient.prepareGet(options.url) {
                        headers {
                            append("Accept", "text/event-stream")
                            options.headers.forEach { (k, v) ->
                                require(isSafeHttpHeaderToken(k) && isSafeHttpHeaderValue(v)) {
                                    "Invalid HTTP header name or value containing control characters"
                                }
                                remove(k)
                                append(k, v)
                            }
                            sessionId?.takeIf { isSafeHttpHeaderValue(it) }?.let {
                                remove("Mcp-Session-Id"); append("Mcp-Session-Id", it)
                            }
                            protocolVersion?.takeIf { isSafeHttpHeaderValue(it) }?.let {
                                remove("MCP-Protocol-Version"); append("MCP-Protocol-Version", it)
                            }
                            lastEventId?.takeIf { isSafeHttpHeaderValue(it) }?.let {
                                remove("Last-Event-ID"); append("Last-Event-ID", it)
                            }
                            if (!token.isNullOrBlank()) {
                                require(isSafeHttpHeaderValue(token)) { "Invalid Bearer token containing control characters" }
                                remove("Authorization")
                                append("Authorization", "Bearer $token")
                            }
                        }
                    }.execute { response ->
                        val status = response.status.value
                        if (status == 401 && !retriedGetAuth && options.authProvider != null) {
                            retriedGetAuth = true
                            options.authProvider.onUnauthorized(
                                UnauthorizedContext(
                                    status = status,
                                    wwwAuthenticate = response.headers["WWW-Authenticate"],
                                    serverUrl = options.url,
                                    token = token,
                                ),
                            )
                            refreshAuthAndRetry = true
                            return@execute
                        }
                        if (status == 405 || status == 404 || status == 401 || status == 403) {
                            getStreamDisabled = true
                            return@execute
                        }
                        if (status in 200..299 && response.headers["Content-Type"].orEmpty().lowercase().contains("text/event-stream")) {
                            connected = true
                            retriedGetAuth = false
                            receivedEvents = consumeSseResponse(response, expectedRequestId = null)
                        } else {
                            getStreamDisabled = true
                        }
                    }
                    if (refreshAuthAndRetry) continue
                    if (closed || getStreamDisabled) break
                    if (connected && receivedEvents > 0) {
                        attempt = 0
                        totalSuccessfulReconnects++
                        if (totalSuccessfulReconnects > maxSuccessfulReconnects) {
                            getStreamDisabled = true
                            break
                        }
                        val waitMs = max(serverRetryMs ?: 0L, options.reconnect.initialDelayMs)
                        if (waitMs > 0L) delay(waitMs)
                    } else {
                        if (attempt >= options.reconnect.maxRetries) {
                            getStreamDisabled = true
                            break
                        }
                        val backoff = min(
                            (options.reconnect.initialDelayMs * 2.0.pow(attempt.coerceAtMost(30))).toLong(),
                            options.reconnect.maxDelayMs,
                        )
                        val waitMs = max(serverRetryMs ?: 0L, backoff)
                        attempt++
                        if (waitMs > 0L) delay(waitMs)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: McpOAuthAuthorizationRequiredError) {
                    getStreamDisabled = true
                    break
                } catch (_: Throwable) {
                    if (closed || attempt >= options.reconnect.maxRetries) {
                        getStreamDisabled = true
                        break
                    }
                    val backoff = min(
                        (options.reconnect.initialDelayMs * 2.0.pow(attempt.coerceAtMost(30))).toLong(),
                        options.reconnect.maxDelayMs,
                    )
                    val waitMs = max(serverRetryMs ?: 0L, backoff)
                    attempt++
                    if (waitMs > 0L) delay(waitMs)
                }
            }
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        getStreamJob?.cancel()
        val activeSession = sessionId
        try {
            if (activeSession != null && protocolVersion != STATELESS_PROTOCOL_VERSION) {
                withContext(NonCancellable + Dispatchers.Default) {
                    withTimeoutOrNull(1_000L) {
                        runCatching {
                            httpClient.delete(options.url) {
                                headers {
                                    options.headers.forEach { (k, v) ->
                                        if (isSafeHttpHeaderToken(k) && isSafeHttpHeaderValue(v)) {
                                            remove(k)
                                            append(k, v)
                                        }
                                    }
                                    if (isSafeHttpHeaderValue(activeSession)) {
                                        remove("Mcp-Session-Id")
                                        append("Mcp-Session-Id", activeSession)
                                    }
                                    protocolVersion?.takeIf { isSafeHttpHeaderValue(it) }?.let {
                                        remove("MCP-Protocol-Version")
                                        append("MCP-Protocol-Version", it)
                                    }
                                    lastToken?.takeIf { it.isNotBlank() && isSafeHttpHeaderValue(it) }?.let {
                                        remove("Authorization")
                                        append("Authorization", "Bearer $it")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            transportJob.cancel()
            if (ownsClient || wrappedExternalClient) {
                runCatching { httpClient.close() }
                runCatching { ownedBaseClient?.close() }
            }
            options.authProvider?.let { provider ->
                withContext(NonCancellable) {
                    runCatching { provider.settled() }
                }
            }
            emitClose()
        }
    }
}

private fun isSafeHttpHeaderToken(name: String): Boolean =
    name.isNotBlank() && name.none { it == '\r' || it == '\n' || it == '\u0000' || it == ':' || it.isWhitespace() }

private fun isSafeHttpHeaderValue(value: String): Boolean =
    value.none { it == '\r' || it == '\n' || it == '\u0000' }
