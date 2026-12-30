package dev.pik.tui

import dev.pik.tui.components.Editor
import dev.pik.tui.components.Input
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.components.sanitizePastedText
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.Win32ConsoleInputTranslator
import dev.pik.tui.input.extractBracketedPaste
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasteRobustnessTest {
    @Test
    fun sanitizePastedTextStripsAnsiControlsDecodesCsiUAndNormalizesTabs() {
        val raw = "\u001B[31mhello\u001B[0m\t\u001B[13;5uworld\u0007\u007F\r\nline3\u001B[99;5u"
        assertEquals(
            "hello    \nworld\nline3",
            sanitizePastedText(raw, multiline = true),
        )
        assertEquals(
            "hello  world line3",
            sanitizePastedText(raw, multiline = false),
        )
        assertEquals(
            "sk-secret-123",
            sanitizePastedText("\uFEFF  \u001B[32msk-secret-123\u001B[0m\r\n\t ", multiline = false, trimSecret = true),
        )
    }

    @Test
    fun editorSanitizesPastePrependsPathSpaceAndSupportsAtomicImageAndFileMarkers() {
        var intercepted: String? = null
        val editor = Editor(
            onBracketedPaste = { pasted ->
                if (pasted == "/intercept/me.png") {
                    intercepted = pasted
                    true
                } else {
                    false
                }
            },
        )
        editor.focused = true

        // 1. Interception hook consumes matching bracketed paste
        editor.handleInput("$BRACKETED_PASTE_START/intercept/me.png$BRACKETED_PASTE_END")
        assertEquals("/intercept/me.png", intercepted)
        assertEquals("", editor.getText())

        // 2. Normal paste strips ANSI/control chars and auto-prepends space for paths after word chars
        editor.handleInput("inspect")
        editor.handleInput("$BRACKETED_PASTE_START\u001B[33m/tmp/shot.png\u001B[0m$BRACKETED_PASTE_END")
        assertEquals("inspect /tmp/shot.png", editor.getText())

        // 3. Windows path also auto-prepends space
        editor.clear()
        editor.handleInput("open")
        editor.handleInput("${BRACKETED_PASTE_START}C:\\Users\\me\\pic.png$BRACKETED_PASTE_END")
        assertEquals("open C:\\Users\\me\\pic.png", editor.getText())

        // 4. Atomic [image #1 ...] and [file #2 ...] markers navigate, delete, and undo cleanly
        editor.clear()
        editor.handleInput("check")
        editor.insertTextAtCursor("[image #1 shot.png 800x600]", prependSpaceIfAfterWord = true, appendTrailingSpace = true)
        assertEquals("check [image #1 shot.png 800x600] ", editor.getText())

        // Left arrow over trailing space, then one more Left jumps to start of marker
        editor.handleInput("\u001B[D")
        editor.handleInput("\u001B[D")
        assertEquals(0 to "check ".length, editor.getCursorPosition())

        // Right arrow jumps cleanly past entire marker
        editor.handleInput("\u001B[C")
        assertEquals(0 to "check [image #1 shot.png 800x600]".length, editor.getCursorPosition())

        // Single Backspace deletes the entire atomic image marker
        editor.handleInput("\u007F")
        assertEquals("check  ", editor.getText())

        // Undo restores the atomic marker
        editor.handleInput("\u001F")
        assertEquals("check [image #1 shot.png 800x600] ", editor.getText())

        // Delete forward from start of [file #2 ...] deletes entire file marker
        editor.clear()
        editor.insertTextAtCursor("[file #2 App.kt 42L]", appendTrailingSpace = true)
        editor.handleInput("\u0001") // Ctrl+A (line start)
        editor.handleInput("\u001B[3~") // Delete forward
        assertEquals(" ", editor.getText())
    }

    @Test
    fun inputAndSingleLineTextBufferSanitizeBracketedPastes() {
        val input = Input()
        input.handleInput("$BRACKETED_PASTE_START\u001B[1mhello\u001B[0m\r\nworld\u0007$BRACKETED_PASTE_END")
        assertEquals("hello world", input.getValue())

        val secretBuf = SingleLineTextBuffer(secret = true)
        secretBuf.handleEditInput("$BRACKETED_PASTE_START\uFEFF \u001B[36mkey_abc_123\u001B[0m\r\n $BRACKETED_PASTE_END")
        assertEquals("key_abc_123", secretBuf.value)
    }

    @Test
    fun win32TranslatorWrapsSingleLineDragDropBurstWithoutWrappingTypingOrRepeat() {
        val tr = Win32ConsoleInputTranslator()

        // Single-line dragged file path in classic conhost wraps cleanly as bracketed paste
        val droppedPath = "\"C:\\Users\\me\\My Shot.png\""
        val dropEvents = droppedPath.map { ch ->
            Win32ConsoleInputTranslator.KeyEvent(true, 0, ch, 0)
        }
        val wrapped = tr.translateKeyBatch(dropEvents)
        assertEquals(droppedPath, extractBracketedPaste(wrapped))

        // Short 2-char human typing does NOT wrap
        val shortTyping = listOf(
            Win32ConsoleInputTranslator.KeyEvent(true, 'H'.code, 'h', 0),
            Win32ConsoleInputTranslator.KeyEvent(true, 'I'.code, 'i', 0),
        )
        val typedOut = tr.translateKeyBatch(shortTyping)
        assertNull(extractBracketedPaste(typedOut))
        assertEquals("hi", typedOut)

        // Repeated identical char (key-repeat lag) does NOT wrap
        val repeats = List(8) {
            Win32ConsoleInputTranslator.KeyEvent(true, 'A'.code, 'a', 0)
        }
        val repeatOut = tr.translateKeyBatch(repeats)
        assertNull(extractBracketedPaste(repeatOut))
        assertTrue(repeatOut == "aaaaaaaa")
    }
}
