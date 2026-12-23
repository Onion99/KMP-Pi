package dev.pi.tui.input

/**
 * Helper builders for canonical key identifiers (mirrors TS `@earendil-works/pi-tui` `keys.ts`).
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

private val KITTY_CSI_U_REGEX = Regex("^\u001B\\[(\\d+)(?::(\\d*))?(?::(\\d*))?(?:;(\\d+)(?::(\\d+))?)?u$")
private val MODIFY_OTHER_KEYS_REGEX = Regex("^\u001B\\[27;(\\d+);(\\d+)~$")
private val CSI_MODIFIED_FUNC_REGEX = Regex("^\u001B\\[1;(\\d+)(?::(\\d+))?([ABCDHF])$")
private val CSI_TILDE_REGEX = Regex("^\u001B\\[(\\d+)(?:;(\\d+)(?::(\\d+))?)?~$")
private val SGR_MOUSE_REGEX = Regex("^\u001B\\[<(\\d+);(\\d+);(\\d+)([Mm])$")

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
 * Parses SGR (`\x1b[<btn;col;rowM`/`m`) and X10 (`\x1b[M<cb><cx><cy>`) terminal mouse reports.
 */
public fun parseMouseEvent(data: String): MouseEvent? {
    val len = data.length
    if (len < 6 || data[0] != '\u001B' || data[1] != '[') return null
    if (data[2] == '<') {
        val m = SGR_MOUSE_REGEX.matchEntire(data) ?: return null
        val cb = m.groupValues[1].toIntOrNull() ?: return null
        val col = m.groupValues[2].toIntOrNull() ?: return null
        val row = m.groupValues[3].toIntOrNull() ?: return null
        val isRelease = m.groupValues[4] == "m"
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
    if (len < 4 || data[0] != '\u001B' || data[1] != '[') return false
    if (isBracketedPaste(data)) return false
    return when (data[len - 1]) {
        'u' -> KITTY_CSI_U_REGEX.matchEntire(data)?.groupValues?.get(5) == "3"
        '~' -> CSI_TILDE_REGEX.matchEntire(data)?.groupValues?.get(3) == "3"
        'A', 'B', 'C', 'D', 'H', 'F' -> CSI_MODIFIED_FUNC_REGEX.matchEntire(data)?.groupValues?.get(2) == "3"
        else -> false
    }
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
            KITTY_CSI_U_REGEX.matchEntire(data)?.let { m ->
                val code = m.groupValues[1].toIntOrNull() ?: return null
                val modBits = (m.groupValues[4].toIntOrNull() ?: 1) - 1
                val keyName = kittyCodeToKeyName(code) ?: return null
                return formatModifiedKey(keyName, modBits)
            }
        }
        '~' -> {
            // 2. xterm modifyOtherKeys: ESC [ 27 ; mod ; code ~
            if (data.startsWith("\u001B[27;")) {
                MODIFY_OTHER_KEYS_REGEX.matchEntire(data)?.let { m ->
                    val modBits = (m.groupValues[1].toIntOrNull() ?: 1) - 1
                    val code = m.groupValues[2].toIntOrNull() ?: return null
                    val keyName = kittyCodeToKeyName(code) ?: return null
                    return formatModifiedKey(keyName, modBits)
                }
            }
            // 4. Tilde special keys: ESC [ num [;mod] ~
            CSI_TILDE_REGEX.matchEntire(data)?.let { m ->
                val num = m.groupValues[1].toIntOrNull() ?: return null
                val modBits = (m.groupValues[2].toIntOrNull() ?: 1) - 1
                val keyName = when (num) {
                    1, 7 -> "home"
                    2 -> "insert"
                    3 -> "delete"
                    4, 8 -> "end"
                    5 -> "pageup"
                    6 -> "pagedown"
                    else -> return null
                }
                return formatModifiedKey(keyName, modBits)
            }
        }
        'A', 'B', 'C', 'D', 'H', 'F' -> {
            // 3. Modified arrow/home/end: ESC [ 1 ; mod A/B/C/D/H/F
            CSI_MODIFIED_FUNC_REGEX.matchEntire(data)?.let { m ->
                val modBits = (m.groupValues[1].toIntOrNull() ?: 1) - 1
                val keyName = when (m.groupValues[3]) {
                    "A" -> "up"
                    "B" -> "down"
                    "C" -> "right"
                    "D" -> "left"
                    "H" -> "home"
                    "F" -> "end"
                    else -> return null
                }
                return formatModifiedKey(keyName, modBits)
            }
        }
    }
    return null
}

private fun kittyCodeToKeyName(code: Int): String? = when (code) {
    9 -> "tab"
    13 -> "enter"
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
            'u' -> KITTY_CSI_U_REGEX.matchEntire(data)?.let { m ->
                val eventType = m.groupValues[5].toIntOrNull() ?: 1
                if (eventType == 3) return null // Kitty key-release event is not printable input
                val code = m.groupValues[1].toIntOrNull() ?: return null
                val shifted = m.groupValues[2].toIntOrNull()
                val modBits = (m.groupValues[4].toIntOrNull() ?: 1) - 1
                // Reject ctrl/alt/super
                if ((modBits and (2 or 4 or 8)) != 0) return null
                if (code in 57344..63743) return null // Kitty PUA functional keys
                val outCode = if ((modBits and 1) != 0 && shifted != null) shifted else code
                if (outCode < 0x20 || outCode == 0x7F || outCode in 0x80..0x9F || outCode > 0x10FFFF) return null
                return codePointToString(outCode)
            }
            '~' -> if (data.startsWith("\u001B[27;")) {
                MODIFY_OTHER_KEYS_REGEX.matchEntire(data)?.let { m ->
                    val modBits = (m.groupValues[1].toIntOrNull() ?: 1) - 1
                    val code = m.groupValues[2].toIntOrNull() ?: return null
                    if ((modBits and (2 or 4 or 8)) != 0) return null
                    if (code < 0x20 || code == 0x7F) return null
                    return codePointToString(code)
                }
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
