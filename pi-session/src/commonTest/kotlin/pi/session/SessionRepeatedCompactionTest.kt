package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage
import pi.session.SessionRecord.Kind

class SessionRepeatedCompactionTest {
    private val budget = ContextBudget(70, 10, 0)
    private val model = ModelId("fixture", "summary")

    @Test
    fun ignoresOlderCompactionsInsideRetainedToolBatchesAndRestoresThemOnTheirOwnBranch() = runTest {
        for (source in CompactionSource.entries) {
            for (cut in listOf("recent", "intent", "older-summary")) {
                val storage = MemorySessionStorage()
                val original = SessionLog.create(storage, "session", "workspace", 1)
                val old = original.append(original.snapshot().position, "old", 2, Message.User("Old".repeat(100)))
                val recentMessage = Message.User("Recent")
                val recent = original.append(old, "recent", 3, recentMessage)
                val calls = listOf("known", "pending").map { ContentBlock.ToolCall(it, "read", JsonObject(emptyMap())) }
                val assistant = Message.Assistant(calls, StopReason.ToolUse, Usage(totalTokens = 9000))
                val intent = original.appendToolIntent(recent, "intent", 4, assistant)
                storage.bytes += encodeLine(SessionRecord.Entry(
                    intent.seq + 1, "older-summary", "intent", 5, Kind.COMPACTION, Message.User("Obsolete summary"),
                    compaction = CompactionMetadata(
                        "recent", 9000, if (source == CompactionSource.NATIVE) model else null, source,
                        if (source == CompactionSource.PI_V3) Message.System("Obsolete system") else null,
                    ),
                ))
                val previous = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
                val feedback = Message.ToolResult("known", "read", listOf(ContentBlock.Text("Recorded")), durationMs = 17)
                val result = previous.appendToolResult(previous.snapshot().position, "result", 6, "intent", feedback)
                val previousProjection = previous.project()
                val unknown = Message.ToolResult(
                    "pending", "read", listOf(ContentBlock.Text("No tool result was recorded. The outcome is unknown.")),
                    failure = ToolFailure(ToolFailure.Kind.OUTCOME_UNKNOWN, "No tool result was recorded. The outcome is unknown."),
                )
                storage.bytes += encodeLine(SessionRecord.Entry(
                    result.seq + 1, "latest", "result", 7, Kind.COMPACTION, Message.User("Current summary"),
                    compaction = CompactionMetadata(cut, 0, source = CompactionSource.PI_V3, systemPrompt = Message.System("Current system")),
                ))
                val bytes = storage.bytes
                val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
                val visible = when (cut) {
                    "recent" -> listOf(recentMessage, assistant, feedback, unknown)
                    "intent" -> listOf(assistant, feedback, unknown)
                    else -> emptyList()
                }
                val expected = listOf(Message.System("Current system"), summary("Current summary")) + visible
                val projection = log.project()
                assertEquals(expected, projection.messages, "$source / $cut")
                assertEquals(listOf(UnconfirmedToolCall("intent", calls.last())), projection.unconfirmedToolCalls)
                val plan = log.planContext(budget, usageAfter = SessionPosition(0, null))
                assertNull(plan.estimate.providerTokens)
                assertEquals(expected.sumOf { it.estimateTokens() }, plan.estimate.contextTokens)
                assertContentEquals(bytes, storage.bytes)
                val selected = log.setLeaf(log.snapshot().position, "result")
                assertEquals(previousProjection, log.project())
                log.setLeaf(selected, "latest")
                assertEquals(projection, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
                assertEquals(2, log.snapshot().entries.count { it.kind == Kind.COMPACTION })
            }
        }
    }

    @Test
    fun plansAndCommitsNativeCompactionFromOnlyTheLatestSummaryAndVisibleTurns() = runTest {
        val storage = MemorySessionStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        val old = original.append(original.snapshot().position, "old", 2, Message.User("Old".repeat(100)))
        original.append(old, "recent", 3, Message.User("Recent"))
        val older = original.appendCompaction(original.planContext(budget), "older-summary", 4, "Obsolete".repeat(2000), model)
        val reply = Message.Assistant(listOf(ContentBlock.Text("Answer")), StopReason.Stop, Usage(totalTokens = 9000))
        val answered = original.append(older, "answer", 5, reply)
        storage.bytes += encodeLine(SessionRecord.Entry(
            answered.seq + 1, "latest", "answer", 6, Kind.COMPACTION, Message.User("Current summary"),
            compaction = CompactionMetadata("recent", 0, source = CompactionSource.PI_V3),
        ))
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        log.append(log.snapshot().position, "new", 7, Message.User("New"))
        val expected = listOf(summary("Current summary"), Message.User("Recent"), reply, Message.User("New"))
        val roomy = log.planContext(budget.copy(contextWindow = 1000), usageAfter = SessionPosition(0, null))
        assertEquals(expected.sumOf { it.estimateTokens() }, roomy.estimate.contextTokens)
        assertNull(roomy.estimate.providerTokens)
        assertNull(roomy.cut)
        val plan = log.planContext(budget.copy(contextWindow = 1, reservedOutputTokens = 0))
        val cut = assertNotNull(plan.cut)
        assertEquals("new", cut.firstKeptEntryId)
        assertEquals(expected.dropLast(1), cut.messagesToSummarize)
        assertEquals(expected.takeLast(1), cut.retainedMessages)
        val compacted = log.appendCompaction(plan, "native", 8, "Final summary", model)
        assertEquals(listOf(summary("Final summary"), Message.User("New")), log.project().messages)
        assertEquals(CompactionSource.NATIVE, log.activeLeaf()?.compaction?.source)
        assertEquals(compacted, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot().position)
    }

    private fun summary(text: String) = Message.User("Summary of earlier conversation\n\n$text")
}
