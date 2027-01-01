package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoopOrchestratorTest {

    private class FakeProcessExecutor(
        private val handler: suspend (command: String, cwd: String) -> ProcessResult,
    ) : ProcessExecutor {
        val commands = mutableListOf<Pair<String, String>>()
        private val lock: PikLock = createPikLock()

        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult {
            lock.withLock { commands += command to cwd }
            return handler(command, cwd)
        }
    }

    private fun testHost(
        fs: InMemoryFileSystem,
        processExecutor: ProcessExecutor,
        faux: FauxProvider,
    ): LoopRuntimeHost {
        val registry = ModelRegistry()
        val model = BuiltInModels.all.first()
        return LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = processExecutor,
            modelRegistry = registry,
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            defaultModel = model,
            trustProjectConfig = true,
            enableMcp = false,
            persistSessions = true,
        )
    }

    @Test
    fun freshSessionSelfLoopUsesHandoffToolTerminateAndVerifierVeto() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var verifyAttempt = 0
        val proc = FakeProcessExecutor { cmd, _ ->
            when {
                cmd.startsWith("git ") -> ProcessResult("", exitCode = 1)
                cmd == "run-tests" -> {
                    verifyAttempt++
                    if (verifyAttempt == 1) ProcessResult("AssertionError: expected 42", exitCode = 1)
                    else ProcessResult("All tests passed", exitCode = 0)
                }
                else -> ProcessResult("", exitCode = 0)
            }
        }
        val promptsSeen = mutableListOf<String>()
        var llmCalls = 0
        val faux = FauxProvider { model, ctx, _ ->
            llmCalls++
            val userText = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            promptsSeen += userText
            if (llmCalls == 1) {
                // Attempt 1 claims DONE via loop_handoff(terminate=true) -> verifier fails -> downgraded to REVISE!
                AssistantMessage(
                    content = listOf(
                        ToolCall(
                            id = "tc-1",
                            name = "loop_handoff",
                            arguments = buildJsonObject {
                                put("verdict", "DONE")
                                put("done", true)
                                put("summary", "Initial patch written")
                            },
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 100, output = 30, totalTokens = 130),
                    stopReason = StopReason.TOOL_USE,
                    timestamp = 1L,
                )
            } else {
                // Attempt 2 sees previous verifier failure in <previous_handoff>, fixes it and passes verifier!
                AssistantMessage(
                    content = listOf(
                        ToolCall(
                            id = "tc-2",
                            name = "loop_handoff",
                            arguments = buildJsonObject {
                                put("verdict", "DONE")
                                put("done", true)
                                put("summary", "Fixed assertion to 42")
                            },
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 110, output = 40, totalTokens = 150),
                    stopReason = StopReason.TOOL_USE,
                    timestamp = 2L,
                )
            }
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.selfLoop(
            goal = "Fix math bug",
            maxIterations = 5,
            verifierCommand = "run-tests",
        )
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-self-1"), scope = this)
        val finalSnap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, finalSnap.status)
        // Crucial: loop_handoff returned terminate=true so ONLY 2 LLM calls total (zero extra follow-up turn)!
        assertEquals(2, llmCalls)
        assertEquals(2, finalSnap.totalSteps)
        assertEquals(280L, finalSnap.totalTokens)
        assertTrue(promptsSeen[1].contains("AssertionError: expected 42"), "Round 2 prompt must include failed verifier tail")
        assertEquals("REVISE", finalSnap.recentSteps[0].verdict)
        assertEquals(false, finalSnap.recentSteps[0].verifierPassed)
        assertEquals("DONE", finalSnap.recentSteps[1].verdict)
        assertEquals(true, finalSnap.recentSteps[1].verifierPassed)
    }

    @Test
    fun multiRoleRingPipelineEnforcesReadOnlyToolStrippingAndApprovalLoop() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        val toolsByRole = LinkedHashMap<String, List<String>>()
        var reviewCount = 0

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val roleMatch = Regex("""role="([^"]+)"""").find(prompt)?.groupValues?.get(1) ?: "unknown"
            val toolDecls = ctx.messages.filterIsInstance<SystemMessage>().flatMap { it.toolsAdded.orEmpty() }
            toolsByRole[roleMatch] = toolDecls.map { it.name }

            val verdict = when (roleMatch) {
                "reviewer" -> {
                    reviewCount++
                    if (reviewCount == 1) "REVISE" else "APPROVED"
                }
                else -> "CONTINUE"
            }
            AssistantMessage(
                content = listOf(
                    TextContent(
                        """Worked as $roleMatch.<pik_loop_result>{"verdict":"$verdict","summary":"$roleMatch round $reviewCount"}</pik_loop_result>""",
                    ),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 50, output = 20, totalTokens = 70),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopPresets.ringPipeline(goal = "Implement auth", roleIds = listOf("planner", "coder", "reviewer"), maxIterations = 5)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-ring-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        // 2 full cycles: planner -> coder -> reviewer(REVISE) -> planner -> coder -> reviewer(APPROVED)
        assertEquals(6, snap.totalSteps)
        assertEquals(listOf("planner", "coder", "reviewer", "planner", "coder", "reviewer"), snap.recentSteps.map { it.roleId })
        val reviewerTools = toolsByRole.getValue("reviewer")
        assertFalse("write" in reviewerTools)
        assertFalse("edit" in reviewerTools)
        assertFalse("bash" in reviewerTools)
        assertFalse("powershell" in reviewerTools)
        assertTrue("read" in reviewerTools)
    }

    @Test
    fun defaultStarterRingRunsCoderEvenWhenPlannerReturnsDone() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 0) }
        val executedRoles = mutableListOf<String>()

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val roleMatch = Regex("""role="([^"]+)"""").find(prompt)?.groupValues?.get(1) ?: "unknown"
            executedRoles += roleMatch
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"$roleMatch done"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopPresets.ringPipeline(goal = "Optimize project", maxIterations = 3)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-starter-ring-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(listOf("planner", "coder"), executedRoles)
        assertEquals(2, snap.totalSteps)
    }

    @Test
    fun nestedPhasedSelfLoopRunsIndependentInnerIterations() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        var devStepCount = 0
        var qaStepCount = 0

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val currentRole = Regex("""<loop_step[^>]*role="([^"]+)"""").find(prompt)?.groupValues?.get(1) ?: ""
            val isDev = currentRole == "coder"
            val verdict = if (isDev) {
                devStepCount++
                if (devStepCount % 2 == 0) "READY_FOR_QA" else "CONTINUE"
            } else {
                qaStepCount++
                if (qaStepCount == 1) "REJECT" else "APPROVED"
            }
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"d=$devStepCount q=$qaStepCount"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 40, output = 10, totalTokens = 50),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.phasedNested(goal = "Build parser", maxOuterRounds = 4, maxInnerDevSteps = 4, maxInnerQaSteps = 2)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-phased-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        // Round 1: dev(1:CONTINUE), dev(2:READY_FOR_QA), qa(1:REJECT)
        // Round 2: dev(3:CONTINUE), dev(4:READY_FOR_QA), qa(2:APPROVED) -> outer terminates
        assertEquals(4, devStepCount)
        assertEquals(2, qaStepCount)
        assertEquals(6, snap.totalSteps)
    }

    @Test
    fun parallelDualLanesCommunicateViaOnMailboxAndExitCleanlyOnMailboxClose() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        val lock = createPikLock()
        var coderRounds = 0
        var auditorRounds = 0
        val auditorSeenPrompts = mutableListOf<String>()

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val isCoder = """role="coder"""" in prompt
            if (isCoder) {
                val r = lock.withLock { ++coderRounds }
                val verdict = if (r >= 2) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"$verdict","summary":"coder batch $r","mailChannel":"review_queue","mailMessage":"Review batch $r"}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 60, output = 20, totalTokens = 80),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                val r = lock.withLock {
                    auditorSeenPrompts += prompt
                    ++auditorRounds
                }
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"CONTINUE","summary":"audited batch $r","mailChannel":"fix_queue","mailMessage":"Looks clean $r"}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 50, output = 15, totalTokens = 65),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.parallelDual(goal = "Dual dev & audit", maxIterations = 5, useWorktree = false)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-par-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(2, coderRounds)
        assertTrue(auditorRounds >= 1, "Auditor must wake up on review_queue messages")
        assertTrue(auditorSeenPrompts.any { "Review batch" in it })
        assertEquals("true", snap.blackboard["writer_done"]?.value)
        assertEquals(0, snap.mailboxDepths["review_queue"] ?: 0)
    }

    @Test
    fun forkJoinConvergesParallelExplorersIntoJudgeStep() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        var judgePrompt = ""

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val text = when {
                """role="explorer-a"""" in prompt ->
                    """<pik_loop_result>{"verdict":"DONE","summary":"Option A uses AST"}</pik_loop_result>"""
                """role="explorer-b"""" in prompt ->
                    """<pik_loop_result>{"verdict":"DONE","summary":"Option B uses FSM"}</pik_loop_result>"""
                else -> {
                    judgePrompt = prompt
                    """<pik_loop_result>{"verdict":"DONE","summary":"Synthesized hybrid"}</pik_loop_result>"""
                }
            }
            AssistantMessage(
                content = listOf(TextContent(text)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 30, output = 10, totalTokens = 40),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.forkJoin(goal = "Compare designs", maxBranchIterations = 2)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-fj-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(3, snap.totalSteps)
        assertTrue("Option A uses AST" in judgePrompt, "Judge must receive findings_a from blackboard")
        assertTrue("Option B uses FSM" in judgePrompt, "Judge must receive findings_b from blackboard")
    }

    @Test
    fun resumeSkipsCompletedStepsAndContinuesFromInterruptedStep() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        val plan = LoopTestFixtures.selfLoop(goal = "Resumable task", maxIterations = 5)
        val store = LoopLedgerStore.forRun("run-resume-1", "/repo", fs = fs, sessionDir = "/sessions")
        val planHash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("run-resume-1", planHash, "/repo", null, 100L, plan))
        store.append { seq, ts -> LoopLedgerEntry.RunStarted(seq, ts, "run-resume-1", planHash, plan.goal, "/repo", null) }
        // Iteration 1 already committed
        store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, "sr-1", "main", "root/main-repeat#1/work", "work", "worker", 1) }
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-1",
                trackId = "main",
                nodePath = "root/main-repeat#1/work",
                stepId = "work",
                roleId = "worker",
                iteration = 1,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "Done step 1 before crash"),
                deltaTokens = 200L,
            )
        }
        // Iteration 2 started and crashed before StepCompleted
        store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, "sr-2", "main", "root/main-repeat#2/work", "work", "worker", 2) }

        val seenIterations = mutableListOf<String>()
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            seenIterations += prompt
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"Finished step 2 after resume"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 80, output = 20, totalTokens = 100),
                stopReason = StopReason.STOP,
                timestamp = 2L,
            )
        }

        val host = testHost(fs, proc, faux)
        val handle = LoopOrchestrator.resume(host, "run-resume-1", scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(1, seenIterations.size, "Iteration 1 must be skipped; only iteration 2 should run")
        assertTrue("""iteration="2"""" in seenIterations[0])
        assertTrue("interrupted mid-flight" in seenIterations[0])
        assertTrue("Done step 1 before crash" in seenIterations[0])
        assertEquals(2, snap.totalSteps)
        assertEquals(300L, snap.totalTokens)
    }

    @Test
    fun budgetMaxTotalTokensAndReuseRoleDeltaAccountingWorkAccurately() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        var stepIdx = 0
        val faux = FauxProvider { model, _, _ ->
            stepIdx++
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"step $stepIdx"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 100, output = 50, totalTokens = 150),
                stopReason = StopReason.STOP,
                timestamp = stepIdx.toLong(),
            )
        }
        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.selfLoop(
            goal = "Budget test",
            maxIterations = 10,
            sessionPolicy = SessionPolicy.ReuseRole(maxStepsPerSession = 5),
        ).copy(
            guardrails = LoopGuardrails(
                maxIterations = 10,
                maxTotalSteps = 10,
                maxTotalTokens = 400L,
                noProgressLimit = 0,
            ),
        )
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "run-budget-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        // 150 * 3 = 450 >= 400 -> stops after 3 steps; crucially NOT double-counted across reused session!
        assertEquals(LoopRunStatus.STOPPED, snap.status)
        assertEquals(3, snap.totalSteps)
        assertEquals(450L, snap.totalTokens)
    }

    @Test
    fun pauseStepOnceAndInjectDirectiveControlFlow() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val proc = FakeProcessExecutor { _, _ -> ProcessResult("", exitCode = 1) }
        val prompts = mutableListOf<String>()
        var round = 0
        val faux = FauxProvider { model, ctx, _ ->
            round++
            prompts += ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val v = if (round >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$v","summary":"r$round"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = round.toLong(),
            )
        }
        val host = testHost(fs, proc, faux)
        val plan = LoopTestFixtures.selfLoop("Controlled loop", maxIterations = 5)
        val handle = LoopOrchestrator.start(
            host = host,
            plan = plan,
            options = LoopStartOptions(runId = "run-ctrl-1", startPaused = true),
            scope = this,
        )
        // Inject a human note while paused, then step once, then resume to completion
        handle.injectDirective("Prioritize edge cases", mode = DirectiveMode.NEXT_STEP_NOTE)
        handle.stepOnce()
        withContext(Dispatchers.Default) {
            withTimeout(10_000L) {
                handle.snapshot.first { it.totalSteps >= 1 }
            }
        }
        assertEquals(1, handle.snapshot.value.totalSteps)
        handle.resume()
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(2, snap.totalSteps)
        assertTrue("Prioritize edge cases" in prompts[0], "Injected directive must appear in step 1 prompt")
    }
}
