package pi.provider.http

import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.StopReason
import pi.ai.Usage

internal class ChatCompletionStream(private val supportsTools: Boolean) {
    private val visible = mutableMapOf<VisibleBlock, StringBuilder>()
    private val toolCalls = mutableMapOf<Int, ToolCall>()
    private var finishReason: String? = null
    private var usage: Usage? = null

    val hasProgress: Boolean
        get() = visible.isNotEmpty() || toolCalls.isNotEmpty() || finishReason != null

    suspend fun read(
        channel: ByteReadChannel,
        expectedLength: Long? = null,
        emit: suspend (ModelEvent.Delta) -> Unit,
    ): Message.Assistant {
        val events = SseEventReader(channel, expectedLength)
        while (true) {
            val data = events.nextData() ?: break
            if (data == "[DONE]") break
            if (data.isBlank()) continue
            val chunk = try {
                chatJson.decodeFromString<Chunk>(data)
            } catch (_: SerializationException) {
                invalidResponse("The SSE event did not contain a valid chat completion chunk")
            }
            chunk.error?.let { throw (it.category() ?: ChatProviderError.REMOTE_ERROR).failure() }
            chunk.usage?.let { usage = it.toUsage() }
            if (chunk.choices == null && chunk.usage == null) invalidResponse("The chat completion chunk was empty")
            val choices = chunk.choices.orEmpty()
            if (choices.size > 1) invalidResponse("Chat Completions returned more than one choice")
            choices.singleOrNull()?.let { applyChoice(it, emit) }
        }
        return finish()
    }

    fun failed(failure: ModelFailure): Message.Assistant =
        Message.Assistant(visibleContent(), StopReason.Error(failure), usage)

    private suspend fun applyChoice(choice: Choice, emit: suspend (ModelEvent.Delta) -> Unit) {
        if (choice.index != 0) invalidResponse("Chat Completions returned an unexpected choice index")
        val delta = choice.delta
        val thinking = delta?.reasoningContent?.takeIf(String::isNotEmpty) ?: delta?.reasoning
        val tools = delta?.toolCalls.orEmpty()
        if (finishReason != null &&
            (!thinking.isNullOrEmpty() || !delta?.content.isNullOrEmpty() || !delta?.refusal.isNullOrEmpty() ||
                tools.isNotEmpty() || (choice.finishReason != null && choice.finishReason != finishReason))
        ) {
            invalidResponse("Chat Completions changed the choice after finish_reason")
        }
        if (tools.isNotEmpty() && !supportsTools) invalidResponse("The configured model does not support tool calls")
        for (tool in tools) {
            if (tool.index < 0 || (tool.type != null && tool.type != "function")) {
                invalidResponse("Chat Completions returned an invalid tool call index or type")
            }
            toolCalls.getOrPut(tool.index) { ToolCall() }.append(tool)
        }
        append(VisibleBlock.THINKING, thinking)?.let { emit(it) }
        append(VisibleBlock.TEXT, delta?.content)?.let { emit(it) }
        append(VisibleBlock.TEXT, delta?.refusal)?.let { emit(it) }
        choice.finishReason?.let { finishReason = it }
    }

    private fun append(block: VisibleBlock, fragment: String?): ModelEvent.Delta? {
        if (fragment.isNullOrEmpty()) return null
        visible.getOrPut(block) { StringBuilder() }.append(fragment)
        val index = visible.keys.indexOf(block)
        return when (block) {
            VisibleBlock.TEXT -> ModelEvent.TextDelta(index, fragment)
            VisibleBlock.THINKING -> ModelEvent.ThinkingDelta(index, fragment)
        }
    }

    private fun visibleContent(): List<ContentBlock> = visible.map { (block, text) ->
        when (block) {
            VisibleBlock.TEXT -> ContentBlock.Text(text.toString())
            VisibleBlock.THINKING -> ContentBlock.Thinking(text.toString())
        }
    }

