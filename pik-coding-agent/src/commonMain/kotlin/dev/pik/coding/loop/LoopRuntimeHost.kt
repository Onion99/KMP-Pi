package dev.pik.coding.loop

import dev.pik.agent.StreamFn
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.formatIsoUtc
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.extensions.NoOpExtensionUiContext
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.LoadedResources
import dev.pik.coding.resources.ModelsConfigLoader
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.sdk.createCodingAgentAuthManager
import dev.pik.coding.session.SessionManager
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.config.McpStdioServerConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

private val READ_ONLY_FALLBACK_TOOLS: List<String> = listOf("read", "grep", "find", "ls")
private val WRITE_TOOL_NAMES: Set<String> = setOf("write", "edit", "bash", "powershell")

/**
 * Pure single source of truth for runtime tool/MCP/CLI-permission resolution shared by both
 * live [TrackSessionManager] step execution and [LoopPromptDryRunCompiler] zero-side-effect previews.
 */
public data class ResolvedRoleRuntimeConfig(
    val effectiveReadOnly: Boolean,
    val effectiveNoTools: Boolean,
    val effectiveTools: List<String>?,
    val effectiveEnableMcp: Boolean,
    val effectiveCliPermission: CliPermissionPolicy?,
)

public fun resolveEffectiveRoleRuntime(
    role: RoleSpec,
    forceReadOnly: Boolean,
    projectTrusted: Boolean,
    hasMcpManager: Boolean,
): ResolvedRoleRuntimeConfig {
    val isReadOnly = role.readOnly || forceReadOnly
    val effectiveNoTools = role.noTools
    val effectiveTools: List<String>? = if (effectiveNoTools) {
        emptyList()
    } else if (isReadOnly) {
        val configured = role.toolNames ?: READ_ONLY_FALLBACK_TOOLS
        configured.filterNot { it.lowercase() in WRITE_TOOL_NAMES }
    } else {
        role.toolNames
    }
    val effectiveEnableMcp = if (isReadOnly || effectiveNoTools || !projectTrusted) {
        false
    } else {
        role.enableMcp ?: hasMcpManager
    }
    val effectiveCliPermission = when {
        isReadOnly -> CliPermissionPolicy.PLAN
        role.cliPermission != null -> role.cliPermission
        else -> null
    }
    return ResolvedRoleRuntimeConfig(
        effectiveReadOnly = isReadOnly,
        effectiveNoTools = effectiveNoTools,
        effectiveTools = effectiveTools,
        effectiveEnableMcp = effectiveEnableMcp,
        effectiveCliPermission = effectiveCliPermission,
    )
}

/**
 * Shared long-lived runtime chassis for a loop execution.
 * Owns (or borrows without owning, when launched inside InteractiveMode) heavy singletons:
 * [SettingsManager], frozen [ModelRegistry], [AuthManager], [ApiRegistry]/[StreamFn],
 * root [CliBackendRegistry], and [McpManager] + [forwardedMcpServers].
 */
