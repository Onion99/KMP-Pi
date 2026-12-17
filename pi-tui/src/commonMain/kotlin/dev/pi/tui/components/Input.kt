package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.core.Focusable
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.KillRing
import dev.pi.tui.input.UndoStack
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.extractBracketedPaste
import dev.pi.tui.input.findWordBackward
import dev.pi.tui.input.findWordForward
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.renderFakeCursor
import dev.pi.tui.util.sliceByColumn
import dev.pi.tui.util.visibleWidth

/**
 * Single-line focusable text input with horizontal cursor scrolling, Emacs kill ring, undo stack, and paste handling.
 */
public class Input(
    public var prompt: String = "> ",
    public var placeholder: String = "",
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    public var onSubmit: ((String) -> Unit)? = null,
    public var onChange: ((String) -> Unit)? = null,
) : Component, Focusable {
    override var focused: Boolean = false

    private data class Snapshot(val text: String, val cursor: Int)

    private var value: String = ""
    private var cursor: Int = 0
    private val killRing = KillRing()
    private val undoStack = UndoStack<Snapshot>()

    public fun getValue(): String = value

    public fun setValue(newValue: String) {
        value = newValue.replace("\r", "").replace("\n", " ")
        cursor = value.length
        onChange?.invoke(value)
    }

    private fun pushUndo() {
        undoStack.push(Snapshot(value, cursor))
    }

    override fun handleInput(data: String) {
        extractBracketedPaste(data)?.let { pasted ->
            val clean = pasted.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
            pushUndo()
            value = value.substring(0, cursor) + clean + value.substring(cursor)
            cursor += clean.length
            onChange?.invoke(value)
            return
        }

        val parsedKey = parseKey(data)
        val actions = if (parsedKey != null) keybindings.actionsForParsedKey(parsedKey) else emptySet()
        var handled = false
        if (actions.isNotEmpty()) {
            handled = true
            when {
                "tui.editor.submit" in actions -> onSubmit?.invoke(value)
                "tui.editor.backspace" in actions -> {
                    if (cursor > 0) {
                        pushUndo()
                        value = value.substring(0, cursor - 1) + value.substring(cursor)
                        cursor--
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.deleteForward" in actions -> {
                    if (cursor < value.length) {
                        pushUndo()
                        value = value.substring(0, cursor) + value.substring(cursor + 1)
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.deleteWordBackward" in actions -> {
                    val start = findWordBackward(value, cursor)
                    if (start < cursor) {
                        pushUndo()
                        killRing.push(value.substring(start, cursor), prepend = true)
                        value = value.substring(0, start) + value.substring(cursor)
                        cursor = start
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.deleteToLineStart" in actions -> {
                    if (cursor > 0) {
                        pushUndo()
                        killRing.push(value.substring(0, cursor), prepend = true)
                        value = value.substring(cursor)
                        cursor = 0
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.deleteToLineEnd" in actions -> {
                    if (cursor < value.length) {
                        pushUndo()
                        killRing.push(value.substring(cursor))
                        value = value.substring(0, cursor)
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.yank" in actions -> {
                    val yanked = killRing.peek() ?: return
                    pushUndo()
                    value = value.substring(0, cursor) + yanked + value.substring(cursor)
                    cursor += yanked.length
                    onChange?.invoke(value)
                }
                "tui.editor.undo" in actions -> {
                    val snap = undoStack.pop() ?: return
                    value = snap.text
                    cursor = snap.cursor.coerceIn(0, value.length)
                    onChange?.invoke(value)
                }
                "tui.editor.cursorLeft" in actions -> cursor = (cursor - 1).coerceAtLeast(0)
                "tui.editor.cursorRight" in actions -> cursor = (cursor + 1).coerceAtMost(value.length)
                "tui.editor.wordLeft" in actions -> cursor = findWordBackward(value, cursor)
                "tui.editor.wordRight" in actions -> cursor = findWordForward(value, cursor)
                "tui.editor.lineStart" in actions -> cursor = 0
                "tui.editor.lineEnd" in actions -> cursor = value.length
                else -> handled = false
            }
        }
        if (!handled) {
            val printable = decodePrintableKey(data) ?: return
            pushUndo()
            value = value.substring(0, cursor) + printable + value.substring(cursor)
            cursor += printable.length
            onChange?.invoke(value)
        }
    }

    override fun render(width: Int): List<String> {
        val promptW = visibleWidth(prompt)
        val available = (width - promptW).coerceAtLeast(1)
        if (value.isEmpty() && placeholder.isNotEmpty() && !focused) {
            return listOf(prompt + AnsiColors.dim(sliceByColumn(placeholder, 0, available)))
        }

        val before = value.substring(0, cursor)
        val atCursor = if (cursor < value.length) value[cursor].toString() else " "
        val after = if (cursor + 1 <= value.length) value.substring(cursor + 1) else ""

        val cursorCol = visibleWidth(before)
        val scrollStart = (cursorCol - available + 2).coerceAtLeast(0)
        val display = if (focused) {
            val renderedFull = before + CURSOR_MARKER + renderFakeCursor(atCursor) + after
            if (scrollStart == 0) renderedFull else sliceByColumn(renderedFull, scrollStart, available)
        } else {
            sliceByColumn(value, 0, available)
        }
        return listOf(prompt + display)
    }
}
