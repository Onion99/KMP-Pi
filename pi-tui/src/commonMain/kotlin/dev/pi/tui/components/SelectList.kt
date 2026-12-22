package dev.pi.tui.components

import dev.pi.tui.core.Component
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.fuzzyFilter
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.padToWidth
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth

public data class SelectItem(
    val value: String,
    val label: String = value,
    val description: String? = null,
)

public data class SelectListTheme(
    val selectedPrefix: (String) -> String = { AnsiColors.bold(AnsiColors.fg256(39) + it + AnsiColors.RESET) },
    val selectedText: (String) -> String = { AnsiColors.bold(AnsiColors.fg256(39) + it + AnsiColors.RESET) },
    val selectedBg: ((String) -> String)? = null,
    val normalText: (String) -> String = { it },
    val description: (String) -> String = { AnsiColors.dim(it) },
    val scrollInfo: (String) -> String = { AnsiColors.dim(it) },
    val noMatch: (String) -> String = { AnsiColors.dim(it) },
)

/**
 * Scrollable single- or two-column picker list with wrap-around keyboard navigation and `(i/N)` scroll indicator.
 * Mirrors TS `@earendil-works/pi-tui` `select-list.ts`.
 */
public class SelectList(
    items: List<SelectItem>,
    public val maxVisible: Int = 8,
    private val theme: SelectListTheme = SelectListTheme(),
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    public var onSelect: ((SelectItem) -> Unit)? = null,
    public var onCancel: (() -> Unit)? = null,
    public var onSelectionChange: ((SelectItem) -> Unit)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var allItems: List<SelectItem> = items
    private var filteredItems: List<SelectItem> = items
    private var selectedIndex: Int = 0

    public fun setItems(newItems: List<SelectItem>) {
        allItems = newItems
        filteredItems = newItems
        selectedIndex = selectedIndex.coerceIn(0, (filteredItems.size - 1).coerceAtLeast(0))
    }

    public fun setFilter(query: String) {
        filteredItems = if (query.isBlank()) allItems else fuzzyFilter(allItems, query) { "${it.label} ${it.description.orEmpty()}" }
        selectedIndex = 0
        getSelectedItem()?.let { onSelectionChange?.invoke(it) }
    }

    public fun getSelectedItem(): SelectItem? = filteredItems.getOrNull(selectedIndex)
    public fun getSelectedIndex(): Int = selectedIndex
    public fun getFilteredItems(): List<SelectItem> = filteredItems

    override fun handleInput(data: String) {
        val parsed = parseKey(data) ?: return
        val actions = keybindings.actionsForParsedKey(parsed)
        if (actions.isEmpty()) return
        if ("tui.select.cancel" in actions) {
            onCancel?.invoke()
            return
        }
        if (filteredItems.isEmpty()) return
        when {
            "tui.select.up" in actions -> {
                selectedIndex = if (selectedIndex <= 0) filteredItems.lastIndex else selectedIndex - 1
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.down" in actions -> {
                selectedIndex = if (selectedIndex >= filteredItems.lastIndex) 0 else selectedIndex + 1
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.pageUp" in actions -> {
                selectedIndex = (selectedIndex - maxVisible).coerceAtLeast(0)
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.pageDown" in actions -> {
                selectedIndex = (selectedIndex + maxVisible).coerceAtMost(filteredItems.lastIndex)
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.confirm" in actions -> {
                getSelectedItem()?.let { onSelect?.invoke(it) }
            }
        }
    }

    override fun render(width: Int): List<String> {
        if (filteredItems.isEmpty()) {
            return listOf(theme.noMatch("  (no matches)"))
        }
        val visibleCount = maxVisible.coerceAtLeast(1).coerceAtMost(filteredItems.size)
        val half = visibleCount / 2
        val start = (selectedIndex - half).coerceIn(0, (filteredItems.size - visibleCount).coerceAtLeast(0))
        val end = (start + visibleCount).coerceAtMost(filteredItems.size)

        val out = mutableListOf<String>()
        val twoCol = width > 40
        val labelColWidth = if (twoCol) (width * 42 / 100).coerceIn(14, 34) else width - 4

        for (i in start until end) {
            val item = filteredItems[i]
            val selected = i == selectedIndex
            val prefix = if (selected) theme.selectedPrefix("→ ") else "  "
            val labelRaw = truncateToWidth(item.label, labelColWidth)
            val labelStyled = if (selected) theme.selectedText(labelRaw) else theme.normalText(labelRaw)

            val line = if (twoCol && !item.description.isNullOrBlank()) {
                val paddedLabel = padToWidth(labelStyled, labelColWidth)
                val descBudget = (width - 2 - labelColWidth - 2).coerceAtLeast(6)
                val desc = theme.description(truncateToWidth(item.description, descBudget))
                "$prefix$paddedLabel  $desc"
            } else {
                "$prefix$labelStyled"
            }
            val fitted = truncateToWidth(line, width, pad = selected && theme.selectedBg != null)
            out += if (selected && theme.selectedBg != null) theme.selectedBg.invoke(fitted) else fitted
        }

        if (filteredItems.size > visibleCount) {
            out += theme.scrollInfo("  (${selectedIndex + 1}/${filteredItems.size})")
        }
        return out
    }
}

