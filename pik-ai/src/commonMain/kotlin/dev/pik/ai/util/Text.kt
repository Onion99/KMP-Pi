package dev.pik.ai.util

import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent

/** Extract and join text blocks from content with a zero-allocation fast path for 0/1 text blocks. */
public fun contentText(content: List<ContentBlock>, separator: String = "\n"): String {
    var first: String? = null
    var sb: StringBuilder? = null
    for (i in content.indices) {
        val block = content[i] as? TextContent ?: continue
        if (first == null) {
            first = block.text
        } else {
            if (sb == null) {
                sb = StringBuilder(first.length + separator.length + block.text.length)
                sb.append(first)
            }
            sb.append(separator)
            sb.append(block.text)
        }
    }
    return sb?.toString() ?: first ?: ""
}

/** Render a system message as a complete prompt: its content followed by active sections. */
public fun getSystemMessageText(message: SystemMessage): String {
    val parts = mutableListOf<String>()
    val base = contentText(message.content)
    if (base.isNotEmpty()) parts += base
    message.sections?.values?.forEach { text ->
        if (text != null && text.isNotEmpty()) parts += text
    }
    return parts.joinToString("\n\n")
}

/**
 * Render a mid-conversation system message update for APIs that accept mid-conversation system messages.
 */
public fun renderSystemMessageUpdate(message: SystemMessage): String {
    val parts = mutableListOf<String>()
    val text = contentText(message.content)
    if (text.isNotEmpty()) parts += text
    message.sections?.forEach { (name, value) ->
        parts += if (value == null) {
            "Removed system prompt section \"$name\"."
        } else {
            "Updated system prompt section \"$name\":\n\n$value"
        }
    }
    return parts.joinToString("\n\n")
}

/**
 * Replaces lone UTF-16 surrogates with U+FFFD so strict JSON/UTF-8 APIs never reject tool output.
 */
public fun sanitizeSurrogates(input: String): String {
    var needsFix = false
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (c.isHighSurrogate()) {
            if (i + 1 < input.length && input[i + 1].isLowSurrogate()) {
                i += 2
            } else {
                needsFix = true
                break
            }
        } else if (c.isLowSurrogate()) {
            needsFix = true
            break
        } else {
            i++
        }
    }
    if (!needsFix) return input

    return buildString(input.length) {
        var idx = 0
        while (idx < input.length) {
            val c = input[idx]
            if (c.isHighSurrogate()) {
                if (idx + 1 < input.length && input[idx + 1].isLowSurrogate()) {
                    append(c)
                    append(input[idx + 1])
                    idx += 2
                } else {
                    append('\uFFFD')
                    idx++
                }
            } else if (c.isLowSurrogate()) {
                append('\uFFFD')
                idx++
            } else {
                append(c)
                idx++
            }
        }
    }
}
