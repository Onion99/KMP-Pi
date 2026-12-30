package dev.pik.tui.util

public data class SyntaxTheme(
    val keyword: (String) -> String = { AnsiColors.fg256(176) + it + AnsiColors.FG_RESET },
    val type: (String) -> String = { AnsiColors.fg256(81) + it + AnsiColors.FG_RESET },
    val string: (String) -> String = { AnsiColors.fg256(114) + it + AnsiColors.FG_RESET },
    val number: (String) -> String = { AnsiColors.fg256(215) + it + AnsiColors.FG_RESET },
    val comment: (String) -> String = { AnsiColors.fg256(243) + it + AnsiColors.FG_RESET },
    val function: (String) -> String = { AnsiColors.fg256(111) + it + AnsiColors.FG_RESET },
    val property: (String) -> String = { AnsiColors.fg256(117) + it + AnsiColors.FG_RESET },
    val annotation: (String) -> String = { AnsiColors.fg256(221) + it + AnsiColors.FG_RESET },
    val diffAdd: (String) -> String = { AnsiColors.fg256(114) + it + AnsiColors.FG_RESET },
    val diffRemove: (String) -> String = { AnsiColors.fg256(203) + it + AnsiColors.FG_RESET },
    val diffHeader: (String) -> String = { AnsiColors.fg256(75) + it + AnsiColors.FG_RESET },
    val default: (String) -> String = { AnsiColors.fg256(252) + it + AnsiColors.FG_RESET },
)

/**
 * Pure-KMP single-pass ANSI syntax highlighter supporting Kotlin, Java, TypeScript/JavaScript,
 * Python, Rust, Go, C/C++, JSON, YAML, TOML, Bash/Shell, PowerShell, SQL, HTML/XML/CSS, and Diff.
 */
public object SyntaxHighlight {
    private enum class LangFamily {
        KOTLIN,
        JAVA,
        JS_TS,
        PYTHON,
        RUST,
        GO,
        C_CPP,
        JSON,
        YAML_TOML,
        SHELL,
        POWERSHELL,
        SQL,
        MARKUP,
        CSS,
        DIFF,
    }

    public fun normalizeLanguage(raw: String?): String? {
        val clean = raw?.trim()?.lowercase()?.substringBefore(' ')?.takeIf { it.isNotEmpty() } ?: return null
        return when (clean) {
            "kt", "kts", "kotlin" -> "kotlin"
            "java" -> "java"
            "ts", "tsx", "typescript", "js", "jsx", "mjs", "cjs", "javascript" -> "typescript"
            "py", "python", "py3" -> "python"
            "rs", "rust" -> "rust"
            "go", "golang" -> "go"
            "c", "h", "cpp", "cxx", "cc", "hpp", "c++" -> "cpp"
            "json", "jsonl", "jsonc" -> "json"
            "yaml", "yml" -> "yaml"
            "toml", "ini", "properties" -> "toml"
            "sh", "bash", "zsh", "shell", "fish" -> "bash"
            "ps1", "psm1", "pwsh", "powershell" -> "powershell"
            "sql", "sqlite", "postgres", "postgresql", "mysql" -> "sql"
            "html", "htm", "xml", "svg", "xhtml" -> "html"
            "css", "scss", "less" -> "css"
            "diff", "patch" -> "diff"
            else -> null
        }
    }

    public fun detectLanguageFromPath(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val fileName = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
        if (fileName == "dockerfile") return "bash"
        if (fileName == "makefile") return "bash"
        val ext = fileName.substringAfterLast('.', "")
        if (ext.isEmpty() || ext == fileName) return null
        return normalizeLanguage(ext)
    }

    private const val MAX_HIGHLIGHT_LINE_LENGTH: Int = 4096

    public fun isSupported(language: String?): Boolean = resolveFamily(language) != null

    private class StyleAffix(val prefix: String, val suffix: String, val fallback: ((String) -> String)? = null) {
        fun appendSlice(sb: StringBuilder, line: String, start: Int, end: Int) {
            val fb = fallback
            if (fb != null) {
                sb.append(fb(line.substring(start, end)))
            } else {
                sb.append(prefix)
                sb.append(line, start, end)
                sb.append(suffix)
            }
        }
    }

    private class CompiledSyntaxTheme(
        val theme: SyntaxTheme,
        val keyword: StyleAffix,
        val type: StyleAffix,
        val string: StyleAffix,
        val number: StyleAffix,
        val comment: StyleAffix,
        val function: StyleAffix,
        val property: StyleAffix,
        val annotation: StyleAffix,
    )

