package dev.pik.coding.modes.interactive

import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.ai.model.clampThinkingLevel
import dev.pik.ai.model.isCliBackend
import dev.pik.coding.i18n.S
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Editor
import dev.pik.tui.components.EditorTheme
import dev.pik.tui.components.SelectItem
import dev.pik.tui.components.SelectList
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.extractBracketedPaste
import dev.pik.tui.input.fuzzyFilterPrelowered
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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

    private val queryBuf: SingleLineTextBuffer = SingleLineTextBuffer()
    private var lastThemeVersion: Long = uiRenderVersion()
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
        noMatchTextProvider = { S.noMatches },
    )

    override fun invalidate() {
        renderVersion++
        cachedLines = null
        list.invalidate()
    }

    public fun getQuery(): String = queryBuf.value
    public fun getFilteredCount(): Int = list.getFilteredItems().size

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        val handled = when (event.kind) {
            MouseEventKind.WHEEL_UP, MouseEventKind.WHEEL_DOWN -> list.handleMouse(event, 0, localCol)
            MouseEventKind.PRESS -> if (localRow >= 2) list.handleMouse(event, localRow - 2, localCol) else false
            else -> false
        }
        if (handled) invalidate()
        return handled
    }

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c") {
            onCancel()
            return
        }
        if ("tui.select.cancel" in actions) {
            if (queryBuf.clear()) {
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
        when (queryBuf.handleEditInput(data, keybindings)) {
            SingleLineTextBuffer.EditResult.CHANGED -> {
                list.setFilter(queryBuf.value)
                invalidate()
            }
            SingleLineTextBuffer.EditResult.MOVED -> invalidate()
            SingleLineTextBuffer.EditResult.IGNORED -> Unit
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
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
            if (queryBuf.isNotEmpty()) list.setFilter(queryBuf.value)
            repeat(prevIdx.coerceAtMost((list.getFilteredItems().size - 1).coerceAtLeast(0))) {
                list.handleInput("\u001B[B")
            }
            lastThemeVersion = themeVer
        }

        val matched = list.getFilteredItems().size
        val countTag = InteractiveTheme.muted("($matched/${items.size})")
        val queryBudget = (width - 3 - visibleWidth(countTag)).coerceAtLeast(4)
        val queryDisplay = queryBuf.renderViewport(
            maxWidth = queryBudget,
            placeholder = placeholder,
            valueStyle = InteractiveTheme::primary,
            placeholderStyle = InteractiveTheme::muted,
            mutedStyle = InteractiveTheme::muted,
        )
        val searchRow = spreadLeftRight(
            InteractiveTheme.accent("› ") + queryDisplay,
            countTag,
            width,
        )
        val divider = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4)))
        val hint = InteractiveTheme.muted(
            truncateToWidth(S.filterModalHint(queryBuf.isNotEmpty()), width),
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
    LOOP("LOOP"),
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

    private class IndexedPaletteEntry(
        val entry: PaletteEntry,
        val searchKey: String,
    ) {
        var cachedWidth: Int = -1
        var cachedThemeVer: Long = -1L
        var cachedNormalRow: String? = null
        var cachedSelectedRow: String? = null
    }

    private val indexedEntries: List<IndexedPaletteEntry> = entries.map {
        IndexedPaletteEntry(it, "${it.category.label} ${it.label} ${it.meta} ${it.keywords}".lowercase())
    }
    private val queryBuf: SingleLineTextBuffer = SingleLineTextBuffer()
    private var categoryFilter: PaletteCategory? = null
    private var filtered: List<IndexedPaletteEntry> = indexedEntries
    private var selectedIndex: Int = 0
    private var lastVisibleStart: Int = 0
    private var lastVisibleCount: Int = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private var cachedDividerWidth: Int = -1
    private var cachedDividerThemeVer: Long = -1L
    private var cachedDivider: String = ""

    private fun effectiveMaxVisible(): Int = (maxVisibleProvider?.invoke() ?: maxVisible).coerceAtLeast(1)

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    public fun getQuery(): String = queryBuf.value
    public fun getActiveCategory(): PaletteCategory? = categoryFilter
    public fun getFilteredEntries(): List<PaletteEntry> = filtered.map { it.entry }

    private fun refilter() {
        val base = if (categoryFilter == null) {
            indexedEntries
        } else {
            indexedEntries.filter { it.entry.category == categoryFilter }
        }
        val q = queryBuf.value
        filtered = if (q.isBlank()) {
            base
        } else {
            fuzzyFilterPrelowered(base, q) { it.searchKey }
        }
        selectedIndex = 0
        invalidate()
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (filtered.isEmpty()) return false
        when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                selectedIndex = if (selectedIndex <= 0) filtered.lastIndex else selectedIndex - 1
                invalidate()
                return true
            }
            MouseEventKind.WHEEL_DOWN -> {
                selectedIndex = if (selectedIndex >= filtered.lastIndex) 0 else selectedIndex + 1
                invalidate()
                return true
            }
            MouseEventKind.PRESS -> {
                val listRow = localRow - 2
                if (event.button == 0 && listRow in 0 until lastVisibleCount) {
                    val target = lastVisibleStart + listRow
                    if (target in filtered.indices) {
                        val wasSelected = target == selectedIndex
                        selectedIndex = target
                        invalidate()
                        if (wasSelected) {
                            val chosen = filtered[target].entry
                            onClose()
                            chosen.onExecute()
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
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c") {
            onClose()
            return
        }
        if ("tui.select.cancel" in actions) {
            if (queryBuf.clear()) {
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
                val chosen = filtered.getOrNull(selectedIndex)?.entry ?: return
                onClose()
                chosen.onExecute()
            }
            else -> {
                when (queryBuf.handleEditInput(data, keybindings)) {
                    SingleLineTextBuffer.EditResult.CHANGED -> refilter()
                    SingleLineTextBuffer.EditResult.MOVED -> invalidate()
                    SingleLineTextBuffer.EditResult.IGNORED -> Unit
                }
            }
        }
    }

    override fun render(width: Int): List<String> {
        val maxVis = effectiveMaxVisible()
        val themeVer = uiRenderVersion()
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

        val catLabel = categoryFilter?.let { S.paletteCategoryLabel(it.label) } ?: S.paletteAllLabel
        val badge = InteractiveTheme.muted("[$catLabel · ${filtered.size}/${entries.size}]")
        val queryBudget = (width - 3 - visibleWidth(badge)).coerceAtLeast(4)
        val queryDisplay = queryBuf.renderViewport(
            maxWidth = queryBudget,
            placeholder = S.paletteSearchPlaceholder,
            valueStyle = InteractiveTheme::primary,
            placeholderStyle = InteractiveTheme::muted,
            mutedStyle = InteractiveTheme::muted,
        )
        val searchRow = spreadLeftRight(InteractiveTheme.accent("› ") + queryDisplay, badge, width)
        val divider = if (cachedDividerWidth == width && cachedDividerThemeVer == themeVer) {
            cachedDivider
        } else {
            InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4))).also {
                cachedDividerWidth = width
                cachedDividerThemeVer = themeVer
                cachedDivider = it
            }
        }

        val out = ArrayList<String>(maxVis + 5)
        out += truncateToWidth(searchRow, width)
        out += divider

        if (filtered.isEmpty()) {
            lastVisibleStart = 0
            lastVisibleCount = 0
            out += InteractiveTheme.muted(S.paletteNoMatching)
        } else {
            val visibleCount = maxVis.coerceAtMost(filtered.size)
            val start = (selectedIndex - visibleCount / 2).coerceIn(0, (filtered.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(filtered.size)
            lastVisibleStart = start
            lastVisibleCount = (end - start).coerceAtLeast(0)
            for (i in start until end) {
                val indexed = filtered[i]
                val selected = i == selectedIndex
                if (indexed.cachedWidth != width || indexed.cachedThemeVer != themeVer) {
                    indexed.cachedWidth = width
                    indexed.cachedThemeVer = themeVer
                    indexed.cachedNormalRow = null
                    indexed.cachedSelectedRow = null
                }
                val cachedRow = if (selected) indexed.cachedSelectedRow else indexed.cachedNormalRow
                out += cachedRow ?: run {
                    val item = indexed.entry
                    val arrow = if (selected) InteractiveTheme.accentBold("› ") else "  "
                    val catText = padToWidth(S.paletteCategoryLabel(item.category.label), 7)
                    val catStyled = when (item.category) {
                        PaletteCategory.MODEL -> InteractiveTheme.accent(catText)
                        PaletteCategory.ACTION -> InteractiveTheme.toolBadge(catText)
                        PaletteCategory.LOOP -> InteractiveTheme.accentBold(catText)
                        PaletteCategory.THEME -> InteractiveTheme.warning(catText)
                        PaletteCategory.SESSION -> InteractiveTheme.success(catText)
                        PaletteCategory.COMMAND -> InteractiveTheme.secondary(catText)
                    }
                    val labelStyled = if (selected) AnsiColors.bold(InteractiveTheme.primary(item.label)) else InteractiveTheme.primary(item.label)
                    val isCurrentItem = item.meta.startsWith("current") || item.meta == "active"
                    val statusDot = if (isCurrentItem) InteractiveTheme.success("· ") else ""
                    val metaStyled = when {
                        item.meta.isBlank() -> ""
                        selected -> InteractiveTheme.secondary(item.meta)
                        else -> InteractiveTheme.muted(item.meta)
                    }
                    val row = spreadLeftRight("$arrow$catStyled  $statusDot$labelStyled", metaStyled, width)
                    val built = if (selected) {
                        InteractiveTheme.fillSurface(row, width, InteractiveTheme.current.bgSelected)
                    } else {
                        truncateToWidth(row, width)
                    }
                    if (selected) indexed.cachedSelectedRow = built else indexed.cachedNormalRow = built
                    built
                }
            }
            if (filtered.size > visibleCount) {
                out += InteractiveTheme.muted("  (${selectedIndex + 1}/${filtered.size})")
            }
        }

        out += divider
        out += InteractiveTheme.muted(
            truncateToWidth(S.paletteHint(catLabel, queryBuf.isNotEmpty()), width),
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
    private val onRefresh: (() -> Unit)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private class IndexedModelItem(
        val item: ModelSelectorItem,
        val searchKey: String,
        val idPlain: String,
        val metaPlain: String,
    ) {
        var cachedWidth: Int = -1
        var cachedThemeVer: Long = -1L
        var cachedNormalRow: String? = null
        var cachedSelectedRow: String? = null
    }

    private var lastRawItems: List<ModelSelectorItem> = items
    private var sortedItems: List<IndexedModelItem> = indexItems(items)
    private var readyItems: List<IndexedModelItem> = sortedItems.filter { it.item.isAvailable }
    private var readyCount: Int = readyItems.size

    private val queryBuf: SingleLineTextBuffer = SingleLineTextBuffer()
    private var scope: ModelSelectorScope = ModelSelectorScope.ALL
    private var filtered: List<IndexedModelItem> = sortedItems
    private var selectedIndex: Int = sortedItems.indexOfFirst { it.item.isCurrent }.takeIf { it >= 0 } ?: 0

    private fun indexItems(items: List<ModelSelectorItem>): List<IndexedModelItem> = items.sortedWith(
        compareByDescending<ModelSelectorItem> { it.isCurrent }
            .thenByDescending { it.isDefault }
            .thenByDescending { it.isAvailable },
    ).map { item ->
        val m = item.model
        val idPlain = "${m.provider}/${m.id}"
        val ctxText = if (m.contextWindow >= 1000) "${m.contextWindow / 1000}k" else ""
        val kindText = if (m.reasoning) S.modelKindReasoning else S.modelKindStandard
        val cliBadge = if (m.isCliBackend) "[cli] · " else ""
        val metaPlain = cliBadge + if (ctxText.isNotEmpty()) "$ctxText · $kindText" else kindText
        val searchKey = buildString(idPlain.length + m.name.length + 56) {
            append(idPlain).append(' ').append(m.name)
            if (m.isCliBackend) append(" cli subscription")
            if (item.isAvailable) append(" ready")
            if (item.isDefault) append(" default")
            if (item.isCurrent) append(" current")
            append(if (m.reasoning) " reasoning thinking" else " standard")
        }.lowercase()
        IndexedModelItem(item, searchKey, idPlain, metaPlain)
    }

    /**
     * Replaces the selector's model list in-place (for example when background CLI model
     * discovery completes while the modal is open), preserving filter query, scope, selection,
     * and desired effort.
     */
    public fun updateItems(items: List<ModelSelectorItem>) {
        if (items === lastRawItems || items == lastRawItems) return
        lastRawItems = items
        val prevSelected = getSelectedItem()?.model
        sortedItems = indexItems(items)
        readyItems = sortedItems.filter { it.item.isAvailable }
        readyCount = readyItems.size
        cachedEffortLines = null
        val base = baseItemsForScope()
        val q = queryBuf.value
        filtered = if (q.isBlank()) base else fuzzyFilterPrelowered(base, q) { it.searchKey }
        selectedIndex = when {
            filtered.isEmpty() -> 0
            prevSelected != null -> {
                val kept = filtered.indexOfFirst {
                    it.item.model.provider.equals(prevSelected.provider, ignoreCase = true) &&
                        it.item.model.id.equals(prevSelected.id, ignoreCase = true)
                }
                if (kept >= 0) kept
                else filtered.indexOfFirst { it.item.isCurrent }.takeIf { it >= 0 } ?: 0
            }
            q.isBlank() -> filtered.indexOfFirst { it.item.isCurrent }.takeIf { it >= 0 } ?: 0
            else -> 0
        }
        invalidate()
    }
    private var lastVisibleStart: Int = 0
    private var lastVisibleCount: Int = 0
    private var lastEffortStartRow: Int = -1
    private var lastRenderWidth: Int = 60
    private var desiredEffort: ThinkingLevel = initialEffort
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private var cachedEffortWidth: Int = -1
    private var cachedEffortModel: Model? = null
    private var cachedEffortLevel: ThinkingLevel? = null
    private var cachedEffortThemeVer: Long = -1L
    private var cachedEffortLines: List<String>? = null
    private var cachedDividerWidth: Int = -1
    private var cachedDividerThemeVer: Long = -1L
    private var cachedDivider: String = ""
    private var cachedHintWidth: Int = -1
    private var cachedHintThemeVer: Long = -1L
    private var cachedHintHasQuery: Boolean = false
    private var cachedHintLine: String = ""

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    public fun getQuery(): String = queryBuf.value
    public fun getScope(): ModelSelectorScope = scope
    public fun getFilteredCount(): Int = filtered.size
    public fun getSelectedItem(): ModelSelectorItem? = filtered.getOrNull(selectedIndex)?.item
    public fun getDesiredEffort(): ThinkingLevel = desiredEffort

    public fun getEffectiveEffort(): ThinkingLevel {
        val model = getSelectedItem()?.model ?: return desiredEffort
        return clampThinkingLevel(model, desiredEffort)
    }

    private fun baseItemsForScope(): List<IndexedModelItem> = when (scope) {
        ModelSelectorScope.ALL -> sortedItems
        ModelSelectorScope.READY -> readyItems
    }

    private fun refilter(keepSelected: Boolean) {
        val prevSelected = if (keepSelected) getSelectedItem()?.model else null
        val base = baseItemsForScope()
        val q = queryBuf.value
        filtered = if (q.isBlank()) {
            base
        } else {
            fuzzyFilterPrelowered(base, q) { it.searchKey }
        }
        selectedIndex = when {
            filtered.isEmpty() -> 0
            prevSelected != null -> {
                val kept = filtered.indexOfFirst {
                    it.item.model.provider == prevSelected.provider && it.item.model.id == prevSelected.id
                }
                if (kept >= 0) kept
                else filtered.indexOfFirst { it.item.isCurrent }.takeIf { it >= 0 } ?: 0
            }
            q.isBlank() -> filtered.indexOfFirst { it.item.isCurrent }.takeIf { it >= 0 } ?: 0
            else -> 0
        }
        invalidate()
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                if (filtered.isEmpty()) return false
                selectedIndex = if (selectedIndex <= 0) filtered.lastIndex else selectedIndex - 1
                invalidate()
                return true
            }
            MouseEventKind.WHEEL_DOWN -> {
                if (filtered.isEmpty()) return false
                selectedIndex = if (selectedIndex >= filtered.lastIndex) 0 else selectedIndex + 1
                invalidate()
                return true
            }
            MouseEventKind.PRESS -> {
                if (event.button != 0) return false
                val listRow = localRow - 2
                if (listRow in 0 until lastVisibleCount) {
                    val target = lastVisibleStart + listRow
                    if (target in filtered.indices) {
                        val wasSelected = target == selectedIndex
                        selectedIndex = target
                        invalidate()
                        if (wasSelected) {
                            val chosen = filtered[target].item
                            onApply(chosen.model, clampThinkingLevel(chosen.model, desiredEffort))
                        }
                        return true
                    }
                }
                if (lastEffortStartRow >= 0 && localRow in lastEffortStartRow..(lastEffortStartRow + 1)) {
                    val mid = (lastRenderWidth / 2).coerceAtLeast(12)
                    if (localCol < mid) stepEffort(-1) else stepEffort(+1)
                    return true
                }
            }
            else -> Unit
        }
        return false
    }

    private fun stepEffort(delta: Int): Boolean {
        val model = getSelectedItem()?.model ?: return false
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) return false
        val effective = clampThinkingLevel(model, desiredEffort)
        val curIdx = levels.indexOf(effective).coerceAtLeast(0)
        val nextIdx = (curIdx + delta).coerceIn(0, levels.lastIndex)
        val next = levels[nextIdx]
        if (next == desiredEffort) return false
        desiredEffort = next
        invalidate()
        return true
    }

    private fun cycleEffort(): Boolean {
        val model = getSelectedItem()?.model ?: return false
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) return false
        val effective = clampThinkingLevel(model, desiredEffort)
        val curIdx = levels.indexOf(effective).coerceAtLeast(0)
        desiredEffort = levels[(curIdx + 1) % levels.size]
        invalidate()
        return true
    }

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c") {
            onCancel()
            return
        }
        if ("tui.select.cancel" in actions) {
            if (queryBuf.clear()) {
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
            (parsed == "ctrl+s" || "app.models.save" in actions) && onSaveDefault != null -> {
                val chosen = getSelectedItem() ?: return
                onSaveDefault.invoke(chosen.model, clampThinkingLevel(chosen.model, desiredEffort))
            }
            (parsed == "ctrl+r" || "app.models.refresh" in actions) && onRefresh != null -> {
                onRefresh.invoke()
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
                    val step = maxVisibleProvider().coerceAtLeast(1)
                    val nextIdx = (selectedIndex - step).coerceAtLeast(0)
                    if (nextIdx != selectedIndex) {
                        selectedIndex = nextIdx
                        invalidate()
                    }
                }
            }
            "tui.select.pageDown" in actions -> {
                if (filtered.isNotEmpty()) {
                    val step = maxVisibleProvider().coerceAtLeast(1)
                    val nextIdx = (selectedIndex + step).coerceAtMost(filtered.lastIndex)
                    if (nextIdx != selectedIndex) {
                        selectedIndex = nextIdx
                        invalidate()
                    }
                }
            }
            "tui.select.confirm" in actions -> {
                val chosen = getSelectedItem() ?: return
                onApply(chosen.model, clampThinkingLevel(chosen.model, desiredEffort))
            }
            else -> {
                val keepSel = parsed == "ctrl+u" || "tui.editor.deleteToLineStart" in actions
                when (queryBuf.handleEditInput(data, keybindings, allowHorizontalArrows = false)) {
                    SingleLineTextBuffer.EditResult.CHANGED -> refilter(keepSelected = keepSel)
                    SingleLineTextBuffer.EditResult.MOVED -> invalidate()
                    SingleLineTextBuffer.EditResult.IGNORED -> Unit
                }
            }
        }
    }

    override fun render(width: Int): List<String> {
        val maxVis = maxVisibleProvider().coerceAtLeast(1)
        val themeVer = uiRenderVersion()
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
                InteractiveTheme.accentBold(S.modelScopeAll)
            } else {
                InteractiveTheme.muted(S.modelScopeAll)
            }
            val readyText = S.modelScopeReady(readyCount)
            val readyLabel = if (scope == ModelSelectorScope.READY) {
                InteractiveTheme.accentBold(readyText)
            } else {
                InteractiveTheme.muted(readyText)
            }
            InteractiveTheme.muted("[") + allLabel + InteractiveTheme.muted("|") + readyLabel +
                InteractiveTheme.muted("] (${filtered.size}/$baseTotal)")
        } else {
            InteractiveTheme.muted("(${filtered.size}/$baseTotal)")
        }

        val placeholder = if (width >= 48) S.modelFilterPlaceholderWide else S.modelFilterPlaceholderNarrow
        val queryBudget = (width - 3 - visibleWidth(scopeBadge)).coerceAtLeast(4)
        val queryDisplay = queryBuf.renderViewport(
            maxWidth = queryBudget,
            placeholder = placeholder,
            valueStyle = InteractiveTheme::primary,
            placeholderStyle = InteractiveTheme::muted,
            mutedStyle = InteractiveTheme::muted,
        )
        val searchRow = spreadLeftRight(InteractiveTheme.accent("› ") + queryDisplay, scopeBadge, width)
        val divider = if (cachedDividerWidth == width && cachedDividerThemeVer == themeVer) {
            cachedDivider
        } else {
            InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(4))).also {
                cachedDividerWidth = width
                cachedDividerThemeVer = themeVer
                cachedDivider = it
            }
        }

        val out = ArrayList<String>(maxVis + 8)
        out += truncateToWidth(searchRow, width)
        out += divider

        if (filtered.isEmpty()) {
            lastVisibleStart = 0
            lastVisibleCount = 0
            val emptyMsg = if (scope == ModelSelectorScope.READY && readyCount == 0) {
                S.modelEmptyUnauthenticated
            } else {
                S.modelEmptyNoMatch
            }
            out += truncateToWidth(InteractiveTheme.muted(emptyMsg), width)
        } else {
            val visibleCount = maxVis.coerceAtMost(filtered.size)
            val start = (selectedIndex - visibleCount / 2).coerceIn(0, (filtered.size - visibleCount).coerceAtLeast(0))
            val end = (start + visibleCount).coerceAtMost(filtered.size)
            lastVisibleStart = start
            lastVisibleCount = (end - start).coerceAtLeast(0)
            val showMeta = width >= 54
            for (i in start until end) {
                val indexed = filtered[i]
                val selected = i == selectedIndex
                if (indexed.cachedWidth != width || indexed.cachedThemeVer != themeVer) {
                    indexed.cachedWidth = width
                    indexed.cachedThemeVer = themeVer
                    indexed.cachedNormalRow = null
                    indexed.cachedSelectedRow = null
                }
                val cachedRow = if (selected) indexed.cachedSelectedRow else indexed.cachedNormalRow
                out += cachedRow ?: run {
                    val item = indexed.item
                    val arrow = if (selected) InteractiveTheme.accentBold("› ") else "  "
                    val authDot = if (item.isAvailable) InteractiveTheme.success("·") else InteractiveTheme.muted(" ")
                    val idStyled = if (selected) {
                        AnsiColors.bold(InteractiveTheme.primary(indexed.idPlain))
                    } else {
                        InteractiveTheme.primary(indexed.idPlain)
                    }
                    val tags = if (!item.isCurrent && !item.isDefault) {
                        ""
                    } else {
                        buildString {
                            if (item.isCurrent) append(" ").append(InteractiveTheme.accent("(current)"))
                            if (item.isDefault) {
                                val defStyle = if (selected) InteractiveTheme::secondary else InteractiveTheme::muted
                                append(" ").append(defStyle("· default"))
                            }
                        }
                    }
                    val left = "$arrow$authDot $idStyled$tags"
                    val right = if (showMeta) {
                        if (selected) InteractiveTheme.secondary(indexed.metaPlain) else InteractiveTheme.muted(indexed.metaPlain)
                    } else {
                        ""
                    }
                    val row = if (right.isNotEmpty()) spreadLeftRight(left, right, width) else truncateToWidth(left, width)
                    val built = if (selected) {
                        InteractiveTheme.fillSurface(row, width, InteractiveTheme.current.bgSelected)
                    } else {
                        truncateToWidth(row, width)
                    }
                    if (selected) indexed.cachedSelectedRow = built else indexed.cachedNormalRow = built
                    built
                }
            }
            if (filtered.size > visibleCount) {
                out += truncateToWidth(InteractiveTheme.muted("  (${selectedIndex + 1}/${filtered.size})"), width)
            }
        }

        out += divider
        lastEffortStartRow = out.size
        lastRenderWidth = width
        val selectedModel = getSelectedItem()?.model
        val effectiveEffort = getEffectiveEffort()
        val effortLines = if (
            cachedEffortLines != null &&
            cachedEffortWidth == width &&
            cachedEffortModel === selectedModel &&
            cachedEffortLevel == effectiveEffort &&
            cachedEffortThemeVer == themeVer
        ) {
            cachedEffortLines!!
        } else {
            renderEffortSlider(width, selectedModel, effectiveEffort).also {
                cachedEffortWidth = width
                cachedEffortModel = selectedModel
                cachedEffortLevel = effectiveEffort
                cachedEffortThemeVer = themeVer
                cachedEffortLines = it
            }
        }
        out.addAll(effortLines)
        out += divider

        val hasQuery = queryBuf.isNotEmpty()
        val hintRow = if (cachedHintWidth == width && cachedHintThemeVer == themeVer && cachedHintHasQuery == hasQuery) {
            cachedHintLine
        } else {
            val hintText = S.modelSelectorHint(hasRefresh = onRefresh != null, hasQuery = hasQuery, width = width)
            InteractiveTheme.muted(truncateToWidth(hintText, width)).also {
                cachedHintWidth = width
                cachedHintThemeVer = themeVer
                cachedHintHasQuery = hasQuery
                cachedHintLine = it
            }
        }
        out += hintRow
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
                truncateToWidth(InteractiveTheme.muted(S.modelEffortNoneSelected), width),
                "",
            )
        }
        val levels = availableThinkingLevels(model)
        if (levels.size <= 1) {
            return if (model.reasoning && levels.size == 1 && levels[0] != ThinkingLevel.OFF) {
                listOf(
                    truncateToWidth(
                        InteractiveTheme.secondary(S.modelEffortLabel) + "  " +
                            InteractiveTheme.muted(S.modelEffortFixed(levels[0].name.lowercase())),
                        width,
                    ),
                    truncateToWidth(
                        InteractiveTheme.muted(S.modelEffortFixedHint),
                        width,
                    ),
                )
            } else {
                listOf(
                    truncateToWidth(
                        InteractiveTheme.muted(S.modelEffortLabel) + "  " + InteractiveTheme.muted(S.modelEffortUnsupported),
                        width,
                    ),
                    truncateToWidth(
                        InteractiveTheme.muted(S.modelEffortUnsupportedHint),
                        width,
                    ),
                )
            }
        }

        val activeIdx = levels.indexOf(effectiveLevel).coerceAtLeast(0)
        val activeColor = InteractiveTheme.effortColor(effectiveLevel)
        val leftArrow = if (activeIdx > 0) InteractiveTheme.accent("◂") else InteractiveTheme.muted("◂")
        val rightArrow = if (activeIdx < levels.lastIndex) InteractiveTheme.accent("▸") else InteractiveTheme.muted("▸")

        val fullLabels = levels.map(::effortFullLabel)
        val shortLabels = levels.map(::effortShortLabel)

        val effortTitle = S.modelEffortLabel
        val prefixPlain = "$effortTitle  ◂ "
        val prefixCols = visibleWidth(prefixPlain)
        val prefixStyled = InteractiveTheme.secondary(effortTitle) + "  $leftArrow "
        val suffixPlain = " ▸"
        val suffixStyled = " $rightArrow"

        val budgetHint = effortBudgetHint(effectiveLevel)
        val detailPlain = if (budgetHint.isNotEmpty()) "  $budgetHint" else ""
        val detailStyled = if (budgetHint.isNotEmpty()) "  " + InteractiveTheme.muted(budgetHint) else ""

        val availWithDetail = width - prefixCols - visibleWidth(suffixPlain) - visibleWidth(detailPlain)
        val availWithoutDetail = width - prefixCols - visibleWidth(suffixPlain)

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
            val line1 = InteractiveTheme.secondary(effortTitle) + " $leftArrow $compactDots $rightArrow"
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
        labelBuf.append(" ".repeat(prefixCols))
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

