package dev.pik.ai.util

import dev.pik.ai.model.PikAiJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val validJsonEscapes = setOf('"', '\\', '/', 'b', 'f', 'n', 'r', 't')

/**
 * Repairs malformed JSON string literals by:
 * - escaping raw control characters inside strings
 * - doubling backslashes before invalid escape characters
 */
public fun repairJson(json: String): String {
    val sb = StringBuilder(json.length + 16)
    var inString = false
    var i = 0
    while (i < json.length) {
        val c = json[i]
        if (!inString) {
            sb.append(c)
            if (c == '"') inString = true
            i++
            continue
        }
        if (c == '"') {
            sb.append(c)
            inString = false
            i++
            continue
        }
        if (c == '\\') {
            if (i + 1 >= json.length) {
                sb.append("\\\\")
                i++
                continue
            }
            val next = json[i + 1]
            if (next == 'u' && i + 5 < json.length && isHex4(json, i + 2)) {
                sb.append(json, i, i + 6)
                i += 6
                continue
            }
            if (next in validJsonEscapes) {
                sb.append('\\').append(next)
                i += 2
                continue
            }
            sb.append("\\\\")
            i++
            continue
        }
        val code = c.code
        if (code in 0x00..0x1F) {
            sb.append(escapeControlChar(c))
        } else {
            sb.append(c)
        }
        i++
    }
    return sb.toString()
}

private fun isHex4(s: String, start: Int): Boolean {
    for (idx in start until start + 4) {
        val ch = s[idx]
        val ok = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
        if (!ok) return false
    }
    return true
}

private fun escapeControlChar(c: Char): String = when (c) {
    '\b' -> "\\b"
    '\u000C' -> "\\f"
    '\n' -> "\\n"
    '\r' -> "\\r"
    '\t' -> "\\t"
    else -> "\\u" + c.code.toString(16).padStart(4, '0')
}

private const val MAX_JSON_NESTING_DEPTH: Int = 128
private const val MAX_ERROR_ARGS_CHARS: Int = 4096

internal fun truncateReceivedArgumentsForError(raw: String, maxChars: Int = MAX_ERROR_ARGS_CHARS): String {
    if (raw.length <= maxChars) return raw
    val omitted = raw.length - maxChars
    return raw.substring(0, maxChars) + "\n... (truncated $omitted chars)"
}

internal fun checkJsonNestingDepth(json: String, maxDepth: Int = MAX_JSON_NESTING_DEPTH) {
    var depth = 0
    var inString = false
    var escaped = false
    for (i in json.indices) {
        val c = json[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > maxDepth) {
                    throw IllegalArgumentException("JSON nesting depth exceeds maximum of $maxDepth")
                }
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }
}

public fun parseJsonWithRepair(json: String): JsonElement {
    checkJsonNestingDepth(json)
    return try {
        PikAiJson.parseToJsonElement(json)
    } catch (firstError: Exception) {
        val repaired = repairJson(json)
        if (repaired != json) {
            checkJsonNestingDepth(repaired)
            PikAiJson.parseToJsonElement(repaired)
        } else {
            throw firstError
        }
    }
}

public data class ParsedToolCallArguments(
    val arguments: JsonObject,
    val argumentsError: String? = null,
)

/**
 * Parses the model's complete arguments text of a finished tool call.
 * Returns empty arguments + [argumentsError] if malformed.
 */
public fun parseToolCallArguments(json: String?): ParsedToolCallArguments {
    if (json.isNullOrBlank()) return ParsedToolCallArguments(JsonObject(emptyMap()))
    return try {
        val parsed = parseJsonWithRepair(json)
        if (parsed !is JsonObject) {
            throw IllegalArgumentException("Tool arguments must be a JSON object")
        }
        ParsedToolCallArguments(arguments = parsed)
    } catch (e: Exception) {
        ParsedToolCallArguments(
            arguments = JsonObject(emptyMap()),
            argumentsError = "${e.message ?: e.toString()}\n\nReceived arguments:\n${truncateReceivedArgumentsForError(json)}",
        )
    }
}

/**
 * Best-effort parser for incomplete JSON during tool-call streaming.
 * Always returns a [JsonObject] (empty when unparseable).
 */
public fun parseStreamingJson(partialJson: String?): JsonObject {
    if (partialJson.isNullOrBlank()) return JsonObject(emptyMap())
    val parser = StreamingJsonParser()
    parser.append(partialJson)
    return parser.snapshotObject(force = true)
}

