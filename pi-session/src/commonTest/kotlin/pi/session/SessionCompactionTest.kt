package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionCompactionTest {
    private val model = ModelId("fixture", "summarizer")
    private val budget = ContextBudget(70, 10, 0)

    @Test
    fun replansFromThePreviousSummaryAndDropsUsageFromBeforeThatSummary() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val empty = log.snapshot().position
        val old = log.append(empty, "old", 2, Message.User("old".repeat(100)))
        val middleMessage = Message.User("middle")
        val middle = log.append(old, "middle", 3, middleMessage)
        val middleReply = reply("middle reply", 1000)
        log.append(middle, "middle-reply", 4, middleReply)

        val firstPlan = log.planContext(budget, usageAfter = empty)
        assertEquals(1000L, firstPlan.estimate.providerTokens)
        val firstSummary = log.appendCompaction(firstPlan, "first-summary", 5, "First summary", model)
        val firstContext = log.project().messages
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nFirst summary"), middleMessage, middleReply), firstContext)
        val afterFirst = log.planContext(budget, usageAfter = empty)
        assertNull(afterFirst.estimate.providerTokens)
        assertNull(afterFirst.cut)

        val latestMessage = Message.User("latest")
        val latest = log.append(firstSummary, "latest", 6, latestMessage)
        val latestReply = reply("latest reply", 120)
        log.append(latest, "latest-reply", 7, latestReply)
        val secondPlan = log.planContext(budget, usageAfter = empty)
        assertEquals(120L, secondPlan.estimate.providerTokens)
        val secondCut = assertNotNull(secondPlan.cut)
        assertEquals("latest", secondCut.firstKeptEntryId)
        assertEquals(firstContext, secondCut.messagesToSummarize)
        val secondSummary = log.appendCompaction(secondPlan, "second-summary", 8, "Updated summary", model)
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nUpdated summary"), latestMessage, latestReply), log.project().messages)
        assertNull(log.planContext(budget, usageAfter = empty).estimate.providerTokens)

        log.setLeaf(secondSummary, firstSummary.leafId)
        assertEquals(firstContext, log.project().messages)
    }

    @Test
    fun rejectsStalePlansAndInvalidCutsAcrossBranchesAndCompactions() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val empty = log.snapshot().position
        val older = log.append(empty, "old", 2, Message.User("old".repeat(100)))
        val sibling = log.append(older, "sibling", 3, Message.User("sibling"))
        val switched = log.setLeaf(sibling, older.leafId)
        val latest = log.append(switched, "latest", 4, Message.User("latest"))
        val end = log.append(latest, "reply", 5, reply("ok", 80))
        val stalePlan = log.planContext(budget)
        val selected = log.setLeaf(end, end.leafId)
        val complete = storage.bytes
        assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
            log.appendCompaction(stalePlan, "summary", 6, "Stale summary", model)
        }.code)
        assertEquals(selected, log.snapshot().position)

        val plan = log.planContext(budget)
        val cut = assertNotNull(plan.cut)
        for (invalidId in listOf("missing", "sibling", "old", "reply")) {
            val invalidPlan = plan.copy(cut = cut.copy(firstKeptEntryId = invalidId))
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendCompaction(invalidPlan, "summary", 6, "Invalid cut", model)
            }.code)
        }
        assertContentEquals(complete, storage.bytes)
        val compacted = log.appendCompaction(plan, "summary", 6, "Valid cut", model)
        for (alreadyOmitted in listOf("old", "latest", "summary")) {
            val invalidPlan = plan.copy(position = compacted, cut = cut.copy(firstKeptEntryId = alreadyOmitted))
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendCompaction(invalidPlan, "other-summary", 7, "Invalid second cut", model)
            }.code)
        }
        assertEquals(compacted, log.snapshot().position)
    }

    @Test
    fun recoversAPartialSummaryAndReportsInvalidCompleteRecordsWithoutTruncating() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val older = log.append(log.snapshot().position, "old", 2, Message.User("old".repeat(100)))
        val latest = log.append(older, "latest", 3, Message.User("latest"))
        val plan = log.planContext(budget)
        val prefix = log.snapshot()
        val complete = storage.bytes

        storage.failAfterBytes = 11
        assertEquals(Code.IO, assertFailsWith<SessionLogException> {
            log.appendCompaction(plan, "interrupted-summary", 4, "Pending", model)
        }.code)
        assertEquals(prefix, log.snapshot())
        val recovered = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(11L, recovered.discardedTailBytes)
        assertEquals(prefix, recovered.log.snapshot())
        assertContentEquals(complete, storage.bytes)

        val metadata = CompactionMetadata("latest", plan.estimate.contextTokens, model)
        val valid = SessionRecord.Entry(
            latest.seq + 1, "summary", latest.leafId, 4, Kind.COMPACTION, Message.User("Recorded"), compaction = metadata,
        )
        for (entry in listOf(
            valid.copy(compaction = null),
            valid.copy(compaction = metadata.copy(tokensBefore = 0)),
            valid.copy(compaction = metadata.copy(summaryModel = model.copy(id = ""))),
            valid.copy(compaction = metadata.copy(firstKeptEntryId = "old")),
            valid.copy(payload = Message.User(" ")),
            valid.copy(payload = reply("wrong role", 80)),
            valid.copy(kind = Kind.MESSAGE),
        )) {
            val damaged = complete + (Json.encodeToString<SessionRecord>(entry) + "\npartial").encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(4L, corrupt.line)
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }

    private fun reply(text: String, tokens: Long) =
        Message.Assistant(listOf(ContentBlock.Text(text)), StopReason.Stop, Usage(totalTokens = tokens))
}
