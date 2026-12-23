@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.F_GETFL
import platform.posix.F_SETFD
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.SIGKILL
import platform.posix.SIGPIPE
import platform.posix.SIGTERM
import platform.posix.SIG_IGN
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.WNOHANG
import platform.posix._exit
import platform.posix.chdir
import platform.posix.close
import platform.posix.dup2
import platform.posix.errno
import platform.posix.execve
import platform.posix.execvp
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.kill
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.setenv
import platform.posix.setsid
import platform.posix.signal
import platform.posix.waitpid
import platform.posix.write
import kotlin.concurrent.Volatile

internal actual fun createNativeStdioTransport(options: StdioTransportOptions): McpTransport =
    MacOsStdioTransport(options)

/**
 * Native macOS MCP stdio subprocess transport using POSIX `pipe()` + `fork()` + `dup2()` +
 * `execvp()`/`execve()`, non-blocking `poll()` over stdout/stderr, UTF-8 streaming decode,
 * and process-group teardown on close.
 */
public class MacOsStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val writeMutex = Mutex()
    private val lineReader = JsonRpcLineReader(
        maxMessageBytes = options.maxMessageBytes,
        maxStderrBytes = options.maxStderrBytes,
        onMessage = ::emitMessage,
        onError = ::emitError,
    )

    @Volatile
    private var childPid: Int = -1
    @Volatile
    private var stdinWriteFd: Int = -1
    @Volatile
    private var stdoutReadFd: Int = -1
    @Volatile
    private var stderrReadFd: Int = -1
    @Volatile
    private var closed = false

    private var scope: CoroutineScope? = null
    private var readerJob: Job? = null

    public fun getStderrTail(): String = lineReader.getStderrTail()

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (childPid > 0) return

        signal(SIGPIPE, SIG_IGN)

        withContext(Dispatchers.IO) {
            memScoped {
                val stdinPipe = allocArray<IntVar>(2)
                val stdoutPipe = allocArray<IntVar>(2)
                val stderrPipe = allocArray<IntVar>(2)

                if (pipe(stdinPipe) != 0) {
                    throw IllegalStateException("Failed to create POSIX stdin pipe for '${options.command}'")
                }
                if (pipe(stdoutPipe) != 0) {
                    close(stdinPipe[0]); close(stdinPipe[1])
                    throw IllegalStateException("Failed to create POSIX stdout pipe for '${options.command}'")
                }
                if (pipe(stderrPipe) != 0) {
                    close(stdinPipe[0]); close(stdinPipe[1])
                    close(stdoutPipe[0]); close(stdoutPipe[1])
                    throw IllegalStateException("Failed to create POSIX stderr pipe for '${options.command}'")
                }

                val cmd = options.command
                val argv = allocArray<CPointerVar<ByteVar>>(options.args.size + 2)
                argv[0] = cmd.cstr.ptr
                for (i in options.args.indices) {
                    argv[i + 1] = options.args[i].cstr.ptr
                }
                argv[options.args.size + 1] = null

                val cwdStr = options.cwd?.takeIf { it.isNotBlank() }
                val envEntries = options.env.entries.toList()
                val envp = allocArray<CPointerVar<ByteVar>>(envEntries.size + 1)
                for (i in envEntries.indices) {
                    envp[i] = "${envEntries[i].key}=${envEntries[i].value}".cstr.ptr
                }
                envp[envEntries.size] = null
                val envCount = envEntries.size
                val inheritEnv = options.inheritEnv

                val inRead = stdinPipe[0]
                val inWrite = stdinPipe[1]
                val outRead = stdoutPipe[0]
                val outWrite = stdoutPipe[1]
                val errRead = stderrPipe[0]
                val errWrite = stderrPipe[1]

                // Mark parent-only pipe ends close-on-exec before fork() so concurrent start()
                // calls cannot leak parent pipe descriptors into sibling forked children.
                setCloExec(inWrite)
                setCloExec(outRead)
                setCloExec(errRead)

                val pid = fork()
                if (pid < 0) {
                    close(inRead); close(inWrite)
                    close(outRead); close(outWrite)
                    close(errRead); close(errWrite)
                    throw IllegalStateException("fork() failed for MCP stdio process '${options.command}'")
                }
                if (pid == 0) {
                    setsid()
                    dup2(inRead, STDIN_FILENO)
                    dup2(outWrite, STDOUT_FILENO)
                    dup2(errWrite, STDERR_FILENO)
                    close(inRead); close(inWrite)
                    close(outRead); close(outWrite)
                    close(errRead); close(errWrite)
                    if (cwdStr != null && chdir(cwdStr) != 0) {
                        _exit(126)
                    }
                    if (!inheritEnv) {
                        execve(cmd, argv, envp)
                        _exit(127)
                    }
                    var i = 0
                    while (i < envCount) {
                        setenv(envEntries[i].key, envEntries[i].value, 1)
                        i++
                    }
                    execvp(cmd, argv)
                    _exit(127)
                }

                close(inRead)
                close(outWrite)
                close(errWrite)

                setNonBlocking(outRead)
                setNonBlocking(errRead)

                childPid = pid
                stdinWriteFd = inWrite
                stdoutReadFd = outRead
                stderrReadFd = errRead

                val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                scope = readerScope
                readerJob = readerScope.launch {
                    runReadLoop(pid = pid, outFd = outRead, errFd = errRead)
                }
            }
        }
    }

    private fun runReadLoop(pid: Int, outFd: Int, errFd: Int) {
        val stdoutDecoder = NativeUtf8StreamDecoder()
        val stderrDecoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(8192)
        var outOpen = true
        var errOpen = true

        try {
            memScoped {
                val fds = allocArray<pollfd>(2)
                val statusVar = alloc<IntVar>()
                statusVar.value = 0

                while (!closed && (outOpen || errOpen) && scope?.isActive == true) {
                    fds[0].fd = if (outOpen) outFd else -1
                    fds[0].events = POLLIN.toShort()
                    fds[0].revents = 0
                    fds[1].fd = if (errOpen) errFd else -1
                    fds[1].events = POLLIN.toShort()
                    fds[1].revents = 0

                    val pr = poll(fds, 2u, 25)
                    if (pr < 0) {
                        if (errno == EINTR) continue
                        break
                    }
                    if (pr == 0) {
                        if (waitpid(pid, statusVar.ptr, WNOHANG) > 0) {
                            if (childPid == pid) childPid = -1
                            drainFd(outFd, buf, stdoutDecoder, isStdout = true)
                            drainFd(errFd, buf, stderrDecoder, isStdout = false)
                            break
                        }
                        continue
                    }

                    if (outOpen && fds[0].revents.toInt() != 0) {
                        val rev = fds[0].revents.toInt()
                        if ((rev and (POLLIN or POLLHUP)) != 0) {
                            if (!drainFd(outFd, buf, stdoutDecoder, isStdout = true)) {
                                outOpen = false
                            }
                        } else if ((rev and POLLERR) != 0) {
                            outOpen = false
                        }
                    }

                    if (errOpen && fds[1].revents.toInt() != 0) {
                        val rev = fds[1].revents.toInt()
                        if ((rev and (POLLIN or POLLHUP)) != 0) {
                            if (!drainFd(errFd, buf, stderrDecoder, isStdout = false)) {
                                errOpen = false
                            }
                        } else if ((rev and POLLERR) != 0) {
                            errOpen = false
                        }
                    }
                }
                if (waitpid(pid, statusVar.ptr, WNOHANG) > 0 && childPid == pid) {
                    childPid = -1
                }
            }

            val outTail = stdoutDecoder.flush()
            if (outTail.isNotEmpty()) lineReader.feedStdout(outTail)
            val errTail = stderrDecoder.flush()
            if (errTail.isNotEmpty()) lineReader.feedStderr(errTail)
            lineReader.end()
        } catch (t: Throwable) {
            if (!closed) emitError(t)
        } finally {
            closed = true
            emitClose()
        }
    }

    private fun drainFd(
        fd: Int,
        buf: ByteArray,
        decoder: NativeUtf8StreamDecoder,
        isStdout: Boolean,
    ): Boolean {
        while (true) {
            val n = buf.usePinned { pinned ->
                read(fd, pinned.addressOf(0), buf.size.convert()).toInt()
            }
            when {
                n > 0 -> {
                    val decoded = decoder.decode(buf, n)
                    if (decoded.isNotEmpty()) {
                        if (isStdout) lineReader.feedStdout(decoded) else lineReader.feedStderr(decoded)
                    }
                }
                n == 0 -> return false
                else -> {
                    val err = errno
                    if (err == EINTR) continue
                    if (err == EAGAIN || err == EWOULDBLOCK) return true
                    return false
                }
            }
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val payload = (encodeJsonRpcMessageToString(message) + "\n").encodeToByteArray()
        writeMutex.withLock {
            if (closed) throw McpConnectionClosedError("StdioTransport is closed")
            val fd = stdinWriteFd
            if (fd < 0) throw McpConnectionClosedError("StdioTransport not started")
            withContext(Dispatchers.IO) {
                var offset = 0
                payload.usePinned { pinned ->
                    while (offset < payload.size) {
                        val n = write(fd, pinned.addressOf(offset), (payload.size - offset).convert()).toInt()
                        if (n > 0) {
                            offset += n
                        } else if (n < 0 && errno == EINTR) {
                            continue
                        } else {
                            throw McpConnectionClosedError("Failed writing to macOS MCP stdio stdin (errno=$errno)")
                        }
                    }
                }
            }
        }
    }

    override suspend fun close() {
        if (closed && childPid <= 0) return
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            val fd = stdinWriteFd
            stdinWriteFd = -1
            if (fd >= 0) close(fd)

            val pid = childPid
            if (pid > 0) {
                terminateMacOsProcessGroup(pid, options.closeTimeoutMs)
            }

            val rj = readerJob
            readerJob = null
            rj?.cancel()
            runCatching { rj?.join() }
            scope?.cancel()
            scope = null

            if (stdoutReadFd >= 0) {
                close(stdoutReadFd)
                stdoutReadFd = -1
            }
            if (stderrReadFd >= 0) {
                close(stderrReadFd)
                stderrReadFd = -1
            }
            childPid = -1
        }
        emitClose()
    }
}

