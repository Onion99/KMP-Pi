package dev.pik.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.Url
import okhttp3.ConnectionPool
import java.io.IOException
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

public actual fun createPikLock(): PikLock = object : PikLock {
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
    followRedirects = false
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(30_000L, TimeUnit.MILLISECONDS)
            // Allow long-lived SSE streams; callers enforce deadlines via coroutines.
            readTimeout(0L, TimeUnit.MILLISECONDS)
            callTimeout(0L, TimeUnit.MILLISECONDS)
            writeTimeout(0L, TimeUnit.MILLISECONDS)
            // Isolate each HttpClient's keep-alive pool so closing one does not evict others.
            connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            buildEnvProxySelector()?.let { proxySelector(it) }
        }
    }
}

internal fun parseNoProxyList(raw: String?): List<String> =
    raw.orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

private fun parseLiteralIpBytesOrNull(host: String): ByteArray? {
    val s = host.trim().trim('[', ']')
    if (s.isEmpty()) return null
    val isIpv4 = '.' in s && s.all { it in '0'..'9' || it == '.' }
    val isIpv6 = ':' in s && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    if (!isIpv4 && !isIpv6) return null
    return runCatching { java.net.InetAddress.getByName(s).address }.getOrNull()
}

private fun matchesCidr(hostBytes: ByteArray?, cidr: String): Boolean {
    if (hostBytes == null) return false
    val slash = cidr.indexOf('/')
    if (slash <= 0 || slash >= cidr.lastIndex) return false
    val prefixLen = cidr.substring(slash + 1).toIntOrNull() ?: return false
    val netBytes = parseLiteralIpBytesOrNull(cidr.substring(0, slash)) ?: return false
    if (netBytes.size != hostBytes.size) return false
    val maxBits = netBytes.size * 8
    if (prefixLen !in 0..maxBits) return false
    val fullBytes = prefixLen / 8
    for (i in 0 until fullBytes) {
        if (hostBytes[i] != netBytes[i]) return false
    }
    val remBits = prefixLen % 8
    if (remBits > 0) {
        val mask = (0xFF shl (8 - remBits)) and 0xFF
        if ((hostBytes[fullBytes].toInt() and mask) != (netBytes[fullBytes].toInt() and mask)) return false
    }
    return true
}

internal fun shouldBypassProxy(host: String, port: Int, noProxyEntries: List<String>): Boolean {
    if (noProxyEntries.isEmpty()) return false
    val normHost = host.trim().trim('[', ']').lowercase()
    val hostIpBytes = parseLiteralIpBytesOrNull(normHost)
    for (entry in noProxyEntries) {
        if (entry == "*") return true
        val (patternHost, patternPort) = if (entry.startsWith('[')) {
            val closeBracket = entry.indexOf(']')
            if (closeBracket > 1) {
                val h = entry.substring(1, closeBracket)
                val p = if (closeBracket + 1 < entry.length && entry[closeBracket + 1] == ':') {
                    entry.substring(closeBracket + 2).toIntOrNull()
                } else {
                    null
                }
                h to p
            } else {
                entry.trim('[', ']') to null
            }
        } else {
            val firstColon = entry.indexOf(':')
            val lastColon = entry.lastIndexOf(':')
            if (firstColon > 0 && firstColon == lastColon) {
                val maybePort = entry.substring(firstColon + 1).toIntOrNull()
                if (maybePort != null) entry.substring(0, firstColon) to maybePort else entry to null
            } else {
                entry to null
            }
        }
        if (patternPort != null && patternPort != port) continue
        val cleanPat = patternHost.removePrefix("*.").removePrefix(".")
        if (cleanPat.isEmpty()) continue
        if ('/' in cleanPat) {
            if (matchesCidr(hostIpBytes, cleanPat)) return true
            continue
        }
        if (normHost == cleanPat || normHost.endsWith(".$cleanPat")) return true
        if (hostIpBytes != null) {
            val patIpBytes = parseLiteralIpBytesOrNull(cleanPat)
            if (patIpBytes != null && hostIpBytes.contentEquals(patIpBytes)) return true
        }
    }
    return false
}

private fun parseHttpProxy(rawUrl: String?): Proxy? {
    val trimmed = rawUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
    val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return null
    val host = parsed.host.takeIf { it.isNotBlank() } ?: return null
    val port = parsed.port.takeIf { it > 0 } ?: if (parsed.protocol.name == "https") 443 else 80
    return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))
}

internal fun buildEnvProxySelector(): ProxySelector? {
    val httpsProxy = parseHttpProxy(getEnv("HTTPS_PROXY") ?: getEnv("https_proxy"))
    val httpProxy = parseHttpProxy(getEnv("HTTP_PROXY") ?: getEnv("http_proxy"))
    if (httpsProxy == null && httpProxy == null) return null
    val noProxy = parseNoProxyList(getEnv("NO_PROXY") ?: getEnv("no_proxy"))
    return object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host ?: return listOf(Proxy.NO_PROXY)
            val scheme = uri.scheme?.lowercase() ?: "http"
            val effectivePort = uri.port.takeIf { it > 0 } ?: if (scheme == "https") 443 else 80
            if (shouldBypassProxy(host, effectivePort, noProxy)) return listOf(Proxy.NO_PROXY)
            val chosen = if (scheme == "https") (httpsProxy ?: httpProxy) else httpProxy
            return listOf(chosen ?: Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
}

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
