package dev.pi.coding.modes.interactive

import dev.pi.ai.model.PiAiJson
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.SyntaxHighlight
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Specialized interactive TUI renderers for all 8 built-in tools (`read`, `edit`, `write`, `bash`,
 * `powershell`, `grep`, `find`, `ls`), MCP tools, and word-level inline diffs.
 */
public object ToolRenderers {

    public fun compactTarget(toolName: String, args: JsonObject): String = when (toolName) {
        "read", "edit", "write" -> {
            val raw = args.str("path") ?: "?"
            raw.substringAfterLast('/').substringAfterLast('\\').ifBlank { raw }
        }
        "bash", "powershell" -> {
            val rawCmd = args.str("command").orEmpty()
            val summary = args.str("summary") ?: args.str("toolSummary")
            val text = if (!summary.isNullOrBlank() && ('\n' in rawCmd || rawCmd.length > 24)) {
                summary.replace('\n', ' ').trim()
            } else {
                rawCmd.replace('\n', ' ').trim()
            }
            if (text.length > 24) text.take(21) + "..." else text
        }
        "grep" -> "/${args.str("pattern").orEmpty()}/"
        "find" -> args.str("pattern") ?: "*"
        "ls" -> args.str("path") ?: "."
        "plan", "agent", "task" -> {
            val text = (args.str("summary") ?: toolName).replace('\n', ' ').trim()
            if (text.length > 24) text.take(21) + "..." else text
        }
        else -> toolName.removePrefix("mcp__").replace("__", "/")
    }

    public fun shouldShowBodyWhenCollapsed(toolName: String, state: ToolBoxState): Boolean =
        state == ToolBoxState.ERROR || toolName == "edit" || toolName == "bash" || toolName == "powershell"

    public fun renderTimelineMeta(
        toolName: String,
        args: JsonObject,
        outputText: String,
        state: ToolBoxState,
        details: JsonElement?,
        elapsedText: String? = null,
    ): String {
        val detailsObj = details as? JsonObject
        if (state == ToolBoxState.PENDING) {
            return elapsedText?.let { InteractiveTheme.warning("running · $it") } ?: InteractiveTheme.warning("running")
        }
        val elapsedSuffix = elapsedText?.let { " · $it" }.orEmpty()
        if (state == ToolBoxState.ERROR) {
            return InteractiveTheme.error("error$elapsedSuffix")
        }
        return when (toolName) {
            "read" -> {
                val rawLines = if (outputText.isBlank()) 0 else outputText.count { it == '\n' } + 1
                val lines = if (rawLines > 1 && (outputText.startsWith("Showing lines ") || outputText.startsWith("[Showing lines "))) {
                    rawLines - 1
                } else {
                    rawLines
                }
                InteractiveTheme.muted("$lines lines$elapsedSuffix")
            }
            "write" -> {
                val content = args.str("content").orEmpty()
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                InteractiveTheme.muted("$lines lines$elapsedSuffix")
            }
            "edit" -> {
                val diff = detailsObj?.str("diff").orEmpty()
                var adds = 0
                var dels = 0
                if (diff.isNotEmpty()) {
                    var pos = 0
                    val len = diff.length
                    while (pos < len) {
                        val nl = diff.indexOf('\n', pos)
                        val lineEnd = if (nl < 0) len else nl
                        if (lineEnd > pos) {
                            val first = diff[pos]
                            if (first == '+' && !(lineEnd - pos >= 3 && diff[pos + 1] == '+' && diff[pos + 2] == '+')) {
                                adds++
                            } else if (first == '-' && !(lineEnd - pos >= 3 && diff[pos + 1] == '-' && diff[pos + 2] == '-')) {
                                dels++
                            }
                        }
                        if (nl < 0) break
                        pos = nl + 1
                    }
                }
                val counts = if (adds > 0 || dels > 0) {
                    "${InteractiveTheme.success("+$adds")} ${InteractiveTheme.error("-$dels")}${InteractiveTheme.muted(elapsedSuffix)}"
                } else {
                    elapsedText?.let { InteractiveTheme.muted(it) }.orEmpty()
                }
                counts
            }
            "bash", "powershell" -> elapsedText?.let { InteractiveTheme.muted(it) }.orEmpty()
            "grep" -> detailsObj?.int("matchCount")?.let { InteractiveTheme.muted("$it match(es)$elapsedSuffix") }.orEmpty()
            "find" -> detailsObj?.int("count")?.let { InteractiveTheme.muted("$it file(s)$elapsedSuffix") }.orEmpty()
            "ls" -> detailsObj?.int("count")?.let { InteractiveTheme.muted("$it entries$elapsedSuffix") }.orEmpty()
            else -> elapsedText?.let { InteractiveTheme.muted(it) }.orEmpty()
        }
    }

