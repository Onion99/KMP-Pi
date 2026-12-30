@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.mcp.transport

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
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
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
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
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.SIGKILL
import platform.posix.SIGPIPE
import platform.posix.SIGTERM
import platform.posix.SIG_DFL
import platform.posix.SIG_IGN
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.WNOHANG
import platform.posix.X_OK
import platform.posix._exit
import platform.posix.access
import platform.posix.chdir
import platform.posix.close
import platform.posix.dup2
import platform.posix.__environ
import platform.posix.errno
import platform.posix.execve
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.kill
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.setsid
import platform.posix.signal
import platform.posix.waitpid
import platform.posix.write
import kotlin.concurrent.Volatile

private val linuxSpawnLock: PikLock = createPikLock()

internal actual fun createNativeStdioTransport(options: StdioTransportOptions): McpTransport =
    LinuxStdioTransport(options)

/**
 * Native Linux MCP stdio subprocess transport using POSIX `pipe()` + `fork()` + `dup2()` +
 * `execvp()`, event-driven self-pipe `poll(..., -1)` over stdout/stderr (0 Hz idle wakeups),
 * UTF-8 streaming decode, and leak-free process-group / FD teardown.
 */
public class LinuxStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val startMutex = Mutex()
    private val writeMutex = Mutex()
    private val fdLock: PikLock = createPikLock()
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
    private var wakeReadFd: Int = -1
    @Volatile
    private var wakeWriteFd: Int = -1
    @Volatile
    private var closed = false

    @Volatile
    private var scope: CoroutineScope? = null
    @Volatile
    private var readerJob: Job? = null

    public fun getStderrTail(): String = lineReader.getStderrTail()

    private fun closeFdOnce(getter: () -> Int, setter: (Int) -> Unit) {
        val fd = fdLock.withLock {
            val cur = getter()
            if (cur >= 0) setter(-1)
            cur
        }
        if (fd >= 0) close(fd)
    }

    private fun signalWakePipe() {
        fdLock.withLock {
            val wfd = wakeWriteFd
            if (wfd >= 0) {
                val b = ByteArray(1) { 1 }
                b.usePinned { pinned ->
                    write(wfd, pinned.addressOf(0), 1.convert())
                }
            }
        }
    }

    private fun hasOpenResources(): Boolean = fdLock.withLock {
        childPid > 0 || stdinWriteFd >= 0 || stdoutReadFd >= 0 || stderrReadFd >= 0 ||
            wakeReadFd >= 0 || wakeWriteFd >= 0 || scope != null
    }

    override suspend fun start(): Unit = startMutex.withLock {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (childPid > 0) return@withLock

        // Avoid SIGPIPE terminating the host process when writing to an exited MCP child.
        signal(SIGPIPE, SIG_IGN)

        withContext(Dispatchers.IO) {
            memScoped {
                val cmd = options.command
                val argv = allocArray<CPointerVar<ByteVar>>(options.args.size + 2)
                argv[0] = cmd.cstr.ptr
                for (i in options.args.indices) {
                    argv[i + 1] = options.args[i].cstr.ptr
                }
                argv[options.args.size + 1] = null

                // Prepare complete envp, cwd pointer, and executable path candidates BEFORE fork()
                // so the child executes strictly POSIX async-signal-safe syscalls (zero Kotlin heap/setenv/clearenv).
                val mergedEnv = LinkedHashMap<String, String>()
                if (options.inheritEnv) {
                    val envArr = __environ
                    if (envArr != null) {
                        var idx = 0
                        while (true) {
                            val rawPtr = envArr[idx] ?: break
                            val entry = rawPtr.toKString()
                            val eq = entry.indexOf('=')
                            if (eq > 0) {
                                mergedEnv[entry.substring(0, eq)] = entry.substring(eq + 1)
                            }
                            idx++
                        }
                    }
                }
                for ((k, v) in options.env) {
                    mergedEnv[k] = v
                }
                val envList = mergedEnv.entries.toList()
                val envp = allocArray<CPointerVar<ByteVar>>(envList.size + 1)
                for (i in envList.indices) {
                    envp[i] = "${envList[i].key}=${envList[i].value}".cstr.ptr
                }
                envp[envList.size] = null

                val resolvedExecPath = resolvePosixExecPath(cmd, mergedEnv["PATH"])
                val execPtr = resolvedExecPath.cstr.getPointer(this)
                val cwdPtr = options.cwd?.takeIf { it.isNotBlank() }?.cstr?.getPointer(this)
                val (chdirFn, execveFn) = resolveMcpLinuxForkSyscalls()

                val stdinPipe = allocArray<IntVar>(2)
                val stdoutPipe = allocArray<IntVar>(2)
                val stderrPipe = allocArray<IntVar>(2)
                val wakePipe = allocArray<IntVar>(2)

                var pid = -1
                var inRead = -1
                var inWrite = -1
                var outRead = -1
                var outWrite = -1
                var errRead = -1
                var errWrite = -1
                var wakeRead = -1
                var wakeWrite = -1

                // Serialize pipe() + FD_CLOEXEC + fork() so sibling spawns cannot inherit open pipes.
                linuxSpawnLock.withLock {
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
                    if (pipe(wakePipe) != 0) {
                        close(stdinPipe[0]); close(stdinPipe[1])
                        close(stdoutPipe[0]); close(stdoutPipe[1])
                        close(stderrPipe[0]); close(stderrPipe[1])
                        throw IllegalStateException("Failed to create POSIX wakeup pipe for '${options.command}'")
                    }

                    inRead = stdinPipe[0]
                    inWrite = stdinPipe[1]
                    outRead = stdoutPipe[0]
                    outWrite = stdoutPipe[1]
                    errRead = stderrPipe[0]
                    errWrite = stderrPipe[1]
                    wakeRead = wakePipe[0]
                    wakeWrite = wakePipe[1]

                    setCloExec(inRead)
                    setCloExec(inWrite)
                    setCloExec(outRead)
                    setCloExec(outWrite)
                    setCloExec(errRead)
                    setCloExec(errWrite)
                    setCloExec(wakeRead)
                    setCloExec(wakeWrite)
                    setNonBlocking(wakeRead)
                    setNonBlocking(wakeWrite)

                    pid = fork()
                    if (pid == 0) {
                        // Child path: no setenv/clearenv (libc environ/malloc lock UB); uses pre-built envp & resolvedExecPath.
                        signal(SIGPIPE, SIG_DFL)
                        setsid()
                        if (inRead != STDIN_FILENO) dup2(inRead, STDIN_FILENO) else fcntl(STDIN_FILENO, F_SETFD, 0)
                        if (outWrite != STDOUT_FILENO) dup2(outWrite, STDOUT_FILENO) else fcntl(STDOUT_FILENO, F_SETFD, 0)
                        if (errWrite != STDERR_FILENO) dup2(errWrite, STDERR_FILENO) else fcntl(STDERR_FILENO, F_SETFD, 0)
                        if (inRead > STDERR_FILENO) close(inRead)
                        close(inWrite)
                        close(outRead)
                        if (outWrite > STDERR_FILENO) close(outWrite)
                        close(errRead)
                        if (errWrite > STDERR_FILENO) close(errWrite)
                        close(wakeRead)
                        close(wakeWrite)
                        if (cwdPtr != null && chdirFn(cwdPtr) != 0) {
                            _exit(126)
                        }
                        execveFn(execPtr, argv, envp)
                        _exit(127)
                    }

                    if (pid < 0) {
                        close(inRead); close(inWrite)
                        close(outRead); close(outWrite)
                        close(errRead); close(errWrite)
                        close(wakeRead); close(wakeWrite)
                        throw IllegalStateException("fork() failed for MCP stdio process '${options.command}'")
                    }

                    // Parent closes child ends immediately while still inside linuxSpawnLock.
                    close(inRead)
                    close(outWrite)
                    close(errWrite)
                }

                setNonBlocking(outRead)
                setNonBlocking(errRead)

                if (closed) {
                    close(inWrite)
                    close(outRead)
                    close(errRead)
                    close(wakeRead)
                    close(wakeWrite)
                    terminatePosixProcessGroup(pid, options.closeTimeoutMs)
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }

                val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val abortedDuringStart = fdLock.withLock {
                    if (closed) {
                        true
                    } else {
                        childPid = pid
                        stdinWriteFd = inWrite
                        stdoutReadFd = outRead
                        stderrReadFd = errRead
                        wakeReadFd = wakeRead
                        wakeWriteFd = wakeWrite
                        scope = readerScope
                        false
                    }
                }
                if (abortedDuringStart) {
                    readerScope.cancel()
                    close(inWrite)
                    close(outRead)
                    close(errRead)
                    close(wakeRead)
                    close(wakeWrite)
                    terminatePosixProcessGroup(pid, options.closeTimeoutMs)
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }
                readerJob = readerScope.launch {
                    runReadLoop(pid = pid, outFd = outRead, errFd = errRead, wakeFd = wakeRead, ownScope = readerScope)
                }
            }
        }
    }

    private suspend fun runReadLoop(pid: Int, outFd: Int, errFd: Int, wakeFd: Int, ownScope: CoroutineScope) {
        val stdoutDecoder = NativeUtf8StreamDecoder()
        val stderrDecoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(8192)
        var outOpen = true
        var errOpen = true
        var naturalEof = false

        try {
            memScoped {
                val fds = allocArray<pollfd>(3)
                val statusVar = alloc<IntVar>()
                statusVar.value = 0

                while (!closed && (outOpen || errOpen) && ownScope.isActive) {
                    fds[0].fd = if (outOpen) outFd else -1
                    fds[0].events = POLLIN.toShort()
                    fds[0].revents = 0
                    fds[1].fd = if (errOpen) errFd else -1
                    fds[1].events = POLLIN.toShort()
                    fds[1].revents = 0
                    fds[2].fd = wakeFd
                    fds[2].events = POLLIN.toShort()
                    fds[2].revents = 0

                    // Infinite event-driven wait (0 Hz idle CPU wakeups); wakes instantly on pipe data, EOF, or close().
                    val pr = poll(fds, 3u, -1)
                    if (pr < 0) {
                        if (errno == EINTR) continue
                        break
                    }
                    if (fds[2].revents.toInt() != 0) {
                        break
                    }

                    if (outOpen && fds[0].revents.toInt() != 0) {
                        val rev = fds[0].revents.toInt()
                        if ((rev and (POLLIN or POLLHUP)) != 0) {
                            if (!drainFd(outFd, buf, stdoutDecoder, isStdout = true)) {
                                outOpen = false
                            }
                        } else {
                            // POLLERR / POLLNVAL or other error condition: close side so poll(-1) can never spin
                            outOpen = false
                        }
                    }

                    if (errOpen && fds[1].revents.toInt() != 0) {
                        val rev = fds[1].revents.toInt()
                        if ((rev and (POLLIN or POLLHUP)) != 0) {
                            if (!drainFd(errFd, buf, stderrDecoder, isStdout = false)) {
                                errOpen = false
                            }
                        } else {
                            errOpen = false
                        }
                    }
                }
                naturalEof = !closed && !outOpen && !errOpen
                // Reap child under fdLock only while we still own childPid (eliminates waitpid/kill PID-reuse race).
                var reaped = fdLock.withLock {
                    if (childPid == pid) {
                        val r = waitpid(pid, statusVar.ptr, WNOHANG)
                        if (r > 0 || (r < 0 && errno != EINTR)) {
                            childPid = -1
                            true
                        } else {
                            false
                        }
                    } else {
                        true
                    }
                }
                if (!reaped && naturalEof) {
                    // Brief bounded reap window for a child finishing kernel exit right after closing stdout/stderr.
                    var waitedMs = 0
                    while (!reaped && !closed && waitedMs < 200) {
                        delay(10)
                        waitedMs += 10
                        reaped = fdLock.withLock {
                            if (childPid == pid) {
                                val r = waitpid(pid, statusVar.ptr, WNOHANG)
                                if (r > 0 || (r < 0 && errno != EINTR)) {
                                    childPid = -1
                                    true
                                } else {
                                    false
                                }
                            } else {
                                true
                            }
                        }
                    }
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
            // Release all reader-owned pipe descriptors immediately on natural child exit (zero FD leak).
            // Close wakeWriteFd before wakeReadFd so signalWakePipe() sees -1 first.
            closeFdOnce({ wakeWriteFd }, { wakeWriteFd = it })
            closeFdOnce({ wakeReadFd }, { wakeReadFd = it })
            closeFdOnce({ stdoutReadFd }, { stdoutReadFd = it })
            closeFdOnce({ stderrReadFd }, { stderrReadFd = it })
            if (writeMutex.tryLock()) {
                try {
                    closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it })
                } finally {
                    writeMutex.unlock()
                }
            }
            emitClose()
            val scopeToCancel = fdLock.withLock {
                if (scope === ownScope) {
                    scope = null
                    ownScope
                } else {
                    null
                }
            }
            scopeToCancel?.cancel()
        }
    }

    /** Returns `true` if fd remains open (EAGAIN), `false` on EOF/fatal error. */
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
            try {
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
                                throw McpConnectionClosedError("Failed writing to Linux MCP stdio stdin (errno=$errno)")
                            }
                        }
                    }
                }
            } finally {
                if (closed) {
                    closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it })
                }
            }
        }
    }

    override suspend fun close() {
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            closeActiveResources()
            // Synchronize with any concurrent start() that may still be finishing fork() so no child leaks.
            startMutex.withLock {
                if (hasOpenResources()) {
                    closeActiveResources()
                }
            }
        }
        emitClose()
    }

    private suspend fun closeActiveResources() {
        if (!hasOpenResources()) return
        // Only close stdinWriteFd while holding writeMutex so we never race with an in-flight write()
        // and risk POSIX FD-reuse corruption. If writeMutex is busy, killing the child breaks the pipe
        // (EPIPE) and unblocks send(), after which writeMutex.withLock closes stdinWriteFd cleanly.
        if (writeMutex.tryLock()) {
            try {
                closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it })
            } finally {
                writeMutex.unlock()
            }
        }
        signalWakePipe()

        val pid = fdLock.withLock {
            val p = childPid
            childPid = -1
            p
        }
        if (pid > 0) {
            terminatePosixProcessGroup(pid, options.closeTimeoutMs)
        }
        writeMutex.withLock {
            closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it })
        }

        val rj = readerJob
        readerJob = null
        rj?.cancel()
        runCatching { rj?.join() }
        val scopeToCancel = fdLock.withLock {
            val s = scope
            scope = null
            s
        }
        scopeToCancel?.cancel()

        closeFdOnce({ wakeWriteFd }, { wakeWriteFd = it })
        closeFdOnce({ wakeReadFd }, { wakeReadFd = it })
        closeFdOnce({ stdoutReadFd }, { stdoutReadFd = it })
        closeFdOnce({ stderrReadFd }, { stderrReadFd = it })
    }
}

