package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.stream.AssistantMessageEventStream
import dev.pi.ai.util.contentText
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.platform.defaultFileSystem
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.atomic.AtomicInteger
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
        streamFn: dev.pi.agent.StreamFn,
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
                            """<pi_loop_result>{"verdict":"$verdict","summary":"$trackId step $n","blackboardWrites":{"bb_$trackId":"v$n"},"mailChannel":"ch_$lane","mailMessage":"msg-$n"}</pi_loop_result>""",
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
                            """<pi_loop_result>{"verdict":"CONTINUE","summary":"audited $trackId #$n","blackboardWrites":{"audit_$trackId":"a$n"}}</pi_loop_result>""",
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
        val checkpoint = PiAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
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
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"CONTINUE","summary":"slow"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val host = createHost("/repo", "/agent", "/sessions", fs, { m, c, o -> slowFaux.stream(m, c, o) })
        val plan = LoopPresets.selfLoop("Rapid abort stress", maxIterations = 10)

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
        val floodStream: dev.pi.agent.StreamFn = { model, _, _ ->
            val step = stepCounter.incrementAndGet()
            val verdict = if (step >= totalSteps) "DONE" else "CONTINUE"
            val finalPayload = """<pi_loop_result>{"verdict":"$verdict","summary":"flood step $step"}</pi_loop_result>"""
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
        val plan = LoopPresets.selfLoop("Event flood stress", maxIterations = totalSteps + 2)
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
                        val parsed = runCatching { PiAiJson.parseToJsonElement(line).jsonObject }.getOrNull()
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
        val plan = LoopPresets.selfLoop("Crash convergence stress", maxIterations = targetSteps + 5)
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
                        content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"iter $iter ok"}</pi_loop_result>""")),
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
                val checkpoint = PiAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
                assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
                assertEquals(targetSteps, replayed.completedNodePaths.size)
                assertEquals((1..targetSteps).toList(), executedIterations, "Every iteration 1..$targetSteps must succeed exactly once")
            }
        }
    }

    @Test
    fun realDiskMultiTrackConcurrentLedgerAndCheckpointStress(): Unit = runBlocking(Dispatchers.Default) {
        val fs = defaultFileSystem()
        val tempRoot = Files.createTempDirectory("pi-loop-disk-stress-").toAbsolutePath().toString()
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
                    content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"disk $trackId #$n"}</pi_loop_result>""")),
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
                    if (runCatching { PiAiJson.decodeFromString(LoopLedgerEntry.serializer(), line) }.isFailure) {
                        parseErrors++
                    }
                }
                true
            }
            assertEquals(0, parseErrors, "Zero corrupt lines on real NTFS concurrent ledger append")
            assertTrue(rawLineCount >= 4 * stepsPerTrack * 2)

            val replayed = store.replayState()
            val checkpoint = PiAiJson.decodeFromString(LoopReducedState.serializer(), fs.readText(store.checkpointFilePath).trim())
            assertEquals(4 * stepsPerTrack, replayed.totalSteps)
            assertEquals(replayed.totalSteps, checkpoint.totalSteps)
            assertEquals(replayed.completedNodePaths, checkpoint.completedNodePaths)
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }
    }
}
