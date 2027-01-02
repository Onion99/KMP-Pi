@file:OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package dev.pik.ai.util

import io.ktor.client.HttpClient
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlin.concurrent.Volatile
import kotlin.native.identityHashCode

internal expect fun createNativeHttpClient(): HttpClient
internal expect fun nativeCurrentTimeMillis(): Long
internal expect fun createNativePikLock(): PikLock

public actual fun createPikLock(): PikLock = createNativePikLock()

public actual fun currentTimeMillis(): Long = nativeCurrentTimeMillis()

public actual fun getEnv(name: String): String? = getenv(name)?.toKString()

public actual fun createDefaultHttpClient(): HttpClient = createNativeHttpClient()

public actual fun formatIsoUtc(epochMillis: Long): String = formatIsoUtcCommon(epochMillis)

public actual class IdentityCache<K : Any, V : Any> actual constructor(
    private val maxEntries: Int,
) {
    private class IdentityKey<K : Any>(val key: K) {
        private val hash: Int = key.identityHashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is IdentityKey<*> && other.key === key
    }

    private val lock: PikLock = createPikLock()
    private val map: LinkedHashMap<IdentityKey<K>, V> = LinkedHashMap(minOf(maxEntries.coerceAtLeast(16), 256))

    public actual fun get(key: K): V? = lock.withLock {
        map[IdentityKey(key)]
    }

    public actual fun put(key: K, value: V) = lock.withLock {
        val idKey = IdentityKey(key)
        if (map[idKey] === value) return@withLock
        if (map.size >= maxEntries && idKey !in map) {
            val iter = map.entries.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        map[idKey] = value
    }
}
