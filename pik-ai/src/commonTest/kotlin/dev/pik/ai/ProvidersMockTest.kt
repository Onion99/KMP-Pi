package dev.pik.ai

import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCompat
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProvidersMockTest {
    @Test
    fun openAiCompletionsStreamsTextReasoningAndToolCalls() = runTest {
        val sseBody = listOf(
            """data: {"id":"chatcmpl-1","model":"gpt-4.1","choices":[{"index":0,"delta":{"reasoning_content":"Let me check. "},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-1","model":"gpt-4.1","choices":[{"index":0,"delta":{"content":"Reading file."},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-1","model":"gpt-4.1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read","arguments":"{\"path\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-1","model":"gpt-4.1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"README.md\"}"}}]},"finish_reason":"tool_calls"}]}""",
            """data: {"id":"chatcmpl-1","model":"gpt-4.1","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":25,"total_tokens":125,"prompt_tokens_details":{"cached_tokens":20}}}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine {
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            "gpt-4.1",
            "GPT-4.1",
            KnownApi.OPENAI_COMPLETIONS,
            KnownProvider.OPENAI,
            "https://mock.local/v1",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )
        val stream = registry.stream(
            model,
            Context(systemPrompt = "Be helpful", messages = listOf(UserMessage("Read README"))),
            SimpleStreamOptions(apiKey = "sk-test"),
        )

        val events = mutableListOf<AssistantMessageEvent>()
        stream.collect { events += it }
        val result = stream.result()

        assertEquals(StopReason.TOOL_USE, result.stopReason)
        assertEquals("Let me check. ", result.thinkingContent())
        assertEquals("Reading file.", result.textContent())
        assertEquals(1, result.toolCalls().size)
        assertEquals("call_1", result.toolCalls()[0].id)
        assertEquals("read", result.toolCalls()[0].name)
        assertEquals("README.md", result.toolCalls()[0].arguments["path"]?.jsonPrimitive?.content)
        assertEquals(80L, result.usage.input)
        assertEquals(20L, result.usage.cacheRead)
        assertEquals(25L, result.usage.output)
        assertTrue(events.any { it is AssistantMessageEvent.Start })
        assertTrue(events.any { it is AssistantMessageEvent.ToolCallEnd })
        assertIs<AssistantMessageEvent.Done>(events.last())
        client.close()
    }

    @Test
    fun anthropicMessagesStreamsThinkingTextAndToolUse() = runTest {
        val sseBody = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_1","model":"claude-sonnet-4-5","usage":{"input_tokens":50,"cache_read_input_tokens":10,"cache_creation_input_tokens":5,"output_tokens":1}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Plan"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig_abc"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: content_block_start
            data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hello!"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":1}

            event: content_block_start
            data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"ls","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\".\"}"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":2}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":30}}

            event: message_stop
            data: {"type":"message_stop"}
        """.trimIndent() + "\n\n"

        val client = HttpClient(MockEngine {
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model("claude-sonnet-4-5", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://mock.local")
        val msg = registry.complete(
            model,
            Context(systemPrompt = "System", messages = listOf(UserMessage("Hi"))),
            SimpleStreamOptions(apiKey = "ant-key"),
        )

        assertEquals(StopReason.TOOL_USE, msg.stopReason)
        assertEquals("Plan", (msg.content[0] as ThinkingContent).thinking)
        assertEquals("sig_abc", (msg.content[0] as ThinkingContent).thinkingSignature)
        assertEquals("Hello!", (msg.content[1] as TextContent).text)
        val tc = assertIs<ToolCall>(msg.content[2])
        assertEquals("ls", tc.name)
        assertEquals(".", tc.arguments["path"]?.jsonPrimitive?.content)
        assertEquals(50L, msg.usage.input)
        assertEquals(10L, msg.usage.cacheRead)
        assertEquals(5L, msg.usage.cacheWrite)
        assertEquals(30L, msg.usage.output)
        client.close()
    }

    @Test
    fun googleGeminiStreamsThoughtTextAndFunctionCall() = runTest {
        val sseBody = listOf(
            """data: {"responseId":"resp_g1","candidates":[{"content":{"parts":[{"text":"Thinking...","thought":true,"thoughtSignature":"ts1"}]}}]}""",
            """data: {"candidates":[{"content":{"parts":[{"text":"Done!"},{"functionCall":{"id":"fc_1","name":"read","args":{"path":"a.txt"}},"thoughtSignature":"ts2"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":40,"cachedContentTokenCount":10,"candidatesTokenCount":12,"thoughtsTokenCount":8,"totalTokenCount":60}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine {
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model("gemini-2.5-pro", "Gemini", KnownApi.GOOGLE_GENERATIVE_AI, KnownProvider.GOOGLE, "https://mock.local/v1beta")
        val msg = registry.complete(
            model,
            Context(messages = listOf(UserMessage("Go"))),
            SimpleStreamOptions(apiKey = "goog-key"),
        )

        assertEquals(StopReason.TOOL_USE, msg.stopReason)
        assertEquals("Thinking...", msg.thinkingContent())
        assertEquals("Done!", msg.textContent())
        assertEquals("fc_1", msg.toolCalls().single().id)
        assertEquals("ts2", msg.toolCalls().single().thoughtSignature)
        assertEquals(30L, msg.usage.input)
        assertEquals(20L, msg.usage.output)
        assertEquals(10L, msg.usage.cacheRead)
        client.close()
    }

    @Test
    fun openAiResponsesStreamsTextAndFunctionCall() = runTest {
        val sseBody = listOf(
            """data: {"type":"response.created","response":{"id":"resp_1","model":"gpt-5"}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"msg_1"}}""",
            """data: {"type":"response.output_text.delta","delta":"Hi "}""",
            """data: {"type":"response.output_text.delta","delta":"there"}""",
            """data: {"type":"response.output_text.done","text":"Hi there"}""",
            """data: {"type":"response.output_item.added","item":{"type":"function_call","id":"fc_item_1","call_id":"call_42","name":"grep"}}""",
            """data: {"type":"response.function_call_arguments.delta","item_id":"fc_item_1","delta":"{\"pattern\":\"foo\"}"}""",
            """data: {"type":"response.function_call_arguments.done","item_id":"fc_item_1","arguments":"{\"pattern\":\"foo\"}"}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":20,"output_tokens":15,"total_tokens":35}}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine {
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            "gpt-5",
            "GPT-5",
            KnownApi.OPENAI_RESPONSES,
            KnownProvider.OPENAI,
            "https://mock.local/v1",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )
        val msg = registry.complete(
            model,
            Context(messages = listOf(UserMessage("Search"))),
            SimpleStreamOptions(apiKey = "sk-test"),
        )

        assertEquals(StopReason.TOOL_USE, msg.stopReason)
        assertEquals("Hi there", msg.textContent())
        assertEquals("call_42", msg.toolCalls().single().id)
        assertEquals("foo", msg.toolCalls().single().arguments["pattern"]?.jsonPrimitive?.content)
        client.close()
    }

    @Test
    fun anthropicLargeStreamedToolCallAndTextCompletesAccurately() = runTest {
        val payloadBuilder = StringBuilder()
        payloadBuilder.append("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_big\",\"model\":\"claude-sonnet-4-5\",\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n")
        payloadBuilder.append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_big\",\"name\":\"write\",\"input\":{}}}\n\n")
        val contentValue = "line of kotlin code ".repeat(1500) // ~30 KB
        val rawJson = """{"path":"Big.kt","content":"$contentValue"}"""
        val chunkSize = 16
        var pos = 0
        while (pos < rawJson.length) {
            val end = (pos + chunkSize).coerceAtMost(rawJson.length)
            val piece = rawJson.substring(pos, end).replace("\\", "\\\\").replace("\"", "\\\"")
            payloadBuilder.append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"$piece\"}}\n\n")
            pos = end
        }
        payloadBuilder.append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
        payloadBuilder.append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":500}}\n\n")
        payloadBuilder.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")

        val client = HttpClient(MockEngine {
            respond(
                content = payloadBuilder.toString(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model("claude-sonnet-4-5", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://mock.local")
        val msg = registry.complete(
            model,
            Context(messages = listOf(UserMessage("Write file"))),
            SimpleStreamOptions(apiKey = "ant-key"),
        )
        val tc = assertIs<ToolCall>(msg.content.single())
        assertEquals("Big.kt", tc.arguments["path"]?.jsonPrimitive?.content)
        assertEquals(contentValue, tc.arguments["content"]?.jsonPrimitive?.content)
        client.close()
    }

    @Test
    fun openAiCompletionsHonorsCustomCompatReasoningField() = runTest {
        var capturedRequest = ""
        val sseBody = listOf(
            """data: {"id":"chatcmpl-custom","model":"custom-reasoner","choices":[{"index":0,"delta":{"thought_delta":"Custom thought. "},"finish_reason":null}]}""",
            """data: {"id":"chatcmpl-custom","model":"custom-reasoner","choices":[{"index":0,"delta":{"content":"Answer."},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine { req ->
            capturedRequest = req.body.toByteArray().decodeToString()
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            id = "custom-reasoner",
            name = "Custom Reasoner",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.DEEPSEEK,
            baseUrl = "https://mock.local/v1",
            reasoning = true,
            compat = ModelCompat(
                supportsStreamUsage = false,
                supportsReasoningEffort = true,
                reasoningField = "thought_delta",
            ),
        )
        val msg = registry.complete(
            model = model,
            context = Context(messages = listOf(UserMessage("Reason"))),
            options = SimpleStreamOptions(apiKey = "sk-custom", reasoning = ThinkingLevel.HIGH),
        )

        assertEquals("Custom thought. ", msg.thinkingContent())
        assertEquals("Answer.", msg.textContent())
        val reqJson = PikAiJson.parseToJsonElement(capturedRequest).jsonObject
        assertEquals("high", reqJson["reasoning_effort"]?.jsonPrimitive?.content)
        assertNull(reqJson["thought_delta"])
        assertNull(reqJson["stream_options"])
        client.close()
    }

    @Test
    fun openAiCompletionsBatchesParallelToolResultsBeforeImageUserMessage() = runTest {
        var capturedRequest = ""
        val sseBody = listOf(
            """data: {"id":"chatcmpl-img","model":"gpt-4.1","choices":[{"index":0,"delta":{"content":"Seen both."},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine { req ->
            capturedRequest = req.body.toByteArray().decodeToString()
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            "gpt-4.1",
            "GPT-4.1",
            KnownApi.OPENAI_COMPLETIONS,
            KnownProvider.OPENAI,
            "https://mock.local/v1",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )

        val assistantWithTwoCalls = AssistantMessage(
            content = listOf(
                ToolCall("call_img", "read", buildJsonObject { put("path", "a.png") }),
                ToolCall("call_txt", "read", buildJsonObject { put("path", "b.txt") }),
            ),
            api = model.api,
            provider = model.provider,
            model = model.id,
            usage = Usage.empty(),
            stopReason = StopReason.TOOL_USE,
        )
        val imgToolResult = ToolResultMessage(
            toolCallId = "call_img",
            toolName = "read",
            content = listOf(TextContent("Read image a.png"), ImageContent("iVBORw0KGgo=", "image/png")),
            isError = false,
        )
        val txtToolResult = ToolResultMessage(
            toolCallId = "call_txt",
            toolName = "read",
            content = listOf(TextContent("hello world")),
            isError = false,
        )

        registry.complete(
            model = model,
            context = Context(
                messages = listOf(
                    UserMessage("Inspect both"),
                    assistantWithTwoCalls,
                    imgToolResult,
                    txtToolResult,
                ),
            ),
            options = SimpleStreamOptions(apiKey = "sk-test"),
        )

        val messages = PikAiJson.parseToJsonElement(capturedRequest).jsonObject["messages"]!!.jsonArray
        val roles = messages.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        // All tool messages MUST stay contiguous before the trailing user image message
        assertEquals(listOf("user", "assistant", "tool", "tool", "user"), roles)
        assertEquals("call_img", messages[2].jsonObject["tool_call_id"]?.jsonPrimitive?.content)
        assertEquals("call_txt", messages[3].jsonObject["tool_call_id"]?.jsonPrimitive?.content)
        val imageParts = messages[4].jsonObject["content"]!!.jsonArray
        assertTrue(imageParts.any {
            it.jsonObject["type"]?.jsonPrimitive?.content == "image_url" &&
                it.jsonObject["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.content == "data:image/png;base64,iVBORw0KGgo="
        })
        client.close()
    }

    @Test
    fun openAiResponsesEncodesToolResultImagesInFunctionCallOutputArray() = runTest {
        var capturedRequest = ""
        val sseBody = listOf(
            """data: {"type":"response.created","response":{"id":"resp_img","model":"gpt-5"}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"m1"}}""",
            """data: {"type":"response.output_text.delta","delta":"Nice image."}""",
            """data: {"type":"response.output_text.done","text":"Nice image."}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine { req ->
            capturedRequest = req.body.toByteArray().decodeToString()
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model(
            "gpt-5",
            "GPT-5",
            KnownApi.OPENAI_RESPONSES,
            KnownProvider.OPENAI,
            "https://mock.local/v1",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )

        val assistantMsg = AssistantMessage(
            content = listOf(
                ToolCall("call_img", "read", buildJsonObject { put("path", "shot.png") }),
                ToolCall("call_txt", "read", buildJsonObject { put("path", "note.txt") }),
            ),
            api = model.api,
            provider = model.provider,
            model = model.id,
            usage = Usage.empty(),
            stopReason = StopReason.TOOL_USE,
        )
        val imgResult = ToolResultMessage(
            toolCallId = "call_img",
            toolName = "read",
            content = listOf(TextContent("Loaded shot.png"), ImageContent("AAAA", "image/png")),
            isError = false,
        )
        val txtResult = ToolResultMessage(
            toolCallId = "call_txt",
            toolName = "read",
            content = listOf(TextContent("plain text")),
            isError = false,
        )

        registry.complete(
            model = model,
            context = Context(messages = listOf(UserMessage("Check"), assistantMsg, imgResult, txtResult)),
            options = SimpleStreamOptions(apiKey = "sk-test"),
        )

        val input = PikAiJson.parseToJsonElement(capturedRequest).jsonObject["input"]!!.jsonArray
        val fnOutputs = input.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "function_call_output" }
        assertEquals(2, fnOutputs.size)

        val imgOutput = fnOutputs[0].jsonObject["output"]
        assertIs<JsonArray>(imgOutput)
        assertEquals("input_text", imgOutput[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("Loaded shot.png", imgOutput[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("input_image", imgOutput[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("data:image/png;base64,AAAA", imgOutput[1].jsonObject["image_url"]?.jsonPrimitive?.content)

        // Text-only tool result stays a plain string for compatibility
        assertEquals("plain text", fnOutputs[1].jsonObject["output"]?.jsonPrimitive?.content)
        client.close()
    }

    @Test
    fun googleGeminiRoutesToolResultImagesByModelGeneration() = runTest {
        val capturedBodies = mutableListOf<String>()
        val sseBody = listOf(
            """data: {"candidates":[{"content":{"parts":[{"text":"Analyzed."}]},"finishReason":"STOP"}]}""",
        ).joinToString("\n\n", postfix = "\n\n")

        val client = HttpClient(MockEngine { req ->
            capturedBodies += req.body.toByteArray().decodeToString()
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)

        val toolCallsMsg = AssistantMessage(
            content = listOf(
                ToolCall("fc_1", "read", buildJsonObject { put("path", "chart.png") }),
                ToolCall("fc_2", "read", buildJsonObject { put("path", "data.csv") }),
            ),
            api = KnownApi.GOOGLE_GENERATIVE_AI,
            provider = KnownProvider.GOOGLE,
            model = "gemini-2.5-pro",
            usage = Usage.empty(),
            stopReason = StopReason.TOOL_USE,
        )
        val imgTr = ToolResultMessage(
            toolCallId = "fc_1",
            toolName = "read",
            content = listOf(TextContent("chart"), ImageContent("QkJC", "image/png")),
            isError = false,
        )
        val txtTr = ToolResultMessage(
            toolCallId = "fc_2",
            toolName = "read",
            content = listOf(TextContent("a,b")),
            isError = false,
        )
        val ctx = Context(messages = listOf(UserMessage("Inspect"), toolCallsMsg, imgTr, txtTr))

        // 1) Gemini 2.5 -> batches all functionResponses in one user turn, then emits trailing user image turn
        val gemini25 = Model(
            "gemini-2.5-pro",
            "Gemini 2.5",
            KnownApi.GOOGLE_GENERATIVE_AI,
            KnownProvider.GOOGLE,
            "https://mock.local/v1beta",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )
        registry.complete(gemini25, ctx, SimpleStreamOptions(apiKey = "goog-key"))
        val contents25 = PikAiJson.parseToJsonElement(capturedBodies[0]).jsonObject["contents"]!!.jsonArray
        assertEquals(4, contents25.size) // user, model, user(2 functionResponses), user(image)
        val fnTurn25 = contents25[2].jsonObject["parts"]!!.jsonArray
        assertEquals(2, fnTurn25.size)
        assertNull(fnTurn25[0].jsonObject["functionResponse"]?.jsonObject?.get("parts"))
        val imgTurn25 = contents25[3].jsonObject["parts"]!!.jsonArray
        assertEquals("Tool result image:", imgTurn25[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("QkJC", imgTurn25[1].jsonObject["inlineData"]?.jsonObject?.get("data")?.jsonPrimitive?.content)

        // 2) Gemini 3 -> embeds inlineData inside functionResponse.parts with no extra user turn
        val gemini3 = Model(
            "gemini-3.0-pro",
            "Gemini 3",
            KnownApi.GOOGLE_GENERATIVE_AI,
            KnownProvider.GOOGLE,
            "https://mock.local/v1beta",
            input = listOf(dev.pik.ai.model.ModelInputModality.TEXT, dev.pik.ai.model.ModelInputModality.IMAGE),
        )
        registry.complete(gemini3, ctx, SimpleStreamOptions(apiKey = "goog-key"))
        val contents3 = PikAiJson.parseToJsonElement(capturedBodies[1]).jsonObject["contents"]!!.jsonArray
        assertEquals(3, contents3.size) // user, model, user(2 functionResponses with embedded parts)
        val fnTurn3 = contents3[2].jsonObject["parts"]!!.jsonArray
        assertEquals(2, fnTurn3.size)
        val nestedParts = fnTurn3[0].jsonObject["functionResponse"]!!.jsonObject["parts"]!!.jsonArray
        assertEquals("image/png", nestedParts[0].jsonObject["inlineData"]?.jsonObject?.get("mimeType")?.jsonPrimitive?.content)
        assertEquals("QkJC", nestedParts[0].jsonObject["inlineData"]?.jsonObject?.get("data")?.jsonPrimitive?.content)

        client.close()
    }

    @Test
    fun wave0MidStreamErrorPreservesPartialContentAndUsage() = runTest {
        val sseBody = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_err","model":"claude-sonnet-4-5","usage":{"input_tokens":75,"output_tokens":2}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Partial "}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"answer!"}}

            event: error
            data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}
        """.trimIndent() + "\n\n"

        val client = HttpClient(MockEngine {
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model("claude-sonnet-4-5", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://mock.local")
        val msg = registry.complete(
            model,
            Context(messages = listOf(UserMessage("Hi"))),
            SimpleStreamOptions(apiKey = "ant-key"),
        )
        assertEquals(StopReason.ERROR, msg.stopReason)
        assertEquals("Partial answer!", msg.textContent())
        assertEquals(75L, msg.usage.input)
        assertTrue(msg.errorMessage?.contains("Overloaded") == true)
        client.close()
    }

    @Test
    fun wave0AnthropicMergesConsecutiveUserTurnsAndStripsErrorToolImages() = runTest {
        var capturedRequest = ""
        val sseBody = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_2","model":"claude-sonnet-4-5","usage":{"input_tokens":10,"output_tokens":1}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"OK"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}
        """.trimIndent() + "\n\n"

        val client = HttpClient(MockEngine { req ->
            capturedRequest = req.body.toByteArray().decodeToString()
            respond(
                content = sseBody,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        val registry = ApiRegistry(httpClient = client, scope = this, useOfficialSdks = false)
        val model = Model("claude-sonnet-4-5", "Claude", KnownApi.ANTHROPIC_MESSAGES, KnownProvider.ANTHROPIC, "https://mock.local")
        val asst = AssistantMessage(
            content = listOf(ToolCall("tc_1", "read", buildJsonObject { put("path", "x.png") })),
            api = model.api,
            provider = model.provider,
            model = model.id,
            stopReason = StopReason.TOOL_USE,
        )
        val errResultWithImage = ToolResultMessage(
            toolCallId = "tc_1",
            toolName = "read",
            content = listOf(TextContent("Failed"), ImageContent("AAAA", "image/png")),
            isError = true,
        )
        val steeringUser = UserMessage("Try another approach")

        registry.complete(
            model,
            Context(messages = listOf(UserMessage("Start"), asst, errResultWithImage, steeringUser)),
            SimpleStreamOptions(apiKey = "ant-key"),
        )

        val msgs = PikAiJson.parseToJsonElement(capturedRequest).jsonObject["messages"]!!.jsonArray
        assertEquals(listOf("user", "assistant", "user"), msgs.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        val mergedUserBlocks = msgs[2].jsonObject["content"]!!.jsonArray
        assertEquals(2, mergedUserBlocks.size)
        assertEquals("tool_result", mergedUserBlocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("text", mergedUserBlocks[1].jsonObject["type"]?.jsonPrimitive?.content)
        val toolResContent = mergedUserBlocks[0].jsonObject["content"]!!.jsonArray
        assertTrue(toolResContent.none { it.jsonObject["type"]?.jsonPrimitive?.content == "image" })
        client.close()
    }

    @Test
    fun wave0VertexUrlResolutionGemini25ProOffBudgetOpenAiReasoningAndThinkingLevels() = runTest {
        val dummyClient = HttpClient(MockEngine { respond("", HttpStatusCode.OK) })

        // 1) Vertex AI empty baseUrl resolution
        val vertexApi = dev.pik.ai.api.GoogleGenerativeAiApi(dummyClient, this, KnownApi.GOOGLE_VERTEX)
        val vertexModel = dev.pik.ai.model.BuiltInModels.all.first { it.api == KnownApi.GOOGLE_VERTEX && it.id == "gemini-4-neon" }
        val regionalUrl = vertexApi.resolveEndpointUrl(vertexModel) { k ->
            mapOf("GOOGLE_CLOUD_PROJECT" to "demo-proj", "GOOGLE_CLOUD_LOCATION" to "europe-west4")[k]
        }
        assertEquals(
            "https://europe-west4-aiplatform.googleapis.com/v1/projects/demo-proj/locations/europe-west4/publishers/google/models/gemini-4-neon:streamGenerateContent?alt=sse",
            regionalUrl,
        )
        val globalUrl = vertexApi.resolveEndpointUrl(vertexModel) { k ->
            mapOf("GOOGLE_CLOUD_PROJECT" to "demo-proj", "GOOGLE_CLOUD_LOCATION" to "global")[k]
        }
        assertTrue(globalUrl.startsWith("https://aiplatform.googleapis.com/v1/projects/demo-proj/locations/global/publishers/google/models/"))

        // 2) Gemini 2.5 Pro (custom legacy budget-mode model) with ThinkingLevel.OFF omits thinkingConfig (no invalid budget=0)
        val legacyGemini25Pro = Model(
            id = "gemini-2.5-pro",
            name = "Gemini 2.5 Pro",
            api = KnownApi.GOOGLE_VERTEX,
            provider = KnownProvider.GOOGLE_VERTEX,
            baseUrl = "",
            reasoning = true,
        )
        val payloadOff = vertexApi.buildRequestPayload(
            legacyGemini25Pro,
            dev.pik.ai.model.TranscriptContext(messages = listOf(UserMessage("hi"))),
            SimpleStreamOptions(reasoning = ThinkingLevel.OFF),
        )
        assertNull((payloadOff["generationConfig"] as? kotlinx.serialization.json.JsonObject)?.get("thinkingConfig"))
        dummyClient.close()

        // 3) OpenAI Responses captures encrypted reasoning from output_item.done and replays it on turn 2
        val capturedPayloads = mutableListOf<String>()
        val sseResp = listOf(
            """data: {"type":"response.created","response":{"id":"resp_enc","model":"gpt-6.2-sol"}}""",
            """data: {"type":"response.output_item.added","item":{"type":"reasoning","id":"rs_1"}}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"Plan"}""",
            """data: {"type":"response.reasoning_summary_text.done","text":"Plan"}""",
            """data: {"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_1","encrypted_content":"enc_blob_xyz","summary":[{"type":"summary_text","text":"Plan"}]}}""",
            """data: {"type":"response.output_item.added","item":{"type":"message","id":"msg_1"}}""",
            """data: {"type":"response.output_text.delta","delta":"Done"}""",
            """data: {"type":"response.output_text.done","text":"Done"}""",
            """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        ).joinToString("\n\n", postfix = "\n\n")
        val respClient = HttpClient(MockEngine { req ->
            capturedPayloads += req.body.toByteArray().decodeToString()
            respond(sseResp, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        val reg = ApiRegistry(httpClient = respClient, scope = this, useOfficialSdks = false)
        val gpt6 = dev.pik.ai.model.BuiltInModels.all.first { it.id == "gpt-6.2-sol" && it.provider == KnownProvider.OPENAI }
        val turn1 = reg.complete(gpt6, Context(messages = listOf(UserMessage("Step 1"))), SimpleStreamOptions(apiKey = "sk-test", reasoning = ThinkingLevel.XHIGH))
        val thought = assertIs<ThinkingContent>(turn1.content.first())
        assertTrue(thought.thinkingSignature?.contains("enc_blob_xyz") == true)

        // Verify XHIGH was NOT clamped to HIGH on gpt-6.2-sol
        val req1 = PikAiJson.parseToJsonElement(capturedPayloads[0]).jsonObject
        assertEquals("xhigh", req1["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

        // Turn 2 replays encrypted reasoning item in input
        reg.complete(gpt6, Context(messages = listOf(UserMessage("Step 1"), turn1, UserMessage("Step 2"))), SimpleStreamOptions(apiKey = "sk-test"))
        val req2Input = PikAiJson.parseToJsonElement(capturedPayloads[1]).jsonObject["input"]!!.jsonArray
        assertTrue(req2Input.any {
            it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" &&
                it.jsonObject["encrypted_content"]?.jsonPrimitive?.content == "enc_blob_xyz"
        })
        respClient.close()

        // 4) Thinking level availability & clamping
        assertTrue(ThinkingLevel.XHIGH in dev.pik.ai.model.availableThinkingLevels(gpt6))
        assertTrue(ThinkingLevel.MAX in dev.pik.ai.model.availableThinkingLevels(gpt6))
        assertEquals(ThinkingLevel.XHIGH, dev.pik.ai.model.clampThinkingLevel(gpt6, ThinkingLevel.XHIGH))
        val nonReasoning = Model(
            id = "custom-plain",
            name = "Plain",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            reasoning = false,
        )
        assertEquals(ThinkingLevel.OFF, dev.pik.ai.model.clampThinkingLevel(nonReasoning, ThinkingLevel.MAX))
    }
}
