package dev.pik.cli.process

/**
 * Single-pass RFC 8259 zero-DOM JSON scanner for high-frequency CLI streaming delta frames
 * (ACP `session/update`, Codex `item/.../delta`, Claude `stream_event` `content_block_delta`).
 *
 * Hard invariants:
 * - Handles arbitrary JSON key ordering, whitespace, extra sibling fields, and all RFC 8259
 *   string escapes (including `\uXXXX` and surrogate pairs).
 * - Immediately returns `null` on any non-matching method/type, presence of JSON-RPC `"id"`,
 *   escaped keys, unexpected value shapes, or malformed JSON so callers fall back seamlessly
 *   to full `PikAiJson.parseToJsonElement` DOM parsing with zero semantic divergence.
 */
public object FastJsonStreamScanner {
    public const val KIND_TEXT: Int = 1
    public const val KIND_THINKING: Int = 2

    public class DeltaResult(
        public val kind: Int,
        public val text: String,
    )

    /**
     * Fast zero-DOM check for idle/replay ACP `session/update` notifications when `activeSink == null`
     * (e.g. during `session/load` historical replay or idle `available_commands_update`).
     *
     * Hard invariants:
     * - Strictly verifies valid top-level JSON object with NO `"id"` field (never swallows RPC responses
     *   or server-initiated requests like `session/request_permission`).
     * - Requires `"method":"session/update"` with no escaped keys.
     * - Returns `false` if the line mentions `"config_option_update"` so the full notification handler
     *   always refreshes cached `sessionConfigOptions`.
     */
    public fun isIgnorableIdleAcpNotification(line: String): Boolean {
        if (line.indexOf("session/update") < 0) return false
        if (line.indexOf("config_option_update") >= 0) return false
        val cur = Cursor(line)
        if (!cur.expectChar('{')) return false

        var methodMatched = false
        var first = true
        while (true) {
            cur.skipWs()
            if (cur.consumeChar('}')) break
            if (!first && !cur.expectChar(',')) return false
            first = false

            val kStart = cur.readPlainStringStart()
            if (kStart < 0 || cur.lastStrHadEscape) return false
            val kEnd = cur.lastStrEnd
            if (!cur.expectChar(':')) return false

            when (kEnd - kStart) {
                2 -> {
                    if (cur.spanEqualsExact(kStart, "id")) return false
                    if (!cur.skipValue()) return false
                }
                6 -> if (cur.spanEqualsExact(kStart, "method")) {
                    val vStart = cur.readPlainStringStart()
                    if (vStart < 0 || cur.lastStrHadEscape) return false
                    if (!cur.spanEquals(vStart, cur.lastStrEnd, "session/update")) return false
                    methodMatched = true
                } else if (!cur.skipValue()) return false
                else -> if (!cur.skipValue()) return false
            }
        }
        cur.skipWs()
        return methodMatched && cur.pos == line.length
    }

