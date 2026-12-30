package dev.pik.tui

import dev.pik.tui.components.HStack
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.StackAlign
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TextSelection
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.Win32ConsoleInputTranslator
import dev.pik.tui.input.extractBracketedPaste
import dev.pik.tui.input.parseKey
import dev.pik.tui.input.parseMouseEvent
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.adaptAnsiColorsForSupport
import dev.pik.tui.util.ansiCodeLength
import dev.pik.tui.util.codePointAt
import dev.pik.tui.util.codePointStep
import dev.pik.tui.util.codePointWidth
import dev.pik.tui.util.detectTerminalColorSupport
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TuiCompletenessTest {
    @Test
    fun win32TranslatorHandlesMouseWheelDragDoubleClickAndWideCoordinates() {
        val tr = Win32ConsoleInputTranslator()

        // Mouse disabled -> drops wheel/press/move
        assertNull(
            tr.translateMouseEvent(
                x = 10,
                y = 5,
                buttonState = 120 shl 16,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.MOUSE_WHEELED,
                mouseTrackingEnabled = false,
            ),
        )

        // Wheel up & down (including wide coordinate > 223 that breaks X10)
        val wheelUpSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 260,
                y = 14,
                buttonState = 120 shl 16,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.MOUSE_WHEELED,
                mouseTrackingEnabled = true,
            ),
        )
        val wheelUp = assertNotNull(parseMouseEvent(wheelUpSeq))
        assertEquals(MouseEventKind.WHEEL_UP, wheelUp.kind)
        assertEquals(261, wheelUp.col)
        assertEquals(15, wheelUp.row)

        val wheelDownSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 20,
                y = 8,
                buttonState = (-120) shl 16,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.MOUSE_WHEELED,
                mouseTrackingEnabled = true,
            ),
        )
        assertEquals(MouseEventKind.WHEEL_DOWN, parseMouseEvent(wheelDownSeq)?.kind)

        // Hover move without pressed button is ignored (?1002h button-event mode)
        assertNull(
            tr.translateMouseEvent(
                x = 5,
                y = 5,
                buttonState = 0,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.MOUSE_MOVED,
                mouseTrackingEnabled = true,
            ),
        )

        // Left press -> drag move (motion bit 32 preserved!) -> release
        val pressSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 3,
                y = 2,
                buttonState = Win32ConsoleInputTranslator.FROM_LEFT_1ST_BUTTON_PRESSED,
                controlKeyState = 0,
                eventFlags = 0,
                mouseTrackingEnabled = true,
            ),
        )
        val pressEv = assertNotNull(parseMouseEvent(pressSeq))
        assertEquals(MouseEventKind.PRESS, pressEv.kind)
        assertEquals(0, pressEv.button)

        val moveSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 12,
                y = 4,
                buttonState = Win32ConsoleInputTranslator.FROM_LEFT_1ST_BUTTON_PRESSED,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.MOUSE_MOVED,
                mouseTrackingEnabled = true,
            ),
        )
        val moveEv = assertNotNull(parseMouseEvent(moveSeq))
        assertEquals(MouseEventKind.MOVE, moveEv.kind, "Drag motion must set SGR bit 32 (seq=$moveSeq)")
        assertEquals(13, moveEv.col)
        assertEquals(5, moveEv.row)

        val releaseSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 12,
                y = 4,
                buttonState = 0,
                controlKeyState = 0,
                eventFlags = 0,
                mouseTrackingEnabled = true,
            ),
        )
        val releaseEv = assertNotNull(parseMouseEvent(releaseSeq))
        assertEquals(MouseEventKind.RELEASE, releaseEv.kind)
        assertEquals(0, releaseEv.button)

        // Win32 DOUBLE_CLICK flag emits a fresh PRESS so multi-click word/line selection works
        val dblSeq = assertNotNull(
            tr.translateMouseEvent(
                x = 12,
                y = 4,
                buttonState = Win32ConsoleInputTranslator.FROM_LEFT_1ST_BUTTON_PRESSED,
                controlKeyState = 0,
                eventFlags = Win32ConsoleInputTranslator.DOUBLE_CLICK,
                mouseTrackingEnabled = true,
            ),
        )
        assertEquals(MouseEventKind.PRESS, parseMouseEvent(dblSeq)?.kind)
    }

    @Test
    fun win32TranslatorHandlesExtendedKeysAltGrAndConhostPasteBurst() {
        val tr = Win32ConsoleInputTranslator()
        val kb = KeybindingsManager()

        // Shift+Enter -> newline (not submit!)
        val shiftEnter = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_RETURN,
                uchar = '\r',
                controlKeyState = Win32ConsoleInputTranslator.SHIFT_PRESSED,
            ),
        )
        assertEquals("shift+enter", parseKey(shiftEnter))
        assertTrue(kb.matches(shiftEnter, "tui.editor.newline"))

        // Ctrl+Enter -> ctrl+enter
        val ctrlEnter = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_RETURN,
                uchar = '\n',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ),
        )
        assertEquals("ctrl+enter", parseKey(ctrlEnter))

        // Ctrl+J -> ctrl+j (universal newline fallback)
        val ctrlJ = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = 'J'.code,
                uchar = '\n',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ),
        )
        assertEquals("ctrl+j", parseKey(ctrlJ))
        assertTrue(kb.matches(ctrlJ, "tui.editor.newline"))

        // Ctrl+- -> ctrl+_ (editor undo)
        val ctrlMinus = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_OEM_MINUS,
                uchar = '\u0000',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ),
        )
        assertTrue(kb.matches(ctrlMinus, "tui.editor.undo"))

        // Ctrl+Backspace -> deleteWordBackward
        val ctrlBs = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = Win32ConsoleInputTranslator.VK_BACK,
                uchar = '\u007F',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ),
        )
        assertEquals("ctrl+backspace", parseKey(ctrlBs))
        assertTrue(kb.matches(ctrlBs, "tui.editor.deleteWordBackward"))

        // Ctrl+Shift+D -> ctrl+shift+d (does not collide with ctrl+d exit!)
        val ctrlShiftD = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = 'D'.code,
                uchar = '\u0004',
                controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED or Win32ConsoleInputTranslator.SHIFT_PRESSED,
            ),
        )
        assertEquals("ctrl+shift+d", parseKey(ctrlShiftD))

        // Ctrl+Home / Ctrl+End / Shift+PgUp
        assertEquals(
            "ctrl+home",
            parseKey(
                assertNotNull(
                    tr.translateKeyEvent(
                        keyDown = true,
                        keyCode = Win32ConsoleInputTranslator.VK_HOME,
                        uchar = '\u0000',
                        controlKeyState = Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
                    ),
                ),
            ),
        )
        assertEquals(
            "shift+pageup",
            parseKey(
                assertNotNull(
                    tr.translateKeyEvent(
                        keyDown = true,
                        keyCode = Win32ConsoleInputTranslator.VK_PRIOR,
                        uchar = '\u0000',
                        controlKeyState = Win32ConsoleInputTranslator.SHIFT_PRESSED,
                    ),
                ),
            ),
        )

        // European AltGr (RightAlt + LeftCtrl) produces literal printable char, not Alt/Ctrl shortcut
        val altGr = assertNotNull(
            tr.translateKeyEvent(
                keyDown = true,
                keyCode = 'Q'.code,
                uchar = '@',
                controlKeyState = Win32ConsoleInputTranslator.RIGHT_ALT_PRESSED or Win32ConsoleInputTranslator.LEFT_CTRL_PRESSED,
            ),
        )
        assertEquals("@", altGr)

        // Alt+Numpad delivers char on VK_MENU release
        assertEquals(
            "é",
            tr.translateKeyEvent(
                keyDown = false,
                keyCode = Win32ConsoleInputTranslator.VK_MENU,
                uchar = 'é',
                controlKeyState = 0,
            ),
        )

        // Classic conhost multi-line paste burst wraps cleanly into bracketed paste
        val pasteBatch = listOf(
            Win32ConsoleInputTranslator.KeyEvent(true, 'A'.code, 'a', 0),
            Win32ConsoleInputTranslator.KeyEvent(true, Win32ConsoleInputTranslator.VK_RETURN, '\r', 0),
            Win32ConsoleInputTranslator.KeyEvent(true, 'B'.code, 'b', 0),
        )
        val wrapped = tr.translateKeyBatch(pasteBatch)
        assertEquals("a\nb", extractBracketedPaste(wrapped))

        // Synthetic ConPTY VT bracketed paste passes through untouched to StdinBuffer,
        // including multi-batch (>64 record) pastes whose middle chunk has no ESC byte.
        val chunk1 = "$BRACKETED_PASTE_START\nline1\n".map { ch ->
            Win32ConsoleInputTranslator.KeyEvent(true, 0, ch, 0)
        }
        val chunk2 = "line2\rline3\r".map { ch ->
            Win32ConsoleInputTranslator.KeyEvent(true, if (ch == '\r') Win32ConsoleInputTranslator.VK_RETURN else 0, ch, 0)
        }
        val chunk3 = "line4$BRACKETED_PASTE_END".map { ch ->
            Win32ConsoleInputTranslator.KeyEvent(true, 0, ch, 0)
        }
        val receivedPastes = mutableListOf<String>()
        val sb = StdinBuffer(onPaste = { receivedPastes += it })
        sb.process(tr.translateKeyBatch(chunk1, alreadyInPaste = sb.isInPaste))
        assertTrue(sb.isInPaste)
        sb.process(tr.translateKeyBatch(chunk2, alreadyInPaste = sb.isInPaste))
        assertTrue(sb.isInPaste, "Middle chunk of active VT paste must not inject a premature end marker")
        sb.process(tr.translateKeyBatch(chunk3, alreadyInPaste = sb.isInPaste))
        assertEquals(listOf("\nline1\nline2\rline3\rline4"), receivedPastes)
    }

    @Test
    fun tuiSyncsMouseTrackingClearsStaleSelectionAndHonorsCapturesViewportInput() = runTest {
        val term = VirtualTerminal(columns = 60, rows = 12)
        val tui = TUI(terminal = term, mode = TuiMode.FULLSCREEN, scope = this)
        val lineComp = Text("alpha beta gamma")
        tui.setLayoutRoot(lineComp)

        tui.start()
        assertTrue(term.mouseTrackingEnabled, "Fullscreen start must notify terminal.setMouseTracking(true)")

        // Set selection on row 0; re-rendering unchanged content keeps selection alive
        tui.setSelection(TextSelection(anchorRow = 0, anchorCol = 0, focusRow = 0, focusCol = 4))
        tui.renderNow()
        assertNotNull(tui.getSelection())
        assertEquals("alpha", tui.extractSelectedText())

        // Mutate underlying content inside selected row (simulating streaming shift) -> stale selection auto-clears
        lineComp.setText("completely different streamed line")
        tui.renderNow()
        assertNull(tui.getSelection(), "Streaming content mutation inside selected row must invalidate stale selection")

        // capturesViewportInput contract on focused component and overlays
        assertFalse(tui.isViewportInputCaptured())
        val capturingFocus = object : Component {
            override val capturesViewportInput: Boolean = true
            override fun render(width: Int): List<String> = listOf("focused")
        }
        tui.setFocus(capturingFocus)
        assertTrue(tui.isViewportInputCaptured())
        tui.setFocus(null)
        assertFalse(tui.isViewportInputCaptured())

        val hudHandle = tui.showOverlay(Text("HUD"), OverlayOptions(nonCapturing = true))
        assertFalse(tui.isViewportInputCaptured(), "Non-capturing HUD overlay must not block viewport scrolling")
        hudHandle.hide()

        val modalHandle = tui.showOverlay(Text("Modal"), OverlayOptions(nonCapturing = false))
        assertTrue(tui.isViewportInputCaptured())
        tui.renderNow()
        assertNotNull(tui.getTopOverlayPlacement(), "Rendered overlay must record screen placement for mouse hit-testing")
        modalHandle.hide()
        tui.renderNow()
        assertNull(tui.getTopOverlayPlacement())

        // Mode switch & stop keep terminal.setMouseTracking in sync
        tui.setMode(TuiMode.REGULAR)
        assertFalse(term.mouseTrackingEnabled, "Switching to REGULAR must disable terminal mouse tracking")
        tui.setMode(TuiMode.FULLSCREEN)
        assertTrue(term.mouseTrackingEnabled, "Switching back to FULLSCREEN must re-enable terminal mouse tracking")
        tui.stop()
        assertFalse(term.mouseTrackingEnabled, "stop() must disable terminal mouse tracking")
    }

    @Test
    fun colorSupportDetectionAndAnsiColorDegradationWorkAcrossAllLevels() = runTest {
        assertEquals(
            TerminalColorSupport.NONE,
            detectTerminalColorSupport(noColorEnv = "1", colorTermEnv = "truecolor", termEnv = "xterm-256color"),
        )
        assertEquals(
            TerminalColorSupport.NONE,
            detectTerminalColorSupport(termEnv = "dumb"),
        )
        assertEquals(
            TerminalColorSupport.TRUECOLOR,
            detectTerminalColorSupport(colorTermEnv = "truecolor", termEnv = "xterm-256color"),
        )
        assertEquals(
            TerminalColorSupport.ANSI_256,
            detectTerminalColorSupport(termProgramEnv = "Apple_Terminal", termEnv = "xterm-256color"),
        )
        assertEquals(
            TerminalColorSupport.ANSI_16,
            detectTerminalColorSupport(isWindows = true, hasWindowsVtp = false),
        )
        assertEquals(
            TerminalColorSupport.TRUECOLOR,
            detectTerminalColorSupport(isWindows = true, wtSessionEnv = "wt-guid", hasWindowsVtp = true),
        )

        val richLine = AnsiColors.bold(AnsiColors.fgHex("#58A6FF") + "Hello" + AnsiColors.RESET) +
            " " + AnsiColors.bgHex("#181E29") + AnsiColors.inverse(" ") + AnsiColors.RESET +
            " " + AnsiColors.hyperlink("docs", "https://example.com")

        // TRUECOLOR is zero-allocation identity fast-path
        assertSame(richLine, adaptAnsiColorsForSupport(richLine, TerminalColorSupport.TRUECOLOR))

        // ANSI_256 eliminates all 24-bit `38;2;` / `48;2;` while emitting `38;5;` / `48;5;`
        val line256 = adaptAnsiColorsForSupport(richLine, TerminalColorSupport.ANSI_256)
        assertFalse("38;2;" in line256)
        assertFalse("48;2;" in line256)
        assertTrue("38;5;" in line256)
        assertTrue("48;5;" in line256)
        assertEquals(stripAnsi(richLine), stripAnsi(line256))

        // ANSI_16 eliminates both 24-bit and 256-color SGRs
        val line16 = adaptAnsiColorsForSupport(richLine, TerminalColorSupport.ANSI_16)
        assertFalse("38;" in line16)
        assertFalse("48;" in line16)
        assertEquals(stripAnsi(richLine), stripAnsi(line16))

        // NONE (`NO_COLOR`) strips fg/bg color codes but preserves bold (`\x1b[1m`), inverse (`\x1b[7m`), and OSC-8
        val lineNone = adaptAnsiColorsForSupport(richLine, TerminalColorSupport.NONE)
        assertFalse("38;" in lineNone)
        assertFalse("48;" in lineNone)
        assertTrue("\u001B[1m" in lineNone, "Bold structural emphasis should remain under NO_COLOR")
        assertTrue("\u001B[7m" in lineNone, "Inverse cursor emphasis should remain under NO_COLOR")
        assertTrue("\u001B]8;;https://example.com\u0007" in lineNone, "OSC-8 hyperlinks should remain intact")
        assertEquals(stripAnsi(richLine), stripAnsi(lineNone))

        // TUI honors terminal.colorSupport in fullscreen rendering
        val term256 = VirtualTerminal(columns = 40, rows = 6, colorSupport = TerminalColorSupport.ANSI_256)
        val tui = TUI(terminal = term256, mode = TuiMode.FULLSCREEN, scope = this)
        tui.setLayoutRoot(Text(AnsiColors.fgHex("#58A6FF") + "TrueColorText" + AnsiColors.RESET))
        tui.start()
        val rendered = term256.getRenderedLines().joinToString("\n")
        assertFalse("38;2;" in rendered, "TUI on ANSI_256 terminal must downgrade 24-bit SGR codes")
        assertTrue("38;5;" in rendered)
        tui.stop()
    }

    @Test
    fun stackAlignAndSingleLineTextBufferWorkCleanly() {
        // VStack cross-axis CENTER and END alignment
        val vCenter = VStack(align = StackAlign.CENTER).apply { add(Text("HI")) }
        val centerLines = renderLayoutFrame(vCenter, width = 10, height = 1).lines
        assertEquals(4, stripAnsi(centerLines[0]).indexOf("HI"))

        val vEnd = VStack(align = StackAlign.END).apply { add(Text("HI")) }
        val endLines = renderLayoutFrame(vEnd, width = 10, height = 1).lines
        assertEquals(8, stripAnsi(endLines[0]).indexOf("HI"))

        // HStack cross-axis END alignment
        val hEnd = HStack(gap = 0, align = StackAlign.END).apply {
            add(Text("L1\nL2\nL3"), basis = 4)
            add(Text("BOT"), basis = 4)
        }
        val hLines = renderLayoutFrame(hEnd, width = 8, height = 3).lines
        assertFalse("BOT" in stripAnsi(hLines[0]))
        assertTrue("BOT" in stripAnsi(hLines[2]))

        // SingleLineTextBuffer: bracketed paste, inline cursor edit, word delete, & horizontal viewport scroll
        val buf = SingleLineTextBuffer()
        val kb = KeybindingsManager()
        assertEquals(
            SingleLineTextBuffer.EditResult.CHANGED,
            buf.handleEditInput("${BRACKETED_PASTE_START}hello\nworld${BRACKETED_PASTE_END}", kb),
        )
        assertEquals("hello world", buf.value)

        // Move left 5 chars (to before 'world'), insert "brave "
        repeat(5) { buf.handleEditInput("\u001B[D", kb) }
        buf.handleEditInput("brave ", kb)
        assertEquals("hello brave world", buf.value)

        // Ctrl+W deletes word before cursor ("brave ")
        buf.handleEditInput("\u0017", kb)
        assertEquals("hello world", buf.value)

        // Delete forward removes 'w'
        buf.handleEditInput("\u001B[3~", kb)
        assertEquals("hello orld", buf.value)

        // Long string keeps cursor and newly typed suffix visible in narrow viewport
        buf.setValue("abcdefghijklmnopqrstuvwxyz0123456789")
        val view = stripAnsi(buf.renderViewport(maxWidth = 12))
        assertTrue("56789" in view, "Long query must scroll horizontally to keep cursor & tail visible: '$view'")
        assertTrue(visibleWidth(view) <= 12)
    }

    @Test
    fun win32MouseBatchCoalescesDragMovesAndDropsHoverEvents() {
        val tr = Win32ConsoleInputTranslator()
        assertTrue(tr.isIgnorableMouseRecord(buttonState = 0, eventFlags = Win32ConsoleInputTranslator.MOUSE_MOVED, mouseTrackingEnabled = true))
        assertTrue(tr.isIgnorableMouseRecord(buttonState = 1, eventFlags = Win32ConsoleInputTranslator.MOUSE_HWHEELED, mouseTrackingEnabled = true))
        assertTrue(tr.isIgnorableMouseRecord(buttonState = 1, eventFlags = 0, mouseTrackingEnabled = false))
        assertFalse(tr.isIgnorableMouseRecord(buttonState = 1, eventFlags = Win32ConsoleInputTranslator.MOUSE_MOVED, mouseTrackingEnabled = true))

        val batch = ArrayList<Win32ConsoleInputTranslator.MouseEventRecord>(60)
        // 20 hover moves -> must all be dropped
        repeat(20) { i ->
            batch.add(Win32ConsoleInputTranslator.MouseEventRecord(i, 3, 0, 0, Win32ConsoleInputTranslator.MOUSE_MOVED))
        }
        // Left button press
        batch.add(Win32ConsoleInputTranslator.MouseEventRecord(4, 5, Win32ConsoleInputTranslator.FROM_LEFT_1ST_BUTTON_PRESSED, 0, 0))
        // 30 rapid drag moves -> must collapse to ONLY the final coordinate (x = 50, y = 18)
        for (i in 1..30) {
            batch.add(
                Win32ConsoleInputTranslator.MouseEventRecord(
                    x = 20 + i,
                    y = if (i == 30) 18 else 6 + (i % 10),
                    buttonState = Win32ConsoleInputTranslator.FROM_LEFT_1ST_BUTTON_PRESSED,
                    controlKeyState = 0,
                    eventFlags = Win32ConsoleInputTranslator.MOUSE_MOVED,
                ),
            )
        }
        // Wheel down while dragging + release
        batch.add(Win32ConsoleInputTranslator.MouseEventRecord(50, 18, (-120) shl 16, 0, Win32ConsoleInputTranslator.MOUSE_WHEELED))
        batch.add(Win32ConsoleInputTranslator.MouseEventRecord(50, 18, 0, 0, 0))

        val seqs = tr.translateMouseBatch(batch, mouseTrackingEnabled = true)
        assertEquals(4, seqs.size, "Expected [press, coalesced-move, wheel, release], got $seqs")
        val ev0 = assertNotNull(parseMouseEvent(seqs[0]))
        val ev1 = assertNotNull(parseMouseEvent(seqs[1]))
        val ev2 = assertNotNull(parseMouseEvent(seqs[2]))
        val ev3 = assertNotNull(parseMouseEvent(seqs[3]))
        assertEquals(MouseEventKind.PRESS, ev0.kind)
        assertEquals(MouseEventKind.MOVE, ev1.kind)
        assertEquals(51, ev1.col)
        assertEquals(19, ev1.row)
        assertEquals(MouseEventKind.WHEEL_DOWN, ev2.kind)
        assertEquals(MouseEventKind.RELEASE, ev3.kind)
    }

    @Test
    fun virtualTerminalInputBatchCoalescesMultipleEventsIntoOneRender() = runTest {
        val vt = VirtualTerminal(columns = 60, rows = 10)
        val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
        val received = StringBuilder()
        val counter = object : Component {
            override fun render(width: Int): List<String> = listOf("count=${received.length} text=$received")
            override fun handleInput(data: String) { received.append(data) }
        }
        tui.setLayoutRoot(counter)
        tui.setFocus(counter)
        tui.start()
        vt.clearWrites()

        vt.sendInputBatch(List(25) { ('a' + (it % 26)).toString() })
        assertEquals(25, received.length)
        assertEquals(1, vt.writes.size, "Input batch must coalesce 25 events into a single rendered frame")
        assertTrue("count=25" in vt.plainScreenText())
        tui.stop()
    }

    @Test
    fun decstbmSinglePaneScrollAndSplitPaneLocalDiffMatchFullRedrawCellByCell() = runTest {
        // 1. Single-column fullscreen DECSTBM hardware scroll + scrollbar + CJK + overlay recovery
        run {
            val w = 50
            val h = 14
            val vt = VirtualTerminal(columns = w, rows = h)
            val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
            val history = ScrollHistory()
            for (i in 0 until 50) {
                val content = when (i % 3) {
                    0 -> AnsiColors.fgHex("#58A6FF") + "row-$i: 中文宽字符测试 ABCDEF" + AnsiColors.RESET
                    1 -> "row-$i: short"
                    else -> AnsiColors.bgHex("#181E29") + "row-$i: bg-filled-content-0123456789" + AnsiColors.RESET
                }
                history.addChild(Text(content))
            }
            val sv = ScrollView(child = history, follow = ScrollFollow.END, showScrollbar = true)
            val header = Text("HEADER-SINGLE")
            val footer = Text("FOOTER-SINGLE")
            val root = VStack().apply {
                add(header, grow = 0.0, shrink = 0.0)
                add(sv, basis = 0, grow = 1.0, minSize = 6)
                add(footer, grow = 0.0, shrink = 0.0)
            }
            tui.setLayoutRoot(root)
            tui.start()

            val screen = MiniVtScreen(w, h)
            fun replayAndAssert(stepName: String, expectDecstbm: Boolean = false) {
                val combined = vt.writes.joinToString("")
                vt.clearWrites()
                if (expectDecstbm) {
                    assertTrue(
                        "\u001B[2;13r" in combined,
                        "Step '$stepName' expected DECSTBM scroll region \\e[2;13r in:\n${combined.replace("\u001B", "\\e")}",
                    )
                }
                screen.feed(combined)
                val expected = vt.getRenderedLines().map { stripAnsi(it).trimEnd() }
                assertEquals(expected, screen.plainRows(), "Single-column VT mismatch after step '$stepName'")
            }

            replayAndAssert("initial")
            sv.scrollBy(-3); tui.renderNow(); replayAndAssert("scroll_up_3", expectDecstbm = true)
            sv.scrollBy(-3); tui.renderNow(); replayAndAssert("scroll_up_6", expectDecstbm = true)
            sv.scrollBy(2); tui.renderNow(); replayAndAssert("scroll_down_2", expectDecstbm = true)
            sv.scrollBy(4); tui.renderNow(); replayAndAssert("scroll_down_bottom", expectDecstbm = true)

            // Open & close overlay -> transition frame must NOT blindly scroll overlay pixels
            val ov = tui.showOverlay(Text("OVERLAY-BOX"), OverlayOptions(width = 20))
            tui.renderNow(); replayAndAssert("overlay_open")
            ov.hide()
            tui.renderNow(); replayAndAssert("overlay_close")
            sv.scrollBy(-4); tui.renderNow(); replayAndAssert("scroll_after_overlay_close", expectDecstbm = true)
            tui.stop()
        }

        // 2. Split-pane fullscreen region-local diff (zero \e[2K and zero unchanged Inspector retransmission)
        run {
            val w = 70
            val h = 14
            val vt = VirtualTerminal(columns = w, rows = h)
            val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
            val history = ScrollHistory()
            for (i in 0 until 50) {
                val content = when (i % 4) {
                    0 -> AnsiColors.fgHex("#58A6FF") + "L$i: 宽字符测试_WIDE_TEXT_0123456789" + AnsiColors.RESET
                    1 -> "L$i: tiny"
                    2 -> ""
                    else -> AnsiColors.bgHex("#181E29") + "L$i: BG_SURFACE_LINE_ABCDEFGHIJKL".padEnd(45, ' ') + AnsiColors.RESET
                }
                history.addChild(Text(content))
            }
            val sv = ScrollView(child = history, follow = ScrollFollow.END, showScrollbar = true)
            val leftPane = VStack().apply {
                add(Text("LEFT-HEADER"), grow = 0.0, shrink = 0.0)
                add(sv, basis = 0, grow = 1.0, minSize = 6)
            }
            val inspector = object : Component {
                private val rows = List(h) { r ->
                    AnsiColors.bgHex("#141923") + "│ INSPECTOR-R${r.toString().padStart(2, '0')}     " + AnsiColors.RESET
                }
                override fun render(width: Int): List<String> = rows
            }
            val splitRoot = HStack(gap = 0).apply {
                add(leftPane, basis = 0, grow = 1.0, minSize = 20)
                add(inspector, basis = 20, grow = 0.0, shrink = 0.0)
            }
            tui.setLayoutRoot(splitRoot)
            tui.start()

            val screen = MiniVtScreen(w, h)
            fun replaySplit(stepName: String, assertNoInspectorRetransmit: Boolean = false) {
                val combined = vt.writes.joinToString("")
                vt.clearWrites()
                if (assertNoInspectorRetransmit) {
                    assertFalse("\u001B[2K" in combined, "Step '$stepName' must not emit \\e[2K wiping unchanged Inspector")
                    assertFalse("INSPECTOR" in combined, "Step '$stepName' must transmit 0 bytes for unchanged Inspector")
                }
                screen.feed(combined)
                val expected = vt.getRenderedLines().map { stripAnsi(it).trimEnd() }
                assertEquals(expected, screen.plainRows(), "Split-pane VT mismatch after step '$stepName'")
            }

            replaySplit("split_initial")
            sv.scrollBy(-3); tui.renderNow(); replaySplit("split_up_3", assertNoInspectorRetransmit = true)
            sv.scrollBy(-4); tui.renderNow(); replaySplit("split_up_7", assertNoInspectorRetransmit = true)
            sv.scrollBy(2); tui.renderNow(); replaySplit("split_down_2", assertNoInspectorRetransmit = true)
            sv.scrollToStart(); tui.renderNow(); replaySplit("split_top", assertNoInspectorRetransmit = true)
            sv.scrollToEnd(); tui.renderNow(); replaySplit("split_bottom", assertNoInspectorRetransmit = true)
            tui.stop()
        }
    }
}

