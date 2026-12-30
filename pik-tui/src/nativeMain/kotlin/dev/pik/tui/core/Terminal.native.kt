package dev.pik.tui.core

internal expect fun createNativeTuiLock(): TuiLock

internal expect fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    createNativeSystemTerminal(columns = columns, rows = rows)

internal actual fun createTuiLock(): TuiLock = createNativeTuiLock()

/**
 * Stateful UTF-8 chunk decoder that carries trailing incomplete 1..3-byte multi-byte sequences
 * across fixed-size native `read()` / `ReadFile()` chunks so CJK and emoji never corrupt into U+FFFD.
 */
internal class NativeUtf8ChunkDecoder {
    private val carry = ByteArray(4)
    private var carryLen = 0

    fun decode(buf: ByteArray, length: Int): String {
        if (length <= 0) return ""
        val combined: ByteArray
        val totalLen: Int
        if (carryLen == 0) {
            combined = buf
            totalLen = length
        } else {
            totalLen = carryLen + length
            combined = ByteArray(totalLen)
            carry.copyInto(combined, 0, 0, carryLen)
            buf.copyInto(combined, carryLen, 0, length)
            carryLen = 0
        }

        // Check up to the last 3 bytes for an incomplete trailing UTF-8 multi-byte sequence
        var completeLen = totalLen
        val checkLimit = minOf(3, totalLen)
        var back = 1
        while (back <= checkLimit) {
            val b = combined[totalLen - back].toInt() and 0xFF
            if (b < 0x80) break // ASCII terminates cleanly
            if ((b and 0xC0) == 0xC0) {
                // Lead byte found at index (totalLen - back)
                val expectedLen = when {
                    (b and 0xE0) == 0xC0 -> 2
                    (b and 0xF0) == 0xE0 -> 3
                    (b and 0xF8) == 0xF0 -> 4
                    else -> 1
                }
                if (back < expectedLen) {
                    completeLen = totalLen - back
                    carryLen = back
                    combined.copyInto(carry, 0, completeLen, totalLen)
                }
                break
            }
            back++
        }
        return if (completeLen == 0) "" else combined.decodeToString(0, completeLen)
    }

    fun flush(): String {
        if (carryLen == 0) return ""
        val n = carryLen
        carryLen = 0
        return carry.decodeToString(0, n)
    }
}
