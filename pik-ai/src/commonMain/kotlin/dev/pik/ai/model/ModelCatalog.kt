package dev.pik.ai.model

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.getEnv
import kotlin.concurrent.Volatile

/**
 * Calculates catalog cost breakdown from token usage and model per-1M token rates.
 */
public fun calculateCost(model: Model, usage: Usage): UsageCost {
    val inputCost = (model.cost.input / 1_000_000.0) * usage.input
    val outputCost = (model.cost.output / 1_000_000.0) * usage.output
    val cacheReadCost = (model.cost.cacheRead / 1_000_000.0) * usage.cacheRead
    // Anthropic charges 2x base input rate for 1h prompt-cache writes; remaining writes use model.cost.cacheWrite.
    val rawLongWrite = (usage.cacheWrite1h ?: 0L).coerceAtLeast(0L)
    val longWrite = if (usage.cacheWrite > 0L) minOf(rawLongWrite, usage.cacheWrite) else rawLongWrite
    val shortWrite = (usage.cacheWrite - longWrite).coerceAtLeast(0L)
    val cacheWriteCost = (model.cost.cacheWrite * shortWrite + model.cost.input * 2.0 * longWrite) / 1_000_000.0
    val total = if (usage.cost.totalFromProvider == true) {
        usage.cost.total
    } else {
        inputCost + outputCost + cacheReadCost + cacheWriteCost
    }
    return UsageCost(
        input = inputCost,
        output = outputCost,
        cacheRead = cacheReadCost,
        cacheWrite = cacheWriteCost,
        total = total,
        totalFromProvider = usage.cost.totalFromProvider,
    )
}

/**
 * Resolves a default API key for a provider from standard environment variables.
 */
public fun getEnvApiKey(provider: String): String? {
    val envVars = when (provider.lowercase()) {
        KnownProvider.OPENAI -> listOf("OPENAI_API_KEY")
        KnownProvider.ANTHROPIC -> listOf("ANTHROPIC_API_KEY")
        KnownProvider.GOOGLE -> listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")
        KnownProvider.GOOGLE_AI_ULTRA -> emptyList()
        KnownProvider.GOOGLE_VERTEX -> listOf("GOOGLE_CLOUD_API_KEY", "GOOGLE_VERTEX_API_KEY")
        KnownProvider.DEEPSEEK -> listOf("DEEPSEEK_API_KEY")
        KnownProvider.GROQ -> listOf("GROQ_API_KEY")
        KnownProvider.OPENROUTER -> listOf("OPENROUTER_API_KEY")
        KnownProvider.XAI -> listOf("XAI_API_KEY")
        KnownProvider.ZAI -> listOf("ZAI_API_KEY")
        KnownProvider.ZAI_CODING_CN -> listOf("ZAI_CODING_CN_API_KEY")
        KnownProvider.OLLAMA -> listOf("OLLAMA_API_KEY")
        KnownProvider.CODEX_CLI, KnownProvider.CLAUDE_CLI, KnownProvider.AGY_CLI, KnownProvider.ACP_CLI -> emptyList()
        else -> if (isCliProvider(provider)) emptyList() else listOf("${provider.uppercase().replace('-', '_')}_API_KEY")
    }
    return envVars.firstNotNullOfOrNull { name -> getEnv(name)?.takeIf { it.isNotBlank() } }
}

private val ALL_THINKING_LEVELS: List<ThinkingLevel> = listOf(
    ThinkingLevel.OFF,
    ThinkingLevel.MINIMAL,
    ThinkingLevel.LOW,
    ThinkingLevel.MEDIUM,
    ThinkingLevel.HIGH,
    ThinkingLevel.XHIGH,
    ThinkingLevel.MAX,
)

private fun supportsXhighThinking(model: Model): Boolean {
    if (!model.reasoning) return false
    val id = model.id.lowercase()
    return model.api == KnownApi.OPENAI_CODEX_RESPONSES ||
        model.api == KnownApi.CLI_CODEX ||
        model.api == KnownApi.CLI_AGY ||
        id.startsWith("gpt-5") ||
        id.startsWith("gpt-6") ||
        id.contains("codex") ||
        id.contains("grok-4") ||
        ((model.api == KnownApi.ANTHROPIC_MESSAGES || model.api == KnownApi.CLI_CLAUDE) && (
            id.contains("opus-4-7") ||
                id.contains("opus-4.7") ||
                id.contains("opus-4-8") ||
                id.contains("opus-4.8") ||
                id.contains("opus-5") ||
                id.contains("sonnet-5") ||
                id.contains("haiku-5") ||
                id.contains("fable-5") ||
                id.contains("mythos-5")
            ))
}

