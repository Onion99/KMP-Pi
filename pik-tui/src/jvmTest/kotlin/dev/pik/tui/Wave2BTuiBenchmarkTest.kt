package dev.pik.tui

import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.LayoutFrameCache
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.StackEntry
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrameCached
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2B `:pik-tui` optimizations (Axis 2).
 * Run with `-Dpi.wave2b.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2BTuiBenchmarkTest {
    private data class WorkResult(val workCount: Long, val errors: Long, val checksum: Long)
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

    private fun bench(name: String, label: String, warmup: Int = 1, runs: Int = 5, block: () -> WorkResult) {
        val tb = ManagementFactory.getThreadMXBean()
        if (tb.isThreadCpuTimeSupported && !tb.isThreadCpuTimeEnabled) runCatching { tb.isThreadCpuTimeEnabled = true }
        var bh = 0L
        repeat(warmup) { bh = bh * 31L + block().checksum }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()
            val r = block()
            val t1 = System.nanoTime()
            val cpu1 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + r.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = r.workCount,
                errors = r.errors,
                checksum = r.checksum,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val errs = samples.sumOf { it.errors }
        val gcs = samples.sumOf { it.gcCount }
        println(
            String.format(
                Locale.US,
                "W2B_TUI|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    private class CountingMessageComponent(private val idx: Int) : Component {
        var renderCalls: Int = 0
        private val line1 = "Message #$idx: The quick brown fox jumps over the lazy dog in KMP TUI scroll history"
        private val line2 = "  detail payload for message #$idx with realistic terminal wrapping width content here"
        override fun invalidate() {}
        override fun render(width: Int): List<String> {
            renderCalls++
            return listOf(line1, line2)
        }
    }

    @Test
    fun runWave2BTuiBenchmarks() {
        if (System.getenv("PIK_WAVE2B_BENCH") != "true" && System.getProperty("pik.wave2b.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. ScrollHistory.tailViewport after adding 2,000 entries (exactValid=true lazy bypass)
        run {
            bench("tui_w2b_scrollhistory_add_2000_tail", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(10) {
                    val hist = ScrollHistory()
                    val comps = ArrayList<CountingMessageComponent>(2_000)
                    repeat(2_000) { i ->
                        val c = CountingMessageComponent(i)
                        comps.add(c)
                        hist.addChild(c)
                    }
                    val slice = hist.tailViewport(width = 100, linesFromBottom = 0, viewportHeight = 40)
                    if (slice.lines.size != 40 || !slice.lines.last().contains("#1999")) errs++
                    chk = chk * 31L + slice.lines.last().hashCode()
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }

        // 2. Layout sibling-aware lazy viewport: Container(banner, ScrollHistory(2000), loopStatus) across 20 resizes
        run {
            val hist = ScrollHistory()
            repeat(2_000) { i ->
                hist.addChild(Text("History turn #$i: realistic assistant markdown output line wrapping across terminal columns cleanly."))
            }
            val banner = Text("Welcome to pik Loop Studio")
            val loopStatus = Text("[loop] track=main step=perf-coder RUNNING")
            val container = Container().apply {
                addChild(banner)
                addChild(hist)
                addChild(loopStatus)
            }
            val scrollView = ScrollView(container)
            val root = VStack(mutableListOf(StackEntry(scrollView, grow = 1.0)))
            val cache = LayoutFrameCache()

            bench("tui_w2b_layout_siblings_resize_20x2000", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(20) { r ->
                    val w = if (r % 2 == 0) 100 else 104
                    val frame = renderLayoutFrameCached(root, width = w, height = 40, cache = cache)
                    if (frame.lines.size != 40) errs++
                    chk = chk * 31L + frame.lines.last().hashCode()
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }

        // 3. TUI REGULAR mode with showHardwareCursor=true toggling a capturing overlay over 4,000 child lines
        run {
            val term = VirtualTerminal(100, 40)
            val tui = TUI(term, mode = TuiMode.REGULAR)
            tui.showHardwareCursor = true
            repeat(2_000) { i ->
                tui.addChild(Text("Turn #$i: historical conversation line rendered into REGULAR scrollback buffer."))
            }
            tui.addChild(Text("Prompt> typing here"))
            tui.start()
            val modal = Text("Modal overlay content")

            bench("tui_w2b_regular_hwcursor_overlay_20x2000", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(20) {
                    val h = tui.showOverlay(modal, OverlayOptions(width = 40))
                    tui.renderNow()
                    h.hide()
                    tui.renderNow()
                    val rendered = term.getRenderedLines()
                    if (rendered.isEmpty()) errs++
                    chk = chk * 31L + rendered.size
                    work += 2
                }
                WorkResult(work, errs, chk)
            }
            tui.stop()
        }

        // 4. Markdown streaming a 150-row table & 200-line blockquote incrementally (1 line per frame)
        run {
            val tableRows = buildList(152) {
                add("| ColA | ColB | ColC | Status |\n")
                add("| --- | --- | --- | --- |\n")
                repeat(150) { i ->
                    add("| item_$i | value_${i * 7} | metric_${i % 13} | OK |\n")
                }
            }
            bench("tui_w2b_markdown_table_stream_150", label, warmup = 1, runs = 5) {
                val md = Markdown("", paddingX = 1, paddingY = 0, theme = MarkdownTheme())
                var work = 0L
                var errs = 0L
                var chk = 0L
                for (row in tableRows) {
                    md.appendText(row)
                    val lines = md.render(100)
                    if (lines.isEmpty()) errs++
                    chk = chk * 31L + lines.size
                    work++
                }
                WorkResult(work, errs, chk)
            }

            val quoteLines = List(200) { i -> "> Blockquote line #$i discussing architectural invariants and performance tradeoffs.\n" }
            bench("tui_w2b_markdown_blockquote_stream_200", label, warmup = 1, runs = 5) {
                val md = Markdown("", paddingX = 1, paddingY = 0, theme = MarkdownTheme())
                var work = 0L
                var errs = 0L
                var chk = 0L
                for (line in quoteLines) {
                    md.appendText(line)
                    val lines = md.render(100)
                    if (lines.isEmpty()) errs++
                    chk = chk * 31L + lines.size
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }
    }
}
