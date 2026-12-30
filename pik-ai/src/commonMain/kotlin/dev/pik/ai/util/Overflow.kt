package dev.pik.ai.util

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.StopReason

// Narrow regexes compiled without IGNORE_CASE (evaluated strictly against pre-lowercased error text
// and only after fast literal keyword discriminators match).
private val PAT_EXCEEDS_MAX_CTX_LEN = Regex("exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\\d,]+ tokens?|\\s*\\([\\d,]+\\))")
private val PAT_MAX_CTX_LEN_IS = Regex("maximum context length is [\\d,]+ tokens")
private val PAT_INPUT_LONGER_THAN_CTX = Regex("input \\([\\d,]+ tokens\\) is longer than the model'?s context length \\([\\d,]+ tokens\\)")
private val PAT_TOO_LARGE_FOR_MODEL_CTX = Regex("too large for model with [\\d,]+ maximum context length")
private val PAT_PROMPT_TOO_LONG_EXCEEDED_CTX = Regex("prompt too long; exceeded (?:max )?context length")
private val PAT_PROMPT_HAS_CONFIGURED_CTX = Regex("prompt has [\\d,]+ tokens?, but the configured context size is [\\d,]+ tokens?")
private val PAT_MAX_PROMPT_LEN_IS = Regex("maximum prompt length is [\\d,]+")
private val PAT_EXCEEDS_MAX_ALLOWED_INPUT = Regex("exceeds (?:the )?maximum allowed input length of [\\d,]+ tokens?")
private val PAT_DECODED_BODY_EXCEEDS = Regex("decoded body exceeds \\d+ bytes")
private val PAT_EXCEEDS_LIMIT_OF = Regex("exceeds the limit of [\\d,]+")
private val PAT_HTTP_413 = Regex("^(?:[\\w -]+ api error \\(413\\):|413(?:\\s|:|$))")
private val PAT_CEREBRAS_BODYLESS = Regex("^(?:4(?:00|13)\\s*(?:status code)?\\s*\\(no body\\)|cerebras api error \\(4(?:00|13)\\):\\s*$)")

private fun isWordChar(c: Char): Boolean =
    (c in 'a'..'z') || (c in '0'..'9') || c == '_'

private fun hasWordBoundedToken(lower: String, token: String): Boolean {
    var pos = lower.indexOf(token)
    while (pos >= 0) {
        val beforeOk = pos == 0 || !isWordChar(lower[pos - 1])
        val end = pos + token.length
        val afterOk = end >= lower.length || !isWordChar(lower[end])
        if (beforeOk && afterOk) return true
        pos = lower.indexOf(token, pos + 1)
    }
    return false
}

/** Linear O(N) exact equivalent of `Regex("input token count.*exceeds the maximum")` (same-line). */
private fun hasInputTokenCountExceedsLine(lower: String): Boolean {
    val len = lower.length
    var lineStart = 0
    while (lineStart < len) {
        var lineEnd = lineStart
        while (lineEnd < len && lower[lineEnd] != '\n' && lower[lineEnd] != '\r') lineEnd++
        if (lineEnd > lineStart) {
            val line = if (lineStart == 0 && lineEnd == len) lower else lower.substring(lineStart, lineEnd)
            val idx = line.indexOf("input token count")
            if (idx >= 0 && line.indexOf("exceeds the maximum", startIndex = idx + "input token count".length) >= 0) {
                return true
            }
        }
        lineStart = lineEnd + 1
    }
    return false
}

private fun isNonOverflowError(lower: String): Boolean =
    lower.startsWith("throttling error:") ||
        lower.startsWith("service unavailable:") ||
        "rate limit" in lower ||
        "too many requests" in lower

