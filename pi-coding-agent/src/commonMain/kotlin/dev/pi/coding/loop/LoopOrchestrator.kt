package dev.pi.coding.loop

import dev.pi.agent.asAssistantOrNull
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.uuidv7
import dev.pi.coding.extensions.ExtensionUiContext
import dev.pi.coding.runtime.AgentSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.math.min

public data class LoopStartOptions(
    val runId: String = "loop-${uuidv7().take(12)}",
    val loopsRootDir: String? = null,
    val fromProjectConfig: Boolean = false,
    val startPaused: Boolean = false,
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
) {
    private val stateLock: PiLock = createPiLock()
    private val controlMutex = Mutex()
    private val mailboxSignal = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val controlSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val _events = MutableSharedFlow<LoopEvent>(replay = 0, extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _snapshot = MutableStateFlow(
        LoopRunSnapshot(
            runId = runId,
            planId = plan.id,
            planName = plan.name,
            goal = plan.goal,
            status = LoopRunStatus.PENDING,
        ),
    )

    private val ledgerEntries = mutableListOf<LoopLedgerEntry>()
    private val activeSessionsByTrack = LinkedHashMap<String, AgentSession>()
    private val trackSnapshots = LinkedHashMap<String, TrackSnapshot>()
    private val trackProgressHistory = LinkedHashMap<String, Pair<String, Int>>() // trackId -> (lastFp, streak)
    private val trackConsecutiveFailures = LinkedHashMap<String, Int>()
    private val pendingSingleStepGrants = LinkedHashMap<String, Int>() // trackId or "*" -> permits
    private var globalSingleStepPermits: Int = 0

    // Live mutable mirrors kept strictly in sync with committed ledger entries under stateLock
    private val completedNodePaths = LinkedHashSet<String>()
    private val previouslyInFlightNodePaths = LinkedHashSet<String>()
    private val lastSessionByTrack = LinkedHashMap<String, String>()
    private val lastOutcomeByStepId = LinkedHashMap<String, StepOutcome>()
    private val lastHandoffByTrack = LinkedHashMap<String, HandoffPacket>()
    private val blackboard = LinkedHashMap<String, BlackboardEntry>()
    private val mailQueues = LinkedHashMap<String, MutableList<MailboxMessage>>()
    private val closedMailboxes = LinkedHashSet<String>()
    private val pendingDirectives = LinkedHashMap<String, LoopDirective>()
    private val recentSteps = ArrayDeque<StepExecutionRecord>()

    private var runStartedAtMs: Long = 0L
    private var totalSteps: Int = 0
    private var totalTokens: Long = 0L
    private var totalCostUsd: Double = 0.0
    private var mailSeqCounter: Long = 0L

    @Volatile
    private var paused: Boolean = startPaused

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var stopReason: String? = null

    @Volatile
    private var conflictDetected: Boolean = false

    private val workspaceManager = LoopWorkspaceManager(
        runId = runId,
        baseCwd = host.baseCwd,
        runDir = store.runDir,
        fs = host.fs,
        processExecutor = host.processExecutor,
    )

    public fun activeSessionForTrack(trackId: String): AgentSession? = stateLock.withLock {
        activeSessionsByTrack[trackId]
    }

    public suspend fun pause(reason: String = "Paused by user") {
        controlMutex.withLock {
            if (!paused && !stopRequested) {
                paused = true
                recordStatusChange(LoopRunStatus.PAUSED, reason)
            }
        }
    }

    public suspend fun resume() {
        controlMutex.withLock {
            if (paused && !stopRequested) {
                paused = false
                recordStatusChange(LoopRunStatus.RUNNING, "Resumed")
                controlSignal.tryEmit(Unit)
            }
        }
    }

    public suspend fun stepOnce(trackId: String? = null) {
        controlMutex.withLock {
            paused = true
            if (trackId == null) {
                globalSingleStepPermits++
            } else {
                pendingSingleStepGrants[trackId] = (pendingSingleStepGrants[trackId] ?: 0) + 1
            }
            controlSignal.tryEmit(Unit)
        }
    }

    public suspend fun injectDirective(
        text: String,
        trackId: String? = null,
        mode: DirectiveMode = DirectiveMode.NEXT_STEP_NOTE,
    ): LoopDirective {
        val directive = LoopDirective(
            id = "dir-${uuidv7().take(12)}",
            trackId = trackId,
            text = text,
            mode = mode,
            timestampMs = currentTimeMillis(),
        )
        if (mode == DirectiveMode.STEER_NOW) {
            val active = stateLock.withLock {
                if (trackId != null) activeSessionsByTrack[trackId] else activeSessionsByTrack.values.firstOrNull()
            }
            if (active != null && active.isBusy) {
                active.steer(text)
                emitEvent(LoopEvent.DirectiveInjected(runId, directive, directive.timestampMs))
                return directive
            }
        }
        val entry = store.append { seq, now ->
            LoopLedgerEntry.DirectiveEnqueued(seq, now, directive)
        }
        stateLock.withLock {
            ledgerEntries += entry
            pendingDirectives[directive.id] = directive
        }
        emitEvent(LoopEvent.DirectiveInjected(runId, directive, entry.timestampMs))
        refreshSnapshot()
        return directive
    }

    public suspend fun stop(reason: String = "Stopped by user") {
        controlMutex.withLock {
            stopRequested = true
            stopReason = reason
            paused = false
            controlSignal.tryEmit(Unit)
            mailboxSignal.tryEmit("*")
        }
        val activeSessions = stateLock.withLock { activeSessionsByTrack.values.toList() }
        for (s in activeSessions) {
            runCatching { s.abort() }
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
        try {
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
            )

            val finalStatus = when {
                conflictDetected -> LoopRunStatus.PAUSED_CONFLICT
                stopRequested -> LoopRunStatus.STOPPED
                else -> LoopRunStatus.COMPLETED
            }
            val finalReason = stopReason ?: if (conflictDetected) "Worktree merge conflict requires manual resolution" else "Completed"
            recordStatusChange(finalStatus, finalReason)
            emitEvent(
                LoopEvent.RunCompleted(
                    runId = runId,
                    status = finalStatus,
                    reason = finalReason,
                    totalSteps = totalSteps,
                    totalTokens = totalTokens,
                    totalCostUsd = totalCostUsd,
                    timestampMs = currentTimeMillis(),
                ),
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val reason = stopReason ?: "Cancelled"
                recordStatusChange(LoopRunStatus.STOPPED, reason)
                emitEvent(
                    LoopEvent.RunCompleted(
                        runId = runId,
                        status = LoopRunStatus.STOPPED,
                        reason = reason,
                        totalSteps = totalSteps,
                        totalTokens = totalTokens,
                        totalCostUsd = totalCostUsd,
                        timestampMs = currentTimeMillis(),
                    ),
                )
            }
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                val msg = t.message ?: t.toString()
                recordStatusChange(LoopRunStatus.FAILED, msg)
                emitEvent(
                    LoopEvent.RunCompleted(
                        runId = runId,
                        status = LoopRunStatus.FAILED,
                        reason = msg,
                        totalSteps = totalSteps,
                        totalTokens = totalTokens,
                        totalCostUsd = totalCostUsd,
                        timestampMs = currentTimeMillis(),
                    ),
                )
            }
        } finally {
            withContext(NonCancellable) {
                rootSessionManager?.closeAll()
                saveCurrentCheckpoint()
            }
        }
    }

    private suspend fun initializeFromPlanOrResume() {
        val now = currentTimeMillis()
        if (initialReduced != null && initialReduced.runId.isNotEmpty()) {
            // Hydrate live mirrors from reduced ledger state
            stateLock.withLock {
                runStartedAtMs = initialReduced.startedAtMs.takeIf { it > 0L } ?: now
                totalSteps = initialReduced.totalSteps
                totalTokens = initialReduced.totalTokens
                totalCostUsd = initialReduced.totalCostUsd
                mailSeqCounter = initialReduced.lastMailSeq
                completedNodePaths.addAll(initialReduced.completedNodePaths)
                previouslyInFlightNodePaths.addAll(initialReduced.inFlightSteps.values.map { it.nodePath })
                lastSessionByTrack.putAll(initialReduced.lastSessionFileByTrack)
                lastOutcomeByStepId.putAll(initialReduced.lastOutcomeByStepId)
                lastHandoffByTrack.putAll(initialReduced.lastHandoffByTrack)
                blackboard.putAll(initialReduced.blackboard)
                for ((ch, msgs) in initialReduced.unackedMailByChannel) {
                    mailQueues[ch] = msgs.toMutableList()
                }
                closedMailboxes.addAll(initialReduced.closedMailboxes)
                for (d in initialReduced.pendingDirectives) {
                    pendingDirectives[d.id] = d
                }
                recentSteps.addAll(initialReduced.recentSteps)
            }
            val nextStatus = if (paused) LoopRunStatus.PAUSED else LoopRunStatus.RUNNING
            recordStatusChange(nextStatus, if (paused) "Resumed paused" else "Resumed")
        } else {
            val baseSha = workspaceManager.detectHeadCommit(host.baseCwd)
            val planHash = LoopLedgerStore.computePlanHash(plan)
            store.savePlanEnvelope(
                PersistedPlanEnvelope(
                    runId = runId,
                    planHash = planHash,
                    baseCwd = host.baseCwd,
                    baseCommitSha = baseSha,
                    createdAtMs = now,
                    plan = plan,
                ),
            )
            stateLock.withLock {
                runStartedAtMs = now
                for ((k, v) in plan.initialBlackboard) {
                    blackboard[k] = BlackboardEntry(
                        key = k,
                        value = v,
                        version = 1L,
                        updatedByTrack = "init",
                        updatedByRole = "init",
                        updatedAtMs = now,
                    )
                }
            }
            val entry = store.append { seq, ts ->
                LoopLedgerEntry.RunStarted(seq, ts, runId, planHash, plan.goal, host.baseCwd, baseSha)
            }
            stateLock.withLock { ledgerEntries += entry }
            emitEvent(LoopEvent.RunStarted(runId, plan.id, plan.name, plan.goal, entry.timestampMs))
            if (paused) {
                recordStatusChange(LoopRunStatus.PAUSED, "Started paused")
            } else {
                refreshSnapshot(LoopRunStatus.RUNNING, null)
            }
        }
    }

    private suspend fun executeNode(
        node: LoopNode,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        iteration: Int,
        localGuardrails: LoopGuardrails,
    ): StepOutcome? {
        if (stopRequested) return null
        return when (node) {
            is LoopNode.Step -> executeStep(
                step = node,
                nodePath = "$nodePath/${node.id}",
                trackId = trackId,
                workspace = workspace,
                serializedWorkspaceLock = serializedWorkspaceLock,
                trackSessions = trackSessions,
                iteration = iteration,
                localGuardrails = localGuardrails,
            )

            is LoopNode.Sequence -> {
                var last: StepOutcome? = null
                val stopSet = node.stopOnVerdicts.map { it.uppercase() }.toSet()
                for (child in node.steps) {
                    if (stopRequested) break
                    val outcome = executeNode(
                        node = child,
                        nodePath = "$nodePath/${node.id}",
                        trackId = trackId,
                        workspace = workspace,
                        serializedWorkspaceLock = serializedWorkspaceLock,
                        trackSessions = trackSessions,
                        iteration = iteration,
                        localGuardrails = localGuardrails,
                    )
                    if (outcome != null) {
                        last = outcome
                        if (stopSet.isNotEmpty() && outcome.verdict.uppercase() in stopSet && outcome.verifierPassed != false) {
                            break
                        }
                    }
                }
                last
            }

            is LoopNode.Branch -> {
                val selectedKey = evaluateBranchSelector(node.selector)
                val target = node.cases[selectedKey]
                    ?: node.cases.entries.firstOrNull { it.key.equals(selectedKey, ignoreCase = true) }?.value
                    ?: node.otherwise
                if (target != null) {
                    executeNode(
                        node = target,
                        nodePath = "$nodePath/${node.id}[$selectedKey]",
                        trackId = trackId,
                        workspace = workspace,
                        serializedWorkspaceLock = serializedWorkspaceLock,
                        trackSessions = trackSessions,
                        iteration = iteration,
                        localGuardrails = localGuardrails,
                    )
                } else {
                    null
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
            )

            is LoopNode.Parallel -> executeParallel(
                parallel = node,
                nodePath = "$nodePath/${node.id}",
                localGuardrails = localGuardrails,
            )
        }
    }

    private suspend fun executeRepeat(
        repeat: LoopNode.Repeat,
        nodePath: String,
        trackId: String,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        trackSessions: TrackSessionManager,
        parentGuardrails: LoopGuardrails,
    ): StepOutcome? {
        val guardrails = repeat.guardrails ?: parentGuardrails
        var lastOutcome: StepOutcome? = null
        var iter = 0
        try {
            while (!stopRequested && iter < guardrails.maxIterations) {
                iter++
                if (!checkGlobalBudget(trackId)) break

                // Trigger wait before iteration
                val shouldContinue = awaitTrigger(repeat.trigger, trackId, iter)
                if (!shouldContinue || stopRequested) break

                val bodyOutcome = executeNode(
                    node = repeat.body,
                    nodePath = "$nodePath#$iter",
                    trackId = trackId,
                    workspace = workspace,
                    serializedWorkspaceLock = serializedWorkspaceLock,
                    trackSessions = trackSessions,
                    iteration = iter,
                    localGuardrails = guardrails,
                )
                if (bodyOutcome != null) lastOutcome = bodyOutcome

                if (stopRequested) break
                if (evaluateStopCondition(repeat.stopWhen, workspace.effectiveCwd)) {
                    break
                }
                if (!checkGlobalBudget(trackId)) break
            }
        } finally {
            withContext(NonCancellable) {
                if (!repeat.emitOnExitSlot.isNullOrBlank()) {
                    val slotKey = repeat.emitOnExitSlot
                    val slotVal = repeat.emitOnExitValue ?: "true"
                    val now = currentTimeMillis()
                    val entry = stateLock.withLock {
                        val ver = (blackboard[slotKey]?.version ?: 0L) + 1L
                        BlackboardEntry(slotKey, slotVal, ver, trackId, "repeat:${repeat.id}", now).also {
                            blackboard[slotKey] = it
                        }
                    }
                    emitEvent(LoopEvent.BlackboardUpdated(runId, entry, now))
                }
                for (ch in repeat.closeMailboxesOnExit) {
                    closeMailboxChannel(ch)
                }
            }
        }
        return lastOutcome
    }

    private suspend fun executeParallel(
        parallel: LoopNode.Parallel,
        nodePath: String,
        localGuardrails: LoopGuardrails,
    ): StepOutcome? {
        val existingWorkspaces = initialReduced?.trackWorkspaces ?: emptyMap()
        val allocated = workspaceManager.allocateParallelWorkspaces(
            branches = parallel.branches,
            policy = parallel.workspacePolicy,
            existingBindings = existingWorkspaces,
        )
        val useSerializedLock = parallel.workspacePolicy == ParallelWorkspacePolicy.SERIALIZE_WORKSPACE_LOCK

        for ((tid, ws) in allocated) {
            val label = parallel.branches.firstOrNull { it.trackId == tid }?.label ?: tid
            ensureTrackSnapshot(tid, label, ws.effectiveCwd, ws.branchName)
            val entry = store.append { seq, ts ->
                LoopLedgerEntry.TrackWorkspaceBound(seq, ts, tid, ws.effectiveCwd, ws.branchName, ws.isWorktree)
            }
            stateLock.withLock { ledgerEntries += entry }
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
        var lastOutcome: StepOutcome? = null

        try {
            coroutineScope {
                val deferreds = parallel.branches.map { branch ->
                    val ws = allocated.getValue(branch.trackId)
                    val mgr = trackManagers.getValue(branch.trackId)
                    branch.trackId to async {
                        updateTrackStatus(branch.trackId, TrackRunStatus.RUNNING, null)
                        try {
                            val out = executeNode(
                                node = branch.node,
                                nodePath = "$nodePath/${branch.trackId}",
                                trackId = branch.trackId,
                                workspace = ws,
                                serializedWorkspaceLock = useSerializedLock,
                                trackSessions = mgr,
                                iteration = 1,
                                localGuardrails = localGuardrails,
                            )
                            branchSucceeded[branch.trackId] = true
                            updateTrackStatus(branch.trackId, TrackRunStatus.COMPLETED, out?.verdict)
                            out
                        } catch (ce: CancellationException) {
                            branchSucceeded[branch.trackId] = false
                            updateTrackStatus(branch.trackId, TrackRunStatus.STOPPED, "Cancelled")
                            throw ce
                        } catch (t: Throwable) {
                            branchSucceeded[branch.trackId] = false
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
                        val winnerOutcome = select<StepOutcome?> {
                            for ((_, d) in deferreds) {
                                d.onAwait { it }
                            }
                        }
                        lastOutcome = winnerOutcome
                        for ((_, d) in deferreds) {
                            if (d.isActive) d.cancel()
                        }
                        for ((_, d) in deferreds) {
                            runCatching { d.await() }
                        }
                    }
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
                        val fin = workspaceManager.finalizeWorktree(ws, succeeded = branchSucceeded[branch.trackId] == true)
                        if (fin.patchText != null) {
                            val now = currentTimeMillis()
                            val key = "worktree_patch_${branch.trackId}"
                            val bbEntry = stateLock.withLock {
                                val ver = (blackboard[key]?.version ?: 0L) + 1L
                                BlackboardEntry(key, fin.patchText, ver, branch.trackId, "worktree", now).also {
                                    blackboard[key] = it
                                }
                            }
                            emitEvent(LoopEvent.BlackboardUpdated(runId, bbEntry, now))
                        }
                        if (fin.conflict) {
                            conflictDetected = true
                            emitEvent(LoopEvent.Warning(runId, branch.trackId, fin.message, currentTimeMillis()))
                        }
                    }
                }
            }
        }
        return lastOutcome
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
    ): StepOutcome? {
        // Idempotent resume: skip steps already committed in ledger.jsonl
        val alreadyCompleted = stateLock.withLock { nodePath in completedNodePaths }
        if (alreadyCompleted) {
            return stateLock.withLock { lastOutcomeByStepId[step.id] }
        }

        awaitPauseOrSingleStep(trackId)
        if (stopRequested) return null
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

        while (attempt < maxAttempts && !stopRequested) {
            attempt++
            val stepRunId = "sr-${uuidv7().take(12)}"
            val wasInterrupted = stateLock.withLock { previouslyInFlightNodePaths.remove(nodePath) }
            val isReadOnly = role.readOnly || workspace.readOnly

            // Two-phase mailbox peek (messages are NOT acked until StepCompleted commits)
            val peekedMails = stateLock.withLock {
                if (!step.consumeMailbox.isNullOrBlank()) {
                    mailQueues[step.consumeMailbox]?.toList().orEmpty()
                } else {
                    emptyList()
                }
            }
            val directivesForStep = stateLock.withLock {
                pendingDirectives.values.filter { it.trackId == null || it.trackId == trackId }
            }
            val prevSessionFile = stateLock.withLock { lastSessionByTrack[trackId] }
            val prevHandoff = stateLock.withLock { lastHandoffByTrack[trackId] }
            val bbSnapshot = stateLock.withLock { blackboard.toMap() }
            val gitSummary = workspaceManager.gitShortSummary(workspace.effectiveCwd)

            val acquired = trackSessions.acquireForStep(
                runId = runId,
                stepRunId = stepRunId,
                step = step,
                role = role,
                effectiveCwd = workspace.effectiveCwd,
                forceReadOnly = workspace.readOnly,
                previousTrackSessionFile = prevSessionFile,
                blackboardReader = { stateLock.withLock { blackboard.toMap() } },
            )
            val session = acquired.session
            val sessionFile = session.sessionManager.getSessionFile()
            val executesExternal = session.agent.activeCapabilities.executesToolsExternally
            val handoffPath = if (executesExternal && !isReadOnly) store.handoffFilePath(stepRunId) else null

            val promptText = LoopPromptAssembler.buildStepPrompt(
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
            )

            stateLock.withLock { activeSessionsByTrack[trackId] = session }
            updateTrackStepStart(trackId, role.id, step.id, nodePath, iteration, workspace.effectiveCwd, workspace.branchName)

            val startedEntry = store.append { seq, ts ->
                LoopLedgerEntry.StepStarted(seq, ts, stepRunId, trackId, nodePath, step.id, role.id, iteration, sessionFile)
            }
            stateLock.withLock { ledgerEntries += startedEntry }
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

            val unsub = session.subscribe { sessEv ->
                _events.tryEmit(
                    LoopEvent.StepSessionEvent(
                        runId = runId,
                        trackId = trackId,
                        stepId = step.id,
                        roleId = role.id,
                        sessionEvent = sessEv,
                        timestampMs = currentTimeMillis(),
                    ),
                )
            }

            var rawOutcome: StepOutcome
            var usageDelta = SessionUsageSnapshot(0L, 0.0)
            var thrownError: Throwable? = null

            try {
                workspaceManager.withWriteLockIfNeeded(serializedWorkspaceLock && !isReadOnly) {
                    withTimeout(stepTimeoutMs) {
                        // Pull-based await: prompt() returns AFTER finally { promptRunning = false; activePrompts-- }
                        session.prompt(promptText)
                    }
                }
                val lastAssistant = session.messages.lastOrNull()?.asAssistantOrNull()
                rawOutcome = LoopOutcomeExtractor.extract(
                    step = step,
                    capturedToolSignal = acquired.extension.consumeCapturedSignal(),
                    lastAssistant = lastAssistant,
                    handoffFilePath = handoffPath,
                    fs = host.fs,
                )
                if (step.verifier != null && !rawOutcome.failed) {
                    rawOutcome = LoopOutcomeExtractor.runVerifier(
                        verifier = step.verifier,
                        effectiveCwd = workspace.effectiveCwd,
                        outcome = rawOutcome,
                        processExecutor = host.processExecutor,
                    )
                    emitEvent(
                        LoopEvent.VerifierFinished(
                            runId = runId,
                            trackId = trackId,
                            stepId = step.id,
                            command = step.verifier.command,
                            passed = rawOutcome.verifierPassed == true,
                            outputTail = rawOutcome.verifierOutput.orEmpty(),
                            timestampMs = currentTimeMillis(),
                        ),
                    )
                }
                if (!rawOutcome.failed && workspace.isWorktree && workspace.commitEachStep) {
                    workspaceManager.commitWorktreeStepIfDirty(workspace, step.id, iteration, rawOutcome.summary)
                }
            } catch (ce: CancellationException) {
                if (stopRequested) {
                    runCatching { session.abort() }
                    throw ce
                }
                // TimeoutCancellationException is a CancellationException subclass
                runCatching { session.abort() }
                thrownError = ce
                rawOutcome = StepOutcome(
                    verdict = "TIMED_OUT",
                    summary = "Step '${step.id}' timed out after ${stepTimeoutMs}ms",
                    failed = true,
                    errorMessage = ce.message ?: "Timed out after ${stepTimeoutMs}ms",
                    source = "timeout",
                )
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

            if (rawOutcome.failed && attempt < maxAttempts &&
                (step.onError == StepErrorPolicy.RETRY_THEN_PAUSE || step.onError == StepErrorPolicy.RETRY_THEN_ABORT)
            ) {
                val backoffMs = computeBackoffMs(localGuardrails, attempt)
                emitEvent(
                    LoopEvent.Warning(
                        runId = runId,
                        trackId = trackId,
                        message = "Step '${step.id}' attempt $attempt failed (${rawOutcome.errorMessage}); retrying in ${backoffMs}ms",
                        timestampMs = currentTimeMillis(),
                    ),
                )
                delay(backoffMs)
                continue
            }

            // Commit StepCompleted atomically (acknowledging peeked mails & publishing outgoing mails/blackboard)
            val now = currentTimeMillis()
            val ackedIds = if (!rawOutcome.failed) peekedMails.map { it.id } else emptyList()
            val latestAckedSeq = peekedMails.maxOfOrNull { it.seq } ?: 0L
            val outgoingMsgs = if (!rawOutcome.failed) {
                stateLock.withLock {
                    rawOutcome.outgoingMails.map { om ->
                        MailboxMessage(
                            id = "mail-${uuidv7().take(12)}",
                            seq = ++mailSeqCounter,
                            channel = om.channel,
                            fromTrackId = trackId,
                            fromRoleId = role.id,
                            fromStepId = step.id,
                            body = om.body,
                            timestampMs = now,
                        )
                    }
                }
            } else {
                emptyList()
            }
            val bbWrites = if (!rawOutcome.failed) rawOutcome.blackboardWrites else emptyMap()
            val bbVersionSum = stateLock.withLock { blackboard.values.sumOf { it.version } + bbWrites.size }
            val fingerprint = workspaceManager.computeProgressFingerprint(
                effectiveCwd = workspace.effectiveCwd,
                isReadOnly = isReadOnly,
                outcome = rawOutcome,
                latestAckedMailSeq = latestAckedSeq,
                blackboardVersionSum = bbVersionSum,
            )

            val completedEntry = store.append { seq, ts ->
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
                    blackboardWrites = bbWrites,
                    outgoingMails = outgoingMsgs,
                    progressFingerprint = fingerprint,
                )
            }

            for (d in directivesForStep) {
                val consumedEntry = store.append { seq, ts ->
                    LoopLedgerEntry.DirectiveConsumed(seq, ts, d.id, stepRunId)
                }
                stateLock.withLock {
                    ledgerEntries += consumedEntry
                    pendingDirectives.remove(d.id)
                }
            }

            val updatedBbEntries = mutableListOf<BlackboardEntry>()
            val (stagnationTriggered, consecutiveFailCount) = stateLock.withLock {
                ledgerEntries += completedEntry
                completedNodePaths += nodePath
                totalSteps++
                totalTokens += usageDelta.totalTokens
                totalCostUsd += usageDelta.totalCostUsd
                lastOutcomeByStepId[step.id] = rawOutcome
                if (!sessionFile.isNullOrBlank()) {
                    lastSessionByTrack[trackId] = sessionFile
                }
                lastHandoffByTrack[trackId] = HandoffPacket(
                    stepRunId = stepRunId,
                    trackId = trackId,
                    stepId = step.id,
                    roleId = role.id,
                    iteration = iteration,
                    verdict = rawOutcome.verdict,
                    summary = rawOutcome.summary,
                    nextFocus = rawOutcome.nextFocus,
                    verifierPassed = rawOutcome.verifierPassed,
                    verifierOutput = rawOutcome.verifierOutput,
                    sessionFile = sessionFile,
                    timestampMs = completedEntry.timestampMs,
                )
                if (ackedIds.isNotEmpty()) {
                    val ackSet = ackedIds.toHashSet()
                    for (q in mailQueues.values) q.removeAll { it.id in ackSet }
                }
                for ((k, v) in bbWrites) {
                    val ver = (blackboard[k]?.version ?: 0L) + 1L
                    val bbe = BlackboardEntry(k, v, ver, trackId, role.id, completedEntry.timestampMs)
                    blackboard[k] = bbe
                    updatedBbEntries += bbe
                }
                for (m in outgoingMsgs) {
                    mailQueues.getOrPut(m.channel) { mutableListOf() }.add(m)
                }
                recentSteps.addLast(
                    StepExecutionRecord(
                        stepRunId = stepRunId,
                        trackId = trackId,
                        nodePath = nodePath,
                        stepId = step.id,
                        roleId = role.id,
                        iteration = iteration,
                        verdict = rawOutcome.verdict,
                        summary = rawOutcome.summary,
                        failed = rawOutcome.failed,
                        verifierPassed = rawOutcome.verifierPassed,
                        sessionFile = sessionFile,
                        deltaTokens = usageDelta.totalTokens,
                        deltaCostUsd = usageDelta.totalCostUsd,
                        startedAtMs = startedEntry.timestampMs,
                        finishedAtMs = completedEntry.timestampMs,
                    ),
                )
                while (recentSteps.size > 50) recentSteps.removeFirst()

                val failCount = if (rawOutcome.failed) {
                    val next = (trackConsecutiveFailures[trackId] ?: 0) + 1
                    trackConsecutiveFailures[trackId] = next
                    next
                } else {
                    trackConsecutiveFailures[trackId] = 0
                    0
                }

                val prevFp = trackProgressHistory[trackId]
                val nextStreak = if (prevFp != null && prevFp.first == fingerprint) prevFp.second + 1 else 1
                trackProgressHistory[trackId] = fingerprint to nextStreak
                val stagnated = localGuardrails.noProgressLimit > 0 &&
                    nextStreak >= localGuardrails.noProgressLimit &&
                    !rawOutcome.done &&
                    !rawOutcome.verdict.equals("DONE", true) &&
                    !rawOutcome.verdict.equals("APPROVED", true)

                val prevSnap = trackSnapshots[trackId] ?: TrackSnapshot(trackId, trackId)
                trackSnapshots[trackId] = prevSnap.copy(
                    completedSteps = prevSnap.completedSteps + 1,
                    consecutiveFailures = failCount,
                    noProgressStreak = nextStreak,
                    lastVerdict = rawOutcome.verdict,
                    lastSummary = rawOutcome.summary.take(240),
                    totalTokens = prevSnap.totalTokens + usageDelta.totalTokens,
                    totalCostUsd = prevSnap.totalCostUsd + usageDelta.totalCostUsd,
                )
                stagnated to failCount
            }

            // Notify downstream event consumers and wake up OnMailbox listeners
            for (bbe in updatedBbEntries) {
                emitEvent(LoopEvent.BlackboardUpdated(runId, bbe, completedEntry.timestampMs))
            }
            for (m in outgoingMsgs) {
                emitEvent(LoopEvent.MailboxPosted(runId, m, completedEntry.timestampMs))
                mailboxSignal.tryEmit(m.channel)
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
            saveCurrentCheckpoint()
            refreshSnapshot()

            // Post-step failure / stagnation guardrails
            if (rawOutcome.failed) {
                val failMsg = rawOutcome.errorMessage ?: thrownError?.message ?: "Step '${step.id}' failed"
                if (consecutiveFailCount >= localGuardrails.maxConsecutiveFailures) {
                    stop("Track '$trackId' hit maxConsecutiveFailures ($consecutiveFailCount): $failMsg")
                } else {
                    when (step.onError) {
                        StepErrorPolicy.RETRY_THEN_ABORT -> stop("Step '${step.id}' failed: $failMsg")
                        StepErrorPolicy.RETRY_THEN_PAUSE, StepErrorPolicy.PAUSE_IMMEDIATELY -> {
                            if (host.uiContextProvider().hasUi) {
                                pause("Step '${step.id}' failed: $failMsg")
                            } else {
                                // Headless safety: never hang indefinitely in pause when no interactive UI is attached
                                stop("Step '${step.id}' failed in headless mode: $failMsg")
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
            StagnationAction.STOP_TRACK, StagnationAction.STOP_RUN -> stop(msg)
        }
    }

    private suspend fun awaitTrigger(trigger: TriggerPolicy, trackId: String, iteration: Int): Boolean = when (trigger) {
        is TriggerPolicy.Immediate -> true
        is TriggerPolicy.Cooldown -> {
            if (iteration > 1 && trigger.delayMs > 0L) delay(trigger.delayMs)
            !stopRequested
        }
        is TriggerPolicy.Interval -> {
            if (iteration > 1 && trigger.intervalMs > 0L) delay(trigger.intervalMs)
            !stopRequested
        }
        is TriggerPolicy.OnMailbox -> {
            if (iteration == 1 && trigger.runFirstImmediately) {
                true
            } else {
                waitForMailboxMessage(trigger.channel, trackId, trigger.idleTimeoutMs)
            }
        }
    }

    private suspend fun waitForMailboxMessage(channel: String, trackId: String, idleTimeoutMs: Long?): Boolean {
        val deadline = idleTimeoutMs?.let { currentTimeMillis() + it }
        while (!stopRequested) {
            val (hasMsg, isClosed) = stateLock.withLock {
                val q = mailQueues[channel]
                (!q.isNullOrEmpty()) to (channel in closedMailboxes)
            }
            if (hasMsg) return true
            if (isClosed) return false
            if (deadline != null && currentTimeMillis() >= deadline) return false

            updateTrackStatus(trackId, TrackRunStatus.WAITING, "Waiting on mailbox '$channel'")
            val waitMs = if (deadline != null) (deadline - currentTimeMillis()).coerceIn(1L, 500L) else 500L
            runCatching {
                withTimeout(waitMs) {
                    mailboxSignal.collect { ch ->
                        if (ch == channel || ch == "*") throw MailboxWakeupSignal()
                    }
                }
            }
        }
        return false
    }

    private class MailboxWakeupSignal : CancellationException("wakeup")

    private suspend fun closeMailboxChannel(channel: String) {
        val alreadyClosed = stateLock.withLock { !closedMailboxes.add(channel) }
        if (alreadyClosed) return
        val entry = store.append { seq, ts -> LoopLedgerEntry.MailboxClosed(seq, ts, channel) }
        stateLock.withLock { ledgerEntries += entry }
        emitEvent(LoopEvent.MailboxClosed(runId, channel, entry.timestampMs))
        mailboxSignal.tryEmit(channel)
    }

    private suspend fun awaitPauseOrSingleStep(trackId: String) {
        while (!stopRequested) {
            val canProceed = controlMutex.withLock {
                if (!paused) {
                    true
                } else if (globalSingleStepPermits > 0) {
                    globalSingleStepPermits--
                    true
                } else {
                    val trackPermits = pendingSingleStepGrants[trackId] ?: 0
                    if (trackPermits > 0) {
                        pendingSingleStepGrants[trackId] = trackPermits - 1
                        true
                    } else {
                        false
                    }
                }
            }
            if (canProceed) return
            updateTrackStatus(trackId, TrackRunStatus.PAUSED, "Paused")
            runCatching {
                withTimeout(250L) {
                    controlSignal.collect { throw MailboxWakeupSignal() }
                }
            }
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
                pause("Waiting for approval on step '${step.id}'")
                awaitPauseOrSingleStep(trackId)
                !stopRequested
            }
        }
    }

    private suspend fun checkGlobalBudget(trackId: String): Boolean {
        val g = plan.guardrails
        val now = currentTimeMillis()
        val reason: String? = stateLock.withLock {
            when {
                totalSteps >= g.maxTotalSteps -> "Reached maxTotalSteps (${g.maxTotalSteps})"
                g.maxTotalTokens != null && totalTokens >= g.maxTotalTokens -> "Reached maxTotalTokens (${g.maxTotalTokens})"
                g.maxTotalCostUsd != null && totalCostUsd >= g.maxTotalCostUsd -> "Reached maxTotalCostUsd (${g.maxTotalCostUsd})"
                g.maxWallClockMs != null && runStartedAtMs > 0L && (now - runStartedAtMs) >= g.maxWallClockMs ->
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

    private suspend fun evaluateStopCondition(cond: StopCondition, effectiveCwd: String): Boolean = when (cond) {
        is StopCondition.Never -> false
        is StopCondition.VerdictEquals -> {
            val out = lookupOutcome(cond.fromStepId)
            out != null && out.verdict.equals(cond.verdict, ignoreCase = true) && out.verifierPassed != false
        }
        is StopCondition.VerdictIn -> {
            val out = lookupOutcome(cond.fromStepId)
            out != null && cond.verdicts.any { it.equals(out.verdict, ignoreCase = true) } && out.verifierPassed != false
        }
        is StopCondition.BlackboardEquals -> stateLock.withLock {
            blackboard[cond.key]?.value == cond.expected
        }
        is StopCondition.CommandExitZero -> {
            val res = runCatching {
                host.processExecutor.executeWithSpill(cond.command, effectiveCwd, timeoutMs = cond.timeoutMs)
            }.getOrNull()
            res != null && !res.timedOut && !res.cancelled && res.exitCode == 0
        }
        is StopCondition.AllOf -> cond.conditions.isNotEmpty() && cond.conditions.all { evaluateStopCondition(it, effectiveCwd) }
        is StopCondition.AnyOf -> cond.conditions.any { evaluateStopCondition(it, effectiveCwd) }
        is StopCondition.Not -> !evaluateStopCondition(cond.condition, effectiveCwd)
    }

    private fun evaluateBranchSelector(selector: BranchSelector): String = stateLock.withLock {
        when (selector) {
            is BranchSelector.LastVerdict -> lookupOutcomeLocked(selector.stepId)?.verdict.orEmpty()
            is BranchSelector.BlackboardKey -> blackboard[selector.key]?.value.orEmpty()
            is BranchSelector.LastVerifierPassed -> (lookupOutcomeLocked(selector.stepId)?.verifierPassed == true).toString()
        }
    }

    private fun lookupOutcome(stepId: String?): StepOutcome? = stateLock.withLock {
        lookupOutcomeLocked(stepId)
    }

    private fun lookupOutcomeLocked(stepId: String?): StepOutcome? =
        if (!stepId.isNullOrBlank()) lastOutcomeByStepId[stepId]
        else lastOutcomeByStepId.values.lastOrNull()

    private fun computeBackoffMs(guardrails: LoopGuardrails, attempt: Int): Long {
        var ms = guardrails.errorBackoffBaseMs.coerceAtLeast(100L)
        repeat((attempt - 1).coerceAtLeast(0)) {
            ms = min(ms * 2L, guardrails.errorBackoffMaxMs.coerceAtLeast(ms))
        }
        return ms
    }

    private fun ensureTrackSnapshot(trackId: String, label: String, cwd: String?, branch: String?) {
        stateLock.withLock {
            if (trackId !in trackSnapshots) {
                trackSnapshots[trackId] = TrackSnapshot(
                    trackId = trackId,
                    label = label,
                    status = TrackRunStatus.IDLE,
                    effectiveCwd = cwd,
                    worktreeBranch = branch,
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
            val prev = trackSnapshots[trackId] ?: TrackSnapshot(trackId, trackId)
            trackSnapshots[trackId] = prev.copy(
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
        stateLock.withLock {
            val prev = trackSnapshots[trackId] ?: TrackSnapshot(trackId, trackId)
            trackSnapshots[trackId] = prev.copy(status = status, statusMessage = message)
        }
        emitEvent(LoopEvent.TrackStatusChanged(runId, trackId, status, message, currentTimeMillis()))
        refreshSnapshot()
    }

    private suspend fun recordStatusChange(status: LoopRunStatus, reason: String?) {
        val entry = store.append { seq, ts -> LoopLedgerEntry.RunStatusChanged(seq, ts, status, reason) }
        stateLock.withLock { ledgerEntries += entry }
        emitEvent(LoopEvent.RunStatusChanged(runId, status, reason, entry.timestampMs))
        refreshSnapshot(status, reason)
    }

    private suspend fun saveCurrentCheckpoint() {
        val snapshotEntries = stateLock.withLock { ledgerEntries.toList() }
        val reduced = LoopStateReducer.reduce(snapshotEntries, plan.initialBlackboard)
        runCatching { store.saveCheckpoint(reduced) }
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
                startedAtMs = runStartedAtMs,
                updatedAtMs = currentTimeMillis(),
                totalSteps = totalSteps,
                totalTokens = totalTokens,
                totalCostUsd = totalCostUsd,
                tracks = trackSnapshots.toMap(),
                blackboard = blackboard.toMap(),
                mailboxDepths = mailQueues.mapValues { it.value.size },
                recentSteps = recentSteps.toList(),
            )
        }
        _snapshot.value = snap
    }

    private fun emitEvent(event: LoopEvent) {
        _events.tryEmit(event)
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
            )
            return orch.launch()
        }
    }
}
