package pi.agent.core

import pi.ai.Message

/**
 * Persists new messages in transcript order, outside the runner's state lock. The runner awaits each
 * append before starting further model or tool work and before settling the run. A failed append
 * ends the run with [RunStopReason.InternalError]. Observational events can precede persistence.
 * Synthetic tool results made during cleanup are only published to the live transcript and events.
 */
fun interface AgentRunJournal {
    suspend fun append(message: Message)
}
