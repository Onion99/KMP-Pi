package dev.pik.tui.core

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
    private var suffixValidFrom: Int = 0
    private var suffixDirtyFrom: Int = 0
    private var estimatedTotalHeight: Int = 0
    private var lastWidth: Int = -1
    private var lastVersion: Long = version()
    private var cachedFlatLines: List<String>? = null
    private var cachedFlatWidth: Int = -1
    private var cachedFlatEpoch: Long = -1L
    private var cachedFlatDirty: Boolean = true
    private var cachedTailSlice: ViewportSlice? = null
    private var cachedTailWidth: Int = -1
    private var cachedTailFromBottom: Int = -1
    private var cachedTailVp: Int = -1
    private var cachedTailEpoch: Long = -1L
    private var cachedHeadSlice: ViewportSlice? = null
    private var cachedHeadWidth: Int = -1
    private var cachedHeadTop: Int = -1
    private var cachedHeadVp: Int = -1
    private var cachedHeadEpoch: Long = -1L

    private fun clearViewportCaches() {
        cachedTailSlice = null
        cachedHeadSlice = null
    }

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
        if (suffixValidFrom <= index) {
            suffixDirtyFrom = minOf(suffixDirtyFrom, index)
        }
        cachedFlatDirty = true
        clearViewportCaches()
    }

    public fun changed(component: Component) {
        val index = positions[component] ?: return
        entries[index].dirty = true
        dirtyFrom = minOf(dirtyFrom, index)
        if (index >= suffixValidFrom) {
            suffixDirtyFrom = minOf(suffixDirtyFrom, index)
        }
        cachedFlatDirty = true
        clearViewportCaches()
    }

    public fun removeLast(): Component? {
        if (entries.isEmpty()) return null
        val idx = entries.lastIndex
        val removed = entries.removeAt(idx)
        positions.remove(removed.child)
        estimatedTotalHeight = (estimatedTotalHeight - removed.height).coerceAtLeast(0)
        dirtyFrom = minOf(dirtyFrom, entries.size)
        suffixValidFrom = minOf(suffixValidFrom, entries.size)
        suffixDirtyFrom = minOf(suffixDirtyFrom, entries.size)
        cachedFlatDirty = true
        clearViewportCaches()
        return removed.child
    }

    public fun clear() {
        entries.clear()
        positions.clear()
        dirtyFrom = 0
        exactValid = true
        suffixValidFrom = 0
        suffixDirtyFrom = 0
        estimatedTotalHeight = 0
        cachedFlatLines = null
        cachedFlatDirty = true
        clearViewportCaches()
    }

    override fun invalidate() {
        layoutEpoch++
        childInvalidatedEpoch = layoutEpoch
        exactValid = false
        dirtyFrom = 0
        suffixValidFrom = entries.size
        suffixDirtyFrom = entries.size
        cachedFlatLines = null
        cachedFlatDirty = true
        clearViewportCaches()
    }

    override fun render(width: Int): List<String> {
        checkLayoutEpoch(width)
        val existing = cachedFlatLines
        if (!cachedFlatDirty && existing != null && cachedFlatWidth == width && cachedFlatEpoch == layoutEpoch) {
            return existing
        }
        val all = scrollLines(width)
        val flat = ArrayList<String>(all.size)
        for (i in entries.indices) {
            flat.addAll(entries[i].lines)
        }
        cachedFlatLines = flat
        cachedFlatWidth = width
        cachedFlatEpoch = layoutEpoch
        cachedFlatDirty = false
        return flat
    }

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
            suffixValidFrom = entries.size
            suffixDirtyFrom = entries.size
            clearViewportCaches()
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
        suffixValidFrom = 0
        suffixDirtyFrom = entries.size
        return rows
    }

    private fun sliceExactRange(top: Int, end: Int): ArrayList<String> =
        sliceRange(0, entries.size, top, end)

    private fun sliceRange(rangeStart: Int, rangeEnd: Int, top: Int, end: Int): ArrayList<String> {
        val count = (end - top).coerceAtLeast(0)
        val slice = ArrayList<String>(count)
        if (count == 0 || rangeStart >= rangeEnd) return slice
        var low = rangeStart
        var high = rangeEnd
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].end <= top) low = mid + 1 else high = mid
        }
        var curIdx = low
        while (curIdx < rangeEnd) {
            val entry = entries[curIdx]
            val segStart = entry.end - entry.lines.size
            if (segStart >= end) break
            val from = (top - segStart).coerceAtLeast(0)
            val to = (end - segStart).coerceAtMost(entry.lines.size)
            val lines = entry.lines
            for (r in from until to) slice.add(lines[r])
            curIdx++
        }
        return slice
    }

    /**
     * Renders only the trailing entries needed to cover `[linesFromBottom, linesFromBottom + viewportHeight)`
     * from the bottom of the transcript. Falls back to exact [scrollLines] for small histories or already-exact state.
     */
    internal fun tailViewport(width: Int, linesFromBottom: Int, viewportHeight: Int): ViewportSlice {
        checkLayoutEpoch(width)
        val safeVp = viewportHeight.coerceAtLeast(1)
        val safeFromBottom = linesFromBottom.coerceAtLeast(0)
        val existingTail = cachedTailSlice
        if (existingTail != null &&
            cachedTailWidth == width &&
            cachedTailFromBottom == safeFromBottom &&
            cachedTailVp == safeVp &&
            cachedTailEpoch == layoutEpoch
        ) {
            return existingTail
        }
        if (entries.isEmpty()) {
            return ViewportSlice(emptyList(), contentHeight = 0, scrollTop = 0, linesFromBottom = 0)
        }
        if (exactValid || (entries.size <= LAZY_ENTRY_THRESHOLD && estimatedTotalHeight <= safeVp * 4)) {
            val all = scrollLines(width)
            val total = all.size
            val maxTop = (total - safeVp).coerceAtLeast(0)
            val clampedFromBottom = safeFromBottom.coerceIn(0, maxTop)
            val top = (maxTop - clampedFromBottom).coerceAtLeast(0)
            val end = (top + safeVp).coerceAtMost(total)
            val slice = sliceExactRange(top, end)
            return ViewportSlice(slice, total, top, clampedFromBottom).also {
                cachedTailSlice = it
                cachedTailWidth = width
                cachedTailFromBottom = safeFromBottom
                cachedTailVp = safeVp
                cachedTailEpoch = layoutEpoch
            }
        }

        val needed = safeFromBottom.toLong() + safeVp.toLong()
        var suffixTotal: Int
        if (suffixValidFrom < entries.size) {
            if (suffixDirtyFrom < entries.size) {
                val start = maxOf(suffixValidFrom, suffixDirtyFrom)
                var acc = if (start == suffixValidFrom) 0 else entries[start - 1].end
                for (i in start until entries.size) {
                    acc += ensureMeasured(entries[i], width).size
                    entries[i].end = acc
                }
                suffixDirtyFrom = entries.size
            }
            suffixTotal = entries[entries.lastIndex].end
        } else {
            suffixValidFrom = entries.size
            suffixDirtyFrom = entries.size
            suffixTotal = 0
        }

        if (suffixTotal.toLong() < needed && suffixValidFrom > 0) {
            var idx = suffixValidFrom - 1
            while (idx >= 0 && suffixTotal.toLong() < needed) {
                suffixTotal += ensureMeasured(entries[idx], width).size
                idx--
            }
            val newFrom = idx + 1
            var acc = 0
            for (i in newFrom until entries.size) {
                acc += entries[i].lines.size
                entries[i].end = acc
            }
            suffixValidFrom = newFrom
            suffixDirtyFrom = entries.size
            suffixTotal = acc
        }

        val reachedTop = suffixValidFrom == 0
        if (reachedTop) {
            estimatedTotalHeight = suffixTotal
            dirtyFrom = entries.size
            exactValid = true
        }
        val totalHeight = if (reachedTop) suffixTotal else maxOf(estimatedTotalHeight, suffixTotal)
        val maxTop = (totalHeight - safeVp).coerceAtLeast(0)
        val clampedFromBottom = safeFromBottom.coerceIn(0, maxTop)
        val resolvedScrollTop = (maxTop - clampedFromBottom).coerceAtLeast(0)

        // Extract lines [suffixTotal - clampedFromBottom - safeVp ..< suffixTotal - clampedFromBottom) via O(log N) binary search
        val sliceEndInSuffix = (suffixTotal - clampedFromBottom).coerceIn(0, suffixTotal)
        val sliceStartInSuffix = (sliceEndInSuffix - safeVp).coerceAtLeast(0)
        val slice = sliceRange(suffixValidFrom, entries.size, sliceStartInSuffix, sliceEndInSuffix)
        val result = ViewportSlice(
            lines = slice,
            contentHeight = totalHeight,
            scrollTop = resolvedScrollTop,
            linesFromBottom = clampedFromBottom,
        )
        cachedTailSlice = result
        cachedTailWidth = width
        cachedTailFromBottom = safeFromBottom
        cachedTailVp = safeVp
        cachedTailEpoch = layoutEpoch
        return result
    }

    /**
     * Renders only the leading entries needed to cover `[scrollTop, scrollTop + viewportHeight)`.
     */
    internal fun headViewport(width: Int, scrollTop: Int, viewportHeight: Int): ViewportSlice {
        checkLayoutEpoch(width)
        val safeVp = viewportHeight.coerceAtLeast(1)
        val safeTop = scrollTop.coerceAtLeast(0)
        val existingHead = cachedHeadSlice
        if (existingHead != null &&
            cachedHeadWidth == width &&
            cachedHeadTop == safeTop &&
            cachedHeadVp == safeVp &&
            cachedHeadEpoch == layoutEpoch
        ) {
            return existingHead
        }
        if (entries.isEmpty()) {
            return ViewportSlice(emptyList(), contentHeight = 0, scrollTop = 0, linesFromBottom = 0)
        }
        if (exactValid || (entries.size <= LAZY_ENTRY_THRESHOLD && estimatedTotalHeight <= safeVp * 4)) {
            val all = scrollLines(width)
            val total = all.size
            val maxTop = (total - safeVp).coerceAtLeast(0)
            val top = safeTop.coerceIn(0, maxTop)
            val end = (top + safeVp).coerceAtMost(total)
            val slice = sliceExactRange(top, end)
            return ViewportSlice(slice, total, top, (maxTop - top).coerceAtLeast(0)).also {
                cachedHeadSlice = it
                cachedHeadWidth = width
                cachedHeadTop = safeTop
                cachedHeadVp = safeVp
                cachedHeadEpoch = layoutEpoch
            }
        }

        val targetEnd = safeTop.toLong() + safeVp.toLong()
        val slice = ArrayList<String>(safeVp)
        var offset = 0
        var idx = 0
        while (idx < entries.size && offset.toLong() < targetEnd) {
            val entry = entries[idx]
            val seg = ensureMeasured(entry, width)
            val segEnd = offset + seg.size
            entry.end = segEnd
            if (segEnd > safeTop && offset.toLong() < targetEnd) {
                val from = (safeTop - offset).coerceAtLeast(0)
                val to = (targetEnd - offset.toLong()).coerceAtMost(seg.size.toLong()).toInt()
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
        ).also {
            cachedHeadSlice = it
            cachedHeadWidth = width
            cachedHeadTop = safeTop
            cachedHeadVp = safeVp
            cachedHeadEpoch = layoutEpoch
        }
    }

    private companion object {
        const val LAZY_ENTRY_THRESHOLD: Int = 128
    }
}
