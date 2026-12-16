package dev.pi.coding.resources

import dev.pi.ai.model.PiAiJson
import dev.pi.coding.mcp.McpConfigLoader
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.isWindowsPlatform
import dev.pi.coding.platform.userHomeDir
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
 * cannot execute project-local `.pi/mcp.json` commands automatically.
 *
 * Uses nearest-ancestor matching (most specific directory wins, fail-closed on ties).
 */
public class ProjectTrustStore(
    agentDir: String? = null,
    private val fs: FileSystem = defaultFileSystem(),
    private val caseInsensitivePaths: Boolean = isWindowsPlatform(),
) {
    public val trustFilePath: String = run {
        val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
        fs.resolve(dir, "trust.json")
    }

    public fun getStatus(cwd: String): TrustStatus {
        val target = canonicalKey(cwd)
        val data = readFile()
        var bestTrustedLen = -1
        for (entry in data.trusted) {
            val key = canonicalKey(entry)
            if (isAncestorOrSame(key, target) && key.length > bestTrustedLen) {
                bestTrustedLen = key.length
            }
        }
        var bestUntrustedLen = -1
        for (entry in data.untrusted) {
            val key = canonicalKey(entry)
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
        val norm = fs.normalize(cwd)
        val key = canonicalKey(norm)
        val current = readFile()
        val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key } + norm
        val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key }
        writeFile(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
    }

    public fun untrust(cwd: String) {
        val norm = fs.normalize(cwd)
        val key = canonicalKey(norm)
        val current = readFile()
        val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key }
        val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key } + norm
        writeFile(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
    }

    public fun reset(cwd: String) {
        val key = canonicalKey(cwd)
        val current = readFile()
        val nextTrusted = current.trusted.filterNot { canonicalKey(it) == key }
        val nextUntrusted = current.untrusted.filterNot { canonicalKey(it) == key }
        writeFile(PersistedTrustFile(trusted = nextTrusted, untrusted = nextUntrusted))
    }

    private fun readFile(): PersistedTrustFile {
        if (!fs.exists(trustFilePath) || !fs.isFile(trustFilePath)) return PersistedTrustFile()
        val text = runCatching { fs.readText(trustFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return PersistedTrustFile()
        return runCatching { PiAiJson.decodeFromString(PersistedTrustFile.serializer(), text) }
            .getOrDefault(PersistedTrustFile())
    }

    private fun writeFile(data: PersistedTrustFile) {
        val json = PiAiJson.encodeToString(PersistedTrustFile.serializer(), data) + "\n"
        fs.writePrivateText(trustFilePath, json)
    }

    private fun canonicalKey(rawPath: String): String {
        val norm = fs.normalize(rawPath).replace('\\', '/')
        val trimmed = when {
            norm == "/" -> "/"
            norm.length == 3 && norm[1] == ':' && norm[2] == '/' -> norm
            else -> norm.trimEnd('/')
        }
        return if (caseInsensitivePaths) trimmed.lowercase() else trimmed
    }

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
    }
}
