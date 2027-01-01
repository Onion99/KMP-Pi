package dev.pik.coding.loop

import dev.pik.agent.AgentEvent
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.platform.AppendWriter
import dev.pik.coding.platform.DirEntry
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PersistentAppendFiles
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.persistentAppendFiles
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.runtime.AgentSessionEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reproducible baseline benchmark suite covering all 4 Loop Mode performance axes
 * following `benchmark-checklist` (warmup + >=5 measured runs, median + min..max range,
 * verified work counts, zero errors, and explicit hardware/limiter context).
 *
 * - Normal `jvmTest` runs [benchmarkHarnessSmokeCheck] (fast 1-pass verification).
 * - Run full 5-iteration baseline report via:
 *   `./gradlew :pik-coding-agent:jvmTest --tests "dev.pik.coding.loop.LoopBenchmarkTest.runFullBaselineBenchmarks" -Dpik.loop.bench=true --info`
 */
class LoopBenchmarkTest {

    private data class BenchStats(
        val name: String,
        val unit: String,
        val samples: List<Double>,
        val workSummary: String,
        val errors: Int = 0,
    ) {
        val median: Double
            get() {
                val sorted = samples.sorted()
                val mid = sorted.size / 2
                return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
            }
        val min: Double get() = samples.minOrNull() ?: 0.0
        val max: Double get() = samples.maxOrNull() ?: 0.0

        fun formatLine(): String = String.format(
            Locale.US,
            "%-44s | median=%9.2f %-8s (range %8.2f .. %8.2f, n=%d, err=%d) | %s",
            name,
            median,
            unit,
            min,
            max,
            samples.size,
            errors,
            workSummary,
        )
    }

    /**
     * Delegating [FileSystem] that also forwards [PositionedFiles] and [PersistentAppendFiles] while
     * counting EVERY `readBytes` / `readChunks` / `appendText` / `AppendWriter.append` / `writeAtomicText`
     * call and total bytes read so Axis 1 I/O is measured directly with zero blind spots.
     */
    private class CountingFileSystem(private val delegate: FileSystem) :
        FileSystem by delegate,
        PositionedFiles,
        PersistentAppendFiles {
        private val posDelegate: PositionedFiles? = delegate.positionedFiles()
        private val appendDelegate: PersistentAppendFiles? = delegate.persistentAppendFiles()

        val readBytesCalls = AtomicLong(0L)
        val readBytesTotal = AtomicLong(0L)
        val appendTextCalls = AtomicLong(0L)
        val writeAtomicCalls = AtomicLong(0L)
        val forEachLineCalls = AtomicLong(0L)

        fun resetCounters() {
            readBytesCalls.set(0L)
            readBytesTotal.set(0L)
            appendTextCalls.set(0L)
            writeAtomicCalls.set(0L)
            forEachLineCalls.set(0L)
        }

        override fun stamp(path: String): FileStamp =
            posDelegate?.stamp(path) ?: FileStamp(delegate.fileSize(path), delegate.lastModifiedMs(path))

        override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
            val pos = posDelegate ?: run {
                val all = readBytes(path)
                val start = offset.toInt().coerceAtLeast(0)
                if (start < all.size) {
                    val len = minOf(buffer.size, all.size - start)
                    all.copyInto(buffer, 0, start, start + len)
                    consume(len)
                }
                return
            }
            pos.readChunks(path, offset, buffer) { n ->
                readBytesCalls.incrementAndGet()
                readBytesTotal.addAndGet(n.toLong())
                consume(n)
            }
        }

        override fun openAppendWriter(path: String): AppendWriter {
            val inner = appendDelegate?.openAppendWriter(path)
            return object : AppendWriter {
                override fun append(content: String) {
                    appendTextCalls.incrementAndGet()
                    if (inner != null) inner.append(content) else delegate.appendText(path, content)
                }
                override fun close() {
                    inner?.close()
                }
            }
        }

        override fun readBytes(path: String): ByteArray {
            val b = delegate.readBytes(path)
            readBytesCalls.incrementAndGet()
            readBytesTotal.addAndGet(b.size.toLong())
            return b
        }

