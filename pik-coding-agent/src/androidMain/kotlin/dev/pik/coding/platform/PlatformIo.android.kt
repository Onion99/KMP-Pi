package dev.pik.coding.platform

import dev.pik.ai.util.shortHexId
import dev.pik.coding.resources.passthroughNormalizeImage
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
    public var clipboardReader: (suspend () -> ClipboardPayload?)? = null
}

private class AndroidAppendWriter(file: File) : AppendWriter {
    private val lock = dev.pik.ai.util.createPikLock()
    private var out: FileOutputStream? = run {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true)
    }

    override fun append(content: String) {
        if (content.isEmpty()) return
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        lock.withLock {
            val stream = out ?: throw IllegalStateException("AppendWriter is closed")
            stream.write(bytes)
        }
    }

    override fun close() {
        lock.withLock {
            val stream = out
            out = null
            if (stream != null) runCatching { stream.close() }
        }
    }
}

private class AndroidFileSystem : FileSystem, PositionedFiles, DirectoryScanner, PersistentAppendFiles {
    override fun openAppendWriter(path: String): AppendWriter = AndroidAppendWriter(toFile(path))
    override fun stamp(path: String): FileStamp {
        val file = toFile(path)
        val stat = android.system.Os.stat(file.absolutePath)
        return FileStamp(stat.st_size, file.lastModified(), stat.st_dev to stat.st_ino)
    }

