@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.platform

import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.shortHexId
import dev.pik.coding.resources.passthroughNormalizeImage
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fread
import platform.posix.fwrite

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
internal expect fun nativeCurrentWorkingDir(): String
internal expect fun nativeIsWindows(): Boolean
internal expect fun nativeRestrictPrivateFile(path: String)
internal expect fun nativeWritePrivateBytes(path: String, bytes: ByteArray)
internal expect fun nativeRealPath(path: String): String?
internal expect fun nativeOpenFile(path: String, mode: String): CPointer<FILE>?
internal expect fun nativeListDir(path: String): List<DirEntry>
internal expect fun nativeListDirWithMetadata(path: String): List<DirEntryMeta>
internal expect fun nativeRename(from: String, to: String): Boolean
internal expect fun nativeRemove(path: String): Boolean
internal expect fun nativeCopyToClipboard(text: String): Boolean
internal expect suspend fun nativeReadClipboard(): ClipboardPayload?
internal expect suspend fun nativeOpenExternalEditor(initialText: String, extension: String): String?
internal expect fun createNativeProcessExecutor(): ProcessExecutor
internal expect suspend fun nativeRunSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult?
internal expect suspend fun nativeStreamSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int?

internal object NativeSearchBinaryCache {
    private val lock = createPikLock()
    private val availability = HashMap<String, Boolean>()

    fun isKnownMissing(binary: String): Boolean = lock.withLock { availability[binary] == false }
    fun markAvailable(binary: String) = lock.withLock { availability[binary] = true }
    fun markMissing(binary: String) = lock.withLock { availability[binary] = false }
}

/**
 * Streaming line splitter shared by Native Windows/Linux/macOS search binary runners.
 */
internal class NativeLineSplitter {
    private val pending = StringBuilder()

    fun feed(chunk: String, onLine: (String) -> Boolean): Boolean {
        if (chunk.isEmpty()) return true
        var start = 0
        val len = chunk.length
        while (start < len) {
            val nl = chunk.indexOf('\n', start)
            if (nl < 0) {
                pending.append(chunk, start, len)
                return true
            }
            val line = if (pending.isEmpty()) {
                val end = if (nl > start && chunk[nl - 1] == '\r') nl - 1 else nl
                chunk.substring(start, end)
            } else {
                if (nl > start) pending.append(chunk, start, nl)
                val pLen = pending.length
                val end = if (pLen > 0 && pending[pLen - 1] == '\r') pLen - 1 else pLen
                val built = pending.substring(0, end)
                pending.clear()
                built
            }
            if (!onLine(line)) return false
            start = nl + 1
        }
        return true
    }

    fun finish(onLine: (String) -> Boolean): Boolean {
        if (pending.isEmpty()) return true
        val pLen = pending.length
        val end = if (pLen > 0 && pending[pLen - 1] == '\r') pLen - 1 else pLen
        val built = pending.substring(0, end)
        pending.clear()
        return onLine(built)
    }
}

/**
 * Streaming UTF-8 decoder preserving incomplete trailing multi-byte sequences across pipe chunks.
 */
internal class NativeUtf8StreamDecoder {
    private val carry = ByteArray(4)
    private var carryLen = 0

    fun decode(bytes: ByteArray, length: Int): String {
        if (length <= 0) return ""
        val combined: ByteArray
        val totalLen: Int
        if (carryLen == 0) {
            combined = bytes
            totalLen = length
        } else {
            totalLen = carryLen + length
            combined = ByteArray(totalLen)
            carry.copyInto(combined, destinationOffset = 0, startIndex = 0, endIndex = carryLen)
            bytes.copyInto(combined, destinationOffset = carryLen, startIndex = 0, endIndex = length)
            carryLen = 0
        }

        val incomplete = trailingIncompleteUtf8Bytes(combined, totalLen)
        val validEnd = totalLen - incomplete
        if (incomplete > 0) {
            combined.copyInto(carry, destinationOffset = 0, startIndex = validEnd, endIndex = totalLen)
            carryLen = incomplete
        }
        return if (validEnd > 0) combined.decodeToString(0, validEnd) else ""
    }

