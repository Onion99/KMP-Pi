package dev.pik.cli.process

import kotlinx.coroutines.Deferred

public data class LineProcessOptions(
    val command: String,
    val args: List<String> = emptyList(),
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val removeEnvKeys: Set<String> = emptySet(),
    val inheritEnv: Boolean = true,
    val maxLineBytes: Int = 16 * 1024 * 1024,
    val maxStderrBytes: Int = 16 * 1024,
    val closeTimeoutMs: Long = 2_000L,
    val debugLogSink: ((direction: String, line: String) -> Unit)? = null,
)

public data class CommandCaptureResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

public class CliProcessExitedException(
    public val exitCode: Int?,
    public val stderrTail: String,
    message: String = buildString {
        append("CLI process exited")
        if (exitCode != null) append(" with code $exitCode")
        val tail = stderrTail.trim()
        if (tail.isNotEmpty()) append(": ${tail.takeLast(600)}")
    },
) : IllegalStateException(message)

public class CliLineOverflowException(
    public val maxLineChars: Int,
    public val droppedChars: Int,
    message: String = "CLI stdout line exceeded limit ($droppedChars > $maxLineChars chars); aborting stream to prevent RPC hang",
) : IllegalStateException(message)

/**
 * Bidirectional newline-delimited UTF-8 stdio subprocess abstraction.
 */
public interface StdioLineProcess {
    public val isAlive: Boolean
    public val exitCode: Deferred<Int>

    /** Reads the next complete stdout line (without trailing CR/LF), or `null` on EOF. */
    public suspend fun readLine(): String?

    /** Writes a single line plus `\n` to stdin and flushes. */
    public suspend fun writeLine(line: String)

    /** Closes stdin to signal EOF to the child process. */
    public fun closeStdin()

    /** Returns the bounded trailing stderr output captured from the child process. */
    public fun stderrTail(): String

    /** Dynamically updates or detaches the wire debug log sink on a live or pooled process. */
    public fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {}

    /** Gracefully terminates the child process and its descendant process tree. */
    public suspend fun close(graceMs: Long = 500L, destroyGraceMs: Long = 2_000L)
}

public fun interface LineProcessFactory {
    public suspend fun spawn(options: LineProcessOptions): StdioLineProcess
}

public fun interface OneShotCommandRunner {
    public suspend fun run(
        command: String,
        args: List<String>,
        cwd: String?,
        env: Map<String, String>,
        removeEnvKeys: Set<String>,
        timeoutMs: Long,
    ): CommandCaptureResult
}

public expect fun isCliProcessSupported(): Boolean

public expect fun resolveCliExecutable(command: String, cwd: String? = null): String?

public expect suspend fun spawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess

public expect suspend fun runCliCommandCapture(
    command: String,
    args: List<String> = emptyList(),
    cwd: String? = null,
    env: Map<String, String> = emptyMap(),
    removeEnvKeys: Set<String> = emptySet(),
    timeoutMs: Long = 10_000L,
): CommandCaptureResult

public expect fun runCliInteractiveInheritTty(
    command: String,
    args: List<String> = emptyList(),
    cwd: String? = null,
    env: Map<String, String> = emptyMap(),
    removeEnvKeys: Set<String> = emptySet(),
): Int

public expect fun appendDebugLogLine(path: String, line: String)

public expect fun flushCliDebugLogs()

public expect fun closeCliDebugLog(path: String)

public expect fun cliFileFingerprint(path: String): String?

public expect fun cliAuthMetadataFingerprint(providerId: String): String

public expect fun cliPathEnvFingerprint(): String

public expect fun cliCurrentWorkingDir(): String

public expect fun cliDefaultDiscoveryCachePath(): String?

public expect fun readCliCacheText(path: String): String?

public expect fun writeCliCacheText(path: String, text: String)

public expect fun createPrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String

public expect fun deleteTempFileQuietly(path: String)

public val DefaultLineProcessFactory: LineProcessFactory = LineProcessFactory { options ->
    spawnStdioLineProcess(options)
}

public val DefaultOneShotCommandRunner: OneShotCommandRunner = OneShotCommandRunner { command, args, cwd, env, removeEnvKeys, timeoutMs ->
    runCliCommandCapture(command, args, cwd, env, removeEnvKeys, timeoutMs)
}
