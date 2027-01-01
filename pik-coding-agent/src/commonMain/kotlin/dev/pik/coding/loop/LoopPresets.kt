package dev.pik.coding.loop

import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.i18n.S

public data class LoopPresetInfo(
    val id: String,
    val name: String,
    val description: String,
)

/**
 * Built-in loop topology presets covering all five canonical loop modes:
 * 1. Fresh-session self-loop (Ralph Loop)
 * 2. Multi-role ring pipeline with review rejection (A -> B -> C -> A)
 * 3. Nested phased self-loop ((A* -> B*)*)
 * 4. Parallel multi-lane self-loop (A* || B* with FollowTrack / Worktree & OnMailbox)
 * 5. Fork-Join exploration & synthesis (Init -> (A* || B*) -> Judge)
 */
public object LoopPresets {
    private val READ_ONLY_TOOLS: List<String> = listOf("read", "grep", "find", "ls")

    public val catalog: List<LoopPresetInfo> = listOf(
        LoopPresetInfo("self", "Self Loop (Ralph)", "One role, fresh session each round until DONE"),
        LoopPresetInfo("ring", "Role Ring (Planner -> Coder -> Reviewer)", "Plan -> code -> review; loops back on REVISE"),
        LoopPresetInfo("phased", "Phased Loop (Dev* -> QA*)*", "Dev loop then QA loop, repeating until approved"),
        LoopPresetInfo("parallel", "Parallel Lanes (Coder* || Auditor*)", "Coder works while read-only auditor checks via mail"),
        LoopPresetInfo("fork-join", "Fork-Join (Explore A || B -> Judge)", "Two read-only explorers then a judge synthesizes"),
    )

    private fun resolvePresetRole(
        roleId: String,
        modelSpec: String?,
        forceReadOnly: Boolean = false,
        fallbackDescription: String = S.loopRoleCustomDesc(roleId),
        fallbackSystemPrompt: String? = null,
    ): RoleSpec {
        val builtIn = LoopRoleStore.builtInRoleSpecOrNull(roleId, S)
        if (builtIn != null) {
            val readOnly = builtIn.readOnly || forceReadOnly
            return builtIn.copy(
                modelSpec = modelSpec ?: builtIn.modelSpec,
                readOnly = readOnly,
                toolNames = if (readOnly && builtIn.toolNames == null) READ_ONLY_TOOLS else builtIn.toolNames,
                cliPermission = if (readOnly) CliPermissionPolicy.PLAN else builtIn.cliPermission,
            )
        }
        return RoleSpec(
            id = roleId,
            description = fallbackDescription,
            systemPrompt = fallbackSystemPrompt,
            modelSpec = modelSpec,
            readOnly = forceReadOnly,
            toolNames = if (forceReadOnly) READ_ONLY_TOOLS else null,
            cliPermission = if (forceReadOnly) CliPermissionPolicy.PLAN else null,
        )
    }

