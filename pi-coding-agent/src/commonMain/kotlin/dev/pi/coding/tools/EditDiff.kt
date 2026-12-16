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

public fun normalizeForFuzzyMatch(text: String): String {
    val linesTrimmed = text.split("\n").joinToString("\n") { it.trimEnd() }
    val sb = StringBuilder(linesTrimmed.length)
    for (c in linesTrimmed) {
        val mapped = when (c) {
            '\u2018', '\u2019', '\u201A', '\u201B' -> '\''
            '\u201C', '\u201D', '\u201E', '\u201F' -> '"'
            '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-'
            '\u00A0', '\u202F', '\u205F', '\u3000' -> ' '
            in '\u2002'..'\u200A' -> ' '
            else -> c
        }
        sb.append(mapped)
    }
    return sb.toString()
}

/**
 * Matches each edit uniquely against [normalizedContent] (exact first, then fuzzy fallback),
 * verifies no overlapping regions, applies replacements, and generates a compact unified diff.
 */
public fun applyEditsToNormalizedContent(
    normalizedContent: String,
    edits: List<TextEdit>,
    filePath: String,
): AppliedEditsResult {
    require(edits.isNotEmpty()) { "edits must contain at least one replacement." }

    val fuzzyContent by lazy { normalizeForFuzzyMatch(normalizedContent) }
    var usedFuzzy = false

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
            usedFuzzy = true
            TextReplacement(fuzzyMatches[0], fuzzyOld.length, normNew)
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

    val base = if (usedFuzzy) fuzzyContent else normalizedContent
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

    val firstChangedLine = base.substring(0, sorted.first().matchIndex).count { it == '\n' } + 1
    val diff = generateUnifiedDiff(filePath, base, newContent)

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