/**
 * Incremental O(N) tolerant JSON parser for streamed tool-call arguments.
 * Reads every incoming character once and shares completed immutable containers across snapshots,
 * using copy-credit budgeting so total snapshotting work stays O(N) even for multi-hundred-KB payloads.
 * Mirrors TS `@earendil-works/pik-ai` `StreamingJsonParser`.
 */
public class StreamingJsonParser {
    private companion object {
        const val PHASE_KEY: Int = 0
        const val PHASE_COLON: Int = 1
        const val PHASE_VALUE: Int = 2
        const val PHASE_COMMA: Int = 3
        const val CREDIT_PER_APPEND: Long = 64L
        const val CREDIT_PER_CHAR: Long = 4L
        const val MAX_PENDING_SCALAR_LEN: Int = 64
    }

    private class Frame(
        val isArray: Boolean,
        val obj: LinkedHashMap<String, JsonElement>?,
        val arr: ArrayList<JsonElement>?,
        val targetKey: String?,
        val validSlot: Boolean,
    ) {
        var key: String? = null
        var phase: Int = if (isArray) PHASE_VALUE else PHASE_KEY
        var size: Int = 0
    }

    private class OpenString(
        val isKey: Boolean,
        val validSlot: Boolean,
        val targetKey: String?,
    ) {
        val text: StringBuilder = StringBuilder()
        var inEscape: Boolean = false
        var unicodeDigitsNeeded: Int = 0
        var unicodeAccum: Int = 0
        val unicodeRaw: StringBuilder = StringBuilder(6)
    }

    private var root: JsonElement? = null
    private var done: Boolean = false
    private val stack = ArrayList<Frame>(8)
    private var overflowDepth: Int = 0
    private var openString: OpenString? = null
    private val scalar = StringBuilder()
    private var scalarValidSlot: Boolean = false
    private var scalarTargetKey: String? = null
    private var pathCost: Long = 0L
    private var credit: Long = 0L
    private var dirty: Boolean = false
    private var cachedSnapshot: JsonElement? = null
    private var cachedObjectSnapshot: JsonObject = JsonObject(emptyMap())

    public fun append(text: String) {
        if (text.isEmpty() || done) return
        credit += CREDIT_PER_APPEND + CREDIT_PER_CHAR * text.length
        var index = 0
        val len = text.length
        while (index < len && !done) {
            val open = openString
            if (open != null) {
                index = readString(open, text, index)
            } else if (scalar.isNotEmpty()) {
                index = readScalar(text, index)
            } else {
                structural(text[index++])
            }
        }
    }

    public fun snapshot(force: Boolean = false): JsonElement? {
        if (!dirty && !force) return cachedSnapshot
        if (!dirty && cachedSnapshot != null) return cachedSnapshot
        val openStrCost = openString?.takeIf { !it.isKey && it.validSlot }?.text?.length?.toLong() ?: 0L
        val pendingScalar = pendingScalarElement()
        val cost = pathCost + openStrCost + (if (pendingScalar != null) 1L else 0L)
        if (!force && cachedSnapshot != null && cost > credit) {
            return cachedSnapshot
        }
        credit = (credit - cost).coerceAtLeast(0L)
        dirty = false
        val snap = buildSnapshot(pendingScalar)
        cachedSnapshot = snap
        if (snap is JsonObject) cachedObjectSnapshot = snap
        return snap
    }

    public fun snapshotObject(force: Boolean = false): JsonObject {
        val snap = snapshot(force)
        return (snap as? JsonObject) ?: cachedObjectSnapshot
    }

    private fun readString(open: OpenString, text: String, start: Int): Int {
        var runStart = start
        val len = text.length
        var i = start
        while (i < len) {
            val c = text[i]
            if (open.inEscape) {
                if (continueEscape(open, c)) {
                    runStart = i + 1
                    i++
                    continue
                }
                // Not part of the escape: process `c` normally below
                runStart = i
            }
            if (c == '"') {
                if (i > runStart) appendStringSlice(open, text, runStart, i)
                endString(open)
                return i + 1
            }
            if (c == '\\') {
                if (i > runStart) appendStringSlice(open, text, runStart, i)
                open.inEscape = true
                open.unicodeDigitsNeeded = 0
                open.unicodeAccum = 0
                open.unicodeRaw.clear()
                runStart = i + 1
            }
            i++
        }
        if (len > runStart) appendStringSlice(open, text, runStart, len)
        return len
    }

