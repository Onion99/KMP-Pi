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
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionBranchSummaryTest {
    @Test
    fun closesToolBatchesAndRestoresThemOnlyOnTheOriginalBranch() = runTest {
        val storage = MemorySessionStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        original.appendToolIntent(original.snapshot().position, "intent", 2, Message.Assistant(listOf(call), StopReason.ToolUse))
        storage.bytes += encodeLine(branch(2, "summary", "intent"))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val projection = log.project()
        assertEquals(3, projection.messages.size)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages[1]).failure?.kind)
        assertTrue(assertIs<Message.User>(projection.messages.last()).text.contains("<summary>\nEarlier work</summary>"))
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), projection.unconfirmedToolCalls)
        val summaryPosition = log.snapshot().position
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolResult(summaryPosition, "late", 4, "intent", Message.ToolResult("call", "read", emptyList()))
        }.code)
        val selected = log.setLeaf(summaryPosition, "intent")
        val result = log.appendToolResult(selected, "result", 4, "intent", Message.ToolResult("call", "read", emptyList()))
        assertTrue(log.project().unconfirmedToolCalls.isEmpty())
        log.setLeaf(result, "summary")
        assertEquals(projection, log.project())
    }

    @Test
    fun plansAndCompactsRealUserTurnsWhileKeepingBranchSummariesInTheSummaryInput() = runTest {
        val storage = MemorySessionStorage()
        SessionLog.create(storage, "session", "workspace", 1)
        storage.bytes += encodeLine(branch(1, "summary", null).copy(payload = Message.User("Large context ".repeat(100))))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val first = log.append(log.snapshot().position, "first", 3, Message.User("First".repeat(80)))
        val budget = ContextBudget(70, 10, 0)
        val one = log.planContext(budget)
        assertTrue(one.estimate.exceedsInputLimit)
        assertNull(one.cut)
        val forged = one.copy(cut = CompactionCut("first", emptyList(), emptyList()))
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendCompaction(forged, "invalid", 4, "Invalid cut", ModelId("fixture", "summary"))
        }.code)
        log.append(first, "second", 5, Message.User("Second"))
        val plan = log.planContext(budget)
        val cut = assertNotNull(plan.cut)
        assertEquals("second", cut.firstKeptEntryId)
        assertTrue(assertIs<Message.User>(cut.messagesToSummarize.first()).text.contains("Large context"))
        log.appendCompaction(plan, "compacted", 6, "Updated", ModelId("fixture", "summary"))
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nUpdated"), Message.User("Second")), reopened.project().messages)
    }

    @Test
    fun rejectsInvalidSummaryRecordsWithoutLosingThePrefixOrDamagedBytes() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val prefix = log.snapshot()
        val complete = storage.bytes
        val valid = branch(1, "summary", null)
        for (record in listOf(
            valid.copy(payload = Message.User(" ")),
            valid.copy(payload = Message.System("Wrong role")),
            valid.copy(branchSummary = null),
            valid.copy(branchSummary = BranchSummaryMetadata(" ")),
            valid.copy(kind = Kind.MESSAGE),
            valid.copy(compaction = CompactionMetadata("summary", 0, source = CompactionSource.PI_V3)),
        )) {
            val damaged = complete + encodeLine(record) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(2L, corrupt.line)
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }

    private fun branch(seq: Long, id: String, parent: String?) = SessionRecord.Entry(
        seq, id, parent, 3, Kind.BRANCH_SUMMARY, Message.User("Earlier work"),
        branchSummary = BranchSummaryMetadata("omitted-origin"),
    )
}
