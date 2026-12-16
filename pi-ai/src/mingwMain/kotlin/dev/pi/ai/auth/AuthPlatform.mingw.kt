@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.getenv
import platform.posix.mkdir
import platform.windows.CRYPT_SILENT
import platform.windows.CRYPT_VERIFYCONTEXT
import platform.windows.CryptAcquireContextW
import platform.windows.CryptGenRandom
import platform.windows.CryptReleaseContext
import platform.windows.HCRYPTPROVVar
import platform.windows.PROV_RSA_FULL
import platform.windows.SW_SHOWNORMAL
import platform.windows.ShellExecuteW
import kotlin.random.Random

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
    return if (ok) out else Random.Default.nextBytes(size)
}

internal actual fun nativeMkdir(path: String): Boolean = mkdir(path) == 0

internal actual fun nativeHomeDir(): String =
    getenv("USERPROFILE")?.toKString()?.takeIf { it.isNotBlank() }
        ?: getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() }
        ?: "."

internal actual val nativePathSeparator: Char = '\\'

internal actual fun nativeOpenBrowserUrl(url: String): Boolean {
    if (!url.startsWith("https://") && !url.startsWith("http://")) return false
    val res = ShellExecuteW(null, "open", url, null, null, SW_SHOWNORMAL)
    return res != null && res.rawValue.toLong() > 32L
}

internal actual fun nativeRestrictFilePermissions(path: String) {
    // Windows ACLs govern user profile directories; POSIX mode bits do not apply.
}
