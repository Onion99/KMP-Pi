package dev.pik.coding.platform

import dev.pik.ai.util.shortHexId
import dev.pik.coding.resources.decodeFileUri
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import dev.pik.coding.resources.parseImageDimensions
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
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

private val jvmAppendWriterCleaner: java.lang.ref.Cleaner = java.lang.ref.Cleaner.create()

private val defaultFsSupportsPosix: Boolean = runCatching {
    java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
}.getOrDefault(false)

private val privatePosixFileAttr by lazy {
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
}

private class JvmChannelAppendWriter(path: Path) : AppendWriter {
    private class ChannelState(val channel: java.nio.channels.FileChannel) : Runnable {
        private val closed = AtomicBoolean(false)
        override fun run() {
            if (closed.compareAndSet(false, true)) {
                runCatching { channel.close() }
            }
        }
    }

    private val state: ChannelState
    private val cleanable: java.lang.ref.Cleaner.Cleanable

    init {
        path.parent?.let { Files.createDirectories(it) }
        val ch = java.nio.channels.FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
            StandardOpenOption.WRITE,
        )
        state = ChannelState(ch)
        cleanable = jvmAppendWriterCleaner.register(this, state)
    }

    override fun append(content: String) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        val bb = java.nio.ByteBuffer.wrap(bytes)
        while (bb.hasRemaining()) {
            state.channel.write(bb)
        }
    }

    override fun close() {
        cleanable.clean()
    }
}

private class JvmFileSystem : FileSystem, PositionedFiles, DirectoryScanner, PersistentAppendFiles, StreamingPrivateFiles {
    override fun openAppendWriter(path: String): AppendWriter = JvmChannelAppendWriter(toPath(path))
    override fun stamp(path: String): FileStamp {
        val attrs = Files.readAttributes(toPath(path), BasicFileAttributes::class.java)
        return FileStamp(attrs.size(), attrs.lastModifiedTime().toMillis(), (attrs.fileKey() ?: attrs.creationTime()) to attrs.lastModifiedTime())
    }

