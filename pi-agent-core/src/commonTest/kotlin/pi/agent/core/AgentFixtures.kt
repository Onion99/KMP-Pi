package pi.agent.core

import kotlin.test.assertIs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolDefinition

internal val testModel = ModelId("scripted", "fixture")

internal class ScriptedProvider(private val reply: (Int) -> Flow<ModelEvent>) : ModelProvider {
    val requests = mutableListOf<ModelRequest>()

    override fun stream(request: ModelRequest): Flow<ModelEvent> {
        val index = requests.size
        requests.add(request)
        return reply(index)
    }
}

internal fun PromptResult.accepted(): AgentRun = assertIs<PromptResult.Accepted>(this).run

internal fun answer(text: String): ModelEvent.Finished =
    ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text(text)), StopReason.Stop))

internal fun toolAnswer(vararg calls: ContentBlock.ToolCall): ModelEvent.Finished =
    ModelEvent.Finished(Message.Assistant(calls.toList(), StopReason.ToolUse))

internal fun toolCall(id: String, value: String = id): ContentBlock.ToolCall =
    ContentBlock.ToolCall(id, "echo", buildJsonObject { put("value", value) })

internal fun echoTool(execute: suspend (String, ToolContext) -> ToolResult): AgentTool = object : AgentTool {
    override val definition = ToolDefinition("echo", "Return the supplied value", buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("value") { put("type", "string") } }
        putJsonArray("required") { add(JsonPrimitive("value")) }
    })

    override fun validate(arguments: JsonObject): String? {
        val value = arguments["value"]
        return if (value is JsonPrimitive && value.isString) null else "value must be a string"
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        execute((arguments.getValue("value") as JsonPrimitive).content, context)
}

internal fun textResult(text: String): ToolResult = ToolResult(listOf(ContentBlock.Text(text)))

internal fun finalAnswer(text: String): Flow<ModelEvent> = flowOf(answer(text))
