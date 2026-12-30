package dev.pik.tui.core

import dev.pik.tui.components.ScrollView
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.SEGMENT_RESET
import dev.pik.tui.util.compositeTuiLine
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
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
) {
    public fun contains(col: Int, row: Int): Boolean =
        col in x until (x + width) && row in y until (y + height)
}

public data class ComponentPlacement(
    val rect: LayoutRect,
    val lineOffset: Int = 0,
)

public data class ScrollHitRegion(
    val scrollView: ScrollView,
    val contentRect: LayoutRect,
    val scrollbarRect: LayoutRect?,
)

internal class LeafHitRegion(
    val component: Component,
    val rect: LayoutRect,
    val lineOffset: Int,
)

internal class LayoutHitRegions {
    val scrollRegions: MutableList<ScrollHitRegion> = ArrayList(2)
    val leafRegions: MutableList<LeafHitRegion> = ArrayList(8)

    fun clear() {
        scrollRegions.clear()
        leafRegions.clear()
    }
}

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
 * Double-buffered multi-segment per-row layout cache for fullscreen [renderLayoutFrameCached].
 * Supports up to [MAX_ROW_SEGS] horizontal segments per row (e.g. conversation content + 1-col
 * scrollbar + right-hand Inspector rail) with:
 * - O(k) full-row reference reuse when every segment on a row is `===` unchanged (typing / modals).
 * - 256-slot O(1) identity-keyed segment truncation cache so scrolled rows reuse prior `truncateToWidth` work.
 * - Intact previous-vs-current frame segment tables enabling `DECSTBM` hardware scroll & split-pane
 *   region-local VT diffing without `\x1b[2K` erasing unchanged panes.
 */
internal class LayoutFrameCache {
    companion object {
        const val MAX_ROW_SEGS: Int = 4
        private const val FIT_CACHE_SIZE: Int = 256
        private const val FIT_CACHE_MASK: Int = FIT_CACHE_SIZE - 1
    }

    var rowCap: Int = 0
        private set
    var frameRows: Int = 0
        private set
    var frameWidth: Int = 0
        private set
    var hasPrevFrame: Boolean = false
        private set
    var prevFrameWidth: Int = 0
        private set
    var prevFrameRows: Int = 0
        private set

    // Current frame per-row horizontal segments
    var curSegCount: IntArray = IntArray(0)
        private set
    var curRowComplex: BooleanArray = BooleanArray(0)
        private set
    var curSegRaw: Array<String?> = emptyArray()
        private set
    var curSegX: IntArray = IntArray(0)
        private set
    var curSegW: IntArray = IntArray(0)
        private set
    var curJoined: Array<String?> = emptyArray()
        private set

    // Previous frame per-row horizontal segments (preserved intact during current frame diff)
    var prevSegCount: IntArray = IntArray(0)
        private set
    var prevRowComplex: BooleanArray = BooleanArray(0)
        private set
    var prevSegRaw: Array<String?> = emptyArray()
        private set
    var prevSegX: IntArray = IntArray(0)
        private set
    var prevSegW: IntArray = IntArray(0)
        private set
    var prevJoined: Array<String?> = emptyArray()
        private set

    // Interned scrollbar glyphs so unchanged scrollbar cells keep `===` reference stability
    private var internedTrackCell: String? = null
    private var internedThumbCell: String? = null

    // 256-slot O(1) identity cache for `truncateToWidth(raw, w, ellipsis = "", pad = pad)`
    private val fitKey: Array<String?> = arrayOfNulls(FIT_CACHE_SIZE)
    private val fitW: IntArray = IntArray(FIT_CACHE_SIZE)
    private val fitPad: BooleanArray = BooleanArray(FIT_CACHE_SIZE)
    private val fitVal: Array<String?> = arrayOfNulls(FIT_CACHE_SIZE)

    private val joinSb: StringBuilder = StringBuilder(512)
    private val spacesCache: Array<String?> = arrayOfNulls(257)
    internal var scratchFilledWidth: IntArray = IntArray(0)
        private set
    internal val scratchCanvas: ArrayList<String> = ArrayList(64)

