@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package dev.pik.schema

import kotlin.native.identityHashCode

internal actual class IdentityMap<K : Any, V : Any> actual constructor() {
    private var keys: Array<Any?> = arrayOfNulls(16)
    private var values: Array<Any?> = arrayOfNulls(16)
    private var size: Int = 0

    @Suppress("UNCHECKED_CAST")
    actual operator fun get(key: K): V? {
        val ks = keys
        val mask = ks.size - 1
        var idx = mix(key.identityHashCode()) and mask
        while (true) {
            val k = ks[idx] ?: return null
            if (k === key) return values[idx] as V?
            idx = (idx + 1) and mask
        }
    }

    actual operator fun set(key: K, value: V) {
        if ((size + 1) * 4 >= keys.size * 3) rehash()
        insert(keys, values, key, value)
    }

    private fun insert(ks: Array<Any?>, vs: Array<Any?>, key: Any, value: Any) {
        val mask = ks.size - 1
        var idx = mix(key.identityHashCode()) and mask
        while (true) {
            val k = ks[idx]
            if (k == null) {
                ks[idx] = key
                vs[idx] = value
                size++
                return
            }
            if (k === key) {
                vs[idx] = value
                return
            }
            idx = (idx + 1) and mask
        }
    }

    private fun rehash() {
        val oldKs = keys
        val oldVs = values
        val newCap = oldKs.size shl 1
        val newKs = arrayOfNulls<Any?>(newCap)
        val newVs = arrayOfNulls<Any?>(newCap)
        size = 0
        for (i in oldKs.indices) {
            val k = oldKs[i]
            if (k != null) {
                insert(newKs, newVs, k, oldVs[i]!!)
            }
        }
        keys = newKs
        values = newVs
    }

    private fun mix(h: Int): Int = h xor (h ushr 16)
}
