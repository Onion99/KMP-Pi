package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.padToWidth
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import dev.pi.tui.util.wrapTextWithAnsi

public data class MarkdownTheme(
    val heading: (Int, String) -> String = { level, txt ->
        val prefix = if (level <= 2) AnsiColors.fg256(75) else AnsiColors.fg256(110)
        AnsiColors.bold(prefix + txt + AnsiColors.RESET)
    },
    val codeInline: (String) -> String = { AnsiColors.fg256(215) + it + AnsiColors.RESET },
    val codeBlock: (String) -> String = { AnsiColors.fg256(250) + it + AnsiColors.RESET },
    val codeBlockBorder: (String) -> String = { AnsiColors.dim(it) },
    val quote: (String) -> String = { AnsiColors.italic(AnsiColors.fg256(245) + it + AnsiColors.RESET) },
    val quoteBorder: (String) -> String = { AnsiColors.fg256(240) + it + AnsiColors.RESET },
    val listBullet: (String) -> String = { AnsiColors.fg256(39) + it + AnsiColors.RESET },
    val link: (text: String, url: String) -> String = { text, url ->
        AnsiColors.underline(AnsiColors.fg256(75) + AnsiColors.hyperlink(text, url) + AnsiColors.RESET)
    },
    val hr: (String) -> String = { AnsiColors.dim(it) },
    val tableBorder: (String) -> String = { AnsiColors.fg256(240) + it + AnsiColors.RESET },
    val tableHeader: (String) -> String = { AnsiColors.bold(it) },
    val defaultText: (String) -> String = { it },
)

/**
 * Pure Kotlin Multiplatform ANSI Markdown renderer supporting headings, fenced code blocks,
 * blockquotes, unordered/ordered/task lists, horizontal rules, pipe tables with box-drawing borders,
 * inline formatting (`**bold**`, `*italic*`, `` `code` ``, `~~strike~~`, `[links](url)`),
 * and streaming render cache.
 */