    fun reset() {
        hasPrevFrame = false
        prevFrameWidth = 0
        prevFrameRows = 0
        frameWidth = 0
        frameRows = 0
        for (i in 0 until rowCap) {
            curSegCount[i] = 0
            prevSegCount[i] = 0
            curRowComplex[i] = false
            prevRowComplex[i] = false
            curJoined[i] = null
            prevJoined[i] = null
            val base = i * MAX_ROW_SEGS
            for (s in 0 until MAX_ROW_SEGS) {
                curSegRaw[base + s] = null
                prevSegRaw[base + s] = null
            }
        }
        for (i in 0 until FIT_CACHE_SIZE) {
            fitKey[i] = null
            fitVal[i] = null
        }
        internedTrackCell = null
        internedThumbCell = null
    }

    fun prepare(rows: Int, width: Int) {
        if (rows > rowCap) {
            rowCap = rows
            curSegCount = IntArray(rows)
            curRowComplex = BooleanArray(rows)
            curSegRaw = arrayOfNulls(rows * MAX_ROW_SEGS)
            curSegX = IntArray(rows * MAX_ROW_SEGS)
            curSegW = IntArray(rows * MAX_ROW_SEGS)
            curJoined = arrayOfNulls(rows)

            prevSegCount = IntArray(rows)
            prevRowComplex = BooleanArray(rows)
            prevSegRaw = arrayOfNulls(rows * MAX_ROW_SEGS)
            prevSegX = IntArray(rows * MAX_ROW_SEGS)
            prevSegW = IntArray(rows * MAX_ROW_SEGS)
            prevJoined = arrayOfNulls(rows)
            scratchFilledWidth = IntArray(rows)
            hasPrevFrame = false
        } else if (frameRows > 0 && frameWidth > 0) {
            // O(1) double-buffer swap: previous frame becomes `prev*`, old `prev*` arrays reused for `cur*`.
            val tmpCount = prevSegCount; prevSegCount = curSegCount; curSegCount = tmpCount
            val tmpComplex = prevRowComplex; prevRowComplex = curRowComplex; curRowComplex = tmpComplex
            val tmpRaw = prevSegRaw; prevSegRaw = curSegRaw; curSegRaw = tmpRaw
            val tmpX = prevSegX; prevSegX = curSegX; curSegX = tmpX
            val tmpW = prevSegW; prevSegW = curSegW; curSegW = tmpW
            val tmpJoined = prevJoined; prevJoined = curJoined; curJoined = tmpJoined
            prevFrameWidth = frameWidth
            prevFrameRows = frameRows
            hasPrevFrame = (prevFrameWidth == width && prevFrameRows == rows)
            for (r in 0 until rows) {
                curSegCount[r] = 0
                curRowComplex[r] = false
                curJoined[r] = null
            }
        } else {
            hasPrevFrame = false
            for (r in 0 until rows) {
                curSegCount[r] = 0
                curRowComplex[r] = false
                curJoined[r] = null
            }
        }
        frameRows = rows
        frameWidth = width
    }

    fun internTrackCell(cell: String): String {
        val prev = internedTrackCell
        if (prev != null && prev == cell) return prev
        internedTrackCell = cell
        return cell
    }

    fun internThumbCell(cell: String): String {
        val prev = internedThumbCell
        if (prev != null && prev == cell) return prev
        internedThumbCell = cell
        return cell
    }

    fun tryRecordSegment(row: Int, x: Int, width: Int, raw: String): Boolean {
        if (curRowComplex[row]) return false
        val count = curSegCount[row]
        if (count >= MAX_ROW_SEGS) return false
        val idx = row * MAX_ROW_SEGS + count
        curSegRaw[idx] = raw
        curSegX[idx] = x
        curSegW[idx] = width
        curSegCount[row] = count + 1
        return true
    }

