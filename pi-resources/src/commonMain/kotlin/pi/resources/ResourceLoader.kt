package pi.resources

import kotlin.concurrent.Volatile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface FileReadResult {
    data object NotFound : FileReadResult
    data class Content(val path: String, val text: String) : FileReadResult
    data class Failure(val diagnostic: ResourceDiagnostic) : FileReadResult
}

/** Platform-neutral storage boundary used by [ResourceLoader] to inspect settings, trust markers, and context files. */
interface ResourceFileSystem {
    val workspaceRoot: String
    val cwd: String
    val agentDir: String
    val userSettingsPath: String?
    val projectSettingsPath: String?

    suspend fun readUserSettings(): FileReadResult

    suspend fun readProjectSettings(): FileReadResult

    suspend fun detectTrustRequiringResources(): List<TrustRequiringResourceKind>

    suspend fun discoverContextFiles(): ContextDiscoveryResult
}

data class ResourceLoaderOptions(
    val explicitSettings: SettingsLayer = SettingsLayer(),
    val trustOverride: Boolean? = null,
    val prompter: ProjectTrustPrompter? = null,
)

/** Immutable resource snapshot pinned at the start of a run and refreshed on [ResourceLoader.reload]. */
data class ResourceSnapshot(
    val generation: Long,
    val workspaceRoot: String,
    val cwd: String,
    val agentDir: String,
    val settings: EffectiveSettings,
    val projectTrusted: Boolean,
    val trustStatus: ProjectTrustStatus,
    val contextFiles: List<ContextFile>,
    val diagnostics: List<ResourceDiagnostic>,
) {
    val isLoaded: Boolean get() = generation > 0L

    fun renderContextInstructions(): String? = renderContextInstructions(contextFiles)
}

/**
 * Coordinates settings merging, project trust resolution, and context instruction discovery
 * into immutable [ResourceSnapshot] instances.
 */
