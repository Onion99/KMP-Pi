package pi.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import pi.agent.core.AgentEvent
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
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

class AgentSessionTest {
    @Test
    fun restoredModelMetadataPreservesToolsAndLeavesTheRequestModelWithTheHost() = runTest {
        val storage = MemoryStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        original.append(original.snapshot().position, "user", 2, Message.User("Previous input"))
        val recordedCall = call("recorded")
        val assistant = Message.Assistant(listOf(recordedCall), StopReason.ToolUse)
        original.appendToolIntent(original.snapshot().position, "intent", 3, assistant)
        val recordedModel = fixtureModel.copy(provider = "recorded-provider", id = "recorded-model")
        original.appendModelChange(original.snapshot().position, "model", 4, recordedModel)
        val result = Message.ToolResult(recordedCall.id, recordedCall.name, listOf(ContentBlock.Text("Known")), durationMs = 17)
        original.appendToolResult(original.snapshot().position, "result", 5, "intent", result)
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Continued"))
        }
        val tool = recordTool { error("Historical calls must not execute") }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        assertEquals(recordedModel, session.project().lastModelChange)
        assertEquals(RunStopReason.Completed, session.prompt("Next").accepted().awaitResult().reason)
        val request = requests.single()
        assertEquals(fixtureModel, request.model)
        assertEquals(listOf(Message.User("Previous input"), assistant, result, Message.User("Next")), request.messages)
        assertTrue(session.project().unconfirmedToolCalls.isEmpty())
        assertEquals(recordedModel, session.project().lastModelChange)
        assertEquals(session.project(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
    }

    @Test
    fun restoredLegacyBatchesDoNotBorrowResultsFromAnOmittedAssistant() = runTest {
        val storage = MemoryStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        val reused = call("reused")
        val assistant = Message.Assistant(listOf(reused), StopReason.ToolUse)
        original.append(original.snapshot().position, "earlier", 2, assistant)
        original.append(original.snapshot().position, "later", 3, assistant)
        original.append(original.snapshot().position, "result", 4, Message.ToolResult(
            reused.id, reused.name, listOf(ContentBlock.Text("Later batch only")),
        ))
        original.appendContextEdit(original.snapshot().position, "omit", 5, "later", null)
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Continued"))
        }
        val tool = recordTool { error("Historical calls must not execute") }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        assertEquals(RunStopReason.Completed, session.prompt("Next").accepted().awaitResult().reason)
        val messages = requests.single().messages
        assertEquals(3, messages.size)
        assertEquals(assistant, messages.first())
        assertEquals(Message.User("Next"), messages.last())
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(messages[1]).failure?.kind)
        assertEquals(listOf(UnconfirmedToolCall("earlier", reused)), session.project().unconfirmedToolCalls)
        assertEquals(session.project(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
    }

    @Test
    fun restoredSessionUsesEditedContextAndPreservesRawRecoveryDiagnostics() = runTest {
        val storage = MemoryStorage()
        val original = SessionLog.create(storage, "session", "workspace", 1)
        original.append(original.snapshot().position, "user", 2, Message.User("Original input"))
        val pending = call("pending")
        original.appendToolIntent(original.snapshot().position, "intent", 3, Message.Assistant(listOf(pending), StopReason.ToolUse))
        original.appendContextEdit(original.snapshot().position, "omit", 4, "intent", null)
        original.appendContextEdit(original.snapshot().position, "replace", 5, "user", "Edited input")
        val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(answer("Continued"))
        }
        val tool = recordTool { error("Historical calls must not execute") }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        assertEquals(listOf(Message.User("Edited input")), session.agentState().messages)
        assertEquals(listOf(UnconfirmedToolCall("intent", pending)), session.project().unconfirmedToolCalls)
        assertEquals(RunStopReason.Completed, session.prompt("Next").accepted().awaitResult().reason)
        assertEquals(listOf(Message.User("Edited input"), Message.User("Next")), requests.single().messages)
        assertEquals(Message.User("Original input"), session.snapshot().entries.first().payload)
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(session.project(), restored.project())
        assertEquals(listOf(UnconfirmedToolCall("intent", pending)), restored.project().unconfirmedToolCalls)
    }

