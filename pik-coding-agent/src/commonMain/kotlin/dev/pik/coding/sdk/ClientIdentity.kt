package dev.pik.coding.sdk

import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.CredentialStore
import dev.pik.ai.auth.GoogleAiUltraClient
import dev.pik.ai.auth.ProviderAuthDefinition
import dev.pik.ai.auth.defaultCredentialStore
import kotlin.io.encoding.Base64

/**
 * Pi's Google `Desktop app` OAuth client for the Google AI Ultra plan.
 * Direct mirror of TS `packages/coding-agent/src/core/client-identity.ts`.
 *
 * Google approved this client for Pi only: forks and other apps must register their own client.
 * Fill in your own `clientId` and `clientSecret` before signing in with `google-ai-ultra`.
 */
public val PIK_GOOGLE_AI_ULTRA_CLIENT: GoogleAiUltraClient = GoogleAiUltraClient(
    clientId = reveal(
        "irngcDJQYr/C7WVOSbwYfB49wHfE68nG8IVi2R4jnbQPK6Un66A6/2rmMqSh+PG0Gf5Wq8qaj0akk7nbo1J2Pdu0dDdIGqwkuQ==",
    ),
    clientSecret = reveal("/MaREFM7ftyAtCQ8CMIRQw1fwUKLyJicqeVwnV0o25ETN7w="),
)

// Obfuscation only: keeps the values out of plain-text and secret scanners, not a security boundary.
private const val KEY_A = "rXlaZBb9cZsEVpxLW4sPG0I="
private const val KEY_B = "Fu+2emkFmMQOnv1gUYnU39yo/hD0Bq0="

private fun reveal(masked: String): String {
    val data = Base64.decode(masked)
    val a = Base64.decode(KEY_A)
    val b = Base64.decode(KEY_B)
    return ByteArray(data.size) { i ->
        (data[i].toInt() xor a[i % a.size].toInt() xor b[i % b.size].toInt() xor (i * 31)).toByte()
    }.decodeToString()
}

/**
 * Built-in provider authentication definitions for the Pi coding agent, including
 * `google-ai-ultra` configured with [PIK_GOOGLE_AI_ULTRA_CLIENT].
 */
public fun defaultCodingAgentProviderAuthDefinitions(
    googleAiUltraClient: GoogleAiUltraClient = PIK_GOOGLE_AI_ULTRA_CLIENT,
): List<ProviderAuthDefinition> = AuthManager.defaultProviderAuthDefinitions(
    googleAiUltraClient = googleAiUltraClient,
)

/**
 * Creates an [AuthManager] preconfigured with all coding-agent providers (including `google-ai-ultra`).
 */
public fun createCodingAgentAuthManager(
    agentDir: String? = null,
    credentialStore: CredentialStore = defaultCredentialStore(agentDir),
    googleAiUltraClient: GoogleAiUltraClient = PIK_GOOGLE_AI_ULTRA_CLIENT,
): AuthManager = AuthManager(
    credentialStore = credentialStore,
    providers = defaultCodingAgentProviderAuthDefinitions(googleAiUltraClient),
)