    fun flushRowToComplex(row: Int, totalWidth: Int, canvas: MutableList<String>) {
        if (curRowComplex[row]) return
        val k = curSegCount[row]
        if (k > 0) {
            canvas[row] = buildJoinedRow(row, k, totalWidth)
        }
        curSegCount[row] = 0
        curRowComplex[row] = true
    }

    fun materializeCurrentRow(row: Int, totalWidth: Int): String {
        if (row !in 0 until frameRows) return ""
        curJoined[row]?.let { return it }
        if (curRowComplex[row]) return ""
        val k = curSegCount[row]
        if (k == 0) return ""
        return buildJoinedRow(row, k, totalWidth).also { curJoined[row] = it }
    }

    fun materializeRows(rows: Int, totalWidth: Int, canvas: MutableList<String>) {
        val canReusePrev = hasPrevFrame && prevFrameWidth == totalWidth && prevFrameRows == rows
        for (r in 0 until rows) {
            if (curRowComplex[r]) {
                curJoined[r] = canvas[r]
                continue
            }
            val k = curSegCount[r]
            if (k == 0) {
                canvas[r] = ""
                curJoined[r] = ""
                continue
            }
            val base = r * MAX_ROW_SEGS
            if (canReusePrev && !prevRowComplex[r] && prevSegCount[r] == k) {
                val cached = prevJoined[r]
                if (cached != null) {
                    var allSame = true
                    for (s in 0 until k) {
                        if (curSegRaw[base + s] !== prevSegRaw[base + s] ||
                            curSegX[base + s] != prevSegX[base + s] ||
                            curSegW[base + s] != prevSegW[base + s]
                        ) {
                            allSame = false
                            break
                        }
                    }
                    if (allSame) {
                        canvas[r] = cached
                        curJoined[r] = cached
                        continue
                    }
                }
            }
            val built = buildJoinedRow(r, k, totalWidth)
            canvas[r] = built
            curJoined[r] = built
        }
    }

    private fun buildJoinedRow(row: Int, k: Int, totalWidth: Int): String {
        val base = row * MAX_ROW_SEGS
        if (k == 1 && curSegX[base] == 0 && curSegW[base] == totalWidth) {
            val raw = curSegRaw[base]!!
            return if (raw.isEmpty()) "" else fitSegment(raw, totalWidth, pad = false)
        }
        joinSb.setLength(0)
        var col = 0
        for (s in 0 until k) {
            val sx = curSegX[base + s]
            val sw = curSegW[base + s]
            val raw = curSegRaw[base + s]!!
            if (sx > col) {
                appendSpaces(joinSb, sx - col)
                col = sx
            }
            val isLast = s == k - 1
            val fitted = fitSegment(raw, sw, pad = !isLast)
            joinSb.append(fitted)
            if (!isLast && sw > 0) {
                joinSb.append(SEGMENT_RESET)
            }
            col = sx + sw
        }
        return joinSb.toString()
    }

    private fun fitSegment(raw: String, width: Int, pad: Boolean): String {
        if (width <= 0) return ""
        if (raw.isEmpty()) return if (pad) spaces(width) else ""
        val slot = fastSlot(raw, width, pad)
        if (fitKey[slot] === raw && fitW[slot] == width && fitPad[slot] == pad) {
            fitVal[slot]?.let { return it }
        }
        val fitted = truncateToWidth(raw, width, ellipsis = "", pad = pad)
        fitKey[slot] = raw
        fitW[slot] = width
        fitPad[slot] = pad
        fitVal[slot] = fitted
        return fitted
    }

    private fun fastSlot(s: String, w: Int, pad: Boolean): Int {
        val len = s.length
        val h = (len * 31) xor (s[0].code * 17) xor (s[len ushr 1].code * 7) xor s[len - 1].code xor (w * 13) xor (if (pad) 1 else 0)
        return (h xor (h ushr 8)) and FIT_CACHE_MASK
    }

