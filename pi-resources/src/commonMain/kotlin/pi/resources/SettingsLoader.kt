package pi.resources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import pi.ai.hasValidJsonLiterals

data class ParsedSettingsLayer(
    val layer: SettingsLayer,
    val diagnostics: List<ResourceDiagnostic>,
)

data class MergedSettingsResult(
    val settings: EffectiveSettings,
    val diagnostics: List<ResourceDiagnostic>,
)

/** Parses `settings.json` layers defensively, validating strict JSON literals and field types. */
object SettingsParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseLayer(rawJson: String, filePath: String? = null, scope: SettingSource): ParsedSettingsLayer {
        val stripped = stripUtf8Bom(rawJson).trim()
        if (stripped.isEmpty()) {
            return ParsedSettingsLayer(SettingsLayer(), emptyList())
        }

        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val root = try {
            val parsed = json.parseToJsonElement(stripped)
            if (parsed !is JsonObject || !parsed.hasValidJsonLiterals()) {
                diagnostics += ResourceDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    message = "Invalid settings JSON in ${filePath ?: scope.name}: expected a strict JSON object.",
                    path = filePath,
                    source = scope,
                )
                return ParsedSettingsLayer(SettingsLayer(), diagnostics)
            }
            parsed
        } catch (error: Exception) {
            diagnostics += ResourceDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Invalid settings JSON in ${filePath ?: scope.name}: ${error.message ?: "parse error"}",
                path = filePath,
                source = scope,
            )
            return ParsedSettingsLayer(SettingsLayer(), diagnostics)
        }

        val migrated = migrateLegacyFields(root)
        val helper = FieldReader(migrated, filePath, scope, diagnostics)

        val defaultProjectTrust = if (scope == SettingSource.PROJECT) {
            if ("defaultProjectTrust" in migrated) {
                diagnostics += userOnlyProjectWarning("defaultProjectTrust", filePath)
            }
            null
        } else {
            helper.enumField("defaultProjectTrust", DefaultProjectTrust::fromSerialized)
        }

        val httpProxy = if (scope == SettingSource.PROJECT) {
            if ("httpProxy" in migrated) {
                diagnostics += userOnlyProjectWarning("httpProxy", filePath)
            }
            null
        } else {
            helper.nonBlankString("httpProxy")
        }

        val layer = SettingsLayer(
            defaultProvider = helper.nonBlankString("defaultProvider"),
            defaultModel = helper.nonBlankString("defaultModel"),
            defaultThinkingLevel = helper.enumField("defaultThinkingLevel", ThinkingLevel::fromSerialized),
            modelThinkingLevels = helper.thinkingLevelMap("modelThinkingLevels"),
            enabledModels = helper.stringList("enabledModels"),
            steeringMode = helper.enumField("steeringMode", QueueDeliveryMode::fromSerialized),
            followUpMode = helper.enumField("followUpMode", QueueDeliveryMode::fromSerialized),
            compaction = helper.compactionLayer(),
            branchSummary = helper.branchSummaryLayer(),
            retry = helper.retryLayer(),
            transport = helper.enumField("transport", TransportMode::fromSerialized),
            httpProxy = httpProxy,
            httpIdleTimeoutMs = helper.timeoutMs("httpIdleTimeoutMs"),
            defaultTools = helper.validatedToolList("defaultTools"),
            defaultProjectTrust = defaultProjectTrust,
            sessionDir = helper.nonBlankString("sessionDir"),
            enableSkillCommands = helper.boolean("enableSkillCommands"),
            skills = helper.stringList("skills"),
            prompts = helper.stringList("prompts"),
            extensions = helper.stringList("extensions"),
            themes = helper.stringList("themes"),
            packages = helper.packageList("packages"),
            noContextFiles = helper.boolean("noContextFiles"),
            shellPath = helper.nonBlankString("shellPath"),
            shellCommandPrefix = helper.rawString("shellCommandPrefix"),
            hideThinkingBlock = helper.boolean("hideThinkingBlock"),
            quietStartup = helper.quietStartup("quietStartup"),
        )
        return ParsedSettingsLayer(layer, diagnostics)
    }

    private fun migrateLegacyFields(root: JsonObject): Map<String, JsonElement> {
        val result = root.toMutableMap()
        if ("steeringMode" !in result && "queueMode" in result) {
            result["steeringMode"] = result.getValue("queueMode")
        }
        result.remove("queueMode")

        if ("transport" !in result) {
            val ws = (result["websockets"] as? JsonPrimitive)?.booleanOrNull
            if (ws != null) {
                result["transport"] = JsonPrimitive(if (ws) "websocket" else "sse")
            }
        }
        result.remove("websockets")

        val skillsElement = result["skills"]
        if (skillsElement is JsonObject) {
            if ("enableSkillCommands" !in result && skillsElement["enableSkillCommands"] != null) {
                result["enableSkillCommands"] = skillsElement.getValue("enableSkillCommands")
            }
            val customDirs = skillsElement["customDirectories"]
            if (customDirs is JsonArray && customDirs.isNotEmpty()) {
                result["skills"] = customDirs
            } else {
                result.remove("skills")
            }
        }

        val retryElement = result["retry"]
        if (retryElement is JsonObject && "maxDelayMs" in retryElement) {
            val migratedRetry = retryElement.toMutableMap()
            val legacyDelay = migratedRetry.remove("maxDelayMs")
            val existingProvider = migratedRetry["provider"] as? JsonObject
            if (legacyDelay != null && existingProvider?.get("maxRetryDelayMs") == null) {
                val mergedProvider = existingProvider?.toMutableMap() ?: mutableMapOf()
                mergedProvider["maxRetryDelayMs"] = legacyDelay
                migratedRetry["provider"] = JsonObject(mergedProvider)
            }
            result["retry"] = JsonObject(migratedRetry)
        }
        return result
    }

    private class FieldReader(
        private val map: Map<String, JsonElement>,
        private val filePath: String?,
        private val scope: SettingSource,
        private val diagnostics: MutableList<ResourceDiagnostic>,
    ) {
        fun rawString(key: String, sourceMap: Map<String, JsonElement> = map, prefix: String = ""): String? {
            val element = sourceMap[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                warn("$prefix$key", "expected a string")
                return null
            }
            return primitive.content
        }

        fun nonBlankString(key: String, sourceMap: Map<String, JsonElement> = map, prefix: String = ""): String? {
            val value = rawString(key, sourceMap, prefix) ?: return null
            if (value.isBlank()) {
                warn("$prefix$key", "expected a non-blank string")
                return null
            }
            return value
        }

        fun boolean(key: String, sourceMap: Map<String, JsonElement> = map, prefix: String = ""): Boolean? {
            val element = sourceMap[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive
            val value = if (primitive != null && !primitive.isString) primitive.booleanOrNull else null
            if (value == null) {
                warn("$prefix$key", "expected a boolean")
                return null
            }
            return value
        }

        fun quietStartup(key: String): Boolean? {
            val element = map[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive
            if (primitive != null && !primitive.isString && primitive.booleanOrNull != null) {
                return primitive.booleanOrNull
            }
            if (primitive != null && primitive.isString && primitive.content == "header") {
                return true
            }
            warn(key, "expected a boolean or \"header\"")
            return null
        }

        fun nonNegativeInt(key: String, sourceMap: Map<String, JsonElement> = map, prefix: String = ""): Int? {
            val longVal = nonNegativeLong(key, sourceMap, prefix) ?: return null
            if (longVal > Int.MAX_VALUE) {
                warn("$prefix$key", "exceeds Int range")
                return null
            }
            return longVal.toInt()
        }

        fun nonNegativeLong(key: String, sourceMap: Map<String, JsonElement> = map, prefix: String = ""): Long? {
            val element = sourceMap[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive
            val exactLong = if (primitive != null && !primitive.isString) primitive.longOrNull else null
            if (exactLong == null || exactLong < 0L) {
                warn("$prefix$key", "expected a non-negative integer")
                return null
            }
            return exactLong
        }

        fun timeoutMs(key: String): Long? {
            val element = map[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive
            if (primitive != null && primitive.isString) {
                val trimmed = primitive.content.trim()
                if (trimmed.equals("disabled", ignoreCase = true)) return 0L
                val parsed = trimmed.toDoubleOrNull()
                if (parsed != null && parsed.isFinite() && parsed >= 0.0) {
                    return parsed.toLong()
                }
                warn(key, "expected a non-negative number or \"disabled\"")
                return null
            }
            val num = if (primitive != null && !primitive.isString) primitive.doubleOrNull else null
            if (num == null || !num.isFinite() || num < 0.0) {
                warn(key, "expected a non-negative number or \"disabled\"")
                return null
            }
            return num.toLong()
        }

        fun <E> enumField(key: String, mapper: (String) -> E?): E? {
            val raw = rawString(key) ?: return null
            val mapped = mapper(raw)
            if (mapped == null) {
                warn(key, "unsupported value \"$raw\"")
            }
            return mapped
        }

        fun stringList(key: String): List<String>? {
            val element = map[key] ?: return null
            if (element is JsonNull) return null
            val array = element as? JsonArray
            if (array == null) {
                warn(key, "expected an array of strings")
                return null
            }
            val items = mutableListOf<String>()
            for ((index, item) in array.withIndex()) {
                val primitive = item as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    warn("$key[$index]", "expected a string")
                    return null
                }
                items += primitive.content
            }
            return items
        }

        fun validatedToolList(key: String): List<String>? {
            val items = stringList(key) ?: return null
            val error = validateToolEntries(items)
            if (error != null) {
                warn(key, error)
                return null
            }
            return items
        }

        fun packageList(key: String): List<String>? {
            val element = map[key] ?: return null
            if (element is JsonNull) return null
            val array = element as? JsonArray
            if (array == null) {
                warn(key, "expected an array of package sources")
                return null
            }
            val items = mutableListOf<String>()
            for ((index, item) in array.withIndex()) {
                when (item) {
                    is JsonPrimitive if item.isString -> items += item.content
                    is JsonObject -> {
                        val src = (item["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (src.isNullOrBlank()) {
                            warn("$key[$index]", "expected package object with string \"source\"")
                            return null
                        }
                        items += src
                    }
                    else -> {
                        warn("$key[$index]", "expected a string or package object")
                        return null
                    }
                }
            }
            return items
        }

        fun thinkingLevelMap(key: String): Map<String, ThinkingLevel>? {
            val element = map[key] ?: return null
            if (element is JsonNull) return null
            val obj = element as? JsonObject
            if (obj == null) {
                warn(key, "expected an object mapping provider/modelId to thinking level")
                return null
            }
            val result = linkedMapOf<String, ThinkingLevel>()
            for ((modelKey, value) in obj) {
                val primitive = value as? JsonPrimitive
                val level = if (primitive != null && primitive.isString) {
                    ThinkingLevel.fromSerialized(primitive.content)
                } else {
                    null
                }
                if (level == null) {
                    warn("$key.$modelKey", "unsupported thinking level")
                } else {
                    result[modelKey] = level
                }
            }
            return result
        }

        fun compactionLayer(): CompactionOverrideLayer? {
            val element = map["compaction"] ?: return null
            if (element is JsonNull) return null
            val obj = element as? JsonObject
            if (obj == null) {
                warn("compaction", "expected an object")
                return null
            }
            val overridesElement = obj["modelOverrides"]
            val modelOverrides = when (overridesElement) {
                null, is JsonNull -> null
                is JsonObject -> parseCompactionModelOverrides(overridesElement)
                else -> {
                    warn("compaction.modelOverrides", "expected an object")
                    null
                }
            }
            return CompactionOverrideLayer(
                enabled = boolean("enabled", obj, "compaction."),
                reserveTokens = nonNegativeInt("reserveTokens", obj, "compaction."),
                keepRecentTokens = nonNegativeInt("keepRecentTokens", obj, "compaction."),
                modelOverrides = modelOverrides,
            )
        }

        private fun parseCompactionModelOverrides(obj: JsonObject): Map<String, CompactionModelOverride> {
            val result = linkedMapOf<String, CompactionModelOverride>()
            for ((modelKey, entry) in obj) {
                val entryObj = entry as? JsonObject
                if (entryObj == null) {
                    warn("compaction.modelOverrides.$modelKey", "expected an object")
                    continue
                }
                val reserve = nonNegativeInt("reserveTokens", entryObj, "compaction.modelOverrides.$modelKey.")
                val keepRecent = nonNegativeInt("keepRecentTokens", entryObj, "compaction.modelOverrides.$modelKey.")
                if (reserve != null || keepRecent != null) {
                    result[modelKey] = CompactionModelOverride(reserveTokens = reserve, keepRecentTokens = keepRecent)
                }
            }
            return result
        }

        fun branchSummaryLayer(): BranchSummaryOverrideLayer? {
            val element = map["branchSummary"] ?: return null
            if (element is JsonNull) return null
            val obj = element as? JsonObject
            if (obj == null) {
                warn("branchSummary", "expected an object")
                return null
            }
            return BranchSummaryOverrideLayer(
                reserveTokens = nonNegativeInt("reserveTokens", obj, "branchSummary."),
                skipPrompt = boolean("skipPrompt", obj, "branchSummary."),
            )
        }

        fun retryLayer(): RetryOverrideLayer? {
            val element = map["retry"] ?: return null
            if (element is JsonNull) return null
            val obj = element as? JsonObject
            if (obj == null) {
                warn("retry", "expected an object")
                return null
            }
            val providerElement = obj["provider"]
            val providerLayer = when (providerElement) {
                null, is JsonNull -> null
                is JsonObject -> ProviderRetryOverrideLayer(
                    timeoutMs = nonNegativeLong("timeoutMs", providerElement, "retry.provider."),
                    maxRetries = nonNegativeInt("maxRetries", providerElement, "retry.provider."),
                    maxRetryDelayMs = nonNegativeLong("maxRetryDelayMs", providerElement, "retry.provider."),
                )
                else -> {
                    warn("retry.provider", "expected an object")
                    null
                }
            }
            return RetryOverrideLayer(
                enabled = boolean("enabled", obj, "retry."),
                maxRetries = nonNegativeInt("maxRetries", obj, "retry."),
                baseDelayMs = nonNegativeLong("baseDelayMs", obj, "retry."),
                maxAgentDelayMs = nonNegativeLong("maxAgentDelayMs", obj, "retry."),
                provider = providerLayer,
            )
        }

        private fun warn(field: String, detail: String) {
            diagnostics += ResourceDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                message = "Ignoring invalid setting '$field': $detail.",
                path = filePath,
                source = scope,
            )
        }
    }
}

/** Merges settings in strict precedence order: DEFAULT -> USER -> trusted PROJECT -> EXPLICIT. */
object SettingsMerger {
    fun merge(
        user: SettingsLayer = SettingsLayer(),
        userPath: String? = null,
        project: SettingsLayer = SettingsLayer(),
        projectPath: String? = null,
        projectTrusted: Boolean = false,
        explicit: SettingsLayer = SettingsLayer(),
    ): MergedSettingsResult {
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val activeProject = if (projectTrusted) {
            if (project.defaultProjectTrust != null) {
                diagnostics += userOnlyProjectWarning("defaultProjectTrust", projectPath)
            }
            if (project.httpProxy != null) {
                diagnostics += userOnlyProjectWarning("httpProxy", projectPath)
            }
            project.copy(defaultProjectTrust = null, httpProxy = null)
        } else {
            SettingsLayer()
        }

        val layers = listOf(
            LayerInput(SettingSource.USER, userPath, user),
            LayerInput(SettingSource.PROJECT, projectPath, activeProject),
            LayerInput(SettingSource.EXPLICIT, null, explicit),
        )
        val provenances = linkedMapOf<SettingKey, SettingProvenance>()

        fun <T> scalar(key: SettingKey, defaultValue: T, selector: (SettingsLayer) -> T?): T {
            var current = defaultValue
            var provenance = SettingProvenance(SettingSource.DEFAULT)
            for (layer in layers) {
                val candidate = selector(layer.data) ?: continue
                current = candidate
                provenance = SettingProvenance(layer.source, layer.path, listOf(layer.source))
            }
            provenances[key] = provenance
            return current
        }

        fun <T> nullableScalar(key: SettingKey, selector: (SettingsLayer) -> T?): T? {
            var current: T? = null
            var provenance = SettingProvenance(SettingSource.DEFAULT)
            for (layer in layers) {
                val candidate = selector(layer.data) ?: continue
                current = candidate
                provenance = SettingProvenance(layer.source, layer.path, listOf(layer.source))
            }
            provenances[key] = provenance
            return current
        }

        fun <V> mergedMap(
            key: SettingKey,
            selector: (SettingsLayer) -> Map<String, V>?,
            mergeEntry: (V, V) -> V,
        ): Pair<Map<String, V>, Map<String, SettingProvenance>> {
            val merged = linkedMapOf<String, V>()
            val entryContributors = linkedMapOf<String, MutableList<SettingSource>>()
            val entryLatestPath = linkedMapOf<String, String?>()
            val layerContributors = mutableListOf<SettingSource>()
            var latestPath: String? = null

            for (layer in layers) {
                val entries = selector(layer.data) ?: continue
                if (entries.isEmpty()) continue
                layerContributors += layer.source
                latestPath = layer.path
                for ((entryKey, entryValue) in entries) {
                    val existing = merged[entryKey]
                    merged[entryKey] = if (existing == null) entryValue else mergeEntry(existing, entryValue)
                    val contrib = entryContributors.getOrPut(entryKey) { mutableListOf() }
                    if (layer.source !in contrib) contrib += layer.source
                    entryLatestPath[entryKey] = layer.path
                }
            }
            provenances[key] = if (layerContributors.isEmpty()) {
                SettingProvenance(SettingSource.DEFAULT)
            } else {
                SettingProvenance(layerContributors.last(), latestPath, layerContributors.toList())
            }
            val entryProvenances = entryContributors.mapValues { (entryKey, contrib) ->
                SettingProvenance(contrib.last(), entryLatestPath[entryKey], contrib.toList())
            }
            return merged to entryProvenances
        }

        fun combinedResources(
            key: SettingKey,
            selector: (SettingsLayer) -> List<String>?,
        ): Pair<List<String>, List<ScopedSettingValue<String>>> {
            // Collect contributing layers from lowest to highest for provenance, while exposing
            // scoped entries in priority order (explicit, trusted project, then user) for collision wins.
            val contributingLayers = layers.mapNotNull { layer ->
                val list = selector(layer.data)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                layer to list
            }
            provenances[key] = if (contributingLayers.isEmpty()) {
                SettingProvenance(SettingSource.DEFAULT)
            } else {
                val contributors = contributingLayers.map { it.first.source }
                val winner = contributingLayers.last().first
                SettingProvenance(winner.source, winner.path, contributors)
            }
            val scoped = mutableListOf<ScopedSettingValue<String>>()
            for ((layer, list) in contributingLayers.asReversed()) {
                for (entry in list) {
                    scoped += ScopedSettingValue(entry, layer.source, layer.path)
                }
            }
            return scoped.map { it.value } to scoped
        }

        val (thinkingLevels, thinkingProvenances) = mergedMap(
            SettingKey.MODEL_THINKING_LEVELS,
            { it.modelThinkingLevels },
        ) { _, newer -> newer }

        val (compactionOverrides, compactionOverrideProvenances) = mergedMap(
            SettingKey.COMPACTION_MODEL_OVERRIDES,
            { it.compaction?.modelOverrides },
        ) { older, newer ->
            CompactionModelOverride(
                reserveTokens = newer.reserveTokens ?: older.reserveTokens,
                keepRecentTokens = newer.keepRecentTokens ?: older.keepRecentTokens,
            )
        }

        val defaultTools = mergeDefaultTools(layers, provenances, diagnostics)
        val (skills, scopedSkills) = combinedResources(SettingKey.SKILLS) { it.skills }
        val (prompts, scopedPrompts) = combinedResources(SettingKey.PROMPTS) { it.prompts }
        val (extensions, scopedExtensions) = combinedResources(SettingKey.EXTENSIONS) { it.extensions }
        val (themes, scopedThemes) = combinedResources(SettingKey.THEMES) { it.themes }
        val (packages, scopedPackages) = combinedResources(SettingKey.PACKAGES) { it.packages }

        val effective = EffectiveSettings(
            defaultProvider = nullableScalar(SettingKey.DEFAULT_PROVIDER) { it.defaultProvider },
            defaultModel = nullableScalar(SettingKey.DEFAULT_MODEL) { it.defaultModel },
            defaultThinkingLevel = nullableScalar(SettingKey.DEFAULT_THINKING_LEVEL) { it.defaultThinkingLevel },
            modelThinkingLevels = thinkingLevels,
            enabledModels = nullableScalar(SettingKey.ENABLED_MODELS) { it.enabledModels },
            steeringMode = scalar(SettingKey.STEERING_MODE, SettingsDefaults.STEERING_MODE) { it.steeringMode },
            followUpMode = scalar(SettingKey.FOLLOW_UP_MODE, SettingsDefaults.FOLLOW_UP_MODE) { it.followUpMode },
            compaction = CompactionSettings(
                enabled = scalar(SettingKey.COMPACTION_ENABLED, SettingsDefaults.COMPACTION_ENABLED) {
                    it.compaction?.enabled
                },
                reserveTokens = scalar(
                    SettingKey.COMPACTION_RESERVE_TOKENS,
                    SettingsDefaults.COMPACTION_RESERVE_TOKENS,
                ) { it.compaction?.reserveTokens },
                keepRecentTokens = scalar(
                    SettingKey.COMPACTION_KEEP_RECENT_TOKENS,
                    SettingsDefaults.COMPACTION_KEEP_RECENT_TOKENS,
                ) { it.compaction?.keepRecentTokens },
                modelOverrides = compactionOverrides,
            ),
            branchSummary = BranchSummarySettings(
                reserveTokens = scalar(
                    SettingKey.BRANCH_SUMMARY_RESERVE_TOKENS,
                    SettingsDefaults.BRANCH_SUMMARY_RESERVE_TOKENS,
                ) { it.branchSummary?.reserveTokens },
                skipPrompt = scalar(
                    SettingKey.BRANCH_SUMMARY_SKIP_PROMPT,
                    SettingsDefaults.BRANCH_SUMMARY_SKIP_PROMPT,
                ) { it.branchSummary?.skipPrompt },
            ),
            retry = RetrySettings(
                enabled = scalar(SettingKey.RETRY_ENABLED, SettingsDefaults.RETRY_ENABLED) { it.retry?.enabled },
                maxRetries = scalar(SettingKey.RETRY_MAX_RETRIES, SettingsDefaults.RETRY_MAX_RETRIES) {
                    it.retry?.maxRetries
                },
                baseDelayMs = scalar(SettingKey.RETRY_BASE_DELAY_MS, SettingsDefaults.RETRY_BASE_DELAY_MS) {
                    it.retry?.baseDelayMs
                },
                maxAgentDelayMs = scalar(
                    SettingKey.RETRY_MAX_AGENT_DELAY_MS,
                    SettingsDefaults.RETRY_MAX_AGENT_DELAY_MS,
                ) { it.retry?.maxAgentDelayMs },
                provider = ProviderRetrySettings(
                    timeoutMs = nullableScalar(SettingKey.RETRY_PROVIDER_TIMEOUT_MS) { it.retry?.provider?.timeoutMs },
                    maxRetries = scalar(
                        SettingKey.RETRY_PROVIDER_MAX_RETRIES,
                        SettingsDefaults.RETRY_PROVIDER_MAX_RETRIES,
                    ) { it.retry?.provider?.maxRetries },
                    maxRetryDelayMs = scalar(
                        SettingKey.RETRY_PROVIDER_MAX_RETRY_DELAY_MS,
                        SettingsDefaults.RETRY_PROVIDER_MAX_RETRY_DELAY_MS,
                    ) { it.retry?.provider?.maxRetryDelayMs },
                ),
            ),
            transport = scalar(SettingKey.TRANSPORT, SettingsDefaults.TRANSPORT) { it.transport },
            httpProxy = nullableScalar(SettingKey.HTTP_PROXY) { it.httpProxy },
            httpIdleTimeoutMs = scalar(
                SettingKey.HTTP_IDLE_TIMEOUT_MS,
                SettingsDefaults.HTTP_IDLE_TIMEOUT_MS,
            ) { it.httpIdleTimeoutMs },
            defaultTools = defaultTools,
            defaultProjectTrust = scalar(
                SettingKey.DEFAULT_PROJECT_TRUST,
                SettingsDefaults.DEFAULT_PROJECT_TRUST,
            ) { it.defaultProjectTrust },
            sessionDir = nullableScalar(SettingKey.SESSION_DIR) { it.sessionDir },
            enableSkillCommands = scalar(
                SettingKey.ENABLE_SKILL_COMMANDS,
                SettingsDefaults.ENABLE_SKILL_COMMANDS,
            ) { it.enableSkillCommands },
            skills = skills,
            prompts = prompts,
            extensions = extensions,
            themes = themes,
            packages = packages,
            noContextFiles = scalar(SettingKey.NO_CONTEXT_FILES, SettingsDefaults.NO_CONTEXT_FILES) {
                it.noContextFiles
            },
            shellPath = nullableScalar(SettingKey.SHELL_PATH) { it.shellPath },
            shellCommandPrefix = nullableScalar(SettingKey.SHELL_COMMAND_PREFIX) { it.shellCommandPrefix },
            hideThinkingBlock = scalar(
                SettingKey.HIDE_THINKING_BLOCK,
                SettingsDefaults.HIDE_THINKING_BLOCK,
            ) { it.hideThinkingBlock },
            quietStartup = scalar(SettingKey.QUIET_STARTUP, SettingsDefaults.QUIET_STARTUP) { it.quietStartup },
            scopedSkills = scopedSkills,
            scopedPrompts = scopedPrompts,
            scopedExtensions = scopedExtensions,
            scopedThemes = scopedThemes,
            scopedPackages = scopedPackages,
            provenances = provenances,
            modelThinkingLevelProvenances = thinkingProvenances,
            compactionOverrideProvenances = compactionOverrideProvenances,
        )
        return MergedSettingsResult(effective, diagnostics)
    }

    private fun mergeDefaultTools(
        layers: List<LayerInput>,
        provenances: MutableMap<SettingKey, SettingProvenance>,
        diagnostics: MutableList<ResourceDiagnostic>,
    ): List<String> {
        var tools = SettingsDefaults.DEFAULT_TOOL_NAMES.toMutableList()
        val contributors = mutableListOf(SettingSource.DEFAULT)
        var latestPath: String? = null

        for (layer in layers) {
            val entries = layer.data.defaultTools ?: continue
            val error = validateToolEntries(entries)
            if (error != null) {
                diagnostics += ResourceDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    message = "Ignoring invalid setting 'defaultTools': $error.",
                    path = layer.path,
                    source = layer.source,
                )
                continue
            }
            if (entries.isNotEmpty() && entries.all(::isToolModifier)) {
                applyToolModifiers(tools, entries)
                if (layer.source !in contributors) contributors += layer.source
                latestPath = layer.path
            } else {
                tools = entries.toMutableList()
                contributors.clear()
                contributors += layer.source
                latestPath = layer.path
            }
        }

        provenances[SettingKey.DEFAULT_TOOLS] = SettingProvenance(
            source = contributors.last(),
            path = latestPath,
            contributors = contributors.toList(),
        )
        return tools.toList()
    }

    private data class LayerInput(
        val source: SettingSource,
        val path: String?,
        val data: SettingsLayer,
    )
}

internal fun isToolModifier(entry: String): Boolean =
    entry.startsWith("+") || entry.startsWith("-")

internal fun validateToolEntries(entries: List<String>): String? {
    val modifiers = entries.filter(::isToolModifier)
    if (modifiers.isEmpty()) {
        val blank = entries.firstOrNull { it.isBlank() }
        return if (blank != null) "tool names must be non-blank" else null
    }
    if (modifiers.size < entries.size) {
        return "tool names cannot be mixed with +name or -name entries"
    }
    val emptyName = modifiers.firstOrNull { it.length <= 1 || it.substring(1).isBlank() }
    if (emptyName != null) {
        return "+name and -name entries require a tool name"
    }
    val pattern = modifiers.firstOrNull { '*' in it }
    if (pattern != null) {
        return "+name and -name entries take exact tool names, not patterns: $pattern"
    }
    return null
}

private fun applyToolModifiers(target: MutableList<String>, entries: List<String>) {
    for (entry in entries) {
        val name = entry.substring(1)
        if (entry.startsWith("+")) {
            if (name !in target) target += name
        } else if (entry.startsWith("-")) {
            target.remove(name)
        }
    }
}

private fun userOnlyProjectWarning(field: String, path: String?): ResourceDiagnostic =
    ResourceDiagnostic(
        severity = DiagnosticSeverity.WARNING,
        message = "Project settings cannot override user-only setting '$field'; ignored.",
        path = path,
        source = SettingSource.PROJECT,
    )
