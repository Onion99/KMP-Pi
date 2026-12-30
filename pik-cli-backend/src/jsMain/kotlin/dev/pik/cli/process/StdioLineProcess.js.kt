package dev.pik.cli.process

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private fun isNodeRuntime(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun isWindowsNode(): Boolean =
    isNodeRuntime() && runCatching { js("process.platform").toString() == "win32" }.getOrDefault(false)

private fun requireNode(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    return if (req != null) req(moduleName) else null
}

private fun nowMs(): Long = js("Date.now()").unsafeCast<Double>().toLong()

public actual fun isCliProcessSupported(): Boolean = isNodeRuntime()

// =================================================================================================
// Cached PATH + PATHEXT resolution & Windows npm .cmd shim unwrap (30s TTL, zero `shell = true`)
// =================================================================================================

private const val RESOLVE_CACHE_TTL_MS: Long = 30_000L
private const val RESOLVE_CACHE_MAX_SIZE: Int = 256
private const val MAX_CAPTURE_CHARS: Int = 2 * 1024 * 1024
private val NPM_SHIM_JS_REGEX = Regex(""""%dp0%\\([^"]+\.(?:m?js|cjs))"""", RegexOption.IGNORE_CASE)

private data class CachedExeEntry(
    val path: String?,
    val expiresAtMs: Long,
)

internal data class NodeLaunchCommand(
    val executable: String,
    val args: List<String>,
    val windowsVerbatimArguments: Boolean = false,
)

private data class CachedLaunchPrefix(
    val executable: String,
    val prefixArgs: List<String>,
    val isNonShimWindowsBatch: Boolean,
    val expiresAtMs: Long,
)

private val jsExePathCache = LinkedHashMap<String, CachedExeEntry>()
private val jsLaunchPrefixCache = LinkedHashMap<String, CachedLaunchPrefix>()

internal fun clearJsResolveCaches() {
    jsExePathCache.clear()
    jsLaunchPrefixCache.clear()
}

private fun currentPathEnv(): String =
    runCatching { js("process.env.PATH || process.env.Path || ''").toString() }.getOrDefault("")

private fun currentPathExtEnv(): String =
    if (isWindowsNode()) runCatching { js("process.env.PATHEXT || '.EXE;.CMD;.BAT;.COM'").toString() }.getOrDefault(".EXE;.CMD;.BAT;.COM") else ""

private fun resolveCacheKey(command: String, cwd: String?, pathEnv: String, pathExtEnv: String): String =
    "$command|${cwd.orEmpty()}|${pathEnv.hashCode()}|${pathExtEnv.hashCode()}"

public actual fun resolveCliExecutable(command: String, cwd: String?): String? {
    if (!isNodeRuntime() || command.isBlank()) return null
    val pathEnv = currentPathEnv()
    val pathExtEnv = currentPathExtEnv()
    return resolveCliExecutableWithEnv(command, cwd, pathEnv, pathExtEnv)
}

private fun resolveCliExecutableWithEnv(
    command: String,
    cwd: String?,
    pathEnv: String,
    pathExtEnv: String,
): String? {
    val now = nowMs()
    val cacheKey = resolveCacheKey(command, cwd, pathEnv, pathExtEnv)
    jsExePathCache[cacheKey]?.let { hit ->
        if (now < hit.expiresAtMs) return hit.path
    }
    val resolved = resolveCliExecutableUncached(command, cwd, pathEnv, pathExtEnv)
    if (jsExePathCache.size >= RESOLVE_CACHE_MAX_SIZE) jsExePathCache.clear()
    jsExePathCache[cacheKey] = CachedExeEntry(resolved, now + RESOLVE_CACHE_TTL_MS)
    return resolved
}

private fun resolveCliExecutableUncached(
    command: String,
    cwd: String?,
    pathEnv: String,
    pathExtEnv: String,
): String? {
    val fs = requireNode("fs") ?: return null
    val path = requireNode("path") ?: return null
    val isWin = isWindowsNode()
    val sep = if (isWin) ";" else ":"
    val exts: List<String> = if (isWin) {
        pathExtEnv.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith('.')) it else ".$it" }
            .ifEmpty { listOf(".exe", ".cmd", ".bat", ".com") }
    } else {
        listOf("")
    }

    val hasExt = command.substringAfterLast('/').substringAfterLast('\\').contains('.')

    fun isRegularFile(p: String): Boolean =
        runCatching { fs.existsSync(p) == true && fs.statSync(p).isFile() == true }.getOrDefault(false)

    fun probe(candidate: String): String? {
        if (isWin) {
            if (hasExt && isRegularFile(candidate)) return candidate
            for (ext in exts) {
                val p = candidate + ext
                if (isRegularFile(p)) return p
            }
            if (!hasExt && isRegularFile(candidate)) return candidate
            return null
        } else {
            return if (isRegularFile(candidate)) candidate else null
        }
    }

    if ('/' in command || '\\' in command) {
        val target = if (!cwd.isNullOrBlank()) path.resolve(cwd, command).toString() else path.resolve(command).toString()
        return probe(target)
    }
    for (dir in pathEnv.split(sep)) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        val hit = probe(path.join(trimmed, command).toString())
        if (hit != null) return hit
    }
    return null
}

