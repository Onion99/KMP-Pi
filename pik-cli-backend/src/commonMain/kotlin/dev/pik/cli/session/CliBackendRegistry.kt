package dev.pik.cli.session

import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AcpCliDriver
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.DefaultLineProcessFactory
import dev.pik.cli.process.DefaultOneShotCommandRunner
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.OneShotCommandRunner
import dev.pik.cli.process.cliAuthMetadataFingerprint
import dev.pik.cli.process.cliDefaultDiscoveryCachePath
import dev.pik.cli.process.cliFileFingerprint
import dev.pik.cli.process.cliPathEnvFingerprint
import dev.pik.cli.process.flushCliDebugLogs
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.readCliCacheText
import dev.pik.cli.process.resolveCliExecutable
import dev.pik.cli.process.writeCliCacheText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlin.coroutines.ContinuationInterceptor

private const val CLI_DISCOVERY_CACHE_VERSION: Int = 4
private const val DISK_PROBE_TTL_MS: Long = 600_000L // 10 minutes (invalidated immediately on exe/auth mtime change)
private const val DISK_MODELS_TTL_MS: Long = 86_400_000L // 24 hours max stale-serve ceiling for instant sync startup hydration
private const val DISK_MODELS_SOFT_TTL_MS: Long = 900_000L // 15 minutes soft freshness TTL before background stale-while-revalidate
private const val NEGATIVE_MODELS_CACHE_TTL_MS: Long = 30_000L // Short in-memory backoff when an installed CLI fails discovery
private const val DISK_NEGATIVE_MODELS_TTL_MS: Long = 300_000L // 5 minutes on disk (invalidated immediately on exe/auth/PATH change or --refresh)

public data class CliModelSyncResult(
    val discoveredCount: Int,
    val registryChanged: Boolean,
)

@Serializable
private data class CachedProviderDiscoveryEntry(
    val fingerprint: String,
    val command: String = "",
    val executablePath: String? = null,
    val pathEnvFingerprint: String = "",
    val probeUpdatedAtMs: Long = 0L,
    val probeStatus: CliProbeStatus? = null,
    val modelsUpdatedAtMs: Long = 0L,
    val models: List<Model>? = null,
)

@Serializable
private data class CliDiscoveryDiskCachePayload(
    val version: Int = CLI_DISCOVERY_CACHE_VERSION,
    val providers: Map<String, CachedProviderDiscoveryEntry> = emptyMap(),
)

/**
 * Central registry managing built-in CLI drivers (`codex-cli`, `claude-cli`, `agy-cli`),
 * custom ACP backends, TTL + binary/auth-fingerprint-validated disk caching, single-flight
 * dynamic model discovery, background pre-warming, and process pool cleanup.
 */
