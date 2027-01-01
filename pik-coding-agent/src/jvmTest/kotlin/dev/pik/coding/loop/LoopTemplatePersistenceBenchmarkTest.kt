package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.coding.i18n.S
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.AppendWriter
import dev.pik.coding.platform.DirEntry
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.PersistentAppendFiles
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.persistentAppendFiles
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reproducible A/B benchmark harness for Loop Mode last-template persistence & auto-restore.
 * Uses only public APIs present on both baseline (`a1d4f38`) and post-change code so the exact
 * same test class runs cleanly on both sides for interleaved A/B comparison with zero artificial
 * sleeps inside timed loops.
 *
 * - Normal `jvmTest` runs [smokeCheck] (fast 1-pass check).
 * - Full benchmark run:
 *   `./gradlew :pik-coding-agent:jvmTest --tests "dev.pik.coding.loop.LoopTemplatePersistenceBenchmarkTest.runTemplateBenchmarks" -Dpik.loop.template.bench=true -Dpik.bench.label=baseline|after --info`
 */
class LoopTemplatePersistenceBenchmarkTest {

    private class CountingNtfsFileSystem(private val delegate: FileSystem) :
        FileSystem by delegate,
        PositionedFiles,
        PersistentAppendFiles {
        private val posDelegate: PositionedFiles? = delegate.positionedFiles()
        private val appendDelegate: PersistentAppendFiles? = delegate.persistentAppendFiles()

        val readTextCalls = AtomicLong(0L)
        val listDirCalls = AtomicLong(0L)
        val writePrivateCalls = AtomicLong(0L)
        val settingsWriteCalls = AtomicLong(0L)
        val writeAtomicCalls = AtomicLong(0L)

        fun resetCounters() {
            readTextCalls.set(0L)
            listDirCalls.set(0L)
            writePrivateCalls.set(0L)
            settingsWriteCalls.set(0L)
            writeAtomicCalls.set(0L)
        }

        override fun stamp(path: String): FileStamp =
            posDelegate?.stamp(path) ?: FileStamp(delegate.fileSize(path), delegate.lastModifiedMs(path))

        override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
            val pos = posDelegate
            if (pos != null) {
                pos.readChunks(path, offset, buffer, consume)
            } else {
                val all = delegate.readBytes(path)
                var cur = offset.toInt().coerceAtLeast(0)
                while (cur < all.size) {
                    val count = minOf(buffer.size, all.size - cur)
                    all.copyInto(buffer, 0, cur, cur + count)
                    cur += count
                    if (!consume(count)) break
                }
            }
        }

        override fun openAppendWriter(path: String): AppendWriter {
            val app = appendDelegate
            return if (app != null) {
                app.openAppendWriter(path)
            } else {
                object : AppendWriter {
                    override fun append(content: String) = delegate.appendText(path, content)
                    override fun close() {}
                }
            }
        }

        override fun readText(path: String): String {
            readTextCalls.incrementAndGet()
            return delegate.readText(path)
        }

        override fun listDir(path: String): List<DirEntry> {
            listDirCalls.incrementAndGet()
            return delegate.listDir(path)
        }

        override fun writePrivateText(path: String, content: String) {
            writePrivateCalls.incrementAndGet()
            if (path.replace('\\', '/').endsWith("/settings.json", ignoreCase = true)) {
                settingsWriteCalls.incrementAndGet()
            }
            delegate.writePrivateText(path, content)
        }

