package pi.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ModelContractTest {
    @Test
    fun requestRoundTripPreservesRolesOrderedContentAndToolIds() {
        val arguments = buildJsonObject { put("value", "测试") }
        val failure = ToolFailure(ToolFailure.Kind.EXECUTION, "unavailable")
        val request = ModelRequest(
            ModelId("scripted", "test-model"),
            listOf(
                Message.System("instructions"),
                Message.User("run the tool"),
                Message.Assistant(
                    listOf(
                        ContentBlock.Thinking("choose the tool"),
                        ContentBlock.Text("calling"),
                        ContentBlock.ToolCall("call-a", "echo", arguments),
                    ),
                    StopReason.ToolUse,
                ),
                Message.ToolResult("call-a", "echo", listOf(ContentBlock.Text("unavailable")), arguments, failure),
            ),
            listOf(ToolDefinition("echo", "Echo a value", buildJsonObject { put("type", "object") })),
        )

        val decoded = Json.decodeFromString<ModelRequest>(Json.encodeToString(request))

        assertEquals(request, decoded)
        assertEquals(Message.Role.entries, decoded.messages.map(Message::role))
    }

    @Test
    fun eventsDistinguishUnknownUsageFromZeroAndPreserveTypedErrors() {
        val events = listOf<ModelEvent>(
            ModelEvent.ThinkingDelta(0, "idea"),
            ModelEvent.TextDelta(1, "answer"),
            ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Stop, Usage(outputTokens = 0))),
            ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(ModelFailure.MissingTerminal))),
        )

        val decoded = Json.decodeFromString<List<ModelEvent>>(Json.encodeToString(events))

        assertEquals(events, decoded)
        val usage = assertNotNull((decoded[2] as ModelEvent.Finished).message.usage)
        assertEquals(0L, usage.outputTokens)
        assertNull(usage.inputTokens)
        assertNull((decoded[3] as ModelEvent.Finished).message.usage)
    }

    @Test
    fun toolResultRoundTripsDurationAndAcceptsHistoryWithoutIt() {
        val legacy = """{"type":"toolResult","toolCallId":"call-a","toolName":"echo","content":[{"text":"ok"}]}"""
        val decoded = Json.decodeFromString<Message>(legacy)
        val expected = Message.ToolResult("call-a", "echo", listOf(ContentBlock.Text("ok")))
        assertEquals(expected, decoded)

        val measured: Message = expected.copy(durationMs = 0)
        assertEquals(measured, Json.decodeFromString<Message>(Json.encodeToString(measured)))
    }
}
