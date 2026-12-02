package pi.tools

/**
 * Keeps a bounded rolling UTF-8 tail of streaming process output while tracking
 * total line and byte counts and normalizing CRLF line endings across chunk boundaries.
 */
internal class RollingOutputBuffer(
    private val maxBufferedBytes: Int,
) {
    init {
        require(maxBufferedBytes > 0) { "maxBufferedBytes must be positive" }
    }

    private data class Chunk(val text: String, val byteCount: Int)

    private val chunks = ArrayDeque<Chunk>()
    private var bufferedBytes = 0
    private var totalBytesLong = 0L
    private var newlineCount = 0
    private var sawAnyChar = false
    private var endedWithNewline = false
    private var pendingCr = false
    private var droppedPrefix = false

    fun append(rawText: String): String {
        val normalized = normalizeChunk(rawText)
        if (normalized.isEmpty()) return ""
        appendNormalized(normalized)
        return normalized
    }

    fun currentText(): String = buildText()

    fun finish(): Snapshot {
        if (pendingCr) {
            pendingCr = false
            appendNormalized("\r")
        }
        val totalLines = when {
            !sawAnyChar -> 0
            endedWithNewline -> newlineCount
            else -> newlineCount + 1
        }
        return Snapshot(
            text = buildText(),
            totalLines = totalLines,
            totalBytes = totalBytesLong,
            captureTruncated = droppedPrefix,
        )
    }

    private fun normalizeChunk(rawText: String): String {
        if (rawText.isEmpty()) return ""
        val sb = StringBuilder(rawText.length + if (pendingCr) 1 else 0)
        var index = 0
        if (pendingCr) {
            pendingCr = false
            if (rawText[0] == '\n') {
                sb.append('\n')
                index = 1
            } else {
                sb.append('\r')
            }
        }
        while (index < rawText.length) {
            val ch = rawText[index]
            if (ch == '\r') {
                if (index + 1 < rawText.length) {
                    if (rawText[index + 1] == '\n') {
                        sb.append('\n')
                        index += 2
                    } else {
                        sb.append('\r')
                        index++
                    }
                } else {
                    pendingCr = true
                    index++
                }
            } else {
                sb.append(ch)
                index++
            }
        }
        return sb.toString()
    }

    private fun appendNormalized(text: String) {
        sawAnyChar = true
        endedWithNewline = text.endsWith('\n')
        for (ch in text) {
            if (ch == '\n') newlineCount++
        }

        val chunkBytes = text.utf8ByteLength()
        totalBytesLong += chunkBytes.toLong()

        if (chunkBytes > maxBufferedBytes) {
            chunks.clear()
            bufferedBytes = 0
            droppedPrefix = true
            val tail = truncateTrailingUtf8Bytes(text, maxBufferedBytes)
            if (tail.isNotEmpty()) {
                val tailBytes = tail.utf8ByteLength()
                chunks.addLast(Chunk(tail, tailBytes))
                bufferedBytes = tailBytes
            }
            return
        }

        chunks.addLast(Chunk(text, chunkBytes))
        bufferedBytes += chunkBytes
        while (bufferedBytes > maxBufferedBytes && chunks.isNotEmpty()) {
            val removed = chunks.removeFirst()
            bufferedBytes -= removed.byteCount
            droppedPrefix = true
        }
    }

    private fun buildText(): String {
        if (chunks.isEmpty()) return ""
        val totalChars = chunks.sumOf { it.text.length }
        val sb = StringBuilder(totalChars)
        for (chunk in chunks) {
            sb.append(chunk.text)
        }
        return sb.toString()
    }

    data class Snapshot(
        val text: String,
        val totalLines: Int,
        val totalBytes: Long,
        val captureTruncated: Boolean,
    )
}
