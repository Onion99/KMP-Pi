@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.chmod
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.getenv
import platform.posix.mkdir
import kotlin.random.Random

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
    return Random.Default.nextBytes(size)
}

internal actual fun nativeMkdir(path: String): Boolean = mkdir(path, 0x1EDu) == 0

internal actual fun nativeHomeDir(): String = getenv("HOME")?.toKString() ?: "."

internal actual val nativePathSeparator: Char = '/'

internal actual fun nativeOpenBrowserUrl(url: String): Boolean = false

internal actual fun nativeRestrictFilePermissions(path: String) {
    chmod(path, 0x180.convert())
}