    private const val PROBE_SENTINEL: String = "\u0001Pi_PrObE_9\u0002"

    private fun probeAffix(fn: (String) -> String): StyleAffix {
        val sample = fn(PROBE_SENTINEL)
        val idx = sample.indexOf(PROBE_SENTINEL)
        if (idx >= 0 && sample.indexOf(PROBE_SENTINEL, idx + PROBE_SENTINEL.length) < 0) {
            return StyleAffix(
                prefix = sample.substring(0, idx),
                suffix = sample.substring(idx + PROBE_SENTINEL.length),
            )
        }
        return StyleAffix("", "", fallback = fn)
    }

    private fun compileTheme(theme: SyntaxTheme): CompiledSyntaxTheme = CompiledSyntaxTheme(
        theme = theme,
        keyword = probeAffix(theme.keyword),
        type = probeAffix(theme.type),
        string = probeAffix(theme.string),
        number = probeAffix(theme.number),
        comment = probeAffix(theme.comment),
        function = probeAffix(theme.function),
        property = probeAffix(theme.property),
        annotation = probeAffix(theme.annotation),
    )

    private val DEFAULT_THEME: SyntaxTheme = SyntaxTheme()
    private val DEFAULT_COMPILED_THEME: CompiledSyntaxTheme = compileTheme(DEFAULT_THEME)
    @kotlin.concurrent.Volatile
    private var lastCompiledTheme: CompiledSyntaxTheme = DEFAULT_COMPILED_THEME

    private fun compiledFor(theme: SyntaxTheme): CompiledSyntaxTheme {
        if (theme === DEFAULT_THEME) return DEFAULT_COMPILED_THEME
        val cached = lastCompiledTheme
        if (cached.theme === theme) return cached
        return compileTheme(theme).also { lastCompiledTheme = it }
    }

    /**
     * Zero-allocation slice keyword lookup table (open-addressed string table keyed by char-range hash)
     * with O(1) length-range fast reject for long identifiers.
     */
    private class KeywordTable(words: Set<String>, private val ignoreCase: Boolean = false) {
        private val slots: Array<String?>
        private val mask: Int
        private val minLen: Int
        private val maxLen: Int

        init {
            var cap = 16
            while (cap < words.size * 3) cap = cap shl 1
            slots = arrayOfNulls(cap)
            mask = cap - 1
            var lo = Int.MAX_VALUE
            var hi = 0
            for (w in words) {
                val norm = if (ignoreCase) w.lowercase() else w
                if (norm.length < lo) lo = norm.length
                if (norm.length > hi) hi = norm.length
                var idx = hashExact(norm, 0, norm.length) and mask
                while (slots[idx] != null) idx = (idx + 1) and mask
                slots[idx] = norm
            }
            minLen = lo
            maxLen = hi
        }

        fun containsSlice(src: String, start: Int, end: Int): Boolean {
            val len = end - start
            if (len < minLen || len > maxLen) return false
            if (!ignoreCase) {
                var idx = hashExact(src, start, end) and mask
                while (true) {
                    val cand = slots[idx] ?: return false
                    if (cand.length == len && equalsExact(src, start, cand, len)) return true
                    idx = (idx + 1) and mask
                }
            } else {
                var idx = hashLower(src, start, end) and mask
                while (true) {
                    val cand = slots[idx] ?: return false
                    if (cand.length == len && equalsLower(src, start, cand, len)) return true
                    idx = (idx + 1) and mask
                }
            }
        }

        private fun hashExact(src: String, start: Int, end: Int): Int {
            var h = 0
            var i = start
            while (i < end) {
                h = 31 * h + src[i].code
                i++
            }
            return h xor (h ushr 16)
        }

        private fun hashLower(src: String, start: Int, end: Int): Int {
            var h = 0
            var i = start
            while (i < end) {
                val c = src[i].code
                val lc = if (c in 65..90) c + 32 else c
                h = 31 * h + lc
                i++
            }
            return h xor (h ushr 16)
        }

        private fun equalsExact(src: String, start: Int, cand: String, len: Int): Boolean {
            var k = 0
            while (k < len) {
                if (src[start + k] != cand[k]) return false
                k++
            }
            return true
        }

        private fun equalsLower(src: String, start: Int, cand: String, len: Int): Boolean {
            var k = 0
            while (k < len) {
                val c = src[start + k].code
                val lc = if (c in 65..90) c + 32 else c
                if (lc != cand[k].code) return false
                k++
            }
            return true
        }
    }

