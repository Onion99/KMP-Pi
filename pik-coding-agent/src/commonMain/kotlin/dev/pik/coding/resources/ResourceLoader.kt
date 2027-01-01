package dev.pik.coding.resources

import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.platform.userHomeDir
import dev.pik.coding.tools.normalizeToLF
import kotlinx.serialization.Serializable

@Serializable
public data class ContextFile(
    val path: String,
    val content: String,
)

@Serializable
public enum class SkillSourceScope {
    GLOBAL_SHARED,
    GLOBAL_AGENT,
    PROJECT_AGENT,
    PROJECT_SHARED,
}

public data class SkillDirectoryInfo(
    val path: String,
    val scope: SkillSourceScope,
    val exists: Boolean,
)

@Serializable
public data class Skill(
    val name: String,
    val description: String,
    val filePath: String,
    val baseDir: String,
    val disableModelInvocation: Boolean = false,
)

@Serializable
public data class PromptTemplate(
    val name: String,
    val description: String,
    val content: String,
    val filePath: String,
    val argumentHint: String? = null,
)

public data class LoadedResources(
    val contextFiles: List<ContextFile> = emptyList(),
    val skills: List<Skill> = emptyList(),
    val promptTemplates: List<PromptTemplate> = emptyList(),
)

/**
 * Simple YAML frontmatter parser (`--- ... ---`) returning key-value metadata and markdown body.
 */
public fun parseFrontmatter(markdown: String): Pair<Map<String, String>, String> {
    val clean = markdown.removePrefix("\uFEFF")
    val normalized = if ('\r' in clean) normalizeToLF(clean) else clean
    val firstNl = normalized.indexOf('\n')
    if (firstNl < 0 || normalized.substring(0, firstNl).trimEnd() != "---") {
        return emptyMap<String, String>() to normalized
    }
    var pos = firstNl + 1
    var endStart = -1
    var endAfter = -1
    while (pos <= normalized.length) {
        val nl = normalized.indexOf('\n', pos)
        val lineEnd = if (nl < 0) normalized.length else nl
        if (isFrontmatterDelimiterLine(normalized, pos, lineEnd)) {
            endStart = pos
            endAfter = if (nl < 0) normalized.length else nl + 1
            break
        }
        if (nl < 0) break
        pos = nl + 1
    }
    if (endStart < 0) return emptyMap<String, String>() to normalized

    val headerBlock = normalized.substring(firstNl + 1, endStart)
    val body = normalized.substring(endAfter).trimStart('\n', '\r')
    return parseFrontmatterBlock(headerBlock) to body
}

private fun isFrontmatterDelimiterLine(text: String, start: Int, end: Int): Boolean {
    var trimEnd = end
    while (trimEnd > start && (text[trimEnd - 1] == ' ' || text[trimEnd - 1] == '\t' || text[trimEnd - 1] == '\r')) {
        trimEnd--
    }
    return trimEnd - start == 3 &&
        text[start] == '-' &&
        text[start + 1] == '-' &&
        text[start + 2] == '-'
}

private fun parseFrontmatterLine(line: String, out: LinkedHashMap<String, String>) {
    val trimmed = line.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("#")) return
    val colon = trimmed.indexOf(':')
    if (colon <= 0) return
    val key = trimmed.substring(0, colon).trim()
    var value = trimmed.substring(colon + 1).trim()
    if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\''))) {
        if (value.length >= 2) value = value.substring(1, value.length - 1)
    }
    out[key] = value
}

