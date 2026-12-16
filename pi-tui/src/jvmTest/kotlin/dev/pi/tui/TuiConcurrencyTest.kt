package dev.pi.tui

import dev.pi.tui.components.Editor
import dev.pi.tui.components.Markdown
import dev.pi.tui.core.TUI
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TuiConcurrencyTest {

    @Test
    fun tuiSerializesConcurrentInputRenderAndMarkdownUpdates() {
        val term = VirtualTerminal(columns = 90, rows = 28)
        val tui = TUI(terminal = term, mode = TuiMode.REGULAR)
        val md = Markdown(paddingX = 1)
        val editor = Editor()
        tui.addChild(md)
        tui.addChild(editor)
        tui.setFocus(editor)
        tui.start()

        val threads = 6
        val opsPerThread = 150
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        try {
            for (tid in 0 until threads) {
                pool.submit {
                    try {
                        for (op in 0 until opsPerThread) {
                            when (op % 4) {
                                0 -> md.setText("## Thread $tid Op $op\n\nParagraph with **bold** and `code`.")
                                1 -> tui.renderNow()
                                2 -> tui.requestRender(force = (op % 15 == 0))
                                3 -> term.sendInput(if (op % 7 == 0) "\u007F" else "x")
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(20, TimeUnit.SECONDS), "Concurrent TUI worker threads timed out")
            assertNull(failure.get(), "Unexpected concurrent TUI failure: ${failure.get()}")
        } finally {
            pool.shutdownNow()
            tui.stop()
        }
    }
}
