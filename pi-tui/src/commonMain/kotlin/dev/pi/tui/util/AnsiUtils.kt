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

/**
 * Computes visible terminal column width of [str], ignoring ANSI CSI/OSC/APC escape sequences.
 */
public fun visibleWidth(str: String): Int {
    if (str.isEmpty()) return 0
    var width = 0
    var i = 0
    while (i < str.length) {
        val ansiLen = ansiCodeLength(str, i)
        if (ansiLen > 0) {
            i += ansiLen
            continue
        }
        val (cp, step) = readCodePoint(str, i)
        width += codePointWidth(cp)
        i += step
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

    public fun process(code: String) {
        if (code.startsWith("\u001B]8;")) {
            val emptyLink = code == "\u001B]8;;\u0007" || code == "\u001B]8;;\u001B\\"
            hyperlinkOpen = if (emptyLink) null else code
            return
        }
        if (!code.startsWith("\u001B[") || !code.endsWith("m")) return
        val body = code.substring(2, code.length - 1)
        if (body.isEmpty() || body == "0") {
            resetSgr()
            return
        }
        val parts = body.split(';')
        var idx = 0
        while (idx < parts.size) {
            when (val p = parts[idx].toIntOrNull() ?: 0) {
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
                    val mode = parts.getOrNull(idx + 1)?.toIntOrNull()
                    if (mode == 5 && idx + 2 < parts.size) {
                        fgColor = "\u001B[38;5;${parts[idx + 2]}m"
                        idx += 2
                    } else if (mode == 2 && idx + 4 < parts.size) {
                        fgColor = "\u001B[38;2;${parts[idx + 2]};${parts[idx + 3]};${parts[idx + 4]}m"
                        idx += 4
                    }
                }
                48 -> {
                    val mode = parts.getOrNull(idx + 1)?.toIntOrNull()
                    if (mode == 5 && idx + 2 < parts.size) {
                        bgColor = "\u001B[48;5;${parts[idx + 2]}m"
                        idx += 2
                    } else if (mode == 2 && idx + 4 < parts.size) {
                        bgColor = "\u001B[48;2;${parts[idx + 2]};${parts[idx + 3]};${parts[idx + 4]}m"
                        idx += 4
                    }
                }
            }
            idx++
        }
    }

    public fun getActiveCodes(): String = buildString {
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

    public fun getLineEndReset(): String = buildString {
        if (underline) append("\u001B[24m")
        if (strikethrough) append("\u001B[29m")
        if (hyperlinkOpen != null) append("\u001B]8;;\u0007")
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

/**
 * Word-wraps [text] to fit within [width] display columns while preserving active ANSI codes
 * across line breaks and allowing breaks around CJK wide characters.
 */
public fun wrapTextWithAnsi(text: String, width: Int): List<String> {
    if (width <= 0) return listOf("")
    val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    val tracker = AnsiCodeTracker()
    val result = mutableListOf<String>()

    for (rawLine in normalized.split('\n')) {
        val activeBefore = tracker.getActiveCodes()
        if (rawLine.isEmpty()) {
            result += activeBefore
            continue
        }
        val wrapped = wrapSingleLine(rawLine, width, tracker)
        for (line in wrapped) {
            result += line
        }
    }
    return result
}

private fun wrapSingleLine(line: String, width: Int, tracker: AnsiCodeTracker): List<String> {
    // Tokenize into words, spaces, and individual CJK wide chars, preserving ANSI sequences inline
    val tokens = mutableListOf<String>()
    val curToken = StringBuilder()
    var curIsSpace: Boolean? = null

    fun flushToken() {
        if (curToken.isNotEmpty()) {
            tokens += curToken.toString()
            curToken.clear()
        }
        curIsSpace = null
    }

    var i = 0
    while (i < line.length) {
        val ansiLen = ansiCodeLength(line, i)
        if (ansiLen > 0) {
            curToken.append(line, i, i + ansiLen)
            i += ansiLen
            continue
        }
        val (cp, step) = readCodePoint(line, i)
        val chStr = line.substring(i, i + step)
        val isSpace = cp == ' '.code
        val isWide = codePointWidth(cp) == 2

        when {
            isWide -> {
                if (curIsSpace != null) flushToken()
                curToken.append(chStr)
                flushToken()
            }
            isSpace -> {
                if (curIsSpace == false) flushToken()
                curToken.append(chStr)
                curIsSpace = true
            }
            else -> {
                if (curIsSpace == true) flushToken()
                curToken.append(chStr)
                curIsSpace = false
            }
        }
        i += step
    }
    flushToken()

    val out = mutableListOf<String>()
    val curLine = StringBuilder(tracker.getActiveCodes())
    var curWidth = 0

    fun finishLine() {
        val lineReset = tracker.getLineEndReset()
        out += curLine.toString() + lineReset
        curLine.clear()
        curLine.append(tracker.getActiveCodes())
        curWidth = 0
    }

    for (token in tokens) {
        val tokWidth = visibleWidth(token)
        if (tokWidth > width) {
            // Hard-break oversized token at codepoint boundaries
            if (curWidth > 0) finishLine()
            var ti = 0
            while (ti < token.length) {
                val ansiLen = ansiCodeLength(token, ti)
                if (ansiLen > 0) {
                    val code = token.substring(ti, ti + ansiLen)
                    tracker.process(code)
                    curLine.append(code)
                    ti += ansiLen
                    continue
                }
                val (cp, step) = readCodePoint(token, ti)
                val cw = codePointWidth(cp)
                if (curWidth + cw > width && curWidth > 0) {
                    finishLine()
                }
                curLine.append(token, ti, ti + step)
                curWidth += cw
                ti += step
            }
            continue
        }

        if (curWidth + tokWidth > width && curWidth > 0) {
            finishLine()
            // Drop leading spaces on wrapped continuation line
            if (stripAnsi(token).isBlank()) {
                updateTracker(token, tracker)
                curLine.clear()
                curLine.append(tracker.getActiveCodes())
                continue
            }
        }
        updateTracker(token, tracker)
        curLine.append(token)
        curWidth += tokWidth
    }

    out += curLine.toString() + tracker.getLineEndReset()
    return out
}

private fun updateTracker(str: String, tracker: AnsiCodeTracker) {
    var i = 0
    while (i < str.length) {
        val len = ansiCodeLength(str, i)
        if (len > 0) {
            tracker.process(str.substring(i, i + len))
            i += len
        } else {
            i++
        }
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
    val total = visibleWidth(text)
    if (total <= maxWidth) {
        return if (pad && total < maxWidth) text + " ".repeat(maxWidth - total) else text
    }
    val ellipsisWidth = visibleWidth(ellipsis)
    val budget = (maxWidth - ellipsisWidth).coerceAtLeast(0)
    val sb = StringBuilder()
    var width = 0
    var i = 0
    while (i < text.length) {
        val ansiLen = ansiCodeLength(text, i)
        if (ansiLen > 0) {
            sb.append(text, i, i + ansiLen)
            i += ansiLen
            continue
        }
        val (cp, step) = readCodePoint(text, i)
        val cw = codePointWidth(cp)
        if (width + cw > budget) break
        sb.append(text, i, i + step)
        width += cw
        i += step
    }
    val out = buildString {
        append(sb)
        if ('\u001B' in sb) append(SEGMENT_RESET)
        if (ellipsisWidth <= maxWidth) append(ellipsis)
    }
    val finalWidth = visibleWidth(out)
    return if (pad && finalWidth < maxWidth) out + " ".repeat(maxWidth - finalWidth) else out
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
    if (length <= 0) return ""
    val endCol = startCol + length
    val tracker = AnsiCodeTracker()
    val out = StringBuilder()
    var col = 0
    var started = false
    var i = 0
    while (i < line.length) {
        val ansiLen = ansiCodeLength(line, i)
        if (ansiLen > 0) {
            val code = line.substring(i, i + ansiLen)
            val isApc = code.startsWith("\u001B_")
            if (!isApc) tracker.process(code)
            if (started) out.append(code)
            i += ansiLen
            continue
        }
        val (cp, step) = readCodePoint(line, i)
        val cw = codePointWidth(cp)
        if (col >= endCol) break
        if (col + cw > startCol) {
            if (!started) {
                started = true
                out.append(tracker.getActiveCodes())
            }
            if (strict && col + cw > endCol) {
                break
            }
            if (col < startCol && cw == 2) {
                // Wide character straddling left edge: emit single space replacement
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
 * Single-pass slicer for overlay compositing: returns prefix `[0, beforeEnd)` and suffix
 * `[afterStart, afterStart + afterLen)` with inherited ANSI formatting.
 */
public fun extractSegments(
    line: String,
    beforeEnd: Int,
    afterStart: Int,
    afterLen: Int,
): LineSegments {
    val before = if (beforeEnd > 0) sliceByColumn(line, 0, beforeEnd, strict = true) else ""
    val after = if (afterLen > 0) sliceByColumn(line, afterStart, afterLen, strict = true) else ""
    return LineSegments(before = before, after = after)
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
    val clippedOverlay = truncateToWidth(overlayLine, (totalWidth - clampedCol).coerceAtLeast(0), ellipsis = "", pad = true)
        .let { sliceByColumn(it, 0, overlayWidth.coerceAtMost(totalWidth - clampedCol), strict = true) }
    val actualOverlayW = visibleWidth(clippedOverlay)
    val afterStart = clampedCol + actualOverlayW
    val afterLen = (totalWidth - afterStart).coerceAtLeast(0)
    val segs = extractSegments(baseLine, beforeEnd = clampedCol, afterStart = afterStart, afterLen = afterLen)
    val paddedBefore = padToWidth(segs.before, clampedCol)
    return buildString {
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
public fun resolveFakeCursors(lines: List<String>, showHardwareCursor: Boolean): List<String> =
    lines.map { line ->
        if (FAKE_CURSOR_START !in line) return@map line
        val sb = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            if (line.startsWith(FAKE_CURSOR_START, i)) {
                val endIdx = line.indexOf(FAKE_CURSOR_END, i + FAKE_CURSOR_START.length)
                if (endIdx < 0) {
                    sb.append(line.substring(i + FAKE_CURSOR_START.length))
                    break
                }
                val inner = line.substring(i + FAKE_CURSOR_START.length, endIdx)
                val immediatelyAfterCursorMarker =
                    i >= CURSOR_MARKER.length && line.startsWith(CURSOR_MARKER, i - CURSOR_MARKER.length)
                if (showHardwareCursor && immediatelyAfterCursorMarker) {
                    sb.append(inner)
                } else {
                    sb.append("\u001B[7m").append(inner).append("\u001B[27m")
                }
                i = endIdx + FAKE_CURSOR_END.length
            } else {
                sb.append(line[i])
                i++
            }
        }
        sb.toString()
    }