/**
 * Compact, keyboard-first confirmation dialog modal (`←`/`→`/`Tab` toggle, `Enter` confirm, `Y`/`N`/`Esc`).
 */
public class ConfirmModal(
    private val message: String,
    private val confirmLabel: String = S.confirm,
    private val cancelLabel: String = S.cancel,
    defaultConfirmed: Boolean = true,
    private val maxHeightProvider: (() -> Int)? = null,
    private val onResult: (Boolean) -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var selectedConfirm: Boolean = defaultConfirmed
    private var completed: Boolean = false
    private var lastButtonRow: Int = -1
    private var lastConfirmWidth: Int = 0
    private var lastCancelStart: Int = 0
    private var lastCancelEnd: Int = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxHeight: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun finish(value: Boolean) {
        if (completed) return
        completed = true
        onResult(value)
    }

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (event.kind == MouseEventKind.PRESS && event.button == 0 && localRow == lastButtonRow) {
            if (localCol in 0 until lastConfirmWidth) {
                selectedConfirm = true
                finish(true)
                return true
            }
            if (localCol in lastCancelStart until lastCancelEnd) {
                selectedConfirm = false
                finish(false)
                return true
            }
        }
        return event.kind == MouseEventKind.WHEEL_UP || event.kind == MouseEventKind.WHEEL_DOWN
    }

    override fun handleInput(data: String) {
        val parsed = parseKey(data)
        when (parsed) {
            "escape", "ctrl+c", "n", "shift+n" -> finish(false)
            "y", "shift+y" -> finish(true)
            "enter" -> finish(selectedConfirm)
            "left", "right", "tab", "shift+tab" -> {
                selectedConfirm = !selectedConfirm
                invalidate()
            }
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        val maxH = maxHeightProvider?.invoke()?.coerceAtLeast(5) ?: Int.MAX_VALUE
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == width &&
            cachedMaxHeight == maxH &&
            cachedThemeVersion == themeVer &&
            cachedRenderVersion == renderVersion
        ) {
            return existing
        }
        val safeW = width.coerceAtLeast(12)
        val out = ArrayList<String>(8)
        val wrapped = wrapTextWithAnsi(InteractiveTheme.primary(message), safeW)
        val maxMsgLines = (maxH - 4).coerceAtLeast(1)
        if (wrapped.size <= maxMsgLines) {
            for (line in wrapped) {
                out += truncateToWidth(line, safeW)
            }
        } else {
            val keep = (maxMsgLines - 1).coerceAtLeast(1)
            for (idx in 0 until keep) {
                out += truncateToWidth(wrapped[idx], safeW)
            }
            if (maxMsgLines > 1) {
                out += InteractiveTheme.muted(truncateToWidth(S.moreLines(wrapped.size - keep), safeW))
            }
        }
        out += ""
        val confirmPlain = " [ $confirmLabel ] "
        val cancelPlain = " [ $cancelLabel ] "
        val confirmBtn = if (selectedConfirm) {
            InteractiveTheme.selectedBg(InteractiveTheme.accentBold(confirmPlain))
        } else {
            InteractiveTheme.muted(confirmPlain)
        }
        val cancelBtn = if (!selectedConfirm) {
            InteractiveTheme.selectedBg(InteractiveTheme.accentBold(cancelPlain))
        } else {
            InteractiveTheme.muted(cancelPlain)
        }
        lastButtonRow = out.size
        lastConfirmWidth = visibleWidth(confirmPlain)
        lastCancelStart = lastConfirmWidth + 2
        lastCancelEnd = lastCancelStart + visibleWidth(cancelPlain)
        out += truncateToWidth("$confirmBtn  $cancelBtn", safeW)
        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        out += InteractiveTheme.muted(truncateToWidth(S.confirmModalHint, safeW))
        cachedWidth = width
        cachedMaxHeight = maxH
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
        return out
    }
}

