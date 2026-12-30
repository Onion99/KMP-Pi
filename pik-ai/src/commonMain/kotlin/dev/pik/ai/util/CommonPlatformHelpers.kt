package dev.pik.ai.util

private val SHA256_K: IntArray = intArrayOf(
    0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
    -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
    -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
    -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
)

/**
 * Pure Kotlin Multiplatform FIPS 180-4 SHA-256 implementation for targets without
 * a synchronous built-in SHA-256 API (Native, JS, and cross-platform verification).
 */
public fun sha256PureKotlin(bytes: ByteArray): ByteArray {
    val k = SHA256_K

    var h0 = 0x6a09e667
    var h1 = -0x4498517b
    var h2 = 0x3c6ef372
    var h3 = -0x5ab00ac6
    var h4 = 0x510e527f
    var h5 = -0x64fa9774
    var h6 = 0x1f83d9ab
    var h7 = 0x5be0cd19

    val bitLen = bytes.size.toLong() * 8L
    val paddedLen = ((bytes.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLen)
    bytes.copyInto(padded)
    padded[bytes.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
    }

    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLen) {
        for (i in 0 until 16) {
            val j = offset + i * 4
            w[i] = ((padded[j].toInt() and 0xFF) shl 24) or
                ((padded[j + 1].toInt() and 0xFF) shl 16) or
                ((padded[j + 2].toInt() and 0xFF) shl 8) or
                (padded[j + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = rotr(w[i - 15], 7) xor rotr(w[i - 15], 18) xor (w[i - 15] ushr 3)
            val s1 = rotr(w[i - 2], 17) xor rotr(w[i - 2], 19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        var f = h5
        var g = h6
        var h = h7

        for (i in 0 until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + k[i] + w[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }

        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
        h5 += f
        h6 += g
        h7 += h

        offset += 64
    }

    val out = ByteArray(32)
    val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
    for (i in 0 until 8) {
        val v = hs[i]
        out[i * 4] = ((v ushr 24) and 0xFF).toByte()
        out[i * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
        out[i * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
        out[i * 4 + 3] = (v and 0xFF).toByte()
    }
    return out
}

private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

/**
 * Pure Kotlin Multiplatform ISO-8601 UTC timestamp formatter (`YYYY-MM-DDTHH:MM:SS.SSSZ`).
 */
public fun formatIsoUtcCommon(epochMillis: Long): String {
    val totalSec = floorDivLong(epochMillis, 1000L)
    val millis = floorModLong(epochMillis, 1000L).toInt()
    val days = floorDivLong(totalSec, 86_400L)
    val secOfDay = floorModLong(totalSec, 86_400L).toInt()
    val hour = secOfDay / 3600
    val minute = (secOfDay % 3600) / 60
    val second = secOfDay % 60

    val z = days + 719_468L
    val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L
    var year = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val day = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
    val month = (mp + if (mp < 10L) 3L else -9L).toInt()
    if (month <= 2) year += 1L

    return buildString(24) {
        append(padZero(year, 4))
        append('-')
        append(padZero(month.toLong(), 2))
        append('-')
        append(padZero(day.toLong(), 2))
        append('T')
        append(padZero(hour.toLong(), 2))
        append(':')
        append(padZero(minute.toLong(), 2))
        append(':')
        append(padZero(second.toLong(), 2))
        append('.')
        append(padZero(millis.toLong(), 3))
        append('Z')
    }
}

private fun floorDivLong(a: Long, b: Long): Long {
    var q = a / b
    if ((a xor b) < 0L && q * b != a) q--
    return q
}

private fun floorModLong(a: Long, b: Long): Long = a - floorDivLong(a, b) * b

private fun padZero(value: Long, width: Int): String {
    val neg = value < 0L
    val s = (if (neg) -value else value).toString()
    val padded = if (s.length >= width) s else "0".repeat(width - s.length) + s
    return if (neg) "-$padded" else padded
}