public class Markdown(
    text: String = "",
    public val paddingX: Int = 0,
    public val paddingY: Int = 0,
    public val theme: MarkdownTheme = MarkdownTheme(),
    public var bgFn: ((String) -> String)? = null,
) : Component {
    public var text: String = text
        private set

    private var cachedText: String? = null
    private var cachedWidth: Int = -1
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
        val innerW = (width - paddingX * 2).coerceAtLeast(8)
        val rendered = renderMarkdownBlocks(text, innerW)
        val pad = " ".repeat(paddingX.coerceAtLeast(0))
        val out = mutableListOf<String>()
        val emptyLine = padToWidth("", width).let { bgFn?.invoke(it) ?: it }
        repeat(paddingY) { out += emptyLine }
        for (line in rendered) {
            val padded = padToWidth(pad + line, width)
            out += bgFn?.invoke(padded) ?: padded
        }
        repeat(paddingY) { out += emptyLine }
        cachedText = text
        cachedWidth = width
        cachedLines = out
        return out
    }

    private fun renderMarkdownBlocks(markdown: String, width: Int): List<String> {
        val rawLines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = mutableListOf<String>()
        var i = 0

        while (i < rawLines.size) {
            val line = rawLines[i]
            val trimmed = line.trim()

            // Blank line
            if (trimmed.isEmpty()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                i++
                continue
            }

            // Fenced code block (``` or ~~~)
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val fence = trimmed.substring(0, 3)
                val lang = trimmed.substring(3).trim()
                val header = if (lang.isNotEmpty()) "```$lang" else "```"
                out += theme.codeBlockBorder(header)
                i++
                while (i < rawLines.size) {
                    val codeLine = rawLines[i]
                    if (codeLine.trim().startsWith(fence)) {
                        i++
                        break
                    }
                    val wrapped = wrapTextWithAnsi(codeLine, (width - 2).coerceAtLeast(4))
                    for (wl in wrapped) {
                        out += "  " + theme.codeBlock(wl)
                    }
                    i++
                }
                out += theme.codeBlockBorder("```")
                continue
            }

            // Horizontal rule
            if (trimmed.matches(Regex("^(-{3,}|\\*{3,}|_{3,})$"))) {
                out += theme.hr("─".repeat(width))
                i++
                continue
            }

            // ATX Heading
            val headingMatch = Regex("^(#{1,6})\\s+(.+)$").matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val title = renderInline(headingMatch.groupValues[2].trim())
                for (wl in wrapTextWithAnsi(title, width)) {
                    out += theme.heading(level, wl)
                }
                i++
                continue
            }

            // Pipe table (header row + separator row `|---|---|`)
            if ('|' in trimmed && i + 1 < rawLines.size && isTableSeparator(rawLines[i + 1])) {
                val tableRows = mutableListOf<List<String>>()
                tableRows += splitTableRow(rawLines[i])
                i += 2 // skip header + separator
                while (i < rawLines.size && '|' in rawLines[i] && rawLines[i].trim().isNotEmpty()) {
                    tableRows += splitTableRow(rawLines[i])
                    i++
                }
                out.addAll(renderTable(tableRows, width))
                continue
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < rawLines.size && rawLines[i].trimStart().startsWith(">")) {
                    quoteLines += rawLines[i].trimStart().removePrefix(">").removePrefix(" ")
                    i++
                }
                val bar = theme.quoteBorder("│ ")
                val inner = renderInline(quoteLines.joinToString("\n"))
                for (wl in wrapTextWithAnsi(inner, (width - 2).coerceAtLeast(4))) {
                    out += bar + theme.quote(wl)
                }
                continue
            }

            // Unordered / task list item
            val ulMatch = Regex("^(\\s*)[-*+]\\s+(.*)$").matchEntire(line)
            if (ulMatch != null) {
                val indent = ulMatch.groupValues[1].length.coerceAtMost(width / 3)
                val body = ulMatch.groupValues[2]
                val (bullet, content) = when {
                    body.startsWith("[x] ", ignoreCase = true) -> "☑ " to body.substring(4)
                    body.startsWith("[ ] ") -> "☐ " to body.substring(4)
                    else -> "• " to body
                }
                val prefixW = indent + 2
                val wrapped = wrapTextWithAnsi(renderInline(content), (width - prefixW).coerceAtLeast(4))
                wrapped.forEachIndexed { idx, wl ->
                    val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(bullet) else " ".repeat(prefixW)
                    out += lead + theme.defaultText(wl)
                }
                i++
                continue
            }

            // Ordered list item
            val olMatch = Regex("^(\\s*)(\\d+)\\.\\s+(.*)$").matchEntire(line)
            if (olMatch != null) {
                val indent = olMatch.groupValues[1].length.coerceAtMost(width / 3)
                val numStr = "${olMatch.groupValues[2]}. "
                val prefixW = indent + numStr.length
                val wrapped = wrapTextWithAnsi(renderInline(olMatch.groupValues[3]), (width - prefixW).coerceAtLeast(4))
                wrapped.forEachIndexed { idx, wl ->
                    val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(numStr) else " ".repeat(prefixW)
                    out += lead + theme.defaultText(wl)
                }
                i++
                continue
            }

            // Regular paragraph line(s)
            val para = StringBuilder(line)
            i++
            while (i < rawLines.size) {
                val next = rawLines[i]
                val nt = next.trim()
                if (nt.isEmpty() || nt.startsWith("#") || nt.startsWith("```") || nt.startsWith("~~~") ||
                    nt.startsWith(">") || nt.matches(Regex("^[-*+]\\s+.*")) || nt.matches(Regex("^\\d+\\.\\s+.*")) ||
                    nt.matches(Regex("^(-{3,}|\\*{3,}|_{3,})$"))
                ) {
                    break
                }
                para.append(' ').append(nt)
                i++
            }
            for (wl in wrapTextWithAnsi(renderInline(para.toString()), width)) {
                out += theme.defaultText(wl)
            }
        }

        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out
    }

    private fun isTableSeparator(line: String): Boolean {
        val cells = splitTableRow(line)
        return cells.isNotEmpty() && cells.all { it.matches(Regex("^:?-{3,}:?$")) }
    }

    private fun splitTableRow(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    private fun renderTable(rows: List<List<String>>, width: Int): List<String> {
        val colCount = rows.maxOfOrNull { it.size } ?: return emptyList()
        if (colCount == 0) return emptyList()

        val styledRows = rows.mapIndexed { rIdx, r ->
            List(colCount) { c ->
                val raw = r.getOrElse(c) { "" }
                val inline = renderInline(raw)
                if (rIdx == 0) theme.tableHeader(inline) else inline
            }
        }
        val naturalWidths = IntArray(colCount) { c ->
            styledRows.maxOf { visibleWidth(it[c]) }.coerceAtLeast(3)
        }
        val overhead = colCount * 3 + 1
        val avail = (width - overhead).coerceAtLeast(colCount * 3)
        val totalNat = naturalWidths.sum()
        val colWidths = if (totalNat <= avail) {
            naturalWidths
        } else {
            IntArray(colCount) { c ->
                ((naturalWidths[c].toDouble() / totalNat) * avail).toInt().coerceAtLeast(3)
            }
        }

        fun border(left: String, mid: String, right: String): String =
            theme.tableBorder(left + colWidths.joinToString(mid) { "─".repeat(it + 2) } + right)

        val out = mutableListOf<String>()
        out += border("┌", "┬", "┐")
        styledRows.forEachIndexed { rIdx, row ->
            val wrappedCols = row.mapIndexed { c, cell -> wrapTextWithAnsi(cell, colWidths[c]) }
            val rowHeight = wrappedCols.maxOfOrNull { it.size } ?: 1
            for (h in 0 until rowHeight) {
                val sb = StringBuilder(theme.tableBorder("│"))
                for (c in 0 until colCount) {
                    val cellLine = wrappedCols[c].getOrElse(h) { "" }
                    val fitted = padToWidth(truncateToWidth(cellLine, colWidths[c]), colWidths[c])
                    sb.append(' ').append(fitted).append(' ').append(theme.tableBorder("│"))
                }
                out += sb.toString()
            }
            if (rIdx == 0 && styledRows.size > 1) {
                out += border("├", "┼", "┤")
            }
        }
        out += border("└", "┴", "┘")
        return out
    }

    private fun renderInline(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            when {
                // Inline code `...`
                input[i] == '`' -> {
                    val close = input.indexOf('`', i + 1)
                    if (close > i) {
                        sb.append(theme.codeInline(input.substring(i + 1, close)))
                        i = close + 1
                    } else {
                        sb.append('`')
                        i++
                    }
                }
                // Link [text](url)
                input[i] == '[' -> {
                    val closeBracket = input.indexOf(']', i + 1)
                    if (closeBracket > i && closeBracket + 1 < input.length && input[closeBracket + 1] == '(') {
                        val closeParen = input.indexOf(')', closeBracket + 2)
                        if (closeParen > closeBracket + 1) {
                            val label = input.substring(i + 1, closeBracket)
                            val url = input.substring(closeBracket + 2, closeParen)
                            sb.append(theme.link(label, url))
                            i = closeParen + 1
                            continue
                        }
                    }
                    sb.append('[')
                    i++
                }
                // Bold **...**
                input.startsWith("**", i) -> {
                    val close = input.indexOf("**", i + 2)
                    if (close > i + 1) {
                        sb.append(AnsiColors.bold(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        sb.append("**")
                        i += 2
                    }
                }
                // Strikethrough ~~...~~
                input.startsWith("~~", i) -> {
                    val close = input.indexOf("~~", i + 2)
                    if (close > i + 1) {
                        sb.append(AnsiColors.strikethrough(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        sb.append("~~")
                        i += 2
                    }
                }
                // Italic *...*
                input[i] == '*' && (i == 0 || input[i - 1] != '*') -> {
                    val close = input.indexOf('*', i + 1)
                    if (close > i + 1) {
                        sb.append(AnsiColors.italic(renderInline(input.substring(i + 1, close))))
                        i = close + 1
                    } else {
                        sb.append('*')
                        i++
                    }
                }
                else -> {
                    sb.append(input[i])
                    i++
                }
            }
        }
        return sb.toString()
    }
}
