package dev.pi.mcp.oauth

import dev.pi.ai.auth.generateOAuthState
import dev.pi.ai.auth.generatePkce
import dev.pi.ai.auth.startOAuthCallbackServer
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.createDefaultHttpClient
import dev.pi.ai.util.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

public data class UnauthorizedContext(
    val status: Int,
    val wwwAuthenticate: String?,
    val serverUrl: String,
    val token: String? = null,
)

/**
 * Authentication provider hook for [dev.pi.mcp.transport.StreamableHttpTransport].
 */
public interface McpAuthProvider {
    public suspend fun token(): String?
    public suspend fun onUnauthorized(context: UnauthorizedContext) {}
    public suspend fun settled() {}
}

/**
 * Simple static/dynamic bearer token [McpAuthProvider] (e.g. for `auth: { provider: "..." }` or bearer env vars).
 */
public class BearerTokenAuthProvider(
    private val resolveToken: suspend () -> String?,
) : McpAuthProvider {
    override suspend fun token(): String? = resolveToken()
}

public class McpOAuthAuthorizationRequiredError(
    message: String = "Interactive MCP OAuth sign-in is required",
    public val serverUrl: String,
    public val requiredScope: String? = null,
) : Exception(message)

public data class WwwAuthenticateChallenge(
    val scheme: String,
    val params: Map<String, String>,
) {
    public val resourceMetadata: String? get() = params["resource_metadata"]
    public val scope: String? get() = params["scope"]
    public val error: String? get() = params["error"]
    public val errorDescription: String? get() = params["error_description"]
}

/**
 * Parses HTTP `WWW-Authenticate` Bearer/DPoP challenge parameters (RFC 6750 / RFC 9728).
 */
public fun parseWwwAuthenticate(header: String?): WwwAuthenticateChallenge? {
    if (header.isNullOrBlank()) return null
    val trimmed = header.trim()
    val spaceIdx = trimmed.indexOf(' ')
    if (spaceIdx <= 0) {
        return WwwAuthenticateChallenge(scheme = trimmed, params = emptyMap())
    }
    val scheme = trimmed.substring(0, spaceIdx).trim()
    val rest = trimmed.substring(spaceIdx + 1)
    val params = LinkedHashMap<String, String>()
    var i = 0
    while (i < rest.length) {
        while (i < rest.length && (rest[i] == ' ' || rest[i] == ',' || rest[i] == '\t')) i++
        if (i >= rest.length) break
        val keyStart = i
        while (i < rest.length && rest[i] != '=' && rest[i] != ',' && rest[i] != ' ') i++
        val key = rest.substring(keyStart, i).trim().lowercase()
        while (i < rest.length && rest[i] == ' ') i++
        if (i >= rest.length || rest[i] != '=') {
            while (i < rest.length && rest[i] != ',') i++
            continue
        }
        i++ // skip '='
        while (i < rest.length && rest[i] == ' ') i++
        val value = if (i < rest.length && rest[i] == '"') {
            i++ // skip opening quote
            val sb = StringBuilder()
            while (i < rest.length && rest[i] != '"') {
                if (rest[i] == '\\' && i + 1 < rest.length) {
                    sb.append(rest[i + 1])
                    i += 2
                } else {
                    sb.append(rest[i])
                    i++
                }
            }
            if (i < rest.length && rest[i] == '"') i++
            sb.toString()
        } else {
            val valStart = i
            while (i < rest.length && rest[i] != ',') i++
            rest.substring(valStart, i).trim()
        }
        if (key.isNotEmpty()) params[key] = value
    }
    return WwwAuthenticateChallenge(scheme = scheme, params = params)
}

@Serializable
public data class ProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers")
    val authorizationServers: List<String> = emptyList(),
    @SerialName("scopes_supported")
    val scopesSupported: List<String>? = null,
)

@Serializable
public data class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint")
    val authorizationEndpoint: String,
    @SerialName("token_endpoint")
    val tokenEndpoint: String,
    @SerialName("registration_endpoint")
    val registrationEndpoint: String? = null,
    @SerialName("scopes_supported")
    val scopesSupported: List<String>? = null,
    @SerialName("code_challenge_methods_supported")
    val codeChallengeMethodsSupported: List<String>? = null,
)

@Serializable
public data class OAuthTokens(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    @SerialName("refresh_token")
    val refreshToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long? = null,
    val scope: String? = null,
)

