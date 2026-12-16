package dev.pi.tui.util

public const val SEGMENT_RESET: String = "\u001B[0m\u001B]8;;\u0007"
public const val CURSOR_MARKER: String = "\u001B_pi:c\u0007"
public const val FAKE_CURSOR_START: String = "\u001B_pi:fc\u0007"
public const val FAKE_CURSOR_END: String = "\u001B_pi:/fc\u0007"

public data class RgbColor(val r: Int, val g: Int, val b: Int)

/**
 * ANSI SGR & OSC styling helpers (16-color, 256-color, and 24-bit truecolor).
 */
public object AnsiColors {
    public const val RESET: String = "\u001B[0m"

    public fun fg256(index: Int): String = "\u001B[38;5;${index.coerceIn(0, 255)}m"
    public fun bg256(index: Int): String = "\u001B[48;5;${index.coerceIn(0, 255)}m"
    public fun fgRgb(r: Int, g: Int, b: Int): String =
        "\u001B[38;2;${r.coerceIn(0, 255)};${g.coerceIn(0, 255)};${b.coerceIn(0, 255)}m"
    public fun bgRgb(r: Int, g: Int, b: Int): String =
        "\u001B[48;2;${r.coerceIn(0, 255)};${g.coerceIn(0, 255)};${b.coerceIn(0, 255)}m"

    public fun parseHexRgb(hex: String): RgbColor? {
        val raw = hex.trim().removePrefix("#")
        return when (raw.length) {
            3 -> {
                val r = raw[0].digitToIntOrNull(16) ?: return null
                val g = raw[1].digitToIntOrNull(16) ?: return null
                val b = raw[2].digitToIntOrNull(16) ?: return null
                RgbColor(r * 17, g * 17, b * 17)
            }
            6 -> {
                val r = raw.substring(0, 2).toIntOrNull(16) ?: return null
                val g = raw.substring(2, 4).toIntOrNull(16) ?: return null
                val b = raw.substring(4, 6).toIntOrNull(16) ?: return null
                RgbColor(r, g, b)
            }
            else -> null
        }
    }

    public fun fgHex(hex: String): String =
        parseHexRgb(hex)?.let { fgRgb(it.r, it.g, it.b) }.orEmpty()

    public fun bgHex(hex: String): String =
        parseHexRgb(hex)?.let { bgRgb(it.r, it.g, it.b) }.orEmpty()

    public fun bold(text: String): String = "\u001B[1m$text\u001B[22m"
    public fun dim(text: String): String = "\u001B[2m$text\u001B[22m"
    public fun italic(text: String): String = "\u001B[3m$text\u001B[23m"
    public fun underline(text: String): String = "\u001B[4m$text\u001B[24m"
    public fun inverse(text: String): String = "\u001B[7m$text\u001B[27m"
    public fun strikethrough(text: String): String = "\u001B[9m$text\u001B[29m"

    public fun style(
        text: String,
        fg: String? = null,
        bg: String? = null,
        bold: Boolean = false,
        dim: Boolean = false,
        italic: Boolean = false,
        underline: Boolean = false,
        strikethrough: Boolean = false,
        inverse: Boolean = false,
    ): String {
        val open = StringBuilder()
        val close = mutableListOf<String>()
        if (fg != null) { open.append(fg); close += "\u001B[39m" }
        if (bg != null) { open.append(bg); close += "\u001B[49m" }
        if (bold) { open.append("\u001B[1m"); close += "\u001B[22m" }
        if (dim) { open.append("\u001B[2m"); close += "\u001B[22m" }
        if (italic) { open.append("\u001B[3m"); close += "\u001B[23m" }
        if (underline) { open.append("\u001B[4m"); close += "\u001B[24m" }
        if (inverse) { open.append("\u001B[7m"); close += "\u001B[27m" }
        if (strikethrough) { open.append("\u001B[9m"); close += "\u001B[29m" }
        if (open.isEmpty()) return text
        return buildString(open.length + text.length + close.size * 5) {
            append(open)
            append(text)
            for (i in close.lastIndex downTo 0) append(close[i])
        }
    }

    public fun hyperlink(text: String, url: String): String =
        "\u001B]8;;$url\u0007$text\u001B]8;;\u0007"
}

