package dev.pik.tui.components

import dev.pik.tui.core.Component
import dev.pik.tui.core.Focusable
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiLock
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.createTuiLock
import dev.pik.tui.input.AutocompleteItem
import dev.pik.tui.input.AutocompleteProvider
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.KillRing
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.UndoStack
import dev.pik.tui.input.decodePrintableKey
import dev.pik.tui.input.extractBracketedPaste
import dev.pik.tui.input.findWordBackward
import dev.pik.tui.input.findWordForward
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.RgbColor
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.codePointStep
import dev.pik.tui.util.graphemeWidth
import dev.pik.tui.util.nextGraphemeEnd
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.renderFakeCursor
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    val kineticPalette: EditorKineticPalette = EditorKineticPalette.DARK,
    val horizontalInset: Int = 0,
    val maxContentWidth: Int? = null,
    val canvasBg: ((String) -> String)? = null,
    val leftEdgeAccent: String = "",
    val topBorderRenderer: ((width: Int, leftLabel: String, rightLabel: String) -> String)? = null,
    val bottomBorderRenderer: ((width: Int, belowCount: Int) -> String)? = null,
    val externalFooterRenderer: ((width: Int) -> String?)? = null,
    val leftBorderColor: ((String) -> String)? = null,
    val rightBorderColor: ((String) -> String)? = null,
    val autocompleteRounded: Boolean = false,
    val autocompleteBorderColor: ((String) -> String)? = null,
)

/**
 * Multi-line word-wrapped interactive editor with top/bottom borders, embedded status display,
 * large paste markers (`[paste #N +L lines]`), Emacs kill ring, undo stack, prompt history,
 * async autocomplete dropdown, and optional Direction A inline ballistic/firework input feedback.
 * Mirrors TS `@earendil-works/pik-tui` `components/editor.ts`.
 */
