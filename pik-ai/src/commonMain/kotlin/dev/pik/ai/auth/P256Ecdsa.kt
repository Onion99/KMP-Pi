@file:OptIn(ExperimentalUnsignedTypes::class)

package dev.pik.ai.auth

import dev.pik.ai.util.sha256PureKotlin
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Pure Kotlin Multiplatform NIST P-256 (`secp256r1`) ECDSA implementation with RFC 6979
 * deterministic SHA-256 signing and IEEE P1363 raw 64-byte (`R || S`) encoding.
 *
 * Used directly on Kotlin/Native targets (`ios*`, `macosArm64`, `linuxX64`, `mingwX64`) and
 * cross-verified against JCA on JVM and WebCrypto on JS.
 */
internal object PureP256Ecdsa {
    private const val LIMBS = 8
    private const val MASK32 = 0xFFFFFFFFuL

    // NIST FIPS 186-4 / SEC 2 secp256r1 domain parameters (little-endian 32-bit limbs).
    private val P = fromHex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF")
    private val B = fromHex("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B")
    private val N = fromHex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551")
    private val GX = fromHex("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296")
    private val GY = fromHex("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5")
    private val P_MINUS_2 = fromHex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFD")
    private val N_MINUS_2 = fromHex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC63254F")
    private val ONE = u256Of(1uL)

    private val FP = MontField(P, P_MINUS_2)
    private val FN = MontField(N, N_MINUS_2)

    private val G_JAC = JacobianPoint(FP.toMont(GX), FP.toMont(GY), FP.oneMont)
    private val INFINITY = JacobianPoint(ULongArray(LIMBS), ULongArray(LIMBS), ULongArray(LIMBS))

    private class MontField(
        val mod: ULongArray,
        private val invExp: ULongArray,
    ) {
        val n0Inv: ULong
        val oneMont: ULongArray
        val r2: ULongArray

        init {
            val m0 = mod[0]
            var inv = 1uL
            repeat(5) {
                inv = (inv * (2uL - m0 * inv)) and MASK32
            }
            n0Inv = (0uL - inv) and MASK32
            // Since 2^255 < mod < 2^256 for both P and N, R mod m = 2^256 - mod.
            val r1 = subFromPower256(mod)
            oneMont = r1
            var acc = r1.copyOf()
            repeat(256) {
                acc = add(acc, acc)
            }
            r2 = acc
        }

        fun toMont(a: ULongArray): ULongArray = mul(a, r2)

        fun fromMont(a: ULongArray): ULongArray = mul(a, ONE)

        fun add(a: ULongArray, b: ULongArray): ULongArray {
            val out = ULongArray(LIMBS)
            var carry = 0uL
            for (i in 0 until LIMBS) {
                val sum = a[i] + b[i] + carry
                out[i] = sum and MASK32
                carry = sum shr 32
            }
            if (carry != 0uL || gte(out, mod)) {
                subInPlace(out, mod)
            }
            return out
        }

        fun sub(a: ULongArray, b: ULongArray): ULongArray {
            val out = ULongArray(LIMBS)
            var borrow = 0uL
            for (i in 0 until LIMBS) {
                val ai = a[i]
                val bi = b[i] + borrow
                if (ai >= bi) {
                    out[i] = ai - bi
                    borrow = 0uL
                } else {
                    out[i] = ((1uL shl 32) + ai) - bi
                    borrow = 1uL
                }
            }
            if (borrow != 0uL) {
                addInPlace(out, mod)
            }
            return out
        }

        fun mul(a: ULongArray, b: ULongArray): ULongArray {
            val t = ULongArray(LIMBS + 2)
            for (i in 0 until LIMBS) {
                var c = 0uL
                val bi = b[i]
                for (j in 0 until LIMBS) {
                    val prod = t[j] + a[j] * bi + c
                    t[j] = prod and MASK32
                    c = prod shr 32
                }
                val s1 = t[LIMBS] + c
                t[LIMBS] = s1 and MASK32
                t[LIMBS + 1] = s1 shr 32

                val m = (t[0] * n0Inv) and MASK32
                var c2 = (t[0] + m * mod[0]) shr 32
                for (j in 1 until LIMBS) {
                    val prod = t[j] + m * mod[j] + c2
                    t[j - 1] = prod and MASK32
                    c2 = prod shr 32
                }
                val s2 = t[LIMBS] + c2
                t[LIMBS - 1] = s2 and MASK32
                t[LIMBS] = t[LIMBS + 1] + (s2 shr 32)
                t[LIMBS + 1] = 0uL
            }
            val out = ULongArray(LIMBS) { t[it] }
            if (t[LIMBS] != 0uL || gte(out, mod)) {
                subInPlace(out, mod)
            }
            return out
        }

        fun sqr(a: ULongArray): ULongArray = mul(a, a)

        fun inv(aMont: ULongArray): ULongArray {
            var res = oneMont.copyOf()
            var base = aMont.copyOf()
            for (i in 0 until LIMBS) {
                var word = invExp[i]
                repeat(32) {
                    if ((word and 1uL) != 0uL) {
                        res = mul(res, base)
                    }
                    base = sqr(base)
                    word = word shr 1
                }
            }
            return res
        }

        fun reduce(a: ULongArray): ULongArray {
            val out = a.copyOf()
            while (gte(out, mod)) {
                subInPlace(out, mod)
            }
            return out
        }
    }

