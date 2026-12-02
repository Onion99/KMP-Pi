package pi.tools

/**
 * Compiled glob pattern matcher supporting `*`, `**`, `?`, `[...]` character classes,
 * and optional brace expansion (`{a,b}`) for workspace-relative paths.
 */
internal class GlobMatcher private constructor(
    private val matchFullPath: Boolean,
    private val directoryOnly: Boolean,
    private val regexes: List<Regex>,
) {
    fun matches(relativePath: String, isDirectory: Boolean = false): Boolean {
        val clean = relativePath.trimEnd('/')
        if (clean.isEmpty()) return false
        if (directoryOnly && !isDirectory) return false
        val target = if (matchFullPath) clean else clean.substringAfterLast('/')
        return regexes.any { it.matches(target) }
    }

    companion object {
        private const val MAX_BRACE_EXPANSIONS = 64

        fun compile(rawPattern: String, ignoreCase: Boolean = false): GlobMatcher {
            var normalized = rawPattern.replace('\\', '/')
            while (normalized.startsWith("./")) {
                normalized = normalized.removePrefix("./")
            }
            val directoryOnly = normalized.length > 1 && normalized.endsWith('/')
            val trimmed = normalized.trimEnd('/')
            if (trimmed.isEmpty()) {
                return GlobMatcher(matchFullPath = false, directoryOnly = false, regexes = emptyList())
            }
            val matchFullPath = trimmed.contains('/')
            val expanded = expandBraces(trimmed, MAX_BRACE_EXPANSIONS)
            val regexes = expanded.map { compileGlobToRegex(it, ignoreCase = ignoreCase, backslashIsEscape = false) }
            return GlobMatcher(matchFullPath = matchFullPath, directoryOnly = directoryOnly, regexes = regexes)
        }

        internal fun compileGitIgnorePattern(
            rawPattern: String,
            anchored: Boolean,
            directoryOnly: Boolean,
            ignoreCase: Boolean = false,
        ): GlobMatcher {
            if (rawPattern.isEmpty()) {
                return GlobMatcher(matchFullPath = false, directoryOnly = false, regexes = emptyList())
            }
            val regex = compileGlobToRegex(rawPattern, ignoreCase = ignoreCase, backslashIsEscape = true)
            return GlobMatcher(matchFullPath = anchored, directoryOnly = directoryOnly, regexes = listOf(regex))
        }
    }
}

internal data class GitIgnoreRule(
    val negated: Boolean,
    val directoryOnly: Boolean,
    val matcher: GlobMatcher,
)

/**
 * Evaluates `.gitignore` rules anchored at [basePrefix] (workspace-relative path using `/`,
 * or empty string for the workspace root).
 */
internal class ScopedGitIgnore(
    val basePrefix: String,
    private val rules: List<GitIgnoreRule>,
) {
    fun evaluate(repoRelativePath: String, isDirectory: Boolean): Boolean? {
        val scoped = when {
            basePrefix.isEmpty() -> repoRelativePath
            repoRelativePath.startsWith("$basePrefix/") -> repoRelativePath.removePrefix("$basePrefix/")
            else -> return null
        }
        var ignored: Boolean? = null
        for (rule in rules) {
            if (rule.matcher.matches(scoped, isDirectory = isDirectory)) {
                ignored = !rule.negated
            }
        }
        return ignored
    }

    companion object {
        fun parse(basePrefix: String, content: String, ignoreCase: Boolean = false): ScopedGitIgnore {
            val rules = mutableListOf<GitIgnoreRule>()
            for (rawLine in content.split('\n')) {
                val parsed = parseGitIgnoreLine(rawLine.trimEnd('\r'), ignoreCase)
                if (parsed != null) rules.add(parsed)
            }
            return ScopedGitIgnore(basePrefix, rules)
        }
    }
}

internal fun isGitIgnored(
    scopes: List<ScopedGitIgnore>,
    repoRelativePath: String,
    isDirectory: Boolean,
): Boolean {
    var ignored = false
    for (scope in scopes) {
        scope.evaluate(repoRelativePath, isDirectory)?.let { ignored = it }
    }
    return ignored
}

private fun parseGitIgnoreLine(line: String, ignoreCase: Boolean): GitIgnoreRule? {
    val trimmed = stripUnescapedTrailingSpaces(line)
    if (trimmed.isEmpty() || trimmed.startsWith('#')) return null

    var cursor = 0
    var negated = false
    if (trimmed[cursor] == '!') {
        negated = true
        cursor++
    }
    if (cursor >= trimmed.length) return null

    var pattern = trimmed.substring(cursor)
    if (pattern.startsWith("\\#") || pattern.startsWith("\\!")) {
        pattern = pattern.substring(1)
    }

    val directoryOnly = pattern.length > 1 && pattern.endsWith('/') && !isEscapedAt(pattern, pattern.lastIndex)
    if (directoryOnly) {
        pattern = pattern.substring(0, pattern.length - 1)
    }
    val hasLeadingSlash = pattern.startsWith('/')
    if (hasLeadingSlash) {
        pattern = pattern.substring(1)
    }
    if (pattern.isEmpty()) return null

    val anchored = hasLeadingSlash || pattern.contains('/')
    val matcher = GlobMatcher.compileGitIgnorePattern(
        rawPattern = pattern,
        anchored = anchored,
        directoryOnly = directoryOnly,
        ignoreCase = ignoreCase,
    )
    return GitIgnoreRule(negated = negated, directoryOnly = directoryOnly, matcher = matcher)
}

