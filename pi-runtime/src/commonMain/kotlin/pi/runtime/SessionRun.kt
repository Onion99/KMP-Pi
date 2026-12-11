package pi.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import pi.agent.core.AgentEvent
import pi.agent.core.AgentRun
import pi.agent.core.RunResult
import pi.agent.core.RunStopReason

sealed interface SessionPromptResult {
    data class Accepted(val run: SessionRun) : SessionPromptResult
    data class Busy(val runId: Long) : SessionPromptResult
    data object ScopeClosed : SessionPromptResult
}

sealed interface SessionEvent {
    data class Agent(val event: AgentEvent) : SessionEvent

    /** Recovery compaction attempted after a provider context overflow or recoverable length stop. */
    data class Compaction(val result: CompactionResult, val willRetry: Boolean) : SessionEvent
}

/** The run and its automatic work have finished. */
data class SessionSettled(val result: RunResult) : SessionEvent {
    val aborted: Boolean get() = result.reason == RunStopReason.Cancelled
}

class SessionRun internal constructor(
    val id: Long,
    /** The automatic check completed before the agent run was admitted, when enabled. */
    val compaction: CompactionResult?,
    val events: Flow<SessionEvent>,
    private val settlement: suspend () -> SessionSettled,
    private val recoveryCompactionProvider: () -> CompactionResult? = { null },
) {
    internal constructor(run: AgentRun, compaction: CompactionResult?) : this(
        id = run.id,
        compaction = compaction,
        events = flow {
            run.events.collect { emit(SessionEvent.Agent(it)) }
            emit(SessionSettled(run.awaitResult()))
        },
        settlement = { SessionSettled(run.awaitResult()) },
    )

    /** The recovery compaction attempted after an overflow or recoverable length stop, if any. */
    val recoveryCompaction: CompactionResult? get() = recoveryCompactionProvider()

    /** Waits for settlement independently of event consumption, subject to ordered backpressure. */
    suspend fun awaitSettled(): SessionSettled = settlement()
}
