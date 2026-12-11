package pi.resources

/** Every configurable setting whose effective value and origin can be queried. */
enum class SettingKey {
    DEFAULT_PROVIDER,
    DEFAULT_MODEL,
    DEFAULT_THINKING_LEVEL,
    MODEL_THINKING_LEVELS,
    ENABLED_MODELS,
    STEERING_MODE,
    FOLLOW_UP_MODE,
    COMPACTION_ENABLED,
    COMPACTION_RESERVE_TOKENS,
    COMPACTION_KEEP_RECENT_TOKENS,
    COMPACTION_MODEL_OVERRIDES,
    BRANCH_SUMMARY_RESERVE_TOKENS,
    BRANCH_SUMMARY_SKIP_PROMPT,
    RETRY_ENABLED,
    RETRY_MAX_RETRIES,
    RETRY_BASE_DELAY_MS,
    RETRY_MAX_AGENT_DELAY_MS,
    RETRY_PROVIDER_TIMEOUT_MS,
    RETRY_PROVIDER_MAX_RETRIES,
    RETRY_PROVIDER_MAX_RETRY_DELAY_MS,
    TRANSPORT,
    HTTP_PROXY,
    HTTP_IDLE_TIMEOUT_MS,
    DEFAULT_TOOLS,
    DEFAULT_PROJECT_TRUST,
    SESSION_DIR,
    ENABLE_SKILL_COMMANDS,
    SKILLS,
    PROMPTS,
    EXTENSIONS,
    THEMES,
    PACKAGES,
    NO_CONTEXT_FILES,
    SHELL_PATH,
    SHELL_COMMAND_PREFIX,
    HIDE_THINKING_BLOCK,
    QUIET_STARTUP,
}

/**
 * Tracks where an effective setting originated.
 *
 * [source] is the highest-precedence layer that set or modified the effective value,
 * while [contributors] records all participating layers in precedence order for merged
 * collections and modifiers.
 */
data class SettingProvenance(
    val source: SettingSource,
    val path: String? = null,
    val contributors: List<SettingSource> = listOf(source),
)

/** A resource path or package entry retaining the configuration layer it came from. */
data class ScopedSettingValue<T>(
    val value: T,
    val source: SettingSource,
    val path: String? = null,
)

enum class DefaultProjectTrust(val serializedName: String) {
    ASK("ask"),
    ALWAYS("always"),
    NEVER("never"),
    ;

    companion object {
        fun fromSerialized(value: String): DefaultProjectTrust? =
            entries.firstOrNull { it.serializedName == value }
    }
}

enum class QueueDeliveryMode(val serializedName: String) {
    ONE_AT_A_TIME("one-at-a-time"),
    ALL("all"),
    ;

    companion object {
        fun fromSerialized(value: String): QueueDeliveryMode? =
            entries.firstOrNull { it.serializedName == value }
    }
}

enum class TransportMode(val serializedName: String) {
    AUTO("auto"),
    SSE("sse"),
    WEBSOCKET("websocket"),
    WEBSOCKET_CACHED("websocket-cached"),
    ;

    companion object {
        fun fromSerialized(value: String): TransportMode? =
            entries.firstOrNull { it.serializedName == value }
    }
}

