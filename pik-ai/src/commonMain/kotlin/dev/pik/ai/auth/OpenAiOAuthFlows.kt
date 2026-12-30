package dev.pik.ai.auth

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.createDefaultHttpClient
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getEnv
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val OPENAI_AUTH_BASE = "https://auth.openai.com"
private const val CHATGPT_AUTHORIZE_URL = "$OPENAI_AUTH_BASE/api/accounts/authorize"
private const val CHATGPT_TOKEN_URL = "$OPENAI_AUTH_BASE/api/accounts/oauth/token"
private const val CHATGPT_DYNAMIC_CLIENT_ID = "dynamic_agent_client"
private const val CHATGPT_RESOURCE = "https://api.openai.com/v1"
private const val CHATGPT_DIRECT_TOKEN_SCOPE = "chatgpt.tokens.use.direct"
private const val CHATGPT_SCOPE = "openid profile email offline_access resource.invoke $CHATGPT_DIRECT_TOKEN_SCOPE"
private const val CHATGPT_CALLBACK_PORT = 1455
private const val CHATGPT_CALLBACK_PATH = "/auth/callback"
private const val CHATGPT_REDIRECT_URI = "http://127.0.0.1:$CHATGPT_CALLBACK_PORT$CHATGPT_CALLBACK_PATH"
private const val CHATGPT_EXPIRY_MARGIN_MS = 3 * 60 * 1000L

private const val CODEX_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
private const val CODEX_AUTHORIZE_URL = "$OPENAI_AUTH_BASE/oauth/authorize"
private const val CODEX_TOKEN_URL = "$OPENAI_AUTH_BASE/oauth/token"
private const val CODEX_REDIRECT_URI = "http://localhost:1455/auth/callback"
private const val CODEX_DEVICE_USER_CODE_URL = "$OPENAI_AUTH_BASE/api/accounts/deviceauth/usercode"
private const val CODEX_DEVICE_TOKEN_URL = "$OPENAI_AUTH_BASE/api/accounts/deviceauth/token"
private const val CODEX_DEVICE_VERIFICATION_URI = "$OPENAI_AUTH_BASE/codex/device"
private const val CODEX_DEVICE_REDIRECT_URI = "$OPENAI_AUTH_BASE/deviceauth/callback"
private const val CODEX_SCOPE = "openid profile email offline_access"
private const val CODEX_JWT_CLAIM_PATH = "https://api.openai.com/auth"
private const val CODEX_DEVICE_TIMEOUT_SECONDS = 15 * 60
private const val DEFAULT_OAUTH_CALLBACK_TIMEOUT_MS = 10L * 60L * 1000L
private const val DEFAULT_OAUTH_HTTP_TIMEOUT_MS = 30_000L
private const val MAX_OAUTH_RESPONSE_BYTES = 256 * 1024

private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)

/**
 * OpenAI Responses API token sharing through Sign in with ChatGPT.
 * Direct port of TS `packages/ai/src/auth/oauth/openai-chatgpt.ts`.
 */
