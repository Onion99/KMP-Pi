package dev.pik.coding.modes.interactive

import dev.pik.ai.model.PikAiJson
import dev.pik.coding.i18n.S
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.SyntaxHighlight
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
            return elapsedText?.let { InteractiveTheme.warning("${S.toolRunning} · $it") } ?: InteractiveTheme.warning(S.toolRunning)
        }
        val elapsedSuffix = elapsedText?.let { " · $it" }.orEmpty()
        if (state == ToolBoxState.ERROR) {
            return InteractiveTheme.error("${S.toolError}$elapsedSuffix")
        }
        return when (toolName) {
            "read" -> {
                val rawLines = if (outputText.isBlank()) 0 else outputText.count { it == '\n' } + 1
                val lines = if (rawLines > 1 && (outputText.startsWith("Showing lines ") || outputText.startsWith("[Showing lines "))) {
                    rawLines - 1
                } else {
                    rawLines
                }
                InteractiveTheme.muted("${S.toolLinesCount(lines)}$elapsedSuffix")
            }
            "write" -> {
                val content = args.str("content").orEmpty()
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                InteractiveTheme.muted("${S.toolLinesCount(lines)}$elapsedSuffix")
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
            "grep" -> detailsObj?.int("matchCount")?.let { InteractiveTheme.muted("${S.toolMatchesCount(it)}$elapsedSuffix") }.orEmpty()
            "find" -> detailsObj?.int("count")?.let { InteractiveTheme.muted("${S.toolFilesCount(it)}$elapsedSuffix") }.orEmpty()
            "ls" -> detailsObj?.int("count")?.let { InteractiveTheme.muted("${S.toolEntriesCount(it)}$elapsedSuffix") }.orEmpty()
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
        knownNewlineCount: Int = -1,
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
            "bash", "powershell" -> renderShellBody(
                outputText,
                detailsObj,
                expanded,
                isPending = state == ToolBoxState.PENDING,
                knownNewlineCount = knownNewlineCount,
            )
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
                "$colored\n${InteractiveTheme.dim(S.moreErrorLinesExpand(totalLines - lines.size))}"
            } else {
                colored
            }
        }
        val spill = details?.str("fullOutputPath")
        return if (spill != null && spill !in base) {
            base + "\n" + InteractiveTheme.dim(S.toolFullOutput(spill))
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
                sb.append(num).append(InteractiveTheme.primary(highlighted))
            }
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim(S.moreLinesExpand(totalLines - lines.size)))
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
            sb.append(InteractiveTheme.muted((i + 1).toString().padStart(gutterWidth) + "  ")).append(InteractiveTheme.primary(highlighted))
        }
        if (totalLines > lines.size) {
            sb.append('\n').append(InteractiveTheme.dim(S.moreLinesExpand(totalLines - lines.size)))
        }
        return sb.toString()
    }

    private fun renderShellBody(
        outputText: String,
        details: JsonObject?,
        expanded: Boolean,
        isPending: Boolean = false,
        knownNewlineCount: Int = -1,
    ): String {
        var end = outputText.length
        while (end > 0 && outputText[end - 1].isWhitespace()) end--
        val body = if (expanded && !isPending) {
            stripCr(outputText.substring(0, end))
        } else {
            val maxShow = if (expanded) 60 else 12
            val knownTotalLinesAtEnd = if (knownNewlineCount >= 0) {
                var trailingNls = 0
                for (k in end until outputText.length) {
                    if (outputText[k] == '\n') trailingNls++
                }
                (knownNewlineCount - trailingNls + 1).coerceAtLeast(1)
            } else {
                -1
            }
            val (tailLines, totalLines) = collectTailLines(outputText, end, maxShow = maxShow, knownTotalLines = knownTotalLinesAtEnd)
            if (totalLines <= maxShow) {
                tailLines.joinToString("\n")
            } else {
                val omitted = totalLines - tailLines.size
                val hint = if (expanded) {
                    S.earlierLines(omitted)
                } else {
                    S.toolEarlierLinesExpand(omitted)
                }
                InteractiveTheme.dim(hint) + "\n" + tailLines.joinToString("\n")
            }
        }
        val spill = details?.str("fullOutputPath")
        return if (spill != null && spill !in body) {
            body + "\n" + InteractiveTheme.dim(S.toolFullOutput(spill))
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
            sb.append('\n').append(InteractiveTheme.dim(S.toolMoreMatchesExpand(totalLines - lines.size)))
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
            sb.append('\n').append(InteractiveTheme.dim(S.toolMoreFilesExpand(totalLines - lines.size)))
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
            sb.append('\n').append(InteractiveTheme.dim(S.toolMoreEntriesExpand(totalLines - lines.size)))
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
        return "$styled\n${InteractiveTheme.dim(S.moreLinesExpand(totalLines - lines.size))}"
    }

    /**
     * Renders a unified diff with colored `-`/`+` lines and **word/token-level inline highlights**
     * on paired removed/added lines. Streams directly into a single `StringBuilder` using reusable
     * primitive scratch buffers and 32-bit FNV-1a token hashes for zero per-token String/List/DP
     * allocation and zero per-segment ANSI wrapper allocation.
     */
    public fun renderInlineColoredDiff(diffText: String, maxLines: Int? = null): String {
        val len = diffText.length
        val pal = InteractiveTheme.current
        val addPre = pal.diffAddFg
        val addPost = if (addPre.isEmpty()) "" else "\u001B[39m"
        val remPre = pal.diffRemoveFg
        val remPost = if (remPre.isEmpty()) "" else "\u001B[39m"
        val hunkPre = pal.dirFg
        val hunkPost = if (hunkPre.isEmpty()) "" else "\u001B[39m"
        val dimPre = if (pal.fgMuted.isNotEmpty()) pal.fgMuted else "\u001B[2m"
        val dimPost = if (pal.fgMuted.isNotEmpty()) "\u001B[39m" else "\u001B[22m"
        val addInPre = "${pal.diffAddHighlightBg}${pal.diffAddFg}\u001B[1m"
        val remInPre = "${pal.diffRemoveHighlightBg}${pal.diffRemoveFg}\u001B[1m"
        val inPost = "\u001B[22m\u001B[0m"

        val estCap = if (maxLines != null) minOf(len * 3, maxLines * 240).coerceAtLeast(256) else (len * 3).coerceAtLeast(256)
        val out = StringBuilder(estCap)
        var scratch: DiffWordScratch? = null

        var pos = 0
        var curStart = 0
        var curEnd = 0
        var curNextPos = 0
        var finished = false
        run {
            val nl = diffText.indexOf('\n', 0)
            val rawEnd = if (nl < 0) len else nl
            curEnd = if (rawEnd > 0 && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            curNextPos = if (nl < 0) -1 else nl + 1
        }

        var emittedLines = 0
        var totalLines = 0

        while (!finished) {
            if (maxLines != null && emittedLines >= maxLines) {
                var remCount = 1
                var nl = diffText.indexOf('\n', pos)
                while (nl >= 0) {
                    remCount++
                    nl = diffText.indexOf('\n', nl + 1)
                }
                totalLines += remCount
                break
            }
            val start = curStart
            val end = curEnd
            val lineLen = end - start
            val c0 = if (lineLen > 0) diffText[start] else '\u0000'
            when {
                (lineLen >= 3 && ((c0 == '+' && diffText[start + 1] == '+' && diffText[start + 2] == '+') ||
                    (c0 == '-' && diffText[start + 1] == '-' && diffText[start + 2] == '-'))) ||
                    (lineLen >= 2 && c0 == '@' && diffText[start + 1] == '@') -> {
                    if (emittedLines > 0) out.append('\n')
                    out.append(hunkPre).append(diffText, start, end).append(hunkPost)
                    emittedLines++
                    totalLines++
                    if (curNextPos < 0) {
                        finished = true
                    } else {
                        pos = curNextPos
                        curStart = pos
                        val nl = diffText.indexOf('\n', pos)
                        val rawEnd = if (nl < 0) len else nl
                        curEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
                        curNextPos = if (nl < 0) -1 else nl + 1
                    }
                }
                c0 == '-' -> {
                    val room = if (maxLines != null) (maxLines - emittedLines).coerceAtLeast(0) else Int.MAX_VALUE
                    val sc = scratch ?: DiffWordScratch().also { scratch = it }
                    var minusCount = 0
                    var minusStored = 0
                    while (!finished) {
                        val s = curStart
                        val e = curEnd
                        val lLen = e - s
                        if (lLen <= 0 || diffText[s] != '-' ||
                            (lLen >= 3 && diffText[s + 1] == '-' && diffText[s + 2] == '-')
                        ) break
                        if (minusStored < room) {
                            sc.ensureMinusCapacity(minusStored + 1)
                            val off = minusStored shl 1
                            sc.minusSpans[off] = s + 1
                            sc.minusSpans[off + 1] = e
                            minusStored++
                        }
                        minusCount++
                        if (curNextPos < 0) {
                            finished = true
                        } else {
                            pos = curNextPos
                            curStart = pos
                            val nl = diffText.indexOf('\n', pos)
                            val rawEnd = if (nl < 0) len else nl
                            curEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
                            curNextPos = if (nl < 0) -1 else nl + 1
                        }
                    }
                    var plusCount = 0
                    var plusStored = 0
                    while (!finished) {
                        val s = curStart
                        val e = curEnd
                        val lLen = e - s
                        if (lLen <= 0 || diffText[s] != '+' ||
                            (lLen >= 3 && diffText[s + 1] == '+' && diffText[s + 2] == '+')
                        ) break
                        if (plusStored < room) {
                            sc.ensurePlusCapacity(plusStored + 1)
                            val off = plusStored shl 1
                            sc.plusSpans[off] = s + 1
                            sc.plusSpans[off + 1] = e
                            plusStored++
                        }
                        plusCount++
                        if (curNextPos < 0) {
                            finished = true
                        } else {
                            pos = curNextPos
                            curStart = pos
                            val nl = diffText.indexOf('\n', pos)
                            val rawEnd = if (nl < 0) len else nl
                            curEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
                            curNextPos = if (nl < 0) -1 else nl + 1
                        }
                    }
                    totalLines += minusCount + plusCount
                    if (minusCount == plusCount && minusCount > 0) {
                        val needMinus = minOf(minusCount, room)
                        val needPlus = (room - needMinus).coerceAtLeast(0).coerceAtMost(plusCount)
                        val pairCount = maxOf(needMinus, needPlus).coerceAtMost(minOf(minusStored, plusStored))
                        if (minusCount == 1) {
                            val mS = sc.minusSpans[0]
                            val mE = sc.minusSpans[1]
                            val pS = sc.plusSpans[0]
                            val pE = sc.plusSpans[1]
                            if (emittedLines > 0) out.append('\n')
                            val emitPlusBuf = if (needPlus > 0) out else null
                            appendHighlightedWordDiffPair(
                                scratch = sc,
                                oldText = diffText, oldStart = mS, oldEnd = mE,
                                newText = diffText, newStart = pS, newEnd = pE,
                                minusOut = out,
                                plusOut = emitPlusBuf,
                                newlineBeforePlus = true,
                                remPre = remPre, remPost = remPost, remInPre = remInPre,
                                addPre = addPre, addPost = addPost, addInPre = addInPre,
                                inPost = inPost,
                            )
                            emittedLines += 1 + needPlus
                        } else {
                            val pBuf = sc.plusBuf
                            pBuf.setLength(0)
                            for (k in 0 until pairCount) {
                                val off = k shl 1
                                val mS = sc.minusSpans[off]
                                val mE = sc.minusSpans[off + 1]
                                val pS = sc.plusSpans[off]
                                val pE = sc.plusSpans[off + 1]
                                val emitMinus = k < needMinus
                                val emitPlus = k < needPlus
                                if (emitMinus) {
                                    if (emittedLines > 0) out.append('\n')
                                    emittedLines++
                                }
                                if (emitPlus && pBuf.isNotEmpty()) {
                                    pBuf.append('\n')
                                }
                                appendHighlightedWordDiffPair(
                                    scratch = sc,
                                    oldText = diffText, oldStart = mS, oldEnd = mE,
                                    newText = diffText, newStart = pS, newEnd = pE,
                                    minusOut = if (emitMinus) out else null,
                                    plusOut = if (emitPlus) pBuf else null,
                                    newlineBeforePlus = false,
                                    remPre = remPre, remPost = remPost, remInPre = remInPre,
                                    addPre = addPre, addPost = addPost, addInPre = addInPre,
                                    inPost = inPost,
                                )
                            }
                            if (needPlus > 0) {
                                if (emittedLines > 0) out.append('\n')
                                out.append(pBuf)
                                emittedLines += needPlus
                            }
                        }
                    } else {
                        val takeMinus = minOf(minusStored, room)
                        for (k in 0 until takeMinus) {
                            val off = k shl 1
                            if (emittedLines > 0) out.append('\n')
                            out.append(remPre).append('-').append(diffText, sc.minusSpans[off], sc.minusSpans[off + 1]).append(remPost)
                            emittedLines++
                        }
                        val takePlus = minOf(plusStored, (room - takeMinus).coerceAtLeast(0))
                        for (k in 0 until takePlus) {
                            val off = k shl 1
                            if (emittedLines > 0) out.append('\n')
                            out.append(addPre).append('+').append(diffText, sc.plusSpans[off], sc.plusSpans[off + 1]).append(addPost)
                            emittedLines++
                        }
                    }
                }
                c0 == '+' -> {
                    if (emittedLines > 0) out.append('\n')
                    out.append(addPre).append(diffText, start, end).append(addPost)
                    emittedLines++
                    totalLines++
                    if (curNextPos < 0) {
                        finished = true
                    } else {
                        pos = curNextPos
                        curStart = pos
                        val nl = diffText.indexOf('\n', pos)
                        val rawEnd = if (nl < 0) len else nl
                        curEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
                        curNextPos = if (nl < 0) -1 else nl + 1
                    }
                }
                else -> {
                    if (emittedLines > 0) out.append('\n')
                    out.append(dimPre).append(diffText, start, end).append(dimPost)
                    emittedLines++
                    totalLines++
                    if (curNextPos < 0) {
                        finished = true
                    } else {
                        pos = curNextPos
                        curStart = pos
                        val nl = diffText.indexOf('\n', pos)
                        val rawEnd = if (nl < 0) len else nl
                        curEnd = if (rawEnd > pos && diffText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
                        curNextPos = if (nl < 0) -1 else nl + 1
                    }
                }
            }
        }
        if (maxLines != null && totalLines > maxLines) {
            out.append('\n').append(dimPre)
                .append(S.toolMoreDiffLines(totalLines - maxLines))
                .append(dimPost)
        }
        return out.toString()
    }

    private class DiffWordScratch {
        val oldSpans: IntArray = IntArray(320)
        val newSpans: IntArray = IntArray(320)
        val oldHashes: IntArray = IntArray(160)
        val newHashes: IntArray = IntArray(160)
        val oldKeep: BooleanArray = BooleanArray(160)
        val newKeep: BooleanArray = BooleanArray(160)
        var dp: IntArray = IntArray(0)
        var minusSpans: IntArray = IntArray(64)
        var plusSpans: IntArray = IntArray(64)
        val plusBuf: StringBuilder = StringBuilder(256)

        fun ensureDp(size: Int): IntArray {
            if (dp.size < size) {
                dp = IntArray(maxOf(size, dp.size * 2))
            }
            return dp
        }

        fun ensureMinusCapacity(count: Int) {
            val need = count shl 1
            if (minusSpans.size < need) minusSpans = minusSpans.copyOf(maxOf(need, minusSpans.size * 2))
        }

        fun ensurePlusCapacity(count: Int) {
            val need = count shl 1
            if (plusSpans.size < need) plusSpans = plusSpans.copyOf(maxOf(need, plusSpans.size * 2))
        }
    }

    /**
     * Computes a zero-String-token LCS diff between an old line and a new line using packed
     * `IntArray` token offsets, 32-bit FNV-1a token hashes, `String.regionMatches`, prefix/suffix
     * trimming, and a reusable flat 1D DP buffer.
     */
    internal fun highlightWordDiffPair(oldLine: String, newLine: String): Pair<String, String> {
        val pal = InteractiveTheme.current
        val addPre = pal.diffAddFg
        val addPost = if (addPre.isEmpty()) "" else "\u001B[39m"
        val remPre = pal.diffRemoveFg
        val remPost = if (remPre.isEmpty()) "" else "\u001B[39m"
        val addInPre = "${pal.diffAddHighlightBg}${pal.diffAddFg}\u001B[1m"
        val remInPre = "${pal.diffRemoveHighlightBg}${pal.diffRemoveFg}\u001B[1m"
        val inPost = "\u001B[22m\u001B[0m"
        val minusSb = StringBuilder(oldLine.length + 128)
        val plusSb = StringBuilder(newLine.length + 128)
        appendHighlightedWordDiffPair(
            scratch = DiffWordScratch(),
            oldText = oldLine, oldStart = 0, oldEnd = oldLine.length,
            newText = newLine, newStart = 0, newEnd = newLine.length,
            minusOut = minusSb,
            plusOut = plusSb,
            newlineBeforePlus = false,
            remPre = remPre, remPost = remPost, remInPre = remInPre,
            addPre = addPre, addPost = addPost, addInPre = addInPre,
            inPost = inPost,
        )
        return minusSb.toString() to plusSb.toString()
    }

    private fun appendHighlightedWordDiffPair(
        scratch: DiffWordScratch,
        oldText: String,
        oldStart: Int,
        oldEnd: Int,
        newText: String,
        newStart: Int,
        newEnd: Int,
        minusOut: StringBuilder?,
        plusOut: StringBuilder?,
        newlineBeforePlus: Boolean,
        remPre: String,
        remPost: String,
        remInPre: String,
        addPre: String,
        addPost: String,
        addInPre: String,
        inPost: String,
    ) {
        val m = tokenizeDiffWordSpansInto(oldText, oldStart, oldEnd, 160, scratch.oldSpans, scratch.oldHashes)
        val n = if (m >= 0) {
            tokenizeDiffWordSpansInto(newText, newStart, newEnd, 160, scratch.newSpans, scratch.newHashes)
        } else -1

        if (m < 0 || n < 0) {
            minusOut?.append(remPre)?.append('-')?.append(oldText, oldStart, oldEnd)?.append(remPost)
            if (plusOut != null) {
                if (newlineBeforePlus) plusOut.append('\n')
                plusOut.append(addPre).append('+').append(newText, newStart, newEnd).append(addPost)
            }
            return
        }

        val oldSpans = scratch.oldSpans
        val newSpans = scratch.newSpans
        val oldHashes = scratch.oldHashes
        val newHashes = scratch.newHashes
        val oldKeep = scratch.oldKeep
        val newKeep = scratch.newKeep
        for (i in 0 until m) oldKeep[i] = false
        for (i in 0 until n) newKeep[i] = false

        var prefix = 0
        while (prefix < m && prefix < n &&
            oldHashes[prefix] == newHashes[prefix] &&
            tokenSpanEquals(oldText, oldSpans, prefix, newText, newSpans, prefix)
        ) {
            oldKeep[prefix] = true
            newKeep[prefix] = true
            prefix++
        }
        var suffix = 0
        while (suffix < m - prefix && suffix < n - prefix &&
            oldHashes[m - 1 - suffix] == newHashes[n - 1 - suffix] &&
            tokenSpanEquals(oldText, oldSpans, m - 1 - suffix, newText, newSpans, n - 1 - suffix)
        ) {
            oldKeep[m - 1 - suffix] = true
            newKeep[n - 1 - suffix] = true
            suffix++
        }

        val mMid = m - prefix - suffix
        val nMid = n - prefix - suffix
        // Bound LCS DP cell budget so expanded Ctrl+O diffs on wide/minified lines never freeze UI;
        // common prefix/suffix tokens are already preserved above in O(M+N).
        if (mMid > 0 && nMid > 0 && mMid.toLong() * nMid.toLong() <= 4_096L) {
            val cols = nMid + 1
            val dpSize = (mMid + 1) * cols
            val dp = scratch.ensureDp(dpSize)
            // Zero the bottom sentinel row and right sentinel column only (every other cell is overwritten).
            val lastRowOff = mMid * cols
            for (b in 0..nMid) dp[lastRowOff + b] = 0
            for (a in 0 until mMid) dp[a * cols + nMid] = 0

            for (a in mMid - 1 downTo 0) {
                val aTok = prefix + a
                val aHash = oldHashes[aTok]
                val rowOff = a * cols
                val nextRowOff = (a + 1) * cols
                for (b in nMid - 1 downTo 0) {
                    val bTok = prefix + b
                    dp[rowOff + b] = if (aHash == newHashes[bTok] &&
                        tokenSpanEquals(oldText, oldSpans, aTok, newText, newSpans, bTok)
                    ) {
                        dp[nextRowOff + b + 1] + 1
                    } else {
                        val down = dp[nextRowOff + b]
                        val right = dp[rowOff + b + 1]
                        if (down >= right) down else right
                    }
                }
            }
            var a = 0
            var b = 0
            while (a < mMid && b < nMid) {
                val aTok = prefix + a
                val bTok = prefix + b
                if (oldHashes[aTok] == newHashes[bTok] &&
                    tokenSpanEquals(oldText, oldSpans, aTok, newText, newSpans, bTok)
                ) {
                    oldKeep[aTok] = true
                    newKeep[bTok] = true
                    a++
                    b++
                } else if (dp[(a + 1) * cols + b] >= dp[a * cols + b + 1]) {
                    a++
                } else {
                    b++
                }
            }
        }

        if (minusOut != null) {
            appendCoalescedDiffRunsDirect(
                sb = minusOut,
                prefixChar = '-',
                text = oldText,
                spans = oldSpans,
                count = m,
                keep = oldKeep,
                basePre = remPre,
                basePost = remPost,
                inlinePre = remInPre,
                inlinePost = inPost,
            )
        }
        if (plusOut != null) {
            if (newlineBeforePlus) plusOut.append('\n')
            appendCoalescedDiffRunsDirect(
                sb = plusOut,
                prefixChar = '+',
                text = newText,
                spans = newSpans,
                count = n,
                keep = newKeep,
                basePre = addPre,
                basePost = addPost,
                inlinePre = addInPre,
                inlinePost = inPost,
            )
        }
    }

    private fun tokenSpanEquals(
        a: String,
        aSpans: IntArray,
        aIdx: Int,
        b: String,
        bSpans: IntArray,
        bIdx: Int,
    ): Boolean {
        val aOff = aIdx shl 1
        val aS = aSpans[aOff]
        val aLen = aSpans[aOff + 1] - aS
        val bOff = bIdx shl 1
        val bS = bSpans[bOff]
        if (aLen != bSpans[bOff + 1] - bS) return false
        return a.regionMatches(aS, b, bS, aLen)
    }

    private fun appendCoalescedDiffRunsDirect(
        sb: StringBuilder,
        prefixChar: Char,
        text: String,
        spans: IntArray,
        count: Int,
        keep: BooleanArray,
        basePre: String,
        basePost: String,
        inlinePre: String,
        inlinePost: String,
    ) {
        if (count == 0) {
            sb.append(basePre).append(prefixChar).append(basePost)
            return
        }
        var i = 0
        var prependPrefix = false
        if (keep[0]) {
            prependPrefix = true
        } else {
            sb.append(basePre).append(prefixChar).append(basePost)
        }
        while (i < count) {
            val isKept = keep[i]
            val runStartChar = spans[i shl 1]
            var runEndChar = spans[(i shl 1) + 1]
            i++
            while (i < count && keep[i] == isKept) {
                runEndChar = spans[(i shl 1) + 1]
                i++
            }
            if (isKept) {
                sb.append(basePre)
                if (prependPrefix) {
                    prependPrefix = false
                    sb.append(prefixChar)
                }
                sb.append(text, runStartChar, runEndChar).append(basePost)
            } else {
                sb.append(inlinePre)
                if (prependPrefix) {
                    prependPrefix = false
                    sb.append(prefixChar)
                }
                sb.append(text, runStartChar, runEndChar).append(inlinePost)
            }
        }
    }

    /** Packs `(start, end)` token spans and 32-bit FNV-1a hashes into caller-owned arrays; returns `-1` if > [maxTokens]. */
    private fun tokenizeDiffWordSpansInto(
        text: String,
        startPos: Int,
        endPos: Int,
        maxTokens: Int,
        outSpans: IntArray,
        outHashes: IntArray,
    ): Int {
        if (startPos >= endPos) return 0
        var count = 0
        var i = startPos
        while (i < endPos) {
            if (count >= maxTokens) return -1
            val tokStart = i
            val c = text[i]
            var h = -2128831035 // 0x811C9DC5 FNV-1a 32-bit offset basis
            when {
                c == ' ' || c == '\t' || c.isWhitespace() -> {
                    while (i < endPos) {
                        val ch = text[i]
                        if (ch != ' ' && ch != '\t' && !ch.isWhitespace()) break
                        h = (h xor ch.code) * 16777619
                        i++
                    }
                }
                (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c.isLetterOrDigit() -> {
                    while (i < endPos) {
                        val ch = text[i]
                        if (!((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch.isLetterOrDigit())) break
                        h = (h xor ch.code) * 16777619
                        i++
                    }
                }
                else -> {
                    h = (h xor c.code) * 16777619
                    i++
                }
            }
            val off = count shl 1
            outSpans[off] = tokStart
            outSpans[off + 1] = i
            outHashes[count] = h
            count++
        }
        return count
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
                // Count remaining newlines in O(1) space using SIMD indexOf('\n')
                if (nl >= 0) {
                    total++
                    var nextNl = text.indexOf('\n', nl + 1)
                    while (nextNl >= 0) {
                        total++
                        nextNl = text.indexOf('\n', nextNl + 1)
                    }
                }
                break
            }
            if (nl < 0) break
            pos = nl + 1
        }
        return out to total
    }

    private fun collectTailLines(
        text: String,
        endExclusive: Int,
        maxShow: Int,
        knownTotalLines: Int = -1,
    ): Pair<List<String>, Int> {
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
        val totalLines: Int = if (knownTotalLines > 0) {
            knownTotalLines
        } else {
            var count = linesFound
            if (sliceStart > 0) {
                val limit = sliceStart - 1
                var nl = text.indexOf('\n', 0)
                while (nl in 0 until limit) {
                    count++
                    nl = text.indexOf('\n', nl + 1)
                }
                count++ // line ending at sliceStart - 1
            }
            count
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
