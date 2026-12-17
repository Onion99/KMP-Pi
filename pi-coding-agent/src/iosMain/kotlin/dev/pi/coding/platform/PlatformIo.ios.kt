package dev.pi.coding.platform

internal actual fun nativeCopyToClipboard(text: String): Boolean = false

internal actual fun createNativeProcessExecutor(): ProcessExecutor = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = ProcessResult(
        output = "Subprocess execution is not supported in the iOS sandbox.",
        exitCode = 1,
    )
}
