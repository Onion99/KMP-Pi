@file:OptIn(ExperimentalSerializationApi::class)

package dev.pik.ai.auth

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

@Serializable
public enum class AuthType {
    @SerialName("api_key") API_KEY,
    @SerialName("oauth") OAUTH,
    @SerialName("cli_delegated") CLI_DELEGATED,
}

/**
 * Per-provider stored credential compatible with TS Pi `~/.pik/agent/auth.json`.
 */
@Serializable
@JsonClassDiscriminator("type")
public sealed interface Credential

@Serializable
@SerialName("api_key")
public data class ApiKeyCredential(
    val key: String? = null,
    val env: Map<String, String>? = null,
) : Credential {
    override fun toString(): String =
        "ApiKeyCredential(hasKey=${!key.isNullOrBlank()}, envKeys=${env?.keys})"
}

@Serializable
public data class EcPrivateJwk(
    val kty: String,
    val crv: String,
    val x: String,
    val y: String,
    val d: String,
) {
    override fun toString(): String =
        "EcPrivateJwk(kty=$kty, crv=$crv, x=$x, y=$y, d=***)"
}

@Serializable
@SerialName("oauth")
public data class OAuthCredential(
    val access: String,
    val refresh: String,
    val expires: Long,
    val clientId: String? = null,
    val accountId: String? = null,
    val scopes: List<String>? = null,
    val dpopKey: EcPrivateJwk? = null,
    val dpopNonce: String? = null,
) : Credential {
    override fun toString(): String =
        "OAuthCredential(access=***, hasRefresh=${refresh.isNotBlank()}, expires=$expires, clientId=$clientId, accountId=$accountId, scopes=$scopes, hasDpopKey=${dpopKey != null}, hasDpopNonce=${!dpopNonce.isNullOrBlank()})"
}

public data class CredentialInfo(
    val providerId: String,
    val type: AuthType,
)

public data class ModelAuth(
    val apiKey: String? = null,
    val headers: Map<String, String?>? = null,
    val baseUrl: String? = null,
) {
    override fun toString(): String =
        "ModelAuth(hasApiKey=${!apiKey.isNullOrBlank()}, headerKeys=${headers?.keys}, baseUrl=$baseUrl)"
}

public data class AuthResult(
    val auth: ModelAuth,
    val env: Map<String, String>? = null,
    val source: String? = null,
    val authType: AuthType = AuthType.API_KEY,
) {
    override fun toString(): String =
        "AuthResult(auth=$auth, envKeys=${env?.keys}, source=$source, authType=$authType)"
}

@Serializable
public enum class AuthCheckStatus {
    @SerialName("ready") READY,
    @SerialName("not_ready") NOT_READY,
    @SerialName("invalid") INVALID,
}

@Serializable
public data class AuthCheckResult(
    val status: AuthCheckStatus,
    val provider: String,
    val reason: String? = null,
    val authType: AuthType? = null,
    val source: String? = null,
)

/**
 * Serialized per-provider credential store (`~/.pik/agent/auth.json` or in-memory).
 */
public interface CredentialStore {
    public suspend fun read(providerId: String): Credential?
    public suspend fun list(): List<CredentialInfo>
    public suspend fun modify(providerId: String, fn: suspend (Credential?) -> Credential?): Credential?
    public suspend fun delete(providerId: String)

    /**
     * Best-effort synchronous read for non-suspending discovery paths (e.g. `ModelRegistry.getAvailable()`).
     */
    public fun readSyncOrNull(providerId: String): Credential? = null

    /**
     * Best-effort synchronous check for whether a credential is stored for [providerId].
     */
    public fun hasStoredCredentialSync(providerId: String): Boolean = readSyncOrNull(providerId) != null
}

