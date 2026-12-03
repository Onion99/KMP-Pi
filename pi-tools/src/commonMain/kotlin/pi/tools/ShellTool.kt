package pi.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentTool
import pi.agent.core.ToolContext
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.ToolDefinition
import pi.ai.ToolFailure

const val MAX_PROCESS_TIMEOUT_SECONDS: Double = 86_400.0

/**
 * Base workspace process tool executing commands through [WorkspaceProcessOperations]
 * with bounded tail output, live progress updates, and optional timeout enforcement.
 */
open class ShellTool(
    val shell: ShellKind,
    private val operations: WorkspaceProcessOperations,
    private val defaultTimeoutSeconds: Double? = null,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) : AgentTool {
    init {
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
        if (defaultTimeoutSeconds != null) {
            require(
                defaultTimeoutSeconds.isFinite() &&
                    defaultTimeoutSeconds > 0.0 &&
                    defaultTimeoutSeconds <= MAX_PROCESS_TIMEOUT_SECONDS,
            ) {
                "defaultTimeoutSeconds must be in (0, $MAX_PROCESS_TIMEOUT_SECONDS]"
            }
        }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = shell.toolName,
        description = "Execute a ${shell.displayName} command in the workspace root directory. " +
            "Returns stdout and stderr combined, truncated to the last $maxLines lines or " +
            "${formatSize(maxBytes.toLong())} (whichever is hit first). " +
            "Optionally specify a timeout in seconds.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("command") {
                    put("type", "string")
                    put("description", "${shell.displayName} command to execute in the workspace root")
                }
                putJsonObject("timeout") {
                    putJsonArray("type") {
                        add("number")
                        add("null")
                    }
                    put("exclusiveMinimum", 0)
                    put("maximum", MAX_PROCESS_TIMEOUT_SECONDS)
                    put("description", "Optional timeout in seconds")
                }
            }
            putJsonArray("required") { add("command") }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        validateAllowedParameters(arguments, ALLOWED_PARAMETERS)?.let { return it }
        validateCommandArgument(arguments)?.let { return it }
        validateOptionalPositiveDouble(arguments, "timeout", MAX_PROCESS_TIMEOUT_SECONDS)?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return shellFailure(ToolErrorCode.INVALID_ARGUMENTS, it, shell) }

        val command = (arguments.getValue("command") as JsonPrimitive).content
        val timeoutSeconds = positiveDoubleOrNull(arguments, "timeout") ?: defaultTimeoutSeconds
        val progressBuffer = RollingOutputBuffer(maxOf(doubledLimit(maxBytes), MIN_PROGRESS_BUFFER_BYTES))

        val result = try {
            operations.executeCommand(shell, command, timeoutSeconds) { chunk ->
                val appended = progressBuffer.append(chunk)
                if (appended.isEmpty()) return@executeCommand
                val progressTruncation = truncateTail(progressBuffer.currentText(), maxLines, maxBytes)
                val progressDetails = ShellToolDetails(
                    shell = shell,
                    command = command,
                    truncation = progressTruncation.takeIf { it.truncated },
                )
                context.reportProgress(
                    ToolResult(
                        content = listOf(ContentBlock.Text(progressTruncation.content)),
                        details = toolDetailsJson.encodeToJsonElement(progressDetails),
                    ),
                )
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return shellFailure(
                ToolErrorCode.EXECUTION_FAILED,
                failure.message ?: "Failed to execute ${shell.displayName} command",
                shell,
                command,
            )
        }

        return when (result) {
            is ProcessExecutionResult.Rejected -> shellFailure(result.code, result.message, shell, command)
            is ProcessExecutionResult.Completed -> formatCompletedResult(command, result)
            is ProcessExecutionResult.TimedOut -> formatTimedOutResult(command, result)
        }
    }

    private fun formatCompletedResult(
        command: String,
        result: ProcessExecutionResult.Completed,
    ): ToolResult {
        val formatted = formatBoundedOutput(
            rawOutput = result.output,
            totalOutputLines = result.totalOutputLines,
            totalOutputBytes = result.totalOutputBytes,
            captureTruncated = result.captureTruncated,
        )
        if (result.exitCode == 0) {
            val text = formatted.text.ifEmpty { "(no output)" }
            val details = ShellToolDetails(
                shell = shell,
                command = command,
                exitCode = 0,
                truncation = formatted.effectiveTruncation,
                totalOutputBytes = result.totalOutputBytes,
                captureTruncated = true.takeIf { result.captureTruncated },
            )
            return ToolResult(
                content = listOf(ContentBlock.Text(text)),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        val statusLine = "Command exited with code ${result.exitCode}"
        val text = joinSections(formatted.text, statusLine)
        val details = ShellToolDetails(
            shell = shell,
            command = command,
            exitCode = result.exitCode,
            truncation = formatted.effectiveTruncation,
            totalOutputBytes = result.totalOutputBytes,
            captureTruncated = true.takeIf { result.captureTruncated },
            errorCode = ToolErrorCode.EXECUTION_FAILED,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(text)),
            details = toolDetailsJson.encodeToJsonElement(details),
            failure = ToolFailure(ToolFailure.Kind.EXECUTION, statusLine),
        )
    }

    private fun formatTimedOutResult(
        command: String,
        result: ProcessExecutionResult.TimedOut,
    ): ToolResult {
        val formatted = formatBoundedOutput(
            rawOutput = result.output,
            totalOutputLines = result.totalOutputLines,
            totalOutputBytes = result.totalOutputBytes,
            captureTruncated = result.captureTruncated,
        )
        val statusLine = "Command timed out after ${formatTimeoutSeconds(result.timeoutSeconds)} seconds"
        val text = joinSections(formatted.text, statusLine)
        val details = ShellToolDetails(
            shell = shell,
            command = command,
            timedOut = true,
            truncation = formatted.effectiveTruncation,
            totalOutputBytes = result.totalOutputBytes,
            captureTruncated = true.takeIf { result.captureTruncated },
            errorCode = ToolErrorCode.EXECUTION_FAILED,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(text)),
            details = toolDetailsJson.encodeToJsonElement(details),
            failure = ToolFailure(ToolFailure.Kind.EXECUTION, statusLine),
        )
    }

    private fun formatBoundedOutput(
        rawOutput: String,
        totalOutputLines: Int,
        totalOutputBytes: Long,
        captureTruncated: Boolean,
    ): BoundedOutput {
        val normalized = rawOutput.replace("\r\n", "\n")
        val truncation = truncateTail(normalized, maxLines, maxBytes)
        val effectiveTruncated = truncation.truncated || captureTruncated
        if (!effectiveTruncated) {
            return BoundedOutput(truncation.content, null)
        }

        val actualTotalLines = maxOf(totalOutputLines, truncation.totalLines)
        val actualTotalBytes = maxOf(totalOutputBytes, truncation.totalBytes.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val effectiveTruncatedBy = truncation.truncatedBy ?: TruncatedBy.BYTES
        val effectiveTruncation = truncation.copy(
            truncated = true,
            truncatedBy = effectiveTruncatedBy,
            totalLines = actualTotalLines,
            totalBytes = actualTotalBytes,
        )

        val notice = if (truncation.lastLinePartial) {
            "[Showing last ${formatSize(truncation.outputBytes.toLong())} of line $actualTotalLines (${formatSize(maxBytes.toLong())} limit).]"
        } else {
            val startLine = (actualTotalLines - truncation.outputLines + 1).coerceAtLeast(1)
            when {
                truncation.truncated && truncation.truncatedBy == TruncatedBy.LINES ->
                    "[Showing lines $startLine-$actualTotalLines of $actualTotalLines ($maxLines line limit).]"
                truncation.truncated ->
                    "[Showing lines $startLine-$actualTotalLines of $actualTotalLines (${formatSize(maxBytes.toLong())} limit).]"
                else ->
                    "[Showing lines $startLine-$actualTotalLines of $actualTotalLines (output capture limit).]"
            }
        }

        val text = joinSections(truncation.content, notice)
        return BoundedOutput(text, effectiveTruncation)
    }

    private fun joinSections(prefix: String, suffix: String): String {
        if (prefix.isEmpty()) return suffix
        val separator = if (prefix.endsWith('\n')) "\n" else "\n\n"
        return "$prefix$separator$suffix"
    }

    private data class BoundedOutput(
        val text: String,
        val effectiveTruncation: TruncationResult?,
    )

    private companion object {
        const val MIN_PROGRESS_BUFFER_BYTES = 16 * 1024
        val ALLOWED_PARAMETERS = setOf("command", "timeout")

        fun formatTimeoutSeconds(seconds: Double): String {
            val asLong = seconds.toLong()
            return if (seconds == asLong.toDouble()) asLong.toString() else seconds.toString()
        }
    }
}

class BashTool(
    operations: WorkspaceProcessOperations,
    defaultTimeoutSeconds: Double? = null,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
) : ShellTool(
    shell = ShellKind.BASH,
    operations = operations,
    defaultTimeoutSeconds = defaultTimeoutSeconds,
    maxLines = maxLines,
    maxBytes = maxBytes,
)

class PowerShellTool(
    operations: WorkspaceProcessOperations,
    defaultTimeoutSeconds: Double? = null,
    maxLines: Int = DEFAULT_MAX_LINES,
    maxBytes: Int = DEFAULT_MAX_BYTES,
) : ShellTool(
    shell = ShellKind.POWERSHELL,
    operations = operations,
    defaultTimeoutSeconds = defaultTimeoutSeconds,
    maxLines = maxLines,
    maxBytes = maxBytes,
)
