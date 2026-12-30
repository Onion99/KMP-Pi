package dev.pik.ai.util

import io.ktor.client.HttpClient

/** Current wall-clock time in Unix epoch milliseconds. */
public expect fun currentTimeMillis(): Long

/** Read an environment variable if available on the current platform. */
public expect fun getEnv(name: String): String?

/** Create a default platform HTTP client suitable for streaming SSE requests. */
public expect fun createDefaultHttpClient(): HttpClient

/** Format an epoch millisecond timestamp as an ISO-8601 UTC string (e.g. `2026-12-16T03:00:00.000Z`). */
public expect fun formatIsoUtc(epochMillis: Long): String

/** Reentrant mutual-exclusion lock usable across JVM, Android, JS, and Native targets. */
public interface PikLock {
    public fun <T> withLock(block: () -> T): T
}

/** Creates a platform-native reentrant [PikLock]. */
public expect fun createPikLock(): PikLock

/**
 * Bounded O(1) reference-identity cache (uses `System.identityHashCode` + `===` on JVM/Android,
 * `kotlin.native.identityHashCode` + `===` on Native, and `WeakMap` on JS).
 */
public expect class IdentityCache<K : Any, V : Any>(maxEntries: Int = 256) {
    public fun get(key: K): V?
    public fun put(key: K, value: V)
}