public class OpenAiChatGptOAuthHandler(
    private val httpClientFactory: () -> HttpClient = ::createDefaultHttpClient,
    private val ownsHttpClient: Boolean = true,
    private val tokenUrl: String = CHATGPT_TOKEN_URL,
    private val enableLocalCallbackServer: Boolean = true,
) : OAuthAuthHandler {
    override val name: String = "OpenAI (ChatGPT subscription)"
    override val isSubscription: Boolean = true
    override val loginLabel: String = "Sign in with ChatGPT"

    override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential {
        val deviceId = options.getDeviceId().trim()
        require(UUID_REGEX.matches(deviceId)) {
            "Sign in with ChatGPT requires a valid UUID device ID for this installation"
        }
        val hostId = "urn:uuid:${deviceId.lowercase()}"
        val pkce = generatePkce()
        val state = generateOAuthState(32)
        val nonce = generateOAuthState(32)
        val callbackHost = getEnv("PIK_OAUTH_CALLBACK_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"

        val callbackServer = if (enableLocalCallbackServer) {
            try {
                startOAuthCallbackServer(
                    providerName = "OpenAI",
                    host = callbackHost,
                    port = CHATGPT_CALLBACK_PORT,
                    path = CHATGPT_CALLBACK_PATH,
                    expectedState = state,
                )
            } catch (e: Throwable) {
                throw IllegalStateException(
                    "Could not start OAuth callback server on $callbackHost:$CHATGPT_CALLBACK_PORT (${e.message}). " +
                        "Port $CHATGPT_CALLBACK_PORT may be in use by another unfinished login or Codex CLI.",
                    e,
                )
            }
        } else {
            null
        }

        val authUrl = buildUrl(
            CHATGPT_AUTHORIZE_URL,
            linkedMapOf(
                "client_id" to CHATGPT_DYNAMIC_CLIENT_ID,
                "agent_name_hint" to options.agentName,
                "ext_agent_host_id" to hostId,
                "response_type" to "code",
                "redirect_uri" to CHATGPT_REDIRECT_URI,
                "resource" to CHATGPT_RESOURCE,
                "scope" to CHATGPT_SCOPE,
                "state" to state,
                "code_challenge" to pkce.challenge,
                "code_challenge_method" to "S256",
                "nonce" to nonce,
            ),
        )
        interaction.notify(
            AuthEvent.AuthUrl(
                url = authUrl,
                instructions = if (callbackServer != null) {
                    "Listening for browser callback on ${callbackServer.redirectUri}. Complete sign-in in your browser (or paste the final redirect URL here)."
                } else {
                    "Complete sign-in in your browser and paste the final redirect URL here."
                },
            ),
        )

        val authParams = try {
            raceCallbackOrManual(
                callbackServer = callbackServer,
                interaction = interaction,
                prompt = AuthPrompt.ManualCode(
                    message = "Complete login in your browser, or paste the final redirect URL here",
                    placeholder = CHATGPT_REDIRECT_URI,
                ),
                parseManual = { raw -> parseChatGptManualCallback(raw, state) },
            )
        } finally {
            callbackServer?.close()
        }

        val code = authParams["code"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing authorization code")
        val clientId = authParams["client_id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("OpenAI OAuth registration callback did not contain an issued client ID")

        interaction.notify(AuthEvent.Progress("Exchanging authorization code for tokens..."))
        return withHttpClient { client ->
            val tokenObj = postForm(
                client = client,
                url = tokenUrl,
                fields = linkedMapOf(
                    "grant_type" to "authorization_code",
                    "client_id" to clientId,
                    "code" to code,
                    "code_verifier" to pkce.verifier,
                    "redirect_uri" to CHATGPT_REDIRECT_URI,
                    "resource" to CHATGPT_RESOURCE,
                ),
            )
            if (tokenObj["id_token"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                throw IllegalStateException("OpenAI OAuth token response did not contain an ID token")
            }
            credentialFromChatGptToken(tokenObj, clientId)
        }
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
        val clientId = credential.clientId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Stored OpenAI OAuth credential does not contain an issued client ID; reconnect ChatGPT")
        return withHttpClient { client ->
            val tokenObj = postForm(
                client = client,
                url = tokenUrl,
                fields = linkedMapOf(
                    "grant_type" to "refresh_token",
                    "client_id" to clientId,
                    "refresh_token" to credential.refresh,
                    "resource" to CHATGPT_RESOURCE,
                ),
            )
            credentialFromChatGptToken(tokenObj, clientId)
        }
    }

    override suspend fun toAuth(credential: OAuthCredential): ModelAuth =
        ModelAuth(apiKey = credential.access)

    private suspend fun <T> withHttpClient(block: suspend (HttpClient) -> T): T {
        val client = httpClientFactory()
        return try {
            block(client)
        } finally {
            if (ownsHttpClient) client.close()
        }
    }
}

/**
 * OpenAI Codex (ChatGPT Plus/Pro) OAuth flow supporting both Browser PKCE and Headless Device Code.
 * Direct port of TS `packages/ai/src/auth/oauth/openai-codex.ts`.
 */
public class OpenAiCodexOAuthHandler(
    private val httpClientFactory: () -> HttpClient = ::createDefaultHttpClient,
    private val ownsHttpClient: Boolean = true,
    private val tokenUrl: String = CODEX_TOKEN_URL,
    private val deviceUserCodeUrl: String = CODEX_DEVICE_USER_CODE_URL,
    private val deviceTokenUrl: String = CODEX_DEVICE_TOKEN_URL,
) : OAuthAuthHandler {
    override val name: String = "OpenAI (ChatGPT Plus/Pro)"
    override val isSubscription: Boolean = true
    override val loginLabel: String = "Sign in with ChatGPT Plus/Pro (Codex)"

    override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential {
        val method = interaction.prompt(
            AuthPrompt.Select(
                message = "Select OpenAI Codex login method:",
                options = listOf(
                    AuthSelectOption("browser", "Browser login (default)"),
                    AuthSelectOption("device_code", "Device code login (headless)"),
                ),
            ),
        )
        return when (method) {
            "device_code" -> loginDeviceCode(interaction)
            "browser" -> loginBrowser(interaction, options)
            else -> throw IllegalArgumentException("Unknown OpenAI Codex login method: $method")
        }
    }

    private suspend fun loginBrowser(interaction: AuthInteraction, options: LoginOptions): OAuthCredential {
        val pkce = generatePkce()
        val state = generateHexState(16)
        val callbackHost = getEnv("PIK_OAUTH_CALLBACK_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"

        val callbackServer = runCatching {
            startOAuthCallbackServer(
                providerName = "OpenAI",
                host = callbackHost,
                port = 1455,
                path = "/auth/callback",
                expectedState = state,
            )
        }.getOrNull()

        val authUrl = buildUrl(
            CODEX_AUTHORIZE_URL,
            linkedMapOf(
                "response_type" to "code",
                "client_id" to CODEX_CLIENT_ID,
                "redirect_uri" to CODEX_REDIRECT_URI,
                "scope" to CODEX_SCOPE,
                "code_challenge" to pkce.challenge,
                "code_challenge_method" to "S256",
                "state" to state,
                "id_token_add_organizations" to "true",
                "codex_cli_simplified_flow" to "true",
                "originator" to options.agentName.lowercase(),
            ),
        )
        interaction.notify(
            AuthEvent.AuthUrl(
                url = authUrl,
                instructions = if (callbackServer != null) {
                    "Listening for browser callback on ${callbackServer.redirectUri}. Complete sign-in in your browser (or paste the code / redirect URL here)."
                } else {
                    "A browser window should open. Paste the authorization code or redirect URL here to finish."
                },
            ),
        )

        val params = try {
            raceCallbackOrManual(
                callbackServer = callbackServer,
                interaction = interaction,
                prompt = AuthPrompt.ManualCode(
                    message = "Complete login in your browser, or paste the authorization code / redirect URL here",
                    placeholder = CODEX_REDIRECT_URI,
                ),
                parseManual = { raw -> parseCodexManualInput(raw, state) },
            )
        } finally {
            callbackServer?.close()
        }

        val code = params["code"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing authorization code")
        interaction.notify(AuthEvent.Progress("Exchanging authorization code for tokens..."))
        return exchangeCodexCode(code, pkce.verifier, CODEX_REDIRECT_URI)
    }

    private suspend fun loginDeviceCode(interaction: AuthInteraction): OAuthCredential = withHttpClient { client ->
        val (startStatus, startBody) = postJsonBounded(
            client = client,
            url = deviceUserCodeUrl,
            body = PikAiJson.encodeToString(JsonObject.serializer(), buildJsonObject { put("client_id", CODEX_CLIENT_ID) }),
        )
        if (startStatus !in 200..299) {
            throw IllegalStateException("OpenAI Codex device code request failed ($startStatus): $startBody")
        }
        val startJson = PikAiJson.parseToJsonElement(startBody).jsonObject
        val deviceAuthId = startJson["device_auth_id"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Missing device_auth_id in device code response")
        val userCode = startJson["user_code"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Missing user_code in device code response")
        val intervalSec = startJson["interval"]?.jsonPrimitive?.intOrNull
            ?: startJson["interval"]?.jsonPrimitive?.contentOrNull?.trim()?.toIntOrNull()
            ?: 5

        interaction.notify(
            AuthEvent.DeviceCode(
                userCode = userCode,
                verificationUri = CODEX_DEVICE_VERIFICATION_URI,
                intervalSeconds = intervalSec,
                expiresInSeconds = CODEX_DEVICE_TIMEOUT_SECONDS,
            ),
        )

        val deadline = currentTimeMillis() + CODEX_DEVICE_TIMEOUT_SECONDS * 1000L
        var intervalMs = (intervalSec.coerceAtLeast(1)) * 1000L
        while (currentTimeMillis() < deadline) {
            val (status, body) = postJsonBounded(
                client = client,
                url = deviceTokenUrl,
                body = PikAiJson.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("device_auth_id", deviceAuthId)
                        put("user_code", userCode)
                    },
                ),
            )
            if (status in 200..299) {
                val json = PikAiJson.parseToJsonElement(body).jsonObject
                val authCode = json["authorization_code"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("Missing authorization_code in device auth response")
                val codeVerifier = json["code_verifier"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("Missing code_verifier in device auth response")
                return@withHttpClient exchangeCodexCodeWithClient(client, authCode, codeVerifier, CODEX_DEVICE_REDIRECT_URI)
            }
            if (status == 403 || status == 404) {
                delay(intervalMs)
                continue
            }
            val errCode = runCatching {
                val obj = PikAiJson.parseToJsonElement(body).jsonObject
                val err = obj["error"]
                if (err is JsonObject) err["code"]?.jsonPrimitive?.contentOrNull
                else err?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            when (errCode) {
                "deviceauth_authorization_pending" -> delay(intervalMs)
                "slow_down" -> {
                    intervalMs += 5000L
                    delay(intervalMs)
                }
                else -> throw IllegalStateException("OpenAI Codex device auth failed ($status): $body")
            }
        }
        throw IllegalStateException("OpenAI Codex device code flow timed out")
    }

    private suspend fun exchangeCodexCode(code: String, verifier: String, redirectUri: String): OAuthCredential =
        withHttpClient { client ->
            exchangeCodexCodeWithClient(client, code, verifier, redirectUri)
        }

    private suspend fun exchangeCodexCodeWithClient(
        client: HttpClient,
        code: String,
        verifier: String,
        redirectUri: String,
    ): OAuthCredential {
        val tokenObj = postForm(
            client = client,
            url = tokenUrl,
            fields = linkedMapOf(
                "grant_type" to "authorization_code",
                "client_id" to CODEX_CLIENT_ID,
                "code" to code,
                "code_verifier" to verifier,
                "redirect_uri" to redirectUri,
            ),
        )
        return credentialFromCodexToken(tokenObj)
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential = withHttpClient { client ->
        val tokenObj = postForm(
            client = client,
            url = tokenUrl,
            fields = linkedMapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to credential.refresh,
                "client_id" to CODEX_CLIENT_ID,
            ),
        )
        credentialFromCodexToken(tokenObj)
    }

    override suspend fun toAuth(credential: OAuthCredential): ModelAuth = ModelAuth(
        apiKey = credential.access,
        headers = credential.accountId?.let { mapOf("chatgpt-account-id" to it) },
    )

    private suspend fun <T> withHttpClient(block: suspend (HttpClient) -> T): T {
        val client = httpClientFactory()
        return try {
            block(client)
        } finally {
            if (ownsHttpClient) client.close()
        }
    }
}

/**
 * Races the local HTTP callback server against optional manual URL/code paste.
 *
 * IMPORTANT: Terminal `readLine()` on JVM/Windows is a blocking native OS call that ignores
 * coroutine cancellation. Running it inside `coroutineScope` would deadlock return even after
 * the browser callback succeeds! Instead we run the manual prompt in a detached supervisor scope
 * so [winner] resolves instantaneously on browser callback, and blank/EOF stdin input (e.g. under
 * Gradle non-plain mode or an accidental Enter key) never aborts the active callback server.
 */
internal suspend fun raceCallbackOrManual(
    callbackServer: OAuthCallbackHandle?,
    interaction: AuthInteraction,
    prompt: AuthPrompt.ManualCode,
    parseManual: (String) -> Map<String, String>,
    callbackTimeoutMs: Long = DEFAULT_OAUTH_CALLBACK_TIMEOUT_MS,
    failOnInvalidManualInput: Boolean = false,
): Map<String, String> {
    if (callbackServer == null) {
        return parseManual(interaction.prompt(prompt))
    }

    val winner = CompletableDeferred<Map<String, String>>()
    val raceParent = SupervisorJob()
    val raceScope = CoroutineScope(raceParent + Dispatchers.Default)

    val callbackJob = raceScope.launch {
        try {
            val params = callbackServer.awaitCallback()
            winner.complete(params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            winner.completeExceptionally(e)
        }
    }

    val manualJob = raceScope.launch {
        while (!winner.isCompleted) {
            val raw = try {
                interaction.prompt(prompt)
            } catch (_: CancellationException) {
                return@launch
            } catch (_: Throwable) {
                // Stdin unavailable or closed (e.g. Gradle daemon pipe): keep waiting for browser callback.
                return@launch
            }
            if (winner.isCompleted) return@launch
            if (raw.isBlank()) {
                // Empty line / EOF: do not abort the browser callback server; stop manual polling on EOF.
                return@launch
            }
            try {
                val parsed = parseManual(raw)
                winner.complete(parsed)
                return@launch
            } catch (e: Throwable) {
                if (failOnInvalidManualInput) {
                    winner.completeExceptionally(e)
                    return@launch
                }
                interaction.notify(AuthEvent.Info("Manual input ignored (${e.message}); still waiting for browser callback..."))
            }
        }
    }

    return try {
        val effectiveTimeout = callbackTimeoutMs.coerceAtLeast(1L)
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(effectiveTimeout) {
                winner.await()
            }
        } ?: throw IllegalStateException("OAuth browser callback timed out after ${callbackTimeoutMs}ms")
    } finally {
        callbackJob.cancel()
        manualJob.cancel()
        raceParent.cancel()
    }
}

internal suspend fun <T> withRealAuthTimeout(timeoutMs: Long, block: suspend () -> T): T =
    withContext(Dispatchers.Default) { withTimeout(timeoutMs) { block() } }

internal suspend fun <T> withNoRedirectClient(
    client: HttpClient,
    block: suspend (HttpClient) -> T,
): T {
    if (client.pluginOrNull(HttpRedirect) == null) return block(client)
    val noRedirect = HttpClient(client.engine) { followRedirects = false }
    return try {
        block(noRedirect)
    } finally {
        runCatching { noRedirect.close() }
    }
}

internal suspend fun readBoundedAuthBody(channel: ByteReadChannel, maxBytes: Int): String {
    val out = ArrayList<ByteArray>()
    var total = 0
    val buf = ByteArray(minOf(4096, maxBytes.coerceAtLeast(1)))
    while (!channel.isClosedForRead) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) continue
        if (total + n > maxBytes) {
            runCatching { channel.cancel() }
            throw IllegalStateException("OAuth response body exceeded limit of $maxBytes bytes")
        }
        out.add(buf.copyOf(n))
        total += n
    }
    if (total == 0) return ""
    val merged = ByteArray(total)
    var pos = 0
    for (chunk in out) {
        chunk.copyInto(merged, pos)
        pos += chunk.size
    }
    return merged.decodeToString()
}

private suspend fun postJsonBounded(
    client: HttpClient,
    url: String,
    body: String,
): Pair<Int, String> = withNoRedirectClient(client) { safeClient ->
    withRealAuthTimeout(DEFAULT_OAUTH_HTTP_TIMEOUT_MS) {
        safeClient.preparePost(url) {
            headers { append("Accept", "application/json") }
            contentType(ContentType.Application.Json)
            setBody(body)
        }.execute { resp ->
            val status = resp.status.value
            if (status in 300..399) {
                throw IllegalStateException("Refusing HTTP redirect ($status) on OpenAI OAuth endpoint")
            }
            val text = readBoundedAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
            status to text
        }
    }
}

private suspend fun postForm(
    client: HttpClient,
    url: String,
    fields: Map<String, String>,
): JsonObject = withNoRedirectClient(client) { safeClient ->
    val encoded = fields.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    withRealAuthTimeout(DEFAULT_OAUTH_HTTP_TIMEOUT_MS) {
        safeClient.preparePost(url) {
            headers { append("Accept", "application/json") }
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(encoded)
        }.execute { resp ->
            val status = resp.status.value
            if (status in 300..399) {
                throw IllegalStateException("Refusing HTTP redirect ($status) on OpenAI OAuth token endpoint")
            }
            val text = readBoundedAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
            if (!resp.status.isSuccess()) {
                throw IllegalStateException("OpenAI OAuth token request failed ($status): ${sanitizeOAuthErrorText(text)}")
            }
            PikAiJson.parseToJsonElement(text).jsonObject
        }
    }
}

private fun credentialFromChatGptToken(tokenObj: JsonObject, clientId: String): OAuthCredential {
    val access = tokenObj["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OpenAI OAuth token response has invalid access_token")
    val refresh = tokenObj["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OpenAI OAuth token response has invalid refresh_token")
    val scopeRaw = tokenObj["scope"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OpenAI OAuth token response has invalid scope")
    val expiresInSec = tokenObj["expires_in"]?.jsonPrimitive?.doubleOrNull
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?: throw IllegalStateException("OpenAI OAuth token response has invalid expires_in")
    val scopes = scopeRaw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (CHATGPT_DIRECT_TOKEN_SCOPE !in scopes) {
        throw IllegalStateException("OpenAI OAuth grant did not include $CHATGPT_DIRECT_TOKEN_SCOPE")
    }
    return OAuthCredential(
        access = access,
        refresh = refresh,
        expires = currentTimeMillis() + (expiresInSec * 1000.0).toLong() - CHATGPT_EXPIRY_MARGIN_MS,
        clientId = clientId,
        scopes = scopes,
    )
}

private fun credentialFromCodexToken(tokenObj: JsonObject): OAuthCredential {
    val access = tokenObj["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OpenAI Codex token response missing access_token")
    val refresh = tokenObj["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OpenAI Codex token response missing refresh_token")
    val expiresInSec = tokenObj["expires_in"]?.jsonPrimitive?.doubleOrNull
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?: throw IllegalStateException("OpenAI Codex token response missing expires_in")
    val accountId = extractChatGptAccountIdFromJwt(access)
        ?: throw IllegalStateException("Failed to extract chatgpt_account_id from OpenAI Codex access token")
    return OAuthCredential(
        access = access,
        refresh = refresh,
        expires = currentTimeMillis() + (expiresInSec * 1000.0).toLong(),
        accountId = accountId,
    )
}

@OptIn(ExperimentalEncodingApi::class)
public fun extractChatGptAccountIdFromJwt(jwt: String): String? {
    val parts = jwt.split('.')
    if (parts.size != 3) return null
    val padded = parts[1].let { seg ->
        val rem = seg.length % 4
        if (rem == 0) seg else seg + "=".repeat(4 - rem)
    }
    val payloadBytes = runCatching { Base64.UrlSafe.decode(padded) }.getOrNull() ?: return null
    val payloadJson = runCatching { PikAiJson.parseToJsonElement(payloadBytes.decodeToString()).jsonObject }.getOrNull()
        ?: return null
    return (payloadJson[CODEX_JWT_CLAIM_PATH] as? JsonObject)
        ?.get("chatgpt_account_id")
        ?.jsonPrimitive
        ?.contentOrNull
        ?.takeIf { it.isNotBlank() }
}

internal fun parseChatGptManualCallback(input: String, expectedState: String): Map<String, String> {
    val trimmed = input.trim()
    val qIdx = trimmed.indexOf('?')
    require(trimmed.startsWith(CHATGPT_REDIRECT_URI) && qIdx == CHATGPT_REDIRECT_URI.length) {
        "Paste the full callback URL starting with $CHATGPT_REDIRECT_URI"
    }
    val params = parseOAuthQueryParams(trimmed.substring(qIdx + 1))
    val state = params["state"]
    require(constantTimeEquals(expectedState, state)) { "OAuth state mismatch" }
    params["error"]?.let { throw IllegalStateException("ChatGPT authorization failed: ${sanitizeOAuthErrorText(it)}") }
    return params
}

internal fun parseCodexManualInput(input: String, expectedState: String): Map<String, String> {
    val trimmed = input.trim()
    require(trimmed.isNotEmpty()) { "Missing authorization code" }
    val params = when {
        '?' in trimmed -> parseOAuthQueryParams(trimmed.substringAfter('?'))
        "code=" in trimmed -> parseOAuthQueryParams(trimmed)
        '#' in trimmed -> {
            val (c, s) = trimmed.split('#', limit = 2)
            mapOf("code" to c, "state" to s)
        }
        else -> mapOf("code" to trimmed)
    }
    val state = params["state"]
    if (state != null && !constantTimeEquals(expectedState, state)) {
        throw IllegalStateException("OAuth state mismatch")
    }
    return params
}

private fun buildUrl(base: String, params: Map<String, String>): String {
    val query = params.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    return "$base?$query"
}
