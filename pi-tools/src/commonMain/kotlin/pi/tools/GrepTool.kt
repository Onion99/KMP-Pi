package pi.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentTool
import pi.agent.core.ToolContext
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.ToolDefinition

/**
 * Tool that searches UTF-8 text files inside the workspace for regex or literal line matches.
 */
class GrepTool(
    private val operations: WorkspaceSearchOperations,
    private val defaultLimit: Int = DEFAULT_GREP_LIMIT,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxLineChars: Int = MAX_GREP_LINE_CHARS,
) : AgentTool {
    init {
        require(defaultLimit > 0) { "defaultLimit must be positive" }
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(maxLineChars > 0) { "maxLineChars must be positive" }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = "grep",
        description = "Search file contents for a pattern (regex by default, or literal string when literal=true). " +
            "Returns matching lines with file paths and 1-based line numbers, respecting .gitignore and skipping .git " +
            "and binary files. Output is truncated to $defaultLimit matches or ${formatSize(maxBytes.toLong())} " +
            "(whichever is hit first). Lines longer than $maxLineChars characters are truncated.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("pattern") {
                    put("type", "string")
                    put("description", "Search pattern (regex or literal string)")
                }
                putJsonObject("path") {
                    putJsonArray("type") {
                        add("string")
                        add("null")
                    }
                    put("description", "Directory or file to search (default: workspace root)")
                }
                putJsonObject("glob") {
                    putJsonArray("type") {
                        add("string")
                        add("null")
                    }
                    put("description", "Filter files by glob pattern, e.g. '*.kt' or '**/*.md'")
                }
                putJsonObject("ignoreCase") {
                    putJsonArray("type") {
                        add("boolean")
                        add("null")
                    }
                    put("description", "Case-insensitive search (default: false)")
                }
                putJsonObject("literal") {
                    putJsonArray("type") {
                        add("boolean")
                        add("null")
                    }
                    put("description", "Treat pattern as literal string instead of regex (default: false)")
                }
                putJsonObject("context") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 0)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Number of lines to show before and after each match (default: 0)")
                }
                putJsonObject("limit") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 1)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Maximum number of matches to return (default: $defaultLimit)")
                }
            }
            putJsonArray("required") { add("pattern") }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validateRequiredNonEmptySafeString(arguments, "pattern")?.let { return it }
        validateOptionalNonBlankSafeString(arguments, "path")?.let { return it }
        validateOptionalNonBlankSafeString(arguments, "glob")?.let { return it }
        validateOptionalBoolean(arguments, "ignoreCase")?.let { return it }
        validateOptionalBoolean(arguments, "literal")?.let { return it }
        validateOptionalInt(arguments, "context", minValue = 0)?.let { return it }
        validateOptionalInt(arguments, "limit", minValue = 1)?.let { return it }

        val pattern = (arguments.getValue("pattern") as JsonPrimitive).content
        val ignoreCase = optionalBooleanOrNull(arguments, "ignoreCase") ?: false
        val literal = optionalBooleanOrNull(arguments, "literal") ?: false
        if (!literal) {
            val compiled = compileGrepRegex(pattern, ignoreCase = ignoreCase, literal = false)
            if (compiled is GrepRegexResult.Invalid) return compiled.message
        }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return grepFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val pattern = (arguments.getValue("pattern") as JsonPrimitive).content
        val rawPath = optionalStringOrNull(arguments, "path") ?: "."
        val glob = optionalStringOrNull(arguments, "glob")
        val ignoreCase = optionalBooleanOrNull(arguments, "ignoreCase") ?: false
        val literal = optionalBooleanOrNull(arguments, "literal") ?: false
        val contextLines = optionalIntOrNull(arguments, "context") ?: 0
        val limit = optionalIntOrNull(arguments, "limit") ?: defaultLimit

        val query = GrepQuery(
            pattern = pattern,
            path = rawPath,
            glob = glob,
            ignoreCase = ignoreCase,
            literal = literal,
            contextLines = contextLines,
            limit = limit,
            maxLineChars = maxLineChars,
        )

        val result = try {
            operations.grepFiles(query)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return grepFailure(
                ToolErrorCode.EXECUTION_FAILED,
                failure.message ?: "Failed to grep '$rawPath'",
                pattern = pattern,
            )
        }

        return when (result) {
            is GrepResult.Rejected -> grepFailure(result.code, result.message, result.displayPath, pattern)
            is GrepResult.Matched -> formatSuccess(result, pattern, limit)
        }
    }

    private fun formatSuccess(result: GrepResult.Matched, pattern: String, limit: Int): ToolResult {
        if (result.matchCount == 0 || result.lines.isEmpty()) {
            val details = GrepToolDetails(path = result.displayPath, pattern = pattern, matchCount = 0)
            return ToolResult(
                content = listOf(ContentBlock.Text("No matches found")),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        var anyLineTruncated = result.linesTruncated
        val rawText = result.lines.joinToString("\n") { line ->
            val truncated = truncateGrepLine(line.text, maxLineChars)
            if (truncated.truncated) anyLineTruncated = true
            val separator = if (line.isMatch) ":" else "-"
            "${line.filePath}$separator${line.lineNumber}$separator ${truncated.text}"
        }
        val notices = buildList {
            if (result.limitReached) {
                add("[$limit matches limit reached. Use limit=${doubledLimit(limit)} for more, or refine pattern]")
            }
            if (anyLineTruncated) {
                add("[Some lines truncated to $maxLineChars chars. Use read tool to view full lines]")
            }
        }
        val bounded = formatBoundedSearchOutput(rawText, maxLines, maxBytes, notices)
        val details = GrepToolDetails(
            path = result.displayPath,
            pattern = pattern,
            matchCount = result.matchCount,
            matchLimitReached = limit.takeIf { result.limitReached },
            linesTruncated = true.takeIf { anyLineTruncated },
            truncation = bounded.truncation,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(bounded.text)),
            details = toolDetailsJson.encodeToJsonElement(details),
        )
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("pattern", "path", "glob", "ignoreCase", "literal", "context", "limit")
    }
}
