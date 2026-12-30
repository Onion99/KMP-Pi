package dev.pik.tui

import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.InputListenerResult
import dev.pik.tui.core.OverlayAnchor
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TUI
import dev.pik.tui.core.Terminal
import dev.pik.tui.core.TuiMode
import dev.pik.tui.util.TerminalColorSupport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Minimal real-TTY (non-VirtualTerminal) emulator tracking screen cells across CSI cursor/erase
 * sequences so real-terminal diff bugs hidden by VirtualTerminal's snapshot branch are caught.
 */
private class RecordingRealTerminal(
    override var columns: Int = 60,
    override var rows: Int = 14,
) : Terminal {
    override val isTty: Boolean = true
    override val colorSupport: TerminalColorSupport = TerminalColorSupport.TRUECOLOR

    private var onInputCb: ((String) -> Unit)? = null
    private val grid: Array<CharArray> = Array(rows) { CharArray(columns) { ' ' } }
    private var curRow = 0
    private var curCol = 0

    val writes = CopyOnWriteArrayList<String>()
    val events = CopyOnWriteArrayList<String>()
    var onWriteHook: ((String) -> Unit)? = null

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        onInputCb = onInput
    }

    override fun stop() {
        events.add("stop")
        onInputCb = null
    }

    override fun write(data: String) {
        onWriteHook?.invoke(data)
        writes.add(data)
        events.add("write:$data")
        applyAnsi(data)
    }

    override fun showCursor() {
        events.add("showCursor")
        writes.add("\u001B[?25h")
    }

    fun sendInput(data: String) {
        onInputCb?.invoke(data)
    }

    @Synchronized
    fun screenText(): String = grid.joinToString("\n") { String(it).trimEnd() }

    @Synchronized
    private fun applyAnsi(data: String) {
        var i = 0
        val n = data.length
        while (i < n) {
            val c = data[i]
            if (c == '\u001B' && i + 1 < n) {
                when (data[i + 1]) {
                    '[' -> {
                        var j = i + 2
                        while (j < n && data[j].code !in 0x40..0x7E) j++
                        if (j >= n) break
                        val params = data.substring(i + 2, j)
                        val cmd = data[j]
                        handleCsi(params, cmd)
                        i = j + 1
                        continue
                    }
                    ']' -> {
                        var j = i + 2
                        while (j < n && data[j] != '\u0007' && !(data[j] == '\u001B' && j + 1 < n && data[j + 1] == '\\')) j++
                        i = if (j < n && data[j] == '\u001B') j + 2 else (j + 1).coerceAtMost(n)
                        continue
                    }
                    else -> {
                        i += 2
                        continue
                    }
                }
            }
            when (c) {
                '\r' -> curCol = 0
                '\n' -> curRow = (curRow + 1).coerceAtMost(rows - 1)
                else -> {
                    if (c.code >= 0x20 && curRow in 0 until rows && curCol in 0 until columns) {
                        grid[curRow][curCol] = c
                        curCol++
                    }
                }
            }
            i++
        }
    }

    private fun handleCsi(params: String, cmd: Char) {
        if (params.startsWith("?")) return // DEC private modes (?1049h, ?2026h, ?25l, etc.)
        when (cmd) {
            'H', 'f' -> {
                val parts = params.split(';')
                val r = parts.getOrNull(0)?.toIntOrNull() ?: 1
                val c = parts.getOrNull(1)?.toIntOrNull() ?: 1
                curRow = (r - 1).coerceIn(0, rows - 1)
                curCol = (c - 1).coerceIn(0, columns - 1)
            }
            'J' -> {
                val mode = params.toIntOrNull() ?: 0
                if (mode == 2 || mode == 3) {
                    for (r in 0 until rows) grid[r].fill(' ')
                }
            }
            'K' -> {
                val mode = params.toIntOrNull() ?: 0
                if (curRow in 0 until rows) {
                    when (mode) {
                        0 -> for (c in curCol until columns) grid[curRow][c] = ' '
                        2 -> grid[curRow].fill(' ')
                    }
                }
            }
            'X' -> {
                val count = (params.toIntOrNull() ?: 1).coerceAtLeast(1)
                if (curRow in 0 until rows) {
                    for (k in 0 until count) {
                        val c = curCol + k
                        if (c in 0 until columns) grid[curRow][c] = ' '
                    }
                }
            }
        }
    }
}

