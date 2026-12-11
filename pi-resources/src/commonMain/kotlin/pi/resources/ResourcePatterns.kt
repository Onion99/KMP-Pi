package pi.resources

internal val RESOURCE_IGNORE_FILE_NAMES: List<String> = listOf(".gitignore", ".ignore", ".fdignore")

internal fun isOverridePattern(entry: String): Boolean =
    entry.startsWith("!") || entry.startsWith("+") || entry.startsWith("-")

internal fun splitResourcePatterns(entries: List<String>): Pair<List<String>, List<String>> {
    val plain = mutableListOf<String>()
    val patterns = mutableListOf<String>()
    for (entry in entries) {
        if (isOverridePattern(entry)) {
            patterns += entry
        } else {
            plain += entry
        }
    }
    return plain to patterns
}

internal fun isEnabledByResourceOverrides(
    filePath: String,
    patterns: List<String>,
    baseDir: String,
    caseInsensitivePaths: Boolean,
    resolveExactPattern: (baseDir: String, rawPattern: String) -> String,
): Boolean {
    val overrides = patterns.filter(::isOverridePattern)
    if (overrides.isEmpty()) return true
    val excludes = overrides.filter { it.startsWith("!") }.map { it.substring(1) }
    val forceIncludes = overrides.filter { it.startsWith("+") }.map { it.substring(1) }
    val forceExcludes = overrides.filter { it.startsWith("-") }.map { it.substring(1) }

    var enabled = true
    if (excludes.isNotEmpty() && matchesAnyGlobPattern(filePath, excludes, baseDir, caseInsensitivePaths)) {
        enabled = false
    }
    if (forceIncludes.isNotEmpty() && matchesAnyExactPattern(filePath, forceIncludes, baseDir, caseInsensitivePaths, resolveExactPattern)) {
        enabled = true
    }
    if (forceExcludes.isNotEmpty() && matchesAnyExactPattern(filePath, forceExcludes, baseDir, caseInsensitivePaths, resolveExactPattern)) {
        enabled = false
    }
    return enabled
}

internal fun applyResourcePatterns(
    allPaths: List<String>,
    patterns: List<String>,
    baseDir: String,
    caseInsensitivePaths: Boolean,
    resolveExactPattern: (baseDir: String, rawPattern: String) -> String,
): Set<String> {
    if (allPaths.isEmpty()) return emptySet()
    val includes = mutableListOf<String>()
    val excludes = mutableListOf<String>()
    val forceIncludes = mutableListOf<String>()
    val forceExcludes = mutableListOf<String>()

    for (pattern in patterns) {
        when {
            pattern.startsWith("+") -> forceIncludes += pattern.substring(1)
            pattern.startsWith("-") -> forceExcludes += pattern.substring(1)
            pattern.startsWith("!") -> excludes += pattern.substring(1)
            else -> includes += pattern
        }
    }

    var result = if (includes.isEmpty()) {
        allPaths.toMutableList()
    } else {
        allPaths.filterTo(mutableListOf()) { path ->
            matchesAnyGlobPattern(path, includes, baseDir, caseInsensitivePaths)
        }
    }

    if (excludes.isNotEmpty()) {
        result = result.filterTo(mutableListOf()) { path ->
            !matchesAnyGlobPattern(path, excludes, baseDir, caseInsensitivePaths)
        }
    }

    if (forceIncludes.isNotEmpty()) {
        for (path in allPaths) {
            if (path !in result && matchesAnyExactPattern(path, forceIncludes, baseDir, caseInsensitivePaths, resolveExactPattern)) {
                result += path
            }
        }
    }

    if (forceExcludes.isNotEmpty()) {
        result = result.filterTo(mutableListOf()) { path ->
            !matchesAnyExactPattern(path, forceExcludes, baseDir, caseInsensitivePaths, resolveExactPattern)
        }
    }

    return result.toSet()
}

