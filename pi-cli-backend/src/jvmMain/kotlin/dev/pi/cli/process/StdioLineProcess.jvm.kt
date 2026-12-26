package dev.pi.cli.process

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun isCliProcessSupported(): Boolean = true

public actual fun resolveCliExecutable(command: String, cwd: String?): String? =
    resolveJvmExecutable(command, cwd, System.getenv())

public actual suspend fun spawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess =
    withContext(Dispatchers.IO) {
        JvmStdioLineProcess.start(options)
    }

public actual suspend fun runCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = withContext(Dispatchers.IO) {
    val pb = ProcessBuilder()
    if (!cwd.isNullOrBlank()) {
        pb.directory(File(cwd))
    }
    applyEnvToProcessBuilder(pb.environment(), inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val effectiveCmd = resolveLaunchCommand(command, args, cwd, pb.environment())
    pb.command(effectiveCmd)

    val proc = pb.start()
    runCatching { proc.outputStream.close() }

    val stdoutBuf = StringBuilder(4096)
    val stderrBuf = StringBuilder(1024)
    val maxCapture = 2 * 1024 * 1024

    val tOut = thread(start = true, isDaemon = true, name = "pi-cli-cap-out") {
        runCatching {
            InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (stdoutBuf.length < maxCapture) {
                        val take = minOf(n, maxCapture - stdoutBuf.length)
                        stdoutBuf.append(buf, 0, take)
                    }
                }
            }
        }
    }
    val tErr = thread(start = true, isDaemon = true, name = "pi-cli-cap-err") {
        runCatching {
            InputStreamReader(proc.errorStream, StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (stderrBuf.length < maxCapture) {
                        val take = minOf(n, maxCapture - stderrBuf.length)
                        stderrBuf.append(buf, 0, take)
                    }
                }
            }
        }
    }

    val finished = proc.waitFor(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
    if (!finished) {
        destroyProcessTree(proc, destroyGraceMs = 500L)
        runCatching { tOut.join(500L) }
        runCatching { tErr.join(500L) }
        return@withContext CommandCaptureResult(
            exitCode = -1,
            stdout = stdoutBuf.toString(),
            stderr = stderrBuf.toString(),
            timedOut = true,
        )
    }
    runCatching { tOut.join(2_000L) }
    runCatching { tErr.join(2_000L) }
    CommandCaptureResult(
        exitCode = proc.exitValue(),
        stdout = stdoutBuf.toString(),
        stderr = stderrBuf.toString(),
        timedOut = false,
    )
}

public actual fun runCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int {
    val pb = ProcessBuilder()
    if (!cwd.isNullOrBlank()) {
        pb.directory(File(cwd))
    }
    applyEnvToProcessBuilder(pb.environment(), inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    pb.command(resolveLaunchCommand(command, args, cwd, pb.environment()))
    pb.inheritIO()
    val proc = pb.start()
    return proc.waitFor()
}

private val debugLogLock = Any()

public actual fun appendDebugLogLine(path: String, line: String) {
    synchronized(debugLogLock) {
        runCatching {
            val file = File(path)
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { fos ->
                fos.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                fos.flush()
            }
        }
    }
}

public actual fun createPrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    val isWin = isJvmWindows()
    val path = if (!isWin) {
        runCatching {
            val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createTempFile(prefix, suffix, attrs)
        }.getOrElse { Files.createTempFile(prefix, suffix) }
    } else {
        Files.createTempFile(prefix, suffix)
    }
    Files.write(path, bytes)
    return path.toAbsolutePath().toString()
}

public actual fun deleteTempFileQuietly(path: String) {
    runCatching { File(path).delete() }
}