    private fun finish(): Message.Assistant {
        val reason = when (finishReason) {
            "stop" -> StopReason.Stop
            "tool_calls" -> StopReason.ToolUse
            "length" -> StopReason.Length
            "content_filter" -> throw ChatProviderError.CONTENT_FILTER.failure()
            null -> throw ChatCompletionFailure(ModelFailure.MissingTerminal)
            else -> invalidResponse("Chat Completions returned an unsupported finish_reason")
        }
        val ids = mutableSetOf<String>()
        val calls = toolCalls.keys.sorted().mapNotNull { index ->
            val call = toolCalls.getValue(index).finish(truncated = reason == StopReason.Length)
            if (call != null && !ids.add(call.id)) invalidResponse("Chat Completions repeated a tool call ID")
            call
        }
        if (reason == StopReason.ToolUse && calls.isEmpty()) {
            invalidResponse("Chat Completions stopped for tool use without a tool call")
        }
        return Message.Assistant(visibleContent() + calls, reason, usage)
    }

    private class ToolCall {
        private var id: String? = null
        private var name: String? = null
        private val arguments = StringBuilder()

        fun append(delta: ToolDelta) {
            delta.id?.takeIf(String::isNotEmpty)?.let {
                if (id != null && id != it) invalidResponse("Chat Completions changed a tool call ID")
                id = it
            }
            delta.function?.name?.takeIf(String::isNotEmpty)?.let {
                if (name != null && name != it) invalidResponse("Chat Completions changed a tool call name")
                name = it
            }
            delta.function?.arguments?.let { arguments.append(it) }
        }

        fun finish(truncated: Boolean): ContentBlock.ToolCall? {
            val callId = id
            val callName = name
            if (callId.isNullOrBlank() || callName.isNullOrBlank()) {
                if (truncated) return null
                invalidResponse("Chat Completions tool calls require an ID and function name")
            }
            val parsed = try {
                (chatJson.parseToJsonElement(arguments.toString()) as? JsonObject)?.takeIf { it.hasValidLiterals() }
            } catch (_: SerializationException) {
                null
            }
            return if (parsed != null) {
                ContentBlock.ToolCall(callId, callName, parsed)
            } else {
                ContentBlock.ToolCall(callId, callName, JsonObject(emptyMap()), "Tool arguments must be a JSON object")
            }
        }
    }

    private enum class VisibleBlock { THINKING, TEXT }
}

private val jsonNumber = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

// JsonElement can represent unquoted literals that are invalid as tool argument JSON.
private fun JsonObject.hasValidLiterals(): Boolean {
    val pending = ArrayDeque<JsonElement>()
    pending.add(this)
    while (pending.isNotEmpty()) {
        when (val element = pending.removeLast()) {
            is JsonObject -> pending.addAll(element.values)
            is JsonArray -> pending.addAll(element)
            JsonNull -> Unit
            is JsonPrimitive -> {
                val literal = element.content
                if (!element.isString && literal != "true" && literal != "false" && !jsonNumber.matches(literal)) {
                    return false
                }
            }
        }
    }
    return true
}

@Serializable
private data class Chunk(val choices: List<Choice>? = null, val usage: ChunkUsage? = null, val error: ChatError? = null)

@Serializable
private data class Choice(
    val index: Int = 0,
    val delta: ChoiceDelta? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
private data class ChoiceDelta(
    val content: String? = null,
    val refusal: String? = null,
    val reasoning: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolDelta>? = null,
)

@Serializable
private data class ToolDelta(
    val index: Int,
    val id: String? = null,
    val type: String? = null,
    val function: FunctionDelta? = null,
)

@Serializable
private data class FunctionDelta(val name: String? = null, val arguments: String? = null)

@Serializable
private data class ChunkUsage(
    @SerialName("prompt_tokens") val prompt: Long? = null,
    @SerialName("completion_tokens") val completion: Long? = null,
    @SerialName("total_tokens") val total: Long? = null,
    @SerialName("prompt_tokens_details") val details: PromptDetails? = null,
) {
    fun toUsage(): Usage {
        val cached = details?.cached
        val written = details?.written
        if (listOfNotNull(prompt, completion, total, cached, written).any { it < 0 }) {
            invalidResponse("Chat Completions returned a negative token count")
        }
        return Usage(
            inputTokens = prompt?.let { ((it - (cached ?: 0)).coerceAtLeast(0) - (written ?: 0)).coerceAtLeast(0) },
            outputTokens = completion,
            cacheReadTokens = cached,
            cacheWriteTokens = written,
            totalTokens = total,
        )
    }
}

@Serializable
private data class PromptDetails(
    @SerialName("cached_tokens") val cached: Long? = null,
    @SerialName("cache_write_tokens") val written: Long? = null,
)
