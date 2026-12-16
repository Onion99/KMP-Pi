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
import dev.pi.coding.session.BranchSummaryEntry
import dev.pi.coding.session.CompactionEntry
import dev.pi.coding.session.CustomMessageEntry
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
                    is ToolCall -> chars += b.name.length + estimateJsonElementChars(b.arguments)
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
        null -> when (message) {
            is AgentMessage.Custom -> chars += message.role.length + estimateJsonElementChars(message.payload) + 16L
            is AgentMessage.Llm -> Unit
        }
    }
    return ((chars + 3) / 4) + extraTokens
}

/**
 * Zero-allocation character-length estimator for [kotlinx.serialization.json.JsonElement],
 * avoiding `PiAiJson.encodeToString(...)` string allocations during token counting.
 */
private fun estimateJsonElementChars(elem: kotlinx.serialization.json.JsonElement): Long = when (elem) {
    is kotlinx.serialization.json.JsonNull -> 4L
    is kotlinx.serialization.json.JsonPrimitive ->
        if (elem.isString) elem.content.length.toLong() + 2L else elem.content.length.toLong()
    is kotlinx.serialization.json.JsonArray -> {
        var total = 2L
        for (i in elem.indices) {
            if (i > 0) total += 1L
            total += estimateJsonElementChars(elem[i])
        }
        total
    }
    is kotlinx.serialization.json.JsonObject -> {
        var total = 2L
        var first = true
        for ((k, v) in elem) {
            if (!first) total += 1L
            first = false
            total += k.length.toLong() + 3L + estimateJsonElementChars(v)
        }
        total
    }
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
 * without ever starting on a `toolResult`, `system`, `compaction`, or metadata entry
 * (which could orphan a toolResult from its matching toolCall).
 */
public fun findCutPointIndex(
    branchEntries: List<SessionEntry>,
    startIndex: Int,
    keepRecentTokens: Int,
): Int {
    val validCutIndices = mutableListOf<Int>()
    for (i in startIndex until branchEntries.size) {
        val entry = branchEntries[i]
        val isValidCutPoint = when (entry) {
            is SessionMessageEntry -> entry.message.role != "toolResult" && entry.message.role != "system"
            is BranchSummaryEntry, is CustomMessageEntry -> true
            else -> false
        }
        if (isValidCutPoint) {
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

private const val MAX_SUMMARY_INPUT_CHARS: Int = 200_000

public fun serializeConversationForSummary(
    messages: List<AgentMessage>,
    maxChars: Int = MAX_SUMMARY_INPUT_CHARS,
): String {
    val llmMessages = convertCodingMessagesToLlm(messages)
    val sb = StringBuilder()
    for (m in llmMessages) {
        if (sb.length >= maxChars) {
            sb.appendLine("\n...[earlier transcript truncated to fit summarization budget]")
            break
        }
        when (m) {
            is UserMessage -> {
                val txt = contentText(m.content)
                if (txt.isNotBlank()) sb.appendLine("[User]: $txt\n")
            }
            is AssistantMessage -> {
                val txt = m.textContent()
                if (txt.isNotBlank()) sb.appendLine("[Assistant]: $txt")
                for (tc in m.toolCalls()) {
                    val argsStr = PiAiJson.encodeToString(tc.arguments)
                    val clippedArgs = if (argsStr.length > 2000) argsStr.substring(0, 2000) + "...[truncated]" else argsStr
                    sb.appendLine("[Assistant tool call]: ${tc.name}($clippedArgs)")
                }
                sb.appendLine()
            }
            is ToolResultMessage -> {
                val txt = contentText(m.content)
                val clipped = if (txt.length > 2000) txt.substring(0, 2000) + "...[truncated]" else txt
                sb.appendLine("[Tool result (${m.toolName}${if (m.isError) ", error" else ""})]: $clipped\n")
            }
            is SystemMessage -> Unit
        }
    }
    return sb.toString().trim()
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
    // On 2nd+ compaction, active history starts at prevCompaction.firstKeptEntryId so previously-kept
    // turns are folded into the new summary rather than silently dropped.
    val startIdx = if (prevCompaction != null) {
        branchEntries.indexOfFirst { it.id == prevCompaction.firstKeptEntryId }
            .takeIf { it in 0 until lastCompactionIdx }
            ?: (lastCompactionIdx + 1)
    } else {
        0
    }

    val activeMessages = branchEntries.subList(startIdx, branchEntries.size)
        .filterIsInstance<SessionMessageEntry>()
        .map { it.message }
    val hasActiveUsage = activeMessages.any { msg ->
        val asst = msg.asAssistantOrNull()
        asst != null && asst.stopReason != StopReason.ERROR && asst.stopReason != StopReason.ABORTED &&
            calculateContextTokens(asst.usage) > 0L
    }
    val prevSummaryTokens = if (!hasActiveUsage) (prevCompaction?.summary?.length?.toLong() ?: 0L) / 4L else 0L
    val tokensBefore = estimateContextTokens(activeMessages) + prevSummaryTokens

    val cutIdx = findCutPointIndex(branchEntries, startIdx, settings.keepRecentTokens)
    val toSummarizeEntries = branchEntries.subList(startIdx, cutIdx.coerceAtLeast(startIdx))
    val toSummarizeMsgs = toSummarizeEntries
        .filterIsInstance<SessionMessageEntry>()
        .map { it.message }
        .filter { it.role != "system" }

    val firstKeptEntryId = branchEntries.getOrNull(cutIdx)?.id
        ?: branchEntries.lastOrNull()?.id
        ?: ""

    val prevDetails = prevCompaction?.details?.let { elem ->
        runCatching { PiAiJson.decodeFromJsonElement(CompactionDetails.serializer(), elem) }.getOrNull()
    }
    val newFileOps = extractFileOps(toSummarizeMsgs)
    val mergedModified = LinkedHashSet<String>().apply {
        prevDetails?.modifiedFiles?.let(::addAll)
        addAll(newFileOps.modifiedFiles)
    }
    val mergedReadOnly = LinkedHashSet<String>().apply {
        prevDetails?.readFiles?.let(::addAll)
        addAll(newFileOps.readFiles)
        removeAll(mergedModified)
    }
    val fileOps = CompactionDetails(
        readFiles = mergedReadOnly.sorted(),
        modifiedFiles = mergedModified.sorted(),
    )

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
