package dev.pik.coding

import com.sun.management.ThreadMXBean
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.coding.cli.PIK_VERSION
import dev.pik.coding.cli.formatCliHelp
import dev.pik.coding.cli.runCli
import dev.pik.coding.cli.runCliFastOrNull
import dev.pik.coding.i18n.EnStrings
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.i18n.ZhStrings
import dev.pik.coding.i18n.resolveAutoLocale
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.uiRenderVersion
import dev.pik.coding.platform.AppendWriter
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Child-process entrypoint for real cold-JVM CLI startup benchmarks (Axis 1).
 * Invoked in a brand-new JVM process per run so classloading, kotlinx.serialization init,
 * and OS file I/O are measured honestly without warmup contamination.
 */
object ColdCliBenchMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            System.err.println("Usage: ColdCliBenchMain <expectedSubstring> <cliArgs...>")
            kotlin.system.exitProcess(2)
        }
        val expectedSubstr = args[0]
        val cliArgs = args.drop(1)

        val origOut = System.out
        val origErr = System.err
        val outBuf = ByteArrayOutputStream(8192)
        val errBuf = ByteArrayOutputStream(2048)
        System.setOut(PrintStream(outBuf, true, StandardCharsets.UTF_8.name()))
        System.setErr(PrintStream(errBuf, true, StandardCharsets.UTF_8.name()))

        val clBean = ManagementFactory.getClassLoadingMXBean()
        val clsBefore = clBean.loadedClassCount
        val t0 = System.nanoTime()
        val exitCode = runCliFastOrNull(cliArgs) ?: runBlocking { runCli(cliArgs) }
        val elapsedNs = System.nanoTime() - t0
        val clsAfter = clBean.loadedClassCount

        System.setOut(origOut)
        System.setErr(origErr)

        val stdoutText = outBuf.toString(StandardCharsets.UTF_8.name())
        val stderrText = errBuf.toString(StandardCharsets.UTF_8.name())
        val ok = exitCode == 0 && (expectedSubstr.isEmpty() || expectedSubstr in stdoutText)
        val elapsedMs = elapsedNs / 1_000_000.0
        val loadedDelta = (clsAfter - clsBefore).coerceAtLeast(0)
        println(
            String.format(
                Locale.US,
                "COLD_RESULT|elapsedMs=%.3f|loadedClasses=%d|exitCode=%d|outBytes=%d|errBytes=%d|ok=%s",
                elapsedMs,
                loadedDelta,
                exitCode,
                stdoutText.toByteArray(StandardCharsets.UTF_8).size,
                stderrText.toByteArray(StandardCharsets.UTF_8).size,
                ok,
            ),
        )
    }
}

/**
 * Reproducible A/B benchmark harness covering:
 * - Axis 1: Cold-JVM CLI startup (`--version`, `--help`, `--lang zh --help`, `--agent-dir ... --help`, subcommand `--lang`)
 * - Axis 2: Real NTFS `/settings` rapid burst toggling (main-thread commit latency, sync vs coalesced writes, durability)
 * - Axis 4: Hot-path microbenchmarks + ThreadMXBean allocation bytes (`S.confirm + uiRenderVersion`, `getLanguage`, `resolveAutoLocale`, `cliHelp`, `descriptionFor`)
 * - Defect 1: Concurrent torn-read race probe across writer & reader threads
 *
 * Normal `jvmTest` runs [smokeCheck].
 * Full benchmark run:
 *   `./gradlew :pik-coding-agent:jvmTest --tests "dev.pik.coding.I18nOptimizationBenchmarkTest.runI18nBenchmarks" -Dpik.i18n.bench=true -Dpik.bench.label=baseline|after --info`
 */
class I18nOptimizationBenchmarkTest {

