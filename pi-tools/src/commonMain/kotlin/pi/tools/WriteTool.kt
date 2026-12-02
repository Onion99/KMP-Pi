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
 * Tool that creates or atomically overwrites a UTF-8 text file in the workspace.
 */
class WriteTool(
    private val operations: WorkspaceWriteOperations,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "write",
        description = "Write UTF-8 text content to a file in the workspace. " +
            "Creates the file and missing parent directories if needed, or atomically overwrites an existing regular file.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Path to the file to write (relative to workspace or inside workspace)")
                }
                putJsonObject("content") {
                    put("type", "string")
                    put("description", "Full UTF-8 text content to write to the file")
                }
            }
            putJsonArray("required") {
                add("path")
                add("content")
            }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validatePathArgument(arguments)?.let { return it }
        validateRequiredString(arguments, "content")?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return writeFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val rawPath = (arguments.getValue("path") as JsonPrimitive).content
        val content = (arguments.getValue("content") as JsonPrimitive).content

        val result = try {
            operations.writeFile(rawPath, content)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return writeFailure(ToolErrorCode.EXECUTION_FAILED, failure.message ?: "Failed to write '$rawPath'")
        }

        return when (result) {
            is WriteFileResult.Rejected -> writeFailure(result.code, result.message, result.displayPath)
            is WriteFileResult.Committed -> {
                val action = if (result.created) "Created" else "Successfully wrote"
                val message = "$action ${result.bytesWritten} bytes to ${result.displayPath}"
                val details = WriteToolDetails(
                    path = result.displayPath,
                    bytesWritten = result.bytesWritten,
                    created = result.created,
                )
                ToolResult(
                    content = listOf(ContentBlock.Text(message)),
                    details = toolDetailsJson.encodeToJsonElement(details),
                )
            }
        }
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("path", "content")
    }
}
