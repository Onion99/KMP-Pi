@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.tui.core

import dev.pi.tui.input.BRACKETED_PASTE_END
import dev.pi.tui.input.BRACKETED_PASTE_START
import dev.pi.tui.input.KittyProtocolNegotiator
import dev.pi.tui.input.StdinBuffer
import dev.pi.tui.input.TerminalMultiplexer
import dev.pi.tui.input.detectTerminalMultiplexer
import dev.pi.tui.input.shouldProbeKittyProtocol
import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLNVAL
import platform.posix.POLLOUT
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.TCSAFLUSH
import platform.posix.TIOCGWINSZ
import platform.posix.cfmakeraw
import platform.posix.errno
import platform.posix.ioctl
import platform.posix.isatty
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.tcgetattr
import platform.posix.tcsetattr
import platform.posix.termios
import platform.posix.winsize
import platform.posix.write
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal actual fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal {
    return if (isatty(STDIN_FILENO) != 0 && isatty(STDOUT_FILENO) != 0) {
        MacOsPosixTerminal(defaultColumns = columns, defaultRows = rows)
    } else {
        VirtualTerminal(columns = columns, rows = rows, isTty = false)
    }
}

/**
 * Native macOS POSIX `termios` raw-mode [Terminal] with `TIOCGWINSZ` live resize detection
 * and clean `termios` state restoration on exit.
 */
public class MacOsPosixTerminal(
    private val defaultColumns: Int = 80,
    private val defaultRows: Int = 24,
) : Terminal {
    private var savedTermios: termios? = null
    private var readerScope: CoroutineScope? = null
    private var readerJob: Job? = null
    private val kittyNegotiator = KittyProtocolNegotiator()
    @OptIn(ExperimentalAtomicApi::class)
    private val runningFlag = AtomicBoolean(false)
    private var running: Boolean
        get() = @OptIn(ExperimentalAtomicApi::class) runningFlag.load()
        set(value) { @OptIn(ExperimentalAtomicApi::class) runningFlag.store(value) }

    override val isTty: Boolean = true
    override val kittyProtocolActive: Boolean
        get() = kittyNegotiator.isActive
    override val multiplexer: TerminalMultiplexer by lazy {
        detectTerminalMultiplexer(
            tmuxEnv = getenv("TMUX")?.toKString(),
            styEnv = getenv("STY")?.toKString(),
            termEnv = getenv("TERM")?.toKString(),
        )
    }

    override val columns: Int
        get() = queryWindowSize().first

    override val rows: Int
        get() = queryWindowSize().second

    private fun queryWindowSize(): Pair<Int, Int> = memScoped {
        val ws = alloc<winsize>()
        if (ioctl(STDOUT_FILENO, TIOCGWINSZ.convert(), ws.ptr) == 0 && ws.ws_col > 0u && ws.ws_row > 0u) {
            ws.ws_col.toInt().coerceAtLeast(10) to ws.ws_row.toInt().coerceAtLeast(4)
        } else {
            defaultColumns to defaultRows
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (!runningFlag.compareAndSet(expectedValue = false, newValue = true)) return
        val orig = nativeHeap.alloc<termios>()
        if (tcgetattr(STDIN_FILENO, orig.ptr) == 0) {
            savedTermios = orig
            memScoped {
                val raw = alloc<termios>()
                if (tcgetattr(STDIN_FILENO, raw.ptr) == 0) {
                    cfmakeraw(raw.ptr)
                    tcsetattr(STDIN_FILENO, TCSAFLUSH, raw.ptr)
                }
            }
        } else {
            nativeHeap.free(orig)
        }
        write("\u001B[?2004h")
        if (shouldProbeKittyProtocol(getenv("TERM")?.toKString(), getenv("PI_DISABLE_KITTY_PROTOCOL")?.toKString())) {
            kittyNegotiator.beginProbe(::write)
        }

        val stdinBuf = StdinBuffer(
            onData = { seq ->
                if (!kittyNegotiator.handleInput(seq, ::write)) {
                    onInput(seq)
                }
            },
            onPaste = { onInput("$BRACKETED_PASTE_START$it$BRACKETED_PASTE_END") },
            coalescePrintable = true,
        )
        val utf8Decoder = NativeUtf8ChunkDecoder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        readerScope = scope
        readerJob = scope.launch {
            var lastSize = queryWindowSize()
            val buf = ByteArray(1024)
            while (running && isActive) {
                val curSize = queryWindowSize()
                if (curSize != lastSize) {
                    lastSize = curSize
                    onResize()
                }
                var pollStatus = 0
                var revents = 0
                memScoped {
                    val pfd = alloc<pollfd>().apply {
                        fd = STDIN_FILENO
                        events = POLLIN.convert()
                    }
                    pollStatus = poll(pfd.ptr, 1u, 25)
                    revents = pfd.revents.toInt()
                }
                if (pollStatus < 0) {
                    if (errno == EINTR) continue
                    break
                }
                if (pollStatus > 0 && (revents and (POLLIN or POLLHUP or POLLERR or POLLNVAL)) != 0) {
                    if ((revents and POLLIN) != 0) {
                        val n = buf.usePinned { pinned ->
                            read(STDIN_FILENO, pinned.addressOf(0), buf.size.convert()).toInt()
                        }
                        if (n > 0) {
                            val decoded = utf8Decoder.decode(buf, n)
                            if (decoded.isNotEmpty()) stdinBuf.process(decoded)
                            continue
                        } else if (n < 0 && errno == EINTR) {
                            continue
                        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                            delay(5L)
                            continue
                        }
                    }
                    // EOF, POLLHUP without POLLIN, POLLERR, or POLLNVAL -> flush & terminate cleanly
                    val trailing = utf8Decoder.flush()
                    if (trailing.isNotEmpty()) stdinBuf.process(trailing)
                    stdinBuf.flush()
                    if (running) onInput("\u0004")
                    break
                } else if (pollStatus == 0 && stdinBuf.hasPendingInput && !stdinBuf.isInPaste) {
                    stdinBuf.flushIncompleteSequence()
                }
            }
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    override fun stop() {
        if (!runningFlag.compareAndSet(expectedValue = true, newValue = false)) return
        readerJob?.cancel()
        readerJob = null
        readerScope?.cancel()
        readerScope = null
        kittyNegotiator.restore(::write)
        write("\u001B[?2004l")
        showCursor()
        savedTermios?.let { orig ->
            tcsetattr(STDIN_FILENO, TCSAFLUSH, orig.ptr)
            nativeHeap.free(orig)
        }
        savedTermios = null
    }

    override fun write(data: String) {
        if (data.isEmpty()) return
        val bytes = data.encodeToByteArray()
        var offset = 0
        var eagainRetries = 0
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val n = write(STDOUT_FILENO, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                if (n > 0) {
                    offset += n
                    eagainRetries = 0
                } else if (n < 0 && errno == EINTR) {
                    continue
                } else if (n < 0 && errno == EAGAIN) {
                    if (++eagainRetries > 50) break
                    val canWrite = memScoped {
                        val pfd = alloc<pollfd>().apply {
                            fd = STDOUT_FILENO
                            events = POLLOUT.convert()
                        }
                        var pollRes: Int
                        do {
                            pollRes = poll(pfd.ptr, 1u, 100)
                        } while (pollRes < 0 && errno == EINTR)
                        val revents = pfd.revents.toInt()
                        pollRes > 0 &&
                            (revents and POLLOUT) != 0 &&
                            (revents and (POLLERR or POLLHUP or POLLNVAL)) == 0
                    }
                    if (!canWrite) break
                } else {
                    break
                }
            }
        }
    }
}
