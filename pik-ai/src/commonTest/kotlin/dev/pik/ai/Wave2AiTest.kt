package dev.pik.ai

import dev.pik.ai.api.AnthropicMessagesApi
import dev.pik.ai.api.GoogleGenerativeAiApi
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.CacheRetention
import dev.pik.ai.model.ClientIdentity
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.StreamingTextAccumulator
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.rewriteConstAsEnumForGemini
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.validateToolArguments
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Wave2AiTest {
    private val textOnlyModel = Model(
        id = "deepseek-r1",
        name = "DeepSeek R1",
        api = KnownApi.OPENAI_COMPLETIONS,
        provider = KnownProvider.DEEPSEEK,
        baseUrl = "https://api.deepseek.com/v1",
        input = listOf(ModelInputModality.TEXT),
    )

    private val visionTargetModel = Model(
        id = "claude-sonnet-4-6",
        name = "Claude Sonnet 4.6",
        api = KnownApi.ANTHROPIC_MESSAGES,
        provider = KnownProvider.ANTHROPIC,
        baseUrl = "https://api.anthropic.com",
        reasoning = true,
        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
    )

    @Test
    fun transformMessagesDowngradesImagesStripsCrossModelThinkingNormalizesIdsAndSynthesizesOrphans() {
        val originalMessages = listOf(
            SystemMessage(text = "You are Pi."),
            UserMessage(
                content = listOf(
                    TextContent("Look at this:"),
                    ImageContent(data = "AAAA", mimeType = "image/png"),
                ),
            ),
            // Error assistant message should be dropped entirely
            AssistantMessage(
                content = listOf(TextContent("partial failure")),
                api = KnownApi.OPENAI_RESPONSES,
                provider = KnownProvider.OPENAI,
                model = "gpt-5",
                stopReason = StopReason.ERROR,
                errorMessage = "502 bad gateway",
            ),
            // Cross-model assistant message with thinking signature + unsafe tool call id (one answered, one orphaned)
            AssistantMessage(
                content = listOf(
                    ThinkingContent(thinking = "Let me check", thinkingSignature = "sig-openai-123"),
                    ToolCall(id = "call/bad:id|1", name = "read", arguments = buildJsonObject { put("path", "a.kt") }),
                    ToolCall(id = "call/orphan:id|2", name = "ls", arguments = buildJsonObject { put("path", ".") }),
                ),
                api = KnownApi.OPENAI_RESPONSES,
                provider = KnownProvider.OPENAI,
                model = "gpt-5",
                stopReason = StopReason.TOOL_USE,
            ),
            // Interleaved system message must be preserved before orphan synthesis
            SystemMessage(text = "Updated instructions"),
            ToolResultMessage(
                toolCallId = "call/bad:id|1",
                toolName = "read",
                content = listOf(TextContent("file body"), ImageContent(data = "BBBB", mimeType = "image/jpeg")),
            ),
            UserMessage(text = "Now summarize"),
        )

        val transformed = transformMessages(
            messages = originalMessages,
            model = textOnlyModel,
            normalizeToolCallId = { id, _, _ -> normalizeSafeToolCallId(id) },
        )

        // 1. User image downgraded on text-only model
        val user1 = transformed[1] as UserMessage
        assertTrue(user1.content.none { it is ImageContent })
        assertTrue(user1.content.filterIsInstance<TextContent>().any { "image omitted" in it.text })

        // 2. Error assistant message dropped; only valid assistant remains
        val assistants = transformed.filterIsInstance<AssistantMessage>()
        assertEquals(1, assistants.size)
        val asst = assistants.single()
        // Cross-model thinking blocks stripped cleanly
        assertTrue(asst.content.none { it is ThinkingContent })

        // 3. Tool call IDs normalized and matched in ToolResultMessage
        val toolCalls = asst.content.filterIsInstance<ToolCall>()
        assertEquals(2, toolCalls.size)
        val safeId1 = toolCalls[0].id
        val safeId2 = toolCalls[1].id
        assertTrue(Regex("^[A-Za-z0-9_-]{1,64}$").matches(safeId1))
        assertTrue(Regex("^[A-Za-z0-9_-]{1,64}$").matches(safeId2))

        val results = transformed.filterIsInstance<ToolResultMessage>()
        assertEquals(2, results.size)
        val answered = results.first { it.toolCallId == safeId1 }
        assertFalse(answered.isError)
        assertTrue(answered.content.none { it is ImageContent })
        val syntheticOrphan = results.first { it.toolCallId == safeId2 }
        assertTrue(syntheticOrphan.isError)
        assertTrue((syntheticOrphan.content.first() as TextContent).text.contains("No result provided"))

        // 4. Intermediate SystemMessage preserved
        val sysMsgs = transformed.filterIsInstance<SystemMessage>()
        assertEquals(2, sysMsgs.size)
        assertEquals("Updated instructions", sysMsgs[1].content.joinToString("") { it.text })

        // 5. Same-model vision preserves images and thinking signatures
        val visionTransformed = transformMessages(
            messages = listOf(
                UserMessage(content = listOf(ImageContent("AAAA", "image/png"))),
                AssistantMessage(
                    content = listOf(ThinkingContent("deep thought", thinkingSignature = "sig-keep")),
                    api = visionTargetModel.api,
                    provider = visionTargetModel.provider,
                    model = visionTargetModel.id,
                    stopReason = StopReason.STOP,
                ),
            ),
            model = visionTargetModel,
        )
        assertTrue((visionTransformed[0] as UserMessage).content.any { it is ImageContent })
        val keptThinking = (visionTransformed[1] as AssistantMessage).content.filterIsInstance<ThinkingContent>().single()
        assertEquals("sig-keep", keptThinking.thinkingSignature)
    }

    @Test
    fun rewriteConstAsEnumForGeminiTransformsNestedConstFields() {
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("const", "strict")
                })
                put("items", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("const", 42)
                    })
                })
            })
        }
        val rewritten = rewriteConstAsEnumForGemini(schema) as JsonObject
        val props = rewritten["properties"] as JsonObject
        val mode = props["mode"] as JsonObject
        assertNull(mode["const"])
        assertEquals(JsonArray(listOf(JsonPrimitive("strict"))), mode["enum"])
        val itemSchema = (props["items"] as JsonObject)["items"] as JsonObject
        assertNull(itemSchema["const"])
        assertEquals(JsonArray(listOf(JsonPrimitive(42))), itemSchema["enum"])
    }

    @Test
    fun anthropicApiPropagatesBetaAndClientIdentityHeaders() = runTest {
        var capturedBeta: String? = null
        var capturedUserAgent: String? = null
        var capturedCustomHeader: String? = null

        val sse = buildString {
            append("event: message_start\n")
            append("""data: {"type":"message_start","message":{"id":"m1","model":"claude-sonnet-4-6","usage":{"input_tokens":5,"output_tokens":1}}}""")
            append("\n\n")
            append("event: content_block_start\n")
            append("""data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
            append("\n\n")
            append("event: content_block_delta\n")
            append("""data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""")
            append("\n\n")
            append("event: content_block_stop\n")
            append("""data: {"type":"content_block_stop","index":0}""")
            append("\n\n")
            append("event: message_delta\n")
            append("""data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""")
            append("\n\n")
            append("event: message_stop\n")
            append("""data: {"type":"message_stop"}""")
            append("\n\n")
        }

        val client = HttpClient(MockEngine { req ->
            capturedBeta = req.headers["anthropic-beta"]
            capturedUserAgent = req.headers["User-Agent"]
            capturedCustomHeader = req.headers["X-Pik-Client"]
            respond(
                content = sse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
            )
        })

        try {
            val api = AnthropicMessagesApi(client, scope = this)
            val stream = api.stream(
                model = visionTargetModel,
                context = TranscriptContext(messages = listOf(UserMessage(text = "hi"))),
                options = SimpleStreamOptions(
                    apiKey = "sk-ant-test",
                    reasoning = ThinkingLevel.MEDIUM,
                    identity = ClientIdentity(
                        name = "pik-test",
                        version = "1.2.3",
                        headers = mapOf("X-Pik-Client" to "wave2"),
                    ),
                ),
            )
            val result = stream.result()
            assertEquals("ok", result.textContent())
            assertNotNull(capturedBeta)
            assertTrue("prompt-caching-2024-07-31" in capturedBeta!!)
            assertTrue("interleaved-thinking-2025-05-14" in capturedBeta!!)
            assertEquals("pik-test/1.2.3", capturedUserAgent)
            assertEquals("wave2", capturedCustomHeader)
        } finally {
            client.close()
        }
    }

    @Test
    fun streamingTextAccumulatorCopyBudgetAndEventStreamLatestPartialIntegrity() {
        // 1. Copy-credit budgeting keeps snapshot materializations strictly O(log N) after initial threshold
        val acc = StreamingTextAccumulator()
        var materializations = 0
        val expected = StringBuilder()
        repeat(2_000) { i ->
            val chunk = "tok-${i.toString().padStart(4, '0')}-abcdefg"
            expected.append(chunk)
            acc.append(chunk)
            val (_, changed) = acc.previewSnapshot()
            if (changed) materializations++
        }
        assertEquals(expected.toString(), acc.fullText())
        assertTrue(
            materializations < 64,
            "StreamingTextAccumulator must bound materializations by copy-credit budget, got $materializations",
        )

        // 2. EventStream.latestPartial() must NOT drop pending deltas if metadata (e.g. usage) mutates partial
        val stream = AssistantMessageEventStream()
        val initialText = TextContent("init")
        val baseMsg = AssistantMessage(
            content = listOf(initialText),
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            model = "gemini-2.5-pro",
        )
        stream.push(AssistantMessageEvent.Start(baseMsg))
        stream.push(AssistantMessageEvent.TextStart(0, baseMsg))

        val appended = StringBuilder("init")
        repeat(50) { i ->
            val d = "[$i]"
            appended.append(d)
            // Alternate between reusing baseMsg and copying usage WITHOUT changing TextContent.text reference
            val partial = if (i % 5 == 0) {
                baseMsg.copy(usage = Usage(input = 10, output = i.toLong(), totalTokens = 10L + i))
            } else {
                baseMsg
            }
            stream.push(AssistantMessageEvent.TextDelta(0, d, partial))
        }
        val latest = stream.latestPartial()
        assertNotNull(latest)
        assertEquals(appended.toString(), latest.textContent())
    }

    @Test
    fun geminiDeferredUsageCopyOnWriteSchemaAnthropicMergeAndToolValidatorCache() = runTest {
        // 1. Gemini SSE with per-chunk usageMetadata preserves exact final text & usage
        val sse = buildString {
            repeat(30) { i ->
                val finish = if (i == 29) ""","finishReason":"STOP"""" else ""
                append(
                    """data: {"candidates":[{"content":{"parts":[{"text":"p$i "}]} $finish}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":${i + 1},"thoughtsTokenCount":2,"cachedContentTokenCount":10,"totalTokenCount":${102 + i}}}""",
                )
                append("\n\n")
            }
        }
        val client = HttpClient(MockEngine {
            respond(
                content = sse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
            )
        })
        try {
            val geminiModel = Model(
                id = "gemini-2.5-pro",
                name = "Gemini 2.5 Pro",
                api = KnownApi.GOOGLE_GENERATIVE_AI,
                provider = KnownProvider.GOOGLE,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            )
            val geminiApi = GoogleGenerativeAiApi(client, scope = this)
            val stream = geminiApi.stream(
                model = geminiModel,
                context = TranscriptContext(messages = listOf(UserMessage(text = "hi"))),
                options = SimpleStreamOptions(apiKey = "test-key"),
            )
            val result = stream.result()
            assertEquals((0 until 30).joinToString("") { "p$it " }, result.textContent())
            assertEquals(90L, result.usage.input)
            assertEquals(10L, result.usage.cacheRead)
            assertEquals(32L, result.usage.output)

            // 2. rewriteConstAsEnumForGemini is copy-on-write (preserves exact identity when no const present)
            val plainSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                })
            }
            assertSame(plainSchema, rewriteConstAsEnumForGemini(plainSchema))

            // 3. Anthropic convertMessages merges consecutive user/tool_result blocks cleanly in O(K)
            val anthropicApi = AnthropicMessagesApi(client, scope = this)
            val msgs = buildList {
                repeat(20) { i ->
                    add(UserMessage(text = "u$i"))
                }
            }
            val payload = anthropicApi.buildRequestPayload(
                model = visionTargetModel,
                context = TranscriptContext(messages = msgs),
                options = SimpleStreamOptions(apiKey = "sk-ant-test", cacheRetention = CacheRetention.SHORT),
            )
            val renderedMsgs = payload["messages"]!!.jsonArray
            assertEquals(1, renderedMsgs.size, "Consecutive user messages must merge into one")
            val contentBlocks = renderedMsgs[0].jsonObject["content"]!!.jsonArray
            assertEquals(20, contentBlocks.size)
            assertEquals("u0", contentBlocks[0].jsonObject["text"]?.jsonPrimitive?.content)
            assertEquals("u19", contentBlocks[19].jsonObject["text"]?.jsonPrimitive?.content)
            assertNotNull(contentBlocks[19].jsonObject["cache_control"])
            assertNull(contentBlocks[0].jsonObject["cache_control"])

            // 4. Tool validator cache handles >256 schemas (LRU eviction) and structural hits cleanly
            repeat(280) { i ->
                val schema = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("f$i", buildJsonObject { put("type", "integer") })
                    })
                }
                val tool = Tool("t$i", "desc", schema)
                val out = validateToolArguments(tool, ToolCall("c$i", "t$i", buildJsonObject { put("f$i", "42") }))
                assertEquals(42, out["f$i"]?.jsonPrimitive?.content?.toInt())
            }
        } finally {
            client.close()
        }
    }
}
