package dev.pi.ai.api

import dev.pi.ai.model.PiAiJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.ceil

/**
 * Classified Google Interactions API error: user-facing message plus whether a 429 must fail immediately
 * instead of entering provider/agent retry loops.
 *
 * Direct port of TS `packages/ai/src/api/google-interactions-errors.ts`.
 */
public data class GoogleInteractionsError(
    val message: String,
    val final: Boolean,
)

private data class ParsedGoogleErrorBody(
    val message: String,
    val reason: String? = null,
    val quota: ParsedQuotaViolation? = null,
)

private data class ParsedQuotaViolation(
    val allowance: Boolean,
    val limit: Double? = null,
)

private sealed interface GoogleRateLimit {
    data object PerMinute : GoogleRateLimit
    data object NotOnPlan : GoogleRateLimit
    data class Allowance(val explained: Boolean, val resetSeconds: Double?) : GoogleRateLimit
}

private const val GOOGLE_ULTRA_UPGRADE_URL = "https://ai.dev/ultra"
private const val GOOGLE_ULTRA_GUIDE_URL = "https://ai.dev/connect"
private const val GOOGLE_ULTRA_SIGN_IN_AGAIN_HINT = "Please sign in again."
// Google sends a short default Retry-After (such as 30 s) when it has no reset time; only longer values are a reset.
private const val MIN_RESET_SECONDS = 300.0

private val ALLOWANCE_MESSAGE_REGEX = Regex("reached (?:your monthly|today's) .*?(?:allowance|limit)", RegexOption.IGNORE_CASE)
private val SANITIZED_LIMIT_REGEX = Regex(
    "rate limit exceeded(?: for model \\S+)? \\((?:limit: (\\d+) )?(?:tokens|requests|usage|allowance) per (?:month|day)\\)",
    RegexOption.IGNORE_CASE,
)
private val NOT_SUPPORTED_400_REGEX = Regex(
    "not supported for per-user quota|(?:isn't|aren't) supported for this request",
    RegexOption.IGNORE_CASE,
)
private val INSUFFICIENT_SCOPE_REGEX = Regex("insufficient authentication scopes", RegexOption.IGNORE_CASE)
private val OAUTH_CLIENT_UNAUTH_REGEX = Regex("oauth client is not authorized", RegexOption.IGNORE_CASE)
private val ALLOWANCE_QUOTA_ID_REGEX = Regex("Month|Per30Days|Week|PerDay")

/**
 * Classifies a non-2xx response from `POST <baseUrl>/interactions:createPerUserQuota`:
 * Google's message plus an actionable hint, and whether a 429 must fail immediately.
 */
public fun classifyGoogleInteractionsError(
    status: Int,
    headers: Map<String, String>,
    body: String,
    modelId: String,
): GoogleInteractionsError {
    val error = parseGoogleErrorBody(body)
    fun formatMessage(hint: String?): String =
        listOfNotNull(
            status.toString(),
            error.message.takeIf { it.isNotEmpty() },
            hint?.takeIf { it.isNotEmpty() },
        ).joinToString(" ")

    if (status == 429) {
        return when (val limit = classifyGoogleRateLimit(error, headers)) {
            GoogleRateLimit.PerMinute -> GoogleInteractionsError(formatMessage(null), final = false)
            GoogleRateLimit.NotOnPlan -> GoogleInteractionsError(formatMessage(notOnPlanHint(modelId)), final = true)
            is GoogleRateLimit.Allowance -> {
                val resetsIn = limit.resetSeconds?.let(::formatResetDuration)
                val learnMore = "Learn more: $GOOGLE_ULTRA_GUIDE_URL"
                val hint = if (limit.explained) {
                    listOfNotNull(resetsIn?.let { "Resets in $it." }, learnMore).joinToString(" ")
                } else {
                    val resetSuffix = resetsIn?.let { " (resets in $it)" } ?: ""
                    "Monthly Google AI Ultra allowance reached$resetSuffix. Use a Gemini API key until then. $learnMore"
                }
                GoogleInteractionsError(formatMessage(hint), final = true)
            }
        }
    }
    return GoogleInteractionsError(formatMessage(hintForStatus(status, error, modelId)), final = false)
}

private fun classifyGoogleRateLimit(
    error: ParsedGoogleErrorBody,
    headers: Map<String, String>,
): GoogleRateLimit {
    val retryAfterHeader = headers.entries.firstOrNull { it.key.equals("retry-after", ignoreCase = true) }?.value
    val retryAfter = retryAfterHeader?.trim()?.toDoubleOrNull()
    val wait = retryAfter?.takeIf { it.isFinite() && it >= 0.0 }
    val allowanceMessage = ALLOWANCE_MESSAGE_REGEX.containsMatchIn(error.message)
    val sanitized = SANITIZED_LIMIT_REGEX.find(error.message)
    val upgradeOnly = "Please upgrade your tier" in error.message &&
        "Please retry in" !in error.message &&
        wait == null

    if (sanitized?.groupValues?.getOrNull(1) == "0" ||
        (!allowanceMessage && (error.quota?.limit == 0.0 || upgradeOnly))
    ) {
        return GoogleRateLimit.NotOnPlan
    }
    if (allowanceMessage ||
        sanitized != null ||
        error.quota?.allowance == true ||
        (wait != null && wait >= MIN_RESET_SECONDS)
    ) {
        return GoogleRateLimit.Allowance(
            explained = allowanceMessage,
            resetSeconds = wait?.takeIf { it >= MIN_RESET_SECONDS },
        )
    }
    return GoogleRateLimit.PerMinute
}

