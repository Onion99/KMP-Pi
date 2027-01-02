@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.tui.core

import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.input.Win32ConsoleInputTranslator
import dev.pik.tui.input.detectTerminalMultiplexer
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.detectTerminalColorSupport
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.posix.atexit
import platform.windows.CONSOLE_SCREEN_BUFFER_INFO
import platform.windows.CP_UTF8
import platform.windows.DISABLE_NEWLINE_AUTO_RETURN
import platform.windows.DWORD
import platform.windows.DWORDVar
import platform.windows.ENABLE_VIRTUAL_TERMINAL_PROCESSING
import platform.windows.GetConsoleCP
import platform.windows.GetConsoleMode
import platform.windows.GetConsoleOutputCP
import platform.windows.GetConsoleScreenBufferInfo
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetStdHandle
import platform.windows.HANDLE
import platform.windows.INPUT_RECORD
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.KEY_EVENT
import platform.windows.MOUSE_EVENT
import platform.windows.ReadConsoleInputW
import platform.windows.STD_INPUT_HANDLE
import platform.windows.STD_OUTPUT_HANDLE
import platform.windows.SetConsoleCP
import platform.windows.SetConsoleCtrlHandler
import platform.windows.SetConsoleMode
import platform.windows.SetConsoleOutputCP
import platform.windows.WAIT_OBJECT_0
import platform.windows.WINDOW_BUFFER_SIZE_EVENT
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile
import kotlin.concurrent.Volatile

private const val WIN_ENABLE_WINDOW_INPUT: UInt = 0x0008u
private const val WIN_ENABLE_MOUSE_INPUT: UInt = 0x0010u
private const val WIN_ENABLE_QUICK_EDIT_MODE: UInt = 0x0040u
private const val WIN_ENABLE_EXTENDED_FLAGS: UInt = 0x0080u

// Pre-allocated native-heap emergency cleanup bytes so SetConsoleCtrlHandler never allocates managed Kotlin heap objects
private val EMERGENCY_CLEANUP_STR = "\u001B[<u\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?1049l\u001B[?25h"
private val emergencyCleanupLen: UInt = EMERGENCY_CLEANUP_STR.length.toUInt()
private val emergencyCleanupBuf: CArrayPointer<ByteVar> = nativeHeap.allocArray<ByteVar>(EMERGENCY_CLEANUP_STR.length).also { ptr ->
    for (i in EMERGENCY_CLEANUP_STR.indices) ptr[i] = EMERGENCY_CLEANUP_STR[i].code.toByte()
}
private val emergencyWrittenVar: DWORDVar = nativeHeap.alloc<DWORDVar>()

// Global emergency restore snapshot for atexit / SetConsoleCtrlHandler when process terminates abruptly
@Volatile private var emergencyActive: Boolean = false
@Volatile private var emergencyInHandle: HANDLE? = null
@Volatile private var emergencyOutHandle: HANDLE? = null
@Volatile private var emergencyInMode: UInt = 0u
@Volatile private var emergencyOutMode: UInt = 0u
@Volatile private var emergencyInputCp: UInt = 0u
@Volatile private var emergencyOutputCp: UInt = 0u
@Volatile private var emergencyHandlersInstalled: Boolean = false

private fun performEmergencyConsoleRestore() {
    if (!emergencyActive) return
    emergencyActive = false
    val hOut = emergencyOutHandle
    if (hOut != null && hOut != INVALID_HANDLE_VALUE) {
        WriteFile(hOut, emergencyCleanupBuf, emergencyCleanupLen, emergencyWrittenVar.ptr, null)
        SetConsoleMode(hOut, emergencyOutMode)
    }
    val hIn = emergencyInHandle
    if (hIn != null && hIn != INVALID_HANDLE_VALUE) {
        SetConsoleMode(hIn, emergencyInMode)
    }
    if (emergencyInputCp != 0u) SetConsoleCP(emergencyInputCp)
    if (emergencyOutputCp != 0u) SetConsoleOutputCP(emergencyOutputCp)
}

private fun installWinEmergencyHandlersOnce() {
    if (emergencyHandlersInstalled) return
    emergencyHandlersInstalled = true
    atexit(staticCFunction { -> performEmergencyConsoleRestore() })
    SetConsoleCtrlHandler(
        staticCFunction { _: DWORD ->
            performEmergencyConsoleRestore()
            0 // allow default handler / graceful termination after restoring console state
        },
        1,
    )
}

