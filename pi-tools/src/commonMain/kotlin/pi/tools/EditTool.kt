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
 * Tool that edits an existing UTF-8 text file in the workspace by replacing a unique exact match.
 */
class EditTool(
    private val operations: WorkspaceWriteOperations,
    private val contextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
    private val maxDiffBytes: Int = DEFAULT_MAX_BYTES,
) : AgentTool {
    init {
        require(contextLines >= 0) { "contextLines must be non-negative" }
        require(maxDiffBytes > 0) { "maxDiffBytes must be positive" }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = "edit",
        description = "Edit a UTF-8 text file in the workspace by replacing exact text. " +
            "oldText must match uniquely (whitespace and newlines included). Use for targeted edits.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Path to the file to edit (relative to workspace or inside workspace)")
                }
                putJsonObject("oldText") {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Exact text to find and replace (must match uniquely)")
                }
                putJsonObject("newText") {
                    put("type", "string")
                    put("description", "New text to replace oldText with")
                }
            }
            putJsonArray("required") {
                add("path")
                add("oldText")
                add("newText")
            }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validatePathArgument(arguments)?.let { return it }
        validateRequiredString(arguments, "oldText")?.let { return it }
        val oldText = (arguments.getValue("oldText") as JsonPrimitive).content
        if (oldText.isEmpty()) return "Parameter 'oldText' must not be empty"
        validateRequiredString(arguments, "newText")?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return editFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val rawPath = (arguments.getValue("path") as JsonPrimitive).content
        val oldText = (arguments.getValue("oldText") as JsonPrimitive).content
        val newText = (arguments.getValue("newText") as JsonPrimitive).content

        val result = try {
            operations.editFile(rawPath) { currentContent, displayPath ->
                applyUniqueEdit(currentContent, displayPath, oldText, newText)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return editFailure(ToolErrorCode.EXECUTION_FAILED, failure.message ?: "Failed to edit '$rawPath'")
        }

        return when (result) {
            is EditFileResult.Rejected -> editFailure(result.code, result.message, result.displayPath)
            is EditFileResult.Committed -> {
                val details = EditToolDetails(
                    path = result.displayPath,
                    diff = result.diff,
                    firstChangedLine = result.firstChangedLine,
                    bytesWritten = result.bytesWritten,
                )
                ToolResult(
                    content = listOf(ContentBlock.Text("Successfully replaced text in ${result.displayPath}.")),
                    details = toolDetailsJson.encodeToJsonElement(details),
                )
            }
        }
    }

    private fun applyUniqueEdit(
        currentContent: String,
        displayPath: String,
        oldText: String,
        newText: String,
    ): EditTransformResult {
        val stripBom = currentContent.startsWith('\uFEFF') && !oldText.startsWith('\uFEFF')
        val body = if (stripBom) currentContent.substring(1) else currentContent

        val normalizedBody = body.replace("\r\n", "\n")
        val normalizedOld = oldText.replace("\r\n", "\n")
        val normalizedNew = newText.replace("\r\n", "\n")

        val firstMatch = normalizedBody.indexOf(normalizedOld)
        if (firstMatch < 0) {
            return EditTransformResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "Could not find the exact text in $displayPath. The old text must match exactly including all whitespace and newlines.",
            )
        }

        val secondMatch = normalizedBody.indexOf(normalizedOld, startIndex = firstMatch + 1)
        if (secondMatch >= 0) {
            val matchCount = countMatches(normalizedBody, normalizedOld, secondMatch)
            return EditTransformResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "Found $matchCount occurrences of the text in $displayPath. The text must be unique. Please provide more context to make it unique.",
            )
        }

        val updatedNormalized = buildString(normalizedBody.length - normalizedOld.length + normalizedNew.length) {
            append(normalizedBody, 0, firstMatch)
            append(normalizedNew)
            append(normalizedBody, firstMatch + normalizedOld.length, normalizedBody.length)
        }
        if (updatedNormalized == normalizedBody) {
            return EditTransformResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "No changes made to $displayPath. The replacement produced identical content.",
            )
        }

        val diffResult = computeEditDiff(
            displayPath = displayPath,
            oldContent = normalizedBody,
            newContent = updatedNormalized,
            matchStart = firstMatch,
            oldMatchLength = normalizedOld.length,
            newMatchLength = normalizedNew.length,
            contextLines = contextLines,
            maxDiffBytes = maxDiffBytes,
        )

        val restoredBody = if (body != normalizedBody) {
            val start = originalOffset(body, firstMatch)
            val end = originalOffset(body, normalizedOld.length, from = start)
            val lineEnding = lineEndingAt(body, start)
            body.replaceRange(start, end, normalizedNew.replace("\n", lineEnding))
        } else {
            updatedNormalized
        }
        val finalContent = if (stripBom) "\uFEFF$restoredBody" else restoredBody

        return EditTransformResult.Updated(
            newContent = finalContent,
            diff = diffResult.diff,
            firstChangedLine = diffResult.firstChangedLine,
        )
    }

    private fun countMatches(text: String, target: String, secondIndex: Int): Int {
        var count = 2
        var searchFrom = secondIndex + 1
        while (true) {
            val next = text.indexOf(target, startIndex = searchFrom)
            if (next < 0) return count
            count++
            searchFrom = next + 1
        }
    }

    private fun originalOffset(text: String, normalizedLength: Int, from: Int = 0): Int {
        var offset = from + normalizedLength
        var crlf = text.indexOf("\r\n", from)
        // Each CRLF before the boundary adds one character to the original offset.
        while (crlf >= 0 && crlf < offset) {
            offset++
            crlf = text.indexOf("\r\n", crlf + 2)
        }
        return offset
    }

    private fun lineEndingAt(text: String, offset: Int): String {
        val next = text.indexOf('\n', offset)
        val newline = if (next >= 0) next else text.lastIndexOf('\n', offset)
        return if (newline > 0 && text[newline - 1] == '\r') "\r\n" else "\n"
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("path", "oldText", "newText")
    }
}
