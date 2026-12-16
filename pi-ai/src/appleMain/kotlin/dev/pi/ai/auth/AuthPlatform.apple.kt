@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf
import platform.posix.chmod
import platform.posix.getenv
import platform.posix.mkdir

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
