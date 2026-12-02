package pi.tools

internal const val DEFAULT_DIFF_CONTEXT_LINES: Int = 4
private const val MAX_LCS_CELLS: Int = 65_536
private const val NO_NEWLINE_MARKER: String = "\\ No newline at end of file"

internal data class EditDiffResult(
    val diff: String,
    val firstChangedLine: Int,
)

private enum class DiffOpKind { EQUAL, DELETE, INSERT }

private data class DiffOp(val kind: DiffOpKind, val line: String)

internal fun computeEditDiff(
    displayPath: String,
    oldContent: String,
    newContent: String,
    matchStart: Int,
    oldMatchLength: Int,
    newMatchLength: Int,
    contextLines: Int = DEFAULT_DIFF_CONTEXT_LINES,
    maxDiffBytes: Int = DEFAULT_MAX_BYTES,
): EditDiffResult {
    val sliceStart = if (matchStart == 0) 0 else oldContent.lastIndexOf('\n', matchStart - 1) + 1
    val prefixLineStart = countNewlines(oldContent, 0, sliceStart)
    val matchEndOld = matchStart + oldMatchLength
    val sliceEndOld = if (matchEndOld >= oldContent.length) oldContent.length else lineEndExclusive(oldContent, matchEndOld)
    val tailLength = oldContent.length - sliceEndOld
    val sliceEndNew = newContent.length - tailLength

    val oldSlice = oldContent.substring(sliceStart, sliceEndOld)
    val newSlice = newContent.substring(sliceStart, sliceEndNew)
    val oldSliceLines = splitSliceLines(oldSlice)
    val newSliceLines = splitSliceLines(newSlice)

    val sliceReachesEof = sliceEndOld == oldContent.length
    val oldLacksEofNl = sliceReachesEof && oldContent.isNotEmpty() && !oldContent.endsWith('\n')
    val newLacksEofNl = sliceReachesEof && newContent.isNotEmpty() && !newContent.endsWith('\n')
    val eofNewlineDiffers = oldLacksEofNl != newLacksEofNl

    var commonPrefix = 0
    val minSize = minOf(oldSliceLines.size, newSliceLines.size)
    while (commonPrefix < minSize && oldSliceLines[commonPrefix] == newSliceLines[commonPrefix]) {
        val atOldEofLine = sliceReachesEof && oldLacksEofNl &&
            commonPrefix == oldSliceLines.lastIndex && newSliceLines.size > oldSliceLines.size
        val atNewEofLine = sliceReachesEof && newLacksEofNl &&
            commonPrefix == newSliceLines.lastIndex && oldSliceLines.size > newSliceLines.size
        val isLastBoth = commonPrefix == oldSliceLines.lastIndex && commonPrefix == newSliceLines.lastIndex
        if ((eofNewlineDiffers && isLastBoth) || atOldEofLine || atNewEofLine) break
        commonPrefix++
    }

    var commonSuffix = 0
    if (!eofNewlineDiffers) {
        while (commonSuffix < (oldSliceLines.size - commonPrefix) &&
            commonSuffix < (newSliceLines.size - commonPrefix) &&
            oldSliceLines[oldSliceLines.lastIndex - commonSuffix] == newSliceLines[newSliceLines.lastIndex - commonSuffix]
        ) {
            commonSuffix++
        }
    }

    val oldCore = oldSliceLines.subList(commonPrefix, oldSliceLines.size - commonSuffix)
    val newCore = newSliceLines.subList(commonPrefix, newSliceLines.size - commonSuffix)
    val coreStartLine = prefixLineStart + commonPrefix

    val beforeContext = collectBeforeContext(oldContent, sliceStart, oldSliceLines, commonPrefix, contextLines)
    val afterCollected = collectAfterContext(
        oldContent,
        sliceEndOld,
        oldSliceLines,
        commonSuffix,
        contextLines,
    )
    val afterContext = afterCollected.lines

    val coreAtEof = commonSuffix == 0 && sliceReachesEof
    val coreOldLacksEofNl = coreAtEof && oldLacksEofNl
    val coreNewLacksEofNl = coreAtEof && newLacksEofNl

    val ops = buildCoreOps(
        oldCore = oldCore,
        newCore = newCore,
        oldLacksEofNl = coreOldLacksEofNl,
        newLacksEofNl = coreNewLacksEofNl,
        coreAtEof = coreAtEof,
    )
    val firstChangedLine = computeFirstChangedLine(coreStartLine, ops, newCore.isEmpty(), afterContext.isEmpty())

    val oldCount = beforeContext.size + oldCore.size + afterContext.size
    val newCount = beforeContext.size + newCore.size + afterContext.size
    val hunkStartBase = coreStartLine - beforeContext.size
    val oldStart = if (oldCount == 0) hunkStartBase else hunkStartBase + 1
    val newStart = if (newCount == 0) hunkStartBase else hunkStartBase + 1

    val rawDiff = formatUnifiedDiff(
        displayPath = displayPath,
        oldStart = oldStart,
        oldCount = oldCount,
        newStart = newStart,
        newCount = newCount,
        beforeContext = beforeContext,
        ops = ops,
        afterContext = afterContext,
        oldLacksEofNl = coreOldLacksEofNl,
        newLacksEofNl = coreNewLacksEofNl,
        afterEndsWithoutNewline = afterCollected.reachesEofWithoutNewline,
    )
    val boundedDiff = boundDiffBytes(rawDiff, maxDiffBytes)
    return EditDiffResult(diff = boundedDiff, firstChangedLine = firstChangedLine)
}

