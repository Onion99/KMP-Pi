package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.McpError
import dev.pi.mcp.protocol.JsonRpcErrorCodes
import dev.pi.mcp.protocol.parseJsonRpcMessage
import dev.pi.mcp.protocol.utf8ByteLength
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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
    private val messageListeners = LinkedHashSet<(JsonRpcMessage) -> Unit>()
    private val errorListeners = LinkedHashSet<(Throwable) -> Unit>()
    private val closeListeners = LinkedHashSet<() -> Unit>()
    private var closedEmitted: Boolean = false

    override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit {
        messageListeners.add(listener)
        return { messageListeners.remove(listener) }
    }

    override fun onError(listener: (Throwable) -> Unit): () -> Unit {
        errorListeners.add(listener)
        return { errorListeners.remove(listener) }
    }

    override fun onClose(listener: () -> Unit): () -> Unit {
        closeListeners.add(listener)
        return { closeListeners.remove(listener) }
    }

    protected fun emitMessage(message: JsonRpcMessage) {
        for (l in messageListeners.toList()) l(message)
    }

    protected fun emitError(error: Throwable) {
        for (l in errorListeners.toList()) l(error)
    }

    protected fun emitClose() {
        if (closedEmitted) return
        closedEmitted = true
        for (l in closeListeners.toList()) l()
    }
}

/**
 * Newline-delimited JSON-RPC line reader for stdout pipes with bounded line length and stderr tail.
 * Mirrors TS `@earendil-works/pi-mcp` `transports/lines.ts`.
 */
public class JsonRpcLineReader(
    private val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    private val maxStderrBytes: Int = DEFAULT_MAX_STDERR_BYTES,
    private val onMessage: (JsonRpcMessage) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val stdoutBuffer = StringBuilder()
    private var stdoutBufferBytes = 0
    private var droppingOversizedLine = false
    private val stderrTail = StringBuilder()

    public fun feedStdout(chunk: String) {
        var i = 0
        while (i < chunk.length) {
            val nl = chunk.indexOf('\n', i)
            if (nl < 0) {
                appendPending(chunk.substring(i))
                break
            }
            val piece = chunk.substring(i, nl)
            if (droppingOversizedLine) {
                droppingOversizedLine = false
                stdoutBuffer.clear()
                stdoutBufferBytes = 0
            } else {
                appendPending(piece)
                if (!droppingOversizedLine) {
                    val line = stdoutBuffer.toString().trimEnd('\r')
                    stdoutBuffer.clear()
                    stdoutBufferBytes = 0
                    if (line.isNotBlank()) {
                        try {
                            onMessage(parseJsonRpcMessage(line))
                        } catch (t: Throwable) {
                            onError(t)
                        }
                    }
                } else {
                    droppingOversizedLine = false
                    stdoutBuffer.clear()
                    stdoutBufferBytes = 0
                }
            }
            i = nl + 1
        }
    }

    public fun feedStderr(chunk: String) {
        if (chunk.isEmpty() || maxStderrBytes <= 0) return
        if (chunk.length >= maxStderrBytes) {
            stderrTail.clear()
            stderrTail.append(chunk, chunk.length - maxStderrBytes, chunk.length)
            return
        }
        stderrTail.append(chunk)
        val compactThreshold = maxStderrBytes.coerceAtMost(Int.MAX_VALUE / 2) * 2
        if (stderrTail.length >= compactThreshold) {
            stderrTail.deleteRange(0, stderrTail.length - maxStderrBytes)
        }
    }

    public fun end() {
        val trailing = stdoutBuffer.toString().trim()
        stdoutBuffer.clear()
        stdoutBufferBytes = 0
        if (trailing.isNotEmpty() && !droppingOversizedLine) {
            onError(McpError(JsonRpcErrorCodes.PARSE_ERROR, "Incomplete trailing JSON-RPC message on stdout"))
        }
        droppingOversizedLine = false
    }

    public fun getStderrTail(): String =
        if (stderrTail.length <= maxStderrBytes) {
            stderrTail.toString()
        } else {
            stderrTail.substring(stderrTail.length - maxStderrBytes)
        }

    private fun appendPending(segment: String) {
        if (droppingOversizedLine) return
        val byteLen = utf8ByteLength(segment)
        if (stdoutBufferBytes + byteLen > maxMessageBytes) {
            droppingOversizedLine = true
            stdoutBuffer.clear()
            stdoutBufferBytes = 0
            onError(McpError(JsonRpcErrorCodes.INVALID_REQUEST, "MCP message exceeds max size of $maxMessageBytes bytes"))
            return
        }
        stdoutBuffer.append(segment)
        stdoutBufferBytes += byteLen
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
