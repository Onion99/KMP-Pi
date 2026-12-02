package pi.tools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

@Serializable
data class WriteToolDetails(
    val path: String? = null,
    val bytesWritten: Long? = null,
    val created: Boolean? = null,
    val errorCode: ToolErrorCode? = null,
)

@Serializable
data class EditToolDetails(
    val path: String? = null,
    val diff: String? = null,
    val firstChangedLine: Int? = null,
    val bytesWritten: Long? = null,
    val errorCode: ToolErrorCode? = null,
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

internal inline fun <reified T> toolFailure(
    code: ToolErrorCode,
    message: String,
    details: T,
): ToolResult = ToolResult(
    content = listOf(ContentBlock.Text(message)),
    details = toolDetailsJson.encodeToJsonElement(details),
    failure = ToolFailure(code.toFailureKind(), message),
)

internal fun readFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
    totalLines: Int? = null,
): ToolResult = toolFailure(code, message, ReadToolDetails(path = path, errorCode = code, totalLines = totalLines))

internal fun writeFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
): ToolResult = toolFailure(code, message, WriteToolDetails(path = path, errorCode = code))

internal fun editFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
): ToolResult = toolFailure(code, message, EditToolDetails(path = path, errorCode = code))

internal fun validateAllowedParameters(arguments: JsonObject, allowed: Set<String>): String? {
    for (key in arguments.keys) {
        if (key !in allowed) return "Unknown parameter '$key'"
    }
    return null
}

internal fun validateRequiredString(arguments: JsonObject, name: String): String? {
    val element = arguments[name] ?: return "Missing required parameter '$name'"
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be a string"
    if (!primitive.isString) return "Parameter '$name' must be a string"
    return null
}

internal fun validatePathArgument(arguments: JsonObject): String? {
    validateRequiredString(arguments, "path")?.let { return it }
    val value = (arguments.getValue("path") as JsonPrimitive).content
    if (value.isBlank()) return "Parameter 'path' must not be blank"
    if (value.indexOf('\u0000') >= 0) return "Parameter 'path' must not contain NUL bytes"
    return null
}
