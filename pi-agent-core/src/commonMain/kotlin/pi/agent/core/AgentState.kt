package pi.agent.core

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure

data class AgentState(
    val messages: List<Message>,
    val activeRun: ActiveRunState?,
    val lastRun: RunResult?,
)

data class ActiveRunState(
    val runId: Long,
    val turn: Int,
    val eventSequence: Long,
    val pendingInputs: PendingInputs,
    /** Null outside model streaming, empty before the first delta. */
    val assistantDeltas: List<ModelEvent.Delta>?,
    val activeTool: ActiveToolState?,
)

data class ActiveToolState(
    val call: ContentBlock.ToolCall,
    val latestProgress: ToolResult? = null,
)

data class PendingInputs(
    val steering: List<Message.User>,
    val followUp: List<Message.User>,
)

enum class QueueMode { ONE_AT_A_TIME, ALL }

sealed interface PromptResult {
    data class Accepted(val run: AgentRun) : PromptResult
    data class Busy(val runId: Long) : PromptResult
    data object ScopeClosed : PromptResult
}

class AgentRun internal constructor(
    val id: Long,
    /** Replays recent events by default, or delivers the full sequence in ordered mode. */
    val events: Flow<AgentEvent>,
    private val completion: Deferred<RunResult>,
) {
    suspend fun awaitResult(): RunResult = completion.await()
}

data class RunResult(
    val runId: Long,
    val reason: RunStopReason,
    val turns: Int,
    /** Messages committed during this run. */
    val messages: List<Message>,
    val pendingInputs: PendingInputs,
)

sealed interface RunStopReason {
    data object Completed : RunStopReason
    data object Cancelled : RunStopReason
    data object Length : RunStopReason
    data object TurnLimit : RunStopReason
    data class ModelError(val failure: ModelFailure) : RunStopReason
    data class InternalError(val message: String) : RunStopReason
}