/**
 * Returns the length of an ANSI CSI, OSC, or APC escape sequence starting at [pos], or `0` if none.
 */
public fun ansiCodeLength(str: String, pos: Int): Int {
    if (pos >= str.length || str[pos] != '\u001B') return 0
    if (pos + 1 >= str.length) return 0
    return when (val next = str[pos + 1]) {
        '[' -> {
            // CSI: ESC [ params final(0x40..0x7E)
            var i = pos + 2
            while (i < str.length) {
                val c = str[i].code
                if (c in 0x40..0x7E) return (i - pos) + 1
                i++
            }
            0
        }
        ']', '_' -> {
            // OSC (ESC ]) or APC (ESC _): terminated by BEL (\x07) or ST (ESC \)
            var i = pos + 2
            while (i < str.length) {
                if (str[i] == '\u0007') return (i - pos) + 1
                if (str[i] == '\u001B' && i + 1 < str.length && str[i + 1] == '\\') return (i - pos) + 2
                i++
            }
            0
        }
        else -> 0
    }
}

public fun extractAnsiCode(str: String, pos: Int): String? {
    val len = ansiCodeLength(str, pos)
    return if (len > 0) str.substring(pos, pos + len) else null
}

public fun stripAnsi(str: String): String {
    if ('\u001B' !in str) return str
    val sb = StringBuilder(str.length)
    var i = 0
    while (i < str.length) {
        val len = ansiCodeLength(str, i)
        if (len > 0) {
            i += len
        } else {
            sb.append(str[i])
            i++
        }
    }
    return sb.toString()
}

/**
 * Expands visible tabs (outside escape sequences) to 3 spaces so hardware tab stops never shift layout width.
 */
public fun normalizeTerminalOutput(str: String): String {
    if ('\t' !in str) return str
    val sb = StringBuilder(str.length + 8)
    var i = 0
    while (i < str.length) {
        val len = ansiCodeLength(str, i)
        if (len > 0) {
            sb.append(str, i, i + len)
            i += len
        } else if (str[i] == '\t') {
            sb.append("   ")
            i++
        } else {
            sb.append(str[i])
            i++
        }
    }
    return sb.toString()
}

/**
 * Computes terminal display column width of a Unicode code point (East Asian CJK/Fullwidth = 2,
 * common emoji = 2, control & combining marks = 0, standard printable = 1).
 */
public fun codePointWidth(cp: Int): Int {
    if (cp == '\t'.code) return 3
    if (cp < 0x20 || (cp in 0x7F..0x9F)) return 0
    if (isZeroWidthCodePoint(cp)) return 0
    if (isWideCodePoint(cp)) return 2
    return 1
}

private fun isZeroWidthCodePoint(cp: Int): Boolean =
    cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF ||
        cp in 0x0300..0x036F ||
        cp in 0x1AB0..0x1AFF ||
        cp in 0x1DC0..0x1DFF ||
        cp in 0x20D0..0x20FF ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFE20..0xFE2F ||
        cp in 0xE0100..0xE01EF

private fun isWideCodePoint(cp: Int): Boolean =
    cp >= 0x1100 && (
        cp <= 0x115F ||
            cp == 0x2329 || cp == 0x232A ||
            cp in 0x2E80..0x303E ||
            cp in 0x3040..0xA4CF ||
            cp in 0xAC00..0xD7A3 ||
            cp in 0xF900..0xFAFF ||
            cp in 0xFE10..0xFE19 ||
            cp in 0xFE30..0xFE6F ||
            cp in 0xFF00..0xFF60 ||
            cp in 0xFFE0..0xFFE6 ||
            cp in 0x1F300..0x1F9FF ||
            cp in 0x1FA70..0x1FAFF ||
            cp in 0x20000..0x3FFFD
        )

internal fun readCodePoint(str: String, index: Int): Pair<Int, Int> {
    val c1 = str[index]
    if (c1.isHighSurrogate() && index + 1 < str.length) {
        val c2 = str[index + 1]
        if (c2.isLowSurrogate()) {
            val cp = 0x10000 + ((c1.code - 0xD800) shl 10) + (c2.code - 0xDC00)
            return cp to 2
        }
    }
    return c1.code to 1
}

internal fun codePointStep(str: String, index: Int): Int =
    if (str[index].isHighSurrogate() && index + 1 < str.length && str[index + 1].isLowSurrogate()) 2 else 1