    override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
        Files.newByteChannel(toPath(path)).use { input ->
            input.position(offset)
            val dst = java.nio.ByteBuffer.wrap(buffer)
            while (true) {
                dst.clear()
                val n = input.read(dst)
                if (n <= 0 || !consume(n)) break
            }
        }
    }

    private fun toPath(path: String): Path = Paths.get(path)

    override fun exists(path: String): Boolean = toPath(path).exists()

    override fun isDirectory(path: String): Boolean = toPath(path).isDirectory()

    override fun isFile(path: String): Boolean = toPath(path).isRegularFile()

    override fun readText(path: String): String = Files.readString(toPath(path), StandardCharsets.UTF_8)

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        Files.newInputStream(toPath(path)).use { input ->
            streamUtf8LinesBounded(input, bufferSize = 65536, skipLines = 0, maxLineBytes = Int.MAX_VALUE) { line, _ ->
                action(line)
            }
        }
    }

    override fun forEachLineBounded(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int = Files.newInputStream(toPath(path)).use { input ->
        streamUtf8LinesBounded(input, bufferSize = 65536, skipLines = skipLines, maxLineBytes = maxLineBytes, action = action)
    }

    override fun readFirstLine(path: String, skipBlank: Boolean): String? {
        var result: String? = null
        Files.newInputStream(toPath(path)).use { input ->
            streamUtf8LinesBounded(input, bufferSize = 4096, skipLines = 0, maxLineBytes = Int.MAX_VALUE) { line, _ ->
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
        val tmp = p.resolveSibling("${p.fileName}.${shortHexId(6)}.tmp")
        try {
            if (defaultFsSupportsPosix && tmp.fileSystem == java.nio.file.FileSystems.getDefault()) {
                try {
                    Files.createFile(tmp, privatePosixFileAttr)
                } catch (_: UnsupportedOperationException) {
                    Files.createFile(tmp)
                }
            } else {
                Files.createFile(tmp)
            }
            Files.writeString(
                tmp,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
            moveWithWindowsRetry(tmp, p)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun writePrivateStreaming(path: String, writer: (appendLine: (String) -> Unit) -> Unit) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        val tmp = p.resolveSibling("${p.fileName}.${shortHexId(6)}.tmp")
        try {
            if (defaultFsSupportsPosix && tmp.fileSystem == java.nio.file.FileSystems.getDefault()) {
                try {
                    Files.createFile(tmp, privatePosixFileAttr)
                } catch (_: UnsupportedOperationException) {
                    Files.createFile(tmp)
                }
            } else {
                Files.createFile(tmp)
            }
            Files.newBufferedWriter(
                tmp,
                StandardCharsets.UTF_8,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { bw ->
                writer { line ->
                    bw.write(line)
                    bw.write('\n'.code)
                }
            }
            moveWithWindowsRetry(tmp, p)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun writeAtomicText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        val tmp = p.resolveSibling("${p.fileName}.${shortHexId(6)}.tmp")
        try {
            Files.writeString(
                tmp,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            moveWithWindowsRetry(tmp, p)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun delete(path: String): Boolean {
        val p = toPath(path)
        return Files.deleteIfExists(p)
    }

    private fun moveWithWindowsRetry(tmp: Path, target: Path) {
        var lastError: Throwable? = null
        val maxAttempts = if (isWindowsPlatform()) 4 else 1
        for (attempt in 0 until maxAttempts) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (t: Throwable) {
                lastError = t
                if (attempt + 1 < maxAttempts) {
                    runCatching { Thread.sleep(25L * (attempt + 1)) }
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to move $tmp to $target")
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

    override fun listDirWithMetadata(path: String): List<DirEntryMeta> =
        listDirInternal(path, includeStamp = true)

    override fun listDirForWalk(path: String): List<DirEntryMeta> =
        listDirInternal(path, includeStamp = false)

    private fun listDirInternal(path: String, includeStamp: Boolean): List<DirEntryMeta> {
        val base = toPath(path).toAbsolutePath().normalize()
        val rootAttrs = runCatching {
            Files.readAttributes(base, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return emptyList()
        val walkRoot = if (rootAttrs.isSymbolicLink || rootAttrs.isOther) {
            val resolved = runCatching { base.toRealPath() }.getOrNull() ?: return emptyList()
            if (!Files.isDirectory(resolved)) return emptyList()
            resolved
        } else {
            if (!rootAttrs.isDirectory) return emptyList()
            base
        }
        val out = ArrayList<DirEntryMeta>()
        runCatching {
            Files.walkFileTree(
                walkRoot,
                emptySet(),
                1,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (file == walkRoot) return FileVisitResult.CONTINUE
                        val name = file.fileName?.toString() ?: return FileVisitResult.CONTINUE
                        val childPath = if (walkRoot === base) file.toString() else base.resolve(name).toString()
                        val isLink = attrs.isSymbolicLink || attrs.isOther
                        if (isLink) {
                            val targetAttrs = runCatching {
                                Files.readAttributes(file, BasicFileAttributes::class.java)
                            }.getOrNull()
                            if (targetAttrs != null) {
                                val isDir = targetAttrs.isDirectory
                                val size = if (isDir) 0L else targetAttrs.size()
                                if (includeStamp) {
                                    val modMs = targetAttrs.lastModifiedTime().toMillis()
                                    val stamp = if (isDir) {
                                        null
                                    } else {
                                        FileStamp(
                                            size,
                                            modMs,
                                            (targetAttrs.fileKey() ?: targetAttrs.creationTime()) to targetAttrs.lastModifiedTime(),
                                        )
                                    }
                                    out.add(DirEntryMeta(name, childPath, isDir, isSymbolicLink = true, size = size, modifiedMs = modMs, stamp = stamp))
                                } else {
                                    out.add(DirEntryMeta(name, childPath, isDir, isSymbolicLink = true, size = size))
                                }
                            } else {
                                out.add(DirEntryMeta(name, childPath, isDirectory = false, isSymbolicLink = true))
                            }
                        } else {
                            val isDir = attrs.isDirectory
                            val size = if (isDir) 0L else attrs.size()
                            if (includeStamp) {
                                val modMs = attrs.lastModifiedTime().toMillis()
                                val stamp = if (isDir) {
                                    null
                                } else {
                                    FileStamp(
                                        size,
                                        modMs,
                                        (attrs.fileKey() ?: attrs.creationTime()) to attrs.lastModifiedTime(),
                                    )
                                }
                                out.add(DirEntryMeta(name, childPath, isDir, isSymbolicLink = false, size = size, modifiedMs = modMs, stamp = stamp))
                            } else {
                                out.add(DirEntryMeta(name, childPath, isDir, isSymbolicLink = false, size = size))
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        if (file != walkRoot) {
                            val name = file.fileName?.toString()
                            if (name != null) {
                                val childPath = if (walkRoot === base) file.toString() else base.resolve(name).toString()
                                out.add(DirEntryMeta(name, childPath, isDirectory = false, isSymbolicLink = true))
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return out
    }

    override fun listDir(path: String): List<DirEntry> =
        listDirWithMetadata(path).map { DirEntry(name = it.name, path = it.path, isDirectory = it.isDirectory) }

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

    override fun realPath(path: String): String {
        val expanded = Paths.get(expandTilde(path))
        return runCatching { expanded.toRealPath().toString() }
            .getOrElse { expanded.toAbsolutePath().normalize().toString() }
    }

    override fun parent(path: String): String? =
        Paths.get(path).toAbsolutePath().normalize().parent?.toString()

    override fun fileName(path: String): String =
        Paths.get(path).fileName?.toString() ?: path

    override fun createTempFile(prefix: String, suffix: String): String {
        val rawPrefix = sanitizeTempFileComponent(prefix, "pik-")
        val safePrefix = if (rawPrefix.length < 3) rawPrefix.padEnd(3, '_') else rawPrefix
        val safeSuffix = sanitizeTempFileComponent(suffix, ".tmp", allowLeadingDot = true)
        val tmp = try {
            val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createTempFile(safePrefix, safeSuffix, attrs)
        } catch (_: UnsupportedOperationException) {
            Files.createTempFile(safePrefix, safeSuffix)
        }
        return tmp.toAbsolutePath().toString()
    }

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

/**
 * Streams UTF-8 lines directly from raw bytes without `InputStreamReader` transcoding or
 * `ByteArrayOutputStream` monitor synchronization. Skips lines before [skipLines] purely in raw
 * bytes (zero UTF-8 decoding / String allocations) and caps single-line buffering at [maxLineBytes]
 * so huge single-line minified/binary files never OOM.
 */
private fun streamUtf8LinesBounded(
    input: InputStream,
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

private val jvmSpillShutdownHookRegistered = AtomicBoolean(false)

private fun ensureJvmSpillShutdownHookRegistered() {
    if (!jvmSpillShutdownHookRegistered.compareAndSet(false, true)) return
    runCatching {
        Runtime.getRuntime().addShutdownHook(
            Thread(
                {
                    for (path in drainRetainedSpillFiles()) {
                        runCatching { File(path).delete() }
                    }
                },
                "pik-spill-cleanup",
            ),
        )
    }
}

private class JvmProcessExecutor : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runProcess(
        cmdList = resolveJvmShellCommand(command, ShellKind.AUTO),
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = null,
        createSpillFile = null,
        onOutputChunk = onOutputChunk,
    )

    override suspend fun executeDirect(
        binary: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long?,
    ): ProcessResult = runProcess(
        cmdList = listOf(binary) + args,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = null,
        createSpillFile = null,
        onOutputChunk = {},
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
        cmdList = resolveJvmShellCommand(command, shell),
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
        cmdList = resolveJvmShellCommand(command, shell),
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    private suspend fun runProcess(
        cmdList: List<String>,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = withContext(Dispatchers.IO) {
        coroutineScope {
            ensureActive()

            val builder = ProcessBuilder(cmdList)
                .directory(File(cwd))
                .redirectErrorStream(true)

            val process = builder.start()
            // Close child stdin immediately so commands reading stdin receive EOF instead of hanging until timeout.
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
                val currentOut = spillOut
                if (currentOut != null) {
                    writeBoundedSpill(currentOut, bytes)
                } else if (!spillCapped && maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null && effectiveMaxSpill > 0L) {
                    val path = createSpillFile()
                    spillPath = path
                    ensureJvmSpillShutdownHookRegistered()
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

internal actual fun ioDispatcher(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO

private val cachedGitBashPath: String? by lazy { detectWindowsGitBash() }
private val cachedPwshExecutable: String by lazy { detectPowerShellExecutable() }

internal fun detectWindowsGitBash(): String? {
    if (!isWindowsPlatform()) return null
    val envShell = System.getenv("PIK_SHELL")?.trim()?.takeIf { it.isNotEmpty() }
    if (envShell != null && File(envShell).isFile) return envShell
    val localAppData = System.getenv("LOCALAPPDATA").orEmpty()
    val candidates = buildList {
        add("C:\\Program Files\\Git\\bin\\bash.exe")
        add("C:\\Program Files\\Git\\usr\\bin\\bash.exe")
        add("C:\\Program Files (x86)\\Git\\bin\\bash.exe")
        if (localAppData.isNotEmpty()) {
            add("$localAppData\\Programs\\Git\\bin\\bash.exe")
        }
    }
    for (cand in candidates) {
        if (File(cand).isFile) return cand
    }
    return null
}

internal fun detectPowerShellExecutable(): String {
    val pathDirs = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
    val pwshName = if (isWindowsPlatform()) "pwsh.exe" else "pwsh"
    for (dir in pathDirs) {
        if (dir.isBlank()) continue
        val f = File(dir, pwshName)
        if (f.isFile && f.canExecute()) return f.absolutePath
    }
    return if (isWindowsPlatform()) "powershell.exe" else "pwsh"
}

internal fun resolveJvmShellCommand(command: String, shell: ShellKind): List<String> {
    return when (shell) {
        ShellKind.POWERSHELL -> listOf(cachedPwshExecutable, "-NoProfile", "-NonInteractive", "-Command", command)
        ShellKind.BASH -> {
            if (isWindowsPlatform()) {
                val bashExe = cachedGitBashPath
                if (bashExe != null) {
                    listOf(bashExe, "-c", command)
                } else {
                    listOf(cachedPwshExecutable, "-NoProfile", "-NonInteractive", "-Command", command)
                }
            } else {
                val custom = System.getenv("PIK_SHELL")?.trim()?.takeIf { it.isNotEmpty() && File(it).canExecute() }
                listOf(custom ?: "/bin/sh", "-c", command)
            }
        }
        ShellKind.AUTO -> {
            if (isWindowsPlatform()) {
                val custom = System.getenv("PIK_SHELL")?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }
                if (custom != null) listOf(custom, "-c", command)
                else listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
            } else {
                listOf("/bin/sh", "-c", command)
            }
        }
    }
}

public actual fun copyToClipboard(text: String): Boolean {
    // Try AWT system clipboard first when not headless
    val awtOk = runCatching {
        if (!java.awt.GraphicsEnvironment.isHeadless()) {
            val selection = java.awt.datatransfer.StringSelection(text)
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, null)
            true
        } else {
            false
        }
    }.getOrDefault(false)
    if (awtOk) return true

    val os = System.getProperty("os.name").orEmpty().lowercase()
    val candidates: List<List<String>> = when {
        "win" in os -> listOf(listOf("cmd.exe", "/c", "clip"))
        "mac" in os -> listOf(listOf("pbcopy"))
        else -> listOf(
            listOf("wl-copy"),
            listOf("xclip", "-selection", "clipboard"),
            listOf("xsel", "--clipboard", "--input"),
        )
    }
    for (cmd in candidates) {
        val ok = runCatching {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            proc.outputStream.use { out ->
                out.write(text.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            proc.waitFor() == 0
        }.getOrDefault(false)
        if (ok) return true
    }
    return false
}

private const val MAX_CLIPBOARD_READ_BYTES: Int = 20 * 1024 * 1024
private const val CLIPBOARD_CMD_TIMEOUT_MS: Long = 4_000L

public actual suspend fun readClipboard(): ClipboardPayload? = withContext(Dispatchers.IO) {
    // 1. Try AWT system clipboard when running in a non-headless desktop environment (Windows/macOS/X11)
    val awtPayload = runCatching {
        if (!java.awt.GraphicsEnvironment.isHeadless()) {
            readAwtClipboard()
        } else {
            null
        }
    }.getOrNull()
    if (awtPayload != null && !awtPayload.isEmpty) {
        return@withContext awtPayload
    }

    // 2. Fallback to OS clipboard CLI utilities (headless JVM, Wayland, WSL, SSH/remote sessions)
    val os = System.getProperty("os.name").orEmpty().lowercase()
    when {
        "win" in os -> readWindowsPowerShellClipboard()
        "mac" in os -> readMacOsClipboard()
        else -> readLinuxOrWslClipboard()
    }
}

private fun readAwtClipboard(): ClipboardPayload? {
    val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
    val contents = clipboard.getContents(null) ?: return null

    val filePaths = if (contents.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) {
        runCatching {
            @Suppress("UNCHECKED_CAST")
            val files = contents.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as? List<*>
            files.orEmpty().mapNotNull { (it as? File)?.absolutePath }
        }.getOrDefault(emptyList())
    } else {
        emptyList()
    }

    val text = if (contents.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor)) {
        runCatching {
            contents.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    } else {
        null
    }

    // Skip expensive image encoding when Explorer/Finder file list already supplies the exact files.
    val image = if (filePaths.isEmpty() && contents.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.imageFlavor)) {
        runCatching {
            val awtImage = contents.getTransferData(java.awt.datatransfer.DataFlavor.imageFlavor) as? java.awt.Image
            if (awtImage != null) encodeAwtImageToPng(awtImage)?.let { ClipboardImage(it, "image/png") } else null
        }.getOrNull()
    } else {
        null
    }

    val payload = ClipboardPayload(filePaths = filePaths, image = image, text = text)
    return if (payload.isEmpty) null else payload
}

private fun encodeAwtImageToPng(awtImage: java.awt.Image): ByteArray? {
    val buffered: java.awt.image.BufferedImage = if (awtImage is java.awt.image.BufferedImage) {
        awtImage
    } else {
        val loaded = javax.swing.ImageIcon(awtImage).image
        val w = loaded.getWidth(null)
        val h = loaded.getHeight(null)
        if (w <= 0 || h <= 0) return null
        val bi = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = bi.createGraphics()
        try {
            g.drawImage(loaded, 0, 0, null)
        } finally {
            g.dispose()
        }
        bi
    }
    if (buffered.width <= 0 || buffered.height <= 0) return null
    val baos = ByteArrayOutputStream()
    return if (javax.imageio.ImageIO.write(buffered, "png", baos)) baos.toByteArray() else null
}

private fun runClipboardCommandBytes(cmd: List<String>, maxBytes: Int = MAX_CLIPBOARD_READ_BYTES): ByteArray? {
    return runCatching {
        val proc = ProcessBuilder(cmd)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        runCatching { proc.outputStream.close() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var exceeded = false
        proc.inputStream.use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                if (out.size() + n > maxBytes) {
                    exceeded = true
                    break
                }
                out.write(buf, 0, n)
            }
        }
        val finished = proc.waitFor(CLIPBOARD_CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return@runCatching null
        }
        if (exceeded || proc.exitValue() != 0) null else out.toByteArray()
    }.getOrNull()
}

private fun readWindowsPowerShellClipboard(executable: String = "powershell.exe"): ClipboardPayload? {
    val tmpPng = Files.createTempFile("pik-clip-", ".png")
    return try {
        val escapedTmp = tmpPng.toAbsolutePath().toString().replace("'", "''")
        val script = """
            Add-Type -AssemblyName System.Windows.Forms,System.Drawing
            ${'$'}files = [System.Windows.Forms.Clipboard]::GetFileDropList()
            if (${'$'}files -and ${'$'}files.Count -gt 0) {
                [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
                Write-Output '__PI_CLIP_FILES__'
                foreach (${'$'}f in ${'$'}files) { Write-Output ${'$'}f }
                exit 0
            }
            ${'$'}hasText = [System.Windows.Forms.Clipboard]::ContainsText()
            ${'$'}hasImg = [System.Windows.Forms.Clipboard]::ContainsImage()
            if (${'$'}hasImg) {
                ${'$'}img = [System.Windows.Forms.Clipboard]::GetImage()
                if (${'$'}img) { ${'$'}img.Save('$escapedTmp', [System.Drawing.Imaging.ImageFormat]::Png) }
            }
            if (${'$'}hasText) {
                [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
                Write-Output '__PI_CLIP_TEXT__'
                [Console]::Out.Write([System.Windows.Forms.Clipboard]::GetText())
            } elseif (${'$'}hasImg) {
                Write-Output '__PI_CLIP_IMG__'
            }
        """.trimIndent()
        val raw = runClipboardCommandBytes(listOf(executable, "-NoProfile", "-NonInteractive", "-Sta", "-Command", script))
        val outStr = raw?.toString(StandardCharsets.UTF_8).orEmpty()
        val imgBytes = runCatching {
            if (Files.exists(tmpPng) && Files.size(tmpPng) > 0L) Files.readAllBytes(tmpPng) else null
        }.getOrNull()
        val clipImage = imgBytes?.takeIf { it.isNotEmpty() }?.let { ClipboardImage(it, "image/png") }

        when {
            outStr.startsWith("__PI_CLIP_FILES__") -> {
                val paths = outStr.lineSequence().drop(1).map { it.trim() }.filter { it.isNotEmpty() }.toList()
                ClipboardPayload(filePaths = paths).takeUnless { it.isEmpty }
            }
            outStr.startsWith("__PI_CLIP_TEXT__") -> {
                val nl = outStr.indexOf('\n')
                val text = if (nl >= 0) outStr.substring(nl + 1) else ""
                ClipboardPayload(image = clipImage, text = text.ifEmpty { null }).takeUnless { it.isEmpty }
            }
            clipImage != null -> ClipboardPayload(image = clipImage)
            else -> null
        }
    } finally {
        runCatching { Files.deleteIfExists(tmpPng) }
    }
}

private fun readMacOsClipboard(): ClipboardPayload? {
    val tmpPng = Files.createTempFile("pik-clip-", ".png")
    return try {
        val escapedTmp = tmpPng.toAbsolutePath().toString().replace("\"", "\\\"")
        // Attempt PNG / TIFF pasteboard extraction via AppleScript
        val imgScript = """
            try
                set theData to the clipboard as «class PNGf»
                set outFile to open for access POSIX file "$escapedTmp" with write permission
                set eof of outFile to 0
                write theData to outFile
                close access outFile
                return "ok"
            on error
                try
                    set theData to the clipboard as TIFF picture
                    set outFile to open for access POSIX file "$escapedTmp" with write permission
                    set eof of outFile to 0
                    write theData to outFile
                    close access outFile
                    return "tiff"
                on error
                    return "none"
                end try
            end try
        """.trimIndent()
        val imgRes = runClipboardCommandBytes(listOf("osascript", "-e", imgScript))
            ?.toString(StandardCharsets.UTF_8)?.trim().orEmpty()
        var clipImage: ClipboardImage? = null
        if (imgRes == "ok" || imgRes == "tiff") {
            if (imgRes == "tiff") {
                runClipboardCommandBytes(listOf("sips", "-s", "format", "png", tmpPng.toAbsolutePath().toString(), "--out", tmpPng.toAbsolutePath().toString()))
            }
            val bytes = runCatching { Files.readAllBytes(tmpPng) }.getOrNull()
            val mime = bytes?.let(::detectImageMimeTypeFromBytes)
            if (bytes != null && mime != null) {
                clipImage = ClipboardImage(bytes, mime)
            }
        }
        val text = runClipboardCommandBytes(listOf("pbpaste"))
            ?.toString(StandardCharsets.UTF_8)
            ?.takeIf { it.isNotEmpty() }
        ClipboardPayload(image = clipImage, text = text).takeUnless { it.isEmpty }
    } finally {
        runCatching { Files.deleteIfExists(tmpPng) }
    }
}

private fun readLinuxOrWslClipboard(): ClipboardPayload? {
    val isWayland = !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
    val preferredImageMimes = listOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")

    if (isWayland) {
        val types = runClipboardCommandBytes(listOf("wl-paste", "--list-types"))
            ?.toString(StandardCharsets.UTF_8)
            ?.lineSequence()?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
            .orEmpty()
        if (types.isNotEmpty()) {
            val filePaths = if ("text/uri-list" in types) {
                runClipboardCommandBytes(listOf("wl-paste", "--type", "text/uri-list", "--no-newline"))
                    ?.toString(StandardCharsets.UTF_8)?.let(::parseUriListPaths).orEmpty()
            } else {
                emptyList()
            }
            val imageMime = if (filePaths.isEmpty()) preferredImageMimes.firstOrNull { it in types } else null
            val clipImage = imageMime?.let { mime ->
                runClipboardCommandBytes(listOf("wl-paste", "--type", mime, "--no-newline"))
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { ClipboardImage(it, mime) }
            }
            val text = if ("text/plain;charset=utf-8" in types || "text/plain" in types || "utf8_string" in types) {
                runClipboardCommandBytes(listOf("wl-paste", "--no-newline"))
                    ?.toString(StandardCharsets.UTF_8)?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val payload = ClipboardPayload(filePaths = filePaths, image = clipImage, text = text)
            if (!payload.isEmpty) return payload
        }
    }

    // X11 (xclip / xsel)
    val xTargets = runClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", "TARGETS", "-o"))
        ?.toString(StandardCharsets.UTF_8)
        ?.lineSequence()?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
        .orEmpty()
    if (xTargets.isNotEmpty()) {
        val filePaths = if ("text/uri-list" in xTargets) {
            runClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", "text/uri-list", "-o"))
                ?.toString(StandardCharsets.UTF_8)?.let(::parseUriListPaths).orEmpty()
        } else {
            emptyList()
        }
        val imageMime = if (filePaths.isEmpty()) preferredImageMimes.firstOrNull { it in xTargets } else null
        val clipImage = imageMime?.let { mime ->
            runClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", mime, "-o"))
                ?.takeIf { it.isNotEmpty() }
                ?.let { ClipboardImage(it, mime) }
        }
        val text = runClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-o"))
            ?.toString(StandardCharsets.UTF_8)?.takeIf { it.isNotEmpty() }
        val payload = ClipboardPayload(filePaths = filePaths, image = clipImage, text = text)
        if (!payload.isEmpty) return payload
    }

    val xselText = runClipboardCommandBytes(listOf("xsel", "--clipboard", "--output"))
        ?.toString(StandardCharsets.UTF_8)?.takeIf { it.isNotEmpty() }
    if (xselText != null) return ClipboardPayload(text = xselText)

    // WSL fallback via powershell.exe
    val isWsl = !System.getenv("WSL_DISTRO_NAME").isNullOrBlank() ||
        runCatching { File("/proc/version").takeIf { it.isFile }?.readText()?.contains("microsoft", ignoreCase = true) == true }
            .getOrDefault(false)
    if (isWsl) {
        return readWindowsPowerShellClipboard("powershell.exe")
    }
    return null
}

private fun parseUriListPaths(raw: String): List<String> =
    raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            if (line.startsWith("file://", ignoreCase = true)) decodeFileUri(line) else null
        }
        .toList()

private val JVM_DIRECT_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
// Cap simultaneous heavy ImageIO decode/scale/encode operations to prevent 4K raster heap spikes
// and JVM JNI GCLocker contention when many images are attached concurrently.
private val JVM_IMAGE_IO_SEMAPHORE = java.util.concurrent.Semaphore(
    minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2)),
)

public actual fun normalizeImageForModel(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int,
    maxBytes: Int,
): ProcessedImage? {
    if (bytes.isEmpty()) return null
    val detected = detectImageMimeTypeFromBytes(bytes) ?: mimeType
    val dims = parseImageDimensions(bytes, detected)

    // Fast path: already a supported non-BMP format within both dimension & payload limits.
    if (detected != "image/bmp" &&
        detected in JVM_DIRECT_IMAGE_MIMES &&
        bytes.size <= maxBytes &&
        (dims == null || (dims.first <= maxDimension && dims.second <= maxDimension))
    ) {
        return ProcessedImage(
            bytes = bytes,
            mimeType = detected,
            width = dims?.first,
            height = dims?.second,
            originalWidth = dims?.first,
            originalHeight = dims?.second,
            wasResized = false,
            wasConverted = false,
        )
    }

    JVM_IMAGE_IO_SEMAPHORE.acquire()
    try {
        // Use in-memory ImageInputStream so ImageIO never creates %TEMP% disk cache files.
        // Note: ImageIO.read(ImageInputStream) closes `iis` internally, so avoid double-close IOException.
        val decoded = runCatching {
            val iis = javax.imageio.stream.MemoryCacheImageInputStream(java.io.ByteArrayInputStream(bytes))
            try {
                javax.imageio.ImageIO.read(iis)
            } finally {
                runCatching { iis.close() }
            }
        }.getOrNull() ?: return if (detected != "image/bmp" && bytes.size <= maxBytes) {
            ProcessedImage(
                bytes = bytes,
                mimeType = detected,
                width = dims?.first,
                height = dims?.second,
                originalWidth = dims?.first,
                originalHeight = dims?.second,
                wasResized = false,
                wasConverted = false,
            )
        } else {
            null
        }

        try {
            val origW = decoded.width
            val origH = decoded.height
            if (origW <= 0 || origH <= 0) return null

            val curDimLimit = maxDimension.coerceAtLeast(256)
            val preferJpeg = detected == "image/jpeg"

            // Progressively try scaling at maxDimension, then smaller caps if the encoded image still exceeds maxBytes.
            val dimensionSteps = listOf(curDimLimit, minOf(curDimLimit, 1536), minOf(curDimLimit, 1024), minOf(curDimLimit, 768))
                .distinct()

            for (dimLimit in dimensionSteps) {
                val scaled = scaleBufferedImageIfNeeded(decoded, dimLimit)
                try {
                    val w = scaled.width
                    val h = scaled.height
                    val resized = w != origW || h != origH

                    // 1. Try lossless PNG first unless source was JPEG or an unshrunk PNG already exceeded maxBytes.
                    val skipRedundantPng = !resized && detected == "image/png" && bytes.size > maxBytes
                    if (!preferJpeg && !skipRedundantPng) {
                        val pngBytes = encodePng(scaled)
                        if (pngBytes != null && pngBytes.size <= maxBytes) {
                            return ProcessedImage(
                                bytes = pngBytes,
                                mimeType = "image/png",
                                width = w,
                                height = h,
                                originalWidth = origW,
                                originalHeight = origH,
                                wasResized = resized,
                                wasConverted = detected != "image/png",
                            )
                        }
                    }

                    // 2. Try JPEG with stepped quality (also used as fallback when huge PNG exceeds maxBytes)
                    for (quality in floatArrayOf(0.86f, 0.74f, 0.60f, 0.45f)) {
                        val jpgBytes = encodeJpeg(scaled, quality)
                        if (jpgBytes != null && jpgBytes.size <= maxBytes) {
                            return ProcessedImage(
                                bytes = jpgBytes,
                                mimeType = "image/jpeg",
                                width = w,
                                height = h,
                                originalWidth = origW,
                                originalHeight = origH,
                                wasResized = resized,
                                wasConverted = detected != "image/jpeg",
                            )
                        }
                    }
                } finally {
                    if (scaled !== decoded) scaled.flush()
                }
            }
            return null
        } finally {
            decoded.flush()
        }
    } finally {
        JVM_IMAGE_IO_SEMAPHORE.release()
    }
}

private fun scaleBufferedImageIfNeeded(
    source: java.awt.image.BufferedImage,
    maxDimension: Int,
): java.awt.image.BufferedImage {
    val origW = source.width
    val origH = source.height
    val longest = maxOf(origW, origH)
    if (longest <= maxDimension) return source

    val ratio = maxDimension.toDouble() / longest.toDouble()
    val targetW = (origW * ratio).toInt().coerceAtLeast(1)
    val targetH = (origH * ratio).toInt().coerceAtLeast(1)
    val imgType = if (source.colorModel.hasAlpha()) {
        java.awt.image.BufferedImage.TYPE_INT_ARGB
    } else {
        java.awt.image.BufferedImage.TYPE_INT_RGB
    }

    // Progressive half-step bilinear downscaling keeps UI screenshot text crisp while staying 4-6x faster than bicubic.
    var current = source
    var w = origW
    var h = origH
    while (w / 2 > targetW && h / 2 > targetH) {
        val nextW = (w / 2).coerceAtLeast(targetW)
        val nextH = (h / 2).coerceAtLeast(targetH)
        val next = drawScaled(current, nextW, nextH, imgType)
        if (current !== source) current.flush()
        current = next
        w = nextW
        h = nextH
    }
    if (w == targetW && h == targetH) return current
    val finalImg = drawScaled(current, targetW, targetH, imgType)
    if (current !== source) current.flush()
    return finalImg
}

private fun drawScaled(
    src: java.awt.image.BufferedImage,
    w: Int,
    h: Int,
    imgType: Int,
): java.awt.image.BufferedImage {
    val dst = java.awt.image.BufferedImage(w, h, imgType)
    val g = dst.createGraphics()
    try {
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_SPEED)
        g.drawImage(src, 0, 0, w, h, null)
    } finally {
        g.dispose()
    }
    return dst
}

private fun encodePng(img: java.awt.image.BufferedImage): ByteArray? {
    val out = ByteArrayOutputStream(minOf(img.width * img.height, 256 * 1024).coerceAtLeast(4096))
    return try {
        val ok = javax.imageio.stream.MemoryCacheImageOutputStream(out).use { ios ->
            javax.imageio.ImageIO.write(img, "png", ios)
        }
        if (ok && out.size() > 0) out.toByteArray() else null
    } catch (_: Throwable) {
        null
    }
}

private fun encodeJpeg(img: java.awt.image.BufferedImage, quality: Float): ByteArray? {
    // Flatten alpha onto a white background before JPEG encoding so ImageIO never emits corrupted channels.
    val rgb = if (img.type == java.awt.image.BufferedImage.TYPE_INT_RGB) {
        img
    } else {
        val flattened = java.awt.image.BufferedImage(img.width, img.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = flattened.createGraphics()
        try {
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, img.width, img.height)
            g.drawImage(img, 0, 0, null)
        } finally {
            g.dispose()
        }
        flattened
    }
    val writers = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg")
    if (!writers.hasNext()) {
        if (rgb !== img) rgb.flush()
        return null
    }
    val writer = writers.next()
    val out = ByteArrayOutputStream(64 * 1024)
    return try {
        javax.imageio.stream.MemoryCacheImageOutputStream(out).use { ios ->
            writer.output = ios
            val param = writer.defaultWriteParam
            if (param.canWriteCompressed()) {
                param.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = quality.coerceIn(0.1f, 1.0f)
            }
            writer.write(null, javax.imageio.IIOImage(rgb, null, null), param)
            ios.flush()
        }
        out.toByteArray()
    } catch (_: Throwable) {
        null
    } finally {
        writer.dispose()
        if (rgb !== img) rgb.flush()
    }
}

public actual suspend fun openExternalEditor(initialText: String, extension: String): String? =
    withContext(Dispatchers.IO) {
        val editorRaw = System.getenv("VISUAL")?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv("EDITOR")?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (isWindowsPlatform()) "notepad.exe" else "vi"
        val safeExt = extension.replace(Regex("[^A-Za-z0-9._-]"), "").let { clean ->
            if (clean.isEmpty() || ".." in clean) ".txt" else if (clean.startsWith('.')) clean else ".$clean"
        }
        val tmpPath = if (defaultFsSupportsPosix) {
            runCatching { Files.createTempFile("pik-edit-", safeExt, privatePosixFileAttr) }
                .getOrElse { Files.createTempFile("pik-edit-", safeExt) }
        } else {
            Files.createTempFile("pik-edit-", safeExt)
        }
        try {
            Files.writeString(tmpPath, initialText, StandardCharsets.UTF_8)
            val cmdParts = prepareExternalEditorCommand(editorRaw, tmpPath.toAbsolutePath().toString())
            val proc = try {
                ProcessBuilder(cmdParts)
                    .inheritIO()
                    .start()
            } catch (ioe: IOException) {
                throw ExternalEditorException("Could not start editor '${cmdParts.first()}': ${ioe.message}", ioe)
            }
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw ExternalEditorException("Editor '${cmdParts.first()}' exited with code $exitCode")
            }
            Files.readString(tmpPath, StandardCharsets.UTF_8)
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }

private val binaryAvailabilityCache = ConcurrentHashMap<String, Boolean>()

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = withContext(Dispatchers.IO) {
    if (binaryAvailabilityCache[binary] == false) return@withContext null
    val dir = File(cwd)
    val process = try {
        ProcessBuilder(listOf(binary) + args)
            .directory(dir)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    } catch (_: IOException) {
        if (dir.isDirectory) binaryAvailabilityCache[binary] = false
        return@withContext null
    }
    runCatching { process.outputStream.close() }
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
            runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
            return@withContext NativeSearchResult(stdout = sb.toString(), exitCode = 0)
        }
        val code = process.waitFor()
        NativeSearchResult(stdout = sb.toString(), exitCode = code)
    } catch (e: CancellationException) {
        process.destroyForcibly()
        runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
        throw e
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}

public actual suspend fun streamNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? = withContext(Dispatchers.IO) {
    if (binaryAvailabilityCache[binary] == false) return@withContext null
    val dir = File(cwd)
    val process = try {
        ProcessBuilder(listOf(binary) + args)
            .directory(dir)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    } catch (_: IOException) {
        if (dir.isDirectory) binaryAvailabilityCache[binary] = false
        return@withContext null
    }
    runCatching { process.outputStream.close() }
    binaryAvailabilityCache[binary] = true
    var stoppedEarly = false
    try {
        streamUtf8LinesBounded(
            input = process.inputStream,
            bufferSize = 65536,
            skipLines = 0,
            maxLineBytes = Int.MAX_VALUE,
        ) { line, _ ->
            ensureActive()
            val keepGoing = onLine(line)
            if (!keepGoing) {
                stoppedEarly = true
                false
            } else {
                true
            }
        }
        if (stoppedEarly) {
            process.destroyForcibly()
            runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
            return@withContext 0
        }
        process.waitFor()
    } catch (e: CancellationException) {
        process.destroyForcibly()
        runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
        throw e
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}

public actual fun detectSystemLocaleTag(): String? =
    runCatching { java.util.Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } }.getOrNull()
