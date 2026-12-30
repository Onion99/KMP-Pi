package dev.pik.ai

import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.EcPrivateJwk
import dev.pik.ai.auth.GOOGLE_AI_ULTRA_QUOTA_SCOPE
import dev.pik.ai.auth.GoogleAiUltraClient
import dev.pik.ai.auth.GoogleAiUltraOAuthHandler
import dev.pik.ai.auth.LoginOptions
import dev.pik.ai.auth.ModelAuth
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.base64UrlNoPadding
import dev.pik.ai.auth.generateEcP256Jwk
import dev.pik.ai.auth.parseOAuthQueryParams
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.Context
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Cycle9AiHardeningTest {

    private fun sseFrame(eventType: String, extra: Map<String, JsonElement>): String {
        val obj = JsonObject(mapOf("event_type" to JsonPrimitive(eventType)) + extra)
        return "event: $eventType\ndata: ${PikAiJson.encodeToString(obj)}\n\n"
    }

    @Test
    fun googleInteractionsFlushesUnstoppedAccumulatorsAndIgnoresKeepalivesWithoutHanging() = runTest {
        val model = BuiltInModels.googleAiUltra.first { it.id == "gemini-4-hydrogen" }
        // Stream > 600 chars of thinking & text in small deltas (past StreamingTextAccumulator's 256-char
        // throttle threshold) + streamed tool args WITHOUT ANY `step.stop` events, interleaved with
        // keepalive/ping frames, and hold the SSE ByteChannel open after `interaction.completed`.
        val thinkingChunks = (0 until 40).map { "T$it-thought." }
        val textChunks = (0 until 45).map { "A$it-answer." }
        val expectedThinking = thinkingChunks.joinToString("")
        val expectedText = textChunks.joinToString("")
        assertTrue(expectedThinking.length > 400 && expectedText.length > 400)

        val sseBody = buildString {
            append(": keepalive comment\n\n")
            append("event: ping\ndata: keepalive\n\n")
            append("data: \"non-object-keepalive\"\n\n")
            append(sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "thought") })))
            for (c in thinkingChunks) {
                append(
                    sseFrame(
                        "step.delta",
                        mapOf(
                            "index" to JsonPrimitive(0),
                            "delta" to buildJsonObject {
                                put("type", "thought_summary")
                                put("content", buildJsonObject { put("type", "text"); put("text", c) })
                            },
                        ),
                    ),
                )
            }
            // Deliberately NO step.stop for index 0
            append(sseFrame("step.start", mapOf("index" to JsonPrimitive(1), "step" to buildJsonObject { put("type", "model_output") })))
            for (c in textChunks) {
                append(
                    sseFrame(
                        "step.delta",
                        mapOf("index" to JsonPrimitive(1), "delta" to buildJsonObject { put("type", "text"); put("text", c) }),
                    ),
                )
            }
            // Deliberately NO step.stop for index 1
            append(
                sseFrame(
                    "step.start",
                    mapOf(
                        "index" to JsonPrimitive(2),
                        "step" to buildJsonObject {
                            put("type", "function_call")
                            put("id", "call_unstopped")
                            put("name", "lookup")
                            put("arguments", buildJsonObject {})
                        },
                    ),
                ),
            )
            append(
                sseFrame(
                    "step.delta",
                    mapOf("index" to JsonPrimitive(2), "delta" to buildJsonObject { put("type", "arguments_delta"); put("arguments", "{\"k\":\"v1\"}") }),
                ),
            )
            // Deliberately NO step.stop for index 2 before interaction.completed
            append(
                sseFrame(
                    "interaction.completed",
                    mapOf("interaction" to buildJsonObject { put("id", "inter_unstopped"); put("status", "incomplete") }),
                ),
            )
        }

        val ch = ByteChannel(autoFlush = true)
        val client = HttpClient(MockEngine {
            launch(Dispatchers.Default) {
                ch.writeFully(sseBody.encodeToByteArray())
                // Deliberately keep channel open to verify post-completion keepalive guard does not hang
            }
            respond(ch, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })

        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val events = mutableListOf<AssistantMessageEvent>()
        val stream = registry.stream(
            model,
            Context(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer ultra-tok"), maxRetries = 0),
        )
        val finalMsg = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                stream.collect { events += it }
                stream.result()
            }
        }

        assertEquals(StopReason.LENGTH, finalMsg.stopReason)
        assertEquals(3, finalMsg.content.size)
        assertEquals(expectedThinking, assertIs<ThinkingContent>(finalMsg.content[0]).thinking)
        assertEquals(expectedText, assertIs<TextContent>(finalMsg.content[1]).text)
        val tc = assertIs<ToolCall>(finalMsg.content[2])
        assertEquals("call_unstopped", tc.id)
        assertEquals("v1", tc.arguments["k"]?.jsonPrimitive?.contentOrNull)

        assertTrue(events.any { it is AssistantMessageEvent.ThinkingEnd && it.content == expectedThinking })
        assertTrue(events.any { it is AssistantMessageEvent.TextEnd && it.content == expectedText })
        assertTrue(events.any { it is AssistantMessageEvent.ToolCallEnd && it.toolCall.id == "call_unstopped" })
        client.close()
    }

    @Test
    fun googleAiUltraOAuthDefaultFallbackPortRedactsErrorsAndCredentialToStrings() = runTest {
        val secretClient = GoogleAiUltraClient(clientId = "desktop-id", clientSecret = "super-secret-xyz999")

        // 1. Default fallbackRedirectUri must NOT use invalid port :0
        var capturedAuthUrl = ""
        val badMock = HttpClient(MockEngine {
            respond(
                content = "\u001B[31m<html>client_secret=super-secret-xyz999 access_token=ya29.LEAKED Bearer secret_tok_987654321</html>",
                status = HttpStatusCode.BadGateway,
            )
        })
        val handler = GoogleAiUltraOAuthHandler(
            client = secretClient,
            httpClientFactory = { badMock },
            ownsHttpClient = false,
            enableLocalCallbackServer = false,
        )
        val err = assertFailsWith<IllegalStateException> {
            handler.login(
                interaction = object : AuthInteraction {
                    override fun notify(event: AuthEvent) {
                        if (event is AuthEvent.AuthUrl) capturedAuthUrl = event.url
                    }

                    override suspend fun prompt(prompt: AuthPrompt): String {
                        val params = parseOAuthQueryParams(capturedAuthUrl.substringAfter('?'))
                        val redirectUri = params["redirect_uri"]!!
                        assertFalse(":0/" in redirectUri, "Default fallback redirectUri must not use port 0: $redirectUri")
                        return "$redirectUri?code=4%2F0Atest&state=${params["state"]}"
                    }
                },
                options = LoginOptions(getDeviceId = { "11111111-2222-3333-4444-555555555555" }),
            )
        }
        val msg = err.message.orEmpty()
        assertFalse("502 HTTP 502" in msg, "Must not duplicate HTTP status: $msg")
        assertFalse("\u001B" in msg, "ANSI escape sequences must be stripped from error: $msg")
        assertFalse("super-secret-xyz999" in msg, "clientSecret must be redacted: $msg")
        assertFalse("ya29.LEAKED" in msg, "access_token must be redacted: $msg")
        assertFalse("secret_tok_987654321" in msg, "Bearer token must be redacted: $msg")

        // 2. JSON error response also redacts clientSecret and strips ANSI
        val dpopKey = generateEcP256Jwk()
        val jsonErrMock = HttpClient(MockEngine {
            respond(
                content = """{"error":"server_error","error_description":"\u001B[31mfailed for super-secret-xyz999 refresh_token=1//LEAK_REF"}""",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val refreshHandler = GoogleAiUltraOAuthHandler(secretClient, { jsonErrMock }, ownsHttpClient = false)
        val refErr = assertFailsWith<IllegalStateException> {
            refreshHandler.refresh(OAuthCredential("acc", "1//LEAK_REF", 0L, dpopKey = dpopKey))
        }
        val refMsg = refErr.message.orEmpty()
        assertFalse("super-secret-xyz999" in refMsg)
        assertFalse("1//LEAK_REF" in refMsg)
        assertFalse("\u001B" in refMsg)

        // 3. Data-class toString() redacts secrets across auth models
        val cred = OAuthCredential(
            access = "ya29.secret-access",
            refresh = "1//secret-refresh",
            expires = currentTimeMillis() + 3600_000L,
            dpopKey = EcPrivateJwk("EC", "P-256", "pubX", "pubY", "PRIVATE_D_SECRET"),
            dpopNonce = "nonce-val",
        )
        val apiCred = ApiKeyCredential(key = "sk-secret-api-key")
        val modelAuth = ModelAuth(apiKey = "sk-model-secret", headers = mapOf("Authorization" to "Bearer header-secret"))
        val allStrings = listOf(
            secretClient.toString(),
            cred.toString(),
            cred.dpopKey.toString(),
            apiCred.toString(),
            modelAuth.toString(),
        ).joinToString("\n")
        assertFalse("super-secret-xyz999" in allStrings)
        assertFalse("ya29.secret-access" in allStrings)
        assertFalse("1//secret-refresh" in allStrings)
        assertFalse("PRIVATE_D_SECRET" in allStrings)
        assertFalse("sk-secret-api-key" in allStrings)
        assertFalse("sk-model-secret" in allStrings)
        assertFalse("header-secret" in allStrings)

        // Verify valid login still works with default non-zero fallbackRedirectUri
        var capturedNonce = ""
        val okMock = HttpClient(MockEngine {
            val hdr = base64UrlNoPadding("""{"alg":"RS256","typ":"JWT"}""".encodeToByteArray())
            val pay = base64UrlNoPadding(
                PikAiJson.encodeToString(
                    buildJsonObject {
                        put("iss", "https://accounts.google.com")
                        put("aud", secretClient.clientId)
                        put("nonce", capturedNonce)
                        put("exp", (currentTimeMillis() / 1000L) + 3600L)
                    },
                ).encodeToByteArray(),
            )
            respond(
                content = PikAiJson.encodeToString(
                    buildJsonObject {
                        put("access_token", "ya29.ok")
                        put("refresh_token", "1//ok")
                        put("expires_in", 3600)
                        put("scope", "openid $GOOGLE_AI_ULTRA_QUOTA_SCOPE")
                        put("id_token", "$hdr.$pay.sig")
                    },
                ),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val okHandler = GoogleAiUltraOAuthHandler(secretClient, { okMock }, ownsHttpClient = false, enableLocalCallbackServer = false)
        var okUrl = ""
        val okCred = okHandler.login(
            interaction = object : AuthInteraction {
                override fun notify(event: AuthEvent) {
                    if (event is AuthEvent.AuthUrl) okUrl = event.url
                }

                override suspend fun prompt(prompt: AuthPrompt): String {
                    val p = parseOAuthQueryParams(okUrl.substringAfter('?'))
                    capturedNonce = p["nonce"]!!
                    return "${p["redirect_uri"]}?code=4%2F0Aok&state=${p["state"]}"
                }
            },
            options = LoginOptions(getDeviceId = { "11111111-2222-3333-4444-555555555555" }),
        )
        assertEquals("ya29.ok", okCred.access)

        // 4. Boundary-straddling non-JSON clientSecret (>256 chars), JSON-quoted keys, and AuthResult.toString() redaction
        val boundaryPadding = "x".repeat(248)
        val boundaryMock = HttpClient(MockEngine {
            respond(
                content = "$boundaryPadding super-secret-xyz999 \"access_token\": \"ya29.QUOTED_JSON_SECRET\"",
                status = HttpStatusCode.BadGateway,
            )
        })
        val boundaryHandler = GoogleAiUltraOAuthHandler(secretClient, { boundaryMock }, ownsHttpClient = false)
        val bErr = assertFailsWith<IllegalStateException> {
            boundaryHandler.refresh(OAuthCredential("acc", "1//RAW_REFRESH_SECRET_777", 0L, dpopKey = dpopKey))
        }
        val bMsg = bErr.message.orEmpty()
        assertFalse("super-secret" in bMsg, "Boundary-straddling clientSecret prefix must not leak: $bMsg")
        assertFalse("QUOTED_JSON_SECRET" in bMsg, "JSON-quoted access_token must be redacted: $bMsg")

        val jsonQuotedErrMock = HttpClient(MockEngine {
            respond(
                content = """{"error":"invalid_grant_other","error_description":"bad \"client_secret\": \"INLINE_JSON_SEC\" and 1//RAW_REFRESH_SECRET_777"}""",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val jqHandler = GoogleAiUltraOAuthHandler(secretClient, { jsonQuotedErrMock }, ownsHttpClient = false)
        val jqErr = assertFailsWith<IllegalStateException> {
            jqHandler.refresh(OAuthCredential("acc", "1//RAW_REFRESH_SECRET_777", 0L, dpopKey = dpopKey))
        }
        val jqMsg = jqErr.message.orEmpty()
        assertFalse("INLINE_JSON_SEC" in jqMsg, "Escaped JSON-quoted client_secret must be redacted: $jqMsg")
        assertFalse("RAW_REFRESH_SECRET_777" in jqMsg, "Raw echoed refresh token must be redacted: $jqMsg")

        val authResult = dev.pik.ai.auth.AuthResult(
            auth = modelAuth,
            env = mapOf("SECRET_ENV_KEY" to "env-secret-value-123"),
            source = "env",
        )
        assertFalse("env-secret-value-123" in authResult.toString(), "AuthResult.toString() must redact env values")
        assertTrue("SECRET_ENV_KEY" in authResult.toString())

        badMock.close()
        jsonErrMock.close()
        okMock.close()
        boundaryMock.close()
        jsonQuotedErrMock.close()
    }

    @Test
    fun googleInteractionsPostCompletionResetDuringEofDrainDoesNotFailOrRetry() = runTest {
        val model = BuiltInModels.googleAiUltra.first { it.id == "gemini-4-hydrogen" }
        var requestAttempts = 0
        val sseBody = buildString {
            append(sseFrame("step.start", mapOf("index" to JsonPrimitive(0), "step" to buildJsonObject { put("type", "model_output") })))
            append(sseFrame("step.delta", mapOf("index" to JsonPrimitive(0), "delta" to buildJsonObject { put("type", "text"); put("text", "done-before-reset") })))
            append(sseFrame("interaction.completed", mapOf("interaction" to buildJsonObject { put("id", "inter_rst"); put("status", "completed") })))
        }
        val gotDelta = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine {
            requestAttempts++
            val ch = ByteChannel(autoFlush = true)
            launch(Dispatchers.Default) {
                ch.writeFully(sseBody.encodeToByteArray())
                // Wait until the stream has consumed the frame and entered post-completion EOF drain, then reset
                gotDelta.await()
                delay(10)
                ch.cancel(IllegalStateException("Connection reset by peer"))
            }
            respond(ch, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val stream = registry.stream(
            model,
            Context(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(headers = mapOf("Authorization" to "Bearer ultra-tok"), maxRetries = 2),
        )
        val finalMsg = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                stream.collect { ev ->
                    if (ev is AssistantMessageEvent.TextDelta) gotDelta.complete(Unit)
                }
                stream.result()
            }
        }
        assertEquals(1, requestAttempts, "Completed interaction must NOT retry on post-completion EOF drain error")
        assertEquals(StopReason.STOP, finalMsg.stopReason)
        assertEquals("done-before-reset", assertIs<TextContent>(finalMsg.content.single()).text)
        client.close()
    }
}
