package pi.agent.core

import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent

sealed interface AgentEvent {
    val metadata: Metadata
    val runId: Long get() = metadata.runId

    data class Metadata(val runId: Long, val sequence: Long, val timestampMillis: Long)

    data class RunStarted(override val metadata: Metadata) : AgentEvent

    data class TurnStarted(override val metadata: Metadata, val turn: Int) : AgentEvent

    /** Streaming assistant content arrives in subsequent events. */
    data class MessageStarted(
        override val metadata: Metadata,
        val role: Message.Role,
        val message: Message? = null,
    ) : AgentEvent

    data class MessageUpdated(override val metadata: Metadata, val delta: ModelEvent.Delta) : AgentEvent

    data class MessageEnded(override val metadata: Metadata, val message: Message) : AgentEvent

    data class ToolStarted(override val metadata: Metadata, val call: ContentBlock.ToolCall) : AgentEvent

    data class ToolUpdated(
        override val metadata: Metadata,
        val toolCallId: String,
        val progress: ToolResult,
    ) : AgentEvent

    data class ToolEnded(override val metadata: Metadata, val result: Message.ToolResult) : AgentEvent

    data class TurnEnded(override val metadata: Metadata, val turn: Int) : AgentEvent

    data class RunEnded(override val metadata: Metadata, val result: RunResult) : AgentEvent
}