    public fun selfLoop(
        goal: String,
        modelSpec: String? = null,
        maxIterations: Int = 20,
        verifierCommand: String? = null,
        sessionPolicy: SessionPolicy = SessionPolicy.Fresh,
        roleId: String = "worker",
    ): LoopPlan {
        val cleanRoleId = roleId.trim().ifEmpty { "worker" }
        val cleanVerifier = verifierCommand?.trim()?.takeIf { it.isNotEmpty() }
        return LoopPlan(
            id = "self-loop",
            name = S.loopPresetSelfPlanName,
            description = S.loopPresetSelfPlanDesc,
            goal = goal,
            roles = mapOf(
                cleanRoleId to resolvePresetRole(
                    roleId = cleanRoleId,
                    modelSpec = modelSpec,
                    fallbackSystemPrompt = S.loopRoleWorkerPrompt,
                ),
            ),
            root = LoopNode.Repeat(
                id = "main-repeat",
                trigger = TriggerPolicy.Immediate,
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                guardrails = LoopGuardrails(maxIterations = maxIterations),
                body = LoopNode.Step(
                    id = "work",
                    roleId = cleanRoleId,
                    promptTemplate = S.loopPresetSelfStepPrompt,
                    sessionPolicy = sessionPolicy,
                    verifier = cleanVerifier?.let {
                        StepVerifierSpec(command = it, runOnlyOnVerdicts = listOf("DONE"))
                    },
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = maxIterations, maxTotalSteps = maxIterations * 2),
        )
    }

    public fun ringPipeline(
        goal: String,
        roleIds: List<String> = listOf("planner", "coder", "reviewer"),
        modelSpec: String? = null,
        maxIterations: Int = 10,
        verifierCommand: String? = null,
    ): LoopPlan {
        val cleanRoles = roleIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().ifEmpty {
            listOf("planner", "coder", "reviewer")
        }
        val rolesMap = LinkedHashMap<String, RoleSpec>()
        for ((idx, rid) in cleanRoles.withIndex()) {
            val isReviewer = rid.contains("review", ignoreCase = true) ||
                rid.contains("audit", ignoreCase = true) ||
                (cleanRoles.size >= 3 && idx == cleanRoles.lastIndex)
            val isPlanner = rid.contains("plan", ignoreCase = true)
            rolesMap[rid] = resolvePresetRole(
                roleId = rid,
                modelSpec = modelSpec,
                forceReadOnly = isReviewer || isPlanner,
                fallbackSystemPrompt = when {
                    isReviewer -> S.loopRoleReviewerPrompt
                    isPlanner -> S.loopRolePlannerPrompt
                    else -> null
                },
            )
        }
        val lastRoleId = cleanRoles.last()
        val steps = cleanRoles.mapIndexed { idx, rid ->
            val isLast = idx == cleanRoles.lastIndex
            val stepPrompt = when {
                isLast -> S.loopPresetRingReviewerStepPrompt
                rid.equals("planner", ignoreCase = true) -> S.loopPresetRingPlannerStepPrompt
                rid.equals("coder", ignoreCase = true) -> S.loopPresetRingCoderStepPrompt
                else -> S.loopPresetRingStageStepPrompt(rid)
            }
            LoopNode.Step(
                id = "step-$rid",
                roleId = rid,
                promptTemplate = stepPrompt,
                sessionPolicy = SessionPolicy.Fresh,
                verifier = if (isLast && !verifierCommand.isNullOrBlank()) {
                    StepVerifierSpec(command = verifierCommand.trim(), runOnlyOnVerdicts = listOf("APPROVED", "DONE"))
                } else {
                    null
                },
            )
        }
        return LoopPlan(
            id = "ring-pipeline",
            name = S.loopPresetRingPlanName(cleanRoles),
            description = S.loopPresetRingPlanDesc,
            goal = goal,
            roles = rolesMap,
            root = LoopNode.Repeat(
                id = "ring-repeat",
                stopWhen = StopCondition.VerdictIn(
                    verdicts = listOf("APPROVED", "DONE"),
                    fromStepId = "step-$lastRoleId",
                ),
                guardrails = LoopGuardrails(maxIterations = maxIterations),
                body = LoopNode.Sequence(
                    id = "ring-round",
                    steps = steps,
                    stopOnVerdicts = listOf("DONE"),
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = maxIterations, maxTotalSteps = maxIterations * cleanRoles.size + 5),
        )
    }

    public fun phasedNested(
        goal: String,
        devRoleId: String = "coder",
        qaRoleId: String = "reviewer",
        modelSpec: String? = null,
        maxOuterRounds: Int = 5,
        maxInnerDevSteps: Int = 6,
        maxInnerQaSteps: Int = 3,
    ): LoopPlan = LoopPlan(
        id = "phased-nested",
        name = S.loopPresetPhasedPlanName(devRoleId, qaRoleId),
        description = S.loopPresetPhasedPlanDesc,
        goal = goal,
        roles = mapOf(
            devRoleId to resolvePresetRole(
                roleId = devRoleId,
                modelSpec = modelSpec,
                fallbackSystemPrompt = S.loopRoleCoderPrompt,
            ),
            qaRoleId to resolvePresetRole(
                roleId = qaRoleId,
                modelSpec = modelSpec,
                forceReadOnly = true,
                fallbackSystemPrompt = S.loopRoleReviewerPrompt,
            ),
        ),
        root = LoopNode.Repeat(
            id = "outer-cycle",
            stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "DONE"), fromStepId = "qa-step"),
            guardrails = LoopGuardrails(maxIterations = maxOuterRounds),
            body = LoopNode.Sequence(
                id = "phase-seq",
                steps = listOf(
                    LoopNode.Repeat(
                        id = "dev-loop",
                        stopWhen = StopCondition.VerdictIn(listOf("READY_FOR_QA", "DONE"), fromStepId = "dev-step"),
                        guardrails = LoopGuardrails(maxIterations = maxInnerDevSteps),
                        body = LoopNode.Step(
                            id = "dev-step",
                            roleId = devRoleId,
                            promptTemplate = S.loopPresetPhasedDevStepPrompt,
                        ),
                    ),
                    LoopNode.Repeat(
                        id = "qa-loop",
                        stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "REJECT", "DONE"), fromStepId = "qa-step"),
                        guardrails = LoopGuardrails(maxIterations = maxInnerQaSteps),
                        body = LoopNode.Step(
                            id = "qa-step",
                            roleId = qaRoleId,
                            promptTemplate = S.loopPresetPhasedQaStepPrompt,
                        ),
                    ),
                ),
            ),
        ),
        guardrails = LoopGuardrails(
            maxIterations = maxOuterRounds,
            maxTotalSteps = maxOuterRounds * (maxInnerDevSteps + maxInnerQaSteps) + 5,
        ),
    )

    public fun parallelDual(
        goal: String,
        writerRoleId: String = "coder",
        auditorRoleId: String = "auditor",
        modelSpec: String? = null,
        maxIterations: Int = 15,
        useWorktree: Boolean = false,
    ): LoopPlan {
        val writerWorkspace: WorkspaceBinding = if (useWorktree) {
            WorkspaceBinding.GitWorktree(commitEachStep = true)
        } else {
            WorkspaceBinding.SharedCwd
        }
        val auditorWorkspace: WorkspaceBinding = if (useWorktree) {
            WorkspaceBinding.FollowTrack(targetTrackId = "track-$writerRoleId", readOnly = true)
        } else {
            WorkspaceBinding.ReadOnlyCwd
        }
        return LoopPlan(
            id = "parallel-dual",
            name = S.loopPresetParallelPlanName(writerRoleId, auditorRoleId),
            description = S.loopPresetParallelPlanDesc,
            goal = goal,
            roles = mapOf(
                writerRoleId to resolvePresetRole(
                    roleId = writerRoleId,
                    modelSpec = modelSpec,
                    fallbackSystemPrompt = S.loopRoleCoderPrompt,
                ),
                auditorRoleId to resolvePresetRole(
                    roleId = auditorRoleId,
                    modelSpec = modelSpec,
                    forceReadOnly = true,
                    fallbackSystemPrompt = S.loopRoleAuditorPrompt,
                ),
            ),
            root = LoopNode.Parallel(
                id = "dual-parallel",
                join = JoinPolicy.WAIT_ALL,
                workspacePolicy = if (useWorktree) {
                    ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK
                } else {
                    ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER
                },
                branches = listOf(
                    ParallelBranch(
                        trackId = "track-$writerRoleId",
                        label = writerRoleId,
                        workspace = writerWorkspace,
                        node = LoopNode.Repeat(
                            id = "repeat-$writerRoleId",
                            trigger = TriggerPolicy.Immediate,
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-$writerRoleId"),
                            guardrails = LoopGuardrails(maxIterations = maxIterations),
                            emitOnExitSlot = "writer_done",
                            emitOnExitValue = "true",
                            closeMailboxesOnExit = listOf("review_queue"),
                            body = LoopNode.Step(
                                id = "step-$writerRoleId",
                                roleId = writerRoleId,
                                promptTemplate = S.loopPresetParallelWriterStepPrompt,
                                consumeMailbox = "fix_queue",
                                publishToMailbox = "review_queue",
                            ),
                        ),
                    ),
                    ParallelBranch(
                        trackId = "track-$auditorRoleId",
                        label = auditorRoleId,
                        workspace = auditorWorkspace,
                        node = LoopNode.Repeat(
                            id = "repeat-$auditorRoleId",
                            trigger = TriggerPolicy.OnMailbox(channel = "review_queue", runFirstImmediately = false),
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-$auditorRoleId"),
                            guardrails = LoopGuardrails(maxIterations = maxIterations),
                            body = LoopNode.Step(
                                id = "step-$auditorRoleId",
                                roleId = auditorRoleId,
                                promptTemplate = S.loopPresetParallelAuditorStepPrompt,
                                consumeMailbox = "review_queue",
                                publishToMailbox = "fix_queue",
                            ),
                        ),
                    ),
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = maxIterations, maxTotalSteps = maxIterations * 2 + 5),
        )
    }

    public fun forkJoin(
        goal: String,
        modelSpec: String? = null,
        maxBranchIterations: Int = 3,
    ): LoopPlan = LoopPlan(
        id = "fork-join",
        name = S.loopPresetForkJoinPlanName,
        description = S.loopPresetForkJoinPlanDesc,
        goal = goal,
        roles = mapOf(
            "explorer-a" to resolvePresetRole(
                roleId = "explorer-a",
                modelSpec = modelSpec,
                forceReadOnly = true,
            ),
            "explorer-b" to resolvePresetRole(
                roleId = "explorer-b",
                modelSpec = modelSpec,
                forceReadOnly = true,
            ),
            "judge" to resolvePresetRole(
                roleId = "judge",
                modelSpec = modelSpec,
            ),
        ),
        root = LoopNode.Sequence(
            id = "fork-join-seq",
            steps = listOf(
                LoopNode.Parallel(
                    id = "explore-parallel",
                    join = JoinPolicy.WAIT_ALL,
                    workspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
                    branches = listOf(
                        ParallelBranch(
                            trackId = "track-a",
                            label = "Explorer A",
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Repeat(
                                id = "repeat-a",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "explore-a"),
                                guardrails = LoopGuardrails(maxIterations = maxBranchIterations),
                                body = LoopNode.Step(
                                    id = "explore-a",
                                    roleId = "explorer-a",
                                    promptTemplate = S.loopPresetForkJoinExploreAStepPrompt,
                                    writeSlot = "findings_a",
                                ),
                            ),
                        ),
                        ParallelBranch(
                            trackId = "track-b",
                            label = "Explorer B",
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Repeat(
                                id = "repeat-b",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "explore-b"),
                                guardrails = LoopGuardrails(maxIterations = maxBranchIterations),
                                body = LoopNode.Step(
                                    id = "explore-b",
                                    roleId = "explorer-b",
                                    promptTemplate = S.loopPresetForkJoinExploreBStepPrompt,
                                    writeSlot = "findings_b",
                                ),
                            ),
                        ),
                    ),
                ),
                LoopNode.Step(
                    id = "judge-step",
                    roleId = "judge",
                    promptTemplate = S.loopPresetForkJoinJudgeStepPrompt,
                    readSlots = listOf("findings_a", "findings_b"),
                ),
            ),
        ),
        guardrails = LoopGuardrails(maxIterations = maxBranchIterations, maxTotalSteps = maxBranchIterations * 2 + 4),
    )
}