    public fun renderHeader(
        toolName: String,
        args: JsonObject,
        state: ToolBoxState,
        details: JsonElement?,
        spinnerGlyph: String = "⋯",
    ): String {
        val verbColor: (String) -> String = when (state) {
            ToolBoxState.PENDING -> InteractiveTheme::warning
            ToolBoxState.ERROR -> InteractiveTheme::error
            ToolBoxState.SUCCESS -> when (toolName) {
                "read", "grep", "find", "ls" -> InteractiveTheme::success
                "edit", "write" -> InteractiveTheme::accent
                "bash", "powershell" -> InteractiveTheme::warning
                else -> InteractiveTheme::toolBadge
            }
        }
        fun verb(label: String): String = AnsiColors.bold(verbColor(label.padEnd(5)))
        val pendingPrefix = if (state == ToolBoxState.PENDING) InteractiveTheme.warning("$spinnerGlyph ") else ""
        val pathStyle: (String) -> String = { InteractiveTheme.dirEntry(it) }
        val detailsObj = details as? JsonObject
        return when (toolName) {
            "read" -> {
                val path = args.str("path") ?: "?"
                val offset = args.int("offset")
                val limit = args.int("limit")
                val range = when {
                    offset != null && limit != null -> ":$offset-${offset + limit - 1}"
                    offset != null -> ":$offset+"
                    limit != null -> ":1-$limit"
                    else -> ""
                }
                "$pendingPrefix${verb("read")} ${InteractiveTheme.secondary(path + range)}"
            }
            "edit" -> {
                val path = args.str("path") ?: "?"
                val editCount = ((args["edits"] as? JsonArray) ?: (args["Edits"] as? JsonArray))?.size ?: 1
                val firstLine = detailsObj?.int("firstChangedLine")
                val loc = firstLine?.let { ":$it" }.orEmpty()
                val plural = if (editCount == 1) "1 edit" else "$editCount edits"
                "$pendingPrefix${verb("edit")} ${pathStyle(path + loc)}  ${InteractiveTheme.muted(plural)}"
            }
            "write" -> {
                val path = args.str("path") ?: "?"
                val content = args.str("content").orEmpty()
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                "$pendingPrefix${verb("write")} ${pathStyle(path)}  ${InteractiveTheme.muted("$lines lines")}"
            }
            "bash" -> {
                val cmd = formatShellHeaderTarget(args)
                val exitBadge = formatExitBadge(detailsObj)
                "$pendingPrefix${verb("bash")} ${InteractiveTheme.primary(cmd)}$exitBadge"
            }
            "powershell" -> {
                val cmd = formatShellHeaderTarget(args)
                val exitBadge = formatExitBadge(detailsObj)
                "$pendingPrefix${verb("ps>")} ${InteractiveTheme.primary(cmd)}$exitBadge"
            }
            "plan", "agent", "task" -> {
                val summary = args.str("summary")?.replace('\n', ' ')
                    ?.let { if (it.length > 72) it.take(69) + "..." else it }
                    ?: compactArgs(args)
                "$pendingPrefix${verb(toolName)} ${InteractiveTheme.secondary(summary)}"
            }
            "grep" -> {
                val pat = args.str("pattern") ?: ""
                val path = args.str("path")?.takeIf { it != "." }?.let { " in $it" }.orEmpty()
                val glob = args.str("glob")?.let { " ($it)" }.orEmpty()
                val count = detailsObj?.int("matchCount")?.let { " · $it match(es)" }.orEmpty()
                "$pendingPrefix${verb("grep")} ${InteractiveTheme.primary("/$pat/")}${InteractiveTheme.muted(path + glob + count)}"
            }
            "find" -> {
                val pat = args.str("pattern") ?: "*"
                val path = args.str("path")?.takeIf { it != "." }?.let { " in $it" }.orEmpty()
                val count = detailsObj?.int("count")?.let { " · $it file(s)" }.orEmpty()
                "$pendingPrefix${verb("find")} ${InteractiveTheme.primary(pat)}${InteractiveTheme.muted(path + count)}"
            }
            "ls" -> {
                val path = args.str("path") ?: "."
                val count = detailsObj?.int("count")?.let { " · $it entries" }.orEmpty()
                "$pendingPrefix${verb("ls")} ${InteractiveTheme.primary(path)}${InteractiveTheme.muted(count)}"
            }
            else -> {
                if (toolName.startsWith("mcp__") || toolName.startsWith("list_mcp_") ||
                    toolName.startsWith("read_mcp_") || toolName == "mcp_load_tools" || toolName == "get_mcp_prompt"
                ) {
                    val srv = detailsObj?.str("server")
                    val mcpTool = detailsObj?.str("tool")
                    val badge = if (srv != null && mcpTool != null) "$srv/$mcpTool" else toolName
                    val summary = compactArgs(args)
                    "$pendingPrefix${verb("mcp")} ${AnsiColors.bold(InteractiveTheme.primary(badge))} ${InteractiveTheme.muted(summary)}"
                } else {
                    "$pendingPrefix${verb(toolName)} ${InteractiveTheme.muted(compactArgs(args))}"
                }
            }
        }
    }

