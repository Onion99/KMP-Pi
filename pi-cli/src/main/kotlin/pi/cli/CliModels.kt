package pi.cli

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.text.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import pi.ai.ModelId
import pi.provider.http.OpenAiChatModel
import pi.session.ContextBudget

internal data class CliModelOptions(val model: OpenAiChatModel, val compactionBudget: ContextBudget?)

internal fun loadRpcModels(path: String, cwd: String, provider: String, initialModelId: String): List<CliModelOptions> {
    val value = try {
        Files.readString(Path.of(cwd).resolve(path), Charsets.UTF_8)
    } catch (_: InvalidPathException) {
        throw UsageError("--rpc-models requires a readable UTF-8 JSON file.")
    } catch (_: IOException) {
        throw UsageError("--rpc-models requires a readable UTF-8 JSON file.")
    } catch (_: SecurityException) {
        throw UsageError("--rpc-models requires a readable UTF-8 JSON file.")
    }
    val error = "--rpc-models requires a non-empty JSON array of unique models with id, maxOutputTokens, and optional contextWindow."
    val models = try {
        Json.parseToJsonElement(value) as? JsonArray
    } catch (_: SerializationException) {
        null
    } ?: throw UsageError(error)
    if (models.isEmpty()) throw UsageError(error)
    val ids = mutableSetOf(initialModelId)
    return models.map { element ->
        val fields = element as? JsonObject ?: throw UsageError(error)
        if (fields.keys.any { it !in setOf("id", "maxOutputTokens", "contextWindow") }) throw UsageError(error)
        val id = (fields["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: throw UsageError(error)
        try {
            id.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw UsageError(error)
        }
        if (!ids.add(id)) throw UsageError(error)
        val output = fields.positiveInt("maxOutputTokens") ?: throw UsageError(error)
        val window = if ("contextWindow" in fields) {
            fields.positiveInt("contextWindow")?.takeIf { it > output } ?: throw UsageError(error)
        } else null
        CliModelOptions(
            OpenAiChatModel(ModelId(provider, id), window ?: output, output),
            window?.let { ContextBudget(it, output, DEFAULT_KEEP_RECENT_TOKENS) },
        )
    }
}

private fun JsonObject.positiveInt(key: String): Int? =
    (get(key) as? JsonPrimitive)?.takeIf { !it.isString && it.content.matches(Regex("[1-9][0-9]*")) }?.intOrNull
