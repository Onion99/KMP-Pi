@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier
import platform.Foundation.preferredLanguages
import platform.posix.DT_DIR
import platform.posix.DT_LNK
import platform.posix.DT_REG
import platform.posix.EINTR
import platform.posix.FILE
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.chmod
import platform.posix.close
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fopen
import platform.posix.free
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.realpath
import platform.posix.remove
import platform.posix.rename
import platform.posix.stat
import platform.posix.write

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

internal actual fun nativeMakeDir(path: String): Boolean = mkdir(path, 0x1ED.convert()) == 0

internal actual fun nativeTempDir(): String =
    getenv("TMPDIR")?.toKString()?.takeIf { it.isNotBlank() } ?: "/tmp"

internal actual fun nativeUserHomeDir(): String =
    getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() } ?: "."

internal actual fun nativeCurrentWorkingDir(): String = memScoped {
    val buf = allocArray<ByteVar>(4096)
    getcwd(buf, 4096.convert())?.toKString() ?: "."
}

internal actual fun nativeIsWindows(): Boolean = false

internal actual fun nativeRestrictPrivateFile(path: String) {
    chmod(path, 0x180.convert())
}

internal actual fun nativeOpenFile(path: String, mode: String): CPointer<FILE>? = fopen(path, mode)

internal actual fun nativeListDirWithMetadata(path: String): List<DirEntryMeta> {
    val dir = opendir(path) ?: return emptyList()
    val base = path.trimEnd('/')
    val sep = if (base.isEmpty()) "/" else "$base/"
    val result = mutableListOf<DirEntryMeta>()
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name == "." || name == "..") continue
            val childPath = "$sep$name"
            val dType = entry.pointed.d_type.toInt() and 0xFF
            when (dType) {
                DT_DIR -> result += DirEntryMeta(
                    name = name,
                    path = childPath,
                    isDirectory = true,
                    isSymbolicLink = false,
                    size = 0L,
                )
                DT_REG -> result += DirEntryMeta(
                    name = name,
                    path = childPath,
                    isDirectory = false,
                    isSymbolicLink = false,
                )
                else -> {
                    val info = nativePathInfo(childPath)
                    result += DirEntryMeta(
                        name = name,
                        path = childPath,
                        isDirectory = info.isDirectory,
                        isSymbolicLink = true,
                        size = if (info.exists) info.size else -1L,
                        modifiedMs = if (info.exists) info.modifiedMs else -1L,
                    )
                }
            }
        }
    } finally {
        closedir(dir)
    }
    return result
}

internal actual fun nativeListDir(path: String): List<DirEntry> =
    nativeListDirWithMetadata(path).map { DirEntry(name = it.name, path = it.path, isDirectory = it.isDirectory) }

internal actual fun nativeRename(from: String, to: String): Boolean = rename(from, to) == 0

internal actual fun nativeRemove(path: String): Boolean = remove(path) == 0

internal actual fun nativeWritePrivateBytes(path: String, bytes: ByteArray) {
    val fd = open(path, O_WRONLY or O_CREAT or O_EXCL, 0x180)
    if (fd < 0) throw IllegalStateException("Cannot securely create private file: $path")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                    if (written < 0) {
                        if (errno == EINTR) continue
                        throw IllegalStateException("Failed writing private file: $path")
                    }
                    if (written == 0) throw IllegalStateException("Failed writing private file: $path")
                    offset += written
                }
            }
        }
    } finally {
        close(fd)
    }
}

internal actual fun nativeRealPath(path: String): String? {
    val resolved = realpath(path, null) ?: return null
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

internal actual fun nativeSystemLocaleTag(): String? {
    val preferred = NSLocale.preferredLanguages.firstOrNull() as? String
    if (!preferred.isNullOrBlank()) return preferred
    val current = NSLocale.currentLocale.localeIdentifier
    if (current.isNotBlank()) return current
    return dev.pik.ai.util.getEnv("LC_ALL")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LC_MESSAGES")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LANG")?.takeIf { it.isNotBlank() }
}
