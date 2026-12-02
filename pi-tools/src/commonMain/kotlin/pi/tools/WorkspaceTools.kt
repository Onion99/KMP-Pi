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

    fun shellTool(
        kind: ShellKind,
        processOperations: WorkspaceProcessOperations,
        defaultTimeoutSeconds: Double? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ShellTool = when (kind) {
        ShellKind.BASH -> BashTool(
            operations = processOperations,
            defaultTimeoutSeconds = defaultTimeoutSeconds,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
        ShellKind.POWERSHELL -> PowerShellTool(
            operations = processOperations,
            defaultTimeoutSeconds = defaultTimeoutSeconds,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
    }

    fun tools(
        readOperations: WorkspaceReadOperations,
        writeOperations: WorkspaceWriteOperations? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
        processOperations: WorkspaceProcessOperations? = null,
        shellKind: ShellKind = ShellKind.BASH,
        defaultProcessTimeoutSeconds: Double? = null,
    ): List<AgentTool> = buildList {
        addAll(readOnlyTools(readOperations, maxLines = maxLines, maxBytes = maxBytes))
        if (writeOperations != null) {
            addAll(writeTools(writeOperations, diffContextLines = diffContextLines, maxDiffBytes = maxDiffBytes))
        }
        if (processOperations != null) {
            add(
                shellTool(
                    kind = shellKind,
                    processOperations = processOperations,
                    defaultTimeoutSeconds = defaultProcessTimeoutSeconds,
                    maxLines = maxLines,
                    maxBytes = maxBytes,
                ),
            )
        }
    }

    fun registry(
        readOperations: WorkspaceReadOperations,
        writeOperations: WorkspaceWriteOperations? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        diffContextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
        maxDiffBytes: Int = DEFAULT_MAX_BYTES,
        processOperations: WorkspaceProcessOperations? = null,
        shellKind: ShellKind = ShellKind.BASH,
        defaultProcessTimeoutSeconds: Double? = null,
    ): ToolRegistry = ToolRegistry(
        tools(
            readOperations = readOperations,
            writeOperations = writeOperations,
            maxLines = maxLines,
            maxBytes = maxBytes,
            diffContextLines = diffContextLines,
            maxDiffBytes = maxDiffBytes,
            processOperations = processOperations,
            shellKind = shellKind,
            defaultProcessTimeoutSeconds = defaultProcessTimeoutSeconds,
        ),
    )
}