class P0RenderAndLockRegressionTest {

    @Test
    fun realTerminalSecondOverlayOpenRendersFullModal() {
        val term = RecordingRealTerminal(columns = 60, rows = 14)
        val tui = TUI(terminal = term, mode = TuiMode.FULLSCREEN)

        val baseLayout = VStack().apply {
            add(Text("BASE_HEADER_LINE"), grow = 0.0, shrink = 0.0)
            add(Text("BASE_BODY_ROW_1\nBASE_BODY_ROW_2\nBASE_BODY_ROW_3\nBASE_BODY_ROW_4"), basis = 0, grow = 1.0)
            add(Text("BASE_FOOTER_LINE"), grow = 0.0, shrink = 0.0)
        }
        tui.setLayoutRoot(baseLayout)
        tui.start()
        try {
            assertTrue("BASE_BODY_ROW_1" in term.screenText(), "Initial screen missing base body:\n${term.screenText()}")

            val modal = object : Component {
                override fun render(width: Int): List<String> = listOf(
                    "+--------------------------+",
                    "| MODAL_TITLE_UNIQUE_ROW   |",
                    "| MODAL_ITEM_ALPHA         |",
                    "+--------------------------+",
                )
            }
            val opts = OverlayOptions(width = 30, anchor = OverlayAnchor.CENTER)

            // 1. First modal open
            val h1 = tui.showOverlay(modal, opts, triggerRender = false)
            tui.renderNow()
            val firstOpenScreen = term.screenText()
            assertTrue("MODAL_TITLE_UNIQUE_ROW" in firstOpenScreen, "First open missing modal:\n$firstOpenScreen")
            assertTrue("MODAL_ITEM_ALPHA" in firstOpenScreen, "First open missing item:\n$firstOpenScreen")

            // 2. Close modal -> returns to fullscreen segment fast path
            h1.hide(triggerRender = false)
            tui.renderNow()
            val closedScreen = term.screenText()
            assertFalse("MODAL_TITLE_UNIQUE_ROW" in closedScreen, "Closed screen still shows modal:\n$closedScreen")
            assertTrue("BASE_BODY_ROW_1" in closedScreen, "Closed screen missing base body:\n$closedScreen")

            // 3. Re-open identical modal a SECOND time without resize -> MUST render every modal row!
            val h2 = tui.showOverlay(modal, opts, triggerRender = false)
            tui.renderNow()
            val secondOpenScreen = term.screenText()
            assertTrue(
                "MODAL_TITLE_UNIQUE_ROW" in secondOpenScreen && "MODAL_ITEM_ALPHA" in secondOpenScreen,
                "Second modal open rendered invisible/missing rows on real terminal!\n$secondOpenScreen",
            )
            h2.hide(triggerRender = false)
        } finally {
            tui.stop()
        }
    }