private fun supportsMaxThinking(model: Model): Boolean {
    if (!model.reasoning) return false
    val id = model.id.lowercase()
    return ((model.api == KnownApi.ANTHROPIC_MESSAGES || model.api == KnownApi.CLI_CLAUDE) &&
        (id == "default" || id == "opus" || id == "sonnet" || id.contains("opus-4") || id.contains("sonnet-4-6") || id.contains("opus-4-6") ||
            id.contains("opus-5") || id.contains("sonnet-5") || id.contains("haiku-5") || id.contains("fable-5") || id.contains("mythos-5"))) ||
        (model.api == KnownApi.CLI_CODEX && (id == "default" || id.startsWith("gpt-6") || id.startsWith("gpt-5.6"))) ||
        id.startsWith("gpt-6")
}

/**
 * Returns supported thinking levels for a given model.
 */
public fun availableThinkingLevels(model: Model): List<ThinkingLevel> {
    if (!model.reasoning) return listOf(ThinkingLevel.OFF)
    val explicitMap = model.thinkingLevelMap
    if (explicitMap != null) {
        return ALL_THINKING_LEVELS.filter { level ->
            if (level in explicitMap) {
                explicitMap[level] != null
            } else {
                level != ThinkingLevel.XHIGH && level != ThinkingLevel.MAX
            }
        }
    }
    return buildList {
        add(ThinkingLevel.OFF)
        add(ThinkingLevel.MINIMAL)
        add(ThinkingLevel.LOW)
        add(ThinkingLevel.MEDIUM)
        add(ThinkingLevel.HIGH)
        if (supportsXhighThinking(model)) add(ThinkingLevel.XHIGH)
        if (supportsMaxThinking(model)) add(ThinkingLevel.MAX)
    }
}

public fun clampThinkingLevel(model: Model, level: ThinkingLevel): ThinkingLevel {
    val available = availableThinkingLevels(model)
    if (level in available) return level
    val requestedIdx = ALL_THINKING_LEVELS.indexOf(level)
    if (requestedIdx < 0) return available.firstOrNull() ?: ThinkingLevel.OFF
    for (i in requestedIdx until ALL_THINKING_LEVELS.size) {
        if (ALL_THINKING_LEVELS[i] in available) return ALL_THINKING_LEVELS[i]
    }
    for (i in requestedIdx - 1 downTo 0) {
        if (ALL_THINKING_LEVELS[i] in available) return ALL_THINKING_LEVELS[i]
    }
    return available.firstOrNull() ?: ThinkingLevel.OFF
}

/**
 * Built-in curated catalog aligned with TS Pi: latest 2 generations for the Big Three
 * (Anthropic, OpenAI, Google; plus Google AI Ultra's fixed 5-model plan), strictly up to
 * 2 latest models for non-Big-Three providers, and fallback entries for local CLI backends.
 */
