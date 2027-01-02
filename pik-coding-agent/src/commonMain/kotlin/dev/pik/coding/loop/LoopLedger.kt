package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.sha256PureKotlin
import dev.pik.coding.platform.AppendWriter
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.needsLineSeparator
import dev.pik.coding.platform.persistentAppendFiles
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Single append-only event-sourcing ledger entry stored in `<runDir>/ledger.jsonl`.
 * All state changes (step lifecycle, blackboard updates, two-phase mailbox ack/publish,
 * injected directives, and run status transitions) are derived strictly from this log.
 */
@Serializable
public sealed interface LoopLedgerEntry {
    public val seq: Long
    public val timestampMs: Long

    @Serializable
    @SerialName("run_started")
    public data class RunStarted(
        override val seq: Long,
        override val timestampMs: Long,
        val runId: String,
        val planHash: String,
        val goal: String,
        val baseCwd: String,
        val baseCommitSha: String? = null,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("track_workspace_bound")
    public data class TrackWorkspaceBound(
        override val seq: Long,
        override val timestampMs: Long,
        val trackId: String,
        val effectiveCwd: String,
        val worktreeBranch: String? = null,
        val isWorktree: Boolean = false,
        val baseCommitSha: String? = null,
        val nodePath: String? = null,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("step_started")
    public data class StepStarted(
        override val seq: Long,
        override val timestampMs: Long,
        val stepRunId: String,
        val trackId: String,
        val nodePath: String,
        val stepId: String,
        val roleId: String,
        val iteration: Int,
        val sessionFile: String? = null,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("step_attempt_failed")
    public data class StepAttemptFailed(
        override val seq: Long,
        override val timestampMs: Long,
        val stepRunId: String,
        val trackId: String,
        val nodePath: String,
        val stepId: String,
        val roleId: String,
        val iteration: Int,
        val attempt: Int,
        val errorMessage: String? = null,
        val sessionFile: String? = null,
        val deltaTokens: Long = 0L,
        val deltaCostUsd: Double = 0.0,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("step_completed")
    public data class StepCompleted(
        override val seq: Long,
        override val timestampMs: Long,
        val stepRunId: String,
        val trackId: String,
        val nodePath: String,
        val stepId: String,
        val roleId: String,
        val iteration: Int,
        val outcome: StepOutcome,
        val sessionFile: String? = null,
        val deltaTokens: Long = 0L,
        val deltaCostUsd: Double = 0.0,
        val ackedMailIds: List<String> = emptyList(),
        val consumedDirectiveIds: List<String> = emptyList(),
        val blackboardWrites: Map<String, String> = emptyMap(),
        val outgoingMails: List<MailboxMessage> = emptyList(),
        val progressFingerprint: String? = null,
        val countsAsCompleted: Boolean = !outcome.failed,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("blackboard_written")
    public data class BlackboardWritten(
        override val seq: Long,
        override val timestampMs: Long,
        val trackId: String,
        val roleId: String,
        val key: String,
        val value: String,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("branch_selected")
    public data class BranchSelected(
        override val seq: Long,
        override val timestampMs: Long,
        val trackId: String,
        val nodePath: String,
        val branchId: String,
        val selectedKey: String,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("directive_enqueued")
    public data class DirectiveEnqueued(
        override val seq: Long,
        override val timestampMs: Long,
        val directive: LoopDirective,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("directive_consumed")
    public data class DirectiveConsumed(
        override val seq: Long,
        override val timestampMs: Long,
        val directiveId: String,
        val stepRunId: String,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("mailbox_closed")
    public data class MailboxClosed(
        override val seq: Long,
        override val timestampMs: Long,
        val channel: String,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("parallel_completed")
    public data class ParallelCompleted(
        override val seq: Long,
        override val timestampMs: Long,
        val nodePath: String,
        val parallelId: String,
        val join: JoinPolicy,
        val winnerTrackId: String? = null,
        val joinedStepRunIds: List<String> = emptyList(),
        val lastOutcome: StepOutcome? = null,
    ) : LoopLedgerEntry

    @Serializable
    @SerialName("run_status_changed")
    public data class RunStatusChanged(
        override val seq: Long,
        override val timestampMs: Long,
        val status: LoopRunStatus,
        val reason: String? = null,
    ) : LoopLedgerEntry
}

@Serializable
public data class CompletedParallelRecord(
    val nodePath: String,
    val parallelId: String,
    val join: JoinPolicy,
    val winnerTrackId: String? = null,
    val joinedStepRunIds: List<String> = emptyList(),
    val joinedHandoffs: List<HandoffPacket> = emptyList(),
    val lastOutcome: StepOutcome? = null,
    val seq: Long = 0L,
)

@Serializable
public data class PersistedPlanEnvelope(
    val runId: String,
    val planHash: String,
    val baseCwd: String,
    val baseCommitSha: String? = null,
    val createdAtMs: Long,
    val plan: LoopPlan,
    val fromProjectConfig: Boolean = false,
)

@Serializable
public data class TrackWorkspaceRecord(
    val trackId: String,
    val effectiveCwd: String,
    val worktreeBranch: String? = null,
    val isWorktree: Boolean = false,
    val baseCommitSha: String? = null,
    val nodePath: String? = null,
)

@Serializable
public data class InFlightStepRecord(
    val stepRunId: String,
    val trackId: String,
    val nodePath: String,
    val stepId: String,
    val roleId: String,
    val iteration: Int,
    val sessionFile: String? = null,
    val startedAtMs: Long,
)

@Serializable
public data class LoopReducedState(
    val runId: String = "",
    val planHash: String = "",
    val goal: String = "",
    val baseCwd: String = "",
    val baseCommitSha: String? = null,
    val lastSeq: Long = 0L,
    val startedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val status: LoopRunStatus = LoopRunStatus.PENDING,
    val statusReason: String? = null,
    val totalSteps: Int = 0,
    val totalTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    /** Set of completed nodePath keys (e.g. `track-a/repeat#1/step-code`) for idempotent resume. */
    val completedNodePaths: Set<String> = emptySet(),
    val completedOutcomesByNodePath: Map<String, StepOutcome> = emptyMap(),
    val completedParallelsByNodePath: Map<String, CompletedParallelRecord> = emptyMap(),
    val branchDecisionsByNodePath: Map<String, String> = emptyMap(),
    val inFlightSteps: Map<String, InFlightStepRecord> = emptyMap(),
    val lastSessionFileByTrack: Map<String, String> = emptyMap(),
    val lastSessionFileByTrackRole: Map<String, String> = emptyMap(),
    val stepCountBySessionFile: Map<String, Int> = emptyMap(),
    val lastOutcomeByStepId: Map<String, StepOutcome> = emptyMap(),
    val lastOutcomeByTrack: Map<String, StepOutcome> = emptyMap(),
    val lastOutcomeByTrackAndStep: Map<String, StepOutcome> = emptyMap(),
    val lastGlobalOutcome: StepOutcome? = null,
    val lastHandoffByTrack: Map<String, HandoffPacket> = emptyMap(),
    val trackWorkspaces: Map<String, TrackWorkspaceRecord> = emptyMap(),
    val trackWorkspacesByNodePath: Map<String, TrackWorkspaceRecord> = emptyMap(),
    val trackSnapshots: Map<String, TrackSnapshot> = emptyMap(),
    val lastFingerprintByTrack: Map<String, String> = emptyMap(),
    val noProgressStreakByTrack: Map<String, Int> = emptyMap(),
    val consecutiveFailuresByTrack: Map<String, Int> = emptyMap(),
    val blackboard: Map<String, BlackboardEntry> = emptyMap(),
    val unackedMailByChannel: Map<String, List<MailboxMessage>> = emptyMap(),
    val closedMailboxes: Set<String> = emptySet(),
    val pendingDirectives: List<LoopDirective> = emptyList(),
    val recentSteps: List<StepExecutionRecord> = emptyList(),
    val lastMailSeq: Long = 0L,
    val accumulatedActiveMs: Long = 0L,
    val ledgerByteOffset: Long = 0L,
)

@Serializable
public data class LoopRunMeta(
    val runId: String,
    val planId: String,
    val planName: String,
    val goal: String,
    val status: LoopRunStatus,
    val totalSteps: Int,
    val updatedAtMs: Long,
    val ledgerByteOffset: Long = 0L,
)

/**
 * Single deterministic incremental state machine shared by BOTH offline ledger replay
 * ([LoopStateReducer.reduce]) and live [LoopOrchestrator] commits, eliminating live-vs-ledger drift.
 */
public class LoopStateMachine(
    initialBlackboard: Map<String, String> = emptyMap(),
) {
    public var runId: String = ""
        private set
    public var planHash: String = ""
        private set
    public var goal: String = ""
        private set
    public var baseCwd: String = ""
        private set
    public var baseCommitSha: String? = null
        private set
    public var lastSeq: Long = 0L
        private set
    public var startedAtMs: Long = 0L
        private set
    public var updatedAtMs: Long = 0L
        private set
    public var status: LoopRunStatus = LoopRunStatus.PENDING
        private set
    public var statusReason: String? = null
        private set
    public var totalSteps: Int = 0
        private set
    public var totalTokens: Long = 0L
        private set
    public var totalCostUsd: Double = 0.0
        private set
    public var lastMailSeq: Long = 0L
        private set
    public var baseAccumulatedActiveMs: Long = 0L
        private set
    public var activeSegmentStartMs: Long? = null
        private set
    private var lastActiveEventMs: Long = 0L

    public val completedNodePaths: LinkedHashSet<String> = LinkedHashSet()
    public val completedOutcomesByNodePath: LinkedHashMap<String, StepOutcome> = LinkedHashMap()
    public val completedParallelsByNodePath: LinkedHashMap<String, CompletedParallelRecord> = LinkedHashMap()
    public val branchDecisionsByNodePath: LinkedHashMap<String, String> = LinkedHashMap()
    private val completedAncestorPrefixes: HashSet<String> = HashSet()
    private val latestOutcomeByPrefix: HashMap<String, StepOutcome> = HashMap()
    private val mailChannelById: HashMap<String, String> = HashMap()
    private val handoffsByStepRunId: LinkedHashMap<String, HandoffPacket> = LinkedHashMap()

    private fun indexCompletedPrefixes(path: String) {
        if (!completedAncestorPrefixes.add(path)) return
        var idx = path.lastIndexOf('/')
        while (idx > 0) {
            val prefix = path.substring(0, idx)
            if (!completedAncestorPrefixes.add(prefix)) break
            idx = path.lastIndexOf('/', idx - 1)
        }
    }

    private fun indexCompletedOutcomePrefixes(path: String, outcome: StepOutcome) {
        latestOutcomeByPrefix[path] = outcome
        var idx = path.lastIndexOf('/')
        while (idx > 0) {
            latestOutcomeByPrefix[path.substring(0, idx)] = outcome
            idx = path.lastIndexOf('/', idx - 1)
        }
    }

    public fun hasCompletedUnderPrefix(prefix: String): Boolean = prefix in completedAncestorPrefixes
    public val inFlightSteps: LinkedHashMap<String, InFlightStepRecord> = LinkedHashMap()
    public val lastSessionByTrack: LinkedHashMap<String, String> = LinkedHashMap()
    public val lastSessionByTrackRole: LinkedHashMap<String, String> = LinkedHashMap()
    public val stepCountBySessionFile: LinkedHashMap<String, Int> = LinkedHashMap()
    public val lastOutcomeByStepId: LinkedHashMap<String, StepOutcome> = LinkedHashMap()
    public val lastOutcomeByTrack: LinkedHashMap<String, StepOutcome> = LinkedHashMap()
    public val lastOutcomeByTrackAndStep: LinkedHashMap<Pair<String, String>, StepOutcome> = LinkedHashMap()
    public var lastGlobalOutcome: StepOutcome? = null
        private set
    public val lastHandoffByTrack: LinkedHashMap<String, HandoffPacket> = LinkedHashMap()
    public val trackWorkspaces: LinkedHashMap<String, TrackWorkspaceRecord> = LinkedHashMap()
    public val trackWorkspacesByNodePath: LinkedHashMap<String, TrackWorkspaceRecord> = LinkedHashMap()
    public val trackSnapshots: LinkedHashMap<String, TrackSnapshot> = LinkedHashMap()
    public val lastFingerprintByTrack: LinkedHashMap<String, String> = LinkedHashMap()
    public val noProgressStreakByTrack: LinkedHashMap<String, Int> = LinkedHashMap()
    public val consecutiveFailuresByTrack: LinkedHashMap<String, Int> = LinkedHashMap()
    public val blackboard: LinkedHashMap<String, BlackboardEntry> = LinkedHashMap()
    public val mailQueues: LinkedHashMap<String, MutableList<MailboxMessage>> = LinkedHashMap()
    public val closedMailboxes: LinkedHashSet<String> = LinkedHashSet()
    public val pendingDirectives: LinkedHashMap<String, LoopDirective> = LinkedHashMap()
    public val recentSteps: ArrayDeque<StepExecutionRecord> = ArrayDeque()

    init {
        seedInitialBlackboard(initialBlackboard, 0L)
    }

    public fun seedInitialBlackboard(initialBlackboard: Map<String, String>, timestampMs: Long = 0L) {
        for ((k, v) in initialBlackboard) {
            blackboard[k] = BlackboardEntry(
                key = k,
                value = v,
                version = 1L,
                updatedByTrack = "init",
                updatedByRole = "init",
                updatedAtMs = timestampMs,
            )
        }
    }

    public fun seedMetadata(
        runId: String,
        planHash: String,
        goal: String,
        baseCwd: String,
        baseCommitSha: String?,
        startedAtMs: Long,
    ) {
        this.runId = runId
        this.planHash = planHash
        this.goal = goal
        this.baseCwd = baseCwd
        this.baseCommitSha = baseCommitSha
        this.startedAtMs = startedAtMs
        this.updatedAtMs = startedAtMs
        this.status = LoopRunStatus.RUNNING
    }

    public fun hydrate(
        reduced: LoopReducedState,
        fallbackPlanHash: String,
        nowMs: Long,
        resumeActiveSegment: Boolean = false,
    ) {
        runId = reduced.runId
        planHash = reduced.planHash.ifBlank { fallbackPlanHash }
        goal = reduced.goal
        baseCwd = reduced.baseCwd
        baseCommitSha = reduced.baseCommitSha
        lastSeq = reduced.lastSeq
        startedAtMs = reduced.startedAtMs.takeIf { it > 0L } ?: nowMs
        updatedAtMs = reduced.updatedAtMs.takeIf { it > 0L } ?: nowMs
        status = reduced.status
        statusReason = reduced.statusReason
        totalSteps = reduced.totalSteps
        totalTokens = reduced.totalTokens
        totalCostUsd = reduced.totalCostUsd
        lastMailSeq = reduced.lastMailSeq
        baseAccumulatedActiveMs = reduced.accumulatedActiveMs
        activeSegmentStartMs = if (resumeActiveSegment && reduced.status == LoopRunStatus.RUNNING && updatedAtMs > 0L) {
            updatedAtMs
        } else {
            null
        }
        lastActiveEventMs = updatedAtMs

        completedNodePaths.clear()
        completedNodePaths.addAll(reduced.completedNodePaths)
        completedOutcomesByNodePath.clear()
        completedOutcomesByNodePath.putAll(reduced.completedOutcomesByNodePath)
        completedParallelsByNodePath.clear()
        completedParallelsByNodePath.putAll(reduced.completedParallelsByNodePath)
        branchDecisionsByNodePath.clear()
        branchDecisionsByNodePath.putAll(reduced.branchDecisionsByNodePath)
        completedAncestorPrefixes.clear()
        latestOutcomeByPrefix.clear()
        for (p in reduced.completedNodePaths) indexCompletedPrefixes(p)
        for ((p, o) in reduced.completedOutcomesByNodePath) indexCompletedOutcomePrefixes(p, o)
        for (p in reduced.completedParallelsByNodePath.keys) indexCompletedPrefixes(p)
        for (p in reduced.branchDecisionsByNodePath.keys) indexCompletedPrefixes(p)
        inFlightSteps.clear()
        inFlightSteps.putAll(reduced.inFlightSteps)
        lastSessionByTrack.clear()
        lastSessionByTrack.putAll(reduced.lastSessionFileByTrack)
        lastSessionByTrackRole.clear()
        lastSessionByTrackRole.putAll(reduced.lastSessionFileByTrackRole)
        stepCountBySessionFile.clear()
        stepCountBySessionFile.putAll(reduced.stepCountBySessionFile)
        lastOutcomeByStepId.clear()
        lastOutcomeByStepId.putAll(reduced.lastOutcomeByStepId)
        lastOutcomeByTrack.clear()
        lastOutcomeByTrack.putAll(reduced.lastOutcomeByTrack)
        lastOutcomeByTrackAndStep.clear()
        for ((k, v) in reduced.lastOutcomeByTrackAndStep) {
            val sep = k.indexOf("::")
            if (sep > 0) {
                lastOutcomeByTrackAndStep[k.substring(0, sep) to k.substring(sep + 2)] = v
            }
        }
        lastGlobalOutcome = reduced.lastGlobalOutcome
            ?: reduced.lastOutcomeByTrack.values.lastOrNull()
            ?: reduced.lastOutcomeByStepId.values.lastOrNull()
        lastHandoffByTrack.clear()
        lastHandoffByTrack.putAll(reduced.lastHandoffByTrack)
        handoffsByStepRunId.clear()
        for (h in reduced.lastHandoffByTrack.values) {
            handoffsByStepRunId[h.stepRunId] = h
        }
        for (par in reduced.completedParallelsByNodePath.values) {
            for (h in par.joinedHandoffs) {
                handoffsByStepRunId[h.stepRunId] = h
            }
        }
        trackWorkspaces.clear()
        trackWorkspaces.putAll(reduced.trackWorkspaces)
        trackWorkspacesByNodePath.clear()
        trackWorkspacesByNodePath.putAll(reduced.trackWorkspacesByNodePath)
        for (ws in reduced.trackWorkspaces.values) {
            val np = ws.nodePath
            if (!np.isNullOrBlank()) {
                val scopedKey = "$np::${ws.trackId}"
                if (scopedKey !in trackWorkspacesByNodePath) {
                    trackWorkspacesByNodePath[scopedKey] = ws
                }
            }
        }
        trackSnapshots.clear()
        trackSnapshots.putAll(reduced.trackSnapshots)
        lastFingerprintByTrack.clear()
        lastFingerprintByTrack.putAll(reduced.lastFingerprintByTrack)
        noProgressStreakByTrack.clear()
        noProgressStreakByTrack.putAll(reduced.noProgressStreakByTrack)
        consecutiveFailuresByTrack.clear()
        consecutiveFailuresByTrack.putAll(reduced.consecutiveFailuresByTrack)
        blackboard.clear()
        blackboard.putAll(reduced.blackboard)
        mailQueues.clear()
        mailChannelById.clear()
        for ((ch, msgs) in reduced.unackedMailByChannel) {
            val dq = ArrayDeque<MailboxMessage>(msgs.size.coerceAtLeast(4))
            for (m in msgs) {
                dq.addLast(m)
                mailChannelById[m.id] = ch
            }
            mailQueues[ch] = dq
        }
        closedMailboxes.clear()
        closedMailboxes.addAll(reduced.closedMailboxes)
        pendingDirectives.clear()
        for (d in reduced.pendingDirectives) {
            pendingDirectives[d.id] = d
        }
        recentSteps.clear()
        recentSteps.addAll(reduced.recentSteps)
    }

    public fun allocateMailSeq(): Long = ++lastMailSeq

    public fun blackboardVersionSum(): Long = blackboard.values.sumOf { it.version }

    public fun activeElapsedMs(nowMs: Long): Long =
        baseAccumulatedActiveMs + (activeSegmentStartMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L)

    public fun replayCompletedNodePathOutcome(
        nodePath: String,
        trackId: String,
        stepId: String,
    ): Pair<Boolean, StepOutcome?> {
        if (nodePath !in completedNodePaths) return false to null
        val hist = completedOutcomesByNodePath[nodePath] ?: lastOutcomeByStepId[stepId]
        if (hist != null) {
            lastOutcomeByStepId[stepId] = hist
            lastOutcomeByTrack[trackId] = hist
            lastOutcomeByTrackAndStep[trackId to stepId] = hist
            lastGlobalOutcome = hist
        }
        return true to hist
    }

    /**
     * Returns the last recorded outcome under [iterPath] in O(1) via [latestOutcomeByPrefix] without
     * mutating newer outcomes hydrated from subsequent iterations, allowing resume to fast-forward
     * past thousands of superseded iterations cleanly.
     */
    public fun latestCompletedOutcomeUnderPrefix(iterPath: String): StepOutcome? =
        latestOutcomeByPrefix[iterPath]

    public fun lookupOutcome(stepId: String?, trackId: String): StepOutcome? =
        if (!stepId.isNullOrBlank()) {
            lastOutcomeByTrackAndStep[trackId to stepId] ?: lastOutcomeByStepId[stepId]
        } else {
            lastOutcomeByTrack[trackId] ?: lastGlobalOutcome
        }

    /**
     * Applies one committed [LoopLedgerEntry] deterministically. Returns any updated [BlackboardEntry]
     * values produced by this entry (in commit order).
     */
    public fun apply(entry: LoopLedgerEntry): List<BlackboardEntry> {
        if (entry.seq > lastSeq) lastSeq = entry.seq
        if (entry.timestampMs > updatedAtMs) updatedAtMs = entry.timestampMs
        if (activeSegmentStartMs != null && entry.timestampMs > lastActiveEventMs) {
            lastActiveEventMs = entry.timestampMs
        }
        val updatedBlackboard = mutableListOf<BlackboardEntry>()
        when (entry) {
            is LoopLedgerEntry.RunStarted -> {
                runId = entry.runId
                planHash = entry.planHash
                goal = entry.goal
                baseCwd = entry.baseCwd
                baseCommitSha = entry.baseCommitSha
                startedAtMs = entry.timestampMs
                status = LoopRunStatus.RUNNING
                activeSegmentStartMs = entry.timestampMs
                lastActiveEventMs = entry.timestampMs
            }
            is LoopLedgerEntry.TrackWorkspaceBound -> {
                val rec = TrackWorkspaceRecord(
                    trackId = entry.trackId,
                    effectiveCwd = entry.effectiveCwd,
                    worktreeBranch = entry.worktreeBranch,
                    isWorktree = entry.isWorktree,
                    baseCommitSha = entry.baseCommitSha,
                    nodePath = entry.nodePath,
                )
                trackWorkspaces[entry.trackId] = rec
                if (!entry.nodePath.isNullOrBlank()) {
                    trackWorkspacesByNodePath["${entry.nodePath}::${entry.trackId}"] = rec
                }
                val prevSnap = trackSnapshots[entry.trackId] ?: TrackSnapshot(entry.trackId, entry.trackId)
                trackSnapshots[entry.trackId] = prevSnap.copy(
                    effectiveCwd = entry.effectiveCwd,
                    worktreeBranch = entry.worktreeBranch,
                )
            }
            is LoopLedgerEntry.BranchSelected -> {
                branchDecisionsByNodePath[entry.nodePath] = entry.selectedKey
                indexCompletedPrefixes(entry.nodePath)
            }
            is LoopLedgerEntry.StepStarted -> {
                inFlightSteps[entry.stepRunId] = InFlightStepRecord(
                    stepRunId = entry.stepRunId,
                    trackId = entry.trackId,
                    nodePath = entry.nodePath,
                    stepId = entry.stepId,
                    roleId = entry.roleId,
                    iteration = entry.iteration,
                    sessionFile = entry.sessionFile,
                    startedAtMs = entry.timestampMs,
                )
                if (!entry.sessionFile.isNullOrBlank()) {
                    lastSessionByTrack[entry.trackId] = entry.sessionFile
                    lastSessionByTrackRole["${entry.trackId}::${entry.roleId}"] = entry.sessionFile
                }
                val prevSnap = trackSnapshots[entry.trackId] ?: TrackSnapshot(
                    trackId = entry.trackId,
                    label = entry.trackId,
                    effectiveCwd = trackWorkspaces[entry.trackId]?.effectiveCwd,
                    worktreeBranch = trackWorkspaces[entry.trackId]?.worktreeBranch,
                )
                trackSnapshots[entry.trackId] = prevSnap.copy(
                    status = TrackRunStatus.RUNNING,
                    activeRoleId = entry.roleId,
                    activeStepId = entry.stepId,
                    activeNodePath = entry.nodePath,
                    iteration = entry.iteration,
                )
            }
            is LoopLedgerEntry.StepAttemptFailed -> {
                inFlightSteps.remove(entry.stepRunId)
                val dTok = entry.deltaTokens.coerceAtLeast(0L)
                val dCost = entry.deltaCostUsd.coerceAtLeast(0.0)
                totalTokens += dTok
                totalCostUsd += dCost
                if (!entry.sessionFile.isNullOrBlank()) {
                    lastSessionByTrack[entry.trackId] = entry.sessionFile
                    lastSessionByTrackRole["${entry.trackId}::${entry.roleId}"] = entry.sessionFile
                }
                val prevSnap = trackSnapshots[entry.trackId] ?: TrackSnapshot(
                    trackId = entry.trackId,
                    label = entry.trackId,
                    effectiveCwd = trackWorkspaces[entry.trackId]?.effectiveCwd,
                    worktreeBranch = trackWorkspaces[entry.trackId]?.worktreeBranch,
                )
                trackSnapshots[entry.trackId] = prevSnap.copy(
                    totalTokens = prevSnap.totalTokens + dTok,
                    totalCostUsd = prevSnap.totalCostUsd + dCost,
                )
            }
            is LoopLedgerEntry.StepCompleted -> {
                val startedRec = inFlightSteps.remove(entry.stepRunId)
                if (entry.countsAsCompleted) {
                    completedNodePaths += entry.nodePath
                    indexCompletedPrefixes(entry.nodePath)
                    val compactOutcome = StepOutcome(
                        verdict = entry.outcome.verdict,
                        summary = "",
                        done = entry.outcome.done,
                        source = entry.outcome.source,
                        failed = entry.outcome.failed,
                        verifierPassed = entry.outcome.verifierPassed,
                    )
                    completedOutcomesByNodePath[entry.nodePath] = compactOutcome
                    indexCompletedOutcomePrefixes(entry.nodePath, compactOutcome)
                }
                val dTok = entry.deltaTokens.coerceAtLeast(0L)
                val dCost = entry.deltaCostUsd.coerceAtLeast(0.0)
                totalSteps++
                totalTokens += dTok
                totalCostUsd += dCost
                lastOutcomeByStepId[entry.stepId] = entry.outcome
                lastOutcomeByTrack[entry.trackId] = entry.outcome
                lastOutcomeByTrackAndStep[entry.trackId to entry.stepId] = entry.outcome
                lastGlobalOutcome = entry.outcome
                if (!entry.sessionFile.isNullOrBlank()) {
                    lastSessionByTrack[entry.trackId] = entry.sessionFile
                    lastSessionByTrackRole["${entry.trackId}::${entry.roleId}"] = entry.sessionFile
                    if (entry.countsAsCompleted) {
                        stepCountBySessionFile[entry.sessionFile] = (stepCountBySessionFile[entry.sessionFile] ?: 0) + 1
                    }
                }
                val handoff = HandoffPacket(
                    stepRunId = entry.stepRunId,
                    trackId = entry.trackId,
                    stepId = entry.stepId,
                    roleId = entry.roleId,
                    iteration = entry.iteration,
                    verdict = entry.outcome.verdict,
                    summary = entry.outcome.summary,
                    nextFocus = entry.outcome.nextFocus,
                    verifierPassed = entry.outcome.verifierPassed,
                    verifierOutput = entry.outcome.verifierOutput,
                    sessionFile = entry.sessionFile,
                    timestampMs = entry.timestampMs,
                    reportFile = entry.outcome.reportFile,
                    worktreeBranch = trackWorkspaces[entry.trackId]?.worktreeBranch,
                    seq = entry.seq,
                    nodePath = entry.nodePath,
                )
                lastHandoffByTrack[entry.trackId] = handoff
                handoffsByStepRunId[entry.stepRunId] = handoff
                while (handoffsByStepRunId.size > MAX_INDEXED_HANDOFFS) {
                    val oldestKey = handoffsByStepRunId.keys.firstOrNull() ?: break
                    handoffsByStepRunId.remove(oldestKey)
                }
                val failCount = if (entry.outcome.failed) {
                    val next = (consecutiveFailuresByTrack[entry.trackId] ?: 0) + 1
                    consecutiveFailuresByTrack[entry.trackId] = next
                    next
                } else {
                    consecutiveFailuresByTrack[entry.trackId] = 0
                    0
                }
                val nextStreak = if (!entry.progressFingerprint.isNullOrBlank()) {
                    val prevFp = lastFingerprintByTrack[entry.trackId]
                    val streak = if (prevFp != null && prevFp == entry.progressFingerprint) {
                        (noProgressStreakByTrack[entry.trackId] ?: 0) + 1
                    } else {
                        1
                    }
                    lastFingerprintByTrack[entry.trackId] = entry.progressFingerprint
                    noProgressStreakByTrack[entry.trackId] = streak
                    streak
                } else {
                    noProgressStreakByTrack[entry.trackId] ?: 0
                }
                val prevSnap = trackSnapshots[entry.trackId] ?: TrackSnapshot(
                    trackId = entry.trackId,
                    label = entry.trackId,
                    effectiveCwd = trackWorkspaces[entry.trackId]?.effectiveCwd,
                    worktreeBranch = trackWorkspaces[entry.trackId]?.worktreeBranch,
                )
                trackSnapshots[entry.trackId] = prevSnap.copy(
                    activeRoleId = entry.roleId,
                    activeStepId = entry.stepId,
                    activeNodePath = entry.nodePath,
                    iteration = entry.iteration,
                    completedSteps = prevSnap.completedSteps + 1,
                    consecutiveFailures = failCount,
                    noProgressStreak = nextStreak,
                    lastVerdict = entry.outcome.verdict,
                    lastSummary = entry.outcome.summary.take(240),
                    totalTokens = prevSnap.totalTokens + dTok,
                    totalCostUsd = prevSnap.totalCostUsd + dCost,
                )
                if (entry.ackedMailIds.isNotEmpty()) {
                    if (entry.ackedMailIds.size == 1) {
                        val ackId = entry.ackedMailIds[0]
                        val ch = mailChannelById.remove(ackId)
                        val q = if (ch != null) mailQueues[ch] else null
                        if (q is ArrayDeque<MailboxMessage> && q.firstOrNull()?.id == ackId) {
                            q.removeFirst()
                        } else if (q != null) {
                            q.removeAll { it.id == ackId }
                        } else {
                            for (otherQ in mailQueues.values) {
                                if (otherQ.removeAll { it.id == ackId }) break
                            }
                        }
                    } else {
                        val ackSet = entry.ackedMailIds.toHashSet()
                        val touchedChannels = HashSet<String>(4)
                        var anyUnknownChannel = false
                        for (aid in ackSet) {
                            val ch = mailChannelById.remove(aid)
                            if (ch != null) touchedChannels.add(ch) else anyUnknownChannel = true
                        }
                        fun drainQueue(q: MutableList<MailboxMessage>) {
                            if (q is ArrayDeque<MailboxMessage>) {
                                while (q.isNotEmpty() && q.first().id in ackSet) {
                                    ackSet.remove(q.removeFirst().id)
                                }
                                if (ackSet.isNotEmpty()) {
                                    q.removeAll { it.id in ackSet }
                                }
                            } else {
                                q.removeAll { it.id in ackSet }
                            }
                        }
                        if (anyUnknownChannel) {
                            for (q in mailQueues.values) {
                                drainQueue(q)
                                if (ackSet.isEmpty()) break
                            }
                        } else {
                            for (ch in touchedChannels) {
                                mailQueues[ch]?.let(::drainQueue)
                                if (ackSet.isEmpty()) break
                            }
                        }
                    }
                }
                if (entry.consumedDirectiveIds.isNotEmpty()) {
                    for (did in entry.consumedDirectiveIds) {
                        pendingDirectives.remove(did)
                    }
                }
                for ((bk, bv) in entry.blackboardWrites) {
                    val prevVer = blackboard[bk]?.version ?: 0L
                    val bbe = BlackboardEntry(
                        key = bk,
                        value = bv,
                        version = prevVer + 1L,
                        updatedByTrack = entry.trackId,
                        updatedByRole = entry.roleId,
                        updatedAtMs = entry.timestampMs,
                        reportFile = entry.outcome.reportFile,
                    )
                    blackboard[bk] = bbe
                    updatedBlackboard += bbe
                }
                for (mail in entry.outgoingMails) {
                    if (mail.seq > lastMailSeq) lastMailSeq = mail.seq
                    val q = mailQueues.getOrPut(mail.channel) { ArrayDeque() }
                    q.add(mail)
                    mailChannelById[mail.id] = mail.channel
                }
                recentSteps.addLast(
                    StepExecutionRecord(
                        stepRunId = entry.stepRunId,
                        trackId = entry.trackId,
                        nodePath = entry.nodePath,
                        stepId = entry.stepId,
                        roleId = entry.roleId,
                        iteration = entry.iteration,
                        verdict = entry.outcome.verdict,
                        summary = entry.outcome.summary,
                        failed = entry.outcome.failed,
                        verifierPassed = entry.outcome.verifierPassed,
                        sessionFile = entry.sessionFile,
                        deltaTokens = entry.deltaTokens,
                        deltaCostUsd = entry.deltaCostUsd,
                        startedAtMs = startedRec?.startedAtMs ?: entry.timestampMs,
                        finishedAtMs = entry.timestampMs,
                    ),
                )
                while (recentSteps.size > MAX_RECENT_STEPS) recentSteps.removeFirst()
            }
            is LoopLedgerEntry.BlackboardWritten -> {
                val prevVer = blackboard[entry.key]?.version ?: 0L
                val bbe = BlackboardEntry(
                    key = entry.key,
                    value = entry.value,
                    version = prevVer + 1L,
                    updatedByTrack = entry.trackId,
                    updatedByRole = entry.roleId,
                    updatedAtMs = entry.timestampMs,
                )
                blackboard[entry.key] = bbe
                updatedBlackboard += bbe
            }
            is LoopLedgerEntry.DirectiveEnqueued -> {
                pendingDirectives[entry.directive.id] = entry.directive
            }
            is LoopLedgerEntry.DirectiveConsumed -> {
                pendingDirectives.remove(entry.directiveId)
            }
            is LoopLedgerEntry.MailboxClosed -> {
                closedMailboxes += entry.channel
            }
            is LoopLedgerEntry.ParallelCompleted -> {
                indexCompletedPrefixes(entry.nodePath)
                val resolvedHandoffs = entry.joinedStepRunIds.mapNotNull { id ->
                    handoffsByStepRunId[id]
                        ?: lastHandoffByTrack.values.firstOrNull { it.stepRunId == id }
                }
                completedParallelsByNodePath[entry.nodePath] = CompletedParallelRecord(
                    nodePath = entry.nodePath,
                    parallelId = entry.parallelId,
                    join = entry.join,
                    winnerTrackId = entry.winnerTrackId,
                    joinedStepRunIds = entry.joinedStepRunIds,
                    joinedHandoffs = resolvedHandoffs,
                    lastOutcome = entry.lastOutcome,
                    seq = entry.seq,
                )
            }
            is LoopLedgerEntry.RunStatusChanged -> {
                status = entry.status
                statusReason = entry.reason
                if (entry.status == LoopRunStatus.RUNNING) {
                    if (activeSegmentStartMs == null) {
                        activeSegmentStartMs = entry.timestampMs
                        lastActiveEventMs = entry.timestampMs
                    }
                } else if (activeSegmentStartMs != null) {
                    baseAccumulatedActiveMs += (entry.timestampMs - activeSegmentStartMs!!).coerceAtLeast(0L)
                    activeSegmentStartMs = null
                }
            }
        }
        return updatedBlackboard
    }

    public fun toReducedState(ledgerByteOffset: Long = 0L): LoopReducedState {
        val persistedActiveMs = baseAccumulatedActiveMs +
            (activeSegmentStartMs?.let { (lastActiveEventMs - it).coerceAtLeast(0L) } ?: 0L)
        return LoopReducedState(
            runId = runId,
            planHash = planHash,
            goal = goal,
            baseCwd = baseCwd,
            baseCommitSha = baseCommitSha,
            lastSeq = lastSeq,
            startedAtMs = startedAtMs,
            updatedAtMs = updatedAtMs,
            status = status,
            statusReason = statusReason,
            totalSteps = totalSteps,
            totalTokens = totalTokens,
            totalCostUsd = totalCostUsd,
            completedNodePaths = completedNodePaths.toSet(),
            completedOutcomesByNodePath = completedOutcomesByNodePath.toMap(),
            completedParallelsByNodePath = completedParallelsByNodePath.toMap(),
            branchDecisionsByNodePath = branchDecisionsByNodePath.toMap(),
            inFlightSteps = inFlightSteps.toMap(),
            lastSessionFileByTrack = lastSessionByTrack.toMap(),
            lastSessionFileByTrackRole = lastSessionByTrackRole.toMap(),
            stepCountBySessionFile = stepCountBySessionFile.toMap(),
            lastOutcomeByStepId = lastOutcomeByStepId.toMap(),
            lastOutcomeByTrack = lastOutcomeByTrack.toMap(),
            lastOutcomeByTrackAndStep = lastOutcomeByTrackAndStep.entries.associate { (k, v) -> "${k.first}::${k.second}" to v },
            lastGlobalOutcome = lastGlobalOutcome,
            lastHandoffByTrack = lastHandoffByTrack.toMap(),
            trackWorkspaces = trackWorkspaces.toMap(),
            trackWorkspacesByNodePath = trackWorkspacesByNodePath.toMap(),
            trackSnapshots = trackSnapshots.toMap(),
            lastFingerprintByTrack = lastFingerprintByTrack.toMap(),
            noProgressStreakByTrack = noProgressStreakByTrack.toMap(),
            consecutiveFailuresByTrack = consecutiveFailuresByTrack.toMap(),
            blackboard = blackboard.toMap(),
            unackedMailByChannel = mailQueues.mapValues { it.value.toList() },
            closedMailboxes = closedMailboxes.toSet(),
            pendingDirectives = pendingDirectives.values.toList(),
            recentSteps = recentSteps.toList(),
            lastMailSeq = lastMailSeq,
            accumulatedActiveMs = persistedActiveMs,
            ledgerByteOffset = ledgerByteOffset,
        )
    }

    public companion object {
        private const val MAX_RECENT_STEPS: Int = 50
        private const val MAX_INDEXED_HANDOFFS: Int = 256
    }
}

/**
 * Pure deterministic reducer reconstructing full loop runtime state from [LoopLedgerEntry] records.
 */
public object LoopStateReducer {
    public fun reduce(
        entries: List<LoopLedgerEntry>,
        initialBlackboard: Map<String, String> = emptyMap(),
    ): LoopReducedState {
        val machine = LoopStateMachine(initialBlackboard)
        for (entry in entries) {
            machine.apply(entry)
        }
        return machine.toReducedState()
    }
}

public data class LoopRunSummary(
    val runId: String,
    val planId: String,
    val planName: String,
    val goal: String,
    val status: LoopRunStatus,
    val totalSteps: Int,
    val updatedAtMs: Long,
    val runDir: String,
)

/**
 * Single-writer persistent ledger store located under `<sessionDir>/loops/<runId>/`
 * so running a loop never pollutes the target repository's `git status`.
 */
public class LoopLedgerStore(
    public val runDir: String,
    private val fs: FileSystem = defaultFileSystem(),
) {
    private val writeMutex = Mutex()
    private val debugWriteMutex = Mutex()
    private var nextSeq: Long = 1L
    private var dirEnsured: Boolean = false
    private var newlineVerified: Boolean = false
    private var appendWriter: AppendWriter? = null
    private var trackedLedgerBytes: Long = -1L
    private var lastCheckpointStep: Int = -1
    private var lastCheckpointAtMs: Long = 0L
    private var lastCheckpointSeq: Long = -1L
    private var lastCheckpointOffset: Long = -1L
    private var metaWrittenOnce: Boolean = false

    public val planFilePath: String = fs.resolve(runDir, "plan.json")
    public val ledgerFilePath: String = fs.resolve(runDir, "ledger.jsonl")
    public val checkpointFilePath: String = fs.resolve(runDir, "checkpoint.json")
    public val metaFilePath: String = fs.resolve(runDir, "meta.json")
    public val handoffsDirPath: String = fs.resolve(runDir, "handoffs")
    public val debugDirPath: String = fs.resolve(runDir, "debug")
    public val debugSessionsJsonlPath: String = fs.resolve(debugDirPath, "sessions.jsonl")
    public val debugCliWireLogPath: String = fs.resolve(debugDirPath, "cli-wire.jsonl")

    public fun initializeSeq(lastSeq: Long) {
        nextSeq = (lastSeq + 1L).coerceAtLeast(1L)
    }

    public fun currentTrackedLedgerBytes(): Long = trackedLedgerBytes

    public fun isCheckpointDue(
        totalSteps: Int,
        minStepInterval: Int = 50,
        minElapsedMs: Long = 10_000L,
        minTimeBasedStepDelta: Int = 10,
        minTailBytesForTimeTrigger: Long = 64L * 1024L,
    ): Boolean {
        val lastStep = lastCheckpointStep
        if (lastStep < 0) return true
        val stepDelta = totalSteps - lastStep
        if (stepDelta >= minStepInterval) return true
        val elapsedDue = (currentTimeMillis() - lastCheckpointAtMs) >= minElapsedMs
        if (!elapsedDue) return false
        val tailBytes = if (trackedLedgerBytes >= 0L && lastCheckpointOffset >= 0L) {
            trackedLedgerBytes - lastCheckpointOffset
        } else {
            0L
        }
        return stepDelta >= minTimeBasedStepDelta || tailBytes >= minTailBytesForTimeTrigger
    }

    public suspend fun close() {
        writeMutex.withLock {
            closeAppendWriterLocked()
        }
    }

    private fun closeAppendWriterLocked() {
        appendWriter?.let { w -> runCatching { w.close() } }
        appendWriter = null
    }

    private fun ensureRunDirLocked() {
        if (!dirEnsured) {
            fs.mkdirs(runDir)
            dirEnsured = true
        }
    }

    private fun resolveLedgerBytesLocked(): Long {
        if (trackedLedgerBytes >= 0L) return trackedLedgerBytes
        val sz = if (fs.exists(ledgerFilePath) && fs.isFile(ledgerFilePath)) {
            runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(0L)
        } else {
            0L
        }
        trackedLedgerBytes = sz
        return sz
    }

    private fun writeRawAppendLocked(content: String) {
        val persistent = fs.persistentAppendFiles()
        if (persistent != null) {
            val writer = appendWriter ?: persistent.openAppendWriter(ledgerFilePath).also { appendWriter = it }
            try {
                writer.append(content)
            } catch (t: Throwable) {
                closeAppendWriterLocked()
                throw t
            }
        } else {
            fs.appendText(ledgerFilePath, content)
        }
        val prev = if (trackedLedgerBytes < 0L) 0L else trackedLedgerBytes
        trackedLedgerBytes = prev + content.encodeToByteArray().size.toLong()
    }

    public suspend fun savePlanEnvelope(envelope: PersistedPlanEnvelope) {
        writeMutex.withLock {
            ensureRunDirLocked()
            fs.mkdirs(handoffsDirPath)
            val json = PikAiJson.encodeToString(PersistedPlanEnvelope.serializer(), envelope)
            fs.writeAtomicText(planFilePath, json + "\n")
        }
    }

    public fun loadPlanEnvelope(): PersistedPlanEnvelope? {
        if (!fs.exists(planFilePath) || !fs.isFile(planFilePath)) return null
        val text = runCatching { fs.readText(planFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { PikAiJson.decodeFromString(PersistedPlanEnvelope.serializer(), text) }.getOrNull()
    }

    public fun loadCheckpoint(): LoopReducedState? {
        if (!fs.exists(checkpointFilePath) || !fs.isFile(checkpointFilePath)) return null
        val text = runCatching { fs.readText(checkpointFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { PikAiJson.decodeFromString(LoopReducedState.serializer(), text) }.getOrNull()
    }

    public fun loadMeta(): LoopRunMeta? {
        if (!fs.exists(metaFilePath) || !fs.isFile(metaFilePath)) return null
        val text = runCatching { fs.readText(metaFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { PikAiJson.decodeFromString(LoopRunMeta.serializer(), text) }.getOrNull()
    }

    internal fun writeMetaSync(meta: LoopRunMeta) {
        runCatching {
            val json = PikAiJson.encodeToString(LoopRunMeta.serializer(), meta) + "\n"
            fs.writeAtomicText(metaFilePath, json)
        }
    }

    public suspend fun append(factory: (seq: Long, nowMs: Long) -> LoopLedgerEntry): LoopLedgerEntry =
        writeMutex.withLock {
            ensureRunDirLocked()
            val needsCheck = if (!newlineVerified) {
                true
            } else if (appendWriter == null && trackedLedgerBytes >= 0L) {
                // Cheap size-equality guard for in-memory / non-persistent filesystems if edited externally
                val actualSize = runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(trackedLedgerBytes)
                actualSize != trackedLedgerBytes
            } else {
                false
            }
            if (needsCheck) {
                if (fs.exists(ledgerFilePath) && fs.isFile(ledgerFilePath)) {
                    val existingSize = runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(0L)
                    trackedLedgerBytes = existingSize
                    if (existingSize > 0L) {
                        val needsSep = if (fs.positionedFiles() != null) {
                            runCatching { fs.needsLineSeparator(ledgerFilePath) }.getOrDefault(false)
                        } else {
                            val existing = runCatching { fs.readBytes(ledgerFilePath) }.getOrNull()
                            existing != null && existing.isNotEmpty() && existing.last() != '\n'.code.toByte()
                        }
                        if (needsSep) {
                            writeRawAppendLocked("\n")
                        }
                    }
                } else {
                    trackedLedgerBytes = 0L
                }
                newlineVerified = true
            }
            val entry = factory(nextSeq++, currentTimeMillis())
            val line = PikAiJson.encodeToString(LoopLedgerEntry.serializer(), entry) + "\n"
            writeRawAppendLocked(line)
            entry
        }

    public suspend fun saveCheckpoint(
        state: LoopReducedState,
        planId: String? = null,
        planName: String? = null,
    ) {
        writeMutex.withLock {
            saveCheckpointLocked(state, planId, planName, writeMeta = true)
        }
    }

    /**
     * Persists `checkpoint.json` (and compact `meta.json` on initial/forced flush) only when [force] is true
     * or at least [minStepInterval] steps / [minElapsedMs] ms have elapsed since the previous checkpoint,
     * eliminating redundant per-step NTFS atomic rewrites while preserving full `ledger.jsonl` durability.
     */
    public suspend fun saveCheckpointIfDue(
        state: LoopReducedState,
        planId: String? = null,
        planName: String? = null,
        minStepInterval: Int = 50,
        minElapsedMs: Long = 10_000L,
        force: Boolean = false,
        preserveStateOffset: Boolean = false,
        minTimeBasedStepDelta: Int = 10,
        minTailBytesForTimeTrigger: Long = 64L * 1024L,
    ): Boolean = writeMutex.withLock {
        val now = currentTimeMillis()
        val stepDelta = state.totalSteps - lastCheckpointStep
        val tailBytes = if (trackedLedgerBytes >= 0L && lastCheckpointOffset >= 0L) {
            trackedLedgerBytes - lastCheckpointOffset
        } else {
            0L
        }
        val timeTriggered = (now - lastCheckpointAtMs) >= minElapsedMs &&
            (stepDelta >= minTimeBasedStepDelta || tailBytes >= minTailBytesForTimeTrigger)
        val due = force ||
            lastCheckpointStep < 0 ||
            stepDelta >= minStepInterval ||
            timeTriggered
        if (!due) return@withLock false
        saveCheckpointLocked(
            state = state,
            planId = planId,
            planName = planName,
            writeMeta = force || !metaWrittenOnce,
            preserveStateOffset = preserveStateOffset,
        )
        true
    }

    private fun saveCheckpointLocked(
        state: LoopReducedState,
        planId: String?,
        planName: String?,
        writeMeta: Boolean,
        preserveStateOffset: Boolean = false,
    ) {
        ensureRunDirLocked()
        val offset = if (preserveStateOffset && state.ledgerByteOffset >= 0L) {
            state.ledgerByteOffset
        } else {
            resolveLedgerBytesLocked()
        }
        // Monotonicity guard: never overwrite a newer checkpoint with an older seq/offset snapshot.
        if (state.lastSeq < lastCheckpointSeq || offset < lastCheckpointOffset) {
            return
        }
        val stamped = if (state.ledgerByteOffset == offset) state else state.copy(ledgerByteOffset = offset)
        val json = PikAiJson.encodeToString(LoopReducedState.serializer(), stamped) + "\n"
        fs.writeAtomicText(checkpointFilePath, json)
        if (writeMeta && !planId.isNullOrBlank()) {
            val meta = LoopRunMeta(
                runId = stamped.runId,
                planId = planId,
                planName = planName ?: planId,
                goal = stamped.goal,
                status = stamped.status,
                totalSteps = stamped.totalSteps,
                updatedAtMs = stamped.updatedAtMs.takeIf { it > 0L } ?: stamped.startedAtMs,
                ledgerByteOffset = offset,
            )
            fs.writeAtomicText(metaFilePath, PikAiJson.encodeToString(LoopRunMeta.serializer(), meta) + "\n")
            metaWrittenOnce = true
        }
        lastCheckpointStep = stamped.totalSteps
        lastCheckpointSeq = stamped.lastSeq
        lastCheckpointOffset = offset
        lastCheckpointAtMs = currentTimeMillis()
    }

    /**
     * Reads all valid entries from `ledger.jsonl`, safely ignoring a truncated trailing partial line
     * caused by a sudden crash or power loss.
     */
    public fun readEntries(): List<LoopLedgerEntry> {
        if (!fs.exists(ledgerFilePath) || !fs.isFile(ledgerFilePath)) return emptyList()
        val out = mutableListOf<LoopLedgerEntry>()
        fs.forEachLine(ledgerFilePath) { line ->
            if (line.isNotBlank()) {
                val parsed = runCatching {
                    PikAiJson.decodeFromString(LoopLedgerEntry.serializer(), line)
                }.getOrNull()
                if (parsed != null) {
                    out += parsed
                }
            }
            true
        }
        return out
    }

    private fun readTailEntries(offset: Long): Pair<List<LoopLedgerEntry>, Boolean> {
        val positioned = fs.positionedFiles() ?: return emptyList<LoopLedgerEntry>() to false
        val out = mutableListOf<LoopLedgerEntry>()
        val buf = ByteArray(16 * 1024)
        var carryBuf = ByteArray(4096)
        var carryLen = 0
        var sawCorrupt = false

        fun appendCarry(src: ByteArray, from: Int, to: Int) {
            val add = to - from
            if (add <= 0) return
            val needed = carryLen + add
            if (needed > carryBuf.size) {
                var newCap = carryBuf.size * 2
                while (newCap < needed) newCap *= 2
                carryBuf = carryBuf.copyOf(newCap)
            }
            src.copyInto(carryBuf, destinationOffset = carryLen, startIndex = from, endIndex = to)
            carryLen = needed
        }

        fun parseLineBytes(bytes: ByteArray, start: Int, end: Int) {
            var e = end
            while (e > start && bytes[e - 1] == '\r'.code.toByte()) e--
            if (e <= start) return
            val line = bytes.decodeToString(start, e)
            if (line.isBlank()) return
            val parsed = runCatching {
                PikAiJson.decodeFromString(LoopLedgerEntry.serializer(), line)
            }.getOrNull()
            if (parsed != null) {
                out += parsed
            } else {
                sawCorrupt = true
            }
        }

        positioned.readChunks(ledgerFilePath, offset, buf) { n ->
            var segStart = 0
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte()) {
                    if (carryLen > 0) {
                        appendCarry(buf, segStart, i)
                        parseLineBytes(carryBuf, 0, carryLen)
                        carryLen = 0
                    } else {
                        parseLineBytes(buf, segStart, i)
                    }
                    segStart = i + 1
                }
            }
            if (segStart < n) {
                appendCarry(buf, segStart, n)
            }
            true
        }
        if (carryLen > 0) {
            parseLineBytes(carryBuf, 0, carryLen)
        }
        return out to !sawCorrupt
    }

    /**
     * Atomically rewrites `ledger.jsonl` with only valid parsed entries to clean any truncated crash tail.
     * Uses O(1) checkpoint offset + tail verification when possible to avoid scanning clean ledgers.
     */
    public suspend fun compactCorruptLines(): Int = writeMutex.withLock {
        closeAppendWriterLocked()
        if (!fs.exists(ledgerFilePath) || !fs.isFile(ledgerFilePath)) return@withLock 0
        val currentSize = runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(0L)
        if (currentSize == 0L) {
            trackedLedgerBytes = 0L
            newlineVerified = true
            return@withLock 0
        }
        val cp = loadCheckpoint()
        if (cp != null && cp.ledgerByteOffset > 0L && cp.ledgerByteOffset <= currentSize && fs.positionedFiles() != null) {
            val endsClean = !runCatching { fs.needsLineSeparator(ledgerFilePath) }.getOrDefault(true)
            if (endsClean) {
                if (currentSize == cp.ledgerByteOffset) {
                    trackedLedgerBytes = currentSize
                    newlineVerified = true
                    return@withLock 0
                }
                val (_, tailAllValid) = readTailEntries(cp.ledgerByteOffset)
                if (tailAllValid) {
                    trackedLedgerBytes = currentSize
                    newlineVerified = true
                    return@withLock 0
                }
            }
        }

        var totalNonBlank = 0
        val valid = mutableListOf<String>()
        fs.forEachLine(ledgerFilePath) { line ->
            if (line.isNotBlank()) {
                totalNonBlank++
                val parsed = runCatching {
                    PikAiJson.decodeFromString(LoopLedgerEntry.serializer(), line)
                }.getOrNull()
                if (parsed != null) valid += line
            }
            true
        }
        val dropped = totalNonBlank - valid.size
        if (dropped > 0) {
            val content = if (valid.isEmpty()) "" else valid.joinToString("\n") + "\n"
            fs.writeAtomicText(ledgerFilePath, content)
            trackedLedgerBytes = content.encodeToByteArray().size.toLong()
            // Invalidate stale checkpoint & meta offsets that pointed into the pre-compaction ledger file.
            runCatching { if (fs.exists(checkpointFilePath)) fs.delete(checkpointFilePath) }
            runCatching { if (fs.exists(metaFilePath)) fs.delete(metaFilePath) }
        } else {
            trackedLedgerBytes = currentSize
        }
        newlineVerified = false
        dropped
    }

    /**
     * Reconstructs current state using `checkpoint.json` + O(delta) tail replay when valid,
     * falling back to full `ledger.jsonl` replay when [useCheckpoint] is false or no checkpoint matches.
     */
    public fun replayState(
        initialBlackboard: Map<String, String> = emptyMap(),
        useCheckpoint: Boolean = true,
    ): LoopReducedState {
        newlineVerified = false
        val ledgerExists = fs.exists(ledgerFilePath) && fs.isFile(ledgerFilePath)
        val currentSize = if (ledgerExists) runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(-1L) else 0L

        if (useCheckpoint && ledgerExists && currentSize >= 0L) {
            val cp = loadCheckpoint()
            if (cp != null && cp.runId.isNotEmpty() && cp.ledgerByteOffset > 0L && currentSize >= cp.ledgerByteOffset) {
                if (currentSize == cp.ledgerByteOffset) {
                    initializeSeq(cp.lastSeq)
                    trackedLedgerBytes = currentSize
                    return cp
                }
                if (fs.positionedFiles() != null) {
                    val (tailEntries, _) = readTailEntries(cp.ledgerByteOffset)
                    val machine = LoopStateMachine(initialBlackboard)
                    machine.hydrate(
                        cp,
                        fallbackPlanHash = cp.planHash,
                        nowMs = cp.updatedAtMs,
                        resumeActiveSegment = true,
                    )
                    for (entry in tailEntries) {
                        machine.apply(entry)
                    }
                    val reduced = machine.toReducedState(ledgerByteOffset = currentSize)
                    initializeSeq(reduced.lastSeq)
                    trackedLedgerBytes = currentSize
                    return reduced
                }
            }
        }

        val entries = readEntries()
        val reduced = LoopStateReducer.reduce(entries, initialBlackboard).let {
            if (currentSize >= 0L) it.copy(ledgerByteOffset = currentSize) else it
        }
        initializeSeq(reduced.lastSeq)
        if (currentSize >= 0L) trackedLedgerBytes = currentSize
        return reduced
    }

    public fun handoffFilePath(stepRunId: String): String {
        require(LoopPlanValidator.isSafeId(stepRunId)) { "Invalid or unsafe stepRunId '$stepRunId'" }
        return fs.resolve(handoffsDirPath, "$stepRunId.json")
    }

    public fun stepReportFilePath(stepRunId: String): String {
        require(LoopPlanValidator.isSafeId(stepRunId)) { "Invalid or unsafe stepRunId '$stepRunId'" }
        return fs.resolve(handoffsDirPath, "$stepRunId.report.md")
    }

    /**
     * Atomically persists a bounded Markdown handoff report under `<runDir>/handoffs/<stepRunId>.report.md`
     * so downstream fresh sessions can read the full untruncated analysis/findings on demand.
     */
    public fun saveStepReport(stepRunId: String, markdown: String, maxChars: Int = 512_000): String? {
        if (markdown.isBlank()) return null
        val path = stepReportFilePath(stepRunId)
        val bounded = if (markdown.length > maxChars) {
            markdown.take(maxChars - 32) + "\n\n...(report truncated at $maxChars chars)\n"
        } else {
            markdown
        }
        return runCatching {
            fs.mkdirs(handoffsDirPath)
            fs.writeAtomicText(path, bounded)
            path
        }.getOrNull()
    }

    public fun debugStepJsonPath(stepRunId: String): String {
        require(LoopPlanValidator.isSafeId(stepRunId)) { "Invalid or unsafe stepRunId '$stepRunId'" }
        return fs.resolve(debugDirPath, "step-$stepRunId.json")
    }

    public fun debugStepMarkdownPath(stepRunId: String): String {
        require(LoopPlanValidator.isSafeId(stepRunId)) { "Invalid or unsafe stepRunId '$stepRunId'" }
        return fs.resolve(debugDirPath, "step-$stepRunId.md")
    }

    /**
     * Persists a step session parameter debug snapshot under `<runDir>/debug/` as:
     * - `step-<stepRunId>.json` (pretty-printed machine-readable JSON)
     * - `step-<stepRunId>.md` (human-readable Markdown table + raw multiline prompts)
     * - `sessions.jsonl` (append-only single-line JSONL index across the run)
     */
    public suspend fun saveStepSessionDebug(
        snapshot: LoopStepSessionDebugSnapshot,
    ): LoopStepSessionDebugSnapshot = debugWriteMutex.withLock {
        val jsonPath = debugStepJsonPath(snapshot.stepRunId)
        val mdPath = debugStepMarkdownPath(snapshot.stepRunId)
        val stamped = snapshot.copy(
            dumpFile = jsonPath,
            readableDumpFile = mdPath,
        )
        runCatching {
            fs.mkdirs(debugDirPath)
            val prettyJson = LoopDebugPrettyJson.encodeToString(LoopStepSessionDebugSnapshot.serializer(), stamped) + "\n"
            fs.writeAtomicText(jsonPath, prettyJson)
            val markdown = LoopSessionDebugFormatter.formatMarkdownDump(stamped)
            fs.writeAtomicText(mdPath, markdown)
            val compactLine = PikAiJson.encodeToString(LoopStepSessionDebugSnapshot.serializer(), stamped) + "\n"
            fs.appendText(debugSessionsJsonlPath, compactLine)
        }
        stamped
    }

    public fun readStepSessionDebugSnapshots(): List<LoopStepSessionDebugSnapshot> {
        if (!fs.exists(debugSessionsJsonlPath) || !fs.isFile(debugSessionsJsonlPath)) return emptyList()
        val out = mutableListOf<LoopStepSessionDebugSnapshot>()
        fs.forEachLine(debugSessionsJsonlPath) { line ->
            if (line.isNotBlank()) {
                runCatching {
                    PikAiJson.decodeFromString(LoopStepSessionDebugSnapshot.serializer(), line)
                }.getOrNull()?.let { out += it }
            }
            true
        }
        return out
    }

    private data class CachedRunSummary(
        val fsRef: FileSystem,
        val planStamp: FileStamp?,
        val ledgerStamp: FileStamp?,
        val metaStamp: FileStamp?,
        val summary: LoopRunSummary,
    )

    public companion object {
        private val summaryCacheLock: PikLock = createPikLock()
        private val summaryCache = LinkedHashMap<String, CachedRunSummary>()
        private const val MAX_SUMMARY_CACHE_ENTRIES: Int = 256

        internal fun clearRunSummaryCache() {
            summaryCacheLock.withLock { summaryCache.clear() }
        }

        public fun defaultLoopsRootDir(
            cwd: String,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
            sessionDir: String? = null,
        ): String {
            val resolvedSessionDir = sessionDir ?: SessionManager.defaultSessionDir(cwd = cwd, fs = fs, agentDir = agentDir)
            return fs.resolve(resolvedSessionDir, "loops")
        }

        public fun forRun(
            runId: String,
            cwd: String,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
            sessionDir: String? = null,
            loopsRootDir: String? = null,
        ): LoopLedgerStore {
            require(LoopPlanValidator.isSafeId(runId)) { "Invalid or unsafe runId '$runId'" }
            val root = loopsRootDir ?: defaultLoopsRootDir(cwd = cwd, fs = fs, agentDir = agentDir, sessionDir = sessionDir)
            val resolved = fs.resolve(root, runId)
            val normRoot = fs.normalize(root).replace('\\', '/').trimEnd('/').lowercase()
            val normResolved = fs.normalize(resolved).replace('\\', '/').trimEnd('/').lowercase()
            val rootPrefix = if (normRoot.isEmpty()) "/" else "$normRoot/"
            require(normResolved != normRoot && normResolved.startsWith(rootPrefix)) {
                "Resolved runDir escapes loops root for runId '$runId'"
            }
            return LoopLedgerStore(runDir = resolved, fs = fs)
        }

        public fun listRuns(
            cwd: String,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
            sessionDir: String? = null,
            loopsRootDir: String? = null,
        ): List<LoopRunSummary> {
            val root = loopsRootDir ?: defaultLoopsRootDir(cwd = cwd, fs = fs, agentDir = agentDir, sessionDir = sessionDir)
            if (!fs.exists(root) || !fs.isDirectory(root)) return emptyList()
            val dirs = runCatching { fs.listDir(root) }.getOrDefault(emptyList()).filter { it.isDirectory }
            val positioned = fs.positionedFiles()
            val summaries = ArrayList<LoopRunSummary>(dirs.size)

            for (d in dirs) {
                val store = LoopLedgerStore(d.path, fs)
                val ledgerStamp = positioned?.let { runCatching { it.stamp(store.ledgerFilePath) }.getOrNull() }
                val metaStamp = positioned?.let { runCatching { it.stamp(store.metaFilePath) }.getOrNull() }
                val planStamp = if (positioned != null && metaStamp == null) {
                    runCatching { positioned.stamp(store.planFilePath) }.getOrNull()
                } else {
                    null
                }

                if (positioned != null && (metaStamp != null || planStamp != null)) {
                    val cached = summaryCacheLock.withLock { summaryCache[d.path] }
                    if (cached != null &&
                        cached.fsRef === fs &&
                        cached.ledgerStamp == ledgerStamp &&
                        cached.metaStamp == metaStamp &&
                        (metaStamp != null || cached.planStamp == planStamp)
                    ) {
                        summaries += cached.summary
                        continue
                    }
                }

                val ledgerSize = ledgerStamp?.size ?: if (fs.exists(store.ledgerFilePath) && fs.isFile(store.ledgerFilePath)) {
                    runCatching { fs.fileSize(store.ledgerFilePath) }.getOrDefault(0L)
                } else {
                    0L
                }

                // O(1) cold-process fast path: read tiny meta.json (~250B) directly when present & current
                val meta = if (positioned != null) {
                    if (metaStamp != null) {
                        runCatching {
                            PikAiJson.decodeFromString(LoopRunMeta.serializer(), fs.readText(store.metaFilePath).removePrefix("\uFEFF").trim())
                        }.getOrNull()
                    } else {
                        null
                    }
                } else {
                    store.loadMeta()
                }

                var updatedMetaStamp = metaStamp
                val summary: LoopRunSummary = if (
                    meta != null &&
                    meta.runId.isNotEmpty() &&
                    (meta.ledgerByteOffset == ledgerSize || (ledgerSize == 0L && meta.ledgerByteOffset == 0L))
                ) {
                    LoopRunSummary(
                        runId = meta.runId,
                        planId = meta.planId,
                        planName = meta.planName,
                        goal = meta.goal,
                        status = meta.status,
                        totalSteps = meta.totalSteps,
                        updatedAtMs = meta.updatedAtMs,
                        runDir = d.path,
                    )
                } else {
                    val env = store.loadPlanEnvelope() ?: continue
                    val state = store.replayState(env.plan.initialBlackboard)
                    val computed = LoopRunSummary(
                        runId = env.runId,
                        planId = env.plan.id,
                        planName = env.plan.name,
                        goal = state.goal.ifBlank { env.plan.goal },
                        status = state.status,
                        totalSteps = state.totalSteps,
                        updatedAtMs = state.updatedAtMs.takeIf { it > 0L } ?: env.createdAtMs,
                        runDir = d.path,
                    )
                    // Lazily backfill meta.json ONLY for terminal legacy/crashed runs so active writers are never raced
                    val isTerminal = computed.status == LoopRunStatus.COMPLETED ||
                        computed.status == LoopRunStatus.STOPPED ||
                        computed.status == LoopRunStatus.FAILED
                    if (isTerminal && ledgerSize > 0L) {
                        store.writeMetaSync(
                            LoopRunMeta(
                                runId = computed.runId,
                                planId = computed.planId,
                                planName = computed.planName,
                                goal = computed.goal,
                                status = computed.status,
                                totalSteps = computed.totalSteps,
                                updatedAtMs = computed.updatedAtMs,
                                ledgerByteOffset = ledgerSize,
                            ),
                        )
                        if (positioned != null) {
                            updatedMetaStamp = runCatching { positioned.stamp(store.metaFilePath) }.getOrNull()
                        }
                    }
                    computed
                }

                summaries += summary
                if (positioned != null) {
                    summaryCacheLock.withLock {
                        summaryCache[d.path] = CachedRunSummary(
                            fsRef = fs,
                            planStamp = planStamp,
                            ledgerStamp = ledgerStamp,
                            metaStamp = updatedMetaStamp,
                            summary = summary,
                        )
                        if (summaryCache.size > MAX_SUMMARY_CACHE_ENTRIES) {
                            val firstKey = summaryCache.keys.firstOrNull()
                            if (firstKey != null) summaryCache.remove(firstKey)
                        }
                    }
                }
            }
            return summaries.sortedByDescending { it.updatedAtMs }
        }

        public fun computePlanHash(plan: LoopPlan): String {
            val canonical = PikAiJson.encodeToString(LoopPlan.serializer(), plan)
            return sha256Hex(canonical)
        }

        public fun sha256Hex(text: String): String {
            val digest = sha256PureKotlin(text.encodeToByteArray())
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
    }
}
