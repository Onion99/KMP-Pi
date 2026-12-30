package dev.pik.coding.tools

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

public fun normalizeToLF(text: String): String {
    var cr = text.indexOf('\r')
    if (cr < 0) return text
    val len = text.length
    val sb = StringBuilder(len)
    var pos = 0
    while (cr >= 0) {
        sb.append(text, pos, cr)
        sb.append('\n')
        pos = if (cr + 1 < len && text[cr + 1] == '\n') cr + 2 else cr + 1
        cr = text.indexOf('\r', pos)
    }
    if (pos < len) sb.append(text, pos, len)
    return sb.toString()
}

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
    buildNewContent: Boolean = true,
): AppliedEditsResult {
    require(edits.isNotEmpty()) { "edits must contain at least one replacement." }

    val fuzzyWithMap by lazy { normalizeForFuzzyMatchWithMap(normalizedContent) }

    val patterns = edits.map { normalizeToLF(it.oldText) }
    val exact = findOccurrences(normalizedContent, patterns)
    val fuzzyPatterns by lazy {
        patterns.mapIndexed { i, pattern ->
            if (exact[i] == NO_OCCURRENCE) normalizeForFuzzyMatch(pattern) else ""
        }
    }
    val fuzzy by lazy { findOccurrences(fuzzyWithMap.first, fuzzyPatterns) }

    val matched = edits.mapIndexed { idx, edit ->
        val normOld = patterns[idx]
        val normNew = normalizeToLF(edit.newText)
        require(normOld.isNotEmpty()) { "Edit #$idx oldText must not be empty." }

        val exactIdx = exact[idx]
        if (exactIdx >= 0) {
            TextReplacement(exactIdx, normOld.length, normNew)
        } else if (exactIdx == MULTIPLE_OCCURRENCES) {
            throw IllegalArgumentException(
                "Found multiple occurrences of oldText in $filePath. Provide more context to make the match unique.",
            )
        } else {
            val fuzzyOld = fuzzyPatterns[idx]
            if (fuzzyOld.isEmpty()) {
                throw IllegalArgumentException(
                    "Could not find exact or fuzzy match for oldText in $filePath. Verify exact lines and whitespace.",
                )
            }
            val fuzzyToOrig = fuzzyWithMap.second
            val fuzzyIdx = fuzzy[idx]
            if (fuzzyIdx == NO_OCCURRENCE) {
                throw IllegalArgumentException(
                    "Could not find exact or fuzzy match for oldText in $filePath. Verify exact lines and whitespace.",
                )
            }
            if (fuzzyIdx == MULTIPLE_OCCURRENCES) {
                throw IllegalArgumentException(
                    "Found multiple fuzzy occurrences of oldText in $filePath. Provide more context to make the match unique.",
                )
            }
            val fStart = fuzzyIdx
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
    val anyChanged = sorted.any { rep ->
        rep.matchLength != rep.newText.length ||
            !base.regionMatches(rep.matchIndex, rep.newText, 0, rep.matchLength)
    }
    if (!anyChanged) {
        throw IllegalArgumentException("No changes made to $filePath: replacement produced identical content.")
    }

    val newContent = if (buildNewContent) {
        val sb = StringBuilder(base.length + sorted.sumOf { it.newText.length - it.matchLength })
        var pos = 0
        for (rep in sorted) {
            sb.append(base, pos, rep.matchIndex)
            sb.append(rep.newText)
            pos = rep.matchIndex + rep.matchLength
        }
        sb.append(base, pos, base.length)
        sb.toString()
    } else {
        ""
    }

    val (diff, firstChangedLine) = generateUnifiedDiffFromReplacements(filePath, base, sorted)

    return AppliedEditsResult(
        baseContent = base,
        newContent = newContent,
        replacements = sorted,
        diff = diff,
        firstChangedLine = firstChangedLine,
    )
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

    var ending = "\n"
    var endingThrough = -1
    fun lineEndingAt(offset: Int): String {
        if (offset <= endingThrough) return ending
        var lf = originalContent.indexOf('\n', offset)
        endingThrough = if (lf < 0) originalContent.length else lf
        if (lf < 0) lf = originalContent.lastIndexOf('\n', offset)
        ending = when {
            lf < 0 && '\r' in originalContent -> "\r"
            lf > 0 && originalContent[lf - 1] == '\r' -> "\r\n"
            else -> "\n"
        }
        return ending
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

private const val NO_OCCURRENCE = -1
private const val MULTIPLE_OCCURRENCES = -2

/**
 * Returns the unique start offset of [needle] in [haystack], [NO_OCCURRENCE] if absent,
 * or [MULTIPLE_OCCURRENCES] immediately on the 2nd match (zero boxing, at most 2 `indexOf` scans).
 */
private fun findUniqueOccurrence(haystack: String, needle: String): Int {
    val first = haystack.indexOf(needle)
    if (first < 0) return NO_OCCURRENCE
    val second = haystack.indexOf(needle, first + 1)
    return if (second >= 0) MULTIPLE_OCCURRENCES else first
}

private class MatchNode {
    val edges = HashMap<Char, MatchNode>()
    var suffix: MatchNode? = null
    var end = NO_OCCURRENCE

    fun record(offset: Int) {
        end = if (end == NO_OCCURRENCE) offset else MULTIPLE_OCCURRENCES
    }

    fun advance(c: Char, root: MatchNode): MatchNode {
        var node = this
        while (true) {
            node.edges[c]?.let { return it }
            node = node.suffix ?: return root
        }
    }
}

/**
 * Aho-Corasick for large batches. Aggregate end positions up the failure links once, so
 * repeated/overlapping suffixes do not require enumerating every match. Empty slots are
 * skipped in the fuzzy pass. Bound trie memory and retain indexOf for small requests.
 */
internal fun findOccurrences(text: String, patterns: List<String>): IntArray {
    val offsets = IntArray(patterns.size) { NO_OCCURRENCE }
    var start = 0
    while (start < patterns.size) {
        var end = start
        var remaining = 65_536
        var count = 0
        do {
            val length = patterns[end++].length
            remaining -= length
            if (length > 0) count++
        } while (end < patterns.size && patterns[end].length <= remaining)

        if (count < 16 || text.length < 4096) {
            for (i in start until end) {
                if (patterns[i].isNotEmpty()) offsets[i] = findUniqueOccurrence(text, patterns[i])
            }
        } else {
            matchBatch(text, patterns.subList(start, end), offsets, start)
        }
        start = end
    }
    return offsets
}

private fun matchBatch(text: String, patterns: List<String>, offsets: IntArray, start: Int) {
    val root = MatchNode()
    val terminals = patterns.map { pattern ->
        var node = root
        for (c in pattern) node = node.edges.getOrPut(c) { MatchNode() }
        node
    }
    val order = ArrayList<MatchNode>()
    order.add(root)
    var head = 0
    while (head < order.size) {
        val parent = order[head++]
        for ((c, child) in parent.edges) {
            child.suffix = parent.suffix?.advance(c, root) ?: root
            order.add(child)
        }
    }
    val initial = root.edges.keys.singleOrNull()
    var node = root
    var pos = 0
    while (pos < text.length) {
        if (node === root && initial != null) {
            pos = text.indexOf(initial, pos)
            if (pos < 0) break
        }
        node = node.advance(text[pos++], root)
        if (node !== root) node.record(pos)
    }
    for (i in order.lastIndex downTo 1) {
        val matched = order[i]
        if (matched.end != NO_OCCURRENCE) matched.suffix?.record(matched.end)
    }
    for (i in patterns.indices) {
        val end = terminals[i].end
        offsets[start + i] = when {
            terminals[i] === root -> NO_OCCURRENCE
            end < 0 -> end
            else -> end - patterns[i].length
        }
    }
}

private fun generateUnifiedDiffFromReplacements(
    filePath: String,
    base: String,
    sortedReplacements: List<TextReplacement>,
    contextLines: Int = 3,
): Pair<String, Int?> {
    if (sortedReplacements.isEmpty()) return "" to null

    // Single forward scan over `base` to resolve each replacement's line indices and bounding line offsets
    // without allocating full-file `base.split("\n")` arrays.
    data class RepRange(
        val rep: TextReplacement,
        val startLine: Int,
        val endLine: Int,
        val startLineOffset: Int,
        val endLineEndOffset: Int,
    )

    val ranges = ArrayList<RepRange>(sortedReplacements.size)
    var scanPos = 0
    var scanLine = 0
    var currentLineStart = 0

    fun advanceTo(targetOffset: Int) {
        val clamped = targetOffset.coerceIn(0, base.length)
        var nl = base.indexOf('\n', scanPos)
        while (nl in 0 until clamped) {
            scanLine++
            currentLineStart = nl + 1
            nl = base.indexOf('\n', nl + 1)
        }
        scanPos = clamped
    }

    var lineEnd = -1
    for (rep in sortedReplacements) {
        advanceTo(rep.matchIndex)
        val startLine = scanLine
        val startLineOffset = currentLineStart
        val endOffset = (rep.matchIndex + rep.matchLength).coerceAtMost(base.length)
        advanceTo(endOffset)
        val endLine = scanLine
        if (lineEnd < scanPos) {
            val nextNl = base.indexOf('\n', scanPos)
            lineEnd = if (nextNl < 0) base.length else nextNl
        }
        ranges += RepRange(rep, startLine, endLine, startLineOffset, lineEnd)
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
    var firstChangedLine: Int? = null
    for (cluster in clusters) {
        val first = cluster.first()
        val last = cluster.last()

        // Walk backward up to contextLines newlines from first.startLineOffset
        var rawOldStart = first.startLine
        var sliceStartChar = first.startLineOffset
        var back = 0
        while (back < contextLines && sliceStartChar > 0) {
            // sliceStartChar - 1 is the '\n' ending the previous line
            val prevNl = if (sliceStartChar >= 2) base.lastIndexOf('\n', sliceStartChar - 2) else -1
            sliceStartChar = if (prevNl < 0) 0 else prevNl + 1
            rawOldStart--
            back++
        }

        // Walk forward up to contextLines newlines after last.endLineEndOffset
        var sliceEndChar = last.endLineEndOffset
        var fwd = 0
        while (fwd < contextLines && sliceEndChar < base.length) {
            // base[sliceEndChar] == '\n'; advance past the next line
            val nextNl = base.indexOf('\n', sliceEndChar + 1)
            sliceEndChar = if (nextNl < 0) base.length else nextNl
            fwd++
        }

        val patchedSlice = StringBuilder(sliceEndChar - sliceStartChar + 64)
        var cursor = sliceStartChar
        for (r in cluster) {
            patchedSlice.append(base, cursor, r.rep.matchIndex)
            patchedSlice.append(r.rep.newText)
            cursor = r.rep.matchIndex + r.rep.matchLength
        }
        patchedSlice.append(base, cursor, sliceEndChar)

        val hunkOld = base.substring(sliceStartChar, sliceEndChar).split("\n")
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
        if (prefix == oldEnd && prefix == newEnd) {
            cumulativeDelta += hunkNew.size - hunkOld.size
            continue
        }

        val ctxStart = (prefix - contextLines).coerceAtLeast(0)
        val oldCtxEnd = (oldEnd + contextLines).coerceAtMost(hunkOld.size)
        val newCtxEnd = (newEnd + contextLines).coerceAtMost(hunkNew.size)

        if (firstChangedLine == null) {
            firstChangedLine = rawOldStart + prefix + 1
        }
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

    return sb.toString().trimEnd() to (firstChangedLine ?: (ranges.first().startLine + 1))
}

/**
 * Generates a readable unified diff snippet between [oldText] and [newText] using
 * SIMD `String.regionMatches` prefix/suffix trimming and `indexOf('\n')` scanning
 * with zero full-file `split("\n")` allocations.
 */
public fun generateUnifiedDiff(
    filePath: String,
    oldText: String,
    newText: String,
    contextLines: Int = 3,
): String {
    val ctx = contextLines.coerceAtLeast(0)
    val oldLen = oldText.length
    val newLen = newText.length

    val commonPrefixChars = findCommonPrefixLen(oldText, newText)
    if (commonPrefixChars == oldLen && commonPrefixChars == newLen) {
        val totalLines = countNewlinesInRange(oldText, 0, oldLen) + 1
        val ctxStart = (totalLines - ctx).coerceAtLeast(0)
        val count = totalLines - ctxStart
        val sb = StringBuilder(128)
        sb.appendLine("--- a/$filePath")
        sb.appendLine("+++ b/$filePath")
        sb.appendLine("@@ -${ctxStart + 1},$count +${ctxStart + 1},$count @@")
        appendTrailingContextLines(sb, oldText, oldLen, count)
        return sb.toString().trimEnd()
    }

    val lastPrefixNl = if (commonPrefixChars > 0) oldText.lastIndexOf('\n', commonPrefixChars - 1) else -1
    var prefixCharEnd = if (lastPrefixNl < 0) 0 else lastPrefixNl + 1
    var prefixLines = if (prefixCharEnd > 0) countNewlinesInRange(oldText, 0, prefixCharEnd) else 0

    var oldMidStart = prefixCharEnd
    var newMidStart = prefixCharEnd
    var oldMidEmpty = false
    var newMidEmpty = false
    if (commonPrefixChars == oldLen && commonPrefixChars < newLen && newText[commonPrefixChars] == '\n') {
        prefixCharEnd = oldLen
        prefixLines++
        oldMidStart = oldLen
        newMidStart = commonPrefixChars + 1
        oldMidEmpty = true
    } else if (commonPrefixChars == newLen && commonPrefixChars < oldLen && oldText[commonPrefixChars] == '\n') {
        prefixCharEnd = newLen
        prefixLines++
        oldMidStart = commonPrefixChars + 1
        newMidStart = newLen
        newMidEmpty = true
    }

    var oldMidEnd = oldLen
    var newMidEnd = newLen
    var oldSuffixStart = oldLen
    if (!oldMidEmpty && !newMidEmpty) {
        val commonSuffixChars = findCommonSuffixLen(oldText, oldMidStart, newText, newMidStart)
        if (commonSuffixChars > 0) {
            val oldSufRaw = oldLen - commonSuffixChars
            val newSufRaw = newLen - commonSuffixChars
            when {
                oldText[oldSufRaw] == '\n' -> {
                    oldMidEnd = oldSufRaw
                    newMidEnd = newSufRaw
                    oldSuffixStart = oldSufRaw + 1
                }
                (oldSufRaw == oldMidStart || oldText[oldSufRaw - 1] == '\n') &&
                    (newSufRaw == newMidStart || newText[newSufRaw - 1] == '\n') -> {
                    if (oldSufRaw == oldMidStart) {
                        oldMidEmpty = true
                        oldMidEnd = oldMidStart
                    } else {
                        oldMidEnd = oldSufRaw - 1
                    }
                    if (newSufRaw == newMidStart) {
                        newMidEmpty = true
                        newMidEnd = newMidStart
                    } else {
                        newMidEnd = newSufRaw - 1
                    }
                    oldSuffixStart = oldSufRaw
                }
                else -> {
                    val nl = oldText.indexOf('\n', oldSufRaw)
                    if (nl >= 0) {
                        val delta = newLen - oldLen
                        oldMidEnd = nl
                        newMidEnd = nl + delta
                        oldSuffixStart = nl + 1
                    }
                }
            }
        }
    }

    val preCtxCount = minOf(prefixLines, ctx)
    val oldMidLines = if (oldMidEmpty) 0 else countNewlinesInRange(oldText, oldMidStart, oldMidEnd) + 1
    val newMidLines = if (newMidEmpty) 0 else countNewlinesInRange(newText, newMidStart, newMidEnd) + 1
    val sufCtxLines = if (oldSuffixStart < oldLen || (oldSuffixStart == oldLen && oldLen > 0 && oldText[oldLen - 1] == '\n' && oldMidEnd < oldLen)) {
        countLeadingLinesUpTo(oldText, oldSuffixStart, ctx)
    } else {
        0
    }

    val ctxStartLine = (prefixLines - preCtxCount) + 1
    val oldCount = preCtxCount + oldMidLines + sufCtxLines
    val newCount = preCtxCount + newMidLines + sufCtxLines

    val sb = StringBuilder(256 + (oldMidEnd - oldMidStart) + (newMidEnd - newMidStart))
    sb.appendLine("--- a/$filePath")
    sb.appendLine("+++ b/$filePath")
    sb.appendLine("@@ -$ctxStartLine,$oldCount +$ctxStartLine,$newCount @@")
    if (preCtxCount > 0) {
        val ctxSource = if (newMidEmpty && prefixCharEnd == newLen) newText else oldText
        val endCursor = if (prefixCharEnd > 0 && ctxSource[prefixCharEnd - 1] == '\n') prefixCharEnd - 1 else prefixCharEnd
        appendTrailingContextLines(sb, ctxSource, endCursor, preCtxCount)
    }
    if (!oldMidEmpty) {
        appendPrefixedRangeLines(sb, '-', oldText, oldMidStart, oldMidEnd)
    }
    if (!newMidEmpty) {
        appendPrefixedRangeLines(sb, '+', newText, newMidStart, newMidEnd)
    }
    if (sufCtxLines > 0) {
        appendLeadingContextLines(sb, oldText, oldSuffixStart, sufCtxLines)
    }
    return sb.toString().trimEnd()
}

private fun findCommonPrefixLen(a: String, b: String): Int {
    val minLen = minOf(a.length, b.length)
    if (minLen == 0 || a[0] != b[0]) return 0
    var lo = 0
    var step = 64
    while (lo < minLen) {
        val len = minOf(step, minLen - lo)
        if (a.regionMatches(lo, b, lo, len)) {
            lo += len
            if (step < 16384) step = step shl 1
        } else {
            break
        }
    }
    if (lo >= minLen) return minLen
    var hi = minOf(lo + step, minLen)
    while (hi - lo > 16) {
        val mid = (lo + hi) ushr 1
        if (a.regionMatches(lo, b, lo, mid - lo)) lo = mid else hi = mid
    }
    while (lo < hi && a[lo] == b[lo]) lo++
    return lo
}

private fun findCommonSuffixLen(a: String, aMinStart: Int, b: String, bMinStart: Int): Int {
    val aLen = a.length
    val bLen = b.length
    val maxLen = minOf(aLen - aMinStart, bLen - bMinStart)
    if (maxLen <= 0 || a[aLen - 1] != b[bLen - 1]) return 0
    var lo = 0
    var step = 64
    while (lo < maxLen) {
        val len = minOf(step, maxLen - lo)
        if (a.regionMatches(aLen - lo - len, b, bLen - lo - len, len)) {
            lo += len
            if (step < 16384) step = step shl 1
        } else {
            break
        }
    }
    if (lo >= maxLen) return maxLen
    var hi = minOf(lo + step, maxLen)
    while (hi - lo > 16) {
        val mid = (lo + hi) ushr 1
        if (a.regionMatches(aLen - mid, b, bLen - mid, mid - lo)) lo = mid else hi = mid
    }
    while (lo < hi && a[aLen - 1 - lo] == b[bLen - 1 - lo]) lo++
    return lo
}

private fun countNewlinesInRange(text: String, start: Int, end: Int): Int {
    var count = 0
    var nl = text.indexOf('\n', start)
    while (nl in 0 until end) {
        count++
        nl = text.indexOf('\n', nl + 1)
    }
    return count
}

private fun countLeadingLinesUpTo(text: String, start: Int, maxLines: Int): Int {
    if (maxLines <= 0) return 0
    val len = text.length
    if (start > len) return 0
    if (start == len) return 1
    var count = 0
    var pos = start
    while (count < maxLines) {
        val nl = text.indexOf('\n', pos)
        count++
        if (nl < 0) break
        pos = nl + 1
        if (pos == len) {
            if (count < maxLines) count++
            break
        }
    }
    return count
}

private fun appendTrailingContextLines(sb: StringBuilder, text: String, endCursor: Int, lineCount: Int) {
    if (lineCount <= 0) return
    var found = 0
    var scan = endCursor
    while (found < lineCount) {
        val prevNl = if (scan > 0) text.lastIndexOf('\n', scan - 1) else -1
        found++
        if (prevNl < 0) {
            scan = 0
            break
        }
        scan = prevNl
        if (found == lineCount) {
            scan = prevNl + 1
            break
        }
    }
    appendPrefixedRangeLines(sb, ' ', text, scan, endCursor)
}

private fun appendLeadingContextLines(sb: StringBuilder, text: String, start: Int, maxLines: Int) {
    if (maxLines <= 0) return
    val len = text.length
    if (start == len) {
        sb.append(" \n")
        return
    }
    var count = 0
    var pos = start
    while (count < maxLines) {
        val nl = text.indexOf('\n', pos)
        val lineEnd = if (nl < 0) len else nl
        sb.append(' ').append(text, pos, lineEnd).append('\n')
        count++
        if (nl < 0) break
        pos = nl + 1
        if (pos == len) {
            if (count < maxLines) sb.append(" \n")
            break
        }
    }
}

private fun appendPrefixedRangeLines(sb: StringBuilder, prefix: Char, text: String, start: Int, end: Int) {
    var pos = start
    while (true) {
        val nl = text.indexOf('\n', pos)
        val lineEnd = if (nl in 0 until end) nl else end
        sb.append(prefix).append(text, pos, lineEnd).append('\n')
        if (nl < 0 || nl >= end) break
        pos = nl + 1
    }
}
