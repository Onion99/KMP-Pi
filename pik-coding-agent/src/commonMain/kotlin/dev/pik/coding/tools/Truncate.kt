package dev.pik.coding.tools

import kotlinx.serialization.Serializable

public const val DEFAULT_MAX_LINES: Int = 2000
public const val DEFAULT_MAX_BYTES: Int = 50 * 1024
public const val GREP_MAX_LINE_LENGTH: Int = 500

@Serializable
public data class TruncationResult(
    val content: String,
    val truncated: Boolean,
    val truncatedBy: String?, // "lines" | "bytes" | null
    val totalLines: Int,
    val totalBytes: Int,
    val outputLines: Int,
    val outputBytes: Int,
    val lastLinePartial: Boolean,
    val firstLineExceedsLimit: Boolean,
    val maxLines: Int,
    val maxBytes: Int,
)

public fun formatSize(bytes: Int): String = formatSize(bytes.toLong())

public fun formatSize(bytes: Long): String = when {
    bytes < 1024L -> "${bytes}B"
    bytes < 1024L * 1024L -> "${((bytes / 1024.0) * 10).toLong() / 10.0}KB"
    bytes < 1024L * 1024L * 1024L -> "${((bytes / (1024.0 * 1024.0)) * 10).toLong() / 10.0}MB"
    else -> "${((bytes / (1024.0 * 1024.0 * 1024.0)) * 10).toLong() / 10.0}GB"
}

/** Zero-allocation UTF-8 encoded byte length of [text]. */
internal fun utf8ByteLength(text: String): Int {
    val len = text.length
    var bytes = len
    var i = 0
    while (i < len) {
        val c = text[i]
        if (c < '\u0080') {
            i++
            continue
        }
        val code = c.code
        if (code < 0x800) {
            bytes += 1
        } else if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) {
            bytes += 2
            i++
        } else {
            bytes += 2
        }
        i++
    }
    return bytes
}

private const val CHUNK_SCAN_THRESHOLD: Int = 1024
private const val CHUNK_BUF_SIZE: Int = 8192

private fun scanBytesAndNewlines(content: String, effectiveEnd: Int): Long {
    val len = content.length
    var bytes = len
    var newlines = 0
    if (len >= CHUNK_SCAN_THRESHOLD) {
        val buf = CharArray(CHUNK_BUF_SIZE)
        var p = 0
        while (p < len) {
            val n = minOf(CHUNK_BUF_SIZE, len - p)
            content.toCharArray(buf, 0, p, p + n)
            var i = 0
            while (i < n) {
                val c = buf[i]
                val code = c.code
                if (code < 0x80) {
                    if (code == 10) newlines++
                } else if (code < 0x800) {
                    bytes += 1
                } else if (c.isLowSurrogate() && (p + i) > 0 && (if (i > 0) buf[i - 1] else content[p + i - 1]).isHighSurrogate()) {
                    // Already counted 2 extra bytes on preceding high surrogate
                } else {
                    bytes += 2
                }
                i++
            }
            p += n
        }
    } else {
        for (i in 0 until len) {
            val c = content[i]
            val code = c.code
            if (code < 0x80) {
                if (code == 10) newlines++
            } else if (code < 0x800) {
                bytes += 1
            } else if (c.isLowSurrogate() && i > 0 && content[i - 1].isHighSurrogate()) {
                // Already counted 2 extra bytes on preceding high surrogate
            } else {
                bytes += 2
            }
        }
    }
    if (effectiveEnd < len && content[len - 1] == '\n') {
        newlines--
    }
    return (bytes.toLong() shl 32) or (newlines.toLong() and 0xFFFF_FFFFL)
}

