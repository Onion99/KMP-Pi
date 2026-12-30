package dev.pik.ai

import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.api.classifyGoogleInteractionsError
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.Credential
import dev.pik.ai.auth.EcPrivateJwk
import dev.pik.ai.auth.GOOGLE_AI_ULTRA_QUOTA_SCOPE
import dev.pik.ai.auth.GOOGLE_AI_ULTRA_SIGN_IN_AGAIN
import dev.pik.ai.auth.GOOGLE_AI_ULTRA_TOKEN_URL
import dev.pik.ai.auth.GOOGLE_AI_ULTRA_UNPAID_SERVICES_TERMS_URL
import dev.pik.ai.auth.GoogleAiUltraClient
import dev.pik.ai.auth.GoogleAiUltraOAuthHandler
import dev.pik.ai.auth.LoginOptions
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.PureP256Ecdsa
import dev.pik.ai.auth.base64UrlNoPadding
import dev.pik.ai.auth.createDpopProof
import dev.pik.ai.auth.decodeBase64UrlBytes
import dev.pik.ai.auth.ecdsaDerToRaw64
import dev.pik.ai.auth.ecdsaRaw64ToDer
import dev.pik.ai.auth.generateEcP256Jwk
import dev.pik.ai.auth.parseOAuthQueryParams
import dev.pik.ai.auth.sha256
import dev.pik.ai.auth.signEs256Raw
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.ai.model.clampThinkingLevel
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.isRetryableAssistantError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GoogleAiUltraTest {

    private val testClient = GoogleAiUltraClient(clientId = "app-client", clientSecret = "app-secret")
    private val defaultLoginOptions = LoginOptions(getDeviceId = { "11111111-2222-3333-4444-555555555555" })

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val digits = "0123456789ABCDEF"
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(digits[v ushr 4])
                append(digits[v and 0x0F])
            }
        }
    }

    private fun fakeIdToken(
        iss: String = "https://accounts.google.com",
        aud: String = testClient.clientId,
        nonce: String,
        expSec: Long = (currentTimeMillis() / 1000L) + 3600L,
    ): String {
        val hdr = base64UrlNoPadding("""{"alg":"RS256","typ":"JWT"}""".encodeToByteArray())
        val pay = base64UrlNoPadding(
            PikAiJson.encodeToString(
                buildJsonObject {
                    put("iss", iss)
                    put("aud", aud)
                    put("nonce", nonce)
                    put("exp", expSec)
                },
            ).encodeToByteArray(),
        )
        return "$hdr.$pay.sig"
    }

    private fun decodeJwtParts(jwt: String): Pair<JsonObject, JsonObject> {
        val parts = jwt.split('.')
        assertEquals(3, parts.size)
        val hdr = PikAiJson.parseToJsonElement(decodeBase64UrlBytes(parts[0]).decodeToString()).jsonObject
        val pay = PikAiJson.parseToJsonElement(decodeBase64UrlBytes(parts[1]).decodeToString()).jsonObject
        return hdr to pay
    }

    private fun sseFrame(eventType: String, extra: Map<String, kotlinx.serialization.json.JsonElement>): String {
        val obj = JsonObject(mapOf("event_type" to JsonPrimitive(eventType)) + extra)
        return "event: $eventType\ndata: ${PikAiJson.encodeToString(obj)}\n\n"
    }

    @Test
    fun pureP256MatchesRfc6979AppendixA25VectorsAndDerConversionRoundtrips() {
        // RFC 6979 Appendix A.2.5: ECDSA, 256 bits (NIST P-256), SHA-256
        val privBytes = hexToBytes("C9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721")
        val expectedUx = "60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6"
        val expectedUy = "7903FE1008B8BC99A41AE9E95628BC64F2F1B20C2D7E9F5177A3C294D4462299"

        val (ux, uy) = PureP256Ecdsa.derivePublicKey(privBytes)
        assertEquals(expectedUx, bytesToHex(ux))
        assertEquals(expectedUy, bytesToHex(uy))

        val jwk = EcPrivateJwk(
            kty = "EC",
            crv = "P-256",
            x = base64UrlNoPadding(ux),
            y = base64UrlNoPadding(uy),
            d = base64UrlNoPadding(privBytes),
        )

        val sigSample = PureP256Ecdsa.signRaw(jwk, "sample".encodeToByteArray())
        assertEquals(
            "EFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716" +
                "F7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8",
            bytesToHex(sigSample),
        )
        assertTrue(PureP256Ecdsa.verifyRaw(jwk, "sample".encodeToByteArray(), sigSample))
        assertFalse(PureP256Ecdsa.verifyRaw(jwk, "tampered".encodeToByteArray(), sigSample))

        val sigTest = PureP256Ecdsa.signRaw(jwk, "test".encodeToByteArray())
        assertEquals(
            "F1ABB023518351CD71D881567B1EA663ED3EFCF6C5132B354F28D3B0B7D38367" +
                "019F4113742A2B14BD25926B49C649155F267E60D3814B4C0CC84250E46F0083",
            bytesToHex(sigTest),
        )
        assertTrue(PureP256Ecdsa.verifyRaw(jwk, "test".encodeToByteArray(), sigTest))

        // ASN.1 DER <-> IEEE P1363 raw64 roundtrip (including leading zero byte on `s` in `sigTest`)
        assertContentEquals(sigSample, ecdsaDerToRaw64(ecdsaRaw64ToDer(sigSample)))
        assertContentEquals(sigTest, ecdsaDerToRaw64(ecdsaRaw64ToDer(sigTest)))
    }

    @Test
    fun platformP256DpopKeyAndProofVerifyCleanly() = runTest {
        val key = generateEcP256Jwk()
        assertEquals("EC", key.kty)
        assertEquals("P-256", key.crv)
        assertEquals(32, decodeBase64UrlBytes(key.x).size)
        assertEquals(32, decodeBase64UrlBytes(key.y).size)
        assertEquals(32, decodeBase64UrlBytes(key.d).size)

        val proof = createDpopProof(key, jti = "jti-1", nonce = "nonce-1", iatSec = 1_764_072_000L)
        val parts = proof.split('.')
        assertEquals(3, parts.size)
        val (hdr, pay) = decodeJwtParts(proof)
        assertEquals("dpop+jwt", hdr["typ"]?.jsonPrimitive?.contentOrNull)
        assertEquals("ES256", hdr["alg"]?.jsonPrimitive?.contentOrNull)
        val jwkHeader = hdr["jwk"]!!.jsonObject
        // Google rejects extra JWK fields (`d`, `ext`, `key_ops`).
        assertEquals(setOf("kty", "crv", "x", "y"), jwkHeader.keys)
        assertEquals("jti-1", pay["jti"]?.jsonPrimitive?.contentOrNull)
        assertEquals("nonce-1", pay["nonce"]?.jsonPrimitive?.contentOrNull)
        assertEquals("POST", pay["htm"]?.jsonPrimitive?.contentOrNull)
        assertEquals(GOOGLE_AI_ULTRA_TOKEN_URL, pay["htu"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1_764_072_000L, pay["iat"]?.jsonPrimitive?.longOrNull)

        val rawSig = decodeBase64UrlBytes(parts[2])
        assertEquals(64, rawSig.size)
        assertTrue(PureP256Ecdsa.verifyRaw(key, "${parts[0]}.${parts[1]}".encodeToByteArray(), rawSig))
    }

    @Test
    fun loginRejectsMissingOrMismatchedStateBeforeTokenExchange() = runTest {
        var fetchCalls = 0
        val mockClient = HttpClient(MockEngine {
            fetchCalls++
            respond("{}", HttpStatusCode.BadRequest)
        })
        val handler = GoogleAiUltraOAuthHandler(
            client = testClient,
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            enableLocalCallbackServer = false,
            fallbackRedirectUri = "http://127.0.0.1:43210/oauth2callback",
        )

        suspend fun loginWith(buildRedirect: (redirectUri: String, state: String) -> String) {
            var authUrl = ""
            handler.login(
                interaction = object : AuthInteraction {
                    override fun notify(event: AuthEvent) {
                        if (event is AuthEvent.AuthUrl) authUrl = event.url
                    }

                    override suspend fun prompt(prompt: AuthPrompt): String {
                        val params = parseOAuthQueryParams(authUrl.substringAfter('?'))
                        return buildRedirect(params["redirect_uri"]!!, params["state"]!!)
                    }
                },
                options = defaultLoginOptions,
            )
        }

        val errMissing = assertFailsWith<IllegalStateException> {
            loginWith { redirectUri, _ -> "$redirectUri?code=4%2F0Aabc" }
        }
        assertTrue("State mismatch" in errMissing.message.orEmpty())

        val errWrong = assertFailsWith<IllegalStateException> {
            loginWith { redirectUri, _ -> "$redirectUri?code=4%2F0Aabc&state=someone-else" }
        }
        assertTrue("State mismatch" in errWrong.message.orEmpty())
        assertEquals(0, fetchCalls)
        mockClient.close()
    }

    @Test
    fun loginShowsUnpaidServicesNoticeRightAfterAuthUrl() = runTest {
        val mockClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.BadRequest) })
        val handler = GoogleAiUltraOAuthHandler(
            client = testClient,
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            enableLocalCallbackServer = false,
            fallbackRedirectUri = "http://127.0.0.1:43210/oauth2callback",
        )
        val eventTypes = mutableListOf<String>()
        var infoLinks: List<Pair<String, String>> = emptyList()

        assertFailsWith<IllegalStateException> {
            handler.login(
                interaction = object : AuthInteraction {
                    override fun notify(event: AuthEvent) {
                        when (event) {
                            is AuthEvent.AuthUrl -> eventTypes += "auth_url"
                            is AuthEvent.Info -> {
                                eventTypes += "info"
                                infoLinks = event.links
                            }
                            is AuthEvent.Progress -> eventTypes += "progress"
                            is AuthEvent.DeviceCode -> eventTypes += "device_code"
                        }
                    }

                    override suspend fun prompt(prompt: AuthPrompt): String =
                        "http://127.0.0.1:43210/oauth2callback?state=other&code=abc"
                },
                options = defaultLoginOptions,
            )
        }

        assertEquals(listOf("auth_url", "info"), eventTypes.take(2))
        assertEquals(listOf("Unpaid Services terms" to GOOGLE_AI_ULTRA_UNPAID_SERVICES_TERMS_URL), infoLinks)
        mockClient.close()
    }

    @Test
    fun loginExchangesDecodedCodeWithDpopCodeHashJtiValidatesIdTokenAndPersistsTsCompatibleJson() = runTest {
        var sentBody = ""
        var sentDpop = ""
        var capturedNonce = ""
        val mockClient = HttpClient(MockEngine { req ->
            sentBody = req.body.toByteArray().decodeToString()
            sentDpop = req.headers["DPoP"] ?: ""
            respond(
                content = PikAiJson.encodeToString(
                    buildJsonObject {
                        put("access_token", "ya29.ultra-access")
                        put("refresh_token", "1//ultra-refresh")
                        put("expires_in", 3599)
                        put("scope", "openid email profile $GOOGLE_AI_ULTRA_QUOTA_SCOPE")
                        put("id_token", fakeIdToken(nonce = capturedNonce))
                    },
                ),
                status = HttpStatusCode.OK,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                    // Code-exchange DPoP-Nonce must NOT be stored (refreshes use a separate nonce).
                    "DPoP-Nonce" to listOf("exchange-nonce-should-not-be-kept"),
                ),
            )
        })

        val handler = GoogleAiUltraOAuthHandler(
            client = testClient,
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            enableLocalCallbackServer = false,
            fallbackRedirectUri = "http://127.0.0.1:43210/oauth2callback",
        )

        var authUrl = ""
        val cred = handler.login(
            interaction = object : AuthInteraction {
                override fun notify(event: AuthEvent) {
                    if (event is AuthEvent.AuthUrl) authUrl = event.url
                }

                override suspend fun prompt(prompt: AuthPrompt): String {
                    val params = parseOAuthQueryParams(authUrl.substringAfter('?'))
                    capturedNonce = params["nonce"]!!
                    return "${params["redirect_uri"]}?state=${params["state"]}&code=4%2F0Aabc"
                }
            },
            options = defaultLoginOptions,
        )

        val form = parseOAuthQueryParams(sentBody)
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("4/0Aabc", form["code"])
        assertEquals("app-client", form["client_id"])
        assertEquals("app-secret", form["client_secret"])
        assertEquals("http://127.0.0.1:43210/oauth2callback", form["redirect_uri"])

        // DPoP proof for code exchange MUST use base64url(SHA-256(code)) as jti
        val (_, dpopPayload) = decodeJwtParts(sentDpop)
        assertEquals(base64UrlNoPadding(sha256("4/0Aabc".encodeToByteArray())), dpopPayload["jti"]?.jsonPrimitive?.contentOrNull)

        assertEquals("ya29.ultra-access", cred.access)
        assertEquals("1//ultra-refresh", cred.refresh)
        assertNotNull(cred.dpopKey)
        assertNull(cred.dpopNonce)

        // Verify TS Pi `auth.json` wire compatibility
        val serialized = PikAiJson.encodeToString(Credential.serializer(), cred)
        val jsonObj = PikAiJson.parseToJsonElement(serialized).jsonObject
        assertEquals("oauth", jsonObj["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("ya29.ultra-access", jsonObj["access"]?.jsonPrimitive?.contentOrNull)
        assertEquals("1//ultra-refresh", jsonObj["refresh"]?.jsonPrimitive?.contentOrNull)
        val dpopObj = jsonObj["dpopKey"]!!.jsonObject
        assertEquals(setOf("kty", "crv", "x", "y", "d"), dpopObj.keys)
        assertEquals(cred, PikAiJson.decodeFromString(Credential.serializer(), serialized))

        // toAuth uses plain Authorization: Bearer header, no apiKey
        val modelAuth = handler.toAuth(cred)
        assertNull(modelAuth.apiKey)
        assertEquals("Bearer ya29.ultra-access", modelAuth.headers?.get("Authorization"))
        mockClient.close()
    }

    @Test
    fun loginRejectsMissingQuotaScopeOrInvalidIdToken() = runTest {
        var capturedNonce = ""
        var responseJson = ""
        val mockClient = HttpClient(MockEngine {
            respond(
                content = responseJson,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val handler = GoogleAiUltraOAuthHandler(
            client = testClient,
            httpClientFactory = { mockClient },
            ownsHttpClient = false,
            enableLocalCallbackServer = false,
            fallbackRedirectUri = "http://127.0.0.1:43210/oauth2callback",
        )

        suspend fun attempt() {
            var authUrl = ""
            handler.login(
                interaction = object : AuthInteraction {
                    override fun notify(event: AuthEvent) {
                        if (event is AuthEvent.AuthUrl) authUrl = event.url
                    }

                    override suspend fun prompt(prompt: AuthPrompt): String {
                        val params = parseOAuthQueryParams(authUrl.substringAfter('?'))
                        capturedNonce = params["nonce"]!!
                        return "${params["redirect_uri"]}?state=${params["state"]}&code=code1"
                    }
                },
                options = defaultLoginOptions,
            )
        }

        // Missing peruserquota scope
        responseJson = """{"access_token":"a","refresh_token":"r","scope":"openid email","id_token":"x.y.z"}"""
        val scopeErr = assertFailsWith<IllegalStateException> { attempt() }
        assertTrue("did not grant access" in scopeErr.message.orEmpty())

        // Wrong nonce in ID token
        responseJson = PikAiJson.encodeToString(
            buildJsonObject {
                put("access_token", "a")
                put("refresh_token", "r")
                put("scope", "openid $GOOGLE_AI_ULTRA_QUOTA_SCOPE")
                put("id_token", fakeIdToken(nonce = "wrong-nonce"))
            },
        )
        val idErr = assertFailsWith<IllegalStateException> { attempt() }
        assertTrue("ID token that failed validation" in idErr.message.orEmpty())
        assertTrue(capturedNonce.isNotEmpty())
        mockClient.close()
    }

    @Test
    fun refreshHandlesClockSkewNonceRetriesPreservesWorkingNonceAndFinalErrors() = runTest {
        val dpopKey = generateEcP256Jwk()
        val baseCred = OAuthCredential(
            access = "old",
            refresh = "refresh-token",
            expires = 0L,
            dpopKey = dpopKey,
        )
        val tokensBody = """{"access_token":"new","expires_in":3599}"""
        val serverDate = "Wed, 25 Nov 2026 12:00:00 GMT"
        val expectedServerSec = 1_795_608_000L // 2026-11-25T12:00:00Z

        // 1. Retries once with Google's time when local clock is ahead
        run {
            val proofs = mutableListOf<JsonObject>()
            val queue = ArrayDeque(
                listOf(
                    Triple(HttpStatusCode.BadRequest, """{"error":"invalid_dpop_proof"}""", mapOf("date" to listOf(serverDate))),
                    Triple(HttpStatusCode.OK, tokensBody, mapOf("dpop-nonce" to listOf("n1"))),
                ),
            )
            val mock = HttpClient(MockEngine { req ->
                proofs += decodeJwtParts(req.headers["DPoP"]!!).second
                val (st, body, hdrs) = queue.removeFirst()
                respond(body, st, headersOf(*hdrs.entries.map { it.key to it.value }.toTypedArray()))
            })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val next = handler.refresh(baseCred)
            assertEquals(2, proofs.size)
            assertEquals(expectedServerSec, proofs[1]["iat"]?.jsonPrimitive?.longOrNull)
            assertNotEquals(proofs[0]["jti"], proofs[1]["jti"])
            assertEquals("new", next.access)
            assertEquals("n1", next.dpopNonce)
            mock.close()
        }

        // 2. Handles a nonce rejection AND a clock rejection in one refresh
        run {
            val proofs = mutableListOf<JsonObject>()
            val queue = ArrayDeque(
                listOf(
                    Triple(
                        HttpStatusCode.BadRequest,
                        """{"error":"use_dpop_nonce"}""",
                        mapOf("dpop-nonce" to listOf("n1"), "date" to listOf(serverDate)),
                    ),
                    Triple(
                        HttpStatusCode.BadRequest,
                        """{"error":"invalid_dpop_proof"}""",
                        mapOf("date" to listOf(serverDate)),
                    ),
                    Triple(HttpStatusCode.OK, tokensBody, emptyMap()),
                ),
            )
            val mock = HttpClient(MockEngine { req ->
                proofs += decodeJwtParts(req.headers["DPoP"]!!).second
                val (st, body, hdrs) = queue.removeFirst()
                respond(body, st, headersOf(*hdrs.entries.map { it.key to it.value }.toTypedArray()))
            })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val next = handler.refresh(baseCred)
            assertEquals(listOf(null, "n1", "n1"), proofs.map { it["nonce"]?.jsonPrimitive?.contentOrNull })
            assertEquals(expectedServerSec, proofs[2]["iat"]?.jsonPrimitive?.longOrNull)
            assertEquals("new", next.access)
            assertEquals("n1", next.dpopNonce)
            mock.close()
        }

        // 3. Keeps the nonce that worked when the successful response sends none
        run {
            val queue = ArrayDeque(
                listOf(
                    Triple(HttpStatusCode.BadRequest, """{"error":"use_dpop_nonce"}""", mapOf("dpop-nonce" to listOf("n2"))),
                    Triple(HttpStatusCode.OK, tokensBody, emptyMap()),
                ),
            )
            val mock = HttpClient(MockEngine {
                val (st, body, hdrs) = queue.removeFirst()
                respond(body, st, headersOf(*hdrs.entries.map { it.key to it.value }.toTypedArray()))
            })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val next = handler.refresh(baseCred.copy(dpopNonce = "n1"))
            assertEquals("n2", next.dpopNonce)
            mock.close()
        }

        // 4. Asks to sign in again on invalid_grant and unauthorized_client
        for (errCode in listOf("invalid_grant", "unauthorized_client")) {
            val mock = HttpClient(MockEngine {
                respond("""{"error":"$errCode"}""", HttpStatusCode.BadRequest)
            })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val ex = assertFailsWith<IllegalStateException> { handler.refresh(baseCred) }
            assertEquals(GOOGLE_AI_ULTRA_SIGN_IN_AGAIN, ex.message)
            mock.close()
        }

        // 5. Gives up after one clock retry (2 calls total)
        run {
            var calls = 0
            val mock = HttpClient(MockEngine {
                calls++
                respond(
                    """{"error":"invalid_dpop_proof"}""",
                    HttpStatusCode.BadRequest,
                    headersOf("date" to listOf(serverDate)),
                )
            })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val ex = assertFailsWith<IllegalStateException> { handler.refresh(baseCred) }
            assertEquals("Google token refresh failed: 400 invalid_dpop_proof", ex.message)
            assertEquals(2, calls)
            mock.close()
        }

        // 6. Rejects missing DPoP key with sign-in-again prompt
        run {
            val mock = HttpClient(MockEngine { respond("", HttpStatusCode.OK) })
            val handler = GoogleAiUltraOAuthHandler(testClient, { mock }, ownsHttpClient = false)
            val ex = assertFailsWith<IllegalStateException> { handler.refresh(baseCred.copy(dpopKey = null)) }
            assertEquals(GOOGLE_AI_ULTRA_SIGN_IN_AGAIN, ex.message)
            mock.close()
        }
    }

    @Test
    fun classifyGoogleInteractionsErrorMatchesAllUpstreamCases() {
        val allowanceMsg =
            "You've reached your monthly Google AI Ultra allowance in third-party apps. Switch to a Gemini API key (https://aistudio.google.com/apikey) or wait for it to reset."
        val allowanceBody = """{"error":{"code":"too_many_requests","message":"$allowanceMsg"}}"""
        val learnMore = "Learn more: https://ai.dev/connect"
        val allowanceHint = "Use a Gemini API key until then. $learnMore"

        fun quotaBody(quotaId: String, quotaValue: String) =
            """{"error":{"message":"Resource exhausted.","details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"$quotaId","quotaValue":"$quotaValue"}]}]}}"""

        // Allowance with >= 5 min Retry-After vs short default 30s Retry-After
        val c1 = classifyGoogleInteractionsError(429, mapOf("retry-after" to "1050000"), allowanceBody, "gemini-4-hydrogen")
        assertEquals("429 $allowanceMsg Resets in 12d 3h. $learnMore", c1.message)
        assertTrue(c1.final)

        val c2 = classifyGoogleInteractionsError(429, mapOf("retry-after" to "30"), allowanceBody, "gemini-4-hydrogen")
        assertEquals("429 $allowanceMsg $learnMore", c2.message)
        assertTrue(c2.final)

        // Unexplained allowance via QuotaFailure, sanitized monthly text, and long Retry-After
        val c3 = classifyGoogleInteractionsError(429, emptyMap(), quotaBody("GenerateTokensPer30DaysPerUser", "1000000"), "gemini-4-hydrogen")
        assertEquals("429 Resource exhausted. Monthly Google AI Ultra allowance reached. $allowanceHint", c3.message)
        assertTrue(c3.final)

        val c4 = classifyGoogleInteractionsError(
            429,
            emptyMap(),
            """{"error":{"message":"Rate limit exceeded (usage per month)"}}""",
            "gemini-4-hydrogen",
        )
        assertTrue("Monthly Google AI Ultra allowance reached" in c4.message)
        assertTrue(c4.final)

        val c5 = classifyGoogleInteractionsError(
            429,
            mapOf("retry-after" to "19104"),
            """{"error":{"message":"Too many requests."}}""",
            "gemini-4-hydrogen",
        )
        assertEquals("429 Too many requests. Monthly Google AI Ultra allowance reached (resets in 5h 19m). $allowanceHint", c5.message)
        assertTrue(c5.final)

        // Zero limit -> not on plan
        val notOnPlan = "gemini-4-hydrogen is not available on the Google AI Ultra plan. Choose another model."
        val z1 = classifyGoogleInteractionsError(429, emptyMap(), quotaBody("GenerateRequestsPerMinutePerUserPerModel", "0"), "gemini-4-hydrogen")
        assertEquals("429 Resource exhausted. $notOnPlan", z1.message)
        assertTrue(z1.final)

        val z2 = classifyGoogleInteractionsError(
            429,
            emptyMap(),
            """{"error":{"message":"Rate limit exceeded for model gemini-4-argon (limit: 0 tokens per day)"}}""",
            "gemini-4-hydrogen",
        )
        assertEquals("429 Rate limit exceeded for model gemini-4-argon (limit: 0 tokens per day) $notOnPlan", z2.message)
        assertTrue(z2.final)

        val z3 = classifyGoogleInteractionsError(
            429,
            emptyMap(),
            """{"error":{"message":"Quota exceeded. Please upgrade your tier."}}""",
            "gemini-4-hydrogen",
        )
        assertEquals("429 Quota exceeded. Please upgrade your tier. $notOnPlan", z3.message)
        assertTrue(z3.final)

        // Per-minute 429 is retryable (`final = false`)
        val pm = classifyGoogleInteractionsError(429, mapOf("retry-after" to "30"), """{"error":{"message":"Too many requests."}}""", "gemini-4-hydrogen")
        assertEquals("429 Too many requests.", pm.message)
        assertFalse(pm.final)

        // 400 unsupported model
        val b400 = classifyGoogleInteractionsError(
            400,
            emptyMap(),
            """{"error":{"message":"Model gemini-4-argon is not supported for per-user quota requests.","code":"invalid_request"}}""",
            "gemini-4-argon",
        )
        assertEquals(
            "400 Model gemini-4-argon is not supported for per-user quota requests. gemini-4-argon is not available on the Google AI Ultra plan. Choose another model.",
            b400.message,
        )

        // 401 JSON array body
        val b401 = classifyGoogleInteractionsError(
            401,
            emptyMap(),
            """[{"error":{"code":401,"message":"Request had invalid authentication credentials.","status":"UNAUTHENTICATED"}}]""",
            "gemini-4-hydrogen",
        )
        assertEquals("401 Request had invalid authentication credentials. Please sign in again.", b401.message)

        // 403 distinctions
        fun errorInfo(reason: String) =
            """[{"error":{"code":403,"message":"Permission denied.","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"$reason"}]}}]"""

        assertEquals(
            "403 Permission denied. Please sign in again.",
            classifyGoogleInteractionsError(403, emptyMap(), errorInfo("ACCESS_TOKEN_SCOPE_INSUFFICIENT"), "gemini-4-hydrogen").message,
        )
        assertEquals(
            "403 Request had insufficient authentication scopes. Please sign in again.",
            classifyGoogleInteractionsError(403, emptyMap(), """{"error":{"message":"Request had insufficient authentication scopes."}}""", "gemini-4-hydrogen").message,
        )
        assertEquals(
            "403 Permission denied. The Google AI Ultra plan is currently unavailable in Pi.",
            classifyGoogleInteractionsError(403, emptyMap(), errorInfo("SERVICE_DISABLED"), "gemini-4-hydrogen").message,
        )
        assertEquals(
            "403 Permission denied. Your Google account does not have an eligible Google AI Ultra plan. Upgrade at https://ai.dev/ultra, or use a Gemini API key.",
            classifyGoogleInteractionsError(403, emptyMap(), """{"error":{"message":"Permission denied."}}""", "gemini-4-hydrogen").message,
        )

        // SSE error frame
        val sseErr = classifyGoogleInteractionsError(
            400,
            emptyMap(),
            "event: error\ndata: {\"error\":{\"message\":\"Function call is missing a thought_signature.\",\"code\":\"invalid_request\"},\"event_type\":\"error\"}\n\n",
            "gemini-4-hydrogen",
        )
        assertEquals("400 Function call is missing a thought_signature.", sseErr.message)
        assertFalse(sseErr.final)
    }

    @Test
    fun googleInteractionsStreamsThoughtTextToolCallAndUsage() = runTest {
        val model = BuiltInModels.googleAiUltra.first { it.id == "gemini-4-hydrogen" }
        val sse = buildString {
            append(sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "thought") })))
            append(
                sseFrame(
                    "step.delta",
                    mapOf(
                        "index" to JsonPrimitive(0),
                        "delta" to buildJsonObject {
                            put("type", "thought_summary")
                            put("content", buildJsonObject { put("type", "text"); put("text", "Need the file.") })
                        },
                    ),
                ),
            )
            append(
                sseFrame(
                    "step.delta",
                    mapOf(
                        "index" to JsonPrimitive(0),
                        "delta" to buildJsonObject { put("type", "thought_signature"); put("signature", "c2ln") },
                    ),
                ),
            )
            append(sseFrame("step.stop", mapOf("index" to JsonPrimitive(0))))
            append(sseFrame("step.start", mapOf("index" to JsonPrimitive(1), "step" to buildJsonObject { put("type", "model_output") })))
            append(
                sseFrame(
                    "step.delta",
                    mapOf("index" to JsonPrimitive(1), "delta" to buildJsonObject { put("type", "text"); put("text", "Reading it.") }),
                ),
            )
            append(sseFrame("step.stop", mapOf("index" to JsonPrimitive(1))))
            append(
                sseFrame(
                    "step.start",
                    mapOf(
                        "index" to JsonPrimitive(2),
                        "step" to buildJsonObject {
                            put("type", "function_call")
                            put("id", "call_1")
                            put("name", "read_file")
                            put("arguments", buildJsonObject {})
                        },
                    ),
                ),
            )
            append(
                sseFrame(
                    "step.delta",
                    mapOf("index" to JsonPrimitive(2), "delta" to buildJsonObject { put("type", "arguments_delta"); put("arguments", "{\"path\":") }),
                ),
            )
            append(
                sseFrame(
                    "step.delta",
                    mapOf("index" to JsonPrimitive(2), "delta" to buildJsonObject { put("type", "arguments_delta"); put("arguments", "\"a.py\"}") }),
                ),
            )
            append(sseFrame("step.stop", mapOf("index" to JsonPrimitive(2))))
            append(
                sseFrame(
                    "interaction.completed",
                    mapOf(
                        "interaction" to buildJsonObject {
                            put("id", "inter_1")
                            put("status", "requires_action")
                            put(
                                "usage",
                                buildJsonObject {
                                    put("total_tokens", 184)
                                    put("total_input_tokens", 114)
                                    put("total_cached_tokens", 10)
                                    put("total_output_tokens", 26)
                                    put("total_thought_tokens", 44)
                                },
                            )
                        },
                    ),
                ),
            )
            append("event: done\ndata: [DONE]\n\n")
        }

        var capturedUrl = ""
        var capturedAuth = ""
        val client = HttpClient(MockEngine { req ->
            capturedUrl = req.url.toString()
            capturedAuth = req.headers[HttpHeaders.Authorization] ?: ""
            respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val msg = registry.complete(
            model,
            Context(messages = listOf(UserMessage("Hi"))),
            SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer ultra-tok")),
        )

        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions:createPerUserQuota", capturedUrl)
        assertEquals("Bearer ultra-tok", capturedAuth)
        assertEquals(StopReason.TOOL_USE, msg.stopReason)
        assertEquals("inter_1", msg.responseId)
        assertEquals(3, msg.content.size)
        val thinking = assertIs<ThinkingContent>(msg.content[0])
        assertEquals("Need the file.", thinking.thinking)
        assertEquals("c2ln", thinking.thinkingSignature)
        val text = assertIs<TextContent>(msg.content[1])
        assertEquals("Reading it.", text.text)
        val toolCall = assertIs<ToolCall>(msg.content[2])
        assertEquals("call_1", toolCall.id)
        assertEquals("read_file", toolCall.name)
        assertEquals("a.py", toolCall.arguments["path"]?.jsonPrimitive?.contentOrNull)
        assertEquals(104L, msg.usage.input)
        assertEquals(10L, msg.usage.cacheRead)
        assertEquals(70L, msg.usage.output)
        assertEquals(44L, msg.usage.reasoning)
        assertEquals(184L, msg.usage.totalTokens)
        client.close()
    }

    @Test
    fun googleInteractionsRequestClampsThinkingOmitsTemperatureAndReplaysThoughtSignatures() = runTest {
        val model = BuiltInModels.googleAiUltra.first { it.id == "gemini-4-hydrogen" }
        var capturedBody: JsonObject? = null
        val client = HttpClient(MockEngine { req ->
            capturedBody = PikAiJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
            respond("{}", HttpStatusCode.InternalServerError)
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)

        // 1. Clamps minimal -> low on gemini-4-hydrogen and omits temperature
        val tool = Tool(
            name = "read_file",
            description = "Read a file",
            parameters = buildJsonObject { put("type", "object") },
        )
        registry.complete(
            model,
            Context(systemPrompt = "Be brief.", tools = listOf(tool), messages = listOf(UserMessage("Hi"))),
            SimpleStreamOptions(
                headers = mapOf("Authorization" to "Bearer token"),
                reasoning = ThinkingLevel.MINIMAL,
                temperature = 0.5,
                maxRetries = 0,
            ),
        )
        val req1 = assertNotNull(capturedBody)
        assertEquals("gemini-4-hydrogen", req1["model"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, req1["store"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, req1["stream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("Be brief.", req1["system_instruction"]?.jsonPrimitive?.contentOrNull)
        val genCfg = req1["generation_config"]!!.jsonObject
        assertEquals("low", genCfg["thinking_level"]?.jsonPrimitive?.contentOrNull)
        assertEquals("auto", genCfg["thinking_summaries"]?.jsonPrimitive?.contentOrNull)
        assertFalse("temperature" in genCfg)

        // 2. Replays same model's signed thought before its function_call
        val sameModelAsst = AssistantMessage(
            content = listOf(
                ThinkingContent("Read the file first.", thinkingSignature = "c2lnbmF0dXJl"),
                ToolCall("call_1", "read_file", buildJsonObject { put("path", "a.py") }),
            ),
            api = KnownApi.GOOGLE_INTERACTIONS,
            provider = KnownProvider.GOOGLE_AI_ULTRA,
            model = model.id,
            usage = Usage.empty(),
            stopReason = StopReason.TOOL_USE,
        )
        registry.complete(
            model,
            Context(
                messages = listOf(
                    UserMessage("Read a.py"),
                    sameModelAsst,
                    ToolResultMessage("call_1", "read_file", listOf(TextContent("x = 1"))),
                ),
            ),
            SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer token"), maxRetries = 0),
        )
        val sameSteps = assertNotNull(capturedBody)["input"]!!.jsonArray
        assertEquals("thought", sameSteps[1].jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("c2lnbmF0dXJl", sameSteps[1].jsonObject["signature"]?.jsonPrimitive?.contentOrNull)
        assertEquals("function_call", sameSteps[2].jsonObject["type"]?.jsonPrimitive?.contentOrNull)

        // 3. Inserts skip_thought_signature_validator when replaying function_call from another model
        val foreignAsst = AssistantMessage(
            content = listOf(
                ThinkingContent("Read the file first.", thinkingSignature = "c2lnbmF0dXJl"),
                ToolCall("call_1", "read_file", buildJsonObject { put("path", "a.py") }),
            ),
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            model = "claude-opus-4-6",
            usage = Usage.empty(),
            stopReason = StopReason.TOOL_USE,
        )
        registry.complete(
            model,
            Context(
                messages = listOf(
                    UserMessage("Read a.py"),
                    foreignAsst,
                    ToolResultMessage("call_1", "read_file", listOf(TextContent("x = 1"))),
                ),
            ),
            SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer token"), maxRetries = 0),
        )
        val foreignSteps = assertNotNull(capturedBody)["input"]!!.jsonArray
        assertEquals("thought", foreignSteps[1].jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("skip_thought_signature_validator", foreignSteps[1].jsonObject["signature"]?.jsonPrimitive?.contentOrNull)
        assertEquals("function_call", foreignSteps[2].jsonObject["type"]?.jsonPrimitive?.contentOrNull)

        client.close()
    }

    @Test
    fun googleInteractionsRetriesPerMinute429NeverRetriesAllowanceAndEnforcesHeaderOnlyTimeout() = runTest {
        val model = BuiltInModels.googleAiUltra.first { it.id == "gemini-4-hydrogen" }
        val ctx = Context(messages = listOf(UserMessage("hi")))
        val authHeaders = mapOf("Authorization" to "Bearer token")

        // 1. Does not retry monthly allowance 429 at request or agent level
        run {
            var calls = 0
            val allowanceMsg = "You've reached your monthly Google AI Ultra allowance in third-party apps."
            val client = HttpClient(MockEngine {
                calls++
                respond("""{"error":{"code":"too_many_requests","message":"$allowanceMsg"}}""", HttpStatusCode.TooManyRequests)
            })
            val reg = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
            val res = reg.complete(model, ctx, SimpleStreamOptions(headers = authHeaders, maxRetries = 2))
            assertEquals(1, calls)
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue(allowanceMsg in res.errorMessage.orEmpty())
            assertFalse(isRetryableAssistantError(res))
            client.close()
        }

        // 2. Retries per-minute 429 and streams answer
        run {
            var calls = 0
            val sse = sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "model_output") })) +
                sseFrame("step.delta", mapOf("index" to JsonPrimitive(0), "delta" to buildJsonObject { put("type", "text"); put("text", "hello") })) +
                sseFrame("step.stop", mapOf("index" to JsonPrimitive(0))) +
                sseFrame("interaction.completed", mapOf("interaction" to buildJsonObject { put("id", "i1"); put("status", "completed") }))
            val client = HttpClient(MockEngine {
                calls++
                if (calls == 1) {
                    respond(
                        """{"error":{"message":"Too many requests."}}""",
                        HttpStatusCode.TooManyRequests,
                        headersOf("Retry-After" to listOf("0")),
                    )
                } else {
                    respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            })
            val reg = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
            val res = reg.complete(model, ctx, SimpleStreamOptions(headers = authHeaders, maxRetries = 2))
            assertEquals(2, calls)
            assertEquals(StopReason.STOP, res.stopReason, "unexpected error: ${res.errorMessage}")
            assertEquals("hello", res.textContent())
            client.close()
        }

        // 3. Fails stream closing before interaction.completed
        run {
            val partialSse = sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "model_output") })) +
                sseFrame("step.delta", mapOf("index" to JsonPrimitive(0), "delta" to buildJsonObject { put("type", "text"); put("text", "Partial") }))
            val client = HttpClient(MockEngine {
                respond(partialSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            })
            val reg = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
            val res = reg.complete(model, ctx, SimpleStreamOptions(headers = authHeaders, maxRetries = 0))
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue("Google stream ended before interaction.completed" in res.errorMessage.orEmpty())
            client.close()
        }

        // 4. Header timeout covers only waiting for headers, not slow body chunks
        run {
            val client = HttpClient(MockEngine {
                val ch = ByteChannel(autoFlush = true)
                launch(Dispatchers.Default) {
                    ch.writeFully(
                        sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "model_output") }))
                            .encodeToByteArray(),
                    )
                    delay(180)
                    ch.writeFully(
                        (sseFrame("step.delta", mapOf("index" to JsonPrimitive(0), "delta" to buildJsonObject { put("type", "text"); put("text", "Hello") })) +
                            sseFrame("step.stop", mapOf("index" to JsonPrimitive(0))) +
                            sseFrame("interaction.completed", mapOf("interaction" to buildJsonObject { put("status", "completed") })))
                            .encodeToByteArray(),
                    )
                    ch.close()
                }
                respond(ch, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            })
            val reg = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
            val res = reg.complete(model, ctx, SimpleStreamOptions(headers = authHeaders, timeoutMs = 80, maxRetries = 0))
            assertEquals(StopReason.STOP, res.stopReason, "unexpected error: ${res.errorMessage}")
            assertEquals("Hello", res.textContent())
            client.close()
        }

        // 5. Fails when headers never arrive before timeoutMs
        run {
            val client = HttpClient(MockEngine {
                withContext(Dispatchers.Default) { delay(500) }
                respond("", HttpStatusCode.OK)
            })
            val reg = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
            val res = reg.complete(model, ctx, SimpleStreamOptions(headers = authHeaders, timeoutMs = 50, maxRetries = 0))
            assertEquals(StopReason.ERROR, res.stopReason)
            assertTrue("Google response headers timed out after 50ms" in res.errorMessage.orEmpty())
            client.close()
        }
    }

    @Test
    fun googleAiUltraCatalogAndThinkingLevelsMatchUpstream() {
        val ultra = BuiltInModels.googleAiUltra
        assertEquals(
            listOf("gemini-helium", "gemini-4-hydrogen", "gemini-4-neon", "gemini-4-carbon", "gemini-3.5-flash-lite"),
            ultra.map { it.id },
        )
        val helium = ultra[0]
        val hydrogen = ultra[1]
        val carbon = ultra[3]
        val flashLite = ultra[4]

        assertEquals(
            listOf(ThinkingLevel.MINIMAL, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH),
            availableThinkingLevels(helium),
        )
        assertEquals(ThinkingLevel.MINIMAL, clampThinkingLevel(helium, ThinkingLevel.OFF))

        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH),
            availableThinkingLevels(hydrogen),
        )
        assertEquals(ThinkingLevel.LOW, clampThinkingLevel(hydrogen, ThinkingLevel.MINIMAL))
        assertEquals(ThinkingLevel.XHIGH, clampThinkingLevel(hydrogen, ThinkingLevel.MAX))

        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            availableThinkingLevels(carbon),
        )
        assertEquals(ThinkingLevel.HIGH, clampThinkingLevel(carbon, ThinkingLevel.XHIGH))

        assertEquals(
            listOf(ThinkingLevel.MINIMAL, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            availableThinkingLevels(flashLite),
        )
    }
}
