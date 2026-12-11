package pi.resources

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale

internal fun isWindowsOs(): Boolean =
    System.getProperty("os.name")?.contains("windows", ignoreCase = true) == true

internal fun defaultUserHomePath(): Path =
    Path.of(System.getProperty("user.home"))

internal fun resolveAgentDirPath(
    env: Map<String, String> = System.getenv(),
    userHome: Path = defaultUserHomePath(),
): Path {
    val configured = env["PI_CODING_AGENT_DIR"]?.trim()?.takeIf { it.isNotEmpty() }
    return if (configured != null) {
        expandTildePath(configured, userHome)
    } else {
        userHome.resolve(".pi").resolve("agent")
    }
}

internal fun expandTildePath(rawPath: String, userHome: Path = defaultUserHomePath()): Path {
    val trimmed = rawPath.trim()
    return when {
        trimmed == "~" -> userHome
        trimmed.startsWith("~/") || (isWindowsOs() && trimmed.startsWith("~\\")) ->
            userHome.resolve(trimmed.substring(2))
        else -> Path.of(trimmed)
    }
}

internal fun canonicalizeOrNormalize(path: Path): Path =
    try {
        path.toRealPath()
    } catch (_: IOException) {
        path.toAbsolutePath().normalize()
    }

internal fun pathComparisonKey(path: Path): String {
    val normalized = path.toAbsolutePath().normalize().toString()
    return if (isWindowsOs()) normalized.lowercase(Locale.ROOT) else normalized
}

internal fun pathsEqual(left: Path, right: Path): Boolean =
    pathComparisonKey(left) == pathComparisonKey(right)

internal fun isPathWithin(parent: Path, child: Path): Boolean {
    val realParent = canonicalizeOrNormalize(parent)
    val realChild = canonicalizeOrNormalize(child)
    if (realParent.root != realChild.root && !pathsEqual(realParent, realChild)) {
        // On Windows, case differences on drive roots are normalized via startsWith below when roots match case-insensitively.
        val parentRoot = realParent.root?.toString()
        val childRoot = realChild.root?.toString()
        if (parentRoot == null || childRoot == null || !parentRoot.equals(childRoot, ignoreCase = isWindowsOs())) {
            return false
        }
    }
    if (realChild.nameCount < realParent.nameCount) return false
    val ignoreCase = isWindowsOs()
    for (index in 0 until realParent.nameCount) {
        val parentSeg = realParent.getName(index).toString()
        val childSeg = realChild.getName(index).toString()
        if (!parentSeg.equals(childSeg, ignoreCase = ignoreCase)) {
            return false
        }
    }
    return true
}

internal sealed interface BoundFileResult {
    data object Missing : BoundFileResult
    data object Directory : BoundFileResult
    data class Allowed(val displayPath: Path, val realPath: Path) : BoundFileResult
    data class OutOfBounds(val path: Path, val message: String) : BoundFileResult
    data class Unreadable(val path: Path, val message: String) : BoundFileResult
}

internal fun resolveExistingFileBounded(
    candidate: Path,
    allowedRoot: Path?,
): BoundFileResult {
    if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
        return BoundFileResult.Missing
    }
    if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
        return BoundFileResult.Directory
    }
    val realTarget = try {
        candidate.toRealPath()
    } catch (error: IOException) {
        return BoundFileResult.Unreadable(
            path = candidate,
            message = "Could not resolve resource '$candidate': ${error.message ?: "I/O error"}.",
        )
    }
    if (allowedRoot != null && !isPathWithin(allowedRoot, realTarget)) {
        return BoundFileResult.OutOfBounds(
            path = candidate,
            message = "Resource path escapes allowed root: $candidate -> $realTarget.",
        )
    }
    if (Files.isDirectory(realTarget)) {
        return BoundFileResult.Directory
    }
    if (!Files.isRegularFile(realTarget)) {
        return BoundFileResult.Unreadable(
            path = candidate,
            message = "Resource path is not a regular file: $candidate.",
        )
    }
    return BoundFileResult.Allowed(displayPath = candidate, realPath = realTarget)
}

internal fun readUtf8Strict(path: Path): String {
    val bytes = Files.readAllBytes(path)
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val decoded = try {
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: CharacterCodingException) {
        throw IOException("Invalid UTF-8 content in '$path'.", error)
    }
    return stripUtf8Bom(decoded)
}

internal data class GitPaths(
    val repoDir: Path,
    val commonGitDir: Path,
)

internal fun findGitRepoRoot(startDir: Path, stopAtRoot: Path? = null): Path? {
    var current: Path? = canonicalizeOrNormalize(startDir)
    val realStop = stopAtRoot?.let(::canonicalizeOrNormalize)
    while (current != null) {
        if (Files.exists(current.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            return current
        }
        if (realStop != null && pathsEqual(current, realStop)) {
            return null
        }
        current = current.parent
    }
    return null
}

internal fun findGitPaths(cwd: Path): GitPaths? {
    var current: Path? = canonicalizeOrNormalize(cwd)
    while (current != null) {
        val gitEntry = current.resolve(".git")
        if (Files.exists(gitEntry, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (Files.isRegularFile(gitEntry)) {
                    val content = readUtf8Strict(gitEntry).trim()
                    if (content.startsWith("gitdir:")) {
                        val rawGitDir = content.removePrefix("gitdir:").trim()
                        val gitDir = canonicalizeOrNormalize(current.resolve(rawGitDir))
                        if (!Files.exists(gitDir.resolve("HEAD"))) return null
                        val commonDirFile = gitDir.resolve("commondir")
                        val commonGitDir = if (Files.exists(commonDirFile)) {
                            canonicalizeOrNormalize(gitDir.resolve(readUtf8Strict(commonDirFile).trim()))
                        } else {
                            gitDir
                        }
                        return GitPaths(repoDir = current, commonGitDir = commonGitDir)
                    }
                } else if (Files.isDirectory(gitEntry)) {
                    if (!Files.exists(gitEntry.resolve("HEAD"))) return null
                    return GitPaths(repoDir = current, commonGitDir = canonicalizeOrNormalize(gitEntry))
                }
            } catch (_: IOException) {
                return null
            }
        }
        current = current.parent
    }
    return null
}
