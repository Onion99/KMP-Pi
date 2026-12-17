package dev.pi.tui.core

/**
 * Core renderable UI building block (mirrors TS `@earendil-works/pi-tui` `Component`).
 */
public interface Component {
    public val wantsKeyRelease: Boolean get() = false
    public val capturesViewportInput: Boolean get() = false

    public fun render(width: Int): List<String>
    public fun handleInput(data: String) {}
    public fun invalidate() {}
}

/**
 * Implemented by interactive components that show a cursor/focus indicator when active.
 */
public interface Focusable {
    public var focused: Boolean
}

/**
 * Vertical container composing child [Component]s sequentially.
 */
public open class Container : Component {
    private val _children = mutableListOf<Component>()
    public val children: List<Component> get() = _children

    public fun addChild(component: Component) {
        _children += component
    }

    public fun removeChild(component: Component) {
        _children.remove(component)
    }

    public fun clear() {
        _children.clear()
    }

    override fun invalidate() {
        for (child in _children) child.invalidate()
    }

    override fun render(width: Int): List<String> {
        val count = _children.size
        if (count == 0) return emptyList()
        if (count == 1) return _children[0].render(width)
        val chunks = ArrayList<List<String>>(count)
        var total = 0
        for (i in 0 until count) {
            val rendered = _children[i].render(width)
            if (rendered.isNotEmpty()) {
                chunks.add(rendered)
                total += rendered.size
            }
        }
        if (total == 0) return emptyList()
        if (chunks.size == 1) return chunks[0]
        val lines = ArrayList<String>(total)
        for (i in chunks.indices) {
            lines.addAll(chunks[i])
        }
        return lines
    }
}
