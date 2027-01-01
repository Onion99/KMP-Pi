package dev.pik.coding.loop

import dev.pik.cli.config.CliPermissionPolicy

/**
 * Test-only loop topology fixtures (self, phased, parallel, fork-join) for engine, ledger,
 * stress, and benchmark suites after production [LoopPresets] was narrowed to the single starter flow.
 */
internal object LoopTestFixtures {
    fun selfLoop(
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
            name = "Self Loop",
            description = "Single-role fresh-session autonomous loop",
            goal = goal,
            roles = mapOf(
                cleanRoleId to RoleSpec(
                    id = cleanRoleId,
                    description = "Autonomous implementation worker",
                    modelSpec = modelSpec,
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
                    promptTemplate = "Advance the goal and return DONE when complete.",
                    sessionPolicy = sessionPolicy,
                    verifier = cleanVerifier?.let {
                        StepVerifierSpec(command = it, runOnlyOnVerdicts = listOf("DONE"))
                    },
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = maxIterations, maxTotalSteps = maxIterations * 2),
        )
    }

    fun phasedNested(
        goal: String,
        devRoleId: String = "coder",
        qaRoleId: String = "reviewer",
        modelSpec: String? = null,
        maxOuterRounds: Int = 5,
        maxInnerDevSteps: Int = 6,
        maxInnerQaSteps: Int = 3,
    ): LoopPlan = LoopPlan(
        id = "phased-nested",
        name = "Phased Loop ($devRoleId* -> $qaRoleId*)*",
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
                            promptTemplate = "Implement changes and return READY_FOR_QA.",
                        ),
                    ),
                    LoopNode.Repeat(
                        id = "qa-loop",
                        stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "REJECT", "DONE"), fromStepId = "qa-step"),
                        guardrails = LoopGuardrails(maxIterations = maxInnerQaSteps),
                        body = LoopNode.Step(
                            id = "qa-step",
                            roleId = qaRoleId,
                            promptTemplate = "Inspect implementation and return APPROVED or REJECT.",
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

    fun parallelDual(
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
            name = "Parallel Lanes ($writerRoleId* || $auditorRoleId*)",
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
                                promptTemplate = "Advance goal and publish summary to review_queue.",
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
                                promptTemplate = "Audit updates on review_queue and send fixes to fix_queue.",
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

    fun forkJoin(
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
                                    promptTemplate = "Explore Approach A and write findings_a.",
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
                                    promptTemplate = "Explore Approach B and write findings_b.",
                                    writeSlot = "findings_b",
                                ),
                            ),
                        ),
                    ),
                ),
                LoopNode.Step(
                    id = "judge-step",
                    roleId = "judge",
                    promptTemplate = "Compare findings_a and findings_b and finalize.",
                    readSlots = listOf("findings_a", "findings_b"),
                ),
            ),
        ),
        guardrails = LoopGuardrails(maxIterations = maxBranchIterations, maxTotalSteps = maxBranchIterations * 2 + 4),
    )
}
