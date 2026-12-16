package dev.pi.coding.platform

import dev.pi.ai.util.shortHexId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

private class JvmFileSystem : FileSystem {
    private fun toPath(path: String): Path = Paths.get(path)

    override fun exists(path: String): Boolean = toPath(path).exists()

    override fun isDirectory(path: String): Boolean = toPath(path).isDirectory()

    override fun isFile(path: String): Boolean = toPath(path).isRegularFile()

    override fun readText(path: String): String = Files.readString(toPath(path), StandardCharsets.UTF_8)

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        Files.newInputStream(toPath(path)).use { input ->
            streamUtf8Lines(input, bufferSize = 65536, action = action)
        }
    }

    override fun readFirstLine(path: String, skipBlank: Boolean): String? {
        var result: String? = null
        Files.newInputStream(toPath(path)).use { input ->
            streamUtf8Lines(input, bufferSize = 4096) { line ->
                if (!skipBlank || line.isNotBlank()) {
                    result = line
                    false
                } else {
                    true
                }
            }
        }
        return result
    }

    override fun readBytes(path: String): ByteArray = Files.readAllBytes(toPath(path))

    override fun writeText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.writeString(p, content, StandardCharsets.UTF_8)
    }

    override fun writePrivateText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        val tmp = p.resolveSibling("${p.fileName}.${shortHexId(4)}.tmp")
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8)
            runCatching {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            }
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.write(p, bytes)
    }

    override fun appendText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.writeString(
            p,
            content,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
    }

    override fun mkdirs(path: String) {
        Files.createDirectories(toPath(path))
    }

    override fun listDir(path: String): List<DirEntry> {
        val p = toPath(path)
        if (!p.isDirectory()) return emptyList()
        return Files.list(p).use { stream ->
            stream.map { child ->
                DirEntry(
                    name = child.name,
                    path = child.toAbsolutePath().normalize().toString(),
                    isDirectory = child.isDirectory(),
                )
            }.toList()
        }
    }

    override fun fileSize(path: String): Long = Files.size(toPath(path))

    override fun lastModifiedMs(path: String): Long = Files.getLastModifiedTime(toPath(path)).toMillis()

    override fun resolve(base: String, child: String): String {
        val expanded = expandTilde(child)
        val childPath = Paths.get(expanded)
        val resolved = if (childPath.isAbsolute) childPath else Paths.get(base).resolve(childPath)
        return resolved.toAbsolutePath().normalize().toString()
    }

    override fun normalize(path: String): String =
        Paths.get(expandTilde(path)).toAbsolutePath().normalize().toString()

    override fun parent(path: String): String? =
        Paths.get(path).toAbsolutePath().normalize().parent?.toString()

    override fun fileName(path: String): String =
        Paths.get(path).fileName?.toString() ?: path

    override fun createTempFile(prefix: String, suffix: String): String =
        Files.createTempFile(prefix, suffix).toAbsolutePath().toString()

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

/**
 * Streams UTF-8 lines directly from raw bytes without intermediate `InputStreamReader` UTF-16 `char[]`
 * transcoding or `BufferedReader` per-line synchronization, letting Java 17+ construct compact Latin-1
 * strings straight from the read buffer while preserving `BufferedReader.readLine()` semantics (`\n`, `\r\n`, `\r`).
 */
