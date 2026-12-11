package pi.resources

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Explicit prompt input supplied via CLI flags or SDK options. */
sealed interface PromptInput {
    data class Text(val text: String) : PromptInput
    data class File(val path: String) : PromptInput
    data class PathOrText(val value: String) : PromptInput
}

data class SkillDiscoveryRequest(
    val projectTrusted: Boolean,
    val noSkills: Boolean,
    val explicitSkills: List<String>,
    val projectSkills: List<String>,
    val userSkills: List<String>,
    val additionalSkillPaths: List<String>,
)

data class PromptDiscoveryRequest(
    val projectTrusted: Boolean,
    val noPromptTemplates: Boolean,
    val explicitPrompts: List<String>,
    val projectPrompts: List<String>,
    val userPrompts: List<String>,
    val additionalPromptPaths: List<String>,
)

data class SystemPromptRequest(
    val projectTrusted: Boolean,
    val systemPrompt: PromptInput? = null,
    val appendSystemPrompt: List<PromptInput>? = null,
)

data class SystemPromptLoadResult(
    val systemPrompt: String? = null,
    val systemPromptSource: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val appendSystemPromptSources: List<String> = emptyList(),
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

internal sealed interface ResourcePathKind {
    data object Missing : ResourcePathKind
    data class File(val displayPath: String, val realKey: String) : ResourcePathKind
    data class Directory(val displayPath: String, val realKey: String) : ResourcePathKind
    data class OutOfBounds(val path: String, val message: String) : ResourcePathKind
    data class Unreadable(val path: String, val message: String) : ResourcePathKind
}

internal data class ResourceDirEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
)

internal sealed interface ResourceDirListing {
    data object Missing : ResourceDirListing
    data class Listed(
        val entries: List<ResourceDirEntry>,
        val diagnostics: List<ResourceDiagnostic> = emptyList(),
    ) : ResourceDirListing

    data class OutOfBounds(val path: String, val message: String) : ResourceDirListing
    data class Unreadable(val path: String, val message: String) : ResourceDirListing
}

internal interface ResourceTreeBackend {
    val workspaceRoot: String
    val cwd: String
    val agentDir: String
    val userHome: String
    val userAgentsSkillsDir: String
    val caseInsensitivePaths: Boolean

    fun resolvePath(baseDir: String, rawPath: String): String

    fun joinPath(baseDir: String, child: String): String

    fun parentPath(path: String): String?

    fun relativePath(root: String, target: String): String

    fun ancestorAgentsSkillDirs(): List<String>

    suspend fun canonicalKey(path: String): String

    suspend fun inspectPath(path: String, allowedRoot: String?, settingSource: SettingSource? = null): ResourcePathKind

    suspend fun listDirectory(dir: String, allowedRoot: String?, settingSource: SettingSource? = null): ResourceDirListing

    suspend fun readFile(path: String, allowedRoot: String?, settingSource: SettingSource? = null): FileReadResult
}

internal object ResourceDiscoveryEngine {
    suspend fun discoverSkills(
        backend: ResourceTreeBackend,
        request: SkillDiscoveryRequest,
    ): LoadSkillsResult {
        val allDiagnostics = mutableListOf<ResourceDiagnostic>()
        val collisionDiagnostics = mutableListOf<ResourceDiagnostic>()
        val skillsByName = linkedMapOf<String, Skill>()
        val seenFileKeys = mutableSetOf<String>()

        suspend fun registerSkill(skill: Skill) {
            val fileKey = backend.canonicalKey(skill.filePath)
            if (!seenFileKeys.add(fileKey)) {
                return
            }
            val existing = skillsByName[skill.name]
            if (existing != null) {
                collisionDiagnostics += ResourceDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    message = "Skill name \"${skill.name}\" collision: already loaded from ${existing.filePath}.",
                    path = skill.filePath,
                    kind = DiagnosticKind.COLLISION,
                    collision = ResourceCollision(
                        resourceType = CollidingResourceType.SKILL,
                        name = skill.name,
                        winnerPath = existing.filePath,
                        loserPath = skill.filePath,
                    ),
                )
            } else {
                skillsByName[skill.name] = skill
            }
        }

