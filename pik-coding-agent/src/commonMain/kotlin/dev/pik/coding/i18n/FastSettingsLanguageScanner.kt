package dev.pik.coding.i18n

import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.resolveAgentDir

private const val MAX_FAST_SCAN_SETTINGS_BYTES: Long = 256L * 1024L

internal sealed interface JsonLanguageScanResult {
    data class Found(val rawValue: String?) : JsonLanguageScanResult
    data object NotFound : JsonLanguageScanResult
    data object Malformed : JsonLanguageScanResult
}

/**
 * Zero-dependency single-pass top-level JSON scanner that extracts the `"language"` field
 * from `settings.json` without loading `kotlinx.serialization` or decoding unrelated settings.
 *
 * Strictly skips nested objects/arrays (even containing `"language"` keys or escaped braces in strings),
 * takes the last top-level `"language"` key if duplicated, and returns [JsonLanguageScanResult.Malformed]
 * on any syntax anomaly or non-string `"language"` value so callers can fall back to `SettingsManager.load`.
 */
internal fun scanTopLevelJsonLanguage(raw: String): JsonLanguageScanResult {
    val len = raw.length
    var i = if (len > 0 && raw[0] == '\uFEFF') 1 else 0

    fun skipWs() {
        while (i < len) {
            when (raw[i]) {
                ' ', '\t', '\r', '\n' -> i++
                else -> return
            }
        }
    }

    fun decodeHex4(): Int {
        if (i + 4 > len) return -1
        var acc = 0
        repeat(4) {
            val c = raw[i++]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return -1
            }
            acc = (acc shl 4) or digit
        }
        return acc
    }

    fun parseString(decode: Boolean): String? {
        if (i >= len || raw[i] != '"') return null
        i++ // opening quote
        val start = i
        var sb: StringBuilder? = null
        while (i < len) {
            val c = raw[i++]
            when {
                c == '"' -> {
                    if (!decode) return ""
                    return if (sb == null) raw.substring(start, i - 1) else sb.toString()
                }
                c == '\\' -> {
                    if (i >= len) return null
                    if (decode && sb == null) {
                        sb = StringBuilder(i - start + 16)
                        sb.append(raw, start, i - 1)
                    }
                    val esc = raw[i++]
                    val decoded = when (esc) {
                        '"' -> '"'
                        '\\' -> '\\'
                        '/' -> '/'
                        'b' -> '\b'
                        'f' -> '\u000C'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            val code = decodeHex4()
                            if (code < 0) return null
                            code.toChar()
                        }
                        else -> return null
                    }
                    if (decode) sb!!.append(decoded)
                }
                c.code < 0x20 -> return null // unescaped control char
                else -> if (decode && sb != null) sb.append(c)
            }
        }
        return null // unterminated string
    }

    fun skipLiteral(lit: String): Boolean {
        if (i + lit.length > len) return false
        for (k in lit.indices) {
            if (raw[i + k] != lit[k]) return false
        }
        i += lit.length
        return true
    }

    fun skipNumber(): Boolean {
        val start = i
        if (i < len && raw[i] == '-') i++
        if (i >= len) return false
        when (raw[i]) {
            '0' -> i++
            in '1'..'9' -> {
                i++
                while (i < len && raw[i] in '0'..'9') i++
            }
            else -> return false
        }
        if (i < len && raw[i] == '.') {
            i++
            if (i >= len || raw[i] !in '0'..'9') return false
            while (i < len && raw[i] in '0'..'9') i++
        }
        if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
            i++
            if (i < len && (raw[i] == '+' || raw[i] == '-')) i++
            if (i >= len || raw[i] !in '0'..'9') return false
            while (i < len && raw[i] in '0'..'9') i++
        }
        return i > start
    }

    fun skipComposite(): Boolean {
        // Iterative stack of expected closing delimiters ('}' or ']') for nested values
        val stack = ArrayList<Char>(8)
        // Track state for each container: 0=start, 1=expectKeyOrEnd(obj)/valOrEnd(arr), 2=afterValue
        val expectComma = ArrayList<Boolean>(8)
        fun pushContainer(open: Char) {
            stack.add(if (open == '{') '}' else ']')
            expectComma.add(false)
            i++
        }
        if (i >= len || (raw[i] != '{' && raw[i] != '[')) return false
        pushContainer(raw[i])

        while (stack.isNotEmpty()) {
            skipWs()
            if (i >= len) return false
            val closing = stack.last()
            val needComma = expectComma.last()
            if (raw[i] == closing) {
                i++
                stack.removeAt(stack.lastIndex)
                expectComma.removeAt(expectComma.lastIndex)
                continue
            }
            if (needComma) {
                if (raw[i] != ',') return false
                i++
                skipWs()
                if (i >= len || raw[i] == closing) return false // reject trailing comma
            }
            if (closing == '}') {
                if (parseString(decode = false) == null) return false
                skipWs()
                if (i >= len || raw[i] != ':') return false
                i++
                skipWs()
                if (i >= len) return false
            }
            expectComma[expectComma.lastIndex] = true
            when (raw[i]) {
                '{' -> pushContainer('{')
                '[' -> pushContainer('[')
                '"' -> if (parseString(decode = false) == null) return false
                't' -> if (!skipLiteral("true")) return false
                'f' -> if (!skipLiteral("false")) return false
                'n' -> if (!skipLiteral("null")) return false
                '-', in '0'..'9' -> if (!skipNumber()) return false
                else -> return false
            }
        }
        return true
    }

    fun skipAnyValue(): Boolean {
        if (i >= len) return false
        return when (raw[i]) {
            '"' -> parseString(decode = false) != null
            '{', '[' -> skipComposite()
            't' -> skipLiteral("true")
            'f' -> skipLiteral("false")
            'n' -> skipLiteral("null")
            '-', in '0'..'9' -> skipNumber()
            else -> false
        }
    }

    skipWs()
    if (i >= len) return JsonLanguageScanResult.NotFound
    if (raw[i] != '{') return JsonLanguageScanResult.Malformed
    i++

    var found = false
    var foundValue: String? = null
    var expectComma = false

    while (true) {
        skipWs()
        if (i >= len) return JsonLanguageScanResult.Malformed
        if (raw[i] == '}') {
            i++
            skipWs()
            if (i != len) return JsonLanguageScanResult.Malformed
            return if (found) JsonLanguageScanResult.Found(foundValue) else JsonLanguageScanResult.NotFound
        }
        if (expectComma) {
            if (raw[i] != ',') return JsonLanguageScanResult.Malformed
            i++
            skipWs()
            if (i >= len || raw[i] == '}') return JsonLanguageScanResult.Malformed
        }
        val key = parseString(decode = true) ?: return JsonLanguageScanResult.Malformed
        skipWs()
        if (i >= len || raw[i] != ':') return JsonLanguageScanResult.Malformed
        i++
        skipWs()
        if (i >= len) return JsonLanguageScanResult.Malformed

        if (key == "language") {
            when (raw[i]) {
                '"' -> {
                    val v = parseString(decode = true) ?: return JsonLanguageScanResult.Malformed
                    found = true
                    foundValue = v
                }
                'n' -> {
                    if (!skipLiteral("null")) return JsonLanguageScanResult.Malformed
                    found = true
                    foundValue = null
                }
                else -> return JsonLanguageScanResult.Malformed
            }
        } else {
            if (!skipAnyValue()) return JsonLanguageScanResult.Malformed
        }
        expectComma = true
    }
}

