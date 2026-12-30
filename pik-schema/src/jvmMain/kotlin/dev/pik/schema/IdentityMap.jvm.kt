package dev.pik.schema

import java.util.IdentityHashMap

internal actual class IdentityMap<K : Any, V : Any> actual constructor() {
    private val map = IdentityHashMap<K, V>(16)
    actual operator fun get(key: K): V? = map[key]
    actual operator fun set(key: K, value: V) {
        map[key] = value
    }
}
