package dev.pik.coding.modes.interactive

import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.coding.i18n.S
import dev.pik.coding.session.BranchSummaryEntry
import dev.pik.coding.session.CompactionEntry
import dev.pik.coding.session.CustomEntry
import dev.pik.coding.session.CustomMessageEntry
import dev.pik.coding.session.ModelChangeEntry
import dev.pik.coding.session.SessionMessageEntry
import dev.pik.coding.session.SessionTreeNode
import dev.pik.coding.session.SessionTreeSummaryNode
import dev.pik.coding.session.ThinkingLevelChangeEntry
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

internal class SessionTreePicker private constructor(
    private val currentLeaf: String?,
    private val terminalRows: () -> Int,
    private val keybindings: KeybindingsManager,
    private val onSelect: (String) -> Unit,
    private val onCancel: () -> Unit,
    initialRows: ArrayList<Row>,
) : Component {
    internal constructor(
        roots: List<SessionTreeNode>,
        currentLeaf: String?,
        terminalRows: () -> Int,
        keybindings: KeybindingsManager,
        onSelect: (String) -> Unit,
        onCancel: () -> Unit,
    ) : this(
        currentLeaf = currentLeaf,
        terminalRows = terminalRows,
        keybindings = keybindings,
        onSelect = onSelect,
        onCancel = onCancel,
        initialRows = buildRowsFromTree(roots),
    )

    override val capturesViewportInput: Boolean = true
    private class Row(
        val entryId: String,
        val hasChildren: Boolean,
        val parent: Int,
        val depth: Int,
        val last: Boolean,
        val cleanId: String,
        val cleanLabel: String,
        val cleanTimestamp: String,
        val preview: String,
        val searchText: String,
    )

    private val rows: ArrayList<Row> = initialRows
    private var visibleRowIndices: IntArray = IntArray(rows.size) { it }
    private val queryBuf: SingleLineTextBuffer = SingleLineTextBuffer()
    private var selected = 0
    private var lastVisibleStart = 0
    private var lastVisibleCount = 0
    private var lastListRowOffset = 0
    private var cachedWidth: Int = -1
    private var cachedPageSize: Int = -1
    private var cachedSelected: Int = -1
    private var cachedQuery: String = ""
    private var cachedCursor: Int = 0
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private val pageSize get() = (terminalRows() - if (queryBuf.isNotEmpty()) 8 else 6).coerceIn(1, 12)

    override fun invalidate() {
        cachedLines = null
    }

    private fun applyFilter(preserveSelectedRow: Boolean = false) {
        val prevRowIdx = if (preserveSelectedRow && visibleRowIndices.isNotEmpty()) {
            visibleRowIndices[selected.coerceIn(0, visibleRowIndices.lastIndex)]
        } else {
            -1
        }
        val q = queryBuf.value
        if (q.isEmpty()) {
            visibleRowIndices = IntArray(rows.size) { it }
            selected = if (prevRowIdx in rows.indices) prevRowIdx else 0
        } else {
            val needle = q.lowercase()
            val matched = ArrayList<Int>()
            for (i in rows.indices) {
                if (needle in rows[i].searchText) matched.add(i)
            }
            visibleRowIndices = IntArray(matched.size) { matched[it] }
            selected = 0
        }
        cachedLines = null
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (visibleRowIndices.isEmpty()) return false
        when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                selected = if (selected <= 0) visibleRowIndices.lastIndex else selected - 1
                cachedLines = null
                return true
            }
            MouseEventKind.WHEEL_DOWN -> {
                selected = if (selected >= visibleRowIndices.lastIndex) 0 else selected + 1
                cachedLines = null
                return true
            }
            MouseEventKind.PRESS -> {
                val listRow = localRow - lastListRowOffset
                if (event.button == 0 && listRow in 0 until lastVisibleCount) {
                    val target = lastVisibleStart + listRow
                    if (target in visibleRowIndices.indices) {
                        val wasSelected = target == selected
                        selected = target
                        cachedLines = null
                        if (wasSelected) {
                            onSelect(rows[visibleRowIndices[target]].entryId)
                        }
                        return true
                    }
                }
            }
            else -> Unit
        }
        return false
    }

    override fun handleInput(data: String) {
        val key = parseKey(data)
        val actions = if (key != null) keybindings.actionsForParsedKey(key) else emptySet()
        if (key == "ctrl+c") return onCancel()
        if ("tui.select.cancel" in actions) {
            if (queryBuf.clear()) {
                applyFilter(preserveSelectedRow = true)
            } else {
                onCancel()
            }
            return
        }
        val hasQuery = queryBuf.isNotEmpty()
        // When no list-nav action claims this key, route editing / paste / cursor-movement to queryBuf.
        val isListNav = "tui.select.confirm" in actions ||
            "tui.select.up" in actions ||
            "tui.select.down" in actions ||
            "tui.select.pageUp" in actions ||
            "tui.select.pageDown" in actions ||
            (!hasQuery && key in NAV_KEYS)
        if (!isListNav) {
            val editRes = queryBuf.handleEditInput(
                data = data,
                keybindings = keybindings,
                allowHorizontalArrows = hasQuery,
                allowHomeEnd = hasQuery,
            )
            when (editRes) {
                SingleLineTextBuffer.EditResult.CHANGED -> {
                    applyFilter(preserveSelectedRow = queryBuf.isEmpty())
                    return
                }
                SingleLineTextBuffer.EditResult.MOVED -> {
                    cachedLines = null
                    return
                }
                SingleLineTextBuffer.EditResult.IGNORED -> Unit
            }
        }
        if (visibleRowIndices.isEmpty()) return
        val rowIndex = visibleRowIndices[selected.coerceIn(0, visibleRowIndices.lastIndex)]
        val row = rows[rowIndex]
        when {
            "tui.select.confirm" in actions -> onSelect(row.entryId)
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
            key == "home" && !hasQuery -> {
                selected = 0
                cachedLines = null
            }
            key == "end" && !hasQuery -> {
                selected = visibleRowIndices.lastIndex
                cachedLines = null
            }
            key == "left" && !hasQuery && row.parent >= 0 -> {
                selected = row.parent
                cachedLines = null
            }
            key == "right" && !hasQuery && row.hasChildren -> {
                selected = (rowIndex + 1).coerceAtMost(visibleRowIndices.lastIndex)
                cachedLines = null
            }
        }
    }

    override fun render(width: Int): List<String> {
        if (rows.isEmpty()) {
            val safeW = width.coerceAtLeast(1)
            return listOf(
                InteractiveTheme.muted(truncateToWidth(S.treeEmptyEntries, safeW)),
                InteractiveTheme.dim(truncateToWidth("  ${S.loginHintCancelOnly}", safeW)),
            )
        }
        val page = pageSize
        val themeVer = uiRenderVersion()
        val curQuery = queryBuf.value
        val curCursor = queryBuf.cursor
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedPageSize == page &&
            cachedSelected == selected &&
            cachedQuery == curQuery &&
            cachedCursor == curCursor &&
            cachedThemeVersion == themeVer
        ) {
            return existing
        }
        val out = ArrayList<String>(page + 4)
        if (curQuery.isNotEmpty()) {
            val badge = InteractiveTheme.muted("(${visibleRowIndices.size}/${rows.size})")
            val queryBudget = (width - 3 - visibleWidth(badge)).coerceAtLeast(4)
            val qDisplay = InteractiveTheme.accent("⌕ ") + queryBuf.renderViewport(
                maxWidth = queryBudget,
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
            out += truncateToWidth(spreadLeftRight(qDisplay, badge, width), width)
            out += InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(0)))
        }
        lastListRowOffset = out.size
        if (visibleRowIndices.isEmpty()) {
            lastVisibleStart = 0
            lastVisibleCount = 0
            out += InteractiveTheme.muted(truncateToWidth(S.treeNoMatches, width))
        } else {
            val visCount = visibleRowIndices.size
            val safeSelected = selected.coerceIn(0, visCount - 1)
            val count = minOf(page, visCount)
            val start = (safeSelected - count / 2).coerceIn(0, visCount - count)
            lastVisibleStart = start
            lastVisibleCount = count
            for (v in start until start + count) {
                val row = rows[visibleRowIndices[v]]
                val isSelected = v == safeSelected
                val marker = if (isSelected) "→" else " "
                val active = if (row.entryId == currentLeaf) "*" else " "
                val branch = when {
                    row.depth == 0 -> ""
                    width < 36 -> if (row.last) "└ " else "├ "
                    else -> indent(row) + if (row.last) "└─ " else "├─ "
                }
                val label = row.cleanLabel
                val id = row.cleanId
                val previewText = row.preview
                if (isSelected) {
                    val activeStyled = if (active == "*") InteractiveTheme.accentBold("*") else " "
                    val styled = buildString {
                        append(InteractiveTheme.accentBold(marker)).append(activeStyled).append(' ')
                        append(InteractiveTheme.secondary(id)).append(' ')
                        if (branch.isNotEmpty()) append(InteractiveTheme.muted(branch))
                        if (label.isNotEmpty()) append(InteractiveTheme.accentBold(label))
                        append(dev.pik.tui.util.AnsiColors.bold(InteractiveTheme.primary(previewText)))
                    }
                    out += InteractiveTheme.fillSurface(
                        styled,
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
            val current = if (row.entryId == currentLeaf) " ${S.currentTag}" else ""
            val position = "  " + (safeSelected + 1) + "/" + visCount + current
            val timestamp = row.cleanTimestamp
            val date = if (width >= visibleWidth(position) + 2 + timestamp.length) timestamp else timestamp.take(10)
            val hint = when {
                width < 72 -> ""
                curQuery.isNotEmpty() -> S.treeHintClear
                else -> S.treeHintNav
            }
            out += InteractiveTheme.dim(truncateToWidth("$position  $date$hint", width))
        }
        cachedWidth = width
        cachedPageSize = page
        cachedSelected = selected
        cachedQuery = curQuery
        cachedCursor = curCursor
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

    internal companion object {
        val NAV_KEYS = setOf("home", "end", "left", "right")

        fun fromSummaries(
            roots: List<SessionTreeSummaryNode>,
            currentLeaf: String?,
            terminalRows: () -> Int,
            keybindings: KeybindingsManager,
            onSelect: (String) -> Unit,
            onCancel: () -> Unit,
        ): SessionTreePicker = SessionTreePicker(
            currentLeaf = currentLeaf,
            terminalRows = terminalRows,
            keybindings = keybindings,
            onSelect = onSelect,
            onCancel = onCancel,
            initialRows = buildRowsFromSummaries(roots),
        )

        private class TempTreeRow(val node: SessionTreeNode, val parent: Int, val depth: Int, val last: Boolean)
        private class TempSummaryRow(val node: SessionTreeSummaryNode, val parent: Int, val depth: Int, val last: Boolean)

        private fun buildRowsFromTree(roots: List<SessionTreeNode>): ArrayList<Row> {
            val out = ArrayList<Row>()
            val pending = ArrayDeque<TempTreeRow>()
            fun enqueue(nodes: List<SessionTreeNode>, parent: Int, depth: Int) {
                for (i in nodes.indices.reversed()) {
                    pending.addLast(TempTreeRow(nodes[i], parent, depth, i == nodes.lastIndex))
                }
            }
            enqueue(roots, -1, 0)
            while (pending.isNotEmpty()) {
                val tmp = pending.removeLast()
                val idx = out.size
                val cleanId = clean(tmp.node.entry.id, 64)
                val cleanLabel = tmp.node.label?.let { "[" + clean(it, 32) + "] " }.orEmpty()
                val cleanTs = clean(tmp.node.entry.timestamp, 32)
                val previewText = buildPreview(tmp.node, 160)
                val search = "${tmp.node.entry.id} ${tmp.node.label.orEmpty()} $previewText".lowercase()
                out.add(Row(tmp.node.entry.id, tmp.node.children.isNotEmpty(), tmp.parent, tmp.depth, tmp.last, cleanId, cleanLabel, cleanTs, previewText, search))
                enqueue(tmp.node.children, idx, tmp.depth + 1)
            }
            return out
        }

        private fun buildRowsFromSummaries(roots: List<SessionTreeSummaryNode>): ArrayList<Row> {
            val out = ArrayList<Row>()
            val pending = ArrayDeque<TempSummaryRow>()
            fun enqueue(nodes: List<SessionTreeSummaryNode>, parent: Int, depth: Int) {
                for (i in nodes.indices.reversed()) {
                    pending.addLast(TempSummaryRow(nodes[i], parent, depth, i == nodes.lastIndex))
                }
            }
            enqueue(roots, -1, 0)
            while (pending.isNotEmpty()) {
                val tmp = pending.removeLast()
                val idx = out.size
                val cleanId = clean(tmp.node.id, 64)
                val cleanLabel = tmp.node.label?.let { "[" + clean(it, 32) + "] " }.orEmpty()
                val cleanTs = clean(tmp.node.timestamp, 32)
                val previewText = clean(tmp.node.preview, 160)
                val search = "${tmp.node.id} ${tmp.node.label.orEmpty()} $previewText".lowercase()
                out.add(Row(tmp.node.id, tmp.node.children.isNotEmpty(), tmp.parent, tmp.depth, tmp.last, cleanId, cleanLabel, cleanTs, previewText, search))
                enqueue(tmp.node.children, idx, tmp.depth + 1)
            }
            return out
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

        private fun extractTextPreview(blocks: List<dev.pik.ai.model.ContentBlock>, limit: Int): String {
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
    }
}
