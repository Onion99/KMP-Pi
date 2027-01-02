@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.cli

import dev.pik.ai.auth.openBrowserUrl
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.windows.CP_UTF8
import platform.windows.DWORDVar
import platform.windows.GetConsoleCP
import platform.windows.GetConsoleMode
import platform.windows.GetConsoleOutputCP
import platform.windows.GetStdHandle
import platform.windows.HANDLE
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.ReadFile
import platform.windows.STD_ERROR_HANDLE
import platform.windows.STD_INPUT_HANDLE
import platform.windows.STD_OUTPUT_HANDLE
import platform.windows.SetConsoleCP
import platform.windows.SetConsoleMode
import platform.windows.SetConsoleOutputCP
import platform.windows.WriteFile
import kotlin.system.exitProcess

private const val WIN_ENABLE_ECHO_INPUT: UInt = 0x0004u

public fun main(args: Array<String>) {
    val hasConsole = hasWin32ConsoleHandle(STD_OUTPUT_HANDLE) || hasWin32ConsoleHandle(STD_INPUT_HANDLE)
    val savedInCp = if (hasConsole) GetConsoleCP() else 0u
    val savedOutCp = if (hasConsole) GetConsoleOutputCP() else 0u
    if (hasConsole) {
        SetConsoleCP(CP_UTF8.toUInt())
        SetConsoleOutputCP(CP_UTF8.toUInt())
    }
    val code = try {
        executeNativeCli(args, MingwCliHost)
    } finally {
        if (hasConsole) {
            if (savedInCp != 0u) SetConsoleCP(savedInCp)
            if (savedOutCp != 0u) SetConsoleOutputCP(savedOutCp)
        }
    }
    exitProcess(code)
}

private fun hasWin32ConsoleHandle(stdHandleId: UInt): Boolean {
    val h = GetStdHandle(stdHandleId)
    if (h == null || h == INVALID_HANDLE_VALUE) return false
    return memScoped {
        val mode = alloc<DWORDVar>()
        GetConsoleMode(h, mode.ptr) != 0
    }
}

private fun writeWin32StdHandle(stdHandleId: UInt, bytes: ByteArray, length: Int) {
    if (length <= 0) return
    val handle: HANDLE = GetStdHandle(stdHandleId) ?: return
    if (handle == INVALID_HANDLE_VALUE) return
    memScoped {
        val written = alloc<DWORDVar>()
        var offset = 0
        bytes.usePinned { pinned ->
            while (offset < length) {
                val ok = WriteFile(
                    handle,
                    pinned.addressOf(offset),
                    (length - offset).toUInt(),
                    written.ptr,
                    null,
                ) != 0
                val n = written.value.toInt()
                if (!ok || n <= 0) break
                offset += n
            }
        }
    }
}

private fun readWin32StdinChunk(buf: ByteArray): Int {
    val handle: HANDLE = GetStdHandle(STD_INPUT_HANDLE) ?: return 0
    if (handle == INVALID_HANDLE_VALUE) return 0
    return memScoped {
        val readCount = alloc<DWORDVar>()
        val ok = buf.usePinned { pinned ->
            ReadFile(handle, pinned.addressOf(0), buf.size.toUInt(), readCount.ptr, null) != 0
        }
        if (!ok) 0 else readCount.value.toInt()
    }
}

internal object MingwCliHost : CliHost {
    private val lineReader = NativeStdinLineReader(::readWin32StdinChunk)

    override val isInteractiveTty: Boolean
        get() = hasWin32ConsoleHandle(STD_INPUT_HANDLE) && hasWin32ConsoleHandle(STD_OUTPUT_HANDLE)

    override val authTerminal: AuthTerminal
        get() = MingwAuthTerminal

    override fun writeStdout(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeWin32StdHandle(STD_OUTPUT_HANDLE, bytes, bytes.size)
    }

    override fun writeStderr(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeWin32StdHandle(STD_ERROR_HANDLE, bytes, bytes.size)
    }

    override fun openBufferedStdout(bufferBytes: Int): BufferedCliStdout =
        NativeByteBufferedStdout(bufferBytes) { bytes, len ->
            writeWin32StdHandle(STD_OUTPUT_HANDLE, bytes, len)
        }

    override suspend fun readInteractiveLine(): String? = withContext(Dispatchers.IO) {
        if (!hasWin32ConsoleHandle(STD_INPUT_HANDLE)) return@withContext null
        lineReader.readLine()
    }

    override suspend fun readStdinLine(): String? = withContext(Dispatchers.IO) {
        lineReader.readLine()
    }

    override suspend fun readPipedStdinText(maxBytes: Int): String = withContext(Dispatchers.IO) {
        readBoundedNativeStdinText(maxBytes, ::readWin32StdinChunk)
    }

    override fun registerShutdownHook(onShutdown: suspend () -> Unit): () -> Unit =
        NativeShutdownRegistry.register(onShutdown)

    internal suspend fun readSecretLine(prompt: String): String? = withContext(Dispatchers.IO) {
        writeStderr(prompt)
        val hIn = GetStdHandle(STD_INPUT_HANDLE)
        if (hIn == null || hIn == INVALID_HANDLE_VALUE) {
            return@withContext lineReader.readLine()
        }
        val origMode = memScoped {
            val m = alloc<DWORDVar>()
            if (GetConsoleMode(hIn, m.ptr) != 0) m.value else null
        }
        if (origMode == null) {
            return@withContext lineReader.readLine()
        }
        SetConsoleMode(hIn, origMode and WIN_ENABLE_ECHO_INPUT.inv())
        return@withContext try {
            lineReader.readLine()
        } finally {
            SetConsoleMode(hIn, origMode)
            writeStderr("\n")
        }
    }
}

private object MingwAuthTerminal : AuthTerminal {
    override val isInteractive: Boolean
        get() = MingwCliHost.isInteractiveTty

    override fun stdout(text: String) {
        MingwCliHost.writeStdout(text)
    }

    override fun stderr(text: String) {
        MingwCliHost.writeStderr(text)
    }

    override suspend fun readLine(prompt: String): String? {
        MingwCliHost.writeStderr(prompt)
        return MingwCliHost.readStdinLine()
    }

    override suspend fun readSecret(prompt: String): String? =
        MingwCliHost.readSecretLine(prompt)

    override fun openBrowser(url: String): Boolean = openBrowserUrl(url)
}
