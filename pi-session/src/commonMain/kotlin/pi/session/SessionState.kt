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

    fun activeLeaf(): SessionRecord.Entry? = position.leafId?.let(entries::get)

    val activeToolIntentId: String? get() = activeIntent?.id

    fun problemWith(record: SessionRecord): String? = when (record) {
        is SessionRecord.Header -> "A session header is only valid on line 1."
        is SessionRecord.Entry -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.id.isBlank() -> "The entry ID is blank."
            record.id in entries -> "The entry ID already exists."
            record.parentId != position.leafId -> "The entry parent does not match the active leaf."
            record.intentId != null && record.kind != Kind.TOOL_RESULT -> "Only a tool result can reference an intent."
            record.compaction != null && record.kind != Kind.COMPACTION -> "Only a compaction can describe a cut."
            record.branchSummary != null && record.kind != Kind.BRANCH_SUMMARY -> "Only a branch summary can describe its origin."
            record.customMessage != null && record.kind != Kind.CUSTOM_MESSAGE -> "Only a custom message can carry custom metadata."
            record.contextEdit != null && record.kind != Kind.CONTEXT_EDIT -> "Only a context edit can carry edit metadata."
            record.modelChange != null && record.kind != Kind.MODEL_CHANGE -> "Only a model change can carry a selected model."
            record.runStart != null && (record.kind != Kind.MESSAGE || record.payload !is Message.User || record.runStart.runId <= 0) ->
                "A run start requires a user message and a positive local run ID."
            record.runEnd != null && record.kind != Kind.RUN_END -> "Only a run end can carry termination metadata."
            else -> when (record.kind) {
                Kind.MESSAGE -> if (activeIntent != null && record.payload is Message.ToolResult) {
                    "A result for the active intent must identify the intent."
                } else {
                    null
                }
                Kind.TOOL_INTENT -> toolIntentProblem(record.payload)
                Kind.TOOL_RESULT -> toolResultProblem(record)
                Kind.COMPACTION -> compactionProblem(record)
                Kind.BRANCH_SUMMARY -> when {
                    record.payload !is Message.User || record.payload.text.isBlank() -> "A branch summary requires a non-blank summary."
                    record.branchSummary?.fromId.isNullOrBlank() -> "A branch summary requires a non-blank fromId."
                    else -> null
                }
                Kind.CUSTOM_MESSAGE -> when {
                    record.payload !is Message.User -> "A custom message requires a user payload."
                    record.customMessage?.customType.isNullOrBlank() -> "A custom message requires a non-blank customType."
                    else -> null
                }
                Kind.CONTEXT_EDIT -> contextEditProblem(record)
                Kind.RUN_END -> runEndProblem(record)
                Kind.MODEL_CHANGE -> when {
                    record.payload != Message.User("") -> "A model change requires an empty user payload."
                    record.modelChange == null || record.modelChange.provider.isBlank() || record.modelChange.id.isBlank() ->
                        "A model change requires a non-blank provider and model ID."
                    else -> null
                }
                Kind.SYSTEM_CHECKPOINT -> if (record.payload is Message.System) null else {
                    "A system checkpoint requires a system message."
                }
            }
        }
        is SessionRecord.SetLeaf -> when {
            !isNextSequence(record.seq) -> "The record sequence is not consecutive."
            record.leafId != null && record.leafId !in entries -> "The selected leaf does not exist."
            else -> null
        }
    }

    private fun isNextSequence(seq: Long): Boolean = seq > 0 && seq == position.seq + 1

    private fun runEndProblem(entry: SessionRecord.Entry): String? {
        if (entry.payload != Message.User("")) return "A run end requires an empty user payload."
        val end = entry.runEnd ?: return "A run end requires termination metadata."
        if (end.turns <= 0) return "The run turn count must be positive."
        if ((end.outcome == RunOutcome.MODEL_ERROR) != (end.modelFailure != null)) {
            return "Only a model error requires a model failure."
        }
        if ((end.outcome == RunOutcome.INTERNAL_ERROR) != (end.internalError != null)) {
            return "Only an internal error requires an internal diagnostic."
        }
        var ancestor = activeLeaf()
        while (ancestor != null) {
            if (ancestor.kind == Kind.RUN_END) return "The latest run already has a termination record."
            if (ancestor.runStart != null) {
                return if (ancestor.id == end.startEntryId) null else "The run end must reference the latest run start on the branch."
            }
            ancestor = ancestor.parentId?.let(entries::get)
        }
        return "The run end must reference a run start on the active branch."
    }

    private fun contextEditProblem(entry: SessionRecord.Entry): String? {
        val text = entry.payload as? Message.User ?: return "A context edit requires a user text payload."
        val edit = entry.contextEdit ?: return "A context edit requires target metadata."
        if (edit.omit && text.text.isNotEmpty()) return "An omission must have an empty payload."
        val target = entries[edit.targetId] ?: return "The context edit target does not exist."
        val editable = target.kind == Kind.CUSTOM_MESSAGE || target.kind == Kind.TOOL_INTENT ||
            target.kind == Kind.TOOL_RESULT || (target.kind == Kind.MESSAGE && target.payload !is Message.System)
        if (!editable) return "The context edit target does not contribute editable content."
        var ancestor = activeLeaf()
        while (ancestor != null) {
            if (ancestor.id == target.id) return null
            ancestor = ancestor.parentId?.let(entries::get)
        }
        return "The context edit target must be on the active branch."
    }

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

    private fun compactionProblem(entry: SessionRecord.Entry): String? {
        val summary = entry.payload as? Message.User
        if (summary == null || summary.text.isBlank()) return "A compaction requires a non-blank summary."
        val metadata = entry.compaction ?: return "A compaction requires cut metadata."
        if (metadata.source == CompactionSource.PI_V3) {
            if (metadata.tokensBefore < 0) return "The imported token count must be non-negative."
            if (metadata.summaryModel != null) return "A Pi compaction has no recorded summary model."
            if (metadata.firstKeptEntryId == entry.id) return null
            var ancestor = activeLeaf()
            while (ancestor != null) {
                if (ancestor.id == metadata.firstKeptEntryId) return null
                ancestor = ancestor.parentId?.let(entries::get)
            }
            return "The imported compaction cut must identify an ancestor or itself."
        }
        if (metadata.systemPrompt != null) return "Only an imported compaction can carry a system snapshot."
        if (metadata.tokensBefore <= 0) return "The token count before compaction must be positive."
        if (metadata.summaryModel == null || metadata.summaryModel.provider.isBlank() || metadata.summaryModel.id.isBlank()) {
            return "A compaction requires a summary provider and model ID."
        }

        val invalidCut = "The compaction cut must keep a user turn on the active branch."
        val kept = entries[metadata.firstKeptEntryId] ?: return invalidCut
        if (kept.kind != Kind.MESSAGE || kept.payload !is Message.User) return invalidCut

        // Use the same visible turns as planning, including after a Pi cut at injected context.
        val visibleTurns = mutableListOf<String>()
        SessionProjector.project(activeBranch(), onProjectedEntry = { projected, _ ->
            if (projected.kind == Kind.MESSAGE && projected.payload is Message.User) visibleTurns.add(projected.id)
        })
        val keptIndex = visibleTurns.indexOf(kept.id)
        return when {
            keptIndex < 0 -> invalidCut
            keptIndex == 0 -> "The compaction cut must omit an earlier visible user turn."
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
                    Kind.COMPACTION, Kind.SYSTEM_CHECKPOINT, Kind.CONTEXT_EDIT, Kind.MODEL_CHANGE, Kind.RUN_END -> Unit
                    Kind.BRANCH_SUMMARY, Kind.CUSTOM_MESSAGE -> activeIntent = null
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
                Kind.COMPACTION, Kind.SYSTEM_CHECKPOINT, Kind.CONTEXT_EDIT, Kind.MODEL_CHANGE, Kind.RUN_END -> Unit
                Kind.BRANCH_SUMMARY, Kind.CUSTOM_MESSAGE -> return null
            }
            entry = entry.parentId?.let(entries::get)
        }
        return null
    }

    fun activeBranch(): List<SessionRecord.Entry> = buildList {
        var id = position.leafId
        while (id != null) {
            val entry = entries.getValue(id)
            add(entry)
            id = entry.parentId
        }
        reverse()
    }

    fun snapshot(): SessionSnapshot =
        SessionSnapshot(header, position, buildList(entries.size) { addAll(entries.values) }, activeBranch())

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