private fun setNonBlocking(fd: Int) {
    val flags = fcntl(fd, F_GETFL, 0)
    if (flags >= 0) {
        fcntl(fd, F_SETFL, flags or O_NONBLOCK)
    }
}

private fun setCloExec(fd: Int) {
    val flags = fcntl(fd, F_GETFD, 0)
    if (flags >= 0) {
        fcntl(fd, F_SETFD, flags or FD_CLOEXEC)
    }
}

private suspend fun terminateMacOsProcessGroup(pid: Int, closeTimeoutMs: Long) {
    memScoped {
        val status = alloc<IntVar>()
        status.value = 0
        val graceMs = minOf(500L, closeTimeoutMs).coerceAtLeast(0L)
        if (waitForMacOsExit(pid, status.ptr, graceMs)) return

        kill(-pid, SIGTERM)
        kill(pid, SIGTERM)
        if (waitForMacOsExit(pid, status.ptr, closeTimeoutMs.coerceAtLeast(100L))) return

        kill(-pid, SIGKILL)
        kill(pid, SIGKILL)
        waitForMacOsExit(pid, status.ptr, 500L)
    }
}

private suspend fun waitForMacOsExit(pid: Int, statusPtr: CPointer<IntVar>, timeoutMs: Long): Boolean {
    var waited = 0L
    while (waited <= timeoutMs) {
        val r = waitpid(pid, statusPtr, WNOHANG)
        if (r > 0) return true
        if (r < 0) {
            if (errno == EINTR) continue
            return true
        }
        if (waited >= timeoutMs) return false
        delay(20)
        waited += 20
    }
    return false
}
