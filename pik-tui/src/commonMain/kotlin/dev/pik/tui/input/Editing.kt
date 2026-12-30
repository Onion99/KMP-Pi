package dev.pik.tui.input

import dev.pik.tui.util.nextGraphemeEnd
import dev.pik.tui.util.prevGraphemeStart

/**
 * Emacs-style kill ring supporting consecutive kill accumulation and yank-pop rotation.
 */
public class KillRing(private val maxSize: Int = 32) {
    private val entries = ArrayDeque<String>()

    public fun push(text: String, prepend: Boolean = false, accumulate: Boolean = false) {
        if (text.isEmpty()) return
        if (accumulate && entries.isNotEmpty()) {
            val head = entries.removeFirst()
            val merged = if (prepend) text + head else head + text
            entries.addFirst(merged)
            return
        }
        entries.addFirst(text)
        while (entries.size > maxSize) entries.removeLast()
    }

    public fun peek(): String? = entries.firstOrNull()

    public fun rotate(): String? {
        if (entries.size <= 1) return entries.firstOrNull()
        val first = entries.removeFirst()
        entries.addLast(first)
        return entries.firstOrNull()
    }

    public fun clear() {
        entries.clear()
    }
}

/**
 * Generic bounded undo history stack.
 */
public class UndoStack<S>(private val maxDepth: Int = 100) {
    private val stack = ArrayDeque<S>()

    public fun push(state: S) {
        stack.addLast(state)
        while (stack.size > maxDepth) stack.removeFirst()
    }

    public fun pop(): S? = if (stack.isEmpty()) null else stack.removeLast()

    public fun isEmpty(): Boolean = stack.isEmpty()

    public fun clear() {
        stack.clear()
    }
}

public fun findWordBackward(text: String, cursor: Int): Int {
    var i = cursor.coerceIn(0, text.length)
    while (i > 0) {
        val prev = prevGraphemeStart(text, i)
        if (!text[prev].isWhitespace()) break
        i = prev
    }
    if (i == 0) return 0
    val lastStart = prevGraphemeStart(text, i)
    val isWordChar = isWordCharacter(text[lastStart])
    i = lastStart
    while (i > 0) {
        val prev = prevGraphemeStart(text, i)
        val ch = text[prev]
        if (ch.isWhitespace() || isWordCharacter(ch) != isWordChar) break
        i = prev
    }
    return i
}

public fun findWordForward(text: String, cursor: Int): Int {
    var i = cursor.coerceIn(0, text.length)
    while (i < text.length && text[i].isWhitespace()) {
        i = nextGraphemeEnd(text, i)
    }
    if (i >= text.length) return text.length
    val isWordChar = isWordCharacter(text[i])
    while (i < text.length && !text[i].isWhitespace() && isWordCharacter(text[i]) == isWordChar) {
        i = nextGraphemeEnd(text, i)
    }
    return i
}

