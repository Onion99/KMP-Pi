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

/** Platform-neutral storage boundary used by [ResourceLoader] to inspect settings, trust markers, and resources. */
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

    suspend fun discoverSkills(request: SkillDiscoveryRequest): LoadSkillsResult =
        LoadSkillsResult(emptyList())

    suspend fun discoverPromptTemplates(request: PromptDiscoveryRequest): LoadPromptTemplatesResult =
        LoadPromptTemplatesResult(emptyList())

    suspend fun loadSystemPrompts(request: SystemPromptRequest): SystemPromptLoadResult =
        SystemPromptLoadResult()

    suspend fun readSkillContent(skill: Skill): FileReadResult =
        FileReadResult.NotFound
}

data class ResourceLoaderOptions(
    val explicitSettings: SettingsLayer = SettingsLayer(),
    val trustOverride: Boolean? = null,
    val prompter: ProjectTrustPrompter? = null,
    val additionalSkillPaths: List<String> = emptyList(),
    val additionalPromptPaths: List<String> = emptyList(),
    val noSkills: Boolean = false,
    val noPromptTemplates: Boolean = false,
    val systemPrompt: PromptInput? = null,
    val appendSystemPrompt: List<PromptInput>? = null,
)

/** Result of expanding a user input against active `/skill:name` commands and prompt templates. */
data class UserInputExpansionResult(
    val text: String,
    val expanded: Boolean,
    val matchedSkill: Skill? = null,
    val matchedPrompt: PromptTemplate? = null,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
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
    val skills: List<Skill> = emptyList(),
    val prompts: List<PromptTemplate> = emptyList(),
    val systemPrompt: String? = null,
    val systemPromptSource: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val appendSystemPromptSources: List<String> = emptyList(),
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
) {
    val isLoaded: Boolean get() = generation > 0L

    fun renderContextInstructions(): String? = renderContextInstructions(contextFiles)

    fun formatSkillsForPrompt(readTool: SkillReadToolHint = SkillReadToolHint.READ): String =
        formatSkillsForPrompt(skills, readTool)

    fun formatSkillsForSystemPrompt(
        selectedTools: List<String>,
        hiddenTools: List<String> = emptyList(),
    ): String = formatSkillsForSystemPrompt(skills, selectedTools, hiddenTools)

    fun expandPromptTemplate(text: String): String =
        expandPromptTemplate(text, prompts)
}

