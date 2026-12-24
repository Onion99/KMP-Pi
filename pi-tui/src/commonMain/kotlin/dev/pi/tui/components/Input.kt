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

/**
 * Reusable single-line text editing buffer shared by modal search bars, text prompts, and secret inputs.
 * Supports bracketed paste, grapheme-safe inline cursor movement, word deletion, line-start/end jumps,
 * and cursor-following horizontal viewport slicing so long queries never clip the active cursor.
 */
public class SingleLineTextBuffer(
    initialValue: String = "",
    public val secret: Boolean = false,
) {
    public enum class EditResult {
        IGNORED,
        MOVED,
        CHANGED,
    }

    public var value: String = initialValue
        private set

    public var cursor: Int = initialValue.length
        private set

    public fun isEmpty(): Boolean = value.isEmpty()
    public fun isNotEmpty(): Boolean = value.isNotEmpty()

    public fun clear(): Boolean {
        if (value.isEmpty() && cursor == 0) return false
        value = ""
        cursor = 0
        return true
    }

    public fun setValue(newValue: String) {
        value = newValue
        cursor = newValue.length
    }

    public fun insertText(raw: String): Boolean {
        val cleaned = if (secret) {
            raw.replace("\r", "").replace("\n", "").trim()
        } else {
            raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        }
        if (cleaned.isEmpty()) return false
        val safeCursor = cursor.coerceIn(0, value.length)
        value = value.substring(0, safeCursor) + cleaned + value.substring(safeCursor)
        cursor = safeCursor + cleaned.length
        return true
    }

    public fun handleEditInput(
        data: String,
        keybindings: KeybindingsManager = KeybindingsManager(),
        allowHorizontalArrows: Boolean = true,
        allowHomeEnd: Boolean = true,
    ): EditResult {
        extractBracketedPaste(data)?.let { pasted ->
            return if (insertText(pasted)) EditResult.CHANGED else EditResult.IGNORED
        }

        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()
        val safeCursor = cursor.coerceIn(0, value.length)
        cursor = safeCursor

        when {
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (safeCursor <= 0) return EditResult.IGNORED
                val prev = prevGraphemeStart(value, safeCursor)
                value = value.substring(0, prev) + value.substring(safeCursor)
                cursor = prev
                return EditResult.CHANGED
            }
            parsed == "delete" || "tui.editor.deleteForward" in actions -> {
                if (safeCursor >= value.length) return EditResult.IGNORED
                val next = nextGraphemeEnd(value, safeCursor)
                value = value.substring(0, safeCursor) + value.substring(next)
                return EditResult.CHANGED
            }
            "tui.editor.deleteWordBackward" in actions || parsed == "ctrl+w" || parsed == "alt+backspace" || parsed == "ctrl+backspace" -> {
                val start = findWordBackward(value, safeCursor)
                if (start >= safeCursor) return EditResult.IGNORED
                value = value.substring(0, start) + value.substring(safeCursor)
                cursor = start
                return EditResult.CHANGED
            }
            "tui.editor.deleteWordForward" in actions || parsed == "alt+d" -> {
                val end = findWordForward(value, safeCursor)
                if (end <= safeCursor) return EditResult.IGNORED
                value = value.substring(0, safeCursor) + value.substring(end)
                return EditResult.CHANGED
            }
            parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions -> {
                if (safeCursor <= 0) return EditResult.IGNORED
                value = value.substring(safeCursor)
                cursor = 0
                return EditResult.CHANGED
            }
            parsed == "ctrl+k" || "tui.editor.deleteToLineEnd" in actions -> {
                if (safeCursor >= value.length) return EditResult.IGNORED
                value = value.substring(0, safeCursor)
                return EditResult.CHANGED
            }
            allowHorizontalArrows && (parsed == "left" || "tui.editor.cursorLeft" in actions) -> {
                val next = prevGraphemeStart(value, safeCursor)
                if (next == safeCursor) return EditResult.IGNORED
                cursor = next
                return EditResult.MOVED
            }
            allowHorizontalArrows && (parsed == "right" || "tui.editor.cursorRight" in actions) -> {
                if (safeCursor >= value.length) return EditResult.IGNORED
                cursor = nextGraphemeEnd(value, safeCursor)
                return EditResult.MOVED
            }
            allowHorizontalArrows && ("tui.editor.wordLeft" in actions || parsed == "ctrl+left" || parsed == "alt+left") -> {
                val next = findWordBackward(value, safeCursor)
                if (next == safeCursor) return EditResult.IGNORED
                cursor = next
                return EditResult.MOVED
            }
            allowHorizontalArrows && ("tui.editor.wordRight" in actions || parsed == "ctrl+right" || parsed == "alt+right") -> {
                val next = findWordForward(value, safeCursor)
                if (next == safeCursor) return EditResult.IGNORED
                cursor = next
                return EditResult.MOVED
            }
            parsed == "ctrl+a" || (allowHomeEnd && (parsed == "home" || "tui.editor.lineStart" in actions)) -> {
                if (safeCursor == 0) return EditResult.IGNORED
                cursor = 0
                return EditResult.MOVED
            }
            parsed == "ctrl+e" || (allowHomeEnd && (parsed == "end" || "tui.editor.lineEnd" in actions)) -> {
                if (safeCursor == value.length) return EditResult.IGNORED
                cursor = value.length
                return EditResult.MOVED
            }
        }

        val printable = decodePrintableKey(data) ?: return EditResult.IGNORED
        value = value.substring(0, safeCursor) + printable + value.substring(safeCursor)
        cursor = safeCursor + printable.length
        return EditResult.CHANGED
    }

    /**
     * Renders a horizontally scrolled viewport of up to [maxWidth] cells keeping the cursor visible.
     */
    public fun renderViewport(
        maxWidth: Int,
        placeholder: String = "",
        valueStyle: (String) -> String = { it },
        placeholderStyle: (String) -> String = { AnsiColors.dim(it) },
        mutedStyle: (String) -> String = { AnsiColors.dim(it) },
    ): String {
        val avail = maxWidth.coerceAtLeast(2)
        if (value.isEmpty()) {
            val ph = if (placeholder.isNotEmpty()) {
                placeholderStyle(sliceByColumn(placeholder, 0, (avail - 1).coerceAtLeast(1), strict = true))
            } else {
                ""
            }
            return CURSOR_MARKER + renderFakeCursor(" ") + ph
        }
        if (secret) {
            val suffix = " (${value.length} chars)"
            val maskBudget = (avail - suffix.length - 1).coerceAtLeast(4)
            val masked = "•".repeat(value.length.coerceAtMost(maskBudget))
            return valueStyle(masked) + CURSOR_MARKER + renderFakeCursor(" ") + mutedStyle(suffix)
        }

        val safeCursor = cursor.coerceIn(0, value.length)
        val before = value.substring(0, safeCursor)
        val nextEnd = if (safeCursor < value.length) nextGraphemeEnd(value, safeCursor) else safeCursor
        val atCursor = if (nextEnd > safeCursor) value.substring(safeCursor, nextEnd) else " "
        val after = if (nextEnd < value.length) value.substring(nextEnd) else ""

        val cursorCol = visibleWidth(before)
        val cursorW = visibleWidth(atCursor).coerceAtLeast(1)
        val scrollStart = (cursorCol + cursorW - avail).coerceAtLeast(0)
        val visibleBefore = if (scrollStart < cursorCol) {
            sliceByColumn(before, scrollStart, cursorCol - scrollStart, strict = true)
        } else {
            ""
        }
        val usedBefore = visibleWidth(visibleBefore)
        val remainingAfter = (avail - usedBefore - cursorW).coerceAtLeast(0)
        val visibleCursor = if (usedBefore + cursorW <= avail) atCursor else " "
        val visibleAfter = if (remainingAfter > 0 && after.isNotEmpty()) {
            sliceByColumn(after, 0, remainingAfter, strict = true)
        } else {
            ""
        }
        val styledBefore = if (visibleBefore.isNotEmpty()) valueStyle(visibleBefore) else ""
        val styledAfter = if (visibleAfter.isNotEmpty()) valueStyle(visibleAfter) else ""
        return styledBefore + CURSOR_MARKER + renderFakeCursor(visibleCursor) + styledAfter
    }
}
