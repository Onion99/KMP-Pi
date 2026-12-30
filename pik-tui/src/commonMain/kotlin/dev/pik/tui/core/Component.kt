package dev.pik.tui.core

import dev.pik.tui.input.MouseEvent

/**
 * Core renderable UI building block (mirrors TS `@earendil-works/pik-tui` `Component`).
 */
public interface Component {
    public val wantsKeyRelease: Boolean get() = false
    public val capturesViewportInput: Boolean get() = false

    public fun render(width: Int): List<String>
    public fun handleInput(data: String) {}
    /**
     * Optional mouse handler receiving [event] with 0-based coordinates local to this component's
     * rendered bounds. Returns `true` if handled.
     */
    public fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean = false
    public fun invalidate() {}
}

/**
 * Implemented by interactive components that show a cursor/focus indicator when active.
 */
public interface Focusable {
    public var focused: Boolean
}

/**
 * Optional layout-aware [Component] that receives its exact allocated viewport height
 * when painted inside a [LayoutProvider] tree (such as fullscreen split panes).
 */
public interface SizedComponent : Component {
    public fun render(width: Int, height: Int): List<String>
}

/**
 * Vertical container composing child [Component]s sequentially.
 */
public open class Container : Component {
    private val _children = mutableListOf<Component>()
    public val children: List<Component> get() = _children

    public open fun addChild(component: Component) {
        _children += component
    }

    public open fun removeChild(component: Component) {
        _children.remove(component)
    }

    public open fun clear() {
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
