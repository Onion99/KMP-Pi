package dev.pik.coding.resources

import dev.pik.agent.QueueMode
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.getEnv
import kotlin.concurrent.Volatile
import dev.pik.coding.compaction.CompactionSettings
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.coding.i18n.LANGUAGE_AUTO
import dev.pik.coding.i18n.normalizeLanguageSetting
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.ioDispatcher
import dev.pik.coding.platform.resolveAgentDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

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
public data class PikSettings(
    val defaultProvider: String? = null,
    val defaultModel: String? = null,
    val defaultThinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val compaction: CompactionSettings = CompactionSettings(),
    val retry: RetrySettings = RetrySettings(),
    val enabledTools: List<String>? = null,
    val theme: String? = null,
    val language: String = LANGUAGE_AUTO,
    val tuiMode: String = "fullscreen",
    val showInspector: Boolean = true,
    val showThinking: Boolean = true,
    val expandTools: Boolean = false,
    val hardwareCursor: Boolean = false,
    val inputFeedback: String = "full",
    val loopDebugSessionParams: Boolean = false,
    val loopLastTemplate: String? = null,
    val cliBackends: CliBackendsSettings = CliBackendsSettings(),
) {
    internal fun sanitized(): PikSettings {
        val cleanRetry = retry.sanitized()
        val cleanLanguage = normalizeLanguageSetting(language)
        val cleanFeedback = normalizeInputFeedbackValue(inputFeedback)
        val cleanLastLoopTemplate = loopLastTemplate?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCli = cliBackends.sanitized()
        return if (
            cleanRetry === retry &&
            cleanLanguage == language &&
            cleanFeedback == inputFeedback &&
            cleanLastLoopTemplate == loopLastTemplate &&
            cleanCli == cliBackends
        ) {
            this
        } else {
            copy(
                retry = cleanRetry,
                language = cleanLanguage,
                inputFeedback = cleanFeedback,
                loopLastTemplate = cleanLastLoopTemplate,
                cliBackends = cleanCli,
            )
        }
    }
}

internal fun normalizeInputFeedbackValue(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "off", "none", "false", "0" -> "off"
    "subtle", "low", "reduced" -> "subtle"
    else -> "full"
}

/**
 * Loads and merges global (`~/.pik/agent/settings.json`) and project (`<cwd>/.pik/settings.json`) settings.
 */
