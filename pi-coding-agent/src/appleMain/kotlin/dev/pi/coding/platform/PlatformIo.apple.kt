@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.coding.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.chmod
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.stat

internal actual fun nativePathInfo(path: String): NativePathInfo = memScoped {
    val st = alloc<stat>()
    if (stat(path, st.ptr) != 0) {
        return NativePathInfo(exists = false, isDirectory = false, isFile = false, size = 0L, modifiedMs = 0L)
    }
    val mode = st.st_mode.toInt() and S_IFMT
    val mtimeMs = st.st_mtimespec.tv_sec * 1000L + st.st_mtimespec.tv_nsec / 1_000_000L
    NativePathInfo(
        exists = true,
        isDirectory = mode == S_IFDIR,
        isFile = mode == S_IFREG,
        size = st.st_size,
        modifiedMs = mtimeMs,
    )
}

internal actual fun nativeMakeDir(path: String): Boolean = mkdir(path, 0x1EDu) == 0

internal actual fun nativeTempDir(): String =
    getenv("TMPDIR")?.toKString()?.takeIf { it.isNotBlank() } ?: "/tmp"

internal actual fun nativeUserHomeDir(): String =
    getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() } ?: "."

internal actual fun nativeIsWindows(): Boolean = false

internal actual fun nativeRestrictPrivateFile(path: String) {
    chmod(path, 0x180.convert())
}
