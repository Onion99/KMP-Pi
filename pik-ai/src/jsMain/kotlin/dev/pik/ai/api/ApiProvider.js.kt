package dev.pik.ai.api

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope

internal actual fun platformDefaultApiProviders(
    httpClient: HttpClient,
    scope: CoroutineScope,
    useOfficialSdks: Boolean,
): List<ApiStreamProvider> = kmpDefaultApiProviders(httpClient, scope)
