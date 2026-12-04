package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionCustomMessageTest {
    @Test
    fun hiddenEmptyContextClosesToolBatchesAndBranchSelectionRestoresTheOriginalIntent() = runTest {
        val storage = MemorySessionStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        original.appendToolIntent(original.snapshot().position, "intent", 2, Message.Assistant(listOf(call), StopReason.ToolUse))
        storage.bytes += encodeLine(custom(2, "injected", "intent", ""))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val projection = log.project()
        assertEquals(Message.User(""), projection.messages.last())
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages[1]).failure?.kind)
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), projection.unconfirmedToolCalls)
        val injected = log.snapshot().position
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolResult(injected, "late", 4, "intent", Message.ToolResult("call", "read", emptyList()))
        }.code)
        val selected = log.setLeaf(injected, "intent")
        val result = log.appendToolResult(selected, "result", 4, "intent", Message.ToolResult("call", "read", emptyList()))
        assertTrue(log.project().unconfirmedToolCalls.isEmpty())
        log.setLeaf(result, "injected")
        assertEquals(projection, log.project())
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(projection, reopened.project())
        assertEquals(CustomMessageMetadata("fixture", false), reopened.activeLeaf()?.customMessage)
    }

    @Test
    fun requiresEarlierVisibleRealTurnsAfterAnImportedCutAtCustomContext() = runTest {
        val storage = MemorySessionStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        original.append(original.snapshot().position, "old", 1, Message.User("Summarized real turn"))
        storage.bytes += encodeLine(custom(2, "injected", "old", "Injected context ".repeat(100)))
        storage.bytes += encodeLine(SessionRecord.Entry(
            3, "imported", "injected", 3, Kind.COMPACTION, Message.User("Earlier summary"),
            compaction = CompactionMetadata("injected", 0, source = CompactionSource.PI_V3),
        ))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val first = log.append(log.snapshot().position, "first", 4, Message.User("First".repeat(80)))
        val budget = ContextBudget(70, 10, 0)
        val one = log.planContext(budget)
        assertTrue(one.estimate.exceedsInputLimit)
        assertNull(one.cut)
        val before = storage.bytes
        for (id in listOf("first", "injected")) {
            val forged = one.copy(cut = CompactionCut(id, emptyList(), emptyList()))
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendCompaction(forged, "invalid", 5, "Invalid", ModelId("fixture", "summary"))
            }.code)
            assertContentEquals(before, storage.bytes)
        }
        log.append(first, "second", 6, Message.User("Second"))
        val plan = log.planContext(budget)
        val cut = assertNotNull(plan.cut)
        assertEquals("second", cut.firstKeptEntryId)
        assertTrue(cut.messagesToSummarize.contains(Message.User("Injected context ".repeat(100))))
        log.appendCompaction(plan, "native", 7, "Updated", ModelId("fixture", "summary"))
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nUpdated"), Message.User("Second")), reopened.project().messages)
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun rejectsMalformedCustomMetadataAndDetailsWithoutLosingDamagedBytes() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val prefix = log.snapshot()
        val complete = storage.bytes
        val valid = custom(1, "injected", null, "Context")
        for (record in listOf(
            valid.copy(payload = Message.System("Wrong role")),
            valid.copy(customMessage = null),
            valid.copy(customMessage = CustomMessageMetadata(" ", true)),
            valid.copy(kind = Kind.MESSAGE),
            valid.copy(intentId = "intent"),
            valid.copy(branchSummary = BranchSummaryMetadata("root")),
            valid.copy(compaction = CompactionMetadata("injected", 0, source = CompactionSource.PI_V3)),
        )) {
            val damaged = complete + encodeLine(record) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(2L, corrupt.line)
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
        val badDetails = valid.copy(customMessage = CustomMessageMetadata("fixture", false, JsonUnquotedLiteral("invalid")))
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> { encodeLine(badDetails) }.code)
        val damaged = complete + (Json.encodeToString<SessionRecord>(badDetails) + "\npartial").encodeToByteArray()
        storage.bytes = damaged
        val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
        assertEquals(prefix, corrupt.validPrefix)
        assertContentEquals(damaged, storage.bytes)
        storage.bytes = complete + encodeLine(valid.copy(customMessage = CustomMessageMetadata("fixture", true, JsonPrimitive(17))))
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(JsonPrimitive(17), reopened.activeLeaf()?.customMessage?.details)
        assertEquals(listOf(Message.User("Context")), reopened.project().messages)
    }

    private fun custom(seq: Long, id: String, parent: String?, text: String) = SessionRecord.Entry(
        seq, id, parent, 3, Kind.CUSTOM_MESSAGE, Message.User(text),
        customMessage = CustomMessageMetadata("fixture", false),
    )
}
