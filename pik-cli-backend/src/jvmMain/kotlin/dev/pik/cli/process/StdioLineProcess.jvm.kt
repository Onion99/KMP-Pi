package dev.pik.cli.process

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun isCliProcessSupported(): Boolean = true

public actual fun resolveCliExecutable(command: String, cwd: String?): String? =
    resolveJvmExecutableCached(command, cwd, System.getenv())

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

    val tOut = thread(start = true, isDaemon = true, name = "pik-cli-cap-out") {
        runCatching {
            InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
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
    val tErr = thread(start = true, isDaemon = true, name = "pik-cli-cap-err") {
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

// =================================================================================================
// Axis 2: Buffered async batch debug log writer (eliminates per-frame open/write/flush/close syscalls)
// =================================================================================================

private object AsyncDebugLogManager {
    private sealed interface LogMsg {
        data class Line(val text: String) : LogMsg
        data class FlushAndClose(val latch: CountDownLatch) : LogMsg
    }

    private class WriterWorker(private val file: File) {
        private val queue = ArrayBlockingQueue<LogMsg>(16_384)
        private val stateLock = Any()
        @Volatile
        private var closed = false
        private val workerThread: Thread = thread(start = true, isDaemon = true, name = "pik-cli-dbg-log") {
            runLoop()
        }

        fun enqueue(line: String): Boolean {
            if (closed) return false
            val msg = LogMsg.Line(line)
            synchronized(stateLock) {
                if (closed) return false
                if (queue.offer(msg)) return true
            }
            while (!closed) {
                val offered = runCatching { queue.offer(msg, 20L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                if (offered) return true
            }
            return false
        }

        fun flushAndClose() {
            val latch = CountDownLatch(1)
            val sentinel = LogMsg.FlushAndClose(latch)
            var queued = false
            synchronized(stateLock) {
                if (closed) return
                closed = true
                queued = queue.offer(sentinel)
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_000L)
            while (!queued && workerThread.isAlive && System.nanoTime() < deadlineNs) {
                queued = runCatching { queue.offer(sentinel, 20L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            }
            if (queued) {
                runCatching { latch.await(3_000L, TimeUnit.MILLISECONDS) }
            }
            runCatching { workerThread.join(1_000L) }
        }

        private fun runLoop() {
            var bos: BufferedOutputStream? = null
            val batch = ArrayList<LogMsg>(512)
            var dirty = false
            try {
                while (true) {
                    val first = if (dirty) {
                        queue.poll(200L, TimeUnit.MILLISECONDS)
                    } else {
                        queue.poll(2_000L, TimeUnit.MILLISECONDS)
                    }
                    if (first == null) {
                        if (dirty) {
                            runCatching { bos?.flush() }
                            dirty = false
                        }
                        if (closed && queue.isEmpty()) break
                        continue
                    }
                    batch.clear()
                    batch.add(first)
                    queue.drainTo(batch, 511)

                    var stopLatch: CountDownLatch? = null
                    for (m in batch) {
                        when (m) {
                            is LogMsg.Line -> {
                                if (bos == null) {
                                    runCatching {
                                        file.parentFile?.mkdirs()
                                        bos = BufferedOutputStream(FileOutputStream(file, true), 65_536)
                                    }
                                }
                                bos?.let { out ->
                                    runCatching {
                                        out.write(m.text.toByteArray(StandardCharsets.UTF_8))
                                        out.write('\n'.code)
                                        dirty = true
                                    }
                                }
                            }
                            is LogMsg.FlushAndClose -> {
                                stopLatch = m.latch
                            }
                        }
                    }
                    if (stopLatch != null) {
                        runCatching { bos?.flush() }
                        runCatching { bos?.close() }
                        bos = null
                        dirty = false
                        stopLatch.countDown()
                        break
                    }
                }
            } finally {
                runCatching { bos?.flush() }
                runCatching { bos?.close() }
            }
        }
    }

    private val writers = ConcurrentHashMap<String, WriterWorker>()
    private val canonicalPathCache = ConcurrentHashMap<String, String>()
    private val hookRegistered = AtomicBoolean(false)

    private fun ensureShutdownHook() {
        if (hookRegistered.compareAndSet(false, true)) {
            runCatching {
                Runtime.getRuntime().addShutdownHook(
                    Thread({ flushAndCloseAll() }, "pik-cli-dbg-log-flush"),
                )
            }
        }
    }

    private fun canonicalPathKey(path: String): String {
        canonicalPathCache[path]?.let { return it }
        val resolved = runCatching { File(path).canonicalFile.path }.getOrElse { File(path).absolutePath }
        if (canonicalPathCache.size > 2048) canonicalPathCache.clear()
        canonicalPathCache[path] = resolved
        return resolved
    }

    fun append(path: String, line: String) {
        ensureShutdownHook()
        val normKey = canonicalPathKey(path)
        var worker = writers.computeIfAbsent(normKey) { WriterWorker(File(it)) }
        if (!worker.enqueue(line)) {
            writers.remove(normKey, worker)
            worker = writers.computeIfAbsent(normKey) { WriterWorker(File(it)) }
            worker.enqueue(line)
        }
    }

    fun close(path: String) {
        val normKey = canonicalPathCache.remove(path)
            ?: runCatching { File(path).canonicalFile.path }.getOrElse { File(path).absolutePath }
        val worker = writers.remove(normKey) ?: return
        worker.flushAndClose()
    }

    fun flushAndCloseAll() {
        canonicalPathCache.clear()
        val snapshot = writers.entries.toList()
        for ((key, worker) in snapshot) {
            writers.remove(key, worker)
            worker.flushAndClose()
        }
    }
}

public actual fun appendDebugLogLine(path: String, line: String) {
    AsyncDebugLogManager.append(path, line)
}

public actual fun flushCliDebugLogs() {
    AsyncDebugLogManager.flushAndCloseAll()
}

public actual fun closeCliDebugLog(path: String) {
    AsyncDebugLogManager.close(path)
}

// =================================================================================================
// Axis 1: File & auth metadata fingerprinting (never reads credential bytes) + discovery cache I/O
// =================================================================================================

private fun readRegularFileStamp(file: File): Pair<Long, Long>? = try {
    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    if (!attrs.isRegularFile) null else attrs.lastModifiedTime().toMillis() to attrs.size()
} catch (_: Throwable) {
    null
}

public actual fun cliFileFingerprint(path: String): String? {
    val (mtime, size) = readRegularFileStamp(File(path)) ?: return null
    return "$mtime|$size"
}

private fun fnv1a64(text: String): Long {
    var h = -3750763034362895579L // 0xcbf29ce484222325
    for (i in 0 until text.length) {
        h = h xor text[i].code.toLong()
        h *= 1099511628211L // 0x100000001b3
    }
    return h
}

public actual fun cliPathEnvFingerprint(): String {
    val env = System.getenv()
    val pathVal = envLookupIgnoreCase(env, "PATH").orEmpty()
    val extVal = if (isJvmWindows()) envLookupIgnoreCase(env, "PATHEXT").orEmpty() else ""
    return "${fnv1a64(pathVal)}:${fnv1a64(extVal)}"
}

public actual fun cliCurrentWorkingDir(): String {
    val raw = System.getProperty("user.dir")?.takeIf { it.isNotBlank() }
    val dir = if (raw != null) File(raw) else File(".")
    return runCatching { dir.absoluteFile.normalize().path }.getOrDefault(dir.absolutePath)
}

public actual fun cliAuthMetadataFingerprint(providerId: String): String {
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return ""
    val paths = when (providerId.lowercase()) {
        "codex-cli" -> listOf(
            File(home, ".codex/auth.json"),
            File(home, ".codex/config.toml"),
        )
        "claude-cli" -> listOf(
            File(home, ".claude/.credentials.json"),
            File(home, ".claude.json"),
        )
        "agy-cli" -> listOf(
            File(home, ".gemini/antigravity-cli/oauth_creds.json"),
            File(home, ".gemini/oauth_creds.json"),
            File(home, ".gemini/antigravity-cli/settings.json"),
        )
        else -> emptyList()
    }
    if (paths.isEmpty()) return ""
    return paths.joinToString(";") { f ->
        val stamp = readRegularFileStamp(f)
        if (stamp != null) "${f.name}:${stamp.first}:${stamp.second}" else "${f.name}:0"
    }
}

public actual fun cliDefaultDiscoveryCachePath(): String? {
    val overrideDir = System.getenv("PIK_CODING_AGENT_DIR")?.trim()?.takeIf { it.isNotEmpty() }
    val baseDir = if (overrideDir != null) {
        File(overrideDir)
    } else {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
        File(home, ".pik/agent")
    }
    return File(baseDir, "cli-discovery-cache.json").absolutePath
}

public actual fun readCliCacheText(path: String): String? = runCatching {
    val f = File(path)
    if (f.isFile && f.length() <= 4L * 1024L * 1024L) {
        f.readText(StandardCharsets.UTF_8)
    } else {
        null
    }
}.getOrNull()

public actual fun writeCliCacheText(path: String, text: String) {
    runCatching {
        val target = File(path)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${Thread.currentThread().threadId()}.${System.nanoTime()}.tmp")
        tmp.writeText(text, StandardCharsets.UTF_8)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Throwable) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                tmp.delete()
                target.writeText(text, StandardCharsets.UTF_8)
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

// =================================================================================================
// Axis 4: Bounded backpressure stdio process, zero-intermediate-String CharArray framing, buffered stdin
// =================================================================================================

private class JvmStdioLineProcess private constructor(
    private val process: Process,
    private val options: LineProcessOptions,
    private val linesChannel: Channel<String>,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
) : StdioLineProcess {
    private val writeMutex = Mutex()
    @Volatile
    private var stdinStream: BufferedOutputStream? = BufferedOutputStream(process.outputStream, 16_384)
    @Volatile
    private var activeDebugLogSink: ((String, String) -> Unit)? = options.debugLogSink
    @Volatile
    private var overflowError: CliLineOverflowException? = null
    @Volatile
    private var closed = false

    override val isAlive: Boolean
        get() = !closed && overflowError == null && process.isAlive

    override fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {
        activeDebugLogSink = sink
    }

    internal fun logWire(direction: String, line: String) {
        activeDebugLogSink?.invoke(direction, line)
    }

    internal fun onLineOverflow(err: CliLineOverflowException) {
        if (overflowError == null) {
            overflowError = err
        }
        linesChannel.close(err)
    }

    override suspend fun readLine(): String? {
        val result = linesChannel.receiveCatching()
        result.exceptionOrNull()?.let { throw it }
        val line = result.getOrNull()
        if (line == null) {
            overflowError?.let { throw it }
        }
        return line
    }

    override suspend fun writeLine(line: String) {
        if (closed) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        activeDebugLogSink?.invoke("->", line)
        val bytes = line.toByteArray(StandardCharsets.UTF_8)
        writeMutex.withLock {
            try {
                if (closed) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
                val out = stdinStream ?: throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
                withContext(Dispatchers.IO) {
                    try {
                        out.write(bytes)
                        out.write('\n'.code)
                        out.flush()
                    } catch (t: Throwable) {
                        val code = if (!process.isAlive) runCatching { process.exitValue() }.getOrNull() else null
                        throw CliProcessExitedException(code, reader.stderrTail(), "Failed writing CLI stdin: ${t.message}")
                    }
                }
            } finally {
                if (closed) {
                    closeStdin()
                }
            }
        }
    }

    private fun closeStdinUnlocked() {
        val out = stdinStream
        stdinStream = null
        runCatching { out?.close() }
    }

    override fun closeStdin() {
        if (writeMutex.tryLock()) {
            try {
                closeStdinUnlocked()
            } finally {
                writeMutex.unlock()
            }
        }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !process.isAlive) return
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            // Only close stdin before destroying the process when no writeLine() is currently blocked
            // inside BufferedOutputStream.write()/flush() on a full OS pipe; otherwise close() -> flush()
            // would deadlock on the stream lock before destroyProcessTree() can break the pipe.
            var sentGracefulEof = false
            if (writeMutex.tryLock()) {
                try {
                    closeStdinUnlocked()
                    sentGracefulEof = true
                } finally {
                    writeMutex.unlock()
                }
            }
            // Close channel early so any backpressured stdout reader thread unblocks immediately on teardown.
            linesChannel.close()
            if (process.isAlive) {
                val exitedGracefully = if (sentGracefulEof) {
                    val eofGrace = graceMs.coerceAtLeast(50L)
                    process.waitFor(eofGrace, TimeUnit.MILLISECONDS)
                } else {
                    false
                }
                if (!exitedGracefully) {
                    destroyProcessTree(process, destroyGraceMs = destroyGraceMs.coerceAtLeast(100L))
                }
            }
            // Process is now dead so any blocked pipe write has unblocked with EPIPE/broken pipe.
            writeMutex.withLock {
                closeStdin()
            }
            val code = runCatching { process.exitValue() }.getOrDefault(-1)
            exitCode.complete(code)
        }
    }

    companion object {
        private const val BOUNDED_LINE_QUEUE_CAPACITY = 512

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
            val channel = Channel<String>(capacity = BOUNDED_LINE_QUEUE_CAPACITY)
            val exitDeferred = CompletableDeferred<Int>()
            val maxLineChars = (options.maxLineBytes / 2).coerceAtLeast(65_536)
            var holder: JvmStdioLineProcess? = null
            val reader = NdjsonLineReader(
                maxLineChars = maxLineChars,
                maxStderrChars = options.maxStderrBytes.coerceAtLeast(1_024),
                onLine = { line ->
                    holder?.logWire("<-", line)
                    val sent = channel.trySend(line)
                    if (!sent.isSuccess && !sent.isClosed) {
                        runCatching { runBlocking { channel.send(line) } }
                    }
                },
                onOverflowLine = { dropped ->
                    val err = CliLineOverflowException(maxLineChars, dropped)
                    holder?.onLineOverflow(err) ?: channel.close(err)
                },
            )
            val instance = JvmStdioLineProcess(proc, options, channel, reader, exitDeferred)
            holder = instance

            thread(start = true, isDaemon = true, name = "pik-cli-stdout") {
                try {
                    InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { r ->
                        val buf = CharArray(32_768)
                        while (instance.overflowError == null) {
                            val n = r.read(buf)
                            if (n < 0) break
                            reader.feedStdout(buf, 0, n)
                        }
                        if (instance.overflowError == null) {
                            reader.finishStdout()
                        }
                    }
                } catch (_: Throwable) {
                    // Process closed or stream interrupted
                } finally {
                    val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                    exitDeferred.complete(code)
                    channel.close()
                }
            }

            thread(start = true, isDaemon = true, name = "pik-cli-stderr") {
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

// =================================================================================================
// Axis 1: Cached PATH + PATHEXT resolution & Windows npm .cmd shim unwrap (30s TTL)
// =================================================================================================

private const val RESOLVE_CACHE_TTL_MS: Long = 30_000L
private const val RESOLVE_CACHE_MAX_SIZE: Int = 256

private data class CachedLaunchPrefix(
    val prefix: List<String>,
    val expiresAtMs: Long,
)

private data class CachedExePath(
    val path: String?,
    val expiresAtMs: Long,
)

private val launchPrefixCache = ConcurrentHashMap<String, CachedLaunchPrefix>()
private val exePathCache = ConcurrentHashMap<String, CachedExePath>()

private fun envLookupIgnoreCase(env: Map<String, String>, key: String): String? =
    env[key] ?: env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

private fun buildEnvCacheKey(command: String, cwd: String?, env: Map<String, String>): String {
    val pathHash = envLookupIgnoreCase(env, "PATH")?.hashCode() ?: 0
    val extHash = if (isJvmWindows()) envLookupIgnoreCase(env, "PATHEXT")?.hashCode() ?: 0 else 0
    return "$command|${cwd.orEmpty()}|$pathHash|$extHash"
}

internal fun clearJvmResolveCaches() {
    launchPrefixCache.clear()
    exePathCache.clear()
}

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

internal fun resolveLaunchCommand(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
): List<String> {
    val now = System.currentTimeMillis()
    val cacheKey = buildEnvCacheKey(command, cwd, env)
    val prefix = launchPrefixCache[cacheKey]?.takeIf { now < it.expiresAtMs }?.prefix ?: run {
        val resolved = resolveJvmExecutableCached(command, cwd, env) ?: command
        val computed = if (isJvmWindows() && isWindowsBatchFilePath(resolved)) {
            unwrapWindowsNpmCmdShim(File(resolved), env) ?: listOf(resolved)
        } else {
            listOf(resolved)
        }
        if (launchPrefixCache.size >= RESOLVE_CACHE_MAX_SIZE) launchPrefixCache.clear()
        launchPrefixCache[cacheKey] = CachedLaunchPrefix(computed, now + RESOLVE_CACHE_TTL_MS)
        computed
    }
    if (isJvmWindows() && prefix.isNotEmpty() && isWindowsBatchFilePath(prefix[0])) {
        rejectUnsafeWindowsBatchArgs(prefix[0], prefix + args)
    }
    return if (args.isEmpty()) prefix else prefix + args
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
        else -> resolveJvmExecutableCached("node", parent.absolutePath, env) ?: return null
    }
    if (isWindowsBatchFilePath(nodeExe)) return null
    return listOf(nodeExe, scriptFile.absolutePath)
}

internal fun resolveJvmExecutableCached(
    command: String,
    cwd: String?,
    env: Map<String, String>,
): String? {
    if (command.isBlank()) return null
    val now = System.currentTimeMillis()
    val cacheKey = buildEnvCacheKey(command, cwd, env)
    exePathCache[cacheKey]?.let { hit ->
        if (now < hit.expiresAtMs) return hit.path
    }
    val resolved = resolveJvmExecutable(command, cwd, env)
    if (exePathCache.size >= RESOLVE_CACHE_MAX_SIZE) exePathCache.clear()
    exePathCache[cacheKey] = CachedExePath(resolved, now + RESOLVE_CACHE_TTL_MS)
    return resolved
}

internal fun resolveJvmExecutable(
    command: String,
    cwd: String?,
    env: Map<String, String>,
): String? {
    if (command.isBlank()) return null
    val isWin = isJvmWindows()
    val exts = if (isWin) {
        val pathExtRaw = envLookupIgnoreCase(env, "PATHEXT")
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

    val pathVal = envLookupIgnoreCase(env, "PATH")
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