public open class Editor(
    private val tui: TUI? = null,
    public var theme: EditorTheme = EditorTheme(),
    private var keybindings: KeybindingsManager = KeybindingsManager(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    public var placeholder: String = "",
    public var onSubmit: ((String) -> Unit)? = null,
    public var onChange: ((String) -> Unit)? = null,
    public var onFirstLineChange: ((String) -> Unit)? = null,
    public var onExternalEditor: (() -> Unit)? = null,
    public var onBracketedPaste: ((String) -> Boolean)? = null,
    inputFeedbackMode: EditorInputFeedbackMode = EditorInputFeedbackMode.OFF,
    feedbackClockMs: () -> Long = EditorKineticEngine.defaultMonotonicMs(),
) : Component, Focusable {
    // Leaf lock guarding editor buffer, autocomplete, and status state (never acquire TUI lock inside).
    private val stateLock: TuiLock = createTuiLock()

    private val kinetic: EditorKineticEngine = EditorKineticEngine(feedbackClockMs)
    private var feedbackTickJob: Job? = null
    private val overlayScratch: ArrayList<KineticCellOverlay> = ArrayList(32)

    public var inputFeedbackMode: EditorInputFeedbackMode = inputFeedbackMode
        get() = stateLock.withLock { field }
        set(value) {
            stateLock.withLock {
                if (field != value) {
                    field = value
                    if (value == EditorInputFeedbackMode.OFF) {
                        feedbackTickJob?.cancel()
                        feedbackTickJob = null
                        kinetic.reset()
                    }
                    renderVersion++
                    cachedLines = null
                }
            }
        }

    override var focused: Boolean = false
        get() = stateLock.withLock { field }
        set(value) {
            stateLock.withLock {
                if (field != value) {
                    field = value
                    if (!value) {
                        feedbackTickJob?.cancel()
                        feedbackTickJob = null
                        kinetic.reset()
                    }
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
    private var preferredVisualCol = -1
    private val killRing = KillRing()
    private val undoStack = UndoStack<EditorSnapshot>()
    private var lastEditWasWordChar = false
    private var lastActionWasYank = false
    private var lastYankLine = -1
    private var lastYankStart = 0
    private var lastYankEnd = 0
    private var lastNotifiedFirstLine: String = ""
    private val pastes = LinkedHashMap<Int, String>()
    private var pasteCounter = 0

    // Per-line LRU wrap cache + incremental row-height table so typing in a 50KB+ multi-line draft
    // updates only the active line in O(1) instead of rescanning all lines on every keystroke.
    private class CachedLineWrap(
        val spans: IntArray,
        val plainChunks: List<String>,
    )
    private var wrapCacheWidth: Int = -1
    private var lastContentWidth: Int = 78
    private var lastRenderWidth: Int = 80
    private val wrapCacheByLine = LinkedHashMap<String, CachedLineWrap>()
    private var rowHeights: IntArray = IntArray(0)
    private var rowHeightsWidth: Int = -1
    private var rowHeightsTotal: Int = 0
    private var rowHeightsAllDirty: Boolean = true
    private var dirtyHeightLine: Int = -1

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
    public var idleStatusLeftProvider: ((width: Int) -> String?)? = null
    public var idleStatusRightProvider: ((width: Int) -> String?)? = null
    public var maxVisibleRowsProvider: (() -> Int)? = null
    public var enterInsertsNewline: Boolean = false
    public var collapseLargePastes: Boolean = true

    // Versioned render cache: avoids re-wrapping and re-allocating editor lines while assistant streams
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxRows: Int = -1
    private var cachedVersion: Long = -1L
    private var cachedTheme: EditorTheme? = null
    private var cachedPlaceholder: String? = null
    private var cachedUseHardwareCursor: Boolean = false
    private var cachedColorSupport: TerminalColorSupport = TerminalColorSupport.TRUECOLOR
    private var cachedLines: List<String>? = null
    private var lastRenderedLineCount: Int = 0
    private var lastAcStartRow: Int = -1
    private var lastAcRowCount: Int = 0
    private var lastAcBoxStartCol: Int = 0
    private var lastAcBoxWidth: Int = 0
    private var cachedTopBorderWidth: Int = -1
    private var cachedTopBorderAbove: Int = -1
    private var cachedTopBorderLeft: String? = null
    private var cachedTopBorderRight: String? = null
    private var cachedTopBorderTheme: EditorTheme? = null
    private var cachedTopBorderLine: String? = null
    private var cachedBottomBorderWidth: Int = -1
    private var cachedBottomBorderBelow: Int = -1
    private var cachedBottomBorderTheme: EditorTheme? = null
    private var cachedBottomBorderLine: String? = null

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
            cachedTopBorderLine = null
            cachedBottomBorderLine = null
        }
    }

    public fun isAutocompleteOpen(): Boolean = stateLock.withLock { autocompleteList != null }

    public fun getLastRenderedLineCount(): Int = stateLock.withLock { lastRenderedLineCount }

    /**
     * Handles a primary mouse click against an open autocomplete popup using coordinates relative to
     * the top of this [Editor]'s rendered output. Returns `true` if a suggestion row was clicked and applied.
     */
    public fun handleAutocompleteClick(editorLocalRow: Int, screenCol: Int): Boolean {
        var pendingChange: String? = null
        var pendingFirstLineChange: String? = null
        var pendingAutocompleteForce = false
        val applied = stateLock.withLock {
            val ac = autocompleteList ?: return@withLock false
            if (lastAcRowCount <= 0 ||
                editorLocalRow !in lastAcStartRow until (lastAcStartRow + lastAcRowCount) ||
                screenCol !in lastAcBoxStartCol until (lastAcBoxStartCol + lastAcBoxWidth)
            ) {
                return@withLock false
            }
            val acLocalRow = editorLocalRow - lastAcStartRow
            val acLocalCol = screenCol - lastAcBoxStartCol
            val synthetic = MouseEvent(
                kind = MouseEventKind.PRESS,
                button = 0,
                col = acLocalCol,
                row = acLocalRow,
            )
            if (!ac.handleMouse(synthetic, acLocalRow, acLocalCol)) return@withLock false
            val chosen = ac.getSelectedItem() ?: return@withLock false
            lastEditWasWordChar = false
            lastActionWasYank = false
            preferredVisualCol = -1
            if (applyAutocompleteItemLocked(chosen)) {
                pendingFirstLineChange = snapshotFirstLineChangeLocked()
                pendingChange = snapshotTextForChangeLocked()
                if (chosen.value.startsWith("@") && chosen.value.endsWith("/")) {
                    pendingAutocompleteForce = true
                }
                true
            } else {
                false
            }
        }
        if (applied) {
            pendingFirstLineChange?.let { onFirstLineChange?.invoke(it) }
            pendingChange?.let { onChange?.invoke(it) }
            if (pendingAutocompleteForce) triggerAutocomplete(force = true)
        }
        return applied
    }

    /**
     * Handles mouse wheel navigation while the autocomplete popup is open. Returns `true` if consumed.
     */
    public fun handleAutocompleteMouse(event: MouseEvent): Boolean {
        val handled = stateLock.withLock {
            val ac = autocompleteList ?: return@withLock false
            when (event.kind) {
                MouseEventKind.WHEEL_UP -> {
                    ac.handleInput("\u001B[A")
                    renderVersion++
                    cachedLines = null
                    true
                }
                MouseEventKind.WHEEL_DOWN -> {
                    ac.handleInput("\u001B[B")
                    renderVersion++
                    cachedLines = null
                    true
                }
                else -> false
            }
        }
        return handled
    }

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

    public fun getLineCount(): Int = stateLock.withLock { lines.size }

    public fun getCharCount(): Int = stateLock.withLock {
        if (pastes.isNotEmpty()) return@withLock getExpandedTextLocked().length
        var total = (lines.size - 1).coerceAtLeast(0)
        for (i in lines.indices) total += lines[i].length
        total
    }

    public fun getCursorPosition(): Pair<Int, Int> = stateLock.withLock { cursorLine to cursorCol }

    /** O(1) lock-guarded slice of the active line up to the cursor (never allocates full document text). */
    public fun getCurrentLineTextBeforeCursor(): String = stateLock.withLock {
        val line = lines.getOrNull(cursorLine) ?: return@withLock ""
        val end = cursorCol.coerceIn(0, line.length)
        if (end == line.length) line else line.substring(0, end)
    }

    public fun firstLine(): String = stateLock.withLock { lines.firstOrNull().orEmpty() }

    public fun isEmpty(): Boolean = stateLock.withLock { lines.size == 1 && lines[0].isEmpty() }

    public fun getExpandedText(): String = stateLock.withLock { getExpandedTextLocked() }

    private fun markAllLineHeightsDirtyLocked() {
        rowHeightsAllDirty = true
        dirtyHeightLine = -1
    }

    private fun markSingleLineHeightDirtyLocked(lineIdx: Int) {
        if (rowHeightsAllDirty) return
        if (dirtyHeightLine < 0 || dirtyHeightLine == lineIdx) {
            dirtyHeightLine = lineIdx
        } else {
            rowHeightsAllDirty = true
            dirtyHeightLine = -1
        }
    }

    private fun snapshotFirstLineChangeLocked(): String? {
        if (onFirstLineChange == null) return null
        val first = lines.firstOrNull().orEmpty()
        return if (first != lastNotifiedFirstLine) {
            lastNotifiedFirstLine = first
            first
        } else {
            null
        }
    }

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

    public fun isInputFeedbackActive(): Boolean = stateLock.withLock {
        inputFeedbackMode != EditorInputFeedbackMode.OFF && kinetic.isActive()
    }

    public fun activeInputFeedbackParticles(): Int = stateLock.withLock { kinetic.activeParticles() }

    /**
     * Advances inline kinetic feedback deterministically to [nowMs] (for tests and custom drivers).
     * Returns `true` if kinetic effects remain active after this step.
     */
    public fun stepInputFeedback(nowMs: Long): Boolean = stateLock.withLock {
        if (inputFeedbackMode == EditorInputFeedbackMode.OFF) return@withLock false
        val wasActive = kinetic.isActive()
        val stillActive = kinetic.advanceTo(nowMs)
        if (wasActive || stillActive) {
            renderVersion++
            cachedLines = null
        }
        stillActive
    }

    public fun resetInputFeedback() {
        stateLock.withLock {
            feedbackTickJob?.cancel()
            feedbackTickJob = null
            if (kinetic.isActive()) {
                kinetic.reset()
                renderVersion++
                cachedLines = null
            } else {
                kinetic.reset()
            }
        }
    }

    private fun ensureKineticTickerStarted() {
        val hostTui = tui ?: return
        val term = hostTui.terminal
        // Never spawn background tickers on VirtualTerminal or non-TTY streams (keeps tests deterministic)
        if (!term.isTty || term is VirtualTerminal) return
        val shouldStart = stateLock.withLock {
            inputFeedbackMode != EditorInputFeedbackMode.OFF &&
                focused &&
                kinetic.isActive() &&
                feedbackTickJob?.isActive != true
        }
        if (!shouldStart) return
        val job = scope.launch {
            while (isActive) {
                delay(KINETIC_TICK_MS)
                val stillActive = stateLock.withLock {
                    if (inputFeedbackMode == EditorInputFeedbackMode.OFF || !focused) {
                        kinetic.reset()
                        renderVersion++
                        cachedLines = null
                        false
                    } else {
                        val active = kinetic.advanceTo()
                        renderVersion++
                        cachedLines = null
                        active
                    }
                }
                hostTui.requestInteractiveRender()
                if (!stillActive) break
            }
        }
        stateLock.withLock {
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF && focused && kinetic.isActive()) {
                feedbackTickJob?.cancel()
                feedbackTickJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun computeHorizonGeometry(width: Int, curTheme: EditorTheme): Triple<Int, Int, Int> {
        val hasMargins = curTheme.horizontalInset > 0 || curTheme.maxContentWidth != null
        if (curTheme.borderStyle != BorderStyle.HORIZON && !hasMargins) return Triple(0, width, 0)
        val maxW = curTheme.maxContentWidth
        if (maxW != null && width > maxW + 4) {
            val leftM = (width - maxW) / 2
            val rightM = width - maxW - leftM
            return Triple(leftM, maxW, rightM)
        }
        val inset = curTheme.horizontalInset.coerceAtLeast(0).coerceAtMost(((width - 24) / 2).coerceAtLeast(0))
        return Triple(inset, (width - inset * 2).coerceAtLeast(4), inset)
    }

    private fun editorLeadOffsetLocked(): Int {
        val curTheme = theme
        val promptW = if (curTheme.promptPrefix.isEmpty()) 0 else visibleWidth(curTheme.promptPrefix)
        return when (curTheme.borderStyle) {
            BorderStyle.HORIZON -> {
                val (leftM, _, _) = computeHorizonGeometry(lastRenderWidth.coerceAtLeast(24), curTheme)
                val edgeW = if (curTheme.leftEdgeAccent.isEmpty()) 0 else visibleWidth(curTheme.leftEdgeAccent)
                val innerPad = if (edgeW > 0) 0 else 2
                leftM + edgeW + innerPad + promptW
            }
            BorderStyle.NONE -> 1 + promptW
            BorderStyle.SQUARE, BorderStyle.ROUNDED -> {
                val (leftM, _, _) = computeHorizonGeometry(lastRenderWidth.coerceAtLeast(24), curTheme)
                leftM + 2 + promptW
            }
        }
    }

    private fun screenColumnAtLocked(lineIdx: Int, col: Int): Int {
        val lineStr = lines.getOrElse(lineIdx) { "" }
        val width = lastContentWidth.coerceAtLeast(4)
        val (_, localVisCol) = if (lineStr.isEmpty()) 0 to 0 else currentVisualRowAndColLocked(lineStr, col, width)
        return editorLeadOffsetLocked() + localVisCol
    }

    public fun setText(text: String) {
        var firstLineChanged: String? = null
        val updated = stateLock.withLock {
            val norm = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
            lines = norm.split('\n').toMutableList().ifEmpty { mutableListOf("") }
            cursorLine = lines.lastIndex
            cursorCol = lines[cursorLine].length
            preferredVisualCol = -1
            lastActionWasYank = false
            pastes.clear()
            historyIndex = -1
            lastEditWasWordChar = false
            feedbackTickJob?.cancel()
            feedbackTickJob = null
            kinetic.reset()
            markAllLineHeightsDirtyLocked()
            closeAutocompleteLocked()
            renderVersion++
            cachedLines = null
            firstLineChanged = snapshotFirstLineChangeLocked()
            snapshotTextForChangeLocked()
        }
        firstLineChanged?.let { onFirstLineChange?.invoke(it) }
        updated?.let { onChange?.invoke(it) }
    }

    public fun clear() {
        setText("")
    }

    /**
     * Clears a non-empty editor while firing a celebratory firework barrage across the cleared line
     * (used for interactive `Ctrl+C` clear rather than silent programmatic resets).
     */
    public fun clearWithFeedback() {
        var firstLineChanged: String? = null
        var shouldStartTicker = false
        val updated = stateLock.withLock {
            val spanCols = if (lines.size == 1 && lines[0].isEmpty()) {
                0
            } else {
                visibleWidth(lines[cursorLine]).coerceIn(1, lastContentWidth.coerceAtLeast(4))
            }
            val startCol = editorLeadOffsetLocked()
            lines = mutableListOf("")
            cursorLine = 0
            cursorCol = 0
            preferredVisualCol = -1
            lastActionWasYank = false
            pastes.clear()
            historyIndex = -1
            lastEditWasWordChar = false
            markAllLineHeightsDirtyLocked()
            closeAutocompleteLocked()
            if (spanCols > 0 && inputFeedbackMode != EditorInputFeedbackMode.OFF && focused) {
                kinetic.onDelete(inputFeedbackMode, startScreenCol = startCol, spanCols = spanCols)
                shouldStartTicker = kinetic.isActive()
            } else {
                kinetic.reset()
            }
            renderVersion++
            cachedLines = null
            firstLineChanged = snapshotFirstLineChangeLocked()
            snapshotTextForChangeLocked()
        }
        if (shouldStartTicker) ensureKineticTickerStarted()
        firstLineChanged?.let { onFirstLineChange?.invoke(it) }
        updated?.let { onChange?.invoke(it) }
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

    /**
     * Pastes [rawPasted] through the editor's sanitization and large-paste collapsing pipeline
     * (bypassing [onBracketedPaste] interception).
     */
    public fun pasteText(rawPasted: String) {
        var pendingChange: String? = null
        var pendingFirstLineChange: String? = null
        var shouldStartKineticTicker = false
        stateLock.withLock {
            renderVersion++
            cachedLines = null
            lastEditWasWordChar = false
            lastActionWasYank = false
            preferredVisualCol = -1
            closeAutocompleteLocked()
            if (handlePasteLocked(rawPasted)) {
                if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                    kinetic.onPaste(inputFeedbackMode, screenColumnAtLocked(cursorLine, cursorCol))
                    shouldStartKineticTicker = kinetic.isActive()
                }
                pendingFirstLineChange = snapshotFirstLineChangeLocked()
                pendingChange = snapshotTextForChangeLocked()
            }
        }
        if (shouldStartKineticTicker) ensureKineticTickerStarted()
        pendingFirstLineChange?.let { onFirstLineChange?.invoke(it) }
        pendingChange?.let { onChange?.invoke(it) }
    }

    /**
     * Inserts [text] directly at the current cursor position (used for atomic attachment chips
     * such as `[image #1 ...]` or `[file #1 ...]`), optionally spacing around neighboring text.
     */
    public fun insertTextAtCursor(
        text: String,
        prependSpaceIfAfterWord: Boolean = false,
        appendTrailingSpace: Boolean = false,
    ) {
        if (text.isEmpty()) return
        var pendingChange: String? = null
        var pendingFirstLineChange: String? = null
        var shouldStartKineticTicker = false
        stateLock.withLock {
            renderVersion++
            cachedLines = null
            lastEditWasWordChar = false
            lastActionWasYank = false
            preferredVisualCol = -1
            closeAutocompleteLocked()
            pushUndo()
            val cur = lines[cursorLine]
            val needLeadingSpace = prependSpaceIfAfterWord &&
                cursorCol > 0 &&
                !cur[cursorCol - 1].isWhitespace() &&
                cur[cursorCol - 1] !in "([\"'"
            val needTrailingSpace = appendTrailingSpace &&
                (cursorCol >= cur.length || !cur[cursorCol].isWhitespace())
            val toInsert = buildString(text.length + 2) {
                if (needLeadingSpace) append(' ')
                append(text)
                if (needTrailingSpace) append(' ')
            }
            insertInline(toInsert)
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onPaste(inputFeedbackMode, screenColumnAtLocked(cursorLine, cursorCol))
                shouldStartKineticTicker = kinetic.isActive()
            }
            pendingFirstLineChange = snapshotFirstLineChangeLocked()
            pendingChange = snapshotTextForChangeLocked()
        }
        if (shouldStartKineticTicker) ensureKineticTickerStarted()
        pendingFirstLineChange?.let { onFirstLineChange?.invoke(it) }
        pendingChange?.let { onChange?.invoke(it) }
    }

    override fun handleInput(data: String) {
        // 1. Handle bracketed paste outside stateLock so host interceptors (e.g. multimodal file drops)
        // can inspect files and call insertTextAtCursor / pasteText cleanly without lock inversion.
        extractBracketedPaste(data)?.let { pasted ->
            if (onBracketedPaste?.invoke(pasted) == true) return
            pasteText(pasted)
            return
        }

        var pendingSubmit: String? = null
        var pendingChange: String? = null
        var pendingFirstLineChange: String? = null
        var pendingAutocompleteForce: Boolean? = null
        var pendingExternalEditor = false
        var shouldStartKineticTicker = false

        stateLock.withLock {
            renderVersion++
            cachedLines = null

            // Parse key sequence ONCE per input event and look up bound actions in O(1)
            val parsedKey = parseKey(data)
            val actions = if (parsedKey != null) keybindings.actionsForParsedKey(parsedKey) else emptySet()

            if ((parsedKey == "ctrl+g" || "tui.editor.externalEditor" in actions) && onExternalEditor != null) {
                lastEditWasWordChar = false
                lastActionWasYank = false
                closeAutocompleteLocked()
                pendingExternalEditor = true
                return@withLock
            }

            // 2. Active autocomplete dropdown captures navigation / confirm / cancel
            val ac = autocompleteList
            if (ac != null) {
                if (parsedKey == "escape") {
                    lastEditWasWordChar = false
                    lastActionWasYank = false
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
                            lastActionWasYank = false
                            preferredVisualCol = -1
                            if (applyAutocompleteItemLocked(chosen)) {
                                pendingFirstLineChange = snapshotFirstLineChangeLocked()
                                pendingChange = snapshotTextForChangeLocked()
                                if (chosen.value.startsWith("@") && chosen.value.endsWith("/")) {
                                    pendingAutocompleteForce = true
                                }
                            }
                            return@withLock
                        }
                    }
                }
            }

            // 3. Editor actions (fast-skipped when parsed key has no bound actions)
            var handledAction = false
            var preservePreferredCol = false
            var wasYankAction = false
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
                        pendingFirstLineChange = snapshotFirstLineChangeLocked()
                        pendingChange = snapshotTextForChangeLocked()
                    }
                    "tui.editor.submit" in actions -> {
                        lastEditWasWordChar = false
                        if (enterInsertsNewline) {
                            insertNewlineLocked()
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                        } else {
                            // Backslash + Enter inserts a literal newline
                            val cur = lines[cursorLine]
                            if (cursorCol > 0 && cur[cursorCol - 1] == '\\') {
                                pushUndo()
                                lines[cursorLine] = cur.substring(0, cursorCol - 1) + cur.substring(cursorCol)
                                cursorCol--
                                insertNewlineLocked()
                                pendingFirstLineChange = snapshotFirstLineChangeLocked()
                                pendingChange = snapshotTextForChangeLocked()
                            } else {
                                pendingSubmit = getExpandedTextLocked()
                                closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.backspace" in actions -> {
                        lastEditWasWordChar = false
                        val outcome = deleteBackwardLocked()
                        if (outcome.changed) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                        }
                        if (outcome.triggerAutocomplete) pendingAutocompleteForce = false
                    }
                    "tui.editor.deleteForward" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteForwardLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.deleteWordBackward" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteWordBackwardLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.deleteWordForward" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteWordForwardLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.deleteToLineStart" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteToLineStartLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.deleteToLineEnd" in actions -> {
                        lastEditWasWordChar = false
                        if (deleteToLineEndLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.yank" in actions -> {
                        lastEditWasWordChar = false
                        if (yankLocked()) {
                            wasYankAction = true
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                        }
                    }
                    "tui.editor.yankPop" in actions -> {
                        lastEditWasWordChar = false
                        if (yankPopLocked()) {
                            wasYankAction = true
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                        }
                    }
                    "tui.editor.undo" in actions -> {
                        lastEditWasWordChar = false
                        if (undoLocked()) {
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                            if (autocompleteList != null || autocompleteJob != null) {
                                if (shouldTriggerAutocompleteLocked()) pendingAutocompleteForce = false
                                else closeAutocompleteLocked()
                            }
                        }
                    }
                    "tui.editor.cursorLeft" in actions -> {
                        lastEditWasWordChar = false
                        moveLeft()
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    "tui.editor.cursorRight" in actions -> {
                        lastEditWasWordChar = false
                        moveRight()
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    "tui.editor.cursorUp" in actions -> {
                        lastEditWasWordChar = false
                        preservePreferredCol = true
                        if (moveUpOrHistoryLocked()) {
                            preservePreferredCol = false
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                        }
                    }
                    "tui.editor.cursorDown" in actions -> {
                        lastEditWasWordChar = false
                        preservePreferredCol = true
                        if (moveDownOrHistoryLocked()) {
                            preservePreferredCol = false
                            pendingFirstLineChange = snapshotFirstLineChangeLocked()
                            pendingChange = snapshotTextForChangeLocked()
                        }
                    }
                    "tui.editor.wordLeft" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = findWordBackward(lines[cursorLine], cursorCol)
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    "tui.editor.wordRight" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = findWordForward(lines[cursorLine], cursorCol)
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    "tui.editor.lineStart" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = 0
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    "tui.editor.lineEnd" in actions -> {
                        lastEditWasWordChar = false
                        cursorCol = lines[cursorLine].length
                        if (autocompleteList != null || autocompleteJob != null) closeAutocompleteLocked()
                    }
                    else -> handledAction = false
                }
            }

            if (!preservePreferredCol) preferredVisualCol = -1
            lastActionWasYank = wasYankAction

            if (!handledAction) {
                val printable = decodePrintableKey(data) ?: return@withLock
                val isWordChar = printable.length == 1 && (printable[0].isLetterOrDigit() || printable[0] == '_')
                if (!isWordChar || !lastEditWasWordChar) {
                    pushUndo()
                }
                lastEditWasWordChar = isWordChar
                val insertLine = cursorLine
                val insertOffset = cursorCol
                insertInline(printable)
                if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                    val strikeScreenCol = screenColumnAtLocked(insertLine, insertOffset)
                    val curScreenCol = screenColumnAtLocked(cursorLine, cursorCol)
                    kinetic.onTypeChar(
                        mode = inputFeedbackMode,
                        lineIndex = insertLine,
                        charOffset = insertOffset,
                        strikeScreenCol = strikeScreenCol,
                        cursorScreenCol = curScreenCol,
                    )
                }
                pendingFirstLineChange = snapshotFirstLineChangeLocked()
                pendingChange = snapshotTextForChangeLocked()
                if (shouldTriggerAutocompleteLocked()) {
                    pendingAutocompleteForce = false
                } else {
                    closeAutocompleteLocked()
                }
            }
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF && kinetic.isActive()) {
                shouldStartKineticTicker = true
            }
        }

        // Invoke external callbacks and launch async autocomplete/ticker outside stateLock to preserve strict lock hierarchy
        if (shouldStartKineticTicker) {
            ensureKineticTickerStarted()
        }
        if (pendingExternalEditor) {
            onExternalEditor?.invoke()
            return
        }
        pendingFirstLineChange?.let { onFirstLineChange?.invoke(it) }
        pendingChange?.let { onChange?.invoke(it) }
        pendingAutocompleteForce?.let { force -> triggerAutocomplete(force = force) }
        pendingSubmit?.let { onSubmit?.invoke(it) }
    }

    private data class DeleteOutcome(val changed: Boolean, val triggerAutocomplete: Boolean)

    private fun handlePasteLocked(rawPasted: String): Boolean {
        val sanitized = sanitizePastedText(rawPasted, multiline = true)
        if (sanitized.isEmpty()) return false
        var norm = sanitized
        var lineCount = 1
        for (i in 0 until norm.length) {
            if (norm[i] == '\n') lineCount++
        }
        if (collapseLargePastes && (lineCount > 10 || norm.length > 1000)) {
            pushUndo()
            val id = ++pasteCounter
            pastes[id] = norm
            val marker = if (lineCount > 1) {
                "[paste #$id +$lineCount lines]"
            } else {
                "[paste #$id ${norm.length} chars]"
            }
            insertInline(marker)
            return true
        }
        if (lineCount == 1 && cursorCol > 0 && looksLikePastedFilePath(norm)) {
            val prevCh = lines[cursorLine][cursorCol - 1]
            if (prevCh.isLetterOrDigit() || prevCh == '_') {
                norm = " $norm"
            }
        }
        val pasteLines = norm.split('\n')
        pushUndo()
        val cur = lines[cursorLine]
        val before = cur.substring(0, cursorCol)
        val after = cur.substring(cursorCol)
        if (pasteLines.size == 1) {
            lines[cursorLine] = before + pasteLines[0] + after
            cursorCol += pasteLines[0].length
            markSingleLineHeightDirtyLocked(cursorLine)
        } else {
            lines[cursorLine] = before + pasteLines.first()
            for (i in 1 until pasteLines.lastIndex) {
                lines.add(cursorLine + i, pasteLines[i])
            }
            lines.add(cursorLine + pasteLines.lastIndex, pasteLines.last() + after)
            cursorLine += pasteLines.lastIndex
            cursorCol = pasteLines.last().length
            markAllLineHeightsDirtyLocked()
        }
        return true
    }

    private fun insertInline(text: String) {
        val cur = lines[cursorLine]
        lines[cursorLine] = cur.substring(0, cursorCol) + text + cur.substring(cursorCol)
        cursorCol += text.length
        markSingleLineHeightDirtyLocked(cursorLine)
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
        kinetic.reset()
        markAllLineHeightsDirtyLocked()
        closeAutocompleteLocked()
    }

    private fun findPasteMarkerSpan(line: String, index: Int, includeEndBoundary: Boolean = false): IntRange? {
        if ("[paste #" !in line && "[image #" !in line && "[file #" !in line) return null
        for (m in ATOMIC_MARKER_REGEX.findAll(line)) {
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
            val deletedCols: Int
            if (markerSpan != null && cursorCol > markerSpan.first) {
                deletedCols = visualColumnBetween(cur, markerSpan.first, markerSpan.last + 1).coerceAtLeast(1)
                lines[cursorLine] = cur.substring(0, markerSpan.first) + cur.substring(markerSpan.last + 1)
                cursorCol = markerSpan.first
            } else {
                val prevCol = prevCodePointIndex(cur, cursorCol)
                deletedCols = visualColumnBetween(cur, prevCol, cursorCol).coerceAtLeast(1)
                lines[cursorLine] = cur.substring(0, prevCol) + cur.substring(cursorCol)
                cursorCol = prevCol
            }
            markSingleLineHeightDirtyLocked(cursorLine)
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = deletedCols,
                )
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
            markAllLineHeightsDirtyLocked()
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = 1,
                )
            }
            closeAutocompleteLocked()
            return DeleteOutcome(changed = true, triggerAutocomplete = false)
        }
        if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
            kinetic.onEmptyBackspace(inputFeedbackMode)
        }
        return DeleteOutcome(changed = false, triggerAutocomplete = false)
    }

    private fun deleteForwardLocked(): Boolean {
        val cur = lines[cursorLine]
        if (cursorCol < cur.length) {
            pushUndo()
            val markerSpan = findPasteMarkerSpan(cur, cursorCol, includeEndBoundary = false)
            val deletedCols: Int
            if (markerSpan != null) {
                deletedCols = visualColumnBetween(cur, markerSpan.first, markerSpan.last + 1).coerceAtLeast(1)
                lines[cursorLine] = cur.substring(0, markerSpan.first) + cur.substring(markerSpan.last + 1)
                cursorCol = markerSpan.first
            } else {
                val nextCol = nextGraphemeEnd(cur, cursorCol)
                deletedCols = visualColumnBetween(cur, cursorCol, nextCol).coerceAtLeast(1)
                lines[cursorLine] = cur.substring(0, cursorCol) + cur.substring(nextCol)
            }
            markSingleLineHeightDirtyLocked(cursorLine)
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = deletedCols,
                )
            }
            return true
        } else if (cursorLine < lines.lastIndex) {
            pushUndo()
            val next = lines.removeAt(cursorLine + 1)
            lines[cursorLine] = cur + next
            markAllLineHeightsDirtyLocked()
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = 1,
                )
            }
            return true
        }
        return false
    }

    private fun deleteWordBackwardLocked(): Boolean {
        val cur = lines[cursorLine]
        val start = findWordBackward(cur, cursorCol)
        if (start < cursorCol) {
            pushUndo()
            val deletedCols = visualColumnBetween(cur, start, cursorCol).coerceAtLeast(1)
            killRing.push(cur.substring(start, cursorCol), prepend = true)
            lines[cursorLine] = cur.substring(0, start) + cur.substring(cursorCol)
            cursorCol = start
            markSingleLineHeightDirtyLocked(cursorLine)
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = deletedCols,
                )
            }
            return true
        }
        if (inputFeedbackMode != EditorInputFeedbackMode.OFF && cursorCol == 0 && cursorLine == 0) {
            kinetic.onEmptyBackspace(inputFeedbackMode)
        }
        return false
    }

    private fun deleteWordForwardLocked(): Boolean {
        val cur = lines[cursorLine]
        val end = findWordForward(cur, cursorCol)
        if (end > cursorCol) {
            pushUndo()
            val deletedCols = visualColumnBetween(cur, cursorCol, end).coerceAtLeast(1)
            killRing.push(cur.substring(cursorCol, end))
            lines[cursorLine] = cur.substring(0, cursorCol) + cur.substring(end)
            markSingleLineHeightDirtyLocked(cursorLine)
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
                kinetic.onDelete(
                    mode = inputFeedbackMode,
                    startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                    spanCols = deletedCols,
                )
            }
            return true
        }
        return false
    }

    private fun deleteToLineStartLocked(): Boolean {
        if (cursorCol == 0) {
            if (inputFeedbackMode != EditorInputFeedbackMode.OFF && cursorLine == 0) {
                kinetic.onEmptyBackspace(inputFeedbackMode)
            }
            return false
        }
        pushUndo()
        val cur = lines[cursorLine]
        val deletedCols = visualColumnBetween(cur, 0, cursorCol).coerceAtLeast(1)
        killRing.push(cur.substring(0, cursorCol), prepend = true)
        lines[cursorLine] = cur.substring(cursorCol)
        cursorCol = 0
        markSingleLineHeightDirtyLocked(cursorLine)
        if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
            kinetic.onDelete(
                mode = inputFeedbackMode,
                startScreenCol = screenColumnAtLocked(cursorLine, 0),
                spanCols = deletedCols,
            )
        }
        return true
    }

    private fun deleteToLineEndLocked(): Boolean {
        val cur = lines[cursorLine]
        if (cursorCol >= cur.length) return false
        pushUndo()
        val deletedCols = visualColumnBetween(cur, cursorCol, cur.length).coerceAtLeast(1)
        killRing.push(cur.substring(cursorCol))
        lines[cursorLine] = cur.substring(0, cursorCol)
        markSingleLineHeightDirtyLocked(cursorLine)
        if (inputFeedbackMode != EditorInputFeedbackMode.OFF) {
            kinetic.onDelete(
                mode = inputFeedbackMode,
                startScreenCol = screenColumnAtLocked(cursorLine, cursorCol),
                spanCols = deletedCols,
            )
        }
        return true
    }

    private fun yankLocked(): Boolean {
        val text = killRing.peek() ?: return false
        pushUndo()
        kinetic.reset()
        lastYankLine = cursorLine
        lastYankStart = cursorCol
        insertInline(text)
        lastYankEnd = cursorCol
        return true
    }

    private fun yankPopLocked(): Boolean {
        if (!lastActionWasYank || lastYankLine != cursorLine) return false
        val cur = lines[cursorLine]
        if (lastYankStart !in 0..lastYankEnd || lastYankEnd > cur.length) return false
        killRing.rotate()
        val text = killRing.peek() ?: return false
        pushUndo()
        kinetic.reset()
        lines[cursorLine] = cur.substring(0, lastYankStart) + text + cur.substring(lastYankEnd)
        cursorCol = lastYankStart + text.length
        lastYankEnd = cursorCol
        markSingleLineHeightDirtyLocked(cursorLine)
        return true
    }

    private fun undoLocked(): Boolean {
        val snap = undoStack.pop() ?: return false
        kinetic.reset()
        lines = snap.lines.toMutableList()
        cursorLine = snap.cursorLine.coerceIn(0, lines.lastIndex)
        cursorCol = snap.cursorCol.coerceIn(0, lines[cursorLine].length)
        pastes.clear()
        pastes.putAll(snap.pastes)
        pasteCounter = snap.pasteCounter
        markAllLineHeightsDirtyLocked()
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
        // Delegate to O(1)-fast-path prevGraphemeStart so CJK paragraphs never rescan from index 0
        return dev.pik.tui.util.prevGraphemeStart(line, index)
    }

    private fun visualColumnBetween(line: String, startOffset: Int, targetOffset: Int): Int {
        val end = targetOffset.coerceIn(startOffset, line.length)
        var w = 0
        var pos = startOffset
        while (pos < end) {
            val c = line[pos]
            val next = if (c.code in 0x20..0x7E && (pos + 1 >= end || line[pos + 1].code in 0x20..0x7E)) {
                pos + 1
            } else {
                nextGraphemeEnd(line, pos).coerceAtMost(end)
            }
            w += if (next == pos + 1 && c.code in 0x20..0x7E) 1 else graphemeWidth(line, pos, next)
            pos = next
        }
        return w
    }

    /**
     * Resolves a grapheme-aligned UTF-16 offset within `[startOffset, endOffset]` matching [targetVisualCol].
     * For non-final wrapped sub-rows (`!isLastSubRow`), clamps strictly before [endOffset] so the cursor
     * stays on the target visual sub-row instead of snapping onto column 0 of the next sub-row.
     */
    private fun offsetAtVisualColumn(
        line: String,
        startOffset: Int,
        endOffset: Int,
        targetVisualCol: Int,
        isLastSubRow: Boolean,
    ): Int {
        if (startOffset >= endOffset || targetVisualCol <= 0) return startOffset
        var w = 0
        var pos = startOffset
        var lastValidStart = startOffset
        while (pos < endOffset) {
            val c = line[pos]
            val next = if (c.code in 0x20..0x7E && (pos + 1 >= endOffset || line[pos + 1].code in 0x20..0x7E)) {
                pos + 1
            } else {
                nextGraphemeEnd(line, pos).coerceAtMost(endOffset)
            }
            val gw = if (next == pos + 1 && c.code in 0x20..0x7E) 1 else graphemeWidth(line, pos, next)
            if (w + gw > targetVisualCol) {
                return pos
            }
            w += gw
            lastValidStart = pos
            pos = next
            if (w == targetVisualCol) {
                return if (!isLastSubRow && pos >= endOffset) lastValidStart else pos
            }
        }
        return if (isLastSubRow) endOffset else lastValidStart
    }

    private fun currentVisualRowAndColLocked(line: String, col: Int, width: Int): Pair<Int, Int> {
        val wrapped = getOrComputeLineWrapLocked(line, width)
        val spans = wrapped.spans
        var s = 0
        var rowIdx = 0
        while (s < spans.size) {
            val startPos = spans[s]
            val endPos = spans[s + 1]
            if (col in startPos until endPos || (col == line.length && endPos == line.length)) {
                return rowIdx to visualColumnBetween(line, startPos, col)
            }
            s += 2
            rowIdx++
        }
        return 0 to visualColumnBetween(line, 0, col.coerceAtMost(line.length))
    }

    private fun moveUpOrHistoryLocked(): Boolean {
        val width = lastContentWidth.coerceAtLeast(4)
        val curLineStr = lines[cursorLine]
        val (subRow, currentVisCol) = if (curLineStr.isEmpty()) 0 to 0 else currentVisualRowAndColLocked(curLineStr, cursorCol, width)
        val targetVisCol = if (preferredVisualCol >= 0) preferredVisualCol else currentVisCol.also { preferredVisualCol = it }

        if (curLineStr.isNotEmpty() && subRow > 0) {
            val wrapped = getOrComputeLineWrapLocked(curLineStr, width)
            val prevStart = wrapped.spans[(subRow - 1) * 2]
            val prevEnd = wrapped.spans[(subRow - 1) * 2 + 1]
            cursorCol = offsetAtVisualColumn(curLineStr, prevStart, prevEnd, targetVisCol, isLastSubRow = false)
            return false
        }
        if (cursorLine > 0) {
            cursorLine--
            val prevLineStr = lines[cursorLine]
            if (prevLineStr.isEmpty()) {
                cursorCol = 0
            } else {
                val prevWrap = getOrComputeLineWrapLocked(prevLineStr, width)
                val lastSubStart = prevWrap.spans[prevWrap.spans.size - 2]
                val lastSubEnd = prevWrap.spans[prevWrap.spans.size - 1]
                cursorCol = offsetAtVisualColumn(prevLineStr, lastSubStart, lastSubEnd, targetVisCol, isLastSubRow = true)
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
        markAllLineHeightsDirtyLocked()
        return true
    }

    private fun moveDownOrHistoryLocked(): Boolean {
        val width = lastContentWidth.coerceAtLeast(4)
        val curLineStr = lines[cursorLine]
        val (subRow, currentVisCol) = if (curLineStr.isEmpty()) 0 to 0 else currentVisualRowAndColLocked(curLineStr, cursorCol, width)
        val targetVisCol = if (preferredVisualCol >= 0) preferredVisualCol else currentVisCol.also { preferredVisualCol = it }

        if (curLineStr.isNotEmpty()) {
            val wrapped = getOrComputeLineWrapLocked(curLineStr, width)
            val totalSubRows = wrapped.spans.size / 2
            if (subRow + 1 < totalSubRows) {
                val nextStart = wrapped.spans[(subRow + 1) * 2]
                val nextEnd = wrapped.spans[(subRow + 1) * 2 + 1]
                val isLast = (subRow + 1) == (totalSubRows - 1)
                cursorCol = offsetAtVisualColumn(curLineStr, nextStart, nextEnd, targetVisCol, isLastSubRow = isLast)
                return false
            }
        }
        if (cursorLine < lines.lastIndex) {
            cursorLine++
            val nextLineStr = lines[cursorLine]
            if (nextLineStr.isEmpty()) {
                cursorCol = 0
            } else {
                val nextWrap = getOrComputeLineWrapLocked(nextLineStr, width)
                val totalSubRows = nextWrap.spans.size / 2
                val firstEnd = nextWrap.spans[1]
                cursorCol = offsetAtVisualColumn(nextLineStr, 0, firstEnd, targetVisCol, isLastSubRow = totalSubRows == 1)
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
        markAllLineHeightsDirtyLocked()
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
                        maxVisibleProvider = { ((tui?.terminal?.rows ?: 24) / 3).coerceIn(3, 8) },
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
        markAllLineHeightsDirtyLocked()
        closeAutocompleteLocked()
        return true
    }

    override fun render(width: Int): List<String> = stateLock.withLock {
        val maxVisibleRows = maxVisibleRowsProvider?.invoke()?.coerceAtLeast(3)
            ?: ((tui?.terminal?.rows ?: 24) * 3 / 10).coerceAtLeast(5)
        val curTheme = theme
        val curPlaceholder = placeholder
        val useHardwareCursor = tui?.showHardwareCursor == true
        val colorSupport = tui?.terminal?.colorSupport ?: TerminalColorSupport.TRUECOLOR
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxRows == maxVisibleRows &&
            cachedVersion == renderVersion &&
            cachedTheme == curTheme &&
            cachedPlaceholder == curPlaceholder &&
            cachedUseHardwareCursor == useHardwareCursor &&
            cachedColorSupport == colorSupport
        ) {
            return@withLock existing
        }

        val isHorizon = curTheme.borderStyle == BorderStyle.HORIZON
        val isBoxed = curTheme.borderStyle == BorderStyle.SQUARE || curTheme.borderStyle == BorderStyle.ROUNDED
        val (leftMargin, boxW, rightMargin) = computeHorizonGeometry(width, curTheme)
        val useMargins = isHorizon || leftMargin > 0 || rightMargin > 0
        lastRenderWidth = width
        val promptPrefix = curTheme.promptPrefix
        val promptW = if (promptPrefix.isEmpty()) 0 else visibleWidth(promptPrefix)
        val leftEdge = if (isHorizon) curTheme.leftEdgeAccent else ""
        val leftEdgeW = if (leftEdge.isEmpty()) 0 else visibleWidth(leftEdge)
        val horizonLeadPad = if (isHorizon && leftEdgeW == 0) 2 else 0
        // Reserve 1 trailing column for the end-of-line cursor space so the cursor never clips
        // or splits APC markers when a user types right up to the right edge of a line.
        val contentWidth = when {
            isHorizon -> (boxW - leftEdgeW - horizonLeadPad - promptW - 2).coerceAtLeast(4)
            isBoxed -> (boxW - 5 - promptW).coerceAtLeast(4)
            else -> (width - 3 - promptW).coerceAtLeast(4)
        }
        lastContentWidth = contentWidth
        val kineticActive = inputFeedbackMode != EditorInputFeedbackMode.OFF && focused && width >= 8 && kinetic.isActive()
        val kineticPalette = curTheme.kineticPalette
        val cursorSnap = if (kineticActive) kinetic.cursorSnapshot(inputFeedbackMode, kineticPalette) else null
        val textStartCol = when {
            isHorizon -> leftMargin + leftEdgeW + horizonLeadPad + promptW
            isBoxed -> leftMargin + 2 + promptW
            else -> 1 + promptW
        }
        val maxInnerScreenCol = when {
            isHorizon -> (leftMargin + boxW - 2).coerceAtLeast(textStartCol)
            isBoxed -> (leftMargin + boxW - 3).coerceAtLeast(textStartCol)
            else -> (width - 1).coerceAtLeast(textStartCol)
        }
        val allowKineticBlockCursor = !useHardwareCursor

        val (slice, scrollTop, totalVisualRows, cursorScreenCol) = buildVisibleVisualRowsLocked(
            contentWidth = contentWidth,
            maxVisible = maxVisibleRows,
            kineticActive = kineticActive,
            palette = kineticPalette,
            cursorSnap = cursorSnap,
            textStartCol = textStartCol,
            maxInnerScreenCol = maxInnerScreenCol,
            hasSurfaceBg = curTheme.surfaceBg != null,
            useHardwareCursor = !allowKineticBlockCursor,
        )
        val aboveCount = scrollTop
        val belowCount = (totalVisualRows - (scrollTop + slice.size)).coerceAtLeast(0)

        val canvasMarginL = if (leftMargin > 0) {
            val sp = " ".repeat(leftMargin)
            curTheme.canvasBg?.invoke(sp) ?: sp
        } else {
            ""
        }
        val canvasMarginR = if (rightMargin > 0) {
            val sp = " ".repeat(rightMargin)
            curTheme.canvasBg?.invoke(sp) ?: sp
        } else {
            ""
        }
        fun wrapHorizonMargin(innerLine: String): String =
            if (leftMargin == 0 && rightMargin == 0) innerLine else "$canvasMarginL$innerLine$canvasMarginR"

        var acTopPad = 0
        var acSidePad = 0
        var acRawCount = 0
        var acClickW = 0
        val acLines = autocompleteList?.let { ac ->
            if (curTheme.autocompleteRounded && boxW >= 8) {
                val acInnerW = (boxW - 2).coerceAtLeast(4)
                val rawAc = ac.render(acInnerW)
                acTopPad = 1
                acSidePad = 1
                acRawCount = rawAc.size
                acClickW = acInnerW
                val acBorderFn = curTheme.autocompleteBorderColor ?: curTheme.borderColor
                val wall = acBorderFn("│")
                val topBar = acBorderFn("╭" + "─".repeat(acInnerW) + "╮")
                val botBar = acBorderFn("╰" + "─".repeat(acInnerW) + "╯")
                buildList(rawAc.size + 2) {
                    add(wrapHorizonMargin(topBar))
                    for (ln in rawAc) {
                        val fitted = padToWidth(truncateToWidth(ln, acInnerW, ellipsis = ""), acInnerW)
                        val styled = curTheme.autocompleteBg?.invoke(fitted) ?: fitted
                        add(wrapHorizonMargin("$wall$styled$wall"))
                    }
                    add(wrapHorizonMargin(botBar))
                }
            } else {
                val renderW = if (useMargins) boxW else if (isBoxed) (width - 2).coerceAtLeast(4) else width
                val rawAc = ac.render(renderW)
                acRawCount = rawAc.size
                acClickW = if (useMargins) boxW else if (curTheme.autocompleteBg != null) width else renderW
                if (useMargins) {
                    rawAc.map { ln ->
                        val inner = curTheme.autocompleteBg?.invoke(padToWidth(ln, boxW)) ?: padToWidth(ln, boxW)
                        wrapHorizonMargin(inner)
                    }
                } else if (curTheme.autocompleteBg != null) {
                    rawAc.map { ln -> curTheme.autocompleteBg.invoke(padToWidth(ln, width)) }
                } else {
                    rawAc
                }
            }
        }

        val out = ArrayList<String>(slice.size + 5 + (acLines?.size ?: 0))
        if (acLines != null && curTheme.autocompleteAbove) {
            lastAcStartRow = out.size + acTopPad
            lastAcRowCount = acRawCount
            lastAcBoxStartCol = (if (useMargins) leftMargin else 0) + acSidePad
            lastAcBoxWidth = acClickW
            out.addAll(acLines)
        }
        val baseTopBorder = if (useMargins) wrapHorizonMargin(renderTopBorder(boxW, aboveCount)) else renderTopBorder(width, aboveCount)
        out += if (kineticActive) {
            kinetic.collectRowOverlays(
                targetRow = 0,
                minCol = if (isHorizon) leftMargin else leftMargin + 1,
                maxColInclusive = if (isHorizon) (leftMargin + boxW - 1).coerceAtLeast(leftMargin) else (leftMargin + boxW - 2).coerceAtLeast(leftMargin + 1),
                palette = kineticPalette,
                cursorSnap = cursorSnap,
                cursorCol = cursorScreenCol,
                muzzleJetCol = -1,
                out = overlayScratch,
            )
            patchBorderLineWithKineticCells(baseTopBorder, overlayScratch, curTheme.borderColor)
        } else {
            baseTopBorder
        }

        val vBarLeft = if (isBoxed) (curTheme.leftBorderColor ?: curTheme.borderColor)("│") else ""
        val vBarRight = if (isBoxed) (curTheme.rightBorderColor ?: curTheme.borderColor)("│") else ""
        val continuationPad = if (promptW > 0) " ".repeat(promptW) else ""
        val promptKick = if (kineticActive) kinetic.promptKickKind() else PromptKickKind.NONE
        val effectivePrompt = if (kineticActive && promptPrefix.isNotEmpty()) {
            applyPromptRecoil(promptPrefix, promptKick, kineticPalette)
        } else {
            promptPrefix
        }
        val effectiveLeftEdge = if (kineticActive && leftEdge.isNotEmpty() && promptPrefix.isEmpty()) {
            applyLeftEdgeRecoil(leftEdge, promptKick, kineticPalette)
        } else {
            leftEdge
        }
        val horizonLeadStr = if (horizonLeadPad > 0) " ".repeat(horizonLeadPad) else effectiveLeftEdge
        fun formatEditorRow(rowContent: String): String {
            if (isHorizon) {
                val combined = horizonLeadStr + rowContent
                val inner = truncateToWidth(combined, boxW, ellipsis = "", pad = true)
                val styled = curTheme.surfaceBg?.invoke(inner) ?: inner
                return wrapHorizonMargin(styled)
            }
            if (!isBoxed) {
                return if (width <= 1) truncateToWidth(rowContent, width.coerceAtLeast(0), ellipsis = "")
                else " " + truncateToWidth(rowContent, width - 1, ellipsis = "")
            }
            if (boxW <= 2) {
                return wrapHorizonMargin(truncateToWidth(rowContent, boxW.coerceAtLeast(0), ellipsis = "", pad = true))
            }
            val avail = boxW - 2
            val innerText = if (avail >= 3) {
                " " + truncateToWidth(rowContent, avail - 2, ellipsis = "", pad = true) + " "
            } else {
                truncateToWidth(rowContent, avail, ellipsis = "", pad = true)
            }
            val styledInner = curTheme.surfaceBg?.invoke(innerText) ?: innerText
            return wrapHorizonMargin("$vBarLeft$styledInner$vBarRight")
        }

        val isEmpty = lines.size == 1 && lines[0].isEmpty()
        if (isEmpty && curPlaceholder.isNotEmpty()) {
            val rowContent = if (focused) {
                val cursorCell = if (kineticActive && allowKineticBlockCursor && cursorSnap?.blockGlyph != null) {
                    renderFakeCursor(buildKineticBlockCursor(cursorSnap, kineticPalette, curTheme.surfaceBg != null))
                } else {
                    renderFakeCursor(" ")
                }
                if (kineticActive && kinetic.activeParticles() > 0) {
                    // Keep the vacated line clean while final-char backspace fireworks bloom, then restore placeholder on settle
                    val trail = renderTrailingRowParticlesLocked(
                        startEmptyScreenCol = textStartCol + 1,
                        maxEmptyScreenCol = maxInnerScreenCol,
                        palette = kineticPalette,
                        cursorSnap = cursorSnap,
                        cursorScreenCol = textStartCol,
                        muzzleJetScreenCol = -1,
                        hasSurfaceBg = curTheme.surfaceBg != null,
                    )
                    effectivePrompt + CURSOR_MARKER + cursorCell + trail
                } else {
                    val hint = curTheme.placeholderStyle(truncateToWidth(curPlaceholder, (contentWidth - 1).coerceAtLeast(1)))
                    effectivePrompt + CURSOR_MARKER + cursorCell + hint
                }
            } else {
                promptPrefix + curTheme.placeholderStyle(truncateToWidth(curPlaceholder, contentWidth))
            }
            out += formatEditorRow(rowContent)
        } else {
            for (idx in slice.indices) {
                val lead = if (idx == 0 && scrollTop == 0) effectivePrompt else continuationPad
                out += formatEditorRow(lead + slice[idx])
            }
        }
        val baseBottomBorder = if (useMargins) wrapHorizonMargin(renderBottomBorder(boxW, belowCount)) else renderBottomBorder(width, belowCount)
        out += if (kineticActive) {
            kinetic.collectRowOverlays(
                targetRow = 2,
                minCol = if (isHorizon) leftMargin else leftMargin + 1,
                maxColInclusive = if (isHorizon) (leftMargin + boxW - 1).coerceAtLeast(leftMargin) else (leftMargin + boxW - 2).coerceAtLeast(leftMargin + 1),
                palette = kineticPalette,
                cursorSnap = cursorSnap,
                cursorCol = cursorScreenCol,
                muzzleJetCol = -1,
                out = overlayScratch,
            )
            patchBorderLineWithKineticCells(
                borderLine = baseBottomBorder,
                overlays = overlayScratch,
                borderColor = curTheme.borderColor,
                allowSpaceCells = isHorizon && '─' !in baseBottomBorder,
            )
        } else {
            baseBottomBorder
        }

        curTheme.externalFooterRenderer?.invoke(width)?.let { footerLine ->
            out += truncateToWidth(footerLine, width, ellipsis = "")
        }

        if (acLines != null && !curTheme.autocompleteAbove) {
            lastAcStartRow = out.size + acTopPad
            lastAcRowCount = acRawCount
            lastAcBoxStartCol = (if (useMargins) leftMargin else 0) + acSidePad
            lastAcBoxWidth = acClickW
            out.addAll(acLines)
        } else if (acLines == null) {
            lastAcStartRow = -1
            lastAcRowCount = 0
        }

        cachedWidth = width
        cachedMaxRows = maxVisibleRows
        cachedVersion = renderVersion
        cachedTheme = curTheme
        cachedPlaceholder = curPlaceholder
        cachedUseHardwareCursor = useHardwareCursor
        cachedColorSupport = colorSupport
        lastRenderedLineCount = out.size
        cachedLines = out
        out
    }

    protected open fun renderTopBorder(width: Int, aboveCount: Int): String {
        val curTheme = theme
        val explicitStatus = embeddedStatus?.takeIf { it.isNotBlank() }
        val status = (explicitStatus ?: idleStatusLeftProvider?.invoke(width))?.takeIf { it.isNotBlank() }
        val rightStatus = (embeddedStatusRight ?: if (explicitStatus == null) idleStatusRightProvider?.invoke(width) else null)
            ?.takeIf { it.isNotBlank() }
        val cached = cachedTopBorderLine
        if (cached != null &&
            cachedTopBorderWidth == width &&
            cachedTopBorderAbove == aboveCount &&
            cachedTopBorderTheme === curTheme &&
            cachedTopBorderLeft == status &&
            cachedTopBorderRight == rightStatus
        ) {
            return cached
        }
        val overflow = if (aboveCount > 0) "↑ $aboveCount more" else ""
        val leftLabel = buildString {
            if (status != null) append(status)
            if (overflow.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(overflow)
            }
        }
        val customTop = curTheme.topBorderRenderer
        val built = if (customTop != null) {
            truncateToWidth(customTop.invoke(width, leftLabel, rightStatus.orEmpty()), width, ellipsis = "")
        } else if (curTheme.borderStyle == BorderStyle.NONE || curTheme.borderStyle == BorderStyle.HORIZON) {
            if (width <= 2) curTheme.borderColor("─".repeat(width.coerceAtLeast(0)))
            else {
                val label = if (leftLabel.isEmpty()) "" else " $leftLabel "
                if (label.isEmpty() && rightStatus == null) curTheme.borderColor("─".repeat(width))
                else {
                    val rLabel = if (rightStatus != null) " $rightStatus " else ""
                    val lW = visibleWidth(label)
                    val rW = visibleWidth(rLabel)
                    if (rLabel.isNotEmpty() && lW + rW + 4 <= width) {
                        val mid = (width - 4 - lW - rW).coerceAtLeast(0)
                        curTheme.borderColor("──") + label + curTheme.borderColor("─".repeat(mid)) + rLabel + curTheme.borderColor("──")
                    } else {
                        val clippedLabel = if (lW + 2 > width) truncateToWidth(label, (width - 2).coerceAtLeast(1)) else label
                        val clippedW = visibleWidth(clippedLabel)
                        val rightFill = (width - clippedW - 2).coerceAtLeast(0)
                        curTheme.borderColor("──") + clippedLabel + curTheme.borderColor("─".repeat(rightFill))
                    }
                }
            }
        } else if (width < 2) {
            curTheme.borderColor("─".repeat(width.coerceAtLeast(0)))
        } else {
            val tl = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╭" else "┌"
            val tr = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╮" else "┐"
            val innerCols = (width - 2).coerceAtLeast(0)
            val lPart = if (leftLabel.isNotEmpty()) " $leftLabel " else ""
            val rPart = if (rightStatus != null) " $rightStatus " else ""
            val lW = visibleWidth(lPart)
            val rW = visibleWidth(rPart)
            when {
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
        cachedTopBorderWidth = width
        cachedTopBorderAbove = aboveCount
        cachedTopBorderLeft = status
        cachedTopBorderRight = rightStatus
        cachedTopBorderTheme = curTheme
        cachedTopBorderLine = built
        return built
    }

    protected open fun renderBottomBorder(width: Int, belowCount: Int): String {
        val curTheme = theme
        val cached = cachedBottomBorderLine
        if (cached != null &&
            cachedBottomBorderWidth == width &&
            cachedBottomBorderBelow == belowCount &&
            cachedBottomBorderTheme === curTheme
        ) {
            return cached
        }
        val customBottom = curTheme.bottomBorderRenderer
        val built = if (customBottom != null) {
            truncateToWidth(customBottom.invoke(width, belowCount), width, ellipsis = "")
        } else if (curTheme.borderStyle == BorderStyle.NONE || curTheme.borderStyle == BorderStyle.HORIZON) {
            if (belowCount <= 0 || width <= 2) curTheme.borderColor("─".repeat(width.coerceAtLeast(0)))
            else {
                val tag = " ↓ $belowCount more "
                val tagW = visibleWidth(tag)
                if (tagW + 2 > width) curTheme.borderColor("─".repeat(width))
                else {
                    val rightFill = (width - tagW - 2).coerceAtLeast(0)
                    curTheme.borderColor("──") + AnsiColors.dim(tag) + curTheme.borderColor("─".repeat(rightFill))
                }
            }
        } else if (width < 2) {
            curTheme.borderColor("─".repeat(width.coerceAtLeast(0)))
        } else {
            val bl = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╰" else "└"
            val br = if (curTheme.borderStyle == BorderStyle.ROUNDED) "╯" else "┘"
            val innerCols = (width - 2).coerceAtLeast(0)
            if (belowCount <= 0) curTheme.borderColor(bl + "─".repeat(innerCols) + br)
            else {
                val tag = " ↓ $belowCount more "
                val tagW = visibleWidth(tag)
                if (tagW + 2 > innerCols) curTheme.borderColor(bl + "─".repeat(innerCols) + br)
                else {
                    val rem = (innerCols - 1 - tagW).coerceAtLeast(0)
                    curTheme.borderColor("${bl}─") + curTheme.placeholderStyle(tag) + curTheme.borderColor("─".repeat(rem) + br)
                }
            }
        }
        cachedBottomBorderWidth = width
        cachedBottomBorderBelow = belowCount
        cachedBottomBorderTheme = curTheme
        cachedBottomBorderLine = built
        return built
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
        }
        val maxEntries = maxOf(lines.size * 2, 256)
        val hit = wrapCacheByLine[line]
        if (hit != null) {
            if (wrapCacheByLine.size > maxEntries * 3 / 4) {
                wrapCacheByLine.remove(line)
                wrapCacheByLine[line] = hit
            }
            return hit
        }
        if (wrapCacheByLine.size >= maxEntries) {
            val iter = wrapCacheByLine.entries.iterator()
            var evict = (wrapCacheByLine.size - maxEntries + 32).coerceAtLeast(1)
            while (evict > 0 && iter.hasNext()) {
                iter.next()
                iter.remove()
                evict--
            }
        }
        val ascii = isPrintableAscii(line)
        if (ascii && line.length <= contentWidth) {
            val entry = CachedLineWrap(intArrayOf(0, line.length), listOf(line))
            wrapCacheByLine[line] = entry
            return entry
        }
        val spanList = ArrayList<Int>(4)
        val chunks = ArrayList<String>(2)
        val len = line.length
        var pos = 0
        if (ascii) {
            while (pos < len) {
                val startPos = pos
                val limit = minOf(len, startPos + contentWidth)
                var endPos = limit
                if (limit < len) {
                    // Break cleanly at last whitespace within [startPos, limit)
                    var spaceIdx = limit - 1
                    while (spaceIdx > startPos && !line[spaceIdx].isWhitespace()) {
                        spaceIdx--
                    }
                    if (spaceIdx > startPos && line[spaceIdx].isWhitespace()) {
                        endPos = spaceIdx + 1
                    }
                }
                spanList.add(startPos)
                spanList.add(endPos)
                chunks.add(if (startPos == 0 && endPos == len) line else line.substring(startPos, endPos))
                pos = endPos
            }
        } else {
            while (pos < len) {
                val startPos = pos
                var w = 0
                var lastSpaceBreak = -1
                while (pos < len) {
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
                chunks.add(if (startPos == 0 && endPos == len) line else line.substring(startPos, endPos))
            }
        }
        val entry = CachedLineWrap(IntArray(spanList.size) { spanList[it] }, chunks)
        wrapCacheByLine[line] = entry
        return entry
    }

    private data class VisibleRowsWindow(
        val rows: List<String>,
        val scrollTop: Int,
        val totalRows: Int,
        val cursorScreenCol: Int,
    )

    private fun computeLineHeightLocked(line: String, contentWidth: Int): Int =
        if (line.isEmpty()) 1 else getOrComputeLineWrapLocked(line, contentWidth).plainChunks.size.coerceAtLeast(1)

    private fun applyPromptRecoil(
        promptPrefix: String,
        kick: PromptKickKind,
        palette: EditorKineticPalette,
    ): String {
        if (kick == PromptKickKind.NONE) return promptPrefix
        val plain = stripAnsi(promptPrefix)
        if (plain.isEmpty()) return promptPrefix
        val first = plain[0]
        val rest = if (plain.length > 1) plain.substring(1) else ""
        return when (first) {
            '›' -> when (kick) {
                PromptKickKind.TYPE_SINGLE -> AnsiColors.bold(fgRgbCode(palette.hot) + "▸\u001B[39m") + rest
                PromptKickKind.TYPE_COMBO -> AnsiColors.bold(fgRgbCode(palette.hot) + "»\u001B[39m") + rest
                PromptKickKind.DELETE -> AnsiColors.bold(fgRgbCode(palette.fireworkGold) + "‹\u001B[39m") + rest
                PromptKickKind.EMPTY_BUMP -> fgRgbCode(palette.mutedText) + "·\u001B[39m" + rest
                PromptKickKind.NONE -> promptPrefix
            }
            '!' -> when (kick) {
                PromptKickKind.TYPE_SINGLE, PromptKickKind.TYPE_COMBO ->
                    AnsiColors.bold(fgRgbCode(palette.hot) + "!\u001B[39m") + rest
                PromptKickKind.DELETE ->
                    AnsiColors.bold(fgRgbCode(palette.fireworkCore) + "!\u001B[39m") + rest
                PromptKickKind.EMPTY_BUMP ->
                    fgRgbCode(palette.mutedText) + "!\u001B[39m" + rest
                PromptKickKind.NONE -> promptPrefix
            }
            else -> promptPrefix
        }
    }

    private fun applyLeftEdgeRecoil(
        leftEdge: String,
        kick: PromptKickKind,
        palette: EditorKineticPalette,
    ): String {
        if (kick == PromptKickKind.NONE) return leftEdge
        val plain = stripAnsi(leftEdge)
        if (plain.isEmpty() || plain[0] != '▏') return leftEdge
        val rest = if (plain.length > 1) plain.substring(1) else ""
        return when (kick) {
            PromptKickKind.TYPE_SINGLE -> "\u001B[1m" + fgRgbCode(palette.peak) + "▏\u001B[22m\u001B[39m" + rest
            PromptKickKind.TYPE_COMBO -> "\u001B[1m" + fgRgbCode(palette.hot) + "▏\u001B[22m\u001B[39m" + rest
            PromptKickKind.DELETE -> "\u001B[1m" + fgRgbCode(palette.fireworkGold) + "▏\u001B[22m\u001B[39m" + rest
            PromptKickKind.EMPTY_BUMP -> fgRgbCode(palette.mutedText) + "▏\u001B[39m" + rest
            PromptKickKind.NONE -> leftEdge
        }
    }

    private fun fgRgbCode(c: RgbColor): String = AnsiColors.fgRgb(c.r, c.g, c.b)

    private fun buildKineticBlockCursor(
        snap: KineticCursorSnapshot,
        palette: EditorKineticPalette,
        hasSurfaceBg: Boolean,
    ): String {
        val glyph = snap.blockGlyph ?: return " "
        val fg = snap.blockFg
        val bg = snap.blockBg
        val surf = if (hasSurfaceBg) palette.surfaceBg else null
        return buildString(56) {
            append("\u001B[27m")
            if (snap.blockBold) append("\u001B[1m")
            if (fg != null) append(AnsiColors.fgRgb(fg.r, fg.g, fg.b))
            if (bg != null) append(AnsiColors.bgRgb(bg.r, bg.g, bg.b))
            append(glyph)
            if (snap.blockBold) append("\u001B[22m")
            if (fg != null) append("\u001B[39m")
            if (bg != null) {
                if (surf != null) append(AnsiColors.bgRgb(surf.r, surf.g, surf.b)) else append("\u001B[49m")
            }
        }
    }

    private fun buildKineticMidLineCursor(at: String, snap: KineticCursorSnapshot): String {
        val fg = snap.midLineFg ?: return at
        return buildString(at.length + 32) {
            if (snap.midLineBold) append("\u001B[1m")
            append(AnsiColors.fgRgb(fg.r, fg.g, fg.b))
            append(at)
            if (snap.midLineBold) append("\u001B[22m")
            append("\u001B[39m")
        }
    }

    private fun styleBeforeChunkWithFlashesLocked(
        lineIdx: Int,
        chunkStartOffset: Int,
        before: String,
        palette: EditorKineticPalette,
        hasSurfaceBg: Boolean,
    ): String {
        if (before.isEmpty()) return before
        var anyFlash = false
        var pos = 0
        val len = before.length
        while (pos < len) {
            val next = nextGraphemeEnd(before, pos)
            if (kinetic.charFlashStyle(lineIdx, chunkStartOffset + pos, palette) != null) {
                anyFlash = true
                break
            }
            pos = next
        }
        if (!anyFlash) return before

        val surf = if (hasSurfaceBg) palette.surfaceBg else null
        val sb = StringBuilder(len + 64)
        var runStart = 0
        pos = 0
        while (pos < len) {
            val next = nextGraphemeEnd(before, pos)
            val style = kinetic.charFlashStyle(lineIdx, chunkStartOffset + pos, palette)
            if (style != null) {
                if (pos > runStart) sb.append(before, runStart, pos)
                if (style.bold) sb.append("\u001B[1m")
                sb.append(AnsiColors.fgRgb(style.fg.r, style.fg.g, style.fg.b))
                if (style.bg != null) sb.append(AnsiColors.bgRgb(style.bg.r, style.bg.g, style.bg.b))
                sb.append(before, pos, next)
                if (style.bold) sb.append("\u001B[22m")
                sb.append("\u001B[39m")
                if (style.bg != null) {
                    if (surf != null) sb.append(AnsiColors.bgRgb(surf.r, surf.g, surf.b)) else sb.append("\u001B[49m")
                }
                runStart = next
            }
            pos = next
        }
        if (runStart < len) sb.append(before, runStart, len)
        return sb.toString()
    }

    private fun renderTrailingRowParticlesLocked(
        startEmptyScreenCol: Int,
        maxEmptyScreenCol: Int,
        palette: EditorKineticPalette,
        cursorSnap: KineticCursorSnapshot?,
        cursorScreenCol: Int,
        muzzleJetScreenCol: Int,
        hasSurfaceBg: Boolean,
    ): String {
        if (startEmptyScreenCol > maxEmptyScreenCol) return ""
        kinetic.collectRowOverlays(
            targetRow = 1,
            minCol = startEmptyScreenCol,
            maxColInclusive = maxEmptyScreenCol,
            palette = palette,
            cursorSnap = cursorSnap,
            cursorCol = cursorScreenCol,
            muzzleJetCol = muzzleJetScreenCol,
            out = overlayScratch,
        )
        if (overlayScratch.isEmpty()) return ""
        val sb = StringBuilder(overlayScratch.size * 24)
        var curCol = startEmptyScreenCol
        for (i in overlayScratch.indices) {
            val ov = overlayScratch[i]
            if (ov.col < curCol || ov.col > maxEmptyScreenCol) continue
            val gap = ov.col - curCol
            if (gap > 0) {
                repeat(gap) { sb.append(' ') }
                curCol = ov.col
            }
            if (ov.bold) sb.append("\u001B[1m")
            sb.append(AnsiColors.fgRgb(ov.fg.r, ov.fg.g, ov.fg.b))
            sb.append(ov.glyph)
            if (ov.bold) sb.append("\u001B[22m")
            sb.append("\u001B[39m")
            curCol++
        }
        // Preserve surfaceBg seamlessly if caller wraps innerText
        if (hasSurfaceBg && palette.surfaceBg != null) {
            // fg/bold already reset without touching bg; nothing extra needed
        }
        return sb.toString()
    }

    /**
     * Windowed visual-row builder: maintains cached per-line wrapped heights incrementally in O(1)
     * on single-line edits so typing in huge multi-line drafts only wraps the visible viewport lines.
     */
    private fun buildVisibleVisualRowsLocked(
        contentWidth: Int,
        maxVisible: Int,
        kineticActive: Boolean = false,
        palette: EditorKineticPalette = EditorKineticPalette.DARK,
        cursorSnap: KineticCursorSnapshot? = null,
        textStartCol: Int = 4,
        maxInnerScreenCol: Int = 78,
        hasSurfaceBg: Boolean = false,
        useHardwareCursor: Boolean = false,
    ): VisibleRowsWindow {
        if (lines.isEmpty()) return VisibleRowsWindow(listOf(""), 0, 1, textStartCol)

        val lineCount = lines.size
        if (rowHeightsAllDirty || rowHeightsWidth != contentWidth || rowHeights.size != lineCount) {
            val heights = if (rowHeights.size == lineCount) rowHeights else IntArray(lineCount)
            var sum = 0
            for (i in 0 until lineCount) {
                val h = computeLineHeightLocked(lines[i], contentWidth)
                heights[i] = h
                sum += h
            }
            rowHeights = heights
            rowHeightsWidth = contentWidth
            rowHeightsTotal = sum
            rowHeightsAllDirty = false
            dirtyHeightLine = -1
        } else if (dirtyHeightLine in 0 until lineCount) {
            val idx = dirtyHeightLine
            val oldH = rowHeights[idx]
            val newH = computeLineHeightLocked(lines[idx], contentWidth)
            rowHeights[idx] = newH
            rowHeightsTotal += (newH - oldH)
            dirtyHeightLine = -1
        }

        val totalRows = rowHeightsTotal
        var rowsBeforeCursor = 0
        for (i in 0 until cursorLine) {
            rowsBeforeCursor += rowHeights[i]
        }
        val curLine = lines[cursorLine]
        var cursorSubRow = 0
        var computedCursorScreenCol = textStartCol
        if (curLine.isNotEmpty()) {
            val spans = getOrComputeLineWrapLocked(curLine, contentWidth).spans
            var s = 0
            while (s < spans.size) {
                val startPos = spans[s]
                val endPos = spans[s + 1]
                if (cursorCol in startPos until endPos || (cursorCol == curLine.length && endPos == curLine.length)) {
                    computedCursorScreenCol = textStartCol + visualColumnBetween(curLine, startPos, cursorCol)
                    break
                }
                s += 2
                cursorSubRow++
            }
        }
        val cursorVisualRow = rowsBeforeCursor + cursorSubRow

        val scrollTop = (cursorVisualRow - maxVisible + 1).coerceAtLeast(0)
            .coerceAtMost((totalRows - maxVisible).coerceAtLeast(0))
        val windowEnd = minOf(scrollTop + maxVisible, totalRows)
        val out = ArrayList<String>((windowEnd - scrollTop).coerceAtLeast(1))

        var rowOffset = 0
        for (lineIdx in 0 until lineCount) {
            val h = rowHeights[lineIdx]
            val lineEndRow = rowOffset + h
            if (lineEndRow <= scrollTop) {
                rowOffset = lineEndRow
                continue
            }
            if (rowOffset >= windowEnd) break

            val line = lines[lineIdx]
            val isCursorLine = lineIdx == cursorLine
            if (line.isEmpty()) {
                if (isCursorLine && focused) {
                    val cursorCell = if (kineticActive && !useHardwareCursor && cursorSnap?.blockGlyph != null) {
                        renderFakeCursor(buildKineticBlockCursor(cursorSnap, palette, hasSurfaceBg))
                    } else {
                        renderFakeCursor(" ")
                    }
                    val trail = if (kineticActive) {
                        renderTrailingRowParticlesLocked(
                            startEmptyScreenCol = textStartCol + 1,
                            maxEmptyScreenCol = maxInnerScreenCol,
                            palette = palette,
                            cursorSnap = cursorSnap,
                            cursorScreenCol = textStartCol,
                            muzzleJetScreenCol = textStartCol + 1,
                            hasSurfaceBg = hasSurfaceBg,
                        )
                    } else {
                        ""
                    }
                    out.add(CURSOR_MARKER + cursorCell + trail)
                } else {
                    out.add("")
                }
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
                        val onBlankEol = atEnd <= localCol
                        if (!kineticActive) {
                            out.add(before + CURSOR_MARKER + renderFakeCursor(at) + after)
                        } else {
                            val styledBefore = styleBeforeChunkWithFlashesLocked(
                                lineIdx = lineIdx,
                                chunkStartOffset = startPos,
                                before = before,
                                palette = palette,
                                hasSurfaceBg = hasSurfaceBg,
                            )
                            val cursorCell = when {
                                useHardwareCursor || cursorSnap == null -> renderFakeCursor(at)
                                onBlankEol && cursorSnap.blockGlyph != null ->
                                    renderFakeCursor(buildKineticBlockCursor(cursorSnap, palette, hasSurfaceBg))
                                !onBlankEol && cursorSnap.midLineFg != null ->
                                    renderFakeCursor(buildKineticMidLineCursor(at, cursorSnap))
                                else -> renderFakeCursor(at)
                            }
                            val beforeW = visualColumnBetween(chunk, 0, localCol)
                            val atW = if (onBlankEol) 1 else visualColumnBetween(chunk, localCol, atEnd)
                            val afterW = if (after.isEmpty()) 0 else visualColumnBetween(chunk, atEnd, chunk.length)
                            val rowCursorScreenCol = textStartCol + beforeW
                            val emptyStart = rowCursorScreenCol + atW + afterW
                            val muzzleCol = if (onBlankEol && after.isEmpty()) rowCursorScreenCol + 1 else -1
                            val trail = renderTrailingRowParticlesLocked(
                                startEmptyScreenCol = emptyStart,
                                maxEmptyScreenCol = maxInnerScreenCol,
                                palette = palette,
                                cursorSnap = cursorSnap,
                                cursorScreenCol = rowCursorScreenCol,
                                muzzleJetScreenCol = muzzleCol,
                                hasSurfaceBg = hasSurfaceBg,
                            )
                            out.add(styledBefore + CURSOR_MARKER + cursorCell + after + trail)
                        }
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
            cursorScreenCol = computedCursorScreenCol,
        )
    }

    private companion object {
        const val KINETIC_TICK_MS: Long = 16L
        val PASTE_MARKER_REGEX = Regex("\\[paste #(\\d+) [^\\]]+\\]")
        val ATOMIC_MARKER_REGEX = Regex("\\[(?:paste|image|file) #(\\d+) [^\\]]+\\]")
    }
}
