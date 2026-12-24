package dev.pi.tui.core

import dev.pi.tui.components.ScrollView
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.SEGMENT_RESET
import dev.pi.tui.util.compositeTuiLine
import dev.pi.tui.util.truncateToWidth
import kotlin.math.floor

public enum class StackAlign {
    STRETCH,
    START,
    CENTER,
    END,
}

public data class StackEntry(
    val component: Component,
    val basis: Int? = null, // null = auto
    val grow: Double = 0.0,
    val shrink: Double = 1.0,
    val minSize: Int = 0,
    val maxSize: Int = Int.MAX_VALUE,
    val visible: ((width: Int, height: Int) -> Boolean)? = null,
)

public enum class StackDirection {
    VERTICAL,
    HORIZONTAL,
}

public sealed interface LayoutNode {
    public data class Stack(
        val direction: StackDirection,
        val entries: List<StackEntry>,
        val gap: Int = 0,
        val align: StackAlign = StackAlign.STRETCH,
    ) : LayoutNode

    public data class Scroll(
        val child: Component,
        val scrollOffsetProvider: () -> Int,
        val onLayoutUpdate: (contentHeight: Int, viewportHeight: Int) -> Int,
        val scrollView: ScrollView? = null,
    ) : LayoutNode
}

public interface LayoutProvider : Component {
    public fun layoutNode(): LayoutNode
}

public data class LayoutRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

public data class LayoutFrame(
    val width: Int,
    val height: Int,
    val lines: List<String>,
)

/**
 * Flex size allocator for [VStack] and [HStack] (mirrors TS `allocateStackSizes`).
 */
