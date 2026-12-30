package dev.pik.ai

import dev.pik.ai.auth.generatePkce
import dev.pik.ai.auth.secureRandomBytes
import dev.pik.ai.auth.sha256
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.formatIsoUtc
import dev.pik.ai.util.formatIsoUtcCommon
import dev.pik.ai.util.sha256PureKotlin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformPrimitivesTest {
    private fun ByteArray.toHex(): String = joinToString("") { b ->
        val v = b.toInt() and 0xFF
        "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0F]}"
    }

    @Test
    fun sha256MatchesFipsVectors() {
        val vectors = listOf(
            "" to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "abc" to "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq" to
                "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
        )
        for ((input, expected) in vectors) {
            val bytes = input.encodeToByteArray()
            assertEquals(expected, sha256PureKotlin(bytes).toHex(), "pure kotlin sha256 for '$input'")
            assertEquals(expected, sha256(bytes).toHex(), "platform sha256 for '$input'")
        }
    }

    @Test
    fun formatIsoUtcMatchesKnownTimestamps() {
        assertEquals("1970-01-01T00:00:00.000Z", formatIsoUtcCommon(0L))
        assertEquals("2026-12-16T03:00:00.123Z", formatIsoUtcCommon(1797390000123L))
        assertEquals("2000-02-29T23:59:59.999Z", formatIsoUtcCommon(951868799999L))
        val platformIso = formatIsoUtc(1797390000123L)
        assertTrue(platformIso.startsWith("2026-12-16T03:00:00.123Z"), "got $platformIso")
    }

    @Test
    fun clockAndSecureRandomWorkAcrossPlatforms() {
        assertTrue(currentTimeMillis() > 1_700_000_000_000L)
        val a = secureRandomBytes(32)
        val b = secureRandomBytes(32)
        assertEquals(32, a.size)
        assertEquals(32, b.size)
        assertTrue(!a.contentEquals(b), "Two 32-byte CSPRNG outputs should differ")
        val pkce = generatePkce()
        assertTrue(pkce.verifier.length >= 43)
        assertTrue(pkce.challenge.length >= 43)
    }
}
