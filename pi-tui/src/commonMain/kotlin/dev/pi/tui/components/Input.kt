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
import dev.pi.tui.util.nextGraphemeEnd
import dev.pi.tui.util.prevGraphemeStart
import dev.pi.tui.util.renderFakeCursor
import dev.pi.tui.util.sliceByColumn
import dev.pi.tui.util.visibleWidth

/**
 * Single-line focusable text input with grapheme-safe horizontal cursor scrolling,
 * Emacs kill ring (`Ctrl+Y`/`Alt+Y`/`Alt+D`), undo stack, and bracketed paste handling.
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
    private var lastActionWasYank: Boolean = false
    private var lastYankStart: Int = 0
    private var lastYankEnd: Int = 0

    public fun getValue(): String = value

    public fun setValue(newValue: String) {
        value = newValue.replace("\r", "").replace("\n", " ")
        cursor = value.length
        lastActionWasYank = false
        onChange?.invoke(value)
    }

    private fun pushUndo() {
        undoStack.push(Snapshot(value, cursor))
    }

    override fun handleInput(data: String) {
        extractBracketedPaste(data)?.let { pasted ->
            val clean = pasted.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
            pushUndo()
            lastActionWasYank = false
            value = value.substring(0, cursor) + clean + value.substring(cursor)
            cursor += clean.length
            onChange?.invoke(value)
            return
        }

        val parsedKey = parseKey(data)
        val actions = if (parsedKey != null) keybindings.actionsForParsedKey(parsedKey) else emptySet()
        var handled = false
        var wasYankAction = false
        if (actions.isNotEmpty()) {
            handled = true
            when {
                "tui.editor.submit" in actions -> onSubmit?.invoke(value)
                "tui.editor.backspace" in actions -> {
                    if (cursor > 0) {
                        pushUndo()
                        val prev = prevGraphemeStart(value, cursor)
                        value = value.substring(0, prev) + value.substring(cursor)
                        cursor = prev
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.deleteForward" in actions -> {
                    if (cursor < value.length) {
                        pushUndo()
                        val next = nextGraphemeEnd(value, cursor)
                        value = value.substring(0, cursor) + value.substring(next)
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
                "tui.editor.deleteWordForward" in actions -> {
                    val end = findWordForward(value, cursor)
                    if (end > cursor) {
                        pushUndo()
                        killRing.push(value.substring(cursor, end))
                        value = value.substring(0, cursor) + value.substring(end)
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
                    lastYankStart = cursor
                    value = value.substring(0, cursor) + yanked + value.substring(cursor)
                    cursor += yanked.length
                    lastYankEnd = cursor
                    wasYankAction = true
                    onChange?.invoke(value)
                }
                "tui.editor.yankPop" in actions -> {
                    if (lastActionWasYank && lastYankStart in 0..lastYankEnd && lastYankEnd <= value.length) {
                        killRing.rotate()
                        val yanked = killRing.peek() ?: return
                        pushUndo()
                        value = value.substring(0, lastYankStart) + yanked + value.substring(lastYankEnd)
                        cursor = lastYankStart + yanked.length
                        lastYankEnd = cursor
                        wasYankAction = true
                        onChange?.invoke(value)
                    }
                }
                "tui.editor.undo" in actions -> {
                    val snap = undoStack.pop() ?: return
                    value = snap.text
                    cursor = snap.cursor.coerceIn(0, value.length)
                    onChange?.invoke(value)
                }
                "tui.editor.cursorLeft" in actions -> cursor = prevGraphemeStart(value, cursor)
                "tui.editor.cursorRight" in actions -> {
                    if (cursor < value.length) cursor = nextGraphemeEnd(value, cursor)
                }
                "tui.editor.wordLeft" in actions -> cursor = findWordBackward(value, cursor)
                "tui.editor.wordRight" in actions -> cursor = findWordForward(value, cursor)
                "tui.editor.lineStart" in actions -> cursor = 0
                "tui.editor.lineEnd" in actions -> cursor = value.length
                else -> handled = false
            }
        }
        lastActionWasYank = wasYankAction
        if (!handled) {
            val printable = decodePrintableKey(data) ?: return
            pushUndo()
            value = value.substring(0, cursor) + printable + value.substring(cursor)
            cursor += printable.length
            onChange?.invoke(value)
        }
    }

    override fun render(width: Int): List<String> {
        if (width <= 0) return listOf("")
        val promptW = visibleWidth(prompt)
        val effectivePrompt = if (width > promptW) prompt else ""
        val effectivePromptW = if (effectivePrompt.isEmpty()) 0 else promptW
        val available = (width - effectivePromptW).coerceAtLeast(1)
        if (value.isEmpty() && placeholder.isNotEmpty() && !focused) {
            return listOf(effectivePrompt + AnsiColors.dim(sliceByColumn(placeholder, 0, available, strict = true)))
        }

        val safeCursor = cursor.coerceIn(0, value.length)
        val before = value.substring(0, safeCursor)
        val nextEnd = if (safeCursor < value.length) nextGraphemeEnd(value, safeCursor) else safeCursor
        val atCursor = if (nextEnd > safeCursor) value.substring(safeCursor, nextEnd) else " "
        val after = if (nextEnd < value.length) value.substring(nextEnd) else ""

        if (!focused) {
            return listOf(effectivePrompt + sliceByColumn(value, 0, available, strict = true))
        }

        val cursorCol = visibleWidth(before)
        val cursorW = visibleWidth(atCursor).coerceAtLeast(1)
        val scrollStart = (cursorCol + cursorW - available).coerceAtLeast(0)
        val visibleBefore = if (scrollStart < cursorCol) {
            sliceByColumn(before, scrollStart, cursorCol - scrollStart, strict = true)
        } else {
            ""
        }
        val usedBefore = visibleWidth(visibleBefore)
        val remainingAfterCursor = (available - usedBefore - cursorW).coerceAtLeast(0)
        val visibleCursor = if (usedBefore + cursorW <= available) atCursor else " "
        val visibleAfter = if (remainingAfterCursor > 0 && after.isNotEmpty()) {
            sliceByColumn(after, 0, remainingAfterCursor, strict = true)
        } else {
            ""
        }
        val display = visibleBefore + CURSOR_MARKER + renderFakeCursor(visibleCursor) + visibleAfter
        return listOf(effectivePrompt + display)
    }
}
