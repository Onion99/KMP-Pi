@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.coding.platform

import dev.pi.ai.util.shortHexId
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getcwd
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename

internal data class NativePathInfo(
    val exists: Boolean,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val size: Long,
    val modifiedMs: Long,
)

internal expect fun nativePathInfo(path: String): NativePathInfo
internal expect fun nativeMakeDir(path: String): Boolean
internal expect fun nativeTempDir(): String
internal expect fun nativeUserHomeDir(): String
internal expect fun nativeIsWindows(): Boolean
internal expect fun nativeRestrictPrivateFile(path: String)
internal expect fun createNativeProcessExecutor(): ProcessExecutor

private class PosixFileSystem : FileSystem {
    private val sep: Char get() = if (nativeIsWindows()) '\\' else '/'

    override fun exists(path: String): Boolean = nativePathInfo(expandHome(path)).exists

    override fun isDirectory(path: String): Boolean = nativePathInfo(expandHome(path)).isDirectory

    override fun isFile(path: String): Boolean = nativePathInfo(expandHome(path)).isFile

    override fun readText(path: String): String = readBytes(path).decodeToString()

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        val p = expandHome(path)
        val fp = fopen(p, "rb") ?: throw IllegalStateException("File not found: $path")
        try {
            val chunk = ByteArray(16384)
            var lineBuf = ByteArray(1024)
            var lineLen = 0
            var stop = false

            fun emitLine(): Boolean {
                val end = if (lineLen > 0 && lineBuf[lineLen - 1] == '\r'.code.toByte()) lineLen - 1 else lineLen
                val str = if (end == 0) "" else lineBuf.decodeToString(0, end)
                lineLen = 0
                return action(str)
            }

            fun appendSlice(src: ByteArray, from: Int, to: Int) {
                val count = to - from
                if (count <= 0) return
                val needed = lineLen + count
                if (needed > lineBuf.size) {
                    var newSize = lineBuf.size * 2
                    while (newSize < needed) newSize *= 2
                    lineBuf = lineBuf.copyOf(newSize)
                }
                src.copyInto(lineBuf, destinationOffset = lineLen, startIndex = from, endIndex = to)
                lineLen = needed
            }

            chunk.usePinned { pinned ->
                while (!stop) {
                    val n = fread(pinned.addressOf(0), 1u, chunk.size.convert(), fp).toInt()
                    if (n <= 0) break
                    var segStart = 0
                    for (i in 0 until n) {
                        if (chunk[i] == '\n'.code.toByte()) {
                            if (lineLen == 0) {
                                val end = if (i > segStart && chunk[i - 1] == '\r'.code.toByte()) i - 1 else i
                                val str = if (end == segStart) "" else chunk.decodeToString(segStart, end)
                                if (!action(str)) {
                                    stop = true
                                    break
                                }
                            } else {
                                appendSlice(chunk, segStart, i)
                                if (!emitLine()) {
                                    stop = true
                                    break
                                }
                            }
                            segStart = i + 1
                        }
                    }
                    if (!stop && segStart < n) {
                        appendSlice(chunk, segStart, n)
                    }
                }
            }
            if (!stop && lineLen > 0) {
                emitLine()
            }
        } finally {
            fclose(fp)
        }
    }

    override fun readBytes(path: String): ByteArray {
        val p = expandHome(path)
        val info = nativePathInfo(p)
        val fp = fopen(p, "rb") ?: throw IllegalStateException("File not found: $path")
        return try {
            if (info.isFile && info.size >= 0L && info.size <= Int.MAX_VALUE.toLong()) {
                val expected = info.size.toInt()
                if (expected == 0) return ByteArray(0)
                val out = ByteArray(expected)
                var pos = 0
                out.usePinned { pinned ->
                    while (pos < expected) {
                        val n = fread(pinned.addressOf(pos), 1u, (expected - pos).convert(), fp).toInt()
                        if (n <= 0) break
                        pos += n
                    }
                }
                if (pos == expected) out else out.copyOf(pos)
            } else {
                val chunks = mutableListOf<ByteArray>()
                var total = 0
                val buf = ByteArray(16384)
                buf.usePinned { pinned ->
                    while (true) {
                        val n = fread(pinned.addressOf(0), 1u, buf.size.convert(), fp).toInt()
                        if (n <= 0) break
                        chunks += buf.copyOf(n)
                        total += n
                    }
                }
                val out = ByteArray(total)
                var pos = 0
                for (c in chunks) {
                    c.copyInto(out, pos)
                    pos += c.size
                }
                out
            }
        } finally {
            fclose(fp)
        }
    }

    override fun writeText(path: String, content: String) {
        writeBytes(path, content.encodeToByteArray())
    }

    override fun writePrivateText(path: String, content: String) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val tmp = "$p.${shortHexId(4)}.tmp"
        val bytes = content.encodeToByteArray()
        writeBytes(tmp, bytes)
        nativeRestrictPrivateFile(tmp)
        if (rename(tmp, p) != 0) {
            remove(p)
            if (rename(tmp, p) != 0) {
                writeBytes(p, bytes)
                nativeRestrictPrivateFile(p)
                remove(tmp)
            }
        }
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val fp = fopen(p, "wb") ?: throw IllegalStateException("Cannot write file: $path")
        try {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp)
                }
            }
        } finally {
            fclose(fp)
        }
    }

    override fun appendText(path: String, content: String) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val bytes = content.encodeToByteArray()
        val fp = fopen(p, "ab") ?: throw IllegalStateException("Cannot append file: $path")
        try {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp)
                }
            }
        } finally {
            fclose(fp)
        }
    }

    override fun mkdirs(path: String) {
        val norm = normalizePath(expandHome(path))
        val slashNorm = norm.replace('\\', '/')
        val segments = slashNorm.split('/').filter { it.isNotEmpty() }
        var cur = if (slashNorm.startsWith("/")) "/" else ""
        for (seg in segments) {
            cur = when {
                cur.isEmpty() -> seg
                cur == "/" -> "/$seg"
                else -> "$cur/$seg"
            }
            if (nativeIsWindows() && cur.length == 2 && cur[1] == ':') continue
            val nativeCur = if (nativeIsWindows()) cur.replace('/', '\\') else cur
            if (!nativePathInfo(nativeCur).isDirectory) {
                nativeMakeDir(nativeCur)
            }
        }
    }

    override fun listDir(path: String): List<DirEntry> {
        val norm = normalizePath(expandHome(path))
        val dir = opendir(norm) ?: return emptyList()
        val result = mutableListOf<DirEntry>()
        try {
            while (true) {
                val entry = readdir(dir) ?: break
                val name = entry.pointed.d_name.toKString()
                if (name == "." || name == "..") continue
                val childPath = resolve(norm, name)
                val info = nativePathInfo(childPath)
                result += DirEntry(name = name, path = childPath, isDirectory = info.isDirectory)
            }
        } finally {
            closedir(dir)
        }
        return result
    }

    override fun fileSize(path: String): Long = nativePathInfo(expandHome(path)).size

    override fun lastModifiedMs(path: String): Long = nativePathInfo(expandHome(path)).modifiedMs

    override fun resolve(base: String, child: String): String {
        val expandedChild = expandHome(child)
        val combined = if (isAbsolutePath(expandedChild)) {
            expandedChild
        } else {
            val b = expandHome(base).trimEnd('/', '\\')
            if (b.isEmpty()) expandedChild else "$b$sep$expandedChild"
        }
        return normalizePath(combined)
    }

    override fun normalize(path: String): String {
        val expanded = expandHome(path)
        val full = if (isAbsolutePath(expanded)) {
            expanded
        } else {
            "${currentWorkingDir().trimEnd('/', '\\')}$sep$expanded"
        }
        return normalizePath(full)
    }

    override fun parent(path: String): String? {
        val norm = normalizePath(expandHome(path)).replace('\\', '/')
        if (norm == "/" || (norm.length == 3 && norm[1] == ':' && norm[2] == '/')) return null
        val idx = norm.lastIndexOf('/')
        if (idx < 0) return null
        val raw = when {
            idx == 0 -> "/"
            idx == 2 && norm[1] == ':' -> norm.substring(0, 3)
            else -> norm.substring(0, idx)
        }
        return if (nativeIsWindows()) raw.replace('/', '\\') else raw
    }

    override fun fileName(path: String): String {
        val norm = path.replace('\\', '/').trimEnd('/')
        return norm.substringAfterLast('/', norm)
    }

    override fun createTempFile(prefix: String, suffix: String): String {
        val dir = nativeTempDir().trimEnd('/', '\\')
        val candidate = normalizePath("$dir$sep$prefix${shortHexId(6)}$suffix")
        writeText(candidate, "")
        return candidate
    }

    private fun expandHome(path: String): String = when {
        path == "~" -> nativeUserHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") ->
            nativeUserHomeDir().trimEnd('/', '\\') + sep + path.substring(2)
        else -> path
    }

    private fun isAbsolutePath(path: String): Boolean {
        val p = path.replace('\\', '/')
        if (p.startsWith("/")) return true
        return p.length >= 3 && p[0].isLetter() && p[1] == ':' && p[2] == '/'
    }

    private fun normalizePath(raw: String): String {
        val replaced = raw.replace('\\', '/')
        val drivePrefix = if (replaced.length >= 2 && replaced[0].isLetter() && replaced[1] == ':') {
            replaced.substring(0, 2)
        } else {
            ""
        }
        val body = if (drivePrefix.isNotEmpty()) replaced.substring(2) else replaced
        val isRooted = body.startsWith("/")
        val parts = ArrayDeque<String>()
        for (seg in body.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeLast() else if (!isRooted) parts.addLast("..")
                else -> parts.addLast(seg)
            }
        }
        val joined = parts.joinToString("/")
        val normalized = when {
            drivePrefix.isNotEmpty() -> if (isRooted) "$drivePrefix/$joined" else "$drivePrefix$joined"
            isRooted -> "/$joined"
            else -> joined.ifEmpty { "." }
        }
        return if (nativeIsWindows()) normalized.replace('/', '\\') else normalized
    }
}

private val posixFs = PosixFileSystem()
private val nativeExec by lazy { createNativeProcessExecutor() }

public actual fun defaultFileSystem(): FileSystem = posixFs

public actual fun defaultProcessExecutor(): ProcessExecutor = nativeExec

public actual fun currentWorkingDir(): String = memScoped {
    val buf = allocArray<ByteVar>(4096)
    getcwd(buf, 4096.convert())?.toKString() ?: "."
}

public actual fun userHomeDir(): String = nativeUserHomeDir()

public actual fun isWindowsPlatform(): Boolean = nativeIsWindows()

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = null