private fun countNewlines(text: String, start: Int, end: Int): Int {
    var count = 0
    for (index in start until end) {
        if (text[index] == '\n') count++
    }
    return count
}

private fun lineEndExclusive(text: String, fromIndex: Int): Int {
    val newline = text.indexOf('\n', fromIndex)
    return if (newline < 0) text.length else newline + 1
}

private fun splitSliceLines(slice: String): List<String> {
    if (slice.isEmpty()) return emptyList()
    val lines = slice.split('\n').toMutableList()
    if (slice.endsWith('\n')) {
        lines.removeAt(lines.lastIndex)
    }
    return lines
}

private fun collectBeforeContext(
    oldContent: String,
    sliceStart: Int,
    oldSliceLines: List<String>,
    commonPrefix: Int,
    contextLines: Int,
): List<String> {
    if (contextLines <= 0) return emptyList()
    val fromSliceStart = maxOf(0, commonPrefix - contextLines)
    val fromSlice = oldSliceLines.subList(fromSliceStart, commonPrefix)
    val remaining = contextLines - fromSlice.size
    if (remaining <= 0 || sliceStart == 0) return fromSlice

    // Walk backwards from sliceStart (which sits right after '\n') to collect up to `remaining` lines.
    val before = ArrayDeque<String>(remaining)
    var lineEnd = sliceStart - 1
    while (before.size < remaining && lineEnd >= 0) {
        val prevNewline = if (lineEnd == 0) -1 else oldContent.lastIndexOf('\n', lineEnd - 1)
        val lineStart = prevNewline + 1
        before.addFirst(oldContent.substring(lineStart, lineEnd))
        lineEnd = prevNewline
    }
    return buildList(before.size + fromSlice.size) {
        addAll(before)
        addAll(fromSlice)
    }
}

private data class AfterContextResult(
    val lines: List<String>,
    val reachesEofWithoutNewline: Boolean,
)

private fun collectAfterContext(
    oldContent: String,
    sliceEndOld: Int,
    oldSliceLines: List<String>,
    commonSuffix: Int,
    contextLines: Int,
): AfterContextResult {
    if (contextLines <= 0) return AfterContextResult(emptyList(), false)
    val suffixStart = oldSliceLines.size - commonSuffix
    val suffixTake = minOf(contextLines, commonSuffix)
    val fromSuffix = oldSliceLines.subList(suffixStart, suffixStart + suffixTake)

    val collected = ArrayList<String>(contextLines)
    collected.addAll(fromSuffix)

    var cursor = sliceEndOld
    while (collected.size < contextLines && cursor < oldContent.length) {
        val nextNewline = oldContent.indexOf('\n', cursor)
        if (nextNewline < 0) {
            collected.add(oldContent.substring(cursor))
            return AfterContextResult(collected, reachesEofWithoutNewline = true)
        }
        collected.add(oldContent.substring(cursor, nextNewline))
        cursor = nextNewline + 1
    }

    val exhaustedAtEof = cursor == oldContent.length &&
        suffixTake == commonSuffix &&
        oldContent.isNotEmpty() &&
        !oldContent.endsWith('\n') &&
        collected.isNotEmpty()
    return AfterContextResult(collected, reachesEofWithoutNewline = exhaustedAtEof)
}

