package dev.pik.ai.auth

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.createDefaultHttpClient
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.parseHttpDateEpochMs
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * An app's own Google `Desktop app` OAuth client, approved by Google for the AI Ultra plan.
 * Google approves each app's client separately and does not allow one app to use another's,
 * so `pik-ai` ships none.
 */
public data class GoogleAiUltraClient(
    val clientId: String,
    val clientSecret: String,
) {
    override fun toString(): String =
        "GoogleAiUltraClient(clientId=$clientId, hasClientSecret=${clientSecret.isNotBlank()})"
}

private const val GOOGLE_AI_ULTRA_AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth"
public const val GOOGLE_AI_ULTRA_TOKEN_URL: String = "https://oauth2.googleapis.com/token"
public const val GOOGLE_AI_ULTRA_QUOTA_SCOPE: String =
    "https://www.googleapis.com/auth/generative-language.peruserquota"
private const val GOOGLE_AI_ULTRA_SCOPES = "openid email profile $GOOGLE_AI_ULTRA_QUOTA_SCOPE"
private const val GOOGLE_AI_ULTRA_CALLBACK_PATH = "/oauth2callback"
private const val DEFAULT_GOOGLE_AI_ULTRA_FALLBACK_REDIRECT_URI = "http://127.0.0.1:8765$GOOGLE_AI_ULTRA_CALLBACK_PATH"
// Long enough to finish a plan upgrade checkout in the browser.
private const val GOOGLE_AI_ULTRA_CALLBACK_TIMEOUT_MS = 10L * 60L * 1000L
private const val GOOGLE_AI_ULTRA_HTTP_TIMEOUT_MS = 30_000L
private const val GOOGLE_AI_ULTRA_MAX_RESPONSE_BYTES = 256 * 1024
public const val GOOGLE_AI_ULTRA_SIGN_IN_AGAIN: String =
    "Your Google AI Ultra plan sign-in is no longer valid. Please sign in again."
public const val GOOGLE_AI_ULTRA_UNPAID_SERVICES_TERMS_URL: String =
    "https://ai.google.dev/gemini-api/terms#unpaid-services"

private data class GoogleTokenResponse(
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresIn: Double? = null,
    val scope: String? = null,
    val idToken: String? = null,
    val error: String? = null,
    val errorDescription: String? = null,
)

private data class GoogleTokenHttpResult(
    val status: Int,
    val body: GoogleTokenResponse,
    val nonce: String?,
    val serverTimeSec: Long?,
)

/**
 * Google AI Ultra plan sign-in: Google OAuth for a `Desktop app` client with a loopback redirect,
 * PKCE (S256), and DPoP (RFC 9449, ES256). Google binds the refresh token to a P-256 key pair
 * created on this machine; every call to the token endpoint carries a DPoP proof signed with that
 * key. Model calls use the access token as a plain Bearer token in the `Authorization` header.
 *
 * Direct port of TS `packages/ai/src/auth/oauth/google-ai-ultra.ts`.
 */
