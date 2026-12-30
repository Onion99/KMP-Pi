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

    private val writeLock: PikLock = createPikLock()

    @Volatile
    private var map: LinkedHashMap<IdentityKey<K>, V> = LinkedHashMap()

    public actual fun get(key: K): V? = map[IdentityKey(key)]

    public actual fun put(key: K, value: V) = writeLock.withLock {
        val cur = map
        val idKey = IdentityKey(key)
        if (cur[idKey] === value) return@withLock
        val next = LinkedHashMap<IdentityKey<K>, V>(minOf(cur.size + 4, maxEntries + 4))
        if (cur.size >= maxEntries) {
            var skip = (maxEntries / 8).coerceAtLeast(1)
            for ((k, v) in cur) {
                if (skip > 0) {
                    skip--
                    continue
                }
                next[k] = v
            }
        } else {
            next.putAll(cur)
        }
        next[idKey] = value
        map = next
    }
}
