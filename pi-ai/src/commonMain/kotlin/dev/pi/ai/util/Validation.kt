package dev.pi.ai.util

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.Tool
import dev.pi.ai.model.ToolCall
import dev.pi.schema.CompileOptions
import dev.pi.schema.ParseResult
import dev.pi.schema.SchemaValidator
import dev.pi.schema.StandardFormats
import dev.pi.schema.UnresolvedRefPolicy
import dev.pi.schema.compileSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

private const val MAX_CACHED_TOOL_VALIDATORS: Int = 256

private val defaultToolCompileOptions = CompileOptions(
    coerce = true,
    unresolvedRefs = UnresolvedRefPolicy.REJECT,
    formats = StandardFormats.all,
)

@Volatile
private var cachedToolValidators: Map<JsonObject, SchemaValidator> = emptyMap()

private fun getOrCompileToolValidator(schema: JsonObject): SchemaValidator {
    val current = cachedToolValidators
    current[schema]?.let { return it }
    val compiled = compileSchema(schema = schema, options = defaultToolCompileOptions)
    val next = if (current.size >= MAX_CACHED_TOOL_VALIDATORS) {
        HashMap<JsonObject, SchemaValidator>(32).apply { put(schema, compiled) }
    } else {
        HashMap<JsonObject, SchemaValidator>(current.size + 4).apply {
            putAll(current)
            put(schema, compiled)
        }
    }
    cachedToolValidators = next
    return compiled
}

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
    val validator = getOrCompileToolValidator(tool.parameters)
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
