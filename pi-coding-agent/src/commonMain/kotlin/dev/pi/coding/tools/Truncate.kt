package dev.pi.coding.tools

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

public fun formatSize(bytes: Int): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "${((bytes / 1024.0) * 10).toInt() / 10.0}KB"
    else -> "${((bytes / (1024.0 * 1024.0)) * 10).toInt() / 10.0}MB"
}

private fun splitLinesForCounting(content: String): List<String> {
    if (content.isEmpty()) return emptyList()
    val lines = content.split("\n").toMutableList()
    if (content.endsWith("\n")) lines.removeAt(lines.lastIndex)
    return lines
}

private fun utf8ByteLength(text: String): Int = text.encodeToByteArray().size

/**
 * Truncates content from the head (keeps first N lines / bytes). Suitable for file reads.
 */
public fun truncateHead(
    content: String,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
): TruncationResult {
    val totalBytes = utf8ByteLength(content)
    val lines = splitLinesForCounting(content)
    val totalLines = lines.size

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

    if (lines.isNotEmpty() && utf8ByteLength(lines[0]) > maxBytes) {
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

    val outLines = mutableListOf<String>()
    var outBytes = 0
    var truncatedBy = "lines"
    for (i in lines.indices) {
        if (i >= maxLines) break
        val line = lines[i]
        val needed = utf8ByteLength(line) + if (i > 0) 1 else 0
        if (outBytes + needed > maxBytes) {
            truncatedBy = "bytes"
            break
        }
        outLines += line
        outBytes += needed
    }
    if (outLines.size >= maxLines && outBytes <= maxBytes) {
        truncatedBy = "lines"
    }
    val outContent = outLines.joinToString("\n")
    return TruncationResult(
        content = outContent,
        truncated = true,
        truncatedBy = truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = outLines.size,
        outputBytes = utf8ByteLength(outContent),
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
    val totalBytes = utf8ByteLength(content)
    val lines = splitLinesForCounting(content)
    val totalLines = lines.size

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

    val kept = ArrayDeque<String>()
    var outBytes = 0
    var truncatedBy = "lines"
    var lastLinePartial = false

    for (i in lines.lastIndex downTo 0) {
        if (kept.size >= maxLines) {
            truncatedBy = "lines"
            break
        }
        val line = lines[i]
        val lineBytes = utf8ByteLength(line) + if (kept.isNotEmpty()) 1 else 0
        if (outBytes + lineBytes > maxBytes) {
            truncatedBy = "bytes"
            if (kept.isEmpty()) {
                val slice = truncateStringToLastUtf8Bytes(line, maxBytes)
                kept.addFirst(slice)
                outBytes = utf8ByteLength(slice)
                lastLinePartial = true
            }
            break
        }
        kept.addFirst(line)
        outBytes += lineBytes
    }

    val outContent = kept.joinToString("\n")
    return TruncationResult(
        content = outContent,
        truncated = true,
        truncatedBy = truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = kept.size,
        outputBytes = utf8ByteLength(outContent),
        lastLinePartial = lastLinePartial,
        firstLineExceedsLimit = false,
        maxLines = maxLines,
        maxBytes = maxBytes,
    )
}

private fun truncateStringToLastUtf8Bytes(str: String, maxBytes: Int): String {
    val bytes = str.encodeToByteArray()
    if (bytes.size <= maxBytes) return str
    var start = bytes.size - maxBytes
    // Advance past UTF-8 continuation bytes (10xxxxxx) so we start on a valid codepoint
    while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
        start++
    }
    return bytes.decodeToString(start, bytes.size)
}
