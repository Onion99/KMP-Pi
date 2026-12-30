package dev.pik.coding.loop

import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliPermissionPolicy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val CURRENT_LOOP_PLAN_VERSION: Int = 1

@Serializable
public data class RoleSpec(
    val id: String,
    val description: String = "",
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val modelSpec: String? = null,
    val provider: String? = null,
    val cliBackend: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val toolNames: List<String>? = null,
    val noTools: Boolean = false,
    val enableMcp: Boolean? = null,
    val cliPermission: CliPermissionPolicy? = null,
    val readOnly: Boolean = false,
)

@Serializable
public sealed interface SessionPolicy {
    /** Always start a fresh SessionManager for every step execution (Ralph Loop default). */
    @Serializable
    @SerialName("fresh")
    public data object Fresh : SessionPolicy

    /**
     * Reuse the role's active session within the same track until [maxStepsPerSession]
     * or [maxContextRatio] triggers a clean rollover to a new session.
     */
    @Serializable
    @SerialName("reuse_role")
    public data class ReuseRole(
        val maxStepsPerSession: Int? = null,
        val maxContextRatio: Double? = 0.75,
    ) : SessionPolicy
}

@Serializable
public enum class WorktreeMergePolicy {
    KEEP_BRANCHES,
    EXPORT_PATCH_TO_BLACKBOARD,
    FAST_FORWARD_IF_CLEAN,
}

@Serializable
public sealed interface WorkspaceBinding {
    @Serializable
    @SerialName("shared")
    public data object SharedCwd : WorkspaceBinding

    @Serializable
    @SerialName("read_only")
    public data object ReadOnlyCwd : WorkspaceBinding

    @Serializable
    @SerialName("custom")
    public data class CustomCwd(
        val path: String,
        val readOnly: Boolean = false,
    ) : WorkspaceBinding

    @Serializable
    @SerialName("git_worktree")
    public data class GitWorktree(
        val baseRef: String = "HEAD",
        val branchPrefix: String = "pik-loop",
        val commitEachStep: Boolean = false,
        val mergePolicy: WorktreeMergePolicy = WorktreeMergePolicy.KEEP_BRANCHES,
        val cleanupOnSuccess: Boolean = false,
    ) : WorkspaceBinding

    /**
     * Dynamically binds this track (typically read-only) to the effective workspace directory
     * of [targetTrackId] (such as its git worktree), solving cross-worktree visibility.
     */
    @Serializable
    @SerialName("follow_track")
    public data class FollowTrack(
        val targetTrackId: String,
        val readOnly: Boolean = true,
    ) : WorkspaceBinding
}

@Serializable
public enum class ParallelWorkspacePolicy {
    SHARED_IF_SINGLE_WRITER,
    GIT_WORKTREE_PER_TRACK,
    SERIALIZE_WORKSPACE_LOCK,
}

@Serializable
public enum class JoinPolicy {
    WAIT_ALL,
    FIRST_COMPLETE_CANCEL_OTHERS,
    FAIL_FAST,
}

@Serializable
public sealed interface TriggerPolicy {
    @Serializable
    @SerialName("immediate")
    public data object Immediate : TriggerPolicy

    @Serializable
    @SerialName("cooldown")
    public data class Cooldown(val delayMs: Long) : TriggerPolicy

    @Serializable
    @SerialName("interval")
    public data class Interval(val intervalMs: Long) : TriggerPolicy

    /**
     * Event-driven wake-up when at least one unacknowledged message arrives on [channel].
     * When [channel] is closed and empty, the enclosing [LoopNode.Repeat] exits cleanly.
     */
    @Serializable
    @SerialName("on_mailbox")
    public data class OnMailbox(
        val channel: String,
        val runFirstImmediately: Boolean = false,
        val idleTimeoutMs: Long? = null,
    ) : TriggerPolicy
}

@Serializable
public sealed interface StopCondition {
    @Serializable
    @SerialName("never")
    public data object Never : StopCondition

    @Serializable
    @SerialName("verdict_equals")
    public data class VerdictEquals(
        val verdict: String,
        val fromStepId: String? = null,
    ) : StopCondition

    @Serializable
    @SerialName("verdict_in")
    public data class VerdictIn(
        val verdicts: List<String>,
        val fromStepId: String? = null,
    ) : StopCondition

    @Serializable
    @SerialName("blackboard_equals")
    public data class BlackboardEquals(
        val key: String,
        val expected: String,
    ) : StopCondition

    @Serializable
    @SerialName("command_exit_zero")
    public data class CommandExitZero(
        val command: String,
        val timeoutMs: Long = 120_000L,
    ) : StopCondition

    @Serializable
    @SerialName("all_of")
    public data class AllOf(val conditions: List<StopCondition>) : StopCondition

