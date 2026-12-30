package dev.pik.mcp.transport

import dev.pik.mcp.protocol.JsonRpcMessage

internal actual fun createNativeStdioTransport(options: StdioTransportOptions): McpTransport =
    IosUnsupportedStdioTransport(options)

/**
 * iOS sandbox prohibits spawning arbitrary local subprocesses; use [StreamableHttpTransport].
 */
private class IosUnsupportedStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    override suspend fun start() {
        throw UnsupportedOperationException(
            "Stdio MCP subprocess transport ('${options.command}') is prohibited by the iOS sandbox; " +
                "use StreamableHttpTransport for remote MCP servers.",
        )
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        throw UnsupportedOperationException("Stdio MCP transport is not supported on iOS")
    }

    override suspend fun close() {
        emitClose()
    }
}