/**
 * Single-line interactive text or masked secret input modal supporting grapheme backspace,
 * bracketed paste, `Ctrl+U` clear, `Enter` submit, and `Esc`/`Ctrl+C` cancel.
 */
public class TextInputModal(
    private val prompt: String,
    private val placeholder: String = "",
    initialValue: String = "",
    private val secret: Boolean = false,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onSubmit: (String) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val inputBuf: SingleLineTextBuffer = SingleLineTextBuffer(initialValue = initialValue, secret = secret)
    private var completed: Boolean = false
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null

    public fun getValue(): String = inputBuf.value

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean =
        event.kind == MouseEventKind.WHEEL_UP || event.kind == MouseEventKind.WHEEL_DOWN

    override fun handleInput(data: String) {
        if (completed) return
        val parsed = parseKey(data)
        when (parsed) {
            "escape", "ctrl+c" -> {
                completed = true
                onCancel()
            }
            "enter" -> {
                completed = true
                onSubmit(inputBuf.value)
            }
            else -> {
                if (inputBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    invalidate()
                }
            }
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        val existing = cachedLines
        if (existing != null && cachedWidth == width && cachedThemeVersion == themeVer && cachedRenderVersion == renderVersion) {
            return existing
        }
        val safeW = width.coerceAtLeast(12)
        val out = ArrayList<String>(8)
        for (line in wrapTextWithAnsi(InteractiveTheme.primary(prompt), safeW)) {
            out += truncateToWidth(line, safeW)
        }
        out += ""
        val ph = placeholder.ifEmpty { if (secret) S.textInputSecretPlaceholder else S.textInputDefaultPlaceholder }
        val displayVal = inputBuf.renderViewport(
            maxWidth = (safeW - 4).coerceAtLeast(4),
            placeholder = ph,
            valueStyle = InteractiveTheme::primary,
            placeholderStyle = InteractiveTheme::muted,
            mutedStyle = InteractiveTheme::muted,
        )
        val inputRow = InteractiveTheme.fillSurface(" " + InteractiveTheme.accent("› ") + displayVal, safeW, InteractiveTheme.current.bgSurface1)
        out += inputRow
        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        out += InteractiveTheme.muted(truncateToWidth(S.textInputModalHint, safeW))
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
        return out
    }
}

/**
 * True multi-line interactive modal editor (used by `ExtensionUiContext.editor()`), backed by
 * [Editor] so newlines, prefilled multi-line buffers, cursor navigation, word-wrapping, undo/kill-ring,
 * viewport scrolling, and multi-line bracketed paste are preserved faithfully.
 *
 * Keybindings:
 * - `Enter` / `Shift+Enter`: insert newline
 * - `Tab`: insert two spaces
 * - `Ctrl+S` / `Alt+Enter` / `Ctrl+Enter`: save and submit
 * - `Esc` / `Ctrl+C`: cancel
 */
public class MultilineEditorModal(
    private val prompt: String = "",
    initialValue: String = "",
    private val maxVisibleRowsProvider: () -> Int = { 12 },
    keybindings: KeybindingsManager = KeybindingsManager(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onSubmit: (String) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val editor = Editor(
        theme = modalEditorTheme(),
        keybindings = keybindings,
        scope = scope,
        placeholder = S.multilineEditorPlaceholder,
    ).apply {
        enterInsertsNewline = true
        collapseLargePastes = false
        focused = true
        maxVisibleRowsProvider = this@MultilineEditorModal.maxVisibleRowsProvider
        setText(initialValue)
    }

    private var completed: Boolean = false
    private var lastThemeVersion: Long = uiRenderVersion()

    private fun modalEditorTheme(): EditorTheme = EditorTheme(
        borderColor = InteractiveTheme::borderSubtle,
        selectList = InteractiveTheme.selectListTheme(),
        borderStyle = BorderStyle.NONE,
        surfaceBg = InteractiveTheme::surface1Bg,
        promptPrefix = "",
        placeholderStyle = InteractiveTheme::muted,
    )

    public fun getText(): String = editor.getExpandedText()
    public fun getLineCount(): Int = editor.getLineCount()
    public fun getCursorPosition(): Pair<Int, Int> = editor.getCursorPosition()

    override fun invalidate() {
        editor.invalidate()
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (completed) return false
        return when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                repeat(3) { editor.handleInput("\u001B[A") }
                true
            }
            MouseEventKind.WHEEL_DOWN -> {
                repeat(3) { editor.handleInput("\u001B[B") }
                true
            }
            else -> false
        }
    }

    override fun handleInput(data: String) {
        if (completed || isKeyRelease(data)) return
        if (extractBracketedPaste(data) != null) {
            editor.handleInput(data)
            return
        }
        val parsed = parseKey(data)
        when (parsed) {
            "escape", "ctrl+c" -> {
                completed = true
                onCancel()
            }
            "ctrl+s", "alt+enter", "ctrl+enter" -> {
                completed = true
                onSubmit(editor.getExpandedText())
            }
            "tab" -> {
                editor.handleInput(" ")
                editor.handleInput(" ")
            }
            else -> editor.handleInput(data)
        }
    }

    override fun render(width: Int): List<String> {
        if (width <= 0) return emptyList()
        val safeW = width
        val themeVer = uiRenderVersion()
        if (lastThemeVersion != themeVer) {
            editor.theme = modalEditorTheme()
            editor.placeholder = S.multilineEditorPlaceholder
            editor.invalidate()
            lastThemeVersion = themeVer
        }
        val out = ArrayList<String>(18)
        if (prompt.isNotBlank()) {
            for (line in wrapTextWithAnsi(InteractiveTheme.secondary(prompt), safeW)) {
                out += truncateToWidth(line, safeW)
            }
        }
        val edLines = editor.render(safeW)
        val bg1 = InteractiveTheme.current.bgSurface1
        for (idx in edLines.indices) {
            val ln = edLines[idx]
            // Editor top/bottom hairline borders stay on modal surface; body lines get subtle input surface1 tint
            out += if (idx == 0 || idx == edLines.lastIndex) {
                truncateToWidth(ln, safeW)
            } else {
                InteractiveTheme.fillSurface(ln, safeW, bg1)
            }
        }
        val (curLine, curCol) = editor.getCursorPosition()
        val lineCount = editor.getLineCount()
        val charCount = editor.getCharCount()
        val stats = InteractiveTheme.muted("Ln ${curLine + 1}, Col ${curCol + 1} · ${lineCount}L · ${charCount}c")
        val hint = InteractiveTheme.muted(S.multilineEditorHint)
        out += truncateToWidth(spreadLeftRight(hint, stats, safeW), safeW)
        return out
    }
}

