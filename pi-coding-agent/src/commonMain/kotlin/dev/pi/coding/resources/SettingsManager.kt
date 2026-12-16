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
)

/**
 * Loads and merges global (`~/.pi/agent/settings.json`) and project (`<cwd>/.pi/settings.json`) settings.
 */
public class SettingsManager private constructor(
    private var settings: PiSettings,
    private val globalPath: String?,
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

    public fun setCompactionEnabled(enabled: Boolean) {
        settings = settings.copy(compaction = settings.compaction.copy(enabled = enabled))
    }

    public fun setRetryEnabled(enabled: Boolean) {
        settings = settings.copy(retry = settings.retry.copy(enabled = enabled))
    }

    public fun setSteeringMode(mode: QueueMode) {
        settings = settings.copy(steeringMode = mode)
    }

    public fun setFollowUpMode(mode: QueueMode) {
        settings = settings.copy(followUpMode = mode)
    }

    public fun saveGlobal() {
        val path = globalPath ?: return
        fs.writeText(path, PiAiJson.encodeToString(settings))
    }

    public companion object {
        public fun inMemory(initial: PiSettings = PiSettings(), fs: FileSystem = defaultFileSystem()): SettingsManager =
            SettingsManager(initial, null, fs)

        public fun load(
            cwd: String,
            agentDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
        ): SettingsManager {
            val resolvedAgentDir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
            val globalFile = fs.resolve(resolvedAgentDir, "settings.json")
            val projectFile = fs.resolve(cwd, ".pi/settings.json")
            val global = readSettingsFile(globalFile, fs)
            val project = readSettingsFile(projectFile, fs)
            val merged = mergeSettings(global, project)
            return SettingsManager(merged, globalFile, fs)
        }

        private fun readSettingsFile(path: String, fs: FileSystem): PiSettings? {
            if (!fs.exists(path) || !fs.isFile(path)) return null
            return runCatching {
                PiAiJson.decodeFromString(PiSettings.serializer(), fs.readText(path))
            }.getOrNull()
        }

        private fun mergeSettings(base: PiSettings?, override: PiSettings?): PiSettings {
            if (base == null && override == null) return PiSettings()
            if (base == null) return override!!
            if (override == null) return base
            return PiSettings(
                defaultProvider = override.defaultProvider ?: base.defaultProvider,
                defaultModel = override.defaultModel ?: base.defaultModel,
                defaultThinkingLevel = if (override.defaultThinkingLevel != ThinkingLevel.OFF) {
                    override.defaultThinkingLevel
                } else {
                    base.defaultThinkingLevel
                },
                steeringMode = override.steeringMode,
                followUpMode = override.followUpMode,
                compaction = override.compaction,
                retry = override.retry,
                enabledTools = override.enabledTools ?: base.enabledTools,
            )
        }
    }
}
