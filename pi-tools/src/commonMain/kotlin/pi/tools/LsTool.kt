package pi.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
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
 * Tool that lists files and subdirectories inside a workspace directory.
 */
class LsTool(
    private val operations: WorkspaceSearchOperations,
    private val defaultLimit: Int = DEFAULT_LS_LIMIT,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) : AgentTool {
    init {
        require(defaultLimit > 0) { "defaultLimit must be positive" }
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = "ls",
        description = "List directory contents in the workspace. Returns entries sorted alphabetically, " +
            "with '/' suffix for directories. Includes dotfiles. " +
            "Output is truncated to $defaultLimit entries or ${formatSize(maxBytes.toLong())} (whichever is hit first).",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    putJsonArray("type") {
                        add("string")
                        add("null")
                    }
                    put("description", "Directory to list (default: workspace root)")
                }
                putJsonObject("limit") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 1)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Maximum number of entries to return (default: $defaultLimit)")
                }
            }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validateOptionalNonBlankSafeString(arguments, "path")?.let { return it }
        validateOptionalInt(arguments, "limit", minValue = 1)?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return lsFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val rawPath = optionalStringOrNull(arguments, "path") ?: "."
        val limit = optionalIntOrNull(arguments, "limit") ?: defaultLimit

        val result = try {
            operations.listDirectory(rawPath, limit)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return lsFailure(ToolErrorCode.EXECUTION_FAILED, failure.message ?: "Failed to list '$rawPath'")
        }

        return when (result) {
            is ListDirectoryResult.Rejected -> lsFailure(result.code, result.message, result.displayPath)
            is ListDirectoryResult.Listed -> formatSuccess(result, limit)
        }
    }

    private fun formatSuccess(result: ListDirectoryResult.Listed, limit: Int): ToolResult {
        if (result.entries.isEmpty()) {
            val details = LsToolDetails(path = result.displayPath, entryCount = 0)
            return ToolResult(
                content = listOf(ContentBlock.Text("(empty directory)")),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        val sorted = result.entries.sortedWith(
            compareBy<WorkspaceDirectoryEntry> { it.name.lowercase() }.thenBy { it.name },
        )
        val rawText = sorted.joinToString("\n") { entry ->
            if (entry.isDirectory) "${entry.name}/" else entry.name
        }
        val notices = buildList {
            if (result.hasMore) {
                add("[$limit entries limit reached. Use limit=${doubledLimit(limit)} for more]")
            }
        }
        val bounded = formatBoundedSearchOutput(rawText, maxLines, maxBytes, notices)
        val details = LsToolDetails(
            path = result.displayPath,
            entryCount = sorted.size,
            entryLimitReached = limit.takeIf { result.hasMore },
            truncation = bounded.truncation,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(bounded.text)),
            details = toolDetailsJson.encodeToJsonElement(details),
        )
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("path", "limit")
    }
}
