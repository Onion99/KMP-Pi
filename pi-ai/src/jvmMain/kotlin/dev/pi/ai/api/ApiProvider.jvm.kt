package dev.pi.ai.api

import dev.pi.ai.model.KnownApi
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope

internal actual fun platformDefaultApiProviders(
    httpClient: HttpClient,
    scope: CoroutineScope,
    useOfficialSdks: Boolean,
): List<ApiStreamProvider> = if (useOfficialSdks) {
    listOf(
        OpenAiSdkCompletionsApi(scope),
        OpenAiSdkResponsesApi(scope),
        OpenAiCodexResponsesApi(httpClient, scope),
        AnthropicMessagesApi(httpClient, scope),
        GoogleGenAiSdkApi(KnownApi.GOOGLE_GENERATIVE_AI, scope),
        GoogleGenAiSdkApi(KnownApi.GOOGLE_VERTEX, scope),
    )
} else {
    listOf(
        OpenAiCompletionsApi(httpClient, scope),
        OpenAiResponsesApi(httpClient, scope),
        OpenAiCodexResponsesApi(httpClient, scope),
        AnthropicMessagesApi(httpClient, scope),
        GoogleGenerativeAiApi(httpClient, scope),
    )
}
