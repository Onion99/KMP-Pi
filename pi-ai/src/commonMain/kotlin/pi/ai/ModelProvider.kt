package pi.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

fun interface ModelProvider {
    /** Each collection handles one logical request and emits [ModelEvent.Finished] once on completion. */
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

@Serializable
data class ModelId(val provider: String, val id: String)

@Serializable
data class ModelRequest(
    val model: ModelId,
    val messages: List<Message>,
    val tools: List<ToolDefinition> = emptyList(),
)

@Serializable
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
sealed interface ModelEvent {
    @Serializable
    sealed interface Delta : ModelEvent {
        /** The position of a content block, whose kind stays the same across its deltas. */
        val contentIndex: Int
        val delta: String
    }

    @Serializable
    @SerialName("textDelta")
    data class TextDelta(override val contentIndex: Int, override val delta: String) : Delta

    @Serializable
    @SerialName("thinkingDelta")
    data class ThinkingDelta(override val contentIndex: Int, override val delta: String) : Delta

    @Serializable
    @SerialName("finished")
    data class Finished(val message: Message.Assistant) : ModelEvent
}

@Serializable
sealed interface StopReason {
    @Serializable
    @SerialName("stop")
    data object Stop : StopReason

    @Serializable
    @SerialName("toolUse")
    data object ToolUse : StopReason

    @Serializable
    @SerialName("length")
    data object Length : StopReason

    @Serializable
    @SerialName("aborted")
    data object Aborted : StopReason

    @Serializable
    @SerialName("error")
    data class Error(val failure: ModelFailure) : StopReason
}

@Serializable
sealed interface ModelFailure {
    @Serializable
    @SerialName("provider")
    data class Provider(val message: String, val code: String? = null) : ModelFailure

    @Serializable
    @SerialName("stream")
    data class Stream(val message: String) : ModelFailure

    @Serializable
    @SerialName("missingTerminal")
    data object MissingTerminal : ModelFailure

    @Serializable
    @SerialName("invalidResponse")
    data class InvalidResponse(val message: String) : ModelFailure
}
