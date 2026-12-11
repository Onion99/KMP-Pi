package pi.resources

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import pi.ai.hasValidJsonLiterals

private val TRUST_REQUIRING_PI_ENTRIES: List<Pair<String, TrustRequiringResourceKind>> = listOf(
    "settings.json" to TrustRequiringResourceKind.SETTINGS,
    "mcp.json" to TrustRequiringResourceKind.MCP,
    "extensions" to TrustRequiringResourceKind.EXTENSIONS,
    "skills" to TrustRequiringResourceKind.SKILLS,
    "prompts" to TrustRequiringResourceKind.PROMPTS,
    "themes" to TrustRequiringResourceKind.THEMES,
    "SYSTEM.md" to TrustRequiringResourceKind.SYSTEM_PROMPT,
    "APPEND_SYSTEM.md" to TrustRequiringResourceKind.APPEND_SYSTEM_PROMPT,
)

/**
 * JVM implementation of [ProjectTrustStore] persisted at `<agentDir>/trust.json`.
 *
 * Uses a sibling lock file plus an in-process lock guard and commits updates atomically
 * via a same-directory temporary file.
 */
class JvmProjectTrustStore(
    agentDir: Path,
) : ProjectTrustStore {
    private val resolvedAgentDir: Path = canonicalizeOrNormalize(agentDir)
    val trustFilePath: Path = resolvedAgentDir.resolve("trust.json")
    private val lockFilePath: Path = resolvedAgentDir.resolve("trust.json.lock")

    private val json = Json { prettyPrint = true }

    override suspend fun getEntry(cwd: String): TrustDecisionEntry? {
        val targetPath = canonicalizeOrNormalize(Path.of(cwd))
        return withContext(Dispatchers.IO) {
            if (!Files.exists(resolvedAgentDir)) {
                return@withContext null
            }
            if (!Files.exists(trustFilePath, LinkOption.NOFOLLOW_LINKS)) {
                return@withContext null
            }
            withTrustLock(createDirectory = false) {
                val entries = readTrustEntries()
                findNearestEntry(entries, targetPath)
            }
        }
    }

    override suspend fun setMany(updates: List<TrustUpdate>) {
        if (updates.isEmpty()) return
        withContext(Dispatchers.IO) {
            withTrustLock(createDirectory = true) {
                val entries = readTrustEntries().toMutableMap()
                for ((rawPath, decision) in updates) {
                    val canonical = canonicalizeOrNormalize(Path.of(rawPath))
                    val matchingKeys = entries.keys.filter { pathsEqual(Path.of(it), canonical) }
                    for (key in matchingKeys) {
                        entries.remove(key)
                    }
                    if (decision != null) {
                        entries[canonical.toString()] = decision
                    }
                }
                writeTrustEntries(entries)
            }
        }
    }

    private suspend fun <T> withTrustLock(createDirectory: Boolean, action: () -> T): T {
        if (createDirectory) {
            try {
                Files.createDirectories(resolvedAgentDir)
            } catch (error: IOException) {
                throw ProjectTrustException(
                    ProjectTrustException.Code.IO,
                    "Failed to create trust directory '$resolvedAgentDir': ${error.message}",
                    error,
                )
            }
        }
        val lockKey = pathComparisonKey(lockFilePath)
        val maxAttempts = 15
        for (attempt in 1..maxAttempts) {
            if (activeLocks.add(lockKey)) {
                try {
                    FileChannel.open(lockFilePath, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                        val lock = try {
                            channel.tryLock()
                        } catch (_: OverlappingFileLockException) {
                            null
                        }
                        if (lock != null) {
                            return lock.use { action() }
                        }
                    }
                } catch (error: IOException) {
                    throw ProjectTrustException(
                        ProjectTrustException.Code.IO,
                        "Failed to lock trust store '$lockFilePath': ${error.message}",
                        error,
                    )
                } finally {
                    activeLocks.remove(lockKey)
                }
            }
            if (attempt < maxAttempts) {
                delay(20L)
            }
        }
        throw ProjectTrustException(
            ProjectTrustException.Code.LOCK_CONFLICT,
            "Another operation holds the trust store lock '$lockFilePath'.",
        )
    }

    private fun readTrustEntries(): Map<String, Boolean> {
        if (!Files.exists(trustFilePath, LinkOption.NOFOLLOW_LINKS)) {
            return emptyMap()
        }
        if (Files.isDirectory(trustFilePath)) {
            throw ProjectTrustException(
                ProjectTrustException.Code.INVALID_STORE,
                "Invalid trust store '$trustFilePath': expected a regular file.",
            )
        }
        val raw = try {
            readUtf8Strict(trustFilePath)
        } catch (error: IOException) {
            throw ProjectTrustException(
                ProjectTrustException.Code.IO,
                "Failed to read trust store '$trustFilePath': ${error.message}",
                error,
            )
        }
        val parsed = try {
            json.parseToJsonElement(raw)
        } catch (error: Exception) {
            throw ProjectTrustException(
                ProjectTrustException.Code.INVALID_STORE,
                "Failed to parse trust store '$trustFilePath': ${error.message}",
                error,
            )
        }
        if (parsed !is JsonObject || !parsed.hasValidJsonLiterals()) {
            throw ProjectTrustException(
                ProjectTrustException.Code.INVALID_STORE,
                "Invalid trust store '$trustFilePath': expected a strict JSON object.",
            )
        }
        val entries = linkedMapOf<String, Boolean>()
        for ((key, value) in parsed) {
            when {
                value is JsonNull -> Unit
                value is JsonPrimitive && !value.isString && value.booleanOrNull != null ->
                    entries[key] = value.booleanOrNull!!
                else -> throw ProjectTrustException(
                    ProjectTrustException.Code.INVALID_STORE,
                    "Invalid trust store '$trustFilePath': value for '$key' must be true, false, or null.",
                )
            }
        }
        return entries
    }

    private fun writeTrustEntries(entries: Map<String, Boolean>) {
        val sorted = linkedMapOf<String, JsonPrimitive>()
        for (key in entries.keys.sorted()) {
            sorted[key] = JsonPrimitive(entries.getValue(key))
        }
        val payload = json.encodeToString(JsonObject.serializer(), JsonObject(sorted)) + "\n"
        writeTempAndCommit(payload.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeTempAndCommit(bytes: ByteArray) {
        val tempFile = try {
            Files.createTempFile(resolvedAgentDir, "trust-", ".tmp")
        } catch (error: IOException) {
            throw ProjectTrustException(
                ProjectTrustException.Code.IO,
                "Failed to create temporary trust store file: ${error.message}",
                error,
            )
        }
        try {
            FileChannel.open(tempFile, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) {
                        throw IOException("Trust store write made no progress.")
                    }
                }
                channel.force(true)
            }
            try {
                Files.move(tempFile, trustFilePath, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, trustFilePath, REPLACE_EXISTING)
            }
        } catch (error: IOException) {
            throw ProjectTrustException(
                ProjectTrustException.Code.IO,
                "Failed to write trust store '$trustFilePath': ${error.message}",
                error,
            )
        } finally {
            try {
                Files.deleteIfExists(tempFile)
            } catch (_: IOException) {
                // Best-effort cleanup.
            }
        }
    }

    private fun findNearestEntry(entries: Map<String, Boolean>, target: Path): TrustDecisionEntry? {
        var current: Path? = target
        while (current != null) {
            for ((key, decision) in entries) {
                if (pathsEqual(Path.of(key), current)) {
                    return TrustDecisionEntry(key, decision)
                }
            }
            current = current.parent
        }
        return null
    }

    private companion object {
        val activeLocks: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}

/**
 * Detects project-local resources under [cwd]`.pi/` or `.agents/skills` (between [cwd] and
 * [workspaceRoot], or filesystem root if [workspaceRoot] is null) while ignoring the user's
 * `~/.agents/skills` directory.
 */
fun detectTrustRequiringProjectResources(
    cwd: Path,
    workspaceRoot: Path? = null,
    userHome: Path = defaultUserHomePath(),
): List<TrustRequiringResourceKind> {
    val realCwd = canonicalizeOrNormalize(cwd)
    val realRoot = workspaceRoot?.let(::canonicalizeOrNormalize)
    val userAgentsSkillsDir = canonicalizeOrNormalize(userHome).resolve(".agents").resolve("skills")
    val detected = linkedSetOf<TrustRequiringResourceKind>()

    val piDir = realCwd.resolve(".pi")
    for ((entryName, kind) in TRUST_REQUIRING_PI_ENTRIES) {
        val candidate = piDir.resolve(entryName)
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) || Files.exists(candidate)) {
            detected += kind
        }
    }

    var current: Path? = realCwd
    while (current != null) {
        val agentsSkillsDir = current.resolve(".agents").resolve("skills")
        if (!pathsEqual(agentsSkillsDir, userAgentsSkillsDir) &&
            (Files.exists(agentsSkillsDir, LinkOption.NOFOLLOW_LINKS) || Files.exists(agentsSkillsDir))
        ) {
            detected += TrustRequiringResourceKind.PROJECT_AGENTS_SKILLS
            break
        }
        if (realRoot != null && pathsEqual(current, realRoot)) {
            break
        }
        current = current.parent
    }

    return detected.toList()
}