internal fun codePointAt(str: String, index: Int): Int {
    val c1 = str[index]
    if (c1.isHighSurrogate() && index + 1 < str.length) {
        val c2 = str[index + 1]
        if (c2.isLowSurrogate()) {
            return 0x10000 + ((c1.code - 0xD800) shl 10) + (c2.code - 0xDC00)
        }
    }
    return c1.code
}

/**
 * Computes visible terminal column width of [str], ignoring ANSI CSI/OSC/APC escape sequences.
 * Uses a zero-allocation ASCII fast path for common printable text.
 */
public fun visibleWidth(str: String): Int {
    val len = str.length
    if (len == 0) return 0
    var width = 0
    var i = 0
    while (i < len) {
        val c = str[i]
        val code = c.code
        if (code in 0x20..0x7E) {
            width++
            i++
            continue
        }
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            i += if (ansiLen > 0) ansiLen else 1
            continue
        }
        if (c == '\t') {
            width += 3
            i++
            continue
        }
        if (code < 0x20 || code in 0x7F..0x9F) {
            i++
            continue
        }
        if (c.isHighSurrogate() && i + 1 < len && str[i + 1].isLowSurrogate()) {
            val cp = 0x10000 + ((code - 0xD800) shl 10) + (str[i + 1].code - 0xDC00)
            width += codePointWidth(cp)
            i += 2
        } else {
            width += codePointWidth(code)
            i++
        }
    }
    return width
}

/**
 * Tracks active ANSI SGR formatting and OSC 8 hyperlinks across wrapped or sliced lines.
 */
public class AnsiCodeTracker {
    private var bold = false
    private var dim = false
    private var italic = false
    private var underline = false
    private var blink = false
    private var inverse = false
    private var hidden = false
    private var strikethrough = false
    private var fgColor: String? = null
    private var bgColor: String? = null
    private var hyperlinkOpen: String? = null

    public val hasActiveStyles: Boolean
        get() = bold || dim || italic || underline || blink || inverse || hidden || strikethrough ||
            fgColor != null || bgColor != null || hyperlinkOpen != null

    public fun process(code: String) {
        processSlice(code, 0, code.length)
    }

    internal fun processSlice(str: String, start: Int, end: Int) {
        val len = end - start
        if (len < 3 || str[start] != '\u001B') return
        if (str[start + 1] == ']') {
            if (len >= 4 && str[start + 2] == '8' && str[start + 3] == ';') {
                val emptyLink = (len == 6 && str[start + 4] == ';' && str[start + 5] == '\u0007') ||
                    (len == 7 && str[start + 4] == ';' && str[start + 5] == '\u001B' && str[start + 6] == '\\')
                hyperlinkOpen = if (emptyLink) null else str.substring(start, end)
            }
            return
        }
        if (str[start + 1] != '[' || str[end - 1] != 'm') return

        val bodyStart = start + 2
        val bodyEnd = end - 1
        if (bodyStart == bodyEnd || (bodyEnd - bodyStart == 1 && str[bodyStart] == '0')) {
            resetSgr()
            return
        }

        var pos = bodyStart
        fun nextParam(): Int {
            if (pos >= bodyEnd) return -1
            var value = 0
            var hasDigit = false
            while (pos < bodyEnd) {
                val ch = str[pos]
                if (ch == ';') {
                    pos++
                    break
                }
                if (ch in '0'..'9') {
                    value = value * 10 + (ch - '0')
                    hasDigit = true
                }
                pos++
            }
            return if (hasDigit) value else 0
        }

        while (pos < bodyEnd) {
            val p = nextParam()
            if (p < 0) break
            when (p) {
                0 -> resetSgr()
                1 -> bold = true
                2 -> dim = true
                3 -> italic = true
                4 -> underline = true
                5 -> blink = true
                7 -> inverse = true
                8 -> hidden = true
                9 -> strikethrough = true
                22 -> { bold = false; dim = false }
                23 -> italic = false
                24 -> underline = false
                25 -> blink = false
                27 -> inverse = false
                28 -> hidden = false
                29 -> strikethrough = false
                in 30..37, in 90..97 -> fgColor = "\u001B[${p}m"
                39 -> fgColor = null
                in 40..47, in 100..107 -> bgColor = "\u001B[${p}m"
                49 -> bgColor = null
                38 -> {
                    val mode = nextParam()
                    if (mode == 5) {
                        val idxColor = nextParam()
                        if (idxColor >= 0) fgColor = "\u001B[38;5;${idxColor}m"
                    } else if (mode == 2) {
                        val r = nextParam()
                        val g = nextParam()
                        val b = nextParam()
                        if (r >= 0 && g >= 0 && b >= 0) fgColor = "\u001B[38;2;$r;$g;${b}m"
                    }
                }
                48 -> {
                    val mode = nextParam()
                    if (mode == 5) {
                        val idxColor = nextParam()
                        if (idxColor >= 0) bgColor = "\u001B[48;5;${idxColor}m"
                    } else if (mode == 2) {
                        val r = nextParam()
                        val g = nextParam()
                        val b = nextParam()
                        if (r >= 0 && g >= 0 && b >= 0) bgColor = "\u001B[48;2;$r;$g;${b}m"
                    }
                }
            }
        }
    }