private fun buildCoreOps(
    oldCore: List<String>,
    newCore: List<String>,
    oldLacksEofNl: Boolean,
    newLacksEofNl: Boolean,
    coreAtEof: Boolean,
): List<DiffOp> {
    if (coreAtEof && oldLacksEofNl != newLacksEofNl && oldCore == newCore) {
        return buildList(oldCore.size + newCore.size) {
            oldCore.forEach { add(DiffOp(DiffOpKind.DELETE, it)) }
            newCore.forEach { add(DiffOp(DiffOpKind.INSERT, it)) }
        }
    }
    if (oldCore.isEmpty()) return newCore.map { DiffOp(DiffOpKind.INSERT, it) }
    if (newCore.isEmpty()) return oldCore.map { DiffOp(DiffOpKind.DELETE, it) }

    val m = oldCore.size
    val n = newCore.size
    val rawOps = if (m.toLong() * n.toLong() > MAX_LCS_CELLS) {
        buildList(m + n) {
            oldCore.forEach { add(DiffOp(DiffOpKind.DELETE, it)) }
            newCore.forEach { add(DiffOp(DiffOpKind.INSERT, it)) }
        }
    } else {
        computeLcsOps(oldCore, newCore)
    }
    return normalizeTrailingEofEqualOps(rawOps, coreAtEof, oldLacksEofNl, newLacksEofNl)
}

private fun computeLcsOps(oldCore: List<String>, newCore: List<String>): List<DiffOp> {
    val m = oldCore.size
    val n = newCore.size
    val width = n + 1
    val dp = IntArray((m + 1) * width)
    for (i in m - 1 downTo 0) {
        for (j in n - 1 downTo 0) {
            dp[i * width + j] = if (oldCore[i] == newCore[j]) {
                1 + dp[(i + 1) * width + (j + 1)]
            } else {
                maxOf(dp[(i + 1) * width + j], dp[i * width + (j + 1)])
            }
        }
    }

    val ops = ArrayList<DiffOp>(m + n)
    var i = 0
    var j = 0
    while (i < m && j < n) {
        if (oldCore[i] == newCore[j]) {
            ops.add(DiffOp(DiffOpKind.EQUAL, oldCore[i]))
            i++
            j++
        } else if (dp[(i + 1) * width + j] >= dp[i * width + (j + 1)]) {
            ops.add(DiffOp(DiffOpKind.DELETE, oldCore[i]))
            i++
        } else {
            ops.add(DiffOp(DiffOpKind.INSERT, newCore[j]))
            j++
        }
    }
    while (i < m) ops.add(DiffOp(DiffOpKind.DELETE, oldCore[i++]))
    while (j < n) ops.add(DiffOp(DiffOpKind.INSERT, newCore[j++]))
    return ops
}

private fun normalizeTrailingEofEqualOps(
    ops: List<DiffOp>,
    coreAtEof: Boolean,
    oldLacksEofNl: Boolean,
    newLacksEofNl: Boolean,
): List<DiffOp> {
    if (!coreAtEof || (!oldLacksEofNl && !newLacksEofNl) || ops.isEmpty()) return ops
    val lastOldOpIndex = ops.indexOfLast { it.kind == DiffOpKind.DELETE || it.kind == DiffOpKind.EQUAL }
    val lastNewOpIndex = ops.indexOfLast { it.kind == DiffOpKind.INSERT || it.kind == DiffOpKind.EQUAL }
    if (oldLacksEofNl && lastOldOpIndex >= 0 && lastNewOpIndex > lastOldOpIndex &&
        ops[lastOldOpIndex].kind == DiffOpKind.EQUAL
    ) {
        // Old's final line lacked a trailing newline, whereas new appends more lines after it.
        return buildList(ops.size + 1) {
            for ((index, op) in ops.withIndex()) {
                if (index == lastOldOpIndex) {
                    add(DiffOp(DiffOpKind.DELETE, op.line))
                    add(DiffOp(DiffOpKind.INSERT, op.line))
                } else {
                    add(op)
                }
            }
        }
    }
    if (newLacksEofNl && lastNewOpIndex >= 0 && lastOldOpIndex > lastNewOpIndex &&
        ops[lastNewOpIndex].kind == DiffOpKind.EQUAL
    ) {
        // Old had trailing lines after new's final line, which now lacks a trailing newline.
        val finalLine = ops[lastNewOpIndex].line
        return buildList(ops.size + 1) {
            for ((index, op) in ops.withIndex()) {
                if (index == lastNewOpIndex) {
                    add(DiffOp(DiffOpKind.DELETE, op.line))
                } else {
                    add(op)
                }
            }
            add(DiffOp(DiffOpKind.INSERT, finalLine))
        }
    }
    return ops
}

