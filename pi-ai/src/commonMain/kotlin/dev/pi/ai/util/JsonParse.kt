package dev.pi.ai.util

import dev.pi.ai.model.PiAiJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.TimeSource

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

public fun parseJsonWithRepair(json: String): JsonElement {
    return try {
        PiAiJson.parseToJsonElement(json)
    } catch (firstError: Exception) {
        val repaired = repairJson(json)
        if (repaired != json) {
            PiAiJson.parseToJsonElement(repaired)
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
            argumentsError = "${e.message ?: e.toString()}\n\nReceived arguments:\n$json",
        )
    }
}

/**
 * Best-effort parser for incomplete JSON during tool-call streaming.
 * Always returns a [JsonObject] (empty when unparseable).
 */
public fun parseStreamingJson(partialJson: String?): JsonObject {
    if (partialJson.isNullOrBlank()) return JsonObject(emptyMap())
    val trimmed = partialJson.trimEnd()
    if (trimmed.isEmpty()) return JsonObject(emptyMap())

    // Fast path: only attempt direct parse (avoiding exception/stacktrace churn on every partial token)
    // when the buffer looks structurally closed.
    if (trimmed.endsWith("}")) {
        try {
            val parsed = parseJsonWithRepair(trimmed)
            if (parsed is JsonObject) return parsed
        } catch (_: Exception) {
            // Fall through to partial completion
        }
    }

    val repaired = repairJson(trimmed)
    val completed = completePartialJson(repaired)
    return try {
        (PiAiJson.parseToJsonElement(completed) as? JsonObject) ?: JsonObject(emptyMap())
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }
}

/**
 * Accumulates streamed tool-call JSON deltas in O(N) time while throttling partial JSON preview
 * parsing to avoid O(N^2) re-parsing across thousands of chunks.
 */
internal class StreamingToolJsonAccumulator(
    private val previewThrottleMs: Long = 120L,
) {
    private val buffer = StringBuilder()
    private var lastPreviewArgs: JsonObject = JsonObject(emptyMap())
    private var lastPreviewMark: TimeSource.Monotonic.ValueTimeMark? = null
    private var hasParsedOnce: Boolean = false

    val isNotEmpty: Boolean get() = buffer.isNotEmpty()

    fun append(delta: String): JsonObject {
        if (delta.isEmpty()) return lastPreviewArgs
        buffer.append(delta)
        val mark = lastPreviewMark
        val shouldParse = !hasParsedOnce ||
            mark == null ||
            mark.elapsedNow().inWholeMilliseconds >= previewThrottleMs ||
            (buffer.length <= 2048 && '}' in delta)
        if (shouldParse) {
            hasParsedOnce = true
            lastPreviewMark = TimeSource.Monotonic.markNow()
            lastPreviewArgs = parseStreamingJson(buffer.toString())
        }
        return lastPreviewArgs
    }

    fun rawText(): String = buffer.toString()

    fun finalize(overrideRaw: String? = null): ParsedToolCallArguments {
        val raw = if (!overrideRaw.isNullOrEmpty()) overrideRaw else buffer.toString()
        return parseToolCallArguments(raw)
    }
}

/**
 * Accumulates streamed text/thinking deltas in O(N) via a [StringBuilder] while throttling
 * immutable `String` snapshot materialization on large (>4 KiB) blocks to prevent O(N^2) copy churn.
 */
internal class StreamingTextAccumulator(
    initial: String = "",
    private val immediateThresholdChars: Int = 4096,
    private val snapshotIntervalMs: Long = 32L,
) {
    private val buffer = StringBuilder(initial)
    private var cachedSnapshot: String = initial
    private var lastSnapshotLen: Int = initial.length
    private var lastSnapshotMark: TimeSource.Monotonic.ValueTimeMark? = null

    fun append(delta: String) {
        if (delta.isNotEmpty()) buffer.append(delta)
    }

    /** Returns an up-to-date snapshot (throttled once the block grows large) and whether it changed. */
    fun previewSnapshot(): Pair<String, Boolean> {
        val len = buffer.length
        if (len == lastSnapshotLen) return cachedSnapshot to false
        val mark = lastSnapshotMark
        val shouldMaterialize = len <= immediateThresholdChars ||
            mark == null ||
            mark.elapsedNow().inWholeMilliseconds >= snapshotIntervalMs
        if (shouldMaterialize) {
            cachedSnapshot = buffer.toString()
            lastSnapshotLen = len
            lastSnapshotMark = TimeSource.Monotonic.markNow()
            return cachedSnapshot to true
        }
        return cachedSnapshot to false
    }

    /** Materializes the complete accumulated text (for block-end / done events). */
    fun fullText(): String {
        if (buffer.length != lastSnapshotLen) {
            cachedSnapshot = buffer.toString()
            lastSnapshotLen = buffer.length
        }
        return cachedSnapshot
    }
}

/**
 * Closes unclosed strings, objects, and arrays in a partial JSON prefix for streaming previews.
 */
