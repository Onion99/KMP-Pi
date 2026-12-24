package dev.pi.tui.core

import dev.pi.tui.input.isKeyRelease
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.FAKE_CURSOR_START
import dev.pi.tui.util.SEGMENT_RESET
import dev.pi.tui.util.compositeTuiLine
import dev.pi.tui.util.extractPlainColumnRange
import dev.pi.tui.util.extractSegments
import dev.pi.tui.util.findLineColumnRange
import dev.pi.tui.util.findWordColumnRange
import dev.pi.tui.util.highlightColumnRangeWithAnsi
import dev.pi.tui.util.normalizeTerminalOutput
import dev.pi.tui.util.resolveFakeCursors
import dev.pi.tui.util.resolveFakeCursorsInLine
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

public enum class TuiMode {
    REGULAR,
    FULLSCREEN,
}

public enum class OverlayAnchor {
    CENTER,
    TOP_LEFT,
    TOP_CENTER,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_CENTER,
    BOTTOM_RIGHT,
    LEFT_CENTER,
    RIGHT_CENTER,
}

public data class OverlayOptions(
    val width: Int? = null,
    val widthPercent: Int? = null,
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val anchor: OverlayAnchor = OverlayAnchor.CENTER,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val margin: Int = 1,
    val nonCapturing: Boolean = false,
)

public interface OverlayHandle {
    public fun hide()
    public fun hide(triggerRender: Boolean) {
        hide()
    }
    public fun setHidden(hidden: Boolean)
    public fun isHidden(): Boolean
}

public data class InputListenerResult(
    val consume: Boolean = false,
    val data: String? = null,
)

/**
 * Screen-space text selection region for fullscreen mouse drag-select and clipboard copy.
 * Coordinates are 0-based screen `(row, col)` cells; optional `[minCol, maxCol]` clamps selection
 * to a single split pane so dragging across the conversation never scoops up the Inspector rail.
 */
public data class TextSelection(
    val anchorRow: Int,
    val anchorCol: Int,
    val focusRow: Int,
    val focusCol: Int,
    val minCol: Int = 0,
    val maxCol: Int = Int.MAX_VALUE,
    val inclusiveSingleCell: Boolean = false,
) {
    public val isEmpty: Boolean
        get() = !inclusiveSingleCell && anchorRow == focusRow && anchorCol == focusCol

    public val startRow: Int
        get() = if (anchorRow < focusRow || (anchorRow == focusRow && anchorCol <= focusCol)) anchorRow else focusRow

    public val startCol: Int
        get() = if (anchorRow < focusRow || (anchorRow == focusRow && anchorCol <= focusCol)) anchorCol else focusCol

    public val endRow: Int
        get() = if (anchorRow < focusRow || (anchorRow == focusRow && anchorCol <= focusCol)) focusRow else anchorRow

    public val endCol: Int
        get() = if (anchorRow < focusRow || (anchorRow == focusRow && anchorCol <= focusCol)) focusCol else anchorCol

    /**
     * Returns `(startColInclusive, endColExclusive)` for screen [row] within [screenWidth], or `null`.
     */
    public fun columnRangeForRow(row: Int, screenWidth: Int): Pair<Int, Int>? {
        if (isEmpty || screenWidth <= 0) return null
        val sr = startRow
        val er = endRow
        if (row < sr || row > er) return null
        val clampMin = minCol.coerceIn(0, screenWidth - 1)
        val clampMax = maxCol.coerceIn(clampMin, screenWidth - 1)
        val rawStart = if (row == sr) startCol else clampMin
        val rawEnd = if (row == er) endCol else clampMax
        val s = rawStart.coerceIn(clampMin, clampMax)
        val e = rawEnd.coerceIn(clampMin, clampMax)
        if (e < s) return null
        return s to (e + 1)
    }
}

public typealias TuiInputListener = (String) -> InputListenerResult?

/**
 * Differential terminal UI engine supporting both main-screen scrollback ([TuiMode.REGULAR])
 * and alternate-screen viewport ([TuiMode.FULLSCREEN]), overlays, focus routing, and hardware cursor IME placement.
 * Mirrors TS `@earendil-works/pi-tui` `tui.ts`, `tui-main-screen.ts`, and `tui-alt-screen.ts`.
 */
