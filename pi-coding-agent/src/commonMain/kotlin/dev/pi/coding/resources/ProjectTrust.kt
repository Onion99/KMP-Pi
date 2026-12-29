package dev.pi.coding.resources

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.coding.mcp.McpConfigLoader
import dev.pi.coding.platform.FileStamp
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.isWindowsPlatform
import dev.pi.coding.platform.positionedFiles
import dev.pi.coding.platform.resolveAgentDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

public enum class TrustStatus {
    TRUSTED,
    UNTRUSTED,
    UNDECIDED,
}

@Serializable
private data class PersistedTrustFile(
    val trusted: List<String> = emptyList(),
    val untrusted: List<String> = emptyList(),
)

/**
 * Persists per-project trust decisions in `<agentDir>/trust.json` so untrusted repositories
 * cannot execute project-local `.pi/mcp.json`, `.pi/models.json`, or `.pi/settings.json` automatically.
 *
 * Uses nearest-ancestor matching (most specific absolute directory wins, fail-closed on ties).
 */
public class ProjectTrustStore(
    agentDir: String? = null,
    private val fs: FileSystem = defaultFileSystem(),
    private val caseInsensitivePaths: Boolean = isWindowsPlatform(),
) {
    private data class CachedTrustIndex(
        val data: PersistedTrustFile,
        val trustedKeys: List<String>,
        val untrustedKeys: List<String>,
    )

    private val cacheLock: PiLock = createPiLock()
    private var cachedIndex: CachedTrustIndex? = null
    private var cachedStamp: FileStamp? = null

    public val trustFilePath: String = run {
        val dir = resolveAgentDir(agentDir, fs)
        fs.resolve(dir, "trust.json")
    }

    public fun getStatus(cwd: String): TrustStatus {
        val target = canonicalKey(cwd) ?: return TrustStatus.UNDECIDED
        val idx = readTrustIndex()
        var bestTrustedLen = -1
        for (key in idx.trustedKeys) {
            if (isAncestorOrSame(key, target) && key.length > bestTrustedLen) {
                bestTrustedLen = key.length
            }
        }
        var bestUntrustedLen = -1
        for (key in idx.untrustedKeys) {
            if (isAncestorOrSame(key, target) && key.length > bestUntrustedLen) {
                bestUntrustedLen = key.length
            }
        }
        return when {
            bestTrustedLen < 0 && bestUntrustedLen < 0 -> TrustStatus.UNDECIDED
            bestUntrustedLen >= bestTrustedLen -> TrustStatus.UNTRUSTED
            else -> TrustStatus.TRUSTED
        }
    }

    public fun isTrusted(cwd: String): Boolean = getStatus(cwd) == TrustStatus.TRUSTED

    public fun trust(cwd: String) {
        val norm = fs.realPath(cwd)
        val key = canonicalKey(norm) ?: throw IllegalArgumentException("Refusing to trust non-absolute path: '$cwd'")
        cacheLock.withLock {
            val current = readFileStrict()
            val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key } + norm
            val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key }
            writeFileLocked(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
        }
    }

    public fun untrust(cwd: String) {
        val norm = fs.realPath(cwd)
        val key = canonicalKey(norm) ?: throw IllegalArgumentException("Refusing to untrust non-absolute path: '$cwd'")
        cacheLock.withLock {
            val current = readFileStrict()
            val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key }
            val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key } + norm
            writeFileLocked(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
        }
    }

    public fun reset(cwd: String) {
        val key = canonicalKey(cwd) ?: return
        cacheLock.withLock {
            val current = readFileStrict()
            val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key }
            val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key }
            writeFileLocked(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
        }
    }

    private fun buildTrustIndex(data: PersistedTrustFile): CachedTrustIndex = CachedTrustIndex(
        data = data,
        trustedKeys = data.trusted.mapNotNull { canonicalKey(it) },
        untrustedKeys = data.untrusted.mapNotNull { canonicalKey(it) },
    )

    private fun readTrustIndex(): CachedTrustIndex = cacheLock.withLock {
        val exists = fs.exists(trustFilePath) && fs.isFile(trustFilePath)
        if (!exists) {
            cachedIndex = null
            cachedStamp = null
            return@withLock CachedTrustIndex(PersistedTrustFile(), emptyList(), emptyList())
        }
        val stamp = runCatching { fs.positionedFiles()?.stamp(trustFilePath) }.getOrNull()
        val existing = cachedIndex
        if (existing != null && stamp != null && stamp == cachedStamp) {
            return@withLock existing
        }
        val text = runCatching { fs.readText(trustFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        val parsed = if (text.isEmpty()) {
            PersistedTrustFile()
        } else {
            runCatching { PiAiJson.decodeFromString(PersistedTrustFile.serializer(), text) }
                .getOrDefault(PersistedTrustFile())
        }
        val built = buildTrustIndex(parsed)
        if (stamp != null) {
            cachedIndex = built
            cachedStamp = stamp
        } else {
            cachedIndex = null
            cachedStamp = null
        }
        built
    }

    private fun readFileStrict(): PersistedTrustFile {
        if (!fs.exists(trustFilePath) || !fs.isFile(trustFilePath)) return PersistedTrustFile()
        val text = fs.readText(trustFilePath).removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return PersistedTrustFile()
        return try {
            PiAiJson.decodeFromString(PersistedTrustFile.serializer(), text)
        } catch (e: Throwable) {
            throw IllegalStateException("Refusing to overwrite malformed trust file $trustFilePath: ${e.message}", e)
        }
    }

    private fun writeFileLocked(data: PersistedTrustFile) {
        val json = PiAiJson.encodeToString(PersistedTrustFile.serializer(), data) + "\n"
        fs.writePrivateText(trustFilePath, json)
        val stamp = runCatching { fs.positionedFiles()?.stamp(trustFilePath) }.getOrNull()
        if (stamp != null) {
            cachedIndex = buildTrustIndex(data)
            cachedStamp = stamp
        } else {
            cachedIndex = null
            cachedStamp = null
        }
    }

    private fun canonicalKey(rawPath: String): String? {
        if (rawPath.isBlank()) return null
        val rawNorm = rawPath.trim().replace('\\', '/')
        if (!isAbsoluteNormalized(rawNorm)) return null
        val norm = fs.realPath(rawPath).replace('\\', '/')
        if (!isAbsoluteNormalized(norm)) return null
        val trimmed = when {
            norm == "/" -> "/"
            norm.length == 3 && norm[1] == ':' && norm[2] == '/' -> norm
            else -> norm.trimEnd('/')
        }
        if (trimmed.isEmpty()) return null
        return if (caseInsensitivePaths) trimmed.lowercase() else trimmed
    }

    private fun isAbsoluteNormalized(path: String): Boolean =
        path.startsWith("/") ||
            (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] == '/')

    private fun isAncestorOrSame(ancestorKey: String, targetKey: String): Boolean {
        if (ancestorKey == targetKey) return true
        if (ancestorKey == "/") return targetKey.startsWith("/")
        if (ancestorKey.endsWith("/")) return targetKey.startsWith(ancestorKey)
        return targetKey.startsWith("$ancestorKey/")
    }

    public companion object {
        /**
         * Returns true when `<cwd>/.pi/mcp.json` exists and declares at least one MCP server entry.
         */
        public fun hasProjectMcpConfig(cwd: String, fs: FileSystem = defaultFileSystem()): Boolean {
            val path = McpConfigLoader.projectConfigPath(cwd, fs)
            if (!fs.exists(path) || !fs.isFile(path)) return false
            val text = runCatching { fs.readText(path).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
            if (text.isEmpty()) return false
            val obj = runCatching { PiAiJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
            val servers = obj["mcpServers"] as? JsonObject ?: return false
            return servers.isNotEmpty()
        }

        /**
         * Returns true when `<cwd>/.pi/loops` contains any JSON loop plan definition.
         */
        public fun hasProjectLoopConfig(cwd: String, fs: FileSystem = defaultFileSystem()): Boolean {
            val loopsDir = fs.resolve(cwd, ".pi/loops")
            if (!fs.exists(loopsDir) || !fs.isDirectory(loopsDir)) return false
            return runCatching {
                fs.listDir(loopsDir).any { !it.isDirectory && it.name.endsWith(".json", ignoreCase = true) }
            }.getOrDefault(false)
        }

        /**
         * Returns true when `<cwd>/.pi/agents` contains any Markdown role card definition.
         */
        public fun hasProjectAgentRoles(cwd: String, fs: FileSystem = defaultFileSystem()): Boolean {
            val agentsDir = fs.resolve(cwd, ".pi/agents")
            if (!fs.exists(agentsDir) || !fs.isDirectory(agentsDir)) return false
            return runCatching {
                fs.listDir(agentsDir).any { !it.isDirectory && it.name.endsWith(".md", ignoreCase = true) }
            }.getOrDefault(false)
        }

        /**
         * Lists project-local `.pi/` config files present in [cwd] that require workspace trust.
         */
        public fun detectProjectConfigFiles(cwd: String, fs: FileSystem = defaultFileSystem()): List<String> = buildList {
            if (hasProjectMcpConfig(cwd, fs)) add(".pi/mcp.json")
            val modelsPath = ModelsConfigLoader.projectConfigPath(cwd, fs)
            if (fs.exists(modelsPath) && fs.isFile(modelsPath)) add(".pi/models.json")
            val settingsPath = fs.resolve(cwd, ".pi/settings.json")
            if (fs.exists(settingsPath) && fs.isFile(settingsPath)) add(".pi/settings.json")
            if (hasProjectLoopConfig(cwd, fs)) add(".pi/loops/*.json")
            if (hasProjectAgentRoles(cwd, fs)) add(".pi/agents/*.md")
        }
    }
}