    /**
     * Extracts `(KIND_TEXT | KIND_THINKING, text)` from an ACP `session/update` notification line
     * whose `sessionId` (if present) equals [expectedSessionId]. Returns `null` if the line is
     * not a pure streaming text/thinking chunk notification or requires full DOM fallback.
     */
    public fun parseAcpDeltaNotification(
        line: String,
        expectedSessionId: String,
    ): DeltaResult? {
        // Single SIMD pre-reject for non-delta ACP frames (tool calls, plans, responses, etc.).
        if (line.indexOf("agent_") < 0) return null
        val cur = Cursor(line)
        if (!cur.expectChar('{')) return null

        var methodMatched = false
        var deltaKind = 0
        var deltaText: String? = null
        var sawParams = false
        var sessionMismatch = false

        var first = true
        while (true) {
            cur.skipWs()
            if (cur.consumeChar('}')) break
            if (!first && !cur.expectChar(',')) return null
            first = false

            val keyStart = cur.readPlainStringStart()
            if (keyStart < 0 || cur.lastStrHadEscape) return null
            val keyEnd = cur.lastStrEnd
            if (!cur.expectChar(':')) return null

            when (keyEnd - keyStart) {
                2 -> {
                    if (cur.spanEqualsExact(keyStart, "id")) return null
                    if (!cur.skipValue()) return null
                }
                6 -> when {
                    cur.spanEqualsExact(keyStart, "method") -> {
                        val vStart = cur.readPlainStringStart()
                        if (vStart < 0 || cur.lastStrHadEscape) return null
                        if (!cur.spanEquals(vStart, cur.lastStrEnd, "session/update")) return null
                        methodMatched = true
                    }
                    cur.spanEqualsExact(keyStart, "params") -> {
                        sawParams = true
                        if (!cur.expectChar('{')) return null
                        var pFirst = true
                        var sawUpdate = false
                        while (true) {
                            cur.skipWs()
                            if (cur.consumeChar('}')) break
                            if (!pFirst && !cur.expectChar(',')) return null
                            pFirst = false

                            val pkStart = cur.readPlainStringStart()
                            if (pkStart < 0 || cur.lastStrHadEscape) return null
                            val pkEnd = cur.lastStrEnd
                            if (!cur.expectChar(':')) return null

                            when (pkEnd - pkStart) {
                                9 -> if (cur.spanEqualsExact(pkStart, "sessionId")) {
                                    cur.skipWs()
                                    if (cur.peek() == 'n') {
                                        if (!cur.skipNull()) return null
                                    } else {
                                        val sidStart = cur.readPlainStringStart()
                                        if (sidStart < 0) return null
                                        val sidMatches = if (!cur.lastStrHadEscape) {
                                            cur.spanEquals(sidStart, cur.lastStrEnd, expectedSessionId)
                                        } else {
                                            val decoded = cur.decodeLastString() ?: return null
                                            decoded == expectedSessionId
                                        }
                                        if (!sidMatches) sessionMismatch = true
                                    }
                                } else if (!cur.skipValue()) return null
                                6 -> if (cur.spanEqualsExact(pkStart, "update")) {
                                    sawUpdate = true
                                    if (!cur.expectChar('{')) return null
                                    var uFirst = true
                                    var hasContentField = false
                                    var contentText: String? = null
                                    var directText: String? = null
                                    while (true) {
                                        cur.skipWs()
                                        if (cur.consumeChar('}')) break
                                        if (!uFirst && !cur.expectChar(',')) return null
                                        uFirst = false

                                        val ukStart = cur.readPlainStringStart()
                                        if (ukStart < 0 || cur.lastStrHadEscape) return null
                                        val ukEnd = cur.lastStrEnd
                                        if (!cur.expectChar(':')) return null

                                        when (ukEnd - ukStart) {
                                            13 -> if (cur.spanEqualsExact(ukStart, "sessionUpdate")) {
                                                val kindStart = cur.readPlainStringStart()
                                                if (kindStart < 0 || cur.lastStrHadEscape) return null
                                                val kLen = cur.lastStrEnd - kindStart
                                                deltaKind = if (kLen == 19 && cur.spanEqualsExact(kindStart, "agent_message_chunk")) {
                                                    KIND_TEXT
                                                } else if (kLen == 19 && cur.spanEqualsExact(kindStart, "agent_thought_chunk")) {
                                                    KIND_THINKING
                                                } else {
                                                    return null
                                                }
                                            } else if (!cur.skipValue()) return null
                                            7 -> if (cur.spanEqualsExact(ukStart, "content")) {
                                                hasContentField = true
                                                cur.skipWs()
                                                when (cur.peek()) {
                                                    '"' -> {
                                                        if (cur.readPlainStringStart() < 0) return null
                                                        contentText = cur.decodeLastString() ?: return null
                                                    }
                                                    '{' -> {
                                                        contentText = cur.readSimpleTextObject() ?: return null
                                                    }
                                                    'n' -> {
                                                        if (!cur.skipNull()) return null
                                                        hasContentField = false
                                                    }
                                                    else -> return null
                                                }
                                            } else if (!cur.skipValue()) return null
                                            4 -> if (cur.spanEqualsExact(ukStart, "text")) {
                                                cur.skipWs()
                                                if (cur.peek() == '"') {
                                                    if (cur.readPlainStringStart() < 0) return null
                                                    directText = cur.decodeLastString() ?: return null
                                                } else if (cur.peek() == 'n') {
                                                    if (!cur.skipNull()) return null
                                                } else {
                                                    return null
                                                }
                                            } else if (!cur.skipValue()) return null
                                            else -> if (!cur.skipValue()) return null
                                        }
                                    }
                                    deltaText = if (hasContentField) contentText else directText
                                } else if (!cur.skipValue()) return null
                                else -> if (!cur.skipValue()) return null
                            }
                        }
                        if (!sawUpdate) return null
                    }
                    else -> if (!cur.skipValue()) return null
                }
                else -> if (!cur.skipValue()) return null
            }
        }
        cur.skipWs()
        if (cur.pos != line.length) return null
        if (!methodMatched || !sawParams || deltaKind == 0) return null
        if (sessionMismatch) return DeltaResult(0, "")
        val txt = deltaText ?: return null
        return DeltaResult(deltaKind, txt)
    }

