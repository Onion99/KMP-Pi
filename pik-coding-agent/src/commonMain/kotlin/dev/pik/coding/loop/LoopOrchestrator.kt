package dev.pik.coding.loop

import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.uuidv7
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.process.closeCliDebugLog
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.runtime.AgentSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.math.min

public data class LoopStartOptions(
    val runId: String = "loop-${uuidv7()}",
    val loopsRootDir: String? = null,
    val fromProjectConfig: Boolean = false,
    val startPaused: Boolean = false,
    val debugSessionParamsOverride: Boolean? = null,
    val trackUiContextFactory: ((trackId: String, roleId: String) -> ExtensionUiContext)? = null,
)

/**
 * Interactive and headless handle to a running or completed [LoopOrchestrator] execution.
 */
public class LoopRunHandle internal constructor(
    public val runId: String,
    public val plan: LoopPlan,
    public val store: LoopLedgerStore,
    public val snapshot: StateFlow<LoopRunSnapshot>,
    public val events: SharedFlow<LoopEvent>,
    private val orchestrator: LoopOrchestrator,
    private val job: Job,
) {
    public val isActive: Boolean get() = job.isActive

    /**
     * Reliable ordered event stream that guarantees zero drops of lifecycle events
     * (including startup replay and terminal [LoopEvent.RunCompleted]) and completes
     * naturally once all events have been drained after run termination.
     */
    public fun eventFlow(
        replayLifecycle: Boolean = true,
        includeSessionEvents: Boolean = true,
    ): Flow<LoopEvent> =
        orchestrator.eventFlow(replayLifecycle, includeSessionEvents)

    public fun activeSessionForTrack(trackId: String): AgentSession? = orchestrator.activeSessionForTrack(trackId)

    public suspend fun pause(reason: String = "Paused by user") {
        orchestrator.pause(reason)
    }

    public suspend fun resume() {
        orchestrator.resume()
    }

    public suspend fun stepOnce(trackId: String? = null) {
        orchestrator.stepOnce(trackId)
    }

    public suspend fun injectDirective(
        text: String,
        trackId: String? = null,
        mode: DirectiveMode = DirectiveMode.NEXT_STEP_NOTE,
    ): LoopDirective = orchestrator.injectDirective(text, trackId, mode)

    public suspend fun stop(reason: String = "Stopped by user") {
        orchestrator.stop(reason)
    }

    public suspend fun awaitCompletion(): LoopRunSnapshot {
        job.join()
        return snapshot.value
    }
}

/**
 * Pure `commonMain` structured-AST loop orchestration engine.
 *
 * Enforces all architectural invariants:
 * - Pull-based `await session.prompt(...)` (never re-enters `AgentSession` from `AgentSettled` callbacks)
 * - Single append-only `ledger.jsonl` event sourcing + two-phase `peek`/`ack` Mailbox
 * - Per-track isolated `CliBackendRegistry.forkForLane()` pools + `WorkspaceBinding.FollowTrack` / `GitWorktree`
 * - Dual-level budgets, step timeout, exponential backoff, read/write-separated stagnation detection, and fail-closed security
 */
