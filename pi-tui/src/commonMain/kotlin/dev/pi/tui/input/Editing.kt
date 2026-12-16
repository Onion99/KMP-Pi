package dev.pi.tui.input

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
    while (i > 0 && text[i - 1].isWhitespace()) i--
    if (i == 0) return 0
    val isWordChar = isWordCharacter(text[i - 1])
    while (i > 0 && !text[i - 1].isWhitespace() && isWordCharacter(text[i - 1]) == isWordChar) {
        i--
    }
    return i
}

public fun findWordForward(text: String, cursor: Int): Int {
    var i = cursor.coerceIn(0, text.length)
    while (i < text.length && text[i].isWhitespace()) i++
    if (i >= text.length) return text.length
    val isWordChar = isWordCharacter(text[i])
    while (i < text.length && !text[i].isWhitespace() && isWordCharacter(text[i]) == isWordChar) {
        i++
    }
    return i
}

private fun isWordCharacter(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

public data class FuzzyMatch(
    val matches: Boolean,
    val score: Double,
)

/**
 * Fuzzy subsequence & substring matcher (lower [FuzzyMatch.score] = stronger match).
 * Mirrors TS `@earendil-works/pi-tui` `fuzzy.ts`.
 */
public fun fuzzyMatch(query: String, text: String): FuzzyMatch {
    val q = query.lowercase()
    val t = text.lowercase()
    if (q.isEmpty()) return FuzzyMatch(true, 0.0)
    if (q.length > t.length) return FuzzyMatch(false, Double.POSITIVE_INFINITY)
    if (q == t) return FuzzyMatch(true, -100.0)

    var bestScore = Double.POSITIVE_INFINITY

    // 1. Exact contiguous substring bonus
    var subIdx = t.indexOf(q)
    while (subIdx >= 0) {
        val boundaryBonus = if (subIdx == 0 || isWordBoundary(t[subIdx - 1])) -10.0 else 0.0
        val score = -5.0 * q.length + boundaryBonus + subIdx * 0.1
        if (score < bestScore) bestScore = score
        subIdx = t.indexOf(q, subIdx + 1)
    }

    // 2. Greedy subsequence alignment
    var qi = 0
    var prevMatch = -1
    var score = 0.0
    for (ti in t.indices) {
        if (qi < q.length && t[ti] == q[qi]) {
            if (prevMatch == ti - 1) {
                score -= 5.0
            } else if (prevMatch >= 0) {
                score += (ti - prevMatch - 1) * 2.0
            }
            if (ti == 0 || isWordBoundary(t[ti - 1])) {
                score -= 10.0
            }
            score += ti * 0.1
            prevMatch = ti
            qi++
        }
    }
    if (qi == q.length && score < bestScore) {
        bestScore = score
    }

    return if (bestScore.isFinite()) FuzzyMatch(true, bestScore) else FuzzyMatch(false, Double.POSITIVE_INFINITY)
}

public fun <T> fuzzyFilter(
    items: List<T>,
    query: String,
    getText: (T) -> String,
): List<T> {
    val tokens = query.trim().split(Regex("[\\s/]+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return items
    val scored = mutableListOf<Pair<T, Double>>()
    for (item in items) {
        val text = getText(item)
        var total = 0.0
        var ok = true
        for (tok in tokens) {
            val m = fuzzyMatch(tok, text)
            if (!m.matches) {
                ok = false
                break
            }
            total += m.score
        }
        if (ok) scored += item to total
    }
    return scored.sortedBy { it.second }.map { it.first }
}

private fun isWordBoundary(prev: Char): Boolean =
    prev == '/' || prev == '\\' || prev == '-' || prev == '_' || prev == '.' || prev == ':' || prev.isWhitespace()
