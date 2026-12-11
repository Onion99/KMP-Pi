package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolDefinition
import pi.ai.ToolFailure
import pi.ai.Usage

class ContextCompactorTest {
    @Test
    fun cutsAtAUserAndPreservesBatchesAndSystemMessagesEvenWithAnOversizedLatestTurn() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val system = Message.System("Present findings in order")
        val root = log.append(log.snapshot().position, "system", 2, system)
        val oldUser = Message.User("Check the early batch")
        val old = log.append(root, "old-user", 3, oldUser)
        val repeated = call("reused")
        val unresolved = call("missing")
        val earlyAssistant = Message.Assistant(listOf(repeated, unresolved), StopReason.ToolUse)
        val earlyIntent = log.appendToolIntent(old, "early-intent", 4, earlyAssistant)
        val held = Message.System("Keep the evidence")
        val withHeldSystem = log.append(earlyIntent, "held-system", 5, held)
        val earlyResult = result(repeated, "first result")
        val finished = log.appendToolResult(withHeldSystem, "early-result", 6, "early-intent", earlyResult)

        val newest = Message.User("Continue with the next batch")
        val next = log.append(finished, "current-user", 7, newest)
        val pending = call("pending")
        val latest = Message.Assistant(listOf(repeated, pending), StopReason.ToolUse)
        val latestIntent = log.appendToolIntent(next, "latest-intent", 8, latest)
        val largeResult = result(repeated, "大".repeat(2000))
        val position = log.appendToolResult(latestIntent, "latest-result", 9, "latest-intent", largeResult)
        val original = storage.bytes.copyOf()
        val projection = log.project()