    private fun continueEscape(open: OpenString, c: Char): Boolean {
        if (open.unicodeDigitsNeeded > 0) {
            val digit = hexValue(c)
            if (digit >= 0) {
                open.unicodeAccum = (open.unicodeAccum shl 4) or digit
                open.unicodeRaw.append(c)
                open.unicodeDigitsNeeded--
                if (open.unicodeDigitsNeeded == 0) {
                    open.inEscape = false
                    open.text.append(open.unicodeAccum.toChar())
                    if (!open.isKey && open.validSlot) dirty = true
                }
                return true
            }
            // Invalid \u escape: emit literal `\` + `u` + collected digits and reprocess `c`
            open.inEscape = false
            open.unicodeDigitsNeeded = 0
            open.text.append('\\').append('u').append(open.unicodeRaw)
            open.unicodeRaw.clear()
            if (!open.isKey && open.validSlot) dirty = true
            return false
        }
        when (c) {
            '"' -> { open.inEscape = false; open.text.append('"') }
            '\\' -> { open.inEscape = false; open.text.append('\\') }
            '/' -> { open.inEscape = false; open.text.append('/') }
            'b' -> { open.inEscape = false; open.text.append('\b') }
            'f' -> { open.inEscape = false; open.text.append('\u000C') }
            'n' -> { open.inEscape = false; open.text.append('\n') }
            'r' -> { open.inEscape = false; open.text.append('\r') }
            't' -> { open.inEscape = false; open.text.append('\t') }
            'u' -> {
                open.unicodeDigitsNeeded = 4
                open.unicodeAccum = 0
                open.unicodeRaw.clear()
                return true
            }
            else -> {
                // Invalid escape (e.g. `\d`, `\path`): keep literal backslash and reprocess `c`
                open.inEscape = false
                open.text.append('\\')
                if (!open.isKey && open.validSlot) dirty = true
                return false
            }
        }
        if (!open.isKey && open.validSlot) dirty = true
        return true
    }

    private fun appendStringSlice(open: OpenString, src: String, start: Int, end: Int) {
        open.text.append(src, start, end)
        if (!open.isKey && open.validSlot) dirty = true
    }

    private fun endString(open: OpenString) {
        if (open.inEscape) {
            // Trailing incomplete escape right before closing quote
            if (open.unicodeDigitsNeeded > 0) {
                open.text.append('\\').append('u').append(open.unicodeRaw)
            } else {
                open.text.append('\\')
            }
        }
        openString = null
        val str = open.text.toString()
        if (open.isKey) {
            val frame = stack.lastOrNull()
            if (frame != null && !frame.isArray) {
                frame.key = str
                frame.phase = PHASE_COLON
            }
        } else if (open.validSlot) {
            commitValue(JsonPrimitive(str), open.targetKey)
        }
    }

    private fun readScalar(text: String, start: Int): Int {
        var end = start
        val len = text.length
        while (end < len && !isJsonDelimiter(text[end])) end++
        if (end > start) {
            if (scalar.length < MAX_PENDING_SCALAR_LEN + 2) {
                val room = (MAX_PENDING_SCALAR_LEN + 2) - scalar.length
                val take = minOf(end - start, room)
                scalar.append(text, start, start + take)
            }
            if (scalarValidSlot) dirty = true
        }
        if (end < len) endScalar()
        return end
    }

    private fun endScalar() {
        val raw = scalar.toString()
        val valid = scalarValidSlot
        val tKey = scalarTargetKey
        scalar.clear()
        scalarValidSlot = false
        scalarTargetKey = null
        if (!valid) return
        val elem = parseCompleteScalar(raw) ?: return
        commitValue(elem, tKey)
    }

    private fun pendingScalarElement(): JsonElement? {
        if (scalar.isEmpty() || !scalarValidSlot || scalar.length > MAX_PENDING_SCALAR_LEN) return null
        val raw = scalar.toString()
        parseCompleteScalar(raw)?.let { return it }
        // Trim incomplete exponent suffix like `1e`, `1e+`, `1e-` or trailing `.`
        val trimmed = when {
            raw.endsWith('.') && raw.length > 1 -> raw.dropLast(1)
            raw.length >= 2 && (raw.endsWith('e') || raw.endsWith('E')) -> raw.dropLast(1)
            raw.length >= 3 && (raw.endsWith('+') || raw.endsWith('-')) &&
                (raw[raw.length - 2] == 'e' || raw[raw.length - 2] == 'E') -> raw.dropLast(2)
            else -> null
        }
        return trimmed?.let(::parseCompleteScalar)
    }