/**
 * Minimal pure-KMP VT100/xterm screen-buffer emulator used to prove cell-by-cell equivalence of
 * incremental rendering (`DECSTBM`, `LF`/`RI`, `CUP`, `ED2`, `EL0`/`EL2`, `ECH`, wide CJK cells).
 */
private class MiniVtScreen(private val width: Int, private val height: Int) {
    private val grid: Array<Array<String>> = Array(height) { Array(width) { " " } }
    private var curRow: Int = 0
    private var curCol: Int = 0
    private var marginTop: Int = 0
    private var marginBottom: Int = height - 1

    fun feed(stream: String) {
        var i = 0
        val len = stream.length
        while (i < len) {
            val ch = stream[i]
            if (ch == '\u001B') {
                if (i + 1 < len && stream[i + 1] == 'M') {
                    // RI (Reverse Index)
                    if (curRow == marginTop) {
                        scrollDownRegion()
                    } else if (curRow > 0) {
                        curRow--
                    }
                    i += 2
                    continue
                }
                val seqLen = ansiCodeLength(stream, i)
                if (seqLen > 0) {
                    handleEscape(stream, i, i + seqLen)
                    i += seqLen
                    continue
                }
                i++
                continue
            }
            if (ch == '\n') {
                if (curRow == marginBottom) {
                    scrollUpRegion()
                } else if (curRow < height - 1) {
                    curRow++
                }
                i++
                continue
            }
            if (ch == '\r') {
                curCol = 0
                i++
                continue
            }
            val step = codePointStep(stream, i)
            val cp = codePointAt(stream, i)
            val cw = codePointWidth(cp)
            val glyph = stream.substring(i, i + step)
            if (cw > 0 && curRow in 0 until height && curCol in 0 until width) {
                // Clear orphaned half if overwriting half of a prior wide glyph
                if (grid[curRow][curCol] == WIDE_CONT && curCol > 0) {
                    grid[curRow][curCol - 1] = " "
                }
                if (cw == 2) {
                    if (curCol + 1 < width) {
                        if (grid[curRow][curCol + 1] == WIDE_CONT && curCol + 2 < width) {
                            grid[curRow][curCol + 2] = " "
                        } else if (curCol + 2 < width && grid[curRow][curCol + 2] == WIDE_CONT) {
                            grid[curRow][curCol + 2] = " "
                        }
                        grid[curRow][curCol] = glyph
                        grid[curRow][curCol + 1] = WIDE_CONT
                        curCol += 2
                    } else {
                        grid[curRow][curCol] = " "
                        curCol = width
                    }
                } else {
                    if (curCol + 1 < width && grid[curRow][curCol + 1] == WIDE_CONT) {
                        grid[curRow][curCol + 1] = " "
                    }
                    grid[curRow][curCol] = glyph
                    curCol += 1
                }
            }
            i += step
        }
    }

