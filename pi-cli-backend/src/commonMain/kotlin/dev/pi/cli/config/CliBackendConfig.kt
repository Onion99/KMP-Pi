package dev.pi.cli.config

import dev.pi.ai.model.KnownProvider
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public enum class CliPermissionPolicy {
    @SerialName("ask") ASK,
    @SerialName("accept-edits") ACCEPT_EDITS,
    @SerialName("auto") AUTO,
    @SerialName("plan") PLAN,
    @SerialName("yolo") YOLO,
    ;

    public companion object {
        public fun parseOrNull(raw: String?): CliPermissionPolicy? = when (raw?.trim()?.lowercase()) {
            "ask", "interactive", "prompt" -> ASK
            "accept-edits", "auto-edit", "acceptedits", "workspace-write" -> ACCEPT_EDITS
            "auto" -> AUTO
            "plan", "read-only", "readonly" -> PLAN
            "yolo", "bypass", "bypass-all", "auto-allow" -> YOLO
            else -> null
        }
    }
}

@Serializable
public enum class CliEnvPolicy {
    @SerialName("subscription-only") SUBSCRIPTION_ONLY,
    @SerialName("inherit") INHERIT,
    ;

    public companion object {
        public fun parseOrNull(raw: String?): CliEnvPolicy? = when (raw?.trim()?.lowercase()) {
            "subscription-only", "subscription", "strip" -> SUBSCRIPTION_ONLY
            "inherit", "keep" -> INHERIT
            else -> null
        }
    }
}

@Serializable
public enum class CliProtocolMode {
    @SerialName("auto") AUTO,
    @SerialName("primary") PRIMARY,
    @SerialName("fallback") FALLBACK,
    @SerialName("acp") ACP,
    @SerialName("stream-json") STREAM_JSON,
    @SerialName("exec") EXEC,
    ;

    public companion object {
        public fun parseOrNull(raw: String?): CliProtocolMode? = when (raw?.trim()?.lowercase()) {
            "auto" -> AUTO
            "primary", "app-server" -> PRIMARY
            "fallback", "oneshot" -> FALLBACK
            "acp" -> ACP
            "stream-json", "stream_json" -> STREAM_JSON
            "exec", "exec-json" -> EXEC
            else -> null
        }
    }
}

@Serializable
public enum class CliMcpMode {
    @SerialName("inherit") INHERIT,
    @SerialName("merge-pi") MERGE_PI,
    ;

    public companion object {
        public fun parseOrNull(raw: String?): CliMcpMode? = when (raw?.trim()?.lowercase()) {
            "inherit" -> INHERIT
            "merge-pi", "forward-pi", "merge" -> MERGE_PI
            else -> null
        }
    }
}

@Serializable
public data class SingleCliBackendConfig(
    val enabled: Boolean = true,
    val command: String? = null,
    val protocol: CliProtocolMode = CliProtocolMode.AUTO,
    val extraArgs: List<String> = emptyList(),
    val extraEnv: Map<String, String> = emptyMap(),
    val disallowedTools: List<String> = emptyList(),
    val sandbox: Boolean = false,
    val noServer: Boolean = false,
)

@Serializable
public data class CustomAcpBackendConfig(
    val command: String,
    val args: List<String> = emptyList(),
    val defaultModel: String = "default",
    val env: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
)

@Serializable
public data class CliBackendsSettings(
    val permissionPolicy: CliPermissionPolicy? = null,
    val envPolicy: CliEnvPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
    val mcpMode: CliMcpMode = CliMcpMode.INHERIT,
    val idleTimeoutMs: Long = 600_000L,
    val handoffMaxChars: Int = 24_000,
    val codex: SingleCliBackendConfig = SingleCliBackendConfig(command = "codex"),
    val claude: SingleCliBackendConfig = SingleCliBackendConfig(command = "claude"),
    val agy: SingleCliBackendConfig = SingleCliBackendConfig(command = "agy"),
    val customAcp: Map<String, CustomAcpBackendConfig> = emptyMap(),
) {
    public fun sanitized(): CliBackendsSettings = copy(
        idleTimeoutMs = idleTimeoutMs.coerceIn(10_000L, 3_600_000L),
        handoffMaxChars = handoffMaxChars.coerceIn(2_000, 200_000),
    )

    public fun configForProvider(providerId: String): SingleCliBackendConfig = when (providerId.lowercase()) {
        KnownProvider.CODEX_CLI -> codex.copy(command = codex.command?.takeIf { it.isNotBlank() } ?: "codex")
        KnownProvider.CLAUDE_CLI -> claude.copy(command = claude.command?.takeIf { it.isNotBlank() } ?: "claude")
        KnownProvider.AGY_CLI -> agy.copy(command = agy.command?.takeIf { it.isNotBlank() } ?: "agy")
        else -> {
            val customKey = providerId.removePrefix("acp-")
            val custom = customAcp[providerId] ?: customAcp[customKey]
            if (custom != null) {
                SingleCliBackendConfig(
                    enabled = custom.enabled,
                    command = custom.command,
                    protocol = CliProtocolMode.ACP,
                    extraArgs = custom.args,
                    extraEnv = custom.env,
                )
            } else {
                SingleCliBackendConfig(enabled = false)
            }
        }
    }
}

/**
 * Resolves the effective [CliPermissionPolicy] according to trust boundaries, explicit overrides,
 * and UI availability:
 * 1. Explicit CLI flag (`--cli-permission`) or runtime `/cli permission` override always wins.
 * 2. Untrusted workspaces default to [CliPermissionPolicy.PLAN] (read-only sandbox).
 * 3. Trusted workspaces honor global `settings.json` `cliBackends.permissionPolicy` when configured.
 * 4. Otherwise: [CliPermissionPolicy.ASK] when an interactive UI is available, or
 *    [CliPermissionPolicy.ACCEPT_EDITS] (with fail-closed approval handling) in headless mode.
 */
public fun resolveEffectivePermissionPolicy(
    explicitOverride: CliPermissionPolicy?,
    settingsPolicy: CliPermissionPolicy?,
    hasUi: Boolean,
    projectTrusted: Boolean,
): CliPermissionPolicy {
    if (explicitOverride != null) return explicitOverride
    if (!projectTrusted) return CliPermissionPolicy.PLAN
    if (settingsPolicy != null) return settingsPolicy
    return if (hasUi) CliPermissionPolicy.ASK else CliPermissionPolicy.ACCEPT_EDITS
}

/**
 * Maps a short `--cli <name>` argument to its canonical provider ID.
 */
public fun resolveCliBackendProviderId(rawName: String, customAcp: Map<String, CustomAcpBackendConfig> = emptyMap()): String? {
    val norm = rawName.trim().lowercase()
    return when (norm) {
        "codex", "codex-cli", "cli-codex" -> KnownProvider.CODEX_CLI
        "claude", "claude-cli", "cli-claude", "claude-code" -> KnownProvider.CLAUDE_CLI
        "agy", "agy-cli", "cli-agy", "antigravity", "antigravity-cli" -> KnownProvider.AGY_CLI
        else -> {
            val exact = customAcp.keys.firstOrNull { it.equals(norm, ignoreCase = true) }
            val stripped = customAcp.keys.firstOrNull { it.equals(norm.removePrefix("acp-"), ignoreCase = true) }
            val key = exact ?: stripped ?: return null
            if (key.startsWith("acp-", ignoreCase = true)) key.lowercase() else "acp-${key.lowercase()}"
        }
    }
}
