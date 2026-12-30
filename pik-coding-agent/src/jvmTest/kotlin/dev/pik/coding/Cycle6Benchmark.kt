package dev.pik.coding

import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.coding.modes.interactive.CommandPaletteComponent
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.PaletteCategory
import dev.pik.coding.modes.interactive.PaletteEntry
import dev.pik.tui.components.HStack
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TextSelection
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.util.AnsiColors
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 6 optimizations:
 * 1) `markdown_stream_1k_paragraph_inc` vs `markdown_stream_1k_paragraph_fresh`:
 *    1,000-token single streaming paragraph (plain + inline code + bold + CJK) at width 100,
 *    with exact output parity assertion against fresh full `Markdown(full).render(100)`.
 * 2) `markdown_stream_2500_blocks`: 2,500 streamed lines across headings/lists/quotes/paragraphs
 *    exercising append-only O(1) `GrowingChunkedPrefix` + zero-Regex block classifiers.
 * 3) `command_palette_500_filter_200f`: `CommandPaletteComponent` over 500 entries typing/filtering/navigating.
 * 4) `model_selector_500_effort_200f`: `ModelSelectorModal` over 500 models with effort slider + scope sweeps.
 * 5) `tui_fullscreen_split_overlay_60f`: 126x32 `HStack` split workspace (1,500-entry `ScrollHistory` + Inspector)
 *    with centered overlay modal navigating 60 frames (`LayoutFrameCache` + `compositeTuiLineCached`).
 * 6) `tui_selection_highlight_extract_500f`: ANSI-preserving fullscreen drag-selection highlight + plain text
 *    extraction across 500 frames.
 * 7) `kitty_negotiator_steady_50k`: `KittyProtocolNegotiator.handleInput` steady-state passthrough overhead.
 */