        override fun writeAtomicText(path: String, content: String) {
            writeAtomicCalls.incrementAndGet()
            delegate.writeAtomicText(path, content)
        }
    }

    private data class WorkResult(
        val workCount: Long,
        val errors: Long,
        val checksum: Long,
        val readTextCalls: Long = 0L,
        val listDirCalls: Long = 0L,
        val settingsWriteCalls: Long = 0L,
    )

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val work: WorkResult,
    )

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    private fun threadAllocBytes(tid: Long): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        return bean.getThreadAllocatedBytes(tid)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private suspend fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: suspend () -> WorkResult,
    ) {
        val tb = ManagementFactory.getThreadMXBean()
        if (tb.isThreadCpuTimeSupported && !tb.isThreadCpuTimeEnabled) runCatching { tb.isThreadCpuTimeEnabled = true }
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
            val r = block()
            val t1 = System.nanoTime()
            @Suppress("DEPRECATION")
            val tid1 = Thread.currentThread().id
            val sameThread = tid0 == tid1
            val cpu1 = if (sameThread && tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val alloc1 = if (sameThread) threadAllocBytes(tid1) else -1L
            val gc1 = gcCount()
            bh = bh * 31L + r.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (sameThread && cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (sameThread && alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                work = r,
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
                "LOOP_TPL_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|cpuMs=%.3f|allocMB=%.3f|gc=%d|reads=%d|listDir=%d|settingsWrites=%d|work=%d|errors=%d|bh=%d",
                name,
                label,
                runs,
                walls[mid],
                walls.first(),
                walls.last(),
                medCpu,
                medAlloc,
                totalGcs,
                last.readTextCalls,
                last.listDirCalls,
                last.settingsWriteCalls,
                last.workCount,
                totalErrors,
                bh,
            ),
        )
        assertEquals(0L, totalErrors, "Benchmark $name reported errors")
    }

    private fun seedWorkspace(rootDir: String, rawFs: FileSystem): Triple<String, String, String> {
        val cwd = rawFs.resolve(rootDir, "repo")
        val agentDir = rawFs.resolve(rootDir, "agent")
        val sessionDir = rawFs.resolve(rootDir, "sessions")
        rawFs.mkdirs(cwd)
        rawFs.mkdirs(agentDir)
        rawFs.mkdirs(sessionDir)

        rawFs.writeText(
            rawFs.resolve(agentDir, "settings.json"),
            """{"defaultProvider":"openai","defaultModel":"gpt-6.2-sol","theme":"dark","tuiMode":"fullscreen","showInspector":true,"expandTools":false,"loopDebugSessionParams":false}""",
        )

        for (i in 0 until 40) {
            val id = "role-${i.toString().padStart(2, '0')}"
            LoopRoleStore.saveRole(
                spec = RoleSpec(
                    id = id,
                    description = "Benchmark specialist role #$i for realistic workspace card discovery",
                    systemPrompt = "You are specialist role #$i. Inspect carefully and produce concise structured handoffs.",
                    toolNames = listOf("read", "grep", "find", "ls"),
                    readOnly = i % 2 == 0,
                ),
                toProject = false,
                cwd = cwd,
                agentDir = agentDir,
                projectTrusted = true,
                fs = rawFs,
            )
        }

        for (i in 0 until 20) {
            val id = "tpl-${i.toString().padStart(2, '0')}"
            val plan = LoopTestFixtures.selfLoop("Benchmark goal for $id", roleId = "role-01").copy(
                id = id,
                name = "Benchmark Template $id",
            )
            LoopRoleStore.savePlanJson(
                plan = plan,
                toProject = false,
                cwd = cwd,
                agentDir = agentDir,
                projectTrusted = true,
                fs = rawFs,
            )
        }
        return Triple(cwd, agentDir, sessionDir)
    }

    @Test
    fun smokeCheck(): Unit = runBlocking(Dispatchers.Default) {
        executeSuite(label = "smoke", warmup = 0, runs = 1, settingsLoads = 20, studioOpens = 2, startRuns = 2)
    }

    @Test
    fun runTemplateBenchmarks(): Unit = runBlocking(Dispatchers.Default) {
        val enabled = System.getProperty("pik.loop.template.bench")?.equals("true", ignoreCase = true) == true ||
            System.getenv("PIK_LOOP_TEMPLATE_BENCH")?.equals("true", ignoreCase = true) == true
        if (!enabled) return@runBlocking
        val label = System.getProperty("pik.bench.label") ?: System.getenv("PIK_BENCH_LABEL") ?: "run"
        executeSuite(label = label, warmup = 1, runs = 5, settingsLoads = 500, studioOpens = 20, startRuns = 20)
    }

    private suspend fun executeSuite(
        label: String,
        warmup: Int,
        runs: Int,
        settingsLoads: Int,
        studioOpens: Int,
        startRuns: Int,
    ) = coroutineScope {
        val tempRoot = Files.createTempDirectory("pik-tpl-bench-").toAbsolutePath().toString()
        val rawFs = defaultFileSystem()
        val fs = CountingNtfsFileSystem(rawFs)
        try {
            val (cwd, agentDir, sessionDir) = seedWorkspace(tempRoot, rawFs)

            // 1. SettingsManager.load on real NTFS (500 loads/run, 0 sleeps)
            bench("settings_load_ntfs", label, warmup = warmup, runs = runs) {
                fs.resetCounters()
                var chk = 0L
                var errs = 0L
                repeat(settingsLoads) {
                    val sm = SettingsManager.load(cwd = cwd, agentDir = agentDir, fs = fs, includeProjectSettings = false)
                    if (sm.loadWarnings.isNotEmpty() || sm.getDefaultModel() != "gpt-6.2-sol") errs++
                    chk = chk * 31L + (sm.getDefaultModel()?.length ?: 0)
                }
                WorkResult(
                    workCount = settingsLoads.toLong(),
                    errors = errs,
                    checksum = chk,
                    readTextCalls = fs.readTextCalls.get(),
                    listDirCalls = fs.listDirCalls.get(),
                    settingsWriteCalls = fs.settingsWriteCalls.get(),
                )
            }

            // Shared InteractiveMode session on real NTFS for E2E benchmarks 2..5
            val faux = FauxProvider { model, _, _ ->
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"bench ok"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 20, output = 10, totalTokens = 30),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = cwd,
                    agentDir = agentDir,
                    model = BuiltInModels.all.first(),
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    sessionManager = SessionManager.create(cwd, sessionDir = sessionDir, fs = fs),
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
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    discoverCliModelsOnStart = false,
                ),
            )
            val uiJob = launch(Dispatchers.Default) { interactive.run() }
            try {
                delay(80)

                suspend fun openAndCloseStudioFast(cmd: String, expectedMarker: String): Long {
                    // Single-chunk sendInput avoids per-char async slash-autocomplete race while timing
                    // the real InteractiveMode slash-command dispatch, disk I/O, and LoopStudioModal render.
                    terminal.sendInput(cmd)
                    terminal.sendInput("\r")
                    var len = 0L
                    withTimeout(5_000L) {
                        while (true) {
                            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                            val screen = terminal.plainScreenText()
                            if ("Loop Studio" in screen && expectedMarker in screen) {
                                len = screen.length.toLong()
                                break
                            }
                            yield()
                        }
                    }
                    terminal.sendInput("\u001B")
                    withTimeout(5_000L) {
                        while (true) {
                            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                            if ("Loop Studio" !in terminal.plainScreenText()) break
                            yield()
                        }
                    }
                    return len
                }

                // 2. E2E Loop Studio open with explicit template spec (`/loop studio tpl-05`) on 40 roles + 20 templates
                bench("e2e_studio_open_explicit_spec_40roles", label, warmup = warmup, runs = runs) {
                    fs.resetCounters()
                    var chk = 0L
                    var errs = 0L
                    repeat(studioOpens) {
                        val l = openAndCloseStudioFast("/loop studio tpl-05", "tpl-05")
                        if (l <= 0L) errs++
                        chk = chk * 31L + l
                    }
                    WorkResult(
                        workCount = studioOpens.toLong(),
                        errors = errs,
                        checksum = chk,
                        readTextCalls = fs.readTextCalls.get(),
                        listDirCalls = fs.listDirCalls.get(),
                        settingsWriteCalls = fs.settingsWriteCalls.get(),
                    )
                }

                // 3. E2E Loop Studio default open (`/loop studio `) after tpl-05 was used (Baseline loads ring; After auto-restores tpl-05)
                bench("e2e_studio_open_default_40roles", label, warmup = warmup, runs = runs) {
                    fs.resetCounters()
                    var chk = 0L
                    var errs = 0L
                    val validMarker = S.studioValidationPassed(0, 0, 0).substringBefore(" ·").trim()
                    repeat(studioOpens) {
                        val l = openAndCloseStudioFast("/loop studio ", validMarker)
                        if (l <= 0L) errs++
                        chk = chk * 31L + l
                    }
                    WorkResult(
                        workCount = studioOpens.toLong(),
                        errors = errs,
                        checksum = chk,
                        readTextCalls = fs.readTextCalls.get(),
                        listDirCalls = fs.listDirCalls.get(),
                        settingsWriteCalls = fs.settingsWriteCalls.get(),
                    )
                }

                // 4. E2E LoopTuiController.startFromSpec repeating same template (`tpl-00`)
                bench("e2e_start_from_spec_same_tpl", label, warmup = warmup, runs = runs) {
                    fs.resetCounters()
                    var chk = 0L
                    var errs = 0L
                    repeat(startRuns) { idx ->
                        val ok = interactive.loopController.startFromSpec("tpl-00", "Bench same #$idx")
                        if (!ok) {
                            errs++
                        } else {
                            withTimeout(5_000L) {
                                while (
                                    interactive.loopController.isLoopRunningOrPaused() ||
                                    interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED
                                ) {
                                    yield()
                                }
                            }
                            chk = chk * 31L + (interactive.loopController.currentSnapshot()?.totalSteps ?: 0)
                            interactive.loopController.handleSlashCommand("clear")
                        }
                    }
                    WorkResult(
                        workCount = startRuns.toLong(),
                        errors = errs,
                        checksum = chk,
                        readTextCalls = fs.readTextCalls.get(),
                        listDirCalls = fs.listDirCalls.get(),
                        settingsWriteCalls = fs.settingsWriteCalls.get(),
                    )
                }

                // 5. E2E LoopTuiController.startFromSpec alternating templates every run (`tpl-00` <-> `tpl-01`)
                bench("e2e_start_from_spec_switching_tpl", label, warmup = warmup, runs = runs) {
                    fs.resetCounters()
                    var chk = 0L
                    var errs = 0L
                    repeat(startRuns) { idx ->
                        val spec = if (idx % 2 == 0) "tpl-00" else "tpl-01"
                        val ok = interactive.loopController.startFromSpec(spec, "Bench switch #$idx")
                        if (!ok) {
                            errs++
                        } else {
                            withTimeout(5_000L) {
                                while (
                                    interactive.loopController.isLoopRunningOrPaused() ||
                                    interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED
                                ) {
                                    yield()
                                }
                            }
                            chk = chk * 31L + (interactive.loopController.currentSnapshot()?.totalSteps ?: 0)
                            interactive.loopController.handleSlashCommand("clear")
                        }
                    }
                    WorkResult(
                        workCount = startRuns.toLong(),
                        errors = errs,
                        checksum = chk,
                        readTextCalls = fs.readTextCalls.get(),
                        listDirCalls = fs.listDirCalls.get(),
                        settingsWriteCalls = fs.settingsWriteCalls.get(),
                    )
                }
            } finally {
                interactive.requestExit(0)
                uiJob.cancel()
                session.close()
            }
        } finally {
            runCatching { File(tempRoot).deleteRecursively() }
        }
    }
}