    private class JacobianPoint(
        val x: ULongArray,
        val y: ULongArray,
        val z: ULongArray,
    ) {
        val isInfinity: Boolean get() = isZero(z)
    }

    private fun pointDouble(p: JacobianPoint): JacobianPoint {
        if (p.isInfinity || isZero(p.y)) return INFINITY
        // dbl-2001-b for a = -3 in Montgomery form
        val delta = FP.sqr(p.z)
        val gamma = FP.sqr(p.y)
        val beta = FP.mul(p.x, gamma)
        val xMinusD = FP.sub(p.x, delta)
        val xPlusD = FP.add(p.x, delta)
        val prod = FP.mul(xMinusD, xPlusD)
        val alpha = FP.add(FP.add(prod, prod), prod) // 3 * (X - Z^2) * (X + Z^2)

        val beta2 = FP.add(beta, beta)
        val beta4 = FP.add(beta2, beta2)
        val beta8 = FP.add(beta4, beta4)
        val x3 = FP.sub(FP.sqr(alpha), beta8)

        val yPlusZ = FP.add(p.y, p.z)
        val z3 = FP.sub(FP.sub(FP.sqr(yPlusZ), gamma), delta)

        val gamma2 = FP.sqr(gamma)
        val g2 = FP.add(gamma2, gamma2)
        val g4 = FP.add(g2, g2)
        val g8 = FP.add(g4, g4)
        val y3 = FP.sub(FP.mul(alpha, FP.sub(beta4, x3)), g8)
        return JacobianPoint(x3, y3, z3)
    }

    private fun pointAdd(p: JacobianPoint, q: JacobianPoint): JacobianPoint {
        if (p.isInfinity) return q
        if (q.isInfinity) return p
        val z1z1 = FP.sqr(p.z)
        val z2z2 = FP.sqr(q.z)
        val u1 = FP.mul(p.x, z2z2)
        val u2 = FP.mul(q.x, z1z1)
        val s1 = FP.mul(FP.mul(p.y, q.z), z2z2)
        val s2 = FP.mul(FP.mul(q.y, p.z), z1z1)
        val h = FP.sub(u2, u1)
        val r = FP.sub(s2, s1)
        if (isZero(h)) {
            return if (isZero(r)) pointDouble(p) else INFINITY
        }
        val hh = FP.sqr(h)
        val hhh = FP.mul(h, hh)
        val v = FP.mul(u1, hh)
        val v2 = FP.add(v, v)
        val x3 = FP.sub(FP.sub(FP.sqr(r), hhh), v2)
        val y3 = FP.sub(FP.mul(r, FP.sub(v, x3)), FP.mul(s1, hhh))
        val z3 = FP.mul(FP.mul(p.z, q.z), h)
        return JacobianPoint(x3, y3, z3)
    }

