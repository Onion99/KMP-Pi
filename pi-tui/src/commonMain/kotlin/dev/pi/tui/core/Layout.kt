package dev.pi.tui.core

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
    val diff = budget - used
    if (diff > 0.0) {
        val totalGrow = entries.sumOf { it.grow.coerceAtLeast(0.0) }
        if (totalGrow > 0.0) {
            for (i in 0 until n) {
                val g = entries[i].grow.coerceAtLeast(0.0)
                if (g > 0.0) {
                    val next = sizes[i] + diff * (g / totalGrow)
                    sizes[i] = next.coerceIn(entries[i].minSize.toDouble(), entries[i].maxSize.toDouble())
                }
            }
        }
    } else if (diff < 0.0) {
        val deficit = -diff
        val weightedShrink = DoubleArray(n) { i -> entries[i].shrink.coerceAtLeast(0.0) * sizes[i] }
        val totalShrink = weightedShrink.sum()
        if (totalShrink > 0.0) {
            for (i in 0 until n) {
                if (weightedShrink[i] > 0.0) {
                    val next = sizes[i] - deficit * (weightedShrink[i] / totalShrink)
                    sizes[i] = next.coerceIn(entries[i].minSize.toDouble(), entries[i].maxSize.toDouble())
                }
            }
        }
    }

    val out = IntArray(n) { i -> floor(sizes[i]).toInt().coerceAtLeast(0) }
    var remainder = budget - out.sum()
    var idx = 0
    while (remainder > 0 && idx < n) {
        if (entries[idx].grow > 0.0 && out[idx] < entries[idx].maxSize) {
            out[idx]++
            remainder--
        }
        idx++
    }
    return out
}

/**
 * Renders a [Component] (or [LayoutProvider] tree) into a fixed `(width x height)` fullscreen frame.
 */
public fun renderLayoutFrame(
    root: Component,
    width: Int,
    height: Int,
): LayoutFrame {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    val canvas = MutableList(safeH) { "" }
    val rowFilledWidth = IntArray(safeH)
    paintComponent(root, LayoutRect(0, 0, safeW, safeH), canvas, rowFilledWidth, safeW)
    return LayoutFrame(width = width, height = height, lines = canvas)
}

private fun paintComponent(
    component: Component,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    preRenderedLines: List<String>? = null,
) {
    if (rect.width <= 0 || rect.height <= 0) return
    val node = (component as? LayoutProvider)?.layoutNode()
    if (node == null) {
        val rendered = preRenderedLines
            ?: if (component is SizedComponent) component.render(rect.width, rect.height) else component.render(rect.width)
        // Auto-scroll leaf if CURSOR_MARKER lies below rect.height
        val cursorIdx = rendered.indexOfLast { CURSOR_MARKER in it }
        val offset = if (cursorIdx >= rect.height) (cursorIdx - rect.height + 1).coerceAtLeast(0) else 0
        paintLines(rendered, offset, rect, canvas, rowFilledWidth, totalWidth)
        return
    }

    when (node) {
        is LayoutNode.Scroll -> {
            if (preRenderedLines == null && node.child::class == Container::class) {
                paintScrollContainer(node.child as Container, node.onLayoutUpdate, rect, canvas, rowFilledWidth, totalWidth)
            } else {
                val contentLines = preRenderedLines ?: node.child.scrollRows(rect.width)
                val scrollTop = node.onLayoutUpdate(contentLines.size, rect.height)
                paintLines(contentLines, scrollTop, rect, canvas, rowFilledWidth, totalWidth)
            }
        }
        is LayoutNode.Stack -> {
            val visible = node.entries.filter { it.visible?.invoke(rect.width, rect.height) ?: true }
            if (visible.isEmpty()) return
            if (node.direction == StackDirection.VERTICAL) {
                val preRendered = arrayOfNulls<List<String>>(visible.size)
                val intrinsics = List(visible.size) { i ->
                    val e = visible[i]
                    if (e.basis != null) {
                        e.basis
                    } else if (e.grow > 0.0 && e.component is LayoutProvider && e.component.layoutNode() is LayoutNode.Scroll) {
                        // Flexible scroll viewport fills remaining space; avoid flattening 10k+ history lines just to measure intrinsic size.
                        e.minSize
                    } else {
                        val rendered = e.component.render(rect.width)
                        preRendered[i] = rendered
                        rendered.size
                    }
                }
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
                            preRenderedLines = preRendered[i],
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

/**
 * Viewport-only painting for plain [Container] trees inside a [LayoutNode.Scroll]:
 * avoids flattening 20,000+ historical lines into a fresh ArrayList every frame, instead
 * summing cached per-child heights and slicing only the rows intersecting `[scrollTop, scrollTop + rect.height)`.
 */
private fun paintScrollContainer(
    root: Container,
    onLayoutUpdate: (contentHeight: Int, viewportHeight: Int) -> Int,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
) {
    val segments = ArrayList<List<String>>(32)
    var totalHeight = 0

    fun collectSegments(container: Container) {
        for (child in container.children) {
            if (child::class == Container::class) {
                collectSegments(child as Container)
            } else {
                val rendered = child.scrollRows(rect.width)
                if (rendered.isNotEmpty()) {
                    segments += rendered
                    totalHeight += rendered.size
                }
            }
        }
    }

    collectSegments(root)
    val scrollTop = onLayoutUpdate(totalHeight, rect.height)
    val viewportEnd = scrollTop + rect.height
    val visibleSlice = ArrayList<String>(rect.height)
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

    paintLines(visibleSlice, 0, rect, canvas, rowFilledWidth, totalWidth)
}

private fun paintLines(
    lines: List<String>,
    lineOffset: Int,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
) {
    val fullWidthRow = rect.x == 0 && rect.width == totalWidth
    for (row in 0 until rect.height) {
        val targetY = rect.y + row
        if (targetY !in canvas.indices) continue
        val srcIdx = lineOffset + row
        val line = if (srcIdx in lines.indices) lines[srcIdx] else ""
        if (fullWidthRow) {
            // Preserve exact String reference whenever line fits so TUI's `raw === prevSrc[i]` diff cache hits.
            // Fullscreen diff emits `\x1b[2K` before writing each changed row, so trailing space padding is unnecessary.
            canvas[targetY] = if (line.isEmpty()) "" else truncateToWidth(line, rect.width, ellipsis = "")
            rowFilledWidth[targetY] = totalWidth
        } else {
            val filled = rowFilledWidth[targetY]
            if (rect.x >= filled) {
                // Fast O(width) left-to-right pane append for non-overlapping HStack regions (avoids ANSI re-slicing).
                val fitted = truncateToWidth(line, rect.width, ellipsis = "", pad = true)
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
            } else {
                val fitted = truncateToWidth(line, rect.width, ellipsis = "", pad = true)
                canvas[targetY] = compositeTuiLine(canvas[targetY], fitted, rect.x, rect.width, totalWidth)
                rowFilledWidth[targetY] = maxOf(filled, (rect.x + rect.width).coerceAtMost(totalWidth))
            }
        }
    }
}
