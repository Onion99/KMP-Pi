package pi.provider.http

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason

data class OpenAiChatModel(
    val id: ModelId,
    val contextWindow: Int,
    val maxOutputTokens: Int,
    val supportsTools: Boolean = true,
) {
    init {
        require(id.provider.isNotBlank() && id.id.isNotBlank()) { "The model provider and ID must be set" }
        require(maxOutputTokens in 1..contextWindow) { "The output limit must fit in the model context window" }
    }
}

/** Streams a single configured model. The host owns [client] and its engine and timeout settings. */
class OpenAiChatCompletionsProvider(
    private val client: HttpClient,
    private val endpoint: Url,
    val model: OpenAiChatModel,
    private val apiKey: String? = null,
    private val maxRetries: Int = 0,
) : ModelProvider {
    init {
        require(endpoint.protocol == URLProtocol.HTTP || endpoint.protocol == URLProtocol.HTTPS) {
            "The Chat Completions endpoint must use HTTP or HTTPS"
        }
        require(maxRetries >= 0) { "The retry count must be non-negative" }
    }

    override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
        val chatRequest = request.withReplayableHistory()
        val requestError = validate(chatRequest)
        if (requestError != null) {
            emit(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(requestError))))
            return@flow
        }
        val body = chatRequest.chatRequestBody(model.maxOutputTokens)
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val completion = ChatCompletionStream(model.supportsTools)
            var error: ChatCompletionFailure? = null
            flow {
                val message = readResponse(body, completion) { emit(it) }
                emit(ModelEvent.Finished(message))
            }.catch { error = it.toChatFailure() }.collect { emit(it) }
            val failure = error ?: break
            val retryDelay = failure.retryDelayMillis
            if (retryDelay == null || retries >= maxRetries || completion.hasProgress) {
                emit(ModelEvent.Finished(completion.failed(failure.failure)))
                break
            }
            retries++
            delay(retryDelay)
        }
    }

    private fun validate(request: ModelRequest): ModelFailure.Provider? {
        val problem = when {
            request.model != model.id -> "The request model does not match the configured Chat Completions model"
            !model.supportsTools && (request.tools.isNotEmpty() || request.messages.any(::hasToolHistory)) ->
                "The configured Chat Completions model does not support tools"
            else -> return null
        }
        return ModelFailure.Provider(problem, "invalid_request")
    }

    private suspend fun readResponse(
        body: String,
        completion: ChatCompletionStream,
        emit: suspend (ModelEvent.Delta) -> Unit,
    ): Message.Assistant = client.preparePost(endpoint) {
        expectSuccess = false
        contentType(ContentType.Application.Json)
        accept(ContentType.Text.EventStream)
        apiKey?.takeIf(String::isNotBlank)?.let { bearerAuth(it) }
        setBody(body)
    }.execute { response ->
        if (response.status.value !in 200..299) throw response.chatFailure()
        if (response.mediaType() != "text/event-stream") invalidResponse("Chat Completions did not return an SSE stream")
        completion.read(response.bodyAsChannel(), response.expectedLength(), emit)
    }
}

private fun hasToolHistory(message: Message): Boolean = when (message) {
    is Message.ToolResult -> true
    is Message.Assistant -> message.content.any { it is ContentBlock.ToolCall }
    else -> false
}

private suspend fun HttpResponse.chatFailure(): ChatCompletionFailure {
    val statusCode = status.value
    val category = when (statusCode) {
        401, 403 -> ChatProviderError.AUTHENTICATION
        408, 504 -> ChatProviderError.TIMEOUT
        413 -> ChatProviderError.CONTEXT_LIMIT
        429 -> readChatError()?.category() ?: ChatProviderError.RATE_LIMIT
        500, 502, 503 -> ChatProviderError.UNAVAILABLE
        400, 422 -> readChatError()?.category()
        else -> null
    }
    return category?.failure(retryDelayMillis()) ?: ChatCompletionFailure(
        ModelFailure.Provider("Chat Completions returned HTTP $statusCode", "http_$statusCode"),
    )
}

private fun HttpResponse.retryDelayMillis(): Long? {
    val value = headers[HttpHeaders.RetryAfter] ?: return DEFAULT_RETRY_DELAY_MILLIS
    val seconds = value.trim().toLongOrNull() ?: return null
    return if (seconds in 0..10) seconds * 1000 else null
}

private suspend fun HttpResponse.readChatError(): ChatError? {
    if (mediaType() != "application/json") return null
    val body = bodyAsChannel()
    val buffer = ByteArray(8193)
    var bytesRead = 0
    while (bytesRead < buffer.size) {
        val count = body.readAvailable(buffer, offset = bytesRead)
        if (count < 0) break
        bytesRead += count
    }
    if (bytesRead == buffer.size) return null
    return try {
        chatJson.decodeFromString<ChatErrorEnvelope>(buffer.decodeToString(endIndex = bytesRead)).error
    } catch (_: SerializationException) {
        null
    }
}

private fun HttpResponse.mediaType(): String? = headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()?.lowercase()

private fun HttpResponse.expectedLength(): Long? {
    if (headers[HttpHeaders.ContentEncoding] != null || headers[HttpHeaders.TransferEncoding] != null) return null
    return headers[HttpHeaders.ContentLength]?.toLongOrNull()
}

private fun Throwable.toChatFailure(): ChatCompletionFailure = when (this) {
    is CancellationException -> throw this
    is ChatCompletionFailure -> this
    is Exception -> {
        val timeout = generateSequence<Throwable>(this) { it.cause }.take(8).any {
            it is ConnectTimeoutException || it is SocketTimeoutException || it is HttpRequestTimeoutException
        }
        if (timeout) ChatProviderError.TIMEOUT.failure()
        else ChatCompletionFailure(ModelFailure.Stream("The Chat Completions stream ended unexpectedly"))
    }
    else -> throw this
}
