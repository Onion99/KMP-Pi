package dev.pik.coding.modes.interactive.loop

import dev.pik.coding.i18n.S
import dev.pik.coding.loop.BranchSelector
import dev.pik.coding.loop.JoinPolicy
import dev.pik.coding.loop.LoopGuardrails
import dev.pik.coding.loop.LoopNode
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.ParallelBranch
import dev.pik.coding.loop.ParallelWorkspacePolicy
import dev.pik.coding.loop.RoleEntry
import dev.pik.coding.loop.SessionPolicy
import dev.pik.coding.loop.StepErrorPolicy
import dev.pik.coding.loop.StepVerifierSpec
import dev.pik.coding.loop.StopCondition
import dev.pik.coding.loop.TriggerPolicy
import dev.pik.coding.loop.WorkspaceBinding
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

/**
 * Interactive editor modal for every recursive [LoopNode] kind:
 * - [LoopNode.Step]: role binding, promptTemplate (with Ctrl+E multiline), sessionPolicy, verifier, slots, mailbox, approval, onError
 * - [LoopNode.Repeat]: maxIterations, stopWhen (VerdictEquals / VerdictIn / BlackboardEquals / CommandExitZero / Never), trigger, closeMailboxesOnExit
 * - [LoopNode.Sequence]: stopOnVerdicts
 * - [LoopNode.Parallel]: join policy, workspace policy, per-branch workspace binding cycler
 * - [LoopNode.Branch]: selector (LastVerdict / BlackboardKey / LastVerifierPassed), dynamic cases CRUD (`A` add / `D` delete), `O` toggle otherwise
 */