@Serializable
public data class OAuthClientInfo(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("client_secret")
    val clientSecret: String? = null,
)

@Serializable
public data class McpOAuthState(
    val serverUrl: String,
    val clientInfo: OAuthClientInfo? = null,
    val tokens: OAuthTokens? = null,
    val tokensExpireAt: Long? = null,
    val codeVerifier: String? = null,
    val oauthState: String? = null,
    val resource: String? = null,
    val authServerMetadata: AuthorizationServerMetadata? = null,
)

public interface McpOAuthStateStore {
    public suspend fun load(key: String): McpOAuthState?
    public suspend fun save(key: String, state: McpOAuthState)
    public suspend fun delete(key: String)
}

public class InMemoryOAuthStateStore : McpOAuthStateStore {
    private val mutex = Mutex()
    private val states = LinkedHashMap<String, McpOAuthState>()

    override suspend fun load(key: String): McpOAuthState? = mutex.withLock { states[key] }

    override suspend fun save(key: String, state: McpOAuthState) {
        mutex.withLock { states[key] = state }
    }

    override suspend fun delete(key: String) {
        mutex.withLock { states.remove(key) }
    }
}

public data class McpOAuthServerInfo(
    val resource: String,
    val protectedResource: ProtectedResourceMetadata?,
    val authServer: AuthorizationServerMetadata,
)

public fun isHttpsOrLoopback(url: String): Boolean {
    val trimmed = url.trim()
    val lower = trimmed.lowercase()
    if (lower.startsWith("https://")) {
        val authority = lower.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
        return authority.isNotEmpty() && '@' !in authority
    }
    if (!lower.startsWith("http://")) return false
    val authority = lower.removePrefix("http://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority) return false
    val host = if (authority.startsWith("[")) {
        authority.substringBefore(']') + "]"
    } else {
        authority.substringBefore(':')
    }
    return host == "localhost" || host == "127.0.0.1" || host == "[::1]"
}

public fun extractOrigin(url: String): String {
    val schemeEnd = url.indexOf("://")
    require(schemeEnd > 0) { "Invalid URL: $url" }
    val pathStart = url.indexOf('/', schemeEnd + 3)
    return if (pathStart >= 0) url.substring(0, pathStart) else url
}

public fun extractPath(url: String): String {
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return "/"
    val pathStart = url.indexOf('/', schemeEnd + 3)
    if (pathStart < 0) return "/"
    return url.substring(pathStart).substringBefore('?').substringBefore('#')
}

/**
 * RFC 9728 Protected Resource Metadata discovery with root fallback.
 */
public suspend fun discoverProtectedResourceMetadata(
    serverUrl: String,
    resourceMetadataUrl: String? = null,
    httpClient: HttpClient,
): ProtectedResourceMetadata? {
    val origin = extractOrigin(serverUrl)
    val path = extractPath(serverUrl).trimEnd('/')
    val candidates = buildList {
        if (!resourceMetadataUrl.isNullOrBlank()) {
            add(resourceMetadataUrl)
        } else {
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-protected-resource$path")
            }
            add("$origin/.well-known/oauth-protected-resource")
        }
    }
    for (url in candidates) {
        if (!isHttpsOrLoopback(url)) continue
        val resp = runCatching {
            httpClient.get(url) { headers { append("Accept", "application/json") } }
        }.getOrNull() ?: continue
        if (resp.status.isSuccess()) {
            val parsed = runCatching {
                PiAiJson.decodeFromString(ProtectedResourceMetadata.serializer(), resp.bodyAsText())
            }.getOrNull()
            if (parsed != null) return parsed
        }
    }
    return null
}

/**
 * RFC 8414 & OpenID Connect Authorization Server Metadata discovery with issuer validation.
 */