/**
 * Unwraps standard npm `.cmd` shims (e.g. `codex.cmd`, `claude.cmd`) to invoke `node.exe <script.js>`
 * directly, avoiding `cmd.exe` argument injection/mangling, signal swallowing, and orphan processes.
 */
internal fun unwrapWindowsNpmCmdShim(
    cmdPath: String,
    pathEnv: String = currentPathEnv(),
    pathExtEnv: String = currentPathExtEnv(),
): Pair<String, List<String>>? {
    val fs = requireNode("fs") ?: return null
    val pathMod = requireNode("path") ?: return null
    val stat = runCatching { fs.statSync(cmdPath) }.getOrNull() ?: return null
    val size = (stat.size as? Number)?.toLong() ?: return null
    if (stat.isFile() != true || size > 16_384L) return null
    val content = runCatching { fs.readFileSync(cmdPath, "utf8").toString() }.getOrNull() ?: return null
    if (!content.contains("node", ignoreCase = true)) return null
    val match = NPM_SHIM_JS_REGEX.find(content) ?: return null
    val relJs = match.groupValues[1]
    val parentDir = pathMod.dirname(cmdPath).toString()
    val scriptPath = pathMod.resolve(parentDir, relJs).toString()
    val scriptExists = runCatching { fs.existsSync(scriptPath) == true && fs.statSync(scriptPath).isFile() == true }.getOrDefault(false)
    if (!scriptExists) return null

    val siblingNode = pathMod.join(parentDir, "node.exe").toString()
    val nodeExe = when {
        runCatching { fs.existsSync(siblingNode) == true && fs.statSync(siblingNode).isFile() == true }.getOrDefault(false) -> siblingNode
        else -> {
            val execPath = runCatching { js("process.execPath").toString() }.getOrNull()
            if (!execPath.isNullOrBlank() && execPath.endsWith("node.exe", ignoreCase = true)) {
                execPath
            } else {
                resolveCliExecutableWithEnv("node", parentDir, pathEnv, pathExtEnv) ?: return null
            }
        }
    }
    if (isJsWindowsBatchFilePath(nodeExe)) return null
    return nodeExe to listOf(scriptPath)
}

private fun isJsWindowsBatchFilePath(path: String): Boolean {
    val normalized = path.trimEnd('.', ' ')
    return normalized.endsWith(".cmd", ignoreCase = true) || normalized.endsWith(".bat", ignoreCase = true)
}