private fun matchesOverflowErrorMessage(err: String, provider: String): Boolean {
    val lower = err.lowercase()
    if (isNonOverflowError(lower)) return false

    // Fast literal discriminator cover set: every one of the 28 provider overflow patterns
    // must contain at least one of these short ASCII literals, avoiding NFA backtracking on
    // non-matching errors (typically 100x-300x faster than scanning 28 regexes).
    val hasContext = "context" in lower
    val hasLength = "length" in lower
    val hasToken = "token" in lower
    val hasExceeds = "exceeds" in lower

    if (hasContext) {
        if ("exceeds the context window" in lower ||
            "context window exceeded" in lower ||
            "exceeds the available context size" in lower ||
            "greater than the context length" in lower ||
            "context window exceeds limit" in lower ||
            "model_context_window_exceeded" in lower ||
            "context_length_exceeded" in lower ||
            "context length exceeded" in lower ||
            "context_length exceeded" in lower ||
            "context length_exceeded" in lower
        ) return true
        if (hasLength && (
                PAT_EXCEEDS_MAX_CTX_LEN.containsMatchIn(lower) ||
                PAT_MAX_CTX_LEN_IS.containsMatchIn(lower) ||
                PAT_INPUT_LONGER_THAN_CTX.containsMatchIn(lower) ||
                PAT_TOO_LARGE_FOR_MODEL_CTX.containsMatchIn(lower) ||
                PAT_PROMPT_TOO_LONG_EXCEEDED_CTX.containsMatchIn(lower)
            )
        ) return true
        if ("configured context size is " in lower && PAT_PROMPT_HAS_CONFIGURED_CTX.containsMatchIn(lower)) return true
    }

    if (hasLength) {
        if ("prompt exceeds max length" in lower ||
            "reduce the length of the messages" in lower ||
            "range of input length should be" in lower
        ) return true
        if ("maximum prompt length is " in lower && PAT_MAX_PROMPT_LEN_IS.containsMatchIn(lower)) return true
        if ("maximum allowed input length of " in lower && PAT_EXCEEDS_MAX_ALLOWED_INPUT.containsMatchIn(lower)) return true
    }

    if (hasToken) {
        if ("exceeded model token limit" in lower ||
            "too many tokens" in lower ||
            "token limit exceeded" in lower
        ) return true
        if ("input token count" in lower && hasExceeds && hasInputTokenCountExceedsLine(lower)) return true
    }

    if ("too long" in lower) {
        if ("prompt is too long" in lower ||
            "prompt too long" in lower ||
            "input is too long for requested model" in lower
        ) return true
    }

    if (hasExceeds) {
        if ("decoded body exceeds " in lower && PAT_DECODED_BODY_EXCEEDS.containsMatchIn(lower)) return true
        if ("exceeds the limit of " in lower && PAT_EXCEEDS_LIMIT_OF.containsMatchIn(lower)) return true
    }

    if ("request_too_large" in lower && hasWordBoundedToken(lower, "request_too_large")) {
        return true
    }

    if (lower.startsWith("413") || "api error (413):" in lower) {
        if (PAT_HTTP_413.containsMatchIn(lower)) return true
    }

    if (provider == "cerebras" &&
        (lower.startsWith("400") || lower.startsWith("413") || lower.startsWith("cerebras api error ("))
    ) {
        if (PAT_CEREBRAS_BODYLESS.containsMatchIn(lower)) return true
    }

    return false
}

/**
 * Checks whether an [AssistantMessage] represents a context-window overflow across major providers.
 * Mirrors TS `@earendil-works/pik-ai` `isContextOverflow`.
 */
public fun isContextOverflow(message: AssistantMessage, contextWindow: Int? = null): Boolean {
    if (message.stopReason == StopReason.ERROR && !message.errorMessage.isNullOrEmpty()) {
        if (matchesOverflowErrorMessage(message.errorMessage, message.provider)) return true
    }

    if (contextWindow != null && contextWindow > 0 && message.stopReason == StopReason.STOP) {
        val inputTokens = message.usage.input + message.usage.cacheRead + message.usage.cacheWrite
        if (inputTokens > contextWindow) return true
    }

    if (contextWindow != null && contextWindow > 0 && message.stopReason == StopReason.LENGTH && message.usage.output == 0L) {
        val inputTokens = message.usage.input + message.usage.cacheRead + message.usage.cacheWrite
        if (inputTokens >= (contextWindow * 0.99).toLong()) return true
    }

    return false
}

/**
 * Checks whether a length stop ended below the caller's desired output limit (recoverable via compact-and-retry).
 */
public fun isRecoverableLength(message: AssistantMessage, desiredMaxOutput: Int): Boolean =
    message.stopReason == StopReason.LENGTH && desiredMaxOutput > 0 && message.usage.output < desiredMaxOutput
