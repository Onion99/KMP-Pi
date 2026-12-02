package pi.tools

sealed interface WriteFileResult {
    data class Committed(
        val displayPath: String,
        val bytesWritten: Long,
        val created: Boolean,
    ) : WriteFileResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : WriteFileResult
}

sealed interface EditTransformResult {
    data class Updated(
        val newContent: String,
        val diff: String,
        val firstChangedLine: Int,
    ) : EditTransformResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
    ) : EditTransformResult
}

sealed interface EditFileResult {
    data class Committed(
        val displayPath: String,
        val bytesWritten: Long,
        val diff: String,
        val firstChangedLine: Int,
    ) : EditFileResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : EditFileResult
}

interface WorkspaceWriteOperations {
    /**
     * Atomically creates or overwrites the regular file at [path] with UTF-8 [content].
     */
    suspend fun writeFile(path: String, content: String): WriteFileResult

    /**
     * Atomically reads, transforms, and updates an existing regular UTF-8 file at [path]
     * under a per-path serialization lock and pre-commit conflict verification.
     */
    suspend fun editFile(
        path: String,
        transform: suspend (currentContent: String, displayPath: String) -> EditTransformResult,
    ): EditFileResult
}
