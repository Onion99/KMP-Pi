package dev.pi.coding.tools

public data class TextEdit(
    val oldText: String,
    val newText: String,
)

public data class TextReplacement(
    val matchIndex: Int,
    val matchLength: Int,
    val newText: String,
)

public data class AppliedEditsResult(
    val baseContent: String,
    val newContent: String,
    val replacements: List<TextReplacement>,
    val diff: String,
    val firstChangedLine: Int?,
)

public fun splitBom(raw: String): Pair<String, String> =
    if (raw.startsWith("\uFEFF")) "\uFEFF" to raw.substring(1) else "" to raw

public fun normalizeToLF(text: String): String =
    text.replace("\r\n", "\n").replace("\r", "\n")

public fun normalizeForFuzzyMatch(text: String): String =
    normalizeForFuzzyMatchWithMap(text).first

private fun mapFuzzyChar(c: Char): Char = when (c) {
    '\u2018', '\u2019', '\u201A', '\u201B' -> '\''
    '\u201C', '\u201D', '\u201E', '\u201F' -> '"'
    '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-'
    '\u00A0', '\u202F', '\u205F', '\u3000' -> ' '
    in '\u2002'..'\u200A' -> ' '
    else -> c
}

/**
 * Normalizes [text] for fuzzy matching (trims trailing whitespace per line and normalizes
 * smart quotes/dashes/spaces) while building an index map from every fuzzy offset `0..fuzzy.length`
 * back to its exact offset in [text].
 */
private fun normalizeForFuzzyMatchWithMap(text: String): Pair<String, IntArray> {
    val len = text.length
    val sb = StringBuilder(len)
    val origMap = IntArray(len + 1)
    var outIdx = 0
    var lineStart = 0
    while (lineStart <= len) {
        val nl = text.indexOf('\n', lineStart)
        val lineEnd = if (nl < 0) len else nl
        var trimmedEnd = lineEnd
        while (trimmedEnd > lineStart && text[trimmedEnd - 1].isWhitespace()) {
            trimmedEnd--
        }
        for (i in lineStart until trimmedEnd) {
            sb.append(mapFuzzyChar(text[i]))
            origMap[outIdx++] = i
        }
        if (nl >= 0) {
            sb.append('\n')
            origMap[outIdx++] = nl
            lineStart = nl + 1
        } else {
            break
        }
    }
    origMap[outIdx] = len
    return sb.toString() to origMap.copyOf(outIdx + 1)
}

/**
 * Matches each edit uniquely against [normalizedContent] (exact first, then fuzzy fallback),
 * maps fuzzy matches back to exact [normalizedContent] offsets so untouched lines and CRLF
 * coordinates are never corrupted, verifies no overlapping regions, applies replacements,
 * and generates a compact multi-hunk unified diff.
 */
public fun applyEditsToNormalizedContent(
    normalizedContent: String,
    edits: List<TextEdit>,
    filePath: String,
): AppliedEditsResult {
    require(edits.isNotEmpty()) { "edits must contain at least one replacement." }

    val fuzzyWithMap by lazy { normalizeForFuzzyMatchWithMap(normalizedContent) }

    val matched = edits.mapIndexed { idx, edit ->
        val normOld = normalizeToLF(edit.oldText)
        val normNew = normalizeToLF(edit.newText)
        require(normOld.isNotEmpty()) { "Edit #$idx oldText must not be empty." }

        val exactMatches = findAllOccurrences(normalizedContent, normOld)
        if (exactMatches.size == 1) {
            TextReplacement(exactMatches[0], normOld.length, normNew)
        } else if (exactMatches.size > 1) {
            throw IllegalArgumentException(
                "Found ${exactMatches.size} occurrences of oldText in $filePath. Provide more context to make the match unique.",
            )
        } else {
            val fuzzyOld = normalizeForFuzzyMatch(normOld)
            if (fuzzyOld.isEmpty()) {
                throw IllegalArgumentException(
                    "Could not find exact or fuzzy match for oldText in $filePath. Verify exact lines and whitespace.",
                )
            }
            val (fuzzyContent, fuzzyToOrig) = fuzzyWithMap
            val fuzzyMatches = findAllOccurrences(fuzzyContent, fuzzyOld)
            if (fuzzyMatches.isEmpty()) {
                throw IllegalArgumentException(
                    "Could not find exact or fuzzy match for oldText in $filePath. Verify exact lines and whitespace.",
                )
            }
            if (fuzzyMatches.size > 1) {
                throw IllegalArgumentException(
                    "Found ${fuzzyMatches.size} fuzzy occurrences of oldText in $filePath. Provide more context to make the match unique.",
                )
            }
            val fStart = fuzzyMatches[0]
            val fEnd = fStart + fuzzyOld.length
            val origStart = fuzzyToOrig[fStart]
            val origEnd = fuzzyToOrig[fEnd]
            TextReplacement(origStart, origEnd - origStart, normNew)
        }
    }

    val sorted = matched.sortedBy { it.matchIndex }
    for (i in 0 until sorted.lastIndex) {
        val curEnd = sorted[i].matchIndex + sorted[i].matchLength
        if (curEnd > sorted[i + 1].matchIndex) {
            throw IllegalArgumentException(
                "Edits overlap in $filePath. Merge overlapping or adjacent edits into a single edit.",
            )
        }
    }

    val base = normalizedContent
    val sb = StringBuilder(base.length)
    var pos = 0
    for (rep in sorted) {
        sb.append(base, pos, rep.matchIndex)
        sb.append(rep.newText)
        pos = rep.matchIndex + rep.matchLength
    }
    sb.append(base, pos, base.length)
    val newContent = sb.toString()

    if (newContent == base) {
        throw IllegalArgumentException("No changes made to $filePath: replacement produced identical content.")
    }

    val firstChangedLine = countNewlinesBefore(base, sorted.first().matchIndex) + 1
    val diff = generateUnifiedDiffFromReplacements(filePath, base, sorted)

    return AppliedEditsResult(
        baseContent = base,
        newContent = newContent,
        replacements = sorted,
        diff = diff,
        firstChangedLine = firstChangedLine,
    )
}