    // ASCII 128-entry bitmask table avoiding Unicode Character.getType() lookups on code tokens
    private const val CF_UPPER: Int = 1
    private const val CF_LOWER: Int = 2
    private const val CF_LETTER: Int = CF_UPPER or CF_LOWER
    private const val CF_DIGIT: Int = 4
    private const val CF_WORD: Int = CF_LETTER or CF_DIGIT or 8 // includes '_'
    private const val CF_HEX: Int = 16
    private val ASCII_FLAGS: ByteArray = ByteArray(128).also { t ->
        for (c in 'A'.code..'Z'.code) t[c] = (CF_UPPER or if (c <= 'F'.code) CF_HEX else 0).toByte()
        for (c in 'a'.code..'z'.code) t[c] = (CF_LOWER or if (c <= 'f'.code) CF_HEX else 0).toByte()
        for (c in '0'.code..'9'.code) t[c] = (CF_DIGIT or CF_HEX).toByte()
        t['_'.code] = 8.toByte()
    }

    private fun isAsciiOrUnicodeLetter(c: Char): Boolean {
        val code = c.code
        return if (code < 128) (ASCII_FLAGS[code].toInt() and CF_LETTER) != 0 else c.isLetter()
    }

    private fun isAsciiOrUnicodeWord(c: Char): Boolean {
        val code = c.code
        return if (code < 128) (ASCII_FLAGS[code].toInt() and CF_WORD) != 0 else (c.isLetterOrDigit() || c == '_')
    }

    private fun isAsciiOrUnicodeUpper(c: Char): Boolean {
        val code = c.code
        return if (code < 128) (ASCII_FLAGS[code].toInt() and CF_UPPER) != 0 else c.isUpperCase()
    }

    private fun isAsciiOrUnicodeLower(c: Char): Boolean {
        val code = c.code
        return if (code < 128) (ASCII_FLAGS[code].toInt() and CF_LOWER) != 0 else c.isLowerCase()
    }

