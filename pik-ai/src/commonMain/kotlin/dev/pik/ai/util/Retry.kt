package dev.pik.ai.util

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.StopReason
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.math.min
import kotlin.random.Random

private const val MAX_PARSED_RETRY_AFTER_MS: Long = 24L * 60L * 60L * 1000L

public class ProviderHttpException(
    public val statusCode: Int,
    public val responseBody: String,
    public val retryAfterMs: Long? = null,
    message: String = "HTTP $statusCode: $responseBody",
    public val shouldRetryOverride: Boolean? = null,
) : Exception(message)

public fun isRetryableStatus(statusCode: Int): Boolean =
    statusCode == 408 ||
        statusCode == 409 ||
        statusCode == 429 ||
        (statusCode >= 500 && statusCode != 501 && statusCode != 505 && statusCode != 511)

private val NON_RETRYABLE_PROVIDER_LIMIT_ERROR_REGEX = Regex(
    listOf(
        "GoUsageLimitError",
        "FreeUsageLimitError",
        "Monthly usage limit reached",
        "available balance",
        "insufficient_quota",
        "out of budget",
        "quota exceeded",
        "billing",
        "subscription_sharing_usage_limit_exceeded",
        "subscription_sharing_workplace_individual_usage_limit_exceeded",
        """"code"\s*:\s*"?1308(?![0-9])""",
        "Monthly Google AI Ultra allowance reached",
        "is not available on the Google AI Ultra plan",
    ).joinToString("|"),
    RegexOption.IGNORE_CASE,
)

/**
 * Linear O(N) exact equivalent of `Regex("reached (?:your monthly|today's) .*?(?:allowance|limit)", IGNORE_CASE)`
 * (without DOT_MATCHES_ALL), immune to quadratic backtracking on repeated prefixes.
 */
internal fun hasReachedAllowanceLimitLine(text: String): Boolean {
    val len = text.length
    var lineStart = 0
    while (lineStart < len) {
        var lineEnd = lineStart
        while (lineEnd < len && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
        if (lineEnd > lineStart) {
            val line = if (lineStart == 0 && lineEnd == len) text else text.substring(lineStart, lineEnd)
            val idxMonthly = line.indexOf("reached your monthly ", ignoreCase = true)
            val idxToday = line.indexOf("reached today's ", ignoreCase = true)
            val afterPrefix = when {
                idxMonthly >= 0 && (idxToday < 0 || idxMonthly <= idxToday) -> idxMonthly + "reached your monthly ".length
                idxToday >= 0 -> idxToday + "reached today's ".length
                else -> -1
            }
            if (afterPrefix >= 0) {
                if (line.indexOf("allowance", startIndex = afterPrefix, ignoreCase = true) >= 0 ||
                    line.indexOf("limit", startIndex = afterPrefix, ignoreCase = true) >= 0
                ) {
                    return true
                }
            }
        }
        lineStart = lineEnd + 1
    }
    return false
}

private val TRANSIENT_PROVIDER_ERROR_SUBSTRINGS = listOf(
    "rate limit",
    "too many requests",
    "overloaded",
    "timeout",
    "timed out",
    "connection reset",
    "temporarily unavailable",
)

private val TRANSIENT_HTTP_STATUS_CODES = arrayOf("429", "500", "502", "503", "504", "520", "524", "525")

private fun containsTransientHttpStatusCode(lower: String): Boolean {
    val len = lower.length
    for (code in TRANSIENT_HTTP_STATUS_CODES) {
        var idx = lower.indexOf(code)
        while (idx >= 0) {
            val prevOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
            val after = idx + code.length
            val nextOk = after >= len || !lower[after].isLetterOrDigit()
            if (prevOk && nextOk) {
                // Reject obvious non-HTTP-status numeric contexts like "offset 429" or "line 500"
                val beforeCtx = if (idx >= 7) lower.substring(idx - 7, idx) else lower.substring(0, idx)
                val looksLikePos = beforeCtx.endsWith("offset ") || beforeCtx.endsWith("line ") || beforeCtx.endsWith("col ")
                if (!looksLikePos) return true
            }
            idx = lower.indexOf(code, startIndex = idx + 1)
        }
    }
    return false
}

/**
 * Classifies whether a failed provider error message represents a transient error that is safe
 * to auto-retry at the agent level. Rejects non-retryable quota/plan limits (including Google AI
 * Ultra monthly allowance and models outside the plan).
 */
public fun isRetryableProviderErrorMessage(errorMessage: String?): Boolean {
    if (errorMessage.isNullOrBlank()) return false
    if (hasReachedAllowanceLimitLine(errorMessage)) return false
    if (NON_RETRYABLE_PROVIDER_LIMIT_ERROR_REGEX.containsMatchIn(errorMessage)) return false
    val lower = errorMessage.lowercase()
    return TRANSIENT_PROVIDER_ERROR_SUBSTRINGS.any { it in lower } || containsTransientHttpStatusCode(lower)
}

public fun isRetryableAssistantError(message: AssistantMessage): Boolean =
    message.stopReason == StopReason.ERROR && isRetryableProviderErrorMessage(message.errorMessage)

/**
 * Parses an HTTP `Retry-After` header value in either delta-seconds (`"1.5"`) or RFC 9110 HTTP-date
 * (`"Wed, 21 Oct 2026 07:28:00 GMT"`) format into a non-negative delay in milliseconds.
 */
public fun parseRetryAfterMs(headerValue: String?, nowMs: Long = currentTimeMillis()): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toDoubleOrNull()
    if (seconds != null) {
        if (!seconds.isFinite() || seconds < 0.0) return null
        val ms = seconds * 1000.0
        if (ms >= MAX_PARSED_RETRY_AFTER_MS.toDouble()) return MAX_PARSED_RETRY_AFTER_MS
        return ms.toLong()
    }
    val targetEpochMs = parseHttpDateEpochMs(trimmed) ?: return null
    return (targetEpochMs - nowMs).coerceIn(0L, MAX_PARSED_RETRY_AFTER_MS)
}

