package pi.tools

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * Windows NTFS junctions, and cross-volume paths before opening the resolved target.
 */
class JvmWorkspace(root: Path) : WorkspaceReadOperations {
    private val originalRoot: Path = root.toAbsolutePath().normalize()
    val rootPath: Path

    init {
        require(Files.exists(originalRoot)) { "Workspace root does not exist: $originalRoot" }
        require(Files.isDirectory(originalRoot)) { "Workspace root is not a directory: $originalRoot" }
        rootPath = originalRoot.toRealPath()
    }

    fun readOnlyTools(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): List<AgentTool> = WorkspaceTools.readOnlyTools(this, maxLines = maxLines, maxBytes = maxBytes)

    fun readOnlyRegistry(
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ToolRegistry = WorkspaceTools.readOnlyRegistry(this, maxLines = maxLines, maxBytes = maxBytes)

    fun resolveExistingFile(rawPath: String): ResolvedWorkspacePath {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.INVALID_ARGUMENTS,
                "Path must not be blank or contain NUL bytes",
            )
        }
        val parsed = try {
            Path.of(rawPath)
        } catch (failure: InvalidPathException) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.INVALID_ARGUMENTS,
                "Invalid path '$rawPath': ${failure.reason}",
            )
        }

        val candidate = normalizeCandidate(parsed)
            ?: return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Path '$rawPath' is outside the workspace root",
            )

        if (candidate == rootPath) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.EXECUTION_FAILED,
                "Path '$rawPath' is a directory, not a regular file",
                ".",
            )
        }

        val realTarget = walkAndVerifySegments(candidate, rawPath)
        return when (realTarget) {
            is ResolvedWorkspacePath.Denied -> realTarget
            is ResolvedWorkspacePath.Allowed -> validateReadableRegularFile(realTarget.path, rawPath)
        }
    }

    override suspend fun openRead(path: String): OpenReadResult {
        var openedStream: ByteReadStream? = null
        try {
            val result = withContext(Dispatchers.IO) {
                when (val resolved = resolveExistingFile(path)) {
                    is ResolvedWorkspacePath.Denied ->
                        OpenReadResult.Rejected(resolved.code, resolved.message, resolved.displayPath)
                    is ResolvedWorkspacePath.Allowed -> openChannel(resolved.path, resolved.displayPath, path).also {
                        openedStream = (it as? OpenReadResult.Opened)?.stream
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (failure: CancellationException) {
            // Cancellation can discard the result before the caller receives the open stream.
            openedStream?.closeAfterFailure(failure)
            throw failure
        }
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

    private fun walkAndVerifySegments(candidate: Path, rawPath: String): ResolvedWorkspacePath {
        val relative = rootPath.relativize(candidate)
        val displayCandidate = toDisplayPath(candidate)
        var current = rootPath

        for (index in 0 until relative.nameCount) {
            current = current.resolve(relative.getName(index))
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return ResolvedWorkspacePath.Denied(
                    ToolErrorCode.NOT_FOUND,
                    "File not found: $rawPath",
                    displayCandidate,
                )
            }
            val real = try {
                current.toRealPath()
            } catch (_: NoSuchFileException) {
                if (Files.isSymbolicLink(current)) {
                    return classifyBrokenSymlink(current, rawPath, displayCandidate)
                }
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    // Dangling reparse point (for example, a broken Windows NTFS junction).
                    return ResolvedWorkspacePath.Denied(
                        ToolErrorCode.POLICY_DENIED,
                        "Link '$rawPath' could not be verified inside the workspace root",
                        displayCandidate,
                    )
                }
                return ResolvedWorkspacePath.Denied(
                    ToolErrorCode.NOT_FOUND,
                    "File not found: $rawPath",
                    displayCandidate,
                )
            } catch (failure: IOException) {
                return ResolvedWorkspacePath.Denied(
                    ToolErrorCode.EXECUTION_FAILED,
                    "Failed to resolve '$rawPath': ${failure.message ?: "I/O error"}",
                    displayCandidate,
                )
            }

            if (!real.startsWith(rootPath)) {
                return ResolvedWorkspacePath.Denied(
                    ToolErrorCode.POLICY_DENIED,
                    "Path '$rawPath' resolves outside the workspace root",
                    displayCandidate,
                )
            }
            current = real
        }

        return ResolvedWorkspacePath.Allowed(current, toDisplayPath(current))
    }

    private fun classifyBrokenSymlink(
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

    private fun validateReadableRegularFile(realTarget: Path, rawPath: String): ResolvedWorkspacePath {
        val display = toDisplayPath(realTarget)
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
        if (!Files.isReadable(realTarget)) {
            return ResolvedWorkspacePath.Denied(
                ToolErrorCode.POLICY_DENIED,
                "Permission denied reading '$rawPath'",
                display,
            )
        }
        return ResolvedWorkspacePath.Allowed(realTarget, display)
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

    private fun toDisplayPath(path: Path): String {
        val relative = rootPath.relativize(path).joinToString("/")
        return relative.ifEmpty { "." }
    }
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
