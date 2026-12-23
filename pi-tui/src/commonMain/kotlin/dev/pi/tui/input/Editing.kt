package dev.pi.tui.input

import dev.pi.tui.util.nextGraphemeEnd
import dev.pi.tui.util.prevGraphemeStart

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

private val FUZZY_SPLIT_REGEX = Regex("[\\s/]+")
private val NO_FUZZY_MATCH = FuzzyMatch(false, Double.POSITIVE_INFINITY)

/**
 * Fuzzy subsequence & substring matcher (lower [FuzzyMatch.score] = stronger match).
 * Mirrors TS `@earendil-works/pi-tui` `fuzzy.ts`.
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

public fun <T> fuzzyFilter(
    items: List<T>,
    query: String,
    getText: (T) -> String,
): List<T> = fuzzyFilterPrelowered(items, query, limit = Int.MAX_VALUE) { getText(it).lowercase() }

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
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        return if (limit < items.size) items.take(limit) else items
    }
    val tokens = trimmed.lowercase().split(FUZZY_SPLIT_REGEX).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) {
        return if (limit < items.size) items.take(limit) else items
    }
    val safeLimit = limit.coerceAtLeast(0)
    if (safeLimit == 0) return emptyList()

    val scored = ArrayList<Pair<T, Double>>(minOf(items.size, 64))
    var worstKeptScore = Double.POSITIVE_INFINITY
    var worstKeptIdx = -1
    val bounded = safeLimit < items.size && safeLimit <= 64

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
        if (!bounded) {
            scored += item to total
        } else if (scored.size < safeLimit) {
            scored += item to total
            if (total > worstKeptScore || worstKeptIdx < 0) {
                worstKeptScore = total
                worstKeptIdx = scored.lastIndex
            }
        } else if (total < worstKeptScore) {
            scored[worstKeptIdx] = item to total
            var nextWorst = Double.NEGATIVE_INFINITY
            var nextIdx = 0
            for (k in scored.indices) {
                val sc = scored[k].second
                if (sc > nextWorst) {
                    nextWorst = sc
                    nextIdx = k
                }
            }
            worstKeptScore = nextWorst
            worstKeptIdx = nextIdx
        }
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