public class InMemoryCredentialStore(
    initial: Map<String, Credential> = emptyMap(),
) : CredentialStore {
    private val map = LinkedHashMap<String, Credential>(initial)
    @Volatile
    private var snapshot: Map<String, Credential> = LinkedHashMap(initial)
    private val globalMutex = Mutex()
    private val providerLocks = LinkedHashMap<String, Mutex>()

    private suspend fun lockFor(providerId: String): Mutex = globalMutex.withLock {
        providerLocks.getOrPut(providerId) { Mutex() }
    }

    override fun readSyncOrNull(providerId: String): Credential? = snapshot[providerId]

    override suspend fun read(providerId: String): Credential? = globalMutex.withLock { map[providerId] }

    override suspend fun list(): List<CredentialInfo> = globalMutex.withLock {
        map.entries.map { (id, cred) ->
            CredentialInfo(
                providerId = id,
                type = when (cred) {
                    is ApiKeyCredential -> AuthType.API_KEY
                    is OAuthCredential -> AuthType.OAUTH
                },
            )
        }
    }

    override suspend fun modify(providerId: String, fn: suspend (Credential?) -> Credential?): Credential? =
        lockFor(providerId).withLock {
            val current = globalMutex.withLock { map[providerId] }
            val next = fn(current)
            if (next != null) {
                globalMutex.withLock {
                    map[providerId] = next
                    snapshot = LinkedHashMap(map)
                }
                next
            } else {
                current
            }
        }

    override suspend fun delete(providerId: String) {
        lockFor(providerId).withLock {
            globalMutex.withLock {
                if (map.remove(providerId) != null) {
                    snapshot = LinkedHashMap(map)
                }
            }
        }
    }
}

public data class AuthSelectOption(
    val id: String,
    val label: String,
    val description: String? = null,
)

public sealed interface AuthPrompt {
    public val message: String

    public data class Text(override val message: String, val placeholder: String? = null) : AuthPrompt
    public data class Secret(override val message: String, val placeholder: String? = null) : AuthPrompt
    public data class Select(override val message: String, val options: List<AuthSelectOption>) : AuthPrompt
    public data class ManualCode(override val message: String, val placeholder: String? = null) : AuthPrompt
}

public sealed interface AuthEvent {
    public data class Info(val message: String, val links: List<Pair<String, String>> = emptyList()) : AuthEvent
    public data class AuthUrl(val url: String, val instructions: String? = null) : AuthEvent
    public data class DeviceCode(
        val userCode: String,
        val verificationUri: String,
        val intervalSeconds: Int? = null,
        val expiresInSeconds: Int? = null,
    ) : AuthEvent
    public data class Progress(val message: String) : AuthEvent
}

public interface AuthInteraction {
    public suspend fun prompt(prompt: AuthPrompt): String
    public fun notify(event: AuthEvent)
}

public data class LoginOptions(
    val getDeviceId: () -> String,
    val agentName: String = "Pik",
    val preferBrowser: Boolean = true,
)

public interface ApiKeyAuthHandler {
    public val name: String
    public suspend fun login(interaction: AuthInteraction): ApiKeyCredential
    public suspend fun resolve(credential: ApiKeyCredential?, envOverride: Map<String, String>? = null): AuthResult?

    /**
     * Synchronous check for whether [credential] or ambient environment provides valid credentials.
     */
    public fun hasAuthSync(credential: ApiKeyCredential?, envOverride: Map<String, String>? = null): Boolean =
        !credential?.key.isNullOrBlank()
}

public interface OAuthAuthHandler {
    public val name: String
    public val isSubscription: Boolean get() = false
    public val loginLabel: String? get() = null
    public val signedInLabel: String? get() = null
    public suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential
    public suspend fun refresh(credential: OAuthCredential): OAuthCredential
    public suspend fun toAuth(credential: OAuthCredential): ModelAuth
}

public data class ProviderAuthDefinition(
    val id: String,
    val name: String,
    val apiKey: ApiKeyAuthHandler? = null,
    val oauth: OAuthAuthHandler? = null,
)
