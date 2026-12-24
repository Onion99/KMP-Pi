package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    AndroidStdioTransport(options)

public class AndroidStdioTransport(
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
    private var stdinStream: OutputStream? = null
    @Volatile
    private var closed = false

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (process != null) return
        withContext(Dispatchers.IO) {
            val pb = ProcessBuilder(listOf(options.command) + options.args)
            if (!options.cwd.isNullOrBlank()) pb.directory(File(options.cwd))
            val env = pb.environment()
            if (!options.inheritEnv) env.clear()
            env.putAll(options.env)

            val proc = pb.start()
            process = proc
            stdinStream = proc.outputStream

            thread(start = true, isDaemon = true, name = "pi-mcp-android-stdout") {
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

            thread(start = true, isDaemon = true, name = "pi-mcp-android-stderr") {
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
        val payload = (encodeJsonRpcMessageToString(message) + "\n").toByteArray(StandardCharsets.UTF_8)
        writeMutex.withLock {
            if (closed) throw McpConnectionClosedError("StdioTransport is closed")
            val stream = stdinStream ?: throw McpConnectionClosedError("StdioTransport not started")
            withContext(Dispatchers.IO) {
                stream.write(payload)
                stream.flush()
            }
        }
    }

    override suspend fun close() {
        if (closed && process == null) return
        closed = true
        val proc = process
        process = null
        val out = stdinStream
        stdinStream = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { out?.close() }
            if (proc != null && isProcessAliveCompat(proc)) {
                proc.destroy()
                if (!waitForProcessExitCompat(proc, options.closeTimeoutMs)) {
                    destroyForciblyCompat(proc)
                }
            }
        }
        emitClose()
    }

    private fun isProcessAliveCompat(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun waitForProcessExitCompat(proc: Process, timeoutMs: Long): Boolean {
        if (!isProcessAliveCompat(proc)) return true
        if (timeoutMs <= 0L) return false
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (isProcessAliveCompat(proc)) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return false
            try {
                Thread.sleep(minOf(20L, remainingMs))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isProcessAliveCompat(proc)
            }
        }
        return true
    }

    private fun destroyForciblyCompat(proc: Process) {
        val invoked = runCatching {
            val method = Process::class.java.getMethod("destroyForcibly")
            method.invoke(proc)
            true
        }.getOrDefault(false)
        if (!invoked) {
            runCatching { proc.destroy() }
        }
    }
}
