@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.ai.auth

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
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
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import dev.pik.ai.util.currentTimeMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import platform.posix.AF_INET
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_NONBLOCK
import platform.posix.O_WRONLY
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.F_SETFD
import platform.posix.O_RDONLY
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLNVAL
import platform.posix.POLLOUT
import platform.posix.RTLD_LAZY
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.X_OK
import platform.posix._exit
import platform.posix.__environ
import platform.posix.accept
import platform.posix.access
import platform.posix.bind
import platform.posix.chmod
import platform.posix.close
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.dup2
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fcntl
import platform.posix.fopen
import platform.posix.fork
import platform.posix.fread
import platform.posix.getenv
import platform.posix.getsockname
import platform.posix.htonl
import platform.posix.htons
import platform.posix.listen
import platform.posix.mkdir
import platform.posix.ntohs
import platform.posix.open
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.remove
import platform.posix.rename
import platform.posix.setsid
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.stat
import platform.posix.waitpid
import platform.posix.write
import dev.pik.ai.util.createPikLock
import kotlin.concurrent.Volatile

internal actual fun nativeSecureRandomBytes(size: Int): ByteArray {
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    val fp = fopen("/dev/urandom", "rb")
    if (fp != null) {
        val read = try {
            out.usePinned { pinned ->
                fread(pinned.addressOf(0), 1u, size.convert(), fp).toInt()
            }
        } finally {
            fclose(fp)
        }
        if (read == size) return out
    }
    throw IllegalStateException("Cryptographically secure random generator unavailable (/dev/urandom read failed)")
}

internal actual fun nativeMkdir(path: String): Boolean = mkdir(path, 0x1C0u) == 0

internal actual fun nativeHomeDir(): String = getenv("HOME")?.toKString() ?: "."

internal actual val nativePathSeparator: Char = '/'

private typealias LinuxAuthExecveFn =
    CPointer<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>

private fun resolveLinuxBrowserExecutable(cmd: String): String? {
    if (cmd.isEmpty()) return null
    if ('/' in cmd) return if (access(cmd, X_OK) == 0) cmd else null
    val pathEnv = getenv("PATH")?.toKString().orEmpty()
    for (dir in pathEnv.split(':')) {
        val base = dir.ifEmpty { "." }.trimEnd('/')
        val candidate = "$base/$cmd"
        if (access(candidate, X_OK) == 0) return candidate
    }
    return null
}

internal actual fun nativeOpenBrowserUrl(url: String): Boolean {
    if (!isSafeBrowserUrl(url)) return false
    val execPath = resolveLinuxBrowserExecutable("xdg-open") ?: return false
    val execveSym = dlsym(dlopen(null, RTLD_LAZY), "execve") ?: return false
    val execveFn: LinuxAuthExecveFn = execveSym.reinterpret()
    val trimmed = url.trim()
    return memScoped {
        val argv = allocArray<CPointerVar<ByteVar>>(3)
        argv[0] = execPath.cstr.ptr
        argv[1] = trimmed.cstr.ptr
        argv[2] = null
        val execPtr = execPath.cstr.getPointer(this)
        val envp = __environ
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
            // Double-fork so xdg-open runs detached without creating zombies or blocking the CLI.
            val grandchild = fork()
            if (grandchild != 0) _exit(if (grandchild < 0) 1 else 0)
            setsid()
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

internal actual fun nativeRestrictFilePermissions(path: String) {
    chmod(path, 0x180.convert())
}

internal actual fun nativeAtomicReplaceFile(from: String, to: String): Boolean =
    rename(from, to) == 0

internal actual fun nativeIsRegularFile(path: String): Boolean = memScoped {
    val st = alloc<stat>()
    stat(path, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFREG
}

internal actual fun nativeWriteSecretFile(path: String, bytes: ByteArray) {
    val fd = open(path, O_WRONLY or O_CREAT or O_EXCL, 0x180)
    if (fd < 0) throw IllegalStateException("Cannot securely create secret file: $path")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                    if (written < 0) {
                        if (errno == EINTR) continue
                        throw IllegalStateException("Failed writing secret file: $path")
                    }
                    if (written == 0) throw IllegalStateException("Failed writing secret file: $path")
                    offset += written
                }
            }
        }
    } finally {
        close(fd)
    }
}

internal actual fun nativeFileStatStamp(path: String): Pair<Long, Long>? = memScoped {
    val st = alloc<stat>()
    if (stat(path, st.ptr) != 0) null
    else (st.st_mtim.tv_sec * 1_000_000_000L + st.st_mtim.tv_nsec) to st.st_size
}

internal actual fun nativeReadFileTextOrNull(path: String): String? {
    val fp = fopen(path, "rb") ?: return null
    return try {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val buf = ByteArray(4096)
        buf.usePinned { pinned ->
            while (true) {
                val n = fread(pinned.addressOf(0), 1u, buf.size.convert(), fp).toInt()
                if (n <= 0) break
                chunks += buf.copyOf(n)
                total += n
            }
        }
        val combined = ByteArray(total)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(combined, pos)
            pos += chunk.size
        }
        combined.decodeToString()
    } finally {
        fclose(fp)
    }
}

internal actual fun nativeRemoveFile(path: String) {
    remove(path)
}

private class LinuxClosedFlag {
    private val lock = createPikLock()
    @Volatile
    var value: Boolean = false

    fun markClosed(): Boolean = lock.withLock {
        if (value) false else {
            value = true
            true
        }
    }
}

