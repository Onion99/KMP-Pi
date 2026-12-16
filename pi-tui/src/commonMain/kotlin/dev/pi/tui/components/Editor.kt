package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.core.Focusable
import dev.pi.tui.core.TUI
import dev.pi.tui.input.AutocompleteItem
import dev.pi.tui.input.AutocompleteProvider
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.KillRing
import dev.pi.tui.input.UndoStack
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.extractBracketedPaste
import dev.pi.tui.input.findWordBackward
import dev.pi.tui.input.findWordForward
import dev.pi.tui.input.matchesKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.codePointAt
import dev.pi.tui.util.codePointStep
import dev.pi.tui.util.codePointWidth
import dev.pi.tui.util.renderFakeCursor
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

public data class EditorTheme(
    val borderColor: (String) -> String = { AnsiColors.fg256(240) + it + AnsiColors.RESET },
    val selectList: SelectListTheme = SelectListTheme(),
)

/**
 * Multi-line word-wrapped interactive editor with top/bottom borders, embedded status display,
 * large paste markers (`[paste #N +L lines]`), Emacs kill ring, undo stack, prompt history,
 * and async autocomplete dropdown.
 * Mirrors TS `@earendil-works/pi-tui` `components/editor.ts`.
 */
public open class Editor(
    private val tui: TUI? = null,
    public var theme: EditorTheme = EditorTheme(),
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    public var placeholder: String = "",
    public var onSubmit: ((String) -> Unit)? = null,
    public var onChange: ((String) -> Unit)? = null,
) : Component, Focusable {
    override var focused: Boolean = false
    override val capturesViewportInput: Boolean
        get() = isAutocompleteOpen()

    private data class EditorSnapshot(
        val lines: List<String>,
        val cursorLine: Int,
        val cursorCol: Int,
        val pastes: Map<Int, String>,
        val pasteCounter: Int,
    )

    private var lines = mutableListOf("")
    private var cursorLine = 0
    private var cursorCol = 0
    private val killRing = KillRing()
    private val undoStack = UndoStack<EditorSnapshot>()
    private val pastes = LinkedHashMap<Int, String>()
    private var pasteCounter = 0

    // Prompt history
    private val history = ArrayDeque<String>()
    private var historyIndex = -1
    private var historyDraft = ""

    // Autocomplete state
    private var autocompleteProvider: AutocompleteProvider? = null
    private var autocompleteList: SelectList? = null
    private var autocompletePrefix: String = ""
    private var autocompleteJob: Job? = null
    private var autocompleteRequestSeq: Long = 0L

    // Embedded top-border status text
    private var embeddedStatus: String? = null

    public fun setAutocompleteProvider(provider: AutocompleteProvider?) {
        autocompleteProvider = provider
    }

    public fun setEmbeddedStatus(status: String?) {
        embeddedStatus = status
        tui?.requestRender()
    }

    public fun isAutocompleteOpen(): Boolean = autocompleteList != null

    public fun closeAutocomplete() {
        autocompleteRequestSeq++
        autocompleteJob?.cancel()
        autocompleteJob = null
        autocompleteList = null
        autocompletePrefix = ""
    }

    public fun getText(): String = lines.joinToString("\n")

    public fun getExpandedText(): String {
        var text = getText()
        if (pastes.isEmpty()) return text
        for ((id, content) in pastes) {
            val regex = Regex("\\[paste #$id [^\\]]+\\]")
            text = text.replace(regex) { content }
        }
        return text
    }

    public fun setText(text: String) {
        val norm = text.replace("\r\n", "\n").replace('\r', '\n')
        lines = norm.split('\n').toMutableList().ifEmpty { mutableListOf("") }
        cursorLine = lines.lastIndex
        cursorCol = lines[cursorLine].length
        pastes.clear()
        historyIndex = -1
        closeAutocomplete()
        onChange?.invoke(getText())
    }

    public fun clear() {
        setText("")
    }

    public fun addToHistory(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (history.lastOrNull() != trimmed) {
            history.addLast(trimmed)
            if (history.size > 200) history.removeFirst()
        }
        historyIndex = -1
    }

    private fun pushUndo() {
        undoStack.push(
            EditorSnapshot(
                lines = lines.toList(),
                cursorLine = cursorLine,
                cursorCol = cursorCol,
                pastes = LinkedHashMap(pastes),
                pasteCounter = pasteCounter,
            ),
        )
    }

    override fun handleInput(data: String) {
        // 1. Handle bracketed paste
        extractBracketedPaste(data)?.let { pasted ->
            handlePaste(pasted)
            return
        }

        // 2. Active autocomplete dropdown captures navigation / confirm / cancel
        val ac = autocompleteList
        if (ac != null) {
            if (matchesKey(data, "escape")) {
                closeAutocomplete()
                return
            }
            if (keybindings.matches(data, "tui.select.up") ||
                keybindings.matches(data, "tui.select.down") ||
                keybindings.matches(data, "tui.select.pageUp") ||
                keybindings.matches(data, "tui.select.pageDown")
            ) {
                ac.handleInput(data)
                return
            }
            if (keybindings.matches(data, "tui.editor.tab") || keybindings.matches(data, "tui.select.confirm")) {
                val chosen = ac.getSelectedItem()
                if (chosen != null) {
                    applyAutocompleteItem(chosen)
                    return
                }
            }
        }

        // 3. Editor actions
        when {
            keybindings.matches(data, "tui.editor.tab") -> {
                triggerAutocomplete(force = true)
            }
            keybindings.matches(data, "tui.editor.newline") -> {
                insertNewline()
            }
            keybindings.matches(data, "tui.editor.submit") -> {
                // Backslash + Enter inserts a literal newline
                val cur = lines[cursorLine]
                if (cursorCol > 0 && cur[cursorCol - 1] == '\\') {
                    pushUndo()
                    lines[cursorLine] = cur.substring(0, cursorCol - 1) + cur.substring(cursorCol)
                    cursorCol--
                    insertNewline()
                } else {
                    val expanded = getExpandedText()
                    closeAutocomplete()
                    onSubmit?.invoke(expanded)
                }
            }
            keybindings.matches(data, "tui.editor.backspace") -> deleteBackward()
            keybindings.matches(data, "tui.editor.deleteForward") -> deleteForward()
            keybindings.matches(data, "tui.editor.deleteWordBackward") -> deleteWordBackward()
            keybindings.matches(data, "tui.editor.deleteToLineStart") -> deleteToLineStart()
            keybindings.matches(data, "tui.editor.deleteToLineEnd") -> deleteToLineEnd()
            keybindings.matches(data, "tui.editor.yank") -> yank()
            keybindings.matches(data, "tui.editor.undo") -> undo()
            keybindings.matches(data, "tui.editor.cursorLeft") -> moveLeft()
            keybindings.matches(data, "tui.editor.cursorRight") -> moveRight()
            keybindings.matches(data, "tui.editor.cursorUp") -> moveUpOrHistory()
            keybindings.matches(data, "tui.editor.cursorDown") -> moveDownOrHistory()
            keybindings.matches(data, "tui.editor.wordLeft") -> {
                cursorCol = findWordBackward(lines[cursorLine], cursorCol)
            }
            keybindings.matches(data, "tui.editor.wordRight") -> {
                cursorCol = findWordForward(lines[cursorLine], cursorCol)
            }
            keybindings.matches(data, "tui.editor.lineStart") -> cursorCol = 0
            keybindings.matches(data, "tui.editor.lineEnd") -> cursorCol = lines[cursorLine].length
            else -> {
                val printable = decodePrintableKey(data) ?: return
                insertText(printable)
            }
        }
    }

    private fun handlePaste(rawPasted: String) {
        val norm = rawPasted.replace("\r\n", "\n").replace('\r', '\n')
        val pasteLines = norm.split('\n')
        if (pasteLines.size > 10 || norm.length > 1000) {
            pushUndo()
            val id = ++pasteCounter
            pastes[id] = norm
            val marker = if (pasteLines.size > 1) {
                "[paste #$id +${pasteLines.size} lines]"
            } else {
                "[paste #$id ${norm.length} chars]"
            }
            insertInline(marker)
            onChange?.invoke(getText())
            return
        }
        pushUndo()
        val cur = lines[cursorLine]
        val before = cur.substring(0, cursorCol)
        val after = cur.substring(cursorCol)
        if (pasteLines.size == 1) {
            lines[cursorLine] = before + pasteLines[0] + after
            cursorCol += pasteLines[0].length
        } else {
            lines[cursorLine] = before + pasteLines.first()
            for (i in 1 until pasteLines.lastIndex) {
                lines.add(cursorLine + i, pasteLines[i])
            }
            lines.add(cursorLine + pasteLines.lastIndex, pasteLines.last() + after)
            cursorLine += pasteLines.lastIndex
            cursorCol = pasteLines.last().length
        }
        onChange?.invoke(getText())
    }

    private fun insertText(text: String) {
        pushUndo()
        insertInline(text)
        onChange?.invoke(getText())
        maybeTriggerAutocomplete()
    }

    private fun insertInline(text: String) {
        val cur = lines[cursorLine]
        lines[cursorLine] = cur.substring(0, cursorCol) + text + cur.substring(cursorCol)
        cursorCol += text.length
    }

    private fun insertNewline() {
        pushUndo()
        val cur = lines[cursorLine]
        val before = cur.substring(0, cursorCol)
        val after = cur.substring(cursorCol)
        lines[cursorLine] = before
        lines.add(cursorLine + 1, after)
        cursorLine++
        cursorCol = 0
        closeAutocomplete()
        onChange?.invoke(getText())
    }

    private fun deleteBackward() {
        if (cursorCol > 0) {
            pushUndo()
            val cur = lines[cursorLine]
            val prevCol = prevCodePointIndex(cur, cursorCol)
            lines[cursorLine] = cur.substring(0, prevCol) + cur.substring(cursorCol)
            cursorCol = prevCol
            onChange?.invoke(getText())
            maybeTriggerAutocomplete()
        } else if (cursorLine > 0) {
            pushUndo()
            val currentText = lines.removeAt(cursorLine)
            cursorLine--
            cursorCol = lines[cursorLine].length
            lines[cursorLine] = lines[cursorLine] + currentText
            onChange?.invoke(getText())
        }
    }

    private fun deleteForward() {
        val cur = lines[cursorLine]
        if (cursorCol < cur.length) {
            pushUndo()
            val nextCol = cursorCol + codePointStep(cur, cursorCol)
            lines[cursorLine] = cur.substring(0, cursorCol) + cur.substring(nextCol)
            onChange?.invoke(getText())
        } else if (cursorLine < lines.lastIndex) {
            pushUndo()
            val next = lines.removeAt(cursorLine + 1)
            lines[cursorLine] = cur + next
            onChange?.invoke(getText())
        }
    }

    private fun deleteWordBackward() {
        val cur = lines[cursorLine]
        val start = findWordBackward(cur, cursorCol)
        if (start < cursorCol) {
            pushUndo()
            killRing.push(cur.substring(start, cursorCol), prepend = true)
            lines[cursorLine] = cur.substring(0, start) + cur.substring(cursorCol)
            cursorCol = start
            onChange?.invoke(getText())
        }
    }

    private fun deleteToLineStart() {
        if (cursorCol == 0) return
        pushUndo()
        val cur = lines[cursorLine]
        killRing.push(cur.substring(0, cursorCol), prepend = true)
        lines[cursorLine] = cur.substring(cursorCol)
        cursorCol = 0
        onChange?.invoke(getText())
    }

    private fun deleteToLineEnd() {
        val cur = lines[cursorLine]
        if (cursorCol >= cur.length) return
        pushUndo()
        killRing.push(cur.substring(cursorCol))
        lines[cursorLine] = cur.substring(0, cursorCol)
        onChange?.invoke(getText())
    }

    private fun yank() {
        val text = killRing.peek() ?: return
        pushUndo()
        insertInline(text)
        onChange?.invoke(getText())
    }

    private fun undo() {
        val snap = undoStack.pop() ?: return
        lines = snap.lines.toMutableList()
        cursorLine = snap.cursorLine.coerceIn(0, lines.lastIndex)
        cursorCol = snap.cursorCol.coerceIn(0, lines[cursorLine].length)
        pastes.clear()
        pastes.putAll(snap.pastes)
        pasteCounter = snap.pasteCounter
        onChange?.invoke(getText())
    }

    private fun moveLeft() {
        if (cursorCol > 0) {
            cursorCol = prevCodePointIndex(lines[cursorLine], cursorCol)
        } else if (cursorLine > 0) {
            cursorLine--
            cursorCol = lines[cursorLine].length
        }
    }

    private fun moveRight() {
        val cur = lines[cursorLine]
        if (cursorCol < cur.length) {
            cursorCol += codePointStep(cur, cursorCol)
        } else if (cursorLine < lines.lastIndex) {
            cursorLine++
            cursorCol = 0
        }
    }

    private fun prevCodePointIndex(line: String, index: Int): Int {
        if (index <= 0) return 0
        return if (index >= 2 && line[index - 1].isLowSurrogate() && line[index - 2].isHighSurrogate()) {
            index - 2
        } else {
            index - 1
        }
    }

    private fun moveUpOrHistory() {
        if (cursorLine > 0) {
            cursorLine--
            cursorCol = cursorCol.coerceAtMost(lines[cursorLine].length)
            return
        }
        if (history.isEmpty()) return
        if (historyIndex == -1) {
            historyDraft = getText()
            historyIndex = history.lastIndex
        } else if (historyIndex > 0) {
            historyIndex--
        }
        val entry = history[historyIndex]
        lines = entry.split('\n').toMutableList()
        cursorLine = lines.lastIndex
        cursorCol = lines[cursorLine].length
        onChange?.invoke(getText())
    }

    private fun moveDownOrHistory() {
        if (cursorLine < lines.lastIndex) {
            cursorLine++
            cursorCol = cursorCol.coerceAtMost(lines[cursorLine].length)
            return
        }
        if (historyIndex == -1) return
        if (historyIndex < history.lastIndex) {
            historyIndex++
            val entry = history[historyIndex]
            lines = entry.split('\n').toMutableList()
        } else {
            historyIndex = -1
            lines = historyDraft.split('\n').toMutableList().ifEmpty { mutableListOf("") }
        }
        cursorLine = lines.lastIndex
        cursorCol = lines[cursorLine].length
        onChange?.invoke(getText())
    }

    private fun maybeTriggerAutocomplete() {
        val cur = lines[cursorLine].substring(0, cursorCol)
        val shouldTrigger = (cursorLine == 0 && cur.startsWith("/")) ||
            cur.lastIndexOf('@').let { idx -> idx >= 0 && (idx == 0 || cur[idx - 1].isWhitespace()) }
        if (shouldTrigger) {
            triggerAutocomplete(force = false)
        } else {
            closeAutocomplete()
        }
    }

    public fun triggerAutocomplete(force: Boolean = false) {
        val provider = autocompleteProvider ?: return
        autocompleteJob?.cancel()
        val requestId = ++autocompleteRequestSeq
        val snapLines = lines.toList()
        val snapLine = cursorLine
        val snapCol = cursorCol
        autocompleteJob = scope.launch {
            val res = runCatching { provider.getSuggestions(snapLines, snapLine, snapCol, force) }.getOrNull()
            if (requestId != autocompleteRequestSeq) return@launch
            if (res == null || res.items.isEmpty()) {
                autocompleteList = null
                autocompletePrefix = ""
            } else {
                autocompletePrefix = res.prefix
                autocompleteList = SelectList(
                    items = res.items.map { SelectItem(it.value, it.label, it.description) },
                    maxVisible = 6,
                    theme = theme.selectList,
                    keybindings = keybindings,
                )
            }
            tui?.requestRender()
        }
    }

    private fun applyAutocompleteItem(selected: SelectItem) {
        val provider = autocompleteProvider ?: return
        pushUndo()
        val applied = provider.applyCompletion(
            lines = lines.toList(),
            cursorLine = cursorLine,
            cursorCol = cursorCol,
            item = AutocompleteItem(selected.value, selected.label, selected.description),
            prefix = autocompletePrefix,
        )
        lines = applied.lines.toMutableList()
        cursorLine = applied.cursorLine.coerceIn(0, lines.lastIndex)
        cursorCol = applied.cursorCol.coerceIn(0, lines[cursorLine].length)
        closeAutocomplete()
        onChange?.invoke(getText())
    }

    override fun render(width: Int): List<String> {
        val contentWidth = (width - 2).coerceAtLeast(4)
        val visualRows = buildVisualRows(contentWidth)
        val maxVisibleRows = ((tui?.terminal?.rows ?: 24) * 3 / 10).coerceAtLeast(5)
        val cursorVisualRow = visualRows.indexOfFirst { it.hasCursor }.coerceAtLeast(0)
        val scrollTop = (cursorVisualRow - maxVisibleRows + 1).coerceAtLeast(0)
            .coerceAtMost((visualRows.size - maxVisibleRows).coerceAtLeast(0))
        val slice = visualRows.drop(scrollTop).take(maxVisibleRows)
        val aboveCount = scrollTop
        val belowCount = (visualRows.size - (scrollTop + slice.size)).coerceAtLeast(0)

        val out = mutableListOf<String>()
        out += renderTopBorder(width, aboveCount)
        if (lines.size == 1 && lines[0].isEmpty() && placeholder.isNotEmpty() && !focused) {
            out += " " + AnsiColors.dim(truncateToWidth(placeholder, contentWidth))
        } else {
            for (row in slice) {
                out += " " + row.text
            }
        }
        out += renderBottomBorder(width, belowCount)

        autocompleteList?.let { ac ->
            out.addAll(ac.render(width))
        }
        return out
    }

    protected open fun renderTopBorder(width: Int, aboveCount: Int): String {
        val status = embeddedStatus?.takeIf { it.isNotBlank() }
        val overflow = if (aboveCount > 0) " ↑ $aboveCount more " else ""
        val label = buildString {
            if (status != null) append(" $status ")
            if (overflow.isNotEmpty()) append(overflow)
        }
        if (label.isEmpty()) return theme.borderColor("─".repeat(width))
        val labelW = visibleWidth(label)
        val rightFill = (width - labelW - 2).coerceAtLeast(0)
        return theme.borderColor("──") + label + theme.borderColor("─".repeat(rightFill))
    }

    protected open fun renderBottomBorder(width: Int, belowCount: Int): String {
        if (belowCount <= 0) return theme.borderColor("─".repeat(width))
        val tag = " ↓ $belowCount more "
        val rightFill = (width - visibleWidth(tag) - 2).coerceAtLeast(0)
        return theme.borderColor("──") + AnsiColors.dim(tag) + theme.borderColor("─".repeat(rightFill))
    }

    private data class VisualRow(val text: String, val hasCursor: Boolean)

    private fun buildVisualRows(contentWidth: Int): List<VisualRow> {
        val rows = mutableListOf<VisualRow>()
        for (lineIdx in lines.indices) {
            val line = lines[lineIdx]
            val isCursorLine = lineIdx == cursorLine
            if (line.isEmpty()) {
                val rendered = if (isCursorLine && focused) CURSOR_MARKER + renderFakeCursor(" ") else ""
                rows += VisualRow(rendered, isCursorLine)
                continue
            }
            // Slice logical line into chunks fitting contentWidth without per-char String allocations
            var pos = 0
            while (pos < line.length) {
                val startPos = pos
                var w = 0
                while (pos < line.length) {
                    val step = codePointStep(line, pos)
                    val chW = codePointWidth(codePointAt(line, pos))
                    if (w + chW > contentWidth && pos > startPos) break
                    w += chW
                    pos += step
                }
                val endPos = pos
                val cursorInChunk = isCursorLine && (
                    cursorCol in startPos until endPos ||
                        (cursorCol == line.length && endPos == line.length)
                    )
                val rendered = if (cursorInChunk && focused) {
                    val localCol = (cursorCol - startPos).coerceIn(0, endPos - startPos)
                    val chunk = line.substring(startPos, endPos)
                    val before = chunk.substring(0, localCol)
                    val atStep = if (localCol < chunk.length) codePointStep(chunk, localCol) else 0
                    val at = if (atStep > 0) chunk.substring(localCol, localCol + atStep) else " "
                    val afterStart = (localCol + atStep).coerceAtMost(chunk.length)
                    val after = if (afterStart < chunk.length) chunk.substring(afterStart) else ""
                    before + CURSOR_MARKER + renderFakeCursor(at) + after
                } else {
                    line.substring(startPos, endPos)
                }
                rows += VisualRow(rendered, cursorInChunk)
            }
        }
        return rows.ifEmpty { listOf(VisualRow("", true)) }
    }
}
