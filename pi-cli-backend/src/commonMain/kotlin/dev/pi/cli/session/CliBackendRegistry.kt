package dev.pi.cli.session

import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelCost
import dev.pi.ai.model.ModelInputModality
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.ai.util.currentTimeMillis
import dev.pi.cli.config.CliBackendsSettings
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.SingleCliBackendConfig
import dev.pi.cli.driver.AcpCliDriver
import dev.pi.cli.driver.AgyCliDriver
import dev.pi.cli.driver.ClaudeStreamJsonDriver
import dev.pi.cli.driver.CliAvailabilityState
import dev.pi.cli.driver.CliDriver
import dev.pi.cli.driver.CliProbeStatus
import dev.pi.cli.driver.CodexAppServerDriver
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.process.DefaultLineProcessFactory
import dev.pi.cli.process.DefaultOneShotCommandRunner
import dev.pi.cli.process.LineProcessFactory
import dev.pi.cli.process.OneShotCommandRunner
import dev.pi.cli.process.cliAuthMetadataFingerprint
import dev.pi.cli.process.cliDefaultDiscoveryCachePath
import dev.pi.cli.process.cliFileFingerprint
import dev.pi.cli.process.flushCliDebugLogs
import dev.pi.cli.process.isCliProcessSupported
import dev.pi.cli.process.readCliCacheText
import dev.pi.cli.process.resolveCliExecutable
import dev.pi.cli.process.writeCliCacheText
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable

private const val CLI_DISCOVERY_CACHE_VERSION: Int = 2
private const val DISK_PROBE_TTL_MS: Long = 600_000L // 10 minutes (invalidated immediately on exe/auth mtime change)
private const val DISK_MODELS_TTL_MS: Long = 86_400_000L // 24 hours (invalidated immediately on exe/auth mtime change)