internal fun utf8ByteLength(text: String, start: Int = 0, end: Int = text.length): Int {
    val span = end - start
    var bytes = span
    if (span >= CHUNK_SCAN_THRESHOLD) {
        val buf = CharArray(CHUNK_BUF_SIZE)
        var p = start
        while (p < end) {
            val n = minOf(CHUNK_BUF_SIZE, end - p)
            text.toCharArray(buf, 0, p, p + n)
            var i = 0
            while (i < n) {
                val c = buf[i]
                val code = c.code
                if (code >= 0x80) {
                    if (code < 0x800) {
                        bytes += 1
                    } else if (c.isLowSurrogate() && (p + i) > start && (if (i > 0) buf[i - 1] else text[p + i - 1]).isHighSurrogate()) {
                        // Already counted on preceding high surrogate
                    } else {
                        bytes += 2
                    }
                }
                i++
            }
            p += n
        }
        return bytes
    }
    for (i in start until end) {
        val c = text[i]
        val code = c.code
        if (code >= 0x80) {
            if (code < 0x800) {
                bytes += 1
            } else if (c.isLowSurrogate() && i > start && text[i - 1].isHighSurrogate()) {
                // Already counted on preceding high surrogate
            } else {
                bytes += 2
            }
        }
    }
    return bytes
}

internal fun utf8ByteLength(text: CharSequence, start: Int = 0, end: Int = text.length): Int {
    if (text is String) return utf8ByteLength(text, start, end)
    var bytes = end - start
    for (i in start until end) {
        val c = text[i]
        if (c.code >= 0x80) {
            bytes += when {
                c.code < 0x800 -> 1
                c.isLowSurrogate() && i > start && text[i - 1].isHighSurrogate() -> 0
                else -> 2
            }
        }
    }
    return bytes
}

/**
 * Truncates content from the head (keeps first N lines / bytes). Suitable for file reads.
 */
