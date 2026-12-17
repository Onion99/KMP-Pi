package dev.pi.ai.util

/** One decoded Server-Sent Event. */
public data class ServerSentEvent(
    val event: String?,
    val data: String,
    val raw: List<String>,
    val id: String? = null,
    val retryMs: Long? = null,
)

/** Thrown by [SseDecoder] when a single incoming SSE event exceeds `maxEventBytes`. */
public class SseEventTooLargeException(
    public val maxBytes: Int,
    message: String = "SSE event exceeds maxEventBytes ($maxBytes)",
) : IllegalStateException(message)

/**
 * Incremental UTF-8 Server-Sent Events decoder supporting LF, CRLF, and CR line endings
 * across arbitrary chunk boundaries. Mirrors TS `@earendil-works/pi-ai` `SseDecoder`.
 */
public class SseDecoder(
    private val captureRaw: Boolean = false,
    private val maxEventBytes: Int = Int.MAX_VALUE,
) {
    private val pendingBytes = ByteArray(4)
    private var pendingByteCount = 0
    private var combineScratch: ByteArray? = null
    private var seenAnyText = false
    private var pendingLine = StringBuilder()
    private var pendingLineHighWater = 0
    private var currentEventBytes = 0
    private var skipLeadingLf = false
    private var eventName: String? = null
    private var eventId: String? = null
    private var eventRetryMs: Long? = null
    private val dataLines = mutableListOf<String>()
    private val rawLines = mutableListOf<String>()

    /** Feed next chunk of UTF-8 bytes and return any completed SSE events. */
    public fun push(bytes: ByteArray, length: Int = bytes.size): List<ServerSentEvent> {
        if (length <= 0) return emptyList()
        val combinedLen = pendingByteCount + length
        val combined = if (pendingByteCount == 0) {
            bytes
        } else {
            val prev = combineScratch
            val out = if (prev != null && prev.size >= combinedLen) prev else ByteArray(combinedLen).also {
                if (combinedLen <= 65536) combineScratch = it
            }
            pendingBytes.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = pendingByteCount)
            bytes.copyInto(out, destinationOffset = pendingByteCount, startIndex = 0, endIndex = length)
            pendingByteCount = 0
            out
        }

        val validLen = completeUtf8PrefixLength(combined, combinedLen)
        if (validLen < combinedLen) {
            val rem = combinedLen - validLen
            if (rem <= pendingBytes.size) {
                combined.copyInto(pendingBytes, destinationOffset = 0, startIndex = validLen, endIndex = combinedLen)
                pendingByteCount = rem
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
        if (pendingByteCount > 0) {
            val len = pendingByteCount
            pendingByteCount = 0
            events += decodeText(pendingBytes.decodeToString(0, len))
        }
        if (pendingLine.isNotEmpty()) {
            decodeLine(pendingLine.toString())?.let { events += it }
            pendingLine.clear()
        }
        skipLeadingLf = false
        flush()?.let { events += it }
        return events
    }

    private fun decodeText(rawText: String): List<ServerSentEvent> {
        if (rawText.isEmpty()) return emptyList()
        val text = if (!seenAnyText) {
            seenAnyText = true
            if (rawText[0] == '\uFEFF') rawText.substring(1) else rawText
        } else {
            rawText
        }
        if (text.isEmpty()) return emptyList()
        var events: ArrayList<ServerSentEvent>? = null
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
                if (pendingLine.length > pendingLineHighWater) pendingLineHighWater = pendingLine.length
                val built = pendingLine.toString()
                pendingLine.clear()
                if (pendingLineHighWater > 65536) {
                    pendingLine = StringBuilder()
                    pendingLineHighWater = 0
                }
                built
            }
            decodeLine(line)?.let { ev ->
                val list = events ?: ArrayList<ServerSentEvent>(4).also { events = it }
                list.add(ev)
            }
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
            if (maxEventBytes < Int.MAX_VALUE) {
                val segBytes = estimateUtf8Bytes(text, start, text.length)
                if (currentEventBytes + pendingLine.length + segBytes > maxEventBytes + 64) {
                    // Check exact byte length of pending line + incoming segment before buffering unbounded data
                    val exactPending = estimateUtf8Bytes(pendingLine, 0, pendingLine.length)
                    if (currentEventBytes + exactPending + segBytes > maxEventBytes + 64) {
                        resetCurrentEvent()
                        throw SseEventTooLargeException(maxEventBytes)
                    }
                }
            }
            pendingLine.append(text, start, text.length)
            if (pendingLine.length > pendingLineHighWater) pendingLineHighWater = pendingLine.length
        }
        return events ?: emptyList()
    }

    private fun decodeLine(line: String): ServerSentEvent? {
        if (line.isEmpty()) return flush()
        if (captureRaw) rawLines += line
        if (line.startsWith(':')) return null
        val colon = line.indexOf(':')
        val field = if (colon == -1) line else line.substring(0, colon)
        var value = if (colon == -1) "" else line.substring(colon + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "event" -> eventName = value
            "data" -> {
                if (maxEventBytes < Int.MAX_VALUE) {
                    val addBytes = estimateUtf8Bytes(value, 0, value.length) + if (dataLines.isEmpty()) 0 else 1
                    currentEventBytes += addBytes
                    if (currentEventBytes > maxEventBytes) {
                        resetCurrentEvent()
                        throw SseEventTooLargeException(maxEventBytes)
                    }
                }
                dataLines += value
            }
            "id" -> if ('\u0000' !in value) eventId = value
            "retry" -> value.trim().toLongOrNull()?.takeIf { it >= 0L }?.let { eventRetryMs = it }
        }
        return null
    }

    private fun resetCurrentEvent() {
        eventName = null
        eventId = null
        eventRetryMs = null
        currentEventBytes = 0
        dataLines.clear()
        if (captureRaw) rawLines.clear()
        if (pendingLine.length > 0) pendingLine.clear()
        if (pendingLineHighWater > 65536) {
            pendingLine = StringBuilder()
            pendingLineHighWater = 0
        }
    }

    private fun flush(): ServerSentEvent? {
        if (eventName == null && dataLines.isEmpty() && eventId == null && eventRetryMs == null) {
            if (captureRaw) rawLines.clear()
            currentEventBytes = 0
            return null
        }
        val data = when (dataLines.size) {
            0 -> ""
            1 -> dataLines[0]
            else -> dataLines.joinToString("\n")
        }
        val ev = ServerSentEvent(
            event = eventName,
            data = data,
            raw = if (captureRaw) rawLines.toList() else emptyList(),
            id = eventId,
            retryMs = eventRetryMs,
        )
        resetCurrentEvent()
        return ev
    }
}

private fun estimateUtf8Bytes(cs: CharSequence, start: Int, end: Int): Int {
    var bytes = end - start
    var i = start
    while (i < end) {
        val c = cs[i]
        val code = c.code
        if (code >= 0x80) {
            if (code < 0x800) {
                bytes += 1
            } else if (c.isHighSurrogate() && i + 1 < end && cs[i + 1].isLowSurrogate()) {
                bytes += 2
                i++
            } else {
                bytes += 2
            }
        }
        i++
    }
    return bytes
}

/**
 * Finds the longest prefix of `bytes[0 until len]` ending on a complete UTF-8 codepoint boundary,
 * so multi-byte sequences split across network chunks never produce U+FFFD corruption.
 */
private fun completeUtf8PrefixLength(bytes: ByteArray, len: Int): Int {
    if (len <= 0) return 0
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