    private fun structural(c: Char) {
        if (overflowDepth > 0) {
            when (c) {
                '"' -> openString = OpenString(isKey = false, validSlot = false, targetKey = null)
                '{', '[' -> overflowDepth++
                '}', ']' -> overflowDepth--
            }
            return
        }
        when (c) {
            ' ', '\t', '\n', '\r' -> return
            '"' -> startString()
            '{' -> openContainer(isArray = false)
            '[' -> openContainer(isArray = true)
            '}', ']' -> closeContainer(isArray = c == ']')
            ':' -> {
                val frame = stack.lastOrNull()
                if (frame != null && !frame.isArray && frame.phase == PHASE_COLON) {
                    frame.phase = PHASE_VALUE
                }
            }
            ',' -> {
                val frame = stack.lastOrNull()
                if (frame != null) {
                    frame.phase = if (frame.isArray) PHASE_VALUE else PHASE_KEY
                    frame.key = null
                }
            }
            else -> {
                val (valid, key) = resolveValueSlot()
                scalar.clear()
                scalar.append(c)
                scalarValidSlot = valid
                scalarTargetKey = key
                if (valid) dirty = true
            }
        }
    }

    private fun startString() {
        val frame = stack.lastOrNull()
        if (frame != null && !frame.isArray && (frame.phase == PHASE_KEY || frame.phase == PHASE_COMMA)) {
            openString = OpenString(isKey = true, validSlot = false, targetKey = null)
            return
        }
        val (valid, key) = resolveValueSlot()
        openString = OpenString(isKey = false, validSlot = valid, targetKey = key)
        if (valid) dirty = true
    }

    private fun resolveValueSlot(): Pair<Boolean, String?> {
        val frame = stack.lastOrNull() ?: return (root == null) to null
        if (frame.isArray) return true to null
        if ((frame.phase == PHASE_VALUE || frame.phase == PHASE_COLON) && frame.key != null) {
            return true to frame.key
        }
        return false to null
    }

    private fun openContainer(isArray: Boolean) {
        if (stack.size >= MAX_JSON_NESTING_DEPTH) {
            // Stop nesting deeper than MAX_JSON_NESTING_DEPTH without allocating extra stack frames.
            overflowDepth++
            return
        }
        val (valid, key) = resolveValueSlot()
        val frame = Frame(
            isArray = isArray,
            obj = if (isArray) null else LinkedHashMap(),
            arr = if (isArray) ArrayList() else null,
            targetKey = key,
            validSlot = valid,
        )
        stack.add(frame)
        pathCost += 1L
        if (valid) dirty = true
    }

    private fun closeContainer(isArray: Boolean) {
        val frame = stack.lastOrNull() ?: return
        if (frame.isArray != isArray) return
        stack.removeAt(stack.lastIndex)
        pathCost -= (frame.size + 1).toLong()
        if (!frame.validSlot) return
        val frozen: JsonElement = if (frame.isArray) JsonArray(frame.arr!!) else JsonObject(frame.obj!!)
        commitValue(frozen, frame.targetKey)
    }

    private fun commitValue(value: JsonElement, targetKey: String?) {
        val parent = stack.lastOrNull()
        if (parent == null) {
            if (root == null) {
                root = value
                done = true
                dirty = true
            }
            return
        }
        if (parent.isArray) {
            parent.arr!!.add(value)
            parent.size++
            pathCost += 1L
            parent.phase = PHASE_COMMA
        } else if (targetKey != null) {
            val prev = parent.obj!!.put(targetKey, value)
            if (prev == null) {
                parent.size++
                pathCost += 1L
            }
            parent.key = null
            parent.phase = PHASE_COMMA
        }
        dirty = true
    }

