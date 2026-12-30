package dev.pik.mcp.transport

import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString

private fun isNodeRuntime(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun isWindowsNode(): Boolean =
    isNodeRuntime() && runCatching { js("process.platform").toString() == "win32" }.getOrDefault(false)

private fun requireNode(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    return if (req != null) req(moduleName) else null
}

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    JsStdioTransport(options)

/**
 * Node.js stdio MCP transport with streaming UTF-8 [StringDecoder] (prevents split multi-byte corruption),
 * `EPIPE` stdin protection, Windows `.cmd`/`.bat` resolution, and process-tree cleanup on close.
 */
public class JsStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val lineReader = JsonRpcLineReader(
        maxMessageBytes = options.maxMessageBytes,
        maxStderrBytes = options.maxStderrBytes,
        onMessage = ::emitMessage,
        onError = ::emitError,
    )
    private var child: dynamic = null
    private var closed = false
    private var stdinBroken = false

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (!isNodeRuntime()) {
            throw UnsupportedOperationException(
                "Stdio MCP transport requires Node.js; use StreamableHttpTransport in browsers.",
            )
        }
        if (child != null) return
        val cp = requireNode("child_process")
            ?: throw UnsupportedOperationException("Node child_process module unavailable")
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

        val envObj: dynamic = js("{}")
        if (options.inheritEnv) {
            val procEnv: dynamic = js("process.env")
            val keys: dynamic = js("Object.keys(procEnv)")
            val len = keys.length as Int
            for (i in 0 until len) {
                val k = keys[i]
                envObj[k] = procEnv[k]
            }
        }
        for ((k, v) in options.env) {
            envObj[k] = v
        }
        spawnOpts.env = envObj

        val resolved = resolveSpawnCommand(options.command, options.args)
        if (resolved.needsShell) {
            spawnOpts.shell = true
        }
        if (resolved.windowsVerbatim) {
            spawnOpts.windowsVerbatimArguments = true
        }

        val spawned = cp.spawn(resolved.command, resolved.args.toTypedArray(), spawnOpts)
        child = spawned
        stdinBroken = false

        spawned.stdin?.on("error") { err: dynamic ->
            stdinBroken = true
            val code = err?.code?.toString()
            if (!closed && code != "EPIPE" && code != "ERR_STREAM_DESTROYED") {
                emitError(IllegalStateException("MCP stdio stdin error ($code): ${err?.message ?: err}"))
            }
        }
        spawned.stdout.on("data") { chunk: dynamic ->
            val decoded = if (stdoutDecoder != null) {
                stdoutDecoder.write(chunk).toString()
            } else {
                chunk.toString("utf8").toString()
            }
            if (decoded.isNotEmpty()) lineReader.feedStdout(decoded)
        }
        spawned.stderr.on("data") { chunk: dynamic ->
            val decoded = if (stderrDecoder != null) {
                stderrDecoder.write(chunk).toString()
            } else {
                chunk.toString("utf8").toString()
            }
            if (decoded.isNotEmpty()) lineReader.feedStderr(decoded)
        }
        spawned.on("error") { err: dynamic ->
            if (!closed) {
                emitError(IllegalStateException(err?.message?.toString() ?: err.toString()))
                closed = true
                child = null
                emitClose()
            }
        }
        spawned.on("close") { _: dynamic ->
            if (stdoutDecoder != null) {
                val tail = stdoutDecoder.end().toString()
                if (tail.isNotEmpty()) lineReader.feedStdout(tail)
            }
            if (stderrDecoder != null) {
                val tail = stderrDecoder.end().toString()
                if (tail.isNotEmpty()) lineReader.feedStderr(tail)
            }
            lineReader.end()
            closed = true
            emitClose()
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed || stdinBroken) throw McpConnectionClosedError("StdioTransport is closed")
        val proc = child ?: throw McpConnectionClosedError("StdioTransport not started")
        if (proc.stdin == null || proc.stdin.destroyed == true || proc.stdin.writableEnded == true) {
            throw McpConnectionClosedError("StdioTransport stdin is closed")
        }
        val line = encodeJsonRpcMessageToString(message) + "\n"
        try {
            proc.stdin.write(line, "utf8")
        } catch (t: Throwable) {
            stdinBroken = true
            throw McpConnectionClosedError("Failed writing to MCP stdio stdin: ${t.message}", t)
        }
    }

    override suspend fun close() {
        if (closed && child == null) return
        closed = true
        val proc = child
        child = null
        if (proc != null) {
            runCatching { proc.stdin?.end() }
            terminateProcessTree(proc)
        }
        emitClose()
    }

    private data class ResolvedSpawn(
        val command: String,
        val args: List<String>,
        val needsShell: Boolean,
        val windowsVerbatim: Boolean = false,
    )

    private fun resolveSpawnCommand(command: String, args: List<String>): ResolvedSpawn {
        if (!isWindowsNode()) {
            return ResolvedSpawn(command, args, needsShell = false)
        }
        val lower = command.lowercase()
        if (lower == "node" || lower == "node.exe") {
            val execPath = runCatching { js("process.execPath").toString() }.getOrNull()
            if (!execPath.isNullOrBlank()) {
                return ResolvedSpawn(execPath, args, needsShell = false)
            }
        }
        if (lower.endsWith(".exe") || lower.endsWith(".com")) {
            return ResolvedSpawn(command, args, needsShell = false)
        }
        if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
            val quoted = quoteWindowsCmdArgs(command, args)
            return ResolvedSpawn("cmd.exe", listOf("/d", "/v:off", "/s", "/c", quoted), needsShell = false, windowsVerbatim = true)
        }
        // Probe PATH for .cmd/.bat shims (e.g. npx, npm, pnpm, uvx) vs native .exe binaries
        val fs = requireNode("fs")
        val pathMod = requireNode("path")
        if (fs != null && pathMod != null && '/' !in command && '\\' !in command) {
            val pathEnv = options.env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value
                ?: if (options.inheritEnv) {
                    runCatching { js("process.env.PATH || process.env.Path || ''").toString() }.getOrDefault("")
                } else {
                    ""
                }
            for (dir in pathEnv.split(';')) {
                val trimmed = dir.trim().trim('"')
                if (trimmed.isEmpty()) continue
                val exeCand = pathMod.join(trimmed, "$command.exe").toString()
                if (runCatching { fs.existsSync(exeCand) == true }.getOrDefault(false)) {
                    return ResolvedSpawn(exeCand, args, needsShell = false)
                }
                val cmdCand = pathMod.join(trimmed, "$command.cmd").toString()
                if (runCatching { fs.existsSync(cmdCand) == true }.getOrDefault(false)) {
                    val quoted = quoteWindowsCmdArgs(cmdCand, args)
                    return ResolvedSpawn("cmd.exe", listOf("/d", "/v:off", "/s", "/c", quoted), needsShell = false, windowsVerbatim = true)
                }
                val batCand = pathMod.join(trimmed, "$command.bat").toString()
                if (runCatching { fs.existsSync(batCand) == true }.getOrDefault(false)) {
                    val quoted = quoteWindowsCmdArgs(batCand, args)
                    return ResolvedSpawn("cmd.exe", listOf("/d", "/v:off", "/s", "/c", quoted), needsShell = false, windowsVerbatim = true)
                }
            }
        }
        return ResolvedSpawn(command, args, needsShell = false)
    }

    private fun quoteWindowsCmdArgs(cmd: String, args: List<String>): String {
        val all = buildList(args.size + 1) {
            add(cmd)
            addAll(args)
        }
        val inner = all.joinToString(" ") { arg ->
            if ('\r' in arg || '\n' in arg) {
                throw IllegalArgumentException("Windows .cmd/.bat argument cannot contain CR/LF")
            }
            if ('"' in arg || '%' in arg) {
                throw IllegalArgumentException(
                    "Windows .cmd/.bat argument cannot safely contain '\"' or '%' (CVE-2024-27980); invoke the target binary directly.",
                )
            }
            if (arg.isEmpty()) {
                "\"\""
            } else {
                // Double trailing backslashes so the closing quote is never escaped by C/Node argv parsing.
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
        // Per `cmd.exe /d /s /c` with `windowsVerbatimArguments = true`, wrap the full command line
        // in outer quotes so cmd strips ONLY the outer pair while preserving every quoted arg verbatim.
        return "\"$inner\""
    }

    private fun terminateProcessTree(proc: dynamic) {
        val pid = (proc.pid as? Number)?.toInt()
        if (isWindowsNode() && pid != null && pid > 0) {
            val cp = requireNode("child_process")
            if (cp != null) {
                runCatching {
                    val killer = cp.spawn("taskkill", arrayOf("/PID", pid.toString(), "/T", "/F"), js("{ windowsHide: true, stdio: 'ignore' }"))
                    runCatching { killer.unref() }
                }
            }
            runCatching { proc.kill() }
            return
        }
        runCatching { proc.kill("SIGTERM") }
        // Escalate to SIGKILL after 1.5s if child ignores SIGTERM (unref'd so Node never hangs).
        // Check `signalCode === null` (not `!proc.killed`, which Node flips immediately on SIGTERM).
        runCatching {
            val scheduleKill: dynamic = js(
                "(function(p) { var t = setTimeout(function() { try { if (p.exitCode === null && p.signalCode === null) p.kill('SIGKILL'); } catch (e) {} }, 1500); if (t && typeof t.unref === 'function') t.unref(); })",
            )
            scheduleKill(proc)
        }
    }
}
