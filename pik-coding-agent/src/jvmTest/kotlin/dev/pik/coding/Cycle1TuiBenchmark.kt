package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.FilterableSelectModal
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ToolExecutionComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.SelectItem
import dev.pik.tui.components.Text
import dev.pik.tui.core.OverlayAnchor
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 1 TUI performance axes.
 * Measures wall time, CPU time, thread allocation, GC, work count, and error count.
 */
object Cycle1TuiBenchmark {
    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val workCount: Long,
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

    private fun gcCount(): Long = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private inline fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        crossinline block: () -> Triple<Long, Long, Long>, // (workCount, errors, checksum)
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            val r = block()
            bh = bh * 31L + r.third
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val (work, err, chk) = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + chk
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = work,
                errors = err,
                checksum = chk,
            )
        }
        val sorted = samples.map { it.wallMs }.sorted()
        val medianWall = sorted[sorted.size / 2]
        val minWall = sorted.first()
        val maxWall = sorted.last()
        val medianCpu = samples.map { it.cpuMs }.sorted()[samples.size / 2]
        val medianAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
        val totalGc = samples.sumOf { it.gcCount }
        val totalErr = samples.sumOf { it.errors }
        val work = samples.last().workCount
        println(
            String.format(
                Locale.US,
                "CYCLE1_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, work, totalErr, bh,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val label = args.getOrElse(0) { "baseline" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)

            // 1. ScrollHistory 4,000-message resize + Ctrl+B split toggle + theme switch (40 frames)
            val model = Model(
                id = "gpt-5.4",
                name = "gpt-5.4",
                api = KnownApi.FAUX,
                provider = "openai",
                baseUrl = "https://faux.local",
                reasoning = true,
                contextWindow = 128_000,
                maxTokens = 8192,
            )
            val fs = InMemoryFileSystem("/bench")
            val history = SessionManager.inMemory("/bench", fs)
            repeat(3_980) { i ->
                history.appendMessage(UserMessage("turn-$i: checking scrollback layout & width wrapping 中文 $i").toAgentMessage())
            }
            repeat(20) { i ->
                history.appendMessage(
                    AssistantMessage(
                        content = listOf(
                            ThinkingContent("Step $i: inspecting cache invariants"),
                            TextContent("## Reply $i\n\n```kotlin\nfun work$i(x: Int) = x * $i\n```\n\n- Bullet $i"),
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
                    model = model,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = history,
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val vt = VirtualTerminal(columns = 126, rows = 36, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = benchScope,
            )
            val modeJob = benchScope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            try {
                val widths = intArrayOf(126, 96, 118, 84, 132, 100)
                bench("scroll_history_4k_resize_split_40f", label, warmup, runs) {
                    var err = 0L
                    var chk = 0L
                    repeat(40) { step ->
                        if (step % 4 == 0) vt.sendInput("\u0002") // Ctrl+B split toggle
                        if (step % 10 == 0) {
                            InteractiveTheme.applyTheme(if ((step / 10) % 2 == 0) PikThemePalettes.LIGHT else PikThemePalettes.DARK)
                        }
                        vt.resize(widths[step % widths.size], 36)
                        mode.tui.renderNow()
                        val lines = vt.getRenderedLines()
                        if (lines.size > 36 || lines.isEmpty()) err++
                        chk = chk * 31L + lines.size + lines.last().length
                    }
                    InteractiveTheme.applyTheme(PikThemePalettes.DARK)
                    Triple(40L, err, chk)
                }

                // 5. Editor 50KB draft typing 300 chars inside InteractiveMode
                val draft50k = (1..800).joinToString("\n") { i ->
                    "line-$i: const val sampleValue$i = \"payload-draft-content-0123456789abcdef\""
                }
                bench("editor_50kb_draft_typing_300k", label, warmup, runs) {
                    var err = 0L
                    var chk = 0L
                    mode.editor.setText(draft50k)
                    repeat(300) { i ->
                        val ch = ('a' + (i % 26)).toString()
                        mode.editor.handleInput(ch)
                        val rendered = mode.editor.render(100)
                        if (rendered.isEmpty()) err++
                        chk = chk * 31L + rendered.size + rendered[1].length
                    }
                    if (mode.editor.getText().length != draft50k.length + 300) err++
                    mode.editor.clear()
                    Triple(300L, err, chk)
                }
            } finally {
                mode.requestExit()
                modeJob.await()
                session.dispose()
                benchScope.cancel()
            }

            // 2. Streaming 600-line Kotlin code block through AssistantMessageComponent + Markdown + Dark SyntaxTheme
            val codeDeltas = buildList<String>(602) {
                add("## Implementation\n\n```kotlin\n")
                for (i in 1..600) {
                    add("public fun computeMetric$i(input: Int, label: String = \"item-$i\"): Long = (input * $i).toLong() // step $i\n")
                }
                add("```\n")
            }
            bench("assistant_md_stream_600_code_lines", label, warmup, runs) {
                var err = 0L
                var chk = 0L
                val comp = AssistantMessageComponent(
                    AssistantMessage(
                        content = emptyList(),
                        api = KnownApi.FAUX,
                        provider = "openai",
                        model = "gpt-5.4",
                    ),
                    showThinking = true,
                )
                var lastSize = 0
                for (d in codeDeltas) {
                    comp.appendTextDelta(d)
                    val lines = comp.render(100)
                    lastSize = lines.size
                    chk = chk * 31L + lastSize + lines[lastSize - 1].length
                }
                if (lastSize < 600) err++
                Triple(codeDeltas.size.toLong(), err, chk)
            }

            // 3. TUI REGULAR mode overlay open + 50 keystrokes + close over 10,000-line transcript
            val histChildren = List(500) { idx ->
                Text((1..20).joinToString("\n") { j -> "history-block-$idx-row-$j: transcript line 0123456789abcdef" })
            }
            val modalItems = List(200) { idx -> SelectItem("id-$idx", "Option Item $idx", "Description for item $idx") }
            bench("tui_regular_overlay_10k_lines_50k", label, warmup, runs) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var err = 0L
                var chk = 0L
                try {
                    val regVt = VirtualTerminal(100, 30, isTty = true)
                    val tui = TUI(regVt, TuiMode.REGULAR, false, scope)
                    for (c in histChildren) tui.addChild(c)
                    tui.start()
                    tui.renderNow()
                    val modal = FilterableSelectModal(
                        items = modalItems,
                        onSelect = {},
                        onCancel = {},
                    )
                    val handle = tui.showOverlay(modal, OverlayOptions(widthPercent = 80, anchor = OverlayAnchor.CENTER))
                    tui.renderNow()
                    repeat(50) { k ->
                        when (k % 5) {
                            0 -> regVt.sendText("i")
                            1 -> regVt.sendText("t")
                            2 -> regVt.sendInput("\u001B[B")
                            3 -> regVt.sendInput("\u007F")
                            else -> regVt.sendInput("\u007F")
                        }
                        val rendered = regVt.getRenderedLines()
                        if (rendered.size < 10_000) err++
                        chk = chk * 31L + rendered.size + rendered.last().length
                    }
                    handle.hide()
                    tui.renderNow()
                    tui.stop()
                    Triple(52L, err, chk)
                } finally {
                    scope.cancel()
                }
            }

            // 4. ToolExecutionComponent 1,000-line Kotlin read output receiving 100 spinner ticks
            val ktFile1000 = (1..1_000).joinToString("\n") { i ->
                "private fun handler$i(req: Request, idx: Int = $i): Response = Response(status = 200, body = \"ok-$i\") // comment"
            }
            bench("tool_spinner_1000_line_read_100t", label, warmup, runs) {
                var err = 0L
                var chk = 0L
                val comp = ToolExecutionComponent(
                    toolCallId = "tc-1",
                    toolName = "read",
                    args = buildJsonObject { put("path", "src/Service.kt") },
                    expanded = true,
                )
                comp.updatePartial(AgentToolResult(listOf(TextContent(ktFile1000))))
                val glyphs = arrayOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
                repeat(100) { tick ->
                    comp.setSpinner(glyphs[tick % glyphs.size], "${tick / 10}.${tick % 10}s")
                    val lines = comp.render(100)
                    if (lines.size < 1_000) err++
                    chk = chk * 31L + lines.size + lines[0].length
                }
                Triple(100L, err, chk)
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
