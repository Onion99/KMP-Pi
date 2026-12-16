package dev.pi.coding.platform

import dev.pi.ai.util.shortHexId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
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
    ): ProcessResult {
        val cp = requireNode("child_process")
            ?: return ProcessResult(output = "child_process unavailable", exitCode = 1)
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
        val output = StringBuilder()
        val chunks = mutableListOf<String>()
        val done = CompletableDeferred<Int?>()

        fun handleData(data: dynamic) {
            val text = data.toString()
            output.append(text)
            chunks += text
        }

        child.stdout.on("data", ::handleData)
        child.stderr.on("data", ::handleData)
        child.on("error") { err: dynamic ->
            output.append(err?.message?.toString() ?: err.toString())
            done.complete(1)
        }
        child.on("close") { code: dynamic ->
            done.complete(if (code == null || code == undefined) null else (code as Number).toInt())
        }

        return try {
            val code = if (timeoutMs != null && timeoutMs > 0L) {
                withTimeout(timeoutMs) { done.await() }
            } else {
                done.await()
            }
            for (c in chunks) onOutputChunk(c)
            ProcessResult(output = output.toString(), exitCode = code)
        } catch (_: TimeoutCancellationException) {
            runCatching { child.kill("SIGKILL") }
            for (c in chunks) onOutputChunk(c)
            ProcessResult(output = output.toString(), exitCode = null, timedOut = true)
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
