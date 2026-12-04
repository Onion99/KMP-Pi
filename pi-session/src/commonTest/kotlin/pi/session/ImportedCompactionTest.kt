package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.session.SessionRecord.Kind

class ImportedCompactionTest {
    @Test
    fun restoresUnknownCallsFromTheFullBranchAndAcceptsResultsAfterARetainNoneSummary() = runTest {
        val storage = MemorySessionStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        val call = ContentBlock.ToolCall("call", "read", kotlinx.serialization.json.JsonObject(emptyMap()))
        val intent = original.appendToolIntent(
            original.snapshot().position, "intent", 2, Message.Assistant(listOf(call), StopReason.ToolUse),
        )
        storage.bytes += encodeLine(SessionRecord.Entry(
            2, "summary", "intent", 3, Kind.COMPACTION, Message.User("Earlier work"),
            compaction = CompactionMetadata("summary", 0, source = CompactionSource.PI_V3),
        ))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nEarlier work")), log.project().messages)
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), log.project().unconfirmedToolCalls)
        val summary = log.snapshot().position
        val result = log.appendToolResult(summary, "result", 4, "intent", Message.ToolResult("call", "read", emptyList()))
        assertTrue(log.project().unconfirmedToolCalls.isEmpty())
        assertEquals(1, log.project().messages.size)
        val selected = log.setLeaf(result, intent.leafId)
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), log.project().unconfirmedToolCalls)
        log.setLeaf(selected, summary.leafId)
        assertEquals(1, log.project().messages.size)
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), log.project().unconfirmedToolCalls)
    }

    @Test
    fun rejectsCorruptImportedMetadataAndKeepsNativeValidationStrict() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val user = log.append(log.snapshot().position, "user", 2, Message.User("Question"))
        val sibling = log.append(user, "sibling", 3, Message.User("Sibling"))
        log.setLeaf(sibling, "user")
        val prefix = log.snapshot()
        val complete = storage.bytes
        val imported = CompactionMetadata("summary", 0, source = CompactionSource.PI_V3)
        for (metadata in listOf(
            imported.copy(firstKeptEntryId = "missing"),
            imported.copy(firstKeptEntryId = "sibling"),
            imported.copy(tokensBefore = -1),
            imported.copy(summaryModel = ModelId("fixture", "unrecorded")),
            imported.copy(source = CompactionSource.NATIVE, tokensBefore = 100),
            imported.copy(source = CompactionSource.NATIVE, tokensBefore = 100, summaryModel = ModelId("fixture", "summary")),
            CompactionMetadata("user", 100, ModelId("fixture", "summary"), systemPrompt = Message.System("Invalid native snapshot")),
        )) {
            val record = SessionRecord.Entry(
                prefix.position.seq + 1, "summary", "user", 4, Kind.COMPACTION, Message.User("Summary"), compaction = metadata,
            )
            val damaged = complete + encodeLine(record) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(5L, corrupt.line)
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }
}
