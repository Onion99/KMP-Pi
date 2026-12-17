package dev.pi.tui

import dev.pi.tui.components.Editor
import dev.pi.tui.components.Markdown
import dev.pi.tui.util.SyntaxHighlight
import dev.pi.tui.util.sliceByColumn
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Wave2TuiTest {
    @Test
    fun graphemeClusterWidthsHandleFlagsZwjSkinTonesVs16AndKeycaps() {
        val usFlag = "\uD83C\uDDFA\uD83C\uDDF8" // 🇺🇸
        assertEquals(2, visibleWidth(usFlag), "Flag pair should occupy 2 columns")

        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66" // 👨‍👩‍👧‍👦
        assertEquals(2, visibleWidth(family), "ZWJ family emoji should occupy 2 columns")

        val technologist = "\uD83D\uDC69\u200D\uD83D\uDCBB" // 👩‍💻
        assertEquals(2, visibleWidth(technologist))

        val thumbsUpTone = "\uD83D\uDC4D\uD83C\uDFFD" // 👍🏽
        assertEquals(2, visibleWidth(thumbsUpTone), "Emoji + Fitzpatrick modifier should occupy 2 columns")

        val heartEmoji = "\u2764\uFE0F" // ❤️ (VS16)
        assertEquals(2, visibleWidth(heartEmoji), "VS16 should promote presentation width to 2")

        val heartText = "\u2764\uFE0E" // ❤︎ (VS15)
        assertEquals(1, visibleWidth(heartText), "VS15 should keep text presentation width 1")

        val keycapOne = "1\uFE0F\u20E3" // 1️⃣
        assertEquals(2, visibleWidth(keycapOne), "Keycap sequence should occupy 2 columns")

        // Truncation and slicing keep grapheme clusters intact
        val mixed = "A${family}B${usFlag}C"
        assertEquals(7, visibleWidth(mixed))
        assertEquals("A${family}B", sliceByColumn(mixed, 0, 4))
        assertTrue(visibleWidth(truncateToWidth(mixed, 5)) <= 5)
    }

    @Test
    fun syntaxHighlightCoversMultipleLanguagesAndIntegratesIntoMarkdown() {
        val samples = listOf(
            "kotlin" to """public suspend fun greet(name: String): Int = 42 // hi""",
            "typescript" to """export const count: number = 10; // comment""",
            "python" to """def compute(x): return "ok" # py""",
            "json" to """{"key": "value", "num": 123, "flag": true}""",
            "yaml" to """enabled: true # comment""",
            "sql" to """SELECT id, name FROM users WHERE active = 1 -- filter""",
            "powershell" to """foreach (${'$'}x in 1..5) { Write-Host "hi" }""",
            "diff" to """+added line""",
        )
        for ((lang, code) in samples) {
            val highlighted = SyntaxHighlight.highlightLine(code, lang)
            assertEquals(code, stripAnsi(highlighted), "Highlighted $lang must round-trip exact plain text")
            assertNotEquals(code, highlighted, "Highlighted $lang should emit ANSI color sequences")
        }
        assertEquals("kotlin", SyntaxHighlight.detectLanguageFromPath("src/Main.kt"))
        assertEquals("powershell", SyntaxHighlight.detectLanguageFromPath("scripts/deploy.ps1"))
        assertEquals("json", SyntaxHighlight.detectLanguageFromPath("models.json"))

        val md = Markdown("```kotlin\nfun main() = println(\"hello\")\n```")
        val rendered = md.render(60)
        val codeRow = rendered.first { "println" in stripAnsi(it) }
        assertTrue("\u001B[" in codeRow, "Markdown fenced Kotlin block should be syntax-highlighted")
    }

    @Test
    fun editorSupportsWordBoundaryWrappingVisualLineNavigationAtomicPasteMarkersAndCtrlG() {
        var externalEditorTriggered = false
        val editor = Editor(onExternalEditor = { externalEditorTriggered = true })
        editor.focused = true

        // 1. Word-boundary wrapping
        editor.setText("alpha beta gamma delta")
        val rendered = editor.render(14) // contentWidth = 12
        val contentRows = rendered.drop(1).dropLast(1).map { stripAnsi(it).trim() }
        assertTrue(contentRows.size >= 2, "Expected long text to wrap across multiple visual rows: $contentRows")
        assertTrue(contentRows[0].startsWith("alpha beta"), "Expected wrap on word boundary, got: ${contentRows[0]}")

        // 2. Visual-line Up moves to previous visual sub-row (not history!)
        editor.addToHistory("previous history entry")
        // Cursor is at end of "alpha beta gamma delta" (second visual row)
        editor.handleInput("\u001B[A") // Up arrow -> moves to first visual sub-row within same logical line
        editor.handleInput("!") // Inserts '!' in the first visual sub-row
        assertTrue(editor.getText() != "previous history entry", "Up on wrapped sub-row must not jump to history")
        assertTrue("!" in editor.getText() && !editor.getText().endsWith("!"), "Cursor should have moved up into earlier visual row: ${editor.getText()}")

        // 3. Atomic paste marker navigation & deletion
        editor.setText("")
        val bigPaste = (1..15).joinToString("\n") { "line-$it" }
        editor.handleInput("\u001B[200~$bigPaste\u001B[201~")
        assertTrue(editor.getText().startsWith("[paste #1 +15 lines]"))
        assertEquals(bigPaste, editor.getExpandedText())

        // Single Left jumps to index 0 before the entire marker
        editor.handleInput("\u001B[D")
        editor.handleInput("X")
        assertTrue(editor.getText().startsWith("X[paste #1 +15 lines]"))

        // Single Right jumps over the entire marker to the end
        editor.handleInput("\u001B[C")
        // Single Backspace deletes the entire marker atomically, leaving only "X"
        editor.handleInput("\u007F")
        assertEquals("X", editor.getText())

        // 4. Ctrl+G invokes onExternalEditor
        editor.handleInput("\u0007")
        assertTrue(externalEditorTriggered, "Ctrl+G should trigger external editor hook")
    }
}