public fun truncateHead(
    content: String,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
): TruncationResult {
    val len = content.length
    val trailingNl = len > 0 && content[len - 1] == '\n'
    val effectiveEnd = if (trailingNl) len - 1 else len
    val packed = scanBytesAndNewlines(content, effectiveEnd)
    val totalBytes = (packed ushr 32).toInt()
    val totalLines = if (len == 0) 0 else packed.toInt() + 1

    if (totalLines <= maxLines && totalBytes <= maxBytes) {
        return TruncationResult(
            content = content,
            truncated = false,
            truncatedBy = null,
            totalLines = totalLines,
            totalBytes = totalBytes,
            outputLines = totalLines,
            outputBytes = totalBytes,
            lastLinePartial = false,
            firstLineExceedsLimit = false,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    if (totalLines > 0) {
        val nl = content.indexOf('\n')
        val firstLineEnd = if (nl < 0 || nl > effectiveEnd) effectiveEnd else nl
        if (utf8ByteLength(content, 0, firstLineEnd) > maxBytes) {
            return TruncationResult(
                content = "",
                truncated = true,
                truncatedBy = "bytes",
                totalLines = totalLines,
                totalBytes = totalBytes,
                outputLines = 0,
                outputBytes = 0,
                lastLinePartial = false,
                firstLineExceedsLimit = true,
                maxLines = maxLines,
                maxBytes = maxBytes,
            )
        }
    }

    var keptLines = 0
    var outBytes = 0
    var sliceEnd = 0
    var truncatedBy = "lines"
    var pos = 0
    while (keptLines < maxLines && totalLines > 0) {
        val nl = content.indexOf('\n', pos)
        val lineEnd = if (nl < 0 || nl > effectiveEnd) effectiveEnd else nl
        val needed = utf8ByteLength(content, pos, lineEnd) + if (keptLines > 0) 1 else 0
        if (outBytes + needed > maxBytes) {
            truncatedBy = "bytes"
            break
        }
        outBytes += needed
        keptLines++
        sliceEnd = lineEnd
        if (nl < 0 || lineEnd >= effectiveEnd) break
        pos = nl + 1
    }
    if (totalBytes > maxBytes && keptLines == totalLines) {
        truncatedBy = "bytes"
    } else if (keptLines >= maxLines && outBytes <= maxBytes) {
        truncatedBy = "lines"
    }
    val outContent = if (keptLines == 0) "" else content.substring(0, sliceEnd)
    return TruncationResult(
        content = outContent,
        truncated = true,
        truncatedBy = truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = keptLines,
        outputBytes = outBytes,
        lastLinePartial = false,
        firstLineExceedsLimit = false,
        maxLines = maxLines,
        maxBytes = maxBytes,
    )
}

/**
 * Truncates content from the tail (keeps last N lines / bytes). Suitable for bash output.
 */
public fun truncateTail(
    content: String,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
): TruncationResult {
    val len = content.length
    val trailingNl = len > 0 && content[len - 1] == '\n'
    val effectiveEnd = if (trailingNl) len - 1 else len
    val packed = scanBytesAndNewlines(content, effectiveEnd)
    val totalBytes = (packed ushr 32).toInt()
    val totalLines = if (len == 0) 0 else packed.toInt() + 1

    if (totalLines <= maxLines && totalBytes <= maxBytes) {
        return TruncationResult(
            content = content,
            truncated = false,
            truncatedBy = null,
            totalLines = totalLines,
            totalBytes = totalBytes,
            outputLines = totalLines,
            outputBytes = totalBytes,
            lastLinePartial = false,
            firstLineExceedsLimit = false,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    var lineEnd = effectiveEnd
    var sliceStart = effectiveEnd
    var keptLines = 0
    var outBytes = 0
    var truncatedBy = "lines"
    var lastLinePartial = false
    var partialContent: String? = null

    if (totalLines > 0) {
        while (true) {
            if (keptLines >= maxLines) {
                truncatedBy = "lines"
                break
            }
            val prevNl = if (lineEnd > 0) content.lastIndexOf('\n', lineEnd - 1) else -1
            val lineStart = prevNl + 1
            val lineBytes = utf8ByteLength(content, lineStart, lineEnd) + if (keptLines > 0) 1 else 0
            if (outBytes + lineBytes > maxBytes) {
                truncatedBy = "bytes"
                if (keptLines == 0) {
                    val slice = truncateRangeToLastUtf8Bytes(content, lineStart, lineEnd, maxBytes)
                    partialContent = slice
                    outBytes = utf8ByteLength(slice)
                    keptLines = 1
                    lastLinePartial = true
                }
                break
            }
            sliceStart = lineStart
            outBytes += lineBytes
            keptLines++
            if (prevNl < 0) break
            lineEnd = prevNl
        }
    }

    if (totalBytes > maxBytes && keptLines == totalLines && truncatedBy != "bytes") {
        truncatedBy = "bytes"
    }
    val outContent = partialContent ?: if (keptLines == 0) "" else content.substring(sliceStart, effectiveEnd)
    return TruncationResult(
        content = outContent,
        truncated = true,
        truncatedBy = truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = keptLines,
        outputBytes = outBytes,
        lastLinePartial = lastLinePartial,
        firstLineExceedsLimit = false,
        maxLines = maxLines,
        maxBytes = maxBytes,
    )
}

private fun truncateStringToLastUtf8Bytes(str: String, maxBytes: Int): String =
    truncateRangeToLastUtf8Bytes(str, 0, str.length, maxBytes)

private fun truncateRangeToLastUtf8Bytes(str: String, start: Int, end: Int, maxBytes: Int): String {
    if (maxBytes <= 0 || start >= end) return ""
    var bytes = 0
    var i = end
    if (end - start >= CHUNK_SCAN_THRESHOLD) {
        val buf = CharArray(CHUNK_BUF_SIZE)
        while (i > start) {
            val chunkStart = maxOf(start, i - CHUNK_BUF_SIZE)
            val n = i - chunkStart
            str.toCharArray(buf, 0, chunkStart, i)
            var j = n
            while (j > 0) {
                val c = buf[j - 1]
                val step: Int
                val charBytes: Int
                if (c.code < 0x80) {
                    step = 1
                    charBytes = 1
                } else if (c.code < 0x800) {
                    step = 1
                    charBytes = 2
                } else if (c.isLowSurrogate() && chunkStart + j - 2 >= start &&
                    (if (j >= 2) buf[j - 2] else str[chunkStart - 1]).isHighSurrogate()
                ) {
                    step = 2
                    charBytes = 4
                } else {
                    step = 1
                    charBytes = 3
                }
                if (bytes + charBytes > maxBytes) {
                    val finalPos = chunkStart + j
                    return if (finalPos == start && start == 0 && end == str.length) str else str.substring(finalPos, end)
                }
                bytes += charBytes
                j -= step
            }
            i = chunkStart + j
        }
        return if (start == 0 && end == str.length) str else str.substring(start, end)
    }
    while (i > start) {
        val prevI = if (str[i - 1].isLowSurrogate() && i - 2 >= start && str[i - 2].isHighSurrogate()) i - 2 else i - 1
        val charBytes = if (i - prevI == 2) {
            4
        } else {
            val code = str[prevI].code
            when {
                code < 0x80 -> 1
                code < 0x800 -> 2
                else -> 3
            }
        }
        if (bytes + charBytes > maxBytes) break
        bytes += charBytes
        i = prevI
    }
    return if (i == start && start == 0 && end == str.length) str else str.substring(i, end)
}

/**
 * Bounded O(1)-amortized, zero-per-line-allocation 2x sliding flat [CharArray] rolling tail buffer
 * for streaming bash/process output.
 *
 * Since every UTF-16 code unit encodes to at least 1 UTF-8 byte, keeping a contiguous tail of at
 * least `window = maxBytes + 64` chars inside a `2 * window` flat buffer guarantees:
 * - Zero per-line `String` / `Pair` allocations on [append]
 * - Zero ring-wrap modulo/copy overhead on [renderTail] (single contiguous `concatToString` slice!)
 */
internal class RollingTailBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) {
    private val window: Int = maxBytes.coerceIn(1, 16 * 1024 * 1024) + 64
    private val maxBufCap: Int = window * 2
    private var buf = CharArray(minOf(maxBufCap, 4096))
    private var end: Int = 0
    private var truncatedOnce: Boolean = false

    private fun ensureCapacity(needed: Int) {
        if (needed <= buf.size) return
        var newCap = buf.size * 2
        while (newCap < needed && newCap < maxBufCap) {
            newCap *= 2
        }
        buf = buf.copyOf(minOf(newCap, maxBufCap))
    }

    fun append(chunk: String) {
        val len = chunk.length
        if (len == 0) return
        if (len >= window) {
            if (buf.size < window) buf = CharArray(minOf(maxBufCap, maxOf(buf.size * 2, window)))
            chunk.toCharArray(buf, 0, len - window, len)
            end = window
            truncatedOnce = true
            return
        }
        if (end + len > buf.size) {
            if (buf.size < maxBufCap) {
                ensureCapacity(end + len)
            }
            if (end + len > buf.size) {
                val keep = minOf(end, window)
                if (keep > 0) {
                    buf.copyInto(buf, 0, end - keep, end)
                }
                end = keep
                truncatedOnce = true
            }
        }
        chunk.toCharArray(buf, end, 0, len)
        end += len
    }

    fun renderTail(): String {
        if (end == 0 || maxLines <= 0 || maxBytes <= 0) return ""
        val minStart = if (truncatedOnce && end > window) end - window else 0
        // Match line-oriented semantics: a single trailing '\n' terminates the last complete line
        // rather than appending an extra blank line.
        val effectiveEnd = if (buf[end - 1] == '\n') end - 1 else end
        if (effectiveEnd <= minStart) return ""

        val b = buf
        val maxB = maxBytes
        val maxL = maxLines
        var i = effectiveEnd
        var bytes = 0
        var lineCount = 1
        var sawNewline = false
        var bestLineStart = -1
        var byteCutPos = effectiveEnd

        while (i > minStart) {
            val c = b[i - 1]
            val code = c.code
            if (code < 0x80) {
                if (c == '\n') {
                    if (bytes <= maxB) bestLineStart = i
                    if (lineCount >= maxL || bytes + 1 > maxB) {
                        sawNewline = true
                        break
                    }
                    sawNewline = true
                    bytes += 1
                    lineCount++
                    i--
                } else {
                    if (bytes + 1 > maxB) {
                        byteCutPos = i
                        break
                    }
                    bytes += 1
                    i--
                }
            } else {
                val step: Int
                val charBytes: Int
                if (code < 0x800) {
                    step = 1
                    charBytes = 2
                } else if (c.isLowSurrogate() && i - 2 >= minStart && b[i - 2].isHighSurrogate()) {
                    step = 2
                    charBytes = 4
                } else {
                    step = 1
                    charBytes = 3
                }
                if (bytes + charBytes > maxB) {
                    byteCutPos = i
                    break
                }
                bytes += charBytes
                i -= step
            }
        }

        val startIdx = when {
            i == minStart && bytes <= maxB -> minStart
            !sawNewline -> byteCutPos
            bestLineStart >= 0 -> bestLineStart
            else -> byteCutPos
        }
        if (startIdx >= effectiveEnd) return ""
        return b.concatToString(startIdx, effectiveEnd)
    }
}
