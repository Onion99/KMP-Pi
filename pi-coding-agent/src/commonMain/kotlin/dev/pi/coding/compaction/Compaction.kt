package dev.pi.coding.compaction

import dev.pi.agent.AgentMessage
import dev.pi.agent.StreamFn
import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asLlmOrNull
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.Context
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.SimpleStreamOptions
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.SystemMessage
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.contentText
import dev.pi.ai.util.getCurrentSystemMessage
import dev.pi.ai.util.normalizeContext
import dev.pi.coding.messages.convertCodingMessagesToLlm
import dev.pi.coding.session.CompactionEntry
import dev.pi.coding.session.SessionEntry
import dev.pi.coding.session.SessionMessageEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
public data class CompactionSettings(
    val enabled: Boolean = true,
    val reserveTokens: Int = 16_384,
    val keepRecentTokens: Int = 20_000,
)

@Serializable
public data class CompactionDetails(
    val readFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
)

@Serializable
public data class CompactionResult(
    val summary: String,
    val firstKeptEntryId: String,
    val tokensBefore: Long,
    val estimatedTokensAfter: Long? = null,
    val usage: Usage? = null,
    val details: JsonElement? = null,
)

public const val SUMMARIZATION_SYSTEM_PROMPT: String =
    "You are a context summarization assistant. Your task is to read a conversation between a user and an AI coding assistant, " +
        "then produce a structured summary so a new session can seamlessly continue the work. " +
        "Preserve exact file paths, symbol names, key decisions, current progress, errors encountered, and concrete next steps."

private const val SUMMARIZATION_PROMPT: String =
    "Summarize the conversation above using these sections:\n" +
        "## Goal\n## Constraints & Preferences\n## Progress\n### Done\n### In Progress\n## Key Decisions\n## Next Steps\n## Critical Context\n" +
        "Be concise, factual, and preserve exact file paths and function names."

/**
 * Total context tokens reported by a provider [Usage] object.
 */
public fun calculateContextTokens(usage: Usage): Long =
    if (usage.totalTokens > 0L) usage.totalTokens
    else usage.input + usage.output + usage.cacheRead + usage.cacheWrite

/**
 * Fast heuristic token estimate (~4 chars/token, images ~1200 tokens).
 */
public fun estimateMessageTokens(message: AgentMessage): Long {
    var chars = 0L
    var extraTokens = 0L
    when (val llm = message.asLlmOrNull()) {
        is UserMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> chars += b.text.length
                    is ImageContent -> extraTokens += 1200L
                    else -> Unit
                }
            }
        }
        is AssistantMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> chars += b.text.length
                    is ThinkingContent -> chars += b.thinking.length
                    is ToolCall -> chars += b.name.length + PiAiJson.encodeToString(b.arguments).length
                    else -> Unit
                }
            }
        }
        is ToolResultMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> chars += b.text.length
                    is ImageContent -> extraTokens += 1200L
                    else -> Unit
                }
            }
        }
        is SystemMessage -> chars += contentText(llm.content).length
        null -> chars += PiAiJson.encodeToString(AgentMessage.serializer(), message).length
    }
    return ((chars + 3) / 4) + extraTokens
}

public fun estimateContextTokens(messages: List<AgentMessage>): Long {
    // Prefer latest valid assistant usage + estimate of subsequent messages
    val lastUsageIdx = messages.indexOfLast { msg ->
        val asst = msg.asAssistantOrNull()
        asst != null && asst.stopReason != StopReason.ERROR && asst.stopReason != StopReason.ABORTED &&
            calculateContextTokens(asst.usage) > 0L
    }
    if (lastUsageIdx >= 0) {
        val base = calculateContextTokens(messages[lastUsageIdx].asAssistantOrNull()!!.usage)
        val trailing = messages.subList(lastUsageIdx + 1, messages.size).sumOf(::estimateMessageTokens)
        return base + trailing
    }
    return messages.sumOf(::estimateMessageTokens)
}