private fun streamUtf8Lines(
    input: InputStream,
    bufferSize: Int,
    action: (String) -> Boolean,
) {
    val buf = ByteArray(bufferSize)
    var carry: ByteArrayOutputStream? = null
    var skipNextLf = false
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        var pos = 0
        if (skipNextLf && pos < n) {
            if (buf[pos] == 10.toByte()) pos++
            skipNextLf = false
        }
        var lineStart = pos
        var i = pos
        while (i < n) {
            val b = buf[i]
            if (b == 10.toByte() || b == 13.toByte()) {
                val line = if (carry != null && carry.size() > 0) {
                    if (i > lineStart) carry.write(buf, lineStart, i - lineStart)
                    val s = carry.toString(StandardCharsets.UTF_8)
                    carry.reset()
                    s
                } else {
                    String(buf, lineStart, i - lineStart, StandardCharsets.UTF_8)
                }
                if (!action(line)) return
                if (b == 13.toByte()) {
                    if (i + 1 < n) {
                        if (buf[i + 1] == 10.toByte()) i++
                    } else {
                        skipNextLf = true
                    }
                }
                i++
                lineStart = i
            } else {
                i++
            }
        }
        if (lineStart < n) {
            val c = carry ?: ByteArrayOutputStream((n - lineStart).coerceAtLeast(1024)).also { carry = it }
            c.write(buf, lineStart, n - lineStart)
        }
    }
    val remaining = carry
    if (remaining != null && remaining.size() > 0) {
        action(remaining.toString(StandardCharsets.UTF_8))
    }
}

private class JvmProcessExecutor : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = null,
        createSpillFile = null,
        onOutputChunk = onOutputChunk,
    )

    override suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
    )

    private suspend fun runProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.IO) {
        coroutineScope {
            ensureActive()
            val cmdList = if (isWindowsPlatform()) {
                listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
            } else {
                listOf("/bin/sh", "-c", command)
            }

            val builder = ProcessBuilder(cmdList)
                .directory(File(cwd))
                .redirectErrorStream(true)

            val process = builder.start()
            val unboundedOutput = if (maxTailBytes == null) StringBuilder() else null
            val tailChunks = if (maxTailBytes != null) ArrayDeque<String>() else null
            val tailChunkBytes = if (maxTailBytes != null) ArrayDeque<Int>() else null
            var tailBytesCount = 0
            val tailLimit = (maxTailBytes ?: 0) + 8192
            var totalBytes = 0L
            var totalNewlines = 0
            var spillPath: String? = null
            var spillOut: BufferedOutputStream? = null

            val finished = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)

            fun terminateNow() {
                destroyProcessTree(process)
                runCatching { process.inputStream.close() }
                runCatching { process.outputStream.close() }
            }

            fun recordChunk(chunk: String) {
                for (c in chunk) {
                    if (c == '\n') totalNewlines++
                }
                if (unboundedOutput != null) {
                    unboundedOutput.append(chunk)
                    return
                }
                val bytes = chunk.toByteArray(StandardCharsets.UTF_8)
                totalBytes += bytes.size.toLong()
                if (spillOut != null) {
                    spillOut!!.write(bytes)
                } else if (maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null) {
                    val path = createSpillFile()
                    spillPath = path
                    val out = BufferedOutputStream(FileOutputStream(File(path)), 32768)
                    spillOut = out
                    for (prev in tailChunks!!) {
                        out.write(prev.toByteArray(StandardCharsets.UTF_8))
                    }
                    out.write(bytes)
                }
                tailChunks!!.addLast(chunk)
                tailChunkBytes!!.addLast(bytes.size)
                tailBytesCount += bytes.size
                while (tailBytesCount > tailLimit && tailChunks.size > 1) {
                    tailChunks.removeFirst()
                    tailBytesCount -= tailChunkBytes.removeFirst()
                }
            }

            fun assembleOutput(): String {
                if (unboundedOutput != null) return unboundedOutput.toString()
                val sb = StringBuilder(tailBytesCount)
                for (c in tailChunks!!) sb.append(c)
                return sb.toString()
            }

            fun makeResult(exitCode: Int?, isTimedOut: Boolean): ProcessResult {
                val outStr = assembleOutput()
                val linesCount = if (totalBytes == 0L && outStr.isEmpty()) 0 else totalNewlines + 1
                return ProcessResult(
                    output = outStr,
                    exitCode = exitCode,
                    timedOut = isTimedOut,
                    truncated = spillPath != null,
                    totalBytes = if (maxTailBytes != null) totalBytes else -1L,
                    totalLines = if (maxTailBytes != null) linesCount else -1,
                    fullOutputPath = spillPath,
                )
            }

            // Fires immediately when parent coroutine enters Cancelling state (unlike Job.invokeOnCompletion)
            val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (finished.compareAndSet(false, true)) {
                        cancelled.set(true)
                        terminateNow()
                    }
                }
            }
            val watchdogJob = if (timeoutMs != null && timeoutMs > 0L) {
                launch(Dispatchers.Default) {
                    delay(timeoutMs)
                    if (finished.compareAndSet(false, true)) {
                        timedOut.set(true)
                        terminateNow()
                    }
                }
            } else {
                null
            }

            try {
                val reader = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
                val buf = CharArray(8192)
                try {
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        val chunk = String(buf, 0, n)
                        recordChunk(chunk)
                        onOutputChunk(chunk)
                    }
                } catch (ioe: IOException) {
                    if (!timedOut.get() && !cancelled.get()) throw ioe
                } finally {
                    runCatching { spillOut?.flush() }
                    runCatching { spillOut?.close() }
                }

                if (timedOut.get()) {
                    return@coroutineScope makeResult(exitCode = null, isTimedOut = true)
                }
                if (cancelled.get()) {
                    throw CancellationException("Process execution cancelled")
                }
                val code = process.waitFor()
                if (timedOut.get()) {
                    makeResult(exitCode = null, isTimedOut = true)
                } else {
                    makeResult(exitCode = code, isTimedOut = false)
                }
            } catch (e: CancellationException) {
                if (finished.compareAndSet(false, true)) {
                    cancelled.set(true)
                    terminateNow()
                }
                throw e
            } finally {
                finished.set(true)
                watchdogJob?.cancel()
                cancelWatcher.cancel()
                runCatching { spillOut?.close() }
                runCatching { process.inputStream.close() }
                if (timedOut.get() || cancelled.get()) {
                    destroyProcessTree(process)
                }
            }
        }
    }

    private fun destroyProcessTree(process: Process) {
        try {
            process.toHandle().descendants().forEach { it.destroyForcibly() }
        } catch (_: Throwable) {
        }
        process.destroyForcibly()
    }
}