public object BuiltInModels {
    private val claude55NoOffThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to "max",
    )

    private val claude55WithOffThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to "max",
    )

    private val claudeFableThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to "max",
    )

    private val claude5AdaptiveNoTempCompat: ModelCompat = ModelCompat(
        forceAdaptiveThinking = true,
        supportsTemperature = false,
        supportsMidConvoSystemMessages = true,
    )

    private val claudeFableCompat: ModelCompat = ModelCompat(
        forceAdaptiveThinking = true,
        supportsMidConvoSystemMessages = true,
    )

    private val openAiGpt6NoOffThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to "max",
    )

    private val openAiCodexGpt6ThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to "low",
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to "max",
    )

    private val openAiGpt6Compat: ModelCompat = ModelCompat(
        supportsMidConvoSystemMessages = true,
    )

    private val googleLevelCompat: ModelCompat = ModelCompat(
        thinkingConfig = "level",
    )

    private val googleUltraMinimalToXhigh: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to "minimal",
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to null,
    )

    private val googleUltraGemini4Xhigh: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to null,
    )

    private val googleUltraGemini4: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to null,
        ThinkingLevel.MAX to null,
    )

    private val googleUltraFlashLite: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to "minimal",
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to null,
        ThinkingLevel.MAX to null,
    )

    private val deepSeekV4ProThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to null,
        ThinkingLevel.MEDIUM to null,
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.MAX to "max",
    )

    private val deepSeekV4FlashThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to null,
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.MAX to "max",
    )

    private val deepSeekProCompat: ModelCompat = ModelCompat(
        supportsDeveloperRole = false,
        maxTokensField = "max_tokens",
        supportsReasoningEffort = true,
        reasoningField = "reasoning_content",
        thinkingFormat = "deepseek",
        supportsStore = false,
        requiresReasoningContentOnAssistantMessages = true,
    )

    private val deepSeekFlashCompat: ModelCompat = deepSeekProCompat.copy(
        supportsMidConvoSystemMessages = true,
    )

    private val groqGptOssThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to null,
        ThinkingLevel.MAX to null,
    )

    private val groqQwenThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to "none",
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to null,
        ThinkingLevel.MAX to null,
    )

    private val groqCompletionsCompat: ModelCompat = ModelCompat(
        supportsDeveloperRole = false,
        maxTokensField = "max_tokens",
        supportsReasoningEffort = true,
    )

    private val xaiGrok4ThinkingMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to "medium",
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to "xhigh",
        ThinkingLevel.MAX to null,
    )

    private val zaiThinkingLevelMap: Map<ThinkingLevel, String?> = mapOf(
        ThinkingLevel.OFF to null,
        ThinkingLevel.MINIMAL to null,
        ThinkingLevel.LOW to "low",
        ThinkingLevel.MEDIUM to null,
        ThinkingLevel.HIGH to "high",
        ThinkingLevel.XHIGH to null,
        ThinkingLevel.MAX to "max",
    )

    private val zaiCompletionsCompat: ModelCompat = ModelCompat(
        supportsDeveloperRole = false,
        maxTokensField = "max_tokens",
        supportsReasoningEffort = true,
        reasoningField = "reasoning_content",
        thinkingFormat = "zai",
        zaiToolStream = true,
        supportsStore = false,
    )

    private fun zaiCodingPlanCatalog(provider: String, baseUrl: String): List<Model> = listOf(
        Model(
            id = "glm-5.4",
            name = "GLM-5.4",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = provider,
            baseUrl = baseUrl,
            reasoning = true,
            thinkingLevelMap = zaiThinkingLevelMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 1.4, output = 4.4, cacheRead = 0.26, cacheWrite = 0.0),
            contextWindow = 1_000_000,
            maxTokens = 131_072,
            compat = zaiCompletionsCompat,
        ),
        Model(
            id = "glm-5.3",
            name = "GLM-5.3",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = provider,
            baseUrl = baseUrl,
            reasoning = true,
            thinkingLevelMap = zaiThinkingLevelMap,
            input = listOf(ModelInputModality.TEXT),
            cost = ModelCost(input = 1.4, output = 4.4, cacheRead = 0.26, cacheWrite = 0.0),
            contextWindow = 1_000_000,
            maxTokens = 131_072,
            compat = zaiCompletionsCompat,
        ),
    )

    /** Z.AI Global GLM Coding Plan models (`https://api.z.ai/api/coding/paas/v4`). */
    public val zai: List<Model> = zaiCodingPlanCatalog(
        provider = KnownProvider.ZAI,
        baseUrl = "https://api.z.ai/api/coding/paas/v4",
    )

    /** Z.AI China GLM Coding Plan models (`https://open.bigmodel.cn/api/coding/paas/v4`). */
    public val zaiCodingCn: List<Model> = zaiCodingPlanCatalog(
        provider = KnownProvider.ZAI_CODING_CN,
        baseUrl = "https://open.bigmodel.cn/api/coding/paas/v4",
    )

    /**
     * Google AI Ultra plan models served by the Interactions API (`google-interactions`) on the user's
     * monthly plan allowance. `gemini-helium` is listed first as the default model.
     */
    public val googleAiUltra: List<Model> = listOf(
        Model(
            id = "gemini-helium",
            name = "Gemini Helium",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraMinimalToXhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
        Model(
            id = "gemini-4-hydrogen",
            name = "Gemini Hydrogen",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
        Model(
            id = "gemini-4-neon",
            name = "Gemini Neon",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
        Model(
            id = "gemini-4-carbon",
            name = "Gemini Carbon",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
        Model(
            id = "gemini-3.5-flash-lite",
            name = "Gemini 3.5 Flash-Lite",
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraFlashLite,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
    )

    /**
     * Fallback `default` entries for local CLI subscription backends (`codex-cli`, `claude-cli`, `agy-cli`).
     * Concrete available models are queried dynamically from each local CLI; when dynamic discovery
     * is unavailable or returns no models, only these `default` fallback entries are exposed.
     */
    public val cliBackends: List<Model> = listOf(
        // Codex CLI (ChatGPT Plus/Pro/Team subscription via local `codex`)
        Model(
            id = "default",
            name = "Codex CLI (Default)",
            api = KnownApi.CLI_CODEX,
            provider = KnownProvider.CODEX_CLI,
            baseUrl = "",
            reasoning = true,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 272_000,
            maxTokens = 128_000,
        ),
        // Claude Code CLI (Claude Pro/Max subscription via local `claude`)
        Model(
            id = "default",
            name = "Claude CLI (Default)",
            api = KnownApi.CLI_CLAUDE,
            provider = KnownProvider.CLAUDE_CLI,
            baseUrl = "",
            reasoning = true,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 200_000,
            maxTokens = 64_000,
        ),
        // Antigravity CLI (Google AI / Workspace subscription via local `agy`)
        Model(
            id = "default",
            name = "Antigravity CLI (Default)",
            api = KnownApi.CLI_AGY,
            provider = KnownProvider.AGY_CLI,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
        ),
    )

    private val cliDefaultByProvider: Map<String, Model> =
        cliBackends.associateBy { it.provider.lowercase() }

    /**
     * Returns the fallback `default` model for a CLI provider (`codex-cli`, `claude-cli`, `agy-cli`,
     * or `acp-*`), or `null` for non-CLI providers.
     */
    public fun cliDefaultModelFor(provider: String, defaultModelId: String = "default"): Model? {
        val norm = provider.lowercase()
        cliDefaultByProvider[norm]?.let { base ->
            return if (defaultModelId.equals(base.id, ignoreCase = true)) base else base.copy(id = defaultModelId)
        }
        if (norm == KnownProvider.ACP_CLI || norm.startsWith("acp-")) {
            val label = norm.removePrefix("acp-").ifBlank { "ACP" }
            return Model(
                id = defaultModelId,
                name = "$label (ACP CLI)",
                api = KnownApi.CLI_ACP,
                provider = norm,
                baseUrl = "",
                reasoning = true,
                input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                cost = ModelCost(0.0, 0.0, 0.0, 0.0),
            )
        }
        return null
    }

    public val all: List<Model> = listOf(
        // Anthropic (latest 2 generations: 5.6 / 5.5, plus Fable 5.2 / 5.1)
        Model(
            id = "claude-opus-5-6",
            name = "Claude Opus 5.6",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claude55NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 4.0, output = 20.0, cacheRead = 0.2, cacheWrite = 5.0),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claude5AdaptiveNoTempCompat,
        ),
        Model(
            id = "claude-sonnet-5-6",
            name = "Claude Sonnet 5.6",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claude55NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 10.0, cacheRead = 0.1, cacheWrite = 2.5),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claude5AdaptiveNoTempCompat,
        ),
        Model(
            id = "claude-opus-5-5",
            name = "Claude Opus 5.5",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claude55NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 4.0, output = 20.0, cacheRead = 0.2, cacheWrite = 5.0),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claude5AdaptiveNoTempCompat,
        ),
        Model(
            id = "claude-sonnet-5-5",
            name = "Claude Sonnet 5.5",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claude55NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 10.0, cacheRead = 0.1, cacheWrite = 2.5),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claude5AdaptiveNoTempCompat,
        ),
        Model(
            id = "claude-haiku-5-5",
            name = "Claude Haiku 5.5",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claude55WithOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 0.1, output = 0.5, cacheRead = 0.01, cacheWrite = 0.125),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claude5AdaptiveNoTempCompat,
        ),
        Model(
            id = "claude-fable-5-2",
            name = "Claude Fable 5.2",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claudeFableThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 8.0, output = 40.0, cacheRead = 0.2, cacheWrite = 10.0),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claudeFableCompat,
        ),
        Model(
            id = "claude-fable-5-1",
            name = "Claude Fable 5.1",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            thinkingLevelMap = claudeFableThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 10.0, output = 50.0, cacheRead = 0.25, cacheWrite = 12.5),
            contextWindow = 1_000_000,
            maxTokens = 128_000,
            compat = claudeFableCompat,
        ),
        // OpenAI (latest 2 generations: 6.3 / 6.2; supports API keys and Sign in with ChatGPT OAuth)
        Model(
            id = "gpt-6.3-astra",
            name = "GPT-6.3 Astra",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = true,
            thinkingLevelMap = openAiGpt6NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 8.0, output = 40.0, cacheRead = 0.4, cacheWrite = 10.0),
            contextWindow = 272_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        Model(
            id = "gpt-6.2-sol",
            name = "GPT-6.2 Sol",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = true,
            thinkingLevelMap = openAiGpt6NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 10.0, cacheRead = 0.1, cacheWrite = 2.5),
            contextWindow = 272_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        Model(
            id = "gpt-6.2-astra",
            name = "GPT-6.2 Astra",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = true,
            thinkingLevelMap = openAiGpt6NoOffThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 8.0, output = 40.0, cacheRead = 0.4, cacheWrite = 10.0),
            contextWindow = 272_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        // OpenAI Codex (latest 2 generations: 6.3 / 6.2; ChatGPT Plus/Pro OAuth subscription)
        Model(
            id = "gpt-6.3-astra",
            name = "GPT-6.3 Astra",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
            reasoning = true,
            thinkingLevelMap = openAiCodexGpt6ThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 8.0, output = 40.0, cacheRead = 0.4, cacheWrite = 10.0),
            contextWindow = 272_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        Model(
            id = "gpt-6.2-sol",
            name = "GPT-6.2 Sol",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
            reasoning = true,
            thinkingLevelMap = openAiCodexGpt6ThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 10.0, cacheRead = 0.1, cacheWrite = 2.5),
            contextWindow = 500_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        Model(
            id = "gpt-6.2-astra",
            name = "GPT-6.2 Astra",
            api = KnownApi.OPENAI_CODEX_RESPONSES,
            provider = KnownProvider.OPENAI_CODEX,
            baseUrl = "https://chatgpt.com/backend-api",
            reasoning = true,
            thinkingLevelMap = openAiCodexGpt6ThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 8.0, output = 40.0, cacheRead = 0.4, cacheWrite = 10.0),
            contextWindow = 272_000,
            maxTokens = 128_000,
            compat = openAiGpt6Compat,
        ),
        // Google Gemini (latest 2 generations: Helium / 4)
        Model(
            id = "gemini-helium",
            name = "Gemini Helium",
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraMinimalToXhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 1.5, output = 7.5, cacheRead = 0.075, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-neon",
            name = "Gemini 4 Neon",
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 3.0, output = 15.0, cacheRead = 0.15, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-hydrogen",
            name = "Gemini 4 Hydrogen",
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 1.5, output = 7.5, cacheRead = 0.075, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-carbon",
            name = "Gemini 4 Carbon",
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 4.0, output = 20.0, cacheRead = 0.2, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
    ) + googleAiUltra + listOf(
        // Google Vertex AI (latest 2 generations available on Vertex: 4 / 3.8)
        Model(
            id = "gemini-4-neon",
            name = "Gemini 4 Neon (Vertex AI)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 3.0, output = 15.0, cacheRead = 0.15, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-hydrogen",
            name = "Gemini 4 Hydrogen (Vertex AI)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4Xhigh,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 1.5, output = 7.5, cacheRead = 0.075, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-carbon",
            name = "Gemini 4 Carbon (Vertex AI)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 4.0, output = 20.0, cacheRead = 0.2, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-4-argon",
            name = "Gemini 4 Argon (Vertex AI)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 4.0, output = 20.0, cacheRead = 0.2, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        Model(
            id = "gemini-3.8-flash",
            name = "Gemini 3.8 Flash (Vertex AI)",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
            thinkingLevelMap = googleUltraGemini4,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 1.5, output = 7.5, cacheRead = 0.15, cacheWrite = 0.0),
            contextWindow = 1_048_576,
            maxTokens = 65_536,
            compat = googleLevelCompat,
        ),
        // DeepSeek (latest 2 models: V4 Pro & V4.1 Flash)
        Model(
            id = "deepseek-v4-pro",
            name = "DeepSeek V4 Pro",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.DEEPSEEK,
            baseUrl = "https://api.deepseek.com",
            reasoning = true,
            thinkingLevelMap = deepSeekV4ProThinkingMap,
            input = listOf(ModelInputModality.TEXT),
            cost = ModelCost(input = 1.32, output = 3.96, cacheRead = 0.044, cacheWrite = 0.0),
            contextWindow = 1_000_000,
            maxTokens = 384_000,
            compat = deepSeekProCompat,
        ),
        Model(
            id = "deepseek-flash",
            name = "DeepSeek V4.1 Flash",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.DEEPSEEK,
            baseUrl = "https://api.deepseek.com",
            reasoning = true,
            thinkingLevelMap = deepSeekV4FlashThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 0.3, output = 1.2, cacheRead = 0.006, cacheWrite = 0.0),
            contextWindow = 1_000_000,
            maxTokens = 384_000,
            compat = deepSeekFlashCompat,
        ),
        // Groq (latest 2 models)
        Model(
            id = "openai/gpt-oss-120b",
            name = "GPT OSS 120B",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.GROQ,
            baseUrl = "https://api.groq.com/openai/v1",
            reasoning = true,
            thinkingLevelMap = groqGptOssThinkingMap,
            input = listOf(ModelInputModality.TEXT),
            cost = ModelCost(input = 0.33, output = 0.71, cacheRead = 0.17, cacheWrite = 0.0),
            contextWindow = 131_072,
            maxTokens = 65_536,
            compat = groqCompletionsCompat,
        ),
        Model(
            id = "qwen/qwen3.8-27b",
            name = "Qwen3.8 27B",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.GROQ,
            baseUrl = "https://api.groq.com/openai/v1",
            reasoning = true,
            thinkingLevelMap = groqQwenThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 0.8, output = 4.0, cacheRead = 0.0, cacheWrite = 0.0),
            contextWindow = 131_072,
            maxTokens = 16_384,
            compat = groqCompletionsCompat,
        ),
        // xAI (latest 2 models on OpenAI Responses API)
        Model(
            id = "grok-4.7",
            name = "Grok 4.7",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.XAI,
            baseUrl = "https://api.x.ai/v1",
            reasoning = true,
            thinkingLevelMap = xaiGrok4ThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 6.0, cacheRead = 0.5, cacheWrite = 0.0),
            contextWindow = 500_000,
            maxTokens = 500_000,
        ),
        Model(
            id = "grok-4.6",
            name = "Grok 4.6",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.XAI,
            baseUrl = "https://api.x.ai/v1",
            reasoning = true,
            thinkingLevelMap = xaiGrok4ThinkingMap,
            input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            cost = ModelCost(input = 2.0, output = 6.0, cacheRead = 0.5, cacheWrite = 0.0),
            contextWindow = 500_000,
            maxTokens = 500_000,
        ),
    ) + zai + zaiCodingCn + cliBackends

    public val defaultModelIdByProvider: Map<String, String> = linkedMapOf(
        KnownProvider.ANTHROPIC to "claude-opus-5-6",
        KnownProvider.OPENAI to "gpt-6.2-sol",
        KnownProvider.OPENAI_CODEX to "gpt-6.2-sol",
        KnownProvider.GOOGLE to "gemini-helium",
        KnownProvider.GOOGLE_AI_ULTRA to "gemini-helium",
        KnownProvider.GOOGLE_VERTEX to "gemini-4-neon",
        KnownProvider.DEEPSEEK to "deepseek-v4-pro",
        KnownProvider.GROQ to "openai/gpt-oss-120b",
        KnownProvider.XAI to "grok-4.7",
        KnownProvider.ZAI to "glm-5.4",
        KnownProvider.ZAI_CODING_CN to "glm-5.4",
        KnownProvider.CODEX_CLI to "default",
        KnownProvider.CLAUDE_CLI to "default",
        KnownProvider.AGY_CLI to "default",
    )

    public val unknownModel: Model = Model(
        id = "unknown",
        name = "unknown",
        api = "unknown",
        provider = "unknown",
        baseUrl = "",
        reasoning = false,
        input = emptyList(),
        cost = ModelCost(),
        contextWindow = 0,
        maxTokens = 0,
    )
}

