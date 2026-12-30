package dev.pik.coding.messages

import dev.pik.agent.AgentMessage
import dev.pik.agent.asLlmOrNull
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.FlexibleContentListSerializer
import dev.pik.ai.model.Message
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.IdentityCache
import dev.pik.ai.util.currentTimeMillis
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

public const val COMPACTION_SUMMARY_PREFIX: String =
    "The conversation history before this point was compacted into the following summary:\n\n<summary>\n"
public const val COMPACTION_SUMMARY_SUFFIX: String = "\n</summary>"

public const val BRANCH_SUMMARY_PREFIX: String =
    "The following is a summary of a branch that this conversation came back from:\n\n<summary>\n"
public const val BRANCH_SUMMARY_SUFFIX: String = "\n</summary>"

@Serializable
public data class BashExecutionMessage(
    val command: String,
    val output: String,
    val exitCode: Int? = null,
    val cancelled: Boolean = false,
    val truncated: Boolean = false,
    val fullOutputPath: String? = null,
    val excludeFromContext: Boolean = false,
    val timestamp: Long = currentTimeMillis(),
) {
    public fun toAgentMessage(): AgentMessage.Custom = AgentMessage.Custom(
        role = "bashExecution",
        payload = PikAiJson.encodeToJsonElement(serializer(), this).jsonObject,
        timestamp = timestamp,
    )

    public fun toPromptText(): String = buildString {
        append("Ran `").append(command).append("`\n")
        if (output.isNotEmpty()) {
            append("```\n").append(output).append("\n```")
        } else {
            append("(no output)")
        }
        if (cancelled) {
            append("\n\n(command cancelled)")
        } else if (exitCode != null && exitCode != 0) {
            append("\n\nCommand exited with code ").append(exitCode)
        }
        if (truncated) {
            val note = if (fullOutputPath != null) {
                "Output truncated. Full output: $fullOutputPath"
            } else {
                "Output truncated"
            }
            append("\n\n[").append(note).append("]")
        }
    }
}

@Serializable
public data class CustomAppMessage(
    val customType: String,
    @Serializable(with = FlexibleContentListSerializer::class)
    val content: List<ContentBlock>,
    val display: Boolean = true,
    val details: JsonElement? = null,
    val timestamp: Long = currentTimeMillis(),
) {
    public fun toAgentMessage(): AgentMessage.Custom = AgentMessage.Custom(
        role = "custom",
        payload = PikAiJson.encodeToJsonElement(serializer(), this).jsonObject,
        timestamp = timestamp,
    )
}

@Serializable
public data class BranchSummaryMessage(
    val summary: String,
    val fromId: String? = null,
    val timestamp: Long = currentTimeMillis(),
) {
    public fun toAgentMessage(): AgentMessage.Custom = AgentMessage.Custom(
        role = "branchSummary",
        payload = PikAiJson.encodeToJsonElement(serializer(), this).jsonObject,
        timestamp = timestamp,
    )
}

@Serializable
public data class CompactionSummaryMessage(
    val summary: String,
    val tokensBefore: Long,
    val timestamp: Long = currentTimeMillis(),
) {
    public fun toAgentMessage(): AgentMessage.Custom = AgentMessage.Custom(
        role = "compactionSummary",
        payload = PikAiJson.encodeToJsonElement(serializer(), this).jsonObject,
        timestamp = timestamp,
    )
}

public fun AgentMessage.asBashExecutionOrNull(): BashExecutionMessage? =
    (this as? AgentMessage.Custom)?.takeIf { it.role == "bashExecution" }?.let {
        runCatching { PikAiJson.decodeFromJsonElement(BashExecutionMessage.serializer(), it.payload) }.getOrNull()
    }

public fun AgentMessage.asBranchSummaryOrNull(): BranchSummaryMessage? =
    (this as? AgentMessage.Custom)?.takeIf { it.role == "branchSummary" }?.let {
        runCatching { PikAiJson.decodeFromJsonElement(BranchSummaryMessage.serializer(), it.payload) }.getOrNull()
    }

public fun AgentMessage.asCompactionSummaryOrNull(): CompactionSummaryMessage? =
    (this as? AgentMessage.Custom)?.takeIf { it.role == "compactionSummary" }?.let {
        runCatching { PikAiJson.decodeFromJsonElement(CompactionSummaryMessage.serializer(), it.payload) }.getOrNull()
    }

public fun AgentMessage.asCustomAppOrNull(): CustomAppMessage? =
    (this as? AgentMessage.Custom)?.takeIf { it.role == "custom" }?.let {
        runCatching { PikAiJson.decodeFromJsonElement(CustomAppMessage.serializer(), it.payload) }.getOrNull()
    }

private sealed interface CachedLlmConversion {
    data object Omitted : CachedLlmConversion
    data class Present(val message: Message) : CachedLlmConversion
}

private val customMessageConversionCache: IdentityCache<AgentMessage.Custom, CachedLlmConversion> = IdentityCache(512)

/**
 * Converts coding-agent [AgentMessage]s (including `bashExecution`, `custom`, `branchSummary`, `compactionSummary`)
 * into LLM-compatible [Message]s, memoizing decoded custom messages by [AgentMessage.Custom] identity across turns.
 */
public fun convertCodingMessagesToLlm(messages: List<AgentMessage>): List<Message> =
    messages.mapNotNull { msg ->
        msg.asLlmOrNull() ?: when (msg) {
            is AgentMessage.Custom -> convertCustomToLlmCached(msg)
            is AgentMessage.Llm -> msg.message
        }
    }

private fun convertCustomToLlmCached(msg: AgentMessage.Custom): Message? {
    customMessageConversionCache.get(msg)?.let { cached ->
        return when (cached) {
            CachedLlmConversion.Omitted -> null
            is CachedLlmConversion.Present -> cached.message
        }
    }
    val converted = convertCustomToLlm(msg)
    customMessageConversionCache.put(
        msg,
        if (converted == null) CachedLlmConversion.Omitted else CachedLlmConversion.Present(converted),
    )
    return converted
}

private fun convertCustomToLlm(msg: AgentMessage.Custom): Message? = when (msg.role) {
    "bashExecution" -> {
        val parsed = runCatching {
            PikAiJson.decodeFromJsonElement(BashExecutionMessage.serializer(), msg.payload)
        }.getOrNull() ?: return null
        if (parsed.excludeFromContext) null
        else UserMessage(content = listOf(TextContent(parsed.toPromptText())), timestamp = parsed.timestamp)
    }
    "custom" -> {
        val parsed = runCatching {
            PikAiJson.decodeFromJsonElement(CustomAppMessage.serializer(), msg.payload)
        }.getOrNull() ?: return null
        UserMessage(content = parsed.content, timestamp = parsed.timestamp)
    }
    "branchSummary" -> {
        val parsed = runCatching {
            PikAiJson.decodeFromJsonElement(BranchSummaryMessage.serializer(), msg.payload)
        }.getOrNull() ?: return null
        UserMessage(
            content = listOf(TextContent(BRANCH_SUMMARY_PREFIX + parsed.summary + BRANCH_SUMMARY_SUFFIX)),
            timestamp = parsed.timestamp,
        )
    }
    "compactionSummary" -> {
        val parsed = runCatching {
            PikAiJson.decodeFromJsonElement(CompactionSummaryMessage.serializer(), msg.payload)
        }.getOrNull() ?: return null
        UserMessage(
            content = listOf(TextContent(COMPACTION_SUMMARY_PREFIX + parsed.summary + COMPACTION_SUMMARY_SUFFIX)),
            timestamp = parsed.timestamp,
        )
    }
    else -> null
}
