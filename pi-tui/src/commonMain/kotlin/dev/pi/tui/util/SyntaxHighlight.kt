package dev.pi.tui.util

public data class SyntaxTheme(
    val keyword: (String) -> String = { AnsiColors.fg256(176) + it + AnsiColors.RESET },
    val type: (String) -> String = { AnsiColors.fg256(81) + it + AnsiColors.RESET },
    val string: (String) -> String = { AnsiColors.fg256(114) + it + AnsiColors.RESET },
    val number: (String) -> String = { AnsiColors.fg256(215) + it + AnsiColors.RESET },
    val comment: (String) -> String = { AnsiColors.fg256(243) + it + AnsiColors.RESET },
    val function: (String) -> String = { AnsiColors.fg256(111) + it + AnsiColors.RESET },
    val property: (String) -> String = { AnsiColors.fg256(117) + it + AnsiColors.RESET },
    val annotation: (String) -> String = { AnsiColors.fg256(221) + it + AnsiColors.RESET },
    val diffAdd: (String) -> String = { AnsiColors.fg256(114) + it + AnsiColors.RESET },
    val diffRemove: (String) -> String = { AnsiColors.fg256(203) + it + AnsiColors.RESET },
    val diffHeader: (String) -> String = { AnsiColors.fg256(75) + it + AnsiColors.RESET },
    val default: (String) -> String = { AnsiColors.fg256(252) + it + AnsiColors.RESET },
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

    public fun highlightCode(
        code: String,
        language: String?,
        theme: SyntaxTheme = DEFAULT_THEME,
    ): List<String> {
        val family = resolveFamily(language)
        val len = code.length
        val out = ArrayList<String>(16)
        var pos = 0
        while (true) {
            val nl = code.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val trimEnd = if (rawEnd > pos && code[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            val line = code.substring(pos, trimEnd)
            out.add(highlightLineWithFamily(line, family, theme))
            if (nl < 0) break
            pos = nl + 1
        }
        return out
    }

    public fun highlightLine(
        line: String,
        language: String?,
        theme: SyntaxTheme = DEFAULT_THEME,
    ): String {
        if (line.isEmpty()) return ""
        val family = resolveFamily(language)
        return highlightLineWithFamily(line, family, theme)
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
        return highlightLineWithFamily(line, family, theme)
    }

    private fun highlightLineWithFamily(
        line: String,
        family: LangFamily?,
        theme: SyntaxTheme,
    ): String {
        if (line.isEmpty()) return ""
        if (family == null || line.length > MAX_HIGHLIGHT_LINE_LENGTH) return theme.default(line)
        return when (family) {
            LangFamily.DIFF -> highlightDiffLine(line, theme)
            LangFamily.JSON -> highlightJsonLine(line, theme)
            LangFamily.YAML_TOML -> highlightYamlTomlLine(line, theme)
            LangFamily.MARKUP -> highlightMarkupLine(line, theme)
            else -> highlightCodeTokens(line, family, theme)
        }
    }

    private val DEFAULT_THEME: SyntaxTheme = SyntaxTheme()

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

    private fun highlightJsonLine(line: String, theme: SyntaxTheme): String {
        val sb = StringBuilder(line.length + 32)
        val len = line.length
        var i = 0
        while (i < len) {
            val c = line[i]
            when {
                c == '"' -> {
                    val end = scanQuoted(line, i, '"')
                    val token = line.substring(i, end)
                    var look = end
                    while (look < len && line[look].isWhitespace()) look++
                    if (look < len && line[look] == ':') {
                        sb.append(theme.property(token))
                    } else {
                        sb.append(theme.string(token))
                    }
                    i = end
                }
                c == '-' || c in '0'..'9' -> {
                    val end = scanNumber(line, i)
                    if (end > i && (c != '-' || end > i + 1)) {
                        sb.append(theme.number(line.substring(i, end)))
                        i = end
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                c.isLetter() -> {
                    val end = scanWord(line, i)
                    val word = line.substring(i, end)
                    if (word == "true" || word == "false" || word == "null") {
                        sb.append(theme.keyword(word))
                    } else {
                        sb.append(word)
                    }
                    i = end
                }
                c == '/' && i + 1 < len && line[i + 1] == '/' -> {
                    sb.append(theme.comment(line.substring(i)))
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

    private fun highlightYamlTomlLine(line: String, theme: SyntaxTheme): String {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("#")) return theme.comment(line)
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) return theme.type(line)

        val sb = StringBuilder(line.length + 24)
        val colonIdx = line.indexOf(':')
        val eqIdx = line.indexOf('=')
        val sepIdx = when {
            colonIdx > 0 && (eqIdx < 0 || colonIdx < eqIdx) &&
                (colonIdx + 1 == line.length || line[colonIdx + 1].isWhitespace()) -> colonIdx
            eqIdx > 0 -> eqIdx
            else -> -1
        }
        if (sepIdx > 0) {
            val keyPart = line.substring(0, sepIdx)
            val rest = line.substring(sepIdx + 1)
            sb.append(theme.property(keyPart))
            sb.append(line[sepIdx])
            sb.append(highlightYamlValue(rest, theme))
            return sb.toString()
        }
        return highlightYamlValue(line, theme)
    }

    private fun highlightYamlValue(rest: String, theme: SyntaxTheme): String {
        val sb = StringBuilder(rest.length + 16)
        val len = rest.length
        var i = 0
        while (i < len) {
            val c = rest[i]
            when {
                c == '#' && (i == 0 || rest[i - 1].isWhitespace()) -> {
                    sb.append(theme.comment(rest.substring(i)))
                    break
                }
                c == '"' || c == '\'' -> {
                    val end = scanQuoted(rest, i, c)
                    sb.append(theme.string(rest.substring(i, end)))
                    i = end
                }
                c in '0'..'9' && (i == 0 || !rest[i - 1].isLetterOrDigit()) -> {
                    val end = scanNumber(rest, i)
                    sb.append(theme.number(rest.substring(i, end)))
                    i = end
                }
                c.isLetter() -> {
                    val end = scanWord(rest, i)
                    val w = rest.substring(i, end)
                    if (w == "true" || w == "false" || w == "null" || w == "yes" || w == "no") {
                        sb.append(theme.keyword(w))
                    } else {
                        sb.append(w)
                    }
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

    private fun highlightMarkupLine(line: String, theme: SyntaxTheme): String {
        val sb = StringBuilder(line.length + 24)
        val len = line.length
        var i = 0
        while (i < len) {
            val c = line[i]
            when {
                line.startsWith("<!--", i) -> {
                    val end = line.indexOf("-->", i + 4).let { if (it < 0) len else it + 3 }
                    sb.append(theme.comment(line.substring(i, end)))
                    i = end
                }
                c == '<' -> {
                    var j = i + 1
                    if (j < len && (line[j] == '/' || line[j] == '!')) j++
                    val nameStart = j
                    while (j < len && (line[j].isLetterOrDigit() || line[j] == '-' || line[j] == ':' || line[j] == '_')) j++
                    if (j > nameStart) {
                        sb.append(line, i, nameStart)
                        sb.append(theme.keyword(line.substring(nameStart, j)))
                        i = j
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                c == '"' || c == '\'' -> {
                    val end = scanQuoted(line, i, c)
                    sb.append(theme.string(line.substring(i, end)))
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

    private fun highlightCodeTokens(line: String, family: LangFamily, theme: SyntaxTheme): String {
        val keywords = keywordsFor(family)
        val hashComment = family == LangFamily.PYTHON || family == LangFamily.SHELL || family == LangFamily.POWERSHELL
        val slashComment = family != LangFamily.PYTHON && family != LangFamily.SQL && family != LangFamily.SHELL && family != LangFamily.POWERSHELL
        val dashComment = family == LangFamily.SQL
        val caseInsensitiveKw = family == LangFamily.SQL || family == LangFamily.POWERSHELL

        val sb = StringBuilder(line.length + 32)
        val len = line.length
        var i = 0
        while (i < len) {
            val c = line[i]
            when {
                slashComment && c == '/' && i + 1 < len && line[i + 1] == '/' -> {
                    sb.append(theme.comment(line.substring(i)))
                    break
                }
                slashComment && c == '/' && i + 1 < len && line[i + 1] == '*' -> {
                    val end = line.indexOf("*/", i + 2).let { if (it < 0) len else it + 2 }
                    sb.append(theme.comment(line.substring(i, end)))
                    i = end
                }
                hashComment && c == '#' -> {
                    sb.append(theme.comment(line.substring(i)))
                    break
                }
                dashComment && c == '-' && i + 1 < len && line[i + 1] == '-' -> {
                    sb.append(theme.comment(line.substring(i)))
                    break
                }
                c == '\'' && family == LangFamily.RUST -> {
                    val charEnd = scanRustCharLiteral(line, i)
                    if (charEnd > i) {
                        sb.append(theme.string(line.substring(i, charEnd)))
                        i = charEnd
                    } else if (i + 1 < len && (line[i + 1].isLetter() || line[i + 1] == '_')) {
                        val end = scanWord(line, i + 1, allowHyphen = false)
                        sb.append(theme.annotation(line.substring(i, end)))
                        i = end
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                c == '"' || c == '\'' || (c == '`' && (family == LangFamily.JS_TS || family == LangFamily.GO || family == LangFamily.SHELL)) -> {
                    val end = scanQuoted(line, i, c)
                    sb.append(theme.string(line.substring(i, end)))
                    i = end
                }
                (c == '@' || (c == '#' && family == LangFamily.RUST)) && i + 1 < len && line[i + 1].isLetter() -> {
                    val end = scanWord(line, i + 1, allowHyphen = false)
                    sb.append(theme.annotation(line.substring(i, end)))
                    i = end
                }
                c == '$' && (family == LangFamily.SHELL || family == LangFamily.POWERSHELL) && i + 1 < len &&
                    (line[i + 1].isLetter() || line[i + 1] == '_' || line[i + 1] == '{') -> {
                    val end = if (line[i + 1] == '{') {
                        val close = line.indexOf('}', i + 2)
                        if (close >= 0) close + 1 else len
                    } else {
                        scanWord(line, i + 1, allowHyphen = false)
                    }
                    sb.append(theme.property(line.substring(i, end)))
                    i = end
                }
                c in '0'..'9' && (i == 0 || !line[i - 1].isLetterOrDigit() && line[i - 1] != '_') -> {
                    val end = scanNumber(line, i)
                    sb.append(theme.number(line.substring(i, end)))
                    i = end
                }
                c.isLetter() || c == '_' -> {
                    val allowHyphen = family == LangFamily.CSS || family == LangFamily.SHELL || family == LangFamily.POWERSHELL
                    val end = scanWord(line, i, allowHyphen = allowHyphen)
                    val word = line.substring(i, end)
                    val lookup = if (caseInsensitiveKw) word.lowercase() else word
                    when {
                        lookup in keywords -> sb.append(theme.keyword(word))
                        end < len && line[end] == '(' -> sb.append(theme.function(word))
                        word.length >= 2 && word[0].isUpperCase() && word.any { it.isLowerCase() } ->
                            sb.append(theme.type(word))
                        else -> sb.append(word)
                    }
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

    private fun scanQuoted(str: String, start: Int, quote: Char): Int {
        var i = start + 1
        while (i < str.length) {
            val c = str[i]
            if (c == '\\' && i + 1 < str.length) {
                i += 2
                continue
            }
            if (c == quote) return i + 1
            i++
        }
        return str.length
    }

    private fun scanNumber(str: String, start: Int): Int {
        var i = start
        if (i < str.length && str[i] == '-') i++
        if (i + 1 < str.length && str[i] == '0' && (str[i + 1] == 'x' || str[i + 1] == 'X')) {
            i += 2
            while (i < str.length && (str[i].isDigit() || str[i] in 'a'..'f' || str[i] in 'A'..'F' || str[i] == '_')) i++
            return i
        }
        while (i < str.length && (str[i].isDigit() || str[i] == '_' || str[i] == '.')) i++
        if (i < str.length && (str[i] == 'e' || str[i] == 'E')) {
            i++
            if (i < str.length && (str[i] == '+' || str[i] == '-')) i++
            while (i < str.length && str[i].isDigit()) i++
        }
        while (i < str.length && str[i] in "uUlLfFdD") i++
        return i
    }

    private fun scanRustCharLiteral(str: String, start: Int): Int {
        val len = str.length
        if (start + 2 >= len) return -1
        if (str[start + 1] == '\\') {
            // Escaped char: '\n', '\x7F', '\u{1F600}'
            val close = str.indexOf('\'', start + 2)
            return if (close in (start + 3)..(start + 12)) close + 1 else -1
        }
        val nextCp = if (str[start + 1].isHighSurrogate() && start + 2 < len && str[start + 2].isLowSurrogate()) {
            start + 3
        } else {
            start + 2
        }
        return if (nextCp < len && str[nextCp] == '\'') nextCp + 1 else -1
    }

    private fun scanWord(str: String, start: Int, allowHyphen: Boolean = false): Int {
        var i = start
        while (i < str.length && (str[i].isLetterOrDigit() || str[i] == '_' || (allowHyphen && str[i] == '-'))) {
            if (allowHyphen && str[i] == '-' && (i + 1 >= str.length || !str[i + 1].isLetter())) break
            i++
        }
        return i
    }

    private fun keywordsFor(family: LangFamily): Set<String> = when (family) {
        LangFamily.KOTLIN -> KOTLIN_KEYWORDS
        LangFamily.JAVA -> JAVA_KEYWORDS
        LangFamily.JS_TS -> JS_TS_KEYWORDS
        LangFamily.PYTHON -> PYTHON_KEYWORDS
        LangFamily.RUST -> RUST_KEYWORDS
        LangFamily.GO -> GO_KEYWORDS
        LangFamily.C_CPP -> C_CPP_KEYWORDS
        LangFamily.SHELL -> SHELL_KEYWORDS
        LangFamily.POWERSHELL -> POWERSHELL_KEYWORDS
        LangFamily.SQL -> SQL_KEYWORDS
        LangFamily.CSS -> CSS_KEYWORDS
        else -> emptySet()
    }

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
