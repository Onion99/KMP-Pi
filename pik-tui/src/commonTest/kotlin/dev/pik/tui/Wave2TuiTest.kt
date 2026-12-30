package dev.pik.tui

import dev.pik.tui.components.Editor
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.Text
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.decodePrintableKey
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.SyntaxHighlight
import dev.pik.tui.util.SyntaxTheme
import dev.pik.tui.util.ansiCodeLength
import dev.pik.tui.util.sliceByColumn
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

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

    @Test
    fun ansiAndMarkdownInlineHandleAdversarialUnterminatedSequencesInLinearTime() {
        // 1. Valid CSI (including colon subparams), OSC 8 hyperlink, and APC markers still parse cleanly
        val validSgr = "\u001B[38:2::255:128:0mHi\u001B[0m"
        assertEquals(2, visibleWidth(validSgr))
        assertEquals("Hi", stripAnsi(validSgr))
        val validOsc8 = "\u001B]8;;https://example.com\u0007link\u001B]8;;\u0007"
        assertEquals(4, visibleWidth(validOsc8))
        assertEquals("link", stripAnsi(validOsc8))
        assertEquals(7, ansiCodeLength("\u001B_pi:c\u0007X", 0))

        // 2. 25,000 unterminated OSC/CSI bursts must complete in O(N) (<500ms, previously ~625M ops / seconds)
        val oscBurst = "\u001B]".repeat(25_000)
        val csiBurst = "\u001B[".repeat(25_000)
        val t0 = TimeSource.Monotonic.markNow()
        val w1 = visibleWidth(oscBurst)
        val w2 = visibleWidth(csiBurst)
        val elapsedAnsiMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(w1 > 0 && w2 > 0)
        assertTrue(elapsedAnsiMs < 1_000L, "Unterminated ANSI bursts must stay O(N), took ${elapsedAnsiMs}ms")

        // 3. 20,000 unmatched `[` before trailing `]` or `](` in Markdown inline must complete in O(N)
        val bracketBomb1 = "[".repeat(20_000) + "]"
        val bracketBomb2 = "[".repeat(20_000) + "]("
        val t1 = TimeSource.Monotonic.markNow()
        val r1 = Markdown(bracketBomb1).render(100)
        val r2 = Markdown(bracketBomb2).render(100)
        val elapsedMdMs = t1.elapsedNow().inWholeMilliseconds
        assertTrue(r1.isNotEmpty() && r2.isNotEmpty())
        assertTrue(elapsedMdMs < 2_000L, "Unmatched '[' Markdown inline must stay O(N), took ${elapsedMdMs}ms")

        // 4. Valid links interspersed with unmatched brackets still render properly
        val mixed = Markdown("a[b] [ok](https://pi.dev) [tail]").render(80).joinToString("\n")
        val plainMixed = stripAnsi(mixed)
        assertTrue("a[b]" in plainMixed && "ok" in plainMixed && "[tail]" in plainMixed)
    }

    @Test
    fun markdownStreamingPipesInListsAndSplitCrlfMatchFreshRender() {
        // 1. Streaming 250 bullet items containing `|` must stay incremental and match full render bit-for-bit
        val md = Markdown(paddingX = 1)
        val full = StringBuilder("# Plan\n\n")
        md.appendText("# Plan\n\n")
        md.render(80)
        val t0 = TimeSource.Monotonic.markNow()
        for (i in 1..250) {
            val delta = "- step $i: run `cmd | grep $i` or check a | b\n"
            full.append(delta)
            md.appendText(delta)
            md.render(80)
        }
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        assertEquals(Markdown(full.toString(), paddingX = 1).render(80), md.render(80))
        assertTrue(elapsedMs < 2_000L, "Streaming 250 list items with '|' must stay O(N), took ${elapsedMs}ms")

        // 2. CRLF split across delta boundaries (\r at end of chunk N, \n at start of chunk N+1)
        val chunks = listOf("# Head\r", "\n\r", "\nPara 1\r", "\n\r", "\n- item | 1\r", "\n- item | 2\r\n")
        val crlfMd = Markdown(paddingX = 1)
        for (c in chunks) {
            crlfMd.appendText(c)
            crlfMd.render(80)
        }
        val joined = chunks.joinToString("")
        assertEquals(Markdown(joined, paddingX = 1).render(80), crlfMd.render(80))
        assertEquals(joined, crlfMd.text)
    }

    @Test
    fun tuiRegularDirectStreamsLongHistoryAndRendersOverlayFakeCursors() {
        val term = VirtualTerminal(columns = 80, rows = 24)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        tui.showHardwareCursor = false

        // Add 150 historical messages (3,000+ lines) + 1 live streaming Markdown child
        repeat(150) { i ->
            tui.addChild(Text((1..20).joinToString("\n") { j -> "history-$i-line-$j" }))
        }
        val liveMd = Markdown(paddingX = 1)
        tui.addChild(liveMd)
        tui.start()
        tui.renderNow()

        val t0 = TimeSource.Monotonic.markNow()
        repeat(120) { i ->
            liveMd.appendText("- streamed token line $i\n")
            tui.renderNow()
        }
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 3_000L, "Streaming over 3,000-line REGULAR history must stay O(tail), took ${elapsedMs}ms")
        assertTrue(term.getRenderedLines().any { "streamed token line 119" in stripAnsi(it) })

        // Overlay containing a focused Editor must resolve FAKE_CURSOR_START into reverse-video (not leak raw APC)
        val overlayEditor = Editor().apply {
            focused = true
            setText("hello")
        }
        val handle = tui.showOverlay(overlayEditor, OverlayOptions(width = 30, maxHeight = 5))
        tui.renderNow()
        val overlayRendered = term.getRenderedLines().joinToString("\n")
        assertFalse(FAKE_CURSOR_START in overlayRendered, "Overlay fake cursor APC marker must not leak raw into output")
        assertTrue("\u001B[7m" in overlayRendered, "Overlay focused Editor must render reverse-video fake cursor")
        handle.hide()
        tui.stop()
    }

    @Test
    fun editorFastPathStdinCoalescingKittyGuardsAndLongHighlightGuard() {
        // 1. Editor fast ASCII Left/Backspace on 30,000-char line + huge 30,000-line paste + windowed 2,000-line render
        val editor = Editor().apply { focused = true }
        val longLine = "a".repeat(30_000)
        editor.setText(longLine)
        val t0 = TimeSource.Monotonic.markNow()
        repeat(200) {
            editor.handleInput("\u001B[D") // Left
            editor.handleInput("\u007F")   // Backspace
        }
        assertEquals(29_800, editor.getText().length)

        editor.clear()
        val bigPaste = (1..30_000).joinToString("\n") { "line-$it" }
        editor.handleInput("\u001B[200~$bigPaste\u001B[201~")
        assertTrue(editor.getText().startsWith("[paste #1 +30000 lines]"))

        editor.setText((1..2_000).joinToString("\n") { "row-$it" })
        val renderedEditor = editor.render(80)
        val elapsedEditorMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(renderedEditor.any { "more" in stripAnsi(it) })
        assertTrue(elapsedEditorMs < 2_000L, "Editor large-line/paste/windowed render must stay fast, took ${elapsedEditorMs}ms")

        // Grapheme-safe cursor highlight on multi-code-unit emoji
        editor.setText("a👨‍👩‍👧‍👦b")
        editor.handleInput("\u001B[D") // before 'b'
        editor.handleInput("\u001B[D") // before family ZWJ grapheme
        val emojiRender = stripAnsi(editor.render(40).joinToString("\n"))
        assertTrue("a👨‍👩‍👧‍👦b" in emojiRender, "Cursor highlight must keep ZWJ grapheme intact: $emojiRender")

        // 2. StdinBuffer coalescing & Kitty release / C1 guards
        val emitted = mutableListOf<String>()
        val coalescingBuf = StdinBuffer(coalescePrintable = true, onData = { emitted += it })
        val rawInput = "a".repeat(10_000) + "\u001B[A" + "b".repeat(10_000)
        coalescingBuf.process(rawInput)
        assertEquals(7, emitted.size, "Coalescing StdinBuffer must batch printable runs in <=4096 chunks around escapes")
        assertEquals("\u001B[A", emitted[3])
        assertEquals(rawInput, emitted.joinToString(""))

        assertNull(decodePrintableKey("\u001B[97;1:3u"), "Kitty key-release event must not decode as printable text")
        assertNull(decodePrintableKey("\u001B[133u"), "C1 control codepoint 0x85 must not decode as printable text")
        assertEquals("a", decodePrintableKey("\u001B[97;1:1u"))

        // 3. SyntaxHighlight >4096-char minified line guard
        val minified = "val x = " + "\"a\",".repeat(2_000)
        val guarded = SyntaxHighlight.highlightLineIfSupported(minified, "kotlin")
        assertEquals(SyntaxTheme().default(minified), guarded, "Lines over 4096 chars must bypass tokenization")
        val normal = SyntaxHighlight.highlightLineIfSupported("val x = 42", "kotlin")
        assertTrue(normal != null && normal != "val x = 42")
        assertEquals("val x = 42", stripAnsi(normal))
    }
}
