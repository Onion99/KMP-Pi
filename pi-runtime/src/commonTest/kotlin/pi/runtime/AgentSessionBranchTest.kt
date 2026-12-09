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
import kotlinx.coroutines.CoroutineStart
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
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage
import pi.session.ContextBudget
import pi.session.SessionFile
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage
import pi.session.UnconfirmedToolCall

class AgentSessionBranchTest {
    private val budget = ContextBudget(120, 20, 20)
    private val generousBudget = ContextBudget(10_000, 200, 100)

    @Test
    fun selectsHistoricalToolsAndEditedBranchesThenStartsANewRootWithoutReplayingCalls() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val root = log.appendSystemCheckpoint(log.snapshot().position, "system", 2, Message.System("Shared instructions"))
        log.append(root, "first", 3, Message.User("First branch"))
        val recordedModel = fixtureModel.copy(id = "recorded")
        log.appendModelChange(log.snapshot().position, "model", 4, recordedModel)
        val confirmed = call("confirmed")
        val pending = call("pending")
        val assistant = Message.Assistant(listOf(confirmed, pending), StopReason.ToolUse)
        log.appendToolIntent(log.snapshot().position, "intent", 5, assistant)
        val result = Message.ToolResult(confirmed.id, confirmed.name, listOf(ContentBlock.Text("Recorded")), durationMs = 7)
        log.appendToolResult(log.snapshot().position, "result", 6, "intent", result)
        val firstProjection = log.project()
        log.setLeaf(log.snapshot().position, "system")
        log.appendSystemCheckpoint(log.snapshot().position, "second-system", 7, Message.System("Second instructions"))
        log.append(log.snapshot().position, "second", 8, Message.User("Original second branch"))
        log.appendContextEdit(log.snapshot().position, "edit", 9, "second", "Edited second branch")
        val secondProjection = log.project()
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Continued"))
        }
        val tool = recordTool { error("Historical calls must not run") }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val previous = session.prompt("Finish second branch").accepted().awaitResult()
        val entries = session.snapshot().entries

        val selected = session.setLeaf("result")
        assertEquals("result", selected.leafId)
        assertEquals(entries, session.snapshot().entries)
        assertEquals(firstProjection, session.project())
        assertEquals(firstProjection.messages, session.agentState().messages)
        assertEquals(previous, session.agentState().lastRun)
        assertEquals(recordedModel, session.project().lastModelChange)
        assertEquals(fixtureModel, session.model)
        assertEquals(listOf(UnconfirmedToolCall("intent", pending)), session.project().unconfirmedToolCalls)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(firstProjection.messages.last()).failure?.kind)
        val continued = session.prompt("Continue first branch").accepted()
        assertEquals(previous.runId + 1, continued.id)
        assertEquals(RunStopReason.Completed, continued.awaitResult().reason)
        assertEquals(firstProjection.messages + Message.User("Continue first branch"), requests.last().messages)
        assertEquals("result", session.snapshot().entries[entries.size].parentId)
        assertEquals(result, requests.last().messages.filterIsInstance<Message.ToolResult>().first())

        session.setLeaf("edit")
        assertEquals(secondProjection, session.project())
        assertEquals(secondProjection.messages, session.agentState().messages)
        session.setLeaf(null)
        assertTrue(session.agentState().messages.isEmpty())
        assertTrue(session.project().unconfirmedToolCalls.isEmpty())
        assertNull(session.project().lastModelChange)
        val newRoot = session.prompt("New root").accepted()
        assertEquals(continued.id + 1, newRoot.id)
        newRoot.awaitResult()
        assertEquals(listOf(Message.User("New root")), requests.last().messages)
        assertNull(session.snapshot().entries.takeLast(3).first().parentId)
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(session.snapshot(), reopened.snapshot())
        assertEquals(session.project(), reopened.project())
    }

    @Test
    fun selectedBranchesRestoreTheirOwnCompactionAndCanBeSummarizedAgain() = runTest {
        val log = seed(MemoryStorage())
        val original = log.project()
        val plan = log.planContext(budget)
        log.appendCompaction(plan, "summary", 4, "Earlier decisions", fixtureModel)
        val compacted = log.project()
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Summary of selected branch"))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        session.setLeaf("latest")
        assertEquals(original, session.project())
        assertEquals(original.messages, session.agentState().messages)
        assertIs<CompactionResult.Applied>(session.compact(budget))
        val transcript = assertIs<Message.User>(requests.single().messages.last()).text
        assertTrue(transcript.contains("Older history ".repeat(100)))
        assertFalse(transcript.contains("Current task"))
        assertTrue(requests.single().tools.isEmpty())
        session.setLeaf("summary")
        assertEquals(compacted, session.project())
        assertEquals(compacted.messages, session.agentState().messages)
        assertIs<CompactionResult.Skipped>(session.compact(generousBudget))
    }

    @Test
    fun automaticCompactionSummarizesTheSelectedBranchBeforeAdmittingThePrompt() = runTest {
        val log = seed(MemoryStorage())
        log.setLeaf(log.snapshot().position, null)
        log.append(log.snapshot().position, "other-root", 4, Message.User("Other root"))
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer(if (requests.size == 1) "Selected branch summary" else "Continued"))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = budget)
        session.setLeaf("latest")
        val admitted = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("New prompt")))
        assertIs<CompactionResult.Applied>(admitted.run.compaction)
        assertEquals(RunStopReason.Completed, admitted.run.awaitSettled().result.reason)
        assertEquals(2, requests.size)
        val summaryInput = assertIs<Message.User>(requests.first().messages.last()).text
        assertTrue(summaryInput.contains("Older history ".repeat(100)))
        assertFalse(summaryInput.contains("Other root"))
        assertFalse(summaryInput.contains("New prompt"))
        assertEquals(listOf(Message.User("Current task"), Message.User("New prompt")), requests.last().messages.takeLast(2))
        assertFalse(requests.last().messages.any { it == Message.User("Other root") })
        assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END), session.snapshot().entries.takeLast(4).map { it.kind })
    }

    @Test
    fun resetsUsageProvenanceAndRetainsTheHostModelAndAutomaticBudget() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val original = ModelProvider { flowOf(measuredAnswer("Original provider", 41)) }
        val session = AgentSession.attach(this, log, original, fixtureModel)
        session.prompt("Earlier configuration").accepted().awaitResult()
        val earlier = session.snapshot().position.leafId
        assertEquals(41L, session.planContext(generousBudget).estimate.providerTokens)
        val selectedModel = fixtureModel.copy(id = "selected")
        val requests = mutableListOf<ModelRequest>()
        val selectedProvider = ModelProvider { request ->
            requests.add(request)
            flowOf(measuredAnswer("Selected provider", 79))
        }
        session.setModel(selectedModel, selectedProvider, generousBudget)
        session.prompt("New configuration").accepted().awaitResult()
        val later = session.snapshot().position.leafId
        assertEquals(79L, session.planContext(generousBudget).estimate.providerTokens)

        session.setLeaf(earlier)
        assertNull(session.project().lastModelChange)
        assertNull(session.planContext(generousBudget).estimate.providerTokens)
        assertEquals(selectedModel, session.model)
        assertEquals(generousBudget, session.automaticCompactionBudget)
        val prompt = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Continue")))
        assertIs<CompactionResult.Skipped>(prompt.run.compaction)
        prompt.run.awaitSettled()
        assertEquals(selectedModel, requests.last().model)
        assertEquals(79L, session.planContext(generousBudget).estimate.providerTokens)
        session.setLeaf(later)
        assertEquals(selectedModel, session.project().lastModelChange)
        assertNull(session.planContext(generousBudget).estimate.providerTokens)
        session.setLeaf(null)
        assertEquals(selectedModel, session.model)
        assertEquals(generousBudget, session.automaticCompactionBudget)
    }

    @Test
    fun invalidTargetsLeaveTheSessionUsableAndRepeatedSelectionsArePersisted() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val session = AgentSession.attach(this, log, ModelProvider { flowOf(answer("Ready")) }, fixtureModel)
        val before = session.snapshot()
        val state = session.agentState()
        val bytes = storage.bytes.copyOf()
        for (invalid in listOf("missing", "", " ", "\uD800")) {
            assertFailsWith<IllegalArgumentException> { session.setLeaf(invalid) }
            assertEquals(before, session.snapshot())
            assertEquals(state, session.agentState())
            assertContentEquals(bytes, storage.bytes)
            assertNull(session.persistenceFailure)
        }
        val selected = session.setLeaf(before.position.leafId)
        assertEquals(before.position.seq + 1, selected.seq)
        assertEquals(before.position.leafId, selected.leafId)
        assertEquals(before.entries, session.snapshot().entries)
        assertEquals(state, session.agentState())
        assertEquals(RunStopReason.Completed, session.prompt("Still usable").accepted().awaitResult().reason)
    }

    @Test
    fun rejectsSelectionDuringToolsAndQueuedInputUntilCancellationHasSettled() = runTest {
        val log = seed(MemoryStorage())
        val started = CompletableDeferred<Unit>()
        val tool = recordTool {
            started.complete(Unit)
            awaitCancellation()
        }
        val provider = ModelProvider {
            flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("active")), StopReason.ToolUse)))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.prompt("Start").accepted()
        started.await()
        assertTrue(session.steer(run.id, Message.User("Steering")))
        assertTrue(session.followUp(run.id, Message.User("Follow up")))
        val before = session.snapshot()
        assertFailsWith<IllegalStateException> { session.setLeaf("latest") }
        assertEquals(before, session.snapshot())
        val cancelled = session.abortAndJoin(run.id)
        assertEquals(RunStopReason.Cancelled, cancelled?.reason)
        assertEquals(1, cancelled?.pendingInputs?.steering?.size)
        assertEquals(1, cancelled?.pendingInputs?.followUp?.size)
        session.setLeaf("latest")
        assertTrue(session.project().unconfirmedToolCalls.isEmpty())
        assertEquals(listOf(Message.User("Older history ".repeat(100)), Message.User("Current task")), session.agentState().messages)
    }

    @Test
    fun rejectsSelectionDuringExplicitAndAutomaticCompaction() = runTest {
        for (automatic in listOf(false, true)) {
            val log = seed(MemoryStorage())
            val started = CompletableDeferred<Unit>()
            val provider = ModelProvider {
                flow {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val session = AgentSession.attach(
                this, log, provider, fixtureModel, automaticCompactionBudget = if (automatic) budget else null,
            )
            val before = session.snapshot()
            val operation = launch { if (automatic) session.prompt("Not admitted") else session.compact(budget) }
            try {
                started.await()
                assertFailsWith<IllegalStateException> { session.setLeaf(null) }
                assertEquals(before, session.snapshot())
            } finally {
                operation.cancelAndJoin()
            }
            session.setLeaf(null)
            assertTrue(session.agentState().messages.isEmpty())
        }
    }

    @Test
    fun finishesBranchPublicationDespiteCallerOrOwnerCancellationDuringTheWrite() = runTest {
        for (cancelOwner in listOf(false, true)) {
            val storage = MemoryStorage()
            val log = seed(storage)
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            val provider = ModelProvider { flowOf(answer("Ready")) }
            val session = AgentSession.attach(owner, log, provider, fixtureModel)
            val before = session.agentState()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            storage.beforeAccess = {
                entered.complete(Unit)
                release.await()
            }
            val operation = launch { session.setLeaf(null) }
            try {
                entered.await()
                assertEquals(before, session.agentState())
                assertEquals(CompactionResult.Busy, session.compact(budget))
                assertFailsWith<IllegalStateException> { session.setLeaf("latest") }
                assertFailsWith<IllegalStateException> { session.setModel(fixtureModel, provider) }
                assertFailsWith<IllegalStateException> { session.planContext(budget) }
                assertFailsWith<IllegalStateException> { session.prompt("Wait") }
                assertFailsWith<IllegalStateException> { session.promptWithOrderedEvents(Message.User("Wait")) }
                assertFailsWith<IllegalStateException> { session.promptWithSessionEvents(Message.User("Wait")) }
                if (cancelOwner) owner.cancel() else operation.cancel()
                assertFalse(operation.isCompleted)
                release.complete(Unit)
                operation.join()
                assertEquals(!cancelOwner, operation.isCancelled)
                assertTrue(session.agentState().messages.isEmpty())
                assertNull(session.snapshot().position.leafId)
                assertNull(session.persistenceFailure)
                storage.beforeAccess = {}
                assertEquals(session.snapshot(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
                if (cancelOwner) assertEquals(PromptResult.ScopeClosed, session.prompt("Closed"))
                else assertEquals(RunStopReason.Completed, session.prompt("New root").accepted().awaitResult().reason)
            } finally {
                release.complete(Unit)
                owner.cancel()
            }
        }
    }

    @Test
    fun cancelledCallerAndClosedOwnerDoNotWriteOrPoisonTheSession() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val session = AgentSession.attach(owner, log, ModelProvider { flowOf(answer("Ready")) }, fixtureModel)
        val before = session.snapshot()
        val bytes = storage.bytes.copyOf()
        try {
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineContext.cancel()
                session.setLeaf(null)
            }
            cancelled.join()
            owner.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { session.setLeaf(null) }
            assertEquals(before, session.snapshot())
            assertContentEquals(bytes, storage.bytes)
            assertNull(session.persistenceFailure)
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun rejectsSelectionDuringThePreviousRunsFinalJournalWrite() = runTest {
        val storage = MemoryStorage()
        val log = seed(storage)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = ModelProvider {
            flow {
                storage.beforeAccess = {
                    entered.complete(Unit)
                    release.await()
                }
                emit(answer("Final reply"))
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
        val settled = async { run.awaitSettled() }
        try {
            entered.await()
            assertFalse(settled.isCompleted)
            assertFailsWith<IllegalStateException> { session.setLeaf(null) }
        } finally {
            release.complete(Unit)
        }
        settled.await()
        storage.beforeAccess = {}
        session.setLeaf(null)
        assertTrue(session.agentState().messages.isEmpty())
    }

    @Test
    fun ioAndConflictsKeepTheTranscriptAndRequireReopening() = runTest {
        for (conflict in listOf("none", "same-handle", "other-handle")) {
            val storage = MemoryStorage()
            val log = seed(storage)
            val provider = ModelProvider { error("No request may start") }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            val state = session.agentState()
            when (conflict) {
                "same-handle" -> log.append(log.snapshot().position, "external", 4, Message.User("External"))
                "other-handle" -> {
                    val external = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
                    external.append(external.snapshot().position, "external", 4, Message.User("External"))
                }
                else -> storage.beforeAccess = { error("Storage unavailable") }
            }
            val bytes = storage.bytes.copyOf()
            val failure = assertFailsWith<SessionLogException> { session.setLeaf(null) }
            assertEquals(if (conflict == "none") SessionLogException.Code.IO else SessionLogException.Code.CONFLICT, failure.code)
            assertEquals(failure, session.persistenceFailure)
            assertEquals(state, session.agentState())
            assertContentEquals(bytes, storage.bytes)
            assertEquals(failure, assertFailsWith<SessionLogException> { session.prompt("Reopen") })
            assertEquals(failure, assertFailsWith<SessionLogException> { session.compact(budget) })
            assertEquals(failure, assertFailsWith<SessionLogException> { session.setModel(fixtureModel, provider) })
            assertEquals(failure, assertFailsWith<SessionLogException> { session.setLeaf("latest") })
            storage.beforeAccess = {}
            val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
            val attached = AgentSession.attach(this, restored, ModelProvider { flowOf(answer("Recovered")) }, fixtureModel)
            attached.setLeaf("latest")
            assertEquals(RunStopReason.Completed, attached.prompt("Recovered").accepted().awaitResult().reason)
        }
    }

    @Test
    fun uncertainCommitRequiresReopeningEvenWhenTheSelectionReachedStorage() = runTest {
        val delegate = MemoryStorage()
        var failAfterCommit = false
        val storage = object : SessionStorage {
            override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                val result = delegate.withExclusiveFile(create, action)
                if (failAfterCommit) error("Storage failed after committing")
                return result
            }
        }
        val log = seed(storage)
        val provider = ModelProvider { flowOf(answer("Ready")) }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val state = session.agentState()
        failAfterCommit = true
        val failure = assertFailsWith<SessionLogException> { session.setLeaf(null) }
        assertEquals(SessionLogException.Code.IO, failure.code)
        assertEquals(state, session.agentState())
        assertEquals(failure, session.persistenceFailure)
        assertEquals(failure, assertFailsWith<SessionLogException> { session.prompt("Reopen") })
        failAfterCommit = false
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertNull(restored.snapshot().position.leafId)
        val attached = AgentSession.attach(this, restored, provider, fixtureModel)
        assertTrue(attached.agentState().messages.isEmpty())
        assertEquals(RunStopReason.Completed, attached.prompt("New root").accepted().awaitResult().reason)
    }

    private fun measuredAnswer(text: String, tokens: Long) =
        answer(text).let { it.copy(message = it.message.copy(usage = Usage(totalTokens = tokens))) }

    private suspend fun seed(storage: SessionStorage): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.append(log.snapshot().position, "earlier", 2, Message.User("Older history ".repeat(100)))
        log.append(log.snapshot().position, "latest", 3, Message.User("Current task"))
        return log
    }
}
