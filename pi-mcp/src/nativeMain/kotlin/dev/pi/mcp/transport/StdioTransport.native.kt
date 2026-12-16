package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    NativeUnsupportedStdioTransport(options)

/**
 * Native targets currently favor [StreamableHttpTransport] (especially on iOS where subprocess
 * spawning is prohibited by the sandbox) or [InMemoryTransport].
 */
private class NativeUnsupportedStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    override suspend fun start() {
        throw UnsupportedOperationException(
            "Stdio MCP subprocess transport ('${options.command}') is not enabled on this Native target; " +
                "use StreamableHttpTransport for cross-platform MCP servers.",
        )
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        throw UnsupportedOperationException("Stdio MCP transport is not started")
    }

    override suspend fun close() {
        emitClose()
    }
}