    @Test
    fun plansWithTheCurrentRegistryAndOnlyUsageFromTheCurrentAttachment() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val oldPrompt = log.append(log.snapshot().position, "old-user", 2, Message.User("Old prompt"))
        log.append(
            oldPrompt,
            "old-reply",
            3,
            answer("Old reply").message.copy(usage = Usage(totalTokens = 1000)),
        )
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(ModelEvent.Finished(answer("New reply").message.copy(usage = Usage(totalTokens = 100))))
        }
        val tool = recordTool { error("Planning should not invoke tools") }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val budget = ContextBudget(100, 10, 10)

        val before = session.planContext(budget)
        assertTrue(requests.isEmpty())
        assertTrue(before.estimate.toolSchemaTokens > 0)
        assertNull(before.estimate.providerTokens)
        assertNull(before.cut)

        assertEquals(RunStopReason.Completed, session.prompt("New prompt").accepted().awaitResult().reason)
        assertEquals(listOf(tool.definition), requests.single().tools)
        val plan = session.planContext(budget)
        val snapshot = session.snapshot()
        assertEquals(snapshot.position, plan.position)
        assertEquals(100L, plan.estimate.contextTokens)
        assertEquals(100L, plan.estimate.providerTokens)
        assertEquals(before.estimate.toolSchemaTokens, plan.estimate.toolSchemaTokens)
        assertEquals(snapshot.activeBranch[2].id, assertNotNull(plan.cut).firstKeptEntryId)
        assertEquals(1, requests.size)

        val switched = AgentSession.attach(this, log, provider, fixtureModel.copy(id = "other"))
        val newModel = switched.planContext(budget)
        assertEquals(0L, newModel.estimate.toolSchemaTokens)
        assertNull(newModel.estimate.providerTokens)
        assertNull(newModel.cut)
        assertEquals(snapshot, switched.snapshot())
    }

    @Test
    fun waitsForIntentAndResultCommitsBeforeStartingMoreWork() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val intentWriting = CompletableDeferred<Unit>()
        val resultWriting = CompletableDeferred<Unit>()
        val saveIntent = CompletableDeferred<Unit>()
        val saveResult = CompletableDeferred<Unit>()
        var writes = 0
        storage.beforeAccess = {
            when (++writes) {
                2 -> {
                    intentWriting.complete(Unit)
                    saveIntent.await()
                }
                3 -> {
                    resultWriting.complete(Unit)
                    saveResult.await()
                }
            }
        }

        val user = Message.User("Start")
        val queued = Message.User("Steering")
        val assistant = Message.Assistant(listOf(call("first")), StopReason.Stop)
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(if (requests.size == 1) ModelEvent.Finished(assistant) else answer("Done"))
        }
        var executions = 0
        val tool = recordTool { context ->
            assertEquals("first", context.toolCallId)
            executions++
            ToolResult(listOf(ContentBlock.Text("Saved")))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.promptWithOrderedEvents(user).accepted()
        val events = async { run.events.toList() }
        try {
            intentWriting.await()
            assertEquals(0, executions)
            assertEquals(listOf(user), requests.single().messages)
            assertEquals(PromptResult.Busy(run.id), session.prompt("Try another run"))
            assertNull(session.agentState().activeRun?.activeTool)
            assertTrue(session.steer(run.id, queued))
            saveIntent.complete(Unit)

            resultWriting.await()
            assertEquals(1, executions)
            assertEquals(1, requests.size)
            assertFalse(events.isCompleted)
            saveResult.complete(Unit)

            val result = run.awaitResult()
            val snapshot = session.snapshot()
            val savedResult = assertIs<Message.ToolResult>(snapshot.entries[2].payload)
            assertEquals(RunStopReason.Completed, result.reason)
            assertEquals(
                listOf(Kind.MESSAGE, Kind.TOOL_INTENT, Kind.TOOL_RESULT, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END),
                snapshot.entries.map { it.kind },
            )
            assertEquals(snapshot.entries[1].id, snapshot.entries[2].intentId)
            assertEquals(listOf(user, assistant, savedResult, queued), requests[1].messages)
            assertEquals(result.messages, snapshot.entries.dropLast(1).map { it.payload })
            assertEquals(result, assertIs<AgentEvent.RunEnded>(events.await().last()).result)
            assertEquals(snapshot, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
        } finally {
            saveIntent.complete(Unit)
            saveResult.complete(Unit)
        }
    }

    @Test
    fun intentWriteFailureBlocksToolExecutionAndRequiresReopen() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        var writes = 0
        storage.beforeAccess = {
            if (++writes == 2) throw SessionLogException(SessionLogException.Code.CONFLICT, "Fixture conflict")
        }
        var executions = 0
        val tool = recordTool {
            executions++
            ToolResult(emptyList())
        }
        val provider = ModelProvider {
            flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("pending")), StopReason.ToolUse)))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.prompt("Start").accepted()

        assertIs<RunStopReason.InternalError>(run.awaitResult().reason)
        assertEquals(0, executions)
        assertTrue(run.events.toList().none { it is AgentEvent.ToolStarted })
        assertEquals(Message.User("Start"), session.snapshot().entries.single().payload)
        assertEquals(SessionLogException.Code.CONFLICT, session.persistenceFailure?.code)
        assertEquals(session.persistenceFailure, assertFailsWith<SessionLogException> { session.prompt("Retry") })
        assertEquals(2, writes)
    }

    @Test
    fun resultWriteFailureStopsBeforeTheNextToolOrModelRequest() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        var writes = 0
        storage.beforeAccess = {
            if (++writes == 3) throw SessionLogException(SessionLogException.Code.IO, "Fixture write failure")
        }
        val calls = listOf(call("first"), call("second"))
        val executed = mutableListOf<String>()
        val tool = recordTool { context ->
            executed.add(context.toolCallId)
            ToolResult(listOf(ContentBlock.Text("Performed")))
        }
        var requests = 0
        val provider = ModelProvider {
            requests++
            flowOf(ModelEvent.Finished(Message.Assistant(calls, StopReason.ToolUse)))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.prompt("Start").accepted()

        assertIs<RunStopReason.InternalError>(run.awaitResult().reason)
        assertEquals(listOf("first"), executed)
        assertEquals(1, requests)
        assertEquals(SessionLogException.Code.IO, session.persistenceFailure?.code)
        assertEquals(3, writes)
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val intent = restored.snapshot().entries.last()
        assertEquals(Kind.TOOL_INTENT, intent.kind)
        assertEquals(calls.map { UnconfirmedToolCall(intent.id, it) }, restored.project().unconfirmedToolCalls)
    }

    @Test
    fun cancellationWaitsForAnAlreadyCompletedToolResultToCommit() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val resultWriting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        storage.beforeAccess = {
            if (++writes == 3) {
                resultWriting.complete(Unit)
                release.await()
            }
        }
        val tool = recordTool { ToolResult(listOf(ContentBlock.Text("Known outcome"))) }
        var requests = 0
        val provider = ModelProvider {
            requests++
            flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("finished")), StopReason.ToolUse)))
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        val run = session.prompt("Start").accepted()

        try {
            resultWriting.await()
            val abort = async(start = CoroutineStart.UNDISPATCHED) { session.abortAndJoin(run.id) }
            assertFalse(abort.isCompleted)
            assertEquals(1, requests)
            release.complete(Unit)
            val result = assertNotNull(abort.await())
            assertEquals(RunStopReason.Cancelled, result.reason)
            assertEquals(result.messages.last(), session.snapshot().entries.dropLast(1).last().payload)
            assertTrue(session.project().unconfirmedToolCalls.isEmpty())
            assertEquals(1, requests)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun persistsAnInterruptedAssistantDraftBeforeSettling() = runTest {
        val storage = MemoryStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val started = CompletableDeferred<Unit>()
        val draftWriting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        storage.beforeAccess = {
            if (++writes == 2) {
                draftWriting.complete(Unit)
                release.await()
            }
        }
        val provider = ModelProvider {
            flow {
                emit(ModelEvent.TextDelta(0, "Partial reply"))
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel)
        val prompt = Message.User("Start")
        val run = session.prompt(prompt).accepted()

        try {
            started.await()
            val abort = async(start = CoroutineStart.UNDISPATCHED) { session.abortAndJoin(run.id) }
            draftWriting.await()
            assertFalse(abort.isCompleted)
            assertEquals(PromptResult.Busy(run.id), session.prompt("Wait for the draft"))
            assertFalse(session.followUp(run.id, Message.User("Too late")))
            release.complete(Unit)

            val result = assertNotNull(abort.await())
            assertEquals(RunStopReason.Cancelled, result.reason)
            val draft = Message.Assistant(listOf(ContentBlock.Text("Partial reply")), StopReason.Aborted)
            assertEquals(listOf(prompt, draft), session.snapshot().entries.dropLast(1).map { it.payload })
            assertEquals(listOf(prompt), session.project().messages)
            assertEquals(result, assertIs<AgentEvent.RunEnded>(run.events.toList().last()).result)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun resumesTheSelectedBranchAndProjectsInterruptedToolOutcomesOnLaterRequests() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val stable = Message.User("Selected branch")
        val root = log.append(log.snapshot().position, "selected", 2, stable)
        val other = log.append(root, "other", 3, Message.User("Discarded branch"))
        log.setLeaf(other, "selected")

        val call = call("interrupted")
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            flowOf(if (requests.size == 1) ModelEvent.Finished(assistant) else answer("Resumed"))
        }
        val started = CompletableDeferred<Unit>()
        var executions = 0
        val tool = recordTool {
            executions++
            started.complete(Unit)
            awaitCancellation()
        }
        val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
        assertEquals(listOf(stable), session.agentState().messages)
        val prompt = Message.User("Start")
        val run = session.prompt(prompt).accepted()

        started.await()
        val cancelled = assertNotNull(session.abortAndJoin(run.id))
        assertEquals(RunStopReason.Cancelled, cancelled.reason)
        assertEquals(ToolFailure.Kind.CANCELLED, assertIs<Message.ToolResult>(cancelled.messages.last()).failure?.kind)
        assertEquals(listOf(stable, prompt), requests.single().messages)
        val intent = session.snapshot().activeBranch.last { it.kind == Kind.TOOL_INTENT }
        assertEquals(Kind.TOOL_INTENT, intent.kind)
        val projection = session.project()
        assertEquals(listOf(UnconfirmedToolCall(intent.id, call)), projection.unconfirmedToolCalls)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages.last()).failure?.kind)

        val resume = Message.User("Resume")
        val next = session.prompt(resume).accepted()
        assertEquals(RunStopReason.Completed, next.awaitResult().reason)
        assertEquals(projection.messages + resume, requests[1].messages)
        assertEquals(1, executions)
    }
}

internal class MemoryStorage : SessionStorage {
    var bytes = ByteArray(0)
        private set
    var beforeAccess: suspend () -> Unit = {}

    override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
        beforeAccess()
        return action(object : SessionFile {
            private var offset = 0
            override val size: Long get() = bytes.size.toLong()

            override fun read(buffer: ByteArray): Int {
                val count = minOf(buffer.size, bytes.size - offset)
                if (count == 0) return -1
                bytes.copyInto(buffer, startIndex = offset, endIndex = offset + count)
                offset += count
                return count
            }

            override fun append(bytes: ByteArray) {
                this@MemoryStorage.bytes += bytes
            }

            override fun truncate(size: Long) {
                bytes = bytes.copyOf(size.toInt())
            }
        })
    }
}