/**
 * Live in-TUI OAuth (PKCE / Device Code) and API-key onboarding modal driven by [dev.pik.ai.auth.AuthInteraction].
 */
public class InteractiveLoginModal(
    private val providerId: String,
    private val providerName: String,
    private val spinnerGlyphProvider: () -> String,
    private val onCopyText: (String) -> Boolean,
    private val onCancel: () -> Unit,
    private val maxHeightProvider: (() -> Int)? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var statusMessage: String = "Initializing authentication for $providerName..."
    private var authUrl: String? = null
    private var authUrlInstructions: String? = null
    private var deviceUserCode: String? = null
    private var deviceVerificationUri: String? = null
    private val infoMessages = mutableListOf<String>()
    private val infoLinks = mutableListOf<Pair<String, String>>()
    private var activePrompt: AuthPrompt? = null
    private var promptDeferred: CompletableDeferred<String>? = null
    private var promptBuf: SingleLineTextBuffer = SingleLineTextBuffer()
    private var promptSelectIdx: Int = 0
    private var lastSelectStartRow: Int = -1
    private var lastSelectVisibleStart: Int = 0
    private var lastSelectVisibleCount: Int = 0
    private var copyFeedback: String? = null
    private var cancelled: Boolean = false

    public fun hasActivePrompt(): Boolean = activePrompt != null

    public fun onAuthEvent(event: AuthEvent) {
        copyFeedback = null
        when (event) {
            is AuthEvent.AuthUrl -> {
                authUrl = event.url
                authUrlInstructions = event.instructions
                statusMessage = "Waiting for browser authorization..."
            }
            is AuthEvent.DeviceCode -> {
                deviceUserCode = event.userCode
                deviceVerificationUri = event.verificationUri
                statusMessage = "Waiting for device authorization..."
            }
            is AuthEvent.Progress -> {
                statusMessage = event.message
            }
            is AuthEvent.Info -> {
                if (event.message.isNotBlank()) infoMessages += event.message
                for (link in event.links) infoLinks += link
            }
        }
    }

    public fun beginPrompt(prompt: AuthPrompt, deferred: CompletableDeferred<String>) {
        activePrompt = prompt
        promptDeferred = deferred
        // Only mask true secrets (API keys); keep ManualCode visible so pasted OAuth URLs/codes can be verified.
        promptBuf = SingleLineTextBuffer(secret = prompt is AuthPrompt.Secret)
        promptSelectIdx = 0
        copyFeedback = null
    }

    public fun cancelActivePrompt(reason: String = "Login cancelled") {
        val d = promptDeferred
        promptDeferred = null
        activePrompt = null
        promptBuf.clear()
        d?.cancel(kotlinx.coroutines.CancellationException(reason))
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (cancelled) return false
        val currentPrompt = activePrompt as? AuthPrompt.Select ?: return (
            event.kind == MouseEventKind.WHEEL_UP || event.kind == MouseEventKind.WHEEL_DOWN
            )
        val opts = currentPrompt.options
        if (opts.isEmpty()) return false
        return when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                promptSelectIdx = if (promptSelectIdx <= 0) opts.lastIndex else promptSelectIdx - 1
                true
            }
            MouseEventKind.WHEEL_DOWN -> {
                promptSelectIdx = if (promptSelectIdx >= opts.lastIndex) 0 else promptSelectIdx + 1
                true
            }
            MouseEventKind.PRESS -> {
                val relRow = localRow - lastSelectStartRow
                if (event.button == 0 && lastSelectStartRow >= 0 && relRow in 0 until lastSelectVisibleCount) {
                    val idx = lastSelectVisibleStart + relRow
                    if (idx in opts.indices) {
                        val wasSelected = idx == promptSelectIdx
                        promptSelectIdx = idx
                        if (wasSelected) {
                            val chosen = opts[idx]
                            val d = promptDeferred
                            promptDeferred = null
                            activePrompt = null
                            d?.complete(chosen.id)
                        }
                        return true
                    }
                }
                false
            }
            else -> false
        }
    }

    override fun handleInput(data: String) {
        if (cancelled) return
        val currentPrompt = activePrompt
        val parsed = parseKey(data)
        if (parsed == "ctrl+c" || parsed == "escape") {
            cancelled = true
            cancelActivePrompt()
            onCancel()
            return
        }

        if (currentPrompt != null) {
            when (currentPrompt) {
                is AuthPrompt.Select -> {
                    val opts = currentPrompt.options
                    when (parsed) {
                        "up", "k" -> if (opts.isNotEmpty()) {
                            promptSelectIdx = if (promptSelectIdx <= 0) opts.lastIndex else promptSelectIdx - 1
                        }
                        "down", "j" -> if (opts.isNotEmpty()) {
                            promptSelectIdx = if (promptSelectIdx >= opts.lastIndex) 0 else promptSelectIdx + 1
                        }
                        "enter" -> {
                            val chosen = opts.getOrNull(promptSelectIdx) ?: return
                            val d = promptDeferred
                            promptDeferred = null
                            activePrompt = null
                            d?.complete(chosen.id)
                        }
                    }
                }
                is AuthPrompt.Text, is AuthPrompt.Secret, is AuthPrompt.ManualCode -> {
                    if (parsed == "enter") {
                        val submitted = promptBuf.value
                        val d = promptDeferred
                        promptDeferred = null
                        activePrompt = null
                        promptBuf.clear()
                        d?.complete(submitted)
                    } else {
                        promptBuf.handleEditInput(data)
                    }
                }
            }
            return
        }

        // No active text prompt: allow single-key clipboard helpers while waiting on browser/device OAuth
        when (parsed) {
            "c", "shift+c" -> {
                val target = deviceUserCode ?: authUrl ?: deviceVerificationUri ?: return
                val copiedMsg = if (deviceUserCode != null) S.loginCopiedDeviceCode else S.loginCopiedUrl
                copyFeedback = if (onCopyText(target)) copiedMsg else S.loginClipboardUnavailable
            }
            "u", "shift+u" -> {
                val url = deviceVerificationUri ?: authUrl ?: return
                copyFeedback = if (onCopyText(url)) S.loginCopiedUrl else S.loginClipboardUnavailable
            }
        }
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(16)
        val maxH = maxHeightProvider?.invoke()?.coerceAtLeast(8) ?: Int.MAX_VALUE
        val out = ArrayList<String>(14)
        out += truncateToWidth(
            InteractiveTheme.secondary(S.loginProviderPrefix) + InteractiveTheme.accentBold(providerName) +
                InteractiveTheme.muted(" ($providerId)"),
            safeW,
        )

        val currentPrompt = activePrompt
        val reservedForPromptAndFooter = when (currentPrompt) {
            is AuthPrompt.Select -> 6
            null -> 4
            else -> 6
        }
        fun contextRoom(): Int = (maxH - reservedForPromptAndFooter - out.size).coerceAtLeast(0)

        val code = deviceUserCode
        val verifyUri = deviceVerificationUri
        if (code != null && verifyUri != null && contextRoom() >= 3) {
            out += ""
            out += InteractiveTheme.fillSurface(
                " " + InteractiveTheme.secondary(S.loginDeviceCodePrefix) + InteractiveTheme.accentBold(code),
                safeW,
                InteractiveTheme.current.bgSurface1,
            )
            val linkLine = S.loginOpenPrefix + AnsiColors.underline(InteractiveTheme.accent(AnsiColors.hyperlink(verifyUri, verifyUri)))
            val wrapped = wrapTextWithAnsi(linkLine, safeW)
            for (ln in wrapped.take(contextRoom().coerceAtLeast(1))) out += truncateToWidth(ln, safeW)
        }

        val url = authUrl
        if (url != null && contextRoom() >= 3) {
            out += ""
            out += truncateToWidth(InteractiveTheme.secondary(S.loginAuthorizeInBrowser), safeW)
            val wrappedUrl = wrapTextWithAnsi(InteractiveTheme.accent(AnsiColors.hyperlink(url, url)), safeW)
            val urlBudget = contextRoom().coerceAtLeast(1)
            for (ln in wrappedUrl.take(urlBudget)) {
                out += truncateToWidth(ln, safeW)
            }
            authUrlInstructions?.takeIf { it.isNotBlank() && contextRoom() > 0 }?.let { inst ->
                for (ln in wrapTextWithAnsi(InteractiveTheme.muted(inst), safeW).take(contextRoom())) {
                    out += truncateToWidth(ln, safeW)
                }
            }
        }

        if (infoMessages.isNotEmpty() && contextRoom() >= 2) {
            out += ""
            for (msg in infoMessages.takeLast(2)) {
                if (contextRoom() <= 0) break
                for (ln in wrapTextWithAnsi(InteractiveTheme.secondary(msg), safeW).take(contextRoom())) {
                    out += truncateToWidth(ln, safeW)
                }
            }
            for ((lbl, linkUrl) in infoLinks.takeLast(2)) {
                if (contextRoom() <= 0) break
                out += truncateToWidth(
                    "  " + InteractiveTheme.muted("$lbl: ") + InteractiveTheme.accent(AnsiColors.hyperlink(linkUrl, linkUrl)),
                    safeW,
                )
            }
        }

        if (currentPrompt != null) {
            out += ""
            val promptMsgLines = wrapTextWithAnsi(InteractiveTheme.primary(currentPrompt.message), safeW)
            val maxPromptMsg = (maxH - out.size - 4).coerceAtLeast(1)
            for (ln in promptMsgLines.take(maxPromptMsg)) {
                out += truncateToWidth(ln, safeW)
            }
            when (currentPrompt) {
                is AuthPrompt.Select -> {
                    val opts = currentPrompt.options
                    val rawAvail = (maxH - out.size - 2).coerceAtLeast(1)
                    val needsIndicator = opts.size > rawAvail
                    val availOptRows = if (needsIndicator) (rawAvail - 1).coerceAtLeast(1) else rawAvail
                    val visibleCount = minOf(opts.size, availOptRows)
                    val safeSel = if (opts.isEmpty()) 0 else promptSelectIdx.coerceIn(0, opts.lastIndex)
                    val start = if (opts.size <= visibleCount) 0 else (safeSel - visibleCount / 2).coerceIn(0, opts.size - visibleCount)
                    val end = (start + visibleCount).coerceAtMost(opts.size)
                    lastSelectStartRow = out.size
                    lastSelectVisibleStart = start
                    lastSelectVisibleCount = (end - start).coerceAtLeast(0)
                    for (idx in start until end) {
                        val opt = opts[idx]
                        val selected = idx == safeSel
                        val arrow = if (selected) InteractiveTheme.accentBold("› ") else "  "
                        val labelStyled = if (selected) AnsiColors.bold(InteractiveTheme.primary(opt.label)) else InteractiveTheme.primary(opt.label)
                        val desc = opt.description?.takeIf { it.isNotBlank() }?.let {
                            if (selected) InteractiveTheme.secondary(" · $it") else InteractiveTheme.muted(" · $it")
                        }.orEmpty()
                        val row = "$arrow$labelStyled$desc"
                        out += if (selected) {
                            InteractiveTheme.fillSurface(row, safeW, InteractiveTheme.current.bgSelected)
                        } else {
                            truncateToWidth(row, safeW)
                        }
                    }
                    if (opts.size > visibleCount) {
                        out += InteractiveTheme.muted("  (${safeSel + 1}/${opts.size})")
                    }
                }
                is AuthPrompt.Secret -> {
                    lastSelectStartRow = -1
                    lastSelectVisibleStart = 0
                    lastSelectVisibleCount = 0
                    val display = promptBuf.renderViewport(
                        maxWidth = (safeW - 4).coerceAtLeast(4),
                        placeholder = currentPrompt.placeholder ?: S.loginApiKeyPlaceholder,
                        valueStyle = InteractiveTheme::primary,
                        placeholderStyle = InteractiveTheme::muted,
                        mutedStyle = InteractiveTheme::muted,
                    )
                    out += InteractiveTheme.fillSurface(" " + InteractiveTheme.accent("› ") + display, safeW, InteractiveTheme.current.bgSurface1)
                }
                is AuthPrompt.Text, is AuthPrompt.ManualCode -> {
                    lastSelectStartRow = -1
                    lastSelectVisibleStart = 0
                    lastSelectVisibleCount = 0
                    val ph = when (currentPrompt) {
                        is AuthPrompt.Text -> currentPrompt.placeholder
                        is AuthPrompt.ManualCode -> currentPrompt.placeholder
                    } ?: S.loginTypeValuePlaceholder
                    val display = promptBuf.renderViewport(
                        maxWidth = (safeW - 4).coerceAtLeast(4),
                        placeholder = ph,
                        valueStyle = InteractiveTheme::primary,
                        placeholderStyle = InteractiveTheme::muted,
                        mutedStyle = InteractiveTheme::muted,
                    )
                    out += InteractiveTheme.fillSurface(" " + InteractiveTheme.accent("› ") + display, safeW, InteractiveTheme.current.bgSurface1)
                }
            }
        } else {
            lastSelectStartRow = -1
            lastSelectVisibleStart = 0
            lastSelectVisibleCount = 0
            out += ""
            val statusRow = InteractiveTheme.accent(spinnerGlyphProvider()) + " " + InteractiveTheme.primary(statusMessage)
            val feedbackRight = copyFeedback?.let { InteractiveTheme.success(it) }.orEmpty()
            out += if (feedbackRight.isNotEmpty()) {
                spreadLeftRight(statusRow, feedbackRight, safeW)
            } else {
                truncateToWidth(statusRow, safeW)
            }
        }

        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        val hint = when {
            currentPrompt is AuthPrompt.Select -> S.loginHintSelect
            currentPrompt != null -> S.loginHintInput
            deviceUserCode != null -> S.loginHintDeviceCode
            authUrl != null -> S.loginHintAuthUrl
            else -> S.loginHintCancelOnly
        }
        out += InteractiveTheme.muted(truncateToWidth(hint, safeW))
        return out
    }
}

