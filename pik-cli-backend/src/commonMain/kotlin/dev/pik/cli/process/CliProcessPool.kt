package dev.pik.cli.process

import dev.pik.ai.util.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

public data class ProcessKey(
    val providerId: String,
    val normalizedCwd: String,
    val configFingerprint: String,
)

/**
 * A warm, reusable backend connection entry stored in [CliProcessPool].
 */
public interface PooledCliResource {
    public val isAlive: Boolean
    public suspend fun close()
}

/**
 * Per-session pool of warm CLI subprocess resources.
 * - Uses per-key [KeySlot] serialization so slow `create()` / `close()` on one key never stalls
 *   unrelated providers or workspaces behind the global map mutex.
 * - Tracks `activeBorrowers` atomically under [poolMutex] so idle eviction never closes an active
 *   or initializing slot.
 * - Supports caller-supplied [reusableIf] checks (e.g. Claude session ID match), idle timeout
 *   eviction, and bounded LRU eviction beyond [maxEntries].
 * - Closes all live resources cleanly on [closeAll] (including resources racing with shutdown).
 */
public class CliProcessPool(
    public val idleTimeoutMs: Long = 600_000L,
    public val maxEntries: Int = 16,
    private val clockMs: () -> Long = ::currentTimeMillis,
    private val reaperDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val enableBackgroundReaper: Boolean = true,
    public val evictSiblingFingerprints: Boolean = true,
) {
    /**
     * Creates a fresh, independent [CliProcessPool] sharing configuration parameters
     * so concurrent loop lanes never contend on a shared [KeySlot.slotMutex] or evict each other's processes.
     */
    public fun newPeerPool(
        evictSiblingFingerprints: Boolean = this.evictSiblingFingerprints,
    ): CliProcessPool = CliProcessPool(
        idleTimeoutMs = idleTimeoutMs,
        maxEntries = maxEntries,
        clockMs = clockMs,
        reaperDispatcher = reaperDispatcher,
        enableBackgroundReaper = enableBackgroundReaper,
        evictSiblingFingerprints = evictSiblingFingerprints,
    )
    private class KeySlot(
        val key: ProcessKey,
        val slotMutex: Mutex = Mutex(),
        @Volatile var resource: PooledCliResource? = null,
        @Volatile var lastUsedMs: Long = 0L,
        var activeBorrowers: Int = 0,
    )

    private val poolMutex = Mutex()
    private val slots = LinkedHashMap<ProcessKey, KeySlot>()
    private val reaperScope = CoroutineScope(SupervisorJob() + reaperDispatcher)
    private var reaperJob: Job? = null
    @Volatile
    private var closed = false

    public suspend fun <T : PooledCliResource, R> withResource(
        key: ProcessKey,
        create: suspend () -> T,
        reusableIf: (T) -> Boolean = { true },
        block: suspend (resource: T, reused: Boolean) -> R,
    ): R {
        evictIdleAndDead()

        val staleToClose = mutableListOf<PooledCliResource>()
        val slot = poolMutex.withLock {
            check(!closed) { "CliProcessPool is closed" }
            // In single-session mode, evict idle sibling slots for the same providerId + cwd whose config
            // fingerprint changed. Loop lanes disable sibling eviction so alternating multi-role pipelines
            // (e.g. coder/YOLO <-> reviewer/PLAN) keep each role's warm CLI subprocess alive under LRU cap.
            if (evictSiblingFingerprints) {
                val iter = slots.entries.iterator()
                while (iter.hasNext()) {
                    val e = iter.next()
                    val k = e.key
                    val s = e.value
                    if (k != key && k.providerId == key.providerId && k.normalizedCwd == key.normalizedCwd && s.activeBorrowers == 0) {
                        s.resource?.let { staleToClose += it }
                        s.resource = null
                        iter.remove()
                    }
                }
            }
            val existing = slots[key]
            val acquired = if (existing != null) {
                existing.activeBorrowers++
                existing.lastUsedMs = clockMs()
                existing
            } else {
                // Enforce LRU idle cap before adding a new key.
                evictIdleOverCapLocked(staleToClose, maxAllowed = (maxEntries - 1).coerceAtLeast(0))
                KeySlot(key = key, lastUsedMs = clockMs(), activeBorrowers = 1).also {
                    slots[key] = it
                }
            }
            acquired
        }
        closeResourcesQuietly(staleToClose)

        try {
            return slot.slotMutex.withLock {
                var replacedOld: PooledCliResource? = null
                @Suppress("UNCHECKED_CAST")
                val existingRes = slot.resource as? T
                val (res, reused) = if (existingRes != null && existingRes.isAlive && reusableIf(existingRes)) {
                    existingRes to true
                } else {
                    if (existingRes != null) {
                        slot.resource = null
                        replacedOld = existingRes
                    }
                    if (replacedOld != null) {
                        closeResourcesQuietly(listOf(replacedOld))
                    }
                    check(!closed) { "CliProcessPool is closed" }
                    val created = create()
                    val closedDuringCreate = poolMutex.withLock {
                        if (closed) {
                            true
                        } else {
                            slot.resource = created
                            slot.lastUsedMs = clockMs()
                            // Ensure slot is still registered if an invalidation removed it while creating.
                            if (slots[key] == null) {
                                slots[key] = slot
                            }
                            ensureReaperRunningLocked()
                            false
                        }
                    }
                    if (closedDuringCreate) {
                        closeResourcesQuietly(listOf(created))
                        throw IllegalStateException("CliProcessPool is closed")
                    }
                    created to false
                }

                try {
                    block(res, reused)
                } finally {
                    val now = clockMs()
                    slot.lastUsedMs = now
                    if (!res.isAlive) {
                        withContext(NonCancellable) {
                            val toClose = poolMutex.withLock {
                                if (slot.resource === res) {
                                    slot.resource = null
                                    if (slot.activeBorrowers <= 1 && slots[key] === slot) {
                                        slots.remove(key)
                                    }
                                    res
                                } else {
                                    null
                                }
                            }
                            if (toClose != null) {
                                closeResourcesQuietly(listOf(toClose))
                            }
                        }
                    }
                }
            }
        } finally {
            var toClose: MutableList<PooledCliResource>? = null
            if (poolMutex.tryLock()) {
                try {
                    slot.activeBorrowers = (slot.activeBorrowers - 1).coerceAtLeast(0)
                    slot.lastUsedMs = clockMs()
                    if (slot.activeBorrowers == 0) {
                        if (closed || slots[key] !== slot) {
                            slot.resource?.let { resToClose ->
                                toClose = mutableListOf(resToClose)
                            }
                            slot.resource = null
                        } else if (slot.resource == null) {
                            slots.remove(key)
                        }
                        if (!closed && slots.size > maxEntries) {
                            val list = toClose ?: mutableListOf<PooledCliResource>().also { toClose = it }
                            evictIdleOverCapLocked(list, maxAllowed = maxEntries)
                        }
                    }
                } finally {
                    poolMutex.unlock()
                }
                toClose?.takeIf { it.isNotEmpty() }?.let { victims ->
                    withContext(NonCancellable) {
                        closeResourcesQuietly(victims)
                    }
                }
            } else {
                withContext(NonCancellable) {
                    poolMutex.withLock {
                        slot.activeBorrowers = (slot.activeBorrowers - 1).coerceAtLeast(0)
                        slot.lastUsedMs = clockMs()
                        if (slot.activeBorrowers == 0) {
                            if (closed || slots[key] !== slot) {
                                slot.resource?.let { resToClose ->
                                    toClose = mutableListOf(resToClose)
                                }
                                slot.resource = null
                            } else if (slot.resource == null) {
                                slots.remove(key)
                            }
                            if (!closed && slots.size > maxEntries) {
                                val list = toClose ?: mutableListOf<PooledCliResource>().also { toClose = it }
                                evictIdleOverCapLocked(list, maxAllowed = maxEntries)
                            }
                        }
                    }
                    toClose?.takeIf { it.isNotEmpty() }?.let {
                        closeResourcesQuietly(it)
                    }
                }
            }
        }
    }

    /**
     * Borrows an alive, currently idle pooled resource for [providerId] matching [predicate]
     * exclusively under its per-key [KeySlot.slotMutex] and runs [block]. Returns `null`
     * immediately if no matching idle resource exists (never spawns and never blocks behind an
     * actively running turn).
     */
    public suspend fun <T : PooledCliResource, R : Any> tryWithIdleResource(
        providerId: String,
        predicate: (ProcessKey, T) -> Boolean = { _, _ -> true },
        block: suspend (T) -> R,
    ): R? {
        val slot = poolMutex.withLock {
            if (closed) return@withLock null
            var best: KeySlot? = null
            for ((k, s) in slots) {
                if (!k.providerId.equals(providerId, ignoreCase = true)) continue
                if (s.activeBorrowers != 0) continue
                @Suppress("UNCHECKED_CAST")
                val res = s.resource as? T ?: continue
                if (!res.isAlive || !predicate(k, res)) continue
                if (best == null || s.lastUsedMs > best.lastUsedMs) {
                    best = s
                }
            }
            if (best != null) {
                best.activeBorrowers++
                best.lastUsedMs = clockMs()
            }
            best
        } ?: return null

        try {
            return slot.slotMutex.withLock {
                @Suppress("UNCHECKED_CAST")
                val res = slot.resource as? T
                if (res == null || !res.isAlive || !predicate(slot.key, res)) {
                    return@withLock null
                }
                try {
                    block(res)
                } finally {
                    slot.lastUsedMs = clockMs()
                    if (!res.isAlive) {
                        withContext(NonCancellable) {
                            val toClose = poolMutex.withLock {
                                if (slot.resource === res) {
                                    slot.resource = null
                                    if (slot.activeBorrowers <= 1 && slots[slot.key] === slot) {
                                        slots.remove(slot.key)
                                    }
                                    res
                                } else {
                                    null
                                }
                            }
                            if (toClose != null) {
                                closeResourcesQuietly(listOf(toClose))
                            }
                        }
                    }
                }
            }
        } finally {
            var orphanedToClose: PooledCliResource? = null
            if (poolMutex.tryLock()) {
                try {
                    slot.activeBorrowers = (slot.activeBorrowers - 1).coerceAtLeast(0)
                    slot.lastUsedMs = clockMs()
                    if (slot.activeBorrowers == 0) {
                        if (closed || slots[slot.key] !== slot) {
                            orphanedToClose = slot.resource
                            slot.resource = null
                        } else if (slot.resource == null) {
                            slots.remove(slot.key)
                        }
                    }
                } finally {
                    poolMutex.unlock()
                }
                orphanedToClose?.let { orphan ->
                    withContext(NonCancellable) {
                        closeResourcesQuietly(listOf(orphan))
                    }
                }
            } else {
                withContext(NonCancellable) {
                    poolMutex.withLock {
                        slot.activeBorrowers = (slot.activeBorrowers - 1).coerceAtLeast(0)
                        slot.lastUsedMs = clockMs()
                        if (slot.activeBorrowers == 0) {
                            if (closed || slots[slot.key] !== slot) {
                                orphanedToClose = slot.resource
                                slot.resource = null
                            } else if (slot.resource == null) {
                                slots.remove(slot.key)
                            }
                        }
                    }
                    orphanedToClose?.let {
                        closeResourcesQuietly(listOf(it))
                    }
                }
            }
        }
    }

    public suspend fun invalidate(key: ProcessKey) {
        val toClose = poolMutex.withLock {
            val slot = slots.remove(key) ?: return@withLock null
            if (slot.activeBorrowers == 0) {
                slot.resource.also { slot.resource = null }
            } else {
                // Active borrower will close it upon releasing its borrow count.
                null
            }
        }
        if (toClose != null) {
            closeResourcesQuietly(listOf(toClose))
        }
    }

    public suspend fun invalidateProvider(providerId: String) {
        val toClose = poolMutex.withLock {
            val victims = mutableListOf<PooledCliResource>()
            val iter = slots.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (e.key.providerId.equals(providerId, ignoreCase = true)) {
                    val slot = e.value
                    iter.remove()
                    if (slot.activeBorrowers == 0) {
                        slot.resource?.let { victims += it }
                        slot.resource = null
                    }
                }
            }
            victims
        }
        closeResourcesQuietly(toClose)
    }

    public suspend fun evictIdleAndDead() {
        val now = clockMs()
        val toClose = poolMutex.withLock {
            val victims = mutableListOf<PooledCliResource>()
            val iter = slots.entries.iterator()
            while (iter.hasNext()) {
                val slot = iter.next().value
                if (slot.activeBorrowers == 0) {
                    val res = slot.resource
                    if (res == null || !res.isAlive || (now - slot.lastUsedMs) >= idleTimeoutMs) {
                        if (res != null) victims += res
                        slot.resource = null
                        iter.remove()
                    }
                }
            }
            victims
        }
        closeResourcesQuietly(toClose)
    }

    public suspend fun activeCount(): Int = poolMutex.withLock {
        slots.values.count { it.resource != null || it.activeBorrowers > 0 }
    }

    public suspend fun closeAll() {
        val (toClose, jobToCancel) = poolMutex.withLock {
            closed = true
            val victims = mutableListOf<PooledCliResource>()
            for (slot in slots.values) {
                slot.resource?.let { victims += it }
                slot.resource = null
            }
            slots.clear()
            val j = reaperJob
            reaperJob = null
            victims to j
        }
        jobToCancel?.cancel()
        reaperScope.cancel()
        closeResourcesQuietly(toClose)
    }

    private fun ensureReaperRunningLocked() {
        if (!enableBackgroundReaper || closed || idleTimeoutMs <= 0L || idleTimeoutMs == Long.MAX_VALUE) return
        if (reaperJob?.isActive == true) return
        val intervalMs = (idleTimeoutMs / 2L).coerceIn(25L, 30_000L)
        reaperJob = reaperScope.launch {
            try {
                while (!closed) {
                    delay(intervalMs)
                    evictIdleAndDead()
                    val shouldStop = poolMutex.withLock {
                        if (closed || slots.isEmpty()) {
                            reaperJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldStop) break
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            }
        }
    }

    private fun evictIdleOverCapLocked(
        victimsOut: MutableList<PooledCliResource>,
        maxAllowed: Int,
    ) {
        if (slots.size <= maxAllowed) return
        val idleSorted = slots.entries
            .filter { it.value.activeBorrowers == 0 }
            .sortedBy { it.value.lastUsedMs }
        var remaining = slots.size - maxAllowed
        for (entry in idleSorted) {
            if (remaining <= 0) break
            slots.remove(entry.key)
            entry.value.resource?.let { victimsOut += it }
            entry.value.resource = null
            remaining--
        }
    }

    private suspend fun closeResourcesQuietly(resources: List<PooledCliResource>) {
        if (resources.isEmpty()) return
        withContext(NonCancellable) {
            if (resources.size == 1) {
                runCatching { resources[0].close() }
            } else {
                coroutineScope {
                    resources.map { r -> async { runCatching { r.close() } } }.awaitAll()
                }
            }
        }
    }
}
