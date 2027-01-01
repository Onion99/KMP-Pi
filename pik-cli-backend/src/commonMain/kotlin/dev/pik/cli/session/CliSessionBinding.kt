package dev.pik.cli.session

import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import kotlinx.serialization.Serializable

public const val CLI_SESSION_BINDING_CUSTOM_TYPE: String = "pik.cli.binding"

@Serializable
public data class CliSessionBinding(
    val providerId: String,
    val protocol: String,
    val remoteSessionId: String,
    val lastTurnId: String? = null,
    val syncedLeafEntryId: String,
    val cwd: String,
    val modelId: String,
)

/**
 * Decoupled view over Pi's v3 JSONL `SessionManager` tree used by [planCliSessionSync] and [CliTurnRunner].
 */
public interface CliSessionBindingStore {
    public fun currentLeafId(): String?

    /** Walks the active branch from leaf to root and returns the latest binding for [providerId]. */
    public fun findLatestBindingOnBranch(providerId: String): CliSessionBinding?

    /**
     * Returns messages appended after [entryId] along the current branch, an empty list if [entryId]
     * has no subsequent message entries, or `null` if [entryId] is not on the current branch.
     */
    public fun messagesSinceEntry(entryId: String): List<AgentMessage>?

    /**
     * Returns true if any message after [entryId] on the current branch came from a different provider
     * or represents a compaction/branch-summary boundary.
     */
    public fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean

    /**
     * Returns true if another branch in the session tree already recorded a newer binding for the same
     * [remoteSessionId] beyond [bindingSyncedLeafEntryId] (e.g. after `/tree` jumped back to an ancestor).
     */
    public fun isRemoteSessionSupersededElsewhere(
        remoteSessionId: String,
        bindingSyncedLeafEntryId: String,
    ): Boolean

    /** Returns the active branch's effective messages (respecting compaction/branch summaries) for handoff. */
    public fun getBranchContextMessages(): List<AgentMessage>

    /**
     * Bounded handoff variant returning `(tailMessages, omittedPriorMessages)` tailored for
     * [CliHandoffBuilder.buildHandoffPrefix] with [maxChars], avoiding eager JSON decoding of
     * thousands of historical entries beyond the handoff character budget.
     */
    public fun getBranchContextMessagesForHandoff(maxChars: Int = 24_000): Pair<List<AgentMessage>, Int> =
        getBranchContextMessages() to 0

    /** Persists a new [CliSessionBinding] custom entry on the active branch. */
    public fun appendBinding(binding: CliSessionBinding)

    /**
     * Optional O(1) indexed fast path for [planCliSessionSync]. Returning `null` falls back to the
     * generic multi-method scan.
     */
    public fun planSyncFast(
        providerId: String,
        cwd: String,
        capabilities: RuntimeCapabilities,
        maxHandoffChars: Int = 24_000,
    ): CliSyncPlan? = null
}

public sealed interface CliSyncPlan {
    /** Path A: exact leaf match and session not diverged elsewhere; resume remote session directly. */
    public data class ExactResume(val binding: CliSessionBinding) : CliSyncPlan

    /** Path A2: same backend with local non-cross-model delta (e.g. `!bash`); resume + prepend compact delta. */
    public data class DeltaResume(
        val binding: CliSessionBinding,
        val deltaMessages: List<AgentMessage>,
    ) : CliSyncPlan

    /** Path B: branch jumped back to an ancestor turn whose thread moved ahead elsewhere; native fork. */
    public data class NativeFork(val binding: CliSessionBinding) : CliSyncPlan

    /** Path C: cold start new remote session and inject bounded `<pik_session_handoff>` if prior history exists. */
    public data class ColdStart(
        val handoffMessages: List<AgentMessage>,
        val omittedPriorMessages: Int = 0,
        val preformattedPrefix: String? = null,
        val preformattedMaxChars: Int = 0,
    ) : CliSyncPlan
}

/**
 * Deterministic 5-path session synchronization planner (Paths A, A2, B, C; Path D runs on expired retry).
 */
public fun planCliSessionSync(
    providerId: String,
    cwd: String,
    store: CliSessionBindingStore,
    capabilities: RuntimeCapabilities,
    maxHandoffChars: Int = 24_000,
): CliSyncPlan {
    store.planSyncFast(providerId, cwd, capabilities, maxHandoffChars)?.let { return it }

    fun coldStart(): CliSyncPlan.ColdStart {
        val (msgs, omitted) = store.getBranchContextMessagesForHandoff(maxHandoffChars)
        return CliSyncPlan.ColdStart(msgs, omittedPriorMessages = omitted)
    }

    val latest = store.findLatestBindingOnBranch(providerId)
        ?: return coldStart()

    if (latest.cwd != cwd || latest.remoteSessionId.isBlank()) {
        return coldStart()
    }

    val delta = store.messagesSinceEntry(latest.syncedLeafEntryId)
        ?: return coldStart()

    val supersededElsewhere = store.isRemoteSessionSupersededElsewhere(
        remoteSessionId = latest.remoteSessionId,
        bindingSyncedLeafEntryId = latest.syncedLeafEntryId,
    )

    if (supersededElsewhere) {
        val canExactFork = capabilities.supportsSessionFork &&
            (!capabilities.supportsTurnLevelFork || !latest.lastTurnId.isNullOrBlank()) &&
            delta.isEmpty()
        return if (canExactFork) {
            CliSyncPlan.NativeFork(latest)
        } else {
            coldStart()
        }
    }

    if (delta.isEmpty()) {
        return if (capabilities.supportsSessionResume) {
            CliSyncPlan.ExactResume(latest)
        } else {
            coldStart()
        }
    }

    val crossOrBoundary = store.hasCrossBackendOrBoundarySince(latest.syncedLeafEntryId, providerId)
    if (!crossOrBoundary && capabilities.supportsSessionResume && delta.size <= 16) {
        return CliSyncPlan.DeltaResume(latest, delta)
    }

    return coldStart()
}