public enum class CapabilitiesTab {
    OVERVIEW,
    SKILLS,
    MCP,
    PROMPTS_CONTEXT,
}

public enum class CapabilityTone {
    MUTED,
    PRIMARY,
    ACCENT,
    SUCCESS,
    WARNING,
    ERROR,
}

public sealed interface CapabilityRowAction {
    public data class CopyPath(val path: String) : CapabilityRowAction
    public data class EditMcpConfig(val path: String) : CapabilityRowAction
    public data class InsertSkill(val name: String) : CapabilityRowAction
    public data class ReconnectMcp(val serverName: String) : CapabilityRowAction
    public data class InsertPrompt(val name: String) : CapabilityRowAction
}

public data class CapabilityRow(
    val primary: String,
    val secondary: String = "",
    val badge: String = "",
    val badgeTone: CapabilityTone = CapabilityTone.MUTED,
    val copyPath: String? = null,
    val action: CapabilityRowAction? = null,
    val actionHint: String = "",
    val isHeader: Boolean = false,
    val isNotice: Boolean = false,
)

public data class CapabilitiesSheetData(
    val skillsCount: Int,
    val mcpConnected: Int,
    val mcpTotal: Int,
    val promptsCount: Int,
    val contextCount: Int,
    val globalMcpPath: String,
    val overviewRows: List<CapabilityRow>,
    val skillsRows: List<CapabilityRow>,
    val mcpRows: List<CapabilityRow>,
    val promptsContextRows: List<CapabilityRow>,
    val statusBanner: String? = null,
    val statusBannerIsError: Boolean = false,
)

