package pi.provider.http

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import pi.ai.ModelFailure

private const val MAX_EVENT_SIZE = 1024 * 1024

internal class SseEventReader(private val channel: ByteReadChannel, private val expectedLength: Long? = null) {
    private val buffer = ByteArray(8192)
    private var offset = 0
    private var limit = 0
    private var lineBuffer = ByteArray(256)
    private var firstLine = true
    private var skipLineFeed = false
    private var bytesRead = 0L

    suspend fun nextData(): String? {
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val rawLine = readLine()
            if (rawLine == null) {
                if (hasData) invalidResponse("The SSE stream ended before an event was delimited")
                return null
            }
            val line = if (firstLine) rawLine.removePrefix("\uFEFF") else rawLine
            firstLine = false
            if (line.isEmpty()) {
                if (hasData) return data.toString()
                continue
            }
            if (line != "data" && !line.startsWith("data:")) continue
            if (hasData) data.append('\n')
            val value = line.substringAfter(':', "").removePrefix(" ")
            if (data.length + value.length > MAX_EVENT_SIZE) invalidResponse("The SSE event exceeded the size limit")
            data.append(value)
            hasData = true
        }
    }

    private suspend fun readLine(): String? {
        var size = 0
        while (true) {
            if (offset == limit) {
                val count = channel.readAvailable(buffer)
                if (count < 0) {
                    channel.closedCause?.let { throw it }
                    if (expectedLength != null && bytesRead < expectedLength) {
                        throw ChatCompletionFailure(ModelFailure.Stream("The Chat Completions response body ended unexpectedly"))
                    }
                    if (size > 0) invalidResponse("The SSE stream ended in the middle of a line")
                    return null
                }
                bytesRead += count
                offset = 0
                limit = count
                if (count == 0) continue
            }
            val byte = buffer[offset++]
            if (skipLineFeed) {
                skipLineFeed = false
                if (byte == '\n'.code.toByte()) continue
            }
            if (byte == '\n'.code.toByte() || byte == '\r'.code.toByte()) {
                skipLineFeed = byte == '\r'.code.toByte()
                return try {
                    lineBuffer.decodeToString(endIndex = size, throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    invalidResponse("The SSE stream contained invalid UTF-8")
                }
            }
            if (size == MAX_EVENT_SIZE) invalidResponse("The SSE line exceeded the size limit")
            if (size == lineBuffer.size) lineBuffer = lineBuffer.copyOf(lineBuffer.size * 2)
            lineBuffer[size++] = byte
        }
    }
}