/**
 * Resolves server-requested retry delay from lowercase HTTP response headers, preferring `retry-after-ms`
 * over `retry-after` (matching OpenAI/Anthropic SDK behavior).
 */
public fun parseRetryAfterHeaders(
    headers: Map<String, String>,
    nowMs: Long = currentTimeMillis(),
): Long? {
    val retryAfterMsRaw = headers["retry-after-ms"]
        ?: headers.entries.firstOrNull { it.key.equals("retry-after-ms", ignoreCase = true) }?.value
    if (!retryAfterMsRaw.isNullOrBlank()) {
        val ms = retryAfterMsRaw.trim().toDoubleOrNull()
        if (ms != null && ms.isFinite() && ms >= 0.0) {
            return if (ms >= MAX_PARSED_RETRY_AFTER_MS.toDouble()) MAX_PARSED_RETRY_AFTER_MS else ms.toLong()
        }
    }
    val retryAfterRaw = headers["retry-after"]
        ?: headers.entries.firstOrNull { it.key.equals("retry-after", ignoreCase = true) }?.value
    return parseRetryAfterMs(retryAfterRaw, nowMs)
}

/**
 * Parses `x-should-retry` (`"true"` / `"false"`) override header used by OpenAI/Anthropic gateways.
 */
public fun parseShouldRetryHeader(headers: Map<String, String>): Boolean? {
    val raw = (
        headers["x-should-retry"]
            ?: headers.entries.firstOrNull { it.key.equals("x-should-retry", ignoreCase = true) }?.value
        )?.trim()?.lowercase()
    return when (raw) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

public suspend fun <T> withProviderRetry(
    maxRetries: Int = 2,
    baseDelayMs: Long = 1000L,
    maxRetryDelayMs: Long = 60_000L,
    jitterRatio: Double = 0.25,
    randomProvider: () -> Double = Random::nextDouble,
    block: suspend () -> T,
): T {
    val safeMaxRetries = maxRetries.coerceAtLeast(0)
    val safeBaseDelay = baseDelayMs.coerceAtLeast(1L)
    val safeJitter = jitterRatio.coerceIn(0.0, 0.9)
    var attempt = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return block()
        } catch (e: ProviderHttpException) {
            val retryable = e.shouldRetryOverride ?: isRetryableStatus(e.statusCode)
            if (!retryable || attempt >= safeMaxRetries) {
                throw e
            }
            val serverDelay = e.retryAfterMs
            val sleepMs = if (serverDelay != null) {
                if (maxRetryDelayMs > 0L && serverDelay > maxRetryDelayMs) {
                    throw ProviderHttpException(
                        statusCode = e.statusCode,
                        responseBody = e.responseBody,
                        retryAfterMs = e.retryAfterMs,
                        message = "${e.message} (requested retry delay ${serverDelay}ms exceeds cap ${maxRetryDelayMs}ms)",
                        shouldRetryOverride = e.shouldRetryOverride,
                    )
                }
                serverDelay.coerceAtLeast(0L)
            } else {
                val expShift = attempt.coerceAtMost(30)
                val rawBackoff = if (safeBaseDelay > (Long.MAX_VALUE shr expShift)) {
                    Long.MAX_VALUE
                } else {
                    safeBaseDelay shl expShift
                }
                val capped = if (maxRetryDelayMs > 0L) min(rawBackoff, maxRetryDelayMs) else rawBackoff
                val factor = if (safeJitter > 0.0) {
                    1.0 - (randomProvider().coerceIn(0.0, 1.0) * safeJitter)
                } else {
                    1.0
                }
                val jittered = (capped * factor).toLong()
                jittered.coerceAtLeast(min(100L, capped))
            }
            if (sleepMs > 0L) {
                delay(sleepMs)
            }
            attempt++
        }
    }
}