public class LoopOrchestrator(
    private val host: LoopRuntimeHost,
    private val plan: LoopPlan,
    private val runId: String,
    private val store: LoopLedgerStore,
    private val initialReduced: LoopReducedState?,
    private val startPaused: Boolean,
    private val trackUiContextFactory: ((trackId: String, roleId: String) -> ExtensionUiContext)?,
    private val parentScope: CoroutineScope,
    private val fromProjectConfig: Boolean = false,
    private val debugSessionParamsOverride: Boolean? = null,
) {
    private fun isDebugSessionParamsEnabled(): Boolean =
        debugSessionParamsOverride ?: host.settingsManager.getLoopDebugSessionParams()
    private val stateLock: PikLock = createPikLock()
    private val ledgerCommitMutex = Mutex()
    private val controlMutex = Mutex()
    private var controlEpoch: CompletableDeferred<Unit> = CompletableDeferred()
    private var mailboxEpoch: CompletableDeferred<Unit> = CompletableDeferred()

    private val _events = MutableSharedFlow<LoopEvent>(replay = 0, extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val eventHub = LoopEventHub()
    private val _snapshot = MutableStateFlow(
        LoopRunSnapshot(
            runId = runId,
            planId = plan.id,
            planName = plan.name,
            goal = plan.goal,
            status = LoopRunStatus.PENDING,
        ),
    )

    // Single deterministic incremental state machine shared with LoopStateReducer (guarded by stateLock)
    private val state: LoopStateMachine = LoopStateMachine()

    // Ephemeral runtime-only state (guarded by stateLock)
    private val activeSessionsByTrack = LinkedHashMap<String, AgentSession>()
    private val liveSteeredDirectivesByTrack = LinkedHashMap<String, MutableList<Pair<String, String>>>()
    private val previouslyInFlightNodePaths = LinkedHashSet<String>()
    private val stoppedTracks = LinkedHashMap<String, String>() // trackId -> reason
    private val pendingSingleStepGrants = LinkedHashMap<String, Int>() // trackId -> permits
    private val sessionDeliveredBlackboardByFile = LinkedHashMap<String, Map<String, Long>>() // sessionFile -> key->version
    private var globalSingleStepPermits: Int = 0

    @Volatile
    private var paused: Boolean = startPaused

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var failedRequested: Boolean = false

    @Volatile
    private var stopReason: String? = null

    @Volatile
    private var exhaustedReason: String? = null

    @Volatile
    private var conflictDetected: Boolean = false

    @Volatile
    private var runTerminated: Boolean = false

    private val workspaceManager = LoopWorkspaceManager(
        runId = runId,
        baseCwd = host.baseCwd,
        runDir = store.runDir,
        fs = host.fs,
        processExecutor = host.processExecutor,
    )

    private fun signalControlLocked() {
        val prev = controlEpoch
        controlEpoch = CompletableDeferred()
        prev.complete(Unit)
    }

    private fun signalMailboxLocked() {
        val prev = mailboxEpoch
        mailboxEpoch = CompletableDeferred()
        prev.complete(Unit)
    }

    /**
     * Serializes ledger persistence and in-memory [LoopStateMachine] application in strict ledger `seq`
     * order so live state, checkpoints, and offline ledger replay can never drift.
     */
    private suspend fun commitEntry(
        factory: (seq: Long, nowMs: Long) -> LoopLedgerEntry,
    ): Pair<LoopLedgerEntry, List<BlackboardEntry>> = ledgerCommitMutex.withLock {
        val entry = store.append(factory)
        val updatedBb = stateLock.withLock {
            val bb = state.apply(entry)
            when (entry) {
                is LoopLedgerEntry.StepCompleted -> if (entry.outgoingMails.isNotEmpty()) signalMailboxLocked()
                is LoopLedgerEntry.MailboxClosed -> signalMailboxLocked()
                is LoopLedgerEntry.RunStatusChanged -> signalControlLocked()
                else -> Unit
            }
            bb
        }
        entry to updatedBb
    }

    public fun eventFlow(
        replayLifecycle: Boolean = true,
        includeSessionEvents: Boolean = true,
    ): Flow<LoopEvent> =
        eventHub.asFlow(replayLifecycle, includeSessionEvents)

    private fun hasSessionEventListeners(): Boolean =
        eventHub.hasSessionSubscribers || _events.subscriptionCount.value > 0

    private fun isTrackStopped(trackId: String): Boolean =
        stopRequested || stateLock.withLock { trackId in stoppedTracks }

    public fun activeSessionForTrack(trackId: String): AgentSession? = stateLock.withLock {
        activeSessionsByTrack[trackId]
    }

    public suspend fun pause(reason: String = "Paused by user") {
        controlMutex.withLock {
            val shouldPause = stateLock.withLock {
                if (!paused && !stopRequested && !runTerminated) {
                    paused = true
                    signalControlLocked()
                    true
                } else {
                    false
                }
            }
            if (shouldPause) {
                recordStatusChange(LoopRunStatus.PAUSED, reason)
                saveCurrentCheckpoint(force = true)
            }
        }
    }

    public suspend fun resume() {
        controlMutex.withLock {
            val canResume = stateLock.withLock { paused && !stopRequested && !runTerminated }
            if (canResume) {
                workspaceManager.invalidateCache()
                recordStatusChange(LoopRunStatus.RUNNING, "Resumed")
                stateLock.withLock {
                    if (!stopRequested && !runTerminated) {
                        paused = false
                        signalControlLocked()
                    }
                }
            }
        }
    }

    public suspend fun stepOnce(trackId: String? = null) {
        controlMutex.withLock {
            stateLock.withLock {
                if (runTerminated) return@withLock
                paused = true
                if (trackId == null) {
                    globalSingleStepPermits++
                } else {
                    pendingSingleStepGrants[trackId] = (pendingSingleStepGrants[trackId] ?: 0) + 1
                }
                signalControlLocked()
            }
        }
    }

    public suspend fun injectDirective(
        text: String,
        trackId: String? = null,
        mode: DirectiveMode = DirectiveMode.NEXT_STEP_NOTE,
    ): LoopDirective = controlMutex.withLock {
        val directive = LoopDirective(
            id = "dir-${uuidv7()}",
            trackId = trackId,
            text = text,
            mode = mode,
            timestampMs = currentTimeMillis(),
        )
        if (stateLock.withLock { runTerminated }) {
            return@withLock directive
        }
        // Always persist directives (including STEER_NOW) to the ledger before live steering so
        // crash/retry/resume never loses operator instructions and the ledger stays authoritative.
        val (entry, _) = commitEntry { seq, now ->
            LoopLedgerEntry.DirectiveEnqueued(seq, now, directive)
        }
        if (mode == DirectiveMode.STEER_NOW) {
            // Never call active.steer() while holding stateLock to prevent lock-order inversion with AgentSession.sessionLock.
            val liveTarget = stateLock.withLock {
                val candidate = if (trackId != null) {
                    activeSessionsByTrack[trackId]?.let { trackId to it }
                } else {
                    activeSessionsByTrack.entries.firstOrNull { it.value.isBusy }?.let { it.key to it.value }
                }
                candidate?.takeIf { it.second.isBusy }
            }
            if (liveTarget != null) {
                val (liveTrackId, active) = liveTarget
                active.steer(text)
                stateLock.withLock {
                    if (activeSessionsByTrack[liveTrackId] === active) {
                        liveSteeredDirectivesByTrack.getOrPut(liveTrackId) { mutableListOf() }.add(directive.id to text)
                    }
                }
            }
        }
        emitEvent(LoopEvent.DirectiveInjected(runId, directive, entry.timestampMs))
        refreshSnapshot()
        directive
    }

    public suspend fun stop(reason: String = "Stopped by user") {
        controlMutex.withLock {
            stateLock.withLock {
                if (runTerminated) return@withLock
                stopRequested = true
                stopReason = reason
                paused = false
                signalControlLocked()
                signalMailboxLocked()
            }
        }
        val activeSessions = stateLock.withLock { activeSessionsByTrack.values.toList() }
        for (s in activeSessions) {
            runCatching { s.abort() }
        }
    }

    private suspend fun failRun(reason: String) {
        controlMutex.withLock {
            stateLock.withLock {
                failedRequested = true
                stopRequested = true
                stopReason = reason
                paused = false
                signalControlLocked()
                signalMailboxLocked()
            }
        }
        val activeSessions = stateLock.withLock { activeSessionsByTrack.values.toList() }
        for (s in activeSessions) {
            runCatching { s.abort() }
        }
    }

    private suspend fun stopSingleTrack(trackId: String, reason: String) {
        stateLock.withLock {
            stoppedTracks[trackId] = reason
            signalControlLocked()
            signalMailboxLocked()
        }
        updateTrackStatus(trackId, TrackRunStatus.STOPPED, reason)
        val active = stateLock.withLock { activeSessionsByTrack[trackId] }
        if (active != null) {
            runCatching { active.abort() }
        }
    }

    internal fun launch(): LoopRunHandle {
        val job = parentScope.launch(Dispatchers.Default) {
            executeRun()
        }
        return LoopRunHandle(
            runId = runId,
            plan = plan,
            store = store,
            snapshot = _snapshot.asStateFlow(),
            events = _events.asSharedFlow(),
            orchestrator = this,
            job = job,
        )
    }

    private suspend fun executeRun() {
        val rootTrackId = "main"
        var rootSessionManager: TrackSessionManager? = null
        var terminalEvent: LoopEvent.RunCompleted? = null
        try {
            host.ensureMcpConnected()
            initializeFromPlanOrResume()
            ensureTrackSnapshot(rootTrackId, plan.name, host.baseCwd, null)
            refreshSnapshot()

            val rootCliReg = host.forkCliRegistryForTrack()
            val rootSessionsDir = host.fs.resolve(store.runDir, "sessions/$rootTrackId")
            rootSessionManager = TrackSessionManager(
                trackId = rootTrackId,
                host = host,
                trackCliRegistry = rootCliReg,
                trackSessionsDir = rootSessionsDir,
                roleBaseUiContext = { roleId ->
                    trackUiContextFactory?.invoke(rootTrackId, roleId) ?: host.uiContextProvider()
                },
            )
            val rootWorkspace = AllocatedWorkspace(rootTrackId, host.baseCwd, readOnly = false)

            executeNode(
                node = plan.root,
                nodePath = "root",
                trackId = rootTrackId,
                workspace = rootWorkspace,
                serializedWorkspaceLock = false,
                trackSessions = rootSessionManager,
                iteration = 1,
                localGuardrails = plan.guardrails,
                isRootDriving = true,
            )

            val rootStoppedReason = stateLock.withLock { stoppedTracks[rootTrackId] }
            val finalStatus = when {
                conflictDetected -> LoopRunStatus.PAUSED_CONFLICT
                failedRequested -> LoopRunStatus.FAILED
                stopRequested || rootStoppedReason != null || exhaustedReason != null -> LoopRunStatus.STOPPED
                else -> LoopRunStatus.COMPLETED
            }
            val finalReason = stopReason
                ?: rootStoppedReason
                ?: exhaustedReason
                ?: if (conflictDetected) "Worktree merge conflict requires manual resolution" else "Completed"
            val (stepsDone, tokensDone, costDone) = stateLock.withLock {
                Triple(state.totalSteps, state.totalTokens, state.totalCostUsd)
            }
            terminalEvent = LoopEvent.RunCompleted(
                runId = runId,
                status = finalStatus,
                reason = finalReason,
                totalSteps = stepsDone,
                totalTokens = tokensDone,
                totalCostUsd = costDone,
                timestampMs = currentTimeMillis(),
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val reason = stopReason ?: "Cancelled"
                val (stepsDone, tokensDone, costDone) = stateLock.withLock {
                    Triple(state.totalSteps, state.totalTokens, state.totalCostUsd)
                }
                terminalEvent = LoopEvent.RunCompleted(
                    runId = runId,
                    status = LoopRunStatus.STOPPED,
                    reason = reason,
                    totalSteps = stepsDone,
                    totalTokens = tokensDone,
                    totalCostUsd = costDone,
                    timestampMs = currentTimeMillis(),
                )
            }
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                val msg = t.message ?: t.toString()
                val (stepsDone, tokensDone, costDone) = stateLock.withLock {
                    Triple(state.totalSteps, state.totalTokens, state.totalCostUsd)
                }
                terminalEvent = LoopEvent.RunCompleted(
                    runId = runId,
                    status = LoopRunStatus.FAILED,
                    reason = msg,
                    totalSteps = stepsDone,
                    totalTokens = tokensDone,
                    totalCostUsd = costDone,
                    timestampMs = currentTimeMillis(),
                )
            }
        } finally {
            withContext(NonCancellable) {
                val doneEv = terminalEvent
                // Atomically persist terminal status, flip runTerminated, flush checkpoint, and close handles
                // under controlMutex BEFORE emitting RunCompleted so listeners cannot race post-completion mutations.
                controlMutex.withLock {
                    if (doneEv != null) {
                        runCatching { recordStatusChange(doneEv.status, doneEv.reason) }
                    }
                    stateLock.withLock {
                        runTerminated = true
                        paused = false
                        signalControlLocked()
                        signalMailboxLocked()
                    }
                    rootSessionManager?.closeAll()
                    saveCurrentCheckpoint(force = true)
                    runCatching { closeCliDebugLog(store.debugCliWireLogPath) }
                    runCatching { store.close() }
                }
                if (doneEv != null) {
                    emitEvent(doneEv)
                }
                eventHub.close()
            }
        }
    }

    private suspend fun initializeFromPlanOrResume() {
        val now = currentTimeMillis()
        if (initialReduced != null && initialReduced.runId.isNotEmpty()) {
            val fallbackHash = LoopLedgerStore.computePlanHash(plan)
            stateLock.withLock {
                state.hydrate(initialReduced, fallbackPlanHash = fallbackHash, nowMs = now)
                previouslyInFlightNodePaths.addAll(initialReduced.inFlightSteps.values.map { it.nodePath })
            }
            val nextStatus = if (paused) LoopRunStatus.PAUSED else LoopRunStatus.RUNNING
            recordStatusChange(nextStatus, if (paused) "Resumed paused" else "Resumed")
        } else {
            val detectedBaseSha = workspaceManager.detectHeadCommit(host.baseCwd)
            val computedPlanHash = LoopLedgerStore.computePlanHash(plan)
            store.savePlanEnvelope(
                PersistedPlanEnvelope(
                    runId = runId,
                    planHash = computedPlanHash,
                    baseCwd = host.baseCwd,
                    baseCommitSha = detectedBaseSha,
                    createdAtMs = now,
                    plan = plan,
                    fromProjectConfig = fromProjectConfig,
                ),
            )
            stateLock.withLock {
                state.seedInitialBlackboard(plan.initialBlackboard, now)
                state.seedMetadata(runId, computedPlanHash, plan.goal, host.baseCwd, detectedBaseSha, now)
            }
            val (entry, _) = commitEntry { seq, ts ->
                LoopLedgerEntry.RunStarted(seq, ts, runId, computedPlanHash, plan.goal, host.baseCwd, detectedBaseSha)
            }
            emitEvent(LoopEvent.RunStarted(runId, plan.id, plan.name, plan.goal, entry.timestampMs))
            if (paused) {
                recordStatusChange(LoopRunStatus.PAUSED, "Started paused")
            } else {
                refreshSnapshot(LoopRunStatus.RUNNING, null)
            }
        }
    }

    private data class NodeExecutionResult(
        val outcome: StepOutcome?,
        val joinedHandoffs: List<HandoffPacket> = emptyList(),
    )

    private suspend fun executeNode(
        node: LoopNode,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        iteration: Int,
        localGuardrails: LoopGuardrails,
        isRootDriving: Boolean = false,
        inheritedHandoffs: List<HandoffPacket> = emptyList(),
    ): StepOutcome? = executeNodeWithHandoffs(
        node = node,
        nodePath = nodePath,
        trackId = trackId,
        workspace = workspace,
        serializedWorkspaceLock = serializedWorkspaceLock,
        trackSessions = trackSessions,
        iteration = iteration,
        localGuardrails = localGuardrails,
        isRootDriving = isRootDriving,
        inheritedHandoffs = inheritedHandoffs,
    ).outcome

    private suspend fun executeNodeWithHandoffs(
        node: LoopNode,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        iteration: Int,
        localGuardrails: LoopGuardrails,
        isRootDriving: Boolean = false,
        inheritedHandoffs: List<HandoffPacket> = emptyList(),
    ): NodeExecutionResult {
        if (isTrackStopped(trackId)) return NodeExecutionResult(null)
        return when (node) {
            is LoopNode.Step -> NodeExecutionResult(
                outcome = executeStep(
                    step = node,
                    nodePath = "$nodePath/${node.id}",
                    trackId = trackId,
                    workspace = workspace,
                    serializedWorkspaceLock = serializedWorkspaceLock,
                    trackSessions = trackSessions,
                    iteration = iteration,
                    localGuardrails = localGuardrails,
                    inheritedHandoffs = inheritedHandoffs,
                ),
            )

            is LoopNode.Sequence -> {
                var last: StepOutcome? = null
                var pendingUpstream = inheritedHandoffs
                val stopSet = node.stopOnVerdicts.map { it.uppercase() }.toSet()
                for (child in node.steps) {
                    if (isTrackStopped(trackId)) break
                    val childRes = executeNodeWithHandoffs(
                        node = child,
                        nodePath = "$nodePath/${node.id}",
                        trackId = trackId,
                        workspace = workspace,
                        serializedWorkspaceLock = serializedWorkspaceLock,
                        trackSessions = trackSessions,
                        iteration = iteration,
                        localGuardrails = localGuardrails,
                        isRootDriving = isRootDriving,
                        inheritedHandoffs = pendingUpstream,
                    )
                    val outcome = childRes.outcome
                    if (childRes.joinedHandoffs.isNotEmpty()) {
                        pendingUpstream = childRes.joinedHandoffs
                    } else if (outcome != null) {
                        pendingUpstream = emptyList()
                    }
                    if (outcome != null) {
                        last = outcome
                        if (stopSet.isNotEmpty() && outcome.verdict.uppercase() in stopSet && outcome.verifierPassed != false) {
                            break
                        }
                    }
                }
                NodeExecutionResult(last, pendingUpstream)
            }

            is LoopNode.Branch -> {
                val branchPath = "$nodePath/${node.id}"
                val recordedKey = stateLock.withLock {
                    state.branchDecisionsByNodePath[branchPath] ?: run {
                        val prefix = "$branchPath["
                        state.completedNodePaths.firstNotNullOfOrNull { path ->
                            if (path.startsWith(prefix)) {
                                val closeIdx = path.indexOf(']', startIndex = prefix.length)
                                if (closeIdx > prefix.length) path.substring(prefix.length, closeIdx) else null
                            } else {
                                null
                            }
                        }
                    }
                }
                val selectedKey = if (recordedKey != null) {
                    recordedKey
                } else {
                    val freshKey = evaluateBranchSelector(node.selector, trackId)
                    commitEntry { seq, ts ->
                        LoopLedgerEntry.BranchSelected(
                            seq = seq,
                            timestampMs = ts,
                            trackId = trackId,
                            nodePath = branchPath,
                            branchId = node.id,
                            selectedKey = freshKey,
                        )
                    }
                    freshKey
                }
                val target = node.cases[selectedKey]
                    ?: node.cases.entries.firstOrNull { it.key.equals(selectedKey, ignoreCase = true) }?.value
                    ?: node.otherwise
                if (target != null) {
                    executeNodeWithHandoffs(
                        node = target,
                        nodePath = "$branchPath[$selectedKey]",
                        trackId = trackId,
                        workspace = workspace,
                        serializedWorkspaceLock = serializedWorkspaceLock,
                        trackSessions = trackSessions,
                        iteration = iteration,
                        localGuardrails = localGuardrails,
                        isRootDriving = isRootDriving,
                        inheritedHandoffs = inheritedHandoffs,
                    )
                } else {
                    NodeExecutionResult(null, inheritedHandoffs)
                }
            }

            is LoopNode.Repeat -> executeRepeat(
                repeat = node,
                nodePath = "$nodePath/${node.id}",
                trackId = trackId,
                workspace = workspace,
                serializedWorkspaceLock = serializedWorkspaceLock,
                trackSessions = trackSessions,
                parentGuardrails = localGuardrails,
                isRootDriving = isRootDriving,
                inheritedHandoffs = inheritedHandoffs,
            )

            is LoopNode.Parallel -> executeParallel(
                parallel = node,
                nodePath = "$nodePath/${node.id}",
                parentTrackId = trackId,
                parentWorkspace = workspace,
                parentSerializedWorkspaceLock = serializedWorkspaceLock,
                localGuardrails = localGuardrails,
                isRootDriving = isRootDriving,
                inheritedHandoffs = inheritedHandoffs,
            )
        }
    }

    private fun hasCompletedUnderPrefix(prefix: String): Boolean = stateLock.withLock {
        state.hasCompletedUnderPrefix(prefix)
    }

    private suspend fun persistBlackboardWrite(
        trackId: String,
        roleId: String,
        key: String,
        value: String,
    ) {
        val (ledgerEntry, updated) = commitEntry { seq, ts ->
            LoopLedgerEntry.BlackboardWritten(
                seq = seq,
                timestampMs = ts,
                trackId = trackId,
                roleId = roleId,
                key = key,
                value = value,
            )
        }
        for (bbEntry in updated) {
            emitEvent(LoopEvent.BlackboardUpdated(runId, bbEntry, ledgerEntry.timestampMs))
        }
        refreshSnapshot()
    }

    private suspend fun executeRepeat(
        repeat: LoopNode.Repeat,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        parentGuardrails: LoopGuardrails,
        isRootDriving: Boolean = false,
        inheritedHandoffs: List<HandoffPacket> = emptyList(),
    ): NodeExecutionResult {
        val guardrails = repeat.guardrails ?: parentGuardrails
        var lastOutcome: StepOutcome? = null
        var pendingUpstream = inheritedHandoffs
        var iter = 0
        var stopConditionMet = false
        var exitedByTriggerClosure = false
        var lastIterationStartedAtMs = 0L
        try {
            while (!isTrackStopped(trackId) && iter < guardrails.maxIterations) {
                iter++
                if (!checkGlobalBudget(trackId)) break

                val iterPath = "$nodePath#$iter"
                val nextIterAlreadyStarted = hasCompletedUnderPrefix("$nodePath#${iter + 1}")
                if (nextIterAlreadyStarted) {
                    // During resume replay, iteration (iter + 1) already has committed ledger records,
                    // proving iteration `iter` was already superseded (even if a step in `iter` failed with
                    // countsAsCompleted=false before advancing). Fast-forward without re-executing `iter`.
                    stateLock.withLock { state.latestCompletedOutcomeUnderPrefix(iterPath) }?.let { prevOut ->
                        lastOutcome = prevOut
                        pendingUpstream = emptyList()
                    }
                    continue
                }
                val replayingIter = hasCompletedUnderPrefix(iterPath)

                // Trigger wait before iteration (skipped for already-completed replayed iterations)
                if (!replayingIter) {
                    val shouldContinue = awaitTrigger(repeat.trigger, trackId, iter, lastIterationStartedAtMs)
                    if (!shouldContinue) {
                        exitedByTriggerClosure = true
                        break
                    }
                    if (isTrackStopped(trackId)) break
                }

                lastIterationStartedAtMs = currentTimeMillis()
                val bodyRes = executeNodeWithHandoffs(
                    node = repeat.body,
                    nodePath = iterPath,
                    trackId = trackId,
                    workspace = workspace,
                    serializedWorkspaceLock = serializedWorkspaceLock,
                    trackSessions = trackSessions,
                    iteration = iter,
                    localGuardrails = guardrails,
                    isRootDriving = false,
                    inheritedHandoffs = pendingUpstream,
                )
                val bodyOutcome = bodyRes.outcome
                if (bodyRes.joinedHandoffs.isNotEmpty()) {
                    pendingUpstream = bodyRes.joinedHandoffs
                } else if (bodyOutcome != null) {
                    pendingUpstream = emptyList()
                }
                if (bodyOutcome != null) lastOutcome = bodyOutcome

                if (isTrackStopped(trackId)) break
                if (evaluateStopCondition(repeat.stopWhen, trackId, workspace.effectiveCwd)) {
                    stopConditionMet = true
                    break
                }
                if (!checkGlobalBudget(trackId)) break
            }
            if (isRootDriving &&
                !stopConditionMet &&
                !exitedByTriggerClosure &&
                !isTrackStopped(trackId) &&
                repeat.stopWhen !is StopCondition.Never &&
                iter >= guardrails.maxIterations
            ) {
                val msg = if (trackId == "main") {
                    "Reached maxIterations (${guardrails.maxIterations}) without meeting stop condition"
                } else {
                    "Track '$trackId' reached maxIterations (${guardrails.maxIterations}) without meeting stop condition"
                }
                if (exhaustedReason == null) {
                    exhaustedReason = msg
                }
                emitEvent(LoopEvent.Warning(runId, trackId, msg, currentTimeMillis()))
            }
        } finally {
            withContext(NonCancellable) {
                if (!repeat.emitOnExitSlot.isNullOrBlank()) {
                    val slotKey = repeat.emitOnExitSlot
                    val slotVal = repeat.emitOnExitValue ?: "true"
                    val roleTag = "repeat:${repeat.id}"
                    val alreadyPersisted = stateLock.withLock {
                        val existing = state.blackboard[slotKey]
                        existing != null && existing.value == slotVal && existing.updatedByRole == roleTag
                    }
                    if (!alreadyPersisted) {
                        persistBlackboardWrite(trackId, roleTag, slotKey, slotVal)
                    }
                }
                for (ch in repeat.closeMailboxesOnExit) {
                    closeMailboxChannel(ch)
                }
            }
        }
        return NodeExecutionResult(lastOutcome, pendingUpstream)
    }

    private suspend fun executeParallel(
        parallel: LoopNode.Parallel,
        nodePath: String,
        parentTrackId: String,
        parentWorkspace: AllocatedWorkspace,
        parentSerializedWorkspaceLock: Boolean,
        localGuardrails: LoopGuardrails,
        isRootDriving: Boolean = false,
        inheritedHandoffs: List<HandoffPacket> = emptyList(),
    ): NodeExecutionResult {
        // Idempotent crash-resume: if this Parallel node already committed ParallelCompleted,
        // replay its recorded winner/joined handoffs directly without re-allocating worktrees,
        // overwriting blackboard patches, or re-running cancelled losers.
        val completedParallel = stateLock.withLock { state.completedParallelsByNodePath[nodePath] }
        if (completedParallel != null) {
            return NodeExecutionResult(
                outcome = completedParallel.lastOutcome,
                joinedHandoffs = completedParallel.joinedHandoffs,
            )
        }

        val parallelStartSeq = stateLock.withLock { state.lastSeq }
        val parentHandoffs = stateLock.withLock {
            val trackLatest = state.lastHandoffByTrack[parentTrackId]
            val bestInherited = inheritedHandoffs.maxWithOrNull(compareBy<HandoffPacket> { it.seq }.thenBy { it.timestampMs })
            when {
                bestInherited != null && bestInherited.isStrictlyNewerThan(trackLatest) ->
                    inheritedHandoffs
                trackLatest != null -> listOf(trackLatest)
                else -> inheritedHandoffs
            }
        }
        val existingWorkspaces = stateLock.withLock {
            val scoped = LinkedHashMap<String, TrackWorkspaceRecord>()
            for (b in parallel.branches) {
                if (!stopRequested) {
                    stoppedTracks.remove(b.trackId)
                }
                val scopedRec = state.trackWorkspacesByNodePath["$nodePath::${b.trackId}"]
                    ?: state.trackWorkspaces[b.trackId]?.takeIf { it.nodePath == null }
                if (scopedRec != null) {
                    scoped[b.trackId] = scopedRec
                }
            }
            scoped
        }
        val allocated = workspaceManager.allocateParallelWorkspaces(
            branches = parallel.branches,
            policy = parallel.workspacePolicy,
            existingBindings = existingWorkspaces,
            parentWorkspace = parentWorkspace,
        )
        val useSerializedLock = parentSerializedWorkspaceLock ||
            parallel.workspacePolicy == ParallelWorkspacePolicy.SERIALIZE_WORKSPACE_LOCK

        for (branch in parallel.branches) {
            val tid = branch.trackId
            val ws = allocated.getValue(tid)
            ensureTrackSnapshot(tid, branch.label, ws.effectiveCwd, ws.branchName)
            val newRec = TrackWorkspaceRecord(tid, ws.effectiveCwd, ws.branchName, ws.isWorktree, ws.baseCommitSha, nodePath = nodePath)
            val alreadyBound = stateLock.withLock {
                state.trackWorkspacesByNodePath["$nodePath::$tid"] == newRec ||
                    state.trackWorkspaces[tid]?.let {
                        it.nodePath == null &&
                            it.effectiveCwd == newRec.effectiveCwd &&
                            it.worktreeBranch == newRec.worktreeBranch &&
                            it.isWorktree == newRec.isWorktree
                    } == true
            }
            if (!alreadyBound) {
                commitEntry { seq, ts ->
                    LoopLedgerEntry.TrackWorkspaceBound(
                        seq = seq,
                        timestampMs = ts,
                        trackId = tid,
                        effectiveCwd = ws.effectiveCwd,
                        worktreeBranch = ws.branchName,
                        isWorktree = ws.isWorktree,
                        baseCommitSha = ws.baseCommitSha,
                        nodePath = nodePath,
                    )
                }
            }
        }
        refreshSnapshot()

        val trackManagers = LinkedHashMap<String, TrackSessionManager>()
        for (branch in parallel.branches) {
            val cliReg = host.forkCliRegistryForTrack()
            val trackSessDir = host.fs.resolve(store.runDir, "sessions/${branch.trackId}")
            trackManagers[branch.trackId] = TrackSessionManager(
                trackId = branch.trackId,
                host = host,
                trackCliRegistry = cliReg,
                trackSessionsDir = trackSessDir,
                roleBaseUiContext = { roleId ->
                    trackUiContextFactory?.invoke(branch.trackId, roleId) ?: host.uiContextProvider()
                },
            )
        }

        val branchSucceeded = LinkedHashMap<String, Boolean>()
        val branchThrownErrors = LinkedHashMap<String, String>()
        val branchNestedJoined = LinkedHashMap<String, List<HandoffPacket>>()
        var lastOutcome: StepOutcome? = null
        var winnerTrackId: String? = null

        try {
            coroutineScope {
                val deferreds = parallel.branches.map { branch ->
                    val ws = allocated.getValue(branch.trackId)
                    val mgr = trackManagers.getValue(branch.trackId)
                    branch.trackId to async {
                        updateTrackStatus(branch.trackId, TrackRunStatus.RUNNING, null)
                        try {
                            val res = executeNodeWithHandoffs(
                                node = branch.node,
                                nodePath = "$nodePath/${branch.trackId}",
                                trackId = branch.trackId,
                                workspace = ws,
                                serializedWorkspaceLock = useSerializedLock,
                                trackSessions = mgr,
                                iteration = 1,
                                localGuardrails = localGuardrails,
                                isRootDriving = isRootDriving,
                                inheritedHandoffs = parentHandoffs,
                            )
                            val out = res.outcome
                            if (res.joinedHandoffs.isNotEmpty()) {
                                stateLock.withLock { branchNestedJoined[branch.trackId] = res.joinedHandoffs }
                            }
                            val wasTrackStopped = stateLock.withLock { branch.trackId in stoppedTracks }
                            val succeeded = !wasTrackStopped && !stopRequested && out?.failed != true
                            stateLock.withLock { branchSucceeded[branch.trackId] = succeeded }
                            if (!wasTrackStopped) {
                                updateTrackStatus(
                                    branch.trackId,
                                    when {
                                        stopRequested -> TrackRunStatus.STOPPED
                                        out?.failed == true -> TrackRunStatus.FAILED
                                        else -> TrackRunStatus.COMPLETED
                                    },
                                    out?.verdict,
                                )
                            }
                            out
                        } catch (ce: CancellationException) {
                            stateLock.withLock { branchSucceeded[branch.trackId] = false }
                            updateTrackStatus(branch.trackId, TrackRunStatus.STOPPED, "Cancelled")
                            throw ce
                        } catch (t: Throwable) {
                            stateLock.withLock {
                                branchSucceeded[branch.trackId] = false
                                branchThrownErrors[branch.trackId] = t.message ?: t.toString()
                            }
                            updateTrackStatus(branch.trackId, TrackRunStatus.FAILED, t.message)
                            if (parallel.join == JoinPolicy.FAIL_FAST) throw t
                            emitEvent(LoopEvent.Warning(runId, branch.trackId, "Track '${branch.trackId}' failed: ${t.message}", currentTimeMillis()))
                            null
                        }
                    }
                }

                when (parallel.join) {
                    JoinPolicy.WAIT_ALL, JoinPolicy.FAIL_FAST -> {
                        for ((_, d) in deferreds) {
                            val out = d.await()
                            if (out != null) lastOutcome = out
                        }
                    }
                    JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS -> {
                        val remaining = deferreds.toMutableList()
                        while (remaining.isNotEmpty()) {
                            val (finishedTid, finishedOut) = select<Pair<String, StepOutcome?>> {
                                for ((tid, d) in remaining) {
                                    d.onAwait { tid to it }
                                }
                            }
                            remaining.removeAll { it.first == finishedTid }
                            val isValidWinner = stateLock.withLock { branchSucceeded[finishedTid] == true } &&
                                (finishedOut == null || !finishedOut.failed)
                            if (isValidWinner) {
                                winnerTrackId = finishedTid
                                lastOutcome = finishedOut
                                break
                            }
                            if (finishedOut != null && lastOutcome == null) {
                                lastOutcome = finishedOut
                            }
                        }
                        if (winnerTrackId != null) {
                            for ((tid, d) in remaining) {
                                if (d.isActive) {
                                    stateLock.withLock { activeSessionsByTrack[tid] }?.let { runCatching { it.abort() } }
                                    d.cancel()
                                }
                            }
                            for ((_, d) in remaining) {
                                runCatching { d.await() }
                            }
                        }
                    }
                }
                val allBranchesThrew = stateLock.withLock {
                    parallel.branches.isNotEmpty() && branchThrownErrors.size == parallel.branches.size
                }
                if (allBranchesThrew && !stopRequested && !failedRequested) {
                    val summary = stateLock.withLock {
                        branchThrownErrors.entries.joinToString("; ") { (tid, msg) -> "$tid: $msg" }
                    }
                    failRun("All parallel branches failed: $summary")
                }
            }
        } finally {
            withContext(NonCancellable) {
                // Close all track CLI pools FIRST so Windows file locks on worktrees are released before merge/remove
                for (mgr in trackManagers.values) {
                    mgr.closeAll()
                }
                for (branch in parallel.branches) {
                    val ws = allocated[branch.trackId] ?: continue
                    if (ws.isWorktree) {
                        val (wasStopped, succeeded) = stateLock.withLock {
                            stopRequested to (branchSucceeded[branch.trackId] == true)
                        }
                        // Preserve worktree intact when run was intentionally stopped so resume() can reuse it.
                        if (wasStopped && !succeeded) continue
                        val fin = workspaceManager.finalizeWorktree(ws, succeeded = succeeded && !wasStopped)
                        if (fin.patchText != null) {
                            val key = "worktree_patch_${branch.trackId}"
                            persistBlackboardWrite(branch.trackId, "worktree", key, fin.patchText)
                        }
                        if (fin.conflict) {
                            conflictDetected = true
                            emitEvent(LoopEvent.Warning(runId, branch.trackId, fin.message, currentTimeMillis()))
                        }
                    }
                }
            }
        }
        val win = winnerTrackId
        val orderedBranchIds = if (parallel.join == JoinPolicy.FIRST_COMPLETE_CANCEL_OTHERS && win != null) {
            // Under FIRST_COMPLETE_CANCEL_OTHERS, pass ONLY the winning branch's handoff(s);
            // cancelled losers must never pollute downstream Judge/sequence steps.
            listOf(win)
        } else {
            parallel.branches.map { it.trackId }
        }
        val branchPathPrefix = "$nodePath/"
        fun belongsToThisParallel(h: HandoffPacket): Boolean {
            val hp = h.nodePath
            return if (!hp.isNullOrBlank()) {
                hp.startsWith(branchPathPrefix)
            } else {
                h.seq > parallelStartSeq
            }
        }
        val joinedHandoffs = stateLock.withLock {
            buildList {
                for (tid in orderedBranchIds) {
                    val direct = state.lastHandoffByTrack[tid]?.takeIf(::belongsToThisParallel)
                    val nested = branchNestedJoined[tid].orEmpty().filter(::belongsToThisParallel)
                    val bestNested = nested.maxWithOrNull(compareBy<HandoffPacket> { it.seq }.thenBy { it.timestampMs })
                    if (bestNested != null && bestNested.isStrictlyNewerThan(direct)) {
                        addAll(nested)
                    } else if (direct != null) {
                        add(direct)
                    }
                }
            }
        }
        if (!stopRequested && !failedRequested) {
            commitEntry { seq, ts ->
                LoopLedgerEntry.ParallelCompleted(
                    seq = seq,
                    timestampMs = ts,
                    nodePath = nodePath,
                    parallelId = parallel.id,
                    join = parallel.join,
                    winnerTrackId = win,
                    joinedStepRunIds = joinedHandoffs.map { it.stepRunId },
                    lastOutcome = lastOutcome,
                )
            }
        }
        return NodeExecutionResult(lastOutcome, joinedHandoffs)
    }

    private suspend fun executeStep(
        step: LoopNode.Step,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        iteration: Int,
        localGuardrails: LoopGuardrails,
        inheritedHandoffs: List<HandoffPacket> = emptyList(),
    ): StepOutcome? {
        // Idempotent resume: skip steps already committed in ledger.jsonl, replaying that exact nodePath's historical outcome
        val replayedOutcome = stateLock.withLock {
            state.replayCompletedNodePathOutcome(nodePath, trackId, step.id)
        }
        if (replayedOutcome.first) {
            return replayedOutcome.second
        }

        awaitPauseOrSingleStep(trackId)
        if (isTrackStopped(trackId)) return null
        if (!checkGlobalBudget(trackId)) return null

        val role = plan.roles[step.roleId]
            ?: throw IllegalStateException("Role '${step.roleId}' not found for step '${step.id}'")

        // Approval gate (supports interactive UI confirm or UnattendedApprovalPolicy)
        if (step.requireHumanApproval) {
            val approved = requestApproval(trackId, step, role, localGuardrails.unattendedApproval)
            if (!approved) {
                stop("Approval denied for step '${step.id}' (policy=${localGuardrails.unattendedApproval})")
                return null
            }
        }

        val maxAttempts = (step.maxStepRetries.coerceAtLeast(0)) + 1
        val stepTimeoutMs = step.stepTimeoutMs ?: localGuardrails.stepTimeoutMs
        var attempt = 0
        var finalOutcome: StepOutcome? = null
        var priorFailedAttemptContext: String? = null

        while (attempt < maxAttempts && !isTrackStopped(trackId)) {
            if (attempt > 0 && !checkGlobalBudget(trackId)) break
            attempt++
            val stepRunId = "sr-${uuidv7()}"
            val wasInterrupted = stateLock.withLock { previouslyInFlightNodePaths.remove(nodePath) } ||
                priorFailedAttemptContext != null
            val isReadOnly = role.readOnly || workspace.readOnly

            // Two-phase mailbox peek (messages are NOT acked until StepCompleted commits)
            val peekedMails = stateLock.withLock {
                if (!step.consumeMailbox.isNullOrBlank()) {
                    state.mailQueues[step.consumeMailbox]?.toList().orEmpty()
                } else {
                    emptyList()
                }
            }
            val directivesForStep = stateLock.withLock {
                state.pendingDirectives.values.filter { it.trackId == null || it.trackId == trackId }
            }
            val prevSessionFile = stateLock.withLock { state.lastSessionByTrack[trackId] }
            val prevRoleSessionFile = stateLock.withLock { state.lastSessionByTrackRole["$trackId::${role.id}"] }
            val prevRoleSessionSteps = stateLock.withLock {
                prevRoleSessionFile?.let { state.stepCountBySessionFile[it] } ?: 0
            }
            val trackPrevHandoff = stateLock.withLock { state.lastHandoffByTrack[trackId] }
            val bestInherited = inheritedHandoffs.maxWithOrNull(compareBy<HandoffPacket> { it.seq }.thenBy { it.timestampMs })
            val useInherited = bestInherited != null && bestInherited.isStrictlyNewerThan(trackPrevHandoff)
            val (prevHandoff, upstreamHandoffs) = when {
                useInherited && inheritedHandoffs.size > 1 -> null to inheritedHandoffs
                useInherited && inheritedHandoffs.size == 1 -> inheritedHandoffs[0] to emptyList()
                else -> trackPrevHandoff to emptyList()
            }
            val bbSnapshot = stateLock.withLock { state.blackboard.toMap() }
            // Read-only / FollowTrack auditors must inspect live git state rather than stale cached writer snapshots.
            val gitSummary = workspaceManager.gitShortSummary(
                effectiveCwd = workspace.effectiveCwd,
                preferCached = !isReadOnly && workspace.followTargetTrackId == null,
            )
            val preHeadOid = workspaceManager.currentCachedHeadOid(workspace.effectiveCwd)
            val prePorcelainMap = workspaceManager.currentCachedPorcelainMap(workspace.effectiveCwd)

            val debugSessionParams = isDebugSessionParamsEnabled()
            val candidateCliWireLog = if (debugSessionParams) store.debugCliWireLogPath else null

            val acquired = trackSessions.acquireForStep(
                runId = runId,
                stepRunId = stepRunId,
                step = step,
                role = role,
                effectiveCwd = workspace.effectiveCwd,
                forceReadOnly = workspace.readOnly,
                previousTrackSessionFile = prevSessionFile,
                previousRoleSessionFile = prevRoleSessionFile,
                previousRoleSessionSteps = prevRoleSessionSteps,
                blackboardReader = { stateLock.withLock { state.blackboard.toMap() } },
                cliWireLogFile = candidateCliWireLog,
            )
            val session = acquired.session
            val sessionFile = session.sessionManager.getSessionFile()
            val executesExternal = session.agent.activeCapabilities.executesToolsExternally
            val handoffPath = if (executesExternal && !isReadOnly) store.handoffFilePath(stepRunId) else null
            val preferInlineContract = if (executesExternal) {
                val effPerm = session.effectiveCliPermissionPolicy()
                val cliCfg = host.settingsManager.getCliBackendsSettings().configForProvider(session.model.provider)
                isReadOnly || cliCfg.sandbox || effPerm != CliPermissionPolicy.YOLO
            } else {
                false
            }
            val isReusedSession = acquired.acquisitionMode == SessionAcquisitionMode.REUSED_ROLE ||
                acquired.acquisitionMode == SessionAcquisitionMode.REOPENED_FROM_DISK
            val previousHandoffFromSameSession = isReusedSession &&
                prevHandoff != null &&
                !sessionFile.isNullOrBlank() &&
                prevHandoff.sessionFile == sessionFile
            val seenBlackboardVersions = if (isReusedSession && !sessionFile.isNullOrBlank()) {
                stateLock.withLock { sessionDeliveredBlackboardByFile[sessionFile].orEmpty() }
            } else {
                emptyMap()
            }
            val prevReportPreview = if (previousHandoffFromSameSession) null else loadPreviousReportPreview(prevHandoff)
            val upstreamReportPreviews = if (upstreamHandoffs.isNotEmpty()) {
                val perBranchCap = (32_000 / upstreamHandoffs.size).coerceAtLeast(4_000)
                buildMap(upstreamHandoffs.size) {
                    for (uh in upstreamHandoffs) {
                        loadPreviousReportPreview(uh, maxChars = perBranchCap)?.let { put(uh.stepRunId, it) }
                    }
                }
            } else {
                emptyMap()
            }

            val assembledPrompt = LoopPromptAssembler.assembleStepPrompt(
                plan = plan,
                step = step,
                role = role,
                trackId = trackId,
                iteration = iteration,
                previousHandoff = prevHandoff,
                blackboard = bbSnapshot,
                peekedMails = peekedMails,
                pendingDirectives = directivesForStep,
                gitSummary = gitSummary,
                executesToolsExternally = executesExternal,
                isReadOnly = isReadOnly,
                handoffFilePath = handoffPath,
                wasInterruptedPreviously = wasInterrupted,
                retryContext = priorFailedAttemptContext,
                upstreamHandoffs = upstreamHandoffs,
                previousReportPreview = prevReportPreview,
                preferInlineContract = preferInlineContract,
                upstreamReportPreviews = upstreamReportPreviews,
                isReusedSession = isReusedSession,
                previousHandoffFromSameSession = previousHandoffFromSameSession,
                seenBlackboardVersions = seenBlackboardVersions,
            )
            val promptText = assembledPrompt.text
            val deliveredMailIdSet = assembledPrompt.deliveredMailIds.toHashSet()
            val deliveredMails = if (deliveredMailIdSet.isEmpty()) emptyList() else peekedMails.filter { it.id in deliveredMailIdSet }

            val (startedEntry, _) = commitEntry { seq, ts ->
                LoopLedgerEntry.StepStarted(seq, ts, stepRunId, trackId, nodePath, step.id, role.id, iteration, sessionFile)
            }
            updateTrackStepStart(trackId, role.id, step.id, nodePath, iteration, workspace.effectiveCwd, workspace.branchName)
            emitEvent(
                LoopEvent.StepStarted(
                    runId = runId,
                    stepRunId = stepRunId,
                    trackId = trackId,
                    nodePath = nodePath,
                    stepId = step.id,
                    roleId = role.id,
                    iteration = iteration,
                    sessionFile = sessionFile,
                    effectiveCwd = workspace.effectiveCwd,
                    timestampMs = startedEntry.timestampMs,
                ),
            )
            if (debugSessionParams) {
                val rawDebug = LoopSessionDebugFormatter.buildSnapshot(
                    runId = runId,
                    stepRunId = stepRunId,
                    trackId = trackId,
                    nodePath = nodePath,
                    step = step,
                    role = role,
                    iteration = iteration,
                    attempt = attempt,
                    maxAttempts = maxAttempts,
                    timestampMs = startedEntry.timestampMs,
                    workspace = workspace,
                    serializedWorkspaceLock = serializedWorkspaceLock,
                    projectTrusted = host.projectTrusted,
                    stepTimeoutMs = stepTimeoutMs,
                    wasInterruptedPreviously = wasInterrupted,
                    acquired = acquired,
                    cliSettings = host.settingsManager.getCliBackendsSettings(),
                    assembledPrompt = assembledPrompt,
                    handoffFilePath = handoffPath,
                    previousHandoff = prevHandoff ?: upstreamHandoffs.firstOrNull(),
                    blackboard = bbSnapshot,
                    peekedMailCount = peekedMails.size,
                    pendingDirectivesCount = directivesForStep.size,
                    gitSummary = gitSummary,
                )
                val persistedDebug = store.saveStepSessionDebug(rawDebug)
                emitEvent(
                    LoopEvent.StepSessionDebug(
                        runId = runId,
                        snapshot = persistedDebug,
                        timestampMs = startedEntry.timestampMs,
                    ),
                )
            }

            val stepWirePrefix = buildStepSessionWirePrefix(runId, trackId, step.id, role.id)
            val stepCaptureLock = createPikLock()
            val capturedStepAssistants = mutableListOf<dev.pik.ai.model.AssistantMessage>()
            val deliveredUserTexts = mutableListOf<String>()
            val unsub = session.subscribe { sessEv ->
                if (sessEv is dev.pik.coding.runtime.AgentSessionEvent.Agent) {
                    val aev = sessEv.event
                    if (aev is dev.pik.agent.AgentEvent.MessageEnd) {
                        aev.message.asAssistantOrNull()?.let { asst ->
                            stepCaptureLock.withLock { capturedStepAssistants += asst }
                        }
                        aev.message.asUserOrNull()?.let { userMsg ->
                            val txt = contentText(userMsg.content).trim()
                            if (txt.isNotEmpty()) {
                                stepCaptureLock.withLock { deliveredUserTexts += txt }
                            }
                        }
                    }
                }
                if (!hasSessionEventListeners()) return@subscribe
                emitSessionEvent(
                    LoopEvent.StepSessionEvent(
                        runId = runId,
                        trackId = trackId,
                        stepId = step.id,
                        roleId = role.id,
                        sessionEvent = sessEv,
                        timestampMs = currentTimeMillis(),
                    ).also { it.preEscapedPrefix = stepWirePrefix },
                )
            }

            var rawOutcome: StepOutcome
            var serializedGitSnapshot: Pair<String, String>? = null
            var usageDelta = SessionUsageSnapshot(0L, 0.0)
            var thrownError: Throwable? = null
            var stepCleanAssistantText = ""
            var stepIntermediateTurnNotes = ""
            var verifiedLiveSteeredIds: List<String> = emptyList()
            val extractionWarnings = mutableListOf<String>()

            try {
                val holdWriteLock = serializedWorkspaceLock && !isReadOnly
                rawOutcome = workspaceManager.withWriteLockIfNeeded(holdWriteLock) {
                    stepCaptureLock.withLock {
                        capturedStepAssistants.clear()
                        deliveredUserTexts.clear()
                    }
                    val preMsgs = session.messages
                    val prePromptMsgCount = preMsgs.size
                    val prePromptLastAssistant = preMsgs.lastOrNull { it.asAssistantOrNull() != null }?.asAssistantOrNull()
                    stateLock.withLock { activeSessionsByTrack[trackId] = session }
                    try {
                        withTimeout(stepTimeoutMs) {
                            // Pull-based await: prompt() returns AFTER finally { promptRunning = false; activePrompts-- }
                            session.prompt(promptText)
                        }
                    } finally {
                        val supportsLiveSteer = session.agent.activeCapabilities.supportsLiveSteer
                        val (steeredEntries, leftoverQueued) = stateLock.withLock {
                            if (activeSessionsByTrack[trackId] === session) {
                                activeSessionsByTrack.remove(trackId)
                            }
                            val recorded = liveSteeredDirectivesByTrack.remove(trackId).orEmpty()
                            val leftover = session.agent.clearSteeringQueue()
                            recorded to leftover
                        }
                        if (steeredEntries.isNotEmpty()) {
                            val leftoverTexts = leftoverQueued
                                .mapNotNull { it.asUserOrNull()?.let { u -> contentText(u.content).trim() } }
                                .toMutableList()
                            val observedUsers = stepCaptureLock.withLock { deliveredUserTexts.toMutableList() }
                            val initIdx = observedUsers.indexOf(promptText.trim())
                            if (initIdx >= 0) observedUsers.removeAt(initIdx)
                            val confirmed = ArrayList<String>(steeredEntries.size)
                            for ((dirId, dirText) in steeredEntries) {
                                val norm = dirText.trim()
                                val leftoverIdx = leftoverTexts.indexOf(norm)
                                if (leftoverIdx >= 0) {
                                    leftoverTexts.removeAt(leftoverIdx)
                                    continue
                                }
                                if (!supportsLiveSteer) {
                                    val delivIdx = observedUsers.indexOf(norm)
                                    if (delivIdx >= 0) {
                                        observedUsers.removeAt(delivIdx)
                                        confirmed += dirId
                                    }
                                } else {
                                    confirmed += dirId
                                }
                            }
                            verifiedLiveSteeredIds = confirmed
                        }
                    }

                    val allStepAssistants = stepCaptureLock.withLock { capturedStepAssistants.toList() }.ifEmpty {
                        val allMsgs = session.messages
                        val newStart = if (allMsgs.size > prePromptMsgCount) prePromptMsgCount else 0
                        buildList {
                            for (idx in newStart until allMsgs.size) {
                                val candidate = allMsgs[idx].asAssistantOrNull()
                                if (candidate != null && candidate !== prePromptLastAssistant) {
                                    add(candidate)
                                }
                            }
                        }
                    }
                    val lastAssistant = allStepAssistants.lastOrNull()
                    val separatedText = LoopOutcomeExtractor.separatePrimaryAndIntermediateTurns(
                        assistants = allStepAssistants,
                        stripResultBlocks = true,
                    )
                    stepCleanAssistantText = separatedText.primaryText
                    stepIntermediateTurnNotes = separatedText.intermediateNotes
                    val capturedSignal = acquired.extension.consumeCapturedSignal()
                    var extracted = LoopOutcomeExtractor.extract(
                        step = step,
                        capturedToolSignal = capturedSignal,
                        lastAssistant = lastAssistant,
                        handoffFilePath = handoffPath,
                        fs = host.fs,
                        stepAssistants = allStepAssistants,
                        onWarning = { warn -> extractionWarnings += warn },
                    )
                    if (lastAssistant == null && capturedSignal == null && extracted.source == "fallback") {
                        extracted = StepOutcome(
                            verdict = "ERROR",
                            summary = "Step completed without producing an assistant response",
                            done = false,
                            source = "missing_assistant",
                            failed = true,
                            errorMessage = "Step completed without producing an assistant response",
                        )
                    }
                    if (step.verifier != null && !extracted.failed) {
                        extracted = LoopOutcomeExtractor.runVerifier(
                            verifier = step.verifier,
                            effectiveCwd = workspace.effectiveCwd,
                            outcome = extracted,
                            processExecutor = host.processExecutor,
                        )
                        emitEvent(
                            LoopEvent.VerifierFinished(
                                runId = runId,
                                trackId = trackId,
                                stepId = step.id,
                                command = step.verifier.command,
                                passed = extracted.verifierPassed == true,
                                outputTail = extracted.verifierOutput.orEmpty(),
                                timestampMs = currentTimeMillis(),
                            ),
                        )
                    }
                    if (!extracted.failed && workspace.isWorktree && workspace.commitEachStep) {
                        workspaceManager.commitWorktreeStepIfDirty(workspace, step.id, iteration, extracted.summary)
                    }
                    if (holdWriteLock) {
                        serializedGitSnapshot = workspaceManager.collectGitProgressSnapshot(
                            effectiveCwd = workspace.effectiveCwd,
                            isReadOnly = isReadOnly,
                        )
                    }
                    extracted
                }
            } catch (te: TimeoutCancellationException) {
                if (isTrackStopped(trackId)) {
                    withContext(NonCancellable) { runCatching { session.abort() } }
                    throw te
                }
                withContext(NonCancellable) { runCatching { session.abort() } }
                thrownError = te
                rawOutcome = StepOutcome(
                    verdict = "TIMED_OUT",
                    summary = "Step '${step.id}' timed out after ${stepTimeoutMs}ms",
                    failed = true,
                    errorMessage = te.message ?: "Timed out after ${stepTimeoutMs}ms",
                    source = "timeout",
                )
            } catch (ce: CancellationException) {
                withContext(NonCancellable) { runCatching { session.abort() } }
                throw ce
            } catch (t: Throwable) {
                thrownError = t
                rawOutcome = StepOutcome(
                    verdict = "ERROR",
                    summary = t.message ?: t.toString(),
                    failed = true,
                    errorMessage = t.message ?: t.toString(),
                    source = "exception",
                )
            } finally {
                unsub()
                stateLock.withLock {
                    if (activeSessionsByTrack[trackId] === session) {
                        activeSessionsByTrack.remove(trackId)
                    }
                }
                usageDelta = withContext(NonCancellable) {
                    trackSessions.releaseAfterStep(acquired, step, role, workspace.effectiveCwd, workspace.readOnly)
                }
            }

            // If the run or track was intentionally stopped while this step was active, exit cleanly
            // without retrying, recording a synthetic failed StepCompleted, or flipping STOPPED -> FAILED.
            if (isTrackStopped(trackId) && !stateLock.withLock { failedRequested }) {
                break
            }

            for (warn in extractionWarnings) {
                emitEvent(LoopEvent.Warning(runId, trackId, warn, currentTimeMillis()))
            }

            // Persist full step Markdown report so downstream fresh sessions (or retry attempts) can read
            // complete findings without relying solely on truncated inline summaries.
            if (!rawOutcome.failed) {
                val malformedHandoffRaw = if (rawOutcome.source != "file:handoff") {
                    LoopOutcomeExtractor.readBoundedHandoffFile(handoffPath, host.fs, deleteAfterRead = false)
                } else {
                    null
                }
                val reportBodyText = buildString {
                    if (!malformedHandoffRaw.isNullOrBlank()) {
                        appendLine("### Malformed Handoff JSON Preserved for Diagnostics")
                        appendLine()
                        appendLine("```text")
                        appendLine(malformedHandoffRaw)
                        appendLine("```")
                    }
                    if (stepCleanAssistantText.isNotBlank()) {
                        if (isNotEmpty()) appendLine()
                        append(stepCleanAssistantText)
                    }
                }.trim()
                if (LoopOutcomeExtractor.shouldPersistStepReport(rawOutcome, reportBodyText, stepIntermediateTurnNotes)) {
                    val reportMd = LoopOutcomeExtractor.buildStepReportMarkdown(
                        stepRunId = stepRunId,
                        trackId = trackId,
                        stepId = step.id,
                        roleId = role.id,
                        iteration = iteration,
                        outcome = rawOutcome,
                        cleanAssistantText = reportBodyText,
                        sessionFile = sessionFile,
                        intermediateTurnNotes = stepIntermediateTurnNotes,
                    )
                    store.saveStepReport(stepRunId, reportMd)?.let { savedReport ->
                        rawOutcome = rawOutcome.copy(reportFile = savedReport)
                    }
                }
            } else {
                // Capture any partial assistant output across ALL turns or orphan handoff file written right before failure/timeout.
                val orphanHandoffRaw = LoopOutcomeExtractor.readBoundedHandoffFile(handoffPath, host.fs, deleteAfterRead = true)
                val partialText = stepCleanAssistantText.ifBlank {
                    val captured = stepCaptureLock.withLock { capturedStepAssistants.toList() }
                    LoopOutcomeExtractor.aggregateAssistantText(captured, stripResultBlocks = true)
                }
                val combinedPartial = buildString {
                    if (!orphanHandoffRaw.isNullOrBlank()) {
                        appendLine("### Orphan Handoff JSON Written Before Failure")
                        appendLine()
                        appendLine("```json")
                        appendLine(orphanHandoffRaw)
                        appendLine("```")
                    }
                    if (partialText.isNotBlank()) {
                        if (isNotEmpty()) appendLine()
                        append(partialText)
                    }
                }.trim()
                if (combinedPartial.isNotBlank()) {
                    val partialMd = LoopOutcomeExtractor.buildStepReportMarkdown(
                        stepRunId = stepRunId,
                        trackId = trackId,
                        stepId = step.id,
                        roleId = role.id,
                        iteration = iteration,
                        outcome = rawOutcome,
                        cleanAssistantText = combinedPartial,
                        sessionFile = sessionFile,
                        partialAttemptNote = "Attempt $attempt/$maxAttempts failed (${rawOutcome.errorMessage ?: rawOutcome.verdict}); partial output preserved for recovery.",
                    )
                    store.saveStepReport(stepRunId, partialMd)?.let { savedPartial ->
                        rawOutcome = rawOutcome.copy(reportFile = savedPartial)
                    }
                }
            }

            if (rawOutcome.failed && attempt < maxAttempts &&
                (step.onError == StepErrorPolicy.RETRY_THEN_PAUSE || step.onError == StepErrorPolicy.RETRY_THEN_ABORT)
            ) {
                val rawErr = (rawOutcome.errorMessage ?: rawOutcome.summary).replace('\r', ' ').replace('\n', ' ').trim()
                val boundedErr = if (rawErr.length > 300) rawErr.take(286) + "...(trimmed)" else rawErr
                priorFailedAttemptContext = buildString {
                    append("Attempt $attempt/$maxAttempts failed (${rawOutcome.verdict}: $boundedErr).")
                    rawOutcome.reportFile?.let { append("\nPartial output report from failed attempt: $it") }
                    sessionFile?.takeIf { it.isNotBlank() }?.let { append("\nFailed attempt session transcript: $it") }
                    append("\nInspect the partial report and workspace state first so completed work is reused rather than redone from scratch.")
                }
                commitEntry { seq, ts ->
                    LoopLedgerEntry.StepAttemptFailed(
                        seq = seq,
                        timestampMs = ts,
                        stepRunId = stepRunId,
                        trackId = trackId,
                        nodePath = nodePath,
                        stepId = step.id,
                        roleId = role.id,
                        iteration = iteration,
                        attempt = attempt,
                        errorMessage = rawOutcome.errorMessage,
                        sessionFile = sessionFile,
                        deltaTokens = usageDelta.totalTokens,
                        deltaCostUsd = usageDelta.totalCostUsd,
                    )
                }
                if (!checkGlobalBudget(trackId)) {
                    break
                }
                val backoffMs = computeBackoffMs(localGuardrails, attempt)
                emitEvent(
                    LoopEvent.Warning(
                        runId = runId,
                        trackId = trackId,
                        message = "Step '${step.id}' attempt $attempt failed (${rawOutcome.errorMessage}); retrying in ${backoffMs}ms",
                        timestampMs = currentTimeMillis(),
                    ),
                )
                awaitInterruptibleDelay(backoffMs, trackId)
                continue
            }

            // Collect git snapshot outside commit mutex so subprocess I/O never stalls sibling commits
            val (gitHead, gitPorcelain) = serializedGitSnapshot ?: workspaceManager.collectGitProgressSnapshot(
                effectiveCwd = workspace.effectiveCwd,
                isReadOnly = isReadOnly,
            )
            val stepGitDelta = if (!isReadOnly && !rawOutcome.failed) {
                workspaceManager.recordStepWorkspaceDelta(
                    effectiveCwd = workspace.effectiveCwd,
                    preHeadOid = preHeadOid,
                    postHeadOid = gitHead,
                    prePorcelainMap = prePorcelainMap,
                    postPorcelainBody = gitPorcelain,
                )
            } else {
                null
            }
            // Commit StepCompleted atomically (acknowledging ONLY delivered mails, consuming ONLY verified
            // directives, and publishing outgoing mails/blackboard in strict ledger seq order)
            val ackedIds = if (!rawOutcome.failed) deliveredMails.map { it.id } else emptyList()
            val consumedDirIds = if (!rawOutcome.failed) {
                if (verifiedLiveSteeredIds.isEmpty()) {
                    directivesForStep.map { it.id }
                } else {
                    (directivesForStep.map { it.id } + verifiedLiveSteeredIds).distinct()
                }
            } else {
                emptyList()
            }
            val latestAckedSeq = deliveredMails.maxOfOrNull { it.seq } ?: 0L
            val bbWrites = if (!rawOutcome.failed) rawOutcome.blackboardWrites else emptyMap()
            val countsAsCompleted = !rawOutcome.failed || step.onError == StepErrorPolicy.SKIP_AND_CONTINUE

            var outgoingMsgs: List<MailboxMessage> = emptyList()
            var updatedBbEntries: List<BlackboardEntry> = emptyList()
            var stagnationTriggered = false
            var consecutiveFailCount = 0

            val completedEntry = ledgerCommitMutex.withLock {
                val now = currentTimeMillis()
                val (builtMsgs, bbVersionSum) = stateLock.withLock {
                    val msgs = if (!rawOutcome.failed) {
                        rawOutcome.outgoingMails.map { om ->
                            MailboxMessage(
                                id = "mail-${uuidv7()}",
                                seq = state.allocateMailSeq(),
                                channel = om.channel,
                                fromTrackId = trackId,
                                fromRoleId = role.id,
                                fromStepId = step.id,
                                body = om.body,
                                timestampMs = now,
                                verdict = rawOutcome.verdict,
                                reportFile = rawOutcome.reportFile,
                                gitBaseHead = stepGitDelta?.preHead,
                                gitHead = stepGitDelta?.postHead,
                                changedFiles = stepGitDelta?.changedFiles.orEmpty(),
                            )
                        }
                    } else {
                        emptyList()
                    }
                    msgs to (state.blackboardVersionSum() + bbWrites.size)
                }
                outgoingMsgs = builtMsgs
                val fingerprint = workspaceManager.computeProgressFingerprintFromSnapshot(
                    isReadOnly = isReadOnly,
                    gitHead = gitHead,
                    gitPorcelain = gitPorcelain,
                    outcome = rawOutcome,
                    latestAckedMailSeq = latestAckedSeq,
                    blackboardVersionSum = bbVersionSum,
                )
                val entry = store.append { seq, ts ->
                    LoopLedgerEntry.StepCompleted(
                        seq = seq,
                        timestampMs = ts,
                        stepRunId = stepRunId,
                        trackId = trackId,
                        nodePath = nodePath,
                        stepId = step.id,
                        roleId = role.id,
                        iteration = iteration,
                        outcome = rawOutcome,
                        sessionFile = sessionFile,
                        deltaTokens = usageDelta.totalTokens,
                        deltaCostUsd = usageDelta.totalCostUsd,
                        ackedMailIds = ackedIds,
                        consumedDirectiveIds = consumedDirIds,
                        blackboardWrites = bbWrites,
                        outgoingMails = outgoingMsgs,
                        progressFingerprint = fingerprint,
                        countsAsCompleted = countsAsCompleted,
                    )
                }
                stateLock.withLock {
                    updatedBbEntries = state.apply(entry)
                    if (!rawOutcome.failed && !sessionFile.isNullOrBlank()) {
                        val mergedSeen = LinkedHashMap<String, Long>(seenBlackboardVersions)
                        val (deliveredRelevant, _) = LoopPromptAssembler.selectRelevantBlackboardEntries(step, bbSnapshot)
                        for (e in deliveredRelevant) {
                            mergedSeen[e.key] = maxOf(mergedSeen[e.key] ?: 0L, e.version)
                        }
                        for (u in updatedBbEntries) {
                            mergedSeen[u.key] = maxOf(mergedSeen[u.key] ?: 0L, u.version)
                        }
                        sessionDeliveredBlackboardByFile[sessionFile] = mergedSeen
                    }
                    consecutiveFailCount = state.consecutiveFailuresByTrack[trackId] ?: 0
                    val nextStreak = state.noProgressStreakByTrack[trackId] ?: 0
                    stagnationTriggered = localGuardrails.noProgressLimit > 0 &&
                        nextStreak >= localGuardrails.noProgressLimit &&
                        !rawOutcome.done &&
                        !rawOutcome.verdict.equals("DONE", true) &&
                        !rawOutcome.verdict.equals("APPROVED", true)
                    if (outgoingMsgs.isNotEmpty()) {
                        signalMailboxLocked()
                    }
                }
                entry
            }

            // Notify downstream event consumers
            for (bbe in updatedBbEntries) {
                emitEvent(LoopEvent.BlackboardUpdated(runId, bbe, completedEntry.timestampMs))
            }
            for (m in outgoingMsgs) {
                emitEvent(LoopEvent.MailboxPosted(runId, m, completedEntry.timestampMs))
            }
            emitEvent(
                LoopEvent.StepCompleted(
                    runId = runId,
                    stepRunId = stepRunId,
                    trackId = trackId,
                    nodePath = nodePath,
                    stepId = step.id,
                    roleId = role.id,
                    iteration = iteration,
                    outcome = rawOutcome,
                    deltaTokens = usageDelta.totalTokens,
                    deltaCostUsd = usageDelta.totalCostUsd,
                    sessionFile = sessionFile,
                    timestampMs = completedEntry.timestampMs,
                ),
            )
            saveCurrentCheckpoint(force = false)
            refreshSnapshot()

            // Post-step failure / stagnation guardrails
            if (rawOutcome.failed) {
                val failMsg = rawOutcome.errorMessage ?: thrownError?.message ?: "Step '${step.id}' failed"
                if (consecutiveFailCount >= localGuardrails.maxConsecutiveFailures) {
                    failRun("Track '$trackId' hit maxConsecutiveFailures ($consecutiveFailCount): $failMsg")
                } else {
                    when (step.onError) {
                        StepErrorPolicy.RETRY_THEN_ABORT -> failRun("Step '${step.id}' failed: $failMsg")
                        StepErrorPolicy.RETRY_THEN_PAUSE, StepErrorPolicy.PAUSE_IMMEDIATELY -> {
                            if (host.uiContextProvider().hasUi) {
                                pause("Step '${step.id}' failed: $failMsg")
                            } else {
                                // Headless safety: never hang indefinitely in pause when no interactive UI is attached
                                failRun("Step '${step.id}' failed in headless mode: $failMsg")
                            }
                        }
                        StepErrorPolicy.SKIP_AND_CONTINUE -> Unit
                    }
                }
            } else if (stagnationTriggered) {
                handleStagnation(trackId, localGuardrails)
            }

            finalOutcome = rawOutcome
            break
        }
        return finalOutcome
    }

    private fun loadPreviousReportPreview(handoff: HandoffPacket?, maxChars: Int = 64_000): String? {
        val path = handoff?.reportFile?.takeIf { it.isNotBlank() } ?: return null
        if (!host.fs.exists(path) || !host.fs.isFile(path)) return null
        val size = runCatching { host.fs.fileSize(path) }.getOrDefault(-1L)
        if (size <= 0L || size > 1_024_000L) return null
        val raw = runCatching { host.fs.readText(path) }.getOrNull()?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val normalized = raw.replace("\r\n", "\n")
        val fullSectionBody = extractFullAssistantOutputSection(normalized) ?: return null
        // Exclude appended intermediate turn narration if present so inline preview carries only primary findings.
        val notesMarker = "\n## Intermediate Turn Notes\n"
        val notesIdx = fullSectionBody.lastIndexOf(notesMarker)
        val primaryOnly = (if (notesIdx >= 0) fullSectionBody.substring(0, notesIdx) else fullSectionBody).trim()
        if (primaryOnly.isEmpty() || primaryOnly == handoff.summary || primaryOnly in handoff.summary) return null
        return if (primaryOnly.length > maxChars) {
            // Preserve both head and tail when even the 64KB preview loader cap is exceeded.
            val headLen = (maxChars * 2) / 3
            val tailLen = (maxChars - headLen - 40).coerceAtLeast(256)
            primaryOnly.take(headLen) + "\n...(omitted)...\n" + primaryOnly.takeLast(tailLen)
        } else {
            primaryOnly
        }
    }

    private fun extractFullAssistantOutputSection(markdown: String): String? {
        val marker = "\n## Full Assistant Output\n"
        val idx = markdown.lastIndexOf(marker)
        if (idx >= 0) {
            return markdown.substring(idx + marker.length).trim()
        }
        val prefix = "## Full Assistant Output\n"
        if (markdown.startsWith(prefix)) {
            return markdown.substring(prefix.length).trim()
        }
        return null
    }

    private suspend fun handleStagnation(trackId: String, guardrails: LoopGuardrails) {
        val msg = "Track '$trackId' detected no progress for ${guardrails.noProgressLimit} consecutive steps"
        emitEvent(LoopEvent.Warning(runId, trackId, msg, currentTimeMillis()))
        when (guardrails.onStagnation) {
            StagnationAction.CONTINUE -> Unit
            StagnationAction.PAUSE -> {
                if (host.uiContextProvider().hasUi) {
                    pause(msg)
                } else {
                    stop("$msg (headless fail-stop)")
                }
            }
            StagnationAction.STOP_TRACK -> stopSingleTrack(trackId, msg)
            StagnationAction.STOP_RUN -> stop(msg)
        }
    }

    private suspend fun awaitTrigger(
        trigger: TriggerPolicy,
        trackId: String,
        iteration: Int,
        lastIterationStartedAtMs: Long,
    ): Boolean = when (trigger) {
        is TriggerPolicy.Immediate -> !isTrackStopped(trackId)
        is TriggerPolicy.Cooldown -> {
            if (iteration > 1 && trigger.delayMs > 0L) {
                awaitInterruptibleDelay(trigger.delayMs, trackId)
            }
            !isTrackStopped(trackId)
        }
        is TriggerPolicy.Interval -> {
            if (iteration > 1 && trigger.intervalMs > 0L && lastIterationStartedAtMs > 0L) {
                val elapsed = (currentTimeMillis() - lastIterationStartedAtMs).coerceAtLeast(0L)
                val remaining = trigger.intervalMs - elapsed
                if (remaining > 0L) {
                    awaitInterruptibleDelay(remaining, trackId)
                }
            }
            !isTrackStopped(trackId)
        }
        is TriggerPolicy.OnMailbox -> {
            if (iteration == 1 && trigger.runFirstImmediately) {
                !isTrackStopped(trackId)
            } else {
                waitForMailboxMessage(trigger.channel, trackId, trigger.idleTimeoutMs)
            }
        }
    }

    private suspend fun awaitInterruptibleDelay(delayMs: Long, trackId: String) {
        if (delayMs <= 0L) return
        val deadline = currentTimeMillis() + delayMs
        while (true) {
            currentCoroutineContext().ensureActive()
            val gate: CompletableDeferred<Unit> = stateLock.withLock {
                if (stopRequested || trackId in stoppedTracks) null else controlEpoch
            } ?: return
            val remaining = deadline - currentTimeMillis()
            if (remaining <= 0L) return
            withTimeoutOrNull(remaining) {
                gate.await()
            }
        }
    }

    private suspend fun waitForMailboxMessage(channel: String, trackId: String, idleTimeoutMs: Long?): Boolean {
        val deadline = idleTimeoutMs?.let { currentTimeMillis() + it }
        while (true) {
            currentCoroutineContext().ensureActive()
            val (result, gate) = stateLock.withLock {
                when {
                    stopRequested || trackId in stoppedTracks -> false to null
                    !state.mailQueues[channel].isNullOrEmpty() -> true to null
                    channel in state.closedMailboxes -> false to null
                    else -> null to mailboxEpoch
                }
            }
            if (result != null) return result
            if (deadline != null && currentTimeMillis() >= deadline) return false
            updateTrackStatus(trackId, TrackRunStatus.WAITING, "Waiting on mailbox '$channel'")
            if (deadline != null) {
                val remaining = deadline - currentTimeMillis()
                if (remaining <= 0L) return false
                withTimeoutOrNull(remaining) {
                    gate!!.await()
                }
            } else {
                gate!!.await()
            }
        }
    }

    private suspend fun closeMailboxChannel(channel: String) {
        val entry = ledgerCommitMutex.withLock {
            val alreadyClosed = stateLock.withLock { channel in state.closedMailboxes }
            if (alreadyClosed) return@withLock null
            val appended = store.append { seq, ts -> LoopLedgerEntry.MailboxClosed(seq, ts, channel) }
            stateLock.withLock {
                state.apply(appended)
                signalMailboxLocked()
            }
            appended
        } ?: return
        emitEvent(LoopEvent.MailboxClosed(runId, channel, entry.timestampMs))
    }

    private suspend fun awaitPauseOrSingleStep(trackId: String) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val gate: CompletableDeferred<Unit> = stateLock.withLock {
                when {
                    stopRequested || trackId in stoppedTracks -> null
                    !paused -> null
                    globalSingleStepPermits > 0 -> {
                        globalSingleStepPermits--
                        null
                    }
                    (pendingSingleStepGrants[trackId] ?: 0) > 0 -> {
                        pendingSingleStepGrants[trackId] = pendingSingleStepGrants.getValue(trackId) - 1
                        null
                    }
                    else -> controlEpoch
                }
            } ?: return
            updateTrackStatus(trackId, TrackRunStatus.PAUSED, "Paused")
            gate.await()
        }
    }

    private suspend fun requestApproval(
        trackId: String,
        step: LoopNode.Step,
        role: RoleSpec,
        unattendedPolicy: UnattendedApprovalPolicy,
    ): Boolean {
        val ui = trackUiContextFactory?.invoke(trackId, role.id) ?: host.uiContextProvider()
        if (ui.hasUi) {
            return ui.confirm(
                title = "Loop Approval [$trackId · ${role.id}]",
                message = "Approve execution of step '${step.id}'?",
            )
        }
        return when (unattendedPolicy) {
            UnattendedApprovalPolicy.AUTO_APPROVE -> true
            UnattendedApprovalPolicy.FAIL_CLOSED -> false
            UnattendedApprovalPolicy.PAUSE_FOR_USER -> {
                if (!host.supportsPauseControl) {
                    emitEvent(
                        LoopEvent.Warning(
                            runId = runId,
                            trackId = trackId,
                            message = "Step '${step.id}' requires approval (PAUSE_FOR_USER), but no interactive control channel is attached; failing closed.",
                            timestampMs = currentTimeMillis(),
                        ),
                    )
                    false
                } else {
                    pause("Waiting for approval on step '${step.id}'")
                    awaitPauseOrSingleStep(trackId)
                    !isTrackStopped(trackId)
                }
            }
        }
    }

    private suspend fun checkGlobalBudget(trackId: String): Boolean {
        val g = plan.guardrails
        val now = currentTimeMillis()
        val reason: String? = stateLock.withLock {
            val activeElapsedMs = state.activeElapsedMs(now)
            when {
                state.totalSteps >= g.maxTotalSteps -> "Reached maxTotalSteps (${g.maxTotalSteps})"
                g.maxTotalTokens != null && state.totalTokens >= g.maxTotalTokens -> "Reached maxTotalTokens (${g.maxTotalTokens})"
                g.maxTotalCostUsd != null && state.totalCostUsd >= g.maxTotalCostUsd -> "Reached maxTotalCostUsd (${g.maxTotalCostUsd})"
                g.maxWallClockMs != null && activeElapsedMs >= g.maxWallClockMs ->
                    "Reached maxWallClockMs (${g.maxWallClockMs}ms)"
                else -> null
            }
        }
        if (reason != null) {
            emitEvent(LoopEvent.Warning(runId, trackId, reason, now))
            stop(reason)
            return false
        }
        return true
    }

    private suspend fun evaluateStopCondition(
        cond: StopCondition,
        trackId: String,
        effectiveCwd: String,
    ): Boolean = when (cond) {
        is StopCondition.Never -> false
        is StopCondition.VerdictEquals -> {
            val out = lookupOutcome(cond.fromStepId, trackId)
            out != null && out.verdict.equals(cond.verdict, ignoreCase = true) && out.verifierPassed != false
        }
        is StopCondition.VerdictIn -> {
            val out = lookupOutcome(cond.fromStepId, trackId)
            out != null && cond.verdicts.any { it.equals(out.verdict, ignoreCase = true) } && out.verifierPassed != false
        }
        is StopCondition.BlackboardEquals -> stateLock.withLock {
            state.blackboard[cond.key]?.value == cond.expected
        }
        is StopCondition.CommandExitZero -> {
            val res = try {
                host.processExecutor.executeWithSpill(cond.command, effectiveCwd, timeoutMs = cond.timeoutMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            res != null && !res.timedOut && !res.cancelled && res.exitCode == 0
        }
        is StopCondition.AllOf -> cond.conditions.isNotEmpty() && cond.conditions.all { evaluateStopCondition(it, trackId, effectiveCwd) }
        is StopCondition.AnyOf -> cond.conditions.any { evaluateStopCondition(it, trackId, effectiveCwd) }
        is StopCondition.Not -> !evaluateStopCondition(cond.condition, trackId, effectiveCwd)
    }

    private fun evaluateBranchSelector(selector: BranchSelector, trackId: String): String = stateLock.withLock {
        when (selector) {
            is BranchSelector.LastVerdict -> state.lookupOutcome(selector.stepId, trackId)?.verdict.orEmpty()
            is BranchSelector.BlackboardKey -> state.blackboard[selector.key]?.value.orEmpty()
            is BranchSelector.LastVerifierPassed -> (state.lookupOutcome(selector.stepId, trackId)?.verifierPassed == true).toString()
        }
    }

    private fun lookupOutcome(stepId: String?, trackId: String): StepOutcome? = stateLock.withLock {
        state.lookupOutcome(stepId, trackId)
    }

    private fun computeBackoffMs(guardrails: LoopGuardrails, attempt: Int): Long {
        val base = guardrails.errorBackoffBaseMs.coerceAtLeast(100L)
        val cap = guardrails.errorBackoffMaxMs.coerceAtLeast(base)
        var ms = base
        val doublings = (attempt - 1).coerceIn(0, 60)
        repeat(doublings) {
            ms = if (ms >= cap / 2L) cap else ms * 2L
        }
        return ms
    }

    private fun ensureTrackSnapshot(trackId: String, label: String, cwd: String?, branch: String?) {
        stateLock.withLock {
            val existing = state.trackSnapshots[trackId]
            if (existing == null) {
                state.trackSnapshots[trackId] = TrackSnapshot(
                    trackId = trackId,
                    label = label,
                    status = TrackRunStatus.IDLE,
                    effectiveCwd = cwd,
                    worktreeBranch = branch,
                )
            } else {
                state.trackSnapshots[trackId] = existing.copy(
                    label = if (existing.label == trackId && label.isNotBlank()) label else existing.label,
                    effectiveCwd = existing.effectiveCwd ?: cwd,
                    worktreeBranch = existing.worktreeBranch ?: branch,
                )
            }
        }
    }

    private fun updateTrackStepStart(
        trackId: String,
        roleId: String,
        stepId: String,
        nodePath: String,
        iteration: Int,
        effectiveCwd: String,
        branch: String?,
    ) {
        stateLock.withLock {
            val prev = state.trackSnapshots[trackId] ?: TrackSnapshot(trackId, trackId)
            state.trackSnapshots[trackId] = prev.copy(
                status = TrackRunStatus.RUNNING,
                activeRoleId = roleId,
                activeStepId = stepId,
                activeNodePath = nodePath,
                iteration = iteration,
                effectiveCwd = effectiveCwd,
                worktreeBranch = branch,
                statusMessage = null,
            )
        }
        refreshSnapshot()
    }

    private fun updateTrackStatus(trackId: String, status: TrackRunStatus, message: String?) {
        val changed = stateLock.withLock {
            val prev = state.trackSnapshots[trackId]
            if (prev != null && prev.status == status && prev.statusMessage == message) {
                false
            } else {
                val base = prev ?: TrackSnapshot(trackId, trackId)
                state.trackSnapshots[trackId] = base.copy(status = status, statusMessage = message)
                true
            }
        }
        if (!changed) return
        emitEvent(LoopEvent.TrackStatusChanged(runId, trackId, status, message, currentTimeMillis()))
        refreshSnapshot()
    }

    private suspend fun recordStatusChange(status: LoopRunStatus, reason: String?) {
        val (entry, _) = commitEntry { seq, ts -> LoopLedgerEntry.RunStatusChanged(seq, ts, status, reason) }
        emitEvent(LoopEvent.RunStatusChanged(runId, status, reason, entry.timestampMs))
        refreshSnapshot(status, reason)
    }

    private suspend fun saveCurrentCheckpoint(force: Boolean = false) {
        if (!force) {
            val steps = stateLock.withLock { state.totalSteps }
            if (!store.isCheckpointDue(steps)) return
        }
        runCatching {
            // Snapshot reduced state and ledger byte offset under ledgerCommitMutex so concurrent
            // track commits can never stamp a newer ledgerByteOffset onto a stale reduced snapshot.
            ledgerCommitMutex.withLock {
                val offset = store.currentTrackedLedgerBytes()
                val reduced = stateLock.withLock {
                    state.toReducedState(ledgerByteOffset = offset.coerceAtLeast(0L))
                }
                store.saveCheckpointIfDue(
                    state = reduced,
                    planId = plan.id,
                    planName = plan.name,
                    force = force,
                    preserveStateOffset = offset >= 0L,
                )
            }
        }
    }

    private fun refreshSnapshot(statusOverride: LoopRunStatus? = null, reasonOverride: String? = null) {
        val snap = stateLock.withLock {
            val current = _snapshot.value
            LoopRunSnapshot(
                runId = runId,
                planId = plan.id,
                planName = plan.name,
                goal = plan.goal,
                status = statusOverride ?: current.status,
                statusReason = reasonOverride ?: current.statusReason,
                startedAtMs = state.startedAtMs,
                updatedAtMs = currentTimeMillis(),
                totalSteps = state.totalSteps,
                totalTokens = state.totalTokens,
                totalCostUsd = state.totalCostUsd,
                tracks = state.trackSnapshots.toMap(),
                blackboard = state.blackboard.toMap(),
                mailboxDepths = state.mailQueues.mapValues { it.value.size },
                recentSteps = state.recentSteps.toList(),
            )
        }
        _snapshot.value = snap
    }

    private fun emitEvent(event: LoopEvent) {
        eventHub.publishLifecycle(event)
        if (_events.subscriptionCount.value > 0) {
            _events.tryEmit(event)
        }
    }

    private fun emitSessionEvent(event: LoopEvent.StepSessionEvent) {
        if (eventHub.hasSessionSubscribers || eventHub.wantsStartupBuffer()) {
            eventHub.publishSessionEvent(event)
        }
        if (_events.subscriptionCount.value > 0) {
            _events.tryEmit(event)
        }
    }

    private class LoopEventHub {
        private class SequencedEvent(val seq: Long, val event: LoopEvent)

        private class Subscriber(val wantsSessionEvents: Boolean) {
            val lifecycleQueue = ArrayDeque<SequencedEvent>()
            val sessionQueue = ArrayDeque<SequencedEvent>()
            var nextSeq: Long = 0L
            val signal = Channel<Unit>(Channel.CONFLATED)
        }

        private val lock = createPikLock()
        private val subscribers = LinkedHashSet<Subscriber>()
        private val recentLifecycle = ArrayDeque<LoopEvent>()
        private val startupSessionReplay = ArrayDeque<LoopEvent.StepSessionEvent>()
        private var everHadSessionSubscriber: Boolean = false
        private var closed: Boolean = false

        @Volatile
        var hasSessionSubscribers: Boolean = false
            private set

        @Volatile
        private var everHadSessionSubscriberFlag: Boolean = false

        fun wantsStartupBuffer(): Boolean = !everHadSessionSubscriberFlag

        private var sessionSubCount: Int = 0

        fun publishLifecycle(event: LoopEvent) {
            lock.withLock {
                if (closed) return@withLock
                recentLifecycle.addLast(event)
                while (recentLifecycle.size > MAX_REPLAY_LIFECYCLE) recentLifecycle.removeFirst()
                for (sub in subscribers) {
                    if (sub.lifecycleQueue.size >= MAX_BUFFERED_LIFECYCLE_EVENTS) {
                        // Preserve RunStarted (index 0) and drop oldest non-terminal intermediate event
                        if (sub.lifecycleQueue.size > 1) {
                            sub.lifecycleQueue.removeAt(1)
                        }
                    }
                    sub.lifecycleQueue.addLast(SequencedEvent(sub.nextSeq++, event))
                    sub.signal.trySend(Unit)
                }
            }
        }

        fun publishSessionEvent(event: LoopEvent.StepSessionEvent) {
            lock.withLock {
                if (closed) return@withLock
                if (sessionSubCount == 0) {
                    if (!everHadSessionSubscriber) {
                        if (startupSessionReplay.size >= MAX_STARTUP_SESSION_REPLAY) {
                            startupSessionReplay.removeFirst()
                        }
                        startupSessionReplay.addLast(event)
                    }
                    return@withLock
                }
                for (sub in subscribers) {
                    if (!sub.wantsSessionEvents) continue
                    // Strict O(1) ring-buffer drop-oldest without scanning or shifting lifecycle events
                    if (sub.sessionQueue.size >= MAX_BUFFERED_SESSION_EVENTS) {
                        sub.sessionQueue.removeFirst()
                    }
                    sub.sessionQueue.addLast(SequencedEvent(sub.nextSeq++, event))
                    sub.signal.trySend(Unit)
                }
            }
        }

        fun close() {
            lock.withLock {
                if (closed) return@withLock
                closed = true
                for (sub in subscribers) {
                    sub.signal.close()
                }
            }
        }

        private fun drainMergedLocked(sub: Subscriber): ArrayList<LoopEvent>? {
            val total = sub.lifecycleQueue.size + sub.sessionQueue.size
            if (total == 0) return null
            val drained = ArrayList<LoopEvent>(total)
            while (sub.lifecycleQueue.isNotEmpty() || sub.sessionQueue.isNotEmpty()) {
                val lFirst = sub.lifecycleQueue.firstOrNull()
                val sFirst = sub.sessionQueue.firstOrNull()
                val next = when {
                    lFirst == null -> sub.sessionQueue.removeFirst().event
                    sFirst == null -> sub.lifecycleQueue.removeFirst().event
                    lFirst.seq <= sFirst.seq -> sub.lifecycleQueue.removeFirst().event
                    else -> sub.sessionQueue.removeFirst().event
                }
                drained += next
            }
            return drained
        }

        fun asFlow(replayLifecycle: Boolean, includeSessionEvents: Boolean): Flow<LoopEvent> = flow {
            val sub = Subscriber(wantsSessionEvents = includeSessionEvents)
            lock.withLock {
                if (replayLifecycle) {
                    for (ev in recentLifecycle) {
                        sub.lifecycleQueue.addLast(SequencedEvent(sub.nextSeq++, ev))
                    }
                }
                if (includeSessionEvents && !everHadSessionSubscriber && startupSessionReplay.isNotEmpty()) {
                    // Insert startup session events BEFORE terminal RunCompleted so lifecycle ordering stays valid.
                    val terminal = if (sub.lifecycleQueue.lastOrNull()?.event is LoopEvent.RunCompleted) {
                        sub.lifecycleQueue.removeLast()
                    } else {
                        null
                    }
                    for (ev in startupSessionReplay) {
                        sub.sessionQueue.addLast(SequencedEvent(sub.nextSeq++, ev))
                    }
                    if (terminal != null) {
                        sub.lifecycleQueue.addLast(SequencedEvent(sub.nextSeq++, terminal.event))
                    }
                    startupSessionReplay.clear()
                }
                if (includeSessionEvents) {
                    everHadSessionSubscriber = true
                    everHadSessionSubscriberFlag = true
                }
                if (!closed) {
                    subscribers.add(sub)
                    if (includeSessionEvents) {
                        sessionSubCount++
                        hasSessionSubscribers = true
                    }
                } else {
                    sub.signal.close()
                }
            }
            try {
                while (true) {
                    val batch = lock.withLock { drainMergedLocked(sub) }
                    if (batch != null) {
                        for (ev in batch) emit(ev)
                        continue
                    }
                    val done = lock.withLock { closed && sub.lifecycleQueue.isEmpty() && sub.sessionQueue.isEmpty() }
                    if (done) break
                    val sig = sub.signal.receiveCatching()
                    if (sig.isClosed) {
                        val tail = lock.withLock { drainMergedLocked(sub) }
                        if (tail != null) {
                            for (ev in tail) emit(ev)
                        }
                        break
                    }
                }
            } finally {
                lock.withLock {
                    if (subscribers.remove(sub) && sub.wantsSessionEvents) {
                        sessionSubCount = (sessionSubCount - 1).coerceAtLeast(0)
                        hasSessionSubscribers = sessionSubCount > 0
                    }
                }
                sub.signal.close()
            }
        }

        companion object {
            private const val MAX_REPLAY_LIFECYCLE = 64
            private const val MAX_BUFFERED_SESSION_EVENTS = 512
            private const val MAX_BUFFERED_LIFECYCLE_EVENTS = 8_192
            private const val MAX_STARTUP_SESSION_REPLAY = 64
        }
    }

    public companion object {
        /**
         * Validates [plan] and starts a new loop run asynchronously on [scope].
         */
        public fun start(
            host: LoopRuntimeHost,
            plan: LoopPlan,
            options: LoopStartOptions = LoopStartOptions(),
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ): LoopRunHandle {
            val validation = LoopPlanValidator.validate(
                plan = plan,
                baseCwd = host.baseCwd,
                projectTrusted = host.projectTrusted,
                fromProjectConfig = options.fromProjectConfig,
                fs = host.fs,
            )
            if (!validation.isValid) {
                val summary = validation.errors.joinToString("; ") { "[${it.code}] ${it.path}: ${it.message}" }
                throw IllegalArgumentException("LoopPlan validation failed: $summary")
            }
            val store = LoopLedgerStore.forRun(
                runId = options.runId,
                cwd = host.baseCwd,
                fs = host.fs,
                agentDir = host.agentDir,
                sessionDir = host.sessionDir,
                loopsRootDir = options.loopsRootDir,
            )
            val orch = LoopOrchestrator(
                host = host,
                plan = plan,
                runId = options.runId,
                store = store,
                initialReduced = null,
                startPaused = options.startPaused,
                trackUiContextFactory = options.trackUiContextFactory,
                parentScope = scope,
                fromProjectConfig = options.fromProjectConfig,
                debugSessionParamsOverride = options.debugSessionParamsOverride,
            )
            return orch.launch()
        }

        /**
         * Resumes an existing persisted loop run idempotently from its `plan.json` + `ledger.jsonl`.
         */
        public suspend fun resume(
            host: LoopRuntimeHost,
            runId: String,
            loopsRootDir: String? = null,
            startPaused: Boolean = false,
            trackUiContextFactory: ((trackId: String, roleId: String) -> ExtensionUiContext)? = null,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            debugSessionParamsOverride: Boolean? = null,
        ): LoopRunHandle {
            val store = LoopLedgerStore.forRun(
                runId = runId,
                cwd = host.baseCwd,
                fs = host.fs,
                agentDir = host.agentDir,
                sessionDir = host.sessionDir,
                loopsRootDir = loopsRootDir,
            )
            val envelope = store.loadPlanEnvelope()
                ?: throw IllegalArgumentException("Loop run '$runId' not found at ${store.planFilePath}")
            val expectedHash = LoopLedgerStore.computePlanHash(envelope.plan)
            check(expectedHash == envelope.planHash) {
                "Persisted plan hash mismatch for run '$runId'"
            }
            val effectiveFromProjectConfig = envelope.fromProjectConfig ||
                LoopPlanLoader.isProjectPlanPath(envelope.plan.sourcePath, host.baseCwd, host.agentDir, host.fs)
            if (effectiveFromProjectConfig && !host.projectTrusted) {
                throw LoopSecurityException(
                    "Refusing to resume project loop run '$runId' from untrusted workspace '${host.baseCwd}'. " +
                        "Trust this project first or pass --trust-project.",
                )
            }
            val validation = LoopPlanValidator.validate(
                plan = envelope.plan,
                baseCwd = host.baseCwd,
                projectTrusted = host.projectTrusted,
                fromProjectConfig = effectiveFromProjectConfig,
                fs = host.fs,
            )
            if (!validation.isValid) {
                val summary = validation.errors.joinToString("; ") { "[${it.code}] ${it.path}: ${it.message}" }
                throw IllegalArgumentException("LoopPlan validation failed on resume: $summary")
            }
            store.compactCorruptLines()
            val reduced = store.replayState(envelope.plan.initialBlackboard)
            val orch = LoopOrchestrator(
                host = host,
                plan = envelope.plan,
                runId = runId,
                store = store,
                initialReduced = reduced,
                startPaused = startPaused,
                trackUiContextFactory = trackUiContextFactory,
                parentScope = scope,
                fromProjectConfig = effectiveFromProjectConfig,
                debugSessionParamsOverride = debugSessionParamsOverride,
            )
            return orch.launch()
        }
    }
}