/**
 * Resolves the early CLI language setting with strict priority:
 * `--lang > <resolvedAgentDir>/settings.json > PIK_LANG > LC_ALL/LC_MESSAGES/LANG > OS Locale > EN`.
 *
 * - Explicit [explicitLang] skips disk I/O and `kotlinx.serialization` completely.
 * - Otherwise reads `<resolvedAgentDir>/settings.json` directly with [scanTopLevelJsonLanguage],
 *   falling back to [fallbackLoader] only on malformed/ambiguous JSON syntax or oversized files.
 */
internal fun resolveEarlyLanguageSetting(
    explicitLang: String?,
    agentDir: String?,
    fs: FileSystem,
    fallbackLoader: () -> String?,
): String? {
    if (!explicitLang.isNullOrBlank()) return explicitLang
    val settingsPath = fs.resolve(resolveAgentDir(agentDir, fs), "settings.json")
    if (!fs.exists(settingsPath) || !fs.isFile(settingsPath)) return null
    val size = runCatching { fs.fileSize(settingsPath) }.getOrDefault(-1L)
    if (size < 0L || size > MAX_FAST_SCAN_SETTINGS_BYTES) {
        return runCatching { fallbackLoader() }.getOrNull()
    }
    val raw = runCatching { fs.readText(settingsPath) }.getOrNull() ?: return null
    return when (val scan = scanTopLevelJsonLanguage(raw)) {
        is JsonLanguageScanResult.Found -> scan.rawValue
        JsonLanguageScanResult.NotFound -> null
        JsonLanguageScanResult.Malformed -> runCatching { fallbackLoader() }.getOrNull()
    }
}
