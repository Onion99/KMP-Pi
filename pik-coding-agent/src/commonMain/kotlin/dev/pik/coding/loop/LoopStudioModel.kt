package dev.pik.coding.loop

import dev.pik.coding.i18n.S
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem

public sealed interface AstSegment {
    public data object RepeatBody : AstSegment
    public data class SequenceChild(val index: Int) : AstSegment
    public data class ParallelBranchNode(val index: Int) : AstSegment
    public data class BranchCase(val verdict: String) : AstSegment
    public data object BranchOtherwise : AstSegment
}

public data class AstPath(
    val segments: List<AstSegment> = emptyList(),
) {
    public fun child(segment: AstSegment): AstPath = AstPath(segments + segment)

    public fun parentOrNull(): AstPath? =
        if (segments.isEmpty()) null else AstPath(segments.dropLast(1))

    /**
     * Formats this AST path identically to [LoopPlanValidator] issue paths so diagnostics bind
     * directly to rendered blueprint rows.
     */
    public fun toValidatorPath(): String = buildString {
        append("root")
        for (seg in segments) {
            when (seg) {
                AstSegment.RepeatBody -> append(".body")
                is AstSegment.SequenceChild -> append(".steps[${seg.index}]")
                is AstSegment.ParallelBranchNode -> append(".branches[${seg.index}].node")
                is AstSegment.BranchCase -> append(".cases[${seg.verdict}]")
                AstSegment.BranchOtherwise -> append(".otherwise")
            }
        }
    }

    public companion object {
        public val ROOT: AstPath = AstPath(emptyList())
    }
}

public data class FlatAstRow(
    val path: AstPath,
    val validatorPath: String,
    val node: LoopNode,
    val depth: Int,
    val prefixLabel: String = "",
    val workspaceTag: String? = null,
    val roleId: String? = null,
    val roleReadOnly: Boolean? = null,
    val roleSource: RoleSource? = null,
    val roleMissing: Boolean = false,
    val errorCount: Int = 0,
    val warningCount: Int = 0,
)

