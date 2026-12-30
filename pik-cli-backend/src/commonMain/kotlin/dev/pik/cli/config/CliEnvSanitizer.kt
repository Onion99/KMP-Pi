package dev.pik.cli.config

import dev.pik.ai.model.KnownProvider

public data class SanitizedEnvPlan(
    val removeKeys: Set<String>,
    val overrideEnv: Map<String, String>,
)

/**
 * Builds child-process environment hygiene plans that prevent accidental pay-as-you-go API billing
 * for subscription CLI users, block nested CLI recursion errors, and keep stdout free of ANSI codes.
 */
public object CliEnvSanitizer {
    private val CODEX_BILLING_KEYS = setOf(
        "OPENAI_API_KEY",
        "OPENAI_BASE_URL",
        "OPENAI_ORG_ID",
        "OPENAI_PROJECT",
        "CODEX_API_KEY",
    )

    private val CLAUDE_BILLING_KEYS = setOf(
        "ANTHROPIC_API_KEY",
        "ANTHROPIC_AUTH_TOKEN",
        "ANTHROPIC_BASE_URL",
        "CLAUDE_API_KEY",
    )

    private val AGY_BILLING_KEYS = setOf(
        "GEMINI_API_KEY",
        "GOOGLE_API_KEY",
        "GOOGLE_CLOUD_API_KEY",
        "GOOGLE_VERTEX_API_KEY",
        "GOOGLE_GENAI_USE_VERTEXAI",
    )

    public val ALWAYS_STRIP_KEYS: Set<String> = setOf(
        "CLAUDECODE",
        "CLAUDE_CODE_ENTRYPOINT",
        "CLAUDE_CODE_SSE_PORT",
    )

    public val HYGIENE_ENV: Map<String, String> = linkedMapOf(
        "NO_COLOR" to "1",
        "FORCE_COLOR" to "0",
        "CLICOLOR" to "0",
        "TERM" to "dumb",
        "PYTHONUTF8" to "1",
    )

    public fun subscriptionStripKeysFor(providerId: String): Set<String> = when (providerId.lowercase()) {
        KnownProvider.CODEX_CLI -> CODEX_BILLING_KEYS
        KnownProvider.CLAUDE_CLI -> CLAUDE_BILLING_KEYS
        KnownProvider.AGY_CLI -> AGY_BILLING_KEYS
        else -> CODEX_BILLING_KEYS + CLAUDE_BILLING_KEYS + AGY_BILLING_KEYS
    }

    public fun buildPlan(
        providerId: String,
        envPolicy: CliEnvPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
        extraEnv: Map<String, String> = emptyMap(),
    ): SanitizedEnvPlan {
        val removeKeys = LinkedHashSet<String>()
        removeKeys.addAll(ALWAYS_STRIP_KEYS)
        if (envPolicy == CliEnvPolicy.SUBSCRIPTION_ONLY) {
            removeKeys.addAll(subscriptionStripKeysFor(providerId))
        }
        // User-configured extraEnv takes highest precedence (re-applied after stripping).
        for (k in extraEnv.keys) {
            removeKeys.removeAll { it.equals(k, ignoreCase = true) }
        }
        val overrides = LinkedHashMap<String, String>(HYGIENE_ENV.size + extraEnv.size)
        overrides.putAll(HYGIENE_ENV)
        overrides.putAll(extraEnv)
        return SanitizedEnvPlan(removeKeys = removeKeys, overrideEnv = overrides)
    }

    /**
     * Applies [plan] to an ambient environment snapshot (useful for testing and non-JVM runners).
     */
    public fun applyToMap(
        ambient: Map<String, String>,
        plan: SanitizedEnvPlan,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((k, v) in ambient) {
            if (plan.removeKeys.none { it.equals(k, ignoreCase = true) }) {
                result[k] = v
            }
        }
        for ((k, v) in plan.overrideEnv) {
            val existingKey = result.keys.firstOrNull { it.equals(k, ignoreCase = true) }
            if (existingKey != null && existingKey != k) {
                result.remove(existingKey)
            }
            result[k] = v
        }
        return result
    }
}
