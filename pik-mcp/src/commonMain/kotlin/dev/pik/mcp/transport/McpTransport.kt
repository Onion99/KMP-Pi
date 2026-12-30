package dev.pik.mcp.transport

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.McpError
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.parseJsonRpcMessage
import dev.pik.mcp.protocol.parseJsonRpcMessageRange
import dev.pik.mcp.protocol.utf8ByteLength
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

public const val DEFAULT_MAX_MESSAGE_BYTES: Int = 16 * 1024 * 1024
public const val DEFAULT_MAX_STDERR_BYTES: Int = 64 * 1024
public const val DEFAULT_CLOSE_TIMEOUT_MS: Long = 2_000L

public data class McpSendOptions(
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Bidirectional JSON-RPC transport contract for MCP clients and servers.
 */
public interface McpTransport {
    public val sendsHeaders: Boolean get() = false

    public suspend fun start()
    public suspend fun send(message: JsonRpcMessage, options: McpSendOptions = McpSendOptions())
    public suspend fun close()

    public fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit
    public fun onError(listener: (Throwable) -> Unit): () -> Unit
    public fun onClose(listener: () -> Unit): () -> Unit

    public fun setProtocolVersion(version: String) {}
}

/**
 * Reusable listener registry base class for [McpTransport] implementations.
 */
public abstract class TransportEvents : McpTransport {
    private val listenersLock: PikLock = createPikLock()
    private val messageListeners = LinkedHashSet<(JsonRpcMessage) -> Unit>()
    private val errorListeners = LinkedHashSet<(Throwable) -> Unit>()
    private val closeListeners = LinkedHashSet<() -> Unit>()
    @Volatile
    private var messageListenersSnap: List<(JsonRpcMessage) -> Unit> = emptyList()
    @Volatile
    private var errorListenersSnap: List<(Throwable) -> Unit> = emptyList()
    @Volatile
    private var closeListenersSnap: List<() -> Unit> = emptyList()
    private var closedEmitted: Boolean = false

    override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit {
        listenersLock.withLock {
            messageListeners.add(listener)
            messageListenersSnap = messageListeners.toList()
        }
        return {
            listenersLock.withLock {
                if (messageListeners.remove(listener)) {
                    messageListenersSnap = messageListeners.toList()
                }
            }
        }
    }

    override fun onError(listener: (Throwable) -> Unit): () -> Unit {
        listenersLock.withLock {
            errorListeners.add(listener)
            errorListenersSnap = errorListeners.toList()
        }
        return {
            listenersLock.withLock {
                if (errorListeners.remove(listener)) {
                    errorListenersSnap = errorListeners.toList()
                }
            }
        }
    }

    override fun onClose(listener: () -> Unit): () -> Unit {
        listenersLock.withLock {
            closeListeners.add(listener)
            closeListenersSnap = closeListeners.toList()
        }
        return {
            listenersLock.withLock {
                if (closeListeners.remove(listener)) {
                    closeListenersSnap = closeListeners.toList()
                }
            }
        }
    }

    protected fun emitMessage(message: JsonRpcMessage) {
        val snap = messageListenersSnap
        for (i in snap.indices) snap[i](message)
    }

    protected fun emitError(error: Throwable) {
        val snap = errorListenersSnap
        for (i in snap.indices) snap[i](error)
    }

    protected fun emitClose() {
        val snap = listenersLock.withLock {
            if (closedEmitted) {
                null
            } else {
                closedEmitted = true
                closeListenersSnap
            }
        } ?: return
        for (i in snap.indices) snap[i]()
    }
}

/**
 * Newline-delimited JSON-RPC line reader for stdout pipes with bounded line length and stderr tail.
 * Mirrors TS `@earendil-works/pik-mcp` `transports/lines.ts`.
 */
public class JsonRpcLineReader(
    private val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    private val maxStderrBytes: Int = DEFAULT_MAX_STDERR_BYTES,
    private val onMessage: (JsonRpcMessage) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private var stdoutBuffer = StringBuilder()
    private var stdoutBufferHighWater = 0
    private var stdoutBufferBytes = 0
    private var droppingOversizedLine = false
    private val stderrLock: PikLock = createPikLock()
    private val stderrTail = StringBuilder()

    private fun resetStdoutBuffer() {
        stdoutBuffer.clear()
        stdoutBufferBytes = 0
        if (stdoutBufferHighWater > 65_536) {
            // Release multi-megabyte backing array after a large MCP response
            stdoutBuffer = StringBuilder()
            stdoutBufferHighWater = 0
        }
    }

    private val maxCharsGuaranteedUnderLimit: Int = maxMessageBytes / 3

    public fun feedStdout(chunk: String) {
        var i = 0
        val len = chunk.length
        while (i < len) {
            val nl = chunk.indexOf('\n', i)
            if (nl < 0) {
                appendPendingRange(chunk, i, len)
                break
            }
            if (droppingOversizedLine) {
                droppingOversizedLine = false
                resetStdoutBuffer()
            } else if (stdoutBuffer.isEmpty()) {
                // Zero-copy fast path for complete lines arriving within a single chunk
                val end = if (nl > i && chunk[nl - 1] == '\r') nl - 1 else nl
                val charLen = end - i
                val exceeds = charLen > maxCharsGuaranteedUnderLimit &&
                    utf8ByteLengthRange(chunk, i, end) > maxMessageBytes
                if (exceeds) {
                    onError(McpError(JsonRpcErrorCodes.INVALID_REQUEST, "MCP message exceeds max size of $maxMessageBytes bytes"))
                } else if (charLen > 0 && hasNonWhitespace(chunk, i, end)) {
                    try {
                        onMessage(parseJsonRpcMessageRange(chunk, i, end))
                    } catch (t: Throwable) {
                        onError(t)
                    }
                }
            } else {
                appendPendingRange(chunk, i, nl)
                if (!droppingOversizedLine) {
                    val line = stdoutBuffer.toString().trimEnd('\r')
                    resetStdoutBuffer()
                    if (line.isNotBlank()) {
                        try {
                            onMessage(parseJsonRpcMessage(line))
                        } catch (t: Throwable) {
                            onError(t)
                        }
                    }
                } else {
                    droppingOversizedLine = false
                    resetStdoutBuffer()
                }
            }
            i = nl + 1
        }
    }

    private fun hasNonWhitespace(text: String, start: Int, end: Int): Boolean {
        var idx = start
        while (idx < end) {
            if (!text[idx].isWhitespace()) return true
            idx++
        }
        return false
    }

    public fun feedStderr(chunk: String) {
        if (chunk.isEmpty() || maxStderrBytes <= 0) return
        stderrLock.withLock {
            if (chunk.length >= maxStderrBytes) {
                stderrTail.clear()
                stderrTail.append(chunk, chunk.length - maxStderrBytes, chunk.length)
                return@withLock
            }
            stderrTail.append(chunk)
            val compactThreshold = maxStderrBytes.coerceAtMost(Int.MAX_VALUE / 2) * 2
            if (stderrTail.length >= compactThreshold) {
                stderrTail.deleteRange(0, stderrTail.length - maxStderrBytes)
            }
        }
    }

    public fun end() {
        val trailing = stdoutBuffer.toString().trim()
        resetStdoutBuffer()
        if (trailing.isNotEmpty() && !droppingOversizedLine) {
            onError(McpError(JsonRpcErrorCodes.PARSE_ERROR, "Incomplete trailing JSON-RPC message on stdout"))
        }
        droppingOversizedLine = false
    }

    public fun getStderrTail(): String = stderrLock.withLock {
        if (stderrTail.length <= maxStderrBytes) {
            stderrTail.toString()
        } else {
            stderrTail.substring(stderrTail.length - maxStderrBytes)
        }
    }

    private fun appendPendingRange(chunk: String, start: Int, end: Int) {
        if (droppingOversizedLine || start >= end) return
        val byteLen = utf8ByteLengthRange(chunk, start, end)
        if (stdoutBufferBytes + byteLen > maxMessageBytes) {
            droppingOversizedLine = true
            resetStdoutBuffer()
            onError(McpError(JsonRpcErrorCodes.INVALID_REQUEST, "MCP message exceeds max size of $maxMessageBytes bytes"))
            return
        }
        stdoutBuffer.append(chunk, start, end)
        if (stdoutBuffer.length > stdoutBufferHighWater) {
            stdoutBufferHighWater = stdoutBuffer.length
        }
        stdoutBufferBytes += byteLen
    }

    private fun utf8ByteLengthRange(text: String, start: Int, end: Int): Int {
        var bytes = end - start
        var idx = start
        while (idx < end) {
            val c = text[idx]
            val code = c.code
            if (code >= 0x80) {
                if (code < 0x800) {
                    bytes += 1
                } else if (c.isHighSurrogate() && idx + 1 < end && text[idx + 1].isLowSurrogate()) {
                    bytes += 2
                    idx++
                } else {
                    bytes += 2
                }
            }
            idx++
        }
        return bytes
    }
}

/**
 * Paired in-memory [McpTransport] for deterministic tests and in-process MCP servers.
 */
public class InMemoryTransport internal constructor(
    private val scope: CoroutineScope,
) : TransportEvents() {
    internal var peer: InMemoryTransport? = null
    private var started = false
    private var closed = false
    private val pendingBeforeStart = ArrayDeque<JsonRpcMessage>()

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("InMemoryTransport is already closed")
        started = true
        while (pendingBeforeStart.isNotEmpty()) {
            val msg = pendingBeforeStart.removeFirst()
            emitMessage(msg)
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("InMemoryTransport is closed")
        val target = peer ?: throw McpConnectionClosedError("InMemoryTransport peer disconnected")
        if (target.closed) throw McpConnectionClosedError("InMemoryTransport peer is closed")
        scope.launch {
            target.deliver(message)
        }
    }

    private fun deliver(message: JsonRpcMessage) {
        if (closed) return
        if (!started) {
            pendingBeforeStart.addLast(message)
        } else {
            emitMessage(message)
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        pendingBeforeStart.clear()
        emitClose()
        val p = peer
        peer = null
        if (p != null && !p.closed) {
            p.peer = null
            p.closed = true
            p.pendingBeforeStart.clear()
            p.emitClose()
        }
    }
}

public fun createInMemoryTransportPair(
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
): Pair<InMemoryTransport, InMemoryTransport> {
    val a = InMemoryTransport(scope)
    val b = InMemoryTransport(scope)
    a.peer = b
    b.peer = a
    return a to b
}
