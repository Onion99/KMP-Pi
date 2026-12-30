package dev.pik.tui

import dev.pik.tui.components.Editor
import dev.pik.tui.components.Markdown
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.AutocompleteItem
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.SlashCommand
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

    @Test
    fun editorSerializesConcurrentAsyncAutocompleteAndRenderingWithoutDeadlock() {
        val term = VirtualTerminal(columns = 90, rows = 28)
        val tui = TUI(terminal = term, mode = TuiMode.REGULAR)
        val editor = Editor(tui = tui)
        editor.setAutocompleteProvider(
            CombinedAutocompleteProvider(
                commandsProvider = {
                    listOf(
                        SlashCommand("help", "Help"),
                        SlashCommand("model", "Switch model") { prefix ->
                            listOf("openai/gpt-5", "anthropic/claude-sonnet-4-5", "google/gemini-2.5-pro")
                                .filter { prefix.isBlank() || prefix in it }
                                .map { AutocompleteItem(it, it) }
                        },
                        SlashCommand("mcp", "MCP status"),
                    )
                },
            ),
        )
        tui.addChild(editor)
        tui.setFocus(editor)
        tui.start()

        val threads = 6
        val opsPerThread = 120
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        try {
            for (tid in 0 until threads) {
                pool.submit {
                    try {
                        for (op in 0 until opsPerThread) {
                            when (op % 5) {
                                0 -> term.sendInput("/m")
                                1 -> editor.triggerAutocomplete(force = true)
                                2 -> tui.renderNow()
                                3 -> editor.closeAutocomplete()
                                4 -> term.sendInput("\u007F")
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(20, TimeUnit.SECONDS), "Concurrent Editor autocomplete/render timed out (possible deadlock)")
            assertNull(failure.get(), "Unexpected concurrent Editor failure: ${failure.get()}")
        } finally {
            pool.shutdownNow()
            tui.stop()
        }
    }
}
