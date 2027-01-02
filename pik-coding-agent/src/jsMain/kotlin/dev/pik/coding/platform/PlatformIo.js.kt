package dev.pik.coding.platform

import dev.pik.ai.util.shortHexId
import dev.pik.coding.resources.decodeFileUri
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import dev.pik.coding.resources.passthroughNormalizeImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private fun isNodeEnv(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun requireNode(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    return if (req != null) req(moduleName) else null
}

private class NodeFileSystem : FileSystem, PositionedFiles, DirectoryScanner, PersistentAppendFiles {
    private val openAppendFds = LinkedHashSet<Int>()
    private var appendExitHookRegistered = false

    private fun ensureAppendExitHook() {
        if (appendExitHookRegistered) return
        appendExitHookRegistered = true
        runCatching {
            val proc: dynamic = js("process")
            proc.once("exit") {
                val snapshot = openAppendFds.toList()
                openAppendFds.clear()
                for (fd in snapshot) {
                    runCatching { fs.closeSync(fd) }
                }
            }
        }
    }

    override fun openAppendWriter(path: String): AppendWriter {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        val fd = (fs.openSync(p, "a", 384) as Number).toInt() // 0o600
        ensureAppendExitHook()
        openAppendFds.add(fd)
        return object : AppendWriter {
            private var closed = false
            override fun append(content: String) {
                check(!closed) { "AppendWriter is closed" }
                fs.writeSync(fd, content, null, "utf8")
            }

            override fun close() {
                if (closed) return
                closed = true
                openAppendFds.remove(fd)
                runCatching { fs.closeSync(fd) }
            }
        }
    }

    override fun stamp(path: String): FileStamp {
        val stat: dynamic = fs.statSync(expandHome(path))
        return FileStamp((stat.size as Number).toLong(), (stat.mtimeMs as Number).toLong(),
            "${stat.ino}:${stat.mtimeMs}:${stat.ctimeMs}")
    }

    override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
        val fd: dynamic = fs.openSync(expandHome(path), "r")
        try {
            var pos = offset.toDouble()
            while (true) {
                val n = (fs.readSync(fd, buffer, 0, buffer.size, pos) as Number).toInt()
                if (n <= 0 || !consume(n)) break
                pos += n
            }
        } finally {
            fs.closeSync(fd)
        }
    }

    private val fs = requireNode("fs")
    private val pathMod = requireNode("path")
    private val osMod = requireNode("os")

    override fun exists(path: String): Boolean = fs.existsSync(expandHome(path)) == true

    override fun isDirectory(path: String): Boolean = runCatching {
        val p = expandHome(path)
        fs.existsSync(p) == true && fs.statSync(p).isDirectory() == true
    }.getOrDefault(false)

    override fun isFile(path: String): Boolean = runCatching {
        val p = expandHome(path)
        fs.existsSync(p) == true && fs.statSync(p).isFile() == true
    }.getOrDefault(false)

    override fun readText(path: String): String =
        fs.readFileSync(expandHome(path), "utf8").toString()

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        forEachLineBounded(path) { line, _ -> action(line) }
    }

    override fun forEachLineBounded(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int {
        val p = expandHome(path)
        val fd: dynamic = fs.openSync(p, "r")
        val skip = skipLines.coerceAtLeast(0)
        val limit = maxLineBytes.coerceAtLeast(1)
        val chunkSize = 65536
        val buf: dynamic = js("Buffer.allocUnsafe(chunkSize)")
        var pendingParts: dynamic = null
        var pendingBytes = 0
        var lineDiscarded = false
        var hasPendingLineContent = false
        var lineIdx = 0
        var stop = false
        try {
            while (!stop) {
                val n = (fs.readSync(fd, buf, 0, chunkSize, null) as Number).toInt()
                if (n <= 0) break
                var start = 0
                while (start < n) {
                    val nl = (buf.indexOf(10, start) as Number).toInt()
                    if (nl < 0 || nl >= n) break
                    val segLen = nl - start
                    if (lineIdx < skip) {
                        lineIdx++
                        hasPendingLineContent = false
                    } else if (lineDiscarded) {
                        lineDiscarded = false
                        pendingParts = null
                        pendingBytes = 0
                        hasPendingLineContent = false
                    } else {
                        val totalRawBytes = pendingBytes.toLong() + segLen
                        lineIdx++
                        hasPendingLineContent = false
                        if (totalRawBytes > limit.toLong() + 1L) {
                            // Even after optional trailing '\r', line exceeds limit
                            pendingParts = null
                            pendingBytes = 0
                            if (!action("", true)) {
                                stop = true
                                break
                            }
                        } else if (pendingParts == null) {
                            val end = if (nl > start && (buf[nl - 1] as Int) == 13) nl - 1 else nl
                            if (end - start > limit) {
                                if (!action("", true)) {
                                    stop = true
                                    break
                                }
                            } else {
                                val line: String = buf.toString("utf8", start, end).toString()
                                if (!action(line, false)) {
                                    stop = true
                                    break
                                }
                            }
                        } else {
                            if (nl > start) {
                                val tail: dynamic = buf.subarray(start, nl)
                                pendingParts.push(tail)
                            }
                            val combined: dynamic = js("Buffer.concat(pendingParts)")
                            pendingParts = null
                            pendingBytes = 0
                            val cLen = (combined.length as Number).toInt()
                            val end = if (cLen > 0 && (combined[cLen - 1] as Int) == 13) cLen - 1 else cLen
                            if (end > limit) {
                                if (!action("", true)) {
                                    stop = true
                                    break
                                }
                            } else {
                                val line: String = combined.toString("utf8", 0, end).toString()
                                if (!action(line, false)) {
                                    stop = true
                                    break
                                }
                            }
                        }
                    }
                    start = nl + 1
                }
                if (!stop && start < n) {
                    val remLen = n - start
                    hasPendingLineContent = true
                    if (lineIdx >= skip && !lineDiscarded) {
                        if (pendingBytes.toLong() + remLen.toLong() > limit.toLong()) {
                            pendingParts = null
                            pendingBytes = 0
                            lineIdx++
                            if (!action("", true)) {
                                stop = true
                            } else {
                                lineDiscarded = true
                            }
                        } else {
                            val rem: dynamic = js("Buffer.from(buf.subarray(start, n))")
                            if (pendingParts == null) {
                                pendingParts = js("[rem]")
                            } else {
                                pendingParts.push(rem)
                            }
                            pendingBytes += remLen
                        }
                    }
                }
            }
            if (!stop && hasPendingLineContent && !lineDiscarded) {
                if (lineIdx < skip) {
                    lineIdx++
                } else if (pendingParts != null) {
                    lineIdx++
                    val combined: dynamic = js("Buffer.concat(pendingParts)")
                    val cLen = (combined.length as Number).toInt()
                    if (cLen > 0) {
                        val end = if ((combined[cLen - 1] as Int) == 13) cLen - 1 else cLen
                        if (end > limit) {
                            action("", true)
                        } else {
                            action(combined.toString("utf8", 0, end).toString(), false)
                        }
                    }
                }
            }
        } finally {
            runCatching { fs.closeSync(fd) }
        }
        return lineIdx
    }

    override fun readBytes(path: String): ByteArray {
        val buf: dynamic = fs.readFileSync(expandHome(path))
        val len = (buf.length as Number).toInt()
        if (len == 0) return ByteArray(0)
        val out = ByteArray(len)
        js("out.set(new Int8Array(buf.buffer, buf.byteOffset, buf.byteLength))")
        return out
    }

    override fun writeText(path: String, content: String) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        fs.writeFileSync(p, content, "utf8")
    }

    override fun writePrivateText(path: String, content: String) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        val tmp = "$p.${shortHexId(6)}.tmp"
        try {
            fs.writeFileSync(tmp, content, js("{ encoding: 'utf8', mode: 0o600, flag: 'wx' }"))
            fs.renameSync(tmp, p)
        } catch (t: Throwable) {
            runCatching { fs.unlinkSync(tmp) }
            throw t
        }
    }

    override fun writeAtomicText(path: String, content: String) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        val tmp = "$p.${shortHexId(6)}.tmp"
        try {
            fs.writeFileSync(tmp, content, js("{ encoding: 'utf8', flag: 'wx' }"))
            fs.renameSync(tmp, p)
        } catch (t: Throwable) {
            runCatching { fs.unlinkSync(tmp) }
            throw t
        }
    }

    override fun delete(path: String): Boolean {
        val p = expandHome(path)
        if (!exists(p)) return false
        return try {
            if (isDirectory(p)) {
                fs.rmdirSync(p)
            } else {
                fs.unlinkSync(p)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        val u8: dynamic = js("new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)")
        fs.writeFileSync(p, u8)
    }

    override fun appendText(path: String, content: String) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        fs.appendFileSync(p, content, "utf8")
    }

    override fun mkdirs(path: String) {
        fs.mkdirSync(expandHome(path), js("{ recursive: true }"))
    }

    override fun listDirWithMetadata(path: String): List<DirEntryMeta> {
        val p = expandHome(path)
        if (!isDirectory(p)) return emptyList()
        val entries: dynamic = fs.readdirSync(p, js("{ withFileTypes: true }"))
        val len = entries.length as Int
        val out = ArrayList<DirEntryMeta>(len)
        for (i in 0 until len) {
            val e = entries[i]
            val name = e.name.toString()
            val full = pathMod.resolve(p, name).toString()
            val isLink = e.isSymbolicLink() == true
            val isDir = if (isLink) isDirectory(full) else e.isDirectory() == true
            out += DirEntryMeta(
                name = name,
                path = full,
                isDirectory = isDir,
                isSymbolicLink = isLink,
            )
        }
        return out
    }

    override fun listDir(path: String): List<DirEntry> =
        listDirWithMetadata(path).map { DirEntry(name = it.name, path = it.path, isDirectory = it.isDirectory) }

    override fun fileSize(path: String): Long =
        (fs.statSync(expandHome(path)).size as Number).toLong()

    override fun lastModifiedMs(path: String): Long =
        (fs.statSync(expandHome(path)).mtimeMs as Number).toLong()

    override fun resolve(base: String, child: String): String =
        pathMod.resolve(expandHome(base), expandHome(child)).toString()

    override fun normalize(path: String): String =
        pathMod.resolve(expandHome(path)).toString()

    override fun realPath(path: String): String {
        val expanded = expandHome(path)
        return runCatching { fs.realpathSync(expanded).toString() }
            .getOrElse { pathMod.resolve(expanded).toString() }
    }

    override fun parent(path: String): String? {
        val resolved = pathMod.resolve(expandHome(path)).toString()
        val dir = pathMod.dirname(resolved).toString()
        return if (dir == resolved) null else dir
    }

    override fun fileName(path: String): String =
        pathMod.basename(path).toString()

    override fun createTempFile(prefix: String, suffix: String): String {
        val tmp = osMod.tmpdir().toString()
        val safePrefix = sanitizeTempFileComponent(prefix, "pik-")
        val safeSuffix = sanitizeTempFileComponent(suffix, ".tmp", allowLeadingDot = true)
        var lastErr: Throwable? = null
        repeat(8) {
            val p = pathMod.join(tmp, "$safePrefix${shortHexId(6)}$safeSuffix").toString()
            try {
                fs.writeFileSync(p, "", js("{ encoding: 'utf8', mode: 0o600, flag: 'wx' }"))
                return p
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException("Cannot create private temp file", lastErr)
    }

    private fun expandHome(path: String): String {
        val home = userHomeDir()
        return when {
            path == "~" -> home
            path.startsWith("~/") || path.startsWith("~\\") -> pathMod.join(home, path.substring(2)).toString()
            else -> path
        }
    }
}

private class NodeProcessExecutor : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runNodeProcess(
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
    ): ProcessResult = runNodeProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        shellKind = shell,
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
    ): ProcessResult = runNodeProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        shellKind = shell,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    override suspend fun executeDirect(
        binary: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long?,
    ): ProcessResult {
        require(binary.isNotBlank() && '\u0000' !in binary && '\n' !in binary && '\r' !in binary) {
            "Invalid executable name for executeDirect"
        }
        for (a in args) require('\u0000' !in a) { "NUL byte not permitted in executeDirect arguments" }
        return runNodeProcessDirect(
            executable = binary,
            execArgs = args.toTypedArray(),
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = null,
            createSpillFile = null,
            onOutputChunk = {},
            maxSpillBytes = DEFAULT_MAX_SPILL_BYTES,
        )
    }

    private suspend fun runNodeProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        shellKind: ShellKind = ShellKind.AUTO,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult {
        val isWin = isWindowsPlatform()
        val usePowerShell = shellKind == ShellKind.POWERSHELL || (isWin && shellKind == ShellKind.AUTO)
        val shell = when {
            usePowerShell -> if (isWin) "powershell.exe" else "pwsh"
            isWin -> "powershell.exe"
            else -> "/bin/sh"
        }
        val args = if (usePowerShell || isWin) {
            arrayOf("-NoProfile", "-NonInteractive", "-Command", command)
        } else {
            arrayOf("-c", command)
        }
        return runNodeProcessDirect(
            executable = shell,
            execArgs = args,
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = maxTailBytes,
            createSpillFile = createSpillFile,
            onOutputChunk = onOutputChunk,
            maxSpillBytes = maxSpillBytes,
        )
    }

    private suspend fun runNodeProcessDirect(
        executable: String,
        execArgs: Array<String>,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = coroutineScope {
        val cp = requireNode("child_process")
            ?: return@coroutineScope ProcessResult(output = "child_process unavailable", exitCode = 1)
        val fs = requireNode("fs")
        val isWin = isWindowsPlatform()
        val opts: dynamic = js("{}")
        opts.cwd = cwd
        opts.stdio = arrayOf("ignore", "pipe", "pipe")
        opts.windowsHide = true
        if (!isWin) opts.detached = true

        val child = cp.spawn(executable, execArgs, opts)
        val sdMod: dynamic = requireNode("string_decoder")
        val stdoutDecoder: dynamic = if (sdMod != null) js("new sdMod.StringDecoder('utf8')") else null
        val stderrDecoder: dynamic = if (sdMod != null) js("new sdMod.StringDecoder('utf8')") else null
        val unboundedOutput = if (maxTailBytes == null) StringBuilder() else null
        val tailChunks = if (maxTailBytes != null) ArrayDeque<String>() else null
        val tailChunkBytes = if (maxTailBytes != null) ArrayDeque<Int>() else null
        var tailBytesCount = 0
        val tailLimit = (maxTailBytes ?: 0) + 8192
        var totalBytes = 0L
        var totalNewlines = 0
        var spillPath: String? = null
        var spillFd: dynamic = null
        var spillBytesWritten = 0L
        var spillCapped = false
        val effectiveMaxSpill = maxSpillBytes.coerceAtLeast(0L)
        val chunkChannel = Channel<String>(Channel.UNLIMITED)
        var pendingPreviewBytes = 0
        var streamPaused = false
        val maxPreviewBufferBytes = 256 * 1024
        val done = CompletableDeferred<Int?>()

        fun writeBoundedJsSpill(fd: dynamic, chunk: String, chunkByteLen: Int) {
            if (spillCapped) return
            val remaining = effectiveMaxSpill - spillBytesWritten
            if (remaining <= 0L) {
                spillCapped = true
                runCatching { fs.writeSync(fd, "\n... [spill truncated at $effectiveMaxSpill bytes]\n") }
                runCatching { fs.closeSync(fd) }
                spillFd = null
                return
            }
            if (chunkByteLen.toLong() <= remaining) {
                runCatching { fs.writeSync(fd, chunk) }
                spillBytesWritten += chunkByteLen.toLong()
            } else {
                val slice = chunk.encodeToByteArray().copyOf(remaining.toInt()).decodeToString()
                runCatching { fs.writeSync(fd, slice) }
                spillBytesWritten += remaining
                spillCapped = true
                runCatching { fs.writeSync(fd, "\n... [spill truncated at $effectiveMaxSpill bytes]\n") }
                runCatching { fs.closeSync(fd) }
                spillFd = null
            }
        }

        fun recordChunk(text: String, rawByteLen: Int = -1) {
            if (text.isEmpty()) return
            for (c in text) {
                if (c == '\n') totalNewlines++
            }
            if (unboundedOutput != null) {
                unboundedOutput.append(text)
                return
            }
            val byteLen = if (rawByteLen >= 0) rawByteLen else text.encodeToByteArray().size
            totalBytes += byteLen.toLong()
            if (spillFd != null) {
                writeBoundedJsSpill(spillFd, text, byteLen)
            } else if (!spillCapped && fs != null && maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null && effectiveMaxSpill > 0L) {
                val path = createSpillFile()
                spillPath = path
                registerSpillFileForCleanup(path) { old -> runCatching { fs.unlinkSync(old) } }
                spillFd = runCatching { fs.openSync(path, "w") }.getOrNull()
                if (spillFd != null) {
                    for (prev in tailChunks!!) {
                        val activeFd = spillFd ?: break
                        writeBoundedJsSpill(activeFd, prev, prev.encodeToByteArray().size)
                    }
                    if (spillFd != null) {
                        writeBoundedJsSpill(spillFd, text, byteLen)
                    }
                }
            }
            tailChunks!!.addLast(text)
            tailChunkBytes!!.addLast(byteLen)
            tailBytesCount += byteLen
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

        val stdoutPendingBytes = IntArray(1)
        val stderrPendingBytes = IntArray(1)

        fun handleStreamData(data: dynamic, decoder: dynamic, pendingRawBytes: IntArray) {
            val rawLen = (data?.length as? Number)?.toInt() ?: -1
            val text: String = if (decoder != null) decoder.write(data).toString() else data.toString()
            if (text.isEmpty()) {
                if (rawLen > 0) pendingRawBytes[0] += rawLen
                return
            }
            val effectiveRawLen = if (rawLen >= 0) rawLen + pendingRawBytes[0] else -1
            pendingRawBytes[0] = 0
            recordChunk(text, effectiveRawLen)
            val sendRes = chunkChannel.trySend(text)
            if (sendRes.isSuccess) {
                // Track UTF-16 char length on BOTH enqueue and dequeue so multi-byte CJK/emoji output
                // can never cause monotonic byte/char drift that permanently leaves streams paused.
                pendingPreviewBytes += text.length
                if (!streamPaused && pendingPreviewBytes >= maxPreviewBufferBytes) {
                    streamPaused = true
                    runCatching { child.stdout?.pause() }
                    runCatching { child.stderr?.pause() }
                }
            }
        }

        val consumerJob = launch {
            try {
                for (c in chunkChannel) {
                    onOutputChunk(c)
                    pendingPreviewBytes = (pendingPreviewBytes - c.length).coerceAtLeast(0)
                    if (streamPaused && pendingPreviewBytes <= maxPreviewBufferBytes / 4) {
                        streamPaused = false
                        runCatching { child.stdout?.resume() }
                        runCatching { child.stderr?.resume() }
                    }
                }
            } finally {
                if (streamPaused) {
                    streamPaused = false
                    runCatching { child.stdout?.resume() }
                    runCatching { child.stderr?.resume() }
                }
            }
        }

        child.stdout.on("data") { data: dynamic -> handleStreamData(data, stdoutDecoder, stdoutPendingBytes) }
        child.stderr.on("data") { data: dynamic -> handleStreamData(data, stderrDecoder, stderrPendingBytes) }
        child.on("error") { err: dynamic ->
            val msg = err?.message?.toString() ?: err.toString()
            recordChunk(msg)
            chunkChannel.trySend(msg)
            chunkChannel.close()
            done.complete(1)
        }
        child.on("close") { code: dynamic ->
            if (stdoutDecoder != null) {
                val tail = stdoutDecoder.end().toString()
                val carry = stdoutPendingBytes[0]
                stdoutPendingBytes[0] = 0
                if (tail.isNotEmpty()) {
                    recordChunk(tail, if (carry > 0) carry else -1)
                    chunkChannel.trySend(tail)
                }
            }
            if (stderrDecoder != null) {
                val tail = stderrDecoder.end().toString()
                val carry = stderrPendingBytes[0]
                stderrPendingBytes[0] = 0
                if (tail.isNotEmpty()) {
                    recordChunk(tail, if (carry > 0) carry else -1)
                    chunkChannel.trySend(tail)
                }
            }
            chunkChannel.close()
            done.complete(if (code == null || code == undefined) null else (code as Number).toInt())
        }

        try {
            val code = if (timeoutMs != null && timeoutMs > 0L) {
                withTimeout(timeoutMs) { done.await() }
            } else {
                done.await()
            }
            consumerJob.join()
            val outStr = assembleOutput()
            val linesCount = if (totalBytes == 0L && outStr.isEmpty()) 0 else totalNewlines + 1
            ProcessResult(
                output = outStr,
                exitCode = code,
                truncated = spillPath != null,
                totalBytes = if (maxTailBytes != null) totalBytes else -1L,
                totalLines = if (maxTailBytes != null) linesCount else -1,
                fullOutputPath = spillPath,
            )
        } catch (_: TimeoutCancellationException) {
            killNodeProcessTree(child)
            chunkChannel.close()
            consumerJob.join()
            val outStr = assembleOutput()
            val linesCount = if (totalBytes == 0L && outStr.isEmpty()) 0 else totalNewlines + 1
            ProcessResult(
                output = outStr,
                exitCode = null,
                timedOut = true,
                truncated = spillPath != null,
                totalBytes = if (maxTailBytes != null) totalBytes else -1L,
                totalLines = if (maxTailBytes != null) linesCount else -1,
                fullOutputPath = spillPath,
            )
        } catch (e: CancellationException) {
            killNodeProcessTree(child)
            chunkChannel.close()
            consumerJob.cancel()
            throw e
        } finally {
            if (spillFd != null && fs != null) {
                runCatching { fs.closeSync(spillFd) }
            }
        }
    }
}

private fun killNodeProcessTree(child: dynamic) {
    val pid = (child?.pid as? Number)?.toInt()
    if (pid != null && pid > 0) {
        val isWin = runCatching { js("process.platform === 'win32'").unsafeCast<Boolean>() }.getOrDefault(false)
        if (isWin) {
            val cp = requireNode("child_process")
            if (cp != null) {
                runCatching {
                    val opts: dynamic = js("({})")
                    opts.stdio = "ignore"
                    opts.windowsHide = true
                    cp.spawnSync("taskkill", arrayOf("/pid", pid.toString(), "/T", "/F"), opts)
                }
            }
        } else {
            val proc: dynamic = js("process")
            runCatching { proc.kill(-pid, "SIGKILL") }
        }
    }
    runCatching { child.kill("SIGKILL") }
}

private val browserFallbackFs = InMemoryFileSystem()
private val nodeFs by lazy { NodeFileSystem() }
private val nodeExec by lazy { NodeProcessExecutor() }
private val browserUnsupportedExec = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = ProcessResult(
        output = "Subprocess execution is not supported in browser JavaScript.",
        exitCode = 1,
    )
}

public actual fun defaultFileSystem(): FileSystem =
    if (isNodeEnv()) nodeFs else browserFallbackFs

public actual fun defaultProcessExecutor(): ProcessExecutor =
    if (isNodeEnv()) nodeExec else browserUnsupportedExec

public actual fun currentWorkingDir(): String {
    if (!isNodeEnv()) return "/workspace"
    return runCatching { js("process.cwd()").toString() }.getOrDefault("/workspace")
}

public actual fun userHomeDir(): String {
    if (!isNodeEnv()) return "/home"
    val osMod = requireNode("os") ?: return "/home"
    return runCatching { osMod.homedir().toString() }.getOrDefault("/home")
}

public actual fun isWindowsPlatform(): Boolean {
    if (!isNodeEnv()) return false
    return runCatching { js("process.platform").toString() == "win32" }.getOrDefault(false)
}

internal actual fun ioDispatcher(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default

public actual fun copyToClipboard(text: String): Boolean {
    if (!isNodeEnv()) return false
    val cp = requireNode("child_process") ?: return false
    val platform = runCatching { js("process.platform").toString() }.getOrDefault("")
    val cmdAndArgs: Pair<String, Array<String>> = when (platform) {
        "win32" -> "clip" to emptyArray()
        "darwin" -> "pbcopy" to emptyArray()
        else -> "xclip" to arrayOf("-selection", "clipboard")
    }
    return runCatching {
        val opts = js("{}")
        opts.input = text
        opts.encoding = "utf8"
        val res = cp.spawnSync(cmdAndArgs.first, cmdAndArgs.second, opts)
        (res.status as? Number)?.toInt() == 0
    }.getOrDefault(false)
}

private fun nodeSpawnReadBytes(cmd: String, args: Array<String>): ByteArray? {
    val cp = requireNode("child_process") ?: return null
    return runCatching {
        val opts = js("{}")
        opts.timeout = 4000
        opts.maxBuffer = 20 * 1024 * 1024
        opts.windowsHide = true
        val res = cp.spawnSync(cmd, args, opts)
        if ((res.status as? Number)?.toInt() != 0) return@runCatching null
        val stdout: dynamic = res.stdout ?: return@runCatching null
        val len = (stdout.length as? Number)?.toInt() ?: return@runCatching null
        if (len <= 0) return@runCatching null
        val out = ByteArray(len)
        js("out.set(new Int8Array(stdout.buffer, stdout.byteOffset, stdout.byteLength))")
        out
    }.getOrNull()
}

private fun nodeSpawnReadText(cmd: String, args: Array<String>): String? =
    nodeSpawnReadBytes(cmd, args)?.decodeToString()?.takeIf { it.isNotEmpty() }

public actual suspend fun readClipboard(): ClipboardPayload? {
    if (!isNodeEnv()) return null
    val platform = runCatching { js("process.platform").toString() }.getOrDefault("")
    return when (platform) {
        "win32" -> {
            val fsMod = requireNode("fs")
            val osMod = requireNode("os")
            val pathMod = requireNode("path")
            val tmpPath = if (fsMod != null && osMod != null && pathMod != null) {
                pathMod.join(osMod.tmpdir(), "pik-clip-${shortHexId(8)}.png").toString()
            } else {
                null
            }
            try {
                val escaped = tmpPath?.replace("'", "''").orEmpty()
                val saveImg = if (escaped.isNotEmpty()) {
                    "if (${'$'}img) { ${'$'}img.Save('$escaped', [System.Drawing.Imaging.ImageFormat]::Png) }"
                } else {
                    ""
                }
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
                    if (${'$'}hasImg) { ${'$'}img = [System.Windows.Forms.Clipboard]::GetImage(); $saveImg }
                    if (${'$'}hasText) {
                        [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
                        Write-Output '__PI_CLIP_TEXT__'
                        [Console]::Out.Write([System.Windows.Forms.Clipboard]::GetText())
                    } elseif (${'$'}hasImg) {
                        Write-Output '__PI_CLIP_IMG__'
                    }
                """.trimIndent()
                val out = nodeSpawnReadText("powershell.exe", arrayOf("-NoProfile", "-NonInteractive", "-Sta", "-Command", script)).orEmpty()
                val imgBytes = if (tmpPath != null && fsMod != null && runCatching { fsMod.existsSync(tmpPath) == true }.getOrDefault(false)) {
                    runCatching {
                        val buf: dynamic = fsMod.readFileSync(tmpPath)
                        val len = (buf.length as Number).toInt()
                        if (len > 0) {
                            val out = ByteArray(len)
                            js("out.set(new Int8Array(buf.buffer, buf.byteOffset, buf.byteLength))")
                            out
                        } else {
                            null
                        }
                    }.getOrNull()
                } else {
                    null
                }
                val clipImg = imgBytes?.let { ClipboardImage(it, "image/png") }
                when {
                    out.startsWith("__PI_CLIP_FILES__") -> {
                        val paths = out.lineSequence().drop(1).map { it.trim() }.filter { it.isNotEmpty() }.toList()
                        ClipboardPayload(filePaths = paths).takeUnless { it.isEmpty }
                    }
                    out.startsWith("__PI_CLIP_TEXT__") -> {
                        val nl = out.indexOf('\n')
                        val txt = if (nl >= 0) out.substring(nl + 1) else ""
                        ClipboardPayload(image = clipImg, text = txt.ifEmpty { null }).takeUnless { it.isEmpty }
                    }
                    clipImg != null -> ClipboardPayload(image = clipImg)
                    else -> null
                }
            } finally {
                if (tmpPath != null && fsMod != null) runCatching { fsMod.unlinkSync(tmpPath) }
            }
        }
        "darwin" -> {
            val text = nodeSpawnReadText("pbpaste", emptyArray())
            ClipboardPayload(text = text).takeUnless { it.isEmpty }
        }
        else -> {
            val isWayland = runCatching { js("Boolean(process.env && process.env.WAYLAND_DISPLAY)").unsafeCast<Boolean>() }.getOrDefault(false)
            val mimes = listOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")
            if (isWayland) {
                val types = nodeSpawnReadText("wl-paste", arrayOf("--list-types"))
                    ?.lineSequence()?.map { it.trim().lowercase() }?.toSet().orEmpty()
                val files = if ("text/uri-list" in types) {
                    nodeSpawnReadText("wl-paste", arrayOf("--type", "text/uri-list", "--no-newline"))
                        ?.lineSequence()?.map { it.trim() }?.filter { it.startsWith("file://", true) }
                        ?.map(::decodeFileUri)?.toList().orEmpty()
                } else emptyList()
                val imgMime = if (files.isEmpty()) mimes.firstOrNull { it in types } else null
                val img = imgMime?.let { m -> nodeSpawnReadBytes("wl-paste", arrayOf("--type", m, "--no-newline"))?.let { ClipboardImage(it, m) } }
                val txt = nodeSpawnReadText("wl-paste", arrayOf("--no-newline"))
                val payload = ClipboardPayload(filePaths = files, image = img, text = txt)
                if (!payload.isEmpty) return payload
            }
            val targets = nodeSpawnReadText("xclip", arrayOf("-selection", "clipboard", "-t", "TARGETS", "-o"))
                ?.lineSequence()?.map { it.trim().lowercase() }?.toSet().orEmpty()
            val files = if ("text/uri-list" in targets) {
                nodeSpawnReadText("xclip", arrayOf("-selection", "clipboard", "-t", "text/uri-list", "-o"))
                    ?.lineSequence()?.map { it.trim() }?.filter { it.startsWith("file://", true) }
                    ?.map(::decodeFileUri)?.toList().orEmpty()
            } else emptyList()
            val imgMime = if (files.isEmpty()) mimes.firstOrNull { it in targets } else null
            val img = imgMime?.let { m ->
                nodeSpawnReadBytes("xclip", arrayOf("-selection", "clipboard", "-t", m, "-o"))
                    ?.takeIf { detectImageMimeTypeFromBytes(it) != null }
                    ?.let { ClipboardImage(it, m) }
            }
            val txt = nodeSpawnReadText("xclip", arrayOf("-selection", "clipboard", "-o"))
                ?: nodeSpawnReadText("xsel", arrayOf("--clipboard", "--output"))
            ClipboardPayload(filePaths = files, image = img, text = txt).takeUnless { it.isEmpty }
        }
    }
}

public actual fun normalizeImageForModel(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int,
    maxBytes: Int,
): ProcessedImage? = passthroughNormalizeImage(bytes, mimeType, maxDimension, maxBytes)

public actual suspend fun openExternalEditor(initialText: String, extension: String): String? {
    if (!isNodeEnv()) return null
    val cp = requireNode("child_process") ?: return null
    val fs = requireNode("fs") ?: return null
    val osMod = requireNode("os") ?: return null
    val pathMod = requireNode("path") ?: return null
    val env = js("process.env")
    val editor = (env.VISUAL as? String)?.takeIf { it.isNotBlank() }
        ?: (env.EDITOR as? String)?.takeIf { it.isNotBlank() }
        ?: if (isWindowsPlatform()) "notepad.exe" else "vi"
    val safeExt = extension.replace(Regex("[^A-Za-z0-9._-]"), "").let { clean ->
        if (clean.isEmpty() || ".." in clean) ".txt" else if (clean.startsWith('.')) clean else ".$clean"
    }
    val tmp = pathMod.join(osMod.tmpdir().toString(), "pik-edit-${shortHexId(6)}$safeExt").toString()
    return try {
        fs.writeFileSync(tmp, initialText, js("{ encoding: 'utf8', mode: 0o600, flag: 'wx' }"))
        val cmdParts = prepareExternalEditorCommand(editor, tmp)
        val res = cp.spawnSync(cmdParts.first(), cmdParts.drop(1).toTypedArray(), js("{ stdio: 'inherit' }"))
        if (res.error != null) {
            throw ExternalEditorException("Could not start editor '${cmdParts.first()}': ${res.error.message}")
        }
        val status = (res.status as? Number)?.toInt()
        if (status != 0) {
            throw ExternalEditorException("Editor '${cmdParts.first()}' exited with code ${status ?: -1}")
        }
        fs.readFileSync(tmp, "utf8").toString()
    } finally {
        runCatching { fs.unlinkSync(tmp) }
    }
}

private val jsBinaryAvailabilityCache = HashMap<String, Boolean>()

private fun createUtf8StringDecoder(sdMod: dynamic): dynamic = js("new sdMod.StringDecoder('utf8')")

private fun isNodeChildAlive(child: dynamic): Boolean =
    child != null && child.exitCode == null && child.signalCode == null

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? {
    if (!isNodeEnv()) return null
    if (jsBinaryAvailabilityCache[binary] == false) return null
    val cp = requireNode("child_process") ?: return null
    val isWin = isWindowsPlatform()
    val opts: dynamic = js("({})")
    if (cwd.isNotBlank()) opts.cwd = cwd
    opts.stdio = arrayOf("ignore", "pipe", "ignore")
    opts.windowsHide = true
    if (!isWin) opts.detached = true

    val child = try {
        cp.spawn(binary, args.toTypedArray(), opts)
    } catch (_: Throwable) {
        if (cwd.isBlank() || defaultFileSystem().isDirectory(cwd)) jsBinaryAvailabilityCache[binary] = false
        return null
    }
    val sdMod: dynamic = requireNode("string_decoder")
    val decoder: dynamic = if (sdMod != null) createUtf8StringDecoder(sdMod) else null
    val sb = StringBuilder()
    var bytesAcc = 0
    var capped = false
    val result = CompletableDeferred<NativeSearchResult?>()

    child.stdout.on("error") { _: dynamic -> }
    child.stdout.on("data") { data: dynamic ->
        if (capped || result.isCompleted) return@on
        val rawLen = (data?.length as? Number)?.toInt() ?: 0
        val text: String = if (decoder != null) decoder.write(data).toString() else data.toString()
        if (text.isNotEmpty()) {
            sb.append(text)
            bytesAcc += if (rawLen > 0) rawLen else text.length
            if (bytesAcc >= maxOutputBytes) {
                capped = true
                if (isNodeChildAlive(child)) killNodeProcessTree(child)
                result.complete(NativeSearchResult(stdout = sb.toString(), exitCode = 0))
            }
        }
    }
    child.on("error") { err: dynamic ->
        val code = err?.code?.toString()
        if (code == "ENOENT" && (cwd.isBlank() || defaultFileSystem().isDirectory(cwd))) {
            jsBinaryAvailabilityCache[binary] = false
        }
        result.complete(null)
    }
    child.on("close") { code: dynamic ->
        if (result.isCompleted) return@on
        jsBinaryAvailabilityCache[binary] = true
        if (decoder != null) {
            val tail = decoder.end().toString()
            if (tail.isNotEmpty()) sb.append(tail)
        }
        val exitCode = if (code == null || code == undefined) 1 else (code as Number).toInt()
        result.complete(NativeSearchResult(stdout = sb.toString(), exitCode = exitCode))
    }

    return try {
        result.await()
    } catch (e: CancellationException) {
        if (isNodeChildAlive(child)) killNodeProcessTree(child)
        throw e
    }
}

public actual suspend fun streamNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? {
    if (!isNodeEnv()) return null
    if (jsBinaryAvailabilityCache[binary] == false) return null
    val cp = requireNode("child_process") ?: return null
    val isWin = isWindowsPlatform()
    val opts: dynamic = js("({})")
    if (cwd.isNotBlank()) opts.cwd = cwd
    opts.stdio = arrayOf("ignore", "pipe", "ignore")
    opts.windowsHide = true
    if (!isWin) opts.detached = true

    val child = try {
        cp.spawn(binary, args.toTypedArray(), opts)
    } catch (_: Throwable) {
        if (cwd.isBlank() || defaultFileSystem().isDirectory(cwd)) jsBinaryAvailabilityCache[binary] = false
        return null
    }
    val sdMod: dynamic = requireNode("string_decoder")
    val decoder: dynamic = if (sdMod != null) createUtf8StringDecoder(sdMod) else null
    val pending = StringBuilder()
    var stoppedEarly = false
    val result = CompletableDeferred<Int?>()

    fun emitLines(text: String) {
        if (stoppedEarly || text.isEmpty()) return
        var start = 0
        val len = text.length
        while (start < len && !stoppedEarly) {
            val nl = text.indexOf('\n', start)
            if (nl < 0) {
                pending.append(text, start, len)
                return
            }
            val line = if (pending.isEmpty()) {
                val end = if (nl > start && text[nl - 1] == '\r') nl - 1 else nl
                text.substring(start, end)
            } else {
                if (nl > start) pending.append(text, start, nl)
                val pLen = pending.length
                val end = if (pLen > 0 && pending[pLen - 1] == '\r') pLen - 1 else pLen
                val built = pending.substring(0, end)
                pending.clear()
                built
            }
            if (!onLine(line)) {
                stoppedEarly = true
                if (isNodeChildAlive(child)) killNodeProcessTree(child)
                result.complete(0)
                return
            }
            start = nl + 1
        }
    }

    child.stdout.on("error") { _: dynamic -> }
    child.stdout.on("data") { data: dynamic ->
        if (stoppedEarly || result.isCompleted) return@on
        val text: String = if (decoder != null) decoder.write(data).toString() else data.toString()
        emitLines(text)
    }
    child.on("error") { err: dynamic ->
        val code = err?.code?.toString()
        if (code == "ENOENT" && (cwd.isBlank() || defaultFileSystem().isDirectory(cwd))) {
            jsBinaryAvailabilityCache[binary] = false
        }
        result.complete(null)
    }
    child.on("close") { code: dynamic ->
        if (result.isCompleted) return@on
        jsBinaryAvailabilityCache[binary] = true
        if (!stoppedEarly) {
            if (decoder != null) {
                val tail = decoder.end().toString()
                if (tail.isNotEmpty()) emitLines(tail)
            }
            if (!stoppedEarly && pending.isNotEmpty()) {
                val pLen = pending.length
                val end = if (pLen > 0 && pending[pLen - 1] == '\r') pLen - 1 else pLen
                val line = pending.substring(0, end)
                pending.clear()
                if (!onLine(line)) {
                    stoppedEarly = true
                    result.complete(0)
                    return@on
                }
            }
        }
        val exitCode = if (stoppedEarly) 0 else if (code == null || code == undefined) 1 else (code as Number).toInt()
        result.complete(exitCode)
    }

    return try {
        result.await()
    } catch (e: CancellationException) {
        if (isNodeChildAlive(child)) killNodeProcessTree(child)
        throw e
    }
}

public actual fun detectSystemLocaleTag(): String? = runCatching {
    (js("Intl.DateTimeFormat().resolvedOptions().locale") as? String)?.takeIf { it.isNotBlank() }
}.getOrNull()
