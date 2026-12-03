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
}

/** The run and its automatic work have finished. */
data class SessionSettled(val result: RunResult) : SessionEvent {
    val aborted: Boolean get() = result.reason == RunStopReason.Cancelled
}

class SessionRun internal constructor(
    private val run: AgentRun,
    /** The automatic check completed before the agent run was admitted, when enabled. */
    val compaction: CompactionResult?,
) {
    val id: Long get() = run.id

    /** Delivers the agent events and then one SessionSettled. Ordered mode accepts one collector. */
    val events: Flow<SessionEvent> = flow {
        run.events.collect { emit(SessionEvent.Agent(it)) }
        emit(awaitSettled())
    }

    /** Waits for settlement independently of event consumption, subject to ordered backpressure. */
    suspend fun awaitSettled(): SessionSettled = SessionSettled(run.awaitResult())
}