    public fun getActiveCodes(): String {
        if (!hasActiveStyles) return ""
        return buildString {
            if (bold) append("\u001B[1m")
            if (dim) append("\u001B[2m")
            if (italic) append("\u001B[3m")
            if (underline) append("\u001B[4m")
            if (blink) append("\u001B[5m")
            if (inverse) append("\u001B[7m")
            if (hidden) append("\u001B[8m")
            if (strikethrough) append("\u001B[9m")
            fgColor?.let(::append)
            bgColor?.let(::append)
            hyperlinkOpen?.let(::append)
        }
    }

    public fun getLineEndReset(): String {
        if (!underline && !strikethrough && hyperlinkOpen == null) return ""
        return buildString {
            if (underline) append("\u001B[24m")
            if (strikethrough) append("\u001B[29m")
            if (hyperlinkOpen != null) append("\u001B]8;;\u0007")
        }
    }

    public fun reset() {
        resetSgr()
        hyperlinkOpen = null
    }

    private fun resetSgr() {
        bold = false
        dim = false
        italic = false
        underline = false
        blink = false
        inverse = false
        hidden = false
        strikethrough = false
        fgColor = null
        bgColor = null
    }
}

private class WrapToken(
    val text: String,
    val width: Int,
    val isBlank: Boolean,
    val hasAnsi: Boolean,
)

/**
 * Word-wraps [text] to fit within [width] display columns while preserving active ANSI codes
 * across line breaks and allowing breaks around CJK wide characters.
 */
public fun wrapTextWithAnsi(text: String, width: Int): List<String> {
    if (width <= 0) return listOf("")
    if ('\r' !in text && '\n' !in text && '\u001B' !in text && visibleWidth(text) <= width) {
        return listOf(text)
    }
    val normalized = if ('\r' in text) text.replace("\r\n", "\n").replace("\r", "\n") else text
    val tracker = AnsiCodeTracker()
    val result = mutableListOf<String>()

    var lineStart = 0
    while (lineStart <= normalized.length) {
        val nl = normalized.indexOf('\n', lineStart)
        val rawLine = if (nl < 0) normalized.substring(lineStart) else normalized.substring(lineStart, nl)
        if (rawLine.isEmpty()) {
            result += tracker.getActiveCodes()
        } else if (!tracker.hasActiveStyles && '\u001B' !in rawLine && visibleWidth(rawLine) <= width) {
            result += rawLine
        } else {
            result.addAll(wrapSingleLine(rawLine, width, tracker))
        }
        if (nl < 0) break
        lineStart = nl + 1
    }
    return result
}

