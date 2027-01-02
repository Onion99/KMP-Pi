@file:OptIn(ExperimentalForeignApi::class)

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
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import platform.posix.SIGHUP
import platform.posix.SIG_BLOCK
import platform.posix.SIG_DFL
import platform.posix.SIG_SETMASK
import platform.posix.SIGTERM
import platform.posix._exit
import platform.posix.atexit
import platform.posix.getenv
import platform.posix.sigaddset
import platform.posix.sigemptyset
import platform.posix.signal
import platform.posix.sigprocmask
import platform.posix.sigset_t
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private val LINUX_EMERGENCY_RESET_BYTES: ByteArray =
    "\u001B[<u\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?1049l\u001B[?25h".encodeToByteArray()

// Process-lifetime static native slots (never freed) + lock-free atomic primitives so signal
// handlers cannot UAF after stop() and never access boxed managed Kotlin object references.
@OptIn(ExperimentalAtomicApi::class)
private val linuxEmergencyActive = AtomicInt(0)
@OptIn(ExperimentalAtomicApi::class)
private val linuxEmergencyTermiosAddr = AtomicLong(0L)
@OptIn(ExperimentalAtomicApi::class)
private val linuxEmergencyResetAddr = AtomicLong(0L)
@OptIn(ExperimentalAtomicApi::class)
private val linuxEmergencyResetLen = AtomicInt(0)
@OptIn(ExperimentalAtomicApi::class)
private val linuxEmergencyHandlersInstalled = AtomicBoolean(false)

@OptIn(ExperimentalAtomicApi::class)
private fun ensureLinuxEmergencyTermiosSlot(): CPointer<termios> {
    val existing = linuxEmergencyTermiosAddr.load()
    if (existing != 0L) return existing.toCPointer()!!
    val allocated = nativeHeap.alloc<termios>()
    val addr = allocated.ptr.rawValue.toLong()
    if (linuxEmergencyTermiosAddr.compareAndSet(0L, addr)) {
        return allocated.ptr
    }
    return linuxEmergencyTermiosAddr.load().toCPointer()!!
}

@OptIn(ExperimentalAtomicApi::class)
private fun performLinuxEmergencyRestore() {
    if (!linuxEmergencyActive.compareAndSet(1, 0)) return
    val termiosAddr = linuxEmergencyTermiosAddr.load()
    if (termiosAddr == 0L) return
    val resetAddr = linuxEmergencyResetAddr.load()
    val resetLen = linuxEmergencyResetLen.load()
    if (resetAddr != 0L && resetLen > 0) {
        val resetPtr: CPointer<ByteVar>? = resetAddr.toCPointer()
        if (resetPtr != null) {
            write(STDOUT_FILENO, resetPtr, resetLen.convert())
        }
    }
    val ptr: CPointer<termios>? = termiosAddr.toCPointer()
    if (ptr != null) {
        tcsetattr(STDIN_FILENO, TCSAFLUSH, ptr)
    }
}

@OptIn(ExperimentalAtomicApi::class)
private fun installLinuxEmergencyHandlersOnce() {
    if (!linuxEmergencyHandlersInstalled.compareAndSet(expectedValue = false, newValue = true)) return
    val buf = nativeHeap.allocArray<ByteVar>(LINUX_EMERGENCY_RESET_BYTES.size)
    for (i in LINUX_EMERGENCY_RESET_BYTES.indices) {
        buf[i] = LINUX_EMERGENCY_RESET_BYTES[i]
    }
    linuxEmergencyResetAddr.store(buf.rawValue.toLong())
    linuxEmergencyResetLen.store(LINUX_EMERGENCY_RESET_BYTES.size)
    atexit(staticCFunction { -> performLinuxEmergencyRestore() })
}

private inline fun withLinuxTerminationSignalsBlocked(block: () -> Unit) = memScoped {
    val mask = alloc<sigset_t>()
    val oldMask = alloc<sigset_t>()
    sigemptyset(mask.ptr)
    sigaddset(mask.ptr, SIGTERM)
    sigaddset(mask.ptr, SIGHUP)
    val blocked = sigprocmask(SIG_BLOCK, mask.ptr, oldMask.ptr) == 0
    try {
        block()
    } finally {
        if (blocked) {
            sigprocmask(SIG_SETMASK, oldMask.ptr, null)
        }
    }
}

internal actual fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal {
    return if (isatty(STDIN_FILENO) != 0 && isatty(STDOUT_FILENO) != 0) {
        LinuxPosixTerminal(defaultColumns = columns, defaultRows = rows)
    } else {
        VirtualTerminal(columns = columns, rows = rows, isTty = false)
    }
}

/**
 * Native Linux POSIX `termios` raw-mode [Terminal] with `TIOCGWINSZ` live resize detection
 * and clean `termios` state restoration on exit.
 */
