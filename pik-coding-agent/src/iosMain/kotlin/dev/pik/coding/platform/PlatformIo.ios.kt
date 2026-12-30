package dev.pik.coding.platform

internal actual fun nativeCopyToClipboard(text: String): Boolean = false

internal actual suspend fun nativeReadClipboard(): ClipboardPayload? = null

internal actual suspend fun nativeOpenExternalEditor(initialText: String, extension: String): String? = null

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

internal actual suspend fun nativeRunSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = null

internal actual suspend fun nativeStreamSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? = null
