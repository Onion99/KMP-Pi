package pi.session

import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionRecord.Kind

data class SessionProjection(
    val messages: List<Message>,
    val unconfirmedToolCalls: List<UnconfirmedToolCall>,
)

data class UnconfirmedToolCall(val assistantEntryId: String, val call: ContentBlock.ToolCall)

/** Projects request history and recovery diagnostics from a [SessionLog] snapshot. */
object SessionProjector {
    fun project(snapshot: SessionSnapshot): SessionProjection = project(snapshot.activeBranch)

    internal fun project(activeBranch: List<SessionRecord.Entry>): SessionProjection {
        val unconfirmed = mutableListOf<UnconfirmedToolCall>()
        val messages = buildList {
            var assistantEntry: SessionRecord.Entry? = null
            val pendingCalls = linkedMapOf<String, ContentBlock.ToolCall>()
            val heldSystemMessages = mutableListOf<Message.System>()

            fun closeToolBatch() {
                if (pendingCalls.isNotEmpty()) {
                    val source = checkNotNull(assistantEntry)
                    val truncated = (source.payload as Message.Assistant).stopReason == StopReason.Length
                    val failure = if (truncated) truncatedArguments else unknownOutcome
                    for (call in pendingCalls.values) {
                        if (!truncated) unconfirmed.add(UnconfirmedToolCall(source.id, call))
                        add(Message.ToolResult(
                            toolCallId = call.id,
                            toolName = call.name,
                            content = listOf(ContentBlock.Text(failure.message)),
                            failure = failure,
                        ))
                    }
                    pendingCalls.clear()
                }
                assistantEntry = null
                addAll(heldSystemMessages)
                heldSystemMessages.clear()
            }

            for (entry in activeBranch) {
                when (val message = entry.payload) {
                    is Message.Assistant -> {
                        closeToolBatch()
                        if (message.stopReason == StopReason.Aborted || message.stopReason is StopReason.Error) continue
                        val content = buildList(message.content.size) {
                            for (block in message.content) {
                                if (block is ContentBlock.ToolCall) {
                                    // Legacy message records can contain malformed calls.
                                    if (block.id.isBlank() || block.name.isBlank() || block.id in pendingCalls) continue
                                    pendingCalls[block.id] = block
                                }
                                add(block)
                            }
                        }
                        assistantEntry = entry
                        add(if (content.size == message.content.size) message else message.copy(content = content))
                    }
                    is Message.ToolResult -> {
                        val intentId = assistantEntry?.takeIf { it.kind == Kind.TOOL_INTENT }?.id
                        if (entry.intentId == intentId && pendingCalls[message.toolCallId]?.name == message.toolName) {
                            pendingCalls.remove(message.toolCallId)
                            add(message)
                            if (pendingCalls.isEmpty()) closeToolBatch()
                        }
                    }
                    is Message.System -> {
                        if (pendingCalls.isEmpty()) add(message) else heldSystemMessages.add(message)
                    }
                    is Message.User -> {
                        closeToolBatch()
                        add(message)
                    }
                }
            }
            closeToolBatch()
        }
        return SessionProjection(messages, buildList(unconfirmed.size) { addAll(unconfirmed) })
    }

    private val truncatedArguments = ToolFailure(
        ToolFailure.Kind.TRUNCATED_ARGUMENTS,
        "The response reached the output limit and tool arguments may be incomplete.",
    )
    private val unknownOutcome = ToolFailure(
        ToolFailure.Kind.OUTCOME_UNKNOWN,
        "No tool result was recorded. The outcome is unknown.",
    )
}