    @Serializable
    @SerialName("any_of")
    public data class AnyOf(val conditions: List<StopCondition>) : StopCondition

    @Serializable
    @SerialName("not")
    public data class Not(val condition: StopCondition) : StopCondition
}

@Serializable
public sealed interface BranchSelector {
    @Serializable
    @SerialName("last_verdict")
    public data class LastVerdict(val stepId: String? = null) : BranchSelector

    @Serializable
    @SerialName("blackboard")
    public data class BlackboardKey(val key: String) : BranchSelector

    @Serializable
    @SerialName("last_verifier_passed")
    public data class LastVerifierPassed(val stepId: String? = null) : BranchSelector
}

@Serializable
public data class StepVerifierSpec(
    val command: String,
    val timeoutMs: Long = 120_000L,
    val maxOutputChars: Int = 8_000,
    val runOnlyOnVerdicts: List<String> = emptyList(),
)

@Serializable
public enum class StepErrorPolicy {
    RETRY_THEN_PAUSE,
    RETRY_THEN_ABORT,
    SKIP_AND_CONTINUE,
    PAUSE_IMMEDIATELY,
}

@Serializable
public enum class StagnationAction {
    PAUSE,
    STOP_TRACK,
    STOP_RUN,
    CONTINUE,
}

@Serializable
public enum class UnattendedApprovalPolicy {
    FAIL_CLOSED,
    PAUSE_FOR_USER,
    AUTO_APPROVE,
}

@Serializable
public data class LoopGuardrails(
    val maxIterations: Int = 20,
    val maxTotalSteps: Int = 100,
    val maxTotalTokens: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxWallClockMs: Long? = null,
    val stepTimeoutMs: Long = 3600_000L,
    val maxConsecutiveFailures: Int = 3,
    val errorBackoffBaseMs: Long = 2_000L,
    val errorBackoffMaxMs: Long = 60_000L,
    val noProgressLimit: Int = 3,
    val onStagnation: StagnationAction = StagnationAction.PAUSE,
    val unattendedApproval: UnattendedApprovalPolicy = UnattendedApprovalPolicy.FAIL_CLOSED,
)

@Serializable
public data class ParallelBranch(
    val trackId: String,
    val label: String = trackId,
    val node: LoopNode,
    val workspace: WorkspaceBinding? = null,
)

@Serializable
public sealed interface LoopNode {
    public val id: String

    @Serializable
    @SerialName("step")
    public data class Step(
        override val id: String,
        val roleId: String,
        val promptTemplate: String = "",
        val sessionPolicy: SessionPolicy = SessionPolicy.Fresh,
        val readSlots: List<String> = emptyList(),
        val writeSlot: String? = null,
        val consumeMailbox: String? = null,
        val publishToMailbox: String? = null,
        val verifier: StepVerifierSpec? = null,
        val requireHumanApproval: Boolean = false,
        val stepTimeoutMs: Long? = null,
        val onError: StepErrorPolicy = StepErrorPolicy.RETRY_THEN_PAUSE,
        val maxStepRetries: Int = 1,
    ) : LoopNode

    @Serializable
    @SerialName("sequence")
    public data class Sequence(
        override val id: String,
        val steps: List<LoopNode>,
        val stopOnVerdicts: List<String> = emptyList(),
    ) : LoopNode

    @Serializable
    @SerialName("repeat")
    public data class Repeat(
        override val id: String,
        val body: LoopNode,
        val trigger: TriggerPolicy = TriggerPolicy.Immediate,
        val stopWhen: StopCondition = StopCondition.Never,
        val guardrails: LoopGuardrails? = null,
        val emitOnExitSlot: String? = null,
        val emitOnExitValue: String? = null,
        val closeMailboxesOnExit: List<String> = emptyList(),
    ) : LoopNode

    @Serializable
    @SerialName("parallel")
    public data class Parallel(
        override val id: String,
        val branches: List<ParallelBranch>,
        val join: JoinPolicy = JoinPolicy.WAIT_ALL,
        val workspacePolicy: ParallelWorkspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
    ) : LoopNode

    @Serializable
    @SerialName("branch")
    public data class Branch(
        override val id: String,
        val selector: BranchSelector,
        val cases: Map<String, LoopNode>,
        val otherwise: LoopNode? = null,
    ) : LoopNode
}

@Serializable
public data class LoopPlan(
    val version: Int = CURRENT_LOOP_PLAN_VERSION,
    val id: String,
    val name: String = id,
    val description: String = "",
    val goal: String = "",
    val roles: Map<String, RoleSpec>,
    val root: LoopNode,
    val guardrails: LoopGuardrails = LoopGuardrails(),
    val initialBlackboard: Map<String, String> = emptyMap(),
    val sourcePath: String? = null,
)