    /**
     * Extracts `(KIND_TEXT | KIND_THINKING, delta)` from a Codex `app-server` streaming delta
     * notification line whose `threadId` (if present and [expectedThreadId] non-null) matches.
     * Returns `DeltaResult(0, "")` when the notification is valid JSON for another thread (caller
     * drops it without fallback), or `null` to fall back to full DOM parsing.
     */
    public fun parseCodexDeltaNotification(
        line: String,
        expectedThreadId: String?,
    ): DeltaResult? {
        if (line.indexOf("Delta") < 0 && line.indexOf("/delta") < 0) return null
        val cur = Cursor(line)
        if (!cur.expectChar('{')) return null

        var deltaKind = 0
        var deltaText: String? = null
        var sawParams = false
        var threadMismatch = false

        var first = true
        while (true) {
            cur.skipWs()
            if (cur.consumeChar('}')) break
            if (!first && !cur.expectChar(',')) return null
            first = false

            val keyStart = cur.readPlainStringStart()
            if (keyStart < 0 || cur.lastStrHadEscape) return null
            val keyEnd = cur.lastStrEnd
            if (!cur.expectChar(':')) return null

            when (keyEnd - keyStart) {
                2 -> {
                    if (cur.spanEqualsExact(keyStart, "id")) return null
                    if (!cur.skipValue()) return null
                }
                6 -> when {
                    cur.spanEqualsExact(keyStart, "method") -> {
                        val vStart = cur.readPlainStringStart()
                        if (vStart < 0 || cur.lastStrHadEscape) return null
                        deltaKind = when (cur.lastStrEnd - vStart) {
                            23 -> if (cur.spanEqualsExact(vStart, "item/agentMessage/delta")) KIND_TEXT else return null
                            24 -> if (cur.spanEqualsExact(vStart, "item/reasoning/textDelta")) KIND_THINKING else return null
                            31 -> if (cur.spanEqualsExact(vStart, "item/reasoning/summaryTextDelta")) KIND_THINKING else return null
                            else -> return null
                        }
                    }
                    cur.spanEqualsExact(keyStart, "params") -> {
                        sawParams = true
                        if (!cur.expectChar('{')) return null
                        var pFirst = true
                        while (true) {
                            cur.skipWs()
                            if (cur.consumeChar('}')) break
                            if (!pFirst && !cur.expectChar(',')) return null
                            pFirst = false

                            val pkStart = cur.readPlainStringStart()
                            if (pkStart < 0 || cur.lastStrHadEscape) return null
                            val pkEnd = cur.lastStrEnd
                            if (!cur.expectChar(':')) return null

                            when (pkEnd - pkStart) {
                                8 -> if (cur.spanEqualsExact(pkStart, "threadId")) {
                                    cur.skipWs()
                                    if (cur.peek() == 'n') {
                                        if (!cur.skipNull()) return null
                                    } else {
                                        val tidStart = cur.readPlainStringStart()
                                        if (tidStart < 0) return null
                                        if (expectedThreadId != null) {
                                            val matches = if (!cur.lastStrHadEscape) {
                                                cur.spanEquals(tidStart, cur.lastStrEnd, expectedThreadId)
                                            } else {
                                                val decoded = cur.decodeLastString() ?: return null
                                                decoded == expectedThreadId
                                            }
                                            if (!matches) threadMismatch = true
                                        }
                                    }
                                } else if (!cur.skipValue()) return null
                                5 -> if (cur.spanEqualsExact(pkStart, "delta")) {
                                    cur.skipWs()
                                    if (cur.peek() == '"') {
                                        if (cur.readPlainStringStart() < 0) return null
                                        deltaText = cur.decodeLastString() ?: return null
                                    } else if (cur.peek() == 'n') {
                                        if (!cur.skipNull()) return null
                                    } else {
                                        return null
                                    }
                                } else if (!cur.skipValue()) return null
                                else -> if (!cur.skipValue()) return null
                            }
                        }
                    }
                    else -> if (!cur.skipValue()) return null
                }
                else -> if (!cur.skipValue()) return null
            }
        }
        cur.skipWs()
        if (cur.pos != line.length) return null
        if (deltaKind == 0 || !sawParams) return null
        if (threadMismatch) return DeltaResult(0, "")
        val txt = deltaText ?: return null
        return DeltaResult(deltaKind, txt)
    }