private fun matchesAnyGlobPattern(
    filePath: String,
    patterns: List<String>,
    baseDir: String,
    caseInsensitivePaths: Boolean,
): Boolean {
    if (patterns.isEmpty()) return false
    val posixBase = normalizePortablePath(baseDir)
    val posixFile = normalizePortablePath(filePath)
    val rel = relativePortablePath(posixBase, posixFile, caseInsensitivePaths)
    val name = fileNameFromPortable(posixFile)
    val isSkillFile = name == "SKILL.md"
    val parentDir = if (isSkillFile) parentPortablePath(posixFile) else null
    val parentRel = if (parentDir != null) relativePortablePath(posixBase, parentDir, caseInsensitivePaths) else null
    val parentName = if (parentDir != null) fileNameFromPortable(parentDir) else null

    return patterns.any { rawPattern ->
        val matcher = try {
            ResourceGlobMatcher.compile(rawPattern, ignoreCase = caseInsensitivePaths)
        } catch (_: IllegalArgumentException) {
            return@any false
        }
        if ((rel != null && matcher.matches(rel)) ||
            matcher.matches(name) ||
            matcher.matches(posixFile)
        ) {
            return@any true
        }
        if (!isSkillFile || parentDir == null) return@any false
        (parentRel != null && matcher.matches(parentRel)) ||
            (parentName != null && matcher.matches(parentName)) ||
            matcher.matches(parentDir)
    }
}

private fun matchesAnyExactPattern(
    filePath: String,
    patterns: List<String>,
    baseDir: String,
    caseInsensitivePaths: Boolean,
    resolveExactPattern: (baseDir: String, rawPattern: String) -> String,
): Boolean {
    if (patterns.isEmpty()) return false
    val posixBase = normalizePortablePath(baseDir)
    val posixFile = normalizePortablePath(filePath)
    val rel = relativePortablePath(posixBase, posixFile, caseInsensitivePaths)
    val isSkillFile = fileNameFromPortable(posixFile) == "SKILL.md"
    val parentDir = if (isSkillFile) parentPortablePath(posixFile) else null
    val parentRel = if (parentDir != null) relativePortablePath(posixBase, parentDir, caseInsensitivePaths) else null

    return patterns.any { rawPattern ->
        val trimmed = rawPattern.removePrefix("./").removePrefix(".\\")
        val normalizedRaw = normalizePortablePath(trimmed)
        val resolvedPattern = normalizePortablePath(resolveExactPattern(baseDir, trimmed))
        exactMatches(normalizedRaw, resolvedPattern, posixFile, rel, caseInsensitivePaths) ||
            (isSkillFile && parentDir != null && exactMatches(normalizedRaw, resolvedPattern, parentDir, parentRel, caseInsensitivePaths))
    }
}

private fun exactMatches(
    normalizedRaw: String,
    resolvedPattern: String,
    targetAbs: String,
    targetRel: String?,
    ignoreCase: Boolean,
): Boolean {
    if (targetRel != null && targetRel.equals(normalizedRaw, ignoreCase = ignoreCase)) return true
    if (targetAbs.equals(normalizedRaw, ignoreCase = ignoreCase)) return true
    return targetAbs.equals(resolvedPattern, ignoreCase = ignoreCase)
}

internal fun relativePortablePath(base: String, target: String, ignoreCase: Boolean = false): String? {
    val cleanBase = normalizePortablePath(base)
    val cleanTarget = normalizePortablePath(target)
    if (cleanBase.equals(cleanTarget, ignoreCase = ignoreCase)) return "."
    val prefix = if (cleanBase.endsWith("/")) cleanBase else "$cleanBase/"
    return if (cleanTarget.startsWith(prefix, ignoreCase = ignoreCase)) cleanTarget.substring(prefix.length) else null
}

