package dev.pik.tui

import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Editor
import dev.pik.tui.components.Text
import dev.pik.tui.core.Component
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.input.detectTerminalMultiplexer
import dev.pik.tui.input.encodeOsc52Clipboard
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.findLineColumnRange
import dev.pik.tui.util.findWordColumnRange
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Cycle7TuiHardeningTest {

    @Test
    fun osc52DetectsAndWrapsTmuxAndGnuScreenPassthrough() {
        assertEquals(TerminalMultiplexer.NONE, detectTerminalMultiplexer(null, null, "xterm-256color"))
        assertEquals(TerminalMultiplexer.TMUX, detectTerminalMultiplexer("/tmp/tmux-1000/default,123,0", null, "screen-256color"))
        assertEquals(TerminalMultiplexer.SCREEN, detectTerminalMultiplexer(null, "1234.pts-0.host", "xterm-256color"))
        assertEquals(TerminalMultiplexer.SCREEN, detectTerminalMultiplexer(null, null, "screen-256color"))
        assertEquals(TerminalMultiplexer.SCREEN, detectTerminalMultiplexer(null, null, "screen"))

        val plain = encodeOsc52Clipboard("hello", multiplexer = TerminalMultiplexer.NONE)
        assertEquals("\u001B]52;c;aGVsbG8=\u0007", plain)

        val tmux = encodeOsc52Clipboard("hello", multiplexer = TerminalMultiplexer.TMUX)
        assertEquals("\u001BPtmux;\u001B\u001B]52;c;aGVsbG8=\u0007\u001B\\", tmux)

        val screenShort = encodeOsc52Clipboard("hello", multiplexer = TerminalMultiplexer.SCREEN)
        assertEquals("\u001BP\u001B]52;c;aGVsbG8=\u0007\u001B\\", screenShort)

        // Long payload > 760 bytes must split into multiple GNU screen DCS chunks <= 760 payload bytes each
        val longText = "A".repeat(1200)
        val screenLong = assertNotNull(encodeOsc52Clipboard(longText, multiplexer = TerminalMultiplexer.SCREEN))
        assertTrue(screenLong.startsWith("\u001BP\u001B]52;c;"))
        assertTrue(screenLong.endsWith("\u0007\u001B\\"))
        val chunks = screenLong.split("\u001B\\").filter { it.isNotEmpty() }
        assertTrue(chunks.size >= 3, "Expected >=3 screen DCS chunks, got ${chunks.size}")
        for (chunk in chunks) {
            assertTrue(chunk.startsWith("\u001BP"))
            assertTrue(chunk.length - 2 <= 760, "Chunk exceeded screen DCS buffer cap: ${chunk.length - 2}")
        }
        val reassembled = chunks.joinToString("") { it.removePrefix("\u001BP") }
        assertEquals(encodeOsc52Clipboard(longText, multiplexer = TerminalMultiplexer.NONE), reassembled)

        // VirtualTerminal forwards multiplexer to writeOsc52Clipboard
        val vtTmux = VirtualTerminal(80, 24, isTty = true, multiplexer = TerminalMultiplexer.TMUX)
        assertTrue(vtTmux.writeOsc52Clipboard("hello"))
        assertEquals(listOf(tmux), vtTmux.writes)
    }

    @Test
    fun wordAndLineSelectionHandleAnsiCjkSingleCharAndSplitClamping() {
        val styled = "  ${AnsiColors.fg256(39)}alpha_beta${AnsiColors.RESET} x 中文测试 | Inspector"
        // Plain: "  alpha_beta x 中文测试 | Inspector"
        // cols:   01234567890123456789012345678901234
        // alpha_beta -> [2, 12)
        assertEquals(2 to 12, findWordColumnRange(styled, col = 5, minCol = 0, maxCol = 25))
        // Single-char word 'x' at col 13 -> [13, 14)
        assertEquals(13 to 14, findWordColumnRange(styled, col = 13, minCol = 0, maxCol = 25))
        // CJK wide word "中文测试" at cols 15..22 -> [15, 23)
        assertEquals(15 to 23, findWordColumnRange(styled, col = 16, minCol = 0, maxCol = 25))
        // Clicking space at col 12 returns null
        assertNull(findWordColumnRange(styled, col = 12, minCol = 0, maxCol = 25))
        // Line range clamped to left pane [0, 23] excludes "| Inspector"
        assertEquals(2 to 23, findLineColumnRange(styled, minCol = 0, maxCol = 23))

        // End-to-end TUI.selectWordAt / selectLineAt including 1-char inclusive selection
        val vt = VirtualTerminal(columns = 60, rows = 8, isTty = true)
        val tui = TUI(vt, mode = TuiMode.FULLSCREEN)
        tui.addChild(Text(styled))
        tui.start()
        tui.renderNow(force = true)

        val singleSel = assertNotNull(tui.selectWordAt(row = 0, col = 13, minCol = 0, maxCol = 23))
        assertEquals(false, singleSel.isEmpty)
        assertEquals("x", tui.extractSelectedText())

        val wordSel = assertNotNull(tui.selectWordAt(row = 0, col = 5, minCol = 0, maxCol = 23))
        assertEquals("alpha_beta", tui.extractSelectedText())

        val cjkSel = assertNotNull(tui.selectWordAt(row = 0, col = 17, minCol = 0, maxCol = 23))
        assertEquals("中文测试", tui.extractSelectedText())

        val lineSel = assertNotNull(tui.selectLineAt(row = 0, minCol = 0, maxCol = 23))
        assertEquals("alpha_beta x 中文测试", tui.extractSelectedText())
        tui.stop()
    }

    @Test
    fun boxPerRowCacheAndOverlayCacheReflectSingleRowMutationAndInvalidateCleanly() {
        var row1Text = "first-value"
        val row0 = "static-header"
        val dynamicChild = object : Component {
            override fun render(width: Int): List<String> = listOf(row0, row1Text, "static-footer")
        }
        val box = Box(
            paddingX = 1,
            bordered = true,
            borderStyle = BorderStyle.ROUNDED,
            title = "Modal",
        ).apply { addChild(dynamicChild) }

        val vt = VirtualTerminal(columns = 60, rows = 12, isTty = true)
        val tui = TUI(vt, mode = TuiMode.FULLSCREEN)
        tui.addChild(Text("background-line-1\nbackground-line-2"))
        tui.start()
        tui.showOverlay(box, OverlayOptions(width = 30), triggerRender = false)
        tui.renderNow(force = true)

        val frame1 = vt.plainScreenText()
        assertTrue("first-value" in frame1 && "static-header" in frame1)

        row1Text = "updated-value"
        tui.renderNow(false)
        val frame2 = vt.plainScreenText()
        assertTrue("updated-value" in frame2 && "first-value" !in frame2 && "static-header" in frame2)
        tui.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun showOverlayWithTriggerRenderFalseStillTriggersRenderOnHandleHideAndSelectSeparatesUiGlyphs() = runTest {
        // 1. handle.hide() must request a render even when showOverlay(..., triggerRender = false) was used!
        val vt = VirtualTerminal(columns = 50, rows = 8, isTty = true)
        val tui = TUI(vt, mode = TuiMode.FULLSCREEN, scope = this)
        tui.addChild(Text("base-content"))
        tui.start()
        val handle = tui.showOverlay(Text("OVERLAY_MARKER"), OverlayOptions(width = 24), triggerRender = false)
        tui.renderNow(force = true)
        assertTrue("OVERLAY_MARKER" in vt.plainScreenText())

        handle.hide()
        advanceUntilIdle()
        assertFalse(tui.hasOverlay())
        assertFalse(
            "OVERLAY_MARKER" in vt.plainScreenText(),
            "handle.hide() must schedule a redraw even when showOverlay used triggerRender = false; got:\n${vt.plainScreenText()}",
        )
        tui.stop()

        // 2. UI glyphs (●, ✓, →, 🚀) and ideographic/NBSP spaces must NOT merge into adjacent words!
        val uiLine = "●ready ✓ok →go 🚀ship\u3000\u00A0"
        // ● is col 0, "ready" is cols 1..6
        assertEquals(1 to 6, findWordColumnRange(uiLine, col = 2))
        // ✓ is col 7, "ok" is cols 8..10
        assertEquals(8 to 10, findWordColumnRange(uiLine, col = 8))
        // → is col 11, "go" is cols 12..14
        assertEquals(12 to 14, findWordColumnRange(uiLine, col = 12))
        // 🚀 is cols 15..17 (width 2), "ship" is cols 17..21
        assertEquals(17 to 21, findWordColumnRange(uiLine, col = 18))
        // Clicking ideographic space U+3000 (cols 21..23) or NBSP U+00A0 (col 23) returns null
        assertNull(findWordColumnRange(uiLine, col = 21))
        assertNull(findWordColumnRange(uiLine, col = 23))
        // Line range trims trailing ideographic space & NBSP
        assertEquals(0 to 21, findLineColumnRange(uiLine))
    }

    @Test
    fun editorMultilineModeInsertsNewlinesPreservesLargePasteAndTracksCursor() {
        val editor = Editor().apply {
            enterInsertsNewline = true
            collapseLargePastes = false
            focused = true
            maxVisibleRowsProvider = { 6 }
            setText("line1\nline2")
        }
        assertEquals(2, editor.getLineCount())
        assertEquals(1 to 5, editor.getCursorPosition())

        editor.handleInput("\r")
        editor.handleInput("l")
        editor.handleInput("i")
        editor.handleInput("n")
        editor.handleInput("e")
        editor.handleInput("3")
        assertEquals("line1\nline2\nline3", editor.getText())
        assertEquals(3, editor.getLineCount())
        assertEquals(2 to 5, editor.getCursorPosition())

        // Large 15-line bracketed paste must stay expanded inline when collapseLargePastes = false
        val bigPaste = (1..15).joinToString("\n") { "pasted-$it" }
        editor.handleInput("\u001B[200~$bigPaste\u001B[201~")
        assertTrue("pasted-15" in editor.getText())
        assertTrue("[paste #" !in editor.getText())
        assertEquals(17, editor.getLineCount())
        // Windowed render respects maxVisibleRowsProvider = 6 (+2 borders = 8 lines)
        val rendered = editor.render(60)
        assertEquals(8, rendered.size)
        assertTrue(rendered.any { "pasted-15" in stripAnsi(it) })
    }
}
