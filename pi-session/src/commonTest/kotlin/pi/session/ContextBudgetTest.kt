package pi.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.ai.ToolDefinition
import pi.ai.Usage

class ContextBudgetTest {
    @Test
    fun reservesOutputAndComparesAtTheExactInputLimit() {
        val messages = listOf(Message.User("abc"))
        val budget = ContextBudget(contextWindow = 8, reservedOutputTokens = 3, keepRecentTokens = 0)
        val estimate = budget.estimate(messages, emptyList(), 0)
        assertEquals(5, estimate.inputLimit)
        assertEquals(5L, estimate.contextTokens)
        assertFalse(estimate.exceedsInputLimit)
        assertTrue(budget.copy(reservedOutputTokens = 4).estimate(messages, emptyList(), 0).exceedsInputLimit)
        assertFailsWith<IllegalArgumentException> { budget.copy(contextWindow = 0) }
        assertFailsWith<IllegalArgumentException> { budget.copy(reservedOutputTokens = 9) }
        assertFailsWith<IllegalArgumentException> { budget.copy(keepRecentTokens = -1) }
    }

    @Test
    fun estimatesReplayableTextAndArgumentsWithTheEffectiveToolSchema() {
        val budget = ContextBudget(200, 20, 50)
        val arguments = buildJsonObject { put("topic", "跨平台😀") }
        val call = ContentBlock.ToolCall("call", "record", arguments)
        val toolResult = Message.ToolResult(
            call.id,
            call.name,
            listOf(ContentBlock.Text("工具结果")),
            details = buildJsonObject { put("diagnostic", "x".repeat(1000)) },
        )
        val messages = listOf(
            Message.System("系统提示"),
            Message.User("你好"),
            Message.Assistant(listOf(ContentBlock.Thinking("reasoning"), call), StopReason.ToolUse, Usage(outputTokens = 1)),
            toolResult,
        )
        val schema = buildJsonObject { put("description", "schema".repeat(250)) }
        val tools = listOf(ToolDefinition("record", "记录结果", schema))

        val noTools = budget.estimate(messages, emptyList(), 0)
        val withTools = budget.estimate(messages, tools, 0)
        assertNull(withTools.providerTokens)
        assertFalse(noTools.exceedsInputLimit)
        assertTrue(withTools.exceedsInputLimit)
        assertEquals(noTools.contextTokens + withTools.toolSchemaTokens, withTools.contextTokens)
        assertEquals(noTools, budget.estimate(messages.dropLast(1) + toolResult.copy(details = null), emptyList(), 0))
        val withoutArguments = listOf(messages[0], messages[1], reply(Usage()), messages[3])
        assertTrue(noTools.contextTokens > budget.estimate(withoutArguments, emptyList(), 0).contextTokens)
        assertTrue(
            budget.estimate(listOf(Message.User("你好😀")), emptyList(), 0).contextTokens >
                budget.estimate(listOf(Message.User("hello")), emptyList(), 0).contextTokens,
        )
    }

    @Test
    fun usesTheLatestCompleteUsageAndAddsOnlyTheEstimatedSuffix() {
        val budget = ContextBudget(500, 50, 100)
        val tools = listOf(ToolDefinition("record", "Record", buildJsonObject { put("type", "object") }))
        val suffix = listOf(
            Message.User("What happened?"),
            reply(Usage(0, 0, 0, 0, 0)),
            reply(Usage(inputTokens = 51)),
            reply(Usage(inputTokens = 51, outputTokens = 3, cacheReadTokens = -1)),
        )
        val messages = listOf(
            Message.User("Start"),
            reply(Usage(totalTokens = 400)),
            reply(Usage(inputTokens = 70, outputTokens = 30, totalTokens = 110)),
        ) + suffix
        val suffixTokens = budget.estimate(suffix, emptyList(), 0).contextTokens
        val estimate = budget.estimate(messages, tools, 0)
        assertEquals(110L, estimate.providerTokens)
        assertEquals(110 + suffixTokens, estimate.contextTokens)
        assertTrue(estimate.toolSchemaTokens > 0)
        assertNull(budget.estimate(messages, tools, 3).providerTokens)
    }

    @Test
    fun sumsCacheComponentsWhenTotalIsUnavailableAndSaturatesOnAddition() {
        val budget = ContextBudget(100, 10, 50)
        val components = reply(Usage(inputTokens = 50, outputTokens = 10, cacheReadTokens = 20, cacheWriteTokens = 5))
        assertEquals(85L, budget.estimate(listOf(components), emptyList(), 0).providerTokens)

        val overflow = reply(Usage(inputTokens = Long.MAX_VALUE, outputTokens = 2))
        val estimate = budget.estimate(listOf(overflow, Message.User("Continue")), emptyList(), 0)
        assertEquals(Long.MAX_VALUE, estimate.providerTokens)
        assertEquals(Long.MAX_VALUE, estimate.contextTokens)
        assertTrue(estimate.exceedsInputLimit)
    }

    private fun reply(usage: Usage) = Message.Assistant(listOf(ContentBlock.Text("reply")), StopReason.Stop, usage)
}
