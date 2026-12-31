package dev.pik.tui.components

import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.fuzzyFilterPrelowered
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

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
 * Scrollable single- or two-column picker list with wrap-around keyboard navigation,
 * render caching, optional dynamic max-visible sizing, and `(i/N)` scroll indicator.
 * Mirrors TS `@earendil-works/pik-tui` `select-list.ts`.
 */
public class SelectList(
    items: List<SelectItem>,
    public val maxVisible: Int = 8,
    private val theme: SelectListTheme = SelectListTheme(),
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    public var onSelect: ((SelectItem) -> Unit)? = null,
    public var onCancel: (() -> Unit)? = null,
    public var onSelectionChange: ((SelectItem) -> Unit)? = null,
    private val maxVisibleProvider: (() -> Int)? = null,
    private val noMatchTextProvider: (() -> String)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var allItems: List<SelectItem> = items
    private var indexedItems: List<Pair<SelectItem, String>>? = null
    private var filteredItems: List<SelectItem> = items
    private var selectedIndex: Int = 0
    private var lastVisibleStart: Int = 0
    private var lastVisibleCount: Int = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun effectiveMaxVisible(): Int = (maxVisibleProvider?.invoke() ?: maxVisible).coerceAtLeast(1)

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    public fun setItems(newItems: List<SelectItem>) {
        allItems = newItems
        indexedItems = null
        filteredItems = newItems
        selectedIndex = selectedIndex.coerceIn(0, (filteredItems.size - 1).coerceAtLeast(0))
        invalidate()
    }

    public fun setFilter(query: String) {
        filteredItems = if (query.isBlank()) {
            allItems
        } else {
            val idx = indexedItems ?: allItems.map { it to "${it.label} ${it.description.orEmpty()}".lowercase() }
                .also { indexedItems = it }
            fuzzyFilterPrelowered(idx, query) { it.second }.map { it.first }
        }
        selectedIndex = 0
        invalidate()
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
        val pageStep = effectiveMaxVisible()
        when {
            "tui.select.up" in actions -> {
                selectedIndex = if (selectedIndex <= 0) filteredItems.lastIndex else selectedIndex - 1
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.down" in actions -> {
                selectedIndex = if (selectedIndex >= filteredItems.lastIndex) 0 else selectedIndex + 1
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.pageUp" in actions -> {
                selectedIndex = (selectedIndex - pageStep).coerceAtLeast(0)
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.pageDown" in actions -> {
                selectedIndex = (selectedIndex + pageStep).coerceAtMost(filteredItems.lastIndex)
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
            }
            "tui.select.confirm" in actions -> {
                getSelectedItem()?.let { onSelect?.invoke(it) }
            }
        }
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (filteredItems.isEmpty()) return false
        when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                selectedIndex = if (selectedIndex <= 0) filteredItems.lastIndex else selectedIndex - 1
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
                return true
            }
            MouseEventKind.WHEEL_DOWN -> {
                selectedIndex = if (selectedIndex >= filteredItems.lastIndex) 0 else selectedIndex + 1
                invalidate()
                getSelectedItem()?.let { onSelectionChange?.invoke(it) }
                return true
            }
            MouseEventKind.PRESS -> {
                if (event.button == 0 && localRow in 0 until lastVisibleCount) {
                    val target = lastVisibleStart + localRow
                    if (target in filteredItems.indices) {
                        val wasSelected = target == selectedIndex
                        selectedIndex = target
                        invalidate()
                        getSelectedItem()?.let { item ->
                            if (wasSelected) onSelect?.invoke(item) else onSelectionChange?.invoke(item)
                        }
                        return true
                    }
                }
            }
            else -> Unit
        }
        return false
    }

    override fun render(width: Int): List<String> {
        val maxVis = effectiveMaxVisible()
        val existing = cachedLines
        if (existing != null && cachedWidth == width && cachedMaxVisible == maxVis && cachedVersion == renderVersion) {
            return existing
        }
        if (filteredItems.isEmpty()) {
            lastVisibleStart = 0
            lastVisibleCount = 0
            val emptyOut = listOf(theme.noMatch(noMatchTextProvider?.invoke() ?: "  (no matches)"))
            cachedWidth = width
            cachedMaxVisible = maxVis
            cachedVersion = renderVersion
            cachedLines = emptyOut
            return emptyOut
        }
        val visibleCount = maxVis.coerceAtMost(filteredItems.size)
        val half = visibleCount / 2
        val start = (selectedIndex - half).coerceIn(0, (filteredItems.size - visibleCount).coerceAtLeast(0))
        val end = (start + visibleCount).coerceAtMost(filteredItems.size)
        lastVisibleStart = start
        lastVisibleCount = (end - start).coerceAtLeast(0)

        val out = ArrayList<String>(visibleCount + 1)
        val twoCol = width > 40
        val labelColWidth = if (twoCol) (width * 42 / 100).coerceIn(14, 34) else (width - 2).coerceAtLeast(1)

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
        cachedWidth = width
        cachedMaxVisible = maxVis
        cachedVersion = renderVersion
        cachedLines = out
        return out
    }
}

