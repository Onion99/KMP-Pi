package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString

private fun isNodeRuntime(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun requireNode(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    return if (req != null) req(moduleName) else null
}

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    JsStdioTransport(options)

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

        val spawned = cp.spawn(options.command, options.args.toTypedArray(), spawnOpts)
        child = spawned
        spawned.stdout.on("data") { chunk: dynamic ->
            lineReader.feedStdout(chunk.toString())
        }
        spawned.stderr.on("data") { chunk: dynamic ->
            lineReader.feedStderr(chunk.toString())
        }
        spawned.on("error") { err: dynamic ->
            if (!closed) emitError(IllegalStateException(err?.message?.toString() ?: err.toString()))
        }
        spawned.on("close") { _: dynamic ->
            lineReader.end()
            closed = true
            emitClose()
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val proc = child ?: throw McpConnectionClosedError("StdioTransport not started")
        val line = encodeJsonRpcMessageToString(message) + "\n"
        proc.stdin.write(line, "utf8")
    }

    override suspend fun close() {
        if (closed && child == null) return
        closed = true
        val proc = child
        child = null
        if (proc != null) {
            runCatching { proc.stdin.end() }
            runCatching { proc.kill("SIGTERM") }
        }
        emitClose()
    }
}
