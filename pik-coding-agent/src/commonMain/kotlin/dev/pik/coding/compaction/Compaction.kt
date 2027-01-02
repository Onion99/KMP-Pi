package dev.pik.coding.compaction

import dev.pik.agent.AgentMessage
import dev.pik.agent.StreamFn
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asLlmOrNull
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentSystemMessage
import dev.pik.ai.util.normalizeContext
import dev.pik.coding.messages.BranchSummaryMessage
import dev.pik.coding.messages.CompactionSummaryMessage
import dev.pik.coding.messages.CustomAppMessage
import dev.pik.coding.messages.convertCodingMessagesToLlm
import dev.pik.coding.session.BranchSummaryEntry
import dev.pik.coding.session.CompactionEntry
import dev.pik.coding.session.ContextEditEntry
import dev.pik.coding.session.CustomMessageEntry
import dev.pik.coding.session.SessionEntry
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.SessionMessageEntry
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

public enum class ContextEstimateSource {
    /** Authoritative provider/CLI usage reported directly for the current active context window. */
    EXACT,
    /** Authoritative provider/CLI base usage plus heuristic estimate of trailing messages after it. */
    HYBRID,
    /** Pure heuristic token estimate (no valid post-boundary provider usage available yet). */
    ESTIMATED,
    /** Context occupancy temporarily unknown (e.g. immediately after external CLI compaction). */
    UNKNOWN,
}

public data class ContextUsageSnapshot(
    val tokens: Long?,
    val contextWindow: Int,
    val source: ContextEstimateSource,
) {
    public val effectiveTokens: Long
        get() = tokens ?: 0L

    public val ratio: Double
        get() = if (tokens != null && contextWindow > 0) {
            (tokens.toDouble() / contextWindow.toDouble()).coerceAtLeast(0.0)
        } else {
            0.0
        }

    public val percentInt: Int
        get() = if (tokens != null && contextWindow > 0) {
            kotlin.math.round((tokens.toDouble() / contextWindow.toDouble()) * 100.0).toInt().coerceIn(0, 999)
        } else {
            0
        }
}

/**
 * Point-in-time context window occupancy reported by a provider/CLI [Usage] object.
 * Prefers explicit [Usage.contextTokens] when present (decoupling point-in-time occupancy from
 * cumulative multi-step CLI billing totals), falling back to [Usage.totalTokens] or component sum.
 */
public fun calculateContextTokens(usage: Usage): Long {
    val explicit = usage.contextTokens
    if (explicit != null && explicit > 0L) return explicit
    return if (usage.totalTokens > 0L) usage.totalTokens
    else usage.input + usage.output + usage.cacheRead + usage.cacheWrite
}

/**
 * Zero-allocation single-pass quarter-token accumulator:
 * - ASCII (`< 0x80`): 1 quarter-token per char (~4 chars/token, matching English & code BPE).
 * - Non-ASCII / CJK (`>= 0x80`): 6 quarter-tokens per UTF-16 code unit (~1.5 tokens/char),
 *   preventing 6x–8x underestimation on Chinese/Japanese/Korean sessions while staying identical
 *   to `(chars + 3) / 4` on pure ASCII text.
 */
internal fun estimateStringQuarterTokens(text: String): Long {
    val len = text.length
    var q = 0L
    var i = 0
    val limit = len - 7
    while (i < limit) {
        val mask = text[i].code or text[i + 1].code or text[i + 2].code or text[i + 3].code or
            text[i + 4].code or text[i + 5].code or text[i + 6].code or text[i + 7].code
        if ((mask and 0xFF80) == 0) {
            q += 8L
        } else {
            var k = i
            val end = i + 8
            while (k < end) {
                q += if (text[k].code < 0x80) 1L else 6L
                k++
            }
        }
        i += 8
    }
    while (i < len) {
        q += if (text[i].code < 0x80) 1L else 6L
        i++
    }
    return q
}

/**
 * Fast CJK-aware heuristic token estimate (~4 ASCII chars/token, ~1.5 tokens/CJK char, images ~1200 tokens).
 */