    public fun renderBody(
        toolName: String,
        args: JsonObject,
        outputText: String,
        details: JsonElement?,
        expanded: Boolean,
        state: ToolBoxState = ToolBoxState.SUCCESS,
    ): String? {
        val detailsObj = details as? JsonObject
        if (state == ToolBoxState.ERROR) {
            if (outputText.isBlank()) return null
            return renderErrorBody(outputText, detailsObj, expanded)
        }
        if (outputText.isBlank() && toolName != "write") return null

        return when (toolName) {
            "read" -> renderReadBody(args, outputText, expanded)
            "edit" -> renderEditBody(outputText, detailsObj, expanded)
            "write" -> renderWriteBody(args, outputText, expanded)
            "bash", "powershell" -> renderShellBody(outputText, detailsObj, expanded, isPending = state == ToolBoxState.PENDING)
            "grep" -> renderGrepBody(outputText, expanded)
            "find" -> renderFindBody(outputText, expanded)
            "ls" -> renderLsBody(outputText, expanded)
            else -> renderDefaultBody(outputText, expanded)
        }
    }

    private fun renderErrorBody(outputText: String, details: JsonObject?, expanded: Boolean): String {
        val base = if (expanded) {
            stripCr(outputText).trimEnd().lineSequence().joinToString("\n") { InteractiveTheme.error(it) }
        } else {
            val (lines, totalLines) = collectHeadLines(outputText.trimEnd(), maxShow = 12)
            val colored = lines.joinToString("\n") { InteractiveTheme.error(it) }
            if (totalLines > lines.size) {
                "$colored\n${InteractiveTheme.dim("… (+${totalLines - lines.size} more error lines; press Ctrl+O to expand)")}"
            } else {
                colored
            }
        }
        val spill = details?.str("fullOutputPath")
        return if (spill != null && spill !in base) {
            base + "\n" + InteractiveTheme.dim("Full output: $spill")
        } else {
            base
        }
    }

