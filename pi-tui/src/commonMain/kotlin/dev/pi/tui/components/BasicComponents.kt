package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.core.Container
import dev.pi.tui.core.LayoutNode
import dev.pi.tui.core.LayoutProvider
import dev.pi.tui.core.StackAlign
import dev.pi.tui.core.StackDirection
import dev.pi.tui.core.StackEntry
import dev.pi.tui.core.allocateStackSizes
import dev.pi.tui.util.compositeTuiLine
import dev.pi.tui.util.padToWidth
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.wrapTextWithAnsi

/**
 * Multi-line ANSI-aware word-wrapped text component with padding and optional background styling.
 */
public open class Text(
    text: String = "",
    public val paddingX: Int = 0,
    public val paddingY: Int = 0,
    public var bgFn: ((String) -> String)? = null,
) : Component {
    public var text: String = text
        private set

    private var cachedWidth: Int = -1
    private var cachedText: String? = null
    private var cachedLines: List<String>? = null

    public fun setText(newText: String) {
        if (text != newText) {
            text = newText
            invalidate()
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (cachedWidth == width && cachedText == text && cachedLines != null) {
            return cachedLines!!
        }
        if (text.isBlank()) {
            cachedWidth = width
            cachedText = text
            cachedLines = emptyList()
            return emptyList()
        }
        val innerW = (width - paddingX * 2).coerceAtLeast(1)
        val wrapped = wrapTextWithAnsi(text, innerW)
        val padLeft = " ".repeat(paddingX.coerceAtLeast(0))
        val out = mutableListOf<String>()
        val emptyLine = padToWidth("", width).let { bgFn?.invoke(it) ?: it }
        repeat(paddingY) { out += emptyLine }
        for (line in wrapped) {
            val padded = padToWidth(padLeft + line, width)
            out += bgFn?.invoke(padded) ?: padded
        }
        repeat(paddingY) { out += emptyLine }
        cachedWidth = width
        cachedText = text
        cachedLines = out
        return out
    }
}

/**
 * Single-line truncated text component.
 */
public class TruncatedText(
    text: String = "",
    public val paddingX: Int = 0,
    public val paddingY: Int = 0,
) : Component {
    public var text: String = text
        private set

    public fun setText(newText: String) {
        text = newText
    }

    override fun render(width: Int): List<String> {
        val firstLine = text.substringBefore('\n')
        val innerW = (width - paddingX * 2).coerceAtLeast(1)
        val trunc = truncateToWidth(firstLine, innerW)
        val line = padToWidth(" ".repeat(paddingX) + trunc, width)
        val out = mutableListOf<String>()
        repeat(paddingY) { out += "" }
        out += line
        repeat(paddingY) { out += "" }
        return out
    }
}

/**
 * Emits [lines] empty blank rows.
 */
public class Spacer(
    private var lines: Int = 1,
) : Component {
    public fun setLines(n: Int) {
        lines = n.coerceAtLeast(0)
    }

    override fun render(width: Int): List<String> = List(lines) { "" }
}

/**
 * Padded container with optional background styling or border.
 */
public class Box(
    public val paddingX: Int = 1,
    public val paddingY: Int = 0,
    public var bgFn: ((String) -> String)? = null,
    public var borderColorFn: ((String) -> String)? = null,
    public var bordered: Boolean = false,
) : Container() {
    override fun render(width: Int): List<String> {
        val borderCols = if (bordered) 2 else 0
        val innerW = (width - paddingX * 2 - borderCols).coerceAtLeast(1)
        val childLines = super.render(innerW)
        val out = mutableListOf<String>()

        if (bordered) {
            val top = "┌" + "─".repeat((width - 2).coerceAtLeast(0)) + "┐"
            out += borderColorFn?.invoke(top) ?: top
        }

        val leftPad = " ".repeat(paddingX.coerceAtLeast(0))
        val rightPad = " ".repeat(paddingX.coerceAtLeast(0))
        val vBar = if (bordered) (borderColorFn?.invoke("│") ?: "│") else ""
        val blankInner = " ".repeat((width - borderCols).coerceAtLeast(0))

        repeat(paddingY) {
            val row = bgFn?.invoke(blankInner) ?: blankInner
            out += if (bordered) "$vBar$row$vBar" else row
        }

        for (line in childLines) {
            val innerFitted = padToWidth(truncateToWidth(line, innerW, ellipsis = ""), innerW)
            val contentRow = leftPad + innerFitted + rightPad
            val styled = bgFn?.invoke(contentRow) ?: contentRow
            out += if (bordered) "$vBar$styled$vBar" else padToWidth(styled, width)
        }

        repeat(paddingY) {
            val row = bgFn?.invoke(blankInner) ?: blankInner
            out += if (bordered) "$vBar$row$vBar" else row
        }

        if (bordered) {
            val bottom = "└" + "─".repeat((width - 2).coerceAtLeast(0)) + "┘"
            out += borderColorFn?.invoke(bottom) ?: bottom
        }
        return out
    }
}

/**
 * Vertical flex stack implementing [LayoutProvider] for fullscreen mode and linear fallback for regular mode.
 */
public class VStack(
    private val entries: MutableList<StackEntry> = mutableListOf(),
    public val gap: Int = 0,
    public val align: StackAlign = StackAlign.STRETCH,
) : LayoutProvider {
    public fun add(
        component: Component,
        basis: Int? = null,
        grow: Double = 0.0,
        shrink: Double = 1.0,
        minSize: Int = 0,
        maxSize: Int = Int.MAX_VALUE,
    ) {
        entries += StackEntry(component, basis, grow, shrink, minSize, maxSize)
    }

    override fun layoutNode(): LayoutNode =
        LayoutNode.Stack(StackDirection.VERTICAL, entries.toList(), gap, align)

    override fun invalidate() {
        entries.forEach { it.component.invalidate() }
    }

    override fun render(width: Int): List<String> {
        val out = mutableListOf<String>()
        for (i in entries.indices) {
            if (i > 0 && gap > 0) repeat(gap) { out += "" }
            out.addAll(entries[i].component.render(width))
        }
        return out
    }
}

/**
 * Horizontal flex stack compositing columns side by side.
 */
public class HStack(
    private val entries: MutableList<StackEntry> = mutableListOf(),
    public val gap: Int = 1,
    public val align: StackAlign = StackAlign.STRETCH,
) : LayoutProvider {
    public fun add(
        component: Component,
        basis: Int? = null,
        grow: Double = 0.0,
        shrink: Double = 1.0,
        minSize: Int = 0,
        maxSize: Int = Int.MAX_VALUE,
    ) {
        entries += StackEntry(component, basis, grow, shrink, minSize, maxSize)
    }

    override fun layoutNode(): LayoutNode =
        LayoutNode.Stack(StackDirection.HORIZONTAL, entries.toList(), gap, align)

    override fun invalidate() {
        entries.forEach { it.component.invalidate() }
    }

    override fun render(width: Int): List<String> {
        if (entries.isEmpty()) return emptyList()
        val intrinsics = entries.map { it.basis ?: (width / entries.size).coerceAtLeast(1) }
        val widths = allocateStackSizes(entries, intrinsics, width, gap)
        val colRenders = entries.mapIndexed { idx, e ->
            if (widths[idx] > 0) e.component.render(widths[idx]) else emptyList()
        }
        val maxRows = colRenders.maxOfOrNull { it.size } ?: 0
        val out = MutableList(maxRows) { " ".repeat(width) }
        var curX = 0
        for (i in entries.indices) {
            val w = widths[i]
            val colLines = colRenders[i]
            for (r in colLines.indices) {
                out[r] = compositeTuiLine(out[r], colLines[r], curX, w, width)
            }
            curX += w + gap
        }
        return out
    }
}

public enum class ScrollFollow {
    NONE,
    END,
}

/**
 * Scrollable single-child vertical viewport supporting tail-following (`follow = END`).
 */
public class ScrollView(
    public val child: Component,
    public var follow: ScrollFollow = ScrollFollow.END,
) : LayoutProvider {
    private var scrollTop: Int = 0
    private var lastContentHeight: Int = 0
    private var lastViewportHeight: Int = 1
    private var followingEnd: Boolean = (follow == ScrollFollow.END)

    public fun getScrollTop(): Int = scrollTop

    public fun scrollTo(top: Int) {
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        scrollTop = top.coerceIn(0, maxTop)
        followingEnd = follow == ScrollFollow.END && scrollTop >= maxTop
    }

    public fun scrollBy(delta: Int): Int {
        val before = scrollTop
        scrollTo(scrollTop + delta)
        return delta - (scrollTop - before)
    }

    public fun scrollToStart() {
        scrollTo(0)
    }

    public fun scrollToEnd() {
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        scrollTop = maxTop
        followingEnd = (follow == ScrollFollow.END)
    }

    override fun layoutNode(): LayoutNode = LayoutNode.Scroll(
        child = child,
        scrollOffsetProvider = { scrollTop },
        onLayoutUpdate = { contentH, viewH ->
            lastContentHeight = contentH
            lastViewportHeight = viewH.coerceAtLeast(1)
            val maxTop = (contentH - lastViewportHeight).coerceAtLeast(0)
            if (followingEnd && follow == ScrollFollow.END) {
                scrollTop = maxTop
            } else {
                scrollTop = scrollTop.coerceIn(0, maxTop)
            }
            scrollTop
        },
    )

    override fun invalidate() {
        child.invalidate()
    }

    override fun render(width: Int): List<String> = child.render(width)
}
