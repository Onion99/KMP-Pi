package dev.pik.tui.core

import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.input.encodeOsc52Clipboard
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.stripAnsi

/**
 * Platform-independent terminal I/O contract (mirrors TS `@earendil-works/pik-tui` `terminal.ts`).
 */
public interface Terminal {
    public val columns: Int
    public val rows: Int
    public val kittyProtocolActive: Boolean get() = false
    public val isTty: Boolean get() = true
    public val multiplexer: TerminalMultiplexer get() = TerminalMultiplexer.NONE
    public val colorSupport: TerminalColorSupport get() = TerminalColorSupport.TRUECOLOR

    public fun start(onInput: (String) -> Unit, onResize: () -> Unit)
    public fun stop()

    /**
     * Notifies the platform terminal driver when mouse tracking is toggled (e.g. Windows Console
     * `ENABLE_MOUSE_INPUT` / disabling `ENABLE_QUICK_EDIT_MODE`).
     */
    public fun setMouseTracking(enabled: Boolean) {}

    /**
     * Registers optional batch boundaries invoked around bursts of input events read from a single
     * OS syscall (e.g. `ReadConsoleInput` / `read`), allowing [TUI] to coalesce renders once per batch.
     */
    public fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {}

    public fun write(data: String)
    public fun moveBy(lines: Int) {
        if (lines > 0) write("\u001B[${lines}B")
        else if (lines < 0) write("\u001B[${-lines}A")
    }
    public fun hideCursor() { write("\u001B[?25l") }
    public fun showCursor() { write("\u001B[?25h") }
    public fun clearLine() { write("\r\u001B[2K") }
    public fun clearFromCursor() { write("\u001B[J") }
    public fun clearScreen() { write("\u001B[2J\u001B[H") }
    public fun setTitle(title: String) {
        val clean = title.filter { it.code >= 0x20 && it.code != 0x7F }
        write("\u001B]0;$clean\u0007")
    }

    /**
     * Writes [text] to the terminal clipboard via OSC 52 (`ESC ] 52 ; c ; <base64> BEL`),
     * enabling clipboard copy over SSH, tmux, and modern terminal emulators.
     */
    public fun writeOsc52Clipboard(text: String): Boolean {
        if (!isTty) return false
        val seq = encodeOsc52Clipboard(text, multiplexer = multiplexer) ?: return false
        write(seq)
        return true
    }
}

/**
 * Creates the default platform [Terminal] (real console on JVM/Node/POSIX, virtual fallback on mobile/browser).
 */
public expect fun createSystemTerminal(columns: Int = 80, rows: Int = 24): Terminal

internal interface TuiLock {
    fun <T> withLock(block: () -> T): T
}

internal expect fun createTuiLock(): TuiLock

/**
 * Pure Kotlin Multiplatform in-memory terminal emulator for deterministic TUI and interactive-mode tests
 * (and headless / embedded environments).
 */
public class VirtualTerminal(
    columns: Int = 80,
    rows: Int = 24,
    override val isTty: Boolean = true,
    private val negotiateKittyProtocol: Boolean = false,
    override val multiplexer: TerminalMultiplexer = TerminalMultiplexer.NONE,
    override val colorSupport: TerminalColorSupport = TerminalColorSupport.TRUECOLOR,
) : Terminal {
    private var _columns: Int = columns.coerceAtLeast(10)
    private var _rows: Int = rows.coerceAtLeast(4)
    private var onInputCallback: ((String) -> Unit)? = null
    private var onResizeCallback: (() -> Unit)? = null
    private var onBatchStartCallback: (() -> Unit)? = null
    private var onBatchEndCallback: (() -> Unit)? = null
    private var _started: Boolean = false
    private var _mouseTrackingEnabled: Boolean = false
    private val kittyNegotiator: KittyProtocolNegotiator = KittyProtocolNegotiator()

    private val _writes = mutableListOf<String>()
    private var _lastLines: List<String> = emptyList()

    override val columns: Int get() = _columns
    override val rows: Int get() = _rows
    override val kittyProtocolActive: Boolean get() = kittyNegotiator.isActive
    public val isStarted: Boolean get() = _started
    public val mouseTrackingEnabled: Boolean get() = _mouseTrackingEnabled
    public val writes: List<String> get() = _writes

    override fun setMouseTracking(enabled: Boolean) {
        _mouseTrackingEnabled = enabled
    }

    override fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {
        onBatchStartCallback = onBatchStart
        onBatchEndCallback = onBatchEnd
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        onInputCallback = onInput
        onResizeCallback = onResize
        _started = true
        if (negotiateKittyProtocol && isTty) {
            kittyNegotiator.beginProbe(::write)
        }
    }

    override fun stop() {
        if (negotiateKittyProtocol) {
            kittyNegotiator.restore(::write)
        }
        _started = false
        onInputCallback = null
        onResizeCallback = null
    }

    override fun write(data: String) {
        if (!isTty && _writes.size >= MAX_NON_TTY_VIRTUAL_WRITES) {
            // Prevent unbounded memory growth when used as a non-TTY/mobile/headless fallback.
            _writes.subList(0, MAX_NON_TTY_VIRTUAL_WRITES / 2).clear()
        }
        _writes += data
    }

    private companion object {
        const val MAX_NON_TTY_VIRTUAL_WRITES: Int = 256
    }

    public fun sendInput(data: String) {
        if (negotiateKittyProtocol && kittyNegotiator.handleInput(data, ::write)) {
            return
        }
        onInputCallback?.invoke(data)
    }

    public fun sendInputBatch(events: List<String>) {
        if (events.isEmpty()) return
        onBatchStartCallback?.invoke()
        try {
            for (ev in events) {
                sendInput(ev)
            }
        } finally {
            onBatchEndCallback?.invoke()
        }
    }

    public fun sendText(text: String) {
        for (ch in text) {
            sendInput(ch.toString())
        }
    }

    public fun resize(newColumns: Int, newRows: Int) {
        _columns = newColumns.coerceAtLeast(10)
        _rows = newRows.coerceAtLeast(4)
        onResizeCallback?.invoke()
    }

    internal fun recordRenderedLines(lines: List<String>) {
        _lastLines = lines
    }

    public fun getRenderedLines(): List<String> = _lastLines

    public fun plainScreenText(): String = _lastLines.joinToString("\n") { stripAnsi(it).trimEnd() }

    public fun clearWrites() {
        _writes.clear()
    }
}