    private class CountingNtfsFileSystem(private val delegate: FileSystem) :
        FileSystem by delegate,
        PositionedFiles,
        PersistentAppendFiles {
        private val posDelegate: PositionedFiles? = delegate.positionedFiles()
        private val appendDelegate: PersistentAppendFiles? = delegate.persistentAppendFiles()

        val readTextCalls = AtomicLong(0L)
        val settingsReadCalls = AtomicLong(0L)
        val settingsWriteCalls = AtomicLong(0L)
        val totalWriteCalls = AtomicLong(0L)

        fun resetCounters() {
            readTextCalls.set(0L)
            settingsReadCalls.set(0L)
            settingsWriteCalls.set(0L)
            totalWriteCalls.set(0L)
        }

        private fun isSettings(path: String): Boolean =
            path.replace('\\', '/').endsWith("/settings.json", ignoreCase = true)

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
            if (isSettings(path)) settingsReadCalls.incrementAndGet()
            return delegate.readText(path)
        }

        override fun writePrivateText(path: String, content: String) {
            totalWriteCalls.incrementAndGet()
            if (isSettings(path)) settingsWriteCalls.incrementAndGet()
            delegate.writePrivateText(path, content)
        }

        override fun writeAtomicText(path: String, content: String) {
            totalWriteCalls.incrementAndGet()
            if (isSettings(path)) settingsWriteCalls.incrementAndGet()
            delegate.writeAtomicText(path, content)
        }
    }

    private data class MicroResult(
        val work: Long,
        val errors: Long,
        val checksum: Long,
    )

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 0)
    }

    private fun threadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) {
            runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        }
        return bean.getCurrentThreadAllocatedBytes()
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    private fun runMicroBench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> MicroResult,
    ) {
        repeat(warmup) { block() }
        val nsPerOpSamples = ArrayList<Double>(runs)
        val allocPerOpSamples = ArrayList<Double>(runs)
        var lastWork = 0L
        var totalErrors = 0L
        var bh = 0L
        repeat(runs) {
            val a0 = threadAllocatedBytes()
            val t0 = System.nanoTime()
            val res = block()
            val dt = System.nanoTime() - t0
            val a1 = threadAllocatedBytes()
            lastWork = res.work
            totalErrors += res.errors
            bh = bh xor res.checksum
            nsPerOpSamples += dt.toDouble() / res.work.coerceAtLeast(1L).toDouble()
            if (a0 >= 0L && a1 >= 0L) {
                allocPerOpSamples += (a1 - a0).coerceAtLeast(0L).toDouble() / res.work.coerceAtLeast(1L).toDouble()
            }
        }
        val medNs = median(nsPerOpSamples)
        val minNs = nsPerOpSamples.min()
        val maxNs = nsPerOpSamples.max()
        val medAlloc = if (allocPerOpSamples.isNotEmpty()) median(allocPerOpSamples) else -1.0
        println(
            String.format(
                Locale.US,
                "I18N_MICRO|name=%s|label=%s|runs=%d|medianNs=%.2f|rangeNs=%.2f..%.2f|allocBPerOp=%.2f|work=%d|errors=%d|bh=%d",
                name,
                label,
                runs,
                medNs,
                minNs,
                maxNs,
                medAlloc,
                lastWork,
                totalErrors,
                bh,
            ),
        )
        assertEquals(0L, totalErrors, "Microbenchmark $name had errors")
    }

    private data class ColdProcessSample(
        val elapsedMs: Double,
        val loadedClasses: Int,
        val exitCode: Int,
        val outBytes: Int,
        val ok: Boolean,
    )

    private fun runColdCliProcess(
        expectedSubstr: String,
        cliArgs: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ): ColdProcessSample {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val javaBin = File(javaHome, if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        val cmd = buildList {
            add(javaBin)
            add("-cp")
            add(classpath)
            add("dev.pik.coding.ColdCliBenchMain")
            add(expectedSubstr)
            addAll(cliArgs)
        }
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        // Clear PIK_LANG from Gradle test runner env unless explicitly set by scenario
        pb.environment().remove("PIK_LANG")
        for ((k, v) in extraEnv) {
            pb.environment()[k] = v
        }
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val code = proc.waitFor()
        val line = output.lineSequence().lastOrNull { it.startsWith("COLD_RESULT|") }
            ?: error("ColdCliBenchMain failed (exit=$code):\n$output")
        val map = line.removePrefix("COLD_RESULT|").split('|').associate {
            val idx = it.indexOf('=')
            it.substring(0, idx) to it.substring(idx + 1)
        }
        return ColdProcessSample(
            elapsedMs = map["elapsedMs"]!!.toDouble(),
            loadedClasses = map["loadedClasses"]!!.toInt(),
            exitCode = map["exitCode"]!!.toInt(),
            outBytes = map["outBytes"]!!.toInt(),
            ok = map["ok"]!!.toBoolean(),
        )
    }

    private fun runColdCliBench(
        name: String,
        label: String,
        runs: Int,
        expectedSubstr: String,
        cliArgs: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        requireZeroErrors: Boolean = true,
    ) {
        val msSamples = ArrayList<Double>(runs)
        val clsSamples = ArrayList<Double>(runs)
        var errors = 0
        var lastOutBytes = 0
        repeat(runs) {
            val s = runColdCliProcess(expectedSubstr, cliArgs, extraEnv)
            msSamples += s.elapsedMs
            clsSamples += s.loadedClasses.toDouble()
            lastOutBytes = s.outBytes
            if (!s.ok) errors++
        }
        println(
            String.format(
                Locale.US,
                "I18N_COLD_CLI|name=%s|label=%s|runs=%d|medianMs=%.2f|rangeMs=%.2f..%.2f|medianClasses=%.0f|outBytes=%d|errors=%d",
                name,
                label,
                runs,
                median(msSamples),
                msSamples.min(),
                msSamples.max(),
                median(clsSamples),
                lastOutBytes,
                errors,
            ),
        )
        if (requireZeroErrors) {
            assertEquals(0, errors, "Cold CLI benchmark $name had $errors failures")
        }
    }

    private fun runNtfsSettingsToggleBench(label: String, runs: Int) = runBlocking {
        val rootDir = Files.createTempDirectory("pik-i18n-ntfs-bench-").toFile()
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val prevTheme = InteractiveTheme.current
        try {
            val repoDir = File(rootDir, "repo").apply { mkdirs() }
            val agentDir = File(rootDir, "agent").apply { mkdirs() }
            val sessionsDir = File(rootDir, "sessions").apply { mkdirs() }
            val settingsFile = File(agentDir, "settings.json")
            settingsFile.writeText("""{"language":"en","theme":"dark","customKeep":true}""", StandardCharsets.UTF_8)

            val fs = CountingNtfsFileSystem(defaultFileSystem())
            val faux = FauxProvider { model, _, _ ->
                AssistantMessage(
                    content = listOf(TextContent("ok")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
            val sm = SettingsManager.load(
                cwd = repoDir.absolutePath,
                agentDir = agentDir.absolutePath,
                fs = fs,
                includeProjectSettings = false,
            )
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = repoDir.absolutePath,
                    agentDir = agentDir.absolutePath,
                    model = BuiltInModels.all.first(),
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    sessionManager = SessionManager.create(repoDir.absolutePath, sessionDir = sessionsDir.absolutePath, fs = fs),
                    settingsManager = sm,
                    fs = fs,
                    processExecutor = noopProc,
                    enableMcp = false,
                    trustProjectConfig = true,
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                ),
            )
            val terminal = VirtualTerminal(columns = 120, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    discoverCliModelsOnStart = false,
                    language = "en",
                    systemLocaleProvider = { "en-US" },
                ),
            )
            val uiJob = launch(Dispatchers.Default) { mode.run() }
            try {
                delay(80)
                // Open /settings and navigate to Language (index 2: theme -> tuiMode -> language)
                mode.tui.withRenderLock {
                    mode.editor.setText("/settings")
                }
                terminal.sendInput("\r")
                withTimeout(5_000L) {
                    while (true) {
                        mode.tui.withRenderLock { mode.tui.renderNow(force = true) }
                        if ("Language" in terminal.plainScreenText() || "语言" in terminal.plainScreenText()) break
                        delay(15)
                    }
                }
                terminal.sendInput("\u001B[B") // tuiMode
                terminal.sendInput("\u001B[B") // language
                delay(30)

                val burstUsSamples = ArrayList<Double>(runs)
                val syncWriteSamples = ArrayList<Long>(runs)
                var errors = 0
                val togglesPerBurst = 5

                // Warmup 1 toggle burst
                repeat(3) { terminal.sendInput("\u001B[C") }
                delay(80)

                repeat(runs) {
                    // Reset baseline setting to "en" before burst
                    mode.tui.withRenderLock {
                        // Ensure current item is language; cycle 5 times synchronously via terminal input
                        fs.resetCounters()
                    }
                    val t0 = System.nanoTime()
                    // 5 rapid Right-arrow presses on Language inside /settings (direct synchronous dispatch in VirtualTerminal)
                    repeat(togglesPerBurst) {
                        terminal.sendInput("\u001B[C")
                    }
                    val elapsedUs = (System.nanoTime() - t0) / 1_000.0
                    val syncWrites = fs.settingsWriteCalls.get()
                    burstUsSamples += elapsedUs / togglesPerBurst.toDouble()
                    syncWriteSamples += syncWrites
                    // Wait for any background coalesced persistence to settle before next run
                    delay(80)
                }

                val expectedFinalLang = sm.getLanguage()
                // Exit cleanly to force any pending flush
                mode.requestExit(0)
                uiJob.join()
                session.close()

                // Verify durable file on real NTFS matches final in-memory state and preserves unknown keys
                val rawOnDisk = settingsFile.readText(StandardCharsets.UTF_8)
                val reloaded = SettingsManager.load(
                    cwd = repoDir.absolutePath,
                    agentDir = agentDir.absolutePath,
                    fs = defaultFileSystem(),
                    includeProjectSettings = false,
                )
                if (reloaded.getLanguage() != expectedFinalLang) errors++
                if ("\"customKeep\":true" !in rawOnDisk) errors++

                println(
                    String.format(
                        Locale.US,
                        "I18N_NTFS_TOGGLE|name=settings_lang_toggle_burst5|label=%s|runs=%d|medianUsPerToggle=%.2f|rangeUs=%.2f..%.2f|medianSyncWritesPerBurst=%d|totalBurstWrites=%d|finalLang=%s|errors=%d",
                        label,
                        runs,
                        median(burstUsSamples),
                        burstUsSamples.min(),
                        burstUsSamples.max(),
                        syncWriteSamples.sorted()[syncWriteSamples.size / 2],
                        fs.settingsWriteCalls.get(),
                        reloaded.getLanguage(),
                        errors,
                    ),
                )
                assertEquals(0, errors, "NTFS durability check failed: expected=$expectedFinalLang actual=${reloaded.getLanguage()} raw=$rawOnDisk")
            } finally {
                if (uiJob.isActive) {
                    mode.requestExit(0)
                    uiJob.join()
                }
                session.close()
            }
        } finally {
            PikI18n.restoreState(prevLocale, prevSetting)
            InteractiveTheme.applyTheme(prevTheme)
            rootDir.deleteRecursively()
        }
    }

    private fun runTornReadProbe(label: String, readerIters: Int): Int {
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val stop = AtomicBoolean(false)
        val tornCount = AtomicInteger(0)
        val ready = CountDownLatch(5)
        val start = CountDownLatch(1)
        try {
            PikI18n.setLocale(PikLocale.EN)
            val writer = Thread({
                ready.countDown()
                start.await()
                var flip = false
                while (!stop.get()) {
                    flip = !flip
                    PikI18n.setLocale(if (flip) PikLocale.ZH else PikLocale.EN)
                }
            }, "i18n-torn-writer")
            val readers = (1..4).map { idx ->
                Thread({
                    ready.countDown()
                    start.await()
                    var localTorn = 0
                    repeat(readerIters) {
                        val snap = PikI18n.state
                        val expectedStrings = if (snap.locale == PikLocale.ZH) ZhStrings else EnStrings
                        if (snap.locale.tag != snap.setting || snap.strings !== expectedStrings) localTorn++
                    }
                    if (localTorn > 0) tornCount.addAndGet(localTorn)
                }, "i18n-torn-reader-$idx")
            }
            writer.start()
            readers.forEach { it.start() }
            ready.await()
            start.countDown()
            readers.forEach { it.join() }
            stop.set(true)
            writer.join()
            println("I18N_CONCURRENCY|name=atomic_snapshot_torn_read_probe|label=$label|readers=4|itersPerReader=$readerIters|tornReads=${tornCount.get()}")
            return tornCount.get()
        } finally {
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    private fun executeSuite(label: String, full: Boolean) {
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val prevTheme = InteractiveTheme.current
        val tempAgentDir = Files.createTempDirectory("pik-i18n-cold-agent-").toFile()
        val tempEnAgentDir = Files.createTempDirectory("pik-i18n-cold-agent-en-").toFile()
        try {
            File(tempAgentDir, "settings.json").writeText(
                """{"language":"zh","theme":"dark","customKeep":true}""",
                StandardCharsets.UTF_8,
            )
            File(tempEnAgentDir, "settings.json").writeText(
                """{"language":"en","theme":"dark","customKeep":true}""",
                StandardCharsets.UTF_8,
            )

            val coldRuns = if (full) 7 else 1
            val microWarmup = if (full) 3 else 1
            val microRuns = if (full) 7 else 1
            val ntfsRuns = if (full) 7 else 1

            // 1. Axis 1: Cold JVM CLI startup benchmarks
            runColdCliBench(
                name = "cli_version",
                label = label,
                runs = coldRuns,
                expectedSubstr = "pik $PIK_VERSION",
                cliArgs = listOf("--version"),
            )
            runColdCliBench(
                name = "cli_help_from_agent_dir_zh",
                label = label,
                runs = coldRuns,
                expectedSubstr = "界面语言",
                cliArgs = listOf("--agent-dir", tempAgentDir.absolutePath, "--help"),
            )
            runColdCliBench(
                name = "cli_help_settings_zh_beats_pik_lang_en",
                label = label,
                runs = coldRuns,
                expectedSubstr = "界面语言",
                cliArgs = listOf("--agent-dir", tempAgentDir.absolutePath, "--help"),
                extraEnv = mapOf("PIK_LANG" to "en"),
            )
            runColdCliBench(
                name = "cli_help_explicit_lang_en",
                label = label,
                runs = coldRuns,
                expectedSubstr = "--lang <auto|en|zh>",
                cliArgs = listOf("--agent-dir", tempAgentDir.absolutePath, "--lang", "en", "--help"),
            )
            runColdCliBench(
                name = "cli_subcmd_auth_lang_zh_overrides_en_settings",
                label = label,
                runs = coldRuns,
                expectedSubstr = "管理服务商认证",
                cliArgs = listOf("--agent-dir", tempEnAgentDir.absolutePath, "auth", "--lang", "zh", "help"),
                requireZeroErrors = label != "baseline",
            )

            // 2. Axis 2: Real NTFS /settings burst toggling
            runNtfsSettingsToggleBench(label = label, runs = ntfsRuns)

            // 3. Axis 4: Hot-path microbenchmarks + allocation profiling
            PikI18n.setLocale(PikLocale.ZH)
            val smMem = SettingsManager.inMemory()
            smMem.setLanguage("zh")
            val hotOps = if (full) 500_000 else 5_000
            val autoOps = if (full) 100_000 else 2_000
            val helpOps = if (full) 20_000 else 200

            runMicroBench("hot_strings_confirm_plus_ver", label, microWarmup, microRuns) {
                var chk = 0L
                var i = 0
                while (i < hotOps) {
                    val v = uiRenderVersion()
                    val s = PikI18n.strings.confirm
                    chk += v + s.length
                    i++
                }
                MicroResult(hotOps.toLong(), 0L, chk)
            }
            runMicroBench("hot_settings_get_language", label, microWarmup, microRuns) {
                var chk = 0L
                var i = 0
                while (i < hotOps) {
                    val l = smMem.getLanguage()
                    chk += l.length
                    i++
                }
                MicroResult(hotOps.toLong(), 0L, chk)
            }
            runMicroBench("hot_resolve_auto_locale_default", label, microWarmup, microRuns) {
                var chk = 0L
                var i = 0
                while (i < autoOps) {
                    val loc = resolveAutoLocale()
                    chk += loc.ordinal
                    i++
                }
                MicroResult(autoOps.toLong(), 0L, chk)
            }
            runMicroBench("hot_cli_help", label, microWarmup, microRuns) {
                var chk = 0L
                var i = 0
                while (i < helpOps) {
                    val h = formatCliHelp()
                    chk += h.length
                    i++
                }
                MicroResult(helpOps.toLong(), 0L, chk)
            }
            runMicroBench("hot_theme_description_for", label, microWarmup, microRuns) {
                var chk = 0L
                var i = 0
                while (i < autoOps) {
                    val d = PikThemePalettes.descriptionFor("gris-nocturne")
                    chk += d.length
                    i++
                }
                MicroResult(autoOps.toLong(), 0L, chk)
            }

            // Pure UI-thread CoalescedSettingsPersister commit latency (no ANSI render) on real NTFS path
            val persistDir = Files.createTempDirectory("pik-i18n-persist-micro-").toFile()
            try {
                File(persistDir, "settings.json").writeText("""{"language":"en","customKeep":true}""", StandardCharsets.UTF_8)
                val ntfsFs = CountingNtfsFileSystem(defaultFileSystem())
                val smNtfs = SettingsManager.load(persistDir.absolutePath, persistDir.absolutePath, ntfsFs, includeProjectSettings = false)
                runBlocking {
                    val persister = dev.pik.coding.resources.CoalescedSettingsPersister(
                        settingsManager = smNtfs,
                        scope = this,
                        debounceMs = 20L,
                        syncMode = false,
                    )
                    val commitOps = if (full) 5_000 else 50
                    runMicroBench("hot_ntfs_set_lang_plus_schedule_save", label, microWarmup, microRuns) {
                        var chk = 0L
                        var i = 0
                        while (i < commitOps) {
                            smNtfs.setLanguage(if ((i and 1) == 0) "zh" else "en")
                            persister.scheduleSave()
                            chk += smNtfs.getLanguage().length
                            i++
                        }
                        MicroResult(commitOps.toLong(), 0L, chk)
                    }
                    persister.flushAndClose()
                }
            } finally {
                persistDir.deleteRecursively()
            }

            // 4. Defect 1: Concurrent atomic snapshot torn-read probe
            val torn = runTornReadProbe(label, readerIters = if (full) 200_000 else 10_000)
            assertEquals(0, torn, "Atomic PikI18n.state snapshot must produce 0 torn reads")
        } finally {
            PikI18n.restoreState(prevLocale, prevSetting)
            InteractiveTheme.applyTheme(prevTheme)
            tempAgentDir.deleteRecursively()
            tempEnAgentDir.deleteRecursively()
        }
    }

    @Test
    fun smokeCheck() {
        executeSuite(label = "smoke", full = false)
    }

    @Test
    fun runI18nBenchmarks() {
        val enabled = System.getProperty("pik.i18n.bench")?.equals("true", ignoreCase = true) == true ||
            System.getenv("PIK_I18N_BENCH")?.equals("true", ignoreCase = true) == true
        if (!enabled) return
        val label = System.getProperty("pik.bench.label") ?: System.getenv("PIK_BENCH_LABEL") ?: "manual"
        executeSuite(label = label, full = true)
    }
}
