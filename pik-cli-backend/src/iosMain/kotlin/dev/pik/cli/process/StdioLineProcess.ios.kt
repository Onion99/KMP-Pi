package dev.pik.cli.process

internal actual fun nativeIsCliProcessSupported(): Boolean = false

internal actual fun nativeResolveCliExecutable(command: String, cwd: String?): String? = null

internal actual suspend fun nativeSpawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess {
    throw UnsupportedOperationException(
        "Local CLI backend subprocesses ('${options.command}') are disabled on iOS mobile targets.",
    )
}

internal actual suspend fun nativeRunCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = CommandCaptureResult(
    exitCode = -1,
    stdout = "",
    stderr = "Local CLI backends are not supported on iOS mobile targets.",
)

internal actual fun nativeRunCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int = 1

internal actual fun nativeAppendDebugLogLine(path: String, line: String) {}

internal actual fun nativeFlushCliDebugLogs() {}

internal actual fun nativeCloseCliDebugLog(path: String) {}

internal actual fun nativeCliFileFingerprint(path: String): String? = null

internal actual fun nativeCliAuthMetadataFingerprint(providerId: String): String = ""

internal actual fun nativeCliPathEnvFingerprint(): String = ""

internal actual fun nativeCliCurrentWorkingDir(): String = "/"

internal actual fun nativeCliDefaultDiscoveryCachePath(): String? = null

internal actual fun nativeReadCliCacheText(path: String): String? = null

internal actual fun nativeWriteCliCacheText(path: String, text: String) {}

internal actual fun nativeCreatePrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    throw UnsupportedOperationException("Temp files for CLI backends are not supported on iOS mobile targets.")
}

internal actual fun nativeDeleteTempFileQuietly(path: String) {}
