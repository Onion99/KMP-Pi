package dev.pik.tui.input

/**
 * Streaming stdin escape-sequence reassembler.
 * Splits raw terminal chunks into complete keystrokes, CSI/OSC/DCS/APC/SS3 sequences,
 * and bracketed paste blocks (`\x1b[200~`..`\x1b[201~`).
 */
public class StdinBuffer(
    private val onData: (String) -> Unit = {},
    private val onPaste: (String) -> Unit = {},
    private val coalescePrintable: Boolean = false,
    private val maxPasteChars: Int = MAX_BRACKETED_PASTE_LENGTH,
) {
    private val buffer = StringBuilder()
    private var readPos = 0
    private var inPaste = false
    private var pasteOverflowDiscard = false
    private val pasteBuffer = StringBuilder()

    public val isInPaste: Boolean get() = inPaste
    public val hasPendingInput: Boolean get() = remaining() > 0

    private fun remaining(): Int = buffer.length - readPos

    private fun consume(count: Int) {
        readPos += count
        if (readPos >= buffer.length) {
            buffer.clear()
            readPos = 0
        } else if (readPos >= 4096 && readPos * 2 >= buffer.length) {
            buffer.deleteRange(0, readPos)
            readPos = 0
        }
    }

    public fun process(chunk: String) {
        if (chunk.isEmpty()) return
        buffer.append(chunk)
        drainComplete()
    }

    /**
     * Flushes any incomplete non-paste escape sequence (e.g. lone `ESC`, `Alt+]`, `Alt+P`, `Alt+_`)
     * after an inter-byte read timeout, without prematurely terminating an active bracketed paste.
     */
    public fun flushIncompleteSequence(): List<String> {
        if (inPaste || remaining() == 0) return emptyList()
        val rem = buffer.substring(readPos, buffer.length)
        buffer.clear()
        readPos = 0
        // Double-ESC (`\x1b\x1b`) left buffered waiting for `[`/`O` must emit two distinct Escape events
        // rather than a single unparseable `"\u001B\u001B"` token.
        if (rem.length >= 2 && rem.all { it == '\u001B' }) {
            val out = List(rem.length) { "\u001B" }
            for (esc in out) onData(esc)
            return out
        }
        onData(rem)
        return listOf(rem)
    }

    public fun flush(): List<String> {
        val flushed = mutableListOf<String>()
        if (inPaste) {
            if (remaining() > 0) {
                pasteBuffer.append(buffer, readPos, buffer.length)
                buffer.clear()
                readPos = 0
            }
            val content = pasteBuffer.toString()
            pasteBuffer.clear()
            inPaste = false
            onPaste(content)
        }
        if (remaining() > 0) {
            val rem = buffer.substring(readPos, buffer.length)
            buffer.clear()
            readPos = 0
            if (rem.length >= 2 && rem.all { it == '\u001B' }) {
                repeat(rem.length) {
                    flushed += "\u001B"
                    onData("\u001B")
                }
            } else {
                flushed += rem
                onData(rem)
            }
        }
        return flushed
    }

    public fun clear() {
        buffer.clear()
        readPos = 0
        pasteBuffer.clear()
        inPaste = false
        pasteOverflowDiscard = false
    }

    private fun drainComplete() {
        while (remaining() > 0) {
            if (inPaste) {
                val endIdx = indexOfInBuffer(BRACKETED_PASTE_END, readPos)
                val ctrlCIdx = indexOfCharInBuffer('\u0003', readPos, if (endIdx >= 0) endIdx else buffer.length)
                if (ctrlCIdx >= 0) {
                    // Escape hatch: unclosed bracketed paste must never swallow Ctrl+C or wedge terminal input.
                    pasteBuffer.clear()
                    inPaste = false
                    pasteOverflowDiscard = false
                    consume(ctrlCIdx - readPos + 1)
                    onData("\u0003")
                    continue
                }
                if (endIdx >= 0) {
                    val alreadyEmitted = pasteOverflowDiscard
                    if (!alreadyEmitted) {
                        val tailRoom = (maxPasteChars - pasteBuffer.length).coerceAtLeast(0)
                        val appendLen = minOf(endIdx - readPos, tailRoom)
                        if (appendLen > 0) {
                            pasteBuffer.append(buffer, readPos, readPos + appendLen)
                        }
                    }
                    consume((endIdx - readPos) + BRACKETED_PASTE_END.length)
                    val pasted = if (!alreadyEmitted) pasteBuffer.toString() else null
                    pasteBuffer.clear()
                    inPaste = false
                    pasteOverflowDiscard = false
                    if (pasted != null) {
                        onPaste(pasted)
                    }
                    continue
                }
                val keepTail = BRACKETED_PASTE_END.length - 1
                val rem = remaining()
                if (rem > keepTail) {
                    val safeLen = rem - keepTail
                    if (pasteOverflowDiscard) {
                        // Silently discard overflowed paste body until BRACKETED_PASTE_END arrives
                        // so embedded CR/LF/commands can NEVER jailbreak into live keystrokes.
                        consume(safeLen)
                        continue
                    }
                    val room = maxPasteChars - pasteBuffer.length
                    if (safeLen > room) {
                        if (room > 0) {
                            pasteBuffer.append(buffer, readPos, readPos + room)
                        }
                        consume(safeLen)
                        val pasted = pasteBuffer.toString()
                        pasteBuffer.clear()
                        pasteOverflowDiscard = true
                        onPaste(pasted)
                        continue
                    }
                    pasteBuffer.append(buffer, readPos, readPos + safeLen)
                    consume(safeLen)
                }
                return
            }

            if (startsWithAt(BRACKETED_PASTE_START)) {
                consume(BRACKETED_PASTE_START.length)
                inPaste = true
                pasteOverflowDiscard = false
                pasteBuffer.clear()
                continue
            }
            if (isPrefixOfPasteStart()) {
                return
            }

            val c0 = buffer[readPos]
            if (c0 != '\u001B') {
                if (c0.isHighSurrogate() && remaining() == 1) {
                    // Wait for trailing low surrogate (or flushIncompleteSequence) before emitting.
                    return
                }
                if (coalescePrintable && isCoalescablePrintable(c0)) {
                    var end = readPos + 1
                    val limit = minOf(buffer.length, readPos + MAX_COALESCED_RUN_LENGTH)
                    while (end < limit && isCoalescablePrintable(buffer[end])) {
                        end++
                    }
                    // Keep trailing unpaired high surrogate in buffer (at end of chunk or across MAX_COALESCED_RUN_LENGTH)
                    if (end > readPos && buffer[end - 1].isHighSurrogate() &&
                        (end == buffer.length || buffer[end].isLowSurrogate())
                    ) {
                        end--
                    }
                    if (end <= readPos) return
                    val count = end - readPos
                    val token = buffer.substring(readPos, end)
                    consume(count)
                    onData(token)
                    continue
                }
                val step = if (c0.isHighSurrogate() && remaining() >= 2 && buffer[readPos + 1].isLowSurrogate()) 2 else 1
                val token = buffer.substring(readPos, readPos + step)
                consume(step)
                onData(token)
                continue
            }

            if (remaining() == 1) {
                return
            }
            when (buffer[readPos + 1]) {
                '\u001B' -> {
                    // Double-ESC / Alt+Arrow (e.g. `\x1b\x1b[A` or `\x1b\x1bOA` in macOS Terminal/screen/rxvt).
                    if (remaining() == 2) return
                    when (buffer[readPos + 2]) {
                        '[' -> {
                            // Do not merge a preceding standalone ESC with BRACKETED_PASTE_START (`\x1b\x1b[200~`).
                            val remAfterEsc = remaining() - 1
                            val matchLen = minOf(remAfterEsc, BRACKETED_PASTE_START.length)
                            var matchesPastePrefix = true
                            for (k in 0 until matchLen) {
                                if (buffer[readPos + 1 + k] != BRACKETED_PASTE_START[k]) {
                                    matchesPastePrefix = false
                                    break
                                }
                            }
                            if (matchesPastePrefix) {
                                if (remAfterEsc < BRACKETED_PASTE_START.length) return
                                consume(1)
                                onData("\u001B")
                                continue
                            }
                            val innerLen = findCsiEnd(buffer, readPos + 1)
                            if (innerLen < 0) return
                            val totalLen = 1 + innerLen
                            val token = buffer.substring(readPos, readPos + totalLen)
                            consume(totalLen)
                            onData(token)
                        }
                        'O' -> {
                            if (remaining() < 4) return
                            val token = buffer.substring(readPos, readPos + 4)
                            consume(4)
                            onData(token)
                        }
                        else -> {
                            // Standalone ESC followed by another ESC sequence -> emit first ESC only
                            consume(1)
                            onData("\u001B")
                        }
                    }
                }
                '[' -> {
                    val seqLen = findCsiEnd(buffer, readPos)
                    if (seqLen < 0) return
                    val token = buffer.substring(readPos, readPos + seqLen)
                    consume(seqLen)
                    onData(token)
                }
                ']', '_', 'P' -> {
                    val seqLen = findStringTerminatorEnd(buffer, readPos)
                    if (seqLen < 0) return
                    val token = buffer.substring(readPos, readPos + seqLen)
                    consume(seqLen)
                    onData(token)
                }
                'O' -> {
                    if (remaining() < 3) return
                    val token = buffer.substring(readPos, readPos + 3)
                    consume(3)
                    onData(token)
                }
                else -> {
                    val token = buffer.substring(readPos, readPos + 2)
                    consume(2)
                    onData(token)
                }
            }
        }
    }

    private fun startsWithAt(prefix: String): Boolean {
        if (remaining() < prefix.length) return false
        for (i in prefix.indices) {
            if (buffer[readPos + i] != prefix[i]) return false
        }
        return true
    }

    private fun isPrefixOfPasteStart(): Boolean {
        val rem = remaining()
        if (rem <= 0 || rem >= BRACKETED_PASTE_START.length) return false
        for (i in 0 until rem) {
            if (buffer[readPos + i] != BRACKETED_PASTE_START[i]) return false
        }
        return true
    }

    private fun indexOfInBuffer(needle: String, from: Int): Int {
        val maxStart = buffer.length - needle.length
        if (from > maxStart) return -1
        val first = needle[0]
        var i = from
        while (i <= maxStart) {
            if (buffer[i] == first) {
                var match = true
                for (j in 1 until needle.length) {
                    if (buffer[i + j] != needle[j]) {
                        match = false
                        break
                    }
                }
                if (match) return i
            }
            i++
        }
        return -1
    }

    private fun isCoalescablePrintable(c: Char): Boolean {
        val code = c.code
        return code >= 0x20 && code != 0x7F && code !in 0x80..0x9F
    }

    private fun findCsiEnd(sb: StringBuilder, start: Int): Int {
        // X10 mouse event is always 6 bytes: ESC [ M cb cx cy
        if (start + 2 < sb.length && sb[start + 2] == 'M') {
            return if (sb.length - start >= 6) 6 else -1
        }
        var i = start + 2
        val limit = minOf(sb.length, start + MAX_CSI_SEQUENCE_LENGTH)
        while (i < limit) {
            val c = sb[i].code
            if (c in 0x40..0x7E) return (i - start) + 1
            i++
        }
        // Safety valve: release malformed/unterminated CSI prefix so input never wedges or scans O(N^2)
        if (sb.length - start >= MAX_CSI_SEQUENCE_LENGTH) return 2
        return -1
    }

    private fun findStringTerminatorEnd(sb: StringBuilder, start: Int): Int {
        var i = start + 2
        val limit = minOf(sb.length, start + MAX_STRING_SEQUENCE_LENGTH)
        while (i < limit) {
            if (sb[i] == '\u0007') return (i - start) + 1
            if (sb[i] == '\u001B' && i + 1 < sb.length && sb[i + 1] == '\\') return (i - start) + 2
            i++
        }
        // Safety valve: if an unterminated OSC/DCS/APC sequence grows unboundedly without BEL/ST,
        // release the 2-byte Alt+]/Alt+P/Alt+_ prefix so subsequent input is never permanently wedged.
        if (sb.length - start >= MAX_STRING_SEQUENCE_LENGTH) return 2
        return -1
    }

    private fun indexOfCharInBuffer(target: Char, from: Int, toExclusive: Int): Int {
        for (i in from until toExclusive) {
            if (buffer[i] == target) return i
        }
        return -1
    }

    private companion object {
        private const val MAX_CSI_SEQUENCE_LENGTH: Int = 256
        private const val MAX_STRING_SEQUENCE_LENGTH: Int = 4096
        private const val MAX_COALESCED_RUN_LENGTH: Int = 4096
        internal const val MAX_BRACKETED_PASTE_LENGTH: Int = 2 * 1024 * 1024
    }
}
