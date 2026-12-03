package pi.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.session.SessionRecord.Kind

internal class SessionState(val header: SessionRecord.Header) {
    private val entries = linkedMapOf<String, SessionRecord.Entry>()
    private var activeIntent: ActiveToolIntent? = null
    var position = SessionPosition(seq = 0, leafId = null)
        private set

    fun problemWith(record: SessionRecord): String? = when (record) {
        is SessionRecord.Header -> "A session header is only valid on line 1."
        is SessionRecord.Entry -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.id.isBlank() -> "The entry ID is blank."
            record.id in entries -> "The entry ID already exists."
            record.parentId != position.leafId -> "The entry parent does not match the active leaf."
            record.intentId != null && record.kind != Kind.TOOL_RESULT -> "Only a tool result can reference an intent."
            else -> when (record.kind) {
                Kind.MESSAGE -> if (activeIntent != null && record.payload is Message.ToolResult) {
                    "A result for the active intent must identify the intent."
                } else {
                    null
                }
                Kind.TOOL_INTENT -> toolIntentProblem(record.payload)
                Kind.TOOL_RESULT -> toolResultProblem(record)
            }
        }
        is SessionRecord.SetLeaf -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.leafId != null && record.leafId !in entries -> "The selected leaf does not exist."
            else -> null
        }
    }

    private fun isNextSequence(seq: Long): Boolean = seq > 0 && seq == position.seq + 1

    private fun toolResultProblem(entry: SessionRecord.Entry): String? {
        val result = entry.payload as? Message.ToolResult ?: return "A tool result entry requires a tool result message."
        val intent = activeIntent
        if (intent == null || entry.intentId != intent.id) return "The tool result must reference the active intent."
        val pendingName = intent.pendingNames[result.toolCallId]
        return when {
            pendingName == null -> "The intent has no pending call with the result's tool call ID."
            pendingName != result.toolName -> "The result's tool name does not match the call."
            else -> null
        }
    }

    fun apply(record: SessionRecord) {
        position = when (record) {
            is SessionRecord.Entry -> {
                entries[record.id] = record
                when (record.kind) {
                    Kind.MESSAGE -> if (record.payload !is Message.System) activeIntent = null
                    Kind.TOOL_INTENT -> activeIntent = ActiveToolIntent(record)
                    Kind.TOOL_RESULT -> checkNotNull(activeIntent).pendingNames.remove(
                        (record.payload as Message.ToolResult).toolCallId,
                    )
                }
                SessionPosition(record.seq, record.id)
            }
            is SessionRecord.SetLeaf -> {
                if (record.leafId != position.leafId) activeIntent = intentAt(record.leafId)
                SessionPosition(record.seq, record.leafId)
            }
            is SessionRecord.Header -> error("The session header is already initialized.")
        }
    }

    // A leaf change restores only the suffix of the selected branch that can still accept results.
    private fun intentAt(leafId: String?): ActiveToolIntent? {
        val completedCalls = mutableSetOf<String>()
        var entry = leafId?.let(entries::get)
        while (entry != null) {
            when (entry.kind) {
                Kind.MESSAGE -> if (entry.payload !is Message.System) return null
                Kind.TOOL_INTENT -> return ActiveToolIntent(entry).apply { pendingNames.keys.removeAll(completedCalls) }
                Kind.TOOL_RESULT -> completedCalls += (entry.payload as Message.ToolResult).toolCallId
            }
            entry = entry.parentId?.let(entries::get)
        }
        return null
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

    private class ActiveToolIntent(entry: SessionRecord.Entry) {
        val id = entry.id
        val pendingNames = (entry.payload as Message.Assistant).content.filterIsInstance<ContentBlock.ToolCall>()
            .associateByTo(mutableMapOf(), ContentBlock.ToolCall::id, ContentBlock.ToolCall::name)
    }
}

private fun toolIntentProblem(payload: Message): String? {
    val assistant = payload as? Message.Assistant ?: return "A tool intent entry requires an assistant message."
    if (assistant.stopReason != StopReason.Stop && assistant.stopReason != StopReason.ToolUse) {
        return "A tool intent requires a reply that can invoke tools."
    }
    val calls = assistant.content.filterIsInstance<ContentBlock.ToolCall>()
    if (calls.isEmpty()) return "A tool intent requires at least one call."
    val ids = mutableSetOf<String>()
    if (calls.any { it.id.isBlank() || it.name.isBlank() || !ids.add(it.id) }) {
        return "Tool calls require names and unique, non-blank IDs."
    }
    return null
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
