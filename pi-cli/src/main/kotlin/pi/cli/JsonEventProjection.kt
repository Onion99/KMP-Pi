package pi.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pi.agent.core.AgentEvent
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.Usage

internal class JsonEventProjection(private val model: ModelId, private val write: suspend (JsonObject) -> Unit) {
    private val messages = mutableListOf<JsonObject>()
    private val toolResults = mutableListOf<JsonObject>()
    private val openBlocks = mutableSetOf<Int>()
    private var activeTool: ContentBlock.ToolCall? = null
    private var messageStart: JsonObject? = null
    private var messageTimestamp = 0L
    private var lastAssistant: JsonObject? = null

    suspend fun emit(event: AgentEvent) {
        when (event) {
            is AgentEvent.RunStarted -> {
                messages.clear()
                toolResults.clear()
                openBlocks.clear()
                activeTool = null
                messageStart = null
                lastAssistant = null
                write(jsonRecord("agent_start"))
            }
            is AgentEvent.TurnStarted -> write(jsonRecord("turn_start"))
            is AgentEvent.MessageStarted -> {
                messageTimestamp = event.metadata.timestampMillis
                val message = event.message?.toJson(messageTimestamp)
                    ?: assistantMessage(emptyList(), "pending", emptyUsage)
                messageStart = message
                write(jsonRecord("message_start") { put("message", message) })
            }
            is AgentEvent.MessageUpdated -> {
                val delta = event.delta
                val kind = when (delta) {
                    is ModelEvent.TextDelta -> "text"
                    is ModelEvent.ThinkingDelta -> "thinking"
                }
                openBlock(kind, delta.contentIndex, emptyUsage)
                write(update("${kind}_delta", delta.contentIndex, emptyUsage) { put("delta", delta.delta) })
            }
            is AgentEvent.MessageEnded -> endMessage(event.message)
            is AgentEvent.ToolStarted -> {
                activeTool = event.call
                write(toolEvent("tool_execution_start", event.call))
            }
            is AgentEvent.ToolUpdated -> {
                val call = checkNotNull(activeTool)
                check(call.id == event.toolCallId)
                write(toolEvent("tool_execution_update", call) {
                    put("partialResult", buildJsonObject {
                        putToolResult(event.progress.content, event.progress.details)
                    })
                })
            }
            is AgentEvent.ToolEnded -> {
                activeTool = null
                val result = event.result
                write(jsonRecord("tool_execution_end") {
                    put("toolCallId", result.toolCallId)
                    put("toolName", result.toolName)
                    put("result", buildJsonObject { putToolResult(result.content, result.details) })
                    put("isError", result.isError)
                    result.durationMs?.let { put("durationMs", it) }
                })
            }
            is AgentEvent.TurnEnded -> {
                write(jsonRecord("turn_end") {
                    put("message", checkNotNull(lastAssistant))
                    put("toolResults", JsonArray(toolResults.toList()))
                })
                toolResults.clear()
            }
            is AgentEvent.RunEnded -> {
                write(jsonRecord("agent_end") {
                    put("messages", JsonArray(messages.toList()))
                    put("willRetry", false)
                })
                messages.clear()
            }
        }
    }

    private suspend fun endMessage(message: Message) {
        val json = if (message is Message.Assistant) {
            val usage = message.usage?.toJson() ?: emptyUsage
            message.content.forEachIndexed { index, block ->
                when (block) {
                    is ContentBlock.Text -> endBlock("text", index, block.text, usage)
                    is ContentBlock.Thinking -> endBlock("thinking", index, block.text, usage)
                    is ContentBlock.ToolCall -> {
                        write(update("toolcall_start", index, usage) {
                            put("id", block.id)
                            put("toolName", block.name)
                        })
                        write(update("toolcall_end", index, usage) { put("toolCall", block.toJson()) })
                    }
                }
            }
            openBlocks.clear()
            val stop = message.stopReason
            assistantMessage(message.content, stop.wireName, usage, (stop as? StopReason.Error)?.failure?.diagnostic())
                .also { lastAssistant = it }
        } else {
            checkNotNull(messageStart)
        }
        messageStart = null
        if (message is Message.ToolResult) toolResults.add(json)
        messages.add(json)
        write(jsonRecord("message_end") { put("message", json) })
    }

