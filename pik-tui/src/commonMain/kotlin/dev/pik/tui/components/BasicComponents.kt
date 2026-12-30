package dev.pik.tui.components

import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.LayoutNode
import dev.pik.tui.core.LayoutProvider
import dev.pik.tui.core.StackAlign
import dev.pik.tui.core.StackDirection
import dev.pik.tui.core.StackEntry
import dev.pik.tui.core.allocateStackSizes
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.SEGMENT_RESET
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi

public enum class BorderStyle {
    NONE,
    SQUARE,
    ROUNDED,
    HORIZON,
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
    private var cachedBgFn: ((String) -> String)? = null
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
        val currentBg = bgFn
        val existing = cachedLines
        if (cachedWidth == width && cachedBgFn === currentBg && existing != null && (cachedText === text || cachedText == text)) {
            return existing
        }
        if (text.isBlank()) {
            cachedWidth = width
            cachedText = text
            cachedBgFn = currentBg
            cachedLines = emptyList()
            return emptyList()
        }
        val safePadX = paddingX.coerceAtLeast(0)
        val safePadY = paddingY.coerceAtLeast(0)
        val innerW = (width - safePadX * 2).coerceAtLeast(1)
        val wrapped = wrapTextWithAnsi(text, innerW)
        val padLeft = if (safePadX == 0) "" else " ".repeat(safePadX)
        val out = ArrayList<String>(wrapped.size + safePadY * 2)
        val emptyLine = if (currentBg != null) currentBg.invoke(padToWidth("", width)) else ""
        repeat(safePadY) { out += emptyLine }
        for (line in wrapped) {
            val prefixed = if (padLeft.isEmpty()) line else padLeft + line
            out += if (currentBg != null) currentBg.invoke(padToWidth(prefixed, width)) else prefixed
        }
        repeat(safePadY) { out += emptyLine }
        cachedWidth = width
        cachedText = text
        cachedBgFn = currentBg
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
        val safePadX = paddingX.coerceAtLeast(0)
        val safePadY = paddingY.coerceAtLeast(0)
        val innerW = (width - safePadX * 2).coerceAtLeast(1)
        val trunc = truncateToWidth(firstLine, innerW, pad = false)
        val line = if (safePadX == 0) trunc else " ".repeat(safePadX) + trunc
        val out = ArrayList<String>(1 + safePadY * 2)
        repeat(safePadY) { out += "" }
        out += line
        repeat(safePadY) { out += "" }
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
    public var topBorderFn: ((width: Int, titleLeft: String?, titleRight: String?) -> String)? = null,
    public var bottomBorderFn: ((width: Int) -> String)? = null,
) : Container() {
    private var cachedWidth: Int = -1
    private var cachedBordered: Boolean = false
    private var cachedBorderStyle: BorderStyle = BorderStyle.SQUARE
    private var cachedTitle: String? = null
    private var cachedTitleRight: String? = null
    private var cachedBgFn: ((String) -> String)? = null
    private var cachedBorderColorFn: ((String) -> String)? = null
    private var cachedTopBorderFn: ((width: Int, titleLeft: String?, titleRight: String?) -> String)? = null
    private var cachedBottomBorderFn: ((width: Int) -> String)? = null
    private var cachedChildLines: List<String>? = null
    private var cachedOut: List<String>? = null
    private var cachedTopLine: String? = null
    private var cachedBottomLine: String? = null
    private var cachedPadLine: String? = null
    private var cachedRowIn: Array<String?> = emptyArray()
    private var cachedRowOut: Array<String?> = emptyArray()
    private val rowIdKey: Array<String?> = arrayOfNulls(64)
    private val rowIdVal: Array<String?> = arrayOfNulls(64)

    override fun invalidate() {
        super.invalidate()
        cachedWidth = -1
        cachedChildLines = null
        cachedOut = null
        cachedTopLine = null
        cachedBottomLine = null
        cachedPadLine = null
        cachedRowIn = emptyArray()
        cachedRowOut = emptyArray()
        for (i in rowIdKey.indices) {
            rowIdKey[i] = null
            rowIdVal[i] = null
        }
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(0)
        val curBordered = bordered && borderStyle != BorderStyle.NONE && safeW >= 2
        val curStyle = borderStyle
        val curTitle = title
        val curTitleRight = titleRight
        val curBgFn = bgFn
        val curBorderColorFn = borderColorFn
        val curTopBorderFn = topBorderFn
        val curBottomBorderFn = bottomBorderFn
        val hasVerticalWalls = curBordered && curStyle != BorderStyle.HORIZON
        val borderCols = if (hasVerticalWalls) 2 else 0
        val safePadX = if (safeW > borderCols + 1) {
            paddingX.coerceIn(0, ((safeW - borderCols - 1) / 2).coerceAtLeast(0))
        } else {
            0
        }
        val effectiveInnerW = (safeW - borderCols - safePadX * 2).coerceAtLeast(0)
        val childLines = super.render(effectiveInnerW.coerceAtLeast(1))

        val sameLayout = cachedWidth == safeW &&
            cachedBordered == curBordered &&
            cachedBorderStyle == curStyle &&
            cachedBgFn === curBgFn &&
            cachedBorderColorFn === curBorderColorFn &&
            cachedTopBorderFn === curTopBorderFn &&
            cachedBottomBorderFn === curBottomBorderFn
        val sameHeader = sameLayout && cachedTitle == curTitle && cachedTitleRight == curTitleRight
        val prevOut = cachedOut
        val prevChildren = cachedChildLines
        if (prevOut != null && prevChildren != null && sameHeader && sameLineRefs(prevChildren, childLines)) {
            return prevOut
        }

        val out = ArrayList<String>(childLines.size + paddingY * 2 + if (curBordered) 2 else 0)
        val tl = when (curStyle) {
            BorderStyle.ROUNDED -> "╭"
            BorderStyle.HORIZON -> "─"
            else -> "┌"
        }
        val tr = when (curStyle) {
            BorderStyle.ROUNDED -> "╮"
            BorderStyle.HORIZON -> "─"
            else -> "┐"
        }
        val bl = when (curStyle) {
            BorderStyle.ROUNDED -> "╰"
            BorderStyle.HORIZON -> "─"
            else -> "└"
        }
        val br = when (curStyle) {
            BorderStyle.ROUNDED -> "╯"
            BorderStyle.HORIZON -> "─"
            else -> "┘"
        }

        if (curBordered) {
            val topLine = if (sameHeader && cachedTopLine != null) {
                cachedTopLine!!
            } else {
                val customTop = topBorderFn?.invoke(safeW, curTitle, curTitleRight)
                val top = customTop ?: run {
                    val topInner = (safeW - 2).coerceAtLeast(0)
                    formatBoxTopBorder(
                        tl = tl,
                        tr = tr,
                        innerCols = topInner,
                        titleLeft = curTitle,
                        titleRight = curTitleRight,
                        borderColorFn = curBorderColorFn,
                    )
                }
                truncateToWidth(top, safeW, ellipsis = "").also { cachedTopLine = it }
            }
            out += topLine
        } else {
            cachedTopLine = null
        }

        val leftPad = if (safePadX > 0) " ".repeat(safePadX) else ""
        val rightPad = leftPad
        val vBar = if (hasVerticalWalls) (curBorderColorFn?.invoke("│") ?: "│") else ""
        val exactWidth = !hasVerticalWalls && (effectiveInnerW + safePadX * 2 == safeW)

        val padLine: String? = if (paddingY > 0) {
            if (sameLayout && cachedPadLine != null) {
                cachedPadLine!!
            } else {
                val blankInner = " ".repeat((safeW - borderCols).coerceAtLeast(0))
                val row = curBgFn?.invoke(blankInner) ?: blankInner
                (if (hasVerticalWalls) "$vBar$row$vBar" else row).also { cachedPadLine = it }
            }
        } else {
            null
        }
        if (padLine != null) repeat(paddingY) { out += padLine }

        if (!sameLayout) {
            for (i in rowIdKey.indices) {
                rowIdKey[i] = null
                rowIdVal[i] = null
            }
        }
        val prevIn = if (sameLayout) cachedRowIn else emptyArray()
        val prevRowOut = if (sameLayout) cachedRowOut else emptyArray()
        val nextIn = arrayOfNulls<String>(childLines.size)
        val nextRowOut = arrayOfNulls<String>(childLines.size)
        for (idx in childLines.indices) {
            val line = childLines[idx]
            val slot = if (line.isEmpty()) 0 else {
                val len = line.length
                val h = (len * 31) xor (line[0].code * 17) xor (line[len ushr 1].code * 7) xor line[len - 1].code
                (h xor (h ushr 6)) and 63
            }
            val reused = when {
                idx < prevIn.size && prevIn[idx] === line -> prevRowOut[idx]
                idx + 1 < prevIn.size && prevIn[idx + 1] === line -> prevRowOut[idx + 1]
                idx > 0 && idx - 1 < prevIn.size && prevIn[idx - 1] === line -> prevRowOut[idx - 1]
                rowIdKey[slot] === line -> rowIdVal[slot]
                else -> null
            }
            val renderedRow = reused ?: run {
                val innerFitted = if (effectiveInnerW > 0) truncateToWidth(line, effectiveInnerW, ellipsis = "", pad = true) else ""
                val contentRow = if (safePadX == 0) innerFitted else leftPad + innerFitted + rightPad
                val styledRaw = curBgFn?.invoke(contentRow) ?: contentRow
                val styled = if (
                    hasVerticalWalls &&
                    '\u001B' in styledRaw &&
                    !styledRaw.endsWith(SEGMENT_RESET) &&
                    !styledRaw.endsWith(AnsiColors.RESET)
                ) {
                    styledRaw + SEGMENT_RESET
                } else {
                    styledRaw
                }
                when {
                    hasVerticalWalls -> "$vBar$styled$vBar"
                    exactWidth -> styled
                    else -> padToWidth(styled, safeW)
                }
            }
            rowIdKey[slot] = line
            rowIdVal[slot] = renderedRow
            nextIn[idx] = line
            nextRowOut[idx] = renderedRow
            out += renderedRow
        }

        if (padLine != null) repeat(paddingY) { out += padLine }

        if (curBordered) {
            val bottomLine = if (sameLayout && cachedBottomLine != null) {
                cachedBottomLine!!
            } else {
                val customBottom = bottomBorderFn?.invoke(safeW)
                val bottom = customBottom ?: run {
                    val raw = bl + "─".repeat((safeW - 2).coerceAtLeast(0)) + br
                    curBorderColorFn?.invoke(raw) ?: raw
                }
                truncateToWidth(bottom, safeW, ellipsis = "").also { cachedBottomLine = it }
            }
            out += bottomLine
        } else {
            cachedBottomLine = null
        }

        cachedWidth = safeW
        cachedBordered = curBordered
        cachedBorderStyle = curStyle
        cachedTitle = curTitle
        cachedTitleRight = curTitleRight
        cachedBgFn = curBgFn
        cachedBorderColorFn = curBorderColorFn
        cachedTopBorderFn = curTopBorderFn
        cachedBottomBorderFn = curBottomBorderFn
        cachedChildLines = childLines
        cachedRowIn = nextIn
        cachedRowOut = nextRowOut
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

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        val vBorderOff = if (cachedBordered) 1 else 0
        val hBorderOff = if (cachedBordered && cachedBorderStyle != BorderStyle.HORIZON) 1 else 0
        val safePadX = if (cachedWidth > hBorderOff * 2 + 1) {
            paddingX.coerceIn(0, ((cachedWidth - hBorderOff * 2 - 1) / 2).coerceAtLeast(0))
        } else {
            0
        }
        val innerRow = localRow - vBorderOff - paddingY.coerceAtLeast(0)
        val innerCol = localCol - hBorderOff - safePadX
        val singleChild = children.singleOrNull()
        if (singleChild != null) {
            return singleChild.handleMouse(event, innerRow, innerCol)
        }
        for (child in children) {
            if (child.handleMouse(event, innerRow, innerCol)) return true
        }
        return false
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
    private var cachedLayoutNode: LayoutNode? = null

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
        cachedLayoutNode = null
    }

    override fun layoutNode(): LayoutNode =
        cachedLayoutNode ?: LayoutNode.Stack(StackDirection.VERTICAL, entries.toList(), gap, align).also {
            cachedLayoutNode = it
        }

    override fun invalidate() {
        entries.forEach { it.component.invalidate() }
    }

    override fun render(width: Int): List<String> {
        val visible = entries.filter { it.visible?.invoke(width, Int.MAX_VALUE) ?: true }
        val out = mutableListOf<String>()
        for (i in visible.indices) {
            if (i > 0 && gap > 0) repeat(gap) { out += "" }
            out.addAll(visible[i].component.render(width))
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
    private var cachedLayoutNode: LayoutNode? = null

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
        cachedLayoutNode = null
    }

    override fun layoutNode(): LayoutNode =
        cachedLayoutNode ?: LayoutNode.Stack(StackDirection.HORIZONTAL, entries.toList(), gap, align).also {
            cachedLayoutNode = it
        }

    override fun invalidate() {
        entries.forEach { it.component.invalidate() }
    }

    override fun render(width: Int): List<String> {
        val visible = entries.filter { it.visible?.invoke(width, Int.MAX_VALUE) ?: true }
        if (visible.isEmpty()) return emptyList()
        val intrinsics = visible.map { it.basis ?: (width / visible.size).coerceAtLeast(1) }
        val widths = allocateStackSizes(visible, intrinsics, width, gap)
        val colRenders = visible.mapIndexed { idx, e ->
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
            for (i in visible.indices) {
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
    public var showScrollbar: Boolean = false,
    public var scrollbarTrackStyle: (String) -> String = { AnsiColors.dim(it) },
    public var scrollbarThumbStyle: (String) -> String = { it },
    public var emptyRowStyle: ((width: Int) -> String)? = null,
) : LayoutProvider {
    internal enum class ScrollAnchorMode {
        END,
        FROM_BOTTOM,
        TOP,
        ABSOLUTE,
    }

    private var scrollTop: Int = 0
    private var lastContentHeight: Int = 0
    private var lastViewportHeight: Int = 1
    private var followingEnd: Boolean = (follow == ScrollFollow.END)
    internal var anchorMode: ScrollAnchorMode = if (follow == ScrollFollow.END) ScrollAnchorMode.END else ScrollAnchorMode.TOP
        private set
    internal var anchorLinesFromBottom: Int = 0
        private set
    private var pendingAbsoluteTop: Int? = null
    internal val currentPendingAbsoluteTop: Int? get() = pendingAbsoluteTop

    public fun getScrollTop(): Int = scrollTop

    public fun isFollowingEnd(): Boolean = followingEnd

    public fun getContentHeight(): Int = lastContentHeight

    public fun getViewportHeight(): Int = lastViewportHeight

    public fun getLinesBelowViewport(): Int = (lastContentHeight - (scrollTop + lastViewportHeight)).coerceAtLeast(0)

    public fun scrollTo(top: Int) {
        if (top <= 0) {
            scrollToStart()
            return
        }
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        val clamped = top.coerceIn(0, maxTop)
        val atEnd = follow == ScrollFollow.END && clamped >= maxTop && lastContentHeight > 0
        anchorMode = if (atEnd) ScrollAnchorMode.END else ScrollAnchorMode.ABSOLUTE
        pendingAbsoluteTop = if (atEnd) null else top
        scrollTop = clamped
        anchorLinesFromBottom = if (atEnd) 0 else (maxTop - clamped).coerceAtLeast(0)
        followingEnd = atEnd
    }

    public fun scrollBy(delta: Int): Int {
        val before = scrollTop
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        if (follow == ScrollFollow.END && (anchorMode == ScrollAnchorMode.END || anchorMode == ScrollAnchorMode.FROM_BOTTOM)) {
            val nextFromBottom = (anchorLinesFromBottom - delta).coerceIn(0, maxTop)
            if (nextFromBottom == 0) {
                scrollToEnd()
            } else {
                anchorMode = ScrollAnchorMode.FROM_BOTTOM
                anchorLinesFromBottom = nextFromBottom
                pendingAbsoluteTop = null
                scrollTop = (maxTop - nextFromBottom).coerceAtLeast(0)
                followingEnd = false
            }
        } else {
            val nextTop = (scrollTop + delta).coerceIn(0, maxTop)
            if (follow == ScrollFollow.END && nextTop >= maxTop && delta > 0) {
                scrollToEnd()
            } else if (nextTop == 0) {
                scrollToStart()
            } else {
                anchorMode = ScrollAnchorMode.ABSOLUTE
                pendingAbsoluteTop = nextTop
                scrollTop = nextTop
                anchorLinesFromBottom = (maxTop - nextTop).coerceAtLeast(0)
                followingEnd = false
            }
        }
        return delta - (scrollTop - before)
    }

    public fun scrollToStart() {
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        anchorMode = ScrollAnchorMode.TOP
        pendingAbsoluteTop = null
        scrollTop = 0
        anchorLinesFromBottom = maxTop
        followingEnd = follow == ScrollFollow.END && maxTop == 0 && lastContentHeight > 0
    }

    public fun scrollToEnd() {
        val maxTop = (lastContentHeight - lastViewportHeight).coerceAtLeast(0)
        if (follow == ScrollFollow.END) {
            anchorMode = ScrollAnchorMode.END
            anchorLinesFromBottom = 0
            pendingAbsoluteTop = null
            scrollTop = maxTop
            followingEnd = true
        } else {
            anchorMode = ScrollAnchorMode.ABSOLUTE
            anchorLinesFromBottom = 0
            pendingAbsoluteTop = if (lastContentHeight == 0) Int.MAX_VALUE else maxTop
            scrollTop = maxTop
            followingEnd = false
        }
    }

    internal fun restorePendingAbsoluteTop(top: Int?) {
        if (top != null && anchorMode == ScrollAnchorMode.ABSOLUTE) {
            pendingAbsoluteTop = top
        }
    }

    internal fun applyWindowMetrics(
        contentH: Int,
        viewH: Int,
        resolvedScrollTop: Int,
        resolvedFromBottom: Int,
    ) {
        lastContentHeight = contentH
        lastViewportHeight = viewH.coerceAtLeast(1)
        scrollTop = resolvedScrollTop.coerceAtLeast(0)
        anchorLinesFromBottom = resolvedFromBottom.coerceAtLeast(0)
        pendingAbsoluteTop = null
        if (follow == ScrollFollow.END &&
            anchorMode == ScrollAnchorMode.ABSOLUTE &&
            anchorLinesFromBottom == 0 &&
            contentH > 0
        ) {
            anchorMode = ScrollAnchorMode.END
        }
        followingEnd = follow == ScrollFollow.END &&
            (anchorMode == ScrollAnchorMode.END || (anchorMode == ScrollAnchorMode.FROM_BOTTOM && anchorLinesFromBottom == 0))
    }

    override fun layoutNode(): LayoutNode = LayoutNode.Scroll(
        child = child,
        scrollOffsetProvider = { scrollTop },
        onLayoutUpdate = { contentH, viewH ->
            lastContentHeight = contentH
            lastViewportHeight = viewH.coerceAtLeast(1)
            val maxTop = (contentH - lastViewportHeight).coerceAtLeast(0)
            val pending = pendingAbsoluteTop
            pendingAbsoluteTop = null
            when {
                followingEnd && follow == ScrollFollow.END -> {
                    scrollTop = maxTop
                    anchorLinesFromBottom = 0
                    anchorMode = ScrollAnchorMode.END
                }
                anchorMode == ScrollAnchorMode.FROM_BOTTOM -> {
                    anchorLinesFromBottom = anchorLinesFromBottom.coerceIn(0, maxTop)
                    scrollTop = (maxTop - anchorLinesFromBottom).coerceAtLeast(0)
                }
                pending != null -> {
                    scrollTop = pending.coerceIn(0, maxTop)
                    anchorLinesFromBottom = (maxTop - scrollTop).coerceAtLeast(0)
                    followingEnd = follow == ScrollFollow.END && scrollTop >= maxTop
                    if (followingEnd) anchorMode = ScrollAnchorMode.END
                }
                else -> {
                    scrollTop = scrollTop.coerceIn(0, maxTop)
                    anchorLinesFromBottom = (maxTop - scrollTop).coerceAtLeast(0)
                }
            }
            scrollTop
        },
        scrollView = this,
    )

    override fun invalidate() {
        child.invalidate()
    }

    override fun render(width: Int): List<String> = child.render(width)
}