private fun completePartialJson(input: String): String {
    val trimmed = input.trimEnd()
    if (trimmed.isEmpty()) return "{}"

    val stack = mutableListOf<Char>()
    val openPositions = mutableListOf<Int>()
    var inString = false
    var escaped = false
    for (i in trimmed.indices) {
        val c = trimmed[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                inString = false
            }
        } else {
            when (c) {
                '"' -> inString = true
                '{' -> {
                    stack.add('}')
                    openPositions.add(i)
                }
                '[' -> {
                    stack.add(']')
                    openPositions.add(i)
                }
                '}', ']' -> if (stack.isNotEmpty() && stack.last() == c) {
                    stack.removeAt(stack.lastIndex)
                    openPositions.removeAt(openPositions.lastIndex)
                }
            }
        }
    }

    var work = trimmed
    if (inString) {
        if (escaped && work.endsWith("\\")) {
            work = work.dropLast(1)
        }
        work += "\""
    }

    // Trim incomplete trailing syntax inside the innermost open container (e.g. `{"a": 1,`, `{"a":`, `{"a": 1, "b"`).
    work = trimIncompleteTail(work, stack, openPositions)

    val sb = StringBuilder(work.length + stack.size)
    sb.append(work)
    for (i in stack.lastIndex downTo 0) {
        sb.append(stack[i])
    }
    return sb.toString()
}

private fun trimIncompleteTail(
    initial: String,
    stack: List<Char>,
    openPositions: List<Int>,
): String {
    var work = initial.trimEnd()
    val currentDepth = stack.size
    val innermostOpen = openPositions.lastOrNull() ?: 0
    val inObject = stack.lastOrNull() == '}'

    while (work.isNotEmpty()) {
        val last = work.last()
        when {
            last == ',' -> {
                work = work.dropLast(1).trimEnd()
            }
            last == ':' -> {
                val lastComma = findLastCommaAtDepth(work, currentDepth, innermostOpen)
                work = if (lastComma >= 0) work.substring(0, lastComma).trimEnd()
                else work.substring(0, innermostOpen + 1)
            }
            // Dangling key without `:` inside an object, e.g. `{"a": 1, "b"` or `{"b"`
            inObject && last == '"' && isDanglingObjectKey(work, currentDepth, innermostOpen) -> {
                val lastComma = findLastCommaAtDepth(work, currentDepth, innermostOpen)
                work = if (lastComma >= 0) work.substring(0, lastComma).trimEnd()
                else work.substring(0, innermostOpen + 1)
            }
            // Incomplete bare token after `:` or `,` (e.g. `{"a": tr`, `{"a": 1.`, `{"a": -`)
            last != '"' && last != '}' && last != ']' && last != '{' && last != '[' &&
                !hasCompleteTrailingScalar(work, innermostOpen) -> {
                val lastComma = findLastCommaAtDepth(work, currentDepth, innermostOpen)
                work = if (lastComma >= 0) work.substring(0, lastComma).trimEnd()
                else work.substring(0, innermostOpen + 1)
            }
            else -> break
        }
    }
    return work
}

private fun isDanglingObjectKey(s: String, targetDepth: Int, innermostOpen: Int): Boolean {
    val startOfEntry = findLastCommaAtDepth(s, targetDepth, innermostOpen).let { if (it >= 0) it + 1 else innermostOpen + 1 }
    var depth = targetDepth
    var inStr = false
    var esc = false
    for (i in startOfEntry until s.length) {
        val c = s[i]
        if (inStr) {
            if (esc) esc = false
            else if (c == '\\') esc = true
            else if (c == '"') inStr = false
        } else {
            when (c) {
                '"' -> inStr = true
                '{', '[' -> depth++
                '}', ']' -> depth--
                ':' -> if (depth == targetDepth) return false
            }
        }
    }
    return true
}

private fun hasCompleteTrailingScalar(s: String, innermostOpen: Int): Boolean {
    var i = s.lastIndex
    while (i > innermostOpen) {
        val c = s[i]
        if (c == ':' || c == ',' || c == '[' || c == '{' || c.isWhitespace()) break
        i--
    }
    val token = s.substring(i + 1)
    if (token.isEmpty()) return true
    if (token == "true" || token == "false" || token == "null") return true
    if (token.endsWith('.') || token.endsWith('e') || token.endsWith('E') || token.endsWith('-') || token.endsWith('+')) {
        return false
    }
    return token.toDoubleOrNull()?.isFinite() == true
}

private fun findLastCommaAtDepth(s: String, targetDepth: Int, fromIndex: Int): Int {
    var depth = targetDepth
    var inStr = false
    var esc = false
    var lastComma = -1
    var i = fromIndex + 1
    while (i < s.length) {
        val c = s[i]
        if (inStr) {
            if (esc) esc = false
            else if (c == '\\') esc = true
            else if (c == '"') inStr = false
        } else {
            when (c) {
                '"' -> inStr = true
                '{', '[' -> depth++
                '}', ']' -> depth--
                ',' -> if (depth == targetDepth) lastComma = i
            }
        }
        i++
    }
    return lastComma
}