private fun parseFrontmatterBlock(headerBlock: String): Map<String, String> {
    val meta = LinkedHashMap<String, String>()
    val lines = headerBlock.split('\n')
    var i = 0
    while (i < lines.size) {
        val raw = lines[i].trimEnd('\r')
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            i++
            continue
        }
        // Skip indented nested YAML mapping/list lines so nested keys (e.g. `metadata:\n  name: inner`)
        // never overwrite top-level scalar metadata keys.
        if (raw[0] == ' ' || raw[0] == '\t') {
            i++
            continue
        }
        val colon = raw.indexOf(':')
        if (colon <= 0) {
            i++
            continue
        }
        val key = raw.substring(0, colon).trim()
        val rawValue = raw.substring(colon + 1).trim()
        if (rawValue == ">" || rawValue == ">-" || rawValue == ">+" || rawValue == "|" || rawValue == "|-" || rawValue == "|+") {
            val folded = rawValue.startsWith('>')
            val chompStrip = rawValue.endsWith('-')
            val chompKeep = rawValue.endsWith('+')
            val blockLines = ArrayList<String>()
            i++
            while (i < lines.size) {
                val nextRaw = lines[i].trimEnd('\r')
                if (nextRaw.isNotEmpty() && nextRaw[0] != ' ' && nextRaw[0] != '\t') break
                blockLines.add(nextRaw)
                i++
            }
            if (folded) {
                val joined = blockLines.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                meta[key] = if (chompKeep && joined.isNotEmpty()) "$joined\n" else joined
            } else {
                // Strip common leading indentation while preserving relative indentation inside `|` blocks
                val minIndent = blockLines
                    .filter { it.isNotBlank() }
                    .minOfOrNull { line -> line.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0) }
                    ?: 0
                val dedented = blockLines.map { line ->
                    if (line.length >= minIndent) line.substring(minIndent) else ""
                }
                val endIdx = if (chompKeep) {
                    dedented.size
                } else {
                    var e = dedented.size
                    while (e > 0 && dedented[e - 1].isEmpty()) e--
                    e
                }
                val joined = dedented.subList(0, endIdx).joinToString("\n")
                meta[key] = if (chompStrip || joined.isEmpty()) joined else joined
            }
            continue
        }
        var value = rawValue
        if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\''))) {
            if (value.length >= 2) value = value.substring(1, value.length - 1)
        } else if (value.isNotEmpty()) {
            val startsQuote = value[0] == '"' || value[0] == '\''
            val cont = StringBuilder(value)
            var j = i + 1
            while (j < lines.size) {
                val nextRaw = lines[j].trimEnd('\r')
                if (nextRaw.isEmpty() || (nextRaw[0] != ' ' && nextRaw[0] != '\t')) break
                val nextTrim = nextRaw.trim()
                if (nextTrim.isNotEmpty()) cont.append(' ').append(nextTrim)
                j++
            }
            if (j > i + 1) {
                var merged = cont.toString()
                if (startsQuote && merged.length >= 2 && merged.last() == value[0]) {
                    merged = merged.substring(1, merged.length - 1)
                }
                value = merged
                i = j - 1
            }
        }
        meta[key] = value
        i++
    }
    return meta
}

private const val MAX_SKILL_FRONTMATTER_BYTES: Int = 64 * 1024

/**
 * Streams ONLY the leading `--- ... ---` YAML frontmatter of a file, stopping immediately
 * after line 1 if no frontmatter is present or after the closing `---` delimiter.
 * Avoids reading and allocating multi-kilobyte markdown bodies when only skill metadata is needed.
 */
internal fun readFrontmatterOnly(
    path: String,
    fs: FileSystem,
    positioned: PositionedFiles? = fs.positionedFiles(),
    sharedBuf: ByteArray? = null,
): Map<String, String>? {
    if (positioned != null) {
        return readFrontmatterOnlyFromBytes(path, positioned, sharedBuf ?: ByteArray(4096))
    }
    if (!fs.exists(path) || !fs.isFile(path)) return null
    val headerBuf = StringBuilder(256)
    var lineNum = 0
    var closed = false
    var totalChars = 0
    val ok = runCatching {
        fs.forEachLine(path) { rawLine ->
            val line = if (lineNum == 0) rawLine.removePrefix("\uFEFF") else rawLine
            lineNum++
            if (lineNum == 1) {
                if (line.trimEnd() != "---") return@forEachLine false
                return@forEachLine true
            }
            if (line.trimEnd() == "---") {
                closed = true
                return@forEachLine false
            }
            totalChars += line.length + 1
            if (totalChars > MAX_SKILL_FRONTMATTER_BYTES) return@forEachLine false
            if (headerBuf.isNotEmpty()) headerBuf.append('\n')
            headerBuf.append(line)
            true
        }
    }.isSuccess
    if (!ok) return null
    return if (closed) parseFrontmatterBlock(headerBuf.toString()) else emptyMap()
}

