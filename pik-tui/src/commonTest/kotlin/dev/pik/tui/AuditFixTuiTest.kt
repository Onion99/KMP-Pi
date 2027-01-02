package dev.pik.tui

import dev.pik.tui.components.Text
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.StdinBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditFixTuiTest {

    @Test
    fun unclosedBracketedPasteAllowsCtrlCEscapeAndBoundsMemory() {
        // 1. Ctrl+C escapes an unclosed bracketed paste immediately
        val dataTokens = mutableListOf<String>()
        val pastes = mutableListOf<String>()
        val buf = StdinBuffer(
            onData = { dataTokens += it },
            onPaste = { pastes += it },
            maxPasteChars = 64,
        )
        buf.process("${BRACKETED_PASTE_START}partial pasted text without end")
        assertTrue(buf.isInPaste)
        buf.process("\u0003x")
        assertFalse(buf.isInPaste, "Ctrl+C must terminate unclosed bracketed paste")
        assertEquals(listOf("\u0003", "x"), dataTokens)
        assertTrue(pastes.isEmpty())

        // 2. Exceeding maxPasteChars bounds buffer AND discards remaining paste chunks without
        // jailbreaking embedded CR/commands into live keystrokes until BRACKETED_PASTE_END or Ctrl+C.
        dataTokens.clear()
        buf.process(BRACKETED_PASTE_START + "a".repeat(128))
        assertTrue(buf.isInPaste, "Overflowed paste must remain in paste-discard mode until end marker or Ctrl+C")
        assertEquals(1, pastes.size)
        assertTrue(pastes.first().length <= 64)
        buf.process("\r!rm -rf /\r\u001B[201~")
        assertFalse(buf.isInPaste, "End marker must exit paste-discard mode")
        assertTrue(dataTokens.isEmpty(), "Overflowed paste tail must NEVER execute as live keystrokes: $dataTokens")
        buf.process("z")
        assertEquals("z", dataTokens.last())
    }

    @Test
    fun regularModeFullRedrawDoesNotEmitEsc3JClearingScrollback() {
        val term = VirtualTerminal(columns = 60, rows = 8)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        val top = Text((1..14).joinToString("\n") { "line-$it" })
        tui.addChild(top)
        tui.start()
        tui.renderNow()
        term.clearWrites()

        // Resize triggers force redraw in REGULAR mode
        term.resize(70, 8)
        // Above-viewport change also triggers force redraw in REGULAR mode
        top.setText((1..14).joinToString("\n") { "updated-$it" })
        tui.renderNow()
        tui.stop()

        val allOutput = term.writes.joinToString("")
        assertTrue("\u001B[2J\u001B[H" in allOutput, "Expected visible-screen clear + cursor home")
        assertFalse("\u001B[3J" in allOutput, "REGULAR mode must never emit ESC[3J and wipe user scrollback")
    }
}
