package dev.pi.coding.modes.interactive

import dev.pi.tui.components.SelectItem
import dev.pi.tui.components.SelectList
import dev.pi.tui.core.Component
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.fuzzyFilter
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.renderFakeCursor
import dev.pi.tui.util.truncateToWidth

/**
 * Searchable modal list wrapping [SelectList] with real-time type-to-filter fuzzy search,
 * live match counter, theme-reactive styling, and bottom keyboard hint bar.
 */
public class FilterableSelectModal(
    private val items: List<SelectItem>,
    private val maxVisible: Int = 10,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val placeholder: String = "Type to filter...",
    private val onSelect: (SelectItem) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var query: String = ""
    private var lastThemeVersion: Long = InteractiveTheme.version
    private var list: SelectList = buildList()

    private fun buildList(): SelectList = SelectList(
        items = items,
        maxVisible = maxVisible,
        theme = InteractiveTheme.selectListTheme(),
        keybindings = keybindings,
        onSelect = onSelect,
        onCancel = onCancel,
    )

    public fun getQuery(): String = query
    public fun getFilteredCount(): Int = list.getFilteredItems().size

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c") {
            onCancel()
            return
        }
        if ("tui.select.cancel" in actions) {
            if (query.isNotEmpty()) {
                query = ""
                list.setFilter("")
            } else {
                onCancel()
            }
            return
        }
        if ("tui.select.up" in actions ||
            "tui.select.down" in actions ||
            "tui.select.pageUp" in actions ||
            "tui.select.pageDown" in actions ||
            "tui.select.confirm" in actions
        ) {
            list.handleInput(data)
            return
        }
        when {
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (query.isNotEmpty()) {
                    query = query.dropLast(1)
                    list.setFilter(query)
                }
            }
            parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions -> {
                if (query.isNotEmpty()) {
                    query = ""
                    list.setFilter("")
                }
            }
            else -> {
                val printable = decodePrintableKey(data) ?: return
                query += printable
                list.setFilter(query)
            }
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (lastThemeVersion != themeVer) {
            val prevIdx = list.getSelectedIndex()
            list = buildList()
            if (query.isNotEmpty()) list.setFilter(query)
            repeat(prevIdx.coerceAtMost((list.getFilteredItems().size - 1).coerceAtLeast(0))) {
                list.handleInput("\u001B[B")
            }
            lastThemeVersion = themeVer
        }

        val matched = list.getFilteredItems().size
        val countTag = InteractiveTheme.muted("($matched/${items.size})")
        val queryDisplay = if (query.isEmpty()) {
            CURSOR_MARKER + renderFakeCursor(" ") + InteractiveTheme.muted(placeholder)
        } else {
            InteractiveTheme.primary(query) + CURSOR_MARKER + renderFakeCursor(" ")
        }
        val searchRow = spreadLeftRight(
            InteractiveTheme.accent("⌕ ") + queryDisplay,
            countTag,
            width,
        )
        val divider = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4)))
        val hint = InteractiveTheme.muted(
            truncateToWidth("↑↓ navigate · Enter select · Type to filter · Esc close", width),
        )

        val listLines = list.render(width)
        val out = ArrayList<String>(listLines.size + 4)
        out += truncateToWidth(searchRow, width)
        out += divider
        out.addAll(listLines)
        out += divider
        out += hint
        return out
    }
}

public enum class PaletteCategory(public val label: String) {
    MODEL("MODEL"),
    ACTION("ACTION"),
    THEME("THEME"),
    SESSION("SESSION"),
    COMMAND("CMD"),
}

public data class PaletteEntry(
    val category: PaletteCategory,
    val label: String,
    val meta: String = "",
    val keywords: String = "",
    val onExecute: () -> Unit,
)

/**
 * Unified spotlight-style Command Palette (`Ctrl+K`) supporting fuzzy search across models,
 * workspace actions, themes, session operations, and slash/extension commands, with `Tab` category filtering.
 */
