package pi.agent.core

import pi.ai.Message

/**
 * Persists new messages in transcript order, outside the runner's state lock. The runner awaits each
 * append before starting further model or tool work and before settling the run. A failed append
 * ends the run with [RunStopReason.InternalError]. Observational events can precede persistence.
 * Synthetic tool results made during cleanup are only published to the live transcript and events.
 * Lifecycle hooks run outside the state lock. A failed start or append skips [finished]; a failed
 * [finished] still produces exactly one RunEnded with InternalError. Terminal commits resist cancellation.
 */
fun interface AgentRunJournal {
    suspend fun append(message: Message)

    /** Called before the first message is persisted. Run IDs are local to this runner. */
    suspend fun started(runId: Long) {}

    /** Called after message persistence and cleanup, before RunEnded, with the queues frozen. */
    suspend fun finished(result: RunResult) {}
}