public suspend fun discoverAuthorizationServerMetadata(
    authServerUrl: String,
    explicitMetadataUrl: String? = null,
    httpClient: HttpClient,
): AuthorizationServerMetadata {
    val candidates = buildList {
        if (!explicitMetadataUrl.isNullOrBlank()) {
            add(explicitMetadataUrl to false)
        } else {
            val origin = extractOrigin(authServerUrl)
            val path = extractPath(authServerUrl).trimEnd('/')
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-authorization-server$path" to true)
                add("$origin/.well-known/openid-configuration$path" to true)
                add("$origin$path/.well-known/openid-configuration" to true)
            } else {
                add("$origin/.well-known/oauth-authorization-server" to true)
                add("$origin/.well-known/openid-configuration" to true)
            }
        }
    }

    var lastError: String? = null
    for ((url, checkIssuer) in candidates) {
        if (!isHttpsOrLoopback(url)) {
            lastError = "Refusing insecure OAuth metadata endpoint: $url"
            continue
        }
        val resp = runCatching {
            httpClient.get(url) { headers { append("Accept", "application/json") } }
        }.getOrNull() ?: continue
        if (!resp.status.isSuccess()) continue
        val meta = runCatching {
            PiAiJson.decodeFromString(AuthorizationServerMetadata.serializer(), resp.bodyAsText())
        }.getOrNull() ?: continue
        if (checkIssuer && meta.issuer.trimEnd('/') != authServerUrl.trimEnd('/')) {
            lastError = "OAuth issuer mismatch: expected $authServerUrl, got ${meta.issuer}"
            continue
        }
        return meta
    }
    throw IllegalStateException(lastError ?: "Failed to discover OAuth authorization server metadata for $authServerUrl")
}

public suspend fun discoverMcpOAuthServerInfo(
    serverUrl: String,
    resourceMetadataUrl: String? = null,
    authServerMetadataUrl: String? = null,
    httpClient: HttpClient,
): McpOAuthServerInfo {
    val prm = discoverProtectedResourceMetadata(serverUrl, resourceMetadataUrl, httpClient)
    val authServerUrl = prm?.authorizationServers?.firstOrNull() ?: extractOrigin(serverUrl)
    val asMeta = discoverAuthorizationServerMetadata(authServerUrl, authServerMetadataUrl, httpClient)
    val resource = prm?.resource ?: serverUrl.substringBefore('?').substringBefore('#')
    return McpOAuthServerInfo(resource = resource, protectedResource = prm, authServer = asMeta)
}

/**
 * Dynamic Client Registration (RFC 7591) for MCP OAuth 2.1 clients.
 */
public suspend fun registerOAuthClient(
    metadata: AuthorizationServerMetadata,
    redirectUri: String,
    clientName: String = "Pi KMP",
    httpClient: HttpClient,
): OAuthClientInfo {
    val regUrl = metadata.registrationEndpoint
        ?: throw IllegalStateException("Authorization server does not support dynamic client registration")
    require(isHttpsOrLoopback(regUrl)) { "Refusing insecure registration endpoint: $regUrl" }

    val payload = buildJsonObject {
        put("client_name", clientName)
        put("redirect_uris", buildJsonArray { add(JsonPrimitive(redirectUri)) })
        put("grant_types", buildJsonArray {
            add(JsonPrimitive("authorization_code"))
            add(JsonPrimitive("refresh_token"))
        })
        put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
        put("token_endpoint_auth_method", "none")
        put("application_type", "native")
    }
    val resp = httpClient.post(regUrl) {
        contentType(ContentType.Application.Json)
        setBody(PiAiJson.encodeToString(JsonObject.serializer(), payload))
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
        throw IllegalStateException("OAuth dynamic client registration failed (${resp.status.value}): $text")
    }
    return PiAiJson.decodeFromString(OAuthClientInfo.serializer(), text)
}

public fun buildAuthorizationUrl(
    metadata: AuthorizationServerMetadata,
    clientId: String,
    redirectUri: String,
    codeChallenge: String,
    state: String,
    resource: String,
    scope: String? = null,
): String {
    require(isHttpsOrLoopback(metadata.authorizationEndpoint)) {
        "Refusing insecure authorization endpoint: ${metadata.authorizationEndpoint}"
    }
    val params = linkedMapOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "code_challenge" to codeChallenge,
        "code_challenge_method" to "S256",
        "state" to state,
        "resource" to resource,
    )
    if (!scope.isNullOrBlank()) {
        params["scope"] = scope
        if ("offline_access" in scope.split(Regex("\\s+"))) {
            params["prompt"] = "consent"
        }
    }
    val query = params.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    val sep = if ('?' in metadata.authorizationEndpoint) "&" else "?"
    return "${metadata.authorizationEndpoint}$sep$query"
}

