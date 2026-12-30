package dev.pik.cli.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Formats a compact JSON preview of [element] bounded to at most [maxChars] characters without
 * serializing the entire JSON tree. Stops traversal immediately once [maxChars] is reached,
 * keeping allocations O([maxChars]) even for multi-megabyte tool payloads.
 */
internal fun formatJsonPreview(element: JsonElement, maxChars: Int): String {
    if (maxChars <= 0) return ""
    val sb = StringBuilder(minOf(maxChars + 8, 512))
    appendJsonBounded(sb, element, maxChars)
    return if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
}

private fun appendJsonBounded(sb: StringBuilder, elem: JsonElement, limit: Int) {
    if (sb.length >= limit) return
    when (elem) {
        is JsonNull -> sb.append("null")
        is JsonPrimitive -> {
            if (elem.isString) {
                appendQuotedBounded(sb, elem.content, limit)
            } else {
                val raw = elem.content
                val remain = limit - sb.length
                if (raw.length <= remain) sb.append(raw) else sb.append(raw, 0, remain)
            }
        }
        is JsonObject -> {
            sb.append('{')
            var first = true
            for ((k, v) in elem) {
                if (sb.length >= limit) return
                if (!first) sb.append(',')
                first = false
                appendQuotedBounded(sb, k, limit)
                if (sb.length >= limit) return
                sb.append(':')
                appendJsonBounded(sb, v, limit)
            }
            if (sb.length < limit) sb.append('}')
        }
        is JsonArray -> {
            sb.append('[')
            for (i in elem.indices) {
                if (sb.length >= limit) return
                if (i > 0) sb.append(',')
                appendJsonBounded(sb, elem[i], limit)
            }
            if (sb.length < limit) sb.append(']')
        }
    }
}

private fun appendQuotedBounded(sb: StringBuilder, text: String, limit: Int) {
    if (sb.length >= limit) return
    sb.append('"')
    for (i in 0 until text.length) {
        if (sb.length >= limit) return
        when (val ch = text[i]) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> {
                if (ch.code < 0x20) {
                    val hex = ch.code.toString(16).padStart(4, '0')
                    sb.append("\\u").append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
    }
    if (sb.length < limit) sb.append('"')
}
