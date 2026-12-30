package dev.pik.schema

internal actual class IdentityMap<K : Any, V : Any> actual constructor() {
    private val map: dynamic = js("new Map()")

    actual operator fun get(key: K): V? {
        val v: dynamic = map.get(key)
        return if (v == null || v == undefined) null else v.unsafeCast<V>()
    }

    actual operator fun set(key: K, value: V) {
        map.set(key, value)
    }
}