    /**
     * Extracts `(KIND_TEXT | KIND_THINKING, text)` from a Claude `stream-json`
     * `stream_event` -> `content_block_delta` (`text_delta` | `thinking_delta`) frame.
     */
    public fun parseClaudeStreamDelta(line: String): DeltaResult? {
        if (line.indexOf("content_block_delta") < 0) return null
        val cur = Cursor(line)
        if (!cur.expectChar('{')) return null

        var isStreamEvent = false
        var isContentBlockDelta = false
        var deltaKind = 0
        var textVal: String? = null
        var thinkingVal: String? = null

        var first = true
        while (true) {
            cur.skipWs()
            if (cur.consumeChar('}')) break
            if (!first && !cur.expectChar(',')) return null
            first = false

            val kStart = cur.readPlainStringStart()
            if (kStart < 0 || cur.lastStrHadEscape) return null
            val kEnd = cur.lastStrEnd
            if (!cur.expectChar(':')) return null

            when (kEnd - kStart) {
                4 -> if (cur.spanEqualsExact(kStart, "type")) {
                    val vStart = cur.readPlainStringStart()
                    if (vStart < 0 || cur.lastStrHadEscape) return null
                    if (!cur.spanEquals(vStart, cur.lastStrEnd, "stream_event")) return null
                    isStreamEvent = true
                } else if (!cur.skipValue()) return null
                5 -> if (cur.spanEqualsExact(kStart, "event")) {
                    if (!cur.expectChar('{')) return null
                    var eFirst = true
                    while (true) {
                        cur.skipWs()
                        if (cur.consumeChar('}')) break
                        if (!eFirst && !cur.expectChar(',')) return null
                        eFirst = false

                        val ekStart = cur.readPlainStringStart()
                        if (ekStart < 0 || cur.lastStrHadEscape) return null
                        val ekEnd = cur.lastStrEnd
                        if (!cur.expectChar(':')) return null

                        when (ekEnd - ekStart) {
                            4 -> if (cur.spanEqualsExact(ekStart, "type")) {
                                val evStart = cur.readPlainStringStart()
                                if (evStart < 0 || cur.lastStrHadEscape) return null
                                if (!cur.spanEquals(evStart, cur.lastStrEnd, "content_block_delta")) return null
                                isContentBlockDelta = true
                            } else if (!cur.skipValue()) return null
                            5 -> if (cur.spanEqualsExact(ekStart, "delta")) {
                                if (!cur.expectChar('{')) return null
                                var dFirst = true
                                while (true) {
                                    cur.skipWs()
                                    if (cur.consumeChar('}')) break
                                    if (!dFirst && !cur.expectChar(',')) return null
                                    dFirst = false

                                    val dkStart = cur.readPlainStringStart()
                                    if (dkStart < 0 || cur.lastStrHadEscape) return null
                                    val dkEnd = cur.lastStrEnd
                                    if (!cur.expectChar(':')) return null

                                    when (dkEnd - dkStart) {
                                        4 -> when {
                                            cur.spanEqualsExact(dkStart, "type") -> {
                                                val dvStart = cur.readPlainStringStart()
                                                if (dvStart < 0 || cur.lastStrHadEscape) return null
                                                deltaKind = when (cur.lastStrEnd - dvStart) {
                                                    10 -> if (cur.spanEqualsExact(dvStart, "text_delta")) KIND_TEXT else return null
                                                    14 -> if (cur.spanEqualsExact(dvStart, "thinking_delta")) KIND_THINKING else return null
                                                    else -> return null
                                                }
                                            }
                                            cur.spanEqualsExact(dkStart, "text") -> {
                                                cur.skipWs()
                                                if (cur.peek() == '"') {
                                                    if (cur.readPlainStringStart() < 0) return null
                                                    textVal = cur.decodeLastString() ?: return null
                                                } else if (cur.peek() == 'n') {
                                                    if (!cur.skipNull()) return null
                                                } else {
                                                    return null
                                                }
                                            }
                                            else -> if (!cur.skipValue()) return null
                                        }
                                        8 -> if (cur.spanEqualsExact(dkStart, "thinking")) {
                                            cur.skipWs()
                                            if (cur.peek() == '"') {
                                                if (cur.readPlainStringStart() < 0) return null
                                                thinkingVal = cur.decodeLastString() ?: return null
                                            } else if (cur.peek() == 'n') {
                                                if (!cur.skipNull()) return null
                                            } else {
                                                return null
                                            }
                                        } else if (!cur.skipValue()) return null
                                        else -> if (!cur.skipValue()) return null
                                    }
                                }
                            } else if (!cur.skipValue()) return null
                            else -> if (!cur.skipValue()) return null
                        }
                    }
                } else if (!cur.skipValue()) return null
                else -> if (!cur.skipValue()) return null
            }
        }
        cur.skipWs()
        if (cur.pos != line.length) return null
        if (!isStreamEvent || !isContentBlockDelta || deltaKind == 0) return null
        val txt = if (deltaKind == KIND_TEXT) textVal else thinkingVal
        return if (txt != null) DeltaResult(deltaKind, txt) else null
    }