    private fun scalarMul(scalar: ULongArray, base: JacobianPoint): JacobianPoint {
        var r0 = INFINITY
        var r1 = base
        for (i in LIMBS - 1 downTo 0) {
            val word = scalar[i]
            for (bit in 31 downTo 0) {
                if (((word shr bit) and 1uL) == 0uL) {
                    r1 = pointAdd(r0, r1)
                    r0 = pointDouble(r0)
                } else {
                    r0 = pointAdd(r0, r1)
                    r1 = pointDouble(r1)
                }
            }
        }
        return r0
    }

    private fun toAffine(p: JacobianPoint): Pair<ULongArray, ULongArray>? {
        if (p.isInfinity) return null
        val zInv = FP.inv(p.z)
        val zInv2 = FP.sqr(zInv)
        val zInv3 = FP.mul(zInv2, zInv)
        val x = FP.fromMont(FP.mul(p.x, zInv2))
        val y = FP.fromMont(FP.mul(p.y, zInv3))
        return x to y
    }

    public fun generateKeyPair(randomBytesProvider: (Int) -> ByteArray = ::secureRandomBytes): EcPrivateJwk {
        while (true) {
            val rawD = randomBytesProvider(32)
            require(rawD.size == 32) { "Expected 32 random bytes for P-256 private scalar" }
            val d = fromBigEndianBytes(rawD)
            if (!isZero(d) && !gte(d, N)) {
                val (x, y) = toAffine(scalarMul(d, G_JAC))
                    ?: continue
                return EcPrivateJwk(
                    kty = "EC",
                    crv = "P-256",
                    x = base64UrlNoPadding(toBigEndianBytes(x)),
                    y = base64UrlNoPadding(toBigEndianBytes(y)),
                    d = base64UrlNoPadding(toBigEndianBytes(d)),
                )
            }
        }
    }

    public fun derivePublicKey(privateKeyBytes32: ByteArray): Pair<ByteArray, ByteArray> {
        require(privateKeyBytes32.size == 32) { "P-256 private scalar must be 32 bytes" }
        val d = fromBigEndianBytes(privateKeyBytes32)
        require(!isZero(d) && !gte(d, N)) { "P-256 private scalar out of range [1, n-1]" }
        val (x, y) = toAffine(scalarMul(d, G_JAC))
            ?: throw IllegalStateException("Derived point at infinity")
        return toBigEndianBytes(x) to toBigEndianBytes(y)
    }

    /**
     * Signs [data] with ECDSA-SHA256 using RFC 6979 deterministic nonce generation.
     * Returns the 64-byte raw IEEE P1363 signature (`R || S`).
     */
    public fun signRaw(key: EcPrivateJwk, data: ByteArray): ByteArray {
        require(key.kty == "EC" && key.crv == "P-256") {
            "Unsupported DPoP JWK key type: kty=${key.kty}, crv=${key.crv}"
        }
        val dBytes = decodeBase64UrlFixed(key.d, 32)
        return signRawWithPrivateBytes(dBytes, data)
    }

