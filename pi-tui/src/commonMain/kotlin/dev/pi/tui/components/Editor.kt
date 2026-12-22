package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.core.Focusable
import dev.pi.tui.core.TUI
import dev.pi.tui.core.TuiLock
import dev.pi.tui.core.createTuiLock
import dev.pi.tui.input.AutocompleteItem
import dev.pi.tui.input.AutocompleteProvider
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
import dev.pi.tui.util.codePointStep
import dev.pi.tui.util.graphemeWidth
import dev.pi.tui.util.nextGraphemeEnd
import dev.pi.tui.util.padToWidth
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
    val borderStyle: BorderStyle = BorderStyle.NONE,
    val surfaceBg: ((String) -> String)? = null,
    val promptPrefix: String = "",
    val placeholderStyle: (String) -> String = { AnsiColors.dim(it) },
    val autocompleteAbove: Boolean = false,
    val autocompleteBg: ((String) -> String)? = null,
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
    private var keybindings: KeybindingsManager = KeybindingsManager(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    public var placeholder: String = "",
    public var onSubmit: ((String) -> Unit)? = null,
    public var onChange: ((String) -> Unit)? = null,
    public var onExternalEditor: (() -> Unit)? = null,
) : Component, Focusable {
    // Leaf lock guarding editor buffer, autocomplete, and status state (never acquire TUI lock inside).
    private val stateLock: TuiLock = createTuiLock()

    override var focused: Boolean = false
        get() = stateLock.withLock { field }
        set(value) {
            stateLock.withLock {
                if (field != value) {
                    field = value
                    renderVersion++
                    cachedLines = null
                }
            }
        }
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
    private var lastEditWasWordChar = false
    private val pastes = LinkedHashMap<Int, String>()
    private var pasteCounter = 0

    // Per-line wrap cache: unchanged lines reuse spans and String chunks across edits and cursor movement
    private class CachedLineWrap(
        val spans: IntArray,
        val plainChunks: List<String>,
    )
    private var wrapCacheWidth: Int = -1
    private var lastContentWidth: Int = 78
    private val wrapCacheByLine = HashMap<String, CachedLineWrap>()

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
    private var embeddedStatusRight: String? = null
    public var idleStatusRightProvider: ((width: Int) -> String?)? = null

    // Versioned render cache: avoids re-wrapping and re-allocating editor lines while assistant streams
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxRows: Int = -1
    private var cachedVersion: Long = -1L
    private var cachedTheme: EditorTheme? = null
    private var cachedPlaceholder: String? = null
    private var cachedLines: List<String>? = null

    public fun setAutocompleteProvider(provider: AutocompleteProvider?) {
        stateLock.withLock {
            autocompleteProvider = provider
        }
    }

    public fun setKeybindings(next: KeybindingsManager) {
        stateLock.withLock {
            keybindings = next
        }
    }

    public fun setEmbeddedStatus(status: String?, rightHint: String? = null) {
        stateLock.withLock {
            if (embeddedStatus != status || embeddedStatusRight != rightHint) {
                embeddedStatus = status
                embeddedStatusRight = rightHint
                renderVersion++
                cachedLines = null
            }
        }
        tui?.requestRender()
    }

    override fun invalidate() {
        stateLock.withLock {
            renderVersion++
            cachedLines = null
        }
    }

    public fun isAutocompleteOpen(): Boolean = stateLock.withLock { autocompleteList != null }

    public fun closeAutocomplete() {
        stateLock.withLock {
            closeAutocompleteLocked()
        }
    }

    private fun closeAutocompleteLocked() {
        autocompleteRequestSeq++
        autocompleteJob?.cancel()
        autocompleteJob = null
        if (autocompleteList != null || autocompletePrefix.isNotEmpty()) {
            autocompleteList = null
            autocompletePrefix = ""
            renderVersion++
            cachedLines = null
        }
    }

    public fun getText(): String = stateLock.withLock { lines.joinToString("\n") }

    public fun getExpandedText(): String = stateLock.withLock { getExpandedTextLocked() }

    private fun getExpandedTextLocked(): String {
        val text = lines.joinToString("\n")
        if (pastes.isEmpty() || "[paste #" !in text) return text
        return PASTE_MARKER_REGEX.replace(text) { m ->
            val id = m.groupValues[1].toIntOrNull()
            if (id != null) pastes[id] ?: m.value else m.value
        }
    }

    private fun snapshotTextForChangeLocked(): String? =
        if (onChange != null) lines.joinToString("\n") else null

    public fun setText(text: String) {
        val updated = stateLock.withLock {
            val norm = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
            lines = norm.split('\n').toMutableList().ifEmpty { mutableListOf("") }
            cursorLine = lines.lastIndex
            cursorCol = lines[cursorLine].length
            pastes.clear()
            historyIndex = -1
            lastEditWasWordChar = false
            closeAutocompleteLocked()
            renderVersion++
            cachedLines = null
            snapshotTextForChangeLocked()
        }
        updated?.let { onChange?.invoke(it) }
    }

    public fun clear() {
        setText("")
    }

    public fun addToHistory(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        stateLock.withLock {
            if (history.lastOrNull() != trimmed) {
                history.addLast(trimmed)
                if (history.size > 200) history.removeFirst()
            }
            historyIndex = -1
        }
    }

    private fun pushUndo() {
        undoStack.push(
            EditorSnapshot(
                lines = lines.toList(),
                cursorLine = cursorLine,
                cursorCol = cursorCol,
                pastes = if (pastes.isEmpty()) emptyMap() else LinkedHashMap(pastes),
                pasteCounter = pasteCounter,
            ),
        )
    }

    override fun handleInput(data: String) {
        var pendingSubmit: String? = null
        var pendingChange: String? = null
        var pendingAutocompleteForce: Boolean? = null
        var pendingExternalEditor = false

        stateLock.withLock {
            renderVersion++
            cachedLines = null
            // 1. Handle bracketed paste
            extractBracketedPaste(data)?.let { pasted ->
                lastEditWasWordChar = false
                handlePasteLocked(pasted)
                pendingChange = snapshotTextForChangeLocked()
                return@withLock
            }

            // Parse key sequence ONCE per input event and look up bound actions in O(1)
            val parsedKey = parseKey(data)
            val actions = if (parsedKey != null) keybindings.actionsForParsedKey(parsedKey) else emptySet()

            if ((parsedKey == "ctrl+g" || "tui.editor.externalEditor" in actions) && onExternalEditor != null) {
                lastEditWasWordChar = false
                closeAutocompleteLocked()
                pendingExternalEditor = true
                return@withLock
            }

            // 2. Active autocomplete dropdown captures navigation / confirm / cancel
            val ac = autocompleteList
            if (ac != null) {
                if (parsedKey == "escape") {
                    lastEditWasWordChar = false
                    closeAutocompleteLocked()
                    return@withLock
                }
                if (actions.isNotEmpty()) {
                    if ("tui.select.up" in actions ||
                        "tui.select.down" in actions ||
                        "tui.select.pageUp" in actions ||
                        "tui.select.pageDown" in actions
                    ) {
                        ac.handleInput(data)
                        return@withLock
                    }
                    if ("tui.editor.tab" in actions || "tui.select.confirm" in actions) {
                        val chosen = ac.getSelectedItem()
                        if (chosen != null) {
                            lastEditWasWordChar = false
                            if (applyAutocompleteItemLocked(chosen)) {
                                pendingChange = snapshotTextForChangeLocked()
                            }
                            return@withLock
                        }
                    }
                }
            }

            // 3. Editor actions (fast-skipped when parsed key has no bound actions)
            var handledAction = false
            if (actions.isNotEmpty()) {
                handledAction = true
                when {
                    "tui.editor.tab" in actions -> {
                        lastEditWasWordChar = false
                        pendingAutocompleteForce = true
                    }
                    "tui.editor.newline" in actions -> {
                        lastEditWasWordChar = false
                        insertNewlineLocked()
                        pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.submit" in actions -> {
                        lastEditWasWordChar = false
                        // Backslash + Enter inserts a literal newline
                        val cur = lines[cursorLine]
                        if (cursorCol > 0 && cur[cursorCol - 1] == '\\') {
                            pushUndo()
                            lines[cursorLine] = cur.substring(0, cursorCol - 1) + cur.substring(cursorCol)
                            cursorCol--
                            insertNewlineLocked()
                            pendingChange = snapshotTextForChangeLocked()
                        } else {
                            pendingSubmit = getExpandedTextLocked()
                            closeAutocompleteLocked()
                        }
                    }
                    "tui.editor.backspace" in actions -> {
                        lastEditWasWordChar = false
                        val outcome = deleteBackwardLocked()
                        if (outcome.changed) pendingChange = snapshotTextForChangeLocked()
                        if (outcome.triggerAutocomplete) pendingAutocompleteForce = false
                    }
                    "tui.editor.deleteForward" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteForwardLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.deleteWordBackward" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteWordBackwardLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.deleteToLineStart" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteToLineStartLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.deleteToLineEnd" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteToLineEndLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.yank" in actions -> {
                        lastEditWasWordChar = false
                        if (yankLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.undo" in actions -> {
                        lastEditWasWordChar = false
                        if (undoLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.cursorLeft" in actions -> {
                        lastEditWasWordChar = false
                        moveLeft()
                    }
                    "tui.editor.cursorRight" in actions -> {
                        lastEditWasWordChar = false
                        moveRight()
                    }
                    "tui.editor.cursorUp" in actions -> {
                        lastEditWasWordChar = false
                        if (moveUpOrHistoryLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.cursorDown" in actions -> {
                        lastEditWasWordChar = false
                        if (moveDownOrHistoryLocked()) pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.wordLeft" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = findWordBackward(lines[cursorLine], cursorCol)
                    }
                    "tui.editor.wordRight" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = findWordForward(lines[cursorLine], cursorCol)
                    }
                    "tui.editor.lineStart" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = 0
                    }
                    "tui.editor.lineEnd" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = lines[cursorLine].length
                    }
                    else -> handledAction = false
                }
            }

            if (!handledAction) {
                val printable = decodePrintableKey(data) ?: return@withLock
                val isWordChar = printable.length == 1 && (printable[0].isLetterOrDigit() || printable[0] == '_')
                if (!isWordChar || !lastEditWasWordChar) {
                    pushUndo()
                }
                lastEditWasWordChar = isWordChar
                insertInline(printable)
                pendingChange = snapshotTextForChangeLocked()
                if (shouldTriggerAutocompleteLocked()) {
                    pendingAutocompleteForce = false
                } else {
                    closeAutocompleteLocked()
                }
            }
        }

        // Invoke external callbacks and launch async autocomplete outside stateLock to preserve strict lock hierarchy
        if (pendingExternalEditor) {
            onExternalEditor?.invoke()
            return
        }
        pendingChange?.let { onChange?.invoke(it) }
        pendingAutocompleteForce?.let { force -> triggerAutocomplete(force = force) }
        pendingSubmit?.let { onSubmit?.invoke(it) }
    }

    private data class DeleteOutcome(val changed: Boolean, val triggerAutocomplete: Boolean)

    private fun handlePasteLocked(rawPasted: String) {
        val norm = if ('\r' in rawPasted) rawPasted.replace("\r\n", "\n").replace('\r', '\n') else rawPasted
        var lineCount = 1
        for (i in 0 until norm.length) {
            if (norm[i] == '\n') lineCount++
        }
        if (lineCount > 10 || norm.length > 1000) {
            pushUndo()
            val id = ++pasteCounter
            pastes[id] = norm
            val marker = if (lineCount > 1) {
                "[paste #$id +$lineCount lines]"
            } else {
                "[paste #$id ${norm.length} chars]"
            }
            insertInline(marker)
            return
        }
        val pasteLines = norm.split('\n')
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
    }

    private fun insertInline(text: String) {
        val cur = lines[cursorLine]
        lines[cursorLine] = cur.substring(0, cursorCol) + text + cur.substring(cursorCol)
        cursorCol += text.length
    }

    private fun insertNewlineLocked() {
        pushUndo()
        val cur = lines[cursorLine]
        val before = cur.substring(0, cursorCol)
        val after = cur.substring(cursorCol)
        lines[cursorLine] = before
        lines.add(cursorLine + 1, after)
        cursorLine++
        cursorCol = 0
        closeAutocompleteLocked()
    }

    private fun findPasteMarkerSpan(line: String, index: Int, includeEndBoundary: Boolean = false): IntRange? {
        if ("[paste #" !in line) return null
        for (m in PASTE_MARKER_REGEX.findAll(line)) {
            val range = m.range
            if (index in range.first..range.last || (includeEndBoundary && index == range.last + 1)) {
                return range
            }
        }
        return null
    }

    private fun deleteBackwardLocked(): DeleteOutcome {
        if (cursorCol > 0) {
            pushUndo()
            val cur = lines[cursorLine]
            val markerSpan = findPasteMarkerSpan(cur, cursorCol, includeEndBoundary = true)
            if (markerSpan != null && cursorCol > markerSpan.first) {
                lines[cursorLine] = cur.substring(0, markerSpan.first) + cur.substring(markerSpan.last + 1)
                cursorCol = markerSpan.first
            } else {
                val prevCol = prevCodePointIndex(cur, cursorCol)
                lines[cursorLine] = cur.substring(0, prevCol) + cur.substring(cursorCol)
                cursorCol = prevCol
            }
            val shouldTrigger = shouldTriggerAutocompleteLocked()
            if (!shouldTrigger) closeAutocompleteLocked()
            return DeleteOutcome(changed = true, triggerAutocomplete = shouldTrigger)
        } else if (cursorLine > 0) {
            pushUndo()
            val currentText = lines.removeAt(cursorLine)
            cursorLine--
            cursorCol = lines[cursorLine].length
            lines[cursorLine] = lines[cursorLine] + currentText
            return DeleteOutcome(changed = true, triggerAutocomplete = false)
        }
        return DeleteOutcome(changed = false, triggerAutocomplete = false)
    }

    private fun deleteForwardLocked(): Boolean {
        val cur = lines[cursorLine]
        if (cursorCol < cur.length) {
            pushUndo()
            val markerSpan = findPasteMarkerSpan(cur, cursorCol, includeEndBoundary = false)
            if (markerSpan != null) {
                lines[cursorLine] = cur.substring(0, markerSpan.first) + cur.substring(markerSpan.last + 1)
                cursorCol = markerSpan.first
            } else {
                val nextCol = nextGraphemeEnd(cur, cursorCol)
                lines[cursorLine] = cur.substring(0, cursorCol) + cur.substring(nextCol)
            }
            return true
        } else if (cursorLine < lines.lastIndex) {
            pushUndo()
            val next = lines.removeAt(cursorLine + 1)
            lines[cursorLine] = cur + next
            return true
        }
        return false
    }

    private fun deleteWordBackwardLocked(): Boolean {
        val cur = lines[cursorLine]
        val start = findWordBackward(cur, cursorCol)
        if (start < cursorCol) {
            pushUndo()
            killRing.push(cur.substring(start, cursorCol), prepend = true)
            lines[cursorLine] = cur.substring(0, start) + cur.substring(cursorCol)
            cursorCol = start
            return true
        }
        return false
    }

    private fun deleteToLineStartLocked(): Boolean {
        if (cursorCol == 0) return false
        pushUndo()
        val cur = lines[cursorLine]
        killRing.push(cur.substring(0, cursorCol), prepend = true)
        lines[cursorLine] = cur.substring(cursorCol)
        cursorCol = 0
        return true
    }

    private fun deleteToLineEndLocked(): Boolean {
        val cur = lines[cursorLine]
        if (cursorCol >= cur.length) return false
        pushUndo()
        killRing.push(cur.substring(cursorCol))
        lines[cursorLine] = cur.substring(0, cursorCol)
        return true
    }

    private fun yankLocked(): Boolean {
        val text = killRing.peek() ?: return false
        pushUndo()
        insertInline(text)
        return true
    }

    private fun undoLocked(): Boolean {
        val snap = undoStack.pop() ?: return false
        lines = snap.lines.toMutableList()
        cursorLine = snap.cursorLine.coerceIn(0, lines.lastIndex)
        cursorCol = snap.cursorCol.coerceIn(0, lines[cursorLine].length)
        pastes.clear()
        pastes.putAll(snap.pastes)
        pasteCounter = snap.pasteCounter
        return true
    }

    private fun moveLeft() {
        if (cursorCol > 0) {
            val cur = lines[cursorLine]
            val markerSpan = findPasteMarkerSpan(cur, cursorCol, includeEndBoundary = true)
            cursorCol = if (markerSpan != null && cursorCol > markerSpan.first) {
                markerSpan.first
            } else {
                prevCodePointIndex(cur, cursorCol)
            }
        } else if (cursorLine > 0) {
            cursorLine--
            cursorCol = lines[cursorLine].length
        }
    }

    private fun moveRight() {
        val cur = lines[cursorLine]
        if (cursorCol < cur.length) {
            val markerSpan = findPasteMarkerSpan(cur, cursorCol, includeEndBoundary = false)
            cursorCol = if (markerSpan != null) {
                markerSpan.last + 1
            } else {
                nextGraphemeEnd(cur, cursorCol)
            }
        } else if (cursorLine < lines.lastIndex) {
            cursorLine++
            cursorCol = 0
        }
    }

    private fun prevCodePointIndex(line: String, index: Int): Int {
        if (index <= 0) return 0
        // O(1) ASCII fast path (avoids scanning from column 0 on every Backspace / Left Arrow)
        val prevCh = line[index - 1].code
        if (prevCh in 0x20..0x7E) {
            if (index == 1) return 0
            val beforePrev = line[index - 2].code
            if (beforePrev in 0x20..0x7E) return index - 1
        }
        // Step back to nearest safe ASCII boundary (or 0) so grapheme scanning stays O(cluster_len)
        var scanStart = index - 1
        while (scanStart > 0) {
            val c = line[scanStart].code
            if (c in 0x20..0x7E && line[scanStart - 1].code in 0x20..0x7E) {
                break
            }
            scanStart--
        }
        var prev = scanStart
        var pos = scanStart
        while (pos < index) {
            prev = pos
            pos = nextGraphemeEnd(line, pos)
        }
        return prev
    }

    private fun currentVisualRowOffsetLocked(line: String, col: Int, width: Int): Pair<Int, Int> {
        val wrapped = getOrComputeLineWrapLocked(line, width)
        val spans = wrapped.spans
        var s = 0
        var rowIdx = 0
        while (s < spans.size) {
            val startPos = spans[s]
            val endPos = spans[s + 1]
            if (col in startPos until endPos || (col == line.length && endPos == line.length)) {
                return rowIdx to (col - startPos)
            }
            s += 2
            rowIdx++
        }
        return 0 to col.coerceAtMost(line.length)
    }

    private fun moveUpOrHistoryLocked(): Boolean {
        val width = lastContentWidth.coerceAtLeast(4)
        val curLineStr = lines[cursorLine]
        if (curLineStr.isNotEmpty()) {
            val wrapped = getOrComputeLineWrapLocked(curLineStr, width)
            val (subRow, localOffset) = currentVisualRowOffsetLocked(curLineStr, cursorCol, width)
            if (subRow > 0) {
                val prevStart = wrapped.spans[(subRow - 1) * 2]
                val prevEnd = wrapped.spans[(subRow - 1) * 2 + 1]
                cursorCol = (prevStart + localOffset).coerceIn(prevStart, prevEnd)
                return false
            }
        }
        if (cursorLine > 0) {
            val (_, localOffset) = if (curLineStr.isEmpty()) 0 to 0 else currentVisualRowOffsetLocked(curLineStr, cursorCol, width)
            cursorLine--
            val prevLineStr = lines[cursorLine]
            if (prevLineStr.isEmpty()) {
                cursorCol = 0
            } else {
                val prevWrap = getOrComputeLineWrapLocked(prevLineStr, width)
                val lastSubStart = prevWrap.spans[prevWrap.spans.size - 2]
                val lastSubEnd = prevWrap.spans[prevWrap.spans.size - 1]
                cursorCol = (lastSubStart + localOffset).coerceIn(lastSubStart, lastSubEnd)
            }
            return false
        }
        if (history.isEmpty()) return false
        if (historyIndex == -1) {
            historyDraft = lines.joinToString("\n")
            historyIndex = history.lastIndex
        } else if (historyIndex > 0) {
            historyIndex--
        }
        val entry = history[historyIndex]
        lines = entry.split('\n').toMutableList()
        cursorLine = lines.lastIndex
        cursorCol = lines[cursorLine].length
        return true
    }

    private fun moveDownOrHistoryLocked(): Boolean {
        val width = lastContentWidth.coerceAtLeast(4)
        val curLineStr = lines[cursorLine]
        if (curLineStr.isNotEmpty()) {
            val wrapped = getOrComputeLineWrapLocked(curLineStr, width)
            val totalSubRows = wrapped.spans.size / 2
            val (subRow, localOffset) = currentVisualRowOffsetLocked(curLineStr, cursorCol, width)
            if (subRow + 1 < totalSubRows) {
                val nextStart = wrapped.spans[(subRow + 1) * 2]
                val nextEnd = wrapped.spans[(subRow + 1) * 2 + 1]
                cursorCol = (nextStart + localOffset).coerceIn(nextStart, nextEnd)
                return false
            }
        }
        if (cursorLine < lines.lastIndex) {
            val (_, localOffset) = if (curLineStr.isEmpty()) 0 to 0 else currentVisualRowOffsetLocked(curLineStr, cursorCol, width)
            cursorLine++
            val nextLineStr = lines[cursorLine]
            if (nextLineStr.isEmpty()) {
                cursorCol = 0
            } else {
                val nextWrap = getOrComputeLineWrapLocked(nextLineStr, width)
                val firstEnd = nextWrap.spans[1]
                cursorCol = localOffset.coerceIn(0, firstEnd)
            }
            return false
        }
        if (historyIndex == -1) return false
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
        return true
    }

    private fun shouldTriggerAutocompleteLocked(): Boolean {
        val line = lines[cursorLine]
        if (cursorCol <= 0) return false
        if (cursorLine == 0 && line[0] == '/') return true
        // Scan backward from cursor for an active `@token` with no intervening whitespace
        var i = cursorCol - 1
        while (i >= 0) {
            val c = line[i]
            if (c == '@') {
                return i == 0 || line[i - 1].isWhitespace()
            }
            if (c.isWhitespace()) return false
            i--
        }
        return false
    }

    private data class AutocompleteSnapshot(
        val provider: AutocompleteProvider,
        val requestId: Long,
        val lines: List<String>,
        val cursorLine: Int,
        val cursorCol: Int,
    )

    public fun triggerAutocomplete(force: Boolean = false) {
        val snap = stateLock.withLock {
            val provider = autocompleteProvider ?: return@withLock null
            autocompleteJob?.cancel()
            val requestId = ++autocompleteRequestSeq
            AutocompleteSnapshot(
                provider = provider,
                requestId = requestId,
                lines = lines.toList(),
                cursorLine = cursorLine,
                cursorCol = cursorCol,
            )
        } ?: return
        val job = scope.launch {
            val res = runCatching {
                snap.provider.getSuggestions(snap.lines, snap.cursorLine, snap.cursorCol, force)
            }.getOrNull()
            val applied = stateLock.withLock {
                if (snap.requestId != autocompleteRequestSeq) return@withLock false
                if (res == null || res.items.isEmpty()) {
                    if (autocompleteList == null && autocompletePrefix.isEmpty()) {
                        return@withLock false
                    }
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
                renderVersion++
                cachedLines = null
                true
            }
            if (applied) {
                tui?.requestRender()
            }
        }
        stateLock.withLock {
            if (snap.requestId == autocompleteRequestSeq) {
                autocompleteJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun applyAutocompleteItemLocked(selected: SelectItem): Boolean {
        val provider = autocompleteProvider ?: return false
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
        closeAutocompleteLocked()
        return true
    }

    override fun render(width: Int): List<String> = stateLock.withLock {
        val maxVisibleRows = ((tui?.terminal?.rows ?: 24) * 3 / 10).coerceAtLeast(5)
        val curTheme = theme
        val curPlaceholder = placeholder
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxRows == maxVisibleRows &&
            cachedVersion == renderVersion &&
            cachedTheme == curTheme &&
            cachedPlaceholder == curPlaceholder
        ) {
            return@withLock existing
        }

        val isBoxed = curTheme.borderStyle != BorderStyle.NONE
        val promptPrefix = curTheme.promptPrefix
        val promptW = if (promptPrefix.isEmpty()) 0 else visibleWidth(promptPrefix)
        val contentWidth = if (isBoxed) {
            (width - 4 - promptW).coerceAtLeast(4)
        } else {
            (width - 2 - promptW).coerceAtLeast(4)
        }
        lastContentWidth = contentWidth
        val (slice, scrollTop, totalVisualRows) = buildVisibleVisualRowsLocked(contentWidth, maxVisibleRows)
        val aboveCount = scrollTop
        val belowCount = (totalVisualRows - (scrollTop + slice.size)).coerceAtLeast(0)

        val acLines = autocompleteList?.let { ac ->
            val rawAc = ac.render(if (isBoxed) (width - 2).coerceAtLeast(4) else width)
            if (curTheme.autocompleteBg != null) {
                rawAc.map { ln -> curTheme.autocompleteBg.invoke(padToWidth(ln, width)) }
            } else {
                rawAc
            }
        }

        val out = ArrayList<String>(slice.size + 4 + (acLines?.size ?: 0))
        if (acLines != null && curTheme.autocompleteAbove) {
            out.addAll(acLines)
        }
        out += renderTopBorder(width, aboveCount)

        val innerBudget = (width - 4).coerceAtLeast(4)
        val vBar = if (isBoxed) curTheme.borderColor("│") else ""
        val continuationPad = if (promptW > 0) " ".repeat(promptW) else ""
        fun formatEditorRow(rowContent: String): String {
            if (!isBoxed) return " " + rowContent
            val innerText = " " + truncateToWidth(rowContent, innerBudget, ellipsis = "", pad = true) + " "
            val styledInner = curTheme.surfaceBg?.invoke(innerText) ?: innerText
            return "$vBar$styledInner$vBar"
        }

        val isEmpty = lines.size == 1 && lines[0].isEmpty()
        if (isEmpty && curPlaceholder.isNotEmpty()) {
            val rowContent = if (focused) {
                val hint = curTheme.placeholderStyle(truncateToWidth(curPlaceholder, (contentWidth - 1).coerceAtLeast(1)))
                promptPrefix + CURSOR_MARKER + renderFakeCursor(" ") + hint
            } else {
                promptPrefix + curTheme.placeholderStyle(truncateToWidth(curPlaceholder, contentWidth))
            }
            out += formatEditorRow(rowContent)
        } else {
            for (idx in slice.indices) {
                val lead = if (idx == 0 && scrollTop == 0) promptPrefix else continuationPad
                out += formatEditorRow(lead + slice[idx])
            }
        }
        out += renderBottomBorder(width, belowCount)

        if (acLines != null && !curTheme.autocompleteAbove) {
            out.addAll(acLines)
        }

        cachedWidth = width
        cachedMaxRows = maxVisibleRows
        cachedVersion = renderVersion
        cachedTheme = curTheme
        cachedPlaceholder = curPlaceholder
        cachedLines = out
        out
    }

    protected open fun renderTopBorder(width: Int, aboveCount: Int): String {
        val curTheme = theme
        val status = embeddedStatus?.takeIf { it.isNotBlank() }
        val rightStatus = (embeddedStatusRight ?: if (status == null) idleStatusRightProvider?.invoke(width) else null)
            ?.takeIf { it.isNotBlank() }
        val overflow = if (aboveCount > 0) "↑ $aboveCount more" else ""
        val leftLabel = buildString {
            if (status != null) append(status)
            if (overflow.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(overflow)
            }
        }
        if (curTheme.borderStyle == BorderStyle.NONE) {
            val label = if (leftLabel.isEmpty()) "" else " $leftLabel "
            if (label.isEmpty() && rightStatus == null) return curTheme.borderColor("─".repeat(width))
            val rLabel = if (rightStatus != null) " $rightStatus " else ""
            val lW = visibleWidth(label)
            val rW = visibleWidth(rLabel)
            if (rLabel.isNotEmpty() && lW + rW + 4 <= width) {
                val mid = (width - 4 - lW - rW).coerceAtLeast(0)
                return curTheme.borderColor("──") + label + curTheme.borderColor("─".repeat(mid)) + rLabel + curTheme.borderColor("──")
            }
            val rightFill = (width - lW - 2).coerceAtLeast(0)
            return curTheme.borderColor("──") + label + curTheme.borderColor("─".repeat(rightFill))
        }

        val tl = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╭" else "┌"
        val tr = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╮" else "┐"
        val innerCols = (width - 2).coerceAtLeast(0)
        val lPart = if (leftLabel.isNotEmpty()) " $leftLabel " else ""
        val rPart = if (rightStatus != null) " $rightStatus " else ""
        val lW = visibleWidth(lPart)
        val rW = visibleWidth(rPart)
        return when {
            lPart.isEmpty() && rPart.isEmpty() -> curTheme.borderColor(tl + "─".repeat(innerCols) + tr)
            lW + rW + 2 <= innerCols -> {
                val mid = (innerCols - 2 - lW - rW).coerceAtLeast(0)
                curTheme.borderColor("${tl}─") + lPart + curTheme.borderColor("─".repeat(mid)) + rPart + curTheme.borderColor("─$tr")
            }
            lPart.isNotEmpty() && innerCols >= 4 -> {
                val clipped = truncateToWidth(lPart, (innerCols - 2).coerceAtLeast(1))
                val rem = (innerCols - 1 - visibleWidth(clipped)).coerceAtLeast(0)
                curTheme.borderColor("${tl}─") + clipped + curTheme.borderColor("─".repeat(rem) + tr)
            }
            else -> curTheme.borderColor(tl + "─".repeat(innerCols) + tr)
        }
    }

    protected open fun renderBottomBorder(width: Int, belowCount: Int): String {
        val curTheme = theme
        if (curTheme.borderStyle == BorderStyle.NONE) {
            if (belowCount <= 0) return curTheme.borderColor("─".repeat(width))
            val tag = " ↓ $belowCount more "
            val rightFill = (width - visibleWidth(tag) - 2).coerceAtLeast(0)
            return curTheme.borderColor("──") + AnsiColors.dim(tag) + curTheme.borderColor("─".repeat(rightFill))
        }
        val bl = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╰" else "└"
        val br = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╯" else "┘"
        val innerCols = (width - 2).coerceAtLeast(0)
        if (belowCount <= 0) return curTheme.borderColor(bl + "─".repeat(innerCols) + br)
        val tag = " ↓ $belowCount more "
        val tagW = visibleWidth(tag)
        if (tagW + 2 > innerCols) return curTheme.borderColor(bl + "─".repeat(innerCols) + br)
        val rem = (innerCols - 1 - tagW).coerceAtLeast(0)
        return curTheme.borderColor("${bl}─") + curTheme.placeholderStyle(tag) + curTheme.borderColor("─".repeat(rem) + br)
    }

    private fun isPrintableAscii(line: String): Boolean {
        for (i in 0 until line.length) {
            if (line[i].code !in 0x20..0x7E) return false
        }
        return true
    }

    private fun getOrComputeLineWrapLocked(line: String, contentWidth: Int): CachedLineWrap {
        if (wrapCacheWidth != contentWidth) {
            wrapCacheWidth = contentWidth
            wrapCacheByLine.clear()
        } else {
            val maxEntries = maxOf(lines.size * 2, 256)
            if (wrapCacheByLine.size > maxEntries) {
                val iter = wrapCacheByLine.entries.iterator()
                var evict = (wrapCacheByLine.size - maxEntries + 32).coerceAtLeast(1)
                while (evict > 0 && iter.hasNext()) {
                    iter.next()
                    iter.remove()
                    evict--
                }
            }
        }
        wrapCacheByLine[line]?.let { return it }
        if (line.length <= contentWidth && isPrintableAscii(line)) {
            val entry = CachedLineWrap(intArrayOf(0, line.length), listOf(line))
            wrapCacheByLine[line] = entry
            return entry
        }
        val spanList = ArrayList<Int>(4)
        val chunks = ArrayList<String>(2)
        var pos = 0
        while (pos < line.length) {
            val startPos = pos
            var w = 0
            var lastSpaceBreak = -1
            while (pos < line.length) {
                val nextEnd = nextGraphemeEnd(line, pos)
                val chW = if (nextEnd == pos + 1 && line[pos].code in 0x20..0x7E) 1 else graphemeWidth(line, pos, nextEnd)
                if (w + chW > contentWidth && pos > startPos) {
                    if (lastSpaceBreak > startPos) {
                        pos = lastSpaceBreak
                    }
                    break
                }
                w += chW
                if (nextEnd == pos + 1 && line[pos].isWhitespace()) {
                    lastSpaceBreak = nextEnd
                }
                pos = nextEnd
            }
            val endPos = pos
            spanList.add(startPos)
            spanList.add(endPos)
            chunks.add(if (startPos == 0 && endPos == line.length) line else line.substring(startPos, endPos))
        }
        val entry = CachedLineWrap(IntArray(spanList.size) { spanList[it] }, chunks)
        wrapCacheByLine[line] = entry
        return entry
    }

    private data class VisibleRowsWindow(
        val rows: List<String>,
        val scrollTop: Int,
        val totalRows: Int,
    )

    /**
     * Windowed visual-row builder: counts cached per-line wrapped row heights without allocating
     * `VisualRow` objects for offscreen lines, then materializes only the `[scrollTop, scrollTop + maxVisible)`
     * window and highlights the cursor grapheme safely.
     */
    private fun buildVisibleVisualRowsLocked(contentWidth: Int, maxVisible: Int): VisibleRowsWindow {
        if (lines.isEmpty()) return VisibleRowsWindow(listOf(""), 0, 1)

        val lineCount = lines.size
        val lineHeights = IntArray(lineCount)
        var totalRows = 0
        var cursorVisualRow = 0

        for (lineIdx in 0 until lineCount) {
            val line = lines[lineIdx]
            if (line.isEmpty()) {
                if (lineIdx == cursorLine) cursorVisualRow = totalRows
                lineHeights[lineIdx] = 1
                totalRows++
                continue
            }
            val cached = getOrComputeLineWrapLocked(line, contentWidth)
            val rowsForLine = cached.plainChunks.size.coerceAtLeast(1)
            if (lineIdx == cursorLine) {
                val spans = cached.spans
                var subRow = 0
                var s = 0
                while (s < spans.size) {
                    val startPos = spans[s]
                    val endPos = spans[s + 1]
                    if (cursorCol in startPos until endPos || (cursorCol == line.length && endPos == line.length)) {
                        cursorVisualRow = totalRows + subRow
                        break
                    }
                    s += 2
                    subRow++
                }
            }
            lineHeights[lineIdx] = rowsForLine
            totalRows += rowsForLine
        }

        val scrollTop = (cursorVisualRow - maxVisible + 1).coerceAtLeast(0)
            .coerceAtMost((totalRows - maxVisible).coerceAtLeast(0))
        val windowEnd = minOf(scrollTop + maxVisible, totalRows)
        val out = ArrayList<String>((windowEnd - scrollTop).coerceAtLeast(1))

        var rowOffset = 0
        for (lineIdx in 0 until lineCount) {
            val h = lineHeights[lineIdx]
            val lineEndRow = rowOffset + h
            if (lineEndRow <= scrollTop) {
                rowOffset = lineEndRow
                continue
            }
            if (rowOffset >= windowEnd) break

            val line = lines[lineIdx]
            val isCursorLine = lineIdx == cursorLine
            if (line.isEmpty()) {
                out.add(if (isCursorLine && focused) CURSOR_MARKER + renderFakeCursor(" ") else "")
                rowOffset = lineEndRow
                continue
            }

            val cached = getOrComputeLineWrapLocked(line, contentWidth)
            val plainChunks = cached.plainChunks
            val fromSub = (scrollTop - rowOffset).coerceAtLeast(0)
            val toSub = (windowEnd - rowOffset).coerceAtMost(plainChunks.size)
            if (!isCursorLine || !focused) {
                for (sub in fromSub until toSub) {
                    out.add(plainChunks[sub])
                }
            } else {
                val spans = cached.spans
                for (sub in fromSub until toSub) {
                    val startPos = spans[sub * 2]
                    val endPos = spans[sub * 2 + 1]
                    val cursorInChunk = cursorCol in startPos until endPos ||
                        (cursorCol == line.length && endPos == line.length)
                    if (cursorInChunk) {
                        val localCol = (cursorCol - startPos).coerceIn(0, endPos - startPos)
                        val chunk = plainChunks[sub]
                        val before = chunk.substring(0, localCol)
                        val atEnd = if (localCol < chunk.length) nextGraphemeEnd(chunk, localCol) else localCol
                        val at = if (atEnd > localCol) chunk.substring(localCol, atEnd) else " "
                        val after = if (atEnd < chunk.length) chunk.substring(atEnd) else ""
                        out.add(before + CURSOR_MARKER + renderFakeCursor(at) + after)
                    } else {
                        out.add(plainChunks[sub])
                    }
                }
            }
            rowOffset = lineEndRow
        }

        return VisibleRowsWindow(
            rows = if (out.isEmpty()) listOf("") else out,
            scrollTop = scrollTop,
            totalRows = totalRows.coerceAtLeast(1),
        )
    }

    private companion object {
        val PASTE_MARKER_REGEX = Regex("\\[paste #(\\d+) [^\\]]+\\]")
    }
}