public fun allocateStackSizes(
    entries: List<StackEntry>,
    intrinsicSizes: List<Int>,
    availableSize: Int,
    gap: Int = 0,
): IntArray {
    val n = entries.size
    if (n == 0) return IntArray(0)
    val totalGap = gap * (n - 1).coerceAtLeast(0)
    val budget = (availableSize - totalGap).coerceAtLeast(0)

    val sizes = DoubleArray(n) { i ->
        val e = entries[i]
        val base = e.basis ?: intrinsicSizes[i]
        base.coerceIn(e.minSize, e.maxSize).toDouble()
    }

    val used = sizes.sum()
    val initialDiff = budget - used
    var diff = initialDiff
    if (diff > 0.0) {
        val frozen = BooleanArray(n) { i ->
            entries[i].grow <= 0.0 || sizes[i] >= entries[i].maxSize.toDouble()
        }
        while (diff > 1e-6) {
            var totalGrow = 0.0
            for (i in 0 until n) {
                if (!frozen[i]) totalGrow += entries[i].grow.coerceAtLeast(0.0)
            }
            if (totalGrow <= 0.0) break
            var clampedAny = false
            var consumed = 0.0
            for (i in 0 until n) {
                if (frozen[i]) continue
                val g = entries[i].grow.coerceAtLeast(0.0)
                val share = diff * (g / totalGrow)
                val maxD = entries[i].maxSize.toDouble()
                val next = sizes[i] + share
                if (next >= maxD) {
                    consumed += (maxD - sizes[i]).coerceAtLeast(0.0)
                    sizes[i] = maxD
                    frozen[i] = true
                    clampedAny = true
                } else {
                    consumed += share
                    sizes[i] = next
                }
            }
            diff -= consumed
            if (!clampedAny) break
        }
    } else if (diff < 0.0) {
        var deficit = -diff
        val frozen = BooleanArray(n) { i ->
            entries[i].shrink <= 0.0 || sizes[i] <= entries[i].minSize.toDouble()
        }
        while (deficit > 1e-6) {
            var totalShrink = 0.0
            val weights = DoubleArray(n)
            for (i in 0 until n) {
                if (!frozen[i]) {
                    val w = entries[i].shrink.coerceAtLeast(0.0) * sizes[i]
                    weights[i] = w
                    totalShrink += w
                }
            }
            if (totalShrink <= 0.0) break
            var clampedAny = false
            var recovered = 0.0
            for (i in 0 until n) {
                if (frozen[i] || weights[i] <= 0.0) continue
                val share = deficit * (weights[i] / totalShrink)
                val minD = entries[i].minSize.toDouble()
                val next = sizes[i] - share
                if (next <= minD) {
                    recovered += (sizes[i] - minD).coerceAtLeast(0.0)
                    sizes[i] = minD
                    frozen[i] = true
                    clampedAny = true
                } else {
                    recovered += share
                    sizes[i] = next
                }
            }
            deficit -= recovered
            if (!clampedAny) break
        }
    }

    val out = IntArray(n) { i -> floor(sizes[i]).toInt().coerceAtLeast(0) }
    var remainder = budget - out.sum()
    if (remainder > 0) {
        val used = BooleanArray(n)
        while (remainder > 0) {
            var bestIdx = -1
            var bestFrac = -1.0
            for (i in 0 until n) {
                if (used[i] || out[i] >= entries[i].maxSize) continue
                val eligible = if (initialDiff > 0.0) {
                    entries[i].grow > 0.0
                } else if (initialDiff < 0.0) {
                    entries[i].shrink > 0.0 && (sizes[i] - out[i]) > 0.0
                } else {
                    entries[i].grow > 0.0
                }
                if (!eligible) continue
                val frac = sizes[i] - out[i]
                if (frac > bestFrac) {
                    bestFrac = frac
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            out[bestIdx]++
            used[bestIdx] = true
            remainder--
        }
    } else if (remainder < 0) {
        var excess = -remainder
        for (i in n - 1 downTo 0) {
            if (excess <= 0) break
            if (entries[i].shrink > 0.0 && out[i] > entries[i].minSize) {
                val cut = minOf(excess, out[i] - entries[i].minSize)
                out[i] -= cut
                excess -= cut
            }
        }
    }
    return out
}

/**
 * Per-row 2-pane HStack join cache for fullscreen [renderLayoutFrame]: when both left and right
 * panes return identical cached [String] references on a row, returns the exact previously joined
 * [String] reference with zero truncation, padding, or StringBuilder allocation.
 */
internal class LayoutFrameCache {
    private var cap: Int = 0
    private var prevLeftRaw: Array<String?> = emptyArray()
    private var prevRightRaw: Array<String?> = emptyArray()
    private var prevLeftW: IntArray = IntArray(0)
    private var prevRightW: IntArray = IntArray(0)
    private var prevGap: IntArray = IntArray(0)
    private var prevJoined: Array<String?> = emptyArray()

    private var pendingLeftRaw: Array<String?> = emptyArray()
    private var pendingLeftW: IntArray = IntArray(0)

    fun reset() {
        for (i in 0 until cap) {
            prevLeftRaw[i] = null
            prevRightRaw[i] = null
            prevJoined[i] = null
            pendingLeftRaw[i] = null
        }
    }

    fun prepare(rows: Int) {
        if (rows > cap) {
            cap = rows
            prevLeftRaw = arrayOfNulls(rows)
            prevRightRaw = arrayOfNulls(rows)
            prevLeftW = IntArray(rows)
            prevRightW = IntArray(rows)
            prevGap = IntArray(rows)
            prevJoined = arrayOfNulls(rows)
            pendingLeftRaw = arrayOfNulls(rows)
            pendingLeftW = IntArray(rows)
        } else {
            for (i in 0 until rows) {
                pendingLeftRaw[i] = null
                pendingLeftW[i] = 0
            }
        }
    }

    fun setPendingLeft(row: Int, raw: String, width: Int) {
        pendingLeftRaw[row] = raw
        pendingLeftW[row] = width
    }

    fun hasPendingLeft(row: Int): Boolean = pendingLeftRaw[row] != null

    fun flushPendingLeft(row: Int, canvas: MutableList<String>) {
        val raw = pendingLeftRaw[row] ?: return
        val w = pendingLeftW[row]
        pendingLeftRaw[row] = null
        pendingLeftW[row] = 0
        canvas[row] = if (raw.isEmpty()) " ".repeat(w) else truncateToWidth(raw, w, ellipsis = "", pad = true)
    }

    fun joinWithPendingLeft(
        row: Int,
        rightRaw: String,
        rightW: Int,
        gap: Int,
    ): String? {
        val leftRaw = pendingLeftRaw[row] ?: return null
        val leftW = pendingLeftW[row]
        pendingLeftRaw[row] = null
        pendingLeftW[row] = 0

        val cached = prevJoined[row]
        if (cached != null &&
            prevLeftRaw[row] === leftRaw &&
            prevRightRaw[row] === rightRaw &&
            prevLeftW[row] == leftW &&
            prevRightW[row] == rightW &&
            prevGap[row] == gap
        ) {
            return cached
        }
        val fittedLeft = if (leftRaw.isEmpty()) " ".repeat(leftW) else truncateToWidth(leftRaw, leftW, ellipsis = "", pad = true)
        val fittedRight = if (rightRaw.isEmpty()) " ".repeat(rightW) else truncateToWidth(rightRaw, rightW, ellipsis = "", pad = true)
        val sb = StringBuilder(fittedLeft.length + SEGMENT_RESET.length + gap + fittedRight.length)
        sb.append(fittedLeft)
        if (leftW > 0) sb.append(SEGMENT_RESET)
        repeat(gap) { sb.append(' ') }
        sb.append(fittedRight)
        val joined = sb.toString()
        prevLeftRaw[row] = leftRaw
        prevRightRaw[row] = rightRaw
        prevLeftW[row] = leftW
        prevRightW[row] = rightW
        prevGap[row] = gap
        prevJoined[row] = joined
        return joined
    }
}

/**
 * Renders a [Component] (or [LayoutProvider] tree) into a fixed `(width x height)` fullscreen frame.
 */
public fun renderLayoutFrame(
    root: Component,
    width: Int,
    height: Int,
): LayoutFrame = renderLayoutFrameCached(root, width, height, cache = null)

internal fun renderLayoutFrameCached(
    root: Component,
    width: Int,
    height: Int,
    cache: LayoutFrameCache?,
): LayoutFrame {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    cache?.prepare(safeH)
    val canvas = MutableList(safeH) { "" }
    val rowFilledWidth = IntArray(safeH)
    paintComponent(root, LayoutRect(0, 0, safeW, safeH), canvas, rowFilledWidth, safeW, cache = cache)
    if (cache != null) {
        for (r in 0 until safeH) {
            if (cache.hasPendingLeft(r)) cache.flushPendingLeft(r, canvas)
        }
    }
    return LayoutFrame(width = width, height = height, lines = canvas)
}

private class PreMeasured(
    val height: Int,
    val lines: List<String>? = null,
    val visibleEntries: List<StackEntry>? = null,
    val childMeasures: Array<PreMeasured?>? = null,
)

/**
 * Measures intrinsic height of a component inside a vertical stack while honoring child
 * `visible(width, height)` predicates and caching pre-rendered leaf lines so nested `VStack`
 * containers (e.g., editor + conditional footer dock) never double-render or reserve hidden rows.
 */
private fun measureVerticalIntrinsic(
    entry: StackEntry,
    width: Int,
    availableHeight: Int,
): PreMeasured {
    if (entry.basis != null) {
        return PreMeasured(height = entry.basis)
    }
    val comp = entry.component
    val node = (comp as? LayoutProvider)?.layoutNode()
    if (node == null) {
        if (comp is SizedComponent && entry.grow > 0.0) {
            return PreMeasured(height = entry.minSize)
        }
        val rendered = comp.render(width)
        return PreMeasured(height = rendered.size, lines = rendered)
    }
    return when (node) {
        is LayoutNode.Scroll -> {
            if (entry.grow > 0.0) {
                PreMeasured(height = entry.minSize)
            } else {
                val rendered = comp.render(width)
                PreMeasured(height = rendered.size, lines = rendered)
            }
        }
        is LayoutNode.Stack -> {
            if (node.direction == StackDirection.VERTICAL) {
                val visible = node.entries.filter { it.visible?.invoke(width, availableHeight) ?: true }
                if (visible.isEmpty()) {
                    PreMeasured(height = 0, visibleEntries = visible, childMeasures = emptyArray())
                } else {
                    val children = arrayOfNulls<PreMeasured>(visible.size)
                    var sum = node.gap * (visible.size - 1).coerceAtLeast(0)
                    for (i in visible.indices) {
                        val childM = measureVerticalIntrinsic(visible[i], width, availableHeight)
                        children[i] = childM
                        sum += childM.height.coerceIn(visible[i].minSize, visible[i].maxSize)
                    }
                    PreMeasured(height = sum, visibleEntries = visible, childMeasures = children)
                }
            } else {
                val rendered = comp.render(width)
                PreMeasured(height = rendered.size, lines = rendered)
            }
        }
    }
}

private fun paintComponent(
    component: Component,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    preMeasured: PreMeasured? = null,
    cache: LayoutFrameCache? = null,
) {
    if (rect.width <= 0 || rect.height <= 0) return
    val node = (component as? LayoutProvider)?.layoutNode()
    if (node == null) {
        val rendered = preMeasured?.lines
            ?: if (component is SizedComponent) component.render(rect.width, rect.height) else component.render(rect.width)
        // Auto-scroll leaf if CURSOR_MARKER lies below rect.height
        val cursorIdx = rendered.indexOfLast { CURSOR_MARKER in it }
        val offset = if (cursorIdx >= rect.height) (cursorIdx - rect.height + 1).coerceAtLeast(0) else 0
        paintLines(rendered, offset, rect, canvas, rowFilledWidth, totalWidth, cache)
        return
    }

    when (node) {
        is LayoutNode.Scroll -> {
            paintScrollNode(node, rect, canvas, rowFilledWidth, totalWidth, preMeasured?.lines, cache)
        }
        is LayoutNode.Stack -> {
            val visible = preMeasured?.visibleEntries
                ?: node.entries.filter { it.visible?.invoke(rect.width, rect.height) ?: true }
            if (visible.isEmpty()) return
            if (node.direction == StackDirection.VERTICAL) {
                val childMeasures = preMeasured?.childMeasures ?: Array(visible.size) { i ->
                    measureVerticalIntrinsic(visible[i], rect.width, rect.height)
                }
                val intrinsics = List(visible.size) { i -> childMeasures[i]?.height ?: 0 }
                val heights = allocateStackSizes(visible, intrinsics, rect.height, node.gap)
                var curY = rect.y
                for (i in visible.indices) {
                    val h = heights[i]
                    if (h > 0) {
                        paintComponent(
                            visible[i].component,
                            LayoutRect(rect.x, curY, rect.width, h),
                            canvas,
                            rowFilledWidth,
                            totalWidth,
                            preMeasured = childMeasures[i],
                            cache = cache,
                        )
                    }
                    curY += h + node.gap
                }
            } else {
                val intrinsics = visible.map { e -> e.basis ?: (rect.width / visible.size).coerceAtLeast(1) }
                val widths = allocateStackSizes(visible, intrinsics, rect.width, node.gap)
                var curX = rect.x
                for (i in visible.indices) {
                    val w = widths[i]
                    if (w > 0) {
                        paintComponent(
                            visible[i].component,
                            LayoutRect(curX, rect.y, w, rect.height),
                            canvas,
                            rowFilledWidth,
                            totalWidth,
                            cache = cache,
                        )
                    }
                    curX += w + node.gap
                }
            }
        }
    }
}

private fun Component.scrollRows(width: Int): List<String> =
    if (this is ScrollHistory) scrollLines(width) else render(width)

private fun paintScrollNode(
    node: LayoutNode.Scroll,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    preRenderedLines: List<String>?,
    cache: LayoutFrameCache? = null,
) {
    val sv = node.scrollView
    val canShowScrollbar = sv != null && sv.showScrollbar && rect.width >= 20 && preRenderedLines == null
    // Predict scrollbar presence from prior contentHeight (or ScrollHistory entryCount on cold frame 1)
    // so steady-state and cold large-history frames render in a single pass.
    val initialReserveBar = canShowScrollbar && predictMayOverflow(node, sv, rect.height)
    var contentW = if (initialReserveBar) rect.width - 1 else rect.width
    val savedPendingTop = sv?.currentPendingAbsoluteTop

    var result = computeScrollViewport(node, contentW, rect.height, preRenderedLines)
    if (canShowScrollbar && !initialReserveBar && result.contentHeight > rect.height) {
        // Content just transitioned past viewport height: restore pending target & re-slice at width - 1.
        sv.restorePendingAbsoluteTop(savedPendingTop)
        contentW = rect.width - 1
        result = computeScrollViewport(node, contentW, rect.height, preRenderedLines = null)
    } else if (canShowScrollbar && initialReserveBar && result.contentHeight <= rect.height) {
        // Content shrank back to fit viewport: restore pending target & reclaim full width cleanly.
        sv.restorePendingAbsoluteTop(savedPendingTop)
        contentW = rect.width
        result = computeScrollViewport(node, contentW, rect.height, preRenderedLines = null)
    }

    val drawBar = canShowScrollbar && result.contentHeight > rect.height && contentW < rect.width
    val contentRect = if (drawBar) rect.copy(width = contentW) else rect
    paintLines(result.lines, result.lineOffset, contentRect, canvas, rowFilledWidth, totalWidth, cache)

    if (drawBar) {
        paintScrollbar(
            sv = sv,
            contentHeight = result.contentHeight,
            scrollTop = result.scrollTop,
            rect = LayoutRect(rect.x + contentW, rect.y, 1, rect.height),
            canvas = canvas,
            rowFilledWidth = rowFilledWidth,
            totalWidth = totalWidth,
            cache = cache,
        )
    }
}

private fun predictMayOverflow(node: LayoutNode.Scroll, sv: ScrollView, viewportHeight: Int): Boolean {
    val prevContentH = sv.getContentHeight()
    if (prevContentH > 0) return prevContentH > viewportHeight
    val direct = node.child as? ScrollHistory
    if (direct != null) return direct.entryCount > viewportHeight
    if (node.child::class == Container::class) {
        for (child in (node.child as Container).children) {
            if (child is ScrollHistory && child.entryCount > viewportHeight) return true
        }
    }
    return false
}

private class ScrollViewportResult(
    val lines: List<String>,
    val lineOffset: Int,
    val contentHeight: Int,
    val scrollTop: Int,
)

private fun computeScrollViewport(
    node: LayoutNode.Scroll,
    contentWidth: Int,
    viewportHeight: Int,
    preRenderedLines: List<String>?,
): ScrollViewportResult {
    if (preRenderedLines != null) {
        val scrollTop = node.onLayoutUpdate(preRenderedLines.size, viewportHeight)
        return ScrollViewportResult(preRenderedLines, scrollTop, preRenderedLines.size, scrollTop)
    }

    // Fast O(viewport) lazy windowing when backed by ScrollHistory (directly or as the active child of a Container).
    val sv = node.scrollView
    val directHistory = node.child as? ScrollHistory
    if (directHistory != null && sv != null) {
        val lazy = tryLazyHistoryViewport(directHistory, sv, contentWidth, viewportHeight)
        if (lazy != null) return lazy
    }

    if (node.child::class == Container::class) {
        val root = node.child as Container
        if (sv != null) {
            val lazyContainer = tryLazyContainerHistoryViewport(root, sv, contentWidth, viewportHeight)
            if (lazyContainer != null) return lazyContainer
        }
        return computeScrollContainerExact(root, node.onLayoutUpdate, contentWidth, viewportHeight)
    }

    val contentLines = node.child.scrollRows(contentWidth)
    val scrollTop = node.onLayoutUpdate(contentLines.size, viewportHeight)
    return ScrollViewportResult(contentLines, scrollTop, contentLines.size, scrollTop)
}

private fun tryLazyHistoryViewport(
    history: ScrollHistory,
    sv: ScrollView,
    width: Int,
    viewportHeight: Int,
): ScrollViewportResult? {
    val slice = when (sv.anchorMode) {
        ScrollView.ScrollAnchorMode.END -> history.tailViewport(width, 0, viewportHeight)
        ScrollView.ScrollAnchorMode.FROM_BOTTOM -> history.tailViewport(width, sv.anchorLinesFromBottom, viewportHeight)
        ScrollView.ScrollAnchorMode.TOP -> history.headViewport(width, 0, viewportHeight)
        ScrollView.ScrollAnchorMode.ABSOLUTE -> {
            val targetTop = sv.currentPendingAbsoluteTop ?: sv.getScrollTop()
            history.headViewport(width, targetTop, viewportHeight)
        }
    }
    sv.applyWindowMetrics(slice.contentHeight, viewportHeight, slice.scrollTop, slice.linesFromBottom)
    return ScrollViewportResult(
        lines = slice.lines,
        lineOffset = 0,
        contentHeight = slice.contentHeight,
        scrollTop = slice.scrollTop,
    )
}

/**
 * Handles the common InteractiveMode layout `Container(welcomeBanner, scrollHistory)` without
 * forcing an O(N) full-history render when non-history siblings render empty.
 */
private fun tryLazyContainerHistoryViewport(
    root: Container,
    sv: ScrollView,
    width: Int,
    viewportHeight: Int,
): ScrollViewportResult? {
    var history: ScrollHistory? = null
    for (child in root.children) {
        if (child is ScrollHistory) {
            if (history != null) return null // multiple ScrollHistories -> fall back to exact container
            history = child
        } else if (child::class == Container::class) {
            return null
        } else {
            if (child.render(width).isNotEmpty()) return null
        }
    }
    val h = history ?: return null
    return tryLazyHistoryViewport(h, sv, width, viewportHeight)
}

/**
 * Viewport-only painting for plain [Container] trees inside a [LayoutNode.Scroll]:
 * avoids flattening 20,000+ historical lines into a fresh ArrayList every frame, instead
 * summing cached per-child heights and slicing only the rows intersecting `[scrollTop, scrollTop + viewportHeight)`.
 */
private fun computeScrollContainerExact(
    root: Container,
    onLayoutUpdate: (contentHeight: Int, viewportHeight: Int) -> Int,
    width: Int,
    viewportHeight: Int,
): ScrollViewportResult {
    val segments = ArrayList<List<String>>(32)
    var totalHeight = 0

    fun collectSegments(container: Container) {
        for (child in container.children) {
            if (child::class == Container::class) {
                collectSegments(child as Container)
            } else {
                val rendered = child.scrollRows(width)
                if (rendered.isNotEmpty()) {
                    segments += rendered
                    totalHeight += rendered.size
                }
            }
        }
    }

    collectSegments(root)
    val scrollTop = onLayoutUpdate(totalHeight, viewportHeight)
    val viewportEnd = scrollTop + viewportHeight
    val visibleSlice = ArrayList<String>(viewportHeight)
    var offset = 0

    for (seg in segments) {
        val segEnd = offset + seg.size
        if (segEnd > scrollTop && offset < viewportEnd) {
            val from = (scrollTop - offset).coerceAtLeast(0)
            val to = (viewportEnd - offset).coerceAtMost(seg.size)
            for (i in from until to) {
                visibleSlice += seg[i]
            }
        }
        offset = segEnd
        if (offset >= viewportEnd) break
    }

    return ScrollViewportResult(visibleSlice, 0, totalHeight, scrollTop)
}

private fun paintScrollbar(
    sv: ScrollView,
    contentHeight: Int,
    scrollTop: Int,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    cache: LayoutFrameCache? = null,
) {
    val vp = rect.height.coerceAtLeast(1)
    val total = contentHeight.coerceAtLeast(vp + 1)
    val thumbSize = ((vp.toLong() * vp) / total).toInt().coerceIn(1, vp)
    val maxScroll = (total - vp).coerceAtLeast(1)
    val maxThumbTop = (vp - thumbSize).coerceAtLeast(0)
    val thumbTop = ((scrollTop.toLong() * maxThumbTop + maxScroll / 2) / maxScroll).toInt().coerceIn(0, maxThumbTop)
    val thumbEnd = thumbTop + thumbSize

    val trackCell = sv.scrollbarTrackStyle("│")
    val thumbCell = sv.scrollbarThumbStyle("┃")
    val barLines = List(vp) { row -> if (row in thumbTop until thumbEnd) thumbCell else trackCell }
    paintLines(barLines, 0, rect, canvas, rowFilledWidth, totalWidth, cache)
}

private fun paintLines(
    lines: List<String>,
    lineOffset: Int,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    cache: LayoutFrameCache? = null,
) {
    val fullWidthRow = rect.x == 0 && rect.width == totalWidth
    for (row in 0 until rect.height) {
        val targetY = rect.y + row
        if (targetY !in canvas.indices) continue
        val srcIdx = lineOffset + row
        val line = if (srcIdx in lines.indices) lines[srcIdx] else ""
        if (fullWidthRow) {
            if (cache != null && cache.hasPendingLeft(targetY)) cache.flushPendingLeft(targetY, canvas)
            // Preserve exact String reference whenever line fits so TUI's `raw === prevSrc[i]` diff cache hits.
            // Fullscreen diff emits `\x1b[2K` before writing each changed row, so trailing space padding is unnecessary.
            canvas[targetY] = if (line.isEmpty()) "" else truncateToWidth(line, rect.width, ellipsis = "")
            rowFilledWidth[targetY] = totalWidth
        } else {
            val filled = rowFilledWidth[targetY]
            if (rect.x >= filled) {
                if (cache != null && filled == 0 && rect.x == 0) {
                    // Defer left-pane truncation/padding so a matching right-pane HStack row hits the ref cache!
                    cache.setPendingLeft(targetY, line, rect.width)
                    rowFilledWidth[targetY] = rect.width.coerceAtMost(totalWidth)
                } else if (cache != null && cache.hasPendingLeft(targetY)) {
                    val gap = rect.x - filled
                    val joined = cache.joinWithPendingLeft(targetY, line, rect.width, gap)
                    if (joined != null) {
                        canvas[targetY] = joined
                        rowFilledWidth[targetY] = (rect.x + rect.width).coerceAtMost(totalWidth)
                    }
                } else {
                    // Fast O(width) left-to-right pane append for non-overlapping HStack regions (avoids ANSI re-slicing).
                    val fitted = if (line.isEmpty()) " ".repeat(rect.width) else truncateToWidth(line, rect.width, ellipsis = "", pad = true)
                    if (filled == 0 && rect.x == 0) {
                        canvas[targetY] = fitted
                    } else {
                        val prev = canvas[targetY]
                        val gap = rect.x - filled
                        val sb = StringBuilder(prev.length + SEGMENT_RESET.length + gap + fitted.length)
                        sb.append(prev)
                        if (filled > 0) sb.append(SEGMENT_RESET)
                        repeat(gap) { sb.append(' ') }
                        sb.append(fitted)
                        canvas[targetY] = sb.toString()
                    }
                    rowFilledWidth[targetY] = (rect.x + rect.width).coerceAtMost(totalWidth)
                }
            } else {
                if (cache != null && cache.hasPendingLeft(targetY)) cache.flushPendingLeft(targetY, canvas)
                val fitted = if (line.isEmpty()) " ".repeat(rect.width) else truncateToWidth(line, rect.width, ellipsis = "", pad = true)
                canvas[targetY] = compositeTuiLine(canvas[targetY], fitted, rect.x, rect.width, totalWidth)
                rowFilledWidth[targetY] = maxOf(filled, (rect.x + rect.width).coerceAtMost(totalWidth))
            }
        }
    }
}