private fun readFrontmatterOnlyFromBytes(
    path: String,
    source: PositionedFiles,
    buf: ByteArray,
): Map<String, String>? {
    val headerBuf = StringBuilder(256)
    var lineNum = 0
    var closed = false
    var aborted = false
    var totalBytes = 0
    var carry: ByteArray? = null
    var carryLen = 0
    var skipNextLf = false

    fun appendCarry(src: ByteArray, from: Int, count: Int) {
        if (count <= 0) return
        val needed = carryLen + count
        var dst = carry
        if (dst == null || needed > dst.size) {
            var cap = dst?.size ?: 256
            while (cap < needed) cap *= 2
            dst = if (dst == null) ByteArray(cap) else dst.copyOf(cap)
            carry = dst
        }
        src.copyInto(dst, destinationOffset = carryLen, startIndex = from, endIndex = from + count)
        carryLen = needed
    }

    fun processLine(src: ByteArray, from: Int, to: Int): Boolean {
        var start = from
        var end = to
        if (lineNum == 0 && end - start >= 3 &&
            src[start] == 0xEF.toByte() &&
            src[start + 1] == 0xBB.toByte() &&
            src[start + 2] == 0xBF.toByte()
        ) {
            start += 3
        }
        var trimEnd = end
        while (trimEnd > start && (src[trimEnd - 1] == 13.toByte() || src[trimEnd - 1] == 32.toByte() || src[trimEnd - 1] == 9.toByte())) {
            trimEnd--
        }
        lineNum++
        val isDelim = trimEnd - start == 3 &&
            src[start] == 45.toByte() &&
            src[start + 1] == 45.toByte() &&
            src[start + 2] == 45.toByte()
        if (lineNum == 1) {
            if (!isDelim) {
                aborted = true
                return false
            }
            return true
        }
        if (isDelim) {
            closed = true
            return false
        }
        while (end > start && src[end - 1] == 13.toByte()) end--
        if (headerBuf.isNotEmpty()) headerBuf.append('\n')
        if (end > start) {
            headerBuf.append(src.decodeToString(start, end))
        }
        return true
    }

    val ok = runCatching {
        source.readChunks(path, 0L, buf) { n ->
            var pos = 0
            if (skipNextLf && pos < n) {
                if (buf[pos] == 10.toByte()) pos++
                skipNextLf = false
            }
            var segStart = pos
            var i = pos
            while (i < n) {
                val b = buf[i]
                if (b == 10.toByte() || b == 13.toByte()) {
                    val lineEnd = i
                    if (b == 13.toByte()) {
                        if (i + 1 < n) {
                            if (buf[i + 1] == 10.toByte()) i++
                        } else {
                            skipNextLf = true
                        }
                    }
                    val segLen = lineEnd - segStart
                    totalBytes += carryLen + segLen + 1
                    if (totalBytes > MAX_SKILL_FRONTMATTER_BYTES) {
                        aborted = true
                        return@readChunks false
                    }
                    val keepGoing = if (carryLen > 0) {
                        appendCarry(buf, segStart, segLen)
                        val res = processLine(carry!!, 0, carryLen)
                        carryLen = 0
                        res
                    } else {
                        processLine(buf, segStart, lineEnd)
                    }
                    if (!keepGoing) return@readChunks false
                    i++
                    segStart = i
                } else {
                    i++
                }
            }
            if (segStart < n) {
                val rem = n - segStart
                if (totalBytes + carryLen + rem > MAX_SKILL_FRONTMATTER_BYTES) {
                    aborted = true
                    return@readChunks false
                }
                appendCarry(buf, segStart, rem)
            }
            true
        }
        if (!closed && !aborted && carryLen > 0) {
            processLine(carry!!, 0, carryLen)
        }
    }.isSuccess

    if (!ok) return null
    return if (closed) parseFrontmatterBlock(headerBuf.toString()) else emptyMap()
}

/**
 * Discovers project/global context files (`AGENTS.md`, `CLAUDE.md`), skills (`SKILL.md`),
 * and prompt templates (`*.md`).
 */
