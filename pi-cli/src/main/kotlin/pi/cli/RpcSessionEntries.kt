package pi.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import pi.session.SessionRecord
import pi.session.SessionSnapshot

/** A single committed snapshot supplies both the append-order cursor and active leaf. */
internal fun SessionSnapshot.entriesJson(since: String?): JsonObject? {
    val start = if (since == null) 0 else {
        val cursor = entries.indexOfFirst { it.id == since }
        if (cursor == -1) return null
        cursor + 1
    }
    return buildJsonObject {
        put("entries", buildJsonArray {
            for (index in start until entries.size) add(Json.encodeToJsonElement<SessionRecord>(entries[index]))
        })
        put("leafId", position.leafId?.let(::JsonPrimitive) ?: JsonNull)
    }
}
