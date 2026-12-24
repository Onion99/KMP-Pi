@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.tui.core

import dev.pi.tui.input.BRACKETED_PASTE_END
import dev.pi.tui.input.BRACKETED_PASTE_START
import dev.pi.tui.input.KittyProtocolNegotiator
import dev.pi.tui.input.StdinBuffer
import dev.pi.tui.input.TerminalMultiplexer
import dev.pi.tui.input.detectTerminalMultiplexer
import dev.pi.tui.input.shouldProbeKittyProtocol
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.toKString
import platform.windows.GetEnvironmentVariableW
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.windows.CONSOLE_SCREEN_BUFFER_INFO
import platform.windows.CP_UTF8
import platform.windows.DISABLE_NEWLINE_AUTO_RETURN
import platform.windows.DWORDVar
import platform.windows.ENABLE_ECHO_INPUT
import platform.windows.ENABLE_LINE_INPUT
import platform.windows.ENABLE_PROCESSED_INPUT
import platform.windows.ENABLE_VIRTUAL_TERMINAL_INPUT
import platform.windows.ENABLE_VIRTUAL_TERMINAL_PROCESSING
import platform.windows.GetConsoleCP
import platform.windows.GetConsoleMode
import platform.windows.GetConsoleOutputCP
import platform.windows.GetConsoleScreenBufferInfo
import platform.windows.GetNumberOfConsoleInputEvents
import platform.windows.GetStdHandle
import platform.windows.HANDLE
import platform.windows.INPUT_RECORD
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.KEY_EVENT
import platform.windows.PeekConsoleInputW
import platform.windows.ReadConsoleInputW
import platform.windows.ReadFile
import platform.windows.STD_INPUT_HANDLE
import platform.windows.STD_OUTPUT_HANDLE
import platform.windows.SetConsoleCP
import platform.windows.SetConsoleMode
import platform.windows.SetConsoleOutputCP
import platform.windows.WAIT_OBJECT_0
import platform.windows.WINDOW_BUFFER_SIZE_EVENT
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile
import kotlin.concurrent.Volatile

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
 * and `ENABLE_VIRTUAL_TERMINAL_INPUT`) with live window resize detection and clean mode restoration.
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
    @Volatile
    private var running: Boolean = false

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

    private fun readWinEnv(name: String): String? = memScoped {
        val cap = 1024
        val buf = allocArray<UShortVar>(cap)
        val len = GetEnvironmentVariableW(name, buf, cap.convert()).toInt()
        if (len in 1 until cap) buf.toKString() else null
    }

    override val columns: Int
        get() = queryConsoleSize().first

    override val rows: Int
        get() = queryConsoleSize().second

    private fun queryConsoleSize(): Pair<Int, Int> = memScoped {
        val info = alloc<CONSOLE_SCREEN_BUFFER_INFO>()
        if (GetConsoleScreenBufferInfo(hOut, info.ptr) != 0) {
            val cols = (info.srWindow.Right - info.srWindow.Left + 1).coerceAtLeast(10)
            val rows = (info.srWindow.Bottom - info.srWindow.Top + 1).coerceAtLeast(4)
            cols to rows
        } else {
            defaultColumns to defaultRows
        }
    }

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (running) return
        running = true
        memScoped {
            val origIn = alloc<DWORDVar>()
            val origOut = alloc<DWORDVar>()
            if (GetConsoleMode(hIn, origIn.ptr) != 0) {
                savedInMode = origIn.value
                val rawIn = (origIn.value and (ENABLE_LINE_INPUT or ENABLE_ECHO_INPUT or ENABLE_PROCESSED_INPUT).inv().toUInt()) or
                    ENABLE_VIRTUAL_TERMINAL_INPUT.toUInt()
                SetConsoleMode(hIn, rawIn)
            }
            if (GetConsoleMode(hOut, origOut.ptr) != 0) {
                savedOutMode = origOut.value
                val vtOut = origOut.value or
                    ENABLE_VIRTUAL_TERMINAL_PROCESSING.toUInt() or
                    DISABLE_NEWLINE_AUTO_RETURN.toUInt()
                SetConsoleMode(hOut, vtOut)
            }
        }
        savedInputCp = GetConsoleCP()
        savedOutputCp = GetConsoleOutputCP()
        SetConsoleCP(CP_UTF8.toUInt())
        SetConsoleOutputCP(CP_UTF8.toUInt())
        write("\u001B[?2004h")
        if (shouldProbeKittyProtocol(readWinEnv("TERM"), readWinEnv("PI_DISABLE_KITTY_PROTOCOL"))) {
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
            var lastSize = queryConsoleSize()
            var pendingIdleTicks = 0
            val rawBuf = ByteArray(1024)
            while (running && isActive) {
                val curSize = queryConsoleSize()
                if (curSize != lastSize) {
                    lastSize = curSize
                    onResize()
                }
                val waitRes = WaitForSingleObject(hIn, 25u)
                if (waitRes == 0xFFFFFFFFu) {
                    // WAIT_FAILED (closed/detached console handle): exit cleanly instead of 100% CPU spin
                    break
                }
                if (waitRes == WAIT_OBJECT_0.convert<UInt>()) {
                    val hasKeyInput = drainNonKeyConsoleRecords {
                        val nextSize = queryConsoleSize()
                        if (nextSize != lastSize) {
                            lastSize = nextSize
                            onResize()
                        }
                    }
                    if (hasKeyInput) {
                        val readCount = memScoped {
                            val bytesRead = alloc<DWORDVar>()
                            val ok = rawBuf.usePinned { pinned ->
                                ReadFile(hIn, pinned.addressOf(0), rawBuf.size.toUInt(), bytesRead.ptr, null) != 0
                            }
                            if (ok) bytesRead.value.toInt() else 0
                        }
                        if (readCount > 0) {
                            pendingIdleTicks = 0
                            val decoded = utf8Decoder.decode(rawBuf, readCount)
                            if (decoded.isNotEmpty()) stdinBuf.process(decoded)
                        } else {
                            delay(5L)
                        }
                    }
                    // Non-key/key-up records wake WaitForSingleObject at 0ms; never flush ESC early!
                    continue
                }
                if (stdinBuf.hasPendingInput && !stdinBuf.isInPaste) {
                    pendingIdleTicks++
                    if (pendingIdleTicks >= 1) {
                        pendingIdleTicks = 0
                        stdinBuf.flushIncompleteSequence()
                    }
                }
            }
        }
    }

    /**
     * Inspects queued Win32 console input records and consumes non-key records (`WINDOW_BUFFER_SIZE_EVENT`,
     * `FOCUS_EVENT`, `MENU_EVENT`, etc.) as well as key-release / modifier-only `KEY_EVENT` records
     * (which yield 0 bytes from `ReadFile`) so `ReadFile` never stalls waiting on non-character input.
     * Returns `true` only when a character-producing key-down `KEY_EVENT` is at the head of the queue.
     */
    private fun drainNonKeyConsoleRecords(onWindowEvent: () -> Unit): Boolean = memScoped {
        val count = alloc<DWORDVar>()
        val rec = alloc<INPUT_RECORD>()
        val readCount = alloc<DWORDVar>()
        while (running) {
            if (GetNumberOfConsoleInputEvents(hIn, count.ptr) == 0 || count.value == 0u) {
                return false
            }
            if (PeekConsoleInputW(hIn, rec.ptr, 1u, readCount.ptr) == 0 || readCount.value == 0u) {
                return false
            }
            val evType = rec.EventType.toInt()
            if (evType == KEY_EVENT) {
                val ke = rec.Event.KeyEvent
                if (ke.bKeyDown != 0) {
                    val ch = ke.uChar.UnicodeChar.toInt()
                    val vk = ke.wVirtualKeyCode.toInt()
                    // Keep character-producing keys AND explicit VT-producing navigation/function keys
                    // (PgUp/PgDn/End/Home/Arrows/Insert/Delete/F1-F12). Reject non-VT VKs (PrintScreen,
                    // Pause, Media/Volume, Apps, F13-F24, LShift-RMenu) so ReadFile() never stalls.
                    val isVtNavigationKey = (vk in 0x21..0x28) || vk == 0x2D || vk == 0x2E || (vk in 0x70..0x7B)
                    if (ch != 0 || isVtNavigationKey) {
                        return true
                    }
                }
            }
            // Consume non-character / non-key record so it does not stall ReadFile
            if (ReadConsoleInputW(hIn, rec.ptr, 1u, readCount.ptr) == 0 || readCount.value == 0u) {
                return false
            }
            if (evType == WINDOW_BUFFER_SIZE_EVENT) {
                onWindowEvent()
            }
        }
        false
    }

    override fun stop() {
        if (!running) return
        running = false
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

    override fun write(data: String) {
        if (data.isEmpty()) return
        val bytes = data.encodeToByteArray()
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