    private class Cursor(private val s: String) {
        private val len = s.length
        var pos = 0
        var lastStrStart = 0
        var lastStrEnd = 0
        var lastStrHadEscape = false

        fun skipWs() {
            val str = s
            val l = len
            var p = pos
            while (p < l) {
                val c = str[p]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') p++ else break
            }
            pos = p
        }

        fun peek(): Char = if (pos < len) s[pos] else '\u0000'

        fun consumeChar(ch: Char): Boolean {
            if (pos < len && s[pos] == ch) {
                pos++
                return true
            }
            return false
        }

        fun expectChar(ch: Char): Boolean {
            var p = pos
            val str = s
            val l = len
            while (p < l) {
                val c = str[p]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') p++ else break
            }
            if (p < l && str[p] == ch) {
                pos = p + 1
                return true
            }
            pos = p
            return false
        }

        fun spanEquals(start: Int, end: Int, expected: String): Boolean =
            (end - start) == expected.length && s.regionMatches(start, expected, 0, expected.length)

        fun spanEqualsExact(start: Int, expected: String): Boolean =
            s.regionMatches(start, expected, 0, expected.length)

        /** Reads a JSON string token without boxing; returns start offset or `-1` on error. */
        fun readPlainStringStart(): Int {
            val str = s
            val l = len
            var p = pos
            while (p < l) {
                val c = str[p]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') p++ else break
            }
            if (p >= l || str[p] != '"') {
                pos = p
                return -1
            }
            p++
            val start = p
            var hadEsc = false
            while (p < l) {
                val c = str[p]
                if (c == '"') {
                    lastStrStart = start
                    lastStrEnd = p
                    lastStrHadEscape = hadEsc
                    pos = p + 1
                    return start
                }
                if (c == '\\') {
                    hadEsc = true
                    p += 2
                    if (p > l) {
                        pos = p
                        return -1
                    }
                } else if (c.code < 0x20) {
                    pos = p
                    return -1
                } else {
                    p++
                }
            }
            pos = p
            return -1
        }

