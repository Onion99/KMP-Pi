package pi.runtime

import kotlin.test.assertIs
import kotlinx.serialization.json.JsonObject
import pi.agent.core.AgentRun
import pi.agent.core.AgentTool
import pi.agent.core.PromptResult
import pi.agent.core.ToolContext
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolDefinition

internal val fixtureModel = ModelId("scripted", "session")
private val emptyArguments = JsonObject(emptyMap())

internal fun PromptResult.accepted(): AgentRun = assertIs<PromptResult.Accepted>(this).run

internal fun call(id: String) = ContentBlock.ToolCall(id, "record", emptyArguments)

internal fun answer(text: String) = ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text(text)), StopReason.Stop))

internal fun recordTool(execute: suspend (ToolContext) -> ToolResult): AgentTool = object : AgentTool {
    override val definition = ToolDefinition("record", "Record a test call", emptyArguments)

    override fun validate(arguments: JsonObject): String? = null

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = execute(context)
}