    private suspend fun openBlock(kind: String, index: Int, usage: JsonObject) {
        if (openBlocks.add(index)) write(update("${kind}_start", index, usage))
    }

    private suspend fun endBlock(kind: String, index: Int, content: String, usage: JsonObject) {
        openBlock(kind, index, usage)
        write(update("${kind}_end", index, usage) { put("content", content) })
    }

    private fun assistantMessage(
        content: List<ContentBlock>,
        stop: String,
        usage: JsonObject,
        errorMessage: String? = null,
    ): JsonObject = buildJsonObject {
        put("role", "assistant")
        put("content", JsonArray(content.map { it.toJson() }))
        put("api", "openai-completions")
        put("provider", model.provider)
        put("model", model.id)
        put("usage", usage)
        put("stopReason", stop)
        errorMessage?.let { put("errorMessage", it) }
        put("timestamp", messageTimestamp)
    }
}

internal inline fun jsonRecord(type: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("type", type)
    fields()
}

private fun update(
    kind: String,
    index: Int,
    usage: JsonObject,
    fields: JsonObjectBuilder.() -> Unit = {},
): JsonObject = jsonRecord("message_update") {
    put("usage", usage)
    put("assistantMessageEvent", jsonRecord(kind) {
        put("contentIndex", index)
        fields()
    })
}

private fun toolEvent(
    type: String,
    call: ContentBlock.ToolCall,
    fields: JsonObjectBuilder.() -> Unit = {},
): JsonObject = jsonRecord(type) {
    put("toolCallId", call.id)
    put("toolName", call.name)
    put("args", call.arguments)
    fields()
}

private fun JsonObjectBuilder.putToolResult(content: List<ContentBlock.Text>, details: JsonElement?) {
    put("content", JsonArray(content.map { it.toJson() }))
    details?.let { put("details", it) }
}

private fun Message.toJson(timestamp: Long): JsonObject = buildJsonObject {
    when (val message = this@toJson) {
        is Message.System -> {
            put("role", "system")
            put("content", message.text)
        }
        is Message.User -> {
            put("role", "user")
            put("content", message.text)
        }
        is Message.ToolResult -> {
            put("role", "toolResult")
            put("toolCallId", message.toolCallId)
            put("toolName", message.toolName)
            put("isError", message.isError)
            message.durationMs?.let { put("durationMs", it) }
            putToolResult(message.content, message.details)
        }
        is Message.Assistant -> error("Streaming assistant messages are projected from their lifecycle")
    }
    put("timestamp", timestamp)
}

private fun ContentBlock.toJson(): JsonObject = when (this) {
    is ContentBlock.Text -> jsonRecord("text") { put("text", text) }
    is ContentBlock.Thinking -> jsonRecord("thinking") { put("thinking", text) }
    is ContentBlock.ToolCall -> jsonRecord("toolCall") {
        put("id", id)
        put("name", name)
        put("arguments", arguments)
        argumentsError?.let { put("argumentsError", it) }
    }
}

private val zeroCost = buildJsonObject {
    put("input", 0)
    put("output", 0)
    put("cacheRead", 0)
    put("cacheWrite", 0)
    put("total", 0)
}

private fun Usage.toJson(): JsonObject = buildJsonObject {
    put("input", inputTokens ?: 0)
    put("output", outputTokens ?: 0)
    put("cacheRead", cacheReadTokens ?: 0)
    put("cacheWrite", cacheWriteTokens ?: 0)
    put("totalTokens", totalTokens ?: 0)
    put("cost", zeroCost)
}

private val emptyUsage = Usage().toJson()

private val StopReason.wireName: String
    get() = when (this) {
        StopReason.Stop -> "stop"
        StopReason.ToolUse -> "toolUse"
        StopReason.Length -> "length"
        StopReason.Aborted -> "aborted"
        is StopReason.Error -> "error"
    }

internal fun ModelFailure.diagnostic(): String = when (this) {
    is ModelFailure.Provider -> message
    is ModelFailure.InvalidResponse -> message
    is ModelFailure.Stream -> "The model stream failed."
    ModelFailure.MissingTerminal -> "The model ended its response without a stop reason."
}
