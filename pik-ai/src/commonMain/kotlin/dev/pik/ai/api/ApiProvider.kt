package dev.pik.ai.api

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ProviderResponse
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.StreamOptions
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.Usage
import dev.pik.ai.model.getEnvApiKey
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.ProviderHttpException
import dev.pik.ai.util.ServerSentEvent
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.createDefaultHttpClient
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.normalizeContext
import dev.pik.ai.util.parseRetryAfterHeaders
import dev.pik.ai.util.parseShouldRetryHeader
import dev.pik.ai.util.withProviderRetry
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/**
 * Contract for an LLM wire-protocol adapter (OpenAI Completions, Anthropic Messages, Google Gemini, etc.).
 */
public interface ApiStreamProvider {
    public val api: String

    public fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions = SimpleStreamOptions(),
    ): AssistantMessageEventStream

    public fun close() {}
}

private const val DEFAULT_PROVIDER_MAX_SSE_EVENT_BYTES: Int = 64 * 1024 * 1024
private const val MAX_PROVIDER_ERROR_BODY_BYTES: Int = 64 * 1024

private suspend fun readBoundedProviderErrorBody(channel: ByteReadChannel, maxBytes: Int = MAX_PROVIDER_ERROR_BODY_BYTES): String {
    val buf = ByteArray(minOf(8192, maxBytes.coerceAtLeast(1)))
    val chunks = ArrayList<ByteArray>()
    var total = 0
    while (!channel.isClosedForRead) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) continue
        if (total + n > maxBytes) {
            val keep = (maxBytes - total).coerceAtLeast(0)
            if (keep > 0) {
                chunks.add(buf.copyOf(keep))
                total += keep
            }
            runCatching { channel.cancel() }
            break
        }
        chunks.add(buf.copyOf(n))
        total += n
    }
    if (total == 0) return ""
    if (chunks.size == 1) return chunks[0].decodeToString()
    val combined = ByteArray(total)
    var pos = 0
    for (c in chunks) {
        c.copyInto(combined, pos)
        pos += c.size
    }
    return combined.decodeToString()
}

private class SseHeaderTimeoutState {
    @Volatile
    var headersReceived: Boolean = false

    @Volatile
    var headerTimedOut: Boolean = false
}

internal fun isSafeProviderHeaderToken(name: String): Boolean {
    if (name.isEmpty()) return false
    for (i in 0 until name.length) {
        val c = name[i]
        if (c.code <= 0x20 || c.code >= 0x7F || c == ':' || c == '\r' || c == '\n') return false
    }
    return true
}

internal fun isSafeProviderHeaderValue(value: String): Boolean {
    for (i in 0 until value.length) {
        val c = value[i]
        if (c == '\r' || c == '\n' || c == '\u0000') return false
    }
    return true
}

/**
 * Shared Ktor SSE POST helper used by HTTP-based provider adapters.
 */
internal suspend fun executeSsePost(
    httpClient: HttpClient,
    url: String,
    payload: JsonObject,
    requestHeaders: Map<String, String>,
    model: Model,
    options: StreamOptions,
    onEvent: suspend (ServerSentEvent) -> Unit,
) {
    for ((k, v) in requestHeaders) {
        require(isSafeProviderHeaderToken(k) && isSafeProviderHeaderValue(v)) {
            "Invalid HTTP header name or value containing control characters"
        }
    }
    val finalPayload = options.onPayload?.invoke(payload, model) ?: payload
    val bodyText = PikAiJson.encodeToString(finalPayload)
    val timeoutMs = options.timeoutMs?.takeIf { it > 0L }
    val wrapNoRedirect = httpClient.pluginOrNull(HttpRedirect) != null
    val safeClient = if (wrapNoRedirect) HttpClient(httpClient.engine) { followRedirects = false } else httpClient

    try {
    withProviderRetry(
        maxRetries = options.maxRetries ?: 2,
        maxRetryDelayMs = options.maxRetryDelayMs ?: 60_000L,
    ) {
        val state = SseHeaderTimeoutState()
        coroutineScope {
            var headerTimer: Job? = null
            val requestJob = launch(start = CoroutineStart.LAZY) {
                safeClient.preparePost(url) {
                    if (requestHeaders.keys.none { it.equals("content-type", ignoreCase = true) }) {
                        contentType(ContentType.Application.Json)
                    }
                    headers {
                        requestHeaders.forEach { (k, v) ->
                            remove(k)
                            append(k, v)
                        }
                    }
                    setBody(bodyText)
                }.execute { response ->
                    // `timeoutMs` covers waiting for response headers only, never killing healthy long SSE streams.
                    state.headersReceived = true
                    headerTimer?.cancel()
                    val statusCode = response.status.value
                    val respHeaders = response.headers.entries().associate { (k, v) -> k.lowercase() to v.joinToString(", ") }
                    options.onResponse?.invoke(ProviderResponse(statusCode, respHeaders), model)

                    if (statusCode !in 200..299) {
                        val errBody = readBoundedProviderErrorBody(response.bodyAsChannel())
                        val retryAfter = parseRetryAfterHeaders(respHeaders)
                        val shouldRetry = parseShouldRetryHeader(respHeaders)
                        throw ProviderHttpException(
                            statusCode = statusCode,
                            responseBody = errBody,
                            retryAfterMs = retryAfter,
                            message = "${model.provider} API error ($statusCode): $errBody",
                            shouldRetryOverride = shouldRetry,
                        )
                    }

                    val channel = response.bodyAsChannel()
                    val decoder = SseDecoder(maxEventBytes = DEFAULT_PROVIDER_MAX_SSE_EVENT_BYTES)
                    val buffer = ByteArray(8192)
                    while (!channel.isClosedForRead) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read > 0) {
                            for (ev in decoder.push(buffer, read)) {
                                onEvent(ev)
                            }
                        } else if (read < 0) {
                            break
                        }
                    }
                    for (ev in decoder.end()) {
                        onEvent(ev)
                    }
                }
            }
            if (timeoutMs != null) {
                headerTimer = launch(Dispatchers.Default) {
                    delay(timeoutMs)
                    if (!state.headersReceived) {
                        state.headerTimedOut = true
                        requestJob.cancel(CancellationException("Request timed out after ${timeoutMs}ms"))
                    }
                }
            }
            requestJob.start()
            try {
                requestJob.join()
            } finally {
                headerTimer?.cancel()
            }
        }
        if (state.headerTimedOut) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Request timed out after ${timeoutMs}ms")
        }
    }
    } finally {
        if (wrapNoRedirect) runCatching { safeClient.close() }
    }
}

