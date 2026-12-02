package pi.tools

internal class Utf8ChunkDecoder(
    private val throwOnInvalidSequence: Boolean = true,
) {
    private val carry = ByteArray(4)
    private var carryLength = 0

    fun decode(chunk: ByteArray): String {
        val combined = if (carryLength == 0) {
            chunk
        } else {
            ByteArray(carryLength + chunk.size).also { merged ->
                carry.copyInto(merged, 0, 0, carryLength)
                chunk.copyInto(merged, carryLength)
            }
        }
        val tailLength = incompleteUtf8TailLength(combined)
        val decodeEnd = combined.size - tailLength
        carryLength = tailLength
        if (tailLength > 0) {
            combined.copyInto(carry, 0, decodeEnd, combined.size)
        }
        if (decodeEnd == 0) return ""
        return combined.decodeToString(0, decodeEnd, throwOnInvalidSequence = throwOnInvalidSequence)
    }

    fun finish(): String {
        if (carryLength == 0) return ""
        val remaining = carryLength
        carryLength = 0
        return carry.decodeToString(0, remaining, throwOnInvalidSequence = throwOnInvalidSequence)
    }

    private fun incompleteUtf8TailLength(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        val last = bytes[bytes.lastIndex].toInt() and 0xFF
        if ((last and 0x80) == 0) return 0

        var leadIndex = bytes.lastIndex
        var continuationCount = 0
        while (leadIndex >= 0 && continuationCount < 3 && (bytes[leadIndex].toInt() and 0xC0) == 0x80) {
            leadIndex--
            continuationCount++
        }
        if (leadIndex < 0) return 0

        val lead = bytes[leadIndex].toInt() and 0xFF
        val expectedLength = when {
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> 1
        }
        val available = bytes.size - leadIndex
        return if (expectedLength > 1 && available < expectedLength) available else 0
    }
}