public data class SettingsItem(
    val id: String,
    val label: String,
    val currentValue: String,
    val values: List<String> = emptyList(),
    val description: String? = null,
    val valueLabels: Map<String, String> = emptyMap(),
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
 * Interactive settings key/value picker supporting forward/backward value cycling (`←`/`→`/Enter/Space),
 * PageUp/PageDown, dynamic small-terminal sizing, and cached rendering.
 */
public class SettingsList(
    items: List<SettingsItem>,
    public val maxVisible: Int = 10,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val themeProvider: () -> SettingsListTheme = { SettingsListTheme() },
    public var onChange: ((id: String, newValue: String) -> Unit)? = null,
    public var onCancel: (() -> Unit)? = null,
    private val maxVisibleProvider: (() -> Int)? = null,
    private val themeVersionProvider: (() -> Long)? = null,
    private val hintProvider: (() -> String)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val itemsState = items.toMutableList()
    private var selectedIndex = 0
    private var lastVisibleStart = 0
    private var lastVisibleCount = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedThemeRef: SettingsListTheme? = null
    private var cachedVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun effectiveMaxVisible(): Int = (maxVisibleProvider?.invoke() ?: maxVisible).coerceAtLeast(1)

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    /**
     * Replaces all items in place (e.g., after changing UI language) while preserving the active selection.
     */
    public fun replaceItems(newItems: List<SettingsItem>) {
        val prevId = itemsState.getOrNull(selectedIndex)?.id
        itemsState.clear()
        itemsState.addAll(newItems)
        selectedIndex = when {
            itemsState.isEmpty() -> 0
            prevId != null -> itemsState.indexOfFirst { it.id == prevId }.takeIf { it >= 0 }
                ?: selectedIndex.coerceIn(0, itemsState.lastIndex)
            else -> selectedIndex.coerceIn(0, itemsState.lastIndex)
        }
        invalidate()
    }

    private fun cycleSelected(step: Int) {
        val item = itemsState.getOrNull(selectedIndex) ?: return
        if (item.values.isEmpty()) return
        val idx = item.values.indexOf(item.currentValue).coerceAtLeast(0)
        val nextIdx = ((idx + step) % item.values.size + item.values.size) % item.values.size
        val next = item.values[nextIdx]
        if (next != item.currentValue) {
            itemsState[selectedIndex] = item.copy(currentValue = next)
            invalidate()
            onChange?.invoke(item.id, next)
        }
    }

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()
        if ("tui.select.cancel" in actions) {
            onCancel?.invoke()
            return
        }
        if (itemsState.isEmpty()) return
        val pageStep = effectiveMaxVisible()
        when {
            "tui.select.up" in actions -> {
                selectedIndex = if (selectedIndex <= 0) itemsState.lastIndex else selectedIndex - 1
                invalidate()
            }
            "tui.select.down" in actions -> {
                selectedIndex = if (selectedIndex >= itemsState.lastIndex) 0 else selectedIndex + 1
                invalidate()
            }
            "tui.select.pageUp" in actions -> {
                selectedIndex = (selectedIndex - pageStep).coerceAtLeast(0)
                invalidate()
            }
            "tui.select.pageDown" in actions -> {
                selectedIndex = (selectedIndex + pageStep).coerceAtMost(itemsState.lastIndex)
                invalidate()
            }
            parsed == "left" -> cycleSelected(-1)
            parsed == "right" || "tui.select.confirm" in actions || parsed == "space" || data == " " -> cycleSelected(+1)
        }
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (itemsState.isEmpty()) return false
        when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                selectedIndex = if (selectedIndex <= 0) itemsState.lastIndex else selectedIndex - 1
                invalidate()
                return true
            }
            MouseEventKind.WHEEL_DOWN -> {
                selectedIndex = if (selectedIndex >= itemsState.lastIndex) 0 else selectedIndex + 1
                invalidate()
                return true
            }
            MouseEventKind.PRESS -> {
                if (event.button == 0 && localRow in 0 until lastVisibleCount) {
                    val target = lastVisibleStart + localRow
                    if (target in itemsState.indices) {
                        val wasSelected = target == selectedIndex
                        selectedIndex = target
                        invalidate()
                        if (wasSelected) cycleSelected(+1)
                        return true
                    }
                }
            }
            else -> Unit
        }
        return false
    }

    override fun render(width: Int): List<String> {
        val maxVis = effectiveMaxVisible()
        val hasVersionProvider = themeVersionProvider != null
        val themeVer = themeVersionProvider?.invoke() ?: 0L
        val existing = cachedLines
        if (hasVersionProvider) {
            if (
                existing != null &&
                cachedWidth == width &&
                cachedMaxVisible == maxVis &&
                cachedThemeVersion == themeVer &&
                cachedVersion == renderVersion
            ) {
                return existing
            }
        }
        val theme = themeProvider()
        if (
            !hasVersionProvider &&
            existing != null &&
            cachedWidth == width &&
            cachedMaxVisible == maxVis &&
            cachedThemeRef === theme &&
            cachedVersion == renderVersion
        ) {
            return existing
        }

        val out = ArrayList<String>(maxVis + 5)
        if (itemsState.isNotEmpty()) {
            val visibleCount = maxVis.coerceAtMost(itemsState.size)
            val half = visibleCount / 2
            val start = (selectedIndex - half).coerceIn(0, (itemsState.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(itemsState.size)
            lastVisibleStart = start
            lastVisibleCount = (end - start).coerceAtLeast(0)
            for (i in start until end) {
                val item = itemsState[i]
                val selected = i == selectedIndex
                val prefix = if (selected) theme.selectedPrefix("→ ") else "  "
                val labelW = (width * 45 / 100).coerceIn(6, 32).coerceAtMost((width - 6).coerceAtLeast(4))
                val labelPlain = truncateToWidth(item.label, labelW)
                val labelStyled = padToWidth(if (selected) theme.selectedText(labelPlain) else theme.normalText(labelPlain), labelW)
                val displayValue = item.valueLabels[item.currentValue] ?: item.currentValue
                val valStyled = if (selected) theme.valueSelected(displayValue) else theme.valueNormal(displayValue)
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
        val hintText = hintProvider?.invoke() ?: "  ↑↓ navigate · ←→/Enter/Space toggle · Esc close"
        out += theme.hint(truncateToWidth(hintText, width))
        cachedWidth = width
        cachedMaxVisible = maxVis
        cachedThemeVersion = themeVer
        cachedThemeRef = theme
        cachedVersion = renderVersion
        cachedLines = out
        return out
    }
}