/**
 * Coordinates settings merging, project trust resolution, context instruction discovery,
 * skill/prompt loading, and `SYSTEM.md`/`APPEND_SYSTEM.md` resolution into immutable
 * [ResourceSnapshot] instances.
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

    /** Reloads settings, trust status, and all configured resources using [reloadOptions]. */
    suspend fun reload(reloadOptions: ResourceLoaderOptions? = null): ResourceSnapshot = mutex.withLock {
        val activeOptions = reloadOptions ?: options
        val next = performReload(activeOptions)
        options = activeOptions
        snapshot = next
        next
    }

    /** Reads [skill]'s full file content on demand while preserving platform containment checks. */
    suspend fun readSkillContent(skill: Skill): SkillContentResult {
        currentCoroutineContext().ensureActive()
        return when (val read = fileSystem.readSkillContent(skill)) {
            FileReadResult.NotFound -> SkillContentResult.NotFound(
                skill = skill,
                message = "Skill file does not exist: ${skill.filePath}",
            )
            is FileReadResult.Failure -> SkillContentResult.Failure(skill, read.diagnostic)
            is FileReadResult.Content -> SkillContentResult.Loaded(
                skill = skill,
                rawContent = read.text,
                body = stripFrontmatter(read.text).trim(),
            )
        }
    }

    /** Expands `/skill:<name> [args]` against [activeSnapshot] by loading the matched skill file on demand. */
    suspend fun expandSkillCommand(
        text: String,
        activeSnapshot: ResourceSnapshot = currentSnapshot(),
    ): SkillExpansionResult {
        val parsed = parseSkillCommand(text) ?: return SkillExpansionResult(text = text, expanded = false)
        val skill = activeSnapshot.skills.firstOrNull { it.name == parsed.skillName }
            ?: return SkillExpansionResult(text = text, expanded = false)

        return when (val loaded = readSkillContent(skill)) {
            is SkillContentResult.Loaded -> SkillExpansionResult(
                text = formatExpandedSkill(skill, loaded.rawContent, parsed.args),
                expanded = true,
                matchedSkill = skill,
            )
            is SkillContentResult.NotFound -> SkillExpansionResult(
                text = text,
                expanded = false,
                matchedSkill = skill,
                diagnostics = listOf(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = loaded.message,
                        path = skill.filePath,
                    ),
                ),
            )
            is SkillContentResult.Failure -> SkillExpansionResult(
                text = text,
                expanded = false,
                matchedSkill = skill,
                diagnostics = listOf(loaded.diagnostic),
            )
        }
    }

    /** Expands `/skill:<name> [args]` and `/<template> [args]` before user input enters an agent turn. */
    suspend fun expandUserInput(
        text: String,
        activeSnapshot: ResourceSnapshot = currentSnapshot(),
        expandTemplates: Boolean = true,
    ): UserInputExpansionResult {
        if (!expandTemplates) {
            return UserInputExpansionResult(text = text, expanded = false)
        }
        val skillResult = expandSkillCommand(text, activeSnapshot)
        if (skillResult.expanded) {
            return UserInputExpansionResult(
                text = skillResult.text,
                expanded = true,
                matchedSkill = skillResult.matchedSkill,
                diagnostics = skillResult.diagnostics,
            )
        }
        if (skillResult.diagnostics.isNotEmpty()) {
            return UserInputExpansionResult(
                text = text,
                expanded = false,
                matchedSkill = skillResult.matchedSkill,
                diagnostics = skillResult.diagnostics,
            )
        }

        val matchedTemplate = matchAndExpandPromptTemplate(text, activeSnapshot.prompts)
        if (matchedTemplate != null) {
            return UserInputExpansionResult(
                text = matchedTemplate.second,
                expanded = true,
                matchedPrompt = matchedTemplate.first,
            )
        }

        return UserInputExpansionResult(text = text, expanded = false)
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

        currentCoroutineContext().ensureActive()
        val skillsResult = fileSystem.discoverSkills(
            SkillDiscoveryRequest(
                projectTrusted = trusted,
                noSkills = activeOptions.noSkills,
                explicitSkills = activeOptions.explicitSettings.skills.orEmpty(),
                projectSkills = if (trusted) projectLayer.first.skills.orEmpty() else emptyList(),
                userSkills = userLayer.first.skills.orEmpty(),
                additionalSkillPaths = activeOptions.additionalSkillPaths,
            ),
        )
        diagnostics += skillsResult.diagnostics

        currentCoroutineContext().ensureActive()
        val promptsResult = fileSystem.discoverPromptTemplates(
            PromptDiscoveryRequest(
                projectTrusted = trusted,
                noPromptTemplates = activeOptions.noPromptTemplates,
                explicitPrompts = activeOptions.explicitSettings.prompts.orEmpty(),
                projectPrompts = if (trusted) projectLayer.first.prompts.orEmpty() else emptyList(),
                userPrompts = userLayer.first.prompts.orEmpty(),
                additionalPromptPaths = activeOptions.additionalPromptPaths,
            ),
        )
        diagnostics += promptsResult.diagnostics

        currentCoroutineContext().ensureActive()
        val systemPromptsResult = fileSystem.loadSystemPrompts(
            SystemPromptRequest(
                projectTrusted = trusted,
                systemPrompt = activeOptions.systemPrompt,
                appendSystemPrompt = activeOptions.appendSystemPrompt,
            ),
        )
        diagnostics += systemPromptsResult.diagnostics

        return ResourceSnapshot(
            generation = snapshot.generation + 1L,
            workspaceRoot = fileSystem.workspaceRoot,
            cwd = fileSystem.cwd,
            agentDir = fileSystem.agentDir,
            settings = merged.settings,
            projectTrusted = trusted,
            trustStatus = trustOutcome.status,
            contextFiles = contextResult.files,
            skills = skillsResult.skills,
            prompts = promptsResult.prompts,
            systemPrompt = systemPromptsResult.systemPrompt,
            systemPromptSource = systemPromptsResult.systemPromptSource,
            appendSystemPrompt = systemPromptsResult.appendSystemPrompt,
            appendSystemPromptSources = systemPromptsResult.appendSystemPromptSources,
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
    rawUserHome: String = deriveUserHome(rawAgentDir),
) : ResourceFileSystem {
    override val workspaceRoot: String = normalizePortablePath(rawWorkspaceRoot)
    override val cwd: String = normalizePortablePath(rawCwd)
    override val agentDir: String = normalizePortablePath(rawAgentDir)
    val userHome: String = normalizePortablePath(rawUserHome)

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
    var gitRepoRoot: String? = null

    private sealed interface MemoryNode {
        data class File(val content: String) : MemoryNode
        data object Directory : MemoryNode
        data class Symlink(val target: String) : MemoryNode
        data class OutOfBounds(val message: String) : MemoryNode
        data class Unreadable(val message: String) : MemoryNode
    }

    private val contextEntries = linkedMapOf<String, LinkedHashMap<String, ContextCandidateEntry>>()
    private val nodes = linkedMapOf<String, MemoryNode>()
    private val treeBackend = InMemoryTreeBackend()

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

    fun putFile(rawPath: String, content: String) {
        val path = normalizePortablePath(rawPath)
        ensureParentDirs(path)
        setNode(path, MemoryNode.File(content))
    }

    fun putDirectory(rawPath: String) {
        val path = normalizePortablePath(rawPath)
        ensureParentDirs(path)
        setNode(path, MemoryNode.Directory)
    }

    fun putSymlink(rawLinkPath: String, rawTargetPath: String) {
        val linkPath = normalizePortablePath(rawLinkPath)
        val targetPath = normalizePortablePath(rawTargetPath)
        ensureParentDirs(linkPath)
        setNode(linkPath, MemoryNode.Symlink(targetPath))
    }

    fun putOutOfBoundsFile(rawPath: String, message: String) {
        val path = normalizePortablePath(rawPath)
        ensureParentDirs(path)
        setNode(path, MemoryNode.OutOfBounds(message))
    }

    fun putUnreadableFile(rawPath: String, message: String) {
        val path = normalizePortablePath(rawPath)
        ensureParentDirs(path)
        setNode(path, MemoryNode.Unreadable(message))
    }

    fun removePath(rawPath: String) {
        val path = normalizePortablePath(rawPath)
        val key = keyOf(path)
        val keysToRemove = nodes.keys.filter { existing ->
            val existingKey = keyOf(existing)
            existingKey == key || existingKey.startsWith("$key/")
        }
        for (k in keysToRemove) {
            nodes.remove(k)
        }
    }

    override suspend fun readUserSettings(): FileReadResult = userSettingsResult

    override suspend fun readProjectSettings(): FileReadResult = projectSettingsResult

    override suspend fun detectTrustRequiringResources(): List<TrustRequiringResourceKind> {
        val detected = linkedSetOf<TrustRequiringResourceKind>()
        detected += trustMarkers

        val piEntries = listOf(
            "settings.json" to TrustRequiringResourceKind.SETTINGS,
            "mcp.json" to TrustRequiringResourceKind.MCP,
            "extensions" to TrustRequiringResourceKind.EXTENSIONS,
            "skills" to TrustRequiringResourceKind.SKILLS,
            "prompts" to TrustRequiringResourceKind.PROMPTS,
            "themes" to TrustRequiringResourceKind.THEMES,
            "SYSTEM.md" to TrustRequiringResourceKind.SYSTEM_PROMPT,
            "APPEND_SYSTEM.md" to TrustRequiringResourceKind.APPEND_SYSTEM_PROMPT,
        )
        val projectPiDir = joinPortable(cwd, ".pi")
        for ((entryName, kind) in piEntries) {
            if (findRawNode(joinPortable(projectPiDir, entryName)) != null) {
                detected += kind
            }
        }

        val userAgentsDir = joinPortable(userHome, ".agents/skills")
        var current: String? = cwd
        while (current != null) {
            val agentsSkillsDir = joinPortable(current, ".agents/skills")
            if (!isSamePath(agentsSkillsDir, userAgentsDir) && findRawNode(agentsSkillsDir) != null) {
                detected += TrustRequiringResourceKind.PROJECT_AGENTS_SKILLS
                break
            }
            if (isSamePath(current, workspaceRoot)) break
            current = parentPortablePath(current)
        }

        return TrustRequiringResourceKind.entries.filter { it in detected }
    }

    override suspend fun discoverContextFiles(): ContextDiscoveryResult {
        val directories = directoryChain(workspaceRoot, cwd)
        return discoverOrderedContextFiles(
            agentDir = agentDir,
            workspaceRoot = workspaceRoot,
            workspaceDirectories = directories,
            lookupCandidate = { dir, candidate, _ ->
                findCandidateEntry(dir, candidate)
            },
            canonicalKey = { path -> keyOf(normalizePortablePath(path)) },
            relativePathFromWorkspace = { filePath, root ->
                relativePortable(root, filePath)
            },
        )
    }

    override suspend fun discoverSkills(request: SkillDiscoveryRequest): LoadSkillsResult =
        ResourceDiscoveryEngine.discoverSkills(treeBackend, request)

    override suspend fun discoverPromptTemplates(request: PromptDiscoveryRequest): LoadPromptTemplatesResult =
        ResourceDiscoveryEngine.discoverPromptTemplates(treeBackend, request)

    override suspend fun loadSystemPrompts(request: SystemPromptRequest): SystemPromptLoadResult =
        ResourceDiscoveryEngine.loadSystemPrompts(treeBackend, request)

    override suspend fun readSkillContent(skill: Skill): FileReadResult {
        val allowedRoot = if (skill.sourceInfo.scope == ResourceScope.PROJECT) workspaceRoot else null
        return treeBackend.readFile(skill.filePath, allowedRoot)
    }

    private fun ensureParentDirs(path: String) {
        var current = parentPortablePath(path)
        while (current != null) {
            if (findRawNode(current) == null) {
                setNode(current, MemoryNode.Directory)
            }
            current = parentPortablePath(current)
        }
    }

    private fun setNode(normalizedPath: String, node: MemoryNode) {
        val existingKey = findExistingMapKey(normalizedPath)
        if (existingKey != null && existingKey != normalizedPath) {
            nodes.remove(existingKey)
        }
        nodes[normalizedPath] = node
    }

    private fun findRawNode(normalizedPath: String): Pair<String, MemoryNode>? {
        val key = findExistingMapKey(normalizedPath) ?: return null
        return key to nodes.getValue(key)
    }

    private fun findExistingMapKey(normalizedPath: String): String? {
        if (!caseInsensitivePaths) {
            return if (normalizedPath in nodes) normalizedPath else null
        }
        return nodes.keys.firstOrNull { it.equals(normalizedPath, ignoreCase = true) }
    }

    private fun resolveRealTarget(rawPath: String): ResolvedMemoryTarget {
        var current = normalizePortablePath(rawPath)
        val visited = mutableSetOf<String>()
        while (true) {
            val prefixes = pathPrefixes(current)
            var redirected = false
            for (index in prefixes.indices) {
                val prefix = prefixes[index]
                val found = findRawNode(prefix) ?: return ResolvedMemoryTarget.Missing
                when (val node = found.second) {
                    is MemoryNode.OutOfBounds -> return ResolvedMemoryTarget.OutOfBounds(found.first, node.message)
                    is MemoryNode.Unreadable -> return ResolvedMemoryTarget.Unreadable(found.first, node.message)
                    is MemoryNode.Symlink -> {
                        val remainder = if (index == prefixes.lastIndex) {
                            ""
                        } else {
                            current.removePrefix(if (prefix == "/") "/" else "$prefix/")
                        }
                        val cycleKey = "${keyOf(found.first)}|$remainder"
                        if (!visited.add(cycleKey)) {
                            return ResolvedMemoryTarget.Unreadable(found.first, "Cyclic symlink at '${found.first}'.")
                        }
                        current = if (remainder.isEmpty()) node.target else joinPortable(node.target, remainder)
                        redirected = true
                        break
                    }
                    is MemoryNode.File -> {
                        if (index < prefixes.lastIndex) {
                            return ResolvedMemoryTarget.Missing
                        }
                        return ResolvedMemoryTarget.File(found.first, node.content)
                    }
                    MemoryNode.Directory -> {
                        if (index == prefixes.lastIndex) {
                            return ResolvedMemoryTarget.Directory(found.first)
                        }
                    }
                }
            }
            if (!redirected) return ResolvedMemoryTarget.Missing
        }
    }

    private fun pathPrefixes(normalizedPath: String): List<String> {
        val chain = mutableListOf<String>()
        var current: String? = normalizedPath
        while (current != null) {
            chain += current
            current = parentPortablePath(current)
        }
        return chain.asReversed()
    }

    private sealed interface ResolvedMemoryTarget {
        data object Missing : ResolvedMemoryTarget
        data class File(val realPath: String, val content: String) : ResolvedMemoryTarget
        data class Directory(val realPath: String) : ResolvedMemoryTarget
        data class OutOfBounds(val path: String, val message: String) : ResolvedMemoryTarget
        data class Unreadable(val path: String, val message: String) : ResolvedMemoryTarget
    }

    private inner class InMemoryTreeBackend : ResourceTreeBackend {
        override val workspaceRoot: String get() = this@InMemoryResourceFileSystem.workspaceRoot
        override val cwd: String get() = this@InMemoryResourceFileSystem.cwd
        override val agentDir: String get() = this@InMemoryResourceFileSystem.agentDir
        override val userHome: String get() = this@InMemoryResourceFileSystem.userHome
        override val userAgentsSkillsDir: String = joinPortable(userHome, ".agents/skills")
        override val caseInsensitivePaths: Boolean get() = this@InMemoryResourceFileSystem.caseInsensitivePaths

        override fun resolvePath(baseDir: String, rawPath: String): String {
            val trimmed = rawPath.trim()
            return when {
                trimmed == "~" -> userHome
                trimmed.startsWith("~/") || trimmed.startsWith("~\\") ->
                    normalizePortablePath(joinPortable(userHome, trimmed.substring(2)))
                isAbsolutePortable(trimmed) -> normalizePortablePath(trimmed)
                else -> normalizePortablePath(joinPortable(baseDir, trimmed))
            }
        }

        override fun joinPath(baseDir: String, child: String): String = joinPortable(baseDir, child)

        override fun parentPath(path: String): String? = parentPortablePath(path)

        override fun relativePath(root: String, target: String): String =
            relativePortable(root, target) ?: fileNameFromPortable(target)

        override fun ancestorAgentsSkillDirs(): List<String> {
            val result = mutableListOf<String>()
            val stopAt = gitRepoRoot?.let { candidate ->
                val normalized = normalizePortablePath(candidate)
                if (isWithin(workspaceRoot, normalized)) normalized else workspaceRoot
            } ?: workspaceRoot

            var current: String? = cwd
            while (current != null) {
                val skillsDir = joinPortable(current, ".agents/skills")
                if (!isSamePath(skillsDir, userAgentsSkillsDir)) {
                    result += skillsDir
                }
                if (isSamePath(current, stopAt) || isSamePath(current, workspaceRoot)) break
                current = parentPortablePath(current)
            }
            return result
        }

        override suspend fun canonicalKey(path: String): String {
            val normalized = normalizePortablePath(path)
            return when (val resolved = resolveRealTarget(normalized)) {
                is ResolvedMemoryTarget.File -> keyOf(resolved.realPath)
                is ResolvedMemoryTarget.Directory -> keyOf(resolved.realPath)
                else -> keyOf(normalized)
            }
        }

        override suspend fun inspectPath(
            path: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): ResourcePathKind {
            val normalized = normalizePortablePath(path)
            if (allowedRoot != null && !isWithin(allowedRoot, normalized)) {
                return ResourcePathKind.OutOfBounds(
                    path = normalized,
                    message = "Resource path escapes allowed root '$allowedRoot': $normalized",
                )
            }
            return when (val resolved = resolveRealTarget(normalized)) {
                ResolvedMemoryTarget.Missing -> ResourcePathKind.Missing
                is ResolvedMemoryTarget.OutOfBounds -> ResourcePathKind.OutOfBounds(normalized, resolved.message)
                is ResolvedMemoryTarget.Unreadable -> ResourcePathKind.Unreadable(normalized, resolved.message)
                is ResolvedMemoryTarget.File -> {
                    if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                        ResourcePathKind.OutOfBounds(normalized, "Resource path escapes allowed root '$allowedRoot': $normalized -> ${resolved.realPath}")
                    } else {
                        ResourcePathKind.File(normalized, keyOf(resolved.realPath))
                    }
                }
                is ResolvedMemoryTarget.Directory -> {
                    if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                        ResourcePathKind.OutOfBounds(normalized, "Resource path escapes allowed root '$allowedRoot': $normalized -> ${resolved.realPath}")
                    } else {
                        ResourcePathKind.Directory(normalized, keyOf(resolved.realPath))
                    }
                }
            }
        }

        override suspend fun listDirectory(
            dir: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): ResourceDirListing {
            val normalizedDir = normalizePortablePath(dir)
            if (allowedRoot != null && !isWithin(allowedRoot, normalizedDir)) {
                return ResourceDirListing.OutOfBounds(
                    path = normalizedDir,
                    message = "Resource path escapes allowed root '$allowedRoot': $normalizedDir",
                )
            }
            val realDir = when (val resolved = resolveRealTarget(normalizedDir)) {
                ResolvedMemoryTarget.Missing -> return ResourceDirListing.Missing
                is ResolvedMemoryTarget.File -> return ResourceDirListing.Missing
                is ResolvedMemoryTarget.OutOfBounds -> return ResourceDirListing.OutOfBounds(normalizedDir, resolved.message)
                is ResolvedMemoryTarget.Unreadable -> return ResourceDirListing.Unreadable(normalizedDir, resolved.message)
                is ResolvedMemoryTarget.Directory -> {
                    if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                        return ResourceDirListing.OutOfBounds(
                            path = normalizedDir,
                            message = "Resource path escapes allowed root '$allowedRoot': $normalizedDir -> ${resolved.realPath}",
                        )
                    }
                    resolved.realPath
                }
            }

            val diagnostics = mutableListOf<ResourceDiagnostic>()
            val children = mutableListOf<ResourceDirEntry>()
            val seenChildKeys = mutableSetOf<String>()

            for ((nodePath, _) in nodes) {
                val rel = relativePortable(realDir, nodePath) ?: continue
                if (rel == "." || '/' in rel) continue
                val childDisplayPath = joinPortable(normalizedDir, rel)
                if (!seenChildKeys.add(keyOf(childDisplayPath))) continue

                when (val resolved = resolveRealTarget(nodePath)) {
                    ResolvedMemoryTarget.Missing -> Unit
                    is ResolvedMemoryTarget.OutOfBounds -> {
                        diagnostics += ResourceDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            message = resolved.message,
                            path = childDisplayPath,
                            source = settingSource,
                        )
                    }
                    is ResolvedMemoryTarget.Unreadable -> {
                        diagnostics += ResourceDiagnostic(
                            severity = DiagnosticSeverity.WARNING,
                            message = resolved.message,
                            path = childDisplayPath,
                            source = settingSource,
                        )
                    }
                    is ResolvedMemoryTarget.File -> {
                        if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                            diagnostics += ResourceDiagnostic(
                                severity = DiagnosticSeverity.ERROR,
                                message = "Resource path escapes allowed root '$allowedRoot': $childDisplayPath -> ${resolved.realPath}",
                                path = childDisplayPath,
                                source = settingSource,
                            )
                        } else {
                            children += ResourceDirEntry(name = rel, path = childDisplayPath, isDirectory = false)
                        }
                    }
                    is ResolvedMemoryTarget.Directory -> {
                        if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                            diagnostics += ResourceDiagnostic(
                                severity = DiagnosticSeverity.ERROR,
                                message = "Resource path escapes allowed root '$allowedRoot': $childDisplayPath -> ${resolved.realPath}",
                                path = childDisplayPath,
                                source = settingSource,
                            )
                        } else {
                            children += ResourceDirEntry(name = rel, path = childDisplayPath, isDirectory = true)
                        }
                    }
                }
            }

            children.sortWith(compareBy<ResourceDirEntry> { it.name.lowercase() }.thenBy { it.name })
            return ResourceDirListing.Listed(entries = children, diagnostics = diagnostics)
        }

        override suspend fun readFile(
            path: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): FileReadResult {
            val normalized = normalizePortablePath(path)
            if (allowedRoot != null && !isWithin(allowedRoot, normalized)) {
                return FileReadResult.Failure(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = "Resource path escapes allowed root '$allowedRoot': $normalized",
                        path = normalized,
                        source = settingSource,
                    ),
                )
            }
            return when (val resolved = resolveRealTarget(normalized)) {
                ResolvedMemoryTarget.Missing -> FileReadResult.NotFound
                is ResolvedMemoryTarget.Directory -> FileReadResult.Failure(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = "Expected regular file but found directory at '$normalized'.",
                        path = normalized,
                        source = settingSource,
                    ),
                )
                is ResolvedMemoryTarget.OutOfBounds -> FileReadResult.Failure(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = resolved.message,
                        path = normalized,
                        source = settingSource,
                    ),
                )
                is ResolvedMemoryTarget.Unreadable -> FileReadResult.Failure(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = resolved.message,
                        path = normalized,
                        source = settingSource,
                    ),
                )
                is ResolvedMemoryTarget.File -> {
                    if (allowedRoot != null && !isWithin(allowedRoot, resolved.realPath)) {
                        FileReadResult.Failure(
                            ResourceDiagnostic(
                                severity = DiagnosticSeverity.ERROR,
                                message = "Resource path escapes allowed root '$allowedRoot': $normalized -> ${resolved.realPath}",
                                path = normalized,
                                source = settingSource,
                            ),
                        )
                    } else {
                        FileReadResult.Content(normalized, stripUtf8Bom(resolved.content))
                    }
                }
            }
        }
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

    private fun keyOf(path: String): String =
        if (caseInsensitivePaths) path.lowercase() else path

    private fun isWithin(root: String, child: String): Boolean {
        val rootKey = keyOf(root)
        val childKey = keyOf(child)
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

    private fun isAbsolutePortable(rawPath: String): Boolean {
        val unified = rawPath.replace('\\', '/')
        if (unified.startsWith("/")) return true
        return unified.length >= 2 && unified[0].isLetter() && unified[1] == ':'
    }

    private companion object {
        fun deriveUserHome(rawAgentDir: String): String {
            val normalized = normalizePortablePath(rawAgentDir)
            if (normalized.endsWith("/.pi/agent")) {
                return normalized.removeSuffix("/.pi/agent").ifEmpty { "/" }
            }
            return "/user"
        }
    }
}
