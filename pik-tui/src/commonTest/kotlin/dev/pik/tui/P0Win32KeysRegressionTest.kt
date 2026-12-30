package dev.pik.tui

import dev.pik.tui.input.Win32ConsoleInputTranslator
import dev.pik.tui.input.parseKey
import kotlin.test.Test
import kotlin.test.assertEquals

class P0Win32KeysRegressionTest {

    @Test
    fun win32KeyTranslatorPreservesZeroUcharModifiedKeysPreviouslySwallowedOnMingw() {
        val translator = Win32ConsoleInputTranslator()

        // Every one of these arrives from Win32 ReadConsoleInputW with UnicodeChar == 0 and
        // was previously discarded by Terminal.mingw.kt's drainNonKeyConsoleRecords heuristic.
        val cases = listOf(
            // Shift+Tab -> CSI Z -> "shift+tab"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_TAB,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.SHIFT_PRESSED,
            ) to Pair("\u001B[Z", "shift+tab"),
            // Ctrl+Space -> NUL -> "ctrl+space"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_SPACE,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ) to Pair("\u0000", "ctrl+space"),
            // Ctrl+- -> 0x1F (undo) -> "ctrl+_"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = 0xBD, // VK_OEM_MINUS
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ) to Pair("\u001F", "ctrl+_"),
            // Shift+Enter -> CSI 13;2u -> "shift+enter"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_RETURN,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.SHIFT_PRESSED,
            ) to Pair("\u001B[13;2u", "shift+enter"),
            // Ctrl+Enter -> CSI 13;5u -> "ctrl+enter"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_RETURN,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ) to Pair("\u001B[13;5u", "ctrl+enter"),
            // Ctrl+Backspace -> CSI 127;5u -> "ctrl+backspace"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_BACK,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ) to Pair("\u001B[127;5u", "ctrl+backspace"),
            // Ctrl+Shift+D -> CSI 100;6u -> "ctrl+shift+d"
            Win32ConsoleInputTranslator.KeyEvent(
                keyDown = true,
                keyCode = 'D'.code,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED or Win32ConsoleInputTranslator.SHIFT_PRESSED,
            ) to Pair("\u001B[100;6u", "ctrl+shift+d"),
        )

        for ((ev, expected) in cases) {
            val seq = translator.translateKeyBatch(listOf(ev))
            assertEquals(expected.first, seq, "Unexpected VT sequence for $ev")
            assertEquals(expected.second, parseKey(seq), "Unexpected parsed key for $ev (seq=$seq)")
        }

        // Alt+Numpad delivers composed Unicode on VK_MENU key-up
        val altNumpad = translator.translateKeyBatch(
            listOf(
                Win32ConsoleInputTranslator.KeyEvent(
                    keyDown = false,
                    keyCode = Win32ConsoleInputTranslator.VK_MENU,
                    uchar = 'π',
                    controlKeyState = 0,
                ),
            ),
        )
        assertEquals("π", altNumpad)
    }
}
