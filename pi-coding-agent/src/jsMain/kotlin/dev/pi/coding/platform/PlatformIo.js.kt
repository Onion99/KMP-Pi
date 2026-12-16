package dev.pi.coding.platform

import dev.pi.ai.util.shortHexId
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

private class NodeFileSystem : FileSystem {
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
        val p = expandHome(path)
        val fd: dynamic = fs.openSync(p, "r")
        val chunkSize = 65536
        val buf: dynamic = js("Buffer.allocUnsafe(chunkSize)")
        var pending: dynamic = null
        var stop = false
        try {
            while (!stop) {
                val n = (fs.readSync(fd, buf, 0, chunkSize, null) as Number).toInt()
                if (n <= 0) break
                var start = 0
                while (start < n) {
                    val nl = (buf.indexOf(10, start) as Number).toInt()
                    if (nl < 0 || nl >= n) break
                    val line: String = if (pending == null) {
                        val end = if (nl > start && (buf[nl - 1] as Int) == 13) nl - 1 else nl
                        buf.toString("utf8", start, end).toString()
                    } else {
                        val tail: dynamic = buf.subarray(start, nl)
                        val combined: dynamic = js("Buffer.concat([pending, tail])")
                        pending = null
                        val cLen = (combined.length as Number).toInt()
                        val end = if (cLen > 0 && (combined[cLen - 1] as Int) == 13) cLen - 1 else cLen
                        combined.toString("utf8", 0, end).toString()
                    }
                    if (!action(line)) {
                        stop = true
                        break
                    }
                    start = nl + 1
                }
                if (!stop && start < n) {
                    val rem: dynamic = js("Buffer.from(buf.subarray(start, n))")
                    pending = if (pending == null) rem else js("Buffer.concat([pending, rem])")
                }
            }
            if (!stop && pending != null) {
                val cLen = (pending.length as Number).toInt()
                if (cLen > 0) {
                    val end = if ((pending[cLen - 1] as Int) == 13) cLen - 1 else cLen
                    action(pending.toString("utf8", 0, end).toString())
                }
            }
        } finally {
            runCatching { fs.closeSync(fd) }
        }
    }

    override fun readBytes(path: String): ByteArray {
        val buf: dynamic = fs.readFileSync(expandHome(path))
        val len = buf.length as Int
        return ByteArray(len) { i -> (buf[i] as Int).toByte() }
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
        val tmp = "$p.${shortHexId(4)}.tmp"
        fs.writeFileSync(tmp, content, js("{ encoding: 'utf8', mode: 0o600 }"))
        fs.renameSync(tmp, p)
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = expandHome(path)
        val dir = pathMod.dirname(p).toString()
        fs.mkdirSync(dir, js("{ recursive: true }"))
        val len = bytes.size
        val u8: dynamic = js("new Uint8Array(len)")
        for (i in 0 until len) {
            u8[i] = bytes[i].toInt() and 0xFF
        }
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

    override fun listDir(path: String): List<DirEntry> {
        val p = expandHome(path)
        if (!isDirectory(p)) return emptyList()
        val entries: dynamic = fs.readdirSync(p, js("{ withFileTypes: true }"))
        val len = entries.length as Int
        val out = ArrayList<DirEntry>(len)
        for (i in 0 until len) {
            val e = entries[i]
            val name = e.name.toString()
            val full = pathMod.resolve(p, name).toString()
            out += DirEntry(name = name, path = full, isDirectory = e.isDirectory() == true)
        }
        return out
    }

    override fun fileSize(path: String): Long =
        (fs.statSync(expandHome(path)).size as Number).toLong()

    override fun lastModifiedMs(path: String): Long =
        (fs.statSync(expandHome(path)).mtimeMs as Number).toLong()

    override fun resolve(base: String, child: String): String =
        pathMod.resolve(expandHome(base), expandHome(child)).toString()

    override fun normalize(path: String): String =
        pathMod.resolve(expandHome(path)).toString()

    override fun parent(path: String): String? {
        val resolved = pathMod.resolve(expandHome(path)).toString()
        val dir = pathMod.dirname(resolved).toString()
        return if (dir == resolved) null else dir
    }

    override fun fileName(path: String): String =
        pathMod.basename(path).toString()

    override fun createTempFile(prefix: String, suffix: String): String {
        val tmp = osMod.tmpdir().toString()
        val p = pathMod.join(tmp, "$prefix${shortHexId(6)}$suffix").toString()
        fs.writeFileSync(p, "", "utf8")
        return p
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
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runNodeProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
    )

    private suspend fun runNodeProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = coroutineScope {
        val cp = requireNode("child_process")
            ?: return@coroutineScope ProcessResult(output = "child_process unavailable", exitCode = 1)
        val fs = requireNode("fs")
        val isWin = isWindowsPlatform()
        val shell = if (isWin) "powershell.exe" else "/bin/sh"
        val args = if (isWin) {
            arrayOf("-NoProfile", "-NonInteractive", "-Command", command)
        } else {
            arrayOf("-c", command)
        }
        val opts: dynamic = js("{}")
        opts.cwd = cwd
        opts.stdio = arrayOf("ignore", "pipe", "pipe")
        opts.windowsHide = true

        val child = cp.spawn(shell, args, opts)
        val unboundedOutput = if (maxTailBytes == null) StringBuilder() else null
        val tailChunks = if (maxTailBytes != null) ArrayDeque<String>() else null
        val tailChunkBytes = if (maxTailBytes != null) ArrayDeque<Int>() else null
        var tailBytesCount = 0
        val tailLimit = (maxTailBytes ?: 0) + 8192
        var totalBytes = 0L
        var totalNewlines = 0
        var spillPath: String? = null
        var spillFd: dynamic = null
        val chunkChannel = Channel<String>(Channel.UNLIMITED)
        val done = CompletableDeferred<Int?>()

        fun recordChunk(text: String) {
            for (c in text) {
                if (c == '\n') totalNewlines++
            }
            if (unboundedOutput != null) {
                unboundedOutput.append(text)
                return
            }
            val byteLen = text.encodeToByteArray().size
            totalBytes += byteLen.toLong()
            if (spillFd != null) {
                runCatching { fs.writeSync(spillFd, text) }
            } else if (fs != null && maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null) {
                val path = createSpillFile()
                spillPath = path
                spillFd = runCatching { fs.openSync(path, "w") }.getOrNull()
                if (spillFd != null) {
                    for (prev in tailChunks!!) {
                        runCatching { fs.writeSync(spillFd, prev) }
                    }
                    runCatching { fs.writeSync(spillFd, text) }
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

        fun handleData(data: dynamic) {
            val text = data.toString()
            recordChunk(text)
            chunkChannel.trySend(text)
        }

        val consumerJob = launch {
            for (c in chunkChannel) {
                onOutputChunk(c)
            }
        }

        child.stdout.on("data", ::handleData)
        child.stderr.on("data", ::handleData)
        child.on("error") { err: dynamic ->
            val msg = err?.message?.toString() ?: err.toString()
            recordChunk(msg)
            chunkChannel.trySend(msg)
            chunkChannel.close()
            done.complete(1)
        }
        child.on("close") { code: dynamic ->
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
            runCatching { child.kill("SIGKILL") }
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
            runCatching { child.kill("SIGKILL") }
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

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = null