public class GoogleAiUltraOAuthHandler(
    private val client: GoogleAiUltraClient,
    private val httpClientFactory: () -> HttpClient = ::createDefaultHttpClient,
    private val ownsHttpClient: Boolean = true,
    private val tokenUrl: String = GOOGLE_AI_ULTRA_TOKEN_URL,
    private val dpopHtu: String = GOOGLE_AI_ULTRA_TOKEN_URL,
    private val enableLocalCallbackServer: Boolean = true,
    private val fallbackRedirectUri: String = DEFAULT_GOOGLE_AI_ULTRA_FALLBACK_REDIRECT_URI,
    private val nowMillis: () -> Long = ::currentTimeMillis,
) : OAuthAuthHandler {
    override val name: String = "Google AI Ultra plan"
    override val isSubscription: Boolean = true
    override val loginLabel: String = "Sign in with Google (AI Ultra)"
    override val signedInLabel: String = "Google AI Ultra plan connected"

    override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential {
        val pkce = generatePkce()
        val state = generateOAuthState(32)
        val nonce = generateOAuthState(32)
        val dpopKey = generateEcP256Jwk()

        // Loopback only, on a free port: Desktop app clients accept any port, and 0.0.0.0 is not allowed.
        // Fall back cleanly to manual redirect paste on platforms/sandboxes where local binding is unavailable.
        val callbackServer = if (enableLocalCallbackServer) {
            try {
                startOAuthCallbackServer(
                    providerName = name,
                    host = "127.0.0.1",
                    port = 0,
                    path = GOOGLE_AI_ULTRA_CALLBACK_PATH,
                    expectedState = state,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val redirectUri = callbackServer?.redirectUri ?: fallbackRedirectUri

        val authParams = try {
            val authUrl = buildGoogleAuthorizeUrl(
                clientId = client.clientId,
                redirectUri = redirectUri,
                challenge = pkce.challenge,
                state = state,
                nonce = nonce,
            )
            interaction.notify(AuthEvent.AuthUrl(url = authUrl))
            // Google's branding rules ask for this notice at sign-in. It comes right after the link
            // because clients may clear earlier output when they show the link.
            interaction.notify(
                AuthEvent.Info(
                    message = "Requests on the Google AI Ultra plan follow Google's Unpaid Services terms: Google may log and review prompts and responses.",
                    links = listOf("Unpaid Services terms" to GOOGLE_AI_ULTRA_UNPAID_SERVICES_TERMS_URL),
                ),
            )

            raceCallbackOrManual(
                callbackServer = callbackServer,
                interaction = interaction,
                prompt = AuthPrompt.ManualCode(
                    message = "Continue with Google in your browser. If the browser is on another machine, paste the final URL from its address bar here:",
                    placeholder = redirectUri,
                ),
                parseManual = { raw -> parseGoogleAiUltraManualRedirect(raw, state) },
                callbackTimeoutMs = GOOGLE_AI_ULTRA_CALLBACK_TIMEOUT_MS,
                failOnInvalidManualInput = true,
            )
        } finally {
            callbackServer?.close()
        }

        val code = authParams["code"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing authorization code")
        return finishSignIn(
            code = code,
            verifier = pkce.verifier,
            nonce = nonce,
            dpopKey = dpopKey,
            redirectUri = redirectUri,
            interaction = interaction,
        )
    }

    private suspend fun finishSignIn(
        code: String,
        verifier: String,
        nonce: String,
        dpopKey: EcPrivateJwk,
        redirectUri: String,
        interaction: AuthInteraction,
    ): OAuthCredential {
        interaction.notify(AuthEvent.Progress("Finishing sign-in..."))
        // The code-exchange proof uses the code's SHA-256 hash as jti; a random jti fails and burns the single-use code.
        val jti = base64UrlNoPadding(sha256(code.encodeToByteArray()))
        val proof = createDpopProof(
            key = dpopKey,
            htu = dpopHtu,
            jti = jti,
            iatSec = nowMillis() / 1000L,
        )
        // The exchange also returns a `DPoP-Nonce`, but refreshes use a separate nonce, so it is not kept.
        val result = withHttpClient { http ->
            postToken(
                http = http,
                params = linkedMapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "code_verifier" to verifier,
                    "redirect_uri" to redirectUri,
                ),
                dpop = proof,
            )
        }
        val body = result.body
        if (result.status != 200 || body.accessToken.isNullOrBlank() || body.refreshToken.isNullOrBlank()) {
            throw describeTokenError(
                prefix = "Google sign-in failed",
                status = result.status,
                body = body,
                secrets = listOf(client.clientSecret, code, verifier),
            )
        }
        val grantedScopes = (body.scope ?: "").split(' ').filter { it.isNotEmpty() }
        if (GOOGLE_AI_ULTRA_QUOTA_SCOPE !in grantedScopes) {
            throw IllegalStateException("Google did not grant access to the Google AI Ultra plan. Try signing in again.")
        }
        checkGoogleIdToken(body.idToken, nonce, client.clientId, nowMillis())
        return OAuthCredential(
            access = body.accessToken,
            refresh = body.refreshToken,
            expires = accessExpiry(body.expiresIn),
            dpopKey = dpopKey,
        )
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
        val dpopKey = readValidDpopKey(credential)
        var proofNonce = credential.dpopNonce?.takeIf { it.isNotBlank() }
        var proofIat: Long? = null

        return withHttpClient { http ->
            var result = postRefresh(http, credential.refresh, dpopKey, proofNonce, proofIat)
            // Two rejections are fixed by retrying once each, in either order. A stale nonce (and none at all
            // after sign-in) gets `use_dpop_nonce` with a fresh nonce. A clock more than 10 s ahead of Google's
            // gets `invalid_dpop_proof`; the retry takes the proof time from the response's `Date` header.
            for (retry in 0 until 2) {
                if (result.body.error == "use_dpop_nonce" &&
                    !result.nonce.isNullOrBlank() &&
                    proofNonce != result.nonce
                ) {
                    proofNonce = result.nonce
                } else if (result.body.error == "invalid_dpop_proof" &&
                    proofIat == null &&
                    result.serverTimeSec != null
                ) {
                    proofIat = result.serverTimeSec
                } else {
                    break
                }
                result = postRefresh(http, credential.refresh, dpopKey, proofNonce, proofIat)
            }

            val body = result.body
            if (result.status != 200 || body.accessToken.isNullOrBlank()) {
                // Google's docs name these two as final: the grant expired (7 days) or was revoked,
                // or the client is no longer allowed for this token.
                if (body.error == "invalid_grant" || body.error == "unauthorized_client") {
                    throw IllegalStateException(GOOGLE_AI_ULTRA_SIGN_IN_AGAIN)
                }
                throw describeTokenError(
                    prefix = "Google token refresh failed",
                    status = result.status,
                    body = body,
                    secrets = listOf(client.clientSecret, credential.refresh),
                )
            }
            // Keep Google's newest nonce, else the one this request just used successfully.
            val nextNonce = result.nonce?.takeIf { it.isNotBlank() } ?: proofNonce
            val nextRefresh = body.refreshToken?.takeIf { it.isNotBlank() } ?: credential.refresh
            credential.copy(
                access = body.accessToken,
                refresh = nextRefresh,
                expires = accessExpiry(body.expiresIn),
                dpopKey = dpopKey,
                dpopNonce = nextNonce,
            )
        }
    }

    override suspend fun toAuth(credential: OAuthCredential): ModelAuth =
        ModelAuth(headers = mapOf("Authorization" to "Bearer ${credential.access}"))

    private suspend fun postRefresh(
        http: HttpClient,
        refreshToken: String,
        dpopKey: EcPrivateJwk,
        nonce: String?,
        iatSec: Long?,
    ): GoogleTokenHttpResult {
        val proof = createDpopProof(
            key = dpopKey,
            htu = dpopHtu,
            jti = generateOAuthState(24),
            nonce = nonce,
            iatSec = iatSec ?: (nowMillis() / 1000L),
        )
        return postToken(
            http = http,
            params = linkedMapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
            ),
            dpop = proof,
        )
    }

    private suspend fun postToken(
        http: HttpClient,
        params: Map<String, String>,
        dpop: String,
    ): GoogleTokenHttpResult = withNoRedirectClient(http) { safeClient ->
        val allParams = LinkedHashMap<String, String>(params.size + 2).apply {
            putAll(params)
            put("client_id", client.clientId)
            put("client_secret", client.clientSecret)
        }
        val encoded = allParams.entries.joinToString("&") { (k, v) ->
            "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
        }
        withRealAuthTimeout(GOOGLE_AI_ULTRA_HTTP_TIMEOUT_MS) {
            safeClient.preparePost(tokenUrl) {
                headers {
                    append("Accept", "application/json")
                    append("DPoP", dpop)
                }
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(encoded)
            }.execute { resp ->
                val status = resp.status.value
                if (status in 300..399) {
                    throw IllegalStateException("Refusing HTTP redirect ($status) on Google OAuth token endpoint")
                }
                val text = readBoundedAuthBody(resp.bodyAsChannel(), GOOGLE_AI_ULTRA_MAX_RESPONSE_BYTES)
                val body = parseGoogleTokenResponse(
                    text = text,
                    secrets = listOfNotNull(
                        client.clientSecret,
                        params["refresh_token"],
                        params["code"],
                        params["code_verifier"],
                    ),
                )
                val nonceHeader = resp.headers.entries()
                    .firstOrNull { it.key.equals("dpop-nonce", ignoreCase = true) }
                    ?.value?.firstOrNull()?.takeIf { it.isNotBlank() }
                val dateHeader = resp.headers.entries()
                    .firstOrNull { it.key.equals("date", ignoreCase = true) }
                    ?.value?.firstOrNull()
                val serverTimeSec = dateHeader?.let { parseHttpDateEpochMs(it) }?.div(1000L)
                GoogleTokenHttpResult(
                    status = status,
                    body = body,
                    nonce = nonceHeader,
                    serverTimeSec = serverTimeSec,
                )
            }
        }
    }

    private fun accessExpiry(expiresInSec: Double?): Long {
        val sec = expiresInSec?.takeIf { it.isFinite() && it > 0.0 } ?: 3599.0
        return nowMillis() + (sec * 1000.0).toLong()
    }

    private suspend fun <T> withHttpClient(block: suspend (HttpClient) -> T): T {
        val http = httpClientFactory()
        return try {
            block(http)
        } finally {
            if (ownsHttpClient) http.close()
        }
    }
}

/**
 * Signs an RFC 9449 DPoP proof JWT (`typ=dpop+jwt`, `alg=ES256`) with only the public JWK fields
 * (`kty`, `crv`, `x`, `y`) in the header and a raw 64-byte IEEE P1363 ECDSA-SHA256 signature.
 */
public suspend fun createDpopProof(
    key: EcPrivateJwk,
    htu: String = GOOGLE_AI_ULTRA_TOKEN_URL,
    jti: String = generateOAuthState(24),
    nonce: String? = null,
    iatSec: Long = currentTimeMillis() / 1000L,
): String {
    val header = buildJsonObject {
        put("typ", "dpop+jwt")
        put("alg", "ES256")
        put(
            "jwk",
            buildJsonObject {
                put("kty", key.kty)
                put("crv", key.crv)
                put("x", key.x)
                put("y", key.y)
            },
        )
    }
    val payload = buildJsonObject {
        put("jti", jti)
        if (nonce != null) put("nonce", nonce)
        put("htm", "POST")
        put("htu", htu)
        put("iat", iatSec)
    }
    val encodedHeader = base64UrlNoPadding(PikAiJson.encodeToString(header).encodeToByteArray())
    val encodedPayload = base64UrlNoPadding(PikAiJson.encodeToString(payload).encodeToByteArray())
    val signingInput = "$encodedHeader.$encodedPayload"
    val signature = signEs256Raw(key, signingInput.encodeToByteArray())
    return "$signingInput.${base64UrlNoPadding(signature)}"
}

private fun readValidDpopKey(credential: OAuthCredential): EcPrivateJwk {
    val key = credential.dpopKey ?: throw IllegalStateException(GOOGLE_AI_ULTRA_SIGN_IN_AGAIN)
    if (key.kty != "EC" ||
        key.crv != "P-256" ||
        key.x.isBlank() ||
        key.y.isBlank() ||
        key.d.isBlank()
    ) {
        throw IllegalStateException(GOOGLE_AI_ULTRA_SIGN_IN_AGAIN)
    }
    return key
}

private val SENSITIVE_TOKEN_VALUE_REGEX = Regex(
    """((?:access_token|refresh_token|id_token|client_secret|authorization)(?:\\?"|')?\s*[:=]\s*(?:\\?"|')?)(?:Bearer\s+)?[^\s"',}&<>\\]+""",
    RegexOption.IGNORE_CASE,
)
private val BEARER_TOKEN_REGEX = Regex("""\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""", RegexOption.IGNORE_CASE)

private fun redactGoogleOAuthErrorText(
    raw: String,
    secrets: List<String> = emptyList(),
    maxLen: Int = 256,
): String {
    var redacted = raw
    for (secret in secrets) {
        if (secret.length >= 4 && secret in redacted) {
            redacted = redacted.replace(secret, "[REDACTED]")
        }
    }
    redacted = SENSITIVE_TOKEN_VALUE_REGEX.replace(redacted) { m -> "${m.groupValues[1]}[REDACTED]" }
    redacted = BEARER_TOKEN_REGEX.replace(redacted, "Bearer [REDACTED]")
    return sanitizeOAuthErrorText(redacted, maxLen = maxLen)
}

private fun parseGoogleTokenResponse(text: String, secrets: List<String> = emptyList()): GoogleTokenResponse {
    val obj = runCatching { PikAiJson.parseToJsonElement(text).jsonObject }.getOrNull()
        ?: return GoogleTokenResponse(
            error = null,
            errorDescription = redactGoogleOAuthErrorText(text, secrets = secrets, maxLen = 256).ifEmpty { null },
        )
    return GoogleTokenResponse(
        accessToken = obj["access_token"]?.jsonPrimitive?.contentOrNull,
        refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
        expiresIn = obj["expires_in"]?.jsonPrimitive?.doubleOrNull,
        scope = obj["scope"]?.jsonPrimitive?.contentOrNull,
        idToken = obj["id_token"]?.jsonPrimitive?.contentOrNull,
        error = obj["error"]?.jsonPrimitive?.contentOrNull,
        errorDescription = obj["error_description"]?.jsonPrimitive?.contentOrNull,
    )
}

private fun describeTokenError(
    prefix: String,
    status: Int,
    body: GoogleTokenResponse,
    secrets: List<String> = emptyList(),
): IllegalStateException {
    val safeError = body.error?.let { redactGoogleOAuthErrorText(it, secrets = secrets, maxLen = 128) }?.takeIf { it.isNotEmpty() }
    val safeDesc = body.errorDescription?.let { redactGoogleOAuthErrorText(it, secrets = secrets, maxLen = 256) }?.takeIf { it.isNotEmpty() }
    val detail = listOfNotNull(
        status.toString(),
        safeError,
        safeDesc,
    ).joinToString(" ")
    return IllegalStateException("$prefix: $detail".trim())
}

/**
 * Validates the ID token's issuer, audience, expiry, and nonce (OpenID Connect Core 3.1.3.7).
 */
internal fun checkGoogleIdToken(
    idToken: String?,
    expectedNonce: String,
    expectedClientId: String,
    nowMs: Long = currentTimeMillis(),
) {
    if (idToken.isNullOrBlank()) {
        throw IllegalStateException("Google sign-in returned no ID token")
    }
    val parts = idToken.split('.')
    if (parts.size != 3 || parts[1].isBlank()) {
        throw IllegalStateException("Google sign-in returned an ID token that failed validation")
    }
    val claims = runCatching {
        val payloadText = decodeBase64UrlBytes(parts[1]).decodeToString()
        PikAiJson.parseToJsonElement(payloadText).jsonObject
    }.getOrNull()
        ?: throw IllegalStateException("Google sign-in returned an ID token that failed validation")

    val iss = claims["iss"]?.jsonPrimitive?.contentOrNull
    val aud = claims["aud"]?.jsonPrimitive?.contentOrNull
    val nonce = claims["nonce"]?.jsonPrimitive?.contentOrNull
    val exp = claims["exp"]?.jsonPrimitive?.longOrNull ?: 0L

    val issuerOk = iss == "https://accounts.google.com" || iss == "accounts.google.com"
    val notExpired = exp * 1000L > nowMs - 60_000L
    val nonceOk = constantTimeEquals(expectedNonce, nonce)
    if (!issuerOk || aud != expectedClientId || !nonceOk || !notExpired) {
        throw IllegalStateException("Google sign-in returned an ID token that failed validation")
    }
}

/**
 * Extracts and validates the authorization code from a pasted redirect URL
 * (mirrors TS `authorizationCodeFromRedirect` for Google AI Ultra plan).
 */
internal fun parseGoogleAiUltraManualRedirect(address: String, expectedState: String): Map<String, String> {
    val trimmed = address.trim()
    val lower = trimmed.lowercase()
    val schemeEnd = when {
        lower.startsWith("http://") -> 7
        lower.startsWith("https://") -> 8
        else -> -1
    }
    if (schemeEnd < 0 || trimmed.length <= schemeEnd || trimmed.any { it.isWhitespace() }) {
        throw IllegalArgumentException("Expected the full address from the browser's address bar")
    }
    val authorityEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemeEnd)
        .let { if (it < 0) trimmed.length else it }
    if (authorityEnd == schemeEnd) {
        throw IllegalArgumentException("Expected the full address from the browser's address bar")
    }

    val qIdx = trimmed.indexOf('?', startIndex = schemeEnd)
    val rawQuery = if (qIdx >= 0) trimmed.substring(qIdx + 1) else ""
    val params = parseOAuthQueryParams(rawQuery)
    if (!constantTimeEquals(expectedState, params["state"])) {
        throw IllegalStateException("State mismatch")
    }
    val err = params["error"]
    if (!err.isNullOrBlank()) {
        val desc = sanitizeOAuthErrorText(params["error_description"] ?: err).ifEmpty { "authorization_error" }
        throw IllegalStateException("Google AI Ultra plan authorization failed: $desc")
    }
    val code = params["code"]
    if (code.isNullOrBlank()) {
        throw IllegalStateException("Missing authorization code")
    }
    return params
}

private fun buildGoogleAuthorizeUrl(
    clientId: String,
    redirectUri: String,
    challenge: String,
    state: String,
    nonce: String,
): String {
    val params = linkedMapOf(
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "response_type" to "code",
        "scope" to GOOGLE_AI_ULTRA_SCOPES,
        "code_challenge" to challenge,
        "code_challenge_method" to "S256",
        "state" to state,
        "nonce" to nonce,
    )
    val query = params.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    return "$GOOGLE_AI_ULTRA_AUTHORIZE_URL?$query"
}
