package dev.pik.tui.core

import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.input.Win32ConsoleInputTranslator
import dev.pik.tui.input.detectTerminalMultiplexer
import dev.pik.tui.input.shouldProbeKittyProtocol
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.detectTerminalColorSupport
import org.jline.nativ.Kernel32
import org.jline.terminal.Attributes
import org.jline.terminal.Terminal as JLineTerminal
import org.jline.terminal.TerminalBuilder
import org.jline.terminal.impl.AbstractWindowsTerminal
import org.jline.terminal.impl.jni.JniTerminalProvider
import org.jline.terminal.spi.SystemStream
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

/**
 * Returns `true` when stdin and stdout are attached to an interactive console/PTY,
 * including environments like Mintty / Git Bash / IDE terminals where [System.console] may be `null`,
 * while returning `false` when stdin or stdout is piped/redirected.
 */
public fun isJvmInteractiveTty(): Boolean {
    if (System.console() != null) return true
    return runCatching {
        val provider = JniTerminalProvider()
        provider.isSystemStream(SystemStream.Input) && provider.isSystemStream(SystemStream.Output)
    }.getOrDefault(false)
}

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
 * JVM terminal driver backed by JLine 3 JNI raw mode on interactive Windows/macOS/Linux consoles.
 *
 * On Windows (`AbstractWindowsTerminal`), pauses JLine's legacy stream pump and reads Win32
 * `INPUT_RECORD` batches directly via `Kernel32.readConsoleInputHelper` + [Win32ConsoleInputTranslator],
 * ensuring full SGR mouse wheel/drag/double-click support, QuickEdit isolation in fullscreen,
 * `Shift+Enter` / `Ctrl+Enter` / `Ctrl+-` / `Ctrl+Shift+*` fidelity, classic conhost multi-line
 * paste protection, and instant `WINDOW_BUFFER_SIZE_EVENT` resize notification.
 */
