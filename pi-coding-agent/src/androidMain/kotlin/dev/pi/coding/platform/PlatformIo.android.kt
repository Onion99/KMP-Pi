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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional host hooks for Android apps to provide app-private working directory and home directory.
 */
public object AndroidCodingHooks {
    public var workingDirProvider: (() -> String)? = null
    public var homeDirProvider: (() -> String)? = null
    public var clipboardWriter: ((String) -> Boolean)? = null
}

private class AndroidFileSystem : FileSystem {
    private fun toFile(path: String): File = File(expandTilde(path))

    override fun exists(path: String): Boolean = toFile(path).exists()

    override fun isDirectory(path: String): Boolean = toFile(path).isDirectory

    override fun isFile(path: String): Boolean = toFile(path).isFile

    override fun readText(path: String): String = toFile(path).readText(StandardCharsets.UTF_8)

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        FileInputStream(toFile(path)).use { input ->
            streamUtf8LinesAndroid(input, bufferSize = 65536, action = action)
        }
    }

    override fun readFirstLine(path: String, skipBlank: Boolean): String? {
        var result: String? = null
        FileInputStream(toFile(path)).use { input ->
            streamUtf8LinesAndroid(input, bufferSize = 4096) { line ->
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

    override fun readBytes(path: String): ByteArray = toFile(path).readBytes()

    override fun writeText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        f.writeText(content, StandardCharsets.UTF_8)
    }

    override fun writePrivateText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.${shortHexId(6)}.tmp")
        try {
            tmp.createNewFile()
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(true, true)
            tmp.writeText(content, StandardCharsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.createNewFile()
                f.setReadable(false, false)
                f.setWritable(false, false)
                f.setReadable(true, true)
                f.setWritable(true, true)
                f.writeText(content, StandardCharsets.UTF_8)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
    }

    override fun appendText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        FileOutputStream(f, true).use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    override fun mkdirs(path: String) {
        toFile(path).mkdirs()
    }

    override fun listDir(path: String): List<DirEntry> {
        val f = toFile(path)
        if (!f.isDirectory) return emptyList()
        val children = f.listFiles() ?: return emptyList()
        val basePath = f.absoluteFile.normalize().path.trimEnd('/', '\\')
        val sep = File.separatorChar
        return children.map { child ->
            val name = child.name
            DirEntry(
                name = name,
                path = if (basePath.isEmpty()) "$sep$name" else "$basePath$sep$name",
                isDirectory = child.isDirectory,
            )
        }
    }

    override fun fileSize(path: String): Long = toFile(path).length()

    override fun lastModifiedMs(path: String): Long = toFile(path).lastModified()

    override fun resolve(base: String, child: String): String {
        val expanded = expandTilde(child)
        val childFile = File(expanded)
        val resolved = if (childFile.isAbsolute) childFile else File(expandTilde(base), expanded)
        return resolved.canonicalOrNormalizedPath()
    }

    override fun normalize(path: String): String = toFile(path).canonicalOrNormalizedPath()

    override fun realPath(path: String): String = toFile(path).canonicalOrNormalizedPath()

    override fun parent(path: String): String? = toFile(path).absoluteFile.parentFile?.canonicalOrNormalizedPath()

    override fun fileName(path: String): String = toFile(path).name.ifEmpty { path }

    override fun createTempFile(prefix: String, suffix: String): String {
        val safePrefix = if (prefix.length < 3) prefix.padEnd(3, '_') else prefix
        return File.createTempFile(safePrefix, suffix).absolutePath
    }

    private fun File.canonicalOrNormalizedPath(): String =
        runCatching { canonicalPath }.getOrElse { absoluteFile.normalize().path }

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

private fun streamUtf8LinesAndroid(
    input: java.io.InputStream,
    bufferSize: Int,
    action: (String) -> Boolean,
) {
    val buf = ByteArray(bufferSize)
    var carry: java.io.ByteArrayOutputStream? = null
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
                    val s = carry.toString("UTF-8")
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
            val c = carry ?: java.io.ByteArrayOutputStream((n - lineStart).coerceAtLeast(1024)).also { carry = it }
            c.write(buf, lineStart, n - lineStart)
        }
    }
    val remaining = carry
    if (remaining != null && remaining.size() > 0) {
        action(remaining.toString("UTF-8"))
    }
}

private class AndroidProcessExecutor : ProcessExecutor {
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
        shell: ShellKind,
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
            val cmdList = when {
                isWindowsPlatform() -> listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
                File("/system/bin/sh").exists() -> listOf("/system/bin/sh", "-c", command)
                else -> listOf("/bin/sh", "-c", command)
            }
            val process = ProcessBuilder(cmdList)
                .directory(File(cwd))
                .redirectErrorStream(true)
                .start()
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
                runCatching { process.destroy() }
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
                    runCatching { process.destroy() }
                }
            }
        }
    }
}

private val androidFs = AndroidFileSystem()
private val androidExec = AndroidProcessExecutor()

public actual fun defaultFileSystem(): FileSystem = androidFs

public actual fun defaultProcessExecutor(): ProcessExecutor = androidExec

public actual fun currentWorkingDir(): String =
    AndroidCodingHooks.workingDirProvider?.invoke()
        ?: File(System.getProperty("user.dir") ?: ".").absoluteFile.normalize().path

public actual fun userHomeDir(): String =
    AndroidCodingHooks.homeDirProvider?.invoke()
        ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() }
        ?: "."

public actual fun isWindowsPlatform(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")

public actual fun copyToClipboard(text: String): Boolean =
    AndroidCodingHooks.clipboardWriter?.invoke(text) ?: false

public actual suspend fun openExternalEditor(initialText: String, extension: String): String? = null

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = null

public actual suspend fun streamNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? = null
