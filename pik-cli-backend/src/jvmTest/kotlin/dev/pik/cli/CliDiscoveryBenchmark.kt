package dev.pik.cli

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AcpCliDriver
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.StdioLineProcess
import dev.pik.cli.process.clearJvmResolveCaches
import dev.pik.cli.process.cliAuthMetadataFingerprint
import dev.pik.cli.process.cliFileFingerprint
import dev.pik.cli.process.resolveCliExecutable
import dev.pik.cli.session.CliBackendRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Vetted JVM benchmark harness for dynamic CLI model discovery (Axes 1b, 2, 3, 4a).
 */
object CliDiscoveryBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private data class WorkMetrics(
        val ops: Long,
        val auxCount: Long,
        val errors: Long,
        val checksum: Long,
    )

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val ops: Long,
        val auxCount: Long,
        val errors: Long,
        val checksum: Long,
    )

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        auxLabel: String = "aux",
        block: () -> WorkMetrics,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        repeat(warmup) {
            blackhole = blackhole xor block().checksum
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val m = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()

            blackhole = blackhole xor m.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                ops = m.ops,
                auxCount = m.auxCount,
                errors = m.errors,
                checksum = m.checksum,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val medWall = walls[mid]
        val ops = samples.last().ops
        val opsPerSec = if (medWall > 0.0) ops / (medWall / 1_000.0) else 0.0
        val totalErrors = samples.sumOf { it.errors }
        val totalGc = samples.sumOf { it.gcCount }

        println(
            String.format(
                Locale.US,
                "DISC_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|opsPerSec=%.1f|%s=%d|cpuMs=%.3f|allocMB=%.2f|gc=%d|errors=%d|chk=%d",
                name,
                label,
                runs,
                ops,
                medWall,
                walls.first(),
                walls.last(),
                opsPerSec,
                auxLabel,
                samples.last().auxCount,
                cpus[mid],
                allocs[mid],
                totalGc,
                totalErrors,
                samples.last().checksum,
            ),
        )
    }

    private class SlowCloseFakeProcess(
        private val closeDelayMs: Long,
        private val onStdinLine: suspend SlowCloseFakeProcess.(String) -> Unit,
    ) : StdioLineProcess {
        private val stdout = Channel<String>(Channel.UNLIMITED)
        private val aliveFlag = AtomicBoolean(true)
        override val exitCode: CompletableDeferred<Int> = CompletableDeferred()
        override val isAlive: Boolean get() = aliveFlag.get()

        fun emitStdout(line: String) {
            stdout.trySend(line)
        }

        override suspend fun readLine(): String? = stdout.receiveCatching().getOrNull()

        override suspend fun writeLine(line: String) {
            onStdinLine(line)
        }

        override fun closeStdin() {}
        override fun stderrTail(): String = ""

        override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
            if (aliveFlag.compareAndSet(true, false)) {
                if (closeDelayMs > 0L) delay(closeDelayMs)
                stdout.close()
                exitCode.complete(0)
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2
        println(
            "DISC_BENCH_ENV|label=$label|cores=${Runtime.getRuntime().availableProcessors()}|runs=$runs|warmup=$warmup|java=${System.getProperty("java.version")}|os=${System.getProperty("os.name")}",
        )

        val settings = CliBackendsSettings()

        // 1. Axis 1b: Repeated process invocations with 1 installed-but-unauthenticated/failing CLI (50ms spawn)
        val negCacheFile = Files.createTempFile("pik-disc-neg-bench-", ".json").toFile()
        negCacheFile.delete()
        try {
            val failingDriverFactory: (AtomicInteger) -> CliDriver = { spawns ->
                object : CliDriver {
                    override val providerId: String = KnownProvider.CLAUDE_CLI
                    override val api: String = KnownApi.CLI_CLAUDE
                    override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                    override suspend fun probeStatus(config: SingleCliBackendConfig) =
                        CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, "/bin/claude")
                    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                        spawns.incrementAndGet()
                        delay(50L)
                        return emptyList()
                    }
                    override suspend fun executeTurn(
                        request: CliTurnRequest,
                        emit: dev.pik.agent.AgentEventSink,
                        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
                    ) = CliTurnOutcome(emptyList(), null, "claude")
                    override fun loginCommand(config: SingleCliBackendConfig) = "claude" to listOf("auth", "login")
                }
            }
            // Seed once (simulates 1st invocation)
            runBlocking {
                val seedSpawns = AtomicInteger(0)
                val seedReg = CliBackendRegistry(
                    processPool = CliProcessPool(enableBackgroundReaper = false),
                    discoveryCachePath = negCacheFile.absolutePath,
                    executableResolver = { cmd, _ -> if (cmd == "claude") "/bin/claude" else null },
                    fileFingerprintProvider = { "1000|2048" },
                    authMetadataFingerprintProvider = { "cred:0" },
                    platformSupported = { true },
                    initialDrivers = listOf(failingDriverFactory(seedSpawns)),
                )
                seedReg.discoverModels(KnownProvider.CLAUDE_CLI, settings, forceRefresh = false)
                seedReg.closeAll()
            }
            bench("axis1_negative_disk_cache_10_invocations", label, warmup = 1, runs = runs, auxLabel = "spawns") {
                val spawns = AtomicInteger(0)
                var chk = 0L
                var errs = 0L
                runBlocking {
                    repeat(10) {
                        val reg = CliBackendRegistry(
                            processPool = CliProcessPool(enableBackgroundReaper = false),
                            discoveryCachePath = negCacheFile.absolutePath,
                            executableResolver = { cmd, _ -> if (cmd == "claude") "/bin/claude" else null },
                            fileFingerprintProvider = { "1000|2048" },
                            authMetadataFingerprintProvider = { "cred:0" },
                            platformSupported = { true },
                            initialDrivers = listOf(failingDriverFactory(spawns)),
                        )
                        val res = reg.discoverModels(KnownProvider.CLAUDE_CLI, settings, forceRefresh = false)
                        if (res.isNotEmpty()) errs++
                        chk += res.size + 1
                        reg.closeAll()
                    }
                }
                WorkMetrics(ops = 10L, auxCount = spawns.get().toLong(), errors = errs, checksum = chk)
            }
        } finally {
            negCacheFile.delete()
        }

        // 2. Axis 2a: Warm Codex discoverModels x 10 (simulated 40ms spawn + 40ms close vs warm pool reuse)
        val benchCodexModel = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        bench("axis2_warm_codex_discover_10_ops", label, warmup = 1, runs = runs, auxLabel = "spawns") {
            val spawns = AtomicInteger(0)
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool(enableBackgroundReaper = false)
                val driver = CodexAppServerDriver(
                    processPool = pool,
                    executableResolver = { _, _ -> "/bin/codex" },
                    platformSupported = { true },
                    processFactory = LineProcessFactory {
                        spawns.incrementAndGet()
                        delay(40L)
                        SlowCloseFakeProcess(closeDelayMs = 40L) { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                                "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-1"},"model":"gpt-6-luna"}}""")
                                "turn/start" -> {
                                    emitStdout("""{"id":$id,"result":{"turn":{"id":"t-1"}}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-1","turn":{"id":"t-1","status":"completed"}}}""")
                                }
                                "model/list" -> emitStdout(
                                    """{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true},{"id":"gpt-5.6-luna","displayName":"GPT-5.6-Luna","hidden":false,"isDefault":false}],"nextCursor":null}}""",
                                )
                            }
                        }
                    },
                )
                try {
                    // Warm the pool via 1 prewarm (simulates active CLI session)
                    driver.prewarm(cwd = "/repo", config = settings.codex)
                    val spawnsBefore = spawns.get()
                    repeat(10) {
                        val list = driver.discoverModels(settings.codex)
                        if (list.size != 2 || list.first().id != "gpt-6-luna") errs++
                        chk += list.size
                    }
                    spawns.set(spawns.get() - spawnsBefore)
                } finally {
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 10L, auxCount = spawns.get().toLong(), errors = errs, checksum = chk)
        }

        // 2b. Axis 2a-isolated: Warm Codex discoverModels x 100 (pool pre-warmed outside timed region)
        runBlocking(Dispatchers.Default) {
            val pool = CliProcessPool(enableBackgroundReaper = false)
            val spawns = AtomicInteger(0)
            val driver = CodexAppServerDriver(
                processPool = pool,
                executableResolver = { _, _ -> "/bin/codex" },
                platformSupported = { true },
                processFactory = LineProcessFactory {
                    spawns.incrementAndGet()
                    delay(40L)
                    SlowCloseFakeProcess(closeDelayMs = 40L) { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "model/list" -> emitStdout(
                                """{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true},{"id":"gpt-5.6-luna","displayName":"GPT-5.6-Luna","hidden":false,"isDefault":false}],"nextCursor":null}}""",
                            )
                        }
                    }
                },
            )
            try {
                driver.prewarm(cwd = "/repo", config = settings.codex)
                val baseSpawns = spawns.get()
                bench("axis2_warm_codex_discover_isolated_100_ops", label, warmup = warmup, runs = runs, auxLabel = "newSpawns") {
                    var chk = 0L
                    var errs = 0L
                    runBlocking(Dispatchers.Default) {
                        repeat(100) {
                            val list = driver.discoverModels(settings.codex)
                            if (list.size != 2 || list.first().id != "gpt-6-luna") errs++
                            chk += list.size
                        }
                    }
                    WorkMetrics(ops = 100L, auxCount = (spawns.get() - baseSpawns).toLong(), errors = errs, checksum = chk)
                }
            } finally {
                driver.close()
                pool.closeAll()
            }
        }

        // 3. Axis 2b: Single-flight 16 concurrent callers on cold provider (50ms discovery)
        bench("axis2_singleflight_16_concurrent", label, warmup = 1, runs = runs, auxLabel = "spawns") {
            val spawns = AtomicInteger(0)
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val driver = object : CliDriver {
                    override val providerId: String = KnownProvider.CODEX_CLI
                    override val api: String = KnownApi.CLI_CODEX
                    override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                    override suspend fun probeStatus(config: SingleCliBackendConfig) =
                        CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/codex")
                    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                        spawns.incrementAndGet()
                        delay(50L)
                        return listOf(Model("gpt-6-luna", "GPT-6-Luna", api, providerId, "", reasoning = true))
                    }
                    override suspend fun executeTurn(
                        request: CliTurnRequest,
                        emit: AgentEventSink,
                        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
                    ) = CliTurnOutcome(emptyList(), null, "codex")
                    override fun loginCommand(config: SingleCliBackendConfig) = "codex" to listOf("login")
                }
                val reg = CliBackendRegistry(
                    processPool = CliProcessPool(enableBackgroundReaper = false),
                    discoveryCachePath = null,
                    executableResolver = { _, _ -> "/bin/codex" },
                    fileFingerprintProvider = { "1|1" },
                    authMetadataFingerprintProvider = { "a:1" },
                    platformSupported = { true },
                    initialDrivers = listOf(driver),
                )
                try {
                    val results = (0 until 16).map {
                        async { reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false) }
                    }.awaitAll()
                    for (r in results) {
                        if (r.size != 1 || r.first().id != "gpt-6-luna") errs++
                        chk += r.size
                    }
                } finally {
                    reg.closeAll()
                }
            }
            WorkMetrics(ops = 16L, auxCount = spawns.get().toLong(), errors = errs, checksum = chk)
        }

        // 4. Axis 2c: ACP throwaway discovery teardown wait (session/close 80ms + close 80ms) x 5
        bench("axis2_acp_teardown_5_ops", label, warmup = 1, runs = runs, auxLabel = "ops") {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool(enableBackgroundReaper = false)
                val acp = AcpCliDriver(
                    providerId = "acp-bench",
                    api = KnownApi.CLI_ACP,
                    defaultCommand = "my-acp",
                    defaultLaunchArgs = listOf("acp"),
                    protocolLabel = "acp:bench",
                    processPool = pool,
                    executableResolver = { _, _ -> "/bin/my-acp" },
                    platformSupported = { true },
                    processFactory = LineProcessFactory {
                        SlowCloseFakeProcess(closeDelayMs = 80L) { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"close":{}}}}}""")
                                "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"s-1","configOptions":[{"id":"model","category":"model","currentValue":"m-1","options":[{"value":"m-1","name":"M1"},{"value":"m-2","name":"M2"}]}]}}""")
                                "session/close" -> {
                                    delay(80L)
                                    emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                                }
                            }
                        }
                    },
                )
                try {
                    repeat(5) {
                        val ms = acp.discoverModels(SingleCliBackendConfig(command = "my-acp"))
                        if (ms.size != 2 || ms.first().id != "m-1") errs++
                        chk += ms.size
                    }
                } finally {
                    acp.close()
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 5L, auxCount = 5L, errors = errs, checksum = chk)
        }

        // 5. Axis 3a: Real Windows NTFS cold startup getCachedModelsByProviderSync x 20 (cache populated)
        val realCacheCopy = Files.createTempFile("pik-disc-real-cache-", ".json").toFile()
        try {
            val codexExe = resolveCliExecutable("codex", null)
            val agyExe = resolveCliExecutable("agy", null)
            // Seed temp cache using real NTFS paths via real CliBackendRegistry
            runBlocking {
                val seedDrivers = listOf(
                    object : CliDriver {
                        override val providerId = KnownProvider.CODEX_CLI
                        override val api = KnownApi.CLI_CODEX
                        override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                        override suspend fun probeStatus(config: SingleCliBackendConfig) = CliProbeStatus(providerId, CliAvailabilityState.READY, codexExe)
                        override suspend fun discoverModels(config: SingleCliBackendConfig) =
                            if (codexExe != null) listOf(Model("gpt-6-luna", "GPT-6-Luna", api, providerId, "", reasoning = true)) else emptyList()
                        override suspend fun executeTurn(request: CliTurnRequest, emit: AgentEventSink, onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit) = CliTurnOutcome(emptyList(), null, "codex")
                        override fun loginCommand(config: SingleCliBackendConfig) = "codex" to listOf("login")
                    },
                    object : CliDriver {
                        override val providerId = KnownProvider.CLAUDE_CLI
                        override val api = KnownApi.CLI_CLAUDE
                        override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                        override suspend fun probeStatus(config: SingleCliBackendConfig) = CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED)
                        override suspend fun discoverModels(config: SingleCliBackendConfig) = emptyList<Model>()
                        override suspend fun executeTurn(request: CliTurnRequest, emit: AgentEventSink, onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit) = CliTurnOutcome(emptyList(), null, "claude")
                        override fun loginCommand(config: SingleCliBackendConfig) = "claude" to listOf("auth", "login")
                    },
                    object : CliDriver {
                        override val providerId = KnownProvider.AGY_CLI
                        override val api = KnownApi.CLI_AGY
                        override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                        override suspend fun probeStatus(config: SingleCliBackendConfig) = CliProbeStatus(providerId, CliAvailabilityState.READY, agyExe)
                        override suspend fun discoverModels(config: SingleCliBackendConfig) =
                            if (agyExe != null) listOf(Model("gemini-4-neon", "Gemini Neon", api, providerId, "", reasoning = true)) else emptyList()
                        override suspend fun executeTurn(request: CliTurnRequest, emit: AgentEventSink, onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit) = CliTurnOutcome(emptyList(), null, "agy")
                        override fun loginCommand(config: SingleCliBackendConfig) = "agy" to listOf("login")
                    },
                )
                val seedReg = CliBackendRegistry(
                    processPool = CliProcessPool(enableBackgroundReaper = false),
                    discoveryCachePath = realCacheCopy.absolutePath,
                    initialDrivers = seedDrivers,
                )
                seedReg.discoverModelsByProvider(settings, forceRefresh = true)
                seedReg.closeAll()
            }

            val expectedCachedProviders = listOfNotNull(codexExe, agyExe).size
            bench("axis3_cold_startup_sync_cache_20_runs_real_ntfs", label, warmup = 1, runs = runs, auxLabel = "resolveCalls") {
                val resolveCalls = AtomicLong(0L)
                var chk = 0L
                var errs = 0L
                repeat(20) {
                    clearJvmResolveCaches()
                    val reg = CliBackendRegistry(
                        processPool = CliProcessPool(enableBackgroundReaper = false),
                        discoveryCachePath = realCacheCopy.absolutePath,
                        executableResolver = { cmd, cwd ->
                            resolveCalls.incrementAndGet()
                            resolveCliExecutable(cmd, cwd)
                        },
                    )
                    val cached = reg.getCachedModelsByProviderSync(settings)
                    if (cached.size != expectedCachedProviders) errs++
                    chk += cached.values.sumOf { it.size }
                }
                WorkMetrics(ops = 20L, auxCount = resolveCalls.get(), errors = errs, checksum = chk)
            }

            // 5b. Axis 3a-nocache: Real Windows NTFS cold startup when cache file does NOT exist yet x 20
            val missingCachePath = File(realCacheCopy.parentFile, "nonexistent-pik-disc-cache-${System.nanoTime()}.json").absolutePath
            bench("axis3_cold_startup_no_cache_20_runs_real_ntfs", label, warmup = 1, runs = runs, auxLabel = "resolveCalls") {
                val resolveCalls = AtomicLong(0L)
                var chk = 0L
                var errs = 0L
                repeat(20) {
                    clearJvmResolveCaches()
                    val reg = CliBackendRegistry(
                        processPool = CliProcessPool(enableBackgroundReaper = false),
                        discoveryCachePath = missingCachePath,
                        executableResolver = { cmd, cwd ->
                            resolveCalls.incrementAndGet()
                            resolveCliExecutable(cmd, cwd)
                        },
                    )
                    val cached = reg.getCachedModelsByProviderSync(settings)
                    if (cached.isNotEmpty()) errs++
                    chk += cached.size + 1
                }
                WorkMetrics(ops = 20L, auxCount = resolveCalls.get(), errors = errs, checksum = chk)
            }

            // 6. Axis 3b: Warm memory-hit discoverModels x 1,000 using real NTFS fingerprint functions
            val fpCalls = AtomicLong(0L)
            val warmReg = CliBackendRegistry(
                processPool = CliProcessPool(enableBackgroundReaper = false),
                discoveryCachePath = realCacheCopy.absolutePath,
                fileFingerprintProvider = { p ->
                    fpCalls.incrementAndGet()
                    cliFileFingerprint(p)
                },
                authMetadataFingerprintProvider = { p ->
                    fpCalls.incrementAndGet()
                    cliAuthMetadataFingerprint(p)
                },
            )
            // Populate memory cache once
            warmReg.getCachedModelsByProviderSync(settings)
            val targetProv = if (codexExe != null) KnownProvider.CODEX_CLI else KnownProvider.AGY_CLI
            bench("axis3_warm_mem_hit_discover_1000_ops_real_ntfs", label, warmup = warmup, runs = runs, auxLabel = "fpCalls") {
                fpCalls.set(0L)
                var chk = 0L
                var errs = 0L
                runBlocking {
                    repeat(1_000) {
                        val ms = warmReg.discoverModels(targetProv, settings, forceRefresh = false)
                        if (ms.isEmpty()) errs++
                        chk += ms.size
                    }
                }
                WorkMetrics(ops = 1_000L, auxCount = fpCalls.get(), errors = errs, checksum = chk)
            }
        } finally {
            realCacheCopy.delete()
        }

        // 7. Axis 4a: ModelRegistry 1,000 custom models + 3 CLI providers syncModelsToRegistry x 200 (changed & noop)
        val extraModels = List(1_000) { i ->
            Model("openrouter-model-$i", "OR Model $i", KnownApi.OPENAI_COMPLETIONS, "openrouter", "https://openrouter.ai/api/v1")
        }
        val cliSetA = mapOf(
            KnownProvider.CODEX_CLI to listOf(Model("gpt-6-luna", "GPT-6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)),
            KnownProvider.CLAUDE_CLI to listOf(Model("claude-opus-4-6", "Opus 4.6", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", reasoning = true)),
            KnownProvider.AGY_CLI to listOf(Model("gemini-4-neon", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)),
        )
        val cliSetB = mapOf(
            KnownProvider.CODEX_CLI to listOf(
                Model("gpt-6-luna", "GPT-6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true),
                Model("gpt-5.6-luna", "GPT-5.6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true),
            ),
            KnownProvider.CLAUDE_CLI to listOf(Model("claude-sonnet-4-6", "Sonnet 4.6", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", reasoning = true)),
            KnownProvider.AGY_CLI to listOf(Model("gemini-4-carbon", "Gemini Carbon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)),
        )
        val syncHelperReg = CliBackendRegistry(processPool = CliProcessPool(enableBackgroundReaper = false), discoveryCachePath = null)
        bench("axis4_registry_sync_1000_models_changed_200_ops", label, warmup = warmup, runs = runs, auxLabel = "models") {
            val reg = ModelRegistry()
            for (m in extraModels) reg.register(m)
            var chk = 0L
            var errs = 0L
            repeat(200) { i ->
                val target = if (i % 2 == 0) cliSetA else cliSetB
                val cnt = syncHelperReg.syncModelsToRegistry(reg, target, settings)
                if (cnt < 3) errs++
                chk += cnt + (reg.find(KnownProvider.CODEX_CLI, "gpt-6-luna")?.id?.length ?: 0)
            }
            WorkMetrics(ops = 200L, auxCount = 1_000L, errors = errs, checksum = chk)
        }
        bench("axis4_registry_sync_1000_models_noop_200_ops", label, warmup = warmup, runs = runs, auxLabel = "models") {
            val reg = ModelRegistry()
            for (m in extraModels) reg.register(m)
            syncHelperReg.syncModelsToRegistry(reg, cliSetA, settings)
            var chk = 0L
            var errs = 0L
            repeat(200) {
                val cnt = syncHelperReg.syncModelsToRegistry(reg, cliSetA, settings)
                if (cnt != 3) errs++
                chk += cnt + (reg.find(KnownProvider.CODEX_CLI, "gpt-6-luna")?.id?.length ?: 0)
            }
            WorkMetrics(ops = 200L, auxCount = 1_000L, errors = errs, checksum = chk)
        }
    }
}