private fun isWordCharacter(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

public data class FuzzyMatch(
    val matches: Boolean,
    val score: Double,
)

private val NO_FUZZY_MATCH = FuzzyMatch(false, Double.POSITIVE_INFINITY)

/**
 * Fuzzy subsequence & substring matcher (lower [FuzzyMatch.score] = stronger match).
 * Mirrors TS `@earendil-works/pik-tui` `fuzzy.ts`.
 */
public fun fuzzyMatch(query: String, text: String): FuzzyMatch {
    val score = fuzzyScoreLower(query.lowercase(), text.lowercase())
    return if (score.isNaN()) NO_FUZZY_MATCH else FuzzyMatch(true, score)
}

private fun fuzzyScoreLower(q: String, t: String): Double {
    val qLen = q.length
    val tLen = t.length
    if (qLen == 0) return 0.0
    if (qLen > tLen) return Double.NaN
    if (qLen == tLen && q == t) return -100.0

    // 1. Greedy subsequence alignment first: a non-subsequence can never be a substring,
    // allowing early rejection without scanning `indexOf` on the vast majority of misses.
    var qi = 0
    var prevMatch = -1
    var subseqScore = 0.0
    var ti = 0
    while (ti < tLen && qi < qLen) {
        if (t[ti] == q[qi]) {
            if (prevMatch == ti - 1) {
                subseqScore -= 5.0
            } else if (prevMatch >= 0) {
                subseqScore += (ti - prevMatch - 1) * 2.0
            }
            if (ti == 0 || isWordBoundary(t[ti - 1])) {
                subseqScore -= 10.0
            }
            subseqScore += ti * 0.1
            prevMatch = ti
            qi++
        }
        ti++
    }
    if (qi < qLen) return Double.NaN

    var bestScore = subseqScore

    // 2. Exact contiguous substring bonus
    var subIdx = t.indexOf(q)
    while (subIdx >= 0) {
        val boundaryBonus = if (subIdx == 0 || isWordBoundary(t[subIdx - 1])) -10.0 else 0.0
        val score = -5.0 * qLen + boundaryBonus + subIdx * 0.1
        if (score < bestScore) bestScore = score
        subIdx = t.indexOf(q, subIdx + 1)
    }

    return bestScore
}

private fun isAllAscii(s: String): Boolean {
    for (i in 0 until s.length) {
        if (s[i].code >= 128) return false
    }
    return true
}

/**
 * Zero-allocation case-insensitive fuzzy scorer (matching [fuzzyScoreLower] semantics exactly
 * without calling `.lowercase()` on ASCII candidate strings; lazily falls back to full Unicode
 * `.lowercase()` the moment any non-ASCII code point is encountered so 1-to-2 expansions like `İ`
 * stay 100% exact without adding an extra pre-scan pass over ASCII candidates).
 */
private fun fuzzyScoreIgnoreCase(qLower: String, text: String, qIsAscii: Boolean = isAllAscii(qLower)): Double {
    val qLen = qLower.length
    val tLen = text.length
    if (qLen == 0) return 0.0
    if (!qIsAscii) {
        return fuzzyScoreLower(qLower, text.lowercase())
    }

    var qi = 0
    var prevMatch = -1
    var firstMatchPos = -1
    var subseqScore = 0.0
    var ti = 0
    var qChar = qLower[0]
    while (ti < tLen && qi < qLen) {
        val rawC = text[ti]
        val code = rawC.code
        if (code >= 128) return fuzzyScoreLower(qLower, text.lowercase())
        val tc = if (code in 65..90) (code + 32).toChar() else rawC
        if (tc == qChar) {
            if (firstMatchPos < 0) firstMatchPos = ti
            if (prevMatch == ti - 1) {
                subseqScore -= 5.0
            } else if (prevMatch >= 0) {
                subseqScore += (ti - prevMatch - 1) * 2.0
            }
            if (ti == 0 || isWordBoundary(text[ti - 1])) {
                subseqScore -= 10.0
            }
            subseqScore += ti * 0.1
            prevMatch = ti
            qi++
            if (qi < qLen) qChar = qLower[qi]
        }
        ti++
    }
    if (qi < qLen) return Double.NaN
    if (qLen == tLen) return -100.0

    var bestScore = subseqScore
    // Contiguous substring bonus (pure ASCII zero-allocation, starting at firstMatchPos)
    val firstQ = qLower[0]
    val maxStart = tLen - qLen
    var s = firstMatchPos
    while (s <= maxStart) {
        val rawS = text[s]
        val sCode = rawS.code
        if (sCode >= 128) return fuzzyScoreLower(qLower, text.lowercase())
        val lowS = if (sCode in 65..90) (sCode + 32).toChar() else rawS
        if (lowS == firstQ) {
            var matched = true
            var k = 1
            while (k < qLen) {
                val ck = text[s + k]
                val ckCode = ck.code
                if (ckCode >= 128) return fuzzyScoreLower(qLower, text.lowercase())
                val lowK = if (ckCode in 65..90) (ckCode + 32).toChar() else ck
                if (lowK != qLower[k]) {
                    matched = false
                    break
                }
                k++
            }
            if (matched) {
                val boundaryBonus = if (s == 0 || isWordBoundary(text[s - 1])) -10.0 else 0.0
                val score = -5.0 * qLen + boundaryBonus + s * 0.1
                if (score < bestScore) bestScore = score
            }
        }
        s++
    }
    while (s < tLen) {
        if (text[s].code >= 128) return fuzzyScoreLower(qLower, text.lowercase())
        s++
    }
    return bestScore
}

private fun splitQueryTokensLower(trimmed: String): List<String> {
    var hasDelimiter = false
    for (i in 0 until trimmed.length) {
        val ch = trimmed[i]
        if (ch.isWhitespace() || ch == '/') {
            hasDelimiter = true
            break
        }
    }
    if (!hasDelimiter) return listOf(trimmed.lowercase())
    val out = ArrayList<String>(4)
    var start = -1
    for (i in 0 until trimmed.length) {
        val ch = trimmed[i]
        if (ch.isWhitespace() || ch == '/') {
            if (start >= 0) {
                out.add(trimmed.substring(start, i).lowercase())
                start = -1
            }
        } else if (start < 0) {
            start = i
        }
    }
    if (start >= 0) out.add(trimmed.substring(start).lowercase())
    return out
}

/**
 * Zero-lowercase-allocation fuzzy filter with stable primitive top-K tracking when [limit] <= 64.
 */
public fun <T> fuzzyFilterIgnoreCase(
    items: List<T>,
    query: String,
    limit: Int = Int.MAX_VALUE,
    getText: (T) -> String,
): List<T> {
    val safeLimit = limit.coerceAtLeast(0)
    if (safeLimit == 0) return emptyList()
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        return if (safeLimit < items.size) items.take(safeLimit) else items
    }
    val tokens = splitQueryTokensLower(trimmed)
    if (tokens.isEmpty()) {
        return if (safeLimit < items.size) items.take(safeLimit) else items
    }
    val tokenAscii = BooleanArray(tokens.size) { isAllAscii(tokens[it]) }
    // For 2-token queries, score the longer (more selective) token first; IEEE-754 addition is commutative.
    val twoTokFirst: Int
    val twoTokSecond: Int
    if (tokens.size == 2 && tokens[1].length > tokens[0].length) {
        twoTokFirst = 1
        twoTokSecond = 0
    } else {
        twoTokFirst = 0
        twoTokSecond = 1
    }

    val bounded = safeLimit < items.size && safeLimit <= 64
    if (bounded) {
        val topIdx = IntArray(safeLimit)
        val topScores = DoubleArray(safeLimit)
        var count = 0
        var worstScore = Double.NEGATIVE_INFINITY
        var worstIdx = -1
        var worstPos = 0

        val singleToken = if (tokens.size == 1) tokens[0] else null
        val singleAscii = if (tokens.size == 1) tokenAscii[0] else false
        val isTwoTokens = tokens.size == 2
        val t0 = if (isTwoTokens) tokens[twoTokFirst] else ""
        val a0 = if (isTwoTokens) tokenAscii[twoTokFirst] else false
        val t1 = if (isTwoTokens) tokens[twoTokSecond] else ""
        val a1 = if (isTwoTokens) tokenAscii[twoTokSecond] else false

        for (itemIdx in items.indices) {
            val rawText = getText(items[itemIdx])
            val total: Double = if (singleToken != null) {
                val s = fuzzyScoreIgnoreCase(singleToken, rawText, singleAscii)
                if (s.isNaN()) continue
                s
            } else if (isTwoTokens) {
                val s0 = fuzzyScoreIgnoreCase(t0, rawText, a0)
                if (s0.isNaN()) continue
                val s1 = fuzzyScoreIgnoreCase(t1, rawText, a1)
                if (s1.isNaN()) continue
                s0 + s1
            } else {
                var acc = 0.0
                var ok = true
                for (t in tokens.indices) {
                    val s = fuzzyScoreIgnoreCase(tokens[t], rawText, tokenAscii[t])
                    if (s.isNaN()) {
                        ok = false
                        break
                    }
                    acc += s
                }
                if (!ok) continue
                acc
            }
            if (count < safeLimit) {
                topIdx[count] = itemIdx
                topScores[count] = total
                if (total > worstScore || (total == worstScore && itemIdx > worstIdx)) {
                    worstScore = total
                    worstIdx = itemIdx
                    worstPos = count
                }
                count++
            } else if (total < worstScore) {
                topIdx[worstPos] = itemIdx
                topScores[worstPos] = total
                var nw = Double.NEGATIVE_INFINITY
                var ni = -1
                var np = 0
                for (k in 0 until count) {
                    val sk = topScores[k]
                    val ik = topIdx[k]
                    if (sk > nw || (sk == nw && ik > ni)) {
                        nw = sk
                        ni = ik
                        np = k
                    }
                }
                worstScore = nw
                worstIdx = ni
                worstPos = np
            }
        }
        // Stable insertion sort small top-K (<= 64) in-place with zero boxing
        for (i in 1 until count) {
            val sc = topScores[i]
            val id = topIdx[i]
            var j = i - 1
            while (j >= 0 && (topScores[j] > sc || (topScores[j] == sc && topIdx[j] > id))) {
                topScores[j + 1] = topScores[j]
                topIdx[j + 1] = topIdx[j]
                j--
            }
            topScores[j + 1] = sc
            topIdx[j + 1] = id
        }
        val out = ArrayList<T>(count)
        for (i in 0 until count) out.add(items[topIdx[i]])
        return out
    }

    val scored = ArrayList<Pair<T, Double>>(minOf(items.size, 64))
    val singleToken = if (tokens.size == 1) tokens[0] else null
    val singleAscii = if (tokens.size == 1) tokenAscii[0] else false
    for (item in items) {
        val rawText = getText(item)
        val total = if (singleToken != null) {
            val s = fuzzyScoreIgnoreCase(singleToken, rawText, singleAscii)
            if (s.isNaN()) continue
            s
        } else {
            var acc = 0.0
            var ok = true
            for (t in tokens.indices) {
                val s = fuzzyScoreIgnoreCase(tokens[t], rawText, tokenAscii[t])
                if (s.isNaN()) {
                    ok = false
                    break
                }
                acc += s
            }
            if (!ok) continue
            acc
        }
        scored += item to total
    }
    scored.sortBy { it.second }
    val outSize = minOf(scored.size, safeLimit)
    val out = ArrayList<T>(outSize)
    for (i in 0 until outSize) out.add(scored[i].first)
    return out
}

