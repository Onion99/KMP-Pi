package pi.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelFailure
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage

internal fun JsonObject.toPiMessage(): Message = when (val role = piString("role")) {
    "user" -> Message.User(textContent())
    "assistant" -> assistantMessage()
    "toolResult" -> Message.ToolResult(
        toolCallId = nonBlankPiString("toolCallId"),
        toolName = nonBlankPiString("toolName"),
        content = contentBlocks().map { it.textBlock() },
        details = this["details"],
        failure = if (piBoolean("isError")) ToolFailure(ToolFailure.Kind.EXECUTION, "Pi recorded a tool error.") else null,
        durationMs = nonNegativePiLong("durationMs"),
    )
    else -> invalidPiRecord("Unsupported Pi message role ${JsonPrimitive(role)}.")
}

internal class PiSystemPrompt(private val content: List<String>, private val sections: Map<String, String>) {
    fun render(): Message.System = Message.System((content + sections.values).filter(String::isNotEmpty).joinToString("\n\n"))

    fun update(text: String, patch: JsonObject): PiSystemPrompt = PiSystemPrompt(
        if (text.isEmpty()) content else content + text,
        LinkedHashMap(sections).apply {
            for ((name, value) in patch) {
                if (value == JsonNull) remove(name) else put(name, value.piText("system section"))
            }
        },
    )
}

internal fun JsonObject.toPiSystemPrompt(previous: PiSystemPrompt?): PiSystemPrompt? {
    val sections = this["sections"]?.let { it as? JsonObject ?: invalidPiRecord("Expected a system sections object.") }
    val text = textContent()
    if (text.isEmpty() && sections.isNullOrEmpty()) return previous
    return (previous ?: PiSystemPrompt(emptyList(), emptyMap())).update(text, sections ?: JsonObject(emptyMap()))
}

private fun JsonObject.assistantMessage(): Message.Assistant {
    val stop = when (val reason = piString("stopReason")) {
        "stop" -> StopReason.Stop
        "toolUse" -> StopReason.ToolUse
        "length" -> StopReason.Length
        "aborted" -> StopReason.Aborted
        "error" -> StopReason.Error(ModelFailure.Provider(
            this["errorMessage"]?.piText("errorMessage") ?: "Pi recorded a model error.",
        ))
        else -> invalidPiRecord("Unsupported Pi stop reason ${JsonPrimitive(reason)}.")
    }
    val content = contentBlocks().map { block ->
        when (val type = block.piString("type")) {
            "text" -> ContentBlock.Text(block.piString("text"))
            "thinking" -> ContentBlock.Thinking(block.piString("thinking"))
            "toolCall" -> block.toolCall()
            else -> invalidPiRecord("Unsupported Pi assistant content block ${JsonPrimitive(type)}.")
        }
    }
    val hasCalls = content.any { it is ContentBlock.ToolCall }
    if (stop == StopReason.ToolUse && !hasCalls) invalidPiRecord("A tool-use reply requires a tool call.")
    if (stop == StopReason.Length && hasCalls) invalidPiRecord("Unsupported Pi length-stopped reply with tool calls.")
    val usage = this["usage"]?.let { value ->
        val tokens = value as? JsonObject ?: invalidPiRecord("Expected a usage object.")
        Usage(
            inputTokens = tokens.nonNegativePiLong("input"),
            outputTokens = tokens.nonNegativePiLong("output"),
            cacheReadTokens = tokens.nonNegativePiLong("cacheRead"),
            cacheWriteTokens = tokens.nonNegativePiLong("cacheWrite"),
            totalTokens = tokens.nonNegativePiLong("totalTokens"),
        )
    }
    return Message.Assistant(content, stop, usage)
}

private fun JsonObject.toolCall(): ContentBlock.ToolCall {
    if ("namespace" in this) invalidPiRecord("Unsupported Pi namespaced tool call.")
    val arguments = this["arguments"] as? JsonObject ?: invalidPiRecord("Expected a tool arguments object.")
    return ContentBlock.ToolCall(nonBlankPiString("id"), nonBlankPiString("name"), arguments)
}

internal fun JsonObject.textContent(): String = when (val value = this["content"]) {
    is JsonPrimitive -> value.piText("content")
    else -> contentBlocks().joinToString("\n") { it.textBlock().text }
}

private fun JsonObject.contentBlocks(): List<JsonObject> {
    val blocks = this["content"] as? JsonArray ?: invalidPiRecord("Expected an array of content blocks.")
    return blocks.map { it as? JsonObject ?: invalidPiRecord("Expected a content block object.") }
}

private fun JsonObject.textBlock(): ContentBlock.Text {
    val type = piString("type")
    if (type != "text") invalidPiRecord("Unsupported Pi text content block ${JsonPrimitive(type)}.")
    return ContentBlock.Text(piString("text"))
}

internal fun JsonObject.nonNegativePiLong(name: String): Long? = get(name)?.let { value ->
    (value as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull?.takeIf { it >= 0 }
        ?: invalidPiRecord("Expected a non-negative integer for '$name'.")
}

internal fun JsonObject.piBoolean(name: String): Boolean =
    (this[name] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
        ?: invalidPiRecord("Expected a boolean for '$name'.")

internal fun JsonObject.piString(name: String): String = get(name).piText(name)

internal fun JsonObject.nonBlankPiString(name: String): String =
    piString(name).takeIf(String::isNotBlank) ?: invalidPiRecord("Expected a non-blank '$name'.")

private fun JsonElement?.piText(name: String): String =
    (this as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: invalidPiRecord("Expected a string for '$name'.")

internal class InvalidPiRecord(reason: String) : IllegalArgumentException(reason)

internal fun invalidPiRecord(reason: String): Nothing = throw InvalidPiRecord(reason)
