package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

public actual fun currentTimeMillis(): Long = System.currentTimeMillis()

public actual fun getEnv(name: String): String? = System.getenv(name)

public actual fun createDefaultHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        requestTimeout = 0L // Allow long-lived SSE streams; callers control timeout via coroutines
    }
}

public actual fun formatIsoUtc(epochMillis: Long): String =
    DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC))