        // Priority order (first wins on name collision):
        // 1. Explicit CLI/SDK paths and explicit settings
        // 2. Trusted project local settings -> project auto (.pi/skills, ancestor .agents/skills)
        // 3. User local settings -> user auto (<agentDir>/skills, ~/.agents/skills)
        for (rawPath in request.additionalSkillPaths) {
            currentCoroutineContext().ensureActive()
            val resolved = backend.resolvePath(backend.cwd, rawPath.trim())
            val sourceInfo = ResourceSourceInfo(
                path = resolved,
                source = "cli",
                scope = ResourceScope.TEMPORARY,
                origin = ResourceOrigin.TOP_LEVEL,
            )
            when (val inspected = backend.inspectPath(resolved, allowedRoot = null, SettingSource.EXPLICIT)) {
                ResourcePathKind.Missing -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = "Skill path does not exist: $resolved",
                        path = resolved,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.OutOfBounds -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.Unreadable -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.File -> {
                    if (fileNameFromPortable(resolved).endsWith(".md")) {
                        loadSingleSkillFile(
                            backend = backend,
                            filePath = resolved,
                            allowedRoot = null,
                            sourceInfo = sourceInfo,
                            settingSource = SettingSource.EXPLICIT,
                            diagnostics = allDiagnostics,
                        )?.let { registerSkill(it) }
                    } else {
                        allDiagnostics += ResourceDiagnostic(
                            severity = DiagnosticSeverity.WARNING,
                            message = "Skill path is not a markdown file: $resolved",
                            path = resolved,
                            source = SettingSource.EXPLICIT,
                        )
                    }
                }
                is ResourcePathKind.Directory -> {
                    val scanned = scanSkillsDirectory(
                        backend = backend,
                        rootDir = resolved,
                        mode = SkillDiscoveryMode.PI,
                        allowedRoot = null,
                        sourceTemplate = sourceInfo,
                        settingSource = SettingSource.EXPLICIT,
                    )
                    allDiagnostics += scanned.diagnostics
                    for (skill in scanned.skills) registerSkill(skill)
                }
            }
        }

        if (!request.noSkills) {
            if (request.explicitSkills.isNotEmpty()) {
                val (explicitSkills, explicitDiags) = loadConfiguredSkillEntries(
                    backend = backend,
                    entries = request.explicitSkills,
                    baseDir = backend.cwd,
                    allowedRoot = null,
                    scope = ResourceScope.TEMPORARY,
                    settingSource = SettingSource.EXPLICIT,
                )
                allDiagnostics += explicitDiags
                for (skill in explicitSkills) registerSkill(skill)
            }

            if (request.projectTrusted) {
                val projectPiDir = backend.joinPath(backend.cwd, ".pi")
                if (request.projectSkills.isNotEmpty()) {
                    val (projLocal, projLocalDiags) = loadConfiguredSkillEntries(
                        backend = backend,
                        entries = request.projectSkills,
                        baseDir = projectPiDir,
                        allowedRoot = backend.workspaceRoot,
                        scope = ResourceScope.PROJECT,
                        settingSource = SettingSource.PROJECT,
                    )
                    allDiagnostics += projLocalDiags
                    for (skill in projLocal) registerSkill(skill)
                }

                val projectAutoSkillsDir = backend.joinPath(projectPiDir, "skills")
                val projectAutoMeta = ResourceSourceInfo(
                    path = projectAutoSkillsDir,
                    source = "auto",
                    scope = ResourceScope.PROJECT,
                    origin = ResourceOrigin.TOP_LEVEL,
                    baseDir = projectPiDir,
                )
                val projAuto = scanSkillsDirectory(
                    backend = backend,
                    rootDir = projectAutoSkillsDir,
                    mode = SkillDiscoveryMode.PI,
                    allowedRoot = backend.workspaceRoot,
                    sourceTemplate = projectAutoMeta,
                    settingSource = SettingSource.PROJECT,
                )
                allDiagnostics += projAuto.diagnostics
                for (skill in filterAutoResources(backend, projAuto.skills.map { it to it.filePath }, request.projectSkills, projectPiDir)) {
                    registerSkill(skill)
                }

                for (agentsSkillsDir in backend.ancestorAgentsSkillDirs()) {
                    currentCoroutineContext().ensureActive()
                    val agentsBaseDir = backend.parentPath(agentsSkillsDir) ?: agentsSkillsDir
                    val agentsMeta = ResourceSourceInfo(
                        path = agentsSkillsDir,
                        source = "auto",
                        scope = ResourceScope.PROJECT,
                        origin = ResourceOrigin.TOP_LEVEL,
                        baseDir = agentsBaseDir,
                    )
                    val agentsResult = scanSkillsDirectory(
                        backend = backend,
                        rootDir = agentsSkillsDir,
                        mode = SkillDiscoveryMode.AGENTS,
                        allowedRoot = backend.workspaceRoot,
                        sourceTemplate = agentsMeta,
                        settingSource = SettingSource.PROJECT,
                    )
                    allDiagnostics += agentsResult.diagnostics
                    for (skill in filterAutoResources(backend, agentsResult.skills.map { it to it.filePath }, request.projectSkills, agentsBaseDir)) {
                        registerSkill(skill)
                    }
                }
            }

            if (request.userSkills.isNotEmpty()) {
                val (userLocal, userLocalDiags) = loadConfiguredSkillEntries(
                    backend = backend,
                    entries = request.userSkills,
                    baseDir = backend.agentDir,
                    allowedRoot = null,
                    scope = ResourceScope.USER,
                    settingSource = SettingSource.USER,
                )
                allDiagnostics += userLocalDiags
                for (skill in userLocal) registerSkill(skill)
            }

            val userAutoSkillsDir = backend.joinPath(backend.agentDir, "skills")
            val userAutoMeta = ResourceSourceInfo(
                path = userAutoSkillsDir,
                source = "auto",
                scope = ResourceScope.USER,
                origin = ResourceOrigin.TOP_LEVEL,
                baseDir = backend.agentDir,
            )
            val userAuto = scanSkillsDirectory(
                backend = backend,
                rootDir = userAutoSkillsDir,
                mode = SkillDiscoveryMode.PI,
                allowedRoot = null,
                sourceTemplate = userAutoMeta,
                settingSource = SettingSource.USER,
            )
            allDiagnostics += userAuto.diagnostics
            for (skill in filterAutoResources(backend, userAuto.skills.map { it to it.filePath }, request.userSkills, backend.agentDir)) {
                registerSkill(skill)
            }

            val userAgentsDir = backend.userAgentsSkillsDir
            val userAgentsBase = backend.parentPath(userAgentsDir) ?: userAgentsDir
            val userAgentsMeta = ResourceSourceInfo(
                path = userAgentsDir,
                source = "auto",
                scope = ResourceScope.USER,
                origin = ResourceOrigin.TOP_LEVEL,
                baseDir = userAgentsBase,
            )
            val userAgents = scanSkillsDirectory(
                backend = backend,
                rootDir = userAgentsDir,
                mode = SkillDiscoveryMode.AGENTS,
                allowedRoot = null,
                sourceTemplate = userAgentsMeta,
                settingSource = SettingSource.USER,
            )
            allDiagnostics += userAgents.diagnostics
            for (skill in filterAutoResources(backend, userAgents.skills.map { it to it.filePath }, request.userSkills, userAgentsBase)) {
                registerSkill(skill)
            }
        }

