package dev.pik.coding.modes.interactive.loop

import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.i18n.S
import dev.pik.coding.loop.AstPath
import dev.pik.coding.loop.BranchSelector
import dev.pik.coding.loop.FlatAstRow
import dev.pik.coding.loop.LoopAiDraftPhase
import dev.pik.coding.loop.LoopAiDraftProgress
import dev.pik.coding.loop.LoopLegacyMigration
import dev.pik.coding.loop.LoopNode
import dev.pik.coding.loop.LoopPlan
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopStudioDraft
import dev.pik.coding.loop.LoopStudioHistory
import dev.pik.coding.loop.LoopValidationIssue
import dev.pik.coding.loop.LoopValidationResult
import dev.pik.coding.loop.RoleEntry
import dev.pik.coding.loop.RoleSource
import dev.pik.coding.loop.RoleSpec
import dev.pik.coding.loop.StopCondition
import dev.pik.coding.loop.TriggerPolicy
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.uiRenderVersion
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.tui.components.BRAILLE_SPINNER_FRAMES
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

public enum class StudioFocus {
    AI_DRAFT,
    ROLES,
    STEPS,
    GOAL,
}

public enum class StudioNarrowTab {
    ROLES,
    STEPS,
    GOAL_RUN,
}

/**
 * Direction A: Role-First Split-Pane Loop Studio with top `✦ 一句话起草` Hero Strip.
 *
 * Layout:
 * - Wide (`innerWidth >= 88`):
 *   - Top: `✦ 一句话起草 [Alt+G]` prompt strip (live streaming spinner + char counter + `[Esc 取消]`)
 *   - Middle split: Left `1. ROLES` (mapped Blueprint roles pinned to top with `AI` badges + live Role Quick-Inspector)
 *     | Right `2. STEPS` (full recursive AST: `Step`, `Sequence`, nested `Repeat`, `Parallel`, `Branch`, with auto-sync to Left Role)
 *   - Bottom: Goal bar + live [LoopPlanValidator] gate + global shortcut bar
 * - Narrow (`innerWidth < 88`, e.g. `80x24`):
 *   - Automatic 3-tab fallback `[1 Roles] [2 Steps] [3 Goal&Run]` + `Alt+G` AI drafting prompt dialog
 */