public suspend fun exchangeOAuthCode(
    metadata: AuthorizationServerMetadata,
    clientInfo: OAuthClientInfo,
    code: String,
    codeVerifier: String,
    redirectUri: String,
    resource: String,
    httpClient: HttpClient,
): OAuthTokens {
    require(isHttpsOrLoopback(metadata.tokenEndpoint)) {
        "Refusing insecure token endpoint: ${metadata.tokenEndpoint}"
    }
    val fields = linkedMapOf(
        "grant_type" to "authorization_code",
        "client_id" to clientInfo.clientId,
        "code" to code,
        "code_verifier" to codeVerifier,
        "redirect_uri" to redirectUri,
        "resource" to resource,
    )
    clientInfo.clientSecret?.takeIf { it.isNotBlank() }?.let { fields["client_secret"] = it }
    return postTokenForm(metadata.tokenEndpoint, fields, httpClient)
}

public suspend fun refreshOAuthTokens(
    metadata: AuthorizationServerMetadata,
    clientInfo: OAuthClientInfo,
    refreshToken: String,
    resource: String,
    httpClient: HttpClient,
): OAuthTokens {
    require(isHttpsOrLoopback(metadata.tokenEndpoint)) {
        "Refusing insecure token endpoint: ${metadata.tokenEndpoint}"
    }
    val fields = linkedMapOf(
        "grant_type" to "refresh_token",
        "client_id" to clientInfo.clientId,
        "refresh_token" to refreshToken,
        "resource" to resource,
    )
    clientInfo.clientSecret?.takeIf { it.isNotBlank() }?.let { fields["client_secret"] = it }
    return postTokenForm(metadata.tokenEndpoint, fields, httpClient)
}

private suspend fun postTokenForm(
    tokenUrl: String,
    fields: Map<String, String>,
    httpClient: HttpClient,
): OAuthTokens {
    val body = fields.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    val resp = httpClient.post(tokenUrl) {
        headers { append("Accept", "application/json") }
        contentType(ContentType.Application.FormUrlEncoded)
        setBody(body)
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
        throw IllegalStateException("MCP OAuth token request failed (${resp.status.value}): $text")
    }
    val obj = PiAiJson.parseToJsonElement(text).jsonObject
    val access = obj["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OAuth token response missing access_token")
    val expiresIn = obj["expires_in"]?.jsonPrimitive?.doubleOrNull?.toLong()
    return OAuthTokens(
        accessToken = access,
        tokenType = obj["token_type"]?.jsonPrimitive?.contentOrNull ?: "Bearer",
        refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
        expiresIn = expiresIn,
        scope = obj["scope"]?.jsonPrimitive?.contentOrNull,
    )
}

private const val REFRESH_SKEW_MS: Long = 30_000L

/**
 * Proactive & reactive OAuth 2.1 [McpAuthProvider] with 30s expiry skew and serialized refresh.
 */
public class StoredMcpOAuthProvider(
    private val stateKey: String,
    private val serverUrl: String,
    private val store: McpOAuthStateStore,
    private val httpClientFactory: () -> HttpClient = ::createDefaultHttpClient,
    private val ownsHttpClient: Boolean = true,
) : McpAuthProvider {
    private val refreshMutex = Mutex()

    override suspend fun token(): String? {
        val state = store.load(stateKey) ?: return null
        val tokens = state.tokens ?: return null
        val expiresAt = state.tokensExpireAt
        if (expiresAt != null && currentTimeMillis() + REFRESH_SKEW_MS >= expiresAt) {
            return tryRefresh(state)?.accessToken ?: tokens.accessToken
        }
        return tokens.accessToken
    }

    override suspend fun onUnauthorized(context: UnauthorizedContext) {
        val challenge = parseWwwAuthenticate(context.wwwAuthenticate)
        if (challenge?.error == "insufficient_scope") {
            throw McpOAuthAuthorizationRequiredError(
                message = "MCP server requires additional OAuth scope: ${challenge.scope ?: "(unspecified)"}",
                serverUrl = serverUrl,
                requiredScope = challenge.scope,
            )
        }
        val state = store.load(stateKey)
        if (state == null) {
            throw McpOAuthAuthorizationRequiredError(serverUrl = serverUrl, requiredScope = challenge?.scope)
        }
        val refreshed = tryRefresh(state)
        if (refreshed == null) {
            throw McpOAuthAuthorizationRequiredError(serverUrl = serverUrl, requiredScope = challenge?.scope)
        }
    }

    override suspend fun settled() {
        refreshMutex.withLock { }
    }

    private suspend fun tryRefresh(initial: McpOAuthState): OAuthTokens? = refreshMutex.withLock {
        val current = store.load(stateKey) ?: initial
        val currentTokens = current.tokens
        if (
            currentTokens != null &&
            currentTokens.accessToken != initial.tokens?.accessToken &&
            (current.tokensExpireAt == null || currentTimeMillis() + REFRESH_SKEW_MS < current.tokensExpireAt)
        ) {
            return@withLock currentTokens
        }
        val refreshTok = currentTokens?.refreshToken?.takeIf { it.isNotBlank() } ?: return@withLock null
        val clientInfo = current.clientInfo ?: return@withLock null
        val meta = current.authServerMetadata ?: return@withLock null
        val resource = current.resource ?: serverUrl
        val client = httpClientFactory()
        try {
            val next = refreshOAuthTokens(meta, clientInfo, refreshTok, resource, client)
            val merged = next.copy(refreshToken = next.refreshToken ?: refreshTok)
            val expiresAt = merged.expiresIn?.let { currentTimeMillis() + it * 1000L }
            store.save(stateKey, current.copy(tokens = merged, tokensExpireAt = expiresAt))
            merged
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            if (ownsHttpClient) client.close()
        }
    }
}

