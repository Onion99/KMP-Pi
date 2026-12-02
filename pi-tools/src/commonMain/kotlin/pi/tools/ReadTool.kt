package pi.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentTool
import pi.agent.core.ToolContext
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.ToolDefinition

interface ByteReadStream {
    /** Returns the next non-empty byte chunk, or null at EOF. */
    suspend fun readChunk(): ByteArray?

    suspend fun close()
}

sealed interface OpenReadResult {
    data class Opened(val displayPath: String, val stream: ByteReadStream) : OpenReadResult

    data class Rejected(
        val code: ToolErrorCode,
        val message: String,
        val displayPath: String? = null,
    ) : OpenReadResult
}

fun interface WorkspaceReadOperations {
    /** The caller closes the stream after receiving [OpenReadResult.Opened]. */
    suspend fun openRead(path: String): OpenReadResult
}

class ReadTool(
    private val operations: WorkspaceReadOperations,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) : AgentTool {
    init {
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    override val definition: ToolDefinition = ToolDefinition(
        name = "read",
        description = "Read the contents of a UTF-8 text file in the workspace. " +
            "Output is truncated to $maxLines lines or ${formatSize(maxBytes.toLong())} (whichever is hit first). " +
            "Use offset and limit for large files.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Path to the file to read (relative to workspace or inside workspace)")
                }
                putJsonObject("offset") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 1)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Line number to start reading from (1-indexed)")
                }
                putJsonObject("limit") {
                    putJsonArray("type") {
                        add("integer")
                        add("null")
                    }
                    put("minimum", 1)
                    put("maximum", Int.MAX_VALUE)
                    put("description", "Maximum number of lines to read")
                }
            }
            putJsonArray("required") { add("path") }
            put("additionalProperties", false)
        },
    )

    override fun validate(arguments: JsonObject): String? {
        for (key in arguments.keys) {
            if (key !in ALLOWED_PARAMETERS) return "Unknown parameter '$key'"
        }
        val pathElement = arguments["path"] ?: return "Missing required parameter 'path'"
        val pathPrimitive = pathElement as? JsonPrimitive
            ?: return "Parameter 'path' must be a string"
        if (!pathPrimitive.isString) return "Parameter 'path' must be a string"
        if (pathPrimitive.content.isBlank()) return "Parameter 'path' must not be blank"
        if (pathPrimitive.content.indexOf('\u0000') >= 0) return "Parameter 'path' must not contain NUL bytes"

        validatePositiveInt(arguments, "offset")?.let { return it }
        validatePositiveInt(arguments, "limit")?.let { return it }
        return null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        currentCoroutineContext().ensureActive()
        validate(arguments)?.let { return readFailure(ToolErrorCode.INVALID_ARGUMENTS, it) }

        val rawPath = (arguments.getValue("path") as JsonPrimitive).content
        val offset = positiveIntOrNull(arguments, "offset")
        val limit = positiveIntOrNull(arguments, "limit")
        val startLine = (offset ?: 1) - 1

        return when (val opened = operations.openRead(rawPath)) {
            is OpenReadResult.Rejected -> readFailure(opened.code, opened.message, opened.displayPath)
            is OpenReadResult.Opened -> readFromStream(opened, rawPath, offset, startLine, limit)
        }
    }

    private suspend fun readFromStream(
        opened: OpenReadResult.Opened,
        rawPath: String,
        offset: Int?,
        startLine: Int,
        limit: Int?,
    ): ToolResult {
        val selected = try {
            val lines = try {
                readSelectedLines(opened.stream, startLine, limit)
            } catch (failure: Throwable) {
                opened.stream.closeAfterFailure(failure)
                throw failure
            }
            withContext(NonCancellable) { opened.stream.close() }
            currentCoroutineContext().ensureActive()
            lines
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: CharacterCodingException) {
            return readFailure(
                ToolErrorCode.EXECUTION_FAILED,
                "File '$rawPath' is not valid UTF-8 text",
                opened.displayPath,
            )
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            return readFailure(
                ToolErrorCode.EXECUTION_FAILED,
                failure.message ?: "Failed to read '$rawPath'",
                opened.displayPath,
            )
        }

        if (selected.totalFileLines == 0) {
            if (offset != null && offset > 1) {
                return readFailure(
                    ToolErrorCode.INVALID_ARGUMENTS,
                    "Offset $offset is beyond end of file (0 lines total)",
                    opened.displayPath,
                    totalLines = 0,
                )
            }
            val details = ReadToolDetails(path = opened.displayPath, totalLines = 0)
            return ToolResult(
                content = listOf(ContentBlock.Text("")),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        if (startLine >= selected.totalFileLines) {
            return readFailure(
                ToolErrorCode.INVALID_ARGUMENTS,
                "Offset ${startLine + 1} is beyond end of file (${selected.totalFileLines} lines total)",
                opened.displayPath,
                totalLines = selected.totalFileLines,
            )
        }

        return formatSuccessResult(opened.displayPath, startLine, limit, selected)
    }

    private fun formatSuccessResult(
        displayPath: String,
        startLine: Int,
        limit: Int?,
        selected: SelectedStreamLines,
    ): ToolResult {
        val startLineDisplay = startLine + 1
        val truncation = selected.truncation
        val totalFileLines = selected.totalFileLines

        if (truncation.firstLineExceedsLimit) {
            val message = "[Line $startLineDisplay is ${formatSize(selected.firstLineBytes)}, " +
                "exceeds ${formatSize(maxBytes.toLong())} limit.]"
            val details = ReadToolDetails(
                path = displayPath,
                truncation = truncation,
                totalLines = totalFileLines,
                startLine = startLineDisplay,
            )
            return ToolResult(
                content = listOf(ContentBlock.Text(message)),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        val endLineDisplay = startLine + truncation.outputLines
        if (truncation.truncated && truncation.outputLines < truncation.totalLines) {
            val nextOffset = endLineDisplay + 1
            val notice = when (truncation.truncatedBy) {
                TruncatedBy.LINES ->
                    "[Showing lines $startLineDisplay-$endLineDisplay of $totalFileLines. Use offset=$nextOffset to continue.]"
                TruncatedBy.BYTES, null ->
                    "[Showing lines $startLineDisplay-$endLineDisplay of $totalFileLines (${formatSize(maxBytes.toLong())} limit). Use offset=$nextOffset to continue.]"
            }
            val outputText = "${truncation.content}\n\n$notice"
            val details = ReadToolDetails(
                path = displayPath,
                truncation = truncation,
                totalLines = totalFileLines,
                startLine = startLineDisplay,
                endLine = endLineDisplay,
            )
            return ToolResult(
                content = listOf(ContentBlock.Text(outputText)),
                details = toolDetailsJson.encodeToJsonElement(details),
            )
        }

        val outputText = if (limit != null && endLineDisplay < totalFileLines) {
            val remaining = totalFileLines - endLineDisplay
            val nextOffset = endLineDisplay + 1
            "${truncation.content}\n\n[$remaining more lines in file. Use offset=$nextOffset to continue.]"
        } else {
            truncation.content
        }
        val details = ReadToolDetails(
            path = displayPath,
            truncation = truncation.takeIf { it.truncated },
            totalLines = totalFileLines,
            startLine = startLineDisplay,
            endLine = endLineDisplay,
        )
        return ToolResult(
            content = listOf(ContentBlock.Text(outputText)),
            details = toolDetailsJson.encodeToJsonElement(details),
        )
    }

    private suspend fun readSelectedLines(
        stream: ByteReadStream,
        startLine: Int,
        limit: Int?,
    ): SelectedStreamLines {
        val endLine = if (limit == null) Long.MAX_VALUE else startLine.toLong() + limit.toLong()
        val decoder = Utf8ChunkDecoder()
        val collector = StreamingLineCollector(startLine, endLine, maxLines, maxBytes)

        while (true) {
            currentCoroutineContext().ensureActive()
            val chunk = stream.readChunk() ?: break
            if (chunk.isEmpty()) continue
            collector.accept(decoder.decode(chunk))
        }
        val tail = decoder.finish()
        if (tail.isNotEmpty()) collector.accept(tail)
        return collector.finish()
    }

    private companion object {
        val ALLOWED_PARAMETERS = setOf("path", "offset", "limit")
    }
}

internal suspend fun ByteReadStream.closeAfterFailure(failure: Throwable) = withContext(NonCancellable) {
    try {
        close()
    } catch (closeFailure: Exception) {
        if (failure !== closeFailure) failure.addSuppressed(closeFailure)
    }
}

private class StreamingLineCollector(
    private val startLine: Int,
    private val endLine: Long,
    private val maxLines: Int,
    private val maxBytes: Int,
) {
    private val outputLines = mutableListOf<String>()
    private var outputBytes = 0
    private var selectedLines = 0
    private var selectedBytes = 0L
    private var firstLineBytes = 0L
    private var truncated = false
    private var truncatedBy: TruncatedBy? = null
    private var firstLineExceedsLimit = false
    private var currentLineIndex = 0
    private var currentLineText: StringBuilder? = StringBuilder()
    private var currentLineBytes = 0L
    private var sawAnyChar = false
    private var endedWithNewline = false

    fun accept(text: String) {
        if (text.isEmpty()) return
        sawAnyChar = true
        var cursor = 0
        while (cursor < text.length) {
            val newline = text.indexOf('\n', cursor)
            if (newline == -1) {
                appendSegment(text, cursor, text.length)
                endedWithNewline = false
                break
            }
            if (newline > cursor) appendSegment(text, cursor, newline)
            completeLine()
            endedWithNewline = true
            cursor = newline + 1
        }
    }

    fun finish(): SelectedStreamLines {
        if (sawAnyChar && !endedWithNewline) {
            completeLine()
        }
        val selectedTrailingNewline = endedWithNewline && startLine == 0 && endLine == Long.MAX_VALUE
        val includeTrailingNewline = selectedTrailingNewline && !truncated && outputBytes < maxBytes
        if (selectedTrailingNewline) {
            selectedBytes++
            if (!truncated && !includeTrailingNewline) {
                truncated = true
                truncatedBy = TruncatedBy.BYTES
            }
        }

        val content = outputLines.joinToString("\n", postfix = if (includeTrailingNewline) "\n" else "")
        val finalOutputBytes = if (includeTrailingNewline) outputBytes + 1 else outputBytes
        val truncation = TruncationResult(
            content = content,
            truncated = truncated,
            truncatedBy = truncatedBy,
            totalLines = selectedLines,
            totalBytes = selectedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            outputLines = outputLines.size,
            outputBytes = finalOutputBytes,
            firstLineExceedsLimit = firstLineExceedsLimit,
            maxLines = maxLines,
            maxBytes = maxBytes,
        )
        return SelectedStreamLines(currentLineIndex, truncation, firstLineBytes)
    }

    private fun appendSegment(source: String, start: Int, end: Int) {
        val selected = currentLineIndex.toLong() in startLine until endLine
        if (!selected) return

        val segment = source.substring(start, end)
        val segmentBytes = segment.utf8ByteLength()
        currentLineBytes += segmentBytes

        val builder = currentLineText ?: return
        val maxLineBudget = if (selectedLines == 0) maxBytes else maxBytes - outputBytes - 1
        if (currentLineBytes <= maxLineBudget) {
            builder.append(segment)
        } else {
            // Stop buffering over-budget lines while still counting remaining lines/bytes.
            currentLineText = null
        }
    }

    private fun completeLine() {
        check(currentLineIndex < Int.MAX_VALUE) { "The file exceeds the supported line count" }
        val lineIndex = currentLineIndex.toLong()
        currentLineIndex++

        if (lineIndex in startLine until endLine) {
            selectedLines++
            selectedBytes += currentLineBytes + if (selectedLines > 1) 1 else 0

            if (!truncated) {
                if (selectedLines == 1) {
                    firstLineBytes = currentLineBytes
                    if (currentLineBytes > maxBytes) {
                        firstLineExceedsLimit = true
                        truncated = true
                        truncatedBy = TruncatedBy.BYTES
                    } else {
                        outputLines.add(currentLineText?.toString().orEmpty())
                        outputBytes = currentLineBytes.toInt()
                    }
                } else if (outputLines.size >= maxLines) {
                    truncated = true
                    truncatedBy = TruncatedBy.LINES
                } else {
                    val addedBytes = 1 + currentLineBytes
                    if (addedBytes > maxBytes - outputBytes) {
                        truncated = true
                        truncatedBy = TruncatedBy.BYTES
                    } else {
                        outputLines.add(currentLineText?.toString().orEmpty())
                        outputBytes += addedBytes.toInt()
                    }
                }
            }
        }

        currentLineBytes = 0L
        val nextSelected = currentLineIndex.toLong() in startLine until endLine && !truncated
        currentLineText = if (nextSelected) StringBuilder() else null
    }
}

private data class SelectedStreamLines(
    val totalFileLines: Int,
    val truncation: TruncationResult,
    val firstLineBytes: Long,
)

internal class Utf8ChunkDecoder {
    private val carry = ByteArray(4)
    private var carryLength = 0

    fun decode(chunk: ByteArray): String {
        val combined = if (carryLength == 0) {
            chunk
        } else {
            ByteArray(carryLength + chunk.size).also { merged ->
                carry.copyInto(merged, 0, 0, carryLength)
                chunk.copyInto(merged, carryLength)
            }
        }
        val tailLength = incompleteUtf8TailLength(combined)
        val decodeEnd = combined.size - tailLength
        carryLength = tailLength
        if (tailLength > 0) {
            combined.copyInto(carry, 0, decodeEnd, combined.size)
        }
        if (decodeEnd == 0) return ""
        return combined.decodeToString(0, decodeEnd, throwOnInvalidSequence = true)
    }

    fun finish(): String {
        if (carryLength == 0) return ""
        val remaining = carryLength
        carryLength = 0
        return carry.decodeToString(0, remaining, throwOnInvalidSequence = true)
    }

    private fun incompleteUtf8TailLength(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        val last = bytes[bytes.lastIndex].toInt() and 0xFF
        if ((last and 0x80) == 0) return 0

        var leadIndex = bytes.lastIndex
        var continuationCount = 0
        while (leadIndex >= 0 && continuationCount < 3 && (bytes[leadIndex].toInt() and 0xC0) == 0x80) {
            leadIndex--
            continuationCount++
        }
        if (leadIndex < 0) return 0

        val lead = bytes[leadIndex].toInt() and 0xFF
        val expectedLength = when {
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> 1
        }
        val available = bytes.size - leadIndex
        return if (expectedLength > 1 && available < expectedLength) available else 0
    }
}

private fun validatePositiveInt(arguments: JsonObject, name: String): String? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return "Parameter '$name' must be a positive integer"
    if (primitive.isString) return "Parameter '$name' must be a positive integer"
    val value = primitive.intOrNull ?: return "Parameter '$name' must be a positive integer"
    if (value < 1) return "Parameter '$name' must be >= 1"
    return null
}

private fun positiveIntOrNull(arguments: JsonObject, name: String): Int? {
    val element = arguments[name] ?: return null
    if (element is JsonNull) return null
    return (element as JsonPrimitive).intOrNull
}
