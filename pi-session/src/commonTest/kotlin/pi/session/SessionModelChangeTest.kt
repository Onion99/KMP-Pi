package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionModelChangeTest {
    @Test
    fun restoresExplicitSelectionsByParentChainAcrossCompactionEditsAndNewRoots() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.appendModelChange(log.snapshot().position, "first-model", 2, firstModel)
        log.append(log.snapshot().position, "old", 3, Message.User("Old ".repeat(200)))
        log.appendModelChange(log.snapshot().position, "next-model", 4, nextModel)
        log.append(log.snapshot().position, "recent", 5, Message.User("Recent"))
        val plan = log.planContext(ContextBudget(80, 10, 0))
        assertEquals("recent", assertNotNull(plan.cut).firstKeptEntryId)
        assertEquals(listOf(Message.User("Old ".repeat(200))), plan.cut.messagesToSummarize)
        log.appendCompaction(plan, "summary", 6, "Earlier work", ModelId("fixture", "summary-model"))
        log.appendContextEdit(log.snapshot().position, "edit", 7, "recent", "Edited")
        val expected = listOf(Message.User("Summary of earlier conversation\n\nEarlier work"), Message.User("Edited"))
        assertEquals(expected, log.project().messages)
        assertEquals(nextModel, log.project().lastModelChange)
        assertEquals(expected.sumOf { it.estimateTokens() }, log.planContext(ContextBudget(1000, 0, 0)).estimate.contextTokens)

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(log.project(), reopened.project())
        reopened.setLeaf(reopened.snapshot().position, "old")
        assertEquals(firstModel, reopened.project().lastModelChange)
        reopened.appendModelChange(reopened.snapshot().position, "sibling", 8, firstModel.copy(id = "sibling"))
        assertEquals(firstModel.copy(id = "sibling"), reopened.project().lastModelChange)
        reopened.setLeaf(reopened.snapshot().position, "edit")
        assertEquals(nextModel, reopened.project().lastModelChange)
        reopened.setLeaf(reopened.snapshot().position, null)
        reopened.append(reopened.snapshot().position, "new-root", 9, Message.User("New root"))
        assertNull(reopened.project().lastModelChange)
        assertEquals(listOf(Message.User("New root")), reopened.project().messages)
    }

    @Test
    fun modelChangesAreTransparentToIntentAndLegacyToolBatches() = runTest {
        for (legacy in listOf(false, true)) {
            val storage = MemorySessionStorage()
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
            val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
            if (legacy) log.append(log.snapshot().position, "intent", 2, assistant)
            else log.appendToolIntent(log.snapshot().position, "intent", 2, assistant)
            log.appendModelChange(log.snapshot().position, "model", 3, nextModel)
            val unconfirmed = listOf(UnconfirmedToolCall("intent", call))
            assertEquals(unconfirmed, log.project().unconfirmedToolCalls)
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
            reopened.setLeaf(reopened.snapshot().position, "intent")
            reopened.setLeaf(reopened.snapshot().position, "model")
            val result = Message.ToolResult("call", "read", listOf(ContentBlock.Text("Known")), durationMs = 17)
            if (legacy) reopened.append(reopened.snapshot().position, "result", 4, result)
            else reopened.appendToolResult(reopened.snapshot().position, "result", 4, "intent", result)
            assertEquals(listOf(assistant, result), reopened.project().messages)
            assertTrue(reopened.project().unconfirmedToolCalls.isEmpty())
            assertEquals(nextModel, reopened.project().lastModelChange)
        }
    }

    @Test
    fun invalidatesEarlierUsageWithoutCountingASelectionAsAUserTurn() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val start = log.snapshot().position
        val reply = Message.Assistant(listOf(ContentBlock.Text("Answer")), StopReason.Stop, Usage(totalTokens = 1000))
        log.append(log.snapshot().position, "user", 2, Message.User("Only turn"))
        log.append(log.snapshot().position, "answer", 3, reply)
        val budget = ContextBudget(80, 10, 0)
        assertEquals(1000L, log.planContext(budget, usageAfter = start).estimate.providerTokens)
        log.appendModelChange(log.snapshot().position, "model", 4, firstModel)
        assertNull(log.planContext(budget, usageAfter = start).estimate.providerTokens)
        assertNull(log.planContext(budget).cut)
        val forged = log.planContext(budget).copy(cut = CompactionCut("model", emptyList(), emptyList()))
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendCompaction(forged, "invalid-cut", 5, "Invalid", firstModel)
        }.code)
        log.append(log.snapshot().position, "fresh", 6, reply.copy(usage = Usage(totalTokens = 200)))
        assertEquals(200L, log.planContext(budget, usageAfter = start).estimate.providerTokens)
        log.appendModelChange(log.snapshot().position, "reselected", 7, firstModel)
        assertNull(log.planContext(budget, usageAfter = start).estimate.providerTokens)
        log.setLeaf(log.snapshot().position, "answer")
        assertEquals(1000L, log.planContext(budget, usageAfter = start).estimate.providerTokens)
    }

    @Test
    fun rejectsInvalidSelectionsAndPreservesCompleteBadRecords() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.appendModelChange(log.snapshot().position, "model", 2, firstModel)
        val prefix = log.snapshot()
        val bytes = storage.bytes.copyOf()
        for (model in listOf(ModelId(" ", "id"), ModelId("provider", ""))) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendModelChange(prefix.position, "invalid", 3, model)
            }.code)
            assertEquals(prefix, log.snapshot())
            assertContentEquals(bytes, storage.bytes)
        }
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendContextEdit(prefix.position, "invalid-edit", 3, "model", "Replacement")
        }.code)
        val valid = SessionRecord.Entry(2, "invalid", "model", 3, Kind.MODEL_CHANGE, Message.User(""), modelChange = nextModel)
        for (record in listOf(
            valid.copy(modelChange = null), valid.copy(modelChange = ModelId("", "id")),
            valid.copy(payload = Message.User("Must be empty")), valid.copy(payload = Message.System("Wrong role")),
            valid.copy(kind = Kind.MESSAGE), valid.copy(contextEdit = ContextEditMetadata("model")),
            valid.copy(compaction = CompactionMetadata("model", 1, firstModel)),
        )) {
            val damaged = bytes + encodeLine(record) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(3, corrupt.line)
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
        storage.bytes = bytes
        storage.failAfterBytes = 11
        assertEquals(Code.IO, assertFailsWith<SessionLogException> {
            log.appendModelChange(prefix.position, "partial", 4, nextModel)
        }.code)
        val repaired = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(11, repaired.discardedTailBytes)
        assertEquals(firstModel, repaired.log.project().lastModelChange)
        assertContentEquals(bytes, storage.bytes)
    }

    @Test
    fun syncPublishesASelectionDespiteCancellationAndPreCancelledCallsDoNotWrite() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val entering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        storage.beforeAction = {
            entering.complete(Unit)
            release.await()
        }
        val writing = launch { log.appendModelChange(log.snapshot().position, "model", 2, firstModel) }
        entering.await()
        try {
            writing.cancel()
        } finally {
            release.complete(Unit)
        }
        writing.join()
        assertTrue(writing.isCancelled)
        val committed = log.snapshot()
        assertEquals(firstModel, log.project().lastModelChange)
        assertEquals(committed, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            log.appendModelChange(committed.position, "discarded", 3, nextModel)
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(committed, log.snapshot())
    }

    private companion object {
        val firstModel = ModelId("fixture", "first")
        val nextModel = ModelId("other-provider", "next-字🙂")
    }
}
