package dev.pik.mcp.transport

public data class StdioTransportOptions(
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val cwd: String? = null,
    val inheritEnv: Boolean = true,
    val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    val maxStderrBytes: Int = DEFAULT_MAX_STDERR_BYTES,
    val closeTimeoutMs: Long = DEFAULT_CLOSE_TIMEOUT_MS,
)

/**
 * Creates a local subprocess stdio JSON-RPC [McpTransport] for the current platform.
 */
public expect fun createStdioTransport(options: StdioTransportOptions): McpTransport
