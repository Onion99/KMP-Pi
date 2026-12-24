package dev.pi.coding.modes.interactive

import dev.pi.ai.model.Model
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.availableThinkingLevels
import dev.pi.ai.model.clampThinkingLevel
import dev.pi.tui.components.SelectItem
import dev.pi.tui.components.SelectList
import dev.pi.tui.core.Component
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.fuzzyFilterPrelowered
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.prevGraphemeStart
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
    private val maxVisibleProvider: (() -> Int)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var query: String = ""
    private var lastThemeVersion: Long = InteractiveTheme.version
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private var list: SelectList = buildList()

    private fun effectiveMaxVisible(): Int = (maxVisibleProvider?.invoke() ?: maxVisible).coerceAtLeast(1)

    private fun buildList(): SelectList = SelectList(
        items = items,
        maxVisible = maxVisible,
        theme = InteractiveTheme.selectListTheme(),
        keybindings = keybindings,
        onSelect = onSelect,
        onCancel = onCancel,
        maxVisibleProvider = maxVisibleProvider,
    )

    override fun invalidate() {
        renderVersion++
        cachedLines = null
        list.invalidate()
    }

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
                invalidate()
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
            invalidate()
            return
        }
        when {
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (query.isNotEmpty()) {
                    query = query.substring(0, prevGraphemeStart(query, query.length))
                    list.setFilter(query)
                    invalidate()
                }
            }
            parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions -> {
                if (query.isNotEmpty()) {
                    query = ""
                    list.setFilter("")
                    invalidate()
                }
            }
            else -> {
                val printable = decodePrintableKey(data) ?: return
                query += printable
                list.setFilter(query)
                invalidate()
            }
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        val maxVis = effectiveMaxVisible()
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxVisible == maxVis &&
            cachedThemeVersion == themeVer &&
            cachedRenderVersion == renderVersion
        ) {
            return existing
        }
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
        val escAction = if (query.isNotEmpty()) "Esc clear" else "Esc close"
        val hint = InteractiveTheme.muted(
            truncateToWidth("↑↓ navigate · Enter select · Type to filter · $escAction", width),
        )

        val listLines = list.render(width)
        val out = ArrayList<String>(listLines.size + 4)
        out += truncateToWidth(searchRow, width)
        out += divider
        out.addAll(listLines)
        out += divider
        out += hint
        cachedWidth = width
        cachedMaxVisible = maxVis
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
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
    private val maxVisibleProvider: (() -> Int)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val searchKeyByEntry: Map<PaletteEntry, String> = entries.associateWith {
        "${it.category.label} ${it.label} ${it.meta} ${it.keywords}".lowercase()
    }
    private var query: String = ""
    private var categoryFilter: PaletteCategory? = null
    private var filtered: List<PaletteEntry> = entries
    private var selectedIndex: Int = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun effectiveMaxVisible(): Int = (maxVisibleProvider?.invoke() ?: maxVisible).coerceAtLeast(1)

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    public fun getQuery(): String = query
    public fun getActiveCategory(): PaletteCategory? = categoryFilter
    public fun getFilteredEntries(): List<PaletteEntry> = filtered

    private fun refilter() {
        val base = if (categoryFilter == null) entries else entries.filter { it.category == categoryFilter }
        filtered = if (query.isBlank()) {
            base
        } else {
            fuzzyFilterPrelowered(base, query) { searchKeyByEntry[it].orEmpty() }
        }
        selectedIndex = 0
        invalidate()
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
        val pageStep = effectiveMaxVisible()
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
                    invalidate()
                }
            }
            "tui.select.down" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = if (selectedIndex >= filtered.lastIndex) 0 else selectedIndex + 1
                    invalidate()
                }
            }
            "tui.select.pageUp" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = (selectedIndex - pageStep).coerceAtLeast(0)
                    invalidate()
                }
            }
            "tui.select.pageDown" in actions -> {
                if (filtered.isNotEmpty()) {
                    selectedIndex = (selectedIndex + pageStep).coerceAtMost(filtered.lastIndex)
                    invalidate()
                }
            }
            "tui.select.confirm" in actions -> {
                val chosen = filtered.getOrNull(selectedIndex) ?: return
                onClose()
                chosen.onExecute()
            }
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (query.isNotEmpty()) {
                    query = query.substring(0, prevGraphemeStart(query, query.length))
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
        val maxVis = effectiveMaxVisible()
        val themeVer = InteractiveTheme.version
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxVisible == maxVis &&
            cachedThemeVersion == themeVer &&
            cachedRenderVersion == renderVersion
        ) {
            return existing
        }

        val catLabel = categoryFilter?.label ?: "ALL"
        val queryDisplay = if (query.isEmpty()) {
            CURSOR_MARKER + renderFakeCursor(" ") + InteractiveTheme.muted("Search models, actions, themes, sessions...")
        } else {
            InteractiveTheme.primary(query) + CURSOR_MARKER + renderFakeCursor(" ")
        }
        val badge = InteractiveTheme.muted("[$catLabel · ${filtered.size}/${entries.size}]")
        val searchRow = spreadLeftRight(InteractiveTheme.accent("⌘ ") + queryDisplay, badge, width)
        val divider = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4)))

        val out = ArrayList<String>(maxVis + 5)
        out += truncateToWidth(searchRow, width)
        out += divider

        if (filtered.isEmpty()) {
            out += InteractiveTheme.muted("  (no matching commands or models)")
        } else {
            val visibleCount = maxVis.coerceAtMost(filtered.size)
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
                val isCurrentItem = item.meta.startsWith("current") || item.meta == "active"
                val statusDot = if (isCurrentItem) InteractiveTheme.success("● ") else ""
                val metaStyled = when {
                    item.meta.isBlank() -> ""
                    selected -> InteractiveTheme.secondary(item.meta)
                    else -> InteractiveTheme.muted(item.meta)
                }
                val row = spreadLeftRight("$arrow$catStyled  $statusDot$labelStyled", metaStyled, width)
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
        val escAction = if (query.isNotEmpty()) "Esc clear" else "Esc close"
        out += InteractiveTheme.muted(
            truncateToWidth("↑↓ navigate · Enter run · Tab filter ($catLabel) · $escAction", width),
        )
        cachedWidth = width
        cachedMaxVisible = maxVis
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
        return out
    }
}

