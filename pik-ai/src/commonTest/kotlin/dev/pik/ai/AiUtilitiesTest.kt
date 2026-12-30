package dev.pik.ai

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.calculateCost
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.SseEventTooLargeException
import dev.pik.ai.util.StreamingJsonParser
import dev.pik.ai.util.getCurrentSystemPrompt
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getToolStateChanges
import dev.pik.ai.util.isContextOverflow
import dev.pik.ai.util.normalizeContext
import dev.pik.ai.util.parseStreamingJson
import dev.pik.ai.util.parseToolCallArguments
import dev.pik.ai.util.repairJson
import dev.pik.ai.util.uuidv7
import dev.pik.ai.util.validateToolArguments
import dev.pik.schema.schemaInteger
import dev.pik.schema.schemaObject
import dev.pik.schema.schemaString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiUtilitiesTest {
    @Test
    fun transcriptReplayTracksSectionsAndToolDeltas() {
        val readTool = Tool("read", "Read a file", schemaObject { required("path", schemaString()) })
        val editTool = Tool("edit", "Edit a file", schemaObject { required("path", schemaString()) })

        val ctx = normalizeContext(
            Context(
                systemPrompt = "Base prompt",
                tools = listOf(readTool),
                messages = listOf(
                    SystemMessage(
                        content = emptyList(),
                        sections = mapOf("env" to "OS: Windows", "extra" to "Temp"),
                        toolsAdded = listOf(editTool),
                        timestamp = 1L,
                    ),
                    SystemMessage(
                        content = listOf(TextContent("Appended rule")),
                        sections = mapOf("extra" to null),
                        toolsRemoved = listOf(dev.pik.ai.model.ToolReference("read")),
                        timestamp = 2L,
                    ),
                ),
            ),
        )

        val prompt = getCurrentSystemPrompt(ctx.messages)
        assertTrue(prompt.contains("Base prompt"))
        assertTrue(prompt.contains("Appended rule"))
        assertTrue(prompt.contains("OS: Windows"))
        assertFalse(prompt.contains("Temp"))

        val tools = getCurrentTools(ctx.messages)
        assertEquals(listOf("edit"), tools.map { it.name })

        val changes = getToolStateChanges(listOf(readTool), listOf(editTool))
        assertEquals(listOf("edit"), changes.toolsAdded.map { it.name })
        assertEquals(listOf("read"), changes.toolsRemoved.map { it.name })
    }

    @Test
    fun sseDecoderHandlesArbitraryChunkBoundariesAndMultiByteUtf8() {
        val decoder = SseDecoder()
        val payload = "event: delta\r\ndata: 你好世界\r\ndata: line2\r\n\r\ndata: final"
        val bytes = payload.encodeToByteArray()

        // Feed 1 byte at a time to stress UTF-8 multi-byte boundary + CRLF splitting
        val collected = mutableListOf<dev.pik.ai.util.ServerSentEvent>()
        for (i in bytes.indices) {
            collected += decoder.push(byteArrayOf(bytes[i]))
        }
        collected += decoder.end()

        assertEquals(2, collected.size)
        assertEquals("delta", collected[0].event)
        assertEquals("你好世界\nline2", collected[0].data)
        assertNull(collected[1].event)
        assertEquals("final", collected[1].data)
    }

    @Test
    fun jsonRepairStreamingAndToolArgValidationWork() {
        val raw = "{\"path\":\"C:\\new\\file.kt\",\"text\":\"line1\nline2\"}"
        val repaired = repairJson(raw)
        val parsed = parseToolCallArguments(repaired)
        assertNull(parsed.argumentsError)
        assertEquals("line1\nline2", parsed.arguments["text"]?.jsonPrimitive?.content)

        val partial = parseStreamingJson("""{"path": "src/App.kt", "limit": 50""")
        assertEquals("src/App.kt", partial["path"]?.jsonPrimitive?.content)
        assertEquals(50, partial["limit"]?.jsonPrimitive?.int)

        // Nested incomplete JSON and dangling keys/literals must preserve outer fields
        val nestedPartial = parseStreamingJson("""{"outer": {"a": 1, "inner":""")
        assertEquals(1, (nestedPartial["outer"] as? JsonObject)?.get("a")?.jsonPrimitive?.int)
        val danglingKey = parseStreamingJson("""{"path": "a.kt", "unfinish""")
        assertEquals("a.kt", danglingKey["path"]?.jsonPrimitive?.content)
        val partialLiteral = parseStreamingJson("""{"path": "a.kt", "ok": tr""")
        assertEquals("a.kt", partialLiteral["path"]?.jsonPrimitive?.content)

        val tool = Tool(
            name = "read",
            description = "Read file",
            parameters = schemaObject {
                required("path", schemaString())
                optional("limit", schemaInteger(minimum = 1))
            },
        )
        val coerced = validateToolArguments(
            tool,
            ToolCall("call_1", "read", PikAiJson.parseToJsonElement("""{"path":"a.kt","limit":"25"}""") as JsonObject),
        )
        assertEquals(25, coerced["limit"]?.jsonPrimitive?.int)

        assertFailsWith<IllegalArgumentException> {
            validateToolArguments(tool, ToolCall("call_2", "read", JsonObject(emptyMap())))
        }
    }

    @Test
    fun detectsContextOverflowPatternsAndSilentOverflow() {
        val anthropicErr = AssistantMessage(
            api = KnownApi.ANTHROPIC_MESSAGES,
            provider = KnownProvider.ANTHROPIC,
            model = "claude-sonnet-4-5",
            stopReason = StopReason.ERROR,
            errorMessage = "prompt is too long: 213462 tokens > 200000 maximum",
        )
        assertTrue(isContextOverflow(anthropicErr))

        val rateLimit = anthropicErr.copy(errorMessage = "rate limit: too many tokens per minute")
        assertFalse(isContextOverflow(rateLimit))

        val silent = AssistantMessage(
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = "zai",
            model = "glm",
            stopReason = StopReason.STOP,
            usage = Usage(input = 130_000, output = 10),
        )
        assertTrue(isContextOverflow(silent, contextWindow = 128_000))
    }

    @Test
    fun calculatesCostAndFormatsUuidV7AndFlexibleUserMessage() {
        val model = Model(
            id = "m",
            name = "m",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OPENAI,
            baseUrl = "https://example.com",
            cost = ModelCost(input = 2.0, output = 8.0, cacheRead = 0.5, cacheWrite = 1.0),
        )
        val cost = calculateCost(model, Usage(input = 1_000_000, output = 500_000, cacheRead = 2_000_000))
        assertEquals(2.0, cost.input)
        assertEquals(4.0, cost.output)
        assertEquals(1.0, cost.cacheRead)
        assertEquals(7.0, cost.total)

        val id = uuidv7()
        assertEquals(36, id.length)
        assertEquals('7', id[14])

        // Deserialize TS string-content user message
        val decoded = PikAiJson.decodeFromString(
            dev.pik.ai.model.Message.serializer(),
            """{"role":"user","content":"hello from ts","timestamp":123}""",
        ) as UserMessage
        assertEquals("hello from ts", (decoded.content.first() as TextContent).text)
        assertNotNull(PikAiJson.encodeToString<dev.pik.ai.model.Message>(decoded))
    }

    @Test
    fun incrementalStreamingJsonParserHandlesSplitEscapesAndLargePayloadsLinearly() {
        val parser = StreamingJsonParser()
        val payload = """{"path":"src/App.kt","content":"line1\n\u4F60\u597D\\path","count":42,"nested":{"ok":true,"arr":[1,2,3]}}"""
        // Feed 3 characters at a time to split escapes, \uXXXX sequences, keys, and numbers
        var idx = 0
        while (idx < payload.length) {
            val next = minOf(idx + 3, payload.length)
            parser.append(payload.substring(idx, next))
            parser.snapshotObject()
            idx = next
        }
        val finalObj = parser.snapshotObject(force = true)
        assertEquals("src/App.kt", finalObj["path"]?.jsonPrimitive?.content)
        assertEquals("line1\n你好\\path", finalObj["content"]?.jsonPrimitive?.content)
        assertEquals(42, finalObj["count"]?.jsonPrimitive?.int)
        assertEquals("true", (finalObj["nested"] as JsonObject)["ok"]?.jsonPrimitive?.content)

        // Large 200KB tool-call stream completes in linear time with copy-credit throttling
        val bigParser = StreamingJsonParser()
        bigParser.append("""{"path":"big.txt","content":"""")
        val chunk = "abcdefghij".repeat(100) // 1000 chars per delta
        repeat(200) {
            bigParser.append(chunk)
            bigParser.snapshotObject()
        }
        bigParser.append(""""}""")
        val bigFinal = bigParser.snapshotObject(force = true)
        assertEquals("big.txt", bigFinal["path"]?.jsonPrimitive?.content)
        assertEquals(200_000, bigFinal["content"]?.jsonPrimitive?.content?.length)
    }

    @Test
    fun sseDecoderEnforcesMaxEventBytesIncrementally() {
        val decoder = SseDecoder(maxEventBytes = 64)
        assertFailsWith<SseEventTooLargeException> {
            decoder.pushText("data: " + "x".repeat(200) + "\n\n")
        }
        // Decoder resets cleanly and continues decoding valid events afterward
        val ok = decoder.pushText("data: small\n\n")
        assertEquals(1, ok.size)
        assertEquals("small", ok[0].data)
    }
}
