package pi.tools

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pi.agent.core.AgentTool
import pi.agent.core.ToolRegistry

sealed interface ResolvedWorkspacePath {
    data class Allowed(val path: Path, val displayPath: String) : ResolvedWorkspacePath

    data class Denied(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : ResolvedWorkspacePath
}

/**
 * JVM workspace adapter that confines file access to the canonical [rootPath].
 *
 * All path lookups verify lexical containment, parent directories, symbolic links,
 * Windows NTFS junctions, and cross-volume paths before accessing the target.
 * Write and edit operations serialize per canonical path and commit atomically via
 * same-directory temporary files after pre-commit target verification.
 */
class JvmWorkspace(
    root: Path,
    val allowWrite: Boolean = false,
    val allowShell: Boolean = false,
    val shellConfig: JvmShellConfig = JvmShellConfig(),
) : WorkspaceReadOperations, WorkspaceSearchOperations, WorkspaceWriteOperations, WorkspaceProcessOperations {
    private val originalRoot: Path = root.toAbsolutePath().normalize()
    val rootPath: Path

    private val pathLocksGuard = Any()
    private val pathLocks = HashMap<String, PathMutex>()
    private val shellRunner: JvmShellRunner
    private val searchRunner: JvmWorkspaceSearch

    internal var beforeCommitHook: suspend (Path) -> Unit = {}

    init {
        require(Files.exists(originalRoot)) { "Workspace root does not exist: $originalRoot" }
        require(Files.isDirectory(originalRoot)) { "Workspace root is not a directory: $originalRoot" }
        rootPath = originalRoot.toRealPath()
        shellRunner = JvmShellRunner(rootPath, shellConfig)
        searchRunner = JvmWorkspaceSearch(this)
    }

    fun defaultShellKind(): ShellKind = shellRunner.defaultShellKind()

    fun readOnlyTools(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): List<AgentTool> = WorkspaceTools.readOnlyTools(
        readOperations = this,
        maxLines = maxLines,
        maxBytes = maxBytes,
        searchOperations = this,
    )

    fun readOnlyRegistry(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ToolRegistry = WorkspaceTools.readOnlyRegistry(
        readOperations = this,
        maxLines = maxLines,
        maxBytes = maxBytes,
        searchOperations = this,
    )

    fun tools(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
        defaultProcessTimeoutSeconds: Double? = shellConfig.defaultTimeoutSeconds,
    ): List<AgentTool> = WorkspaceTools.tools(
        readOperations = this,
        writeOperations = this.takeIf { allowWrite },
        maxLines = maxLines,
        maxBytes = maxBytes,
        diffContextLines = diffContextLines,
        maxDiffBytes = maxDiffBytes,
        processOperations = this.takeIf { allowShell },
        shellKind = defaultShellKind(),
        defaultProcessTimeoutSeconds = defaultProcessTimeoutSeconds,
        searchOperations = this,
    )

    fun registry(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
        defaultProcessTimeoutSeconds: Double? = shellConfig.defaultTimeoutSeconds,
    ): ToolRegistry = WorkspaceTools.registry(
        readOperations = this,
        writeOperations = this.takeIf { allowWrite },
        maxLines = maxLines,
        maxBytes = maxBytes,
        diffContextLines = diffContextLines,
        maxDiffBytes = maxDiffBytes,
        processOperations = this.takeIf { allowShell },
        shellKind = defaultShellKind(),
        defaultProcessTimeoutSeconds = defaultProcessTimeoutSeconds,
        searchOperations = this,
    )

    fun resolveExistingFile(rawPath: String): ResolvedWorkspacePath {
        val candidate = when (val checked = parseCandidate(rawPath, allowRoot = false)) {
            is CandidateResolution.Denied -> return checked.denied
            is CandidateResolution.Valid -> checked.candidate
        }
        return when (val walked = walkExistingSegments(candidate, rawPath)) {
            is ResolvedWorkspacePath.Denied -> walked
            is ResolvedWorkspacePath.Allowed -> validateReadableRegularFile(walked.path, rawPath)
        }
    }

    internal fun resolveExistingDirectory(rawPath: String): ResolvedWorkspacePath {
        val candidate = when (val checked = parseCandidate(rawPath, allowRoot = true)) {
            is CandidateResolution.Denied -> return checked.denied
            is CandidateResolution.Valid -> checked.candidate
        }
        if (candidate == rootPath) {
            return if (!Files.isReadable(rootPath)) {
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Permission denied accessing '$rawPath'",
                    ".",
                )
            } else {
                ResolvedWorkspacePath.Allowed(rootPath, ".")
            }
        }
        return when (val walked = walkExistingSegments(candidate, rawPath, missingLabel = "Directory")) {
            is ResolvedWorkspacePath.Denied -> walked
            is ResolvedWorkspacePath.Allowed -> validateReadableDirectory(walked.path, rawPath)
        }
    }

    internal fun resolveExistingTarget(rawPath: String): ResolvedWorkspacePath {
        val candidate = when (val checked = parseCandidate(rawPath, allowRoot = true)) {
            is CandidateResolution.Denied -> return checked.denied
            is CandidateResolution.Valid -> checked.candidate
        }
        if (candidate == rootPath) {
            return if (!Files.isReadable(rootPath)) {
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Permission denied accessing '$rawPath'",
                    ".",
                )
            } else {
                ResolvedWorkspacePath.Allowed(rootPath, ".")
            }
        }
        return when (val walked = walkExistingSegments(candidate, rawPath, missingLabel = "Path")) {
            is ResolvedWorkspacePath.Denied -> walked
            is ResolvedWorkspacePath.Allowed -> {
                val real = walked.path
                val display = walked.displayPath
                when {
                    Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS) -> validateReadableDirectory(real, rawPath)
                    Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) -> validateReadableRegularFile(real, rawPath)
                    else -> ResolvedWorkspacePath.Denied(
                        ToolErrorCode.POLICY_DENIED,
                        "Path '$rawPath' is not a regular file or directory",
                        display,
                    )
                }
            }
        }
    }

    override suspend fun listDirectory(path: String, limit: Int): ListDirectoryResult =
        searchRunner.listDirectory(path, limit)

    override suspend fun findFiles(path: String, pattern: String, limit: Int): FindFilesResult =
        searchRunner.findFiles(path, pattern, limit)

    override suspend fun grepFiles(query: GrepQuery): GrepResult =
        searchRunner.grepFiles(query)

    override suspend fun openRead(path: String): OpenReadResult = openReadWithCancellation {
        when (val resolved = resolveExistingFile(path)) {
            is ResolvedWorkspacePath.Denied ->
                OpenReadResult.Rejected(resolved.code, resolved.message, resolved.displayPath)
            is ResolvedWorkspacePath.Allowed -> openChannel(resolved.path, resolved.displayPath, path)
        }
    }

    internal suspend fun openVerifiedRead(realPath: Path, displayPath: String, rawPath: String): OpenReadResult =
        openReadWithCancellation { openChannel(realPath, displayPath, rawPath) }

    private suspend fun openReadWithCancellation(open: () -> OpenReadResult): OpenReadResult {
        var openedStream: ByteReadStream? = null
        try {
            val result = withContext(Dispatchers.IO) {
                open().also { openedStream = (it as? OpenReadResult.Opened)?.stream }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (failure: CancellationException) {
            // Cancellation can discard the result before the caller receives the open stream.
            openedStream?.closeAfterFailure(failure)
            throw failure
        }
    }

    override suspend fun writeFile(path: String, content: String): WriteFileResult {
        currentCoroutineContext().ensureActive()
        if (!allowWrite) {
            return WriteFileResult.Rejected(
                ToolErrorCode.POLICY_DENIED,
                "Write operations are disabled in this workspace",
            )
        }

        val encoded = content.encodeToByteArray()
        return executeLockedTarget(
            rawPath = path,
            resolve = { resolveWriteTarget(path) },
            onDenied = { WriteFileResult.Rejected(it.code, it.message, it.displayPath) },
            onConflict = { display ->
                WriteFileResult.Rejected(
                    ToolErrorCode.FILE_CONFLICT,
                    "File '$display' changed concurrently before write could complete",
                    display,
                )
            },
        ) { target ->
            performAtomicWrite(target, path, encoded)
        }
    }

    override suspend fun editFile(
        path: String,
        transform: suspend (currentContent: String, displayPath: String) -> EditTransformResult,
    ): EditFileResult {
        currentCoroutineContext().ensureActive()
        if (!allowWrite) {
            return EditFileResult.Rejected(
                ToolErrorCode.POLICY_DENIED,
                "Write operations are disabled in this workspace",
            )
        }

        return executeLockedTarget(
            rawPath = path,
            resolve = { resolveEditableFile(path) },
            onDenied = { EditFileResult.Rejected(it.code, it.message, it.displayPath) },
            onConflict = { display ->
                EditFileResult.Rejected(
                    ToolErrorCode.FILE_CONFLICT,
                    "File '$display' changed concurrently before edit could complete",
                    display,
                )
            },
        ) { target ->
            performAtomicEdit(target, path, transform)
        }
    }

    override suspend fun executeCommand(
        shell: ShellKind,
        command: String,
        timeoutSeconds: Double?,
        onOutput: suspend (String) -> Unit,
    ): ProcessExecutionResult {
        currentCoroutineContext().ensureActive()
        if (!allowShell) {
            return ProcessExecutionResult.Rejected(
                ToolErrorCode.POLICY_DENIED,
                "Shell execution is disabled in this workspace",
            )
        }
        return shellRunner.executeCommand(shell, command, timeoutSeconds, onOutput)
    }

    private suspend fun <R> executeLockedTarget(
        rawPath: String,
        resolve: () -> WriteTargetResolution,
        onDenied: (ResolvedWorkspacePath.Denied) -> R,
        onConflict: (String) -> R,
        block: suspend (WriteTarget) -> R,
    ): R {
        var initial = when (val res = withContext(Dispatchers.IO) { resolve() }) {
            is WriteTargetResolution.Denied -> return onDenied(res.denied)
            is WriteTargetResolution.Ready -> res.target
        }

        repeat(MAX_LOCK_RETRIES) {
            val lockKey = lockKeyFor(initial.canonicalPath)
            val outcome = withPathLock(lockKey) {
                val rechecked = when (val res = withContext(Dispatchers.IO) { resolve() }) {
                    is WriteTargetResolution.Denied -> return@withPathLock LockedOutcome.Done(onDenied(res.denied))
                    is WriteTargetResolution.Ready -> res.target
                }
                if (lockKeyFor(rechecked.canonicalPath) != lockKey) {
                    return@withPathLock LockedOutcome.Retry(rechecked)
                }
                LockedOutcome.Done(block(rechecked))
            }
            when (outcome) {
                is LockedOutcome.Done -> return outcome.result
                is LockedOutcome.Retry -> initial = outcome.nextTarget
            }
        }
        return onConflict(initial.displayPath)
    }

    private suspend fun performAtomicWrite(
        target: WriteTarget,
        rawPath: String,
        bytes: ByteArray,
    ): WriteFileResult {
        val initialStamp = withContext(Dispatchers.IO) {
            captureFileStamp(target.canonicalPath, rawPath, target.displayPath)
        }
        val stamp = when (initialStamp) {
            is StampOutcome.Denied -> return WriteFileResult.Rejected(
                initialStamp.denied.code,
                initialStamp.denied.message,
                initialStamp.denied.displayPath,
            )
            is StampOutcome.Captured -> initialStamp.stamp
        }

        val commitOutcome = commitTempFile(
            target = target.canonicalPath,
            displayPath = target.displayPath,
            rawPath = rawPath,
            bytes = bytes,
            expectedStamp = stamp,
            conflictMessage = "File '${target.displayPath}' was modified concurrently before write could be committed",
        )
        return when (commitOutcome) {
            is CommitOutcome.Rejected -> WriteFileResult.Rejected(
                commitOutcome.code,
                commitOutcome.message,
                commitOutcome.displayPath,
            )
            CommitOutcome.Committed -> WriteFileResult.Committed(
                displayPath = target.displayPath,
                bytesWritten = bytes.size.toLong(),
                created = !stamp.exists,
            )
        }
    }

    private suspend fun performAtomicEdit(
        target: WriteTarget,
        rawPath: String,
        transform: suspend (currentContent: String, displayPath: String) -> EditTransformResult,
    ): EditFileResult {
        val readState = withContext(Dispatchers.IO) {
            readFileAndStamp(target.canonicalPath, rawPath, target.displayPath)
        }
        val snapshot = when (readState) {
            is ReadSnapshotOutcome.Denied -> return EditFileResult.Rejected(
                readState.denied.code,
                readState.denied.message,
                readState.denied.displayPath,
            )
            is ReadSnapshotOutcome.Loaded -> readState
        }

        val currentContent = try {
            snapshot.bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return EditFileResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "File '$rawPath' is not valid UTF-8 text",
                target.displayPath,
            )
        }

        val transformed = transform(currentContent, target.displayPath)
        val updated = when (transformed) {
            is EditTransformResult.Rejected -> return EditFileResult.Rejected(
                transformed.code,
                transformed.message,
                target.displayPath,
            )
            is EditTransformResult.Updated -> transformed
        }

        val newBytes = updated.newContent.encodeToByteArray()
        val commitOutcome = commitTempFile(
            target = target.canonicalPath,
            displayPath = target.displayPath,
            rawPath = rawPath,
            bytes = newBytes,
            expectedStamp = snapshot.stamp,
            conflictMessage = "File '${target.displayPath}' was modified concurrently before edit could be committed",
        )
        return when (commitOutcome) {
            is CommitOutcome.Rejected -> EditFileResult.Rejected(
                commitOutcome.code,
                commitOutcome.message,
                commitOutcome.displayPath,
            )
            CommitOutcome.Committed -> EditFileResult.Committed(
                displayPath = target.displayPath,
                bytesWritten = newBytes.size.toLong(),
                diff = updated.diff,
                firstChangedLine = updated.firstChangedLine,
            )
        }
    }

    private suspend fun commitTempFile(
        target: Path,
        displayPath: String,
        rawPath: String,
        bytes: ByteArray,
        expectedStamp: FileStamp,
        conflictMessage: String,
    ): CommitOutcome {
        val parent = target.parent ?: return CommitOutcome.Rejected(
            ToolErrorCode.EXECUTION_FAILED,
            "Cannot determine parent directory for '$rawPath'",
            displayPath,
        )

        var tempFile: Path? = null
        try {
            val prepared = withContext(Dispatchers.IO) {
                prepareTempFile(parent, target, rawPath, displayPath, bytes).also {
                    if (it is TempPrepOutcome.Ready) tempFile = it.tempFile
                }
            }
            val stagedFile = when (prepared) {
                is TempPrepOutcome.Failed -> return prepared.rejected
                is TempPrepOutcome.Ready -> prepared.tempFile
            }
            currentCoroutineContext().ensureActive()
            beforeCommitHook(target)
            currentCoroutineContext().ensureActive()

            return withContext(Dispatchers.IO) {
                when (val currentStamp = captureFileStamp(target, rawPath, displayPath)) {
                    is StampOutcome.Denied -> CommitOutcome.Rejected(
                        currentStamp.denied.code,
                        currentStamp.denied.message,
                        currentStamp.denied.displayPath,
                    )
                    is StampOutcome.Captured -> {
                        currentCoroutineContext().ensureActive()
                        if (currentStamp.stamp != expectedStamp) {
                            CommitOutcome.Rejected(ToolErrorCode.FILE_CONFLICT, conflictMessage, displayPath)
                        } else {
                            moveTempFile(stagedFile, target, rawPath, displayPath)
                        }
                    }
                }
            }
        } finally {
            val residual = tempFile
            if (residual != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        Files.deleteIfExists(residual)
                    } catch (_: IOException) {
                    }
                }
            }
        }
    }

    private fun prepareTempFile(
        parent: Path,
        target: Path,
        rawPath: String,
        displayPath: String,
        bytes: ByteArray,
    ): TempPrepOutcome {
        try {
            Files.createDirectories(parent)
            val realParent = parent.toRealPath()
            if (!realParent.startsWith(rootPath) || !Files.isDirectory(realParent, LinkOption.NOFOLLOW_LINKS)) {
                return TempPrepOutcome.Failed(
                    CommitOutcome.Rejected(
                        ToolErrorCode.POLICY_DENIED,
                        "Parent directory for '$rawPath' resolves outside the workspace root",
                        displayPath,
                    ),
                )
            }
            if (target.parent != realParent) {
                return TempPrepOutcome.Failed(
                    CommitOutcome.Rejected(
                        ToolErrorCode.FILE_CONFLICT,
                        "Parent directory for '$rawPath' changed concurrently",
                        displayPath,
                    ),
                )
            }
            val createdTemp = Files.createTempFile(realParent, ".kmp-pi-", ".tmp")
            try {
                FileChannel.open(createdTemp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) {
                        ch.write(buffer)
                    }
                    ch.force(true)
                }
                return TempPrepOutcome.Ready(createdTemp)
            } catch (failure: Throwable) {
                try {
                    Files.deleteIfExists(createdTemp)
                } catch (_: IOException) {
                }
                throw failure
            }
        } catch (_: AccessDeniedException) {
            return TempPrepOutcome.Failed(
                CommitOutcome.Rejected(ToolErrorCode.POLICY_DENIED, "Permission denied writing '$rawPath'", displayPath),
            )
        } catch (failure: IOException) {
            return TempPrepOutcome.Failed(
                CommitOutcome.Rejected(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to stage '$rawPath': ${failure.message ?: "I/O error"}",
                    displayPath,
                ),
            )
        }
    }

    private fun moveTempFile(
        tempFile: Path,
        target: Path,
        rawPath: String,
        displayPath: String,
    ): CommitOutcome = try {
        Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        CommitOutcome.Committed
    } catch (_: AtomicMoveNotSupportedException) {
        CommitOutcome.Rejected(
            ToolErrorCode.EXECUTION_FAILED,
            "Atomic replacement is not supported for '$rawPath'",
            displayPath,
        )
    } catch (_: FileAlreadyExistsException) {
        CommitOutcome.Rejected(
            ToolErrorCode.FILE_CONFLICT,
            "File '$displayPath' changed concurrently before commit",
            displayPath,
        )
    } catch (_: AccessDeniedException) {
        CommitOutcome.Rejected(
            ToolErrorCode.POLICY_DENIED,
            "Permission denied writing '$rawPath'",
            displayPath,
        )
    } catch (failure: IOException) {
        CommitOutcome.Rejected(
            ToolErrorCode.EXECUTION_FAILED,
            "Failed to commit '$rawPath': ${failure.message ?: "I/O error"}",
            displayPath,
        )
    }

    private fun parseCandidate(rawPath: String, allowRoot: Boolean = false): CandidateResolution {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0) {
            return CandidateResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.INVALID_ARGUMENTS,
                    "Path must not be blank or contain NUL bytes",
                ),
            )
        }
        val parsed = try {
            Path.of(rawPath)
        } catch (failure: InvalidPathException) {
            return CandidateResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.INVALID_ARGUMENTS,
                    "Invalid path '$rawPath': ${failure.reason}",
                ),
            )
        }

        val candidate = normalizeCandidate(parsed)
            ?: return CandidateResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Path '$rawPath' is outside the workspace root",
                ),
            )

        if (!allowRoot && candidate == rootPath) {
            return CandidateResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Path '$rawPath' is a directory, not a regular file",
                    ".",
                ),
            )
        }
        return CandidateResolution.Valid(candidate)
    }

    private fun normalizeCandidate(parsed: Path): Path? {
        if (parsed.root != null) {
            if (!parsed.isAbsolute) {
                return null
            }
            val normalized = parsed.normalize()
            return when {
                normalized.startsWith(rootPath) -> normalized
                normalized.startsWith(originalRoot) ->
                    rootPath.resolve(originalRoot.relativize(normalized)).normalize()
                else -> null
            }
        }
        val normalized = rootPath.resolve(parsed).normalize()
        return if (normalized.startsWith(rootPath)) normalized else null
    }

    private fun walkExistingSegments(
        candidate: Path,
        rawPath: String,
        missingLabel: String = "File",
    ): ResolvedWorkspacePath {
        val relative = rootPath.relativize(candidate)
        val displayCandidate = toDisplayPath(candidate)
        var current = rootPath

        for (index in 0 until relative.nameCount) {
            current = current.resolve(relative.getName(index))
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return ResolvedWorkspacePath.Denied(
                    ToolErrorCode.NOT_FOUND,
                    "$missingLabel not found: $rawPath",
                    displayCandidate,
                )
            }
            current = when (val resolved = resolveVerifiedSegment(current, rawPath, displayCandidate, allowBrokenInternal = true)) {
                is SegmentResolution.Denied -> return resolved.denied
                is SegmentResolution.Verified -> resolved.realPath
            }
        }

        return ResolvedWorkspacePath.Allowed(current, toDisplayPath(current))
    }

    private fun resolveEditableFile(rawPath: String): WriteTargetResolution =
        when (val resolved = resolveExistingFile(rawPath)) {
            is ResolvedWorkspacePath.Denied -> WriteTargetResolution.Denied(resolved)
            is ResolvedWorkspacePath.Allowed -> {
                if (!Files.isWritable(resolved.path)) {
                    WriteTargetResolution.Denied(
                        ResolvedWorkspacePath.Denied(
                            ToolErrorCode.POLICY_DENIED,
                            "Permission denied writing '$rawPath'",
                            resolved.displayPath,
                        ),
                    )
                } else {
                    WriteTargetResolution.Ready(WriteTarget(resolved.path, resolved.displayPath))
                }
            }
        }

    private fun resolveWriteTarget(rawPath: String): WriteTargetResolution {
        val candidate = when (val checked = parseCandidate(rawPath)) {
            is CandidateResolution.Denied -> return WriteTargetResolution.Denied(checked.denied)
            is CandidateResolution.Valid -> checked.candidate
        }
        if (rawPath.endsWith("/") || rawPath.endsWith("\\")) {
            return WriteTargetResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.INVALID_ARGUMENTS,
                    "Path '$rawPath' must refer to a file, not a directory",
                    toDisplayPath(candidate),
                ),
            )
        }
        val rawFileName = Path.of(rawPath).fileName?.toString()
        if (rawFileName == "." || rawFileName == "..") {
            return WriteTargetResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Path '$rawPath' is a directory, not a regular file",
                    toDisplayPath(candidate),
                ),
            )
        }

        val relative = rootPath.relativize(candidate)
        val displayCandidate = toDisplayPath(candidate)
        var current = rootPath

        for (index in 0 until relative.nameCount) {
            current = current.resolve(relative.getName(index))
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                var target = current
                for (remaining in (index + 1) until relative.nameCount) {
                    target = target.resolve(relative.getName(remaining))
                }
                return WriteTargetResolution.Ready(WriteTarget(target, toDisplayPath(target)))
            }

            val real = when (
                val resolved = resolveVerifiedSegment(current, rawPath, displayCandidate, allowBrokenInternal = false)
            ) {
                is SegmentResolution.Denied -> return WriteTargetResolution.Denied(resolved.denied)
                is SegmentResolution.Verified -> resolved.realPath
            }

            val isLast = index == relative.nameCount - 1
            if (!isLast) {
                if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
                    return WriteTargetResolution.Denied(
                        ResolvedWorkspacePath.Denied(
                            ToolErrorCode.EXECUTION_FAILED,
                            "Parent path '$rawPath' is not a directory",
                            displayCandidate,
                        ),
                    )
                }
                current = real
            } else {
                if (real == rootPath) {
                    return WriteTargetResolution.Denied(
                        ResolvedWorkspacePath.Denied(
                            ToolErrorCode.EXECUTION_FAILED,
                            "Path '$rawPath' is a directory, not a regular file",
                            ".",
                        ),
                    )
                }
                return when (val checked = validateWritableRegularFile(real, rawPath)) {
                    is ResolvedWorkspacePath.Denied -> WriteTargetResolution.Denied(checked)
                    is ResolvedWorkspacePath.Allowed ->
                        WriteTargetResolution.Ready(WriteTarget(checked.path, checked.displayPath))
                }
            }
        }

        return WriteTargetResolution.Denied(
            ResolvedWorkspacePath.Denied(
                ToolErrorCode.EXECUTION_FAILED,
                "Path '$rawPath' is a directory, not a regular file",
                ".",
            ),
        )
    }

    private fun resolveVerifiedSegment(
        segmentPath: Path,
        rawPath: String,
        displayCandidate: String,
        allowBrokenInternal: Boolean,
    ): SegmentResolution {
        val real = try {
            segmentPath.toRealPath()
        } catch (_: NoSuchFileException) {
            if (Files.isSymbolicLink(segmentPath)) {
                val classified = classifyBrokenSymlink(segmentPath, rawPath, displayCandidate)
                val denial = if (!allowBrokenInternal && classified.code == ToolErrorCode.NOT_FOUND) {
                    ResolvedWorkspacePath.Denied(
                        ToolErrorCode.POLICY_DENIED,
                        "Symbolic link '$rawPath' target does not exist",
                        displayCandidate,
                    )
                } else {
                    classified
                }
                return SegmentResolution.Denied(denial)
            }
            if (Files.exists(segmentPath, LinkOption.NOFOLLOW_LINKS)) {
                // Dangling reparse point (for example, a broken Windows NTFS junction).
                return SegmentResolution.Denied(
                    ResolvedWorkspacePath.Denied(
                        ToolErrorCode.POLICY_DENIED,
                        "Link '$rawPath' could not be verified inside the workspace root",
                        displayCandidate,
                    ),
                )
            }
            return SegmentResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.NOT_FOUND,
                    "File not found: $rawPath",
                    displayCandidate,
                ),
            )
        } catch (failure: IOException) {
            return SegmentResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to resolve '$rawPath': ${failure.message ?: "I/O error"}",
                    displayCandidate,
                ),
            )
        }

        if (!real.startsWith(rootPath)) {
            return SegmentResolution.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Path '$rawPath' resolves outside the workspace root",
                    displayCandidate,
                ),
            )
        }
        return SegmentResolution.Verified(real)
    }

    internal fun classifyBrokenSymlink(
        link: Path,
        rawPath: String,
        displayCandidate: String,
    ): ResolvedWorkspacePath.Denied {
        val target = try {
            Files.readSymbolicLink(link)
        } catch (_: IOException) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Symbolic link '$rawPath' could not be verified inside the workspace root",
                displayCandidate,
            )
        }
        val targetInside = when {
            target.root != null && !target.isAbsolute -> false
            target.isAbsolute -> {
                val normalized = target.normalize()
                normalized.startsWith(rootPath) || normalized.startsWith(originalRoot)
            }
            else -> link.parent.resolve(target).normalize().startsWith(rootPath)
        }
        return if (targetInside) {
            ResolvedWorkspacePath.Denied(
                ToolErrorCode.NOT_FOUND,
                "File not found: $rawPath",
                displayCandidate,
            )
        } else {
            ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Symbolic link '$rawPath' points outside the workspace root",
                displayCandidate,
            )
        }
    }

    private fun validateReadableDirectory(realTarget: Path, rawPath: String): ResolvedWorkspacePath {
        val display = toDisplayPath(realTarget)
        if (!Files.isDirectory(realTarget, LinkOption.NOFOLLOW_LINKS)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.EXECUTION_FAILED,
                "Path '$rawPath' is not a directory",
                display,
            )
        }
        if (!Files.isReadable(realTarget)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Permission denied accessing '$rawPath'",
                display,
            )
        }
        return ResolvedWorkspacePath.Allowed(realTarget, display)
    }

    private fun validateReadableRegularFile(realTarget: Path, rawPath: String): ResolvedWorkspacePath {
        val display = toDisplayPath(realTarget)
        validateRegularFileType(realTarget, rawPath, display)?.let { return it }
        if (!Files.isReadable(realTarget)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Permission denied reading '$rawPath'",
                display,
            )
        }
        return ResolvedWorkspacePath.Allowed(realTarget, display)
    }

    private fun validateWritableRegularFile(realTarget: Path, rawPath: String): ResolvedWorkspacePath {
        val display = toDisplayPath(realTarget)
        validateRegularFileType(realTarget, rawPath, display)?.let { return it }
        if (!Files.isWritable(realTarget)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Permission denied writing '$rawPath'",
                display,
            )
        }
        return ResolvedWorkspacePath.Allowed(realTarget, display)
    }

    private fun validateRegularFileType(
        realTarget: Path,
        rawPath: String,
        display: String,
    ): ResolvedWorkspacePath.Denied? {
        if (Files.isDirectory(realTarget, LinkOption.NOFOLLOW_LINKS)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.EXECUTION_FAILED,
                "Path '$rawPath' is a directory, not a regular file",
                display,
            )
        }
        if (!Files.isRegularFile(realTarget, LinkOption.NOFOLLOW_LINKS)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Path '$rawPath' is not a regular file",
                display,
            )
        }
        return null
    }

    private fun openChannel(
        realTarget: Path,
        displayPath: String,
        rawPath: String,
    ): OpenReadResult {
        val channel = try {
            FileChannel.open(realTarget, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return OpenReadResult.Rejected(ToolErrorCode.NOT_FOUND, "File not found: $rawPath", displayPath)
        } catch (_: AccessDeniedException) {
            return OpenReadResult.Rejected(ToolErrorCode.POLICY_DENIED, "Permission denied reading '$rawPath'", displayPath)
        } catch (failure: IOException) {
            return OpenReadResult.Rejected(
                ToolErrorCode.EXECUTION_FAILED,
                "Failed to open '$rawPath': ${failure.message ?: "I/O error"}",
                displayPath,
            )
        }
        return OpenReadResult.Opened(displayPath, ChannelByteReadStream(channel))
    }

    private fun captureFileStamp(
        target: Path,
        rawPath: String,
        displayPath: String,
    ): StampOutcome {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return StampOutcome.Captured(FileStamp(exists = false))
        }
        val attrs = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return StampOutcome.Captured(FileStamp(exists = false))
        } catch (_: AccessDeniedException) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.POLICY_DENIED, "Permission denied accessing '$rawPath'", displayPath),
            )
        } catch (failure: IOException) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to inspect '$rawPath': ${failure.message ?: "I/O error"}",
                    displayPath,
                ),
            )
        }

        if (attrs.isDirectory) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Path '$rawPath' is a directory, not a regular file",
                    displayPath,
                ),
            )
        }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Path '$rawPath' is not a regular file",
                    displayPath,
                ),
            )
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(8192)
        var hashedBytes = 0L
        try {
            FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                while (true) {
                    buffer.clear()
                    val count = channel.read(buffer)
                    if (count <= 0) break
                    hashedBytes += count
                    buffer.flip()
                    digest.update(buffer)
                }
            }
        } catch (_: NoSuchFileException) {
            return StampOutcome.Captured(FileStamp(exists = false))
        } catch (_: AccessDeniedException) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.POLICY_DENIED, "Permission denied reading '$rawPath'", displayPath),
            )
        } catch (failure: IOException) {
            return StampOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to read '$rawPath': ${failure.message ?: "I/O error"}",
                    displayPath,
                ),
            )
        }

        return StampOutcome.Captured(
            FileStamp(
                exists = true,
                size = hashedBytes,
                lastModifiedMillis = attrs.lastModifiedTime().toMillis(),
                sha256 = digest.digest().toHexString(),
            ),
        )
    }

    private fun readFileAndStamp(
        target: Path,
        rawPath: String,
        displayPath: String,
    ): ReadSnapshotOutcome {
        val attrs = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.NOT_FOUND, "File not found: $rawPath", displayPath),
            )
        } catch (_: AccessDeniedException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.POLICY_DENIED, "Permission denied reading '$rawPath'", displayPath),
            )
        } catch (failure: IOException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to inspect '$rawPath': ${failure.message ?: "I/O error"}",
                    displayPath,
                ),
            )
        }

        validateRegularFileType(target, rawPath, displayPath)?.let { return ReadSnapshotOutcome.Denied(it) }

        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(8192)
        val buffer = ByteBuffer.wrap(chunk)
        try {
            FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                while (true) {
                    buffer.clear()
                    val count = channel.read(buffer)
                    if (count <= 0) break
                    out.write(chunk, 0, count)
                    digest.update(chunk, 0, count)
                }
            }
        } catch (_: NoSuchFileException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.NOT_FOUND, "File not found: $rawPath", displayPath),
            )
        } catch (_: AccessDeniedException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(ToolErrorCode.POLICY_DENIED, "Permission denied reading '$rawPath'", displayPath),
            )
        } catch (failure: IOException) {
            return ReadSnapshotOutcome.Denied(
                ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to read '$rawPath': ${failure.message ?: "I/O error"}",
                    displayPath,
                ),
            )
        }

        val bytes = out.toByteArray()
        val stamp = FileStamp(
            exists = true,
            size = bytes.size.toLong(),
            lastModifiedMillis = attrs.lastModifiedTime().toMillis(),
            sha256 = digest.digest().toHexString(),
        )
        return ReadSnapshotOutcome.Loaded(bytes, stamp)
    }

    private suspend fun <T> withPathLock(lockKey: String, block: suspend () -> T): T {
        val entry = synchronized(pathLocksGuard) {
            pathLocks.getOrPut(lockKey) { PathMutex() }.also { it.waiters++ }
        }
        return try {
            entry.mutex.withLock {
                block()
            }
        } finally {
            synchronized(pathLocksGuard) {
                entry.waiters--
                if (entry.waiters == 0 && pathLocks[lockKey] === entry) {
                    pathLocks.remove(lockKey)
                }
            }
        }
    }

    private fun lockKeyFor(path: Path): String {
        val normalized = path.normalize().toString()
        return if (isWindowsHost()) normalized.lowercase(Locale.ROOT) else normalized
    }

    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")

    internal fun toDisplayPath(path: Path): String {
        val relative = rootPath.relativize(path).joinToString("/")
        return relative.ifEmpty { "." }
    }

    private class PathMutex {
        val mutex = Mutex()
        var waiters = 0
    }

    private sealed interface CandidateResolution {
        data class Valid(val candidate: Path) : CandidateResolution
        data class Denied(val denied: ResolvedWorkspacePath.Denied) : CandidateResolution
    }

    private sealed interface SegmentResolution {
        data class Verified(val realPath: Path) : SegmentResolution
        data class Denied(val denied: ResolvedWorkspacePath.Denied) : SegmentResolution
    }

    private data class WriteTarget(val canonicalPath: Path, val displayPath: String)

    private sealed interface WriteTargetResolution {
        data class Ready(val target: WriteTarget) : WriteTargetResolution
        data class Denied(val denied: ResolvedWorkspacePath.Denied) : WriteTargetResolution
    }

    private sealed interface LockedOutcome<out R> {
        data class Done<R>(val result: R) : LockedOutcome<R>
        data class Retry(val nextTarget: WriteTarget) : LockedOutcome<Nothing>
    }

    private data class FileStamp(
        val exists: Boolean,
        val size: Long = -1L,
        val lastModifiedMillis: Long = -1L,
        val sha256: String? = null,
    )

    private sealed interface StampOutcome {
        data class Captured(val stamp: FileStamp) : StampOutcome
        data class Denied(val denied: ResolvedWorkspacePath.Denied) : StampOutcome
    }

    private sealed interface ReadSnapshotOutcome {
        data class Loaded(val bytes: ByteArray, val stamp: FileStamp) : ReadSnapshotOutcome
        data class Denied(val denied: ResolvedWorkspacePath.Denied) : ReadSnapshotOutcome
    }

    private sealed interface TempPrepOutcome {
        data class Ready(val tempFile: Path) : TempPrepOutcome
        data class Failed(val rejected: CommitOutcome.Rejected) : TempPrepOutcome
    }

    private sealed interface CommitOutcome {
        data object Committed : CommitOutcome
        data class Rejected(
            val code: ToolErrorCode,
            val message: String,
            val displayPath: String? = null,
        ) : CommitOutcome
    }

    private companion object {
        const val MAX_LOCK_RETRIES = 4
    }
}

private fun ByteArray.toHexString(): String = joinToString("") { byte ->
    ((byte.toInt() ushr 4) and 0x0F).toString(16) + (byte.toInt() and 0x0F).toString(16)
}

private class ChannelByteReadStream(
    private val channel: FileChannel,
    chunkSize: Int = 8192,
) : ByteReadStream {
    private val buffer = ByteBuffer.allocate(chunkSize)

    override suspend fun readChunk(): ByteArray? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        buffer.clear()
        val read = channel.read(buffer)
        if (read <= 0) return@withContext null
        val bytes = ByteArray(read)
        buffer.flip()
        buffer.get(bytes)
        bytes
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        if (channel.isOpen) {
            channel.close()
        }
    }
}
