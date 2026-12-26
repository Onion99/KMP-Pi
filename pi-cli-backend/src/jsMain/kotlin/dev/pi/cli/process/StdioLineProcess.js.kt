package dev.pi.cli.process

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel

private fun isNodeRuntime(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun isWindowsNode(): Boolean =
    isNodeRuntime() && runCatching { js("process.platform").toString() == "win32" }.getOrDefault(false)

private fun requireNode(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    return if (req != null) req(moduleName) else null
}

public actual fun isCliProcessSupported(): Boolean = isNodeRuntime()

public actual fun resolveCliExecutable(command: String, cwd: String?): String? {
    if (!isNodeRuntime() || command.isBlank()) return null
    val fs = requireNode("fs") ?: return null
    val path = requireNode("path") ?: return null
    val isWin = isWindowsNode()
    val sep = if (isWin) ";" else ":"
    val exts: List<String> = if (isWin) {
        val raw = js("process.env.PATHEXT || '.EXE;.CMD;.BAT;.COM'").toString()
        raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.map { if (it.startsWith('.')) it else ".$it" }
    } else {
        listOf("")
    }

    fun probe(candidate: String): String? {
        if (isWin) {
            if (fs.existsSync(candidate) == true && fs.statSync(candidate).isFile() == true) return candidate
            for (ext in exts) {
                val p = candidate + ext
                if (fs.existsSync(p) == true && fs.statSync(p).isFile() == true) return p
            }
            return null
        } else {
            return if (fs.existsSync(candidate) == true && fs.statSync(candidate).isFile() == true) candidate else null
        }
    }

    if ('/' in command || '\\' in command) {
        val target = if (!cwd.isNullOrBlank()) path.resolve(cwd, command).toString() else path.resolve(command).toString()
        return probe(target)
    }
    val envPath = js("process.env.PATH || process.env.Path || ''").toString()
    for (dir in envPath.split(sep)) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        val hit = probe(path.join(trimmed, command).toString())
        if (hit != null) return hit
    }
    return null
}

public actual suspend fun spawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess {
    if (!isNodeRuntime()) {
        throw UnsupportedOperationException("CLI backend subprocesses require Node.js (unsupported in browser)")
    }
    return JsStdioLineProcess.start(options)
}

