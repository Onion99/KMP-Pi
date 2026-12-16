package dev.pi.ai.util

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.Tool
import dev.pi.ai.model.ToolCall
import dev.pi.schema.CompileOptions
import dev.pi.schema.ParseResult
import dev.pi.schema.StandardFormats
import dev.pi.schema.UnresolvedRefPolicy
import dev.pi.schema.compileSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

private fun formatValidationPath(pointer: String): String {
    if (pointer.isEmpty()) return "root"
    return pointer
        .removePrefix("/")
        .split('/')
        .joinToString(".") { segment ->
            segment.replace("~1", "/").replace("~0", "~")
        }
}

/**
 * Finds a tool by name and validates [toolCall] arguments against its JSON Schema.
 */
public fun validateToolCall(tools: List<Tool>, toolCall: ToolCall): JsonObject {
    val tool = tools.firstOrNull { it.name == toolCall.name }
        ?: throw IllegalArgumentException("""Tool "${toolCall.name}" not found""")
    return validateToolArguments(tool, toolCall)
}

/**
 * Validates and coerces tool-call arguments against [tool.parameters].
 * Mirrors TS `@earendil-works/pi-ai` `validateToolArguments`.
 */
public fun validateToolArguments(tool: Tool, toolCall: ToolCall): JsonObject {
    if (toolCall.argumentsError != null) {
        throw IllegalArgumentException("""Invalid arguments for tool "${toolCall.name}": ${toolCall.argumentsError}""")
    }
    val validator = compileSchema(
        schema = tool.parameters,
        options = CompileOptions(
            coerce = true,
            unresolvedRefs = UnresolvedRefPolicy.REJECT,
            formats = StandardFormats.all,
        ),
    )
    return when (val result = validator.parse(toolCall.arguments)) {
        is ParseResult.Ok -> (result.value as? JsonObject) ?: toolCall.arguments
        is ParseResult.Err -> {
            val formattedErrors = result.errors.joinToString("\n") { err ->
                "  - ${formatValidationPath(err.path)}: ${err.message}"
            }
            val rawArgs = PiAiJson.encodeToString(toolCall.arguments)
            throw IllegalArgumentException(
                "Validation failed for tool \"${toolCall.name}\":\n$formattedErrors\n\nReceived arguments:\n$rawArgs",
            )
        }
    }
}
