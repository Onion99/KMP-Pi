package dev.pik.tui.core

import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.input.detectTerminalMultiplexer
import dev.pik.tui.input.shouldProbeKittyProtocol
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.detectTerminalColorSupport

private fun isNodeTty(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.stdout != null && process.stdin != null")
        .unsafeCast<Boolean>()

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    if (isNodeTty()) NodeProcessTerminal(columns, rows) else VirtualTerminal(columns, rows, isTty = false)

internal actual fun createTuiLock(): TuiLock = object : TuiLock {
    override fun <T> withLock(block: () -> T): T = block()
}

public class NodeProcessTerminal(
    private val defaultColumns: Int = 80,
    private val defaultRows: Int = 24,
) : Terminal {
    private var dataListener: ((dynamic) -> Unit)? = null
    private var endListener: (() -> Unit)? = null
    private var resizeListener: (() -> Unit)? = null
    private var exitListener: (() -> Unit)? = null
    private var escapeFlushTimer: dynamic = null
    private var onBatchStartHook: (() -> Unit)? = null
    private var onBatchEndHook: (() -> Unit)? = null
    private var rawMode = false
    private var running = false
    private val kittyNegotiator = KittyProtocolNegotiator()

    override fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {
        onBatchStartHook = onBatchStart
        onBatchEndHook = onBatchEnd
    }

    override val kittyProtocolActive: Boolean
        get() = kittyNegotiator.isActive

    override val columns: Int
        get() = runCatching {
            val c: dynamic = js("process.stdout.columns")
            if (c != null && c != undefined) (c as Number).toInt().coerceAtLeast(10) else defaultColumns
        }.getOrDefault(defaultColumns)

    override val rows: Int
        get() = runCatching {
            val r: dynamic = js("process.stdout.rows")
            if (r != null && r != undefined) (r as Number).toInt().coerceAtLeast(4) else defaultRows
        }.getOrDefault(defaultRows)

    override val isTty: Boolean
        get() = runCatching { js("Boolean(process.stdout.isTTY && process.stdin.isTTY)").unsafeCast<Boolean>() }
            .getOrDefault(false)

    override val multiplexer: TerminalMultiplexer
        get() = runCatching {
            val env: dynamic = js("process.env")
            detectTerminalMultiplexer(
                tmuxEnv = env?.TMUX as? String,
                styEnv = env?.STY as? String,
                termEnv = env?.TERM as? String,
            )
        }.getOrDefault(TerminalMultiplexer.NONE)

    override val colorSupport: TerminalColorSupport by lazy {
        runCatching {
            val env: dynamic = js("process.env")
            val isWin = js("process.platform === 'win32'").unsafeCast<Boolean>()
            detectTerminalColorSupport(
                noColorEnv = env?.NO_COLOR as? String,
                forceColorEnv = env?.FORCE_COLOR as? String,
                colorTermEnv = env?.COLORTERM as? String,
                termEnv = env?.TERM as? String,
                termProgramEnv = env?.TERM_PROGRAM as? String,
                wtSessionEnv = env?.WT_SESSION as? String,
                isWindows = isWin,
            )
        }.getOrDefault(TerminalColorSupport.TRUECOLOR)
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (running) return
        running = true
        val stdin: dynamic = js("process.stdin")
        val stdout: dynamic = js("process.stdout")
        if (isTty && js("typeof process.stdin.setRawMode === 'function'").unsafeCast<Boolean>()) {
            stdin.setRawMode(true)
            rawMode = true
            write("\u001B[?2004h")
            val env: dynamic = js("process.env")
            val termEnv = (env?.TERM as? String)
            val disableFlag = (env?.PIK_DISABLE_KITTY_PROTOCOL as? String)
            if (shouldProbeKittyProtocol(termEnv, disableFlag)) {
                kittyNegotiator.beginProbe(::write)
            }
            val proc: dynamic = js("process")
            val onExitFn: () -> Unit = {
                if (running) {
                    runCatching { kittyNegotiator.restore(::write) }
                    runCatching { write("\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?1049l\u001B[?25h") }
                    runCatching { stdin.setRawMode(false) }
                }
            }
            exitListener = onExitFn
            runCatching { proc.once("exit", onExitFn) }
        }
        stdin.setEncoding("utf8")
        stdin.resume()

        val buf = StdinBuffer(
            onData = { seq ->
                if (!kittyNegotiator.handleInput(seq, ::write)) {
                    onInput(seq)
                }
            },
            onPaste = { onInput("$BRACKETED_PASTE_START$it$BRACKETED_PASTE_END") },
            coalescePrintable = true,
        )
        val onDataFn: (dynamic) -> Unit = { chunk: dynamic ->
            if (escapeFlushTimer != null) {
                js("clearTimeout")(escapeFlushTimer)
                escapeFlushTimer = null
            }
            val str = chunk.toString()
            onBatchStartHook?.invoke()
            try {
                buf.process(str)
            } finally {
                onBatchEndHook?.invoke()
            }
            if (running && buf.hasPendingInput && !buf.isInPaste) {
                escapeFlushTimer = js("setTimeout")({
                    escapeFlushTimer = null
                    if (running) {
                        onBatchStartHook?.invoke()
                        try {
                            buf.flushIncompleteSequence()
                        } finally {
                            onBatchEndHook?.invoke()
                        }
                    }
                }, 25)
            }
        }
        val onEndFn: () -> Unit = {
            if (escapeFlushTimer != null) {
                js("clearTimeout")(escapeFlushTimer)
                escapeFlushTimer = null
            }
            buf.flush()
            if (running) onInput("\u0004")
        }
        val onResizeFn: () -> Unit = { onResize() }
        dataListener = onDataFn
        endListener = onEndFn
        resizeListener = onResizeFn
        stdin.on("data", onDataFn)
        stdin.on("end", onEndFn)
        stdout.on("resize", onResizeFn)
    }

    override fun stop() {
        if (!running) return
        running = false
        if (escapeFlushTimer != null) {
            js("clearTimeout")(escapeFlushTimer)
            escapeFlushTimer = null
        }
        val stdin: dynamic = js("process.stdin")
        val stdout: dynamic = js("process.stdout")
        val proc: dynamic = js("process")
        exitListener?.let { runCatching { proc.off("exit", it) } }
        exitListener = null
        dataListener?.let { stdin.off("data", it) }
        endListener?.let { stdin.off("end", it) }
        resizeListener?.let { stdout.off("resize", it) }
        dataListener = null
        endListener = null
        resizeListener = null
        kittyNegotiator.restore(::write)
        if (rawMode) {
            write("\u001B[?2004l")
            runCatching { stdin.setRawMode(false) }
            rawMode = false
        }
        showCursor()
        runCatching { stdin.pause() }
    }

    override fun write(data: String) {
        val stdout: dynamic = js("process.stdout")
        stdout.write(data)
    }
}
