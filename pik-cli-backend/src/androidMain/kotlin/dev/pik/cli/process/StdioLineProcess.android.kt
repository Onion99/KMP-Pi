package dev.pik.cli.process

public actual fun isCliProcessSupported(): Boolean = false

public actual fun resolveCliExecutable(command: String, cwd: String?): String? = null

public actual suspend fun spawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess {
    throw UnsupportedOperationException(
        "Local CLI backend subprocesses ('${options.command}') are disabled on Android mobile targets.",
    )
}

public actual suspend fun runCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = CommandCaptureResult(
    exitCode = -1,
    stdout = "",
    stderr = "Local CLI backends are not supported on Android mobile targets.",
)

public actual fun runCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int = 1

public actual fun appendDebugLogLine(path: String, line: String) {}

public actual fun flushCliDebugLogs() {}

public actual fun closeCliDebugLog(path: String) {}

public actual fun cliFileFingerprint(path: String): String? = null

public actual fun cliAuthMetadataFingerprint(providerId: String): String = ""

public actual fun cliPathEnvFingerprint(): String = ""

public actual fun cliCurrentWorkingDir(): String = "/"

public actual fun cliDefaultDiscoveryCachePath(): String? = null

public actual fun readCliCacheText(path: String): String? = null

public actual fun writeCliCacheText(path: String, text: String) {}

public actual fun createPrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    throw UnsupportedOperationException("Temp files for CLI backends are not supported on Android mobile targets.")
}

public actual fun deleteTempFileQuietly(path: String) {}