public class LoopStudioModal(
    initialDraft: LoopStudioDraft,
    private val cwd: String,
    private val projectTrusted: Boolean,
    private val fs: FileSystem = defaultFileSystem(),
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val viewportHeightProvider: () -> Int = { 28 },
    private val onRequestAiDraft: (prompt: String, currentDraft: LoopStudioDraft) -> Unit = { _, _ -> },
    private val onCancelAiDraft: () -> Unit = {},
    private val onExpandAiDraftPrompt: ((current: String, apply: (String) -> Unit) -> Unit)? = null,
    private val onCreateRole: (onDone: (RoleEntry) -> Unit) -> Unit = {},
    private val onEditRole: (entry: RoleEntry, onDone: (RoleEntry) -> Unit) -> Unit = { _, _ -> },
    private val onDeleteRole: (entry: RoleEntry, onDone: (Boolean) -> Unit) -> Unit = { _, _ -> },
    private val onBatchSaveAiRoles: (aiRoles: List<RoleEntry>, onDone: (RoleSource, Map<String, String>) -> Unit) -> Unit = { _, _ -> },
    private val onEditNode: (node: LoopNode, roles: List<RoleEntry>, onDone: (LoopNode) -> Unit) -> Unit = { _, _, _ -> },
    private val onOpenTemplatePicker: (onLoaded: (LoopStudioDraft) -> Unit) -> Unit = {},
    private val onOpenNarrowAiDraftInput: ((initialPrompt: String, onSubmit: (String) -> Unit) -> Unit)? = null,
    private val onSavePlan: (draft: LoopStudioDraft, onSaved: (String) -> Unit) -> Unit = { _, _ -> },
    private val onQuickSaveInPlace: ((draft: LoopStudioDraft, onSaved: (String) -> Unit) -> Boolean)? = null,
    private val onRenamePlan: ((currentName: String, onRenamed: (String) -> Unit) -> Unit)? = null,
    private val onQuickEditRolePrompt: ((entry: RoleEntry, onDone: (String) -> Unit) -> Unit)? = null,
    private val onQuickEditStepPrompt: ((step: LoopNode.Step, onDone: (String) -> Unit) -> Unit)? = null,
    private val onPreviewStepDryRun: ((step: LoopNode.Step, role: RoleSpec, plan: LoopPlan) -> Unit)? = null,
    private val onLaunch: (plan: LoopPlan) -> Unit = {},
    private val onClose: () -> Unit = {},
    initialStatusBanner: String? = null,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var draft: LoopStudioDraft = initialDraft
    private val history = LoopStudioHistory(maxEntries = 40)

    private var focus: StudioFocus = StudioFocus.AI_DRAFT
    private var narrowTab: StudioNarrowTab = StudioNarrowTab.STEPS

    private val aiDraftBuf = SingleLineTextBuffer(initialDraft.lastAiDraftPrompt.orEmpty())
    private val roleFilterBuf = SingleLineTextBuffer()
    private var roleFilterEditing: Boolean = false
    private val goalBuf = SingleLineTextBuffer(initialDraft.goal)

    private var selectedRoleId: String? = null
    private var selectedAstPath: AstPath = AstPath.ROOT
    private var roleScrollOffset: Int = 0
    private var astScrollOffset: Int = 0

    // Live AI drafting status (driven asynchronously by InteractiveMode)
    private var aiDrafting: Boolean = false
    private var aiProgress: LoopAiDraftProgress? = null
    private var aiSpinnerTick: Int = 0

    private var statusBanner: String? = initialStatusBanner
    private var statusBannerIsError: Boolean = false
    private var escCloseArmed: Boolean = false

    private var cachedValidation: LoopValidationResult = initialDraft.validate(cwd, projectTrusted, fs)
    private var cachedFlatRows: List<FlatAstRow> = initialDraft.flattenAst(cachedValidation)
    private var cachedAstIndexByPath: Map<AstPath, Int> = buildAstIndexMap(cachedFlatRows)
    private var cachedFirstIssueByNodePath: Map<String, LoopValidationIssue> = buildFirstIssueMap(cachedValidation)

    // Derived Role-list cache keyed by (draftRef, filterQuery)
    private var cachedRolesDraftRef: LoopStudioDraft? = null
    private var cachedRolesFilterQuery: String = "\u0000"
    private var cachedVisibleRoles: List<RoleEntry> = emptyList()
    private var cachedVisibleRoleIndexById: Map<String, Int> = emptyMap()
    private var cachedRoleDisplayEntries: List<RoleEntry?> = emptyList()
    private var cachedRoleDisplayIndexById: Map<String, Int> = emptyMap()

    // Per-item Role row, selected-row, inspector & static chrome caches (zero listOf boxing)
    private var cachedRoleLinesDraftRef: LoopStudioDraft? = null
    private var cachedRoleLinesFilter: String = "\u0000"
    private var cachedRoleLinesWidth: Int = -1
    private var cachedRoleLinesThemeVer: Long = -1L
    private var cachedRoleLinesLocale: PikLocale? = null
    private var cachedRoleLinesPad: Boolean = false
    private var cachedUnselectedRoleLines: Array<String?> = emptyArray()
    private var cachedSelectedRoleLinesFocused: Array<String?> = emptyArray()
    private var cachedSelectedRoleLinesUnfocused: Array<String?> = emptyArray()
    private var cachedRoleInspectorById: HashMap<String, Array<String>> = HashMap()
    private var cachedRoleHeaderFocused: String? = null
    private var cachedRoleHeaderUnfocused: String? = null
    private var cachedRoleFilterIdleLine: String? = null
    private var cachedRoleFooterLine: String? = null
    private var cachedRoleEmptyRow: String = ""

    // Per-item AST row, selected-row, inspector & static chrome caches (zero listOf boxing)
    private var cachedAstLinesDraftRef: LoopStudioDraft? = null
    private var cachedAstLinesWidth: Int = -1
    private var cachedAstLinesThemeVer: Long = -1L
    private var cachedAstLinesLocale: PikLocale? = null
    private var cachedAstLinesPad: Boolean = false
    private var cachedUnselectedAstLines: Array<String?> = emptyArray()
    private var cachedSelectedAstLinesFocused: Array<String?> = emptyArray()
    private var cachedSelectedAstLinesUnfocused: Array<String?> = emptyArray()
    private var cachedAstInspectorByIdx: Array<Array<String>?> = emptyArray()
    private var cachedAstHeaderFocused: String? = null
    private var cachedAstHeaderUnfocused: String? = null
    private var cachedAstFooterLine: String? = null
    private var cachedAstEmptyRow: String = ""

    // Primitive-keyed pane caches (zero listOf allocations)
    private var cachedLeftDraftRef: LoopStudioDraft? = null
    private var cachedLeftFilter: String = "\u0000"
    private var cachedLeftRoleId: String? = null
    private var cachedLeftFocused: Boolean = false
    private var cachedLeftWidth: Int = -1
    private var cachedLeftRows: Int = -1
    private var cachedLeftIncludeFooter: Boolean = false
    private var cachedLeftThemeVer: Long = -1L
    private var cachedLeftLocale: PikLocale? = null
    private var cachedLeftLines: List<String>? = null

    private var cachedRightDraftRef: LoopStudioDraft? = null
    private var cachedRightAstPath: AstPath? = null
    private var cachedRightFocused: Boolean = false
    private var cachedRightWidth: Int = -1
    private var cachedRightRows: Int = -1
    private var cachedRightIncludeFooter: Boolean = false
    private var cachedRightThemeVer: Long = -1L
    private var cachedRightLocale: PikLocale? = null
    private var cachedRightLines: List<String>? = null

    // Dirty-row compositor cache (reuses unchanged left+sep+right strings across cursor moves)
    private var prevComposeWidth: Int = -1
    private var prevComposeThemeVer: Long = -1L
    private var prevComposeRows: Int = -1
    private var prevComposeLeft: Array<String?> = emptyArray()
    private var prevComposeRight: Array<String?> = emptyArray()
    private var prevComposeJoined: Array<String?> = emptyArray()

    // Static chrome line caches (hero, rules, goal, validation gate, footer)
    private var cachedWideRuleWidth: Int = -1
    private var cachedWideRuleThemeVer: Long = -1L
    private var cachedWideRuleLine: String = ""
    private var cachedLeftRuleWidth: Int = -1
    private var cachedLeftRuleThemeVer: Long = -1L
    private var cachedLeftRuleLine: String = ""
    private var cachedRightRuleWidth: Int = -1
    private var cachedRightRuleThemeVer: Long = -1L
    private var cachedRightRuleLine: String = ""
    private var cachedSepThemeVer: Long = -1L
    private var cachedSepStr: String = ""
    private var cachedEmptyLeftWidth: Int = -1
    private var cachedEmptyLeftStr: String = ""
    private var cachedEmptyRightWidth: Int = -1
    private var cachedEmptyRightStr: String = ""

    private var cachedBottomDraftRef: LoopStudioDraft? = null
    private var cachedBottomWidth: Int = -1
    private var cachedBottomThemeVer: Long = -1L
    private var cachedBottomLocale: PikLocale? = null
    private var cachedBottomGoal: String = "\u0000"
    private var cachedBottomValidation: LoopValidationResult? = null
    private var cachedStaticBottomLines: List<String>? = null

    private var cachedHeroWidth: Int = -1
    private var cachedHeroThemeVer: Long = -1L
    private var cachedHeroLocale: PikLocale? = null
    private var cachedHeroPrompt: String = "\u0000"
    private var cachedHeroLines: List<String>? = null

    private var lastRenderWidth: Int = 112
    private var lastWasNarrow: Boolean = false

    private fun buildAstIndexMap(rows: List<FlatAstRow>): Map<AstPath, Int> {
        val map = HashMap<AstPath, Int>(rows.size * 2)
        for (i in rows.indices) {
            map[rows[i].path] = i
        }
        return map
    }

    private fun buildFirstIssueMap(validation: LoopValidationResult): Map<String, LoopValidationIssue> {
        if (validation.issues.isEmpty()) return emptyMap()
        val map = HashMap<String, LoopValidationIssue>(validation.issues.size * 2)
        for (issue in validation.issues) {
            val nodePath = extractValidatorPrefix(issue.path)
            if (nodePath !in map || (issue.severity == dev.pik.coding.loop.ValidationSeverity.ERROR && map[nodePath]?.severity != dev.pik.coding.loop.ValidationSeverity.ERROR)) {
                map[nodePath] = issue
            }
        }
        return map
    }

    private fun extractValidatorPrefix(issuePath: String): String {
        if (!issuePath.startsWith("root")) return issuePath
        var cur = issuePath
        val stopIdx = cur.indexOf(".stopWhen")
        if (stopIdx > 0) cur = cur.substring(0, stopIdx)
        val suffixes = listOf(
            ".roleId", ".promptTemplate", ".readSlots", ".consumeMailbox", ".selector",
            ".verifier", ".steps", ".branches", ".guardrails",
            ".trigger", ".stopWhen", ".workspace", ".trackId",
        )
        for (s in suffixes) {
            if (cur.endsWith(s)) {
                cur = cur.removeSuffix(s)
                break
            }
        }
        return cur
    }

    init {
        val ordered = draft.orderedRolesForDisplay()
        selectedRoleId = ordered.firstOrNull()?.spec?.id
        syncSelectedRoleToFocusedStep()
    }

    private fun displayPlanName(): String = draft.effectiveDisplayName()

    public fun currentDraft(): LoopStudioDraft = draft
    public fun currentFocus(): StudioFocus = focus
    public fun currentNarrowTab(): StudioNarrowTab = narrowTab
    public fun currentValidation(): LoopValidationResult = cachedValidation
    public fun isAiDrafting(): Boolean = aiDrafting
    public fun currentAiDraftPrompt(): String = aiDraftBuf.value
    public fun currentSelectedRoleId(): String? = selectedRoleId
    public fun currentSelectedAstPath(): AstPath = selectedAstPath
    public fun isEscCloseArmed(): Boolean = escCloseArmed

    public fun titleRightText(): String {
        val dirtyTag = if (draft.dirty) S.studioUnsavedTag else ""
        val aiTag = if (aiDrafting) S.studioAiDraftingTag else ""
        val aiRoleCount = draft.unsavedAiDraftRoles().size
        val aiRoleBadge = if (aiRoleCount > 0 && !aiDrafting) S.studioAiRolesBadge(aiRoleCount) else ""
        return "${draft.planId}$dirtyTag$aiRoleBadge$aiTag"
    }

    public fun setFocusForTest(newFocus: StudioFocus) {
        focus = newFocus
        roleFilterEditing = false
    }

    public fun markPlanSaved(
        savedPath: String,
        planId: String = draft.planId,
        planName: String = draft.planName,
        description: String = draft.description,
        fromProjectConfig: Boolean = draft.fromProjectConfig,
        templateSpec: String? = draft.templateSpec,
    ) {
        draft = draft.copy(
            planId = planId,
            planName = planName,
            description = description,
            sourcePath = savedPath,
            fromProjectConfig = fromProjectConfig,
            templateSpec = templateSpec?.trim()?.takeIf { it.isNotEmpty() },
            dirty = false,
        )
        recomputeDerived()
        statusBanner = S.studioSavedPlanBanner(savedPath)
        statusBannerIsError = false
    }

    public fun setAiDraftPrompt(text: String) {
        aiDraftBuf.setValue(text)
    }

    public fun setAiDraftingStarted(prompt: String) {
        aiDraftBuf.setValue(prompt)
        aiDrafting = true
        aiSpinnerTick = 0
        aiProgress = LoopAiDraftProgress(
            phase = LoopAiDraftPhase.DRAFTING,
            receivedChars = 0,
            attempt = 1,
            statusHint = S.studioAiDraftingHint,
        )
        statusBanner = null
        statusBannerIsError = false
        escCloseArmed = false
    }

    public fun updateAiDraftProgress(progress: LoopAiDraftProgress) {
        if (!aiDrafting) return
        aiProgress = progress
        aiSpinnerTick = (aiSpinnerTick + 1) % BRAILLE_SPINNER_FRAMES.size
    }

    public fun onAiDraftCompleted(
        plan: LoopPlan,
        prompt: String,
        aiGeneratedRoleIds: Set<String>,
        repaired: Boolean,
        warnings: List<String> = emptyList(),
    ) {
        aiDrafting = false
        aiProgress = null
        if (prompt.isNotBlank()) {
            aiDraftBuf.setValue(prompt.trim())
        }
        history.record(draft)
        draft = draft.applyAiDraftedPlan(
            plan = plan,
            prompt = prompt,
            aiGeneratedRoleIds = aiGeneratedRoleIds,
        )
        goalBuf.setValue(draft.goal)
        recomputeDerived()

        // Land focus directly on the Blueprint (first Step if available) & sync Role selection!
        val firstStep = cachedFlatRows.firstOrNull { it.node is LoopNode.Step }
        selectedAstPath = firstStep?.path ?: AstPath.ROOT
        astScrollOffset = 0
        roleScrollOffset = 0
        focus = StudioFocus.STEPS
        narrowTab = StudioNarrowTab.STEPS
        syncSelectedRoleToFocusedStep()

        val mappedCount = draft.usedRoleIds().size
        val aiCount = draft.unsavedAiDraftRoles().size
        val stepCount = draft.stepCount()
        statusBanner = S.studioAiDraftDoneBanner(
            planName = draft.planName,
            repaired = repaired,
            mappedRoles = mappedCount,
            aiRoles = aiCount,
            steps = stepCount,
            warnings = warnings.size,
        )
        statusBannerIsError = !cachedValidation.isValid
        escCloseArmed = false
    }

    public fun onAiDraftFailed(message: String) {
        aiDrafting = false
        aiProgress = null
        statusBanner = S.studioAiDraftFailedBanner(message)
        statusBannerIsError = true
    }

    public fun onAiDraftCancelled() {
        aiDrafting = false
        aiProgress = null
        statusBanner = S.studioAiDraftCancelledBanner
        statusBannerIsError = false
    }

    private fun recomputeDerived() {
        cachedValidation = draft.validate(cwd, projectTrusted, fs)
        cachedFlatRows = draft.flattenAst(cachedValidation)
        cachedAstIndexByPath = buildAstIndexMap(cachedFlatRows)
        cachedFirstIssueByNodePath = buildFirstIssueMap(cachedValidation)
        if (selectedAstPath !in cachedAstIndexByPath) {
            selectedAstPath = cachedFlatRows.firstOrNull()?.path ?: AstPath.ROOT
        }
        val filteredRoles = visibleRoles()
        if (selectedRoleId == null || filteredRoles.none { it.spec.id == selectedRoleId }) {
            selectedRoleId = filteredRoles.firstOrNull()?.spec?.id
        }
        invalidateRenderCaches()
    }

    private fun invalidateRenderCaches() {
        cachedLeftLines = null
        cachedRightLines = null
        cachedStaticBottomLines = null
        cachedHeroLines = null
        prevComposeRows = -1
    }

    private fun mutateDraft(transform: (LoopStudioDraft) -> Pair<LoopStudioDraft, AstPath?>, banner: String? = null) {
        history.record(draft)
        val (next, nextPath) = transform(draft)
        draft = next
        if (nextPath != null) selectedAstPath = nextPath
        escCloseArmed = false
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        if (banner != null) {
            statusBanner = banner
            statusBannerIsError = false
        }
    }

    private fun syncSelectedRoleToFocusedStep() {
        val idx = cachedAstIndexByPath[selectedAstPath] ?: return
        val rid = cachedFlatRows[idx].roleId ?: return
        if (rid in draft.roles) {
            selectedRoleId = rid
        }
    }

    private fun ensureRoleListCache() {
        val q = roleFilterBuf.value
        if (cachedRolesDraftRef === draft && cachedRolesFilterQuery == q) return
        val ordered = draft.orderedRolesForDisplay()
        val norm = q.trim().lowercase()
        val filtered = if (norm.isEmpty()) {
            ordered
        } else {
            ordered.filter { entry ->
                val s = entry.spec
                norm in s.id.lowercase() ||
                    norm in s.description.lowercase() ||
                    (s.modelSpec?.lowercase()?.contains(norm) == true) ||
                    norm in entry.source.name.lowercase()
            }
        }
        val usedIds = draft.usedRoleIds()
        val filterActive = norm.isNotEmpty()
        val displayEntries = ArrayList<RoleEntry?>(filtered.size + 1)
        val indexById = HashMap<String, Int>(filtered.size * 2)
        var insertedDivider = false
        for (entry in filtered) {
            val isUsed = entry.spec.id in usedIds
            if (!filterActive && !isUsed && !insertedDivider && displayEntries.isNotEmpty()) {
                displayEntries += null
                insertedDivider = true
            }
            indexById[entry.spec.id] = displayEntries.size
            displayEntries += entry
        }
        val visibleIndexById = HashMap<String, Int>(filtered.size * 2)
        for (i in filtered.indices) {
            visibleIndexById[filtered[i].spec.id] = i
        }
        cachedRolesDraftRef = draft
        cachedRolesFilterQuery = q
        cachedVisibleRoles = filtered
        cachedVisibleRoleIndexById = visibleIndexById
        cachedRoleDisplayEntries = displayEntries
        cachedRoleDisplayIndexById = indexById
    }

    private fun visibleRoles(): List<RoleEntry> {
        ensureRoleListCache()
        return cachedVisibleRoles
    }

    private fun isNarrowWidth(width: Int): Boolean = width < 88

    override fun invalidate() {
        cachedRolesDraftRef = null
        cachedRoleLinesDraftRef = null
        cachedAstLinesDraftRef = null
        invalidateRenderCaches()
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        if (event.kind == MouseEventKind.WHEEL_UP || event.kind == MouseEventKind.WHEEL_DOWN) {
            val delta = if (event.kind == MouseEventKind.WHEEL_UP) -1 else 1
            if (focus == StudioFocus.ROLES || (lastWasNarrow && narrowTab == StudioNarrowTab.ROLES)) {
                moveRoleSelection(delta)
            } else {
                moveAstSelection(delta)
            }
            return true
        }
        return false
    }

    private fun moveRoleSelection(delta: Int) {
        val roles = visibleRoles()
        if (roles.isEmpty()) return
        val cur = selectedRoleId?.let { cachedVisibleRoleIndexById[it] } ?: 0
        val next = (cur + delta + roles.size) % roles.size
        selectedRoleId = roles[next].spec.id
        escCloseArmed = false
    }

    private fun moveAstSelection(delta: Int) {
        if (cachedFlatRows.isEmpty()) return
        val cur = cachedAstIndexByPath[selectedAstPath] ?: 0
        val next = (cur + delta + cachedFlatRows.size) % cachedFlatRows.size
        selectedAstPath = cachedFlatRows[next].path
        syncSelectedRoleToFocusedStep()
        escCloseArmed = false
    }

    override fun handleInput(data: String) {
        if (isKeyRelease(data)) return
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        // 1. Always allow Esc to cancel an active AI draft without closing Studio
        if (parsed == "escape" || parsed == "ctrl+c") {
            if (aiDrafting) {
                onCancelAiDraft()
                return
            }
            if (roleFilterEditing) {
                roleFilterEditing = false
                if (roleFilterBuf.clear()) recomputeDerived()
                return
            }
            if (draft.dirty && !escCloseArmed && parsed == "escape") {
                escCloseArmed = true
                statusBanner = S.studioEscCloseWarnBanner
                statusBannerIsError = false
                return
            }
            onClose()
            return
        }

        // Disarm pending close warning on any other key
        if (escCloseArmed) {
            escCloseArmed = false
            statusBanner = null
        }

        // 2. Global shortcuts available across panes (when not actively typing inside a text field, or with modifiers)
        when (parsed) {
            "alt+g" -> {
                if (lastWasNarrow && onOpenNarrowAiDraftInput != null) {
                    onOpenNarrowAiDraftInput.invoke(aiDraftBuf.value) { submitted ->
                        triggerAiDraft(submitted)
                    }
                } else {
                    focus = StudioFocus.AI_DRAFT
                    roleFilterEditing = false
                }
                return
            }
            "ctrl+s" -> {
                if (aiDrafting) return
                val handledInPlace = onQuickSaveInPlace?.invoke(draft) { savedPath ->
                    val prepared = draft.prepareForSave(draft.planId)
                    markPlanSaved(
                        savedPath = savedPath,
                        planId = prepared.planId,
                        planName = prepared.planName,
                        description = prepared.description,
                    )
                } == true
                if (!handledInPlace) {
                    onSavePlan(draft) { savedPath ->
                        val prepared = draft.prepareForSave(draft.planId)
                        markPlanSaved(
                            savedPath = savedPath,
                            planId = prepared.planId,
                            planName = prepared.planName,
                            description = prepared.description,
                        )
                    }
                }
                return
            }
            "alt+s" -> {
                if (aiDrafting) return
                onSavePlan(draft) { savedPath ->
                    val prepared = draft.prepareForSave(draft.planId)
                    markPlanSaved(
                        savedPath = savedPath,
                        planId = prepared.planId,
                        planName = prepared.planName,
                        description = prepared.description,
                    )
                }
                return
            }
            "alt+n" -> {
                if (aiDrafting) return
                val renameCb = onRenamePlan ?: return
                renameCb.invoke(displayPlanName()) { rawName ->
                    val next = draft.withPlanName(rawName)
                    if (next !== draft) {
                        mutateDraft(
                            transform = { d -> d.withPlanName(rawName) to selectedAstPath },
                            banner = S.studioRenamedPlanBanner(next.effectiveDisplayName()),
                        )
                    }
                }
                return
            }
            "ctrl+enter", "alt+enter" -> {
                if (aiDrafting) return
                attemptLaunch()
                return
            }
            "ctrl+z" -> {
                performUndo()
                return
            }
            "ctrl+y" -> {
                performRedo()
                return
            }
            "tab" -> {
                roleFilterEditing = false
                if (lastWasNarrow) {
                    narrowTab = when (narrowTab) {
                        StudioNarrowTab.ROLES -> StudioNarrowTab.STEPS
                        StudioNarrowTab.STEPS -> StudioNarrowTab.GOAL_RUN
                        StudioNarrowTab.GOAL_RUN -> StudioNarrowTab.ROLES
                    }
                    focus = when (narrowTab) {
                        StudioNarrowTab.ROLES -> StudioFocus.ROLES
                        StudioNarrowTab.STEPS -> StudioFocus.STEPS
                        StudioNarrowTab.GOAL_RUN -> StudioFocus.GOAL
                    }
                } else {
                    focus = when (focus) {
                        StudioFocus.AI_DRAFT -> StudioFocus.ROLES
                        StudioFocus.ROLES -> StudioFocus.STEPS
                        StudioFocus.STEPS -> StudioFocus.GOAL
                        StudioFocus.GOAL -> StudioFocus.AI_DRAFT
                    }
                }
                return
            }
            "shift+tab" -> {
                roleFilterEditing = false
                if (lastWasNarrow) {
                    narrowTab = when (narrowTab) {
                        StudioNarrowTab.ROLES -> StudioNarrowTab.GOAL_RUN
                        StudioNarrowTab.STEPS -> StudioNarrowTab.ROLES
                        StudioNarrowTab.GOAL_RUN -> StudioNarrowTab.STEPS
                    }
                    focus = when (narrowTab) {
                        StudioNarrowTab.ROLES -> StudioFocus.ROLES
                        StudioNarrowTab.STEPS -> StudioFocus.STEPS
                        StudioNarrowTab.GOAL_RUN -> StudioFocus.GOAL
                    }
                } else {
                    focus = when (focus) {
                        StudioFocus.AI_DRAFT -> StudioFocus.GOAL
                        StudioFocus.ROLES -> StudioFocus.AI_DRAFT
                        StudioFocus.STEPS -> StudioFocus.ROLES
                        StudioFocus.GOAL -> StudioFocus.STEPS
                    }
                }
                return
            }
        }

        // 3. Dispatch to focused area
        when (focus) {
            StudioFocus.AI_DRAFT -> handleAiDraftInput(data, parsed)
            StudioFocus.ROLES -> handleRolesInput(data, parsed, actions)
            StudioFocus.STEPS -> handleStepsInput(data, parsed, actions)
            StudioFocus.GOAL -> handleGoalInput(data, parsed)
        }
    }

    private fun handleAiDraftInput(data: String, parsed: String?) {
        if (aiDrafting) return
        when (parsed) {
            "enter" -> {
                triggerAiDraft(aiDraftBuf.value)
                return
            }
            "ctrl+e" -> {
                val expand = onExpandAiDraftPrompt
                if (expand != null) {
                    expand(aiDraftBuf.value) { updated ->
                        val singleLine = updated.replace("\r", "").replace("\n", " ").trim()
                        aiDraftBuf.setValue(singleLine)
                        if (singleLine.isNotEmpty()) {
                            triggerAiDraft(updated)
                        }
                    }
                    return
                }
            }
            "down" -> {
                focus = StudioFocus.STEPS
                return
            }
        }
        aiDraftBuf.handleEditInput(data, keybindings)
    }

    private fun triggerAiDraft(rawPrompt: String) {
        val clean = rawPrompt.trim()
        if (clean.isEmpty()) {
            statusBanner = S.studioEnterPromptFirstBanner
            statusBannerIsError = true
            return
        }
        setAiDraftingStarted(clean)
        onRequestAiDraft(clean, draft)
    }

    private fun handleRolesInput(data: String, parsed: String?, actions: Set<String>) {
        if (roleFilterEditing) {
            if (parsed == "enter") {
                roleFilterEditing = false
                return
            }
            if (roleFilterBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                roleScrollOffset = 0
                recomputeDerived()
            }
            return
        }

        when {
            parsed == "/" -> {
                roleFilterEditing = true
            }
            parsed == "1" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.ROLES
                focus = StudioFocus.ROLES
            }
            parsed == "2" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.STEPS
                focus = StudioFocus.STEPS
            }
            parsed == "3" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.GOAL_RUN
                focus = StudioFocus.GOAL
            }
            parsed == "up" || "tui.select.up" in actions -> moveRoleSelection(-1)
            parsed == "down" || "tui.select.down" in actions -> moveRoleSelection(1)
            parsed == "right" -> {
                focus = StudioFocus.STEPS
                narrowTab = StudioNarrowTab.STEPS
            }
            parsed == "enter" || parsed == "a" -> {
                val rid = selectedRoleId ?: return
                mutateDraft(
                    transform = { d -> d.insertStepUsingRole(rid, selectedAstPath) },
                    banner = S.studioInsertedRoleBanner(rid),
                )
                focus = StudioFocus.STEPS
                narrowTab = StudioNarrowTab.STEPS
            }
            parsed == "n" -> {
                onCreateRole { created ->
                    mutateDraft(
                        transform = { d -> d.upsertRole(created) to selectedAstPath },
                        banner = S.studioCreatedRoleBanner(created.spec.id),
                    )
                    selectedRoleId = created.spec.id
                }
            }
            parsed == "e" -> {
                val entry = selectedRoleId?.let { draft.roles[it] } ?: return
                onEditRole(entry) { updated ->
                    mutateDraft(
                        transform = { d -> d.upsertRole(updated) to selectedAstPath },
                        banner = S.studioUpdatedRoleBanner(updated.spec.id),
                    )
                    selectedRoleId = updated.spec.id
                }
            }
            parsed == "x" || parsed == "delete" -> {
                val entry = selectedRoleId?.let { draft.roles[it] } ?: return
                if (entry.source == RoleSource.BUILT_IN) {
                    statusBanner = S.studioBuiltinRoleProtectedBanner(entry.spec.id)
                    statusBannerIsError = false
                    return
                }
                onDeleteRole(entry) { deleted ->
                    if (deleted) {
                        mutateDraft(
                            transform = { d -> d.removeRole(entry.spec.id) to selectedAstPath },
                            banner = S.studioDeletedRoleBanner(entry.spec.id),
                        )
                    }
                }
            }
            parsed == "ctrl+e" -> {
                val entry = selectedRoleId?.let { draft.roles[it] } ?: return
                val quickEdit = onQuickEditRolePrompt
                if (quickEdit != null) {
                    quickEdit.invoke(entry) { updatedPrompt ->
                        val nextSpec = entry.spec.copy(systemPrompt = updatedPrompt.trim().takeIf { it.isNotEmpty() })
                        mutateDraft(
                            transform = { d -> d.upsertRole(entry.copy(spec = nextSpec)) to selectedAstPath },
                            banner = S.studioRolePromptUpdatedBanner(entry.spec.id),
                        )
                    }
                } else {
                    onEditRole(entry) { updated ->
                        mutateDraft(
                            transform = { d -> d.upsertRole(updated) to selectedAstPath },
                            banner = S.studioUpdatedRoleBanner(updated.spec.id),
                        )
                        selectedRoleId = updated.spec.id
                    }
                }
            }
            parsed == "s" -> triggerSyncDriftedRoles(preferSelectedOnly = true)
            parsed == "v" -> triggerDryRunPreview()
            parsed == "j" -> jumpToNextIssue()
            parsed == "f" -> triggerAutoFixSemanticIssues()
            parsed == "w" -> triggerBatchSaveAiRoles()
            parsed == "t" -> openTemplatePicker()
            parsed == "g" -> {
                focus = StudioFocus.GOAL
                narrowTab = StudioNarrowTab.GOAL_RUN
            }
            parsed == "u" -> performUndo()
        }
    }

    private fun handleStepsInput(data: String, parsed: String?, actions: Set<String>) {
        when {
            parsed == "1" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.ROLES
                focus = StudioFocus.ROLES
            }
            parsed == "2" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.STEPS
                focus = StudioFocus.STEPS
            }
            parsed == "3" && lastWasNarrow -> {
                narrowTab = StudioNarrowTab.GOAL_RUN
                focus = StudioFocus.GOAL
            }
            parsed == "up" || "tui.select.up" in actions -> moveAstSelection(-1)
            parsed == "down" || "tui.select.down" in actions -> moveAstSelection(1)
            parsed == "left" -> {
                focus = StudioFocus.ROLES
                narrowTab = StudioNarrowTab.ROLES
            }
            parsed == "alt+up" -> {
                mutateDraft(
                    transform = { d -> d.moveNode(selectedAstPath, -1) },
                    banner = S.studioMovedUpBanner,
                )
            }
            parsed == "alt+down" -> {
                mutateDraft(
                    transform = { d -> d.moveNode(selectedAstPath, 1) },
                    banner = S.studioMovedDownBanner,
                )
            }
            parsed == "e" || parsed == "enter" -> {
                val node = draft.nodeAt(selectedAstPath) ?: return
                onEditNode(node, draft.orderedRolesForDisplay()) { updated ->
                    mutateDraft(
                        transform = { d -> d.replaceNodeAt(selectedAstPath, updated) to selectedAstPath },
                        banner = S.studioUpdatedNodeBanner(updated.id),
                    )
                }
            }
            parsed == "a" -> {
                val rid = selectedRoleId ?: draft.orderedRolesForDisplay().firstOrNull()?.spec?.id ?: "coder"
                mutateDraft(
                    transform = { d -> d.insertStepUsingRole(rid, selectedAstPath) },
                    banner = S.studioInsertedStepBanner(rid),
                )
            }
            parsed == "r" -> {
                // Rebind step's role to the currently highlighted Role on the left (or cycle if same)
                val node = draft.nodeAt(selectedAstPath)
                if (node is LoopNode.Step) {
                    val orderedIds = draft.orderedRolesForDisplay().map { it.spec.id }
                    val targetRole = selectedRoleId?.takeIf { it != node.roleId }
                        ?: orderedIds.let { ids ->
                            val idx = ids.indexOf(node.roleId)
                            if (ids.isEmpty()) node.roleId else ids[(idx + 1) % ids.size]
                        }
                    mutateDraft(
                        transform = { d -> d.rebindStepRole(selectedAstPath, targetRole) to selectedAstPath },
                        banner = S.studioReboundStepBanner(node.id, targetRole),
                    )
                } else {
                    // Wrap non-step in Repeat
                    mutateDraft(
                        transform = { d -> d.wrapInRepeat(selectedAstPath) },
                        banner = S.studioWrappedRepeatBanner,
                    )
                }
            }
            parsed == "shift+r" || parsed == "R" -> {
                mutateDraft(
                    transform = { d -> d.wrapInRepeat(selectedAstPath) },
                    banner = S.studioWrappedRepeatBanner,
                )
            }
            parsed == "p" -> {
                val companion = draft.roles.values.firstOrNull { it.spec.readOnly && it.spec.id != selectedRoleId }?.spec?.id
                    ?: draft.roles.keys.firstOrNull { it != selectedRoleId }
                    ?: selectedRoleId
                    ?: draft.roles.keys.firstOrNull()
                    ?: "planner"
                mutateDraft(
                    transform = { d -> d.wrapInParallel(selectedAstPath, companion) },
                    banner = S.studioAddedParallelBanner(companion),
                )
            }
            parsed == "b" -> {
                val node = draft.nodeAt(selectedAstPath)
                if (node is LoopNode.Branch) {
                    onEditNode(node, draft.orderedRolesForDisplay()) { updated ->
                        mutateDraft(
                            transform = { d -> d.replaceNodeAt(selectedAstPath, updated) to selectedAstPath },
                            banner = S.studioUpdatedBranchBanner(updated.id),
                        )
                    }
                } else {
                    val role = selectedRoleId ?: draft.roles.keys.firstOrNull() ?: "coder"
                    mutateDraft(
                        transform = { d -> d.wrapInBranch(selectedAstPath, caseVerdict = "REVISE", fallbackRoleId = role) },
                        banner = S.studioWrappedBranchBanner(role),
                    )
                }
            }
            parsed == "x" || parsed == "delete" || parsed == "backspace" -> {
                mutateDraft(
                    transform = { d -> d.deleteNodeAt(selectedAstPath) },
                    banner = S.studioDeletedNodeBanner,
                )
            }
            parsed == "ctrl+e" -> {
                val node = draft.nodeAt(selectedAstPath) ?: return
                if (node is LoopNode.Step && onQuickEditStepPrompt != null) {
                    onQuickEditStepPrompt.invoke(node) { updatedPrompt ->
                        val nextStep = node.copy(promptTemplate = updatedPrompt.trim())
                        mutateDraft(
                            transform = { d -> d.replaceNodeAt(selectedAstPath, nextStep) to selectedAstPath },
                            banner = S.studioStepTaskUpdatedBanner(node.id),
                        )
                    }
                } else {
                    onEditNode(node, draft.orderedRolesForDisplay()) { updated ->
                        mutateDraft(
                            transform = { d -> d.replaceNodeAt(selectedAstPath, updated) to selectedAstPath },
                            banner = S.studioUpdatedNodeBanner(updated.id),
                        )
                    }
                }
            }
            parsed == "v" -> triggerDryRunPreview()
            parsed == "j" -> jumpToNextIssue()
            parsed == "f" -> triggerAutoFixSemanticIssues()
            parsed == "w" -> triggerBatchSaveAiRoles()
            parsed == "t" -> openTemplatePicker()
            parsed == "g" -> {
                focus = StudioFocus.GOAL
                narrowTab = StudioNarrowTab.GOAL_RUN
            }
            parsed == "u" -> performUndo()
        }
    }

    private fun handleGoalInput(data: String, parsed: String?) {
        if (parsed == "enter") {
            focus = StudioFocus.STEPS
            return
        }
        if (goalBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
            draft = draft.copy(goal = goalBuf.value, dirty = true)
            escCloseArmed = false
        }
    }

    private fun triggerAutoFixSemanticIssues() {
        val (fixed, count) = draft.autoFixSemanticIssues(syncDriftedRoles = true)
        if (count <= 0) {
            statusBanner = S.studioNoFixableIssuesBanner
            statusBannerIsError = false
            return
        }
        history.record(draft)
        draft = fixed
        escCloseArmed = false
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        statusBanner = S.studioAutoFixedBanner(count)
        statusBannerIsError = false
    }

    private fun jumpToNextIssue() {
        val issueRows = cachedFlatRows.filter { it.errorCount > 0 || it.warningCount > 0 }
        if (issueRows.isEmpty()) {
            val firstGlobal = cachedValidation.issues.firstOrNull()
            if (firstGlobal != null) {
                statusBanner = S.studioJumpedToIssueBanner(firstGlobal.path, firstGlobal.message)
                statusBannerIsError = firstGlobal.severity == dev.pik.coding.loop.ValidationSeverity.ERROR
            } else {
                statusBanner = S.studioNoIssuesBanner
                statusBannerIsError = false
            }
            return
        }
        val curIdx = issueRows.indexOfFirst { it.path == selectedAstPath }
        val targetRow = issueRows[(curIdx + 1) % issueRows.size]
        selectedAstPath = targetRow.path
        focus = StudioFocus.STEPS
        narrowTab = StudioNarrowTab.STEPS
        syncSelectedRoleToFocusedStep()
        val firstIssue = cachedFirstIssueByNodePath[targetRow.validatorPath]
        statusBanner = S.studioJumpedToIssueBanner(
            firstIssue?.path ?: targetRow.validatorPath,
            firstIssue?.message ?: targetRow.node.id,
        )
        statusBannerIsError = targetRow.errorCount > 0
    }

    private fun triggerSyncDriftedRoles(preferSelectedOnly: Boolean) {
        val drifted = draft.driftedRoleIds()
        if (drifted.isEmpty()) {
            statusBanner = S.studioNoDriftedRolesBanner
            statusBannerIsError = false
            return
        }
        val selId = selectedRoleId
        if (preferSelectedOnly && selId != null && selId in drifted) {
            mutateDraft(
                transform = { d -> d.syncRoleFromDisk(selId) to selectedAstPath },
                banner = S.studioSyncedRoleBanner(selId),
            )
            return
        }
        val (synced, count) = draft.syncAllDriftedRolesFromDisk()
        if (count > 0) {
            history.record(draft)
            draft = synced
            escCloseArmed = false
            recomputeDerived()
            syncSelectedRoleToFocusedStep()
            statusBanner = S.studioSyncedAllRolesBanner(count)
            statusBannerIsError = false
        }
    }

    private fun triggerDryRunPreview() {
        val cb = onPreviewStepDryRun ?: return
        val step = (draft.nodeAt(selectedAstPath) as? LoopNode.Step)
            ?: cachedFlatRows.firstOrNull { it.node is LoopNode.Step }?.node as? LoopNode.Step
            ?: return
        val role = draft.roles[step.roleId]?.spec ?: return
        val finalGoal = goalBuf.value.trim().ifEmpty { draft.goal.trim() }
        val normalized = if (LoopLegacyMigration.isStaleBuiltInRingPlanName(draft.planId, draft.planName, draft.usedRoleIds())) {
            draft.prepareForSave(draft.planId)
        } else {
            draft
        }
        val plan = normalized.copy(goal = finalGoal.ifEmpty { "Advance current workspace task" })
            .toLoopPlan(pruneUnusedRoles = true)
        cb.invoke(step, role, plan)
    }

    private fun triggerBatchSaveAiRoles() {
        val unsaved = draft.unsavedAiDraftRoles()
        if (unsaved.isEmpty()) {
            statusBanner = S.studioNoAiRolesToSaveBanner
            statusBannerIsError = false
            return
        }
        onBatchSaveAiRoles(unsaved) { targetSource, savedPaths ->
            draft = draft.markRolesPersisted(savedPaths.keys, targetSource, savedPaths)
            recomputeDerived()
            val dir = if (targetSource == RoleSource.PROJECT) ".pik/agents" else "~/.pik/agent/agents"
            statusBanner = S.studioBatchSavedBanner(savedPaths.size, dir)
            statusBannerIsError = false
        }
    }

    private fun openTemplatePicker() {
        onOpenTemplatePicker { loaded ->
            history.record(draft)
            draft = loaded
            goalBuf.setValue(loaded.goal)
            selectedAstPath = AstPath.ROOT
            roleScrollOffset = 0
            astScrollOffset = 0
            recomputeDerived()
            syncSelectedRoleToFocusedStep()
            statusBanner = S.studioLoadedTemplateBanner(displayPlanName())
            statusBannerIsError = false
        }
    }

    private fun performUndo() {
        val prev = history.undo(draft) ?: run {
            statusBanner = S.studioNothingToUndoBanner
            statusBannerIsError = false
            return
        }
        draft = prev
        goalBuf.setValue(prev.goal)
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        statusBanner = S.studioUndoneBanner
        statusBannerIsError = false
    }

    private fun performRedo() {
        val next = history.redo(draft) ?: run {
            statusBanner = S.studioNothingToRedoBanner
            statusBannerIsError = false
            return
        }
        draft = next
        goalBuf.setValue(next.goal)
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        statusBanner = S.studioRedoneBanner
        statusBannerIsError = false
    }

    private fun attemptLaunch() {
        recomputeDerived()
        if (!cachedValidation.isValid) {
            val firstErr = cachedValidation.errors.firstOrNull()
            statusBanner = S.studioValidationBlockedBanner(
                cachedValidation.errors.size,
                firstErr?.path.orEmpty(),
                firstErr?.message.orEmpty(),
            )
            statusBannerIsError = true
            return
        }
        val finalGoal = goalBuf.value.trim().ifEmpty { draft.goal.trim() }
        val normalized = if (LoopLegacyMigration.isStaleBuiltInRingPlanName(draft.planId, draft.planName, draft.usedRoleIds())) {
            draft.prepareForSave(draft.planId)
        } else {
            draft
        }
        val plan = normalized.copy(goal = finalGoal.ifEmpty { "Advance current workspace task" })
            .toLoopPlan(pruneUnusedRoles = true)
        onLaunch(plan)
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(36)
        lastRenderWidth = safeW
        val narrow = isNarrowWidth(safeW)
        lastWasNarrow = narrow
        return if (narrow) renderNarrow(safeW) else renderWide(safeW)
    }

    private fun padExactWidth(styled: String, width: Int): String =
        truncateToWidth(styled, width, ellipsis = "…", pad = true)

    private fun renderWide(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        val locale = PikI18n.locale
        val leftW = ((width * 39) / 100).coerceIn(30, 50)
        val rightW = (width - leftW - 3).coerceAtLeast(34)
        val middleRows = (viewportHeightProvider() - 12).coerceIn(10, 22)

        // 1. Hero Top Strip: 一句话 AI 起草 (primitive-keyed cache when idle & unfocused)
        val heroLines: List<String> = if (!aiDrafting && focus != StudioFocus.AI_DRAFT) {
            val promptVal = aiDraftBuf.value
            val cached = cachedHeroLines
            if (cached != null &&
                cachedHeroWidth == width &&
                cachedHeroThemeVer == themeVer &&
                cachedHeroLocale == locale &&
                cachedHeroPrompt == promptVal
            ) {
                cached
            } else {
                val built = renderAiDraftHeroStrip(width)
                cachedHeroWidth = width
                cachedHeroThemeVer = themeVer
                cachedHeroLocale = locale
                cachedHeroPrompt = promptVal
                cachedHeroLines = built
                built
            }
        } else {
            renderAiDraftHeroStrip(width)
        }

        if (cachedWideRuleWidth != width || cachedWideRuleThemeVer != themeVer) {
            cachedWideRuleLine = InteractiveTheme.borderSubtle("─".repeat(width))
            cachedWideRuleWidth = width
            cachedWideRuleThemeVer = themeVer
        }

        // 2. Middle Split Panes (Left ~39% Roles | Vertical Hairline | Right ~61% Blueprint AST)
        val leftLines = buildRolesPaneCached(width = leftW, totalRows = middleRows, includeFooter = true, themeVer = themeVer, locale = locale)
        val rightLines = buildStepsPaneCached(width = rightW, totalRows = middleRows, includeFooter = true, themeVer = themeVer, locale = locale)

        if (cachedSepThemeVer != themeVer) {
            cachedSepStr = " " + InteractiveTheme.muted("│") + " "
            cachedSepThemeVer = themeVer
        }
        val sep = cachedSepStr
        val rowCount = maxOf(leftLines.size, rightLines.size)
        if (cachedEmptyLeftWidth != leftW) {
            cachedEmptyLeftStr = " ".repeat(leftW)
            cachedEmptyLeftWidth = leftW
        }
        if (cachedEmptyRightWidth != rightW) {
            cachedEmptyRightStr = " ".repeat(rightW)
            cachedEmptyRightWidth = rightW
        }
        val emptyLeft = cachedEmptyLeftStr
        val emptyRight = cachedEmptyRightStr

        if (prevComposeWidth != width || prevComposeThemeVer != themeVer || prevComposeRows != rowCount) {
            prevComposeWidth = width
            prevComposeThemeVer = themeVer
            prevComposeRows = rowCount
            prevComposeLeft = arrayOfNulls(rowCount)
            prevComposeRight = arrayOfNulls(rowCount)
            prevComposeJoined = arrayOfNulls(rowCount)
        }

        val bannerMsg = statusBanner
        val out = ArrayList<String>(heroLines.size + (if (bannerMsg != null) 1 else 0) + 2 + rowCount + 3)
        out.addAll(heroLines)
        if (bannerMsg != null) {
            val styled = if (statusBannerIsError) InteractiveTheme.error(bannerMsg) else InteractiveTheme.success(bannerMsg)
            out += truncateToWidth(styled, width)
        }
        out += cachedWideRuleLine

        val prevL = prevComposeLeft
        val prevR = prevComposeRight
        val prevJ = prevComposeJoined
        for (i in 0 until rowCount) {
            val l = if (i < leftLines.size) leftLines[i] else emptyLeft
            val r = if (i < rightLines.size) rightLines[i] else emptyRight
            val joined = if (prevL[i] === l && prevR[i] === r && prevJ[i] != null) {
                prevJ[i]!!
            } else {
                val built = l + sep + r
                prevL[i] = l
                prevR[i] = r
                prevJ[i] = built
                built
            }
            out += joined
        }

        // 3. Bottom Goal + Live Validation Gate + Global Hints (primitive-keyed cache when goal unfocused)
        out += cachedWideRuleLine
        if (focus != StudioFocus.GOAL) {
            val gVal = goalBuf.value
            val cachedBottom = cachedStaticBottomLines
            if (cachedBottom != null &&
                cachedBottomDraftRef === draft &&
                cachedBottomWidth == width &&
                cachedBottomThemeVer == themeVer &&
                cachedBottomLocale == locale &&
                cachedBottomGoal == gVal &&
                cachedBottomValidation === cachedValidation
            ) {
                out.addAll(cachedBottom)
            } else {
                val built = listOf(
                    renderGoalRow(width),
                    renderValidationGateRow(width),
                    renderGlobalFooterWide(width),
                )
                cachedBottomDraftRef = draft
                cachedBottomWidth = width
                cachedBottomThemeVer = themeVer
                cachedBottomLocale = locale
                cachedBottomGoal = gVal
                cachedBottomValidation = cachedValidation
                cachedStaticBottomLines = built
                out.addAll(built)
            }
        } else {
            out += renderGoalRow(width)
            out += renderValidationGateRow(width)
            out += renderGlobalFooterWide(width)
        }
        return out
    }

    private fun renderNarrow(width: Int): List<String> {
        val out = ArrayList<String>(20)
        // Compact 3-tab strip + Alt+G AI badge
        val tabs = listOf(
            StudioNarrowTab.ROLES to S.studioNarrowTabRoles,
            StudioNarrowTab.STEPS to S.studioNarrowTabSteps,
            StudioNarrowTab.GOAL_RUN to S.studioNarrowTabGoalRun,
        ).joinToString(" ") { (tab, label) ->
            if (narrowTab == tab) {
                InteractiveTheme.accentBold("[$label]")
            } else {
                InteractiveTheme.muted(" $label ")
            }
        }
        val aiTag = if (aiDrafting) {
            val sp = BRAILLE_SPINNER_FRAMES[aiSpinnerTick % BRAILLE_SPINNER_FRAMES.size]
            InteractiveTheme.accentBold("$sp ${S.studioAiDraftingTag.trim()}")
        } else {
            InteractiveTheme.accent("✦Alt+G")
        }
        val tabGap = (width - visibleWidth(tabs) - visibleWidth(aiTag)).coerceAtLeast(1)
        out += truncateToWidth(tabs + " ".repeat(tabGap) + aiTag, width)

        statusBanner?.let { msg ->
            val styled = if (statusBannerIsError) InteractiveTheme.error(msg) else InteractiveTheme.success(msg)
            out += truncateToWidth(styled, width)
        }
        out += InteractiveTheme.borderSubtle("─".repeat(width))

        val bodyRows = (viewportHeightProvider() - 10).coerceIn(7, 16)
        when (narrowTab) {
            StudioNarrowTab.ROLES -> {
                out.addAll(buildRolesPane(width = width, totalRows = bodyRows, includeFooter = false))
            }
            StudioNarrowTab.STEPS -> {
                out.addAll(buildStepsPane(width = width, totalRows = bodyRows, includeFooter = false))
            }
            StudioNarrowTab.GOAL_RUN -> {
                out += renderGoalRow(width)
                out += ""
                out += truncateToWidth(
                    InteractiveTheme.secondary(S.studioBlueprintLabel) + InteractiveTheme.primary("${displayPlanName()} (${draft.planId})"),
                    width,
                )
                out += truncateToWidth(
                    InteractiveTheme.secondary(S.studioMappingLabel) + InteractiveTheme.primary(
                        S.studioMappingSummary(draft.usedRoleIds().size, draft.stepCount(), draft.unsavedAiDraftRoles().size),
                    ),
                    width,
                )
                out += ""
                out += renderValidationGateRow(width)
                for (err in cachedValidation.errors.take(3)) {
                    out += truncateToWidth(InteractiveTheme.error("  • ${err.path}: ${err.message}"), width)
                }
            }
        }
        out += InteractiveTheme.borderSubtle("─".repeat(width))
        val footer = when (narrowTab) {
            StudioNarrowTab.ROLES -> S.studioNarrowFooterRoles
            StudioNarrowTab.STEPS -> S.studioNarrowFooterSteps
            StudioNarrowTab.GOAL_RUN -> S.studioNarrowFooterGoalRun
        }
        out += InteractiveTheme.muted(truncateToWidth(footer, width))
        return out
    }

    private fun renderAiDraftHeroStrip(width: Int): List<String> {
        val focused = focus == StudioFocus.AI_DRAFT
        val out = ArrayList<String>(2)

        if (aiDrafting) {
            val sp = BRAILLE_SPINNER_FRAMES[aiSpinnerTick % BRAILLE_SPINNER_FRAMES.size]
            val prog = aiProgress
            val phaseLabel = when (prog?.phase) {
                LoopAiDraftPhase.REPAIRING -> S.studioAiPhaseRepairing(prog.attempt)
                LoopAiDraftPhase.VALIDATING -> S.studioAiPhaseValidating
                else -> S.studioAiPhaseDrafting
            }
            val charsText = if ((prog?.receivedChars ?: 0) > 0) " · ${prog!!.receivedChars} chars" else ""
            val rightPill = InteractiveTheme.warning(S.studioEscCancelPill)
            val leftPart = " " + InteractiveTheme.accentBold("$sp $phaseLabel") + InteractiveTheme.secondary(charsText)
            val gap = (width - visibleWidth(leftPart) - visibleWidth(rightPill) - 1).coerceAtLeast(1)
            val row1 = leftPart + " ".repeat(gap) + rightPill + " "
            out += InteractiveTheme.fillSurface(row1, width, InteractiveTheme.current.bgSurface1)
            val promptEcho = "${S.studioRequirementLabel}${aiDraftBuf.value.trim()}"
            out += truncateToWidth(InteractiveTheme.muted(promptEcho), width)
            return out
        }

        val badge = if (focused) InteractiveTheme.accentBold(S.studioAiDraftBadge) else InteractiveTheme.accent(S.studioAiDraftBadge)
        val rightPill = if (focused) {
            InteractiveTheme.accent(S.studioAiDraftFocusPill)
        } else {
            InteractiveTheme.muted(S.studioAiDraftIdlePill)
        }
        val inputBudget = (width - visibleWidth(badge) - visibleWidth(rightPill) - 4).coerceAtLeast(16)
        val placeholder = S.studioAiDraftPlaceholder
        val fieldRendered = if (focused) {
            aiDraftBuf.renderViewport(
                maxWidth = inputBudget,
                placeholder = placeholder,
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
        } else {
            val raw = aiDraftBuf.value.ifEmpty { placeholder }
            val styled = if (aiDraftBuf.value.isEmpty()) InteractiveTheme.muted(raw) else InteractiveTheme.primary(raw)
            truncateToWidth(styled, inputBudget)
        }
        val leftComposite = " $badge$fieldRendered"
        val gap = (width - visibleWidth(leftComposite) - visibleWidth(rightPill) - 1).coerceAtLeast(1)
        val heroLine = leftComposite + " ".repeat(gap) + rightPill + " "
        val bg = if (focused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1
        out += InteractiveTheme.fillSurface(heroLine, width, bg)
        return out
    }

    private fun buildRolesPaneCached(
        width: Int,
        totalRows: Int,
        includeFooter: Boolean,
        themeVer: Long,
        locale: PikLocale,
    ): List<String> {
        val leftFocused = focus == StudioFocus.ROLES
        if (!roleFilterEditing) {
            val filterVal = roleFilterBuf.value
            val cached = cachedLeftLines
            if (cached != null &&
                cachedLeftDraftRef === draft &&
                cachedLeftFilter == filterVal &&
                cachedLeftRoleId == selectedRoleId &&
                cachedLeftFocused == leftFocused &&
                cachedLeftWidth == width &&
                cachedLeftRows == totalRows &&
                cachedLeftIncludeFooter == includeFooter &&
                cachedLeftThemeVer == themeVer &&
                cachedLeftLocale == locale
            ) {
                return cached
            }
            val built = buildRolesPane(width, totalRows, includeFooter, themeVer, locale, padLines = true)
            cachedLeftDraftRef = draft
            cachedLeftFilter = filterVal
            cachedLeftRoleId = selectedRoleId
            cachedLeftFocused = leftFocused
            cachedLeftWidth = width
            cachedLeftRows = totalRows
            cachedLeftIncludeFooter = includeFooter
            cachedLeftThemeVer = themeVer
            cachedLeftLocale = locale
            cachedLeftLines = built
            return built
        }
        return buildRolesPane(width, totalRows, includeFooter, themeVer, locale, padLines = true)
    }

    private fun buildRolesPane(
        width: Int,
        totalRows: Int,
        includeFooter: Boolean,
        themeVer: Long = uiRenderVersion(),
        locale: PikLocale = PikI18n.locale,
        padLines: Boolean = false,
    ): List<String> {
        val out = ArrayList<String>(totalRows)
        val focused = focus == StudioFocus.ROLES
        ensureRoleListCache()
        val usedIds = draft.usedRoleIds()
        val driftedIds = draft.driftedRoleIds()
        val roles = cachedVisibleRoles
        val displayEntries = cachedRoleDisplayEntries
        val aiCount = draft.unsavedAiDraftRoles().size

        fun fit(s: String): String = if (padLines) padExactWidth(s, width) else truncateToWidth(s, width)

        val filterVal = roleFilterBuf.value
        if (cachedRoleLinesDraftRef !== draft ||
            cachedRoleLinesFilter != filterVal ||
            cachedRoleLinesWidth != width ||
            cachedRoleLinesThemeVer != themeVer ||
            cachedRoleLinesLocale != locale ||
            cachedRoleLinesPad != padLines ||
            cachedUnselectedRoleLines.size != displayEntries.size
        ) {
            cachedRoleLinesDraftRef = draft
            cachedRoleLinesFilter = filterVal
            cachedRoleLinesWidth = width
            cachedRoleLinesThemeVer = themeVer
            cachedRoleLinesLocale = locale
            cachedRoleLinesPad = padLines
            cachedUnselectedRoleLines = arrayOfNulls(displayEntries.size)
            cachedSelectedRoleLinesFocused = arrayOfNulls(displayEntries.size)
            cachedSelectedRoleLinesUnfocused = arrayOfNulls(displayEntries.size)
            cachedRoleInspectorById.clear()
            cachedRoleHeaderFocused = null
            cachedRoleHeaderUnfocused = null
            cachedRoleFilterIdleLine = null
            cachedRoleFooterLine = null
            cachedRoleEmptyRow = if (padLines) " ".repeat(width) else ""
        }
        val emptyRow = cachedRoleEmptyRow

        // Header line (cached per focused state)
        val headerLine = if (focused) {
            cachedRoleHeaderFocused ?: fit(
                InteractiveTheme.accentBold("▸ 1. ROLES") +
                    InteractiveTheme.muted(S.studioRolesHeader(usedIds.size, roles.size, aiCount)),
            ).also { cachedRoleHeaderFocused = it }
        } else {
            cachedRoleHeaderUnfocused ?: fit(
                InteractiveTheme.secondary("  1. ROLES") +
                    InteractiveTheme.muted(S.studioRolesHeader(usedIds.size, roles.size, aiCount)),
            ).also { cachedRoleHeaderUnfocused = it }
        }
        out += headerLine

        // Filter row (cached when not actively editing filter)
        if (roleFilterEditing) {
            val filterPrefix = InteractiveTheme.accent("/ ")
            val filterText = roleFilterBuf.renderViewport(
                maxWidth = (width - 3).coerceAtLeast(6),
                placeholder = S.studioRoleFilterPlaceholder,
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
            out += InteractiveTheme.fillSurface(filterPrefix + filterText, width, InteractiveTheme.current.bgSurface1)
        } else {
            val idleFilter = cachedRoleFilterIdleLine ?: run {
                val filterPrefix = InteractiveTheme.muted("/ ")
                val filterText = if (filterVal.isNotEmpty()) {
                    InteractiveTheme.primary(truncateToWidth(filterVal, (width - 3).coerceAtLeast(6)))
                } else {
                    InteractiveTheme.muted(truncateToWidth(S.studioRoleFilterPlaceholder, (width - 3).coerceAtLeast(6)))
                }
                InteractiveTheme.fillSurface(filterPrefix + filterText, width, InteractiveTheme.current.bgSurface1)
            }.also { cachedRoleFilterIdleLine = it }
            out += idleFilter
        }

        // Reserve space for Role Quick-Inspector (3 lines + 1 divider) and optional footer (1 line)
        val inspectorRows = 4
        val footerRows = if (includeFooter) 1 else 0
        val listRows = (totalRows - 2 - inspectorRows - footerRows).coerceAtLeast(3)

        val selectedDisplayIdx = selectedRoleId?.let { cachedRoleDisplayIndexById[it] } ?: 0
        if (selectedDisplayIdx < roleScrollOffset) {
            roleScrollOffset = selectedDisplayIdx
        } else if (selectedDisplayIdx >= roleScrollOffset + listRows) {
            roleScrollOffset = (selectedDisplayIdx - listRows + 1).coerceAtLeast(0)
        }
        val maxScroll = (displayEntries.size - listRows).coerceAtLeast(0)
        roleScrollOffset = roleScrollOffset.coerceIn(0, maxScroll)

        val selArray = if (focused) cachedSelectedRoleLinesFocused else cachedSelectedRoleLinesUnfocused
        for (i in 0 until listRows) {
            val idx = roleScrollOffset + i
            if (idx >= displayEntries.size) {
                out += emptyRow
                continue
            }
            val item = displayEntries[idx]
            if (item == null) {
                val cachedDiv = cachedUnselectedRoleLines[idx]
                if (cachedDiv != null) {
                    out += cachedDiv
                } else {
                    val built = fit(InteractiveTheme.muted(S.studioOtherRolesDivider))
                    cachedUnselectedRoleLines[idx] = built
                    out += built
                }
                continue
            }
            val isSelected = item.spec.id == selectedRoleId
            if (!isSelected) {
                val cachedLine = cachedUnselectedRoleLines[idx]
                if (cachedLine != null) {
                    out += cachedLine
                } else {
                    val isUsed = item.spec.id in usedIds
                    val mark = if (isUsed) InteractiveTheme.success("•") else " "
                    val perm = if (item.spec.readOnly) InteractiveTheme.toolBadge("RO") else InteractiveTheme.success("RW")
                    val srcBadge = when (item.source) {
                        RoleSource.AI_DRAFT -> InteractiveTheme.accentBold("AI")
                        RoleSource.PROJECT -> InteractiveTheme.toolBadge("P")
                        RoleSource.GLOBAL -> InteractiveTheme.secondary("G")
                        RoleSource.PLAN_INLINE -> InteractiveTheme.muted("L")
                        RoleSource.BUILT_IN -> InteractiveTheme.muted("B")
                    }
                    val driftTag = if (item.spec.id in driftedIds) " " + InteractiveTheme.warning("[${S.studioRoleDriftedBadge}]") else ""
                    val idStyled = InteractiveTheme.primary(item.spec.id)
                    val descPreview = item.spec.description.takeIf { it.isNotBlank() }?.let { " " + InteractiveTheme.muted(it) }.orEmpty()
                    val built = fit("$mark [$perm·$srcBadge] $idStyled$driftTag$descPreview")
                    cachedUnselectedRoleLines[idx] = built
                    out += built
                }
            } else {
                val cachedSel = selArray[idx]
                if (cachedSel != null) {
                    out += cachedSel
                } else {
                    val isUsed = item.spec.id in usedIds
                    val mark = when {
                        focused -> InteractiveTheme.accent("▸")
                        isUsed -> InteractiveTheme.success("•")
                        else -> " "
                    }
                    val perm = if (item.spec.readOnly) InteractiveTheme.toolBadge("RO") else InteractiveTheme.success("RW")
                    val srcBadge = when (item.source) {
                        RoleSource.AI_DRAFT -> InteractiveTheme.accentBold("AI")
                        RoleSource.PROJECT -> InteractiveTheme.toolBadge("P")
                        RoleSource.GLOBAL -> InteractiveTheme.secondary("G")
                        RoleSource.PLAN_INLINE -> InteractiveTheme.muted("L")
                        RoleSource.BUILT_IN -> InteractiveTheme.muted("B")
                    }
                    val driftTag = if (item.spec.id in driftedIds) " " + InteractiveTheme.warning("[${S.studioRoleDriftedBadge}]") else ""
                    val idStyled = InteractiveTheme.primary(AnsiColors.bold(item.spec.id))
                    val descPreview = item.spec.description.takeIf { it.isNotBlank() }?.let { " " + InteractiveTheme.muted(it) }.orEmpty()
                    val rawLine = "$mark [$perm·$srcBadge] $idStyled$driftTag$descPreview"
                    val built = InteractiveTheme.fillSurface(
                        rawLine,
                        width,
                        if (focused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                    )
                    selArray[idx] = built
                    out += built
                }
            }
        }

        // Role Quick-Inspector card (cached per roleId)
        if (cachedLeftRuleWidth != width || cachedLeftRuleThemeVer != themeVer) {
            cachedLeftRuleLine = InteractiveTheme.borderSubtle("─".repeat(width))
            cachedLeftRuleWidth = width
            cachedLeftRuleThemeVer = themeVer
        }
        out += cachedLeftRuleLine
        val activeEntry = selectedRoleId?.let { draft.roles[it] } ?: roles.firstOrNull()
        if (activeEntry != null) {
            val insp = cachedRoleInspectorById.getOrPut(activeEntry.spec.id) {
                val s = activeEntry.spec
                val model = s.modelSpec ?: S.defaultTag
                val think = s.thinkingLevel?.name?.lowercase() ?: S.defaultTag
                val perm = s.cliPermission?.let(LoopRoleStore::cliPermissionWireName) ?: S.defaultTag
                val l1 = fit(
                    InteractiveTheme.accentBold("@${s.id}") + InteractiveTheme.muted(" · $model · think:$think"),
                )
                val toolsStr = when {
                    s.noTools -> "noTools"
                    s.toolNames != null -> s.toolNames.joinToString(",")
                    s.readOnly -> "read,grep,find,ls"
                    else -> S.studioRoleAllTools
                }
                val l2 = fit(
                    InteractiveTheme.secondary(S.studioRoleToolsLabel) + InteractiveTheme.muted("$toolsStr · perm:$perm"),
                )
                val rawRolePrompt = (s.systemPrompt?.trim()?.takeIf { it.isNotEmpty() } ?: s.description)
                    .replace("\r", "")
                    .replace("\n", " ")
                    .trim()
                val rolePromptStyled = if (rawRolePrompt.isEmpty()) {
                    InteractiveTheme.muted(S.studioRolePromptEmpty)
                } else {
                    InteractiveTheme.primary(rawRolePrompt)
                }
                val l3 = fit(
                    InteractiveTheme.secondary(S.studioRoleSystemPromptLabel) + rolePromptStyled,
                )
                arrayOf(l1, l2, l3)
            }
            out += insp[0]
            out += insp[1]
            out += insp[2]
        } else {
            out += fit(InteractiveTheme.muted(S.studioRoleNoMatch))
            out += emptyRow
            out += emptyRow
        }

        if (includeFooter) {
            val footer = cachedRoleFooterLine
                ?: fit(InteractiveTheme.muted(S.studioRolesFooter(aiCount))).also { cachedRoleFooterLine = it }
            out += footer
        }
        return out
    }

    private fun buildStepsPaneCached(
        width: Int,
        totalRows: Int,
        includeFooter: Boolean,
        themeVer: Long,
        locale: PikLocale,
    ): List<String> {
        val rightFocused = focus == StudioFocus.STEPS
        val cached = cachedRightLines
        if (cached != null &&
            cachedRightDraftRef === draft &&
            cachedRightAstPath == selectedAstPath &&
            cachedRightFocused == rightFocused &&
            cachedRightWidth == width &&
            cachedRightRows == totalRows &&
            cachedRightIncludeFooter == includeFooter &&
            cachedRightThemeVer == themeVer &&
            cachedRightLocale == locale
        ) {
            return cached
        }
        val built = buildStepsPane(width, totalRows, includeFooter, themeVer, locale, padLines = true)
        cachedRightDraftRef = draft
        cachedRightAstPath = selectedAstPath
        cachedRightFocused = rightFocused
        cachedRightWidth = width
        cachedRightRows = totalRows
        cachedRightIncludeFooter = includeFooter
        cachedRightThemeVer = themeVer
        cachedRightLocale = locale
        cachedRightLines = built
        return built
    }

    private fun buildStepsPane(
        width: Int,
        totalRows: Int,
        includeFooter: Boolean,
        themeVer: Long = uiRenderVersion(),
        locale: PikLocale = PikI18n.locale,
        padLines: Boolean = false,
    ): List<String> {
        val out = ArrayList<String>(totalRows)
        val focused = focus == StudioFocus.STEPS
        fun fit(s: String): String = if (padLines) padExactWidth(s, width) else truncateToWidth(s, width)

        if (cachedAstLinesDraftRef !== draft ||
            cachedAstLinesWidth != width ||
            cachedAstLinesThemeVer != themeVer ||
            cachedAstLinesLocale != locale ||
            cachedAstLinesPad != padLines ||
            cachedUnselectedAstLines.size != cachedFlatRows.size
        ) {
            cachedAstLinesDraftRef = draft
            cachedAstLinesWidth = width
            cachedAstLinesThemeVer = themeVer
            cachedAstLinesLocale = locale
            cachedAstLinesPad = padLines
            cachedUnselectedAstLines = arrayOfNulls(cachedFlatRows.size)
            cachedSelectedAstLinesFocused = arrayOfNulls(cachedFlatRows.size)
            cachedSelectedAstLinesUnfocused = arrayOfNulls(cachedFlatRows.size)
            cachedAstInspectorByIdx = arrayOfNulls(cachedFlatRows.size)
            cachedAstHeaderFocused = null
            cachedAstHeaderUnfocused = null
            cachedAstFooterLine = null
            cachedAstEmptyRow = if (padLines) " ".repeat(width) else ""
        }
        val emptyRow = cachedAstEmptyRow

        val headerLine = if (focused) {
            cachedAstHeaderFocused ?: fit(
                InteractiveTheme.accentBold("▸ 2. STEPS") +
                    InteractiveTheme.muted(S.studioStepsHeader(displayPlanName(), draft.stepCount())),
            ).also { cachedAstHeaderFocused = it }
        } else {
            cachedAstHeaderUnfocused ?: fit(
                InteractiveTheme.secondary("  2. STEPS") +
                    InteractiveTheme.muted(S.studioStepsHeader(displayPlanName(), draft.stepCount())),
            ).also { cachedAstHeaderUnfocused = it }
        }
        out += headerLine

        val inspectorRows = 3
        val footerRows = if (includeFooter) 1 else 0
        val listRows = (totalRows - 1 - inspectorRows - footerRows).coerceAtLeast(3)

        val selectedIdx = cachedAstIndexByPath[selectedAstPath] ?: 0
        if (selectedIdx < astScrollOffset) {
            astScrollOffset = selectedIdx
        } else if (selectedIdx >= astScrollOffset + listRows) {
            astScrollOffset = (selectedIdx - listRows + 1).coerceAtLeast(0)
        }
        val maxScroll = (cachedFlatRows.size - listRows).coerceAtLeast(0)
        astScrollOffset = astScrollOffset.coerceIn(0, maxScroll)

        val selArray = if (focused) cachedSelectedAstLinesFocused else cachedSelectedAstLinesUnfocused
        for (i in 0 until listRows) {
            val idx = astScrollOffset + i
            if (idx >= cachedFlatRows.size) {
                out += emptyRow
                continue
            }
            val row = cachedFlatRows[idx]
            val isSelected = idx == selectedIdx
            if (!isSelected) {
                val cachedLine = cachedUnselectedAstLines[idx]
                if (cachedLine != null) {
                    out += cachedLine
                } else {
                    val indent = "  ".repeat(row.depth.coerceAtMost(5))
                    val formattedNode = formatAstRowSummary(row)
                    val errTag = when {
                        row.errorCount > 0 -> " " + InteractiveTheme.error("✖${row.errorCount}")
                        row.warningCount > 0 -> " " + InteractiveTheme.warning("⚠${row.warningCount}")
                        else -> ""
                    }
                    val built = fit(" $indent${row.prefixLabel}$formattedNode$errTag")
                    cachedUnselectedAstLines[idx] = built
                    out += built
                }
            } else {
                val cachedSel = selArray[idx]
                if (cachedSel != null) {
                    out += cachedSel
                } else {
                    val ptr = if (focused) InteractiveTheme.accent("▸") else InteractiveTheme.secondary("•")
                    val indent = "  ".repeat(row.depth.coerceAtMost(5))
                    val formattedNode = formatAstRowSummary(row)
                    val errTag = when {
                        row.errorCount > 0 -> " " + InteractiveTheme.error("✖${row.errorCount}")
                        row.warningCount > 0 -> " " + InteractiveTheme.warning("⚠${row.warningCount}")
                        else -> ""
                    }
                    val line = "$ptr$indent${row.prefixLabel}$formattedNode$errTag"
                    val built = InteractiveTheme.fillSurface(
                        line,
                        width,
                        if (focused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                    )
                    selArray[idx] = built
                    out += built
                }
            }
        }

        // Selected AST Node Quick-Inspector (cached per AST row index)
        if (cachedRightRuleWidth != width || cachedRightRuleThemeVer != themeVer) {
            cachedRightRuleLine = InteractiveTheme.borderSubtle("─".repeat(width))
            cachedRightRuleWidth = width
            cachedRightRuleThemeVer = themeVer
        }
        out += cachedRightRuleLine
        val selectedRow = cachedFlatRows.getOrNull(selectedIdx)
        if (selectedRow != null) {
            val insp = cachedAstInspectorByIdx[selectedIdx] ?: run {
                val (line1, line2) = describeSelectedNode(selectedRow)
                arrayOf(fit(line1), fit(line2))
            }.also { cachedAstInspectorByIdx[selectedIdx] = it }
            out += insp[0]
            out += insp[1]
        } else {
            out += emptyRow
            out += emptyRow
        }

        if (includeFooter) {
            val footer = cachedAstFooterLine
                ?: fit(InteractiveTheme.muted(S.studioStepsFooter)).also { cachedAstFooterLine = it }
            out += footer
        }
        return out
    }

    private fun formatAstRowSummary(row: FlatAstRow): String {
        val ws = row.workspaceTag?.let { " " + InteractiveTheme.muted("[$it]") }.orEmpty()
        return when (val n = row.node) {
            is LoopNode.Repeat -> {
                val maxIt = n.guardrails?.maxIterations ?: draft.guardrails.maxIterations
                val stopDesc = formatStopCondition(n.stopWhen)
                val trigDesc = formatTrigger(n.trigger)
                InteractiveTheme.accentBold("↻ REPEAT") +
                    InteractiveTheme.muted("(${n.id}, max=$maxIt, $stopDesc$trigDesc)") + ws
            }
            is LoopNode.Sequence -> {
                InteractiveTheme.toolBadge("▸ SEQ") +
                    InteractiveTheme.muted("(${n.id}, ${S.studioSeqItems(n.steps.size)})") + ws
            }
            is LoopNode.Parallel -> {
                InteractiveTheme.accentBold("∥ PARALLEL") +
                    InteractiveTheme.muted("(${n.id}, ${S.studioParallelTracksCount(n.branches.size)} · ${n.workspacePolicy.name.lowercase()})") + ws
            }
            is LoopNode.Branch -> {
                val sel = when (val s = n.selector) {
                    is BranchSelector.LastVerdict -> "verdict${s.stepId?.let { ":$it" }.orEmpty()}"
                    is BranchSelector.BlackboardKey -> "bb:${s.key}"
                    is BranchSelector.LastVerifierPassed -> "verifier${s.stepId?.let { ":$it" }.orEmpty()}"
                }
                InteractiveTheme.warning("⎇ BRANCH") +
                    InteractiveTheme.muted("($sel · ${n.cases.size}case${if (n.otherwise != null) "+else" else ""})") + ws
            }
            is LoopNode.Step -> {
                val roleStyled = if (row.roleMissing) {
                    InteractiveTheme.error("@${n.roleId} ${S.studioRoleMissingBadge}")
                } else {
                    val perm = if (row.roleReadOnly == true) InteractiveTheme.toolBadge("RO") else InteractiveTheme.success("RW")
                    val ai = if (row.roleSource == RoleSource.AI_DRAFT) InteractiveTheme.accent("·AI") else ""
                    InteractiveTheme.primary("@${n.roleId}") + InteractiveTheme.muted("[") + perm + ai + InteractiveTheme.muted("]")
                }
                val verif = n.verifier?.command?.let {
                    " " + InteractiveTheme.success("✓${it.take(18)}")
                }.orEmpty()
                val slot = n.writeSlot?.let { " " + InteractiveTheme.muted("→$it") }.orEmpty()
                InteractiveTheme.secondary("◆ ") + roleStyled + InteractiveTheme.muted(" ${n.id}") + verif + slot + ws
            }
        }
    }

    private fun describeSelectedNode(row: FlatAstRow): Pair<String, String> {
        val firstErr = cachedFirstIssueByNodePath[row.validatorPath]
        return when (val n = row.node) {
            is LoopNode.Step -> {
                val slots = buildList {
                    if (n.readSlots.isNotEmpty()) add("R:${n.readSlots.joinToString(",")}")
                    n.writeSlot?.let { add("W:$it") }
                    n.consumeMailbox?.let { add("IN:$it") }
                    n.publishToMailbox?.let { add("OUT:$it") }
                }.joinToString(" · ")
                val l1 = InteractiveTheme.secondary(S.studioNodeStepTitle(n.id, n.roleId, n.sessionPolicy is dev.pik.coding.loop.SessionPolicy.ReuseRole)) +
                    if (slots.isNotEmpty()) InteractiveTheme.muted(" · $slots") else ""
                val l2 = if (firstErr != null) {
                    InteractiveTheme.error("✖ ${firstErr.message}")
                } else {
                    val rawStepTask = n.promptTemplate.replace("\r", "").replace("\n", " ").trim()
                    val stepTaskStyled = if (rawStepTask.isEmpty()) {
                        InteractiveTheme.muted(S.studioStepTaskInheritHint)
                    } else {
                        InteractiveTheme.primary(rawStepTask)
                    }
                    InteractiveTheme.secondary(S.studioStepTaskLabel) + stepTaskStyled
                }
                l1 to l2
            }
            is LoopNode.Repeat -> {
                val l1 = InteractiveTheme.accent(S.studioNodeRepeatTitle(n.id, n.guardrails?.maxIterations ?: draft.guardrails.maxIterations)) +
                    InteractiveTheme.muted(" · ${formatStopCondition(n.stopWhen)}")
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted(S.studioNodeRepeatHint)
                l1 to l2
            }
            is LoopNode.Parallel -> {
                val tracks = n.branches.joinToString(" ∥ ") { "${it.trackId}[${LoopStudioDraft.formatWorkspaceBadge(it.workspace) ?: "shared"}]" }
                val l1 = InteractiveTheme.accent(S.studioNodeParallelTitle(n.id, n.join.name))
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted(S.studioNodeParallelTracks(tracks))
                l1 to l2
            }
            is LoopNode.Branch -> {
                val casesStr = n.cases.keys.joinToString(", ").ifEmpty { S.none }
                val l1 = InteractiveTheme.warning(S.studioNodeBranchTitle(n.id, casesStr))
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted(S.studioNodeBranchHint)
                l1 to l2
            }
            is LoopNode.Sequence -> {
                val l1 = InteractiveTheme.toolBadge(S.studioNodeSequenceTitle(n.id, n.steps.size))
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted(S.studioNodeSequenceHint)
                l1 to l2
            }
        }
    }

    private fun renderGoalRow(width: Int): String {
        val focused = focus == StudioFocus.GOAL
        val label = if (focused) InteractiveTheme.accentBold("▸ ${S.studioGoalLabel}") else InteractiveTheme.secondary("  ${S.studioGoalLabel}")
        val budget = (width - visibleWidth(label) - 2).coerceAtLeast(10)
        val field = if (focused) {
            goalBuf.renderViewport(
                maxWidth = budget,
                placeholder = S.studioGoalPlaceholder,
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
        } else {
            val raw = goalBuf.value.ifEmpty { S.studioGoalEmptyHint }
            val styled = if (goalBuf.value.isEmpty()) InteractiveTheme.muted(raw) else InteractiveTheme.primary(raw)
            truncateToWidth(styled, budget)
        }
        val line = label + field
        return if (focused) {
            InteractiveTheme.fillSurface(line, width, InteractiveTheme.current.bgSelected)
        } else {
            truncateToWidth(line, width)
        }
    }

    private fun renderValidationGateRow(width: Int): String {
        val errs = cachedValidation.errors
        val warns = cachedValidation.warnings
        val text = if (errs.isEmpty()) {
            InteractiveTheme.success(S.studioValidationPassed(draft.usedRoleIds().size, draft.stepCount(), warns.size))
        } else {
            InteractiveTheme.error(S.studioValidationFailed(errs.size, errs.first().path, errs.first().message))
        }
        return truncateToWidth(text, width)
    }

    private fun renderGlobalFooterWide(width: Int): String {
        val aiCount = draft.unsavedAiDraftRoles().size
        return InteractiveTheme.muted(truncateToWidth(S.studioGlobalFooterWide(aiCount), width))
    }

    private fun formatStopCondition(stop: StopCondition): String = when (stop) {
        StopCondition.Never -> "stop:never"
        is StopCondition.VerdictEquals -> "stop:${stop.verdict}"
        is StopCondition.VerdictIn -> "stop:${stop.verdicts.joinToString("|")}"
        is StopCondition.BlackboardEquals -> "stop:${stop.key}=${stop.expected}"
        is StopCondition.CommandExitZero -> "stop:cmd"
        is StopCondition.AllOf -> "stop:all(${stop.conditions.size})"
        is StopCondition.AnyOf -> "stop:any(${stop.conditions.size})"
        is StopCondition.Not -> "stop:not"
    }

    private fun formatTrigger(trigger: TriggerPolicy): String = when (trigger) {
        TriggerPolicy.Immediate -> ""
        is TriggerPolicy.Cooldown -> ", cooldown:${trigger.delayMs}ms"
        is TriggerPolicy.Interval -> ", every:${trigger.intervalMs}ms"
        is TriggerPolicy.OnMailbox -> ", mail:${trigger.channel}"
    }
}