public class JvmProcessTerminal(
    private val defaultColumns: Int = 100,
    private val defaultRows: Int = 30,
) : Terminal {
    private val modeLock = ReentrantLock()
    private val writeLock = ReentrantLock()
    @Volatile
    private var jlineTerminal: JLineTerminal? = null
    private var savedAttributes: Attributes? = null
    private var savedWinchHandler: JLineTerminal.SignalHandler? = null
    @Volatile
    private var winConsoleInputActive: Boolean = false
    @Volatile
    private var winInHandle: Long = Kernel32.INVALID_HANDLE_VALUE
    @Volatile
    private var winOutHandle: Long = Kernel32.INVALID_HANDLE_VALUE
    @Volatile
    private var directWinWriteEnabled: Boolean = false
    @Volatile
    private var savedWinInMode: Int? = null
    @Volatile
    private var mouseTrackingActive: Boolean = false
    @Volatile
    private var winOriginLeft: Int = 0
    @Volatile
    private var winOriginTop: Int = 0
    @Volatile
    private var _columns: Int = detectEnvInt("COLUMNS", defaultColumns, min = 10)
    @Volatile
    private var _rows: Int = detectEnvInt("LINES", defaultRows, min = 4)
    @Volatile
    private var cachedColorSupport: TerminalColorSupport? = null
    @Volatile
    private var onBatchStartHook: (() -> Unit)? = null
    @Volatile
    private var onBatchEndHook: (() -> Unit)? = null
    private val runningFlag = AtomicBoolean(false)
    private var running: Boolean
        get() = runningFlag.get()
        set(value) { runningFlag.set(value) }
    @Volatile
    private var rawModeActive = false
    private val interactiveTtyDetected: Boolean by lazy { isJvmInteractiveTty() }
    private val kittyNegotiator = KittyProtocolNegotiator()
    private var shutdownHook: Thread? = null
    private var readerThread: Thread? = null
    private var resizeWatcherThread: Thread? = null
    private var winWriteCharBuf: CharArray = CharArray(8192)
    private val winWrittenCount: IntArray = IntArray(1)

    private val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    override val kittyProtocolActive: Boolean
        get() = kittyNegotiator.isActive

    override val columns: Int
        get() = _columns

    override val rows: Int
        get() = _rows

    override val isTty: Boolean
        get() = rawModeActive || interactiveTtyDetected

    override val multiplexer: TerminalMultiplexer by lazy {
        detectTerminalMultiplexer(
            tmuxEnv = System.getenv("TMUX"),
            styEnv = System.getenv("STY"),
            termEnv = System.getenv("TERM"),
        )
    }

    override val colorSupport: TerminalColorSupport
        get() = cachedColorSupport ?: computeColorSupport(jlineTerminal?.type).also { cachedColorSupport = it }

    private fun computeColorSupport(jlineType: String?): TerminalColorSupport {
        val hasVtp = !isWindows || jlineType == null || jlineType != AbstractWindowsTerminal.TYPE_WINDOWS
        return detectTerminalColorSupport(
            noColorEnv = System.getenv("NO_COLOR"),
            forceColorEnv = System.getenv("FORCE_COLOR"),
            colorTermEnv = System.getenv("COLORTERM"),
            termEnv = System.getenv("TERM"),
            termProgramEnv = System.getenv("TERM_PROGRAM"),
            wtSessionEnv = System.getenv("WT_SESSION"),
            isWindows = isWindows,
            hasWindowsVtp = hasVtp,
        )
    }

    override fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {
        onBatchStartHook = onBatchStart
        onBatchEndHook = onBatchEnd
    }

    override fun setMouseTracking(enabled: Boolean) {
        modeLock.lock()
        try {
            mouseTrackingActive = enabled
            if (running && winConsoleInputActive) {
                applyWindowsInputModeLocked(enabled)
                refreshWinWindowOrigin(winOutHandle)
            }
        } finally {
            modeLock.unlock()
        }
    }

    private fun refreshWinWindowOrigin(hOut: Long, updateDimensions: Boolean = false): Boolean {
        if (!isWindows || hOut == Kernel32.INVALID_HANDLE_VALUE) {
            winOriginLeft = 0
            winOriginTop = 0
            return false
        }
        val info = Kernel32.CONSOLE_SCREEN_BUFFER_INFO()
        if (runCatching { Kernel32.GetConsoleScreenBufferInfo(hOut, info) != 0 }.getOrDefault(false)) {
            winOriginLeft = info.window.left.toInt()
            winOriginTop = info.window.top.toInt()
            if (updateDimensions) {
                val w = info.windowWidth()
                val h = info.windowHeight()
                val nextW = if (w >= 10) w else _columns
                val nextH = if (h >= 4) h else _rows
                val changed = nextW != _columns || nextH != _rows
                _columns = nextW
                _rows = nextH
                return changed
            }
        }
        return false
    }

    private fun applyWindowsInputModeLocked(mouseEnabled: Boolean) {
        val hIn = winInHandle
        if (hIn == Kernel32.INVALID_HANDLE_VALUE) return
        val base = WIN_ENABLE_WINDOW_INPUT or WIN_ENABLE_EXTENDED_FLAGS
        val nextMode = if (mouseEnabled) {
            // Explicitly omit ENABLE_QUICK_EDIT_MODE while setting ENABLE_EXTENDED_FLAGS so mouse clicks
            // and wheel events reach ReadConsoleInput instead of being intercepted by QuickEdit selection.
            base or WIN_ENABLE_MOUSE_INPUT
        } else {
            val origQuickEdit = (savedWinInMode ?: 0) and WIN_ENABLE_QUICK_EDIT_MODE
            base or origQuickEdit
        }
        runCatching { Kernel32.SetConsoleMode(hIn, nextMode) }
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (!runningFlag.compareAndSet(false, true)) return

        val jline = if (interactiveTtyDetected) tryOpenJLineTerminal() else null
        if (jline != null) {
            val isWinConsole = isWindows && jline is AbstractWindowsTerminal<*>
            val capturedWinInHandle = if (isWinConsole) {
                runCatching { Kernel32.GetStdHandle(Kernel32.STD_INPUT_HANDLE) }
                    .getOrDefault(Kernel32.INVALID_HANDLE_VALUE)
            } else {
                Kernel32.INVALID_HANDLE_VALUE
            }
            val capturedWinOutHandle = if (isWinConsole) {
                runCatching { Kernel32.GetStdHandle(Kernel32.STD_OUTPUT_HANDLE) }
                    .getOrDefault(Kernel32.INVALID_HANDLE_VALUE)
            } else {
                Kernel32.INVALID_HANDLE_VALUE
            }
            val capturedWinMode = if (isWinConsole && capturedWinInHandle != Kernel32.INVALID_HANDLE_VALUE) {
                val arr = IntArray(1)
                if (runCatching { Kernel32.GetConsoleMode(capturedWinInHandle, arr) != 0 }.getOrDefault(false)) {
                    arr[0]
                } else {
                    null
                }
            } else {
                null
            }

            jlineTerminal = jline
            cachedColorSupport = computeColorSupport(jline.type)
            winOutHandle = capturedWinOutHandle
            directWinWriteEnabled = isWinConsole &&
                capturedWinOutHandle != Kernel32.INVALID_HANDLE_VALUE &&
                jline.type != AbstractWindowsTerminal.TYPE_WINDOWS
            savedAttributes = runCatching { jline.enterRawMode() }.getOrNull()
            rawModeActive = true
            refreshDimensions(jline)
            if (isWinConsole) refreshWinWindowOrigin(capturedWinOutHandle, updateDimensions = true)

            // On Windows native console, pause JLine's legacy stream pump so our direct Win32 INPUT_RECORD
            // pump owns STD_INPUT_HANDLE with complete SGR mouse + extended key + paste fidelity.
            var useWin32Pump = false
            if (isWinConsole && capturedWinInHandle != Kernel32.INVALID_HANDLE_VALUE && capturedWinMode != null) {
                val pausedOk = runCatching {
                    jline.pause(true)
                    true
                }.getOrDefault(false)
                if (pausedOk) {
                    modeLock.lock()
                    try {
                        winInHandle = capturedWinInHandle
                        savedWinInMode = capturedWinMode
                        winConsoleInputActive = true
                        applyWindowsInputModeLocked(mouseTrackingActive)
                    } finally {
                        modeLock.unlock()
                    }
                    useWin32Pump = true
                }
            }

            runCatching {
                savedWinchHandler = jline.handle(JLineTerminal.Signal.WINCH) {
                    if (refreshDimensions(jline)) onResize()
                }
            }

            // Enable bracketed paste and (on POSIX/VT terminals) probe Kitty keyboard protocol in raw mode.
            // On Win32 direct INPUT_RECORD mode, key events already carry full Shift/Ctrl/Alt modifiers natively.
            write("\u001B[?2004h")
            if (!useWin32Pump && shouldProbeKittyProtocol(System.getenv("TERM"), System.getenv("PIK_DISABLE_KITTY_PROTOCOL"))) {
                kittyNegotiator.beginProbe(::write)
            }

            // Register JVM shutdown hook so abrupt exit / SIGTERM never leaves terminal in raw/Kitty/mouse mode
            val hook = Thread({
                if (running) {
                    runCatching { emergencyRestore() }
                }
            }, "pik-tui-shutdown-restore")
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

            // Periodic size check fallback on Windows Terminal / conhost alongside WINDOW_BUFFER_SIZE_EVENT
            if (isWindows) {
                resizeWatcherThread = thread(start = true, isDaemon = true, name = "pik-tui-resize") {
                    while (running) {
                        try {
                            Thread.sleep(250L)
                            if (running && refreshDimensions(jline)) {
                                refreshWinWindowOrigin(winOutHandle)
                                onResize()
                            }
                        } catch (_: InterruptedException) {
                            break
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            if (useWin32Pump) {
                readerThread = thread(start = true, isDaemon = true, name = "pik-tui-win32-stdin") {
                    runWin32InputLoop(capturedWinInHandle, jline, stdinBuffer, onResize)
                }
                return
            }

            readerThread = thread(start = true, isDaemon = true, name = "pik-tui-jline-stdin") {
                val reader: NonBlockingReader = jline.reader()
                val batchBuf = StringBuilder(256)
                try {
                    while (running) {
                        val ch = reader.read()
                        if (ch == NonBlockingReader.EOF || ch < 0) {
                            if (running) onInput("\u0004")
                            break
                        }
                        onBatchStartHook?.invoke()
                        try {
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
                                                }
                                                // Exit batch so onBatchEndHook runs instead of freezing TUI renders
                                                // if an incomplete bracketed paste pauses mid-stream.
                                                break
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
                        } finally {
                            onBatchEndHook?.invoke()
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
        readerThread = thread(start = true, isDaemon = true, name = "pik-tui-line-stdin") {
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

    private fun runWin32InputLoop(
        hIn: Long,
        jline: JLineTerminal,
        stdinBuffer: StdinBuffer,
        onResize: () -> Unit,
    ) {
        val translator = Win32ConsoleInputTranslator()
        val keyBatch = ArrayList<Win32ConsoleInputTranslator.KeyEvent>(32)
        val mouseBatch = ArrayList<Win32ConsoleInputTranslator.MouseEventRecord>(32)

        fun flushKeyBatch() {
            if (keyBatch.isEmpty()) return
            val seq = translator.translateKeyBatch(keyBatch, alreadyInPaste = stdinBuffer.isInPaste)
            keyBatch.clear()
            if (seq.isNotEmpty()) {
                stdinBuffer.process(seq)
            }
        }

        fun flushMouseBatch() {
            if (mouseBatch.isEmpty()) return
            val seqs = translator.translateMouseBatch(mouseBatch, mouseTrackingEnabled = mouseTrackingActive)
            mouseBatch.clear()
            for (s in seqs) {
                stdinBuffer.process(s)
            }
        }

        try {
            while (running) {
                val waitRes = Kernel32.WaitForSingleObject(hIn, 25)
                if (waitRes == -1) {
                    // WAIT_FAILED (closed/detached console handle)
                    break
                }
                if (waitRes == 0) { // WAIT_OBJECT_0
                    val records = Kernel32.readConsoleInputHelper(hIn, 64, false)
                    if (records.isEmpty()) continue
                    var resized = false
                    val originLeft = winOriginLeft
                    val originTop = winOriginTop
                    var hasDeliverable = false
                    for (rec in records) {
                        when (rec.eventType) {
                            Kernel32.INPUT_RECORD.KEY_EVENT -> {
                                hasDeliverable = true
                                break
                            }
                            Kernel32.INPUT_RECORD.MOUSE_EVENT -> {
                                val me = rec.mouseEvent
                                if (!translator.isIgnorableMouseRecord(me.buttonState, me.eventFlags, mouseTrackingActive)) {
                                    hasDeliverable = true
                                    break
                                }
                            }
                            Kernel32.INPUT_RECORD.WINDOW_BUFFER_SIZE_EVENT -> {
                                resized = true
                            }
                        }
                    }
                    if (!hasDeliverable) {
                        // Fast zero-allocation discard for pure hover-move / non-key batches (0 ConDrv IOCTLs!)
                        if (resized && running) {
                            val jlineChanged = refreshDimensions(jline)
                            val winChanged = refreshWinWindowOrigin(winOutHandle, updateDimensions = true)
                            if (jlineChanged || winChanged) onResize()
                        }
                        continue
                    }

                    onBatchStartHook?.invoke()
                    try {
                        for (rec in records) {
                            if (!running) break
                            when (rec.eventType) {
                                Kernel32.INPUT_RECORD.KEY_EVENT -> {
                                    flushMouseBatch()
                                    val ke = rec.keyEvent
                                    keyBatch.add(
                                        Win32ConsoleInputTranslator.KeyEvent(
                                            keyDown = ke.keyDown,
                                            keyCode = ke.keyCode.toInt() and 0xFFFF,
                                            uchar = ke.uchar,
                                            controlKeyState = ke.controlKeyState,
                                            repeatCount = (ke.repeatCount.toInt() and 0xFFFF).coerceAtLeast(1),
                                        ),
                                    )
                                }
                                Kernel32.INPUT_RECORD.MOUSE_EVENT -> {
                                    val me = rec.mouseEvent
                                    if (translator.isIgnorableMouseRecord(me.buttonState, me.eventFlags, mouseTrackingActive)) {
                                        continue
                                    }
                                    flushKeyBatch()
                                    mouseBatch.add(
                                        Win32ConsoleInputTranslator.MouseEventRecord(
                                            x = me.mousePosition.x.toInt() - originLeft,
                                            y = me.mousePosition.y.toInt() - originTop,
                                            buttonState = me.buttonState,
                                            controlKeyState = me.controlKeyState,
                                            eventFlags = me.eventFlags,
                                        ),
                                    )
                                }
                                Kernel32.INPUT_RECORD.WINDOW_BUFFER_SIZE_EVENT -> {
                                    resized = true
                                }
                            }
                        }
                        flushKeyBatch()
                        flushMouseBatch()
                    } finally {
                        onBatchEndHook?.invoke()
                    }
                    if (resized && running) {
                        val jlineChanged = refreshDimensions(jline)
                        val winChanged = refreshWinWindowOrigin(winOutHandle, updateDimensions = true)
                        if (jlineChanged || winChanged) onResize()
                    }
                    continue
                }
                if (stdinBuffer.hasPendingInput && !stdinBuffer.isInPaste) {
                    onBatchStartHook?.invoke()
                    try {
                        stdinBuffer.flushIncompleteSequence()
                    } finally {
                        onBatchEndHook?.invoke()
                    }
                }
            }
        } catch (_: Throwable) {
            // Interrupted or handle closed during stop()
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
        val rThread = readerThread
        readerThread = null
        runCatching { rThread?.interrupt() }
        // Briefly join the Win32 reader thread so it exits WaitForSingleObject(25ms) before console restore/close.
        if (winConsoleInputActive && rThread != null && rThread !== Thread.currentThread()) {
            runCatching { rThread.join(120L) }
        }

        restoreWinConsoleInputMode()

        directWinWriteEnabled = false
        winOutHandle = Kernel32.INVALID_HANDLE_VALUE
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

    private fun restoreWinConsoleInputMode() {
        modeLock.lock()
        try {
            val hIn = winInHandle
            val origMode = savedWinInMode
            winConsoleInputActive = false
            mouseTrackingActive = false
            winInHandle = Kernel32.INVALID_HANDLE_VALUE
            savedWinInMode = null
            if (hIn != Kernel32.INVALID_HANDLE_VALUE && origMode != null) {
                runCatching { Kernel32.SetConsoleMode(hIn, origMode) }
            }
        } finally {
            modeLock.unlock()
        }
    }

    private fun emergencyRestore() {
        if (!runningFlag.compareAndSet(true, false)) return
        runCatching { kittyNegotiator.restore(::write) }
        runCatching {
            write("\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?1049l\u001B[?25h")
        }
        restoreWinConsoleInputMode()
        val jline = jlineTerminal
        directWinWriteEnabled = false
        winOutHandle = Kernel32.INVALID_HANDLE_VALUE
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
        if (data.isEmpty()) return
        val hOut = winOutHandle
        if (directWinWriteEnabled && hOut != Kernel32.INVALID_HANDLE_VALUE) {
            writeLock.lock()
            try {
                val len = data.length
                var offset = 0
                val chunkCap = WIN_WRITE_CHUNK_CHARS
                if (winWriteCharBuf.size < minOf(len, chunkCap)) {
                    winWriteCharBuf = CharArray(minOf(len, chunkCap).coerceAtLeast(8192))
                }
                val buf = winWriteCharBuf
                while (offset < len) {
                    var count = minOf(buf.size, len - offset)
                    // Never split a UTF-16 surrogate pair across WriteConsoleW chunk boundaries.
                    if (count > 1 && offset + count < len &&
                        data[offset + count - 1].isHighSurrogate() &&
                        data[offset + count].isLowSurrogate()
                    ) {
                        count--
                    }
                    data.toCharArray(buf, 0, offset, offset + count)
                    winWrittenCount[0] = 0
                    if (Kernel32.WriteConsoleW(hOut, buf, count, winWrittenCount, 0L) == 0) {
                        directWinWriteEnabled = false
                        break
                    }
                    val written = winWrittenCount[0]
                    if (written <= 0) {
                        directWinWriteEnabled = false
                        break
                    }
                    offset += minOf(written, count)
                }
                if (offset >= len) return
                val rem = data.substring(offset)
                val jlineFallback = jlineTerminal
                if (jlineFallback != null) {
                    synchronized(jlineFallback) {
                        val w = jlineFallback.writer()
                        w.print(rem)
                        w.flush()
                    }
                }
                return
            } finally {
                writeLock.unlock()
            }
        }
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

    private companion object {
        const val WIN_ENABLE_WINDOW_INPUT: Int = 0x0008
        const val WIN_ENABLE_MOUSE_INPUT: Int = 0x0010
        const val WIN_ENABLE_QUICK_EDIT_MODE: Int = 0x0040
        const val WIN_ENABLE_EXTENDED_FLAGS: Int = 0x0080
        const val WIN_WRITE_CHUNK_CHARS: Int = 16_384
    }
}
