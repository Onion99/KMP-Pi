@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.posix.AF_INET
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_NONBLOCK
import platform.posix.O_WRONLY
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.arc4random_buf
import platform.posix.bind
import platform.posix.chmod
import platform.posix.close
import platform.posix.fcntl
import platform.posix.getenv
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.mkdir
import platform.posix.open
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.stat
import platform.posix.write
import kotlin.concurrent.Volatile

/**
 * Optional host hooks for Apple (iOS / macOS) apps to register custom browser/ASWebAuthenticationSession launching.
 */
public object AppleAuthHooks {
    public var browserUrlOpener: ((String) -> Boolean)? = null
}

internal actual fun nativeSecureRandomBytes(size: Int): ByteArray {
    if (size <= 0) return ByteArray(0)
    val bytes = ByteArray(size)
    bytes.usePinned { pinned ->
        arc4random_buf(pinned.addressOf(0), size.convert())
    }
    return bytes
}

internal actual fun nativeMkdir(path: String): Boolean = mkdir(path, 0x1EDu) == 0

internal actual fun nativeHomeDir(): String = getenv("HOME")?.toKString() ?: "."

internal actual val nativePathSeparator: Char = '/'

internal actual fun nativeOpenBrowserUrl(url: String): Boolean =
    runCatching { AppleAuthHooks.browserUrlOpener?.invoke(url) == true }.getOrDefault(false)

internal actual fun nativeRestrictFilePermissions(path: String) {
    chmod(path, 0x180.convert())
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
                    if (written <= 0) throw IllegalStateException("Failed writing secret file: $path")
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
    else (st.st_mtimespec.tv_sec.toLong() * 1_000_000_000L + st.st_mtimespec.tv_nsec.toLong()) to st.st_size.toLong()
}

private class AppleClosedFlag {
    @Volatile
    var value: Boolean = false
}

private fun swapUShortBytes(v: UShort): UShort {
    val i = v.toInt()
    return (((i and 0xFF) shl 8) or ((i ushr 8) and 0xFF)).toUShort()
}

private fun hostToNetLoopback32(): UInt = 0x0100007Fu // 127.0.0.1 in network byte order on little-endian Apple Silicon / x86_64

internal actual suspend fun startNativeOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle {
    val normalizedPath = if (path.startsWith("/")) path else "/$path"
    val listenFd = socket(AF_INET, SOCK_STREAM, 0)
    if (listenFd < 0) throw IllegalStateException("Failed to create Apple OAuth callback socket")

    val boundPort: Int = try {
        memScoped {
            val reuse = alloc<IntVar>().apply { value = 1 }
            setsockopt(listenFd, SOL_SOCKET, SO_REUSEADDR, reuse.ptr, sizeOf<IntVar>().convert())
            val addr = alloc<sockaddr_in>().apply {
                sin_len = sizeOf<sockaddr_in>().convert()
                sin_family = AF_INET.convert()
                sin_port = swapUShortBytes(port.toUShort())
                sin_addr.s_addr = hostToNetLoopback32()
            }
            if (bind(listenFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
                throw IllegalStateException("Failed to bind Apple OAuth callback socket on $host:$port")
            }
            if (listen(listenFd, 16) != 0) {
                throw IllegalStateException("Failed to listen on Apple OAuth callback socket")
            }
            val boundAddr = alloc<sockaddr_in>()
            val addrLen = alloc<UIntVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            if (getsockname(listenFd, boundAddr.ptr.reinterpret<sockaddr>(), addrLen.ptr) != 0) {
                throw IllegalStateException("Failed to inspect bound Apple OAuth callback port")
            }
            val flags = fcntl(listenFd, F_GETFL, 0)
            if (flags >= 0) fcntl(listenFd, F_SETFL, flags or O_NONBLOCK)
            swapUShortBytes(boundAddr.sin_port).toInt()
        }
    } catch (t: Throwable) {
        close(listenFd)
        throw t
    }

    val result = CompletableDeferred<Map<String, String>>()
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val closed = AppleClosedFlag()

    serverScope.launch {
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
            launch {
                try {
                    val reqText = readAppleHttpRequest(clientFd)
                    if (reqText.isNotBlank()) {
                        val responseBytes = processNativeOAuthHttpRequest(
                            rawRequest = reqText,
                            providerName = providerName,
                            normalizedPath = normalizedPath,
                            expectedState = expectedState,
                            onResult = { outcome ->
                                outcome.onSuccess { result.complete(it) }
                                    .onFailure { result.completeExceptionally(it) }
                            },
                        )
                        writeAllAppleFd(clientFd, responseBytes)
                    }
                } finally {
                    close(clientFd)
                }
            }
        }
    }

    val uri = "http://$host:$boundPort$normalizedPath"
    return object : OAuthCallbackHandle {
        override val redirectUri: String = uri

        override suspend fun awaitCallback(): Map<String, String> = result.await()

        override fun close() {
            if (closed.value) return
            closed.value = true
            result.cancel()
            close(listenFd)
            serverScope.cancel()
        }
    }
}

private fun readAppleHttpRequest(fd: Int): String {
    val sb = StringBuilder()
    val buf = ByteArray(4096)
    var total = 0
    while (total < 16_384) {
        val ready = memScoped {
            val pfd = alloc<pollfd>().apply {
                this.fd = fd
                events = POLLIN.convert()
            }
            poll(pfd.ptr, 1u, 5_000) > 0
        }
        if (!ready) break
        val n = buf.usePinned { pinned ->
            read(fd, pinned.addressOf(0), buf.size.convert()).toInt()
        }
        if (n <= 0) break
        sb.append(buf.decodeToString(0, n))
        total += n
        if ("\r\n\r\n" in sb || "\n\n" in sb) break
    }
    return sb.toString()
}

private fun writeAllAppleFd(fd: Int, data: ByteArray) {
    var sent = 0
    data.usePinned { pinned ->
        while (sent < data.size) {
            val n = write(fd, pinned.addressOf(sent), (data.size - sent).convert()).toInt()
            if (n <= 0) break
            sent += n
        }
    }
}
