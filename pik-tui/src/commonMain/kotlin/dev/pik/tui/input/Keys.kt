package dev.pik.tui.input

/**
 * Helper builders for canonical key identifiers (mirrors TS `@earendil-works/pik-tui` `keys.ts`).
 */
public object Key {
    public fun ctrl(key: String): String = "ctrl+${key.lowercase()}"
    public fun shift(key: String): String = "shift+${key.lowercase()}"
    public fun alt(key: String): String = "alt+${key.lowercase()}"
    public fun ctrlShift(key: String): String = "ctrl+shift+${key.lowercase()}"
    public fun ctrlAlt(key: String): String = "ctrl+alt+${key.lowercase()}"
    public fun shiftAlt(key: String): String = "shift+alt+${key.lowercase()}"
}

public const val BRACKETED_PASTE_START: String = "\u001B[200~"
public const val BRACKETED_PASTE_END: String = "\u001B[201~"

private fun parseAsciiInt(data: String, start: Int, end: Int): Int {
    if (start >= end) return -1
    var value = 0
    var i = start
    while (i < end) {
        val d = data[i].code - '0'.code
        if (d !in 0..9) return -1
        if (value > 214_748_364 || (value == 214_748_364 && d > 7)) return -1
        value = value * 10 + d
        i++
    }
    return value
}

public enum class MouseEventKind {
    WHEEL_UP,
    WHEEL_DOWN,
    PRESS,
    RELEASE,
    MOVE,
}

public data class MouseEvent(
    val kind: MouseEventKind,
    val col: Int,
    val row: Int,
    val button: Int,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val ctrl: Boolean = false,
)

/**
 * Parses SGR (`\x1b[<btn;col;rowM`/`m`) and X10 (`\x1b[M<cb><cx><cy>`) terminal mouse reports
 * with zero Regex/String allocations.
 */
public fun parseMouseEvent(data: String): MouseEvent? {
    val len = data.length
    if (len < 6 || data[0] != '\u001B' || data[1] != '[') return null
    if (data[2] == '<') {
        val last = data[len - 1]
        if (last != 'M' && last != 'm') return null
        val semi1 = data.indexOf(';', 3)
        if (semi1 <= 3) return null
        val semi2 = data.indexOf(';', semi1 + 1)
        if (semi2 <= semi1 + 1 || semi2 >= len - 1) return null
        val cb = parseAsciiInt(data, 3, semi1)
        val col = parseAsciiInt(data, semi1 + 1, semi2)
        val row = parseAsciiInt(data, semi2 + 1, len - 1)
        if (cb < 0 || col < 0 || row < 0) return null
        val isRelease = last == 'm'
        val shift = (cb and 4) != 0
        val alt = (cb and 8) != 0
        val ctrl = (cb and 16) != 0
        val isMotion = (cb and 32) != 0
        val isWheel = (cb and 64) != 0
        val btn = cb and 3
        val kind = when {
            isWheel && btn == 0 -> MouseEventKind.WHEEL_UP
            isWheel && btn == 1 -> MouseEventKind.WHEEL_DOWN
            isMotion -> MouseEventKind.MOVE
            isRelease -> MouseEventKind.RELEASE
            else -> MouseEventKind.PRESS
        }
        return MouseEvent(kind = kind, col = col, row = row, button = btn, shift = shift, alt = alt, ctrl = ctrl)
    }
    if (data[2] == 'M' && len == 6) {
        val cb = (data[3].code - 32).coerceAtLeast(0)
        val col = (data[4].code - 32).coerceAtLeast(1)
        val row = (data[5].code - 32).coerceAtLeast(1)
        val shift = (cb and 4) != 0
        val alt = (cb and 8) != 0
        val ctrl = (cb and 16) != 0
        val isMotion = (cb and 32) != 0
        val isWheel = (cb and 64) != 0
        val btn = cb and 3
        val kind = when {
            isWheel && btn == 0 -> MouseEventKind.WHEEL_UP
            isWheel && btn == 1 -> MouseEventKind.WHEEL_DOWN
            isMotion -> MouseEventKind.MOVE
            btn == 3 -> MouseEventKind.RELEASE
            else -> MouseEventKind.PRESS
        }
        return MouseEvent(kind = kind, col = col, row = row, button = btn, shift = shift, alt = alt, ctrl = ctrl)
    }
    return null
}