/**
 * Unified Capabilities & Directories modal sheet (Version 1 "Invisible Plumbing"):
 * consolidates Skills, MCP, Prompt Templates, and Context Files with their effective global/project
 * paths, trust status, one-key `$EDITOR` editing for `mcp.json` (`E`), hot reload (`R`), and path copy (`C`).
 */
public class CapabilitiesModal(
    initialTab: CapabilitiesTab = CapabilitiesTab.OVERVIEW,
    private val dataProvider: () -> CapabilitiesSheetData,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val maxVisibleRowsProvider: () -> Int = { 12 },
    private val onAction: (CapabilityRowAction) -> Unit,
    private val onEditGlobalMcp: () -> Unit,
    private val onReload: () -> Unit,
    private val onCopyPath: (String) -> Unit,
    private val onClose: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    public var activeTab: CapabilitiesTab = initialTab
        private set

    private var data: CapabilitiesSheetData = dataProvider()
    private var selectedIndex: Int = firstSelectableIndex(rowsForTab(activeTab))
    private var scrollOffset: Int = 0
    private var transientBanner: String? = null
    private var transientBannerIsError: Boolean = false
    private var tabHitRanges: List<Pair<CapabilitiesTab, IntRange>> = emptyList()
    private var listStartLocalRow: Int = 2
    private var lastVisibleStart: Int = 0
    private var lastVisibleCount: Int = 0
    private var renderVersion: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedMaxVisible: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedRenderVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun rowsForTab(tab: CapabilitiesTab): List<CapabilityRow> = when (tab) {
        CapabilitiesTab.OVERVIEW -> data.overviewRows
        CapabilitiesTab.SKILLS -> data.skillsRows
        CapabilitiesTab.MCP -> data.mcpRows
        CapabilitiesTab.PROMPTS_CONTEXT -> data.promptsContextRows
    }

    private fun isSelectable(row: CapabilityRow): Boolean = !row.isHeader && !row.isNotice && (row.action != null || row.copyPath != null)

    private fun firstSelectableIndex(rows: List<CapabilityRow>): Int =
        rows.indexOfFirst(::isSelectable)

    private fun clampSelectionAndScroll(rows: List<CapabilityRow>, maxVis: Int) {
        if (rows.isEmpty()) {
            selectedIndex = -1
            scrollOffset = 0
            return
        }
        if (selectedIndex !in rows.indices || !isSelectable(rows[selectedIndex])) {
            selectedIndex = firstSelectableIndex(rows)
        }
        if (selectedIndex < 0) {
            scrollOffset = scrollOffset.coerceIn(0, (rows.size - maxVis).coerceAtLeast(0))
            return
        }
        if (selectedIndex < scrollOffset) {
            scrollOffset = if (selectedIndex > 0 && rows[selectedIndex - 1].isHeader) selectedIndex - 1 else selectedIndex
        } else if (selectedIndex >= scrollOffset + maxVis) {
            scrollOffset = (selectedIndex - maxVis + 1).coerceAtLeast(0)
        }
        scrollOffset = scrollOffset.coerceIn(0, (rows.size - maxVis).coerceAtLeast(0))
    }

    public fun refresh(banner: String? = null, isError: Boolean = false) {
        data = dataProvider()
        if (banner != null) {
            transientBanner = banner
            transientBannerIsError = isError
        }
        clampSelectionAndScroll(rowsForTab(activeTab), effectiveMaxVisible())
        invalidate()
    }

    public fun setStatusBanner(banner: String?, isError: Boolean = false) {
        transientBanner = banner
        transientBannerIsError = isError
        invalidate()
    }

    public fun switchTab(tab: CapabilitiesTab) {
        if (activeTab == tab) return
        activeTab = tab
        val rows = rowsForTab(tab)
        selectedIndex = firstSelectableIndex(rows)
        scrollOffset = 0
        clampSelectionAndScroll(rows, effectiveMaxVisible())
        invalidate()
    }

    private fun effectiveMaxVisible(): Int = maxVisibleRowsProvider().coerceAtLeast(4)

    override fun invalidate() {
        renderVersion++
        cachedLines = null
    }

    private fun moveSelection(delta: Int) {
        val rows = rowsForTab(activeTab)
        if (rows.isEmpty()) return
        val maxVis = effectiveMaxVisible()
        val selectables = rows.indices.filter { isSelectable(rows[it]) }
        if (selectables.isEmpty()) {
            scrollOffset = (scrollOffset + delta).coerceIn(0, (rows.size - maxVis).coerceAtLeast(0))
            invalidate()
            return
        }
        val curPos = selectables.indexOf(selectedIndex)
        val nextPos = when {
            curPos < 0 -> if (delta >= 0) 0 else selectables.lastIndex
            else -> (curPos + delta).coerceIn(0, selectables.lastIndex)
        }
        selectedIndex = selectables[nextPos]
        clampSelectionAndScroll(rows, maxVis)
        invalidate()
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        val rows = rowsForTab(activeTab)
        val maxVis = effectiveMaxVisible()
        return when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                if (scrollOffset > 0) {
                    scrollOffset = (scrollOffset - 2).coerceAtLeast(0)
                    invalidate()
                }
                true
            }
            MouseEventKind.WHEEL_DOWN -> {
                val maxScroll = (rows.size - maxVis).coerceAtLeast(0)
                if (scrollOffset < maxScroll) {
                    scrollOffset = (scrollOffset + 2).coerceAtMost(maxScroll)
                    invalidate()
                }
                true
            }
            MouseEventKind.PRESS -> {
                if (event.button != 0) return false
                if (localRow == 0) {
                    val hit = tabHitRanges.firstOrNull { (_, range) -> localCol in range }
                    if (hit != null) {
                        switchTab(hit.first)
                        return true
                    }
                    return false
                }
                val rel = localRow - listStartLocalRow
                if (rel in 0 until lastVisibleCount) {
                    val idx = lastVisibleStart + rel
                    if (idx in rows.indices && isSelectable(rows[idx])) {
                        val alreadySelected = selectedIndex == idx
                        selectedIndex = idx
                        invalidate()
                        if (alreadySelected) {
                            rows[idx].action?.let(onAction)
                        }
                        return true
                    }
                }
                false
            }
            else -> false
        }
    }

    override fun handleInput(data: String) {
        if (isKeyRelease(data)) return
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        if (parsed == "ctrl+c" || parsed == "escape" || "tui.select.cancel" in actions) {
            onClose()
            return
        }
        when (parsed) {
            "tab", "right" -> {
                val tabs = CapabilitiesTab.entries
                switchTab(tabs[(activeTab.ordinal + 1) % tabs.size])
                return
            }
            "shift+tab", "left" -> {
                val tabs = CapabilitiesTab.entries
                switchTab(tabs[(activeTab.ordinal - 1 + tabs.size) % tabs.size])
                return
            }
            "1" -> { switchTab(CapabilitiesTab.OVERVIEW); return }
            "2" -> { switchTab(CapabilitiesTab.SKILLS); return }
            "3" -> { switchTab(CapabilitiesTab.MCP); return }
            "4" -> { switchTab(CapabilitiesTab.PROMPTS_CONTEXT); return }
            "e", "shift+e", "E" -> { onEditGlobalMcp(); return }
            "r", "shift+r", "R" -> { onReload(); return }
            "c", "shift+c", "C" -> {
                val rows = rowsForTab(activeTab)
                val path = rows.getOrNull(selectedIndex)?.copyPath ?: this.data.globalMcpPath
                onCopyPath(path)
                return
            }
            "up", "k" -> { moveSelection(-1); return }
            "down", "j" -> { moveSelection(1); return }
            "pageup", "pageUp" -> { moveSelection(-effectiveMaxVisible().coerceAtLeast(3)); return }
            "pagedown", "pageDown" -> { moveSelection(effectiveMaxVisible().coerceAtLeast(3)); return }
            "enter" -> {
                val row = rowsForTab(activeTab).getOrNull(selectedIndex)
                row?.action?.let(onAction)
                return
            }
        }
        if ("tui.select.up" in actions) {
            moveSelection(-1)
        } else if ("tui.select.down" in actions) {
            moveSelection(1)
        } else if ("tui.select.pageUp" in actions) {
            moveSelection(-effectiveMaxVisible().coerceAtLeast(3))
        } else if ("tui.select.pageDown" in actions) {
            moveSelection(effectiveMaxVisible().coerceAtLeast(3))
        } else if ("tui.select.confirm" in actions) {
            rowsForTab(activeTab).getOrNull(selectedIndex)?.action?.let(onAction)
        }
    }

    private fun styleTone(tone: CapabilityTone, text: String): String = when (tone) {
        CapabilityTone.MUTED -> InteractiveTheme.muted(text)
        CapabilityTone.PRIMARY -> InteractiveTheme.primary(text)
        CapabilityTone.ACCENT -> InteractiveTheme.accent(text)
        CapabilityTone.SUCCESS -> InteractiveTheme.success(text)
        CapabilityTone.WARNING -> InteractiveTheme.warning(text)
        CapabilityTone.ERROR -> InteractiveTheme.error(text)
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(24)
        val themeVer = uiRenderVersion()
        val maxVis = effectiveMaxVisible()
        val existing = cachedLines
        if (
            existing != null &&
            cachedWidth == safeW &&
            cachedMaxVisible == maxVis &&
            cachedThemeVersion == themeVer &&
            cachedRenderVersion == renderVersion
        ) {
            return existing
        }

        val s = S
        val rows = rowsForTab(activeTab)
        clampSelectionAndScroll(rows, maxVis)

        // Row 0: Tab bar with counts & recorded click ranges
        val mcpCountLabel = if (data.mcpTotal > 0) "${data.mcpConnected}/${data.mcpTotal}" else "0"
        val tabDefs = listOf(
            CapabilitiesTab.OVERVIEW to s.capabilitiesTabOverview,
            CapabilitiesTab.SKILLS to "${s.capabilitiesTabSkills} (${data.skillsCount})",
            CapabilitiesTab.MCP to "${s.capabilitiesTabMcp} ($mcpCountLabel)",
            CapabilitiesTab.PROMPTS_CONTEXT to "${s.capabilitiesTabPromptsContext} (${data.promptsCount + data.contextCount})",
        )
        val hitRanges = ArrayList<Pair<CapabilitiesTab, IntRange>>(tabDefs.size)
        val tabBarSb = StringBuilder()
        var colCursor = 1
        tabBarSb.append(' ')
        for ((idx, pair) in tabDefs.withIndex()) {
            val (tab, label) = pair
            val plain = if (tab == activeTab) " $label " else " $label "
            val w = visibleWidth(plain)
            if (colCursor + w > safeW) break
            hitRanges += tab to (colCursor until (colCursor + w))
            val styled = if (tab == activeTab) {
                InteractiveTheme.selectedBg(AnsiColors.bold(InteractiveTheme.accent(plain)))
            } else {
                InteractiveTheme.muted(plain)
            }
            tabBarSb.append(styled)
            colCursor += w
            if (idx < tabDefs.lastIndex && colCursor + 1 < safeW) {
                tabBarSb.append(' ')
                colCursor++
            }
        }
        tabHitRanges = hitRanges

        val divider = InteractiveTheme.borderSubtle("─".repeat(safeW))
        val out = ArrayList<String>(maxVis + 6)
        out += truncateToWidth(tabBarSb.toString(), safeW)
        out += divider

        val bannerText = transientBanner ?: data.statusBanner
        val bannerIsErr = if (transientBanner != null) transientBannerIsError else data.statusBannerIsError
        if (!bannerText.isNullOrBlank()) {
            val styledBanner = if (bannerIsErr) InteractiveTheme.warning("  $bannerText") else InteractiveTheme.accent("  $bannerText")
            out += truncateToWidth(styledBanner, safeW)
        }
        listStartLocalRow = out.size

        val visibleCount = minOf(maxVis, rows.size - scrollOffset).coerceAtLeast(0)
        lastVisibleStart = scrollOffset
        lastVisibleCount = visibleCount

        val selBg = InteractiveTheme.current.bgSelected
        for (i in 0 until visibleCount) {
            val idx = scrollOffset + i
            val row = rows[idx]
            val line = when {
                row.isHeader -> {
                    val hdr = "  " + AnsiColors.bold(InteractiveTheme.muted(row.primary))
                    val right = if (row.secondary.isNotEmpty()) InteractiveTheme.muted(row.secondary) + "  " else ""
                    if (right.isNotEmpty()) spreadLeftRight(hdr, right, safeW) else truncateToWidth(hdr, safeW)
                }
                row.isNotice -> {
                    val styled = styleTone(row.badgeTone, "  ${row.primary}")
                    truncateToWidth(styled, safeW)
                }
                else -> {
                    val isSel = idx == selectedIndex
                    val prefix = if (isSel) " " + InteractiveTheme.accent("▸") + " " else "   "
                    val badgePart = if (row.badge.isNotEmpty()) styleTone(row.badgeTone, row.badge) + " " else ""
                    val rightParts = buildString {
                        if (row.secondary.isNotEmpty()) append(InteractiveTheme.muted(row.secondary))
                        if (isSel && row.actionHint.isNotEmpty()) {
                            if (isNotEmpty()) append(InteractiveTheme.muted(" · "))
                            append(InteractiveTheme.accent("[${row.actionHint}]"))
                        }
                    }
                    val rightStyled = if (rightParts.isNotEmpty()) "$rightParts  " else ""
                    val primaryBudget = (safeW - visibleWidth(prefix) - visibleWidth(badgePart) - visibleWidth(rightStyled) - 2).coerceAtLeast(8)
                    val fittedPrimary = if (row.copyPath != null && ('/' in row.primary || '\\' in row.primary)) {
                        truncatePathTail(row.primary, primaryBudget)
                    } else {
                        truncateToWidth(row.primary, primaryBudget)
                    }
                    val left = prefix + badgePart + if (isSel) AnsiColors.bold(InteractiveTheme.primary(fittedPrimary)) else InteractiveTheme.primary(fittedPrimary)
                    val combined = if (rightStyled.isNotEmpty()) spreadLeftRight(left, rightStyled, safeW) else truncateToWidth(left, safeW)
                    if (isSel && selBg.isNotEmpty()) {
                        InteractiveTheme.fillSurface(combined, safeW, selBg)
                    } else {
                        truncateToWidth(combined, safeW)
                    }
                }
            }
            out += truncateToWidth(line, safeW)
        }

        // Scroll indicator when content overflows viewport
        if (rows.size > maxVis) {
            val above = scrollOffset
            val below = (rows.size - scrollOffset - visibleCount).coerceAtLeast(0)
            val scrollMeta = buildString {
                if (above > 0) append("↑ $above")
                if (above > 0 && below > 0) append(" · ")
                if (below > 0) append("↓ $below")
            }
            if (scrollMeta.isNotEmpty()) {
                out += spreadLeftRight("", InteractiveTheme.muted("$scrollMeta  "), safeW)
            }
        }

        out += divider
        val hintText = if (visibleWidth(s.capabilitiesHintWide) <= safeW - 2) s.capabilitiesHintWide else s.capabilitiesHintCompact
        out += InteractiveTheme.muted(" " + truncateToWidth(hintText, (safeW - 1).coerceAtLeast(1)))

        cachedWidth = safeW
        cachedMaxVisible = maxVis
        cachedThemeVersion = themeVer
        cachedRenderVersion = renderVersion
        cachedLines = out
        return out
    }
}