        return LoadSkillsResult(
            skills = skillsByName.values.toList(),
            diagnostics = allDiagnostics + collisionDiagnostics,
        )
    }

    suspend fun discoverPromptTemplates(
        backend: ResourceTreeBackend,
        request: PromptDiscoveryRequest,
    ): LoadPromptTemplatesResult {
        val allDiagnostics = mutableListOf<ResourceDiagnostic>()
        val collisionDiagnostics = mutableListOf<ResourceDiagnostic>()
        val promptsByName = linkedMapOf<String, PromptTemplate>()
        val seenFileKeys = mutableSetOf<String>()

        suspend fun registerPrompt(prompt: PromptTemplate) {
            val fileKey = backend.canonicalKey(prompt.filePath)
            if (!seenFileKeys.add(fileKey)) {
                return
            }
            val existing = promptsByName[prompt.name]
            if (existing != null) {
                collisionDiagnostics += ResourceDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    message = "Prompt name \"/${prompt.name}\" collision: already loaded from ${existing.filePath}.",
                    path = prompt.filePath,
                    kind = DiagnosticKind.COLLISION,
                    collision = ResourceCollision(
                        resourceType = CollidingResourceType.PROMPT,
                        name = prompt.name,
                        winnerPath = existing.filePath,
                        loserPath = prompt.filePath,
                    ),
                )
            } else {
                promptsByName[prompt.name] = prompt
            }
        }

        for (rawPath in request.additionalPromptPaths) {
            currentCoroutineContext().ensureActive()
            val resolved = backend.resolvePath(backend.cwd, rawPath.trim())
            val sourceInfo = ResourceSourceInfo(
                path = resolved,
                source = "cli",
                scope = ResourceScope.TEMPORARY,
                origin = ResourceOrigin.TOP_LEVEL,
            )
            when (val inspected = backend.inspectPath(resolved, allowedRoot = null, SettingSource.EXPLICIT)) {
                ResourcePathKind.Missing -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = "Prompt template path does not exist: $resolved",
                        path = resolved,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.OutOfBounds -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.Unreadable -> {
                    allDiagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                }
                is ResourcePathKind.File -> {
                    if (fileNameFromPortable(resolved).endsWith(".md")) {
                        val fileSource = sourceInfo.copy(baseDir = backend.parentPath(resolved))
                        loadSinglePromptFile(
                            backend = backend,
                            filePath = resolved,
                            allowedRoot = null,
                            sourceInfo = fileSource,
                            settingSource = SettingSource.EXPLICIT,
                            diagnostics = allDiagnostics,
                        )?.let { registerPrompt(it) }
                    } else {
                        allDiagnostics += ResourceDiagnostic(
                            severity = DiagnosticSeverity.WARNING,
                            message = "Prompt template path is not a markdown file: $resolved",
                            path = resolved,
                            source = SettingSource.EXPLICIT,
                        )
                    }
                }
                is ResourcePathKind.Directory -> {
                    val scanned = scanPromptsDirectory(
                        backend = backend,
                        rootDir = resolved,
                        recursive = false,
                        respectIgnoreFiles = false,
                        allowedRoot = null,
                        sourceTemplate = sourceInfo.copy(baseDir = resolved),
                        settingSource = SettingSource.EXPLICIT,
                    )
                    allDiagnostics += scanned.diagnostics
                    for (prompt in scanned.prompts) registerPrompt(prompt)
                }
            }
        }

        if (!request.noPromptTemplates) {
            if (request.explicitPrompts.isNotEmpty()) {
                val (explicitLoaded, explicitDiags) = loadConfiguredPromptEntries(
                    backend = backend,
                    entries = request.explicitPrompts,
                    baseDir = backend.cwd,
                    allowedRoot = null,
                    scope = ResourceScope.TEMPORARY,
                    settingSource = SettingSource.EXPLICIT,
                )
                allDiagnostics += explicitDiags
                for (prompt in explicitLoaded) registerPrompt(prompt)
            }

            if (request.projectTrusted) {
                val projectPiDir = backend.joinPath(backend.cwd, ".pi")
                if (request.projectPrompts.isNotEmpty()) {
                    val (projLocal, projLocalDiags) = loadConfiguredPromptEntries(
                        backend = backend,
                        entries = request.projectPrompts,
                        baseDir = projectPiDir,
                        allowedRoot = backend.workspaceRoot,
                        scope = ResourceScope.PROJECT,
                        settingSource = SettingSource.PROJECT,
                    )
                    allDiagnostics += projLocalDiags
                    for (prompt in projLocal) registerPrompt(prompt)
                }

                val projectPromptsDir = backend.joinPath(projectPiDir, "prompts")
                val projectAuto = scanPromptsDirectory(
                    backend = backend,
                    rootDir = projectPromptsDir,
                    recursive = false,
                    respectIgnoreFiles = true,
                    allowedRoot = backend.workspaceRoot,
                    sourceTemplate = ResourceSourceInfo(
                        path = projectPromptsDir,
                        source = "auto",
                        scope = ResourceScope.PROJECT,
                        origin = ResourceOrigin.TOP_LEVEL,
                        baseDir = projectPiDir,
                    ),
                    settingSource = SettingSource.PROJECT,
                )
                allDiagnostics += projectAuto.diagnostics
                for (prompt in filterAutoResources(backend, projectAuto.prompts.map { it to it.filePath }, request.projectPrompts, projectPiDir)) {
                    registerPrompt(prompt)
                }
            }

            if (request.userPrompts.isNotEmpty()) {
                val (userLocal, userLocalDiags) = loadConfiguredPromptEntries(
                    backend = backend,
                    entries = request.userPrompts,
                    baseDir = backend.agentDir,
                    allowedRoot = null,
                    scope = ResourceScope.USER,
                    settingSource = SettingSource.USER,
                )
                allDiagnostics += userLocalDiags
                for (prompt in userLocal) registerPrompt(prompt)
            }

            val userPromptsDir = backend.joinPath(backend.agentDir, "prompts")
            val userAuto = scanPromptsDirectory(
                backend = backend,
                rootDir = userPromptsDir,
                recursive = false,
                respectIgnoreFiles = true,
                allowedRoot = null,
                sourceTemplate = ResourceSourceInfo(
                    path = userPromptsDir,
                    source = "auto",
                    scope = ResourceScope.USER,
                    origin = ResourceOrigin.TOP_LEVEL,
                    baseDir = backend.agentDir,
                ),
                settingSource = SettingSource.USER,
            )
            allDiagnostics += userAuto.diagnostics
            for (prompt in filterAutoResources(backend, userAuto.prompts.map { it to it.filePath }, request.userPrompts, backend.agentDir)) {
                registerPrompt(prompt)
            }
        }

        return LoadPromptTemplatesResult(
            prompts = promptsByName.values.toList(),
            diagnostics = allDiagnostics + collisionDiagnostics,
        )
    }

    suspend fun loadSystemPrompts(
        backend: ResourceTreeBackend,
        request: SystemPromptRequest,
    ): SystemPromptLoadResult {
        val diagnostics = mutableListOf<ResourceDiagnostic>()

        var systemPrompt: String? = null
        var systemPromptSource: String? = null
        if (request.systemPrompt != null) {
            val resolved = resolveExplicitPromptInput(backend, request.systemPrompt, "system prompt", diagnostics)
            systemPrompt = resolved.first
            systemPromptSource = resolved.second
        } else {
            val discovered = discoverMarkdownPromptFile(
                backend = backend,
                fileName = "SYSTEM.md",
                projectTrusted = request.projectTrusted,
                diagnostics = diagnostics,
            )
            systemPrompt = discovered.first
            systemPromptSource = discovered.second
        }

        val appendPrompts = mutableListOf<String>()
        val appendSources = mutableListOf<String>()
        if (request.appendSystemPrompt != null) {
            for (entry in request.appendSystemPrompt) {
                currentCoroutineContext().ensureActive()
                val (text, source) = resolveExplicitPromptInput(backend, entry, "append system prompt", diagnostics)
                if (text != null) {
                    appendPrompts += text
                }
                if (source != null) {
                    appendSources += source
                }
            }
        } else {
            val discoveredAppend = discoverMarkdownPromptFile(
                backend = backend,
                fileName = "APPEND_SYSTEM.md",
                projectTrusted = request.projectTrusted,
                diagnostics = diagnostics,
            )
            if (discoveredAppend.first != null) {
                appendPrompts += discoveredAppend.first!!
            }
            if (discoveredAppend.second != null) {
                appendSources += discoveredAppend.second!!
            }
        }

        return SystemPromptLoadResult(
            systemPrompt = systemPrompt,
            systemPromptSource = systemPromptSource,
            appendSystemPrompt = appendPrompts,
            appendSystemPromptSources = appendSources,
            diagnostics = diagnostics,
        )
    }

    private suspend fun discoverMarkdownPromptFile(
        backend: ResourceTreeBackend,
        fileName: String,
        projectTrusted: Boolean,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): Pair<String?, String?> {
        if (projectTrusted) {
            val projectFile = backend.joinPath(backend.joinPath(backend.cwd, ".pi"), fileName)
            when (val read = backend.readFile(projectFile, allowedRoot = backend.workspaceRoot, SettingSource.PROJECT)) {
                is FileReadResult.Content -> return read.text to read.path
                is FileReadResult.Failure -> {
                    diagnostics += read.diagnostic
                    return null to null
                }
                FileReadResult.NotFound -> Unit
            }
        }

        val userFile = backend.joinPath(backend.agentDir, fileName)
        return when (val read = backend.readFile(userFile, allowedRoot = null, SettingSource.USER)) {
            is FileReadResult.Content -> read.text to read.path
            is FileReadResult.Failure -> {
                diagnostics += read.diagnostic
                null to null
            }
            FileReadResult.NotFound -> null to null
        }
    }

    private suspend fun resolveExplicitPromptInput(
        backend: ResourceTreeBackend,
        input: PromptInput,
        description: String,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): Pair<String?, String?> = when (input) {
        is PromptInput.Text -> input.text to null
        is PromptInput.File -> {
            val resolved = backend.resolvePath(backend.cwd, input.path.trim())
            when (val read = backend.readFile(resolved, allowedRoot = null, SettingSource.EXPLICIT)) {
                is FileReadResult.Content -> read.text to read.path
                is FileReadResult.Failure -> {
                    diagnostics += read.diagnostic.copy(severity = DiagnosticSeverity.WARNING)
                    null to null
                }
                FileReadResult.NotFound -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = "Could not read $description file: $resolved",
                        path = resolved,
                        source = SettingSource.EXPLICIT,
                    )
                    null to null
                }
            }
        }
        is PromptInput.PathOrText -> {
            val candidate = backend.resolvePath(backend.cwd, input.value.trim())
            when (val inspected = backend.inspectPath(candidate, allowedRoot = null, SettingSource.EXPLICIT)) {
                is ResourcePathKind.File -> when (val read = backend.readFile(candidate, allowedRoot = null, SettingSource.EXPLICIT)) {
                    is FileReadResult.Content -> read.text to read.path
                    is FileReadResult.Failure -> {
                        diagnostics += read.diagnostic.copy(severity = DiagnosticSeverity.WARNING)
                        input.value to null
                    }
                    FileReadResult.NotFound -> input.value to null
                }
                ResourcePathKind.Missing,
                is ResourcePathKind.Directory,
                -> input.value to null
                is ResourcePathKind.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                    null to null
                }
                is ResourcePathKind.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = inspected.message,
                        path = inspected.path,
                        source = SettingSource.EXPLICIT,
                    )
                    input.value to null
                }
            }
        }
    }

    private suspend fun loadConfiguredSkillEntries(
        backend: ResourceTreeBackend,
        entries: List<String>,
        baseDir: String,
        allowedRoot: String?,
        scope: ResourceScope,
        settingSource: SettingSource,
    ): Pair<List<Skill>, List<ResourceDiagnostic>> {
        val (plainEntries, overridePatterns) = splitResourcePatterns(entries)
        if (plainEntries.isEmpty()) return emptyList<Skill>() to emptyList()

        val collected = mutableListOf<Skill>()
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val sourceTemplate = ResourceSourceInfo(
            path = baseDir,
            source = "local",
            scope = scope,
            origin = ResourceOrigin.TOP_LEVEL,
            baseDir = baseDir,
        )

        for (rawEntry in plainEntries) {
            currentCoroutineContext().ensureActive()
            val resolved = backend.resolvePath(baseDir, rawEntry.trim())
            when (val inspected = backend.inspectPath(resolved, allowedRoot, settingSource)) {
                ResourcePathKind.Missing -> Unit
                is ResourcePathKind.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = inspected.message,
                        path = inspected.path,
                        source = settingSource,
                    )
                }
                is ResourcePathKind.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = inspected.message,
                        path = inspected.path,
                        source = settingSource,
                    )
                }
                is ResourcePathKind.File -> {
                    loadSingleSkillFile(
                        backend = backend,
                        filePath = resolved,
                        allowedRoot = allowedRoot,
                        sourceInfo = sourceTemplate.copy(path = resolved),
                        settingSource = settingSource,
                        diagnostics = diagnostics,
                    )?.let { collected += it }
                }
                is ResourcePathKind.Directory -> {
                    val scanned = scanSkillsDirectory(
                        backend = backend,
                        rootDir = resolved,
                        mode = SkillDiscoveryMode.PI,
                        allowedRoot = allowedRoot,
                        sourceTemplate = sourceTemplate,
                        settingSource = settingSource,
                    )
                    diagnostics += scanned.diagnostics
                    collected += scanned.skills
                }
            }
        }

        if (overridePatterns.isEmpty() || collected.isEmpty()) {
            return collected to diagnostics
        }

        val enabledPaths = applyResourcePatterns(
            allPaths = collected.map { it.filePath },
            patterns = overridePatterns,
            baseDir = baseDir,
            caseInsensitivePaths = backend.caseInsensitivePaths,
            resolveExactPattern = { patternBase, rawPattern -> backend.resolvePath(patternBase, rawPattern) },
        )
        return collected.filter { it.filePath in enabledPaths } to diagnostics
    }

    private suspend fun loadConfiguredPromptEntries(
        backend: ResourceTreeBackend,
        entries: List<String>,
        baseDir: String,
        allowedRoot: String?,
        scope: ResourceScope,
        settingSource: SettingSource,
    ): Pair<List<PromptTemplate>, List<ResourceDiagnostic>> {
        val (plainEntries, overridePatterns) = splitResourcePatterns(entries)
        if (plainEntries.isEmpty()) return emptyList<PromptTemplate>() to emptyList()

        val collected = mutableListOf<PromptTemplate>()
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val sourceTemplate = ResourceSourceInfo(
            path = baseDir,
            source = "local",
            scope = scope,
            origin = ResourceOrigin.TOP_LEVEL,
            baseDir = baseDir,
        )

        for (rawEntry in plainEntries) {
            currentCoroutineContext().ensureActive()
            val resolved = backend.resolvePath(baseDir, rawEntry.trim())
            when (val inspected = backend.inspectPath(resolved, allowedRoot, settingSource)) {
                ResourcePathKind.Missing -> Unit
                is ResourcePathKind.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = inspected.message,
                        path = inspected.path,
                        source = settingSource,
                    )
                }
                is ResourcePathKind.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = inspected.message,
                        path = inspected.path,
                        source = settingSource,
                    )
                }
                is ResourcePathKind.File -> {
                    if (fileNameFromPortable(resolved).endsWith(".md")) {
                        loadSinglePromptFile(
                            backend = backend,
                            filePath = resolved,
                            allowedRoot = allowedRoot,
                            sourceInfo = sourceTemplate.copy(path = resolved, baseDir = backend.parentPath(resolved)),
                            settingSource = settingSource,
                            diagnostics = diagnostics,
                        )?.let { collected += it }
                    }
                }
                is ResourcePathKind.Directory -> {
                    val scanned = scanPromptsDirectory(
                        backend = backend,
                        rootDir = resolved,
                        recursive = true,
                        respectIgnoreFiles = true,
                        allowedRoot = allowedRoot,
                        sourceTemplate = sourceTemplate,
                        settingSource = settingSource,
                    )
                    diagnostics += scanned.diagnostics
                    collected += scanned.prompts
                }
            }
        }

        if (overridePatterns.isEmpty() || collected.isEmpty()) {
            return collected to diagnostics
        }

        val enabledPaths = applyResourcePatterns(
            allPaths = collected.map { it.filePath },
            patterns = overridePatterns,
            baseDir = baseDir,
            caseInsensitivePaths = backend.caseInsensitivePaths,
            resolveExactPattern = { patternBase, rawPattern -> backend.resolvePath(patternBase, rawPattern) },
        )
        return collected.filter { it.filePath in enabledPaths } to diagnostics
    }

    private fun <T> filterAutoResources(
        backend: ResourceTreeBackend,
        items: List<Pair<T, String>>,
        settingsEntries: List<String>,
        baseDir: String,
    ): List<T> {
        if (items.isEmpty()) return emptyList()
        val overrides = settingsEntries.filter(::isOverridePattern)
        if (overrides.isEmpty()) return items.map { it.first }
        return items.filter { (_, path) ->
            isEnabledByResourceOverrides(
                filePath = path,
                patterns = overrides,
                baseDir = baseDir,
                caseInsensitivePaths = backend.caseInsensitivePaths,
                resolveExactPattern = { patternBase, rawPattern -> backend.resolvePath(patternBase, rawPattern) },
            )
        }.map { it.first }
    }

    private suspend fun scanSkillsDirectory(
        backend: ResourceTreeBackend,
        rootDir: String,
        mode: SkillDiscoveryMode,
        allowedRoot: String?,
        sourceTemplate: ResourceSourceInfo,
        settingSource: SettingSource?,
    ): LoadSkillsResult {
        val skills = mutableListOf<Skill>()
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val visitedDirs = mutableSetOf<String>()

        suspend fun walk(
            dir: String,
            isRootDir: Boolean,
            inheritedIgnores: List<ScopedIgnoreMatcher>,
        ) {
            currentCoroutineContext().ensureActive()
            val dirKind = backend.inspectPath(dir, allowedRoot, settingSource)
            val realDirKey = when (dirKind) {
                ResourcePathKind.Missing -> return
                is ResourcePathKind.File -> return
                is ResourcePathKind.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = dirKind.message,
                        path = dirKind.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourcePathKind.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = dirKind.message,
                        path = dirKind.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourcePathKind.Directory -> dirKind.realKey
            }
            if (!visitedDirs.add(realDirKey)) return

            val listing = backend.listDirectory(dir, allowedRoot, settingSource)
            val entries = when (listing) {
                ResourceDirListing.Missing -> return
                is ResourceDirListing.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = listing.message,
                        path = listing.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourceDirListing.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = listing.message,
                        path = listing.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourceDirListing.Listed -> {
                    diagnostics += listing.diagnostics
                    listing.entries
                }
            }

            val localIgnore = loadLocalIgnoreScope(
                backend = backend,
                dir = dir,
                rootDir = rootDir,
                allowedRoot = allowedRoot,
            )
            val activeIgnores = if (localIgnore != null) inheritedIgnores + localIgnore else inheritedIgnores

            val declaredSkill = entries.firstOrNull { !it.isDirectory && it.name == "SKILL.md" }
            if (declaredSkill != null) {
                val relPath = backend.relativePath(rootDir, declaredSkill.path)
                if (!isIgnoredByScopes(activeIgnores, relPath, isDirectory = false)) {
                    val info = sourceTemplate.copy(path = declaredSkill.path)
                    loadSingleSkillFile(
                        backend = backend,
                        filePath = declaredSkill.path,
                        allowedRoot = allowedRoot,
                        sourceInfo = info,
                        settingSource = settingSource,
                        diagnostics = diagnostics,
                    )?.let { skills += it }
                    return
                }
            }

            for (entry in entries) {
                if (entry.name.startsWith(".") || entry.name == "node_modules") continue
                val relPath = backend.relativePath(rootDir, entry.path)
                if (isIgnoredByScopes(activeIgnores, relPath, isDirectory = entry.isDirectory)) continue

                if (entry.isDirectory) {
                    walk(entry.path, isRootDir = false, inheritedIgnores = activeIgnores)
                    continue
                }

                val includeMarkdown = (mode == SkillDiscoveryMode.PI && isRootDir) ||
                    (mode == SkillDiscoveryMode.AGENTS && !isRootDir)
                if (includeMarkdown && entry.name.endsWith(".md")) {
                    val info = sourceTemplate.copy(path = entry.path)
                    loadSingleSkillFile(
                        backend = backend,
                        filePath = entry.path,
                        allowedRoot = allowedRoot,
                        sourceInfo = info,
                        settingSource = settingSource,
                        diagnostics = diagnostics,
                    )?.let { skills += it }
                }
            }
        }

        walk(rootDir, isRootDir = true, inheritedIgnores = emptyList())
        return LoadSkillsResult(skills = skills, diagnostics = diagnostics)
    }

    private suspend fun scanPromptsDirectory(
        backend: ResourceTreeBackend,
        rootDir: String,
        recursive: Boolean,
        respectIgnoreFiles: Boolean,
        allowedRoot: String?,
        sourceTemplate: ResourceSourceInfo,
        settingSource: SettingSource?,
    ): LoadPromptTemplatesResult {
        val prompts = mutableListOf<PromptTemplate>()
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val visitedDirs = mutableSetOf<String>()

        suspend fun walk(
            dir: String,
            inheritedIgnores: List<ScopedIgnoreMatcher>,
        ) {
            currentCoroutineContext().ensureActive()
            val dirKind = backend.inspectPath(dir, allowedRoot, settingSource)
            val realDirKey = when (dirKind) {
                ResourcePathKind.Missing -> return
                is ResourcePathKind.File -> return
                is ResourcePathKind.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = dirKind.message,
                        path = dirKind.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourcePathKind.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = dirKind.message,
                        path = dirKind.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourcePathKind.Directory -> dirKind.realKey
            }
            if (!visitedDirs.add(realDirKey)) return

            val listing = backend.listDirectory(dir, allowedRoot, settingSource)
            val entries = when (listing) {
                ResourceDirListing.Missing -> return
                is ResourceDirListing.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = listing.message,
                        path = listing.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourceDirListing.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = listing.message,
                        path = listing.path,
                        source = settingSource,
                    )
                    return
                }
                is ResourceDirListing.Listed -> {
                    diagnostics += listing.diagnostics
                    listing.entries
                }
            }

            val activeIgnores = if (respectIgnoreFiles) {
                val localIgnore = loadLocalIgnoreScope(backend, dir, rootDir, allowedRoot)
                if (localIgnore != null) inheritedIgnores + localIgnore else inheritedIgnores
            } else {
                inheritedIgnores
            }

            for (entry in entries) {
                if (entry.name.startsWith(".") || entry.name == "node_modules") continue
                val relPath = backend.relativePath(rootDir, entry.path)
                if (respectIgnoreFiles && isIgnoredByScopes(activeIgnores, relPath, isDirectory = entry.isDirectory)) {
                    continue
                }
                if (entry.isDirectory) {
                    if (recursive) {
                        walk(entry.path, activeIgnores)
                    }
                    continue
                }
                if (entry.name.endsWith(".md")) {
                    loadSinglePromptFile(
                        backend = backend,
                        filePath = entry.path,
                        allowedRoot = allowedRoot,
                        sourceInfo = sourceTemplate.copy(path = entry.path),
                        settingSource = settingSource,
                        diagnostics = diagnostics,
                    )?.let { prompts += it }
                }
            }
        }

        walk(rootDir, emptyList())
        return LoadPromptTemplatesResult(prompts = prompts, diagnostics = diagnostics)
    }

    private suspend fun loadLocalIgnoreScope(
        backend: ResourceTreeBackend,
        dir: String,
        rootDir: String,
        allowedRoot: String?,
    ): ScopedIgnoreMatcher? {
        val basePrefix = backend.relativePath(rootDir, dir).let { if (it == ".") "" else it }
        val combinedContent = StringBuilder()
        var foundAny = false
        for (ignoreName in RESOURCE_IGNORE_FILE_NAMES) {
            val ignorePath = backend.joinPath(dir, ignoreName)
            when (val read = backend.readFile(ignorePath, allowedRoot = allowedRoot)) {
                is FileReadResult.Content -> {
                    if (foundAny) combinedContent.append('\n')
                    combinedContent.append(read.text)
                    foundAny = true
                }
                FileReadResult.NotFound,
                is FileReadResult.Failure,
                -> Unit
            }
        }
        return if (foundAny) {
            ScopedIgnoreMatcher.parse(
                basePrefix = basePrefix,
                content = combinedContent.toString(),
                ignoreCase = backend.caseInsensitivePaths,
            )
        } else {
            null
        }
    }

    private suspend fun loadSingleSkillFile(
        backend: ResourceTreeBackend,
        filePath: String,
        allowedRoot: String?,
        sourceInfo: ResourceSourceInfo,
        settingSource: SettingSource?,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): Skill? {
        return when (val read = backend.readFile(filePath, allowedRoot, settingSource)) {
            FileReadResult.NotFound -> null
            is FileReadResult.Failure -> {
                val adjustedSeverity = if (read.diagnostic.severity == DiagnosticSeverity.ERROR) {
                    DiagnosticSeverity.ERROR
                } else {
                    DiagnosticSeverity.WARNING
                }
                diagnostics += read.diagnostic.copy(severity = adjustedSeverity)
                null
            }
            is FileReadResult.Content -> {
                val baseDir = backend.parentPath(read.path) ?: "."
                val parentDirName = fileNameFromPortable(baseDir)
                val fileName = fileNameFromPortable(read.path)
                val (skill, parseDiags) = parseSkillFromText(
                    filePath = read.path,
                    baseDir = baseDir,
                    parentDirName = parentDirName,
                    fileName = fileName,
                    rawContent = read.text,
                    sourceInfo = sourceInfo.copy(path = read.path),
                    settingSource = settingSource,
                )
                diagnostics += parseDiags
                skill
            }
        }
    }

    private suspend fun loadSinglePromptFile(
        backend: ResourceTreeBackend,
        filePath: String,
        allowedRoot: String?,
        sourceInfo: ResourceSourceInfo,
        settingSource: SettingSource?,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): PromptTemplate? {
        return when (val read = backend.readFile(filePath, allowedRoot, settingSource)) {
            FileReadResult.NotFound -> null
            is FileReadResult.Failure -> {
                val adjustedSeverity = if (read.diagnostic.severity == DiagnosticSeverity.ERROR) {
                    DiagnosticSeverity.ERROR
                } else {
                    DiagnosticSeverity.WARNING
                }
                diagnostics += read.diagnostic.copy(severity = adjustedSeverity)
                null
            }
            is FileReadResult.Content -> {
                val fileName = fileNameFromPortable(read.path)
                val (template, parseDiags) = parsePromptTemplateFromText(
                    filePath = read.path,
                    fileName = fileName,
                    rawContent = read.text,
                    sourceInfo = sourceInfo.copy(path = read.path),
                    settingSource = settingSource,
                )
                diagnostics += parseDiags
                template
            }
        }
    }
}