    public fun highlightCode(
        code: String,
        language: String?,
        theme: SyntaxTheme = DEFAULT_THEME,
    ): List<String> {
        val family = resolveFamily(language)
        val compiled = compiledFor(theme)
        val len = code.length
        val out = ArrayList<String>(32)
        val reusableSb = StringBuilder(256)
        var pos = 0
        while (true) {
            val nl = code.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val trimEnd = if (rawEnd > pos && code[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            val lineLen = trimEnd - pos
            if (lineLen == 0) {
                out.add("")
            } else if (family != null && lineLen <= MAX_HIGHLIGHT_LINE_LENGTH && isCodeTokenFamily(family)) {
                reusableSb.setLength(0)
                highlightCodeTokensSlice(reusableSb, code, pos, trimEnd, family, compiled)
                out.add(reusableSb.toString())
            } else {
                val line = code.substring(pos, trimEnd)
                out.add(highlightLineWithFamily(line, family, theme, compiled, reusableSb))
            }
            if (nl < 0) break
            pos = nl + 1
        }
        return out
    }

    private fun isCodeTokenFamily(family: LangFamily): Boolean =
        family != LangFamily.DIFF &&
            family != LangFamily.JSON &&
            family != LangFamily.YAML_TOML &&
            family != LangFamily.MARKUP

    public fun highlightLine(
        line: String,
        language: String?,
        theme: SyntaxTheme = DEFAULT_THEME,
    ): String {
        if (line.isEmpty()) return ""
        val family = resolveFamily(language)
        return highlightLineWithFamily(line, family, theme, compiledFor(theme), null)
    }

    /**
     * Highlights [line] when [language] is supported, or returns `null` when unsupported,
     * resolving the language family in a single lookup.
     */
    public fun highlightLineIfSupported(
        line: String,
        language: String?,
        theme: SyntaxTheme = DEFAULT_THEME,
    ): String? {
        val family = resolveFamily(language) ?: return null
        if (line.isEmpty()) return ""
        return highlightLineWithFamily(line, family, theme, compiledFor(theme), null)
    }

    private fun highlightLineWithFamily(
        line: String,
        family: LangFamily?,
        theme: SyntaxTheme,
        compiled: CompiledSyntaxTheme,
        reusableSb: StringBuilder?,
    ): String {
        if (line.isEmpty()) return ""
        if (family == null || line.length > MAX_HIGHLIGHT_LINE_LENGTH) return theme.default(line)
        return when (family) {
            LangFamily.DIFF -> highlightDiffLine(line, theme)
            LangFamily.JSON -> highlightJsonLine(line, compiled)
            LangFamily.YAML_TOML -> highlightYamlTomlLine(line, theme, compiled)
            LangFamily.MARKUP -> highlightMarkupLine(line, compiled)
            else -> {
                val sb = if (reusableSb != null) {
                    reusableSb.setLength(0)
                    reusableSb
                } else {
                    StringBuilder(line.length * 2 + 64)
                }
                highlightCodeTokensSlice(sb, line, 0, line.length, family, compiled)
                sb.toString()
            }
        }
    }

    private fun resolveFamily(language: String?): LangFamily? = when (normalizeLanguage(language)) {
        "kotlin" -> LangFamily.KOTLIN
        "java" -> LangFamily.JAVA
        "typescript" -> LangFamily.JS_TS
        "python" -> LangFamily.PYTHON
        "rust" -> LangFamily.RUST
        "go" -> LangFamily.GO
        "cpp" -> LangFamily.C_CPP
        "json" -> LangFamily.JSON
        "yaml", "toml" -> LangFamily.YAML_TOML
        "bash" -> LangFamily.SHELL
        "powershell" -> LangFamily.POWERSHELL
        "sql" -> LangFamily.SQL
        "html" -> LangFamily.MARKUP
        "css" -> LangFamily.CSS
        "diff" -> LangFamily.DIFF
        else -> null
    }

    private fun highlightDiffLine(line: String, theme: SyntaxTheme): String = when {
        line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@") || line.startsWith("diff ") ->
            theme.diffHeader(line)
        line.startsWith("+") -> theme.diffAdd(line)
        line.startsWith("-") -> theme.diffRemove(line)
        else -> theme.default(line)
    }

    private fun highlightJsonLine(line: String, compiled: CompiledSyntaxTheme): String {
        val sb = StringBuilder(line.length + 48)
        val len = line.length
        var i = 0
        while (i < len) {
            val c = line[i]
            when {
                c == '"' -> {
                    val end = scanQuoted(line, i, '"')
                    var look = end
                    while (look < len && line[look].isWhitespace()) look++
                    if (look < len && line[look] == ':') {
                        compiled.property.appendSlice(sb, line, i, end)
                    } else {
                        compiled.string.appendSlice(sb, line, i, end)
                    }
                    i = end
                }
                c == '-' || c in '0'..'9' -> {
                    val end = scanNumber(line, i)
                    if (end > i && (c != '-' || end > i + 1)) {
                        compiled.number.appendSlice(sb, line, i, end)
                        i = end
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                c.isLetter() -> {
                    val end = scanWord(line, i)
                    val wLen = end - i
                    val isKw = (wLen == 4 && (line.regionMatches(i, "true", 0, 4) || line.regionMatches(i, "null", 0, 4))) ||
                        (wLen == 5 && line.regionMatches(i, "false", 0, 5))
                    if (isKw) {
                        compiled.keyword.appendSlice(sb, line, i, end)
                    } else {
                        sb.append(line, i, end)
                    }
                    i = end
                }
                c == '/' && i + 1 < len && line[i + 1] == '/' -> {
                    compiled.comment.appendSlice(sb, line, i, len)
                    break
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun highlightYamlTomlLine(line: String, theme: SyntaxTheme, compiled: CompiledSyntaxTheme): String {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("#")) return theme.comment(line)
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) return theme.type(line)

        val sb = StringBuilder(line.length + 32)
        val colonIdx = line.indexOf(':')
        val eqIdx = line.indexOf('=')
        val sepIdx = when {
            colonIdx > 0 && (eqIdx < 0 || colonIdx < eqIdx) &&
                (colonIdx + 1 == line.length || line[colonIdx + 1].isWhitespace()) -> colonIdx
            eqIdx > 0 -> eqIdx
            else -> -1
        }
        if (sepIdx > 0) {
            compiled.property.appendSlice(sb, line, 0, sepIdx)
            sb.append(line[sepIdx])
            appendYamlValue(sb, line, sepIdx + 1, line.length, compiled)
            return sb.toString()
        }
        appendYamlValue(sb, line, 0, line.length, compiled)
        return sb.toString()
    }

    private fun appendYamlValue(
        sb: StringBuilder,
        src: String,
        start: Int,
        len: Int,
        compiled: CompiledSyntaxTheme,
    ) {
        var i = start
        while (i < len) {
            val c = src[i]
            when {
                c == '#' && (i == start || src[i - 1].isWhitespace()) -> {
                    compiled.comment.appendSlice(sb, src, i, len)
                    break
                }
                c == '"' || c == '\'' -> {
                    val end = scanQuoted(src, i, c)
                    compiled.string.appendSlice(sb, src, i, end)
                    i = end
                }
                c in '0'..'9' && (i == start || !src[i - 1].isLetterOrDigit()) -> {
                    val end = scanNumber(src, i)
                    compiled.number.appendSlice(sb, src, i, end)
                    i = end
                }
                c.isLetter() -> {
                    val end = scanWord(src, i)
                    val wLen = end - i
                    val isKw = (wLen == 4 && (src.regionMatches(i, "true", 0, 4) || src.regionMatches(i, "null", 0, 4))) ||
                        (wLen == 5 && src.regionMatches(i, "false", 0, 5)) ||
                        (wLen == 3 && src.regionMatches(i, "yes", 0, 3)) ||
                        (wLen == 2 && src.regionMatches(i, "no", 0, 2))
                    if (isKw) {
                        compiled.keyword.appendSlice(sb, src, i, end)
                    } else {
                        sb.append(src, i, end)
                    }
                    i = end
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
    }

    private fun highlightMarkupLine(line: String, compiled: CompiledSyntaxTheme): String {
        val sb = StringBuilder(line.length + 32)
        val len = line.length
        var i = 0
        while (i < len) {
            val c = line[i]
            when {
                line.startsWith("<!--", i) -> {
                    val end = line.indexOf("-->", i + 4).let { if (it < 0) len else it + 3 }
                    compiled.comment.appendSlice(sb, line, i, end)
                    i = end
                }
                c == '<' -> {
                    var j = i + 1
                    if (j < len && (line[j] == '/' || line[j] == '!')) j++
                    val nameStart = j
                    while (j < len && (line[j].isLetterOrDigit() || line[j] == '-' || line[j] == ':' || line[j] == '_')) j++
                    if (j > nameStart) {
                        sb.append(line, i, nameStart)
                        compiled.keyword.appendSlice(sb, line, nameStart, j)
                        i = j
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                c == '"' || c == '\'' -> {
                    val end = scanQuoted(line, i, c)
                    compiled.string.appendSlice(sb, line, i, end)
                    i = end
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun highlightCodeTokensSlice(
        sb: StringBuilder,
        line: String,
        lineStart: Int,
        len: Int,
        family: LangFamily,
        compiled: CompiledSyntaxTheme,
    ) {
        val keywords = keywordTableFor(family)
        val hashComment = family == LangFamily.PYTHON || family == LangFamily.SHELL || family == LangFamily.POWERSHELL
        val slashComment = family != LangFamily.PYTHON && family != LangFamily.SQL && family != LangFamily.SHELL && family != LangFamily.POWERSHELL
        val dashComment = family == LangFamily.SQL
        val allowBacktick = family == LangFamily.JS_TS || family == LangFamily.GO || family == LangFamily.SHELL
        val allowHyphen = family == LangFamily.CSS || family == LangFamily.SHELL || family == LangFamily.POWERSHELL

        var plainStart = lineStart
        var i = lineStart
        while (i < len) {
            val c = line[i]
            val code = c.code
            // Fast path for ASCII identifiers (most common token class in source code)
            if (code < 128 && (ASCII_FLAGS[code].toInt() and (CF_LETTER or 8)) != 0) {
                val end = scanWordSlice(line, i, len, allowHyphen)
                val affix: StyleAffix? = when {
                    keywords.containsSlice(line, i, end) -> compiled.keyword
                    end < len && line[end] == '(' -> compiled.function
                    end - i >= 2 && (ASCII_FLAGS[code].toInt() and CF_UPPER) != 0 && hasLowerInRange(line, i + 1, end) -> compiled.type
                    else -> null
                }
                if (affix != null) {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    affix.appendSlice(sb, line, i, end)
                    plainStart = end
                }
                i = end
                continue
            }
            when {
                slashComment && c == '/' && i + 1 < len && line[i + 1] == '/' -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    compiled.comment.appendSlice(sb, line, i, len)
                    return
                }
                slashComment && c == '/' && i + 1 < len && line[i + 1] == '*' -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    val end = indexOfInSlice(line, "*/", i + 2, len).let { if (it < 0) len else it + 2 }
                    compiled.comment.appendSlice(sb, line, i, end)
                    i = end
                    plainStart = end
                }
                hashComment && c == '#' -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    compiled.comment.appendSlice(sb, line, i, len)
                    return
                }
                dashComment && c == '-' && i + 1 < len && line[i + 1] == '-' -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    compiled.comment.appendSlice(sb, line, i, len)
                    return
                }
                c == '\'' && family == LangFamily.RUST -> {
                    val charEnd = scanRustCharLiteralSlice(line, i, len)
                    if (charEnd > i) {
                        if (plainStart < i) sb.append(line, plainStart, i)
                        compiled.string.appendSlice(sb, line, i, charEnd)
                        i = charEnd
                        plainStart = charEnd
                    } else if (i + 1 < len && (isAsciiOrUnicodeLetter(line[i + 1]) || line[i + 1] == '_')) {
                        if (plainStart < i) sb.append(line, plainStart, i)
                        val end = scanWordSlice(line, i + 1, len, allowHyphen = false)
                        compiled.annotation.appendSlice(sb, line, i, end)
                        i = end
                        plainStart = end
                    } else {
                        i++
                    }
                }
                c == '"' || c == '\'' || (c == '`' && allowBacktick) -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    val end = scanQuotedSlice(line, i, len, c)
                    compiled.string.appendSlice(sb, line, i, end)
                    i = end
                    plainStart = end
                }
                (c == '@' || (c == '#' && family == LangFamily.RUST)) && i + 1 < len && isAsciiOrUnicodeLetter(line[i + 1]) -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    val end = scanWordSlice(line, i + 1, len, allowHyphen = false)
                    compiled.annotation.appendSlice(sb, line, i, end)
                    i = end
                    plainStart = end
                }
                c == '$' && (family == LangFamily.SHELL || family == LangFamily.POWERSHELL) && i + 1 < len &&
                    (isAsciiOrUnicodeLetter(line[i + 1]) || line[i + 1] == '_' || line[i + 1] == '{') -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    val end = if (line[i + 1] == '{') {
                        val close = indexOfCharInSlice(line, '}', i + 2, len)
                        if (close >= 0) close + 1 else len
                    } else {
                        scanWordSlice(line, i + 1, len, allowHyphen = false)
                    }
                    compiled.property.appendSlice(sb, line, i, end)
                    i = end
                    plainStart = end
                }
                c in '0'..'9' && (i == lineStart || !isAsciiOrUnicodeWord(line[i - 1])) -> {
                    if (plainStart < i) sb.append(line, plainStart, i)
                    val end = scanNumberSlice(line, i, len)
                    compiled.number.appendSlice(sb, line, i, end)
                    i = end
                    plainStart = end
                }
                code >= 128 && c.isLetter() -> {
                    val end = scanWordSlice(line, i, len, allowHyphen)
                    val affix: StyleAffix? = when {
                        keywords.containsSlice(line, i, end) -> compiled.keyword
                        end < len && line[end] == '(' -> compiled.function
                        end - i >= 2 && isAsciiOrUnicodeUpper(c) && hasLowerInRange(line, i + 1, end) -> compiled.type
                        else -> null
                    }
                    if (affix != null) {
                        if (plainStart < i) sb.append(line, plainStart, i)
                        affix.appendSlice(sb, line, i, end)
                        plainStart = end
                    }
                    i = end
                }
                else -> i++
            }
        }
        if (plainStart < len) sb.append(line, plainStart, len)
    }

    private fun indexOfCharInSlice(src: String, ch: Char, start: Int, end: Int): Int {
        var i = start
        while (i < end) {
            if (src[i] == ch) return i
            i++
        }
        return -1
    }

    private fun indexOfInSlice(src: String, target: String, start: Int, end: Int): Int {
        val tLen = target.length
        val maxStart = end - tLen
        if (start > maxStart) return -1
        val first = target[0]
        var i = start
        while (i <= maxStart) {
            if (src[i] == first && src.regionMatches(i, target, 0, tLen)) return i
            i++
        }
        return -1
    }

    private fun hasLowerInRange(src: String, start: Int, end: Int): Boolean {
        var k = start
        while (k < end) {
            if (isAsciiOrUnicodeLower(src[k])) return true
            k++
        }
        return false
    }

    private fun scanQuoted(str: String, start: Int, quote: Char): Int =
        scanQuotedSlice(str, start, str.length, quote)

    private fun scanQuotedSlice(str: String, start: Int, len: Int, quote: Char): Int {
        var i = start + 1
        while (i < len) {
            val c = str[i]
            if (c == '\\' && i + 1 < len) {
                i += 2
                continue
            }
            if (c == quote) return i + 1
            i++
        }
        return len
    }

    private fun scanNumber(str: String, start: Int): Int =
        scanNumberSlice(str, start, str.length)

    private fun scanNumberSlice(str: String, start: Int, len: Int): Int {
        var i = start
        if (i < len && str[i] == '-') i++
        if (i + 1 < len && str[i] == '0' && (str[i + 1] == 'x' || str[i + 1] == 'X')) {
            i += 2
            while (i < len) {
                val c = str[i]
                val code = c.code
                if (code < 128 && ((ASCII_FLAGS[code].toInt() and CF_HEX) != 0 || c == '_')) i++ else break
            }
            return i
        }
        while (i < len) {
            val c = str[i]
            if (c in '0'..'9' || c == '_' || c == '.') i++ else break
        }
        if (i < len && (str[i] == 'e' || str[i] == 'E')) {
            i++
            if (i < len && (str[i] == '+' || str[i] == '-')) i++
            while (i < len && str[i] in '0'..'9') i++
        }
        while (i < len) {
            when (str[i]) {
                'u', 'U', 'l', 'L', 'f', 'F', 'd', 'D' -> i++
                else -> return i
            }
        }
        return i
    }

    private fun scanRustCharLiteralSlice(str: String, start: Int, len: Int): Int {
        if (start + 2 >= len) return -1
        if (str[start + 1] == '\\') {
            if (start + 3 >= len) return -1
            val close = indexOfCharInSlice(str, '\'', start + 3, minOf(len, start + 13))
            return if (close in (start + 3)..(start + 12)) close + 1 else -1
        }
        val nextCp = if (str[start + 1].isHighSurrogate() && start + 2 < len && str[start + 2].isLowSurrogate()) {
            start + 3
        } else {
            start + 2
        }
        return if (nextCp < len && str[nextCp] == '\'') nextCp + 1 else -1
    }

    private fun scanWord(str: String, start: Int, allowHyphen: Boolean = false): Int =
        scanWordSlice(str, start, str.length, allowHyphen)

    private fun scanWordSlice(str: String, start: Int, len: Int, allowHyphen: Boolean): Int {
        var i = start
        while (i < len) {
            val c = str[i]
            val code = c.code
            if (code < 128) {
                if ((ASCII_FLAGS[code].toInt() and CF_WORD) != 0) {
                    i++
                    continue
                }
                if (allowHyphen && c == '-' && i + 1 < len && isAsciiOrUnicodeLetter(str[i + 1])) {
                    i++
                    continue
                }
                break
            } else if (c.isLetterOrDigit()) {
                i++
            } else {
                break
            }
        }
        return i
    }

    private fun keywordTableFor(family: LangFamily): KeywordTable = when (family) {
        LangFamily.KOTLIN -> KOTLIN_KW_TABLE
        LangFamily.JAVA -> JAVA_KW_TABLE
        LangFamily.JS_TS -> JS_TS_KW_TABLE
        LangFamily.PYTHON -> PYTHON_KW_TABLE
        LangFamily.RUST -> RUST_KW_TABLE
        LangFamily.GO -> GO_KW_TABLE
        LangFamily.C_CPP -> C_CPP_KW_TABLE
        LangFamily.SHELL -> SHELL_KW_TABLE
        LangFamily.POWERSHELL -> POWERSHELL_KW_TABLE
        LangFamily.SQL -> SQL_KW_TABLE
        LangFamily.CSS -> CSS_KW_TABLE
        else -> EMPTY_KW_TABLE
    }

    private val EMPTY_KW_TABLE by lazy { KeywordTable(emptySet()) }
    private val KOTLIN_KW_TABLE by lazy { KeywordTable(KOTLIN_KEYWORDS) }
    private val JAVA_KW_TABLE by lazy { KeywordTable(JAVA_KEYWORDS) }
    private val JS_TS_KW_TABLE by lazy { KeywordTable(JS_TS_KEYWORDS) }
    private val PYTHON_KW_TABLE by lazy { KeywordTable(PYTHON_KEYWORDS) }
    private val RUST_KW_TABLE by lazy { KeywordTable(RUST_KEYWORDS) }
    private val GO_KW_TABLE by lazy { KeywordTable(GO_KEYWORDS) }
    private val C_CPP_KW_TABLE by lazy { KeywordTable(C_CPP_KEYWORDS) }
    private val SHELL_KW_TABLE by lazy { KeywordTable(SHELL_KEYWORDS) }
    private val POWERSHELL_KW_TABLE by lazy { KeywordTable(POWERSHELL_KEYWORDS, ignoreCase = true) }
    private val SQL_KW_TABLE by lazy { KeywordTable(SQL_KEYWORDS, ignoreCase = true) }
    private val CSS_KW_TABLE by lazy { KeywordTable(CSS_KEYWORDS) }

    private val KOTLIN_KEYWORDS = setOf(
        "package", "import", "class", "interface", "object", "fun", "val", "var", "if", "else",
        "when", "for", "while", "do", "return", "break", "continue", "throw", "try", "catch",
        "finally", "in", "is", "as", "by", "where", "true", "false", "null", "this", "super",
        "public", "private", "protected", "internal", "open", "override", "abstract", "sealed",
        "data", "enum", "inline", "suspend", "companion", "init", "constructor", "expect", "actual",
        "lateinit", "const", "vararg", "reified", "tailrec", "operator", "infix", "typealias",
    )

    private val JAVA_KEYWORDS = setOf(
        "package", "import", "class", "interface", "enum", "record", "extends", "implements",
        "public", "private", "protected", "static", "final", "abstract", "synchronized", "volatile",
        "void", "boolean", "byte", "short", "int", "long", "float", "double", "char", "var",
        "if", "else", "switch", "case", "default", "for", "while", "do", "break", "continue",
        "return", "throw", "throws", "try", "catch", "finally", "new", "this", "super",
        "instanceof", "true", "false", "null",
    )

    private val JS_TS_KEYWORDS = setOf(
        "import", "export", "from", "default", "as", "const", "let", "var", "function", "class",
        "extends", "implements", "interface", "type", "enum", "namespace", "public", "private",
        "protected", "readonly", "abstract", "static", "async", "await", "return", "yield",
        "if", "else", "switch", "case", "for", "of", "in", "while", "do", "break", "continue",
        "try", "catch", "finally", "throw", "new", "delete", "typeof", "instanceof", "keyof",
        "this", "super", "true", "false", "null", "undefined", "void",
    )

    private val PYTHON_KEYWORDS = setOf(
        "import", "from", "as", "def", "class", "return", "yield", "async", "await", "lambda",
        "if", "elif", "else", "for", "while", "break", "continue", "pass", "try", "except",
        "finally", "raise", "with", "assert", "del", "global", "nonlocal", "in", "is", "not",
        "and", "or", "True", "False", "None", "self", "match", "case",
    )

    private val RUST_KEYWORDS = setOf(
        "use", "mod", "pub", "crate", "super", "self", "Self", "fn", "let", "mut", "const",
        "static", "struct", "enum", "trait", "impl", "type", "where", "for", "in", "loop",
        "while", "if", "else", "match", "return", "break", "continue", "async", "await", "move",
        "ref", "unsafe", "extern", "dyn", "as", "true", "false",
    )

    private val GO_KEYWORDS = setOf(
        "package", "import", "func", "var", "const", "type", "struct", "interface", "map", "chan",
        "if", "else", "switch", "case", "default", "select", "for", "range", "return", "break",
        "continue", "goto", "fallthrough", "defer", "go", "true", "false", "nil", "iota",
    )

    private val C_CPP_KEYWORDS = setOf(
        "include", "define", "ifdef", "ifndef", "endif", "pragma", "namespace", "using", "class",
        "struct", "union", "enum", "template", "typename", "public", "private", "protected",
        "virtual", "override", "const", "constexpr", "static", "extern", "inline", "volatile",
        "auto", "void", "bool", "char", "short", "int", "long", "float", "double", "unsigned",
        "signed", "size_t", "if", "else", "switch", "case", "default", "for", "while", "do",
        "return", "break", "continue", "try", "catch", "throw", "new", "delete", "sizeof",
        "nullptr", "NULL", "true", "false", "this",
    )

    private val SHELL_KEYWORDS = setOf(
        "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until", "case",
        "esac", "function", "return", "exit", "export", "local", "readonly", "set", "unset",
        "shift", "trap", "echo", "printf", "cd", "pwd", "true", "false",
    )

    private val POWERSHELL_KEYWORDS = setOf(
        "function", "param", "begin", "process", "end", "if", "elseif", "else", "switch",
        "foreach", "for", "while", "do", "until", "break", "continue", "return", "throw",
        "try", "catch", "finally", "trap", "in", "class", "enum", "using", "filter", "workflow",
        "true", "false", "null",
    )

    private val SQL_KEYWORDS = setOf(
        "select", "from", "where", "insert", "into", "values", "update", "set", "delete",
        "create", "alter", "drop", "table", "index", "view", "join", "inner", "left", "right",
        "outer", "on", "group", "by", "order", "having", "limit", "offset", "as", "and", "or",
        "not", "in", "is", "null", "true", "false", "distinct", "union", "all", "case", "when",
        "then", "else", "end", "primary", "key", "foreign", "references", "with", "returning",
    )

    private val CSS_KEYWORDS = setOf(
        "important", "inherit", "initial", "unset", "none", "auto", "block", "inline", "flex",
        "grid", "absolute", "relative", "fixed", "sticky", "solid", "dashed", "dotted",
    )
}
