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

    public fun renderHeader(
        toolName: String,
        args: JsonObject,
        state: ToolBoxState,
        details: JsonElement?,
    ): String {
        val icon = when (state) {
            ToolBoxState.PENDING -> InteractiveTheme.warning("⋯")
            ToolBoxState.SUCCESS -> InteractiveTheme.success("✓")
            ToolBoxState.ERROR -> InteractiveTheme.error("✗")
        }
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
                "$icon ${AnsiColors.bold("read")} ${InteractiveTheme.accent(path + range)}"
            }
            "edit" -> {
                val path = args.str("path") ?: "?"
                val editCount = (args["edits"] as? JsonArray)?.size ?: 1
                val firstLine = detailsObj?.int("firstChangedLine")
                val loc = firstLine?.let { ":$it" }.orEmpty()
                val plural = if (editCount == 1) "1 edit" else "$editCount edits"
                "$icon ${AnsiColors.bold("edit")} ${InteractiveTheme.accent(path + loc)} ${InteractiveTheme.dim("($plural)")}"
            }
            "write" -> {
                val path = args.str("path") ?: "?"
                val content = args.str("content").orEmpty()
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                "$icon ${AnsiColors.bold("write")} ${InteractiveTheme.accent(path)} ${InteractiveTheme.dim("($lines lines)")}"
            }
            "bash" -> {
                val cmd = args.str("command")?.replace('\n', ' ')?.let { if (it.length > 72) it.take(69) + "..." else it } ?: ""
                val exitBadge = formatExitBadge(detailsObj)
                "$icon ${AnsiColors.bold("$")} ${InteractiveTheme.accent(cmd)}$exitBadge"
            }
            "powershell" -> {
                val cmd = args.str("command")?.replace('\n', ' ')?.let { if (it.length > 72) it.take(69) + "..." else it } ?: ""
                val exitBadge = formatExitBadge(detailsObj)
                "$icon ${AnsiColors.bold("PS>")} ${InteractiveTheme.accent(cmd)}$exitBadge"
            }
            "grep" -> {
                val pat = args.str("pattern") ?: ""
                val path = args.str("path")?.takeIf { it != "." }?.let { " in $it" }.orEmpty()
                val glob = args.str("glob")?.let { " ($it)" }.orEmpty()
                val count = detailsObj?.int("matchCount")?.let { " — $it match(es)" }.orEmpty()
                "$icon ${AnsiColors.bold("grep")} ${InteractiveTheme.accent("/$pat/")}${InteractiveTheme.dim(path + glob + count)}"
            }
            "find" -> {
                val pat = args.str("pattern") ?: "*"
                val path = args.str("path")?.takeIf { it != "." }?.let { " in $it" }.orEmpty()
                val count = detailsObj?.int("count")?.let { " — $it file(s)" }.orEmpty()
                "$icon ${AnsiColors.bold("find")} ${InteractiveTheme.accent(pat)}${InteractiveTheme.dim(path + count)}"
            }
            "ls" -> {
                val path = args.str("path") ?: "."
                val count = detailsObj?.int("count")?.let { " ($it entries)" }.orEmpty()
                "$icon ${AnsiColors.bold("ls")} ${InteractiveTheme.accent(path)}${InteractiveTheme.dim(count)}"
            }
            else -> {
                if (toolName.startsWith("mcp__") || toolName.startsWith("list_mcp_") ||
                    toolName.startsWith("read_mcp_") || toolName == "mcp_load_tools" || toolName == "get_mcp_prompt"
                ) {
                    val srv = detailsObj?.str("server")
                    val mcpTool = detailsObj?.str("tool")
                    val badge = if (srv != null && mcpTool != null) "$srv/$mcpTool" else toolName
                    val summary = compactArgs(args)
                    "$icon ${InteractiveTheme.toolBadge("[MCP]")} ${AnsiColors.bold(badge)} ${InteractiveTheme.dim(summary)}"
                } else {
                    "$icon ${AnsiColors.bold(toolName)} ${InteractiveTheme.dim(compactArgs(args))}"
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
    ): String? {
        val detailsObj = details as? JsonObject
        val cleanOut = if ('\r' in outputText) outputText.replace("\r\n", "\n") else outputText
        if (cleanOut.isBlank() && toolName != "write") return null

        return when (toolName) {
            "read" -> renderReadBody(args, cleanOut, expanded)
            "edit" -> renderEditBody(cleanOut, detailsObj, expanded)
            "write" -> renderWriteBody(args, cleanOut, expanded)
            "bash", "powershell" -> renderShellBody(cleanOut, detailsObj, expanded)
            "grep" -> renderGrepBody(cleanOut, expanded)
            "find" -> renderFindBody(cleanOut, expanded)
            "ls" -> renderLsBody(cleanOut, expanded)
            else -> renderDefaultBody(cleanOut, expanded)
        }
    }

    private fun renderReadBody(args: JsonObject, outputText: String, expanded: Boolean): String {
        val lang = SyntaxHighlight.detectLanguageFromPath(args.str("path"))
        val startOffset = (args.int("offset") ?: 1).coerceAtLeast(1)
        val lines = outputText.split('\n')
        val maxShow = if (expanded) lines.size else minOf(lines.size, 10)
        val sb = StringBuilder()
        for (i in 0 until maxShow) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.startsWith("[Showing lines ") || line.startsWith("[More lines remain")) {
                sb.append(InteractiveTheme.dim(line))
            } else {
                val num = InteractiveTheme.dim((startOffset + i).toString().padStart(4) + " │ ")
                val highlighted = if (lang != null) {
                    SyntaxHighlight.highlightLine(line, lang, InteractiveTheme.current.syntax)
                } else {
                    line
                }
                sb.append(num).append(highlighted)
            }
        }
        if (lines.size > maxShow) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${lines.size - maxShow} more lines; press Ctrl+O to expand)"))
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
        if (content.isNullOrEmpty()) return InteractiveTheme.dim(outputText)
        val lang = SyntaxHighlight.detectLanguageFromPath(args.str("path"))
        val lines = content.replace("\r\n", "\n").split('\n')
        val maxShow = if (expanded) lines.size else minOf(lines.size, 8)
        val sb = StringBuilder()
        for (i in 0 until maxShow) {
            if (i > 0) sb.append('\n')
            val highlighted = if (lang != null) {
                SyntaxHighlight.highlightLine(lines[i], lang, InteractiveTheme.current.syntax)
            } else {
                lines[i]
            }
            sb.append(InteractiveTheme.dim((i + 1).toString().padStart(4) + " │ ")).append(highlighted)
        }
        if (lines.size > maxShow) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${lines.size - maxShow} more lines; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderShellBody(outputText: String, details: JsonObject?, expanded: Boolean): String {
        val lines = outputText.trimEnd().split('\n')
        val body = if (expanded || lines.size <= 12) {
            lines.joinToString("\n")
        } else {
            val omitted = lines.size - 12
            InteractiveTheme.dim("… ($omitted earlier lines; press Ctrl+O to expand)\n") +
                lines.takeLast(12).joinToString("\n")
        }
        val spill = details?.str("fullOutputPath")
        return if (spill != null && spill !in body) {
            body + "\n" + InteractiveTheme.dim("Full output: $spill")
        } else {
            body
        }
    }

    private fun renderGrepBody(outputText: String, expanded: Boolean): String {
        val lines = outputText.split('\n')
        val maxShow = if (expanded) lines.size else minOf(lines.size, 12)
        val sb = StringBuilder()
        for (i in 0 until maxShow) {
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
        if (lines.size > maxShow) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${lines.size - maxShow} more lines; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderFindBody(outputText: String, expanded: Boolean): String {
        val lines = outputText.split('\n')
        val maxShow = if (expanded) lines.size else minOf(lines.size, 12)
        val sb = StringBuilder()
        for (i in 0 until maxShow) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.endsWith("/")) sb.append(InteractiveTheme.dirEntry(line))
            else sb.append(line)
        }
        if (lines.size > maxShow) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${lines.size - maxShow} more files; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderLsBody(outputText: String, expanded: Boolean): String {
        val lines = outputText.split('\n')
        val maxShow = if (expanded) lines.size else minOf(lines.size, 15)
        val sb = StringBuilder()
        for (i in 0 until maxShow) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.endsWith("/")) sb.append(InteractiveTheme.dirEntry(line))
            else sb.append(line)
        }
        if (lines.size > maxShow) {
            sb.append('\n').append(InteractiveTheme.dim("… (+${lines.size - maxShow} more entries; press Ctrl+O to expand)"))
        }
        return sb.toString()
    }

    private fun renderDefaultBody(outputText: String, expanded: Boolean): String {
        val lines = outputText.split('\n')
        if (expanded || lines.size <= 8) return InteractiveTheme.dim(outputText)
        val head = lines.take(8).joinToString("\n")
        return InteractiveTheme.dim("$head\n… (+${lines.size - 8} more lines; press Ctrl+O to expand)")
    }

    /**
     * Renders a unified diff with colored `-`/`+` lines and **word/token-level inline highlights**
     * on paired removed/added lines.
     */
    public fun renderInlineColoredDiff(diffText: String, maxLines: Int? = null): String {
        val rawLines = diffText.replace("\r\n", "\n").split('\n')
        val rendered = ArrayList<String>(rawLines.size)
        var i = 0
        while (i < rawLines.size) {
            val line = rawLines[i]
            when {
                line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@") -> {
                    rendered += InteractiveTheme.accent(line)
                    i++
                }
                line.startsWith("-") -> {
                    val minusBlock = mutableListOf<String>()
                    while (i < rawLines.size && rawLines[i].startsWith("-") && !rawLines[i].startsWith("---")) {
                        minusBlock += rawLines[i].substring(1)
                        i++
                    }
                    val plusBlock = mutableListOf<String>()
                    while (i < rawLines.size && rawLines[i].startsWith("+") && !rawLines[i].startsWith("+++")) {
                        plusBlock += rawLines[i].substring(1)
                        i++
                    }
                    if (minusBlock.size == plusBlock.size && minusBlock.isNotEmpty()) {
                        val pairedMinus = ArrayList<String>(minusBlock.size)
                        val pairedPlus = ArrayList<String>(plusBlock.size)
                        for (k in minusBlock.indices) {
                            val (mLine, pLine) = highlightWordDiffPair(minusBlock[k], plusBlock[k])
                            pairedMinus += mLine
                            pairedPlus += pLine
                        }
                        rendered.addAll(pairedMinus)
                        rendered.addAll(pairedPlus)
                    } else {
                        for (m in minusBlock) rendered += InteractiveTheme.diffRemove("-$m")
                        for (p in plusBlock) rendered += InteractiveTheme.diffAdd("+$p")
                    }
                }
                line.startsWith("+") -> {
                    rendered += InteractiveTheme.diffAdd(line)
                    i++
                }
                else -> {
                    rendered += InteractiveTheme.dim(line)
                    i++
                }
            }
        }
        return if (maxLines != null && rendered.size > maxLines) {
            rendered.take(maxLines).joinToString("\n") + "\n" +
                InteractiveTheme.dim("… (+${rendered.size - maxLines} more diff lines; press Ctrl+O to expand)")
        } else {
            rendered.joinToString("\n")
        }
    }

    /**
     * Computes a token-level LCS diff between an old line and a new line, highlighting only the
     * changed words/tokens with background emphasis.
     */
    internal fun highlightWordDiffPair(oldLine: String, newLine: String): Pair<String, String> {
        val oldTokens = tokenizeDiffWords(oldLine)
        val newTokens = tokenizeDiffWords(newLine)
        if (oldTokens.size > 160 || newTokens.size > 160) {
            return InteractiveTheme.diffRemove("-$oldLine") to InteractiveTheme.diffAdd("+$newLine")
        }

        val m = oldTokens.size
        val n = newTokens.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (a in m - 1 downTo 0) {
            for (b in n - 1 downTo 0) {
                dp[a][b] = if (oldTokens[a] == newTokens[b]) {
                    dp[a + 1][b + 1] + 1
                } else {
                    maxOf(dp[a + 1][b], dp[a][b + 1])
                }
            }
        }

        val oldKeep = BooleanArray(m)
        val newKeep = BooleanArray(n)
        var a = 0
        var b = 0
        while (a < m && b < n) {
            if (oldTokens[a] == newTokens[b]) {
                oldKeep[a] = true
                newKeep[b] = true
                a++
                b++
            } else if (dp[a + 1][b] >= dp[a][b + 1]) {
                a++
            } else {
                b++
            }
        }

        val minusSb = StringBuilder().append(InteractiveTheme.diffRemove("-"))
        for (idx in oldTokens.indices) {
            minusSb.append(
                if (oldKeep[idx]) InteractiveTheme.diffRemove(oldTokens[idx])
                else InteractiveTheme.diffRemoveInline(oldTokens[idx]),
            )
        }
        val plusSb = StringBuilder().append(InteractiveTheme.diffAdd("+"))
        for (idx in newTokens.indices) {
            plusSb.append(
                if (newKeep[idx]) InteractiveTheme.diffAdd(newTokens[idx])
                else InteractiveTheme.diffAddInline(newTokens[idx]),
            )
        }
        return minusSb.toString() to plusSb.toString()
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
        val raw = PiAiJson.encodeToString(JsonObject.serializer(), args)
        return if (raw.length > 72) raw.take(69) + "..." else raw
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
