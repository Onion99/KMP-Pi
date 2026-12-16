@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.util

import io.ktor.client.HttpClient
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

internal expect fun createNativeHttpClient(): HttpClient
internal expect fun nativeCurrentTimeMillis(): Long

public actual fun currentTimeMillis(): Long = nativeCurrentTimeMillis()

public actual fun getEnv(name: String): String? = getenv(name)?.toKString()

public actual fun createDefaultHttpClient(): HttpClient = createNativeHttpClient()

public actual fun formatIsoUtc(epochMillis: Long): String = formatIsoUtcCommon(epochMillis)
