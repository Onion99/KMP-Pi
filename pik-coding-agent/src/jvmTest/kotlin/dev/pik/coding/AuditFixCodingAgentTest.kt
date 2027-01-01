package dev.pik.coding

import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.coding.loop.DirectiveMode
import dev.pik.coding.loop.JoinPolicy
import dev.pik.coding.loop.LoopLedgerEntry
import dev.pik.coding.loop.LoopLedgerStore
import dev.pik.coding.loop.LoopNode
import dev.pik.coding.loop.LoopOrchestrator
import dev.pik.coding.loop.LoopOutcomeExtractor
import dev.pik.coding.loop.LoopPlan
import dev.pik.coding.loop.LoopTestFixtures
import dev.pik.coding.loop.LoopRunStatus
import dev.pik.coding.loop.LoopRuntimeHost
import dev.pik.coding.loop.LoopStartOptions
import dev.pik.coding.loop.ParallelBranch
import dev.pik.coding.loop.RoleSpec
import dev.pik.coding.loop.StepOutcome
import dev.pik.coding.loop.StepVerifierSpec
import dev.pik.coding.loop.streamLoopHandleOutput
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.EditTool
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuditFixCodingAgentTest {

    @Test
    fun sessionManagerIsolatesSchemaInvalidRowsDuringLazyScanAndResume() {
        val fs = InMemoryFileSystem("/repo")
        val path = "/sessions/corrupt-schema.jsonl"
        fs.mkdirs("/sessions")
        val lines = listOf(
            """{"type":"session","version":3,"id":"s-corrupt","timestamp":"2026-12-28T00:00:00Z","cwd":"/repo"}""",
            """{"type":"message","id":"m1","parentId":null,"timestamp":"2026-12-28T00:00:01Z","message":{"role":"user","content":"hello valid"}}""",
            // Schema-invalid: content is an integer (not String/Array)
            """{"type":"message","id":"m2","parentId":"m1","timestamp":"2026-12-28T00:00:02Z","message":{"role":"user","content":12345}}""",
            // Schema-invalid: assistant missing api/provider/model/stopReason
            """{"type":"message","id":"m3","parentId":"m1","timestamp":"2026-12-28T00:00:03Z","message":{"role":"assistant","content":[{"type":"text","text":"broken"}]}}""",
            // Schema-invalid: usage entry missing required kind/provider/model
            """{"type":"usage","id":"u1","parentId":"m1","timestamp":"2026-12-28T00:00:04Z","usage":{"input":1,"output":1}}""",
            // Valid message after corrupted lines
            """{"type":"message","id":"m4","parentId":"m1","timestamp":"2026-12-28T00:00:05Z","message":{"role":"user","content":"still recoverable"}}""",
        ).joinToString("\n") + "\n"
        fs.writeText(path, lines)

        val sm = SessionManager.open(path, cwd = "/repo", sessionDir = "/sessions", fs = fs)
        val ctx = sm.buildSessionContext()
        val entries = sm.getEntries()
        val tree = sm.getTree()

        assertTrue(ctx.messages.size >= 2, "Valid user messages must recover cleanly: ${ctx.messages}")
        assertTrue(entries.isNotEmpty())
        assertTrue(tree.isNotEmpty())
    }

    @Test
    fun concurrentExecuteBashRejectedWhilePromptStreamingPreservingToolPairing(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val toolEntered = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val model = BuiltInModels.all.first()
        var turn = 0

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                model = model,
                sessionManager = SessionManager.inMemory("/repo"),
                streamFn = { m, _, _ ->
                    val t = turn++
                    AssistantMessageEventStream().apply {
                        val msg = if (t == 0) {
                            AssistantMessage(
                                content = listOf(ToolCall("tc_pair_1", "slow_tool", buildJsonObject {})),
                                api = m.api,
                                provider = m.provider,
                                model = m.id,
                                stopReason = StopReason.TOOL_USE,
                            )
                        } else {
                            AssistantMessage(
                                content = listOf(TextContent("done")),
                                api = m.api,
                                provider = m.provider,
                                model = m.id,
                                stopReason = StopReason.STOP,
                            )
                        }
                        push(AssistantMessageEvent.Done(msg.stopReason, msg))
                        end(msg)
                    }
                },
                customTools = listOf(
                    object : dev.pik.agent.AgentTool {
                        override val name = "slow_tool"
                        override val label = "slow_tool"
                        override val description = "slow"
                        override val parameters = dev.pik.schema.schemaObject {}
                        override suspend fun execute(
                            toolCallId: String,
                            params: kotlinx.serialization.json.JsonObject,
                            onUpdate: suspend (AgentToolResult) -> Unit,
                        ): AgentToolResult {
                            toolEntered.complete(Unit)
                            releaseTool.await()
                            return AgentToolResult(listOf(TextContent("tool-ok")))
                        }
                    },
                ),
            ),
        )
        try {
            val promptJob = launch { session.prompt("run tool") }
            withTimeout(3_000L) { toolEntered.await() }

            // Context-included bash MUST be rejected while a prompt turn is active
            assertFailsWith<IllegalStateException> {
                session.executeBash("echo intrude", excludeFromContext = false)
            }

            releaseTool.complete(Unit)
            withTimeout(3_000L) { promptJob.join() }

            // Verify ToolCall is immediately followed by ToolResult with nothing interleaved
            val msgs = session.messages
            val asstIdx = msgs.indexOfFirst { it.asAssistantOrNull() != null }
            assertTrue(asstIdx >= 0 && asstIdx + 1 < msgs.size)
            val nextLlm = (msgs[asstIdx + 1] as? AgentMessage.Llm)?.message
            assertTrue(nextLlm is ToolResultMessage, "ToolResult must immediately follow Assistant(toolCalls), got ${msgs[asstIdx + 1]}")
        } finally {
            session.dispose()
        }
    }

    @Test
    fun executeWithSpillCapsDiskUsageAndEditToolRejectsOversizedFiles(): Unit = runBlocking(Dispatchers.IO) {
        val tempDir = Files.createTempDirectory("pik-audit-spill").toFile()
        try {
            val fs = defaultFileSystem()
            val exec = defaultProcessExecutor()
            val isWin = System.getProperty("os.name").lowercase().contains("win")
            val cmd = if (isWin) {
                "1..400 | ForEach-Object { '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef' }"
            } else {
                "i=0; while [ \$i -lt 400 ]; do echo '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; i=\$((i+1)); done"
            }
            val spillCap = 4_096L
            val res = exec.executeWithSpill(
                command = cmd,
                cwd = tempDir.absolutePath,
                timeoutMs = 15_000L,
                maxTailBytes = 1_024,
                createSpillFile = { File(tempDir, "bounded-spill.log").absolutePath },
                shell = ShellKind.AUTO,
                maxSpillBytes = spillCap,
            )
            assertNotNull(res.fullOutputPath)
            val spillFile = File(res.fullOutputPath)
            assertTrue(spillFile.exists())
            assertTrue(
                spillFile.length() <= spillCap + 128L,
                "Spill file size ${spillFile.length()} must stay bounded by maxSpillBytes=$spillCap",
            )

            // EditTool rejects files larger than MAX_EDIT_FILE_BYTES without OOM
            val fakeBigFs = object : dev.pik.coding.platform.FileSystem by InMemoryFileSystem("/repo") {
                override fun exists(path: String): Boolean = true
                override fun isDirectory(path: String): Boolean = false
                override fun fileSize(path: String): Long = EditTool.MAX_EDIT_FILE_BYTES + 1L
                override fun readText(path: String): String = error("Must not read oversized file into heap")
            }
            val editTool = EditTool("/repo", fakeBigFs)
            assertFailsWith<IllegalArgumentException> {
                editTool.execute(
                    "tc1",
                    buildJsonObject {
                        put("path", "huge.txt")
                        put(
                            "edits",
                            buildJsonArray {
                                add(buildJsonObject { put("oldText", "a"); put("newText", "b") })
                            },
                        )
                    },
                ) {}
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun loopVerifierRethrowsCancellationException(): Unit = runBlocking(Dispatchers.Default) {
        val started = CompletableDeferred<Unit>()
        val cancellingExec = object : ProcessExecutor {
            override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit): ProcessResult {
                started.complete(Unit)
                delay(10_000L)
                return ProcessResult("", 0)
            }

            override suspend fun executeWithSpill(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                maxTailBytes: Int,
                createSpillFile: (() -> String)?,
                shell: ShellKind,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult {
                started.complete(Unit)
                delay(10_000L)
                return ProcessResult("", 0)
            }
        }
        val job = async {
            LoopOutcomeExtractor.runVerifier(
                verifier = StepVerifierSpec(command = "sleep 10"),
                effectiveCwd = "/repo",
                outcome = StepOutcome(verdict = "DONE", summary = "ok", done = true),
                processExecutor = cancellingExec,
            )
        }
        withTimeout(3_000L) { started.await() }
        job.cancel(CancellationException("cancelled verifier"))
        assertFailsWith<CancellationException> { job.await() }
    }

    @Test
    fun loopParallelAllBranchExceptionsReturnFailedExitCode1AndSteerNowPersistsToLedger(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val noopExec = object : ProcessExecutor {
            override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit) =
                ProcessResult("", 1)
        }

        // 1. Parallel branches all throwing exceptions must fail the run (status=FAILED, exitCode=1)
        run {
            val host = LoopRuntimeHost.create(
                cwd = "/repo",
                agentDir = "/agent",
                sessionDir = "/sessions",
                fs = fs,
                processExecutor = noopExec,
                modelRegistry = ModelRegistry(),
                streamFn = { _, _, _ -> AssistantMessageEventStream() },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
            )
            val brokenPlan = LoopPlan(
                id = "all-throw",
                name = "All Throw Parallel",
                goal = "test",
                roles = mapOf("r1" to RoleSpec(id = "r1", systemPrompt = "hi", readOnly = true)),
                root = LoopNode.Parallel(
                    id = "p1",
                    join = JoinPolicy.WAIT_ALL,
                    branches = listOf(
                        ParallelBranch(trackId = "t1", node = LoopNode.Step(id = "s1", roleId = "r1", promptTemplate = "go")),
                        ParallelBranch(trackId = "t2", node = LoopNode.Step(id = "s2", roleId = "r1", promptTemplate = "go")),
                    ),
                ),
            )
            try {
                val handle = LoopOrchestrator.start(
                    host,
                    brokenPlan,
                    LoopStartOptions(
                        runId = "all-throw-1",
                        trackUiContextFactory = { tid, _ -> error("Simulated branch $tid crash") },
                    ),
                    scope = this,
                )
                val code = withTimeout(5_000L) {
                    streamLoopHandleOutput(handle, jsonMode = false, writeStdout = {}, writeStderr = {})
                }
                val snap = handle.awaitCompletion()
                assertEquals(LoopRunStatus.FAILED, snap.status, "All parallel branches throwing must yield FAILED, got ${snap.status}")
                assertEquals(1, code, "CLI exit code must be non-zero (1) when all parallel branches fail")
            } finally {
                host.close()
            }
        }

        // 2. STEER_NOW persists DirectiveEnqueued to ledger even while session is busy
        run {
            val stepInFlight = CompletableDeferred<Unit>()
            val releaseStep = CompletableDeferred<Unit>()
            val host = LoopRuntimeHost.create(
                cwd = "/repo",
                agentDir = "/agent",
                sessionDir = "/sessions",
                fs = fs,
                processExecutor = noopExec,
                modelRegistry = ModelRegistry(),
                streamFn = { m, _, _ ->
                    AssistantMessageEventStream().also { s ->
                        launch {
                            stepInFlight.complete(Unit)
                            releaseStep.await()
                            val msg = AssistantMessage(
                                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"steered"}</pik_loop_result>""")),
                                api = m.api,
                                provider = m.provider,
                                model = m.id,
                                stopReason = StopReason.STOP,
                            )
                            s.send(AssistantMessageEvent.Done(StopReason.STOP, msg))
                            s.end(msg)
                        }
                    }
                },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
            )
            try {
                val plan = LoopTestFixtures.selfLoop("Steer persistence test", maxIterations = 2)
                val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "steer-persist-1"), scope = this)
                withTimeout(5_000L) { stepInFlight.await() }
                val dir = handle.injectDirective("focus on security", mode = DirectiveMode.STEER_NOW)
                releaseStep.complete(Unit)
                withTimeout(5_000L) { handle.awaitCompletion() }

                val runDir = fs.resolve("/sessions", "loops/steer-persist-1")
                val entries = LoopLedgerStore(runDir, fs).readEntries()
                assertTrue(
                    entries.any { it is LoopLedgerEntry.DirectiveEnqueued && it.directive.id == dir.id },
                    "STEER_NOW directive must be persisted as DirectiveEnqueued in ledger.jsonl",
                )
            } finally {
                host.close()
            }
        }
    }

    @Test
    fun interactiveModeExitAwaitsActiveLoopTeardownBeforeCancellingScope(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val stepStarted = CompletableDeferred<Unit>()
        val model = BuiltInModels.all.first()
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                model = model,
                sessionManager = SessionManager.inMemory("/repo"),
                streamFn = { _, _, _ ->
                    AssistantMessageEventStream().also {
                        stepStarted.complete(Unit)
                    }
                },
            ),
        )
        val term = VirtualTerminal(columns = 100, rows = 30)
        val mode = InteractiveMode(
            session = session,
            terminal = term,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
            ),
        )
        val runJob = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
        try {
            val plan = LoopTestFixtures.selfLoop("Exit teardown test", maxIterations = 2)
            assertTrue(mode.loopController.startPlan(plan), "Loop plan should start")
            withTimeout(5_000L) { stepStarted.await() }

            mode.requestExit(0)
            val exitCode = withTimeout(6_000L) { runJob.await() }
            assertEquals(0, exitCode)
            // After InteractiveMode.run() returns, the loop must already be cleanly stopped (not leaked)
            assertTrue(!mode.loopController.isLoopRunningOrPaused(), "Active loop must be stopped before InteractiveMode.run() returns")
            assertEquals(LoopRunStatus.STOPPED, mode.loopController.currentSnapshot()?.status)
        } finally {
            session.dispose()
        }
    }

    @Test
    fun loopCheckpointPreservesStateByteOffsetSoConcurrentEntriesAreNeverSkippedOnReplay(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val runDir = "/sessions/loops/ckpt-race"
        val store = LoopLedgerStore(runDir, fs)

        // Append RunStarted + Step 1
        store.append { seq, ts ->
            LoopLedgerEntry.RunStarted(
                seq = seq,
                timestampMs = ts,
                runId = "ckpt-race",
                planHash = "h",
                goal = "g",
                baseCwd = "/repo",
            )
        }
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-1",
                trackId = "main",
                stepId = "s1",
                nodePath = "s1",
                roleId = "r1",
                iteration = 1,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "step1"),
            )
        }
        // Snapshot reduced state + exact byte offset at seq=2
        val snapOffsetAtSeq2 = store.currentTrackedLedgerBytes()
        val stateAtSeq2 = store.replayState(emptyMap()).copy(ledgerByteOffset = snapOffsetAtSeq2)
        assertEquals(1, stateAtSeq2.totalSteps)

        // Simulate concurrent track appending Step 2 BEFORE checkpoint for seq=2 hits disk
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-2",
                trackId = "t2",
                stepId = "s2",
                nodePath = "s2",
                roleId = "r1",
                iteration = 1,
                outcome = StepOutcome(verdict = "DONE", summary = "step2"),
            )
        }

        // Save checkpoint with preserveStateOffset=true -> MUST stamp snapOffsetAtSeq2, NOT current EOF!
        store.saveCheckpointIfDue(
            state = stateAtSeq2,
            planId = "p",
            planName = "p",
            force = true,
            preserveStateOffset = true,
        )

        // Resume/replay from disk must recover BOTH step 1 (from checkpoint) AND step 2 (from ledger tail)
        val freshStore = LoopLedgerStore(runDir, fs)
        val replayed = freshStore.replayState(emptyMap())
        assertEquals(2, replayed.totalSteps, "Concurrent step appended after snapshot must NOT be skipped on resume")
        assertEquals(3L, replayed.lastSeq)
    }
}
