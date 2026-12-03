package pi.tools

const val DEFAULT_LS_LIMIT: Int = 500
const val DEFAULT_FIND_LIMIT: Int = 1000
const val DEFAULT_GREP_LIMIT: Int = 100

data class WorkspaceDirectoryEntry(
    val name: String,
    val isDirectory: Boolean,
)

sealed interface ListDirectoryResult {
    data class Listed(
        val displayPath: String,
        val entries: List<WorkspaceDirectoryEntry>,
        val hasMore: Boolean,
    ) : ListDirectoryResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : ListDirectoryResult
}

sealed interface FindFilesResult {
    data class Found(
        val displayPath: String,
        val paths: List<String>,
        val limitReached: Boolean,
    ) : FindFilesResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : FindFilesResult
}

data class GrepQuery(
    val pattern: String,
    val path: String = ".",
    val glob: String? = null,
    val ignoreCase: Boolean = false,
    val literal: Boolean = false,
    val contextLines: Int = 0,
    val limit: Int = DEFAULT_GREP_LIMIT,
    val maxLineChars: Int = MAX_GREP_LINE_CHARS,
)

data class GrepMatchLine(
    val filePath: String,
    val lineNumber: Int,
    val text: String,
    val isMatch: Boolean,
)

sealed interface GrepResult {
    data class Matched(
        val displayPath: String,
        val lines: List<GrepMatchLine>,
        val matchCount: Int,
        val limitReached: Boolean,
        val linesTruncated: Boolean,
    ) : GrepResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : GrepResult
}

interface WorkspaceSearchOperations {
    /**
     * Lists entries in the workspace directory at [path], returning up to [limit] sorted entries.
     */
    suspend fun listDirectory(path: String, limit: Int): ListDirectoryResult

    /**
     * Finds workspace paths matching the glob [pattern] below directory [path], up to [limit] matches.
     * Sets [FindFilesResult.Found.limitReached] when there is at least one more match.
     */
    suspend fun findFiles(path: String, pattern: String, limit: Int): FindFilesResult

    /**
     * Searches UTF-8 text files at or below [GrepQuery.path] for lines matching [GrepQuery].
     * Sets [GrepResult.Matched.limitReached] when there is at least one more matching line.
     */
    suspend fun grepFiles(query: GrepQuery): GrepResult
}
