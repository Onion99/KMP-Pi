package dev.pik.schema

/**
 * Linear-time O(|P| * |T|) Thompson NFA regular expression matcher for JSON Schema `pattern`
 * and `patternProperties`. Eliminates catastrophic exponential backtracking (ReDoS) on nested
 * quantifiers and overlapping alternations (e.g. `^(a+)+$`, `^(a|aa)+$`, `^([a-zA-Z]+)*$`).
 *
 * Returns `null` from [compile] for advanced features outside regular languages (lookaround,
 * backreferences, Unicode property escapes `\p{...}`, inline flags `(?i)`, or huge `{m,n}`
 * expansions), allowing the caller to fall back cleanly to the platform engine.
 */
internal class SafeRegex private constructor(
    private val op: IntArray,
    private val arg1: IntArray,
    private val arg2: IntArray,
    private val classes: Array<CharClassMatcher>,
    private val startState: Int,
    private val matchState: Int,
    private val mustStartAtZero: Boolean,
) {
    private class CharClassMatcher(
        val negated: Boolean,
        val maskLo: Long,
        val maskHi: Long,
        val extraStarts: CharArray,
        val extraEnds: CharArray,
        val shorthandMask: Int,
    ) {
        fun matches(ch: Char): Boolean {
            val code = ch.code
            var hit = if (code < 64) {
                ((maskLo ushr code) and 1L) != 0L
            } else if (code < 128) {
                ((maskHi ushr (code - 64)) and 1L) != 0L
            } else {
                false
            }
            if (!hit && extraStarts.isNotEmpty()) {
                for (i in extraStarts.indices) {
                    if (ch >= extraStarts[i] && ch <= extraEnds[i]) {
                        hit = true
                        break
                    }
                }
            }
            if (!hit && shorthandMask != 0) {
                hit = matchesShorthand(ch, shorthandMask)
            }
            return if (negated) !hit else hit
        }
    }

    /**
     * Evaluates whether [text] contains a match in guaranteed O(|P| * |T|) time.
     * Uses timestamped generation arrays instead of clearing boolean arrays per character.
     */
    fun containsMatchIn(text: String): Boolean {
        val numStates = op.size
        val len = text.length
        val curGen = IntArray(numStates)
        val nextGen = IntArray(numStates)
        val curList = IntArray(numStates)
        val nextList = IntArray(numStates)
        val epsStack = IntArray(numStates)
        var curCount = 0
        var gen = 1

        fun addEps(seed: Int, pos: Int, targetGen: IntArray, targetList: IntArray, targetCount: Int, stamp: Int): Int {
            var count = targetCount
            var sp = 0
            epsStack[sp++] = seed
            while (sp > 0) {
                val s = epsStack[--sp]
                if (targetGen[s] == stamp) continue
                targetGen[s] = stamp
                when (op[s]) {
                    OP_SPLIT -> {
                        epsStack[sp++] = arg2[s]
                        epsStack[sp++] = arg1[s]
                    }
                    OP_JMP -> {
                        epsStack[sp++] = arg1[s]
                    }
                    OP_ANCHOR_START -> {
                        if (pos == 0) epsStack[sp++] = arg1[s]
                    }
                    OP_ANCHOR_END -> {
                        if (matchesDollarAt(text, pos, len)) epsStack[sp++] = arg1[s]
                    }
                    else -> {
                        targetList[count++] = s
                    }
                }
            }
            return count
        }

        curCount = addEps(startState, 0, curGen, curList, 0, gen)
        for (i in 0 until curCount) {
            if (curList[i] == matchState) return true
        }

        for (pos in 0 until len) {
            val ch = text[pos]
            val nextPos = pos + 1
            gen++
            var nextCount = 0
            for (i in 0 until curCount) {
                val s = curList[i]
                val matched = when (op[s]) {
                    OP_CHAR -> ch.code == arg1[s]
                    OP_DOT -> !isDotExcluded(ch)
                    OP_CLASS -> classes[arg1[s]].matches(ch)
                    else -> false
                }
                if (matched) {
                    nextCount = addEps(arg2[s], nextPos, nextGen, nextList, nextCount, gen)
                }
            }
            if (!mustStartAtZero) {
                nextCount = addEps(startState, nextPos, nextGen, nextList, nextCount, gen)
            }
            for (i in 0 until nextCount) {
                if (nextList[i] == matchState) return true
            }
            // Swap buffers
            for (i in 0 until nextCount) {
                curList[i] = nextList[i]
            }
            curCount = nextCount
            if (curCount == 0 && mustStartAtZero) return false
        }
        return false
    }

    companion object {
        private const val OP_MATCH: Int = 0
        private const val OP_CHAR: Int = 1
        private const val OP_DOT: Int = 2
        private const val OP_CLASS: Int = 3
        private const val OP_SPLIT: Int = 4
        private const val OP_JMP: Int = 5
        private const val OP_ANCHOR_START: Int = 6
        private const val OP_ANCHOR_END: Int = 7

        private const val SH_DIGIT: Int = 1 shl 0
        private const val SH_NON_DIGIT: Int = 1 shl 1
        private const val SH_WORD: Int = 1 shl 2
        private const val SH_NON_WORD: Int = 1 shl 3
        private const val SH_SPACE: Int = 1 shl 4
        private const val SH_NON_SPACE: Int = 1 shl 5

        private const val MAX_NFA_STATES: Int = 2048
        private const val MAX_QUANTIFIER_EXPAND: Int = 64

        // Match platform Regex `$` and `.` line-terminator semantics accurately across JVM/Native/JS.
        private val DOLLAR_ALLOWS_LF: Boolean = Regex("^a$").containsMatchIn("a\n")
        private val DOLLAR_ALLOWS_CR: Boolean = Regex("^a$").containsMatchIn("a\r")
        private val DOLLAR_ALLOWS_CRLF: Boolean = Regex("^a$").containsMatchIn("a\r\n")
        private val DOLLAR_ALLOWS_UNICODE_LT: Boolean = Regex("^a$").containsMatchIn("a\u0085")
        private val DOT_EXCLUDES_UNICODE_LT: Boolean = !Regex(".").containsMatchIn("\u0085")

        private fun isDotExcluded(ch: Char): Boolean = when (ch) {
            '\n', '\r' -> true
            '\u0085', '\u2028', '\u2029' -> DOT_EXCLUDES_UNICODE_LT
            else -> false
        }

        private fun matchesDollarAt(text: String, pos: Int, len: Int): Boolean {
            if (pos == len) return true
            if (pos == len - 1) {
                val c = text[pos]
                return when (c) {
                    '\n' -> DOLLAR_ALLOWS_LF
                    '\r' -> DOLLAR_ALLOWS_CR
                    '\u0085', '\u2028', '\u2029' -> DOLLAR_ALLOWS_UNICODE_LT
                    else -> false
                }
            }
            if (pos == len - 2 && DOLLAR_ALLOWS_CRLF && text[pos] == '\r' && text[pos + 1] == '\n') {
                return true
            }
            return false
        }

        private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'
        private fun isAsciiWord(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'
        private fun isAsciiSpace(ch: Char): Boolean =
            ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000B' || ch == '\u000C'

        private fun matchesShorthand(ch: Char, mask: Int): Boolean {
            if ((mask and SH_DIGIT) != 0 && isAsciiDigit(ch)) return true
            if ((mask and SH_NON_DIGIT) != 0 && !isAsciiDigit(ch)) return true
            if ((mask and SH_WORD) != 0 && isAsciiWord(ch)) return true
            if ((mask and SH_NON_WORD) != 0 && !isAsciiWord(ch)) return true
            if ((mask and SH_SPACE) != 0 && isAsciiSpace(ch)) return true
            if ((mask and SH_NON_SPACE) != 0 && !isAsciiSpace(ch)) return true
            return false
        }

        /**
         * Compiles [pattern] into a linear-time Thompson NFA if it stays within the regular subset.
         * Returns `null` if the pattern uses lookaround, backreferences, Unicode properties, flags,
         * or exceeds [MAX_NFA_STATES].
         */
        fun compile(pattern: String): SafeRegex? {
            val compiler = Compiler(pattern)
            return compiler.compile()
        }

        private class Frag(val start: Int, val outs: IntArray)

        private class Compiler(private val pat: String) {
            private var pos: Int = 0
            private val len: Int = pat.length
            private var op = IntArray(32)
            private var arg1 = IntArray(32)
            private var arg2 = IntArray(32)
            private var size: Int = 0
            private val classes = ArrayList<CharClassMatcher>()
            private var unsupported: Boolean = false
            private var depth: Int = 0

            private fun emit(opcode: Int, a1: Int = 0, a2: Int = 0): Int {
                if (size >= MAX_NFA_STATES) {
                    unsupported = true
                    return 0
                }
                if (size == op.size) {
                    val newCap = op.size shl 1
                    op = op.copyOf(newCap)
                    arg1 = arg1.copyOf(newCap)
                    arg2 = arg2.copyOf(newCap)
                }
                val id = size++
                op[id] = opcode
                arg1[id] = a1
                arg2[id] = a2
                return id
            }

            private fun patch(outs: IntArray, target: Int) {
                for (entry in outs) {
                    val stateId = entry ushr 1
                    val field = entry and 1
                    if (field == 0) arg1[stateId] = target else arg2[stateId] = target
                }
            }

            private fun out1(stateId: Int): Int = stateId shl 1
            private fun out2(stateId: Int): Int = (stateId shl 1) or 1

            private fun concatOuts(a: IntArray, b: IntArray): IntArray {
                val res = IntArray(a.size + b.size)
                a.copyInto(res, 0)
                b.copyInto(res, a.size)
                return res
            }

            fun compile(): SafeRegex? {
                val frag = parseAlt() ?: return null
                if (unsupported || pos != len) return null
                val m = emit(OP_MATCH)
                if (unsupported) return null
                patch(frag.outs, m)
                val anchoredStart = op[frag.start] == OP_ANCHOR_START
                return SafeRegex(
                    op = op.copyOf(size),
                    arg1 = arg1.copyOf(size),
                    arg2 = arg2.copyOf(size),
                    classes = classes.toTypedArray(),
                    startState = frag.start,
                    matchState = m,
                    mustStartAtZero = anchoredStart,
                )
            }

            private fun parseAlt(): Frag? {
                val first = parseConcat() ?: return null
                if (unsupported) return null
                var cur = first
                while (pos < len && pat[pos] == '|') {
                    pos++
                    val rhs = parseConcat() ?: return null
                    if (unsupported) return null
                    val s = emit(OP_SPLIT, cur.start, rhs.start)
                    if (unsupported) return null
                    cur = Frag(s, concatOuts(cur.outs, rhs.outs))
                }
                return cur
            }

            private fun parseConcat(): Frag? {
                var cur: Frag? = null
                while (pos < len) {
                    val c = pat[pos]
                    if (c == '|' || c == ')') break
                    val term = parseQuantified() ?: return null
                    if (unsupported) return null
                    cur = if (cur == null) {
                        term
                    } else {
                        patch(cur.outs, term.start)
                        Frag(cur.start, term.outs)
                    }
                }
                if (cur != null) return cur
                // Empty alternative (e.g. `a|` or `()`)
                val j = emit(OP_JMP, 0)
                return if (unsupported) null else Frag(j, intArrayOf(out1(j)))
            }

            private fun parseQuantified(): Frag? {
                val atomStartPos = pos
                val atom = parseAtom() ?: return null
                if (unsupported) return null
                val atomEndPos = pos
                if (pos >= len) return atom

                val q = pat[pos]
                var result = atom
                when (q) {
                    '*' -> {
                        pos++
                        skipLazyModifier()
                        if (unsupported) return null
                        val s = emit(OP_SPLIT, atom.start, 0)
                        if (unsupported) return null
                        patch(atom.outs, s)
                        result = Frag(s, intArrayOf(out2(s)))
                    }
                    '+' -> {
                        pos++
                        skipLazyModifier()
                        if (unsupported) return null
                        val s = emit(OP_SPLIT, atom.start, 0)
                        if (unsupported) return null
                        patch(atom.outs, s)
                        result = Frag(atom.start, intArrayOf(out2(s)))
                    }
                    '?' -> {
                        pos++
                        skipLazyModifier()
                        if (unsupported) return null
                        val s = emit(OP_SPLIT, atom.start, 0)
                        if (unsupported) return null
                        result = Frag(s, concatOuts(atom.outs, intArrayOf(out2(s))))
                    }
                    '{' -> {
                        val savedPos = pos
                        val bounds = parseBraceQuantifier()
                        if (bounds != null) {
                            skipLazyModifier()
                            if (unsupported) return null
                            val (minRep, maxRep) = bounds
                            val expanded = buildBoundedRepeat(atom, atomStartPos, atomEndPos, minRep, maxRep) ?: return null
                            result = expanded
                        } else {
                            pos = savedPos
                        }
                    }
                }
                // Guard against chained quantifiers (e.g. a*+) -> bail to platform check
                if (pos < len && (pat[pos] == '*' || pat[pos] == '+' || pat[pos] == '?')) {
                    unsupported = true
                    return null
                }
                return result
            }

            private fun skipLazyModifier() {
                if (pos < len && pat[pos] == '?') {
                    pos++
                } else if (pos < len && pat[pos] == '+') {
                    // Possessive quantifier (JVM-specific) — fall back to platform
                    unsupported = true
                }
            }

            private fun parseBraceQuantifier(): Pair<Int, Int?>? {
                if (pos >= len || pat[pos] != '{') return null
                var i = pos + 1
                var minVal = 0
                var sawMin = false
                while (i < len && pat[i] in '0'..'9') {
                    sawMin = true
                    minVal = minVal * 10 + (pat[i] - '0')
                    if (minVal > MAX_QUANTIFIER_EXPAND) {
                        unsupported = true
                        return null
                    }
                    i++
                }
                if (!sawMin || i >= len) return null
                if (pat[i] == '}') {
                    pos = i + 1
                    return minVal to minVal
                }
                if (pat[i] != ',') return null
                i++
                if (i < len && pat[i] == '}') {
                    pos = i + 1
                    return minVal to null
                }
                var maxVal = 0
                var sawMax = false
                while (i < len && pat[i] in '0'..'9') {
                    sawMax = true
                    maxVal = maxVal * 10 + (pat[i] - '0')
                    if (maxVal > MAX_QUANTIFIER_EXPAND) {
                        unsupported = true
                        return null
                    }
                    i++
                }
                if (!sawMax || i >= len || pat[i] != '}' || maxVal < minVal) return null
                pos = i + 1
                return minVal to maxVal
            }

            private fun buildBoundedRepeat(
                firstCopy: Frag,
                atomStartPos: Int,
                atomEndPos: Int,
                minRep: Int,
                maxRep: Int?,
            ): Frag? {
                fun reparseAtom(): Frag? {
                    val saved = pos
                    pos = atomStartPos
                    val f = parseAtom()
                    if (pos != atomEndPos) unsupported = true
                    pos = saved
                    return if (unsupported) null else f
                }

                var cur: Frag? = null
                fun appendFrag(f: Frag) {
                    cur = if (cur == null) {
                        f
                    } else {
                        patch(cur!!.outs, f.start)
                        Frag(cur!!.start, f.outs)
                    }
                }

                if (minRep == 0 && maxRep == 0) {
                    val j = emit(OP_JMP, 0)
                    return if (unsupported) null else Frag(j, intArrayOf(out1(j)))
                }

                var usedFirst = false
                for (k in 0 until minRep) {
                    val f = if (!usedFirst) {
                        usedFirst = true
                        firstCopy
                    } else {
                        reparseAtom() ?: return null
                    }
                    appendFrag(f)
                }

                if (maxRep == null) {
                    val loopAtom = if (!usedFirst) {
                        usedFirst = true
                        firstCopy
                    } else {
                        reparseAtom() ?: return null
                    }
                    val s = emit(OP_SPLIT, loopAtom.start, 0)
                    if (unsupported) return null
                    patch(loopAtom.outs, s)
                    appendFrag(Frag(s, intArrayOf(out2(s))))
                } else {
                    val optCount = maxRep - minRep
                    for (k in 0 until optCount) {
                        val optAtom = if (!usedFirst) {
                            usedFirst = true
                            firstCopy
                        } else {
                            reparseAtom() ?: return null
                        }
                        val s = emit(OP_SPLIT, optAtom.start, 0)
                        if (unsupported) return null
                        appendFrag(Frag(s, concatOuts(optAtom.outs, intArrayOf(out2(s)))))
                    }
                }
                return cur
            }

            private fun parseAtom(): Frag? {
                if (pos >= len) return null
                return when (val c = pat[pos]) {
                    '^' -> {
                        pos++
                        val s = emit(OP_ANCHOR_START, 0)
                        if (unsupported) null else Frag(s, intArrayOf(out1(s)))
                    }
                    '$' -> {
                        pos++
                        val s = emit(OP_ANCHOR_END, 0)
                        if (unsupported) null else Frag(s, intArrayOf(out1(s)))
                    }
                    '.' -> {
                        pos++
                        val s = emit(OP_DOT, 0, 0)
                        if (unsupported) null else Frag(s, intArrayOf(out2(s)))
                    }
                    '(' -> {
                        pos++
                        if (++depth > 64) {
                            unsupported = true
                            return null
                        }
                        if (pos < len && pat[pos] == '?') {
                            if (pos + 1 < len && pat[pos + 1] == ':') {
                                pos += 2
                            } else {
                                // Lookaround, named group, inline flags -> fallback
                                unsupported = true
                                return null
                            }
                        }
                        val inner = parseAlt() ?: return null
                        if (pos >= len || pat[pos] != ')') {
                            unsupported = true
                            return null
                        }
                        pos++
                        depth--
                        inner
                    }
                    '[' -> parseCharClass()
                    '\\' -> parseEscape()
                    '*', '+', '?', ')' -> {
                        unsupported = true
                        null
                    }
                    else -> {
                        pos++
                        val s = emit(OP_CHAR, c.code, 0)
                        if (unsupported) null else Frag(s, intArrayOf(out2(s)))
                    }
                }
            }

            private fun parseEscape(): Frag? {
                pos++ // skip '\'
                if (pos >= len) {
                    unsupported = true
                    return null
                }
                val e = pat[pos++]
                val shorthand = when (e) {
                    'd' -> SH_DIGIT
                    'D' -> SH_NON_DIGIT
                    'w' -> SH_WORD
                    'W' -> SH_NON_WORD
                    's' -> SH_SPACE
                    'S' -> SH_NON_SPACE
                    else -> 0
                }
                if (shorthand != 0) {
                    val idx = classes.size
                    classes.add(CharClassMatcher(false, 0L, 0L, CharArray(0), CharArray(0), shorthand))
                    val s = emit(OP_CLASS, idx, 0)
                    return if (unsupported) null else Frag(s, intArrayOf(out2(s)))
                }
                val lit: Char? = when (e) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'f' -> '\u000C'
                    'v' -> '\u000B'
                    '0' -> '\u0000'
                    '\\', '.', '^', '$', '*', '+', '?', '(', ')', '[', ']', '{', '}', '|', '/', '-', '_' -> e
                    'x' -> parseHexEscape(2)
                    'u' -> parseHexEscape(4)
                    else -> {
                        // Backreference (\1..\9), \b, \B, \p{...}, \P{...}, \A, \z, etc. -> fallback
                        unsupported = true
                        null
                    }
                }
                if (lit == null || unsupported) return null
                val s = emit(OP_CHAR, lit.code, 0)
                return if (unsupported) null else Frag(s, intArrayOf(out2(s)))
            }

            private fun parseHexEscape(digits: Int): Char? {
                if (pos + digits > len) {
                    unsupported = true
                    return null
                }
                var v = 0
                for (k in 0 until digits) {
                    val h = hexDigitValue(pat[pos + k])
                    if (h < 0) {
                        unsupported = true
                        return null
                    }
                    v = (v shl 4) or h
                }
                pos += digits
                return v.toChar()
            }

            private fun parseCharClass(): Frag? {
                pos++ // skip '['
                if (pos >= len) {
                    unsupported = true
                    return null
                }
                var negated = false
                if (pat[pos] == '^') {
                    negated = true
                    pos++
                }
                var maskLo = 0L
                var maskHi = 0L
                var shorthandMask = 0
                val extraStarts = ArrayList<Char>()
                val extraEnds = ArrayList<Char>()

                fun addChar(ch: Char) {
                    val code = ch.code
                    if (code < 64) {
                        maskLo = maskLo or (1L shl code)
                    } else if (code < 128) {
                        maskHi = maskHi or (1L shl (code - 64))
                    } else {
                        extraStarts.add(ch)
                        extraEnds.add(ch)
                    }
                }

                fun addRange(lo: Char, hi: Char) {
                    if (hi < lo) {
                        unsupported = true
                        return
                    }
                    if (hi.code < 128) {
                        for (c in lo.code..hi.code) {
                            if (c < 64) maskLo = maskLo or (1L shl c) else maskHi = maskHi or (1L shl (c - 64))
                        }
                    } else {
                        extraStarts.add(lo)
                        extraEnds.add(hi)
                    }
                }

                fun readClassAtom(): Int {
                    // Returns char code (>= 0), or -1 if shorthand added, or -2 if unsupported
                    val c = pat[pos]
                    if (c == '[' || (c == '&' && pos + 1 < len && pat[pos + 1] == '&')) {
                        // Nested Java character classes / intersection -> fallback
                        unsupported = true
                        return -2
                    }
                    if (c == '\\') {
                        pos++
                        if (pos >= len) {
                            unsupported = true
                            return -2
                        }
                        val e = pat[pos++]
                        val sh = when (e) {
                            'd' -> SH_DIGIT
                            'D' -> SH_NON_DIGIT
                            'w' -> SH_WORD
                            'W' -> SH_NON_WORD
                            's' -> SH_SPACE
                            'S' -> SH_NON_SPACE
                            else -> 0
                        }
                        if (sh != 0) {
                            shorthandMask = shorthandMask or sh
                            return -1
                        }
                        val lit = when (e) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'f' -> '\u000C'
                            'v' -> '\u000B'
                            '0' -> '\u0000'
                            '\\', '-', ']', '[', '^', '/', '.', '+', '*', '?', '(', ')', '{', '}', '|', '$', '_' -> e
                            'x' -> parseHexEscape(2)
                            'u' -> parseHexEscape(4)
                            else -> {
                                unsupported = true
                                null
                            }
                        } ?: return -2
                        return lit.code
                    }
                    pos++
                    return c.code
                }

                var first = true
                while (pos < len) {
                    if (!first && pat[pos] == ']') {
                        pos++
                        val idx = classes.size
                        classes.add(
                            CharClassMatcher(
                                negated = negated,
                                maskLo = maskLo,
                                maskHi = maskHi,
                                extraStarts = extraStarts.toCharArray(),
                                extraEnds = extraEnds.toCharArray(),
                                shorthandMask = shorthandMask,
                            ),
                        )
                        val s = emit(OP_CLASS, idx, 0)
                        return if (unsupported) null else Frag(s, intArrayOf(out2(s)))
                    }
                    first = false
                    val atomPos = pos
                    val a = readClassAtom()
                    if (unsupported || a == -2) return null
                    if (a >= 0) {
                        if (pos + 1 < len && pat[pos] == '-' && pat[pos + 1] != ']') {
                            // Unescaped leading '-' starting a range (e.g. [--0]) is platform-specific -> fallback
                            if (pat[atomPos] == '-') {
                                unsupported = true
                                return null
                            }
                            pos++ // consume '-'
                            val b = readClassAtom()
                            if (unsupported || b < 0) {
                                unsupported = true
                                return null
                            }
                            addRange(a.toChar(), b.toChar())
                            if (unsupported) return null
                        } else {
                            addChar(a.toChar())
                        }
                    }
                }
                unsupported = true
                return null
            }

            private fun hexDigitValue(c: Char): Int = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> 10 + (c - 'a')
                in 'A'..'F' -> 10 + (c - 'A')
                else -> -1
            }
        }
    }
}