private fun wrapSingleLine(line: String, width: Int, tracker: AnsiCodeTracker): List<String> {
    // Tokenize into words, spaces, and individual CJK wide chars while computing width/blank/ansi flags in one pass
    val tokens = mutableListOf<WrapToken>()
    val curToken = StringBuilder()
    var curWidth = 0
    var curHasNonSpace = false
    var curHasAnsi = false
    var curIsSpace: Boolean? = null

    fun flushToken() {
        if (curToken.isNotEmpty()) {
            tokens += WrapToken(
                text = curToken.toString(),
                width = curWidth,
                isBlank = !curHasNonSpace,
                hasAnsi = curHasAnsi,
            )
            curToken.clear()
            curWidth = 0
            curHasNonSpace = false
            curHasAnsi = false
        }
        curIsSpace = null
    }

    var i = 0
    val len = line.length
    while (i < len) {
        if (line[i] == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                curToken.append(line, i, i + ansiLen)
                curHasAnsi = true
                i += ansiLen
                continue
            }
        }
        val step = codePointStep(line, i)
        val cp = codePointAt(line, i)
        val cw = codePointWidth(cp)
        val isSpace = cp == ' '.code
        val isWide = cw == 2

        when {
            isWide -> {
                if (curIsSpace != null) flushToken()
                curToken.append(line, i, i + step)
                curWidth += cw
                curHasNonSpace = true
                flushToken()
            }
            isSpace -> {
                if (curIsSpace == false) flushToken()
                curToken.append(' ')
                curWidth += cw
                curIsSpace = true
            }
            else -> {
                if (curIsSpace == true) flushToken()
                curToken.append(line, i, i + step)
                curWidth += cw
                if (cp != '\t'.code) curHasNonSpace = true
                curIsSpace = false
            }
        }
        i += step
    }
    flushToken()

    val out = mutableListOf<String>()
    val curLine = StringBuilder(tracker.getActiveCodes())
    var lineWidth = 0

    fun finishLine() {
        val lineReset = tracker.getLineEndReset()
        if (lineReset.isNotEmpty()) curLine.append(lineReset)
        out += curLine.toString()
        curLine.clear()
        val active = tracker.getActiveCodes()
        if (active.isNotEmpty()) curLine.append(active)
        lineWidth = 0
    }

    for (token in tokens) {
        val tokWidth = token.width
        if (tokWidth > width) {
            if (lineWidth > 0) finishLine()
            val tokText = token.text
            var ti = 0
            while (ti < tokText.length) {
                if (tokText[ti] == '\u001B') {
                    val ansiLen = ansiCodeLength(tokText, ti)
                    if (ansiLen > 0) {
                        tracker.processSlice(tokText, ti, ti + ansiLen)
                        curLine.append(tokText, ti, ti + ansiLen)
                        ti += ansiLen
                        continue
                    }
                }
                val step = codePointStep(tokText, ti)
                val cw = codePointWidth(codePointAt(tokText, ti))
                if (lineWidth + cw > width && lineWidth > 0) {
                    finishLine()
                }
                curLine.append(tokText, ti, ti + step)
                lineWidth += cw
                ti += step
            }
            continue
        }

        if (lineWidth + tokWidth > width && lineWidth > 0) {
            finishLine()
            if (token.isBlank) {
                if (token.hasAnsi) {
                    updateTracker(token.text, tracker)
                    curLine.clear()
                    val active = tracker.getActiveCodes()
                    if (active.isNotEmpty()) curLine.append(active)
                }
                continue
            }
        }
        if (token.hasAnsi) updateTracker(token.text, tracker)
        curLine.append(token.text)
        lineWidth += tokWidth
    }

    val endReset = tracker.getLineEndReset()
    if (endReset.isNotEmpty()) curLine.append(endReset)
    out += curLine.toString()
    return out
}

private fun updateTracker(str: String, tracker: AnsiCodeTracker) {
    var i = 0
    val len = str.length
    while (i < len) {
        if (str[i] == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            if (ansiLen > 0) {
                tracker.processSlice(str, i, i + ansiLen)
                i += ansiLen
                continue
            }
        }
        i++
    }
}

/**
 * Truncates [text] to fit within [maxWidth] columns, appending [ellipsis] if truncated,
 * and optionally padding to exact [maxWidth] with spaces.
 */
