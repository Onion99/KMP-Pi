@file:OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package dev.pi.ai.util

import io.ktor.client.HttpClient
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlin.concurrent.Volatile
import kotlin.native.identityHashCode

internal expect fun createNativeHttpClient(): HttpClient
internal expect fun nativeCurrentTimeMillis(): Long
internal expect fun createNativePiLock(): PiLock

public actual fun createPiLock(): PiLock = createNativePiLock()

public actual fun currentTimeMillis(): Long = nativeCurrentTimeMillis()

public actual fun getEnv(name: String): String? = getenv(name)?.toKString()

public actual fun createDefaultHttpClient(): HttpClient = createNativeHttpClient()

public actual fun formatIsoUtc(epochMillis: Long): String = formatIsoUtcCommon(epochMillis)

internal actual class IdentityCache<K : Any, V : Any> actual constructor(
    private val maxEntries: Int,
) {
    private class IdentityKey<K : Any>(val key: K) {
        private val hash: Int = key.identityHashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is IdentityKey<*> && other.key === key
    }

    @Volatile
    private var map: LinkedHashMap<IdentityKey<K>, V> = LinkedHashMap()

    actual fun get(key: K): V? = map[IdentityKey(key)]

    actual fun put(key: K, value: V) {
        val cur = map
        val idKey = IdentityKey(key)
        if (cur[idKey] === value) return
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