internal actual suspend fun startNativeOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle {
    val normalizedPath = if (path.startsWith("/")) path else "/$path"
    val listenFd = socket(AF_INET, SOCK_STREAM, 0)
    if (listenFd < 0) throw IllegalStateException("Failed to create Linux OAuth callback socket")

    val boundPort: Int = try {
        memScoped {
            val reuse = alloc<IntVar>().apply { value = 1 }
            setsockopt(listenFd, SOL_SOCKET, SO_REUSEADDR, reuse.ptr, sizeOf<IntVar>().convert())
            val addr = alloc<sockaddr_in>().apply {
                sin_family = AF_INET.convert()
                sin_port = htons(port.toUShort())
                sin_addr.s_addr = htonl(0x7F000001u)
            }
            if (bind(listenFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
                throw IllegalStateException("Failed to bind Linux OAuth callback socket on $host:$port")
            }
            if (listen(listenFd, 16) != 0) {
                throw IllegalStateException("Failed to listen on Linux OAuth callback socket")
            }
            val boundAddr = alloc<sockaddr_in>()
            val addrLen = alloc<UIntVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            if (getsockname(listenFd, boundAddr.ptr.reinterpret<sockaddr>(), addrLen.ptr) != 0) {
                throw IllegalStateException("Failed to inspect bound Linux OAuth callback port")
            }
            val flags = fcntl(listenFd, F_GETFL, 0)
            if (flags >= 0) fcntl(listenFd, F_SETFL, flags or O_NONBLOCK)
            ntohs(boundAddr.sin_port).toInt()
        }
    } catch (t: Throwable) {
        close(listenFd)
        throw t
    }

    val result = CompletableDeferred<Map<String, String>>()
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val closed = LinuxClosedFlag()
    val connPermits = Semaphore(8)

    serverScope.launch {
        try {
            while (!closed.value && !result.isCompleted) {
                val ready = memScoped {
                    val pfd = alloc<pollfd>().apply {
                        fd = listenFd
                        events = POLLIN.convert()
                    }
                    poll(pfd.ptr, 1u, 25) > 0 && (pfd.revents.toInt() and POLLIN) != 0
                }
                if (!ready) {
                    delay(10L)
                    continue
                }
                val clientFd = accept(listenFd, null, null)
                if (clientFd < 0) continue
                if (!connPermits.tryAcquire()) {
                    close(clientFd)
                    continue
                }
                try {
                    launch(start = CoroutineStart.ATOMIC) {
                        var pendingOutcome: Result<Map<String, String>>? = null
                        try {
                            val reqText = readPosixHttpRequest(clientFd, closed)
                            if (reqText.isNotBlank()) {
                                val httpRes = processNativeOAuthHttpRequest(
                                    rawRequest = reqText,
                                    providerName = providerName,
                                    normalizedPath = normalizedPath,
                                    expectedState = expectedState,
                                )
                                writeAllPosixFd(clientFd, httpRes.responseBytes)
                                pendingOutcome = httpRes.outcome
                            }
                        } finally {
                            close(clientFd)
                            connPermits.release()
                            pendingOutcome?.onSuccess { result.complete(it) }
                                ?.onFailure { result.completeExceptionally(it) }
                        }
                    }
                } catch (t: Throwable) {
                    close(clientFd)
                    connPermits.release()
                    throw t
                }
            }
        } finally {
            // Close listenFd exclusively inside the accept loop owner to prevent FD use-after-close races.
            close(listenFd)
        }
    }

    val uri = "http://${formatLoopbackUriHost(host)}:$boundPort$normalizedPath"
    return object : OAuthCallbackHandle {
        override val redirectUri: String = uri

        override suspend fun awaitCallback(): Map<String, String> = result.await()

        override fun close() {
            if (!closed.markClosed()) return
            result.cancel()
            serverScope.cancel()
        }
    }
}

private fun readPosixHttpRequest(fd: Int, closed: LinuxClosedFlag): String {
    val out = ByteArray(16_384)
    val deadline = currentTimeMillis() + 5_000L
    var total = 0
    while (total < out.size && !closed.value) {
        val remaining = (deadline - currentTimeMillis()).toInt()
        if (remaining <= 0) break
        val pollResult = memScoped {
            val pfd = alloc<pollfd>().apply {
                this.fd = fd
                events = POLLIN.convert()
            }
            val r = poll(pfd.ptr, 1u, minOf(250, remaining))
            val revents = pfd.revents.toInt()
            when {
                r > 0 && (revents and POLLIN) != 0 -> 1
                r > 0 && (revents and (POLLERR or POLLHUP or POLLNVAL)) != 0 -> -1
                r < 0 && errno != EINTR -> -1
                else -> 0
            }
        }
        if (pollResult < 0) break
        if (pollResult == 0) continue
        val n = out.usePinned { pinned ->
            read(fd, pinned.addressOf(total), (out.size - total).convert()).toInt()
        }
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue
            break
        }
        if (n == 0) break
        total += n
        if (containsNativeHttpHeaderEnd(out, total)) break
    }
    return if (total == 0) "" else out.decodeToString(0, total)
}

private fun writeAllPosixFd(fd: Int, data: ByteArray) {
    var sent = 0
    data.usePinned { pinned ->
        while (sent < data.size) {
            val n = write(fd, pinned.addressOf(sent), (data.size - sent).convert()).toInt()
            if (n > 0) {
                sent += n
            } else if (n < 0 && errno == EINTR) {
                continue
            } else if (n < 0 && errno == EAGAIN) {
                val canWrite = memScoped {
                    val pfd = alloc<pollfd>().apply {
                        this.fd = fd
                        events = POLLOUT.convert()
                    }
                    poll(pfd.ptr, 1u, 5_000) > 0
                }
                if (!canWrite) break
            } else {
                break
            }
        }
    }
}