private class JvmStdioLineProcess private constructor(
    private val process: Process,
    private val options: LineProcessOptions,
    private val linesChannel: Channel<String>,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
) : StdioLineProcess {
    private val writeMutex = Mutex()
    @Volatile
    private var stdinStream: OutputStream? = process.outputStream
    @Volatile
    private var closed = false

    override val isAlive: Boolean
        get() = !closed && process.isAlive

    override suspend fun readLine(): String? {
        val result = linesChannel.receiveCatching()
        return result.getOrNull()
    }

    override suspend fun writeLine(line: String) {
        if (closed) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        options.debugLogSink?.invoke("->", line)
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        writeMutex.withLock {
            if (closed) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
            val out = stdinStream ?: throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
            withContext(Dispatchers.IO) {
                try {
                    out.write(bytes)
                    out.flush()
                } catch (t: Throwable) {
                    val code = if (!process.isAlive) runCatching { process.exitValue() }.getOrNull() else null
                    throw CliProcessExitedException(code, reader.stderrTail(), "Failed writing CLI stdin: ${t.message}")
                }
            }
        }
    }

    override fun closeStdin() {
        val out = stdinStream
        stdinStream = null
        runCatching { out?.close() }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !process.isAlive) return
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            closeStdin()
            if (process.isAlive) {
                val eofGrace = graceMs.coerceAtLeast(50L)
                if (!process.waitFor(eofGrace, TimeUnit.MILLISECONDS)) {
                    destroyProcessTree(process, destroyGraceMs = destroyGraceMs.coerceAtLeast(100L))
                }
            }
            val code = runCatching { process.exitValue() }.getOrDefault(-1)
            exitCode.complete(code)
            linesChannel.close()
        }
    }

    companion object {
        fun start(options: LineProcessOptions): JvmStdioLineProcess {
            val pb = ProcessBuilder()
            if (!options.cwd.isNullOrBlank()) {
                pb.directory(File(options.cwd))
            }
            applyEnvToProcessBuilder(
                envMap = pb.environment(),
                inheritEnv = options.inheritEnv,
                removeEnvKeys = options.removeEnvKeys,
                overrides = options.env,
            )
            val launchCmd = resolveLaunchCommand(options.command, options.args, options.cwd, pb.environment())
            pb.command(launchCmd)

            val proc = pb.start()
            val channel = Channel<String>(capacity = Channel.UNLIMITED)
            val exitDeferred = CompletableDeferred<Int>()
            val reader = NdjsonLineReader(
                maxLineChars = (options.maxLineBytes / 2).coerceAtLeast(65_536),
                maxStderrChars = options.maxStderrBytes.coerceAtLeast(1_024),
                onLine = { line ->
                    options.debugLogSink?.invoke("<-", line)
                    channel.trySend(line)
                },
            )
            val instance = JvmStdioLineProcess(proc, options, channel, reader, exitDeferred)

            thread(start = true, isDaemon = true, name = "pi-cli-stdout") {
                try {
                    InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { r ->
                        val buf = CharArray(8192)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            reader.feedStdout(String(buf, 0, n))
                        }
                        reader.finishStdout()
                    }
                } catch (_: Throwable) {
                    // Process closed or stream interrupted
                } finally {
                    val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                    exitDeferred.complete(code)
                    channel.close()
                }
            }

            thread(start = true, isDaemon = true, name = "pi-cli-stderr") {
                runCatching {
                    InputStreamReader(proc.errorStream, StandardCharsets.UTF_8).use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            reader.feedStderr(String(buf, 0, n))
                        }
                    }
                }
            }

            return instance
        }
    }
}

private fun isJvmWindows(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")

private fun applyEnvToProcessBuilder(
    envMap: MutableMap<String, String>,
    inheritEnv: Boolean,
    removeEnvKeys: Set<String>,
    overrides: Map<String, String>,
) {
    if (!inheritEnv) {
        envMap.clear()
    } else if (removeEnvKeys.isNotEmpty()) {
        val toRemove = envMap.keys.filter { existing ->
            removeEnvKeys.any { rem -> existing.equals(rem, ignoreCase = true) }
        }
        for (k in toRemove) {
            envMap.remove(k)
        }
    }
    for ((k, v) in overrides) {
        val existingKey = envMap.keys.firstOrNull { it.equals(k, ignoreCase = true) }
        if (existingKey != null && existingKey != k) {
            envMap.remove(existingKey)
        }
        envMap[k] = v
    }
}

private fun destroyProcessTree(process: Process, destroyGraceMs: Long) {
    runCatching {
        process.toHandle().descendants().forEach { child ->
            runCatching { child.destroy() }
        }
    }
    runCatching { process.destroy() }
    if (!process.waitFor(destroyGraceMs, TimeUnit.MILLISECONDS)) {
        runCatching {
            process.toHandle().descendants().forEach { child ->
                runCatching { child.destroyForcibly() }
            }
        }
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(500L, TimeUnit.MILLISECONDS) }
    }
}