internal fun mergeRequestHeaders(
    defaults: Map<String, String>,
    modelHeaders: Map<String, String>?,
    optionHeaders: Map<String, String?>?,
): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    fun putCaseInsensitive(key: String, value: String?) {
        val existing = result.keys.firstOrNull { it.equals(key, ignoreCase = true) }
        if (existing != null) result.remove(existing)
        if (value != null) result[key] = value
    }
    defaults.forEach { (k, v) -> putCaseInsensitive(k, v) }
    modelHeaders?.forEach { (k, v) -> putCaseInsensitive(k, v) }
    optionHeaders?.forEach { (k, v) -> putCaseInsensitive(k, v) }
    return result
}

internal fun resolveApiKey(model: Model, options: StreamOptions): String? =
    options.apiKey?.takeIf { it.isNotBlank() } ?: getEnvApiKey(model.provider)

internal fun launchProviderStream(
    scope: CoroutineScope,
    model: Model,
    block: suspend (AssistantMessageEventStream, AssistantMessage) -> Unit,
): AssistantMessageEventStream {
    val stream = AssistantMessageEventStream()
    val initial = AssistantMessage(
        content = emptyList(),
        api = model.api,
        provider = model.provider,
        model = model.id,
        usage = Usage.empty(),
        stopReason = StopReason.PENDING,
        timestamp = currentTimeMillis(),
    )
    val job = scope.launch {
        try {
            block(stream, initial)
        } catch (e: CancellationException) {
            val base = stream.latestPartial() ?: initial
            val aborted = base.copy(
                stopReason = StopReason.ABORTED,
                errorMessage = e.message ?: "Request was aborted",
            )
            stream.send(AssistantMessageEvent.Error(StopReason.ABORTED, aborted))
            stream.end(aborted)
        } catch (e: Throwable) {
            val base = stream.latestPartial() ?: initial
            val failed = base.copy(
                stopReason = StopReason.ERROR,
                errorMessage = e.message ?: e.toString(),
            )
            stream.send(AssistantMessageEvent.Error(StopReason.ERROR, failed))
            stream.end(failed)
        }
    }
    stream.attachJob(job)
    return stream
}

internal fun kmpDefaultApiProviders(
    httpClient: HttpClient,
    scope: CoroutineScope,
): List<ApiStreamProvider> = listOf(
    OpenAiCompletionsApi(httpClient, scope),
    OpenAiResponsesApi(httpClient, scope),
    OpenAiCodexResponsesApi(httpClient, scope),
    AnthropicMessagesApi(httpClient, scope),
    GoogleGenerativeAiApi(httpClient, scope, KnownApi.GOOGLE_GENERATIVE_AI),
    GoogleGenerativeAiApi(httpClient, scope, KnownApi.GOOGLE_VERTEX),
    GoogleInteractionsApi(httpClient, scope),
)

internal expect fun platformDefaultApiProviders(
    httpClient: HttpClient,
    scope: CoroutineScope,
    useOfficialSdks: Boolean,
): List<ApiStreamProvider>

