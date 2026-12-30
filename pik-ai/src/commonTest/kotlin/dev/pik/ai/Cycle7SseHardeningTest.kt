package dev.pik.ai

import dev.pik.ai.util.SseDecoder
import kotlin.test.Test
import kotlin.test.assertEquals

class Cycle7SseHardeningTest {

    @Test
    fun sseDecoderCustomUtf8MatchesStdlibDecodeToStringForValidAndMalformedBytes() {
        val validCases = listOf(
            "plain ascii 0123456789",
            "latin café résumé naïve — 2-byte UTF-8",
            "中文日本語한국어 — 3-byte CJK",
            "emoji 🚀🎉👩‍👩‍👧‍👦🇺🇸 — 4-byte surrogate pairs",
            "mixed Aé中🚀Z",
        )
        for (text in validCases) {
            val wire = "event: delta\ndata: $text\n\n".encodeToByteArray()
            for (chunkSize in listOf(1, 3, 7, 64)) {
                val dec = SseDecoder()
                val events = mutableListOf<String>()
                var pos = 0
                while (pos < wire.size) {
                    val end = minOf(wire.size, pos + chunkSize)
                    val slice = wire.copyOfRange(pos, end)
                    events += dec.push(slice, slice.size).map { it.data }
                    pos = end
                }
                events += dec.end().map { it.data }
                assertEquals(listOf(text), events, "Failed for chunkSize=$chunkSize text=$text")
            }
        }

        // Malformed UTF-8 byte sequences must follow Unicode/WHATWG maximal-subpart U+FFFD replacement
        // identically across JVM, Android, JS, and Native (avoiding JDK's divergent surrogate handling).
        val malformedPayloads = listOf(
            byteArrayOf(0x80.toByte()) to "\uFFFD", // isolated continuation
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()) to "\uFFFD\uFFFD", // overlong 2-byte
            byteArrayOf(0xC1.toByte(), 0xBF.toByte()) to "\uFFFD\uFFFD", // overlong 2-byte
            byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0xAF.toByte()) to "\uFFFD\uFFFD\uFFFD", // overlong 3-byte
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()) to "\uFFFD\uFFFD\uFFFD", // UTF-16 high surrogate U+D800
            byteArrayOf(0xF0.toByte(), 0x80.toByte(), 0x80.toByte(), 0xAF.toByte()) to "\uFFFD\uFFFD\uFFFD\uFFFD", // overlong 4-byte
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()) to "\uFFFD\uFFFD\uFFFD\uFFFD", // > U+10FFFF
            byteArrayOf(0xE4.toByte(), 0xB8.toByte()) to "\uFFFD", // truncated 3-byte CJK (valid 2-byte prefix)
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x9A.toByte()) to "\uFFFD", // truncated 4-byte emoji (valid 3-byte prefix)
            byteArrayOf('A'.code.toByte(), 0xFF.toByte(), 'B'.code.toByte()) to "A\uFFFDB", // invalid lead byte 0xFF
            byteArrayOf(0xE4.toByte(), 0xB8.toByte(), 'X'.code.toByte()) to "\uFFFDX", // broken 3-byte followed by ASCII
        )
        for ((idx, pair) in malformedPayloads.withIndex()) {
            val (raw, expected) = pair
            val prefix = "data: ".encodeToByteArray()
            val suffix = "\n\n".encodeToByteArray()
            val full = ByteArray(prefix.size + raw.size + suffix.size)
            prefix.copyInto(full, 0)
            raw.copyInto(full, prefix.size)
            suffix.copyInto(full, prefix.size + raw.size)

            val dec = SseDecoder()
            val out = dec.push(full, full.size) + dec.end()
            assertEquals(1, out.size, "Case $idx")
            assertEquals(expected, out.single().data, "Malformed UTF-8 mismatch for case $idx")
        }
    }

    @Test
    fun sseDecoderHandlesMultiDataLinesAndLargeLineBufferShrink() {
        val dec = SseDecoder()
        val hugePayload = "x".repeat(70_000) + "中文🚀"
        val wire = (
            "event: multi\ndata: line1\ndata: line2\ndata: line3\n\n" +
                "event: big\ndata: $hugePayload\n\n" +
                "event: after\ndata: small\n\n"
            ).encodeToByteArray()
        val out = dec.push(wire, wire.size) + dec.end()
        assertEquals(3, out.size)
        assertEquals("multi", out[0].event)
        assertEquals("line1\nline2\nline3", out[0].data)
        assertEquals(hugePayload, out[1].data)
        assertEquals("small", out[2].data)
    }

    @Test
    fun sseDecoderBoundaryCodePointsAndEventTooLargeRecovery() {
        // Exact RFC-3629 UTF-8 boundary code points:
        // U+007F (1B max), U+0080 (2B min), U+07FF (2B max), U+0800 (3B min),
        // U+D7FF (pre-surrogate), U+E000 (post-surrogate), U+FFFF (3B max),
        // U+10000 (4B min), U+10FFFF (4B max)
        val boundaries = buildString {
            append('\u007F')
            append('\u0080')
            append('\u07FF')
            append('\u0800')
            append('\uD7FF')
            append('\uE000')
            append('\uFFFF')
            append("\uD800\uDC00") // U+10000
            append("\uDBFF\uDFFF") // U+10FFFF
        }
        val wire = "data: $boundaries\n\n".encodeToByteArray()
        for (chunkSize in listOf(1, 2, 5)) {
            val dec = SseDecoder()
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < wire.size) {
                val end = minOf(wire.size, pos + chunkSize)
                val slice = wire.copyOfRange(pos, end)
                out += dec.push(slice, slice.size).map { it.data }
                pos = end
            }
            out += dec.end().map { it.data }
            assertEquals(listOf(boundaries), out, "Boundary UTF-8 failed at chunkSize=$chunkSize")
        }

        // SseEventTooLargeException must clear firstDataLine + dataLines cleanly so next event is unaffected
        val bounded = SseDecoder(maxEventBytes = 10)
        val firstLine = "data: 123456\n".encodeToByteArray()
        assertEquals(emptyList(), bounded.push(firstLine, firstLine.size))
        val secondLineTooLarge = "data: 789012\n".encodeToByteArray()
        var threw = false
        try {
            bounded.push(secondLineTooLarge, secondLineTooLarge.size)
        } catch (_: dev.pik.ai.util.SseEventTooLargeException) {
            threw = true
        }
        assertEquals(true, threw, "Expected SseEventTooLargeException")
        val afterRecovery = "data: ok\n\n".encodeToByteArray()
        val recovered = bounded.push(afterRecovery, afterRecovery.size) + bounded.end()
        assertEquals(listOf("ok"), recovered.map { it.data })
    }
}