public class LoopNodeEditorModal(
    private val initialNode: LoopNode,
    private val availableRoles: List<RoleEntry>,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onEditPromptMultiline: ((current: String, apply: (String) -> Unit) -> Unit)? = null,
    private val onSave: (LoopNode) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private val roleIds: List<String> = availableRoles.map { it.spec.id }.ifEmpty { listOf("coder") }
    private val idBuf = SingleLineTextBuffer(initialNode.id)
    private var errorMessage: String? = null
    private var activeIdx: Int = 0

    // Step state
    private var stepRoleId: String = (initialNode as? LoopNode.Step)?.roleId ?: roleIds.first()
    private var stepFullPrompt: String = (initialNode as? LoopNode.Step)?.promptTemplate.orEmpty()
    private val stepPromptBuf = SingleLineTextBuffer(stepFullPrompt.replace("\r", "").replace("\n", " ↵ "))
    private var stepReuseRole: Boolean = (initialNode as? LoopNode.Step)?.sessionPolicy is SessionPolicy.ReuseRole
    private val stepVerifierCmdBuf = SingleLineTextBuffer((initialNode as? LoopNode.Step)?.verifier?.command.orEmpty())
    private val stepVerifierVerdictsBuf = SingleLineTextBuffer(
        (initialNode as? LoopNode.Step)?.verifier?.runOnlyOnVerdicts?.joinToString(", ").orEmpty(),
    )
    private val stepReadSlotsBuf = SingleLineTextBuffer((initialNode as? LoopNode.Step)?.readSlots?.joinToString(", ").orEmpty())
    private val stepWriteSlotBuf = SingleLineTextBuffer((initialNode as? LoopNode.Step)?.writeSlot.orEmpty())
    private val stepConsumeMbBuf = SingleLineTextBuffer((initialNode as? LoopNode.Step)?.consumeMailbox.orEmpty())
    private val stepPublishMbBuf = SingleLineTextBuffer((initialNode as? LoopNode.Step)?.publishToMailbox.orEmpty())
    private var stepApproval: Boolean = (initialNode as? LoopNode.Step)?.requireHumanApproval ?: false
    private var stepOnError: StepErrorPolicy = (initialNode as? LoopNode.Step)?.onError ?: StepErrorPolicy.RETRY_THEN_PAUSE

    // Repeat state
    private enum class StopKind(val label: String) {
        VERDICT_EQUALS("verdict_equals"),
        VERDICT_IN("verdict_in"),
        BLACKBOARD_EQUALS("blackboard_equals"),
        COMMAND_EXIT_ZERO("command_exit_zero"),
        NEVER("never"),
        COMPOSITE_PRESERVED("composite (preserved)"),
    }

    private val preservedCompositeStop: StopCondition? = when (val s = (initialNode as? LoopNode.Repeat)?.stopWhen) {
        is StopCondition.AllOf, is StopCondition.AnyOf, is StopCondition.Not -> s
        else -> null
    }

    private enum class TriggerKind(val label: String) {
        IMMEDIATE("immediate"),
        COOLDOWN("cooldown"),
        INTERVAL("interval"),
        ON_MAILBOX("on_mailbox"),
    }

    private val repeatMaxIterBuf = SingleLineTextBuffer(
        ((initialNode as? LoopNode.Repeat)?.guardrails?.maxIterations ?: 8).toString(),
    )
    private var repeatStopKind: StopKind = when ((initialNode as? LoopNode.Repeat)?.stopWhen) {
        is StopCondition.VerdictEquals -> StopKind.VERDICT_EQUALS
        is StopCondition.VerdictIn -> StopKind.VERDICT_IN
        is StopCondition.BlackboardEquals -> StopKind.BLACKBOARD_EQUALS
        is StopCondition.CommandExitZero -> StopKind.COMMAND_EXIT_ZERO
        is StopCondition.AllOf, is StopCondition.AnyOf, is StopCondition.Not -> StopKind.COMPOSITE_PRESERVED
        else -> StopKind.NEVER
    }
    private val repeatStopArg1Buf = SingleLineTextBuffer(
        when (val s = (initialNode as? LoopNode.Repeat)?.stopWhen) {
            is StopCondition.VerdictEquals -> s.verdict
            is StopCondition.VerdictIn -> s.verdicts.joinToString(", ")
            is StopCondition.BlackboardEquals -> s.key
            is StopCondition.CommandExitZero -> s.command
            else -> ""
        },
    )
    private val repeatStopArg2Buf = SingleLineTextBuffer(
        when (val s = (initialNode as? LoopNode.Repeat)?.stopWhen) {
            is StopCondition.VerdictEquals -> s.fromStepId.orEmpty()
            is StopCondition.VerdictIn -> s.fromStepId.orEmpty()
            is StopCondition.BlackboardEquals -> s.expected
            else -> ""
        },
    )
    private var repeatTriggerKind: TriggerKind = when ((initialNode as? LoopNode.Repeat)?.trigger) {
        is TriggerPolicy.Cooldown -> TriggerKind.COOLDOWN
        is TriggerPolicy.Interval -> TriggerKind.INTERVAL
        is TriggerPolicy.OnMailbox -> TriggerKind.ON_MAILBOX
        else -> TriggerKind.IMMEDIATE
    }
    private val repeatTriggerArgBuf = SingleLineTextBuffer(
        when (val t = (initialNode as? LoopNode.Repeat)?.trigger) {
            is TriggerPolicy.Cooldown -> t.delayMs.toString()
            is TriggerPolicy.Interval -> t.intervalMs.toString()
            is TriggerPolicy.OnMailbox -> t.channel
            else -> ""
        },
    )
    private val repeatCloseMbBuf = SingleLineTextBuffer(
        (initialNode as? LoopNode.Repeat)?.closeMailboxesOnExit?.joinToString(", ").orEmpty(),
    )

    // Sequence state
    private val seqStopVerdictsBuf = SingleLineTextBuffer(
        (initialNode as? LoopNode.Sequence)?.stopOnVerdicts?.joinToString(", ").orEmpty(),
    )

    // Parallel state
    private var parallelJoin: JoinPolicy = (initialNode as? LoopNode.Parallel)?.join ?: JoinPolicy.WAIT_ALL
    private var parallelWsPolicy: ParallelWorkspacePolicy =
        (initialNode as? LoopNode.Parallel)?.workspacePolicy ?: ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER
    private val parallelBranches: MutableList<ParallelBranch> =
        ((initialNode as? LoopNode.Parallel)?.branches ?: emptyList()).toMutableList()

    // Branch state
    private enum class SelectorKind(val label: String) {
        LAST_VERDICT("last_verdict"),
        BLACKBOARD("blackboard"),
        LAST_VERIFIER_PASSED("last_verifier_passed"),
    }

    private var branchSelectorKind: SelectorKind = when ((initialNode as? LoopNode.Branch)?.selector) {
        is BranchSelector.BlackboardKey -> SelectorKind.BLACKBOARD
        is BranchSelector.LastVerifierPassed -> SelectorKind.LAST_VERIFIER_PASSED
        else -> SelectorKind.LAST_VERDICT
    }
    private val branchSelectorArgBuf = SingleLineTextBuffer(
        when (val sel = (initialNode as? LoopNode.Branch)?.selector) {
            is BranchSelector.LastVerdict -> sel.stepId.orEmpty()
            is BranchSelector.BlackboardKey -> sel.key
            is BranchSelector.LastVerifierPassed -> sel.stepId.orEmpty()
            else -> ""
        },
    )
    private val branchCases: LinkedHashMap<String, LoopNode> = LinkedHashMap(
        (initialNode as? LoopNode.Branch)?.cases ?: emptyMap(),
    )
    private var branchOtherwise: LoopNode? = (initialNode as? LoopNode.Branch)?.otherwise
    private val branchNewKeyBuf = SingleLineTextBuffer("REVISE")
    private var branchNewRoleId: String = roleIds.first()
    private var branchCaseSelectedIdx: Int = 0

    private fun fieldCount(): Int = when (initialNode) {
        is LoopNode.Step -> 12
        is LoopNode.Repeat -> 8
        is LoopNode.Sequence -> 2
        is LoopNode.Parallel -> 3 + parallelBranches.size
        is LoopNode.Branch -> 6 + branchCases.size
    }

    override fun invalidate() {}

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean = when (event.kind) {
        MouseEventKind.WHEEL_UP -> {
            moveFocus(-1)
            true
        }
        MouseEventKind.WHEEL_DOWN -> {
            moveFocus(1)
            true
        }
        else -> false
    }

    private fun moveFocus(delta: Int) {
        val count = fieldCount().coerceAtLeast(1)
        activeIdx = (activeIdx + delta + count) % count
        errorMessage = null
    }

    override fun handleInput(data: String) {
        if (isKeyRelease(data)) return
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        when {
            parsed == "escape" || parsed == "ctrl+c" -> {
                onCancel()
                return
            }
            parsed == "ctrl+s" || parsed == "alt+enter" || parsed == "ctrl+enter" -> {
                attemptSave()
                return
            }
            parsed == "ctrl+e" && initialNode is LoopNode.Step && onEditPromptMultiline != null -> {
                onEditPromptMultiline.invoke(stepFullPrompt) { updated ->
                    stepFullPrompt = updated
                    stepPromptBuf.setValue(updated.replace("\r", "").replace("\n", " ↵ "))
                }
                return
            }
            parsed == "up" || parsed == "shift+tab" || "tui.select.up" in actions -> {
                moveFocus(-1)
                return
            }
            parsed == "down" || parsed == "tab" || "tui.select.down" in actions -> {
                moveFocus(1)
                return
            }
        }

        when (initialNode) {
            is LoopNode.Step -> handleStepInput(data, parsed)
            is LoopNode.Repeat -> handleRepeatInput(data, parsed)
            is LoopNode.Sequence -> handleSequenceInput(data, parsed)
            is LoopNode.Parallel -> handleParallelInput(data, parsed)
            is LoopNode.Branch -> handleBranchInput(data, parsed)
        }
    }

    private fun handleStepInput(data: String, parsed: String?) {
        if (parsed == "enter") {
            if (activeIdx == 2 && onEditPromptMultiline != null) {
                onEditPromptMultiline.invoke(stepFullPrompt) { updated ->
                    stepFullPrompt = updated
                    stepPromptBuf.setValue(updated.replace("\r", "").replace("\n", " ↵ "))
                }
                return
            }
            moveFocus(1)
            return
        }
        when (activeIdx) {
            0 -> idBuf.handleEditInput(data, keybindings)
            1 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val idx = roleIds.indexOf(stepRoleId).let { if (it < 0) 0 else it }
                val delta = if (parsed == "left") -1 else 1
                stepRoleId = roleIds[(idx + delta + roleIds.size) % roleIds.size]
            }
            2 -> if (stepPromptBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                stepFullPrompt = stepPromptBuf.value.replace(" ↵ ", "\n")
            }
            3 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                stepReuseRole = !stepReuseRole
            }
            4 -> stepVerifierCmdBuf.handleEditInput(data, keybindings)
            5 -> stepVerifierVerdictsBuf.handleEditInput(data, keybindings)
            6 -> stepReadSlotsBuf.handleEditInput(data, keybindings)
            7 -> stepWriteSlotBuf.handleEditInput(data, keybindings)
            8 -> stepConsumeMbBuf.handleEditInput(data, keybindings)
            9 -> stepPublishMbBuf.handleEditInput(data, keybindings)
            10 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                stepApproval = !stepApproval
            }
            11 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val entries = StepErrorPolicy.entries
                val idx = entries.indexOf(stepOnError)
                val delta = if (parsed == "left") -1 else 1
                stepOnError = entries[(idx + delta + entries.size) % entries.size]
            }
        }
    }

    private fun handleRepeatInput(data: String, parsed: String?) {
        if (parsed == "enter") {
            moveFocus(1)
            return
        }
        when (activeIdx) {
            0 -> idBuf.handleEditInput(data, keybindings)
            1 -> repeatMaxIterBuf.handleEditInput(data, keybindings)
            2 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val kinds = if (preservedCompositeStop != null) {
                    StopKind.entries
                } else {
                    StopKind.entries.filter { it != StopKind.COMPOSITE_PRESERVED }
                }
                val idx = kinds.indexOf(repeatStopKind).coerceAtLeast(0)
                val delta = if (parsed == "left") -1 else 1
                repeatStopKind = kinds[(idx + delta + kinds.size) % kinds.size]
            }
            3 -> repeatStopArg1Buf.handleEditInput(data, keybindings)
            4 -> repeatStopArg2Buf.handleEditInput(data, keybindings)
            5 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val kinds = TriggerKind.entries
                val idx = kinds.indexOf(repeatTriggerKind)
                val delta = if (parsed == "left") -1 else 1
                repeatTriggerKind = kinds[(idx + delta + kinds.size) % kinds.size]
            }
            6 -> repeatTriggerArgBuf.handleEditInput(data, keybindings)
            7 -> repeatCloseMbBuf.handleEditInput(data, keybindings)
        }
    }

    private fun handleSequenceInput(data: String, parsed: String?) {
        if (parsed == "enter") {
            moveFocus(1)
            return
        }
        when (activeIdx) {
            0 -> idBuf.handleEditInput(data, keybindings)
            1 -> seqStopVerdictsBuf.handleEditInput(data, keybindings)
        }
    }

    private fun handleParallelInput(data: String, parsed: String?) {
        if (parsed == "enter") {
            moveFocus(1)
            return
        }
        when (activeIdx) {
            0 -> idBuf.handleEditInput(data, keybindings)
            1 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val entries = JoinPolicy.entries
                val idx = entries.indexOf(parallelJoin)
                val delta = if (parsed == "left") -1 else 1
                parallelJoin = entries[(idx + delta + entries.size) % entries.size]
            }
            2 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val entries = ParallelWorkspacePolicy.entries
                val idx = entries.indexOf(parallelWsPolicy)
                val delta = if (parsed == "left") -1 else 1
                parallelWsPolicy = entries[(idx + delta + entries.size) % entries.size]
            }
            else -> {
                val bIdx = activeIdx - 3
                if (bIdx in parallelBranches.indices && (parsed == "left" || parsed == "right" || parsed == "space")) {
                    val b = parallelBranches[bIdx]
                    val otherTrack = parallelBranches.firstOrNull { it.trackId != b.trackId }?.trackId
                    val options = buildList<WorkspaceBinding?> {
                        add(WorkspaceBinding.SharedCwd)
                        add(WorkspaceBinding.ReadOnlyCwd)
                        add(WorkspaceBinding.GitWorktree())
                        if (otherTrack != null) {
                            add(WorkspaceBinding.FollowTrack(targetTrackId = otherTrack, readOnly = true))
                        }
                    }
                    val curIdx = options.indexOfFirst { sameWsKind(it, b.workspace) }.let { if (it < 0) 0 else it }
                    val delta = if (parsed == "left") -1 else 1
                    parallelBranches[bIdx] = b.copy(workspace = options[(curIdx + delta + options.size) % options.size])
                }
            }
        }
    }

    private fun handleBranchInput(data: String, parsed: String?) {
        val caseKeys = branchCases.keys.toList()
        val addRowIdx = 3 + caseKeys.size
        val addRoleRowIdx = addRowIdx + 1
        val otherwiseRowIdx = addRowIdx + 2

        when (activeIdx) {
            0 -> if (parsed == "enter") moveFocus(1) else idBuf.handleEditInput(data, keybindings)
            1 -> if (parsed == "left" || parsed == "right" || parsed == "space") {
                val kinds = SelectorKind.entries
                val idx = kinds.indexOf(branchSelectorKind)
                val delta = if (parsed == "left") -1 else 1
                branchSelectorKind = kinds[(idx + delta + kinds.size) % kinds.size]
            } else if (parsed == "enter") {
                moveFocus(1)
            }
            2 -> if (parsed == "enter") moveFocus(1) else branchSelectorArgBuf.handleEditInput(data, keybindings)
            in 3 until addRowIdx -> {
                val cIdx = activeIdx - 3
                val key = caseKeys.getOrNull(cIdx) ?: return
                if (parsed == "d" || parsed == "delete" || parsed == "backspace") {
                    branchCases.remove(key)
                    activeIdx = activeIdx.coerceAtMost((fieldCount() - 1).coerceAtLeast(0))
                }
            }
            addRowIdx -> {
                if (parsed == "enter") {
                    addNewBranchCase()
                } else {
                    branchNewKeyBuf.handleEditInput(data, keybindings)
                }
            }
            addRoleRowIdx -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    val idx = roleIds.indexOf(branchNewRoleId).let { if (it < 0) 0 else it }
                    val delta = if (parsed == "left") -1 else 1
                    branchNewRoleId = roleIds[(idx + delta + roleIds.size) % roleIds.size]
                } else if (parsed == "enter") {
                    addNewBranchCase()
                }
            }
            otherwiseRowIdx -> {
                if (parsed == "left" || parsed == "right" || parsed == "space" || parsed == "enter") {
                    branchOtherwise = if (branchOtherwise != null) {
                        null
                    } else {
                        LoopNode.Step(
                            id = "${idBuf.value.trim().ifEmpty { "branch" }}-otherwise",
                            roleId = branchNewRoleId,
                            promptTemplate = S.loopDefaultBranchOtherwisePrompt,
                        )
                    }
                }
            }
        }
    }

    private fun addNewBranchCase() {
        val verdict = branchNewKeyBuf.value.trim()
        if (verdict.isEmpty()) {
            errorMessage = S.nodeErrEmptyVerdict
            return
        }
        val safeKey = verdict.lowercase().replace(Regex("[^a-z0-9._-]"), "-").trim('-').ifEmpty { "case" }
        var stepId = "step-$branchNewRoleId-$safeKey"
        val existingIds = branchCases.values.map { it.id }.toSet()
        var n = 2
        while (stepId in existingIds) {
            stepId = "step-$branchNewRoleId-$safeKey-$n"
            n++
        }
        branchCases[verdict] = LoopNode.Step(
            id = stepId,
            roleId = branchNewRoleId,
            promptTemplate = S.loopDefaultBranchCasePrompt(verdict, branchNewRoleId),
        )
        errorMessage = null
        branchCaseSelectedIdx = branchCases.size - 1
    }

    private fun attemptSave() {
        val cleanId = idBuf.value.trim()
        if (!LoopRoleStore.isValidSafeId(cleanId)) {
            errorMessage = S.nodeErrInvalidId
            activeIdx = 0
            return
        }

        val updated: LoopNode = when (initialNode) {
            is LoopNode.Step -> {
                val cmd = stepVerifierCmdBuf.value.trim().takeIf { it.isNotEmpty() }
                val verdicts = splitCsv(stepVerifierVerdictsBuf.value)
                val preservedReuse = (initialNode.sessionPolicy as? SessionPolicy.ReuseRole) ?: SessionPolicy.ReuseRole()
                val preservedVerifier = initialNode.verifier
                initialNode.copy(
                    id = cleanId,
                    roleId = stepRoleId,
                    promptTemplate = stepFullPrompt.trim(),
                    sessionPolicy = if (stepReuseRole) preservedReuse else SessionPolicy.Fresh,
                    verifier = cmd?.let {
                        if (preservedVerifier != null) {
                            preservedVerifier.copy(command = it, runOnlyOnVerdicts = verdicts)
                        } else {
                            StepVerifierSpec(command = it, runOnlyOnVerdicts = verdicts)
                        }
                    },
                    readSlots = splitCsv(stepReadSlotsBuf.value),
                    writeSlot = stepWriteSlotBuf.value.trim().takeIf { it.isNotEmpty() },
                    consumeMailbox = stepConsumeMbBuf.value.trim().takeIf { it.isNotEmpty() },
                    publishToMailbox = stepPublishMbBuf.value.trim().takeIf { it.isNotEmpty() },
                    requireHumanApproval = stepApproval,
                    onError = stepOnError,
                )
            }
            is LoopNode.Repeat -> {
                val maxIter = repeatMaxIterBuf.value.trim().toIntOrNull()
                if (maxIter == null || maxIter <= 0) {
                    errorMessage = S.nodeErrMaxIterPositive
                    activeIdx = 1
                    return
                }
                val prevStop = initialNode.stopWhen
                val stopWhen: StopCondition = when (repeatStopKind) {
                    StopKind.VERDICT_EQUALS -> StopCondition.VerdictEquals(
                        verdict = repeatStopArg1Buf.value.trim().ifEmpty { "DONE" },
                        fromStepId = repeatStopArg2Buf.value.trim().takeIf { it.isNotEmpty() },
                    )
                    StopKind.VERDICT_IN -> StopCondition.VerdictIn(
                        verdicts = splitCsv(repeatStopArg1Buf.value).ifEmpty { listOf("APPROVED", "DONE") },
                        fromStepId = repeatStopArg2Buf.value.trim().takeIf { it.isNotEmpty() },
                    )
                    StopKind.BLACKBOARD_EQUALS -> StopCondition.BlackboardEquals(
                        key = repeatStopArg1Buf.value.trim().ifEmpty { "status" },
                        expected = repeatStopArg2Buf.value.trim().ifEmpty { "done" },
                    )
                    StopKind.COMMAND_EXIT_ZERO -> {
                        val cmdText = repeatStopArg1Buf.value.trim().ifEmpty { "echo ok" }
                        if (prevStop is StopCondition.CommandExitZero) {
                            prevStop.copy(command = cmdText)
                        } else {
                            StopCondition.CommandExitZero(command = cmdText)
                        }
                    }
                    StopKind.COMPOSITE_PRESERVED -> preservedCompositeStop ?: prevStop
                    StopKind.NEVER -> StopCondition.Never
                }
                val prevTrigger = initialNode.trigger
                val trigger: TriggerPolicy = when (repeatTriggerKind) {
                    TriggerKind.IMMEDIATE -> TriggerPolicy.Immediate
                    TriggerKind.COOLDOWN -> TriggerPolicy.Cooldown(
                        delayMs = (repeatTriggerArgBuf.value.trim().toLongOrNull() ?: 3_000L).coerceAtLeast(100L),
                    )
                    TriggerKind.INTERVAL -> TriggerPolicy.Interval(
                        intervalMs = (repeatTriggerArgBuf.value.trim().toLongOrNull() ?: 10_000L).coerceAtLeast(100L),
                    )
                    TriggerKind.ON_MAILBOX -> {
                        val ch = repeatTriggerArgBuf.value.trim().ifEmpty { "default" }
                        if (prevTrigger is TriggerPolicy.OnMailbox) {
                            prevTrigger.copy(channel = ch)
                        } else {
                            TriggerPolicy.OnMailbox(channel = ch)
                        }
                    }
                }
                val baseGuard = initialNode.guardrails ?: LoopGuardrails()
                initialNode.copy(
                    id = cleanId,
                    trigger = trigger,
                    stopWhen = stopWhen,
                    guardrails = baseGuard.copy(maxIterations = maxIter),
                    closeMailboxesOnExit = splitCsv(repeatCloseMbBuf.value),
                )
            }
            is LoopNode.Sequence -> initialNode.copy(
                id = cleanId,
                stopOnVerdicts = splitCsv(seqStopVerdictsBuf.value),
            )
            is LoopNode.Parallel -> initialNode.copy(
                id = cleanId,
                join = parallelJoin,
                workspacePolicy = parallelWsPolicy,
                branches = parallelBranches.toList(),
            )
            is LoopNode.Branch -> {
                if (branchCases.isEmpty() && branchOtherwise == null) {
                    errorMessage = S.nodeErrBranchNeedsCase
                    return
                }
                val sel: BranchSelector = when (branchSelectorKind) {
                    SelectorKind.LAST_VERDICT -> BranchSelector.LastVerdict(
                        stepId = branchSelectorArgBuf.value.trim().takeIf { it.isNotEmpty() },
                    )
                    SelectorKind.BLACKBOARD -> BranchSelector.BlackboardKey(
                        key = branchSelectorArgBuf.value.trim().ifEmpty { "route" },
                    )
                    SelectorKind.LAST_VERIFIER_PASSED -> BranchSelector.LastVerifierPassed(
                        stepId = branchSelectorArgBuf.value.trim().takeIf { it.isNotEmpty() },
                    )
                }
                initialNode.copy(
                    id = cleanId,
                    selector = sel,
                    cases = LinkedHashMap(branchCases),
                    otherwise = branchOtherwise,
                )
            }
        }
        onSave(updated)
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(36)
        val labelW = 16
        val valW = (safeW - labelW - 5).coerceAtLeast(10)
        val out = ArrayList<String>(18)

        fun padLabel(text: String, targetW: Int): String {
            val pad = (targetW - visibleWidth(text)).coerceAtLeast(0)
            return text + " ".repeat(pad)
        }

        fun row(idx: Int, label: String, value: String): String {
            val focused = activeIdx == idx
            val ptr = if (focused) InteractiveTheme.accent("▸ ") else "  "
            val padded = padLabel(label, labelW)
            val lbl = if (focused) InteractiveTheme.accentBold(padded) else InteractiveTheme.secondary(padded)
            val line = "$ptr$lbl $value"
            return if (focused) {
                InteractiveTheme.fillSurface(line, safeW, InteractiveTheme.current.bgSelected)
            } else {
                truncateToWidth(line, safeW)
            }
        }

        fun bufVal(idx: Int, buf: SingleLineTextBuffer, placeholder: String): String =
            if (activeIdx == idx) {
                buf.renderViewport(
                    maxWidth = valW,
                    placeholder = placeholder,
                    valueStyle = InteractiveTheme::primary,
                    placeholderStyle = InteractiveTheme::muted,
                    mutedStyle = InteractiveTheme::muted,
                )
            } else {
                val raw = buf.value.ifEmpty { placeholder }
                val styled = if (buf.value.isEmpty()) InteractiveTheme.muted(raw) else InteractiveTheme.primary(raw)
                truncateToWidth(styled, valW)
            }

        when (initialNode) {
            is LoopNode.Step -> {
                val roleObj = availableRoles.firstOrNull { it.spec.id == stepRoleId }
                val roBadge = if (roleObj?.spec?.readOnly == true) InteractiveTheme.toolBadge("[RO]") else InteractiveTheme.success("[RW]")
                out += row(0, "Step ID", bufVal(0, idBuf, S.nodeStepIdPlaceholder))
                out += row(1, S.nodeStepRoleLabel, InteractiveTheme.accent("◂ @$stepRoleId ▸") + " $roBadge")
                val pLines = if (stepFullPrompt.isBlank()) 0 else stepFullPrompt.lines().size
                val suffix = if (onEditPromptMultiline != null) S.nodeStepPromptLines(pLines) else ""
                val suffixCols = visibleWidth(suffix)
                val pText = if (activeIdx == 2) {
                    stepPromptBuf.renderViewport((valW - suffixCols).coerceAtLeast(8), S.nodeStepPromptPlaceholder, InteractiveTheme::primary, InteractiveTheme::muted, InteractiveTheme::muted)
                } else {
                    val preview = stepFullPrompt.trim().replace("\r", "").replace("\n", " ↵ ")
                    val styled = if (preview.isEmpty()) {
                        InteractiveTheme.muted(S.nodeStepPromptInheritPreview)
                    } else {
                        InteractiveTheme.primary(preview)
                    }
                    truncateToWidth(styled, (valW - suffixCols).coerceAtLeast(8))
                }
                out += row(2, S.nodeStepPromptLabel, pText + InteractiveTheme.muted(suffix))
                out += row(3, S.nodeStepSessionLabel, InteractiveTheme.primary("◂ ${if (stepReuseRole) S.nodeStepSessionReuse else S.nodeStepSessionFresh} ▸"))
                out += row(4, S.nodeStepVerifierCmdLabel, bufVal(4, stepVerifierCmdBuf, S.nodeStepVerifierCmdPlaceholder))
                out += row(5, S.nodeStepVerifierVerdictsLabel, bufVal(5, stepVerifierVerdictsBuf, S.nodeStepVerifierVerdictsPlaceholder))
                out += row(6, S.nodeStepReadSlotsLabel, bufVal(6, stepReadSlotsBuf, S.nodeStepReadSlotsPlaceholder))
                out += row(7, S.nodeStepWriteSlotLabel, bufVal(7, stepWriteSlotBuf, S.nodeStepWriteSlotPlaceholder))
                out += row(8, S.nodeStepConsumeMbLabel, bufVal(8, stepConsumeMbBuf, S.nodeStepChannelPlaceholder))
                out += row(9, S.nodeStepPublishMbLabel, bufVal(9, stepPublishMbBuf, S.nodeStepChannelPlaceholder))
                out += row(10, S.nodeStepApprovalLabel, InteractiveTheme.primary("◂ ${if (stepApproval) S.nodeStepApprovalTrue else "false"} ▸"))
                out += row(11, S.nodeStepOnErrorLabel, InteractiveTheme.primary("◂ ${stepOnError.name} ▸"))
            }
            is LoopNode.Repeat -> {
                out += row(0, "Repeat ID", bufVal(0, idBuf, S.nodeRepeatIdPlaceholder))
                out += row(1, S.nodeRepeatMaxIterLabel, bufVal(1, repeatMaxIterBuf, "8"))
                out += row(2, S.nodeRepeatStopKindLabel, InteractiveTheme.accent("◂ ${repeatStopKind.label} ▸"))
                val arg1Label = when (repeatStopKind) {
                    StopKind.VERDICT_EQUALS -> S.nodeRepeatTargetVerdict
                    StopKind.VERDICT_IN -> S.nodeRepeatTargetVerdicts
                    StopKind.BLACKBOARD_EQUALS -> "Blackboard Key"
                    StopKind.COMMAND_EXIT_ZERO -> S.nodeRepeatCheckCommand
                    StopKind.NEVER, StopKind.COMPOSITE_PRESERVED -> S.nodeRepeatNoArgs
                }
                val arg2Label = when (repeatStopKind) {
                    StopKind.VERDICT_EQUALS, StopKind.VERDICT_IN -> S.nodeRepeatSourceStep
                    StopKind.BLACKBOARD_EQUALS -> S.nodeRepeatExpectedValue
                    else -> S.nodeRepeatOptional
                }
                out += row(3, arg1Label, bufVal(3, repeatStopArg1Buf, "DONE / APPROVED"))
                out += row(4, arg2Label, bufVal(4, repeatStopArg2Buf, S.nodeRepeatSourceStepPlaceholder))
                out += row(5, S.nodeRepeatTriggerKindLabel, InteractiveTheme.accent("◂ ${repeatTriggerKind.label} ▸"))
                val trigHint = when (repeatTriggerKind) {
                    TriggerKind.COOLDOWN, TriggerKind.INTERVAL -> S.nodeRepeatTriggerMsHint
                    TriggerKind.ON_MAILBOX -> S.nodeRepeatTriggerMailHint
                    TriggerKind.IMMEDIATE -> S.nodeRepeatNoArgs
                }
                out += row(6, S.nodeRepeatTriggerArgLabel, bufVal(6, repeatTriggerArgBuf, trigHint))
                out += row(7, S.nodeRepeatCloseMbLabel, bufVal(7, repeatCloseMbBuf, S.nodeRepeatCloseMbPlaceholder))
            }
            is LoopNode.Sequence -> {
                out += row(0, "Sequence ID", bufVal(0, idBuf, S.nodeSeqIdPlaceholder))
                out += row(1, S.nodeSeqStopVerdictsLabel, bufVal(1, seqStopVerdictsBuf, S.nodeSeqStopVerdictsPlaceholder))
            }
            is LoopNode.Parallel -> {
                out += row(0, "Parallel ID", bufVal(0, idBuf, S.nodeParallelIdPlaceholder))
                out += row(1, S.nodeParallelJoinLabel, InteractiveTheme.accent("◂ ${parallelJoin.name} ▸"))
                out += row(2, S.nodeParallelWsPolicyLabel, InteractiveTheme.accent("◂ ${parallelWsPolicy.name} ▸"))
                parallelBranches.forEachIndexed { i, br ->
                    val ws = formatWorkspace(br.workspace)
                    out += row(3 + i, S.nodeParallelTrackLabel(br.trackId), InteractiveTheme.primary("◂ $ws ▸"))
                }
            }
            is LoopNode.Branch -> {
                out += row(0, "Branch ID", bufVal(0, idBuf, S.nodeBranchIdPlaceholder))
                out += row(1, S.nodeBranchSelectorLabel, InteractiveTheme.accent("◂ ${branchSelectorKind.label} ▸"))
                val selHint = if (branchSelectorKind == SelectorKind.BLACKBOARD) S.nodeBranchSelectorBbHint else S.nodeBranchSelectorStepHint
                out += row(2, S.nodeBranchSelectorArgLabel, bufVal(2, branchSelectorArgBuf, selHint))
                val caseKeys = branchCases.keys.toList()
                caseKeys.forEachIndexed { i, k ->
                    val target = branchCases[k]
                    val targetLabel = when (target) {
                        is LoopNode.Step -> "@${target.roleId} (${target.id})"
                        null -> S.emptyTag
                        else -> "${target::class.simpleName} (${target.id})"
                    }
                    out += row(3 + i, "case [$k]", InteractiveTheme.primary("→ $targetLabel ") + InteractiveTheme.muted(S.nodeBranchDeleteHint))
                }
                val addIdx = 3 + caseKeys.size
                out += row(addIdx, S.nodeBranchAddKeyLabel, bufVal(addIdx, branchNewKeyBuf, S.nodeBranchAddKeyPlaceholder))
                out += row(addIdx + 1, S.nodeBranchAddRoleLabel, InteractiveTheme.accent("◂ @$branchNewRoleId ▸") + InteractiveTheme.muted(S.nodeBranchEnterToAdd))
                val otherSummary = branchOtherwise?.let {
                    S.nodeBranchOtherwiseEnabled(if (it is LoopNode.Step) "@${it.roleId}" else it.id)
                } ?: S.nodeBranchOtherwiseDisabled
                out += row(addIdx + 2, S.nodeBranchOtherwiseLabel, InteractiveTheme.primary("◂ $otherSummary ▸"))
            }
        }

        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        errorMessage?.let { err ->
            out += truncateToWidth(InteractiveTheme.error("✖ $err"), safeW)
        }
        val hint = when (initialNode) {
            is LoopNode.Branch -> S.nodeEditorHintBranch
            is LoopNode.Step -> S.nodeEditorHintStep
            else -> S.nodeEditorHintDefault
        }
        out += InteractiveTheme.muted(truncateToWidth(hint, safeW))
        return out
    }

    private fun splitCsv(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun sameWsKind(a: WorkspaceBinding?, b: WorkspaceBinding?): Boolean = when {
        a is WorkspaceBinding.SharedCwd && b is WorkspaceBinding.SharedCwd -> true
        a is WorkspaceBinding.ReadOnlyCwd && b is WorkspaceBinding.ReadOnlyCwd -> true
        a is WorkspaceBinding.GitWorktree && b is WorkspaceBinding.GitWorktree -> true
        a is WorkspaceBinding.FollowTrack && b is WorkspaceBinding.FollowTrack -> true
        else -> a == b
    }

    private fun formatWorkspace(ws: WorkspaceBinding?): String = when (ws) {
        null, WorkspaceBinding.SharedCwd -> S.nodeWsShared
        WorkspaceBinding.ReadOnlyCwd -> S.nodeWsReadOnly
        is WorkspaceBinding.GitWorktree -> S.nodeWsWorktree
        is WorkspaceBinding.FollowTrack -> "FollowTrack(${ws.targetTrackId}, RO)"
        is WorkspaceBinding.CustomCwd -> "CustomCwd(${ws.path})"
    }
}