private val SINGLE_ASCII_KEYS: Array<String?> = Array<String?>(128) { code ->
    when (code) {
        0x00 -> "ctrl+space"
        0x08, 0x7F -> "backspace"
        0x09 -> "tab"
        0x0A, 0x0D -> "enter"
        0x1B -> "escape"
        0x1F -> "ctrl+_"
        0x20 -> "space"
        in 1..26 -> "ctrl+${('a'.code + code - 1).toChar()}"
        in 0x21..0x7E -> code.toChar().lowercaseChar().toString()
        else -> null
    }
}

private inline fun parseKittyCsiU(
    data: String,
    onMatch: (code: Int, shifted: Int, base: Int, mod: Int, eventType: Int) -> Unit,
): Boolean {
    val len = data.length
    if (len < 4 || data[0] != '\u001B' || data[1] != '[' || data[len - 1] != 'u') return false
    val bodyEnd = len - 1
    val semi = data.indexOf(';', 2).let { if (it in 2 until bodyEnd) it else bodyEnd }
    val c1 = data.indexOf(':', 2).let { if (it in 2 until semi) it else semi }
    val code = parseAsciiInt(data, 2, c1)
    if (code < 0) return false
    var shifted = -1
    var base = -1
    if (c1 < semi) {
        val c2 = data.indexOf(':', c1 + 1).let { if (it in (c1 + 1) until semi) it else semi }
        if (c2 > c1 + 1) {
            shifted = parseAsciiInt(data, c1 + 1, c2)
            if (shifted < 0) return false
        }
        if (c2 < semi) {
            if (data.indexOf(':', c2 + 1) in (c2 + 1) until semi) return false
            if (semi > c2 + 1) {
                base = parseAsciiInt(data, c2 + 1, semi)
                if (base < 0) return false
            }
        }
    }
    var mod = 1
    var eventType = 1
    if (semi < bodyEnd) {
        val modStart = semi + 1
        if (data.indexOf(';', modStart) in modStart until bodyEnd) return false
        val ec = data.indexOf(':', modStart).let { if (it in modStart until bodyEnd) it else bodyEnd }
        mod = parseAsciiInt(data, modStart, ec)
        if (mod < 0) return false
        if (ec < bodyEnd) {
            if (data.indexOf(':', ec + 1) in (ec + 1) until bodyEnd) return false
            eventType = parseAsciiInt(data, ec + 1, bodyEnd)
            if (eventType < 0) return false
        }
    }
    onMatch(code, shifted, base, mod, eventType)
    return true
}

private inline fun parseModifyOtherKeys(
    data: String,
    onMatch: (mod: Int, code: Int) -> Unit,
): Boolean {
    val len = data.length
    if (len < 9 || data[len - 1] != '~' || !data.startsWith("\u001B[27;")) return false
    val bodyEnd = len - 1
    val semi2 = data.indexOf(';', 5)
    if (semi2 <= 5 || semi2 >= bodyEnd - 1) return false
    if (data.indexOf(';', semi2 + 1) in (semi2 + 1) until bodyEnd) return false
    val mod = parseAsciiInt(data, 5, semi2)
    val code = parseAsciiInt(data, semi2 + 1, bodyEnd)
    if (mod < 0 || code < 0) return false
    onMatch(mod, code)
    return true
}

