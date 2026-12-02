package pi.tools

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

const val MAX_GREP_LINE_CHARS: Int = 500

internal sealed interface GrepRegexResult {
    data class Valid(val regex: Regex) : GrepRegexResult
    data class Invalid(val message: String) : GrepRegexResult
}

internal fun compileGrepRegex(pattern: String, ignoreCase: Boolean, literal: Boolean): GrepRegexResult {
    val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
    val compiledPattern = if (literal) Regex.escape(pattern) else pattern
    return try {
        GrepRegexResult.Valid(Regex(compiledPattern, options))
    } catch (failure: IllegalArgumentException) {
        GrepRegexResult.Invalid("Invalid regular expression '$pattern': ${failure.message ?: "syntax error"}")
    }
}

internal data class TruncatedGrepLine(val text: String, val truncated: Boolean)

internal fun truncateGrepLine(line: String, maxChars: Int = MAX_GREP_LINE_CHARS): TruncatedGrepLine {
    require(maxChars > 0) { "maxChars must be positive" }
    if (line.length <= maxChars) return TruncatedGrepLine(line, truncated = false)
    return TruncatedGrepLine("${line.take(maxChars)} ... [truncated]", truncated = true)
}

internal sealed interface GrepStreamOutcome {
    data class Scanned(
        val lines: List<GrepMatchLine>,
        val matchCount: Int,
        val linesTruncated: Boolean,
    ) : GrepStreamOutcome

    data object SkippedBinary : GrepStreamOutcome
}

/**
 * Streams a UTF-8 file from [stream], skips binary or invalid UTF-8 inputs, and emits
 * formatted match and optional context lines up to [remainingMatchBudget] matches.
 */
internal suspend fun scanGrepStream(
    stream: ByteReadStream,
    filePath: String,
    regex: Regex,
    contextLines: Int,
    remainingMatchBudget: Int,
    maxLineChars: Int = MAX_GREP_LINE_CHARS,
): GrepStreamOutcome {
    require(contextLines >= 0) { "contextLines must be non-negative" }
    require(remainingMatchBudget > 0) { "remainingMatchBudget must be positive" }

    val state = GrepFileLineState(filePath, regex, contextLines, remainingMatchBudget, maxLineChars)
    val decoder = Utf8ChunkDecoder(throwOnInvalidSequence = true)

    var primaryFailure: Throwable? = null
    try {
        while (!state.shouldStopReading()) {
            currentCoroutineContext().ensureActive()
            val chunk = stream.readChunk() ?: break
            if (chunk.isEmpty()) continue
            if (chunk.indexOf(0.toByte()) >= 0) {
                return GrepStreamOutcome.SkippedBinary
            }
            val text = decoder.decode(chunk)
            if (text.isNotEmpty()) {
                state.acceptText(text)
            }
        }
        if (!state.shouldStopReading()) {
            val tail = decoder.finish()
            if (tail.isNotEmpty()) {
                state.acceptText(tail)
            }
            state.finish()
        }
    } catch (_: CharacterCodingException) {
        return GrepStreamOutcome.SkippedBinary
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        withContext(NonCancellable) {
            try {
                stream.close()
            } catch (closeFailure: Exception) {
                val primary = primaryFailure
                if (primary != null) {
                    if (primary !== closeFailure) primary.addSuppressed(closeFailure)
                } else {
                    throw closeFailure
                }
            }
        }
    }
    currentCoroutineContext().ensureActive()

    return GrepStreamOutcome.Scanned(
        lines = state.emitted,
        matchCount = state.matchesFound,
        linesTruncated = state.linesTruncated,
    )
}

private class GrepFileLineState(
    private val filePath: String,
    private val regex: Regex,
    private val contextLines: Int,
    private val remainingMatchBudget: Int,
    private val maxLineChars: Int,
) {
    val emitted = mutableListOf<GrepMatchLine>()
    var matchesFound = 0
        private set
    var linesTruncated = false
        private set

    private val beforeContext = ArrayDeque<GrepMatchLine>()
    private var currentLine = StringBuilder()
    private var lineNumber = 0
    private var lastEmittedLineNumber = 0
    private var afterContextRemaining = 0
    private var sawAnyChar = false
    private var endedWithNewline = false

    fun shouldStopReading(): Boolean = matchesFound >= remainingMatchBudget && afterContextRemaining == 0

    fun acceptText(text: String) {
        sawAnyChar = true
        var cursor = 0
        while (cursor < text.length && !shouldStopReading()) {
            val newline = text.indexOf('\n', cursor)
            if (newline == -1) {
                currentLine.append(text, cursor, text.length)
                endedWithNewline = false
                break
            }
            if (newline > cursor) {
                currentLine.append(text, cursor, newline)
            }
            completeLine()
            endedWithNewline = true
            cursor = newline + 1
        }
    }

    fun finish() {
        if (sawAnyChar && !endedWithNewline && !shouldStopReading()) {
            completeLine()
        }
    }

    private fun completeLine() {
        lineNumber++
        val rawLine = if (currentLine.isNotEmpty() && currentLine[currentLine.lastIndex] == '\r') {
            currentLine.substring(0, currentLine.length - 1)
        } else {
            currentLine.toString()
        }
        currentLine.setLength(0)

        val isMatch = matchesFound < remainingMatchBudget && regex.containsMatchIn(rawLine)
        if (isMatch) {
            val formatted = truncateGrepLine(rawLine, maxLineChars)
            if (formatted.truncated) linesTruncated = true
            while (beforeContext.isNotEmpty()) {
                val ctx = beforeContext.removeFirst()
                if (ctx.lineNumber > lastEmittedLineNumber) {
                    emitted.add(ctx)
                    lastEmittedLineNumber = ctx.lineNumber
                }
            }
            emitted.add(GrepMatchLine(filePath, lineNumber, formatted.text, isMatch = true))
            lastEmittedLineNumber = lineNumber
            matchesFound++
            afterContextRemaining = contextLines
            return
        }

        if (afterContextRemaining > 0) {
            val formatted = truncateGrepLine(rawLine, maxLineChars)
            if (formatted.truncated) linesTruncated = true
            if (lineNumber > lastEmittedLineNumber) {
                emitted.add(GrepMatchLine(filePath, lineNumber, formatted.text, isMatch = false))
                lastEmittedLineNumber = lineNumber
            }
            afterContextRemaining--
            return
        }

        if (contextLines > 0 && matchesFound < remainingMatchBudget) {
            val formatted = truncateGrepLine(rawLine, maxLineChars)
            if (formatted.truncated) linesTruncated = true
            beforeContext.addLast(GrepMatchLine(filePath, lineNumber, formatted.text, isMatch = false))
            while (beforeContext.size > contextLines) {
                beforeContext.removeFirst()
            }
        }
    }
}