        override fun appendText(path: String, content: String) {
            appendTextCalls.incrementAndGet()
            delegate.appendText(path, content)
        }

        override fun writeAtomicText(path: String, content: String) {
            writeAtomicCalls.incrementAndGet()
            delegate.writeAtomicText(path, content)
        }

        override fun forEachLine(path: String, action: (String) -> Boolean) {
            forEachLineCalls.incrementAndGet()
            delegate.forEachLine(path, action)
        }

        override fun listDir(path: String): List<DirEntry> = delegate.listDir(path)
    }

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    @Test
    fun benchmarkHarnessSmokeCheck(): Unit = runBlocking(Dispatchers.Default) {
        val report = executeAllBenchmarks(
            warmupRuns = 0,
            measureRuns = 1,
            ledgerSteps = 60,
            listRunCount = 10,
            listStepsPerRun = 20,
            gitSteps = 2,
            freshSteps = 10,
            skillCount = 20,
            idleWaitMs = 600L,
            wireEvents = 2_000,
        )
        for (s in report) {
            assertEquals(0, s.errors, "Benchmark '${s.name}' had errors: ${s.formatLine()}")
            assertTrue(s.median >= 0.0)
        }
    }

    @Test
    fun runFullBaselineBenchmarks(): Unit = runBlocking(Dispatchers.Default) {
        val enabled = System.getProperty("pik.loop.bench")?.equals("true", ignoreCase = true) == true ||
            System.getenv("PIK_LOOP_BENCH")?.equals("true", ignoreCase = true) == true
        if (!enabled) {
            return@runBlocking
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})"
        val jvm = "${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}"

        val report = executeAllBenchmarks(
            warmupRuns = 1,
            measureRuns = 5,
            ledgerSteps = 300,
            listRunCount = 40,
            listStepsPerRun = 80,
            gitSteps = 6,
            freshSteps = 40,
            skillCount = 50,
            idleWaitMs = 1_600L,
            wireEvents = 20_000,
        )

        val out = buildString {
            appendLine("========================================================================================================================")
            appendLine("LOOP MODE OPTIMIZED BENCHMARK REPORT (AFTER PERF OPTIMIZATION)")
            appendLine("Host: $os | Cores: $cores | JVM: $jvm")
            appendLine("------------------------------------------------------------------------------------------------------------------------")
            for (s in report) {
                appendLine(s.formatLine())
            }
            appendLine("========================================================================================================================")
        }
        println(out)
        for (s in report) {
            assertEquals(0, s.errors, "Benchmark '${s.name}' reported errors")
        }
    }

    private suspend fun executeAllBenchmarks(
        warmupRuns: Int,
        measureRuns: Int,
        ledgerSteps: Int,
        listRunCount: Int,
        listStepsPerRun: Int,
        gitSteps: Int,
        freshSteps: Int,
        skillCount: Int,
        idleWaitMs: Long,
        wireEvents: Int,
    ): List<BenchStats> = listOf(
        benchAxis1aLedgerAppendAndCheckpoint(warmupRuns, measureRuns, ledgerSteps),
        benchAxis1bListRunsColdMeta(warmupRuns, measureRuns, listRunCount, listStepsPerRun),
        benchAxis1bListRunsWarmStamp(warmupRuns, measureRuns, listRunCount, listStepsPerRun),
        benchAxis2GitPerStepSubprocessOverhead(warmupRuns, measureRuns, gitSteps),
        benchAxis3aFreshStepSessionCreationWithSkills(warmupRuns, measureRuns, freshSteps, skillCount),
        benchAxis3bCliProcessPoolRoleThrashing(warmupRuns, measureRuns, rounds = 100),
        benchAxis4aIdlePollingEventStorm(warmupRuns, measureRuns, idleWaitMs),
        benchAxis4bNdjsonWireSerializationAndFlush(warmupRuns, measureRuns, wireEvents),
    )

    private suspend fun benchAxis1aLedgerAppendAndCheckpoint(
        warmupRuns: Int,
        measureRuns: Int,
        steps: Int,
    ): BenchStats {
        val tempRoot = Files.createTempDirectory("pik-bench-axis1a-").toAbsolutePath().toString()
        val rawFs = defaultFileSystem()
        val fs = CountingFileSystem(rawFs)
        val samples = mutableListOf<Double>()
        var lastReadMb = 0.0
        var lastFileKb = 0.0
        var lastReadCalls = 0L
        var lastAtomicCalls = 0L
        var errors = 0

        try {
            val totalRuns = warmupRuns + measureRuns
            for (runIdx in 0 until totalRuns) {
                val runDir = rawFs.resolve(tempRoot, "run-$runIdx")
                fs.resetCounters()
                val store = LoopLedgerStore(runDir, fs)
                val plan = LoopTestFixtures.selfLoop("Axis1a bench", maxIterations = steps)
                val planHash = LoopLedgerStore.computePlanHash(plan)

                val t0 = System.nanoTime()
                store.savePlanEnvelope(PersistedPlanEnvelope("run-$runIdx", planHash, tempRoot, null, 1L, plan))
                store.append { seq, ts -> LoopLedgerEntry.RunStarted(seq, ts, "run-$runIdx", planHash, plan.goal, tempRoot, null) }
                val completed = LinkedHashSet<String>(steps)
                val recent = ArrayDeque<StepExecutionRecord>()
                for (i in 1..steps) {
                    val stepRunId = "sr-$i"
                    val path = "root/main-repeat#$i/work"
                    store.append { seq, ts -> LoopLedgerEntry.StepStarted(seq, ts, stepRunId, "main", path, "work", "worker", i) }
                    val outcome = StepOutcome(
                        verdict = if (i == steps) "DONE" else "CONTINUE",
                        summary = "Completed benchmark step #$i with representative handoff payload of ~200 characters ".repeat(2),
                    )
                    store.append { seq, ts ->
                        LoopLedgerEntry.StepCompleted(
                            seq = seq,
                            timestampMs = ts,
                            stepRunId = stepRunId,
                            trackId = "main",
                            nodePath = path,
                            stepId = "work",
                            roleId = "worker",
                            iteration = i,
                            outcome = outcome,
                            deltaTokens = 120L,
                            blackboardWrites = mapOf("last_step" to "$i"),
                        )
                    }
                    completed += path
                    recent.addLast(StepExecutionRecord(stepRunId, "main", path, "work", "worker", i, outcome.verdict, outcome.summary, false, startedAtMs = i.toLong(), finishedAtMs = i.toLong()))
                    while (recent.size > 50) recent.removeFirst()
                    store.saveCheckpointIfDue(
                        state = LoopReducedState(
                            runId = "run-$runIdx",
                            planHash = planHash,
                            goal = plan.goal,
                            baseCwd = tempRoot,
                            lastSeq = (i * 2 + 1).toLong(),
                            status = if (i == steps) LoopRunStatus.COMPLETED else LoopRunStatus.RUNNING,
                            totalSteps = i,
                            totalTokens = i * 120L,
                            completedNodePaths = completed.toSet(),
                            recentSteps = recent.toList(),
                        ),
                        planId = plan.id,
                        planName = plan.name,
                        force = (i == steps),
                    )
                }
                store.close()
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                val fileSize = rawFs.fileSize(store.ledgerFilePath)
                if (fileSize <= 0L) errors++
                if (store.replayState().totalSteps != steps) errors++
                if (runIdx >= warmupRuns) {
                    samples += elapsedMs
                    lastReadMb = fs.readBytesTotal.get() / (1024.0 * 1024.0)
                    lastFileKb = fileSize / 1024.0
                    lastReadCalls = fs.readBytesCalls.get()
                    lastAtomicCalls = fs.writeAtomicCalls.get()
                }
                runCatching { File(runDir).deleteRecursively() }
            }
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }

        return BenchStats(
            name = "Axis1a: Ledger append+checkpoint ($steps st)",
            unit = "ms",
            samples = samples,
            workSummary = String.format(
                Locale.US,
                "ledger=%.1fKB, readBytes=%d calls (%.2fMB read!), atomic=%d",
                lastFileKb,
                lastReadCalls,
                lastReadMb,
                lastAtomicCalls,
            ),
            errors = errors,
        )
    }

    private suspend fun benchAxis1bListRunsColdMeta(
        warmupRuns: Int,
        measureRuns: Int,
        runCount: Int,
        stepsPerRun: Int,
    ): BenchStats = runAxis1bListRuns(
        warmupRuns = warmupRuns,
        measureRuns = measureRuns,
        runCount = runCount,
        stepsPerRun = stepsPerRun,
        clearCacheEachRun = true,
        label = "Axis1b-cold: listRuns meta (${runCount}x${stepsPerRun}st)",
    )

    private suspend fun benchAxis1bListRunsWarmStamp(
        warmupRuns: Int,
        measureRuns: Int,
        runCount: Int,
        stepsPerRun: Int,
    ): BenchStats = runAxis1bListRuns(
        warmupRuns = warmupRuns,
        measureRuns = measureRuns,
        runCount = runCount,
        stepsPerRun = stepsPerRun,
        clearCacheEachRun = false,
        label = "Axis1b-warm: listRuns stamp (${runCount}x${stepsPerRun}st)",
    )

    private suspend fun runAxis1bListRuns(
        warmupRuns: Int,
        measureRuns: Int,
        runCount: Int,
        stepsPerRun: Int,
        clearCacheEachRun: Boolean,
        label: String,
    ): BenchStats {
        val tempRoot = Files.createTempDirectory("pik-bench-axis1b-").toAbsolutePath().toString()
        val fs = defaultFileSystem()
        val loopsRoot = fs.resolve(tempRoot, "loops")
        fs.mkdirs(loopsRoot)
        val samples = mutableListOf<Double>()
        var totalLedgerMb = 0.0
        var lastListed = 0
        var errors = 0

        try {
            val plan = LoopTestFixtures.selfLoop("Axis1b listRuns bench", maxIterations = stepsPerRun)
            val planHash = LoopLedgerStore.computePlanHash(plan)
            var totalBytes = 0L
            for (r in 1..runCount) {
                val runId = "hist-run-$r"
                val store = LoopLedgerStore(fs.resolve(loopsRoot, runId), fs)
                store.savePlanEnvelope(PersistedPlanEnvelope(runId, planHash, tempRoot, null, r.toLong(), plan))
                val sb = StringBuilder(stepsPerRun * 512)
                var seq = 1L
                sb.appendLine(PikAiJson.encodeToString(LoopLedgerEntry.serializer(), LoopLedgerEntry.RunStarted(seq++, 100L, runId, planHash, plan.goal, tempRoot, null)))
                for (i in 1..stepsPerRun) {
                    val sid = "sr-$i"
                    val path = "root/main-repeat#$i/work"
                    sb.appendLine(PikAiJson.encodeToString(LoopLedgerEntry.serializer(), LoopLedgerEntry.StepStarted(seq++, 100L + i, sid, "main", path, "work", "worker", i)))
                    sb.appendLine(
                        PikAiJson.encodeToString(
                            LoopLedgerEntry.serializer(),
                            LoopLedgerEntry.StepCompleted(
                                seq = seq++,
                                timestampMs = 200L + i,
                                stepRunId = sid,
                                trackId = "main",
                                nodePath = path,
                                stepId = "work",
                                roleId = "worker",
                                iteration = i,
                                outcome = StepOutcome(verdict = if (i == stepsPerRun) "DONE" else "CONTINUE", summary = "Historical step $i summary text payload"),
                                deltaTokens = 100L,
                            ),
                        ),
                    )
                }
                sb.appendLine(PikAiJson.encodeToString(LoopLedgerEntry.serializer(), LoopLedgerEntry.RunStatusChanged(seq, 500L + r, LoopRunStatus.COMPLETED, "Completed")))
                fs.writeText(store.ledgerFilePath, sb.toString())
                val ledgerLen = fs.fileSize(store.ledgerFilePath)
                totalBytes += ledgerLen
                // Real runs write compact meta.json alongside checkpoint on completion
                store.writeMetaSync(
                    LoopRunMeta(
                        runId = runId,
                        planId = plan.id,
                        planName = plan.name,
                        goal = plan.goal,
                        status = LoopRunStatus.COMPLETED,
                        totalSteps = stepsPerRun,
                        updatedAtMs = 500L + r,
                        ledgerByteOffset = ledgerLen,
                    ),
                )
            }
            totalLedgerMb = totalBytes / (1024.0 * 1024.0)

            for (i in 0 until (warmupRuns + measureRuns)) {
                if (clearCacheEachRun) {
                    LoopLedgerStore.clearRunSummaryCache()
                }
                val t0 = System.nanoTime()
                val listed = LoopLedgerStore.listRuns(cwd = tempRoot, fs = fs, loopsRootDir = loopsRoot)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                if (listed.size != runCount || listed.any { it.totalSteps != stepsPerRun }) errors++
                if (i >= warmupRuns) {
                    samples += elapsedMs
                    lastListed = listed.size
                }
            }
        } finally {
            LoopLedgerStore.clearRunSummaryCache()
            runCatching { File(tempRoot).deleteRecursively() }
        }

        return BenchStats(
            name = label,
            unit = "ms",
            samples = samples,
            workSummary = String.format(Locale.US, "runs=%d, totalLedger=%.2fMB on disk", lastListed, totalLedgerMb),
            errors = errors,
        )
    }

    private suspend fun benchAxis2GitPerStepSubprocessOverhead(
        warmupRuns: Int,
        measureRuns: Int,
        steps: Int,
    ): BenchStats {
        val tempRoot = Files.createTempDirectory("pik-bench-axis2-").toAbsolutePath().toString()
        val fs = defaultFileSystem()
        val proc = defaultProcessExecutor()
        val repoDir = fs.resolve(tempRoot, "repo")
        val runDir = fs.resolve(tempRoot, "run")
        fs.mkdirs(repoDir)
        fs.mkdirs(runDir)
        val samples = mutableListOf<Double>()
        var spawnsPerStep = 0
        var errors = 0

        try {
            assertEquals(0, proc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "hello git\n")
            assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
            assertEquals(0, proc.execute("git -c user.name=bench -c user.email=bench@local commit -m \"init\"", repoDir).exitCode)

            val spawnCounter = AtomicInteger(0)
            val countingProc = object : ProcessExecutor {
                override suspend fun execute(
                    command: String,
                    cwd: String,
                    timeoutMs: Long?,
                    onOutputChunk: suspend (String) -> Unit,
                ): ProcessResult {
                    spawnCounter.incrementAndGet()
                    return proc.execute(command, cwd, timeoutMs, onOutputChunk)
                }

                override suspend fun executeDirect(
                    binary: String,
                    args: List<String>,
                    cwd: String,
                    timeoutMs: Long?,
                ): ProcessResult {
                    spawnCounter.incrementAndGet()
                    return proc.executeDirect(binary, args, cwd, timeoutMs)
                }
            }
            val wm = LoopWorkspaceManager("bench-git", repoDir, runDir, fs, countingProc)
            val outcome = StepOutcome(verdict = "CONTINUE", summary = "modified file")

            for (runIdx in 0 until (warmupRuns + measureRuns)) {
                spawnCounter.set(0)
                val t0 = System.nanoTime()
                for (s in 1..steps) {
                    fs.writeText(fs.resolve(repoDir, "README.md"), "hello git step $runIdx-$s\n")
                    val summary = wm.gitShortSummary(repoDir, preferCached = (s > 1))
                    val fp = wm.computeProgressFingerprint(repoDir, isReadOnly = false, outcome = outcome, latestAckedMailSeq = 0L, blackboardVersionSum = s.toLong())
                    if (summary.isNullOrBlank() || fp.length != 64) errors++
                }
                val perStepMs = ((System.nanoTime() - t0) / 1_000_000.0) / steps
                if (runIdx >= warmupRuns) {
                    samples += perStepMs
                    spawnsPerStep = spawnCounter.get() / steps
                }
            }
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }

        return BenchStats(
            name = "Axis2: Git bookkeeping per step (real git)",
            unit = "ms/step",
            samples = samples,
            workSummary = "spawns=$spawnsPerStep/step (direct git --porcelain=v2, 0 shell), steps=$steps",
            errors = errors,
        )
    }

    private suspend fun benchAxis3aFreshStepSessionCreationWithSkills(
        warmupRuns: Int,
        measureRuns: Int,
        steps: Int,
        skillCount: Int,
    ): BenchStats {
        val tempRoot = Files.createTempDirectory("pik-bench-axis3a-").toAbsolutePath().toString()
        val fs = defaultFileSystem()
        val repoDir = fs.resolve(tempRoot, "repo")
        val agentDir = fs.resolve(tempRoot, "agent")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(agentDir)
        fs.mkdirs(sessionsDir)
        val samples = mutableListOf<Double>()
        var loadedSkills = 0
        var errors = 0

        try {
            fs.writeText(fs.resolve(repoDir, "AGENTS.md"), "# Workspace Rules\nFollow strict engineering discipline.\n")
            for (i in 1..skillCount) {
                val skDir = fs.resolve(agentDir, "skills/skill-$i")
                fs.mkdirs(skDir)
                fs.writeText(
                    fs.resolve(skDir, "SKILL.md"),
                    """
                    ---
                    name: bench-skill-$i
                    description: Benchmark skill #$i verifying frontmatter scan cost per Fresh step.
                    ---
                    # Skill $i body
                    Detailed instructions for skill $i.
                    """.trimIndent(),
                )
            }
            for (i in 1..5) {
                fs.writeText(fs.resolve(agentDir, "prompts/tpl-$i.md"), "---\ndescription: Template $i\n---\nPrompt body $i")
            }

            val faux = FauxProvider { model, _, _ ->
                AssistantMessage(
                    content = listOf(TextContent("ok")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
            val host = LoopRuntimeHost.create(
                cwd = repoDir,
                agentDir = agentDir,
                sessionDir = sessionsDir,
                fs = fs,
                processExecutor = noopProc,
                modelRegistry = ModelRegistry(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
                persistSessions = false,
            )
            val role = RoleSpec(id = "worker")
            val step = LoopNode.Step(id = "work", roleId = "worker", sessionPolicy = SessionPolicy.Fresh)
            val mgr = TrackSessionManager("main", host, host.forkCliRegistryForTrack(), sessionsDir)

            try {
                for (runIdx in 0 until (warmupRuns + measureRuns)) {
                    val seenSessionIds = HashSet<String>(steps)
                    val t0 = System.nanoTime()
                    for (i in 1..steps) {
                        val acq = mgr.acquireForStep("bench-fresh", "sr-$i", step, role, repoDir, false, null) { emptyMap() }
                        val sk = acq.session.resources.skills.size
                        if (sk < skillCount || !seenSessionIds.add(acq.session.sessionId)) errors++
                        loadedSkills = sk
                        mgr.releaseAfterStep(acq, step, role, repoDir, false)
                    }
                    val perStepMs = ((System.nanoTime() - t0) / 1_000_000.0) / steps
                    if (runIdx >= warmupRuns) {
                        samples += perStepMs
                    }
                }
            } finally {
                mgr.closeAll()
                host.close()
            }
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }

        return BenchStats(
            name = "Axis3a: Fresh step create ($skillCount skills)",
            unit = "ms/step",
            samples = samples,
            workSummary = "skillsLoaded=$loadedSkills/step, steps=$steps",
            errors = errors,
        )
    }

    private suspend fun benchAxis3bCliProcessPoolRoleThrashing(
        warmupRuns: Int,
        measureRuns: Int,
        rounds: Int,
    ): BenchStats {
        val samples = mutableListOf<Double>()
        var lastSpawns = 0
        var lastEvictions = 0
        var errors = 0

        for (runIdx in 0 until (warmupRuns + measureRuns)) {
            val rootRegistry = CliBackendRegistry(
                processPool = CliProcessPool(enableBackgroundReaper = false),
                discoveryCachePath = null,
            )
            val laneRegistry = rootRegistry.forkForLane(CliBackendsSettings())
            val pool = laneRegistry.processPool
            val spawns = AtomicInteger(0)
            val evictions = AtomicInteger(0)
            val coderKey = ProcessKey("agy-cli", "/repo", "fp-permission-YOLO")
            val reviewerKey = ProcessKey("agy-cli", "/repo", "fp-permission-PLAN")

            val t0 = System.nanoTime()
            try {
                for (r in 1..rounds) {
                    val cOk = pool.withResource(
                        key = coderKey,
                        create = {
                            spawns.incrementAndGet()
                            object : PooledCliResource {
                                override var isAlive: Boolean = true
                                override suspend fun close() {
                                    isAlive = false
                                    evictions.incrementAndGet()
                                }
                            }
                        },
                        block = { _, _ -> "coder-$r" },
                    )
                    val rOk = pool.withResource(
                        key = reviewerKey,
                        create = {
                            spawns.incrementAndGet()
                            object : PooledCliResource {
                                override var isAlive: Boolean = true
                                override suspend fun close() {
                                    isAlive = false
                                    evictions.incrementAndGet()
                                }
                            }
                        },
                        block = { _, _ -> "reviewer-$r" },
                    )
                    if (cOk != "coder-$r" || rOk != "reviewer-$r") errors++
                }
            } finally {
                laneRegistry.closeAll()
                rootRegistry.closeAll()
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            if (runIdx >= warmupRuns) {
                samples += spawns.get().toDouble()
                lastSpawns = spawns.get()
                lastEvictions = evictions.get()
                if (elapsedMs < 0.0) errors++
            }
        }

        return BenchStats(
            name = "Axis3b: Ring CLI pool spawns ($rounds rnds)",
            unit = "spawns",
            samples = samples,
            workSummary = "${rounds * 2} steps -> spawns=$lastSpawns (optimal=2), runtimeEvictions=${(lastEvictions - lastSpawns).coerceAtLeast(0)}",
            errors = errors,
        )
    }

    private suspend fun benchAxis4aIdlePollingEventStorm(
        warmupRuns: Int,
        measureRuns: Int,
        idleWaitMs: Long,
    ): BenchStats {
        val samples = mutableListOf<Double>()
        var lastSnapUpdates = 0
        var lastStatusEvents = 0
        var errors = 0

        for (runIdx in 0 until (warmupRuns + measureRuns)) {
            val fs = InMemoryFileSystem("/repo")
            val faux = FauxProvider { model, _, _ ->
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"done"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
            val host = LoopRuntimeHost.create(
                cwd = "/repo",
                agentDir = "/agent",
                sessionDir = "/sessions",
                fs = fs,
                processExecutor = noopProc,
                modelRegistry = ModelRegistry(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
                persistSessions = false,
            )
            // 4 parallel tracks all waiting on OnMailbox("never_sent") for idleWaitMs
            val plan = LoopPlan(
                id = "idle-storm",
                goal = "Measure idle polling storm",
                roles = (1..4).associate { i -> "r$i" to RoleSpec("r$i", readOnly = true) },
                root = LoopNode.Parallel(
                    id = "par-idle",
                    branches = (1..4).map { i ->
                        ParallelBranch(
                            trackId = "t$i",
                            workspace = WorkspaceBinding.ReadOnlyCwd,
                            node = LoopNode.Repeat(
                                id = "rep-$i",
                                trigger = TriggerPolicy.OnMailbox("ch_$i", runFirstImmediately = false, idleTimeoutMs = idleWaitMs),
                                stopWhen = StopCondition.Never,
                                body = LoopNode.Step("s$i", "r$i"),
                            ),
                        )
                    },
                ),
            )

            val trackStatusCount = AtomicInteger(0)
            val snapUpdateCount = AtomicInteger(0)
            val runScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
            try {
                val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "bench-idle-$runIdx"), scope = runScope)
                val evJob = runScope.launch {
                    handle.eventFlow(replayLifecycle = false).collect { ev ->
                        if (ev is LoopEvent.TrackStatusChanged && ev.status == TrackRunStatus.WAITING) {
                            trackStatusCount.incrementAndGet()
                        }
                    }
                }
                val snapJob = runScope.launch {
                    handle.snapshot.collect { snapUpdateCount.incrementAndGet() }
                }
                val finalSnap = withTimeout(idleWaitMs + 5_000L) { handle.awaitCompletion() }
                evJob.cancel()
                snapJob.cancel()
                if (finalSnap.status != LoopRunStatus.COMPLETED) errors++
            } finally {
                runScope.cancel()
                host.close()
            }
            if (runIdx >= warmupRuns) {
                samples += trackStatusCount.get().toDouble()
                lastStatusEvents = trackStatusCount.get()
                lastSnapUpdates = snapUpdateCount.get()
            }
        }

        return BenchStats(
            name = "Axis4a: Idle WAITING events (4tr/${idleWaitMs}ms)",
            unit = "events",
            samples = samples,
            workSummary = "WAITING TrackStatusChanged=$lastStatusEvents (optimal=4), snapshots=$lastSnapUpdates",
            errors = errors,
        )
    }

    private suspend fun benchAxis4bNdjsonWireSerializationAndFlush(
        warmupRuns: Int,
        measureRuns: Int,
        eventCount: Int,
    ): BenchStats {
        val samples = mutableListOf<Double>()
        var lastBytes = 0L
        var errors = 0
        val dummyMsg = AssistantMessage(
            content = listOf(TextContent("delta token")),
            api = BuiltInModels.all.first().api,
            provider = BuiltInModels.all.first().provider,
            model = BuiltInModels.all.first().id,
            stopReason = StopReason.STOP,
            timestamp = 1L,
        )
        val innerEvent = AgentSessionEvent.Agent(
            AgentEvent.MessageUpdate(
                message = dummyMsg.toAgentMessage(),
                assistantMessageEvent = dev.pik.ai.stream.AssistantMessageEvent.TextDelta(0, "hello ", dummyMsg),
            ),
        )

        val tempFile = Files.createTempFile("pik-bench-ndjson-", ".jsonl").toFile()
        val wirePrefix = buildStepSessionWirePrefix("loop-bench-1234", "track-coder", "step-implement", "coder")
        try {
            for (runIdx in 0 until (warmupRuns + measureRuns)) {
                val t0 = System.nanoTime()
                java.io.BufferedOutputStream(java.io.FileOutputStream(tempFile, false), 32_768).use { sink ->
                    var buffered = 0
                    for (i in 1..eventCount) {
                        val ev = LoopEvent.StepSessionEvent(
                            runId = "loop-bench-1234",
                            trackId = "track-coder",
                            stepId = "step-implement",
                            roleId = "coder",
                            sessionEvent = innerEvent,
                            timestampMs = 1_700_000_000_000L + i,
                        ).also { it.preEscapedPrefix = wirePrefix }
                        val wire = ev.toJsonWireString()
                        val bytes = wire.toByteArray(StandardCharsets.UTF_8)
                        sink.write(bytes)
                        sink.write('\n'.code)
                        buffered += bytes.size + 1
                        if (buffered >= 8_192) {
                            sink.flush()
                            buffered = 0
                        }
                    }
                    sink.flush()
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                val writtenBytes = tempFile.length()
                if (writtenBytes <= 0L) errors++
                if (runIdx == warmupRuns) {
                    val firstLine = tempFile.bufferedReader(StandardCharsets.UTF_8).use { it.readLine() }
                    if (firstLine == null || runCatching { PikAiJson.parseToJsonElement(firstLine) }.isFailure) errors++
                }
                if (runIdx >= warmupRuns) {
                    samples += elapsedMs
                    lastBytes = writtenBytes
                }
            }
        } finally {
            runCatching { tempFile.delete() }
        }

        return BenchStats(
            name = "Axis4b: StepSessionEvent wire ($eventCount ev)",
            unit = "ms",
            samples = samples,
            workSummary = String.format(Locale.US, "bytes=%.2fMB serialized+flushed", lastBytes / (1024.0 * 1024.0)),
            errors = errors,
        )
    }
}