    fun flush(): String {
        if (carryLen <= 0) return ""
        val out = carry.decodeToString(0, carryLen)
        carryLen = 0
        return out
    }

    private fun trailingIncompleteUtf8Bytes(buf: ByteArray, len: Int): Int {
        if (len <= 0) return 0
        val last = buf[len - 1].toInt() and 0xFF
        if (last < 0x80) return 0
        val minIdx = (len - 4).coerceAtLeast(0)
        var idx = len - 1
        while (idx > minIdx && (buf[idx].toInt() and 0xC0) == 0x80) {
            idx--
        }
        val lead = buf[idx].toInt() and 0xFF
        val expected = when {
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> return 0
        }
        val available = len - idx
        return if (available < expected) available else 0
    }
}

/**
 * Bounded tail + spill-to-disk accumulator shared by Native Windows, Linux, and macOS executors,
 * matching [JvmProcessExecutor] `executeWithSpill` semantics.
 */
internal class NativeOutputSpillBuffer(
    private val maxTailBytes: Int?,
    private val createSpillFile: (() -> String)?,
    private val maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
) {
    private val unboundedOutput = if (maxTailBytes == null) StringBuilder() else null
    private val tailChunks = if (maxTailBytes != null) ArrayDeque<String>() else null
    private val tailChunkBytes = if (maxTailBytes != null) ArrayDeque<Int>() else null
    private var tailBytesCount = 0
    private val tailLimit = (maxTailBytes ?: 0) + 8192
    private var totalBytes = 0L
    private var totalNewlines = 0
    private var spillPath: String? = null
    private var spillFp: CPointer<FILE>? = null
    private var spillBytesWritten = 0L
    private var spillCapped = false
    private val effectiveMaxSpill = maxSpillBytes.coerceAtLeast(0L)

    private fun writeBounded(fp: CPointer<FILE>, bytes: ByteArray) {
        if (spillCapped) return
        val remaining = effectiveMaxSpill - spillBytesWritten
        if (remaining <= 0L) {
            capAndCloseSpill(fp)
            return
        }
        val toWrite = minOf(bytes.size.toLong(), remaining).toInt()
        if (toWrite > 0) {
            val slice = if (toWrite == bytes.size) bytes else bytes.copyOf(toWrite)
            writeBytesToFp(fp, slice)
            spillBytesWritten += toWrite.toLong()
        }
        if (toWrite < bytes.size || spillBytesWritten >= effectiveMaxSpill) {
            capAndCloseSpill(fp)
        }
    }

    private fun capAndCloseSpill(fp: CPointer<FILE>) {
        spillCapped = true
        val notice = "\n... [spill truncated at $effectiveMaxSpill bytes]\n".encodeToByteArray()
        writeBytesToFp(fp, notice)
        fflush(fp)
        fclose(fp)
        spillFp = null
    }

    fun recordChunk(chunk: String) {
        if (chunk.isEmpty()) return
        for (c in chunk) {
            if (c == '\n') totalNewlines++
        }
        if (unboundedOutput != null) {
            unboundedOutput.append(chunk)
            return
        }
        val bytes = chunk.encodeToByteArray()
        totalBytes += bytes.size.toLong()
        val fp = spillFp
        if (fp != null) {
            writeBounded(fp, bytes)
        } else if (!spillCapped && maxTailBytes != null && totalBytes > maxTailBytes.toLong() && createSpillFile != null && effectiveMaxSpill > 0L) {
            val path = createSpillFile()
            val opened = nativeOpenFile(path, "wb")
            if (opened != null) {
                spillPath = path
                spillFp = opened
                registerSpillFileForCleanup(path) { old -> nativeRemove(old) }
                for (prev in tailChunks!!) {
                    val active = spillFp ?: break
                    writeBounded(active, prev.encodeToByteArray())
                }
                spillFp?.let { writeBounded(it, bytes) }
            }
        }
        tailChunks!!.addLast(chunk)
        tailChunkBytes!!.addLast(bytes.size)
        tailBytesCount += bytes.size
        while (tailBytesCount > tailLimit && tailChunks.size > 1) {
            tailChunks.removeFirst()
            tailBytesCount -= tailChunkBytes.removeFirst()
        }
    }

    fun close() {
        val fp = spillFp
        spillFp = null
        if (fp != null) {
            fflush(fp)
            fclose(fp)
        }
    }

    fun toProcessResult(exitCode: Int?, timedOut: Boolean): ProcessResult {
        close()
        val outStr = if (unboundedOutput != null) {
            unboundedOutput.toString()
        } else {
            val sb = StringBuilder(tailBytesCount)
            for (c in tailChunks!!) sb.append(c)
            sb.toString()
        }
        val linesCount = if (totalBytes == 0L && outStr.isEmpty()) 0 else totalNewlines + 1
        return ProcessResult(
            output = outStr,
            exitCode = exitCode,
            timedOut = timedOut,
            truncated = spillPath != null,
            totalBytes = if (maxTailBytes != null) totalBytes else -1L,
            totalLines = if (maxTailBytes != null) linesCount else -1,
            fullOutputPath = spillPath,
        )
    }

    private fun writeBytesToFp(fp: CPointer<FILE>, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp)
        }
    }
}