private inline fun parseCsiTilde(
    data: String,
    onMatch: (num: Int, mod: Int, eventType: Int) -> Unit,
): Boolean {
    val len = data.length
    if (len < 4 || data[0] != '\u001B' || data[1] != '[' || data[len - 1] != '~') return false
    val bodyEnd = len - 1
    val semi = data.indexOf(';', 2).let { if (it in 2 until bodyEnd) it else bodyEnd }
    val num = parseAsciiInt(data, 2, semi)
    if (num < 0) return false
    var mod = 1
    var eventType = 1
    if (semi < bodyEnd) {
        val mStart = semi + 1
        if (data.indexOf(';', mStart) in mStart until bodyEnd) return false
        val ec = data.indexOf(':', mStart).let { if (it in mStart until bodyEnd) it else bodyEnd }
        mod = parseAsciiInt(data, mStart, ec)
        if (mod < 0) return false
        if (ec < bodyEnd) {
            eventType = parseAsciiInt(data, ec + 1, bodyEnd)
            if (eventType < 0) return false
        }
    }
    onMatch(num, mod, eventType)
    return true
}

private inline fun parseCsiModifiedFunc(
    data: String,
    onMatch: (mod: Int, eventType: Int, finalChar: Char) -> Unit,
): Boolean {
    val len = data.length
    if (len < 6 || !data.startsWith("\u001B[1;")) return false
    val bodyEnd = len - 1
    val finalChar = data[bodyEnd]
    val ec = data.indexOf(':', 4).let { if (it in 4 until bodyEnd) it else bodyEnd }
    val mod = parseAsciiInt(data, 4, ec)
    if (mod < 0) return false
    var eventType = 1
    if (ec < bodyEnd) {
        eventType = parseAsciiInt(data, ec + 1, bodyEnd)
        if (eventType < 0) return false
    }
    onMatch(mod, eventType, finalChar)
    return true
}

public fun isBracketedPaste(data: String): Boolean =
    data.length >= BRACKETED_PASTE_START.length + BRACKETED_PASTE_END.length &&
        data[0] == '\u001B' &&
        data.startsWith(BRACKETED_PASTE_START) &&
        data.endsWith(BRACKETED_PASTE_END)

public fun extractBracketedPaste(data: String): String? =
    if (isBracketedPaste(data)) {
        data.substring(BRACKETED_PASTE_START.length, data.length - BRACKETED_PASTE_END.length)
    } else {
        null
    }

public fun isKeyRelease(data: String): Boolean {
    val len = data.length
    if (len < 6 || data[0] != '\u001B' || data[1] != '[') return false
    if (':' !in data) return false
    if (isBracketedPaste(data)) return false
    var release = false
    when (data[len - 1]) {
        'u' -> parseKittyCsiU(data) { _, _, _, _, ev -> release = (ev == 3) }
        '~' -> parseCsiTilde(data) { _, _, ev -> release = (ev == 3) }
        'A', 'B', 'C', 'D', 'H', 'F', 'P', 'Q', 'R', 'S', 'Z' ->
            parseCsiModifiedFunc(data) { _, ev, _ -> release = (ev == 3) }
    }
    return release
}

public fun matchesKey(data: String, keyId: String): Boolean {
    val parsed = parseKey(data) ?: return false
    return parsed == normalizeKeyId(keyId)
}

public fun normalizeKeyId(keyId: String): String {
    if (keyId.isEmpty()) return ""
    if ('+' !in keyId) {
        for (i in 0 until keyId.length) {
            if (keyId[i] in 'A'..'Z') return keyId.lowercase()
        }
        return keyId
    }
    val parts = keyId.lowercase().split('+').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return ""
    val key = parts.last()
    val mods = parts.dropLast(1).toSet()
    return buildString {
        if ("ctrl" in mods) append("ctrl+")
        if ("shift" in mods) append("shift+")
        if ("alt" in mods || "meta" in mods) append("alt+")
        if ("super" in mods) append("super+")
        append(key)
    }
}

/**
 * Parses a terminal input sequence into a canonical key identifier (e.g. `"enter"`, `"shift+tab"`,
 * `"ctrl+c"`, `"alt+enter"`, `"up"`, `"escape"`).
 */
