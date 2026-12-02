package pi.tools

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Implements bounded, `.gitignore`-aware, containment-checked directory listing, glob search,
 * and UTF-8 content search inside a [JvmWorkspace].
 */
internal class JvmWorkspaceSearch(
    private val workspace: JvmWorkspace,
) : WorkspaceSearchOperations {
    private val rootPath: Path get() = workspace.rootPath

    override suspend fun listDirectory(path: String, limit: Int): ListDirectoryResult {
        currentCoroutineContext().ensureActive()
        val resolved = withContext(Dispatchers.IO) { workspace.resolveExistingDirectory(path) }
        val target = when (resolved) {
            is ResolvedWorkspacePath.Denied ->
                return ListDirectoryResult.Rejected(resolved.code, resolved.message, resolved.displayPath)
            is ResolvedWorkspacePath.Allowed -> resolved
        }

        return withContext(Dispatchers.IO) {
            val entries = mutableListOf<WorkspaceDirectoryEntry>()
            try {
                Files.newDirectoryStream(target.path).use { stream ->
                    for (entry in stream) {
                        currentCoroutineContext().ensureActive()
                        inspectListingEntry(entry, path)?.let { entries.add(it) }
                    }
                }
            } catch (_: NoSuchFileException) {
                return@withContext ListDirectoryResult.Rejected(
                    ToolErrorCode.NOT_FOUND,
                    "Directory not found: $path",
                    target.displayPath,
                )
            } catch (_: AccessDeniedException) {
                return@withContext ListDirectoryResult.Rejected(
                    ToolErrorCode.POLICY_DENIED,
                    "Permission denied accessing '$path'",
                    target.displayPath,
                )
            } catch (failure: IOException) {
                return@withContext ListDirectoryResult.Rejected(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to list '$path': ${failure.message ?: "I/O error"}",
                    target.displayPath,
                )
            }

            entries.sortWith(
                compareBy<WorkspaceDirectoryEntry> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name },
            )
            val hasMore = entries.size > limit
            val limited = if (hasMore) entries.subList(0, limit).toList() else entries
            ListDirectoryResult.Listed(target.displayPath, limited, hasMore)
        }
    }

    override suspend fun findFiles(path: String, pattern: String, limit: Int): FindFilesResult {
        currentCoroutineContext().ensureActive()
        val resolved = withContext(Dispatchers.IO) { workspace.resolveExistingDirectory(path) }
        val target = when (resolved) {
            is ResolvedWorkspacePath.Denied ->
                return FindFilesResult.Rejected(resolved.code, resolved.message, resolved.displayPath)
            is ResolvedWorkspacePath.Allowed -> resolved
        }

        val matcher = GlobMatcher.compile(pattern)
        val results = mutableListOf<String>()
        var limitReached = false

        walkDirectoryTree(
            startDir = target.path,
            shouldStop = { limitReached },
        ) { entry ->
            val relFromSearch = relativeUnixPath(target.path, entry.logicalPath)
            if (matcher.matches(relFromSearch, isDirectory = entry.isDirectory)) {
                results.add(if (entry.isDirectory) "$relFromSearch/" else relFromSearch)
                if (results.size >= limit) {
                    limitReached = true
                }
            }
        }

        return FindFilesResult.Found(
            displayPath = target.displayPath,
            paths = results,
            limitReached = limitReached,
        )
    }

    override suspend fun grepFiles(query: GrepQuery): GrepResult {
        currentCoroutineContext().ensureActive()
        val regex = when (val compiled = compileGrepRegex(query.pattern, query.ignoreCase, query.literal)) {
            is GrepRegexResult.Invalid ->
                return GrepResult.Rejected(ToolErrorCode.INVALID_ARGUMENTS, compiled.message)
            is GrepRegexResult.Valid -> compiled.regex
        }
        val globMatcher = query.glob?.let { GlobMatcher.compile(it) }

        val resolved = withContext(Dispatchers.IO) { workspace.resolveExistingTarget(query.path) }
        val target = when (resolved) {
            is ResolvedWorkspacePath.Denied ->
                return GrepResult.Rejected(resolved.code, resolved.message, resolved.displayPath)
            is ResolvedWorkspacePath.Allowed -> resolved
        }

        if (Files.isRegularFile(target.path, LinkOption.NOFOLLOW_LINKS)) {
            if (globMatcher != null && !globMatcher.matches(target.displayPath, isDirectory = false)) {
                return GrepResult.Matched(
                    displayPath = target.displayPath,
                    lines = emptyList(),
                    matchCount = 0,
                    limitReached = false,
                    linesTruncated = false,
                )
            }
            val outcome = scanVerifiedFile(
                realFile = target.path,
                label = target.displayPath,
                regex = regex,
                contextLines = query.contextLines,
                remainingBudget = query.limit,
                maxLineChars = query.maxLineChars,
                ignoreFileAccessErrors = false,
                rawPath = query.path,
                displayPath = target.displayPath,
            )
            return when (outcome) {
                is SingleFileGrepOutcome.Rejected -> outcome.rejected
                is SingleFileGrepOutcome.Scanned -> GrepResult.Matched(
                    displayPath = target.displayPath,
                    lines = outcome.lines,
                    matchCount = outcome.matchCount,
                    limitReached = outcome.matchCount >= query.limit,
                    linesTruncated = outcome.linesTruncated,
                )
            }
        }

        val allLines = mutableListOf<GrepMatchLine>()
        var totalMatches = 0
        var anyLinesTruncated = false
        var limitReached = false

        walkDirectoryTree(
            startDir = target.path,
            shouldStop = { limitReached },
        ) { entry ->
            if (entry.isDirectory) return@walkDirectoryTree
            val relFromSearch = relativeUnixPath(target.path, entry.logicalPath)
            if (globMatcher != null && !globMatcher.matches(relFromSearch, isDirectory = false)) {
                return@walkDirectoryTree
            }
            val budget = query.limit - totalMatches
            if (budget <= 0) {
                limitReached = true
                return@walkDirectoryTree
            }
            val outcome = scanVerifiedFile(
                realFile = entry.realPath,
                label = relFromSearch,
                regex = regex,
                contextLines = query.contextLines,
                remainingBudget = budget,
                maxLineChars = query.maxLineChars,
                ignoreFileAccessErrors = true,
                rawPath = relFromSearch,
                displayPath = target.displayPath,
            )
            if (outcome is SingleFileGrepOutcome.Scanned && outcome.matchCount > 0) {
                allLines.addAll(outcome.lines)
                totalMatches += outcome.matchCount
                if (outcome.linesTruncated) anyLinesTruncated = true
                if (totalMatches >= query.limit) {
                    limitReached = true
                }
            }
        }

        return GrepResult.Matched(
            displayPath = target.displayPath,
            lines = allLines,
            matchCount = totalMatches,
            limitReached = limitReached,
            linesTruncated = anyLinesTruncated,
        )
    }

    private suspend fun scanVerifiedFile(
        realFile: Path,
        label: String,
        regex: Regex,
        contextLines: Int,
        remainingBudget: Int,
        maxLineChars: Int,
        ignoreFileAccessErrors: Boolean,
        rawPath: String,
        displayPath: String,
    ): SingleFileGrepOutcome {
        val stream = try {
            withContext(Dispatchers.IO) { workspace.openRawChannel(realFile) }
        } catch (_: NoSuchFileException) {
            return if (ignoreFileAccessErrors) {
                SingleFileGrepOutcome.Scanned(emptyList(), 0, false)
            } else {
                SingleFileGrepOutcome.Rejected(GrepResult.Rejected(ToolErrorCode.NOT_FOUND, "File not found: $rawPath", displayPath))
            }
        } catch (_: AccessDeniedException) {
            return if (ignoreFileAccessErrors) {
                SingleFileGrepOutcome.Scanned(emptyList(), 0, false)
            } else {
                SingleFileGrepOutcome.Rejected(
                    GrepResult.Rejected(ToolErrorCode.POLICY_DENIED, "Permission denied reading '$rawPath'", displayPath),
                )
            }
        } catch (failure: IOException) {
            return if (ignoreFileAccessErrors) {
                SingleFileGrepOutcome.Scanned(emptyList(), 0, false)
            } else {
                SingleFileGrepOutcome.Rejected(
                    GrepResult.Rejected(
                        ToolErrorCode.EXECUTION_FAILED,
                        "Failed to open '$rawPath': ${failure.message ?: "I/O error"}",
                        displayPath,
                    ),
                )
            }
        }

        val outcome = try {
            scanGrepStream(
                stream = stream,
                filePath = label,
                regex = regex,
                contextLines = contextLines,
                remainingMatchBudget = remainingBudget,
                maxLineChars = maxLineChars,
            )
        } catch (failure: IOException) {
            return if (ignoreFileAccessErrors) {
                SingleFileGrepOutcome.Scanned(emptyList(), 0, false)
            } else {
                SingleFileGrepOutcome.Rejected(
                    GrepResult.Rejected(
                        ToolErrorCode.EXECUTION_FAILED,
                        "Failed to read '$rawPath': ${failure.message ?: "I/O error"}",
                        displayPath,
                    ),
                )
            }
        }

        return when (outcome) {
            GrepStreamOutcome.SkippedBinary -> SingleFileGrepOutcome.Scanned(emptyList(), 0, false)
            is GrepStreamOutcome.Scanned -> SingleFileGrepOutcome.Scanned(
                lines = outcome.lines,
                matchCount = outcome.matchCount,
                linesTruncated = outcome.linesTruncated,
            )
        }
    }

    private fun inspectListingEntry(entry: Path, rawParentPath: String): WorkspaceDirectoryEntry? {
        val attrs = try {
            Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        val name = entry.fileName?.toString() ?: return null
        if (!attrs.isSymbolicLink && !attrs.isOther) {
            return WorkspaceDirectoryEntry(name, attrs.isDirectory)
        }
        val real = try {
            entry.toRealPath()
        } catch (_: NoSuchFileException) {
            if (Files.isSymbolicLink(entry)) {
                val classified = workspace.classifyBrokenSymlink(entry, "$rawParentPath/$name", name)
                if (classified.code == ToolErrorCode.NOT_FOUND) {
                    return WorkspaceDirectoryEntry(name, isDirectory = false)
                }
            }
            return null
        } catch (_: IOException) {
            return null
        }
        if (!real.startsWith(rootPath)) return null
        return WorkspaceDirectoryEntry(name, Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS))
    }

    private suspend fun walkDirectoryTree(
        startDir: Path,
        shouldStop: () -> Boolean,
        onEntry: suspend (WalkedEntry) -> Unit,
    ) {
        val initialScopes = withContext(Dispatchers.IO) { loadAncestorGitIgnoreScopes(startDir) }
        val visitedRealDirs = HashSet<Path>()
        visitedRealDirs.add(startDir)
        walkRecursive(
            logicalDir = startDir,
            realDir = startDir,
            inheritedScopes = initialScopes,
            visitedRealDirs = visitedRealDirs,
            shouldStop = shouldStop,
            onEntry = onEntry,
        )
    }

    private suspend fun walkRecursive(
        logicalDir: Path,
        realDir: Path,
        inheritedScopes: List<ScopedGitIgnore>,
        visitedRealDirs: MutableSet<Path>,
        shouldStop: () -> Boolean,
        onEntry: suspend (WalkedEntry) -> Unit,
    ) {
        if (shouldStop()) return
        currentCoroutineContext().ensureActive()

        val localScope = withContext(Dispatchers.IO) {
            val basePrefix = if (logicalDir == rootPath) "" else relativeUnixPath(rootPath, logicalDir)
            readGitIgnoreScope(realDir, basePrefix)
        }
        val activeScopes = if (localScope != null) inheritedScopes + localScope else inheritedScopes

        val children = withContext(Dispatchers.IO) { readSortedChildren(realDir) } ?: return
        for (child in children) {
            if (shouldStop()) return
            currentCoroutineContext().ensureActive()

            val inspected = withContext(Dispatchers.IO) { inspectWalkChild(logicalDir, child) } ?: continue
            val repoRel = relativeUnixPath(rootPath, inspected.logicalPath)
            if (isGitIgnored(activeScopes, repoRel, inspected.isDirectory)) continue

            onEntry(inspected)
            if (shouldStop()) return

            if (inspected.isDirectory && !inspected.isLinkOrReparse && visitedRealDirs.add(inspected.realPath)) {
                walkRecursive(
                    logicalDir = inspected.logicalPath,
                    realDir = inspected.realPath,
                    inheritedScopes = activeScopes,
                    visitedRealDirs = visitedRealDirs,
                    shouldStop = shouldStop,
                    onEntry = onEntry,
                )
            }
        }
    }

    private fun readSortedChildren(dir: Path): List<Path>? {
        val children = mutableListOf<Path>()
        try {
            Files.newDirectoryStream(dir).use { stream ->
                for (entry in stream) {
                    children.add(entry)
                }
            }
        } catch (_: IOException) {
            return null
        }
        children.sortWith(
            compareBy<Path> { it.fileName.toString().lowercase(Locale.ROOT) }.thenBy { it.fileName.toString() },
        )
        return children
    }

    private fun inspectWalkChild(logicalParent: Path, child: Path): WalkedEntry? {
        val name = child.fileName?.toString() ?: return null
        if (name == ".git" || isInternalStagingTempFile(name)) return null

        val attrs = try {
            Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }

        val logicalPath = logicalParent.resolve(name)
        if (!attrs.isSymbolicLink && !attrs.isOther) {
            val isDir = attrs.isDirectory
            val isFile = attrs.isRegularFile
            if (!isDir && !isFile) return null
            return WalkedEntry(
                logicalPath = logicalPath,
                realPath = child,
                isDirectory = isDir,
                isLinkOrReparse = false,
            )
        }

        val real = try {
            child.toRealPath()
        } catch (_: IOException) {
            return null
        }
        if (!real.startsWith(rootPath)) return null

        val realAttrs = try {
            Files.readAttributes(real, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        if (!realAttrs.isDirectory && !realAttrs.isRegularFile) return null

        return WalkedEntry(
            logicalPath = logicalPath,
            realPath = real,
            isDirectory = realAttrs.isDirectory,
            isLinkOrReparse = true,
        )
    }

    private fun loadAncestorGitIgnoreScopes(startDir: Path): List<ScopedGitIgnore> {
        if (startDir == rootPath) return emptyList()
        val relative = rootPath.relativize(startDir)
        val scopes = mutableListOf<ScopedGitIgnore>()
        var current = rootPath
        readGitIgnoreScope(current, "")?.let { scopes.add(it) }
        for (i in 0 until relative.nameCount - 1) {
            current = current.resolve(relative.getName(i))
            val real = try {
                current.toRealPath()
            } catch (_: IOException) {
                break
            }
            if (!real.startsWith(rootPath)) break
            readGitIgnoreScope(real, relativeUnixPath(rootPath, current))?.let { scopes.add(it) }
        }
        return scopes
    }

    private fun readGitIgnoreScope(realDir: Path, basePrefix: String): ScopedGitIgnore? {
        val gitIgnore = realDir.resolve(".gitignore")
        val attrs = try {
            Files.readAttributes(gitIgnore, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        val targetFile = if (attrs.isSymbolicLink || attrs.isOther) {
            val resolved = try {
                gitIgnore.toRealPath()
            } catch (_: IOException) {
                return null
            }
            if (!resolved.startsWith(rootPath)) return null
            resolved
        } else {
            gitIgnore
        }
        if (!Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) return null
        val bytes = try {
            val size = Files.size(targetFile)
            if (size > MAX_GITIGNORE_BYTES) return null
            Files.readAllBytes(targetFile)
        } catch (_: IOException) {
            return null
        }
        val content = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return null
        }
        return ScopedGitIgnore.parse(basePrefix, content)
    }

    private fun relativeUnixPath(base: Path, target: Path): String =
        base.relativize(target).joinToString("/")

    private fun isInternalStagingTempFile(name: String): Boolean =
        name.startsWith(".kmp-pi-") && name.endsWith(".tmp")

    private data class WalkedEntry(
        val logicalPath: Path,
        val realPath: Path,
        val isDirectory: Boolean,
        val isLinkOrReparse: Boolean,
    )

    private sealed interface SingleFileGrepOutcome {
        data class Scanned(
            val lines: List<GrepMatchLine>,
            val matchCount: Int,
            val linesTruncated: Boolean,
        ) : SingleFileGrepOutcome

        data class Rejected(val rejected: GrepResult.Rejected) : SingleFileGrepOutcome
    }

    private companion object {
        const val MAX_GITIGNORE_BYTES: Long = 1024L * 1024L
    }
}
