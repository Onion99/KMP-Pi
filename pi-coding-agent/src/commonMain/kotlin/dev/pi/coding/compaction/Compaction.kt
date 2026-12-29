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
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.getCurrentSystemMessage
import dev.pi.ai.util.normalizeContext
import dev.pi.coding.messages.BranchSummaryMessage
import dev.pi.coding.messages.CompactionSummaryMessage
import dev.pi.coding.messages.CustomAppMessage
import dev.pi.coding.messages.convertCodingMessagesToLlm
import dev.pi.coding.session.BranchSummaryEntry
import dev.pi.coding.session.CompactionEntry
import dev.pi.coding.session.ContextEditEntry
import dev.pi.coding.session.CustomMessageEntry
import dev.pi.coding.session.SessionEntry
import dev.pi.coding.session.SessionManager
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
 * Computes the start index of the currently active history window in [branchEntries].
 * On 2nd+ compaction, active history starts at `prevCompaction.firstKeptEntryId` (when still
 * preceding `lastCompactionIdx`) so previously-kept turns are folded into the new summary rather
 * than silently dropped or re-including pre-compaction entries.
 */
public fun findActiveCompactionStartIndex(branchEntries: List<SessionEntry>): Int {
    val lastCompactionIdx = branchEntries.indexOfLast { it is CompactionEntry }
    if (lastCompactionIdx < 0) return 0
    val prevCompaction = branchEntries[lastCompactionIdx] as CompactionEntry
    return branchEntries.indexOfFirst { it.id == prevCompaction.firstKeptEntryId }
        .takeIf { it in 0 until lastCompactionIdx }
        ?: (lastCompactionIdx + 1)
}

private fun buildContextEditMap(branchEntries: List<SessionEntry>): Map<String, ContextEditEntry> {
    val edits = HashMap<String, ContextEditEntry>()
    for (entry in branchEntries) {
        if (entry is ContextEditEntry) edits[entry.targetId] = entry
    }
    return edits
}

private fun resolveEffectiveMessage(
    entry: SessionEntry,
    contextEdits: Map<String, ContextEditEntry>,
): AgentMessage? {
    val edit = contextEdits[entry.id]
    if (edit != null && edit.replacement == null) return null
    return when (entry) {
        is SessionMessageEntry -> {
            val replacement = edit?.replacement
            if (replacement != null) {
                when (val llm = entry.message.asLlmOrNull()) {
                    is UserMessage -> AgentMessage.Llm(llm.copy(content = replacement.content))
                    is AssistantMessage -> AgentMessage.Llm(llm.copy(content = replacement.content))
                    is ToolResultMessage -> AgentMessage.Llm(llm.copy(content = replacement.content))
                    else -> entry.message
                }
            } else {
                entry.message
            }
        }
        is BranchSummaryEntry -> BranchSummaryMessage(
            summary = entry.summary,
            fromId = entry.fromId,
        ).toAgentMessage()
        is CustomMessageEntry -> CustomAppMessage(
            customType = entry.customType,
            content = edit?.replacement?.content ?: entry.content,
            display = entry.display,
            details = entry.details,
        ).toAgentMessage()
        else -> null
    }
}

/**
 * Finds the entry index where kept recent history should start so we keep roughly [keepRecentTokens]
 * without ever starting on a `toolResult`, `system`, `compaction`, `context_edit`-omitted, or metadata entry
 * (which could orphan a toolResult from its matching toolCall).
 */
