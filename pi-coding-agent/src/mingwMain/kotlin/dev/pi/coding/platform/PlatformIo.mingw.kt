@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.coding.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix._pclose
import platform.posix._popen
import platform.posix.fgets
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.stat

internal actual fun nativePathInfo(path: String): NativePathInfo = memScoped {
    val cleaned = path.trimEnd('\\', '/').let { if (it.length == 2 && it[1] == ':') "$it\\" else it.ifEmpty { "\\" } }
    val st = alloc<stat>()
    if (stat(cleaned, st.ptr) != 0) {
        return NativePathInfo(exists = false, isDirectory = false, isFile = false, size = 0L, modifiedMs = 0L)
    }
    val mode = st.st_mode.toInt() and S_IFMT
    NativePathInfo(
        exists = true,
        isDirectory = mode == S_IFDIR,
        isFile = mode == S_IFREG,
        size = st.st_size.toLong(),
        modifiedMs = st.st_mtime * 1000L,
    )
}

internal actual fun nativeMakeDir(path: String): Boolean = mkdir(path) == 0

internal actual fun nativeTempDir(): String =
    getenv("TEMP")?.toKString()?.takeIf { it.isNotBlank() }
        ?: getenv("TMP")?.toKString()?.takeIf { it.isNotBlank() }
        ?: "."

internal actual fun nativeUserHomeDir(): String =
    getenv("USERPROFILE")?.toKString()?.takeIf { it.isNotBlank() }
        ?: getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() }
        ?: "."

internal actual fun nativeIsWindows(): Boolean = true

internal actual fun nativeRestrictPrivateFile(path: String) {
    // Windows ACLs govern user profile directories; POSIX mode bits do not apply.
}

internal actual fun createNativeProcessExecutor(): ProcessExecutor = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.Default) {
        val escapedCwd = cwd.replace("\"", "\"\"")
        val fullCmd = "cd /d \"$escapedCwd\" && ($command) 2>&1"
        val pipe = _popen(fullCmd, "r")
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
        val code = _pclose(pipe)
        ProcessResult(output = sb.toString(), exitCode = code)
    }
}
