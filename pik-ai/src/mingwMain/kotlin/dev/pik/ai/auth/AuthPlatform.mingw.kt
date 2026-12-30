@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.ai.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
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
import platform.posix.INVALID_SOCKET
import platform.posix.IPPROTO_TCP
import platform.posix.SOCKET
import platform.posix.SOCK_STREAM
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.WSADATA
import platform.posix.WSAGetLastError
import platform.posix.WSAStartup
import platform.posix._wfopen
import platform.posix.accept
import platform.posix.bind
import platform.posix.closesocket
import platform.posix.fclose
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.windows.CRYPT_SILENT
import platform.windows.CRYPT_VERIFYCONTEXT
import platform.windows.CreateDirectoryW
import platform.windows.CryptAcquireContextW
import platform.windows.CryptGenRandom
import platform.windows.CryptReleaseContext
import platform.windows.DeleteFileW
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FIONBIO
import platform.windows.GET_FILEEX_INFO_LEVELS
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetFileAttributesExW
import platform.windows.HCRYPTPROVVar
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MOVEFILE_WRITE_THROUGH
import platform.windows.MoveFileExW
import platform.windows.PROV_RSA_FULL
import platform.windows.SW_SHOWNORMAL
import platform.windows.ShellExecuteW
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA
import platform.windows.ioctlsocket
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import kotlin.concurrent.Volatile

internal actual fun nativeSecureRandomBytes(size: Int): ByteArray {
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    val ok = memScoped {
        val hProv = alloc<HCRYPTPROVVar>()
        val acquired = CryptAcquireContextW(
            hProv.ptr,
            null,
            null,
            PROV_RSA_FULL.convert(),
            (CRYPT_VERIFYCONTEXT or CRYPT_SILENT.toUInt()).convert(),
        )
        if (acquired != 0) {
            try {
                out.usePinned { pinned ->
                    CryptGenRandom(hProv.value, size.convert(), pinned.addressOf(0).reinterpret<UByteVar>()) != 0
                }
            } finally {
                CryptReleaseContext(hProv.value, 0u)
            }
        } else {
            false
        }
    }
    if (!ok) {
        throw IllegalStateException("Cryptographically secure random generator unavailable (CryptGenRandom failed)")
    }
    return out
}

private fun getWin32AuthEnv(name: String): String? = memScoped {
    val cap = 32768
    val buf = allocArray<UShortVar>(cap)
    val len = GetEnvironmentVariableW(name, buf, cap.convert()).toInt()
    if (len in 1 until cap) buf.toKString() else null
}

internal actual fun nativeMkdir(path: String): Boolean =
    CreateDirectoryW(path, null) != 0

internal actual fun nativeHomeDir(): String =
    getWin32AuthEnv("USERPROFILE")?.takeIf { it.isNotBlank() }
        ?: getWin32AuthEnv("HOME")?.takeIf { it.isNotBlank() }
        ?: "."

internal actual val nativePathSeparator: Char = '\\'

internal actual fun nativeOpenBrowserUrl(url: String): Boolean {
    if (!isSafeBrowserUrl(url)) return false
    val res = ShellExecuteW(null, "open", url.trim(), null, null, SW_SHOWNORMAL)
    return res != null && res.rawValue.toLong() > 32L
}

internal actual fun nativeRestrictFilePermissions(path: String) {
    // Windows ACLs govern user profile directories; POSIX mode bits do not apply.
}

internal actual fun nativeAtomicReplaceFile(from: String, to: String): Boolean =
    MoveFileExW(from, to, (MOVEFILE_REPLACE_EXISTING or MOVEFILE_WRITE_THROUGH).convert()) != 0

internal actual fun nativeIsRegularFile(path: String): Boolean = memScoped {
    val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path, GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) == 0) {
        false
    } else {
        (data.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.convert()) == 0u
    }
}

internal actual fun nativeWriteSecretFile(path: String, bytes: ByteArray) {
    val fp = memScoped {
        _wfopen(path.wcstr.ptr, "wb".wcstr.ptr)
    } ?: throw IllegalStateException("Cannot open secret file for writing: $path")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                val written = fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp).toInt()
                if (written != bytes.size) {
                    throw IllegalStateException("Incomplete write to secret file: $path")
                }
            }
        }
    } finally {
        fclose(fp)
    }
}

internal actual fun nativeFileStatStamp(path: String): Pair<Long, Long>? = memScoped {
    val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path, GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) == 0) {
        null
    } else {
        val mtimeTicks = ((data.ftLastWriteTime.dwHighDateTime.toULong() shl 32) or data.ftLastWriteTime.dwLowDateTime.toULong()).toLong()
        val size64 = ((data.nFileSizeHigh.toULong() shl 32) or data.nFileSizeLow.toULong()).toLong()
        mtimeTicks to size64
    }
}

internal actual fun nativeReadFileTextOrNull(path: String): String? {
    val fp = memScoped { _wfopen(path.wcstr.ptr, "rb".wcstr.ptr) } ?: return null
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
    DeleteFileW(path)
}

