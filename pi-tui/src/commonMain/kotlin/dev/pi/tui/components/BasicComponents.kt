package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.core.Container
import dev.pi.tui.core.LayoutNode
import dev.pi.tui.core.LayoutProvider
import dev.pi.tui.core.StackAlign
import dev.pi.tui.core.StackDirection
import dev.pi.tui.core.StackEntry
import dev.pi.tui.core.allocateStackSizes
import dev.pi.tui.util.SEGMENT_RESET
import dev.pi.tui.util.padToWidth
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import dev.pi.tui.util.wrapTextWithAnsi

public enum class BorderStyle {
    NONE,
    SQUARE,
    ROUNDED,
}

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
        val existing = cachedLines
        if (cachedWidth == width && existing != null && (cachedText === text || cachedText == text)) {
            return existing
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

    private var cachedWidth: Int = -1
    private var cachedText: String? = null
    private var cachedLines: List<String>? = null

    public fun setText(newText: String) {
        if (text != newText) {
            text = newText
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val existing = cachedLines
        if (cachedWidth == width && existing != null && (cachedText === text || cachedText == text)) {
            return existing
        }
        val firstLine = text.substringBefore('\n')
        val innerW = (width - paddingX * 2).coerceAtLeast(1)
        val trunc = truncateToWidth(firstLine, innerW, pad = paddingX == 0)
        val line = if (paddingX == 0) trunc else padToWidth(" ".repeat(paddingX) + trunc, width)
        val out = ArrayList<String>(1 + paddingY * 2)
        repeat(paddingY) { out += "" }
        out += line
        repeat(paddingY) { out += "" }
        cachedWidth = width
        cachedText = text
        cachedLines = out
        return out
    }
}

/**
 * Emits [lines] empty blank rows.
 */
public class Spacer(
    private var lines: Int = 1,
) : Component {
    private var cachedLines: List<String> = List(lines.coerceAtLeast(0)) { "" }

    public fun setLines(n: Int) {
        val clamped = n.coerceAtLeast(0)
        if (lines != clamped) {
            lines = clamped
            cachedLines = List(clamped) { "" }
        }
    }

    override fun render(width: Int): List<String> = cachedLines
}

/**
 * Padded container with optional background styling or square/rounded border with embedded title.
 */
public class Box(
    public val paddingX: Int = 1,
    public val paddingY: Int = 0,
    public var bgFn: ((String) -> String)? = null,
    public var borderColorFn: ((String) -> String)? = null,
    public var bordered: Boolean = false,
    public var borderStyle: BorderStyle = BorderStyle.SQUARE,
    public var title: String? = null,
    public var titleRight: String? = null,
) : Container() {
    private var cachedWidth: Int = -1
    private var cachedBordered: Boolean = false
    private var cachedBorderStyle: BorderStyle = BorderStyle.SQUARE
    private var cachedTitle: String? = null
    private var cachedTitleRight: String? = null
    private var cachedBgFn: ((String) -> String)? = null
    private var cachedBorderColorFn: ((String) -> String)? = null
    private var cachedChildLines: List<String>? = null
    private var cachedOut: List<String>? = null

    override fun invalidate() {
        super.invalidate()
        cachedWidth = -1
        cachedChildLines = null
        cachedOut = null
    }

    override fun render(width: Int): List<String> {
        val curBordered = bordered && borderStyle != BorderStyle.NONE
        val curStyle = borderStyle
        val curTitle = title
        val curTitleRight = titleRight
        val curBgFn = bgFn
        val curBorderColorFn = borderColorFn
        val borderCols = if (curBordered) 2 else 0
        val innerW = (width - paddingX * 2 - borderCols).coerceAtLeast(1)
        val childLines = super.render(innerW)

        val prevOut = cachedOut
        val prevChildren = cachedChildLines
        if (prevOut != null &&
            prevChildren != null &&
            cachedWidth == width &&
            cachedBordered == curBordered &&
            cachedBorderStyle == curStyle &&
            cachedTitle == curTitle &&
            cachedTitleRight == curTitleRight &&
            cachedBgFn === curBgFn &&
            cachedBorderColorFn === curBorderColorFn &&
            sameLineRefs(prevChildren, childLines)
        ) {
            return prevOut
        }

        val out = ArrayList<String>(childLines.size + paddingY * 2 + borderCols)
        val tl = if (curStyle == BorderStyle.ROUNDED) "╭" else "┌"
        val tr = if (curStyle == BorderStyle.ROUNDED) "╮" else "┐"
        val bl = if (curStyle == BorderStyle.ROUNDED) "╰" else "└"
        val br = if (curStyle == BorderStyle.ROUNDED) "╯" else "┘"

        if (curBordered) {
            val topInner = (width - 2).coerceAtLeast(0)
            val top = formatBoxTopBorder(
                tl = tl,
                tr = tr,
                innerCols = topInner,
                titleLeft = curTitle,
                titleRight = curTitleRight,
                borderColorFn = curBorderColorFn,
            )
            out += truncateToWidth(top, width, ellipsis = "")
        }

        val safePadX = paddingX.coerceAtLeast(0)
        val leftPad = " ".repeat(safePadX)
        val rightPad = leftPad
        val vBar = if (curBordered) (curBorderColorFn?.invoke("│") ?: "│") else ""
        val blankInner = " ".repeat((width - borderCols).coerceAtLeast(0))
        val exactWidth = !curBordered && (innerW + safePadX * 2 == width)

        repeat(paddingY) {
            val row = curBgFn?.invoke(blankInner) ?: blankInner
            out += if (curBordered) "$vBar$row$vBar" else row
        }

        for (line in childLines) {
            val innerFitted = truncateToWidth(line, innerW, ellipsis = "", pad = true)
            val contentRow = if (safePadX == 0) innerFitted else leftPad + innerFitted + rightPad
            val styled = curBgFn?.invoke(contentRow) ?: contentRow
            out += when {
                curBordered -> "$vBar$styled$vBar"
                exactWidth -> styled
                else -> padToWidth(styled, width)
            }
        }

        repeat(paddingY) {
            val row = curBgFn?.invoke(blankInner) ?: blankInner
            out += if (curBordered) "$vBar$row$vBar" else row
        }

        if (curBordered) {
            val bottom = bl + "─".repeat((width - 2).coerceAtLeast(0)) + br
            out += curBorderColorFn?.invoke(bottom) ?: bottom
        }

        cachedWidth = width
        cachedBordered = curBordered
        cachedBorderStyle = curStyle
        cachedTitle = curTitle
        cachedTitleRight = curTitleRight
        cachedBgFn = curBgFn
        cachedBorderColorFn = curBorderColorFn
        cachedChildLines = childLines
        cachedOut = out
        return out
    }

    private fun formatBoxTopBorder(
        tl: String,
        tr: String,
        innerCols: Int,
        titleLeft: String?,
        titleRight: String?,
        borderColorFn: ((String) -> String)?,
    ): String {
        fun style(s: String): String = borderColorFn?.invoke(s) ?: s
        if (titleLeft.isNullOrBlank() && titleRight.isNullOrBlank()) {
            return style(tl + "─".repeat(innerCols) + tr)
        }
        val lPart = if (!titleLeft.isNullOrBlank()) " $titleLeft " else ""
        val rPart = if (!titleRight.isNullOrBlank()) " $titleRight " else ""
        val lW = visibleWidth(lPart)
        val rW = visibleWidth(rPart)
        if (lW + rW + 2 <= innerCols) {
            val mid = (innerCols - 2 - lW - rW).coerceAtLeast(0)
            return style("${tl}─") + lPart + style("─".repeat(mid)) + rPart + style("─$tr")
        }
        if (lPart.isNotEmpty() && innerCols >= 4) {
            val clipped = truncateToWidth(lPart, (innerCols - 2).coerceAtLeast(1))
            val rem = (innerCols - 1 - visibleWidth(clipped)).coerceAtLeast(0)
            return style("${tl}─") + clipped + style("─".repeat(rem) + tr)
        }
        return style(tl + "─".repeat(innerCols) + tr)
    }

    private fun sameLineRefs(a: List<String>, b: List<String>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i] !== b[i]) return false
        }
        return true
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
        visible: ((width: Int, height: Int) -> Boolean)? = null,
    ) {
        entries += StackEntry(component, basis, grow, shrink, minSize, maxSize, visible)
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
        visible: ((width: Int, height: Int) -> Boolean)? = null,
    ) {
        entries += StackEntry(component, basis, grow, shrink, minSize, maxSize, visible)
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
        if (maxRows == 0) return emptyList()
        val safeGap = gap.coerceAtLeast(0)
        val gapStr = if (safeGap > 0) " ".repeat(safeGap) else ""
        val out = ArrayList<String>(maxRows)
        for (r in 0 until maxRows) {
            val sb = StringBuilder(width + 24)
            var writtenW = 0
            var emittedCols = 0
            for (i in entries.indices) {
                val w = widths[i]
                if (w <= 0) continue
                if (emittedCols > 0 && safeGap > 0) {
                    val gapTake = (width - writtenW).coerceIn(0, safeGap)
                    if (gapTake > 0) {
                        sb.append(gapStr, 0, gapTake)
                        writtenW += gapTake
                    }
                }
                val availW = (width - writtenW).coerceAtLeast(0)
                if (availW <= 0) break
                val targetW = w.coerceAtMost(availW)
                val colLines = colRenders[i]
                val rawCell = if (r < colLines.size) colLines[r] else ""
                val fitted = truncateToWidth(rawCell, targetW, ellipsis = "", pad = true)
                sb.append(fitted)
                if ('\u001B' in fitted) sb.append(SEGMENT_RESET)
                writtenW += targetW
                emittedCols++
            }
            if (writtenW < width) {
                sb.append(" ".repeat(width - writtenW))
            }
            out += sb.toString()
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

    public fun isFollowingEnd(): Boolean = followingEnd

    public fun getContentHeight(): Int = lastContentHeight

    public fun getViewportHeight(): Int = lastViewportHeight

    public fun getLinesBelowViewport(): Int = (lastContentHeight - (scrollTop + lastViewportHeight)).coerceAtLeast(0)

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