public data class SettingsItem(
    val id: String,
    val label: String,
    val currentValue: String,
    val values: List<String> = emptyList(),
    val description: String? = null,
)

public data class SettingsListTheme(
    val selectedPrefix: (String) -> String = { AnsiColors.fg256(39) + it + AnsiColors.RESET },
    val selectedText: (String) -> String = { AnsiColors.bold(it) },
    val selectedBg: ((String) -> String)? = null,
    val normalText: (String) -> String = { it },
    val valueSelected: (String) -> String = { AnsiColors.bold(it) },
    val valueNormal: (String) -> String = { AnsiColors.dim(it) },
    val description: (String) -> String = { AnsiColors.dim(it) },
    val hint: (String) -> String = { AnsiColors.dim(it) },
)

/**
 * Interactive settings key/value picker supporting value cycling and search filtering.
 */
public class SettingsList(
    items: List<SettingsItem>,
    public val maxVisible: Int = 10,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val themeProvider: () -> SettingsListTheme = { SettingsListTheme() },
    public var onChange: ((id: String, newValue: String) -> Unit)? = null,
    public var onCancel: (() -> Unit)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val itemsState = items.toMutableList()
    private var selectedIndex = 0

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()
        if ("tui.select.cancel" in actions) {
            onCancel?.invoke()
            return
        }
        if (itemsState.isEmpty()) return
        when {
            "tui.select.up" in actions -> {
                selectedIndex = if (selectedIndex <= 0) itemsState.lastIndex else selectedIndex - 1
            }
            "tui.select.down" in actions -> {
                selectedIndex = if (selectedIndex >= itemsState.lastIndex) 0 else selectedIndex + 1
            }
            "tui.select.confirm" in actions || data == " " -> {
                val item = itemsState[selectedIndex]
                if (item.values.isNotEmpty()) {
                    val idx = item.values.indexOf(item.currentValue)
                    val next = item.values[(idx + 1) % item.values.size]
                    itemsState[selectedIndex] = item.copy(currentValue = next)
                    onChange?.invoke(item.id, next)
                }
            }
        }
    }

    override fun render(width: Int): List<String> {
        val theme = themeProvider()
        val out = mutableListOf<String>()
        if (itemsState.isNotEmpty()) {
            val visibleCount = maxVisible.coerceAtLeast(1).coerceAtMost(itemsState.size)
            val half = visibleCount / 2
            val start = (selectedIndex - half).coerceIn(0, (itemsState.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(itemsState.size)
            for (i in start until end) {
                val item = itemsState[i]
                val selected = i == selectedIndex
                val prefix = if (selected) theme.selectedPrefix("→ ") else "  "
                val labelW = (width / 2).coerceIn(12, 32)
                val labelPlain = truncateToWidth(item.label, labelW)
                val labelStyled = padToWidth(if (selected) theme.selectedText(labelPlain) else theme.normalText(labelPlain), labelW)
                val valStyled = if (selected) theme.valueSelected(item.currentValue) else theme.valueNormal(item.currentValue)
                val row = truncateToWidth("$prefix$labelStyled  $valStyled", width, pad = selected && theme.selectedBg != null)
                out += if (selected && theme.selectedBg != null) theme.selectedBg.invoke(row) else row
            }
            if (itemsState.size > visibleCount) {
                out += theme.hint(truncateToWidth("  (${selectedIndex + 1}/${itemsState.size})", width))
            }
        }
        itemsState.getOrNull(selectedIndex)?.description?.let { desc ->
            out += ""
            out += theme.description(truncateToWidth("  $desc", width))
        }
        out += theme.hint(truncateToWidth("  ↑↓ navigate · Enter/Space toggle · Esc close", width))
        return out
    }
}