public fun estimateMessageTokens(message: AgentMessage): Long {
    var quarterTokens = 0L
    var extraTokens = 0L
    when (val llm = message.asLlmOrNull()) {
        is UserMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> quarterTokens += estimateStringQuarterTokens(b.text)
                    is ImageContent -> extraTokens += 1200L
                    else -> Unit
                }
            }
        }
        is AssistantMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> quarterTokens += estimateStringQuarterTokens(b.text)
                    is ThinkingContent -> quarterTokens += estimateStringQuarterTokens(b.thinking)
                    is ToolCall -> quarterTokens += estimateStringQuarterTokens(b.name) + estimateJsonElementQuarterTokens(b.arguments)
                    else -> Unit
                }
            }
        }
        is ToolResultMessage -> {
            for (b in llm.content) {
                when (b) {
                    is TextContent -> quarterTokens += estimateStringQuarterTokens(b.text)
                    is ImageContent -> extraTokens += 1200L
                    else -> Unit
                }
            }
        }
        is SystemMessage -> {
            for (b in llm.content) {
                quarterTokens += estimateStringQuarterTokens(b.text)
            }
        }
        null -> when (message) {
            is AgentMessage.Custom ->
                quarterTokens += estimateStringQuarterTokens(message.role) +
                    estimateJsonElementQuarterTokens(message.payload) + 16L
            is AgentMessage.Llm -> Unit
        }
    }
    return ((quarterTokens + 3L) / 4L) + extraTokens
}

/**
 * Zero-allocation quarter-token estimator for [kotlinx.serialization.json.JsonElement],
 * avoiding `PikAiJson.encodeToString(...)` string allocations during token counting.
 */
private fun estimateJsonElementQuarterTokens(elem: kotlinx.serialization.json.JsonElement): Long = when (elem) {
    is kotlinx.serialization.json.JsonNull -> 4L
    is kotlinx.serialization.json.JsonPrimitive ->
        if (elem.isString) estimateStringQuarterTokens(elem.content) + 2L else elem.content.length.toLong()
    is kotlinx.serialization.json.JsonArray -> {
        var total = 2L
        for (i in elem.indices) {
            if (i > 0) total += 1L
            total += estimateJsonElementQuarterTokens(elem[i])
        }
        total
    }
    is kotlinx.serialization.json.JsonObject -> {
        var total = 2L
        var first = true
        for ((k, v) in elem) {
            if (!first) total += 1L
            first = false
            total += estimateStringQuarterTokens(k) + 3L + estimateJsonElementQuarterTokens(v)
        }
        total
    }
}

/**
 * Single-pass backward context token estimator using [List.listIterator] so chunked
 * `MessageHistory.Snapshot` lists scan in strictly `O(N)` with zero `AbstractList.SubList`
 * `O(log N)` per-element overhead.
 */
public fun estimateContextTokens(messages: List<AgentMessage>): Long =
    estimateContextUsage(messages = messages, contextWindow = 0).effectiveTokens

/**
 * Computes a complete [ContextUsageSnapshot] in a single backward pass over [messages], respecting:
 * - [minValidUsageIndex]: ignores stale pre-compaction / pre-`context_edit` `AssistantMessage.usage`.
 * - [isCliBackend] + [activeProvider]: never trusts foreign-provider usage for an external CLI
 *   backend, excludes local `SystemMessage` entries that CLI backends do not send over the wire,
 *   and bounds ColdStart fallback estimates by [cliHandoffMaxChars] when switching from another provider.
 */
