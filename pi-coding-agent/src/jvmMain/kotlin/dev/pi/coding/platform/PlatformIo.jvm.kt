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

private class JvmFileSystem : FileSystem, PositionedFiles, DirectoryScanner {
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
            try {
                val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                Files.createFile(tmp, attrs)
            } catch (_: UnsupportedOperationException) {
                Files.createFile(tmp)
            }
            Files.writeString(
                tmp,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
            try {
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING)
            }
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
        val rawPrefix = sanitizeTempFileComponent(prefix, "pi-")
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
        shell: ShellKind,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        shell = shell,
        onOutputChunk = onOutputChunk,
    )

    private suspend fun runProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        shell: ShellKind = ShellKind.AUTO,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.IO) {
        coroutineScope {
            ensureActive()
            val cmdList = resolveJvmShellCommand(command, shell)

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

private val cachedGitBashPath: String? by lazy { detectWindowsGitBash() }
private val cachedPwshExecutable: String by lazy { detectPowerShellExecutable() }

internal fun detectWindowsGitBash(): String? {
    if (!isWindowsPlatform()) return null
    val envShell = System.getenv("PI_SHELL")?.trim()?.takeIf { it.isNotEmpty() }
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
                val custom = System.getenv("PI_SHELL")?.trim()?.takeIf { it.isNotEmpty() && File(it).canExecute() }
                listOf(custom ?: "/bin/sh", "-c", command)
            }
        }
        ShellKind.AUTO -> {
            if (isWindowsPlatform()) {
                val custom = System.getenv("PI_SHELL")?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }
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

public actual suspend fun openExternalEditor(initialText: String, extension: String): String? =
    withContext(Dispatchers.IO) {
        val editorRaw = System.getenv("VISUAL")?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv("EDITOR")?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (isWindowsPlatform()) "notepad.exe" else "vi"
        val tmpPath = Files.createTempFile("pi-edit-", extension)
        try {
            Files.writeString(tmpPath, initialText, StandardCharsets.UTF_8)
            val cmdParts = splitEditorCommand(editorRaw) + tmpPath.toAbsolutePath().toString()
            val proc = ProcessBuilder(cmdParts)
                .inheritIO()
                .start()
            val exitCode = proc.waitFor()
            if (exitCode != 0) return@withContext null
            Files.readString(tmpPath, StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }

private fun splitEditorCommand(raw: String): List<String> {
    val parts = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (ch in raw) {
        when {
            quote != null -> {
                if (ch == quote) quote = null else cur.append(ch)
            }
            ch == '"' || ch == '\'' -> quote = ch
            ch.isWhitespace() -> if (cur.isNotEmpty()) {
                parts += cur.toString()
                cur.clear()
            }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) parts += cur.toString()
    return parts.ifEmpty { listOf(raw) }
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
