package dev.pik.coding

import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.adaptAnsiColorsForSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 8 TUI optimizations:
 * 1) `regular_stream_assistant_400d`: AssistantMessageComponent streaming 400 deltas in TuiMode.REGULAR (DARK)
 * 2) `fullscreen_gris_stream_scroll_300f`: InteractiveMode fullscreen split (126x36, GRIS_NOCTURNE) streaming + scroll + empty canvas rows
 * 3) `ansi_degrade_feathered_rules_20k`: featheredRule(120) + adaptAnsiColorsForSupport across ANSI_256 / ANSI_16 / NONE
 * 4) `kinetic_typing_gris_split_115f`: 115-frame typing + 60fps kinetic stepping + backspace fireworks on GRIS_NOCTURNE split workspace
 */
object Cycle8TuiBenchmark {
    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val workCount: Long,
        val payloadBytes: Long,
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
        block: () -> Quad,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            val r = block()
            bh = bh * 31L + r.checksum
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val r = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()

            bh = bh * 31L + r.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = r.workCount,
                payloadBytes = r.payloadBytes,
                errors = r.errors,
                checksum = r.checksum,
            )
        }
        val sortedWall = samples.map { it.wallMs }.sorted()
        val sortedCpu = samples.map { it.cpuMs }.sorted()
        val sortedAlloc = samples.map { it.allocMB }.sorted()
        val sortedBytes = samples.map { it.payloadBytes }.sorted()
        val mid = samples.size / 2
        val totalErr = samples.sumOf { it.errors }
        val totalGc = samples.sumOf { it.gcCount }
        println(
            String.format(
                Locale.US,
                "C8_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|cpuMs=%.3f|allocMB=%.2f|bytes=%d|gc=%d|work=%d|errors=%d|chk=%d",
                name,
                label,
                runs,
                sortedWall[mid],
                sortedWall.first(),
                sortedWall.last(),
                sortedCpu[mid],
                sortedAlloc[mid],
                sortedBytes[mid],
                totalGc,
                samples.last().workCount,
                totalErr,
                bh,
            ),
        )
    }

    private data class Quad(
        val workCount: Long,
        val payloadBytes: Long,
        val errors: Long,
        val checksum: Long,
    )

    private fun testModel(): Model = Model(
        id = "gpt-5.4",
        name = "gpt-5.4",
        api = KnownApi.FAUX,
        provider = "openai",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrElse(0) { "run" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()
        val prevTheme = InteractiveTheme.current
        try {
            // 1. AssistantMessageComponent streaming 400 deltas (~650+ lines) in TuiMode.REGULAR (default DARK)
            val streamDeltas = List(400) { i ->
                when {
                    i % 40 == 0 -> "\n## Section ${i / 40 + 1}\n\n"
                    i % 20 == 10 -> "\n```kotlin\nfun compute$i(x: Int) = x * $i + 1\n```\n\n"
                    else -> "- Item $i: streaming incremental Markdown with `inlineCode($i)` and **bold** text.\n"
                }
            }
            bench("regular_stream_assistant_400d", label, warmup, runs) {
                InteractiveTheme.applyTheme(PikThemePalettes.DARK)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val vt = VirtualTerminal(100, 32, isTty = true)
                    val tui = TUI(vt, TuiMode.REGULAR, false, scope)
                    val asst = AssistantMessageComponent(
                        AssistantMessage(
                            content = emptyList(),
                            api = KnownApi.FAUX,
                            provider = "openai",
                            model = "gpt-5.4",
                            stopReason = StopReason.STOP,
                        ),
                        showThinking = true,
                    )
                    tui.addChild(asst)
                    tui.start()
                    tui.renderNow(false)
                    vt.clearWrites()
                    var chk = 0L
                    for (d in streamDeltas) {
                        asst.appendTextDelta(d)
                        tui.renderNow(false)
                        chk = chk * 31L + vt.getRenderedLines().size
                    }
                    val renderedLines = vt.getRenderedLines().size
                    val bytes = vt.writes.sumOf { it.length.toLong() }
                    val err = if (renderedLines < 420 || bytes <= 0L) 1L else 0L
                    tui.stop()
                    Quad(streamDeltas.size.toLong(), bytes, err, chk)
                } finally {
                    scope.cancel()
                }
            }

            // 2. Fullscreen split workspace (126x36, GRIS_NOCTURNE with bgCanvas): 160 streaming deltas + 140 scroll/render frames
            bench("fullscreen_gris_stream_scroll_300f", label, warmup, runs) {
                InteractiveTheme.applyTheme(PikThemePalettes.GRIS_NOCTURNE)
                runBlocking {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val fs = InMemoryFileSystem("/bench")
                    val history = SessionManager.inMemory("/bench", fs)
                    repeat(15) { i ->
                        history.appendMessage(UserMessage("Turn $i: reviewing Gris v2 fullscreen identity caching").toAgentMessage())
                        history.appendMessage(
                            AssistantMessage(
                                content = listOf(
                                    ThinkingContent("Step $i analyzing layout cache"),
                                    TextContent("Reply $i:\n\n1. First ordered item\n2. Second ordered item\n\n```kotlin\nval v$i = $i\n```"),
                                ),
                                api = KnownApi.FAUX,
                                provider = "openai",
                                model = "gpt-5.4",
                                stopReason = StopReason.STOP,
                            ).toAgentMessage(),
                        )
                    }
                    val session = createAgentSession(
                        CreateAgentSessionOptions(
                            cwd = "/bench",
                            agentDir = "/agent",
                            model = testModel(),
                            noTools = true,
                            enableMcp = false,
                            sessionManager = history,
                            settingsManager = SettingsManager.inMemory(),
                            fs = fs,
                            streamFn = { _, _, _ -> error("unexpected") },
                        ),
                    )
                    val vt = VirtualTerminal(126, 36, isTty = true)
                    val mode = InteractiveMode(
                        session = session,
                        terminal = vt,
                        options = InteractiveModeOptions(
                            tuiMode = TuiMode.FULLSCREEN,
                            connectMcpOnStart = false,
                            inputFeedback = EditorInputFeedbackMode.OFF,
                        ),
                        parentScope = scope,
                    )
                    val job = scope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
                    try {
                        vt.clearWrites()
                        var chk = 0L
                        var err = 0L
                        val sv = mode.scrollView
                        if (sv == null) err++
                        // 160 scroll steps up & down across assistant messages + 140 editor keystrokes/renders on same viewport
                        repeat(80) {
                            sv?.scrollBy(-1)
                            mode.tui.renderNow()
                            chk = chk * 31L + vt.getRenderedLines().size
                        }
                        repeat(80) {
                            sv?.scrollBy(1)
                            mode.tui.renderNow()
                            chk = chk * 31L + vt.getRenderedLines().size
                        }
                        repeat(140) { i ->
                            vt.sendInput(if (i % 2 == 0) "a" else "\u007F")
                            chk = chk * 31L + vt.getRenderedLines().size
                        }
                        val bytes = vt.writes.sumOf { it.length.toLong() }
                        if (bytes <= 0L) err++
                        Quad(300L, bytes, err, chk)
                    } finally {
                        mode.requestExit(0)
                        job.await()
                        session.dispose()
                        scope.cancel()
                    }
                }
            }

            // 3. featheredRule(120) generation + adaptAnsiColorsForSupport across ANSI_256 / ANSI_16 / NONE (6,000 rules = 18,000 degradations)
            bench("ansi_degrade_feathered_rules_18k", label, warmup, runs) {
                InteractiveTheme.applyTheme(PikThemePalettes.GRIS_NOCTURNE)
                val pal = InteractiveTheme.current
                val levels = ThinkingLevel.entries
                var bytes = 0L
                var chk = 0L
                var err = 0L
                repeat(6_000) { i ->
                    val lvl = levels[i % levels.size]
                    val rule = InteractiveTheme.featheredRule(
                        width = 120,
                        peakRgb = InteractiveTheme.chapterRgb(lvl),
                        edgeRgb = pal.ruleEdgeRgb,
                        midRgb = pal.ruleMidRgb,
                        peakRatio = 0.5,
                        bgCode = pal.bgCanvas,
                        peakStrength = 0.72,
                    )
                    val d256 = adaptAnsiColorsForSupport(rule, TerminalColorSupport.ANSI_256)
                    val d16 = adaptAnsiColorsForSupport(rule, TerminalColorSupport.ANSI_16)
                    val dNone = adaptAnsiColorsForSupport(rule, TerminalColorSupport.NONE)
                    if (dev.pik.tui.util.stripAnsi(dNone).length != 120 || "\u001B[38;" in dNone || "\u001B[48;" in dNone) err++
                    bytes += rule.length.toLong() + d256.length.toLong() + d16.length.toLong() + dNone.length.toLong()
                    chk = chk * 31L + d256.length + d16.length + dNone.length
                }
                Quad(18_000L, bytes, err, chk)
            }

            // 4. Kinetic typing burst (115 frames) on GRIS_NOCTURNE split workspace (120x36, FULL feedback)
            bench("kinetic_typing_gris_split_115f", label, warmup, runs) {
                InteractiveTheme.applyTheme(PikThemePalettes.GRIS_NOCTURNE)
                runBlocking {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val fs = InMemoryFileSystem("/bench")
                    val history = SessionManager.inMemory("/bench", fs)
                    repeat(40) { i ->
                        history.appendMessage(UserMessage("Turn $i: reviewing kinetic typing over Gris v2").toAgentMessage())
                        history.appendMessage(
                            AssistantMessage(
                                content = listOf(TextContent("Response $i with `code($i)` and **bold** summary.")),
                                api = KnownApi.FAUX,
                                provider = "openai",
                                model = "gpt-5.4",
                                stopReason = StopReason.STOP,
                            ).toAgentMessage(),
                        )
                    }
                    val session = createAgentSession(
                        CreateAgentSessionOptions(
                            cwd = "/bench",
                            agentDir = "/agent",
                            model = testModel(),
                            noTools = true,
                            enableMcp = false,
                            sessionManager = history,
                            settingsManager = SettingsManager.inMemory(),
                            fs = fs,
                            streamFn = { _, _, _ -> error("unexpected") },
                        ),
                    )
                    var fakeNow = 1_000L
                    val vt = VirtualTerminal(120, 36, isTty = true)
                    val mode = InteractiveMode(
                        session = session,
                        terminal = vt,
                        options = InteractiveModeOptions(
                            tuiMode = TuiMode.FULLSCREEN,
                            connectMcpOnStart = false,
                            inputFeedback = EditorInputFeedbackMode.FULL,
                            nowMs = { fakeNow },
                        ),
                        parentScope = scope,
                    )
                    val job = scope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
                    try {
                        vt.clearWrites()
                        var frames = 0L
                        var err = 0L
                        var chk = 0L
                        val text = "implement bullet fix"
                        for (ch in text) {
                            vt.sendInput(ch.toString())
                            frames++
                            repeat(2) {
                                fakeNow += 16L
                                mode.editor.stepInputFeedback(fakeNow)
                                mode.tui.renderNow()
                                frames++
                            }
                            fakeNow += 16L
                        }
                        if (mode.editor.getText() != text) err++
                        repeat(6) {
                            vt.sendInput("\u007F")
                            frames++
                            repeat(4) {
                                fakeNow += 16L
                                mode.editor.stepInputFeedback(fakeNow)
                                mode.tui.renderNow()
                                frames++
                            }
                        }
                        vt.sendInput("\u0017")
                        frames++
                        repeat(24) {
                            fakeNow += 16L
                            mode.editor.stepInputFeedback(fakeNow)
                            mode.tui.renderNow()
                            frames++
                        }
                        if (mode.editor.isInputFeedbackActive() || mode.editor.activeInputFeedbackParticles() != 0) err++
                        for (ln in vt.getRenderedLines()) chk = chk * 31L + ln.length
                        val bytes = vt.writes.sumOf { it.length.toLong() }
                        val beforeIdle = vt.writes.size
                        repeat(10) {
                            fakeNow += 16L
                            mode.editor.stepInputFeedback(fakeNow)
                            mode.tui.renderNow()
                        }
                        if (vt.writes.size != beforeIdle) err++
                        Quad(frames, bytes, err, chk)
                    } finally {
                        mode.requestExit(0)
                        job.await()
                        session.dispose()
                        scope.cancel()
                    }
                }
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
