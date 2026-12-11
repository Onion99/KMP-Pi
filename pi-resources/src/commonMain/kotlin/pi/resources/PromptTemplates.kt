package pi.resources

private const val MAX_FALLBACK_DESCRIPTION_CHARS = 60
private val PROMPT_COMMAND_REGEX = Regex("^/([^\\s]+)(?:\\s+([\\s\\S]*))?$")
private val TEMPLATE_PLACEHOLDER_REGEX = Regex(
    "\\$\\{(\\d+|ARGUMENTS|@):-([^}]*)\\}|\\$\\{@:(\\d+)(?::(\\d+))?\\}|\\$(ARGUMENTS|@|\\d+)",
)

/** Prompt template loaded from a Markdown file and exposed as a `/<name>` command. */
data class PromptTemplate(
    val name: String,
    val description: String,
    val argumentHint: String? = null,
    val content: String,
    val filePath: String,
    val sourceInfo: ResourceSourceInfo,
)

data class LoadPromptTemplatesResult(
    val prompts: List<PromptTemplate>,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

/**
 * Parses bash-style quoted command arguments, opening quotes only at token starts
 * and keeping unclosed quotes and unrelated backslashes literal.
 */
fun parseCommandArgs(argsString: String): List<String> {
    val args = mutableListOf<String>()
    val current = StringBuilder()
    var hasToken = false
    var inQuote: Char? = null
    var quoteStart = 0

    var i = 0
    while (i < argsString.length) {
        val ch = argsString[i]
        if (inQuote != null) {
            if (ch == '\\' && i + 1 < argsString.length && argsString[i + 1] == inQuote) {
                current.append(inQuote)
                i += 2
                if (i >= argsString.length) {
                    inQuote = null
                    current.clear()
                    current.append(argsString[quoteStart])
                    i = quoteStart + 1
                }
                continue
            } else if (ch == inQuote) {
                inQuote = null
            } else {
                current.append(ch)
            }
        } else if ((ch == '"' || ch == '\'') && !hasToken) {
            inQuote = ch
            quoteStart = i
            hasToken = true
        } else if (ch.isWhitespace()) {
            if (hasToken) {
                args += current.toString()
                current.clear()
                hasToken = false
            }
        } else {
            current.append(ch)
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

    if (hasToken) {
        args += current.toString()
    }
    return args
}

/**
 * Substitutes positional (`$1`), wildcard (`$ARGUMENTS`, `$@`), default (`${N:-default}`,
 * `${@:-default}`), and slice (`${@:N}`, `${@:N:L}`) placeholders in a single non-recursive pass.
 */
fun substituteArgs(content: String, args: List<String>): String {
    val allArgs = args.joinToString(" ")
    return TEMPLATE_PLACEHOLDER_REGEX.replace(content) { match ->
        val defaultTarget = match.groupValues[1]
        if (defaultTarget.isNotEmpty()) {
            val defaultValue = match.groupValues[2]
            val value = if (defaultTarget == "@" || defaultTarget == "ARGUMENTS") {
                allArgs
            } else {
                val index = defaultTarget.toIntOrNull()?.minus(1) ?: -1
                if (index in args.indices) args[index] else ""
            }
            return@replace value.ifEmpty { defaultValue }
        }

        val sliceStartRaw = match.groupValues[3]
        if (sliceStartRaw.isNotEmpty()) {
            val rawStart = sliceStartRaw.toIntOrNull() ?: 1
            val start = (rawStart - 1).coerceAtLeast(0)
            if (start >= args.size) return@replace ""

            val sliceLengthRaw = match.groupValues[4]
            return@replace if (sliceLengthRaw.isNotEmpty()) {
                val length = sliceLengthRaw.toIntOrNull() ?: 0
                if (length <= 0) "" else args.subList(start, minOf(args.size, start + length)).joinToString(" ")
            } else {
                args.subList(start, args.size).joinToString(" ")
            }
        }

        val simple = match.groupValues[5]
        if (simple == "ARGUMENTS" || simple == "@") {
            return@replace allArgs
        }
        val index = simple.toIntOrNull()?.minus(1) ?: -1
        if (index in args.indices) args[index] else ""
    }
}

/** Expands `/<name> [args]` if [text] matches a template in [templates], otherwise returns [text]. */
fun expandPromptTemplate(text: String, templates: List<PromptTemplate>): String =
    matchAndExpandPromptTemplate(text, templates)?.second ?: text

internal fun matchAndExpandPromptTemplate(
    text: String,
    templates: List<PromptTemplate>,
): Pair<PromptTemplate, String>? {
    if (!text.startsWith("/")) return null
    val match = PROMPT_COMMAND_REGEX.matchEntire(text) ?: return null
    val templateName = match.groupValues[1]
    val argsString = match.groupValues[2]
    val template = templates.firstOrNull { it.name == templateName } ?: return null
    val args = parseCommandArgs(argsString)
    return template to substituteArgs(template.content, args)
}

internal fun parsePromptTemplateFromText(
    filePath: String,
    fileName: String,
    rawContent: String,
    sourceInfo: ResourceSourceInfo,
    settingSource: SettingSource?,
): Pair<PromptTemplate?, List<ResourceDiagnostic>> {
    val doc = try {
        parseFrontmatter(rawContent)
    } catch (error: FrontmatterParseException) {
        return null to listOf(
            ResourceDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                message = error.message ?: "Failed to parse prompt template frontmatter.",
                path = filePath,
                source = settingSource,
            ),
        )
    }

    val name = fileName.removeSuffix(".md")
    val frontmatterDescription = doc.string("description")
    val description = if (!frontmatterDescription.isNullOrEmpty()) {
        frontmatterDescription
    } else {
        val firstLine = doc.body.lineSequence().firstOrNull { it.trim().isNotEmpty() }
        if (firstLine != null) {
            if (firstLine.length > MAX_FALLBACK_DESCRIPTION_CHARS) {
                firstLine.substring(0, MAX_FALLBACK_DESCRIPTION_CHARS) + "..."
            } else {
                firstLine
            }
        } else {
            ""
        }
    }

    val argumentHint = doc.string("argument-hint")?.takeIf { it.isNotEmpty() }
    val template = PromptTemplate(
        name = name,
        description = description,
        argumentHint = argumentHint,
        content = doc.body,
        filePath = filePath,
        sourceInfo = sourceInfo,
    )
    return template to emptyList()
}
