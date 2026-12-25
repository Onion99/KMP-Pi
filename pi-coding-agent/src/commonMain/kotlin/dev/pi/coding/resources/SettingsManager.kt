package dev.pi.coding.resources

import dev.pi.agent.QueueMode
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.coding.compaction.CompactionSettings
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
public data class RetrySettings(
    val enabled: Boolean = true,
    val maxRetries: Int = 3,
    val baseDelayMs: Long = 2000L,
    val maxDelayMs: Long = 60_000L,
) {
    internal fun sanitized(): RetrySettings {
        val safeMaxRetries = maxRetries.coerceIn(0, 20)
        val safeBase = baseDelayMs.coerceIn(0L, 300_000L)
        val safeMax = maxDelayMs.coerceIn(safeBase, 600_000L)
        return if (safeMaxRetries == maxRetries && safeBase == baseDelayMs && safeMax == maxDelayMs) {
            this
        } else {
            copy(maxRetries = safeMaxRetries, baseDelayMs = safeBase, maxDelayMs = safeMax)
        }
    }
}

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
    val showThinking: Boolean = true,
    val expandTools: Boolean = false,
    val hardwareCursor: Boolean = false,
    val inputFeedback: String = "full",
) {
    internal fun sanitized(): PiSettings {
        val cleanRetry = retry.sanitized()
        val cleanFeedback = normalizeInputFeedbackValue(inputFeedback)
        return if (cleanRetry === retry && cleanFeedback == inputFeedback) {
            this
        } else {
            copy(retry = cleanRetry, inputFeedback = cleanFeedback)
        }
    }
}

internal fun normalizeInputFeedbackValue(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "off", "none", "false", "0" -> "off"
    "subtle", "low", "reduced" -> "subtle"
    else -> "full"
}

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
    private val clearedGlobalKeys = LinkedHashSet<String>()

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
    public fun getShowThinking(): Boolean = settings.showThinking
    public fun getExpandTools(): Boolean = settings.expandTools
    public fun getHardwareCursor(): Boolean = settings.hardwareCursor
    public fun getInputFeedback(): String = normalizeInputFeedbackValue(settings.inputFeedback)

    public fun setTheme(theme: String?) {
        val norm = theme?.trim()?.takeIf { it.isNotEmpty() }
        settings = settings.copy(theme = norm)
        globalSettings = globalSettings.copy(theme = norm)
        if (norm == null) clearedGlobalKeys.add("theme") else clearedGlobalKeys.remove("theme")
    }

    /**
     * Applies a session-only theme override (e.g. from CLI `--theme`) without mutating persisted [globalSettings].
     */
    public fun setEphemeralTheme(theme: String?) {
        val norm = theme?.trim()?.takeIf { it.isNotEmpty() }
        settings = settings.copy(theme = norm)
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

    public fun setShowThinking(enabled: Boolean) {
        settings = settings.copy(showThinking = enabled)
        globalSettings = globalSettings.copy(showThinking = enabled)
    }

    public fun setExpandTools(enabled: Boolean) {
        settings = settings.copy(expandTools = enabled)
        globalSettings = globalSettings.copy(expandTools = enabled)
    }

    public fun setHardwareCursor(enabled: Boolean) {
        settings = settings.copy(hardwareCursor = enabled)
        globalSettings = globalSettings.copy(hardwareCursor = enabled)
    }

    public fun setInputFeedback(mode: String) {
        val norm = normalizeInputFeedbackValue(mode)
        settings = settings.copy(inputFeedback = norm)
        globalSettings = globalSettings.copy(inputFeedback = norm)
    }

    public fun setDefaultModel(provider: String?, modelId: String?) {
        val normProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        val normModel = modelId?.trim()?.takeIf { it.isNotEmpty() }
        settings = settings.copy(defaultProvider = normProvider, defaultModel = normModel)
        globalSettings = globalSettings.copy(defaultProvider = normProvider, defaultModel = normModel)
        if (normProvider == null) clearedGlobalKeys.add("defaultProvider") else clearedGlobalKeys.remove("defaultProvider")
        if (normModel == null) clearedGlobalKeys.add("defaultModel") else clearedGlobalKeys.remove("defaultModel")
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
        clearedGlobalKeys.clear()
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
        val existing = readSettingsJsonStrict(path, fs)
        val encoded = PiAiJson.encodeToJsonElement(PiSettings.serializer(), globalSettings) as? JsonObject
            ?: return
        val base = if (existing != null && clearedGlobalKeys.isNotEmpty()) {
            JsonObject(existing.filterKeys { it !in clearedGlobalKeys })
        } else {
            existing
        }
        val merged = if (base != null) deepMergeJson(base, encoded) else encoded
        fs.writePrivateText(path, PiAiJson.encodeToString(JsonObject.serializer(), merged) + "\n")
        clearedGlobalKeys.clear()
    }

    public companion object {
        public fun inMemory(initial: PiSettings = PiSettings(), fs: FileSystem = defaultFileSystem()): SettingsManager =
            SettingsManager(initial.sanitized(), initial.sanitized(), null, null, false, fs)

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
                val text = fs.readText(path).removePrefix("\uFEFF").trim()
                if (text.isEmpty()) null else PiAiJson.parseToJsonElement(text) as? JsonObject
            }.getOrNull()
        }

        private fun readSettingsJsonStrict(path: String, fs: FileSystem): JsonObject? {
            if (!fs.exists(path) || !fs.isFile(path)) return null
            val text = fs.readText(path).removePrefix("\uFEFF").trim()
            if (text.isEmpty()) return null
            val parsed = try {
                PiAiJson.parseToJsonElement(text) as? JsonObject
            } catch (e: Throwable) {
                throw IllegalStateException("Refusing to overwrite malformed settings file $path: ${e.message}", e)
            }
            return parsed ?: throw IllegalStateException("Refusing to overwrite non-object settings file $path")
        }

        private fun decodeSettings(obj: JsonObject): PiSettings? =
            runCatching { PiAiJson.decodeFromJsonElement(PiSettings.serializer(), obj).sanitized() }.getOrNull()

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
