package pi.resources

private const val MAX_SKILL_NAME_LENGTH = 64
private const val MAX_SKILL_DESCRIPTION_LENGTH = 1024
private val SKILL_NAME_REGEX = Regex("^[a-z0-9-]+$")
private val SKILL_COMMAND_REGEX = Regex("^/skill:(\\S+)(?:\\s+([\\s\\S]*))?$")

/** Hint identifying which tool should appear in the system prompt skills guidance. */
enum class SkillReadToolHint {
    READ,
    BASH,
    INDIRECT,
}

/** Directory traversal mode distinguishing Pi skill directories from `.agents/skills` trees. */
enum class SkillDiscoveryMode {
    PI,
    AGENTS,
}

/** Discovered skill metadata matching the Agent Skills specification. */
data class Skill(
    val name: String,
    val description: String,
    val filePath: String,
    val baseDir: String,
    val sourceInfo: ResourceSourceInfo,
    val disableModelInvocation: Boolean = false,
)

data class LoadSkillsResult(
    val skills: List<Skill>,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

/** Result of reading a [Skill]'s full Markdown file on demand. */
sealed interface SkillContentResult {
    data class Loaded(
        val skill: Skill,
        val rawContent: String,
        val body: String,
    ) : SkillContentResult

    data class NotFound(
        val skill: Skill,
        val message: String,
    ) : SkillContentResult

    data class Failure(
        val skill: Skill,
        val diagnostic: ResourceDiagnostic,
    ) : SkillContentResult
}

/** Result of attempting to expand a `/skill:name [args]` user input. */
data class SkillExpansionResult(
    val text: String,
    val expanded: Boolean,
    val matchedSkill: Skill? = null,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

data class ParsedSkillCommand(
    val skillName: String,
    val args: String,
)

/** Parses `/skill:<name> [args]` prefixes; returns null for non-skill inputs or missing names. */
fun parseSkillCommand(text: String): ParsedSkillCommand? {
    if (!text.startsWith("/skill:")) return null
    val match = SKILL_COMMAND_REGEX.matchEntire(text) ?: return null
    val name = match.groupValues[1]
    if (name.isEmpty()) return null
    val args = match.groupValues[2].trim()
    return ParsedSkillCommand(skillName = name, args = args)
}

/** Wraps [skill] Markdown instructions for explicit `/skill:name` prompt injection. */
fun formatExpandedSkill(skill: Skill, rawContent: String, args: String = ""): String {
    val body = stripFrontmatter(rawContent).trim()
    val skillBlock = buildString {
        append("<skill name=\"")
        append(escapeXmlText(skill.name))
        append("\" location=\"")
        append(escapeXmlText(skill.filePath))
        append("\">\nReferences are relative to ")
        append(skill.baseDir)
        append(".\n\n")
        append(body)
        append("\n</skill>")
    }
    val trimmedArgs = args.trim()
    return if (trimmedArgs.isNotEmpty()) "$skillBlock\n\n$trimmedArgs" else skillBlock
}

/**
 * Formats visible skills into the standard XML `<available_skills>` system prompt block.
 * Skills with [Skill.disableModelInvocation] set are excluded.
 */
fun formatSkillsForPrompt(
    skills: List<Skill>,
    readTool: SkillReadToolHint = SkillReadToolHint.READ,
): String {
    val visibleSkills = skills.filter { !it.disableModelInvocation }
    if (visibleSkills.isEmpty()) return ""

    val instructionLine = when (readTool) {
        SkillReadToolHint.READ -> "Use the read tool to load a skill's file when the task matches its description."
        SkillReadToolHint.BASH -> "Use bash to load a skill's file when the task matches its description."
        SkillReadToolHint.INDIRECT -> "Load a skill's file when the task matches its description."
    }

    return buildString {
        append("\n\nThe following skills provide specialized instructions for specific tasks.\n")
        append(instructionLine)
        append("\nResolve relative paths against the skill's directory (parent of SKILL.md). Use absolute paths in tool calls.\n\n")
        append("<available_skills>\n")
        for (skill in visibleSkills) {
            append("  <skill>\n")
            append("    <name>").append(escapeXmlText(skill.name)).append("</name>\n")
            append("    <description>").append(escapeXmlText(skill.description)).append("</description>\n")
            append("    <location>").append(escapeXmlText(skill.filePath)).append("</location>\n")
            append("  </skill>\n")
        }
        append("</available_skills>")
    }
}

/**
 * Formats [skills] for system prompt assembly according to [selectedTools] and [hiddenTools],
 * matching upstream omission when neither `read` nor `bash` is available.
 */
fun formatSkillsForSystemPrompt(
    skills: List<Skill>,
    selectedTools: List<String>,
    hiddenTools: List<String> = emptyList(),
): String {
    val declaredTools = selectedTools.filter { it !in hiddenTools }
    val readTool = when {
        "read" in declaredTools -> SkillReadToolHint.READ
        "bash" in declaredTools -> SkillReadToolHint.BASH
        "read" in selectedTools || "bash" in selectedTools -> SkillReadToolHint.INDIRECT
        else -> return ""
    }
    return formatSkillsForPrompt(skills, readTool).trim()
}

internal fun parseSkillFromText(
    filePath: String,
    baseDir: String,
    parentDirName: String,
    fileName: String,
    rawContent: String,
    sourceInfo: ResourceSourceInfo,
    settingSource: SettingSource?,
): Pair<Skill?, List<ResourceDiagnostic>> {
    val diagnostics = mutableListOf<ResourceDiagnostic>()
    val isDeclaredSkill = fileName == "SKILL.md"

    val doc = try {
        parseFrontmatter(rawContent)
    } catch (error: FrontmatterParseException) {
        if (isDeclaredSkill) {
            diagnostics += ResourceDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                message = error.message ?: "Failed to parse skill frontmatter.",
                path = filePath,
                source = settingSource,
            )
        }
        return null to diagnostics
    }

    val rawDescription = doc.string("description")
    val hasDescription = rawDescription != null && rawDescription.isNotBlank()
    if (!isDeclaredSkill && !hasDescription) {
        return null to diagnostics
    }

    if (!hasDescription) {
        diagnostics += ResourceDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            message = "Skill description is required.",
            path = filePath,
            source = settingSource,
        )
    } else if (rawDescription.length > MAX_SKILL_DESCRIPTION_LENGTH) {
        diagnostics += ResourceDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            message = "Skill description exceeds $MAX_SKILL_DESCRIPTION_LENGTH characters (${rawDescription.length}).",
            path = filePath,
            source = settingSource,
        )
    }

    val name = doc.string("name")?.takeIf { it.isNotEmpty() } ?: parentDirName
    for (error in validateSkillName(name)) {
        diagnostics += ResourceDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            message = error,
            path = filePath,
            source = settingSource,
        )
    }

    if (!hasDescription) {
        return null to diagnostics
    }

    val skill = Skill(
        name = name,
        description = rawDescription,
        filePath = filePath,
        baseDir = baseDir,
        sourceInfo = sourceInfo,
        disableModelInvocation = doc.boolean("disable-model-invocation") == true,
    )
    return skill to diagnostics
}

internal fun validateSkillName(name: String): List<String> {
    val errors = mutableListOf<String>()
    if (name.length > MAX_SKILL_NAME_LENGTH) {
        errors += "Skill name exceeds $MAX_SKILL_NAME_LENGTH characters (${name.length})."
    }
    if (!SKILL_NAME_REGEX.matches(name)) {
        errors += "Skill name '$name' contains invalid characters (must be lowercase a-z, 0-9, hyphens only)."
    }
    if (name.startsWith("-") || name.endsWith("-")) {
        errors += "Skill name '$name' must not start or end with a hyphen."
    }
    if ("--" in name) {
        errors += "Skill name '$name' must not contain consecutive hyphens."
    }
    return errors
}

private fun escapeXmlText(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}
