package dev.pik.ai.util

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.SchemaValidator
import dev.pik.schema.StandardFormats
import dev.pik.schema.UnresolvedRefPolicy
import dev.pik.schema.compileSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

private const val MAX_CACHED_TOOL_VALIDATORS: Int = 256

private val defaultToolCompileOptions = CompileOptions(
    coerce = true,
    unresolvedRefs = UnresolvedRefPolicy.REJECT,
    formats = StandardFormats.all,
)

private val identityToolValidators: IdentityCache<JsonObject, SchemaValidator> =
    IdentityCache(MAX_CACHED_TOOL_VALIDATORS)

private class PrehashedJsonObject(
    val schema: JsonObject,
    val cachedHash: Int = schema.hashCode(),
) {
    override fun hashCode(): Int = cachedHash
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrehashedJsonObject) return false
        return cachedHash == other.cachedHash && (schema === other.schema || schema == other.schema)
    }
}

private val toolValidatorCacheLock: PikLock = createPikLock()
private val cachedToolValidators: LinkedHashMap<PrehashedJsonObject, SchemaValidator> =
    LinkedHashMap(MAX_CACHED_TOOL_VALIDATORS + 16)

private fun getOrCompileToolValidator(schema: JsonObject): SchemaValidator {
    // O(1) reference-identity fast path avoids recursive structural JsonObject hash/equals on every tool call
    identityToolValidators.get(schema)?.let { return it }

    val key = PrehashedJsonObject(schema)
    val cached = toolValidatorCacheLock.withLock {
        cachedToolValidators.remove(key)?.also { existing ->
            // Promote to MRU position in O(1) with prehashed key
            cachedToolValidators[key] = existing
        }
    }
    if (cached != null) {
        identityToolValidators.put(schema, cached)
        return cached
    }

    val compiled = compileSchema(schema = schema, options = defaultToolCompileOptions)
    val winner = toolValidatorCacheLock.withLock {
        val existing = cachedToolValidators.remove(key)
        if (existing != null) {
            cachedToolValidators[key] = existing
            existing
        } else {
            if (cachedToolValidators.size >= MAX_CACHED_TOOL_VALIDATORS) {
                val iter = cachedToolValidators.entries.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                }
            }
            cachedToolValidators[key] = compiled
            compiled
        }
    }
    identityToolValidators.put(schema, winner)
    return winner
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
 * Mirrors TS `@earendil-works/pik-ai` `validateToolArguments`.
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
            val rawArgs = truncateReceivedArgumentsForError(PikAiJson.encodeToString(toolCall.arguments))
            throw IllegalArgumentException(
                "Validation failed for tool \"${toolCall.name}\":\n$formattedErrors\n\nReceived arguments:\n$rawArgs",
            )
        }
    }
}