public class SettingsManager private constructor(
    @Volatile
    private var settings: PikSettings,
    private var globalSettings: PikSettings,
    private val globalPath: String?,
    private val projectPath: String?,
    private val includeProjectSettings: Boolean,
    private val fs: FileSystem,
    initialLoadWarnings: List<String> = emptyList(),
) {
    private val lock: PikLock = createPikLock()
    private val ioLock: PikLock = createPikLock()
    private val clearedGlobalKeys = LinkedHashSet<String>()
    @Volatile
    private var globalWriteGen: Long = 0L
    @Volatile
    private var persistedWriteGen: Long = 0L
    @Volatile
    private var _loadWarnings: List<String> = initialLoadWarnings

    public val loadWarnings: List<String> get() = _loadWarnings
    public val globalSettingsPath: String? get() = globalPath

    /** Returns `true` when in-memory [globalSettings] has edits not yet persisted by [saveGlobal]. */
    public fun hasPendingGlobalChanges(): Boolean =
        globalPath != null && globalWriteGen != persistedWriteGen

    public fun getSettings(): PikSettings = settings
    public fun getDefaultProvider(): String? = settings.defaultProvider
    public fun getDefaultModel(): String? = settings.defaultModel
    public fun getDefaultThinkingLevel(): ThinkingLevel = settings.defaultThinkingLevel
    public fun getSteeringMode(): QueueMode = settings.steeringMode
    public fun getFollowUpMode(): QueueMode = settings.followUpMode
    public fun getCompactionSettings(): CompactionSettings = settings.compaction
    public fun getRetrySettings(): RetrySettings = settings.retry
    public fun getTheme(): String? = settings.theme
    public fun getLanguage(): String = settings.language
    public fun getTuiMode(): String = normalizeTuiMode(settings.tuiMode)
    public fun getShowInspector(): Boolean = settings.showInspector
    public fun getShowThinking(): Boolean = settings.showThinking
    public fun getExpandTools(): Boolean = settings.expandTools
    public fun getHardwareCursor(): Boolean = settings.hardwareCursor
    public fun getInputFeedback(): String = settings.inputFeedback
    public fun getLoopDebugSessionParams(): Boolean = settings.loopDebugSessionParams
    public fun getLoopLastTemplate(): String? = settings.loopLastTemplate
    public fun getCliBackendsSettings(): CliBackendsSettings = settings.cliBackends

    public fun setTheme(theme: String?) = lock.withLock {
        val norm = theme?.trim()?.takeIf { it.isNotEmpty() }
        val clearedChanged = if (norm == null) clearedGlobalKeys.add("theme") else clearedGlobalKeys.remove("theme")
        if (settings.theme == norm && globalSettings.theme == norm && !clearedChanged) return@withLock
        settings = settings.copy(theme = norm)
        if (globalSettings.theme != norm || clearedChanged) {
            globalSettings = globalSettings.copy(theme = norm)
            globalWriteGen++
        }
    }

    /**
     * Applies a session-only theme override (e.g. from CLI `--theme`) without mutating persisted [globalSettings].
     */
    public fun setEphemeralTheme(theme: String?) = lock.withLock {
        val norm = theme?.trim()?.takeIf { it.isNotEmpty() }
        if (settings.theme == norm) return@withLock
        settings = settings.copy(theme = norm)
    }

    public fun setLanguage(language: String) = lock.withLock {
        val norm = normalizeLanguageSetting(language)
        if (settings.language == norm && globalSettings.language == norm) return@withLock
        settings = settings.copy(language = norm)
        if (globalSettings.language != norm) {
            globalSettings = globalSettings.copy(language = norm)
            globalWriteGen++
        }
    }

    /**
     * Applies a session-only language override (e.g. from CLI `--lang`) without mutating persisted [globalSettings].
     */
    public fun setEphemeralLanguage(language: String) = lock.withLock {
        val norm = normalizeLanguageSetting(language)
        if (settings.language == norm) return@withLock
        settings = settings.copy(language = norm)
    }

    public fun setTuiMode(mode: String) = lock.withLock {
        val norm = normalizeTuiMode(mode)
        if (settings.tuiMode == norm && globalSettings.tuiMode == norm) return@withLock
        settings = settings.copy(tuiMode = norm)
        if (globalSettings.tuiMode != norm) {
            globalSettings = globalSettings.copy(tuiMode = norm)
            globalWriteGen++
        }
    }

    public fun setShowInspector(enabled: Boolean) = lock.withLock {
        if (settings.showInspector == enabled && globalSettings.showInspector == enabled) return@withLock
        settings = settings.copy(showInspector = enabled)
        if (globalSettings.showInspector != enabled) {
            globalSettings = globalSettings.copy(showInspector = enabled)
            globalWriteGen++
        }
    }

    public fun setShowThinking(enabled: Boolean) = lock.withLock {
        if (settings.showThinking == enabled && globalSettings.showThinking == enabled) return@withLock
        settings = settings.copy(showThinking = enabled)
        if (globalSettings.showThinking != enabled) {
            globalSettings = globalSettings.copy(showThinking = enabled)
            globalWriteGen++
        }
    }

    public fun setExpandTools(enabled: Boolean) = lock.withLock {
        if (settings.expandTools == enabled && globalSettings.expandTools == enabled) return@withLock
        settings = settings.copy(expandTools = enabled)
        if (globalSettings.expandTools != enabled) {
            globalSettings = globalSettings.copy(expandTools = enabled)
            globalWriteGen++
        }
    }

    public fun setHardwareCursor(enabled: Boolean) = lock.withLock {
        if (settings.hardwareCursor == enabled && globalSettings.hardwareCursor == enabled) return@withLock
        settings = settings.copy(hardwareCursor = enabled)
        if (globalSettings.hardwareCursor != enabled) {
            globalSettings = globalSettings.copy(hardwareCursor = enabled)
            globalWriteGen++
        }
    }

    public fun setInputFeedback(mode: String) = lock.withLock {
        val norm = normalizeInputFeedbackValue(mode)
        if (settings.inputFeedback == norm && globalSettings.inputFeedback == norm) return@withLock
        settings = settings.copy(inputFeedback = norm)
        if (globalSettings.inputFeedback != norm) {
            globalSettings = globalSettings.copy(inputFeedback = norm)
            globalWriteGen++
        }
    }

    public fun setLoopDebugSessionParams(enabled: Boolean) = lock.withLock {
        if (settings.loopDebugSessionParams == enabled && globalSettings.loopDebugSessionParams == enabled) return@withLock
        settings = settings.copy(loopDebugSessionParams = enabled)
        if (globalSettings.loopDebugSessionParams != enabled) {
            globalSettings = globalSettings.copy(loopDebugSessionParams = enabled)
            globalWriteGen++
        }
    }

    /**
     * Updates the remembered last-used loop template.
     * Returns `true` if either in-memory or global persisted state actually changed, allowing callers
     * to skip redundant `saveGlobal()` disk I/O when repeating the same template.
     */
    public fun setLoopLastTemplate(templateSpec: String?): Boolean = lock.withLock {
        val norm = templateSpec?.trim()?.takeIf { it.isNotEmpty() }
        if (settings.loopLastTemplate == norm && globalSettings.loopLastTemplate == norm) {
            return@withLock false
        }
        settings = settings.copy(loopLastTemplate = norm)
        globalSettings = globalSettings.copy(loopLastTemplate = norm)
        if (norm == null) clearedGlobalKeys.add("loopLastTemplate") else clearedGlobalKeys.remove("loopLastTemplate")
        globalWriteGen++
        true
    }

    public fun setDefaultModel(provider: String?, modelId: String?) = lock.withLock {
        val normProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        val normModel = modelId?.trim()?.takeIf { it.isNotEmpty() }
        val pClear = if (normProvider == null) clearedGlobalKeys.add("defaultProvider") else clearedGlobalKeys.remove("defaultProvider")
        val mClear = if (normModel == null) clearedGlobalKeys.add("defaultModel") else clearedGlobalKeys.remove("defaultModel")
        if (
            settings.defaultProvider == normProvider &&
            settings.defaultModel == normModel &&
            globalSettings.defaultProvider == normProvider &&
            globalSettings.defaultModel == normModel &&
            !pClear && !mClear
        ) return@withLock
        settings = settings.copy(defaultProvider = normProvider, defaultModel = normModel)
        globalSettings = globalSettings.copy(defaultProvider = normProvider, defaultModel = normModel)
        globalWriteGen++
    }

    public fun setDefaultThinkingLevel(level: ThinkingLevel) = lock.withLock {
        if (settings.defaultThinkingLevel == level && globalSettings.defaultThinkingLevel == level) return@withLock
        settings = settings.copy(defaultThinkingLevel = level)
        if (globalSettings.defaultThinkingLevel != level) {
            globalSettings = globalSettings.copy(defaultThinkingLevel = level)
            globalWriteGen++
        }
    }

    private fun normalizeTuiMode(raw: String?): String =
        if (raw.equals("regular", ignoreCase = true) || raw.equals("inline", ignoreCase = true)) {
            "regular"
        } else {
            "fullscreen"
        }

    public fun reload() = ioLock.withLock {
        val gPath = globalPath ?: return@withLock
        val warnings = mutableListOf<String>()
        val globalJson = readSettingsJson(gPath, fs, warnings)
        val projectJson = if (includeProjectSettings && projectPath != null) {
            readSettingsJson(projectPath, fs, warnings)
        } else {
            null
        }
        val globalParsed = globalJson?.let { decodeSettings(it, gPath, warnings) } ?: PikSettings()
        val sanitizedProjectJson = projectJson?.let { stripProtectedProjectSettings(it, projectPath ?: ".pik/settings.json", warnings) }
        val mergedParsed = if (sanitizedProjectJson != null && projectPath != null) {
            val mergedJson = if (globalJson != null) deepMergeJson(globalJson, sanitizedProjectJson) else sanitizedProjectJson
            val source = if (globalJson != null) "$gPath + $projectPath" else projectPath
            decodeSettings(mergedJson, source, warnings)
        } else {
            globalParsed
        }
        lock.withLock {
            globalSettings = globalParsed
            settings = mergedParsed
            _loadWarnings = warnings.distinct()
            clearedGlobalKeys.clear()
            persistedWriteGen = globalWriteGen
        }
    }

    public fun setCompactionEnabled(enabled: Boolean) = lock.withLock {
        if (settings.compaction.enabled == enabled && globalSettings.compaction.enabled == enabled) return@withLock
        settings = settings.copy(compaction = settings.compaction.copy(enabled = enabled))
        if (globalSettings.compaction.enabled != enabled) {
            globalSettings = globalSettings.copy(compaction = globalSettings.compaction.copy(enabled = enabled))
            globalWriteGen++
        }
    }

    public fun setRetryEnabled(enabled: Boolean) = lock.withLock {
        if (settings.retry.enabled == enabled && globalSettings.retry.enabled == enabled) return@withLock
        settings = settings.copy(retry = settings.retry.copy(enabled = enabled))
        if (globalSettings.retry.enabled != enabled) {
            globalSettings = globalSettings.copy(retry = globalSettings.retry.copy(enabled = enabled))
            globalWriteGen++
        }
    }

    public fun setSteeringMode(mode: QueueMode) = lock.withLock {
        if (settings.steeringMode == mode && globalSettings.steeringMode == mode) return@withLock
        settings = settings.copy(steeringMode = mode)
        if (globalSettings.steeringMode != mode) {
            globalSettings = globalSettings.copy(steeringMode = mode)
            globalWriteGen++
        }
    }

    public fun setFollowUpMode(mode: QueueMode) = lock.withLock {
        if (settings.followUpMode == mode && globalSettings.followUpMode == mode) return@withLock
        settings = settings.copy(followUpMode = mode)
        if (globalSettings.followUpMode != mode) {
            globalSettings = globalSettings.copy(followUpMode = mode)
            globalWriteGen++
        }
    }

    /**
     * Persists [globalSettings] to `settings.json` while preserving unknown top-level keys.
     * Uses lock-splitting (`lock` for in-memory snapshot, `ioLock` for serialized disk I/O) so
     * UI-thread mutations never block on disk/NTFS latency while a background save is in flight.
     */
    public fun saveGlobal() {
        val path = globalPath ?: return
        ioLock.withLock {
            val (snapshotGlobal, snapshotCleared, capturedGen) = lock.withLock {
                Triple(
                    globalSettings,
                    if (clearedGlobalKeys.isEmpty()) emptySet() else clearedGlobalKeys.toSet(),
                    globalWriteGen,
                )
            }
            val existing = readSettingsJsonStrict(path, fs)
            val encoded = PikAiJson.encodeToJsonElement(PikSettings.serializer(), snapshotGlobal) as? JsonObject
                ?: return@withLock
            val base = if (existing != null && snapshotCleared.isNotEmpty()) {
                JsonObject(existing.filterKeys { it !in snapshotCleared })
            } else {
                existing
            }
            val merged = if (base != null) deepMergeJson(base, encoded) else encoded
            fs.writePrivateText(path, PikAiJson.encodeToString(JsonObject.serializer(), merged) + "\n")
            lock.withLock {
                if (globalWriteGen == capturedGen && snapshotCleared.isNotEmpty()) {
                    clearedGlobalKeys.removeAll(snapshotCleared)
                }
                if (capturedGen > persistedWriteGen) {
                    persistedWriteGen = capturedGen
                }
            }
        }
    }

    public companion object {
        public fun inMemory(initial: PikSettings = PikSettings(), fs: FileSystem = defaultFileSystem()): SettingsManager =
            SettingsManager(initial.sanitized(), initial.sanitized(), null, null, false, fs)

        public fun load(
            cwd: String,
            agentDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
            includeProjectSettings: Boolean = true,
            envLookup: (String) -> String? = ::getEnv,
        ): SettingsManager {
            val resolvedAgentDir = resolveAgentDir(agentDir, fs, envLookup)
            val globalFile = fs.resolve(resolvedAgentDir, "settings.json")
            val projectFile = fs.resolve(cwd, ".pik/settings.json")
            val warnings = mutableListOf<String>()
            val globalJson = readSettingsJson(globalFile, fs, warnings)
            val projectJson = if (includeProjectSettings) readSettingsJson(projectFile, fs, warnings) else null
            val globalParsed = globalJson?.let { decodeSettings(it, globalFile, warnings) } ?: PikSettings()
            val sanitizedProjectJson = projectJson?.let { stripProtectedProjectSettings(it, projectFile, warnings) }
            val mergedParsed = if (sanitizedProjectJson != null) {
                val mergedJson = if (globalJson != null) deepMergeJson(globalJson, sanitizedProjectJson) else sanitizedProjectJson
                val source = if (globalJson != null) "$globalFile + $projectFile" else projectFile
                decodeSettings(mergedJson, source, warnings)
            } else {
                globalParsed
            }
            return SettingsManager(
                settings = mergedParsed,
                globalSettings = globalParsed,
                globalPath = globalFile,
                projectPath = projectFile,
                includeProjectSettings = includeProjectSettings,
                fs = fs,
                initialLoadWarnings = warnings.distinct(),
            )
        }

        private fun readSettingsJson(path: String, fs: FileSystem, warnings: MutableList<String>): JsonObject? {
            if (!fs.exists(path) || !fs.isFile(path)) return null
            val text = try {
                fs.readText(path).removePrefix("\uFEFF").trim()
            } catch (e: Throwable) {
                warnings += "Failed to read settings file $path: ${e.message ?: e}"
                return null
            }
            if (text.isEmpty()) return null
            val parsed = try {
                PikAiJson.parseToJsonElement(text)
            } catch (e: Throwable) {
                warnings += "Failed to parse settings file $path: ${e.message ?: e}"
                return null
            }
            val obj = parsed as? JsonObject
            if (obj == null) {
                warnings += "Ignoring settings file $path because top-level JSON is not an object."
            }
            return obj
        }

        private fun readSettingsJsonStrict(path: String, fs: FileSystem): JsonObject? {
            if (!fs.exists(path) || !fs.isFile(path)) return null
            val text = fs.readText(path).removePrefix("\uFEFF").trim()
            if (text.isEmpty()) return null
            val parsed = try {
                PikAiJson.parseToJsonElement(text) as? JsonObject
            } catch (e: Throwable) {
                throw IllegalStateException("Refusing to overwrite malformed settings file $path: ${e.message}", e)
            }
            return parsed ?: throw IllegalStateException("Refusing to overwrite non-object settings file $path")
        }

        private fun decodeSettings(obj: JsonObject, sourceLabel: String, warnings: MutableList<String>): PikSettings {
            val strict = runCatching { PikAiJson.decodeFromJsonElement(PikSettings.serializer(), obj).sanitized() }
            if (strict.isSuccess) return strict.getOrThrow()
            return decodeSettingsTolerant(obj, sourceLabel, warnings)
        }

        private fun decodeSettingsTolerant(
            obj: JsonObject,
            sourceLabel: String,
            warnings: MutableList<String>,
        ): PikSettings {
            val defaults = PikSettings()

            fun optionalString(key: String): String? {
                val raw = obj[key] ?: return null
                if (raw is JsonNull) return null
                val prim = raw as? JsonPrimitive
                if (prim != null && prim.isString) return prim.content
                warnings += "Ignored invalid '$key' in $sourceLabel; using default."
                return null
            }

            fun stringOrDefault(key: String, fallback: String): String {
                val raw = obj[key] ?: return fallback
                val prim = raw as? JsonPrimitive
                if (prim != null && prim.isString) return prim.content
                warnings += "Ignored invalid '$key' in $sourceLabel; using default '$fallback'."
                return fallback
            }

            fun boolOrDefault(key: String, fallback: Boolean): Boolean {
                val raw = obj[key] ?: return fallback
                val v = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                if (v != null) return v
                warnings += "Ignored invalid '$key' in $sourceLabel; using default '$fallback'."
                return fallback
            }

            fun <T> decodeFieldOrDefault(
                key: String,
                fallback: T,
                decode: (JsonElement) -> T,
            ): T {
                val raw = obj[key] ?: return fallback
                return runCatching { decode(raw) }.getOrElse {
                    warnings += "Ignored invalid '$key' in $sourceLabel; using default."
                    fallback
                }
            }

            fun decodeCompaction(raw: JsonElement): CompactionSettings {
                val strictComp = runCatching { PikAiJson.decodeFromJsonElement(CompactionSettings.serializer(), raw) }
                if (strictComp.isSuccess) return strictComp.getOrThrow()
                val compObj = raw as? JsonObject ?: throw IllegalArgumentException("Expected object")
                warnings += "Ignored invalid field(s) inside 'compaction' in $sourceLabel; kept valid values."
                val d = CompactionSettings()
                return CompactionSettings(
                    enabled = (compObj["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: d.enabled,
                    reserveTokens = (compObj["reserveTokens"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: d.reserveTokens,
                    keepRecentTokens = (compObj["keepRecentTokens"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: d.keepRecentTokens,
                )
            }

            fun decodeRetry(raw: JsonElement): RetrySettings {
                val strictRetry = runCatching { PikAiJson.decodeFromJsonElement(RetrySettings.serializer(), raw) }
                if (strictRetry.isSuccess) return strictRetry.getOrThrow()
                val retryObj = raw as? JsonObject ?: throw IllegalArgumentException("Expected object")
                warnings += "Ignored invalid field(s) inside 'retry' in $sourceLabel; kept valid values."
                val d = RetrySettings()
                return RetrySettings(
                    enabled = (retryObj["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: d.enabled,
                    maxRetries = (retryObj["maxRetries"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: d.maxRetries,
                    baseDelayMs = (retryObj["baseDelayMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: d.baseDelayMs,
                    maxDelayMs = (retryObj["maxDelayMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: d.maxDelayMs,
                )
            }

            return PikSettings(
                defaultProvider = optionalString("defaultProvider"),
                defaultModel = optionalString("defaultModel"),
                defaultThinkingLevel = decodeFieldOrDefault("defaultThinkingLevel", defaults.defaultThinkingLevel) {
                    PikAiJson.decodeFromJsonElement(ThinkingLevel.serializer(), it)
                },
                steeringMode = decodeFieldOrDefault("steeringMode", defaults.steeringMode) {
                    PikAiJson.decodeFromJsonElement(QueueMode.serializer(), it)
                },
                followUpMode = decodeFieldOrDefault("followUpMode", defaults.followUpMode) {
                    PikAiJson.decodeFromJsonElement(QueueMode.serializer(), it)
                },
                compaction = decodeFieldOrDefault("compaction", defaults.compaction, ::decodeCompaction),
                retry = decodeFieldOrDefault("retry", defaults.retry, ::decodeRetry),
                enabledTools = decodeFieldOrDefault("enabledTools", defaults.enabledTools) { raw ->
                    if (raw is JsonNull) null
                    else PikAiJson.decodeFromJsonElement(ListSerializer(String.serializer()), raw)
                },
                theme = optionalString("theme"),
                language = stringOrDefault("language", defaults.language),
                tuiMode = stringOrDefault("tuiMode", defaults.tuiMode),
                showInspector = boolOrDefault("showInspector", defaults.showInspector),
                showThinking = boolOrDefault("showThinking", defaults.showThinking),
                expandTools = boolOrDefault("expandTools", defaults.expandTools),
                hardwareCursor = boolOrDefault("hardwareCursor", defaults.hardwareCursor),
                inputFeedback = stringOrDefault("inputFeedback", defaults.inputFeedback),
                loopDebugSessionParams = boolOrDefault("loopDebugSessionParams", defaults.loopDebugSessionParams),
                loopLastTemplate = optionalString("loopLastTemplate"),
                cliBackends = decodeFieldOrDefault("cliBackends", defaults.cliBackends) { raw ->
                    PikAiJson.decodeFromJsonElement(CliBackendsSettings.serializer(), raw)
                },
            ).sanitized()
        }

        /**
         * Security redline: project-local `.pik/settings.json` must never override `cliBackends`
         * (binary commands, extraArgs, extraEnv, permissionPolicy, envPolicy, customAcp),
         * even when the project workspace is trusted.
         */
        private fun stripProtectedProjectSettings(
            projectJson: JsonObject,
            projectPath: String,
            warnings: MutableList<String>,
        ): JsonObject {
            if ("cliBackends" !in projectJson) return projectJson
            warnings += "Ignored project-level 'cliBackends' in $projectPath (CLI backend settings are global-only for security)."
            return JsonObject(projectJson.filterKeys { it != "cliBackends" })
        }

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

/**
 * Unified single-flight coalesced background persister for [SettingsManager.saveGlobal].
 *
 * - Keeps UI / interactive caller threads completely free of disk I/O (O(1) non-blocking schedule).
 * - Coalesces rapid bursts of mutations (Language, Theme, Inspector, Thinking, etc.) into a single
 *   ordered write via lock-split [SettingsManager.saveGlobal], guaranteeing the final persisted state
 *   strictly matches the last user selection with zero write-order inversion.
 * - Flushes strongly on shutdown/exit via [flushAndClose] / [flushSync] so no pending edits are lost.
 * - Surfaces write failures via [onError] instead of silently swallowing exceptions.
 */
public class CoalescedSettingsPersister(
    private val settingsManager: SettingsManager,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineContext = ioDispatcher(),
    private val debounceMs: Long = 15L,
    private val syncMode: Boolean = false,
    private val onError: (Throwable) -> Unit = {},
) {
    private val stateLock: PikLock = createPikLock()
    private var workerJob: Job? = null
    private var closed: Boolean = false

    public fun scheduleSave() {
        if (!settingsManager.hasPendingGlobalChanges()) return
        if (syncMode) {
            runCatching { settingsManager.saveGlobal() }.onFailure(onError)
            return
        }
        stateLock.withLock {
            if (closed) return@withLock
            val existing = workerJob
            if (existing != null && existing.isActive) return@withLock
            workerJob = scope.launch(dispatcher) {
                runWorkerLoop()
            }
        }
    }

    private suspend fun runWorkerLoop() {
        try {
            while (true) {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                if (!settingsManager.hasPendingGlobalChanges()) {
                    var shouldExit = false
                    stateLock.withLock {
                        if (!settingsManager.hasPendingGlobalChanges()) {
                            workerJob = null
                            shouldExit = true
                        }
                    }
                    if (shouldExit) return
                    continue
                }
                val failure = runCatching { settingsManager.saveGlobal() }.exceptionOrNull()
                if (failure != null) {
                    if (failure is CancellationException) throw failure
                    stateLock.withLock { workerJob = null }
                    onError(failure)
                    return
                }
                var done = false
                stateLock.withLock {
                    if (!settingsManager.hasPendingGlobalChanges()) {
                        workerJob = null
                        done = true
                    }
                }
                if (done) return
            }
        } catch (ce: CancellationException) {
            val currentJob = coroutineContext[Job]
            stateLock.withLock {
                if (workerJob === currentJob) workerJob = null
            }
            throw ce
        }
    }

    public suspend fun flushAndClose() {
        val activeJob = stateLock.withLock {
            closed = true
            val j = workerJob
            workerJob = null
            j
        }
        activeJob?.cancelAndJoin()
        if (settingsManager.hasPendingGlobalChanges()) {
            if (syncMode) {
                runCatching { settingsManager.saveGlobal() }.onFailure(onError)
            } else {
                withContext(dispatcher) {
                    runCatching { settingsManager.saveGlobal() }.onFailure(onError)
                }
            }
        }
    }

    public fun flushSync() {
        stateLock.withLock { closed = true }
        if (settingsManager.hasPendingGlobalChanges()) {
            runCatching { settingsManager.saveGlobal() }.onFailure(onError)
        }
    }
}
