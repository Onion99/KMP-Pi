package dev.pi.ai.util

/** One decoded Server-Sent Event. */
public data class ServerSentEvent(
    val event: String?,
    val data: String,
    val raw: List<String>,
    val id: String? = null,
    val retryMs: Long? = null,
)

/**
 * Incremental UTF-8 Server-Sent Events decoder supporting LF, CRLF, and CR line endings
 * across arbitrary chunk boundaries. Mirrors TS `@earendil-works/pi-ai` `SseDecoder`.
 */
public class SseDecoder {
    private val pendingBytes = mutableListOf<Byte>()
    private var pendingLine = StringBuilder()
    private var skipLeadingLf = false
    private var eventName: String? = null
    private var eventId: String? = null
    private var eventRetryMs: Long? = null
    private val dataLines = mutableListOf<String>()
    private val rawLines = mutableListOf<String>()

    /** Feed next chunk of UTF-8 bytes and return any completed SSE events. */
    public fun push(bytes: ByteArray, length: Int = bytes.size): List<ServerSentEvent> {
        if (length <= 0) return emptyList()
        val combined = if (pendingBytes.isEmpty()) {
            if (length == bytes.size) bytes else bytes.copyOf(length)
        } else {
            val out = ByteArray(pendingBytes.size + length)
            for (i in pendingBytes.indices) out[i] = pendingBytes[i]
            bytes.copyInto(out, destinationOffset = pendingBytes.size, startIndex = 0, endIndex = length)
            pendingBytes.clear()
            out
        }

        val validLen = completeUtf8PrefixLength(combined)
        if (validLen < combined.size) {
            for (i in validLen until combined.size) {
                pendingBytes.add(combined[i])
            }
        }
        if (validLen == 0) return emptyList()
        return decodeText(combined.decodeToString(0, validLen))
    }

    /** Push a decoded UTF-8 text chunk directly. */
    public fun pushText(text: String): List<ServerSentEvent> = decodeText(text)

    /** Flush any remaining buffered bytes, incomplete line, and pending event. */
    public fun end(): List<ServerSentEvent> {
        val events = mutableListOf<ServerSentEvent>()
        if (pendingBytes.isNotEmpty()) {
            val leftover = ByteArray(pendingBytes.size) { pendingBytes[it] }
            pendingBytes.clear()
            events += decodeText(leftover.decodeToString())
        }
        if (pendingLine.isNotEmpty()) {
            decodeLine(pendingLine.toString())?.let { events += it }
            pendingLine.clear()
        }
        skipLeadingLf = false
        flush()?.let { events += it }
        return events
    }

    private fun decodeText(text: String): List<ServerSentEvent> {
        if (text.isEmpty()) return emptyList()
        val events = mutableListOf<ServerSentEvent>()
        var start = if (skipLeadingLf && text[0] == '\n') 1 else 0
        skipLeadingLf = false
        var i = start
        while (i < text.length) {
            val ch = text[i]
            if (ch != '\r' && ch != '\n') {
                i++
                continue
            }
            val line = if (pendingLine.isEmpty()) {
                text.substring(start, i)
            } else {
                pendingLine.append(text, start, i)
                val built = pendingLine.toString()
                pendingLine.clear()
                built
            }
            decodeLine(line)?.let { events += it }
            if (ch == '\r') {
                if (i + 1 == text.length) {
                    skipLeadingLf = true
                } else if (text[i + 1] == '\n') {
                    i++
                }
            }
            start = i + 1
            i = start
        }
        if (start < text.length) {
            pendingLine.append(text, start, text.length)
        }
        return events
    }

    private fun decodeLine(line: String): ServerSentEvent? {
        if (line.isEmpty()) return flush()
        rawLines += line
        if (line.startsWith(':')) return null
        val colon = line.indexOf(':')
        val field = if (colon == -1) line else line.substring(0, colon)
        var value = if (colon == -1) "" else line.substring(colon + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "event" -> eventName = value
            "data" -> dataLines += value
            "id" -> if ('\u0000' !in value) eventId = value
            "retry" -> value.trim().toLongOrNull()?.takeIf { it >= 0L }?.let { eventRetryMs = it }
        }
        return null
    }

    private fun flush(): ServerSentEvent? {
        if (eventName == null && dataLines.isEmpty() && eventId == null && eventRetryMs == null) {
            rawLines.clear()
            return null
        }
        val ev = ServerSentEvent(
            event = eventName,
            data = dataLines.joinToString("\n"),
            raw = rawLines.toList(),
            id = eventId,
            retryMs = eventRetryMs,
        )
        eventName = null
        eventId = null
        eventRetryMs = null
        dataLines.clear()
        rawLines.clear()
        return ev
    }
}

/**
 * Finds the longest prefix of [bytes] ending on a complete UTF-8 codepoint boundary,
 * so multi-byte sequences split across network chunks never produce U+FFFD corruption.
 */
private fun completeUtf8PrefixLength(bytes: ByteArray): Int {
    if (bytes.isEmpty()) return 0
    val len = bytes.size
    var i = len - 1
    // Scan back up to 3 continuation bytes (10xxxxxx)
    var continuations = 0
    while (i >= 0 && (bytes[i].toInt() and 0xC0) == 0x80 && continuations < 3) {
        continuations++
        i--
    }
    if (i < 0) return len // malformed anyway, let decoder handle
    val lead = bytes[i].toInt() and 0xFF
    val expectedLen = when {
        lead < 0x80 -> 1
        (lead and 0xE0) == 0xC0 -> 2
        (lead and 0xF0) == 0xE0 -> 3
        (lead and 0xF8) == 0xF0 -> 4
        else -> 1
    }
    val available = len - i
    return if (available < expectedLen) i else len
}
