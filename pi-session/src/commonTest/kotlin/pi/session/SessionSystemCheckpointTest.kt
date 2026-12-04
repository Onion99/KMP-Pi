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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionSystemCheckpointTest {
    @Test
    fun replacesEarlierInstructionsAndRestoresThePromptOnEachBranch() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val original = Message.System("Original instructions")
        val root = log.append(log.snapshot().position, "original", 2, original)
        val user = Message.User("Continue")
        val question = log.append(root, "question", 3, user)
        val current = Message.System("Replacement instructions")
        val checkpoint = log.appendSystemCheckpoint(question, "checkpoint", 4, current)
        val addition = Message.System("Additional instructions")
        val added = log.append(checkpoint, "addition", 5, addition)
        val cleared = log.appendSystemCheckpoint(added, "cleared", 6, Message.System(""))
        assertEquals(listOf(user), log.project().messages)

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val selected = reopened.setLeaf(cleared, "addition")
        assertEquals(listOf(current, user, addition), reopened.project().messages)
        val previous = reopened.setLeaf(selected, "question")
        assertEquals(listOf(original, user), reopened.project().messages)
        reopened.setLeaf(previous, "cleared")
        assertEquals(listOf(user), reopened.project().messages)
        assertEquals(5, reopened.snapshot().entries.size)
    }

    @Test
    fun keepsAcceptedToolCallsOpenAcrossCheckpointsAndLeafChanges() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val first = ContentBlock.ToolCall("first", "read", JsonObject(emptyMap()))
        val second = first.copy(id = "second")
        val assistant = Message.Assistant(listOf(first, second), StopReason.ToolUse)
        val intent = log.appendToolIntent(log.snapshot().position, "intent", 2, assistant)
        val held = log.append(intent, "old-instructions", 3, Message.System("Superseded"))
        val system = Message.System("Current instructions")
        val checkpoint = log.appendSystemCheckpoint(held, "checkpoint", 4, system)
        val result = Message.ToolResult(first.id, first.name, listOf(ContentBlock.Text("Known")))
        val complete = log.appendToolResult(checkpoint, "first-result", 5, "intent", result)
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val selected = reopened.setLeaf(complete, "checkpoint")
        val alternate = result.copy(toolCallId = second.id)
        reopened.appendToolResult(selected, "second-result", 6, "intent", alternate)
        val projected = reopened.project()
        assertEquals(listOf(system, assistant, alternate), projected.messages.take(3))
        assertEquals(first.id, assertIs<Message.ToolResult>(projected.messages.last()).toolCallId)
        assertEquals(listOf(UnconfirmedToolCall("intent", first)), projected.unconfirmedToolCalls)
    }

    @Test
    fun resetsMeasuredUsageAndKeepsTheCheckpointThroughCompaction() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val start = log.snapshot().position
        val original = log.append(start, "original", 2, Message.System("Old policy"))
        val old = log.append(original, "old", 3, Message.User("old".repeat(100)))
        val recentUser = Message.User("Recent turn")
        val recent = log.append(old, "recent", 4, recentUser)
        val reply = Message.Assistant(listOf(ContentBlock.Text("Answer")), StopReason.Stop, Usage(totalTokens = 1000))
        val answer = log.append(recent, "answer", 5, reply)
        val budget = ContextBudget(70, 10, 0)
        assertEquals(1000L, log.planContext(budget, usageAfter = start).estimate.providerTokens)
        val system = Message.System("Current policy")
        val checkpoint = log.appendSystemCheckpoint(answer, "checkpoint", 6, system)
        val plan = log.planContext(budget, usageAfter = start)
        assertNull(plan.estimate.providerTokens)
        assertEquals("recent", assertNotNull(plan.cut).firstKeptEntryId)
        assertEquals(listOf(system, recentUser, reply), plan.cut.retainedMessages)

        val compacted = log.appendCompaction(plan, "summary", 7, "Earlier work", ModelId("fixture", "summary"))
        val expected = listOf(system, Message.User("Summary of earlier conversation\n\nEarlier work"), recentUser, reply)
        assertEquals(expected, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project().messages)
        val next = log.append(compacted, "new-reply", 8, reply.copy(usage = Usage(totalTokens = 200)))
        assertEquals(200L, log.planContext(budget, usageAfter = start).estimate.providerTokens)
        val replacement = Message.System("Policy after compaction")
        val replaced = log.appendSystemCheckpoint(next, "replacement", 9, replacement)
        assertEquals(listOf(replacement) + expected.drop(1) + reply.copy(usage = Usage(totalTokens = 200)), log.project().messages)
        assertNull(log.planContext(budget, usageAfter = start).estimate.providerTokens)
        log.setLeaf(replaced, checkpoint.leafId)
        assertNull(log.planContext(budget, usageAfter = start).estimate.providerTokens)
    }

    @Test
    fun preservesInvalidCheckpointsAndRepairsOnlyAnIncompleteTail() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val position = log.appendSystemCheckpoint(log.snapshot().position, "kept", 2, Message.System("Kept"))
        val prefix = log.snapshot()
        val complete = storage.bytes
        val invalid = SessionRecord.Entry(2, "invalid", "kept", 3, Kind.SYSTEM_CHECKPOINT, Message.User("Wrong role"))
        val damaged = complete + (Json.encodeToString<SessionRecord>(invalid) + "\npartial").encodeToByteArray()
        storage.bytes = damaged
        val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
        assertEquals(3L, corrupt.line)
        assertEquals(prefix, corrupt.validPrefix)
        assertTrue(corrupt.reason.contains("system message"))
        assertContentEquals(damaged, storage.bytes)

        storage.bytes = complete
        storage.failAfterBytes = 11
        assertEquals(Code.IO, assertFailsWith<SessionLogException> {
            log.appendSystemCheckpoint(position, "partial", 3, Message.System("Uncertain"))
        }.code)
        assertEquals(prefix, log.snapshot())
        val recovered = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(11L, recovered.discardedTailBytes)
        assertEquals(listOf(Message.System("Kept")), recovered.log.project().messages)
        assertContentEquals(complete, storage.bytes)
    }

    @Test
    fun commitsACheckpointWhenCancelledDuringSyncAndRejectsCancellationBeforeWriting() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val start = log.snapshot().position
        val entering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        storage.beforeAction = {
            entering.complete(Unit)
            release.await()
        }
        val writing = launch { log.appendSystemCheckpoint(start, "checkpoint", 2, Message.System("Committed")) }
        entering.await()
        try {
            assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
                log.appendSystemCheckpoint(start, "competing", 3, Message.System("Competing"))
            }.code)
            writing.cancel()
        } finally {
            release.complete(Unit)
        }
        writing.join()
        assertTrue(writing.isCancelled)
        val committed = log.snapshot()
        assertEquals(SessionPosition(1, "checkpoint"), committed.position)
        assertEquals(committed, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())

        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            log.appendSystemCheckpoint(committed.position, "discarded", 4, Message.System("Discarded"))
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(committed, log.snapshot())
    }
}
