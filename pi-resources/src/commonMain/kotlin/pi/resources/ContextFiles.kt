package pi.resources

/** Per-directory context instruction file names checked in descending priority order. */
val CONTEXT_FILE_CANDIDATES: List<String> = listOf(
    "AGENTS.override.md",
    "AGENTS.md",
    "AGENTS.MD",
    "CLAUDE.md",
    "CLAUDE.MD",
)

enum class ContextFileScope {
    USER,
    WORKSPACE,
}

/** Discovered context instruction file with its source path and scope metadata. */
data class ContextFile(
    val path: String,
    val content: String,
    val scope: ContextFileScope,
    val directory: String,
    val fileName: String,
    val relativePath: String? = null,
)

data class ContextDiscoveryResult(
    val files: List<ContextFile>,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

/** Strips an optional UTF-8 byte-order mark from decoded file text. */
fun stripUtf8Bom(text: String): String =
    if (text.startsWith('\uFEFF')) text.substring(1) else text

/** Formats discovered context instruction files with explicit path attribution for prompt assembly. */
fun renderContextInstructions(contextFiles: List<ContextFile>): String? {
    if (contextFiles.isEmpty()) return null
    return buildString {
        append("Project-specific instructions and guidelines:")
        for (file in contextFiles) {
            append("\n\n<project_instructions path=\"")
            append(escapeXmlAttribute(file.path))
            append("\">\n")
            append(file.content)
            append("\n</project_instructions>")
        }
    }
}

internal sealed interface ContextCandidateEntry {
    data class RegularFile(
        val path: String,
        val fileName: String,
        val content: String,
    ) : ContextCandidateEntry

    data object Directory : ContextCandidateEntry

    data class Unreadable(
        val path: String,
        val message: String,
    ) : ContextCandidateEntry

    data class OutOfBounds(
        val path: String,
        val message: String,
    ) : ContextCandidateEntry
}

internal suspend fun discoverOrderedContextFiles(
    agentDir: String,
    workspaceRoot: String,
    workspaceDirectories: List<String>,
    lookupCandidate: suspend (directory: String, fileName: String, scope: ContextFileScope) -> ContextCandidateEntry?,
    canonicalKey: (String) -> String,
    relativePathFromWorkspace: (filePath: String, workspaceRoot: String) -> String?,
    shadowedWorkspaceFileKey: String? = null,
): ContextDiscoveryResult {
    val files = mutableListOf<ContextFile>()
    val diagnostics = mutableListOf<ResourceDiagnostic>()
    val seenKeys = mutableSetOf<String>()

    suspend fun pickForDirectory(directory: String, scope: ContextFileScope): ContextFile? {
        for (candidateName in CONTEXT_FILE_CANDIDATES) {
            when (val entry = lookupCandidate(directory, candidateName, scope)) {
                null, ContextCandidateEntry.Directory -> continue
                is ContextCandidateEntry.OutOfBounds -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        message = entry.message,
                        path = entry.path,
                    )
                    continue
                }
                is ContextCandidateEntry.Unreadable -> {
                    diagnostics += ResourceDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        message = entry.message,
                        path = entry.path,
                    )
                    continue
                }
                is ContextCandidateEntry.RegularFile -> {
                    return ContextFile(
                        path = entry.path,
                        content = stripUtf8Bom(entry.content),
                        scope = scope,
                        directory = directory,
                        fileName = entry.fileName,
                        relativePath = if (scope == ContextFileScope.WORKSPACE) {
                            relativePathFromWorkspace(entry.path, workspaceRoot)
                        } else {
                            null
                        },
                    )
                }
            }
        }
        return null
    }

    val userContext = pickForDirectory(agentDir, ContextFileScope.USER)
    if (userContext != null && seenKeys.add(canonicalKey(userContext.path))) {
        files += userContext
    }

    for (directory in workspaceDirectories) {
        val contextFile = pickForDirectory(directory, ContextFileScope.WORKSPACE) ?: continue
        val key = canonicalKey(contextFile.path)
        if (shadowedWorkspaceFileKey != null && key == shadowedWorkspaceFileKey) {
            continue
        }
        if (seenKeys.add(key)) {
            files += contextFile
        }
    }

    return ContextDiscoveryResult(files = files, diagnostics = diagnostics)
}

private fun escapeXmlAttribute(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '"' -> append("&quot;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}
