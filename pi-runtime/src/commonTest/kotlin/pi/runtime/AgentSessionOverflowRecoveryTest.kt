package pi.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import pi.agent.core.AgentEvent
import pi.agent.core.PendingInputs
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
import pi.ai.ToolFailure
import pi.ai.Usage
import pi.session.ContextBudget
import pi.session.RunOutcome
import pi.session.SessionFile
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage

class AgentSessionOverflowRecoveryTest {
    private val generousBudget = ContextBudget(10_000, 64, 5_000)

    @Test
    fun requiresExplicitHostEnablementAndValidBudgetPolicy() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val before = log.snapshot()
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")
        var requests = 0
        val provider = ModelProvider {
            requests++
            flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
        }
        assertFailsWith<IllegalArgumentException> {
            AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = null, overflowRecovery = true)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = generousBudget, overflowRecovery = true, maxOutputTokens = 10_001)
        }

        val disabled = AgentSession.attach(this, log, provider, fixtureModel, automaticCompactionBudget = generousBudget)
        assertFalse(disabled.overflowRecoveryEnabled)
        val run = assertIs<SessionPromptResult.Accepted>(disabled.promptWithSessionEvents(Message.User("Latest"))).run
        val settled = run.awaitSettled()
        assertEquals(RunStopReason.ModelError(overflow), settled.result.reason)
        assertNull(run.recoveryCompaction)
        assertEquals(1, requests)
        assertEquals(listOf(Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END), log.snapshot().entries.drop(before.entries.size).map { it.kind })

        val other = fixtureModel.copy(id = "next")
        assertFailsWith<IllegalArgumentException> { disabled.setModel(other, provider, null, overflowRecovery = true) }
        disabled.setModel(other, provider, generousBudget, overflowRecovery = true)
        assertTrue(disabled.overflowRecoveryEnabled)
        disabled.setModel(fixtureModel, provider, generousBudget)
        assertFalse(disabled.overflowRecoveryEnabled)
    }

    @Test
    fun recoversFromContextOverflowAfterToolExecutionWithoutReplayingSideEffects() = runTest {
        val storage = MemoryStorage()
        val log = seedTwoTurnHistory(storage)
        val overflow = ModelFailure.Provider("prompt is too long: 12000 > 10000", "invalid_request")
        var sideEffects = 0
        val tool = recordTool {
            sideEffects++
            ToolResult(listOf(ContentBlock.Text("recorded-$sideEffects")))
        }
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            when (requests.size) {
                1 -> flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("side-effect-1")), StopReason.ToolUse)))
                2 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                3 -> flowOf(answer("Older work compacted."))
                4 -> flowOf(answer("Completed after recovery"))
                else -> error("Unexpected request ${requests.size}: $request")
            }
        }
        val session = AgentSession.attach(
            this, log, provider, fixtureModel, ToolRegistry(listOf(tool)),
            automaticCompactionBudget = generousBudget, overflowRecovery = true,
        )
        val prompt = Message.User("Run tool then answer")
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(prompt, pendingEventLimit = 4)).run
        val events = run.events.toList()
        val settled = assertIs<SessionSettled>(events.last())

        assertEquals(1, sideEffects)
        assertEquals(RunStopReason.Completed, settled.result.reason)
        assertEquals(run.id, settled.result.runId)
        assertEquals(3, settled.result.turns)
        assertEquals(answer("Completed after recovery").message, settled.result.messages.last())
        assertEquals(settled, run.awaitSettled())
        assertIs<CompactionResult.Applied>(run.recoveryCompaction)

        val compactions = events.filterIsInstance<SessionEvent.Compaction>()
        assertEquals(listOf(SessionEvent.Compaction(assertIs<CompactionResult.Applied>(run.recoveryCompaction), willRetry = true)), compactions)
        val runEndedEvents = events.filterIsInstance<SessionEvent.Agent>().map { it.event }.filterIsInstance<AgentEvent.RunEnded>()
        assertEquals(2, runEndedEvents.size)
        assertEquals(RunStopReason.ModelError(overflow), runEndedEvents[0].result.reason)
        assertEquals(RunStopReason.Completed, runEndedEvents[1].result.reason)

        assertTrue(requests[2].tools.isEmpty())
        val summaryInput = assertIs<Message.User>(requests[2].messages.last()).text
        assertTrue("Older user prompt" in summaryInput)
        assertFalse("Run tool then answer" in summaryInput)
        assertEquals(listOf(tool.definition), requests[3].tools)
        val recordedResult = assertIs<Message.ToolResult>(requests[3].messages.last())
        assertTrue((recordedResult.durationMs ?: -1L) >= 0L)
        assertEquals(
            listOf(
                Message.User("Summary of earlier conversation\n\nOlder work compacted."),
                prompt,
                Message.Assistant(listOf(call("side-effect-1")), StopReason.ToolUse),
                Message.ToolResult("side-effect-1", "record", listOf(ContentBlock.Text("recorded-1")), durationMs = recordedResult.durationMs),
            ),
            requests[3].messages,
        )

        val entries = session.snapshot().entries
        assertEquals(1, entries.count { it.runStart != null && it.id == entries.first { e -> e.runStart != null }.id })
        assertEquals(1, entries.count { it.kind == Kind.RUN_END })
        val end = assertNotNull(entries.last().runEnd)
        assertEquals(RunOutcome.COMPLETED, end.outcome)
        assertEquals(3, end.turns)

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertTrue(reopened.project().runDiagnostics.isEmpty())
        assertTrue(reopened.project().unconfirmedToolCalls.isEmpty())
        assertEquals(session.project(), reopened.project())
    }

    @Test
    fun recoversFromRecoverableAndZeroOutputLengthStopsWhileIgnoringOutputCapLength() = runTest {
        val truncatedStorage = MemoryStorage()
        val truncatedLog = seedTwoTurnHistory(truncatedStorage)
        var toolExecutions = 0
        val tool = recordTool {
            toolExecutions++
            ToolResult(listOf(ContentBlock.Text("unexpected")))
        }
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            when (requests.size) {
                1 -> flowOf(ModelEvent.Finished(Message.Assistant(
                    listOf(ContentBlock.Text("partial"), call("truncated-call")),
                    StopReason.Length,
                    Usage(inputTokens = 120, outputTokens = 8),
                )))
                2 -> flowOf(answer("Compacted earlier"))
                3 -> flowOf(answer("Retried success"))
                else -> error("Unexpected request")
            }
        }
        val session = AgentSession.attach(
            this, truncatedLog, provider, fixtureModel, ToolRegistry(listOf(tool)),
            automaticCompactionBudget = generousBudget, overflowRecovery = true,
        )
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Current prompt"))).run
        val settled = run.awaitSettled()
        assertEquals(RunStopReason.Completed, settled.result.reason)
        assertEquals(0, toolExecutions)
        assertEquals(
            listOf(Message.User("Summary of earlier conversation\n\nCompacted earlier"), Message.User("Current prompt")),
            requests[2].messages,
        )

        // Zero-output full-context length stop with reservedOutputTokens = 0.
        val zeroLog = seedTwoTurnHistory(MemoryStorage())
        var zeroCalls = 0
        val zeroSession = AgentSession.attach(
            this, zeroLog, ModelProvider {
                when (++zeroCalls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Length, Usage(inputTokens = 99, outputTokens = 0))))
                    2 -> flowOf(answer("Compacted zero-output"))
                    else -> flowOf(answer("Recovered zero-output"))
                }
            },
            fixtureModel,
            automaticCompactionBudget = ContextBudget(100, 0, 10),
            overflowRecovery = true,
        )
        assertEquals(
            RunStopReason.Completed,
            assertIs<SessionPromptResult.Accepted>(zeroSession.promptWithSessionEvents(Message.User("Trigger"))).run.awaitSettled().result.reason,
        )
        assertEquals(3, zeroCalls)

        // Output reaching maxOutputTokens or missing usage is not retried as context overflow.
        for (usage in listOf(Usage(inputTokens = 50, outputTokens = 64), null)) {
            val normalLog = seedTwoTurnHistory(MemoryStorage())
            var calls = 0
            val normal = AgentSession.attach(
                this, normalLog, ModelProvider {
                    calls++
                    flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("capped")), StopReason.Length, usage)))
                },
                fixtureModel,
                automaticCompactionBudget = generousBudget,
                overflowRecovery = true,
            )
            val result = assertIs<SessionPromptResult.Accepted>(normal.promptWithSessionEvents(Message.User("Cap"))).run
            assertEquals(RunStopReason.Length, result.awaitSettled().result.reason)
            assertNull(result.recoveryCompaction)
            assertEquals(1, calls)
        }
    }

    @Test
    fun retriesOverflowAtMostOncePerPromptAndResetsBudgetForNextPrompt() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")
        var calls = 0
        val session = AgentSession.attach(
            this, log, ModelProvider {
                when (++calls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    2 -> flowOf(answer("First summary"))
                    3 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    4 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    5 -> flowOf(answer("Second summary"))
                    else -> flowOf(answer("Second prompt succeeded"))
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val firstRun = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("First"))).run
        val firstEvents = firstRun.events.toList()
        val firstSettled = assertIs<SessionSettled>(firstEvents.last())
        assertEquals(RunStopReason.ModelError(overflow), firstSettled.result.reason)
        assertEquals(2, firstSettled.result.turns)
        assertEquals(3, calls)
        assertEquals(1, firstEvents.filterIsInstance<SessionEvent.Compaction>().size)
        assertEquals(1, log.snapshot().entries.count { it.kind == Kind.COMPACTION })
        assertEquals(RunOutcome.MODEL_ERROR, log.snapshot().entries.last().runEnd?.outcome)

        val secondRun = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Second"))).run
        assertEquals(RunStopReason.Completed, secondRun.awaitSettled().result.reason)
        assertEquals(6, calls)
    }

    @Test
    fun skipsRecoveryWithoutContextEditWhenOnlyOneUserTurnExists() = runTest {
        val log = SessionLog.create(MemoryStorage(), "session", "workspace", 1)
        val overflow = ModelFailure.Provider("Too large", "context_length_exceeded")
        val session = AgentSession.attach(
            this, log, ModelProvider {
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("partial")), StopReason.Length, Usage(10, 1))))
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Single turn"))).run
        val events = run.events.toList()
        val settled = assertIs<SessionSettled>(events.last())
        assertEquals(RunStopReason.Length, settled.result.reason)
        val compactionEvent = events.filterIsInstance<SessionEvent.Compaction>().single()
        assertIs<CompactionResult.Skipped>(compactionEvent.result)
        assertFalse(compactionEvent.willRetry)
        assertTrue(log.snapshot().entries.none { it.kind == Kind.CONTEXT_EDIT || it.kind == Kind.COMPACTION })
        assertEquals(RunOutcome.LENGTH, log.snapshot().entries.last().runEnd?.outcome)
        assertFalse(overflow.message.isBlank())
    }

    @Test
    fun preservesOmissionAndAllQueuedInputsWhenRecoverySummaryFails() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val summaryStarted = CompletableDeferred<Unit>()
        val releaseSummary = CompletableDeferred<Unit>()
        val overflow = ModelFailure.Provider("Too large", "context_length_exceeded")
        val summaryFailure = ModelFailure.Provider("Summary unavailable", "unavailable")
        var calls = 0
        val provider = ModelProvider {
            when (++calls) {
                1 -> flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("truncated")), StopReason.Length, Usage(100, 1))))
                2 -> flow {
                    summaryStarted.complete(Unit)
                    releaseSummary.await()
                    emit(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(summaryFailure))))
                }
                else -> error("Unexpected request")
            }
        }
        val session = AgentSession.attach(
            this, log, provider, fixtureModel, automaticCompactionBudget = generousBudget, overflowRecovery = true,
        )
        val recoverySteer = Message.User("Steer during recovery")
        val recoveryFollowUp = Message.User("FollowUp during recovery")
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Current"))).run
        val events = async { run.events.toList() }
        summaryStarted.await()
        assertTrue(session.isCompacting)
        assertEquals(SessionPromptResult.Busy(run.id), session.promptWithSessionEvents(Message.User("Busy")))
        assertEquals(PromptResult.Busy(run.id), session.prompt("Busy"))
        assertEquals(CompactionResult.Busy, session.compact(generousBudget))
        assertFailsWith<IllegalStateException> { session.setModel(fixtureModel, provider, generousBudget) }
        assertFailsWith<IllegalStateException> { session.setLeaf(null) }
        assertTrue(session.steer(run.id, recoverySteer))
        assertTrue(session.followUp(run.id, recoveryFollowUp))
        assertEquals(2, session.pendingInputCount())
        releaseSummary.complete(Unit)

        val settled = run.awaitSettled()
        assertEquals(RunStopReason.Length, settled.result.reason)
        assertEquals(PendingInputs(listOf(recoverySteer), listOf(recoveryFollowUp)), settled.result.pendingInputs)
        val compactionEvent = events.await().filterIsInstance<SessionEvent.Compaction>().single()
        assertEquals(CompactionResult.Failed(summaryFailure), compactionEvent.result)
        assertFalse(compactionEvent.willRetry)
        assertEquals(session.project().messages, session.agentState().messages)
        assertFalse(session.agentState().messages.any { it is Message.Assistant && it.stopReason == StopReason.Length })
        val end = assertNotNull(log.snapshot().entries.last().runEnd)
        assertEquals(RunOutcome.LENGTH, end.outcome)
        assertEquals(listOf(recoverySteer), end.pendingSteering)
        assertEquals(listOf(recoveryFollowUp), end.pendingFollowUp)
        assertTrue(log.snapshot().entries.none { it.kind == Kind.COMPACTION })
        assertTrue(log.snapshot().entries.any { it.kind == Kind.CONTEXT_EDIT && it.contextEdit?.omit == true })
    }

    @Test
    fun carriesAttempt1AndRecoveryQueuesIntoRetryAndHandlesCancellationBoundaries() = runTest {
        // Subcase A: Queues from Attempt 1 and Recovery Compaction both feed Attempt 2 in FIFO order.
        val log = seedTwoTurnHistory(MemoryStorage())
        val attempt1Streaming = CompletableDeferred<Unit>()
        val releaseAttempt1 = CompletableDeferred<Unit>()
        val summaryStarted = CompletableDeferred<Unit>()
        val releaseSummary = CompletableDeferred<Unit>()
        val requests = mutableListOf<ModelRequest>()
        val overflow = ModelFailure.Provider("Too large", "context_length_exceeded")
        val session = AgentSession.attach(
            this, log, ModelProvider { request ->
                requests.add(request)
                when (requests.size) {
                    1 -> flow {
                        attempt1Streaming.complete(Unit)
                        releaseAttempt1.await()
                        emit(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    }
                    2 -> flow {
                        summaryStarted.complete(Unit)
                        releaseSummary.await()
                        emit(answer("Compacted"))
                    }
                    3 -> flowOf(answer("Steered reply"))
                    else -> flowOf(answer("Followed-up reply"))
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val s1 = Message.User("Steer 1")
        val s2 = Message.User("Steer 2")
        val f1 = Message.User("Follow 1")
        val f2 = Message.User("Follow 2")
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
        attempt1Streaming.await()
        assertTrue(session.steer(run.id, s1))
        assertTrue(session.followUp(run.id, f1))
        releaseAttempt1.complete(Unit)
        summaryStarted.await()
        assertTrue(session.steer(run.id, s2))
        assertTrue(session.followUp(run.id, f2))
        assertEquals(4, session.pendingInputCount())
        releaseSummary.complete(Unit)
        val settled = run.awaitSettled()
        assertEquals(RunStopReason.Completed, settled.result.reason)
        assertTrue(settled.result.pendingInputs.steering.isEmpty())
        assertTrue(settled.result.pendingInputs.followUp.isEmpty())
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nCompacted"), Message.User("Start"), s1), requests[2].messages)
        assertEquals(f2, requests.last().messages.last())

        // Subcase B: abortAndJoin during recovery summary awaits provider cleanup and persists CANCELLED + pending queues.
        val cancelLog = seedTwoTurnHistory(MemoryStorage())
        val cancelSummaryStarted = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var calls = 0
        val cancelSession = AgentSession.attach(
            this, cancelLog, ModelProvider {
                when (++calls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    else -> flow {
                        try {
                            cancelSummaryStarted.complete(Unit)
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleanupStarted.complete(Unit)
                                releaseCleanup.await()
                            }
                        }
                    }
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val abortedRun = assertIs<SessionPromptResult.Accepted>(cancelSession.promptWithSessionEvents(Message.User("Abort me"))).run
        val abortEvents = async { abortedRun.events.toList() }
        cancelSummaryStarted.await()
        val queued = Message.User("Keep me")
        assertTrue(cancelSession.steer(abortedRun.id, queued))
        val aborting = async(start = CoroutineStart.UNDISPATCHED) { cancelSession.abortAndJoin(abortedRun.id) }
        cleanupStarted.await()
        assertFalse(aborting.isCompleted)
        releaseCleanup.complete(Unit)
        val abortedResult = assertNotNull(aborting.await())
        assertEquals(RunStopReason.Cancelled, abortedResult.reason)
        assertEquals(listOf(queued), abortedResult.pendingInputs.steering)
        val settledAbort = assertIs<SessionSettled>(abortEvents.await().last())
        assertTrue(settledAbort.aborted)
        assertEquals(RunOutcome.CANCELLED, cancelLog.snapshot().entries.last().runEnd?.outcome)
        assertEquals(listOf(queued), cancelLog.snapshot().entries.last().runEnd?.pendingSteering)
        assertTrue(cancelLog.snapshot().entries.none { it.kind == Kind.COMPACTION })

        // Subcase C: abortAndJoin during NonCancellable compaction write completes compaction but skips Attempt 2.
        val writeStorage = MemoryStorage()
        val writeLog = seedTwoTurnHistory(writeStorage)
        val writeEntering = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        var writeCount = 0
        var writeCalls = 0
        writeStorage.beforeAccess = {
            if (++writeCount == 4) { // 1: user, 2: error assistant, 3: context_edit, 4: compaction
                writeEntering.complete(Unit)
                releaseWrite.await()
            }
        }
        val writeSession = AgentSession.attach(
            this, writeLog, ModelProvider {
                when (++writeCalls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    2 -> flowOf(answer("Committed summary"))
                    else -> error("Attempt 2 must not start after abort during compaction write")
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val writeRun = assertIs<SessionPromptResult.Accepted>(writeSession.promptWithSessionEvents(Message.User("Commit then cancel"))).run
        val writeEvents = async { writeRun.events.toList() }
        writeEntering.await()
        val writeAbort = async(start = CoroutineStart.UNDISPATCHED) { writeSession.abortAndJoin(writeRun.id) }
        assertFalse(writeAbort.isCompleted)
        releaseWrite.complete(Unit)
        assertEquals(RunStopReason.Cancelled, writeAbort.await()?.reason)
        val compEvent = writeEvents.await().filterIsInstance<SessionEvent.Compaction>().single()
        assertIs<CompactionResult.Applied>(compEvent.result)
        assertFalse(compEvent.willRetry)
        assertTrue(writeLog.snapshot().entries.any { it.kind == Kind.COMPACTION })
        assertEquals(RunOutcome.CANCELLED, writeLog.snapshot().entries.last().runEnd?.outcome)
    }

    @Test
    fun handlesScopeCancellationOrderedBackpressureAndPersistenceFailures() = runTest {
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")

        // Scope cancellation during recovery compaction settles cleanly with CANCELLED and run_end.
        val scopeLog = seedTwoTurnHistory(MemoryStorage())
        val summaryBlocked = CompletableDeferred<Unit>()
        val scopeOwner = CoroutineScope(coroutineContext + SupervisorJob())
        var scopeCalls = 0
        val scopedSession = AgentSession.attach(
            scopeOwner, scopeLog, ModelProvider {
                if (++scopeCalls == 1) {
                    flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                } else {
                    flow {
                        summaryBlocked.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val scopedRun = assertIs<SessionPromptResult.Accepted>(scopedSession.promptWithSessionEvents(Message.User("Closing"))).run
        summaryBlocked.await()
        scopeOwner.cancel()
        val scopedSettled = scopedRun.awaitSettled()
        assertTrue(scopedSettled.aborted)
        assertEquals(RunOutcome.CANCELLED, scopeLog.snapshot().entries.last().runEnd?.outcome)

        // Ordered backpressure (pendingEventLimit = 1): leaving early cancels Attempt 2 and settles with Cancelled.
        val bpLog = seedTwoTurnHistory(MemoryStorage())
        var bpCalls = 0
        val bpSession = AgentSession.attach(
            this, bpLog, ModelProvider {
                when (++bpCalls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    2 -> flowOf(answer("Summary"))
                    else -> flow {
                        emit(ModelEvent.TextDelta(0, "draft"))
                        awaitCancellation()
                    }
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val bpRun = assertIs<SessionPromptResult.Accepted>(bpSession.promptWithSessionEvents(Message.User("Backpressure"), pendingEventLimit = 1)).run
        val gotRetryDelta = bpRun.events.first {
            it is SessionEvent.Agent && it.event is AgentEvent.MessageUpdated
        }
        assertIs<SessionEvent.Agent>(gotRetryDelta)
        assertTrue(bpRun.awaitSettled().aborted)
        assertEquals(RunOutcome.CANCELLED, bpLog.snapshot().entries.last().runEnd?.outcome)

        // Ordered abortAndJoin while backed up delivers RunEnded and SessionSettled.
        val backedLog = seedTwoTurnHistory(MemoryStorage())
        var backedCalls = 0
        val retryStarted = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val backedSession = AgentSession.attach(
            this, backedLog, ModelProvider {
                when (++backedCalls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    2 -> flowOf(answer("Summary"))
                    else -> flow {
                        retryStarted.complete(Unit)
                        emit(ModelEvent.TextDelta(0, "queued"))
                        awaitCancellation()
                    }
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val backedRun = assertIs<SessionPromptResult.Accepted>(
            backedSession.promptWithSessionEvents(Message.User("Backed abort"), pendingEventLimit = 1),
        ).run
        val collected = async {
            val out = mutableListOf<SessionEvent>()
            backedRun.events.collect { event ->
                out.add(event)
                if (event is SessionEvent.Compaction) allowDrain.await()
            }
            out
        }
        retryStarted.await()
        assertEquals(RunStopReason.Cancelled, backedSession.abortAndJoin(backedRun.id)?.reason)
        allowDrain.complete(Unit)
        val backedEvents = collected.await()
        assertIs<SessionSettled>(backedEvents.last())
        assertTrue(assertIs<SessionSettled>(backedEvents.last()).aborted)

        // Write failure during recovery appendContextEdit (access 6) or appendCompaction (access 7) requires reopen.
        for (failAt in listOf(6, 7)) {
            val failBacking = MemoryStorage()
            var failAccess = 0
            val failStorage = object : SessionStorage {
                override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                    if (++failAccess == failAt) throw SessionLogException(SessionLogException.Code.IO, "disk full")
                    return failBacking.withExclusiveFile(create, action)
                }
            }
            val failLog = seedTwoTurnHistory(failStorage)
            var failCalls = 0
            val failSession = AgentSession.attach(
                this, failLog, ModelProvider {
                    when (++failCalls) {
                        1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                        2 -> flowOf(answer("Summary"))
                        else -> error("Must not retry after recovery write failure")
                    }
                },
                fixtureModel,
                automaticCompactionBudget = generousBudget,
                overflowRecovery = true,
            )
            val failRun = assertIs<SessionPromptResult.Accepted>(failSession.promptWithSessionEvents(Message.User("Fail write"))).run
            val failSettled = failRun.awaitSettled()
            assertIs<RunStopReason.InternalError>(failSettled.result.reason)
            assertNotNull(failSession.persistenceFailure)
            assertFailsWith<SessionLogException> { failSession.promptWithSessionEvents(Message.User("Blocked")) }
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(failBacking)).log
            assertTrue(reopened.project().runDiagnostics.isNotEmpty())
            assertContentEquals(failBacking.bytes, failBacking.bytes)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retainsCompactingStateAcrossImmediateOverflowAndDeliversFollowUpOnlyRetry() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val overflow = ModelFailure.Provider("prompt is too long", "invalid_request")
        val summaryStarted = CompletableDeferred<Unit>()
        val releaseSummary = CompletableDeferred<Unit>()
        val retryStarted = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val requests = mutableListOf<ModelRequest>()
        val scope = CoroutineScope(coroutineContext + SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val session = AgentSession.attach(
                scope, log, ModelProvider { request ->
                    requests.add(request)
                    when (requests.size) {
                        1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                        2 -> flow {
                            summaryStarted.complete(Unit)
                            releaseSummary.await()
                            emit(answer("Compacted synchronously"))
                        }
                        3 -> flow {
                            retryStarted.complete(Unit)
                            releaseRetry.await()
                            emit(answer("Retried answer"))
                        }
                        else -> flowOf(answer("Follow-up answer"))
                    }
                },
                fixtureModel,
                automaticCompactionBudget = generousBudget,
                overflowRecovery = true,
            )
            val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
            summaryStarted.await()
            assertTrue(session.isCompacting)
            assertNull(session.agentState().activeRun)
            assertTrue(session.followUp(run.id, Message.User("Only follow-up")))
            assertEquals(1, session.pendingInputCount())
            releaseSummary.complete(Unit)

            retryStarted.await()
            assertFalse(session.isCompacting)
            assertEquals(run.id, session.agentState().activeRun?.runId)
            releaseRetry.complete(Unit)

            val settled = run.awaitSettled()
            assertEquals(RunStopReason.Completed, settled.result.reason)
            assertEquals(3, settled.result.turns)
            assertTrue(settled.result.pendingInputs.followUp.isEmpty())
            assertEquals(listOf(Message.User("Summary of earlier conversation\n\nCompacted synchronously"), Message.User("Start")), requests[2].messages)
            assertEquals(Message.User("Only follow-up"), requests[3].messages.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun publishesCompactionBeforeAttempt2WhenScopeCancelsDuringRetryTransition() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")
        val retryStarted = CompletableDeferred<Unit>()
        val scopeOwner = CoroutineScope(coroutineContext + SupervisorJob())
        var calls = 0
        val session = AgentSession.attach(
            scopeOwner, log, ModelProvider {
                when (++calls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    2 -> flowOf(answer("Compacted before cancel"))
                    else -> flow {
                        retryStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val run = assertIs<SessionPromptResult.Accepted>(
            session.promptWithSessionEvents(Message.User("Cancel during transition"), pendingEventLimit = 1),
        ).run
        val events = mutableListOf<SessionEvent>()
        val collector = launch { run.events.collect(events::add) }
        retryStarted.await()
        scopeOwner.cancel()
        collector.join()
        val settled = assertIs<SessionSettled>(events.last())
        assertTrue(settled.aborted)
        val compactionIndex = events.indexOfFirst { it is SessionEvent.Compaction }
        val secondStartIndex = events.indexOfLast { it is SessionEvent.Agent && it.event is AgentEvent.RunStarted }
        assertTrue(compactionIndex in 1 until secondStartIndex)
        val compaction = assertIs<SessionEvent.Compaction>(events[compactionIndex])
        assertIs<CompactionResult.Applied>(compaction.result)
        assertTrue(compaction.willRetry)
        assertEquals(RunOutcome.CANCELLED, log.snapshot().entries.last().runEnd?.outcome)
    }

    @Test
    fun settlesCancelledWithPreservedOmissionWhenSummaryModelAbortsRecovery() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")
        var calls = 0
        val session = AgentSession.attach(
            this, log, ModelProvider {
                when (++calls) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    else -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Aborted)))
                }
            },
            fixtureModel,
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )
        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Abort by summary"))).run
        val events = run.events.toList()
        val settled = assertIs<SessionSettled>(events.last())
        assertTrue(settled.aborted)
        val compactionEvent = events.filterIsInstance<SessionEvent.Compaction>().single()
        assertEquals(CompactionResult.Aborted, compactionEvent.result)
        assertFalse(compactionEvent.willRetry)
        assertEquals(RunOutcome.CANCELLED, log.snapshot().entries.last().runEnd?.outcome)
        assertTrue(log.snapshot().entries.any { it.kind == Kind.CONTEXT_EDIT && it.contextEdit?.omit == true })
        assertTrue(log.snapshot().entries.none { it.kind == Kind.COMPACTION })
    }

    @Test
    fun reportsCumulativeTurnsInAgentStateDuringOverflowRetry() = runTest {
        val log = seedTwoTurnHistory(MemoryStorage())
        val overflow = ModelFailure.Provider("Rejected", "context_length_exceeded")
        val retryStarted = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val followUpTurnStarted = CompletableDeferred<Unit>()
        val releaseFollowUp = CompletableDeferred<Unit>()
        var requests = 0
        val tool = recordTool { ToolResult(listOf(ContentBlock.Text("recorded"))) }
        val session = AgentSession.attach(
            this,
            log,
            ModelProvider {
                when (++requests) {
                    1 -> flowOf(ModelEvent.Finished(Message.Assistant(listOf(call("t1")), StopReason.ToolUse)))
                    2 -> flowOf(ModelEvent.Finished(Message.Assistant(emptyList(), StopReason.Error(overflow))))
                    3 -> flowOf(answer("Compacted"))
                    4 -> flow {
                        retryStarted.complete(Unit)
                        releaseRetry.await()
                        emit(answer("Retried"))
                    }
                    else -> flow {
                        followUpTurnStarted.complete(Unit)
                        releaseFollowUp.await()
                        emit(answer("Followed up"))
                    }
                }
            },
            fixtureModel,
            ToolRegistry(listOf(tool)),
            automaticCompactionBudget = generousBudget,
            overflowRecovery = true,
        )

        val run = assertIs<SessionPromptResult.Accepted>(session.promptWithSessionEvents(Message.User("Start"))).run
        retryStarted.await()
        val retryState = assertNotNull(session.agentState().activeRun)
        assertEquals(run.id, retryState.runId)
        assertEquals(3, retryState.turn)
        assertTrue(session.followUp(run.id, Message.User("Next")))
        releaseRetry.complete(Unit)

        followUpTurnStarted.await()
        val followUpState = assertNotNull(session.agentState().activeRun)
        assertEquals(run.id, followUpState.runId)
        assertEquals(4, followUpState.turn)
        releaseFollowUp.complete(Unit)

        val settled = run.awaitSettled()
        assertEquals(RunStopReason.Completed, settled.result.reason)
        assertEquals(4, settled.result.turns)
        assertEquals(4, log.snapshot().entries.last().runEnd?.turns)
    }

    private suspend fun seedTwoTurnHistory(storage: SessionStorage): SessionLog {
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val u1 = log.append(log.snapshot().position, "old-user", 2, Message.User("Older user prompt"))
        log.append(u1, "old-assistant", 3, answer("Older answer").message)
        return log
    }
}