public data class ModelSelectorItem(
    val model: Model,
    val isCurrent: Boolean = false,
    val isDefault: Boolean = false,
    val isAvailable: Boolean = false,
)

public enum class ModelSelectorScope(public val label: String) {
    ALL("All"),
    READY("Ready"),
}

/**
 * Unified `/model` modal combining fuzzy model search, availability badges (`●`/`○`),
 * `Tab` scope switching (`All`/`Ready`), and a live bottom Effort slider (`←`/`→` or `Shift+Tab`)
 * that adapts to the highlighted model's [availableThinkingLevels] while preserving [desiredEffort].
 */
public class ModelSelectorModal(
    items: List<ModelSelectorItem>,
    initialEffort: ThinkingLevel,
    private val maxVisibleProvider: () -> Int = { 8 },
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onApply: (model: Model, effort: ThinkingLevel) -> Unit,
    private val onSaveDefault: ((model: Model, effort: ThinkingLevel) -> Unit)? = null,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val sortedItems: List<ModelSelectorItem> = items.sortedWith(
        compareByDescending<ModelSelectorItem> { it.isCurrent }
            .thenByDescending { it.isDefault }
            .thenByDescending { it.isAvailable },
    )
    private val readyItems: List<ModelSelectorItem> = sortedItems.filter { it.isAvailable }
    private val readyCount: Int = readyItems.size
    private val searchTextByItem: Map<ModelSelectorItem, String> = sortedItems.associateWith { item ->
        val readyTag = if (item.isAvailable) "ready" else ""
        val defaultTag = if (item.isDefault) "default" else ""
        val currentTag = if (item.isCurrent) "current" else ""
        val reasoningTag = if (item.model.reasoning) "reasoning thinking" else "standard"
        "${item.model.provider}/${item.model.id} ${item.model.name} $readyTag $defaultTag $currentTag $reasoningTag".lowercase()
    }

    private var query: String = ""
    private var scope: ModelSelectorScope = ModelSelectorScope.ALL
    private var filtered: List<ModelSelectorItem> = sortedItems
    private var selectedIndex: Int = sortedItems.indexOfFirst { it.isCurrent }.takeIf { it >= 0 } ?: 0
    private var desiredEffort: ThinkingLevel = initialEffort
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    public fun getQuery(): String = query
    public fun getScope(): ModelSelectorScope = scope
    public fun getFilteredCount(): Int = filtered.size
    public fun getSelectedItem(): ModelSelectorItem? = filtered.getOrNull(selectedIndex)
    public fun getDesiredEffort(): ThinkingLevel = desiredEffort

    public fun getEffectiveEffort(): ThinkingLevel {
        val model = getSelectedItem()?.model ?: return desiredEffort
        return clampThinkingLevel(model, desiredEffort)
    }

    private fun baseItemsForScope(): List<ModelSelectorItem> = when (scope) {
        ModelSelectorScope.ALL -> sortedItems
        ModelSelectorScope.READY -> readyItems
    }

    private fun refilter(keepSelected: Boolean) {
        val prevSelected = if (keepSelected) getSelectedItem()?.model else null
        val base = baseItemsForScope()
        filtered = if (query.isBlank()) {
            base
        } else {
            fuzzyFilterPrelowered(base, query) { item -> searchTextByItem[item].orEmpty() }
        }
        selectedIndex = when {
            filtered.isEmpty() -> 0
            prevSelected != null -> {
                val kept = filtered.indexOfFirst {
                    it.model.provider == prevSelected.provider && it.model.id == prevSelected.id
                }
                if (kept >= 0) kept
                else filtered.indexOfFirst { it.isCurrent }.takeIf { it >= 0 } ?: 0
            }
            query.isBlank() -> filtered.indexOfFirst { it.isCurrent }.takeIf { it >= 0 } ?: 0
            else -> 0
        }
        invalidate()
    }

    private fun stepEffort(delta: Int) {
        val model = getSelectedItem()?.model ?: return
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) return
        val effective = clampThinkingLevel(model, desiredEffort)
        val curIdx = levels.indexOf(effective).coerceAtLeast(0)
        val nextIdx = (curIdx + delta).coerceIn(0, levels.lastIndex)
        desiredEffort = levels[nextIdx]
        invalidate()
    }

    private fun cycleEffort() {
        val model = getSelectedItem()?.model ?: return
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) return
        val effective = clampThinkingLevel(model, desiredEffort)
        val curIdx = levels.indexOf(effective).coerceAtLeast(0)
        desiredEffort = levels[(curIdx + 1) % levels.size]
        invalidate()
    }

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
                refilter(keepSelected = true)
            } else {
                onCancel()
            }
            return
        }
        when {
            parsed == "left" -> stepEffort(-1)
            parsed == "right" -> stepEffort(+1)
            parsed == "shift+tab" -> cycleEffort()
            parsed == "tab" || "tui.editor.tab" in actions -> {
                scope = if (scope == ModelSelectorScope.ALL) ModelSelectorScope.READY else ModelSelectorScope.ALL
                refilter(keepSelected = true)
            }
            parsed == "ctrl+s" && onSaveDefault != null -> {
                val chosen = getSelectedItem() ?: return
                onSaveDefault.invoke(chosen.model, clampThinkingLevel(chosen.model, desiredEffort))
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
                    val step = maxVisibleProvider().coerceAtLeast(1)
                    selectedIndex = (selectedIndex - step).coerceAtLeast(0)
                }
            }
            "tui.select.pageDown" in actions -> {
                if (filtered.isNotEmpty()) {
                    val step = maxVisibleProvider().coerceAtLeast(1)
                    selectedIndex = (selectedIndex + step).coerceAtMost(filtered.lastIndex)
                }
            }
            "tui.select.confirm" in actions -> {
                val chosen = getSelectedItem() ?: return
                onApply(chosen.model, clampThinkingLevel(chosen.model, desiredEffort))
            }
            parsed == "backspace" || "tui.editor.backspace" in actions -> {
                if (query.isNotEmpty()) {
                    query = query.substring(0, prevGraphemeStart(query, query.length))
                    refilter(keepSelected = false)
                }
            }
            parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions -> {
                if (query.isNotEmpty()) {
                    query = ""
                    refilter(keepSelected = true)
                }
            }
            else -> {
                val printable = decodePrintableKey(data) ?: return
                query += printable
                refilter(keepSelected = false)
            }
        }
        invalidate()
    }

    override fun render(width: Int): List<String> {
        val maxVis = maxVisibleProvider().coerceAtLeast(1)
        val themeVer = InteractiveTheme.version
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxVisible == maxVis &&
            cachedThemeVersion == themeVer &&
            cachedRenderVersion == renderVersion
        ) {
            return existing
        }

        val baseTotal = baseItemsForScope().size
        val scopeBadge = if (width >= 48) {
            val allLabel = if (scope == ModelSelectorScope.ALL) {
                InteractiveTheme.accentBold("All")
            } else {
                InteractiveTheme.muted("All")
            }
            val readyLabel = if (scope == ModelSelectorScope.READY) {
                InteractiveTheme.accentBold("Ready:$readyCount")
            } else {
                InteractiveTheme.muted("Ready:$readyCount")
            }
            InteractiveTheme.muted("[") + allLabel + InteractiveTheme.muted("|") + readyLabel +
                InteractiveTheme.muted("] (${filtered.size}/$baseTotal)")
        } else {
            InteractiveTheme.muted("(${filtered.size}/$baseTotal)")
        }

        val queryDisplay = if (query.isEmpty()) {
            val placeholder = if (width >= 48) "Filter models (e.g. gpt, claude, gemini)..." else "Filter..."
            CURSOR_MARKER + renderFakeCursor(" ") + InteractiveTheme.muted(placeholder)
        } else {
            InteractiveTheme.primary(query) + CURSOR_MARKER + renderFakeCursor(" ")
        }
        val searchRow = spreadLeftRight(InteractiveTheme.accent("⌕ ") + queryDisplay, scopeBadge, width)
        val divider = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4)))

        val out = ArrayList<String>(maxVis + 8)
        out += truncateToWidth(searchRow, width)
        out += divider

        if (filtered.isEmpty()) {
            val emptyMsg = if (scope == ModelSelectorScope.READY && readyCount == 0) {
                "  No authenticated models (press Tab for All or run /login)"
            } else {
                "  (no matching models)"
            }
            out += truncateToWidth(InteractiveTheme.muted(emptyMsg), width)
        } else {
            val visibleCount = maxVis.coerceAtMost(filtered.size)
            val start = (selectedIndex - visibleCount / 2).coerceIn(0, (filtered.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(filtered.size)
            val showMeta = width >= 54
            for (i in start until end) {
                val item = filtered[i]
                val selected = i == selectedIndex
                val arrow = if (selected) InteractiveTheme.accentBold("→ ") else "  "
                val authDot = if (item.isAvailable) InteractiveTheme.success("●") else InteractiveTheme.muted("○")
                val idPlain = "${item.model.provider}/${item.model.id}"
                val idStyled = if (selected) {
                    AnsiColors.bold(InteractiveTheme.primary(idPlain))
                } else {
                    InteractiveTheme.primary(idPlain)
                }
                val tags = buildString {
                    if (item.isCurrent) append(" ").append(InteractiveTheme.accent("(current)"))
                    if (item.isDefault) {
                        val defStyle = if (selected) InteractiveTheme::secondary else InteractiveTheme::muted
                        append(" ").append(defStyle("· default"))
                    }
                }
                val left = "$arrow$authDot $idStyled$tags"
                val right = if (showMeta) {
                    val ctxText = if (item.model.contextWindow >= 1000) "${item.model.contextWindow / 1000}k" else ""
                    val kindText = if (item.model.reasoning) "reasoning" else "standard"
                    val meta = if (ctxText.isNotEmpty()) "$ctxText · $kindText" else kindText
                    if (selected) InteractiveTheme.secondary(meta) else InteractiveTheme.muted(meta)
                } else {
                    ""
                }
                val row = if (right.isNotEmpty()) spreadLeftRight(left, right, width) else truncateToWidth(left, width)
                out += if (selected) {
                    InteractiveTheme.fillSurface(row, width, InteractiveTheme.current.bgSelected)
                } else {
                    truncateToWidth(row, width)
                }
            }
            if (filtered.size > visibleCount) {
                out += truncateToWidth(InteractiveTheme.muted("  (${selectedIndex + 1}/${filtered.size})"), width)
            }
        }

        out += divider
        val selectedModel = getSelectedItem()?.model
        val effectiveEffort = getEffectiveEffort()
        out.addAll(renderEffortSlider(width, selectedModel, effectiveEffort))
        out += divider

        val escAction = if (query.isNotEmpty()) "Esc clear" else "Esc close"
        val hintText = when {
            width < 44 -> "↑↓ model · ←→ effort · Enter · $escAction"
            onSaveDefault != null -> "↑↓ model · ←→ effort · Tab scope · Enter apply · Ctrl+S default · $escAction"
            else -> "↑↓ model · ←→ effort · Tab scope · Enter apply · $escAction"
        }
        out += InteractiveTheme.muted(truncateToWidth(hintText, width))
        cachedWidth = width
        cachedMaxVisible = maxVis
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
        return out
    }

    private data class EffortTrackLayout(
        val labels: List<String>,
        val positions: IntArray,
        val totalWidth: Int,
    )

    private fun renderEffortSlider(width: Int, model: Model?, effectiveLevel: ThinkingLevel): List<String> {
        if (model == null) {
            return listOf(
                truncateToWidth(InteractiveTheme.muted("Effort  No model selected"), width),
                "",
            )
        }
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) {
            return listOf(
                truncateToWidth(
                    InteractiveTheme.muted("Effort") + "  " + InteractiveTheme.muted("Not supported by this model (off)"),
                    width,
                ),
                truncateToWidth(
                    InteractiveTheme.muted("        Select a reasoning model to adjust effort"),
                    width,
                ),
            )
        }

        val activeIdx = levels.indexOf(effectiveLevel).coerceAtLeast(0)
        val activeColor = InteractiveTheme.effortColor(effectiveLevel)
        val leftArrow = if (activeIdx > 0) InteractiveTheme.accent("◂") else InteractiveTheme.muted("◂")
        val rightArrow = if (activeIdx < levels.lastIndex) InteractiveTheme.accent("▸") else InteractiveTheme.muted("▸")

        val fullLabels = levels.map(::effortFullLabel)
        val shortLabels = levels.map(::effortShortLabel)

        val prefixPlain = "Effort  ◂ "
        val prefixStyled = InteractiveTheme.secondary("Effort") + "  $leftArrow "
        val suffixPlain = " ▸"
        val suffixStyled = " $rightArrow"

        val budgetHint = effortBudgetHint(effectiveLevel)
        val detailPlain = if (budgetHint.isNotEmpty()) "  $budgetHint" else ""
        val detailStyled = if (budgetHint.isNotEmpty()) "  " + InteractiveTheme.muted(budgetHint) else ""

        val availWithDetail = width - prefixPlain.length - suffixPlain.length - detailPlain.length
        val availWithoutDetail = width - prefixPlain.length - suffixPlain.length

        val resolved: Pair<EffortTrackLayout, Boolean>? =
            computeEffortTrackLayout(fullLabels, availWithDetail)?.let { it to detailPlain.isNotEmpty() }
                ?: computeEffortTrackLayout(fullLabels, availWithoutDetail)?.let { it to false }
                ?: computeEffortTrackLayout(shortLabels, availWithDetail)?.let { it to detailPlain.isNotEmpty() }
                ?: computeEffortTrackLayout(shortLabels, availWithoutDetail)?.let { it to false }

        if (resolved == null) {
            // Ultra-narrow fallback (< ~40 inner cols, e.g. 44x14 terminal): compact dot bar + active label
            val compactDots = buildString {
                for (i in levels.indices) {
                    if (i > 0) {
                        append(if (i <= activeIdx) activeColor("━") else InteractiveTheme.trackMuted("─"))
                    }
                    append(
                        when {
                            i == activeIdx -> AnsiColors.bold(activeColor("◎"))
                            i < activeIdx -> activeColor("●")
                            else -> InteractiveTheme.trackMuted("○")
                        },
                    )
                }
            }
            val line1 = InteractiveTheme.secondary("Effort") + " $leftArrow $compactDots $rightArrow"
            val suffixInfo = if (budgetHint.isNotEmpty()) "$budgetHint · ${activeIdx + 1}/${levels.size}" else "${activeIdx + 1}/${levels.size}"
            val line2 = "       " + AnsiColors.bold(activeColor(effectiveLevel.name.lowercase())) +
                InteractiveTheme.muted(" ($suffixInfo)")
            return listOf(truncateToWidth(line1, width), truncateToWidth(line2, width))
        }

        val (trackLayout, showDetail) = resolved
        val positions = trackLayout.positions
        val labels = trackLayout.labels

        val trackBuf = StringBuilder()
        var col = 0
        for (i in levels.indices) {
            val targetCol = positions[i]
            if (i == 0) {
                if (targetCol > 0) {
                    trackBuf.append(" ".repeat(targetCol))
                    col = targetCol
                }
            } else {
                val segLen = (targetCol - col).coerceAtLeast(0)
                if (segLen > 0) {
                    val seg = if (i <= activeIdx) {
                        activeColor("━".repeat(segLen))
                    } else {
                        InteractiveTheme.trackMuted("─".repeat(segLen))
                    }
                    trackBuf.append(seg)
                    col += segLen
                }
            }
            trackBuf.append(
                when {
                    i == activeIdx -> AnsiColors.bold(activeColor("◎"))
                    i < activeIdx -> activeColor("●")
                    else -> InteractiveTheme.trackMuted("○")
                },
            )
            col += 1
        }
        val trailing = (trackLayout.totalWidth - col).coerceAtLeast(0)
        if (trailing > 0) trackBuf.append(" ".repeat(trailing))

        val line1 = prefixStyled + trackBuf.toString() + suffixStyled + if (showDetail) detailStyled else ""

        val labelBuf = StringBuilder()
        labelBuf.append(" ".repeat(prefixPlain.length))
        var labelCol = 0
        for (i in labels.indices) {
            val lbl = labels[i]
            val startCol = (positions[i] - lbl.length / 2).coerceAtLeast(labelCol)
            if (startCol > labelCol) {
                labelBuf.append(" ".repeat(startCol - labelCol))
                labelCol = startCol
            }
            val styledLbl = if (i == activeIdx) {
                AnsiColors.bold(activeColor(lbl))
            } else {
                InteractiveTheme.muted(lbl)
            }
            labelBuf.append(styledLbl)
            labelCol += lbl.length
        }

        val out1 = truncateToWidth(line1, width)
        val out2 = truncateToWidth(labelBuf.toString(), width)
        return listOf(out1, out2)
    }

    private fun computeEffortTrackLayout(labels: List<String>, maxWidth: Int): EffortTrackLayout? {
        val n = labels.size
        if (n < 2 || maxWidth <= 0) return null
        val leftMargin = labels[0].length / 2
        val rightMargin = labels[n - 1].length - 1 - (labels[n - 1].length / 2)
        val minSteps = IntArray(n - 1) { i ->
            val rHalf = labels[i].length - 1 - (labels[i].length / 2)
            val lHalf = labels[i + 1].length / 2
            rHalf + lHalf + 2
        }
        val minSpan = minSteps.sum()
        val minTotal = leftMargin + minSpan + rightMargin + 1
        if (minTotal > maxWidth) return null

        val targetTotal = minOf(maxWidth, minTotal + (n - 1) * 5)
        val usableSpan = targetTotal - leftMargin - rightMargin - 1
        val uniformStep = usableSpan / (n - 1)
        val maxRequiredStep = minSteps.max()

        val positions = IntArray(n)
        if (uniformStep >= maxRequiredStep) {
            val extraRem = usableSpan - uniformStep * (n - 1)
            var x = leftMargin
            positions[0] = x
            for (i in 0 until n - 1) {
                x += uniformStep + if (i < extraRem) 1 else 0
                positions[i + 1] = x
            }
        } else {
            val slack = usableSpan - minSpan
            val baseAdd = slack / (n - 1)
            val rem = slack % (n - 1)
            var x = leftMargin
            positions[0] = x
            for (i in 0 until n - 1) {
                x += minSteps[i] + baseAdd + if (i < rem) 1 else 0
                positions[i + 1] = x
            }
        }
        val actualTotal = positions[n - 1] + rightMargin + 1
        return EffortTrackLayout(labels = labels, positions = positions, totalWidth = actualTotal)
    }

    private fun effortFullLabel(level: ThinkingLevel): String = level.name.lowercase()

    private fun effortShortLabel(level: ThinkingLevel): String = when (level) {
        ThinkingLevel.OFF -> "off"
        ThinkingLevel.MINIMAL -> "min"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "med"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhi"
        ThinkingLevel.MAX -> "max"
    }

    private fun effortBudgetHint(level: ThinkingLevel): String = when (level) {
        ThinkingLevel.OFF -> ""
        ThinkingLevel.MINIMAL -> "~1k"
        ThinkingLevel.LOW -> "~2k"
        ThinkingLevel.MEDIUM -> "~8k"
        ThinkingLevel.HIGH -> "~16k"
        ThinkingLevel.XHIGH -> "~32k"
        ThinkingLevel.MAX -> "max"
    }
}
