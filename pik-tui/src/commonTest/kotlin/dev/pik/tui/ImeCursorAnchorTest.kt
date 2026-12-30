package dev.pik.tui

import dev.pik.tui.components.Editor
import dev.pik.tui.components.Text
import dev.pik.tui.core.Component
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Terminals anchor IME composition/candidate windows to the hardware cursor even while it is hidden.
 * Every frame must therefore park the (hidden) cursor on the focused input, not after the last written row.
 */
class ImeCursorAnchorTest {

    private fun markerColumn(line: String): Int = visibleWidth(line.substring(0, line.indexOf(CURSOR_MARKER)))

    @Test
    fun fullscreenStreamingKeepsHiddenCursorOnEditor() = runTest {
        val vt = VirtualTerminal(columns = 60, rows = 16)
        val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
        val editor = Editor(tui = tui, scope = this).apply { setText("奶龙") }
        var streamed = "streaming 0"
        val root = object : Component {
            override fun render(width: Int): List<String> = listOf(streamed, "") + editor.render(width)
        }
        tui.setLayoutRoot(root)
        tui.setFocus(editor)
        tui.start()

        repeat(5) { i ->
            streamed = "streaming ${i + 1} 输出中"
            tui.renderNow()
            val editorLines = editor.render(60)
            val rowInEditor = editorLines.indexOfFirst { CURSOR_MARKER in it }
            val row = 2 + rowInEditor
            val col = markerColumn(editorLines[rowInEditor])
            val frame = vt.writes.last()
            assertTrue("\u001B[2K" in frame, "Frame $i should repaint the streamed row: $frame")
            assertTrue(
                frame.endsWith("\u001B[${row + 1};${col + 1}H\u001B[?25l\u001B[?2026l"),
                "Frame $i must park the hidden cursor on the editor at ${row + 1};${col + 1}: ${frame.takeLast(40)}",
            )
        }
        tui.stop()
    }

    @Test
    fun regularStreamingKeepsHiddenCursorOnEditor() = runTest {
        val vt = VirtualTerminal(columns = 60, rows = 16)
        val tui = TUI(terminal = vt, mode = TuiMode.REGULAR, scope = this)
        val stream = Text("streaming 0")
        val editor = Editor(tui = tui, scope = this).apply { setText("奶龙") }
        tui.addChild(stream)
        tui.addChild(editor)
        tui.setFocus(editor)
        tui.start()

        val editorLines = editor.render(60)
        val rowInEditor = editorLines.indexOfFirst { CURSOR_MARKER in it }
        val col = markerColumn(editorLines[rowInEditor])
        val editorRow = stream.render(60).size + rowInEditor

        repeat(5) { i ->
            stream.setText("streaming ${i + 1} 输出中")
            tui.renderNow()
            val frame = vt.writes.last()
            assertTrue("\u001B[2K" in frame, "Frame $i should repaint the streamed row: $frame")
            assertTrue(
                "\u001B[${editorRow}B" in frame,
                "Frame $i must move the hidden cursor down to the editor row: $frame",
            )
            assertTrue(
                frame.endsWith("\u001B[${col + 1}G\u001B[?25l\u001B[?2026l"),
                "Frame $i must park the hidden cursor at editor column ${col + 1}: ${frame.takeLast(40)}",
            )
        }
        tui.stop()
    }
}
