package dev.pi.coding.modes.interactive

import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asToolResultOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ToolCall
import dev.pi.coding.session.BranchSummaryEntry
import dev.pi.coding.session.CompactionEntry
import dev.pi.coding.session.CustomEntry
import dev.pi.coding.session.CustomMessageEntry
import dev.pi.coding.session.ModelChangeEntry
import dev.pi.coding.session.SessionMessageEntry
import dev.pi.coding.session.SessionTreeNode
import dev.pi.coding.session.ThinkingLevelChangeEntry
import dev.pi.tui.core.Component
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.prevGraphemeStart
import dev.pi.tui.util.renderFakeCursor
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.truncateToWidth

internal class SessionTreePicker(
    roots: List<SessionTreeNode>,
    private val currentLeaf: String?,
    private val terminalRows: () -> Int,
    private val keybindings: KeybindingsManager,
    private val onSelect: (String) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true
    private class Row(
        val node: SessionTreeNode,
        val parent: Int,
        val depth: Int,
        val last: Boolean,
        val cleanId: String,
        val cleanLabel: String,
        val cleanTimestamp: String,
        val preview: String,
        val searchText: String,
    )

    private val rows = ArrayList<Row>()
    private var visibleRowIndices: IntArray = IntArray(0)
    private var query: String = ""
    private var selected = 0
    private var cachedWidth: Int = -1
    private var cachedPageSize: Int = -1
    private var cachedSelected: Int = -1
    private var cachedQuery: String = ""
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private val pageSize get() = (terminalRows() - if (query.isNotEmpty()) 8 else 6).coerceIn(1, 12)

    override fun invalidate() {
        cachedLines = null
    }

    init {
        val pending = ArrayDeque<TempRow>()
        fun enqueue(nodes: List<SessionTreeNode>, parent: Int, depth: Int) {
            for (i in nodes.indices.reversed()) {
                pending.addLast(TempRow(nodes[i], parent, depth, i == nodes.lastIndex))
            }
        }
        enqueue(roots, -1, 0)
        while (pending.isNotEmpty()) {
            val tmp = pending.removeLast()
            val idx = rows.size
            val cleanId = clean(tmp.node.entry.id, 64)
            val cleanLabel = tmp.node.label?.let { "[" + clean(it, 32) + "] " }.orEmpty()
            val cleanTs = clean(tmp.node.entry.timestamp, 32)
            val previewText = buildPreview(tmp.node, 160)
            val search = "${tmp.node.entry.id} ${tmp.node.label.orEmpty()} $previewText".lowercase()
            rows.add(Row(tmp.node, tmp.parent, tmp.depth, tmp.last, cleanId, cleanLabel, cleanTs, previewText, search))
            enqueue(tmp.node.children, idx, tmp.depth + 1)
        }
        visibleRowIndices = IntArray(rows.size) { it }
        selected = 0
    }

    private class TempRow(val node: SessionTreeNode, val parent: Int, val depth: Int, val last: Boolean)

    private fun applyFilter(preserveSelectedRow: Boolean = false) {
        val prevRowIdx = if (preserveSelectedRow && visibleRowIndices.isNotEmpty()) {
            visibleRowIndices[selected.coerceIn(0, visibleRowIndices.lastIndex)]
        } else {
            -1
        }
        if (query.isEmpty()) {
            visibleRowIndices = IntArray(rows.size) { it }
            selected = if (prevRowIdx in rows.indices) prevRowIdx else 0
        } else {
            val needle = query.lowercase()
            val matched = ArrayList<Int>()
            for (i in rows.indices) {
                if (needle in rows[i].searchText) matched.add(i)
            }
            visibleRowIndices = IntArray(matched.size) { matched[it] }
            selected = 0
        }
        cachedLines = null
    }

    override fun handleInput(data: String) {
        val key = parseKey(data)
        val actions = if (key != null) keybindings.actionsForParsedKey(key) else emptySet()
        if (key == "ctrl+c") return onCancel()
        if ("tui.select.cancel" in actions) {
            if (query.isNotEmpty()) {
                query = ""
                applyFilter(preserveSelectedRow = true)
            } else {
                onCancel()
            }
            return
        }
        if (key == "backspace" || "tui.editor.backspace" in actions) {
            if (query.isNotEmpty()) {
                query = query.substring(0, prevGraphemeStart(query, query.length))
                applyFilter(preserveSelectedRow = query.isEmpty())
            }
            return
        }
        if (key == "ctrl+u" || "tui.editor.deleteToLineStart" in actions) {
            if (query.isNotEmpty()) {
                query = ""
                applyFilter(preserveSelectedRow = true)
            }
            return
        }
        if (key == null || (actions.isEmpty() && key !in NAV_KEYS)) {
            val printable = decodePrintableKey(data)
            if (printable != null) {
                query += printable
                applyFilter()
                return
            }
        }
        if (visibleRowIndices.isEmpty()) return
        val rowIndex = visibleRowIndices[selected.coerceIn(0, visibleRowIndices.lastIndex)]
        val row = rows[rowIndex]
        when {
            "tui.select.confirm" in actions -> onSelect(row.node.entry.id)
            "tui.select.up" in actions -> {
                selected = if (selected == 0) visibleRowIndices.lastIndex else selected - 1
                cachedLines = null
            }
            "tui.select.down" in actions -> {
                selected = if (selected == visibleRowIndices.lastIndex) 0 else selected + 1
                cachedLines = null
            }
            "tui.select.pageUp" in actions -> {
                selected = (selected - pageSize).coerceAtLeast(0)
                cachedLines = null
            }
            "tui.select.pageDown" in actions -> {
                selected = (selected + pageSize).coerceAtMost(visibleRowIndices.lastIndex)
                cachedLines = null
            }
            key == "home" -> {
                selected = 0
                cachedLines = null
            }
            key == "end" -> {
                selected = visibleRowIndices.lastIndex
                cachedLines = null
            }
            key == "left" && query.isEmpty() && row.parent >= 0 -> {
                selected = row.parent
                cachedLines = null
            }
            key == "right" && query.isEmpty() && row.node.children.isNotEmpty() -> {
                selected = (rowIndex + 1).coerceAtMost(visibleRowIndices.lastIndex)
                cachedLines = null
            }
        }
    }

    override fun render(width: Int): List<String> {
        if (rows.isEmpty()) return emptyList()
        val page = pageSize
        val themeVer = InteractiveTheme.version
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedPageSize == page &&
            cachedSelected == selected &&
            cachedQuery == query &&
            cachedThemeVersion == themeVer
        ) {
            return existing
        }
        val out = ArrayList<String>(page + 4)
        if (query.isNotEmpty()) {
            val qDisplay = InteractiveTheme.accent("⌕ ") +
                InteractiveTheme.primary(query) + CURSOR_MARKER + renderFakeCursor(" ")
            val badge = InteractiveTheme.muted("(${visibleRowIndices.size}/${rows.size})")
            out += truncateToWidth(spreadLeftRight(qDisplay, badge, width), width)
            out += InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(0)))
        }
        if (visibleRowIndices.isEmpty()) {
            out += InteractiveTheme.muted(truncateToWidth("  (no matching entries; Esc clears filter)", width))
        } else {
            val visCount = visibleRowIndices.size
            val safeSelected = selected.coerceIn(0, visCount - 1)
            val count = minOf(page, visCount)
            val start = (safeSelected - count / 2).coerceIn(0, visCount - count)
            for (v in start until start + count) {
                val row = rows[visibleRowIndices[v]]
                val isSelected = v == safeSelected
                val marker = if (isSelected) "→" else " "
                val active = if (row.node.entry.id == currentLeaf) "*" else " "
                val branch = when {
                    row.depth == 0 -> ""
                    width < 36 -> if (row.last) "└ " else "├ "
                    else -> indent(row) + if (row.last) "└─ " else "├─ "
                }
                val label = row.cleanLabel
                val id = row.cleanId
                val previewText = row.preview
                if (isSelected) {
                    val plain = "$marker$active $id $branch$label$previewText"
                    val line = truncateToWidth(plain, width)
                    out += InteractiveTheme.fillSurface(
                        InteractiveTheme.accentBold(line),
                        width,
                        InteractiveTheme.current.bgSelected,
                    )
                } else {
                    val activeStyled = if (active == "*") InteractiveTheme.accent("*") else " "
                    val styled = buildString {
                        append(marker).append(activeStyled).append(' ')
                        append(InteractiveTheme.muted(id)).append(' ')
                        if (branch.isNotEmpty()) append(InteractiveTheme.borderSubtle(branch))
                        if (label.isNotEmpty()) append(InteractiveTheme.accent(label))
                        append(InteractiveTheme.primary(previewText))
                    }
                    out += truncateToWidth(styled, width)
                }
            }
            val row = rows[visibleRowIndices[safeSelected]]
            val current = if (row.node.entry.id == currentLeaf) " (current)" else ""
            val position = "  " + (safeSelected + 1) + "/" + visCount + current
            val timestamp = row.cleanTimestamp
            val date = if (width >= position.length + 2 + timestamp.length) timestamp else timestamp.take(10)
            val hint = when {
                width < 72 -> ""
                query.isNotEmpty() -> "  Type filter  Esc clear"
                else -> "  ← parent  → child  Type filter  Esc close"
            }
            out += InteractiveTheme.dim(truncateToWidth("$position  $date$hint", width))
        }
        cachedWidth = width
        cachedPageSize = page
        cachedSelected = selected
        cachedQuery = query
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private fun indent(row: Row): String {
        val parts = mutableListOf<String>()
        var index = row.parent
        while (index >= 0 && parts.size < 2 && rows[index].parent >= 0) {
            parts.add(if (rows[index].last) "  " else "│ ")
            index = rows[index].parent
        }
        return (if (row.depth > 3) "… " else "") + parts.asReversed().joinToString("")
    }

    private fun buildPreview(node: SessionTreeNode, width: Int): String = when (val entry = node.entry) {
        is CustomEntry -> clean(entry.customType, width)
        is CustomMessageEntry -> clean("${entry.customType}: ${extractTextPreview(entry.content, width)}", width)
        is CompactionEntry -> clean("compaction (${entry.tokensBefore} tok): ${entry.summary}", width)
        is BranchSummaryEntry -> clean("branch summary: ${entry.summary}", width)
        is ModelChangeEntry -> clean("model ${entry.provider}/${entry.modelId}", width)
        is ThinkingLevelChangeEntry -> clean("thinking ${entry.thinkingLevel}", width)
        is SessionMessageEntry -> {
            val message = entry.message
            val user = message.asUserOrNull()
            val asst = message.asAssistantOrNull()
            val tr = message.asToolResultOrNull()
            val body = when {
                user != null -> extractTextPreview(user.content, width)
                asst != null -> {
                    val txt = extractTextPreview(asst.content, width)
                    if (txt.isNotEmpty()) txt else {
                        val toolNames = asst.content.filterIsInstance<ToolCall>().joinToString(",") { it.name }
                        if (toolNames.isNotEmpty()) "[tools: $toolNames]" else ""
                    }
                }
                tr != null -> {
                    val status = if (tr.isError) "ERR" else "OK"
                    val txt = extractTextPreview(tr.content, width)
                    "${tr.toolName}($status) $txt"
                }
                else -> ""
            }
            clean("${message.role} $body", width)
        }
        else -> entry::class.simpleName?.removeSuffix("Entry").orEmpty()
    }

    private fun extractTextPreview(blocks: List<dev.pi.ai.model.ContentBlock>, limit: Int): String {
        val sb = StringBuilder()
        for (block in blocks) {
            if (block is TextContent) {
                val room = limit - sb.length
                if (room <= 0) break
                sb.append(block.text, 0, minOf(block.text.length, room))
            }
        }
        return sb.toString()
    }

    private fun clean(value: String, limit: Int): String {
        val end = minOf(limit, value.length)
        val safeEnd = if (end > 0 && value[end - 1].isHighSurrogate()) end - 1 else end
        val plain = stripAnsi(value.substring(0, safeEnd))
        return buildString(plain.length) {
            for (c in plain) append(if (c.isISOControl()) ' ' else c)
        }
    }

    private companion object {
        val NAV_KEYS = setOf("home", "end", "left", "right")
    }
}