    private fun buildSnapshot(pendingScalar: JsonElement?): JsonElement? {
        if (stack.isEmpty()) {
            return root ?: pendingScalar
        }
        // Build innermost open container upwards, sharing all already-closed children
        var childVal: JsonElement? = null
        var childKey: String? = null
        var hasChild = false

        val open = openString
        if (open != null && !open.isKey && open.validSlot) {
            childVal = JsonPrimitive(open.text.toString())
            childKey = open.targetKey
            hasChild = true
        } else if (pendingScalar != null && scalarValidSlot) {
            childVal = pendingScalar
            childKey = scalarTargetKey
            hasChild = true
        }

        for (i in stack.lastIndex downTo 0) {
            val frame = stack[i]
            val snap: JsonElement = if (frame.isArray) {
                val list = ArrayList<JsonElement>(frame.arr!!.size + if (hasChild) 1 else 0)
                list.addAll(frame.arr)
                if (hasChild) list.add(childVal!!)
                JsonArray(list)
            } else {
                val map = LinkedHashMap<String, JsonElement>(frame.obj!!.size + if (hasChild) 2 else 0)
                map.putAll(frame.obj)
                if (hasChild && childKey != null) {
                    map[childKey] = childVal!!
                }
                JsonObject(map)
            }
            if (frame.validSlot) {
                childVal = snap
                childKey = frame.targetKey
                hasChild = true
            } else {
                hasChild = false
                childVal = null
                childKey = null
            }
        }
        return if (hasChild) childVal else root
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun isJsonDelimiter(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' ||
            c == ',' || c == '}' || c == ']' || c == ':' || c == '"' || c == '{' || c == '['

    private fun parseCompleteScalar(raw: String): JsonElement? = when (raw) {
        "true" -> JsonPrimitive(true)
        "false" -> JsonPrimitive(false)
        "null" -> JsonNull
        else -> {
            if (raw.isEmpty()) null
            else {
                val first = raw[0]
                if (first != '-' && first !in '0'..'9') null
                else raw.toLongOrNull()?.let { JsonPrimitive(it) }
                    ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
            }
        }
    }
}

/**
 * Accumulates streamed tool-call JSON deltas in strictly O(N) time and memory via [StreamingJsonParser]
 * while preserving the raw JSON string for strict final validation.
 */
internal class StreamingToolJsonAccumulator {
    private val rawBuffer = StringBuilder()
    private val parser = StreamingJsonParser()

    val isNotEmpty: Boolean get() = rawBuffer.isNotEmpty()

    fun append(delta: String): JsonObject {
        if (delta.isEmpty()) return parser.snapshotObject()
        rawBuffer.append(delta)
        parser.append(delta)
        return parser.snapshotObject()
    }

    fun rawText(): String = rawBuffer.toString()

    fun finalize(overrideRaw: String? = null): ParsedToolCallArguments {
        val raw = if (!overrideRaw.isNullOrEmpty()) overrideRaw else rawBuffer.toString()
        return parseToolCallArguments(raw)
    }
}

/**
 * Accumulates streamed text/thinking deltas in O(N) via a [StringBuilder] while strictly bounding
 * immutable `String` snapshot materialization by copy-credit budgeting (`<= ~4x` total char copies
 * regardless of network pacing or message size), eliminating O(N^2) copy amplification.
 */
internal class StreamingTextAccumulator(
    initial: String = "",
    private val immediateThresholdChars: Int = 256,
    private val creditPerChar: Long = 4L,
) {
    private val buffer = StringBuilder(initial)
    private var cachedSnapshot: String = initial
    private var lastSnapshotLen: Int = initial.length
    private var copyCredit: Long = 0L

    val length: Int get() = buffer.length

    fun append(delta: String) {
        if (delta.isNotEmpty()) {
            buffer.append(delta)
            copyCredit += delta.length.toLong() * creditPerChar
        }
    }

    /** Returns an up-to-date snapshot (strictly O(N) amortized total copy work) and whether it changed. */
    fun previewSnapshot(): Pair<String, Boolean> {
        val len = buffer.length
        if (len == lastSnapshotLen) return cachedSnapshot to false
        val shouldMaterialize = lastSnapshotLen == 0 ||
            len <= immediateThresholdChars ||
            copyCredit >= len.toLong()
        if (shouldMaterialize) {
            cachedSnapshot = buffer.toString()
            lastSnapshotLen = len
            copyCredit = 0L
            return cachedSnapshot to true
        }
        return cachedSnapshot to false
    }

    /** Materializes the complete accumulated text (for block-end / done events). */
    fun fullText(): String {
        if (buffer.length != lastSnapshotLen) {
            cachedSnapshot = buffer.toString()
            lastSnapshotLen = buffer.length
            copyCredit = 0L
        }
        return cachedSnapshot
    }
}