public fun parseKey(data: String): String? {
    val len = data.length
    if (len == 0) return null
    if (len == 1) {
        val code = data[0].code
        return if (code < 128) SINGLE_ASCII_KEYS[code] else null
    }
    if (data[0] != '\u001B') return null
    if (len == 2) {
        val c1 = data[1]
        return when (c1) {
            '\r', '\n' -> "alt+enter"
            '\u007F', '\b' -> "alt+backspace"
            else -> {
                val c = c1.code
                when {
                    c in 1..26 -> "ctrl+alt+${('a'.code + c - 1).toChar()}"
                    c in 0x20..0x7E -> "alt+${c1.lowercaseChar()}"
                    else -> null
                }
            }
        }
    }
    if (len == 3) {
        val c1 = data[1]
        if (c1 == '[') {
            return when (data[2]) {
                'Z' -> "shift+tab"
                'A' -> "up"
                'B' -> "down"
                'C' -> "right"
                'D' -> "left"
                'H' -> "home"
                'F' -> "end"
                else -> null
            }
        }
        if (c1 == 'O') {
            return when (data[2]) {
                'A' -> "up"
                'B' -> "down"
                'C' -> "right"
                'D' -> "left"
                'H' -> "home"
                'F' -> "end"
                'P' -> "f1"
                'Q' -> "f2"
                'R' -> "f3"
                'S' -> "f4"
                else -> null
            }
        }
        return null
    }
    if (len >= 4 && data[1] == '\u001B' && (data[2] == '[' || data[2] == 'O')) {
        // Double-ESC Alt-prefixed CSI/SS3 sequences (e.g. `\x1b\x1b[A`, `\x1b\x1bOA`, `\x1b\x1b[5~`)
        val inner = parseKey(data.substring(1)) ?: return null
        return if ("alt+" in inner) inner else normalizeKeyId("alt+$inner")
    }
    if (data[1] != '[' || isBracketedPaste(data)) return null

    when (data[len - 1]) {
        'u' -> {
            // 1. Kitty CSI-u: ESC [ code[:shifted][:base][;mod[:event]] u
            var resolved: String? = null
            parseKittyCsiU(data) { code, _, base, mod, _ ->
                val modBits = (mod - 1).coerceAtLeast(0)
                val keyName = kittyCodeToKeyName(code) ?: if (base >= 0) kittyCodeToKeyName(base) else null
                if (keyName != null) resolved = formatModifiedKey(keyName, modBits)
            }
            return resolved
        }
        '~' -> {
            // 2. xterm modifyOtherKeys: ESC [ 27 ; mod ; code ~
            if (data.startsWith("\u001B[27;")) {
                var resolved: String? = null
                parseModifyOtherKeys(data) { mod, code ->
                    val modBits = (mod - 1).coerceAtLeast(0)
                    val keyName = kittyCodeToKeyName(code)
                    if (keyName != null) resolved = formatModifiedKey(keyName, modBits)
                }
                if (resolved != null) return resolved
            }
            // 4. Tilde special & function keys: ESC [ num [;mod] ~
            var resolved: String? = null
            parseCsiTilde(data) { num, mod, _ ->
                val modBits = (mod - 1).coerceAtLeast(0)
                val keyName = when (num) {
                    1, 7 -> "home"
                    2 -> "insert"
                    3 -> "delete"
                    4, 8 -> "end"
                    5 -> "pageup"
                    6 -> "pagedown"
                    11 -> "f1"
                    12 -> "f2"
                    13 -> "f3"
                    14 -> "f4"
                    15 -> "f5"
                    17 -> "f6"
                    18 -> "f7"
                    19 -> "f8"
                    20 -> "f9"
                    21 -> "f10"
                    23 -> "f11"
                    24 -> "f12"
                    else -> null
                }
                if (keyName != null) resolved = formatModifiedKey(keyName, modBits)
            }
            return resolved
        }
        'A', 'B', 'C', 'D', 'H', 'F', 'P', 'Q', 'R', 'S', 'Z' -> {
            // 3. Modified arrow/home/end/F1-F4/Shift+Tab: ESC [ 1 ; mod A/B/C/D/H/F/P/Q/R/S/Z
            var resolved: String? = null
            parseCsiModifiedFunc(data) { mod, _, finalChar ->
                val modBits = (mod - 1).coerceAtLeast(0)
                val keyName = when (finalChar) {
                    'A' -> "up"
                    'B' -> "down"
                    'C' -> "right"
                    'D' -> "left"
                    'H' -> "home"
                    'F' -> "end"
                    'P' -> "f1"
                    'Q' -> "f2"
                    'R' -> "f3"
                    'S' -> "f4"
                    'Z' -> "tab"
                    else -> null
                }
                if (keyName != null) {
                    val effectiveBits = if (finalChar == 'Z') (modBits or 1) else modBits
                    resolved = formatModifiedKey(keyName, effectiveBits)
                }
            }
            return resolved
        }
    }
    return null
}