public actual suspend fun runCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult {
    if (!isNodeRuntime()) {
        return CommandCaptureResult(-1, "", "Unsupported in browser")
    }
    val cp = requireNode("child_process") ?: return CommandCaptureResult(-1, "", "child_process unavailable")
    val opts: dynamic = js("{}")
    if (!cwd.isNullOrBlank()) opts.cwd = cwd
    opts.stdio = arrayOf("ignore", "pipe", "pipe")
    opts.windowsHide = true
    opts.env = buildNodeEnv(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val resolved = resolveCliExecutable(command, cwd) ?: command
    if (isWindowsNode() && (resolved.endsWith(".cmd", ignoreCase = true) || resolved.endsWith(".bat", ignoreCase = true))) {
        opts.shell = true
    }

    val done = CompletableDeferred<CommandCaptureResult>()
    val stdoutBuf = StringBuilder()
    val stderrBuf = StringBuilder()
    var timedOut = false

    val child = cp.spawn(resolved, args.toTypedArray(), opts)
    val timer = js("setTimeout")(
        {
            timedOut = true
            runCatching { child.kill("SIGKILL") }
            done.complete(CommandCaptureResult(-1, stdoutBuf.toString(), stderrBuf.toString(), timedOut = true))
        },
        timeoutMs.toInt().coerceAtLeast(100),
    )

    child.stdout?.on("data") { chunk: dynamic ->
        stdoutBuf.append(chunk.toString("utf8").toString())
    }
    child.stderr?.on("data") { chunk: dynamic ->
        stderrBuf.append(chunk.toString("utf8").toString())
    }
    child.on("error") { err: dynamic ->
        js("clearTimeout")(timer)
        stderrBuf.append(err?.message?.toString() ?: err.toString())
        done.complete(CommandCaptureResult(-1, stdoutBuf.toString(), stderrBuf.toString(), timedOut = timedOut))
    }
    child.on("close") { code: dynamic ->
        js("clearTimeout")(timer)
        val exit = if (code != null) (code as Int) else -1
        done.complete(CommandCaptureResult(exit, stdoutBuf.toString(), stderrBuf.toString(), timedOut = timedOut))
    }
    return done.await()
}

public actual fun runCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int {
    if (!isNodeRuntime()) return 1
    val cp = requireNode("child_process") ?: return 1
    val opts: dynamic = js("{}")
    if (!cwd.isNullOrBlank()) opts.cwd = cwd
    opts.stdio = "inherit"
    opts.env = buildNodeEnv(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val resolved = resolveCliExecutable(command, cwd) ?: command
    if (isWindowsNode() && (resolved.endsWith(".cmd", ignoreCase = true) || resolved.endsWith(".bat", ignoreCase = true))) {
        opts.shell = true
    }
    val res = cp.spawnSync(resolved, args.toTypedArray(), opts)
    return if (res.status != null) (res.status as Int) else 1
}

public actual fun appendDebugLogLine(path: String, line: String) {
    if (!isNodeRuntime()) return
    runCatching {
        val fs = requireNode("fs") ?: return
        val p = requireNode("path") ?: return
        fs.mkdirSync(p.dirname(path), js("{ recursive: true }"))
        fs.appendFileSync(path, line + "\n", "utf8")
    }
}

public actual fun flushCliDebugLogs() {}

public actual fun cliFileFingerprint(path: String): String? {
    if (!isNodeRuntime()) return null
    val fs = requireNode("fs") ?: return null
    return runCatching {
        val st = fs.statSync(path)
        "${st.mtimeMs}|${st.size}"
    }.getOrNull()
}

public actual fun cliAuthMetadataFingerprint(providerId: String): String {
    if (!isNodeRuntime()) return ""
    val os = requireNode("os") ?: return ""
    val path = requireNode("path") ?: return ""
    val home = runCatching { os.homedir().toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return ""
    val rels = when (providerId.lowercase()) {
        "codex-cli" -> listOf(".codex/auth.json", ".codex/config.toml")
        "claude-cli" -> listOf(".claude/.credentials.json", ".claude.json")
        "agy-cli" -> listOf(".gemini/antigravity-cli/oauth_creds.json", ".gemini/oauth_creds.json", ".gemini/antigravity-cli/settings.json")
        else -> emptyList()
    }
    if (rels.isEmpty()) return ""
    return rels.joinToString(";") { rel ->
        val full = path.join(home, rel).toString()
        val fp = cliFileFingerprint(full) ?: "0"
        "$rel:$fp"
    }
}

public actual fun cliPathEnvFingerprint(): String {
    if (!isNodeRuntime()) return ""
    val pathVal = runCatching { js("process.env.PATH || process.env.Path || ''").toString() }.getOrDefault("")
    val extVal = if (isWindowsNode()) {
        runCatching { js("process.env.PATHEXT || ''").toString() }.getOrDefault("")
    } else {
        ""
    }
    return "${pathVal.hashCode()}:${extVal.hashCode()}"
}

public actual fun cliCurrentWorkingDir(): String {
    if (!isNodeRuntime()) return "/"
    return runCatching { js("process.cwd()").toString() }.getOrDefault("/")
}

public actual fun cliDefaultDiscoveryCachePath(): String? {
    if (!isNodeRuntime()) return null
    val os = requireNode("os") ?: return null
    val path = requireNode("path") ?: return null
    val overrideDir = runCatching { (js("process.env.PI_CODING_AGENT_DIR") as? String)?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    val base = overrideDir ?: runCatching { path.join(os.homedir(), ".pi", "agent").toString() }.getOrNull() ?: return null
    return path.join(base, "cli-discovery-cache.json").toString()
}

public actual fun readCliCacheText(path: String): String? {
    if (!isNodeRuntime()) return null
    val fs = requireNode("fs") ?: return null
    return runCatching {
        if (fs.existsSync(path) == true) fs.readFileSync(path, "utf8").toString() else null
    }.getOrNull()
}

public actual fun writeCliCacheText(path: String, text: String) {
    if (!isNodeRuntime()) return
    val fs = requireNode("fs") ?: return
    val p = requireNode("path") ?: return
    runCatching {
        val dir = p.dirname(path)
        val mkdirOpts: dynamic = js("{ recursive: true }")
        fs.mkdirSync(dir, mkdirOpts)
        fs.writeFileSync(path, text, "utf8")
    }
}

public actual fun createPrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    if (!isNodeRuntime()) throw UnsupportedOperationException("Temp files unavailable in browser")
    val fs = requireNode("fs")
    val os = requireNode("os")
    val path = requireNode("path")
    val rand = (kotlin.random.Random.nextLong().toULong()).toString(16)
    val filePath = path.join(os.tmpdir(), "$prefix$rand$suffix").toString()
    val buf = js("Buffer").from(bytes)
    val writeOpts: dynamic = js("{ mode: 0o600 }")
    fs.writeFileSync(filePath, buf, writeOpts)
    return filePath
}

public actual fun deleteTempFileQuietly(path: String) {
    if (!isNodeRuntime()) return
    runCatching { requireNode("fs")?.unlinkSync(path) }
}

private fun buildNodeEnv(
    inheritEnv: Boolean,
    removeEnvKeys: Set<String>,
    overrides: Map<String, String>,
): dynamic {
    val envObj: dynamic = js("{}")
    if (inheritEnv) {
        val procEnv: dynamic = js("process.env")
        val keys: dynamic = js("Object.keys(procEnv)")
        val len = keys.length as Int
        for (i in 0 until len) {
            val k = keys[i].toString()
            if (removeEnvKeys.none { it.equals(k, ignoreCase = true) }) {
                envObj[k] = procEnv[k]
            }
        }
    }
    for ((k, v) in overrides) {
        envObj[k] = v
    }
    return envObj
}

private class JsStdioLineProcess private constructor(
    private val child: dynamic,
    private val options: LineProcessOptions,
    private val channel: Channel<String>,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
) : StdioLineProcess {
    private var closed = false
    private var alive = true

    override val isAlive: Boolean
        get() = !closed && alive

    override suspend fun readLine(): String? = channel.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) {
        if (closed || !alive) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        options.debugLogSink?.invoke("->", line)
        child.stdin.write(line + "\n", "utf8")
    }

    override fun closeStdin() {
        runCatching { child.stdin?.end() }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !alive) return
        closed = true
        closeStdin()
        if (alive) {
            runCatching {
                if (isWindowsNode() && child.pid != null) {
                    val cp = requireNode("child_process")
                    cp?.spawnSync("taskkill", arrayOf("/PID", child.pid.toString(), "/T", "/F"), js("{ windowsHide: true }"))
                } else {
                    child.kill("SIGTERM")
                }
            }
        }
        alive = false
        exitCode.complete(-1)
        channel.close()
    }

    companion object {
        fun start(options: LineProcessOptions): JsStdioLineProcess {
            val cp = requireNode("child_process") ?: throw UnsupportedOperationException("child_process unavailable")
            val stringDecoderMod = requireNode("string_decoder")
            val stdoutDecoder: dynamic = if (stringDecoderMod != null) {
                val ctor: dynamic = stringDecoderMod.StringDecoder
                js("new ctor('utf8')")
            } else {
                null
            }
            val stderrDecoder: dynamic = if (stringDecoderMod != null) {
                val ctor: dynamic = stringDecoderMod.StringDecoder
                js("new ctor('utf8')")
            } else {
                null
            }

            val spawnOpts: dynamic = js("{}")
            if (!options.cwd.isNullOrBlank()) spawnOpts.cwd = options.cwd
            spawnOpts.stdio = arrayOf("pipe", "pipe", "pipe")
            spawnOpts.windowsHide = true
            spawnOpts.env = buildNodeEnv(options.inheritEnv, options.removeEnvKeys, options.env)

            val resolved = resolveCliExecutable(options.command, options.cwd) ?: options.command
            if (isWindowsNode() && (resolved.endsWith(".cmd", ignoreCase = true) || resolved.endsWith(".bat", ignoreCase = true))) {
                spawnOpts.shell = true
            }

            val spawned = cp.spawn(resolved, options.args.toTypedArray(), spawnOpts)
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
            val proc = JsStdioLineProcess(spawned, options, channel, reader, exitDeferred)

            spawned.stdout.on("data") { chunk: dynamic ->
                val text = if (stdoutDecoder != null) stdoutDecoder.write(chunk).toString() else chunk.toString("utf8").toString()
                if (text.isNotEmpty()) reader.feedStdout(text)
            }
            spawned.stderr.on("data") { chunk: dynamic ->
                val text = if (stderrDecoder != null) stderrDecoder.write(chunk).toString() else chunk.toString("utf8").toString()
                if (text.isNotEmpty()) reader.feedStderr(text)
            }
            spawned.on("close") { code: dynamic ->
                if (stdoutDecoder != null) {
                    val tail = stdoutDecoder.end().toString()
                    if (tail.isNotEmpty()) reader.feedStdout(tail)
                }
                if (stderrDecoder != null) {
                    val tail = stderrDecoder.end().toString()
                    if (tail.isNotEmpty()) reader.feedStderr(tail)
                }
                reader.finishStdout()
                proc.alive = false
                exitDeferred.complete(if (code != null) (code as Int) else -1)
                channel.close()
            }
            spawned.on("error") { err: dynamic ->
                reader.feedStderr(err?.message?.toString() ?: err.toString())
                proc.alive = false
                exitDeferred.complete(-1)
                channel.close()
            }
            return proc
        }
    }
}
