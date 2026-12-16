package dev.pi.ai.util

import dev.pi.ai.model.PiAiJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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
    try {
        val parsed = parseJsonWithRepair(partialJson)
        if (parsed is JsonObject) return parsed
    } catch (_: Exception) {
        // Fall through to partial completion
    }
    val completed = completePartialJson(repairJson(partialJson))
    return try {
        (PiAiJson.parseToJsonElement(completed) as? JsonObject) ?: JsonObject(emptyMap())
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }
}

/**
 * Closes unclosed strings, objects, and arrays in a partial JSON prefix for streaming previews.
 */
private fun completePartialJson(input: String): String {
    val trimmed = input.trimEnd()
    if (trimmed.isEmpty()) return "{}"

    val stack = mutableListOf<Char>()
    var inString = false
    var escaped = false
    for (c in trimmed) {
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
                '{' -> stack.add('}')
                '[' -> stack.add(']')
                '}', ']' -> if (stack.isNotEmpty() && stack.last() == c) stack.removeAt(stack.lastIndex)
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
    // Strip trailing comma or colon (e.g. `{"a": 1,` or `{"a":`)
    work = work.trimEnd()
    while (work.endsWith(",") || work.endsWith(":")) {
        if (work.endsWith(":")) {
            // Remove incomplete key-value pair `"key":`
            val lastComma = findLastTopLevelComma(work)
            work = if (lastComma >= 0) work.substring(0, lastComma) else "{"
        } else {
            work = work.dropLast(1).trimEnd()
        }
    }

    val sb = StringBuilder(work)
    for (i in stack.lastIndex downTo 0) {
        sb.append(stack[i])
    }
    return sb.toString()
}

private fun findLastTopLevelComma(s: String): Int {
    var depth = 0
    var inStr = false
    var esc = false
    var lastComma = -1
    for (i in s.indices) {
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
                ',' -> if (depth == 1) lastComma = i
            }
        }
    }
    return lastComma
}
