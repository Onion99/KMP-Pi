package dev.pi.tui.core

import dev.pi.tui.input.Key
import dev.pi.tui.input.isKeyRelease
import dev.pi.tui.input.matchesKey
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.SEGMENT_RESET
import dev.pi.tui.util.compositeTuiLine
import dev.pi.tui.util.normalizeTerminalOutput
import dev.pi.tui.util.resolveFakeCursors
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    public val mode: TuiMode = TuiMode.REGULAR,
    public var showHardwareCursor: Boolean = false,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : Container() {
    private val tuiJob = SupervisorJob()
    private val renderScope = CoroutineScope(scope.coroutineContext + tuiJob)

    private var started = false
    private var focusedComponent: Component? = null
    private var layoutRoot: Component? = null
    private val inputListeners = mutableListOf<TuiInputListener>()

    private data class OverlayEntry(
        val component: Component,
        val options: OverlayOptions,
        val preFocus: Component?,
        var hidden: Boolean = false,
    )

    private val overlays = mutableListOf<OverlayEntry>()

    // Differential renderer state
    private var previousLines: List<String> = emptyList()
    private var previousWidth: Int = 0
    private var previousHeight: Int = 0
    private var hardwareCursorRow: Int = 0
    private var maxLinesRendered: Int = 0
    private var pendingRenderJob: Job? = null
    private var forceNextRender: Boolean = false

    public var onDebug: (() -> Unit)? = null

    public fun setLayoutRoot(root: Component?) {
        layoutRoot = root
        requestRender(force = true)
    }

    public fun getFocusedComponent(): Component? = focusedComponent

    public fun setFocus(component: Component?) {
        if (focusedComponent === component) return
        (focusedComponent as? Focusable)?.focused = false
        focusedComponent = component
        (focusedComponent as? Focusable)?.focused = true
    }

    public fun addInputListener(listener: TuiInputListener): () -> Unit {
        inputListeners += listener
        return { inputListeners.remove(listener) }
    }

    public fun hasOverlay(): Boolean = overlays.any { !it.hidden }

    public fun showOverlay(component: Component, options: OverlayOptions = OverlayOptions()): OverlayHandle {
        val entry = OverlayEntry(
            component = component,
            options = options,
            preFocus = focusedComponent,
        )
        overlays += entry
        if (!options.nonCapturing) {
            setFocus(component)
        }
        requestRender()
        return object : OverlayHandle {
            override fun hide() {
                if (overlays.remove(entry)) {
                    restoreFocusAfterOverlay(entry)
                    requestRender()
                }
            }

            override fun setHidden(hidden: Boolean) {
                if (entry.hidden == hidden) return
                entry.hidden = hidden
                if (hidden) restoreFocusAfterOverlay(entry)
                else if (!entry.options.nonCapturing) setFocus(entry.component)
                requestRender()
            }

            override fun isHidden(): Boolean = entry.hidden
        }
    }

    public fun hideOverlay() {
        val top = overlays.removeLastOrNull() ?: return
        restoreFocusAfterOverlay(top)
        requestRender()
    }

    private fun restoreFocusAfterOverlay(removed: OverlayEntry) {
        if (focusedComponent === removed.component) {
            val nextTop = overlays.lastOrNull { !it.hidden && !it.options.nonCapturing }
            setFocus(nextTop?.component ?: removed.preFocus)
        }
    }

    public fun start() {
        if (started) return
        started = true
        if (mode == TuiMode.FULLSCREEN) {
            terminal.write("\u001B[?1049h\u001B[?7l")
        }
        terminal.hideCursor()
        terminal.start(
            onInput = { handleTerminalInput(it) },
            onResize = {
                invalidate()
                renderNow(force = true)
            },
        )
        renderNow(force = true)
    }

    public fun stop() {
        if (!started) return
        started = false
        pendingRenderJob?.cancel()
        pendingRenderJob = null
        if (mode == TuiMode.FULLSCREEN) {
            terminal.write("\u001B[?7h\u001B[?1049l")
        } else if (previousLines.isNotEmpty()) {
            val targetBottom = previousLines.size - 1
            val delta = targetBottom - hardwareCursorRow
            if (delta > 0) terminal.moveBy(delta)
            terminal.write("\r\n")
        }
        terminal.showCursor()
        terminal.stop()
        tuiJob.cancel()
    }

    public fun requestRender(force: Boolean = false) {
        if (force) forceNextRender = true
        if (!started) return
        if (pendingRenderJob?.isActive == true) return
        pendingRenderJob = renderScope.launch {
            delay(16L)
            val f = forceNextRender
            forceNextRender = false
            if (started) renderNow(force = f)
        }
    }

    public fun renderNow(force: Boolean = false) {
        if (!started) return
        val width = terminal.columns.coerceAtLeast(10)
        val height = terminal.rows.coerceAtLeast(4)

        val rawLines: List<String> = if (mode == TuiMode.FULLSCREEN) {
            val root = layoutRoot ?: this
            renderLayoutFrame(root, width, height).lines
        } else {
            render(width)
        }

        val withCursors = resolveFakeCursors(rawLines, showHardwareCursor)
        val withOverlays = compositeOverlays(withCursors, width, height)
        val (cleanLines, cursorPos) = extractCursorPositionAndFinalize(withOverlays, width, height)

        (terminal as? VirtualTerminal)?.recordRenderedLines(cleanLines)

        if (mode == TuiMode.FULLSCREEN) {
            renderFullscreenDiff(cleanLines, width, height, cursorPos, force)
        } else {
            renderRegularDiff(cleanLines, width, height, cursorPos, force)
        }
    }

    private fun handleTerminalInput(rawData: String) {
        var data = rawData
        for (listener in inputListeners.toList()) {
            val res = listener(data) ?: continue
            if (res.consume) return
            if (res.data != null) data = res.data
        }

        if (matchesKey(data, Key.ctrlShift("d"))) {
            onDebug?.invoke()
            return
        }

        val target = focusedComponent
        if (target != null) {
            if (isKeyRelease(data) && !target.wantsKeyRelease) return
            target.handleInput(data)
            if (started) renderNow()
        }
    }

    private fun compositeOverlays(baseLines: List<String>, termW: Int, termH: Int): List<String> {
        val active = overlays.filter { !it.hidden }
        if (active.isEmpty()) return baseLines
        val result = baseLines.toMutableList()
        while (result.size < termH) result += ""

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
                val y = row + i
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
        val out = ArrayList<String>(lines.size)
        for (i in lines.indices) {
            var line = lines[i]
            if (i >= scanStart && CURSOR_MARKER in line) {
                val idx = line.indexOf(CURSOR_MARKER)
                val col = visibleWidth(line.substring(0, idx)).coerceIn(0, width - 1)
                found = CursorPos(row = i, col = col)
            }
            if (CURSOR_MARKER in line) {
                line = line.replace(CURSOR_MARKER, "")
            }
            line = normalizeTerminalOutput(line)
            if (visibleWidth(line) > width) {
                line = truncateToWidth(line, width, ellipsis = "")
            }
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

    private fun renderRegularDiff(
        newLines: List<String>,
        width: Int,
        height: Int,
        cursorPos: CursorPos?,
        force: Boolean,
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

        // Compute changed range [firstChanged..lastChanged]
        val maxLen = maxOf(previousLines.size, newLines.size)
        var firstChanged = -1
        var lastChanged = -1
        for (i in 0 until maxLen) {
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
            renderRegularDiff(newLines, width, height, cursorPos, force = true)
            return
        }

        val sb = StringBuilder()
        sb.append("\u001B[?2026h")
        var curRow = hardwareCursorRow
        val moveDelta = firstChanged - curRow
        if (moveDelta > 0) sb.append("\u001B[${moveDelta}B")
        else if (moveDelta < 0) sb.append("\u001B[${-moveDelta}A")
        curRow = firstChanged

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
            val extra = previousLines.size - newLines.size
            for (k in 0 until extra) {
                sb.append("\r\n\u001B[2K")
                curRow++
            }
            sb.append("\u001B[${extra}A")
            curRow -= extra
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
}
