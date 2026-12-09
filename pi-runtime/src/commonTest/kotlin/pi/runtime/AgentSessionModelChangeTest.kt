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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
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

class AgentSessionModelChangeTest {
    private val nextModel = ModelId("next-provider", "next-model")
    private val budget = ContextBudget(100, 10, 0)
    private val generousBudget = ContextBudget(100_000, 100, 100)

    @Test
    fun persistsTheSwitchedModelsReceivedIntentAfterCancellationDuringProviderCleanup() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val session = AgentSession.attach(this, log, ModelProvider { error("Old provider") }, fixtureModel)
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val terminal = Message.Assistant(
            listOf(ContentBlock.Text("Final decision"), call("received")), StopReason.ToolUse, Usage(totalTokens = 41),
        )
        val provider = ModelProvider { request ->
            assertEquals(nextModel, request.model)
            flow {
                try {
                    emit(ModelEvent.TextDelta(0, "Old draft"))
                    emit(ModelEvent.Finished(terminal))
                } finally {
                    withContext(NonCancellable) {
                        cleanupStarted.complete(Unit)
                        releaseCleanup.await()
                    }
                }
            }
        }
        session.setModel(nextModel, provider)
        val prompt = Message.User("Start")
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(prompt)).run
        val events = async { run.events.toList() }
        cleanupStarted.await()
        val abort = async(start = CoroutineStart.UNDISPATCHED) { session.abortAndJoin(run.id) }
        assertFalse(abort.isCompleted)
        assertFailsWith<IllegalStateException> { session.setModel(nextModel, provider) }
        releaseCleanup.complete(Unit)
        assertEquals(RunStopReason.Cancelled, abort.await()?.reason)
        val settled = assertIs<SessionSettled>(events.await().last())
        assertEquals(terminal, settled.result.messages.filterIsInstance<Message.Assistant>().single())
        val committed = session.snapshot().entries.last { it.kind == Kind.TOOL_INTENT }
        assertEquals(Kind.TOOL_INTENT, committed.kind)
        assertEquals(terminal, committed.payload)
        assertNull(session.persistenceFailure)
        assertEquals(41L, session.planContext(generousBudget).estimate.providerTokens)

        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(nextModel, restored.project().lastModelChange)
        assertEquals(call("received"), restored.project().unconfirmedToolCalls.single().call)
        val feedback = assertIs<Message.ToolResult>(restored.project().messages.last())
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, feedback.failure?.kind)
        val requests = mutableListOf<ModelRequest>()
        val resumed = AgentSession.attach(this, restored, ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Recovered"))
        }, fixtureModel)
        resumed.prompt("Continue").accepted().awaitResult()
        assertEquals(listOf(prompt, terminal, feedback, Message.User("Continue")), requests.single().messages)
    }

    @Test
    fun commitsSelectionBeforeRequestsAndPreservesHistoryToolsAndRunSequence() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val originalRequests = mutableListOf<ModelRequest>()
        val originalProvider = ModelProvider { request ->
            originalRequests.add(request)
            flowOf(measuredAnswer("Original", 31))
        }
        var executions = 0
        val tool = recordTool {
            executions++
            ToolResult(listOf(ContentBlock.Text("Recorded")))
        }
        val session = AgentSession.attach(this, log, originalProvider, fixtureModel, ToolRegistry(listOf(tool)))
        val previous = session.prompt("First").accepted().awaitResult()
        assertEquals(31L, session.planContext(generousBudget).estimate.providerTokens)
        val before = session.snapshot()
        val state = session.agentState()
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            flow {
                assertEquals(nextModel, log.project().lastModelChange)
                requests.add(request)
                emit(if (requests.size == 1) {
                    ModelEvent.Finished(Message.Assistant(listOf(call("next-call")), StopReason.ToolUse))
                } else measuredAnswer("Next", 79))
            }
        }

        val committed = session.setModel(nextModel, provider, generousBudget)
        assertEquals(nextModel, session.model)
        assertEquals(generousBudget, session.automaticCompactionBudget)
        assertEquals(state, session.agentState())
        val after = session.snapshot()
        assertEquals(before.entries, after.entries.dropLast(1))
        assertEquals(committed, after.position)
        assertEquals(Kind.MODEL_CHANGE, after.entries.last().kind)
        assertEquals(before.position.leafId, after.entries.last().parentId)
        assertEquals(nextModel, after.entries.last().modelChange)
        assertNull(session.planContext(generousBudget).estimate.providerTokens)

        val run = session.prompt("Second").accepted()
        assertEquals(previous.runId + 1, run.id)
        assertEquals(RunStopReason.Completed, run.awaitResult().reason)
        assertEquals(1, originalRequests.size)
        assertEquals(1, executions)
        assertEquals(listOf(nextModel, nextModel), requests.map { it.model })
        assertTrue(requests.all { it.tools == listOf(tool.definition) })
        assertEquals(state.messages + Message.User("Second"), requests.first().messages)
        assertEquals("Recorded", assertIs<ContentBlock.Text>(
            assertIs<Message.ToolResult>(requests.last().messages.last()).content.single(),
        ).text)
        assertEquals(79L, session.planContext(generousBudget).estimate.providerTokens)

        // Replacing a provider with the same ID still invalidates its predecessor's usage.
        session.setModel(nextModel, originalProvider)
        assertNull(session.planContext(generousBudget).estimate.providerTokens)
        assertNull(session.automaticCompactionBudget)
        session.prompt("Same ID, replaced provider").accepted().awaitResult()
        assertEquals(nextModel, originalRequests.last().model)
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(session.project(), restored.project())
        val attached = AgentSession.attach(this, restored, originalProvider, fixtureModel)
        assertEquals(fixtureModel, attached.model)
        assertEquals(nextModel, attached.project().lastModelChange)
        attached.prompt("Host chooses on reattach").accepted().awaitResult()
        assertEquals(fixtureModel, originalRequests.last().model)
    }

    @Test
    fun defaultExplicitSummaryUsesTheCommittedProviderAndModelWithoutChangingSelection() = runTest {
        val log = seed(MemoryStorage())
        val session = AgentSession.attach(this, log, ModelProvider { error("Old provider") }, fixtureModel)
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Earlier work"))
        }
        session.setModel(nextModel, provider)
        assertIs<CompactionResult.Applied>(session.compact(budget))
        assertEquals(nextModel, requests.single().model)
        assertTrue(requests.single().tools.isEmpty())
        assertEquals(nextModel, session.snapshot().entries.last().compaction?.summaryModel)
        assertEquals(nextModel, session.project().lastModelChange)
        assertEquals(nextModel, session.model)
        assertNull(session.automaticCompactionBudget)
    }

    @Test
    fun replacesTheAutomaticBudgetAndDisablesItWhenOmittedOnTheNextSelection() = runTest {
        val log = seed(MemoryStorage())
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer(if (requests.size == 1) "Earlier work" else "Continuing"))
        }
        val session = AgentSession.attach(
            this, log, ModelProvider { error("Old provider") }, fixtureModel,
            automaticCompactionBudget = generousBudget,
        )
        session.setModel(nextModel, provider, budget)
        val accepted = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Next")))
        assertIs<CompactionResult.Applied>(accepted.run.compaction)
        assertEquals(RunStopReason.Completed, accepted.run.awaitSettled().result.reason)
        assertEquals(listOf(nextModel, nextModel), requests.map { it.model })
        assertTrue(requests.first().tools.isEmpty())
        assertEquals(listOf(Kind.MODEL_CHANGE, Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END),
            session.snapshot().entries.drop(2).map { it.kind })

        session.setModel(nextModel, provider)
        val uncompressed = assertIs<SessionPromptResult.Accepted>(
            session.promptWithSessionEvents(Message.User("Continue without automatic compaction")),
        )
        assertNull(uncompressed.run.compaction)
        uncompressed.run.awaitSettled()
        assertEquals(3, requests.size)
        assertNull(session.automaticCompactionBudget)
    }

    @Test
    fun rejectsSelectionDuringAnActiveToolAndQueuedInputsThenAllowsItAfterCancellation() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val started = CompletableDeferred<Unit>()
        var executions = 0
        val tool = recordTool {
            executions++
            started.complete(Unit)
            awaitCancellation()
        }
        val provider = ModelProvider {
            flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("pending")), StopReason.ToolUse)))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.prompt("Start").accepted()
        started.await()
        assertTrue(session.steer(run.id, Message.User("Steering")))
        assertTrue(session.followUp(run.id, Message.User("Follow up")))
        val before = session.snapshot()
        val nextProvider = ModelProvider { flowOf(answer("Resumed")) }
        assertFailsWith<IllegalStateException> { session.setModel(nextModel, nextProvider) }
        assertEquals(before, session.snapshot())
        assertEquals(fixtureModel, session.model)
        val cancelled = session.abortAndJoin(run.id)
        assertEquals(RunStopReason.Cancelled, cancelled?.reason)
        assertEquals(1, cancelled?.pendingInputs?.steering?.size)
        assertEquals(1, cancelled?.pendingInputs?.followUp?.size)
        session.setModel(nextModel, nextProvider)
        assertEquals(RunStopReason.Completed, session.prompt("Resume").accepted().awaitResult().reason)
        assertEquals(1, executions)
        assertEquals(1, session.project().unconfirmedToolCalls.size)
    }

    @Test
    fun rejectsSelectionDuringExplicitAndAutomaticSummaryCollection() = runTest {
        for (automatic in listOf(false, true)) {
            val log = seed(MemoryStorage())
            val before = log.snapshot()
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
            val operation = launch {
                if (automatic) session.prompt("Not admitted") else session.compact(budget)
            }
            try {
                started.await()
                assertFailsWith<IllegalStateException> { session.setModel(nextModel, provider) }
                assertEquals(before, session.snapshot())
                assertEquals(fixtureModel, session.model)
            } finally {
                operation.cancelAndJoin()
            }
            session.setModel(nextModel, ModelProvider { flowOf(answer("Ready")) })
            assertEquals(RunStopReason.Completed, session.prompt("Next").accepted().awaitResult().reason)
        }
    }

    @Test
    fun publishesCommittedSelectionDespiteCallerOrOwnerCancellationDuringTheWrite() = runTest {
        for (cancelOwner in listOf(false, true)) {
            val storage = MemoryStorage()
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            val originalProvider = ModelProvider { error("Old provider") }
            val session = AgentSession.attach(
                owner, log, originalProvider, fixtureModel, automaticCompactionBudget = generousBudget,
            )
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                flowOf(answer("Ready"))
            }
            storage.beforeAccess = {
                entered.complete(Unit)
                release.await()
            }
            val operation = launch { session.setModel(nextModel, provider, budget) }
            try {
                entered.await()
                assertEquals(fixtureModel, session.model)
                assertEquals(generousBudget, session.automaticCompactionBudget)
                assertEquals(CompactionResult.Busy, session.compact(budget))
                assertFailsWith<IllegalStateException> { session.setModel(nextModel, provider) }
                assertFailsWith<IllegalStateException> { session.setLeaf(null) }
                assertFailsWith<IllegalStateException> { session.planContext(budget) }
                assertFailsWith<IllegalStateException> { session.prompt("Wait") }
                assertFailsWith<IllegalStateException> { session.promptWithOrderedEvents(Message.User("Wait")) }
                assertFailsWith<IllegalStateException> { session.promptWithSessionEvents(Message.User("Wait")) }
                if (cancelOwner) owner.cancel() else operation.cancel()
                assertFalse(operation.isCompleted)
                release.complete(Unit)
                operation.join()
                assertEquals(!cancelOwner, operation.isCancelled)
                assertEquals(nextModel, session.model)
                assertEquals(budget, session.automaticCompactionBudget)
                assertEquals(nextModel, session.project().lastModelChange)
                assertNull(session.persistenceFailure)
                storage.beforeAccess = {}
                if (cancelOwner) {
                    assertEquals(PromptResult.ScopeClosed, session.prompt("Closed"))
                } else {
                    session.prompt("Continue").accepted().awaitResult()
                    assertEquals(nextModel, requests.single().model)
                }
            } finally {
                release.complete(Unit)
                owner.cancel()
            }
        }
    }

    @Test
    fun cancellationBeforeCommitAndClosedScopeLeaveTheSelectionAndLogUntouched() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val provider = ModelProvider { flowOf(answer("Ready")) }
        lateinit var operation: Job
        val session = AgentSession.attach(owner, log, provider, fixtureModel, clock = {
            operation.cancel()
            5
        })
        val before = session.snapshot()
        val bytes = storage.bytes.copyOf()
        try {
            operation = launch(start = CoroutineStart.LAZY) { session.setModel(nextModel, provider) }
            operation.start()
            operation.join()
            assertTrue(operation.isCancelled)
            assertNull(session.persistenceFailure)
            assertEquals(fixtureModel, session.model)
            assertEquals(before, session.snapshot())
            assertContentEquals(bytes, storage.bytes)
            session.setModel(nextModel, provider)
            val committed = session.snapshot()
            owner.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { session.setModel(nextModel, provider) }
            assertEquals(committed, session.snapshot())
            assertEquals(PromptResult.ScopeClosed, session.prompt("Closed"))
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun invalidIdsDoNotPoisonTheSessionOrWriteAnyRecords() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val provider = ModelProvider { flowOf(answer("Ready")) }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val before = session.snapshot()
        val bytes = storage.bytes.copyOf()
        for (invalid in listOf(ModelId(" ", "id"), ModelId("provider", ""),
            ModelId("provider", "\uD800"), ModelId("\uDC00", "id"))) {
            assertFailsWith<IllegalArgumentException> { AgentSession.attach(this, log, provider, invalid) }
            assertFailsWith<IllegalArgumentException> { session.setModel(invalid, provider) }
            assertEquals(before, session.snapshot())
            assertContentEquals(bytes, storage.bytes)
            assertEquals(fixtureModel, session.model)
            assertNull(session.persistenceFailure)
        }
        session.setModel(nextModel, provider)
        assertEquals(RunStopReason.Completed, session.prompt("Still usable").accepted().awaitResult().reason)
    }

    @Test
    fun writeFailureOrStalePositionKeepsTheOldConfigurationAndRequiresReopening() = runTest {
        for (conflict in listOf(false, true)) {
            val storage = MemoryStorage()
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val provider = ModelProvider { error("No request may start") }
            val session = AgentSession.attach(
                this, log, provider, fixtureModel, automaticCompactionBudget = generousBudget,
            )
            if (conflict) log.append(log.snapshot().position, "external", 2, Message.User("External change"))
            else storage.beforeAccess = { error("Storage unavailable") }
            val before = session.snapshot()
            val failure = assertFailsWith<SessionLogException> { session.setModel(nextModel, provider, budget) }
            assertEquals(if (conflict) SessionLogException.Code.CONFLICT else SessionLogException.Code.IO, failure.code)
            assertEquals(failure, session.persistenceFailure)
            assertEquals(fixtureModel, session.model)
            assertEquals(generousBudget, session.automaticCompactionBudget)
            assertEquals(before, session.snapshot())
            assertEquals(failure, assertFailsWith<SessionLogException> { session.prompt("Reopen") })
            assertEquals(failure, assertFailsWith<SessionLogException> { session.compact(budget) })
            assertEquals(failure, assertFailsWith<SessionLogException> { session.setModel(nextModel, provider) })
            storage.beforeAccess = {}
            val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
            assertNull(restored.project().lastModelChange)
            val attached = AgentSession.attach(this, restored, ModelProvider { flowOf(answer("Ready")) }, fixtureModel)
            assertEquals(RunStopReason.Completed, attached.prompt("Recovered").accepted().awaitResult().reason)
        }
    }

    @Test
    fun waitsForThePreviousRunsFinalJournalWriteBeforeAllowingSelection() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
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
        val nextProvider = ModelProvider { flowOf(answer("Ready")) }
        try {
            entered.await()
            assertFalse(settled.isCompleted)
            assertFailsWith<IllegalStateException> { session.setModel(nextModel, nextProvider) }
            assertEquals(fixtureModel, session.model)
        } finally {
            release.complete(Unit)
        }
        settled.await()
        storage.beforeAccess = {}
        session.setModel(nextModel, nextProvider)
        assertEquals(listOf(Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END, Kind.MODEL_CHANGE), session.snapshot().entries.map { it.kind })
        assertEquals(RunStopReason.Completed, session.prompt("Next").accepted().awaitResult().reason)
    }

    @Test
    fun uncertainWriteRequiresReopeningEvenWhenTheModelRecordReachedStorage() = runTest {
        val delegate = MemoryStorage()
        var failAfterCommit = false
        val storage = object : SessionStorage {
            override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                val result = delegate.withExclusiveFile(create, action)
                if (failAfterCommit) error("Storage failed after committing")
                return result
            }
        }
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val provider = ModelProvider { error("Reopen before requesting") }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        failAfterCommit = true
        val failure = assertFailsWith<SessionLogException> { session.setModel(nextModel, provider) }
        assertEquals(SessionLogException.Code.IO, failure.code)
        assertEquals(fixtureModel, session.model)
        assertEquals(failure, session.persistenceFailure)
        assertEquals(failure, assertFailsWith<SessionLogException> { session.prompt("Reopen") })
        failAfterCommit = false
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(nextModel, restored.project().lastModelChange)
        val requests = mutableListOf<ModelRequest>()
        val selectedProvider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Recovered"))
        }
        val attached = AgentSession.attach(this, restored, selectedProvider, nextModel)
        attached.prompt("Recovered with host authorization").accepted().awaitResult()
        assertEquals(nextModel, requests.single().model)
    }

    private fun measuredAnswer(text: String, tokens: Long) =
        answer(text).let { it.copy(message = it.message.copy(usage = Usage(totalTokens = tokens))) }

    private suspend fun seed(storage: MemoryStorage): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.append(log.snapshot().position, "earlier", 2, Message.User("Older history ".repeat(100)))
        log.append(log.snapshot().position, "latest", 3, Message.User("Current task"))
        return log
    }
}