public class TUI(
    public val terminal: Terminal,
    mode: TuiMode = TuiMode.REGULAR,
    public var showHardwareCursor: Boolean = false,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : Container() {
    @Volatile
    public var mode: TuiMode = mode
        private set
    private val parentScope: CoroutineScope = scope
    private var tuiJob = SupervisorJob(parentScope.coroutineContext[Job])
    private var renderScope = CoroutineScope(parentScope.coroutineContext + tuiJob)
    private val renderLock: TuiLock = createTuiLock()

    private enum class LifecycleState { STOPPED, STARTING, STARTED }

    @Volatile
    private var lifecycleState: LifecycleState = LifecycleState.STOPPED

    private val started: Boolean
        get() = lifecycleState == LifecycleState.STARTED
    private var focusedComponent: Component? = null
    private var layoutRoot: Component? = null
    private val inputListeners = mutableListOf<TuiInputListener>()
    private var inputListenersSnapshot: List<TuiInputListener> = emptyList()

    private data class OverlayEntry(
        val component: Component,
        val options: OverlayOptions,
        val preFocus: Component?,
        var hidden: Boolean = false,
    )

    private val overlays = mutableListOf<OverlayEntry>()

    // Differential renderer state (guarded by renderLock)
    private var previousLines: List<String> = emptyList()
    private var previousRegularLines: ArrayList<String> = ArrayList()
    private var baseRegularLines: ArrayList<String> = ArrayList()
    private var baseRegularSnapshot: List<String> = emptyList()
    private var baseRegularSnapshotDirty: Boolean = false
    private var previousOverlayStart: Int = -1
    private var previousSourceLines: List<String> = emptyList()
    private var previousChildSegments: List<List<String>> = emptyList()
    private var previousSegmentHasMarker: BooleanArray = BooleanArray(0)
    private var previousShowHardwareCursor: Boolean = false
    private var previousFinalizedWidth: Int = -1
    private var previousWidth: Int = 0
    private var previousHeight: Int = 0
    private var hardwareCursorRow: Int = 0
    private var previousViewportTop: Int = 0
    private var previousRegularCursorRow: Int = -1
    private var previousRegularCursorCol: Int = -1
    private var previousRegularCursorVisible: Boolean = false
    private var previousFsCursorRow: Int = -1
    private var previousFsCursorCol: Int = -1
    private var previousFsCursorVisible: Boolean = false
    private var maxLinesRendered: Int = 0
    private var pendingRenderJob: Job? = null
    private var forceNextRender: Boolean = false
    private var dirtyDuringRender: Boolean = false
    private var isRendering: Boolean = false
    private var mouseTrackingEnabled: Boolean = false
    private var textSelection: TextSelection? = null
    private var lastUnselectedFullscreenLines: List<String> = emptyList()
    private val fullscreenLayoutCache: LayoutFrameCache = LayoutFrameCache()

    // Single-overlay per-row background slice cache: avoids re-running extractSegments + AnsiCodeTracker
    // on unchanged split-pane rows on every keystroke inside a modal overlay.
    private var overlayBgCap: Int = 0
    private var overlayBgBase: Array<String?> = emptyArray()
    private var overlayBgCol: IntArray = IntArray(0)
    private var overlayBgOverlayW: IntArray = IntArray(0)
    private var overlayBgTermW: IntArray = IntArray(0)
    private var overlayBgPrefix: Array<String?> = emptyArray()
    private var overlayBgAfter: Array<String?> = emptyArray()
    private var overlayBgOverlayLine: Array<String?> = emptyArray()
    private var overlayBgComposited: Array<String?> = emptyArray()
    private var prevFsRawLines: List<String> = emptyList()
    private var prevFsBaseResolved: List<String> = emptyList()
    private var prevFsBaseCapturing: Boolean = false
    private var prevFsBaseHwCursor: Boolean = false
    private var prevFsCursorPos: CursorPos? = null

    private fun clearOverlayBgCache() {
        for (i in 0 until overlayBgCap) {
            overlayBgBase[i] = null
            overlayBgPrefix[i] = null
            overlayBgAfter[i] = null
            overlayBgOverlayLine[i] = null
            overlayBgComposited[i] = null
        }
        prevFsRawLines = emptyList()
        prevFsBaseResolved = emptyList()
        prevFsCursorPos = null
    }

    private fun compositeTuiLineCached(
        rowIndex: Int,
        baseLine: String,
        overlayLine: String,
        col: Int,
        overlayWidth: Int,
        totalWidth: Int,
    ): String {
        val clampedCol = col.coerceIn(0, totalWidth)
        val availW = (totalWidth - clampedCol).coerceAtLeast(0)
        val targetOverlayW = overlayWidth.coerceIn(0, availW)

        if (rowIndex >= 0) {
            if (rowIndex >= overlayBgCap) {
                val nextCap = maxOf(rowIndex + 1, overlayBgCap * 2, 32)
                overlayBgBase = overlayBgBase.copyOf(nextCap)
                overlayBgCol = overlayBgCol.copyOf(nextCap)
                overlayBgOverlayW = overlayBgOverlayW.copyOf(nextCap)
                overlayBgTermW = overlayBgTermW.copyOf(nextCap)
                overlayBgPrefix = overlayBgPrefix.copyOf(nextCap)
                overlayBgAfter = overlayBgAfter.copyOf(nextCap)
                overlayBgOverlayLine = overlayBgOverlayLine.copyOf(nextCap)
                overlayBgComposited = overlayBgComposited.copyOf(nextCap)
                overlayBgCap = nextCap
            }
            val cachedBase = overlayBgBase[rowIndex]
            val cachedPref = overlayBgPrefix[rowIndex]
            val cachedAft = overlayBgAfter[rowIndex]
            val sameBase = cachedPref != null &&
                cachedAft != null &&
                overlayBgCol[rowIndex] == clampedCol &&
                overlayBgOverlayW[rowIndex] == targetOverlayW &&
                overlayBgTermW[rowIndex] == totalWidth &&
                (cachedBase === baseLine || cachedBase == baseLine)
            if (sameBase) {
                val prevComp = overlayBgComposited[rowIndex]
                val prevOv = overlayBgOverlayLine[rowIndex]
                if (prevComp != null && (prevOv === overlayLine || prevOv == overlayLine)) {
                    return prevComp
                }
                val clippedOverlay = truncateToWidth(overlayLine, targetOverlayW, ellipsis = "", pad = true)
                val comp = buildString(cachedPref.length + clippedOverlay.length + SEGMENT_RESET.length + cachedAft.length) {
                    append(cachedPref)
                    append(clippedOverlay)
                    append(SEGMENT_RESET)
                    append(cachedAft)
                }
                overlayBgOverlayLine[rowIndex] = overlayLine
                overlayBgComposited[rowIndex] = comp
                return comp
            }
            val clippedOverlay = truncateToWidth(overlayLine, targetOverlayW, ellipsis = "", pad = true)
            val afterStart = clampedCol + targetOverlayW
            val afterLen = (totalWidth - afterStart).coerceAtLeast(0)
            val segs = extractSegments(baseLine, beforeEnd = clampedCol, afterStart = afterStart, afterLen = afterLen)
            val beforeGap = (clampedCol - visibleWidth(segs.before)).coerceAtLeast(0)
            val prefix = buildString(segs.before.length + SEGMENT_RESET.length + beforeGap) {
                append(segs.before)
                append(SEGMENT_RESET)
                if (beforeGap > 0) append(" ".repeat(beforeGap))
            }
            val comp = buildString(prefix.length + clippedOverlay.length + SEGMENT_RESET.length + segs.after.length) {
                append(prefix)
                append(clippedOverlay)
                append(SEGMENT_RESET)
                append(segs.after)
            }
            overlayBgBase[rowIndex] = baseLine
            overlayBgCol[rowIndex] = clampedCol
            overlayBgOverlayW[rowIndex] = targetOverlayW
            overlayBgTermW[rowIndex] = totalWidth
            overlayBgPrefix[rowIndex] = prefix
            overlayBgAfter[rowIndex] = segs.after
            overlayBgOverlayLine[rowIndex] = overlayLine
            overlayBgComposited[rowIndex] = comp
            return comp
        }
        return compositeTuiLine(baseLine, overlayLine, col, overlayWidth, totalWidth)
    }

    public var onDebug: (() -> Unit)? = null

    /**
     * Runs [block] while holding the TUI's reentrant render/input lock so background
     * component tree mutations cannot race with differential rendering.
     */
    public fun <T> withRenderLock(block: () -> T): T = renderLock.withLock(block)

    override fun addChild(component: Component) {
        renderLock.withLock { super.addChild(component) }
    }

    override fun removeChild(component: Component) {
        renderLock.withLock { super.removeChild(component) }
    }

    override fun clear() {
        renderLock.withLock { super.clear() }
    }

    override fun invalidate() {
        renderLock.withLock {
            super.invalidate()
            layoutRoot?.invalidate()
            for (entry in overlays) entry.component.invalidate()
            fullscreenLayoutCache.reset()
            clearOverlayBgCache()
        }
    }

    public fun setSelection(selection: TextSelection?) {
        renderLock.withLock {
            textSelection = selection?.takeUnless { it.isEmpty }
        }
    }

    public fun clearSelection(): Boolean = renderLock.withLock {
        val had = textSelection != null
        textSelection = null
        had
    }

    public fun getSelection(): TextSelection? = renderLock.withLock { textSelection }

    /**
     * Selects the word/token at screen `(row, col)` clamped to `[minCol, maxCol]` (used for
     * double-click selection in fullscreen TUI). Returns the resulting [TextSelection] or `null`.
     */
    public fun selectWordAt(
        row: Int,
        col: Int,
        minCol: Int = 0,
        maxCol: Int = Int.MAX_VALUE,
    ): TextSelection? = renderLock.withLock {
        val lines = lastUnselectedFullscreenLines.ifEmpty { previousLines }
        val line = lines.getOrNull(row) ?: return@withLock null
        val width = previousWidth.takeIf { it > 0 } ?: terminal.columns.coerceAtLeast(10)
        val clampedMax = maxCol.coerceAtMost(width - 1)
        val range = findWordColumnRange(line, col, minCol, clampedMax) ?: return@withLock null
        val sel = TextSelection(
            anchorRow = row,
            anchorCol = range.first,
            focusRow = row,
            focusCol = (range.second - 1).coerceAtLeast(range.first),
            minCol = minCol,
            maxCol = clampedMax,
            inclusiveSingleCell = true,
        )
        textSelection = sel
        sel
    }

    /**
     * Selects all non-blank content on screen [row] clamped to `[minCol, maxCol]` (used for
     * triple-click line selection in fullscreen TUI). Returns the resulting [TextSelection] or `null`.
     */
    public fun selectLineAt(
        row: Int,
        minCol: Int = 0,
        maxCol: Int = Int.MAX_VALUE,
    ): TextSelection? = renderLock.withLock {
        val lines = lastUnselectedFullscreenLines.ifEmpty { previousLines }
        val line = lines.getOrNull(row) ?: return@withLock null
        val width = previousWidth.takeIf { it > 0 } ?: terminal.columns.coerceAtLeast(10)
        val clampedMax = maxCol.coerceAtMost(width - 1)
        val range = findLineColumnRange(line, minCol, clampedMax) ?: return@withLock null
        val sel = TextSelection(
            anchorRow = row,
            anchorCol = range.first,
            focusRow = row,
            focusCol = (range.second - 1).coerceAtLeast(range.first),
            minCol = minCol,
            maxCol = clampedMax,
            inclusiveSingleCell = true,
        )
        textSelection = sel
        sel
    }

    /**
     * Extracts plain UTF-8 text from the active fullscreen [TextSelection], stripping ANSI codes
     * and trailing viewport padding spaces on each line.
     */
    public fun extractSelectedText(): String = renderLock.withLock {
        val sel = textSelection ?: return@withLock ""
        if (sel.isEmpty) return@withLock ""
        val lines = lastUnselectedFullscreenLines.ifEmpty { previousLines }
        if (lines.isEmpty()) return@withLock ""
        val width = previousWidth.takeIf { it > 0 } ?: terminal.columns.coerceAtLeast(10)
        val sr = sel.startRow.coerceIn(0, lines.lastIndex)
        val er = sel.endRow.coerceIn(0, lines.lastIndex)
        if (er < sr) return@withLock ""
        val sb = StringBuilder((er - sr + 1) * 48)
        for (row in sr..er) {
            if (row > sr) sb.append('\n')
            val range = sel.columnRangeForRow(row, width) ?: continue
            val chunk = extractPlainColumnRange(lines[row], range.first, range.second).trimEnd(' ')
            sb.append(chunk)
        }
        sb.toString().trimEnd('\n')
    }

    public fun setLayoutRoot(root: Component?) {
        renderLock.withLock {
            layoutRoot = root
        }
        requestRender(force = true)
    }

    /**
     * Switches live between [TuiMode.FULLSCREEN] (alternate screen) and [TuiMode.REGULAR]
     * (main screen scrollback), resetting differential caches and redrawing cleanly.
     */
    public fun setMode(nextMode: TuiMode) {
        val shouldRender = renderLock.withLock {
            if (mode == nextMode) return@withLock false
            val wasStarted = started
            if (wasStarted) {
                if (mode == TuiMode.FULLSCREEN && nextMode == TuiMode.REGULAR) {
                    val mouseOff = if (mouseTrackingEnabled) {
                        mouseTrackingEnabled = false
                        MOUSE_TRACKING_OFF
                    } else {
                        ""
                    }
                    terminal.write("$mouseOff\u001B[?7h\u001B[?1049l")
                } else if (mode == TuiMode.REGULAR && nextMode == TuiMode.FULLSCREEN) {
                    mouseTrackingEnabled = true
                    terminal.write("\u001B[?1049h\u001B[?7l$MOUSE_TRACKING_ON")
                }
            }
            mode = nextMode
            previousLines = emptyList()
            previousRegularLines.clear()
            baseRegularLines.clear()
            baseRegularSnapshot = emptyList()
            baseRegularSnapshotDirty = false
            previousOverlayStart = -1
            previousSourceLines = emptyList()
            previousChildSegments = emptyList()
            previousSegmentHasMarker = BooleanArray(0)
            previousFinalizedWidth = -1
            previousWidth = 0
            previousHeight = 0
            hardwareCursorRow = 0
            previousViewportTop = 0
            previousRegularCursorRow = -1
            previousRegularCursorCol = -1
            previousRegularCursorVisible = false
            previousFsCursorRow = -1
            previousFsCursorCol = -1
            previousFsCursorVisible = false
            maxLinesRendered = 0
            textSelection = null
            lastUnselectedFullscreenLines = emptyList()
            fullscreenLayoutCache.reset()
            clearOverlayBgCache()
            wasStarted
        }
        if (shouldRender) {
            renderNow(force = true)
        }
    }

    public fun getFocusedComponent(): Component? = renderLock.withLock { focusedComponent }

    public fun setFocus(component: Component?) {
        renderLock.withLock {
            if (focusedComponent === component) return@withLock
            (focusedComponent as? Focusable)?.focused = false
            focusedComponent = component
            (focusedComponent as? Focusable)?.focused = true
        }
    }

    public fun addInputListener(listener: TuiInputListener): () -> Unit {
        renderLock.withLock {
            inputListeners += listener
            inputListenersSnapshot = inputListeners.toList()
        }
        return {
            renderLock.withLock {
                inputListeners.remove(listener)
                inputListenersSnapshot = inputListeners.toList()
            }
        }
    }

    public fun hasOverlay(): Boolean = renderLock.withLock { overlays.any { !it.hidden } }

    public fun showOverlay(
        component: Component,
        options: OverlayOptions = OverlayOptions(),
        triggerRender: Boolean = true,
    ): OverlayHandle {
        val entry = renderLock.withLock {
            val e = OverlayEntry(
                component = component,
                options = options,
                preFocus = focusedComponent,
            )
            overlays += e
            if (!options.nonCapturing) {
                textSelection = null
                setFocus(component)
            }
            e
        }
        if (triggerRender) requestRender()
        return object : OverlayHandle {
            override fun hide() = hide(triggerRender = true)

            override fun hide(triggerRender: Boolean) {
                val removed = renderLock.withLock {
                    if (overlays.remove(entry)) {
                        restoreFocusAfterOverlay(entry)
                        if (overlays.none { !it.hidden }) clearOverlayBgCache()
                        true
                    } else {
                        false
                    }
                }
                if (removed && triggerRender) requestRender()
            }

            override fun setHidden(hidden: Boolean) {
                val changed = renderLock.withLock {
                    if (entry.hidden == hidden) return@withLock false
                    entry.hidden = hidden
                    if (hidden) {
                        restoreFocusAfterOverlay(entry)
                        if (overlays.none { !it.hidden }) clearOverlayBgCache()
                    } else if (!entry.options.nonCapturing) {
                        setFocus(entry.component)
                    }
                    true
                }
                if (changed) requestRender()
            }

            override fun isHidden(): Boolean = renderLock.withLock { entry.hidden }
        }
    }

    public fun hideOverlay() {
        val removed = renderLock.withLock {
            val top = overlays.removeLastOrNull() ?: return@withLock false
            restoreFocusAfterOverlay(top)
            if (overlays.none { !it.hidden }) clearOverlayBgCache()
            true
        }
        if (removed) requestRender()
    }

    private fun restoreFocusAfterOverlay(removed: OverlayEntry) {
        if (focusedComponent === removed.component) {
            val nextTop = overlays.lastOrNull { !it.hidden && !it.options.nonCapturing }
            setFocus(nextTop?.component ?: removed.preFocus)
        }
    }

    public fun start() {
        val shouldStart = renderLock.withLock {
            if (lifecycleState != LifecycleState.STOPPED) return@withLock false
            if (!tuiJob.isActive) {
                tuiJob = SupervisorJob(parentScope.coroutineContext[Job])
                renderScope = CoroutineScope(parentScope.coroutineContext + tuiJob)
            }
            lifecycleState = LifecycleState.STARTING
            true
        }
        if (!shouldStart) return
        // Start the underlying terminal driver FIRST so raw mode, JLine writer, and Win32 VT
        // processing are active before writing alt-screen, mouse tracking, and cursor escapes.
        try {
            terminal.start(
                onInput = { handleTerminalInput(it) },
                onResize = {
                    renderLock.withLock {
                        renderNow(force = true)
                    }
                },
            )
        } catch (t: Throwable) {
            renderLock.withLock {
                if (lifecycleState == LifecycleState.STARTING) {
                    lifecycleState = LifecycleState.STOPPED
                }
            }
            throw t
        }
        val racedWithStop = renderLock.withLock {
            if (lifecycleState != LifecycleState.STARTING) return@withLock true
            if (mode == TuiMode.FULLSCREEN) {
                mouseTrackingEnabled = true
                terminal.write("\u001B[?1049h\u001B[?7l$MOUSE_TRACKING_ON")
            }
            terminal.hideCursor()
            lifecycleState = LifecycleState.STARTED
            renderNow(force = true)
            false
        }
        if (racedWithStop) {
            runCatching { terminal.stop() }
        }
    }

    public fun stop() {
        renderLock.withLock {
            if (lifecycleState != LifecycleState.STARTED) {
                lifecycleState = LifecycleState.STOPPED
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                tuiJob.cancel()
                return@withLock
            }
            lifecycleState = LifecycleState.STOPPED
            pendingRenderJob?.cancel()
            pendingRenderJob = null
            dirtyDuringRender = false
            forceNextRender = false
            if (mode == TuiMode.FULLSCREEN) {
                val mouseOff = if (mouseTrackingEnabled) {
                    mouseTrackingEnabled = false
                    MOUSE_TRACKING_OFF
                } else {
                    ""
                }
                terminal.write("$mouseOff\u001B[?7h\u001B[?1049l")
            } else if (previousLines.isNotEmpty()) {
                val targetBottom = previousLines.size - 1
                val delta = targetBottom - hardwareCursorRow
                if (delta > 0) terminal.moveBy(delta)
                terminal.write("\r\n")
            }
            previousLines = emptyList()
            previousRegularLines.clear()
            baseRegularLines.clear()
            baseRegularSnapshot = emptyList()
            baseRegularSnapshotDirty = false
            previousOverlayStart = -1
            previousSourceLines = emptyList()
            previousChildSegments = emptyList()
            previousSegmentHasMarker = BooleanArray(0)
            previousFinalizedWidth = -1
            previousWidth = 0
            previousHeight = 0
            hardwareCursorRow = 0
            previousViewportTop = 0
            previousRegularCursorRow = -1
            previousRegularCursorCol = -1
            previousRegularCursorVisible = false
            previousFsCursorRow = -1
            previousFsCursorCol = -1
            previousFsCursorVisible = false
            maxLinesRendered = 0
            textSelection = null
            lastUnselectedFullscreenLines = emptyList()
            fullscreenLayoutCache.reset()
            clearOverlayBgCache()
            terminal.showCursor()
            terminal.stop()
            tuiJob.cancel()
        }
    }

    public fun requestRender(force: Boolean = false) {
        renderLock.withLock {
            if (force) forceNextRender = true
            if (!started) return@withLock
            if (isRendering) {
                dirtyDuringRender = true
                return@withLock
            }
            if (pendingRenderJob?.isActive == true) return@withLock
            scheduleDebouncedRenderLocked()
        }
    }

    private fun scheduleDebouncedRenderLocked(delayMs: Long = 16L) {
        pendingRenderJob = renderScope.launch {
            delay(delayMs)
            val (shouldRun, forceFlag) = renderLock.withLock {
                pendingRenderJob = null
                val f = forceNextRender
                forceNextRender = false
                started to f
            }
            if (shouldRun) renderNow(force = forceFlag)
        }
    }

    private fun requestInputRenderLocked() {
        if (!started) return
        if (isRendering) {
            dirtyDuringRender = true
            return
        }
        if (pendingRenderJob?.isActive == true) return
        scheduleDebouncedRenderLocked(delayMs = 4L)
    }

    public fun renderNow(force: Boolean = false) {
        renderLock.withLock {
            if (!started) return@withLock
            pendingRenderJob?.cancel()
            pendingRenderJob = null
            val effectiveForce = force || forceNextRender
            forceNextRender = false
            isRendering = true
            try {
                val width = terminal.columns.coerceAtLeast(10)
                val height = terminal.rows.coerceAtLeast(4)
                val hasActiveOverlay = overlays.any { !it.hidden }

                if (mode == TuiMode.REGULAR) {
                    renderRegularDirect(width, height, effectiveForce, hasActiveOverlay)
                } else {
                    previousChildSegments = emptyList()
                    previousSegmentHasMarker = BooleanArray(0)
                    baseRegularLines.clear()
                    baseRegularSnapshot = emptyList()
                    baseRegularSnapshotDirty = false
                    previousOverlayStart = -1
                    val root = layoutRoot ?: this
                    val rawLines: List<String> = renderLayoutFrameCached(root, width, height, fullscreenLayoutCache).lines

                    // Resolve base fake cursors BEFORE compositing overlays so overlay slicing can never
                    // split a background FAKE_CURSOR_START/END pair. Only strip base CURSOR_MARKER and
                    // suppress hardware cursor on base lines when a capturing overlay owns focus; keep
                    // base hardware cursor / IME intact for non-capturing HUD overlays.
                    val hasCapturingOverlay = hasActiveOverlay && overlays.any { !it.hidden && !it.options.nonCapturing }
                    val withCursors = if (hasActiveOverlay) {
                        val baseResolved = if (
                            prevFsBaseResolved.isNotEmpty() &&
                            prevFsBaseCapturing == hasCapturingOverlay &&
                            prevFsBaseHwCursor == showHardwareCursor &&
                            sameLineRefs(rawLines, prevFsRawLines)
                        ) {
                            prevFsBaseResolved
                        } else {
                            val resolved = if (hasCapturingOverlay) {
                                stripCursorMarkersCow(resolveFakeCursors(rawLines, showHardwareCursor = false))
                            } else {
                                resolveFakeCursors(rawLines, showHardwareCursor)
                            }
                            prevFsRawLines = rawLines
                            prevFsBaseResolved = resolved
                            prevFsBaseCapturing = hasCapturingOverlay
                            prevFsBaseHwCursor = showHardwareCursor
                            resolved
                        }
                        val withOverlays = compositeOverlays(baseResolved, width, height)
                        resolveFakeCursors(withOverlays, showHardwareCursor)
                    } else {
                        prevFsRawLines = emptyList()
                        prevFsBaseResolved = emptyList()
                        resolveFakeCursors(rawLines, showHardwareCursor)
                    }
                    val (cleanLines, cursorPos) = extractCursorPositionAndFinalize(withCursors, width, height)
                    prevFsCursorPos = cursorPos
                    if (width != previousWidth || height != previousHeight) {
                        textSelection = null
                    }
                    lastUnselectedFullscreenLines = cleanLines
                    val activeSel = textSelection
                    val displayLines = if (activeSel != null && !activeSel.isEmpty) {
                        applyFullscreenSelectionHighlight(cleanLines, activeSel, width)
                    } else {
                        cleanLines
                    }

                    (terminal as? VirtualTerminal)?.recordRenderedLines(displayLines)
                    renderFullscreenDiff(displayLines, width, height, cursorPos, effectiveForce)
                    previousSourceLines = withCursors
                    previousFinalizedWidth = width
                    previousShowHardwareCursor = showHardwareCursor
                }
            } finally {
                isRendering = false
                if (dirtyDuringRender && started && pendingRenderJob?.isActive != true) {
                    dirtyDuringRender = false
                    scheduleDebouncedRenderLocked()
                }
            }
        }
    }

    private fun handleTerminalInput(rawData: String) {
        renderLock.withLock {
            var data = rawData
            val release = isKeyRelease(data)
            if (!release) {
                val listeners = inputListenersSnapshot
                for (i in listeners.indices) {
                    val res = listeners[i](data) ?: continue
                    if (res.consume) return@withLock
                    if (res.data != null) data = res.data
                }

                if (parseKey(data) == DEBUG_KEY_ID) {
                    onDebug?.invoke()
                    return@withLock
                }
            }

            val target = focusedComponent
            if (target != null) {
                if (release && !target.wantsKeyRelease) return@withLock
                target.handleInput(data)
                if (started) {
                    if (terminal is VirtualTerminal) {
                        renderNow()
                    } else {
                        requestInputRenderLocked()
                    }
                }
            }
        }
    }

    private fun resolveOverlayWidth(options: OverlayOptions, termW: Int, margin: Int): Int {
        val availMaxW = (termW - margin * 2).coerceAtLeast(4)
        val capW = options.maxWidth?.let { minOf(it, availMaxW).coerceAtLeast(4) } ?: availMaxW
        return when {
            options.width != null -> options.width.coerceIn(4, capW)
            options.widthPercent != null -> ((termW * options.widthPercent) / 100).coerceIn(4, capW)
            else -> (termW * 3 / 4).coerceIn(4, capW)
        }
    }

    private fun stripCursorMarkersCow(lines: List<String>): List<String> {
        var copy: ArrayList<String>? = null
        for (idx in lines.indices) {
            val line = lines[idx]
            if (CURSOR_MARKER in line) {
                val out = copy ?: ArrayList<String>(lines.size).also {
                    for (k in 0 until idx) it.add(lines[k])
                    copy = it
                }
                out.add(line.replace(CURSOR_MARKER, ""))
            } else {
                copy?.add(line)
            }
        }
        return copy ?: lines
    }

    private fun compositeOverlays(baseLines: List<String>, termW: Int, termH: Int): List<String> {
        val active = overlays.filter { !it.hidden }
        if (active.isEmpty()) return baseLines
        val result = baseLines.toMutableList()
        val viewportStart = if (mode == TuiMode.REGULAR) (result.size - termH).coerceAtLeast(0) else 0
        while (result.size < viewportStart + termH) result += ""
        val singleOverlay = active.size == 1 && mode == TuiMode.FULLSCREEN

        for (entry in active) {
            val margin = entry.options.margin.coerceAtLeast(0)
            val overlayW = resolveOverlayWidth(entry.options, termW, margin)
            var overlayLines = entry.component.render(overlayW)
            val maxH = minOf(entry.options.maxHeight ?: (termH - margin * 2), (termH - margin * 2).coerceAtLeast(1)).coerceAtLeast(1)
            if (overlayLines.size > maxH) {
                overlayLines = overlayLines.take(maxH)
            }
            val overlayH = overlayLines.size
            val col = computeOverlayCol(entry.options.anchor, termW, overlayW, margin, entry.options.offsetX)
            val row = computeOverlayRow(entry.options.anchor, termH, overlayH, margin, entry.options.offsetY)

            for (i in overlayLines.indices) {
                val y = viewportStart + row + i
                if (y !in result.indices) continue
                result[y] = if (singleOverlay) {
                    compositeTuiLineCached(y, result[y], overlayLines[i], col, overlayW, termW)
                } else {
                    compositeTuiLine(result[y], overlayLines[i], col, overlayW, termW)
                }
            }
        }
        return result
    }

    private fun computeOverlayCol(anchor: OverlayAnchor, termW: Int, w: Int, margin: Int, offsetX: Int): Int {
        val base = when (anchor) {
            OverlayAnchor.TOP_LEFT, OverlayAnchor.BOTTOM_LEFT, OverlayAnchor.LEFT_CENTER -> margin
            OverlayAnchor.TOP_RIGHT, OverlayAnchor.BOTTOM_RIGHT, OverlayAnchor.RIGHT_CENTER -> termW - w - margin
            OverlayAnchor.CENTER, OverlayAnchor.TOP_CENTER, OverlayAnchor.BOTTOM_CENTER -> (termW - w) / 2
        }
        return (base + offsetX).coerceIn(0, (termW - w).coerceAtLeast(0))
    }

    private fun computeOverlayRow(anchor: OverlayAnchor, termH: Int, h: Int, margin: Int, offsetY: Int): Int {
        val base = when (anchor) {
            OverlayAnchor.TOP_LEFT, OverlayAnchor.TOP_CENTER, OverlayAnchor.TOP_RIGHT -> margin
            OverlayAnchor.BOTTOM_LEFT, OverlayAnchor.BOTTOM_CENTER, OverlayAnchor.BOTTOM_RIGHT -> termH - h - margin
            OverlayAnchor.CENTER, OverlayAnchor.LEFT_CENTER, OverlayAnchor.RIGHT_CENTER -> (termH - h) / 2
        }
        return (base + offsetY).coerceIn(0, (termH - h).coerceAtLeast(0))
    }

    private data class CursorPos(val row: Int, val col: Int)

    private fun applyFullscreenSelectionHighlight(
        lines: List<String>,
        selection: TextSelection,
        width: Int,
    ): List<String> {
        if (lines.isEmpty() || selection.isEmpty) return lines
        val sr = selection.startRow.coerceIn(0, lines.lastIndex)
        val er = selection.endRow.coerceIn(0, lines.lastIndex)
        if (er < sr) return lines
        val out = ArrayList<String>(lines.size)
        for (row in lines.indices) {
            val range = if (row in sr..er) selection.columnRangeForRow(row, width) else null
            if (range != null) {
                out.add(highlightColumnRangeWithAnsi(lines[row], range.first, range.second))
            } else {
                out.add(lines[row])
            }
        }
        return out
    }

    private fun sameLineRefs(a: List<String>, b: List<String>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    private fun extractCursorPositionAndFinalize(
        lines: List<String>,
        width: Int,
        height: Int,
    ): Pair<List<String>, CursorPos?> {
        val prevClean = lastUnselectedFullscreenLines.ifEmpty { previousLines }
        val prevSrc = previousSourceLines
        val canReuse = previousFinalizedWidth == width &&
            prevSrc.isNotEmpty() &&
            prevClean.size == prevSrc.size
        if (canReuse &&
            height == previousHeight &&
            showHardwareCursor == previousShowHardwareCursor &&
            sameLineRefs(lines, prevSrc)
        ) {
            return prevClean to prevFsCursorPos
        }
        var found: CursorPos? = null
        val scanStart = (lines.size - height).coerceAtLeast(0)
        val out = ArrayList<String>(lines.size)

        for (i in lines.indices) {
            val raw = lines[i]
            if (canReuse && i < prevSrc.size && (raw === prevSrc[i] || raw == prevSrc[i])) {
                if (i < scanStart || CURSOR_MARKER !in raw) {
                    out += prevClean[i]
                    continue
                }
            }
            var line = raw
            val markerIdx = line.indexOf(CURSOR_MARKER)
            if (markerIdx >= 0) {
                if (i >= scanStart) {
                    val col = visibleWidth(line.substring(0, markerIdx)).coerceIn(0, width - 1)
                    found = CursorPos(row = i, col = col)
                }
                line = line.replace(CURSOR_MARKER, "")
            }
            line = normalizeTerminalOutput(line)
            line = truncateToWidth(line, width, ellipsis = "")
            out += line + SEGMENT_RESET
        }
        return out to found
    }

    private fun renderFullscreenDiff(
        newLines: List<String>,
        width: Int,
        height: Int,
        cursorPos: CursorPos?,
        force: Boolean,
    ) {
        val sizeChanged = width != previousWidth || height != previousHeight
        val fullRedraw = force || sizeChanged || previousLines.isEmpty()

        // The hardware cursor is parked on the focused input even when hidden: terminals anchor IME
        // composition and candidate windows to it, so leaving it after the last written row makes the
        // IME jump around while output streams.
        val targetRow = cursorPos?.row?.coerceIn(0, height - 1) ?: -1
        val targetCol = cursorPos?.col?.coerceIn(0, width - 1) ?: -1
        val cursorVisible = cursorPos != null && showHardwareCursor
        val cursorChanged = cursorVisible != previousFsCursorVisible ||
            targetRow != previousFsCursorRow || targetCol != previousFsCursorCol

        var firstChangedRow = -1
        if (!fullRedraw) {
            for (row in 0 until height) {
                val next = newLines.getOrElse(row) { "" }
                val prev = previousLines.getOrNull(row)
                if (next !== prev && next != prev) {
                    firstChangedRow = row
                    break
                }
            }
        }
        if (!fullRedraw && firstChangedRow < 0 && !cursorChanged) {
            previousLines = newLines
            return
        }

        val sb = StringBuilder(if (fullRedraw) width * height + 128 else 512)
        sb.append("\u001B[?2026h") // begin synchronized update
        if (fullRedraw) {
            sb.append("\u001B[2J\u001B[H")
            for (row in 0 until height) {
                sb.append("\u001B[${row + 1};1H\u001B[2K").append(newLines.getOrElse(row) { "" })
            }
        } else if (firstChangedRow >= 0) {
            sb.append("\u001B[${firstChangedRow + 1};1H\u001B[2K").append(newLines.getOrElse(firstChangedRow) { "" })
            for (row in (firstChangedRow + 1) until height) {
                val next = newLines.getOrElse(row) { "" }
                val prev = previousLines.getOrNull(row)
                if (next !== prev && next != prev) {
                    sb.append("\u001B[${row + 1};1H\u001B[2K").append(next)
                }
            }
        }
        if (cursorPos != null) {
            sb.append("\u001B[${targetRow + 1};${targetCol + 1}H")
        }
        sb.append(if (cursorVisible) "\u001B[?25h" else "\u001B[?25l")
        sb.append("\u001B[?2026l") // end synchronized update
        terminal.write(sb.toString())

        previousLines = newLines
        previousWidth = width
        previousHeight = height
        hardwareCursorRow = if (cursorPos != null) targetRow else 0
        previousFsCursorRow = targetRow
        previousFsCursorCol = targetCol
        previousFsCursorVisible = cursorVisible
    }

    private fun collectRegularLeafSegments(
        container: Container,
        width: Int,
        out: MutableList<List<String>>,
    ) {
        for (child in container.children) {
            if (child::class == Container::class) {
                collectRegularLeafSegments(child as Container, width, out)
            } else {
                out.add(child.render(width))
            }
        }
    }

    /**
     * O(segments + changedTail) fast path for [TuiMode.REGULAR], both with and without active overlays:
     * - Maintains [baseRegularLines] incrementally in O(changedTail), skipping unchanged leading segments.
     * - When overlays are open, composites/finalizes/diffs ONLY the bottom [height] viewport rows on top of
     *   [baseRegularLines], reducing modal open/keystroke/close from O(L * W) to O(height * W).
     */
    private fun renderRegularDirect(width: Int, height: Int, force: Boolean, hasActiveOverlay: Boolean) {
        val segments = ArrayList<List<String>>(32)
        collectRegularLeafSegments(this, width, segments)

        val hasCapturingOverlay = hasActiveOverlay && overlays.any { !it.hidden && !it.options.nonCapturing }
        val baseShowHardwareCursor = showHardwareCursor && !hasCapturingOverlay
        val canReusePrefix = !force &&
            baseRegularLines.isNotEmpty() &&
            width == previousWidth &&
            height == previousHeight &&
            baseShowHardwareCursor == previousShowHardwareCursor &&
            previousChildSegments.isNotEmpty()

        var firstChangedSeg = 0
        var unchangedLines = 0
        var segLineStartOffset = 0
        if (canReusePrefix) {
            val maxShared = minOf(segments.size, previousChildSegments.size)
            while (firstChangedSeg < maxShared &&
                segments[firstChangedSeg] === previousChildSegments[firstChangedSeg] &&
                !previousSegmentHasMarker[firstChangedSeg]
            ) {
                unchangedLines += segments[firstChangedSeg].size
                firstChangedSeg++
            }
            if (unchangedLines > baseRegularLines.size) {
                firstChangedSeg = 0
                unchangedLines = 0
            } else if (firstChangedSeg < maxShared && !previousSegmentHasMarker[firstChangedSeg]) {
                // Even inside a streaming segment (e.g., long Markdown/AssistantMessageComponent whose
                // outer list changed), skip finalizing/diffing all leading lines with identical String refs.
                val curSeg = segments[firstChangedSeg]
                val prevSeg = previousChildSegments[firstChangedSeg]
                val maxCommon = minOf(curSeg.size, prevSeg.size, baseRegularLines.size - unchangedLines)
                var prefixLen = 0
                while (prefixLen < maxCommon && curSeg[prefixLen] === prevSeg[prefixLen]) {
                    prefixLen++
                }
                if (prefixLen > 0) {
                    segLineStartOffset = prefixLen
                    unchangedLines += prefixLen
                }
            }
        }

        var tailLinesCount = 0
        for (k in firstChangedSeg until segments.size) {
            tailLinesCount += segments[k].size
        }
        tailLinesCount -= segLineStartOffset
        val baseTotalLines = unchangedLines + tailLinesCount
        val scanStart = (baseTotalLines - height).coerceAtLeast(0)

        val nextMarkers = BooleanArray(segments.size)
        for (k in 0 until firstChangedSeg) {
            nextMarkers[k] = previousSegmentHasMarker[k]
        }

        var foundBaseCursor: CursorPos? = null
        val baseChanged = tailLinesCount > 0 || baseRegularLines.size != baseTotalLines || unchangedLines == 0
        if (baseChanged) {
            val finalizedTail = ArrayList<String>(tailLinesCount.coerceAtLeast(0))
            var globalRow = unchangedLines
            for (k in firstChangedSeg until segments.size) {
                val seg = segments[k]
                val startIdx = if (k == firstChangedSeg) segLineStartOffset else 0
                var segHasMarker = false
                for (idx in startIdx until seg.size) {
                    var line = seg[idx]
                    if (FAKE_CURSOR_START in line) {
                        segHasMarker = true
                        line = resolveFakeCursorsInLine(line, baseShowHardwareCursor)
                    }
                    val markerIdx = line.indexOf(CURSOR_MARKER)
                    if (markerIdx >= 0) {
                        segHasMarker = true
                        if (!hasCapturingOverlay && globalRow >= scanStart) {
                            val col = visibleWidth(line.substring(0, markerIdx)).coerceIn(0, width - 1)
                            foundBaseCursor = CursorPos(row = globalRow, col = col)
                        }
                        line = line.replace(CURSOR_MARKER, "")
                    }
                    line = normalizeTerminalOutput(line)
                    line = truncateToWidth(line, width, ellipsis = "")
                    finalizedTail.add(line + SEGMENT_RESET)
                    globalRow++
                }
                nextMarkers[k] = segHasMarker
            }

            // Update baseRegularLines in place in O(tail)
            if (unchangedLines == 0) {
                baseRegularLines = finalizedTail
            } else {
                val prevBaseSize = baseRegularLines.size
                val overlap = minOf(prevBaseSize - unchangedLines, finalizedTail.size)
                for (i in 0 until overlap) {
                    baseRegularLines[unchangedLines + i] = finalizedTail[i]
                }
                if (finalizedTail.size > overlap) {
                    for (i in overlap until finalizedTail.size) {
                        baseRegularLines.add(finalizedTail[i])
                    }
                } else if (prevBaseSize > baseTotalLines) {
                    baseRegularLines.subList(baseTotalLines, prevBaseSize).clear()
                }
            }
            baseRegularSnapshotDirty = true
        }

        val vt = terminal as? VirtualTerminal
        val prevOverlayStart = if (previousOverlayStart >= 0) previousOverlayStart else Int.MAX_VALUE
        if (!hasActiveOverlay) {
            val diffStart = if (previousRegularLines.size != baseRegularLines.size) {
                minOf(unchangedLines, minOf(previousRegularLines.size, baseRegularLines.size))
            } else if (!baseChanged && previousLines === previousRegularLines) {
                // If an overlay was just closed, previousRegularLines still holds overlay rows in the bottom viewport.
                (baseRegularLines.size - height).coerceAtLeast(0)
            } else {
                unchangedLines
            }
            val effectiveDiffStart = minOf(
                minOf(diffStart, (baseRegularLines.size - height).coerceAtLeast(0)),
                prevOverlayStart,
            )
            previousOverlayStart = -1

            if (vt != null) {
                if (baseRegularSnapshotDirty || baseRegularSnapshot.size != baseRegularLines.size) {
                    baseRegularSnapshot = ArrayList(baseRegularLines)
                    baseRegularSnapshotDirty = false
                }
                vt.recordRenderedLines(baseRegularSnapshot)
            }

            renderRegularDiff(baseRegularLines, width, height, foundBaseCursor, force, startCheckIdx = effectiveDiffStart)
            syncRegularLinesTail(previousRegularLines, baseRegularLines, effectiveDiffStart)
            previousLines = previousRegularLines
        } else {
            // Viewport-only overlay compositing: operate ONLY on the bottom `height` rows!
            val viewportStart = (baseRegularLines.size - height).coerceAtLeast(0)
            val viewportRows = ArrayList<String>(height)
            val touchedRow = BooleanArray(height)
            for (r in 0 until height) {
                val idx = viewportStart + r
                if (idx < baseRegularLines.size) {
                    viewportRows.add(baseRegularLines[idx])
                } else {
                    viewportRows.add("")
                    touchedRow[r] = true
                }
            }

            // Composite active overlays onto the 0-based `height`-row viewport slice
            val active = overlays.filter { !it.hidden }
            for (entry in active) {
                val margin = entry.options.margin.coerceAtLeast(0)
                val overlayW = resolveOverlayWidth(entry.options, width, margin)
                var overlayLines = entry.component.render(overlayW)
                val maxH = minOf(entry.options.maxHeight ?: (height - margin * 2), (height - margin * 2).coerceAtLeast(1)).coerceAtLeast(1)
                if (overlayLines.size > maxH) overlayLines = overlayLines.take(maxH)
                val col = computeOverlayCol(entry.options.anchor, width, overlayW, margin, entry.options.offsetX)
                val row = computeOverlayRow(entry.options.anchor, height, overlayLines.size, margin, entry.options.offsetY)
                for (i in overlayLines.indices) {
                    val y = row + i
                    if (y !in viewportRows.indices) continue
                    viewportRows[y] = compositeTuiLine(viewportRows[y], overlayLines[i], col, overlayW, width)
                    touchedRow[y] = true
                }
            }

            var foundOverlayCursor: CursorPos? = null
            for (r in viewportRows.indices) {
                if (!touchedRow[r]) continue
                var line = viewportRows[r]
                if (FAKE_CURSOR_START in line) {
                    line = resolveFakeCursorsInLine(line, showHardwareCursor)
                }
                val markerIdx = line.indexOf(CURSOR_MARKER)
                if (markerIdx >= 0) {
                    val col = visibleWidth(line.substring(0, markerIdx)).coerceIn(0, width - 1)
                    foundOverlayCursor = CursorPos(row = viewportStart + r, col = col)
                    line = line.replace(CURSOR_MARKER, "")
                }
                line = normalizeTerminalOutput(line)
                line = truncateToWidth(line, width, ellipsis = "")
                viewportRows[r] = line + SEGMENT_RESET
            }

            val prefixBacking: List<String> = if (vt != null) {
                if (baseRegularSnapshotDirty || baseRegularSnapshot.size != baseRegularLines.size) {
                    baseRegularSnapshot = ArrayList(baseRegularLines)
                    baseRegularSnapshotDirty = false
                }
                baseRegularSnapshot
            } else {
                baseRegularLines
            }
            val composedView: List<String> = if (viewportStart == 0) {
                viewportRows
            } else {
                PrefixPlusTailList(prefixBacking, viewportStart, viewportRows)
            }
            vt?.recordRenderedLines(composedView)

            val diffStart = minOf(minOf(unchangedLines, viewportStart), prevOverlayStart)
            previousOverlayStart = viewportStart
            val effectiveCursor = if (hasCapturingOverlay) foundOverlayCursor else (foundOverlayCursor ?: foundBaseCursor)
            renderRegularDiff(composedView, width, height, effectiveCursor, force, startCheckIdx = diffStart)
            syncRegularLinesTail(previousRegularLines, composedView, diffStart)
            previousLines = previousRegularLines
        }

        previousChildSegments = segments
        previousSegmentHasMarker = nextMarkers
        previousShowHardwareCursor = baseShowHardwareCursor
        previousSourceLines = emptyList()
        previousFinalizedWidth = width
    }

    private fun syncRegularLinesTail(dst: ArrayList<String>, src: List<String>, fromIdx: Int) {
        val start = fromIdx.coerceIn(0, minOf(dst.size, src.size))
        val overlap = minOf(dst.size, src.size)
        for (i in start until overlap) {
            dst[i] = src[i]
        }
        if (src.size > dst.size) {
            for (i in dst.size until src.size) {
                dst.add(src[i])
            }
        } else if (dst.size > src.size) {
            dst.subList(src.size, dst.size).clear()
        }
    }

    private fun renderRegularDiff(
        newLines: List<String>,
        width: Int,
        height: Int,
        cursorPos: CursorPos?,
        force: Boolean,
        startCheckIdx: Int = 0,
    ) {
        val firstRender = previousLines.isEmpty()
        val sizeChanged = width != previousWidth || height != previousHeight

        if (firstRender || force || sizeChanged) {
            val sb = StringBuilder()
            sb.append("\u001B[?2026h")
            if (!firstRender) {
                sb.append("\u001B[2J\u001B[H\u001B[3J")
            }
            for (i in newLines.indices) {
                if (i > 0) sb.append("\r\n")
                sb.append("\r\u001B[2K").append(newLines[i])
            }
            val endRow = (newLines.size - 1).coerceAtLeast(0)
            hardwareCursorRow = endRow
            previousViewportTop = (newLines.size - height).coerceAtLeast(0)
            appendHardwareCursorRegular(sb, cursorPos, endRow)
            sb.append("\u001B[?2026l")
            terminal.write(sb.toString())

            previousLines = newLines
            previousWidth = width
            previousHeight = height
            maxLinesRendered = maxOf(maxLinesRendered, newLines.size)
            return
        }

        // Compute changed range [firstChanged..lastChanged] starting at startCheckIdx (skipping unchanged prefix!)
        val maxLen = maxOf(previousLines.size, newLines.size)
        var firstChanged = -1
        var lastChanged = -1
        for (i in startCheckIdx until maxLen) {
            if (previousLines.getOrNull(i) != newLines.getOrNull(i)) {
                if (firstChanged < 0) firstChanged = i
                lastChanged = i
            }
        }
        // Track the cursor even when hidden so the IME stays anchored to the focused input.
        val activeCursor = cursorPos
        val cursorVisible = activeCursor != null && showHardwareCursor
        val cursorChanged = cursorVisible != previousRegularCursorVisible ||
            (activeCursor?.row ?: -1) != previousRegularCursorRow ||
            (activeCursor?.col ?: -1) != previousRegularCursorCol
        if (firstChanged < 0) {
            if (!cursorChanged) return
            if (activeCursor != null && activeCursor.row < previousViewportTop) {
                renderRegularDiff(newLines, width, height, cursorPos, force = true, startCheckIdx = 0)
                return
            }
            val sb = StringBuilder(48)
            sb.append("\u001B[?2026h")
            appendHardwareCursorRegular(sb, cursorPos, hardwareCursorRow)
            sb.append("\u001B[?2026l")
            terminal.write(sb.toString())
            return
        }

        // Physical terminal viewport top never moves upward across differential frames (even after shrink);
        // any change or cursor target above previousViewportTop requires a clean full redraw.
        val viewportTop = maxOf(previousViewportTop, (previousLines.size - height).coerceAtLeast(0))
        if (firstChanged < viewportTop || (activeCursor != null && activeCursor.row < viewportTop)) {
            renderRegularDiff(newLines, width, height, cursorPos, force = true, startCheckIdx = 0)
            return
        }

        val sb = StringBuilder()
        sb.append("\u001B[?2026h")
        var curRow = hardwareCursorRow
        val maxExistingRow = (previousLines.size - 1).coerceAtLeast(0)
        if (firstChanged > curRow) {
            // CUD (\x1b[nB) clamps at the bottom of the terminal viewport and cannot scroll.
            // Move with CUD only within already-rendered rows, then emit \r\n to genuinely scroll new rows.
            val targetExisting = minOf(firstChanged, maxExistingRow)
            val downExisting = targetExisting - curRow
            if (downExisting > 0) {
                sb.append("\u001B[${downExisting}B")
                curRow = targetExisting
            }
            val scrollRows = firstChanged - curRow
            if (scrollRows > 0) {
                repeat(scrollRows) { sb.append("\r\n") }
                curRow = firstChanged
            }
        } else if (firstChanged < curRow) {
            sb.append("\u001B[${curRow - firstChanged}A")
            curRow = firstChanged
        }

        if (firstChanged >= newLines.size) {
            // Pure shrink at the bottom: clear deleted rows [firstChanged..previousLines.lastIndex] cleanly
            sb.append("\r\u001B[2K")
            for (r in (firstChanged + 1) until previousLines.size) {
                sb.append("\r\n\u001B[2K")
                curRow++
            }
            val targetRow = (newLines.size - 1).coerceAtLeast(0)
            val up = curRow - targetRow
            if (up > 0) {
                sb.append("\u001B[${up}A")
                curRow = targetRow
            }
        } else {
            val renderEnd = minOf(lastChanged, newLines.lastIndex)
            for (i in firstChanged..renderEnd) {
                if (i > firstChanged) {
                    sb.append("\r\n")
                    curRow++
                }
                sb.append("\r\u001B[2K").append(newLines[i])
            }

            // Clear trailing lines when content shrank
            if (previousLines.size > newLines.size) {
                val gap = newLines.size - curRow
                if (gap == 1) {
                    sb.append("\r\n\u001B[2K")
                    curRow++
                } else if (gap > 1) {
                    sb.append("\u001B[${gap}B\r\u001B[2K")
                    curRow = newLines.size
                }
                for (r in (newLines.size + 1) until previousLines.size) {
                    sb.append("\r\n\u001B[2K")
                    curRow++
                }
                val targetRow = newLines.lastIndex
                val up = curRow - targetRow
                if (up > 0) {
                    sb.append("\u001B[${up}A")
                    curRow = targetRow
                }
            }
        }

        hardwareCursorRow = curRow
        appendHardwareCursorRegular(sb, cursorPos, curRow)
        sb.append("\u001B[?2026l")
        terminal.write(sb.toString())

        previousLines = newLines
        previousWidth = width
        previousHeight = height
        previousViewportTop = maxOf(viewportTop, (newLines.size - height).coerceAtLeast(0))
        maxLinesRendered = maxOf(maxLinesRendered, newLines.size)
    }

    private fun appendHardwareCursorRegular(sb: StringBuilder, cursorPos: CursorPos?, curRow: Int) {
        if (cursorPos != null) {
            val delta = cursorPos.row - curRow
            if (delta > 0) sb.append("\u001B[${delta}B")
            else if (delta < 0) sb.append("\u001B[${-delta}A")
            sb.append("\u001B[${cursorPos.col + 1}G")
            sb.append(if (showHardwareCursor) "\u001B[?25h" else "\u001B[?25l")
            hardwareCursorRow = cursorPos.row
            previousRegularCursorRow = cursorPos.row
            previousRegularCursorCol = cursorPos.col
            previousRegularCursorVisible = showHardwareCursor
        } else {
            sb.append("\u001B[?25l")
            previousRegularCursorVisible = false
            previousRegularCursorRow = -1
            previousRegularCursorCol = -1
        }
    }

    private companion object {
        const val DEBUG_KEY_ID = "ctrl+shift+d"
        const val MOUSE_TRACKING_ON = "\u001B[?1000h\u001B[?1002h\u001B[?1006h"
        const val MOUSE_TRACKING_OFF = "\u001B[?1006l\u001B[?1002l\u001B[?1000l"
    }
}

private class PrefixPlusTailList(
    private val prefix: List<String>,
    private val prefixLen: Int,
    private val tail: List<String>,
) : AbstractList<String>() {
    override val size: Int = prefixLen + tail.size

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return if (index < prefixLen) prefix[index] else tail[index - prefixLen]
    }
}
