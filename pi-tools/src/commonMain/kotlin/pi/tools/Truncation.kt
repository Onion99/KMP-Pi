package pi.tools

import kotlin.math.roundToLong
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val DEFAULT_MAX_LINES: Int = 2000
const val DEFAULT_MAX_BYTES: Int = 50 * 1024

@Serializable
enum class TruncatedBy {
    @SerialName("lines")
    LINES,

    @SerialName("bytes")
    BYTES,
}

@Serializable
data class TruncationResult(
    val content: String,
    val truncated: Boolean,
    val truncatedBy: TruncatedBy? = null,
    val totalLines: Int,
    val totalBytes: Int,
    val outputLines: Int,
    val outputBytes: Int,
    val lastLinePartial: Boolean = false,
    val firstLineExceedsLimit: Boolean = false,
    val maxLines: Int = DEFAULT_MAX_LINES,
    val maxBytes: Int = DEFAULT_MAX_BYTES,
)

fun formatSize(bytes: Long): String {
    require(bytes >= 0) { "bytes must be non-negative" }
    return when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> formatTenths(bytes, 1024L, "KB")
        else -> formatTenths(bytes, 1024L * 1024L, "MB")
    }
}

private fun formatTenths(value: Long, unitSize: Long, suffix: String): String {
    val tenths = ((value.toDouble() * 10.0) / unitSize.toDouble()).roundToLong()
    return "${tenths / 10}.${tenths % 10}$suffix"
}

/**
 * Truncates [content] from the head without splitting lines.
 *
 * When the first line alone exceeds [maxBytes], returns empty content with
 * `firstLineExceedsLimit = true`.
 */
fun truncateHead(
    content: String,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
): TruncationResult {
    require(maxLines > 0) { "maxLines must be positive" }
    require(maxBytes > 0) { "maxBytes must be positive" }

    val totalBytes = content.utf8ByteLength()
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
            firstLineExceedsLimit = false,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    val firstLineBytes = lines[0].utf8ByteLength()
    if (firstLineBytes > maxBytes) {
        return TruncationResult(
            content = "",
            truncated = true,
            truncatedBy = TruncatedBy.BYTES,
            totalLines = totalLines,
            totalBytes = totalBytes,
            outputLines = 0,
            outputBytes = 0,
            firstLineExceedsLimit = true,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    val collected = ArrayList<String>(minOf(lines.size, maxLines))
    var collectedBytes = 0
    var truncatedBy = TruncatedBy.LINES

    for (index in lines.indices) {
        if (index >= maxLines) break
        val line = lines[index]
        val addedBytes = line.utf8ByteLength() + if (index > 0) 1 else 0
        if (collectedBytes + addedBytes > maxBytes) {
            truncatedBy = TruncatedBy.BYTES
            break
        }
        collected.add(line)
        collectedBytes += addedBytes
    }

    val outputContent = collected.joinToString("\n")
    return TruncationResult(
        content = outputContent,
        truncated = true,
        truncatedBy = if (collected.size == totalLines) TruncatedBy.BYTES else truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = collected.size,
        outputBytes = collectedBytes,
        firstLineExceedsLimit = false,
        maxLines = maxLines,
        maxBytes = maxBytes,
    )
}

/**
 * Truncates [content] from the tail without splitting lines unless the final line alone exceeds [maxBytes].
 */
fun truncateTail(
    content: String,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
): TruncationResult {
    require(maxLines > 0) { "maxLines must be positive" }
    require(maxBytes > 0) { "maxBytes must be positive" }

    val totalBytes = content.utf8ByteLength()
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
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    val lastLine = lines.last()
    if (lastLine.utf8ByteLength() > maxBytes) {
        val partialTail = truncateTrailingUtf8Bytes(lastLine, maxBytes)
        val partialBytes = partialTail.utf8ByteLength()
        return TruncationResult(
            content = partialTail,
            truncated = true,
            truncatedBy = TruncatedBy.BYTES,
            totalLines = totalLines,
            totalBytes = totalBytes,
            outputLines = if (partialTail.isEmpty()) 0 else 1,
            outputBytes = partialBytes,
            lastLinePartial = true,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    val reversed = ArrayList<String>(minOf(lines.size, maxLines))
    var collectedBytes = 0
    var truncatedBy = TruncatedBy.LINES

    for (index in lines.indices.reversed()) {
        if (reversed.size >= maxLines) break
        val line = lines[index]
        val addedBytes = line.utf8ByteLength() + if (reversed.isNotEmpty()) 1 else 0
        if (collectedBytes + addedBytes > maxBytes) {
            truncatedBy = TruncatedBy.BYTES
            break
        }
        reversed.add(line)
        collectedBytes += addedBytes
    }

    val outputContent = reversed.asReversed().joinToString("\n")
    return TruncationResult(
        content = outputContent,
        truncated = true,
        truncatedBy = if (reversed.size == totalLines) TruncatedBy.BYTES else truncatedBy,
        totalLines = totalLines,
        totalBytes = totalBytes,
        outputLines = reversed.size,
        outputBytes = collectedBytes,
        lastLinePartial = false,
        maxLines = maxLines,
        maxBytes = maxBytes,
    )
}

internal fun truncateTrailingUtf8Bytes(text: String, maxBytes: Int): String {
    if (maxBytes <= 0 || text.isEmpty()) return ""
    val bytes = text.encodeToByteArray()
    if (bytes.size <= maxBytes) return text
    var start = bytes.size - maxBytes
    // Advance past UTF-8 continuation bytes (10xxxxxx) to land on a valid codepoint boundary.
    while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
        start++
    }
    if (start >= bytes.size) return ""
    return bytes.decodeToString(startIndex = start, endIndex = bytes.size)
}

private fun splitLinesForCounting(content: String): List<String> {
    if (content.isEmpty()) return emptyList()
    val lines = content.split("\n").toMutableList()
    if (content.endsWith("\n")) {
        lines.removeAt(lines.lastIndex)
    }
    return lines
}

internal fun String.utf8ByteLength(): Int = encodeToByteArray().size