        val plan = log.planContext(ContextBudget(100, 20, 30))
        val cut = assertNotNull(plan.cut)
        assertTrue(plan.estimate.exceedsInputLimit)
        assertEquals(position, plan.position)
        assertEquals("current-user", cut.firstKeptEntryId)
        assertEquals(listOf(oldUser, earlyAssistant, earlyResult), cut.messagesToSummarize.take(3))
        val syntheticOld = assertIs<Message.ToolResult>(cut.messagesToSummarize.last())
        assertEquals(unresolved.id, syntheticOld.toolCallId)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, syntheticOld.failure?.kind)
        assertEquals(listOf(system, held, newest, latest, largeResult), cut.retainedMessages.dropLast(1))
        val syntheticLatest = assertIs<Message.ToolResult>(cut.retainedMessages.last())
        assertEquals(pending.id, syntheticLatest.toolCallId)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, syntheticLatest.failure?.kind)
        assertEquals(
            listOf(UnconfirmedToolCall("early-intent", unresolved), UnconfirmedToolCall("latest-intent", pending)),
            projection.unconfirmedToolCalls,
        )
        assertEquals(projection, log.project())
        assertContentEquals(original, storage.bytes)

        val model = ModelId("fixture", "summarizer")
        val compacted = log.appendCompaction(plan, "summary", 10, "Earlier batch noted.", model)
        val summary = Message.User("Summary of earlier conversation\n\nEarlier batch noted.")
        val visible = listOf(system, held, summary) + cut.retainedMessages.drop(2)
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(SessionProjection(visible, projection.unconfirmedToolCalls), reopened.project())
        val snapshot = reopened.snapshot()
        assertEquals(compacted, snapshot.position)
        assertEquals(CompactionMetadata("current-user", plan.estimate.contextTokens, model), snapshot.entries.last().compaction)
        assertEquals(position.leafId, snapshot.entries.last().parentId)

        val previousLeaf = reopened.setLeaf(compacted, position.leafId)
        assertEquals(projection, reopened.project())
        val selectedSummary = reopened.setLeaf(previousLeaf, compacted.leafId)
        val recorded = result(pending, "Recorded after selecting this branch")
        reopened.appendToolResult(selectedSummary, "late-result", 11, "latest-intent", recorded)
        assertEquals(visible.dropLast(1) + recorded, reopened.project().messages)
        assertEquals(listOf(UnconfirmedToolCall("early-intent", unresolved)), reopened.project().unconfirmedToolCalls)
    }

    @Test
    fun sizesTheRetainedSuffixInWholeTurnsAndIgnoresInactiveBranches() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val start = log.snapshot().position
        val system = Message.System("note")
        val root = log.append(start, "system", 1, system)
        val oldUser = Message.User("old".repeat(300))
        val first = log.append(root, "old-user", 2, oldUser)
        val middle = log.append(first, "middle-user", 3, Message.User("mid"))
        val middleReply = log.append(
            middle,
            "middle-reply",
            4,
            Message.Assistant(listOf(ContentBlock.Text("ok")), StopReason.Stop),
        )
        val fork = log.append(middleReply, "inactive-user", 5, Message.User("inactive"))
        val forkReply = log.append(
            fork,
            "inactive-reply",
            6,
            Message.Assistant(emptyList(), StopReason.Stop, Usage(totalTokens = 999)),
        )
        val selected = log.setLeaf(forkReply, "middle-reply")
        val position = log.append(selected, "latest-user", 7, Message.User("new"))
        val budget = ContextBudget(100, 10, 15)

        val plan = log.planContext(budget, usageAfter = start)
        val cut = assertNotNull(plan.cut)
        assertEquals(position, plan.position)
        assertNull(plan.estimate.providerTokens)
        assertEquals("middle-user", cut.firstKeptEntryId)
        assertEquals(listOf(oldUser), cut.messagesToSummarize)
        assertEquals(listOf(system) + log.project().messages.drop(2), cut.retainedMessages)
        val tighter = log.planContext(budget.copy(keepRecentTokens = 14))
        assertEquals("latest-user", assertNotNull(tighter.cut).firstKeptEntryId)

        val tools = listOf(ToolDefinition("record", "test", buildJsonObject {}))
        val lessInput = log.planContext(budget.copy(contextWindow = 40), tools)
        assertEquals("latest-user", assertNotNull(lessInput.cut).firstKeptEntryId)
    }

    @Test
    fun toolsCanTriggerAPlanAndTheSingleLatestTurnCannotBeSplit() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val budget = ContextBudget(100, 10, 200)
        val tools = listOf(ToolDefinition("record", "test", buildJsonObject { put("description", "x".repeat(300)) }))
        val empty = log.snapshot().position
        assertNull(log.planContext(budget, tools).cut)

        val first = log.append(empty, "first-user", 2, Message.User("first"))
        assertTrue(log.planContext(budget, tools).estimate.exceedsInputLimit)
        assertNull(log.planContext(budget, tools).cut)

        log.append(first, "latest-user", 3, Message.User("next"))
        val noTools = log.planContext(budget)
        assertFalse(noTools.estimate.exceedsInputLimit)
        assertNull(noTools.cut)
        val withTools = log.planContext(budget, tools)
        assertTrue(withTools.estimate.exceedsInputLimit)
        assertEquals("latest-user", assertNotNull(withTools.cut).firstKeptEntryId)
    }

    @Test
    fun measuresFromAScopedToolIntentAndExcludesFailedRepliesAndEarlierUsage() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val previous = log.append(log.snapshot().position, "previous", 2, Message.User("old request"))
        val attachedAt = log.append(
            previous,
            "old-reply",
            3,
            Message.Assistant(emptyList(), StopReason.Stop, Usage(totalTokens = 2500)),
        )
        val user = log.append(attachedAt, "user", 4, Message.User("new request"))
        val call = call("scoped")
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse, Usage(totalTokens = 90))
        val intent = log.appendToolIntent(user, "intent", 5, assistant)
        val recorded = result(call, "found")
        val gotResult = log.appendToolResult(intent, "result", 6, "intent", recorded)
        val aborted = log.append(
            gotResult,
            "aborted",
            7,
            Message.Assistant(emptyList(), StopReason.Aborted, Usage(totalTokens = 999)),
        )
        val error = StopReason.Error(ModelFailure.Provider("failed"))
        log.append(aborted, "error", 8, Message.Assistant(emptyList(), error, Usage(totalTokens = 1000)))
        val budget = ContextBudget(200, 30, 50)

        val scoped = log.planContext(budget, usageAfter = attachedAt)
        assertEquals(90L, scoped.estimate.providerTokens)
        val suffixTokens = budget.estimate(listOf(recorded), emptyList(), 0).contextTokens
        assertEquals(90 + suffixTokens, scoped.estimate.contextTokens)
        assertNull(log.planContext(budget).estimate.providerTokens)
    }

    @Test
    fun findsACompleteTurnCutBelowInputLimitWhenNotRequiringOverLimit() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val first = log.append(log.snapshot().position, "first-user", 2, Message.User("earlier"))
        val reply = log.append(first, "first-reply", 3, Message.Assistant(listOf(ContentBlock.Text("ok")), StopReason.Stop))
        val second = log.append(reply, "second-user", 4, Message.User("latest"))
        val budget = ContextBudget(10_000, 100, 5_000)

        val normal = log.planContext(budget)
        assertFalse(normal.estimate.exceedsInputLimit)
        assertNull(normal.cut)

        val forced = log.planContext(budget, requireOverLimit = false)
        val cut = assertNotNull(forced.cut)
        assertEquals("second-user", cut.firstKeptEntryId)
        assertEquals(listOf(Message.User("earlier"), Message.Assistant(listOf(ContentBlock.Text("ok")), StopReason.Stop)), cut.messagesToSummarize)
        assertEquals(listOf(Message.User("latest")), cut.retainedMessages)
        log.appendCompaction(forced, "summary", 5, "Earlier summarized", ModelId("fixture", "summarizer"))
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(
            listOf(Message.User("Summary of earlier conversation\n\nEarlier summarized"), Message.User("latest")),
            reopened.project().messages,
        )

        val singleTurn = SessionLog.create(MemorySessionStorage(), "single", "workspace", 1)
        singleTurn.append(singleTurn.snapshot().position, "only-user", 2, Message.User("only"))
        assertNull(singleTurn.planContext(budget, requireOverLimit = false).cut)
    }

    private fun call(id: String) = ContentBlock.ToolCall(id, "record", buildJsonObject {})

    private fun result(call: ContentBlock.ToolCall, text: String) =
        Message.ToolResult(call.id, call.name, listOf(ContentBlock.Text(text)))
}
