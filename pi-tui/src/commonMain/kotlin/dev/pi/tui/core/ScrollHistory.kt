package dev.pi.tui.core

/**
 * Append-only transcript. Each child must have a stable, unique key (normally object identity).
 * Call [changed] after mutating a child. Use a regular [Container] for self-updating components.
 * Supports O(viewport) lazy tail/head windowing on large histories so resize, split-pane toggles,
 * and theme switches never re-render thousands of offscreen messages synchronously.
 */
public class ScrollHistory(private val version: () -> Long = { 0L }) : Component {
    private class Entry(val child: Component) {
        var lines: List<String> = emptyList()
        var height: Int = 1
        var measuredEpoch: Long = -1L
        var invalidatedEpoch: Long = 0L
        var end: Int = 0
        var dirty: Boolean = true
    }

    internal data class ViewportSlice(
        val lines: List<String>,
        val contentHeight: Int,
        val scrollTop: Int,
        val linesFromBottom: Int,
    )

    private val entries = ArrayList<Entry>()
    private val positions = HashMap<Component, Int>()
    private var layoutEpoch: Long = 0L
    private var childInvalidatedEpoch: Long = 0L
    private var dirtyFrom: Int = 0
    private var exactValid: Boolean = true
    private var estimatedTotalHeight: Int = 0
    private var lastWidth: Int = -1
    private var lastVersion: Long = version()

    internal val entryCount: Int get() = entries.size

    public fun addChild(component: Component) {
        require(component !in positions) { "Duplicate transcript component" }
        val index = entries.size
        positions[component] = index
        entries.add(Entry(component))
        estimatedTotalHeight += 1
        if (exactValid) {
            dirtyFrom = minOf(dirtyFrom, index)
        }
    }

    public fun changed(component: Component) {
        val index = positions[component] ?: return
        entries[index].dirty = true
        dirtyFrom = minOf(dirtyFrom, index)
    }

    public fun clear() {
        entries.clear()
        positions.clear()
        dirtyFrom = 0
        exactValid = true
        estimatedTotalHeight = 0
    }

    override fun invalidate() {
        layoutEpoch++
        childInvalidatedEpoch = layoutEpoch
        exactValid = false
        dirtyFrom = 0
    }

    override fun render(width: Int): List<String> = entries.flatMap { it.child.render(width) }

    private fun checkLayoutEpoch(width: Int) {
        val currentVersion = version()
        if (lastVersion != currentVersion || lastWidth != width) {
            layoutEpoch++
            if (lastVersion != currentVersion) {
                childInvalidatedEpoch = layoutEpoch
            }
            lastVersion = currentVersion
            lastWidth = width
            exactValid = false
            dirtyFrom = 0
        }
    }

    private fun ensureMeasured(entry: Entry, width: Int): List<String> {
        if (entry.measuredEpoch == layoutEpoch && !entry.dirty) {
            return entry.lines
        }
        if (entry.invalidatedEpoch < childInvalidatedEpoch) {
            entry.child.invalidate()
            entry.invalidatedEpoch = childInvalidatedEpoch
        }
        val rendered = entry.child.render(width)
        val newH = rendered.size
        estimatedTotalHeight += (newH - entry.height)
        entry.height = newH
        entry.lines = rendered
        entry.measuredEpoch = layoutEpoch
        entry.dirty = false
        return rendered
    }

