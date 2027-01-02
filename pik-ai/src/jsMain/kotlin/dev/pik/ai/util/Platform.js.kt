package dev.pik.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js

public actual fun currentTimeMillis(): Long =
    js("Date.now()").unsafeCast<Double>().toLong()

public actual fun getEnv(name: String): String? {
    val value: dynamic = js(
        "(typeof process !== 'undefined' && process && process.env) ? process.env[name] : undefined",
    )
    return if (value == null || value == undefined) null else value.toString()
}

public actual fun createDefaultHttpClient(): HttpClient = HttpClient(Js) {
    followRedirects = false
}

public actual fun formatIsoUtc(epochMillis: Long): String = formatIsoUtcCommon(epochMillis)

public actual fun createPikLock(): PikLock = object : PikLock {
    override fun <T> withLock(block: () -> T): T = block()
}

public actual class IdentityCache<K : Any, V : Any> actual constructor(
    maxEntries: Int,
) {
    private val weakMap: dynamic = js("new WeakMap()")

    public actual fun get(key: K): V? {
        val v: dynamic = weakMap.get(key)
        return if (v == null || v == undefined) null else v.unsafeCast<V>()
    }

    public actual fun put(key: K, value: V) {
        weakMap.set(key, value)
    }
}