    private fun renderReadBody(args: JsonObject, outputText: String, expanded: Boolean): String {
        val lang = SyntaxHighlight.detectLanguageFromPath(args.str("path"))
        val startOffset = (args.int("offset") ?: 1).coerceAtLeast(1)
        val (lines, totalLines) = collectHeadLines(outputText, if (expanded) null else 10)
        val gutterWidth = (startOffset + (lines.size - 1).coerceAtLeast(0)).toString().length.coerceAtLeast(4)
        val sb = StringBuilder()
        var lineNum = startOffset
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.startsWith("[Showing lines ") || line.startsWith("Showing lines ") || line.startsWith("[More lines remain")) {
                sb.append(InteractiveTheme.dim(line))
            } else {
                val num = InteractiveTheme.muted(lineNum.toString().padStart(gutterWidth) + "  ")
                lineNum++
                val highlighted = if (lang != null) {
                    SyntaxHighlight.highlightLine(line, lang, InteractiveTheme.current.syntax)
                } else {
                    line
                }
                sb.append(num).append(highlighted)
            }
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${totalLines - lines.size} more lines; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderEditBody(outputText: String, details: JsonObject?, expanded: Boolean): String {
        val diff = details?.str("diff")?.takeIf { it.isNotBlank() } ?: outputText
        val maxLines = if (expanded) null else 18
        return renderInlineColoredDiff(diff, maxLines = maxLines)
    }