internal fun resolveLaunchCommand(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
): List<String> {
    val resolved = resolveJvmExecutable(command, cwd, env) ?: command
    if (isJvmWindows() && (resolved.endsWith(".cmd", ignoreCase = true) || resolved.endsWith(".bat", ignoreCase = true))) {
        val unwrapped = unwrapWindowsNpmCmdShim(File(resolved), env)
        if (unwrapped != null) {
            return unwrapped + args
        }
    }
    return listOf(resolved) + args
}

private val NPM_SHIM_JS_REGEX = Regex(""""%dp0%\\([^"]+\.(?:m?js|cjs))"""", RegexOption.IGNORE_CASE)

/**
 * Unwraps standard npm `.cmd` shims (e.g. `codex.cmd`, `claude.cmd`) to invoke `node.exe <script.js>`
 * directly, avoiding `cmd.exe` argument mangling, Ctrl-C/signal swallowing, and orphan child processes.
 */
internal fun unwrapWindowsNpmCmdShim(cmdFile: File, env: Map<String, String>): List<String>? {
    if (!cmdFile.isFile || cmdFile.length() > 16_384L) return null
    val content = runCatching { cmdFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
    if (!content.contains("node", ignoreCase = true)) return null
    val match = NPM_SHIM_JS_REGEX.find(content) ?: return null
    val relJs = match.groupValues[1].replace('\\', File.separatorChar)
    val parent = cmdFile.parentFile ?: return null
    val scriptFile = File(parent, relJs)
    if (!scriptFile.isFile) return null

    val siblingNode = File(parent, "node.exe")
    val nodeExe = when {
        siblingNode.isFile -> siblingNode.absolutePath
        else -> resolveJvmExecutable("node", parent.absolutePath, env) ?: return null
    }
    return listOf(nodeExe, scriptFile.absolutePath)
}

internal fun resolveJvmExecutable(
    command: String,
    cwd: String?,
    env: Map<String, String>,
): String? {
    if (command.isBlank()) return null
    val isWin = isJvmWindows()
    val exts = if (isWin) {
        val pathExtRaw = env.entries.firstOrNull { it.key.equals("PATHEXT", ignoreCase = true) }?.value
            ?: System.getenv("PATHEXT")
            ?: ".EXE;.CMD;.BAT;.COM"
        pathExtRaw.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith('.')) it else ".$it" }
            .ifEmpty { listOf(".exe", ".cmd", ".bat", ".com") }
    } else {
        emptyList()
    }

    val hasDirSep = '/' in command || '\\' in command
    val hasExt = command.substringAfterLast('/').substringAfterLast('\\').contains('.')

    fun probeBase(base: File): String? {
        if (isWin) {
            if (hasExt && base.isFile) return base.absolutePath
            for (ext in exts) {
                val cand = File(base.path + ext)
                if (cand.isFile) return cand.absolutePath
            }
            if (!hasExt && base.isFile) return base.absolutePath
            return null
        } else {
            return if (base.isFile && base.canExecute()) base.absolutePath else null
        }
    }

    if (hasDirSep) {
        val f = File(command).let { if (it.isAbsolute || cwd.isNullOrBlank()) it else File(cwd, command) }
        return probeBase(f)
    }

    val pathVal = env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value
        ?: System.getenv("PATH")
        ?: return null
    for (rawDir in pathVal.split(File.pathSeparatorChar)) {
        val dir = rawDir.trim().trim('"')
        if (dir.isEmpty()) continue
        val hit = probeBase(File(dir, command))
        if (hit != null) return hit
    }
    return null
}