enum class ThinkingLevel(val serializedName: String) {
    OFF("off"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max"),
    ;

    companion object {
        fun fromSerialized(value: String): ThinkingLevel? =
            entries.firstOrNull { it.serializedName == value }
    }
}

data class CompactionModelOverride(
    val reserveTokens: Int? = null,
    val keepRecentTokens: Int? = null,
) {
    init {
        require(reserveTokens == null || reserveTokens >= 0) { "reserveTokens must be non-negative." }
        require(keepRecentTokens == null || keepRecentTokens >= 0) { "keepRecentTokens must be non-negative." }
    }
}

data class CompactionSettings(
    val enabled: Boolean,
    val reserveTokens: Int,
    val keepRecentTokens: Int,
    val modelOverrides: Map<String, CompactionModelOverride>,
)

data class ResolvedCompactionTokens(
    val enabled: Boolean,
    val reserveTokens: Int,
    val keepRecentTokens: Int,
)

data class BranchSummarySettings(
    val reserveTokens: Int,
    val skipPrompt: Boolean,
)

data class ProviderRetrySettings(
    val timeoutMs: Long?,
    val maxRetries: Int,
    val maxRetryDelayMs: Long,
)

data class RetrySettings(
    val enabled: Boolean,
    val maxRetries: Int,
    val baseDelayMs: Long,
    val maxAgentDelayMs: Long,
    val provider: ProviderRetrySettings,
)

data class CompactionOverrideLayer(
    val enabled: Boolean? = null,
    val reserveTokens: Int? = null,
    val keepRecentTokens: Int? = null,
    val modelOverrides: Map<String, CompactionModelOverride>? = null,
) {
    init {
        require(reserveTokens == null || reserveTokens >= 0) { "reserveTokens must be non-negative." }
        require(keepRecentTokens == null || keepRecentTokens >= 0) { "keepRecentTokens must be non-negative." }
    }
}

data class BranchSummaryOverrideLayer(
    val reserveTokens: Int? = null,
    val skipPrompt: Boolean? = null,
) {
    init {
        require(reserveTokens == null || reserveTokens >= 0) { "reserveTokens must be non-negative." }
    }
}

data class ProviderRetryOverrideLayer(
    val timeoutMs: Long? = null,
    val maxRetries: Int? = null,
    val maxRetryDelayMs: Long? = null,
) {
    init {
        require(timeoutMs == null || timeoutMs >= 0L) { "timeoutMs must be non-negative." }
        require(maxRetries == null || maxRetries >= 0) { "maxRetries must be non-negative." }
        require(maxRetryDelayMs == null || maxRetryDelayMs >= 0L) { "maxRetryDelayMs must be non-negative." }
    }
}

data class RetryOverrideLayer(
    val enabled: Boolean? = null,
    val maxRetries: Int? = null,
    val baseDelayMs: Long? = null,
    val maxAgentDelayMs: Long? = null,
    val provider: ProviderRetryOverrideLayer? = null,
) {
    init {
        require(maxRetries == null || maxRetries >= 0) { "maxRetries must be non-negative." }
        require(baseDelayMs == null || baseDelayMs >= 0L) { "baseDelayMs must be non-negative." }
        require(maxAgentDelayMs == null || maxAgentDelayMs >= 0L) { "maxAgentDelayMs must be non-negative." }
    }
}

/** Partial settings overrides supplied by a single layer (user, trusted project, or explicit runtime args). */
data class SettingsLayer(
    val defaultProvider: String? = null,
    val defaultModel: String? = null,
    val defaultThinkingLevel: ThinkingLevel? = null,
    val modelThinkingLevels: Map<String, ThinkingLevel>? = null,
    val enabledModels: List<String>? = null,
    val steeringMode: QueueDeliveryMode? = null,
    val followUpMode: QueueDeliveryMode? = null,
    val compaction: CompactionOverrideLayer? = null,
    val branchSummary: BranchSummaryOverrideLayer? = null,
    val retry: RetryOverrideLayer? = null,
    val transport: TransportMode? = null,
    val httpProxy: String? = null,
    val httpIdleTimeoutMs: Long? = null,
    val defaultTools: List<String>? = null,
    val defaultProjectTrust: DefaultProjectTrust? = null,
    val sessionDir: String? = null,
    val enableSkillCommands: Boolean? = null,
    val skills: List<String>? = null,
    val prompts: List<String>? = null,
    val extensions: List<String>? = null,
    val themes: List<String>? = null,
    val packages: List<String>? = null,
    val noContextFiles: Boolean? = null,
    val shellPath: String? = null,
    val shellCommandPrefix: String? = null,
    val hideThinkingBlock: Boolean? = null,
    val quietStartup: Boolean? = null,
) {
    init {
        require(httpIdleTimeoutMs == null || httpIdleTimeoutMs >= 0L) {
            "httpIdleTimeoutMs must be non-negative."
        }
    }
}

/** Built-in KMP Pi Agent setting defaults. */
object SettingsDefaults {
    val DEFAULT_TOOL_NAMES: List<String> = listOf("read", "ls", "find", "grep")
    val STEERING_MODE: QueueDeliveryMode = QueueDeliveryMode.ONE_AT_A_TIME
    val FOLLOW_UP_MODE: QueueDeliveryMode = QueueDeliveryMode.ONE_AT_A_TIME
    const val COMPACTION_ENABLED: Boolean = true
    const val COMPACTION_RESERVE_TOKENS: Int = 16_384
    const val COMPACTION_KEEP_RECENT_TOKENS: Int = 20_000
    const val BRANCH_SUMMARY_RESERVE_TOKENS: Int = 16_384
    const val BRANCH_SUMMARY_SKIP_PROMPT: Boolean = false
    const val RETRY_ENABLED: Boolean = true
    const val RETRY_MAX_RETRIES: Int = 3
    const val RETRY_BASE_DELAY_MS: Long = 2_000L
    const val RETRY_MAX_AGENT_DELAY_MS: Long = 60_000L
    const val RETRY_PROVIDER_MAX_RETRIES: Int = 0
    const val RETRY_PROVIDER_MAX_RETRY_DELAY_MS: Long = 60_000L
    val TRANSPORT: TransportMode = TransportMode.AUTO
    const val HTTP_IDLE_TIMEOUT_MS: Long = 300_000L
    val DEFAULT_PROJECT_TRUST: DefaultProjectTrust = DefaultProjectTrust.ASK
    const val ENABLE_SKILL_COMMANDS: Boolean = true
    const val NO_CONTEXT_FILES: Boolean = false
    const val HIDE_THINKING_BLOCK: Boolean = false
    const val QUIET_STARTUP: Boolean = false
}

/** Immutable resolved settings with per-setting origin and scoped resource metadata. */
data class EffectiveSettings(
    val defaultProvider: String?,
    val defaultModel: String?,
    val defaultThinkingLevel: ThinkingLevel?,
    val modelThinkingLevels: Map<String, ThinkingLevel>,
    val enabledModels: List<String>?,
    val steeringMode: QueueDeliveryMode,
    val followUpMode: QueueDeliveryMode,
    val compaction: CompactionSettings,
    val branchSummary: BranchSummarySettings,
    val retry: RetrySettings,
    val transport: TransportMode,
    val httpProxy: String?,
    val httpIdleTimeoutMs: Long,
    val defaultTools: List<String>,
    val defaultProjectTrust: DefaultProjectTrust,
    val sessionDir: String?,
    val enableSkillCommands: Boolean,
    val skills: List<String>,
    val prompts: List<String>,
    val extensions: List<String>,
    val themes: List<String>,
    val packages: List<String>,
    val noContextFiles: Boolean,
    val shellPath: String?,
    val shellCommandPrefix: String?,
    val hideThinkingBlock: Boolean,
    val quietStartup: Boolean,
    val scopedSkills: List<ScopedSettingValue<String>>,
    val scopedPrompts: List<ScopedSettingValue<String>>,
    val scopedExtensions: List<ScopedSettingValue<String>>,
    val scopedThemes: List<ScopedSettingValue<String>>,
    val scopedPackages: List<ScopedSettingValue<String>>,
    private val provenances: Map<SettingKey, SettingProvenance>,
    private val modelThinkingLevelProvenances: Map<String, SettingProvenance>,
    private val compactionOverrideProvenances: Map<String, SettingProvenance>,
) {
    /** Returns the [SettingProvenance] for [key]. Every [SettingKey] has an entry. */
    fun provenanceOf(key: SettingKey): SettingProvenance =
        provenances.getValue(key)

    /** Returns the winning [SettingSource] for [key]. */
    fun sourceOf(key: SettingKey): SettingSource =
        provenanceOf(key).source

    /** Returns an immutable snapshot of provenances for all [SettingKey] entries. */
    fun allProvenances(): Map<SettingKey, SettingProvenance> = provenances

    fun modelThinkingLevelSource(provider: String, modelId: String): SettingProvenance? =
        modelThinkingLevelProvenances["$provider/$modelId"]

    fun compactionOverrideSource(provider: String, modelId: String): SettingProvenance? =
        compactionOverrideProvenances["$provider/$modelId"]

    /** Resolves compaction token limits for [provider]/[modelId], applying per-model overrides over defaults. */
    fun compactionTokensFor(provider: String, modelId: String): ResolvedCompactionTokens {
        val modelOverride = compaction.modelOverrides["$provider/$modelId"]
        return ResolvedCompactionTokens(
            enabled = compaction.enabled,
            reserveTokens = modelOverride?.reserveTokens ?: compaction.reserveTokens,
            keepRecentTokens = modelOverride?.keepRecentTokens ?: compaction.keepRecentTokens,
        )
    }

    /**
     * Filters [defaultTools] against the host-authorized tool set so project settings
     * can narrow tool selection without ever escalating host permissions.
     */
    fun resolveAuthorizedTools(authorizedTools: Set<String>): List<String> =
        defaultTools.filter { it in authorizedTools }
}
