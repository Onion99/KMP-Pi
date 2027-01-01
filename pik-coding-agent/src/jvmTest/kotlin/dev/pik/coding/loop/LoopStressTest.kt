package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.contentText
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.loop.LoopTuiController
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * High-concurrency, crash-recovery, event-flood, and real-disk NTFS stress tests for Loop Mode.
 * Verifies zero deadlocks, zero data corruption, zero lost lifecycle events, and strict checkpoint/ledger parity.
 */
class LoopStressTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    private fun createHost(
        cwd: String,
        agentDir: String,
        sessionDir: String,
        fs: FileSystem,
        streamFn: dev.pik.agent.StreamFn,
        persistSessions: Boolean = false,
    ): LoopRuntimeHost = LoopRuntimeHost.create(
        cwd = cwd,
        agentDir = agentDir,
        sessionDir = sessionDir,
        fs = fs,
        processExecutor = noopProc,
        modelRegistry = ModelRegistry(),
        streamFn = streamFn,
        defaultModel = BuiltInModels.all.first(),
        trustProjectConfig = true,
        enableMcp = false,
        persistSessions = persistSessions,
    )

    @Test
    fun parallel8TracksHighConcurrencyMailboxAndBlackboardStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val roundsPerProducer = 15
        val producerCounts = ConcurrentHashMap<String, AtomicInteger>()
        val auditorCounts = ConcurrentHashMap<String, AtomicInteger>()

        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val roleId = Regex("""<loop_step[^>]*role="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            if (roleId.startsWith("writer")) {
                val n = producerCounts.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
                val lane = trackId.substringAfterLast("-")
                val verdict = if (n >= roundsPerProducer) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"$verdict","summary":"$trackId step $n","blackboardWrites":{"bb_$trackId":"v$n"},"mailChannel":"ch_$lane","mailMessage":"msg-$n"}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 20, output = 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = n.toLong(),
                )
            } else {
                val n = auditorCounts.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"CONTINUE","summary":"audited $trackId #$n","blackboardWrites":{"audit_$trackId":"a$n"}}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 15, output = 5, totalTokens = 20),
                    stopReason = StopReason.STOP,
                    timestamp = n.toLong(),
                )
            }
        }

        val roles = buildMap {
            for (i in 1..4) {
                put("writer-$i", RoleSpec("writer-$i"))
                put("auditor-$i", RoleSpec("auditor-$i", readOnly = true))
            }
        }
        val branches = buildList {
            for (i in 1..4) {
                add(
                    ParallelBranch(
                        trackId = "w-$i",
                        label = "Writer $i",
                        workspace = WorkspaceBinding.CustomCwd("lane-$i", readOnly = false),
                        node = LoopNode.Repeat(
                            id = "rep-w-$i",
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-w-$i"),
                            guardrails = LoopGuardrails(maxIterations = roundsPerProducer + 2, noProgressLimit = 0),
                            emitOnExitSlot = "done_w_$i",
                            emitOnExitValue = "true",
                            closeMailboxesOnExit = listOf("ch_$i"),
                            body = LoopNode.Step("step-w-$i", "writer-$i", publishToMailbox = "ch_$i"),
                        ),
                    ),
                )
                add(
                    ParallelBranch(
                        trackId = "a-$i",
                        label = "Auditor $i",
                        workspace = WorkspaceBinding.FollowTrack("w-$i", readOnly = true),
                        node = LoopNode.Repeat(
                            id = "rep-a-$i",
                            trigger = TriggerPolicy.OnMailbox(channel = "ch_$i", runFirstImmediately = false),
                            stopWhen = StopCondition.Never,
                            guardrails = LoopGuardrails(maxIterations = roundsPerProducer + 5, noProgressLimit = 0),
                            body = LoopNode.Step("step-a-$i", "auditor-$i", consumeMailbox = "ch_$i"),
                        ),
                    ),
                )
            }
        }
        val plan = LoopPlan(
            id = "stress-8-tracks",
            goal = "8-track concurrent mailbox & blackboard stress",
            roles = roles,
            root = LoopNode.Parallel("par-8", branches = branches),
            guardrails = LoopGuardrails(maxIterations = 50, maxTotalSteps = 500, noProgressLimit = 0),
        )

        val host = createHost("/repo", "/agent", "/sessions", fs, { m, c, o -> faux.stream(m, c, o) })
        val snap = withTimeout(30_000L) {
            val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "stress-par-8"), scope = this)
            // Concurrently inject live directives while all 8 tracks are running
            val dirJob = launch {
                repeat(8) { idx ->
                    handle.injectDirective("concurrent note #$idx", trackId = "w-${(idx % 4) + 1}", mode = DirectiveMode.NEXT_STEP_NOTE)
                    delay(5)
                }
            }
            val finalSnap = handle.awaitCompletion()
            dirJob.join()
            finalSnap
        }
        host.close()

        assertEquals(LoopRunStatus.COMPLETED, snap.status)
        for (i in 1..4) {
            assertEquals(roundsPerProducer, producerCounts["w-$i"]?.get(), "Writer w-$i must complete all $roundsPerProducer rounds")
            assertTrue((auditorCounts["a-$i"]?.get() ?: 0) >= 1, "Auditor a-$i must have processed messages")
            assertEquals("true", snap.blackboard["done_w_$i"]?.value)
            assertEquals("v$roundsPerProducer", snap.blackboard["bb_w-$i"]?.value)
            assertEquals(0, snap.mailboxDepths["ch_$i"] ?: 0, "All mailbox messages on ch_$i must be acked")
        }

        // Strict checkpoint vs ledger replay parity check
        val store = LoopLedgerStore.forRun("stress-par-8", "/repo", fs = fs, sessionDir = "/sessions")
        val replayed = store.replayState(plan.initialBlackboard)
        val checkpoint = PikAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
        assertTrue(replayed.inFlightSteps.isEmpty(), "Zero leaked in-flight steps")
        assertEquals(replayed.totalSteps, checkpoint.totalSteps)
        assertEquals(replayed.totalTokens, checkpoint.totalTokens)
        assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
        assertEquals(replayed.blackboard.keys, checkpoint.blackboard.keys)
        assertEquals(replayed.status, checkpoint.status)
    }

    @Test
    fun rapidStartStopAndCancelStressEmitsTerminalRunCompletedEveryTime(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val slowFaux = FauxProvider { model, _, _ ->
            delay(5_000L)
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"slow"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val host = createHost("/repo", "/agent", "/sessions", fs, { m, c, o -> slowFaux.stream(m, c, o) })
        val plan = LoopTestFixtures.selfLoop("Rapid abort stress", maxIterations = 10)

        withTimeout(20_000L) {
            repeat(20) { idx ->
                val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "stress-abort-$idx"), scope = this)
                val collected = mutableListOf<LoopEvent>()
                val collector = launch {
                    handle.eventFlow(replayLifecycle = true).collect { collected += it }
                }
                delay(10)
                handle.stop("Rapid stress stop #$idx")
                val snap = handle.awaitCompletion()
                collector.join()

                assertEquals(LoopRunStatus.STOPPED, snap.status, "Run #$idx must terminate STOPPED")
                assertTrue(
                    collected.any { it is LoopEvent.RunCompleted && it.status == LoopRunStatus.STOPPED },
                    "Run #$idx must deliver RunCompleted via eventFlow()",
                )
            }
        }
        host.close()
    }

    @Test
    fun highFrequencySessionEventFloodPreservesAllLifecycleEventsUnderSlowConsumer(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val totalSteps = 5
        val deltasPerStep = 1_500
        val stepCounter = AtomicInteger(0)

        val producerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val floodStream: dev.pik.agent.StreamFn = { model, _, _ ->
            val step = stepCounter.incrementAndGet()
            val verdict = if (step >= totalSteps) "DONE" else "CONTINUE"
            val finalPayload = """<pik_loop_result>{"verdict":"$verdict","summary":"flood step $step"}</pik_loop_result>"""
            val msg = AssistantMessage(
                content = listOf(TextContent(finalPayload)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 50, output = 50, totalTokens = 100),
                stopReason = StopReason.STOP,
                timestamp = step.toLong(),
            )
            val stream = AssistantMessageEventStream()
            val job = producerScope.launch {
                stream.send(AssistantMessageEvent.Start(msg))
                stream.send(AssistantMessageEvent.TextStart(0, msg))
                repeat(deltasPerStep) {
                    stream.send(AssistantMessageEvent.TextDelta(0, "x", msg))
                }
                stream.send(AssistantMessageEvent.TextEnd(0, finalPayload, msg))
                stream.send(AssistantMessageEvent.Done(StopReason.STOP, msg))
            }
            stream.attachJob(job)
            stream
        }

        val host = createHost("/repo", "/agent", "/sessions", fs, floodStream)
        val plan = LoopTestFixtures.selfLoop("Event flood stress", maxIterations = totalSteps + 2)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "stress-flood-1"), scope = this)

        val emittedTypes = mutableListOf<String>()
        var malformedCount = 0
        var sessionEventCount = 0
        val exitCode = withTimeout(30_000L) {
            streamLoopHandleOutput(
                handle = handle,
                jsonMode = true,
                writeStdout = { raw ->
                    val line = raw.trim()
                    if (line.isNotEmpty()) {
                        val parsed = runCatching { PikAiJson.parseToJsonElement(line).jsonObject }.getOrNull()
                        if (parsed == null) {
                            malformedCount++
                        } else {
                            val t = parsed["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (t == "loop_step_session_event") {
                                sessionEventCount++
                                // Simulate periodic slow I/O backpressure
                                if (sessionEventCount % 250 == 0) delay(5)
                            } else {
                                emittedTypes += t
                            }
                        }
                    }
                },
                writeStderr = {},
            )
        }
        host.close()
        producerScope.cancel()

        assertEquals(0, exitCode)
        assertEquals(0, malformedCount, "Zero malformed NDJSON lines under flood")
        assertTrue(sessionEventCount > 0, "Must have forwarded session events")
        assertEquals(1, emittedTypes.count { it == "loop_run_started" }, "Must not drop loop_run_started: $emittedTypes")
        assertEquals(totalSteps, emittedTypes.count { it == "loop_step_started" }, "Must not drop any loop_step_started: $emittedTypes")
        assertEquals(totalSteps, emittedTypes.count { it == "loop_step_completed" }, "Must not drop any loop_step_completed: $emittedTypes")
        assertEquals("loop_run_completed", emittedTypes.lastOrNull(), "Final lifecycle event must be loop_run_completed: $emittedTypes")
    }

    @Test
    fun repeatedCrashTruncatedTailAndResumeConvergenceStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val targetSteps = 12
        val plan = LoopTestFixtures.selfLoop("Crash convergence stress", maxIterations = targetSteps + 5)
        val runId = "stress-crash-loop"
        val executedIterations = mutableListOf<Int>()

        // Run in 4 crash/resume waves: each wave executes 3 steps cleanly, then simulates a mid-step crash + partial JSON tail
        for (wave in 1..4) {
            val waveCount = AtomicInteger(0)
            val faux = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val iter = Regex("""iteration="(\d+)"""").find(prompt)?.groupValues?.get(1)?.toInt() ?: -1
                val localIdx = waveCount.incrementAndGet()
                if (wave < 4 && localIdx == 4) {
                    // Simulate mid-flight failure terminating this wave
                    AssistantMessage(
                        content = emptyList(),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(input = 10, output = 0, totalTokens = 10),
                        stopReason = StopReason.ERROR,
                        errorMessage = "Simulated crash wave $wave",
                        timestamp = iter.toLong(),
                    )
                } else {
                    synchronized(executedIterations) { executedIterations += iter }
                    val verdict = if (iter >= targetSteps) "DONE" else "CONTINUE"
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"iter $iter ok"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(input = 20, output = 10, totalTokens = 30),
                        stopReason = StopReason.STOP,
                        timestamp = iter.toLong(),
                    )
                }
            }

            val host = createHost("/repo", "/agent", "/sessions", fs, { m, c, o -> faux.stream(m, c, o) })
            val wavePlan = if (wave == 1) {
                val rep = plan.root as LoopNode.Repeat
                val st = rep.body as LoopNode.Step
                plan.copy(
                    root = rep.copy(
                        body = st.copy(onError = StepErrorPolicy.RETRY_THEN_ABORT, maxStepRetries = 0),
                    ),
                )
            } else {
                plan
            }
            val snap = if (wave == 1) {
                LoopOrchestrator.start(host, wavePlan, LoopStartOptions(runId = runId), scope = this).awaitCompletion()
            } else {
                LoopOrchestrator.resume(host, runId, scope = this).awaitCompletion()
            }
            host.close()

            val store = LoopLedgerStore.forRun(runId, "/repo", fs = fs, sessionDir = "/sessions")
            if (wave < 4) {
                assertEquals(LoopRunStatus.FAILED, snap.status)
                // Append a truncated crash line to ledger.jsonl to exercise compaction on next resume
                fs.appendText(store.ledgerFilePath, """{"type":"step_started","seq":9999,"trunc""")
            } else {
                assertEquals(LoopRunStatus.COMPLETED, snap.status)
                val replayed = store.replayState(plan.initialBlackboard)
                val checkpoint = PikAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
                assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
                assertEquals(targetSteps, replayed.completedNodePaths.size)
                assertEquals((1..targetSteps).toList(), executedIterations, "Every iteration 1..$targetSteps must succeed exactly once")
            }
        }
    }

    @Test
    fun realDiskMultiTrackConcurrentLedgerAndCheckpointStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = defaultFileSystem()
        val tempRoot = Files.createTempDirectory("pik-loop-disk-stress-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val agentDir = fs.resolve(tempRoot, "agent")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(agentDir)
        fs.mkdirs(sessionsDir)

        try {
            val stepsPerTrack = 30
            val counters = ConcurrentHashMap<String, AtomicInteger>()
            val faux = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
                val n = counters.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
                val verdict = if (n >= stepsPerTrack) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"disk $trackId #$n"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 15, output = 10, totalTokens = 25),
                    stopReason = StopReason.STOP,
                    timestamp = n.toLong(),
                )
            }

            val branches = (1..4).map { i ->
                ParallelBranch(
                    trackId = "disk-$i",
                    workspace = WorkspaceBinding.ReadOnlyCwd,
                    node = LoopNode.Repeat(
                        id = "rep-$i",
                        stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-$i"),
                        guardrails = LoopGuardrails(maxIterations = stepsPerTrack + 2, noProgressLimit = 0),
                        body = LoopNode.Step("step-$i", "r-$i"),
                    ),
                )
            }
            val plan = LoopPlan(
                id = "disk-stress-4x30",
                goal = "Real disk NTFS concurrent ledger & checkpoint stress",
                roles = (1..4).associate { i -> "r-$i" to RoleSpec("r-$i", readOnly = true) },
                root = LoopNode.Parallel("par-disk", branches = branches),
                guardrails = LoopGuardrails(maxIterations = 40, maxTotalSteps = 200, noProgressLimit = 0),
            )

            val host = createHost(repoDir, agentDir, sessionsDir, fs, { m, c, o -> faux.stream(m, c, o) })
            val snap = withTimeout(60_000L) {
                LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "disk-stress-1"), scope = this).awaitCompletion()
            }
            host.close()

            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            assertEquals(4 * stepsPerTrack, snap.totalSteps)

            val store = LoopLedgerStore.forRun("disk-stress-1", repoDir, fs = fs, sessionDir = sessionsDir)
            var rawLineCount = 0
            var parseErrors = 0
            fs.forEachLine(store.ledgerFilePath) { line ->
                if (line.isNotBlank()) {
                    rawLineCount++
                    if (runCatching { PikAiJson.decodeFromString(LoopLedgerEntry.serializer(), line) }.isFailure) {
                        parseErrors++
                    }
                }
                true
            }
            assertEquals(0, parseErrors, "Zero corrupt lines on real NTFS concurrent ledger append")
            assertTrue(rawLineCount >= 4 * stepsPerTrack * 2)

            val replayed = store.replayState()
            val checkpoint = PikAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
            assertEquals(4 * stepsPerTrack, replayed.totalSteps)
            assertEquals(replayed.totalSteps, checkpoint.totalSteps)
            assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }
    }

    @Test
    fun realDisk1000StepsCheckpointTailAndConcurrentListRunsStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = defaultFileSystem()
        val tempRoot = Files.createTempDirectory("pik-loop-1000-stress-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val agentDir = fs.resolve(tempRoot, "agent")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        val loopsRoot = fs.resolve(sessionsDir, "loops")
        fs.mkdirs(repoDir)
        fs.mkdirs(agentDir)
        fs.mkdirs(sessionsDir)

        try {
            val trackCount = 8
            val stepsPerTrack = 125
            val expectedTotalSteps = trackCount * stepsPerTrack
            val counters = ConcurrentHashMap<String, AtomicInteger>()

            val faux = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
                val n = counters.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
                val verdict = if (n >= stepsPerTrack) "DONE" else "CONTINUE"
                AssistantMessage(
                    content = listOf(
                        TextContent(
                            """<pik_loop_result>{"verdict":"$verdict","summary":"$trackId #$n","blackboardWrites":{"last_$trackId":"$n"}}</pik_loop_result>""",
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = n.toLong(),
                )
            }

            val plan = LoopPlan(
                id = "disk-stress-1000",
                goal = "Real disk 1000-step NTFS checkpoint + concurrent listRuns stress",
                roles = (1..trackCount).associate { i -> "r-$i" to RoleSpec("r-$i", readOnly = true) },
                root = LoopNode.Parallel(
                    id = "par-1000",
                    branches = (1..trackCount).map { i ->
                        ParallelBranch(
                            trackId = "t-$i",
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Repeat(
                                id = "rep-$i",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "step-$i"),
                                guardrails = LoopGuardrails(maxIterations = stepsPerTrack + 5, noProgressLimit = 0),
                                body = LoopNode.Step("step-$i", "r-$i"),
                            ),
                        )
                    },
                ),
                guardrails = LoopGuardrails(maxIterations = stepsPerTrack + 10, maxTotalSteps = expectedTotalSteps + 50, noProgressLimit = 0),
            )

            val host = createHost(repoDir, agentDir, sessionsDir, fs, { m, c, o -> faux.stream(m, c, o) })
            val keepPolling = AtomicBoolean(true)
            val listRunsCalls = AtomicInteger(0)
            val listRunsErrors = AtomicInteger(0)
            val maxObservedSteps = AtomicInteger(0)

            val readerJob = launch(Dispatchers.IO) {
                var iter = 0
                while (keepPolling.get()) {
                    iter++
                    if (iter % 3 == 0) {
                        LoopLedgerStore.clearRunSummaryCache()
                    }
                    val res = runCatching {
                        LoopLedgerStore.listRuns(cwd = repoDir, fs = fs, loopsRootDir = loopsRoot)
                    }
                    listRunsCalls.incrementAndGet()
                    res.fold(
                        onSuccess = { list ->
                            val hit = list.firstOrNull { it.runId == "disk-1000-run" }
                            if (hit != null) {
                                maxObservedSteps.updateAndGet { prev -> maxOf(prev, hit.totalSteps) }
                            }
                        },
                        onFailure = { listRunsErrors.incrementAndGet() },
                    )
                    delay(4)
                }
            }

            val snap = try {
                withTimeout(60_000L) {
                    LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "disk-1000-run"), scope = this).awaitCompletion()
                }
            } finally {
                keepPolling.set(false)
                readerJob.join()
                host.close()
            }

            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            assertEquals(expectedTotalSteps, snap.totalSteps)
            assertEquals(0, listRunsErrors.get(), "Concurrent listRuns() during live NTFS writes must produce 0 errors")
            assertTrue(listRunsCalls.get() >= 5, "Reader must have raced with live writer (calls=${listRunsCalls.get()})")

            // Verify final meta.json & listRuns cold + warm agree with completed state
            LoopLedgerStore.clearRunSummaryCache()
            val coldList = LoopLedgerStore.listRuns(cwd = repoDir, fs = fs, loopsRootDir = loopsRoot)
            val warmList = LoopLedgerStore.listRuns(cwd = repoDir, fs = fs, loopsRootDir = loopsRoot)
            assertEquals(1, coldList.size)
            assertEquals(expectedTotalSteps, coldList.first().totalSteps)
            assertEquals(LoopRunStatus.COMPLETED, coldList.first().status)
            assertEquals(coldList, warmList)

            // Verify checkpoint+tail replay vs byte-0 full replay exact parity including accumulatedActiveMs
            val store = LoopLedgerStore.forRun("disk-1000-run", repoDir, fs = fs, sessionDir = sessionsDir)
            val fromCheckpoint = store.replayState(useCheckpoint = true)
            val fromByteZero = store.replayState(useCheckpoint = false)
            assertEquals(expectedTotalSteps, fromByteZero.totalSteps)
            assertEquals(fromByteZero.totalSteps, fromCheckpoint.totalSteps)
            assertEquals(fromByteZero.totalTokens, fromCheckpoint.totalTokens)
            assertEquals(fromByteZero.completedNodePaths, fromCheckpoint.completedNodePaths)
            assertEquals(fromByteZero.blackboard.keys, fromCheckpoint.blackboard.keys)
            assertEquals(fromByteZero.recentSteps.size, fromCheckpoint.recentSteps.size)
            assertEquals(fromByteZero.accumulatedActiveMs, fromCheckpoint.accumulatedActiveMs)

            // Now simulate a live checkpoint saved mid-run (RUNNING) followed by tail entries + completion WITHOUT another checkpoint
            val tailStore = LoopLedgerStore(fs.resolve(loopsRoot, "tail-active-ms-parity"), fs)
            tailStore.savePlanEnvelope(PersistedPlanEnvelope("tail-active-ms-parity", "h", repoDir, null, 1000L, plan))
            val m = LoopStateMachine()
            fun commit(entry: LoopLedgerEntry) { m.apply(entry) }
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.RunStarted(seq, 1_000L, "tail-active-ms-parity", "h", plan.goal, repoDir, null) })
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.StepStarted(seq, 1_200L, "s1", "t-1", "root/s1", "step-1", "r-1", 1) })
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.StepCompleted(seq, 1_500L, "s1", "t-1", "root/s1", "step-1", "r-1", 1, StepOutcome("CONTINUE", "ok"), deltaTokens = 10L) })
            tailStore.saveCheckpoint(m.toReducedState(), planId = plan.id, planName = plan.name)
            // Tail entries appended AFTER checkpoint without re-saving checkpoint
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.StepStarted(seq, 1_900L, "s2", "t-1", "root/s2", "step-1", "r-1", 2) })
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.StepCompleted(seq, 2_400L, "s2", "t-1", "root/s2", "step-1", "r-1", 2, StepOutcome("DONE", "ok"), deltaTokens = 15L) })
            commit(tailStore.append { seq, _ -> LoopLedgerEntry.RunStatusChanged(seq, 2_600L, LoopRunStatus.COMPLETED, "done") })
            tailStore.close()

            val tailInc = tailStore.replayState(useCheckpoint = true)
            val tailFull = tailStore.replayState(useCheckpoint = false)
            assertEquals(1_600L, tailFull.accumulatedActiveMs)
            assertEquals(tailFull.accumulatedActiveMs, tailInc.accumulatedActiveMs, "Checkpoint+tail activeMs must match byte-0 replay exactly")
            assertEquals(tailFull.totalSteps, tailInc.totalSteps)
            assertEquals(tailFull.totalTokens, tailInc.totalTokens)
            assertEquals(tailFull.status, tailInc.status)
        } finally {
            LoopLedgerStore.clearRunSummaryCache()
            val deleted = File(tempRoot).deleteRecursively()
            assertTrue(deleted, "All AppendWriter / file handles must be closed cleanly so Windows NTFS temp dir deletes completely")
        }
    }

    @Test
    fun highConcurrencyFreshWarmShellReuseAndRaceCancelStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val maxObservedMessagesInFreshStep = AtomicInteger(0)
        val totalFreshExecutions = AtomicInteger(0)

        // Part A: 12 rounds of 6-track FIRST_COMPLETE_CANCEL_OTHERS race with shared Fresh role + live directives
        val raceFaux = FauxProvider { model, ctx, _ ->
            val nonSystemCount = ctx.messages.count { it is UserMessage || it is AssistantMessage }
            maxObservedMessagesInFreshStep.updateAndGet { prev -> maxOf(prev, nonSystemCount) }
            totalFreshExecutions.incrementAndGet()
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            if (trackId != "fast-winner") {
                delay(1_500L)
            }
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"winner=$trackId"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 12, output = 6, totalTokens = 18),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val hostA = createHost("/repo", "/agent", "/sessions", fs, { m, c, o -> raceFaux.stream(m, c, o) })
        val racePlan = LoopPlan(
            id = "fresh-race-stress",
            goal = "Fresh warm shell + FIRST_COMPLETE_CANCEL_OTHERS stress",
            roles = mapOf("shared-worker" to RoleSpec("shared-worker", readOnly = true)),
            root = LoopNode.Repeat(
                id = "outer-race",
                guardrails = LoopGuardrails(maxIterations = 12, noProgressLimit = 0),
                stopWhen = StopCondition.Never,
                body = LoopNode.Parallel(
                    id = "race-6",
                    join = JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS,
                    branches = listOf("fast-winner", "slow-1", "slow-2", "slow-3", "slow-4", "slow-5").map { tid ->
                        ParallelBranch(
                            trackId = tid,
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Step("step-$tid", "shared-worker", sessionPolicy = SessionPolicy.Fresh),
                        )
                    },
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 20, maxTotalSteps = 200, noProgressLimit = 0),
        )

        val raceSnap = withTimeout(30_000L) {
            val handle = LoopOrchestrator.start(hostA, racePlan, LoopStartOptions(runId = "stress-fresh-race"), scope = this)
            val ctrlJob = launch {
                repeat(4) { idx ->
                    delay(15)
                    handle.pause("race pause #$idx")
                    handle.injectDirective("race note #$idx", trackId = "fast-winner", mode = DirectiveMode.NEXT_STEP_NOTE)
                    delay(10)
                    handle.resume()
                }
            }
            val finalSnap = handle.awaitCompletion()
            ctrlJob.join()
            finalSnap
        }
        hostA.close()

        assertEquals(LoopRunStatus.COMPLETED, raceSnap.status)
        assertEquals(12, raceSnap.totalSteps, "Only the 12 fast-winner steps should commit across 12 race rounds")
        assertEquals(1, maxObservedMessagesInFreshStep.get(), "Fresh warm-shell reuse must never bleed prior messages even after mid-flight cancellation")

        // Part B: 4 concurrent tracks x 25 Fresh steps = 100 steps verifying every step gets a clean isolated prompt
        maxObservedMessagesInFreshStep.set(0)
        val perTrack = ConcurrentHashMap<String, AtomicInteger>()
        val cleanFaux = FauxProvider { model, ctx, _ ->
            val nonSystemCount = ctx.messages.count { it is UserMessage || it is AssistantMessage }
            maxObservedMessagesInFreshStep.updateAndGet { prev -> maxOf(prev, nonSystemCount) }
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val n = perTrack.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
            val verdict = if (n >= 25) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"$trackId #$n"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = n.toLong(),
            )
        }
        val hostB = createHost("/repo", "/agent", "/sessions-b", fs, { m, c, o -> cleanFaux.stream(m, c, o) })
        val fresh100Plan = LoopPlan(
            id = "fresh-100-stress",
            goal = "100 concurrent Fresh steps warm-shell isolation",
            roles = mapOf("shared-worker" to RoleSpec("shared-worker", readOnly = true)),
            root = LoopNode.Parallel(
                id = "par-fresh-4",
                branches = (1..4).map { i ->
                    ParallelBranch(
                        trackId = "f-$i",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Repeat(
                            id = "rep-f-$i",
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "s-$i"),
                            guardrails = LoopGuardrails(maxIterations = 30, noProgressLimit = 0),
                            body = LoopNode.Step("s-$i", "shared-worker", sessionPolicy = SessionPolicy.Fresh),
                        ),
                    )
                },
            ),
            guardrails = LoopGuardrails(maxIterations = 40, maxTotalSteps = 150, noProgressLimit = 0),
        )
        val snapB = withTimeout(30_000L) {
            LoopOrchestrator.start(hostB, fresh100Plan, LoopStartOptions(runId = "stress-fresh-100"), scope = this).awaitCompletion()
        }
        hostB.close()

        assertEquals(LoopRunStatus.COMPLETED, snapB.status)
        assertEquals(100, snapB.totalSteps)
        assertEquals(1, maxObservedMessagesInFreshStep.get(), "Every Fresh step must start with strictly 1 message (0 history bleed)")
    }

    @Test
    fun multiSubscriberEventHubBackpressureAndTuiBufferStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = InMemoryFileSystem("/repo")
        val tracks = 4
        val stepsPerTrack = 6
        val deltasPerStep = 1_000
        val expectedSteps = tracks * stepsPerTrack
        val perTrack = ConcurrentHashMap<String, AtomicInteger>()

        val producerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val floodStream: dev.pik.agent.StreamFn = { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            val trackId = Regex("""<loop_step[^>]*track="([^"]+)"""").find(prompt)?.groupValues?.get(1).orEmpty()
            val n = perTrack.computeIfAbsent(trackId) { AtomicInteger(0) }.incrementAndGet()
            val verdict = if (n >= stepsPerTrack) "DONE" else "CONTINUE"
            val payload = """<pik_loop_result>{"verdict":"$verdict","summary":"$trackId #$n"}</pik_loop_result>"""
            val msg = AssistantMessage(
                content = listOf(TextContent(payload)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 15, output = 15, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = n.toLong(),
            )
            val stream = AssistantMessageEventStream()
            val job = producerScope.launch {
                stream.send(AssistantMessageEvent.Start(msg))
                stream.send(AssistantMessageEvent.TextStart(0, msg))
                repeat(deltasPerStep) { d ->
                    stream.send(AssistantMessageEvent.TextDelta(0, if (d % 50 == 0) "tok-$d " else "a", msg))
                }
                stream.send(AssistantMessageEvent.TextEnd(0, payload, msg))
                stream.send(AssistantMessageEvent.Done(StopReason.STOP, msg))
            }
            stream.attachJob(job)
            stream
        }

        val plan = LoopPlan(
            id = "hub-multi-sub-stress",
            goal = "Multi-subscriber EventHub + TUI buffer stress",
            roles = (1..tracks).associate { i -> "r-$i" to RoleSpec("r-$i", readOnly = true) },
            root = LoopNode.Parallel(
                id = "par-hub",
                branches = (1..tracks).map { i ->
                    ParallelBranch(
                        trackId = "tr-$i",
                        workspace = WorkspaceBinding.ReadOnlyCwd,
                        node = LoopNode.Repeat(
                            id = "rep-$i",
                            stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "st-$i"),
                            guardrails = LoopGuardrails(maxIterations = stepsPerTrack + 2, noProgressLimit = 0),
                            body = LoopNode.Step("st-$i", "r-$i"),
                        ),
                    )
                },
            ),
            guardrails = LoopGuardrails(maxIterations = 20, maxTotalSteps = 100, noProgressLimit = 0),
        )

        val host = createHost("/repo", "/agent", "/sessions", fs, floodStream)
        val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "stress-hub-multi"), scope = this)

        // Subscriber 1: lifecycle-only (includeSessionEvents = false)
        val lifecycleOnlyEvents = mutableListOf<LoopEvent>()
        val sub1SessionCount = AtomicInteger(0)
        val sub1CausalOrderOk = AtomicBoolean(true)
        val sub1Job = launch {
            val startedSteps = HashSet<String>()
            handle.eventFlow(replayLifecycle = true, includeSessionEvents = false).collect { ev ->
                if (ev is LoopEvent.StepSessionEvent) {
                    sub1SessionCount.incrementAndGet()
                } else {
                    when (ev) {
                        is LoopEvent.StepStarted -> startedSteps += "${ev.trackId}#${ev.iteration}"
                        is LoopEvent.StepCompleted -> {
                            if ("${ev.trackId}#${ev.iteration}" !in startedSteps) {
                                sub1CausalOrderOk.set(false)
                            }
                        }
                        else -> Unit
                    }
                    lifecycleOnlyEvents += ev
                }
            }
        }

        // Subscriber 2: fast JSON wire verifier
        val sub2Malformed = AtomicInteger(0)
        val sub2SessionCount = AtomicInteger(0)
        val sub2CompletedSteps = AtomicInteger(0)
        val sub2SawRunCompleted = AtomicBoolean(false)
        val sub2Job = launch {
            handle.eventFlow(replayLifecycle = true, includeSessionEvents = true).collect { ev ->
                val wire = ev.toJsonWireString()
                if (runCatching { PikAiJson.parseToJsonElement(wire) }.isFailure) {
                    sub2Malformed.incrementAndGet()
                }
                when (ev) {
                    is LoopEvent.StepSessionEvent -> sub2SessionCount.incrementAndGet()
                    is LoopEvent.StepCompleted -> sub2CompletedSteps.incrementAndGet()
                    is LoopEvent.RunCompleted -> sub2SawRunCompleted.set(true)
                    else -> Unit
                }
            }
        }

        // Subscriber 3: slow consumer under backpressure + mid-run ephemeral subscriber that cancels early
        val sub3CompletedSteps = AtomicInteger(0)
        val sub3SawRunCompleted = AtomicBoolean(false)
        val sub3Job = launch {
            var seen = 0
            handle.eventFlow(replayLifecycle = true, includeSessionEvents = true).collect { ev ->
                seen++
                if (ev is LoopEvent.StepSessionEvent && seen % 200 == 0) delay(4)
                if (ev is LoopEvent.StepCompleted) sub3CompletedSteps.incrementAndGet()
                if (ev is LoopEvent.RunCompleted) sub3SawRunCompleted.set(true)
            }
        }
        val ephemeralJob = launch {
            var count = 0
            handle.eventFlow(replayLifecycle = false, includeSessionEvents = true).collect {
                count++
                if (count >= 50) cancel()
            }
        }

        val finalSnap = withTimeout(30_000L) {
            val snap = handle.awaitCompletion()
            sub1Job.join()
            sub2Job.join()
            sub3Job.join()
            ephemeralJob.join()
            snap
        }
        host.close()
        producerScope.cancel()

        assertEquals(LoopRunStatus.COMPLETED, finalSnap.status)
        assertEquals(expectedSteps, finalSnap.totalSteps)
        assertEquals(0, sub1SessionCount.get(), "Lifecycle-only subscriber must never receive StepSessionEvent")
        assertTrue(sub1CausalOrderOk.get(), "Every StepCompleted must arrive strictly after its StepStarted")
        assertTrue(lifecycleOnlyEvents.firstOrNull() is LoopEvent.RunStarted)
        assertEquals(expectedSteps, lifecycleOnlyEvents.count { it is LoopEvent.StepStarted })
        assertEquals(expectedSteps, lifecycleOnlyEvents.count { it is LoopEvent.StepCompleted })
        assertTrue(lifecycleOnlyEvents.lastOrNull() is LoopEvent.RunCompleted)
        assertEquals(0, sub2Malformed.get(), "Zero malformed JSON wire lines across 24,000 concurrent events")
        assertTrue(sub2SessionCount.get() > 0)
        assertEquals(expectedSteps, sub2CompletedSteps.get())
        assertTrue(sub2SawRunCompleted.get())
        assertEquals(expectedSteps, sub3CompletedSteps.get(), "Slow consumer must preserve 100% of lifecycle StepCompleted events")
        assertTrue(sub3SawRunCompleted.get(), "Slow consumer must preserve RunCompleted")

        // Verify TUI TrackViewBuffer bounds memory strictly under heavy step + delta flood (30 steps x 400 deltas)
        val tuiScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val tuiSteps = 30
        val tuiStepCounter = AtomicInteger(0)
        val tuiFloodStream: dev.pik.agent.StreamFn = { model, _, _ ->
            val cur = tuiStepCounter.incrementAndGet()
            val verdict = if (cur >= tuiSteps) "DONE" else "CONTINUE"
            val payload = """<pik_loop_result>{"verdict":"$verdict","summary":"tui flood #$cur"}</pik_loop_result>"""
            val msg = AssistantMessage(
                content = listOf(TextContent(payload)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 10, totalTokens = 20),
                stopReason = StopReason.STOP,
                timestamp = cur.toLong(),
            )
            val stream = AssistantMessageEventStream()
            val job = tuiScope.launch {
                stream.send(AssistantMessageEvent.Start(msg))
                stream.send(AssistantMessageEvent.TextStart(0, msg))
                val chunk = "0123456789abcdefghij" // 20 chars x 500 = 10,000 chars > 8,000 cap
                repeat(500) { stream.send(AssistantMessageEvent.TextDelta(0, chunk, msg)) }
                stream.send(AssistantMessageEvent.TextEnd(0, payload, msg))
                stream.send(AssistantMessageEvent.Done(StopReason.STOP, msg))
            }
            stream.attachJob(job)
            stream
        }
        val tuiSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = tuiFloodStream,
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions-tui", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal = VirtualTerminal(columns = 120, rows = 32)
        val interactive = InteractiveMode(
            session = tuiSession,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                showInspector = true,
            ),
        )
        val uiJob = launch(Dispatchers.Default) { interactive.run() }
        try {
            delay(30)
            assertTrue(
                interactive.loopController.startPlan(
                    LoopTestFixtures.selfLoop("TUI buffer stress 30 steps", maxIterations = 35),
                ),
            )
            withTimeout(30_000L) {
                while (interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                    delay(20)
                }
            }
            delay(50)
            assertEquals(tuiSteps, interactive.loopController.currentSnapshot()?.totalSteps)
            val view = interactive.loopController.trackViewSnapshot("main")
            assertTrue(view != null, "Expected bounded TrackViewSnapshot for main")
            assertEquals(LoopTuiController.MAX_EXPANDED_STEPS, view.expandedSteps.size)
            assertEquals(24, view.foldedSteps.size, "Folded steps must evict oldest and stay capped at 24 across 30 steps")
            assertTrue(view.liveText.length <= 8_000, "Live text buffer must stay bounded <= 8000 chars")
            assertTrue(
                view.expandedSteps.all { it.textTail.length <= 1_200 },
                "Expanded step textTail must stay bounded <= 1200 chars",
            )
        } finally {
            interactive.requestExit(0)
            uiJob.join()
            tuiSession.close()
            tuiScope.cancel()
        }
    }

    @Test
    fun multiRoleCliProcessPoolConcurrentLruStress(): Unit = runBlocking(Dispatchers.Default) {
        // Part A: 2-role high-concurrency ping-pong across 8 coroutines -> exact 2 spawns, 0 runtime evictions
        run {
            val rootRegistry = CliBackendRegistry(
                processPool = CliProcessPool(maxEntries = 4, enableBackgroundReaper = false),
                discoveryCachePath = null,
            )
            val laneRegistry = rootRegistry.forkForLane(CliBackendsSettings())
            val pool = laneRegistry.processPool
            val spawns = AtomicInteger(0)
            val closes = AtomicInteger(0)
            val live = AtomicInteger(0)
            val keys = listOf(
                ProcessKey("agy-cli", "/repo", "fp-role-coder"),
                ProcessKey("agy-cli", "/repo", "fp-role-reviewer"),
            )
            try {
                withTimeout(15_000L) {
                    (0 until 8).map { worker ->
                        async(Dispatchers.Default) {
                            repeat(50) { i ->
                                val key = keys[(worker + i) % 2]
                                val res = pool.withResource(
                                    key = key,
                                    create = {
                                        spawns.incrementAndGet()
                                        live.incrementAndGet()
                                        object : PooledCliResource {
                                            private val closed = AtomicBoolean(false)
                                            override var isAlive: Boolean = true
                                            override suspend fun close() {
                                                if (closed.compareAndSet(false, true)) {
                                                    isAlive = false
                                                    live.decrementAndGet()
                                                    closes.incrementAndGet()
                                                }
                                            }
                                        }
                                    },
                                    block = { r, _ ->
                                        assertTrue(r.isAlive)
                                        "ok-$worker-$i"
                                    },
                                )
                                assertEquals("ok-$worker-$i", res)
                            }
                        }
                    }.awaitAll()
                }
                assertEquals(2, spawns.get(), "400 concurrent 2-role calls must reuse strictly 2 pooled CLI processes")
                assertEquals(0, closes.get(), "Zero runtime evictions allowed while distinct roles <= maxEntries")
            } finally {
                laneRegistry.closeAll()
                rootRegistry.closeAll()
            }
            assertEquals(0, live.get(), "closeAll() must close every spawned resource cleanly")
            assertEquals(spawns.get(), closes.get())
        }

        // Part B: 6 distinct roles competing for maxEntries = 4 under 8 concurrent coroutines -> bounded LRU, 0 leaks
        run {
            val rootRegistry = CliBackendRegistry(
                processPool = CliProcessPool(maxEntries = 4, enableBackgroundReaper = false),
                discoveryCachePath = null,
            )
            val laneRegistry = rootRegistry.forkForLane(CliBackendsSettings())
            val pool = laneRegistry.processPool
            val spawns = AtomicInteger(0)
            val closes = AtomicInteger(0)
            val live = AtomicInteger(0)
            val completedOps = AtomicLong(0L)
            val keys = (0 until 6).map { ProcessKey("agy-cli", "/repo", "fp-lru-role-$it") }
            try {
                withTimeout(15_000L) {
                    (0 until 8).map { worker ->
                        async(Dispatchers.Default) {
                            repeat(60) { i ->
                                val key = keys[(worker + i) % keys.size]
                                pool.withResource(
                                    key = key,
                                    create = {
                                        spawns.incrementAndGet()
                                        live.incrementAndGet()
                                        object : PooledCliResource {
                                            private val closed = AtomicBoolean(false)
                                            override var isAlive: Boolean = true
                                            override suspend fun close() {
                                                if (closed.compareAndSet(false, true)) {
                                                    isAlive = false
                                                    live.decrementAndGet()
                                                    closes.incrementAndGet()
                                                }
                                            }
                                        }
                                    },
                                    block = { r, _ ->
                                        assertTrue(r.isAlive)
                                        completedOps.incrementAndGet()
                                    },
                                )
                            }
                        }
                    }.awaitAll()
                }
                assertEquals(480L, completedOps.get())
                assertTrue(live.get() <= 4, "Pooled live processes must remain bounded by maxEntries=4 (live=${live.get()})")
            } finally {
                laneRegistry.closeAll()
                rootRegistry.closeAll()
            }
            assertEquals(0, live.get(), "Zero leaked CLI processes after closeAll()")
            assertEquals(spawns.get(), closes.get(), "Every spawned CLI process must be closed exactly once")
        }
    }

    /**
     * Stress test 10: High-concurrency real-disk NTFS persistence & resolution of `loopLastTemplate`.
     * 8 concurrent coroutines x 50 rounds (400 ops) concurrently update `loopLastTemplate` via
     * `SettingsManager.saveGlobal()`, reload `SettingsManager.load()`, and resolve/canonicalize templates
     * on real NTFS disk. Asserts zero errors, zero JSON corruption warnings, and exact final consistency.
     */
    @Test
    fun concurrentLastLoopTemplatePersistenceAndResolutionNtfsStress(): Unit = runBlocking(Dispatchers.Default) {
        val tempRoot = Files.createTempDirectory("pik-loop-tpl-stress-").toAbsolutePath().toString()
        val fs = defaultFileSystem()
        val cwd = fs.resolve(tempRoot, "repo")
        val agentDir = fs.resolve(tempRoot, "agent")
        fs.mkdirs(cwd)
        fs.mkdirs(agentDir)
        try {
            val templates = (0 until 8).map { idx ->
                val id = "stress-tpl-$idx"
                val plan = LoopTestFixtures.selfLoop("Stress goal $idx").copy(id = id, name = "Stress Template $idx")
                LoopRoleStore.savePlanJson(plan, toProject = false, cwd = cwd, agentDir = agentDir, projectTrusted = true, fs = fs)
                id
            }
            val sharedSettings = SettingsManager.load(cwd = cwd, agentDir = agentDir, fs = fs, includeProjectSettings = false)
            val completedOps = AtomicLong(0L)
            val skippedRedundantWrites = AtomicLong(0L)
            val errors = AtomicInteger(0)

            withTimeout(30_000L) {
                (0 until 8).map { worker ->
                    async(Dispatchers.Default) {
                        repeat(50) { round ->
                            try {
                                val targetSpec = templates[(worker + round) % templates.size]
                                val loaded = LoopPlanLoader.resolve(
                                    spec = targetSpec,
                                    goal = "",
                                    cwd = cwd,
                                    agentDir = agentDir,
                                    projectTrusted = true,
                                    fs = fs,
                                    preloadedRoles = emptyMap(),
                                )
                                val canonical = LoopPlanLoader.canonicalTemplateSpec(
                                    spec = targetSpec,
                                    loaded = loaded,
                                    cwd = cwd,
                                    agentDir = agentDir,
                                    fs = fs,
                                )
                                assertEquals(targetSpec, canonical)
                                if (sharedSettings.setLoopLastTemplate(canonical)) {
                                    sharedSettings.saveGlobal()
                                } else {
                                    skippedRedundantWrites.incrementAndGet()
                                }
                                val reloaded = SettingsManager.load(cwd = cwd, agentDir = agentDir, fs = fs, includeProjectSettings = false)
                                assertTrue(
                                    reloaded.loadWarnings.isEmpty(),
                                    "Concurrent settings.json read must never see torn JSON: ${reloaded.loadWarnings}",
                                )
                                val seen = reloaded.getLoopLastTemplate()
                                assertTrue(seen == null || seen in templates, "Unexpected loopLastTemplate value: $seen")
                                completedOps.incrementAndGet()
                            } catch (t: Throwable) {
                                errors.incrementAndGet()
                                throw t
                            }
                        }
                    }
                }.awaitAll()
            }

            assertEquals(0, errors.get(), "Zero errors expected under concurrent NTFS settings persistence stress")
            assertEquals(400L, completedOps.get(), "All 400 concurrent operations must complete")

            // Final deterministic write + reload check
            sharedSettings.setLoopLastTemplate("stress-tpl-7")
            sharedSettings.saveGlobal()
            val finalReloaded = SettingsManager.load(cwd = cwd, agentDir = agentDir, fs = fs, includeProjectSettings = false)
            assertTrue(finalReloaded.loadWarnings.isEmpty())
            assertEquals("stress-tpl-7", finalReloaded.getLoopLastTemplate())
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }
    }
}