class ResourceLoader(
    private val fileSystem: ResourceFileSystem,
    private val trustStore: ProjectTrustStore? = null,
    initialOptions: ResourceLoaderOptions = ResourceLoaderOptions(),
) {
    private val mutex = Mutex()
    private var options: ResourceLoaderOptions = initialOptions

    @Volatile
    private var snapshot: ResourceSnapshot = emptySnapshot()

    fun currentSnapshot(): ResourceSnapshot = snapshot

    suspend fun updateOptions(newOptions: ResourceLoaderOptions) {
        mutex.withLock {
            options = newOptions
        }
    }

    /** Returns the active loaded snapshot if already loaded, or performs an initial load for a run. */
    suspend fun snapshotForRun(): ResourceSnapshot = mutex.withLock {
        val current = snapshot
        if (current.isLoaded) {
            current
        } else {
            val next = performReload(options)
            snapshot = next
            next
        }
    }

    /** Reloads settings, trust status, and context files using [reloadOptions] and publishes a new snapshot. */
    suspend fun reload(reloadOptions: ResourceLoaderOptions? = null): ResourceSnapshot = mutex.withLock {
        val activeOptions = reloadOptions ?: options
        val next = performReload(activeOptions)
        options = activeOptions
        snapshot = next
        next
    }

    private suspend fun performReload(activeOptions: ResourceLoaderOptions): ResourceSnapshot {
        currentCoroutineContext().ensureActive()
        val diagnostics = mutableListOf<ResourceDiagnostic>()

        val userLayer = readAndParseLayer(
            readResult = fileSystem.readUserSettings(),
            scope = SettingSource.USER,
            fallbackPath = fileSystem.userSettingsPath,
            diagnostics = diagnostics,
        )

        // Pre-trust defaultProjectTrust can only originate from default, user, or explicit settings.
        val preTrustResult = SettingsMerger.merge(
            user = userLayer.first,
            userPath = userLayer.second,
            projectTrusted = false,
            explicit = activeOptions.explicitSettings,
        )

        currentCoroutineContext().ensureActive()
        val detectedResources = fileSystem.detectTrustRequiringResources()
        val trustOutcome = ProjectTrustResolver.resolve(
            cwd = fileSystem.cwd,
            trustOverride = activeOptions.trustOverride,
            defaultProjectTrust = preTrustResult.settings.defaultProjectTrust,
            detectedResources = detectedResources,
            trustStore = trustStore,
            prompter = activeOptions.prompter,
        )
        diagnostics += trustOutcome.diagnostics

        currentCoroutineContext().ensureActive()
        val trusted = trustOutcome.status.trusted
        val projectLayer = if (trusted) {
            readAndParseLayer(
                readResult = fileSystem.readProjectSettings(),
                scope = SettingSource.PROJECT,
                fallbackPath = fileSystem.projectSettingsPath,
                diagnostics = diagnostics,
            )
        } else {
            SettingsLayer() to fileSystem.projectSettingsPath
        }

        val merged = SettingsMerger.merge(
            user = userLayer.first,
            userPath = userLayer.second,
            project = projectLayer.first,
            projectPath = projectLayer.second,
            projectTrusted = trusted,
            explicit = activeOptions.explicitSettings,
        )
        diagnostics += merged.diagnostics

        currentCoroutineContext().ensureActive()
        val contextResult = if (merged.settings.noContextFiles) {
            ContextDiscoveryResult(emptyList())
        } else {
            fileSystem.discoverContextFiles()
        }
        diagnostics += contextResult.diagnostics

        return ResourceSnapshot(
            generation = snapshot.generation + 1L,
            workspaceRoot = fileSystem.workspaceRoot,
            cwd = fileSystem.cwd,
            agentDir = fileSystem.agentDir,
            settings = merged.settings,
            projectTrusted = trusted,
            trustStatus = trustOutcome.status,
            contextFiles = contextResult.files,
            diagnostics = diagnostics.toList(),
        )
    }

    private fun readAndParseLayer(
        readResult: FileReadResult,
        scope: SettingSource,
        fallbackPath: String?,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): Pair<SettingsLayer, String?> = when (readResult) {
        FileReadResult.NotFound -> SettingsLayer() to fallbackPath
        is FileReadResult.Failure -> {
            diagnostics += readResult.diagnostic
            SettingsLayer() to (readResult.diagnostic.path ?: fallbackPath)
        }
        is FileReadResult.Content -> {
            val parsed = SettingsParser.parseLayer(readResult.text, readResult.path, scope)
            diagnostics += parsed.diagnostics
            parsed.layer to readResult.path
        }
    }

    private fun emptySnapshot(): ResourceSnapshot = ResourceSnapshot(
        generation = 0L,
        workspaceRoot = fileSystem.workspaceRoot,
        cwd = fileSystem.cwd,
        agentDir = fileSystem.agentDir,
        settings = SettingsMerger.merge().settings,
        projectTrusted = false,
        trustStatus = ProjectTrustStatus(
            trusted = false,
            reason = ProjectTrustReason.NON_INTERACTIVE_UNDECIDED,
            requiresTrustDecision = false,
            detectedResources = emptyList(),
        ),
        contextFiles = emptyList(),
        diagnostics = emptyList(),
    )
}

/**
 * In-memory [ResourceFileSystem] for platform-independent tests and embedded SDK configurations.
 */
