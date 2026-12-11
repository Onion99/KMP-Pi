package pi.provider.http

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import pi.ai.ModelFailure
import pi.ai.isContextOverflowErrorMessage

internal val chatJson = Json { ignoreUnknownKeys = true }
internal const val DEFAULT_RETRY_DELAY_MILLIS = 250L

internal class ChatCompletionFailure(
    val failure: ModelFailure,
    val retryDelayMillis: Long? = null,
) : Exception()

internal fun invalidResponse(message: String): Nothing =
    throw ChatCompletionFailure(ModelFailure.InvalidResponse(message))

internal enum class ChatProviderError(
    private val code: String,
    private val message: String,
    private val retryable: Boolean = false,
) {
    AUTHENTICATION("authentication", "Chat Completions denied access"),
    CONTEXT_LIMIT("context_length_exceeded", "Chat Completions rejected the input size"),
    QUOTA("insufficient_quota", "Chat Completions reported insufficient quota"),
    RATE_LIMIT("rate_limit", "Chat Completions rate limit exceeded", retryable = true),
    TIMEOUT("timeout", "Chat Completions request timed out", retryable = true),
    UNAVAILABLE("unavailable", "Chat Completions is temporarily unavailable", retryable = true),
    CONTENT_FILTER("content_filter", "Chat Completions filtered the response"),
    REMOTE_ERROR("remote_error", "Chat Completions reported an error"),
    ;

    fun failure(retryDelayMillis: Long? = DEFAULT_RETRY_DELAY_MILLIS): ChatCompletionFailure =
        ChatCompletionFailure(ModelFailure.Provider(message, code), retryDelayMillis.takeIf { retryable })
}

@Serializable
internal data class ChatErrorEnvelope(val error: ChatError? = null)

@Serializable
internal data class ChatError(
    val code: JsonPrimitive? = null,
    val type: String? = null,
    val message: String? = null,
) {
    fun category(): ChatProviderError? = categoryOf(code?.contentOrNull)
        ?: categoryOf(type)
        ?: message?.takeIf(::isContextOverflowErrorMessage)?.let { ChatProviderError.CONTEXT_LIMIT }

    private fun categoryOf(code: String?): ChatProviderError? = when (code) {
        "invalid_api_key", "authentication_error", "permission_denied" -> ChatProviderError.AUTHENTICATION
        "context_length_exceeded", "context_window_exceeded" -> ChatProviderError.CONTEXT_LIMIT
        "insufficient_quota" -> ChatProviderError.QUOTA
        "rate_limit_exceeded", "rate_limit_error" -> ChatProviderError.RATE_LIMIT
        "timeout", "request_timeout" -> ChatProviderError.TIMEOUT
        "server_error", "service_unavailable" -> ChatProviderError.UNAVAILABLE
        "content_filter" -> ChatProviderError.CONTENT_FILTER
        else -> null
    }
}
