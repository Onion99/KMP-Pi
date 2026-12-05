package pi.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import pi.ai.Message
import pi.ai.ModelId

@Serializable
sealed interface SessionRecord {
    @Serializable
    @SerialName("header")
    data class Header(
        val schemaVersion: Int,
        val sessionId: String,
        val workspaceId: String,
        val createdAtMs: Long,
    ) : SessionRecord

    @Serializable
    @SerialName("entry")
    data class Entry(
        val seq: Long,
        val id: String,
        val parentId: String?,
        val timestampMs: Long,
        val kind: Kind,
        val payload: Message,
        val intentId: String? = null,
        val compaction: CompactionMetadata? = null,
        val branchSummary: BranchSummaryMetadata? = null,
        val customMessage: CustomMessageMetadata? = null,
        val contextEdit: ContextEditMetadata? = null,
        val modelChange: ModelId? = null,
    ) : SessionRecord

    @Serializable
    @SerialName("set_leaf")
    data class SetLeaf(val seq: Long, val leafId: String?) : SessionRecord

    @Serializable
    enum class Kind {
        @SerialName("message")
        MESSAGE,

        @SerialName("tool_intent")
        TOOL_INTENT,

        @SerialName("tool_result")
        TOOL_RESULT,

        @SerialName("compaction")
        COMPACTION,

        @SerialName("system_checkpoint")
        SYSTEM_CHECKPOINT,

        @SerialName("branch_summary")
        BRANCH_SUMMARY,

        @SerialName("custom_message")
        CUSTOM_MESSAGE,

        @SerialName("context_edit")
        CONTEXT_EDIT,

        @SerialName("model_change")
        MODEL_CHANGE,
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
data class BranchSummaryMetadata(val fromId: String)

@Serializable
data class CustomMessageMetadata(val customType: String, val display: Boolean, val details: JsonElement? = null)

/** The user payload carries replacement text; [omit] distinguishes omission from empty text. */
@Serializable
data class ContextEditMetadata(val targetId: String, val omit: Boolean = false)

@Serializable
data class CompactionMetadata(
    val firstKeptEntryId: String,
    val tokensBefore: Long,
    val summaryModel: ModelId? = null,
    val source: CompactionSource = CompactionSource.NATIVE,
    val systemPrompt: Message.System? = null,
)

@Serializable
enum class CompactionSource {
    @SerialName("native")
    NATIVE,

    @SerialName("pi_v3")
    PI_V3,
}

internal fun SessionRecord.Entry.isSystemBoundary(): Boolean =
    kind == SessionRecord.Kind.SYSTEM_CHECKPOINT || compaction?.source == CompactionSource.PI_V3

internal fun SessionRecord.Entry.systemPrompt(): Message.System? =
    if (kind == SessionRecord.Kind.SYSTEM_CHECKPOINT) payload as Message.System else compaction?.systemPrompt

internal fun List<SessionRecord.Entry>.latestCompaction(): SessionRecord.Entry? =
    lastOrNull { it.kind == SessionRecord.Kind.COMPACTION }

data class SessionPosition(val seq: Long, val leafId: String?)

data class SessionSnapshot(
    val header: SessionRecord.Header,
    val position: SessionPosition,
    val entries: List<SessionRecord.Entry>,
    val activeBranch: List<SessionRecord.Entry>,
)