public object ResourceLoader {
    public fun load(
        cwd: String,
        agentDir: String? = null,
        includeContextFiles: Boolean = true,
        includeSkills: Boolean = true,
        includePromptTemplates: Boolean = true,
        fs: FileSystem = defaultFileSystem(),
    ): LoadedResources {
        val resolvedAgentDir = resolveAgentDir(agentDir, fs)
        val contextFiles = if (includeContextFiles) loadContextFiles(cwd, resolvedAgentDir, fs) else emptyList()
        val skills = if (includeSkills) loadSkills(cwd, resolvedAgentDir, fs) else emptyList()
        val templates = if (includePromptTemplates) loadPromptTemplates(cwd, resolvedAgentDir, fs) else emptyList()
        return LoadedResources(contextFiles = contextFiles, skills = skills, promptTemplates = templates)
    }

    public fun loadContextFiles(cwd: String, agentDir: String, fs: FileSystem): List<ContextFile> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<ContextFile>()

        fun tryAddFromDir(dir: String) {
            for (filename in listOf("AGENTS.md", "CLAUDE.md")) {
                val p = fs.resolve(dir, filename)
                if (p in seen || !fs.exists(p) || !fs.isFile(p)) continue
                seen += p
                runCatching { fs.readText(p) }.getOrNull()?.let { content ->
                    result += ContextFile(path = p, content = content)
                }
                break // Prefer AGENTS.md over CLAUDE.md in the same directory
            }
        }

        // Global agent dir first
        tryAddFromDir(agentDir)

