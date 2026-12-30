package dev.pik.coding.tools

import dev.pik.ai.util.createPikLock
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.positionedFiles
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Per-tool offsets only. Never share contents, descriptors or locks across unrelated files. */
internal class IndexedLineReader(private val fs: FileSystem) {
    private val lock = createPikLock()
    private val recent = LinkedHashMap<String, Index>()

    suspend fun readPage(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (String, Boolean) -> Boolean,
    ): Int {
        val source = fs.positionedFiles()
        val stamp = source?.let { runCatching { it.stamp(path) }.getOrNull() }
        if (source == null || stamp == null || stamp.size <= 0 || stamp.modifiedMs < 0) {
            return fs.forEachLineBounded(path, skipLines, maxLineBytes, action)
        }
        val index = lock.withLock {
            val current = recent.remove(path)?.takeIf { it.stamp == stamp } ?: Index(stamp)
            if (recent.size >= 8) recent.remove(recent.keys.first())
            recent[path] = current
            current
        }
        return index.mutex.withLock {
            val currentStamp = runCatching { source.stamp(path) }.getOrNull()
            if (currentStamp != stamp) {
                return@withLock fs.forEachLineBounded(path, skipLines, maxLineBytes, action)
            }
            index.scan(source, path, skipLines, maxLineBytes, action)
        }
    }

    private data class Position(val line: Int, val offset: Long)

    private class Index(val stamp: FileStamp) {
        val mutex = Mutex()
        private val points = mutableListOf(Position(0, 0))
        private var stride = 256
        private var cursor = points.first()

        private fun closest(target: Int): Position {
            if (cursor.line == target) return cursor
            val checkpoint = points[minOf(target / stride, points.lastIndex)]
            return if (cursor.line in checkpoint.line..target) cursor else checkpoint
        }

        private fun remember(line: Int, offset: Long) {
            if (line % stride != 0 || line <= points.last().line) return
            if (points.size == 4096) {
                stride *= 2
                points.removeAll { it.line % stride != 0 }
            }
            points.add(Position(line, offset))
        }

        fun scan(
            source: PositionedFiles, path: String, skip: Int, limit: Int,
            action: (String, Boolean) -> Boolean,
        ): Int {
            val start = closest(skip)
            var line = start.line
            var absolute = start.offset
            var lineStart = absolute
            var skipLf = false
            var stopped = false
            var carry = ByteArray(0)
            var used = 0
            // Size read buffer proportionally to file size (capped at 32 KiB) so small source files
            // do not allocate 32 KiB + 50 KiB buffers per read call.
            val bufSize = minOf(32 * 1024L, stamp.size.coerceAtLeast(1L)).toInt().coerceAtLeast(256)
            val buf = ByteArray(bufSize)

            fun emit(text: String, overflow: Boolean): Boolean {
                if (!action(text, overflow)) {
                    // ReadTool looks one line ahead. Resume at the rejected line, including
                    // when it crossed a buffer boundary or exceeded the byte budget.
                    cursor = Position(line, lineStart)
                    stopped = true
                }
                line++
                used = 0
                return !stopped
            }

            source.readChunks(path, absolute, buf) { n ->
                var pos = 0
                while (pos < n) {
                    if (skipLf) {
                        if (buf[pos] == 10.toByte()) pos++
                        skipLf = false
                        lineStart = absolute + pos
                        if (pos == n) break
                    }
                    if (lineStart == absolute + pos) remember(line, lineStart)
                    val from = pos
                    while (pos < n && buf[pos] != 10.toByte() && buf[pos] != 13.toByte()) pos++
                    val len = pos - from
                    if (line < skip) {
                        if (pos < n) line++
                    } else if (len > limit - used) {
                        check(!emit("", true)) { "ReadTool must stop at an oversized line" }
                        return@readChunks false
                    } else if (pos < n && used == 0) {
                        if (!emit(buf.decodeToString(from, pos), false)) return@readChunks false
                    } else {
                        val needed = used + len
                        if (needed > carry.size) {
                            val nextCap = minOf(limit, maxOf(256, carry.size * 2, needed))
                            carry = carry.copyOf(nextCap)
                        }
                        buf.copyInto(carry, used, from, pos)
                        used = needed
                        if (pos < n && !emit(carry.decodeToString(0, used), false)) return@readChunks false
                    }
                    if (pos < n) {
                        skipLf = buf[pos++] == 13.toByte()
                        lineStart = absolute + pos
                    }
                }
                absolute += n
                true
            }
            if (!stopped && absolute > lineStart) {
                if (line < skip) line++ else emit(carry.decodeToString(0, used), false)
            }
            return line
        }
    }
}