/**
 * In-memory registry of known and custom models with API key resolution.
 */
public class ModelRegistry(
    initialModels: List<Model> = BuiltInModels.all,
    apiKeyOverrides: MutableMap<String, String> = mutableMapOf(),
    authAvailabilityChecker: ((String) -> Boolean)? = null,
) {
    private val lock: PikLock = createPikLock()
    private val apiKeyOverrides: MutableMap<String, String> = LinkedHashMap<String, String>().apply {
        for ((k, v) in apiKeyOverrides) put(k.lowercase(), v)
    }
    private val modelsByProvider = LinkedHashMap<String, LinkedHashMap<String, Model>>()
    @Volatile
    private var authAvailabilityChecker: ((String) -> Boolean)? = authAvailabilityChecker

    init {
        initialModels.forEach(::register)
    }

    public fun register(model: Model) {
        val normProvider = model.provider.lowercase()
        val normId = model.id.lowercase()
        lock.withLock {
            modelsByProvider.getOrPut(normProvider) { LinkedHashMap() }[normId] = model
        }
    }

    /**
     * Atomically replaces all registered models for [provider] with [newModels], preserving the
     * provider's original slot position in the catalog order when it was already present.
     */
    public fun replaceProviderModels(provider: String, newModels: List<Model>) {
        replaceProviderModelsIfChanged(provider, newModels)
    }

    /**
     * Atomically replaces all registered models for [provider] with [newModels] in `O(|newModels|)`
     * time while preserving the provider's original catalog slot position. Returns `false` with
     * zero mutation or allocation when the provider's ordered model list is already structurally
     * identical.
     */
    public fun replaceProviderModelsIfChanged(provider: String, newModels: List<Model>): Boolean {
        val normProvider = provider.lowercase()
        return lock.withLock {
            val existingBucket = modelsByProvider[normProvider]
            if (existingBucket != null && existingBucket.size == newModels.size) {
                var same = true
                val iter = existingBucket.entries.iterator()
                for (m in newModels) {
                    if (!iter.hasNext()) {
                        same = false
                        break
                    }
                    val (existingId, existingModel) = iter.next()
                    if (existingModel !== m && (
                        !m.provider.equals(normProvider, ignoreCase = true) ||
                            existingId != m.id.lowercase() ||
                            existingModel != m
                        )
                    ) {
                        same = false
                        break
                    }
                }
                if (same) return@withLock false
            }
            if (newModels.isEmpty()) {
                return@withLock modelsByProvider.remove(normProvider) != null
            }
            val targetBucket = existingBucket ?: LinkedHashMap<String, Model>(newModels.size * 2).also {
                modelsByProvider[normProvider] = it
            }
            targetBucket.clear()
            for (m in newModels) {
                val p = m.provider.lowercase()
                if (p == normProvider) {
                    targetBucket[m.id.lowercase()] = m
                } else {
                    modelsByProvider.getOrPut(p) { LinkedHashMap() }[m.id.lowercase()] = m
                }
            }
            if (targetBucket.isEmpty()) {
                modelsByProvider.remove(normProvider)
            }
            true
        }
    }

    public fun getAll(provider: String? = null): List<Model> = lock.withLock {
        if (provider == null) {
            var total = 0
            for (bucket in modelsByProvider.values) total += bucket.size
            val out = ArrayList<Model>(total)
            for (bucket in modelsByProvider.values) {
                out.addAll(bucket.values)
            }
            out
        } else {
            modelsByProvider[provider.lowercase()]?.values?.toList().orEmpty()
        }
    }

    public fun find(provider: String, modelId: String): Model? = lock.withLock {
        modelsByProvider[provider.lowercase()]?.get(modelId.lowercase())
    }

    /**
     * Returns the curated default model for [provider] when registered, falling back to the
     * first registered model for that provider.
     */
    public fun findDefaultForProvider(provider: String): Model? {
        val normProvider = provider.lowercase()
        val preferredId = BuiltInModels.defaultModelIdByProvider[normProvider]
        return lock.withLock {
            val bucket = modelsByProvider[normProvider] ?: return@withLock null
            if (preferredId != null) {
                bucket[preferredId.lowercase()]?.let { return@withLock it }
            }
            bucket.values.firstOrNull()
        }
    }

    /**
     * Returns true when at least one non-local/non-mock/non-CLI remote provider has configured credentials.
     */
    public fun hasAuthenticatedRemoteProvider(): Boolean {
        val remoteProviders = lock.withLock {
            val out = ArrayList<String>(modelsByProvider.size)
            for ((p, bucket) in modelsByProvider) {
                if (bucket.isNotEmpty() && p != KnownProvider.OLLAMA && p != KnownProvider.FAUX && !isCliProvider(p)) {
                    out.add(p)
                }
            }
            out
        }
        return remoteProviders.any { isProviderAvailable(it) }
    }

    /**
     * Picks the preferred initial model from currently available providers, prioritizing
     * authenticated remote providers, then available CLI backends, over unconditionally-available
     * local/mock providers (`ollama`, `faux`) and honoring [BuiltInModels.defaultModelIdByProvider].
     */
    public fun getPreferredAvailableModel(): Model? {
        val available = getAvailable()
        if (available.isEmpty()) return null
        val remote = available.filterNot { model ->
            val p = model.provider.lowercase()
            p == KnownProvider.OLLAMA || p == KnownProvider.FAUX || isCliProvider(p)
        }
        val cliAvailable = if (remote.isEmpty()) {
            available.filter { isCliProvider(it.provider) }
        } else {
            emptyList()
        }
        val candidates = when {
            remote.isNotEmpty() -> remote
            cliAvailable.isNotEmpty() -> cliAvailable
            else -> available
        }
        val firstProvider = candidates.first().provider
        val preferredId = BuiltInModels.defaultModelIdByProvider[firstProvider.lowercase()]
        if (preferredId != null) {
            candidates.firstOrNull {
                it.provider.equals(firstProvider, ignoreCase = true) && it.id.equals(preferredId, ignoreCase = true)
            }?.let { return it }
        }
        return candidates.first()
    }

    /**
     * Resolves a model spec (`provider/modelId` or bare `modelId`), optionally falling back to
     * creating an OpenAI-compatible model definition when `baseUrl` is supplied.
     */
    public fun resolve(
        spec: String,
        providerHint: String? = null,
        baseUrlOverride: String? = null,
        apiOverride: String? = null,
    ): Model? {
        val slash = spec.indexOf('/')
        val (provider, modelId) = if (slash > 0 && providerHint == null) {
            spec.substring(0, slash) to spec.substring(slash + 1)
        } else if (slash > 0 && providerHint != null && spec.substring(0, slash).equals(providerHint, ignoreCase = true)) {
            providerHint to spec.substring(slash + 1)
        } else {
            providerHint to spec
        }

        var directFound: Model? = null
        var bareCandidates: List<Model>? = null
        lock.withLock {
            if (providerHint != null) {
                val bucket = modelsByProvider[providerHint.lowercase()]
                directFound = bucket?.get(spec.lowercase())
                    ?: if (modelId != spec) bucket?.get(modelId.lowercase()) else null
            } else if (provider != null) {
                // Prefer explicit provider/modelId O(1) lookup first so direct providers (e.g.
                // anthropic/claude-sonnet-4-5) are never hijacked by slash-bearing IDs on other providers,
                // then fall back to exact slash-bearing IDs (e.g. meta-llama/llama-3.3-70b).
                val direct = modelsByProvider[provider.lowercase()]?.get(modelId.lowercase())
                if (direct != null) {
                    directFound = direct
                } else {
                    val specLower = spec.lowercase()
                    bareCandidates = modelsByProvider.values.mapNotNull { it[specLower] }
                }
            } else {
                val specLower = spec.lowercase()
                bareCandidates = modelsByProvider.values.mapNotNull { it[specLower] }
            }
        }
        val found = directFound ?: bareCandidates?.let { candidates ->
            if (candidates.size <= 1) {
                candidates.firstOrNull()
            } else {
                candidates.firstOrNull { isProviderAvailable(it.provider) } ?: candidates.first()
            }
        }

        if (found != null) {
            return found.copy(
                baseUrl = baseUrlOverride ?: found.baseUrl,
                api = apiOverride ?: found.api,
            )
        }

        val resolvedProvider = provider ?: KnownProvider.OPENAI
        val resolvedApi = apiOverride ?: defaultApiForProvider(resolvedProvider)
        val resolvedBaseUrl = baseUrlOverride ?: defaultBaseUrlForProvider(resolvedProvider) ?: return null
        val isCli = isCliApi(resolvedApi)
        if (isCli) {
            val cliTemplate = BuiltInModels.cliDefaultModelFor(resolvedProvider)
            if (modelId.equals("default", ignoreCase = true) && cliTemplate != null) {
                return cliTemplate.copy(
                    api = resolvedApi,
                    baseUrl = resolvedBaseUrl,
                )
            }
            return Model(
                id = modelId,
                name = modelId,
                api = resolvedApi,
                provider = resolvedProvider,
                baseUrl = resolvedBaseUrl,
                reasoning = true,
                input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                cost = ModelCost(),
                contextWindow = cliTemplate?.contextWindow ?: 128_000,
                maxTokens = cliTemplate?.maxTokens ?: 16_384,
            )
        }
        return Model(
            id = modelId,
            name = modelId,
            api = resolvedApi,
            provider = resolvedProvider,
            baseUrl = resolvedBaseUrl,
            reasoning = false,
            input = listOf(ModelInputModality.TEXT),
            cost = ModelCost(),
        )
    }

    public fun setApiKey(provider: String, apiKey: String) {
        lock.withLock {
            apiKeyOverrides[provider.lowercase()] = apiKey
        }
    }

    public fun getApiKeyOverride(provider: String): String? = lock.withLock {
        apiKeyOverrides[provider.lowercase()]
    }

    public fun resolveApiKey(provider: String): String? =
        getApiKeyOverride(provider) ?: getEnvApiKey(provider)

    /**
     * Installs a synchronous auth availability predicate (e.g. `authManager::isProviderConfiguredSync`)
     * so [getAvailable] recognizes OAuth-stored credentials and Vertex ADC in addition to API keys.
     */
    public fun setAuthAvailabilityChecker(checker: ((String) -> Boolean)?) {
        authAvailabilityChecker = checker
    }

    public fun hasAuthAvailabilityChecker(): Boolean = authAvailabilityChecker != null

    public fun isProviderAvailable(provider: String): Boolean {
        val norm = provider.lowercase()
        if (norm == KnownProvider.OLLAMA || norm == KnownProvider.FAUX) return true
        if (resolveApiKey(provider) != null) return true
        return authAvailabilityChecker?.invoke(provider) == true
    }

    public fun getAvailable(): List<Model> {
        val buckets = lock.withLock {
            modelsByProvider.entries.map { (p, b) -> p to b.values.toList() }
        }
        val out = ArrayList<Model>()
        for ((providerKey, list) in buckets) {
            if (list.isEmpty()) continue
            val sampleProvider = list.first().provider
            if (isProviderAvailable(sampleProvider)) {
                out.addAll(list)
            } else if (providerKey != sampleProvider.lowercase() && isProviderAvailable(providerKey)) {
                out.addAll(list)
            }
        }
        return out
    }

    private fun defaultApiForProvider(provider: String): String = when (provider.lowercase()) {
        KnownProvider.OPENAI -> KnownApi.OPENAI_RESPONSES
        KnownProvider.OPENAI_CODEX -> KnownApi.OPENAI_CODEX_RESPONSES
        KnownProvider.ANTHROPIC -> KnownApi.ANTHROPIC_MESSAGES
        KnownProvider.GOOGLE -> KnownApi.GOOGLE_GENERATIVE_AI
        KnownProvider.GOOGLE_AI_ULTRA -> KnownApi.GOOGLE_INTERACTIONS
        KnownProvider.GOOGLE_VERTEX -> KnownApi.GOOGLE_VERTEX
        KnownProvider.XAI -> KnownApi.OPENAI_RESPONSES
        KnownProvider.CODEX_CLI -> KnownApi.CLI_CODEX
        KnownProvider.CLAUDE_CLI -> KnownApi.CLI_CLAUDE
        KnownProvider.AGY_CLI -> KnownApi.CLI_AGY
        KnownProvider.ACP_CLI -> KnownApi.CLI_ACP
        else -> if (provider.lowercase().startsWith("acp-")) KnownApi.CLI_ACP else KnownApi.OPENAI_COMPLETIONS
    }

    private fun defaultBaseUrlForProvider(provider: String): String? = when (provider.lowercase()) {
        KnownProvider.OPENAI -> "https://api.openai.com/v1"
        KnownProvider.OPENAI_CODEX -> "https://chatgpt.com/backend-api"
        KnownProvider.ANTHROPIC -> "https://api.anthropic.com"
        KnownProvider.GOOGLE -> "https://generativelanguage.googleapis.com/v1beta"
        KnownProvider.GOOGLE_AI_ULTRA -> "https://generativelanguage.googleapis.com/v1beta"
        KnownProvider.GOOGLE_VERTEX -> ""
        KnownProvider.DEEPSEEK -> "https://api.deepseek.com"
        KnownProvider.GROQ -> "https://api.groq.com/openai/v1"
        KnownProvider.OPENROUTER -> "https://openrouter.ai/api/v1"
        KnownProvider.XAI -> "https://api.x.ai/v1"
        KnownProvider.ZAI -> "https://api.z.ai/api/coding/paas/v4"
        KnownProvider.ZAI_CODING_CN -> "https://open.bigmodel.cn/api/coding/paas/v4"
        KnownProvider.OLLAMA -> "http://localhost:11434/v1"
        KnownProvider.CODEX_CLI, KnownProvider.CLAUDE_CLI, KnownProvider.AGY_CLI, KnownProvider.ACP_CLI -> ""
        else -> if (provider.lowercase().startsWith("acp-")) "" else null
    }
}