/**
 * Registry mapping [Model.api] identifiers to [ApiStreamProvider] implementations.
 *
 * When [useOfficialSdks] is `true` (default), platforms with official vendor SDKs (e.g. JVM with
 * `com.openai:openai-java` and `com.google.genai:google-genai`) use those SDKs for OpenAI & Gemini.
 * Set [useOfficialSdks] to `false` to force the pure-KMP Ktor HTTP adapters (e.g. for Ktor `MockEngine` tests).
 */
public class ApiRegistry(
    private val httpClient: HttpClient = createDefaultHttpClient(),
    scope: CoroutineScope? = null,
    useOfficialSdks: Boolean = true,
) {
    private val ownsScope: Boolean = scope == null
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val providers = LinkedHashMap<String, ApiStreamProvider>()

    init {
        for (provider in platformDefaultApiProviders(httpClient, this.scope, useOfficialSdks)) {
            register(provider)
        }
    }

    public fun register(provider: ApiStreamProvider) {
        providers[provider.api] = provider
    }

    public fun get(api: String): ApiStreamProvider? = providers[api]

    public fun stream(
        model: Model,
        context: Context,
        options: SimpleStreamOptions = SimpleStreamOptions(),
    ): AssistantMessageEventStream = streamTranscript(model, normalizeContext(context), options)

    public fun streamTranscript(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions = SimpleStreamOptions(),
    ): AssistantMessageEventStream {
        val provider = providers[model.api]
            ?: return launchProviderStream(scope, model) { _, _ ->
                throw IllegalArgumentException("No API provider registered for api: ${model.api}")
            }
        return provider.stream(model, context, options)
    }

    public suspend fun complete(
        model: Model,
        context: Context,
        options: SimpleStreamOptions = SimpleStreamOptions(),
    ): AssistantMessage {
        val s = stream(model, context, options)
        s.discardEventsForResultOnly()
        return s.result()
    }

    public suspend fun completeTranscript(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions = SimpleStreamOptions(),
    ): AssistantMessage {
        val s = streamTranscript(model, context, options)
        s.discardEventsForResultOnly()
        return s.result()
    }

    public fun close() {
        for (provider in providers.values) {
            runCatching { provider.close() }
        }
        if (ownsScope) {
            runCatching { scope.cancel() }
        }
        httpClient.close()
    }
}

/**
 * Scriptable mock provider for deterministic unit and integration testing without network calls.
 * Mirrors TS `@earendil-works/pik-ai` `faux.ts`.
 */
public class FauxProvider(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val responder: suspend (Model, TranscriptContext, SimpleStreamOptions) -> AssistantMessage,
) : ApiStreamProvider {
    override val api: String = KnownApi.FAUX

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val finalMsg = responder(model, context, options)
        if (finalMsg.stopReason == StopReason.ERROR || finalMsg.stopReason == StopReason.ABORTED) {
            stream.send(AssistantMessageEvent.Error(finalMsg.stopReason, finalMsg))
            stream.end(finalMsg)
            return@launchProviderStream
        }

        val blocks = mutableListOf<ContentBlock>()
        var partial = initial.copy(content = emptyList())
        stream.send(AssistantMessageEvent.Start(partial))

        for (block in finalMsg.content) {
            val idx = blocks.size
            when (block) {
                is TextContent -> {
                    blocks.add(TextContent(""))
                    partial = partial.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextStart(idx, partial))
                    blocks[idx] = block
                    partial = partial.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextDelta(idx, block.text, partial))
                    stream.send(AssistantMessageEvent.TextEnd(idx, block.text, partial))
                }
                is ThinkingContent -> {
                    blocks.add(ThinkingContent(""))
                    partial = partial.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingStart(idx, partial))
                    blocks[idx] = block
                    partial = partial.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingDelta(idx, block.thinking, partial))
                    stream.send(AssistantMessageEvent.ThinkingEnd(idx, block.thinking, partial))
                }
                is ToolCall -> {
                    blocks.add(block)
                    partial = partial.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ToolCallStart(idx, partial))
                    stream.send(AssistantMessageEvent.ToolCallDelta(idx, PikAiJson.encodeToString(block.arguments), partial))
                    stream.send(AssistantMessageEvent.ToolCallEnd(idx, block, partial))
                }
                else -> {
                    blocks.add(block)
                }
            }
        }

        val doneMsg = finalMsg.copy(
            api = finalMsg.api.ifEmpty { model.api },
            provider = finalMsg.provider.ifEmpty { model.provider },
            model = finalMsg.model.ifEmpty { model.id },
        )
        stream.send(AssistantMessageEvent.Done(doneMsg.stopReason, doneMsg))
        stream.end(doneMsg)
    }
}

internal fun parseSseJsonObjectOrNull(data: String, maxDepth: Int = 128): JsonObject? {
    return try {
        dev.pik.ai.util.checkJsonNestingDepth(data, maxDepth)
        PikAiJson.parseToJsonElement(data) as? JsonObject
    } catch (_: Exception) {
        null
    }
}
