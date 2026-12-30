package dev.pik.coding

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Vetted end-to-end JVM benchmark for Axis 1a (RPC startup latency) and Axis 4b (ModelSelectorModal no-op update).
 */
object CliDiscoveryE2eBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private data class WorkMetrics(
        val ops: Long,
        val errors: Long,
        val checksum: Long,
    )

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val ops: Long,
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
        block: () -> WorkMetrics,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        repeat(warmup) { blackhole = blackhole xor block().checksum }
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
                "E2E_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|opsPerSec=%.1f|cpuMs=%.3f|allocMB=%.2f|gc=%d|errors=%d|chk=%d",
                name,
                label,
                runs,
                ops,
                medWall,
                walls.first(),
                walls.last(),
                opsPerSec,
                cpus[mid],
                allocs[mid],
                totalGc,
                totalErrors,
                samples.last().checksum,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2
        println(
            "E2E_BENCH_ENV|label=$label|cores=${Runtime.getRuntime().availableProcessors()}|runs=$runs|warmup=$warmup|java=${System.getProperty("java.version")}|os=${System.getProperty("os.name")}",
        )

        // 1. Axis 1a: RPC time-to-first-get_state response when 1 CLI takes 120ms to discover
        bench("axis1_rpc_startup_time_to_first_get_state", label, warmup = 1, runs = runs) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val slowDriver = object : CliDriver {
                    override val providerId = KnownProvider.CLAUDE_CLI
                    override val api = KnownApi.CLI_CLAUDE
                    override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
                    override suspend fun probeStatus(config: SingleCliBackendConfig) =
                        CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/claude")
                    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                        delay(120L)
                        return listOf(Model("claude-opus-4-6", "Opus 4.6", api, providerId, "", reasoning = true))
                    }
                    override suspend fun executeTurn(request: CliTurnRequest, emit: AgentEventSink, onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit) = CliTurnOutcome(emptyList(), null, "claude")
                    override fun loginCommand(config: SingleCliBackendConfig) = "claude" to listOf("auth", "login")
                }
                val fs = InMemoryFileSystem()
                val cliReg = CliBackendRegistry(
                    processPool = CliProcessPool(enableBackgroundReaper = false),
                    discoveryCachePath = null,
                    executableResolver = { _, _ -> "/bin/claude" },
                    fileFingerprintProvider = { "1|1" },
                    authMetadataFingerprintProvider = { "a:1" },
                    platformSupported = { true },
                    initialDrivers = listOf(slowDriver),
                )
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/repo",
                        cliBackendRegistry = cliReg,
                        trustProjectConfig = true,
                        sessionManager = SessionManager.inMemory("/repo", fs),
                        fs = fs,
                    ),
                )
                try {
                    val inCh = Channel<String>(Channel.UNLIMITED)
                    val gotState = CompletableDeferred<String>()
                    inCh.trySend("""{"id":"req-1","type":"get_state"}""")
                    val rpcJob = launch {
                        runRpcMode(
                            session = session,
                            readLine = { inCh.receiveCatching().getOrNull() },
                            writeLine = { line ->
                                if (line.contains("\"req-1\"")) gotState.complete(line)
                            },
                            refreshCliModelsOnStart = true,
                        )
                    }
                    val resp = gotState.await()
                    if (!resp.contains("\"success\":true")) errs++
                    chk += resp.length
                    inCh.close()
                    rpcJob.cancel()
                } finally {
                    session.close()
                }
            }
            WorkMetrics(ops = 1L, errors = errs, checksum = chk)
        }

        // 2. Axis 4b: ModelSelectorModal.updateItems(sameItems) + render(100) x 500 on 200 models
        val modalItems = List(200) { i ->
            ModelSelectorItem(
                model = Model("model-$i", "Model Display $i", KnownApi.OPENAI_COMPLETIONS, "openrouter", "https://openrouter.ai/api/v1", reasoning = i % 2 == 0),
                isCurrent = i == 0,
                isDefault = i == 0,
                isAvailable = i % 3 != 0,
            )
        }
        val modal = ModelSelectorModal(
            items = modalItems,
            initialEffort = ThinkingLevel.MEDIUM,
            onApply = { _, _ -> },
            onCancel = {},
        )
        modal.render(100)
        bench("axis4_modal_update_noop_500_ops", label, warmup = warmup, runs = runs) {
            var chk = 0L
            var errs = 0L
            repeat(500) {
                modal.updateItems(modalItems)
                val lines = modal.render(100)
                if (lines.isEmpty()) errs++
                chk += lines.size + lines.first().length
            }
            WorkMetrics(ops = 500L, errors = errs, checksum = chk)
        }
    }
}
