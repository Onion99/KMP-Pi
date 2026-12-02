package pi.tools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.ToolFailure

@Serializable
enum class ToolErrorCode {
    @SerialName("not_found")
    NOT_FOUND,

    @SerialName("invalid_arguments")
    INVALID_ARGUMENTS,

    @SerialName("policy_denied")
    POLICY_DENIED,

    @SerialName("file_conflict")
    FILE_CONFLICT,

    @SerialName("execution_failed")
    EXECUTION_FAILED,
}

@Serializable
data class ReadToolDetails(
    val path: String? = null,
    val truncation: TruncationResult? = null,
    val errorCode: ToolErrorCode? = null,
    val totalLines: Int? = null,
    val startLine: Int? = null,
    val endLine: Int? = null,
)

internal val toolDetailsJson = Json {
    encodeDefaults = false
    explicitNulls = false
}

internal fun ToolErrorCode.toFailureKind(): ToolFailure.Kind = when (this) {
    ToolErrorCode.INVALID_ARGUMENTS -> ToolFailure.Kind.INVALID_ARGUMENTS
    ToolErrorCode.NOT_FOUND,
    ToolErrorCode.POLICY_DENIED,
    ToolErrorCode.FILE_CONFLICT,
    ToolErrorCode.EXECUTION_FAILED,
    -> ToolFailure.Kind.EXECUTION
}

internal fun readFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
    totalLines: Int? = null,
): ToolResult {
    val details = ReadToolDetails(path = path, errorCode = code, totalLines = totalLines)
    return ToolResult(
        content = listOf(ContentBlock.Text(message)),
        details = toolDetailsJson.encodeToJsonElement(details),
        failure = ToolFailure(code.toFailureKind(), message),
    )
}
