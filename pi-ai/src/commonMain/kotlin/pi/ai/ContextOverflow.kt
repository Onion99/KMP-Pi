package pi.ai

private val NON_OVERFLOW_PATTERNS = listOf(
    Regex("^(?:throttling error|service unavailable):", RegexOption.IGNORE_CASE),
    Regex("rate limit", RegexOption.IGNORE_CASE),
    Regex("too many requests", RegexOption.IGNORE_CASE),
)

private val OVERFLOW_PATTERNS = listOf(
    Regex("prompt (?:is )?too long", RegexOption.IGNORE_CASE),
    Regex("prompt exceeds max length", RegexOption.IGNORE_CASE),
    Regex("(?:^|[^a-z0-9_])request_too_large(?:$|[^a-z0-9_])", RegexOption.IGNORE_CASE),
    Regex("decoded body exceeds \\d+ bytes", RegexOption.IGNORE_CASE),
    Regex("input is too long for requested model", RegexOption.IGNORE_CASE),
    Regex("exceeds the context window", RegexOption.IGNORE_CASE),
    Regex(
        "exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\\d,]+ tokens?|\\s*\\([\\d,]+\\))",
        RegexOption.IGNORE_CASE,
    ),
    Regex("context window exceeded", RegexOption.IGNORE_CASE),
    Regex("input token count.*exceeds the maximum", RegexOption.IGNORE_CASE),
    Regex("maximum prompt length is \\d+", RegexOption.IGNORE_CASE),
    Regex("reduce the length of the messages", RegexOption.IGNORE_CASE),
    Regex("maximum context length is \\d+ tokens", RegexOption.IGNORE_CASE),
    Regex("exceeds (?:the )?maximum allowed input length of [\\d,]+ tokens?", RegexOption.IGNORE_CASE),
    Regex("input \\(\\d+ tokens\\) is longer than the model'?s context length \\(\\d+ tokens\\)", RegexOption.IGNORE_CASE),
    Regex("exceeds the limit of \\d+", RegexOption.IGNORE_CASE),
    Regex("exceeds the available context size", RegexOption.IGNORE_CASE),
    Regex("greater than the context length", RegexOption.IGNORE_CASE),
    Regex("context window exceeds limit", RegexOption.IGNORE_CASE),
    Regex("exceeded model token limit", RegexOption.IGNORE_CASE),
    Regex("too large for model with \\d+ maximum context length", RegexOption.IGNORE_CASE),
    Regex("prompt has [\\d,]+ tokens?, but the configured context size is [\\d,]+ tokens?", RegexOption.IGNORE_CASE),
    Regex("model_context_window_exceeded", RegexOption.IGNORE_CASE),
    Regex("prompt too long; exceeded (?:max )?context length", RegexOption.IGNORE_CASE),
    Regex("range of input length should be", RegexOption.IGNORE_CASE),
    Regex("context[_ ]length[_ ]exceeded", RegexOption.IGNORE_CASE),
    Regex("too many tokens", RegexOption.IGNORE_CASE),
    Regex("token limit exceeded", RegexOption.IGNORE_CASE),
    Regex("^(?:[\\w -]+ API error \\(413\\):|413(?:\\s|:|$))", RegexOption.IGNORE_CASE),
)

private val OVERFLOW_FAILURE_CODES = setOf("context_length_exceeded", "context_window_exceeded")

/**
 * Classifies provider error messages that indicate context-window or request-size overflow,
 * excluding throttling and rate-limit diagnostics.
 */
fun isContextOverflowErrorMessage(message: String): Boolean {
    if (message.isBlank()) return false
    if (NON_OVERFLOW_PATTERNS.any { it.containsMatchIn(message) }) return false
    return OVERFLOW_FAILURE_CODES.any { message.contains(it, ignoreCase = true) } ||
        OVERFLOW_PATTERNS.any { it.containsMatchIn(message) }
}

/** Whether a model failure represents a context-window or request-size overflow. */
fun ModelFailure.isContextOverflow(): Boolean = this is ModelFailure.Provider && (
    code in OVERFLOW_FAILURE_CODES || isContextOverflowErrorMessage(message)
)

/**
 * Whether an assistant reply ended in a recoverable length stop (either zero-output context
 * exhaustion or truncation strictly below [maxOutputTokens]).
 */
fun Message.Assistant.isRecoverableLength(contextWindow: Int, maxOutputTokens: Int?): Boolean {
    if (stopReason != StopReason.Length) return false
    val reported = usage ?: return false
    val output = reported.outputTokens ?: return false
    if (contextWindow > 0 && output == 0L) {
        val input = reported.inputTokens
        val cacheRead = reported.cacheReadTokens
        val cacheWrite = reported.cacheWriteTokens
        val prompt = if (input != null || cacheRead != null || cacheWrite != null) {
            val left = (input ?: 0L).coerceAtLeast(0L)
            val mid = (cacheRead ?: 0L).coerceAtLeast(0L)
            val right = (cacheWrite ?: 0L).coerceAtLeast(0L)
            val sum1 = left + minOf(mid, Long.MAX_VALUE - left)
            sum1 + minOf(right, Long.MAX_VALUE - sum1)
        } else {
            (reported.totalTokens ?: 0L).coerceAtLeast(0L)
        }
        val threshold = (contextWindow.toLong() * 99L + 99L) / 100L
        if (prompt >= threshold) return true
    }
    return maxOutputTokens != null && maxOutputTokens > 0 && output in 0L until maxOutputTokens.toLong()
}
