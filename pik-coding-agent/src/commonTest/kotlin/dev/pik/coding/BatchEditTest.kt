package dev.pik.coding

import dev.pik.coding.tools.TextEdit
import dev.pik.coding.tools.applyEditsToNormalizedContent
import dev.pik.coding.tools.applyReplacementsToOriginal
import dev.pik.coding.tools.findOccurrences
import dev.pik.coding.tools.normalizeToLF
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BatchEditTest {
    private val lines = List(240) { "row [$it] “你好” — value   " }
    private val original = lines.joinToString("\r\n")
    private val base = normalizeToLF(original)
    private val edits = lines.mapIndexed { i, line ->
        TextEdit(if (i % 2 == 0) line else "row [$i] \"你好\" - value", "new-$i\r\nok")
    }.reversed()

    @Test
    fun multiPatternOffsetsMatchOverlappingIndexOfSearches() {
        val random = Random(428)
        repeat(12) {
            val text = buildString { repeat(6000) { append("aab中—"[random.nextInt(5)]) } } + "unique!"
            val patterns = List(100) {
                val start = random.nextInt(text.length - 24)
                text.substring(start, start + random.nextInt(1, 24))
            } + listOf("unique!", "nique!", "unique!", "ue!", "absent", "a", "aa", "aaa", "")
            val expected = IntArray(patterns.size) { index ->
                val pattern = patterns[index]
                val first = text.indexOf(pattern)
                when {
                    pattern.isEmpty() || first < 0 -> -1
                    text.indexOf(pattern, first + 1) >= 0 -> -2
                    else -> first
                }
            }
            assertContentEquals(expected, findOccurrences(text, patterns))
        }
    }

    @Test
    fun mixedExactAndFuzzyBatchMapsBackToOriginalCoordinates() {
        val result = applyEditsToNormalizedContent(base, edits, "test")
        val expected = lines.indices.joinToString("\n") { "new-$it\nok" }
        assertEquals(expected, result.newContent)
        assertEquals(expected.replace("\n", "\r\n"), applyReplacementsToOriginal(original, result.replacements))
        assertEquals(1, result.firstChangedLine)
        assertTrue("+new-239" in result.diff && "-row [0]" in result.diff)
        val dry = applyEditsToNormalizedContent(base, edits, "test", buildNewContent = false)
        assertEquals(result.copy(newContent = ""), dry)
    }

    @Test
    fun veryLargeBatchesAndLongLinesKeepOriginalLineEndings() {
        val patterns = List(1800) { "identifier($it)=" + "x".repeat(32) }
        val line = patterns.joinToString(" ")
        val original = "$line\r\nunchanged\nend"
        val result = applyEditsToNormalizedContent(normalizeToLF(original),
            patterns.mapIndexed { i, old -> TextEdit(old, "$i\nok") }, "big", buildNewContent = false)
        val expected = patterns.indices.joinToString(" ") { "$it\r\nok" } + "\r\nunchanged\nend"
        assertEquals(expected, applyReplacementsToOriginal(original, result.replacements))
    }

    @Test
    fun batchKeepsErrorOrderAndDetectsOverlapsAndSuffixes() {
        fun rejects(reason: String, vararg patterns: String) {
            val error = assertFailsWith<IllegalArgumentException> {
                applyEditsToNormalizedContent("aaaa\n" + base, patterns.map { TextEdit(it, "!") } + edits, "test")
            }
            assertTrue(reason in error.message.orEmpty(), error.message)
        }
        rejects("multiple occurrences", "aaa", "missing")
        rejects("multiple fuzzy", "\"你好\"", "")
        rejects("Could not find", "missing", "aaa")
        rejects("oldText must not be empty", "", "aaa")
        rejects("overlap", lines.first(), lines.first())
        rejects("overlap", lines.first().removePrefix("row "))
        rejects("multiple occurrences", "value")
    }
}
