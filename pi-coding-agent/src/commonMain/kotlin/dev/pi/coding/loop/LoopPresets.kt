package dev.pi.coding.loop

import dev.pi.cli.config.CliPermissionPolicy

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
    public val catalog: List<LoopPresetInfo> = listOf(
        LoopPresetInfo("self", "Self Loop (Ralph)", "Single role opening a fresh session each round until DONE"),
        LoopPresetInfo("ring", "Role Ring (Planner -> Coder -> Reviewer)", "Multi-role pipeline with reviewer approval / rejection loop"),
        LoopPresetInfo("phased", "Nested Phased Loop (Dev* -> QA*)*", "Outer cycle alternating inner developer and QA self-loops"),
        LoopPresetInfo("parallel", "Parallel Dual Lanes (Coder* || Auditor*)", "Concurrent self-loops with FollowTrack/Worktree & Mailbox wake-up"),
        LoopPresetInfo("fork-join", "Fork-Join (Explore A || Explore B -> Judge)", "Parallel exploration branches converging into a judge step"),
    )

    public fun selfLoop(
        goal: String,
        modelSpec: String? = null,
        maxIterations: Int = 20,
        verifierCommand: String? = null,
        sessionPolicy: SessionPolicy = SessionPolicy.Fresh,
    ): LoopPlan {
        val stopCondition: StopCondition = if (!verifierCommand.isNullOrBlank()) {
            StopCondition.AllOf(
                listOf(
                    StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                    StopCondition.CommandExitZero(verifierCommand),
                ),
            )
        } else {
            StopCondition.VerdictEquals("DONE", fromStepId = "work")
        }
        return LoopPlan(
            id = "self-loop",
            name = "Self Loop",
            description = "Single-role fresh-session autonomous loop",
            goal = goal,
            roles = mapOf(
                "worker" to RoleSpec(
                    id = "worker",
                    description = "Autonomous implementation worker",
                    modelSpec = modelSpec,
                ),
            ),
            root = LoopNode.Repeat(
                id = "main-repeat",
                trigger = TriggerPolicy.Immediate,
                stopWhen = stopCondition,
                guardrails = LoopGuardrails(maxIterations = maxIterations),
                body = LoopNode.Step(
                    id = "work",
                    roleId = "worker",
                    promptTemplate = "Advance the goal incrementally. When fully complete, call `loop_handoff` with verdict=\"DONE\" and done=true.",
                    sessionPolicy = sessionPolicy,
                    verifier = verifierCommand?.takeIf { it.isNotBlank() }?.let { StepVerifierSpec(command = it) },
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
            rolesMap[rid] = RoleSpec(
                id = rid,
                description = "Role '$rid' in ring pipeline",
                modelSpec = modelSpec,
                readOnly = isReviewer,
                cliPermission = if (isReviewer) CliPermissionPolicy.PLAN else null,
            )
        }
        val lastRoleId = cleanRoles.last()
        val steps = cleanRoles.mapIndexed { idx, rid ->
            val isLast = idx == cleanRoles.lastIndex
            LoopNode.Step(
                id = "step-$rid",
                roleId = rid,
                promptTemplate = if (isLast) {
                    "Review all changes against the goal. Return verdict=\"APPROVED\" (or \"DONE\") if complete, or verdict=\"REVISE\" with concrete fix instructions."
                } else {
                    "Perform the '$rid' stage for the goal and pass clear handoff notes to the next role."
                },
                sessionPolicy = SessionPolicy.Fresh,
                verifier = if (isLast && !verifierCommand.isNullOrBlank()) StepVerifierSpec(command = verifierCommand) else null,
            )
        }
        return LoopPlan(
            id = "ring-pipeline",
            name = "Ring Pipeline (${cleanRoles.joinToString(" -> ")})",
            description = "Multi-role rotating pipeline with review termination",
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
        name = "Phased Nested ($devRoleId* -> $qaRoleId*)*",
        description = "Nested stage self-loops with independent inner budgets",
        goal = goal,
        roles = mapOf(
            devRoleId to RoleSpec(id = devRoleId, description = "Iterative implementer", modelSpec = modelSpec),
            qaRoleId to RoleSpec(
                id = qaRoleId,
                description = "Read-only quality auditor",
                modelSpec = modelSpec,
                readOnly = true,
                cliPermission = CliPermissionPolicy.PLAN,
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
                            promptTemplate = "Implement and refine changes. Return verdict=\"READY_FOR_QA\" when ready for review.",
                        ),
                    ),
                    LoopNode.Repeat(
                        id = "qa-loop",
                        stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "REJECT", "DONE"), fromStepId = "qa-step"),
                        guardrails = LoopGuardrails(maxIterations = maxInnerQaSteps),
                        body = LoopNode.Step(
                            id = "qa-step",
                            roleId = qaRoleId,
                            promptTemplate = "Inspect implementation thoroughly. Return verdict=\"APPROVED\" to finish or \"REJECT\" with concrete issues.",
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
            name = "Parallel Dual ($writerRoleId* || $auditorRoleId*)",
            description = "Writer self-loop paired with event-driven read-only auditor self-loop",
            goal = goal,
            roles = mapOf(
                writerRoleId to RoleSpec(id = writerRoleId, description = "Primary writer lane", modelSpec = modelSpec),
                auditorRoleId to RoleSpec(
                    id = auditorRoleId,
                    description = "Concurrent read-only auditor lane",
                    modelSpec = modelSpec,
                    readOnly = true,
                    cliPermission = CliPermissionPolicy.PLAN,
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
                                promptTemplate = "Make incremental progress toward the goal and publish a short review summary to mailbox 'review_queue'. Return verdict=\"DONE\" when finished.",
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
                                promptTemplate = "Audit the latest changes reported on 'review_queue'. Send actionable issues back to 'fix_queue'.",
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
        name = "Fork-Join Exploration",
        description = "Parallel read-only explorers converging into a synthesizer judge",
        goal = goal,
        roles = mapOf(
            "explorer-a" to RoleSpec(
                id = "explorer-a",
                description = "Primary hypothesis explorer",
                modelSpec = modelSpec,
                readOnly = true,
                cliPermission = CliPermissionPolicy.PLAN,
            ),
            "explorer-b" to RoleSpec(
                id = "explorer-b",
                description = "Alternative hypothesis explorer",
                modelSpec = modelSpec,
                readOnly = true,
                cliPermission = CliPermissionPolicy.PLAN,
            ),
            "judge" to RoleSpec(
                id = "judge",
                description = "Synthesizer and final implementer",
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
                                    promptTemplate = "Explore Approach A for the goal and write findings to slot 'findings_a'. Return verdict=\"DONE\" when ready.",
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
                                    promptTemplate = "Explore Approach B for the goal and write findings to slot 'findings_b'. Return verdict=\"DONE\" when ready.",
                                    writeSlot = "findings_b",
                                ),
                            ),
                        ),
                    ),
                ),
                LoopNode.Step(
                    id = "judge-step",
                    roleId = "judge",
                    promptTemplate = "Compare findings_a and findings_b, synthesize the best solution, and execute or report final verdict=\"DONE\".",
                    readSlots = listOf("findings_a", "findings_b"),
                ),
            ),
        ),
        guardrails = LoopGuardrails(maxIterations = maxBranchIterations, maxTotalSteps = maxBranchIterations * 2 + 4),
    )
}