    // Private to the current paint pass. Empty children share offsets, so use the first end > index.
    private val rows = object : AbstractList<String>() {
        override val size: Int get() = entries.lastOrNull()?.end ?: 0

        override fun get(index: Int): String {
            if (index !in indices) throw IndexOutOfBoundsException(index.toString())
            var low = 0
            var high = entries.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (entries[mid].end <= index) low = mid + 1 else high = mid
            }
            val entry = entries[low]
            return entry.lines[index - (entry.end - entry.lines.size)]
        }
    }

    internal fun scrollLines(width: Int): List<String> {
        checkLayoutEpoch(width)
        val start = if (!exactValid) 0 else dirtyFrom
        if (start < entries.size) {
            var end = if (start == 0) 0 else entries[start - 1].end
            for (i in start until entries.size) {
                val entry = entries[i]
                val seg = ensureMeasured(entry, width)
                end += seg.size
                entry.end = end
            }
            estimatedTotalHeight = end
        } else if (entries.isEmpty()) {
            estimatedTotalHeight = 0
        }
        dirtyFrom = entries.size
        exactValid = true
        return rows
    }

    /**
     * Renders only the trailing entries needed to cover `[linesFromBottom, linesFromBottom + viewportHeight)`
     * from the bottom of the transcript. Falls back to exact [scrollLines] for small histories or already-exact state.
     */
    internal fun tailViewport(width: Int, linesFromBottom: Int, viewportHeight: Int): ViewportSlice {
        checkLayoutEpoch(width)
        val safeVp = viewportHeight.coerceAtLeast(1)
        val safeFromBottom = linesFromBottom.coerceAtLeast(0)
        if (entries.isEmpty()) {
            return ViewportSlice(emptyList(), contentHeight = 0, scrollTop = 0, linesFromBottom = 0)
        }
        if (entries.size <= LAZY_ENTRY_THRESHOLD || exactValid) {
            val all = scrollLines(width)
            val total = all.size
            val maxTop = (total - safeVp).coerceAtLeast(0)
            val clampedFromBottom = safeFromBottom.coerceIn(0, maxTop)
            val top = (maxTop - clampedFromBottom).coerceAtLeast(0)
            val end = (top + safeVp).coerceAtMost(total)
            val slice = ArrayList<String>((end - top).coerceAtLeast(0))
            for (i in top until end) slice.add(all[i])
            return ViewportSlice(slice, total, top, clampedFromBottom)
        }

        val needed = safeFromBottom + safeVp
        val reversedSegs = ArrayList<List<String>>(16)
        var collected = 0
        var idx = entries.lastIndex
        while (idx >= 0 && collected < needed) {
            val seg = ensureMeasured(entries[idx], width)
            if (seg.isNotEmpty()) {
                reversedSegs.add(seg)
                collected += seg.size
            }
            idx--
        }

        val reachedTop = idx < 0
        val totalHeight = if (reachedTop) collected else maxOf(estimatedTotalHeight, collected)
        val maxTop = (totalHeight - safeVp).coerceAtLeast(0)
        val clampedFromBottom = safeFromBottom.coerceIn(0, maxTop)
        val resolvedScrollTop = (maxTop - clampedFromBottom).coerceAtLeast(0)

        // Extract lines [collected - clampedFromBottom - safeVp ..< collected - clampedFromBottom)
        val sliceEndInCollected = (collected - clampedFromBottom).coerceIn(0, collected)
        val sliceStartInCollected = (sliceEndInCollected - safeVp).coerceAtLeast(0)
        val slice = ArrayList<String>((sliceEndInCollected - sliceStartInCollected).coerceAtLeast(0))
        var offset = 0
        for (k in reversedSegs.lastIndex downTo 0) {
            val seg = reversedSegs[k]
            val segEnd = offset + seg.size
            if (segEnd > sliceStartInCollected && offset < sliceEndInCollected) {
                val from = (sliceStartInCollected - offset).coerceAtLeast(0)
                val to = (sliceEndInCollected - offset).coerceAtMost(seg.size)
                for (r in from until to) slice.add(seg[r])
            }
            offset = segEnd
            if (offset >= sliceEndInCollected) break
        }
        return ViewportSlice(
            lines = slice,
            contentHeight = totalHeight,
            scrollTop = resolvedScrollTop,
            linesFromBottom = clampedFromBottom,
        )
    }

    /**
     * Renders only the leading entries needed to cover `[scrollTop, scrollTop + viewportHeight)`.
     */
    internal fun headViewport(width: Int, scrollTop: Int, viewportHeight: Int): ViewportSlice {
        checkLayoutEpoch(width)
        val safeVp = viewportHeight.coerceAtLeast(1)
        val safeTop = scrollTop.coerceAtLeast(0)
        if (entries.isEmpty()) {
            return ViewportSlice(emptyList(), contentHeight = 0, scrollTop = 0, linesFromBottom = 0)
        }
        if (entries.size <= LAZY_ENTRY_THRESHOLD || exactValid) {
            val all = scrollLines(width)
            val total = all.size
            val maxTop = (total - safeVp).coerceAtLeast(0)
            val top = safeTop.coerceIn(0, maxTop)
            val end = (top + safeVp).coerceAtMost(total)
            val slice = ArrayList<String>((end - top).coerceAtLeast(0))
            for (i in top until end) slice.add(all[i])
            return ViewportSlice(slice, total, top, (maxTop - top).coerceAtLeast(0))
        }

        val targetEnd = safeTop + safeVp
        val slice = ArrayList<String>(safeVp)
        var offset = 0
        var idx = 0
        while (idx < entries.size && offset < targetEnd) {
            val entry = entries[idx]
            val seg = ensureMeasured(entry, width)
            val segEnd = offset + seg.size
            entry.end = segEnd
            if (segEnd > safeTop && offset < targetEnd) {
                val from = (safeTop - offset).coerceAtLeast(0)
                val to = (targetEnd - offset).coerceAtMost(seg.size)
                for (r in from until to) slice.add(seg[r])
            }
            offset = segEnd
            idx++
        }
        val reachedBottom = idx >= entries.size
        if (reachedBottom) {
            estimatedTotalHeight = offset
            dirtyFrom = entries.size
            exactValid = true
        }
        val totalHeight = if (reachedBottom) offset else maxOf(estimatedTotalHeight, offset)
        val maxTop = (totalHeight - safeVp).coerceAtLeast(0)
        val resolvedTop = safeTop.coerceIn(0, maxTop)
        if (resolvedTop < safeTop) {
            // safeTop exceeded the real maxTop (e.g. after widening/shrinking content or cold scrollTo past end);
            // all entries are now measured with exact `entry.end`, so re-slice the clamped window cleanly.
            slice.clear()
            val resolvedEnd = (resolvedTop + safeVp).coerceAtMost(totalHeight)
            var lo = 0
            var hi = entries.size - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (entries[mid].end <= resolvedTop) lo = mid + 1 else hi = mid
            }
            var curIdx = lo
            while (curIdx < entries.size) {
                val entry = entries[curIdx]
                val segStart = if (curIdx == 0) 0 else entries[curIdx - 1].end
                if (segStart >= resolvedEnd) break
                val from = (resolvedTop - segStart).coerceAtLeast(0)
                val to = (resolvedEnd - segStart).coerceAtMost(entry.lines.size)
                for (r in from until to) slice.add(entry.lines[r])
                curIdx++
            }
        }
        return ViewportSlice(
            lines = slice,
            contentHeight = totalHeight,
            scrollTop = resolvedTop,
            linesFromBottom = (maxTop - resolvedTop).coerceAtLeast(0),
        )
    }

    private companion object {
        const val LAZY_ENTRY_THRESHOLD: Int = 128
    }
}
