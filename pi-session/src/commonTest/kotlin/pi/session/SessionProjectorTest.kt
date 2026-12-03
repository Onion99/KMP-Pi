package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelFailure
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionLogException.Code

class SessionProjectorTest {
    @Test
    fun projectsPersistedResultsAndClosesMissingCallsBeforeTheNextUserMessage() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val user = Message.User("Inspect both files")
        val prompt = log.append(log.snapshot().position, "user", 2, user)
        val first = call("first")
        val second = call("second")
        val third = call("third")
        val assistant = Message.Assistant(listOf(ContentBlock.Text("Checking"), first, second, third), StopReason.ToolUse)
        val intent = log.appendToolIntent(prompt, "intent", 3, assistant)
        val system = Message.System("Use a short summary")
        val held = log.append(intent, "system", 4, system)
        val recorded = result(second, "access denied").copy(
            failure = ToolFailure(ToolFailure.Kind.EXECUTION, "access denied"),
            durationMs = 7,
        )
        val partial = log.appendToolResult(held, "confirmed", 5, "intent", recorded)
        val nextUser = Message.User("Continue")
        val end = log.append(partial, "new-user", 6, nextUser)
        val original = storage.bytes

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val snapshot = reopened.snapshot()
        val projected = SessionProjector.project(snapshot)
        assertEquals(listOf(user, assistant, recorded), projected.messages.take(3))
        assertUnknown(first, projected.messages[3])
        assertUnknown(third, projected.messages[4])
        assertEquals(listOf(system, nextUser), projected.messages.drop(5))
        assertEquals(
            listOf(UnconfirmedToolCall("intent", first), UnconfirmedToolCall("intent", third)),
            projected.unconfirmedToolCalls,
        )
        assertEquals(projected, SessionProjector.project(snapshot))
        assertEquals(end, snapshot.position)
        assertEquals(snapshot, reopened.snapshot())
        assertContentEquals(original, storage.bytes)
    }

    @Test
    fun restoresPendingCallsAtTheSelectedLeafAndKeepsReusedCallIdsScopedToTheirIntent() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val repeated = call("reused")
        val other = call("other")
        val assistant = Message.Assistant(listOf(repeated, other), StopReason.ToolUse)
        val intent = log.appendToolIntent(log.snapshot().position, "intent", 2, assistant)
        val first = result(repeated, "first")
        val firstResult = log.appendToolResult(intent, "first", 3, "intent", first)
        val system = Message.System("Keep both outputs")
        val held = log.append(firstResult, "system", 4, system)
        val original = result(other, "original")
        val end = log.appendToolResult(held, "completed", 5, "intent", original)
        val partial = log.setLeaf(end, "system")

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val projection = SessionProjector.project(reopened.snapshot())
        assertEquals(listOf(UnconfirmedToolCall("intent", other)), projection.unconfirmedToolCalls)
        assertEquals(first, projection.messages[1])
        assertUnknown(other, projection.messages[2])
        assertEquals(system, projection.messages.last())
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            reopened.appendToolResult(partial, "duplicate", 6, "intent", first)
        }.code)
        val alternate = result(other, "alternate")
        val fork = reopened.appendToolResult(partial, "forked-result", 6, "intent", alternate)
        assertEquals(
            SessionProjection(listOf(assistant, first, alternate, system), emptyList()),
            SessionProjector.project(reopened.snapshot()),
        )

        val restored = reopened.setLeaf(fork, "completed")
        assertEquals(
            SessionProjection(listOf(assistant, first, original, system), emptyList()),
            SessionProjector.project(reopened.snapshot()),
        )
        val start = reopened.setLeaf(restored, "intent")
        val nextAssistant = Message.Assistant(listOf(repeated), StopReason.ToolUse)
        val next = reopened.appendToolIntent(start, "new-intent", 7, nextAssistant)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            reopened.appendToolResult(next, "stale-result", 8, "intent", first)
        }.code)
        val latest = result(repeated, "new result")
        reopened.appendToolResult(next, "new-result", 8, "new-intent", latest)
        val saved = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        val projected = SessionProjector.project(saved)
        assertEquals(
            listOf(UnconfirmedToolCall("intent", repeated), UnconfirmedToolCall("intent", other)),
            projected.unconfirmedToolCalls,
        )
        assertEquals(assistant, projected.messages.first())
        assertUnknown(repeated, projected.messages[1])
        assertUnknown(other, projected.messages[2])
        assertEquals(listOf(nextAssistant, latest), projected.messages.drop(3))
    }

    @Test
    fun readsLegacySchemaOneAndIgnoresUnrelatedOrDuplicateResults() = runTest {
        val storage = MemorySessionStorage().apply {
            bytes = """
                {"type":"header","schemaVersion":1,"sessionId":"old","workspaceId":"workspace","createdAtMs":1}
                {"type":"entry","seq":1,"id":"assistant","parentId":null,"timestampMs":2,"kind":"message","payload":{"type":"assistant","content":[{"type":"toolCall","id":"old","name":"read","arguments":{}}],"stopReason":{"type":"toolUse"}}}
                {"type":"entry","seq":2,"id":"result","parentId":"assistant","timestampMs":3,"kind":"message","payload":{"type":"toolResult","toolCallId":"old","toolName":"read","content":[{"text":"persisted"}]}}
            """.trimIndent().plus('\n').encodeToByteArray()
        }
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val legacy = call("old")
        val assistant = Message.Assistant(listOf(legacy), StopReason.ToolUse)
        val original = result(legacy, "persisted")
        val position = reopened.snapshot().position
        val duplicate = reopened.append(position, "duplicate", 4, result(legacy, "duplicate"))
        val orphan = reopened.append(duplicate, "orphan", 5, result(call("orphan"), "orphan"))
        val unresolved = call("unresolved")
        val malformed = Message.Assistant(
            listOf(unresolved, unresolved.copy(name = "duplicate"), call(" "), call("nameless").copy(name = "")),
            StopReason.ToolUse,
        )
        val pending = reopened.append(orphan, "pending", 6, malformed)
        val wrong = reopened.append(pending, "wrong-name", 7, result(unresolved, "unrelated").copy(toolName = "other"))
        val aborted = reopened.append(wrong, "aborted", 8, Message.Assistant(listOf(unresolved), StopReason.Aborted))
        val late = reopened.append(aborted, "late", 9, result(unresolved, "late"))
        val error = StopReason.Error(ModelFailure.Provider("error"))
        val failed = reopened.append(late, "failed", 10, Message.Assistant(listOf(call("failed")), error))
        val limited = call("limited")
        val truncated = Message.Assistant(listOf(limited), StopReason.Length)
        reopened.append(failed, "truncated", 11, truncated)

        val beforeUpgrade = SessionProjector.project(reopened.snapshot())
        assertEquals(
            listOf(assistant, original, malformed.copy(content = listOf(unresolved))),
            beforeUpgrade.messages.take(3),
        )
        assertUnknown(unresolved, beforeUpgrade.messages[3])
        assertEquals(truncated, beforeUpgrade.messages[4])
        val truncatedFeedback = assertIs<Message.ToolResult>(beforeUpgrade.messages[5])
        assertEquals(limited.id, truncatedFeedback.toolCallId)
        assertEquals(ToolFailure.Kind.TRUNCATED_ARGUMENTS, truncatedFeedback.failure?.kind)
        assertEquals(listOf(UnconfirmedToolCall("pending", unresolved)), beforeUpgrade.unconfirmedToolCalls)
        assertEquals(6, beforeUpgrade.messages.size)

        val newAssistant = Message.Assistant(listOf(legacy), StopReason.ToolUse)
        val intent = reopened.appendToolIntent(reopened.snapshot().position, "typed", 12, newAssistant)
        val outcome = result(legacy, "typed result")
        reopened.appendToolResult(intent, "typed-result", 13, "typed", outcome)
        val saved = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        assertEquals(1, saved.header.schemaVersion)
        assertEquals(
            beforeUpgrade.copy(messages = beforeUpgrade.messages + listOf(newAssistant, outcome)),
            SessionProjector.project(saved),
        )
    }

    private fun call(id: String) = ContentBlock.ToolCall(id, "read", JsonObject(emptyMap()))

    private fun result(call: ContentBlock.ToolCall, text: String) =
        Message.ToolResult(call.id, call.name, listOf(ContentBlock.Text(text)))

    private fun assertUnknown(call: ContentBlock.ToolCall, message: Message) {
        val result = assertIs<Message.ToolResult>(message)
        assertEquals(call.id, result.toolCallId)
        assertEquals(call.name, result.toolName)
        assertNull(result.durationMs)
        val failure = assertIs<ToolFailure>(result.failure)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, failure.kind)
        assertEquals(listOf(ContentBlock.Text(failure.message)), result.content)
        assertTrue("outcome is unknown" in failure.message)
    }
}