public fun estimateContextUsage(
    messages: List<AgentMessage>,
    contextWindow: Int,
    minValidUsageIndex: Int = 0,
    activeProvider: String? = null,
    isCliBackend: Boolean = false,
    cliHandoffMaxChars: Int = 24_000,
): ContextUsageSnapshot {
    val safeMinIdx = minValidUsageIndex.coerceIn(0, messages.size)
    var trailingTokens = 0L
    var sawForeignAssistant = false
    var effectiveWindow = contextWindow.coerceAtLeast(0)

    val iter = messages.listIterator(messages.size)
    var idx = messages.size
    while (iter.hasPrevious()) {
        idx--
        val msg = iter.previous()
        val asst = msg.asAssistantOrNull()
        if (asst != null) {
            val isForeignForCli = isCliBackend &&
                !activeProvider.isNullOrBlank() &&
                !asst.provider.equals(activeProvider, ignoreCase = true)
            if (isForeignForCli) {
                sawForeignAssistant = true
            } else if (
                !sawForeignAssistant &&
                idx >= safeMinIdx &&
                asst.stopReason != StopReason.ERROR &&
                asst.stopReason != StopReason.ABORTED
            ) {
                val base = calculateContextTokens(asst.usage)
                if (base > 0L) {
                    val runtimeWin = asst.usage.contextWindow?.takeIf { it > 0 }
                    if (runtimeWin != null) effectiveWindow = runtimeWin
                    val source = if (trailingTokens == 0L) ContextEstimateSource.EXACT else ContextEstimateSource.HYBRID
                    return ContextUsageSnapshot(
                        tokens = base + trailingTokens,
                        contextWindow = effectiveWindow,
                        source = source,
                    )
                }
            }
        }
        if (isCliBackend && msg.role == "system") continue
        trailingTokens += estimateMessageTokens(msg)
    }

    // Pure fallback estimate: if switching onto a CLI backend from a foreign provider (Path C ColdStart),
    // the next turn only injects a bounded `<pik_session_handoff>` up to `cliHandoffMaxChars`.
    val bounded = if (isCliBackend && sawForeignAssistant && cliHandoffMaxChars > 0) {
        val handoffCapTokens = (cliHandoffMaxChars.toLong() + 3L) / 4L
        minOf(trailingTokens, handoffCapTokens)
    } else {
        trailingTokens
    }
    return ContextUsageSnapshot(
        tokens = bounded,
        contextWindow = effectiveWindow,
        source = ContextEstimateSource.ESTIMATED,
    )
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
    val safeMax = maxChars.coerceAtLeast(0)
    val notice = "...[earlier transcript truncated to fit summarization budget]\n\n"

    // Format individual turns from newest to oldest so truncation always retains the
    // most recent context closest to the compaction cut point instead of discarding it.
    fun formatTurn(m: dev.pik.ai.model.Message): String? = when (m) {
        is UserMessage -> {
            val txt = contentText(m.content)
            if (txt.isBlank()) null else "[User]: $txt\n\n"
        }
        is AssistantMessage -> {
            val sb = StringBuilder()
            val txt = m.textContent()
            if (txt.isNotBlank()) sb.append("[Assistant]: ").append(txt).append('\n')
            for (tc in m.toolCalls()) {
                val argsStr = PikAiJson.encodeToString(tc.arguments)
                val clippedArgs = if (argsStr.length > 2000) argsStr.substring(0, 2000) + "...[truncated]" else argsStr
                sb.append("[Assistant tool call]: ").append(tc.name).append('(').append(clippedArgs).append(")\n")
            }
            if (sb.isEmpty()) null else {
                sb.append('\n')
                sb.toString()
            }
        }
        is ToolResultMessage -> {
            val txt = contentText(m.content)
            val clipped = if (txt.length > 2000) txt.substring(0, 2000) + "...[truncated]" else txt
            "[Tool result (${m.toolName}${if (m.isError) ", error" else ""})]: $clipped\n\n"
        }
        is SystemMessage -> null
    }

    val keptReversed = ArrayList<String>()
    var used = 0
    var truncated = false
    for (i in llmMessages.lastIndex downTo 0) {
        val formatted = formatTurn(llmMessages[i]) ?: continue
        if (used + formatted.length <= safeMax) {
            keptReversed.add(formatted)
            used += formatted.length
        } else {
            val truncatedBudget = (safeMax - notice.length).coerceAtLeast(0)
            // Trim oldest already-kept turns if needed so prepending `notice` stays strictly within safeMax
            while (keptReversed.isNotEmpty() && used > truncatedBudget) {
                val dropped = keptReversed.removeAt(keptReversed.lastIndex)
                used -= dropped.length
            }
            val remaining = (truncatedBudget - used).coerceAtLeast(0)
            if (keptReversed.isEmpty() && remaining > 0) {
                val clipped = formatted.substring(0, minOf(formatted.length, remaining)) + "...[truncated]\n"
                keptReversed.add(clipped)
                used += clipped.length
            }
            truncated = true
            break
        }
    }

    val out = StringBuilder(used + if (truncated) notice.length else 0)
    if (truncated) {
        out.append(notice)
    }
    for (i in keptReversed.lastIndex downTo 0) {
        out.append(keptReversed[i])
    }
    return out.toString().trim()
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
        runCatching { PikAiJson.decodeFromJsonElement(CompactionDetails.serializer(), elem) }.getOrNull()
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
            details = PikAiJson.encodeToJsonElement(CompactionDetails.serializer(), fileOps),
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
        details = PikAiJson.encodeToJsonElement(CompactionDetails.serializer(), fileOps),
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
    val (commonAncestorId, collected) = sessionManager.collectBranchEntriesBackToCommonAncestor(oldLeafId, newLeafId)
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
                    PikAiJson.decodeFromJsonElement(BranchSummaryDetails.serializer(), entry.details)
                }.getOrNull()
                if (parsed != null) {
                    read.addAll(parsed.readFiles)
                    modified.addAll(parsed.modifiedFiles)
                }
            }
            is CompactionEntry -> if (entry.fromHook != true && entry.details != null) {
                val parsed = runCatching {
                    PikAiJson.decodeFromJsonElement(CompactionDetails.serializer(), entry.details)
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
            details = PikAiJson.encodeToJsonElement(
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
        details = PikAiJson.encodeToJsonElement(BranchSummaryDetails.serializer(), details),
    )
}