@Serializable
public data class MailboxMessage(
    val id: String,
    val seq: Long,
    val channel: String,
    val fromTrackId: String,
    val fromRoleId: String,
    val fromStepId: String,
    val body: String,
    val timestampMs: Long,
    val verdict: String? = null,
    val reportFile: String? = null,
    val gitBaseHead: String? = null,
    val gitHead: String? = null,
    val changedFiles: List<String> = emptyList(),
)

@Serializable
public data class BlackboardEntry(
    val key: String,
    val value: String,
    val version: Long,
    val updatedByTrack: String,
    val updatedByRole: String,
    val updatedAtMs: Long,
    val reportFile: String? = null,
)

@Serializable
public data class OutgoingMail(
    val channel: String,
    val body: String,
)

@Serializable
public data class StepOutcome(
    val verdict: String = "CONTINUE",
    val summary: String = "",
    val done: Boolean = false,
    val nextFocus: String? = null,
    val source: String = "fallback",
    val failed: Boolean = false,
    val errorMessage: String? = null,
    val verifierPassed: Boolean? = null,
    val verifierOutput: String? = null,
    val blackboardWrites: Map<String, String> = emptyMap(),
    val outgoingMails: List<OutgoingMail> = emptyList(),
    val reportFile: String? = null,
)

@Serializable
public data class HandoffPacket(
    val stepRunId: String,
    val trackId: String,
    val stepId: String,
    val roleId: String,
    val iteration: Int,
    val verdict: String,
    val summary: String,
    val nextFocus: String? = null,
    val verifierPassed: Boolean? = null,
    val verifierOutput: String? = null,
    val sessionFile: String? = null,
    val timestampMs: Long,
    val reportFile: String? = null,
    val worktreeBranch: String? = null,
    val seq: Long = 0L,
    val nodePath: String? = null,
) {
    /**
     * Strict causal ordering between handoffs using monotonic ledger [seq] when available
     * (falling back to wall-clock [timestampMs] only for legacy packets with `seq == 0L`).
     */
    public fun isStrictlyNewerThan(other: HandoffPacket?): Boolean {
        if (other == null) return true
        return if (seq > 0L && other.seq > 0L) {
            seq > other.seq
        } else if (seq > 0L != other.seq > 0L) {
            if (timestampMs != other.timestampMs) timestampMs > other.timestampMs else seq > other.seq
        } else {
            timestampMs > other.timestampMs
        }
    }
}

@Serializable
public enum class LoopRunStatus {
    PENDING,
    RUNNING,
    PAUSED,
    PAUSED_CONFLICT,
    COMPLETED,
    STOPPED,
    FAILED,
}

@Serializable
public enum class TrackRunStatus {
    IDLE,
    WAITING,
    RUNNING,
    PAUSED,
    COMPLETED,
    STOPPED,
    FAILED,
}

@Serializable
public data class StepExecutionRecord(
    val stepRunId: String,
    val trackId: String,
    val nodePath: String,
    val stepId: String,
    val roleId: String,
    val iteration: Int,
    val verdict: String,
    val summary: String,
    val failed: Boolean,
    val verifierPassed: Boolean? = null,
    val sessionFile: String? = null,
    val deltaTokens: Long = 0L,
    val deltaCostUsd: Double = 0.0,
    val startedAtMs: Long,
    val finishedAtMs: Long,
)

@Serializable
public data class TrackSnapshot(
    val trackId: String,
    val label: String,
    val status: TrackRunStatus = TrackRunStatus.IDLE,
    val activeRoleId: String? = null,
    val activeStepId: String? = null,
    val activeNodePath: String? = null,
    val iteration: Int = 0,
    val completedSteps: Int = 0,
    val consecutiveFailures: Int = 0,
    val noProgressStreak: Int = 0,
    val effectiveCwd: String? = null,
    val worktreeBranch: String? = null,
    val lastVerdict: String? = null,
    val lastSummary: String? = null,
    val totalTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val statusMessage: String? = null,
)

@Serializable
public data class LoopRunSnapshot(
    val runId: String,
    val planId: String,
    val planName: String,
    val goal: String,
    val status: LoopRunStatus = LoopRunStatus.PENDING,
    val statusReason: String? = null,
    val startedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val totalSteps: Int = 0,
    val totalTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val tracks: Map<String, TrackSnapshot> = emptyMap(),
    val blackboard: Map<String, BlackboardEntry> = emptyMap(),
    val mailboxDepths: Map<String, Int> = emptyMap(),
    val recentSteps: List<StepExecutionRecord> = emptyList(),
)

@Serializable
public enum class DirectiveMode {
    STEER_NOW,
    NEXT_STEP_NOTE,
}

@Serializable
public data class LoopDirective(
    val id: String,
    val trackId: String? = null,
    val text: String,
    val mode: DirectiveMode = DirectiveMode.NEXT_STEP_NOTE,
    val timestampMs: Long,
)
