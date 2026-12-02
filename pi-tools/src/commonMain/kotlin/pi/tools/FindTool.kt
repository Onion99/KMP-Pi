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
 * Tool that finds files and directories inside the workspace matching a glob pattern.
 */
class FindTool(
    private val operations: WorkspaceSearchOperations,
    private val defaultLimit: Int = DEFAULT_FIND_LIMIT,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) : AgentTool {
    init {
        require(defaultLimit > 0) { "defaultLimit must be positive" }
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = "find",
        description = "Search for files by glob pattern in the workspace. Returns matching paths using '/' separators " +
            "relative to the search directory, respecting .gitignore and skipping .git. " +
            "Output is truncated to $defaultLimit results or ${formatSize(maxBytes.toLong())} (whichever is hit first).",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("pattern") {
                    put("type", "string")
                    put("description", "Glob pattern to match files, e.g. '*.kt', '**/*.json', or 'src/**/*.kt'")
                }
                putJsonObject("path") {
                    putJsonArray("type") {
                        add("string")
                        add("null")
                    }
                    put("description", "Directory to search in (default: workspace root)")
                }
                putJsonObject("limit") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 1)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Maximum number of results (default: $defaultLimit)")
                }
            }
            putJsonArray("required") { add("pattern") }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validateNonBlankSafeString(arguments, "pattern")?.let { return it }
        validateOptionalNonBlankSafeString(arguments, "path")?.let { return it }
        validateOptionalInt(arguments, "limit", minValue = 1)?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return findFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val pattern = (arguments.getValue("pattern") as JsonPrimitive).content
        val rawPath = optionalStringOrNull(arguments, "path") ?: "."
        val limit = optionalIntOrNull(arguments, "limit") ?: defaultLimit

        val result = try {
            operations.findFiles(rawPath, pattern, limit)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return findFailure(
                ToolErrorCode.EXECUTION_FAILED,
                failure.message ?: "Failed to search '$rawPath'",
                pattern = pattern,
            )
        }

        return when (result) {
            is FindFilesResult.Rejected -> findFailure(result.code, result.message, result.displayPath, pattern)
            is FindFilesResult.Found -> formatSuccess(result, pattern, limit)
        }
    }

    private fun formatSuccess(result: FindFilesResult.Found, pattern: String, limit: Int): ToolResult {
        if (result.paths.isEmpty()) {
            val details = FindToolDetails(path = result.displayPath, pattern = pattern, matchCount = 0)
            return ToolResult(
                content = listOf(ContentBlock.Text("No files found matching pattern")),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        val notices = buildList {
            if (result.limitReached) {
                add("[$limit results limit reached. Use limit=${doubledLimit(limit)} for more, or refine pattern]")
            }
        }
        val bounded = formatBoundedSearchOutput(result.paths.joinToString("\n"), maxLines, maxBytes, notices)
        val details = FindToolDetails(
            path = result.displayPath,
            pattern = pattern,
            matchCount = result.paths.size,
            resultLimitReached = limit.takeIf { result.limitReached },
            truncation = bounded.truncation,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(bounded.text)),
            details = toolDetailsJson.encodeToJsonElement(details),
        )
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("pattern", "path", "limit")
    }
}
