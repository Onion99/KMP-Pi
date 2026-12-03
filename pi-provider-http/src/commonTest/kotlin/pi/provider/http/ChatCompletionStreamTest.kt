package pi.provider.http

import io.ktor.utils.io.ByteReadChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.ModelFailure
import pi.ai.StopReason
import pi.ai.Usage

class ChatCompletionStreamTest {
    @Test
    fun requiresFinishReasonEvenAtDoneOrCleanEof() = runTest {
        val text = """data: {"choices":[{"delta":{"content":"part"}}]}""" + "\n\n"
        for (suffix in listOf("", "data: [DONE]\n\n")) {
            val failure = assertFailsWith<ChatCompletionFailure> { read(text + suffix) }
            assertEquals(ModelFailure.MissingTerminal, failure.failure)
        }
    }

    @Test
    fun acceptsDelimitedEofAndPreservesUnknownUsage() = runTest {
        val finish = """data: {"choices":[{"delta":{"refusal":"无法回答"},"finish_reason":"stop"}]}""" + "\n\n"
        val withoutUsage = read(finish)
        assertEquals(listOf(ContentBlock.Text("无法回答")), withoutUsage.content)
        assertNull(withoutUsage.usage)

        val usage = """data: {"choices":[],"usage":{"completion_tokens":0}}""" + "\n\n"
        assertEquals(Usage(outputTokens = 0), read(finish + usage).usage)
    }

    @Test
    fun acceptsCrAndCrLfWithoutCountingLineEndingsAgainstTheLimit() = runTest {
        val comment = ":" + "a".repeat(1024 * 1024 - 1)
        val assistant = read(
            "\uFEFF: ready\r\n$comment\r\n" +
                "data: {\"choices\":\r" +
                """data: [{"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\r\r",
        )
        assertEquals(listOf(ContentBlock.Text("ok")), assistant.content)
        assertEquals(StopReason.Stop, assistant.stopReason)
    }

    @Test
    fun reportsTruncatedEventsAndInvalidDeltaTypes() = runTest {
        val finish = """data: {"choices":[{"finish_reason":"stop"}]}""" + "\n\n"
        for (stream in listOf(
            finish + "data: {",
            finish + "data: [DONE]\n",
            finish + """data: {"choices":[{"delta":{"content":"late"}}]}""" + "\n\n",
            """data: {"choices":[{"delta":{"content":["bad"]},"finish_reason":"stop"}]}""" + "\n\n",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":{}}}]}}]}""" + "\n\n",
            """data: {"choices":[{"index":1,"finish_reason":"stop"}]}""" + "\n\n",
        )) {
            val failure = assertFailsWith<ChatCompletionFailure>(stream) { read(stream) }
            assertIs<ModelFailure.InvalidResponse>(failure.failure)
        }
    }

    @Test
    fun rejectsInvalidUtf8AndOversizedFrames() = runTest {
        val malformed = "data: ".encodeToByteArray() + byteArrayOf(0xC3.toByte()) + "\n\n".encodeToByteArray()
        val reader = SseEventReader(ByteReadChannel(malformed))
        assertIs<ModelFailure.InvalidResponse>(assertFailsWith<ChatCompletionFailure> { reader.nextData() }.failure)

        val largeData = "a".repeat(600_000)
        val oversized = SseEventReader(ByteReadChannel("data: $largeData\ndata: $largeData\n\n"))
        assertIs<ModelFailure.InvalidResponse>(assertFailsWith<ChatCompletionFailure> { oversized.nextData() }.failure)
    }

    @Test
    fun validatesToolIdentityAndRecoversInvalidArgumentObjects() = runTest {
        val invalidArguments = """{"index":0,"id":"call","function":{"name":"echo","arguments":"[1]"}}"""
        val invalidLiteral = """{"index":0,"id":"call","function":{"name":"echo","arguments":"{\"value\":bogus}"}}"""
        for (tools in listOf(invalidArguments, invalidLiteral)) {
            val call = assertIs<ContentBlock.ToolCall>(read(toolFrame(tools)).content.single())
            assertEquals("call", call.id)
            assertEquals(JsonObject(emptyMap()), call.arguments)
            assertNotNull(call.argumentsError)
        }

        val duplicateId = """{"index":1,"id":"call","function":{"name":"echo","arguments":"{}"}}"""
        val missingId = """{"index":0,"function":{"name":"echo","arguments":"{}"}}"""
        for (tools in listOf("$invalidArguments,$duplicateId", missingId)) {
            val failure = assertFailsWith<ChatCompletionFailure> { read(toolFrame(tools)) }
            assertIs<ModelFailure.InvalidResponse>(failure.failure)
        }
    }

    @Test
    fun lengthStopKeepsIdentifiableCallsForTruncationFeedback() = runTest {
        val tools = """{"index":0,"id":"call","function":{"name":"echo","arguments":"{"}},{"index":1}"""
        val assistant = read(toolFrame(tools, "length"))
        val call = assertIs<ContentBlock.ToolCall>(assistant.content.single())
        assertEquals("call", call.id)
        assertNotNull(call.argumentsError)
        assertEquals(StopReason.Length, assistant.stopReason)
    }

    @Test
    fun emptyToolMetadataDoesNotReplaceAnEstablishedIdentity() = runTest {
        val start = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"echo","arguments":"{"}}]}}]}""" + "\n\n"
        val continuation = """{"index":0,"id":"","function":{"name":"","arguments":"\"message\":\"ok\"}"}}"""

        val call = assertIs<ContentBlock.ToolCall>(read(start + toolFrame(continuation)).content.single())
        assertEquals("call", call.id)
        assertEquals("echo", call.name)
        assertEquals(JsonObject(mapOf("message" to JsonPrimitive("ok"))), call.arguments)
        assertNull(call.argumentsError)

        val changedId = continuation.replace("\"id\":\"\"", "\"id\":\"other\"")
        val changedName = continuation.replace("\"name\":\"\"", "\"name\":\"other\"")
        for (invalid in listOf(changedId, changedName, continuation)) {
            val prefix = if (invalid == continuation) "" else start
            val failure = assertFailsWith<ChatCompletionFailure> { read(prefix + toolFrame(invalid)) }
            assertIs<ModelFailure.InvalidResponse>(failure.failure)
        }
    }

    private suspend fun read(stream: String) = ChatCompletionStream(supportsTools = true).read(ByteReadChannel(stream)) {}

    private fun toolFrame(calls: String, finishReason: String = "tool_calls"): String =
        """data: {"choices":[{"delta":{"tool_calls":[$calls]},"finish_reason":"$finishReason"}]}""" + "\n\n"
}