/**
 * Pure-KMP RFC 9110 HTTP-date parser (IMF-fixdate `Wed, 21 Oct 2026 07:28:00 GMT` and asctime).
 */
private val HTTP_DATE_WHITESPACE_REGEX: Regex = Regex("\\s+")

internal fun parseHttpDateEpochMs(raw: String): Long? {
    val tokens = raw.trim().split(HTTP_DATE_WHITESPACE_REGEX).filter { it.isNotEmpty() }
    val day: Int
    val month: Int
    val year: Int
    val timeToken: String
    if (tokens.size == 6 && (tokens[5].equals("GMT", ignoreCase = true) || tokens[5].equals("UTC", ignoreCase = true))) {
        // IMF-fixdate: Wed, 21 Oct 2026 07:28:00 GMT
        day = tokens[1].toIntOrNull() ?: return null
        month = parseMonthAbbrev(tokens[2]) ?: return null
        year = tokens[3].toIntOrNull() ?: return null
        timeToken = tokens[4]
    } else if (tokens.size == 5) {
        // ANSI C asctime: Wed Oct 21 07:28:00 2026
        month = parseMonthAbbrev(tokens[1]) ?: return null
        day = tokens[2].toIntOrNull() ?: return null
        timeToken = tokens[3]
        year = tokens[4].toIntOrNull() ?: return null
    } else {
        return null
    }

    val timeParts = timeToken.split(':')
    if (timeParts.size != 3) return null
    val hour = timeParts[0].toIntOrNull() ?: return null
    val minute = timeParts[1].toIntOrNull() ?: return null
    val second = timeParts[2].toIntOrNull() ?: return null
    if (year < 1970 || year > 9999) return null
    if (month !in 1..12) return null
    if (day !in 1..daysInMonth(year, month)) return null
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null

    val days = daysSinceUnixEpoch(year, month, day)
    val clampedSec = second.coerceAtMost(59)
    val totalSec = days * 86_400L + hour * 3600L + minute * 60L + clampedSec
    return totalSec * 1000L
}

private fun parseMonthAbbrev(token: String): Int? = when (token.lowercase()) {
    "jan" -> 1
    "feb" -> 2
    "mar" -> 3
    "apr" -> 4
    "may" -> 5
    "jun" -> 6
    "jul" -> 7
    "aug" -> 8
    "sep" -> 9
    "oct" -> 10
    "nov" -> 11
    "dec" -> 12
    else -> null
}

private fun isLeapYear(year: Int): Boolean =
    (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    1, 3, 5, 7, 8, 10, 12 -> 31
    4, 6, 9, 11 -> 30
    2 -> if (isLeapYear(year)) 29 else 28
    else -> 0
}

/** Howard Hinnant's civil-from-days inverse algorithm (exact Gregorian proleptic days since 1970-01-01). */
private fun daysSinceUnixEpoch(year: Int, month: Int, day: Int): Long {
    val y = year.toLong() - if (month <= 2) 1L else 0L
    val era = (if (y >= 0L) y else y - 399L) / 400L
    val yoe = y - era * 400L
    val doy = (153L * (month + if (month > 2) -3 else 9) + 2L) / 5L + day - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    return era * 146_097L + doe - 719_468L
}
