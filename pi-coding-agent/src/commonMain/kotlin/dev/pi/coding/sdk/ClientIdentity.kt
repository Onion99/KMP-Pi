package dev.pi.coding.sdk

import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.CredentialStore
import dev.pi.ai.auth.GoogleAiUltraClient
import dev.pi.ai.auth.ProviderAuthDefinition
import dev.pi.ai.auth.defaultCredentialStore
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.getEnv
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

public const val ENV_GOOGLE_AI_ULTRA_CLIENT_ID: String = "PI_GOOGLE_AI_ULTRA_CLIENT_ID"
public const val ENV_GOOGLE_AI_ULTRA_CLIENT_SECRET: String = "PI_GOOGLE_AI_ULTRA_CLIENT_SECRET"
public const val GOOGLE_AI_ULTRA_CLIENT_FILE: String = "google-ai-ultra-client.json"

/**
 * Resolves the Google `Desktop app` OAuth client for `google-ai-ultra` without hardcoding
 * credentials in source control:
 * 1. Environment variables [ENV_GOOGLE_AI_ULTRA_CLIENT_ID] and [ENV_GOOGLE_AI_ULTRA_CLIENT_SECRET]
 * 2. Local config file `<agentDir>/google-ai-ultra-client.json` (defaults to `~/.pi/agent/google-ai-ultra-client.json`),
 *    supporting either `{"clientId":"...","clientSecret":"..."}`, `{"client_id":"...","client_secret":"..."}`,
 *    or Google Cloud Console's `{"installed":{"client_id":"...","client_secret":"..."}}` format.
 */
public fun resolveGoogleAiUltraClient(
    agentDir: String? = null,
    fs: FileSystem = defaultFileSystem(),
    envLookup: (String) -> String? = ::getEnv,
): GoogleAiUltraClient? {
    val envId = envLookup(ENV_GOOGLE_AI_ULTRA_CLIENT_ID)?.trim()?.takeIf { it.isNotEmpty() }
    val envSecret = envLookup(ENV_GOOGLE_AI_ULTRA_CLIENT_SECRET)?.trim()?.takeIf { it.isNotEmpty() }
    if (envId != null && envSecret != null) {
        return GoogleAiUltraClient(clientId = envId, clientSecret = envSecret)
    }

    val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
    val configPath = fs.resolve(dir, GOOGLE_AI_ULTRA_CLIENT_FILE)
    if (!fs.exists(configPath) || !fs.isFile(configPath)) return null

    val text = runCatching { fs.readText(configPath).removePrefix("\uFEFF").trim() }.getOrNull()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val root = runCatching { PiAiJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        ?: return null
    val target = (root["installed"] as? JsonObject) ?: root
    val fileId = (target["clientId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: (target["client_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
    val fileSecret = (target["clientSecret"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: (target["client_secret"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
    return if (fileId != null && fileSecret != null) {
        GoogleAiUltraClient(clientId = fileId, clientSecret = fileSecret)
    } else {
        null
    }
}

/**
 * Built-in provider authentication definitions for the Pi coding agent, including
 * `google-ai-ultra` when [googleAiUltraClient] is configured.
 */
public fun defaultCodingAgentProviderAuthDefinitions(
    googleAiUltraClient: GoogleAiUltraClient? = resolveGoogleAiUltraClient(),
): List<ProviderAuthDefinition> = AuthManager.defaultProviderAuthDefinitions(
    googleAiUltraClient = googleAiUltraClient,
)

/**
 * Creates an [AuthManager] preconfigured with all coding-agent providers, resolving
 * `google-ai-ultra` OAuth client credentials from [googleAiUltraClient], environment variables,
 * or `<agentDir>/google-ai-ultra-client.json`.
 */
public fun createCodingAgentAuthManager(
    agentDir: String? = null,
    credentialStore: CredentialStore = defaultCredentialStore(agentDir),
    googleAiUltraClient: GoogleAiUltraClient? = null,
    fs: FileSystem = defaultFileSystem(),
    envLookup: (String) -> String? = ::getEnv,
): AuthManager {
    val resolvedClient = googleAiUltraClient ?: resolveGoogleAiUltraClient(
        agentDir = agentDir,
        fs = fs,
        envLookup = envLookup,
    )
    return AuthManager(
        credentialStore = credentialStore,
        providers = defaultCodingAgentProviderAuthDefinitions(resolvedClient),
    )
}