public class LinuxPosixTerminal(
    private val defaultColumns: Int = 80,
    private val defaultRows: Int = 24,
) : Terminal {
    private var savedTermiosPtr: CPointer<termios>? = null
    private var readerScope: CoroutineScope? = null
    private var readerJob: Job? = null
    private val kittyNegotiator = KittyProtocolNegotiator()
    @OptIn(ExperimentalAtomicApi::class)
    private val runningFlag = AtomicBoolean(false)
    private var running: Boolean
        get() = @OptIn(ExperimentalAtomicApi::class) runningFlag.load()
        set(value) { @OptIn(ExperimentalAtomicApi::class) runningFlag.store(value) }
    @Volatile private var cachedColumns: Int = defaultColumns.coerceAtLeast(10)
    @Volatile private var cachedRows: Int = defaultRows.coerceAtLeast(4)
    @Volatile private var onBatchStartHook: (() -> Unit)? = null
    @Volatile private var onBatchEndHook: (() -> Unit)? = null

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
    override val colorSupport: TerminalColorSupport by lazy {
        detectTerminalColorSupport(
            noColorEnv = getenv("NO_COLOR")?.toKString(),
            forceColorEnv = getenv("FORCE_COLOR")?.toKString(),
            colorTermEnv = getenv("COLORTERM")?.toKString(),
            termEnv = getenv("TERM")?.toKString(),
            termProgramEnv = getenv("TERM_PROGRAM")?.toKString(),
            isWindows = false,
        )
    }

    override fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {
        onBatchStartHook = onBatchStart
        onBatchEndHook = onBatchEnd
    }

    override val columns: Int
        get() = cachedColumns

    override val rows: Int
        get() = cachedRows

    private fun queryWindowSize(): Pair<Int, Int> = memScoped {
        val ws = alloc<winsize>()
        if (ioctl(STDOUT_FILENO, TIOCGWINSZ.convert(), ws.ptr) == 0 && ws.ws_col > 0u && ws.ws_row > 0u) {
            val cols = ws.ws_col.toInt().coerceAtLeast(10)
            val rows = ws.ws_row.toInt().coerceAtLeast(4)
            cachedColumns = cols
            cachedRows = rows
            cols to rows
        } else {
            cachedColumns to cachedRows
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (!runningFlag.compareAndSet(expectedValue = false, newValue = true)) return
        val slotPtr = ensureLinuxEmergencyTermiosSlot()
        installLinuxEmergencyHandlersOnce()
        withLinuxTerminationSignalsBlocked {
            if (tcgetattr(STDIN_FILENO, slotPtr) == 0) {
                savedTermiosPtr = slotPtr
                linuxEmergencyActive.store(1)
                signal(
                    SIGTERM,
                    staticCFunction { sig: Int ->
                        performLinuxEmergencyRestore()
                        _exit(128 + sig)
                    },
                )
                signal(
                    SIGHUP,
                    staticCFunction { sig: Int ->
                        performLinuxEmergencyRestore()
                        _exit(128 + sig)
                    },
                )
                memScoped {
                    val raw = alloc<termios>()
                    if (tcgetattr(STDIN_FILENO, raw.ptr) == 0) {
                        cfmakeraw(raw.ptr)
                        tcsetattr(STDIN_FILENO, TCSAFLUSH, raw.ptr)
                    }
                }
            }
        }
        write("\u001B[?2004h")
        if (shouldProbeKittyProtocol(getenv("TERM")?.toKString(), getenv("PIK_DISABLE_KITTY_PROTOCOL")?.toKString())) {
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
        queryWindowSize()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        readerScope = scope
        readerJob = scope.launch {
            var lastSize = cachedColumns to cachedRows
            var sizeCheckTicks = 0
            val buf = ByteArray(1024)
            while (running && isActive) {
                if (++sizeCheckTicks >= 4) {
                    sizeCheckTicks = 0
                    val curSize = queryWindowSize()
                    if (curSize != lastSize) {
                        lastSize = curSize
                        onResize()
                    }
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
                            if (decoded.isNotEmpty()) {
                                onBatchStartHook?.invoke()
                                try {
                                    stdinBuf.process(decoded)
                                } finally {
                                    onBatchEndHook?.invoke()
                                }
                            }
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
                    onBatchStartHook?.invoke()
                    try {
                        stdinBuf.flushIncompleteSequence()
                    } finally {
                        onBatchEndHook?.invoke()
                    }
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
        withLinuxTerminationSignalsBlocked {
            linuxEmergencyActive.store(0)
            signal(SIGTERM, SIG_DFL)
            signal(SIGHUP, SIG_DFL)
            savedTermiosPtr?.let { origPtr ->
                tcsetattr(STDIN_FILENO, TCSAFLUSH, origPtr)
            }
            savedTermiosPtr = null
        }
    }

    private val writeLock: TuiLock = createTuiLock()

    override fun write(data: String) {
        if (data.isEmpty()) return
        val bytes = data.encodeToByteArray()
        writeLock.withLock {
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
}