class InMemoryResourceFileSystem(
    rawWorkspaceRoot: String,
    rawCwd: String = rawWorkspaceRoot,
    rawAgentDir: String = "/user/.pi/agent",
    private val caseInsensitivePaths: Boolean = false,
) : ResourceFileSystem {
    override val workspaceRoot: String = normalizePortablePath(rawWorkspaceRoot)
    override val cwd: String = normalizePortablePath(rawCwd)
    override val agentDir: String = normalizePortablePath(rawAgentDir)

    init {
        require(isWithin(workspaceRoot, cwd)) {
            "cwd '$cwd' must reside inside workspaceRoot '$workspaceRoot'."
        }
    }

    override val userSettingsPath: String = joinPortable(agentDir, "settings.json")
    override val projectSettingsPath: String = joinPortable(cwd, ".pi/settings.json")

    var userSettingsResult: FileReadResult = FileReadResult.NotFound
    var projectSettingsResult: FileReadResult = FileReadResult.NotFound
    val trustMarkers: MutableSet<TrustRequiringResourceKind> = linkedSetOf()

    private val contextEntries = linkedMapOf<String, LinkedHashMap<String, ContextCandidateEntry>>()

    fun setUserSettingsJson(json: String) {
        userSettingsResult = FileReadResult.Content(userSettingsPath, json)
    }

    fun setProjectSettingsJson(json: String) {
        projectSettingsResult = FileReadResult.Content(projectSettingsPath, json)
        trustMarkers += TrustRequiringResourceKind.SETTINGS
    }

    fun clearProjectSettings() {
        projectSettingsResult = FileReadResult.NotFound
        trustMarkers -= TrustRequiringResourceKind.SETTINGS
    }

    fun putContextFile(directory: String, fileName: String, content: String) {
        val dir = normalizePortablePath(directory)
        val path = joinPortable(dir, fileName)
        contextEntries.getOrPut(dir) { linkedMapOf() }[fileName] =
            ContextCandidateEntry.RegularFile(path, fileName, content)
    }

    fun putContextDirectory(directory: String, fileName: String) {
        val dir = normalizePortablePath(directory)
        contextEntries.getOrPut(dir) { linkedMapOf() }[fileName] = ContextCandidateEntry.Directory
    }

    fun putOutOfBoundsContextFile(directory: String, fileName: String, message: String) {
        val dir = normalizePortablePath(directory)
        val path = joinPortable(dir, fileName)
        contextEntries.getOrPut(dir) { linkedMapOf() }[fileName] =
            ContextCandidateEntry.OutOfBounds(path, message)
    }

    override suspend fun readUserSettings(): FileReadResult = userSettingsResult

    override suspend fun readProjectSettings(): FileReadResult = projectSettingsResult

    override suspend fun detectTrustRequiringResources(): List<TrustRequiringResourceKind> =
        TrustRequiringResourceKind.entries.filter { it in trustMarkers }

    override suspend fun discoverContextFiles(): ContextDiscoveryResult {
        val directories = directoryChain(workspaceRoot, cwd)
        return discoverOrderedContextFiles(
            agentDir = agentDir,
            workspaceRoot = workspaceRoot,
            workspaceDirectories = directories,
            lookupCandidate = { dir, candidate, _ ->
                findCandidateEntry(dir, candidate)
            },
            canonicalKey = { path ->
                val normalized = normalizePortablePath(path)
                if (caseInsensitivePaths) normalized.lowercase() else normalized
            },
            relativePathFromWorkspace = { filePath, root ->
                relativePortable(root, filePath)
            },
        )
    }

    private fun findCandidateEntry(directory: String, candidate: String): ContextCandidateEntry? {
        val dirMap = if (!caseInsensitivePaths) {
            contextEntries[directory]
        } else {
            contextEntries.entries.firstOrNull { it.key.equals(directory, ignoreCase = true) }?.value
        } ?: return null

        dirMap[candidate]?.let { return it }
        if (!caseInsensitivePaths) return null
        return dirMap.entries.firstOrNull { it.key.equals(candidate, ignoreCase = true) }?.value
    }

    private fun isWithin(root: String, child: String): Boolean {
        val rootKey = if (caseInsensitivePaths) root.lowercase() else root
        val childKey = if (caseInsensitivePaths) child.lowercase() else child
        if (rootKey == childKey) return true
        val prefix = if (rootKey.endsWith("/")) rootKey else "$rootKey/"
        return childKey.startsWith(prefix)
    }

    private fun directoryChain(root: String, leaf: String): List<String> {
        val chain = mutableListOf<String>()
        var current: String? = leaf
        while (current != null) {
            chain += current
            if (isSamePath(current, root)) break
            current = parentPortablePath(current)
        }
        return chain.asReversed()
    }

    private fun isSamePath(left: String, right: String): Boolean =
        if (caseInsensitivePaths) left.equals(right, ignoreCase = true) else left == right

    private fun joinPortable(base: String, child: String): String =
        if (base.endsWith("/")) "$base$child" else "$base/$child"

    private fun relativePortable(root: String, target: String): String? {
        if (!isWithin(root, target)) return null
        val prefix = if (root.endsWith("/")) root else "$root/"
        return if (isSamePath(root, target)) "." else target.substring(prefix.length)
    }
}
