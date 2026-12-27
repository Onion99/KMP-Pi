package dev.pi.coding.loop

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.sha256PureKotlin
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.session.SessionManager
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
    @SerialName("run_status_changed")
    public data class RunStatusChanged(
        override val seq: Long,
        override val timestampMs: Long,
        val status: LoopRunStatus,
        val reason: String? = null,
    ) : LoopLedgerEntry
}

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
    val branchDecisionsByNodePath: Map<String, String> = emptyMap(),
    val inFlightSteps: Map<String, InFlightStepRecord> = emptyMap(),
    val lastSessionFileByTrack: Map<String, String> = emptyMap(),
    val lastSessionFileByTrackRole: Map<String, String> = emptyMap(),
    val stepCountBySessionFile: Map<String, Int> = emptyMap(),
    val lastOutcomeByStepId: Map<String, StepOutcome> = emptyMap(),
    val lastOutcomeByTrack: Map<String, StepOutcome> = emptyMap(),
    val lastOutcomeByTrackAndStep: Map<String, StepOutcome> = emptyMap(),
    val lastHandoffByTrack: Map<String, HandoffPacket> = emptyMap(),
    val trackWorkspaces: Map<String, TrackWorkspaceRecord> = emptyMap(),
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
)

/**
 * Pure deterministic reducer reconstructing full loop runtime state from [LoopLedgerEntry] records.
 */
public object LoopStateReducer {
    private const val MAX_RECENT_STEPS: Int = 50

