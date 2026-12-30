package dev.pik.ai.util

import kotlin.random.Random

/**
 * Generates a time-ordered RFC 9562 UUIDv7 string using pure Kotlin Multiplatform primitives.
 */
public fun uuidv7(timestampMs: Long = currentTimeMillis()): String {
    val bytes = ByteArray(16)
    bytes[0] = ((timestampMs ushr 40) and 0xFF).toByte()
    bytes[1] = ((timestampMs ushr 32) and 0xFF).toByte()
    bytes[2] = ((timestampMs ushr 24) and 0xFF).toByte()
    bytes[3] = ((timestampMs ushr 16) and 0xFF).toByte()
    bytes[4] = ((timestampMs ushr 8) and 0xFF).toByte()
    bytes[5] = (timestampMs and 0xFF).toByte()

    val rand = Random.Default.nextBytes(10)
    rand.copyInto(bytes, destinationOffset = 6)

    // Version 7 (0111xxxx)
    bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
    // Variant 10xxxxxx
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()

    return buildString(36) {
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) append('-')
            val v = bytes[i].toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }
}

public fun shortHexId(bytesLength: Int = 4): String {
    val bytes = Random.Default.nextBytes(bytesLength)
    return buildString(bytesLength * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }
}

private const val HEX_CHARS: String = "0123456789abcdef"
