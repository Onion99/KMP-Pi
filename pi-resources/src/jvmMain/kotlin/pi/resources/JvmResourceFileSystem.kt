package pi.resources

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.stream.Collectors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * JVM [ResourceFileSystem] confining workspace reads to [workspaceRoot] and enforcing
 * real-path containment for `.pi/settings.json` and workspace context instruction files.
 */
class JvmResourceFileSystem(
    workspaceRoot: Path,
    cwd: Path = workspaceRoot,
    agentDir: Path = resolveAgentDirPath(),
    private val userHome: Path = defaultUserHomePath(),
) : ResourceFileSystem {
    private val realWorkspaceRoot: Path
    private val realCwd: Path
    private val canonicalAgentDir: Path
    private val userSettingsFile: Path
    private val projectSettingsFile: Path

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
        userSettingsFile = canonicalAgentDir.resolve("settings.json")
        projectSettingsFile = realCwd.resolve(".pi").resolve("settings.json")
    }

    override val workspaceRoot: String get() = realWorkspaceRoot.toString()
    override val cwd: String get() = realCwd.toString()
    override val agentDir: String get() = canonicalAgentDir.toString()
    override val userSettingsPath: String get() = userSettingsFile.toString()
    override val projectSettingsPath: String get() = projectSettingsFile.toString()

    override suspend fun readUserSettings(): FileReadResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        readSettingsFile(userSettingsFile, allowedRoot = null, scope = SettingSource.USER)
    }

    override suspend fun readProjectSettings(): FileReadResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        readSettingsFile(projectSettingsFile, allowedRoot = realWorkspaceRoot, scope = SettingSource.PROJECT)
    }

    override suspend fun detectTrustRequiringResources(): List<TrustRequiringResourceKind> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        detectTrustRequiringProjectResources(
            cwd = realCwd,
            workspaceRoot = realWorkspaceRoot,
            userHome = userHome,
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

    private fun readSettingsFile(
        path: Path,
        allowedRoot: Path?,
        scope: SettingSource,
    ): FileReadResult = when (val checked = resolveExistingFileBounded(path, allowedRoot)) {
        BoundFileResult.Missing -> FileReadResult.NotFound
        BoundFileResult.Directory -> FileReadResult.Failure(
            ResourceDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Expected settings file but found a directory at '$path'.",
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
                    message = "Failed to read settings file '${checked.displayPath}': ${error.message}",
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
}
