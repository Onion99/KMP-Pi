package dev.pik.ai.util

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

private const val CR_BYTE: Byte = '\r'.code.toByte()
private const val LF_BYTE: Byte = '\n'.code.toByte()
private const val COLON_BYTE: Byte = ':'.code.toByte()
private const val SPACE_BYTE: Byte = ' '.code.toByte()
private const val BOM_0: Byte = 0xEF.toByte()
private const val BOM_1: Byte = 0xBB.toByte()
private const val BOM_2: Byte = 0xBF.toByte()
private const val SHRINK_LINE_THRESHOLD: Int = 65_536
private const val LINE_PREFIX_OVERHEAD_BYTES: Long = 64L
private const val META_EVENT_OVERHEAD_BYTES: Long = 4096L

/**
 * Incremental UTF-8 Server-Sent Events decoder supporting LF, CRLF, and CR line endings
 * across arbitrary chunk boundaries.
 *
 * Parses complete lines directly from raw UTF-8 byte chunks (avoiding per-chunk/per-line/per-field
 * intermediate String copies) while enforcing strict [maxEventBytes] bounds across data, metadata,
 * comments, and incomplete lines using overflow-safe 64-bit byte accounting.
 */
public class SseDecoder(
    private val captureRaw: Boolean = false,
    private val maxEventBytes: Int = Int.MAX_VALUE,
) {
    private val hasLimit: Boolean = maxEventBytes < Int.MAX_VALUE
    private val maxDataBytesLong: Long = maxEventBytes.coerceAtLeast(0).toLong()
    private val maxLineBytesLong: Long = maxDataBytesLong + LINE_PREFIX_OVERHEAD_BYTES
    private val maxTotalEventBytesLong: Long = maxDataBytesLong * 2L + META_EVENT_OVERHEAD_BYTES

    // 0 = stream start, 1 = saw 0xEF, 2 = saw 0xEF 0xBB, 3 = past BOM check
    private var bomState: Int = 0
    private var seenAnyText: Boolean = false
    private var skipLeadingLf: Boolean = false

    // Direct UTF-8 byte buffer for lines split across push() chunk boundaries
    private var pendingLineBytes: ByteArray = ByteArray(256)
    private var pendingLineLen: Int = 0

    // Reusable UTF-16 decode scratch buffer: avoids JDK String(byte[], UTF-8) speculative
    // Latin-1 -> UTF-16 -> shrink triple-allocations on CJK/emoji SSE payloads.
    private var decodeCharBuf: CharArray = CharArray(512)

    // Char buffer used only by pushText() when a text chunk ends mid-line
    private var pendingTextLine: StringBuilder = StringBuilder()
    private var pendingTextHighWater: Int = 0
    private var pendingTextUtf8Bytes: Long = 0L

    // 1-slot event-name cache eliminates redundant String decoding for repeated SSE event names
    private var cachedEventNameBytes: ByteArray? = null
    private var cachedEventNameLen: Int = 0
    private var cachedEventNameStr: String? = null

    private var currentEventBytes: Long = 0L
    private var currentEventTotalBytes: Long = 0L
    private var eventName: String? = null
    private var eventId: String? = null
    private var eventRetryMs: Long? = null
    private var firstDataLine: String? = null
    private val dataLines = ArrayList<String>(2)
    private val rawLines = ArrayList<String>(0)

    /** Feed next chunk of UTF-8 bytes and return any completed SSE events. */
    public fun push(bytes: ByteArray, length: Int = bytes.size): List<ServerSentEvent> {
        val safeLen = minOf(length, bytes.size)
        if (safeLen <= 0) return emptyList()

        // If pushText() left an incomplete text line, migrate it into pendingLineBytes seamlessly.
        if (pendingTextLine.isNotEmpty()) {
            val migrated = pendingTextLine.toString().encodeToByteArray()
            pendingTextLine.clear()
            pendingTextUtf8Bytes = 0L
            if (pendingTextHighWater > SHRINK_LINE_THRESHOLD) {
                pendingTextLine = StringBuilder()
                pendingTextHighWater = 0
            }
            appendPendingBytes(migrated, 0, migrated.size)
        }

        var pos = 0
        // Handle optional UTF-8 BOM (0xEF 0xBB 0xBF) even when split across 1-byte chunks
        while (bomState < 3 && pos < safeLen) {
            val b = bytes[pos]
            when (bomState) {
                0 -> {
                    if (b == BOM_0) {
                        bomState = 1
                        pos++
                    } else {
                        bomState = 3
                    }
                }
                1 -> {
                    if (b == BOM_1) {
                        bomState = 2
                        pos++
                    } else {
                        bomState = 3
                        appendSinglePendingByte(BOM_0)
                    }
                }
                2 -> {
                    if (b == BOM_2) {
                        bomState = 3
                        pos++
                    } else {
                        bomState = 3
                        appendSinglePendingByte(BOM_0)
                        appendSinglePendingByte(BOM_1)
                    }
                }
            }
        }
        seenAnyText = true
        if (pos >= safeLen) return emptyList()

        if (skipLeadingLf) {
            skipLeadingLf = false
            if (bytes[pos] == LF_BYTE) {
                pos++
                if (pos >= safeLen) return emptyList()
            }
        }

        var firstEvent: ServerSentEvent? = null
        var eventsList: ArrayList<ServerSentEvent>? = null
        var lineStart = pos
        var i = pos
        while (i < safeLen) {
            val b = bytes[i]
            if (b != LF_BYTE && b != CR_BYTE) {
                i++
                continue
            }
            val ev = if (pendingLineLen == 0) {
                decodeLineBytes(bytes, lineStart, i)
            } else {
                if (i > lineStart) appendPendingBytes(bytes, lineStart, i)
                val lineLen = pendingLineLen
                pendingLineLen = 0
                try {
                    decodeLineBytes(pendingLineBytes, 0, lineLen)
                } finally {
                    maybeShrinkPendingBytes()
                }
            }
            if (ev != null) {
                if (firstEvent == null) {
                    firstEvent = ev
                } else {
                    val list = eventsList ?: ArrayList<ServerSentEvent>(4).also {
                        it.add(firstEvent)
                        eventsList = it
                    }
                    list.add(ev)
                }
            }
            if (b == CR_BYTE) {
                if (i + 1 == safeLen) {
                    skipLeadingLf = true
                } else if (bytes[i + 1] == LF_BYTE) {
                    i++
                }
            }
            lineStart = i + 1
            i = lineStart
        }

        if (lineStart < safeLen) {
            appendPendingBytes(bytes, lineStart, safeLen)
        }

        return when {
            eventsList != null -> eventsList
            firstEvent != null -> listOf(firstEvent)
            else -> emptyList()
        }
    }

    /** Push a decoded UTF-8 text chunk directly. */
    public fun pushText(text: String): List<ServerSentEvent> {
        if (text.isEmpty()) return emptyList()
        // If byte path holds an unfinished line or partial BOM, stay on the byte path for consistency.
        if (pendingLineLen > 0 || bomState == 1 || bomState == 2) {
            val utf8 = text.encodeToByteArray()
            return push(utf8, utf8.size)
        }
        bomState = 3
        return decodeTextDirect(text)
    }

    /** Flush any remaining buffered bytes, incomplete line, and pending event. */
    public fun end(): List<ServerSentEvent> {
        var firstEvent: ServerSentEvent? = null
        var eventsList: ArrayList<ServerSentEvent>? = null

        fun addEvent(ev: ServerSentEvent?) {
            if (ev == null) return
            if (firstEvent == null) {
                firstEvent = ev
            } else {
                val list = eventsList ?: ArrayList<ServerSentEvent>(2).also {
                    it.add(firstEvent)
                    eventsList = it
                }
                list.add(ev)
            }
        }

        if (bomState == 1) {
            bomState = 3
            appendSinglePendingByte(BOM_0)
        } else if (bomState == 2) {
            bomState = 3
            appendSinglePendingByte(BOM_0)
            appendSinglePendingByte(BOM_1)
        }

        if (pendingLineLen > 0) {
            val len = pendingLineLen
            pendingLineLen = 0
            try {
                addEvent(decodeLineBytes(pendingLineBytes, 0, len))
            } finally {
                maybeShrinkPendingBytes()
            }
        }
        if (pendingTextLine.isNotEmpty()) {
            val len = pendingTextLine.length
            try {
                addEvent(decodeLineChars(pendingTextLine, 0, len))
            } finally {
                pendingTextLine.clear()
                pendingTextUtf8Bytes = 0L
                if (pendingTextHighWater > SHRINK_LINE_THRESHOLD) {
                    pendingTextLine = StringBuilder()
                    pendingTextHighWater = 0
                }
            }
        }
        skipLeadingLf = false
        addEvent(flush())

        return when {
            eventsList != null -> eventsList
            firstEvent != null -> listOf(firstEvent)
            else -> emptyList()
        }
    }

    private fun decodeTextDirect(rawText: String): List<ServerSentEvent> {
        var start = 0
        if (!seenAnyText) {
            seenAnyText = true
            if (rawText[0] == '\uFEFF') start = 1
        }
        val len = rawText.length
        if (start >= len) return emptyList()
        if (skipLeadingLf) {
            skipLeadingLf = false
            if (rawText[start] == '\n') {
                start++
                if (start >= len) return emptyList()
            }
        }

        var firstEvent: ServerSentEvent? = null
        var eventsList: ArrayList<ServerSentEvent>? = null
        var i = start
        while (i < len) {
            val ch = rawText[i]
            if (ch != '\r' && ch != '\n') {
                i++
                continue
            }
            val ev = if (pendingTextLine.isEmpty()) {
                decodeLineChars(rawText, start, i)
            } else {
                if (hasLimit) {
                    val segBytes = estimateUtf8Bytes(rawText, start, i)
                    val nextLineBytes = pendingTextUtf8Bytes + segBytes
                    if (nextLineBytes > maxLineBytesLong ||
                        currentEventTotalBytes + nextLineBytes > maxTotalEventBytesLong
                    ) {
                        resetCurrentEvent()
                        throw SseEventTooLargeException(maxEventBytes)
                    }
                }
                pendingTextLine.append(rawText, start, i)
                if (pendingTextLine.length > pendingTextHighWater) pendingTextHighWater = pendingTextLine.length
                val builtLen = pendingTextLine.length
                try {
                    decodeLineChars(pendingTextLine, 0, builtLen)
                } finally {
                    pendingTextLine.clear()
                    pendingTextUtf8Bytes = 0L
                    if (pendingTextHighWater > SHRINK_LINE_THRESHOLD) {
                        pendingTextLine = StringBuilder()
                        pendingTextHighWater = 0
                    }
                }
            }
            if (ev != null) {
                if (firstEvent == null) {
                    firstEvent = ev
                } else {
                    val list = eventsList ?: ArrayList<ServerSentEvent>(4).also {
                        it.add(firstEvent)
                        eventsList = it
                    }
                    list.add(ev)
                }
            }
            if (ch == '\r') {
                if (i + 1 == len) {
                    skipLeadingLf = true
                } else if (rawText[i + 1] == '\n') {
                    i++
                }
            }
            start = i + 1
            i = start
        }

        if (start < len) {
            if (hasLimit) {
                val segBytes = estimateUtf8Bytes(rawText, start, len)
                val nextLineBytes = pendingTextUtf8Bytes + segBytes
                if (nextLineBytes > maxLineBytesLong ||
                    currentEventTotalBytes + nextLineBytes > maxTotalEventBytesLong
                ) {
                    resetCurrentEvent()
                    throw SseEventTooLargeException(maxEventBytes)
                }
                pendingTextUtf8Bytes = nextLineBytes
            }
            pendingTextLine.append(rawText, start, len)
            if (pendingTextLine.length > pendingTextHighWater) pendingTextHighWater = pendingTextLine.length
        }

        return when {
            eventsList != null -> eventsList
            firstEvent != null -> listOf(firstEvent)
            else -> emptyList()
        }
    }

    private fun appendSinglePendingByte(b: Byte) {
        if (hasLimit && pendingLineLen.toLong() + 1L > maxLineBytesLong) {
            resetCurrentEvent()
            throw SseEventTooLargeException(maxEventBytes)
        }
        ensurePendingByteCapacity(pendingLineLen + 1)
        pendingLineBytes[pendingLineLen++] = b
    }

    private fun appendPendingBytes(src: ByteArray, start: Int, end: Int) {
        val addLen = end - start
        if (addLen <= 0) return
        if (hasLimit) {
            val nextLen = pendingLineLen.toLong() + addLen.toLong()
            if (nextLen > maxLineBytesLong ||
                currentEventTotalBytes + nextLen > maxTotalEventBytesLong
            ) {
                resetCurrentEvent()
                throw SseEventTooLargeException(maxEventBytes)
            }
        }
        val required = pendingLineLen + addLen
        ensurePendingByteCapacity(required)
        src.copyInto(pendingLineBytes, destinationOffset = pendingLineLen, startIndex = start, endIndex = end)
        pendingLineLen = required
    }

    private fun ensurePendingByteCapacity(required: Int) {
        if (required <= pendingLineBytes.size) return
        var nextCap = pendingLineBytes.size
        while (nextCap < required) {
            val doubled = nextCap.toLong() * 2L
            nextCap = if (doubled >= Int.MAX_VALUE.toLong()) required else doubled.toInt()
        }
        pendingLineBytes = pendingLineBytes.copyOf(nextCap)
    }

    private fun maybeShrinkPendingBytes() {
        if (pendingLineLen == 0 && pendingLineBytes.size > SHRINK_LINE_THRESHOLD) {
            pendingLineBytes = ByteArray(256)
        }
        if (decodeCharBuf.size > SHRINK_LINE_THRESHOLD) {
            decodeCharBuf = CharArray(512)
        }
    }

    /**
     * Strict RFC-3629 / WHATWG UTF-8 byte-slice decoder into a reusable [CharArray].
     * Matches `ByteArray.decodeToString(start, end)` replacement behavior (U+FFFD on overlong,
     * surrogate, out-of-range, or truncated sequences) with a single exact String allocation.
     */
    private fun decodeUtf8Slice(buf: ByteArray, start: Int, end: Int): String {
        val len = end - start
        if (len <= 0) return ""
        var out = decodeCharBuf
        if (len > out.size) {
            var cap = out.size
            while (cap < len) {
                val next = cap * 2
                cap = if (next <= 0) len else next
            }
            out = CharArray(cap)
            decodeCharBuf = out
        }
        var o = 0
        var i = start
        while (i < end) {
            val b0 = buf[i].toInt()
            if (b0 >= 0) {
                out[o++] = b0.toChar()
                i++
            } else {
                val u0 = b0 and 0xFF
                when {
                    u0 in 0xC2..0xDF -> {
                        if (i + 1 < end) {
                            val u1 = buf[i + 1].toInt() and 0xFF
                            if ((u1 and 0xC0) == 0x80) {
                                out[o++] = (((u0 and 0x1F) shl 6) or (u1 and 0x3F)).toChar()
                                i += 2
                            } else {
                                out[o++] = '\uFFFD'
                                i++
                            }
                        } else {
                            out[o++] = '\uFFFD'
                            i++
                        }
                    }
                    u0 in 0xE0..0xEF -> {
                        if (i + 1 < end) {
                            val u1 = buf[i + 1].toInt() and 0xFF
                            val validSecond = (u1 and 0xC0) == 0x80 &&
                                !(u0 == 0xE0 && u1 < 0xA0) &&
                                !(u0 == 0xED && u1 >= 0xA0)
                            if (validSecond) {
                                if (i + 2 < end) {
                                    val u2 = buf[i + 2].toInt() and 0xFF
                                    if ((u2 and 0xC0) == 0x80) {
                                        out[o++] = (((u0 and 0x0F) shl 12) or ((u1 and 0x3F) shl 6) or (u2 and 0x3F)).toChar()
                                        i += 3
                                    } else {
                                        out[o++] = '\uFFFD'
                                        i += 2
                                    }
                                } else {
                                    out[o++] = '\uFFFD'
                                    i += 2
                                }
                            } else {
                                out[o++] = '\uFFFD'
                                i++
                            }
                        } else {
                            out[o++] = '\uFFFD'
                            i++
                        }
                    }
                    u0 in 0xF0..0xF4 -> {
                        if (i + 1 < end) {
                            val u1 = buf[i + 1].toInt() and 0xFF
                            val validSecond = (u1 and 0xC0) == 0x80 &&
                                !(u0 == 0xF0 && u1 < 0x90) &&
                                !(u0 == 0xF4 && u1 >= 0x90)
                            if (validSecond) {
                                if (i + 2 < end) {
                                    val u2 = buf[i + 2].toInt() and 0xFF
                                    if ((u2 and 0xC0) == 0x80) {
                                        if (i + 3 < end) {
                                            val u3 = buf[i + 3].toInt() and 0xFF
                                            if ((u3 and 0xC0) == 0x80) {
                                                val cp = ((u0 and 0x07) shl 18) or
                                                    ((u1 and 0x3F) shl 12) or
                                                    ((u2 and 0x3F) shl 6) or
                                                    (u3 and 0x3F)
                                                val adj = cp - 0x10000
                                                out[o++] = (0xD800 + (adj ushr 10)).toChar()
                                                out[o++] = (0xDC00 + (adj and 0x3FF)).toChar()
                                                i += 4
                                            } else {
                                                out[o++] = '\uFFFD'
                                                i += 3
                                            }
                                        } else {
                                            out[o++] = '\uFFFD'
                                            i += 3
                                        }
                                    } else {
                                        out[o++] = '\uFFFD'
                                        i += 2
                                    }
                                } else {
                                    out[o++] = '\uFFFD'
                                    i += 2
                                }
                            } else {
                                out[o++] = '\uFFFD'
                                i++
                            }
                        } else {
                            out[o++] = '\uFFFD'
                            i++
                        }
                    }
                    else -> {
                        out[o++] = '\uFFFD'
                        i++
                    }
                }
            }
        }
        val str = out.concatToString(0, o)
        if (out.size > SHRINK_LINE_THRESHOLD) {
            decodeCharBuf = CharArray(512)
        }
        return str
    }

    private fun appendDataLine(line: String) {
        val first = firstDataLine
        if (first == null) {
            firstDataLine = line
        } else {
            if (dataLines.isEmpty()) dataLines.add(first)
            dataLines.add(line)
        }
    }

    private fun decodeLineBytes(buf: ByteArray, start: Int, end: Int): ServerSentEvent? {
        val lineLen = end - start
        if (lineLen == 0) return flush()

        if (hasLimit) {
            if (lineLen.toLong() > maxLineBytesLong) {
                resetCurrentEvent()
                throw SseEventTooLargeException(maxEventBytes)
            }
            currentEventTotalBytes += lineLen.toLong() + 1L
            if (currentEventTotalBytes > maxTotalEventBytesLong) {
                resetCurrentEvent()
                throw SseEventTooLargeException(maxEventBytes)
            }
        }

        if (captureRaw) {
            rawLines.add(decodeUtf8Slice(buf, start, end))
        }
        if (buf[start] == COLON_BYTE) return null

        var colon = -1
        var idx = start
        while (idx < end) {
            if (buf[idx] == COLON_BYTE) {
                colon = idx
                break
            }
            idx++
        }
        val fieldEnd = if (colon < 0) end else colon
        val fieldLen = fieldEnd - start
        var valStart = if (colon < 0) end else colon + 1
        if (valStart < end && buf[valStart] == SPACE_BYTE) valStart++

        when (fieldLen) {
            4 -> if (
                buf[start] == 'd'.code.toByte() &&
                buf[start + 1] == 'a'.code.toByte() &&
                buf[start + 2] == 't'.code.toByte() &&
                buf[start + 3] == 'a'.code.toByte()
            ) {
                if (hasLimit) {
                    val addBytes = (end - valStart).toLong() + if (firstDataLine == null) 0L else 1L
                    currentEventBytes += addBytes
                    if (currentEventBytes > maxDataBytesLong) {
                        resetCurrentEvent()
                        throw SseEventTooLargeException(maxEventBytes)
                    }
                }
                appendDataLine(if (valStart == end) "" else decodeUtf8Slice(buf, valStart, end))
            }
            5 -> if (
                buf[start] == 'e'.code.toByte() &&
                buf[start + 1] == 'v'.code.toByte() &&
                buf[start + 2] == 'e'.code.toByte() &&
                buf[start + 3] == 'n'.code.toByte() &&
                buf[start + 4] == 't'.code.toByte()
            ) {
                eventName = decodeCachedEventName(buf, valStart, end)
            } else if (
                buf[start] == 'r'.code.toByte() &&
                buf[start + 1] == 'e'.code.toByte() &&
                buf[start + 2] == 't'.code.toByte() &&
                buf[start + 3] == 'r'.code.toByte() &&
                buf[start + 4] == 'y'.code.toByte()
            ) {
                parseNonNegativeLongBytes(buf, valStart, end)?.let { eventRetryMs = it }
            }
            2 -> if (
                buf[start] == 'i'.code.toByte() &&
                buf[start + 1] == 'd'.code.toByte()
            ) {
                var hasNul = false
                var j = valStart
                while (j < end) {
                    if (buf[j] == 0.toByte()) {
                        hasNul = true
                        break
                    }
                    j++
                }
                if (!hasNul) {
                    eventId = if (valStart == end) "" else decodeUtf8Slice(buf, valStart, end)
                }
            }
        }
        return null
    }

    private fun decodeCachedEventName(buf: ByteArray, start: Int, end: Int): String {
        val len = end - start
        if (len == 0) return ""
        val cachedBytes = cachedEventNameBytes
        val cachedStr = cachedEventNameStr
        if (cachedBytes != null && cachedStr != null && len == cachedEventNameLen) {
            var match = true
            var i = 0
            while (i < len) {
                if (cachedBytes[i] != buf[start + i]) {
                    match = false
                    break
                }
                i++
            }
            if (match) return cachedStr
        }
        val decoded = decodeUtf8Slice(buf, start, end)
        if (len <= 128) {
            cachedEventNameBytes = buf.copyOfRange(start, end)
            cachedEventNameLen = len
            cachedEventNameStr = decoded
        }
        return decoded
    }

    private fun decodeLineChars(cs: CharSequence, start: Int, end: Int): ServerSentEvent? {
        val lineLen = end - start
        if (lineLen == 0) return flush()

        if (hasLimit) {
            val lineBytes = estimateUtf8Bytes(cs, start, end)
            if (lineBytes > maxLineBytesLong) {
                resetCurrentEvent()
                throw SseEventTooLargeException(maxEventBytes)
            }
            currentEventTotalBytes += lineBytes + 1L
            if (currentEventTotalBytes > maxTotalEventBytesLong) {
                resetCurrentEvent()
                throw SseEventTooLargeException(maxEventBytes)
            }
        }

        if (captureRaw) {
            rawLines.add(cs.substring(start, end))
        }
        if (cs[start] == ':') return null

        var colon = -1
        var idx = start
        while (idx < end) {
            if (cs[idx] == ':') {
                colon = idx
                break
            }
            idx++
        }
        val fieldEnd = if (colon < 0) end else colon
        val fieldLen = fieldEnd - start
        var valStart = if (colon < 0) end else colon + 1
        if (valStart < end && cs[valStart] == ' ') valStart++

        when (fieldLen) {
            4 -> if (
                cs[start] == 'd' && cs[start + 1] == 'a' && cs[start + 2] == 't' && cs[start + 3] == 'a'
            ) {
                if (hasLimit) {
                    val addBytes = estimateUtf8Bytes(cs, valStart, end) + if (firstDataLine == null) 0L else 1L
                    currentEventBytes += addBytes
                    if (currentEventBytes > maxDataBytesLong) {
                        resetCurrentEvent()
                        throw SseEventTooLargeException(maxEventBytes)
                    }
                }
                appendDataLine(if (valStart == end) "" else cs.substring(valStart, end))
            }
            5 -> if (
                cs[start] == 'e' && cs[start + 1] == 'v' && cs[start + 2] == 'e' && cs[start + 3] == 'n' && cs[start + 4] == 't'
            ) {
                eventName = if (valStart == end) "" else cs.substring(valStart, end)
            } else if (
                cs[start] == 'r' && cs[start + 1] == 'e' && cs[start + 2] == 't' && cs[start + 3] == 'r' && cs[start + 4] == 'y'
            ) {
                parseNonNegativeLongChars(cs, valStart, end)?.let { eventRetryMs = it }
            }
            2 -> if (cs[start] == 'i' && cs[start + 1] == 'd') {
                var hasNul = false
                var j = valStart
                while (j < end) {
                    if (cs[j] == '\u0000') {
                        hasNul = true
                        break
                    }
                    j++
                }
                if (!hasNul) {
                    eventId = if (valStart == end) "" else cs.substring(valStart, end)
                }
            }
        }
        return null
    }

    private fun resetCurrentEvent() {
        eventName = null
        eventId = null
        eventRetryMs = null
        currentEventBytes = 0L
        currentEventTotalBytes = 0L
        firstDataLine = null
        if (dataLines.isNotEmpty()) dataLines.clear()
        if (captureRaw) rawLines.clear()
        pendingLineLen = 0
        maybeShrinkPendingBytes()
        if (pendingTextLine.isNotEmpty()) pendingTextLine.clear()
        pendingTextUtf8Bytes = 0L
        if (pendingTextHighWater > SHRINK_LINE_THRESHOLD) {
            pendingTextLine = StringBuilder()
            pendingTextHighWater = 0
        }
    }

    private fun flush(): ServerSentEvent? {
        val first = firstDataLine
        if (eventName == null && first == null && eventId == null && eventRetryMs == null) {
            if (captureRaw) rawLines.clear()
            currentEventBytes = 0L
            currentEventTotalBytes = 0L
            return null
        }
        val data = when {
            first == null -> ""
            dataLines.isEmpty() -> first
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

private fun parseNonNegativeLongBytes(buf: ByteArray, start: Int, end: Int): Long? {
    var s = start
    var e = end
    while (s < e && (buf[s] == SPACE_BYTE || buf[s] == '\t'.code.toByte())) s++
    while (e > s && (buf[e - 1] == SPACE_BYTE || buf[e - 1] == '\t'.code.toByte())) e--
    if (s >= e) return null
    var acc = 0L
    var i = s
    while (i < e) {
        val d = (buf[i].toInt() and 0xFF) - '0'.code
        if (d !in 0..9) return null
        if (acc > (Long.MAX_VALUE - d) / 10L) return null
        acc = acc * 10L + d
        i++
    }
    return acc
}

private fun parseNonNegativeLongChars(cs: CharSequence, start: Int, end: Int): Long? {
    var s = start
    var e = end
    while (s < e && cs[s].isWhitespace()) s++
    while (e > s && cs[e - 1].isWhitespace()) e--
    if (s >= e) return null
    var acc = 0L
    var i = s
    while (i < e) {
        val d = cs[i].code - '0'.code
        if (d !in 0..9) return null
        if (acc > (Long.MAX_VALUE - d) / 10L) return null
        acc = acc * 10L + d
        i++
    }
    return acc
}

private fun estimateUtf8Bytes(cs: CharSequence, start: Int, end: Int): Long {
    var bytes = (end - start).toLong()
    var i = start
    while (i < end) {
        val c = cs[i]
        val code = c.code
        if (code >= 0x80) {
            if (code < 0x800) {
                bytes += 1L
            } else if (c.isHighSurrogate() && i + 1 < end && cs[i + 1].isLowSurrogate()) {
                bytes += 2L
                i++
            } else {
                bytes += 2L
            }
        }
        i++
    }
    return bytes
}