private class PosixAppendWriter(
    private val displayPath: String,
    fp: CPointer<FILE>,
) : AppendWriter {
    private val lock = createPikLock()
    private var handle: CPointer<FILE>? = fp

    override fun append(content: String) {
        if (content.isEmpty()) return
        val bytes = content.encodeToByteArray()
        lock.withLock {
            val fp = handle ?: throw IllegalStateException("AppendWriter is closed: $displayPath")
            bytes.usePinned { pinned ->
                check(fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp).toInt() == bytes.size) {
                    "Short write: $displayPath"
                }
            }
            check(fflush(fp) == 0) { "Failed to flush file: $displayPath" }
        }
    }

    override fun close() {
        lock.withLock {
            val fp = handle
            handle = null
            if (fp != null) {
                fflush(fp)
                fclose(fp)
            }
        }
    }
}

private class PosixFileSystem : FileSystem, PositionedFiles, DirectoryScanner, PersistentAppendFiles {
    override fun openAppendWriter(path: String): AppendWriter {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val fp = nativeOpenFile(p, "ab") ?: throw IllegalStateException("Cannot append file: $path")
        return PosixAppendWriter(path, fp)
    }
    override fun stamp(path: String): FileStamp {
        val stat = nativePathInfo(expandHome(path))
        return FileStamp(stat.size, stat.modifiedMs)
    }

