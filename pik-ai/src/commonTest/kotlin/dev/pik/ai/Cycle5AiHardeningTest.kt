package dev.pik.ai

import dev.pik.ai.api.AnthropicMessagesApi
import dev.pik.ai.api.GoogleGenerativeAiApi
import dev.pik.ai.api.OpenAiCompletionsApi
import dev.pik.ai.api.OpenAiResponsesApi
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent as KtorTextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cycle5AiHardeningTest {

    @Test
    fun anthropicHandlesRefusalAsErrorPrematureEofAndClaude46AdaptiveThinking() = runTest {
        val model = Model(
            id = "claude-sonnet-4-6",
            name = "Claude Sonnet 4.6",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            reasoning = true,
            maxTokens = 64_000,
        )

        // 1. Adaptive thinking payload + refusal -> AssistantMessageEvent.Error (NOT Done)
        var capturedPayload: JsonObject? = null
        val refusalSse = listOf(
            """event: message_start""",
            """data: {"type":"message_start","message":{"id":"m1","usage":{"input_tokens":10,"output_tokens":0}}}""",
            "",
            """event: message_delta""",
            """data: {"type":"message_delta","delta":{"stop_reason":"refusal"},"usage":{"output_tokens":5}}""",
            "",
            """event: message_stop""",
            """data: {"type":"message_stop"}""",
            "",
        ).joinToString("\n") + "\n"

        val client1 = HttpClient(
            MockEngine { req ->
                capturedPayload = PikAiJson.parseToJsonElement((req.body as KtorTextContent).text).jsonObject
                respond(refusalSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        val events1 = mutableListOf<AssistantMessageEvent>()
        val stream1 = AnthropicMessagesApi(httpClient = client1, scope = this).stream(
            model,
            TranscriptContext(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(apiKey = "sk-ant-test", reasoning = ThinkingLevel.HIGH),
        )
        stream1.collect { events1 += it }
        client1.close()

        val payload = assertNotNull(capturedPayload)
        assertEquals("adaptive", payload["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals("high", payload["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        val terminal1 = assertIs<AssistantMessageEvent.Error>(events1.last())
        assertEquals(StopReason.ERROR, terminal1.reason)

        // 2. Premature EOF (missing message_stop) -> closes open text block & emits Error
        val eofSse = listOf(
            """event: message_start""",
            """data: {"type":"message_start","message":{"id":"m2","usage":{"input_tokens":5,"output_tokens":0}}}""",
            "",
            """event: content_block_start""",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            "",
            """event: content_block_delta""",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}""",
            "",
        ).joinToString("\n") + "\n"
        val client2 = HttpClient(
            MockEngine {
                respond(eofSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        val events2 = mutableListOf<AssistantMessageEvent>()
        val stream2 = AnthropicMessagesApi(httpClient = client2, scope = this).stream(
            model,
            TranscriptContext(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(apiKey = "sk-ant-test"),
        )
        stream2.collect { events2 += it }
        client2.close()

        assertTrue(events2.any { it is AssistantMessageEvent.TextEnd }, "Open text block must be closed on premature EOF")
        val terminal2 = assertIs<AssistantMessageEvent.Error>(events2.last())
        assertEquals(StopReason.ERROR, terminal2.reason)
        assertTrue(terminal2.error.errorMessage?.contains("ended prematurely", ignoreCase = true) == true)
    }

    @Test
    fun openAiResponsesGuardsDuplicateToolCallEndMapsIncompleteAndDetectsPrematureEof() = runTest {
        val model = Model(
            id = "gpt-5",
            name = "GPT-5",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
        )

        // 1. Both function_call_arguments.done AND output_item.done -> only ONE ToolCallEnd
        val dupToolSse = listOf(
            """data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read"}}""",
            """data: {"type":"response.function_call_arguments.delta","output_index":0,"delta":"{\"path\":\"a.kt\"}"}""",
            """data: {"type":"response.function_call_arguments.done","output_index":0,"arguments":"{\"path\":\"a.kt\"}"}""",
            """data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read","arguments":"{\"path\":\"a.kt\"}"}}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":10,"output_tokens":5}}}""",
        ).joinToString("\n\n") + "\n\n"
        val client1 = HttpClient(MockEngine { respond(dupToolSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val events1 = mutableListOf<AssistantMessageEvent>()
        OpenAiResponsesApi(httpClient = client1, scope = this)
            .stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test"))
            .collect { events1 += it }
        client1.close()
        assertEquals(1, events1.count { it is AssistantMessageEvent.ToolCallEnd }, "Must emit exactly one ToolCallEnd")

        // 2. response.incomplete with content_filter -> Error (not LENGTH)
        val filterSse = """data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}}""" + "\n\n"
        val client2 = HttpClient(MockEngine { respond(filterSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val events2 = mutableListOf<AssistantMessageEvent>()
        OpenAiResponsesApi(httpClient = client2, scope = this)
            .stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test"))
            .collect { events2 += it }
        client2.close()
        val term2 = assertIs<AssistantMessageEvent.Error>(events2.last())
        assertEquals(StopReason.ERROR, term2.reason)

        // 3. Premature EOF (no response.completed/failed/incomplete) -> Error
        val eofSse = """data: {"type":"response.output_text.delta","output_index":0,"delta":"cut off"}""" + "\n\n"
        val client3 = HttpClient(MockEngine { respond(eofSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val events3 = mutableListOf<AssistantMessageEvent>()
        OpenAiResponsesApi(httpClient = client3, scope = this)
            .stream(model, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-test"))
            .collect { events3 += it }
        client3.close()
        val term3 = assertIs<AssistantMessageEvent.Error>(events3.last())
        assertEquals(StopReason.ERROR, term3.reason)
    }

    @Test
    fun openAiCompletionsCapturesAndReplaysDeepSeekReasoningContentAndGemini3UsesThinkingLevel() = runTest {
        val dsModel = Model(
            id = "deepseek-reasoner",
            name = "DeepSeek Reasoner",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            reasoning = true,
        )
        // Step 1: stream captures reasoning_content with thinkingSignature = "reasoning_content"
        val dsSse = listOf(
            """data: {"choices":[{"index":0,"delta":{"reasoning_content":"step 1"},"finish_reason":null}]}""",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"read","arguments":"{}"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            """data: [DONE]""",
        ).joinToString("\n\n") + "\n\n"
        val client1 = HttpClient(MockEngine { respond(dsSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val msg1 = OpenAiCompletionsApi(httpClient = client1, scope = this).stream(dsModel, TranscriptContext(messages = listOf(UserMessage("check"))), SimpleStreamOptions(apiKey = "sk-ds")).result()
        client1.close()
        val thinking = msg1.content.filterIsInstance<ThinkingContent>().single()
        assertEquals("step 1", thinking.thinking)
        assertEquals("reasoning_content", thinking.thinkingSignature)

        // Step 2: multi-turn replay sends reasoning_content back on assistant turn
        var replayBody: JsonObject? = null
        val client2 = HttpClient(
            MockEngine { req ->
                replayBody = PikAiJson.parseToJsonElement((req.body as KtorTextContent).text).jsonObject
                val reply = """data: {"choices":[{"index":0,"delta":{"content":"done"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
                respond(reply, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        val ctx2 = TranscriptContext(
            messages = listOf(
                UserMessage("check"),
                AssistantMessage(
                    content = listOf(thinking, ToolCall("c1", "read", JsonObject(emptyMap()))),
                    api = dsModel.api,
                    provider = dsModel.provider,
                    model = dsModel.id,
                    stopReason = StopReason.TOOL_USE,
                ),
                ToolResultMessage("c1", "read", listOf(TextContent("ok"))),
            ),
        )
        OpenAiCompletionsApi(httpClient = client2, scope = this).stream(dsModel, ctx2, SimpleStreamOptions(apiKey = "sk-ds")).result()
        client2.close()
        val assistantMsgJson = assertNotNull(replayBody)["messages"]!!.jsonArray[1].jsonObject
        assertEquals("step 1", assistantMsgJson["reasoning_content"]?.jsonPrimitive?.content)

        // Step 3: Gemini 3 sends thinkingConfig.thinkingLevel
        val gemini3 = Model(
            id = "gemini-3-pro-preview",
            name = "Gemini 3 Pro",
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            reasoning = true,
        )
        var geminiBody: JsonObject? = null
        val gClient = HttpClient(
            MockEngine { req ->
                geminiBody = PikAiJson.parseToJsonElement((req.body as KtorTextContent).text).jsonObject
                val sse = """data: {"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""" + "\n\n"
                respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
        GoogleGenerativeAiApi(httpClient = gClient, scope = this).stream(
            gemini3,
            TranscriptContext(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(apiKey = "AIza-test", reasoning = ThinkingLevel.HIGH),
        ).result()
        gClient.close()
        val thinkingCfg = assertNotNull(geminiBody)["generationConfig"]?.jsonObject?.get("thinkingConfig")?.jsonObject
        assertEquals("HIGH", thinkingCfg?.get("thinkingLevel")?.jsonPrimitive?.content)
    }

    @Test
    fun anthropicIgnoresDuplicateContentBlockStopAndOpenAiResponsesExtractsStandaloneReasoningDone() = runTest {
        // 1. Duplicate content_block_stop for same Anthropic block index emits only ONE ToolCallEnd
        val antModel = Model(
            id = "claude-sonnet-4-6",
            name = "Claude Sonnet 4.6",
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
        )
        val dupStopSse = listOf(
            """event: message_start""",
            """data: {"type":"message_start","message":{"id":"m_dup","usage":{"input_tokens":10,"output_tokens":0}}}""",
            "",
            """event: content_block_start""",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"read","input":{}}}""",
            "",
            """event: content_block_delta""",
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\"a.kt\"}"}}""",
            "",
            """event: content_block_stop""",
            """data: {"type":"content_block_stop","index":0}""",
            "",
            """event: content_block_stop""",
            """data: {"type":"content_block_stop","index":0}""",
            "",
            """event: message_delta""",
            """data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""",
            "",
            """event: message_stop""",
            """data: {"type":"message_stop"}""",
            "",
        ).joinToString("\n") + "\n"
        val antClient = HttpClient(MockEngine { respond(dupStopSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val antEvents = mutableListOf<AssistantMessageEvent>()
        AnthropicMessagesApi(httpClient = antClient, scope = this)
            .stream(antModel, TranscriptContext(messages = listOf(UserMessage("hi"))), SimpleStreamOptions(apiKey = "sk-ant"))
            .collect { antEvents += it }
        antClient.close()
        assertEquals(1, antEvents.count { it is AssistantMessageEvent.ToolCallEnd }, "Duplicate content_block_stop must emit only one ToolCallEnd")

        // 2. OpenAiResponsesApi standalone response.output_item.done(reasoning) extracts summary and emits ThinkingStart/End
        val respModel = Model(
            id = "gpt-5",
            name = "GPT-5",
            api = KnownApi.OPENAI_RESPONSES,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = true,
        )
        val standaloneReasoningSse = listOf(
            """data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_9","encrypted_content":"enc_abc","summary":[{"type":"summary_text","text":"Synthesized thought"}]}}""",
            """data: {"type":"response.output_text.delta","output_index":1,"delta":"Final answer"}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":10,"output_tokens":5}}}""",
        ).joinToString("\n\n") + "\n\n"
        val respClient = HttpClient(MockEngine { respond(standaloneReasoningSse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) })
        val respEvents = mutableListOf<AssistantMessageEvent>()
        val stream = OpenAiResponsesApi(httpClient = respClient, scope = this)
            .stream(respModel, TranscriptContext(messages = listOf(UserMessage("think"))), SimpleStreamOptions(apiKey = "sk-test"))
        stream.collect { respEvents += it }
        val finalMsg = stream.result()
        respClient.close()
        assertTrue(respEvents.any { it is AssistantMessageEvent.ThinkingStart })
        assertTrue(respEvents.any { it is AssistantMessageEvent.ThinkingEnd })
        val th = finalMsg.content.filterIsInstance<ThinkingContent>().single()
        assertEquals("Synthesized thought", th.thinking)
        assertTrue(th.thinkingSignature?.contains("enc_abc") == true)
    }
}
