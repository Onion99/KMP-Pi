package dev.pi.coding.sdk

import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.CredentialStore
import dev.pi.ai.auth.GoogleAiUltraClient
import dev.pi.ai.auth.ProviderAuthDefinition
import dev.pi.ai.auth.defaultCredentialStore

/**
 * Pi's Google `Desktop app` OAuth client for the Google AI Ultra plan.
 * Direct mirror of TS `packages/coding-agent/src/core/client-identity.ts`.
 *
 * Google approved this client for Pi only: forks and other apps must register their own client.
 * Fill in your own `clientId` and `clientSecret` before signing in with `google-ai-ultra`.
 */
public val PI_GOOGLE_AI_ULTRA_CLIENT: GoogleAiUltraClient = GoogleAiUltraClient(
    clientId = "",
    clientSecret = "",
)

/**
 * Built-in provider authentication definitions for the Pi coding agent, including
 * `google-ai-ultra` configured with [PI_GOOGLE_AI_ULTRA_CLIENT].
 */
public fun defaultCodingAgentProviderAuthDefinitions(
    googleAiUltraClient: GoogleAiUltraClient = PI_GOOGLE_AI_ULTRA_CLIENT,
): List<ProviderAuthDefinition> = AuthManager.defaultProviderAuthDefinitions(
    googleAiUltraClient = googleAiUltraClient,
)

/**
 * Creates an [AuthManager] preconfigured with all coding-agent providers (including `google-ai-ultra`).
 */
public fun createCodingAgentAuthManager(
    agentDir: String? = null,
    credentialStore: CredentialStore = defaultCredentialStore(agentDir),
    googleAiUltraClient: GoogleAiUltraClient = PI_GOOGLE_AI_ULTRA_CLIENT,
): AuthManager = AuthManager(
    credentialStore = credentialStore,
    providers = defaultCodingAgentProviderAuthDefinitions(googleAiUltraClient),
)