private val jvmFs = JvmFileSystem()
private val jvmExec = JvmProcessExecutor()

public actual fun defaultFileSystem(): FileSystem = jvmFs

public actual fun defaultProcessExecutor(): ProcessExecutor = jvmExec

public actual fun currentWorkingDir(): String = Paths.get("").toAbsolutePath().normalize().toString()

public actual fun userHomeDir(): String = System.getProperty("user.home") ?: "."

public actual fun isWindowsPlatform(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")

private val binaryAvailabilityCache = ConcurrentHashMap<String, Boolean>()

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = withContext(Dispatchers.IO) {
    if (binaryAvailabilityCache[binary] == false) return@withContext null
    val process = try {
        ProcessBuilder(listOf(binary) + args)
            .directory(File(cwd))
            .redirectErrorStream(false)
            .start()
    } catch (_: IOException) {
        binaryAvailabilityCache[binary] = false
        return@withContext null
    }
    binaryAvailabilityCache[binary] = true
    try {
        val sb = StringBuilder()
        var bytesRead = 0
        val reader = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
        val buf = CharArray(8192)
        var capped = false
        while (true) {
            ensureActive()
            val n = reader.read(buf)
            if (n < 0) break
            sb.append(buf, 0, n)
            bytesRead += n
            if (bytesRead >= maxOutputBytes) {
                capped = true
                break
            }
        }
        if (capped) {
            process.destroyForcibly()
            return@withContext NativeSearchResult(stdout = sb.toString(), exitCode = 0)
        }
        val code = process.waitFor()
        NativeSearchResult(stdout = sb.toString(), exitCode = code)
    } catch (e: CancellationException) {
        process.destroyForcibly()
        throw e
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}