internal actual fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal {
    val hIn = GetStdHandle(STD_INPUT_HANDLE)
    val hOut = GetStdHandle(STD_OUTPUT_HANDLE)
    if (hIn == null || hOut == null || hIn == INVALID_HANDLE_VALUE || hOut == INVALID_HANDLE_VALUE) {
        return VirtualTerminal(columns = columns, rows = rows, isTty = false)
    }
    val hasConsole = memScoped {
        val inMode = alloc<DWORDVar>()
        val outMode = alloc<DWORDVar>()
        GetConsoleMode(hIn, inMode.ptr) != 0 && GetConsoleMode(hOut, outMode.ptr) != 0
    }
    return if (hasConsole) {
        WindowsConsoleTerminal(hIn = hIn, hOut = hOut, defaultColumns = columns, defaultRows = rows)
    } else {
        VirtualTerminal(columns = columns, rows = rows, isTty = false)
    }
}

/**
 * Native Windows Console VT raw-mode [Terminal] using Win32 Console APIs (`ENABLE_VIRTUAL_TERMINAL_PROCESSING`
 * and `ENABLE_VIRTUAL_TERMINAL_INPUT`) with mouse/QuickEdit isolation, live window resize detection,
 * and clean/emergency console restoration.
 */
public class WindowsConsoleTerminal(
    private val hIn: HANDLE,
    private val hOut: HANDLE,
    private val defaultColumns: Int = 80,
    private val defaultRows: Int = 24,
) : Terminal {
    private var savedInMode: UInt? = null
    private var savedOutMode: UInt? = null
    private var savedInputCp: UInt? = null
    private var savedOutputCp: UInt? = null
    private var readerScope: CoroutineScope? = null
    private var readerJob: Job? = null
    private val kittyNegotiator = KittyProtocolNegotiator()
    private val inputTranslator = Win32ConsoleInputTranslator()
    @Volatile
    private var running: Boolean = false
    @Volatile
    private var mouseTrackingEnabled: Boolean = false
    @Volatile
    private var vtpEnabled: Boolean = true
    @Volatile
    private var cachedColumns: Int = defaultColumns.coerceAtLeast(10)
    @Volatile
    private var cachedRows: Int = defaultRows.coerceAtLeast(4)
    @Volatile
    private var cachedOriginLeft: Int = 0
    @Volatile
    private var cachedOriginTop: Int = 0
    @Volatile
    private var cachedColorSupport: TerminalColorSupport? = null
    @Volatile
    private var onBatchStartHook: (() -> Unit)? = null
    @Volatile
    private var onBatchEndHook: (() -> Unit)? = null

    override val isTty: Boolean = true
    override val kittyProtocolActive: Boolean
        get() = kittyNegotiator.isActive
    override val multiplexer: TerminalMultiplexer by lazy {
        detectTerminalMultiplexer(
            tmuxEnv = readWinEnv("TMUX"),
            styEnv = readWinEnv("STY"),
            termEnv = readWinEnv("TERM"),
        )
    }
    override val colorSupport: TerminalColorSupport
        get() = cachedColorSupport ?: computeColorSupport().also { cachedColorSupport = it }

    private fun computeColorSupport(): TerminalColorSupport = detectTerminalColorSupport(
        noColorEnv = readWinEnv("NO_COLOR"),
        forceColorEnv = readWinEnv("FORCE_COLOR"),
        colorTermEnv = readWinEnv("COLORTERM"),
        termEnv = readWinEnv("TERM"),
        termProgramEnv = readWinEnv("TERM_PROGRAM"),
        wtSessionEnv = readWinEnv("WT_SESSION"),
        isWindows = true,
        hasWindowsVtp = vtpEnabled,
    )

    override fun setInputBatchHooks(onBatchStart: () -> Unit, onBatchEnd: () -> Unit) {
        onBatchStartHook = onBatchStart
        onBatchEndHook = onBatchEnd
    }

    private fun readWinEnv(name: String): String? = memScoped {
        val cap = 1024
        val buf = allocArray<UShortVar>(cap)
        val len = GetEnvironmentVariableW(name, buf, cap.convert()).toInt()
        if (len in 1 until cap) buf.toKString() else null
    }

    override val columns: Int
        get() = cachedColumns

    override val rows: Int
        get() = cachedRows

    private fun queryConsoleSize(): Pair<Int, Int> = memScoped {
        val info = alloc<CONSOLE_SCREEN_BUFFER_INFO>()
        if (GetConsoleScreenBufferInfo(hOut, info.ptr) != 0) {
            cachedOriginLeft = info.srWindow.Left.toInt()
            cachedOriginTop = info.srWindow.Top.toInt()
            val cols = (info.srWindow.Right - info.srWindow.Left + 1).coerceAtLeast(10)
            val rows = (info.srWindow.Bottom - info.srWindow.Top + 1).coerceAtLeast(4)
            cachedColumns = cols
            cachedRows = rows
            cols to rows
        } else {
            cachedColumns to cachedRows
        }
    }

    override fun setMouseTracking(enabled: Boolean) {
        mouseTrackingEnabled = enabled
        if (running) {
            applyInputMode(enabled)
            queryConsoleSize()
        }
    }

    private fun applyInputMode(mouseEnabled: Boolean) {
        val orig = savedInMode ?: return
        // Use direct Win32 INPUT_RECORD mode (without ENABLE_VIRTUAL_TERMINAL_INPUT) just like
        // Terminal.jvm.kt so Shift+Tab, Ctrl+Space, Ctrl+-, Shift/Ctrl+Enter, Alt+Numpad, and
        // classic conhost multi-line pastes arrive with full modifier fidelity and zero key loss.
        val base = WIN_ENABLE_WINDOW_INPUT or WIN_ENABLE_EXTENDED_FLAGS
        val next = if (mouseEnabled) {
            base or WIN_ENABLE_MOUSE_INPUT
        } else {
            base or (orig and WIN_ENABLE_QUICK_EDIT_MODE)
        }
        SetConsoleMode(hIn, next)
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (running) return
        running = true
        inputTranslator.reset()
        memScoped {
            val origIn = alloc<DWORDVar>()
            val origOut = alloc<DWORDVar>()
            if (GetConsoleMode(hIn, origIn.ptr) != 0) {
                savedInMode = origIn.value
                applyInputMode(mouseTrackingEnabled)
            }
            if (GetConsoleMode(hOut, origOut.ptr) != 0) {
                savedOutMode = origOut.value
                val vtOut = origOut.value or
                    ENABLE_VIRTUAL_TERMINAL_PROCESSING.toUInt() or
                    DISABLE_NEWLINE_AUTO_RETURN.toUInt()
                vtpEnabled = SetConsoleMode(hOut, vtOut) != 0
            }
        }
        cachedColorSupport = computeColorSupport()
        queryConsoleSize()
        savedInputCp = GetConsoleCP()
        savedOutputCp = GetConsoleOutputCP()
        SetConsoleCP(CP_UTF8.toUInt())
        SetConsoleOutputCP(CP_UTF8.toUInt())

        emergencyInHandle = hIn
        emergencyOutHandle = hOut
        emergencyInMode = savedInMode ?: 0u
        emergencyOutMode = savedOutMode ?: 0u
        emergencyInputCp = savedInputCp ?: 0u
        emergencyOutputCp = savedOutputCp ?: 0u
        emergencyActive = true
        installWinEmergencyHandlersOnce()

        // Enable bracketed paste. In Win32 direct INPUT_RECORD mode, key events already carry
        // full Shift/Ctrl/Alt modifiers natively so Kitty protocol probing is unnecessary.
        write("\u001B[?2004h")

        val stdinBuf = StdinBuffer(
            onData = { seq ->
                if (!kittyNegotiator.handleInput(seq, ::write)) {
                    onInput(seq)
                }
            },
            onPaste = { onInput("$BRACKETED_PASTE_START$it$BRACKETED_PASTE_END") },
            coalescePrintable = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        readerScope = scope
        readerJob = scope.launch {
            var lastSize = queryConsoleSize()
            var resizeCheckTicks = 0
            val keyBatch = ArrayList<Win32ConsoleInputTranslator.KeyEvent>(32)
            val mouseBatch = ArrayList<Win32ConsoleInputTranslator.MouseEventRecord>(32)

            fun flushKeyBatch() {
                if (keyBatch.isEmpty()) return
                val seq = inputTranslator.translateKeyBatch(keyBatch, alreadyInPaste = stdinBuf.isInPaste)
                keyBatch.clear()
                if (seq.isNotEmpty()) {
                    stdinBuf.process(seq)
                }
            }

            fun flushMouseBatch() {
                if (mouseBatch.isEmpty()) return
                val seqs = inputTranslator.translateMouseBatch(mouseBatch, mouseTrackingEnabled = mouseTrackingEnabled)
                mouseBatch.clear()
                for (s in seqs) {
                    stdinBuf.process(s)
                }
            }

            memScoped {
                val records = allocArray<INPUT_RECORD>(64)
                val readCount = alloc<DWORDVar>()
                while (running && isActive) {
                    if (++resizeCheckTicks >= 8) {
                        resizeCheckTicks = 0
                        val curSize = queryConsoleSize()
                        if (curSize != lastSize) {
                            lastSize = curSize
                            onResize()
                        }
                    }
                    val waitRes = WaitForSingleObject(hIn, 25u)
                    if (waitRes == 0xFFFFFFFFu) {
                        // WAIT_FAILED (closed/detached console handle): exit cleanly instead of 100% CPU spin
                        break
                    }
                    if (waitRes == WAIT_OBJECT_0.convert<UInt>()) {
                        readCount.value = 0u
                        if (ReadConsoleInputW(hIn, records, 64u, readCount.ptr) == 0) {
                            break
                        }
                        val n = readCount.value.toInt()
                        if (n <= 0) continue

                        var resized = false
                        var hasDeliverable = false
                        for (i in 0 until n) {
                            val rec = records[i]
                            when (rec.EventType.toInt()) {
                                KEY_EVENT -> {
                                    hasDeliverable = true
                                    break
                                }
                                MOUSE_EVENT -> {
                                    val me = rec.Event.MouseEvent
                                    if (!inputTranslator.isIgnorableMouseRecord(
                                            me.dwButtonState.toInt(),
                                            me.dwEventFlags.toInt(),
                                            mouseTrackingEnabled,
                                        )
                                    ) {
                                        hasDeliverable = true
                                        break
                                    }
                                }
                                WINDOW_BUFFER_SIZE_EVENT -> resized = true
                            }
                        }
                        if (!hasDeliverable) {
                            if (resized && running) {
                                val nextSize = queryConsoleSize()
                                if (nextSize != lastSize) {
                                    lastSize = nextSize
                                    onResize()
                                }
                            }
                            continue
                        }

                        val originLeft = cachedOriginLeft
                        val originTop = cachedOriginTop
                        onBatchStartHook?.invoke()
                        try {
                            for (i in 0 until n) {
                                if (!running) break
                                val rec = records[i]
                                when (rec.EventType.toInt()) {
                                    KEY_EVENT -> {
                                        flushMouseBatch()
                                        val ke = rec.Event.KeyEvent
                                        keyBatch.add(
                                            Win32ConsoleInputTranslator.KeyEvent(
                                                keyDown = ke.bKeyDown != 0,
                                                keyCode = ke.wVirtualKeyCode.toInt() and 0xFFFF,
                                                uchar = (ke.uChar.UnicodeChar.toInt() and 0xFFFF).toChar(),
                                                controlKeyState = ke.dwControlKeyState.toInt(),
                                                repeatCount = (ke.wRepeatCount.toInt() and 0xFFFF).coerceAtLeast(1),
                                            ),
                                        )
                                    }
                                    MOUSE_EVENT -> {
                                        val me = rec.Event.MouseEvent
                                        val btnState = me.dwButtonState.toInt()
                                        val evFlags = me.dwEventFlags.toInt()
                                        if (inputTranslator.isIgnorableMouseRecord(btnState, evFlags, mouseTrackingEnabled)) {
                                            continue
                                        }
                                        flushKeyBatch()
                                        mouseBatch.add(
                                            Win32ConsoleInputTranslator.MouseEventRecord(
                                                x = me.dwMousePosition.X.toInt() - originLeft,
                                                y = me.dwMousePosition.Y.toInt() - originTop,
                                                buttonState = btnState,
                                                controlKeyState = me.dwControlKeyState.toInt(),
                                                eventFlags = evFlags,
                                            ),
                                        )
                                    }
                                    WINDOW_BUFFER_SIZE_EVENT -> resized = true
                                }
                            }
                            flushKeyBatch()
                            flushMouseBatch()
                        } finally {
                            onBatchEndHook?.invoke()
                        }
                        if (resized && running) {
                            val nextSize = queryConsoleSize()
                            if (nextSize != lastSize) {
                                lastSize = nextSize
                                onResize()
                            }
                        }
                        continue
                    }
                    if (stdinBuf.hasPendingInput && !stdinBuf.isInPaste) {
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
    }

    override fun stop() {
        if (!running) return
        running = false
        mouseTrackingEnabled = false
        emergencyActive = false
        readerJob?.cancel()
        readerJob = null
        readerScope?.cancel()
        readerScope = null
        kittyNegotiator.restore(::write)
        write("\u001B[?2004l")
        showCursor()
        savedInMode?.let { SetConsoleMode(hIn, it) }
        savedOutMode?.let { SetConsoleMode(hOut, it) }
        savedInMode = null
        savedOutMode = null
        savedInputCp?.takeIf { it != 0u }?.let { SetConsoleCP(it) }
        savedOutputCp?.takeIf { it != 0u }?.let { SetConsoleOutputCP(it) }
        savedInputCp = null
        savedOutputCp = null
    }

    private val writeLock: TuiLock = createTuiLock()

    override fun write(data: String) {
        if (data.isEmpty()) return
        val bytes = data.encodeToByteArray()
        writeLock.withLock {
            memScoped {
                val writtenVar = alloc<DWORDVar>()
                var offset = 0
                bytes.usePinned { pinned ->
                    while (offset < bytes.size) {
                        val ok = WriteFile(
                            hOut,
                            pinned.addressOf(offset),
                            (bytes.size - offset).toUInt(),
                            writtenVar.ptr,
                            null,
                        ) != 0
                        val n = writtenVar.value.toInt()
                        if (!ok || n <= 0) break
                        offset += n
                    }
                }
            }
        }
    }
}
