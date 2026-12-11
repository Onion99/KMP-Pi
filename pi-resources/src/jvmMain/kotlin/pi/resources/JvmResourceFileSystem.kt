package pi.resources

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.stream.Collectors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * JVM [ResourceFileSystem] confining workspace reads to [workspaceRoot] and enforcing
 * real-path containment for `.pi/settings.json`, context instruction files, project skills,
 * project prompt templates, and `.pi/SYSTEM.md` / `.pi/APPEND_SYSTEM.md`.
 */
class JvmResourceFileSystem(
    workspaceRoot: Path,
    cwd: Path = workspaceRoot,
    agentDir: Path = resolveAgentDirPath(),
    userHome: Path = defaultUserHomePath(),
) : ResourceFileSystem {
    private val realWorkspaceRoot: Path
    private val realCwd: Path
    private val canonicalAgentDir: Path
    private val canonicalUserHome: Path
    private val userSettingsFile: Path
    private val projectSettingsFile: Path
    private val treeBackend: JvmTreeBackend

    init {
        val absRoot = workspaceRoot.toAbsolutePath().normalize()
        if (!Files.exists(absRoot) || !Files.isDirectory(absRoot)) {
            throw ResourceAccessException("Workspace root does not exist or is not a directory: $absRoot")
        }
        realWorkspaceRoot = absRoot.toRealPath()

        val rawCwd = if (cwd.isAbsolute) cwd else realWorkspaceRoot.resolve(cwd)
        if (!Files.exists(rawCwd) || !Files.isDirectory(rawCwd)) {
            throw ResourceAccessException("Working directory does not exist or is not a directory: $rawCwd")
        }
        realCwd = rawCwd.toRealPath()
        if (!isPathWithin(realWorkspaceRoot, realCwd)) {
            throw ResourceAccessException(
                "Working directory '$rawCwd' escapes workspace root '$realWorkspaceRoot'.",
            )
        }

        canonicalAgentDir = canonicalizeOrNormalize(agentDir)
        canonicalUserHome = canonicalizeOrNormalize(userHome)
        userSettingsFile = canonicalAgentDir.resolve("settings.json")
        projectSettingsFile = realCwd.resolve(".pi").resolve("settings.json")
        treeBackend = JvmTreeBackend()
    }

    override val workspaceRoot: String get() = realWorkspaceRoot.toString()
    override val cwd: String get() = realCwd.toString()
    override val agentDir: String get() = canonicalAgentDir.toString()
    override val userSettingsPath: String get() = userSettingsFile.toString()
    override val projectSettingsPath: String get() = projectSettingsFile.toString()

    override suspend fun readUserSettings(): FileReadResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        readBoundedFile(userSettingsFile, allowedRoot = null, scope = SettingSource.USER, fileDescription = "settings file")
    }

    override suspend fun readProjectSettings(): FileReadResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        readBoundedFile(
            projectSettingsFile,
            allowedRoot = realWorkspaceRoot,
            scope = SettingSource.PROJECT,
            fileDescription = "settings file",
        )
    }

    override suspend fun detectTrustRequiringResources(): List<TrustRequiringResourceKind> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        detectTrustRequiringProjectResources(
            cwd = realCwd,
            workspaceRoot = realWorkspaceRoot,
            userHome = canonicalUserHome,
        )
    }

    override suspend fun discoverContextFiles(): ContextDiscoveryResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val workspaceDirs = buildWorkspaceDirectoryChain(realWorkspaceRoot, realCwd).map { it.toString() }
        val directoryEntriesCache = HashMap<Path, List<String>>()
        val shadowedPath = findShadowedContextFile(directoryEntriesCache)
        discoverOrderedContextFiles(
            agentDir = canonicalAgentDir.toString(),
            workspaceRoot = realWorkspaceRoot.toString(),
            workspaceDirectories = workspaceDirs,
            lookupCandidate = { directory, candidateName, scope ->
                currentCoroutineContext().ensureActive()
                val dirPath = Path.of(directory)
                val boundRoot = if (scope == ContextFileScope.WORKSPACE) realWorkspaceRoot else null
                lookupCandidateInDirectory(dirPath, candidateName, boundRoot, directoryEntriesCache)
            },
            canonicalKey = { rawPath -> pathComparisonKey(canonicalizeOrNormalize(Path.of(rawPath))) },
            relativePathFromWorkspace = { filePath, root ->
                val rel = Path.of(root).relativize(Path.of(filePath)).toString().replace('\\', '/')
                rel.ifEmpty { "." }
            },
            shadowedWorkspaceFileKey = shadowedPath?.let { pathComparisonKey(canonicalizeOrNormalize(it)) },
        )
    }

    override suspend fun discoverSkills(request: SkillDiscoveryRequest): LoadSkillsResult =
        ResourceDiscoveryEngine.discoverSkills(treeBackend, request)

    override suspend fun discoverPromptTemplates(request: PromptDiscoveryRequest): LoadPromptTemplatesResult =
        ResourceDiscoveryEngine.discoverPromptTemplates(treeBackend, request)

    override suspend fun loadSystemPrompts(request: SystemPromptRequest): SystemPromptLoadResult =
        ResourceDiscoveryEngine.loadSystemPrompts(treeBackend, request)

    override suspend fun readSkillContent(skill: Skill): FileReadResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val allowedRoot = if (skill.sourceInfo.scope == ResourceScope.PROJECT) realWorkspaceRoot else null
        readBoundedFile(
            path = Path.of(skill.filePath),
            allowedRoot = allowedRoot,
            scope = if (skill.sourceInfo.scope == ResourceScope.PROJECT) SettingSource.PROJECT else null,
            fileDescription = "skill file",
        )
    }

    private fun readBoundedFile(
        path: Path,
        allowedRoot: Path?,
        scope: SettingSource?,
        fileDescription: String,
    ): FileReadResult = when (val checked = resolveExistingFileBounded(path, allowedRoot)) {
        BoundFileResult.Missing -> FileReadResult.NotFound
        BoundFileResult.Directory -> FileReadResult.Failure(
            ResourceDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Expected $fileDescription but found a directory at '$path'.",
                path = path.toString(),
                source = scope,
            ),
        )
        is BoundFileResult.OutOfBounds -> FileReadResult.Failure(
            ResourceDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = checked.message,
                path = checked.path.toString(),
                source = scope,
            ),
        )
        is BoundFileResult.Unreadable -> FileReadResult.Failure(
            ResourceDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = checked.message,
                path = checked.path.toString(),
                source = scope,
            ),
        )
        is BoundFileResult.Allowed -> try {
            FileReadResult.Content(checked.displayPath.toString(), readUtf8Strict(checked.realPath))
        } catch (error: IOException) {
            FileReadResult.Failure(
                ResourceDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    message = "Failed to read $fileDescription '${checked.displayPath}': ${error.message}",
                    path = checked.displayPath.toString(),
                    source = scope,
                ),
            )
        }
    }

    private fun lookupCandidateInDirectory(
        dir: Path,
        candidateName: String,
        allowedRoot: Path?,
        directoryEntriesCache: MutableMap<Path, List<String>>,
    ): ContextCandidateEntry? {
        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            return null
        }
        val actualEntryName = findDirectoryEntryName(dir, candidateName, directoryEntriesCache) ?: return null
        val candidatePath = dir.resolve(actualEntryName)
        return when (val checked = resolveExistingFileBounded(candidatePath, allowedRoot)) {
            BoundFileResult.Missing -> null
            BoundFileResult.Directory -> ContextCandidateEntry.Directory
            is BoundFileResult.OutOfBounds -> ContextCandidateEntry.OutOfBounds(
                path = checked.path.toString(),
                message = checked.message,
            )
            is BoundFileResult.Unreadable -> ContextCandidateEntry.Unreadable(
                path = checked.path.toString(),
                message = checked.message,
            )
            is BoundFileResult.Allowed -> try {
                ContextCandidateEntry.RegularFile(
                    path = checked.displayPath.toString(),
                    fileName = actualEntryName,
                    content = readUtf8Strict(checked.realPath),
                )
            } catch (error: IOException) {
                ContextCandidateEntry.Unreadable(
                    path = checked.displayPath.toString(),
                    message = "Could not read context file '${checked.displayPath}': ${error.message}",
                )
            }
        }
    }

    private fun findDirectoryEntryName(
        dir: Path,
        candidateName: String,
        directoryEntriesCache: MutableMap<Path, List<String>>,
    ): String? {
        val entries = directoryEntriesCache.getOrPut(dir) {
            try {
                Files.list(dir).use { stream ->
                    stream.map { it.fileName.toString() }.collect(Collectors.toList())
                }
            } catch (_: IOException) {
                emptyList()
            }
        }
        // Prefer exact filename match first so POSIX and mixed-case files keep exact priority,
        // and fall back to case-insensitive match on Windows to preserve true on-disk casing.
        entries.firstOrNull { it == candidateName }?.let { return it }
        if (isWindowsOs()) {
            return entries.firstOrNull { it.equals(candidateName, ignoreCase = true) }
        }
        return null
    }

    private fun buildWorkspaceDirectoryChain(root: Path, leaf: Path): List<Path> {
        val chain = mutableListOf<Path>()
        var current: Path? = leaf
        while (current != null) {
            chain.add(current)
            if (pathsEqual(current, root)) break
            current = current.parent
        }
        return chain.asReversed()
    }

    private fun findShadowedContextFile(directoryEntriesCache: MutableMap<Path, List<String>>): Path? {
        val gitPaths = findGitPaths(realCwd) ?: return null
        val commonGitDir = canonicalizeOrNormalize(gitPaths.commonGitDir)
        val worktreeRoot = canonicalizeOrNormalize(gitPaths.repoDir)
        val mainRepoRoot = commonGitDir.parent ?: return null
        if (!isPathWithin(realWorkspaceRoot, mainRepoRoot)) return null
        if (!isPathWithin(mainRepoRoot, worktreeRoot) || pathsEqual(worktreeRoot, mainRepoRoot)) return null
        if (!pathsEqual(canonicalizeOrNormalize(mainRepoRoot.resolve(".git")), commonGitDir)) return null
        for (candidate in CONTEXT_FILE_CANDIDATES) {
            val found = lookupCandidateInDirectory(worktreeRoot, candidate, realWorkspaceRoot, directoryEntriesCache)
            if (found is ContextCandidateEntry.RegularFile) {
                return mainRepoRoot.resolve(found.fileName)
            }
        }
        return null
    }

    private inner class JvmTreeBackend : ResourceTreeBackend {
        override val workspaceRoot: String get() = realWorkspaceRoot.toString()
        override val cwd: String get() = realCwd.toString()
        override val agentDir: String get() = canonicalAgentDir.toString()
        override val userHome: String get() = canonicalUserHome.toString()
        override val userAgentsSkillsDir: String = canonicalUserHome.resolve(".agents").resolve("skills").toString()
        override val caseInsensitivePaths: Boolean get() = isWindowsOs()

        override fun resolvePath(baseDir: String, rawPath: String): String {
            val trimmed = rawPath.trim()
            if (trimmed == "~" || trimmed.startsWith("~/") || (isWindowsOs() && trimmed.startsWith("~\\"))) {
                return expandTildePath(trimmed, canonicalUserHome).toAbsolutePath().normalize().toString()
            }
            val parsed = Path.of(trimmed)
            return if (parsed.isAbsolute) {
                parsed.normalize().toString()
            } else {
                Path.of(baseDir).resolve(parsed).toAbsolutePath().normalize().toString()
            }
        }

        override fun joinPath(baseDir: String, child: String): String =
            Path.of(baseDir).resolve(child).normalize().toString()

        override fun parentPath(path: String): String? =
            Path.of(path).parent?.toString()

        override fun relativePath(root: String, target: String): String {
            val rootPath = Path.of(root)
            val targetPath = Path.of(target)
            return try {
                val rel = rootPath.relativize(targetPath).toString().replace('\\', '/')
                rel.ifEmpty { "." }
            } catch (_: IllegalArgumentException) {
                targetPath.fileName?.toString() ?: target
            }
        }

        override fun ancestorAgentsSkillDirs(): List<String> {
            val userAgentsPath = canonicalUserHome.resolve(".agents").resolve("skills")
            val stopAtGit = findGitRepoRoot(realCwd, realWorkspaceRoot)
            val dirs = mutableListOf<String>()
            var current: Path? = realCwd
            while (current != null) {
                val candidate = current.resolve(".agents").resolve("skills")
                if (!pathsEqual(candidate, userAgentsPath)) {
                    dirs.add(candidate.toString())
                }
                if ((stopAtGit != null && pathsEqual(current, stopAtGit)) || pathsEqual(current, realWorkspaceRoot)) {
                    break
                }
                current = current.parent
            }
            return dirs
        }

        override suspend fun canonicalKey(path: String): String = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            pathComparisonKey(canonicalizeOrNormalize(Path.of(path)))
        }

        override suspend fun inspectPath(
            path: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): ResourcePathKind = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val candidate = Path.of(path).toAbsolutePath().normalize()
            val allowed = allowedRoot?.let { canonicalizeOrNormalize(Path.of(it)) }
            if (allowed != null && !isPathWithin(allowed, candidate)) {
                return@withContext ResourcePathKind.OutOfBounds(
                    path = candidate.toString(),
                    message = "Resource path escapes allowed root '$allowed': $candidate.",
                )
            }
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return@withContext ResourcePathKind.Missing
            }
            val realTarget = try {
                candidate.toRealPath()
            } catch (_: NoSuchFileException) {
                // Broken symlink is treated as missing so directory scans skip it silently.
                return@withContext ResourcePathKind.Missing
            } catch (error: IOException) {
                return@withContext ResourcePathKind.Unreadable(
                    path = candidate.toString(),
                    message = "Could not resolve resource '$candidate': ${error.message ?: "I/O error"}.",
                )
            }
            if (allowed != null && !isPathWithin(allowed, realTarget)) {
                return@withContext ResourcePathKind.OutOfBounds(
                    path = candidate.toString(),
                    message = "Resource path escapes allowed root: $candidate -> $realTarget.",
                )
            }
            val realKey = pathComparisonKey(realTarget)
            when {
                Files.isDirectory(realTarget) -> ResourcePathKind.Directory(candidate.toString(), realKey)
                Files.isRegularFile(realTarget) -> ResourcePathKind.File(candidate.toString(), realKey)
                else -> ResourcePathKind.Unreadable(
                    path = candidate.toString(),
                    message = "Resource path is not a regular file or directory: $candidate.",
                )
            }
        }

        override suspend fun listDirectory(
            dir: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): ResourceDirListing = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val dirPath = Path.of(dir).toAbsolutePath().normalize()
            val allowed = allowedRoot?.let { canonicalizeOrNormalize(Path.of(it)) }
            if (allowed != null && !isPathWithin(allowed, dirPath)) {
                return@withContext ResourceDirListing.OutOfBounds(
                    path = dirPath.toString(),
                    message = "Resource path escapes allowed root '$allowed': $dirPath.",
                )
            }
            if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                return@withContext ResourceDirListing.Missing
            }
            val realDir = try {
                dirPath.toRealPath()
            } catch (_: NoSuchFileException) {
                return@withContext ResourceDirListing.Missing
            } catch (error: IOException) {
                return@withContext ResourceDirListing.Unreadable(
                    path = dirPath.toString(),
                    message = "Could not open directory '$dirPath': ${error.message ?: "I/O error"}.",
                )
            }
            if (allowed != null && !isPathWithin(allowed, realDir)) {
                return@withContext ResourceDirListing.OutOfBounds(
                    path = dirPath.toString(),
                    message = "Resource path escapes allowed root: $dirPath -> $realDir.",
                )
            }
            if (!Files.isDirectory(realDir)) {
                return@withContext ResourceDirListing.Missing
            }

            val entries = mutableListOf<ResourceDirEntry>()
            val diagnostics = mutableListOf<ResourceDiagnostic>()
            try {
                Files.newDirectoryStream(dirPath).use { stream ->
                    for (child in stream) {
                        currentCoroutineContext().ensureActive()
                        val name = child.fileName?.toString() ?: continue
                        val attrs = try {
                            Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        } catch (error: IOException) {
                            diagnostics += ResourceDiagnostic(
                                severity = DiagnosticSeverity.WARNING,
                                message = "Could not inspect resource '$child': ${error.message ?: "I/O error"}.",
                                path = child.toString(),
                                source = settingSource,
                            )
                            continue
                        }
                        if (!attrs.isSymbolicLink && !attrs.isOther) {
                            if (attrs.isDirectory) {
                                entries.add(ResourceDirEntry(name = name, path = child.toString(), isDirectory = true))
                            } else if (attrs.isRegularFile) {
                                entries.add(ResourceDirEntry(name = name, path = child.toString(), isDirectory = false))
                            }
                            continue
                        }

                        val realChild = try {
                            child.toRealPath()
                        } catch (_: NoSuchFileException) {
                            // Broken symlink: skip silently.
                            continue
                        } catch (error: IOException) {
                            diagnostics += ResourceDiagnostic(
                                severity = DiagnosticSeverity.WARNING,
                                message = "Could not resolve resource '$child': ${error.message ?: "I/O error"}.",
                                path = child.toString(),
                                source = settingSource,
                            )
                            continue
                        }
                        if (allowed != null && !isPathWithin(allowed, realChild)) {
                            diagnostics += ResourceDiagnostic(
                                severity = DiagnosticSeverity.ERROR,
                                message = "Resource path escapes allowed root: $child -> $realChild.",
                                path = child.toString(),
                                source = settingSource,
                            )
                            continue
                        }
                        if (Files.isDirectory(realChild)) {
                            entries.add(ResourceDirEntry(name = name, path = child.toString(), isDirectory = true))
                        } else if (Files.isRegularFile(realChild)) {
                            entries.add(ResourceDirEntry(name = name, path = child.toString(), isDirectory = false))
                        }
                    }
                }
            } catch (error: IOException) {
                return@withContext ResourceDirListing.Unreadable(
                    path = dirPath.toString(),
                    message = "Failed to list directory '$dirPath': ${error.message ?: "I/O error"}.",
                )
            }

            entries.sortWith(
                compareBy<ResourceDirEntry> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name },
            )
            ResourceDirListing.Listed(entries = entries, diagnostics = diagnostics)
        }

        override suspend fun readFile(
            path: String,
            allowedRoot: String?,
            settingSource: SettingSource?,
        ): FileReadResult = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val candidate = Path.of(path).toAbsolutePath().normalize()
            val allowed = allowedRoot?.let { canonicalizeOrNormalize(Path.of(it)) }
            if (allowed != null && !isPathWithin(allowed, candidate)) {
                return@withContext FileReadResult.Failure(
                    ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = "Resource path escapes allowed root '$allowed': $candidate.",
                        path = candidate.toString(),
                        source = settingSource,
                    ),
                )
            }
            readBoundedFile(
                path = candidate,
                allowedRoot = allowed,
                scope = settingSource,
                fileDescription = "resource file",
            )
        }
    }
}
