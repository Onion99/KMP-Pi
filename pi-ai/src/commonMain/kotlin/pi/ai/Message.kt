package pi.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
sealed interface Message {
    val role: Role

    enum class Role { SYSTEM, USER, ASSISTANT, TOOL_RESULT }

    @Serializable
    @SerialName("system")
    data class System(val text: String) : Message {
        override val role: Role get() = Role.SYSTEM
    }

    @Serializable
    @SerialName("user")
    data class User(val text: String) : Message {
        override val role: Role get() = Role.USER
    }

    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val content: List<ContentBlock>,
        val stopReason: StopReason,
        val usage: Usage? = null,
    ) : Message {
        override val role: Role get() = Role.ASSISTANT
    }

    @Serializable
    @SerialName("toolResult")
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: List<ContentBlock.Text>,
        val details: JsonElement? = null,
        val failure: ToolFailure? = null,
        /** Monotonic execution time in whole milliseconds, when the tool was invoked. */
        val durationMs: Long? = null,
    ) : Message {
        override val role: Role get() = Role.TOOL_RESULT
        val isError: Boolean get() = failure != null
    }
}

@Serializable
sealed interface ContentBlock {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : ContentBlock

    @Serializable
    @SerialName("thinking")
    data class Thinking(val text: String) : ContentBlock

    @Serializable
    @SerialName("toolCall")
    data class ToolCall(
        val id: String,
        val name: String,
        val arguments: JsonObject,
        val argumentsError: String? = null,
    ) : ContentBlock
}

@Serializable
data class Usage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val totalTokens: Long? = null,
)

@Serializable
data class ToolFailure(val kind: Kind, val message: String) {
    @Serializable
    enum class Kind {
        UNKNOWN_TOOL,
        INVALID_ARGUMENTS,
        TRUNCATED_ARGUMENTS,
        EXECUTION,
        CANCELLED,
        SKIPPED,
        OUTCOME_UNKNOWN,
    }
}
