package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    JvmStdioTransport(options)

public class JvmStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val writeMutex = Mutex()
    private val lineReader = JsonRpcLineReader(
        maxMessageBytes = options.maxMessageBytes,
        maxStderrBytes = options.maxStderrBytes,
        onMessage = ::emitMessage,
        onError = ::emitError,
    )
    @Volatile
    private var process: Process? = null
    @Volatile
    private var stdinWriter: BufferedWriter? = null
    @Volatile
    private var closed = false

    public fun getStderrTail(): String = lineReader.getStderrTail()

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (process != null) return
        withContext(Dispatchers.IO) {
            val pb = ProcessBuilder(listOf(options.command) + options.args)
            if (!options.cwd.isNullOrBlank()) {
                pb.directory(File(options.cwd))
            }
            val env = pb.environment()
            if (!options.inheritEnv) env.clear()
            env.putAll(options.env)

            val proc = pb.start()
            process = proc
            stdinWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))

            thread(start = true, isDaemon = true, name = "pi-mcp-stdout") {
                try {
                    val reader = InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        lineReader.feedStdout(String(buf, 0, n))
                    }
                    lineReader.end()
                } catch (t: Throwable) {
                    if (!closed) emitError(t)
                } finally {
                    closed = true
                    emitClose()
                }
            }

            thread(start = true, isDaemon = true, name = "pi-mcp-stderr") {
                runCatching {
                    val reader = InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        lineReader.feedStderr(String(buf, 0, n))
                    }
                }
            }
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val writer = stdinWriter ?: throw McpConnectionClosedError("StdioTransport not started")
        val line = encodeJsonRpcMessageToString(message) + "\n"
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                writer.write(line)
                writer.flush()
            }
        }
    }

    override suspend fun close() {
        if (closed && process == null) return
        closed = true
        val proc = process
        process = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { stdinWriter?.close() }
            stdinWriter = null
            if (proc != null && proc.isAlive) {
                val grace = minOf(500L, options.closeTimeoutMs)
                if (!proc.waitFor(grace, TimeUnit.MILLISECONDS)) {
                    runCatching { proc.toHandle().descendants().forEach { it.destroy() } }
                    proc.destroy()
                    if (!proc.waitFor(options.closeTimeoutMs, TimeUnit.MILLISECONDS)) {
                        runCatching { proc.toHandle().descendants().forEach { it.destroyForcibly() } }
                        proc.destroyForcibly()
                    }
                }
            }
        }
        emitClose()
    }
}
