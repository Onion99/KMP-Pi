package dev.pik.ai.api

import dev.pik.ai.model.KnownApi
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
        GoogleInteractionsApi(httpClient, scope),
    )
} else {
    kmpDefaultApiProviders(httpClient, scope)
}