private fun computeFirstChangedLine(
    coreStartLine: Int,
    ops: List<DiffOp>,
    newCoreEmpty: Boolean,
    afterContextEmpty: Boolean,
): Int {
    var newLineCursor = coreStartLine
    for (op in ops) {
        when (op.kind) {
            DiffOpKind.EQUAL -> newLineCursor++
            DiffOpKind.INSERT -> return newLineCursor + 1
            DiffOpKind.DELETE -> {
                return if (newCoreEmpty && afterContextEmpty && newLineCursor > 0) {
                    newLineCursor
                } else {
                    newLineCursor + 1
                }
            }
        }
    }
    return coreStartLine + 1
}

private fun formatUnifiedDiff(
    displayPath: String,
    oldStart: Int,
    oldCount: Int,
    newStart: Int,
    newCount: Int,
    beforeContext: List<String>,
    ops: List<DiffOp>,
    afterContext: List<String>,
    oldLacksEofNl: Boolean,
    newLacksEofNl: Boolean,
    afterEndsWithoutNewline: Boolean,
): String = buildString {
    append("--- a/").append(displayPath).append('\n')
    append("+++ b/").append(displayPath).append('\n')
    append("@@ -").append(oldStart).append(',').append(oldCount)
        .append(" +").append(newStart).append(',').append(newCount).append(" @@")

    for (line in beforeContext) {
        append('\n').append(' ').append(line)
    }

    val lastOldOpIndex = ops.indexOfLast { it.kind == DiffOpKind.DELETE || it.kind == DiffOpKind.EQUAL }
    val lastNewOpIndex = ops.indexOfLast { it.kind == DiffOpKind.INSERT || it.kind == DiffOpKind.EQUAL }

    for ((index, op) in ops.withIndex()) {
        val prefix = when (op.kind) {
            DiffOpKind.EQUAL -> ' '
            DiffOpKind.DELETE -> '-'
            DiffOpKind.INSERT -> '+'
        }
        append('\n').append(prefix).append(op.line)
        if (afterContext.isEmpty()) {
            if (oldLacksEofNl && index == lastOldOpIndex && op.kind != DiffOpKind.INSERT) {
                append('\n').append(NO_NEWLINE_MARKER)
            }
            if (newLacksEofNl && index == lastNewOpIndex && op.kind == DiffOpKind.INSERT) {
                append('\n').append(NO_NEWLINE_MARKER)
            }
        }
    }

    for (line in afterContext) {
        append('\n').append(' ').append(line)
    }
    if (afterEndsWithoutNewline) {
        append('\n').append(NO_NEWLINE_MARKER)
    }
}

private fun boundDiffBytes(rawDiff: String, maxDiffBytes: Int): String {
    if (rawDiff.utf8ByteLength() <= maxDiffBytes) return rawDiff
    val suffix = "\n... [diff truncated]"
    val budget = maxDiffBytes - suffix.utf8ByteLength()
    if (budget <= 0) {
        val marker = suffix.trimStart('\n')
        return marker.substring(0, minOf(maxDiffBytes, marker.length))
    }
    val truncated = truncateHead(rawDiff, maxLines = Int.MAX_VALUE, maxBytes = budget)
    return if (truncated.content.isEmpty()) {
        suffix.trimStart('\n')
    } else {
        truncated.content + suffix
    }
}
