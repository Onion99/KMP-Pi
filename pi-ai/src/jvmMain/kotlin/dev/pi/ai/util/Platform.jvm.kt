package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock

public actual fun createPiLock(): PiLock = object : PiLock {
    private val lock = ReentrantLock()
    override fun <T> withLock(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}

public actual fun currentTimeMillis(): Long = System.currentTimeMillis()

public actual fun getEnv(name: String): String? = System.getenv(name)

public actual fun createDefaultHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        requestTimeout = 0L // Allow long-lived SSE streams; callers control timeout via coroutines
        resolveEnvHttpProxyUrl()?.let { proxyUrl ->
            runCatching { proxy = ProxyBuilder.http(Url(proxyUrl)) }
        }
    }
}

private fun resolveEnvHttpProxyUrl(): String? =
    listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
        .firstNotNullOfOrNull { name -> getEnv(name)?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } }

public actual fun formatIsoUtc(epochMillis: Long): String =
    DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC))

internal actual class IdentityCache<K : Any, V : Any> actual constructor(
    private val maxEntries: Int,
) {
    private class IdentityKey<K : Any>(val key: K) {
        private val hash: Int = System.identityHashCode(key)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is IdentityKey<*> && other.key === key
    }

    private val map = object : LinkedHashMap<IdentityKey<K>, V>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<IdentityKey<K>, V>): Boolean =
            size > maxEntries
    }

    @Synchronized
    actual fun get(key: K): V? = map[IdentityKey(key)]

    @Synchronized
    actual fun put(key: K, value: V) {
        map[IdentityKey(key)] = value
    }
}