internal fun fileNameFromPortable(portablePath: String): String {
    val clean = normalizePortablePath(portablePath).trimEnd('/')
    val slash = clean.lastIndexOf('/')
    return if (slash >= 0) clean.substring(slash + 1) else clean
}

internal class ResourceGlobMatcher private constructor(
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

        fun compile(rawPattern: String, ignoreCase: Boolean = false): ResourceGlobMatcher {
            var normalized = rawPattern.replace('\\', '/')
            while (normalized.startsWith("./")) {
                normalized = normalized.removePrefix("./")
            }
            val directoryOnly = normalized.length > 1 && normalized.endsWith('/')
            val trimmed = normalized.trimEnd('/')
            if (trimmed.isEmpty()) {
                return ResourceGlobMatcher(matchFullPath = false, directoryOnly = false, regexes = emptyList())
            }
            val matchFullPath = trimmed.contains('/')
            val expanded = expandBraces(trimmed, MAX_BRACE_EXPANSIONS)
            val regexes = expanded.map { compileGlobToRegex(it, ignoreCase = ignoreCase, backslashIsEscape = false) }
            return ResourceGlobMatcher(matchFullPath = matchFullPath, directoryOnly = directoryOnly, regexes = regexes)
        }

        fun compileIgnorePattern(
            rawPattern: String,
            anchored: Boolean,
            directoryOnly: Boolean,
            ignoreCase: Boolean = false,
        ): ResourceGlobMatcher {
            if (rawPattern.isEmpty()) {
                return ResourceGlobMatcher(matchFullPath = false, directoryOnly = false, regexes = emptyList())
            }
            val regex = compileGlobToRegex(rawPattern, ignoreCase = ignoreCase, backslashIsEscape = true)
            return ResourceGlobMatcher(matchFullPath = anchored, directoryOnly = directoryOnly, regexes = listOf(regex))
        }
    }
}

internal data class IgnoreRule(
    val negated: Boolean,
    val directoryOnly: Boolean,
    val matcher: ResourceGlobMatcher,
)

/** Evaluates `.gitignore`, `.ignore`, and `.fdignore` rules anchored at [basePrefix]. */
internal class ScopedIgnoreMatcher(
    val basePrefix: String,
    private val rules: List<IgnoreRule>,
) {
    fun evaluate(rootRelativePath: String, isDirectory: Boolean): Boolean? {
        val scoped = when {
            basePrefix.isEmpty() -> rootRelativePath
            rootRelativePath.startsWith("$basePrefix/") -> rootRelativePath.removePrefix("$basePrefix/")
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
        fun parse(basePrefix: String, content: String, ignoreCase: Boolean = false): ScopedIgnoreMatcher {
            val rules = mutableListOf<IgnoreRule>()
            for (rawLine in content.split('\n')) {
                val parsed = parseIgnoreLine(rawLine.trimEnd('\r'), ignoreCase)
                if (parsed != null) rules += parsed
            }
            return ScopedIgnoreMatcher(basePrefix, rules)
        }
    }
}

internal fun isIgnoredByScopes(
    scopes: List<ScopedIgnoreMatcher>,
    rootRelativePath: String,
    isDirectory: Boolean,
): Boolean {
    var ignored = false
    for (scope in scopes) {
        scope.evaluate(rootRelativePath, isDirectory)?.let { ignored = it }
    }
    return ignored
}

private fun parseIgnoreLine(line: String, ignoreCase: Boolean): IgnoreRule? {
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
    val matcher = try {
        ResourceGlobMatcher.compileIgnorePattern(pattern, anchored, directoryOnly, ignoreCase)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return IgnoreRule(negated = negated, directoryOnly = directoryOnly, matcher = matcher)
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
                next += candidate
                continue
            }
            expandedAny = true
            val (prefix, options, suffix) = split
            for (option in options) {
                if (next.size >= maxBranches) break
                next += prefix + option + suffix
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
                options += body.substring(start, i)
                start = i + 1
            }
        }
    }
    options += body.substring(start)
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
