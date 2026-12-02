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

    fun writeTools(
        writeOperations: WorkspaceWriteOperations,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
    ): List<AgentTool> = listOf(
        WriteTool(writeOperations),
        EditTool(writeOperations, contextLines = diffContextLines, maxDiffBytes = maxDiffBytes),
    )

    fun tools(
        readOperations: WorkspaceReadOperations,
        writeOperations: WorkspaceWriteOperations? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
    ): List<AgentTool> = buildList {
        addAll(readOnlyTools(readOperations, maxLines = maxLines, maxBytes = maxBytes))
        if (writeOperations != null) {
            addAll(writeTools(writeOperations, diffContextLines = diffContextLines, maxDiffBytes = maxDiffBytes))
        }
    }

    fun registry(
        readOperations: WorkspaceReadOperations,
        writeOperations: WorkspaceWriteOperations? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
    ): ToolRegistry = ToolRegistry(
        tools(
            readOperations = readOperations,
            writeOperations = writeOperations,
            maxLines = maxLines,
            maxBytes = maxBytes,
            diffContextLines = diffContextLines,
            maxDiffBytes = maxDiffBytes,
        ),
    )
}
