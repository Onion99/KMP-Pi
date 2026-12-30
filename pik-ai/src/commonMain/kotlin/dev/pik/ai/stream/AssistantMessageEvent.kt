@file:OptIn(ExperimentalSerializationApi::class)

package dev.pik.ai.stream

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ToolCall
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Streaming event protocol for a single [AssistantMessage] response.
 * Mirrors TS `@earendil-works/pik-ai` `AssistantMessageEvent`.
 */
@Serializable
@JsonClassDiscriminator("type")
public sealed interface AssistantMessageEvent {
    @Serializable
    @SerialName("start")
    public data class Start(
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("text_start")
    public data class TextStart(
        val contentIndex: Int,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("text_delta")
    public data class TextDelta(
        val contentIndex: Int,
        val delta: String,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("text_end")
    public data class TextEnd(
        val contentIndex: Int,
        val content: String,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("thinking_start")
    public data class ThinkingStart(
        val contentIndex: Int,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("thinking_delta")
    public data class ThinkingDelta(
        val contentIndex: Int,
        val delta: String,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("thinking_end")
    public data class ThinkingEnd(
        val contentIndex: Int,
        val content: String,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("toolcall_start")
    public data class ToolCallStart(
        val contentIndex: Int,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("toolcall_delta")
    public data class ToolCallDelta(
        val contentIndex: Int,
        val delta: String,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("toolcall_end")
    public data class ToolCallEnd(
        val contentIndex: Int,
        val toolCall: ToolCall,
        val partial: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("done")
    public data class Done(
        val reason: StopReason,
        val message: AssistantMessage,
    ) : AssistantMessageEvent

    @Serializable
    @SerialName("error")
    public data class Error(
        val reason: StopReason,
        val error: AssistantMessage,
    ) : AssistantMessageEvent
}