    private fun spaces(n: Int): String {
        if (n <= 0) return ""
        if (n < spacesCache.size) {
            return spacesCache[n] ?: " ".repeat(n).also { spacesCache[n] = it }
        }
        return " ".repeat(n)
    }

    private fun appendSpaces(sb: StringBuilder, n: Int) {
        if (n <= 0) return
        if (n < spacesCache.size) {
            sb.append(spaces(n))
        } else {
            repeat(n) { sb.append(' ') }
        }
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
    hitRegions: LayoutHitRegions? = null,
    materializeCanvas: Boolean = true,
): LayoutFrame {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    cache?.prepare(safeH, safeW)
    hitRegions?.clear()
    val canvas: MutableList<String> = if (cache != null && !materializeCanvas) {
        val sc = cache.scratchCanvas
        while (sc.size < safeH) sc.add("")
        if (sc.size > safeH) sc.subList(safeH, sc.size).clear()
        for (r in 0 until safeH) sc[r] = ""
        sc
    } else {
        MutableList(safeH) { "" }
    }
    val rowFilledWidth: IntArray = if (cache != null) {
        val fw = cache.scratchFilledWidth
        for (r in 0 until safeH) fw[r] = 0
        fw
    } else {
        IntArray(safeH)
    }
    paintComponent(root, LayoutRect(0, 0, safeW, safeH), canvas, rowFilledWidth, safeW, cache = cache, hitRegions = hitRegions)
    if (cache != null && materializeCanvas) {
        cache.materializeRows(safeH, safeW, canvas)
    }
    return LayoutFrame(width = width, height = height, lines = canvas)
}

private fun filterVisibleEntries(entries: List<StackEntry>, width: Int, height: Int): List<StackEntry> {
    var hasPred = false
    for (i in entries.indices) {
        if (entries[i].visible != null) {
            hasPred = true
            break
        }
    }
    if (!hasPred) return entries
    var allVisible = true
    for (i in entries.indices) {
        val pred = entries[i].visible
        if (pred != null && !pred(width, height)) {
            allVisible = false
            break
        }
    }
    if (allVisible) return entries
    val out = ArrayList<StackEntry>(entries.size)
    for (i in entries.indices) {
        val e = entries[i]
        if (e.visible == null || e.visible.invoke(width, height)) out.add(e)
    }
    return out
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
                val visible = filterVisibleEntries(node.entries, width, availableHeight)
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
    hitRegions: LayoutHitRegions? = null,
) {
    if (rect.width <= 0 || rect.height <= 0) return
    val node = (component as? LayoutProvider)?.layoutNode()
    if (node == null) {
        val rendered = preMeasured?.lines
            ?: if (component is SizedComponent) component.render(rect.width, rect.height) else component.render(rect.width)
        // Auto-scroll leaf if CURSOR_MARKER lies below rect.height
        val cursorIdx = rendered.indexOfLast { CURSOR_MARKER in it }
        val offset = if (cursorIdx >= rect.height) (cursorIdx - rect.height + 1).coerceAtLeast(0) else 0
        hitRegions?.leafRegions?.add(LeafHitRegion(component, rect, offset))
        paintLines(rendered, offset, rect, canvas, rowFilledWidth, totalWidth, cache)
        return
    }

    when (node) {
        is LayoutNode.Scroll -> {
            paintScrollNode(node, rect, canvas, rowFilledWidth, totalWidth, preMeasured?.lines, cache, hitRegions)
        }
        is LayoutNode.Stack -> {
            val visible = preMeasured?.visibleEntries
                ?: filterVisibleEntries(node.entries, rect.width, rect.height)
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
                        val childRect = alignVerticalChildRect(
                            align = node.align,
                            baseX = rect.x,
                            y = curY,
                            availW = rect.width,
                            h = h,
                            preLines = childMeasures[i]?.lines,
                            comp = visible[i].component,
                        )
                        paintComponent(
                            visible[i].component,
                            childRect,
                            canvas,
                            rowFilledWidth,
                            totalWidth,
                            preMeasured = childMeasures[i],
                            cache = cache,
                            hitRegions = hitRegions,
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
                        val comp = visible[i].component
                        var childPre: PreMeasured? = null
                        val childRect = if (node.align != StackAlign.STRETCH && comp !is LayoutProvider) {
                            val lines = if (comp is SizedComponent) comp.render(w, rect.height) else comp.render(w)
                            childPre = PreMeasured(height = lines.size, lines = lines)
                            val ch = lines.size.coerceIn(1, rect.height)
                            val cy = when (node.align) {
                                StackAlign.START -> rect.y
                                StackAlign.CENTER -> rect.y + (rect.height - ch) / 2
                                StackAlign.END -> rect.y + rect.height - ch
                                StackAlign.STRETCH -> rect.y
                            }
                            LayoutRect(curX, cy, w, ch)
                        } else {
                            LayoutRect(curX, rect.y, w, rect.height)
                        }
                        paintComponent(
                            comp,
                            childRect,
                            canvas,
                            rowFilledWidth,
                            totalWidth,
                            preMeasured = childPre,
                            cache = cache,
                            hitRegions = hitRegions,
                        )
                    }
                    curX += w + node.gap
                }
            }
        }
    }
}

