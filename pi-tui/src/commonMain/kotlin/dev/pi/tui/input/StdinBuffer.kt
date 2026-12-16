package dev.pi.tui.input

/**
 * Streaming stdin escape-sequence reassembler.
 * Splits raw terminal chunks into complete keystrokes, CSI/OSC/DCS/APC/SS3 sequences,
 * and bracketed paste blocks (`\x1b[200~`..`\x1b[201~`).
 */
public class StdinBuffer(
    private val onData: (String) -> Unit = {},
    private val onPaste: (String) -> Unit = {},
) {
    private val buffer = StringBuilder()
    private var inPaste = false
    private val pasteBuffer = StringBuilder()

    public fun process(chunk: String) {
        if (chunk.isEmpty()) return
        buffer.append(chunk)
        drainComplete()
    }

    public fun flush(): List<String> {
        val flushed = mutableListOf<String>()
        if (inPaste) {
            val content = pasteBuffer.toString()
            pasteBuffer.clear()
            inPaste = false
            onPaste(content)
        }
        if (buffer.isNotEmpty()) {
            val rem = buffer.toString()
            buffer.clear()
            flushed += rem
            onData(rem)
        }
        return flushed
    }

    public fun clear() {
        buffer.clear()
        pasteBuffer.clear()
        inPaste = false
    }

    private fun drainComplete() {
        while (buffer.isNotEmpty()) {
            if (inPaste) {
                val endIdx = buffer.indexOf(BRACKETED_PASTE_END)
                if (endIdx >= 0) {
                    pasteBuffer.append(buffer.substring(0, endIdx))
                    buffer.deleteRange(0, endIdx + BRACKETED_PASTE_END.length)
                    val pasted = pasteBuffer.toString()
                    pasteBuffer.clear()
                    inPaste = false
                    onPaste(pasted)
                    continue
                }
                // Keep trailing tail of potential partial end marker
                val keepTail = BRACKETED_PASTE_END.length - 1
                if (buffer.length > keepTail) {
                    val safeLen = buffer.length - keepTail
                    pasteBuffer.append(buffer.substring(0, safeLen))
                    buffer.deleteRange(0, safeLen)
                }
                return
            }

            if (buffer.startsWith(BRACKETED_PASTE_START)) {
                buffer.deleteRange(0, BRACKETED_PASTE_START.length)
                inPaste = true
                pasteBuffer.clear()
                continue
            }
            if (BRACKETED_PASTE_START.startsWith(buffer.toString())) {
                // Partial bracketed paste start sequence; wait for more bytes
                return
            }

            if (buffer[0] != '\u001B') {
                val c0 = buffer[0]
                val step = if (c0.isHighSurrogate() && buffer.length >= 2 && buffer[1].isLowSurrogate()) 2 else 1
                val token = buffer.substring(0, step)
                buffer.deleteRange(0, step)
                onData(token)
                continue
            }

            // Starts with ESC
            if (buffer.length == 1) {
                // Lone ESC waits for flush or next byte; if buffer arrived as lone ESC chunk, emit via flush or next
                return
            }
            when (buffer[1]) {
                '[' -> {
                    val seqLen = findCsiEnd(buffer)
                    if (seqLen < 0) return
                    val token = buffer.substring(0, seqLen)
                    buffer.deleteRange(0, seqLen)
                    onData(token)
                }
                ']', '_', 'P' -> {
                    val seqLen = findStringTerminatorEnd(buffer)
                    if (seqLen < 0) return
                    val token = buffer.substring(0, seqLen)
                    buffer.deleteRange(0, seqLen)
                    onData(token)
                }
                'O' -> {
                    if (buffer.length < 3) return
                    val token = buffer.substring(0, 3)
                    buffer.deleteRange(0, 3)
                    onData(token)
                }
                else -> {
                    val token = buffer.substring(0, 2)
                    buffer.deleteRange(0, 2)
                    onData(token)
                }
            }
        }
    }

    private fun findCsiEnd(sb: StringBuilder): Int {
        var i = 2
        while (i < sb.length) {
            val c = sb[i].code
            if (c in 0x40..0x7E) return i + 1
            i++
        }
        return -1
    }

    private fun findStringTerminatorEnd(sb: StringBuilder): Int {
        var i = 2
        while (i < sb.length) {
            if (sb[i] == '\u0007') return i + 1
            if (sb[i] == '\u001B' && i + 1 < sb.length && sb[i + 1] == '\\') return i + 2
            i++
        }
        return -1
    }
}
