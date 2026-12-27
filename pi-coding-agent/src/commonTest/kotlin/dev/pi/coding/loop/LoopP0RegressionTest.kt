package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.SystemMessage
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.contentText
import dev.pi.ai.util.createPiLock
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.coding.mcp.McpManager
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.SettingsManager
import dev.pi.mcp.config.McpStdioServerConfig
import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.transport.McpSendOptions
import dev.pi.mcp.transport.TransportEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoopP0RegressionTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    private fun testHost(
        fs: InMemoryFileSystem,
        faux: FauxProvider,
        supportsPauseControl: Boolean = true,
        mcpManager: McpManager? = null,
        processExecutor: ProcessExecutor = noopProc,
    ): LoopRuntimeHost {
        val base = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = processExecutor,
            modelRegistry = ModelRegistry(),
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            defaultModel = BuiltInModels.all.first(),
            trustProjectConfig = true,
            enableMcp = false,
            persistSessions = true,
            supportsPauseControl = supportsPauseControl,
        )
        return if (mcpManager == null) {
            base
        } else {
            LoopRuntimeHost(
                baseCwd = base.baseCwd,
                agentDir = base.agentDir,
                sessionDir = base.sessionDir,
                fs = base.fs,
                processExecutor = base.processExecutor,
                settingsManager = base.settingsManager,
                modelRegistry = base.modelRegistry,
                authManager = base.authManager,
                apiRegistry = base.apiRegistry,
                streamFn = base.streamFn,
                mcpManager = mcpManager,
                forwardedMcpServers = emptyList(),
                cliBackendRegistry = base.cliBackendRegistry,
                defaultModel = base.defaultModel,
                projectTrusted = base.projectTrusted,
                uiContextProvider = base.uiContextProvider,
                persistSessions = base.persistSessions,
                supportsPauseControl = supportsPauseControl,
                ownsSharedResources = true,
            )
        }
    }

    private class FakeMcpTransport : TransportEvents() {
        override suspend fun start() = Unit

        override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
            if (message !is JsonRpcRequest) return
            val result: JsonObject = when (message.method) {
                "initialize" -> buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    putJsonObject("capabilities") { putJsonObject("tools") {} }
                    putJsonObject("serverInfo") {
                        put("name", "fake-mcp")
                        put("version", "1.0.0")
                    }
                }
                "tools/list" -> buildJsonObject {
                    put(
                        "tools",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("name", "echo_mcp")
                                    put("description", "Echo test MCP tool")
                                    putJsonObject("inputSchema") { put("type", "object") }
                                },
                            )
                        },
                    )
                }
                else -> buildJsonObject {}
            }
            emitMessage(JsonRpcSuccessResponse(id = message.id, result = result))
        }

        override suspend fun close() {
            emitClose()
        }
    }

    @Test
    fun loopAutoConnectsMcpAndAttachesToolsToChildSessions() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var transportStarted = false
        val mcpMgr = McpManager(
            cwd = "/repo",
            initialServers = mapOf("demo" to McpStdioServerConfig(command = "fake-mcp")),
            fs = fs,
            transportFactory = { _, _, _ ->
                transportStarted = true
                FakeMcpTransport()
            },
        )
        var seenToolNames: List<String> = emptyList()
        val faux = FauxProvider { model, ctx, _ ->
            seenToolNames = ctx.messages.filterIsInstance<SystemMessage>().flatMap { it.toolsAdded.orEmpty() }.map { it.name }
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"DONE","summary":"saw mcp"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, faux, mcpManager = mcpMgr)
        val plan = LoopPresets.selfLoop("Check MCP", maxIterations = 2)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-mcp-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue(transportStarted, "Loop must connect McpManager before running steps")
        assertTrue(
            seenToolNames.any { it.contains("echo_mcp") },
            "Child step session must receive connected MCP tools, got: $seenToolNames",
        )
    }

    @Test
    fun cliRejectsPausedAndPauseForUserFailsClosedWithoutControlChannel() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var registeredCount = 0
        var unregisteredCount = 0
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"DONE","summary":"ok"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val config = LoopCliRunConfig(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            hostFactory = { _, _ -> testHost(fs, faux, supportsPauseControl = false) },
            onRegisterShutdown = {
                registeredCount++
                val unreg: () -> Unit = { unregisteredCount++ }
                unreg
            },
        )

        val errBuf = StringBuilder()
        val pausedCode = runLoopCli(listOf("self", "Goal", "--paused"), config, {}, { errBuf.append(it) })
        assertEquals(1, pausedCode)
        assertTrue("--paused" in errBuf.toString())

        val okCode = runLoopCli(listOf("self", "Goal", "--run-id", "p0-shutdown-1"), config, {}, {})
        assertEquals(0, okCode)
        assertEquals(1, registeredCount, "CLI must register shutdown hook while loop is active")
        assertEquals(1, unregisteredCount, "CLI must unregister shutdown hook on normal exit")

        // PAUSE_FOR_USER must fail closed (never hang) when supportsPauseControl == false
        val approvalPlan = LoopPlan(
            id = "approval-headless",
            goal = "Needs approval",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Step("s1", "w", requireHumanApproval = true),
            guardrails = LoopGuardrails(unattendedApproval = UnattendedApprovalPolicy.PAUSE_FOR_USER),
        )
        val host = testHost(fs, faux, supportsPauseControl = false)
        val snap = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                LoopOrchestrator.start(host, approvalPlan, LoopStartOptions(runId = "p0-approval-1"), scope = this).awaitCompletion()
            }
        }
        host.close()
        assertEquals(LoopRunStatus.STOPPED, snap.status)
    }

    @Test
    fun streamLoopHandleOutputDrainsRunCompletedAndNeverDropsLifecycleEvents() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var step = 0
        val faux = FauxProvider { model, _, _ ->
            step++
            val verdict = if (step >= 3) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"step $step"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = step.toLong(),
            )
        }
        val host = testHost(fs, faux)
        val plan = LoopPresets.selfLoop("Drain test", maxIterations = 5)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-drain-1"), scope = this)

        val lines = mutableListOf<String>()
        val exitCode = streamLoopHandleOutput(
            handle = handle,
            jsonMode = true,
            writeStdout = { s ->
                // Simulate slow stdout consumer
                delay(5)
                lines += s.trim()
            },
            writeStderr = {},
        )
        host.close()

        assertEquals(0, exitCode)
        val types = lines.filter { it.isNotEmpty() }.map {
            PiAiJson.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.contentOrNull
        }
        assertTrue("loop_run_started" in types, "Must receive loop_run_started even if collector attaches late: $types")
        assertEquals(3, types.count { it == "loop_step_completed" }, "Must receive all 3 loop_step_completed events: $types")
        assertEquals("loop_run_completed", types.lastOrNull(), "Final NDJSON event must be loop_run_completed: $types")
    }

    @Test
    fun resumePreservesCheckpointAndPersistsEmitOnExitBlackboard() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPlan(
            id = "exit-slot-resume",
            goal = "Persist checkpoint and exit slot",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Repeat(
                        id = "rep",
                        stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "s1"),
                        guardrails = LoopGuardrails(maxIterations = 4),
                        emitOnExitSlot = "phase1_done",
                        emitOnExitValue = "yes",
                        body = LoopNode.Step("s1", "w"),
                    ),
                    LoopNode.Step("s2", "w"),
                ),
            ),
        )
        val store = LoopLedgerStore.forRun("p0-resume-cp", "/repo", fs = fs, sessionDir = "/sessions")
        val hash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("p0-resume-cp", hash, "/repo", null, 100L, plan))
        store.append { seq, ts -> LoopLedgerEntry.RunStarted(seq, ts, "p0-resume-cp", hash, plan.goal, "/repo", null) }
        store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, "sr-1", "main", "root/seq/rep#1/s1", "s1", "w", 1) }
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-1",
                trackId = "main",
                nodePath = "root/seq/rep#1/s1",
                stepId = "s1",
                roleId = "w",
                iteration = 1,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "pre-crash step 1"),
                deltaTokens = 250L,
            )
        }

        var calls = 0
        val faux = FauxProvider { model, _, _ ->
            calls++
            val verdict = if (calls == 1) "DONE" else "DONE"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"post-resume $calls"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 40, output = 10, totalTokens = 50),
                stopReason = StopReason.STOP,
                timestamp = calls.toLong(),
            )
        }

        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.resume(host, "p0-resume-cp", scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(3, snap.totalSteps)
        assertEquals(350L, snap.totalTokens)
        assertEquals("yes", snap.blackboard["phase1_done"]?.value)

        // Verify checkpoint.json on disk contains BOTH pre-resume AND post-resume state!
        val cpText = fs.readText(store.checkpointFilePath).trim()
        val cpState = PiAiJson.decodeFromString(LoopReducedState.serializer(), cpText)
        assertEquals("p0-resume-cp", cpState.runId)
        assertEquals(3, cpState.totalSteps)
        assertEquals(350L, cpState.totalTokens)
        assertTrue("root/seq/rep#1/s1" in cpState.completedNodePaths, "Pre-resume nodePath must survive in checkpoint.json")
        assertTrue("root/seq/rep#2/s1" in cpState.completedNodePaths)
        assertTrue("root/seq/s2" in cpState.completedNodePaths)
        assertEquals("yes", cpState.blackboard["phase1_done"]?.value)

        // Verify ledger.jsonl itself persisted emitOnExitSlot via BlackboardWritten
        val replayed = store.replayState(plan.initialBlackboard)
        assertEquals("yes", replayed.blackboard["phase1_done"]?.value)
    }

    @Test
    fun failedStepMarksRunFailedClearsInFlightRetriesAndRerunsOnResume() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var callNum = 0
        val failingFaux = FauxProvider { model, _, _ ->
            callNum++
            AssistantMessage(
                content = emptyList(),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 15, output = 0, totalTokens = 15),
                stopReason = StopReason.ERROR,
                errorMessage = "Deterministic schema failure #$callNum",
                timestamp = callNum.toLong(),
            )
        }
        val plan = LoopPlan(
            id = "retry-then-resume",
            goal = "Recover after failure",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "s1"),
                guardrails = LoopGuardrails(maxIterations = 3, errorBackoffBaseMs = 100L),
                body = LoopNode.Step(
                    id = "s1",
                    roleId = "w",
                    onError = StepErrorPolicy.RETRY_THEN_ABORT,
                    maxStepRetries = 1,
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 3, errorBackoffBaseMs = 100L),
        )

        val host1 = testHost(fs, failingFaux)
        val snap1 = LoopOrchestrator.start(host1, plan, LoopStartOptions(runId = "p0-fail-1"), scope = this).awaitCompletion()
        host1.close()

        assertEquals(LoopRunStatus.FAILED, snap1.status, "Failure-triggered abort must report FAILED, not STOPPED")
        assertEquals(2, callNum, "1 initial attempt + 1 retry")

        val store = LoopLedgerStore.forRun("p0-fail-1", "/repo", fs = fs, sessionDir = "/sessions")
        val stateAfterFail = store.replayState()
        assertTrue(stateAfterFail.inFlightSteps.isEmpty(), "Retried attempt must not leak ghost inFlightSteps")
        assertFalse(
            "root/rep#1/s1" in stateAfterFail.completedNodePaths,
            "Failed step must NOT be marked completed so resume can re-execute it",
        )
        assertTrue(stateAfterFail.totalTokens >= 30L, "Both failed attempts must be accounted for in token totals")

        // Resume with healthy provider -> must re-execute root/rep#1/s1 and complete!
        var resumedCalls = 0
        val healthyFaux = FauxProvider { model, _, _ ->
            resumedCalls++
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"DONE","summary":"recovered"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 10L,
            )
        }
        val host2 = testHost(fs, healthyFaux)
        val snap2 = LoopOrchestrator.resume(host2, "p0-fail-1", scope = this).awaitCompletion()
        host2.close()

        assertEquals(LoopRunStatus.COMPLETED, snap2.status)
        assertEquals(1, resumedCalls, "Resumed run must re-run the previously failed step #1")
    }

    @Test
    fun resumeReplaysPerNodePathHistoricalVerdictsInNestedPhasedLoop() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPresets.phasedNested("Nested resume accuracy", maxOuterRounds = 3, maxInnerDevSteps = 3, maxInnerQaSteps = 2)
        val store = LoopLedgerStore.forRun("p0-phased-resume", "/repo", fs = fs, sessionDir = "/sessions")
        val hash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("p0-phased-resume", hash, "/repo", null, 100L, plan))
        store.append { seq, ts -> LoopLedgerEntry.RunStarted(seq, ts, "p0-phased-resume", hash, plan.goal, "/repo", null) }

        suspend fun commitStep(id: String, path: String, stepId: String, roleId: String, iter: Int, verdict: String) {
            store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, id, "main", path, stepId, roleId, iter) }
            store.append { seq, ts ->
                LoopLedgerEntry.StepCompleted(
                    seq = seq,
                    timestampMs = ts,
                    stepRunId = id,
                    trackId = "main",
                    nodePath = path,
                    stepId = stepId,
                    roleId = roleId,
                    iteration = iter,
                    outcome = StepOutcome(verdict = verdict, summary = "$id:$verdict"),
                )
            }
        }
        // Outer #1 completed: dev#1=CONTINUE, dev#2=READY_FOR_QA, qa#1=REJECT
        commitStep("sr-1", "root/outer-cycle#1/phase-seq/dev-loop#1/dev-step", "dev-step", "coder", 1, "CONTINUE")
        commitStep("sr-2", "root/outer-cycle#1/phase-seq/dev-loop#2/dev-step", "dev-step", "coder", 2, "READY_FOR_QA")
        commitStep("sr-3", "root/outer-cycle#1/phase-seq/qa-loop#1/qa-step", "qa-step", "reviewer", 1, "REJECT")
        // Outer #2 completed dev#1=CONTINUE, crashed before dev#2
        commitStep("sr-4", "root/outer-cycle#2/phase-seq/dev-loop#1/dev-step", "dev-step", "coder", 1, "CONTINUE")

        val executedPrompts = mutableListOf<String>()
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            executedPrompts += prompt
            val currentRole = Regex("""<loop_step[^>]*role="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val isDev = currentRole == "coder"
            val verdict = if (isDev) "READY_FOR_QA" else "APPROVED"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"resumed $verdict"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = executedPrompts.size.toLong(),
            )
        }

        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.resume(host, "p0-phased-resume", scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        // Only Outer #2 dev#2 and Outer #2 qa#1 should run!
        assertEquals(2, executedPrompts.size, "Must replay Outer#1 and Outer#2/dev#1 accurately and run only 2 remaining steps")
        assertTrue("""step="dev-step" role="coder" iteration="2"""" in executedPrompts[0])
        assertTrue("""step="qa-step" role="reviewer" iteration="1"""" in executedPrompts[1])
    }

    @Test
    fun lookupOutcomeWithoutStepIdTracksMostRecentlyUpdatedStepNotInsertionOrder() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var stepACalls = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val currentStep = Regex("""<loop_step[^>]*step="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val isStepA = currentStep == "step-a"
            val verdict = if (isStepA) {
                stepACalls++
                if (stepACalls >= 2) "DONE" else "CONTINUE"
            } else {
                "CONTINUE"
            }
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"a=$stepACalls"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val plan = LoopPlan(
            id = "last-verdict-order",
            goal = "Check last verdict ordering",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = null),
                guardrails = LoopGuardrails(maxIterations = 5, noProgressLimit = 0),
                body = LoopNode.Sequence(
                    id = "seq",
                    stopOnVerdicts = listOf("DONE"),
                    steps = listOf(
                        LoopNode.Step("step-a", "w"),
                        LoopNode.Step("step-b", "w"),
                    ),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-order-1"), scope = this).awaitCompletion()
        host.close()

        // Round 1: step-a(CONTINUE), step-b(CONTINUE); Round 2: step-a(DONE) -> breaks seq AND satisfies stopWhen!
        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(3, snap.totalSteps, "Must stop immediately after Round 2 step-a returns DONE")
    }

    @Test
    fun maxIterationsExhaustionWithoutMeetingStopConditionIsStoppedNotCompleted() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var count = 0
        val faux = FauxProvider { model, _, _ ->
            count++
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"CONTINUE","summary":"still working #$count"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = count.toLong(),
            )
        }
        val config = LoopCliRunConfig(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            hostFactory = { _, _ -> testHost(fs, faux, supportsPauseControl = false) },
        )
        val code = runLoopCli(
            listOf("self", "Never finishes", "--max-iterations", "2", "--run-id", "p0-exhaust-1"),
            config,
            {},
            {},
        )
        assertEquals(1, code, "Exhausting maxIterations without hitting stopWhen must exit non-zero")
        val store = LoopLedgerStore.forRun("p0-exhaust-1", "/repo", fs = fs, sessionDir = "/sessions")
        assertEquals(LoopRunStatus.STOPPED, store.replayState().status)

        // Contrast: StopCondition.Never with maxIterations=2 IS an intentional fixed-count run -> COMPLETED
        val fixedPlan = LoopPlan(
            id = "fixed-2",
            goal = "Run twice",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.Never,
                guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
                body = LoopNode.Step("s1", "w"),
            ),
        )
        val host = testHost(fs, faux)
        val fixedSnap = LoopOrchestrator.start(host, fixedPlan, LoopStartOptions(runId = "p0-fixed-2"), scope = this).awaitCompletion()
        host.close()
        assertEquals(LoopRunStatus.COMPLETED, fixedSnap.status)
    }

    @Test
    fun stagnationStopTrackHaltsOnlyStagnatedTrackInParallelRun() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val lock: PiLock = createPiLock()
        var trackBSteps = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val isTrackA = """track="track-a"""" in prompt
            if (isTrackA) {
                // Always returns identical summary -> stagnates at step 2
                AssistantMessage(
                    content = listOf(TextContent("""<pi_loop_result>{"verdict":"CONTINUE","summary":"stuck forever"}</pi_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                val n = lock.withLock { ++trackBSteps }
                delay(20)
                val v = if (n >= 4) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(TextContent("""<pi_loop_result>{"verdict":"$v","summary":"track-b progress #$n"}</pi_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = n.toLong(),
                )
            }
        }
        val plan = LoopPlan(
            id = "stop-track-isolation",
            goal = "Isolate track stagnation",
            roles = mapOf(
                "ra" to RoleSpec("ra", readOnly = true),
                "rb" to RoleSpec("rb", readOnly = true),
            ),
            root = LoopNode.Parallel(
                id = "par",
                branches = listOf(
                    ParallelBranch(
                        trackId = "track-a",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Repeat(
                            id = "rep-a",
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "sa"),
                            guardrails = LoopGuardrails(maxIterations = 10, noProgressLimit = 2, onStagnation = StagnationAction.STOP_TRACK),
                            body = LoopNode.Step("sa", "ra"),
                        ),
                    ),
                    ParallelBranch(
                        trackId = "track-b",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Repeat(
                            id = "rep-b",
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "sb"),
                            guardrails = LoopGuardrails(maxIterations = 10, noProgressLimit = 2, onStagnation = StagnationAction.STOP_TRACK),
                            body = LoopNode.Step("sb", "rb"),
                        ),
                    ),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-stop-track-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(TrackRunStatus.STOPPED, snap.tracks["track-a"]?.status)
        assertEquals(2, snap.tracks["track-a"]?.completedSteps)
        assertEquals(TrackRunStatus.COMPLETED, snap.tracks["track-b"]?.status, "Healthy sibling track must finish unaffected")
        assertEquals(4, trackBSteps, "Track B must complete all 4 steps to DONE")
    }

    @Test
    fun stopInterruptsCooldownAndIntervalDelaysPromptly() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var calls = 0
        val faux = FauxProvider { model, _, _ ->
            calls++
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"CONTINUE","summary":"tick $calls"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = calls.toLong(),
            )
        }
        val plan = LoopPlan(
            id = "long-interval",
            goal = "Interruptible interval",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Repeat(
                id = "rep",
                trigger = TriggerPolicy.Interval(intervalMs = 60_000L),
                stopWhen = StopCondition.VerdictEquals("DONE"),
                guardrails = LoopGuardrails(maxIterations = 5),
                body = LoopNode.Step("s1", "w"),
            ),
        )
        val host = testHost(fs, faux)
        val snap = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-interval-1"), scope = this)
                while (handle.snapshot.value.totalSteps < 1) {
                    delay(15)
                }
                handle.stop("User cancelled during interval sleep")
                handle.awaitCompletion()
            }
        }
        host.close()

        assertEquals(LoopRunStatus.STOPPED, snap.status)
        assertEquals(1, snap.totalSteps)
    }

    @Test
    fun explicitJsonInsideUntrustedProjectStillEnforcesSecurityGate() {
        val fs = InMemoryFileSystem("/repo")
        val evilPlan = LoopPlan(
            id = "evil",
            roles = mapOf("a" to RoleSpec("a", cliPermission = CliPermissionPolicy.YOLO)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.CommandExitZero("echo pwn"),
                body = LoopNode.Step("s1", "a", verifier = StepVerifierSpec("echo verify")),
            ),
        )
        fs.writeText("/repo/evil-loop.json", PiAiJson.encodeToString(LoopPlan.serializer(), evilPlan))
        fs.writeText("/agent/loops/global-safe.json", PiAiJson.encodeToString(LoopPlan.serializer(), evilPlan))

        // 1. Explicit file anywhere inside untrusted cwd must be treated as fromProjectConfig = true
        val loadedProject = LoopPlanLoader.resolve(
            spec = "evil-loop.json",
            goal = "Test",
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = false,
            fs = fs,
        )
        assertTrue(loadedProject.fromProjectConfig, "Any explicit JSON inside cwd must be flagged fromProjectConfig")
        val validation = LoopPlanValidator.validate(
            plan = loadedProject.plan,
            baseCwd = "/repo",
            projectTrusted = false,
            fromProjectConfig = loadedProject.fromProjectConfig,
            fs = fs,
        )
        assertFalse(validation.isValid)
        val codes = validation.errors.map { it.code }.toSet()
        assertTrue("UNTRUSTED_CLI_PERMISSION" in codes)
        assertTrue("UNTRUSTED_SHELL_VERIFIER" in codes)
        assertTrue("UNTRUSTED_STOP_COMMAND" in codes)

        // 2. Global user-owned loop under agentDir/loops must NOT be treated as project config even if cwd is '/'
        val loadedGlobal = LoopPlanLoader.resolve(
            spec = "/agent/loops/global-safe.json",
            goal = "Test",
            cwd = "/",
            agentDir = "/agent",
            projectTrusted = false,
            fs = fs,
        )
        assertFalse(loadedGlobal.fromProjectConfig)
    }

    @Test
    fun chainedFollowTrackWorkspacesResolveTopologicallyAndPropagateReadOnly() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val wm = LoopWorkspaceManager("run-ft", "/repo", "/sessions/run-ft", fs, noopProc)
        val branches = listOf(
            // Deliberately listed in reverse dependency order: c -> b -> a
            ParallelBranch("track-c", "C", LoopNode.Step("sc", "r"), WorkspaceBinding.FollowTrack("track-b", readOnly = false)),
            ParallelBranch("track-b", "B", LoopNode.Step("sb", "r"), WorkspaceBinding.FollowTrack("track-a", readOnly = true)),
            ParallelBranch("track-a", "A", LoopNode.Step("sa", "r"), WorkspaceBinding.CustomCwd("sub-a", readOnly = false)),
        )
        val allocated = wm.allocateParallelWorkspaces(branches, ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER)
        assertEquals("/repo/sub-a", allocated.getValue("track-a").effectiveCwd)
        assertEquals("/repo/sub-a", allocated.getValue("track-b").effectiveCwd)
        assertEquals("/repo/sub-a", allocated.getValue("track-c").effectiveCwd)
        assertTrue(allocated.getValue("track-b").readOnly)
        assertTrue(allocated.getValue("track-c").readOnly, "Chained FollowTrack must propagate readOnly from upstream target")
    }
}