public class LoopRuntimeHost(
    public val baseCwd: String,
    public val agentDir: String?,
    public val sessionDir: String?,
    public val fs: FileSystem,
    public val processExecutor: ProcessExecutor,
    public val settingsManager: SettingsManager,
    public val modelRegistry: ModelRegistry,
    public val authManager: AuthManager?,
    public val apiRegistry: ApiRegistry?,
    public val streamFn: StreamFn?,
    public val mcpManager: McpManager?,
    public val forwardedMcpServers: List<CliMcpServerSpec>,
    public val cliBackendRegistry: CliBackendRegistry,
    public val defaultModel: Model?,
    public val projectTrusted: Boolean,
    public val uiContextProvider: () -> ExtensionUiContext = { NoOpExtensionUiContext },
    public val persistSessions: Boolean = true,
    public val supportsPauseControl: Boolean = true,
    private val ownsSharedResources: Boolean = true,
) {
    private val mcpConnectMutex = Mutex()
    private val resourcesCacheLock: PikLock = createPikLock()
    private val resourcesCache = LinkedHashMap<String, LoadedResources>()

    @Volatile
    private var mcpConnected: Boolean = !ownsSharedResources

    /**
     * Loads workspace context files (`AGENTS.md`/`CLAUDE.md`) and skills (`SKILL.md`) once per
     * normalized [cwd] and reuses the immutable snapshot across all steps in the loop run.
     */
    public fun getOrLoadResources(cwd: String): LoadedResources {
        val norm = fs.normalize(cwd)
        val cached = resourcesCacheLock.withLock { resourcesCache[norm] }
        if (cached != null) return cached
        val loaded = ResourceLoader.load(
            cwd = norm,
            agentDir = agentDir,
            includeContextFiles = true,
            includeSkills = true,
            includePromptTemplates = false,
            fs = fs,
        )
        return resourcesCacheLock.withLock {
            resourcesCache.getOrPut(norm) { loaded }
        }
    }

    public suspend fun ensureMcpConnected() {
        val mgr = mcpManager ?: return
        if (mcpConnected) return
        mcpConnectMutex.withLock {
            if (!mcpConnected) {
                mgr.connectAll()
                mcpConnected = true
            }
        }
    }

    public fun forkCliRegistryForTrack(): CliBackendRegistry =
        cliBackendRegistry.forkForLane(settingsManager.getCliBackendsSettings())

    public suspend fun close() {
        if (!ownsSharedResources) return
        withContext(NonCancellable) {
            runCatching { cliBackendRegistry.closeAll() }
            runCatching { mcpManager?.closeAll() }
            runCatching { apiRegistry?.close() }
        }
    }

    public companion object {
        /**
         * Borrows all heavy infrastructure from an existing [AgentSession] (e.g. TUI host session)
         * with zero cold-start penalty and without taking ownership of host-managed resources.
         */
        public fun fromExistingSession(
            session: AgentSession,
            uiContextProvider: () -> ExtensionUiContext = { session.uiContext },
            persistSessions: Boolean = session.sessionManager.getSessionFile() != null,
            supportsPauseControl: Boolean = true,
        ): LoopRuntimeHost {
            val cliSettings = session.settingsManager.getCliBackendsSettings()
            val rootCliReg = session.cliBackendRegistry ?: CliBackendRegistry(
                processPool = CliProcessPool(idleTimeoutMs = cliSettings.idleTimeoutMs),
                discoveryCachePath = null,
            )
            return LoopRuntimeHost(
                baseCwd = session.cwd,
                agentDir = session.agentDir,
                sessionDir = session.sessionManager.getSessionDir(),
                fs = session.fs,
                processExecutor = session.processExecutor,
                settingsManager = session.settingsManager,
                modelRegistry = session.modelRegistry,
                authManager = session.authManager,
                apiRegistry = null,
                streamFn = session.turnStreamFn,
                mcpManager = session.mcpManager,
                forwardedMcpServers = session.forwardedMcpServers,
                cliBackendRegistry = rootCliReg,
                defaultModel = session.model,
                projectTrusted = session.isProjectTrusted,
                uiContextProvider = uiContextProvider,
                persistSessions = persistSessions,
                supportsPauseControl = supportsPauseControl,
                ownsSharedResources = false,
            )
        }

        /**
         * Creates a standalone [LoopRuntimeHost] (for CLI `pik loop`, RPC, or tests), initializing
         * the shared [ModelRegistry] once up front so concurrent lanes never mutate it concurrently.
         */
        public fun create(
            cwd: String,
            agentDir: String? = null,
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
            processExecutor: ProcessExecutor = defaultProcessExecutor(),
            settingsManager: SettingsManager? = null,
            modelRegistry: ModelRegistry? = null,
            authManager: AuthManager? = null,
            apiRegistry: ApiRegistry? = null,
            streamFn: StreamFn? = null,
            defaultModel: Model? = null,
            trustProjectConfig: Boolean? = null,
            enableMcp: Boolean = true,
            uiContextProvider: () -> ExtensionUiContext = { NoOpExtensionUiContext },
            persistSessions: Boolean = true,
            supportsPauseControl: Boolean = true,
        ): LoopRuntimeHost {
            val normCwd = fs.normalize(cwd)
            val trusted = trustProjectConfig ?: ProjectTrustStore(agentDir = agentDir, fs = fs).isTrusted(normCwd)
            val settings = settingsManager ?: SettingsManager.load(
                cwd = normCwd,
                agentDir = agentDir,
                fs = fs,
                includeProjectSettings = trusted,
            )
            val registry = modelRegistry ?: ModelRegistry()
            if (modelRegistry == null) {
                val loaded = ModelsConfigLoader.load(
                    cwd = normCwd,
                    agentDir = agentDir,
                    includeProjectConfig = trusted,
                    fs = fs,
                )
                ModelsConfigLoader.applyTo(registry, loaded)
            }
            val auth = authManager ?: createCodingAgentAuthManager(agentDir = agentDir)
            val cliSettings = settings.getCliBackendsSettings()
            val discoveryPath = if (fs === defaultFileSystem()) {
                fs.resolve(resolveAgentDir(agentDir, fs), "cli-discovery-cache.json")
            } else {
                null
            }
            val cliReg = CliBackendRegistry(
                processPool = CliProcessPool(idleTimeoutMs = cliSettings.idleTimeoutMs),
                discoveryCachePath = discoveryPath,
            )
            cliReg.syncCustomAcpDrivers(cliSettings)
            val cachedCliModels = cliReg.getCachedModelsByProviderSync(cliSettings)
            if (cachedCliModels.isNotEmpty() && modelRegistry == null) {
                cliReg.syncModelsToRegistry(registry, cachedCliModels, cliSettings)
            }

            val forwardedSpecs = mutableListOf<CliMcpServerSpec>()
            val mcpMgr: McpManager? = if (enableMcp) {
                val loadedMcp = McpConfigLoader.load(
                    cwd = normCwd,
                    agentDir = agentDir,
                    fs = fs,
                    includeProjectConfig = trusted,
                )
                for ((name, cfg) in loadedMcp.servers) {
                    if (!cfg.enabled) continue
                    when (cfg) {
                        is McpStdioServerConfig -> forwardedSpecs += CliMcpServerSpec(
                            name = name,
                            transport = "stdio",
                            command = cfg.command,
                            args = cfg.args,
                            env = cfg.env,
                        )
                        is McpHttpServerConfig -> forwardedSpecs += CliMcpServerSpec(
                            name = name,
                            transport = "http",
                            url = cfg.url,
                            headers = cfg.headers,
                        )
                    }
                }
                if (loadedMcp.servers.isEmpty()) null else McpManager(
                    cwd = normCwd,
                    initialServers = loadedMcp.servers,
                    authManager = auth,
                    oauthStateStore = McpManager.defaultOAuthStore(agentDir, fs),
                    fs = fs,
                )
            } else {
                null
            }

            val ownedApi = if (apiRegistry == null && streamFn == null) ApiRegistry() else null
            return LoopRuntimeHost(
                baseCwd = normCwd,
                agentDir = agentDir,
                sessionDir = sessionDir,
                fs = fs,
                processExecutor = processExecutor,
                settingsManager = settings,
                modelRegistry = registry,
                authManager = auth,
                apiRegistry = apiRegistry ?: ownedApi,
                streamFn = streamFn,
                mcpManager = mcpMgr,
                forwardedMcpServers = forwardedSpecs,
                cliBackendRegistry = cliReg,
                defaultModel = defaultModel,
                projectTrusted = trusted,
                uiContextProvider = uiContextProvider,
                persistSessions = persistSessions,
                supportsPauseControl = supportsPauseControl,
                ownsSharedResources = true,
            )
        }
    }
}

