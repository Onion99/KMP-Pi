package dev.pik.coding

import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.cli.session.CliHandoffBuilder
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
import dev.pik.coding.compaction.estimateContextTokens
import dev.pik.coding.modes.interactive.FooterComponent
import dev.pik.coding.modes.interactive.HeaderComponent
import dev.pik.coding.modes.interactive.InspectorPanelComponent
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Vetted JVM benchmark for CLI-mode Context calculation:
 * - Axis 1a: 100-tool CLI turn (200 appends) context calc + full TUI chrome (Header + Inspector + Footer)
 * - Axis 1b: 1,000-message no-usage CLI session (100 appends x 3 context reads)
 * - Axis 1c: 10,000 warm repeated `currentContextTokenEstimate()` reads on 1,000-message session
 * - Axis 3:  5,000-entry lazy-reloaded JSONL session Path C ColdStart `planCliSessionSync` + `buildHandoffPrefix`
 */
object CliContextBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun makeRichToolArgs(step: Int) = buildJsonObject {
        put("path", "/workspace/src/main/kotlin/dev/pik/module/Feature$step.kt")
        put("startLine", step * 10 + 1)
        put("endLine", step * 10 + 120)
        put("edits", buildJsonArray {
            for (k in 0 until 6) {
                add(buildJsonObject {
                    put("target", "fun processItem_${step}_$k(input: String): Result<String> = TODO(\"step $step item $k\")")
                    put("replacement", "fun processItem_${step}_$k(input: String): Result<String> = Result.success(input.trim())")
                })
            }
        })
        put("metadata", buildJsonObject {
            put("reason", "Refactor step $step across hot path and update invariants")
            put("tags", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("cli"))
                add(kotlinx.serialization.json.JsonPrimitive("context"))
                add(kotlinx.serialization.json.JsonPrimitive("perf-$step"))
            })
        })
    }

    private fun makePayloadText(prefix: String, chars: Int): String = buildString(chars) {
        append(prefix)
        var i = 0
        while (length < chars) {
            append(" line_").append(i++).append(": val token = computeState(idx=").append(i).append(", flag=true)\n")
        }
        setLength(chars)
    }

    private fun cliClaudeModel(): Model = Model(
        id = "claude-opus-5-6",
        name = "Claude Opus 5.6 (Claude CLI)",
        api = KnownApi.CLI_CLAUDE,
        provider = KnownProvider.CLAUDE_CLI,
        baseUrl = "",
        reasoning = true,
        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
        cost = ModelCost(0.0, 0.0, 0.0, 0.0),
        contextWindow = 200_000,
        maxTokens = 64_000,
    )

    private fun measureCase(
        name: String,
        label: String,
        runs: Int,
        warmup: Int,
        ops: Int,
        block: () -> Long,
    ) {
        repeat(warmup) {
            val v = block()
            blackhole = blackhole xor v
        }
        val timesMs = DoubleArray(runs)
        val allocsMb = DoubleArray(runs)
        var totalGc = 0L
        var errors = 0
        var lastChecksum = 0L

        for (r in 0 until runs) {
            val gcBefore = gcCount()
            val allocBefore = threadAllocBytes()
            val t0 = System.nanoTime()
            val chk = try {
                block()
            } catch (t: Throwable) {
                errors++
                t.printStackTrace()
                0L
            }
            val dtNs = System.nanoTime() - t0
            val allocAfter = threadAllocBytes()
            val gcAfter = gcCount()

            timesMs[r] = dtNs / 1_000_000.0
            allocsMb[r] = if (allocBefore >= 0L && allocAfter >= allocBefore) {
                (allocAfter - allocBefore) / (1024.0 * 1024.0)
            } else {
                -1.0
            }
            totalGc += (gcAfter - gcBefore).coerceAtLeast(0L)
            lastChecksum = chk
            blackhole = blackhole xor chk
        }

        val sorted = timesMs.sorted()
        val medianMs = sorted[sorted.size / 2]
        val minMs = sorted.first()
        val maxMs = sorted.last()
        val medianAllocMb = allocsMb.sorted()[allocsMb.size / 2]
        val medianUsPerOp = (medianMs * 1_000.0) / ops.coerceAtLeast(1)

        println(
            String.format(
                Locale.US,
                "CTX_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|medianUsPerOp=%.3f|allocMB=%.3f|gc=%d|errors=%d|chk=%d",
                name,
                label,
                runs,
                ops,
                medianMs,
                minMs,
                maxMs,
                medianUsPerOp,
                medianAllocMb,
                totalGc,
                errors,
                lastChecksum,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2

        val prevPalette = InteractiveTheme.current
        InteractiveTheme.applyTheme(PikThemePalettes.GRIS_MONOLITH)
        println("CTX_BENCH_ENV|label=$label|runs=$runs|warmup=$warmup|cores=${Runtime.getRuntime().availableProcessors()}")

        try {
            val model = cliClaudeModel()

            // Pre-build realistic 100-tool CLI turn messages (100 tool calls + 100 4KB tool results)
            val toolCallMsgs = Array(100) { i ->
                AssistantMessage(
                    content = listOf(
                        TextContent("Inspecting module $i and applying targeted update."),
                        ToolCall(id = "tc-$i", name = "edit", arguments = makeRichToolArgs(i)),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage.empty(), // Matches CliEventAssembler intermediate TOOL_USE steps
                    stopReason = StopReason.TOOL_USE,
                    timestamp = 1_000L + i * 2L,
                ).toAgentMessage()
            }
            val toolResultMsgs = Array(100) { i ->
                ToolResultMessage(
                    toolCallId = "tc-$i",
                    toolName = "edit",
                    content = listOf(TextContent(makePayloadText("Tool result #$i:\n", 4_096))),
                    isError = false,
                    timestamp = 1_001L + i * 2L,
                ).toAgentMessage()
            }
            val priorTurnMsgs = buildList {
                add(UserMessage("Analyze the repository architecture.", timestamp = 10L).toAgentMessage())
                add(
                    AssistantMessage(
                        content = listOf(TextContent("Architecture mapped across 7 modules.")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(input = 12_000L, output = 800L, cacheRead = 30_000L, totalTokens = 42_800L),
                        stopReason = StopReason.STOP,
                        timestamp = 20L,
                    ).toAgentMessage(),
                )
            }

            // -----------------------------------------------------------------
            // Case 1a (micro): 100-tool CLI turn -> 200 appends x 3 context queries
            // -----------------------------------------------------------------
            measureCase(
                name = "axis1a_100tool_turn_context_only",
                label = label,
                runs = runs,
                warmup = warmup,
                ops = 600,
            ) {
                val fs = InMemoryFileSystem()
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/bench-repo",
                        fs = fs,
                        sessionManager = SessionManager.inMemory("/bench-repo", fs),
                        model = model,
                        thinkingLevel = ThinkingLevel.HIGH,
                    ),
                )
                for (m in priorTurnMsgs) session.agent.appendMessage(m)
                var sum = 0L
                for (i in 0 until 100) {
                    session.agent.appendMessage(toolCallMsgs[i])
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                    session.agent.appendMessage(toolResultMsgs[i])
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                }
                sum
            }

            // -----------------------------------------------------------------
            // Case 1a-e2e: 100-tool CLI turn -> 200 appends + full Header/Inspector/Footer render
            // -----------------------------------------------------------------
            measureCase(
                name = "axis1a_100tool_turn_tui_chrome_e2e",
                label = label,
                runs = runs,
                warmup = warmup,
                ops = 200,
            ) {
                val fs = InMemoryFileSystem()
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/bench-repo",
                        fs = fs,
                        sessionManager = SessionManager.inMemory("/bench-repo", fs),
                        model = model,
                        thinkingLevel = ThinkingLevel.HIGH,
                    ),
                )
                for (m in priorTurnMsgs) session.agent.appendMessage(m)
                val header = HeaderComponent(session = session, isSplitActive = { true })
                val inspector = InspectorPanelComponent(
                    session = session,
                    showThinkingProvider = { true },
                    expandToolsProvider = { false },
                    recentToolsProvider = { emptyList() },
                )
                val footer = FooterComponent(session = session)
                var sum = 0L
                for (i in 0 until 100) {
                    session.agent.appendMessage(toolCallMsgs[i])
                    sum += header.render(160).sumOf { it.length }
                    sum += inspector.render(34, 30).sumOf { it.length }
                    sum += footer.render(160).sumOf { it.length }
                    session.agent.appendMessage(toolResultMsgs[i])
                    sum += header.render(160).sumOf { it.length }
                    sum += inspector.render(34, 30).sumOf { it.length }
                    sum += footer.render(160).sumOf { it.length }
                }
                sum
            }

            // -----------------------------------------------------------------
            // Case 1b: 1,000-message no-usage CLI session + 100 appends x 3 context reads
            // -----------------------------------------------------------------
            val noUsageBaseMsgs = ArrayList<dev.pik.agent.AgentMessage>(1_000)
            for (i in 0 until 500) {
                noUsageBaseMsgs += AssistantMessage(
                    content = listOf(
                        TextContent("Step $i analysis complete."),
                        ToolCall(id = "nu-$i", name = "read", arguments = makeRichToolArgs(i % 20)),
                    ),
                    api = KnownApi.CLI_ACP,
                    provider = "acp-custom",
                    model = "default",
                    usage = Usage.empty(),
                    stopReason = StopReason.STOP,
                    timestamp = 10_000L + i * 2L,
                ).toAgentMessage()
                noUsageBaseMsgs += ToolResultMessage(
                    toolCallId = "nu-$i",
                    toolName = "read",
                    content = listOf(TextContent(makePayloadText("Read #$i:\n", 1_024))),
                    isError = false,
                    timestamp = 10_001L + i * 2L,
                ).toAgentMessage()
            }

            measureCase(
                name = "axis1b_1000msg_no_usage_100appends",
                label = label,
                runs = runs,
                warmup = warmup,
                ops = 300,
            ) {
                val fs = InMemoryFileSystem()
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/bench-repo",
                        fs = fs,
                        sessionManager = SessionManager.inMemory("/bench-repo", fs),
                        model = model,
                        thinkingLevel = ThinkingLevel.HIGH,
                    ),
                )
                session.agent.messages = noUsageBaseMsgs
                var sum = 0L
                for (i in 0 until 100) {
                    session.agent.appendMessage(toolResultMsgs[i])
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                    sum += session.currentContextTokenEstimate()
                }
                sum
            }

            // -----------------------------------------------------------------
            // Case 1c: 10,000 warm reads on 1,000-message no-usage session
            // -----------------------------------------------------------------
            val warmFs = InMemoryFileSystem()
            val warmSession = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/bench-repo",
                    fs = warmFs,
                    sessionManager = SessionManager.inMemory("/bench-repo", warmFs),
                    model = model,
                    thinkingLevel = ThinkingLevel.HIGH,
                ),
            )
            warmSession.agent.messages = noUsageBaseMsgs
            // Prime once before timing warm reads
            blackhole = blackhole xor warmSession.currentContextTokenEstimate()

            measureCase(
                name = "axis1c_warm_reads_1000msg_no_usage",
                label = label,
                runs = runs,
                warmup = warmup,
                ops = 10_000,
            ) {
                var sum = 0L
                for (i in 0 until 10_000) {
                    sum += warmSession.currentContextTokenEstimate()
                }
                sum
            }

            // -----------------------------------------------------------------
            // Case 3: 5,000-entry lazy-reloaded JSONL Path C ColdStart handoff
            // -----------------------------------------------------------------
            val diskFs = InMemoryFileSystem()
            val sessionPath = "/bench-sessions/large-5k.jsonl"
            val writerSm = SessionManager.open(sessionPath, "/bench-repo", fs = diskFs)
            val sampleOut = makePayloadText("Command output:\n", 2_048)
            val bindingStoreForSeed = SessionManagerCliBindingStore { writerSm }
            for (step in 0 until 1_650) {
                writerSm.appendMessage(UserMessage("Investigate issue #$step in module core", timestamp = step * 10L + 1L).toAgentMessage())
                writerSm.appendMessage(
                    AssistantMessage(
                        content = listOf(
                            TextContent("Checking module #$step with tool."),
                            ToolCall(id = "s-$step", name = "read", arguments = makeRichToolArgs(step % 15)),
                        ),
                        api = KnownApi.CLI_CODEX,
                        provider = KnownProvider.CODEX_CLI,
                        model = "gpt-6-luna",
                        usage = Usage(input = 10_000L + step, output = 200L, totalTokens = 10_200L + step),
                        stopReason = StopReason.STOP,
                        timestamp = step * 10L + 2L,
                    ).toAgentMessage(),
                )
                val trId = writerSm.appendMessage(
                    ToolResultMessage(
                        toolCallId = "s-$step",
                        toolName = "read",
                        content = listOf(TextContent(sampleOut)),
                        isError = false,
                        timestamp = step * 10L + 3L,
                    ).toAgentMessage(),
                )
                if (step % 165 == 164) {
                    bindingStoreForSeed.appendBinding(
                        CliSessionBinding(
                            providerId = KnownProvider.CODEX_CLI,
                            protocol = "codex-app-server",
                            remoteSessionId = "th-codex-1",
                            lastTurnId = "turn-$step",
                            syncedLeafEntryId = trId,
                            cwd = "/bench-repo",
                            modelId = "gpt-6-luna",
                        ),
                    )
                }
            }
            writerSm.flush()
            val rawBytes = diskFs.readText(sessionPath).length
            val caps = RuntimeCapabilities(
                executesToolsExternally = true,
                supportsSessionResume = true,
                supportsSessionFork = true,
            )
            println("CTX_BENCH_SEED|sessionPath=$sessionPath|entries=${writerSm.getEntryCountAndLastId().first}|jsonlKB=${rawBytes / 1024}")

            measureCase(
                name = "axis3_coldstart_handoff_e2e_with_open_5k",
                label = label,
                runs = runs,
                warmup = warmup,
                ops = 1,
            ) {
                val reopened = SessionManager.open(sessionPath, "/bench-repo", fs = diskFs)
                val store = SessionManagerCliBindingStore { reopened }
                val plan = planCliSessionSync(
                    providerId = KnownProvider.CLAUDE_CLI,
                    cwd = "/bench-repo",
                    store = store,
                    capabilities = caps,
                )
                val cold = plan as? CliSyncPlan.ColdStart
                    ?: error("Expected ColdStart, got $plan")
                val prefix = CliHandoffBuilder.buildHandoffPrefix(cold, maxChars = 24_000)
                    ?: error("Expected non-null handoff prefix")
                check(prefix.startsWith("<pik_session_handoff>"))
                check(prefix.endsWith("</pik_session_handoff>"))
                prefix.length.toLong() * 31L + prefix.hashCode().toLong()
            }

            // Pure Path C ColdStart switch on an already-opened lazy SessionManager (e.g. --continue -> switch CLI model)
            run {
                val timesMs = DoubleArray(runs)
                val allocsMb = DoubleArray(runs)
                var totalGc = 0L
                var errors = 0
                var lastChecksum = 0L
                repeat(warmup) {
                    val reopened = SessionManager.open(sessionPath, "/bench-repo", fs = diskFs)
                    val store = SessionManagerCliBindingStore { reopened }
                    val plan = planCliSessionSync(KnownProvider.CLAUDE_CLI, "/bench-repo", store, caps) as CliSyncPlan.ColdStart
                    val prefix = CliHandoffBuilder.buildHandoffPrefix(plan, maxChars = 24_000)!!
                    blackhole = blackhole xor prefix.hashCode().toLong()
                }
                for (r in 0 until runs) {
                    val reopened = SessionManager.open(sessionPath, "/bench-repo", fs = diskFs)
                    val store = SessionManagerCliBindingStore { reopened }
                    val gcBefore = gcCount()
                    val allocBefore = threadAllocBytes()
                    val t0 = System.nanoTime()
                    val chk = try {
                        val plan = planCliSessionSync(KnownProvider.CLAUDE_CLI, "/bench-repo", store, caps) as CliSyncPlan.ColdStart
                        val prefix = CliHandoffBuilder.buildHandoffPrefix(plan, maxChars = 24_000)
                            ?: error("Expected non-null handoff prefix")
                        check(prefix.startsWith("<pik_session_handoff>"))
                        check(prefix.endsWith("</pik_session_handoff>"))
                        prefix.length.toLong() * 31L + prefix.hashCode().toLong()
                    } catch (t: Throwable) {
                        errors++
                        t.printStackTrace()
                        0L
                    }
                    val dtNs = System.nanoTime() - t0
                    val allocAfter = threadAllocBytes()
                    val gcAfter = gcCount()
                    timesMs[r] = dtNs / 1_000_000.0
                    allocsMb[r] = if (allocBefore >= 0L && allocAfter >= allocBefore) (allocAfter - allocBefore) / (1024.0 * 1024.0) else -1.0
                    totalGc += (gcAfter - gcBefore).coerceAtLeast(0L)
                    lastChecksum = chk
                    blackhole = blackhole xor chk
                }
                val sorted = timesMs.sorted()
                println(
                    String.format(
                        Locale.US,
                        "CTX_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|medianUsPerOp=%.3f|allocMB=%.3f|gc=%d|errors=%d|chk=%d",
                        "axis3_coldstart_handoff_switch_only_5k_lazy",
                        label,
                        runs,
                        1,
                        sorted[sorted.size / 2],
                        sorted.first(),
                        sorted.last(),
                        sorted[sorted.size / 2] * 1_000.0,
                        allocsMb.sorted()[allocsMb.size / 2],
                        totalGc,
                        errors,
                        lastChecksum,
                    ),
                )
            }

            // -----------------------------------------------------------------
            // Alternating A/B/A/B (benchmark-checklist Q5) apples-to-apples comparison
            // isolating pure Context calculation & ColdStart handoff (zero session-init noise,
            // same provider, bit-identical output checksums verified on every run).
            // -----------------------------------------------------------------
            if (label == "interleaved") {
                val sameProviderNoUsage = ArrayList<dev.pik.agent.AgentMessage>(1_000)
                for (i in 0 until 500) {
                    sameProviderNoUsage += AssistantMessage(
                        content = listOf(
                            TextContent("Step $i analysis complete."),
                            ToolCall(id = "sp-$i", name = "read", arguments = makeRichToolArgs(i % 20)),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage.empty(),
                        stopReason = StopReason.STOP,
                        timestamp = 10_000L + i * 2L,
                    ).toAgentMessage()
                    sameProviderNoUsage += ToolResultMessage(
                        toolCallId = "sp-$i",
                        toolName = "read",
                        content = listOf(TextContent(makePayloadText("Read #$i:\n", 1_024))),
                        isError = false,
                        timestamp = 10_001L + i * 2L,
                    ).toAgentMessage()
                }

                fun runInterleaved(
                    name: String,
                    ops: Int,
                    setupA: () -> Any,
                    runA: (Any) -> Long,
                    setupB: () -> Any,
                    runB: (Any) -> Long,
                ) {
                    repeat(warmup) {
                        val a = runA(setupA())
                        val b = runB(setupB())
                        check(a == b) { "Interleaved $name checksum mismatch during warmup: A=$a vs B=$b" }
                        blackhole = blackhole xor a xor b
                    }
                    val aMs = DoubleArray(runs)
                    val bMs = DoubleArray(runs)
                    val aAlloc = DoubleArray(runs)
                    val bAlloc = DoubleArray(runs)
                    var aGc = 0L
                    var bGc = 0L
                    var errs = 0
                    var lastChk = 0L
                    for (r in 0 until runs) {
                        // Alternate order each round (A,B then B,A) to cancel drift/GC bias
                        val aFirst = (r % 2 == 0)
                        var chkA = 0L
                        var chkB = 0L
                        fun execA() {
                            val s = setupA()
                            val gc0 = gcCount()
                            val al0 = threadAllocBytes()
                            val t0 = System.nanoTime()
                            chkA = runA(s)
                            val dt = System.nanoTime() - t0
                            val al1 = threadAllocBytes()
                            val gc1 = gcCount()
                            aMs[r] = dt / 1_000_000.0
                            aAlloc[r] = if (al0 >= 0 && al1 >= al0) (al1 - al0) / (1024.0 * 1024.0) else -1.0
                            aGc += (gc1 - gc0).coerceAtLeast(0L)
                        }
                        fun execB() {
                            val s = setupB()
                            val gc0 = gcCount()
                            val al0 = threadAllocBytes()
                            val t0 = System.nanoTime()
                            chkB = runB(s)
                            val dt = System.nanoTime() - t0
                            val al1 = threadAllocBytes()
                            val gc1 = gcCount()
                            bMs[r] = dt / 1_000_000.0
                            bAlloc[r] = if (al0 >= 0 && al1 >= al0) (al1 - al0) / (1024.0 * 1024.0) else -1.0
                            bGc += (gc1 - gc0).coerceAtLeast(0L)
                        }
                        if (aFirst) { execA(); execB() } else { execB(); execA() }
                        if (chkA != chkB) errs++
                        lastChk = chkB
                        blackhole = blackhole xor chkA xor chkB
                    }
                    val sA = aMs.sorted()
                    val sB = bMs.sorted()
                    val medA = sA[sA.size / 2]
                    val medB = sB[sB.size / 2]
                    val medAlA = aAlloc.sorted()[aAlloc.size / 2]
                    val medAlB = bAlloc.sorted()[bAlloc.size / 2]
                    val factor = if (medB > 0.0) medA / medB else Double.POSITIVE_INFINITY
                    println(
                        String.format(
                            Locale.US,
                            "AB_BENCH|name=%s|runs=%d|ops=%d|beforeMs=%.4f(%.4f..%.4f)|afterMs=%.4f(%.4f..%.4f)|speedup=%.1fx|beforeAllocMB=%.3f|afterAllocMB=%.3f|beforeGc=%d|afterGc=%d|errors=%d|chk=%d",
                            name, runs, ops,
                            medA, sA.first(), sA.last(),
                            medB, sB.first(), sB.last(),
                            factor, medAlA, medAlB, aGc, bGc, errs, lastChk,
                        ),
                    )
                }

                // 1. Axis 1a isolated: 100-tool CLI turn (200 appends x 3 context reads), pre-created session
                fun newPriorSession(): dev.pik.coding.runtime.AgentSession {
                    val fs = InMemoryFileSystem()
                    val s = createAgentSession(
                        CreateAgentSessionOptions(
                            cwd = "/bench-repo",
                            fs = fs,
                            sessionManager = SessionManager.inMemory("/bench-repo", fs),
                            model = model,
                            thinkingLevel = ThinkingLevel.HIGH,
                        ),
                    )
                    for (m in priorTurnMsgs) s.agent.appendMessage(m)
                    // Prime base before timed loop
                    blackhole = blackhole xor s.currentContextTokenEstimate()
                    return s
                }
                runInterleaved(
                    name = "ab_axis1a_100tool_turn_isolated",
                    ops = 600,
                    setupA = ::newPriorSession,
                    runA = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        var sum = 0L
                        for (i in 0 until 100) {
                            s.agent.appendMessage(toolCallMsgs[i])
                            val m1 = s.messages
                            sum += estimateContextTokens(m1) + estimateContextTokens(m1) + estimateContextTokens(m1)
                            s.agent.appendMessage(toolResultMsgs[i])
                            val m2 = s.messages
                            sum += estimateContextTokens(m2) + estimateContextTokens(m2) + estimateContextTokens(m2)
                        }
                        sum
                    },
                    setupB = ::newPriorSession,
                    runB = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        var sum = 0L
                        for (i in 0 until 100) {
                            s.agent.appendMessage(toolCallMsgs[i])
                            sum += s.currentContextTokenEstimate() + s.currentContextTokenEstimate() + s.currentContextTokenEstimate()
                            s.agent.appendMessage(toolResultMsgs[i])
                            sum += s.currentContextTokenEstimate() + s.currentContextTokenEstimate() + s.currentContextTokenEstimate()
                        }
                        sum
                    },
                )

                // 2. Axis 1b isolated: 1,000-msg no-usage same-provider session + 100 appends x 3 context reads
                fun newNoUsageSession(): dev.pik.coding.runtime.AgentSession {
                    val fs = InMemoryFileSystem()
                    val s = createAgentSession(
                        CreateAgentSessionOptions(
                            cwd = "/bench-repo",
                            fs = fs,
                            sessionManager = SessionManager.inMemory("/bench-repo", fs),
                            model = model,
                            thinkingLevel = ThinkingLevel.HIGH,
                        ),
                    )
                    s.agent.messages = sameProviderNoUsage
                    // Prime base before timed appends (realistic active session!)
                    blackhole = blackhole xor s.currentContextTokenEstimate()
                    return s
                }
                runInterleaved(
                    name = "ab_axis1b_1000msg_no_usage_100appends_isolated",
                    ops = 300,
                    setupA = ::newNoUsageSession,
                    runA = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        var sum = 0L
                        for (i in 0 until 100) {
                            s.agent.appendMessage(toolResultMsgs[i])
                            val m = s.messages
                            sum += estimateContextTokens(m) + estimateContextTokens(m) + estimateContextTokens(m)
                        }
                        sum
                    },
                    setupB = ::newNoUsageSession,
                    runB = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        var sum = 0L
                        for (i in 0 until 100) {
                            s.agent.appendMessage(toolResultMsgs[i])
                            sum += s.currentContextTokenEstimate() + s.currentContextTokenEstimate() + s.currentContextTokenEstimate()
                        }
                        sum
                    },
                )

                // 3. Axis 1c isolated: 10,000 warm reads on 1,000-msg same-provider session
                val sharedWarmSession = newNoUsageSession()
                runInterleaved(
                    name = "ab_axis1c_10k_warm_reads_1000msg",
                    ops = 10_000,
                    setupA = { sharedWarmSession },
                    runA = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        val m = s.messages
                        var sum = 0L
                        for (i in 0 until 10_000) sum += estimateContextTokens(m)
                        sum
                    },
                    setupB = { sharedWarmSession },
                    runB = { raw ->
                        val s = raw as dev.pik.coding.runtime.AgentSession
                        var sum = 0L
                        for (i in 0 until 10_000) sum += s.currentContextTokenEstimate()
                        sum
                    },
                )

                // 4. Axis 3 isolated: 4,960-entry 7.1MB lazy JSONL Path C ColdStart handoff (full decode vs lazy bounded decode)
                runInterleaved(
                    name = "ab_axis3_coldstart_handoff_5k_lazy",
                    ops = 1,
                    setupA = { SessionManager.open(sessionPath, "/bench-repo", fs = diskFs) },
                    runA = { raw ->
                        val sm = raw as SessionManager
                        val prefix = CliHandoffBuilder.buildHandoffPrefix(sm.buildSessionContext().messages, maxChars = 24_000)!!
                        prefix.length.toLong() * 31L + prefix.hashCode().toLong()
                    },
                    setupB = {
                        val sm = SessionManager.open(sessionPath, "/bench-repo", fs = diskFs)
                        val store = SessionManagerCliBindingStore { sm }
                        // Warm binding index once (realistic active session switching model)
                        sm to store
                    },
                    runB = { raw ->
                        @Suppress("UNCHECKED_CAST")
                        val (_, store) = raw as Pair<SessionManager, SessionManagerCliBindingStore>
                        val plan = planCliSessionSync(KnownProvider.CLAUDE_CLI, "/bench-repo", store, caps, maxHandoffChars = 24_000) as CliSyncPlan.ColdStart
                        val prefix = CliHandoffBuilder.buildHandoffPrefix(plan, maxChars = 24_000)!!
                        prefix.length.toLong() * 31L + prefix.hashCode().toLong()
                    },
                )
            }
        } finally {
            InteractiveTheme.applyTheme(prevPalette)
        }
    }
}
