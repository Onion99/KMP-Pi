package dev.pi.ai.util

import kotlinx.coroutines.delay
import kotlin.math.min
import kotlin.math.pow

public class ProviderHttpException(
    public val statusCode: Int,
    public val responseBody: String,
    public val retryAfterMs: Long? = null,
    message: String = "HTTP $statusCode: $responseBody",
) : Exception(message)

public fun isRetryableStatus(statusCode: Int): Boolean =
    statusCode == 408 || statusCode == 409 || statusCode == 429 || statusCode >= 500

public fun parseRetryAfterMs(headerValue: String?): Long? {
    val trimmed = headerValue?.trim() ?: return null
    val seconds = trimmed.toDoubleOrNull() ?: return null
    if (!seconds.isFinite() || seconds < 0.0) return null
    return (seconds * 1000.0).toLong()
}

public suspend fun <T> withProviderRetry(
    maxRetries: Int = 2,
    baseDelayMs: Long = 1000L,
    maxRetryDelayMs: Long = 60_000L,
    block: suspend () -> T,
): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: ProviderHttpException) {
            if (!isRetryableStatus(e.statusCode) || attempt >= maxRetries) {
                throw e
            }
            val computedDelay = e.retryAfterMs ?: (baseDelayMs * 2.0.pow(attempt)).toLong()
            if (maxRetryDelayMs > 0L && computedDelay > maxRetryDelayMs) {
                throw ProviderHttpException(
                    statusCode = e.statusCode,
                    responseBody = e.responseBody,
                    retryAfterMs = e.retryAfterMs,
                    message = "${e.message} (requested retry delay ${computedDelay}ms exceeds cap ${maxRetryDelayMs}ms)",
                )
            }
            delay(min(computedDelay.coerceAtLeast(100L), if (maxRetryDelayMs > 0L) maxRetryDelayMs else computedDelay))
            attempt++
        }
    }
}
