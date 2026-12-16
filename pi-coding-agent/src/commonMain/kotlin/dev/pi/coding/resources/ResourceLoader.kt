package dev.pi.coding.resources

import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.Serializable

@Serializable
public data class ContextFile(
    val path: String,
    val content: String,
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
    val normalized = markdown.replace("\r\n", "\n")
    if (!normalized.startsWith("---\n")) return emptyMap<String, String>() to normalized
    val endIdx = normalized.indexOf("\n---", startIndex = 4)
    if (endIdx < 0) return emptyMap<String, String>() to normalized

    val headerBlock = normalized.substring(4, endIdx)
    val body = normalized.substring(endIdx + 4).trimStart('\n', '\r')
    val meta = LinkedHashMap<String, String>()
    for (line in headerBlock.lines()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        val colon = trimmed.indexOf(':')
        if (colon <= 0) continue
        val key = trimmed.substring(0, colon).trim()
        var value = trimmed.substring(colon + 1).trim()
        if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\''))) {
            if (value.length >= 2) value = value.substring(1, value.length - 1)
        }
        meta[key] = value
    }
    return meta to body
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
        val resolvedAgentDir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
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

    public fun loadSkills(cwd: String, agentDir: String, fs: FileSystem): List<Skill> {
        val dirs = listOf(
            fs.resolve(agentDir, "skills"),
            fs.resolve(userHomeDir(), ".agents/skills"),
            fs.resolve(cwd, ".pi/skills"),
            fs.resolve(cwd, ".agents/skills"),
        )
        val byName = LinkedHashMap<String, Skill>()
        for (root in dirs) {
            if (!fs.exists(root) || !fs.isDirectory(root)) continue
            for (entry in fs.listDir(root).sortedBy { it.name }) {
                val skillFile = if (entry.isDirectory) fs.resolve(entry.path, "SKILL.md") else continue
                if (!fs.exists(skillFile) || !fs.isFile(skillFile)) continue
                val text = runCatching { fs.readText(skillFile) }.getOrNull() ?: continue
                val (meta, _) = parseFrontmatter(text)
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
            fs.resolve(cwd, ".pi/prompts"),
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
                    args.getOrNull(defaultTarget.toInt() - 1).orEmpty()
                }
                value.ifEmpty { defaultValue }
            }
            sliceStart.isNotEmpty() -> {
                val start = (sliceStart.toInt() - 1).coerceAtLeast(0)
                if (start >= args.size) {
                    ""
                } else if (sliceLen.isNotEmpty()) {
                    val end = (start + sliceLen.toInt()).coerceAtMost(args.size)
                    args.subList(start, end).joinToString(" ")
                } else {
                    args.subList(start, args.size).joinToString(" ")
                }
            }
            simple == "ARGUMENTS" || simple == "@" -> allArgs
            else -> args.getOrNull(simple.toInt() - 1).orEmpty()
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
