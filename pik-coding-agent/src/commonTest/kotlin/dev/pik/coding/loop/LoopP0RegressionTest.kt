package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.PikSettings
import dev.pik.coding.resources.SettingsManager
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.transport.McpSendOptions
import dev.pik.mcp.transport.TransportEvents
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"saw mcp"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val host = testHost(fs, faux, mcpManager = mcpMgr)
        val plan = LoopTestFixtures.selfLoop("Check MCP", maxIterations = 2)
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"ok"}</pik_loop_result>""")),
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
        val pausedCode = runLoopCli(listOf("ring", "Goal", "--paused"), config, {}, { errBuf.append(it) })
        assertEquals(1, pausedCode)
        assertTrue("--paused" in errBuf.toString())

        val okCode = runLoopCli(listOf("ring", "Goal", "--run-id", "p0-shutdown-1"), config, {}, {})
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"step $step"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = step.toLong(),
            )
        }
        val host = testHost(fs, faux)
        val plan = LoopTestFixtures.selfLoop("Drain test", maxIterations = 5)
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
            PikAiJson.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.contentOrNull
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"post-resume $calls"}</pik_loop_result>""")),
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
        val cpState = PikAiJson.decodeFromString(LoopReducedState.serializer(), cpText)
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"recovered"}</pik_loop_result>""")),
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
        val plan = LoopTestFixtures.phasedNested("Nested resume accuracy", maxOuterRounds = 3, maxInnerDevSteps = 3, maxInnerQaSteps = 2)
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"resumed $verdict"}</pik_loop_result>""")),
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"a=$stepACalls"}</pik_loop_result>""")),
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"still working #$count"}</pik_loop_result>""")),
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
            listOf("ring", "Never finishes", "--max-iterations", "2", "--run-id", "p0-exhaust-1"),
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
        val lock: PikLock = createPikLock()
        var trackBSteps = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val isTrackA = """track="track-a"""" in prompt
            if (isTrackA) {
                // Always returns identical summary -> stagnates at step 2
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"stuck forever"}</pik_loop_result>""")),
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
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"$v","summary":"track-b progress #$n"}</pik_loop_result>""")),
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"tick $calls"}</pik_loop_result>""")),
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
        fs.writeText("/repo/evil-loop.json", PikAiJson.encodeToString(LoopPlan.serializer(), evilPlan))
        fs.writeText("/agent/loops/global-safe.json", PikAiJson.encodeToString(LoopPlan.serializer(), evilPlan))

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

    @Test
    fun resumeReplaysPersistedBranchSelectionWithoutDriftingOnMutatedBlackboard() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPlan(
            id = "branch-resume-stability",
            goal = "Preserve historical Branch(BlackboardKey) routing across crash resume",
            roles = mapOf(
                "midi" to RoleSpec("midi"),
                "critic" to RoleSpec("critic", readOnly = true),
            ),
            initialBlackboard = mapOf("stage_gate_midi" to "SKIP"),
            root = LoopNode.Repeat(
                id = "outer",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "critic-step"),
                guardrails = LoopGuardrails(maxIterations = 4, noProgressLimit = 0),
                body = LoopNode.Sequence(
                    id = "cycle",
                    steps = listOf(
                        LoopNode.Branch(
                            id = "gate-midi",
                            selector = BranchSelector.BlackboardKey("stage_gate_midi"),
                            cases = mapOf(
                                "RUN" to LoopNode.Step(
                                    id = "midi-step",
                                    roleId = "midi",
                                    onError = StepErrorPolicy.RETRY_THEN_ABORT,
                                    maxStepRetries = 0,
                                ),
                            ),
                            otherwise = null,
                        ),
                        LoopNode.Step(
                            id = "critic-step",
                            roleId = "critic",
                        ),
                    ),
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 4, maxTotalSteps = 20, noProgressLimit = 0),
        )

        // Wave 1:
        // - Outer #1: stage_gate_midi == SKIP (midi-step skipped), critic-step sets stage_gate_midi = RUN and returns REVISE_MIDI
        // - Outer #2: stage_gate_midi == RUN -> midi-step fails mid-flight (simulating crash/abort)
        val wave1Executed = mutableListOf<String>()
        val wave1Faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val step = Regex("""<loop_step[^>]*step="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val iter = Regex("""<loop_step[^>]*iteration="(\d+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            wave1Executed += "$step#$iter"
            if (step == "critic-step") {
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"REVISE_MIDI","summary":"enable midi in round 2","blackboardWrites":{"stage_gate_midi":"RUN"}}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 20, output = 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                AssistantMessage(
                    content = emptyList(),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 0, totalTokens = 10),
                    stopReason = StopReason.ERROR,
                    errorMessage = "Wave 1 crash during midi#2",
                    timestamp = 2L,
                )
            }
        }
        val host1 = testHost(fs, wave1Faux)
        val snap1 = LoopOrchestrator.start(host1, plan, LoopStartOptions(runId = "p0-branch-resume-1"), scope = this).awaitCompletion()
        host1.close()
        assertEquals(LoopRunStatus.FAILED, snap1.status)
        assertEquals(listOf("critic-step#1", "midi-step#2"), wave1Executed)

        // Wave 2 (resume): blackboard now has stage_gate_midi == RUN,
        // but Outer #1 MUST replay its recorded SKIP decision and NEVER run midi-step#1!
        val wave2Executed = mutableListOf<String>()
        val wave2Faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val step = Regex("""<loop_step[^>]*step="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val iter = Regex("""<loop_step[^>]*iteration="(\d+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            wave2Executed += "$step#$iter"
            val verdict = if (step == "critic-step") "DONE" else "MIDI_READY"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"$step#$iter ok"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 3L,
            )
        }
        val host2 = testHost(fs, wave2Faux)
        val snap2 = LoopOrchestrator.resume(host2, "p0-branch-resume-1", scope = this).awaitCompletion()
        host2.close()

        assertEquals(LoopRunStatus.COMPLETED, snap2.status)
        assertEquals(
            listOf("midi-step#2", "critic-step#2"),
            wave2Executed,
            "Resume must replay Outer #1 gate-midi as SKIP and only run remaining Outer #2 steps",
        )
        val store = LoopLedgerStore.forRun("p0-branch-resume-1", "/repo", fs = fs, sessionDir = "/sessions")
        val replayed = store.replayState(plan.initialBlackboard)
        assertEquals("SKIP", replayed.branchDecisionsByNodePath["root/outer#1/cycle/gate-midi"])
        assertEquals("RUN", replayed.branchDecisionsByNodePath["root/outer#2/cycle/gate-midi"])
        val cp = PikAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
        assertEquals(replayed.branchDecisionsByNodePath, cp.branchDecisionsByNodePath)
    }

    @Test
    fun resumeEnforcesProjectTrustAndPlanValidation() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = emptyList(),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 0, totalTokens = 10),
                stopReason = StopReason.ERROR,
                errorMessage = "Simulated failure",
                timestamp = 1L,
            )
        }
        val projectPlan = LoopPlan(
            id = "proj-ci",
            goal = "Run project loop",
            roles = mapOf("w" to RoleSpec("w", cliPermission = CliPermissionPolicy.YOLO)),
            root = LoopNode.Step(
                id = "s1",
                roleId = "w",
                verifier = StepVerifierSpec("echo verify"),
                onError = StepErrorPolicy.RETRY_THEN_ABORT,
                maxStepRetries = 0,
            ),
            sourcePath = "/repo/.pik/loops/proj-ci.json",
        )

        // Start while trusted -> fails on step 1
        val trustedHost = testHost(fs, faux)
        val snap1 = LoopOrchestrator.start(
            trustedHost,
            projectPlan,
            LoopStartOptions(runId = "p0-trust-resume-1", fromProjectConfig = true),
            scope = this,
        ).awaitCompletion()
        trustedHost.close()
        assertEquals(LoopRunStatus.FAILED, snap1.status)

        // Resume when workspace is NO LONGER trusted -> MUST fail closed with LoopSecurityException
        val untrustedHost = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            modelRegistry = ModelRegistry(),
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            defaultModel = BuiltInModels.all.first(),
            trustProjectConfig = false,
            enableMcp = false,
            persistSessions = true,
        )
        try {
            assertFailsWith<LoopSecurityException> {
                LoopOrchestrator.resume(untrustedHost, "p0-trust-resume-1", scope = this)
            }

            // Legacy plan.json without persisted fromProjectConfig flag but with sourcePath under cwd must also fail closed
            val legacyStore = LoopLedgerStore.forRun("p0-trust-legacy", "/repo", fs = fs, sessionDir = "/sessions")
            val legacyHash = LoopLedgerStore.computePlanHash(projectPlan)
            legacyStore.savePlanEnvelope(
                PersistedPlanEnvelope("p0-trust-legacy", legacyHash, "/repo", null, 100L, projectPlan, fromProjectConfig = false),
            )
            assertFailsWith<LoopSecurityException> {
                LoopOrchestrator.resume(untrustedHost, "p0-trust-legacy", scope = this)
            }

            // Invalid persisted plan (even with matching recomputed hash) must be rejected by LoopPlanValidator on resume
            val invalidPlan = LoopPlan(
                id = "broken-plan",
                roles = mapOf("w" to RoleSpec("w")),
                root = LoopNode.Step("s1", roleId = "missing-role"),
            )
            val invalidStore = LoopLedgerStore.forRun("p0-invalid-resume", "/repo", fs = fs, sessionDir = "/sessions")
            invalidStore.savePlanEnvelope(
                PersistedPlanEnvelope("p0-invalid-resume", LoopLedgerStore.computePlanHash(invalidPlan), "/repo", null, 100L, invalidPlan),
            )
            assertFailsWith<IllegalArgumentException> {
                LoopOrchestrator.resume(untrustedHost, "p0-invalid-resume", scope = this)
            }
        } finally {
            untrustedHost.close()
        }
    }

    @Test
    fun compositeSequenceRootExhaustingMaxIterationsReportsStoppedNotCompleted() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var workCount = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val step = Regex("""<loop_step[^>]*step="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val verdict = if (step == "init") {
                "DONE"
            } else {
                workCount++
                "CONTINUE"
            }
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"$step #$workCount"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 15, output = 5, totalTokens = 20),
                stopReason = StopReason.STOP,
                timestamp = workCount.toLong(),
            )
        }
        val compositePlan = LoopPlan(
            id = "seq-then-repeat",
            goal = "Sequence root with driving repeat",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Sequence(
                id = "top-seq",
                steps = listOf(
                    LoopNode.Step("init", "w"),
                    LoopNode.Repeat(
                        id = "main-loop",
                        stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                        guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
                        body = LoopNode.Step("work", "w"),
                    ),
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 2, maxTotalSteps = 10, noProgressLimit = 0),
        )

        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, compositePlan, LoopStartOptions(runId = "p0-seq-exhaust-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(2, workCount)
        assertEquals(LoopRunStatus.STOPPED, snap.status, "Top-level Repeat inside Sequence root exhausting maxIterations must report STOPPED")
        assertTrue(snap.statusReason?.contains("maxIterations") == true, "Expected exhaustion reason, got: ${snap.statusReason}")
    }

    @Test
    fun resumeTracksActiveWallClockNotOfflineTimeAndHydratesTrackStatsAndStagnation() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPlan(
            id = "resume-active-clock-and-stagnation",
            goal = "Resume active clock and per-track state",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "s1"),
                guardrails = LoopGuardrails(
                    maxIterations = 5,
                    maxWallClockMs = 60_000L,
                    noProgressLimit = 2,
                    onStagnation = StagnationAction.STOP_RUN,
                ),
                body = LoopNode.Step("s1", "w"),
            ),
            guardrails = LoopGuardrails(
                maxIterations = 5,
                maxTotalSteps = 10,
                maxWallClockMs = 60_000L,
                noProgressLimit = 2,
                onStagnation = StagnationAction.STOP_RUN,
            ),
        )

        val wm = LoopWorkspaceManager("p0-clock-1", "/repo", "/sessions/loops/p0-clock-1", fs, noopProc)
        val step1Outcome = StepOutcome(verdict = "CONTINUE", summary = "identical output")
        val step1Fp = wm.computeProgressFingerprint("/repo", isReadOnly = true, outcome = step1Outcome, latestAckedMailSeq = 0L, blackboardVersionSum = 0L)

        // Seed a ledger from epoch ~1000ms (decades before currentTimeMillis()) with only 500ms of active runtime
        val store = LoopLedgerStore.forRun("p0-clock-1", "/repo", fs = fs, sessionDir = "/sessions")
        val hash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("p0-clock-1", hash, "/repo", null, 1_000L, plan))
        store.append { seq, _ -> LoopLedgerEntry.RunStarted(seq, 1_000L, "p0-clock-1", hash, plan.goal, "/repo", null) }
        store.append { seq, _ -> LoopLedgerEntry.StepStarted(seq, 1_100L, "sr-1", "main", "root/rep#1/s1", "s1", "w", 1) }
        store.append { seq, _ ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = 1_400L,
                stepRunId = "sr-1",
                trackId = "main",
                nodePath = "root/rep#1/s1",
                stepId = "s1",
                roleId = "w",
                iteration = 1,
                outcome = step1Outcome,
                deltaTokens = 120L,
                deltaCostUsd = 0.01,
                progressFingerprint = step1Fp,
            )
        }
        store.append { seq, _ -> LoopLedgerEntry.RunStatusChanged(seq, 1_500L, LoopRunStatus.STOPPED, "Paused/stopped") }

        var resumedCalls = 0
        val faux = FauxProvider { model, _, _ ->
            resumedCalls++
            // Returns identical summary -> should trigger stagnation on this very step (streak 1 -> 2 == noProgressLimit)!
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"identical output"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 2L,
            )
        }

        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.resume(host, "p0-clock-1", scope = this).awaitCompletion()
        host.close()

        // 1. Must NOT fail immediately with maxWallClockMs due to old runStartedAtMs
        assertEquals(1, resumedCalls, "Must execute step #2 instead of falsely tripping maxWallClockMs on offline duration")
        assertEquals(LoopRunStatus.STOPPED, snap.status)
        assertTrue(
            snap.statusReason?.contains("no progress") == true,
            "Expected stagnation to trigger on step #2 via restored streak, got: ${snap.statusReason}",
        )
        // 2. Per-track snapshot must carry pre-resume + post-resume totals
        val mainTrack = snap.tracks["main"]
        assertEquals(2, mainTrack?.completedSteps)
        assertEquals(150L, mainTrack?.totalTokens)
        assertEquals(2, mainTrack?.noProgressStreak)
    }

    @Test
    fun resumeReopensPersistedReuseRoleSessionWithAccurateDeltaAccountingAndRollover() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopPlan(
            id = "reuse-role-resume",
            goal = "Reopen ReuseRole session across process restart",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                guardrails = LoopGuardrails(maxIterations = 6, noProgressLimit = 0),
                body = LoopNode.Step(
                    id = "work",
                    roleId = "w",
                    sessionPolicy = SessionPolicy.ReuseRole(maxStepsPerSession = 3),
                    onError = StepErrorPolicy.RETRY_THEN_ABORT,
                    maxStepRetries = 0,
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 6, maxTotalSteps = 10, noProgressLimit = 0),
        )

        // Wave 1: Step 1 succeeds (100 tokens, writes marker), Step 2 fails (crash/restart)
        var wave1Step = 0
        val wave1Faux = FauxProvider { model, _, _ ->
            wave1Step++
            if (wave1Step == 1) {
                AssistantMessage(
                    content = listOf(TextContent("""SECRET_FROM_STEP_1 <pik_loop_result>{"verdict":"CONTINUE","summary":"step 1 done"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 70, output = 30, totalTokens = 100),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                AssistantMessage(
                    content = emptyList(),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 0, totalTokens = 10),
                    stopReason = StopReason.ERROR,
                    errorMessage = "Crash on step 2",
                    timestamp = 2L,
                )
            }
        }
        val host1 = testHost(fs, wave1Faux)
        val snap1 = LoopOrchestrator.start(host1, plan, LoopStartOptions(runId = "p0-reuse-resume-1"), scope = this).awaitCompletion()
        host1.close()
        assertEquals(LoopRunStatus.FAILED, snap1.status)
        val step1SessionFile = snap1.recentSteps.first().sessionFile
        assertTrue(!step1SessionFile.isNullOrBlank())

        // Wave 2 (fresh LoopRuntimeHost & TrackSessionManager):
        // - Step 2 (iter 2) & Step 3 (iter 3) must REOPEN step1SessionFile and see SECRET_FROM_STEP_1 in conversation context!
        // - Step 4 (iter 4) hits maxStepsPerSession=3 -> rolls over to a NEW session file without SECRET_FROM_STEP_1!
        val sawMarkerByCall = mutableListOf<Boolean>()
        var wave2Call = 0
        val wave2Faux = FauxProvider { model, ctx, _ ->
            wave2Call++
            val allHistory = ctx.messages.joinToString("\n") { m ->
                when (m) {
                    is AssistantMessage -> m.content.filterIsInstance<TextContent>().joinToString(" ") { it.text }
                    is UserMessage -> contentText(m.content)
                    else -> ""
                }
            }
            sawMarkerByCall += ("SECRET_FROM_STEP_1" in allHistory)
            val verdict = if (wave2Call >= 3) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"wave2 call $wave2Call"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 40, output = 10, totalTokens = 50),
                stopReason = StopReason.STOP,
                timestamp = (10 + wave2Call).toLong(),
            )
        }
        val host2 = testHost(fs, wave2Faux)
        val snap2 = LoopOrchestrator.resume(host2, "p0-reuse-resume-1", scope = this).awaitCompletion()
        host2.close()

        assertEquals(LoopRunStatus.COMPLETED, snap2.status)
        assertEquals(listOf(true, true, false), sawMarkerByCall, "Steps 2-3 must reuse reopened session context; Step 4 must roll over at maxStepsPerSession=3")
        // Verify session file continuity and rollover
        val step2Rec = snap2.recentSteps.last { it.nodePath == "root/rep#2/work" }
        val step3Rec = snap2.recentSteps.last { it.nodePath == "root/rep#3/work" }
        val step4Rec = snap2.recentSteps.last { it.nodePath == "root/rep#4/work" }
        assertEquals(step1SessionFile, step2Rec.sessionFile)
        assertEquals(step1SessionFile, step3Rec.sessionFile)
        assertNotEquals(step1SessionFile, step4Rec.sessionFile)
        // Verify delta token accounting did NOT double-count Step 1's 100 tokens!
        assertEquals(50L, step2Rec.deltaTokens, "Reopened ReuseRole session must compute deltaTokens from prior stats baseline")
        assertEquals(50L, step3Rec.deltaTokens)
        assertEquals(50L, step4Rec.deltaTokens)
    }

    @Test
    fun selfLoopVerifierRunsOnceOnDoneAndSkipsIntermediateContinueSteps() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var verifyCalls = 0
        val proc = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult = when {
                command.startsWith("git ") -> ProcessResult("", exitCode = 1)
                command == "run-tests" -> {
                    verifyCalls++
                    if (verifyCalls == 1) ProcessResult("Failed test #1", exitCode = 1)
                    else ProcessResult("All green", exitCode = 0)
                }
                else -> ProcessResult("", exitCode = 0)
            }
        }
        var round = 0
        val faux = FauxProvider { model, _, _ ->
            round++
            val verdict = if (round == 1) "CONTINUE" else "DONE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"round $round"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = round.toLong(),
            )
        }

        val host = testHost(fs, faux, processExecutor = proc)
        val plan = LoopTestFixtures.selfLoop(goal = "Verify without duplicate execution", maxIterations = 5, verifierCommand = "run-tests")
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-verifier-once-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(3, round, "Round 1 CONTINUE, Round 2 DONE(vetoed -> REVISE), Round 3 DONE(verified PASS)")
        assertEquals(2, verifyCalls, "Verifier must skip CONTINUE round and run ONCE (not twice!) on each DONE round")
    }

    @Test
    fun promptBudgetPreservesLoopContractAndHumanNotesUnderOversizedInputs() {
        val plan = LoopTestFixtures.selfLoop(goal = "G".repeat(20_000))
        val step = (plan.root as LoopNode.Repeat).body as LoopNode.Step
        val role = plan.roles.getValue("worker")
        val handoff = HandoffPacket("sr-1", "main", "work", "worker", 1, "CONTINUE", "H".repeat(6_000), verifierPassed = false, verifierOutput = "V".repeat(4_000), timestampMs = 1L)
        val bb = (1..8).associate { i -> "k$i" to BlackboardEntry("k$i", "B".repeat(1_000), 1L, "main", "worker", 1L) }
        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = step,
            role = role,
            trackId = "main",
            iteration = 2,
            previousHandoff = handoff,
            blackboard = bb,
            peekedMails = emptyList(),
            pendingDirectives = listOf(LoopDirective("d1", null, "CRITICAL_HUMAN_NOTE_MUST_STAY", DirectiveMode.NEXT_STEP_NOTE, 1L)),
            gitSummary = "M src/File.kt\n".repeat(400),
            executesToolsExternally = false,
            isReadOnly = false,
            handoffFilePath = null,
        )
        assertTrue(assembled.text.length <= 16_000, "Prompt must stay bounded <= 16000 chars, got ${assembled.text.length}")
        assertTrue("<loop_contract>" in assembled.text && "</loop_contract>" in assembled.text, "<loop_contract> must never be truncated")
        assertTrue("CRITICAL_HUMAN_NOTE_MUST_STAY" in assembled.text, "<human_notes> must never be truncated")
        assertTrue("<loop_step " in assembled.text && "</loop_step>" in assembled.text)
    }

    @Test
    fun mailboxOverflowOnlyAcksDeliveredMessagesAndDrainsRemainderInNextStep() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val seenMarkers = mutableSetOf<String>()
        var prodCalls = 0
        var consCalls = 0

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val isProducer = """<loop_step[^>]*role="prod"""".toRegex().containsMatchIn(prompt)
            if (isProducer) {
                prodCalls++
                val body = "MAIL_ITEM_$prodCalls:" + "x".repeat(650)
                val verdict = if (prodCalls >= 10) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"sent $prodCalls","mailChannel":"q","mailMessage":"$body"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = prodCalls.toLong(),
                )
            } else {
                consCalls++
                for (i in 1..10) {
                    if ("MAIL_ITEM_$i:" in prompt) seenMarkers += "MAIL_ITEM_$i"
                }
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"batch #$consCalls"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = (100 + consCalls).toLong(),
                )
            }
        }

        val plan = LoopPlan(
            id = "mailbox-partial-ack",
            goal = "Drain all 10 oversized mailbox messages without silent loss",
            roles = mapOf("prod" to RoleSpec("prod", readOnly = true), "cons" to RoleSpec("cons", readOnly = true)),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Repeat(
                        id = "prod-rep",
                        stopWhen = StopCondition.VerdictEquals("DONE", "p-step"),
                        guardrails = LoopGuardrails(maxIterations = 12, noProgressLimit = 0),
                        closeMailboxesOnExit = listOf("q"),
                        body = LoopNode.Step("p-step", "prod", publishToMailbox = "q"),
                    ),
                    LoopNode.Repeat(
                        id = "cons-rep",
                        trigger = TriggerPolicy.OnMailbox("q", runFirstImmediately = false),
                        stopWhen = StopCondition.Never,
                        guardrails = LoopGuardrails(maxIterations = 15, noProgressLimit = 0),
                        body = LoopNode.Step("c-step", "cons", consumeMailbox = "q"),
                    ),
                ),
            ),
            guardrails = LoopGuardrails(maxTotalSteps = 50, noProgressLimit = 0),
        )

        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-mail-drain-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue(consCalls >= 2, "Oversized 7KB queue must span multiple consumer batches, got $consCalls")
        assertEquals(10, seenMarkers.size, "Consumer must receive all 10/10 messages with zero silent loss; saw=$seenMarkers")
        assertEquals(0, snap.mailboxDepths["q"] ?: 0)
    }

    @Test
    fun firstCompleteCancelOthersIgnoresFailedBranchAndLetsHealthyBranchWin() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var healthyFinished = false
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if ("""<loop_step[^>]*track="bad-a"""".toRegex().containsMatchIn(prompt)) {
                throw RuntimeException("Fast branch failure")
            }
            delay(120)
            healthyFinished = true
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"healthy branch won"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(15, 5, totalTokens = 20),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val plan = LoopPlan(
            id = "first-complete-healthy",
            goal = "Healthy branch must win over fast-failing sibling",
            roles = mapOf("ra" to RoleSpec("ra", readOnly = true), "rb" to RoleSpec("rb", readOnly = true)),
            root = LoopNode.Parallel(
                id = "par",
                join = JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS,
                branches = listOf(
                    ParallelBranch("bad-a", "Bad A", LoopNode.Step("sa", "ra", onError = StepErrorPolicy.SKIP_AND_CONTINUE, maxStepRetries = 0), WorkspaceBinding.ReadOnlyCwd),
                    ParallelBranch("good-b", "Good B", LoopNode.Step("sb", "rb"), WorkspaceBinding.ReadOnlyCwd),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-first-win-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue(healthyFinished, "Failed sibling must not cancel healthy branch in FIRST_COMPLETE_CANCEL_OTHERS")
        assertEquals(TrackRunStatus.FAILED, snap.tracks["bad-a"]?.status)
        assertEquals(TrackRunStatus.COMPLETED, snap.tracks["good-b"]?.status)
    }

    @Test
    fun globalTokenBudgetStopsStepRetriesImmediately() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var attempts = 0
        val faux = FauxProvider { model, _, _ ->
            attempts++
            AssistantMessage(
                content = emptyList(),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(500, 0, totalTokens = 500),
                stopReason = StopReason.ERROR,
                errorMessage = "Fail #$attempts",
                timestamp = attempts.toLong(),
            )
        }
        val plan = LoopPlan(
            id = "retry-budget-guard",
            goal = "Respect maxTotalTokens inside retry loop",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Step("s1", "w", onError = StepErrorPolicy.RETRY_THEN_ABORT, maxStepRetries = 5),
            guardrails = LoopGuardrails(maxTotalTokens = 600L, errorBackoffBaseMs = 10L, errorBackoffMaxMs = 20L),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-retry-budget-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.STOPPED, snap.status)
        assertEquals(2, attempts, "Should stop immediately after hitting maxTotalTokens=600 on attempt 2 (1000 tokens), not run all 6 attempts")
        assertEquals(1000L, snap.totalTokens)
    }

    @Test
    fun failedStepPreservesPendingDirectivesForResume() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var wave = 1
        var sawDirectiveOnResume = false
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if (wave == 1) {
                AssistantMessage(
                    content = emptyList(),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 0, totalTokens = 10),
                    stopReason = StopReason.ERROR,
                    errorMessage = "Transient step error",
                    timestamp = 1L,
                )
            } else {
                sawDirectiveOnResume = "KEEP_ME_ACROSS_FAILURE" in prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"applied note"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            }
        }
        val plan = LoopPlan(
            id = "directive-fail-durability",
            goal = "Preserve directives across failed steps",
            roles = mapOf("w" to RoleSpec("w")),
            root = LoopNode.Step("s1", "w", onError = StepErrorPolicy.RETRY_THEN_ABORT, maxStepRetries = 0),
        )
        val host1 = testHost(fs, faux)
        val h1 = LoopOrchestrator.start(host1, plan, LoopStartOptions(runId = "p0-dir-fail-1", startPaused = true), scope = this)
        h1.injectDirective("KEEP_ME_ACROSS_FAILURE", mode = DirectiveMode.NEXT_STEP_NOTE)
        h1.resume()
        assertEquals(LoopRunStatus.FAILED, h1.awaitCompletion().status)
        host1.close()

        wave = 2
        val host2 = testHost(fs, faux)
        val snap2 = LoopOrchestrator.resume(host2, "p0-dir-fail-1", scope = this).awaitCompletion()
        host2.close()

        assertEquals(LoopRunStatus.COMPLETED, snap2.status)
        assertTrue(sawDirectiveOnResume, "Pending directive must NOT be consumed when the step fails")
    }

    @Test
    fun firstCompleteCancelOthersCancelsWaitingMailboxAndDelayBranchesImmediatelyWithoutLivelock() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var waitingEvents = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if ("""track="fast-win"""" in prompt) {
                delay(40)
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"fast winner"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"enter interval sleep"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            }
        }
        val plan = LoopPlan(
            id = "p0-cancel-waiters",
            goal = "Cancel waiting mailbox & interval tracks cleanly",
            roles = mapOf(
                "fast" to RoleSpec("fast", readOnly = true),
                "waiter" to RoleSpec("waiter", readOnly = true),
                "sleeper" to RoleSpec("sleeper", readOnly = true),
            ),
            root = LoopNode.Parallel(
                id = "par-race",
                join = JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS,
                branches = listOf(
                    ParallelBranch("fast-win", "Fast", LoopNode.Step("s-fast", "fast"), WorkspaceBinding.ReadOnlyCwd),
                    ParallelBranch(
                        "wait-mail",
                        "WaitMail",
                        LoopNode.Repeat(
                            id = "rep-mail",
                            trigger = TriggerPolicy.OnMailbox("never_produced", runFirstImmediately = false),
                            stopWhen = StopCondition.Never,
                            body = LoopNode.Step("s-mail", "waiter", consumeMailbox = "never_produced"),
                        ),
                        WorkspaceBinding.ReadOnlyCwd,
                    ),
                    ParallelBranch(
                        "sleep-interval",
                        "Sleeper",
                        LoopNode.Repeat(
                            id = "rep-sleep",
                            trigger = TriggerPolicy.Interval(60_000L),
                            stopWhen = StopCondition.VerdictEquals("DONE", "s-sleep"),
                            guardrails = LoopGuardrails(maxIterations = 5, noProgressLimit = 0),
                            body = LoopNode.Step("s-sleep", "sleeper"),
                        ),
                        WorkspaceBinding.ReadOnlyCwd,
                    ),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-cancel-1"), scope = this)
                handle.eventFlow(replayLifecycle = true).collect { ev ->
                    if (ev is LoopEvent.TrackStatusChanged && ev.trackId == "wait-mail" && ev.status == TrackRunStatus.WAITING) {
                        waitingEvents++
                    }
                }
                handle.awaitCompletion()
            }
        }
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(TrackRunStatus.COMPLETED, snap.tracks["fast-win"]?.status)
        assertEquals(TrackRunStatus.STOPPED, snap.tracks["wait-mail"]?.status)
        assertEquals(TrackRunStatus.STOPPED, snap.tracks["sleep-interval"]?.status)
        assertTrue(waitingEvents <= 1, "Zero-poll edge-triggered WAITING must emit at most 1 event, got $waitingEvents")
    }

    @Test
    fun rejectsPathTraversalInRunIdTrackIdNodeIdAndUntrustedCustomCwdOrWriteTools() = runTest {
        val fs = InMemoryFileSystem("/repo")

        // 1. runId path traversal must be blocked at store entry
        for (badRunId in listOf("..", ".", "../escape", "a/b", "a\\b", "foo..bar", ".hidden", "trail.")) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for runId='$badRunId'") {
                LoopLedgerStore.forRun(badRunId, "/repo", fs = fs, sessionDir = "/sessions")
            }
        }

        // CLI status with traversal runId must return exit code 1 cleanly
        val cliErr = StringBuilder()
        val cliCode = runLoopCli(
            args = listOf("status", "../../escape"),
            config = LoopCliRunConfig(cwd = "/repo", agentDir = "/agent", sessionDir = "/sessions", fs = fs, processExecutor = noopProc),
            writeStdout = {},
            writeStderr = { cliErr.append(it) },
        )
        assertEquals(1, cliCode)
        assertTrue("Invalid" in cliErr.toString() || "unsafe" in cliErr.toString())

        // 2. trackId/nodeId/planId ".." must be rejected by LoopPlanValidator
        val dotDotPlan = LoopPlan(
            id = "..",
            roles = mapOf("r" to RoleSpec("r", readOnly = true)),
            root = LoopNode.Parallel(
                id = "par",
                branches = listOf(
                    ParallelBranch("..", "Evil", LoopNode.Step("..", "r"), WorkspaceBinding.ReadOnlyCwd),
                ),
            ),
        )
        val dotRes = LoopPlanValidator.validate(dotDotPlan, "/repo", projectTrusted = true, fs = fs)
        assertFalse(dotRes.isValid)
        val dotCodes = dotRes.errors.map { it.code }.toSet()
        assertTrue("INVALID_PLAN_ID" in dotCodes)
        assertTrue("INVALID_TRACK_ID" in dotCodes)
        assertTrue("INVALID_NODE_ID" in dotCodes)

        // 3. Untrusted project plan with CustomCwd escape or writable role must fail closed
        val escapePlan = LoopPlan(
            id = "escape-plan",
            roles = mapOf(
                "ro" to RoleSpec("ro", readOnly = true),
                "writer" to RoleSpec("writer", readOnly = false),
            ),
            root = LoopNode.Parallel(
                id = "par",
                branches = listOf(
                    ParallelBranch("t1", "RO", LoopNode.Step("s1", "ro"), WorkspaceBinding.CustomCwd("../../etc", readOnly = true)),
                    ParallelBranch("t2", "W", LoopNode.Step("s2", "writer"), WorkspaceBinding.SharedCwd),
                ),
            ),
        )
        val escRes = LoopPlanValidator.validate(escapePlan, "/repo", projectTrusted = false, fromProjectConfig = true, fs = fs)
        assertFalse(escRes.isValid)
        val escCodes = escRes.errors.map { it.code }.toSet()
        assertTrue("UNTRUSTED_CUSTOM_CWD_ESCAPE" in escCodes, "Must reject CustomCwd escaping baseCwd: $escCodes")
        assertTrue("UNTRUSTED_WRITE_TOOLS" in escCodes, "Must reject untrusted project write/shell tools: $escCodes")

        // 4. Untrusted project plan that stays strictly read-only inside baseCwd passes validation
        val safeReadOnlyProjectPlan = LoopPlan(
            id = "safe-ro",
            roles = mapOf("ro" to RoleSpec("ro", readOnly = true)),
            root = LoopNode.Parallel(
                id = "par",
                branches = listOf(
                    ParallelBranch("t1", "RO", LoopNode.Step("s1", "ro"), WorkspaceBinding.CustomCwd("sub", readOnly = true)),
                ),
            ),
        )
        val safeRes = LoopPlanValidator.validate(safeReadOnlyProjectPlan, "/repo", projectTrusted = false, fromProjectConfig = true, fs = fs)
        assertTrue(safeRes.isValid, "Read-only untrusted plan inside baseCwd should validate: ${safeRes.errors}")
    }

    @Test
    fun concurrentParallelCommitsPreserveLedgerSeqOrderCheckpointParityAndAtomicDirectiveConsumption() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val lock = createPikLock()
        val counters = LinkedHashMap<String, Int>()
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val n = lock.withLock {
                val next = (counters[trackId] ?: 0) + 1
                counters[trackId] = next
                next
            }
            val verdict = if (n >= 8) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(
                    TextContent(
                        """<pik_loop_result>{"verdict":"$verdict","summary":"$trackId#$n","blackboardWrites":{"shared_key":"$trackId#$n"}}</pik_loop_result>""",
                    ),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(10, 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = n.toLong(),
            )
        }
        val plan = LoopPlan(
            id = "p0-atomic-commit",
            goal = "Strict seq-ordered parallel commits and atomic directive consumption",
            roles = (1..4).associate { i -> "r$i" to RoleSpec("r$i", readOnly = true) },
            root = LoopNode.Parallel(
                id = "par",
                branches = (1..4).map { i ->
                    ParallelBranch(
                        trackId = "t$i",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Repeat(
                            id = "rep-$i",
                            stopWhen = StopCondition.VerdictEquals("DONE", "s$i"),
                            guardrails = LoopGuardrails(maxIterations = 10, noProgressLimit = 0),
                            body = LoopNode.Step("s$i", "r$i"),
                        ),
                    )
                },
            ),
            guardrails = LoopGuardrails(maxTotalSteps = 60, noProgressLimit = 0),
        )

        val host = testHost(fs, faux)
        val snap = withContext(Dispatchers.Default) {
            val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-atomic-1", startPaused = true), scope = this)
            handle.injectDirective("APPLY_ATOMIC_DIR", trackId = "t1", mode = DirectiveMode.NEXT_STEP_NOTE)
            handle.resume()
            handle.awaitCompletion()
        }
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        val store = LoopLedgerStore.forRun("p0-atomic-1", "/repo", fs = fs, sessionDir = "/sessions")
        val entries = store.readEntries()
        val replayed = store.replayState(plan.initialBlackboard)
        val checkpoint = PikAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())

        // Strict live == checkpoint == ledger replay parity on contested shared blackboard key
        assertEquals(32L, replayed.blackboard["shared_key"]?.version)
        assertEquals(replayed.blackboard["shared_key"]?.value, snap.blackboard["shared_key"]?.value)
        assertEquals(replayed.blackboard["shared_key"]?.value, checkpoint.blackboard["shared_key"]?.value)
        assertEquals(replayed.lastSeq, checkpoint.lastSeq)
        assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
        assertTrue(replayed.pendingDirectives.isEmpty(), "Directive must be consumed atomically")
        assertTrue(
            entries.filterIsInstance<LoopLedgerEntry.StepCompleted>().any { it.consumedDirectiveIds.isNotEmpty() },
            "StepCompleted must persist consumedDirectiveIds atomically",
        )
        assertTrue(
            entries.none { it is LoopLedgerEntry.DirectiveConsumed },
            "New runs should commit consumedDirectiveIds inside StepCompleted instead of a separate racy entry",
        )
    }

    @Test
    fun nestedParallelInheritsParentReadOnlyAndCustomCwdAndRejectsDuplicateAncestorTrackId() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val toolsSeenByTrack = LinkedHashMap<String, List<String>>()
        val cwdsSeenByTrack = LinkedHashMap<String, String>()
        val lock = createPikLock()
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val tools = ctx.messages.filterIsInstance<SystemMessage>().flatMap { it.toolsAdded.orEmpty() }.map { it.name }
            lock.withLock { toolsSeenByTrack[trackId] = tools }
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"nested $trackId"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(10, 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        // Validator must reject nested parallel reusing ancestor trackId
        val dupNested = LoopPlan(
            id = "dup-nested",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Parallel(
                id = "outer",
                branches = listOf(
                    ParallelBranch(
                        trackId = "same-track",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Parallel(
                            id = "inner",
                            branches = listOf(
                                ParallelBranch("same-track", "Inner", LoopNode.Step("s1", "w"), WorkspaceBinding.ReadOnlyCwd),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val dupVal = LoopPlanValidator.validate(dupNested, "/repo", fs = fs)
        assertFalse(dupVal.isValid)
        assertTrue(dupVal.errors.any { it.code == "NESTED_DUPLICATE_TRACK_ID" })

        // Valid nested parallel inside a read-only CustomCwd("sub-ro", readOnly=true) parent branch:
        // Inner branches specify writable roles + SharedCwd, yet MUST inherit parent's /repo/sub-ro AND readOnly=true!
        val nestedPlan = LoopPlan(
            id = "nested-inherit",
            goal = "Nested parallel inherits parent workspace and readOnly",
            roles = mapOf(
                "w1" to RoleSpec("w1", readOnly = false),
                "w2" to RoleSpec("w2", readOnly = false),
            ),
            root = LoopNode.Parallel(
                id = "outer",
                branches = listOf(
                    ParallelBranch(
                        trackId = "outer-ro",
                        workspace = WorkspaceBinding.CustomCwd("sub-ro", readOnly = true),
                        node = LoopNode.Parallel(
                            id = "inner",
                            branches = listOf(
                                ParallelBranch("inner-a", "A", LoopNode.Step("sa", "w1"), WorkspaceBinding.SharedCwd),
                                ParallelBranch("inner-b", "B", LoopNode.Step("sb", "w2"), WorkspaceBinding.CustomCwd("leaf", readOnly = false)),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = withContext(Dispatchers.Default) {
            val handle = LoopOrchestrator.start(host, nestedPlan, LoopStartOptions(runId = "p0-nested-1"), scope = this)
            handle.eventFlow(replayLifecycle = true).collect { ev ->
                if (ev is LoopEvent.StepStarted) {
                    lock.withLock { cwdsSeenByTrack[ev.trackId] = ev.effectiveCwd }
                }
            }
            handle.awaitCompletion()
        }
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals("/repo/sub-ro", cwdsSeenByTrack["inner-a"], "Inner SharedCwd must stay anchored to parent CustomCwd")
        assertEquals("/repo/sub-ro/leaf", cwdsSeenByTrack["inner-b"], "Inner CustomCwd must resolve relative to parent CustomCwd")
        for (tid in listOf("inner-a", "inner-b")) {
            val tools = toolsSeenByTrack[tid].orEmpty()
            assertFalse("write" in tools, "Nested track $tid must inherit parent readOnly (got $tools)")
            assertFalse("edit" in tools, "Nested track $tid must inherit parent readOnly (got $tools)")
            assertFalse("bash" in tools, "Nested track $tid must inherit parent readOnly (got $tools)")
        }
    }

    @Test
    fun incrementalCheckpointTailReplayMatchesFullByteZeroLedgerReplayAfterMidRunCrash() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val store = LoopLedgerStore.forRun("p0-tail-replay-1", "/repo", fs = fs, sessionDir = "/sessions")
        val plan = LoopTestFixtures.selfLoop("Tail replay parity", maxIterations = 25)
        val planHash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("p0-tail-replay-1", planHash, "/repo", null, 100L, plan))
        store.append { seq, ts -> LoopLedgerEntry.RunStarted(seq, ts, "p0-tail-replay-1", planHash, plan.goal, "/repo", null) }

        val machine = LoopStateMachine(plan.initialBlackboard)
        for (i in 1..10) {
            val s = store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, "sr-$i", "main", "root/main-repeat#$i/work", "work", "worker", i) }
            machine.apply(s)
            val c = store.append { seq, ts ->
                LoopLedgerEntry.StepCompleted(
                    seq = seq,
                    timestampMs = ts,
                    stepRunId = "sr-$i",
                    trackId = "main",
                    nodePath = "root/main-repeat#$i/work",
                    stepId = "work",
                    roleId = "worker",
                    iteration = i,
                    outcome = StepOutcome(verdict = "CONTINUE", summary = "step $i", blackboardWrites = mapOf("k" to "v$i")),
                    deltaTokens = 40L,
                    blackboardWrites = mapOf("k" to "v$i"),
                )
            }
            machine.apply(c)
        }
        // Persist checkpoint at step 10
        store.saveCheckpoint(machine.toReducedState(), planId = plan.id, planName = plan.name)

        // Append 5 MORE steps after checkpoint + a truncated crash line (simulating power loss after step 15!)
        for (i in 11..15) {
            store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, "sr-$i", "main", "root/main-repeat#$i/work", "work", "worker", i) }
            store.append { seq, ts ->
                LoopLedgerEntry.StepCompleted(
                    seq = seq,
                    timestampMs = ts,
                    stepRunId = "sr-$i",
                    trackId = "main",
                    nodePath = "root/main-repeat#$i/work",
                    stepId = "work",
                    roleId = "worker",
                    iteration = i,
                    outcome = StepOutcome(verdict = "CONTINUE", summary = "step $i", blackboardWrites = mapOf("k" to "v$i")),
                    deltaTokens = 40L,
                    blackboardWrites = mapOf("k" to "v$i"),
                )
            }
        }
        store.close()
        fs.appendText(store.ledgerFilePath, """{"type":"step_started","seq":999,"trunc""")

        val compacted = store.compactCorruptLines()
        assertEquals(1, compacted)

        val viaCheckpointTail = store.replayState(plan.initialBlackboard, useCheckpoint = true)
        val viaFullLedger = store.replayState(plan.initialBlackboard, useCheckpoint = false)

        assertEquals(15, viaFullLedger.totalSteps)
        assertEquals(viaFullLedger.totalSteps, viaCheckpointTail.totalSteps)
        assertEquals(viaFullLedger.totalTokens, viaCheckpointTail.totalTokens)
        assertEquals(viaFullLedger.lastSeq, viaCheckpointTail.lastSeq)
        assertEquals(viaFullLedger.completedNodePaths, viaCheckpointTail.completedNodePaths)
        assertEquals(viaFullLedger.blackboard["k"]?.value, viaCheckpointTail.blackboard["k"]?.value)
        assertEquals(viaFullLedger.blackboard["k"]?.version, viaCheckpointTail.blackboard["k"]?.version)
    }

    @Test
    fun freshSessionWarmShellReuseStillIsolatesSessionIdAndHistoryBetweenSteps() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val seenHistorySizes = mutableListOf<Int>()
        val seenSessionFiles = mutableListOf<String>()
        var round = 0
        val faux = FauxProvider { model, ctx, _ ->
            round++
            seenHistorySizes += ctx.messages.size
            val verdict = if (round >= 4) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""SECRET_ROUND_$round <pik_loop_result>{"verdict":"$verdict","summary":"r$round"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 30, output = 10, totalTokens = 40),
                stopReason = StopReason.STOP,
                timestamp = round.toLong(),
            )
        }
        val host = testHost(fs, faux)
        val plan = LoopTestFixtures.selfLoop("Verify Fresh shell isolation", maxIterations = 6)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-fresh-iso-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(4, snap.totalSteps)
        assertEquals(160L, snap.totalTokens, "Fresh steps must bill exact delta tokens without accumulation")
        // Every Fresh step must start with exactly 2 messages (system + current step prompt) — zero carryover!
        assertEquals(listOf(2, 2, 2, 2), seenHistorySizes, "Fresh warm shell must carry zero history between steps")
        for (rec in snap.recentSteps) {
            rec.sessionFile?.let { seenSessionFiles += it }
        }
        assertEquals(4, seenSessionFiles.distinct().size, "Every Fresh step must produce a distinct persisted session file")
    }

    @Test
    fun promptAssemblerExpandsHandoffBudgetIntoUnusedSlackAndIncludesArtifactPathsAndCliContract() {
        val plan = LoopTestFixtures.selfLoop(goal = "Analyze 100x-1000x performance bottlenecks")
        val step = (plan.root as LoopNode.Repeat).body as LoopNode.Step
        val role = plan.roles.getValue("worker")
        val summary = "AXIS_1_START " + "A".repeat(4_800) + " AXIS_5_END_84MB_SDK"
        val nextFocus = "FOCUS_START " + "B".repeat(1_800) + " FOCUS_END"
        val handoff = HandoffPacket(
            stepRunId = "sr-prev-1",
            trackId = "main",
            stepId = "step-analyze",
            roleId = "performance-analyze",
            iteration = 1,
            verdict = "CONTINUE",
            summary = summary,
            nextFocus = nextFocus,
            sessionFile = "/sessions/run-1/sessions/main/prev.jsonl",
            timestampMs = 100L,
            reportFile = "/sessions/run-1/handoffs/sr-prev-1.report.md",
        )
        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = step,
            role = role,
            trackId = "main",
            iteration = 2,
            previousHandoff = handoff,
            blackboard = emptyMap(),
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = "branch: loop (ca9dc8a)",
            executesToolsExternally = true,
            isReadOnly = false,
            handoffFilePath = "/sessions/run-1/handoffs/sr-cur-2.json",
        )
        assertTrue(assembled.text.length <= LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS)
        assertTrue("AXIS_5_END_84MB_SDK" in assembled.text, "Handoff summary must absorb unused slack without mid-text truncation")
        assertTrue("FOCUS_END" in assembled.text, "nextFocus > 500 chars must not be truncated when slack is available")
        assertFalse("...(trimmed)" in assembled.text, "Must not truncate when total prompt fits easily within 16,000 chars")
        assertTrue("Full report file: /sessions/run-1/handoffs/sr-prev-1.report.md" in assembled.text)
        assertTrue("Previous session transcript: /sessions/run-1/sessions/main/prev.jsonl" in assembled.text)
        assertTrue("nextFocus" in assembled.text && "blackboardWrites" in assembled.text, "External CLI contract must advertise nextFocus and blackboardWrites")
    }

    @Test
    fun orchestratorPersistsFullStepReportAndPropagatesToNextFreshSession() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val fullAuditMarker = "DETAILED_AXIS_5_MARKER_" + "X".repeat(6_000) + "_END_REPORT"
        val bigSummary = "SUMMARY_START_" + "S".repeat(4_500) + "_SUMMARY_AXIS_5_TAIL"
        val bigFocus = "FOCUS_START_" + "F".repeat(1_200) + "_FOCUS_TAIL"
        var step2Prompt = ""

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if (""" step="step-analyze"""" in prompt) {
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            "$fullAuditMarker\n\n<pik_loop_result>{\"verdict\":\"CONTINUE\",\"summary\":\"$bigSummary\",\"done\":false,\"nextFocus\":\"$bigFocus\",\"blackboardWrites\":{\"axes\":\"Axis1..Axis5\"}}</pik_loop_result>",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                step2Prompt = prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"received","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            }
        }

        val plan = LoopPlan(
            id = "report-handoff-e2e",
            goal = "Verify full report persistence and cross-session propagation",
            roles = mapOf(
                "analyzer" to RoleSpec("analyzer", readOnly = true),
                "coder" to RoleSpec("coder", readOnly = true),
            ),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("step-analyze", "analyzer", "Analyze", sessionPolicy = SessionPolicy.Fresh),
                    LoopNode.Step("step-code", "coder", "Consume", sessionPolicy = SessionPolicy.Fresh),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-report-e2e-1"), scope = this)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue("SUMMARY_AXIS_5_TAIL" in step2Prompt, "Step 2 must receive full untruncated summary")
        assertTrue("FOCUS_TAIL" in step2Prompt, "Step 2 must receive full untruncated nextFocus")
        assertTrue("axes (v1, by main/analyzer): Axis1..Axis5" in step2Prompt, "Step 2 must receive blackboardWrites")
        val reportPathMatch = Regex("""Full report file: ([^\r\n]+)""").find(step2Prompt)
        assertNotNull(reportPathMatch, "Step 2 <previous_handoff> must include Full report file path:\n$step2Prompt")
        val reportPath = reportPathMatch.groupValues[1].trim()
        assertTrue(fs.exists(reportPath), "Persisted full step report must exist at $reportPath")
        val reportText = fs.readText(reportPath)
        assertTrue(fullAuditMarker in reportText, "Persisted report must contain full untruncated assistant output")
        assertTrue(bigSummary in reportText && bigFocus in reportText)
        assertFalse("<pik_loop_result>" in reportText, "Persisted Markdown report should strip trailing control tag")
        assertTrue("Previous session transcript:" in step2Prompt)
    }

    @Test
    fun orchestratorPreservesPartialOutputAcrossStepRetriesAndRejectsOversizedHandoffFile() = runTest {
        val fs = InMemoryFileSystem("/repo")
        // Verify oversized >1MB handoff JSON file is safely ignored (no OOM) and cleaned up
        val hugePath = "/tmp/huge-handoff.json"
        fs.writeText(hugePath, "x".repeat(LoopOutcomeExtractor.MAX_HANDOFF_FILE_BYTES.toInt() + 128))
        val boundedOutcome = LoopOutcomeExtractor.extract(
            step = LoopNode.Step("s1", "w"),
            capturedToolSignal = null,
            lastAssistant = AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"tag-fallback-ok","done":true}</pik_loop_result>""")),
                api = "openai-completions",
                provider = "openai",
                model = "test",
            ),
            handoffFilePath = hugePath,
            fs = fs,
        )
        assertEquals("tag:pik_loop_result", boundedOutcome.source)
        assertEquals("tag-fallback-ok", boundedOutcome.summary)
        assertFalse(fs.exists(hugePath), "Oversized handoff file must be deleted cleanly")

        // Verify retry passes prior attempt failure context + partial output report to attempt 2
        var attempts = 0
        var attempt2Prompt = ""
        val faux = FauxProvider { model, ctx, _ ->
            attempts++
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if (attempts == 1) {
                AssistantMessage(
                    content = listOf(TextContent("PARTIAL_FINDINGS_BEFORE_ERROR")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.ERROR,
                    errorMessage = "Simulated network drop",
                    timestamp = 1L,
                )
            } else {
                attempt2Prompt = prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"recovered","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            }
        }
        val plan = LoopPlan(
            id = "retry-partial-recovery",
            goal = "Recover from failed attempt 1",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Step("s1", "w", "Do work", maxStepRetries = 1, onError = StepErrorPolicy.RETRY_THEN_PAUSE),
            guardrails = LoopGuardrails(errorBackoffBaseMs = 1L, errorBackoffMaxMs = 5L),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "p0-retry-partial-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(2, attempts)
        assertTrue("Previous attempt recovery note:" in attempt2Prompt, "Retry prompt must carry recovery note:\n$attempt2Prompt")
        assertTrue("Simulated network drop" in attempt2Prompt)
        val partialReportMatch = Regex("""Partial output report from failed attempt: ([^\r\n]+)""").find(attempt2Prompt)
        assertNotNull(partialReportMatch, "Retry prompt must link partial report file:\n$attempt2Prompt")
        assertTrue("PARTIAL_FINDINGS_BEFORE_ERROR" in fs.readText(partialReportMatch.groupValues[1].trim()))
    }

    @Test
    fun untrustedProjectLoopDoesNotDowngradeCliPermissionWhileReadOnlyStillForcesPlan() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val settings = SettingsManager.inMemory(
            PikSettings(
                cliBackends = CliBackendsSettings(
                    permissionPolicy = CliPermissionPolicy.YOLO,
                ),
            ),
            fs,
        )
        val modelRegistry = ModelRegistry()
        val cliModel = Model(
            id = "gemini-4-neon",
            name = "Gemini Neon (AGY CLI)",
            api = KnownApi.CLI_AGY,
            provider = KnownProvider.AGY_CLI,
            baseUrl = "",
            reasoning = true,
        )
        modelRegistry.register(cliModel)
        val cliReg = CliBackendRegistry(initialDrivers = emptyList(), discoveryCachePath = null)
        val untrustedHost = LoopRuntimeHost(
            baseCwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = settings,
            modelRegistry = modelRegistry,
            authManager = null,
            apiRegistry = null,
            streamFn = null,
            mcpManager = null,
            forwardedMcpServers = emptyList(),
            cliBackendRegistry = cliReg,
            defaultModel = cliModel,
            projectTrusted = false,
            persistSessions = false,
        )
        val trackMgr = TrackSessionManager(
            trackId = "main",
            host = untrustedHost,
            trackCliRegistry = cliReg,
            trackSessionsDir = "/sessions/main",
        )
        try {
            val acceptEditsRole = RoleSpec(
                id = "coder",
                cliBackend = KnownProvider.AGY_CLI,
                modelSpec = "${KnownProvider.AGY_CLI}/${cliModel.id}",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            )
            val acqAccept = trackMgr.acquireForStep(
                runId = "r1",
                stepRunId = "sr-1",
                step = LoopNode.Step("s1", "coder"),
                role = acceptEditsRole,
                effectiveCwd = "/repo",
                forceReadOnly = false,
                previousTrackSessionFile = null,
            ) { emptyMap() }
            assertEquals(
                CliPermissionPolicy.ACCEPT_EDITS,
                acqAccept.session.effectiveCliPermissionPolicy(),
                "Untrusted project must NOT downgrade explicit ACCEPT_EDITS permission",
            )

            val inheritRole = RoleSpec(
                id = "yolo-worker",
                cliBackend = KnownProvider.AGY_CLI,
                modelSpec = "${KnownProvider.AGY_CLI}/${cliModel.id}",
                cliPermission = null,
                readOnly = false,
            )
            val acqInherit = trackMgr.acquireForStep(
                runId = "r1",
                stepRunId = "sr-2",
                step = LoopNode.Step("s2", "yolo-worker"),
                role = inheritRole,
                effectiveCwd = "/repo",
                forceReadOnly = false,
                previousTrackSessionFile = null,
            ) { emptyMap() }
            assertEquals(
                CliPermissionPolicy.YOLO,
                acqInherit.session.effectiveCliPermissionPolicy(),
                "Untrusted project must NOT downgrade inherited YOLO permission",
            )

            val readOnlyRole = RoleSpec(
                id = "auditor",
                cliBackend = KnownProvider.AGY_CLI,
                modelSpec = "${KnownProvider.AGY_CLI}/${cliModel.id}",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = true,
            )
            val acqRo = trackMgr.acquireForStep(
                runId = "r1",
                stepRunId = "sr-3",
                step = LoopNode.Step("s3", "auditor"),
                role = readOnlyRole,
                effectiveCwd = "/repo",
                forceReadOnly = false,
                previousTrackSessionFile = null,
            ) { emptyMap() }
            assertEquals(
                CliPermissionPolicy.PLAN,
                acqRo.session.effectiveCliPermissionPolicy(),
                "Explicit readOnly role must still enforce PLAN permission",
            )
        } finally {
            trackMgr.closeAll()
            untrustedHost.close()
        }
    }

    // ==================== P0-1 ~ P0-5 Handoff Fidelity & Propagation Regression Suite ====================

    @Test
    fun p0_1_multiTurnStepPreservesEarlierAssistantAnalysisAndTrailingTagAcrossTurns() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/README.md", "hello repo\n")
        val turn1Analysis = "TURN1_DEEP_ANALYSIS_EVIDENCE_" + "Z".repeat(2_000) + "_TURN1_TAIL"
        var step2Prompt = ""

        // Case A: Local model outputs detailed analysis in Turn 1 + tool call, then calls ONLY loop_handoff
        // (zero TextContent!) in Turn 2. Step 1 report & Step 2 prompt must retain Turn 1's analysis.
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val toolResultsCount = ctx.messages.count { it is dev.pik.ai.model.ToolResultMessage }
            if (""" step="step-1"""" in prompt) {
                if (toolResultsCount == 0) {
                    AssistantMessage(
                        content = listOf(
                            TextContent(turn1Analysis),
                            dev.pik.ai.model.ToolCall(
                                id = "tc-read-1",
                                name = "read",
                                arguments = buildJsonObject { put("path", "README.md") },
                            ),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(30, 15, totalTokens = 45),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = 1L,
                    )
                } else {
                    // Turn 2: ONLY loop_handoff tool call with empty TextContent and a terse summary
                    AssistantMessage(
                        content = listOf(
                            dev.pik.ai.model.ToolCall(
                                id = "tc-handoff-1",
                                name = "loop_handoff",
                                arguments = buildJsonObject {
                                    put("verdict", "CONTINUE")
                                    put("summary", "Brief handoff summary")
                                    put("done", false)
                                },
                            ),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = 2L,
                    )
                }
            } else {
                step2Prompt = prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"step2-done","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(20, 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = 3L,
                )
            }
        }

        val plan = LoopPlan(
            id = "p0-1-multiturn",
            goal = "Preserve multi-turn analysis",
            roles = mapOf("worker" to RoleSpec("worker", readOnly = true)),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("step-1", "worker", "Analyze"),
                    LoopNode.Step("step-2", "worker", "Consume"),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions("p0-1-run-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        val reportPathMatch = Regex("""Full report file: ([^\r\n]+)""").find(step2Prompt)
        assertNotNull(reportPathMatch, "Step 2 must receive Step 1 report file:\n$step2Prompt")
        val reportText = fs.readText(reportPathMatch.groupValues[1].trim())
        assertTrue(turn1Analysis in reportText, "Persisted report must preserve Turn 1 analysis even when Turn 2 has zero text")
        assertTrue("Report excerpt:" in step2Prompt, "Step 2 must inline Report excerpt in unused prompt slack for sandboxed CLIs")
        assertTrue("TURN1_DEEP_ANALYSIS_EVIDENCE_" in step2Prompt && "_TURN1_TAIL" in step2Prompt)

        // Case B: Multi-turn `<pik_loop_result>` in Turn 1 followed by a trailing confirmation turn ("Finished.")
        val turn1WithTag = AssistantMessage(
            content = listOf(TextContent("Analysis body.\n<pik_loop_result>{\"verdict\":\"APPROVED\",\"summary\":\"all verified\",\"done\":true}</pik_loop_result>")),
            api = "openai-completions",
            provider = "openai",
            model = "test",
            stopReason = StopReason.TOOL_USE,
        )
        val turn2WrapUp = AssistantMessage(
            content = listOf(TextContent("Finished.")),
            api = "openai-completions",
            provider = "openai",
            model = "test",
            stopReason = StopReason.STOP,
        )
        val extracted = LoopOutcomeExtractor.extract(
            step = LoopNode.Step("s1", "worker"),
            capturedToolSignal = null,
            lastAssistant = turn2WrapUp,
            handoffFilePath = null,
            fs = fs,
            stepAssistants = listOf(turn1WithTag, turn2WrapUp),
        )
        assertEquals("tag:pik_loop_result", extracted.source)
        assertEquals("APPROVED", extracted.verdict)
        assertTrue(extracted.done)
        assertEquals("all verified", extracted.summary)
    }

    @Test
    fun p0_2_parentToParallelAndForkJoinAndMailboxReportsPropagateIncludingAfterResume() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val lock = createPikLock()
        val promptsByStep = LinkedHashMap<String, String>()

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val stepMatch = Regex("""<loop_step[^>]*step="([^"]+)"""").find(prompt)
            val stepId = stepMatch?.groupValues?.get(1).orEmpty()
            lock.withLock { promptsByStep[stepId] = prompt }
            val body = when (stepId) {
                "step-arch" -> "ARCH_DEEP_SPEC_DETAILS\n<pik_loop_result>{\"verdict\":\"CONTINUE\",\"summary\":\"Architecture ready: modular bus\",\"nextFocus\":\"Explore A and B\"}</pik_loop_result>"
                "explore-a" -> "EXPLORE_A_FULL_EVIDENCE\n<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Branch A: AST approach\",\"done\":true}</pik_loop_result>"
                "explore-b" -> "EXPLORE_B_FULL_EVIDENCE\n<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Branch B: DAG approach\",\"done\":true}</pik_loop_result>"
                else -> "<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Judge converged A and B\",\"done\":true}</pik_loop_result>"
            }
            AssistantMessage(
                content = listOf(TextContent(body)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(20, 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val plan = LoopPlan(
            id = "p0-2-topo-handoff",
            goal = "Propagate Parent -> Parallel -> Judge",
            roles = mapOf(
                "architect" to RoleSpec("architect", readOnly = true),
                "explorer-a" to RoleSpec("explorer-a", readOnly = true),
                "explorer-b" to RoleSpec("explorer-b", readOnly = true),
                "judge" to RoleSpec("judge", readOnly = true),
            ),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("step-arch", "architect", "Design architecture"),
                    LoopNode.Parallel(
                        id = "par-explore",
                        join = JoinPolicy.WAIT_ALL,
                        branches = listOf(
                            ParallelBranch(
                                trackId = "track-a",
                                workspace = WorkspaceBinding.ReadOnlyCwd,
                                node = LoopNode.Step("explore-a", "explorer-a", "Explore A", writeSlot = "findings_a"),
                            ),
                            ParallelBranch(
                                trackId = "track-b",
                                workspace = WorkspaceBinding.ReadOnlyCwd,
                                node = LoopNode.Step("explore-b", "explorer-b", "Explore B", writeSlot = "findings_b"),
                            ),
                        ),
                    ),
                    LoopNode.Step("step-judge", "judge", "Synthesize", readSlots = listOf("findings_a", "findings_b")),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions("p0-2-run-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        val promptA = promptsByStep.getValue("explore-a")
        val promptB = promptsByStep.getValue("explore-b")
        val promptJudge = promptsByStep.getValue("step-judge")

        // Parent -> Parallel children must inherit step-arch handoff and report file
        assertTrue("Architecture ready: modular bus" in promptA, "track-a must inherit parent handoff:\n$promptA")
        assertTrue("Architecture ready: modular bus" in promptB, "track-b must inherit parent handoff:\n$promptB")
        assertTrue("Full report file:" in promptA && "Full report file:" in promptB)

        // Parallel -> Judge must receive <parallel_handoffs count="2"> with both branch summaries & report files
        assertTrue("""<parallel_handoffs count="2">""" in promptJudge, "Judge must receive parallel_handoffs:\n$promptJudge")
        assertTrue("""<branch_handoff track="track-a" from_step="explore-a" actor="explorer-a" verdict="DONE">""" in promptJudge)
        assertTrue("""<branch_handoff track="track-b" from_step="explore-b" actor="explorer-b" verdict="DONE">""" in promptJudge)
        assertTrue("Branch A: AST approach" in promptJudge && "Branch B: DAG approach" in promptJudge)
        assertTrue("[report:" in promptJudge, "Blackboard writeSlot entries must carry reportFile pointer:\n$promptJudge")

        // Verify Crash-Resume right before step-judge still delivers <parallel_handoffs count="2">
        val store = LoopLedgerStore.forRun("p0-2-run-1", "/repo", fs = fs, sessionDir = "/sessions")
        val allEntries = store.readEntries()
        val entriesBeforeJudge = allEntries.filterNot { e ->
            (e is LoopLedgerEntry.StepStarted && e.stepId == "step-judge") ||
                (e is LoopLedgerEntry.StepCompleted && e.stepId == "step-judge") ||
                (e is LoopLedgerEntry.RunStatusChanged && e.status == LoopRunStatus.COMPLETED)
        }
        val resumeRunId = "p0-2-resume-1"
        val resumeStore = LoopLedgerStore.forRun(resumeRunId, "/repo", fs = fs, sessionDir = "/sessions")
        val origEnv = store.loadPlanEnvelope()!!
        resumeStore.savePlanEnvelope(origEnv.copy(runId = resumeRunId))
        fs.writeText(
            resumeStore.ledgerFilePath,
            entriesBeforeJudge.joinToString("\n") { PikAiJson.encodeToString(LoopLedgerEntry.serializer(), it) } + "\n",
        )
        var resumedJudgePrompt = ""
        val fauxResume = FauxProvider { model, ctx, _ ->
            resumedJudgePrompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"resumed-judge-ok","done":true}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(10, 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 2L,
            )
        }
        val host2 = testHost(fs, fauxResume)
        val snap2 = LoopOrchestrator.resume(host2, resumeRunId, scope = this).awaitCompletion()
        host2.close()
        assertEquals(LoopRunStatus.COMPLETED, snap2.status)
        assertTrue("""<parallel_handoffs count="2">""" in resumedJudgePrompt, "Resumed judge must still receive both parallel handoffs:\n$resumedJudgePrompt")
        assertTrue("Branch A: AST approach" in resumedJudgePrompt && "Branch B: DAG approach" in resumedJudgePrompt)

        // Verify MailboxMessage carries verdict & reportFile to auditor track
        var auditorPrompt = ""
        val fauxMail = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val isCoder = """<loop_step[^>]*role="coder"""".toRegex().containsMatchIn(prompt)
            val body = if (isCoder) {
                "CODER_FULL_DIFF_NOTES\n<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Implemented fix\",\"mailChannel\":\"review_queue\",\"mailMessage\":\"Please audit fix\"}</pik_loop_result>"
            } else {
                auditorPrompt = prompt
                "<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Audit ok\",\"done\":true}</pik_loop_result>"
            }
            AssistantMessage(
                content = listOf(TextContent(body)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(10, 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 3L,
            )
        }
        val host3 = testHost(fs, fauxMail)
        val mailPlan = LoopTestFixtures.parallelDual("Mail report propagation", maxIterations = 2, useWorktree = false)
        val snap3 = LoopOrchestrator.start(host3, mailPlan, LoopStartOptions("p0-2-mail-1"), scope = this).awaitCompletion()
        host3.close()
        assertEquals(LoopRunStatus.COMPLETED, snap3.status)
        assertTrue("verdict=DONE" in auditorPrompt && "report=" in auditorPrompt, "Auditor mailbox must carry verdict & reportFile:\n$auditorPrompt")
    }

    @Test
    fun p0_3_handoffExtractionToleratesFencesPreservesMalformedFilesAndAdaptsSandboxedContract() {
        val fs = InMemoryFileSystem("/repo")
        val step = LoopNode.Step("s1", "worker", publishToMailbox = "review_q")

        // 1. Markdown-fenced JSON + stringified boolean "true" in handoff file -> parsed cleanly & deleted
        val fencedPath = "/tmp/fenced-handoff.json"
        fs.writeText(
            fencedPath,
            """
            <think>double checking</think>
            ```json
            {"verdict":"APPROVED","done":"true","summary":"fenced-ok","next_focus":"ship it"}
            ```
            """.trimIndent(),
        )
        val fencedOut = LoopOutcomeExtractor.extract(step, null, null, fencedPath, fs)
        assertEquals("file:handoff", fencedOut.source)
        assertEquals("APPROVED", fencedOut.verdict)
        assertTrue(fencedOut.done)
        assertEquals("ship it", fencedOut.nextFocus)
        assertFalse(fs.exists(fencedPath), "Valid parsed handoff file must be cleaned up")

        // 2. Malformed JSON in handoff file -> NOT deleted, warning emitted, falls back cleanly
        val badPath = "/tmp/malformed-handoff.json"
        fs.writeText(badPath, """{"verdict": "DONE", broken_json""")
        val warnings = mutableListOf<String>()
        val fallbackOut = LoopOutcomeExtractor.extract(
            step = step,
            capturedToolSignal = null,
            lastAssistant = AssistantMessage(
                content = listOf(TextContent("""Unclosed tail <pik_loop_result>{"verdict":"DONE","summary":"recovered-unclosed"}""")),
                api = "openai-completions",
                provider = "openai",
                model = "test",
            ),
            handoffFilePath = badPath,
            fs = fs,
            onWarning = { warnings += it },
        )
        assertTrue(fs.exists(badPath), "Malformed handoff file must be preserved for diagnostics instead of silently deleted")
        assertTrue(warnings.any { "Malformed handoff JSON" in it })
        assertEquals("tag:pik_loop_result", fallbackOut.source, "Unclosed trailing <pik_loop_result> with valid JSON must recover")
        assertEquals("DONE", fallbackOut.verdict)
        assertEquals("recovered-unclosed", fallbackOut.summary)

        // 3. Unrelated JSON object without recognized signal keys is rejected
        val unrelatedPath = "/tmp/unrelated.json"
        fs.writeText(unrelatedPath, """{"unrelated_key": 42}""")
        val unrelatedWarnings = mutableListOf<String>()
        val unrelatedOut = LoopOutcomeExtractor.extract(
            step = step,
            capturedToolSignal = null,
            lastAssistant = AssistantMessage(
                content = listOf(TextContent("plain text fallback")),
                api = "openai-completions",
                provider = "openai",
                model = "test",
            ),
            handoffFilePath = unrelatedPath,
            fs = fs,
            onWarning = { unrelatedWarnings += it },
        )
        assertEquals("fallback", unrelatedOut.source)
        assertTrue(fs.exists(unrelatedPath), "Unrecognized JSON handoff must be preserved")
        assertTrue(unrelatedWarnings.isNotEmpty())

        // 4. Sandboxed external CLI contract leads with inline `<pik_loop_result>` and consistent camelCase mail fields
        val plan = LoopTestFixtures.selfLoop("Sandbox contract check")
        val role = plan.roles.getValue("worker")
        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = step,
            role = role,
            trackId = "main",
            iteration = 1,
            previousHandoff = HandoffPacket("sr-0", "main", "s0", "worker", 1, "CONTINUE", "Short summary", timestampMs = 1L),
            blackboard = emptyMap(),
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = null,
            executesToolsExternally = true,
            isReadOnly = false,
            handoffFilePath = "/sessions/run/handoffs/sr-1.json",
            previousReportPreview = "SANDBOX_INLINE_REPORT_DETAILS",
            preferInlineContract = true,
        )
        assertTrue("avoids external sandbox write restrictions" in assembled.text)
        assertTrue("`mailChannel`/`mailMessage`" in assembled.text)
        assertTrue("Report excerpt:\nSANDBOX_INLINE_REPORT_DETAILS" in assembled.text)
    }

    @Test
    fun p0_4_blackboardPrioritizesRecentKeysPreventsStarvationAndSteerNowNeverLosesDirective() = runTest {
        val plan = LoopTestFixtures.selfLoop("Blackboard & steer check")
        val role = plan.roles.getValue("worker")

        // 1. 10 blackboard keys where k9/k10 are most recently updated -> must NOT be dropped by oldest-8 insertion order
        val bb10 = LinkedHashMap<String, BlackboardEntry>()
        for (i in 1..10) {
            bb10["k$i"] = BlackboardEntry(
                key = "k$i",
                value = "val-$i",
                version = 1L,
                updatedByTrack = "main",
                updatedByRole = "worker",
                updatedAtMs = i.toLong() * 100L,
            )
        }
        val assembledRecent = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = LoopNode.Step("s1", "worker"),
            role = role,
            trackId = "main",
            iteration = 1,
            previousHandoff = null,
            blackboard = bb10,
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = null,
            executesToolsExternally = false,
            isReadOnly = false,
            handoffFilePath = null,
        )
        assertTrue("- k10 (v1" in assembledRecent.text && "- k9 (v1" in assembledRecent.text, "Most recent slots must be prioritized:\n${assembledRecent.text}")
        assertTrue("additional blackboard keys omitted:" in assembledRecent.text && "k1 (v1" in assembledRecent.text && "k2 (v1" in assembledRecent.text)

        // 2. Oversized slot #1 must NOT starve/evict explicit readSlot #2
        val bbStarve = linkedMapOf(
            "huge_patch" to BlackboardEntry("huge_patch", "P".repeat(20_000), 1L, "t1", "coder", 10L),
            "critical_directive" to BlackboardEntry("critical_directive", "FIX_AUTH_BUG_NOW", 2L, "main", "reviewer", 20L),
        )
        val assembledFair = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = LoopNode.Step("s2", "worker", readSlots = listOf("huge_patch", "critical_directive")),
            role = role,
            trackId = "main",
            iteration = 1,
            previousHandoff = null,
            blackboard = bbStarve,
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = null,
            executesToolsExternally = true,
            isReadOnly = false,
            handoffFilePath = null,
        )
        assertTrue("FIX_AUTH_BUG_NOW" in assembledFair.text, "Oversized slot #1 must not starve slot #2:\n${assembledFair.text}")
        assertTrue(assembledFair.text.length <= LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS)

        // 3. STEER_NOW injected right when Step 1 is finishing (or undelivered before step exit) must NOT be lost
        val fs = InMemoryFileSystem("/repo")
        var stepCalls = 0
        var step2Prompt = ""
        val step1Entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowStep1Finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            stepCalls++
            if (stepCalls == 1) {
                step1Entered.complete(Unit)
                allowStep1Finish.await()
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"step1 done"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            } else {
                step2Prompt = prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"step2 saw directive","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            }
        }
        val steerPlan = LoopPlan(
            id = "p0-4-steer",
            goal = "Never drop STEER_NOW",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                guardrails = LoopGuardrails(maxIterations = 3, noProgressLimit = 0),
                body = LoopNode.Step("work", "w", "Do work"),
            ),
        )
        val host = testHost(fs, faux)
        val handle = LoopOrchestrator.start(host, steerPlan, LoopStartOptions("p0-4-steer-1"), scope = this)
        step1Entered.await()
        // Inject STEER_NOW while Step 1 is active: whether consumed by Step 1's extra turn OR deferred to Step 2,
        // the directive MUST appear in at least one model prompt and NEVER be silently dropped!
        handle.injectDirective("MUST_NOT_BE_LOST_DIRECTIVE", trackId = "main", mode = DirectiveMode.STEER_NOW)
        allowStep1Finish.complete(Unit)
        val snap = handle.awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue("MUST_NOT_BE_LOST_DIRECTIVE" in step2Prompt, "Directive must be delivered to model:\n$step2Prompt")
    }

    @Test
    fun p0_5_passedVerifierOutputIsPreservedInPreviousHandoff() {
        val plan = LoopTestFixtures.selfLoop("Preserve passing verifier output")
        val role = plan.roles.getValue("worker")
        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = LoopNode.Step("review", "worker"),
            role = role,
            trackId = "main",
            iteration = 2,
            previousHandoff = HandoffPacket(
                stepRunId = "sr-1",
                trackId = "main",
                stepId = "code",
                roleId = "coder",
                iteration = 1,
                verdict = "READY_FOR_REVIEW",
                summary = "Implemented parser",
                verifierPassed = true,
                verifierOutput = "42 tests passed, 0 failed in 1.2s",
                timestampMs = 1L,
            ),
            blackboard = emptyMap(),
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = null,
            executesToolsExternally = false,
            isReadOnly = true,
            handoffFilePath = null,
        )
        assertTrue("Previous verification PASSED:" in assembled.text, "Passed verifier status must be preserved:\n${assembled.text}")
        assertTrue("42 tests passed, 0 failed in 1.2s" in assembled.text)
    }

    @Test
    fun inlineHandoffPrioritizesBlackboardOverExcerptDeduplicatesReportPathsAndPreservesOutlineHeadTail() {
        val plan = LoopTestFixtures.selfLoop("Inline handoff fidelity without external file reads")
        val role = plan.roles.getValue("worker")
        val longReportPath =
            """C:\Users\Administrator\.pik\agent\sessions\--G--Study-PIK-3--\loops\loop-compare-agy-v2-20261230\handoffs\sr-01a2c653-1942-7de8-bcec-762308e3c3be.report.md"""
        val summary = "Audited all 7 KMP modules on HEAD 25d9f70. " + "S".repeat(1_300) + " END_OF_SUMMARY."
        val nextFocus = "Approve Wave 3A P0 fixes then run Wave3 benchmarks across Axes 1-5."

        // 9 structured blackboard keys totaling ~5.7KB, all sharing the same 157-char reportFile as previousHandoff.
        val bb = LinkedHashMap<String, BlackboardEntry>()
        bb["already_at_honest_floor"] = BlackboardEntry("already_at_honest_floor", "HonestFloorList " + "H".repeat(450), 1, "main", "analyzer", 10L, longReportPath)
        bb["repo_head_commit"] = BlackboardEntry("repo_head_commit", "25d9f70df3", 1, "main", "analyzer", 20L, longReportPath)
        bb["audit_scope"] = BlackboardEntry("audit_scope", "All 7 KMP modules, read-only", 1, "main", "analyzer", 30L, longReportPath)
        bb["p0_blockers"] = BlackboardEntry("p0_blockers", "P0_START " + "P".repeat(1_900) + " P0_TAIL_MARKER", 1, "main", "analyzer", 40L, longReportPath)
        for (axis in 1..5) {
            val key = "perf_axis_$axis"
            bb[key] = BlackboardEntry(key, "Axis${axis}_START " + "A".repeat(520) + " AXIS${axis}_TAIL_MARKER", 1, "main", "analyzer", (50 + axis).toLong(), longReportPath)
        }

        // Large 30KB multi-section Markdown report preview
        val hugePreview = buildString {
            appendLine("## 一、P0 阻塞缺陷")
            appendLine("OPENING_P0_EVIDENCE_MARKER: LoopPlanLoader.kt:36-93 bypass.")
            appendLine("Detail ".repeat(1_800))
            appendLine("## 二、5 条独立性能主轴")
            for (axis in 1..5) {
                appendLine("### Axis $axis 性能主轴 (100x-1000x)")
                appendLine("Body for axis $axis. ".repeat(180))
            }
            appendLine("## 三、已达 Honest Floor")
            appendLine("Clean subsystems list.")
            appendLine("## 四、Wave 3A/3B 实施建议")
            appendLine("CLOSING_WAVE3_TAIL_MARKER: Fix P0s first, then Axis 1 -> Axis 5.")
        }

        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = LoopNode.Step("step-probe", "worker", "Verify inline handoff"),
            role = role,
            trackId = "main",
            iteration = 1,
            previousHandoff = HandoffPacket(
                stepRunId = "sr-1",
                trackId = "main",
                stepId = "step-analyze",
                roleId = "analyzer",
                iteration = 1,
                verdict = "CONTINUE",
                summary = summary,
                nextFocus = nextFocus,
                reportFile = longReportPath,
                sessionFile = """C:\Users\Administrator\.pik\agent\sessions\s1.jsonl""",
                timestampMs = 100L,
            ),
            blackboard = bb,
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = "branch: loop (25d9f70df3)\nClean working tree.",
            executesToolsExternally = true,
            isReadOnly = true,
            handoffFilePath = null,
            previousReportPreview = hugePreview,
            preferInlineContract = true,
        )

        assertTrue(
            assembled.text.length <= LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS,
            "Assembled prompt must stay within MAX_TOTAL_PROMPT_CHARS (${assembled.text.length})",
        )

        // 1. Report path deduplication: the 157-char path must appear ONCE (in <previous_handoff>), not repeated 8x in blackboard.
        val pathOccurrences = assembled.text.windowed(longReportPath.length).count { it == longReportPath }
        assertEquals(1, pathOccurrences, "Primary handoff report path must not be repeated across blackboard lines")

        // 2. Blackboard priority over raw Report excerpt: all 8 selected keys must fit 100% UNTRUNCATED!
        val bbMatch = Regex("""(?s)<loop_blackboard>.*?</loop_blackboard>""").find(assembled.text)
        assertNotNull(bbMatch, "Prompt must contain <loop_blackboard>")
        val bbSection = bbMatch.value
        assertFalse("...(trimmed)" in bbSection, "Structured blackboard must not be starved/trimmed by Report excerpt:\n$bbSection")
        assertTrue("P0_TAIL_MARKER" in bbSection, "Full p0_blockers blackboard entry must survive inline")
        for (axis in 1..5) {
            assertTrue("AXIS${axis}_TAIL_MARKER" in bbSection, "Full perf_axis_$axis entry must survive inline")
        }
        assertTrue("already_at_honest_floor (v1" in bbSection, "Omitted 9th key manifest must still be listed cleanly")

        // 3. Report excerpt preserves Markdown outline + opening head + closing tail conclusions!
        assertTrue("Report excerpt:" in assembled.text, "Remaining slack must still populate Report excerpt")
        assertTrue("Sections:" in assembled.text, "Truncated Markdown excerpt must include section outline")
        assertTrue("Axis 5 性能主轴" in assembled.text, "Section outline must expose later axes even under truncation")
        assertTrue("OPENING_P0_EVIDENCE_MARKER" in assembled.text, "Excerpt head must survive")
        assertTrue("CLOSING_WAVE3_TAIL_MARKER" in assembled.text, "Excerpt tail conclusions must survive")

        // 4. Shared non-primary reportFile across multiple blackboard slots uses compact [report#1] alias legend once.
        val earlierReportPath = """C:\Users\Administrator\.pik\agent\sessions\earlier-step-report.md"""
        val bbSharedEarlier = mapOf(
            "slot_a" to BlackboardEntry("slot_a", "valA", 1, "main", "step0", 1L, earlierReportPath),
            "slot_b" to BlackboardEntry("slot_b", "valB", 1, "main", "step0", 2L, earlierReportPath),
            "slot_c" to BlackboardEntry("slot_c", "valC", 1, "main", "step0", 3L, earlierReportPath),
        )
        val assembledAlias = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = LoopNode.Step("step-probe", "worker", "Check alias dedupe"),
            role = role,
            trackId = "main",
            iteration = 2,
            previousHandoff = HandoffPacket("sr-2", "main", "step-1", "worker", 1, "CONTINUE", "short", reportFile = longReportPath, timestampMs = 200L),
            blackboard = bbSharedEarlier,
            peekedMails = emptyList(),
            pendingDirectives = emptyList(),
            gitSummary = null,
            executesToolsExternally = true,
            isReadOnly = true,
            handoffFilePath = null,
        )
        val earlierOccurrences = assembledAlias.text.windowed(earlierReportPath.length).count { it == earlierReportPath }
        assertEquals(1, earlierOccurrences, "Shared non-primary report path across 3 slots must appear only once in legend:\n${assembledAlias.text}")
        assertTrue("[report#1]" in assembledAlias.text && "- [report#1] = $earlierReportPath" in assembledAlias.text)
    }

    @Test
    fun multiTurnStepSeparatesBriefToolUseNarrationFromPrimaryReportAndPreview() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/README.md", "hello\n")

        // Unit check: substantive earlier turn (>= 400 chars or Markdown heading) is NEVER moved to intermediateNotes.
        val substantiveTurn1 = AssistantMessage(
            content = listOf(TextContent("## Early Findings\nDetailed evidence " + "E".repeat(450))),
            api = "openai-completions",
            provider = "openai",
            model = "test",
            stopReason = StopReason.TOOL_USE,
        )
        val finalTurn = AssistantMessage(
            content = listOf(TextContent("## Final Summary\nWrapping up " + "F".repeat(300))),
            api = "openai-completions",
            provider = "openai",
            model = "test",
            stopReason = StopReason.STOP,
        )
        val preserved = LoopOutcomeExtractor.separatePrimaryAndIntermediateTurns(listOf(substantiveTurn1, finalTurn))
        assertTrue(preserved.intermediateNotes.isEmpty(), "Substantive earlier turns must remain in primaryText")
        assertTrue("## Early Findings" in preserved.primaryText && "## Final Summary" in preserved.primaryText)

        // End-to-end check: brief TOOL_USE progress narration turns are separated into ## Intermediate Turn Notes,
        // excluded from Step 2 Report excerpt, and summary quoting "## Full Assistant Output" cannot hijack preview slicing.
        var step1Turn = 0
        var step2Prompt = ""
        val finalDeliveryBody = buildString {
            appendLine("## 一、核心审计结论")
            appendLine("PRIMARY_REPORT_OPENING_MARKER")
            appendLine("Analysis details. ".repeat(400))
            appendLine("## 二、性能主轴")
            appendLine("### Axis 1")
            appendLine("Axis details. ".repeat(400))
            appendLine("## 三、最终行动计划")
            appendLine("PRIMARY_REPORT_CLOSING_MARKER")
        }

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if (""" step="step-analyze"""" in prompt) {
                step1Turn++
                when (step1Turn) {
                    1, 2, 3 -> AssistantMessage(
                        content = listOf(
                            TextContent("PROGRESS_NARRATION_TURN_$step1Turn: Waiting for module audit ($step1Turn/3)..."),
                            dev.pik.ai.model.ToolCall(
                                id = "tc-read-$step1Turn",
                                name = "read",
                                arguments = buildJsonObject { put("path", "README.md") },
                            ),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = step1Turn.toLong(),
                    )
                    else -> AssistantMessage(
                        content = listOf(
                            TextContent(
                                "$finalDeliveryBody\n<pik_loop_result>{\"verdict\":\"CONTINUE\",\"summary\":\"Completed audit (even mentions ## Full Assistant Output safely)\",\"done\":false}</pik_loop_result>",
                            ),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(40, 20, totalTokens = 60),
                        stopReason = StopReason.STOP,
                        timestamp = 10L,
                    )
                }
            } else {
                step2Prompt = prompt
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"verified","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(20, 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = 20L,
                )
            }
        }

        val plan = LoopPlan(
            id = "narration-separation-e2e",
            goal = "Separate progress narration from primary delivery",
            roles = mapOf("worker" to RoleSpec("worker", readOnly = true)),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Step("step-analyze", "worker", "Analyze"),
                    LoopNode.Step("step-next", "worker", "Consume"),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions("narration-sep-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        val reportMatch = Regex("""Full report file: ([^\r\n]+)""").find(step2Prompt)
        assertNotNull(reportMatch)
        val reportText = fs.readText(reportMatch.groupValues[1].trim())
        val fullIdx = reportText.indexOf("## Full Assistant Output")
        val notesIdx = reportText.indexOf("## Intermediate Turn Notes")
        assertTrue(fullIdx >= 0 && notesIdx > fullIdx, "Persisted report must keep ## Intermediate Turn Notes after ## Full Assistant Output")
        assertTrue("PROGRESS_NARRATION_TURN_1" in reportText.substring(notesIdx), "Audit history must still keep narration in Intermediate Turn Notes")
        assertFalse("PROGRESS_NARRATION_TURN_1" in reportText.substring(fullIdx, notesIdx), "Primary section must not start with narration")

        // Step 2 inline Report excerpt must exclude intermediate narration and keep primary opening + closing!
        assertTrue("Report excerpt:" in step2Prompt)
        assertFalse("PROGRESS_NARRATION_TURN_1" in step2Prompt, "Inline Report excerpt must NOT be polluted by intermediate narration:\n$step2Prompt")
        assertTrue("PRIMARY_REPORT_OPENING_MARKER" in step2Prompt, "Inline Report excerpt must start with primary delivery")
        assertTrue("PRIMARY_REPORT_CLOSING_MARKER" in step2Prompt, "Inline Report excerpt must preserve closing conclusions")
    }

    @Test
    fun p0_parallelEpochIsolationStrictSeqOrderingAndFirstCompleteCancelOthersResume() = runTest {
        // 1. Strict causal ordering via monotonic seq even under identical timestampMs or clock rollback
        val older = HandoffPacket("sr-1", "main", "s1", "r", 1, "CONTINUE", "old", timestampMs = 5_000L, seq = 4L)
        val newerSameMs = HandoffPacket("sr-2", "main", "s2", "r", 1, "CONTINUE", "new-same-ms", timestampMs = 5_000L, seq = 5L)
        val newerClockSkew = HandoffPacket("sr-3", "main", "s3", "r", 1, "CONTINUE", "new-skew", timestampMs = 4_000L, seq = 6L)
        assertTrue(newerSameMs.isStrictlyNewerThan(older), "Higher seq must beat equal timestampMs")
        assertTrue(newerClockSkew.isStrictlyNewerThan(newerSameMs), "Higher seq must beat wall-clock rollback")
        assertFalse(older.isStrictlyNewerThan(newerSameMs))

        // 2. Repeat + Parallel epoch isolation: Round 2 skipped branch must NOT leak Round 1's stale handoff into Judge
        val fs = InMemoryFileSystem("/repo")
        val judgePromptsByRound = mutableListOf<String>()
        var roundCounter = 0
        val fauxEpoch = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            when {
                """ step="prep"""" in prompt -> {
                    roundCounter++
                    val verdict = if (roundCounter == 1) "BOTH" else "ONLY_A"
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"prep-$roundCounter"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 1_000L, // Deliberately constant timestamp to also test seq ordering!
                    )
                }
                """ step="branch-a-step"""" in prompt -> AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"R${roundCounter}_BRANCH_A_FRESH"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1_000L,
                )
                """ step="branch-b-step"""" in prompt -> AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"R${roundCounter}_BRANCH_B_STALE_IF_LEAKED"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1_000L,
                )
                else -> {
                    judgePromptsByRound += prompt
                    val done = roundCounter >= 2
                    val verdict = if (done) "DONE" else "CONTINUE"
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"judge-$roundCounter","done":$done}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 1_000L,
                    )
                }
            }
        }
        val epochPlan = LoopPlan(
            id = "p0-epoch-isolation",
            goal = "Isolate parallel branch handoffs across Repeat iterations",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "judge"),
                guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
                body = LoopNode.Sequence(
                    id = "seq",
                    steps = listOf(
                        LoopNode.Step("prep", "w", "Prepare"),
                        LoopNode.Parallel(
                            id = "par",
                            branches = listOf(
                                ParallelBranch("track-a", "A", LoopNode.Step("branch-a-step", "w"), WorkspaceBinding.ReadOnlyCwd),
                                ParallelBranch(
                                    "track-b",
                                    "B",
                                    LoopNode.Branch(
                                        id = "cond-b",
                                        selector = BranchSelector.LastVerdict(stepId = "prep"),
                                        cases = mapOf("BOTH" to LoopNode.Step("branch-b-step", "w")),
                                        otherwise = null,
                                    ),
                                    WorkspaceBinding.ReadOnlyCwd,
                                ),
                            ),
                        ),
                        LoopNode.Step("judge", "w", "Judge"),
                    ),
                ),
            ),
        )
        val hostEpoch = testHost(fs, fauxEpoch)
        val snapEpoch = LoopOrchestrator.start(hostEpoch, epochPlan, LoopStartOptions("p0-epoch-1"), scope = this).awaitCompletion()
        hostEpoch.close()

        assertEquals(LoopRunStatus.COMPLETED, snapEpoch.status)
        assertEquals(2, judgePromptsByRound.size)
        assertTrue("R1_BRANCH_A_FRESH" in judgePromptsByRound[0] && "R1_BRANCH_B_STALE_IF_LEAKED" in judgePromptsByRound[0])
        assertTrue("R2_BRANCH_A_FRESH" in judgePromptsByRound[1], "Round 2 judge must receive Round 2 branch A:\n${judgePromptsByRound[1]}")
        assertFalse(
            "R1_BRANCH_B_STALE_IF_LEAKED" in judgePromptsByRound[1],
            "Round 2 judge MUST NOT receive stale Round 1 handoff from skipped branch B:\n${judgePromptsByRound[1]}",
        )

        // 3. FIRST_COMPLETE_CANCEL_OTHERS: cancelled loser excluded from downstream handoff AND never re-run on crash-resume
        val fsRace = InMemoryFileSystem("/repo")
        var afterPrompt = ""
        val loserStep1Done = kotlinx.coroutines.CompletableDeferred<Unit>()
        val fauxRace = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            when {
                """ step="loser-1"""" in prompt -> {
                    loserStep1Done.complete(Unit)
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"LOSER_PARTIAL_SHOULD_NOT_LEAK"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 1L,
                    )
                }
                """ step="loser-2"""" in prompt -> {
                    delay(10_000L)
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"loser-late"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 2L,
                    )
                }
                """ step="winner-step"""" in prompt -> {
                    loserStep1Done.await()
                    delay(20L)
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"WINNER_ONLY_HANDOFF","done":true}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 3L,
                    )
                }
                else -> {
                    afterPrompt = prompt
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"after-ok","done":true}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 4L,
                    )
                }
            }
        }
        val racePlan = LoopPlan(
            id = "p0-race-resume",
            goal = "Persist ParallelCompleted for FIRST_COMPLETE_CANCEL_OTHERS",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Parallel(
                        id = "par-race",
                        join = JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS,
                        branches = listOf(
                            ParallelBranch("fast", "Fast", LoopNode.Step("winner-step", "w"), WorkspaceBinding.ReadOnlyCwd),
                            ParallelBranch(
                                "slow",
                                "Slow",
                                LoopNode.Sequence("slow-seq", listOf(LoopNode.Step("loser-1", "w"), LoopNode.Step("loser-2", "w"))),
                                WorkspaceBinding.ReadOnlyCwd,
                            ),
                        ),
                    ),
                    LoopNode.Step("after", "w", "Consume winner"),
                ),
            ),
        )
        val hostRace1 = testHost(fsRace, fauxRace)
        val snapRace1 = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                LoopOrchestrator.start(hostRace1, racePlan, LoopStartOptions("p0-race-1"), scope = this).awaitCompletion()
            }
        }
        hostRace1.close()

        assertEquals(LoopRunStatus.COMPLETED, snapRace1.status)
        assertTrue("WINNER_ONLY_HANDOFF" in afterPrompt, "Downstream must receive winner handoff:\n$afterPrompt")
        assertFalse("LOSER_PARTIAL_SHOULD_NOT_LEAK" in afterPrompt, "Cancelled loser must NOT leak into downstream handoff:\n$afterPrompt")

        // Crash right after ParallelCompleted and before 'after' step executes -> resume must NOT re-run loser-2!
        val raceStore = LoopLedgerStore.forRun("p0-race-1", "/repo", fs = fsRace, sessionDir = "/sessions")
        val entriesBeforeAfter = raceStore.readEntries().filterNot { e ->
            (e is LoopLedgerEntry.StepStarted && e.stepId == "after") ||
                (e is LoopLedgerEntry.StepCompleted && e.stepId == "after") ||
                (e is LoopLedgerEntry.RunStatusChanged && e.status == LoopRunStatus.COMPLETED)
        }
        assertTrue(entriesBeforeAfter.any { it is LoopLedgerEntry.ParallelCompleted }, "Ledger must persist ParallelCompleted")
        val resumeRaceStore = LoopLedgerStore.forRun("p0-race-resume-1", "/repo", fs = fsRace, sessionDir = "/sessions")
        resumeRaceStore.savePlanEnvelope(raceStore.loadPlanEnvelope()!!.copy(runId = "p0-race-resume-1"))
        fsRace.writeText(
            resumeRaceStore.ledgerFilePath,
            entriesBeforeAfter.joinToString("\n") { PikAiJson.encodeToString(LoopLedgerEntry.serializer(), it) } + "\n",
        )
        val resumedStepIds = mutableListOf<String>()
        var resumedAfterPrompt = ""
        val fauxRaceResume = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val stepMatch = Regex(""" step="([^"]+)"""").find(prompt)
            resumedStepIds += (stepMatch?.groupValues?.get(1) ?: "unknown")
            resumedAfterPrompt = prompt
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"resumed-after","done":true}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(10, 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 5L,
            )
        }
        val hostRace2 = testHost(fsRace, fauxRaceResume)
        val snapRace2 = LoopOrchestrator.resume(hostRace2, "p0-race-resume-1", scope = this).awaitCompletion()
        hostRace2.close()

        assertEquals(LoopRunStatus.COMPLETED, snapRace2.status)
        assertEquals(listOf("after"), resumedStepIds, "Resume after ParallelCompleted must run ONLY downstream 'after' and NEVER re-run cancelled loser-2")
        assertTrue("WINNER_ONLY_HANDOFF" in resumedAfterPrompt)
        assertFalse("LOSER_PARTIAL_SHOULD_NOT_LEAK" in resumedAfterPrompt)
    }

    @Test
    fun p0_parallelJudgeReceivesBranchReportPreviewsAndRespects16kCapWith16Branches() = runTest {
        // 1. Fork-Join Parallel -> Judge must inline Report excerpts for BOTH branches when slack permits
        val fs = InMemoryFileSystem("/repo")
        var judgePrompt = ""
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            when {
                """ step="explore-a"""" in prompt -> AssistantMessage(
                    content = listOf(
                        TextContent(
                            "## Concept A Deep Architecture\nBRANCH_A_FULL_REPORT_SECRET_EVIDENCE\n" +
                                "<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Concept A brief\",\"done\":true}</pik_loop_result>",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
                """ step="explore-b"""" in prompt -> AssistantMessage(
                    content = listOf(
                        TextContent(
                            "## Concept B Sensory Design\nBRANCH_B_FULL_REPORT_SECRET_EVIDENCE\n" +
                                "<pik_loop_result>{\"verdict\":\"DONE\",\"summary\":\"Concept B brief\",\"done\":true}</pik_loop_result>",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
                else -> {
                    judgePrompt = prompt
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"judged","done":true}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 3L,
                    )
                }
            }
        }
        val plan = LoopPlan(
            id = "p0-parallel-preview",
            goal = "Propagate parallel branch report excerpts to Judge",
            roles = mapOf("w" to RoleSpec("w", readOnly = true)),
            root = LoopNode.Sequence(
                id = "seq",
                steps = listOf(
                    LoopNode.Parallel(
                        id = "par",
                        branches = listOf(
                            ParallelBranch("a", "A", LoopNode.Step("explore-a", "w"), WorkspaceBinding.ReadOnlyCwd),
                            ParallelBranch("b", "B", LoopNode.Step("explore-b", "w"), WorkspaceBinding.ReadOnlyCwd),
                        ),
                    ),
                    LoopNode.Step("judge", "w", "Judge both branches"),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions("p0-par-preview-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertTrue("BRANCH_A_FULL_REPORT_SECRET_EVIDENCE" in judgePrompt, "Judge must inline Branch A report excerpt:\n$judgePrompt")
        assertTrue("BRANCH_B_FULL_REPORT_SECRET_EVIDENCE" in judgePrompt, "Judge must inline Branch B report excerpt:\n$judgePrompt")

        // 2. 16 parallel branches under tight prompt budget must NEVER breach MAX_TOTAL_PROMPT_CHARS (16,000)
        val manyHandoffs = (1..16).map { i ->
            HandoffPacket(
                stepRunId = "sr-br-$i",
                trackId = "track-$i",
                stepId = "step-$i",
                roleId = "explorer-$i",
                iteration = 1,
                verdict = "DONE",
                summary = "Branch $i findings: " + "X".repeat(600),
                nextFocus = "Focus $i: " + "F".repeat(200),
                reportFile = "/very/long/path/to/sessions/project/loops/run-12345678/handoffs/sr-br-$i.report.md",
                sessionFile = "/very/long/path/to/sessions/project/loops/run-12345678/sessions/track-$i/session-$i.jsonl",
                timestampMs = i.toLong(),
                seq = i.toLong(),
            )
        }
        val bigBb = (1..8).associate { i ->
            "slot_$i" to BlackboardEntry("slot_$i", "V".repeat(1_200), 1L, "main", "w", i.toLong())
        }
        val assembled16 = LoopPromptAssembler.assembleStepPrompt(
            plan = LoopTestFixtures.selfLoop("G".repeat(4_500)),
            step = LoopNode.Step("judge", "worker", "T".repeat(2_000)),
            role = RoleSpec("worker", readOnly = true),
            trackId = "main",
            iteration = 1,
            previousHandoff = null,
            blackboard = bigBb,
            peekedMails = emptyList(),
            pendingDirectives = listOf(LoopDirective("d1", null, "Note " + "N".repeat(800), DirectiveMode.NEXT_STEP_NOTE, 1L)),
            gitSummary = "M file.kt\n".repeat(120),
            executesToolsExternally = true,
            isReadOnly = true,
            handoffFilePath = null,
            upstreamHandoffs = manyHandoffs,
            upstreamReportPreviews = manyHandoffs.associate { it.stepRunId to "Preview ".repeat(300) },
        )
        assertTrue(
            assembled16.text.length <= LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS,
            "16-branch parallel prompt MUST NOT exceed ${LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS} chars (got ${assembled16.text.length})",
        )
        assertTrue("<loop_contract>" in assembled16.text && "</loop_contract>" in assembled16.text)
        assertTrue("</parallel_handoffs>" in assembled16.text)
    }

    @Test
    fun p0_mailboxRoutingPreservesMailMessageAndNeverSkipsDefaultPublishChannel() {
        val fs = InMemoryFileSystem("/repo")
        val step = LoopNode.Step("code", "worker", publishToMailbox = "fix_queue")

        // Case 1: mailMessage provided WITHOUT mailChannel -> must route mailMessage (not summary!) to publishToMailbox
        val out1 = LoopOutcomeExtractor.extract(
            step = step,
            capturedToolSignal = StructuredLoopSignal(
                verdict = "CONTINUE",
                summary = "Generic summary",
                mailChannel = null,
                mailMessage = "Targeted message for fix_queue",
            ),
            lastAssistant = null,
            handoffFilePath = null,
            fs = fs,
        )
        assertEquals(1, out1.outgoingMails.size)
        assertEquals("fix_queue", out1.outgoingMails[0].channel)
        assertEquals("Targeted message for fix_queue", out1.outgoingMails[0].body)

        // Case 2: side-channel mailChannel="alerts" -> must deliver alerts AND still publish default summary to fix_queue
        val out2 = LoopOutcomeExtractor.extract(
            step = step,
            capturedToolSignal = StructuredLoopSignal(
                verdict = "CONTINUE",
                summary = "Implemented commit ready for audit",
                mailChannel = "alerts",
                mailMessage = "High memory spike observed",
            ),
            lastAssistant = null,
            handoffFilePath = null,
            fs = fs,
        )
        assertEquals(2, out2.outgoingMails.size)
        assertEquals(OutgoingMail("alerts", "High memory spike observed"), out2.outgoingMails[0])
        assertEquals(OutgoingMail("fix_queue", "Implemented commit ready for audit"), out2.outgoingMails[1])

        // Case 3: explicit mailChannel matches publishToMailbox -> emit ONCE with mailMessage (no duplicate)
        val out3 = LoopOutcomeExtractor.extract(
            step = step,
            capturedToolSignal = StructuredLoopSignal(
                verdict = "CONTINUE",
                summary = "Summary text",
                mailChannel = "fix_queue",
                mailMessage = "Custom body on default channel",
            ),
            lastAssistant = null,
            handoffFilePath = null,
            fs = fs,
        )
        assertEquals(listOf(OutgoingMail("fix_queue", "Custom body on default channel")), out3.outgoingMails)
    }

    @Test
    fun p0_reuseRoleElidesRedundantGoalSelfEchoAndUnchangedBlackboardWhileKeepingChanges() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val bigGoal = "LONG_GOAL_SPEC_" + "G".repeat(2_500) + "_GOAL_END"
        val prompts = mutableListOf<String>()
        var round = 0

        val faux = FauxProvider { model, ctx, _ ->
            round++
            val latestUser = ctx.messages.filterIsInstance<UserMessage>().lastOrNull()?.let { contentText(it.content) }.orEmpty()
            prompts += latestUser
            when (round) {
                1 -> AssistantMessage(
                    content = listOf(
                        TextContent(
                            "TURN1_MASSIVE_REPORT_" + "R".repeat(3_500) + "_REPORT_END\n" +
                                "<pik_loop_result>{\"verdict\":\"CONTINUE\",\"summary\":\"TURN1_LONG_SUMMARY_" + "S".repeat(1_200) +
                                "\",\"nextFocus\":\"KEEP_THIS_NEXT_FOCUS\",\"blackboardWrites\":{\"static_key\":\"STATIC_VAL_" +
                                "A".repeat(800) + "\",\"dynamic_key\":\"DYN_V1\"}}</pik_loop_result>",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(40, 20, totalTokens = 60),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
                2 -> AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"DONE","summary":"finished","done":true}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(20, 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
                else -> AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"done","done":true}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 3L,
                )
            }
        }
        val plan = LoopPlan(
            id = "p0-reuse-deecho",
            goal = bigGoal,
            roles = mapOf("worker" to RoleSpec("worker", readOnly = true)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                guardrails = LoopGuardrails(maxIterations = 3, noProgressLimit = 0),
                body = LoopNode.Step(
                    id = "work",
                    roleId = "worker",
                    promptTemplate = "Advance task",
                    sessionPolicy = SessionPolicy.ReuseRole(maxStepsPerSession = 3, maxContextRatio = 0.9),
                ),
            ),
        )
        val host = testHost(fs, faux)
        val snap = LoopOrchestrator.start(host, plan, LoopStartOptions("p0-reuse-deecho-1"), scope = this).awaitCompletion()
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        assertEquals(2, prompts.size)
        // Turn 1 (fresh session) gets full goal
        assertTrue("LONG_GOAL_SPEC_" in prompts[0])
        // Turn 2 (REUSED_ROLE on same session) elides goal, Report excerpt self-echo, and unchanged blackboard value!
        assertTrue("(unchanged from earlier turn in this session)" in prompts[1], "Reused session must elide full goal:\n${prompts[1]}")
        assertFalse("LONG_GOAL_SPEC_" in prompts[1])
        assertFalse("Report excerpt:" in prompts[1], "Reused same-session handoff must NOT re-echo Report excerpt:\n${prompts[1]}")
        assertFalse("TURN1_MASSIVE_REPORT_" in prompts[1])
        assertTrue("KEEP_THIS_NEXT_FOCUS" in prompts[1], "Next focus must still be preserved on reused session")
        assertTrue("unchanged in this session:" in prompts[1] && "static_key(v1)" in prompts[1], "Unchanged blackboard keys must collapse to compact index:\n${prompts[1]}")
        assertFalse("STATIC_VAL_" in prompts[1], "Unchanged blackboard value must not be re-inlined on same session")
        assertTrue(prompts[1].length < prompts[0].length, "Reused turn prompt (${prompts[1].length}) must be smaller than Turn 1 (${prompts[0].length})")
    }

    @Test
    fun p0_workspaceDeltaClearsStaleCommitsRecordsWorkingDeltaAndMailCarriesGitAnchors() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.mkdirs("/repo/.git")

        var gitPhase = 0
        var statusCallCount = 0
        val mockGitProc = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult = ProcessResult("", exitCode = 1)

            override suspend fun executeDirect(
                binary: String,
                args: List<String>,
                cwd: String,
                timeoutMs: Long?,
            ): ProcessResult {
                if (binary != "git") return ProcessResult("", exitCode = 1)
                return when {
                    args.firstOrNull() == "status" -> {
                        statusCallCount++
                        when (gitPhase) {
                            0 -> ProcessResult("# branch.oid aaa1111111\n# branch.head main\n", 0)
                            1 -> ProcessResult("# branch.oid bbb2222222\n# branch.head main\n", 0)
                            else -> ProcessResult(
                                "# branch.oid bbb2222222\n# branch.head main\n1 .M N... 100644 100644 100644 000 000 src/Beta.kt\n",
                                0,
                            )
                        }
                    }
                    args.firstOrNull() == "log" -> ProcessResult(
                        "bbb2222 feat: step 1\n src/Alpha.kt | 12 ++++++------\n 1 file changed, 6 insertions(+), 6 deletions(-)\n",
                        0,
                    )
                    args.firstOrNull() == "diff" -> ProcessResult(
                        " src/Beta.kt | 4 ++--\n 1 file changed, 2 insertions(+), 2 deletions(-)\n",
                        0,
                    )
                    else -> ProcessResult("", 0)
                }
            }
        }

        val mgr = LoopWorkspaceManager("run-git-delta", "/repo", "/sessions/run", fs, mockGitProc)
        // Before Step 1: HEAD = aaa1111111
        val preSummary = mgr.gitShortSummary("/repo", preferCached = false)
        assertNotNull(preSummary)
        val preHead = mgr.currentCachedHeadOid("/repo")
        val prePorcelain = mgr.currentCachedPorcelainMap("/repo")
        assertEquals("aaa1111111", preHead)

        // Step 1 commits -> HEAD advances to bbb2222222
        gitPhase = 1
        val (head1, porc1) = mgr.collectGitProgressSnapshot("/repo", isReadOnly = false)
        val delta1 = mgr.recordStepWorkspaceDelta("/repo", preHead, head1, prePorcelain, porc1)
        assertEquals("aaa1111111", delta1.preHead)
        assertEquals("bbb2222222", delta1.postHead)
        assertEquals(listOf("src/Alpha.kt"), delta1.changedFiles)
        val afterStep1 = mgr.gitShortSummary("/repo", preferCached = true).orEmpty()
        assertTrue("Recent step commits:" in afterStep1 && "bbb2222" in afterStep1, "Step 1 commit delta must appear:\n$afterStep1")

        // Step 2 edits src/Beta.kt WITHOUT committing (HEAD remains bbb2222222) -> stale commit MUST clear, working delta appears!
        val preHead2 = mgr.currentCachedHeadOid("/repo")
        val prePorcelain2 = mgr.currentCachedPorcelainMap("/repo")
        gitPhase = 2
        val (head2, porc2) = mgr.collectGitProgressSnapshot("/repo", isReadOnly = false)
        val delta2 = mgr.recordStepWorkspaceDelta("/repo", preHead2, head2, prePorcelain2, porc2)
        assertEquals("bbb2222222", delta2.postHead)
        assertTrue("src/Beta.kt" in delta2.changedFiles)
        val afterStep2 = mgr.gitShortSummary("/repo", preferCached = true).orEmpty()
        assertFalse("Recent step commits:" in afterStep2, "Stale Step 1 commits MUST be cleared when Step 2 made no commit:\n$afterStep2")
        assertTrue("Last step changes:" in afterStep2 && "src/Beta.kt" in afterStep2, "Uncommitted step delta must appear:\n$afterStep2")

        // Verify <mailbox_messages> renders gitBaseHead..gitHead and changedFiles cleanly for concurrent FollowTrack auditors
        val mailPrompt = LoopPromptAssembler.assembleStepPrompt(
            plan = LoopTestFixtures.selfLoop("Audit commits"),
            step = LoopNode.Step("audit", "worker", consumeMailbox = "review_q"),
            role = RoleSpec("worker", readOnly = true),
            trackId = "auditor",
            iteration = 1,
            previousHandoff = null,
            blackboard = emptyMap(),
            peekedMails = listOf(
                MailboxMessage(
                    id = "m-1",
                    seq = 1L,
                    channel = "review_q",
                    fromTrackId = "coder",
                    fromRoleId = "coder",
                    fromStepId = "code",
                    body = "Please audit step 1",
                    timestampMs = 10L,
                    verdict = "CONTINUE",
                    reportFile = "/sessions/r1.report.md",
                    gitBaseHead = "aaa1111111",
                    gitHead = "bbb2222222",
                    changedFiles = listOf("src/Alpha.kt", "src/Extra.kt"),
                ),
            ),
            pendingDirectives = emptyList(),
            gitSummary = afterStep2,
            executesToolsExternally = true,
            isReadOnly = true,
            handoffFilePath = null,
        )
        assertTrue("commits=aaa1111111..bbb2222222" in mailPrompt.text, "Mailbox must expose commit range:\n${mailPrompt.text}")
        assertTrue("files=src/Alpha.kt,src/Extra.kt" in mailPrompt.text, "Mailbox must expose changed files:\n${mailPrompt.text}")
        // Verify non-cached gitShortSummary triggers live git status refresh (for FollowTrack/RO tracks)
        val beforeLiveCalls = statusCallCount
        mgr.gitShortSummary("/repo", preferCached = false)
        assertEquals(beforeLiveCalls + 1, statusCallCount, "preferCached=false must refresh live git status")
    }
}