private fun countNewlinesBefore(text: String, endExclusive: Int): Int {
    var count = 0
    val limit = endExclusive.coerceAtMost(text.length)
    for (i in 0 until limit) {
        if (text[i] == '\n') count++
    }
    return count
}

/**
 * Applies LF-normalized replacements onto original CRLF/mixed-line-ending content without disturbing
 * untouched lines' endings.
 */
public fun applyReplacementsToOriginal(
    originalContent: String,
    replacements: List<TextReplacement>,
): String {
    var crlfBefore = 0
    var nextCrlf = originalContent.indexOf("\r\n")
    fun toOriginal(offset: Int): Int {
        while (nextCrlf != -1 && nextCrlf - crlfBefore < offset) {
            crlfBefore++
            nextCrlf = originalContent.indexOf("\r\n", nextCrlf + 2)
        }
        return offset + crlfBefore
    }

    fun lineEndingAt(offset: Int): String {
        var lf = originalContent.indexOf('\n', offset)
        if (lf == -1) lf = originalContent.lastIndexOf('\n', offset)
        if (lf == -1) return if ('\r' in originalContent) "\r" else "\n"
        return if (lf > 0 && originalContent[lf - 1] == '\r') "\r\n" else "\n"
    }

    val sb = StringBuilder(originalContent.length)
    var position = 0
    for (rep in replacements) {
        val start = toOriginal(rep.matchIndex)
        sb.append(originalContent, position, start)
        val ending = lineEndingAt(start)
        sb.append(if (ending == "\n") rep.newText else rep.newText.replace("\n", ending))
        position = toOriginal(rep.matchIndex + rep.matchLength)
    }
    sb.append(originalContent, position, originalContent.length)
    return sb.toString()
}

private fun findAllOccurrences(haystack: String, needle: String): List<Int> {
    val indices = mutableListOf<Int>()
    var from = 0
    while (from <= haystack.length) {
        val idx = haystack.indexOf(needle, from)
        if (idx < 0) break
        indices += idx
        from = idx + 1
    }
    return indices
}

