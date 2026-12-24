package dev.pi.tui.core

import dev.pi.tui.input.BRACKETED_PASTE_END
import dev.pi.tui.input.BRACKETED_PASTE_START
import dev.pi.tui.input.KittyProtocolNegotiator
import dev.pi.tui.input.StdinBuffer
import dev.pi.tui.input.TerminalMultiplexer
import dev.pi.tui.input.detectTerminalMultiplexer
import dev.pi.tui.input.shouldProbeKittyProtocol
import org.jline.terminal.Attributes
import org.jline.terminal.Terminal as JLineTerminal
import org.jline.terminal.TerminalBuilder
import org.jline.utils.NonBlockingReader
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    JvmProcessTerminal(defaultColumns = columns, defaultRows = rows)

internal actual fun createTuiLock(): TuiLock = object : TuiLock {
    private val lock = ReentrantLock()
    override fun <T> withLock(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}

/**
 * JVM terminal driver backed by JLine 3 JNI raw mode on interactive Windows/macOS/Linux consoles
 * (enabling per-keystroke arrows, Tab, Shift+Tab, Esc, Ctrl+C, and real window dimensions),
 * with automatic fallback to portable UTF-8 line mode when stdin/stdout is piped or non-TTY.
 */
public class JvmProcessTerminal(
    private val defaultColumns: Int = 100,
    private val defaultRows: Int = 30,
) : Terminal {
    @Volatile
    private var jlineTerminal: JLineTerminal? = null
    private var savedAttributes: Attributes? = null
    private var savedWinchHandler: JLineTerminal.SignalHandler? = null
    @Volatile
    private var _columns: Int = detectEnvInt("COLUMNS", defaultColumns, min = 10)
    @Volatile
    private var _rows: Int = detectEnvInt("LINES", defaultRows, min = 4)
    private val runningFlag = AtomicBoolean(false)
    private var running: Boolean
        get() = runningFlag.get()
        set(value) { runningFlag.set(value) }
    @Volatile
    private var rawModeActive = false
    private val kittyNegotiator = KittyProtocolNegotiator()
    private var shutdownHook: Thread? = null
    private var readerThread: Thread? = null
    private var resizeWatcherThread: Thread? = null

    override val kittyProtocolActive: Boolean
        get() = kittyNegotiator.isActive

    override val columns: Int
        get() {
            val w = jlineTerminal?.width ?: 0
            return if (w >= 10) w else _columns
        }

    override val rows: Int
        get() {
            val h = jlineTerminal?.height ?: 0
            return if (h >= 4) h else _rows
        }

    override val isTty: Boolean
        get() = rawModeActive || System.console() != null

    override val multiplexer: TerminalMultiplexer by lazy {
        detectTerminalMultiplexer(
            tmuxEnv = System.getenv("TMUX"),
            styEnv = System.getenv("STY"),
            termEnv = System.getenv("TERM"),
        )
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (!runningFlag.compareAndSet(false, true)) return

        val jline = if (System.console() != null) tryOpenJLineTerminal() else null
        if (jline != null) {
            jlineTerminal = jline
            savedAttributes = runCatching { jline.enterRawMode() }.getOrNull()
            rawModeActive = true
            refreshDimensions(jline)

            runCatching {
                savedWinchHandler = jline.handle(JLineTerminal.Signal.WINCH) {
                    if (refreshDimensions(jline)) onResize()
                }
            }

            // Enable bracketed paste and probe Kitty keyboard protocol in raw mode
            write("\u001B[?2004h")
            if (shouldProbeKittyProtocol(System.getenv("TERM"), System.getenv("PI_DISABLE_KITTY_PROTOCOL"))) {
                kittyNegotiator.beginProbe(::write)
            }

            // Register JVM shutdown hook so abrupt exit / SIGTERM never leaves terminal in raw/Kitty/mouse mode
            val hook = Thread({
                if (running) {
                    runCatching { emergencyRestore() }
                }
            }, "pi-tui-shutdown-restore")
            if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
                shutdownHook = hook
            }

            val stdinBuffer = StdinBuffer(
                onData = { seq ->
                    if (!kittyNegotiator.handleInput(seq, ::write)) {
                        onInput(seq)
                    }
                },
                onPaste = { pasted -> onInput("$BRACKETED_PASTE_START$pasted$BRACKETED_PASTE_END") },
                coalescePrintable = true,
            )

            // Periodic size check only on Windows Terminal / conhost where SIGWINCH may not fire;
            // POSIX platforms deliver SIGWINCH directly via jline.handle(Signal.WINCH).
            val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
            if (isWindows) {
                resizeWatcherThread = thread(start = true, isDaemon = true, name = "pi-tui-resize") {
                    while (running) {
                        try {
                            Thread.sleep(250L)
                            if (running && refreshDimensions(jline)) {
                                onResize()
                            }
                        } catch (_: InterruptedException) {
                            break
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            readerThread = thread(start = true, isDaemon = true, name = "pi-tui-jline-stdin") {
                val reader: NonBlockingReader = jline.reader()
                val batchBuf = StringBuilder(256)
                try {
                    while (running) {
                        val ch = reader.read()
                        if (ch == NonBlockingReader.EOF || ch < 0) {
                            if (running) onInput("\u0004")
                            break
                        }
                        if (ch == 0x1B) {
                            // Discriminate lone ESC vs escape sequence (CSI/SS3/Alt/Paste) with a short 25ms peek
                            stdinBuffer.process("\u001B")
                            var next = reader.read(25L)
                            if (next == NonBlockingReader.READ_EXPIRED) {
                                stdinBuffer.flushIncompleteSequence()
                            } else {
                                while (next >= 0) {
                                    batchBuf.clear()
                                    batchBuf.append(next.toChar())
                                    while (batchBuf.length < 4096 && reader.ready()) {
                                        val c = reader.read()
                                        if (c < 0) break
                                        batchBuf.append(c.toChar())
                                    }
                                    if (batchBuf.isNotEmpty() && batchBuf.last().isHighSurrogate()) {
                                        val low = reader.read(5L)
                                        if (low >= 0) batchBuf.append(low.toChar())
                                    }
                                    stdinBuffer.process(batchBuf.toString())
                                    if (!reader.ready()) {
                                        if (!stdinBuffer.hasPendingInput && !stdinBuffer.isInPaste) {
                                            break
                                        }
                                        // Wait briefly only when an escape/paste sequence is still incomplete
                                        next = reader.read(if (stdinBuffer.isInPaste) 25L else 10L)
                                        if (next == NonBlockingReader.READ_EXPIRED) {
                                            if (!stdinBuffer.isInPaste) {
                                                stdinBuffer.flushIncompleteSequence()
                                                break
                                            }
                                            next = reader.read()
                                        }
                                    } else {
                                        next = reader.read()
                                    }
                                }
                            }
                        } else {
                            batchBuf.clear()
                            batchBuf.append(ch.toChar())
                            while (batchBuf.length < 4096 && reader.ready()) {
                                val nextCh = reader.peek(0L)
                                if (nextCh < 0 || nextCh == 0x1B) break
                                val c = reader.read()
                                if (c < 0) break
                                batchBuf.append(c.toChar())
                            }
                            if (batchBuf.isNotEmpty() && batchBuf.last().isHighSurrogate()) {
                                val low = reader.read(5L)
                                if (low >= 0) batchBuf.append(low.toChar())
                            }
                            stdinBuffer.process(batchBuf.toString())
                        }
                    }
                } catch (_: Throwable) {
                    // Closed during stop()
                }
            }
            return
        }

        // Portable line-mode fallback for piped stdin, redirected streams, or non-TTY CI consoles
        _columns = detectEnvInt("COLUMNS", defaultColumns, min = 10)
        _rows = detectEnvInt("LINES", defaultRows, min = 4)
        readerThread = thread(start = true, isDaemon = true, name = "pi-tui-line-stdin") {
            try {
                val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
                while (running) {
                    val line = reader.readLine() ?: break
                    var i = 0
                    while (i < line.length) {
                        val step = if (
                            line[i].isHighSurrogate() &&
                            i + 1 < line.length &&
                            line[i + 1].isLowSurrogate()
                        ) {
                            2
                        } else {
                            1
                        }
                        onInput(line.substring(i, i + step))
                        i += step
                    }
                    onInput("\r")
                }
                if (running) onInput("\u0004")
            } catch (_: Throwable) {
            }
        }
    }

    override fun stop() {
        if (!runningFlag.compareAndSet(true, false)) return
        val hook = shutdownHook
        shutdownHook = null
        if (hook != null) {
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
        val jline = jlineTerminal

        // Write terminal cleanup escapes BEFORE nulling jlineTerminal so they flush through JLine's writer.
        runCatching { kittyNegotiator.restore(::write) }
        if (rawModeActive) {
            runCatching { write("\u001B[?2004l") }
            rawModeActive = false
        }
        runCatching { showCursor() }
        runCatching { resizeWatcherThread?.interrupt() }
        resizeWatcherThread = null
        runCatching { readerThread?.interrupt() }
        readerThread = null

        jlineTerminal = null
        if (jline != null) {
            savedWinchHandler?.let { prev -> runCatching { jline.handle(JLineTerminal.Signal.WINCH, prev) } }
            savedWinchHandler = null
            savedAttributes?.let { attrs -> runCatching { jline.attributes = attrs } }
            savedAttributes = null
            runCatching { jline.writer().flush() }
            runCatching { jline.close() }
        }
    }

    private fun emergencyRestore() {
        if (!runningFlag.compareAndSet(true, false)) return
        runCatching { kittyNegotiator.restore(::write) }
        runCatching {
            write("\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?1049l\u001B[?25h")
        }
        val jline = jlineTerminal
        jlineTerminal = null
        rawModeActive = false
        if (jline != null) {
            savedAttributes?.let { attrs -> runCatching { jline.attributes = attrs } }
            savedAttributes = null
            runCatching { jline.writer().flush() }
            runCatching { jline.close() }
        }
    }

    override fun write(data: String) {
        val jline = jlineTerminal
        if (jline != null) {
            synchronized(jline) {
                val w = jline.writer()
                w.print(data)
                w.flush()
            }
        } else {
            synchronized(System.out) {
                System.out.print(data)
                System.out.flush()
            }
        }
    }

    private fun tryOpenJLineTerminal(): JLineTerminal? = runCatching {
        val t = TerminalBuilder.builder()
            .system(true)
            .jni(true)
            .dumb(false)
            .encoding(StandardCharsets.UTF_8)
            .build()
        if (t.type == JLineTerminal.TYPE_DUMB || t.type == JLineTerminal.TYPE_DUMB_COLOR) {
            runCatching { t.close() }
            null
        } else {
            t
        }
    }.getOrNull()

    private fun refreshDimensions(jline: JLineTerminal): Boolean {
        val w = jline.width
        val h = jline.height
        val nextW = if (w >= 10) w else _columns
        val nextH = if (h >= 4) h else _rows
        val changed = nextW != _columns || nextH != _rows
        _columns = nextW
        _rows = nextH
        return changed
    }

    private fun detectEnvInt(name: String, fallback: Int, min: Int): Int =
        System.getenv(name)?.toIntOrNull()?.takeIf { it >= min } ?: fallback
}