    private fun renderWriteBody(args: JsonObject, outputText: String, expanded: Boolean): String {
        val content = args.str("content")
        if (content.isNullOrEmpty()) return InteractiveTheme.dim(stripCr(outputText))
        val lang = SyntaxHighlight.detectLanguageFromPath(args.str("path"))
        val (lines, totalLines) = collectHeadLines(content, if (expanded) null else 8)
        val gutterWidth = lines.size.coerceAtLeast(1).toString().length.coerceAtLeast(4)
        val sb = StringBuilder()
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val highlighted = if (lang != null) {
                SyntaxHighlight.highlightLine(lines[i], lang, InteractiveTheme.current.syntax)
            } else {
                lines[i]
            }
            sb.append(InteractiveTheme.muted((i + 1).toString().padStart(gutterWidth) + "  ")).append(highlighted)
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${totalLines - lines.size} more lines; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderShellBody(
        outputText: String,
        details: JsonObject?,
        expanded: Boolean,
        isPending: Boolean = false,
    ): String {
        var end = outputText.length
        while (end > 0 && outputText[end - 1].isWhitespace()) end--
        val body = if (expanded && !isPending) {
            stripCr(outputText.substring(0, end))
        } else {
            val maxShow = if (expanded) 60 else 12
            val (tailLines, totalLines) = collectTailLines(outputText, end, maxShow = maxShow)
            if (totalLines <= maxShow) {
                tailLines.joinToString("\n")
            } else {
                val omitted = totalLines - tailLines.size
                val hint = if (expanded) {
                    "… ($omitted earlier live lines; full output shown on completion)"
                } else {
                    "… ($omitted earlier lines; press Ctrl+O to expand)"
                }
                InteractiveTheme.dim(hint) + "\n" + tailLines.joinToString("\n")
            }
        }
        val spill = details?.str("fullOutputPath")
        return if (spill != null && spill !in body) {
            body + "\n" + InteractiveTheme.dim("Full output: $spill")
        } else {
            body
        }
    }

    private fun renderGrepBody(outputText: String, expanded: Boolean): String {
        val (lines, totalLines) = collectHeadLines(outputText, if (expanded) null else 12)
        val sb = StringBuilder()
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            val firstColon = line.indexOf(':')
            val secondColon = if (firstColon > 0) line.indexOf(':', firstColon + 1) else -1
            if (firstColon > 0 && secondColon > firstColon && line.substring(firstColon + 1, secondColon).all { it.isDigit() }) {
                val prefix = line.substring(0, secondColon + 1)
                val rest = line.substring(secondColon + 1)
                sb.append(InteractiveTheme.accent(prefix)).append(rest)
            } else {
                sb.append(InteractiveTheme.dim(line))
            }
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${totalLines - lines.size} more lines; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderFindBody(outputText: String, expanded: Boolean): String {
        val (lines, totalLines) = collectHeadLines(outputText, if (expanded) null else 12)
        val sb = StringBuilder()
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.endsWith("/")) sb.append(InteractiveTheme.dirEntry(line))
            else sb.append(line)
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${totalLines - lines.size} more files; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderLsBody(outputText: String, expanded: Boolean): String {
        val (lines, totalLines) = collectHeadLines(outputText, if (expanded) null else 15)
        val sb = StringBuilder()
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.endsWith("/")) sb.append(InteractiveTheme.dirEntry(line))
            else sb.append(line)
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${totalLines - lines.size} more entries; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderDefaultBody(outputText: String, expanded: Boolean): String {
        if (expanded) {
            return stripCr(outputText).lineSequence().joinToString("\n") { InteractiveTheme.dim(it) }
        }
        val (lines, totalLines) = collectHeadLines(outputText, maxShow = 8)
        val styled = lines.joinToString("\n") { InteractiveTheme.dim(it) }
        if (totalLines <= 8) return styled
        return "$styled\n${InteractiveTheme.dim("… (+${totalLines - lines.size} more lines; press Ctrl+O to expand)")}"
    }

    /**
     * Renders a unified diff with colored `-`/`+` lines and **word/token-level inline highlights**
     * on paired removed/added lines. When [maxLines] is set, stops computing inline LCS diffs
     * immediately once the visible window is filled while still counting remaining lines in O(1)
     * per line without splitting or allocating hidden lines.
     */
    public fun renderInlineColoredDiff(diffText: String, maxLines: Int? = null): String {
        val len = diffText.length
        var pos = 0
        var finished = false

        fun peekLineRange(): Long {
            val nl = diffText.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val trimEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            return (pos.toLong() shl 32) or (trimEnd.toLong() and 0xFFFFFFFFL)
        }

        fun advanceLine() {
            val nl = diffText.indexOf('\n', pos)
            if (nl < 0) {
                pos = len
                finished = true
            } else {
                pos = nl + 1
            }
        }

        fun countRemainingLines(): Int {
            if (finished) return 0
            var count = 1
            var p = pos
            while (p < len) {
                if (diffText[p] == '\n') count++
                p++
            }
            pos = len
            finished = true
            return count
        }

        fun lineStartsWith(start: Int, end: Int, prefix: String): Boolean {
            if (end - start < prefix.length) return false
            return diffText.regionMatches(start, prefix, 0, prefix.length)
        }

        val rendered = ArrayList<String>(maxLines ?: 32)
        var totalLines = 0

        while (!finished) {
            if (maxLines != null && rendered.size >= maxLines) {
                totalLines += countRemainingLines()
                break
            }
            val range = peekLineRange()
            val start = (range ushr 32).toInt()
            val end = range.toInt()
            when {
                lineStartsWith(start, end, "+++") || lineStartsWith(start, end, "---") || lineStartsWith(start, end, "@@") -> {
                    rendered += InteractiveTheme.diffHunk(diffText.substring(start, end))
                    totalLines++
                    advanceLine()
                }
                end > start && diffText[start] == '-' -> {
                    val room = if (maxLines != null) (maxLines - rendered.size).coerceAtLeast(0) else Int.MAX_VALUE
                    val minusHead = ArrayList<String>(minOf(room, 32))
                    var minusCount = 0
                    while (!finished) {
                        val r = peekLineRange()
                        val s = (r ushr 32).toInt()
                        val e = r.toInt()
                        if (e <= s || diffText[s] != '-' || lineStartsWith(s, e, "---")) break
                        if (minusHead.size < room) {
                            minusHead += diffText.substring(s + 1, e)
                        }
                        minusCount++
                        advanceLine()
                    }
                    val plusHead = ArrayList<String>(minOf(room, 32))
                    var plusCount = 0
                    while (!finished) {
                        val r = peekLineRange()
                        val s = (r ushr 32).toInt()
                        val e = r.toInt()
                        if (e <= s || diffText[s] != '+' || lineStartsWith(s, e, "+++")) break
                        if (plusHead.size < room) {
                            plusHead += diffText.substring(s + 1, e)
                        }
                        plusCount++
                        advanceLine()
                    }
                    totalLines += minusCount + plusCount
                    if (minusCount == plusCount && minusCount > 0) {
                        val needMinus = minOf(minusCount, room)
                        val needPlus = (room - needMinus).coerceAtLeast(0).coerceAtMost(plusCount)
                        val pairCount = maxOf(needMinus, needPlus).coerceAtMost(minOf(minusHead.size, plusHead.size))
                        val pairedMinus = ArrayList<String>(needMinus)
                        val pairedPlus = ArrayList<String>(needPlus)
                        for (k in 0 until pairCount) {
                            val (mLine, pLine) = highlightWordDiffPair(minusHead[k], plusHead[k])
                            if (k < needMinus) pairedMinus += mLine
                            if (k < needPlus) pairedPlus += pLine
                        }
                        rendered.addAll(pairedMinus)
                        rendered.addAll(pairedPlus)
                    } else {
                        val takeMinus = minOf(minusHead.size, room)
                        for (k in 0 until takeMinus) rendered += InteractiveTheme.diffRemove("-${minusHead[k]}")
                        val takePlus = minOf(plusHead.size, (room - takeMinus).coerceAtLeast(0))
                        for (k in 0 until takePlus) rendered += InteractiveTheme.diffAdd("+${plusHead[k]}")
                    }
                }
                end > start && diffText[start] == '+' -> {
                    rendered += InteractiveTheme.diffAdd(diffText.substring(start, end))
                    totalLines++
                    advanceLine()
                }
                else -> {
                    rendered += InteractiveTheme.dim(diffText.substring(start, end))
                    totalLines++
                    advanceLine()
                }
            }
        }
        return if (maxLines != null && totalLines > maxLines) {
            rendered.joinToString("\n") + "\n" +
                InteractiveTheme.dim("… (+${totalLines - maxLines} more diff lines; press Ctrl+O to expand)")
        } else {
            rendered.joinToString("\n")
        }
    }

    /**
     * Computes a token-level LCS diff between an old line and a new line, stripping identical
     * prefix/suffix tokens first and using a single flat 1D DP buffer.
     */
    internal fun highlightWordDiffPair(oldLine: String, newLine: String): Pair<String, String> {
        val oldTokens = tokenizeDiffWords(oldLine)
        val newTokens = tokenizeDiffWords(newLine)
        if (oldTokens.size > 160 || newTokens.size > 160) {
            return InteractiveTheme.diffRemove("-$oldLine") to InteractiveTheme.diffAdd("+$newLine")
        }

        val m = oldTokens.size
        val n = newTokens.size
        val oldKeep = BooleanArray(m)
        val newKeep = BooleanArray(n)

        var prefix = 0
        while (prefix < m && prefix < n && oldTokens[prefix] == newTokens[prefix]) {
            oldKeep[prefix] = true
            newKeep[prefix] = true
            prefix++
        }
        var suffix = 0
        while (suffix < m - prefix && suffix < n - prefix &&
            oldTokens[m - 1 - suffix] == newTokens[n - 1 - suffix]
        ) {
            oldKeep[m - 1 - suffix] = true
            newKeep[n - 1 - suffix] = true
            suffix++
        }

        val mMid = m - prefix - suffix
        val nMid = n - prefix - suffix
        if (mMid > 0 && nMid > 0) {
            val cols = nMid + 1
            val dp = IntArray((mMid + 1) * cols)
            for (a in mMid - 1 downTo 0) {
                val oldTok = oldTokens[prefix + a]
                val rowOff = a * cols
                val nextRowOff = (a + 1) * cols
                for (b in nMid - 1 downTo 0) {
                    dp[rowOff + b] = if (oldTok == newTokens[prefix + b]) {
                        dp[nextRowOff + b + 1] + 1
                    } else {
                        maxOf(dp[nextRowOff + b], dp[rowOff + b + 1])
                    }
                }
            }
            var a = 0
            var b = 0
            while (a < mMid && b < nMid) {
                if (oldTokens[prefix + a] == newTokens[prefix + b]) {
                    oldKeep[prefix + a] = true
                    newKeep[prefix + b] = true
                    a++
                    b++
                } else if (dp[(a + 1) * cols + b] >= dp[a * cols + b + 1]) {
                    a++
                } else {
                    b++
                }
            }
        }

        val minusSb = StringBuilder(oldLine.length + 32)
        appendCoalescedDiffRuns(
            sb = minusSb,
            prefix = "-",
            tokens = oldTokens,
            keep = oldKeep,
            baseStyle = InteractiveTheme::diffRemove,
            inlineStyle = InteractiveTheme::diffRemoveInline,
        )
        val plusSb = StringBuilder(newLine.length + 32)
        appendCoalescedDiffRuns(
            sb = plusSb,
            prefix = "+",
            tokens = newTokens,
            keep = newKeep,
            baseStyle = InteractiveTheme::diffAdd,
            inlineStyle = InteractiveTheme::diffAddInline,
        )
        return minusSb.toString() to plusSb.toString()
    }

    private fun appendCoalescedDiffRuns(
        sb: StringBuilder,
        prefix: String,
        tokens: List<String>,
        keep: BooleanArray,
        baseStyle: (String) -> String,
        inlineStyle: (String) -> String,
    ) {
        if (tokens.isEmpty()) {
            sb.append(baseStyle(prefix))
            return
        }
        val runBuf = StringBuilder(64)
        var i = 0
        if (keep[0]) {
            runBuf.append(prefix)
        } else {
            sb.append(baseStyle(prefix))
        }
        while (i < tokens.size) {
            val isKept = keep[i]
            while (i < tokens.size && keep[i] == isKept) {
                runBuf.append(tokens[i])
                i++
            }
            val seg = runBuf.toString()
            runBuf.clear()
            sb.append(if (isKept) baseStyle(seg) else inlineStyle(seg))
        }
    }

    private fun tokenizeDiffWords(line: String): List<String> {
        if (line.isEmpty()) return emptyList()
        val tokens = ArrayList<String>(16)
        var i = 0
        val len = line.length
        while (i < len) {
            val start = i
            val c = line[i]
            when {
                c.isWhitespace() -> while (i < len && line[i].isWhitespace()) i++
                c.isLetterOrDigit() || c == '_' -> while (i < len && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                else -> i++
            }
            tokens += line.substring(start, i)
        }
        return tokens
    }

    private fun formatShellHeaderTarget(args: JsonObject): String {
        val rawCmd = args.str("command").orEmpty()
        val summary = args.str("summary") ?: args.str("toolSummary") ?: args.str("description")
        val preferred = if (!summary.isNullOrBlank() && ('\n' in rawCmd || rawCmd.length > 72)) {
            summary
        } else {
            rawCmd.ifBlank { summary.orEmpty() }
        }
        val flat = preferred.replace('\n', ' ').trim()
        return if (flat.length > 72) flat.take(69) + "..." else flat
    }

    private fun formatExitBadge(details: JsonObject?): String {
        val code = details?.int("exitCode") ?: return ""
        return if (code == 0) {
            " " + InteractiveTheme.success("[exit 0]")
        } else {
            " " + InteractiveTheme.error("[exit $code]")
        }
    }

    private fun compactArgs(args: JsonObject): String {
        if (args.isEmpty()) return ""
        val maxOut = 72
        val sb = StringBuilder(80)
        sb.append('{')
        var first = true
        for ((k, v) in args) {
            if (!first) sb.append(',')
            first = false
            appendBoundedJsonString(sb, k, maxOut + 4)
            sb.append(':')
            appendBoundedJsonValue(sb, v, maxOut + 4)
            if (sb.length > maxOut) {
                return sb.substring(0, maxOut - 3) + "..."
            }
        }
        sb.append('}')
        return if (sb.length > maxOut) sb.substring(0, maxOut - 3) + "..." else sb.toString()
    }

    private fun appendBoundedJsonString(sb: StringBuilder, text: String, cap: Int) {
        sb.append('"')
        for (i in text.indices) {
            if (sb.length >= cap) return
            when (val c = text[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        if (sb.length < cap) sb.append('"')
    }

    private fun appendBoundedJsonValue(sb: StringBuilder, elem: JsonElement, cap: Int) {
        if (sb.length >= cap) return
        when (elem) {
            is JsonPrimitive -> {
                if (elem.isString) appendBoundedJsonString(sb, elem.content, cap)
                else sb.append(elem.content)
            }
            is JsonArray -> {
                sb.append('[')
                for (idx in elem.indices) {
                    if (sb.length >= cap) return
                    if (idx > 0) sb.append(',')
                    appendBoundedJsonValue(sb, elem[idx], cap)
                }
                if (sb.length < cap) sb.append(']')
            }
            is JsonObject -> {
                sb.append('{')
                var first = true
                for ((k, v) in elem) {
                    if (sb.length >= cap) return
                    if (!first) sb.append(',')
                    first = false
                    appendBoundedJsonString(sb, k, cap)
                    sb.append(':')
                    appendBoundedJsonValue(sb, v, cap)
                }
                if (sb.length < cap) sb.append('}')
            }
        }
    }

    private fun stripCr(text: String): String =
        if ('\r' in text) text.replace("\r\n", "\n") else text

    private fun collectHeadLines(text: String, maxShow: Int?): Pair<List<String>, Int> {
        val len = text.length
        val out = ArrayList<String>(maxShow ?: 32)
        var pos = 0
        var total = 0
        while (true) {
            val nl = text.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val trimEnd = if (rawEnd > pos && text[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            total++
            if (maxShow == null || out.size < maxShow) {
                out.add(text.substring(pos, trimEnd))
            } else {
                // Count remaining newlines in O(1) space with zero String allocations
                var p = if (nl < 0) len else nl + 1
                if (nl >= 0) {
                    total++
                    while (p < len) {
                        if (text[p] == '\n') total++
                        p++
                    }
                }
                break
            }
            if (nl < 0) break
            pos = nl + 1
        }
        return out to total
    }

    private fun collectTailLines(text: String, endExclusive: Int, maxShow: Int): Pair<List<String>, Int> {
        if (endExclusive <= 0) return listOf("") to 1
        var linesFound = 0
        var sliceStart = endExclusive
        var searchPos = endExclusive - 1
        while (searchPos >= 0) {
            val nl = text.lastIndexOf('\n', searchPos)
            linesFound++
            if (nl < 0) {
                sliceStart = 0
                break
            }
            if (linesFound >= maxShow) {
                sliceStart = nl + 1
                break
            }
            searchPos = nl - 1
            if (searchPos < 0) {
                // Leading '\n' at index 0 produces an empty first line
                linesFound++
                sliceStart = 0
                break
            }
        }
        var totalLines = linesFound
        if (sliceStart > 0) {
            var p = 0
            while (p < sliceStart - 1) {
                if (text[p] == '\n') totalLines++
                p++
            }
            totalLines++ // line ending at sliceStart - 1
        }
        val tail = ArrayList<String>(maxShow)
        var pos = sliceStart
        while (true) {
            val nl = text.indexOf('\n', pos)
            val rawEnd = if (nl < 0 || nl >= endExclusive) endExclusive else nl
            val trimEnd = if (rawEnd > pos && text[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            tail.add(text.substring(pos, trimEnd))
            if (nl < 0 || nl >= endExclusive) break
            pos = nl + 1
        }
        return tail to totalLines
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
