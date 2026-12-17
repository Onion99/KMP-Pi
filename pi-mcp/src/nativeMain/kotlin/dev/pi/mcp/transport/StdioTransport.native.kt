package dev.pi.mcp.transport

public actual fun createStdioTransport(options: StdioTransportOptions): McpTransport =
    createNativeStdioTransport(options)

internal expect fun createNativeStdioTransport(options: StdioTransportOptions): McpTransport

/**
 * Streaming UTF-8 decoder that carries incomplete trailing multi-byte sequences across pipe read
 * boundaries so split CJK / emoji characters are never corrupted into U+FFFD.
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

        // Inspect at most the last 3 bytes for an incomplete UTF-8 sequence.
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

        // Walk back at most 3 bytes to locate the lead byte of the trailing sequence.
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