public fun truncateToWidth(
    text: String,
    maxWidth: Int,
    ellipsis: String = "…",
    pad: Boolean = false,
): String {
    if (maxWidth <= 0) return ""
    val len = text.length
    if (len == 0) return if (pad) " ".repeat(maxWidth) else ""

    val ellipsisWidth = if (ellipsis.isEmpty()) 0 else visibleWidth(ellipsis)
    val budget = (maxWidth - ellipsisWidth).coerceAtLeast(0)

    var totalWidth = 0
    var cutIdx = -1
    var widthAtCut = 0
    var hasAnsi = false
    var hasAnsiBeforeCut = false
    var i = 0
    while (i < len) {
        val c = text[i]
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(text, i)
            if (ansiLen > 0) {
                hasAnsi = true
                i += ansiLen
                continue
            }
        }
        val step = codePointStep(text, i)
        val cw = if (c.code in 0x20..0x7E) 1 else codePointWidth(codePointAt(text, i))
        if (cutIdx < 0 && totalWidth + cw > budget) {
            cutIdx = i
            widthAtCut = totalWidth
            hasAnsiBeforeCut = hasAnsi
        }
        totalWidth += cw
        if (totalWidth > maxWidth) {
            val sb = StringBuilder(cutIdx + ellipsis.length + 16)
            if (cutIdx > 0) sb.append(text, 0, cutIdx)
            if (hasAnsiBeforeCut) sb.append(SEGMENT_RESET)
            val addedEllipsisW = if (ellipsisWidth <= maxWidth) {
                sb.append(ellipsis)
                ellipsisWidth
            } else {
                0
            }
            if (pad) {
                val padCount = maxWidth - (widthAtCut + addedEllipsisW)
                if (padCount > 0) sb.append(" ".repeat(padCount))
            }
            return sb.toString()
        }
        i += step
    }
    return if (pad && totalWidth < maxWidth) text + " ".repeat(maxWidth - totalWidth) else text
}

public fun padToWidth(text: String, width: Int): String {
    val w = visibleWidth(text)
    return if (w >= width) text else text + " ".repeat(width - w)
}

/**
 * Extracts a horizontal slice `[startCol, startCol + length)` preserving ANSI styles active before [startCol].
 */
public fun sliceByColumn(
    line: String,
    startCol: Int,
    length: Int,
    strict: Boolean = false,
): String {
    if (length <= 0 || line.isEmpty()) return ""
    val endCol = startCol + length
    val tracker = AnsiCodeTracker()
    val out = StringBuilder()
    var col = 0
    var started = false
    var i = 0
    val len = line.length
    while (i < len) {
        if (line[i] == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                val isApc = i + 1 < len && line[i + 1] == '_'
                if (!isApc) tracker.processSlice(line, i, i + ansiLen)
                if (started) out.append(line, i, i + ansiLen)
                i += ansiLen
                continue
            }
        }
        val step = codePointStep(line, i)
        val cw = if (line[i].code in 0x20..0x7E) 1 else codePointWidth(codePointAt(line, i))
        if (col >= endCol) break
        if (col + cw > startCol) {
            if (!started) {
                started = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) out.append(active)
            }
            if (strict && col + cw > endCol) {
                break
            }
            if (col < startCol && cw == 2) {
                out.append(' ')
            } else {
                out.append(line, i, i + step)
            }
        }
        col += cw
        i += step
    }
    return out.toString()
}

public data class LineSegments(
    val before: String,
    val after: String,
)

/**
 * True single-pass slicer for overlay compositing: returns prefix `[0, beforeEnd)` and suffix
 * `[afterStart, afterStart + afterLen)` with inherited ANSI formatting.
 */
public fun extractSegments(
    line: String,
    beforeEnd: Int,
    afterStart: Int,
    afterLen: Int,
): LineSegments {
    val wantBefore = beforeEnd > 0
    val wantAfter = afterLen > 0
    if ((!wantBefore && !wantAfter) || line.isEmpty()) {
        return LineSegments(before = "", after = "")
    }
    val afterEnd = if (wantAfter) afterStart + afterLen else 0
    val stopCol = maxOf(if (wantBefore) beforeEnd else 0, afterEnd)

    val tracker = AnsiCodeTracker()
    val beforeSb = if (wantBefore) StringBuilder(beforeEnd + 16) else null
    val afterSb = if (wantAfter) StringBuilder(afterLen + 16) else null
    var col = 0
    var beforeStarted = false
    var afterStarted = false
    var i = 0
    val len = line.length

    while (i < len) {
        if (line[i] == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                val isApc = i + 1 < len && line[i + 1] == '_'
                if (!isApc) tracker.processSlice(line, i, i + ansiLen)
                if (beforeSb != null && beforeStarted && col < beforeEnd) {
                    beforeSb.append(line, i, i + ansiLen)
                }
                if (afterSb != null && afterStarted && col < afterEnd) {
                    afterSb.append(line, i, i + ansiLen)
                }
                i += ansiLen
                continue
            }
        }
        if (col >= stopCol) break
        val step = codePointStep(line, i)
        val cw = if (line[i].code in 0x20..0x7E) 1 else codePointWidth(codePointAt(line, i))

        if (beforeSb != null && col < beforeEnd && col + cw <= beforeEnd) {
            if (!beforeStarted) {
                beforeStarted = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) beforeSb.append(active)
            }
            beforeSb.append(line, i, i + step)
        }
        if (afterSb != null && col < afterEnd && col + cw > afterStart) {
            if (!afterStarted) {
                afterStarted = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) afterSb.append(active)
            }
            if (col + cw <= afterEnd) {
                if (col < afterStart && cw == 2) {
                    afterSb.append(' ')
                } else {
                    afterSb.append(line, i, i + step)
                }
            }
        }
        col += cw
        i += step
    }

    return LineSegments(
        before = beforeSb?.toString().orEmpty(),
        after = afterSb?.toString().orEmpty(),
    )
}