public class CliBackendRegistry(
    public val processPool: CliProcessPool = CliProcessPool(),
    private val processFactory: LineProcessFactory = DefaultLineProcessFactory,
    private val commandRunner: OneShotCommandRunner = DefaultOneShotCommandRunner,
    private val executableResolver: (String, String?) -> String? = ::resolveCliExecutable,
    private val platformSupported: () -> Boolean = ::isCliProcessSupported,
    private val clockMs: () -> Long = ::currentTimeMillis,
    private val probeCacheTtlMs: Long = 30_000L,
    private val modelsCacheTtlMs: Long = 300_000L,
    private val discoveryCachePath: String? = cliDefaultDiscoveryCachePath(),
    private val fileFingerprintProvider: (String) -> String? = ::cliFileFingerprint,
    private val authMetadataFingerprintProvider: (String) -> String = ::cliAuthMetadataFingerprint,
    initialDrivers: List<CliDriver>? = null,
    private val pathEnvFingerprintProvider: () -> String = ::cliPathEnvFingerprint,
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val diskModelsSoftTtlMs: Long = DISK_MODELS_SOFT_TTL_MS,
) {
    private data class MemModelsEntry(
        val expiresAtMs: Long,
        val models: List<Model>,
        val exePresent: Boolean,
    )

    private data class ResolvedProviderIdentity(
        val cmd: String,
        val exe: String?,
        val pathFp: String,
        val fingerprint: String,
    )

    private class InFlightDiscovery(
        val flightKey: String,
        val deferred: CompletableDeferred<List<Model>> = CompletableDeferred(),
        var job: Job? = null,
        var waiters: Int = 0,
    )

    // Strict lock hierarchy: NEVER acquire diskWriteLock while holding lock.
    private val diskWriteLock: PikLock = createPikLock()
    private val lock: PikLock = createPikLock()
    private val driversByProvider = LinkedHashMap<String, CliDriver>()
    private val probeCache = LinkedHashMap<String, Pair<Long, CliProbeStatus>>()
    private val modelsCache = LinkedHashMap<String, MemModelsEntry>()
    private val exeSyncCache = LinkedHashMap<String, Pair<Long, Boolean>>()
    private val inFlightDiscoveries = LinkedHashMap<String, InFlightDiscovery>()
    private val activeFlightScopes = LinkedHashSet<CoroutineScope>()
    private var diskCacheLoaded = false
    private var diskRevision = 0L
    private var lastFlushedRevision = 0L
    private val diskEntries = LinkedHashMap<String, CachedProviderDiscoveryEntry>()

    init {
        val defaults = initialDrivers ?: listOf(
            CodexAppServerDriver(
                processPool = processPool,
                processFactory = processFactory,
                commandRunner = commandRunner,
                executableResolver = executableResolver,
                platformSupported = platformSupported,
            ),
            ClaudeStreamJsonDriver(
                processPool = processPool,
                processFactory = processFactory,
                commandRunner = commandRunner,
                executableResolver = executableResolver,
                platformSupported = platformSupported,
            ),
            AgyCliDriver(
                processPool = processPool,
                processFactory = processFactory,
                commandRunner = commandRunner,
                executableResolver = executableResolver,
                platformSupported = platformSupported,
            ),
        )
        for (d in defaults) {
            driversByProvider[d.providerId.lowercase()] = d
        }
    }

    public fun registerDriver(driver: CliDriver) {
        lock.withLock {
            driversByProvider[driver.providerId.lowercase()] = driver
        }
    }

    public fun syncCustomAcpDrivers(settings: CliBackendsSettings) {
        lock.withLock {
            for ((rawName, cfg) in settings.customAcp) {
                if (!cfg.enabled) continue
                val providerId = if (rawName.startsWith("acp-", ignoreCase = true)) {
                    rawName.lowercase()
                } else {
                    "acp-${rawName.lowercase()}"
                }
                if (providerId !in driversByProvider) {
                    driversByProvider[providerId] = AcpCliDriver(
                        providerId = providerId,
                        api = KnownApi.CLI_ACP,
                        defaultCommand = cfg.command,
                        defaultLaunchArgs = cfg.args,
                        protocolLabel = "acp:$rawName",
                        processPool = processPool,
                        processFactory = processFactory,
                        executableResolver = executableResolver,
                        platformSupported = platformSupported,
                    )
                }
            }
        }
    }

    public fun getDriver(providerId: String): CliDriver? = lock.withLock {
        driversByProvider[providerId.lowercase()]
    }

    public fun getDriverForModel(model: Model): CliDriver? = lock.withLock {
        driversByProvider[model.provider.lowercase()]
            ?: driversByProvider.values.firstOrNull { it.api == model.api }
    }

    public fun allDrivers(): List<CliDriver> = lock.withLock { driversByProvider.values.toList() }

    /**
     * Creates an isolated lane-scoped [CliBackendRegistry] with its own dedicated [CliProcessPool],
     * reusing discovery configuration, factories, custom ACP drivers, and warm in-memory discovery caches.
     * Closing the forked registry releases only that lane's subprocess pool without affecting the parent or sibling lanes.
     */
    public fun forkForLane(settings: CliBackendsSettings? = null): CliBackendRegistry {
        val forked = CliBackendRegistry(
            processPool = processPool.newPeerPool(evictSiblingFingerprints = false),
            processFactory = processFactory,
            commandRunner = commandRunner,
            executableResolver = executableResolver,
            platformSupported = platformSupported,
            clockMs = clockMs,
            probeCacheTtlMs = probeCacheTtlMs,
            modelsCacheTtlMs = modelsCacheTtlMs,
            discoveryCachePath = discoveryCachePath,
            fileFingerprintProvider = fileFingerprintProvider,
            authMetadataFingerprintProvider = authMetadataFingerprintProvider,
            pathEnvFingerprintProvider = pathEnvFingerprintProvider,
            backgroundDispatcher = backgroundDispatcher,
            diskModelsSoftTtlMs = diskModelsSoftTtlMs,
        )
        if (settings != null) {
            forked.syncCustomAcpDrivers(settings)
        }
        val (probesCopy, modelsCopy, exeCopy) = lock.withLock {
            Triple(probeCache.toMap(), modelsCache.toMap(), exeSyncCache.toMap())
        }
        forked.lock.withLock {
            forked.probeCache.putAll(probesCopy)
            forked.modelsCache.putAll(modelsCopy)
            forked.exeSyncCache.putAll(exeCopy)
        }
        return forked
    }

    /**
     * Fast non-blocking availability check suitable for `ModelRegistry.setAuthAvailabilityChecker`
     * without stalling cold startup. Uses cached probe status when present or fast PATH lookup.
     */
    public fun isProviderAvailableSync(
        providerId: String,
        settings: CliBackendsSettings,
    ): Boolean {
        if (!platformSupported()) return false
        val norm = providerId.lowercase()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return false
        val now = clockMs()
        val cached = lock.withLock {
            probeCache[norm]?.let { (ts, status) ->
                if (now - ts < probeCacheTtlMs) return@withLock status.isReady
            }
            exeSyncCache[norm]?.let { (ts, found) ->
                if (now - ts < probeCacheTtlMs) return@withLock found
            }
            null
        }
        if (cached != null) return cached
        val cmd = cfg.command?.takeIf { it.isNotBlank() } ?: return false
        val found = executableResolver(cmd, null) != null
        lock.withLock { exeSyncCache[norm] = now to found }
        return found
    }

    public suspend fun probeStatus(
        providerId: String,
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): CliProbeStatus = probeStatusInternal(providerId, settings, forceRefresh, deferDiskFlush = false)

    private suspend fun probeStatusInternal(
        providerId: String,
        settings: CliBackendsSettings,
        forceRefresh: Boolean,
        deferDiskFlush: Boolean,
    ): CliProbeStatus {
        syncCustomAcpDrivers(settings)
        val norm = providerId.lowercase()
        val now = clockMs()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) {
            val disabled = CliProbeStatus(norm, CliAvailabilityState.NOT_INSTALLED, detail = "Disabled in settings")
            lock.withLock { probeCache[norm] = now to disabled }
            return disabled
        }
        // Memory-first fast path: zero filesystem syscalls on warm hits.
        if (!forceRefresh) {
            val memHit = lock.withLock {
                probeCache[norm]?.let { (ts, st) ->
                    if (now - ts < probeCacheTtlMs) st else null
                }
            }
            if (memHit != null) return memHit
        }

        val diskEntry = if (!forceRefresh && discoveryCachePath != null) {
            lock.withLock {
                ensureDiskCacheLoadedLocked()
                diskEntries[norm]
            }
        } else {
            null
        }
        var resolvedIdentity: ResolvedProviderIdentity? = null
        if (!forceRefresh && diskEntry != null) {
            val st = diskEntry.probeStatus
            if (st != null && now - diskEntry.probeUpdatedAtMs < DISK_PROBE_TTL_MS) {
                val id = validateOrResolveIdentity(norm, cfg, diskEntry, allowDirectStatFastPath = diskEntry.executablePath != null)
                resolvedIdentity = id
                if (id.fingerprint == diskEntry.fingerprint) {
                    lock.withLock {
                        probeCache[norm] = now to st
                        exeSyncCache[norm] = now to st.isReady
                    }
                    return st
                }
            }
        }

        val driver = getDriver(norm)
            ?: return CliProbeStatus(norm, CliAvailabilityState.ERROR, detail = "Unknown CLI backend '$providerId'")
        val identity = resolvedIdentity ?: resolveProviderIdentity(norm, cfg)
        val status = driver.probeStatus(cfg)
        lock.withLock {
            probeCache[norm] = now to status
            exeSyncCache[norm] = now to status.isReady
            if (discoveryCachePath != null) {
                recordDiskProbeLocked(norm, identity, now, status)
            }
        }
        if (!deferDiskFlush) {
            flushDiskCache()
        }
        return status
    }

    public suspend fun probeAll(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<CliProbeStatus> {
        syncCustomAcpDrivers(settings)
        val drivers = allDrivers()
        return try {
            coroutineScope {
                drivers.map { d ->
                    async { probeStatusInternal(d.providerId, settings, forceRefresh = forceRefresh, deferDiskFlush = true) }
                }.awaitAll()
            }
        } finally {
            flushDiskCache()
        }
    }

    public suspend fun discoverModels(
        providerId: String,
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<Model> = discoverModelsInternal(providerId, settings, forceRefresh, deferDiskFlush = false)

    private suspend fun discoverModelsInternal(
        providerId: String,
        settings: CliBackendsSettings,
        forceRefresh: Boolean,
        deferDiskFlush: Boolean,
    ): List<Model> {
        syncCustomAcpDrivers(settings)
        val norm = providerId.lowercase()
        val now = clockMs()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return emptyList()

        // Memory-first fast path: zero filesystem syscalls on warm hits.
        if (!forceRefresh) {
            val memHit = lock.withLock {
                modelsCache[norm]?.let { entry ->
                    if (now < entry.expiresAtMs) entry.models else null
                }
            }
            if (memHit != null) return memHit
        }

        val diskEntry = if (!forceRefresh && discoveryCachePath != null) {
            lock.withLock {
                ensureDiskCacheLoadedLocked()
                diskEntries[norm]
            }
        } else {
            null
        }

        var resolvedIdentity: ResolvedProviderIdentity? = null
        var staleFallbackModels: List<Model>? = null
        if (!forceRefresh && diskEntry != null) {
            val cachedModels = diskEntry.models
            if (cachedModels != null) {
                val ageMs = now - diskEntry.modelsUpdatedAtMs
                if (cachedModels.isNotEmpty()) {
                    if (ageMs < DISK_MODELS_TTL_MS) {
                        val id = validateOrResolveIdentity(
                            providerId = norm,
                            cfg = cfg,
                            cached = diskEntry,
                            allowDirectStatFastPath = diskEntry.executablePath != null,
                        )
                        resolvedIdentity = id
                        if (id.fingerprint == diskEntry.fingerprint) {
                            if (ageMs < diskModelsSoftTtlMs) {
                                val diskFreshUntil = diskEntry.modelsUpdatedAtMs + diskModelsSoftTtlMs
                                lock.withLock {
                                    modelsCache[norm] = MemModelsEntry(
                                        expiresAtMs = minOf(now + modelsCacheTtlMs, diskFreshUntil),
                                        models = cachedModels,
                                        exePresent = id.exe != null,
                                    )
                                }
                                return cachedModels
                            }
                            // Stale-while-revalidate window (soft TTL .. 24h): trigger background refresh,
                            // preserving these valid cached models if the live CLI refresh fails transiently.
                            staleFallbackModels = cachedModels
                        }
                    }
                } else {
                    val diskTtl = if (diskEntry.executablePath == null) {
                        DISK_MODELS_TTL_MS
                    } else {
                        DISK_NEGATIVE_MODELS_TTL_MS
                    }
                    if (ageMs < diskTtl) {
                        val id = validateOrResolveIdentity(
                            providerId = norm,
                            cfg = cfg,
                            cached = diskEntry,
                            // Only direct-stat when the binary was previously found; if previously missing,
                            // still probe PATH so newly installed CLIs are picked up immediately.
                            allowDirectStatFastPath = diskEntry.executablePath != null,
                        )
                        resolvedIdentity = id
                        if (id.fingerprint == diskEntry.fingerprint) {
                            val memTtl = if (id.exe == null) modelsCacheTtlMs else NEGATIVE_MODELS_CACHE_TTL_MS
                            val diskFreshUntil = diskEntry.modelsUpdatedAtMs + diskTtl
                            lock.withLock {
                                modelsCache[norm] = MemModelsEntry(
                                    expiresAtMs = minOf(now + memTtl, diskFreshUntil),
                                    models = cachedModels,
                                    exePresent = id.exe != null,
                                )
                            }
                            return cachedModels
                        }
                    }
                }
            }
        }

        val driver = getDriver(norm) ?: return emptyList()
        val identity = resolvedIdentity ?: resolveProviderIdentity(norm, cfg)
        if (identity.exe == null) {
            lock.withLock {
                modelsCache[norm] = MemModelsEntry(
                    expiresAtMs = now + modelsCacheTtlMs,
                    models = emptyList(),
                    exePresent = false,
                )
                if (discoveryCachePath != null) {
                    recordDiskModelsLocked(norm, identity, now, emptyList())
                }
            }
            if (!deferDiskFlush) {
                flushDiskCache()
            }
            return emptyList()
        }

        return runSingleFlightDiscovery(
            norm = norm,
            driver = driver,
            cfg = cfg,
            identity = identity,
            forceRefresh = forceRefresh,
            staleFallbackModels = staleFallbackModels,
            deferDiskFlush = deferDiskFlush,
        )
    }

    private suspend fun runSingleFlightDiscovery(
        norm: String,
        driver: CliDriver,
        cfg: SingleCliBackendConfig,
        identity: ResolvedProviderIdentity,
        forceRefresh: Boolean,
        staleFallbackModels: List<Model>?,
        deferDiskFlush: Boolean,
    ): List<Model> {
        val flightKey = if (forceRefresh) {
            "$norm|${identity.fingerprint}|force"
        } else {
            "$norm|${identity.fingerprint}"
        }
        val (flight, isOwner) = lock.withLock {
            val existing = inFlightDiscoveries[flightKey]
            if (existing != null && !existing.deferred.isCompleted) {
                existing.waiters++
                existing to false
            } else {
                val created = InFlightDiscovery(flightKey = flightKey, waiters = 1)
                inFlightDiscoveries[flightKey] = created
                created to true
            }
        }

        if (isOwner) {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: backgroundDispatcher
            val flightScope = CoroutineScope(SupervisorJob() + dispatcher)
            lock.withLock { activeFlightScopes.add(flightScope) }
            val job = flightScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val discovered = driver.discoverModels(cfg, forceRefresh = forceRefresh)
                    val completedAt = clockMs()
                    val preservedStale = discovered.isEmpty() && !forceRefresh && !staleFallbackModels.isNullOrEmpty()
                    val effectiveModels = if (preservedStale) staleFallbackModels else discovered
                    lock.withLock {
                        if (preservedStale) {
                            // Keep existing non-empty disk cache intact on transient refresh failure,
                            // and apply short in-memory backoff before retrying.
                            modelsCache[norm] = MemModelsEntry(
                                expiresAtMs = completedAt + NEGATIVE_MODELS_CACHE_TTL_MS,
                                models = effectiveModels,
                                exePresent = true,
                            )
                        } else {
                            val memTtl = if (effectiveModels.isNotEmpty()) {
                                modelsCacheTtlMs
                            } else {
                                NEGATIVE_MODELS_CACHE_TTL_MS
                            }
                            modelsCache[norm] = MemModelsEntry(
                                expiresAtMs = completedAt + memTtl,
                                models = effectiveModels,
                                exePresent = true,
                            )
                            if (discoveryCachePath != null) {
                                recordDiskModelsLocked(norm, identity, completedAt, effectiveModels)
                            }
                        }
                        if (inFlightDiscoveries[flightKey] === flight) {
                            inFlightDiscoveries.remove(flightKey)
                        }
                    }
                    if (!deferDiskFlush && !preservedStale) {
                        flushDiskCache()
                    }
                    flight.deferred.complete(effectiveModels)
                } catch (ce: CancellationException) {
                    lock.withLock {
                        if (inFlightDiscoveries[flightKey] === flight) {
                            inFlightDiscoveries.remove(flightKey)
                        }
                    }
                    flight.deferred.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    lock.withLock {
                        if (inFlightDiscoveries[flightKey] === flight) {
                            inFlightDiscoveries.remove(flightKey)
                        }
                    }
                    flight.deferred.completeExceptionally(t)
                } finally {
                    lock.withLock { activeFlightScopes.remove(flightScope) }
                    flightScope.cancel()
                }
            }
            val shouldStart = lock.withLock {
                if (flight.waiters > 0) {
                    flight.job = job
                    true
                } else {
                    if (inFlightDiscoveries[flightKey] === flight) {
                        inFlightDiscoveries.remove(flightKey)
                    }
                    activeFlightScopes.remove(flightScope)
                    false
                }
            }
            if (shouldStart) {
                job.start()
            } else {
                flightScope.cancel()
            }
        }

        try {
            return flight.deferred.await()
        } finally {
            var jobToCancel: Job? = null
            lock.withLock {
                flight.waiters = (flight.waiters - 1).coerceAtLeast(0)
                if (flight.waiters == 0 && !flight.deferred.isCompleted) {
                    jobToCancel = flight.job
                    if (inFlightDiscoveries[flightKey] === flight) {
                        inFlightDiscoveries.remove(flightKey)
                    }
                }
            }
            jobToCancel?.cancel()
        }
    }

    /**
     * Dynamically queries available models for every registered CLI driver in parallel and returns
     * a map keyed by lowercase provider ID (including providers whose discovery returned empty).
     * Batches disk cache updates into a single serialized atomic write.
     */
    public suspend fun discoverModelsByProvider(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): Map<String, List<Model>> {
        syncCustomAcpDrivers(settings)
        val drivers = allDrivers()
        val pairs = try {
            coroutineScope {
                drivers.map { d ->
                    async {
                        d.providerId.lowercase() to discoverModelsInternal(
                            providerId = d.providerId,
                            settings = settings,
                            forceRefresh = forceRefresh,
                            deferDiskFlush = true,
                        )
                    }
                }.awaitAll()
            }
        } finally {
            flushDiskCache()
        }
        val out = LinkedHashMap<String, List<Model>>(pairs.size)
        for ((provider, models) in pairs) {
            out[provider] = models
        }
        return out
    }

    /**
     * Runs status probing and dynamic model discovery across all registered drivers in parallel,
     * short-circuiting doomed discovery spawns for providers whose probe already reported
     * `NOT_INSTALLED` or `NOT_AUTHENTICATED`, and persisting all cache updates in a single
     * serialized disk write.
     */
    public suspend fun probeAndDiscoverAll(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): Pair<Map<String, CliProbeStatus>, Map<String, List<Model>>> {
        syncCustomAcpDrivers(settings)
        val drivers = allDrivers()
        val results = try {
            coroutineScope {
                drivers.map { d ->
                    async {
                        val prov = d.providerId.lowercase()
                        val probe = probeStatusInternal(
                            providerId = prov,
                            settings = settings,
                            forceRefresh = forceRefresh,
                            deferDiskFlush = true,
                        )
                        val models = if (
                            probe.state == CliAvailabilityState.NOT_INSTALLED ||
                            probe.state == CliAvailabilityState.NOT_AUTHENTICATED ||
                            probe.state == CliAvailabilityState.UNSUPPORTED_PLATFORM
                        ) {
                            emptyList()
                        } else {
                            discoverModelsInternal(
                                providerId = prov,
                                settings = settings,
                                forceRefresh = forceRefresh,
                                deferDiskFlush = true,
                            )
                        }
                        Triple(prov, probe, models)
                    }
                }.awaitAll()
            }
        } finally {
            flushDiskCache()
        }
        val probes = LinkedHashMap<String, CliProbeStatus>(results.size)
        val modelsByProvider = LinkedHashMap<String, List<Model>>(results.size)
        for ((prov, probe, models) in results) {
            probes[prov] = probe
            modelsByProvider[prov] = models
        }
        return probes to modelsByProvider
    }

    public suspend fun discoverAllModels(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<Model> = discoverModelsByProvider(settings, forceRefresh = forceRefresh).values.flatten()

    /**
     * Fast synchronous lookup of fingerprint-validated cached CLI models (memory or disk) without
     * spawning any subprocess. Uses disk-first filtering and `pathEnvFingerprint`-guarded direct
     * executable `stat()` validation so uncached/missing providers incur zero `PATH` scans.
     */
    public fun getCachedModelsByProviderSync(settings: CliBackendsSettings): Map<String, List<Model>> {
        if (!platformSupported()) return emptyMap()
        syncCustomAcpDrivers(settings)
        val now = clockMs()
        val drivers = allDrivers()

        // Disk-first fast short-circuit: load the single cache file once; if neither memory nor disk
        // holds any entries, return immediately with zero PATH scans or binary/auth stat syscalls.
        val hasAnyCandidate = lock.withLock {
            if (discoveryCachePath != null) ensureDiskCacheLoadedLocked()
            modelsCache.isNotEmpty() || diskEntries.isNotEmpty()
        }
        if (!hasAnyCandidate) return emptyMap()

        val curPathFp = pathEnvFingerprintProvider()
        val out = LinkedHashMap<String, List<Model>>()
        for (driver in drivers) {
            val norm = driver.providerId.lowercase()
            val cfg = settings.configForProvider(norm)
            if (!cfg.enabled) continue

            val (memHit, diskEntry) = lock.withLock {
                val mem = modelsCache[norm]?.let { entry ->
                    if (entry.models.isNotEmpty() && now < entry.expiresAtMs) entry.models else null
                }
                val disk = if (mem == null && discoveryCachePath != null) diskEntries[norm] else null
                mem to disk
            }
            if (memHit != null) {
                out[norm] = memHit
                continue
            }
            val cachedModels = diskEntry?.models
            if (cachedModels.isNullOrEmpty()) continue
            if (now - diskEntry.modelsUpdatedAtMs >= DISK_MODELS_TTL_MS) continue

            val identity = validateOrResolveIdentity(
                providerId = norm,
                cfg = cfg,
                cached = diskEntry,
                allowDirectStatFastPath = diskEntry.executablePath != null,
                precomputedPathFp = curPathFp,
            )
            if (identity.exe != null && identity.fingerprint == diskEntry.fingerprint) {
                // Only promote to fresh in-memory cache when still within the soft freshness TTL;
                // stale entries (soft TTL .. 24h) still hydrate startup synchronously while letting
                // background `discoverModels(forceRefresh = false)` revalidate asynchronously.
                val diskFreshUntil = diskEntry.modelsUpdatedAtMs + diskModelsSoftTtlMs
                if (now < diskFreshUntil) {
                    lock.withLock {
                        modelsCache[norm] = MemModelsEntry(
                            expiresAtMs = minOf(now + modelsCacheTtlMs, diskFreshUntil),
                            models = cachedModels,
                            exePresent = true,
                        )
                    }
                }
                out[norm] = cachedModels
            }
        }
        return out
    }

    /**
     * Returns the fallback `default` model for [providerId] when dynamic model discovery is
     * unavailable or yields no concrete models.
     */
    public fun fallbackDefaultModelFor(
        providerId: String,
        settings: CliBackendsSettings,
    ): Model? {
        val norm = providerId.lowercase()
        if (norm.startsWith("acp-")) {
            val customKey = norm.removePrefix("acp-")
            val customCfg = settings.customAcp[norm] ?: settings.customAcp[customKey]
            val defId = customCfg?.defaultModel?.takeIf { it.isNotBlank() } ?: "default"
            return BuiltInModels.cliDefaultModelFor(norm, defaultModelId = defId)
        }
        return BuiltInModels.cliDefaultModelFor(norm)
    }

    /**
     * Reconciles discovered CLI models into [registry] and reports both the total discovered count
     * and whether [registry] actually changed.
     */
    public fun syncModelsToRegistryWithStatus(
        registry: ModelRegistry,
        discoveredByProvider: Map<String, List<Model>>,
        settings: CliBackendsSettings,
        preservedModels: List<Model> = emptyList(),
    ): CliModelSyncResult {
        val preservedByProvider: Map<String, List<Model>> = if (preservedModels.isEmpty()) {
            emptyMap()
        } else {
            preservedModels.groupBy { it.provider.lowercase() }
        }
        var totalDiscovered = 0
        var anyChanged = false
        for ((rawProvider, discovered) in discoveredByProvider) {
            val provider = rawProvider.lowercase()
            totalDiscovered += discovered.size
            val baseModels = if (discovered.isNotEmpty()) {
                discovered
            } else {
                listOfNotNull(fallbackDefaultModelFor(provider, settings))
            }
            val customForProvider = preservedByProvider[provider].orEmpty()
            val merged = if (customForProvider.isEmpty()) {
                baseModels
            } else {
                val byId = LinkedHashMap<String, Model>(baseModels.size + customForProvider.size)
                for (m in baseModels) byId[m.id.lowercase()] = m
                for (m in customForProvider) byId[m.id.lowercase()] = m
                byId.values.toList()
            }
            if (registry.replaceProviderModelsIfChanged(provider, merged)) {
                anyChanged = true
            }
        }
        return CliModelSyncResult(discoveredCount = totalDiscovered, registryChanged = anyChanged)
    }

    /**
     * Reconciles discovered CLI models into [registry]: each provider with non-empty dynamically
     * discovered models shows those concrete models, while any provider whose discovery returned
     * empty falls back to its `default` entry. Optional [preservedModels] (e.g. from `models.json`)
     * are merged on top so user-configured entries are never lost.
     *
     * Returns the total number of dynamically discovered models across all providers in [discoveredByProvider].
     */
    public fun syncModelsToRegistry(
        registry: ModelRegistry,
        discoveredByProvider: Map<String, List<Model>>,
        settings: CliBackendsSettings,
        preservedModels: List<Model> = emptyList(),
    ): Int = syncModelsToRegistryWithStatus(registry, discoveredByProvider, settings, preservedModels).discoveredCount

    /**
     * Background pre-warms a CLI backend's warm process pool connection (spawning + completing
     * `initialize` handshake) so the first user prompt incurs ~0 ms local cold-start latency.
     */
    public suspend fun prewarm(
        providerId: String,
        cwd: String,
        settings: CliBackendsSettings,
        permissionPolicy: CliPermissionPolicy = CliPermissionPolicy.YOLO,
        projectTrusted: Boolean = true,
        explicitSystemPrompt: String? = null,
        appendSystemPrompt: List<String> = emptyList(),
        mcpMode: CliMcpMode = settings.mcpMode,
        forwardedMcpServers: List<CliMcpServerSpec> = emptyList(),
        debugLogSink: ((direction: String, line: String) -> Unit)? = null,
        initialModelId: String? = null,
        initialThinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): Boolean {
        if (!platformSupported()) return false
        syncCustomAcpDrivers(settings)
        val norm = providerId.lowercase()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return false
        val driver = getDriver(norm) ?: return false
        return try {
            driver.prewarm(
                cwd = cwd,
                config = cfg,
                envPolicy = settings.envPolicy,
                permissionPolicy = permissionPolicy,
                projectTrusted = projectTrusted,
                explicitSystemPrompt = explicitSystemPrompt,
                appendSystemPrompt = appendSystemPrompt,
                mcpMode = mcpMode,
                forwardedMcpServers = forwardedMcpServers,
                debugLogSink = debugLogSink,
                initialModelId = initialModelId,
                initialThinkingLevel = initialThinkingLevel,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    public fun invalidateCaches(providerId: String? = null) {
        lock.withLock {
            if (providerId == null) {
                probeCache.clear()
                modelsCache.clear()
                exeSyncCache.clear()
                diskEntries.clear()
                if (discoveryCachePath != null) {
                    diskCacheLoaded = true
                    diskRevision++
                }
            } else {
                val norm = providerId.lowercase()
                probeCache.remove(norm)
                modelsCache.remove(norm)
                exeSyncCache.remove(norm)
                if (discoveryCachePath != null) {
                    ensureDiskCacheLoadedLocked()
                    if (diskEntries.remove(norm) != null) {
                        diskRevision++
                    }
                }
            }
        }
        flushDiskCache()
    }

    public suspend fun closeAll() {
        val scopesToCancel = lock.withLock {
            activeFlightScopes.toList().also { activeFlightScopes.clear() }
        }
        for (s in scopesToCancel) s.cancel()
        val drivers = allDrivers()
        if (drivers.size > 1) {
            coroutineScope {
                drivers.map { d -> async { runCatching { d.close() } } }.awaitAll()
            }
        } else {
            for (d in drivers) {
                runCatching { d.close() }
            }
        }
        processPool.closeAll()
        flushDiskCache()
        flushCliDebugLogs()
    }

    private fun defaultCommandFor(providerId: String, cfg: SingleCliBackendConfig): String =
        cfg.command?.takeIf { it.isNotBlank() } ?: providerId.removeSuffix("-cli")

    private fun buildFingerprint(
        providerId: String,
        cfg: SingleCliBackendConfig,
        cmd: String,
        exe: String?,
        exeFp: String?,
    ): String {
        val authFp = authMetadataFingerprintProvider(providerId)
        val argsFp = cfg.extraArgs.joinToString(",")
        return "v$CLI_DISCOVERY_CACHE_VERSION|$cmd|${exe.orEmpty()}|${exeFp.orEmpty().ifEmpty { "missing" }}|$authFp|$argsFp"
    }

    private fun resolveProviderIdentity(
        providerId: String,
        cfg: SingleCliBackendConfig,
        precomputedPathFp: String = pathEnvFingerprintProvider(),
    ): ResolvedProviderIdentity {
        val cmd = defaultCommandFor(providerId, cfg)
        val exe = executableResolver(cmd, null)
        val exeFp = if (exe != null) fileFingerprintProvider(exe) else null
        val fp = buildFingerprint(providerId, cfg, cmd, exe, exeFp)
        return ResolvedProviderIdentity(cmd = cmd, exe = exe, pathFp = precomputedPathFp, fingerprint = fp)
    }

    private fun validateOrResolveIdentity(
        providerId: String,
        cfg: SingleCliBackendConfig,
        cached: CachedProviderDiscoveryEntry,
        allowDirectStatFastPath: Boolean,
        precomputedPathFp: String = pathEnvFingerprintProvider(),
    ): ResolvedProviderIdentity {
        val cmd = defaultCommandFor(providerId, cfg)
        if (
            allowDirectStatFastPath &&
            cached.executablePath != null &&
            cached.command == cmd &&
            cached.pathEnvFingerprint == precomputedPathFp
        ) {
            val directFp = fileFingerprintProvider(cached.executablePath)
            if (directFp != null) {
                val fp = buildFingerprint(providerId, cfg, cmd, cached.executablePath, directFp)
                if (fp == cached.fingerprint) {
                    return ResolvedProviderIdentity(
                        cmd = cmd,
                        exe = cached.executablePath,
                        pathFp = precomputedPathFp,
                        fingerprint = fp,
                    )
                }
            }
        }
        return resolveProviderIdentity(providerId, cfg, precomputedPathFp)
    }

    private fun ensureDiskCacheLoadedLocked() {
        if (diskCacheLoaded) return
        diskCacheLoaded = true
        val path = discoveryCachePath ?: return
        val raw = readCliCacheText(path) ?: return
        val parsed = runCatching {
            PikAiJson.decodeFromString(CliDiscoveryDiskCachePayload.serializer(), raw)
        }.getOrNull() ?: return
        if (parsed.version != CLI_DISCOVERY_CACHE_VERSION) return
        diskEntries.clear()
        diskEntries.putAll(parsed.providers)
    }

    private fun recordDiskProbeLocked(
        providerId: String,
        identity: ResolvedProviderIdentity,
        nowMs: Long,
        status: CliProbeStatus,
    ) {
        ensureDiskCacheLoadedLocked()
        val prev = diskEntries[providerId]?.takeIf { it.fingerprint == identity.fingerprint }
        diskEntries[providerId] = CachedProviderDiscoveryEntry(
            fingerprint = identity.fingerprint,
            command = identity.cmd,
            executablePath = identity.exe,
            pathEnvFingerprint = identity.pathFp,
            probeUpdatedAtMs = nowMs,
            probeStatus = status,
            modelsUpdatedAtMs = prev?.modelsUpdatedAtMs ?: 0L,
            models = prev?.models,
        )
        diskRevision++
    }

    private fun recordDiskModelsLocked(
        providerId: String,
        identity: ResolvedProviderIdentity,
        nowMs: Long,
        models: List<Model>,
    ) {
        ensureDiskCacheLoadedLocked()
        val prev = diskEntries[providerId]?.takeIf { it.fingerprint == identity.fingerprint }
        diskEntries[providerId] = CachedProviderDiscoveryEntry(
            fingerprint = identity.fingerprint,
            command = identity.cmd,
            executablePath = identity.exe,
            pathEnvFingerprint = identity.pathFp,
            probeUpdatedAtMs = prev?.probeUpdatedAtMs ?: 0L,
            probeStatus = prev?.probeStatus,
            modelsUpdatedAtMs = nowMs,
            models = models,
        )
        diskRevision++
    }

    private fun flushDiskCache() {
        val path = discoveryCachePath ?: return
        diskWriteLock.withLock {
            val snapshot = lock.withLock {
                if (diskRevision == lastFlushedRevision) return@withLock null
                diskRevision to CliDiscoveryDiskCachePayload(
                    version = CLI_DISCOVERY_CACHE_VERSION,
                    providers = diskEntries.toMap(),
                )
            } ?: return@withLock
            persistDiskCachePayload(path, snapshot.second)
            lock.withLock {
                if (snapshot.first > lastFlushedRevision) {
                    lastFlushedRevision = snapshot.first
                }
            }
        }
    }

    private fun persistDiskCachePayload(path: String, payload: CliDiscoveryDiskCachePayload) {
        runCatching {
            val text = PikAiJson.encodeToString(CliDiscoveryDiskCachePayload.serializer(), payload)
            writeCliCacheText(path, text)
        }
    }
}
