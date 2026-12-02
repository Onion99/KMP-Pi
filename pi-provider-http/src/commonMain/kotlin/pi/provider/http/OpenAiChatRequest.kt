package pi.provider.http

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelRequest
import pi.ai.StopReason

internal fun ModelRequest.withReplayableHistory(): ModelRequest {
    val history = buildList {
        val pendingCalls = mutableSetOf<String>()
        for (message in messages) {
            if (message is Message.ToolResult) {
                if (pendingCalls.remove(message.toolCallId)) add(message)
                continue
            }
            pendingCalls.clear()
            if (message is Message.Assistant) {
                if (message.stopReason == StopReason.Aborted || message.stopReason is StopReason.Error) continue
                for (block in message.content) {
                    if (block is ContentBlock.ToolCall) pendingCalls.add(block.id)
                }
            }
            add(message)
        }
    }
    return copy(messages = history)
}

internal fun ModelRequest.chatRequestBody(maxOutputTokens: Int): String = buildJsonObject {
    put("model", model.id)
    put("stream", true)
    put("max_completion_tokens", maxOutputTokens)
    putJsonObject("stream_options") { put("include_usage", true) }
    putJsonArray("messages") {
        for (message in messages) add(message.toChatMessage())
    }
    if (tools.isNotEmpty()) {
        putJsonArray("tools") {
            for (tool in tools) add(buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                }
            })
        }
    }
}.toString()

private fun Message.toChatMessage(): JsonObject = when (this) {
    is Message.System -> textMessage("system", text)
    is Message.User -> textMessage("user", text)
    is Message.Assistant -> toChatAssistant()
    is Message.ToolResult -> buildJsonObject {
        put("role", "tool")
        put("tool_call_id", toolCallId)
        put("content", content.joinToString("\n", transform = ContentBlock.Text::text))
    }
}

private fun Message.Assistant.toChatAssistant(): JsonObject {
    val text = content.filterIsInstance<ContentBlock.Text>().joinToString("", transform = ContentBlock.Text::text)
    val calls = content.filterIsInstance<ContentBlock.ToolCall>()
    return buildJsonObject {
        put("role", "assistant")
        if (text.isEmpty() && calls.isNotEmpty()) put("content", JsonNull) else put("content", text)
        if (calls.isNotEmpty()) {
            putJsonArray("tool_calls") {
                for (call in calls) add(buildJsonObject {
                    put("id", call.id)
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", call.name)
                        put("arguments", call.arguments.toString())
                    }
                })
            }
        }
    }
}

private fun textMessage(role: String, text: String): JsonObject = buildJsonObject {
    put("role", role)
    put("content", text)
}