    private fun handleEscape(str: String, start: Int, end: Int) {
        if (end - start < 3 || str[start + 1] != '[') return
        val finalCh = str[end - 1]
        val body = str.substring(start + 2, end - 1)
        if (body.startsWith("?")) return // DEC private modes (?2026, ?25, ?1049, ?1000, etc.)
        val params = if (body.isEmpty()) emptyList() else body.split(';').map { it.toIntOrNull() ?: 0 }
        when (finalCh) {
            'H', 'f' -> {
                val r = (params.getOrElse(0) { 1 }.coerceAtLeast(1)) - 1
                val c = (params.getOrElse(1) { 1 }.coerceAtLeast(1)) - 1
                curRow = r.coerceIn(0, height - 1)
                curCol = c.coerceIn(0, width - 1)
            }
            'J' -> {
                if ((params.getOrElse(0) { 0 }) == 2) {
                    for (r in 0 until height) for (c in 0 until width) grid[r][c] = " "
                }
            }
            'K' -> {
                val mode = params.getOrElse(0) { 0 }
                if (curRow in 0 until height) {
                    when (mode) {
                        0 -> {
                            if (curCol in 0 until width && grid[curRow][curCol] == WIDE_CONT && curCol > 0) {
                                grid[curRow][curCol - 1] = " "
                            }
                            for (c in curCol.coerceAtLeast(0) until width) grid[curRow][c] = " "
                        }
                        2 -> for (c in 0 until width) grid[curRow][c] = " "
                    }
                }
            }
            'X' -> {
                // ECH: erase N cells starting at cursor without moving cursor
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                if (curRow in 0 until height) {
                    val endCol = (curCol + count).coerceAtMost(width)
                    if (curCol in 0 until width && grid[curRow][curCol] == WIDE_CONT && curCol > 0) {
                        grid[curRow][curCol - 1] = " "
                    }
                    for (c in curCol.coerceAtLeast(0) until endCol) grid[curRow][c] = " "
                    if (endCol in 0 until width && grid[curRow][endCol] == WIDE_CONT) {
                        grid[curRow][endCol] = " "
                    }
                }
            }
            'r' -> {
                val top = (params.getOrElse(0) { 1 }.coerceAtLeast(1)) - 1
                val bot = (params.getOrElse(1) { height }.let { if (it <= 0) height else it }) - 1
                marginTop = top.coerceIn(0, height - 1)
                marginBottom = bot.coerceIn(marginTop, height - 1)
                curRow = 0
                curCol = 0
            }
        }
    }

    private fun scrollUpRegion() {
        for (r in marginTop until marginBottom) {
            grid[r] = grid[r + 1]
        }
        grid[marginBottom] = Array(width) { " " }
    }

    private fun scrollDownRegion() {
        for (r in marginBottom downTo marginTop + 1) {
            grid[r] = grid[r - 1]
        }
        grid[marginTop] = Array(width) { " " }
    }

    fun plainRows(): List<String> = List(height) { r ->
        val sb = StringBuilder(width)
        for (c in 0 until width) {
            val cell = grid[r][c]
            if (cell != WIDE_CONT) sb.append(cell)
        }
        sb.toString().trimEnd()
    }

    private companion object {
        const val WIDE_CONT = "\u0000"
    }
}
