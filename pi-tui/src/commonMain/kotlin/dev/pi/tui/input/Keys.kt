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

public fun isBracketedPaste(data: String): Boolean =
    data.startsWith(BRACKETED_PASTE_START) && data.endsWith(BRACKETED_PASTE_END)

public fun extractBracketedPaste(data: String): String? =
    if (isBracketedPaste(data)) {
        data.substring(BRACKETED_PASTE_START.length, data.length - BRACKETED_PASTE_END.length)
    } else {
        null
    }

public fun isKeyRelease(data: String): Boolean {
    if (isBracketedPaste(data)) return false
    KITTY_CSI_U_REGEX.matchEntire(data)?.let { return it.groupValues[5] == "3" }
    CSI_MODIFIED_FUNC_REGEX.matchEntire(data)?.let { return it.groupValues[2] == "3" }
    CSI_TILDE_REGEX.matchEntire(data)?.let { return it.groupValues[3] == "3" }
    return false
}

public fun matchesKey(data: String, keyId: String): Boolean {
    val parsed = parseKey(data) ?: return false
    return normalizeKeyId(parsed) == normalizeKeyId(keyId)
}

public fun normalizeKeyId(keyId: String): String {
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
    if (data.isEmpty() || isBracketedPaste(data)) return null

    // 1. Kitty CSI-u: ESC [ code[:shifted][:base][;mod[:event]] u
    KITTY_CSI_U_REGEX.matchEntire(data)?.let { m ->
        val code = m.groupValues[1].toIntOrNull() ?: return null
        val modBits = (m.groupValues[4].toIntOrNull() ?: 1) - 1
        val keyName = kittyCodeToKeyName(code) ?: return null
        return formatModifiedKey(keyName, modBits)
    }

    // 2. xterm modifyOtherKeys: ESC [ 27 ; mod ; code ~
    MODIFY_OTHER_KEYS_REGEX.matchEntire(data)?.let { m ->
        val modBits = (m.groupValues[1].toIntOrNull() ?: 1) - 1
        val code = m.groupValues[2].toIntOrNull() ?: return null
        val keyName = kittyCodeToKeyName(code) ?: return null
        return formatModifiedKey(keyName, modBits)
    }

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

    // 5. Common legacy sequences
    return when (data) {
        "\u001B" -> "escape"
        "\r" -> "enter"
        "\n" -> "enter"
        "\t" -> "tab"
        "\u001B[Z" -> "shift+tab"
        "\u007F" -> "backspace"
        "\b" -> "backspace"
        " " -> "space"
        "\u001B\r", "\u001B\n" -> "alt+enter"
        "\u001B\u007F", "\u001B\b" -> "alt+backspace"
        "\u001B[A", "\u001BOA" -> "up"
        "\u001B[B", "\u001BOB" -> "down"
        "\u001B[C", "\u001BOC" -> "right"
        "\u001B[D", "\u001BOD" -> "left"
        "\u001B[H", "\u001BOH" -> "home"
        "\u001B[F", "\u001BOF" -> "end"
        else -> parseSingleOrAltCtrlKey(data)
    }
}

private fun parseSingleOrAltCtrlKey(data: String): String? {
    if (data.length == 1) {
        val c = data[0].code
        if (c in 1..26) {
            val ch = ('a'.code + c - 1).toChar()
            return "ctrl+$ch"
        }
        if (c in 0x20..0x7E) {
            return data[0].lowercaseChar().toString()
        }
    }
    if (data.length == 2 && data[0] == '\u001B') {
        val c = data[1].code
        if (c in 1..26) {
            val ch = ('a'.code + c - 1).toChar()
            return "ctrl+alt+$ch"
        }
        if (c in 0x20..0x7E) {
            return "alt+${data[1].lowercaseChar()}"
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
    if (data.isEmpty() || isBracketedPaste(data)) return null
    KITTY_CSI_U_REGEX.matchEntire(data)?.let { m ->
        val code = m.groupValues[1].toIntOrNull() ?: return null
        val shifted = m.groupValues[2].toIntOrNull()
        val modBits = (m.groupValues[4].toIntOrNull() ?: 1) - 1
        // Reject ctrl/alt/super
        if ((modBits and (2 or 4 or 8)) != 0) return null
        if (code in 57344..63743) return null // Kitty PUA functional keys
        val outCode = if ((modBits and 1) != 0 && shifted != null) shifted else code
        if (outCode < 0x20 || outCode == 0x7F) return null
        return codePointToString(outCode)
    }
    MODIFY_OTHER_KEYS_REGEX.matchEntire(data)?.let { m ->
        val modBits = (m.groupValues[1].toIntOrNull() ?: 1) - 1
        val code = m.groupValues[2].toIntOrNull() ?: return null
        if ((modBits and (2 or 4 or 8)) != 0) return null
        if (code < 0x20 || code == 0x7F) return null
        return codePointToString(code)
    }
    if (data.startsWith("\u001B")) return null
    // Reject single ASCII control characters
    if (data.length == 1 && (data[0].code < 0x20 || data[0].code == 0x7F)) return null
    if (data.any { it.code < 0x20 || it.code == 0x7F }) return null
    return data
}

private fun codePointToString(cp: Int): String {
    if (cp <= 0xFFFF) return cp.toChar().toString()
    val adjusted = cp - 0x10000
    val hi = (0xD800 + (adjusted ushr 10)).toChar()
    val lo = (0xDC00 + (adjusted and 0x3FF)).toChar()
    return "$hi$lo"
}
