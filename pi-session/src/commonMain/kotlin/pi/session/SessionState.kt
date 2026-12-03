package pi.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message

internal class SessionState(val header: SessionRecord.Header) {
    private val entries = linkedMapOf<String, SessionRecord.Entry>()
    var position = SessionPosition(seq = 0, leafId = null)
        private set

    fun problemWith(record: SessionRecord): String? = when (record) {
        is SessionRecord.Header -> "A session header is only valid on line 1."
        is SessionRecord.Entry -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.id.isBlank() -> "The entry ID is blank."
            record.id in entries -> "The entry ID already exists."
            record.parentId != position.leafId -> "The entry parent does not match the active leaf."
            else -> null
        }
        is SessionRecord.SetLeaf -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.leafId != null && record.leafId !in entries -> "The selected leaf does not exist."
            else -> null
        }
    }

    private fun isNextSequence(seq: Long): Boolean = seq > 0 && seq == position.seq + 1

    fun apply(record: SessionRecord) {
        position = when (record) {
            is SessionRecord.Entry -> {
                entries[record.id] = record
                SessionPosition(record.seq, record.id)
            }
            is SessionRecord.SetLeaf -> SessionPosition(record.seq, record.leafId)
            is SessionRecord.Header -> error("The session header is already initialized.")
        }
    }

    fun snapshot(): SessionSnapshot {
        val branch = buildList {
            var id = position.leafId
            while (id != null) {
                val entry = entries.getValue(id)
                add(entry)
                id = entry.parentId
            }
            reverse()
        }
        return SessionSnapshot(header, position, buildList(entries.size) { addAll(entries.values) }, branch)
    }
}

// Freeze caller-owned lists and JSON before retaining a message in a snapshot.
internal fun Message.immutableCopy(): Message = when (this) {
    is Message.User, is Message.System -> this
    is Message.Assistant -> copy(content = buildList(content.size) {
        for (block in content) {
            val stable = if (block is ContentBlock.ToolCall) {
                block.copy(arguments = copyJson(block.arguments) as JsonObject)
            } else {
                block
            }
            add(stable)
        }
    })
    is Message.ToolResult -> copy(
        content = buildList(content.size) { addAll(content) },
        details = details?.let { copyJson(it) },
    )
}

private val copyJson = DeepRecursiveFunction<JsonElement, JsonElement> { element ->
    when (element) {
        is JsonObject -> JsonObject(buildMap(element.size) {
            for ((key, value) in element) put(key, callRecursive(value))
        })
        is JsonArray -> JsonArray(buildList(element.size) {
            for (value in element) add(callRecursive(value))
        })
        is JsonPrimitive -> element
    }
}
