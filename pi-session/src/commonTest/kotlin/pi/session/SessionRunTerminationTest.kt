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
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionRunTerminationTest {
    @Test
    fun restoresAllOutcomesAndPendingInputsWithoutAddingMessagesOrTurns() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val baseline = log.snapshot().position
        val reply = Message.Assistant(listOf(ContentBlock.Text("Answer")), StopReason.Stop, Usage(totalTokens = 100))
        for ((index, outcome) in RunOutcome.entries.withIndex()) {
            val start = "start-$index"
            // IDs restart in a new process; the entry ID, not this local number, identifies the run.
            log.appendRunStart(log.snapshot().position, start, 2, Message.User("Question"), 1)
            log.append(log.snapshot().position, "reply-$index", 3, reply)
            val pending = mutableListOf(Message.User("Pending 字🙂"))
            val termination = RunEndMetadata(
                start, outcome, 1,
                modelFailure = if (outcome == RunOutcome.MODEL_ERROR) ModelFailure.Stream("Unavailable") else null,
                internalError = if (outcome == RunOutcome.INTERNAL_ERROR) "Internal failure" else null,
                pendingFollowUp = pending,
            )
            log.appendRunEnd(log.snapshot().position, "end-$index", 4, termination)
            pending.clear()
            assertEquals(listOf(Message.User("Pending 字🙂")), log.project().runDiagnostics.last().termination?.pendingFollowUp)
        }
        val projection = log.project()
        assertEquals(RunOutcome.entries, projection.runDiagnostics.map { it.termination?.outcome })
        assertEquals(List(6) { listOf(Message.User("Question"), reply) }.flatten(), projection.messages)
        assertEquals(100L, log.planContext(ContextBudget(1000, 0, 0), usageAfter = baseline).estimate.providerTokens)
        assertEquals(projection, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
        log.appendRunStart(log.snapshot().position, "success", 5, Message.User("Only this turn"), 2)
        log.appendRunEnd(log.snapshot().position, "success-end", 6, RunEndMetadata("success", RunOutcome.COMPLETED, 1))
        assertEquals(6, log.project().runDiagnostics.size)
    }

    @Test
    fun diagnosesMissingEndsOnTheFullBranchAcrossCompactionEditsAndLeafSelection() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.append(log.snapshot().position, "legacy", 2, Message.User("Legacy logs have no lifecycle marker"))
        assertTrue(log.project().runDiagnostics.isEmpty())
        log.appendRunStart(log.snapshot().position, "interrupted", 3, Message.User("Old ".repeat(200)), 1)
        log.appendRunStart(log.snapshot().position, "recent", 4, Message.User("Recent"), 1)
        log.appendRunEnd(log.snapshot().position, "end", 5, RunEndMetadata("recent", RunOutcome.CANCELLED, 1))
        val plan = log.planContext(ContextBudget(80, 10, 0))
        assertEquals("recent", assertNotNull(plan.cut).firstKeptEntryId)
        log.appendCompaction(plan, "summary", 6, "Earlier work", ModelId("fixture", "summary"))
        log.appendContextEdit(log.snapshot().position, "edit", 7, "recent", "Edited")
        val runs = log.project().runDiagnostics
        assertEquals(listOf("interrupted", "recent"), runs.map { it.startEntryId })
        assertNull(runs.first().termination)
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nEarlier work"), Message.User("Edited")), log.project().messages)
        log.setLeaf(log.snapshot().position, "recent")
        assertTrue(log.project().runDiagnostics.all { it.termination == null })
        log.setLeaf(log.snapshot().position, "legacy")
        assertTrue(log.project().runDiagnostics.isEmpty())
        log.setLeaf(log.snapshot().position, "edit")
        assertEquals(runs, log.project().runDiagnostics)
        log.setLeaf(log.snapshot().position, null)
        assertTrue(log.project().runDiagnostics.isEmpty())
    }

    @Test
    fun terminationDiagnosticsAreTransparentToToolIntentAndDoNotConfirmUnknownResults() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        log.appendRunStart(log.snapshot().position, "start", 2, Message.User("Run"), 1)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        log.appendToolIntent(log.snapshot().position, "intent", 3, Message.Assistant(listOf(call), StopReason.ToolUse))
        log.appendRunEnd(log.snapshot().position, "end", 4, RunEndMetadata("start", RunOutcome.CANCELLED, 1))
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), log.project().unconfirmedToolCalls)
        log.setLeaf(log.snapshot().position, "intent")
        log.setLeaf(log.snapshot().position, "end")
        log.appendToolResult(log.snapshot().position, "known", 5, "intent", Message.ToolResult("call", "read", emptyList()))
        assertTrue(log.project().unconfirmedToolCalls.isEmpty())
    }

    @Test
    fun rejectsInvalidMarkersAndEndsAndPreservesCompleteBadRecordsAndTheValidPrefix() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendRunStart(log.snapshot().position, "bad", 2, Message.User("Invalid"), 0)
        }.code)
        log.appendRunStart(log.snapshot().position, "start", 2, Message.User("Start"), 1)
        val before = log.snapshot()
        val bytes = storage.bytes.copyOf()
        val valid = RunEndMetadata("start", RunOutcome.CANCELLED, 1)
        for (invalid in listOf(
            valid.copy(startEntryId = "missing"), valid.copy(turns = 0),
            valid.copy(outcome = RunOutcome.MODEL_ERROR), valid.copy(outcome = RunOutcome.INTERNAL_ERROR),
            valid.copy(modelFailure = ModelFailure.MissingTerminal), valid.copy(internalError = "Unexpected"),
            valid.copy(pendingSteering = listOf(Message.User("\uD800"))),
        )) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendRunEnd(before.position, "bad", 3, invalid)
            }.code)
            assertEquals(before, log.snapshot())
            assertContentEquals(bytes, storage.bytes)
        }
        val entry = SessionRecord.Entry(2, "bad", "start", 3, Kind.RUN_END, Message.User(""), runEnd = valid)
        for (bad in listOf(
            entry.copy(runEnd = null), entry.copy(payload = Message.User("Not empty")), entry.copy(kind = Kind.MESSAGE),
            entry.copy(runStart = RunStartMetadata(1)),
        )) {
            val damaged = bytes + encodeLine(bad) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(3, corrupt.line)
            assertEquals(before, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
        storage.bytes = bytes
        log.appendRunEnd(before.position, "end", 3, valid)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendRunEnd(log.snapshot().position, "duplicate", 4, valid)
        }.code)
        log.setLeaf(log.snapshot().position, null)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendRunEnd(log.snapshot().position, "wrong-branch", 5, valid)
        }.code)
    }

    @Test
    fun repairsAHalfWrittenEndAndLeavesTheRunOutcomeUnknown() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.appendRunStart(log.snapshot().position, "start", 2, Message.User("Start"), 1)
        val bytes = storage.bytes.copyOf()
        storage.failAfterBytes = 11
        assertEquals(Code.IO, assertFailsWith<SessionLogException> {
            log.appendRunEnd(log.snapshot().position, "end", 3, RunEndMetadata("start", RunOutcome.CANCELLED, 1))
        }.code)
        val repaired = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(11, repaired.discardedTailBytes)
        assertNull(repaired.log.project().runDiagnostics.single().termination)
        assertContentEquals(bytes, storage.bytes)
    }
}
