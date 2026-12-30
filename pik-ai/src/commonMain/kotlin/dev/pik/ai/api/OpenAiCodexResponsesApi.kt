package dev.pik.ai.api

import dev.pik.ai.auth.extractChatGptAccountIdFromJwt
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.collapseSystemMessages
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope

private const val DEFAULT_CODEX_BASE_URL = "https://chatgpt.com/backend-api"

/**
 * OpenAI Codex ChatGPT backend streaming API adapter (`openai-codex-responses`).
 * Mirrors TS `packages/ai/src/api/openai-codex-responses.ts`.
 */
public class OpenAiCodexResponsesApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_CODEX_RESPONSES

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val apiKey = resolveApiKey(model, options)
        val mergedHeaders = mergeRequestHeaders(
            defaults = buildMap {
                if (!apiKey.isNullOrBlank()) put("Authorization", "Bearer $apiKey")
                val accountId = options.headers?.entries
                    ?.firstOrNull { it.key.equals("chatgpt-account-id", ignoreCase = true) }
                    ?.value
                    ?: apiKey?.let(::extractChatGptAccountIdFromJwt)
                if (!accountId.isNullOrBlank()) {
                    put("chatgpt-account-id", accountId)
                }
                put("OpenAI-Beta", "responses=experimental")
                put("originator", "pi")
                put("Accept", "text/event-stream")
                options.sessionId?.takeIf { it.isNotBlank() }?.let { put("session_id", it) }
            },
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        if (apiKey == null && mergedHeaders.keys.none { it.equals("authorization", ignoreCase = true) }) {
            throw IllegalStateException("No OAuth token for provider: ${model.provider}. Run `pik auth login openai-codex`.")
        }
        val headers = mergedHeaders

        val normalized = collapseSystemMessages(context)
        val payload = buildOpenAiResponsesPayload(model, normalized, options, codexMode = true)
        val url = resolveCodexUrl(model.baseUrl)
        consumeOpenAiResponsesSse(
            httpClient = httpClient,
            url = url,
            payload = payload,
            headers = headers,
            model = model,
            options = options,
            stream = stream,
            initial = initial,
        )
    }

    internal fun resolveCodexUrl(baseUrl: String): String {
        val raw = baseUrl.ifBlank { DEFAULT_CODEX_BASE_URL }.trimEnd('/')
        return when {
            raw.endsWith("/codex/responses") -> raw
            raw.endsWith("/codex") -> "$raw/responses"
            else -> "$raw/codex/responses"
        }
    }
}