internal fun quoteWindowsCmdArgsSafe(cmd: String, args: List<String>): String {
    val all = buildList(args.size + 1) {
        add(cmd)
        addAll(args)
    }
    val inner = all.joinToString(" ") { arg ->
        if ('\r' in arg || '\n' in arg || '\u0000' in arg) {
            throw IllegalArgumentException("Windows .cmd/.bat argument cannot contain CR/LF/NUL")
        }
        if ('"' in arg || '%' in arg) {
            throw IllegalArgumentException(
                "Windows .cmd/.bat argument cannot safely contain '\"' or '%' (CVE-2024-27980); invoke the target binary directly.",
            )
        }
        if (arg.isEmpty()) {
            "\"\""
        } else {
            var trailingBs = 0
            var k = arg.length - 1
            while (k >= 0 && arg[k] == '\\') {
                trailingBs++
                k--
            }
            val safe = if (trailingBs > 0) arg + "\\".repeat(trailingBs) else arg
            "\"$safe\""
        }
    }
    // With `cmd.exe /d /v:off /s /c` + `windowsVerbatimArguments = true`, outer quotes are stripped
    // by cmd.exe while every inner quoted argument is preserved verbatim without shell interpolation.
    return "\"$inner\""
}

internal fun resolveNodeLaunchCommand(
    command: String,
    args: List<String>,
    cwd: String?,
    overrideEnv: Map<String, String> = emptyMap(),
    inheritEnv: Boolean = true,
): NodeLaunchCommand {
    val pathEnv = overrideEnv.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value
        ?: if (inheritEnv) currentPathEnv() else ""
    val pathExtEnv = overrideEnv.entries.firstOrNull { it.key.equals("PATHEXT", ignoreCase = true) }?.value
        ?: if (inheritEnv) currentPathExtEnv() else ".EXE;.CMD;.BAT;.COM"

    val now = nowMs()
    val cacheKey = resolveCacheKey(command, cwd, pathEnv, pathExtEnv)
    val cached = jsLaunchPrefixCache[cacheKey]?.takeIf { now < it.expiresAtMs }
    val entry = if (cached != null) {
        cached
    } else {
        val resolved = resolveCliExecutableWithEnv(command, cwd, pathEnv, pathExtEnv) ?: command
        val computed = if (isWindowsNode() && isJsWindowsBatchFilePath(resolved)) {
            val unwrapped = unwrapWindowsNpmCmdShim(resolved, pathEnv, pathExtEnv)
            if (unwrapped != null) {
                CachedLaunchPrefix(unwrapped.first, unwrapped.second, isNonShimWindowsBatch = false, expiresAtMs = now + RESOLVE_CACHE_TTL_MS)
            } else {
                CachedLaunchPrefix(resolved, emptyList(), isNonShimWindowsBatch = true, expiresAtMs = now + RESOLVE_CACHE_TTL_MS)
            }
        } else {
            CachedLaunchPrefix(resolved, emptyList(), isNonShimWindowsBatch = false, expiresAtMs = now + RESOLVE_CACHE_TTL_MS)
        }
        if (jsLaunchPrefixCache.size >= RESOLVE_CACHE_MAX_SIZE) jsLaunchPrefixCache.clear()
        jsLaunchPrefixCache[cacheKey] = computed
        computed
    }

    return if (entry.isNonShimWindowsBatch) {
        val quoted = quoteWindowsCmdArgsSafe(entry.executable, args)
        NodeLaunchCommand(
            executable = "cmd.exe",
            args = listOf("/d", "/v:off", "/s", "/c", quoted),
            windowsVerbatimArguments = true,
        )
    } else {
        NodeLaunchCommand(
            executable = entry.executable,
            args = if (entry.prefixArgs.isEmpty()) args else entry.prefixArgs + args,
            windowsVerbatimArguments = false,
        )
    }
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

    val launch = try {
        resolveNodeLaunchCommand(command, args, cwd, overrideEnv = env, inheritEnv = true)
    } catch (t: Throwable) {
        return CommandCaptureResult(-1, "", t.message ?: t.toString())
    }

    val opts: dynamic = js("{}")
    if (!cwd.isNullOrBlank()) opts.cwd = cwd
    opts.stdio = arrayOf("ignore", "pipe", "pipe")
    opts.windowsHide = true
    opts.env = buildNodeEnv(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    if (launch.windowsVerbatimArguments) {
        opts.windowsVerbatimArguments = true
    }

    val done = CompletableDeferred<CommandCaptureResult>()
    val stdoutBuf = StringBuilder()
    val stderrBuf = StringBuilder()
    var timedOut = false

    val child = cp.spawn(launch.executable, launch.args.toTypedArray(), opts)
    val timer = js("setTimeout")(
        {
            timedOut = true
            killNodeProcessTreeFireAndForget(child)
            done.complete(CommandCaptureResult(-1, stdoutBuf.toString(), stderrBuf.toString(), timedOut = true))
        },
        timeoutMs.toInt().coerceAtLeast(100),
    )

    fun appendBounded(buf: StringBuilder, text: String) {
        if (text.isEmpty() || buf.length >= MAX_CAPTURE_CHARS) return
        val take = minOf(text.length, MAX_CAPTURE_CHARS - buf.length)
        buf.append(text, 0, take)
    }

    child.stdout?.on("data") { chunk: dynamic ->
        val text = if (stdoutDecoder != null) stdoutDecoder.write(chunk).toString() else chunk.toString("utf8").toString()
        appendBounded(stdoutBuf, text)
    }
    child.stderr?.on("data") { chunk: dynamic ->
        val text = if (stderrDecoder != null) stderrDecoder.write(chunk).toString() else chunk.toString("utf8").toString()
        appendBounded(stderrBuf, text)
    }
    child.on("error") { err: dynamic ->
        js("clearTimeout")(timer)
        appendBounded(stderrBuf, err?.message?.toString() ?: err.toString())
        done.complete(CommandCaptureResult(-1, stdoutBuf.toString(), stderrBuf.toString(), timedOut = timedOut))
    }
    child.on("close") { code: dynamic ->
        js("clearTimeout")(timer)
        if (stdoutDecoder != null) appendBounded(stdoutBuf, stdoutDecoder.end().toString())
        if (stderrDecoder != null) appendBounded(stderrBuf, stderrDecoder.end().toString())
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
    val launch = runCatching {
        resolveNodeLaunchCommand(command, args, cwd, overrideEnv = env, inheritEnv = true)
    }.getOrNull() ?: return 1
    val opts: dynamic = js("{}")
    if (!cwd.isNullOrBlank()) opts.cwd = cwd
    opts.stdio = "inherit"
    opts.env = buildNodeEnv(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    if (launch.windowsVerbatimArguments) {
        opts.windowsVerbatimArguments = true
    }
    val res = cp.spawnSync(launch.executable, launch.args.toTypedArray(), opts)
    return if (res.status != null) (res.status as Int) else 1
}

// =================================================================================================
// Buffered batch debug log writer (persistent fd + coalesced writes: eliminates per-frame
// mkdirSync + open/write/close syscalls while preserving strict line order across flushCliDebugLogs)
// =================================================================================================

private object JsBufferedDebugLogManager {
    private const val FLUSH_BATCH_THRESHOLD = 256
    private const val FLUSH_DELAY_MS = 25

    private class FileBuffer(val path: String) {
        val pending = ArrayList<String>()
        var fd: dynamic = null
        var timer: dynamic = null
    }

    private val buffers = LinkedHashMap<String, FileBuffer>()
    private var exitHooksRegistered = false

    private fun ensureExitHooks() {
        if (exitHooksRegistered || !isNodeRuntime()) return
        exitHooksRegistered = true
        runCatching {
            val proc: dynamic = js("process")
            proc.once("beforeExit") { flushAndCloseAll() }
            proc.once("exit") { flushAndCloseAll() }
        }
    }

    fun append(path: String, line: String) {
        if (!isNodeRuntime()) return
        ensureExitHooks()
        val p = requireNode("path") ?: return
        val normKey = p.resolve(path).toString()
        val buf = buffers.getOrPut(normKey) { FileBuffer(normKey) }
        buf.pending.add(line)
        if (buf.pending.size >= FLUSH_BATCH_THRESHOLD) {
            cancelTimer(buf)
            flushBuffer(buf, closeAfter = false)
        } else if (buf.timer == null) {
            val t: dynamic = js("setTimeout")({
                buf.timer = null
                flushBuffer(buf, closeAfter = false)
            }, FLUSH_DELAY_MS)
            runCatching { t.unref() }
            buf.timer = t
        }
    }

    private fun cancelTimer(buf: FileBuffer) {
        val t = buf.timer
        if (t != null) {
            buf.timer = null
            runCatching { js("clearTimeout")(t) }
        }
    }

    private fun ensureFdOpen(buf: FileBuffer, fs: dynamic, pathMod: dynamic): dynamic {
        if (buf.fd != null) return buf.fd
        return runCatching {
            val opts: dynamic = js("{ recursive: true }")
            fs.mkdirSync(pathMod.dirname(buf.path), opts)
            val opened: dynamic = fs.openSync(buf.path, "a", 384) // 0o600
            buf.fd = opened
            opened
        }.getOrNull()
    }

    private fun flushBuffer(buf: FileBuffer, closeAfter: Boolean) {
        val fs = requireNode("fs") ?: return
        val pathMod = requireNode("path") ?: return
        if (buf.pending.isNotEmpty()) {
            val chunk = buildString {
                for (ln in buf.pending) {
                    append(ln)
                    append('\n')
                }
            }
            buf.pending.clear()
            val fd = ensureFdOpen(buf, fs, pathMod)
            if (fd != null) {
                runCatching { fs.writeSync(fd, chunk, null, "utf8") }
            }
        }
        if (closeAfter && buf.fd != null) {
            val fd = buf.fd
            buf.fd = null
            runCatching { fs.closeSync(fd) }
        }
    }

    fun close(path: String) {
        if (!isNodeRuntime()) return
        val p = requireNode("path") ?: return
        val normKey = p.resolve(path).toString()
        val buf = buffers.remove(normKey) ?: return
        cancelTimer(buf)
        flushBuffer(buf, closeAfter = true)
    }

    fun flushAndCloseAll() {
        if (!isNodeRuntime()) return
        val snapshot = buffers.values.toList()
        buffers.clear()
        for (buf in snapshot) {
            cancelTimer(buf)
            flushBuffer(buf, closeAfter = true)
        }
    }
}

public actual fun appendDebugLogLine(path: String, line: String) {
    JsBufferedDebugLogManager.append(path, line)
}

public actual fun flushCliDebugLogs() {
    JsBufferedDebugLogManager.flushAndCloseAll()
}

public actual fun closeCliDebugLog(path: String) {
    JsBufferedDebugLogManager.close(path)
}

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
    val pathVal = currentPathEnv()
    val extVal = currentPathExtEnv()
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
    val overrideDir = runCatching { (js("process.env.PIK_CODING_AGENT_DIR") as? String)?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    val base = overrideDir ?: runCatching { path.join(os.homedir(), ".pik", "agent").toString() }.getOrNull() ?: return null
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
        val pid = runCatching { js("process.pid").toString() }.getOrDefault("0")
        val rand = (kotlin.random.Random.nextLong().toULong()).toString(16)
        val tmpPath = "$path.$pid.$rand.tmp"
        val writeOpts: dynamic = js("{ encoding: 'utf8', mode: 0o600 }")
        var moved = false
        try {
            fs.writeFileSync(tmpPath, text, writeOpts)
            try {
                fs.renameSync(tmpPath, path)
                moved = true
            } catch (_: Throwable) {
                // Windows may briefly block rename over an existing file; fallback cleanly.
                fs.writeFileSync(path, text, writeOpts)
            }
        } finally {
            if (!moved) {
                runCatching { fs.unlinkSync(tmpPath) }
            }
        }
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
    val removeLower = if (removeEnvKeys.isEmpty()) emptySet() else removeEnvKeys.mapTo(HashSet(removeEnvKeys.size * 2)) { it.lowercase() }
    if (inheritEnv) {
        val procEnv: dynamic = js("process.env")
        val keys: dynamic = js("Object.keys(procEnv)")
        val len = keys.length as Int
        for (i in 0 until len) {
            val k = keys[i].toString()
            if (k.lowercase() !in removeLower) {
                envObj[k] = procEnv[k]
            }
        }
    }
    for ((k, v) in overrides) {
        envObj[k] = v
    }
    return envObj
}

private fun killNodeProcessTreeFireAndForget(child: dynamic) {
    if (child == null) return
    val pid = (child.pid as? Number)?.toInt()
    if (isWindowsNode() && pid != null && pid > 0) {
        val cp = requireNode("child_process")
        if (cp != null) {
            runCatching {
                val killer = cp.spawn("taskkill", arrayOf("/PID", pid.toString(), "/T", "/F"), js("{ windowsHide: true, stdio: 'ignore' }"))
                runCatching { killer.unref() }
            }
        }
        runCatching { child.kill() }
        return
    }
    runCatching { child.kill("SIGKILL") }
}

private suspend fun killNodeProcessTreeAsync(child: dynamic, exitCode: CompletableDeferred<Int>, destroyGraceMs: Long) {
    if (child == null) return
    val grace = destroyGraceMs.coerceAtLeast(100L)
    val pid = (child.pid as? Number)?.toInt()
    if (isWindowsNode() && pid != null && pid > 0) {
        val cp = requireNode("child_process")
        if (cp != null) {
            val killerDone = CompletableDeferred<Unit>()
            val killer = runCatching {
                cp.spawn("taskkill", arrayOf("/PID", pid.toString(), "/T", "/F"), js("{ windowsHide: true, stdio: 'ignore' }"))
            }.getOrNull()
            if (killer != null) {
                killer.on("close") { _: dynamic -> killerDone.complete(Unit) }
                killer.on("error") { _: dynamic -> killerDone.complete(Unit) }
                runCatching { killer.unref() }
                withTimeoutOrNull(grace) { killerDone.await() }
            }
        }
        if (!exitCode.isCompleted) {
            runCatching { child.kill("SIGKILL") }
            withTimeoutOrNull(300L) { exitCode.await() }
        }
        return
    }
    runCatching { child.kill("SIGTERM") }
    if (withTimeoutOrNull(grace) { exitCode.await() } == null) {
        runCatching { child.kill("SIGKILL") }
        withTimeoutOrNull(500L) { exitCode.await() }
    }
}

private class JsStdioLineProcess private constructor(
    private val child: dynamic,
    private val options: LineProcessOptions,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
) : StdioLineProcess {
    private val lineQueue = ArrayDeque<String>()
    private var nextLineWaiter: CompletableDeferred<Unit>? = null
    private var activeDebugLogSink: ((String, String) -> Unit)? = options.debugLogSink
    private var overflowError: CliLineOverflowException? = null
    private var stdoutPaused = false
    private var stdoutEnded = false
    private var stdinBroken = false
    private var closed = false
    private var alive = true

    override val isAlive: Boolean
        get() = !closed && overflowError == null && alive

    override fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {
        activeDebugLogSink = sink
    }

    private fun wakeReader() {
        val w = nextLineWaiter ?: return
        nextLineWaiter = null
        w.complete(Unit)
    }

    internal fun onStdoutLine(line: String) {
        if (closed || overflowError != null) return
        activeDebugLogSink?.invoke("<-", line)
        lineQueue.addLast(line)
        wakeReader()
        if (!stdoutPaused && lineQueue.size >= STDOUT_HIGH_WATER_LINES) {
            stdoutPaused = true
            runCatching { child.stdout?.pause() }
        }
    }

    internal fun onLineOverflow(err: CliLineOverflowException) {
        if (overflowError == null) {
            overflowError = err
            stdoutEnded = true
            runCatching { child.stdout?.pause() }
            wakeReader()
        }
    }

    internal fun onProcessEnded(code: Int) {
        stdoutEnded = true
        alive = false
        exitCode.complete(code)
        wakeReader()
    }

    internal fun onStdinError() {
        stdinBroken = true
    }

    override suspend fun readLine(): String? {
        while (true) {
            if (lineQueue.isNotEmpty()) {
                val line = lineQueue.removeFirst()
                if (stdoutPaused && lineQueue.size <= STDOUT_LOW_WATER_LINES && !stdoutEnded && !closed) {
                    stdoutPaused = false
                    runCatching { child.stdout?.resume() }
                }
                return line
            }
            overflowError?.let { throw it }
            if (stdoutEnded || closed) return null
            val waiter = CompletableDeferred<Unit>()
            nextLineWaiter = waiter
            waiter.await()
        }
    }

    override suspend fun writeLine(line: String) {
        if (closed || !alive || stdinBroken) {
            throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        }
        val stdin = child.stdin
        if (stdin == null || stdin.destroyed == true || stdin.writableEnded == true) {
            stdinBroken = true
            throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        }
        activeDebugLogSink?.invoke("->", line)
        val ok: Boolean = try {
            stdin.write(line + "\n", "utf8").unsafeCast<Boolean>()
        } catch (t: Throwable) {
            stdinBroken = true
            throw CliProcessExitedException(null, reader.stderrTail(), "Failed writing CLI stdin: ${t.message}")
        }
        if (!ok && !closed && alive && !stdinBroken) {
            val drained = CompletableDeferred<Unit>()
            val onDrain: () -> Unit = { drained.complete(Unit) }
            val onClose: () -> Unit = { drained.complete(Unit) }
            stdin.once("drain", onDrain)
            stdin.once("close", onClose)
            stdin.once("error", onClose)
            try {
                drained.await()
            } finally {
                runCatching { stdin.removeListener("drain", onDrain) }
                runCatching { stdin.removeListener("close", onClose) }
                runCatching { stdin.removeListener("error", onClose) }
            }
        }
    }

    override fun closeStdin() {
        runCatching { child.stdin?.end() }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !alive) return
        closed = true
        stdoutEnded = true
        lineQueue.clear()
        wakeReader()
        withContext(NonCancellable) {
            closeStdin()
            if (alive) {
                val eofGrace = graceMs.coerceAtLeast(50L)
                val exitedCleanly = withTimeoutOrNull(eofGrace) { exitCode.await() } != null
                if (!exitedCleanly && alive) {
                    killNodeProcessTreeAsync(child, exitCode, destroyGraceMs)
                }
            }
            alive = false
            exitCode.complete(-1)
            wakeReader()
        }
    }

    companion object {
        internal const val STDOUT_HIGH_WATER_LINES: Int = 512
        internal const val STDOUT_LOW_WATER_LINES: Int = 256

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

            val launch = resolveNodeLaunchCommand(
                command = options.command,
                args = options.args,
                cwd = options.cwd,
                overrideEnv = options.env,
                inheritEnv = options.inheritEnv,
            )

            val spawnOpts: dynamic = js("{}")
            if (!options.cwd.isNullOrBlank()) spawnOpts.cwd = options.cwd
            spawnOpts.stdio = arrayOf("pipe", "pipe", "pipe")
            spawnOpts.windowsHide = true
            spawnOpts.env = buildNodeEnv(options.inheritEnv, options.removeEnvKeys, options.env)
            if (launch.windowsVerbatimArguments) {
                spawnOpts.windowsVerbatimArguments = true
            }

            val spawned = cp.spawn(launch.executable, launch.args.toTypedArray(), spawnOpts)
            val exitDeferred = CompletableDeferred<Int>()
            val maxLineChars = (options.maxLineBytes / 2).coerceAtLeast(65_536)
            var holder: JsStdioLineProcess? = null
            val reader = NdjsonLineReader(
                maxLineChars = maxLineChars,
                maxStderrChars = options.maxStderrBytes.coerceAtLeast(1_024),
                onLine = { line ->
                    holder?.onStdoutLine(line)
                },
                onOverflowLine = { dropped ->
                    holder?.onLineOverflow(CliLineOverflowException(maxLineChars, dropped))
                },
            )
            val proc = JsStdioLineProcess(spawned, options, reader, exitDeferred)
            holder = proc

            spawned.stdin?.on("error") { _: dynamic ->
                proc.onStdinError()
            }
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
                proc.onProcessEnded(if (code != null) (code as Int) else -1)
            }
            spawned.on("error") { err: dynamic ->
                reader.feedStderr(err?.message?.toString() ?: err.toString())
                proc.onProcessEnded(-1)
            }
            return proc
        }
    }
}