        // Ancestor dirs from root down to cwd
        val ancestors = mutableListOf<String>()
        var cur: String? = fs.normalize(cwd)
        while (cur != null) {
            ancestors += cur
            val parent = fs.parent(cur)
            if (parent == cur) break
            cur = parent
        }
        for (dir in ancestors.asReversed()) {
            tryAddFromDir(dir)
        }
        return result
    }

    /**
     * Returns the two global skill directories in display order:
     * 1. Cross-agent shared directory (`~/.agents/skills`)
     * 2. Agent-specific directory (`<agentDir>/skills`, default `~/.pik/agent/skills`)
     */
    public fun globalSkillDirPaths(
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): List<String> {
        val resolvedAgentDir = resolveAgentDir(agentDir, fs)
        val shared = fs.resolve(userHomeDir(), ".agents/skills")
        val agentSkills = fs.resolve(resolvedAgentDir, "skills")
        return if (shared.equals(agentSkills, ignoreCase = true)) {
            listOf(shared)
        } else {
            listOf(shared, agentSkills)
        }
    }

    /**
     * Returns all skill discovery directories in exact scan/override order
     * (later entries override earlier ones on skill name collision).
     */
    public fun skillSearchDirs(
        cwd: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): List<SkillDirectoryInfo> {
        val resolvedAgentDir = resolveAgentDir(agentDir, fs)
        val candidates = listOf(
            fs.resolve(resolvedAgentDir, "skills") to SkillSourceScope.GLOBAL_AGENT,
            fs.resolve(userHomeDir(), ".agents/skills") to SkillSourceScope.GLOBAL_SHARED,
            fs.resolve(cwd, ".pik/skills") to SkillSourceScope.PROJECT_AGENT,
            fs.resolve(cwd, ".agents/skills") to SkillSourceScope.PROJECT_SHARED,
        )
        return candidates.map { (path, scope) ->
            val exists = runCatching { fs.exists(path) && fs.isDirectory(path) }.getOrDefault(false)
            SkillDirectoryInfo(path = path, scope = scope, exists = exists)
        }
    }

    /**
     * Returns the prompt template discovery directories (global then project).
     */
    public fun promptTemplateSearchDirs(
        cwd: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): List<Pair<String, Boolean>> {
        val resolvedAgentDir = resolveAgentDir(agentDir, fs)
        return listOf(
            fs.resolve(resolvedAgentDir, "prompts"),
            fs.resolve(cwd, ".pik/prompts"),
        ).map { p ->
            p to runCatching { fs.exists(p) && fs.isDirectory(p) }.getOrDefault(false)
        }
    }

    /**
     * Classifies a loaded [skill] into its originating [SkillSourceScope].
     */
    public fun resolveSkillScope(
        skill: Skill,
        cwd: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): SkillSourceScope {
        val normBase = fs.normalize(skill.baseDir).replace('\\', '/')
        val resolvedAgentDir = resolveAgentDir(agentDir, fs)
        val ordered = listOf(
            fs.normalize(fs.resolve(cwd, ".agents/skills")).replace('\\', '/') to SkillSourceScope.PROJECT_SHARED,
            fs.normalize(fs.resolve(cwd, ".pik/skills")).replace('\\', '/') to SkillSourceScope.PROJECT_AGENT,
            fs.normalize(fs.resolve(userHomeDir(), ".agents/skills")).replace('\\', '/') to SkillSourceScope.GLOBAL_SHARED,
            fs.normalize(fs.resolve(resolvedAgentDir, "skills")).replace('\\', '/') to SkillSourceScope.GLOBAL_AGENT,
        )
        for ((root, scope) in ordered) {
            val prefix = root.trimEnd('/') + "/"
            if (normBase.startsWith(prefix, ignoreCase = true) || normBase.equals(root.trimEnd('/'), ignoreCase = true)) {
                return scope
            }
        }
        return SkillSourceScope.GLOBAL_AGENT
    }

    public fun loadSkills(cwd: String, agentDir: String, fs: FileSystem): List<Skill> {
        val dirs = listOf(
            fs.resolve(agentDir, "skills"),
            fs.resolve(userHomeDir(), ".agents/skills"),
            fs.resolve(cwd, ".pik/skills"),
            fs.resolve(cwd, ".agents/skills"),
        )
        val byName = LinkedHashMap<String, Skill>()
        val positioned = fs.positionedFiles()
        val sharedBuf = if (positioned != null) ByteArray(4096) else null
        for (root in dirs) {
            val entries = runCatching {
                if (fs.exists(root) && fs.isDirectory(root)) fs.listDir(root) else emptyList()
            }.getOrDefault(emptyList())
            if (entries.isEmpty()) continue
            for (entry in entries.sortedBy { it.name }) {
                val skillFile = if (entry.isDirectory) fs.resolve(entry.path, "SKILL.md") else continue
                val meta = readFrontmatterOnly(skillFile, fs, positioned, sharedBuf) ?: continue
                val name = meta["name"]?.takeIf { it.isNotBlank() } ?: entry.name
                val description = meta["description"]?.takeIf { it.isNotBlank() } ?: continue
                val disabled = meta["disable-model-invocation"]?.equals("true", ignoreCase = true) == true
                byName[name] = Skill(
                    name = name,
                    description = description,
                    filePath = skillFile,
                    baseDir = entry.path,
                    disableModelInvocation = disabled,
                )
            }
        }
        return byName.values.toList()
    }

    public fun loadPromptTemplates(cwd: String, agentDir: String, fs: FileSystem): List<PromptTemplate> {
        val dirs = listOf(
            fs.resolve(agentDir, "prompts"),
            fs.resolve(cwd, ".pik/prompts"),
        )
        val byName = LinkedHashMap<String, PromptTemplate>()
        for (root in dirs) {
            if (!fs.exists(root) || !fs.isDirectory(root)) continue
            for (entry in fs.listDir(root).sortedBy { it.name }) {
                if (entry.isDirectory || !entry.name.endsWith(".md")) continue
                val text = runCatching { fs.readText(entry.path) }.getOrNull() ?: continue
                val (meta, body) = parseFrontmatter(text)
                val name = entry.name.removeSuffix(".md")
                val desc = meta["description"] ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.take(80) ?: ""
                byName[name] = PromptTemplate(
                    name = name,
                    description = desc,
                    content = body,
                    filePath = entry.path,
                    argumentHint = meta["argument-hint"],
                )
            }
        }
        return byName.values.toList()
    }
}

/**
 * Bash-style command argument parser respecting single/double quotes and escaped quotes.
 */
public fun parseCommandArgs(argsString: String): List<String> {
    val args = mutableListOf<String>()
    val current = StringBuilder()
    var hasToken = false
    var inQuote: Char? = null
    var quoteStart = 0

    var i = 0
    while (i < argsString.length) {
        val c = argsString[i]
        if (inQuote != null) {
            if (c == '\\' && i + 1 < argsString.length && argsString[i + 1] == inQuote) {
                current.append(inQuote)
                i += 2
                continue
            } else if (c == inQuote) {
                inQuote = null
            } else {
                current.append(c)
            }
        } else if ((c == '"' || c == '\'') && !hasToken) {
            inQuote = c
            quoteStart = i
            hasToken = true
        } else if (c.isWhitespace()) {
            if (hasToken) {
                args += current.toString()
                current.clear()
                hasToken = false
            }
        } else {
            current.append(c)
            hasToken = true
        }

        if (inQuote != null && i == argsString.lastIndex) {
            inQuote = null
            current.clear()
            current.append(argsString[quoteStart])
            i = quoteStart
        }
        i++
    }
    if (hasToken) args += current.toString()
    return args
}

