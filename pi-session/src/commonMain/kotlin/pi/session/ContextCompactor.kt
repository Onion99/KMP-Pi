package pi.session

import pi.ai.Message
import pi.ai.ToolDefinition

/** Advisory plan for the captured active branch. */
data class ContextPlan(
    val position: SessionPosition,
    val estimate: ContextEstimate,
    val cut: CompactionCut?,
)

/** The retained context includes system messages from before the cut. */
data class CompactionCut(
    val firstKeptEntryId: String,
    val messagesToSummarize: List<Message>,
    val retainedMessages: List<Message>,
)

internal object ContextCompactor {
    fun plan(
        position: SessionPosition,
        activeBranch: List<SessionRecord.Entry>,
        budget: ContextBudget,
        tools: List<ToolDefinition>,
        usageAfter: SessionPosition?,
        requireOverLimit: Boolean = true,
    ): ContextPlan {
        val turnStarts = mutableListOf<TurnStart>()
        var firstEligibleUsageIndex: Int? = null
        val compaction = activeBranch.latestCompaction()
        val checkpoint = activeBranch.lastOrNull { it.isSystemBoundary() }
        val edit = activeBranch.lastOrNull { it.kind == SessionRecord.Kind.CONTEXT_EDIT }
        val modelChange = activeBranch.lastOrNull { it.kind == SessionRecord.Kind.MODEL_CHANGE }
        val usageAfterSeq = usageAfter?.let {
            maxOf(it.seq, compaction?.seq ?: 0L, checkpoint?.seq ?: 0L, edit?.seq ?: 0L, modelChange?.seq ?: 0L)
        }
        val messages = SessionProjector.project(activeBranch, compaction) { entry, index ->
            if (entry.kind == SessionRecord.Kind.MESSAGE && entry.payload is Message.User) {
                turnStarts.add(TurnStart(entry.id, index))
            } else if (entry.payload is Message.Assistant && firstEligibleUsageIndex == null &&
                usageAfterSeq != null && entry.seq > usageAfterSeq
            ) {
                firstEligibleUsageIndex = index
            }
        }.messages
        val estimate = budget.estimate(messages, tools, firstEligibleUsageIndex ?: messages.size)
        val cut = if ((estimate.exceedsInputLimit || !requireOverLimit) && turnStarts.size > 1) {
            findCut(messages, turnStarts, estimate, budget.keepRecentTokens)
        } else {
            null
        }
        return ContextPlan(position, estimate, cut)
    }

    private fun findCut(
        messages: List<Message>,
        turnStarts: List<TurnStart>,
        estimate: ContextEstimate,
        keepRecentTokens: Int,
    ): CompactionCut {
        val systemTokens = messages.sumOf { if (it is Message.System) it.estimateTokens() else 0L }
        val inputAfterTools = (estimate.inputLimit - estimate.toolSchemaTokens).coerceAtLeast(0L)
        val recentLimit = minOf(keepRecentTokens.toLong(), (inputAfterTools - systemTokens).coerceAtLeast(0L))

        var keptTurn = turnStarts.lastIndex
        var retainedTokens = messages.conversationTokens(turnStarts[keptTurn].messageIndex, messages.size)
        while (keptTurn > 1 && retainedTokens < recentLimit) {
            val older = messages.conversationTokens(
                turnStarts[keptTurn - 1].messageIndex,
                turnStarts[keptTurn].messageIndex,
            )
            if (older > recentLimit - retainedTokens) break
            retainedTokens += older
            keptTurn--
        }

        val start = turnStarts[keptTurn]
        val prefix = messages.subList(0, start.messageIndex)
        return CompactionCut(
            firstKeptEntryId = start.entryId,
            messagesToSummarize = buildList {
                for (message in prefix) if (message !is Message.System) add(message)
            },
            retainedMessages = buildList {
                for (message in prefix) if (message is Message.System) add(message)
                addAll(messages.subList(start.messageIndex, messages.size))
            },
        )
    }

    private fun List<Message>.conversationTokens(from: Int, endExclusive: Int): Long {
        var tokens = 0L
        for (index in from until endExclusive) {
            val message = this[index]
            if (message !is Message.System) tokens += message.estimateTokens()
        }
        return tokens
    }

    private data class TurnStart(val entryId: String, val messageIndex: Int)
}
