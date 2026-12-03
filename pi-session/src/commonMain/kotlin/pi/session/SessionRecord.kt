package pi.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pi.ai.Message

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
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

data class SessionPosition(val seq: Long, val leafId: String?)

data class SessionSnapshot(
    val header: SessionRecord.Header,
    val position: SessionPosition,
    val entries: List<SessionRecord.Entry>,
    val activeBranch: List<SessionRecord.Entry>,
)
