package dev.pi.schema

internal expect class IdentityMap<K : Any, V : Any>() {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)
}
