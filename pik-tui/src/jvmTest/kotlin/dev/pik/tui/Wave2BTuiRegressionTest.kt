package dev.pik.tui

import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Container
import dev.pik.tui.core.LayoutFrameCache
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.StackEntry
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrameCached
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave2BTuiRegressionTest {
    @Test
    fun `markdown incremental table streaming matches one-shot render across column widening and closing`() {
        val chunks = buildList {
            add("| A | B | C |\n")
            add("| --- | --- | --- |\n")
            for (i in 0 until 120) {
                // Widens columns at 10, 100, and adds inline formatting on select rows
                val cellB = if (i % 15 == 0) "**bold_$i**" else "val_${i * 11}"
                add("| row_$i | $cellB | `c$i` |\n")
            }
            add("\nTrailing paragraph after table.\n")
        }
        val streamed = Markdown("", paddingX = 1, paddingY = 0, theme = MarkdownTheme())
        val sb = StringBuilder()
        for (c in chunks) {
            streamed.appendText(c)
            sb.append(c)
            val got = streamed.render(80).toList()
            val expected = Markdown(sb.toString(), paddingX = 1, paddingY = 0, theme = MarkdownTheme()).render(80).toList()
            assertEquals(expected, got, "Mismatch after appending: ${c.trim()}")
        }
    }

    @Test
    fun `markdown incremental blockquote streaming matches one-shot render including unclosed inline markers`() {
        val chunks = listOf(
            "> First plain line\n",
            "> Second line with **bold** and `code`\n",
            "> Third plain line\n",
            "> Line with unclosed **bold across\n",
            "> newline close**\n",
            "\nAfter quote.\n",
        )
        val streamed = Markdown("", paddingX = 1, paddingY = 0, theme = MarkdownTheme())
        val sb = StringBuilder()
        for (c in chunks) {
            streamed.appendText(c)
            sb.append(c)
            val got = streamed.render(72).toList()
            val expected = Markdown(sb.toString(), paddingX = 1, paddingY = 0, theme = MarkdownTheme()).render(72).toList()
            assertEquals(expected, got, "Blockquote mismatch after: ${c.trim()}")
        }
    }

    @Test
    fun `layout sibling-aware lazy viewport matches exact container render with prefix and suffix siblings`() {
        val hist = ScrollHistory()
        val exactContainer = Container()
        val banner = Text("Header banner line 1\nHeader banner line 2")
        val footer = Text("Loop footer status")
        exactContainer.addChild(banner)
        repeat(200) { i ->
            val t = Text("Entry #$i line")
            hist.addChild(t)
            exactContainer.addChild(t)
        }
        exactContainer.addChild(footer)

        val lazyContainer = Container().apply {
            addChild(banner)
            addChild(hist)
            addChild(footer)
        }
        val lazySv = ScrollView(lazyContainer)
        val exactSv = ScrollView(exactContainer)
        val lazyRoot = VStack(mutableListOf(StackEntry(lazySv, grow = 1.0)))
        val exactRoot = VStack(mutableListOf(StackEntry(exactSv, grow = 1.0)))

        val lazyCache = LayoutFrameCache()
        val exactCache = LayoutFrameCache()

        // Tail anchored
        val f1Lazy = renderLayoutFrameCached(lazyRoot, 60, 20, lazyCache)
        val f1Exact = renderLayoutFrameCached(exactRoot, 60, 20, exactCache)
        assertEquals(f1Exact.lines, f1Lazy.lines)

        // Scroll to top
        lazySv.scrollToStart()
        exactSv.scrollToStart()
        val f2Lazy = renderLayoutFrameCached(lazyRoot, 60, 20, lazyCache)
        val f2Exact = renderLayoutFrameCached(exactRoot, 60, 20, exactCache)
        assertEquals(f2Exact.lines, f2Lazy.lines)
    }

    @Test
    fun `regular mode hardware cursor overlay toggle renders cleanly without corrupting buffer`() {
        val term = VirtualTerminal(60, 12)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        tui.showHardwareCursor = true
        repeat(40) { i -> tui.addChild(Text("Line $i")) }
        tui.start()
        val before = term.getRenderedLines().toList()
        val h = tui.showOverlay(Text("Modal"), OverlayOptions(width = 20))
        tui.renderNow()
        assertTrue(term.getRenderedLines().any { "Modal" in it })
        h.hide()
        tui.renderNow()
        assertEquals(before, term.getRenderedLines().toList())
        tui.stop()
    }
}