public data class LoopStudioDraft(
    val planId: String,
    val planName: String,
    val description: String = "",
    val goal: String = "",
    val roles: Map<String, RoleEntry>,
    val root: LoopNode,
    val guardrails: LoopGuardrails = LoopGuardrails(),
    val initialBlackboard: Map<String, String> = emptyMap(),
    val sourcePath: String? = null,
    val fromProjectConfig: Boolean = false,
    val dirty: Boolean = false,
    val lastAiDraftPrompt: String? = null,
    val templateSpec: String? = null,
) {
    /**
     * Returns all role IDs referenced by [LoopNode.Step] nodes in deterministic DFS blueprint order.
     */
    public fun usedRoleIds(): Set<String> {
        val out = LinkedHashSet<String>()
        fun walk(node: LoopNode) {
            when (node) {
                is LoopNode.Step -> if (node.roleId.isNotBlank()) out += node.roleId
                is LoopNode.Sequence -> node.steps.forEach(::walk)
                is LoopNode.Repeat -> walk(node.body)
                is LoopNode.Parallel -> node.branches.forEach { walk(it.node) }
                is LoopNode.Branch -> {
                    node.cases.values.forEach(::walk)
                    node.otherwise?.let(::walk)
                }
            }
        }
        walk(root)
        return out
    }

    /**
     * Returns roles ordered for the Left Pane:
     * 1. Roles actively mapped in the current Blueprint (in Blueprint DFS execution order)
     * 2. Unreferenced AI_DRAFT / PROJECT / GLOBAL / PLAN_INLINE roles
     * 3. Remaining BUILT_IN roles
     *
     * This ensures that after "一句话起草" generates domain-specific roles (e.g. Godot studio roles),
     * all mapped roles appear immediately at the top of the Role library.
     */
    public fun orderedRolesForDisplay(): List<RoleEntry> {
        val used = usedRoleIds()
        val seen = HashSet<String>(roles.size)
        val out = ArrayList<RoleEntry>(roles.size)

        for (rid in used) {
            roles[rid]?.let { entry ->
                if (seen.add(rid)) out += entry
            }
        }
        val sourcePriority = { source: RoleSource ->
            when (source) {
                RoleSource.AI_DRAFT -> 0
                RoleSource.PROJECT -> 1
                RoleSource.GLOBAL -> 2
                RoleSource.PLAN_INLINE -> 3
                RoleSource.BUILT_IN -> 4
            }
        }
        val remaining = roles.values
            .filter { it.spec.id !in seen }
            .sortedWith(compareBy<RoleEntry> { sourcePriority(it.source) }.thenBy { it.spec.id.lowercase() })
        out.addAll(remaining)
        return out
    }

    public fun unsavedAiDraftRoles(): List<RoleEntry> =
        orderedRolesForDisplay().filter { it.source == RoleSource.AI_DRAFT }

    public fun stepCount(): Int {
        var count = 0
        fun walk(node: LoopNode) {
            when (node) {
                is LoopNode.Step -> count++
                is LoopNode.Sequence -> node.steps.forEach(::walk)
                is LoopNode.Repeat -> walk(node.body)
                is LoopNode.Parallel -> node.branches.forEach { walk(it.node) }
                is LoopNode.Branch -> {
                    node.cases.values.forEach(::walk)
                    node.otherwise?.let(::walk)
                }
            }
        }
        walk(root)
        return count
    }

    public fun allNodeIds(): Set<String> {
        val ids = HashSet<String>()
        fun walk(node: LoopNode) {
            ids += node.id
            when (node) {
                is LoopNode.Step -> Unit
                is LoopNode.Sequence -> node.steps.forEach(::walk)
                is LoopNode.Repeat -> walk(node.body)
                is LoopNode.Parallel -> node.branches.forEach { walk(it.node) }
                is LoopNode.Branch -> {
                    node.cases.values.forEach(::walk)
                    node.otherwise?.let(::walk)
                }
            }
        }
        walk(root)
        return ids
    }

    public fun nextUniqueNodeId(prefix: String): String {
        val clean = sanitizeIdSegment(prefix, fallback = "node")
        val existing = allNodeIds()
        if (clean !in existing) return clean
        var idx = 2
        while ("$clean-$idx" in existing) idx++
        return "$clean-$idx"
    }

    public fun toLoopPlan(pruneUnusedRoles: Boolean = true): LoopPlan {
        val used = usedRoleIds()
        val planRoles = LinkedHashMap<String, RoleSpec>()
        if (pruneUnusedRoles && used.isNotEmpty()) {
            for (rid in used) {
                roles[rid]?.let { planRoles[rid] = it.spec }
            }
        } else {
            for ((k, v) in roles) {
                planRoles[k] = v.spec
            }
        }
        if (planRoles.isEmpty() && roles.isNotEmpty()) {
            val first = roles.values.first()
            planRoles[first.spec.id] = first.spec
        }
        return LoopPlan(
            version = CURRENT_LOOP_PLAN_VERSION,
            id = planId.trim().ifEmpty { "custom-loop" },
            name = planName.trim().ifEmpty { planId.trim().ifEmpty { "Custom Loop" } },
            description = description.trim(),
            goal = goal.trim(),
            roles = planRoles,
            root = root,
            guardrails = guardrails,
            initialBlackboard = initialBlackboard,
            sourcePath = sourcePath,
        )
    }

    public fun validate(
        baseCwd: String,
        projectTrusted: Boolean,
        fs: FileSystem = defaultFileSystem(),
    ): LoopValidationResult = LoopPlanValidator.validate(
        plan = toLoopPlan(pruneUnusedRoles = true),
        baseCwd = baseCwd,
        projectTrusted = projectTrusted,
        fromProjectConfig = fromProjectConfig,
        fs = fs,
    )

    public fun nodeAt(path: AstPath): LoopNode? {
        var cur: LoopNode = root
        for (seg in path.segments) {
            cur = when (seg) {
                AstSegment.RepeatBody -> (cur as? LoopNode.Repeat)?.body ?: return null
                is AstSegment.SequenceChild -> (cur as? LoopNode.Sequence)?.steps?.getOrNull(seg.index) ?: return null
                is AstSegment.ParallelBranchNode -> (cur as? LoopNode.Parallel)?.branches?.getOrNull(seg.index)?.node ?: return null
                is AstSegment.BranchCase -> (cur as? LoopNode.Branch)?.cases?.get(seg.verdict) ?: return null
                AstSegment.BranchOtherwise -> (cur as? LoopNode.Branch)?.otherwise ?: return null
            }
        }
        return cur
    }

    public fun replaceNodeAt(path: AstPath, replacement: LoopNode): LoopStudioDraft {
        fun rewrite(current: LoopNode, segIdx: Int): LoopNode {
            if (segIdx == path.segments.size) return replacement
            val seg = path.segments[segIdx]
            return when (seg) {
                AstSegment.RepeatBody -> {
                    val rep = current as? LoopNode.Repeat ?: return current
                    rep.copy(body = rewrite(rep.body, segIdx + 1))
                }
                is AstSegment.SequenceChild -> {
                    val seq = current as? LoopNode.Sequence ?: return current
                    if (seg.index !in seq.steps.indices) return current
                    val updated = seq.steps.toMutableList()
                    updated[seg.index] = rewrite(updated[seg.index], segIdx + 1)
                    seq.copy(steps = updated)
                }
                is AstSegment.ParallelBranchNode -> {
                    val par = current as? LoopNode.Parallel ?: return current
                    if (seg.index !in par.branches.indices) return current
                    val updated = par.branches.toMutableList()
                    val branch = updated[seg.index]
                    updated[seg.index] = branch.copy(node = rewrite(branch.node, segIdx + 1))
                    autoConfigureParallelWorkspaces(par.copy(branches = updated), roles)
                }
                is AstSegment.BranchCase -> {
                    val br = current as? LoopNode.Branch ?: return current
                    val target = br.cases[seg.verdict] ?: return current
                    val updated = LinkedHashMap(br.cases)
                    updated[seg.verdict] = rewrite(target, segIdx + 1)
                    br.copy(cases = updated)
                }
                AstSegment.BranchOtherwise -> {
                    val br = current as? LoopNode.Branch ?: return current
                    val target = br.otherwise ?: return current
                    br.copy(otherwise = rewrite(target, segIdx + 1))
                }
            }
        }
        val nextRoot = rewrite(root, 0)
        return copy(root = nextRoot, dirty = true)
    }

    public fun upsertRole(entry: RoleEntry): LoopStudioDraft {
        val cleanId = entry.spec.id.trim()
        require(cleanId.isNotEmpty()) { "Role id cannot be blank" }
        val updated = LinkedHashMap(roles)
        updated[cleanId] = entry.copy(spec = entry.spec.copy(id = cleanId))
        return copy(roles = updated, dirty = true)
    }

    public fun markRolesPersisted(roleIds: Collection<String>, source: RoleSource, pathsById: Map<String, String>): LoopStudioDraft {
        val idSet = roleIds.toSet()
        val updated = LinkedHashMap(roles)
        for (rid in idSet) {
            val cur = updated[rid] ?: continue
            updated[rid] = cur.copy(source = source, sourcePath = pathsById[rid] ?: cur.sourcePath)
        }
        return copy(roles = updated)
    }

    public fun removeRole(roleId: String): LoopStudioDraft {
        if (roleId !in roles) return this
        val updated = LinkedHashMap(roles)
        updated.remove(roleId)
        return copy(roles = updated, dirty = true)
    }

    /**
     * Inserts a new [LoopNode.Step] bound to [roleId] relative to [anchorPath]:
     * - If [anchorPath] is a [LoopNode.Sequence], appends to it.
     * - If [anchorPath] is a child inside a [LoopNode.Sequence], inserts right after it.
     * - If [anchorPath] is a [LoopNode.Parallel], appends a new parallel branch with smart workspace policy.
     * - Otherwise promotes the anchor into a [LoopNode.Sequence] containing `[anchor, newStep]`.
     */
    public fun insertStepUsingRole(
        roleId: String,
        anchorPath: AstPath,
        promptTemplate: String? = null,
    ): Pair<LoopStudioDraft, AstPath> {
        val role = roles[roleId]?.spec
        val stepId = nextUniqueNodeId("step-$roleId")
        val defaultPrompt = promptTemplate?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultPromptForRole(roleId, role)
        val newStep = LoopNode.Step(
            id = stepId,
            roleId = roleId,
            promptTemplate = defaultPrompt,
            sessionPolicy = SessionPolicy.Fresh,
        )

        val anchorNode = nodeAt(anchorPath)
        if (anchorNode is LoopNode.Sequence) {
            val nextSeq = anchorNode.copy(steps = anchorNode.steps + newStep)
            val nextDraft = replaceNodeAt(anchorPath, nextSeq)
            return nextDraft to anchorPath.child(AstSegment.SequenceChild(nextSeq.steps.lastIndex))
        }
        if (anchorNode is LoopNode.Parallel) {
            return addParallelBranch(anchorPath, roleId, newStep)
        }

        val parentPath = anchorPath.parentOrNull()
        val lastSeg = anchorPath.segments.lastOrNull()
        if (parentPath != null && lastSeg is AstSegment.SequenceChild) {
            val parentSeq = nodeAt(parentPath) as? LoopNode.Sequence
            if (parentSeq != null) {
                val insertAt = (lastSeg.index + 1).coerceIn(0, parentSeq.steps.size)
                val updated = parentSeq.steps.toMutableList()
                updated.add(insertAt, newStep)
                val nextDraft = replaceNodeAt(parentPath, parentSeq.copy(steps = updated))
                return nextDraft to parentPath.child(AstSegment.SequenceChild(insertAt))
            }
        }

        if (anchorNode != null) {
            val seq = LoopNode.Sequence(
                id = nextUniqueNodeId("seq"),
                steps = listOf(anchorNode, newStep),
            )
            val nextDraft = replaceNodeAt(anchorPath, seq)
            return nextDraft to anchorPath.child(AstSegment.SequenceChild(1))
        }

        return this to anchorPath
    }

    public fun addParallelBranch(
        parallelPath: AstPath,
        roleId: String,
        branchNode: LoopNode? = null,
    ): Pair<LoopStudioDraft, AstPath> {
        val par = nodeAt(parallelPath) as? LoopNode.Parallel ?: return this to parallelPath
        val role = roles[roleId]?.spec
        val existingTracks = par.branches.map { it.trackId }.toSet()
        val baseTrack = sanitizeIdSegment("track-$roleId", "track")
        var trackId = baseTrack
        var n = 2
        while (trackId in existingTracks) {
            trackId = "$baseTrack-$n"
            n++
        }
        val childNode = branchNode ?: LoopNode.Step(
            id = nextUniqueNodeId("step-$roleId"),
            roleId = roleId,
            promptTemplate = defaultPromptForRole(roleId, role),
            sessionPolicy = SessionPolicy.Fresh,
        )
        val branch = ParallelBranch(
            trackId = trackId,
            label = role?.description?.takeIf { it.isNotBlank() }?.take(28) ?: roleId,
            node = childNode,
            workspace = if (role?.readOnly == true) WorkspaceBinding.ReadOnlyCwd else WorkspaceBinding.SharedCwd,
        )
        val updated = autoConfigureParallelWorkspaces(par.copy(branches = par.branches + branch), roles)
        val nextDraft = replaceNodeAt(parallelPath, updated)
        return nextDraft to parallelPath.child(AstSegment.ParallelBranchNode(updated.branches.lastIndex))
    }

    public fun wrapInRepeat(
        targetPath: AstPath,
        maxIterations: Int = 5,
        stopVerdict: String = "DONE",
    ): Pair<LoopStudioDraft, AstPath> {
        val target = nodeAt(targetPath) ?: return this to targetPath
        val repeatNode = LoopNode.Repeat(
            id = nextUniqueNodeId("repeat"),
            body = target,
            trigger = TriggerPolicy.Immediate,
            stopWhen = StopCondition.VerdictEquals(stopVerdict),
            guardrails = LoopGuardrails(maxIterations = maxIterations.coerceAtLeast(1)),
        )
        val nextDraft = replaceNodeAt(targetPath, repeatNode)
        return nextDraft to targetPath
    }

    public fun wrapInParallel(
        targetPath: AstPath,
        companionRoleId: String,
    ): Pair<LoopStudioDraft, AstPath> {
        val target = nodeAt(targetPath) ?: return this to targetPath
        if (target is LoopNode.Parallel) {
            return addParallelBranch(targetPath, companionRoleId)
        }
        val firstRoleId = firstStepRoleId(target) ?: "primary"
        val companionRole = roles[companionRoleId]?.spec
        val firstTrackId = sanitizeIdSegment("track-$firstRoleId", "track-a")
        val secondBase = sanitizeIdSegment("track-$companionRoleId", "track-b")
        val secondTrackId = if (secondBase == firstTrackId) "$secondBase-2" else secondBase
        val secondStep = LoopNode.Step(
            id = nextUniqueNodeId("step-$companionRoleId"),
            roleId = companionRoleId,
            promptTemplate = defaultPromptForRole(companionRoleId, companionRole),
            sessionPolicy = SessionPolicy.Fresh,
        )
        val rawParallel = LoopNode.Parallel(
            id = nextUniqueNodeId("parallel"),
            branches = listOf(
                ParallelBranch(trackId = firstTrackId, label = firstRoleId, node = target),
                ParallelBranch(trackId = secondTrackId, label = companionRoleId, node = secondStep),
            ),
            join = JoinPolicy.WAIT_ALL,
            workspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
        )
        val configured = autoConfigureParallelWorkspaces(rawParallel, roles)
        val nextDraft = replaceNodeAt(targetPath, configured)
        return nextDraft to targetPath
    }

    public fun wrapInBranch(
        targetPath: AstPath,
        caseVerdict: String = "REVISE",
        fallbackRoleId: String? = null,
    ): Pair<LoopStudioDraft, AstPath> {
        val target = nodeAt(targetPath) ?: return this to targetPath
        val roleForCase = fallbackRoleId
            ?: firstStepRoleId(target)
            ?: roles.keys.firstOrNull()
            ?: "coder"
        val reviseStep = LoopNode.Step(
            id = nextUniqueNodeId("step-$roleForCase-fix"),
            roleId = roleForCase,
            promptTemplate = S.loopDefaultBranchFixPrompt,
            sessionPolicy = SessionPolicy.Fresh,
        )
        val branch = LoopNode.Branch(
            id = nextUniqueNodeId("branch"),
            selector = BranchSelector.LastVerdict(),
            cases = linkedMapOf(caseVerdict.trim().ifEmpty { "REVISE" } to reviseStep),
            otherwise = target,
        )
        val nextDraft = replaceNodeAt(targetPath, branch)
        return nextDraft to targetPath
    }

    public fun addBranchCase(
        branchPath: AstPath,
        verdictKey: String,
        roleId: String,
    ): Pair<LoopStudioDraft, AstPath> {
        val br = nodeAt(branchPath) as? LoopNode.Branch ?: return this to branchPath
        val cleanKey = verdictKey.trim().ifEmpty { "REVISE" }
        val step = LoopNode.Step(
            id = nextUniqueNodeId("step-$roleId"),
            roleId = roleId,
            promptTemplate = defaultPromptForRole(roleId, roles[roleId]?.spec),
            sessionPolicy = SessionPolicy.Fresh,
        )
        val cases = LinkedHashMap(br.cases)
        cases[cleanKey] = step
        val nextDraft = replaceNodeAt(branchPath, br.copy(cases = cases))
        return nextDraft to branchPath.child(AstSegment.BranchCase(cleanKey))
    }

    public fun moveNode(path: AstPath, delta: Int): Pair<LoopStudioDraft, AstPath> {
        val parentPath = path.parentOrNull() ?: return this to path
        val lastSeg = path.segments.lastOrNull() ?: return this to path
        return when (lastSeg) {
            is AstSegment.SequenceChild -> {
                val seq = nodeAt(parentPath) as? LoopNode.Sequence ?: return this to path
                val targetIdx = lastSeg.index + delta
                if (targetIdx !in seq.steps.indices) return this to path
                val list = seq.steps.toMutableList()
                val item = list.removeAt(lastSeg.index)
                list.add(targetIdx, item)
                replaceNodeAt(parentPath, seq.copy(steps = list)) to parentPath.child(AstSegment.SequenceChild(targetIdx))
            }
            is AstSegment.ParallelBranchNode -> {
                val par = nodeAt(parentPath) as? LoopNode.Parallel ?: return this to path
                val targetIdx = lastSeg.index + delta
                if (targetIdx !in par.branches.indices) return this to path
                val list = par.branches.toMutableList()
                val item = list.removeAt(lastSeg.index)
                list.add(targetIdx, item)
                val updated = autoConfigureParallelWorkspaces(par.copy(branches = list), roles)
                replaceNodeAt(parentPath, updated) to parentPath.child(AstSegment.ParallelBranchNode(targetIdx))
            }
            else -> this to path
        }
    }

    public fun deleteNodeAt(path: AstPath): Pair<LoopStudioDraft, AstPath> {
        val target = nodeAt(path) ?: return this to path
        if (path.segments.isEmpty()) {
            return when (target) {
                is LoopNode.Repeat -> copy(root = target.body, dirty = true) to AstPath.ROOT
                is LoopNode.Sequence -> if (target.steps.size == 1) {
                    copy(root = target.steps[0], dirty = true) to AstPath.ROOT
                } else {
                    this to path
                }
                else -> this to path
            }
        }
        val parentPath = path.parentOrNull() ?: return this to path
        val lastSeg = path.segments.last()
        return when (lastSeg) {
            AstSegment.RepeatBody -> this to parentPath
            is AstSegment.SequenceChild -> {
                val seq = nodeAt(parentPath) as? LoopNode.Sequence ?: return this to path
                if (seq.steps.size <= 1) {
                    deleteNodeAt(parentPath)
                } else {
                    val remaining = seq.steps.toMutableList().apply { removeAt(lastSeg.index) }
                    val nextNode = if (remaining.size == 1) remaining[0] else seq.copy(steps = remaining)
                    val nextDraft = replaceNodeAt(parentPath, nextNode)
                    val nextSelection = if (nextNode is LoopNode.Sequence) {
                        parentPath.child(AstSegment.SequenceChild(lastSeg.index.coerceAtMost(remaining.lastIndex)))
                    } else {
                        parentPath
                    }
                    nextDraft to nextSelection
                }
            }
            is AstSegment.ParallelBranchNode -> {
                val par = nodeAt(parentPath) as? LoopNode.Parallel ?: return this to path
                if (par.branches.size <= 1) {
                    val only = par.branches.firstOrNull()?.node ?: return this to path
                    replaceNodeAt(parentPath, only) to parentPath
                } else {
                    val remaining = par.branches.toMutableList().apply { removeAt(lastSeg.index) }
                    val nextNode = if (remaining.size == 1) {
                        remaining[0].node
                    } else {
                        autoConfigureParallelWorkspaces(par.copy(branches = remaining), roles)
                    }
                    val nextDraft = replaceNodeAt(parentPath, nextNode)
                    val nextSelection = if (nextNode is LoopNode.Parallel) {
                        parentPath.child(AstSegment.ParallelBranchNode(lastSeg.index.coerceAtMost(remaining.lastIndex)))
                    } else {
                        parentPath
                    }
                    nextDraft to nextSelection
                }
            }
            is AstSegment.BranchCase -> {
                val br = nodeAt(parentPath) as? LoopNode.Branch ?: return this to path
                val nextCases = LinkedHashMap(br.cases).apply { remove(lastSeg.verdict) }
                if (nextCases.isEmpty() && br.otherwise != null) {
                    replaceNodeAt(parentPath, br.otherwise) to parentPath
                } else if (nextCases.isEmpty()) {
                    this to parentPath
                } else {
                    replaceNodeAt(parentPath, br.copy(cases = nextCases)) to parentPath
                }
            }
            AstSegment.BranchOtherwise -> {
                val br = nodeAt(parentPath) as? LoopNode.Branch ?: return this to path
                if (br.cases.isEmpty()) {
                    this to parentPath
                } else {
                    replaceNodeAt(parentPath, br.copy(otherwise = null)) to parentPath
                }
            }
        }
    }

    public fun rebindStepRole(stepPath: AstPath, newRoleId: String): LoopStudioDraft {
        val step = nodeAt(stepPath) as? LoopNode.Step ?: return this
        return replaceNodeAt(stepPath, step.copy(roleId = newRoleId))
    }

    /**
     * Replaces the current blueprint with an AI-drafted [LoopPlan], preserving existing disk/built-in
     * role library entries while surfacing every AI-generated or AI-enriched domain role with
     * [RoleSource.AI_DRAFT] so the user can inspect and batch-save them.
     */
    public fun applyAiDraftedPlan(
        plan: LoopPlan,
        prompt: String,
        aiGeneratedRoleIds: Set<String>,
    ): LoopStudioDraft {
        val mergedRoles = LinkedHashMap<String, RoleEntry>(roles)
        for ((rid, spec) in plan.roles) {
            val existing = mergedRoles[rid]
            val isAiCrafted = rid in aiGeneratedRoleIds || existing == null || existing.source == RoleSource.BUILT_IN
            val nextSource = when {
                isAiCrafted -> RoleSource.AI_DRAFT
                else -> existing!!.source
            }
            mergedRoles[rid] = RoleEntry(
                spec = spec.copy(id = rid),
                source = nextSource,
                sourcePath = if (nextSource == RoleSource.AI_DRAFT) null else existing?.sourcePath,
            )
        }
        return copy(
            planId = plan.id.trim().ifEmpty { planId },
            planName = plan.name.trim().ifEmpty { plan.id.trim().ifEmpty { planName } },
            description = plan.description.trim(),
            goal = plan.goal.trim().ifEmpty { goal },
            roles = mergedRoles,
            root = plan.root,
            guardrails = plan.guardrails,
            initialBlackboard = plan.initialBlackboard,
            sourcePath = null,
            fromProjectConfig = false,
            templateSpec = null,
            dirty = true,
            lastAiDraftPrompt = prompt.trim(),
        )
    }

    public fun flattenAst(validation: LoopValidationResult? = null): List<FlatAstRow> {
        val errorsByPath = HashMap<String, Int>()
        val warningsByPath = HashMap<String, Int>()
        if (validation != null) {
            for (issue in validation.issues) {
                val matchedKey = extractNodeValidatorPath(issue.path)
                if (issue.severity == ValidationSeverity.ERROR) {
                    errorsByPath[matchedKey] = (errorsByPath[matchedKey] ?: 0) + 1
                } else {
                    warningsByPath[matchedKey] = (warningsByPath[matchedKey] ?: 0) + 1
                }
            }
        }

        val rows = ArrayList<FlatAstRow>(16)
        fun walk(
            node: LoopNode,
            path: AstPath,
            depth: Int,
            prefixLabel: String,
            workspaceTag: String?,
        ) {
            val vPath = path.toValidatorPath()
            val roleEntry = (node as? LoopNode.Step)?.let { roles[it.roleId] }
            rows += FlatAstRow(
                path = path,
                validatorPath = vPath,
                node = node,
                depth = depth,
                prefixLabel = prefixLabel,
                workspaceTag = workspaceTag,
                roleId = (node as? LoopNode.Step)?.roleId,
                roleReadOnly = roleEntry?.spec?.readOnly,
                roleSource = roleEntry?.source,
                roleMissing = node is LoopNode.Step && roleEntry == null,
                errorCount = errorsByPath[vPath] ?: 0,
                warningCount = warningsByPath[vPath] ?: 0,
            )
            when (node) {
                is LoopNode.Step -> Unit
                is LoopNode.Repeat -> {
                    walk(node.body, path.child(AstSegment.RepeatBody), depth + 1, "", null)
                }
                is LoopNode.Sequence -> {
                    node.steps.forEachIndexed { idx, child ->
                        walk(child, path.child(AstSegment.SequenceChild(idx)), depth + 1, "${idx + 1}. ", null)
                    }
                }
                is LoopNode.Parallel -> {
                    node.branches.forEachIndexed { idx, branch ->
                        val wsTag = formatWorkspaceBadge(branch.workspace)
                        val label = "∥ ${branch.trackId}: "
                        walk(branch.node, path.child(AstSegment.ParallelBranchNode(idx)), depth + 1, label, wsTag)
                    }
                }
                is LoopNode.Branch -> {
                    for ((verdict, child) in node.cases) {
                        walk(child, path.child(AstSegment.BranchCase(verdict)), depth + 1, "case [$verdict] → ", null)
                    }
                    node.otherwise?.let { other ->
                        walk(other, path.child(AstSegment.BranchOtherwise), depth + 1, "otherwise → ", null)
                    }
                }
            }
        }
        walk(root, AstPath.ROOT, 0, "", null)
        return rows
    }

    public companion object {
        public fun fromPlan(
            plan: LoopPlan,
            discoveredRoles: List<RoleEntry>,
            fromProjectConfig: Boolean = false,
            aiDraftRoleIds: Set<String> = emptySet(),
            templateSpec: String? = null,
            preferDiscoveredCustomRoles: Boolean = false,
        ): LoopStudioDraft {
            val map = LinkedHashMap<String, RoleEntry>()
            for (r in discoveredRoles) {
                map[r.spec.id] = r
            }
            for ((k, rawSpec) in plan.roles) {
                val id = rawSpec.id.trim().ifEmpty { k.trim() }
                if (id.isEmpty()) continue
                val spec = rawSpec.copy(id = id)
                val existing = map[id]
                if (id in aiDraftRoleIds) {
                    map[id] = RoleEntry(spec = spec, source = RoleSource.AI_DRAFT, sourcePath = null)
                    continue
                }
                if (existing == null) {
                    map[id] = RoleEntry(spec = spec, source = RoleSource.PLAN_INLINE, sourcePath = null)
                    continue
                }
                val preferCard = preferDiscoveredCustomRoles &&
                    (existing.source == RoleSource.PROJECT || existing.source == RoleSource.GLOBAL)
                val primary = if (preferCard) existing.spec else spec
                val fallback = if (preferCard) spec else existing.spec
                val merged = primary.copy(
                    id = id,
                    description = primary.description.ifBlank { fallback.description },
                    systemPrompt = primary.systemPrompt ?: fallback.systemPrompt,
                    appendSystemPrompt = primary.appendSystemPrompt.ifEmpty { fallback.appendSystemPrompt },
                    modelSpec = primary.modelSpec ?: fallback.modelSpec,
                    provider = primary.provider ?: fallback.provider,
                    cliBackend = primary.cliBackend ?: fallback.cliBackend,
                    thinkingLevel = primary.thinkingLevel ?: fallback.thinkingLevel,
                    toolNames = primary.toolNames ?: fallback.toolNames,
                    noTools = spec.noTools || existing.spec.noTools,
                    enableMcp = primary.enableMcp ?: fallback.enableMcp,
                    cliPermission = primary.cliPermission ?: fallback.cliPermission,
                    readOnly = spec.readOnly || existing.spec.readOnly,
                )
                val source = when {
                    existing.source != RoleSource.BUILT_IN -> existing.source
                    merged.copy(modelSpec = existing.spec.modelSpec) == existing.spec -> RoleSource.BUILT_IN
                    else -> RoleSource.PLAN_INLINE
                }
                map[id] = RoleEntry(
                    spec = merged,
                    source = source,
                    sourcePath = if (source == existing.source) existing.sourcePath else null,
                )
            }
            return LoopStudioDraft(
                planId = plan.id,
                planName = plan.name,
                description = plan.description,
                goal = plan.goal,
                roles = map,
                root = plan.root,
                guardrails = plan.guardrails,
                initialBlackboard = plan.initialBlackboard,
                sourcePath = plan.sourcePath,
                fromProjectConfig = fromProjectConfig,
                dirty = false,
                templateSpec = templateSpec?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        public fun defaultStarter(
            discoveredRoles: List<RoleEntry>,
            initialGoal: String = "",
        ): LoopStudioDraft {
            val starter = LoopPresets.ringPipeline(goal = initialGoal)
            return fromPlan(
                plan = starter,
                discoveredRoles = discoveredRoles,
                templateSpec = "ring",
                preferDiscoveredCustomRoles = true,
            )
        }

        public fun autoConfigureParallelWorkspaces(
            parallel: LoopNode.Parallel,
            roles: Map<String, RoleEntry>,
        ): LoopNode.Parallel {
            if (parallel.branches.size <= 1) return parallel
            val branchWritable = parallel.branches.map { branch ->
                branchHasWritableStep(branch.node, roles) && !isWorkspaceReadOnly(branch.workspace)
            }
            val writerIndices = branchWritable.indices.filter { branchWritable[it] }
            if (writerIndices.size <= 1) {
                val singleWriterTrack = writerIndices.firstOrNull()?.let { parallel.branches[it].trackId }
                val normalizedBranches = parallel.branches.mapIndexed { idx, branch ->
                    if (!branchWritable[idx] && branch.workspace == null) {
                        val ws = if (singleWriterTrack != null) {
                            WorkspaceBinding.FollowTrack(targetTrackId = singleWriterTrack, readOnly = true)
                        } else {
                            WorkspaceBinding.ReadOnlyCwd
                        }
                        branch.copy(workspace = ws)
                    } else {
                        branch
                    }
                }
                return parallel.copy(
                    branches = normalizedBranches,
                    workspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
                )
            }
            val firstWriterTrack = parallel.branches[writerIndices.first()].trackId
            val isolatedBranches = parallel.branches.mapIndexed { idx, branch ->
                when {
                    branchWritable[idx] -> {
                        val ws = when (branch.workspace) {
                            is WorkspaceBinding.GitWorktree, is WorkspaceBinding.CustomCwd -> branch.workspace
                            else -> WorkspaceBinding.GitWorktree()
                        }
                        branch.copy(workspace = ws)
                    }
                    else -> {
                        val ws = when (branch.workspace) {
                            is WorkspaceBinding.FollowTrack, is WorkspaceBinding.ReadOnlyCwd, is WorkspaceBinding.CustomCwd -> branch.workspace
                            else -> WorkspaceBinding.FollowTrack(targetTrackId = firstWriterTrack, readOnly = true)
                        }
                        branch.copy(workspace = ws)
                    }
                }
            }
            return parallel.copy(
                branches = isolatedBranches,
                workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
            )
        }

        private fun branchHasWritableStep(node: LoopNode, roles: Map<String, RoleEntry>): Boolean = when (node) {
            is LoopNode.Step -> {
                val role = roles[node.roleId]?.spec
                role == null || (!role.readOnly && !role.noTools)
            }
            is LoopNode.Sequence -> node.steps.any { branchHasWritableStep(it, roles) }
            is LoopNode.Repeat -> branchHasWritableStep(node.body, roles)
            is LoopNode.Parallel -> node.branches.any { branchHasWritableStep(it.node, roles) }
            is LoopNode.Branch -> node.cases.values.any { branchHasWritableStep(it, roles) } ||
                (node.otherwise?.let { branchHasWritableStep(it, roles) } == true)
        }

        private fun isWorkspaceReadOnly(binding: WorkspaceBinding?): Boolean = when (binding) {
            is WorkspaceBinding.ReadOnlyCwd -> true
            is WorkspaceBinding.FollowTrack -> binding.readOnly
            is WorkspaceBinding.CustomCwd -> binding.readOnly
            else -> false
        }

        private fun firstStepRoleId(node: LoopNode): String? = when (node) {
            is LoopNode.Step -> node.roleId
            is LoopNode.Sequence -> node.steps.firstNotNullOfOrNull(::firstStepRoleId)
            is LoopNode.Repeat -> firstStepRoleId(node.body)
            is LoopNode.Parallel -> node.branches.firstNotNullOfOrNull { firstStepRoleId(it.node) }
            is LoopNode.Branch -> node.cases.values.firstNotNullOfOrNull(::firstStepRoleId)
                ?: node.otherwise?.let(::firstStepRoleId)
        }

        public fun formatWorkspaceBadge(binding: WorkspaceBinding?): String? = when (binding) {
            null -> null
            WorkspaceBinding.SharedCwd -> "shared"
            WorkspaceBinding.ReadOnlyCwd -> "RO"
            is WorkspaceBinding.CustomCwd -> if (binding.readOnly) "cwd(RO)" else "cwd"
            is WorkspaceBinding.GitWorktree -> "worktree"
            is WorkspaceBinding.FollowTrack -> "follow:${binding.targetTrackId}"
        }

        public fun sanitizeIdSegment(raw: String, fallback: String): String {
            val cleaned = buildString {
                for (ch in raw.lowercase()) {
                    when {
                        ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' -> append(ch)
                        ch.isWhitespace() || ch == '/' || ch == ':' -> append('-')
                    }
                }
            }.trim('-', '.', '_')
            return cleaned.takeIf { it.isNotEmpty() && LoopRoleStore.isValidSafeId(it) } ?: fallback
        }

        public fun defaultPromptForRole(roleId: String, spec: RoleSpec?): String = when {
            spec?.readOnly == true -> S.loopDefaultReadOnlyStepPrompt(roleId)
            else -> S.loopDefaultWriterStepPrompt(roleId)
        }

        private fun extractNodeValidatorPath(issuePath: String): String {
            if (!issuePath.startsWith("root")) return issuePath
            val suffixes = listOf(
                ".roleId",
                ".verifier",
                ".steps",
                ".branches",
                ".guardrails",
                ".trigger",
                ".stopWhen",
                ".workspace",
                ".trackId",
            )
            var current = issuePath
            for (s in suffixes) {
                if (current.endsWith(s)) {
                    current = current.removeSuffix(s)
                    break
                }
            }
            return current
        }
    }
}

public class LoopStudioHistory(
    private val maxEntries: Int = 40,
) {
    private val undoStack = ArrayDeque<LoopStudioDraft>()
    private val redoStack = ArrayDeque<LoopStudioDraft>()

    public val canUndo: Boolean get() = undoStack.isNotEmpty()
    public val canRedo: Boolean get() = redoStack.isNotEmpty()

    public fun record(before: LoopStudioDraft) {
        undoStack.addLast(before)
        while (undoStack.size > maxEntries) undoStack.removeFirst()
        redoStack.clear()
    }

    public fun undo(current: LoopStudioDraft): LoopStudioDraft? {
        if (undoStack.isEmpty()) return null
        val prev = undoStack.removeLast()
        redoStack.addLast(current)
        return prev
    }

    public fun redo(current: LoopStudioDraft): LoopStudioDraft? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        undoStack.addLast(current)
        return next
    }
}
