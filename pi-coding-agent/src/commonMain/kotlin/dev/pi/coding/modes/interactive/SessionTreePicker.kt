package dev.pi.coding.modes.interactive

import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.ai.model.TextContent
import dev.pi.coding.session.CustomEntry
import dev.pi.coding.session.SessionMessageEntry
import dev.pi.coding.session.SessionTreeNode
import dev.pi.tui.core.Component
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.parseKey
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
    private class Row(val node: SessionTreeNode, val parent: Int, val depth: Int, val last: Boolean)
    private val rows = ArrayList<Row>()
    private var selected = 0
    private var cachedWidth: Int = -1
    private var cachedPageSize: Int = -1
    private var cachedSelected: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private val pageSize get() = (terminalRows() - 6).coerceIn(1, 12)

    override fun invalidate() {
        cachedLines = null
    }

    init {
        val pending = ArrayDeque<Row>()
        fun enqueue(nodes: List<SessionTreeNode>, parent: Int, depth: Int) {
            for (i in nodes.indices.reversed()) pending.addLast(Row(nodes[i], parent, depth, i == nodes.lastIndex))
        }
        enqueue(roots, -1, 0)
        while (pending.isNotEmpty()) {
            val row = pending.removeLast()
            rows.add(row)
            enqueue(row.node.children, rows.lastIndex, row.depth + 1)
        }
    }

    override fun handleInput(data: String) {
        val key = parseKey(data) ?: return
        val actions = keybindings.actionsForParsedKey(key)
        if ("tui.select.cancel" in actions) return onCancel()
        val row = rows.getOrNull(selected) ?: return
        when {
            "tui.select.confirm" in actions -> onSelect(row.node.entry.id)
            "tui.select.up" in actions -> selected = if (selected == 0) rows.lastIndex else selected - 1
            "tui.select.down" in actions -> selected = if (selected == rows.lastIndex) 0 else selected + 1
            "tui.select.pageUp" in actions -> selected = (selected - pageSize).coerceAtLeast(0)
            "tui.select.pageDown" in actions -> selected = (selected + pageSize).coerceAtMost(rows.lastIndex)
            key == "home" -> selected = 0
            key == "end" -> selected = rows.lastIndex
            key == "left" && row.parent >= 0 -> selected = row.parent
            key == "right" && row.node.children.isNotEmpty() -> selected++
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
            cachedThemeVersion == themeVer
        ) {
            return existing
        }
        val count = minOf(page, rows.size)
        val start = (selected - count / 2).coerceIn(0, rows.size - count)
        val out = buildList {
            for (i in start until start + count) {
                val row = rows[i]
                val marker = if (i == selected) "→" else " "
                val active = if (row.node.entry.id == currentLeaf) "*" else " "
                val branch = when {
                    row.depth == 0 -> ""
                    width < 36 -> if (row.last) "└ " else "├ "
                    else -> indent(row) + if (row.last) "└─ " else "├─ "
                }
                val label = row.node.label?.let { "[" + clean(it, 32) + "] " }.orEmpty()
                val id = clean(row.node.entry.id, 64)
                val text = "$marker$active $id $branch$label" + preview(row.node, width)
                val line = truncateToWidth(text, width)
                add(
                    if (i == selected) {
                        InteractiveTheme.fillSurface(InteractiveTheme.accentBold(line), width, InteractiveTheme.current.bgSelected)
                    } else {
                        InteractiveTheme.primary(line)
                    },
                )
            }
            val row = rows[selected]
            val current = if (row.node.entry.id == currentLeaf) " (current)" else ""
            val position = "  " + (selected + 1) + "/" + rows.size + current
            val timestamp = clean(row.node.entry.timestamp, 32)
            val date = if (width >= position.length + 2 + timestamp.length) timestamp else timestamp.take(10)
            val hint = if (width >= 70) "  ← parent  → child  Esc close" else ""
            add(InteractiveTheme.dim(truncateToWidth("$position  $date$hint", width)))
        }
        cachedWidth = width
        cachedPageSize = page
        cachedSelected = selected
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

    private fun preview(node: SessionTreeNode, width: Int): String {
        val entry = node.entry
        if (entry is CustomEntry) return clean(entry.customType, width)
        if (entry !is SessionMessageEntry) return entry::class.simpleName?.removeSuffix("Entry").orEmpty()
        val message = entry.message
        val blocks = message.asUserOrNull()?.content ?: message.asAssistantOrNull()?.content
        val text = buildString {
            for (block in blocks.orEmpty()) {
                if (block is TextContent) append(block.text, 0, minOf(block.text.length, width - length))
                if (length >= width) break
            }
        }
        return clean(message.role + " " + text, width)
    }

    private fun clean(value: String, limit: Int): String {
        val end = minOf(limit, value.length)
        val safeEnd = if (end > 0 && value[end - 1].isHighSurrogate()) end - 1 else end
        val plain = stripAnsi(value.substring(0, safeEnd))
        return buildString { for (c in plain) append(if (c.isISOControl()) ' ' else c) }
    }
}