/**
 * Interactive loopback browser OAuth 2.1 sign-in helper for MCP HTTP servers.
 */
public suspend fun signInMcpOAuth(
    serverName: String,
    stateKey: String,
    serverUrl: String,
    store: McpOAuthStateStore,
    clientId: String? = null,
    clientSecret: String? = null,
    scope: String? = null,
    callbackPort: Int = 0,
    authServerMetadataUrl: String? = null,
    httpClient: HttpClient? = null,
    onAuthorizationUrl: suspend (String) -> Unit,
): OAuthTokens {
    val ownsClient = httpClient == null
    val client = httpClient ?: createDefaultHttpClient()
    return try {
        val info = discoverMcpOAuthServerInfo(
            serverUrl = serverUrl,
            authServerMetadataUrl = authServerMetadataUrl,
            httpClient = client,
        )
        val pkce = generatePkce()
        val state = generateOAuthState(24)
        val callback = startOAuthCallbackServer(
            providerName = "MCP ($serverName)",
            host = "127.0.0.1",
            port = callbackPort,
            path = "/callback",
            expectedState = state,
        )
        try {
            val resolvedClient = if (!clientId.isNullOrBlank()) {
                OAuthClientInfo(clientId = clientId, clientSecret = clientSecret)
            } else {
                registerOAuthClient(info.authServer, callback.redirectUri, httpClient = client)
            }
            val effectiveScope = scope ?: info.protectedResource?.scopesSupported?.joinToString(" ")
            val authUrl = buildAuthorizationUrl(
                metadata = info.authServer,
                clientId = resolvedClient.clientId,
                redirectUri = callback.redirectUri,
                codeChallenge = pkce.challenge,
                state = state,
                resource = info.resource,
                scope = effectiveScope,
            )
            store.save(
                stateKey,
                McpOAuthState(
                    serverUrl = serverUrl,
                    clientInfo = resolvedClient,
                    codeVerifier = pkce.verifier,
                    oauthState = state,
                    resource = info.resource,
                    authServerMetadata = info.authServer,
                ),
            )
            onAuthorizationUrl(authUrl)
            val params = callback.awaitCallback()
            require(params["state"] == state) { "OAuth state mismatch" }
            val code = params["code"]?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Missing OAuth authorization code")
            val tokens = exchangeOAuthCode(
                metadata = info.authServer,
                clientInfo = resolvedClient,
                code = code,
                codeVerifier = pkce.verifier,
                redirectUri = callback.redirectUri,
                resource = info.resource,
                httpClient = client,
            )
            val expiresAt = tokens.expiresIn?.let { currentTimeMillis() + it * 1000L }
            store.save(
                stateKey,
                McpOAuthState(
                    serverUrl = serverUrl,
                    clientInfo = resolvedClient,
                    tokens = tokens,
                    tokensExpireAt = expiresAt,
                    resource = info.resource,
                    authServerMetadata = info.authServer,
                ),
            )
            tokens
        } finally {
            callback.close()
        }
    } finally {
        if (ownsClient) client.close()
    }
}