    override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
        FileInputStream(toFile(path)).use { input ->
            input.channel.position(offset)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0 || !consume(n)) break
            }
        }
    }

    private fun toFile(path: String): File = File(expandTilde(path))

    override fun exists(path: String): Boolean = toFile(path).exists()

    override fun isDirectory(path: String): Boolean = toFile(path).isDirectory

    override fun isFile(path: String): Boolean = toFile(path).isFile

    override fun readText(path: String): String = toFile(path).readText(StandardCharsets.UTF_8)

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        FileInputStream(toFile(path)).use { input ->
            streamUtf8LinesAndroidBounded(input, bufferSize = 65536, skipLines = 0, maxLineBytes = Int.MAX_VALUE) { line, _ ->
                action(line)
            }
        }
    }

    override fun forEachLineBounded(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int = FileInputStream(toFile(path)).use { input ->
        streamUtf8LinesAndroidBounded(input, bufferSize = 65536, skipLines = skipLines, maxLineBytes = maxLineBytes, action = action)
    }

    override fun readFirstLine(path: String, skipBlank: Boolean): String? {
        var result: String? = null
        FileInputStream(toFile(path)).use { input ->
            streamUtf8LinesAndroidBounded(input, bufferSize = 4096, skipLines = 0, maxLineBytes = Int.MAX_VALUE) { line, _ ->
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
            check(tmp.renameTo(f)) { "Cannot replace file: $path" }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    override fun writeAtomicText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.${shortHexId(6)}.tmp")
        try {
            tmp.writeText(content, StandardCharsets.UTF_8)
            check(tmp.renameTo(f)) { "Cannot replace file: $path" }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    override fun delete(path: String): Boolean {
        val f = toFile(path)
        return f.exists() && f.delete()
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

    override fun listDirWithMetadata(path: String): List<DirEntryMeta> {
        val f = toFile(path)
        if (!f.isDirectory) return emptyList()
        val children = f.listFiles() ?: return emptyList()
        val basePath = f.absoluteFile.normalize().path.trimEnd('/', '\\')
        val sep = File.separatorChar
        return children.map { child ->
            val name = child.name
            val isDir = child.isDirectory
            DirEntryMeta(
                name = name,
                path = if (basePath.isEmpty()) "$sep$name" else "$basePath$sep$name",
                isDirectory = isDir,
                isSymbolicLink = true, // java.io.File on API 24 cannot distinguish symlinks without canonicalPath
                size = if (isDir) 0L else child.length(),
                modifiedMs = child.lastModified(),
            )
        }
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
        val cleaned = sanitizeTempFileComponent(prefix, "pik-")
        val safePrefix = if (cleaned.length < 3) cleaned.padEnd(3, '_') else cleaned
        val safeSuffix = sanitizeTempFileComponent(suffix, ".tmp", allowLeadingDot = true)
        val f = File.createTempFile(safePrefix, safeSuffix)
        runCatching {
            f.setReadable(false, false)
            f.setWritable(false, false)
            f.setReadable(true, true)
            f.setWritable(true, true)
        }
        return f.absolutePath
    }

    private fun File.canonicalOrNormalizedPath(): String =
        runCatching { canonicalPath }.getOrElse { absoluteFile.normalize().path }

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

private fun streamUtf8LinesAndroidBounded(
    input: java.io.InputStream,
    bufferSize: Int,
    skipLines: Int,
    maxLineBytes: Int,
    action: (line: String, exceededLimit: Boolean) -> Boolean,
): Int {
    val skip = skipLines.coerceAtLeast(0)
    val limit = maxLineBytes.coerceAtLeast(1)
    val buf = ByteArray(bufferSize)
    var carry: ByteArray? = null
    var carryLen = 0
    var skipNextLf = false
    var lineDiscarded = false
    var hasPendingLineContent = false
    var lineIdx = 0

    fun appendCarry(src: ByteArray, from: Int, len: Int) {
        if (len <= 0) return
        val needed = carryLen + len
        var dst = carry
        if (dst == null || needed > dst.size) {
            var cap = dst?.size ?: 1024
            while (cap < needed) {
                val doubled = cap * 2
                cap = if (doubled <= 0) needed else doubled
            }
            if (limit < Int.MAX_VALUE && cap > limit) cap = limit
            dst = if (dst == null) ByteArray(cap) else dst.copyOf(cap)
            carry = dst
        }
        System.arraycopy(src, from, dst, carryLen, len)
        carryLen = needed
    }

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
                val lineEnd = i
                if (b == 13.toByte()) {
                    if (i + 1 < n) {
                        if (buf[i + 1] == 10.toByte()) i++
                    } else {
                        skipNextLf = true
                    }
                }
                if (lineIdx < skip) {
                    lineIdx++
                    hasPendingLineContent = false
                } else if (lineDiscarded) {
                    lineDiscarded = false
                    carryLen = 0
                    hasPendingLineContent = false
                } else {
                    val segLen = lineEnd - lineStart
                    val totalLen = carryLen.toLong() + segLen.toLong()
                    lineIdx++
                    hasPendingLineContent = false
                    if (totalLen > limit.toLong()) {
                        carryLen = 0
                        if (!action("", true)) return lineIdx
                    } else {
                        val line = if (carryLen > 0) {
                            appendCarry(buf, lineStart, segLen)
                            val s = String(carry!!, 0, carryLen, StandardCharsets.UTF_8)
                            carryLen = 0
                            s
                        } else if (segLen == 0) {
                            ""
                        } else {
                            String(buf, lineStart, segLen, StandardCharsets.UTF_8)
                        }
                        if (!action(line, false)) return lineIdx
                    }
                }
                i++
                lineStart = i
            } else {
                i++
            }
        }
        if (lineStart < n) {
            val rem = n - lineStart
            hasPendingLineContent = true
            if (lineIdx >= skip && !lineDiscarded) {
                if (carryLen.toLong() + rem.toLong() > limit.toLong()) {
                    carryLen = 0
                    lineIdx++
                    if (!action("", true)) return lineIdx
                    lineDiscarded = true
                } else {
                    appendCarry(buf, lineStart, rem)
                }
            }
        }
    }
    if (hasPendingLineContent && !lineDiscarded) {
        if (lineIdx < skip) {
            lineIdx++
        } else {
            lineIdx++
            val line = if (carryLen > 0) String(carry!!, 0, carryLen, StandardCharsets.UTF_8) else ""
            action(line, false)
        }
    }
    return lineIdx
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
        maxSpillBytes = DEFAULT_MAX_SPILL_BYTES,
    )

    override suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        maxSpillBytes: Long,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    private suspend fun runProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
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
            runCatching { process.outputStream.close() }
            val unboundedOutput = if (maxTailBytes == null) StringBuilder() else null
            val tailChunks = if (maxTailBytes != null) ArrayDeque<String>() else null
            val tailChunkBytes = if (maxTailBytes != null) ArrayDeque<Int>() else null
            var tailBytesCount = 0
            val tailLimit = (maxTailBytes ?: 0) + 8192
            var totalBytes = 0L
            var totalNewlines = 0
            var spillPath: String? = null
            var spillOut: BufferedOutputStream? = null
            var spillBytesWritten = 0L
            var spillCapped = false
            val effectiveMaxSpill = maxSpillBytes.coerceAtLeast(0L)

            fun writeBoundedSpill(out: BufferedOutputStream, data: ByteArray) {
                if (spillCapped) return
                val remaining = effectiveMaxSpill - spillBytesWritten
                if (remaining <= 0L) {
                    spillCapped = true
                    runCatching {
                        out.write("\n... [spill truncated at $effectiveMaxSpill bytes]\n".toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                        out.close()
                    }
                    spillOut = null
                    return
                }
                val toWrite = minOf(data.size.toLong(), remaining).toInt()
                if (toWrite > 0) {
                    out.write(data, 0, toWrite)
                    spillBytesWritten += toWrite.toLong()
                }
                if (toWrite < data.size || spillBytesWritten >= effectiveMaxSpill) {
                    spillCapped = true
                    runCatching {
                        out.write("\n... [spill truncated at $effectiveMaxSpill bytes]\n".toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                        out.close()
                    }
                    spillOut = null
                }
            }

            val finished = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)

            fun terminateNow() {
                runCatching { process.destroyForcibly() }.onFailure { runCatching { process.destroy() } }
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
                val currentOut = spillOut
                if (currentOut != null) {
                    writeBoundedSpill(currentOut, bytes)
                } else if (!spillCapped && maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null && effectiveMaxSpill > 0L) {
                    val path = createSpillFile()
                    spillPath = path
                    registerSpillFileForCleanup(path) { p -> runCatching { File(p).delete() } }
                    val out = BufferedOutputStream(FileOutputStream(File(path)), 32768)
                    spillOut = out
                    for (prev in tailChunks!!) {
                        val active = spillOut ?: break
                        writeBoundedSpill(active, prev.toByteArray(StandardCharsets.UTF_8))
                    }
                    spillOut?.let { writeBoundedSpill(it, bytes) }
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

internal actual fun ioDispatcher(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO

public actual fun copyToClipboard(text: String): Boolean =
    AndroidCodingHooks.clipboardWriter?.invoke(text) ?: false

public actual suspend fun readClipboard(): ClipboardPayload? =
    AndroidCodingHooks.clipboardReader?.invoke()

public actual fun normalizeImageForModel(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int,
    maxBytes: Int,
): ProcessedImage? = passthroughNormalizeImage(bytes, mimeType, maxDimension, maxBytes)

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

public actual fun detectSystemLocaleTag(): String? =
    runCatching { java.util.Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } }.getOrNull()
