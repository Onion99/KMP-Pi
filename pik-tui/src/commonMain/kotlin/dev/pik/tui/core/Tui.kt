package dev.pik.tui.core

import dev.pik.tui.components.ScrollView
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.SEGMENT_RESET
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.adaptAnsiColorsForSupport
import dev.pik.tui.util.compositeTuiLine
import dev.pik.tui.util.extractPlainColumnRange
import dev.pik.tui.util.extractSegments
import dev.pik.tui.util.findLineColumnRange
import dev.pik.tui.util.findWordColumnRange
import dev.pik.tui.util.highlightColumnRangeWithAnsi
import dev.pik.tui.util.normalizeTerminalOutput
import dev.pik.tui.util.resolveFakeCursors
import dev.pik.tui.util.resolveFakeCursorsInLine
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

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
 * Screen-space bounds of a visible overlay rendered in the most recent frame.
 */
public data class OverlayPlacement(
    val component: Component,
    val rect: LayoutRect,
    val nonCapturing: Boolean,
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
 * Mirrors TS `@earendil-works/pik-tui` `tui.ts`, `tui-main-screen.ts`, and `tui-alt-screen.ts`.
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
    private val writeLock: TuiLock = createTuiLock()
    private val queueLock: TuiLock = createTuiLock()
    private val pendingWrites: ArrayDeque<String> = ArrayDeque(4)
    private var pendingMouseTracking: Boolean? = null
    private var writeClosed: Boolean = false
    private var renderLockDepth: Int = 0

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
    private var previousColorSupport: TerminalColorSupport = TerminalColorSupport.TRUECOLOR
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
    private var pendingRenderInteractive: Boolean = false
    private var forceNextRender: Boolean = false
    private var dirtyDuringRender: Boolean = false
    private var dirtyInteractive: Boolean = false
    private var isRendering: Boolean = false
    private var inputBatchDepth: Int = 0
    private var batchNeedsRender: Boolean = false
    private var batchInteractive: Boolean = false
    private var lastFrameStartMark: TimeSource.Monotonic.ValueTimeMark? = null
    private var mouseTrackingEnabled: Boolean = false
    private var textSelection: TextSelection? = null
    private var lastUnselectedFullscreenLines: List<String> = emptyList()
    private val fullscreenLayoutCache: LayoutFrameCache = LayoutFrameCache()
    private val fullscreenHitRegions: LayoutHitRegions = LayoutHitRegions()
    private var lastOverlayPlacements: List<OverlayPlacement> = emptyList()

    // Axis 2 & 3 fullscreen segment-level finalization cache, per-row segment history, & VT diff buffers
    private class FinalizedSeg(
        val raw: String,
        val width: Int,
        val colorSupport: TerminalColorSupport,
        val cleanNoPad: String,
        val visWidth: Int,
        val hasAnsi: Boolean,
        val hasOsc8: Boolean,
        val hasCursor: Boolean = false,
    ) {
        fun appendReset(sb: StringBuilder) {
            if (!hasAnsi) return
            if (hasOsc8) sb.append(SEGMENT_RESET) else sb.append("\u001B[0m")
        }
    }

    private val segFinCache: Array<FinalizedSeg?> = arrayOfNulls(SEG_FIN_CACHE_SIZE)
    private val lineFinKey: Array<String?> = arrayOfNulls(SEG_FIN_CACHE_SIZE)
    private val lineFinVal: Array<String?> = arrayOfNulls(SEG_FIN_CACHE_SIZE)
    private var lineFinWidth: Int = -1
    private var lineFinColorSupport: TerminalColorSupport = TerminalColorSupport.TRUECOLOR
    private var lineFinHwCursor: Boolean = false

    private var fsSegRowCap: Int = 0
    private var prevFsSegCount: IntArray = IntArray(0)
    private var prevFsSegX: IntArray = IntArray(0)
    private var prevFsSegW: IntArray = IntArray(0)
    private var prevFsSegVal: Array<FinalizedSeg?> = emptyArray()
    private var curFsSegCount: IntArray = IntArray(0)
    private var curFsSegX: IntArray = IntArray(0)
    private var curFsSegW: IntArray = IntArray(0)
    private var curFsSegVal: Array<FinalizedSeg?> = emptyArray()
    private var fsRowChangedFlags: BooleanArray = BooleanArray(0)
    private var prevFsHasSegmentState: Boolean = false
    private var prevFsHadOverlayOrSelection: Boolean = false
    private var prevScrollTopRow: Int = -1
    private var prevScrollBottomRow: Int = -1
    private var prevScrollContentW: Int = -1
    private var prevScrollHasBar: Boolean = false
    private var fsVirtualDisplayLines: Array<String?> = emptyArray()
    private val fsDiffSb: StringBuilder = StringBuilder(4096)
    private val fsJoinSb: StringBuilder = StringBuilder(512)
    private val fsSpacesCache: Array<String?> = arrayOfNulls(257)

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
    private var overlayBgHwCursor: Boolean = false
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

    private fun clearFsSegmentDiffState() {
        prevFsHasSegmentState = false
        prevFsHadOverlayOrSelection = false
        prevScrollTopRow = -1
        prevScrollBottomRow = -1
        prevScrollContentW = -1
        prevScrollHasBar = false
        for (i in 0 until fsSegRowCap) {
            prevFsSegCount[i] = 0
            curFsSegCount[i] = 0
            fsVirtualDisplayLines[i] = null
            val base = i * LayoutFrameCache.MAX_ROW_SEGS
            for (s in 0 until LayoutFrameCache.MAX_ROW_SEGS) {
                prevFsSegVal[base + s] = null
                curFsSegVal[base + s] = null
            }
        }
        for (i in 0 until SEG_FIN_CACHE_SIZE) {
            segFinCache[i] = null
            lineFinKey[i] = null
            lineFinVal[i] = null
        }
    }

    private fun enqueueWriteLocked(payload: String) {
        if (payload.isNotEmpty()) {
            queueLock.withLock {
                if (!writeClosed) pendingWrites.addLast(payload)
            }
        }
    }

    private fun enqueueMouseTrackingLocked(enabled: Boolean) {
        queueLock.withLock {
            if (!writeClosed) pendingMouseTracking = enabled
        }
    }

    private inline fun <T> withRenderLockInternal(
        flushOnOutermostExit: Boolean = true,
        crossinline block: () -> T,
    ): T {
        var shouldFlushAfterUnlock = false
        val result = renderLock.withLock {
            renderLockDepth++
            try {
                block()
            } finally {
                renderLockDepth--
                if (renderLockDepth == 0 && flushOnOutermostExit) {
                    shouldFlushAfterUnlock = queueLock.withLock {
                        !writeClosed && (pendingWrites.isNotEmpty() || pendingMouseTracking != null)
                    }
                }
            }
        }
        if (shouldFlushAfterUnlock) {
            flushPendingWrites()
        }
        return result
    }

    private fun flushPendingWrites() {
        writeLock.withLock {
            while (true) {
                var isClosed = false
                var mouseToSet: Boolean? = null
                var combined = ""
                queueLock.withLock {
                    if (writeClosed) {
                        pendingWrites.clear()
                        pendingMouseTracking = null
                        isClosed = true
                    } else {
                        mouseToSet = pendingMouseTracking
                        pendingMouseTracking = null
                        combined = when (pendingWrites.size) {
                            0 -> ""
                            1 -> pendingWrites.removeFirst()
                            else -> {
                                var totalLen = 0
                                for (s in pendingWrites) totalLen += s.length
                                val sb = StringBuilder(totalLen)
                                while (pendingWrites.isNotEmpty()) sb.append(pendingWrites.removeFirst())
                                sb.toString()
                            }
                        }
                    }
                }
                if (isClosed) break
                mouseToSet?.let { terminal.setMouseTracking(it) }
                if (combined.isNotEmpty()) {
                    terminal.write(combined)
                } else if (mouseToSet == null) {
                    break
                }
            }
        }
    }

    private fun ensureFsSegmentCapacity(rows: Int) {
        if (rows <= fsSegRowCap) return
        fsSegRowCap = rows
        prevFsSegCount = IntArray(rows)
        prevFsSegX = IntArray(rows * LayoutFrameCache.MAX_ROW_SEGS)
        prevFsSegW = IntArray(rows * LayoutFrameCache.MAX_ROW_SEGS)
        prevFsSegVal = arrayOfNulls(rows * LayoutFrameCache.MAX_ROW_SEGS)
        curFsSegCount = IntArray(rows)
        curFsSegX = IntArray(rows * LayoutFrameCache.MAX_ROW_SEGS)
        curFsSegW = IntArray(rows * LayoutFrameCache.MAX_ROW_SEGS)
        curFsSegVal = arrayOfNulls(rows * LayoutFrameCache.MAX_ROW_SEGS)
        fsRowChangedFlags = BooleanArray(rows)
        fsVirtualDisplayLines = arrayOfNulls(rows)
        prevFsHasSegmentState = false
    }

    private fun fastIdentitySlot(s: String, salt: Int): Int {
        val len = s.length
        if (len == 0) return salt and SEG_FIN_CACHE_MASK
        val h = (len * 31) xor (s[0].code * 17) xor (s[len ushr 1].code * 7) xor s[len - 1].code xor (salt * 13)
        return (h xor (h ushr 8)) and SEG_FIN_CACHE_MASK
    }

    private fun finalizeSegmentCached(
        raw: String,
        segWidth: Int,
        colorSupport: TerminalColorSupport,
    ): FinalizedSeg {
        if (raw.isEmpty() || segWidth <= 0) return EMPTY_FINALIZED_SEG
        val slot = fastIdentitySlot(raw, segWidth * 7 + colorSupport.ordinal)
        val cached = segFinCache[slot]
        if (cached != null &&
            cached.raw === raw &&
            cached.width == segWidth &&
            cached.colorSupport == colorSupport
        ) {
            return cached
        }
        var line = normalizeTerminalOutput(raw)
        if (colorSupport != TerminalColorSupport.TRUECOLOR) {
            line = adaptAnsiColorsForSupport(line, colorSupport)
        }
        line = truncateToWidth(line, segWidth, ellipsis = "")
        val visW = visibleWidth(line).coerceAtMost(segWidth)
        val hasAnsi = '\u001B' in line
        val hasOsc8 = hasAnsi && "\u001B]8;" in line
        val created = FinalizedSeg(
            raw = raw,
            width = segWidth,
            colorSupport = colorSupport,
            cleanNoPad = line,
            visWidth = visW,
            hasAnsi = hasAnsi,
            hasOsc8 = hasOsc8,
        )
        segFinCache[slot] = created
        return created
    }

    private fun appendSpacesTo(sb: StringBuilder, count: Int) {
        if (count <= 0) return
        if (count < fsSpacesCache.size) {
            val s = fsSpacesCache[count] ?: " ".repeat(count).also { fsSpacesCache[count] = it }
            sb.append(s)
        } else {
            repeat(count) { sb.append(' ') }
        }
    }

    private fun joinRowFromPrevSegments(row: Int): String {
        if (!prevFsHasSegmentState || row !in 0 until fsSegRowCap) return ""
        val k = prevFsSegCount[row]
        if (k <= 0) return ""
        val base = row * LayoutFrameCache.MAX_ROW_SEGS
        if (k == 1 && prevFsSegX[base] == 0) {
            val seg = prevFsSegVal[base] ?: return ""
            return seg.cleanNoPad + SEGMENT_RESET
        }
        fsJoinSb.setLength(0)
        var col = 0
        for (s in 0 until k) {
            val sx = prevFsSegX[base + s]
            val sw = prevFsSegW[base + s]
            val seg = prevFsSegVal[base + s] ?: EMPTY_FINALIZED_SEG
            if (sx > col) {
                appendSpacesTo(fsJoinSb, sx - col)
                col = sx
            }
            fsJoinSb.append(seg.cleanNoPad)
            val isLast = s == k - 1
            if (!isLast) {
                val pad = (sw - seg.visWidth).coerceAtLeast(0)
                if (pad > 0) appendSpacesTo(fsJoinSb, pad)
                fsJoinSb.append(SEGMENT_RESET)
            } else {
                fsJoinSb.append(SEGMENT_RESET)
            }
            col = sx + sw
        }
        return fsJoinSb.toString()
    }

    private fun getUnselectedFullscreenLineLocked(row: Int): String? {
        if (lastUnselectedFullscreenLines.isNotEmpty()) {
            return lastUnselectedFullscreenLines.getOrNull(row)
        }
        if (prevFsHasSegmentState && row in 0 until previousHeight) {
            return joinRowFromPrevSegments(row)
        }
        return previousLines.getOrNull(row)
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
                if (prevComp != null && overlayBgHwCursor == showHardwareCursor && (prevOv === overlayLine || prevOv == overlayLine)) {
                    return prevComp
                }
                val resolvedOv = if (FAKE_CURSOR_START in overlayLine) {
                    resolveFakeCursorsInLine(overlayLine, showHardwareCursor)
                } else {
                    overlayLine
                }
                val clippedOverlay = truncateToWidth(resolvedOv, targetOverlayW, ellipsis = "", pad = true)
                val comp = buildString(cachedPref.length + clippedOverlay.length + SEGMENT_RESET.length + cachedAft.length) {
                    append(cachedPref)
                    append(clippedOverlay)
                    append(SEGMENT_RESET)
                    append(cachedAft)
                }
                overlayBgOverlayLine[rowIndex] = overlayLine
                overlayBgComposited[rowIndex] = comp
                overlayBgHwCursor = showHardwareCursor
                return comp
            }
            val resolvedOv = if (FAKE_CURSOR_START in overlayLine) {
                resolveFakeCursorsInLine(overlayLine, showHardwareCursor)
            } else {
                overlayLine
            }
            val clippedOverlay = truncateToWidth(resolvedOv, targetOverlayW, ellipsis = "", pad = true)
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
            overlayBgHwCursor = showHardwareCursor
            return comp
        }
        return compositeTuiLine(baseLine, overlayLine, col, overlayWidth, totalWidth)
    }

    public var onDebug: (() -> Unit)? = null

    /**
     * Runs [block] while holding the TUI's reentrant render/input lock so background
     * component tree mutations cannot race with differential rendering. Any queued terminal
     * writes produced inside [block] flush immediately after the outermost lock releases.
     */
    public fun <T> withRenderLock(block: () -> T): T =
        withRenderLockInternal(flushOnOutermostExit = true, block = block)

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
            clearFsSegmentDiffState()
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
        val line = getUnselectedFullscreenLineLocked(row) ?: return@withLock null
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
        val line = getUnselectedFullscreenLineLocked(row) ?: return@withLock null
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
        val totalRows = when {
            lastUnselectedFullscreenLines.isNotEmpty() -> lastUnselectedFullscreenLines.size
            prevFsHasSegmentState && previousHeight > 0 -> previousHeight
            else -> previousLines.size
        }
        if (totalRows <= 0) return@withLock ""
        val width = previousWidth.takeIf { it > 0 } ?: terminal.columns.coerceAtLeast(10)
        val sr = sel.startRow.coerceIn(0, totalRows - 1)
        val er = sel.endRow.coerceIn(sr, totalRows - 1)
        if (er < sr) return@withLock ""
        val sb = StringBuilder((er - sr + 1) * 48)
        for (row in sr..er) {
            if (row > sr) sb.append('\n')
            val range = sel.columnRangeForRow(row, width) ?: continue
            val rowLine = getUnselectedFullscreenLineLocked(row) ?: continue
            val chunk = extractPlainColumnRange(rowLine, range.first, range.second).trimEnd(' ')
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
        val shouldRender = withRenderLockInternal(flushOnOutermostExit = true) {
            if (mode == nextMode) return@withRenderLockInternal false
            val wasStarted = started
            if (wasStarted) {
                if (mode == TuiMode.FULLSCREEN && nextMode == TuiMode.REGULAR) {
                    val mouseOff = if (mouseTrackingEnabled) {
                        mouseTrackingEnabled = false
                        enqueueMouseTrackingLocked(false)
                        MOUSE_TRACKING_OFF
                    } else {
                        ""
                    }
                    enqueueWriteLocked("$mouseOff\u001B[?7h\u001B[?1049l")
                } else if (mode == TuiMode.REGULAR && nextMode == TuiMode.FULLSCREEN) {
                    mouseTrackingEnabled = true
                    enqueueWriteLocked("\u001B[?1049h\u001B[?7l$MOUSE_TRACKING_ON")
                    enqueueMouseTrackingLocked(true)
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
            clearFsSegmentDiffState()
            fullscreenHitRegions.clear()
            lastOverlayPlacements = emptyList()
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

    /**
     * Returns `true` when an active capturing overlay or the currently focused component
     * declares [Component.capturesViewportInput], meaning global viewport scrolling should yield.
     */
    public fun isViewportInputCaptured(): Boolean = renderLock.withLock {
        overlays.any { !it.hidden && !it.options.nonCapturing } ||
            (focusedComponent?.capturesViewportInput == true)
    }

    /**
     * Returns the rendered screen-space scrollbar rect for [scrollView] (or the first scrollable
     * region if `null`), or `null` when no scrollbar is visible.
     */
    public fun getScrollbarRect(scrollView: ScrollView? = null): LayoutRect? = renderLock.withLock {
        val hit = if (scrollView != null) {
            fullscreenHitRegions.scrollRegions.firstOrNull { it.scrollView === scrollView }
        } else {
            fullscreenHitRegions.scrollRegions.firstOrNull()
        }
        hit?.scrollbarRect
    }

    /**
     * Returns the rendered screen-space content rect for [scrollView] (or the first scrollable
     * region if `null`).
     */
    public fun getScrollContentRect(scrollView: ScrollView? = null): LayoutRect? = renderLock.withLock {
        val hit = if (scrollView != null) {
            fullscreenHitRegions.scrollRegions.firstOrNull { it.scrollView === scrollView }
        } else {
            fullscreenHitRegions.scrollRegions.firstOrNull()
        }
        hit?.contentRect
    }

    /**
     * Returns the topmost visible overlay placement (component + rendered screen rect), or `null`.
     */
    public fun getTopOverlayPlacement(): OverlayPlacement? = renderLock.withLock {
        lastOverlayPlacements.lastOrNull()
    }

    /**
     * Returns the last rendered viewport placement and scroll offset of a leaf [component]
     * in either [TuiMode.FULLSCREEN] or [TuiMode.REGULAR], or `null` if not currently laid out.
     */
    public fun getComponentPlacement(component: Component): ComponentPlacement? = renderLock.withLock {
        if (mode == TuiMode.FULLSCREEN) {
            val hit = fullscreenHitRegions.leafRegions.firstOrNull { it.component === component }
                ?: return@withLock null
            return@withLock ComponentPlacement(hit.rect, hit.lineOffset)
        }
        val segs = previousChildSegments
        val totalLines = previousLines.size
        val vpHeight = previousHeight
        val vpWidth = previousWidth
        if (segs.isEmpty() || vpHeight <= 0 || vpWidth <= 0) return@withLock null
        var segIdx = 0
        var docRow = 0
        var foundStart = -1
        var foundCount = 0
        fun walk(container: Container) {
            for (child in container.children) {
                if (foundStart >= 0) return
                if (child::class == Container::class) {
                    walk(child as Container)
                } else {
                    val count = if (segIdx < segs.size) segs[segIdx].size else 0
                    if (child === component) {
                        foundStart = docRow
                        foundCount = count
                        return
                    }
                    docRow += count
                    segIdx++
                }
            }
        }
        walk(this)
        if (foundStart < 0 || foundCount <= 0) return@withLock null
        val viewportStart = (totalLines - vpHeight).coerceAtLeast(0)
        val rawY = foundStart - viewportStart
        val lineOffset = (-rawY).coerceAtLeast(0)
        if (lineOffset >= foundCount) return@withLock null
        val rectY = rawY.coerceAtLeast(0)
        if (rectY >= vpHeight) return@withLock null
        val visibleH = (foundCount - lineOffset).coerceIn(0, vpHeight - rectY)
        if (visibleH <= 0) return@withLock null
        ComponentPlacement(LayoutRect(x = 0, y = rectY, width = vpWidth, height = visibleH), lineOffset)
    }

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
        writeLock.withLock {
            queueLock.withLock {
                writeClosed = false
                pendingWrites.clear()
                pendingMouseTracking = null
            }
        }
        // Start the underlying terminal driver FIRST so raw mode, JLine writer, and Win32 VT
        // processing are active before writing alt-screen, mouse tracking, and cursor escapes.
        terminal.setInputBatchHooks(::beginInputBatch, ::endInputBatch)
        try {
            terminal.start(
                onInput = { handleTerminalInput(it) },
                onResize = {
                    if (terminal is VirtualTerminal) {
                        renderNow(force = true)
                    } else {
                        requestInteractiveRender(force = true)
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
        val racedWithStop = withRenderLockInternal(flushOnOutermostExit = true) {
            if (lifecycleState != LifecycleState.STARTING) return@withRenderLockInternal true
            if (mode == TuiMode.FULLSCREEN) {
                mouseTrackingEnabled = true
                enqueueWriteLocked("\u001B[?1049h\u001B[?7l$MOUSE_TRACKING_ON")
                enqueueMouseTrackingLocked(true)
            }
            enqueueWriteLocked("\u001B[?25l")
            lifecycleState = LifecycleState.STARTED
            false
        }
        if (racedWithStop) {
            writeLock.withLock {
                runCatching { terminal.stop() }
            }
        } else {
            renderNow(force = true)
        }
    }

    private data class StopTeardown(
        val wasFullscreen: Boolean,
        val disableMouse: Boolean,
        val regularMoveDelta: Int,
        val regularNewline: Boolean,
    )

    public fun stop() {
        val teardown: StopTeardown? = renderLock.withLock {
            if (lifecycleState != LifecycleState.STARTED) {
                lifecycleState = LifecycleState.STOPPED
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                queueLock.withLock {
                    writeClosed = true
                    pendingWrites.clear()
                    pendingMouseTracking = null
                }
                tuiJob.cancel()
                return@withLock null
            }
            lifecycleState = LifecycleState.STOPPED
            pendingRenderJob?.cancel()
            pendingRenderJob = null
            dirtyDuringRender = false
            forceNextRender = false

            val wasFullscreen = mode == TuiMode.FULLSCREEN
            val disableMouse = wasFullscreen && mouseTrackingEnabled
            if (disableMouse) mouseTrackingEnabled = false
            val regularNewline = !wasFullscreen && previousLines.isNotEmpty()
            val regularMoveDelta = if (regularNewline) {
                (previousLines.size - 1) - hardwareCursorRow
            } else {
                0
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
            clearFsSegmentDiffState()
            fullscreenHitRegions.clear()
            lastOverlayPlacements = emptyList()
            clearOverlayBgCache()
            queueLock.withLock {
                writeClosed = true
                pendingWrites.clear()
                pendingMouseTracking = null
            }
            inputBatchDepth = 0
            batchNeedsRender = false
            batchInteractive = false
            dirtyInteractive = false
            pendingRenderInteractive = false
            lastFrameStartMark = null
            tuiJob.cancel()
            StopTeardown(
                wasFullscreen = wasFullscreen,
                disableMouse = disableMouse,
                regularMoveDelta = regularMoveDelta,
                regularNewline = regularNewline,
            )
        }
        if (teardown != null) {
            // Serialize teardown under writeLock AFTER releasing renderLock so any in-flight
            // flushPendingWrites() finishes completely before alt-screen exit & showCursor().
            writeLock.withLock {
                queueLock.withLock {
                    pendingWrites.clear()
                    pendingMouseTracking = null
                }
                if (teardown.wasFullscreen) {
                    val mouseOff = if (teardown.disableMouse) {
                        terminal.setMouseTracking(false)
                        MOUSE_TRACKING_OFF
                    } else {
                        ""
                    }
                    terminal.write("$mouseOff\u001B[?7h\u001B[?1049l")
                } else if (teardown.regularNewline) {
                    if (teardown.regularMoveDelta > 0) terminal.moveBy(teardown.regularMoveDelta)
                    terminal.write("\r\n")
                }
                terminal.showCursor()
                terminal.stop()
            }
        }
    }

    public fun beginInputBatch() {
        renderLock.withLock {
            inputBatchDepth++
        }
    }

    public fun endInputBatch() {
        var shouldRenderNow = false
        var immediateForce = false
        renderLock.withLock {
            if (inputBatchDepth > 0) inputBatchDepth--
            if (inputBatchDepth > 0 || !batchNeedsRender) return@withLock
            val interactive = batchInteractive
            batchNeedsRender = false
            batchInteractive = false
            if (!started) return@withLock
            if (isRendering) {
                dirtyDuringRender = true
                if (interactive) dirtyInteractive = true
                return@withLock
            }
            if (terminal is VirtualTerminal) {
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                pendingRenderInteractive = false
                immediateForce = forceNextRender
                forceNextRender = false
                shouldRenderNow = true
                return@withLock
            }
            val budgetMs = if (interactive) INTERACTIVE_FRAME_BUDGET_MS else STREAM_FRAME_BUDGET_MS
            val elapsedMs = lastFrameStartMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
            if (interactive && elapsedMs >= budgetMs) {
                // Leading-edge immediate render (0ms artificial timer wait when idle >= 8ms)
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                pendingRenderInteractive = false
                immediateForce = forceNextRender
                forceNextRender = false
                shouldRenderNow = true
                return@withLock
            }
            val remainingMs = (budgetMs - elapsedMs).coerceAtLeast(1L)
            if (pendingRenderJob?.isActive == true) {
                if (interactive && !pendingRenderInteractive) {
                    pendingRenderJob?.cancel()
                    pendingRenderJob = null
                    scheduleDebouncedRenderLocked(remainingMs, interactive = true)
                }
                return@withLock
            }
            scheduleDebouncedRenderLocked(
                delayMs = if (elapsedMs >= budgetMs) 0L else remainingMs,
                interactive = interactive,
            )
        }
        if (shouldRenderNow) {
            renderNow(force = immediateForce)
        }
    }

    public fun requestRender(force: Boolean = false) {
        requestRenderInternal(force = force, interactive = false)
    }

    /**
     * Requests a leading-edge interactive render (0ms idle latency, 120Hz deadline pacing,
     * coalesced once per OS input batch when inside [beginInputBatch]..[endInputBatch]).
     */
    public fun requestInteractiveRender(force: Boolean = false) {
        requestRenderInternal(force = force, interactive = true)
    }

    private fun requestRenderInternal(force: Boolean, interactive: Boolean) {
        var shouldRenderNow = false
        var immediateForce = false
        renderLock.withLock {
            if (force) forceNextRender = true
            if (!started) return@withLock
            if (inputBatchDepth > 0) {
                batchNeedsRender = true
                if (interactive) batchInteractive = true
                return@withLock
            }
            if (isRendering) {
                dirtyDuringRender = true
                if (interactive) dirtyInteractive = true
                return@withLock
            }
            if (interactive && terminal is VirtualTerminal) {
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                pendingRenderInteractive = false
                immediateForce = forceNextRender
                forceNextRender = false
                shouldRenderNow = true
                return@withLock
            }
            val budgetMs = if (interactive) INTERACTIVE_FRAME_BUDGET_MS else STREAM_FRAME_BUDGET_MS
            val elapsedMs = lastFrameStartMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
            if (interactive && elapsedMs >= budgetMs) {
                pendingRenderJob?.cancel()
                pendingRenderJob = null
                pendingRenderInteractive = false
                immediateForce = forceNextRender
                forceNextRender = false
                shouldRenderNow = true
                return@withLock
            }
            val remainingMs = (budgetMs - elapsedMs).coerceAtLeast(1L)
            if (pendingRenderJob?.isActive == true) {
                if (interactive && !pendingRenderInteractive) {
                    pendingRenderJob?.cancel()
                    pendingRenderJob = null
                    scheduleDebouncedRenderLocked(remainingMs, interactive = true)
                }
                return@withLock
            }
            scheduleDebouncedRenderLocked(
                delayMs = if (elapsedMs >= budgetMs) 0L else remainingMs,
                interactive = interactive,
            )
        }
        if (shouldRenderNow) {
            renderNow(force = immediateForce)
        }
    }

    private fun scheduleDebouncedRenderLocked(delayMs: Long = STREAM_FRAME_BUDGET_MS, interactive: Boolean = false) {
        pendingRenderInteractive = interactive
        pendingRenderJob = renderScope.launch {
            if (delayMs > 0L) delay(delayMs)
            val (shouldRun, forceFlag) = renderLock.withLock {
                pendingRenderJob = null
                pendingRenderInteractive = false
                val f = forceNextRender
                forceNextRender = false
                started to f
            }
            if (shouldRun) renderNow(force = forceFlag)
        }
    }

    public fun renderNow(force: Boolean = false) {
        withRenderLockInternal(flushOnOutermostExit = true) {
            if (!started) return@withRenderLockInternal
            pendingRenderJob?.cancel()
            pendingRenderJob = null
            pendingRenderInteractive = false
            val effectiveForce = force || forceNextRender
            forceNextRender = false
            isRendering = true
            lastFrameStartMark = TimeSource.Monotonic.markNow()
            try {
                val width = terminal.columns.coerceAtLeast(10)
                val height = terminal.rows.coerceAtLeast(4)
                val hasActiveOverlay = overlays.any { !it.hidden }

                if (mode == TuiMode.REGULAR) {
                    renderRegularDirect(width, height, effectiveForce, hasActiveOverlay)
                } else {
                    renderFullscreenFrameLocked(width, height, effectiveForce, hasActiveOverlay)
                }
            } finally {
                isRendering = false
                if (dirtyDuringRender && started && pendingRenderJob?.isActive != true) {
                    val wasInteractive = dirtyInteractive
                    dirtyDuringRender = false
                    dirtyInteractive = false
                    val budgetMs = if (wasInteractive) INTERACTIVE_FRAME_BUDGET_MS else STREAM_FRAME_BUDGET_MS
                    val elapsedMs = lastFrameStartMark?.elapsedNow()?.inWholeMilliseconds ?: budgetMs
                    val remainingMs = (budgetMs - elapsedMs).coerceAtLeast(1L)
                    scheduleDebouncedRenderLocked(delayMs = remainingMs, interactive = wasInteractive)
                }
            }
        }
    }

    private fun renderFullscreenFrameLocked(
        width: Int,
        height: Int,
        effectiveForce: Boolean,
        hasActiveOverlay: Boolean,
    ) {
        previousChildSegments = emptyList()
        previousSegmentHasMarker = BooleanArray(0)
        baseRegularLines.clear()
        baseRegularSnapshot = emptyList()
        baseRegularSnapshotDirty = false
        previousOverlayStart = -1

        val root = layoutRoot ?: this
        val colorSupport = terminal.colorSupport
        val hasSelection = textSelection != null && !textSelection!!.isEmpty
        val useSegmentFastPath = !hasActiveOverlay && !hasSelection
        val layoutFrame = renderLayoutFrameCached(
            root = root,
            width = width,
            height = height,
            cache = fullscreenLayoutCache,
            hitRegions = fullscreenHitRegions,
            materializeCanvas = !useSegmentFastPath,
        )

        if (useSegmentFastPath &&
            renderFullscreenSegmentFastPathLocked(width, height, colorSupport, effectiveForce)
        ) {
            return
        }

        // Standard full-line path for overlays, active text selection, or complex overlapping rows.
        val rawLines: List<String> = if (useSegmentFastPath) {
            // Segment fast path bailed out due to a complex overlapping row -> copy off scratchCanvas so
            // previousSourceLines / prevFsRawLines never alias mutable LayoutFrameCache.scratchCanvas.
            val mat = ArrayList(layoutFrame.lines)
            fullscreenLayoutCache.materializeRows(height, width, mat)
            mat
        } else {
            layoutFrame.lines
        }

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
            compositeOverlays(baseResolved, width, height)
        } else {
            prevFsRawLines = emptyList()
            prevFsBaseResolved = emptyList()
            lastOverlayPlacements = emptyList()
            resolveFakeCursors(rawLines, showHardwareCursor)
        }

        val (cleanLines, cursorPos) = extractCursorPositionAndFinalize(withCursors, width, height, colorSupport)
        prevFsCursorPos = cursorPos
        val prevUnselected = lastUnselectedFullscreenLines
        if (width != previousWidth || height != previousHeight) {
            textSelection = null
        } else {
            val curSel = textSelection
            if (curSel != null && !curSel.isEmpty) {
                val sr = curSel.startRow.coerceIn(0, cleanLines.lastIndex)
                val er = curSel.endRow.coerceIn(sr, cleanLines.lastIndex)
                for (row in sr..er) {
                    val prevRow = if (prevUnselected.isNotEmpty()) {
                        prevUnselected.getOrNull(row)
                    } else if (prevFsHasSegmentState) {
                        joinRowFromPrevSegments(row)
                    } else {
                        null
                    }
                    if (prevRow != null &&
                        cleanLines[row] !== prevRow &&
                        cleanLines[row] != prevRow &&
                        dev.pik.tui.util.stripAnsi(cleanLines[row]) != dev.pik.tui.util.stripAnsi(prevRow)
                    ) {
                        textSelection = null
                        break
                    }
                }
            }
        }
        lastUnselectedFullscreenLines = cleanLines
        val activeSel = textSelection
        val displayLines = if (activeSel != null && !activeSel.isEmpty) {
            applyFullscreenSelectionHighlight(cleanLines, activeSel, width)
        } else {
            cleanLines
        }

        if (previousLines.isEmpty() && prevFsHasSegmentState && width == previousWidth && height == previousHeight) {
            // Reconstruct what is actually on screen from prevFsSeg* when transitioning from segment
            // fast path to full-line diff (overlay/selection open) so only changed rows redraw.
            previousLines = List(height) { r -> joinRowFromPrevSegments(r) }
        }
        (terminal as? VirtualTerminal)?.recordRenderedLines(displayLines)
        renderFullscreenDiff(displayLines, width, height, cursorPos, effectiveForce)
        previousSourceLines = withCursors
        previousFinalizedWidth = width
        previousShowHardwareCursor = showHardwareCursor
        previousColorSupport = colorSupport
        prevFsHasSegmentState = false
        prevFsHadOverlayOrSelection = hasActiveOverlay || (activeSel != null && !activeSel.isEmpty)
        prevScrollTopRow = -1
        prevScrollBottomRow = -1
    }

    /**
     * Zero-join, segment-finalized fullscreen fast path (Axes 2 & 3):
     * - Finalizes each layout segment via the 256-slot O(1) identity cache so scrolled transcript rows
     *   never re-run `normalizeTerminalOutput` + `truncateToWidth`.
     * - Uses single-column `DECSTBM` hardware scrolling when only a full-width `ScrollView` shifted.
     * - Uses split-pane region-local updates (`CUP` + content + `ECH`) without `\x1b[2K`, keeping
     *   unchanged Inspector and scrollbar columns at 0 bytes transmitted.
     */
    private fun renderFullscreenSegmentFastPathLocked(
        width: Int,
        height: Int,
        colorSupport: TerminalColorSupport,
        effectiveForce: Boolean,
    ): Boolean {
        val cache = fullscreenLayoutCache
        for (r in 0 until height) {
            if (cache.curRowComplex[r]) return false
        }

        prevFsRawLines = emptyList()
        prevFsBaseResolved = emptyList()
        lastOverlayPlacements = emptyList()

        ensureFsSegmentCapacity(height)
        val sizeChanged = width != previousWidth || height != previousHeight
        val modeChanged = colorSupport != previousColorSupport || showHardwareCursor != previousShowHardwareCursor
        val canUsePrevSegs = !effectiveForce && !sizeChanged && !modeChanged &&
            prevFsHasSegmentState && !prevFsHadOverlayOrSelection

        var cursorPos: CursorPos? = null
        var anyRowChanged = effectiveForce || sizeChanged || modeChanged || !prevFsHasSegmentState || prevFsHadOverlayOrSelection
        val rowChangedFlags = fsRowChangedFlags
        for (r in 0 until height) rowChangedFlags[r] = false

        for (r in 0 until height) {
            val k = cache.curSegCount[r]
            curFsSegCount[r] = k
            val base = r * LayoutFrameCache.MAX_ROW_SEGS
            val prevK = if (canUsePrevSegs) prevFsSegCount[r] else -1
            var rowSame = canUsePrevSegs && k == prevK

            for (s in 0 until k) {
                val idx = base + s
                val sx = cache.curSegX[idx]
                val sw = cache.curSegW[idx]
                val raw = cache.curSegRaw[idx] ?: ""
                curFsSegX[idx] = sx
                curFsSegW[idx] = sw

                val prevSeg = if (canUsePrevSegs && s < prevK) prevFsSegVal[idx] else null
                if (prevSeg != null &&
                    prevFsSegX[idx] == sx && prevFsSegW[idx] == sw &&
                    prevSeg.raw === raw &&
                    !prevSeg.hasCursor
                ) {
                    curFsSegVal[idx] = prevSeg
                    continue
                }

                val hasMarker = CURSOR_MARKER in raw || FAKE_CURSOR_START in raw
                val fin: FinalizedSeg = if (hasMarker) {
                    var line = if (FAKE_CURSOR_START in raw) resolveFakeCursorsInLine(raw, showHardwareCursor) else raw
                    val markerIdx = line.indexOf(CURSOR_MARKER)
                    if (markerIdx >= 0) {
                        val localCol = visibleWidth(line.substring(0, markerIdx)).coerceIn(0, (sw - 1).coerceAtLeast(0))
                        cursorPos = CursorPos(row = r, col = (sx + localCol).coerceIn(0, width - 1))
                        line = line.replace(CURSOR_MARKER, "")
                    }
                    line = normalizeTerminalOutput(line)
                    if (colorSupport != TerminalColorSupport.TRUECOLOR) {
                        line = adaptAnsiColorsForSupport(line, colorSupport)
                    }
                    line = truncateToWidth(line, sw, ellipsis = "")
                    val visW = visibleWidth(line).coerceAtMost(sw)
                    val hasAnsi = '\u001B' in line
                    val hasOsc8 = hasAnsi && "\u001B]8;" in line
                    FinalizedSeg(
                        raw = raw,
                        width = sw,
                        colorSupport = colorSupport,
                        cleanNoPad = line,
                        visWidth = visW,
                        hasAnsi = hasAnsi,
                        hasOsc8 = hasOsc8,
                        hasCursor = true,
                    )
                } else {
                    finalizeSegmentCached(raw, sw, colorSupport)
                }
                curFsSegVal[idx] = fin
                if (rowSame) {
                    if (prevSeg == null ||
                        prevFsSegX[idx] != sx ||
                        prevFsSegW[idx] != sw ||
                        (prevSeg.cleanNoPad !== fin.cleanNoPad && prevSeg.cleanNoPad != fin.cleanNoPad)
                    ) {
                        rowSame = false
                    }
                }
            }
            if (!rowSame) {
                rowChangedFlags[r] = true
                anyRowChanged = true
            }
        }

        // Preserve VirtualTerminal test snapshots cleanly (reusing unchanged row Strings in O(1))
        val vt = terminal as? VirtualTerminal
        if (vt != null) {
            val snap = ArrayList<String>(height)
            for (r in 0 until height) {
                val existing = if (!rowChangedFlags[r] && !effectiveForce && !sizeChanged && !modeChanged) {
                    fsVirtualDisplayLines[r]
                } else {
                    null
                }
                val rowStr = existing ?: joinRowFromCurSegments(r).also { fsVirtualDisplayLines[r] = it }
                snap.add(rowStr)
            }
            vt.recordRenderedLines(snap)
            previousLines = snap
            lastUnselectedFullscreenLines = snap
        } else {
            // Defer joining full lines on real terminals until selection/overlay actually requests them.
            // Always clear previousLines so a prior overlay/selection snapshot can never make a
            // subsequent identical overlay render invisible on real terminals.
            lastUnselectedFullscreenLines = emptyList()
            previousLines = emptyList()
        }

        val targetRow = cursorPos?.row?.coerceIn(0, height - 1) ?: -1
        val targetCol = cursorPos?.col?.coerceIn(0, width - 1) ?: -1
        val cursorVisible = cursorPos != null && showHardwareCursor
        val cursorChanged = cursorVisible != previousFsCursorVisible ||
            targetRow != previousFsCursorRow || targetCol != previousFsCursorCol

        val fullRedraw = effectiveForce || sizeChanged || !prevFsHasSegmentState || prevFsHadOverlayOrSelection

        // Identify single-column scroll region metadata for DECSTBM hardware scroll
        val singleScrollRegion = fullscreenHitRegions.scrollRegions.singleOrNull()
        val scrollTopRow: Int
        val scrollBottomRow: Int
        val scrollContentW: Int
        val scrollHasBar: Boolean
        if (singleScrollRegion != null &&
            singleScrollRegion.contentRect.x == 0 &&
            singleScrollRegion.contentRect.height >= 6
        ) {
            val cr = singleScrollRegion.contentRect
            val br = singleScrollRegion.scrollbarRect
            val hasBar = br != null && br.x == cr.width && br.width == 1 && br.y == cr.y && br.height == cr.height
            if (cr.width + (if (hasBar) 1 else 0) == width) {
                scrollTopRow = cr.y
                scrollBottomRow = cr.y + cr.height - 1
                scrollContentW = cr.width
                scrollHasBar = hasBar
            } else {
                scrollTopRow = -1; scrollBottomRow = -1; scrollContentW = -1; scrollHasBar = false
            }
        } else {
            scrollTopRow = -1; scrollBottomRow = -1; scrollContentW = -1; scrollHasBar = false
        }

        if (anyRowChanged || cursorChanged) {
            val sb = fsDiffSb
            sb.setLength(0)
            sb.append("\u001B[?2026h")

            if (fullRedraw) {
                sb.append("\u001B[2J\u001B[H")
                for (r in 0 until height) {
                    sb.append("\u001B[").append(r + 1).append(";1H\u001B[2K")
                    appendFullCurRow(sb, r)
                }
            } else {
                val decstbmDelta = detectSingleColumnScrollDelta(
                    scrollTopRow = scrollTopRow,
                    scrollBottomRow = scrollBottomRow,
                    scrollContentW = scrollContentW,
                    scrollHasBar = scrollHasBar,
                    cursorPos = cursorPos,
                )
                if (decstbmDelta != 0) {
                    emitDecstbmScrollDiff(
                        sb = sb,
                        height = height,
                        width = width,
                        top = scrollTopRow,
                        bottom = scrollBottomRow,
                        contentW = scrollContentW,
                        hasBar = scrollHasBar,
                        delta = decstbmDelta,
                        rowChangedFlags = rowChangedFlags,
                    )
                } else {
                    for (r in 0 until height) {
                        if (!rowChangedFlags[r]) continue
                        emitSegmentOrFullRowDiff(sb, r, width)
                    }
                }
            }

            if (cursorPos != null) {
                sb.append("\u001B[").append(targetRow + 1).append(';').append(targetCol + 1).append('H')
            }
            sb.append(if (cursorVisible) "\u001B[?25h" else "\u001B[?25l")
            sb.append("\u001B[?2026l")
            enqueueWriteLocked(sb.toString())
        }

        // O(1) swap curFsSeg* -> prevFsSeg* for next frame's exact diff
        val tmpCount = prevFsSegCount; prevFsSegCount = curFsSegCount; curFsSegCount = tmpCount
        val tmpX = prevFsSegX; prevFsSegX = curFsSegX; curFsSegX = tmpX
        val tmpW = prevFsSegW; prevFsSegW = curFsSegW; curFsSegW = tmpW
        val tmpVal = prevFsSegVal; prevFsSegVal = curFsSegVal; curFsSegVal = tmpVal

        prevFsHasSegmentState = true
        prevFsHadOverlayOrSelection = false
        prevScrollTopRow = scrollTopRow
        prevScrollBottomRow = scrollBottomRow
        prevScrollContentW = scrollContentW
        prevScrollHasBar = scrollHasBar
        prevFsCursorPos = cursorPos
        previousWidth = width
        previousHeight = height
        previousFinalizedWidth = width
        previousShowHardwareCursor = showHardwareCursor
        previousColorSupport = colorSupport
        previousSourceLines = emptyList()
        hardwareCursorRow = if (cursorPos != null) targetRow else 0
        previousFsCursorRow = targetRow
        previousFsCursorCol = targetCol
        previousFsCursorVisible = cursorVisible
        return true
    }

    private fun joinRowFromCurSegments(row: Int): String {
        val k = curFsSegCount[row]
        if (k <= 0) return ""
        val base = row * LayoutFrameCache.MAX_ROW_SEGS
        if (k == 1 && curFsSegX[base] == 0) {
            val seg = curFsSegVal[base] ?: return ""
            return seg.cleanNoPad + SEGMENT_RESET
        }
        fsJoinSb.setLength(0)
        var col = 0
        for (s in 0 until k) {
            val sx = curFsSegX[base + s]
            val sw = curFsSegW[base + s]
            val seg = curFsSegVal[base + s] ?: EMPTY_FINALIZED_SEG
            if (sx > col) {
                appendSpacesTo(fsJoinSb, sx - col)
                col = sx
            }
            fsJoinSb.append(seg.cleanNoPad)
            val isLast = s == k - 1
            if (!isLast) {
                val pad = (sw - seg.visWidth).coerceAtLeast(0)
                if (pad > 0) appendSpacesTo(fsJoinSb, pad)
                fsJoinSb.append(SEGMENT_RESET)
            } else {
                fsJoinSb.append(SEGMENT_RESET)
            }
            col = sx + sw
        }
        return fsJoinSb.toString()
    }

    private fun appendFullCurRow(sb: StringBuilder, row: Int) {
        val k = curFsSegCount[row]
        if (k <= 0) return
        val base = row * LayoutFrameCache.MAX_ROW_SEGS
        var col = 0
        for (s in 0 until k) {
            val sx = curFsSegX[base + s]
            val sw = curFsSegW[base + s]
            val seg = curFsSegVal[base + s] ?: EMPTY_FINALIZED_SEG
            if (sx > col) {
                appendSpacesTo(sb, sx - col)
                col = sx
            }
            sb.append(seg.cleanNoPad)
            seg.appendReset(sb)
            if (s < k - 1) {
                val pad = (sw - seg.visWidth).coerceAtLeast(0)
                if (pad > 0) appendSpacesTo(sb, pad)
            }
            col = sx + sw
        }
    }

    private fun emitSegmentOrFullRowDiff(sb: StringBuilder, row: Int, totalWidth: Int) {
        val k = curFsSegCount[row]
        val prevK = prevFsSegCount[row]
        val base = row * LayoutFrameCache.MAX_ROW_SEGS
        var sameLayout = k >= 2 && k == prevK
        if (sameLayout) {
            var expectedX = 0
            for (s in 0 until k) {
                val sx = curFsSegX[base + s]
                val sw = curFsSegW[base + s]
                if (sx != prevFsSegX[base + s] || sw != prevFsSegW[base + s] || sx != expectedX) {
                    sameLayout = false
                    break
                }
                expectedX = sx + sw
            }
        }
        if (!sameLayout) {
            sb.append("\u001B[").append(row + 1).append(";1H\u001B[2K")
            appendFullCurRow(sb, row)
            return
        }

        // Region-local pane diff: update ONLY changed horizontal panes without `\x1b[2K` erasing unchanged right panes!
        for (s in 0 until k) {
            val idx = base + s
            val curSeg = curFsSegVal[idx] ?: EMPTY_FINALIZED_SEG
            val prevSeg = prevFsSegVal[idx] ?: EMPTY_FINALIZED_SEG
            if (curSeg === prevSeg || curSeg.cleanNoPad === prevSeg.cleanNoPad || curSeg.cleanNoPad == prevSeg.cleanNoPad) {
                continue
            }
            val sx = curFsSegX[idx]
            val sw = curFsSegW[idx]
            sb.append("\u001B[").append(row + 1).append(';').append(sx + 1).append('H')
            sb.append(curSeg.cleanNoPad)
            curSeg.appendReset(sb)
            val clearCount = (prevSeg.visWidth - curSeg.visWidth).coerceAtLeast(0).coerceAtMost(sw - curSeg.visWidth)
            if (clearCount > 0) {
                val isRightEdge = (s == k - 1) && (sx + sw >= totalWidth)
                if (isRightEdge && clearCount > 3) {
                    sb.append("\u001B[K")
                } else if (clearCount <= 6) {
                    appendSpacesTo(sb, clearCount)
                } else {
                    sb.append("\u001B[").append(clearCount).append('X')
                }
            }
        }
    }

    private fun detectSingleColumnScrollDelta(
        scrollTopRow: Int,
        scrollBottomRow: Int,
        scrollContentW: Int,
        scrollHasBar: Boolean,
        cursorPos: CursorPos?,
    ): Int {
        if (scrollTopRow < 0 || scrollBottomRow <= scrollTopRow) return 0
        if (scrollTopRow != prevScrollTopRow ||
            scrollBottomRow != prevScrollBottomRow ||
            scrollContentW != prevScrollContentW ||
            scrollHasBar != prevScrollHasBar
        ) {
            return 0
        }
        if (cursorPos != null && cursorPos.row in scrollTopRow..scrollBottomRow) return 0
        val vpH = scrollBottomRow - scrollTopRow + 1
        val maxDelta = (vpH / 2).coerceAtLeast(1)
        val expectedSegs = if (scrollHasBar) 2 else 1

        // Verify uniform segment geometry on every row inside the scroll region
        for (r in scrollTopRow..scrollBottomRow) {
            val base = r * LayoutFrameCache.MAX_ROW_SEGS
            if (curFsSegCount[r] != expectedSegs || prevFsSegCount[r] != expectedSegs) return 0
            if (curFsSegX[base] != 0 || curFsSegW[base] != scrollContentW ||
                prevFsSegX[base] != 0 || prevFsSegW[base] != scrollContentW
            ) {
                return 0
            }
            if (scrollHasBar && (curFsSegX[base + 1] != scrollContentW || curFsSegW[base + 1] != 1 ||
                    prevFsSegX[base + 1] != scrollContentW || prevFsSegW[base + 1] != 1)
            ) {
                return 0
            }
        }

        fun segContentEquals(curRow: Int, prevRow: Int): Boolean {
            val a = curFsSegVal[curRow * LayoutFrameCache.MAX_ROW_SEGS] ?: EMPTY_FINALIZED_SEG
            val b = prevFsSegVal[prevRow * LayoutFrameCache.MAX_ROW_SEGS] ?: EMPTY_FINALIZED_SEG
            return a === b || a.cleanNoPad === b.cleanNoPad || a.cleanNoPad == b.cleanNoPad
        }

        // First verify whether scroll region actually changed; skip DECSTBM if identical
        var anyContentDiff = false
        for (r in scrollTopRow..scrollBottomRow) {
            if (!segContentEquals(r, r)) {
                anyContentDiff = true
                break
            }
        }
        if (!anyContentDiff) return 0

        val mid = (scrollTopRow + scrollBottomRow) ushr 1
        for (absD in 1..maxDelta) {
            // Check scroll-down (content moved UP by +absD: cur[r] == prev[r + absD])
            if (mid + absD <= scrollBottomRow && segContentEquals(mid, mid + absD)) {
                var allMatch = true
                for (r in scrollTopRow..(scrollBottomRow - absD)) {
                    if (!segContentEquals(r, r + absD)) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return absD
            }
            // Check scroll-up (content moved DOWN by -absD: cur[r] == prev[r - absD])
            if (mid - absD >= scrollTopRow && segContentEquals(mid, mid - absD)) {
                var allMatch = true
                for (r in (scrollTopRow + absD)..scrollBottomRow) {
                    if (!segContentEquals(r, r - absD)) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return -absD
            }
        }
        return 0
    }

    private fun emitDecstbmScrollDiff(
        sb: StringBuilder,
        height: Int,
        width: Int,
        top: Int,
        bottom: Int,
        contentW: Int,
        hasBar: Boolean,
        delta: Int,
        rowChangedFlags: BooleanArray,
    ) {
        // 1. Update any changed rows outside the scroll region first
        for (r in 0 until top) {
            if (rowChangedFlags[r]) emitSegmentOrFullRowDiff(sb, r, width)
        }
        for (r in (bottom + 1) until height) {
            if (rowChangedFlags[r]) emitSegmentOrFullRowDiff(sb, r, width)
        }

        // 2. Hardware VT100 scroll region shift (DECSTBM + LF/RI + reset margins)
        sb.append(SEGMENT_RESET)
        sb.append("\u001B[").append(top + 1).append(';').append(bottom + 1).append('r')
        if (delta > 0) {
            sb.append("\u001B[").append(bottom + 1).append(";1H")
            repeat(delta) { sb.append('\n') }
        } else {
            sb.append("\u001B[").append(top + 1).append(";1H")
            repeat(-delta) { sb.append("\u001BM") }
        }
        sb.append("\u001B[r")

        // 3. Paint ONLY the |delta| newly exposed rows
        val newStart = if (delta > 0) bottom - delta + 1 else top
        val newEnd = if (delta > 0) bottom else top - delta - 1
        for (r in newStart..newEnd) {
            sb.append("\u001B[").append(r + 1).append(";1H\u001B[2K")
            appendFullCurRow(sb, r)
        }

        // 4. Patch ONLY the few shifted scrollbar cells whose glyph changed after the hardware shift
        if (hasBar) {
            val shiftStart = if (delta > 0) top else top - delta
            val shiftEnd = if (delta > 0) bottom - delta else bottom
            val sbCol1Based = contentW + 1
            for (r in shiftStart..shiftEnd) {
                val curBar = curFsSegVal[r * LayoutFrameCache.MAX_ROW_SEGS + 1] ?: EMPTY_FINALIZED_SEG
                val shiftedOldBar = prevFsSegVal[(r + delta) * LayoutFrameCache.MAX_ROW_SEGS + 1] ?: EMPTY_FINALIZED_SEG
                if (curBar !== shiftedOldBar &&
                    curBar.cleanNoPad !== shiftedOldBar.cleanNoPad &&
                    curBar.cleanNoPad != shiftedOldBar.cleanNoPad
                ) {
                    sb.append("\u001B[").append(r + 1).append(';').append(sbCol1Based).append('H')
                    sb.append(curBar.cleanNoPad)
                    curBar.appendReset(sb)
                }
            }
        }
    }

    private fun handleTerminalInput(rawData: String) {
        beginInputBatch()
        try {
            withRenderLockInternal(flushOnOutermostExit = true) {
                var data = rawData
                val release = isKeyRelease(data)
                if (!release) {
                    val listeners = inputListenersSnapshot
                    for (i in listeners.indices) {
                        val res = listeners[i](data) ?: continue
                        if (res.consume) return@withRenderLockInternal
                        if (res.data != null) data = res.data
                    }

                    if (parseKey(data) == DEBUG_KEY_ID) {
                        onDebug?.invoke()
                        return@withRenderLockInternal
                    }
                }

                val target = focusedComponent
                if (target != null) {
                    if (release && !target.wantsKeyRelease) return@withRenderLockInternal
                    target.handleInput(data)
                    if (started) {
                        batchNeedsRender = true
                        batchInteractive = true
                    }
                }
            }
        } finally {
            endInputBatch()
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
        if (active.isEmpty()) {
            lastOverlayPlacements = emptyList()
            return baseLines
        }
        val result = baseLines.toMutableList()
        val viewportStart = if (mode == TuiMode.REGULAR) (result.size - termH).coerceAtLeast(0) else 0
        while (result.size < viewportStart + termH) result += ""
        val singleOverlay = active.size == 1 && mode == TuiMode.FULLSCREEN
        val placements = ArrayList<OverlayPlacement>(active.size)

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
            placements.add(
                OverlayPlacement(
                    component = entry.component,
                    rect = LayoutRect(x = col, y = row, width = overlayW, height = overlayH),
                    nonCapturing = entry.options.nonCapturing,
                ),
            )

            for (i in overlayLines.indices) {
                val y = viewportStart + row + i
                if (y !in result.indices) continue
                val ovLine = overlayLines[i]
                result[y] = if (singleOverlay) {
                    compositeTuiLineCached(y, result[y], ovLine, col, overlayW, termW)
                } else {
                    val resolvedOv = if (FAKE_CURSOR_START in ovLine) {
                        resolveFakeCursorsInLine(ovLine, showHardwareCursor)
                    } else {
                        ovLine
                    }
                    compositeTuiLine(result[y], resolvedOv, col, overlayW, termW)
                }
            }
        }
        lastOverlayPlacements = placements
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
        colorSupport: TerminalColorSupport,
    ): Pair<List<String>, CursorPos?> {
        if (lineFinWidth != width || lineFinColorSupport != colorSupport || lineFinHwCursor != showHardwareCursor) {
            lineFinWidth = width
            lineFinColorSupport = colorSupport
            lineFinHwCursor = showHardwareCursor
            for (k in 0 until SEG_FIN_CACHE_SIZE) {
                lineFinKey[k] = null
                lineFinVal[k] = null
            }
        }
        val prevClean = lastUnselectedFullscreenLines.ifEmpty { previousLines }
        val prevSrc = previousSourceLines
        val canReuse = previousFinalizedWidth == width &&
            previousColorSupport == colorSupport &&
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
            val markerIdx = raw.indexOf(CURSOR_MARKER)
            if (markerIdx < 0) {
                val slot = fastIdentitySlot(raw, width)
                if (lineFinKey[slot] === raw) {
                    lineFinVal[slot]?.let {
                        out += it
                        continue
                    }
                }
                var line = normalizeTerminalOutput(raw)
                if (colorSupport != TerminalColorSupport.TRUECOLOR) {
                    line = adaptAnsiColorsForSupport(line, colorSupport)
                }
                line = truncateToWidth(line, width, ellipsis = "")
                val finalized = line + SEGMENT_RESET
                lineFinKey[slot] = raw
                lineFinVal[slot] = finalized
                out += finalized
                continue
            }
            if (i >= scanStart) {
                val col = visibleWidth(raw.substring(0, markerIdx)).coerceIn(0, width - 1)
                found = CursorPos(row = i, col = col)
            }
            var line = raw.replace(CURSOR_MARKER, "")
            line = normalizeTerminalOutput(line)
            if (colorSupport != TerminalColorSupport.TRUECOLOR) {
                line = adaptAnsiColorsForSupport(line, colorSupport)
            }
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
        enqueueWriteLocked(sb.toString())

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
        val colorSupport = terminal.colorSupport
        val canReusePrefix = !force &&
            baseRegularLines.isNotEmpty() &&
            width == previousWidth &&
            height == previousHeight &&
            colorSupport == previousColorSupport &&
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
                    if (colorSupport != TerminalColorSupport.TRUECOLOR) {
                        line = adaptAnsiColorsForSupport(line, colorSupport)
                    }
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
            lastOverlayPlacements = emptyList()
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
            val placements = ArrayList<OverlayPlacement>(active.size)
            for (entry in active) {
                val margin = entry.options.margin.coerceAtLeast(0)
                val overlayW = resolveOverlayWidth(entry.options, width, margin)
                var overlayLines = entry.component.render(overlayW)
                val maxH = minOf(entry.options.maxHeight ?: (height - margin * 2), (height - margin * 2).coerceAtLeast(1)).coerceAtLeast(1)
                if (overlayLines.size > maxH) overlayLines = overlayLines.take(maxH)
                val col = computeOverlayCol(entry.options.anchor, width, overlayW, margin, entry.options.offsetX)
                val row = computeOverlayRow(entry.options.anchor, height, overlayLines.size, margin, entry.options.offsetY)
                placements.add(
                    OverlayPlacement(
                        component = entry.component,
                        rect = LayoutRect(x = col, y = row, width = overlayW, height = overlayLines.size),
                        nonCapturing = entry.options.nonCapturing,
                    ),
                )
                for (i in overlayLines.indices) {
                    val y = row + i
                    if (y !in viewportRows.indices) continue
                    viewportRows[y] = compositeTuiLine(viewportRows[y], overlayLines[i], col, overlayW, width)
                    touchedRow[y] = true
                }
            }
            lastOverlayPlacements = placements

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
                if (colorSupport != TerminalColorSupport.TRUECOLOR) {
                    line = adaptAnsiColorsForSupport(line, colorSupport)
                }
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
        previousColorSupport = colorSupport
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
                // Clear visible viewport and home cursor without ESC[3J so user's pre-existing
                // terminal scrollback history is preserved across resizes and Ctrl+O redraws.
                sb.append("\u001B[2J\u001B[H")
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
            enqueueWriteLocked(sb.toString())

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
            enqueueWriteLocked(sb.toString())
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
        enqueueWriteLocked(sb.toString())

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
        const val INTERACTIVE_FRAME_BUDGET_MS: Long = 8L
        const val STREAM_FRAME_BUDGET_MS: Long = 16L
        const val SEG_FIN_CACHE_SIZE: Int = 256
        const val SEG_FIN_CACHE_MASK: Int = SEG_FIN_CACHE_SIZE - 1
        val EMPTY_FINALIZED_SEG: FinalizedSeg = FinalizedSeg(
            raw = "",
            width = 0,
            colorSupport = TerminalColorSupport.TRUECOLOR,
            cleanNoPad = "",
            visWidth = 0,
            hasAnsi = false,
            hasOsc8 = false,
        )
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
