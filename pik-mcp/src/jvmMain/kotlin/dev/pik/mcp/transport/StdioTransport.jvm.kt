package dev.pik.mcp.transport

import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    JvmStdioTransport(options)

public class JvmStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val startMutex = Mutex()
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

    public fun getStderrTail(): String = lineReader.getStderrTail()

    override suspend fun start() {
        startMutex.withLock {
            if (closed) throw McpConnectionClosedError("StdioTransport already closed")
            if (process != null) return@withLock
            withContext(Dispatchers.IO) {
                val pb = ProcessBuilder()
                if (!options.cwd.isNullOrBlank()) {
                    pb.directory(File(options.cwd))
                }
                val env = pb.environment()
                if (!options.inheritEnv) env.clear()
                env.putAll(options.env)

                val launchCmd = resolveJvmStdioLaunchCommand(options.command, options.args, options.cwd, env)
                pb.command(launchCmd)

                val proc = pb.start()
                if (closed) {
                    destroyJvmProcessTree(proc)
                    runCatching { proc.outputStream.close() }
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }
                process = proc
                stdinStream = proc.outputStream
                if (closed) {
                    val p = process
                    process = null
                    val out = stdinStream
                    stdinStream = null
                    runCatching { out?.close() }
                    if (p != null) destroyJvmProcessTree(p)
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }

                thread(start = true, isDaemon = true, name = "pik-mcp-stdout") {
                    try {
                        val reader = InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)
                        val buf = CharArray(8192)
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

                thread(start = true, isDaemon = true, name = "pik-mcp-stderr") {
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
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val bytes = (encodeJsonRpcMessageToString(message) + "\n").toByteArray(StandardCharsets.UTF_8)
        writeMutex.withLock {
            try {
                if (closed) throw McpConnectionClosedError("StdioTransport is closed")
                val out = stdinStream ?: throw McpConnectionClosedError("StdioTransport not started")
                withContext(Dispatchers.IO) {
                    out.write(bytes)
                    out.flush()
                }
            } finally {
                if (closed) {
                    val s = stdinStream
                    stdinStream = null
                    runCatching { s?.close() }
                }
            }
        }
    }

    override suspend fun close() {
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            closeActiveProcess()
            // Synchronize with any concurrent start() that may still be launching the child process.
            startMutex.withLock {
                if (process != null || stdinStream != null) {
                    closeActiveProcess()
                }
            }
        }
        emitClose()
    }

    private suspend fun closeActiveProcess() {
        val proc = process
        process = null
        if (proc == null && stdinStream == null) return
        // Only close stdin before destroying the child when no send() is currently blocked in
        // BufferedOutputStream.write(); calling synchronized BufferedOutputStream.close() while
        // write() holds its monitor on a full OS pipe would deadlock before proc.destroy() runs.
        var sentGracefulEof = false
        if (writeMutex.tryLock()) {
            try {
                val out = stdinStream
                stdinStream = null
                runCatching { out?.close() }
                sentGracefulEof = true
            } finally {
                writeMutex.unlock()
            }
        }
        if (proc != null && proc.isAlive) {
            val exitedGracefully = if (sentGracefulEof) {
                val grace = minOf(500L, options.closeTimeoutMs)
                proc.waitFor(grace, TimeUnit.MILLISECONDS)
            } else {
                false
            }
            if (!exitedGracefully) {
                destroyJvmProcessTree(proc)
            }
        }
        // Once the child process is dead, any blocked write() unblocks with EPIPE/broken pipe.
        writeMutex.withLock {
            val out = stdinStream
            stdinStream = null
            runCatching { out?.close() }
        }
    }

    private fun destroyJvmProcessTree(proc: Process) {
        runCatching { proc.toHandle().descendants().forEach { it.destroy() } }
        runCatching { proc.destroy() }
        if (!runCatching { proc.waitFor(options.closeTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            runCatching { proc.toHandle().descendants().forEach { it.destroyForcibly() } }
            runCatching { proc.destroyForcibly() }
            runCatching { proc.waitFor(500L, TimeUnit.MILLISECONDS) }
        }
    }
}

private val MCP_NPM_SHIM_JS_REGEX = Regex(""""%dp0%\\([^"]+\.(?:m?js|cjs))"""", RegexOption.IGNORE_CASE)

private fun isWindowsBatchFilePath(path: String): Boolean {
    val normalized = path.trimEnd('.', ' ')
    return normalized.endsWith(".cmd", ignoreCase = true) || normalized.endsWith(".bat", ignoreCase = true)
}

internal fun rejectUnsafeWindowsBatchArgs(command: String, args: List<String>) {
    for (arg in args) {
        for (ch in arg) {
            if (ch == '\r' || ch == '\n' || ch == '\u0000' ||
                ch == '&' || ch == '|' || ch == '<' || ch == '>' ||
                ch == '^' || ch == '%' || ch == '!' || ch == '"'
            ) {
                throw IllegalArgumentException(
                    "Refusing unsafe Windows batch argument containing cmd.exe metacharacter '${ch}' for command: $command",
                )
            }
        }
    }
}

private fun unwrapMcpWindowsNpmCmdShim(cmdFile: File, env: Map<String, String>): List<String>? {
    if (!cmdFile.isFile || cmdFile.length() > 16_384L) return null
    val content = runCatching { cmdFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
    if (!content.contains("node", ignoreCase = true)) return null
    val match = MCP_NPM_SHIM_JS_REGEX.find(content) ?: return null
    val relJs = match.groupValues[1].replace('\\', File.separatorChar)
    val parent = cmdFile.parentFile ?: return null
    val scriptFile = File(parent, relJs)
    if (!scriptFile.isFile) return null
    val siblingNode = File(parent, "node.exe")
    val nodeExe = when {
        siblingNode.isFile -> siblingNode.absolutePath
        else -> resolveJvmStdioCommand("node", parent.absolutePath, env).takeIf { File(it).isFile } ?: return null
    }
    if (isWindowsBatchFilePath(nodeExe)) return null
    return listOf(nodeExe, scriptFile.absolutePath)
}

internal fun resolveJvmStdioLaunchCommand(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
): List<String> {
    val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val resolved = resolveJvmStdioCommand(command, cwd, env)
    val prefix = if (isWin && isWindowsBatchFilePath(resolved)) {
        unwrapMcpWindowsNpmCmdShim(File(resolved), env) ?: listOf(resolved)
    } else {
        listOf(resolved)
    }
    if (isWin && prefix.isNotEmpty() && isWindowsBatchFilePath(prefix[0])) {
        rejectUnsafeWindowsBatchArgs(prefix[0], prefix + args)
    }
    return if (args.isEmpty()) prefix else prefix + args
}

internal fun resolveJvmStdioCommand(
    command: String,
    cwd: String?,
    env: Map<String, String>,
): String {
    val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    if (!isWin || command.isBlank()) return command

    val pathExtRaw = env.entries.firstOrNull { it.key.equals("PATHEXT", ignoreCase = true) }?.value
        ?: System.getenv("PATHEXT")
        ?: ".EXE;.CMD;.BAT;.COM"
    val exts = pathExtRaw.split(';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { if (it.startsWith('.')) it else ".$it" }
        .ifEmpty { listOf(".exe", ".cmd", ".bat", ".com") }

    val hasDirSep = '/' in command || '\\' in command
    val hasExt = command.substringAfterLast('/').substringAfterLast('\\').contains('.')

    fun probeBase(base: File): String? {
        if (hasExt && base.isFile) return base.absolutePath
        for (ext in exts) {
            val cand = File(base.path + ext)
            if (cand.isFile) return cand.absolutePath
        }
        if (!hasExt && base.isFile) return base.absolutePath
        return null
    }

    if (hasDirSep) {
        val f = File(command).let { if (it.isAbsolute || cwd.isNullOrBlank()) it else File(cwd, command) }
        return probeBase(f) ?: command
    }

    val pathVal = env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value
        ?: System.getenv("PATH")
        ?: return command
    for (rawDir in pathVal.split(File.pathSeparatorChar)) {
        val dir = rawDir.trim().trim('"')
        if (dir.isEmpty()) continue
        val hit = probeBase(File(dir, command))
        if (hit != null) return hit
    }
    return command
}
