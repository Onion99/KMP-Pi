package pi.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.session.ContextBudget
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionRecord.Kind

class AgentSessionCompactionTest {
    private val budget = ContextBudget(80, 8, 0)
    private val summaryModel = fixtureModel.copy(id = "summarizer")
    private val summaryProvider = ModelProvider { flowOf(answer("Earlier work recorded.")) }

    @Test
    fun summarizesTheOldTurnsWithNoToolDefinitionsAndReplacesTheIdleTranscript() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(when (requests.size) {
                1 -> ModelEvent.Finished(Message.Assistant(
                    listOf(ContentBlock.Thinking("intermediate reasoning"), call("old-tool")), StopReason.ToolUse,
                ))
                2 -> answer("Earlier assistant response")
                else -> answer("Ready")
            })
        }
        val prefix = "x".repeat(1999)
        val tool = recordTool { ToolResult(listOf(ContentBlock.Text("$prefix\uD83D\uDE00tail"))) }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        session.prompt("Older prompt").accepted().awaitResult()
        val latest = session.prompt("Current task").accepted().awaitResult()
        val snapshot = session.snapshot()
        val summaryRequests = mutableListOf<ModelRequest>()
        val summarizer = ModelProvider { request ->
            summaryRequests.add(request)
            flowOf(ModelEvent.TextDelta(0, "draft"), answer(" Earlier work recorded. "))
        }

        val committed = assertIs<CompactionResult.Applied>(session.compact(budget, summarizer, summaryModel))
        val summaryRequest = summaryRequests.single()
        assertEquals(summaryModel, summaryRequest.model)
        assertTrue(summaryRequest.tools.isEmpty())
        assertEquals(listOf(Message.Role.SYSTEM, Message.Role.USER), summaryRequest.messages.map { it.role })
        val transcript = assertIs<Message.User>(summaryRequest.messages.last()).text
        assertTrue("Older prompt" in transcript)
        assertTrue("Earlier assistant response" in transcript)
        assertTrue("[Tool call old-tool] record {}" in transcript)
        assertTrue("[Tool result old-tool] record\n$prefix\n[Tool output truncated for the summary]" in transcript)
        assertFalse("intermediate reasoning" in transcript)
        assertFalse("Current task" in transcript)
        assertFalse("tail" in transcript)
        val after = session.snapshot()
        assertEquals(snapshot.entries, after.entries.dropLast(1))
        assertEquals(committed.position, after.position)
        assertEquals(Kind.COMPACTION, after.entries.last().kind)
        assertEquals(summaryModel, after.entries.last().compaction?.summaryModel)

        val context = listOf(Message.User("Summary of earlier conversation\n\nEarlier work recorded."),
            Message.User("Current task"), answer("Ready").message)
        assertEquals(context, session.agentState().messages)
        assertEquals(latest, session.agentState().lastRun)
        val following = session.prompt("Next prompt").accepted()
        assertEquals(latest.runId + 1, following.id)
        assertEquals(RunStopReason.Completed, following.awaitResult().reason)
        assertEquals(context + Message.User("Next prompt"), requests.last().messages)
        assertEquals(listOf(tool.definition), requests.last().tools)
    }

    @Test
    fun skipsAContextBelowTheBudgetWithoutRequestingASummary() = runTest {
        val log = seed(MemoryStorage())
        val provider = ModelProvider { error("A summary request should not start") }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val before = session.snapshot()
        val skipped = assertIs<CompactionResult.Skipped>(session.compact(budget.copy(contextWindow = 10_000)))
        assertFalse(skipped.plan.estimate.exceedsInputLimit)
        assertEquals(before, session.snapshot())
    }

    @Test
    fun discardsFailedTruncatedAndAbortedSummariesAndAllowsRetry() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val bytes = storage.bytes
        val requestHistory = log.project().messages
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Continuing"))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val refusal = ModelFailure.Provider("Model unavailable", "unavailable")
        val stops = listOf(
            ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("partial")), StopReason.Length)),
            ModelEvent.Finished(Message.Assistant(listOf(call("unexpected")), StopReason.Stop)),
            answer("  "),
            answer("\uD800"),
        )
        for (stop in stops) {
            val failed = assertIs<CompactionResult.Failed>(session.compact(budget, ModelProvider { flowOf(stop) }))
            assertIs<ModelFailure.InvalidResponse>(failed.failure)
        }
        val refused = ModelProvider { flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(refusal)))) }
        assertEquals(CompactionResult.Failed(refusal), session.compact(budget, refused))
        val aborted = ModelProvider { flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Aborted))) }
        assertEquals(CompactionResult.Aborted, session.compact(budget, aborted))
        val incomplete = ModelProvider { flowOf(ModelEvent.TextDelta(0, "partial")) }
        assertEquals(CompactionResult.Failed(ModelFailure.MissingTerminal), session.compact(budget, incomplete))
        val streamError = ModelProvider { flow { error("sensitive transport diagnostic") } }
        assertEquals(CompactionResult.Failed(ModelFailure.Stream("The summary model stream failed.")),
            session.compact(budget, streamError))
        assertEquals(before, session.snapshot())
        assertContentEquals(bytes, storage.bytes)
        assertNull(session.persistenceFailure)

        val prompt = Message.User("Continue after summary failures")
        assertEquals(RunStopReason.Completed, session.prompt(prompt).accepted().awaitResult().reason)
        assertEquals(requestHistory + prompt, requests.single().messages)
        assertIs<CompactionResult.Applied>(session.compact(budget, summaryProvider))
    }

    @Test
    fun serializesCompactionAndPromptAdmissionAndRecoversAfterCallerCancellation() = runTest {
        val log = seed(MemoryStorage())
        val before = log.snapshot()
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    closed.complete(Unit)
                }
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val compaction = launch { session.compact(budget) }
        try {
            started.await()
            assertEquals(CompactionResult.Busy, session.compact(budget, summaryProvider))
            assertFailsWith<IllegalStateException> { session.prompt("Blocked") }
            assertFailsWith<IllegalStateException> { session.promptWithOrderedEvents(Message.User("Also blocked")) }
            assertNull(session.agentState().activeRun)
        } finally {
            compaction.cancelAndJoin()
        }
        assertTrue(closed.isCompleted)
        assertEquals(before, session.snapshot())
        assertNull(session.persistenceFailure)

        val run = session.prompt("Regular turn").accepted()
        try {
            assertEquals(CompactionResult.Busy, session.compact(budget, summaryProvider))
        } finally {
            assertEquals(RunStopReason.Cancelled, session.abortAndJoin(run.id)?.reason)
        }
    }

    @Test
    fun cancelsSummaryCollectionWhenTheAttachmentScopeCloses() = runTest {
        val log = seed(MemoryStorage())
        val before = log.snapshot()
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    closed.complete(Unit)
                }
            }
        }
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val session = AgentSession.attach(owner, log, provider, fixtureModel)
        val compaction = launch { session.compact(budget) }
        try {
            started.await()
            owner.cancel()
            compaction.join()
        } finally {
            owner.cancel()
        }
        assertTrue(compaction.isCancelled)
        assertTrue(closed.isCompleted)
        assertEquals(before, session.snapshot())
        assertEquals(PromptResult.ScopeClosed, session.prompt("Scope closed"))
    }

    @Test
    fun rejectsASummaryIfTheLogSequenceChangesWhileTheModelIsWorking() = runTest {
        val log = seed(MemoryStorage())
        val before = log.snapshot()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                started.complete(Unit)
                release.await()
                emit(answer("Stale summary"))
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val compaction = async { assertFailsWith<SessionLogException> { session.compact(budget) } }
        try {
            started.await()
            log.setLeaf(before.position, before.position.leafId)
        } finally {
            release.complete(Unit)
        }
        assertEquals(SessionLogException.Code.CONFLICT, compaction.await().code)
        assertEquals(compaction.await(), session.persistenceFailure)
        assertEquals(before.entries, log.snapshot().entries)
        assertEquals(before.position.seq + 1, log.snapshot().position.seq)
        assertFailsWith<SessionLogException> { session.prompt("Reopen first") }
    }

    @Test
    fun cancellationDuringTheWritePublishesTheCommittedProjectionBeforeTheNextPrompt() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val before = log.snapshot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        storage.beforeAccess = {
            entered.complete(Unit)
            release.await()
        }
        val session = AgentSession.attach(this, log, summaryProvider, fixtureModel)
        val compacting = launch { session.compact(budget) }
        try {
            entered.await()
            compacting.cancel()
            assertFalse(compacting.isCompleted)
            assertFailsWith<IllegalStateException> { session.prompt("Wait for the commit") }
        } finally {
            release.complete(Unit)
        }
        compacting.join()
        assertTrue(compacting.isCancelled)
        val after = session.snapshot()
        assertEquals(before.entries, after.entries.dropLast(1))
        assertEquals(Kind.COMPACTION, after.entries.last().kind)
        assertEquals(session.project().messages, session.agentState().messages)
        assertNull(session.persistenceFailure)
        assertEquals(RunStopReason.Completed, session.prompt("Continue").accepted().awaitResult().reason)
    }

    private suspend fun seed(storage: MemoryStorage): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val older = log.append(log.snapshot().position, "earlier", 2, Message.User("history ".repeat(100)))
        log.append(older, "latest", 3, Message.User("current"))
        return log
    }
}
