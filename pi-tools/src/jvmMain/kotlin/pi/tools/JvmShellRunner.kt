package pi.tools

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class JvmShellRunner(
    private val workspaceRoot: Path,
    private val config: JvmShellConfig = JvmShellConfig(),
    private val sourceEnvironmentProvider: () -> Map<String, String> = { System.getenv() },
    private val isWindows: Boolean = isWindowsOperatingSystem(),
    private val startProcess: (ProcessBuilder) -> Process = ProcessBuilder::start,
) : WorkspaceProcessOperations {
    fun defaultShellKind(): ShellKind = when (config.preference) {
        JvmShellPreference.AUTO ->
            if (isWindows && config.bashExecutable == null) ShellKind.POWERSHELL else ShellKind.BASH
        JvmShellPreference.POWERSHELL -> ShellKind.POWERSHELL
        JvmShellPreference.GIT_BASH,
        JvmShellPreference.BASH,
        -> ShellKind.BASH
    }

    override suspend fun executeCommand(
        shell: ShellKind,
        command: String,
        timeoutSeconds: Double?,
        onOutput: suspend (String) -> Unit,
    ): ProcessExecutionResult {
        currentCoroutineContext().ensureActive()

        if (!Files.isDirectory(workspaceRoot)) {
            return ProcessExecutionResult.Rejected(
                ToolErrorCode.NOT_FOUND,
                "Workspace root directory does not exist: $workspaceRoot",
            )
        }

        val sourceEnv = sourceEnvironmentProvider()
        val executable = when (val resolved = resolveExecutable(shell, sourceEnv)) {
            is ShellResolution.Rejected -> return ProcessExecutionResult.Rejected(resolved.code, resolved.message)
            is ShellResolution.Ready -> resolved.executable
        }

        val filteredEnv = buildFilteredEnvironment(sourceEnv, config, isWindows)
        val invocation = buildInvocation(shell, executable, command)

        val processBuilder = ProcessBuilder(invocation.commandLine)
            .directory(workspaceRoot.toFile())
            .redirectErrorStream(true)
        processBuilder.environment().apply {
            clear()
            putAll(filteredEnv)
        }

        val effectiveTimeoutSeconds = timeoutSeconds ?: config.defaultTimeoutSeconds
        val timeoutMillis = effectiveTimeoutSeconds?.let { seconds ->
            (seconds * 1000.0).roundToLong().coerceAtLeast(1L)
        }

        var startedProcess: Process? = null
        val process = try {
            withContext(Dispatchers.IO) {
                startProcess(processBuilder).also { startedProcess = it }
            }
        } catch (failure: CancellationException) {
            // Dispatcher handoff can discard the launch result after the process starts.
            startedProcess?.let { started ->
                withContext(NonCancellable + Dispatchers.IO) { cleanupProcessAndStreams(started) }
            }
            throw failure
        } catch (failure: IOException) {
            return ProcessExecutionResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "Failed to start ${shell.displayName}: ${failure.message ?: "I/O error"}",
            )
        }

        return runStartedProcess(
            process = process,
            stdinPayload = invocation.stdinPayload,
            timeoutMillis = timeoutMillis,
            effectiveTimeoutSeconds = effectiveTimeoutSeconds,
            onOutput = onOutput,
        )
    }

    private suspend fun runStartedProcess(
        process: Process,
        stdinPayload: ByteArray?,
        timeoutMillis: Long?,
        effectiveTimeoutSeconds: Double?,
        onOutput: suspend (String) -> Unit,
    ): ProcessExecutionResult {
        val stopCause = AtomicReference(StopCause.NONE)
        val outputBuffer = RollingOutputBuffer(config.maxCaptureBytes)
        val utf8Decoder = Utf8ChunkDecoder(throwOnInvalidSequence = false)
        val bufferLock = Any()

        try {
            return coroutineScope {
                val cancellationWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        continuation.invokeOnCancellation {
                            if (stopCause.get() == StopCause.NONE) {
                                destroyProcessTreeForcibly(process)
                            }
                        }
                    }
                }
                try {
                    ensureActive()

                    val timeoutJob = timeoutMillis?.let { delayMs ->
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            delay(delayMs)
                            if (stopCause.compareAndSet(StopCause.NONE, StopCause.TIMED_OUT)) {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    destroyProcessTree(process, isWindows)
                                }
                            }
                        }
                    }

                    val readerJob = async(Dispatchers.IO) {
                        val readBuf = ByteArray(READ_CHUNK_BYTES)
                        val stream = process.inputStream
                        while (true) {
                            val count = try {
                                stream.read(readBuf)
                            } catch (_: IOException) {
                                -1
                            }
                            if (count < 0) break
                            if (count == 0) continue

                            val chunkBytes = readBuf.copyOf(count)
                            val emitted = synchronized(bufferLock) {
                                val decoded = utf8Decoder.decode(chunkBytes)
                                if (decoded.isEmpty()) "" else outputBuffer.append(decoded)
                            }
                            if (emitted.isNotEmpty()) {
                                onOutput(emitted)
                            }
                        }
                    }

                    withContext(Dispatchers.IO) {
                        try {
                            process.outputStream.use { out ->
                                if (stdinPayload != null) out.write(stdinPayload)
                            }
                        } catch (_: IOException) {
                        }
                    }

                    val exitCode = withContext(Dispatchers.IO) {
                        waitForProcessExit(process)
                    }
                    stopCause.compareAndSet(StopCause.NONE, StopCause.EXITED)
                    timeoutJob?.cancel()
                    cancellationWatcher.cancel()

                    val drained = withTimeoutOrNull(DRAIN_GRACE_MILLIS) {
                        readerJob.await()
                    }
                    if (drained == null) {
                        destroyProcessTreeForcibly(process)
                        val drainedAfterKill = withTimeoutOrNull(DRAIN_GRACE_MILLIS) {
                            readerJob.await()
                        }
                        if (drainedAfterKill == null) {
                            readerJob.cancel()
                        }
                    }

                    ensureActive()

                    val trailingEmitted: String
                    val snapshot = synchronized(bufferLock) {
                        val tail = utf8Decoder.finish()
                        trailingEmitted = if (tail.isEmpty()) "" else outputBuffer.append(tail)
                        outputBuffer.finish()
                    }
                    if (trailingEmitted.isNotEmpty()) {
                        onOutput(trailingEmitted)
                    }

                    if (stopCause.get() == StopCause.TIMED_OUT) {
                        ProcessExecutionResult.TimedOut(
                            timeoutSeconds = effectiveTimeoutSeconds!!,
                            output = snapshot.text,
                            totalOutputLines = snapshot.totalLines,
                            totalOutputBytes = snapshot.totalBytes,
                            captureTruncated = snapshot.captureTruncated,
                        )
                    } else {
                        ProcessExecutionResult.Completed(
                            exitCode = exitCode,
                            output = snapshot.text,
                            totalOutputLines = snapshot.totalLines,
                            totalOutputBytes = snapshot.totalBytes,
                            captureTruncated = snapshot.captureTruncated,
                        )
                    }
                } finally {
                    cancellationWatcher.cancel()
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                cleanupProcessAndStreams(process)
            }
        }
    }

    private fun resolveExecutable(shell: ShellKind, sourceEnv: Map<String, String>): ShellResolution =
        when (shell) {
            ShellKind.BASH -> resolveBashExecutable(sourceEnv)
            ShellKind.POWERSHELL -> resolvePowerShellExecutable(sourceEnv)
        }

    private fun resolveBashExecutable(sourceEnv: Map<String, String>): ShellResolution {
        config.bashExecutable?.let { configured ->
            val candidate = configured.toAbsolutePath().normalize()
            return if (isExecutableFile(candidate)) {
                ShellResolution.Ready(candidate)
            } else {
                ShellResolution.Rejected(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Configured bash executable does not exist or is not executable: $candidate",
                )
            }
        }

        if (isWindows) {
            val found = findWindowsGitBash(sourceEnv)
            return if (found != null) {
                ShellResolution.Ready(found)
            } else {
                ShellResolution.Rejected(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Git Bash executable was not found on Windows; configure bashExecutable or use powershell",
                )
            }
        }

        val standardUnixCandidates = listOf(
            Path.of("/bin/bash"),
            Path.of("/usr/bin/bash"),
            Path.of("/usr/local/bin/bash"),
            Path.of("/opt/homebrew/bin/bash"),
        )
        for (candidate in standardUnixCandidates) {
            if (isExecutableFile(candidate)) return ShellResolution.Ready(candidate)
        }
        findExecutableOnPath("bash", sourceEnv)?.let { return ShellResolution.Ready(it) }
        return ShellResolution.Rejected(ToolErrorCode.EXECUTION_FAILED, "Bash executable was not found")
    }

    private fun resolvePowerShellExecutable(sourceEnv: Map<String, String>): ShellResolution {
        config.powerShellExecutable?.let { configured ->
            val candidate = configured.toAbsolutePath().normalize()
            return if (isExecutableFile(candidate)) {
                ShellResolution.Ready(candidate)
            } else {
                ShellResolution.Rejected(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Configured PowerShell executable does not exist or is not executable: $candidate",
                )
            }
        }

        if (isWindows) {
            val systemRoot = envValueIgnoreCase(sourceEnv, "SystemRoot")
                ?: envValueIgnoreCase(sourceEnv, "windir")
            if (!systemRoot.isNullOrBlank()) {
                val standard = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
                if (isExecutableFile(standard)) return ShellResolution.Ready(standard)
            }
            findExecutableOnPath("powershell.exe", sourceEnv)?.let { return ShellResolution.Ready(it) }
            findExecutableOnPath("pwsh.exe", sourceEnv)?.let { return ShellResolution.Ready(it) }
            return ShellResolution.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "PowerShell executable was not found on Windows",
            )
        }

        findExecutableOnPath("pwsh", sourceEnv)?.let { return ShellResolution.Ready(it) }
        return ShellResolution.Rejected(ToolErrorCode.EXECUTION_FAILED, "PowerShell executable (pwsh) was not found")
    }

    private fun findWindowsGitBash(sourceEnv: Map<String, String>): Path? {
        val roots = listOfNotNull(
            envValueIgnoreCase(sourceEnv, "ProgramFiles"),
            envValueIgnoreCase(sourceEnv, "ProgramW6432"),
            envValueIgnoreCase(sourceEnv, "ProgramFiles(x86)"),
            envValueIgnoreCase(sourceEnv, "LocalAppData")?.let { "$it\\Programs" },
        ).distinct()
        for (base in roots) {
            for (suffix in listOf("Git\\bin\\bash.exe", "Git\\usr\\bin\\bash.exe")) {
                val candidate = Path.of(base, suffix)
                if (isExecutableFile(candidate)) return candidate
            }
        }

        findExecutableOnPath("git.exe", sourceEnv)?.let { gitExe ->
            val gitHome = gitExe.parent?.parent
            if (gitHome != null) {
                for (suffix in listOf("bin\\bash.exe", "usr\\bin\\bash.exe")) {
                    val candidate = gitHome.resolve(suffix)
                    if (isExecutableFile(candidate)) return candidate
                }
            }
        }

        val pathValue = envValueIgnoreCase(sourceEnv, "PATH") ?: return null
        for (entry in pathValue.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val dir = try {
                Path.of(entry.trim())
            } catch (_: Exception) {
                continue
            }
            val normalizedDir = dir.toAbsolutePath().normalize().toString().lowercase(Locale.ROOT)
            // Skip Windows System32/SysWOW64 where bash.exe is the WSL launcher, not Git Bash.
            if (normalizedDir.endsWith("\\system32") || normalizedDir.endsWith("\\syswow64")) {
                continue
            }
            val candidate = dir.resolve("bash.exe")
            if (isExecutableFile(candidate)) return candidate
        }
        return null
    }

    private fun findExecutableOnPath(executableName: String, sourceEnv: Map<String, String>): Path? {
        val pathValue = if (isWindows) {
            envValueIgnoreCase(sourceEnv, "PATH")
        } else {
            sourceEnv["PATH"]
        } ?: return null

        for (entry in pathValue.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val candidate = try {
                Path.of(entry.trim(), executableName)
            } catch (_: Exception) {
                continue
            }
            if (isExecutableFile(candidate)) return candidate.toAbsolutePath().normalize()
        }
        return null
    }

    private fun isExecutableFile(path: Path): Boolean = try {
        Files.isRegularFile(path) && Files.isExecutable(path)
    } catch (_: Exception) {
        false
    }

    private fun envValueIgnoreCase(env: Map<String, String>, key: String): String? =
        env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    private fun buildInvocation(shell: ShellKind, executable: Path, command: String): ShellInvocation =
        when (shell) {
            ShellKind.BASH -> ShellInvocation(
                commandLine = listOf(executable.toString(), "-c", command),
                stdinPayload = null,
            )
            ShellKind.POWERSHELL -> {
                val encodedCommand = Base64.getEncoder().encodeToString(command.encodeToByteArray())
                val wrapper = buildString {
                    append("\$__u = New-Object System.Text.UTF8Encoding(\$false); ")
                    append("[Console]::InputEncoding = \$__u; ")
                    append("[Console]::OutputEncoding = \$__u; ")
                    append("\$OutputEncoding = \$__u; ")
                    append("\$global:LASTEXITCODE = 0; ")
                    append("\$__src = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('")
                    append(encodedCommand)
                    append("')); ")
                    append("\$null = [scriptblock]::Create(\$__src); ")
                    append("if (-not \$?) { exit 1 }; ")
                    append(
                        ". ([scriptblock]::Create(\$__src + [Environment]::NewLine + " +
                            "'if (-not \$?) { if (\$null -ne \$LASTEXITCODE -and \$LASTEXITCODE -ne 0) { exit \$LASTEXITCODE } else { exit 1 } }'))",
                    )
                }
                if (wrapper.length <= MAX_POWERSHELL_ARG_CHARS) {
                    ShellInvocation(
                        commandLine = listOf(
                            executable.toString(),
                            "-NoLogo",
                            "-NoProfile",
                            "-NonInteractive",
                            "-Command",
                            wrapper,
                        ),
                        stdinPayload = null,
                    )
                } else {
                    ShellInvocation(
                        commandLine = listOf(
                            executable.toString(),
                            "-NoLogo",
                            "-NoProfile",
                            "-NonInteractive",
                            "-Command",
                            "-",
                        ),
                        stdinPayload = "$wrapper\nif (-not \$?) { exit 1 }\nexit 0\n".toByteArray(Charsets.US_ASCII),
                    )
                }
            }
        }

    private enum class StopCause {
        NONE,
        EXITED,
        TIMED_OUT,
    }

    private data class ShellInvocation(
        val commandLine: List<String>,
        val stdinPayload: ByteArray?,
    )

    private sealed interface ShellResolution {
        data class Ready(val executable: Path) : ShellResolution
        data class Rejected(val code: ToolErrorCode, val message: String) : ShellResolution
    }

    private companion object {
        const val READ_CHUNK_BYTES = 8192
        const val DRAIN_GRACE_MILLIS = 500L
        const val MAX_POWERSHELL_ARG_CHARS = 24_000
        const val GRACEFUL_WAIT_MILLIS = 150L
        const val REAP_WAIT_MILLIS = 2_000L

        fun waitForProcessExit(process: Process): Int = try {
            process.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            destroyProcessTreeForcibly(process)
            try {
                process.exitValue()
            } catch (_: IllegalThreadStateException) {
                -1
            }
        }

        fun destroyProcessTree(process: Process, isWindows: Boolean) {
            val initialDescendants = collectDescendantsBottomUp(process)
            for (descendant in initialDescendants) {
                try {
                    descendant.destroy()
                } catch (_: Exception) {
                }
            }
            try {
                process.toHandle().destroy()
            } catch (_: Exception) {
            }

            if (!isWindows) {
                try {
                    process.waitFor(GRACEFUL_WAIT_MILLIS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val remainingDescendants = (initialDescendants + collectDescendantsBottomUp(process)).distinct()
            destroyProcessTreeForcibly(process, remainingDescendants)
        }

        fun destroyProcessTreeForcibly(
            process: Process,
            descendants: List<ProcessHandle> = collectDescendantsBottomUp(process),
        ) {
            for (descendant in descendants) {
                try {
                    if (descendant.isAlive) {
                        descendant.destroyForcibly()
                    }
                } catch (_: Exception) {
                }
            }
            try {
                if (process.isAlive) {
                    process.toHandle().destroyForcibly()
                }
            } catch (_: Exception) {
            }
        }

        fun collectDescendantsBottomUp(process: Process): List<ProcessHandle> = try {
            process.toHandle().descendants().use { stream ->
                val list = mutableListOf<ProcessHandle>()
                stream.forEach { list.add(it) }
                list.asReversed()
            }
        } catch (_: Exception) {
            emptyList()
        }

        fun cleanupProcessAndStreams(process: Process) {
            val hasAlive = try {
                process.isAlive || collectDescendantsBottomUp(process).any { it.isAlive }
            } catch (_: Exception) {
                false
            }
            if (hasAlive) {
                destroyProcessTreeForcibly(process)
                try {
                    process.waitFor(REAP_WAIT_MILLIS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
        }

        fun closeQuietly(closeable: AutoCloseable) {
            try {
                closeable.close()
            } catch (_: Exception) {
            }
        }
    }
}