public fun findCutPointIndex(
    branchEntries: List<SessionEntry>,
    startIndex: Int,
    keepRecentTokens: Int,
): Int {
    val contextEdits = buildContextEditMap(branchEntries)
    val validCutIndices = mutableListOf<Int>()
    for (i in startIndex until branchEntries.size) {
        val entry = branchEntries[i]
        val edit = contextEdits[entry.id]
        if (edit != null && edit.replacement == null) continue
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
        val msg = resolveEffectiveMessage(branchEntries[i], contextEdits) ?: continue
        if (msg.role == "system") continue
        accumulated += estimateMessageTokens(msg)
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
    var budgetExhausted = false
    fun appendClipped(prefix: String, text: String, suffix: String = "\n"): Boolean {
        val remaining = maxChars - sb.length - prefix.length - suffix.length
        if (remaining <= 0) {
            budgetExhausted = true
            return false
        }
        sb.append(prefix)
        if (text.length > remaining) {
            sb.append(text, 0, remaining).append("...[truncated]")
            sb.append(suffix)
            budgetExhausted = true
            return false
        }
        sb.append(text)
        sb.append(suffix)
        return true
    }

    for (m in llmMessages) {
        if (budgetExhausted || sb.length >= maxChars) {
            sb.appendLine("\n...[earlier transcript truncated to fit summarization budget]")
            break
        }
        when (m) {
            is UserMessage -> {
                val txt = contentText(m.content)
                if (txt.isNotBlank()) appendClipped("[User]: ", txt, "\n\n")
            }
            is AssistantMessage -> {
                val txt = m.textContent()
                if (txt.isNotBlank() && !appendClipped("[Assistant]: ", txt, "\n")) continue
                for (tc in m.toolCalls()) {
                    if (budgetExhausted || sb.length >= maxChars) break
                    val argsStr = PiAiJson.encodeToString(tc.arguments)
                    val clippedArgs = if (argsStr.length > 2000) argsStr.substring(0, 2000) + "...[truncated]" else argsStr
                    if (!appendClipped("[Assistant tool call]: ${tc.name}(", clippedArgs, ")\n")) break
                }
                if (!budgetExhausted && sb.length < maxChars) sb.appendLine()
            }
            is ToolResultMessage -> {
                val txt = contentText(m.content)
                val clipped = if (txt.length > 2000) txt.substring(0, 2000) + "...[truncated]" else txt
                appendClipped("[Tool result (${m.toolName}${if (m.isError) ", error" else ""})]: ", clipped, "\n\n")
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
    val startIdx = findActiveCompactionStartIndex(branchEntries)
    val contextEdits = buildContextEditMap(branchEntries)

    val activeMessages = branchEntries.subList(startIdx, branchEntries.size)
        .mapNotNull { resolveEffectiveMessage(it, contextEdits) }
    val hasActiveUsage = activeMessages.any { msg ->
        val asst = msg.asAssistantOrNull()
        asst != null && asst.stopReason != StopReason.ERROR && asst.stopReason != StopReason.ABORTED &&
            calculateContextTokens(asst.usage) > 0L
    }
    val prevSummaryTokens = if (!hasActiveUsage) (prevCompaction?.summary?.length?.toLong() ?: 0L) / 4L else 0L
    val tokensBefore = estimateContextTokens(activeMessages) + prevSummaryTokens

    val cutIdx = findCutPointIndex(branchEntries, startIdx, settings.keepRecentTokens)
    val safeCutIdx = cutIdx.coerceIn(startIdx, branchEntries.size)

    // Detect split turn: when cutIdx lands on an AssistantMessage mid-turn, find the user message
    // that opened this turn so the summarizer preserves the in-progress turn's goal separately.
    val cutEntryMsg = branchEntries.getOrNull(safeCutIdx)?.let { resolveEffectiveMessage(it, contextEdits) }
    var splitTurnStartIdx = -1
    if (cutEntryMsg != null && cutEntryMsg.role == "assistant") {
        for (i in (safeCutIdx - 1) downTo startIdx) {
            val e = branchEntries[i]
            if (e is CompactionEntry || e is BranchSummaryEntry) break
            val m = resolveEffectiveMessage(e, contextEdits) ?: continue
            if (m.role == "user") {
                splitTurnStartIdx = i
                break
            }
        }
    }

    val historyMsgs: List<AgentMessage>
    val turnPrefixMsgs: List<AgentMessage>
    if (splitTurnStartIdx >= startIdx) {
        historyMsgs = branchEntries.subList(startIdx, splitTurnStartIdx)
            .mapNotNull { resolveEffectiveMessage(it, contextEdits) }
            .filter { it.role != "system" }
        turnPrefixMsgs = branchEntries.subList(splitTurnStartIdx, safeCutIdx)
            .mapNotNull { resolveEffectiveMessage(it, contextEdits) }
            .filter { it.role != "system" }
    } else {
        historyMsgs = branchEntries.subList(startIdx, safeCutIdx)
            .mapNotNull { resolveEffectiveMessage(it, contextEdits) }
            .filter { it.role != "system" }
        turnPrefixMsgs = emptyList()
    }
    val toSummarizeMsgs = if (turnPrefixMsgs.isEmpty()) historyMsgs else historyMsgs + turnPrefixMsgs

    val firstKeptEntryId = branchEntries.getOrNull(safeCutIdx)?.id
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
    if (activeMessages.none { it.role != "system" } && prevSummary.isNullOrBlank()) {
        // Truly empty active session (no non-system messages and no prior summary); skip wasted LLM round-trip.
        return CompactionResult(
            summary = "",
            firstKeptEntryId = firstKeptEntryId,
            tokensBefore = tokensBefore,
            details = PiAiJson.encodeToJsonElement(CompactionDetails.serializer(), fileOps),
        ) to getCurrentSystemMessage(
            branchEntries.filterIsInstance<SessionMessageEntry>().mapNotNull { it.message.asLlmOrNull() },
        )
    }
    // Scale summary input character budget and max output tokens to the target model's context window
    // so small-window models (e.g. 8K-32K) never overflow during compaction itself.
    val safeCtxWindow = model.contextWindow.coerceAtLeast(4_096)
    val summaryMaxTokens = (settings.reserveTokens * 4 / 5)
        .coerceIn(512, (safeCtxWindow / 4).coerceAtLeast(512))
    val summaryMaxChars = ((safeCtxWindow - summaryMaxTokens).coerceAtLeast(2_048).toLong() * 2L)
        .coerceIn(8_000L, 200_000L)
        .toInt()
    val prevSummaryBudget = (summaryMaxChars / 4).coerceAtLeast(2_000)
    val boundedPrevSummary = if (!prevSummary.isNullOrBlank() && prevSummary.length > prevSummaryBudget) {
        prevSummary.take(prevSummaryBudget) + "\n…[previous summary truncated]"
    } else {
        prevSummary
    }
    val conversationText = serializeConversationForSummary(historyMsgs, maxChars = summaryMaxChars)
    val turnPrefixText = if (turnPrefixMsgs.isNotEmpty()) {
        serializeConversationForSummary(turnPrefixMsgs, maxChars = (summaryMaxChars / 3).coerceAtLeast(3_000))
    } else {
        ""
    }

    val userPrompt = buildString {
        if (!boundedPrevSummary.isNullOrBlank()) {
            appendLine("<previous_summary>")
            appendLine(boundedPrevSummary)
            appendLine("</previous_summary>\n")
        }
        appendLine("<conversation>")
        appendLine(conversationText.ifEmpty { "(no earlier turns)" })
        appendLine("</conversation>\n")
        if (turnPrefixText.isNotEmpty()) {
            appendLine("<current_turn_prefix>")
            appendLine(turnPrefixText)
            appendLine("</current_turn_prefix>\n")
        }
        appendLine(SUMMARIZATION_PROMPT)
        if (turnPrefixText.isNotEmpty()) {
            appendLine(
                "\nAlso include a `## Current Turn Context` section capturing the user request and partial tool progress " +
                    "from `<current_turn_prefix>`, because the kept recent messages resume mid-turn immediately after it.",
            )
        }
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
            maxTokens = summaryMaxTokens,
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
    val keptTokens = branchEntries.subList(safeCutIdx, branchEntries.size)
        .mapNotNull { resolveEffectiveMessage(it, contextEdits) }
        .filter { it.role != "system" }
        .sumOf(::estimateMessageTokens)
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

// =============================================================================
// Branch Summarization for Tree Navigation (mirrors TS branch-summarization.ts)
// =============================================================================

@Serializable
public data class BranchSummaryDetails(
    val readFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
)

@Serializable
public data class BranchSummaryResult(
    val summary: String,
    val usage: Usage? = null,
    val readFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
    val details: JsonElement? = null,
)

public data class CollectBranchEntriesResult(
    val entries: List<SessionEntry>,
    val commonAncestorId: String?,
)

public data class BranchPreparation(
    val messages: List<AgentMessage>,
    val fileOps: CompactionDetails,
    val totalTokens: Long,
)

private const val BRANCH_SUMMARY_PROMPT: String =
    "You are leaving a conversation branch and returning to an earlier point in the session tree. " +
        "Summarize the abandoned branch concisely using these sections:\n" +
        "## Goal\n## Findings & Decisions\n## Progress & Changes\n## Open Questions / Next Steps\n" +
        "Preserve exact file paths, symbol names, errors, and conclusions so work on the new branch does not repeat dead ends."

/**
 * Collects session entries on the branch being left ([oldLeafId] back to the lowest common ancestor
 * with [newLeafId]) in chronological order. Passing `newLeafId = null` targets the tree root.
 */
public fun collectEntriesForBranchSummary(
    sessionManager: SessionManager,
    oldLeafId: String?,
    newLeafId: String?,
): CollectBranchEntriesResult {
    if (oldLeafId == null) {
        return CollectBranchEntriesResult(entries = emptyList(), commonAncestorId = null)
    }
    val oldBranch = sessionManager.getBranch(oldLeafId)
    val oldPathIds = HashSet<String>(oldBranch.size * 2)
    for (e in oldBranch) oldPathIds.add(e.id)

    val newBranch = if (newLeafId == null) emptyList() else sessionManager.getBranch(newLeafId)
    var commonAncestorId: String? = null
    for (i in newBranch.lastIndex downTo 0) {
        val id = newBranch[i].id
        if (id in oldPathIds) {
            commonAncestorId = id
            break
        }
    }

    val collected = ArrayList<SessionEntry>()
    var cursor: String? = oldLeafId
    val visited = HashSet<String>()
    while (cursor != null && cursor != commonAncestorId && visited.add(cursor)) {
        val entry = sessionManager.getEntry(cursor) ?: break
        collected.add(entry)
        cursor = entry.parentId
    }
    collected.reverse()
    return CollectBranchEntriesResult(entries = collected, commonAncestorId = commonAncestorId)
}

/**
 * Prepares abandoned-branch [entries] for summarization within [tokenBudget] (0 = unlimited),
 * keeping the newest messages while accumulating cumulative file operations across nested summaries.
 */
public fun prepareBranchEntries(
    entries: List<SessionEntry>,
    tokenBudget: Long = 0L,
): BranchPreparation {
    val read = LinkedHashSet<String>()
    val modified = LinkedHashSet<String>()
    val edits = HashMap<String, ContextEditEntry>()

    for (entry in entries) {
        when (entry) {
            is BranchSummaryEntry -> if (entry.fromHook != true && entry.details != null) {
                val parsed = runCatching {
                    PiAiJson.decodeFromJsonElement(BranchSummaryDetails.serializer(), entry.details)
                }.getOrNull()
                if (parsed != null) {
                    read.addAll(parsed.readFiles)
                    modified.addAll(parsed.modifiedFiles)
                }
            }
            is CompactionEntry -> if (entry.fromHook != true && entry.details != null) {
                val parsed = runCatching {
                    PiAiJson.decodeFromJsonElement(CompactionDetails.serializer(), entry.details)
                }.getOrNull()
                if (parsed != null) {
                    read.addAll(parsed.readFiles)
                    modified.addAll(parsed.modifiedFiles)
                }
            }
            is ContextEditEntry -> edits[entry.targetId] = entry
            else -> Unit
        }
    }

    val reversedMessages = ArrayList<AgentMessage>(entries.size)
    var totalTokens = 0L
    for (i in entries.lastIndex downTo 0) {
        val entry = entries[i]
        val edit = edits[entry.id]
        if (edit != null && edit.replacement == null) continue

        val message: AgentMessage? = when (entry) {
            is SessionMessageEntry -> {
                if (entry.message.role == "toolResult" || entry.message.role == "system") {
                    null
                } else if (edit?.replacement != null) {
                    when (val llm = entry.message.asLlmOrNull()) {
                        is UserMessage -> AgentMessage.Llm(llm.copy(content = edit.replacement.content))
                        is AssistantMessage -> AgentMessage.Llm(llm.copy(content = edit.replacement.content))
                        else -> entry.message
                    }
                } else {
                    entry.message
                }
            }
            is CustomMessageEntry -> {
                val content = edit?.replacement?.content ?: entry.content
                CustomAppMessage(
                    customType = entry.customType,
                    content = content,
                    display = entry.display,
                    details = entry.details,
                    timestamp = currentTimeMillis(),
                ).toAgentMessage()
            }
            is BranchSummaryEntry -> BranchSummaryMessage(
                summary = entry.summary,
                fromId = entry.fromId,
                timestamp = currentTimeMillis(),
            ).toAgentMessage()
            is CompactionEntry -> CompactionSummaryMessage(
                summary = entry.summary,
                tokensBefore = entry.tokensBefore,
                timestamp = currentTimeMillis(),
            ).toAgentMessage()
            else -> null
        }
        if (message == null) continue

        val ops = extractFileOps(listOf(message))
        read.addAll(ops.readFiles)
        modified.addAll(ops.modifiedFiles)

        val tokens = estimateMessageTokens(message)
        if (tokenBudget > 0L && totalTokens + tokens > tokenBudget) {
            if ((entry is CompactionEntry || entry is BranchSummaryEntry) && totalTokens < (tokenBudget * 9L) / 10L) {
                reversedMessages.add(message)
                totalTokens += tokens
            }
            break
        }
        reversedMessages.add(message)
        totalTokens += tokens
    }
    reversedMessages.reverse()

    val readOnly = read.filterNot { it in modified }.sorted()
    return BranchPreparation(
        messages = reversedMessages,
        fileOps = CompactionDetails(readFiles = readOnly, modifiedFiles = modified.sorted()),
        totalTokens = totalTokens,
    )
}

/**
 * Generates a structured summary for an abandoned session branch using [model] and [streamFn].
 */
public suspend fun generateBranchSummary(
    entries: List<SessionEntry>,
    model: Model,
    streamFn: StreamFn,
    apiKey: String? = null,
    headers: Map<String, String?>? = null,
    providerEnv: Map<String, String>? = null,
    reserveTokens: Int = 16_384,
    customInstructions: String? = null,
    replaceInstructions: Boolean = false,
): BranchSummaryResult {
    val budget = when {
        model.contextWindow > reserveTokens -> (model.contextWindow - reserveTokens).toLong()
        model.contextWindow > 0 -> (model.contextWindow / 2).coerceAtLeast(1).toLong()
        else -> 16_384L
    }
    val prep = prepareBranchEntries(entries, tokenBudget = budget)
    if (prep.messages.isEmpty()) {
        return BranchSummaryResult(
            summary = "No conversation messages on abandoned branch.",
            readFiles = prep.fileOps.readFiles,
            modifiedFiles = prep.fileOps.modifiedFiles,
            details = PiAiJson.encodeToJsonElement(
                BranchSummaryDetails.serializer(),
                BranchSummaryDetails(prep.fileOps.readFiles, prep.fileOps.modifiedFiles),
            ),
        )
    }

    val conversationText = serializeConversationForSummary(prep.messages)
    val userPrompt = buildString {
        appendLine("<abandoned_branch>")
        appendLine(conversationText.ifEmpty { "(no text turns)" })
        appendLine("</abandoned_branch>\n")
        if (replaceInstructions && !customInstructions.isNullOrBlank()) {
            appendLine(customInstructions)
        } else {
            appendLine(BRANCH_SUMMARY_PROMPT)
            if (!customInstructions.isNullOrBlank()) {
                appendLine("\nAdditional focus instructions: $customInstructions")
            }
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
            maxTokens = (reserveTokens * 4 / 5).coerceAtLeast(1024),
        ),
    ).result()

    if (response.stopReason == StopReason.ERROR || response.stopReason == StopReason.ABORTED) {
        throw IllegalStateException("Branch summarization failed: ${response.errorMessage ?: response.stopReason}")
    }

    val summaryBody = buildString {
        append(response.textContent().trim())
        if (prep.fileOps.readFiles.isNotEmpty() || prep.fileOps.modifiedFiles.isNotEmpty()) {
            append("\n\n<file_tracking>")
            if (prep.fileOps.readFiles.isNotEmpty()) {
                append("\nRead files: ").append(prep.fileOps.readFiles.joinToString(", "))
            }
            if (prep.fileOps.modifiedFiles.isNotEmpty()) {
                append("\nModified files: ").append(prep.fileOps.modifiedFiles.joinToString(", "))
            }
            append("\n</file_tracking>")
        }
    }
    val details = BranchSummaryDetails(
        readFiles = prep.fileOps.readFiles,
        modifiedFiles = prep.fileOps.modifiedFiles,
    )
    return BranchSummaryResult(
        summary = summaryBody,
        usage = response.usage,
        readFiles = details.readFiles,
        modifiedFiles = details.modifiedFiles,
        details = PiAiJson.encodeToJsonElement(BranchSummaryDetails.serializer(), details),
    )
}