private fun hintForStatus(status: Int, error: ParsedGoogleErrorBody, modelId: String): String? {
    if (status == 400 && NOT_SUPPORTED_400_REGEX.containsMatchIn(error.message)) {
        return notOnPlanHint(modelId)
    }
    if (status == 401) return GOOGLE_ULTRA_SIGN_IN_AGAIN_HINT
    if (status == 403 &&
        (error.reason == "ACCESS_TOKEN_SCOPE_INSUFFICIENT" || INSUFFICIENT_SCOPE_REGEX.containsMatchIn(error.message))
    ) {
        return GOOGLE_ULTRA_SIGN_IN_AGAIN_HINT
    }
    if (status == 403 &&
        (error.reason == "SERVICE_DISABLED" || OAUTH_CLIENT_UNAUTH_REGEX.containsMatchIn(error.message))
    ) {
        return "The Google AI Ultra plan is currently unavailable in Pi."
    }
    if (status == 402 || status == 403) {
        return "Your Google account does not have an eligible Google AI Ultra plan. Upgrade at $GOOGLE_ULTRA_UPGRADE_URL, or use a Gemini API key."
    }
    return null
}

private fun notOnPlanHint(modelId: String): String =
    "$modelId is not available on the Google AI Ultra plan. Choose another model."

/** `"12d 4h"`, `"5h 18m"` or `"7m"` for a number of seconds, rounded up to whole minutes. */
private fun formatResetDuration(seconds: Double): String {
    val totalMinutes = ceil(seconds / 60.0).toLong().coerceAtLeast(0L)
    val days = totalMinutes / 1440L
    val hours = (totalMinutes % 1440L) / 60L
    val minutes = totalMinutes % 60L
    if (days > 0L) return "${days}d ${hours}h"
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes}m"
}

/**
 * Reads `message`, `ErrorInfo.reason`, and `QuotaFailure` violation from any of the three wire body shapes:
 * a JSON object, a JSON array of `google.rpc.Status` objects, or an SSE `event: error` frame.
 */
private fun parseGoogleErrorBody(body: String): ParsedGoogleErrorBody {
    val trimmed = body.trim()
    val json = if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
        trimmed
    } else {
        trimmed.lineSequence()
            .firstOrNull { it.startsWith("data:") }
            ?.substring(5)
            ?.trim()
    }
    val parsed = if (json != null) {
        runCatching { PiAiJson.parseToJsonElement(json) }.getOrNull()
    } else {
        null
    } ?: return ParsedGoogleErrorBody(message = trimmed)

    val first = when (parsed) {
        is JsonArray -> parsed.firstOrNull() as? JsonObject
        is JsonObject -> parsed
        else -> null
    }
    val errorObj = first?.get("error") as? JsonObject
    val msg = (errorObj?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?: return ParsedGoogleErrorBody(message = trimmed)

    val details = (errorObj["details"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val reason = details.firstOrNull { detail ->
        (detail["@type"] as? JsonPrimitive)?.contentOrNull?.endsWith("google.rpc.ErrorInfo") == true
    }?.get("reason")?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }

    val violations = details.firstOrNull { detail ->
        (detail["@type"] as? JsonPrimitive)?.contentOrNull?.endsWith("google.rpc.QuotaFailure") == true
    }?.get("violations")?.let { it as? JsonArray }?.mapNotNull { it as? JsonObject }.orEmpty()

    fun isAllowanceViolation(v: JsonObject): Boolean {
        val quotaId = (v["quotaId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return false
        return ALLOWANCE_QUOTA_ID_REGEX.containsMatchIn(quotaId)
    }

    val violation = violations.firstOrNull(::isAllowanceViolation) ?: violations.firstOrNull()
    val parsedQuota = if (violation != null) {
        val valPrim = violation["quotaValue"] as? JsonPrimitive
        val limit = when {
            valPrim == null -> null
            valPrim.isString -> valPrim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            else -> valPrim.doubleOrNull
        }?.takeIf { it.isFinite() }
        ParsedQuotaViolation(
            allowance = isAllowanceViolation(violation),
            limit = limit,
        )
    } else {
        null
    }

    return ParsedGoogleErrorBody(
        message = msg,
        reason = reason,
        quota = parsedQuota,
    )
}
