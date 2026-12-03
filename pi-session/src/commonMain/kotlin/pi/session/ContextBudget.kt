package pi.session

import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ToolDefinition
import pi.ai.Usage

/** Token limits for a model request and the recent conversation that compaction should keep. */
data class ContextBudget(
    val contextWindow: Int,
    val reservedOutputTokens: Int,
    val keepRecentTokens: Int,
) {
    init {
        require(contextWindow > 0) { "The context window must be positive." }
        require(reservedOutputTokens in 0..contextWindow) { "Reserved output must fit in the context window." }
        require(keepRecentTokens >= 0) { "The recent history budget must be non-negative." }
    }

    val inputLimit: Int get() = contextWindow - reservedOutputTokens

    internal fun estimate(
        messages: List<Message>,
        tools: List<ToolDefinition>,
        firstEligibleUsageIndex: Int,
    ): ContextEstimate {
        val toolSchemaTokens = tools.sumOf { tool ->
            8L + estimateText(tool.name) + estimateText(tool.description) + estimateText(tool.parameters.toString())
        }
        var providerTokens: Long? = null
        var estimateFrom = 0
        for (index in messages.lastIndex downTo firstEligibleUsageIndex) {
            val tokens = (messages[index] as? Message.Assistant)?.usage?.contextTokens() ?: continue
            providerTokens = tokens
            estimateFrom = index + 1
            break
        }
        // Measured context already includes the same tool definitions and the assistant reply.
        var contextTokens = providerTokens ?: toolSchemaTokens
        for (index in estimateFrom until messages.size) {
            contextTokens = addTokenCounts(contextTokens, messages[index].estimateTokens())
        }
        return ContextEstimate(inputLimit, contextTokens, toolSchemaTokens, providerTokens)
    }
}

data class ContextEstimate(
    val inputLimit: Int,
    val contextTokens: Long,
    val toolSchemaTokens: Long,
    val providerTokens: Long?,
) {
    val exceedsInputLimit: Boolean get() = contextTokens > inputLimit
}

private fun Usage.contextTokens(): Long? {
    totalTokens?.takeIf { it > 0 }?.let { return it }
    val input = inputTokens ?: return null
    val output = outputTokens ?: return null
    val read = cacheReadTokens ?: 0
    val written = cacheWriteTokens ?: 0
    if (input < 0 || output < 0 || read < 0 || written < 0) return null
    return addTokenCounts(addTokenCounts(input, output), addTokenCounts(read, written)).takeIf { it > 0 }
}

private fun addTokenCounts(left: Long, right: Long): Long = left + minOf(right, Long.MAX_VALUE - left)

internal fun Message.estimateTokens(): Long = 4L + when (this) {
    is Message.System -> estimateText(text)
    is Message.User -> estimateText(text)
    is Message.Assistant -> content.sumOf { block ->
        when (block) {
            is ContentBlock.Text -> estimateText(block.text)
            is ContentBlock.Thinking -> estimateText(block.text)
            is ContentBlock.ToolCall ->
                4L + estimateText(block.id) + estimateText(block.name) + estimateText(block.arguments.toString())
        }
    }
    is Message.ToolResult -> estimateText(toolCallId) + estimateText(toolName) +
        content.sumOf { 1L + estimateText(it.text) }
}

// Round ASCII up at three characters per token and allow one token per byte for non-ASCII text.
// A UTF-16 surrogate pair gets the allowance for both code units.
private fun estimateText(text: String): Long {
    var ascii = 0L
    var nonAscii = 0L
    for (character in text) {
        when {
            character.code < 0x80 -> ascii++
            character.code < 0x800 -> nonAscii += 2
            else -> nonAscii += 3
        }
    }
    return (ascii + 2) / 3 + nonAscii
}