    public fun signRawWithPrivateBytes(privateKeyBytes32: ByteArray, data: ByteArray): ByteArray {
        require(privateKeyBytes32.size == 32) { "P-256 private scalar must be 32 bytes" }
        val d = fromBigEndianBytes(privateKeyBytes32)
        require(!isZero(d) && !gte(d, N)) { "Invalid P-256 private key scalar" }

        val h1 = sha256PureKotlin(data)
        val z = FN.reduce(fromBigEndianBytes(h1))
        val zOctets = toBigEndianBytes(z)
        val xOctets = toBigEndianBytes(d)

        // RFC 6979 Section 3.2 (SHA-256, qlen = hlen = 256)
        var v = ByteArray(32) { 0x01 }
        var k = ByteArray(32) { 0x00 }
        k = hmacSha256(k, concat(v, byteArrayOf(0x00), xOctets, zOctets))
        v = hmacSha256(k, v)
        k = hmacSha256(k, concat(v, byteArrayOf(0x01), xOctets, zOctets))
        v = hmacSha256(k, v)

        val dMont = FN.toMont(d)
        val zMont = FN.toMont(z)

        while (true) {
            v = hmacSha256(k, v)
            val candidate = fromBigEndianBytes(v)
            if (!isZero(candidate) && !gte(candidate, N)) {
                val affine = toAffine(scalarMul(candidate, G_JAC))
                if (affine != null) {
                    val r = FN.reduce(affine.first)
                    if (!isZero(r)) {
                        val rMont = FN.toMont(r)
                        val kInvMont = FN.inv(FN.toMont(candidate))
                        val sMont = FN.mul(kInvMont, FN.add(zMont, FN.mul(rMont, dMont)))
                        val s = FN.fromMont(sMont)
                        if (!isZero(s)) {
                            val out = ByteArray(64)
                            toBigEndianBytes(r).copyInto(out, 0)
                            toBigEndianBytes(s).copyInto(out, 32)
                            return out
                        }
                    }
                }
            }
            k = hmacSha256(k, concat(v, byteArrayOf(0x00)))
            v = hmacSha256(k, v)
        }
    }

    /** Verifies a 64-byte raw IEEE P1363 ECDSA-SHA256 signature against [key]'s public coordinates. */
    public fun verifyRaw(key: EcPrivateJwk, data: ByteArray, rawSignature64: ByteArray): Boolean {
        if (key.kty != "EC" || key.crv != "P-256" || rawSignature64.size != 64) return false
        val qx = runCatching { fromBigEndianBytes(decodeBase64UrlFixed(key.x, 32)) }.getOrNull() ?: return false
        val qy = runCatching { fromBigEndianBytes(decodeBase64UrlFixed(key.y, 32)) }.getOrNull() ?: return false
        if (gte(qx, P) || gte(qy, P)) return false
        // Check point lies on y^2 = x^3 - 3x + b (mod p)
        val qxM = FP.toMont(qx)
        val qyM = FP.toMont(qy)
        val lhs = FP.sqr(qyM)
        val x3 = FP.mul(FP.sqr(qxM), qxM)
        val threeX = FP.add(FP.add(qxM, qxM), qxM)
        val rhs = FP.add(FP.sub(x3, threeX), FP.toMont(B))
        if (!lhs.contentEquals(rhs)) return false

        val r = fromBigEndianBytes(rawSignature64.copyOfRange(0, 32))
        val s = fromBigEndianBytes(rawSignature64.copyOfRange(32, 64))
        if (isZero(r) || gte(r, N) || isZero(s) || gte(s, N)) return false

        val z = FN.reduce(fromBigEndianBytes(sha256PureKotlin(data)))
        val wMont = FN.inv(FN.toMont(s))
        val u1 = FN.fromMont(FN.mul(FN.toMont(z), wMont))
        val u2 = FN.fromMont(FN.mul(FN.toMont(r), wMont))

        val qJac = JacobianPoint(qxM, qyM, FP.oneMont)
        val sum = pointAdd(scalarMul(u1, G_JAC), scalarMul(u2, qJac))
        val affine = toAffine(sum) ?: return false
        val rx = FN.reduce(affine.first)
        return rx.contentEquals(r)
    }