    override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
        val fp = nativeOpenFile(expandHome(path), "rb") ?: error("Cannot read: $path")
        try {
            var remaining = offset
            while (remaining > 0L) {
                val step = minOf(remaining, Int.MAX_VALUE.toLong())
                check(platform.posix.fseek(fp, step.convert(), platform.posix.SEEK_CUR) == 0) { "Cannot seek: $path" }
                remaining -= step
            }
            buffer.usePinned { pinned ->
                while (true) {
                    val n = fread(pinned.addressOf(0), 1u, buffer.size.convert(), fp).toInt()
                    check(platform.posix.ferror(fp) == 0) { "Cannot read: $path" }
                    if (n <= 0 || !consume(n)) break
                }
            }
        } finally {
            fclose(fp)
        }
    }

    private val sep: Char get() = if (nativeIsWindows()) '\\' else '/'

    override fun exists(path: String): Boolean = nativePathInfo(expandHome(path)).exists

    override fun isDirectory(path: String): Boolean = nativePathInfo(expandHome(path)).isDirectory

    override fun isFile(path: String): Boolean = nativePathInfo(expandHome(path)).isFile

    override fun readText(path: String): String = readBytes(path).decodeToString()

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        forEachLineBounded(path) { line, _ -> action(line) }
    }

    override fun forEachLineBounded(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int {
        val p = expandHome(path)
        val fp = nativeOpenFile(p, "rb") ?: throw IllegalStateException("File not found: $path")
        val skip = skipLines.coerceAtLeast(0)
        val limit = maxLineBytes.coerceAtLeast(1)
        var lineIdx = 0
        try {
            val chunk = ByteArray(65536)
            var lineBuf = ByteArray(1024)
            var lineLen = 0
            var skipNextLf = false
            var lineDiscarded = false
            var hasPendingLineContent = false
            var stop = false

            fun appendSlice(src: ByteArray, from: Int, to: Int) {
                val count = to - from
                if (count <= 0) return
                val needed = lineLen + count
                if (needed > lineBuf.size) {
                    var newSize = lineBuf.size * 2
                    while (newSize < needed) {
                        val doubled = newSize * 2
                        newSize = if (doubled <= 0) needed else doubled
                    }
                    if (limit < Int.MAX_VALUE && newSize > limit) newSize = limit
                    lineBuf = lineBuf.copyOf(newSize)
                }
                src.copyInto(lineBuf, destinationOffset = lineLen, startIndex = from, endIndex = to)
                lineLen = needed
            }

            chunk.usePinned { pinned ->
                while (!stop) {
                    val n = fread(pinned.addressOf(0), 1u, chunk.size.convert(), fp).toInt()
                    if (n <= 0) break
                    var pos = 0
                    if (skipNextLf && pos < n) {
                        if (chunk[pos] == 10.toByte()) pos++
                        skipNextLf = false
                    }
                    var segStart = pos
                    var i = pos
                    while (i < n) {
                        val b = chunk[i]
                        if (b == 10.toByte() || b == 13.toByte()) {
                            val lineEnd = i
                            if (b == 13.toByte()) {
                                if (i + 1 < n) {
                                    if (chunk[i + 1] == 10.toByte()) i++
                                } else {
                                    skipNextLf = true
                                }
                            }
                            if (lineIdx < skip) {
                                lineIdx++
                                hasPendingLineContent = false
                            } else if (lineDiscarded) {
                                lineDiscarded = false
                                lineLen = 0
                                hasPendingLineContent = false
                            } else {
                                val segLen = lineEnd - segStart
                                val totalLen = lineLen.toLong() + segLen.toLong()
                                lineIdx++
                                hasPendingLineContent = false
                                if (totalLen > limit.toLong()) {
                                    lineLen = 0
                                    if (!action("", true)) {
                                        stop = true
                                        break
                                    }
                                } else if (lineLen == 0) {
                                    val str = if (segLen == 0) "" else chunk.decodeToString(segStart, lineEnd)
                                    if (!action(str, false)) {
                                        stop = true
                                        break
                                    }
                                } else {
                                    appendSlice(chunk, segStart, lineEnd)
                                    val str = if (lineLen == 0) "" else lineBuf.decodeToString(0, lineLen)
                                    lineLen = 0
                                    if (!action(str, false)) {
                                        stop = true
                                        break
                                    }
                                }
                            }
                            i++
                            segStart = i
                        } else {
                            i++
                        }
                    }
                    if (!stop && segStart < n) {
                        val rem = n - segStart
                        hasPendingLineContent = true
                        if (lineIdx >= skip && !lineDiscarded) {
                            if (lineLen.toLong() + rem.toLong() > limit.toLong()) {
                                lineLen = 0
                                lineIdx++
                                if (!action("", true)) {
                                    stop = true
                                } else {
                                    lineDiscarded = true
                                }
                            } else {
                                appendSlice(chunk, segStart, n)
                            }
                        }
                    }
                }
            }
            if (!stop && hasPendingLineContent && !lineDiscarded) {
                if (lineIdx < skip) {
                    lineIdx++
                } else {
                    lineIdx++
                    val str = if (lineLen == 0) "" else lineBuf.decodeToString(0, lineLen)
                    action(str, false)
                }
            }
        } finally {
            fclose(fp)
        }
        return lineIdx
    }

    override fun readBytes(path: String): ByteArray {
        val p = expandHome(path)
        val info = nativePathInfo(p)
        val fp = nativeOpenFile(p, "rb") ?: throw IllegalStateException("File not found: $path")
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
        val tmp = "$p.${shortHexId(6)}.tmp"
        val bytes = content.encodeToByteArray()
        try {
            nativeWritePrivateBytes(tmp, bytes)
            check(nativeRename(tmp, p)) { "Cannot replace file: $path" }
        } catch (t: Throwable) {
            nativeRemove(tmp)
            throw t
        }
    }

    override fun writeAtomicText(path: String, content: String) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val tmp = "$p.${shortHexId(6)}.tmp"
        try {
            writeBytes(tmp, content.encodeToByteArray())
            check(nativeRename(tmp, p)) { "Cannot replace file: $path" }
        } catch (t: Throwable) {
            nativeRemove(tmp)
            throw t
        }
    }

    override fun delete(path: String): Boolean {
        val p = expandHome(path)
        if (!exists(p)) return false
        return nativeRemove(p)
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val fp = nativeOpenFile(p, "wb") ?: throw IllegalStateException("Cannot write file: $path")
        try {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    check(fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp).toInt() == bytes.size) {
                        "Short write: $path"
                    }
                }
            }
        } finally {
            check(fclose(fp) == 0) { "Failed to flush file: $path" }
        }
    }

    override fun appendText(path: String, content: String) {
        val p = expandHome(path)
        parent(p)?.let { mkdirs(it) }
        val bytes = content.encodeToByteArray()
        val fp = nativeOpenFile(p, "ab") ?: throw IllegalStateException("Cannot append file: $path")
        try {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    check(fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp).toInt() == bytes.size) {
                        "Short write: $path"
                    }
                }
            }
        } finally {
            check(fclose(fp) == 0) { "Failed to flush file: $path" }
        }
    }

    override fun mkdirs(path: String) {
        val norm = normalizePath(expandHome(path))
        if (nativePathInfo(norm).isDirectory) return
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

    override fun listDirWithMetadata(path: String): List<DirEntryMeta> {
        val norm = normalizePath(expandHome(path))
        return nativeListDirWithMetadata(norm)
    }

    override fun listDir(path: String): List<DirEntry> {
        val norm = normalizePath(expandHome(path))
        return nativeListDir(norm)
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

    override fun realPath(path: String): String {
        val expanded = expandHome(path)
        return nativeRealPath(expanded)?.let(::normalizePath) ?: normalize(expanded)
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
        val safePrefix = sanitizeTempFileComponent(prefix, "pik-")
        val safeSuffix = sanitizeTempFileComponent(suffix, ".tmp", allowLeadingDot = true)
        var lastErr: Throwable? = null
        repeat(8) {
            val candidate = normalizePath("$dir$sep$safePrefix${shortHexId(6)}$safeSuffix")
            try {
                nativeWritePrivateBytes(candidate, ByteArray(0))
                return candidate
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException("Cannot securely create private temp file", lastErr)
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

public actual fun currentWorkingDir(): String = nativeCurrentWorkingDir()

public actual fun userHomeDir(): String = nativeUserHomeDir()

public actual fun isWindowsPlatform(): Boolean = nativeIsWindows()

internal actual fun ioDispatcher(): CoroutineDispatcher = Dispatchers.IO

public actual fun copyToClipboard(text: String): Boolean = nativeCopyToClipboard(text)

public actual suspend fun readClipboard(): ClipboardPayload? = nativeReadClipboard()

public actual fun normalizeImageForModel(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int,
    maxBytes: Int,
): ProcessedImage? = passthroughNormalizeImage(bytes, mimeType, maxDimension, maxBytes)

public actual suspend fun openExternalEditor(initialText: String, extension: String): String? =
    nativeOpenExternalEditor(initialText, extension)

public actual suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? = nativeRunSearchBinary(binary, args, cwd, maxOutputBytes)

public actual suspend fun streamNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? = nativeStreamSearchBinary(binary, args, cwd, onLine)

public actual fun detectSystemLocaleTag(): String? =
    dev.pik.ai.util.getEnv("LC_ALL")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LC_MESSAGES")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LANG")?.takeIf { it.isNotBlank() }
