package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.Url
import okhttp3.ConnectionPool
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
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

public actual fun createDefaultHttpClient(): HttpClient = HttpClient(OkHttp) {
    engine {
        config {
            // Allow long-lived SSE streams; callers enforce deadlines via coroutines.
            readTimeout(0L, TimeUnit.MILLISECONDS)
            callTimeout(0L, TimeUnit.MILLISECONDS)
            writeTimeout(0L, TimeUnit.MILLISECONDS)
            // Isolate each HttpClient's keep-alive pool so closing one does not evict others.
            connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        }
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

public actual class IdentityCache<K : Any, V : Any> actual constructor(
    private val maxEntries: Int,
) {
    private class WeakIdentityKey<K : Any>(
        key: K,
        queue: ReferenceQueue<K>,
    ) : WeakReference<K>(key, queue) {
        private val hash: Int = System.identityHashCode(key)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val k = get() ?: return false
            return when (other) {
                is LookupKey -> other.key === k
                is WeakIdentityKey<*> -> other.get() === k
                else -> false
            }
        }
    }

    private class LookupKey {
        var key: Any? = null
        var hash: Int = 0
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = when (other) {
            is WeakIdentityKey<*> -> other.get() === key
            is LookupKey -> other.key === key
            else -> false
        }
    }

    private val queue = ReferenceQueue<K>()
    private val lookupKey = LookupKey()
    private val map = object : LinkedHashMap<Any, V>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, V>): Boolean =
            size > maxEntries
    }

    private fun expungeStale() {
        while (true) {
            val stale = queue.poll() ?: break
            map.remove(stale)
        }
    }

    @Synchronized
    public actual fun get(key: K): V? {
        expungeStale()
        lookupKey.key = key
        lookupKey.hash = System.identityHashCode(key)
        return try {
            map[lookupKey]
        } finally {
            lookupKey.key = null
        }
    }

    @Synchronized
    public actual fun put(key: K, value: V) {
        expungeStale()
        map[WeakIdentityKey(key, queue)] = value
    }
}