public class CommandPaletteComponent(
    private val entries: List<PaletteEntry>,
    private val maxVisible: Int = 10,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onClose: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var query: String = ""
    private var categoryFilter: PaletteCategory? = null
    private var filtered: List<PaletteEntry> = entries
    private var selectedIndex: Int = 0

    public fun getQuery(): String = query
    public fun getActiveCategory(): PaletteCategory? = categoryFilter
    public fun getFilteredEntries(): List<PaletteEntry> = filtered

    private fun refilter() {
        val base = if (categoryFilter == null) entries else entries.filter { it.category == categoryFilter }
        filtered = if (query.isBlank()) {
            base
        } else {
            fuzzyFilter(base, query) { "${it.category.label} ${it.label} ${it.meta} ${it.keywords}" }
        }
        selectedIndex = 0
    }

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c") {
            onClose()
            return
        }
        if ("tui.select.cancel" in actions) {
            if (query.isNotEmpty()) {
                query = ""
                refilter()
            } else {
                onClose()
            }
            return
        }
        when {
            parsed == "tab" || "tui.editor.tab" in actions -> {
                val cats = PaletteCategory.entries
                categoryFilter = when (categoryFilter) {
                    null -> cats.first()
                    cats.last() -> null
                    else -> cats[cats.indexOf(categoryFilter!!) + 1]
                }
                refilter()
            }
            "tui.select.up" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = if (selectedIndex <= 0) filtered.lastIndex else selectedIndex - 1
                }
            }
            "tui.select.down" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = if (selectedIndex >= filtered.lastIndex) 0 else selectedIndex + 1
                }
            }
            "tui.select.pageUp" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = (selectedIndex - maxVisible).coerceAtLeast(0)
                }
            }
            "tui.select.pageDown" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = (selectedIndex + maxVisible).coerceAtMost(filtered.lastIndex)
                }
            }
            "tui.select.confirm" in actions -> {
                val chosen = filtered.getOrNull(selectedIndex) ?: return
                onClose()
                chosen.onExecute()
            }
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (query.isNotEmpty()) {
                    query = query.dropLast(1)
                    refilter()
                }
            }
            parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions -> {
                if (query.isNotEmpty()) {
                    query = ""
                    refilter()
                }
            }
            else -> {
                val printable = decodePrintableKey(data) ?: return
                query += printable
                refilter()
            }
        }
    }

    override fun render(width: Int): List<String> {
        val catLabel = categoryFilter?.label ?: "ALL"
        val queryDisplay = if (query.isEmpty()) {
            CURSOR_MARKER + renderFakeCursor(" ") + InteractiveTheme.muted("Search models, actions, themes, sessions...")
        } else {
            InteractiveTheme.primary(query) + CURSOR_MARKER + renderFakeCursor(" ")
        }
        val badge = InteractiveTheme.muted("[$catLabel · ${filtered.size}/${entries.size}]")
        val searchRow = spreadLeftRight(InteractiveTheme.accent("⌘ ") + queryDisplay, badge, width)
        val divider = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4)))

        val out = ArrayList<String>(maxVisible + 5)
        out += truncateToWidth(searchRow, width)
        out += divider

        if (filtered.isEmpty()) {
            out += InteractiveTheme.muted("  (no matching commands or models)")
        } else {
            val visibleCount = maxVisible.coerceAtLeast(1).coerceAtMost(filtered.size)
            val start = (selectedIndex - visibleCount / 2).coerceIn(0, (filtered.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(filtered.size)
            for (i in start until end) {
                val item = filtered[i]
                val selected = i == selectedIndex
                val arrow = if (selected) InteractiveTheme.accentBold("→ ") else "  "
                val catText = item.category.label.padEnd(7)
                val catStyled = when (item.category) {
                    PaletteCategory.MODEL -> InteractiveTheme.accent(catText)
                    PaletteCategory.ACTION -> InteractiveTheme.toolBadge(catText)
                    PaletteCategory.THEME -> InteractiveTheme.warning(catText)
                    PaletteCategory.SESSION -> InteractiveTheme.success(catText)
                    PaletteCategory.COMMAND -> InteractiveTheme.secondary(catText)
                }
                val labelStyled = if (selected) AnsiColors.bold(InteractiveTheme.primary(item.label)) else InteractiveTheme.primary(item.label)
                val metaStyled = if (item.meta.isNotBlank()) InteractiveTheme.muted(item.meta) else ""
                val row = spreadLeftRight("$arrow$catStyled  $labelStyled", metaStyled, width)
                out += if (selected) {
                    InteractiveTheme.fillSurface(row, width, InteractiveTheme.current.bgSelected)
                } else {
                    truncateToWidth(row, width)
                }
            }
            if (filtered.size > visibleCount) {
                out += InteractiveTheme.muted("  (${selectedIndex + 1}/${filtered.size})")
            }
        }

        out += divider
        out += InteractiveTheme.muted(
            truncateToWidth("↑↓ navigate · Enter run · Tab filter ($catLabel) · Esc close", width),
        )
        return out
    }
}