public fun <T> fuzzyFilter(
    items: List<T>,
    query: String,
    getText: (T) -> String,
): List<T> = fuzzyFilterIgnoreCase(items, query, limit = Int.MAX_VALUE, getText = getText)

/**
 * High-speed variant of [fuzzyFilter] accepting pre-lowercased search text and an optional [limit]
 * to avoid per-keystroke String lowercasing and full O(N log N) sorting when only top-K items are needed.
 */
public fun <T> fuzzyFilterPrelowered(
    items: List<T>,
    query: String,
    limit: Int = Int.MAX_VALUE,
    getLowerText: (T) -> String,
): List<T> {
    val safeLimit = limit.coerceAtLeast(0)
    if (safeLimit == 0) return emptyList()
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        return if (safeLimit < items.size) items.take(safeLimit) else items
    }
    val tokens = splitQueryTokensLower(trimmed)
    if (tokens.isEmpty()) {
        return if (safeLimit < items.size) items.take(safeLimit) else items
    }

    val bounded = safeLimit < items.size && safeLimit <= 64
    if (bounded) {
        val topIdx = IntArray(safeLimit)
        val topScores = DoubleArray(safeLimit)
        var count = 0
        var worstScore = Double.NEGATIVE_INFINITY
        var worstIdx = -1
        var worstPos = 0
        val singleToken = if (tokens.size == 1) tokens[0] else null
        for (itemIdx in items.indices) {
            val lowerText = getLowerText(items[itemIdx])
            val total: Double = if (singleToken != null) {
                val s = fuzzyScoreLower(singleToken, lowerText)
                if (s.isNaN()) continue
                s
            } else {
                var acc = 0.0
                var ok = true
                for (i in tokens.indices) {
                    val s = fuzzyScoreLower(tokens[i], lowerText)
                    if (s.isNaN()) {
                        ok = false
                        break
                    }
                    acc += s
                }
                if (!ok) continue
                acc
            }
            if (count < safeLimit) {
                topIdx[count] = itemIdx
                topScores[count] = total
                if (total > worstScore || (total == worstScore && itemIdx > worstIdx)) {
                    worstScore = total
                    worstIdx = itemIdx
                    worstPos = count
                }
                count++
            } else if (total < worstScore) {
                topIdx[worstPos] = itemIdx
                topScores[worstPos] = total
                var nw = Double.NEGATIVE_INFINITY
                var ni = -1
                var np = 0
                for (k in 0 until count) {
                    val sk = topScores[k]
                    val ik = topIdx[k]
                    if (sk > nw || (sk == nw && ik > ni)) {
                        nw = sk
                        ni = ik
                        np = k
                    }
                }
                worstScore = nw
                worstIdx = ni
                worstPos = np
            }
        }
        for (i in 1 until count) {
            val sc = topScores[i]
            val id = topIdx[i]
            var j = i - 1
            while (j >= 0 && (topScores[j] > sc || (topScores[j] == sc && topIdx[j] > id))) {
                topScores[j + 1] = topScores[j]
                topIdx[j + 1] = topIdx[j]
                j--
            }
            topScores[j + 1] = sc
            topIdx[j + 1] = id
        }
        val out = ArrayList<T>(count)
        for (i in 0 until count) out.add(items[topIdx[i]])
        return out
    }

    val scored = ArrayList<Pair<T, Double>>(minOf(items.size, 64))
    for (item in items) {
        val lowerText = getLowerText(item)
        var total = 0.0
        var ok = true
        for (i in tokens.indices) {
            val s = fuzzyScoreLower(tokens[i], lowerText)
            if (s.isNaN()) {
                ok = false
                break
            }
            total += s
        }
        if (!ok) continue
        scored += item to total
    }
    scored.sortBy { it.second }
    return if (scored.size > safeLimit) {
        ArrayList<T>(safeLimit).apply {
            for (i in 0 until safeLimit) add(scored[i].first)
        }
    } else {
        scored.map { it.first }
    }
}

private fun isWordBoundary(prev: Char): Boolean =
    prev == '/' || prev == '\\' || prev == '-' || prev == '_' || prev == '.' || prev == ':' || prev.isWhitespace()