@Serializable
private data class CachedProviderDiscoveryEntry(
    val fingerprint: String,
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
 * custom ACP backends, TTL + binary/auth-fingerprint-validated disk caching, dynamic model
 * discovery, background pre-warming, and process pool cleanup.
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
) {
    private val lock: PiLock = createPiLock()
    private val driversByProvider = LinkedHashMap<String, CliDriver>()
    private val probeCache = LinkedHashMap<String, Pair<Long, CliProbeStatus>>()
    private val modelsCache = LinkedHashMap<String, Pair<Long, List<Model>>>()
    private val exeSyncCache = LinkedHashMap<String, Pair<Long, Boolean>>()
    private var diskCacheLoaded = false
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
        val fp = computeProviderFingerprint(norm, cfg)
        if (!forceRefresh) {
            val memHit = lock.withLock {
                probeCache[norm]?.let { (ts, st) ->
                    if (now - ts < probeCacheTtlMs) st else null
                }
            }
            if (memHit != null) return memHit
            val diskHit = lookupDiskProbe(norm, fp, now)
            if (diskHit != null) {
                lock.withLock {
                    probeCache[norm] = now to diskHit
                    exeSyncCache[norm] = now to diskHit.isReady
                }
                return diskHit
            }
        }
        val driver = getDriver(norm)
            ?: return CliProbeStatus(norm, CliAvailabilityState.ERROR, detail = "Unknown CLI backend '$providerId'")
        val status = driver.probeStatus(cfg)
        lock.withLock {
            probeCache[norm] = now to status
            exeSyncCache[norm] = now to status.isReady
        }
        saveDiskProbe(norm, fp, now, status)
        return status
    }

    public suspend fun probeAll(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<CliProbeStatus> {
        syncCustomAcpDrivers(settings)
        val drivers = allDrivers()
        return coroutineScope {
            drivers.map { d ->
                async { probeStatus(d.providerId, settings, forceRefresh = forceRefresh) }
            }.awaitAll()
        }
    }

    public suspend fun discoverModels(
        providerId: String,
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<Model> {
        syncCustomAcpDrivers(settings)
        val norm = providerId.lowercase()
        val now = clockMs()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return emptyList()
        val fp = computeProviderFingerprint(norm, cfg)
        if (!forceRefresh) {
            val memHit = lock.withLock {
                modelsCache[norm]?.let { (ts, list) ->
                    if (now - ts < modelsCacheTtlMs) list else null
                }
            }
            if (memHit != null) return memHit
            val diskHit = lookupDiskModels(norm, fp, now)
            if (diskHit != null) {
                lock.withLock { modelsCache[norm] = now to diskHit }
                return diskHit
            }
        }
        val driver = getDriver(norm) ?: return emptyList()
        val models = buildList {
            if (norm.startsWith("acp-")) {
                val customKey = norm.removePrefix("acp-")
                val defId = settings.customAcp[customKey]?.defaultModel ?: "default"
                add(
                    Model(
                        id = defId,
                        name = "$customKey (ACP CLI)",
                        api = KnownApi.CLI_ACP,
                        provider = norm,
                        baseUrl = "",
                        reasoning = true,
                        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                        cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    ),
                )
            }
            addAll(driver.discoverModels(cfg))
        }
        lock.withLock { modelsCache[norm] = now to models }
        saveDiskModels(norm, fp, now, models)
        return models
    }

    public suspend fun discoverAllModels(
        settings: CliBackendsSettings,
        forceRefresh: Boolean = false,
    ): List<Model> {
        syncCustomAcpDrivers(settings)
        val drivers = allDrivers()
        return coroutineScope {
            drivers.map { d ->
                async { discoverModels(d.providerId, settings, forceRefresh = forceRefresh) }
            }.awaitAll().flatten()
        }
    }

    /**
     * Background pre-warms a CLI backend's warm process pool connection (spawning + completing
     * `initialize` handshake) so the first user prompt incurs ~0 ms local cold-start latency.
     */
    public suspend fun prewarm(
        providerId: String,
        cwd: String,
        settings: CliBackendsSettings,
        permissionPolicy: CliPermissionPolicy = CliPermissionPolicy.ASK,
        projectTrusted: Boolean = true,
    ): Boolean {
        if (!platformSupported()) return false
        syncCustomAcpDrivers(settings)
        val norm = providerId.lowercase()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return false
        val driver = getDriver(norm) ?: return false
        return runCatching {
            driver.prewarm(
                cwd = cwd,
                config = cfg,
                envPolicy = settings.envPolicy,
                permissionPolicy = permissionPolicy,
                projectTrusted = projectTrusted,
            )
        }.getOrDefault(false)
    }

    public fun invalidateCaches(providerId: String? = null) {
        val snapshotToWrite = lock.withLock {
            if (providerId == null) {
                probeCache.clear()
                modelsCache.clear()
                exeSyncCache.clear()
                diskEntries.clear()
            } else {
                val norm = providerId.lowercase()
                probeCache.remove(norm)
                modelsCache.remove(norm)
                exeSyncCache.remove(norm)
                ensureDiskCacheLoadedLocked()
                diskEntries.remove(norm)
            }
            if (discoveryCachePath != null) {
                CliDiscoveryDiskCachePayload(version = CLI_DISCOVERY_CACHE_VERSION, providers = diskEntries.toMap())
            } else {
                null
            }
        }
        if (snapshotToWrite != null && discoveryCachePath != null) {
            persistDiskCachePayload(discoveryCachePath, snapshotToWrite)
        }
    }

    public suspend fun closeAll() {
        val drivers = allDrivers()
        for (d in drivers) {
            runCatching { d.close() }
        }
        processPool.closeAll()
        flushCliDebugLogs()
    }

    private fun computeProviderFingerprint(providerId: String, cfg: SingleCliBackendConfig): String {
        val cmd = cfg.command?.takeIf { it.isNotBlank() } ?: providerId.removeSuffix("-cli")
        val exe = executableResolver(cmd, null)
        val exeFp = if (exe != null) fileFingerprintProvider(exe).orEmpty() else "missing"
        val authFp = authMetadataFingerprintProvider(providerId)
        val argsFp = cfg.extraArgs.joinToString(",")
        return "v$CLI_DISCOVERY_CACHE_VERSION|$cmd|${exe.orEmpty()}|$exeFp|$authFp|$argsFp"
    }

    private fun ensureDiskCacheLoadedLocked() {
        if (diskCacheLoaded) return
        diskCacheLoaded = true
        val path = discoveryCachePath ?: return
        val raw = readCliCacheText(path) ?: return
        val parsed = runCatching {
            PiAiJson.decodeFromString(CliDiscoveryDiskCachePayload.serializer(), raw)
        }.getOrNull() ?: return
        if (parsed.version != CLI_DISCOVERY_CACHE_VERSION) return
        diskEntries.clear()
        diskEntries.putAll(parsed.providers)
    }

    private fun lookupDiskProbe(providerId: String, fingerprint: String, nowMs: Long): CliProbeStatus? {
        if (discoveryCachePath == null) return null
        return lock.withLock {
            ensureDiskCacheLoadedLocked()
            val entry = diskEntries[providerId] ?: return@withLock null
            if (entry.fingerprint != fingerprint) return@withLock null
            val st = entry.probeStatus ?: return@withLock null
            if (nowMs - entry.probeUpdatedAtMs < DISK_PROBE_TTL_MS) st else null
        }
    }

    private fun lookupDiskModels(providerId: String, fingerprint: String, nowMs: Long): List<Model>? {
        if (discoveryCachePath == null) return null
        return lock.withLock {
            ensureDiskCacheLoadedLocked()
            val entry = diskEntries[providerId] ?: return@withLock null
            if (entry.fingerprint != fingerprint) return@withLock null
            val list = entry.models ?: return@withLock null
            if (nowMs - entry.modelsUpdatedAtMs < DISK_MODELS_TTL_MS) list else null
        }
    }

    private fun saveDiskProbe(providerId: String, fingerprint: String, nowMs: Long, status: CliProbeStatus) {
        val path = discoveryCachePath ?: return
        val payload = lock.withLock {
            ensureDiskCacheLoadedLocked()
            val prev = diskEntries[providerId]?.takeIf { it.fingerprint == fingerprint }
            diskEntries[providerId] = CachedProviderDiscoveryEntry(
                fingerprint = fingerprint,
                probeUpdatedAtMs = nowMs,
                probeStatus = status,
                modelsUpdatedAtMs = prev?.modelsUpdatedAtMs ?: 0L,
                models = prev?.models,
            )
            CliDiscoveryDiskCachePayload(version = CLI_DISCOVERY_CACHE_VERSION, providers = diskEntries.toMap())
        }
        persistDiskCachePayload(path, payload)
    }

    private fun saveDiskModels(providerId: String, fingerprint: String, nowMs: Long, models: List<Model>) {
        val path = discoveryCachePath ?: return
        val payload = lock.withLock {
            ensureDiskCacheLoadedLocked()
            val prev = diskEntries[providerId]?.takeIf { it.fingerprint == fingerprint }
            diskEntries[providerId] = CachedProviderDiscoveryEntry(
                fingerprint = fingerprint,
                probeUpdatedAtMs = prev?.probeUpdatedAtMs ?: 0L,
                probeStatus = prev?.probeStatus,
                modelsUpdatedAtMs = nowMs,
                models = models,
            )
            CliDiscoveryDiskCachePayload(version = CLI_DISCOVERY_CACHE_VERSION, providers = diskEntries.toMap())
        }
        persistDiskCachePayload(path, payload)
    }

    private fun persistDiskCachePayload(path: String, payload: CliDiscoveryDiskCachePayload) {
        runCatching {
            val text = PiAiJson.encodeToString(CliDiscoveryDiskCachePayload.serializer(), payload)
            writeCliCacheText(path, text)
        }
    }
}