/**
 * Composites [overlayLine] onto [baseLine] at horizontal column [col] within [totalWidth].
 */
public fun compositeTuiLine(
    baseLine: String,
    overlayLine: String,
    col: Int,
    overlayWidth: Int,
    totalWidth: Int,
): String {
    val clampedCol = col.coerceIn(0, totalWidth)
    val availW = (totalWidth - clampedCol).coerceAtLeast(0)
    val targetOverlayW = overlayWidth.coerceIn(0, availW)
    val clippedOverlay = truncateToWidth(overlayLine, targetOverlayW, ellipsis = "", pad = true)
    val afterStart = clampedCol + targetOverlayW
    val afterLen = (totalWidth - afterStart).coerceAtLeast(0)
    val segs = extractSegments(baseLine, beforeEnd = clampedCol, afterStart = afterStart, afterLen = afterLen)
    val paddedBefore = padToWidth(segs.before, clampedCol)
    return buildString(paddedBefore.length + clippedOverlay.length + segs.after.length + 24) {
        append(paddedBefore)
        append(SEGMENT_RESET)
        append(clippedOverlay)
        append(SEGMENT_RESET)
        append(segs.after)
    }
}

public fun renderFakeCursor(text: String): String = "$FAKE_CURSOR_START$text$FAKE_CURSOR_END"

/**
 * Resolves [FAKE_CURSOR_START]..[FAKE_CURSOR_END] markers to reverse video (or strips the focused
 * fake cursor immediately following [CURSOR_MARKER] when [showHardwareCursor] is enabled).
 */
public fun resolveFakeCursors(lines: List<String>, showHardwareCursor: Boolean): List<String> {
    var result: ArrayList<String>? = null
    for (idx in lines.indices) {
        val line = lines[idx]
        val startPos = line.indexOf(FAKE_CURSOR_START)
        if (startPos < 0) {
            result?.add(line)
            continue
        }
        if (result == null) {
            result = ArrayList<String>(lines.size)
            if (idx > 0) result.addAll(lines.subList(0, idx))
        }
        val sb = StringBuilder(line.length)
        if (startPos > 0) sb.append(line, 0, startPos)
        var i = startPos
        while (i < line.length) {
            if (line.startsWith(FAKE_CURSOR_START, i)) {
                val endIdx = line.indexOf(FAKE_CURSOR_END, i + FAKE_CURSOR_START.length)
                if (endIdx < 0) {
                    sb.append(line, i + FAKE_CURSOR_START.length, line.length)
                    break
                }
                val innerStart = i + FAKE_CURSOR_START.length
                val immediatelyAfterCursorMarker =
                    i >= CURSOR_MARKER.length && line.startsWith(CURSOR_MARKER, i - CURSOR_MARKER.length)
                if (showHardwareCursor && immediatelyAfterCursorMarker) {
                    sb.append(line, innerStart, endIdx)
                } else {
                    sb.append("\u001B[7m").append(line, innerStart, endIdx).append("\u001B[27m")
                }
                i = endIdx + FAKE_CURSOR_END.length
            } else {
                sb.append(line[i])
                i++
            }
        }
        result.add(sb.toString())
    }
    return result ?: lines
}
