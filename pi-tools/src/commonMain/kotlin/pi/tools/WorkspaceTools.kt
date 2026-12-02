package pi.tools

import pi.agent.core.AgentTool
import pi.agent.core.ToolRegistry

object WorkspaceTools {
    fun searchTools(
        searchOperations: WorkspaceSearchOperations,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        defaultLsLimit: Int = DEFAULT_LS_LIMIT,
        defaultFindLimit: Int = DEFAULT_FIND_LIMIT,
        defaultGrepLimit: Int = DEFAULT_GREP_LIMIT,
        maxGrepLineChars: Int = MAX_GREP_LINE_CHARS,
    ): List<AgentTool> = listOf(
        LsTool(searchOperations, defaultLimit = defaultLsLimit, maxLines = maxLines, maxBytes = maxBytes),
        FindTool(searchOperations, defaultLimit = defaultFindLimit, maxLines = maxLines, maxBytes = maxBytes),
        GrepTool(
            operations = searchOperations,
            defaultLimit = defaultGrepLimit,
            maxLines = maxLines,
            maxBytes = maxBytes,
            maxLineChars = maxGrepLineChars,
        ),
    )

    fun readOnlyTools(
        readOperations: WorkspaceReadOperations,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        searchOperations: WorkspaceSearchOperations? = null,
    ): List<AgentTool> = buildList {
        add(ReadTool(readOperations, maxLines = maxLines, maxBytes = maxBytes))
        if (searchOperations != null) {
            addAll(searchTools(searchOperations, maxLines = maxLines, maxBytes = maxBytes))
        }
    }

    fun readOnlyRegistry(
        readOperations: WorkspaceReadOperations,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        searchOperations: WorkspaceSearchOperations? = null,
    ): ToolRegistry = ToolRegistry(
        readOnlyTools(
            readOperations = readOperations,
            maxLines = maxLines,
            maxBytes = maxBytes,
            searchOperations = searchOperations,
        ),
    )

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
        searchOperations: WorkspaceSearchOperations? = null,
    ): List<AgentTool> = buildList {
        addAll(
            readOnlyTools(
                readOperations = readOperations,
                maxLines = maxLines,
                maxBytes = maxBytes,
                searchOperations = searchOperations,
            ),
        )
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
        searchOperations: WorkspaceSearchOperations? = null,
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
            searchOperations = searchOperations,
        ),
    )
}