private fun alignVerticalChildRect(
    align: StackAlign,
    baseX: Int,
    y: Int,
    availW: Int,
    h: Int,
    preLines: List<String>?,
    comp: Component,
): LayoutRect {
    if (align == StackAlign.STRETCH || comp is LayoutProvider) {
        return LayoutRect(baseX, y, availW, h)
    }
    val lines = preLines ?: comp.render(availW)
    var maxW = 0
    for (ln in lines) {
        val w = visibleWidth(ln)
        if (w > maxW) maxW = w
    }
    val childW = maxW.coerceIn(1, availW)
    val childX = when (align) {
        StackAlign.START -> baseX
        StackAlign.CENTER -> baseX + (availW - childW) / 2
        StackAlign.END -> baseX + availW - childW
        StackAlign.STRETCH -> baseX
    }
    return LayoutRect(childX, y, childW, h)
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
    hitRegions: LayoutHitRegions? = null,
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
    val scrollbarRect = if (drawBar) LayoutRect(rect.x + contentW, rect.y, 1, rect.height) else null
    if (hitRegions != null && sv != null) {
        hitRegions.scrollRegions.add(ScrollHitRegion(sv, contentRect, scrollbarRect))
    }
    val emptyFill = sv?.emptyRowStyle?.invoke(contentRect.width).orEmpty()
    paintLines(result.lines, result.lineOffset, contentRect, canvas, rowFilledWidth, totalWidth, cache, emptyRow = emptyFill)

    if (drawBar && scrollbarRect != null) {
        paintScrollbar(
            sv = sv,
            contentHeight = result.contentHeight,
            scrollTop = result.scrollTop,
            rect = scrollbarRect,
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
 * Handles the common InteractiveMode / Loop layout `Container(prefix..., scrollHistory, suffix...)`
 * without forcing an O(N) full-history render even when welcome banners, streaming cards, or `/loop`
 * status siblings are non-empty.
 */
private fun tryLazyContainerHistoryViewport(
    root: Container,
    sv: ScrollView,
    width: Int,
    viewportHeight: Int,
): ScrollViewportResult? {
    var historyIdx = -1
    var history: ScrollHistory? = null
    val children = root.children
    for (i in children.indices) {
        val child = children[i]
        if (child is ScrollHistory) {
            if (history != null) return null // multiple ScrollHistories -> fall back to exact container
            history = child
            historyIdx = i
        } else if (child::class == Container::class) {
            return null
        }
    }
    val h = history ?: return null

    var beforeLines: MutableList<String>? = null
    var afterLines: MutableList<String>? = null
    for (i in 0 until historyIdx) {
        val seg = children[i].render(width)
        if (seg.isNotEmpty()) {
            val dst = beforeLines ?: ArrayList<String>(seg.size).also { beforeLines = it }
            dst.addAll(seg)
        }
    }
    for (i in (historyIdx + 1) until children.size) {
        val seg = children[i].render(width)
        if (seg.isNotEmpty()) {
            val dst = afterLines ?: ArrayList<String>(seg.size).also { afterLines = it }
            dst.addAll(seg)
        }
    }
    val beforeCount = beforeLines?.size ?: 0
    val afterCount = afterLines?.size ?: 0
    if (beforeCount == 0 && afterCount == 0) {
        return tryLazyHistoryViewport(h, sv, width, viewportHeight)
    }

    val safeVp = viewportHeight.coerceAtLeast(1)
    return when (sv.anchorMode) {
        ScrollView.ScrollAnchorMode.END,
        ScrollView.ScrollAnchorMode.FROM_BOTTOM,
        -> {
            val reqFromBottom = if (sv.anchorMode == ScrollView.ScrollAnchorMode.END) 0 else sv.anchorLinesFromBottom.coerceAtLeast(0)
            // Compute how many lines of history are needed above `afterLines`
            val histFromBottom = (reqFromBottom - afterCount).coerceAtLeast(0)
            val afterVisible = (afterCount - reqFromBottom).coerceIn(0, safeVp)
            val histNeedVp = (safeVp - afterVisible).coerceAtLeast(1)
            val hSlice = h.tailViewport(width, histFromBottom, histNeedVp)
            val totalHeight = beforeCount + hSlice.contentHeight + afterCount
            val maxTop = (totalHeight - safeVp).coerceAtLeast(0)
            val clampedFromBottom = reqFromBottom.coerceIn(0, maxTop)
            val top = (maxTop - clampedFromBottom).coerceAtLeast(0)
            val end = (top + safeVp).coerceAtMost(totalHeight)

            val out = ArrayList<String>(safeVp)
            if (beforeCount > 0 && top < beforeCount) {
                val bEnd = end.coerceAtMost(beforeCount)
                val bList = beforeLines!!
                for (r in top until bEnd) out.add(bList[r])
            }
            val histStart = beforeCount
            val histEnd = beforeCount + hSlice.contentHeight
            if (end > histStart && top < histEnd) {
                val hWantStart = (top - histStart).coerceAtLeast(0)
                val hWantEnd = (end - histStart).coerceAtMost(hSlice.contentHeight)
                val relStart = (hWantStart - hSlice.scrollTop).coerceAtLeast(0)
                val relEnd = (hWantEnd - hSlice.scrollTop).coerceAtMost(hSlice.lines.size)
                for (r in relStart until relEnd) out.add(hSlice.lines[r])
            }
            if (afterCount > 0 && end > histEnd) {
                val aStart = (top - histEnd).coerceAtLeast(0)
                val aEnd = (end - histEnd).coerceAtMost(afterCount)
                val aList = afterLines!!
                for (r in aStart until aEnd) out.add(aList[r])
            }
            sv.applyWindowMetrics(totalHeight, safeVp, top, clampedFromBottom)
            ScrollViewportResult(out, lineOffset = 0, contentHeight = totalHeight, scrollTop = top)
        }
        ScrollView.ScrollAnchorMode.TOP,
        ScrollView.ScrollAnchorMode.ABSOLUTE,
        -> {
            val reqTop = if (sv.anchorMode == ScrollView.ScrollAnchorMode.TOP) 0 else (sv.currentPendingAbsoluteTop ?: sv.getScrollTop()).coerceAtLeast(0)
            val histReqTop = (reqTop - beforeCount).coerceAtLeast(0)
            val beforeVisible = (beforeCount - reqTop).coerceIn(0, safeVp)
            val histNeedVp = (safeVp - beforeVisible).coerceAtLeast(1)
            val hSlice = h.headViewport(width, histReqTop, histNeedVp)
            val totalHeight = beforeCount + hSlice.contentHeight + afterCount
            val maxTop = (totalHeight - safeVp).coerceAtLeast(0)
            val top = reqTop.coerceIn(0, maxTop)
            val end = (top + safeVp).coerceAtMost(totalHeight)
            if (top < reqTop) {
                // Clamped past end: fall back to tail viewport for exact bottom alignment
                val fromBottom = (maxTop - top).coerceAtLeast(0)
                val hTail = h.tailViewport(width, (fromBottom - afterCount).coerceAtLeast(0), safeVp)
                val adjTotal = beforeCount + hTail.contentHeight + afterCount
                val adjMaxTop = (adjTotal - safeVp).coerceAtLeast(0)
                val adjTop = reqTop.coerceIn(0, adjMaxTop)
                val adjEnd = (adjTop + safeVp).coerceAtMost(adjTotal)
                val out = ArrayList<String>(safeVp)
                if (beforeCount > 0 && adjTop < beforeCount) {
                    val bList = beforeLines!!
                    for (r in adjTop until adjEnd.coerceAtMost(beforeCount)) out.add(bList[r])
                }
                val histStart = beforeCount
                val histEnd = beforeCount + hTail.contentHeight
                if (adjEnd > histStart && adjTop < histEnd) {
                    val hWantStart = (adjTop - histStart).coerceAtLeast(0)
                    val hWantEnd = (adjEnd - histStart).coerceAtMost(hTail.contentHeight)
                    val relStart = (hWantStart - hTail.scrollTop).coerceAtLeast(0)
                    val relEnd = (hWantEnd - hTail.scrollTop).coerceAtMost(hTail.lines.size)
                    for (r in relStart until relEnd) out.add(hTail.lines[r])
                }
                if (afterCount > 0 && adjEnd > histEnd) {
                    val aList = afterLines!!
                    for (r in (adjTop - histEnd).coerceAtLeast(0) until (adjEnd - histEnd).coerceAtMost(afterCount)) out.add(aList[r])
                }
                sv.applyWindowMetrics(adjTotal, safeVp, adjTop, (adjMaxTop - adjTop).coerceAtLeast(0))
                return ScrollViewportResult(out, lineOffset = 0, contentHeight = adjTotal, scrollTop = adjTop)
            }

            val out = ArrayList<String>(safeVp)
            if (beforeCount > 0 && top < beforeCount) {
                val bList = beforeLines!!
                for (r in top until end.coerceAtMost(beforeCount)) out.add(bList[r])
            }
            val histStart = beforeCount
            val histEnd = beforeCount + hSlice.contentHeight
            if (end > histStart && top < histEnd) {
                val hWantStart = (top - histStart).coerceAtLeast(0)
                val hWantEnd = (end - histStart).coerceAtMost(hSlice.contentHeight)
                val relStart = (hWantStart - hSlice.scrollTop).coerceAtLeast(0)
                val relEnd = (hWantEnd - hSlice.scrollTop).coerceAtMost(hSlice.lines.size)
                for (r in relStart until relEnd) out.add(hSlice.lines[r])
            }
            if (afterCount > 0 && end > histEnd) {
                val aList = afterLines!!
                for (r in (top - histEnd).coerceAtLeast(0) until (end - histEnd).coerceAtMost(afterCount)) out.add(aList[r])
            }
            sv.applyWindowMetrics(totalHeight, safeVp, top, (maxTop - top).coerceAtLeast(0))
            ScrollViewportResult(out, lineOffset = 0, contentHeight = totalHeight, scrollTop = top)
        }
    }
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

    val rawTrack = sv.scrollbarTrackStyle("│")
    val rawThumb = sv.scrollbarThumbStyle("┃")
    if (cache != null) {
        val trackCell = cache.internTrackCell(rawTrack)
        val thumbCell = cache.internThumbCell(rawThumb)
        for (row in 0 until vp) {
            val targetY = rect.y + row
            if (targetY !in canvas.indices) continue
            val cell = if (row in thumbTop until thumbEnd) thumbCell else trackCell
            val filled = rowFilledWidth[targetY]
            if (rect.x >= filled && cache.tryRecordSegment(targetY, rect.x, 1, cell)) {
                rowFilledWidth[targetY] = (rect.x + 1).coerceAtMost(totalWidth)
            } else {
                cache.flushRowToComplex(targetY, totalWidth, canvas)
                paintSingleCellFallback(cell, targetY, rect.x, totalWidth, canvas, rowFilledWidth)
            }
        }
        return
    }
    val barLines = List(vp) { row -> if (row in thumbTop until thumbEnd) rawThumb else rawTrack }
    paintLines(barLines, 0, rect, canvas, rowFilledWidth, totalWidth, cache = null)
}

private fun paintSingleCellFallback(
    cell: String,
    targetY: Int,
    x: Int,
    totalWidth: Int,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
) {
    val filled = rowFilledWidth[targetY]
    if (x >= filled) {
        val fitted = truncateToWidth(cell, 1, ellipsis = "", pad = true)
        if (filled == 0 && x == 0) {
            canvas[targetY] = fitted
        } else {
            val prev = canvas[targetY]
            val gap = x - filled
            val sb = StringBuilder(prev.length + SEGMENT_RESET.length + gap + fitted.length)
            sb.append(prev)
            if (filled > 0) sb.append(SEGMENT_RESET)
            repeat(gap) { sb.append(' ') }
            sb.append(fitted)
            canvas[targetY] = sb.toString()
        }
        rowFilledWidth[targetY] = (x + 1).coerceAtMost(totalWidth)
    } else {
        val fitted = truncateToWidth(cell, 1, ellipsis = "", pad = true)
        canvas[targetY] = compositeTuiLine(canvas[targetY], fitted, x, 1, totalWidth)
        rowFilledWidth[targetY] = maxOf(filled, (x + 1).coerceAtMost(totalWidth))
    }
}

private fun paintLines(
    lines: List<String>,
    lineOffset: Int,
    rect: LayoutRect,
    canvas: MutableList<String>,
    rowFilledWidth: IntArray,
    totalWidth: Int,
    cache: LayoutFrameCache? = null,
    emptyRow: String = "",
) {
    val fullWidthRow = rect.x == 0 && rect.width == totalWidth
    for (row in 0 until rect.height) {
        val targetY = rect.y + row
        if (targetY !in canvas.indices) continue
        val srcIdx = lineOffset + row
        val rawLine = if (srcIdx in lines.indices) lines[srcIdx] else ""
        val line = if (rawLine.isEmpty() && emptyRow.isNotEmpty()) emptyRow else rawLine
        if (cache != null) {
            val filled = rowFilledWidth[targetY]
            if (rect.x >= filled && cache.tryRecordSegment(targetY, rect.x, rect.width, line)) {
                rowFilledWidth[targetY] = (rect.x + rect.width).coerceAtMost(totalWidth)
                continue
            }
            cache.flushRowToComplex(targetY, totalWidth, canvas)
        }
        if (fullWidthRow) {
            // Preserve exact String reference whenever line fits so TUI's `raw === prevSrc[i]` diff cache hits.
            // Fullscreen diff emits `\x1b[2K` before writing each changed row, so trailing space padding is unnecessary.
            canvas[targetY] = if (line.isEmpty()) "" else truncateToWidth(line, rect.width, ellipsis = "")
            rowFilledWidth[targetY] = totalWidth
        } else {
            val filled = rowFilledWidth[targetY]
            if (rect.x >= filled) {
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
            } else {
                val fitted = if (line.isEmpty()) " ".repeat(rect.width) else truncateToWidth(line, rect.width, ellipsis = "", pad = true)
                canvas[targetY] = compositeTuiLine(canvas[targetY], fitted, rect.x, rect.width, totalWidth)
                rowFilledWidth[targetY] = maxOf(filled, (rect.x + rect.width).coerceAtMost(totalWidth))
            }
        }
    }
}
