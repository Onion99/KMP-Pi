@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.cli

import dev.pik.ai.auth.openBrowserUrl
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.posix.EAGAIN
import platform.posix.ECHO
import platform.posix.EINTR
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLNVAL
import platform.posix.POLLOUT
import platform.posix.SIGPIPE
import platform.posix.SIG_IGN
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.TCSANOW
import platform.posix.errno
import platform.posix.isatty
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.signal
import platform.posix.tcgetattr
import platform.posix.tcsetattr
import platform.posix.termios
import platform.posix.write
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
    signal(SIGPIPE, SIG_IGN)
    val code = executeNativeCli(args, LinuxCliHost)
    exitProcess(code)
}

private fun writeLinuxFdAll(fd: Int, bytes: ByteArray, length: Int) {
    if (length <= 0) return
    var offset = 0
    var eagainRetries = 0
    bytes.usePinned { pinned ->
        while (offset < length) {
            val n = write(fd, pinned.addressOf(offset), (length - offset).convert()).toInt()
            if (n > 0) {
                offset += n
                eagainRetries = 0
            } else if (n < 0 && errno == EINTR) {
                continue
            } else if (n < 0 && errno == EAGAIN) {
                if (++eagainRetries > 50) break
                val canWrite = memScoped {
                    val pfd = alloc<pollfd>().apply {
                        this.fd = fd
                        events = POLLOUT.convert()
                    }
                    var pr: Int
                    do {
                        pr = poll(pfd.ptr, 1u.convert(), 100)
                    } while (pr < 0 && errno == EINTR)
                    val rev = pfd.revents.toInt()
                    pr > 0 && (rev and POLLOUT) != 0 && (rev and (POLLERR or POLLHUP or POLLNVAL)) == 0
                }
                if (!canWrite) break
            } else {
                break
            }
        }
    }
}

private fun readLinuxStdinChunk(buf: ByteArray): Int =
    buf.usePinned { pinned ->
        while (true) {
            val n = read(STDIN_FILENO, pinned.addressOf(0), buf.size.convert()).toInt()
            if (n < 0 && errno == EINTR) continue
            return@usePinned if (n > 0) n else 0
        }
        0
    }

internal object LinuxCliHost : CliHost {
    private val lineReader = NativeStdinLineReader(::readLinuxStdinChunk)

    override val isInteractiveTty: Boolean
        get() = isatty(STDIN_FILENO) != 0 && isatty(STDOUT_FILENO) != 0

    override val authTerminal: AuthTerminal
        get() = LinuxAuthTerminal

    override fun writeStdout(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeLinuxFdAll(STDOUT_FILENO, bytes, bytes.size)
    }

    override fun writeStderr(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeLinuxFdAll(STDERR_FILENO, bytes, bytes.size)
    }

    override fun openBufferedStdout(bufferBytes: Int): BufferedCliStdout =
        NativeByteBufferedStdout(bufferBytes) { bytes, len ->
            writeLinuxFdAll(STDOUT_FILENO, bytes, len)
        }

    override suspend fun readInteractiveLine(): String? = withContext(Dispatchers.IO) {
        if (isatty(STDIN_FILENO) == 0) return@withContext null
        lineReader.readLine()
    }

    override suspend fun readStdinLine(): String? = withContext(Dispatchers.IO) {
        lineReader.readLine()
    }

    override suspend fun readPipedStdinText(maxBytes: Int): String = withContext(Dispatchers.IO) {
        readBoundedNativeStdinText(maxBytes, ::readLinuxStdinChunk)
    }

    override fun registerShutdownHook(onShutdown: suspend () -> Unit): () -> Unit =
        NativeShutdownRegistry.register(onShutdown)

    internal suspend fun readSecretLine(prompt: String): String? = withContext(Dispatchers.IO) {
        writeStderr(prompt)
        if (isatty(STDIN_FILENO) == 0) {
            return@withContext lineReader.readLine()
        }
        memScoped {
            val orig = alloc<termios>()
            if (tcgetattr(STDIN_FILENO, orig.ptr) != 0) {
                return@withContext lineReader.readLine()
            }
            val noEcho = alloc<termios>()
            tcgetattr(STDIN_FILENO, noEcho.ptr)
            noEcho.c_lflag = (noEcho.c_lflag.toULong() and ECHO.toULong().inv()).convert()
            tcsetattr(STDIN_FILENO, TCSANOW, noEcho.ptr)
            try {
                lineReader.readLine()
            } finally {
                tcsetattr(STDIN_FILENO, TCSANOW, orig.ptr)
                writeStderr("\n")
            }
        }
    }
}

private object LinuxAuthTerminal : AuthTerminal {
    override val isInteractive: Boolean
        get() = LinuxCliHost.isInteractiveTty

    override fun stdout(text: String) {
        LinuxCliHost.writeStdout(text)
    }

    override fun stderr(text: String) {
        LinuxCliHost.writeStderr(text)
    }

    override suspend fun readLine(prompt: String): String? {
        LinuxCliHost.writeStderr(prompt)
        return LinuxCliHost.readStdinLine()
    }

    override suspend fun readSecret(prompt: String): String? =
        LinuxCliHost.readSecretLine(prompt)

    override fun openBrowser(url: String): Boolean = openBrowserUrl(url)
}