public fun shouldCompact(
    contextTokens: Long,
    contextWindow: Int,
    settings: CompactionSettings = CompactionSettings(),
): Boolean {
    if (!settings.enabled || contextWindow <= 0) return false
    return contextTokens > (contextWindow - settings.reserveTokens)
}

/**
 * Finds the entry index where kept recent history should start so we keep roughly [keepRecentTokens]
 * without ever starting on a `toolResult` entry (which would orphan its matching `toolCall`).
 */
public fun findCutPointIndex(
    branchEntries: List<SessionEntry>,
    startIndex: Int,
    keepRecentTokens: Int,
): Int {
    val validCutIndices = mutableListOf<Int>()
    for (i in startIndex until branchEntries.size) {
        val entry = branchEntries[i]
        val isToolResult = entry is SessionMessageEntry && entry.message.role == "toolResult"
        val isSystem = entry is SessionMessageEntry && entry.message.role == "system"
        if (!isToolResult && !isSystem) {
            validCutIndices += i
        }
    }
    if (validCutIndices.isEmpty()) return startIndex

    var accumulated = 0L
    var cutIdx = validCutIndices.first()
    for (i in branchEntries.lastIndex downTo startIndex) {
        val entry = branchEntries[i]
        if (entry is SessionMessageEntry) {
            accumulated += estimateMessageTokens(entry.message)
        }
        if (accumulated >= keepRecentTokens) {
            cutIdx = validCutIndices.firstOrNull { it >= i } ?: validCutIndices.last()
            break
        }
    }
    return cutIdx
}

public fun extractFileOps(messages: List<AgentMessage>): CompactionDetails {
    val read = LinkedHashSet<String>()
    val modified = LinkedHashSet<String>()
    for (msg in messages) {
        val asst = msg.asAssistantOrNull() ?: continue
        for (tc in asst.toolCalls()) {
            val path = tc.arguments["path"]?.jsonPrimitive?.contentOrNull ?: continue
            when (tc.name) {
                "read" -> read += path
                "write", "edit" -> modified += path
            }
        }
    }
    val readOnly = read.filterNot { it in modified }.sorted()
    return CompactionDetails(readFiles = readOnly, modifiedFiles = modified.sorted())
}

public fun serializeConversationForSummary(messages: List<AgentMessage>): String {
    val llmMessages = convertCodingMessagesToLlm(messages)
    return buildString {
        for (m in llmMessages) {
            when (m) {
                is UserMessage -> {
                    val txt = contentText(m.content)
                    if (txt.isNotBlank()) appendLine("[User]: $txt\n")
                }
                is AssistantMessage -> {
                    val txt = m.textContent()
                    if (txt.isNotBlank()) appendLine("[Assistant]: $txt")
                    for (tc in m.toolCalls()) {
                        appendLine("[Assistant tool call]: ${tc.name}(${PiAiJson.encodeToString(tc.arguments)})")
                    }
                    appendLine()
                }
                is ToolResultMessage -> {
                    val txt = contentText(m.content)
                    val clipped = if (txt.length > 2000) txt.substring(0, 2000) + "...[truncated]" else txt
                    appendLine("[Tool result (${m.toolName}${if (m.isError) ", error" else ""})]: $clipped\n")
                }
                is SystemMessage -> Unit
            }
        }
    }.trim()
}

/**
 * Compacts older turns of [branchEntries] using [model] and [streamFn], producing a [CompactionResult]
 * plus the replayed [SystemMessage] at the compaction boundary.
 */
