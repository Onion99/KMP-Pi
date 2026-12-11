package pi.ai

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContextOverflowTest {
    @Test
    fun detectsContextOverflowCodesAndMessagesWhileExcludingThrottling() {
        assertTrue(ModelFailure.Provider("Rejected", "context_length_exceeded").isContextOverflow())
        assertTrue(ModelFailure.Provider("Rejected", "context_window_exceeded").isContextOverflow())
        assertTrue(ModelFailure.Provider("prompt is too long: 12000 tokens > 8192 maximum").isContextOverflow())
        assertTrue(ModelFailure.Provider("Your input exceeds the context window of this model").isContextOverflow())
        assertTrue(ModelFailure.Provider("413 status code (no body)").isContextOverflow())

        assertFalse(ModelFailure.Provider("Throttling error: too many tokens, please wait").isContextOverflow())
        assertFalse(ModelFailure.Provider("Rate limit exceeded: too many tokens", "rate_limit").isContextOverflow())
        assertFalse(ModelFailure.Provider("Too many requests", "http_429").isContextOverflow())
        assertFalse(ModelFailure.Stream("The stream failed").isContextOverflow())
        assertFalse(ModelFailure.MissingTerminal.isContextOverflow())
    }

    @Test
    fun detectsRecoverableLengthStopsOnlyWithMeasuredBelowLimitOrFullContextZeroOutput() {
        val early = Message.Assistant(
            listOf(ContentBlock.Text("partial")),
            StopReason.Length,
            Usage(inputTokens = 200, outputTokens = 12),
        )
        assertTrue(early.isRecoverableLength(contextWindow = 1000, maxOutputTokens = 64))
        assertFalse(early.copy(usage = Usage(inputTokens = 200, outputTokens = 64)).isRecoverableLength(1000, 64))
        assertFalse(early.copy(usage = null).isRecoverableLength(1000, 64))
        assertFalse(early.copy(stopReason = StopReason.Stop).isRecoverableLength(1000, 64))

        val zeroOutputOverflow = Message.Assistant(
            emptyList(),
            StopReason.Length,
            Usage(inputTokens = 90, cacheReadTokens = 9, outputTokens = 0),
        )
        assertTrue(zeroOutputOverflow.isRecoverableLength(contextWindow = 100, maxOutputTokens = null))
        assertTrue(
            zeroOutputOverflow.copy(usage = Usage(inputTokens = 0, cacheReadTokens = 50, cacheWriteTokens = 49, outputTokens = 0))
                .isRecoverableLength(contextWindow = 100, maxOutputTokens = null),
        )
        assertFalse(
            zeroOutputOverflow.copy(usage = Usage(inputTokens = 98, outputTokens = 0))
                .isRecoverableLength(contextWindow = 100, maxOutputTokens = null),
        )
    }
}