    private fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val blockKey = ByteArray(64)
        val effectiveKey = if (key.size > 64) sha256PureKotlin(key) else key
        effectiveKey.copyInto(blockKey)
        val oPad = ByteArray(64) { i -> (blockKey[i].toInt() xor 0x5c).toByte() }
        val iPad = ByteArray(64) { i -> (blockKey[i].toInt() xor 0x36).toByte() }
        val inner = sha256PureKotlin(concat(iPad, message))
        return sha256PureKotlin(concat(oPad, inner))
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        var total = 0
        for (a in arrays) total += a.size
        val out = ByteArray(total)
        var pos = 0
        for (a in arrays) {
            a.copyInto(out, pos)
            pos += a.size
        }
        return out
    }

    private fun u256Of(low: ULong): ULongArray = ULongArray(LIMBS).apply { this[0] = low and MASK32 }

    private fun isZero(a: ULongArray): Boolean {
        for (i in 0 until LIMBS) if (a[i] != 0uL) return false
        return true
    }

    private fun gte(a: ULongArray, b: ULongArray): Boolean {
        for (i in LIMBS - 1 downTo 0) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return true
    }

    private fun addInPlace(a: ULongArray, b: ULongArray) {
        var carry = 0uL
        for (i in 0 until LIMBS) {
            val sum = a[i] + b[i] + carry
            a[i] = sum and MASK32
            carry = sum shr 32
        }
    }

    private fun subInPlace(a: ULongArray, b: ULongArray) {
        var borrow = 0uL
        for (i in 0 until LIMBS) {
            val ai = a[i]
            val bi = b[i] + borrow
            if (ai >= bi) {
                a[i] = ai - bi
                borrow = 0uL
            } else {
                a[i] = ((1uL shl 32) + ai) - bi
                borrow = 1uL
            }
        }
    }

    private fun subFromPower256(m: ULongArray): ULongArray {
        val out = ULongArray(LIMBS)
        var borrow = 0uL
        for (i in 0 until LIMBS) {
            val bi = m[i] + borrow
            if (bi == 0uL) {
                out[i] = 0uL
                borrow = 0uL
            } else {
                out[i] = ((1uL shl 32) - bi) and MASK32
                borrow = 1uL
            }
        }
        return out
    }

    private fun fromHex(hex: String): ULongArray {
        require(hex.length == 64) { "Expected 64 hex chars" }
        val bytes = ByteArray(32) { i ->
            ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
        }
        return fromBigEndianBytes(bytes)
    }

    private fun fromBigEndianBytes(bytes: ByteArray): ULongArray {
        require(bytes.size == 32) { "Expected 32 bytes" }
        val out = ULongArray(LIMBS)
        for (i in 0 until LIMBS) {
            val off = (LIMBS - 1 - i) * 4
            out[i] = ((bytes[off].toULong() and 0xFFuL) shl 24) or
                ((bytes[off + 1].toULong() and 0xFFuL) shl 16) or
                ((bytes[off + 2].toULong() and 0xFFuL) shl 8) or
                (bytes[off + 3].toULong() and 0xFFuL)
        }
        return out
    }

    private fun toBigEndianBytes(a: ULongArray): ByteArray {
        val out = ByteArray(32)
        for (i in 0 until LIMBS) {
            val v = a[i]
            val off = (LIMBS - 1 - i) * 4
            out[off] = ((v shr 24) and 0xFFuL).toByte()
            out[off + 1] = ((v shr 16) and 0xFFuL).toByte()
            out[off + 2] = ((v shr 8) and 0xFFuL).toByte()
            out[off + 3] = (v and 0xFFuL).toByte()
        }
        return out
    }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeBase64UrlBytes(encoded: String): ByteArray {
    val rem = encoded.length % 4
    val padded = if (rem == 0) encoded else encoded + "=".repeat(4 - rem)
    return Base64.UrlSafe.decode(padded)
}

internal fun decodeBase64UrlFixed(encoded: String, size: Int): ByteArray {
    val raw = decodeBase64UrlBytes(encoded)
    require(raw.size == size) { "Expected $size decoded bytes, got ${raw.size}" }
    return raw
}

/**
 * Converts an ASN.1 DER-encoded ECDSA signature (`SEQUENCE { INTEGER r, INTEGER s }`)
 * into a 64-byte raw IEEE P1363 (`R || S`) signature for NIST P-256 (ES256).
 */
