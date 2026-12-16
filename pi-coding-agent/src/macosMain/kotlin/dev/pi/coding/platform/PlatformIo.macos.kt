@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.coding.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.toKString
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.fgets
import platform.posix.pclose
import platform.posix.popen

internal actual fun createNativeProcessExecutor(): ProcessExecutor = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.Default) {
        val escapedCwd = cwd.replace("'", "'\\''")
        val fullCmd = "cd '$escapedCwd' && ($command) 2>&1"
        val pipe = popen(fullCmd, "r")
            ?: return@withContext ProcessResult(output = "Failed to launch shell command", exitCode = 1)
        val sb = StringBuilder()
        memScoped {
            val buf = allocArray<ByteVar>(4096)
            while (true) {
                val line = fgets(buf, 4096, pipe)?.toKString() ?: break
                sb.append(line)
                onOutputChunk(line)
            }
        }
        val status = pclose(pipe)
        val exitCode = if (status >= 0) (status shr 8) and 0xFF else status
        ProcessResult(output = sb.toString(), exitCode = exitCode)
    }
}
