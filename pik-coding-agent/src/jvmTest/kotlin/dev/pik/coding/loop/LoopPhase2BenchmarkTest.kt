package dev.pik.coding.loop

import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.modes.interactive.loop.StudioFocus
import dev.pik.coding.platform.InMemoryFileSystem
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reproducible Before/After benchmark harness for Loop Studio & Validator Phase 2 axes
 * (follows `benchmark-checklist`: warmup + >=7 measured runs, median + min..max range,
 * verified work counts, zero errors, CPU/alloc/GC telemetry).
 *
 * Run via:
 * `./gradlew :pik-coding-agent:jvmTest --tests "dev.pik.coding.loop.LoopPhase2BenchmarkTest.runPhase2Benchmarks" -Dpik.loop.p2.bench=true -Dpik.bench.label=before --info`
 */
class LoopPhase2BenchmarkTest {

    private data class WorkResult(
        val workCount: Long,
        val errors: Long,
        val checksum: Long,
        val detail: String = "",
    )

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val work: WorkResult,
    )

    private fun threadAllocBytes(tid: Long): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        return bean.getThreadAllocatedBytes(tid)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun runTimed(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> WorkResult,
    ): Sample {
        val tb = ManagementFactory.getThreadMXBean()
        if (tb.isThreadCpuTimeSupported && !tb.isThreadCpuTimeEnabled) {
            runCatching { tb.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) { bh = bh * 31L + block().checksum }

        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            @Suppress("DEPRECATION")
            val tid0 = Thread.currentThread().id
            val alloc0 = threadAllocBytes(tid0)
            val cpu0 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()
            val work = block()
            val t1 = System.nanoTime()
            @Suppress("DEPRECATION")
            val tid1 = Thread.currentThread().id
            val sameThread = tid0 == tid1
            val cpu1 = if (sameThread && tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val alloc1 = if (sameThread) threadAllocBytes(tid1) else -1L
            val gc1 = gcCount()
            bh = bh * 31L + work.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (sameThread && cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (sameThread && alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                work = work,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.filter { it >= 0.0 }.sorted()
        val allocs = samples.map { it.allocMB }.filter { it >= 0.0 }.sorted()
        val mid = samples.size / 2
        val totalErrors = samples.sumOf { it.work.errors }
        val totalGcs = samples.sumOf { it.gcCount }
        val last = samples.last().work
        val medCpu = if (cpus.isNotEmpty()) cpus[cpus.size / 2] else -1.0
        val medAlloc = if (allocs.isNotEmpty()) allocs[allocs.size / 2] else -1.0
        println(
            String.format(
                Locale.US,
                "LOOP_P2_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|cpuMs=%.3f|allocMB=%.3f|gc=%d|work=%d|errors=%d|detail=%s|bh=%d",
                name,
                label,
                runs,
                walls[mid],
                walls.first(),
                walls.last(),
                medCpu,
                medAlloc,
                totalGcs,
                last.workCount,
                totalErrors,
                last.detail,
                bh,
            ),
        )
        assertEquals(0L, totalErrors, "Benchmark $name reported errors")
        return samples[mid]
    }

    private fun buildLargeStudioDraft(roleCount: Int = 100, stepCount: Int = 50): Pair<LoopStudioDraft, InMemoryFileSystem> {
        val fs = InMemoryFileSystem("/repo")
        val rolesMap = LinkedHashMap<String, RoleEntry>(roleCount)
        for (i in 0 until roleCount) {
            val id = "role-${i.toString().padStart(3, '0')}"
            val readOnly = i % 3 == 0
            val src = when (i % 4) {
                0 -> RoleSource.GLOBAL
                1 -> RoleSource.PROJECT
                2 -> RoleSource.AI_DRAFT
                else -> RoleSource.PLAN_INLINE
            }
            rolesMap[id] = RoleEntry(
                spec = RoleSpec(
                    id = id,
                    description = "Specialist role #$i covering module ${i % 10} diagnostics and verification",
                    systemPrompt = "You are specialist #$i. Follow strict invariants, benchmark changes, and report crisp handoffs.",
                    toolNames = if (readOnly) listOf("read", "grep", "find", "ls") else null,
                    cliPermission = if (readOnly) CliPermissionPolicy.PLAN else CliPermissionPolicy.ACCEPT_EDITS,
                    readOnly = readOnly,
                ),
                source = src,
            )
        }

        val seqSteps = ArrayList<LoopNode>(stepCount)
        for (i in 0 until stepCount) {
            val rid = "role-${(i % roleCount).toString().padStart(3, '0')}"
            if (i % 10 == 4) {
                seqSteps += LoopNode.Parallel(
                    id = "par-$i",
                    workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                    branches = listOf(
                        ParallelBranch(
                            trackId = "tr-a-$i",
                            label = "Track A $i",
                            workspace = WorkspaceBinding.GitWorktree(),
                            node = LoopNode.Step("step-pa-$i", rid, "Execute parallel branch A #$i"),
                        ),
                        ParallelBranch(
                            trackId = "tr-b-$i",
                            label = "Track B $i",
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Step("step-pb-$i", "role-000", ""),
                        ),
                    ),
                )
            } else {
                seqSteps += LoopNode.Step(
                    id = "step-$i",
                    roleId = rid,
                    promptTemplate = if (i % 2 == 0) "" else "Refine module $i and verify benchmarks",
                    readSlots = if (i > 0 && i % 5 == 0) listOf("slot_${i - 1}") else emptyList(),
                    writeSlot = if (i % 5 == 4) "slot_$i" else null,
                )
            }
        }
        val root = LoopNode.Repeat(
            id = "main-repeat",
            stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "DONE"), fromStepId = "step-${stepCount - 1}"),
            guardrails = LoopGuardrails(maxIterations = 5),
            body = LoopNode.Sequence(id = "main-seq", steps = seqSteps),
        )
        val draft = LoopStudioDraft(
            planId = "large-studio-bench",
            planName = "Large Studio Benchmark Plan",
            description = "100 roles x 50 steps benchmark blueprint",
            goal = "Measure studio navigation, filtering, and rendering throughput",
            roles = rolesMap,
            root = root,
            dirty = true,
        )
        return draft to fs
    }

    private fun buildSemanticMutationCorpus(count: Int = 210): List<Pair<String, LoopPlan>> {
        val baseRoles = mapOf(
            "planner" to RoleSpec(
                id = "planner",
                description = "Planner",
                systemPrompt = "Analyze gaps and 100x perf improvements",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            "coder" to RoleSpec(
                id = "coder",
                description = "Coder",
                systemPrompt = "Implement and benchmark safely",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
        )
        val corpus = ArrayList<Pair<String, LoopPlan>>(count)
        for (i in 0 until count) {
            val kind = i % 7
            val plan = when (kind) {
                // 0: dangling stopWhen.fromStepId
                0 -> LoopPlan(
                    id = "mut-stop-$i",
                    roles = baseRoles,
                    root = LoopNode.Repeat(
                        id = "rep-$i",
                        stopWhen = StopCondition.VerdictIn(listOf("APPROVED", "DONE"), fromStepId = "step-deleted-$i"),
                        body = LoopNode.Sequence(
                            id = "seq-$i",
                            steps = listOf(
                                LoopNode.Step("step-planner", "planner", ""),
                                LoopNode.Step("step-coder", "coder", ""),
                            ),
                        ),
                    ),
                )
                // 1: out-of-scope stopWhen.fromStepId
                1 -> LoopPlan(
                    id = "mut-scope-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-planner", "planner", ""),
                            LoopNode.Repeat(
                                id = "rep-$i",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-planner"),
                                body = LoopNode.Step("step-coder", "coder", ""),
                            ),
                        ),
                    ),
                )
                // 2: dangling BranchSelector.stepId
                2 -> LoopPlan(
                    id = "mut-branch-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-planner", "planner", ""),
                            LoopNode.Branch(
                                id = "br-$i",
                                selector = BranchSelector.LastVerdict(stepId = "step-missing-$i"),
                                cases = mapOf("REVISE" to LoopNode.Step("step-coder", "coder", "")),
                            ),
                        ),
                    ),
                )
                // 3: deadlock OnMailbox with no producer and no idleTimeoutMs
                3 -> LoopPlan(
                    id = "mut-mailbox-$i",
                    roles = baseRoles,
                    root = LoopNode.Repeat(
                        id = "rep-$i",
                        trigger = TriggerPolicy.OnMailbox(channel = "ghost-ch-$i", runFirstImmediately = false, idleTimeoutMs = null),
                        stopWhen = StopCondition.Never,
                        body = LoopNode.Step("step-planner", "planner", "", consumeMailbox = "ghost-ch-$i"),
                    ),
                )
                // 4: orphan consumeMailbox with no publisher
                4 -> LoopPlan(
                    id = "mut-consume-$i",
                    roles = baseRoles,
                    root = LoopNode.Step("step-planner", "planner", "", consumeMailbox = "orphan-ch-$i"),
                )
                // 5: orphan readSlots with no writer and not in initialBlackboard
                5 -> LoopPlan(
                    id = "mut-slot-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-planner", "planner", "", readSlots = listOf("unwritten_slot_$i")),
                            LoopNode.Step("step-coder", "coder", ""),
                        ),
                    ),
                )
                // 6: duplicate step promptTemplate == role.systemPrompt
                else -> LoopPlan(
                    id = "mut-dup-$i",
                    roles = baseRoles,
                    root = LoopNode.Sequence(
                        id = "seq-$i",
                        steps = listOf(
                            LoopNode.Step("step-planner", "planner", "Analyze gaps and 100x perf improvements"),
                            LoopNode.Step("step-coder", "coder", "Implement and benchmark safely"),
                        ),
                    ),
                )
            }
            corpus += "kind-$kind" to plan
        }
        return corpus
    }

    @Test
    fun smokeCheck() {
        val (draft, fs) = buildLargeStudioDraft(roleCount = 20, stepCount = 12)
        val modal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 28 })
        modal.setFocusForTest(StudioFocus.STEPS)
        val lines = modal.render(120)
        assertTrue(lines.isNotEmpty())
    }

    @Test
    fun runPhase2Benchmarks() {
        val enabled = System.getProperty("pik.loop.p2.bench")?.equals("true", ignoreCase = true) == true ||
            System.getenv("PIK_LOOP_P2_BENCH")?.equals("true", ignoreCase = true) == true
        if (!enabled) return
        val label = System.getProperty("pik.bench.label") ?: System.getenv("PIK_BENCH_LABEL") ?: "run"
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val (draft, fs) = buildLargeStudioDraft(roleCount = 100, stepCount = 50)
            val corpus = buildSemanticMutationCorpus(count = 210)

            // Bench 1: 1,000 Studio navigation + wide 120-col render frames (100 roles x 50 steps)
            runTimed("studio_nav_render_1000", label, warmup = 2, runs = 7) {
                val modal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 30 })
                modal.setFocusForTest(StudioFocus.STEPS)
                var checksum = 0L
                var frames = 0L
                for (i in 0 until 1000) {
                    if (i % 2 == 0) {
                        modal.handleInput("\u001B[B") // Down
                    } else if (i % 5 == 0) {
                        modal.setFocusForTest(StudioFocus.ROLES)
                        modal.handleInput("\u001B[B")
                        modal.setFocusForTest(StudioFocus.STEPS)
                    } else {
                        modal.handleInput("\u001B[A") // Up
                    }
                    val rendered = modal.render(120)
                    checksum = checksum * 31L + rendered.size + rendered.first().length + rendered.last().length
                    frames++
                }
                WorkResult(workCount = frames, errors = 0L, checksum = checksum, detail = "roles=100,steps=50")
            }

            // Bench 1b: Full 50-step continuous sweep (500 Down + 500 Up = 1,000 frames touching every step & scrolling)
            runTimed("studio_full_sweep_1000", label, warmup = 2, runs = 7) {
                val modal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 30 })
                modal.setFocusForTest(StudioFocus.STEPS)
                var checksum = 0L
                var frames = 0L
                val seenPaths = HashSet<AstPath>(64)
                for (i in 0 until 1000) {
                    if (i < 500) {
                        modal.handleInput("\u001B[B") // Down continuously through all AST rows
                    } else {
                        modal.handleInput("\u001B[A") // Up continuously back through all AST rows
                    }
                    seenPaths += modal.currentSelectedAstPath()
                    val rendered = modal.render(120)
                    checksum = checksum * 31L + rendered.size + rendered[4].length + rendered.last().length
                    frames++
                }
                val err = if (seenPaths.size >= 40) 0L else 1L
                WorkResult(workCount = frames, errors = err, checksum = checksum, detail = "roles=100,distinctAst=${seenPaths.size}")
            }

            // Bench 2: 210 mutated AST validations + 7-class strict ERROR hard-block audit
            runTimed("validator_210_mutated_plans", label, warmup = 2, runs = 7) {
                val blockedKinds = HashSet<String>()
                var totalErrors = 0L
                var checksum = 0L
                for ((kind, plan) in corpus) {
                    val res = LoopPlanValidator.validate(plan, "/repo", projectTrusted = true, fs = fs)
                    if (!res.isValid) {
                        blockedKinds += kind
                        totalErrors += res.errors.size
                    }
                    checksum = checksum * 31L + res.errors.size
                }
                val err = if (blockedKinds.size == 7) 0L else 1L
                WorkResult(
                    workCount = corpus.size.toLong(),
                    errors = err,
                    checksum = checksum,
                    detail = "hardBlockedClasses=${blockedKinds.size}/7,hardErrors=$totalErrors",
                )
            }

            // Bench 3: Starter preset prompt duplication audit
            PikI18n.withLocale(PikLocale.ZH) {
                runTimed("starter_prompt_dedup_audit", label, warmup = 1, runs = 5) {
                    val plan = LoopPresets.ringPipeline("Advance workspace")
                    val seq = (plan.root as LoopNode.Repeat).body as LoopNode.Sequence
                    var dupChars = 0L
                    var totalSysChars = 0L
                    for (node in seq.steps) {
                        val st = node as LoopNode.Step
                        val sys = plan.roles[st.roleId]?.systemPrompt?.trim().orEmpty()
                        totalSysChars += sys.length
                        if (st.promptTemplate.trim() == sys && sys.isNotEmpty()) {
                            dupChars += st.promptTemplate.trim().length
                        }
                    }
                    val pct = if (totalSysChars == 0L) 0L else (dupChars * 100L) / totalSysChars
                    WorkResult(
                        workCount = seq.steps.size.toLong(),
                        errors = 0L,
                        checksum = dupChars * 31L + totalSysChars,
                        detail = "dupChars=$dupChars/$totalSysChars(${pct}%)",
                    )
                }
            }

            // Bench 4: 200 zero-side-effect Dry-Run prompt compilations
            val starterPlan = LoopPresets.ringPipeline("Benchmark dry-run compile speed")
            val plannerStep = ((starterPlan.root as LoopNode.Repeat).body as LoopNode.Sequence).steps.first() as LoopNode.Step
            val plannerRole = starterPlan.roles.getValue("planner")
            runTimed("dry_run_compile_200", label, warmup = 2, runs = 7) {
                var checksum = 0L
                for (i in 0 until 200) {
                    val preview = LoopPromptDryRunCompiler.compile(
                        plan = starterPlan,
                        step = plannerStep,
                        role = plannerRole,
                        projectTrusted = true,
                        iteration = (i % 5) + 1,
                    )
                    checksum = checksum * 31L + preview.systemPromptChars + preview.userPromptChars + preview.estimatedTotalTokens
                }
                WorkResult(workCount = 200L, errors = 0L, checksum = checksum, detail = "200_step_compilations")
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
