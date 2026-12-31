package dev.pik.coding.modes.interactive.loop

import dev.pik.coding.loop.AstPath
import dev.pik.coding.loop.BranchSelector
import dev.pik.coding.loop.FlatAstRow
import dev.pik.coding.loop.LoopAiDraftPhase
import dev.pik.coding.loop.LoopAiDraftProgress
import dev.pik.coding.loop.LoopNode
import dev.pik.coding.loop.LoopPlan
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopStudioDraft
import dev.pik.coding.loop.LoopStudioHistory
import dev.pik.coding.loop.LoopValidationResult
import dev.pik.coding.loop.RoleEntry
import dev.pik.coding.loop.RoleSource
import dev.pik.coding.loop.StopCondition
import dev.pik.coding.loop.TriggerPolicy
import dev.pik.coding.modes.interactive.InteractiveTheme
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

    private var lastRenderWidth: Int = 112
    private var lastWasNarrow: Boolean = false

    init {
        val ordered = draft.orderedRolesForDisplay()
        selectedRoleId = ordered.firstOrNull()?.spec?.id
        syncSelectedRoleToFocusedStep()
    }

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
        val dirtyTag = if (draft.dirty) " · 未保存" else ""
        val aiTag = if (aiDrafting) " · AI 起草中..." else ""
        val aiRoleCount = draft.unsavedAiDraftRoles().size
        val aiRoleBadge = if (aiRoleCount > 0 && !aiDrafting) " · ${aiRoleCount} AI角色" else ""
        return "${draft.planId}$dirtyTag$aiRoleBadge$aiTag"
    }

    public fun setFocusForTest(newFocus: StudioFocus) {
        focus = newFocus
        roleFilterEditing = false
    }

    public fun markPlanSaved(
        savedPath: String,
        planId: String = draft.planId,
        fromProjectConfig: Boolean = draft.fromProjectConfig,
        templateSpec: String? = draft.templateSpec,
    ) {
        draft = draft.copy(
            planId = planId,
            sourcePath = savedPath,
            fromProjectConfig = fromProjectConfig,
            templateSpec = templateSpec?.trim()?.takeIf { it.isNotEmpty() },
            dirty = false,
        )
        recomputeDerived()
        statusBanner = "✓ 已保存蓝图 → $savedPath"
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
            statusHint = "正在调用模型生成完整角色与蓝图...",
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
        val repairTag = if (repaired) " (自动修复)" else ""
        val warnTag = if (warnings.isNotEmpty()) " · ${warnings.size}项提示" else ""
        val saveTip = if (aiCount > 0) " · 按 W 保存AI角色" else ""
        statusBanner = "✓ AI已生成「${draft.planName}」$repairTag：${mappedCount}角色(${aiCount}新增) / ${stepCount}步骤$warnTag$saveTip"
        statusBannerIsError = !cachedValidation.isValid
        escCloseArmed = false
    }

    public fun onAiDraftFailed(message: String) {
        aiDrafting = false
        aiProgress = null
        statusBanner = "✖ AI 起草失败：$message"
        statusBannerIsError = true
    }

    public fun onAiDraftCancelled() {
        aiDrafting = false
        aiProgress = null
        statusBanner = "已取消 AI 起草，保留当前蓝图草稿"
        statusBannerIsError = false
    }

    private fun recomputeDerived() {
        cachedValidation = draft.validate(cwd, projectTrusted, fs)
        cachedFlatRows = draft.flattenAst(cachedValidation)
        if (cachedFlatRows.none { it.path == selectedAstPath }) {
            selectedAstPath = cachedFlatRows.firstOrNull()?.path ?: AstPath.ROOT
        }
        val filteredRoles = visibleRoles()
        if (selectedRoleId == null || filteredRoles.none { it.spec.id == selectedRoleId }) {
            selectedRoleId = filteredRoles.firstOrNull()?.spec?.id
        }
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
        val row = cachedFlatRows.firstOrNull { it.path == selectedAstPath } ?: return
        val rid = row.roleId ?: return
        if (rid in draft.roles) {
            selectedRoleId = rid
        }
    }

    private fun visibleRoles(): List<RoleEntry> {
        val ordered = draft.orderedRolesForDisplay()
        val q = roleFilterBuf.value.trim().lowercase()
        if (q.isEmpty()) return ordered
        return ordered.filter { entry ->
            val s = entry.spec
            q in s.id.lowercase() ||
                q in s.description.lowercase() ||
                (s.modelSpec?.lowercase()?.contains(q) == true) ||
                q in entry.source.name.lowercase()
        }
    }

    private fun isNarrowWidth(width: Int): Boolean = width < 88

    override fun invalidate() {}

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
        val cur = roles.indexOfFirst { it.spec.id == selectedRoleId }.let { if (it < 0) 0 else it }
        val next = (cur + delta + roles.size) % roles.size
        selectedRoleId = roles[next].spec.id
        escCloseArmed = false
    }

    private fun moveAstSelection(delta: Int) {
        if (cachedFlatRows.isEmpty()) return
        val cur = cachedFlatRows.indexOfFirst { it.path == selectedAstPath }.let { if (it < 0) 0 else it }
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
                statusBanner = "草稿未保存：再按一次 Esc 放弃关闭，或按 Ctrl+S 保存蓝图"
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
                onSavePlan(draft) { savedPath ->
                    markPlanSaved(savedPath = savedPath)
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
            statusBanner = "请先输入一句话需求，例如：定制godot循环开发蓝图"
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
                    banner = "已将 @$rid 插入蓝图",
                )
                focus = StudioFocus.STEPS
                narrowTab = StudioNarrowTab.STEPS
            }
            parsed == "n" -> {
                onCreateRole { created ->
                    mutateDraft(
                        transform = { d -> d.upsertRole(created) to selectedAstPath },
                        banner = "✓ 已创建角色 @${created.spec.id}",
                    )
                    selectedRoleId = created.spec.id
                }
            }
            parsed == "e" -> {
                val entry = selectedRoleId?.let { draft.roles[it] } ?: return
                onEditRole(entry) { updated ->
                    mutateDraft(
                        transform = { d -> d.upsertRole(updated) to selectedAstPath },
                        banner = "✓ 已更新角色 @${updated.spec.id}",
                    )
                    selectedRoleId = updated.spec.id
                }
            }
            parsed == "x" || parsed == "delete" -> {
                val entry = selectedRoleId?.let { draft.roles[it] } ?: return
                if (entry.source == RoleSource.BUILT_IN) {
                    statusBanner = "内置角色 @${entry.spec.id} 不可删除（可按 E 编辑另存为自定义角色）"
                    statusBannerIsError = false
                    return
                }
                onDeleteRole(entry) { deleted ->
                    if (deleted) {
                        mutateDraft(
                            transform = { d -> d.removeRole(entry.spec.id) to selectedAstPath },
                            banner = "已删除角色 @${entry.spec.id}",
                        )
                    }
                }
            }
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
                    banner = "已上移节点",
                )
            }
            parsed == "alt+down" -> {
                mutateDraft(
                    transform = { d -> d.moveNode(selectedAstPath, 1) },
                    banner = "已下移节点",
                )
            }
            parsed == "e" || parsed == "enter" -> {
                val node = draft.nodeAt(selectedAstPath) ?: return
                onEditNode(node, draft.orderedRolesForDisplay()) { updated ->
                    mutateDraft(
                        transform = { d -> d.replaceNodeAt(selectedAstPath, updated) to selectedAstPath },
                        banner = "✓ 已更新节点 ${updated.id}",
                    )
                }
            }
            parsed == "a" -> {
                val rid = selectedRoleId ?: draft.orderedRolesForDisplay().firstOrNull()?.spec?.id ?: "worker"
                mutateDraft(
                    transform = { d -> d.insertStepUsingRole(rid, selectedAstPath) },
                    banner = "已插入 @$rid 步骤",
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
                        banner = "已将步骤 ${node.id} 绑定角色改为 @$targetRole",
                    )
                } else {
                    // Wrap non-step in Repeat
                    mutateDraft(
                        transform = { d -> d.wrapInRepeat(selectedAstPath) },
                        banner = "已用 Repeat 嵌套包裹当前节点",
                    )
                }
            }
            parsed == "shift+r" || parsed == "R" -> {
                mutateDraft(
                    transform = { d -> d.wrapInRepeat(selectedAstPath) },
                    banner = "已用 Repeat 嵌套包裹当前节点",
                )
            }
            parsed == "p" -> {
                val companion = draft.roles.keys.firstOrNull { it == "auditor" }
                    ?: selectedRoleId
                    ?: draft.roles.keys.firstOrNull()
                    ?: "auditor"
                mutateDraft(
                    transform = { d -> d.wrapInParallel(selectedAstPath, companion) },
                    banner = "已添加 Parallel 并行轨道 (@$companion)",
                )
            }
            parsed == "b" -> {
                val node = draft.nodeAt(selectedAstPath)
                if (node is LoopNode.Branch) {
                    onEditNode(node, draft.orderedRolesForDisplay()) { updated ->
                        mutateDraft(
                            transform = { d -> d.replaceNodeAt(selectedAstPath, updated) to selectedAstPath },
                            banner = "✓ 已更新条件分支 ${updated.id}",
                        )
                    }
                } else {
                    val role = selectedRoleId ?: draft.roles.keys.firstOrNull() ?: "coder"
                    mutateDraft(
                        transform = { d -> d.wrapInBranch(selectedAstPath, caseVerdict = "REVISE", fallbackRoleId = role) },
                        banner = "已包裹为 Branch 条件路由 (REVISE → @$role)",
                    )
                }
            }
            parsed == "x" || parsed == "delete" || parsed == "backspace" -> {
                mutateDraft(
                    transform = { d -> d.deleteNodeAt(selectedAstPath) },
                    banner = "已删除/解包节点",
                )
            }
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

    private fun triggerBatchSaveAiRoles() {
        val unsaved = draft.unsavedAiDraftRoles()
        if (unsaved.isEmpty()) {
            statusBanner = "当前没有待保存的 AI 新增角色"
            statusBannerIsError = false
            return
        }
        onBatchSaveAiRoles(unsaved) { targetSource, savedPaths ->
            draft = draft.markRolesPersisted(savedPaths.keys, targetSource, savedPaths)
            recomputeDerived()
            statusBanner = "✓ 已批量保存 ${savedPaths.size} 个 AI 角色到 ${if (targetSource == RoleSource.PROJECT) ".pik/agents" else "~/.pik/agent/agents"}"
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
            statusBanner = "已载入模板「${loaded.planName}」"
            statusBannerIsError = false
        }
    }

    private fun performUndo() {
        val prev = history.undo(draft) ?: return
        draft = prev
        goalBuf.setValue(prev.goal)
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        statusBanner = "已撤销上一步修改"
        statusBannerIsError = false
    }

    private fun performRedo() {
        val next = history.redo(draft) ?: return
        draft = next
        goalBuf.setValue(next.goal)
        recomputeDerived()
        syncSelectedRoleToFocusedStep()
        statusBanner = "已重做修改"
        statusBannerIsError = false
    }

    private fun attemptLaunch() {
        recomputeDerived()
        if (!cachedValidation.isValid) {
            val firstErr = cachedValidation.errors.firstOrNull()
            statusBanner = "✖ 无法启动（${cachedValidation.errors.size} 项校验错误）：${firstErr?.message.orEmpty()}"
            statusBannerIsError = true
            return
        }
        val finalGoal = goalBuf.value.trim().ifEmpty { draft.goal.trim() }
        val plan = draft.copy(goal = finalGoal.ifEmpty { "Advance current workspace task" })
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

    private fun renderWide(width: Int): List<String> {
        val out = ArrayList<String>(30)

        // 1. Hero Top Strip: 一句话 AI 起草
        out.addAll(renderAiDraftHeroStrip(width))

        // Optional status banner (AI completion / warning / undo feedback)
        statusBanner?.let { msg ->
            val styled = if (statusBannerIsError) InteractiveTheme.error(msg) else InteractiveTheme.success(msg)
            out += truncateToWidth(styled, width)
        }
        out += InteractiveTheme.borderSubtle("─".repeat(width))

        // 2. Middle Split Panes (Left ~39% Roles | Vertical Hairline | Right ~61% Blueprint AST)
        val leftW = ((width * 39) / 100).coerceIn(30, 50)
        val rightW = (width - leftW - 3).coerceAtLeast(34)
        val targetViewportRows = (viewportHeightProvider() - 12).coerceIn(10, 22)
        val middleRows = targetViewportRows

        val leftLines = buildRolesPane(width = leftW, totalRows = middleRows, includeFooter = true)
        val rightLines = buildStepsPane(width = rightW, totalRows = middleRows, includeFooter = true)

        val sep = " " + InteractiveTheme.muted("│") + " "
        val rowCount = maxOf(leftLines.size, rightLines.size)
        for (i in 0 until rowCount) {
            val l = truncateToWidth(leftLines.getOrElse(i) { "" }, leftW, ellipsis = "…", pad = true)
            val r = truncateToWidth(rightLines.getOrElse(i) { "" }, rightW, ellipsis = "…", pad = true)
            out += l + sep + r
        }

        // 3. Bottom Goal + Live Validation Gate + Global Hints
        out += InteractiveTheme.borderSubtle("─".repeat(width))
        out += renderGoalRow(width)
        out += renderValidationGateRow(width)
        out += renderGlobalFooterWide(width)
        return out
    }

    private fun renderNarrow(width: Int): List<String> {
        val out = ArrayList<String>(20)
        // Compact 3-tab strip + Alt+G AI badge
        val tabs = listOf(
            StudioNarrowTab.ROLES to "1 Roles",
            StudioNarrowTab.STEPS to "2 Steps",
            StudioNarrowTab.GOAL_RUN to "3 Goal&Run",
        ).joinToString(" ") { (tab, label) ->
            if (narrowTab == tab) {
                InteractiveTheme.accentBold("[$label]")
            } else {
                InteractiveTheme.muted(" $label ")
            }
        }
        val aiTag = if (aiDrafting) {
            val sp = BRAILLE_SPINNER_FRAMES[aiSpinnerTick % BRAILLE_SPINNER_FRAMES.size]
            InteractiveTheme.accentBold("$sp AI起草中")
        } else {
            InteractiveTheme.accent("✦Alt+G起草")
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
                    InteractiveTheme.secondary("蓝图: ") + InteractiveTheme.primary("${draft.planName} (${draft.planId})"),
                    width,
                )
                out += truncateToWidth(
                    InteractiveTheme.secondary("映射: ") + InteractiveTheme.primary("${draft.usedRoleIds().size} 角色 · ${draft.stepCount()} 步骤 · ${draft.unsavedAiDraftRoles().size} AI新增"),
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
            StudioNarrowTab.ROLES -> "Enter插步 · N建 · E编 · W存AI · Tab切页 · Ctrl+Enter启 · Esc关"
            StudioNarrowTab.STEPS -> "E编 · R角色 · Shift+R循环 · P并行 · B分支 · Ctrl+Enter启 · Esc关"
            StudioNarrowTab.GOAL_RUN -> "Alt+G AI起草 · W存AI角色 · Ctrl+S存 · Ctrl+Enter启 · Esc关"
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
                LoopAiDraftPhase.REPAIRING -> "AI 自动修复中 (第${prog.attempt}轮)"
                LoopAiDraftPhase.VALIDATING -> "校验蓝图结构中"
                else -> "AI 正在定制完整角色与蓝图"
            }
            val charsText = if ((prog?.receivedChars ?: 0) > 0) " · ${prog!!.receivedChars} chars" else ""
            val rightPill = InteractiveTheme.warning("[Esc 取消]")
            val leftPart = " " + InteractiveTheme.accentBold("$sp $phaseLabel") + InteractiveTheme.secondary(charsText)
            val gap = (width - visibleWidth(leftPart) - visibleWidth(rightPill) - 1).coerceAtLeast(1)
            val row1 = leftPart + " ".repeat(gap) + rightPill + " "
            out += InteractiveTheme.fillSurface(row1, width, InteractiveTheme.current.bgSurface1)
            val promptEcho = "   需求: ${aiDraftBuf.value.trim()}"
            out += truncateToWidth(InteractiveTheme.muted(promptEcho), width)
            return out
        }

        val badge = if (focused) InteractiveTheme.accentBold("✦ 一句话起草 ") else InteractiveTheme.accent("✦ 一句话起草 ")
        val rightPill = if (focused) {
            InteractiveTheme.accent("[Enter 生成 · Ctrl+E 展开]")
        } else {
            InteractiveTheme.muted("[Alt+G 聚焦]")
        }
        val inputBudget = (width - visibleWidth(badge) - visibleWidth(rightPill) - 4).coerceAtLeast(16)
        val placeholder = "输入需求自动生成完整 Role + 蓝图，如：定制godot循环开发蓝图..."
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

    private fun buildRolesPane(width: Int, totalRows: Int, includeFooter: Boolean): List<String> {
        val out = ArrayList<String>(totalRows)
        val focused = focus == StudioFocus.ROLES
        val usedIds = draft.usedRoleIds()
        val roles = visibleRoles()
        val aiCount = draft.unsavedAiDraftRoles().size

        // Header line
        val headerLabel = if (focused) {
            InteractiveTheme.accentBold("▸ 1. ROLES")
        } else {
            InteractiveTheme.secondary("  1. ROLES")
        }
        val countInfo = InteractiveTheme.muted(" (映射${usedIds.size}/${roles.size})")
        val aiTag = if (aiCount > 0) " " + InteractiveTheme.accent("[${aiCount} AI]") else ""
        out += truncateToWidth(headerLabel + countInfo + aiTag, width)

        // Filter row (no duplicate `/ /` prefix!)
        val filterPrefix = if (roleFilterEditing) InteractiveTheme.accent("/ ") else InteractiveTheme.muted("/ ")
        val filterText = if (roleFilterEditing) {
            roleFilterBuf.renderViewport(
                maxWidth = (width - 3).coerceAtLeast(6),
                placeholder = "筛选 Role (名称/模型/来源)...",
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
        } else if (roleFilterBuf.value.isNotEmpty()) {
            InteractiveTheme.primary(truncateToWidth(roleFilterBuf.value, (width - 3).coerceAtLeast(6)))
        } else {
            InteractiveTheme.muted(truncateToWidth("筛选 Role (名称/模型/来源)...", (width - 3).coerceAtLeast(6)))
        }
        out += InteractiveTheme.fillSurface(filterPrefix + filterText, width, InteractiveTheme.current.bgSurface1)

        // Reserve space for Role Quick-Inspector (3 lines + 1 divider) and optional footer (1 line)
        val inspectorRows = 4
        val footerRows = if (includeFooter) 1 else 0
        val listRows = (totalRows - 2 - inspectorRows - footerRows).coerceAtLeast(3)

        // Build display rows including a subtle divider between mapped Blueprint roles and unreferenced library roles
        val filterActive = roleFilterBuf.value.isNotBlank()
        val displayEntries = ArrayList<RoleEntry?>(roles.size + 1)
        var insertedDivider = false
        for (entry in roles) {
            val isUsed = entry.spec.id in usedIds
            if (!filterActive && !isUsed && !insertedDivider && displayEntries.isNotEmpty()) {
                displayEntries += null // visual divider row
                insertedDivider = true
            }
            displayEntries += entry
        }

        val selectedDisplayIdx = displayEntries.indexOfFirst { it?.spec?.id == selectedRoleId }.coerceAtLeast(0)
        if (selectedDisplayIdx < roleScrollOffset) {
            roleScrollOffset = selectedDisplayIdx
        } else if (selectedDisplayIdx >= roleScrollOffset + listRows) {
            roleScrollOffset = (selectedDisplayIdx - listRows + 1).coerceAtLeast(0)
        }
        val maxScroll = (displayEntries.size - listRows).coerceAtLeast(0)
        roleScrollOffset = roleScrollOffset.coerceIn(0, maxScroll)

        for (i in 0 until listRows) {
            val item = displayEntries.getOrNull(roleScrollOffset + i)
            if (item == null) {
                if (roleScrollOffset + i < displayEntries.size) {
                    val divTitle = "── 其他可用角色 ──"
                    out += InteractiveTheme.muted(truncateToWidth(divTitle, width))
                } else {
                    out += ""
                }
                continue
            }
            val isSelected = item.spec.id == selectedRoleId
            val isUsed = item.spec.id in usedIds
            val mark = when {
                isSelected && focused -> InteractiveTheme.accent("▸")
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
            val idStyled = if (isSelected) InteractiveTheme.primary(AnsiColors.bold(item.spec.id)) else InteractiveTheme.primary(item.spec.id)
            val descPreview = item.spec.description.takeIf { it.isNotBlank() }?.let { " " + InteractiveTheme.muted(it) }.orEmpty()
            val rawLine = "$mark [$perm·$srcBadge] $idStyled$descPreview"
            out += if (isSelected) {
                InteractiveTheme.fillSurface(
                    rawLine,
                    width,
                    if (focused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                )
            } else {
                truncateToWidth(rawLine, width)
            }
        }

        // Role Quick-Inspector card (shows selected Role's model, tools, and systemPrompt preview live!)
        out += InteractiveTheme.borderSubtle("─".repeat(width))
        val activeEntry = selectedRoleId?.let { draft.roles[it] } ?: roles.firstOrNull()
        if (activeEntry != null) {
            val s = activeEntry.spec
            val model = s.modelSpec ?: "默认模型"
            val think = s.thinkingLevel?.name?.lowercase() ?: "default"
            val perm = s.cliPermission?.let(LoopRoleStore::cliPermissionWireName) ?: "default"
            out += truncateToWidth(
                InteractiveTheme.accentBold("@${s.id}") + InteractiveTheme.muted(" · $model · think:$think"),
                width,
            )
            val toolsStr = when {
                s.noTools -> "noTools"
                s.toolNames != null -> s.toolNames.joinToString(",")
                s.readOnly -> "read,grep,find,ls"
                else -> "all tools"
            }
            out += truncateToWidth(
                InteractiveTheme.secondary("工具: ") + InteractiveTheme.muted("$toolsStr · perm:$perm"),
                width,
            )
            val promptOneLine = (s.systemPrompt?.trim()?.takeIf { it.isNotEmpty() } ?: s.description)
                .replace("\r", "")
                .replace("\n", " ")
                .ifBlank { "(未配置 System Prompt，按 E 编写)" }
            out += truncateToWidth(
                InteractiveTheme.secondary("Prompt: ") + InteractiveTheme.primary(promptOneLine),
                width,
            )
        } else {
            out += InteractiveTheme.muted("(无匹配角色)")
            out += ""
            out += ""
        }

        if (includeFooter) {
            val wHint = if (aiCount > 0) " · W存AI($aiCount)" else ""
            out += InteractiveTheme.muted(truncateToWidth("Enter插步 · N建 · E编$wHint", width))
        }
        return out
    }

    private fun buildStepsPane(width: Int, totalRows: Int, includeFooter: Boolean): List<String> {
        val out = ArrayList<String>(totalRows)
        val focused = focus == StudioFocus.STEPS
        val headerLabel = if (focused) {
            InteractiveTheme.accentBold("▸ 2. STEPS 蓝图流水线")
        } else {
            InteractiveTheme.secondary("  2. STEPS 蓝图流水线")
        }
        val meta = InteractiveTheme.muted(" (${draft.planName} · ${draft.stepCount()}步)")
        out += truncateToWidth(headerLabel + meta, width)

        val inspectorRows = 3
        val footerRows = if (includeFooter) 1 else 0
        val listRows = (totalRows - 1 - inspectorRows - footerRows).coerceAtLeast(3)

        val selectedIdx = cachedFlatRows.indexOfFirst { it.path == selectedAstPath }.coerceAtLeast(0)
        if (selectedIdx < astScrollOffset) {
            astScrollOffset = selectedIdx
        } else if (selectedIdx >= astScrollOffset + listRows) {
            astScrollOffset = (selectedIdx - listRows + 1).coerceAtLeast(0)
        }
        val maxScroll = (cachedFlatRows.size - listRows).coerceAtLeast(0)
        astScrollOffset = astScrollOffset.coerceIn(0, maxScroll)

        for (i in 0 until listRows) {
            val row = cachedFlatRows.getOrNull(astScrollOffset + i)
            if (row == null) {
                out += ""
                continue
            }
            val isSelected = row.path == selectedAstPath
            val ptr = if (isSelected && focused) InteractiveTheme.accent("▸") else if (isSelected) InteractiveTheme.secondary("•") else " "
            val indent = "  ".repeat(row.depth.coerceAtMost(5))
            val formattedNode = formatAstRowSummary(row)
            val errTag = when {
                row.errorCount > 0 -> " " + InteractiveTheme.error("✖${row.errorCount}")
                row.warningCount > 0 -> " " + InteractiveTheme.warning("⚠${row.warningCount}")
                else -> ""
            }
            val line = "$ptr$indent${row.prefixLabel}$formattedNode$errTag"
            out += if (isSelected) {
                InteractiveTheme.fillSurface(
                    line,
                    width,
                    if (focused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                )
            } else {
                truncateToWidth(line, width)
            }
        }

        // Selected AST Node Quick-Inspector
        out += InteractiveTheme.borderSubtle("─".repeat(width))
        val selectedRow = cachedFlatRows.firstOrNull { it.path == selectedAstPath }
        if (selectedRow != null) {
            val (line1, line2) = describeSelectedNode(selectedRow)
            out += truncateToWidth(line1, width)
            out += truncateToWidth(line2, width)
        } else {
            out += ""
            out += ""
        }

        if (includeFooter) {
            out += InteractiveTheme.muted(truncateToWidth("E编 · R换角色 · Shift+R嵌套循环 · P并行 · B分支 · Alt↑↓移 · X删", width))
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
                    InteractiveTheme.muted("(${n.id}, ${n.steps.size}项)") + ws
            }
            is LoopNode.Parallel -> {
                InteractiveTheme.accentBold("∥ PARALLEL") +
                    InteractiveTheme.muted("(${n.id}, ${n.branches.size}轨 · ${n.workspacePolicy.name.lowercase()})") + ws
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
                    InteractiveTheme.error("@${n.roleId} [缺失!]")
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
        val nodeIssues = cachedValidation.issues.filter { it.path.startsWith(row.validatorPath) }
        val firstErr = nodeIssues.firstOrNull()
        return when (val n = row.node) {
            is LoopNode.Step -> {
                val slots = buildList {
                    if (n.readSlots.isNotEmpty()) add("读:${n.readSlots.joinToString(",")}")
                    n.writeSlot?.let { add("写:$it") }
                    n.consumeMailbox?.let { add("收:$it") }
                    n.publishToMailbox?.let { add("发:$it") }
                }.joinToString(" · ").ifEmpty { "无额外槽位/邮箱" }
                val l1 = InteractiveTheme.secondary("步骤 ${n.id} → ") + InteractiveTheme.accent("@${n.roleId}") +
                    InteractiveTheme.muted(" · $slots")
                val l2 = if (firstErr != null) {
                    InteractiveTheme.error("✖ ${firstErr.message}")
                } else {
                    val p = n.promptTemplate.replace("\n", " ").ifBlank { "(默认执行指令)" }
                    InteractiveTheme.secondary("指令: ") + InteractiveTheme.primary(p)
                }
                l1 to l2
            }
            is LoopNode.Repeat -> {
                val l1 = InteractiveTheme.accent("循环 ${n.id}") +
                    InteractiveTheme.muted(" · maxIterations=${n.guardrails?.maxIterations ?: draft.guardrails.maxIterations} · ${formatStopCondition(n.stopWhen)}")
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted("按 E 修改轮次/终止条件/触发器 · Shift+R 可继续外层嵌套循环")
                l1 to l2
            }
            is LoopNode.Parallel -> {
                val tracks = n.branches.joinToString(" ∥ ") { "${it.trackId}[${LoopStudioDraft.formatWorkspaceBadge(it.workspace) ?: "shared"}]" }
                val l1 = InteractiveTheme.accent("并行 ${n.id}") + InteractiveTheme.muted(" · join=${n.join.name}")
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted("轨道: $tracks")
                l1 to l2
            }
            is LoopNode.Branch -> {
                val casesStr = n.cases.keys.joinToString(", ").ifEmpty { "(无)" }
                val l1 = InteractiveTheme.warning("条件路由 ${n.id}") + InteractiveTheme.muted(" · cases=[$casesStr]")
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted("按 E 编辑路由选择器、增删 Verdict Case 或配置 otherwise")
                l1 to l2
            }
            is LoopNode.Sequence -> {
                val l1 = InteractiveTheme.toolBadge("顺序组 ${n.id}") + InteractiveTheme.muted(" · ${n.steps.size} 个子节点")
                val l2 = firstErr?.let { InteractiveTheme.error("✖ ${it.message}") }
                    ?: InteractiveTheme.muted("在左侧按 Enter 可直接追加新 Role 步骤到本组")
                l1 to l2
            }
        }
    }

    private fun renderGoalRow(width: Int): String {
        val focused = focus == StudioFocus.GOAL
        val label = if (focused) InteractiveTheme.accentBold("▸ Goal ") else InteractiveTheme.secondary("  Goal ")
        val budget = (width - visibleWidth(label) - 2).coerceAtLeast(10)
        val field = if (focused) {
            goalBuf.renderViewport(
                maxWidth = budget,
                placeholder = "输入或编辑本轮 Loop 目标（AI 起草时会自动填入）...",
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            )
        } else {
            val raw = goalBuf.value.ifEmpty { "(按 G 编辑任务目标，AI 起草后会自动填充)" }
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
            val warnText = if (warns.isNotEmpty()) " · " + InteractiveTheme.warning("⚠ ${warns.size} 警告") else ""
            InteractiveTheme.success("  ✓ 校验通过") +
                InteractiveTheme.muted(" · ${draft.usedRoleIds().size} 角色已映射 · ${draft.stepCount()} 步骤 · 可直接启动") +
                warnText
        } else {
            InteractiveTheme.error("  ✖ 校验阻断 (${errs.size} 错误): ${errs.first().path} — ${errs.first().message}")
        }
        return truncateToWidth(text, width)
    }

    private fun renderGlobalFooterWide(width: Int): String {
        val aiCount = draft.unsavedAiDraftRoles().size
        val wSegment = if (aiCount > 0) " · W 保存AI角色($aiCount)" else ""
        val hint = "Alt+G AI起草 · Tab 切栏$wSegment · T 载入模板 · U 撤销 · Ctrl+S 保存JSON · Ctrl+Enter 启动 · Esc 关闭"
        return InteractiveTheme.muted(truncateToWidth(hint, width))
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