internal fun ecdsaDerToRaw64(der: ByteArray): ByteArray {
    var pos = 0
    require(der.size >= 8 && der[pos++] == 0x30.toByte()) { "Invalid ECDSA DER signature: missing SEQUENCE tag" }
    val seqLen = readDerLength(der, pos).also { pos = it.second }.first
    require(pos + seqLen == der.size) { "Invalid ECDSA DER signature: sequence length mismatch" }

    require(pos < der.size && der[pos++] == 0x02.toByte()) { "Invalid ECDSA DER signature: missing R INTEGER tag" }
    val (rLen, rStart) = readDerLength(der, pos)
    pos = rStart + rLen
    require(rLen > 0 && pos <= der.size) { "Invalid ECDSA DER signature: invalid R length" }

    require(pos < der.size && der[pos++] == 0x02.toByte()) { "Invalid ECDSA DER signature: missing S INTEGER tag" }
    val (sLen, sStart) = readDerLength(der, pos)
    pos = sStart + sLen
    require(sLen > 0 && pos == der.size) { "Invalid ECDSA DER signature: invalid S length" }

    val out = ByteArray(64)
    copyDerIntegerToFixed(der, rStart, rLen, out, 0, 32)
    copyDerIntegerToFixed(der, sStart, sLen, out, 32, 32)
    return out
}

/**
 * Converts a 64-byte raw IEEE P1363 (`R || S`) P-256 signature into ASN.1 DER format.
 */
internal fun ecdsaRaw64ToDer(raw64: ByteArray): ByteArray {
    require(raw64.size == 64) { "Expected 64-byte raw P-256 signature" }
    val rEnc = encodeDerPositiveInteger(raw64, 0, 32)
    val sEnc = encodeDerPositiveInteger(raw64, 32, 32)
    val contentLen = rEnc.size + sEnc.size
    val out = ByteArray(2 + contentLen)
    out[0] = 0x30
    out[1] = contentLen.toByte()
    rEnc.copyInto(out, 2)
    sEnc.copyInto(out, 2 + rEnc.size)
    return out
}

private fun readDerLength(buf: ByteArray, offset: Int): Pair<Int, Int> {
    require(offset < buf.size) { "Truncated DER length" }
    val first = buf[offset].toInt() and 0xFF
    if (first < 0x80) return first to (offset + 1)
    val numBytes = first and 0x7F
    require(numBytes in 1..2 && offset + 1 + numBytes <= buf.size) { "Unsupported DER length encoding" }
    var len = 0
    for (i in 0 until numBytes) {
        len = (len shl 8) or (buf[offset + 1 + i].toInt() and 0xFF)
    }
    return len to (offset + 1 + numBytes)
}

private fun copyDerIntegerToFixed(src: ByteArray, offset: Int, len: Int, dst: ByteArray, dstOffset: Int, fixedLen: Int) {
    var start = offset
    var remaining = len
    while (remaining > 1 && src[start] == 0.toByte()) {
        start++
        remaining--
    }
    require(remaining <= fixedLen) { "DER integer exceeds $fixedLen bytes (got $remaining)" }
    val pad = fixedLen - remaining
    src.copyInto(dst, dstOffset + pad, start, start + remaining)
}

private fun encodeDerPositiveInteger(src: ByteArray, offset: Int, len: Int): ByteArray {
    var start = offset
    var remaining = len
    while (remaining > 1 && src[start] == 0.toByte()) {
        start++
        remaining--
    }
    val needZeroPad = (src[start].toInt() and 0x80) != 0
    val payloadLen = remaining + if (needZeroPad) 1 else 0
    val out = ByteArray(2 + payloadLen)
    out[0] = 0x02
    out[1] = payloadLen.toByte()
    val copyStart = if (needZeroPad) {
        out[2] = 0
        3
    } else {
        2
    }
    src.copyInto(out, copyStart, start, start + remaining)
    return out
}