    public fun reduce(
        entries: List<LoopLedgerEntry>,
        initialBlackboard: Map<String, String> = emptyMap(),
    ): LoopReducedState {
        var runId = ""
        var planHash = ""
        var goal = ""
        var baseCwd = ""
        var baseCommitSha: String? = null
        var lastSeq = 0L
        var startedAtMs = 0L
        var updatedAtMs = 0L
        var status = LoopRunStatus.PENDING
        var statusReason: String? = null
        var totalSteps = 0
        var totalTokens = 0L
        var totalCostUsd = 0.0
        var lastMailSeq = 0L
        var activeSegmentStartMs: Long? = null
        var lastActiveEventMs = 0L
        var accumulatedActiveMs = 0L

        val completedNodePaths = LinkedHashSet<String>()
        val completedOutcomesByNodePath = LinkedHashMap<String, StepOutcome>()
        val branchDecisionsByNodePath = LinkedHashMap<String, String>()
        val inFlight = LinkedHashMap<String, InFlightStepRecord>()
        val lastSessionByTrack = LinkedHashMap<String, String>()
        val lastSessionByTrackRole = LinkedHashMap<String, String>()
        val stepCountBySessionFile = LinkedHashMap<String, Int>()
        val lastOutcomeByStep = LinkedHashMap<String, StepOutcome>()
        val lastOutcomeByTrack = LinkedHashMap<String, StepOutcome>()
        val lastOutcomeByTrackAndStep = LinkedHashMap<String, StepOutcome>()
        val lastHandoffByTrack = LinkedHashMap<String, HandoffPacket>()
        val workspaces = LinkedHashMap<String, TrackWorkspaceRecord>()
        val trackSnapshots = LinkedHashMap<String, TrackSnapshot>()
        val lastFingerprintByTrack = LinkedHashMap<String, String>()
        val noProgressStreakByTrack = LinkedHashMap<String, Int>()
        val consecutiveFailuresByTrack = LinkedHashMap<String, Int>()
        val blackboard = LinkedHashMap<String, BlackboardEntry>()
        val mailQueues = LinkedHashMap<String, MutableList<MailboxMessage>>()
        val closedMailboxes = LinkedHashSet<String>()
        val directives = LinkedHashMap<String, LoopDirective>()
        val recent = ArrayDeque<StepExecutionRecord>()

        for ((k, v) in initialBlackboard) {
            blackboard[k] = BlackboardEntry(
                key = k,
                value = v,
                version = 1L,
                updatedByTrack = "init",
                updatedByRole = "init",
                updatedAtMs = 0L,
            )
        }

        for (entry in entries) {
            if (entry.seq > lastSeq) lastSeq = entry.seq
            if (entry.timestampMs > updatedAtMs) updatedAtMs = entry.timestampMs
            if (activeSegmentStartMs != null && entry.timestampMs > lastActiveEventMs) {
                lastActiveEventMs = entry.timestampMs
            }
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
                    workspaces[entry.trackId] = TrackWorkspaceRecord(
                        trackId = entry.trackId,
                        effectiveCwd = entry.effectiveCwd,
                        worktreeBranch = entry.worktreeBranch,
                        isWorktree = entry.isWorktree,
                        baseCommitSha = entry.baseCommitSha,
                    )
                    val prevSnap = trackSnapshots[entry.trackId] ?: TrackSnapshot(entry.trackId, entry.trackId)
                    trackSnapshots[entry.trackId] = prevSnap.copy(
                        effectiveCwd = entry.effectiveCwd,
                        worktreeBranch = entry.worktreeBranch,
                    )
                }
                is LoopLedgerEntry.BranchSelected -> {
                    branchDecisionsByNodePath[entry.nodePath] = entry.selectedKey
                }
                is LoopLedgerEntry.StepStarted -> {
                    inFlight[entry.stepRunId] = InFlightStepRecord(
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
                        effectiveCwd = workspaces[entry.trackId]?.effectiveCwd,
                        worktreeBranch = workspaces[entry.trackId]?.worktreeBranch,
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
                    inFlight.remove(entry.stepRunId)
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
                        effectiveCwd = workspaces[entry.trackId]?.effectiveCwd,
                        worktreeBranch = workspaces[entry.trackId]?.worktreeBranch,
                    )
                    trackSnapshots[entry.trackId] = prevSnap.copy(
                        totalTokens = prevSnap.totalTokens + dTok,
                        totalCostUsd = prevSnap.totalCostUsd + dCost,
                    )
                }
                is LoopLedgerEntry.StepCompleted -> {
                    val startedRec = inFlight.remove(entry.stepRunId)
                    if (entry.countsAsCompleted) {
                        completedNodePaths += entry.nodePath
                        completedOutcomesByNodePath[entry.nodePath] = entry.outcome
                    }
                    val dTok = entry.deltaTokens.coerceAtLeast(0L)
                    val dCost = entry.deltaCostUsd.coerceAtLeast(0.0)
                    totalSteps++
                    totalTokens += dTok
                    totalCostUsd += dCost
                    lastOutcomeByStep[entry.stepId] = entry.outcome
                    lastOutcomeByTrack[entry.trackId] = entry.outcome
                    lastOutcomeByTrackAndStep["${entry.trackId}::${entry.stepId}"] = entry.outcome
                    if (!entry.sessionFile.isNullOrBlank()) {
                        lastSessionByTrack[entry.trackId] = entry.sessionFile
                        lastSessionByTrackRole["${entry.trackId}::${entry.roleId}"] = entry.sessionFile
                        if (entry.countsAsCompleted) {
                            stepCountBySessionFile[entry.sessionFile] = (stepCountBySessionFile[entry.sessionFile] ?: 0) + 1
                        }
                    }
                    lastHandoffByTrack[entry.trackId] = HandoffPacket(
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
                    )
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
                        effectiveCwd = workspaces[entry.trackId]?.effectiveCwd,
                        worktreeBranch = workspaces[entry.trackId]?.worktreeBranch,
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
                    // Two-phase mailbox ack: remove acked mail IDs only upon StepCompleted commit
                    if (entry.ackedMailIds.isNotEmpty()) {
                        val ackSet = entry.ackedMailIds.toHashSet()
                        for (q in mailQueues.values) {
                            q.removeAll { it.id in ackSet }
                        }
                    }
                    // Commit blackboard writes
                    for ((bk, bv) in entry.blackboardWrites) {
                        val prevVer = blackboard[bk]?.version ?: 0L
                        blackboard[bk] = BlackboardEntry(
                            key = bk,
                            value = bv,
                            version = prevVer + 1L,
                            updatedByTrack = entry.trackId,
                            updatedByRole = entry.roleId,
                            updatedAtMs = entry.timestampMs,
                        )
                    }
                    // Commit outgoing mails atomically with StepCompleted
                    for (mail in entry.outgoingMails) {
                        if (mail.seq > lastMailSeq) lastMailSeq = mail.seq
                        mailQueues.getOrPut(mail.channel) { mutableListOf() }.add(mail)
                    }
                    recent.addLast(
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
                    while (recent.size > MAX_RECENT_STEPS) recent.removeFirst()
                }
                is LoopLedgerEntry.BlackboardWritten -> {
                    val prevVer = blackboard[entry.key]?.version ?: 0L
                    blackboard[entry.key] = BlackboardEntry(
                        key = entry.key,
                        value = entry.value,
                        version = prevVer + 1L,
                        updatedByTrack = entry.trackId,
                        updatedByRole = entry.roleId,
                        updatedAtMs = entry.timestampMs,
                    )
                }
                is LoopLedgerEntry.DirectiveEnqueued -> {
                    directives[entry.directive.id] = entry.directive
                }
                is LoopLedgerEntry.DirectiveConsumed -> {
                    directives.remove(entry.directiveId)
                }
                is LoopLedgerEntry.MailboxClosed -> {
                    closedMailboxes += entry.channel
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
                        accumulatedActiveMs += (entry.timestampMs - activeSegmentStartMs).coerceAtLeast(0L)
                        activeSegmentStartMs = null
                    }
                }
            }
        }
        if (activeSegmentStartMs != null) {
            accumulatedActiveMs += (lastActiveEventMs - activeSegmentStartMs).coerceAtLeast(0L)
        }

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
            completedNodePaths = completedNodePaths,
            completedOutcomesByNodePath = completedOutcomesByNodePath,
            branchDecisionsByNodePath = branchDecisionsByNodePath,
            inFlightSteps = inFlight,
            lastSessionFileByTrack = lastSessionByTrack,
            lastSessionFileByTrackRole = lastSessionByTrackRole,
            stepCountBySessionFile = stepCountBySessionFile,
            lastOutcomeByStepId = lastOutcomeByStep,
            lastOutcomeByTrack = lastOutcomeByTrack,
            lastOutcomeByTrackAndStep = lastOutcomeByTrackAndStep,
            lastHandoffByTrack = lastHandoffByTrack,
            trackWorkspaces = workspaces,
            trackSnapshots = trackSnapshots,
            lastFingerprintByTrack = lastFingerprintByTrack,
            noProgressStreakByTrack = noProgressStreakByTrack,
            consecutiveFailuresByTrack = consecutiveFailuresByTrack,
            blackboard = blackboard,
            unackedMailByChannel = mailQueues.mapValues { it.value.toList() },
            closedMailboxes = closedMailboxes,
            pendingDirectives = directives.values.toList(),
            recentSteps = recent.toList(),
            lastMailSeq = lastMailSeq,
            accumulatedActiveMs = accumulatedActiveMs,
        )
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
    private var nextSeq: Long = 1L

    public val planFilePath: String = fs.resolve(runDir, "plan.json")
    public val ledgerFilePath: String = fs.resolve(runDir, "ledger.jsonl")
    public val checkpointFilePath: String = fs.resolve(runDir, "checkpoint.json")
    public val handoffsDirPath: String = fs.resolve(runDir, "handoffs")

    public fun initializeSeq(lastSeq: Long) {
        nextSeq = (lastSeq + 1L).coerceAtLeast(1L)
    }

    public suspend fun savePlanEnvelope(envelope: PersistedPlanEnvelope) {
        writeMutex.withLock {
            fs.mkdirs(runDir)
            fs.mkdirs(handoffsDirPath)
            val json = PiAiJson.encodeToString(PersistedPlanEnvelope.serializer(), envelope)
            fs.writeAtomicText(planFilePath, json + "\n")
        }
    }

    public fun loadPlanEnvelope(): PersistedPlanEnvelope? {
        if (!fs.exists(planFilePath) || !fs.isFile(planFilePath)) return null
        val text = runCatching { fs.readText(planFilePath).removePrefix("\uFEFF").trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { PiAiJson.decodeFromString(PersistedPlanEnvelope.serializer(), text) }.getOrNull()
    }

    public suspend fun append(factory: (seq: Long, nowMs: Long) -> LoopLedgerEntry): LoopLedgerEntry =
        writeMutex.withLock {
            fs.mkdirs(runDir)
            if (fs.exists(ledgerFilePath) && fs.isFile(ledgerFilePath)) {
                val existingSize = runCatching { fs.fileSize(ledgerFilePath) }.getOrDefault(0L)
                if (existingSize > 0L) {
                    val existing = runCatching { fs.readBytes(ledgerFilePath) }.getOrNull()
                    if (existing != null && existing.isNotEmpty() && existing.last() != '\n'.code.toByte()) {
                        fs.appendText(ledgerFilePath, "\n")
                    }
                }
            }
            val entry = factory(nextSeq++, currentTimeMillis())
            val line = PiAiJson.encodeToString(LoopLedgerEntry.serializer(), entry) + "\n"
            fs.appendText(ledgerFilePath, line)
            entry
        }

    public suspend fun saveCheckpoint(state: LoopReducedState) {
        writeMutex.withLock {
            fs.mkdirs(runDir)
            val json = PiAiJson.encodeToString(LoopReducedState.serializer(), state) + "\n"
            fs.writeAtomicText(checkpointFilePath, json)
        }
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
                    PiAiJson.decodeFromString(LoopLedgerEntry.serializer(), line)
                }.getOrNull()
                if (parsed != null) {
                    out += parsed
                }
            }
            true
        }
        return out
    }

    /**
     * Atomically rewrites `ledger.jsonl` with only valid parsed entries to clean any truncated crash tail.
     */
    public suspend fun compactCorruptLines(): Int = writeMutex.withLock {
        if (!fs.exists(ledgerFilePath) || !fs.isFile(ledgerFilePath)) return@withLock 0
        var totalNonBlank = 0
        val valid = mutableListOf<String>()
        fs.forEachLine(ledgerFilePath) { line ->
            if (line.isNotBlank()) {
                totalNonBlank++
                val parsed = runCatching {
                    PiAiJson.decodeFromString(LoopLedgerEntry.serializer(), line)
                }.getOrNull()
                if (parsed != null) valid += line
            }
            true
        }
        val dropped = totalNonBlank - valid.size
        if (dropped > 0) {
            val content = if (valid.isEmpty()) "" else valid.joinToString("\n") + "\n"
            fs.writeAtomicText(ledgerFilePath, content)
        }
        dropped
    }

    public fun replayState(initialBlackboard: Map<String, String> = emptyMap()): LoopReducedState {
        val entries = readEntries()
        val reduced = LoopStateReducer.reduce(entries, initialBlackboard)
        initializeSeq(reduced.lastSeq)
        return reduced
    }

    public fun handoffFilePath(stepRunId: String): String =
        fs.resolve(handoffsDirPath, "$stepRunId.json")

    public companion object {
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
            val root = loopsRootDir ?: defaultLoopsRootDir(cwd = cwd, fs = fs, agentDir = agentDir, sessionDir = sessionDir)
            return LoopLedgerStore(runDir = fs.resolve(root, runId), fs = fs)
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
            val summaries = mutableListOf<LoopRunSummary>()
            for (d in dirs) {
                val store = LoopLedgerStore(d.path, fs)
                val env = store.loadPlanEnvelope() ?: continue
                val state = store.replayState(env.plan.initialBlackboard)
                summaries += LoopRunSummary(
                    runId = env.runId,
                    planId = env.plan.id,
                    planName = env.plan.name,
                    goal = state.goal.ifBlank { env.plan.goal },
                    status = state.status,
                    totalSteps = state.totalSteps,
                    updatedAtMs = state.updatedAtMs.takeIf { it > 0L } ?: env.createdAtMs,
                    runDir = d.path,
                )
            }
            return summaries.sortedByDescending { it.updatedAtMs }
        }

        public fun computePlanHash(plan: LoopPlan): String {
            val canonical = PiAiJson.encodeToString(LoopPlan.serializer(), plan)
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