private fun stripUnescapedTrailingSpaces(line: String): String {
    var end = line.length
    while (end > 0 && line[end - 1] == ' ') {
        if (isEscapedAt(line, end - 1)) break
        end--
    }
    return line.substring(0, end)
}

private fun isEscapedAt(text: String, index: Int): Boolean {
    var backslashes = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        backslashes++
        i--
    }
    return (backslashes and 1) == 1
}

private fun expandBraces(pattern: String, maxBranches: Int): List<String> {
    var results = listOf(pattern)
    while (results.size < maxBranches) {
        var expandedAny = false
        val next = mutableListOf<String>()
        for (candidate in results) {
            val split = splitFirstBraceGroup(candidate)
            if (split == null) {
                next.add(candidate)
                continue
            }
            expandedAny = true
            val (prefix, options, suffix) = split
            for (option in options) {
                if (next.size >= maxBranches) break
                next.add(prefix + option + suffix)
            }
            if (next.size >= maxBranches) break
        }
        results = next
        if (!expandedAny) break
    }
    return results.distinct()
}

private fun splitFirstBraceGroup(pattern: String): Triple<String, List<String>, String>? {
    var openIndex = -1
    var depth = 0
    for (i in pattern.indices) {
        when (pattern[i]) {
            '{' -> {
                if (depth == 0) openIndex = i
                depth++
            }
            '}' -> {
                if (depth > 0) {
                    depth--
                    if (depth == 0 && openIndex >= 0) {
                        val body = pattern.substring(openIndex + 1, i)
                        val options = splitTopLevelOptions(body)
                        if (options.size > 1) {
                            return Triple(
                                pattern.substring(0, openIndex),
                                options,
                                pattern.substring(i + 1),
                            )
                        }
                        openIndex = -1
                    }
                }
            }
        }
    }
    return null
}

private fun splitTopLevelOptions(body: String): List<String> {
    val options = mutableListOf<String>()
    var depth = 0
    var start = 0
    for (i in body.indices) {
        when (body[i]) {
            '{' -> depth++
            '}' -> if (depth > 0) depth--
            ',' -> if (depth == 0) {
                options.add(body.substring(start, i))
                start = i + 1
            }
        }
    }
    options.add(body.substring(start))
    return options
}

private fun compileGlobToRegex(
    pattern: String,
    ignoreCase: Boolean,
    backslashIsEscape: Boolean,
): Regex {
    val sb = StringBuilder(pattern.length * 2 + 4)
    sb.append('^')
    var index = 0
    val len = pattern.length

    while (index < len) {
        val ch = pattern[index]
        if (backslashIsEscape && ch == '\\') {
            if (index + 1 < len) {
                appendRegexLiteral(sb, pattern[index + 1])
                index += 2
            } else {
                appendRegexLiteral(sb, '\\')
                index++
            }
            continue
        }

        if (index == 0 && pattern.startsWith("**", index)) {
            var after = index + 2
            while (pattern.startsWith("/**", after)) {
                after += 3
            }
            if (after == len) {
                sb.append(".*")
                index = after
                continue
            }
            if (pattern[after] == '/') {
                sb.append("(?:.+/)?")
                index = after + 1
                continue
            }
        }

        if (ch == '/' && pattern.startsWith("/**", index)) {
            var after = index + 3
            while (pattern.startsWith("/**", after)) {
                after += 3
            }
            if (after == len) {
                sb.append("/.+")
                index = after
                continue
            }
            if (pattern[after] == '/') {
                sb.append("(?:/.+/|/)")
                index = after + 1
                continue
            }
        }

        when (ch) {
            '*' -> {
                while (index + 1 < len && pattern[index + 1] == '*') {
                    index++
                }
                sb.append("[^/]*")
                index++
            }
            '?' -> {
                sb.append("[^/]")
                index++
            }
            '[' -> {
                val close = findClosingBracket(pattern, index + 1, backslashIsEscape)
                if (close < 0) {
                    appendRegexLiteral(sb, '[')
                    index++
                } else {
                    appendCharClass(sb, pattern, index + 1, close)
                    index = close + 1
                }
            }
            else -> {
                appendRegexLiteral(sb, ch)
                index++
            }
        }
    }

    sb.append('$')
    val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
    return Regex(sb.toString(), options)
}

private fun findClosingBracket(pattern: String, start: Int, backslashIsEscape: Boolean): Int {
    if (start >= pattern.length) return -1
    var cursor = start
    if (pattern[cursor] == '!' || pattern[cursor] == '^') {
        cursor++
    }
    if (cursor < pattern.length && pattern[cursor] == ']') {
        cursor++
    }
    while (cursor < pattern.length) {
        if (backslashIsEscape && pattern[cursor] == '\\' && cursor + 1 < pattern.length) {
            cursor += 2
            continue
        }
        if (pattern[cursor] == ']') return cursor
        cursor++
    }
    return -1
}

private fun appendCharClass(sb: StringBuilder, pattern: String, start: Int, end: Int) {
    sb.append("(?!/)[")
    var cursor = start
    if (cursor < end && (pattern[cursor] == '!' || pattern[cursor] == '^')) {
        sb.append('^')
        cursor++
    }
    while (cursor < end) {
        val ch = pattern[cursor]
        if (ch == ']' || ch == '\\') {
            sb.append('\\')
        }
        sb.append(ch)
        cursor++
    }
    sb.append(']')
}

private fun appendRegexLiteral(sb: StringBuilder, ch: Char) {
    when (ch) {
        '\\', '^', '$', '.', '|', '?', '*', '+', '(', ')', '[', ']', '{', '}' -> {
            sb.append('\\').append(ch)
        }
        else -> sb.append(ch)
    }
}