private fun kittyCodeToKeyName(code: Int): String? = when (code) {
    9 -> "tab"
    13, 57414 -> "enter"
    27 -> "escape"
    32 -> "space"
    127, 8 -> "backspace"
    else -> if (code in 0x21..0x7E) code.toChar().lowercaseChar().toString() else null
}

private fun formatModifiedKey(keyName: String, modBits: Int): String {
    if (modBits == 0) return keyName
    val shift = (modBits and 1) != 0
    val alt = (modBits and 2) != 0
    val ctrl = (modBits and 4) != 0
    val superKey = (modBits and 8) != 0
    return buildString {
        if (ctrl) append("ctrl+")
        if (shift) append("shift+")
        if (alt) append("alt+")
        if (superKey) append("super+")
        append(keyName)
    }
}

/**
 * Decodes a printable character or text sequence (excluding control / escape / non-printable keys).
 */
public fun decodePrintableKey(data: String): String? {
    val len = data.length
    if (len == 0) return null
    if (len == 1) {
        val code = data[0].code
        return if (code < 0x20 || code == 0x7F) null else data
    }
    if (data[0] == '\u001B') {
        if (len < 4 || data[1] != '[' || isBracketedPaste(data)) return null
        when (data[len - 1]) {
            'u' -> {
                var out: String? = null
                parseKittyCsiU(data) { code, shifted, _, mod, eventType ->
                    if (eventType == 3) return@parseKittyCsiU
                    val modBits = (mod - 1).coerceAtLeast(0)
                    if ((modBits and (2 or 4 or 8)) != 0) return@parseKittyCsiU
                    if (code in 57344..63743) return@parseKittyCsiU
                    val outCode = if ((modBits and 1) != 0 && shifted >= 0) shifted else code
                    if (outCode < 0x20 || outCode == 0x7F || outCode in 0x80..0x9F || outCode in 0xD800..0xDFFF || outCode > 0x10FFFF) return@parseKittyCsiU
                    out = codePointToString(outCode)
                }
                return out
            }
            '~' -> if (data.startsWith("\u001B[27;")) {
                var out: String? = null
                parseModifyOtherKeys(data) { mod, code ->
                    val modBits = (mod - 1).coerceAtLeast(0)
                    if ((modBits and (2 or 4 or 8)) != 0) return@parseModifyOtherKeys
                    if (code < 0x20 || code == 0x7F || code in 0x80..0x9F || code in 0xD800..0xDFFF || code > 0x10FFFF) return@parseModifyOtherKeys
                    out = codePointToString(code)
                }
                return out
            }
        }
        return null
    }
    for (i in 0 until len) {
        val code = data[i].code
        if (code < 0x20 || code == 0x7F) return null
    }
    return data
}

private fun codePointToString(cp: Int): String {
    if (cp <= 0xFFFF) return cp.toChar().toString()
    val adjusted = cp - 0x10000
    val hi = (0xD800 + (adjusted ushr 10)).toChar()
    val lo = (0xDC00 + (adjusted and 0x3FF)).toChar()
    return "$hi$lo"
}
