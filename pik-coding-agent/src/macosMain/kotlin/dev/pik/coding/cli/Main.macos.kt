@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.cli

import dev.pik.ai.auth.AppleAuthHooks
import dev.pik.ai.auth.openBrowserUrl
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSProcessInfo
import platform.posix.EAGAIN
import platform.posix.ECHO
import platform.posix.EINTR
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.F_SETFD
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLNVAL
import platform.posix.POLLOUT
import platform.posix.RTLD_LAZY
import platform.posix.SIGPIPE
import platform.posix.SIG_IGN
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.TCSANOW
import platform.posix.X_OK
import platform.posix._exit
import platform.posix.access
import platform.posix.close
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.dup2
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.isatty
import platform.posix.open
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.signal
import platform.posix.tcgetattr
import platform.posix.tcsetattr
import platform.posix.termios
import platform.posix.waitpid
import platform.posix.write
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
    signal(SIGPIPE, SIG_IGN)
    if (AppleAuthHooks.browserUrlOpener == null) {
        AppleAuthHooks.browserUrlOpener = ::openMacOsBrowserUrl
    }
    val code = executeNativeCli(args, MacOsCliHost)
    exitProcess(code)
}

private typealias MacCliExecveFn =
    CPointer<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>

private fun openMacOsBrowserUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
        return false
    }
    val openBin = "/usr/bin/open"
    if (access(openBin, X_OK) != 0) return false
    val execveSym = dlsym(dlopen(null, RTLD_LAZY), "execve") ?: return false
    val execveFn: MacCliExecveFn = execveSym.reinterpret()
    return memScoped {
        val argv = allocArray<CPointerVar<ByteVar>>(3)
        argv[0] = openBin.cstr.ptr
        argv[1] = trimmed.cstr.ptr
        argv[2] = null
        val envEntries = ArrayList<String>()
        for ((kObj, vObj) in NSProcessInfo.processInfo.environment) {
            val k = kObj as? String ?: continue
            val v = vObj as? String ?: continue
            envEntries.add("$k=$v")
        }
        val envp = allocArray<CPointerVar<ByteVar>>(envEntries.size + 1)
        for (i in envEntries.indices) envp[i] = envEntries[i].cstr.ptr
        envp[envEntries.size] = null
        val execPtr = openBin.cstr.getPointer(this)
        val devNullR = open("/dev/null", O_RDONLY).also { fd ->
            if (fd >= 0) {
                val f = fcntl(fd, F_GETFD, 0)
                if (f >= 0) fcntl(fd, F_SETFD, f or FD_CLOEXEC)
            }
        }
        val devNullW = open("/dev/null", O_WRONLY).also { fd ->
            if (fd >= 0) {
                val f = fcntl(fd, F_GETFD, 0)
                if (f >= 0) fcntl(fd, F_SETFD, f or FD_CLOEXEC)
            }
        }
        val pid = fork()
        if (pid < 0) {
            if (devNullR >= 0) close(devNullR)
            if (devNullW >= 0) close(devNullW)
            return@memScoped false
        }
        if (pid == 0) {
            if (devNullR >= 0) {
                dup2(devNullR, STDIN_FILENO)
                if (devNullR > STDERR_FILENO) close(devNullR)
            }
            if (devNullW >= 0) {
                dup2(devNullW, STDOUT_FILENO)
                dup2(devNullW, STDERR_FILENO)
                if (devNullW > STDERR_FILENO) close(devNullW)
            }
            execveFn(execPtr, argv, envp)
            _exit(127)
        }
        if (devNullR >= 0) close(devNullR)
        if (devNullW >= 0) close(devNullW)
        val status = alloc<IntVar>()
        while (true) {
            val r = waitpid(pid, status.ptr, 0)
            if (r < 0 && errno == EINTR) continue
            break
        }
        status.value == 0
    }
}

private fun writeMacOsFdAll(fd: Int, bytes: ByteArray, length: Int) {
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
                        pr = poll(pfd.ptr, 1u, 100)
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

private fun readMacOsStdinChunk(buf: ByteArray): Int =
    buf.usePinned { pinned ->
        while (true) {
            val n = read(STDIN_FILENO, pinned.addressOf(0), buf.size.convert()).toInt()
            if (n < 0 && errno == EINTR) continue
            return@usePinned if (n > 0) n else 0
        }
        0
    }

internal object MacOsCliHost : CliHost {
    private val lineReader = NativeStdinLineReader(::readMacOsStdinChunk)

    override val isInteractiveTty: Boolean
        get() = isatty(STDIN_FILENO) != 0 && isatty(STDOUT_FILENO) != 0

    override val authTerminal: AuthTerminal
        get() = MacOsAuthTerminal

    override fun writeStdout(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeMacOsFdAll(STDOUT_FILENO, bytes, bytes.size)
    }

    override fun writeStderr(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        writeMacOsFdAll(STDERR_FILENO, bytes, bytes.size)
    }

    override fun openBufferedStdout(bufferBytes: Int): BufferedCliStdout =
        NativeByteBufferedStdout(bufferBytes) { bytes, len ->
            writeMacOsFdAll(STDOUT_FILENO, bytes, len)
        }

    override suspend fun readInteractiveLine(): String? = withContext(Dispatchers.IO) {
        if (isatty(STDIN_FILENO) == 0) return@withContext null
        lineReader.readLine()
    }

    override suspend fun readStdinLine(): String? = withContext(Dispatchers.IO) {
        lineReader.readLine()
    }

    override suspend fun readPipedStdinText(maxBytes: Int): String = withContext(Dispatchers.IO) {
        readBoundedNativeStdinText(maxBytes, ::readMacOsStdinChunk)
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
            noEcho.c_lflag = noEcho.c_lflag and ECHO.toULong().inv()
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

private object MacOsAuthTerminal : AuthTerminal {
    override val isInteractive: Boolean
        get() = MacOsCliHost.isInteractiveTty

    override fun stdout(text: String) {
        MacOsCliHost.writeStdout(text)
    }

    override fun stderr(text: String) {
        MacOsCliHost.writeStderr(text)
    }

    override suspend fun readLine(prompt: String): String? {
        MacOsCliHost.writeStderr(prompt)
        return MacOsCliHost.readStdinLine()
    }

    override suspend fun readSecret(prompt: String): String? =
        MacOsCliHost.readSecretLine(prompt)

    override fun openBrowser(url: String): Boolean = openBrowserUrl(url)
}