        fun decodeLastString(): String? {
            if (!lastStrHadEscape) return s.substring(lastStrStart, lastStrEnd)
            val sb = StringBuilder(lastStrEnd - lastStrStart)
            var i = lastStrStart
            val end = lastStrEnd
            while (i < end) {
                val c = s[i]
                if (c != '\\') {
                    val runStart = i
                    i++
                    while (i < end && s[i] != '\\') i++
                    sb.append(s, runStart, i)
                } else {
                    i++
                    if (i >= end) return null
                    when (val esc = s[i++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > end) return null
                            val cp = parseHex4(s, i)
                            if (cp < 0) return null
                            sb.append(cp.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                }
            }
            return sb.toString()
        }

        /** Reads a flat content object like `{"type":"text","text":"..."}`, returning `null` if nested/complex. */
        fun readSimpleTextObject(): String? {
            if (!expectChar('{')) return null
            var text: String? = null
            var first = true
            while (true) {
                skipWs()
                if (consumeChar('}')) break
                if (!first && !expectChar(',')) return null
                first = false
                val kStart = readPlainStringStart()
                if (kStart < 0 || lastStrHadEscape) return null
                val kEnd = lastStrEnd
                if (!expectChar(':')) return null
                val kLen = kEnd - kStart
                if (kLen == 4 && spanEqualsExact(kStart, "text")) {
                    skipWs()
                    if (peek() != '"') return null
                    if (readPlainStringStart() < 0) return null
                    text = decodeLastString() ?: return null
                } else if (kLen == 7 && spanEqualsExact(kStart, "content")) {
                    // Nested content object -> defer to full DOM extractor.
                    return null
                } else {
                    if (!skipValue()) return null
                }
            }
            return text
        }

        fun skipNull(): Boolean {
            if (pos + 4 <= len && s.regionMatches(pos, "null", 0, 4)) {
                pos += 4
                return true
            }
            return false
        }

        fun skipValue(depth: Int = 0): Boolean {
            if (depth > 32) return false
            skipWs()
            if (pos >= len) return false
            when (s[pos]) {
                '"' -> return readPlainStringStart() >= 0
                '{' -> {
                    pos++
                    var first = true
                    while (true) {
                        skipWs()
                        if (consumeChar('}')) return true
                        if (!first && !expectChar(',')) return false
                        first = false
                        if (readPlainStringStart() < 0) return false
                        if (!expectChar(':')) return false
                        if (!skipValue(depth + 1)) return false
                    }
                }
                '[' -> {
                    pos++
                    var first = true
                    while (true) {
                        skipWs()
                        if (consumeChar(']')) return true
                        if (!first && !expectChar(',')) return false
                        first = false
                        if (!skipValue(depth + 1)) return false
                    }
                }
                't' -> return if (pos + 4 <= len && s.regionMatches(pos, "true", 0, 4)) { pos += 4; true } else false
                'f' -> return if (pos + 5 <= len && s.regionMatches(pos, "false", 0, 5)) { pos += 5; true } else false
                'n' -> return skipNull()
                '-', in '0'..'9' -> return skipNumber()
                else -> return false
            }
        }

        private fun skipNumber(): Boolean {
            val start = pos
            if (pos < len && s[pos] == '-') pos++
            if (pos >= len || s[pos] !in '0'..'9') return false
            if (s[pos] == '0') {
                pos++
            } else {
                while (pos < len && s[pos] in '0'..'9') pos++
            }
            if (pos < len && s[pos] == '.') {
                pos++
                if (pos >= len || s[pos] !in '0'..'9') return false
                while (pos < len && s[pos] in '0'..'9') pos++
            }
            if (pos < len && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < len && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= len || s[pos] !in '0'..'9') return false
                while (pos < len && s[pos] in '0'..'9') pos++
            }
            return pos > start
        }

        private fun parseHex4(str: String, offset: Int): Int {
            var acc = 0
            for (k in 0 until 4) {
                val c = str[offset + k]
                val d = when (c) {
                    in '0'..'9' -> c.code - '0'.code
                    in 'a'..'f' -> c.code - 'a'.code + 10
                    in 'A'..'F' -> c.code - 'A'.code + 10
                    else -> return -1
                }
                acc = (acc shl 4) or d
            }
            return acc
        }
    }
}
