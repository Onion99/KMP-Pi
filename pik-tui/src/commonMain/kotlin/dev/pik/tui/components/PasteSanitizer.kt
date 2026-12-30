package dev.pik.tui.components

/**
 * Sanitizes terminal pasted text before inserting into [Editor], [Input], or [SingleLineTextBuffer]:
 * - Zero-allocation fast path when [raw] is already clean
 * - Single-pass CRLF/CR normalization, tmux/Kitty CSI-u control decoding, ANSI CSI/OSC/SS3/APC stripping,
 *   non-printable ASCII/C1 control filtering, and tab expansion (`4` spaces in multiline mode, single space
 *   in single-line mode, removed in secret mode with BOM/whitespace trimming)
 */
public fun sanitizePastedText(
    raw: String,
    multiline: Boolean,
    trimSecret: Boolean = false,
): String {
    val len = raw.length
    if (len == 0) return ""

    // Fast path: scan linearly and return `raw` directly with zero allocations if nothing needs rewriting.
    var firstDirty = -1
    var i = 0
    while (i < len) {
        val ch = raw[i]
        val code = ch.code
        val dirty = when {
            ch == '\n' -> !multiline
            code < 0x20 -> true // includes \r, \t, \u001B, NUL..0x1F
            code == 0x7F || code in 0x80..0x9F -> true
            trimSecret && ch == '\uFEFF' -> true
            else -> false
        }
        if (dirty) {
            firstDirty = i
            break
        }
        i++
    }
    if (firstDirty < 0) {
        return if (trimSecret) raw.trim() else raw
    }

    val out = StringBuilder(len)
    if (firstDirty > 0) {
        out.append(raw, 0, firstDirty)
    }

    i = firstDirty
    while (i < len) {
        val ch = raw[i]
        val code = ch.code
        when {
            ch == '\u001B' -> {
                i = consumeEscapeSequence(raw, i, len, multiline, trimSecret, out)
            }
            ch == '\r' -> {
                if (i + 1 < len && raw[i + 1] == '\n') i++
                if (multiline) out.append('\n')
                else if (!trimSecret) out.append(' ')
                i++
            }
            ch == '\n' -> {
                if (multiline) out.append('\n')
                else if (!trimSecret) out.append(' ')
                i++
            }
            ch == '\t' -> {
                if (multiline) out.append("    ")
                else if (!trimSecret) out.append(' ')
                i++
            }
            code < 0x20 || code == 0x7F || code in 0x80..0x9F -> {
                i++
            }
            trimSecret && ch == '\uFEFF' -> {
                i++
            }
            else -> {
                out.append(ch)
                i++
            }
        }
    }
    val built = out.toString()
    return if (trimSecret) built.trim() else built
}

/**
 * Consumes an ANSI / CSI-u / OSC / APC / SS3 escape sequence starting at [start] (`raw[start] == '\u001B'`),
 * decoding tmux/Kitty CSI-u newline (`10`/`13`) and tab (`9`) escapes inline and returning the next index.
 */
private fun consumeEscapeSequence(
    raw: String,
    start: Int,
    len: Int,
    multiline: Boolean,
    trimSecret: Boolean,
    out: StringBuilder,
): Int {
    if (start + 1 >= len) return len
    val next = raw[start + 1]
    return when (next) {
        '[' -> {
            // CSI sequence: ESC [ <param bytes 0x30..0x3F>* <intermediate 0x20..0x2F>* <final 0x40..0x7E>
            var j = start + 2
            while (j < len) {
                val c = raw[j].code
                if (c in 0x40..0x7E) {
                    if (raw[j] == 'u') {
                        decodeCsiUInto(raw, start + 2, j, multiline, trimSecret, out)
                    }
                    return j + 1
                }
                if (c !in 0x20..0x3F) {
                    return j
                }
                j++
            }
            len
        }
        ']', '_', 'P', '^' -> {
            // OSC / APC / DCS / PM terminated by BEL (\u0007) or ST (ESC \)
            var j = start + 2
            while (j < len) {
                val c = raw[j]
                if (c == '\u0007') return j + 1
                if (c == '\u001B' && j + 1 < len && raw[j + 1] == '\\') return j + 2
                j++
            }
            len
        }
        'O' -> {
            // SS3: ESC O <single char>
            (start + 3).coerceAtMost(len)
        }
        else -> {
            // 2-byte ESC sequence (e.g. ESC c, ESC 7, ESC \)
            (start + 2).coerceAtMost(len)
        }
    }
}

private fun decodeCsiUInto(
    raw: String,
    paramStart: Int,
    paramEnd: Int,
    multiline: Boolean,
    trimSecret: Boolean,
    out: StringBuilder,
) {
    if (paramStart >= paramEnd) return
    var codepoint = 0
    var digits = 0
    var idx = paramStart
    while (idx < paramEnd) {
        val d = raw[idx].code - '0'.code
        if (d in 0..9) {
            if (codepoint > 100_000) return
            codepoint = codepoint * 10 + d
            digits++
            idx++
        } else {
            break
        }
    }
    if (digits == 0) return
    // Remaining characters before 'u' must only be digits, ':' or ';'
    while (idx < paramEnd) {
        val ch = raw[idx]
        if (ch !in '0'..'9' && ch != ';' && ch != ':') return
        idx++
    }
    when (codepoint) {
        10, 13 -> if (multiline) out.append('\n') else if (!trimSecret) out.append(' ')
        9 -> if (multiline) out.append("    ") else if (!trimSecret) out.append(' ')
    }
}

internal fun looksLikePastedFilePath(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || '\n' in trimmed) return false
    val unquoted = if (
        trimmed.length >= 2 &&
        ((trimmed.first() == '"' && trimmed.last() == '"') || (trimmed.first() == '\'' && trimmed.last() == '\''))
    ) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    if (unquoted.isEmpty()) return false
    if (unquoted.startsWith("/") || unquoted.startsWith("~/") || unquoted.startsWith("./") || unquoted.startsWith("../")) {
        return true
    }
    if (unquoted.startsWith("file://", ignoreCase = true)) return true
    if (unquoted.length >= 3 && unquoted[0].isLetter() && unquoted[1] == ':' && (unquoted[2] == '\\' || unquoted[2] == '/')) {
        return true
    }
    return false
}
