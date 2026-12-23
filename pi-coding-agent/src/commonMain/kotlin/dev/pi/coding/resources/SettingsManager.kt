package dev.pi.coding.resources

import dev.pi.agent.QueueMode
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.coding.compaction.CompactionSettings
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
public data class RetrySettings(
    val enabled: Boolean = true,
    val maxRetries: Int = 3,
    val baseDelayMs: Long = 2000L,
    val maxDelayMs: Long = 60_000L,
)

@Serializable
public data class PiSettings(
    val defaultProvider: String? = null,
    val defaultModel: String? = null,
    val defaultThinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val compaction: CompactionSettings = CompactionSettings(),
    val retry: RetrySettings = RetrySettings(),
    val enabledTools: List<String>? = null,
    val theme: String? = null,
    val tuiMode: String = "fullscreen",
    val showInspector: Boolean = true,
)

/**
 * Loads and merges global (`~/.pi/agent/settings.json`) and project (`<cwd>/.pi/settings.json`) settings.
 */
public class SettingsManager private constructor(
    private var settings: PiSettings,
    private var globalSettings: PiSettings,
    private val globalPath: String?,
    private val projectPath: String?,
    private val includeProjectSettings: Boolean,
    private val fs: FileSystem,
) {
    public fun getSettings(): PiSettings = settings
    public fun getDefaultProvider(): String? = settings.defaultProvider
    public fun getDefaultModel(): String? = settings.defaultModel
    public fun getDefaultThinkingLevel(): ThinkingLevel = settings.defaultThinkingLevel
    public fun getSteeringMode(): QueueMode = settings.steeringMode
    public fun getFollowUpMode(): QueueMode = settings.followUpMode
    public fun getCompactionSettings(): CompactionSettings = settings.compaction
    public fun getRetrySettings(): RetrySettings = settings.retry
    public fun getTheme(): String? = settings.theme
    public fun getTuiMode(): String = normalizeTuiMode(settings.tuiMode)
    public fun getShowInspector(): Boolean = settings.showInspector

    public fun setTheme(theme: String?) {
        val norm = theme?.trim()?.takeIf { it.isNotEmpty() }
        settings = settings.copy(theme = norm)
        globalSettings = globalSettings.copy(theme = norm)
    }

    public fun setTuiMode(mode: String) {
        val norm = normalizeTuiMode(mode)
        settings = settings.copy(tuiMode = norm)
        globalSettings = globalSettings.copy(tuiMode = norm)
    }

    public fun setShowInspector(enabled: Boolean) {
        settings = settings.copy(showInspector = enabled)
        globalSettings = globalSettings.copy(showInspector = enabled)
    }

    public fun setDefaultModel(provider: String?, modelId: String?) {
        val normProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        val normModel = modelId?.trim()?.takeIf { it.isNotEmpty() }
        settings = settings.copy(defaultProvider = normProvider, defaultModel = normModel)
        globalSettings = globalSettings.copy(defaultProvider = normProvider, defaultModel = normModel)
    }

    public fun setDefaultThinkingLevel(level: ThinkingLevel) {
        settings = settings.copy(defaultThinkingLevel = level)
        globalSettings = globalSettings.copy(defaultThinkingLevel = level)
    }

    private fun normalizeTuiMode(raw: String?): String =
        if (raw.equals("regular", ignoreCase = true) || raw.equals("inline", ignoreCase = true)) {
            "regular"
        } else {
            "fullscreen"
        }

    public fun reload() {
        val gPath = globalPath ?: return
        val globalJson = readSettingsJson(gPath, fs)
        val projectJson = if (includeProjectSettings && projectPath != null) readSettingsJson(projectPath, fs) else null
        val globalParsed = globalJson?.let(::decodeSettings) ?: PiSettings()
        val mergedJson = when {
            globalJson != null && projectJson != null -> deepMergeJson(globalJson, projectJson)
            projectJson != null -> projectJson
            globalJson != null -> globalJson
            else -> null
        }
        val mergedParsed = mergedJson?.let(::decodeSettings) ?: globalParsed
        globalSettings = globalParsed
        settings = mergedParsed
    }

    public fun setCompactionEnabled(enabled: Boolean) {
        settings = settings.copy(compaction = settings.compaction.copy(enabled = enabled))
        globalSettings = globalSettings.copy(compaction = globalSettings.compaction.copy(enabled = enabled))
    }

    public fun setRetryEnabled(enabled: Boolean) {
        settings = settings.copy(retry = settings.retry.copy(enabled = enabled))
        globalSettings = globalSettings.copy(retry = globalSettings.retry.copy(enabled = enabled))
    }

    public fun setSteeringMode(mode: QueueMode) {
        settings = settings.copy(steeringMode = mode)
        globalSettings = globalSettings.copy(steeringMode = mode)
    }

    public fun setFollowUpMode(mode: QueueMode) {
        settings = settings.copy(followUpMode = mode)
        globalSettings = globalSettings.copy(followUpMode = mode)
    }

    public fun saveGlobal() {
        val path = globalPath ?: return
        val existing = readSettingsJson(path, fs)
        val encoded = PiAiJson.encodeToJsonElement(PiSettings.serializer(), globalSettings) as? JsonObject
            ?: return
        val merged = if (existing != null) deepMergeJson(existing, encoded) else encoded
        fs.writePrivateText(path, PiAiJson.encodeToString(JsonObject.serializer(), merged) + "\n")
    }

    public companion object {
        public fun inMemory(initial: PiSettings = PiSettings(), fs: FileSystem = defaultFileSystem()): SettingsManager =
            SettingsManager(initial, initial, null, null, false, fs)

        public fun load(
            cwd: String,
            agentDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
            includeProjectSettings: Boolean = true,
        ): SettingsManager {
            val resolvedAgentDir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
            val globalFile = fs.resolve(resolvedAgentDir, "settings.json")
            val projectFile = fs.resolve(cwd, ".pi/settings.json")
            val globalJson = readSettingsJson(globalFile, fs)
            val projectJson = if (includeProjectSettings) readSettingsJson(projectFile, fs) else null
            val globalParsed = globalJson?.let(::decodeSettings) ?: PiSettings()
            val mergedJson = when {
                globalJson != null && projectJson != null -> deepMergeJson(globalJson, projectJson)
                projectJson != null -> projectJson
                globalJson != null -> globalJson
                else -> null
            }
            val mergedParsed = mergedJson?.let(::decodeSettings) ?: globalParsed
            return SettingsManager(mergedParsed, globalParsed, globalFile, projectFile, includeProjectSettings, fs)
        }

        private fun readSettingsJson(path: String, fs: FileSystem): JsonObject? {
            if (!fs.exists(path) || !fs.isFile(path)) return null
            return runCatching {
                PiAiJson.parseToJsonElement(fs.readText(path)) as? JsonObject
            }.getOrNull()
        }

        private fun decodeSettings(obj: JsonObject): PiSettings? =
            runCatching { PiAiJson.decodeFromJsonElement(PiSettings.serializer(), obj) }.getOrNull()

        private fun deepMergeJson(base: JsonObject, override: JsonObject): JsonObject {
            val merged = LinkedHashMap<String, JsonElement>(base.size + override.size)
            for ((k, v) in base) merged[k] = v
            for ((k, v) in override) {
                val existing = merged[k]
                merged[k] = if (existing is JsonObject && v is JsonObject) {
                    deepMergeJson(existing, v)
                } else {
                    v
                }
            }
            return JsonObject(merged)
        }
    }
}