private val TEMPLATE_VAR_REGEX = Regex(
    """\$\{(\d+|ARGUMENTS|@):-([^}]*)\}|\$\{@:(\d+)(?::(\d+))?\}|\$(ARGUMENTS|@|\d+)""",
)

/**
 * Substitutes `$1`, `$@`, `$ARGUMENTS`, `${1:-default}`, `${@:2:3}` placeholders in a prompt template.
 */
public fun substituteTemplateArgs(content: String, args: List<String>): String {
    val allArgs = args.joinToString(" ")
    return TEMPLATE_VAR_REGEX.replace(content) { m ->
        val defaultTarget = m.groupValues[1]
        val defaultValue = m.groupValues[2]
        val sliceStart = m.groupValues[3]
        val sliceLen = m.groupValues[4]
        val simple = m.groupValues[5]

        when {
            defaultTarget.isNotEmpty() -> {
                val value = if (defaultTarget == "@" || defaultTarget == "ARGUMENTS") {
                    allArgs
                } else {
                    val idx = defaultTarget.toIntOrNull()?.let { it - 1 } ?: -1
                    args.getOrNull(idx).orEmpty()
                }
                value.ifEmpty { defaultValue }
            }
            sliceStart.isNotEmpty() -> {
                val parsedStart = sliceStart.toIntOrNull()
                if (parsedStart == null || parsedStart <= 0) {
                    ""
                } else {
                    val start = (parsedStart - 1).coerceAtLeast(0)
                    if (start >= args.size) {
                        ""
                    } else if (sliceLen.isNotEmpty()) {
                        val lenVal = sliceLen.toIntOrNull()?.coerceAtLeast(0)
                            ?: if (sliceLen.all { it.isDigit() }) args.size else 0
                        val end = (start.toLong() + lenVal.toLong()).coerceAtMost(args.size.toLong()).toInt()
                        args.subList(start, end).joinToString(" ")
                    } else {
                        args.subList(start, args.size).joinToString(" ")
                    }
                }
            }
            simple == "ARGUMENTS" || simple == "@" -> allArgs
            else -> {
                val idx = simple.toIntOrNull()?.let { it - 1 } ?: -1
                args.getOrNull(idx).orEmpty()
            }
        }
    }
}

/**
 * Expands `/templateName arg1 arg2` against [templates]; returns original input unchanged if not a known template.
 */
public fun expandPromptTemplate(input: String, templates: List<PromptTemplate>): String {
    if (!input.startsWith("/")) return input
    val spaceIdx = input.indexOfFirst { it.isWhitespace() }
    val name = if (spaceIdx == -1) input.substring(1) else input.substring(1, spaceIdx)
    val template = templates.firstOrNull { it.name == name } ?: return input
    val argStr = if (spaceIdx == -1) "" else input.substring(spaceIdx + 1).trim()
    val args = if (argStr.isEmpty()) emptyList() else parseCommandArgs(argStr)
    return substituteTemplateArgs(template.content, args)
}

public fun formatSkillsForPrompt(skills: List<Skill>, readTool: String = "read"): String {
    val visible = skills.filterNot { it.disableModelInvocation }
    if (visible.isEmpty()) return ""
    return buildString {
        appendLine("Available skills (use `$readTool` to load a skill's SKILL.md when relevant):")
        appendLine("<available_skills>")
        for (skill in visible) {
            appendLine("  <skill>")
            appendLine("    <name>${escapeXml(skill.name)}</name>")
            appendLine("    <description>${escapeXml(skill.description)}</description>")
            appendLine("    <location>${escapeXml(skill.filePath.replace('\\', '/'))}</location>")
            appendLine("  </skill>")
        }
        append("</available_skills>")
    }
}

private fun escapeXml(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
