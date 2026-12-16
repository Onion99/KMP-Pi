package dev.pi.tui.core

import dev.pi.tui.input.BRACKETED_PASTE_END
import dev.pi.tui.input.BRACKETED_PASTE_START
import dev.pi.tui.input.StdinBuffer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    JvmProcessTerminal(defaultColumns = columns, defaultRows = rows)

/**
 * JVM terminal driver supporting ANSI rendering, Unix raw mode via `stty`, bracketed paste,
 * and automatic graceful line-mode fallback on non-TTY / Windows consoles.
 */
public class JvmProcessTerminal(
    private val defaultColumns: Int = 100,
    private val defaultRows: Int = 30,
) : Terminal {
    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    private var _columns: Int = detectColumns(defaultColumns)
    private var _rows: Int = detectRows(defaultRows)
    private var running = false
    private var rawModeEnabled = false
    private var savedStty: String? = null
    private var readerThread: Thread? = null

    override val columns: Int get() = _columns
    override val rows: Int get() = _rows
    override val isTty: Boolean get() = System.console() != null

    override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
        if (running) return
        running = true
        _columns = detectColumns(defaultColumns)
        _rows = detectRows(defaultRows)

        if (!isWindows && isTty) {
            rawModeEnabled = enableUnixRawMode()
        }

        if (rawModeEnabled) {
            write("\u001B[?2004h") // enable bracketed paste
        }

        val stdinBuffer = StdinBuffer(
            onData = { seq -> onInput(seq) },
            onPaste = { pasted -> onInput("$BRACKETED_PASTE_START$pasted$BRACKETED_PASTE_END") },
        )

        readerThread = thread(start = true, isDaemon = true, name = "pi-tui-stdin") {
            try {
                if (rawModeEnabled) {
                    val input = System.`in`
                    val buf = ByteArray(1024)
                    while (running) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val chunk = String(buf, 0, n, StandardCharsets.UTF_8)
                            stdinBuffer.process(chunk)
                            // Flush lone ESC immediately if chunk was a single escape byte
                            if (n == 1 && buf[0] == 0x1B.toByte()) {
                                stdinBuffer.flush()
                            }
                        }
                    }
                } else {
                    // Portable line-mode fallback (Windows / redirected stdin / IDE console)
                    val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
                    while (running) {
                        val line = reader.readLine() ?: break
                        for (ch in line) onInput(ch.toString())
                        onInput("\r")
                    }
                    // EOF on non-raw stdin -> signal Ctrl+D to exit gracefully
                    if (running) onInput("\u0004")
                }
            } catch (_: Throwable) {
                // Stream closed on shutdown
            }
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        if (rawModeEnabled) {
            runCatching { write("\u001B[?2004l") }
            restoreUnixStty()
            rawModeEnabled = false
        }
        runCatching { showCursor() }
        runCatching { readerThread?.interrupt() }
        readerThread = null
    }

    override fun write(data: String) {
        synchronized(System.out) {
            System.out.print(data)
            System.out.flush()
        }
    }

    private fun enableUnixRawMode(): Boolean = runCatching {
        val saveProc = ProcessBuilder("/bin/sh", "-c", "stty -g < /dev/tty").start()
        val saved = saveProc.inputStream.bufferedReader().readText().trim()
        if (saveProc.waitFor() == 0 && saved.isNotBlank()) {
            savedStty = saved
            val rawProc = ProcessBuilder("/bin/sh", "-c", "stty raw -echo < /dev/tty").start()
            rawProc.waitFor() == 0
        } else {
            false
        }
    }.getOrDefault(false)

    private fun restoreUnixStty() {
        val saved = savedStty ?: return
        savedStty = null
        runCatching {
            ProcessBuilder("/bin/sh", "-c", "stty '$saved' < /dev/tty").start().waitFor()
        }
    }

    private fun detectColumns(fallback: Int): Int {
        System.getenv("COLUMNS")?.toIntOrNull()?.takeIf { it >= 20 }?.let { return it }
        if (!isWindows) {
            runCatching {
                val p = ProcessBuilder("/bin/sh", "-c", "stty size < /dev/tty").start()
                val out = p.inputStream.bufferedReader().readText().trim()
                if (p.waitFor() == 0) {
                    out.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()?.takeIf { it >= 20 }?.let { return it }
                }
            }
        }
        return fallback
    }

    private fun detectRows(fallback: Int): Int {
        System.getenv("LINES")?.toIntOrNull()?.takeIf { it >= 6 }?.let { return it }
        if (!isWindows) {
            runCatching {
                val p = ProcessBuilder("/bin/sh", "-c", "stty size < /dev/tty").start()
                val out = p.inputStream.bufferedReader().readText().trim()
                if (p.waitFor() == 0) {
                    out.split(Regex("\\s+")).getOrNull(0)?.toIntOrNull()?.takeIf { it >= 6 }?.let { return it }
                }
            }
        }
        return fallback
    }
}
