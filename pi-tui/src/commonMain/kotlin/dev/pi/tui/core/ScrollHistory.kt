package dev.pi.tui.core

/**
 * Append-only transcript. Each child must have a stable, unique key (normally object identity).
 * Call [changed] after mutating a child. Use a regular [Container] for self-updating components.
 * Only scroll layout uses the index, so a normal render always returns a standalone list.
 */
public class ScrollHistory(private val version: () -> Long = { 0L }) : Component {
    private class Entry(val child: Component) {
        var lines: List<String> = emptyList()
        var end = 0
        var dirty = true
    }

    private val entries = ArrayList<Entry>()
    private val positions = HashMap<Component, Int>()
    private var dirtyFrom = 0
    private var lastWidth = -1
    private var lastVersion = version()

    public fun addChild(component: Component) {
        require(component !in positions) { "Duplicate transcript component" }
        positions[component] = entries.size
        entries.add(Entry(component))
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
    }

    override fun invalidate() {
        dirtyFrom = 0
        for (entry in entries) {
            entry.dirty = true
            entry.child.invalidate()
        }
    }

    override fun render(width: Int): List<String> = entries.flatMap { it.child.render(width) }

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
        val currentVersion = version()
        if (lastVersion != currentVersion) invalidate()
        val resized = lastWidth != width
        val start = if (resized) 0 else dirtyFrom
        var end = if (start == 0) 0 else entries[start - 1].end
        for (i in start until entries.size) {
            val entry = entries[i]
            if (resized || entry.dirty) {
                entry.lines = entry.child.render(width)
                entry.dirty = false
            }
            end += entry.lines.size
            entry.end = end
        }
        dirtyFrom = entries.size
        lastWidth = width
        lastVersion = currentVersion
        return rows
    }
}