private fun resolvePosixExecPath(command: String, pathEnv: String?): String {
    if ('/' in command || command.isBlank()) return command
    val searchPath = pathEnv?.takeIf { it.isNotBlank() } ?: "/usr/local/bin:/usr/bin:/bin"
    for (dir in searchPath.split(':')) {
        val base = if (dir.isEmpty()) "." else dir.trimEnd('/')
        val candidate = "$base/$command"
        if (access(candidate, X_OK) == 0) return candidate
    }
    return command
}

private fun setNonBlocking(fd: Int) {
    val flags = fcntl(fd, F_GETFL, 0)
    if (flags >= 0) {
        fcntl(fd, F_SETFL, flags or O_NONBLOCK)
    }
}

private typealias McpLinuxChdirFn = CPointer<CFunction<(CPointer<ByteVar>?) -> Int>>
private typealias McpLinuxExecveFn = CPointer<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>

private val mcpLinuxForkSyscallLock = createPikLock()
private var cachedMcpLinuxChdirFn: McpLinuxChdirFn? = null
private var cachedMcpLinuxExecveFn: McpLinuxExecveFn? = null

private fun resolveMcpLinuxForkSyscalls(): Pair<McpLinuxChdirFn, McpLinuxExecveFn> {
    val existingChdir = cachedMcpLinuxChdirFn
    val existingExecve = cachedMcpLinuxExecveFn
    if (existingChdir != null && existingExecve != null) return existingChdir to existingExecve
    return mcpLinuxForkSyscallLock.withLock {
        val c = cachedMcpLinuxChdirFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "chdir") ?: throw IllegalStateException("dlsym(chdir) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?) -> Int>>()
                .also { cachedMcpLinuxChdirFn = it }
        }
        val e = cachedMcpLinuxExecveFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "execve") ?: throw IllegalStateException("dlsym(execve) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>()
                .also { cachedMcpLinuxExecveFn = it }
        }
        c to e
    }
}

private fun setCloExec(fd: Int) {
    val flags = fcntl(fd, F_GETFD, 0)
    if (flags >= 0) {
        fcntl(fd, F_SETFD, flags or FD_CLOEXEC)
    }
}

private suspend fun terminatePosixProcessGroup(pid: Int, closeTimeoutMs: Long) {
    memScoped {
        val status = alloc<IntVar>()
        status.value = 0
        val graceMs = minOf(500L, closeTimeoutMs).coerceAtLeast(0L)
        if (waitForExit(pid, status.ptr, graceMs)) return

        kill(-pid, SIGTERM)
        kill(pid, SIGTERM)
        if (waitForExit(pid, status.ptr, closeTimeoutMs.coerceAtLeast(100L))) return

        kill(-pid, SIGKILL)
        kill(pid, SIGKILL)
        waitForExit(pid, status.ptr, 500L)
    }
}

private suspend fun waitForExit(pid: Int, statusPtr: kotlinx.cinterop.CPointer<IntVar>, timeoutMs: Long): Boolean {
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
