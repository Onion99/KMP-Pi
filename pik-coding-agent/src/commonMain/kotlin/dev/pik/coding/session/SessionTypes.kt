@file:OptIn(ExperimentalSerializationApi::class)

package dev.pik.coding.session

import dev.pik.agent.AgentMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.FlexibleContentListSerializer
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.Usage
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement

public const val CURRENT_SESSION_VERSION: Int = 3

/**
 * Union of all JSONL records written to a Pi session file (`version = 3`).
 * Mirrors TS `packages/coding-agent/src/core/session-manager.ts`.
 */
@Serializable
@JsonClassDiscriminator("type")
public sealed interface FileEntry

@Serializable
@SerialName("session")
public data class SessionHeader(
    val version: Int = CURRENT_SESSION_VERSION,
    val id: String,
    val timestamp: String,
    val cwd: String,
    val parentSession: String? = null,
) : FileEntry

@Serializable
@JsonClassDiscriminator("type")
public sealed interface SessionEntry : FileEntry {
    public val id: String
    public val parentId: String?
    public val timestamp: String
}

@Serializable
@SerialName("message")
public data class SessionMessageEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val message: AgentMessage,
) : SessionEntry

@Serializable
@SerialName("thinking_level_change")
public data class ThinkingLevelChangeEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val thinkingLevel: String,
) : SessionEntry

@Serializable
@SerialName("model_change")
public data class ModelChangeEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val provider: String,
    val modelId: String,
) : SessionEntry

@Serializable
@SerialName("usage")
public data class UsageEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val kind: String,
    val provider: String,
    val model: String,
    val usage: Usage,
    val note: String? = null,
) : SessionEntry

@Serializable
@SerialName("compaction")
public data class CompactionEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val summary: String,
    val firstKeptEntryId: String,
    val tokensBefore: Long,
    val details: JsonElement? = null,
    val usage: Usage? = null,
    val fromHook: Boolean? = null,
    val systemMessage: SystemMessage? = null,
) : SessionEntry

@Serializable
@SerialName("branch_summary")
public data class BranchSummaryEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val fromId: String,
    val summary: String,
    val details: JsonElement? = null,
    val usage: Usage? = null,
    val fromHook: Boolean? = null,
) : SessionEntry

@Serializable
@SerialName("custom")
public data class CustomEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val customType: String,
    val data: JsonElement? = null,
) : SessionEntry

@Serializable
@SerialName("custom_message")
public data class CustomMessageEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val customType: String,
    @Serializable(with = FlexibleContentListSerializer::class)
    val content: List<ContentBlock>,
    val details: JsonElement? = null,
    val display: Boolean = true,
) : SessionEntry

@Serializable
public data class ContextEditReplacement(
    @Serializable(with = FlexibleContentListSerializer::class)
    val content: List<ContentBlock>,
)

@Serializable
@SerialName("context_edit")
public data class ContextEditEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val targetId: String,
    val replacement: ContextEditReplacement? = null,
) : SessionEntry

@Serializable
@SerialName("label")
public data class LabelEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val targetId: String,
    val label: String? = null,
) : SessionEntry

@Serializable
@SerialName("session_info")
public data class SessionInfoEntry(
    override val id: String,
    override val parentId: String?,
    override val timestamp: String,
    val name: String? = null,
) : SessionEntry

@Serializable
public data class SessionTreeNode(
    val entry: SessionEntry,
    val children: List<SessionTreeNode>,
    val label: String? = null,
    val labelTimestamp: String? = null,
)

/**
 * Lightweight tree node built directly from lazy JSONL slots without decoding full message payloads.
 * Used by interactive `/tree` navigation to open multi-megabyte sessions in sub-millisecond time.
 */
public data class SessionTreeSummaryNode(
    val id: String,
    val parentId: String?,
    val timestamp: String,
    val preview: String,
    val children: List<SessionTreeSummaryNode>,
    val label: String? = null,
    val labelTimestamp: String? = null,
)

@Serializable
public data class SessionModelRef(
    val provider: String,
    val modelId: String,
)

public data class SessionContext(
    val messages: List<AgentMessage>,
    val thinkingLevel: String,
    val model: SessionModelRef?,
    val hasThinkingLevelChange: Boolean = false,
    /**
     * Earliest index in [messages] whose `AssistantMessage.usage` reflects the current compacted /
     * edited context window. Any `AssistantMessage` at index `< minValidUsageMessageIndex` predates
     * the latest compaction or `context_edit` and must not be trusted as current context occupancy.
     */
    val minValidUsageMessageIndex: Int = 0,
)

public data class SessionInfo(
    val path: String,
    val id: String,
    val cwd: String,
    val name: String?,
    val parentSessionPath: String?,
    val createdMs: Long,
    val modifiedMs: Long,
    val messageCount: Int,
    val firstMessage: String,
)