public data class SessionUsageSnapshot(
    val totalTokens: Long,
    val totalCostUsd: Double,
)

/**
 * Per-track session lifecycle manager holding dedicated [CliBackendRegistry] (with isolated
 * [CliProcessPool]) and pooled [AgentSession] slots for [SessionPolicy.ReuseRole].
 */
public class TrackSessionManager(
    public val trackId: String,
    private val host: LoopRuntimeHost,
    public val trackCliRegistry: CliBackendRegistry,
    private val trackSessionsDir: String,
    private val roleBaseUiContext: (roleId: String) -> ExtensionUiContext = { host.uiContextProvider() },
) {
    internal class DynamicCliDebugSink(private val fs: FileSystem) {
        private val lock: PikLock = createPikLock()

        @Volatile
        private var activeTarget: Pair<String, String>? = null // path to stepTag

        @Volatile
        private var closed: Boolean = false

        @Volatile
        private var preparedDir: String? = null

        fun activate(path: String?, stepTag: String) {
            lock.withLock {
                if (closed) return@withLock
                activeTarget = if (path.isNullOrBlank()) null else (path to stepTag)
            }
        }

        fun deactivate() {
            lock.withLock {
                activeTarget = null
            }
        }

        fun closeAndDeactivate() {
            lock.withLock {
                closed = true
                activeTarget = null
            }
        }

        fun activeSinkOrNull(): ((String, String) -> Unit)? = if (!closed && activeTarget != null) sink else null

        private val sink: (String, String) -> Unit = { dir, line ->
            val target = lock.withLock { if (closed) null else activeTarget }
            if (target != null) {
                val (path, stepTag) = target
                val ts = formatIsoUtc(currentTimeMillis())
                val formatted = "[$ts] [$stepTag] $dir $line"
                if (fs === defaultFileSystem()) {
                    lock.withLock {
                        if (!closed && activeTarget != null) {
                            appendDebugLogLine(path, formatted)
                        }
                    }
                } else {
                    lock.withLock {
                        if (closed || activeTarget == null) return@withLock
                        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
                        if (slash > 0) {
                            val dirPath = path.substring(0, slash)
                            if (preparedDir != dirPath) {
                                runCatching { fs.mkdirs(dirPath) }
                                preparedDir = dirPath
                            }
                        }
                        runCatching { fs.appendText(path, formatted + "\n") }
                    }
                }
            }
        }
    }

    private data class PooledSlot(
        val session: AgentSession,
        val extension: LoopSessionExtension,
        val cliDebugSink: DynamicCliDebugSink,
        val effectiveEnableMcp: Boolean,
        var stepsOnCurrentSession: Int = 0,
        var lastTokens: Long = 0L,
        var lastCostUsd: Double = 0.0,
    )

    private val reusePool = LinkedHashMap<String, PooledSlot>()
    private val freshShellPool = LinkedHashMap<String, PooledSlot>()

    public data class AcquiredStepSession(
        val session: AgentSession,
        val extension: LoopSessionExtension,
        val isEphemeral: Boolean,
        val baselineTokens: Long,
        val baselineCostUsd: Double,
        val acquisitionMode: SessionAcquisitionMode = SessionAcquisitionMode.CREATED_NEW,
        val stepsOnCurrentSession: Int = 1,
        val parentSessionFile: String? = null,
        val cliWireLogFile: String? = null,
        val effectiveEnableMcp: Boolean = false,
    ) {
        internal var cliDebugSinkHolder: DynamicCliDebugSink? = null
    }

    /**
     * Resolves or creates an [AgentSession] for [role], enforcing runtime read-only isolation
     * and non-mutating shared infrastructure reuse.
     *
     * For [SessionPolicy.Fresh], reuses a warm role-scoped session shell via [AgentSession.newSession]
     * (creating a brand-new SessionManager file, clean message history, and zero prior context carryover)
     * so repeated fresh steps avoid rebuilding tools, extensions, and system prompts from scratch.
     */
    public suspend fun acquireForStep(
        runId: String,
        stepRunId: String,
        step: LoopNode.Step,
        role: RoleSpec,
        effectiveCwd: String,
        forceReadOnly: Boolean,
        previousTrackSessionFile: String?,
        previousRoleSessionFile: String? = null,
        previousRoleSessionSteps: Int = 0,
        cliWireLogFile: String? = null,
        blackboardReader: () -> Map<String, BlackboardEntry>,
    ): AcquiredStepSession {
        val isReadOnly = role.readOnly || forceReadOnly
        val poolKey = "${role.id}::$effectiveCwd::$isReadOnly"
        val wireStepTag = "$trackId/${step.id}#${stepRunId}"

        fun configureCliWireLog(session: AgentSession, sinkHolder: DynamicCliDebugSink): String? {
            val effectiveWire = if (session.model.isCliBackend && !cliWireLogFile.isNullOrBlank()) cliWireLogFile else null
            sinkHolder.activate(effectiveWire, wireStepTag)
            return effectiveWire
        }

        if (step.sessionPolicy is SessionPolicy.ReuseRole) {
            var existing = reusePool[poolKey]
            var reopenedFromDisk = false
            if (existing == null &&
                !previousRoleSessionFile.isNullOrBlank() &&
                host.persistSessions &&
                host.fs.exists(previousRoleSessionFile) &&
                host.fs.isFile(previousRoleSessionFile)
            ) {
                val reopenedSm = runCatching {
                    SessionManager.open(previousRoleSessionFile, effectiveCwd, trackSessionsDir, host.fs)
                }.getOrNull()
                if (reopenedSm != null) {
                    val reopenedExt = LoopSessionExtension(
                        readOnly = isReadOnly,
                        blackboardReader = blackboardReader,
                    ).also { it.resetForStep(stepRunId, blackboardReader) }
                    val sinkHolder = DynamicCliDebugSink(host.fs)
                    val (reopenedSession, effMcp) = createStepSession(
                        role = role,
                        effectiveCwd = effectiveCwd,
                        isReadOnly = isReadOnly,
                        parentSession = previousTrackSessionFile,
                        extensions = listOf(reopenedExt),
                        cliDebugSink = sinkHolder,
                        existingSessionManager = reopenedSm,
                    )
                    val priorStats = reopenedSession.getSessionStats()
                    existing = PooledSlot(
                        session = reopenedSession,
                        extension = reopenedExt,
                        cliDebugSink = sinkHolder,
                        effectiveEnableMcp = effMcp,
                        stepsOnCurrentSession = previousRoleSessionSteps.coerceAtLeast(0),
                        lastTokens = priorStats.tokens.total,
                        lastCostUsd = priorStats.cost,
                    )
                    reusePool[poolKey] = existing
                    reopenedFromDisk = true
                }
            }
            if (existing != null) {
                val policy = step.sessionPolicy
                val hitMaxSteps = policy.maxStepsPerSession != null &&
                    existing.stepsOnCurrentSession >= policy.maxStepsPerSession
                val ctxUsage = existing.session.getContextUsage()
                val ratio = ctxUsage.ratio
                val hitRatio = policy.maxContextRatio != null && ctxUsage.tokens != null && ratio >= policy.maxContextRatio

                var effectiveParent: String? = previousTrackSessionFile
                val acqMode = if (hitMaxSteps || hitRatio) {
                    val prevFile = existing.session.sessionManager.getSessionFile() ?: previousTrackSessionFile
                    effectiveParent = prevFile
                    existing.session.newSession(parentSession = prevFile)
                    existing.stepsOnCurrentSession = 0
                    existing.lastTokens = 0L
                    existing.lastCostUsd = 0.0
                    if (hitMaxSteps) {
                        SessionAcquisitionMode.REUSED_ROLE_ROLLED_OVER_MAX_STEPS
                    } else {
                        SessionAcquisitionMode.REUSED_ROLE_ROLLED_OVER_CONTEXT_RATIO
                    }
                } else if (reopenedFromDisk) {
                    SessionAcquisitionMode.REOPENED_FROM_DISK
                } else {
                    SessionAcquisitionMode.REUSED_ROLE
                }
                existing.stepsOnCurrentSession++
                existing.extension.resetForStep(stepRunId, blackboardReader)
                existing.session.uiContext = roleBaseUiContext(role.id)
                stampLoopMeta(existing.session, runId, trackId, stepRunId, step.id, role.id)
                val effectiveWire = configureCliWireLog(existing.session, existing.cliDebugSink)
                return AcquiredStepSession(
                    session = existing.session,
                    extension = existing.extension,
                    isEphemeral = false,
                    baselineTokens = existing.lastTokens,
                    baselineCostUsd = existing.lastCostUsd,
                    acquisitionMode = acqMode,
                    stepsOnCurrentSession = existing.stepsOnCurrentSession,
                    parentSessionFile = effectiveParent,
                    cliWireLogFile = effectiveWire,
                    effectiveEnableMcp = existing.effectiveEnableMcp,
                ).also { it.cliDebugSinkHolder = existing.cliDebugSink }
            }
        } else {
            // SessionPolicy.Fresh warm-shell fast path: cleanly start a brand-new SessionManager + empty
            // message history via newSession() without rescanning skills or rebuilding tools/system prompt.
            val warmShell = freshShellPool[poolKey]
            if (warmShell != null && !warmShell.session.isBusy) {
                warmShell.session.newSession(parentSession = previousTrackSessionFile)
                warmShell.extension.resetForStep(stepRunId, blackboardReader)
                warmShell.session.uiContext = roleBaseUiContext(role.id)
                stampLoopMeta(warmShell.session, runId, trackId, stepRunId, step.id, role.id)
                val effectiveWire = configureCliWireLog(warmShell.session, warmShell.cliDebugSink)
                return AcquiredStepSession(
                    session = warmShell.session,
                    extension = warmShell.extension,
                    isEphemeral = false,
                    baselineTokens = 0L,
                    baselineCostUsd = 0.0,
                    acquisitionMode = SessionAcquisitionMode.FRESH_WARM_SHELL_RESET,
                    stepsOnCurrentSession = 1,
                    parentSessionFile = previousTrackSessionFile,
                    cliWireLogFile = effectiveWire,
                    effectiveEnableMcp = warmShell.effectiveEnableMcp,
                ).also { it.cliDebugSinkHolder = warmShell.cliDebugSink }
            }
        }

        val extension = LoopSessionExtension(
            readOnly = isReadOnly,
            blackboardReader = blackboardReader,
        ).also { it.resetForStep(stepRunId, blackboardReader) }
        val sinkHolder = DynamicCliDebugSink(host.fs)

        val (session, effMcp) = createStepSession(
            role = role,
            effectiveCwd = effectiveCwd,
            isReadOnly = isReadOnly,
            parentSession = previousTrackSessionFile,
            extensions = listOf(extension),
            cliDebugSink = sinkHolder,
        )
        session.uiContext = roleBaseUiContext(role.id)
        stampLoopMeta(session, runId, trackId, stepRunId, step.id, role.id)
        val effectiveWire = configureCliWireLog(session, sinkHolder)

        if (step.sessionPolicy is SessionPolicy.ReuseRole) {
            reusePool[poolKey] = PooledSlot(
                session = session,
                extension = extension,
                cliDebugSink = sinkHolder,
                effectiveEnableMcp = effMcp,
                stepsOnCurrentSession = 1,
            )
            return AcquiredStepSession(
                session = session,
                extension = extension,
                isEphemeral = false,
                baselineTokens = 0L,
                baselineCostUsd = 0.0,
                acquisitionMode = SessionAcquisitionMode.CREATED_NEW,
                stepsOnCurrentSession = 1,
                parentSessionFile = previousTrackSessionFile,
                cliWireLogFile = effectiveWire,
                effectiveEnableMcp = effMcp,
            ).also { it.cliDebugSinkHolder = sinkHolder }
        }
        if (freshShellPool[poolKey] == null) {
            freshShellPool[poolKey] = PooledSlot(
                session = session,
                extension = extension,
                cliDebugSink = sinkHolder,
                effectiveEnableMcp = effMcp,
                stepsOnCurrentSession = 1,
            )
            return AcquiredStepSession(
                session = session,
                extension = extension,
                isEphemeral = false,
                baselineTokens = 0L,
                baselineCostUsd = 0.0,
                acquisitionMode = SessionAcquisitionMode.CREATED_NEW,
                stepsOnCurrentSession = 1,
                parentSessionFile = previousTrackSessionFile,
                cliWireLogFile = effectiveWire,
                effectiveEnableMcp = effMcp,
            ).also { it.cliDebugSinkHolder = sinkHolder }
        }
        return AcquiredStepSession(
            session = session,
            extension = extension,
            isEphemeral = true,
            baselineTokens = 0L,
            baselineCostUsd = 0.0,
            acquisitionMode = SessionAcquisitionMode.CREATED_NEW,
            stepsOnCurrentSession = 1,
            parentSessionFile = previousTrackSessionFile,
            cliWireLogFile = effectiveWire,
            effectiveEnableMcp = effMcp,
        ).also { it.cliDebugSinkHolder = sinkHolder }
    }

    public suspend fun releaseAfterStep(
        acquired: AcquiredStepSession,
        step: LoopNode.Step,
        role: RoleSpec,
        effectiveCwd: String,
        forceReadOnly: Boolean,
    ): SessionUsageSnapshot {
        acquired.cliDebugSinkHolder?.deactivate()
        val stats = acquired.session.getSessionStats()
        val deltaTokens = (stats.tokens.total - acquired.baselineTokens).coerceAtLeast(0L)
        val deltaCost = (stats.cost - acquired.baselineCostUsd).coerceAtLeast(0.0)

        if (acquired.isEphemeral) {
            runCatching { acquired.session.sessionManager.flush() }
            runCatching { acquired.session.close() }
        } else {
            if (step.sessionPolicy is SessionPolicy.ReuseRole) {
                val isReadOnly = role.readOnly || forceReadOnly
                val poolKey = "${role.id}::$effectiveCwd::$isReadOnly"
                reusePool[poolKey]?.let { slot ->
                    slot.lastTokens = stats.tokens.total
                    slot.lastCostUsd = stats.cost
                }
            }
            runCatching { acquired.session.sessionManager.flush() }
        }
        return SessionUsageSnapshot(totalTokens = deltaTokens, totalCostUsd = deltaCost)
    }

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            for (slot in reusePool.values) {
                slot.cliDebugSink.closeAndDeactivate()
                runCatching { slot.session.sessionManager.flush() }
                runCatching { slot.session.close() }
            }
            reusePool.clear()
            for (slot in freshShellPool.values) {
                slot.cliDebugSink.closeAndDeactivate()
                runCatching { slot.session.sessionManager.flush() }
                runCatching { slot.session.close() }
            }
            freshShellPool.clear()
            runCatching { trackCliRegistry.closeAll() }
        }
    }

    private fun createStepSession(
        role: RoleSpec,
        effectiveCwd: String,
        isReadOnly: Boolean,
        parentSession: String?,
        extensions: List<PikExtension>,
        cliDebugSink: DynamicCliDebugSink,
        existingSessionManager: SessionManager? = null,
    ): Pair<AgentSession, Boolean> {
        val sm = existingSessionManager ?: if (host.persistSessions) {
            SessionManager.create(
                cwd = effectiveCwd,
                sessionDir = trackSessionsDir,
                fs = host.fs,
                agentDir = host.agentDir,
            ).apply {
                if (!parentSession.isNullOrBlank()) {
                    newSession(parentSession = parentSession)
                }
            }
        } else {
            SessionManager.inMemory(effectiveCwd)
        }

        // Runtime-enforced read-only isolation via shared pure resolver (single source of truth with Dry-Run preview).
        val runtimeCfg = resolveEffectiveRoleRuntime(
            role = role,
            forceReadOnly = isReadOnly,
            projectTrusted = host.projectTrusted,
            hasMcpManager = host.mcpManager != null,
        )
        val effectiveNoTools = runtimeCfg.effectiveNoTools
        val effectiveTools = runtimeCfg.effectiveTools
        val effectiveEnableMcp = runtimeCfg.effectiveEnableMcp
        val effectiveCliPermission = runtimeCfg.effectiveCliPermission

        val explicitModel = if (role.modelSpec == null && role.provider == null && role.cliBackend == null) {
            host.defaultModel
        } else {
            null
        }

        val created = createAgentSession(
            CreateAgentSessionOptions(
                cwd = effectiveCwd,
                agentDir = host.agentDir,
                model = explicitModel,
                modelSpec = role.modelSpec,
                provider = role.provider,
                cliBackend = role.cliBackend,
                cliPermission = effectiveCliPermission,
                cliDebugLogSinkProvider = { cliDebugSink.activeSinkOrNull() },
                cliBackendRegistry = trackCliRegistry,
                ownsCliBackendRegistry = false,
                thinkingLevel = role.thinkingLevel,
                systemPrompt = role.systemPrompt,
                appendSystemPrompt = role.appendSystemPrompt,
                toolNames = effectiveTools,
                noTools = effectiveNoTools,
                extensions = extensions,
                sessionManager = sm,
                settingsManager = host.settingsManager,
                modelRegistry = host.modelRegistry,
                skipModelRegistryMutation = true,
                authManager = host.authManager,
                apiRegistry = host.apiRegistry,
                streamFn = host.streamFn,
                includePromptTemplates = false,
                preloadedResources = host.getOrLoadResources(effectiveCwd),
                enableMcp = effectiveEnableMcp,
                trustProjectConfig = host.projectTrusted,
                mcpManager = if (effectiveEnableMcp) host.mcpManager else null,
                ownsMcpManager = false,
                forwardedMcpServers = if (effectiveEnableMcp) host.forwardedMcpServers else emptyList(),
                fs = host.fs,
                processExecutor = host.processExecutor,
            ),
        )
        if (effectiveEnableMcp && host.mcpManager != null && host.mcpManager.buildAgentTools().isNotEmpty()) {
            created.refreshMcpTools()
        }
        return created to effectiveEnableMcp
    }

    private fun stampLoopMeta(
        session: AgentSession,
        runId: String,
        trackId: String,
        stepRunId: String,
        stepId: String,
        roleId: String,
    ) {
        runCatching {
            session.appendCustomEntry(
                customType = "pik.loop.meta",
                data = buildJsonObject {
                    put("runId", runId)
                    put("trackId", trackId)
                    put("stepRunId", stepRunId)
                    put("stepId", stepId)
                    put("roleId", roleId)
                },
            )
        }
    }
}
