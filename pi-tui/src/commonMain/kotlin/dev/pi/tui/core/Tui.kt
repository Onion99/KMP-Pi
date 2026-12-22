package dev.pi.tui.core

import dev.pi.tui.input.isKeyRelease
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.FAKE_CURSOR_START
import dev.pi.tui.util.SEGMENT_RESET
import dev.pi.tui.util.compositeTuiLine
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
    val maxHeight: Int? = null,
    val anchor: OverlayAnchor = OverlayAnchor.CENTER,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val margin: Int = 1,
    val nonCapturing: Boolean = false,
)

public interface OverlayHandle {
    public fun hide()
    public fun setHidden(hidden: Boolean)
    public fun isHidden(): Boolean
}

public data class InputListenerResult(
    val consume: Boolean = false,
    val data: String? = null,
)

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

    @Volatile
    private var started = false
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
    private var previousSourceLines: List<String> = emptyList()
    private var previousChildSegments: List<List<String>> = emptyList()
    private var previousSegmentHasMarker: BooleanArray = BooleanArray(0)
    private var previousShowHardwareCursor: Boolean = false
    private var previousFinalizedWidth: Int = -1
    private var previousWidth: Int = 0
    private var previousHeight: Int = 0
    private var hardwareCursorRow: Int = 0
    private var maxLinesRendered: Int = 0
    private var pendingRenderJob: Job? = null
    private var forceNextRender: Boolean = false
    private var dirtyDuringRender: Boolean = false
    private var isRendering: Boolean = false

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
        }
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
                    terminal.write("\u001B[?7h\u001B[?1049l")
                } else if (mode == TuiMode.REGULAR && nextMode == TuiMode.FULLSCREEN) {
                    terminal.write("\u001B[?1049h\u001B[?7l")
                }
            }
            mode = nextMode
            previousLines = emptyList()
            previousRegularLines.clear()
            previousSourceLines = emptyList()
            previousChildSegments = emptyList()
            previousSegmentHasMarker = BooleanArray(0)
            previousFinalizedWidth = -1
            previousWidth = 0
            previousHeight = 0
            hardwareCursorRow = 0
            maxLinesRendered = 0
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

    public fun showOverlay(component: Component, options: OverlayOptions = OverlayOptions()): OverlayHandle {
        val entry = renderLock.withLock {
            val e = OverlayEntry(
                component = component,
                options = options,
                preFocus = focusedComponent,
            )
            overlays += e
            if (!options.nonCapturing) {
                setFocus(component)
            }
            e
        }
        requestRender()
        return object : OverlayHandle {
            override fun hide() {
                val removed = renderLock.withLock {
                    if (overlays.remove(entry)) {
                        restoreFocusAfterOverlay(entry)
                        true
                    } else {
                        false
                    }
                }
                if (removed) requestRender()
            }

            override fun setHidden(hidden: Boolean) {
                val changed = renderLock.withLock {
                    if (entry.hidden == hidden) return@withLock false
                    entry.hidden = hidden
                    if (hidden) restoreFocusAfterOverlay(entry)
                    else if (!entry.options.nonCapturing) setFocus(entry.component)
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
            if (started) return@withLock false
            if (!tuiJob.isActive) {
                tuiJob = SupervisorJob(parentScope.coroutineContext[Job])
                renderScope = CoroutineScope(parentScope.coroutineContext + tuiJob)
            }
            started = true
            true
        }
        if (!shouldStart) return
        if (mode == TuiMode.FULLSCREEN) {
            terminal.write("\u001B[?1049h\u001B[?7l")
        }
        terminal.hideCursor()
        terminal.start(
            onInput = { handleTerminalInput(it) },
            onResize = {
                renderLock.withLock {
                    renderNow(force = true)
                }
            },
        )
        renderNow(force = true)
    }

    public fun stop() {
        renderLock.withLock {
            if (!started) return@withLock
            started = false
            pendingRenderJob?.cancel()
            pendingRenderJob = null
            dirtyDuringRender = false
            forceNextRender = false
            if (mode == TuiMode.FULLSCREEN) {
                terminal.write("\u001B[?7h\u001B[?1049l")
            } else if (previousLines.isNotEmpty()) {
                val targetBottom = previousLines.size - 1
                val delta = targetBottom - hardwareCursorRow
                if (delta > 0) terminal.moveBy(delta)
                terminal.write("\r\n")
            }
            previousLines = emptyList()
            previousRegularLines.clear()
            previousSourceLines = emptyList()
            previousChildSegments = emptyList()
            previousSegmentHasMarker = BooleanArray(0)
            previousFinalizedWidth = -1
            previousWidth = 0
            previousHeight = 0
            hardwareCursorRow = 0
            maxLinesRendered = 0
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
            val effectiveForce = force || forceNextRender
            forceNextRender = false
            isRendering = true
            try {
                val width = terminal.columns.coerceAtLeast(10)
                val height = terminal.rows.coerceAtLeast(4)
                val hasActiveOverlay = overlays.any { !it.hidden }

                if (mode == TuiMode.REGULAR && !hasActiveOverlay) {
                    renderRegularDirect(width, height, effectiveForce)
                } else {
                    previousChildSegments = emptyList()
                    previousSegmentHasMarker = BooleanArray(0)
                    val rawLines: List<String> = if (mode == TuiMode.FULLSCREEN) {
                        val root = layoutRoot ?: this
                        renderLayoutFrame(root, width, height).lines
                    } else {
                        render(width)
                    }

                    // Composite overlays BEFORE resolving fake cursors so focused overlay editors/inputs
                    // convert FAKE_CURSOR_START/END into reverse-video instead of leaking raw APC markers.
                    val withOverlays = compositeOverlays(rawLines, width, height)
                    val withCursors = resolveFakeCursors(withOverlays, showHardwareCursor)
                    val (cleanLines, cursorPos) = extractCursorPositionAndFinalize(withCursors, width, height)

                    (terminal as? VirtualTerminal)?.recordRenderedLines(cleanLines)

                    if (mode == TuiMode.FULLSCREEN) {
                        renderFullscreenDiff(cleanLines, width, height, cursorPos, effectiveForce)
                    } else {
                        renderRegularDiff(cleanLines, width, height, cursorPos, effectiveForce, startCheckIdx = 0)
                        previousRegularLines = ArrayList(cleanLines)
                        previousLines = previousRegularLines
                    }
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

            val target = focusedComponent
            if (target != null) {
                if (isKeyRelease(data) && !target.wantsKeyRelease) return@withLock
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

    private fun compositeOverlays(baseLines: List<String>, termW: Int, termH: Int): List<String> {
        val active = overlays.filter { !it.hidden }
        if (active.isEmpty()) return baseLines
        val result = baseLines.toMutableList()
        val viewportStart = if (mode == TuiMode.REGULAR) (result.size - termH).coerceAtLeast(0) else 0
        while (result.size < viewportStart + termH) result += ""

        for (entry in active) {
            val margin = entry.options.margin.coerceAtLeast(0)
            val maxW = (termW - margin * 2).coerceAtLeast(4)
            val overlayW = when {
                entry.options.width != null -> entry.options.width.coerceIn(4, maxW)
                entry.options.widthPercent != null -> ((termW * entry.options.widthPercent) / 100).coerceIn(4, maxW)
                else -> (termW * 3 / 4).coerceIn(4, maxW)
            }
            var overlayLines = entry.component.render(overlayW)
            val maxH = (entry.options.maxHeight ?: (termH - margin * 2)).coerceAtLeast(1)
            if (overlayLines.size > maxH) {
                overlayLines = overlayLines.take(maxH)
            }
            val overlayH = overlayLines.size
            val col = computeOverlayCol(entry.options.anchor, termW, overlayW, margin, entry.options.offsetX)
            val row = computeOverlayRow(entry.options.anchor, termH, overlayH, margin, entry.options.offsetY)

            for (i in overlayLines.indices) {
                val y = viewportStart + row + i
                if (y !in result.indices) continue
                result[y] = compositeTuiLine(result[y], overlayLines[i], col, overlayW, termW)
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

    private fun extractCursorPositionAndFinalize(
        lines: List<String>,
        width: Int,
        height: Int,
    ): Pair<List<String>, CursorPos?> {
        var found: CursorPos? = null
        val scanStart = (lines.size - height).coerceAtLeast(0)
        val canReuse = previousFinalizedWidth == width &&
            previousSourceLines.isNotEmpty() &&
            previousLines.size == previousSourceLines.size
        val prevSrc = previousSourceLines
        val prevClean = previousLines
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

        val sb = StringBuilder()
        sb.append("\u001B[?2026h") // begin synchronized update
        if (fullRedraw) {
            sb.append("\u001B[2J\u001B[H")
        }
        for (row in 0 until height) {
            val next = newLines.getOrElse(row) { "" }
            val prev = previousLines.getOrNull(row)
            if (fullRedraw || next != prev) {
                sb.append("\u001B[${row + 1};1H\u001B[2K").append(next)
            }
        }
        if (cursorPos != null && showHardwareCursor) {
            val r = cursorPos.row.coerceIn(0, height - 1)
            sb.append("\u001B[${r + 1};${cursorPos.col + 1}H\u001B[?25h")
        } else {
            sb.append("\u001B[?25l")
        }
        sb.append("\u001B[?2026l") // end synchronized update
        terminal.write(sb.toString())

        previousLines = newLines
        previousWidth = width
        previousHeight = height
        hardwareCursorRow = cursorPos?.row ?: 0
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
     * O(segments + changedTail) fast path for [TuiMode.REGULAR] when no overlay is open:
     * skips finalizing, cursor-scanning, copying, and diffing all leading historical child segments
     * whose cached `List<String>` reference is unchanged and marker-free.
     */
    private fun renderRegularDirect(width: Int, height: Int, force: Boolean) {
        val segments = ArrayList<List<String>>(32)
        collectRegularLeafSegments(this, width, segments)

        val canReusePrefix = !force &&
            previousRegularLines.isNotEmpty() &&
            width == previousWidth &&
            height == previousHeight &&
            showHardwareCursor == previousShowHardwareCursor &&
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
            if (unchangedLines > previousRegularLines.size) {
                firstChangedSeg = 0
                unchangedLines = 0
            } else if (firstChangedSeg < maxShared && !previousSegmentHasMarker[firstChangedSeg]) {
                // Even inside a streaming segment (e.g., long Markdown/AssistantMessageComponent whose
                // outer list changed), skip finalizing/diffing all leading lines with identical String refs.
                val curSeg = segments[firstChangedSeg]
                val prevSeg = previousChildSegments[firstChangedSeg]
                val maxCommon = minOf(curSeg.size, prevSeg.size, previousRegularLines.size - unchangedLines)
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
        val totalLines = unchangedLines + tailLinesCount
        val scanStart = (totalLines - height).coerceAtLeast(0)

        val nextMarkers = BooleanArray(segments.size)
        for (k in 0 until firstChangedSeg) {
            nextMarkers[k] = previousSegmentHasMarker[k]
        }

        val finalizedTail = ArrayList<String>(tailLinesCount.coerceAtLeast(0))
        var foundCursor: CursorPos? = null
        var globalRow = unchangedLines
        for (k in firstChangedSeg until segments.size) {
            val seg = segments[k]
            val startIdx = if (k == firstChangedSeg) segLineStartOffset else 0
            var segHasMarker = false
            for (idx in startIdx until seg.size) {
                var line = seg[idx]
                if (FAKE_CURSOR_START in line) {
                    segHasMarker = true
                    line = resolveFakeCursorsInLine(line, showHardwareCursor)
                }
                val markerIdx = line.indexOf(CURSOR_MARKER)
                if (markerIdx >= 0) {
                    segHasMarker = true
                    if (globalRow >= scanStart) {
                        val col = visibleWidth(line.substring(0, markerIdx)).coerceIn(0, width - 1)
                        foundCursor = CursorPos(row = globalRow, col = col)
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

        // Compose view over unchanged prefix + newly finalized tail without allocating a full O(L) copy
        val newLinesView: List<String> = if (unchangedLines == 0) {
            finalizedTail
        } else {
            PrefixPlusTailList(previousRegularLines, unchangedLines, finalizedTail)
        }

        (terminal as? VirtualTerminal)?.recordRenderedLines(
            if (unchangedLines == 0) finalizedTail.toList() else ArrayList<String>(totalLines).apply {
                for (i in 0 until unchangedLines) add(previousRegularLines[i])
                addAll(finalizedTail)
            },
        )

        renderRegularDiff(newLinesView, width, height, foundCursor, force, startCheckIdx = unchangedLines)

        // Commit finalized tail into previousRegularLines in place (O(tail) instead of O(L))
        if (unchangedLines == 0) {
            previousRegularLines = finalizedTail
        } else {
            val prevSize = previousRegularLines.size
            val overlap = minOf(prevSize - unchangedLines, finalizedTail.size)
            for (i in 0 until overlap) {
                previousRegularLines[unchangedLines + i] = finalizedTail[i]
            }
            if (finalizedTail.size > overlap) {
                for (i in overlap until finalizedTail.size) {
                    previousRegularLines.add(finalizedTail[i])
                }
            } else if (prevSize > totalLines) {
                previousRegularLines.subList(totalLines, prevSize).clear()
            }
        }
        previousLines = previousRegularLines
        previousChildSegments = segments
        previousSegmentHasMarker = nextMarkers
        previousShowHardwareCursor = showHardwareCursor
        previousSourceLines = emptyList()
        previousFinalizedWidth = width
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
        if (firstChanged < 0) {
            // Content identical; only reposition hardware cursor if needed
            if (cursorPos != null && showHardwareCursor) {
                val sb = StringBuilder()
                appendHardwareCursorRegular(sb, cursorPos, hardwareCursorRow)
                terminal.write(sb.toString())
            }
            return
        }

        // If changed row scrolled above current viewport, trigger clean full redraw
        val viewportTop = (previousLines.size - height).coerceAtLeast(0)
        if (firstChanged < viewportTop) {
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
        maxLinesRendered = maxOf(maxLinesRendered, newLines.size)
    }

    private fun appendHardwareCursorRegular(sb: StringBuilder, cursorPos: CursorPos?, curRow: Int) {
        if (cursorPos != null && showHardwareCursor) {
            val delta = cursorPos.row - curRow
            if (delta > 0) sb.append("\u001B[${delta}B")
            else if (delta < 0) sb.append("\u001B[${-delta}A")
            sb.append("\u001B[${cursorPos.col + 1}G\u001B[?25h")
            hardwareCursorRow = cursorPos.row
        } else {
            sb.append("\u001B[?25l")
        }
    }

    private companion object {
        const val DEBUG_KEY_ID = "ctrl+shift+d"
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
