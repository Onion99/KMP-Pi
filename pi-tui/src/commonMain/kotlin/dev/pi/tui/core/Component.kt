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
        if (_children.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        for (child in _children) {
            lines.addAll(child.render(width))
        }
        return lines
    }
}
