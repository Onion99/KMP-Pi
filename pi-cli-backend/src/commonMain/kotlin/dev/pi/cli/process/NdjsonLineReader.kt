package dev.pi.cli.process

import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock

/**
 * Bounded NDJSON line splitter and rolling stderr tail buffer.
 * Protects against unbounded memory growth when external CLIs emit huge stdout lines or noisy stderr.
 */
public class NdjsonLineReader(
    private val maxLineChars: Int = 8 * 1024 * 1024,
    private val maxStderrChars: Int = 16 * 1024,
    private val onLine: (String) -> Unit,
    private val onOverflowLine: ((Int) -> Unit)? = null,
) {
    private val stdoutBuf = StringBuilder(4096)
    private var droppingCurrentLine = false
    private var droppedCharCount = 0

    private val stderrLock: PiLock = createPiLock()
    private val stderrBuf = StringBuilder(2048)

    public fun feedStdout(chunk: String) {
        if (chunk.isEmpty()) return
        var start = 0
        val len = chunk.length
        while (start < len) {
            val nl = chunk.indexOf('\n', start)
            if (nl < 0) {
                appendRangeToLineBuffer(chunk, start, len)
                return
            }
            // Fast path: complete line inside this chunk with empty carry-over buffer -> single substring slice.
            if (stdoutBuf.isEmpty() && !droppingCurrentLine) {
                var end = nl
                while (end > start && chunk[end - 1] == '\r') {
                    end--
                }
                val lineLen = end - start
                if (lineLen > maxLineChars) {
                    onOverflowLine?.invoke(nl - start)
                } else if (lineLen > 0) {
                    onLine(chunk.substring(start, end))
                }
            } else {
                appendRangeToLineBuffer(chunk, start, nl)
                flushLine()
            }
            start = nl + 1
        }
    }

    public fun finishStdout() {
        if (stdoutBuf.isNotEmpty() || droppingCurrentLine) {
            flushLine()
        }
    }

    public fun feedStderr(chunk: String) {
        if (chunk.isEmpty()) return
        stderrLock.withLock {
            stderrBuf.append(chunk)
            if (stderrBuf.length > maxStderrChars) {
                val excess = stderrBuf.length - maxStderrChars
                stderrBuf.deleteRange(0, excess)
            }
        }
    }

    public fun stderrTail(): String = stderrLock.withLock { stderrBuf.toString() }

    private fun appendRangeToLineBuffer(chunk: String, start: Int, end: Int) {
        val partLen = end - start
        if (partLen <= 0) return
        if (droppingCurrentLine) {
            droppedCharCount += partLen
            return
        }
        if (stdoutBuf.length + partLen > maxLineChars) {
            droppingCurrentLine = true
            droppedCharCount = stdoutBuf.length + partLen
            stdoutBuf.clear()
            return
        }
        stdoutBuf.append(chunk, start, end)
    }

    private fun flushLine() {
        if (droppingCurrentLine) {
            val total = droppedCharCount
            droppingCurrentLine = false
            droppedCharCount = 0
            onOverflowLine?.invoke(total)
            return
        }
        var end = stdoutBuf.length
        while (end > 0 && stdoutBuf[end - 1] == '\r') {
            end--
        }
        val line = stdoutBuf.substring(0, end)
        stdoutBuf.clear()
        if (line.isNotEmpty()) {
            onLine(line)
        }
    }
}
