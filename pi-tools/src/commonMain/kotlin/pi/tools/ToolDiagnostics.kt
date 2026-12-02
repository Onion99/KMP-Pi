package pi.tools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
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
enum class ShellKind(val toolName: String, val displayName: String) {
    @SerialName("bash")
    BASH("bash", "Bash"),

    @SerialName("powershell")
    POWERSHELL("powershell", "PowerShell"),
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

@Serializable
data class ShellToolDetails(
    val shell: ShellKind? = null,
    val command: String? = null,
    val exitCode: Int? = null,
    val timedOut: Boolean? = null,
    val truncation: TruncationResult? = null,
    val totalOutputBytes: Long? = null,
    val captureTruncated: Boolean? = null,
    val errorCode: ToolErrorCode? = null,
)

@Serializable
data class LsToolDetails(
    val path: String? = null,
    val entryCount: Int? = null,
    val entryLimitReached: Int? = null,
    val truncation: TruncationResult? = null,
    val errorCode: ToolErrorCode? = null,
)

@Serializable
data class FindToolDetails(
    val path: String? = null,
    val pattern: String? = null,
    val matchCount: Int? = null,
    val resultLimitReached: Int? = null,
    val truncation: TruncationResult? = null,
    val errorCode: ToolErrorCode? = null,
)

@Serializable
data class GrepToolDetails(
    val path: String? = null,
    val pattern: String? = null,
    val matchCount: Int? = null,
    val matchLimitReached: Int? = null,
    val linesTruncated: Boolean? = null,
    val truncation: TruncationResult? = null,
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

internal fun shellFailure(
    code: ToolErrorCode,
    message: String,
    shell: ShellKind? = null,
    command: String? = null,
): ToolResult = toolFailure(code, message, ShellToolDetails(shell = shell, command = command, errorCode = code))

internal fun lsFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
): ToolResult = toolFailure(code, message, LsToolDetails(path = path, errorCode = code))

internal fun findFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
    pattern: String? = null,
): ToolResult = toolFailure(code, message, FindToolDetails(path = path, pattern = pattern, errorCode = code))

internal fun grepFailure(
    code: ToolErrorCode,
    message: String,
    path: String? = null,
    pattern: String? = null,
): ToolResult = toolFailure(code, message, GrepToolDetails(path = path, pattern = pattern, errorCode = code))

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

internal fun validateNonBlankSafeString(arguments: JsonObject, name: String): String? {
    validateRequiredString(arguments, name)?.let { return it }
    val value = (arguments.getValue(name) as JsonPrimitive).content
    if (value.isBlank()) return "Parameter '$name' must not be blank"
    if (value.indexOf('\u0000') >= 0) return "Parameter '$name' must not contain NUL bytes"
    return null
}

internal fun validateRequiredNonEmptySafeString(arguments: JsonObject, name: String): String? {
    validateRequiredString(arguments, name)?.let { return it }
    val value = (arguments.getValue(name) as JsonPrimitive).content
    if (value.isEmpty()) return "Parameter '$name' must not be empty"
    if (value.indexOf('\u0000') >= 0) return "Parameter '$name' must not contain NUL bytes"
    return null
}

internal fun validateOptionalNonBlankSafeString(arguments: JsonObject, name: String): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be a string"
    if (!primitive.isString) return "Parameter '$name' must be a string"
    val value = primitive.content
    if (value.isBlank()) return "Parameter '$name' must not be blank"
    if (value.indexOf('\u0000') >= 0) return "Parameter '$name' must not contain NUL bytes"
    return null
}

internal fun optionalStringOrNull(arguments: JsonObject, name: String): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

internal fun validatePathArgument(arguments: JsonObject): String? =
    validateNonBlankSafeString(arguments, "path")

internal fun validateCommandArgument(arguments: JsonObject): String? =
    validateNonBlankSafeString(arguments, "command")

internal fun validateOptionalInt(
    arguments: JsonObject,
    name: String,
    minValue: Int,
    maxValue: Int = Int.MAX_VALUE,
): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val expected = if (minValue >= 1) "a positive integer" else "an integer"
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be $expected"
    if (primitive.isString || primitive.booleanOrNull != null) {
        return "Parameter '$name' must be $expected"
    }
    val value = primitive.intOrNull ?: return "Parameter '$name' must be $expected"
    if (value < minValue) return "Parameter '$name' must be >= $minValue"
    if (value > maxValue) return "Parameter '$name' must be <= $maxValue"
    return null
}

internal fun optionalIntOrNull(arguments: JsonObject, name: String): Int? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString || primitive.booleanOrNull != null) return null
    return primitive.intOrNull
}

internal fun validateOptionalBoolean(arguments: JsonObject, name: String): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be a boolean"
    if (primitive.isString || primitive.booleanOrNull == null) {
        return "Parameter '$name' must be a boolean"
    }
    return null
}

internal fun optionalBooleanOrNull(arguments: JsonObject, name: String): Boolean? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.booleanOrNull
}

internal data class BoundedSearchOutput(
    val text: String,
    val truncation: TruncationResult?,
)

internal fun formatBoundedSearchOutput(
    rawText: String,
    maxLines: Int,
    maxBytes: Int,
    notices: List<String> = emptyList(),
): BoundedSearchOutput {
    val truncation = truncateHead(rawText, maxLines = maxLines, maxBytes = maxBytes)
    val allNotices = buildList {
        addAll(notices)
        if (truncation.firstLineExceedsLimit) {
            add("[First line exceeds ${formatSize(maxBytes.toLong())} limit.]")
        } else if (truncation.truncated) {
            when (truncation.truncatedBy) {
                TruncatedBy.LINES -> add("[$maxLines line limit reached]")
                TruncatedBy.BYTES, null -> add("[${formatSize(maxBytes.toLong())} limit reached]")
            }
        }
    }
    val text = when {
        allNotices.isEmpty() -> truncation.content
        truncation.content.isEmpty() -> allNotices.joinToString(" ")
        else -> "${truncation.content}\n\n${allNotices.joinToString(" ")}"
    }
    return BoundedSearchOutput(
        text = text,
        truncation = truncation.takeIf { it.truncated },
    )
}

internal fun doubledLimit(limit: Int): Int =
    (limit.toLong() * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

internal fun validateOptionalPositiveDouble(
    arguments: JsonObject,
    name: String,
    maxValue: Double,
): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be a positive number"
    if (primitive.isString || primitive.booleanOrNull != null) {
        return "Parameter '$name' must be a positive number"
    }
    val value = primitive.doubleOrNull ?: return "Parameter '$name' must be a positive number"
    if (!value.isFinite() || value <= 0.0) {
        return "Parameter '$name' must be > 0"
    }
    if (value > maxValue) {
        return "Parameter '$name' must be <= $maxValue"
    }
    return null
}

internal fun positiveDoubleOrNull(arguments: JsonObject, name: String): Double? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString || primitive.booleanOrNull != null) return null
    return primitive.doubleOrNull
}