object Cycle6Benchmark {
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

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> Triple<Long, Long, Long>,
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
        val last = samples.last()
        println(
            String.format(
                Locale.US,
                "CYCLE6_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, last.workCount, totalErr, last.checksum,
            ),
        )
        if (bh == Long.MIN_VALUE) println("bh=$bh")
    }

    private fun benchAlternating(
        nameA: String,
        nameB: String,
        label: String,
        warmup: Int,
        runs: Int,
        blockA: () -> Triple<Long, Long, Long>,
        blockB: () -> Triple<Long, Long, Long>,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            bh = bh * 31L + blockA().third
            bh = bh * 31L + blockB().third
        }
        val samplesA = ArrayList<Sample>(runs)
        val samplesB = ArrayList<Sample>(runs)
        fun sampleOnce(block: () -> Triple<Long, Long, Long>): Sample {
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
            return Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = work,
                errors = err,
                checksum = chk,
            )
        }
        repeat(runs) { i ->
            if (i % 2 == 0) {
                samplesA += sampleOnce(blockA)
                samplesB += sampleOnce(blockB)
            } else {
                samplesB += sampleOnce(blockB)
                samplesA += sampleOnce(blockA)
            }
        }
        fun report(name: String, samples: List<Sample>) {
            val sorted = samples.map { it.wallMs }.sorted()
            val medianWall = sorted[sorted.size / 2]
            val minWall = sorted.first()
            val maxWall = sorted.last()
            val medianCpu = samples.map { it.cpuMs }.sorted()[samples.size / 2]
            val medianAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
            val totalGc = samples.sumOf { it.gcCount }
            val totalErr = samples.sumOf { it.errors }
            val last = samples.last()
            println(
                String.format(
                    Locale.US,
                    "CYCLE6_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d",
                    name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, last.workCount, totalErr, last.checksum,
                ),
            )
        }
        report(nameA, samplesA)
        report(nameB, samplesB)
        if (bh == Long.MIN_VALUE) println("bh=$bh")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrElse(0) { "cycle6" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()

        val mdTheme = MarkdownTheme()

        // 1. Streaming 1,000-token single paragraph: incremental appendText vs full re-parse reference (alternated)
        run {
            val deltas = List(1_000) { i ->
                when (i % 7) {
                    0 -> "token_$i "
                    1 -> "`code_$i` "
                    2 -> "**bold_$i** "
                    3 -> "中文片段$i "
                    4 -> "streaming_delta_$i, "
                    5 -> "*em_$i* "
                    else -> "analysis_step_$i. "
                }
            }
            val fullText = deltas.joinToString("")
            val expectedFinal = Markdown(fullText, 1, 0, mdTheme, null).render(100)

            benchAlternating(
                nameA = "markdown_stream_1k_paragraph_inc",
                nameB = "markdown_stream_1k_paragraph_fresh",
                label = label,
                warmup = warmup,
                runs = runs,
                blockA = {
                    val md = Markdown("", 1, 0, mdTheme, null)
                    var chk = 0L
                    var last: List<String> = emptyList()
                    for (d in deltas) {
                        md.appendText(d)
                        last = md.render(100)
                        chk = chk * 31L + last.size
                    }
                    val err = if (last == expectedFinal) 0L else 1L
                    Triple(deltas.size.toLong(), err, chk)
                },
                blockB = {
                    val md = Markdown("", 1, 0, mdTheme, null)
                    val sb = StringBuilder(fullText.length)
                    var chk = 0L
                    var last: List<String> = emptyList()
                    for (d in deltas) {
                        sb.append(d)
                        md.setText(sb.toString())
                        last = md.render(100)
                        chk = chk * 31L + last.size
                    }
                    val err = if (last == expectedFinal) 0L else 1L
                    Triple(deltas.size.toLong(), err, chk)
                },
            )
        }

        // 2. Streaming 2,500 lines of mixed Markdown blocks (O(1) GrowingChunkedPrefix + zero-Regex classifiers)
        run {
            val deltas = List(2_500) { i ->
                when (i % 6) {
                    0 -> "## Section $i\n\n"
                    1 -> "- Bullet item $i with `inline_$i` and **emphasis**\n"
                    2 -> "> Quoted note $i explaining multiplatform optimization\n\n"
                    3 -> "${i + 1}. Ordered step $i for verification\n"
                    4 -> "---\n\n"
                    else -> "Regular paragraph sentence $i verifying append-only prefix caching.\n\n"
                }
            }
            val fullText = deltas.joinToString("")
            val expectedFinal = Markdown(fullText, 1, 0, mdTheme, null).render(100)

            bench("markdown_stream_2500_blocks", label, warmup, runs) {
                val md = Markdown("", 1, 0, mdTheme, null)
                var chk = 0L
                var last: List<String> = emptyList()
                for (d in deltas) {
                    md.appendText(d)
                    last = md.render(100)
                    chk = chk * 31L + last.size
                }
                val err = if (last == expectedFinal) 0L else 1L
                Triple(deltas.size.toLong(), err, chk)
            }
        }

        // 3. CommandPaletteComponent 500 entries x 200 keystroke/filter/render frames
        run {
            val categories = PaletteCategory.entries
            val entries = List(500) { i ->
                PaletteEntry(
                    category = categories[i % categories.size],
                    label = "Action / Model Entry #$i",
                    meta = if (i == 0) "current · ready" else "provider-${i % 8} · 200k",
                    keywords = "provider_${i % 8} tag_${i % 17} fuzzy_$i",
                    onExecute = {},
                )
            }
            bench("command_palette_500_filter_200f", label, warmup, runs) {
                val palette = CommandPaletteComponent(
                    entries = entries,
                    maxVisible = 10,
                    onClose = {},
                )
                var chk = 0L
                var err = 0L
                val widths = intArrayOf(64, 80, 96)
                repeat(200) { f ->
                    when (f % 8) {
                        0 -> palette.handleInput("m")
                        1 -> palette.handleInput("o")
                        2 -> palette.handleInput("d")
                        3 -> palette.handleInput("\u001B[B")
                        4 -> palette.handleInput("\t")
                        5 -> palette.handleInput("\u001B[B")
                        6 -> palette.handleInput("\u007F")
                        else -> palette.handleInput("\u0015")
                    }
                    val lines = palette.render(widths[f % widths.size])
                    if (lines.size < 4) err++
                    chk = chk * 31L + lines.size + lines.first().length
                }
                Triple(200L, err, chk)
            }
        }

        // 4. ModelSelectorModal 500 models x 200 effort/filter frames
        run {
            val items = List(500) { i ->
                val (prov, id, api, reasoning) = when (i % 4) {
                    0 -> listOf("openai", "gpt-6.2-sol-$i", KnownApi.OPENAI_RESPONSES, true)
                    1 -> listOf("anthropic", "claude-opus-4-6-$i", KnownApi.ANTHROPIC_MESSAGES, true)
                    2 -> listOf("google", "gemini-2.5-pro-$i", KnownApi.GOOGLE_GENERATIVE_AI, true)
                    else -> listOf("openai", "gpt-4.1-std-$i", KnownApi.OPENAI_RESPONSES, false)
                }
                ModelSelectorItem(
                    model = Model(
                        id = id as String,
                        name = "Model $id",
                        api = api as String,
                        provider = prov as String,
                        baseUrl = "https://bench.local",
                        reasoning = reasoning as Boolean,
                        contextWindow = 200_000,
                        maxTokens = 64_000,
                    ),
                    isCurrent = i == 0,
                    isDefault = i == 1,
                    isAvailable = i % 2 == 0,
                )
            }
            bench("model_selector_500_effort_200f", label, warmup, runs) {
                val modal = ModelSelectorModal(
                    items = items,
                    initialEffort = ThinkingLevel.MEDIUM,
                    maxVisibleProvider = { 8 },
                    onApply = { _, _ -> },
                    onSaveDefault = { _, _ -> },
                    onCancel = {},
                )
                var chk = 0L
                var err = 0L
                repeat(200) { f ->
                    when (f % 10) {
                        0 -> modal.handleInput("o")
                        1 -> modal.handleInput("p")
                        2 -> modal.handleInput("u")
                        3 -> modal.handleInput("s")
                        4 -> modal.handleInput("\u001B[C")
                        5 -> modal.handleInput("\u001B[D")
                        6 -> modal.handleInput("\u001B[B")
                        7 -> modal.handleInput("\t")
                        8 -> modal.handleInput("\u001B[Z")
                        else -> modal.handleInput("\u0015")
                    }
                    val lines = modal.render(80)
                    if (lines.size < 6) err++
                    chk = chk * 31L + lines.size + lines.last().length
                }
                Triple(200L, err, chk)
            }
        }

        // 5. Fullscreen split workspace (HStack: 1,500-entry ScrollHistory + Inspector) + overlay modal nav x 60 frames
        run {
            val terminal = VirtualTerminal(columns = 126, rows = 32)
            val tui = TUI(terminal, mode = TuiMode.FULLSCREEN)
            val history = ScrollHistory()
            repeat(1_500) { i ->
                history.addChild(Text("Turn #$i: Split workspace conversation line with status and code tokens.", paddingX = 1, paddingY = 0))
            }
            val leftPane = VStack().apply {
                add(Text("Pi Header · gpt-5 · medium · split workspace", paddingX = 1, paddingY = 0), basis = 1, grow = 0.0, shrink = 0.0)
                add(ScrollView(history, follow = ScrollFollow.END), grow = 1.0, shrink = 1.0)
                add(Text("> composer ready", paddingX = 1, paddingY = 0), basis = 1, grow = 0.0, shrink = 0.0)
            }
            val inspector = object : Component {
                private var cachedW = -1
                private var cached: List<String> = emptyList()
                override fun render(width: Int): List<String> {
                    if (cachedW == width) return cached
                    cachedW = width
                    cached = List(32) { row -> "│ Inspector row $row · MCP ok · tokens 12.4k".take(width) }
                    return cached
                }
            }
            val root = HStack().apply {
                add(leftPane, grow = 1.0, shrink = 1.0)
                add(inspector, basis = 34, grow = 0.0, shrink = 0.0)
            }
            var selectedIdx = 0
            val modal = object : Component {
                override fun render(width: Int): List<String> = List(14) { row ->
                    val prefix = if (row == selectedIdx) "→" else " "
                    "$prefix Command #$row — Split workspace overlay item".take(width)
                }
            }
            tui.setLayoutRoot(root)
            tui.showOverlay(modal, OverlayOptions(widthPercent = 58, maxHeight = 16))
            tui.start()
            tui.renderNow(force = true)

            bench("tui_fullscreen_split_overlay_60f", label, warmup, runs) {
                var chk = 0L
                repeat(60) { step ->
                    selectedIdx = step % 14
                    tui.renderNow()
                    chk = chk * 31L + terminal.writes.size
                }
                Triple(60L, 0L, chk)
            }
            tui.stop()
        }

        // 6. Fullscreen ANSI-preserving drag selection highlight + plain text extraction across 500 frames
        run {
            val terminal = VirtualTerminal(columns = 120, rows = 32)
            val tui = TUI(terminal, mode = TuiMode.FULLSCREEN)
            val styledBody = object : Component {
                private val lines = List(32) { r ->
                    val tag = AnsiColors.style("[row-$r]", fg = AnsiColors.fg256(51))
                    val hi = AnsiColors.bold("alpha_beta_gamma")
                    val cjk = AnsiColors.style("中文选区测试", fg = AnsiColors.fg256(220))
                    "$tag $hi $cjk — tail content #$r with trailing spaces"
                }
                override fun render(width: Int): List<String> = lines
            }
            tui.setLayoutRoot(styledBody)
            tui.start()
            tui.renderNow(force = true)

            bench("tui_selection_highlight_extract_500f", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                repeat(500) { f ->
                    val startRow = f % 20
                    val endRow = startRow + 4
                    val startCol = 2 + (f % 8)
                    val endCol = 32 + (f % 16)
                    tui.setSelection(TextSelection(startRow, startCol, endRow, endCol, minCol = 0, maxCol = 85))
                    tui.renderNow()
                    val text = tui.extractSelectedText()
                    if (text.isEmpty() || "\u001B[" in text) err++
                    chk = chk * 31L + text.length
                }
                tui.clearSelection()
                Triple(500L, err, chk)
            }
            tui.stop()
        }

        // 7. KittyProtocolNegotiator steady-state passthrough across 50,000 events
        run {
            val neg = KittyProtocolNegotiator()
            neg.beginProbe {}
            neg.handleInput("\u001B[?1u") {}
            neg.handleInput("\u001B[?62;22c") {}
            val events = arrayOf("a", "b", "\r", "\u001B[A", "\u001B[99;5u", "\u001B[<0;12;8M")
            bench("kitty_negotiator_steady_50k", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                repeat(50_000) { i ->
                    val consumed = neg.handleInput(events[i % events.size]) {}
                    if (consumed) err++
                    chk = chk * 31L + (if (consumed) 1L else 0L)
                }
                Triple(50_000L, err, chk)
            }
        }
    }
}
