package pi.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val jsonNumber = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

/** Checks scalar literals in a parsed object, including values the JSON tree can store without quotes. */
fun JsonObject.hasValidJsonLiterals(): Boolean = (this as JsonElement).hasValidJsonLiterals()

/** Checks a structured value, including primitive and array tool-result details. */
fun JsonElement.hasValidJsonLiterals(): Boolean {
    val pending = ArrayDeque<JsonElement>()
    pending.add(this)
    while (pending.isNotEmpty()) {
        when (val element = pending.removeLast()) {
            is JsonObject -> pending.addAll(element.values)
            is JsonArray -> pending.addAll(element)
            JsonNull -> Unit
            is JsonPrimitive -> {
                val literal = element.content
                if (!element.isString && literal != "true" && literal != "false" && !jsonNumber.matches(literal)) {
                    return false
                }
            }
        }
    }
    return true
}
