package dev.pi.ai.util

import io.ktor.client.HttpClient

/** Current wall-clock time in Unix epoch milliseconds. */
public expect fun currentTimeMillis(): Long

/** Read an environment variable if available on the current platform. */
public expect fun getEnv(name: String): String?

/** Create a default platform HTTP client suitable for streaming SSE requests. */
public expect fun createDefaultHttpClient(): HttpClient

/** Format an epoch millisecond timestamp as an ISO-8601 UTC string (e.g. `2026-12-16T03:00:00.000Z`). */
public expect fun formatIsoUtc(epochMillis: Long): String
