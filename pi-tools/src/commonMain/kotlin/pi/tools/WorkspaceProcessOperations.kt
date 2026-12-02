package pi.tools

sealed interface ProcessExecutionResult {
    data class Completed(
        val exitCode: Int,
        val output: String,
        val totalOutputLines: Int,
        val totalOutputBytes: Long,
        val captureTruncated: Boolean = false,
    ) : ProcessExecutionResult

    data class TimedOut(
        val timeoutSeconds: Double,
        val output: String,
        val totalOutputLines: Int,
        val totalOutputBytes: Long,
        val captureTruncated: Boolean = false,
    ) : ProcessExecutionResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
    ) : ProcessExecutionResult
}

fun interface WorkspaceProcessOperations {
    /**
     * Executes [command] in the workspace root using [shell], streaming decoded UTF-8 output chunks
     * to [onOutput] and respecting [timeoutSeconds] and coroutine cancellation.
     */
    suspend fun executeCommand(
        shell: ShellKind,
        command: String,
        timeoutSeconds: Double?,
        onOutput: suspend (String) -> Unit,
    ): ProcessExecutionResult
}
