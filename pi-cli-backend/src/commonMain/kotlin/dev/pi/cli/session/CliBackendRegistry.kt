package dev.pi.cli.session

import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelCost
import dev.pi.ai.model.ModelInputModality
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.ai.util.currentTimeMillis
import dev.pi.cli.config.CliBackendsSettings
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
import dev.pi.cli.process.isCliProcessSupported
import dev.pi.cli.process.resolveCliExecutable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Central registry managing built-in CLI drivers (`codex-cli`, `claude-cli`, `agy-cli`),
 * custom ACP backends, TTL-cached status probes, dynamic model discovery, and process pool cleanup.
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
    initialDrivers: List<CliDriver>? = null,
) {
    private val lock: PiLock = createPiLock()
    private val driversByProvider = LinkedHashMap<String, CliDriver>()
    private val probeCache = LinkedHashMap<String, Pair<Long, CliProbeStatus>>()
    private val modelsCache = LinkedHashMap<String, Pair<Long, List<Model>>>()
    private val exeSyncCache = LinkedHashMap<String, Pair<Long, Boolean>>()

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
        if (!forceRefresh) {
            val cached = lock.withLock {
                probeCache[norm]?.let { (ts, st) ->
                    if (now - ts < probeCacheTtlMs) st else null
                }
            }
            if (cached != null) return cached
        }
        val driver = getDriver(norm)
            ?: return CliProbeStatus(norm, CliAvailabilityState.ERROR, detail = "Unknown CLI backend '$providerId'")
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) {
            val disabled = CliProbeStatus(norm, CliAvailabilityState.NOT_INSTALLED, detail = "Disabled in settings")
            lock.withLock { probeCache[norm] = now to disabled }
            return disabled
        }
        val status = driver.probeStatus(cfg)
        lock.withLock {
            probeCache[norm] = now to status
            exeSyncCache[norm] = now to status.isReady
        }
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
        if (!forceRefresh) {
            val cached = lock.withLock {
                modelsCache[norm]?.let { (ts, list) ->
                    if (now - ts < modelsCacheTtlMs) list else null
                }
            }
            if (cached != null) return cached
        }
        val driver = getDriver(norm) ?: return emptyList()
        val cfg = settings.configForProvider(norm)
        if (!cfg.enabled) return emptyList()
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

    public fun invalidateCaches() {
        lock.withLock {
            probeCache.clear()
            modelsCache.clear()
            exeSyncCache.clear()
        }
    }

    public suspend fun closeAll() {
        val drivers = allDrivers()
        for (d in drivers) {
            runCatching { d.close() }
        }
        processPool.closeAll()
    }
}
