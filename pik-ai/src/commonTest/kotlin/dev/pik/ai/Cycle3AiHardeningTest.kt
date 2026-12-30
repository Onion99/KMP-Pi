package dev.pik.ai

import dev.pik.ai.api.AnthropicMessagesApi
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.calculateCost
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.ProviderHttpException
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.SseEventTooLargeException
import dev.pik.ai.util.isRetryableStatus
import dev.pik.ai.util.parseRetryAfterHeaders
import dev.pik.ai.util.parseRetryAfterMs
import dev.pik.ai.util.parseShouldRetryHeader
import dev.pik.ai.util.withProviderRetry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Cycle3AiHardeningTest {

    @Test
    fun anthropic1hCacheWriteAndReasoningTokensParsedAndBilledAt2xInputRate() = runTest {
        val sse = listOf(
            """event: message_start""",
            """data: {"type":"message_start","message":{"id":"msg_1h","type":"message","role":"assistant","model":"claude-sonnet-4-5","content":[],"usage":{"input_tokens":1000,"output_tokens":5,"cache_read_input_tokens":400,"cache_creation_input_tokens":500,"cache_creation":{"ephemeral_5m_input_tokens":200,"ephemeral_1h_input_tokens":300}}}}""",
            "",
            """event: content_block_start""",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            "",
            """event: content_block_delta""",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}""",
            "",
            """event: content_block_stop""",
            """data: {"type":"content_block_stop","index":0}""",
            "",
            """event: message_delta""",
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":250,"output_tokens_details":{"thinking_tokens":120},"cache_creation":{"ephemeral_1h_input_tokens":300}}}""",
            "",
            """event: message_stop""",
            """data: {"type":"message_stop"}""",
            "",
        ).joinToString("\n")

        val client = HttpClient(
            MockEngine {
                respond(
                    content = sse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )
            },
        )
        try {
            val api = AnthropicMessagesApi(httpClient = client, scope = this)
            val model = Model(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = KnownProvider.ANTHROPIC,
                baseUrl = "https://api.anthropic.com",
                cost = ModelCost(input = 3.0, output = 15.0, cacheRead = 0.3, cacheWrite = 3.75),
            )
            val result = api.stream(
                model = model,
                context = TranscriptContext(messages = listOf(UserMessage("hi"))),
                options = SimpleStreamOptions(apiKey = "sk-ant-test"),
            ).result()

            assertEquals("hello", result.textContent())
            assertEquals(1000L, result.usage.input)
            assertEquals(250L, result.usage.output)
            assertEquals(120L, result.usage.reasoning)
            assertEquals(400L, result.usage.cacheRead)
            assertEquals(500L, result.usage.cacheWrite)
            assertEquals(300L, result.usage.cacheWrite1h)

            // Expected cost:
            // input: 1000 * 3.0 / 1e6 = 0.003
            // output: 250 * 15.0 / 1e6 = 0.00375
            // cacheRead: 400 * 0.3 / 1e6 = 0.00012
            // cacheWrite 5m: (500 - 300) * 3.75 / 1e6 = 0.00075
            // cacheWrite 1h: 300 * (3.0 * 2.0) / 1e6 = 0.00180
            // total cacheWrite cost = 0.00255
            assertTrue(abs(result.usage.cost.cacheWrite - 0.00255) < 1e-9, "got ${result.usage.cost.cacheWrite}")
            assertTrue(abs(result.usage.cost.total - 0.00942) < 1e-9, "got ${result.usage.cost.total}")

            // Direct calculateCost sanity when cacheWrite1h > cacheWrite (clamped cleanly)
            val direct = calculateCost(model, Usage(input = 0, output = 0, cacheWrite = 100, cacheWrite1h = 150))
            assertTrue(abs(direct.cacheWrite - (100 * 6.0 / 1_000_000.0)) < 1e-9)
        } finally {
            client.close()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun retryAfterParsersAndRetryPolicyEdgeCases() = runTest {
        // Non-retryable 501/505/511
        assertFalse(isRetryableStatus(501))
        assertFalse(isRetryableStatus(505))
        assertFalse(isRetryableStatus(511))
        assertTrue(isRetryableStatus(408))
        assertTrue(isRetryableStatus(409))
        assertTrue(isRetryableStatus(429))
        assertTrue(isRetryableStatus(500))
        assertTrue(isRetryableStatus(503))

        // Delta seconds & RFC 9110 HTTP-date (IMF-fixdate & asctime)
        assertEquals(2500L, parseRetryAfterMs("2.5"))
        assertNull(parseRetryAfterMs("-5"))
        assertNull(parseRetryAfterMs("not-a-date"))

        // 2026-10-21T07:28:00Z = 1792567680000 ms
        val targetMs = 1_792_567_680_000L
        assertEquals(10_000L, parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT", nowMs = targetMs - 10_000L))
        assertEquals(5_000L, parseRetryAfterMs("Wed Oct 21 07:28:00 2026", nowMs = targetMs - 5_000L))
        assertEquals(0L, parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT", nowMs = targetMs + 60_000L))

        // retry-after-ms takes precedence over retry-after
        assertEquals(
            350L,
            parseRetryAfterHeaders(mapOf("Retry-After" to "60", "Retry-After-Ms" to "350")),
        )
        assertEquals(false, parseShouldRetryHeader(mapOf("X-Should-Retry" to "false")))
        assertEquals(true, parseShouldRetryHeader(mapOf("x-should-retry" to "TRUE")))
        assertNull(parseShouldRetryHeader(mapOf("x-should-retry" to "maybe")))

        // Exponential backoff caps at maxRetryDelayMs instead of throwing!
        var attempts = 0
        val t0 = currentTime
        val res = withProviderRetry(
            maxRetries = 5,
            baseDelayMs = 1000L,
            maxRetryDelayMs = 2500L,
            jitterRatio = 0.0,
        ) {
            attempts++
            if (attempts <= 4) throw ProviderHttpException(503, "busy")
            "ok"
        }
        assertEquals("ok", res)
        assertEquals(5, attempts)
        // Backoffs: 1000 + 2000 + 2500 + 2500 = 8000ms
        assertEquals(8000L, currentTime - t0)

        // Server-requested Retry-After exceeding maxRetryDelayMs DOES fail fast
        var failFastAttempts = 0
        assertFailsWith<ProviderHttpException> {
            withProviderRetry(maxRetries = 3, maxRetryDelayMs = 5_000L) {
                failFastAttempts++
                throw ProviderHttpException(429, "rate limit", retryAfterMs = 120_000L)
            }
        }
        assertEquals(1, failFastAttempts)

        // x-should-retry=false suppresses retry on 503; x-should-retry=true retries 400
        var suppressed = 0
        assertFailsWith<ProviderHttpException> {
            withProviderRetry(maxRetries = 3, baseDelayMs = 10L) {
                suppressed++
                throw ProviderHttpException(503, "fatal", shouldRetryOverride = false)
            }
        }
        assertEquals(1, suppressed)

        var forced = 0
        val forcedRes = withProviderRetry(maxRetries = 2, baseDelayMs = 10L, jitterRatio = 0.0) {
            forced++
            if (forced == 1) throw ProviderHttpException(400, "retry me", shouldRetryOverride = true)
            "recovered"
        }
        assertEquals("recovered", forcedRes)
        assertEquals(2, forced)

        // Deterministic jitter bounds (randomProvider=1.0 -> 75% of base)
        val tJitter = currentTime
        var jAttempts = 0
        withProviderRetry(
            maxRetries = 1,
            baseDelayMs = 1000L,
            jitterRatio = 0.25,
            randomProvider = { 1.0 },
        ) {
            jAttempts++
            if (jAttempts == 1) throw ProviderHttpException(500, "err")
        }
        assertEquals(750L, currentTime - tJitter)

        // High attempt count never overflows signed Long shift
        var hiAttempts = 0
        val hiRes = withProviderRetry(
            maxRetries = 35,
            baseDelayMs = 1000L,
            maxRetryDelayMs = 500L,
            jitterRatio = 0.0,
        ) {
            hiAttempts++
            if (hiAttempts <= 34) throw ProviderHttpException(503, "still busy")
            "done"
        }
        assertEquals("done", hiRes)

        // Cancellation propagates immediately without retrying
        val cancelledJob = async {
            withProviderRetry(maxRetries = 3, baseDelayMs = 10L) {
                throw CancellationException("stop")
            }
        }
        assertFailsWith<CancellationException> { cancelledJob.await() }
    }

    @Test
    fun sseDecoderHandlesSplitBomMultibyteUtf8MixedPushAndOverflowSafeLimits() {
        // 1. 1-byte chunked UTF-8 BOM + multi-byte CJK + CRLF/CR/LF + retry/id
        val payload = "\uFEFFevent: delta\r\nid: evt-1\rretry: 1500\ndata: 你好\ndata: 世界\r\n\r\n"
        val bytes = payload.encodeToByteArray()
        val dec = SseDecoder(captureRaw = true, maxEventBytes = 1024)
        val out = mutableListOf<dev.pik.ai.util.ServerSentEvent>()
        for (b in bytes) {
            out += dec.push(byteArrayOf(b), 1)
        }
        out += dec.end()
        assertEquals(1, out.size)
        assertEquals("delta", out[0].event)
        assertEquals("evt-1", out[0].id)
        assertEquals(1500L, out[0].retryMs)
        assertEquals("你好\n世界", out[0].data)

        // 2. NUL in id is ignored; non-numeric retry is ignored
        val dec2 = SseDecoder()
        val evs2 = dec2.pushText("id: bad\u0000id\nretry: -5\nretry: 12x\ndata: ok\n\n")
        assertEquals(1, evs2.size)
        assertNull(evs2[0].id)
        assertNull(evs2[0].retryMs)
        assertEquals("ok", evs2[0].data)

        // 3. Interleaved push() and pushText() mid-line
        val dec3 = SseDecoder()
        assertTrue(dec3.push("dat".encodeToByteArray()).isEmpty())
        val evs3 = dec3.pushText("a: interleaved\n\n")
        assertEquals(1, evs3.size)
        assertEquals("interleaved", evs3[0].data)

        // 4. maxEventBytes near Int.MAX_VALUE must NOT overflow 32-bit int
        val decNearMax = SseDecoder(maxEventBytes = Int.MAX_VALUE - 4)
        val evNear = decNearMax.push("data: safe\n\n".encodeToByteArray())
        assertEquals(1, evNear.size)
        assertEquals("safe", evNear[0].data)

        // 5. Comment flood & oversized incomplete line rejected under maxEventBytes
        val decBounded = SseDecoder(maxEventBytes = 64)
        assertFailsWith<SseEventTooLargeException> {
            repeat(500) {
                decBounded.push(": ${"x".repeat(32)}\n".encodeToByteArray())
            }
        }
        val decIncomplete = SseDecoder(maxEventBytes = 32)
        assertFailsWith<SseEventTooLargeException> {
            repeat(200) { decIncomplete.pushText("a") }
        }

        // 6. Chunk-boundary invariance: valid event with 90B data + 80B id under maxEventBytes=100
        //    must succeed identically in 1 chunk and split across arbitrary byte/text chunk boundaries.
        val validWithMeta = "data: ${"d".repeat(90)}\nid: ${"i".repeat(80)}\n\n"
        val singleChunk = SseDecoder(maxEventBytes = 100).push(validWithMeta.encodeToByteArray())
        assertEquals(1, singleChunk.size)
        val byteByByteDec = SseDecoder(maxEventBytes = 100)
        val splitBytesOut = mutableListOf<dev.pik.ai.util.ServerSentEvent>()
        for (b in validWithMeta.encodeToByteArray()) {
            splitBytesOut += byteByByteDec.push(byteArrayOf(b), 1)
        }
        splitBytesOut += byteByByteDec.end()
        assertEquals(singleChunk, splitBytesOut)

        val splitTextDec = SseDecoder(maxEventBytes = 100)
        val splitTextOut = mutableListOf<dev.pik.ai.util.ServerSentEvent>()
        for (ch in validWithMeta) {
            splitTextOut += splitTextDec.pushText(ch.toString())
        }
        splitTextOut += splitTextDec.end()
        assertEquals(singleChunk, splitTextOut)

        // 7. Oversized text completion of a partial line rejects cleanly
        val decBigText = SseDecoder(maxEventBytes = 32)
        decBigText.pushText("data: ")
        assertFailsWith<SseEventTooLargeException> {
            decBigText.pushText("${"x".repeat(500)}\n\n")
        }
    }

    @Test
    fun providerTimeoutMsReportsErrorStopReasonInsteadOfAborted() = runTest {
        val never = CompletableDeferred<Unit>()
        val stalledClient = HttpClient(
            MockEngine {
                never.await()
                respond("", HttpStatusCode.OK)
            },
        )
        try {
            val api = AnthropicMessagesApi(httpClient = stalledClient, scope = this)
            val model = Model(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = KnownProvider.ANTHROPIC,
                baseUrl = "https://api.anthropic.com",
            )
            val result = api.stream(
                model = model,
                context = TranscriptContext(messages = listOf(UserMessage("hi"))),
                options = SimpleStreamOptions(apiKey = "sk-ant-test", timeoutMs = 50L, maxRetries = 0),
            ).result()
            assertEquals(StopReason.ERROR, result.stopReason, "Timeout must report ERROR, not ABORTED")
            assertTrue(result.errorMessage.orEmpty().contains("timed out", ignoreCase = true))
        } finally {
            never.cancel()
            stalledClient.close()
        }
    }

    @Test
    fun eventStreamLatestPartialMergesThrottledTextAndThinkingDeltas() = runTest {
        val stream = AssistantMessageEventStream()
        // Simulate throttled streaming: Delta events reuse the stale snapshot while carrying incremental deltas
        val stale = AssistantMessage(
            content = listOf(ThinkingContent(""), TextContent("")),
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            model = "gpt-5",
            stopReason = StopReason.STOP,
        )
        stream.push(AssistantMessageEvent.Start(stale))
        stream.push(AssistantMessageEvent.ThinkingDelta(contentIndex = 0, delta = "step 1 ", partial = stale))
        stream.push(AssistantMessageEvent.ThinkingDelta(contentIndex = 0, delta = "step 2", partial = stale))
        stream.push(AssistantMessageEvent.TextDelta(contentIndex = 1, delta = "hello ", partial = stale))
        stream.push(AssistantMessageEvent.TextDelta(contentIndex = 1, delta = "world", partial = stale))

        val latest = stream.latestPartial()
        assertNotNull(latest)
        assertEquals("step 1 step 2", (latest.content[0] as ThinkingContent).thinking)
        assertEquals("hello world", (latest.content[1] as TextContent).text)
        stream.end()
    }
}
