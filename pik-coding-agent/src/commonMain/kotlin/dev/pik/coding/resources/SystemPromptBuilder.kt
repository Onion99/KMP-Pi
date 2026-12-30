package dev.pik.coding.resources

import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.Tool
import dev.pik.coding.tools.builtInToolGuidelines
import dev.pik.coding.tools.builtInToolSnippets

public data class BuildSystemPromptOptions(
    val cwd: String,
    val customPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val selectedTools: List<String> = listOf("read", "bash", "edit", "write"),
    val toolSnippets: Map<String, String> = builtInToolSnippets,
    val toolGuidelines: Map<String, List<String>> = builtInToolGuidelines,
    val promptGuidelines: List<String> = emptyList(),
    val contextFiles: List<ContextFile> = emptyList(),
    val skills: List<Skill> = emptyList(),
    val customSections: Map<String, String> = emptyMap(),
)

/**
 * Builds structured system prompt sections matching TS Pi (`preamble`, `<tools>`, `<rules>`,
 * `<addendum>`, `<project_context>`, `<skills>`, `<cwd>`).
 */
public fun buildSystemPromptSections(options: BuildSystemPromptOptions): Map<String, String> {
    val raw = LinkedHashMap<String, String>()
    if (!options.customPrompt.isNullOrBlank()) {
        raw["preamble"] = options.customPrompt.trim()
    } else {
        raw["preamble"] =
            "You are a coding assistant running inside pik, a coding agent harness. Help users inspect files, run commands, and modify code."
        val visibleTools = options.selectedTools.filter { it in options.toolSnippets }
        val toolsText = if (visibleTools.isEmpty()) "(none)" else {
            visibleTools.joinToString("\n") { "- $it: ${options.toolSnippets[it]}" }
        }
        raw["tools"] = "$toolsText\n\nAdditional tools may be available."
        raw["rules"] = buildRules(options.selectedTools, options.toolGuidelines, options.promptGuidelines)
    }

    val addendum = options.appendSystemPrompt.filter { it.isNotBlank() }.joinToString("\n\n")
    if (addendum.isNotEmpty()) raw["addendum"] = addendum

    if (options.contextFiles.isNotEmpty()) {
        raw["project_context"] = buildString {
            appendLine("Project-specific instructions and guidelines:")
            for (file in options.contextFiles) {
                appendLine()
                appendLine("""<project_instructions path="${escapeXmlAttr(file.path.replace('\\', '/'))}">""")
                appendLine(file.content)
                appendLine("</project_instructions>")
            }
        }.trim()
    }

    val readerTool = when {
        "read" in options.selectedTools -> "read"
        "bash" in options.selectedTools -> "bash"
        "powershell" in options.selectedTools -> "powershell"
        else -> null
    }
    if (readerTool != null && options.skills.isNotEmpty()) {
        val formatted = formatSkillsForPrompt(options.skills, readerTool)
        if (formatted.isNotEmpty()) raw["skills"] = formatted
    }

    raw["cwd"] = options.cwd.replace('\\', '/')
    options.customSections.forEach { (k, v) ->
        if (v.isNotBlank() && SAFE_SECTION_NAME_REGEX.matches(k) && k !in RESERVED_CORE_SECTIONS) {
            raw[k] = v
        }
    }

    val sections = LinkedHashMap<String, String>()
    sections["preamble"] = raw["preamble"].orEmpty()
    for ((k, v) in raw) {
        if (k != "preamble") {
            sections[k] = "<$k>\n$v\n</$k>"
        }
    }
    return sections
}

private val SAFE_SECTION_NAME_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_-]*$")
private val RESERVED_CORE_SECTIONS = setOf("preamble", "tools", "rules", "cwd")

private fun escapeXmlAttr(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '"' -> append("&quot;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}

public fun buildInitialSystemMessage(
    options: BuildSystemPromptOptions,
    tools: List<Tool>,
): SystemMessage = SystemMessage(
    content = emptyList(),
    sections = buildSystemPromptSections(options),
    toolsAdded = tools.takeIf { it.isNotEmpty() },
    timestamp = 0L,
)

private fun buildRules(
    selectedTools: List<String>,
    toolGuidelines: Map<String, List<String>>,
    promptGuidelines: List<String>,
): String {
    val rules = LinkedHashSet<String>()
    val shellTool = when {
        "bash" in selectedTools -> "bash"
        "powershell" in selectedTools -> "powershell"
        else -> null
    }
    if (shellTool != null && "grep" !in selectedTools && "find" !in selectedTools && "ls" !in selectedTools) {
        rules += "Use $shellTool for file operations like listing, searching, and finding files."
    }
    for (name in selectedTools) {
        toolGuidelines[name]?.forEach { r -> if (r.isNotBlank()) rules += r.trim() }
    }
    promptGuidelines.forEach { r -> if (r.isNotBlank()) rules += r.trim() }
    rules += "Be concise in your responses."
    rules += "Show file paths clearly when working with files."
    return rules.joinToString("\n") { "- $it" }
}
