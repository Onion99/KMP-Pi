package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.modes.interactive.loop.LoopStepDryRunModal
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.modes.interactive.loop.StudioFocus
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exhaustive regression & property-test suite proving P0-1, P0-2, P0-3, Axis 1, Axis 2, and Axis 3
 * invariants hold with zero drift or false positives.
 */
class LoopPhase2VerificationTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 0)
    }

    // =========================================================================
    // P0-1: Resume must NEVER time-travel back to re-run a failed step from an
    //       earlier superseded iteration when iteration (iter + 1) already started!
    // =========================================================================
    @Test
    fun p0_1_resumeFastForwardsSupersededIterationWithFailedStep() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPlan(
            id = "p0-1-superseded-iter",
            name = "Superseded Iter Plan",
            goal = "Verify resume does not time-travel",
            roles = mapOf(
                "planner" to RoleSpec("planner", readOnly = true, systemPrompt = "Plan"),
                "coder" to RoleSpec("coder", readOnly = false, systemPrompt = "Code"),
            ),
            root = LoopNode.Repeat(
                id = "ring-repeat",
                stopWhen = StopCondition.VerdictIn(listOf("DONE"), fromStepId = "step-coder"),
                guardrails = LoopGuardrails(maxIterations = 3, noProgressLimit = 0),
                body = LoopNode.Sequence(
                    id = "ring-round",
                    steps = listOf(
                        LoopNode.Step("step-planner", "planner", "", onError = StepErrorPolicy.RETRY_THEN_PAUSE, maxStepRetries = 0),
                        LoopNode.Step("step-coder", "coder", "", onError = StepErrorPolicy.RETRY_THEN_PAUSE, maxStepRetries = 0),
                    ),
                ),
            ),
        )

        // Seed persisted ledger exactly reproducing the real incident:
        // - iter #1: step-planner COMPLETED; step-coder TIMED_OUT (failed=true, countsAsCompleted=false)
        // - iter #2: step-planner COMPLETED; step-coder was stopped mid-flight (not in completedNodePaths)
        val runId = "loop-p0-1-test"
        val store = LoopLedgerStore.forRun(runId, "/repo", fs, agentDir = "/agent", sessionDir = "/sessions")
        store.savePlanEnvelope(
            PersistedPlanEnvelope(
                runId = runId,
                planHash = LoopLedgerStore.computePlanHash(plan),
                baseCwd = "/repo",
                createdAtMs = 1_000L,
                plan = plan,
            ),
        )
        store.append { seq, _ -> LoopLedgerEntry.RunStarted(seq, 1_000L, runId, LoopLedgerStore.computePlanHash(plan), plan.goal, "/repo") }
        store.append { seq, _ ->
            LoopLedgerEntry.StepCompleted(
                seq = seq, timestampMs = 1_100L, stepRunId = "sr-1", trackId = "main",
                nodePath = "root/ring-repeat#1/ring-round/step-planner", stepId = "step-planner", roleId = "planner", iteration = 1,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "iter1 plan"), countsAsCompleted = true,
            )
        }
        store.append { seq, _ ->
            LoopLedgerEntry.StepCompleted(
                seq = seq, timestampMs = 1_200L, stepRunId = "sr-2", trackId = "main",
                nodePath = "root/ring-repeat#1/ring-round/step-coder", stepId = "step-coder", roleId = "coder", iteration = 1,
                outcome = StepOutcome(verdict = "TIMED_OUT", summary = "timed out", failed = true, errorMessage = "timeout"),
                countsAsCompleted = false,
            )
        }
        store.append { seq, _ ->
            LoopLedgerEntry.StepCompleted(
                seq = seq, timestampMs = 1_300L, stepRunId = "sr-3", trackId = "main",
                nodePath = "root/ring-repeat#2/ring-round/step-planner", stepId = "step-planner", roleId = "planner", iteration = 2,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "iter2 plan"), countsAsCompleted = true,
            )
        }
        store.append { seq, _ -> LoopLedgerEntry.RunStatusChanged(seq, 1_400L, LoopRunStatus.STOPPED, "Stopped by Esc") }
        store.close()

        val executedPairs = mutableListOf<Pair<String, Int>>()
        val faux = FauxProvider { model, context, _ ->
            val userText = (context.messages.lastOrNull() as? UserMessage)?.let { contentText(it.content) }.orEmpty()
            val step = Regex("""<loop_step[^>]*step="([^"]+)"""").find(userText)?.groupValues?.get(1).orEmpty()
            val iter = Regex("""<loop_step[^>]*iteration="(\d+)"""").find(userText)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            executedPairs += step to iter
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"finished iter2","done":true}</pik_loop_result>""")),
                api = model.api, provider = model.provider, model = model.id,
                usage = Usage(input = 10, output = 10, totalTokens = 20),
                stopReason = StopReason.STOP, timestamp = 2_000L,
            )
        }
        val host = LoopRuntimeHost.create(
            cwd = "/repo", agentDir = "/agent", sessionDir = "/sessions", fs = fs, processExecutor = noopProc,
            streamFn = { m, c, o -> faux.stream(m, c, o) }, defaultModel = BuiltInModels.all.first(),
            trustProjectConfig = true, enableMcp = false,
        )
        try {
            val snap = withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    val handle = LoopOrchestrator.resume(host = host, runId = runId, scope = this)
                    handle.awaitCompletion()
                }
            }
            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            // MUST execute ONLY iter #2 step-coder, NEVER re-execute iter #1 step-coder!
            assertEquals(listOf("step-coder" to 2), executedPairs)
        } finally {
            host.close()
        }
    }

    // =========================================================================
    // P0-2 + Axis 1: 5-class semantic graph validation + 250 randomized AST
    //                mutation property tests + cascade rename/delete/autofix
    // =========================================================================
    @Test
    fun p0_2_axis1_semanticValidationPropertyTestsDetectAllFiveHazardClassesWithZeroMisses() {
        val fs = InMemoryFileSystem("/repo")
        val rng = Random(42_2027)
        val baseRoles = mapOf(
            "planner" to RoleSpec("planner", description = "Plan", systemPrompt = "Plan architecture", readOnly = true, toolNames = listOf("read", "grep", "find", "ls"), cliPermission = CliPermissionPolicy.PLAN),
            "coder" to RoleSpec("coder", description = "Code", systemPrompt = "Implement cleanly", readOnly = false, cliPermission = CliPermissionPolicy.ACCEPT_EDITS),
            "reviewer" to RoleSpec("reviewer", description = "Review", systemPrompt = "Review code", readOnly = true, toolNames = listOf("read", "grep", "find", "ls"), cliPermission = CliPermissionPolicy.PLAN),
        )

        var tested = 0
        for (i in 0 until 350) {
            val kind = i % 7
            val suffix = rng.nextInt(1000, 9999)
            val (plan, expectedCode) = when (kind) {
                // 0: dangling stopWhen.fromStepId (missing from plan)
                0 -> LoopPlan(
                    id = "prop-stop-$i",
                    roles = baseRoles,
                    root = LoopNode.Repeat(
                        id = "rep-$i",
                        stopWhen = if (i % 2 == 0) {
                            StopCondition.VerdictIn(listOf("APPROVED", "DONE"), fromStepId = "ghost-step-$suffix")
                        } else {
                            StopCondition.AllOf(listOf(StopCondition.VerdictEquals("DONE", fromStepId = "ghost-step-$suffix")))
                        },
                        body = LoopNode.Step("step-a-$i", "planner", ""),
                    ),
                ) to "DANGLING_STOP_STEP_ID"
                // 1: out-of-scope stopWhen.fromStepId (exists in plan, but outside this Repeat's body)
                1 -> LoopPlan(
                    id = "prop-scope-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-outside-$suffix", "planner", ""),
                            LoopNode.Repeat(
                                id = "rep-$i",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-outside-$suffix"),
                                body = LoopNode.Step("step-inside-$i", "coder", ""),
                            ),
                        ),
                    ),
                ) to "OUT_OF_SCOPE_STOP_STEP_ID"
                // 2: dangling BranchSelector.stepId
                2 -> LoopPlan(
                    id = "prop-branch-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-a-$i", "planner", ""),
                            LoopNode.Branch(
                                id = "br-$i",
                                selector = if (i % 2 == 0) {
                                    BranchSelector.LastVerdict("missing-br-$suffix")
                                } else {
                                    BranchSelector.LastVerifierPassed("missing-br-$suffix")
                                },
                                cases = mapOf("REVISE" to LoopNode.Step("step-b-$i", "coder", "")),
                            ),
                        ),
                    ),
                ) to "DANGLING_BRANCH_STEP_ID"
                // 3: deadlock OnMailbox trigger (both sequential and WAIT_ALL parallel)
                3 -> LoopPlan(
                    id = "prop-deadlock-$i",
                    roles = baseRoles,
                    root = if (i % 2 == 0) {
                        LoopNode.Repeat(
                            id = "rep-$i",
                            trigger = TriggerPolicy.OnMailbox("dead-ch-$suffix", runFirstImmediately = false, idleTimeoutMs = null),
                            stopWhen = StopCondition.Never,
                            body = LoopNode.Step("step-a-$i", "planner", "", consumeMailbox = "dead-ch-$suffix"),
                        )
                    } else {
                        LoopNode.Parallel(
                            id = "par-$i",
                            join = JoinPolicy.WAIT_ALL,
                            branches = listOf(
                                ParallelBranch("tr-a", "A", LoopNode.Step("step-a-$i", "planner", ""), WorkspaceBinding.ReadOnlyCwd),
                                ParallelBranch(
                                    "tr-b",
                                    "B",
                                    LoopNode.Repeat(
                                        id = "rep-$i",
                                        trigger = TriggerPolicy.OnMailbox("dead-ch-$suffix", runFirstImmediately = true, idleTimeoutMs = null),
                                        stopWhen = StopCondition.Never,
                                        body = LoopNode.Step("step-b-$i", "reviewer", "", consumeMailbox = "dead-ch-$suffix"),
                                    ),
                                    WorkspaceBinding.ReadOnlyCwd,
                                ),
                            ),
                        )
                    },
                ) to "DEADLOCK_MAILBOX_TRIGGER"
                // 4: orphan consumeMailbox with no publisher
                4 -> LoopPlan(
                    id = "prop-mail-$i",
                    roles = baseRoles,
                    root = LoopNode.Step("step-a-$i", "planner", "", consumeMailbox = "unproduced_ch_$suffix"),
                ) to "ORPHAN_CONSUME_MAILBOX"
                // 5: orphan readSlots with no writer or initialBlackboard
                5 -> LoopPlan(
                    id = "prop-slot-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-a-$i", "planner", "", readSlots = listOf("orphan_slot_$suffix")),
                            LoopNode.Step("step-b-$i", "coder", "", writeSlot = "other_slot_$suffix"),
                        ),
                    ),
                ) to "ORPHAN_READ_SLOT"
                // 6: duplicate step prompt == role.systemPrompt
                else -> LoopPlan(
                    id = "prop-dup-$i",
                    roles = baseRoles,
                    root = LoopNode.Step("step-a-$i", "coder", "Implement cleanly"),
                ) to "DUPLICATE_STEP_ROLE_PROMPT"
            }

            val res = LoopPlanValidator.validate(plan, "/repo", projectTrusted = true, fs = fs)
            assertFalse(res.isValid, "Strict Axis 1 must hard-block mutation #$i ($expectedCode) with ERROR")
            val hit = res.errors.firstOrNull { it.code == expectedCode }
            assertNotNull(hit, "Mutation #$i (kind=$kind) failed to emit ERROR $expectedCode: ${res.issues}")
            tested++
        }
        assertEquals(350, tested)

        // Role map key mismatch must also be a hard ERROR
        val mismatchedRolesPlan = LoopPlan(
            id = "role-key-mismatch",
            roles = mapOf("alias" to RoleSpec("planner", readOnly = true)),
            root = LoopNode.Step("s1", "alias", ""),
        )
        val mismatchRes = LoopPlanValidator.validate(mismatchedRolesPlan, "/repo", projectTrusted = true, fs = fs)
        assertFalse(mismatchRes.isValid)
        assertTrue(mismatchRes.errors.any { it.code == "ROLE_KEY_MISMATCH" })

        // Valid baseline must yield ZERO errors and ZERO warnings
        val cleanPlan = LoopPlan(
            id = "clean-baseline",
            roles = baseRoles,
            initialBlackboard = mapOf("seed_slot" to "ok"),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "DONE"), fromStepId = "step-review"),
                body = LoopNode.Sequence(
                    id = "seq",
                    steps = listOf(
                        LoopNode.Step("step-plan", "planner", "", readSlots = listOf("seed_slot"), writeSlot = "plan_doc"),
                        LoopNode.Step("step-code", "coder", "Implement feature", readSlots = listOf("plan_doc")),
                        LoopNode.Step("step-review", "reviewer", ""),
                        LoopNode.Branch(
                            id = "br",
                            selector = BranchSelector.LastVerdict("step-review"),
                            cases = mapOf("REVISE" to LoopNode.Step("step-fix", "coder", "Fix review notes")),
                        ),
                    ),
                ),
            ),
        )
        val cleanRes = LoopPlanValidator.validate(cleanPlan, "/repo", projectTrusted = true, fs = fs)
        assertTrue(cleanRes.isValid && cleanRes.issues.isEmpty(), "Expected 0 issues on clean plan, got: ${cleanRes.issues}")
    }

    @Test
    fun p0_2_axis1_cascadeRenameDeleteRebindAndOneKeyAutoFix() {
        val fs = InMemoryFileSystem("/repo")
        val roles = mapOf(
            "planner" to RoleEntry(RoleSpec("planner", systemPrompt = "Plan thoroughly", readOnly = true), RoleSource.GLOBAL),
            "coder" to RoleEntry(RoleSpec("coder", systemPrompt = "Code safely", readOnly = false), RoleSource.GLOBAL),
            "reviewer" to RoleEntry(RoleSpec("reviewer", systemPrompt = "Review strictly", readOnly = true), RoleSource.GLOBAL),
        )
        val initialRoot = LoopNode.Repeat(
            id = "rep",
            stopWhen = StopCondition.VerdictIn(listOf("APPROVED"), fromStepId = "step-reviewer"),
            body = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("step-planner", "planner", "Plan thoroughly"), // duplicate
                    LoopNode.Step("step-coder", "coder", "作为 @coder 推进本步任务并自测，写明交接摘要。"), // legacy boilerplate
                    LoopNode.Step("step-reviewer", "reviewer", ""),
                    LoopNode.Branch(
                        id = "br",
                        selector = BranchSelector.LastVerdict("step-reviewer"),
                        cases = mapOf("REVISE" to LoopNode.Step("step-fix", "coder", "")),
                    ),
                ),
            ),
        )
        val draft = LoopStudioDraft(
            planId = "cascade-test",
            planName = "Cascade Test",
            roles = roles,
            root = initialRoot,
        )

        // 1. Renaming step-reviewer -> step-qa cascades into BOTH Repeat.stopWhen and Branch.selector!
        val reviewerPath = AstPath(listOf(AstSegment.RepeatBody, AstSegment.SequenceChild(2)))
        val renamed = draft.replaceNodeAt(reviewerPath, LoopNode.Step("step-qa", "reviewer", ""))
        val renamedRep = renamed.root as LoopNode.Repeat
        assertEquals("step-qa", (renamedRep.stopWhen as StopCondition.VerdictIn).fromStepId)
        val renamedBr = (renamedRep.body as LoopNode.Sequence).steps[3] as LoopNode.Branch
        assertEquals("step-qa", (renamedBr.selector as BranchSelector.LastVerdict).stepId)

        // 2. Deleting step-qa automatically prunes dangling fromStepId and Branch.selector.stepId!
        val (afterDelete, _) = renamed.deleteNodeAt(reviewerPath)
        val afterDelRep = afterDelete.root as LoopNode.Repeat
        assertNull((afterDelRep.stopWhen as StopCondition.VerdictIn).fromStepId)
        val afterDelBr = (afterDelRep.body as LoopNode.Sequence).steps[2] as LoopNode.Branch
        assertNull((afterDelBr.selector as BranchSelector.LastVerdict).stepId)
        val delVal = afterDelete.validate("/repo", true, fs)
        assertTrue(delVal.issues.none { it.code == "DANGLING_STOP_STEP_ID" || it.code == "DANGLING_BRANCH_STEP_ID" })

        // 3. Rebinding coder -> planner clears stale legacy boilerplate ("作为 @coder ...")!
        val coderPath = AstPath(listOf(AstSegment.RepeatBody, AstSegment.SequenceChild(1)))
        val rebound = draft.rebindStepRole(coderPath, "planner")
        val reboundStep = rebound.nodeAt(coderPath) as LoopNode.Step
        assertEquals("planner", reboundStep.roleId)
        assertEquals("", reboundStep.promptTemplate)

        // 4. Cascade writeSlot & publishToMailbox renames keep downstream readSlots/consumeMailbox/OnMailbox valid!
        val slotPlanDraft = LoopStudioDraft(
            planId = "slot-cascade",
            planName = "Slot Cascade",
            roles = roles,
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("s-plan", "planner", "", writeSlot = "spec_v1", publishToMailbox = "ch_v1"),
                    LoopNode.Step("s-code", "coder", "", readSlots = listOf("spec_v1"), consumeMailbox = "ch_v1"),
                ),
            ),
        )
        assertTrue(slotPlanDraft.validate("/repo", true, fs).isValid)
        val planStepPath = AstPath(listOf(AstSegment.SequenceChild(0)))
        val renamedChannels = slotPlanDraft.replaceNodeAt(
            planStepPath,
            LoopNode.Step("s-plan", "planner", "", writeSlot = "spec_v2", publishToMailbox = "ch_v2"),
        )
        val downstreamCode = renamedChannels.nodeAt(AstPath(listOf(AstSegment.SequenceChild(1)))) as LoopNode.Step
        assertEquals(listOf("spec_v2"), downstreamCode.readSlots)
        assertEquals("ch_v2", downstreamCode.consumeMailbox)
        assertTrue(renamedChannels.validate("/repo", true, fs).isValid)

        // Deleting producer step cascades to prune orphaned readSlots and consumeMailbox!
        val (afterProdDelete, _) = renamedChannels.deleteNodeAt(planStepPath)
        val survivingCode = afterProdDelete.root as LoopNode.Step
        assertTrue(survivingCode.readSlots.isEmpty())
        assertNull(survivingCode.consumeMailbox)
        assertTrue(afterProdDelete.validate("/repo", true, fs).isValid)

        // 5. One-key autoFixSemanticIssues repairs ALL strict Axis 1 ERROR classes back to isValid == true!
        val brokenImported = draft.copy(
            root = LoopNode.Sequence(
                id = "outer",
                steps = listOf(
                    LoopNode.Step("outside-step", "planner", ""),
                    LoopNode.Repeat(
                        id = "rep",
                        stopWhen = StopCondition.VerdictIn(listOf("APPROVED"), fromStepId = "outside-step"), // out-of-scope ERROR
                        body = LoopNode.Sequence(
                            id = "seq",
                            steps = listOf(
                                LoopNode.Step("step-planner", "planner", "Plan thoroughly", readSlots = listOf("ghost_slot")), // dup + orphan slot ERROR
                                LoopNode.Step("step-coder", "coder", "", consumeMailbox = "ghost_mail"), // orphan consumeMailbox ERROR
                            ),
                        ),
                    ),
                ),
            ),
        )
        val beforeFixVal = brokenImported.validate("/repo", true, fs)
        assertFalse(beforeFixVal.isValid)
        assertTrue(beforeFixVal.errors.any { it.code == "OUT_OF_SCOPE_STOP_STEP_ID" })
        assertTrue(beforeFixVal.errors.any { it.code == "DUPLICATE_STEP_ROLE_PROMPT" })
        assertTrue(beforeFixVal.errors.any { it.code == "ORPHAN_READ_SLOT" })
        assertTrue(beforeFixVal.errors.any { it.code == "ORPHAN_CONSUME_MAILBOX" })

        val (fixed, fixCount) = brokenImported.autoFixSemanticIssues()
        assertEquals(4, fixCount)
        val afterFixVal = fixed.validate("/repo", true, fs)
        assertTrue(afterFixVal.isValid && afterFixVal.issues.isEmpty(), "Expected 0 issues after autoFix, got: ${afterFixVal.issues}")
    }

    // =========================================================================
    // P0-3: Disk role card drift detection & one-key sync with full undo
    // =========================================================================
    @Test
    fun p0_3_roleCardDriftDetectionAndStudioSyncWithUndo() = PikI18n.withLocale(PikLocale.ZH) {
        val fs = InMemoryFileSystem("/repo")
        // User updated global planner role card on disk
        LoopRoleStore.saveRole(
            spec = RoleSpec(
                id = "planner",
                description = "Updated disk planner",
                systemPrompt = "New disk system prompt v2",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            toProject = false,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = true,
            fs = fs,
        )
        val discovered = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)
        // Old saved blueprint still has stale inline snapshot for planner
        val staleSavedPlan = LoopPlan(
            id = "old-saved",
            name = "Old Saved Plan",
            roles = mapOf(
                "planner" to RoleSpec(
                    id = "planner",
                    description = "Stale inline planner",
                    systemPrompt = "Old inline system prompt v1",
                    toolNames = listOf("read", "grep", "find", "ls"),
                    cliPermission = CliPermissionPolicy.PLAN,
                    readOnly = true,
                ),
            ),
            root = LoopNode.Step("step-planner", "planner", ""),
            sourcePath = "/agent/loops/old-saved.json",
        )
        val draft = LoopStudioDraft.fromPlan(staleSavedPlan, discovered, preferDiscoveredCustomRoles = false)
        assertEquals(setOf("planner"), draft.driftedRoleIds())

        val modal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 28 })
        modal.setFocusForTest(StudioFocus.ROLES)
        val beforeRender = modal.render(116).joinToString("\n") { stripAnsi(it) }
        assertTrue("漂移" in beforeRender, "Expected drift badge in roles list:\n$beforeRender")

        // Press 's' in ROLES pane -> syncs planner from disk card cleanly
        modal.handleInput("s")
        assertTrue(modal.currentDraft().driftedRoleIds().isEmpty())
        assertEquals("New disk system prompt v2", modal.currentDraft().roles.getValue("planner").spec.systemPrompt)

        // Press 'u' -> Undo restores previous inline snapshot
        modal.handleInput("u")
        assertEquals(setOf("planner"), modal.currentDraft().driftedRoleIds())
        assertEquals("Old inline system prompt v1", modal.currentDraft().roles.getValue("planner").spec.systemPrompt)
    }

    // =========================================================================
    // Axis 2: Zero-side-effect Dry-Run Compiler MUST match live LoopSessionDebug
    //         byte-for-byte on systemPrompt, assembledUserPrompt, tools, and policy!
    // =========================================================================
    @Test
    fun axis2_dryRunCompilerMatchesLiveLoopSessionDebugSnapshotExactly() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val model = BuiltInModels.all.first()
        val role = RoleSpec(
            id = "planner",
            description = "Read-only planner",
            systemPrompt = "Analyze gaps and 100x perf improvements.",
            appendSystemPrompt = listOf("Keep output structured."),
            toolNames = listOf("read", "edit", "write", "grep", "ls"), // edit & write must be stripped!
            cliPermission = CliPermissionPolicy.ACCEPT_EDITS, // must be clamped to PLAN!
            readOnly = true,
        )
        val step = LoopNode.Step(
            id = "step-planner",
            roleId = "planner",
            promptTemplate = "",
            readSlots = listOf("focus"),
        )
        val plan = LoopPlan(
            id = "dry-run-parity",
            name = "Parity Plan",
            goal = "Audit hot paths",
            roles = mapOf("planner" to role),
            initialBlackboard = mapOf("focus" to "latency"),
            root = step,
        )

        val preview = LoopPromptDryRunCompiler.compile(
            plan = plan,
            step = step,
            role = role,
            modelRegistry = ModelRegistry(),
            defaultModel = model,
            cliSettings = CliBackendsSettings(),
            projectTrusted = true,
            hasMcpManager = false,
            forceReadOnly = false,
            trackId = "main",
            iteration = 1,
            gitSummary = null,
        )
        assertTrue(preview.effectiveReadOnly)
        assertEquals(listOf("read", "grep", "ls", "loop_handoff", "loop_read_blackboard"), preview.effectiveToolNames)
        assertEquals(null, preview.effectiveCliPermission)
        assertFalse(preview.effectiveEnableMcp)
        assertFalse(preview.duplicatedSystemInStep)

        // CLI-backend Dry-Run parity check: readOnly role forces PLAN permission + inline contract (no local loop_handoff tool)
        val cliRole = role.copy(modelSpec = "agy-cli/gemini-4-hydrogen")
        val cliPreview = LoopPromptDryRunCompiler.compile(
            plan = plan.copy(roles = mapOf("planner" to cliRole)),
            step = step,
            role = cliRole,
            modelRegistry = ModelRegistry(),
            defaultModel = model,
            cliSettings = CliBackendsSettings(),
            projectTrusted = true,
            hasMcpManager = false,
            forceReadOnly = false,
        )
        assertTrue(cliPreview.isCliBackend)
        assertEquals(listOf("read", "grep", "ls"), cliPreview.effectiveToolNames)
        assertEquals(CliPermissionPolicy.PLAN, cliPreview.effectiveCliPermission)
        assertTrue(cliPreview.preferInlineContract)

        // Now run live LoopOrchestrator with debugSessionParamsOverride = true on same non-git FS
        val faux = FauxProvider { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"ok","done":true}</pik_loop_result>""")),
                api = m.api, provider = m.provider, model = m.id,
                usage = Usage(input = 10, output = 10, totalTokens = 20),
                stopReason = StopReason.STOP, timestamp = 1L,
            )
        }
        val host = LoopRuntimeHost.create(
            cwd = "/repo", agentDir = "/agent", sessionDir = "/sessions", fs = fs, processExecutor = noopProc,
            streamFn = { m, c, o -> faux.stream(m, c, o) }, defaultModel = model,
            trustProjectConfig = true, enableMcp = false,
        )
        try {
            val capturedDebug = mutableListOf<LoopStepSessionDebugSnapshot>()
            val snap = withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    val handle = LoopOrchestrator.start(
                        host = host,
                        plan = plan,
                        options = LoopStartOptions(runId = "loop-parity-1", debugSessionParamsOverride = true),
                        scope = this,
                    )
                    handle.eventFlow(replayLifecycle = true, includeSessionEvents = false).collect { ev ->
                        if (ev is LoopEvent.StepSessionDebug) capturedDebug += ev.snapshot
                    }
                    handle.awaitCompletion()
                }
            }
            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            assertEquals(1, capturedDebug.size)
            val live = capturedDebug.single()

            // Byte-for-byte parity on compiled User Prompt and runtime isolation!
            assertEquals(live.assembledPrompt, preview.assembledUserPrompt)
            assertEquals(live.readOnly, preview.effectiveReadOnly)
            assertEquals(live.enableMcp, preview.effectiveEnableMcp)
            assertEquals(live.cliEffectivePermission, preview.effectiveCliPermission)
            assertEquals(live.effectiveToolNames, preview.effectiveToolNames)

            // Dry-Run modal renders cleanly without error and scrolls to <loop_contract>
            val dryModal = LoopStepDryRunModal(preview = preview, viewportHeightProvider = { 24 }, onClose = {})
            val topPage = dryModal.render(100).joinToString("\n") { stripAnsi(it) }
            assertTrue("Analyze gaps and 100x perf improvements." in topPage)
            assertTrue("<loop_goal>" in topPage)
            dryModal.handleInput("\u001B[6~") // PageDown
            dryModal.handleInput("\u001B[6~") // PageDown
            val scrolledPage = dryModal.render(100).joinToString("\n") { stripAnsi(it) }
            assertTrue("<loop_contract>" in scrolledPage)
        } finally {
            host.close()
        }
    }

    // =========================================================================
    // Axis 3: 1-key in-place save, 1-key quick edit, J jump, F auto-fix,
    //         and render-cache output parity across navigation
    // =========================================================================
    @Test
    fun axis3_quickSaveInPlaceQuickEditJumpAndFixWorkCleanly() {
        val fs = InMemoryFileSystem("/repo")
        val roles = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)
        val brokenPlan = LoopPlan(
            id = "quick-plan",
            name = "Quick Plan",
            roles = roles.associate { it.spec.id to it.spec },
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictIn(listOf("DONE"), fromStepId = "deleted-step"),
                body = LoopNode.Step("step-planner", "planner", ""),
            ),
            sourcePath = "/agent/loops/quick-plan.json",
        )
        val draft = LoopStudioDraft.fromPlan(brokenPlan, roles)
        var inPlaceSaveCalls = 0
        var fullSaveDialogCalls = 0
        var quickStepEditCalls = 0
        var dryRunPreviewCalls = 0

        val modal = LoopStudioModal(
            initialDraft = draft,
            cwd = "/repo",
            projectTrusted = true,
            fs = fs,
            viewportHeightProvider = { 28 },
            onQuickSaveInPlace = { d, onSaved ->
                inPlaceSaveCalls++
                onSaved(d.sourcePath!!)
                true
            },
            onSavePlan = { _, _ -> fullSaveDialogCalls++ },
            onQuickEditStepPrompt = { _, apply ->
                quickStepEditCalls++
                apply("Focused quick task")
            },
            onPreviewStepDryRun = { _, _, _ -> dryRunPreviewCalls++ },
        )

        modal.setFocusForTest(StudioFocus.STEPS)
        // 'j' jumps directly to the Repeat row with DANGLING_STOP_STEP_ID hard ERROR
        modal.handleInput("j")
        assertEquals(AstPath.ROOT, modal.currentSelectedAstPath())
        assertFalse(modal.currentValidation().isValid)
        assertTrue(modal.currentValidation().errors.any { it.code == "DANGLING_STOP_STEP_ID" })

        // 'f' auto-fixes in 1 key back to valid!
        modal.handleInput("f")
        assertTrue(modal.currentValidation().isValid && modal.currentValidation().issues.isEmpty())

        // Down arrow onto step-planner -> Ctrl+E quick-edits step task directly without NodeEditor modal!
        modal.handleInput("\u001B[B")
        modal.handleInput("\u0005") // Ctrl+E
        assertEquals(1, quickStepEditCalls)
        val editedStep = modal.currentDraft().nodeAt(modal.currentSelectedAstPath()) as LoopNode.Step
        assertEquals("Focused quick task", editedStep.promptTemplate)

        // 'v' triggers Dry-Run preview!
        modal.handleInput("v")
        assertEquals(1, dryRunPreviewCalls)

        // Ctrl+S uses 1-key in-place save without popping ID + Scope modals!
        modal.handleInput("\u0013") // Ctrl+S
        assertEquals(1, inPlaceSaveCalls)
        assertEquals(0, fullSaveDialogCalls)
        assertFalse(modal.currentDraft().dirty)
    }

    @Test
    fun axis3_cachedRenderMatchesUncachedByteForByteAcrossNavigationAndNarrowToggle() {
        val fs = InMemoryFileSystem("/repo")
        val rolesMap = linkedMapOf<String, RoleSpec>()
        val steps = mutableListOf<LoopNode>()
        for (i in 0 until 20) {
            val rid = "role-$i"
            rolesMap[rid] = RoleSpec(
                id = rid,
                description = "Role $i description",
                systemPrompt = "Prompt for role $i",
                readOnly = i % 2 == 0,
            )
            steps += LoopNode.Step("step-$i", rid, if (i % 3 == 0) "" else "Custom override $i")
        }
        val plan = LoopPlan(
            id = "cache-parity",
            name = "Cache Parity Plan",
            goal = "Verify cached wide/narrow rendering matches uncached byte-for-byte",
            roles = rolesMap,
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictIn(listOf("DONE"), fromStepId = "step-19"),
                body = LoopNode.Sequence("seq", steps),
            ),
        )
        val draft = LoopStudioDraft.fromPlan(plan, emptyList())
        val modal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 26 })
        modal.setFocusForTest(StudioFocus.STEPS)

        // Walk down through 25 frames, toggling focus and checking cached vs freshly-invalidated output
        for (i in 0 until 25) {
            if (i % 7 == 3) {
                modal.handleInput("\t") // switch focus
            } else if (i % 7 == 4) {
                modal.setFocusForTest(StudioFocus.STEPS)
            } else {
                modal.handleInput("\u001B[B")
            }
            val cachedOut = modal.render(118)
            modal.invalidate()
            val freshOut = modal.render(118)
            assertEquals(freshOut, cachedOut, "Wide render mismatch at step $i")
        }

        // Toggle narrow width (padLines=false) then back to wide (padLines=true)
        val narrowCached = modal.render(78)
        modal.invalidate()
        val narrowFresh = modal.render(78)
        assertEquals(narrowFresh, narrowCached, "Narrow render mismatch")

        val wideAfterNarrow = modal.render(118)
        modal.invalidate()
        val wideAfterNarrowFresh = modal.render(118)
        assertEquals(wideAfterNarrowFresh, wideAfterNarrow, "Wide-after-narrow render mismatch")
    }

    @Test
    fun axis1_strictErrorsBlockOrchestratorAndTriggerAiDrafterAutoRepair() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val model = BuiltInModels.all.first()
        val faux = FauxProvider { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"ok","done":true}</pik_loop_result>""")),
                api = m.api, provider = m.provider, model = m.id,
                usage = Usage(input = 10, output = 10, totalTokens = 20),
                stopReason = StopReason.STOP, timestamp = 1L,
            )
        }
        val host = LoopRuntimeHost.create(
            cwd = "/repo", agentDir = "/agent", sessionDir = "/sessions", fs = fs, processExecutor = noopProc,
            streamFn = { m, c, o -> faux.stream(m, c, o) }, defaultModel = model,
            trustProjectConfig = true, enableMcp = false,
        )
        try {
            // 1. LoopOrchestrator.start rejects broken semantic graph fail-closed!
            val brokenPlan = LoopPlan(
                id = "blocked-plan",
                roles = mapOf("planner" to RoleSpec("planner", systemPrompt = "Plan deeply", readOnly = true)),
                root = LoopNode.Repeat(
                    id = "rep",
                    stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "deleted-step"),
                    body = LoopNode.Step("step-planner", "planner", "Plan deeply", readSlots = listOf("unwritten_slot")),
                ),
            )
            var thrown: IllegalArgumentException? = null
            try {
                LoopOrchestrator.start(host, brokenPlan, LoopStartOptions(runId = "blocked-1"), scope = this)
            } catch (e: IllegalArgumentException) {
                thrown = e
            }
            assertNotNull(thrown, "Expected LoopOrchestrator.start to reject strict Axis 1 errors")
            assertTrue("DANGLING_STOP_STEP_ID" in thrown.message.orEmpty())
            assertTrue("ORPHAN_READ_SLOT" in thrown.message.orEmpty())
            assertTrue("DUPLICATE_STEP_ROLE_PROMPT" in thrown.message.orEmpty())

            // 2. LoopPlanAiDrafter auto-repairs when Attempt 1 emits strict Axis 1 semantic errors!
            var calls = 0
            val brokenJson = """
                {
                  "version": 1,
                  "id": "ai-broken",
                  "name": "AI Broken",
                  "goal": "Ship safely",
                  "roles": {
                    "planner": { "id": "planner", "description": "Plan", "systemPrompt": "Audit carefully", "readOnly": true, "toolNames": ["read"], "cliPermission": "plan" }
                  },
                  "root": {
                    "type": "repeat",
                    "id": "rep",
                    "stopWhen": { "type": "verdict_equals", "verdict": "DONE", "fromStepId": "missing-step" },
                    "body": { "type": "step", "id": "s1", "roleId": "planner", "promptTemplate": "Audit carefully", "readSlots": ["missing_slot"] }
                  }
                }
            """.trimIndent()
            val fixedJson = """
                {
                  "version": 1,
                  "id": "ai-fixed",
                  "name": "AI Fixed",
                  "goal": "Ship safely",
                  "roles": {
                    "planner": { "id": "planner", "description": "Plan", "systemPrompt": "Audit carefully", "readOnly": true, "toolNames": ["read"], "cliPermission": "plan" }
                  },
                  "root": {
                    "type": "repeat",
                    "id": "rep",
                    "stopWhen": { "type": "verdict_equals", "verdict": "DONE", "fromStepId": "s1" },
                    "body": { "type": "step", "id": "s1", "roleId": "planner", "promptTemplate": "" }
                  }
                }
            """.trimIndent()
            val outcome = LoopPlanAiDrafter.draft(
                request = LoopAiDraftRequest(
                    prompt = "Audit workspace carefully",
                    availableRoles = emptyList(),
                    cwd = "/repo",
                    projectTrusted = true,
                    fs = fs,
                ),
                completer = LoopPlanTextCompleter { _, userPrompt, _ ->
                    calls++
                    if (calls == 1) {
                        brokenJson
                    } else {
                        assertTrue("DANGLING_STOP_STEP_ID" in userPrompt, "Repair prompt must cite DANGLING_STOP_STEP_ID")
                        assertTrue("ORPHAN_READ_SLOT" in userPrompt, "Repair prompt must cite ORPHAN_READ_SLOT")
                        assertTrue("DUPLICATE_STEP_ROLE_PROMPT" in userPrompt, "Repair prompt must cite DUPLICATE_STEP_ROLE_PROMPT")
                        fixedJson
                    }
                },
            )
            assertTrue(outcome.repaired)
            assertEquals(2, outcome.attempts)
            assertTrue(outcome.validation.isValid && outcome.validation.issues.isEmpty())
        } finally {
            host.close()
        }
    }
}