    @Test
    fun stopSerializesAfterInFlightFlushSoStaleFrameNeverWritesAfterAltScreenExit() {
        val term = RecordingRealTerminal(columns = 50, rows = 10)
        val tui = TUI(terminal = term, mode = TuiMode.FULLSCREEN)
        val label = Text("FRAME_0")
        tui.setLayoutRoot(VStack().apply { add(label, basis = 0, grow = 1.0) })
        tui.start()

        val enteredFrameWrite = CountDownLatch(1)
        val allowFrameWriteFinish = CountDownLatch(1)
        val armed = AtomicBoolean(true)

        term.onWriteHook = { data ->
            if ("FRAME_1_INFLIGHT" in data && armed.compareAndSet(true, false)) {
                enteredFrameWrite.countDown()
                allowFrameWriteFinish.await(5, TimeUnit.SECONDS)
            }
        }

        label.setText("FRAME_1_INFLIGHT")
        val renderFailure = AtomicReference<Throwable?>(null)
        val renderThread = thread(start = true) {
            try {
                tui.renderNow()
            } catch (t: Throwable) {
                renderFailure.set(t)
            }
        }

        assertTrue(enteredFrameWrite.await(5, TimeUnit.SECONDS), "Render thread did not enter terminal.write()")

        val stopCompleted = CountDownLatch(1)
        val stopThread = thread(start = true) {
            tui.stop()
            stopCompleted.countDown()
        }

        // Give stop() time to race with the blocked flushPendingWrites()
        Thread.sleep(150L)
        allowFrameWriteFinish.countDown()

        renderThread.join(5_000L)
        assertTrue(stopCompleted.await(5, TimeUnit.SECONDS), "stop() hung waiting for flush")
        stopThread.join(5_000L)
        assertNull(renderFailure.get())

        val lastAltExitIdx = term.writes.indexOfLast { "\u001B[?1049l" in it }
        val lastInFlightFrameIdx = term.writes.indexOfLast { "FRAME_1_INFLIGHT" in it }
        val lastShowCursorIdx = term.writes.indexOfLast { "\u001B[?25h" in it }
        assertTrue(lastAltExitIdx >= 0, "Expected alt-screen exit escape sequence")
        assertTrue(
            lastInFlightFrameIdx < lastAltExitIdx,
            "In-flight frame (idx=$lastInFlightFrameIdx) wrote AFTER alt-screen exit (idx=$lastAltExitIdx)!\nWrites: ${term.writes}",
        )
        assertTrue(
            lastInFlightFrameIdx < lastShowCursorIdx,
            "In-flight frame wrote AFTER showCursor()!",
        )
    }

    @Test
    fun inputListenerCallingRenderNowDoesNotHoldRenderLockDuringTerminalWrite() {
        val term = RecordingRealTerminal(columns = 50, rows = 10)
        val tui = TUI(terminal = term, mode = TuiMode.FULLSCREEN)
        val label = Text("INITIAL")
        tui.setLayoutRoot(VStack().apply { add(label, basis = 0, grow = 1.0) })
        tui.start()

        val enteredWrite = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val concurrentLockAcquired = AtomicBoolean(false)
        val writeCalls = AtomicInteger(0)

        term.onWriteHook = { data ->
            if ("AFTER_INPUT_KEY" in data && armed.compareAndSet(true, false)) {
                writeCalls.incrementAndGet()
                enteredWrite.countDown()
                // Hold terminal.write() open while another thread attempts tui.withRenderLock
                allowWriteFinish.await(5, TimeUnit.SECONDS)
            }
        }

        tui.addInputListener { data ->
            if (data == "k") {
                label.setText("AFTER_INPUT_KEY")
                // Mirrors InteractiveMode.kt calling tui.renderNow() inside an input listener
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
        }

        val inputThread = thread(start = true) {
            term.sendInput("k")
        }

        try {
            assertTrue(enteredWrite.await(5, TimeUnit.SECONDS), "Input-triggered render did not reach terminal.write()")

            val lockProbeDone = CountDownLatch(1)
            val probeThread = thread(start = true) {
                tui.withRenderLock {
                    concurrentLockAcquired.set(true)
                }
                lockProbeDone.countDown()
            }

            // If renderLock is held during terminal.write(), probeThread deadlocks until allowWriteFinish fires!
            val acquiredWithoutWaitingOnWrite = lockProbeDone.await(500L, TimeUnit.MILLISECONDS)
            allowWriteFinish.countDown()
            probeThread.join(5_000L)
            inputThread.join(5_000L)

            assertTrue(
                acquiredWithoutWaitingOnWrite && concurrentLockAcquired.get(),
                "renderLock was held during blocking terminal.write() when input listener invoked tui.renderNow()!",
            )
            assertTrue(writeCalls.get() == 1)
        } finally {
            allowWriteFinish.countDown()
            tui.stop()
        }
    }
}