private const val WSAEWOULDBLOCK_CODE: Int = 10035

private class WinClosedFlag {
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

private fun swapUShort16(v: Int): UShort =
    (((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toUShort()

private const val NET_LOOPBACK_IPV4: UInt = 0x0100007Fu // 127.0.0.1 in network byte order

@Volatile
private var wsaInitialized: Boolean = false

private fun ensureWinsockStarted() {
    if (wsaInitialized) return
    memScoped {
        val data = alloc<WSADATA>()
        if (WSAStartup(0x0202u, data.ptr) == 0) {
            wsaInitialized = true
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
    ensureWinsockStarted()
    val normalizedPath = if (path.startsWith("/")) path else "/$path"
    val listenSock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
    if (listenSock == INVALID_SOCKET) {
        throw IllegalStateException("Failed to create Win32 OAuth callback socket")
    }

    val boundPort: Int = try {
        memScoped {
            val addr = alloc<sockaddr_in>().apply {
                sin_family = AF_INET.convert()
                sin_port = swapUShort16(port)
                sin_addr.S_un.S_addr = NET_LOOPBACK_IPV4
            }
            if (bind(listenSock, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
                throw IllegalStateException("Failed to bind Win32 OAuth callback socket on $host:$port")
            }
            if (listen(listenSock, 16) != 0) {
                throw IllegalStateException("Failed to listen on Win32 OAuth callback socket")
            }
            val boundAddr = alloc<sockaddr_in>()
            val addrLen = alloc<IntVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            if (getsockname(listenSock, boundAddr.ptr.reinterpret<sockaddr>(), addrLen.ptr) != 0) {
                throw IllegalStateException("Failed to inspect bound Win32 OAuth callback port")
            }
            val nonBlocking = alloc<UIntVar>().apply { value = 1u }
            ioctlsocket(listenSock, FIONBIO.convert(), nonBlocking.ptr)
            swapUShort16(boundAddr.sin_port.toInt()).toInt()
        }
    } catch (t: Throwable) {
        closesocket(listenSock)
        throw t
    }

    val result = CompletableDeferred<Map<String, String>>()
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val closed = WinClosedFlag()
    val connPermits = Semaphore(8)

    serverScope.launch {
        try {
            while (!closed.value && !result.isCompleted) {
                val clientSock = accept(listenSock, null, null)
                if (clientSock == INVALID_SOCKET) {
                    delay(15L)
                    continue
                }
                if (!connPermits.tryAcquire()) {
                    closesocket(clientSock)
                    continue
                }
                try {
                    launch(start = CoroutineStart.ATOMIC) {
                        var pendingOutcome: Result<Map<String, String>>? = null
                        try {
                            memScoped {
                                val nonBlocking = alloc<UIntVar>().apply { value = 1u }
                                ioctlsocket(clientSock, FIONBIO.convert(), nonBlocking.ptr)
                            }
                            val reqText = readWinSockHttpRequest(clientSock, closed)
                            if (reqText.isNotBlank()) {
                                val httpRes = processNativeOAuthHttpRequest(
                                    rawRequest = reqText,
                                    providerName = providerName,
                                    normalizedPath = normalizedPath,
                                    expectedState = expectedState,
                                )
                                writeAllWinSock(clientSock, httpRes.responseBytes)
                                pendingOutcome = httpRes.outcome
                            }
                        } finally {
                            closesocket(clientSock)
                            connPermits.release()
                            pendingOutcome?.onSuccess { result.complete(it) }
                                ?.onFailure { result.completeExceptionally(it) }
                        }
                    }
                } catch (t: Throwable) {
                    closesocket(clientSock)
                    connPermits.release()
                    throw t
                }
            }
        } finally {
            closesocket(listenSock)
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

private suspend fun readWinSockHttpRequest(sock: SOCKET, closed: WinClosedFlag): String {
    val out = ByteArray(16_384)
    val deadline = currentTimeMillis() + 5_000L
    var total = 0
    while (total < out.size && !closed.value && currentTimeMillis() < deadline) {
        val n = out.usePinned { pinned ->
            recv(sock, pinned.addressOf(total), out.size - total, 0)
        }
        if (n > 0) {
            total += n
            if (containsNativeHttpHeaderEnd(out, total)) break
        } else if (n == 0) {
            break
        } else if (WSAGetLastError() == WSAEWOULDBLOCK_CODE) {
            delay(10L)
        } else {
            break
        }
    }
    return if (total == 0) "" else out.decodeToString(0, total)
}

private suspend fun writeAllWinSock(sock: SOCKET, data: ByteArray) {
    var sent = 0
    val deadline = currentTimeMillis() + 5_000L
    while (sent < data.size && currentTimeMillis() < deadline) {
        val n = data.usePinned { pinned ->
            send(sock, pinned.addressOf(sent), data.size - sent, 0)
        }
        if (n > 0) {
            sent += n
        } else if (n == 0) {
            break
        } else if (WSAGetLastError() == WSAEWOULDBLOCK_CODE) {
            delay(5L)
        } else {
            break
        }
    }
}
