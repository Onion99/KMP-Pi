package pi.agent.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.ToolDefinition
import pi.ai.ToolFailure

interface AgentTool {
    val definition: ToolDefinition

    /** Returns a diagnostic if the arguments do not satisfy [definition]. */
    fun validate(arguments: JsonObject): String?

    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}

data class ToolResult(
    val content: List<ContentBlock.Text>,
    val details: JsonElement? = null,
    val failure: ToolFailure? = null,
)

class ToolContext internal constructor(
    val runId: Long,
    val toolCallId: String,
    private val publishProgress: suspend (ToolResult) -> Unit,
) {
    suspend fun reportProgress(progress: ToolResult) = publishProgress(progress)
}

class ToolRegistry(tools: List<AgentTool> = emptyList()) {
    private val byName: Map<String, AgentTool>
    val definitions: List<ToolDefinition>

    init {
        val entries = tools.map { tool -> tool.definition to tool }
        definitions = entries.map { (definition, _) -> definition }
        require(definitions.all { it.name.isNotBlank() }) { "Tool names must not be blank" }
        byName = entries.associate { (definition, tool) -> definition.name to tool }
        require(byName.size == entries.size) { "Tool names must be unique" }
    }

    internal operator fun get(name: String): AgentTool? = byName[name]
}