private fun generateUnifiedDiffFromReplacements(
    filePath: String,
    base: String,
    sortedReplacements: List<TextReplacement>,
    contextLines: Int = 3,
): String {
    if (sortedReplacements.isEmpty()) return ""
    val oldLines = base.split("\n")
    val lineStarts = IntArray(oldLines.size)
    var off = 0
    for (i in oldLines.indices) {
        lineStarts[i] = off
        off += oldLines[i].length + 1
    }

    fun lineIndexOfOffset(charOffset: Int): Int {
        var lo = 0
        var hi = lineStarts.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= charOffset) lo = mid + 1 else hi = mid - 1
        }
        return hi.coerceIn(0, oldLines.lastIndex)
    }

    data class RepRange(val rep: TextReplacement, val startLine: Int, val endLine: Int)
    val ranges = sortedReplacements.map { rep ->
        val startLine = lineIndexOfOffset(rep.matchIndex)
        val endOffset = (rep.matchIndex + rep.matchLength).coerceAtMost(base.length)
        val endLine = lineIndexOfOffset(endOffset)
        RepRange(rep, startLine, endLine)
    }

    // Group replacements whose context windows touch or overlap into hunks
    val clusters = mutableListOf<MutableList<RepRange>>()
    for (r in ranges) {
        val lastCluster = clusters.lastOrNull()
        if (lastCluster != null && r.startLine <= lastCluster.last().endLine + contextLines * 2 + 1) {
            lastCluster += r
        } else {
            clusters += mutableListOf(r)
        }
    }

    val sb = StringBuilder()
    sb.appendLine("--- a/$filePath")
    sb.appendLine("+++ b/$filePath")

    var cumulativeDelta = 0
    for (cluster in clusters) {
        val rawOldStart = (cluster.first().startLine - contextLines).coerceAtLeast(0)
        val rawOldEnd = (cluster.last().endLine + 1 + contextLines).coerceAtMost(oldLines.size)

        val sliceStartChar = lineStarts[rawOldStart]
        val sliceEndChar = if (rawOldEnd < oldLines.size) lineStarts[rawOldEnd] - 1 else base.length

        val patchedSlice = StringBuilder(sliceEndChar - sliceStartChar + 64)
        var cursor = sliceStartChar
        for (r in cluster) {
            patchedSlice.append(base, cursor, r.rep.matchIndex)
            patchedSlice.append(r.rep.newText)
            cursor = r.rep.matchIndex + r.rep.matchLength
        }
        patchedSlice.append(base, cursor, sliceEndChar)

        val hunkOld = oldLines.subList(rawOldStart, rawOldEnd)
        val hunkNew = patchedSlice.toString().split("\n")

        var prefix = 0
        while (prefix < hunkOld.size && prefix < hunkNew.size && hunkOld[prefix] == hunkNew[prefix]) {
            prefix++
        }
        var oldEnd = hunkOld.size
        var newEnd = hunkNew.size
        while (oldEnd > prefix && newEnd > prefix && hunkOld[oldEnd - 1] == hunkNew[newEnd - 1]) {
            oldEnd--
            newEnd--
        }

        val ctxStart = (prefix - contextLines).coerceAtLeast(0)
        val oldCtxEnd = (oldEnd + contextLines).coerceAtMost(hunkOld.size)
        val newCtxEnd = (newEnd + contextLines).coerceAtMost(hunkNew.size)

        val oldStartLineNum = rawOldStart + ctxStart + 1
        val newStartLineNum = rawOldStart + cumulativeDelta + ctxStart + 1
        val oldCount = oldCtxEnd - ctxStart
        val newCount = newCtxEnd - ctxStart

        sb.appendLine("@@ -$oldStartLineNum,$oldCount +$newStartLineNum,$newCount @@")
        for (i in ctxStart until prefix) sb.appendLine(" ${hunkOld[i]}")
        for (i in prefix until oldEnd) sb.appendLine("-${hunkOld[i]}")
        for (i in prefix until newEnd) sb.appendLine("+${hunkNew[i]}")
        for (i in oldEnd until oldCtxEnd) sb.appendLine(" ${hunkOld[i]}")

        cumulativeDelta += hunkNew.size - hunkOld.size
    }

    return sb.toString().trimEnd()
}

/**
 * Generates a readable unified diff snippet between [oldText] and [newText].
 */
public fun generateUnifiedDiff(
    filePath: String,
    oldText: String,
    newText: String,
    contextLines: Int = 3,
): String {
    val oldLines = oldText.split("\n")
    val newLines = newText.split("\n")

    var prefix = 0
    while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) {
        prefix++
    }
    var oldEnd = oldLines.size
    var newEnd = newLines.size
    while (oldEnd > prefix && newEnd > prefix && oldLines[oldEnd - 1] == newLines[newEnd - 1]) {
        oldEnd--
        newEnd--
    }

    val ctxStart = (prefix - contextLines).coerceAtLeast(0)
    val oldCtxEnd = (oldEnd + contextLines).coerceAtMost(oldLines.size)
    val newCtxEnd = (newEnd + contextLines).coerceAtMost(newLines.size)

    return buildString {
        appendLine("--- a/$filePath")
        appendLine("+++ b/$filePath")
        appendLine("@@ -${ctxStart + 1},${oldCtxEnd - ctxStart} +${ctxStart + 1},${newCtxEnd - ctxStart} @@")
        for (i in ctxStart until prefix) appendLine(" ${oldLines[i]}")
        for (i in prefix until oldEnd) appendLine("-${oldLines[i]}")
        for (i in prefix until newEnd) appendLine("+${newLines[i]}")
        for (i in oldEnd until oldCtxEnd) appendLine(" ${oldLines[i]}")
    }.trimEnd()
}
