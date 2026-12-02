package pi.tools

import pi.agent.core.AgentTool
import pi.agent.core.ToolRegistry

object WorkspaceTools {
    fun readOnlyTools(
        readOperations: WorkspaceReadOperations,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): List<AgentTool> = listOf(ReadTool(readOperations, maxLines = maxLines, maxBytes = maxBytes))

    fun readOnlyRegistry(
        readOperations: WorkspaceReadOperations,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ToolRegistry = ToolRegistry(readOnlyTools(readOperations, maxLines = maxLines, maxBytes = maxBytes))
}