public suspend fun compactBranch(
    branchEntries: List<SessionEntry>,
    model: Model,
    streamFn: StreamFn,
    apiKey: String? = null,
    headers: Map<String, String?>? = null,
    providerEnv: Map<String, String>? = null,
    settings: CompactionSettings = CompactionSettings(),
    customInstructions: String? = null,
): Pair<CompactionResult, SystemMessage?> {
    val lastCompactionIdx = branchEntries.indexOfLast { it is CompactionEntry }
    val prevCompaction = if (lastCompactionIdx >= 0) branchEntries[lastCompactionIdx] as CompactionEntry else null
    val startIdx = if (lastCompactionIdx >= 0) lastCompactionIdx + 1 else 0

    val allMessages = branchEntries.filterIsInstance<SessionMessageEntry>().map { it.message }
    val tokensBefore = estimateContextTokens(allMessages)

    val cutIdx = findCutPointIndex(branchEntries, startIdx, settings.keepRecentTokens)
    val toSummarizeEntries = branchEntries.subList(startIdx, cutIdx.coerceAtLeast(startIdx))
    val toSummarizeMsgs = toSummarizeEntries
        .filterIsInstance<SessionMessageEntry>()
        .map { it.message }
        .filter { it.role != "system" }

    val firstKeptEntryId = branchEntries.getOrNull(cutIdx)?.id
        ?: branchEntries.lastOrNull()?.id
        ?: ""

    val fileOps = extractFileOps(toSummarizeMsgs)
    val prevSummary = prevCompaction?.summary
    val conversationText = serializeConversationForSummary(toSummarizeMsgs)

    val userPrompt = buildString {
        if (!prevSummary.isNullOrBlank()) {
            appendLine("<previous_summary>")
            appendLine(prevSummary)
            appendLine("</previous_summary>\n")
        }
        appendLine("<conversation>")
        appendLine(conversationText.ifEmpty { "(no earlier turns)" })
        appendLine("</conversation>\n")
        appendLine(SUMMARIZATION_PROMPT)
        if (!customInstructions.isNullOrBlank()) {
            appendLine("\nAdditional focus instructions: $customInstructions")
        }
    }

    val ctx = normalizeContext(
        Context(
            systemPrompt = SUMMARIZATION_SYSTEM_PROMPT,
            messages = listOf(UserMessage(userPrompt)),
        ),
    )
    val response = streamFn(
        model,
        ctx,
        SimpleStreamOptions(
            apiKey = apiKey,
            headers = headers,
            providerEnv = providerEnv,
            maxTokens = (settings.reserveTokens * 4 / 5).coerceAtLeast(1024),
        ),
    ).result()

    if (response.stopReason == StopReason.ERROR || response.stopReason == StopReason.ABORTED) {
        throw IllegalStateException("Compaction summarization failed: ${response.errorMessage ?: response.stopReason}")
    }

    val summaryBody = buildString {
        append(response.textContent().trim())
        if (fileOps.readFiles.isNotEmpty() || fileOps.modifiedFiles.isNotEmpty()) {
            append("\n\n<file_tracking>")
            if (fileOps.readFiles.isNotEmpty()) {
                append("\nRead files: ").append(fileOps.readFiles.joinToString(", "))
            }
            if (fileOps.modifiedFiles.isNotEmpty()) {
                append("\nModified files: ").append(fileOps.modifiedFiles.joinToString(", "))
            }
            append("\n</file_tracking>")
        }
    }

    val boundarySys = getCurrentSystemMessage(
        branchEntries.filterIsInstance<SessionMessageEntry>().mapNotNull { it.message.asLlmOrNull() },
    )
    val keptTokens = branchEntries.subList(cutIdx, branchEntries.size)
        .filterIsInstance<SessionMessageEntry>()
        .sumOf { estimateMessageTokens(it.message) }
    val estimatedAfter = keptTokens + (summaryBody.length / 4)

    val result = CompactionResult(
        summary = summaryBody,
        firstKeptEntryId = firstKeptEntryId,
        tokensBefore = tokensBefore,
        estimatedTokensAfter = estimatedAfter,
        usage = response.usage,
        details = PiAiJson.encodeToJsonElement(CompactionDetails.serializer(), fileOps),
    )
    return result to boundarySys
}
