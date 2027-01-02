package dev.pik.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.truncate

private const val TYPE_NULL: Int = 1 shl 0
private const val TYPE_BOOLEAN: Int = 1 shl 1
private const val TYPE_STRING: Int = 1 shl 2
private const val TYPE_NUMBER: Int = 1 shl 3
private const val TYPE_INTEGER: Int = 1 shl 4
private const val TYPE_ARRAY: Int = 1 shl 5
private const val TYPE_OBJECT: Int = 1 shl 6

private const val ALL_TYPES_MASK: Int =
    TYPE_NULL or TYPE_BOOLEAN or TYPE_STRING or TYPE_NUMBER or TYPE_INTEGER or TYPE_ARRAY or TYPE_OBJECT

private const val MAX_LISTED_ENUM_VALUES: Int = 20
private const val MAX_SCHEMA_DEPTH: Int = 512

private class CompiledPattern(
    val raw: String,
    val regex: Regex?,
    val safe: SafeRegex?,
    val asciiFast: CompiledAsciiCharClass?,
    val invalid: Boolean,
) {
    fun containsMatchIn(text: String): Boolean {
        if (invalid) return false
        val fast = asciiFast
        if (fast != null && regex != null) {
            return fast.matches(text, regex)
        }
        val s = safe
        if (s != null) {
            return s.containsMatchIn(text)
        }
        return regex?.containsMatchIn(text) ?: false
    }

    companion object {
        fun compile(raw: String, cache: MutableMap<String, CompiledPattern>): CompiledPattern {
            cache[raw]?.let { return it }
            val compiledRegex = runCatching { Regex(raw) }.getOrNull()
            val result = if (compiledRegex == null) {
                CompiledPattern(raw = raw, regex = null, safe = null, asciiFast = null, invalid = true)
            } else {
                val ascii = CompiledAsciiCharClass.compile(raw)
                val safe = if (ascii == null) SafeRegex.compile(raw) else null
                CompiledPattern(raw = raw, regex = compiledRegex, safe = safe, asciiFast = ascii, invalid = false)
            }
            cache[raw] = result
            return result
        }
    }
}

private fun parseNonNegIntegralLong(prim: JsonPrimitive?): Long? {
    if (prim == null || prim.isString || prim is JsonNull) return null
    prim.longOrNull?.let { return it }
    val d = prim.doubleOrNull ?: return null
    if (!d.isFinite() || floor(d) != d || !doubleFitsLong(d)) return null
    return d.toLong()
}

private const val ENUM_KIND_NULL: Int = 0
private const val ENUM_KIND_STRING: Int = 1
private const val ENUM_KIND_BOOL: Int = 2
private const val ENUM_KIND_INT: Int = 3
private const val ENUM_KIND_NUM: Int = 4

private class CompiledAsciiCharClass(
    private val maskLo: Long,
    private val maskHi: Long,
    private val requireNonEmpty: Boolean,
) {
    fun matches(text: String, fallbackRegex: Regex): Boolean {
        val len = text.length
        if (len == 0) return !requireNonEmpty
        for (i in 0 until len) {
            val code = text[i].code
            val ok = if (code < 64) {
                ((maskLo ushr code) and 1L) != 0L
            } else if (code < 128) {
                ((maskHi ushr (code - 64)) and 1L) != 0L
            } else {
                false
            }
            if (!ok) {
                // Delegate trailing line terminators (\n, \r, \r\n, \u0085, \u2028, \u2029) to platform Regex
                // because JVM `$` matches before any Unicode line terminator at end-of-input.
                if ((i == len - 1 && (code == 10 || code == 13 || code == 0x85 || code == 0x2028 || code == 0x2029)) ||
                    (i == len - 2 && code == 13 && text[i + 1] == '\n')
                ) {
                    return fallbackRegex.containsMatchIn(text)
                }
                return false
            }
        }
        return true
    }

    companion object {
        fun compile(pattern: String): CompiledAsciiCharClass? {
            val len = pattern.length
            if (len < 6 || pattern[0] != '^' || pattern[1] != '[' || pattern[len - 1] != '$') return null
            val quant = pattern[len - 2]
            if (quant != '+' && quant != '*') return null
            if (pattern[len - 3] != ']') return null
            val bodyStart = 2
            val bodyEnd = len - 3
            if (bodyStart >= bodyEnd) return null
            if (pattern[bodyStart] == '^') return null

            var lo = 0L
            var hi = 0L
            fun addChar(code: Int) {
                if (code < 64) lo = lo or (1L shl code) else hi = hi or (1L shl (code - 64))
            }
            fun readAtom(pos: Int): Long {
                val c = pattern[pos]
                if (c == '[' || c == ']') return -1L
                if (c == '&' && pos + 1 < bodyEnd && pattern[pos + 1] == '&') return -1L
                if (c == '\\') {
                    if (pos + 1 >= bodyEnd) return -1L
                    val esc = pattern[pos + 1]
                    if (esc != '-' && esc != '/' && esc != '.' && esc != '\\' && esc != '_' && esc != '+') return -1L
                    return (esc.code.toLong() shl 32) or (pos + 2).toLong()
                }
                val code = c.code
                if (code !in 0x20..0x7E) return -1L
                return (code.toLong() shl 32) or (pos + 1).toLong()
            }

            var i = bodyStart
            while (i < bodyEnd) {
                val first = readAtom(i)
                if (first < 0L) return null
                val startCode = (first ushr 32).toInt()
                val nextPos = first.toInt()
                if (nextPos + 1 < bodyEnd && pattern[nextPos] == '-') {
                    // Unescaped '-' starting a range (e.g. [--0], [a-b--z]) has platform-specific semantics; fall back.
                    if (pattern[i] == '-') return null
                    val second = readAtom(nextPos + 1)
                    if (second < 0L) return null
                    val endCode = (second ushr 32).toInt()
                    if (endCode < startCode) return null
                    for (c in startCode..endCode) addChar(c)
                    i = second.toInt()
                } else {
                    addChar(startCode)
                    i = nextPos
                }
            }
            return CompiledAsciiCharClass(lo, hi, requireNonEmpty = quant == '+')
        }
    }
}

private class TaggedUnionDispatch(
    val tagKey: String,
    val byTag: Map<String, List<CompiledNode>>,
    val allRequireObject: Boolean,
)

private class TypeBucketUnionDispatch(
    private val byType: Array<Array<CompiledNode>>,
) {
    fun candidatesFor(value: JsonElement): Array<CompiledNode> {
        val idx = when (value) {
            is JsonNull -> 0
            is JsonArray -> 4
            is JsonObject -> 5
            is JsonPrimitive -> when {
                value.isString -> 2
                isJsonBooleanLiteral(value.content) -> 1
                else -> 3
            }
        }
        return byType[idx]
    }
}

private class CheckMemo {
    private var nonStrictTable: HashMap<CompiledNode, IdentityMap<JsonElement, Boolean>>? = null
    private var strictTable: HashMap<CompiledNode, IdentityMap<JsonElement, Boolean>>? = null
    var cuts: Int = 0

    fun lookup(node: CompiledNode, value: JsonElement, strictInteger: Boolean): Boolean? =
        (if (strictInteger) strictTable else nonStrictTable)?.get(node)?.get(value)

    fun store(node: CompiledNode, value: JsonElement, strictInteger: Boolean, result: Boolean) {
        val map = if (strictInteger) {
            strictTable ?: HashMap<CompiledNode, IdentityMap<JsonElement, Boolean>>(8).also { strictTable = it }
        } else {
            nonStrictTable ?: HashMap<CompiledNode, IdentityMap<JsonElement, Boolean>>(8).also { nonStrictTable = it }
        }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }
}

private class ValidateMemo(
    val checkMemo: CheckMemo = CheckMemo(),
) {
    private var visited: HashMap<CompiledNode, IdentityMap<JsonElement, HashSet<String>>>? = null

    fun markVisited(node: CompiledNode, value: JsonElement, path: String): Boolean {
        val map = visited ?: HashMap<CompiledNode, IdentityMap<JsonElement, HashSet<String>>>(8).also { visited = it }
        val byVal = map.getOrPut(node) { IdentityMap() }
        val paths = byVal[value] ?: HashSet<String>(2).also { byVal[value] = it }
        return paths.add(path)
    }
}

private class CoercionState {
    companion object {
        const val STAGE_NODE: Int = 1
        const val STAGE_REF: Int = 2
        const val STAGE_UNION_ANY: Int = 4
        const val STAGE_UNION_ONE: Int = 8
        const val STAGE_ALLOF: Int = 16
        const val STAGE_OBJ: Int = 32
        const val STAGE_ARR_WRAP: Int = 64
    }

    private var activeConvert: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>? = null
    private var activeCoerce: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>? = null
    private var activeDrop: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>? = null
    private var dropAnyOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var dropOneOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var dropAnyOfReqMemo: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>? = null
    private var dropOneOfReqMemo: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>? = null
    private var dropNodeMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var dropNodeReqMemo: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>? = null
    private var convertUnionAnyMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var convertUnionOneMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var convertAllOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var convertObjMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var convertRefSibMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var coerceAnyOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var coerceOneOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var coerceAllOfMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var coerceObjMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null
    private var coerceRefSibMemo: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>? = null

    /** Incremented whenever a cycle cut fires so results depending on a cycle cut are never memoized. */
    var cuts: Int = 0

    fun enterDrop(node: CompiledNode, value: JsonElement, stage: Int): Boolean {
        val map = activeDrop ?: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>(4).also { activeDrop = it }
        val entered = enter(map, node, value, stage)
        if (!entered) cuts++
        return entered
    }
    fun leaveDrop(node: CompiledNode, value: JsonElement, stage: Int) {
        activeDrop?.let { leave(it, node, value, stage) }
    }

    fun lookupDropNode(node: CompiledNode, value: JsonElement, extraRequired: Set<String> = emptySet()): JsonElement? =
        if (extraRequired.isEmpty()) {
            dropNodeMemo?.get(node)?.get(value)
        } else {
            dropNodeReqMemo?.get(node)?.get(value)?.get(extraRequired)
        }

    fun storeDropNode(node: CompiledNode, value: JsonElement, result: JsonElement, extraRequired: Set<String> = emptySet()) {
        if (extraRequired.isEmpty()) {
            val map = dropNodeMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { dropNodeMemo = it }
            map.getOrPut(node) { IdentityMap() }[value] = result
        } else {
            val map = dropNodeReqMemo
                ?: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>(4).also { dropNodeReqMemo = it }
            val byVal = map.getOrPut(node) { IdentityMap() }
            val byReq = byVal[value] ?: HashMap<Set<String>, JsonElement>(2).also { byVal[value] = it }
            byReq[extraRequired] = result
        }
    }

    fun lookupDropUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement, extraRequired: Set<String>): JsonElement? =
        if (extraRequired.isEmpty()) {
            (if (isOneOf) dropOneOfMemo else dropAnyOfMemo)?.get(node)?.get(value)
        } else {
            (if (isOneOf) dropOneOfReqMemo else dropAnyOfReqMemo)?.get(node)?.get(value)?.get(extraRequired)
        }

    fun storeDropUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement, extraRequired: Set<String>, result: JsonElement) {
        if (extraRequired.isEmpty()) {
            val map = if (isOneOf) {
                dropOneOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { dropOneOfMemo = it }
            } else {
                dropAnyOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { dropAnyOfMemo = it }
            }
            map.getOrPut(node) { IdentityMap() }[value] = result
        } else {
            val map = if (isOneOf) {
                dropOneOfReqMemo
                    ?: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>(4).also { dropOneOfReqMemo = it }
            } else {
                dropAnyOfReqMemo
                    ?: HashMap<CompiledNode, IdentityMap<JsonElement, HashMap<Set<String>, JsonElement>>>(4).also { dropAnyOfReqMemo = it }
            }
            val byVal = map.getOrPut(node) { IdentityMap() }
            val byReq = byVal[value] ?: HashMap<Set<String>, JsonElement>(2).also { byVal[value] = it }
            byReq[extraRequired] = result
        }
    }

    fun enterConvert(node: CompiledNode, value: JsonElement, stage: Int): Boolean {
        val map = activeConvert ?: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>(4).also { activeConvert = it }
        val entered = enter(map, node, value, stage)
        if (!entered) cuts++
        return entered
    }
    fun leaveConvert(node: CompiledNode, value: JsonElement, stage: Int) {
        activeConvert?.let { leave(it, node, value, stage) }
    }

    fun lookupConvertAllOf(node: CompiledNode, value: JsonElement): JsonElement? =
        convertAllOfMemo?.get(node)?.get(value)

    fun storeConvertAllOf(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = convertAllOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { convertAllOfMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupConvertObj(node: CompiledNode, value: JsonElement): JsonElement? =
        convertObjMemo?.get(node)?.get(value)

    fun storeConvertObj(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = convertObjMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { convertObjMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupConvertRefSib(node: CompiledNode, value: JsonElement): JsonElement? =
        convertRefSibMemo?.get(node)?.get(value)

    fun storeConvertRefSib(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = convertRefSibMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { convertRefSibMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun enterCoerce(node: CompiledNode, value: JsonElement, stage: Int): Boolean {
        val map = activeCoerce ?: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>(4).also { activeCoerce = it }
        val entered = enter(map, node, value, stage)
        if (!entered) cuts++
        return entered
    }
    fun leaveCoerce(node: CompiledNode, value: JsonElement, stage: Int) {
        activeCoerce?.let { leave(it, node, value, stage) }
    }

    fun lookupCoerceAllOf(node: CompiledNode, value: JsonElement): JsonElement? =
        coerceAllOfMemo?.get(node)?.get(value)

    fun storeCoerceAllOf(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = coerceAllOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { coerceAllOfMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupCoerceObj(node: CompiledNode, value: JsonElement): JsonElement? =
        coerceObjMemo?.get(node)?.get(value)

    fun storeCoerceObj(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = coerceObjMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { coerceObjMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupCoerceRefSib(node: CompiledNode, value: JsonElement): JsonElement? =
        coerceRefSibMemo?.get(node)?.get(value)

    fun storeCoerceRefSib(node: CompiledNode, value: JsonElement, result: JsonElement) {
        val map = coerceRefSibMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { coerceRefSibMemo = it }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupConvertUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement): JsonElement? =
        (if (isOneOf) convertUnionOneMemo else convertUnionAnyMemo)?.get(node)?.get(value)

    fun storeConvertUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement, result: JsonElement) {
        val map = if (isOneOf) {
            convertUnionOneMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { convertUnionOneMemo = it }
        } else {
            convertUnionAnyMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { convertUnionAnyMemo = it }
        }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    fun lookupCoerceUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement): JsonElement? =
        (if (isOneOf) coerceOneOfMemo else coerceAnyOfMemo)?.get(node)?.get(value)

    fun storeCoerceUnion(node: CompiledNode, isOneOf: Boolean, value: JsonElement, result: JsonElement) {
        val map = if (isOneOf) {
            coerceOneOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { coerceOneOfMemo = it }
        } else {
            coerceAnyOfMemo ?: HashMap<CompiledNode, IdentityMap<JsonElement, JsonElement>>(4).also { coerceAnyOfMemo = it }
        }
        map.getOrPut(node) { IdentityMap() }[value] = result
    }

    private fun enter(
        table: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>,
        node: CompiledNode,
        value: JsonElement,
        stage: Int,
    ): Boolean {
        val idMap = table.getOrPut(node) { IdentityMap() }
        val mask = idMap[value] ?: 0
        if ((mask and stage) != 0) return false
        idMap[value] = mask or stage
        return true
    }

    private fun leave(table: HashMap<CompiledNode, IdentityMap<JsonElement, Int>>, node: CompiledNode, value: JsonElement, stage: Int) {
        val idMap = table[node] ?: return
        val mask = idMap[value] ?: return
        idMap[value] = mask and stage.inv()
    }
}

/**
 * Exact, zero-FP-drift representation of a positive JSON Schema `multipleOf` divisor.
 * Normalized as `unscaled * 10^exp10` with no trailing base-10 zeros in `unscaled`.
 *
 * Mathematical invariant: for positive normalized `val = u * 10^a` (`u % 10 != 0`) and
 * `mult = m * 10^b` (`m % 10 != 0`), `val / mult` is an integer iff `a >= b` and
 * `(u * 10^(a - b)) % m == 0`.
 */
private class CompiledMultipleOf private constructor(
    val displayText: String,
    val exactLong: Long?,       // positive Long integer when multipleOf has no fractional part (b >= 0 and fits Long)
    val normLong: Long?,        // normalized unscaled mantissa `m` (no trailing zeros) when fits <= 18 digits
    val normExp10: Int,         // exponent `b` for `m * 10^b`
    val bigMantissa: IntArray?, // base-10^9 limbs (little-endian) when `m` exceeds 18 digits
    val bigNormMantissa: IntArray? = null, // Knuth-D normalized `bigMantissa * bigScale` (same limb length)
    val bigScale: Long = 1L,
) {
    fun matches(raw: String, longVal: Long?): Boolean {
        if (longVal != null) {
            if (longVal == 0L) return true
            val exLong = exactLong
            if (exLong != null) return longVal % exLong == 0L
            // Fast path when value is a non-zero Long integer and multipleOf is a normalized decimal
            val m = normLong
            if (m != null) {
                var u = if (longVal == Long.MIN_VALUE) {
                    return matchesRawDecimal(raw)
                } else {
                    abs(longVal)
                }
                var a = 0
                while (u % 10L == 0L) {
                    u /= 10L
                    a++
                }
                if (a < normExp10) return false
                if (m == 1L) return true
                val shift = a.toLong() - normExp10.toLong()
                val remU = u % m
                if (remU == 0L) return true
                if (shift == 0L) return false
                val pow10 = pow10ModLong(shift, m)
                return mulModLong(remU, pow10, m) == 0L
            }
        }
        return matchesRawDecimal(raw)
    }

    private fun matchesRawDecimal(raw: String): Boolean {
        val len = raw.length
        if (len == 0) return false
        var i = 0
        if (raw[0] == '-' || raw[0] == '+') i++
        if (i >= len) return false

        // Locate integer digits, fractional digits, and optional scientific exponent in one pass
        val intStart = i
        while (i < len && raw[i] in '0'..'9') i++
        val intEnd = i
        var fracStart = i
        var fracEnd = i
        if (i < len && raw[i] == '.') {
            i++
            fracStart = i
            while (i < len && raw[i] in '0'..'9') i++
            fracEnd = i
        }
        if (intEnd == intStart && fracEnd == fracStart) return false

        var exp10 = 0L
        if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
            i++
            var expNeg = false
            if (i < len && (raw[i] == '+' || raw[i] == '-')) {
                expNeg = raw[i] == '-'
                i++
            }
            val expStart = i
            var expAcc = 0L
            while (i < len && raw[i] in '0'..'9') {
                if (expAcc < 1_000_000_000L) {
                    expAcc = expAcc * 10L + (raw[i].code - '0'.code)
                }
                i++
            }
            if (i == expStart) return false
            exp10 = if (expNeg) -expAcc else expAcc
        }
        if (i != len) return false

        // Trim leading zeros across int + frac and trailing zeros across frac + int
        val totalRawDigits = (intEnd - intStart) + (fracEnd - fracStart)
        val fracLen = fracEnd - fracStart

        fun digitAt(pos: Int): Char {
            val intLen = intEnd - intStart
            return if (pos < intLen) raw[intStart + pos] else raw[fracStart + (pos - intLen)]
        }

        var firstNonZero = 0
        while (firstNonZero < totalRawDigits && digitAt(firstNonZero) == '0') firstNonZero++
        if (firstNonZero == totalRawDigits) return true // zero is a multiple of every positive number

        var lastNonZero = totalRawDigits - 1
        while (lastNonZero > firstNonZero && digitAt(lastNonZero) == '0') lastNonZero--

        val trailingZeros = (totalRawDigits - 1) - lastNonZero
        val aLong = exp10 - fracLen.toLong() + trailingZeros.toLong()
        val bLong = normExp10.toLong()
        if (aLong < bLong) return false
        val shiftLong = aLong - bLong
        val sigLen = lastNonZero - firstNonZero + 1

        // Fast Long path when divisor fits in normLong (up to 18 digits)
        val m = normLong
        if (m != null) {
            if (m == 1L) return true
            var rem = 0L
            if (sigLen <= 18) {
                var u = 0L
                var p = firstNonZero
                while (p <= lastNonZero) {
                    u = u * 10L + (digitAt(p).code - '0'.code)
                    p++
                }
                rem = u % m
            } else {
                // Stream arbitrary number of digits modulo m with zero allocation
                var p = firstNonZero
                while (p <= lastNonZero) {
                    rem = mulModLong(rem, 10L, m)
                    val d = (digitAt(p).code - '0'.code).toLong()
                    rem = addModLong(rem, if (d >= m) d % m else d, m)
                    p++
                }
            }
            if (rem == 0L) return true
            if (shiftLong == 0L) return false
            val pow10 = pow10ModLong(shiftLong, m)
            return mulModLong(rem, pow10, m) == 0L
        }

        // Exact arbitrary-precision fallback when divisor itself exceeds 18 significant digits:
        // O(sigLen * L + log(shift) * L^2) streaming modular exponentiation with zero per-step allocations.
        val divisorLimbs = bigMantissa ?: return false
        val normLimbs = bigNormMantissa ?: return false
        val l = divisorLimbs.size
        val rem = IntArray(l)
        val work = IntArray(2 * l + 2)

        // Step 1: stream `u` 9 digits at a time into `rem = u mod divisor`
        var p = firstNonZero
        while (p <= lastNonZero) {
            val end = (p + 9).coerceAtMost(lastNonZero + 1)
            var chunkVal = 0L
            var chunkPow = 1L
            while (p < end) {
                chunkVal = chunkVal * 10L + (digitAt(p).code - '0'.code).toLong()
                chunkPow *= 10L
                p++
            }
            bigMulAddSmallMod(rem, chunkPow, chunkVal, divisorLimbs, normLimbs, bigScale, work)
        }
        if (bigIsZero(rem)) return true
        if (shiftLong == 0L) return false

        // Step 2: compute `pow10 = 10^shiftLong mod divisor` via binary exponentiation
        val pow10 = IntArray(l)
        pow10[0] = 1
        val base = IntArray(l)
        base[0] = 10
        val tmp = IntArray(l)
        var e = shiftLong
        while (e > 0L) {
            if ((e and 1L) != 0L) {
                bigMulMod(pow10, base, tmp, divisorLimbs, normLimbs, bigScale, work)
                tmp.copyInto(pow10)
            }
            e = e ushr 1
            if (e > 0L) {
                bigMulMod(base, base, tmp, divisorLimbs, normLimbs, bigScale, work)
                tmp.copyInto(base)
            }
        }

        // Step 3: `(u * 10^shiftLong) mod divisor == 0`
        bigMulMod(rem, pow10, tmp, divisorLimbs, normLimbs, bigScale, work)
        return bigIsZero(tmp)
    }

    companion object {
        fun compile(prim: JsonPrimitive): CompiledMultipleOf? {
            if (prim.isString || prim is JsonNull) return null
            val raw = prim.content
            val len = raw.length
            if (len == 0) return null
            var i = 0
            if (raw[i] == '-') return null
            if (raw[i] == '+') i++
            val intStart = i
            while (i < len && raw[i] in '0'..'9') i++
            val intEnd = i
            var fracStart = i
            var fracEnd = i
            if (i < len && raw[i] == '.') {
                i++
                fracStart = i
                while (i < len && raw[i] in '0'..'9') i++
                fracEnd = i
            }
            var exp10 = 0L
            if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
                i++
                var expNeg = false
                if (i < len && (raw[i] == '+' || raw[i] == '-')) {
                    expNeg = raw[i] == '-'
                    i++
                }
                val expStart = i
                var expAcc = 0L
                while (i < len && raw[i] in '0'..'9') {
                    if (expAcc < 1_000_000_000L) expAcc = expAcc * 10L + (raw[i].code - '0'.code)
                    i++
                }
                if (i == expStart) return null
                exp10 = if (expNeg) -expAcc else expAcc
            }
            if (i != len) return null
            val totalRawDigits = (intEnd - intStart) + (fracEnd - fracStart)
            if (totalRawDigits == 0) return null
            val fracLen = fracEnd - fracStart

            fun digitAt(pos: Int): Char {
                val intLen = intEnd - intStart
                return if (pos < intLen) raw[intStart + pos] else raw[fracStart + (pos - intLen)]
            }

            var firstNonZero = 0
            while (firstNonZero < totalRawDigits && digitAt(firstNonZero) == '0') firstNonZero++
            if (firstNonZero == totalRawDigits) return null
            var lastNonZero = totalRawDigits - 1
            while (lastNonZero > firstNonZero && digitAt(lastNonZero) == '0') lastNonZero--

            val trailingZeros = (totalRawDigits - 1) - lastNonZero
            val bLong = exp10 - fracLen.toLong() + trailingZeros.toLong()
            if (bLong < Int.MIN_VALUE.toLong() || bLong > Int.MAX_VALUE.toLong()) return null
            val b = bLong.toInt()
            val sigLen = lastNonZero - firstNonZero + 1
            val d = prim.doubleOrNull
            val displayText = if (d != null && d.isFinite() && d > 0.0 && sigLen <= 15) d.toString() else raw

            val normLong: Long? = if (sigLen <= 18) {
                var u = 0L
                var p = firstNonZero
                while (p <= lastNonZero) {
                    u = u * 10L + (digitAt(p).code - '0'.code)
                    p++
                }
                u
            } else {
                null
            }

            val exactLong: Long? = if (normLong != null && b >= 0 && b <= 18) {
                var v = normLong
                var ok = true
                repeat(b) {
                    if (v > Long.MAX_VALUE / 10L) {
                        ok = false
                    } else {
                        v *= 10L
                    }
                }
                if (ok) v else null
            } else {
                null
            }

            val bigMantissa: IntArray? = if (normLong == null) {
                val sb = StringBuilder(sigLen)
                var p = firstNonZero
                while (p <= lastNonZero) {
                    sb.append(digitAt(p))
                    p++
                }
                parseBigUintBase1e9(sb)
            } else {
                null
            }
            val bigScale: Long
            val bigNormMantissa: IntArray?
            if (bigMantissa != null && bigMantissa.size >= 2) {
                bigScale = (BIG_BASE / (bigMantissa[bigMantissa.size - 1].toLong() + 1L)).coerceAtLeast(1L)
                bigNormMantissa = bigMulScalarExact(bigMantissa, bigScale)
            } else {
                bigScale = 1L
                bigNormMantissa = bigMantissa
            }

            return CompiledMultipleOf(
                displayText = displayText,
                exactLong = exactLong,
                normLong = normLong,
                normExp10 = b,
                bigMantissa = bigMantissa,
                bigNormMantissa = bigNormMantissa,
                bigScale = bigScale,
            )
        }
    }
}

private fun mulModLong(a: Long, b: Long, mod: Long): Long {
    if (mod <= 3_000_000_000L) return ((a % mod) * (b % mod)) % mod
    var x = a % mod
    var y = b % mod
    var res = 0L
    while (y > 0L) {
        if ((y and 1L) != 0L) {
            res = addModLong(res, x, mod)
        }
        x = addModLong(x, x, mod)
        y = y ushr 1
    }
    return res
}

private fun addModLong(a: Long, b: Long, mod: Long): Long {
    val diff = mod - a
    return if (b >= diff) b - diff else a + b
}

private fun pow10ModLong(exp: Long, mod: Long): Long {
    if (mod == 1L) return 0L
    var result = 1L
    var base = 10L % mod
    var e = exp
    while (e > 0L) {
        if ((e and 1L) != 0L) result = mulModLong(result, base, mod)
        base = mulModLong(base, base, mod)
        e = e ushr 1
    }
    return result
}

private fun pow10ModLong(exp: Int, mod: Long): Long = pow10ModLong(exp.toLong(), mod)

private const val BIG_BASE: Long = 1_000_000_000L

private fun parseBigUintBase1e9(digits: CharSequence): IntArray {
    val n = digits.length
    val limbCount = (n + 8) / 9
    val limbs = IntArray(limbCount)
    var limbIdx = 0
    var end = n
    while (end > 0) {
        val start = (end - 9).coerceAtLeast(0)
        var v = 0
        var i = start
        while (i < end) {
            v = v * 10 + (digits[i].code - '0'.code)
            i++
        }
        limbs[limbIdx++] = v
        end = start
    }
    return trimBigLimbs(limbs)
}

private fun trimBigLimbs(limbs: IntArray): IntArray {
    var top = limbs.size
    while (top > 1 && limbs[top - 1] == 0) top--
    return if (top == limbs.size) limbs else limbs.copyOf(top)
}

private fun compareBigLimbs(a: IntArray, aLen: Int, b: IntArray): Int {
    if (aLen != b.size) return aLen.compareTo(b.size)
    for (i in aLen - 1 downTo 0) {
        val av = a[i]
        val bv = b[i]
        if (av != bv) return av.compareTo(bv)
    }
    return 0
}

private fun bigIsZero(a: IntArray): Boolean {
    for (i in a.indices) if (a[i] != 0) return false
    return true
}

private fun bigMulScalarExact(a: IntArray, scale: Long): IntArray {
    if (scale == 1L) return a.copyOf()
    val out = IntArray(a.size)
    var carry = 0L
    for (i in a.indices) {
        val v = a[i].toLong() * scale + carry
        out[i] = (v % BIG_BASE).toInt()
        carry = v / BIG_BASE
    }
    return out
}

/**
 * Reduces `work[0 until rawLen]` modulo `divisor` (length `L >= 2`, pre-scaled into `norm = divisor * scale`)
 * using Knuth Algorithm D with zero heap allocations, writing the L-limb remainder into `out`.
 */
private fun bigReduceWork(
    work: IntArray,
    rawLen: Int,
    divisor: IntArray,
    norm: IntArray,
    scale: Long,
    out: IntArray,
) {
    val l = divisor.size
    var wLen = rawLen
    while (wLen > 0 && work[wLen - 1] == 0) wLen--
    if (wLen == 0) {
        out.fill(0)
        return
    }
    if (l == 1) {
        val d = divisor[0].toLong()
        var r = 0L
        for (i in wLen - 1 downTo 0) {
            r = (r * BIG_BASE + work[i].toLong()) % d
        }
        out[0] = r.toInt()
        return
    }
    if (wLen < l || (wLen == l && compareBigLimbs(work, wLen, divisor) < 0)) {
        for (i in 0 until wLen) out[i] = work[i]
        for (i in wLen until l) out[i] = 0
        return
    }

    // Scale dividend in-place by `scale` so top limb of `norm` is >= BIG_BASE / 2
    if (scale == 1L) {
        work[wLen] = 0
    } else {
        var carry = 0L
        for (i in 0 until wLen) {
            val v = work[i].toLong() * scale + carry
            work[i] = (v % BIG_BASE).toInt()
            carry = v / BIG_BASE
        }
        work[wLen] = carry.toInt()
    }

    val v1 = norm[l - 1].toLong()
    val v0 = norm[l - 2].toLong()
    for (j in (wLen - l) downTo 0) {
        val u2 = work[j + l].toLong()
        val u1 = work[j + l - 1].toLong()
        val u0 = work[j + l - 2].toLong()
        val numHi = u2 * BIG_BASE + u1
        var qHat = if (u2 >= v1) BIG_BASE - 1L else numHi / v1
        var rHat = numHi - qHat * v1
        while (qHat > 0L && rHat < BIG_BASE && qHat * v0 > rHat * BIG_BASE + u0) {
            qHat--
            rHat += v1
        }
        if (qHat == 0L) continue

        var borrow = 0L
        for (k in 0 until l) {
            val prod = qHat * norm[k].toLong() + borrow
            val sub = prod % BIG_BASE
            borrow = prod / BIG_BASE
            var diff = work[j + k].toLong() - sub
            if (diff < 0L) {
                diff += BIG_BASE
                borrow++
            }
            work[j + k] = diff.toInt()
        }
        var topDiff = work[j + l].toLong() - borrow
        if (topDiff < 0L) {
            var carry = 0L
            for (k in 0 until l) {
                val sum = work[j + k].toLong() + norm[k].toLong() + carry
                if (sum >= BIG_BASE) {
                    work[j + k] = (sum - BIG_BASE).toInt()
                    carry = 1L
                } else {
                    work[j + k] = sum.toInt()
                    carry = 0L
                }
            }
            topDiff += carry
        }
        work[j + l] = topDiff.toInt()
    }

    if (scale == 1L) {
        for (i in 0 until l) out[i] = work[i]
    } else {
        var r = 0L
        for (i in l - 1 downTo 0) {
            val cur = r * BIG_BASE + work[i].toLong()
            out[i] = (cur / scale).toInt()
            r = cur % scale
        }
    }
}

private fun bigMulAddSmallMod(
    rem: IntArray,
    mul: Long,
    add: Long,
    divisor: IntArray,
    norm: IntArray,
    scale: Long,
    work: IntArray,
) {
    val l = divisor.size
    var carry = add
    for (i in 0 until l) {
        val v = rem[i].toLong() * mul + carry
        work[i] = (v % BIG_BASE).toInt()
        carry = v / BIG_BASE
    }
    work[l] = carry.toInt()
    bigReduceWork(work, l + 1, divisor, norm, scale, rem)
}

private fun bigMulMod(
    a: IntArray,
    b: IntArray,
    out: IntArray,
    divisor: IntArray,
    norm: IntArray,
    scale: Long,
    work: IntArray,
) {
    val l = divisor.size
    val prodLen = 2 * l
    for (i in 0..prodLen) work[i] = 0
    for (i in 0 until l) {
        val ai = a[i].toLong()
        if (ai == 0L) continue
        var carry = 0L
        for (j in 0 until l) {
            val cur = work[i + j].toLong() + ai * b[j].toLong() + carry
            work[i + j] = (cur % BIG_BASE).toInt()
            carry = cur / BIG_BASE
        }
        var pos = i + l
        while (carry > 0L) {
            val cur = work[pos].toLong() + carry
            work[pos] = (cur % BIG_BASE).toInt()
            carry = cur / BIG_BASE
            pos++
        }
    }
    bigReduceWork(work, prodLen, divisor, norm, scale, out)
}

private class CompiledNode(
    val raw: JsonElement,
    val boolSchema: Boolean?,
    val ref: String?,
    val hasConst: Boolean,
    val constValue: JsonElement?,
    val enumValues: List<JsonElement>?,
    val enumStringSet: Set<String>?,
    val enumPrimitiveKinds: IntArray? = null,
    val enumLongSet: Set<Long>? = null,
    val enumHasFloatIntegral: Boolean = false,
    val enumHasNull: Boolean = false,
    val enumHasTrue: Boolean = false,
    val enumHasFalse: Boolean = false,
    val enumMixedStrings: Set<String>? = null,
    val enumDoubleSet: Set<Double>? = null,
    val enumNonPrimitiveSet: Set<CanonicalJsonKey>? = null,
    val enumUseFastPartition: Boolean = false,
    val typeMask: Int,
    val typeNames: List<String>,
    val singleTypeName: String?,
    // String constraints
    val minLength: Long?,
    val maxLength: Long?,
    val patternRaw: String?,
    val patternCompiled: CompiledPattern?,
    val formatName: String?,
    val formatChecker: ((String) -> Boolean)?,
    // Numeric constraints (exact 64-bit Long bounds alongside Double fallback)
    val minimum: Double?,
    val maximum: Double?,
    val exclusiveMinimum: Double?,
    val exclusiveMaximum: Double?,
    val minimumLong: Long? = null,
    val maximumLong: Long? = null,
    val exclusiveMinimumLong: Long? = null,
    val exclusiveMaximumLong: Long? = null,
    val multipleOf: Double?,
    val compiledMultipleOf: CompiledMultipleOf? = null,
    val hasNumericBounds: Boolean,
    // Array constraints
    val minItems: Long?,
    val maxItems: Long?,
    val uniqueItems: Boolean,
    val prefixItems: List<CompiledNode>?,
    val itemsIsArray: Boolean,
    val restItems: CompiledNode?,
    val contains: CompiledNode?,
    val minContains: Long,
    val maxContains: Long?,
    val hasArrayConstraints: Boolean,
    // Object constraints
    val minProperties: Long?,
    val maxProperties: Long?,
    val requiredList: List<String>,
    val requiredSet: Set<String>,
    var effectiveRequiredSet: Set<String> = requiredSet,
    val properties: Map<String, CompiledNode>?,
    val propKeys: Array<String>? = null,
    val propNodes: Array<CompiledNode>? = null,
    val patternProperties: List<Pair<CompiledPattern, CompiledNode>>?,
    val additionalPropertiesFalse: Boolean,
    val additionalPropertiesNode: CompiledNode?,
    val propertyNames: CompiledNode?,
    val hasObjectConstraints: Boolean,
    // Combinators
    val allOf: List<CompiledNode>?,
    val anyOf: List<CompiledNode>?,
    val oneOf: List<CompiledNode>?,
    val not: CompiledNode?,
    val ifNode: CompiledNode?,
    val thenNode: CompiledNode?,
    val elseNode: CompiledNode?,
    val hasCombinators: Boolean,
    val anyOfConstStrings: Set<String>? = null,
    val oneOfConstStrings: Set<String>? = null,
    var anyOfTagged: TaggedUnionDispatch? = null,
    var oneOfTagged: TaggedUnionDispatch? = null,
    var anyOfTypeBuckets: TypeBucketUnionDispatch? = null,
    var oneOfTypeBuckets: TypeBucketUnionDispatch? = null,
    val hasSiblingConstraintsBesidesUnion: Boolean = false,
    val hasSiblingKeywordsBesidesRef: Boolean = false,
    // Pre-computed coercion flags
    val declaresObjectMembers: Boolean,
    val declaresArrayMembers: Boolean,
    var resolvedRef: CompiledNode? = null,
    var refMayCycle: Boolean = false,
    var mayReachCycle: Boolean = false,
    var cachedEnumErrorMessage: String? = null,
) {
    fun enumErrorMessage(): String {
        cachedEnumErrorMessage?.let { return it }
        val vals = enumValues ?: return "value must be one of []"
        val preview = if (vals.size <= MAX_LISTED_ENUM_VALUES) {
            vals.joinToString(", ")
        } else {
            vals.take(MAX_LISTED_ENUM_VALUES).joinToString(", ") +
                ", ... (${vals.size - MAX_LISTED_ENUM_VALUES} more)"
        }
        return "value must be one of $preview".also { cachedEnumErrorMessage = it }
    }
}

/**
 * Compiled JSON Schema validator (supports Draft 2020-12 and Draft 7 keywords plus optional coercion).
 * Compiles the JSON Schema into a strongly-typed [CompiledNode] IR once at construction time and
 * executes a zero-allocation fast path in [check] and [parse] for already-valid inputs.
 */
public class SchemaValidator internal constructor(
    private val rootSchema: JsonElement,
    private val options: CompileOptions,
) {
    private val compiledRefs: Map<String, CompiledNode?>
    private val rootNode: CompiledNode
    private val needsCoercionState: Boolean
    private val needsCheckMemo: Boolean
    private val needsCoercionCheckMemo: Boolean
    internal val usesCoercionState: Boolean get() = needsCoercionState

    init {
        val refs = HashMap<String, CompiledNode?>()
        val regexes = HashMap<String, CompiledPattern>()
        val visitedRefs = HashSet<String>()
        val pendingRefs = ArrayDeque<Pair<String, JsonElement>>()
        rootNode = compileNode(rootSchema, visitedRefs, refs, pendingRefs, regexes, 0)
        while (pendingRefs.isNotEmpty()) {
            val (ref, targetRaw) = pendingRefs.removeFirst()
            refs[ref] = compileNode(targetRaw, visitedRefs, refs, pendingRefs, regexes, 0)
        }
        compiledRefs = refs
        linkResolvedRefs(rootNode, HashSet(), HashMap())
        buildTaggedUnionDispatches(rootNode, HashSet(), HashMap())
        val graphFlags = analyzeSchemaGraph(rootNode)
        needsCoercionState = graphFlags.needsCoercionState
        needsCheckMemo = graphFlags.needsCheckMemo
        needsCoercionCheckMemo = graphFlags.needsCoercionCheckMemo
    }

    private data class SchemaGraphFlags(
        val needsCoercionState: Boolean,
        val needsCheckMemo: Boolean,
        val needsCoercionCheckMemo: Boolean,
    )

    /**
     * Determines statically whether coercion can ever encounter a schema cycle (direct or across
     * object/array children) or a DAG-shared union node, and whether validation (`check`/`parse`)
     * can hit exponential combinator re-evaluation across a DAG-shared or cyclic `anyOf`/`oneOf`/`allOf`
     * (including subschemas inside `not`, `if`/`then`/`else`, `contains`, and `propertyNames`).
     * Acyclic non-shared schemas skip allocating `CoercionState` and `CheckMemo` completely.
     */
    private fun analyzeSchemaGraph(root: CompiledNode): SchemaGraphFlags {
        // Primitive-array iterative post-order DFS: zero call-stack recursion, zero Boolean boxing,
        // and O(1) parent flag propagation on exit (no second child scan or extra HashMap lookups).
        var cap = 64
        var fNode = arrayOfNulls<CompiledNode>(cap)
        var fParent = IntArray(cap)
        var fExpanded = BooleanArray(cap)
        var fFlag = BooleanArray(cap)
        var fCycle = BooleanArray(cap)
        var sp = 0

        fun pushFrame(node: CompiledNode, parentIdx: Int) {
            if (sp == cap) {
                val newCap = cap shl 1
                fNode = fNode.copyOf(newCap)
                fParent = fParent.copyOf(newCap)
                fExpanded = fExpanded.copyOf(newCap)
                fFlag = fFlag.copyOf(newCap)
                fCycle = fCycle.copyOf(newCap)
                cap = newCap
            }
            fNode[sp] = node
            fParent[sp] = parentIdx
            fExpanded[sp] = false
            fFlag[sp] = false
            fCycle[sp] = false
            sp++
        }

        // Pass 1: Coercion-reachable edges (keeps needsCoercionState minimal and exact)
        val coerceColor = HashMap<CompiledNode, Int>() // 1 = visiting, 2 = done
        val coerceHasCombinator = HashMap<CompiledNode, Boolean>()
        var coerceCycle = false
        var coerceSharedCombinator = false

        pushFrame(root, -1)
        while (sp > 0) {
            val top = sp - 1
            val node = fNode[top]!!
            if (!fExpanded[top]) {
                val st = coerceColor[node]
                if (st != null) {
                    val p = fParent[top]
                    fNode[top] = null
                    sp--
                    if (st == 1) {
                        coerceCycle = true
                        if (p >= 0) fFlag[p] = true
                    } else if (coerceHasCombinator[node] == true) {
                        coerceSharedCombinator = true
                        if (p >= 0) fFlag[p] = true
                    }
                    continue
                }
                coerceColor[node] = 1
                fExpanded[top] = true
                if (node.anyOf != null || node.oneOf != null || node.allOf != null || hasPropOverlap(node) ||
                    (node.ref != null && node.hasSiblingKeywordsBesidesRef)
                ) fFlag[top] = true
                node.resolvedRef?.let { pushFrame(it, top) }
                node.prefixItems?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.restItems?.let { pushFrame(it, top) }
                node.properties?.let { map -> for (ch in map.values) pushFrame(ch, top) }
                node.patternProperties?.let { list -> for (i in 0 until list.size) pushFrame(list[i].second, top) }
                node.additionalPropertiesNode?.let { pushFrame(it, top) }
                node.allOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.anyOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.oneOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
            } else {
                val p = fParent[top]
                val u = fFlag[top]
                fNode[top] = null
                sp--
                coerceColor[node] = 2
                coerceHasCombinator[node] = u
                if (u && p >= 0) fFlag[p] = true
            }
        }

        // Pass 2: Full validation graph
        val checkColor = HashMap<CompiledNode, Int>()
        val checkHasCombinator = HashMap<CompiledNode, Boolean>()
        val checkCanReachCycle = HashMap<CompiledNode, Boolean>()
        var checkCycle = false
        var checkSharedCombinator = false
        var checkAnyCombinator = false
        var hasNonConstUnion = false

        sp = 0
        pushFrame(root, -1)
        while (sp > 0) {
            val top = sp - 1
            val node = fNode[top]!!
            if (!fExpanded[top]) {
                val st = checkColor[node]
                if (st != null) {
                    val p = fParent[top]
                    fNode[top] = null
                    sp--
                    if (st == 1) {
                        checkCycle = true
                        if (p >= 0) {
                            fFlag[p] = true
                            fCycle[p] = true
                        }
                    } else {
                        if (checkHasCombinator[node] == true) {
                            checkSharedCombinator = true
                            if (p >= 0) fFlag[p] = true
                        }
                        if (checkCanReachCycle[node] == true && p >= 0) {
                            fCycle[p] = true
                        }
                    }
                    continue
                }
                checkColor[node] = 1
                fExpanded[top] = true
                if ((node.anyOf != null && node.anyOfConstStrings == null) ||
                    (node.oneOf != null && node.oneOfConstStrings == null)
                ) {
                    hasNonConstUnion = true
                }
                if (node.anyOf != null || node.oneOf != null || node.allOf != null || node.ifNode != null || hasPropOverlap(node) ||
                    (node.contains != null && (node.restItems != null || node.prefixItems != null)) ||
                    (node.ref != null && node.hasSiblingKeywordsBesidesRef)
                ) {
                    checkAnyCombinator = true
                    fFlag[top] = true
                }
                node.resolvedRef?.let { pushFrame(it, top) }
                node.prefixItems?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.restItems?.let { pushFrame(it, top) }
                node.contains?.let { pushFrame(it, top) }
                node.properties?.let { map -> for (ch in map.values) pushFrame(ch, top) }
                node.patternProperties?.let { list -> for (i in 0 until list.size) pushFrame(list[i].second, top) }
                node.additionalPropertiesNode?.let { pushFrame(it, top) }
                node.propertyNames?.let { pushFrame(it, top) }
                node.allOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.anyOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.oneOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                node.not?.let { pushFrame(it, top) }
                node.ifNode?.let { pushFrame(it, top) }
                node.thenNode?.let { pushFrame(it, top) }
                node.elseNode?.let { pushFrame(it, top) }
            } else {
                val p = fParent[top]
                val c = fFlag[top]
                fNode[top] = null
                sp--
                checkColor[node] = 2
                checkHasCombinator[node] = c
                if (c && p >= 0) fFlag[p] = true
            }
        }

        // Pass 3: Exact same-value cycle reachability (never leaks across child edges like properties/items).
        val svColor = HashMap<CompiledNode, Int>(checkColor.size * 2)
        val svCanReachCycle = HashMap<CompiledNode, Boolean>(checkColor.size * 2)
        for (startNode in checkColor.keys) {
            if (svColor.containsKey(startNode)) continue
            sp = 0
            pushFrame(startNode, -1)
            while (sp > 0) {
                val top = sp - 1
                val node = fNode[top]!!
                if (!fExpanded[top]) {
                    val st = svColor[node]
                    if (st != null) {
                        val p = fParent[top]
                        fNode[top] = null
                        sp--
                        if (st == 1 || svCanReachCycle[node] == true) {
                            if (p >= 0) fCycle[p] = true
                        }
                        continue
                    }
                    svColor[node] = 1
                    fExpanded[top] = true
                    node.resolvedRef?.let { pushFrame(it, top) }
                    node.allOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                    node.anyOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                    node.oneOf?.let { list -> for (i in 0 until list.size) pushFrame(list[i], top) }
                    node.not?.let { pushFrame(it, top) }
                    node.ifNode?.let { pushFrame(it, top) }
                    node.thenNode?.let { pushFrame(it, top) }
                    node.elseNode?.let { pushFrame(it, top) }
                } else {
                    val p = fParent[top]
                    val cyc = fCycle[top]
                    fNode[top] = null
                    sp--
                    svColor[node] = 2
                    svCanReachCycle[node] = cyc
                    node.mayReachCycle = cyc
                    if (cyc && p >= 0) fCycle[p] = true
                }
            }
        }

        val resolvedNeedsCheckMemo = checkSharedCombinator || (checkCycle && checkAnyCombinator)
        return SchemaGraphFlags(
            needsCoercionState = coerceCycle || coerceSharedCombinator,
            needsCheckMemo = resolvedNeedsCheckMemo,
            needsCoercionCheckMemo = resolvedNeedsCheckMemo || hasNonConstUnion,
        )
    }

    private fun hasPropOverlap(node: CompiledNode): Boolean {
        val pat = node.patternProperties ?: return false
        return node.properties != null || pat.size > 1
    }

    private fun linkResolvedRefs(
        root: CompiledNode,
        seen: MutableSet<CompiledNode>,
        refCycleCache: MutableMap<String, Boolean>,
    ) {
        val stack = ArrayDeque<CompiledNode>(32)
        val cycleVisited = HashSet<CompiledNode>()
        val cycleStack = ArrayDeque<CompiledNode>(16)
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (!seen.add(node)) continue
            val ref = node.ref
            if (ref != null) {
                val target = resolveCompiledRef(ref)
                node.resolvedRef = target
                if (target != null) {
                    // Determine if following $ref edges from `target` can ever reach `ref` again (same-value cycle)
                    node.refMayCycle = refCycleCache.getOrPut(ref) {
                        canReachRefOnSameValue(target, ref, cycleVisited, cycleStack)
                    }
                    stack.addLast(target)
                }
            }
            node.prefixItems?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.restItems?.let { stack.addLast(it) }
            node.contains?.let { stack.addLast(it) }
            node.properties?.let { map -> for (ch in map.values) stack.addLast(ch) }
            node.patternProperties?.let { list -> for (i in 0 until list.size) stack.addLast(list[i].second) }
            node.additionalPropertiesNode?.let { stack.addLast(it) }
            node.propertyNames?.let { stack.addLast(it) }
            node.allOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.anyOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.oneOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.not?.let { stack.addLast(it) }
            node.ifNode?.let { stack.addLast(it) }
            node.thenNode?.let { stack.addLast(it) }
            node.elseNode?.let { stack.addLast(it) }
        }
    }

    private fun buildTaggedUnionDispatches(
        root: CompiledNode,
        seen: MutableSet<CompiledNode>,
        typeMaskMemo: MutableMap<CompiledNode, Int>,
    ) {
        val stack = ArrayDeque<CompiledNode>(32)
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (!seen.add(node)) continue
            if (node.anyOf != null && node.anyOfConstStrings == null) {
                node.anyOfTagged = extractTaggedUnionDispatch(node.anyOf)
                if (node.anyOfTagged == null) {
                    node.anyOfTypeBuckets = extractTypeBucketUnionDispatch(node.anyOf, typeMaskMemo)
                }
            }
            if (node.oneOf != null && node.oneOfConstStrings == null) {
                node.oneOfTagged = extractTaggedUnionDispatch(node.oneOf)
                if (node.oneOfTagged == null) {
                    node.oneOfTypeBuckets = extractTypeBucketUnionDispatch(node.oneOf, typeMaskMemo)
                }
            }
            if (node.allOf != null || (node.ref != null && node.hasSiblingKeywordsBesidesRef)) {
                val merged = HashSet<String>(node.requiredList.size + 4)
                collectEffectiveRequiredKeys(node, merged, HashSet())
                node.effectiveRequiredSet = if (merged.isEmpty()) emptySet() else merged
            } else {
                node.effectiveRequiredSet = node.requiredSet
            }
            node.resolvedRef?.let { stack.addLast(it) }
            node.prefixItems?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.restItems?.let { stack.addLast(it) }
            node.contains?.let { stack.addLast(it) }
            node.properties?.let { map -> for (ch in map.values) stack.addLast(ch) }
            node.patternProperties?.let { list -> for (i in 0 until list.size) stack.addLast(list[i].second) }
            node.additionalPropertiesNode?.let { stack.addLast(it) }
            node.propertyNames?.let { stack.addLast(it) }
            node.allOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.anyOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.oneOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.not?.let { stack.addLast(it) }
            node.ifNode?.let { stack.addLast(it) }
            node.thenNode?.let { stack.addLast(it) }
            node.elseNode?.let { stack.addLast(it) }
        }
    }

    private fun canReachRefOnSameValue(
        start: CompiledNode,
        targetRef: String,
        visited: HashSet<CompiledNode>,
        stack: ArrayDeque<CompiledNode>,
    ): Boolean {
        visited.clear()
        stack.clear()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (!visited.add(node)) continue
            val ref = node.ref
            if (ref != null) {
                if (ref == targetRef) return true
                resolveCompiledRef(ref)?.let { stack.addLast(it) }
            }
            node.allOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.anyOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.oneOf?.let { list -> for (i in 0 until list.size) stack.addLast(list[i]) }
            node.not?.let { stack.addLast(it) }
            node.ifNode?.let { stack.addLast(it) }
            node.thenNode?.let { stack.addLast(it) }
            node.elseNode?.let { stack.addLast(it) }
        }
        return false
    }

    /** Returns true when [value] satisfies the schema without coercion. */
    public fun check(value: JsonElement): Boolean =
        checkCompiled(rootNode, value, emptySet(), strictInteger = false, checkMemo = if (needsCheckMemo) CheckMemo() else null)

    /** Returns all validation errors for [value] without coercion. */
    public fun errors(value: JsonElement): List<ValidationError> {
        val out = mutableListOf<ValidationError>()
        val memo = if (needsCheckMemo) ValidateMemo() else null
        validateCompiled(rootNode, value, "", out, emptySet(), memo)
        return out
    }

    /** Validates [value] strictly without coercion. */
    public fun validate(value: JsonElement): ParseResult<JsonElement> {
        if (check(value)) return ParseResult.Ok(value)
        return ParseResult.Err(errors(value))
    }

    /** Coerces [value] towards the schema when [CompileOptions.coerce] is enabled. */
    public fun coerce(value: JsonElement): JsonElement {
        if (!options.coerce) return value
        val state = if (needsCoercionState) CoercionState() else null
        val sharedMemo = if (needsCoercionCheckMemo) CheckMemo() else null
        val withoutNulls = if (value is JsonObject || value is JsonArray) {
            dropOptionalNulls(value, rootNode, state, sharedMemo = sharedMemo)
        } else {
            value
        }
        val converted = convert(rootNode, withoutNulls, state, sharedMemo)
        return coerceTypes(converted, rootNode, state, sharedMemo)
    }

    /**
     * Coerces [value] (when coercion is enabled) and validates the result.
     * Fast-paths already-valid inputs in a single zero-allocation pass without running coercion,
     * and short-circuits immediately after `convert()` when the converted output already satisfies
     * strict validation (avoiding a redundant `coerceTypes()` walk).
     */
    public fun parse(value: JsonElement): ParseResult<JsonElement> {
        if (checkCompiled(rootNode, value, emptySet(), strictInteger = options.coerce, checkMemo = if (needsCheckMemo) CheckMemo() else null)) {
            return ParseResult.Ok(value)
        }
        if (!options.coerce) {
            return ParseResult.Err(errors(value))
        }
        val state = if (needsCoercionState) CoercionState() else null
        val sharedMemo = if (needsCoercionCheckMemo) CheckMemo() else null
        val withoutNulls = if (value is JsonObject || value is JsonArray) {
            dropOptionalNulls(value, rootNode, state, sharedMemo = sharedMemo)
        } else {
            value
        }
        val converted = convert(rootNode, withoutNulls, state, sharedMemo)
        if (converted !== value &&
            checkCompiled(rootNode, converted, emptySet(), strictInteger = true, checkMemo = sharedMemo)
        ) {
            return ParseResult.Ok(converted)
        }
        val candidate = coerceTypes(converted, rootNode, state, sharedMemo)
        return if (checkCompiled(rootNode, candidate, emptySet(), strictInteger = false, checkMemo = sharedMemo)) {
            ParseResult.Ok(candidate)
        } else {
            ParseResult.Err(errors(candidate))
        }
    }

    private fun lookupCompiledRef(ref: String): CompiledNode? =
        if (ref in compiledRefs) compiledRefs[ref] else null

    private fun compileNode(
        schema: JsonElement,
        visitedRefs: MutableSet<String>,
        refs: MutableMap<String, CompiledNode?>,
        pendingRefs: ArrayDeque<Pair<String, JsonElement>>,
        regexes: MutableMap<String, CompiledPattern>,
        depth: Int = 0,
    ): CompiledNode {
        require(depth <= MAX_SCHEMA_DEPTH) { "Schema nesting depth exceeds maximum supported limit ($MAX_SCHEMA_DEPTH)" }
        if (schema is JsonPrimitive && schema.booleanOrNull != null) {
            return CompiledNode(
                raw = schema,
                boolSchema = schema.booleanOrNull,
                ref = null,
                hasConst = false,
                constValue = null,
                enumValues = null,
                enumStringSet = null,
                typeMask = 0,
                typeNames = emptyList(),
                singleTypeName = null,
                minLength = null,
                maxLength = null,
                patternRaw = null,
                patternCompiled = null,
                formatName = null,
                formatChecker = null,
                minimum = null,
                maximum = null,
                exclusiveMinimum = null,
                exclusiveMaximum = null,
                multipleOf = null,
                hasNumericBounds = false,
                minItems = null,
                maxItems = null,
                uniqueItems = false,
                prefixItems = null,
                itemsIsArray = false,
                restItems = null,
                contains = null,
                minContains = 1L,
                maxContains = null,
                hasArrayConstraints = false,
                minProperties = null,
                maxProperties = null,
                requiredList = emptyList(),
                requiredSet = emptySet(),
                properties = null,
                patternProperties = null,
                additionalPropertiesFalse = false,
                additionalPropertiesNode = null,
                propertyNames = null,
                hasObjectConstraints = false,
                allOf = null,
                anyOf = null,
                oneOf = null,
                not = null,
                ifNode = null,
                thenNode = null,
                elseNode = null,
                hasCombinators = false,
                declaresObjectMembers = false,
                declaresArrayMembers = false,
            )
        }
        if (schema !is JsonObject) {
            return CompiledNode(
                raw = schema,
                boolSchema = true,
                ref = null,
                hasConst = false,
                constValue = null,
                enumValues = null,
                enumStringSet = null,
                typeMask = 0,
                typeNames = emptyList(),
                singleTypeName = null,
                minLength = null,
                maxLength = null,
                patternRaw = null,
                patternCompiled = null,
                formatName = null,
                formatChecker = null,
                minimum = null,
                maximum = null,
                exclusiveMinimum = null,
                exclusiveMaximum = null,
                multipleOf = null,
                hasNumericBounds = false,
                minItems = null,
                maxItems = null,
                uniqueItems = false,
                prefixItems = null,
                itemsIsArray = false,
                restItems = null,
                contains = null,
                minContains = 1L,
                maxContains = null,
                hasArrayConstraints = false,
                minProperties = null,
                maxProperties = null,
                requiredList = emptyList(),
                requiredSet = emptySet(),
                properties = null,
                patternProperties = null,
                additionalPropertiesFalse = false,
                additionalPropertiesNode = null,
                propertyNames = null,
                hasObjectConstraints = false,
                allOf = null,
                anyOf = null,
                oneOf = null,
                not = null,
                ifNode = null,
                thenNode = null,
                elseNode = null,
                hasCombinators = false,
                declaresObjectMembers = false,
                declaresArrayMembers = false,
            )
        }

        val ref = (schema["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ref != null && visitedRefs.add(ref)) {
            val targetRaw = resolveRef(ref)
            if (targetRaw == null) {
                refs[ref] = null
                if (options.unresolvedRefs == UnresolvedRefPolicy.THROW) {
                    throw IllegalArgumentException("Unresolved schema \$ref: $ref")
                }
            } else if (targetRaw === rootSchema) {
                // Self-root reference will be backfilled immediately after rootNode finishes constructing,
                // or handled directly via rootNode check in lookupCompiledRef.
                refs[ref] = null
            } else {
                // Queue $ref targets iteratively so deep $ref chains never overflow native/mobile stacks.
                pendingRefs.addLast(ref to targetRaw)
            }
        }

        val hasConst = "const" in schema
        val constValue = if (hasConst) schema["const"] else null

        val enumArr = schema["enum"] as? JsonArray
        val enumValues = enumArr?.toList()
        val enumStringSet = if (enumValues != null && enumValues.isNotEmpty() &&
            enumValues.all { it is JsonPrimitive && it.isString }
        ) {
            HashSet<String>(enumValues.size * 2).apply {
                for (el in enumValues) add((el as JsonPrimitive).content)
            }
        } else {
            null
        }
        var enumPrimitiveKinds: IntArray? = null
        var enumLongSet: HashSet<Long>? = null
        var enumHasFloatIntegral = false
        var enumHasNull = false
        var enumHasTrue = false
        var enumHasFalse = false
        var enumMixedStrings: HashSet<String>? = null
        var enumDoubleSet: HashSet<Double>? = null
        var enumNonPrimitiveSet: HashSet<CanonicalJsonKey>? = null
        val enumUseFastPartition = enumStringSet == null && enumValues != null && enumValues.size >= 4
        if (enumUseFastPartition) {
            var kindMask = 0
            val kindsBuf = IntArray(5)
            var kindsCount = 0
            for (el in enumValues) {
                if (el is JsonPrimitive) {
                    val kind = when {
                        el is JsonNull -> {
                            enumHasNull = true
                            ENUM_KIND_NULL
                        }
                        el.isString -> {
                            (enumMixedStrings ?: HashSet<String>().also { enumMixedStrings = it }).add(el.content)
                            ENUM_KIND_STRING
                        }
                        isJsonBooleanLiteral(el.content) -> {
                            if (el.content.length == 4) enumHasTrue = true else enumHasFalse = true
                            ENUM_KIND_BOOL
                        }
                        else -> {
                            val lv = parseLongFast(el.content)
                            if (lv != null) {
                                (enumLongSet ?: HashSet<Long>().also { enumLongSet = it }).add(lv)
                                ENUM_KIND_INT
                            } else {
                                val dv = el.doubleOrNull
                                if (dv != null && dv.isFinite()) {
                                    val normD = if (dv == 0.0) 0.0 else dv
                                    if (floor(normD) == normD && normD >= NEG_TWO_POW_63_DOUBLE && normD < TWO_POW_63_DOUBLE) {
                                        (enumLongSet ?: HashSet<Long>().also { enumLongSet = it }).add(normD.toLong())
                                        enumHasFloatIntegral = true
                                    } else {
                                        (enumDoubleSet ?: HashSet<Double>().also { enumDoubleSet = it }).add(normD)
                                    }
                                    ENUM_KIND_NUM
                                } else {
                                    -1
                                }
                            }
                        }
                    }
                    if (kind >= 0 && (kindMask and (1 shl kind)) == 0) {
                        kindMask = kindMask or (1 shl kind)
                        kindsBuf[kindsCount++] = kind
                    }
                } else {
                    (enumNonPrimitiveSet ?: HashSet<CanonicalJsonKey>().also { enumNonPrimitiveSet = it }).add(CanonicalJsonKey(el))
                }
            }
            if (kindsCount > 0) {
                enumPrimitiveKinds = kindsBuf.copyOf(kindsCount)
            }
        }

        val typeNames = extractTypes(schema)
        val typeMask = computeTypeMask(typeNames)
        val singleTypeName = (schema["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content

        val minLength = parseNonNegIntegralLong(schema["minLength"] as? JsonPrimitive)
        val maxLength = parseNonNegIntegralLong(schema["maxLength"] as? JsonPrimitive)
        val patternRaw = (schema["pattern"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val patternCompiled = patternRaw?.let { pat -> CompiledPattern.compile(pat, regexes) }
        val formatName = (schema["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val formatChecker = formatName?.let { options.formats[it] }

        val minimumPrim = (schema["minimum"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }
        val maximumPrim = (schema["maximum"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }
        val exclusiveMinimumPrim = (schema["exclusiveMinimum"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }
        val exclusiveMaximumPrim = (schema["exclusiveMaximum"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }
        val minimumLong = minimumPrim?.let { parseLongFast(it.content) }
        val maximumLong = maximumPrim?.let { parseLongFast(it.content) }
        val exclusiveMinimumLong = exclusiveMinimumPrim?.let { parseLongFast(it.content) }
        val exclusiveMaximumLong = exclusiveMaximumPrim?.let { parseLongFast(it.content) }
        val minimum = minimumLong?.toDouble() ?: minimumPrim?.doubleOrNull?.takeIf { it.isFinite() }
        val maximum = maximumLong?.toDouble() ?: maximumPrim?.doubleOrNull?.takeIf { it.isFinite() }
        val exclusiveMinimum = exclusiveMinimumLong?.toDouble() ?: exclusiveMinimumPrim?.doubleOrNull?.takeIf { it.isFinite() }
        val exclusiveMaximum = exclusiveMaximumLong?.toDouble() ?: exclusiveMaximumPrim?.doubleOrNull?.takeIf { it.isFinite() }
        val multipleOfPrim = schema["multipleOf"] as? JsonPrimitive
        val multipleOf = multipleOfPrim?.doubleOrNull
        val compiledMultipleOf = multipleOfPrim?.let { CompiledMultipleOf.compile(it) }
        val hasNumericBounds = minimum != null || maximum != null ||
            exclusiveMinimum != null || exclusiveMaximum != null || compiledMultipleOf != null

        val minItems = parseNonNegIntegralLong(schema["minItems"] as? JsonPrimitive)
        val maxItems = parseNonNegIntegralLong(schema["maxItems"] as? JsonPrimitive)
        val uniqueItems = (schema["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true
        val rawItems = schema["items"]
        val itemsIsArray = rawItems is JsonArray
        val rawPrefix = (schema["prefixItems"] as? JsonArray) ?: (rawItems as? JsonArray)
        val nextDepth = depth + 1
        val prefixItems = rawPrefix?.map { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val restItems = when (rawItems) {
            is JsonObject, is JsonPrimitive -> compileNode(rawItems, visitedRefs, refs, pendingRefs, regexes, nextDepth)
            is JsonArray -> schema["additionalItems"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
            else -> null
        }
        val contains = schema["contains"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val minContains = parseNonNegIntegralLong(schema["minContains"] as? JsonPrimitive) ?: 1L
        val maxContains = parseNonNegIntegralLong(schema["maxContains"] as? JsonPrimitive)
        val hasArrayConstraints = minItems != null || maxItems != null || uniqueItems ||
            prefixItems != null || restItems != null || contains != null

        val minProperties = parseNonNegIntegralLong(schema["minProperties"] as? JsonPrimitive)
        val maxProperties = parseNonNegIntegralLong(schema["maxProperties"] as? JsonPrimitive)
        val requiredList = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty()
        val requiredSet = if (requiredList.isEmpty()) emptySet() else requiredList.toHashSet()
        val properties = (schema["properties"] as? JsonObject)?.let { propsObj ->
            HashMap<String, CompiledNode>(propsObj.size * 2).apply {
                for ((k, v) in propsObj) put(k, compileNode(v, visitedRefs, refs, pendingRefs, regexes, nextDepth))
            }
        }
        val propKeys: Array<String>?
        val propNodes: Array<CompiledNode>?
        if (properties != null && properties.isNotEmpty()) {
            val kArr = arrayOfNulls<String>(properties.size)
            val nArr = arrayOfNulls<CompiledNode>(properties.size)
            var idx = 0
            for ((k, v) in properties) {
                kArr[idx] = k
                nArr[idx] = v
                idx++
            }
            @Suppress("UNCHECKED_CAST")
            propKeys = kArr as Array<String>
            @Suppress("UNCHECKED_CAST")
            propNodes = nArr as Array<CompiledNode>
        } else {
            propKeys = null
            propNodes = null
        }
        val patternProperties = (schema["patternProperties"] as? JsonObject)?.let { patObj ->
            patObj.entries.map { (pat, ps) ->
                CompiledPattern.compile(pat, regexes) to compileNode(ps, visitedRefs, refs, pendingRefs, regexes, nextDepth)
            }.takeIf { it.isNotEmpty() }
        }
        val rawAddl = schema["additionalProperties"]
        val additionalPropertiesFalse = rawAddl is JsonPrimitive && rawAddl.booleanOrNull == false
        val additionalPropertiesNode = if (rawAddl is JsonObject) compileNode(rawAddl, visitedRefs, refs, pendingRefs, regexes, nextDepth) else null
        val propertyNames = schema["propertyNames"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val hasObjectConstraints = minProperties != null || maxProperties != null ||
            requiredList.isNotEmpty() || properties != null || patternProperties != null ||
            additionalPropertiesFalse || additionalPropertiesNode != null || propertyNames != null

        val allOf = (schema["allOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val anyOf = (schema["anyOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val oneOf = (schema["oneOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val not = schema["not"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val ifNode = schema["if"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val thenNode = schema["then"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val elseNode = schema["else"]?.let { compileNode(it, visitedRefs, refs, pendingRefs, regexes, nextDepth) }
        val hasCombinators = allOf != null || anyOf != null || oneOf != null || not != null || ifNode != null
        val anyOfConstStrings = anyOf?.let { extractConstStringUnion(it, exactOnce = false) }
        val oneOfConstStrings = oneOf?.let { extractConstStringUnion(it, exactOnce = true) }
        val hasSiblingConstraintsBesidesUnion = ref != null || hasConst || enumValues != null || typeMask != 0 ||
            minLength != null || maxLength != null || patternCompiled != null || formatChecker != null ||
            hasNumericBounds || hasArrayConstraints || hasObjectConstraints ||
            allOf != null || not != null || ifNode != null
        val hasSiblingKeywordsBesidesRef = hasConst || enumValues != null || typeMask != 0 ||
            minLength != null || maxLength != null || patternCompiled != null || formatChecker != null ||
            hasNumericBounds || hasArrayConstraints || hasObjectConstraints || hasCombinators

        val declaresObjectMembers = "properties" in schema || "patternProperties" in schema || "additionalProperties" in schema
        val declaresArrayMembers = "items" in schema || "prefixItems" in schema

        return CompiledNode(
            raw = schema,
            boolSchema = null,
            ref = ref,
            hasConst = hasConst,
            constValue = constValue,
            enumValues = enumValues,
            enumStringSet = enumStringSet,
            enumPrimitiveKinds = enumPrimitiveKinds,
            enumLongSet = enumLongSet,
            enumHasFloatIntegral = enumHasFloatIntegral,
            enumHasNull = enumHasNull,
            enumHasTrue = enumHasTrue,
            enumHasFalse = enumHasFalse,
            enumMixedStrings = enumMixedStrings,
            enumDoubleSet = enumDoubleSet,
            enumNonPrimitiveSet = enumNonPrimitiveSet,
            enumUseFastPartition = enumUseFastPartition,
            typeMask = typeMask,
            typeNames = typeNames,
            singleTypeName = singleTypeName,
            minLength = minLength,
            maxLength = maxLength,
            patternRaw = patternRaw,
            patternCompiled = patternCompiled,
            formatName = formatName,
            formatChecker = formatChecker,
            minimum = minimum,
            maximum = maximum,
            exclusiveMinimum = exclusiveMinimum,
            exclusiveMaximum = exclusiveMaximum,
            minimumLong = minimumLong,
            maximumLong = maximumLong,
            exclusiveMinimumLong = exclusiveMinimumLong,
            exclusiveMaximumLong = exclusiveMaximumLong,
            multipleOf = multipleOf,
            compiledMultipleOf = compiledMultipleOf,
            hasNumericBounds = hasNumericBounds,
            minItems = minItems,
            maxItems = maxItems,
            uniqueItems = uniqueItems,
            prefixItems = prefixItems,
            itemsIsArray = itemsIsArray,
            restItems = restItems,
            contains = contains,
            minContains = minContains,
            maxContains = maxContains,
            hasArrayConstraints = hasArrayConstraints,
            minProperties = minProperties,
            maxProperties = maxProperties,
            requiredList = requiredList,
            requiredSet = requiredSet,
            properties = properties,
            propKeys = propKeys,
            propNodes = propNodes,
            patternProperties = patternProperties,
            additionalPropertiesFalse = additionalPropertiesFalse,
            additionalPropertiesNode = additionalPropertiesNode,
            propertyNames = propertyNames,
            hasObjectConstraints = hasObjectConstraints,
            allOf = allOf,
            anyOf = anyOf,
            oneOf = oneOf,
            not = not,
            ifNode = ifNode,
            thenNode = thenNode,
            elseNode = elseNode,
            hasCombinators = hasCombinators,
            anyOfConstStrings = anyOfConstStrings,
            oneOfConstStrings = oneOfConstStrings,
            hasSiblingConstraintsBesidesUnion = hasSiblingConstraintsBesidesUnion,
            hasSiblingKeywordsBesidesRef = hasSiblingKeywordsBesidesRef,
            declaresObjectMembers = declaresObjectMembers,
            declaresArrayMembers = declaresArrayMembers,
        )
    }

    private fun resolveCompiledRef(ref: String): CompiledNode? =
        if (ref == "#") rootNode else lookupCompiledRef(ref)

    private fun resolveRef(ref: String): JsonElement? {
        if (ref == "#") return rootSchema
        if (!ref.startsWith("#/")) return null
        val segments = ref.substring(2).split('/').map(::unescapePointerSegment)
        var current: JsonElement = rootSchema
        for (seg in segments) {
            current = when (current) {
                is JsonObject -> current[seg] ?: return null
                is JsonArray -> {
                    val idx = seg.toIntOrNull() ?: return null
                    if (idx !in current.indices) return null
                    current[idx]
                }
                else -> return null
            }
        }
        return current
    }

    private fun passes(
        node: CompiledNode,
        value: JsonElement,
        activeRefsOnValue: Set<String> = emptySet(),
        sharedMemo: CheckMemo? = null,
    ): Boolean =
        checkCompiled(
            node,
            value,
            activeRefsOnValue,
            strictInteger = false,
            checkMemo = sharedMemo ?: if (needsCheckMemo) CheckMemo() else null,
        )

    private fun checkCompiled(
        node: CompiledNode,
        value: JsonElement,
        activeRefsOnValue: Set<String>,
        strictInteger: Boolean,
        checkMemo: CheckMemo? = null,
        depth: Int = 0,
    ): Boolean {
        if (depth > MAX_SCHEMA_DEPTH) return false
        if (checkMemo != null &&
            (node.anyOf != null || node.oneOf != null || node.allOf != null || node.ifNode != null || hasPropOverlap(node) ||
                (node.contains != null && (node.restItems != null || node.prefixItems != null)) ||
                (node.ref != null && node.hasSiblingKeywordsBesidesRef)) &&
            (activeRefsOnValue.isEmpty() || !node.mayReachCycle)
        ) {
            checkMemo.lookup(node, value, strictInteger)?.let { return it }
            val cutsBefore = checkMemo.cuts
            val res = checkCompiledBody(node, value, activeRefsOnValue, strictInteger, checkMemo, depth)
            if (checkMemo.cuts == cutsBefore) {
                checkMemo.store(node, value, strictInteger, res)
            }
            return res
        }
        return checkCompiledBody(node, value, activeRefsOnValue, strictInteger, checkMemo, depth)
    }

    private fun checkPureRefChain(
        initialNode: CompiledNode,
        value: JsonElement,
        initialActiveRefs: Set<String>,
        strictInteger: Boolean,
        checkMemo: CheckMemo?,
        depth: Int = 0,
    ): Boolean {
        var cur = initialNode
        var curRefs = initialActiveRefs
        while (cur.boolSchema == null && !cur.hasSiblingKeywordsBesidesRef) {
            val r = cur.ref ?: break
            val target = cur.resolvedRef ?: resolveCompiledRef(r) ?: return false
            if (!cur.refMayCycle) {
                cur = target
            } else if (r !in curRefs) {
                curRefs = curRefs + r
                cur = target
            } else {
                checkMemo?.let { it.cuts++ }
                return true
            }
        }
        return checkCompiled(cur, value, curRefs, strictInteger, checkMemo, depth)
    }

    private fun checkOverflowingNumberBounds(node: CompiledNode, raw: String, num: Double): Boolean {
        if (!isJsonNumberLiteral(raw)) return true
        if (num == Double.POSITIVE_INFINITY) {
            if (node.maximum != null || node.exclusiveMaximum != null) return false
        } else if (num == Double.NEGATIVE_INFINITY) {
            if (node.minimum != null || node.exclusiveMinimum != null) return false
        }
        val mult = node.compiledMultipleOf
        if (mult != null && !mult.matches(raw, null)) return false
        return true
    }

    private fun checkCompiledBody(
        node: CompiledNode,
        value: JsonElement,
        activeRefsOnValue: Set<String>,
        strictInteger: Boolean,
        checkMemo: CheckMemo?,
        depth: Int = 0,
    ): Boolean {
        if (depth > MAX_SCHEMA_DEPTH) return false
        node.boolSchema?.let { return it }

        val ref = node.ref
        if (ref != null) {
            if (!node.hasSiblingKeywordsBesidesRef) {
                return checkPureRefChain(node, value, activeRefsOnValue, strictInteger, checkMemo, depth)
            }
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return false
            if (!node.refMayCycle) {
                if (!checkCompiled(target, value, activeRefsOnValue, strictInteger, checkMemo, depth + 1)) return false
            } else if (ref !in activeRefsOnValue) {
                if (!checkCompiled(target, value, activeRefsOnValue + ref, strictInteger, checkMemo)) return false
            } else {
                checkMemo?.let { it.cuts++ }
            }
        }

        if (node.hasConst) {
            if (!jsonDeepEqual(value, node.constValue!!)) return false
        }

        val enumStrSet = node.enumStringSet
        if (enumStrSet != null) {
            if (value !is JsonPrimitive || !value.isString || value.content !in enumStrSet) return false
        } else if (node.enumUseFastPartition) {
            if (!matchesPartitionedEnum(node, value)) return false
        } else {
            val enumValues = node.enumValues
            if (enumValues != null) {
                var matched = false
                for (member in enumValues) {
                    if (jsonDeepEqual(value, member)) {
                        matched = true
                        break
                    }
                }
                if (!matched) return false
            }
        }

        val mask = node.typeMask
        when (value) {
            is JsonNull -> {
                if (mask != 0 && (mask and TYPE_NULL) == 0) return false
            }
            is JsonPrimitive -> {
                if (value.isString) {
                    if (mask != 0 && (mask and TYPE_STRING) == 0) return false
                    val text = value.content
                    val minLen = node.minLength
                    val maxLen = node.maxLength
                    if ((minLen != null || maxLen != null) && !checkStringLength(text, minLen, maxLen)) {
                        return false
                    }
                    val patCompiled = node.patternCompiled
                    if (patCompiled != null && !patCompiled.containsMatchIn(text)) {
                        return false
                    }
                    val fmtCheck = node.formatChecker
                    if (fmtCheck != null && !fmtCheck(text)) return false
                } else {
                    val raw = value.content
                    if (isJsonBooleanLiteral(raw)) {
                        if (mask != 0 && (mask and TYPE_BOOLEAN) == 0) return false
                    } else {
                        val allowNumber = (mask and TYPE_NUMBER) != 0
                        val allowInteger = (mask and TYPE_INTEGER) != 0
                        if (mask != 0 && !allowNumber && !allowInteger) return false
                        val longVal = parseLongFast(raw)
                        if (longVal != null) {
                            if (node.hasNumericBounds) {
                                node.minimum?.let { minD ->
                                    val minL = node.minimumLong
                                    if (if (minL != null) longVal < minL else compareLongToDouble(longVal, minD) < 0) return false
                                }
                                node.maximum?.let { maxD ->
                                    val maxL = node.maximumLong
                                    if (if (maxL != null) longVal > maxL else compareLongToDouble(longVal, maxD) > 0) return false
                                }
                                node.exclusiveMinimum?.let { exMinD ->
                                    val exMinL = node.exclusiveMinimumLong
                                    if (if (exMinL != null) longVal <= exMinL else compareLongToDouble(longVal, exMinD) <= 0) return false
                                }
                                node.exclusiveMaximum?.let { exMaxD ->
                                    val exMaxL = node.exclusiveMaximumLong
                                    if (if (exMaxL != null) longVal >= exMaxL else compareLongToDouble(longVal, exMaxD) >= 0) return false
                                }
                                node.compiledMultipleOf?.let { mult ->
                                    if (!mult.matches(raw, longVal)) return false
                                }
                            }
                        } else {
                            val num = value.doubleOrNull
                            if (num == null || !num.isFinite()) {
                                if (mask != 0) return false
                                if (node.hasNumericBounds && num != null && !checkOverflowingNumberBounds(node, raw, num)) {
                                    return false
                                }
                            } else {
                                if (mask != 0 && !allowNumber && (strictInteger || floor(num) != num)) return false
                                if (node.hasNumericBounds) {
                                    node.minimum?.let { minD ->
                                        val minL = node.minimumLong
                                        if (if (minL != null) compareLongToDouble(minL, num) > 0 else num < minD) return false
                                    }
                                    node.maximum?.let { maxD ->
                                        val maxL = node.maximumLong
                                        if (if (maxL != null) compareLongToDouble(maxL, num) < 0 else num > maxD) return false
                                    }
                                    node.exclusiveMinimum?.let { exMinD ->
                                        val exMinL = node.exclusiveMinimumLong
                                        if (if (exMinL != null) compareLongToDouble(exMinL, num) >= 0 else num <= exMinD) return false
                                    }
                                    node.exclusiveMaximum?.let { exMaxD ->
                                        val exMaxL = node.exclusiveMaximumLong
                                        if (if (exMaxL != null) compareLongToDouble(exMaxL, num) <= 0 else num >= exMaxD) return false
                                    }
                                    node.compiledMultipleOf?.let { mult ->
                                        if (!mult.matches(raw, null)) return false
                                    }
                                }
                            }
                        }
                    }
                }
            }
            is JsonArray -> {
                if (mask != 0 && (mask and TYPE_ARRAY) == 0) return false
                if (node.hasArrayConstraints) {
                    node.minItems?.let { if (value.size < it) return false }
                    node.maxItems?.let { if (value.size > it) return false }
                    if (node.uniqueItems && !hasUniqueItems(value)) return false
                    val prefixItems = node.prefixItems
                    val restItems = node.restItems
                    if (prefixItems != null) {
                        for (i in value.indices) {
                            if (i < prefixItems.size) {
                                if (!checkCompiled(prefixItems[i], value[i], emptySet(), strictInteger, checkMemo, depth + 1)) return false
                            } else if (restItems != null) {
                                if (!checkCompiled(restItems, value[i], emptySet(), strictInteger, checkMemo, depth + 1)) return false
                            }
                        }
                    } else if (restItems != null) {
                        for (i in value.indices) {
                            if (!checkCompiled(restItems, value[i], emptySet(), strictInteger, checkMemo, depth + 1)) return false
                        }
                    }
                    val contains = node.contains
                    if (contains != null) {
                        val maxContains = node.maxContains
                        var matchCount = 0L
                        for (item in value) {
                            if (checkCompiled(contains, item, emptySet(), strictInteger, checkMemo, depth + 1)) {
                                matchCount++
                                if (maxContains != null && matchCount > maxContains) return false
                            }
                        }
                        if (matchCount < node.minContains) return false
                    }
                }
            }
            is JsonObject -> {
                if (mask != 0 && (mask and TYPE_OBJECT) == 0) return false
                if (node.hasObjectConstraints) {
                    node.minProperties?.let { if (value.size < it) return false }
                    node.maxProperties?.let { if (value.size > it) return false }
                    val reqList = node.requiredList
                    for (i in reqList.indices) {
                        if (reqList[i] !in value) return false
                    }
                    val properties = node.properties
                    val patProps = node.patternProperties
                    val addlFalse = node.additionalPropertiesFalse
                    val addlNode = node.additionalPropertiesNode
                    val propNames = node.propertyNames
                    val pKeys = node.propKeys
                    val pNodes = node.propNodes
                    if (pKeys != null && pNodes != null && patProps == null && addlNode == null && propNames == null &&
                        (pKeys.size <= 16 || pKeys.size <= value.size * 2)
                    ) {
                        // Zero-iterator fast path: probe declared property keys directly instead of allocating LinkedEntryIterator
                        var matchedCount = 0
                        for (i in pKeys.indices) {
                            val propValue = value[pKeys[i]]
                            if (propValue != null) {
                                matchedCount++
                                if (!checkCompiled(pNodes[i], propValue, emptySet(), strictInteger, checkMemo, depth + 1)) return false
                            }
                        }
                        if (addlFalse && matchedCount != value.size) return false
                    } else if (properties != null || patProps != null || addlFalse || addlNode != null || propNames != null) {
                        for ((key, propValue) in value) {
                            if (propNames != null && !checkCompiled(propNames, JsonPrimitive(key), emptySet(), strictInteger, checkMemo, depth + 1)) {
                                return false
                            }
                            var matched = false
                            if (properties != null) {
                                val propNode = properties[key]
                                if (propNode != null) {
                                    matched = true
                                    if (!checkCompiled(propNode, propValue, emptySet(), strictInteger, checkMemo, depth + 1)) return false
                                }
                            }
                            if (patProps != null) {
                                for (p in patProps) {
                                    if (p.first.containsMatchIn(key)) {
                                        matched = true
                                        if (!checkCompiled(p.second, propValue, emptySet(), strictInteger, checkMemo, depth + 1)) return false
                                    }
                                }
                            }
                            if (!matched) {
                                if (addlFalse) return false
                                if (addlNode != null && !checkCompiled(addlNode, propValue, emptySet(), strictInteger, checkMemo, depth + 1)) {
                                    return false
                                }
                            }
                        }
                    }
                }
            }
        }

        if (node.hasCombinators) {
            node.allOf?.let { subs ->
                for (sub in subs) {
                    if (!checkCompiled(sub, value, activeRefsOnValue, strictInteger, checkMemo)) return false
                }
            }
            val anyOfConsts = node.anyOfConstStrings
            if (anyOfConsts != null) {
                if (value !is JsonPrimitive || !value.isString || value.content !in anyOfConsts) return false
            } else {
                val anyOfTag = node.anyOfTagged
                if (anyOfTag != null) {
                    if (value is JsonObject) {
                        val tagVal = (value[anyOfTag.tagKey] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
                        val candidates = anyOfTag.byTag[tagVal] ?: return false
                        var ok = false
                        for (branch in candidates) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                ok = true
                                break
                            }
                        }
                        if (!ok) return false
                    } else if (anyOfTag.allRequireObject) {
                        return false
                    } else {
                        val branches = node.anyOf!!
                        var ok = false
                        for (branch in branches) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                ok = true
                                break
                            }
                        }
                        if (!ok) return false
                    }
                } else {
                    val anyOfBuckets = node.anyOfTypeBuckets
                    if (anyOfBuckets != null) {
                        val candidates = anyOfBuckets.candidatesFor(value)
                        var ok = false
                        for (i in candidates.indices) {
                            if (checkCompiled(candidates[i], value, activeRefsOnValue, strictInteger, checkMemo)) {
                                ok = true
                                break
                            }
                        }
                        if (!ok) return false
                    } else {
                        node.anyOf?.let { branches ->
                            var ok = false
                            for (branch in branches) {
                                if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                    ok = true
                                    break
                                }
                            }
                            if (!ok) return false
                        }
                    }
                }
            }
            val oneOfConsts = node.oneOfConstStrings
            if (oneOfConsts != null) {
                if (value !is JsonPrimitive || !value.isString || value.content !in oneOfConsts) return false
            } else {
                val oneOfTag = node.oneOfTagged
                if (oneOfTag != null) {
                    if (value is JsonObject) {
                        val tagVal = (value[oneOfTag.tagKey] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
                        val candidates = oneOfTag.byTag[tagVal] ?: return false
                        var matched = 0
                        for (branch in candidates) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                matched++
                                if (matched > 1) return false
                            }
                        }
                        if (matched != 1) return false
                    } else if (oneOfTag.allRequireObject) {
                        return false
                    } else {
                        val branches = node.oneOf!!
                        var matched = 0
                        for (branch in branches) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                matched++
                                if (matched > 1) return false
                            }
                        }
                        if (matched != 1) return false
                    }
                } else {
                    val oneOfBuckets = node.oneOfTypeBuckets
                    if (oneOfBuckets != null) {
                        val candidates = oneOfBuckets.candidatesFor(value)
                        var matched = 0
                        for (i in candidates.indices) {
                            if (checkCompiled(candidates[i], value, activeRefsOnValue, strictInteger, checkMemo)) {
                                matched++
                                if (matched > 1) return false
                            }
                        }
                        if (matched != 1) return false
                    } else {
                        node.oneOf?.let { branches ->
                            var matched = 0
                            for (branch in branches) {
                                if (checkCompiled(branch, value, activeRefsOnValue, strictInteger, checkMemo)) {
                                    matched++
                                    if (matched > 1) return false
                                }
                            }
                            if (matched != 1) return false
                        }
                    }
                }
            }
            node.not?.let { notNode ->
                if (checkCompiled(notNode, value, activeRefsOnValue, false, checkMemo)) return false
            }
            node.ifNode?.let { ifN ->
                if (checkCompiled(ifN, value, activeRefsOnValue, false, checkMemo)) {
                    node.thenNode?.let { if (!checkCompiled(it, value, activeRefsOnValue, strictInteger, checkMemo)) return false }
                } else {
                    node.elseNode?.let { if (!checkCompiled(it, value, activeRefsOnValue, strictInteger, checkMemo)) return false }
                }
            }
        }
        return true
    }

    private fun validateCompiled(
        initialNode: CompiledNode,
        value: JsonElement,
        path: String,
        errors: MutableList<ValidationError>,
        initialActiveRefs: Set<String>,
        validateMemo: ValidateMemo? = null,
        depth: Int = 0,
    ) {
        if (depth > MAX_SCHEMA_DEPTH) {
            errors += ValidationError(path, "depth", "validation nesting depth exceeds maximum limit ($MAX_SCHEMA_DEPTH)")
            return
        }
        var node = initialNode
        var activeRefsOnValue = initialActiveRefs
        while (node.boolSchema == null && !node.hasSiblingKeywordsBesidesRef) {
            val ref = node.ref ?: break
            val target = node.resolvedRef ?: resolveCompiledRef(ref)
            if (target == null) {
                errors += ValidationError(path, "\$ref", "unresolved reference: $ref")
                return
            }
            if (!node.refMayCycle) {
                node = target
            } else if (ref !in activeRefsOnValue) {
                activeRefsOnValue = activeRefsOnValue + ref
                node = target
            } else {
                return
            }
        }

        if (validateMemo != null && (activeRefsOnValue.isEmpty() || !node.mayReachCycle)) {
            if (!validateMemo.markVisited(node, value, path)) return
        }

        node.boolSchema?.let { allowed ->
            if (!allowed) {
                errors += ValidationError(path, "false", "value is disallowed by schema")
            }
            return
        }

        // $ref (guarded against cyclic self-reference on the same value)
        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref)
            if (target == null) {
                errors += ValidationError(path, "\$ref", "unresolved reference: $ref")
                return
            }
            if (!node.refMayCycle) {
                validateCompiled(target, value, path, errors, activeRefsOnValue, validateMemo)
            } else if (ref !in activeRefsOnValue) {
                validateCompiled(target, value, path, errors, activeRefsOnValue + ref, validateMemo)
            }
        }

        // const
        if (node.hasConst) {
            val expected = node.constValue!!
            if (!jsonDeepEqual(value, expected)) {
                errors += ValidationError(path, "const", "expected $expected")
            }
        }

        // enum
        val enumValues = node.enumValues
        if (enumValues != null) {
            val enumStrSet = node.enumStringSet
            val ok = when {
                enumStrSet != null -> value is JsonPrimitive && value.isString && value.content in enumStrSet
                node.enumUseFastPartition -> matchesPartitionedEnum(node, value)
                else -> enumValues.any { jsonDeepEqual(value, it) }
            }
            if (!ok) {
                errors += ValidationError(path, "enum", node.enumErrorMessage())
            }
        }

        // type
        if (node.typeMask != 0 && !matchesTypeMask(value, node.typeMask, strictInteger = false)) {
            val expected = if (node.typeNames.size == 1) node.typeNames.first() else node.typeNames.joinToString(" | ")
            errors += ValidationError(path, "type", "expected $expected, got ${describeJsonType(value)}")
        }

        // string keywords
        if (value is JsonPrimitive && value.isString) {
            val text = value.content
            val minLen = node.minLength
            val maxLen = node.maxLength
            if ((minLen != null || maxLen != null) && !checkStringLength(text, minLen, maxLen)) {
                val cpCount = countCodePoints(text)
                if (minLen != null && cpCount < minLen) {
                    errors += ValidationError(path, "minLength", "must have at least $minLen characters")
                }
                if (maxLen != null && cpCount > maxLen) {
                    errors += ValidationError(path, "maxLength", "must have at most $maxLen characters")
                }
            }
            val patCompiled = node.patternCompiled
            if (patCompiled != null && !patCompiled.containsMatchIn(text)) {
                errors += ValidationError(path, "pattern", "must match pattern /${node.patternRaw}/")
            }
            val fmtCheck = node.formatChecker
            if (fmtCheck != null && !fmtCheck(text)) {
                errors += ValidationError(path, "format", "must match format \"${node.formatName}\"")
            }
        }

        // number/integer keywords
        if (node.hasNumericBounds && value is JsonPrimitive && !value.isString && value !is JsonNull && !isJsonBooleanLiteral(value.content)) {
            val raw = value.content
            val longVal = parseLongFast(raw)
            val num = if (longVal != null) longVal.toDouble() else value.doubleOrNull
            if (longVal != null || (num != null && num.isFinite())) {
                node.minimum?.let { minD ->
                    val minL = node.minimumLong
                    val failed = when {
                        longVal != null && minL != null -> longVal < minL
                        longVal != null -> compareLongToDouble(longVal, minD) < 0
                        minL != null -> compareLongToDouble(minL, num!!) > 0
                        else -> num!! < minD
                    }
                    if (failed) errors += ValidationError(path, "minimum", "must be >= ${formatNumericBound(minL, minD)}")
                }
                node.maximum?.let { maxD ->
                    val maxL = node.maximumLong
                    val failed = when {
                        longVal != null && maxL != null -> longVal > maxL
                        longVal != null -> compareLongToDouble(longVal, maxD) > 0
                        maxL != null -> compareLongToDouble(maxL, num!!) < 0
                        else -> num!! > maxD
                    }
                    if (failed) errors += ValidationError(path, "maximum", "must be <= ${formatNumericBound(maxL, maxD)}")
                }
                node.exclusiveMinimum?.let { exMinD ->
                    val exMinL = node.exclusiveMinimumLong
                    val failed = when {
                        longVal != null && exMinL != null -> longVal <= exMinL
                        longVal != null -> compareLongToDouble(longVal, exMinD) <= 0
                        exMinL != null -> compareLongToDouble(exMinL, num!!) >= 0
                        else -> num!! <= exMinD
                    }
                    if (failed) errors += ValidationError(path, "exclusiveMinimum", "must be > ${formatNumericBound(exMinL, exMinD)}")
                }
                node.exclusiveMaximum?.let { exMaxD ->
                    val exMaxL = node.exclusiveMaximumLong
                    val failed = when {
                        longVal != null && exMaxL != null -> longVal >= exMaxL
                        longVal != null -> compareLongToDouble(longVal, exMaxD) >= 0
                        exMaxL != null -> compareLongToDouble(exMaxL, num!!) <= 0
                        else -> num!! >= exMaxD
                    }
                    if (failed) errors += ValidationError(path, "exclusiveMaximum", "must be < ${formatNumericBound(exMaxL, exMaxD)}")
                }
                node.compiledMultipleOf?.let { mult ->
                    if (!mult.matches(raw, longVal)) {
                        errors += ValidationError(path, "multipleOf", "must be a multiple of ${mult.displayText}")
                    }
                }
            } else if (num != null && isJsonNumberLiteral(raw)) {
                if (num == Double.NEGATIVE_INFINITY) {
                    node.minimum?.let { minD ->
                        errors += ValidationError(path, "minimum", "must be >= ${formatNumericBound(node.minimumLong, minD)}")
                    }
                    node.exclusiveMinimum?.let { exMinD ->
                        errors += ValidationError(path, "exclusiveMinimum", "must be > ${formatNumericBound(node.exclusiveMinimumLong, exMinD)}")
                    }
                } else if (num == Double.POSITIVE_INFINITY) {
                    node.maximum?.let { maxD ->
                        errors += ValidationError(path, "maximum", "must be <= ${formatNumericBound(node.maximumLong, maxD)}")
                    }
                    node.exclusiveMaximum?.let { exMaxD ->
                        errors += ValidationError(path, "exclusiveMaximum", "must be < ${formatNumericBound(node.exclusiveMaximumLong, exMaxD)}")
                    }
                }
                node.compiledMultipleOf?.let { mult ->
                    if (!mult.matches(raw, null)) {
                        errors += ValidationError(path, "multipleOf", "must be a multiple of ${mult.displayText}")
                    }
                }
            }
        }

        // array keywords
        if (value is JsonArray && node.hasArrayConstraints) {
            node.minItems?.let { min ->
                if (value.size < min) errors += ValidationError(path, "minItems", "must contain at least $min items")
            }
            node.maxItems?.let { max ->
                if (value.size > max) errors += ValidationError(path, "maxItems", "must contain at most $max items")
            }
            if (node.uniqueItems && !hasUniqueItems(value)) {
                errors += ValidationError(path, "uniqueItems", "array items must be unique")
            }

            val prefixItems = node.prefixItems
            val restItems = node.restItems
            if (prefixItems != null) {
                for (i in value.indices) {
                    val itemPath = appendPointer(path, i.toString())
                    if (i < prefixItems.size) {
                        validateCompiled(prefixItems[i], value[i], itemPath, errors, emptySet(), validateMemo, depth + 1)
                    } else if (restItems != null) {
                        validateCompiled(restItems, value[i], itemPath, errors, emptySet(), validateMemo, depth + 1)
                    }
                }
            } else if (restItems != null) {
                for (i in value.indices) {
                    validateCompiled(restItems, value[i], appendPointer(path, i.toString()), errors, emptySet(), validateMemo, depth + 1)
                }
            }

            val contains = node.contains
            if (contains != null) {
                val minC = node.minContains
                val maxC = node.maxContains
                var matchCount = 0L
                for (i in value.indices) {
                    if (passes(contains, value[i], sharedMemo = validateMemo?.checkMemo)) {
                        matchCount++
                        if (maxC != null) {
                            if (matchCount > maxC) break
                        } else if (matchCount >= minC) {
                            break
                        }
                    }
                }
                if (matchCount < minC) {
                    errors += ValidationError(path, "contains", "must contain at least $minC matching item(s)")
                }
                if (maxC != null && matchCount > maxC) {
                    errors += ValidationError(path, "maxContains", "must contain at most $maxC matching item(s)")
                }
            }
        }

        // object keywords
        if (value is JsonObject && node.hasObjectConstraints) {
            node.minProperties?.let { min ->
                if (value.size < min) errors += ValidationError(path, "minProperties", "must have at least $min properties")
            }
            node.maxProperties?.let { max ->
                if (value.size > max) errors += ValidationError(path, "maxProperties", "must have at most $max properties")
            }

            for (key in node.requiredList) {
                if (key !in value) {
                    errors += ValidationError(appendPointer(path, key), "required", "missing required property \"$key\"")
                }
            }

            val properties = node.properties
            val patProps = node.patternProperties
            val addlFalse = node.additionalPropertiesFalse
            val addlNode = node.additionalPropertiesNode
            val propNames = node.propertyNames

            if (propNames != null || properties != null || patProps != null || addlFalse || addlNode != null) {
                for ((key, propValue) in value) {
                    val propPath = appendPointer(path, key)
                    if (propNames != null) {
                        validateCompiled(propNames, JsonPrimitive(key), propPath, errors, emptySet(), validateMemo, depth + 1)
                    }
                    var matched = false
                    if (properties != null) {
                        val propNode = properties[key]
                        if (propNode != null) {
                            matched = true
                            validateCompiled(propNode, propValue, propPath, errors, emptySet(), validateMemo, depth + 1)
                        }
                    }
                    if (patProps != null) {
                        for ((regex, patNode) in patProps) {
                            if (regex.containsMatchIn(key)) {
                                matched = true
                                validateCompiled(patNode, propValue, propPath, errors, emptySet(), validateMemo, depth + 1)
                            }
                        }
                    }
                    if (!matched) {
                        if (addlFalse) {
                            errors += ValidationError(propPath, "additionalProperties", "unexpected property \"$key\"")
                        } else if (addlNode != null) {
                            validateCompiled(addlNode, propValue, propPath, errors, emptySet(), validateMemo, depth + 1)
                        }
                    }
                }
            }
        }

        // combinators
        if (node.hasCombinators) {
            val sharedCheckMemo = validateMemo?.checkMemo
            node.allOf?.forEach { sub ->
                validateCompiled(sub, value, path, errors, activeRefsOnValue, validateMemo)
            }
            val anyOfConsts = node.anyOfConstStrings
            if (anyOfConsts != null) {
                if (value !is JsonPrimitive || !value.isString || value.content !in anyOfConsts) {
                    errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
                }
            } else {
                val anyOfTag = node.anyOfTagged
                if (anyOfTag != null) {
                    val matchedAny = if (value is JsonObject) {
                        val tagVal = (value[anyOfTag.tagKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val candidates = if (tagVal != null) anyOfTag.byTag[tagVal] else null
                        candidates != null && candidates.any { passes(it, value, activeRefsOnValue, sharedCheckMemo) }
                    } else if (anyOfTag.allRequireObject) {
                        false
                    } else {
                        node.anyOf!!.any { passes(it, value, activeRefsOnValue, sharedCheckMemo) }
                    }
                    if (!matchedAny) {
                        errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
                    }
                } else {
                    val anyOfBuckets = node.anyOfTypeBuckets
                    if (anyOfBuckets != null) {
                        val candidates = anyOfBuckets.candidatesFor(value)
                        var matchedAny = false
                        for (i in candidates.indices) {
                            if (passes(candidates[i], value, activeRefsOnValue, sharedCheckMemo)) {
                                matchedAny = true
                                break
                            }
                        }
                        if (!matchedAny) {
                            errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
                        }
                    } else {
                        node.anyOf?.let { branches ->
                            if (branches.none { passes(it, value, activeRefsOnValue, sharedCheckMemo) }) {
                                errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
                            }
                        }
                    }
                }
            }
            val oneOfConsts = node.oneOfConstStrings
            if (oneOfConsts != null) {
                if (value !is JsonPrimitive || !value.isString || value.content !in oneOfConsts) {
                    errors += ValidationError(path, "oneOf", "must match exactly one schema in oneOf")
                }
            } else {
                val oneOfTag = node.oneOfTagged
                if (oneOfTag != null) {
                    val matchCount = if (value is JsonObject) {
                        val tagVal = (value[oneOfTag.tagKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val candidates = if (tagVal != null) oneOfTag.byTag[tagVal] else null
                        if (candidates == null) {
                            0
                        } else {
                            var c = 0
                            for (b in candidates) {
                                if (passes(b, value, activeRefsOnValue, sharedCheckMemo)) {
                                    c++
                                    if (c > 1) break
                                }
                            }
                            c
                        }
                    } else if (oneOfTag.allRequireObject) {
                        0
                    } else {
                        var c = 0
                        for (b in node.oneOf!!) {
                            if (passes(b, value, activeRefsOnValue, sharedCheckMemo)) {
                                c++
                                if (c > 1) break
                            }
                        }
                        c
                    }
                    if (matchCount != 1) {
                        val suffix = if (matchCount == 0) "matched 0" else "matched multiple"
                        errors += ValidationError(
                            path,
                            "oneOf",
                            "must match exactly one schema in oneOf ($suffix)",
                        )
                    }
                } else {
                    val oneOfBuckets = node.oneOfTypeBuckets
                    if (oneOfBuckets != null) {
                        val candidates = oneOfBuckets.candidatesFor(value)
                        var matchCount = 0
                        for (i in candidates.indices) {
                            if (passes(candidates[i], value, activeRefsOnValue, sharedCheckMemo)) {
                                matchCount++
                                if (matchCount > 1) break
                            }
                        }
                        if (matchCount != 1) {
                            val suffix = if (matchCount == 0) "matched 0" else "matched multiple"
                            errors += ValidationError(
                                path,
                                "oneOf",
                                "must match exactly one schema in oneOf ($suffix)",
                            )
                        }
                    } else {
                        node.oneOf?.let { branches ->
                            var matchCount = 0
                            for (b in branches) {
                                if (passes(b, value, activeRefsOnValue, sharedCheckMemo)) {
                                    matchCount++
                                    if (matchCount > 1) break
                                }
                            }
                            if (matchCount != 1) {
                                val suffix = if (matchCount == 0) "matched 0" else "matched multiple"
                                errors += ValidationError(
                                    path,
                                    "oneOf",
                                    "must match exactly one schema in oneOf ($suffix)",
                                )
                            }
                        }
                    }
                }
            }
            node.not?.let { notNode ->
                if (passes(notNode, value, activeRefsOnValue, sharedCheckMemo)) {
                    errors += ValidationError(path, "not", "must not match disallowed schema")
                }
            }
            node.ifNode?.let { ifN ->
                if (passes(ifN, value, activeRefsOnValue, sharedCheckMemo)) {
                    node.thenNode?.let { validateCompiled(it, value, path, errors, activeRefsOnValue, validateMemo) }
                } else {
                    node.elseNode?.let { validateCompiled(it, value, path, errors, activeRefsOnValue, validateMemo) }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Copy-on-Write Coercion pipeline over CompiledNode IR
    // -------------------------------------------------------------------------

    private fun itemNodeAt(node: CompiledNode, index: Int): CompiledNode? {
        val prefix = node.prefixItems
        if (prefix != null && index < prefix.size) return prefix[index]
        return node.restItems
    }

    private fun collectEffectiveRequiredKeys(
        root: CompiledNode,
        out: MutableSet<String>,
        visited: MutableSet<CompiledNode>,
    ) {
        val stack = ArrayDeque<CompiledNode>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (!visited.add(node)) continue
            if (node.boolSchema != null) continue
            for (req in node.requiredList) out.add(req)
            node.resolvedRef?.let { stack.addLast(it) }
            node.allOf?.let { members ->
                for (i in members.lastIndex downTo 0) stack.addLast(members[i])
            }
        }
    }

    private fun dropOptionalNulls(
        value: JsonElement,
        initialNode: CompiledNode,
        state: CoercionState?,
        extraRequired: Set<String> = emptySet(),
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (depth > MAX_SCHEMA_DEPTH) return value
        var node = initialNode
        while (node.boolSchema == null && !node.hasSiblingKeywordsBesidesRef && (state == null || !node.refMayCycle)) {
            val r = node.ref ?: break
            val t = node.resolvedRef ?: resolveCompiledRef(r) ?: return value
            node = t
        }
        if (node.boolSchema != null) return value

        var cur = value
        val ref = node.ref
        val allOf = node.allOf
        val hasSiblings = node.hasSiblingKeywordsBesidesRef

        // Use compile-time precomputed effectiveRequiredSet (O(1), zero per-object DFS/allocation)
        val baseRequired = node.effectiveRequiredSet
        val effectiveRequired: Set<String> = if (extraRequired.isEmpty()) {
            baseRequired
        } else if (baseRequired.isEmpty()) {
            extraRequired
        } else {
            HashSet<String>(extraRequired.size + baseRequired.size).apply {
                addAll(extraRequired)
                addAll(baseRequired)
            }
        }

        val canMemoAllOfDrop = state != null && (allOf != null || hasPropOverlap(node) || (ref != null && hasSiblings))
        if (canMemoAllOfDrop) {
            state.lookupDropNode(node, cur, extraRequired)?.let { return it }
            if (!state.enterDrop(node, cur, CoercionState.STAGE_NODE)) return cur
        }
        val origDropVal = cur
        val dropCutsBefore = state?.cuts ?: 0
        try {
            if (ref != null) {
                val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return cur
                if (state == null) {
                    cur = dropOptionalNulls(cur, target, null, effectiveRequired, sharedMemo, depth + 1)
                } else {
                    val enterVal = cur
                    if (!state.enterDrop(node, enterVal, CoercionState.STAGE_REF)) return cur
                    cur = try {
                        dropOptionalNulls(cur, target, state, effectiveRequired, sharedMemo, depth + 1)
                    } finally {
                        state.leaveDrop(node, enterVal, CoercionState.STAGE_REF)
                    }
                }
                if (!hasSiblings) {
                    if (canMemoAllOfDrop && state.cuts == dropCutsBefore) state.storeDropNode(node, origDropVal, cur, extraRequired)
                    return cur
                }
            }

            if (allOf != null) {
                val seenAllOf = if (allOf.size > 1) HashSet<CompiledNode>(allOf.size * 2) else null
                for (member in allOf) {
                    val dedupKey = if (member.ref != null && !member.hasSiblingKeywordsBesidesRef) {
                        member.resolvedRef ?: member
                    } else {
                        member
                    }
                    if (seenAllOf != null && !seenAllOf.add(dedupKey)) continue
                    cur = dropOptionalNulls(cur, member, state, effectiveRequired, sharedMemo, depth + 1)
                }
            }

            if (cur is JsonObject && (node.anyOf != null || node.oneOf != null) && !passes(node, cur, sharedMemo = sharedMemo)) {
                cur = dropOptionalNullsInUnion(cur, node, node.anyOf, node.anyOfConstStrings, node.anyOfTagged, node.anyOfTypeBuckets, isOneOf = false, state = state, extraRequired = effectiveRequired, sharedMemo = sharedMemo, depth = depth + 1)
                if (cur is JsonObject) {
                    cur = dropOptionalNullsInUnion(cur, node, node.oneOf, node.oneOfConstStrings, node.oneOfTagged, node.oneOfTypeBuckets, isOneOf = true, state = state, extraRequired = effectiveRequired, sharedMemo = sharedMemo, depth = depth + 1)
                }
            }

            val result = when (cur) {
                is JsonArray -> {
                    var out: ArrayList<JsonElement>? = null
                    for (idx in cur.indices) {
                        val item = cur[idx]
                        val itemNode = itemNodeAt(node, idx)
                        val next = if (itemNode != null) dropOptionalNulls(item, itemNode, state, sharedMemo = sharedMemo, depth = depth + 1) else item
                        if (out != null) {
                            out.add(next)
                        } else if (next !== item) {
                            out = ArrayList<JsonElement>(cur.size)
                            for (j in 0 until idx) out.add(cur[j])
                            out.add(next)
                        }
                    }
                    if (out != null) JsonArray(out) else cur
                }
                is JsonObject -> {
                    val props = node.properties
                    val patProps = node.patternProperties
                    val addl = node.additionalPropertiesNode
                    val pKeys = node.propKeys
                    val pNodes = node.propNodes
                    if (props == null && patProps == null && addl == null) {
                        cur
                    } else if (pKeys != null && pNodes != null && patProps == null && addl == null &&
                        (pKeys.size <= 16 || pKeys.size <= cur.size * 2)
                    ) {
                        var changedIdx = -1
                        var changedVal: JsonElement? = null
                        var droppedKey = false
                        for (i in pKeys.indices) {
                            val k = pKeys[i]
                            val orig = cur[k] ?: continue
                            val propNode = pNodes[i]
                            if (orig is JsonNull &&
                                k !in effectiveRequired &&
                                propNode.boolSchema != false &&
                                isRefChainResolved(propNode) &&
                                !passes(propNode, JsonNull, sharedMemo = sharedMemo)
                            ) {
                                changedIdx = i
                                droppedKey = true
                                break
                            }
                            val next = dropOptionalNulls(orig, propNode, state, sharedMemo = sharedMemo, depth = depth + 1)
                            if (next !== orig) {
                                changedIdx = i
                                changedVal = next
                                break
                            }
                        }
                        if (changedIdx < 0) {
                            cur
                        } else {
                            val out = LinkedHashMap<String, JsonElement>(cur.size * 2)
                            out.putAll(cur)
                            if (droppedKey) {
                                out.remove(pKeys[changedIdx])
                            } else {
                                out[pKeys[changedIdx]] = changedVal!!
                            }
                            for (i in (changedIdx + 1) until pKeys.size) {
                                val k = pKeys[i]
                                val orig = out[k] ?: continue
                                val propNode = pNodes[i]
                                if (orig is JsonNull &&
                                    k !in effectiveRequired &&
                                    propNode.boolSchema != false &&
                                    isRefChainResolved(propNode) &&
                                    !passes(propNode, JsonNull, sharedMemo = sharedMemo)
                                ) {
                                    out.remove(k)
                                } else {
                                    val next = dropOptionalNulls(orig, propNode, state, sharedMemo = sharedMemo, depth = depth + 1)
                                    if (next !== orig) out[k] = next
                                }
                            }
                            JsonObject(out)
                        }
                    } else {
                        var out: LinkedHashMap<String, JsonElement>? = null
                        var idx = 0
                        for ((key, v) in cur) {
                            val propNode = props?.get(key)
                            if (propNode != null) {
                                if (v is JsonNull &&
                                    key !in effectiveRequired &&
                                    propNode.boolSchema != false &&
                                    isRefChainResolved(propNode) &&
                                    !passes(propNode, JsonNull, sharedMemo = sharedMemo)
                                ) {
                                    if (out == null) {
                                        out = copyPrefixEntries(cur, idx)
                                    }
                                    idx++
                                    continue
                                }
                                var next = dropOptionalNulls(v, propNode, state, sharedMemo = sharedMemo, depth = depth + 1)
                                if (patProps != null) {
                                    for ((regex, ps) in patProps) {
                                        if (regex.containsMatchIn(key)) next = dropOptionalNulls(next, ps, state, sharedMemo = sharedMemo, depth = depth + 1)
                                    }
                                }
                                if (out != null) {
                                    out[key] = next
                                } else if (next !== v) {
                                    out = copyPrefixEntries(cur, idx)
                                    out[key] = next
                                }
                            } else {
                                var matched = false
                                var next = v
                                if (patProps != null) {
                                    for ((regex, ps) in patProps) {
                                        if (regex.containsMatchIn(key)) {
                                            matched = true
                                            next = dropOptionalNulls(next, ps, state, sharedMemo = sharedMemo, depth = depth + 1)
                                        }
                                    }
                                }
                                if (!matched && addl != null) {
                                    next = dropOptionalNulls(v, addl, state, sharedMemo = sharedMemo, depth = depth + 1)
                                }
                                if (out != null) {
                                    out[key] = next
                                } else if (next !== v) {
                                    out = copyPrefixEntries(cur, idx)
                                    out[key] = next
                                }
                            }
                            idx++
                        }
                        if (out != null) JsonObject(out) else cur
                    }
                }
                else -> cur
            }
            if (canMemoAllOfDrop && state.cuts == dropCutsBefore) state.storeDropNode(node, origDropVal, result, extraRequired)
            return result
        } finally {
            if (canMemoAllOfDrop) state.leaveDrop(node, origDropVal, CoercionState.STAGE_NODE)
        }
    }

    private fun isRefChainResolved(node: CompiledNode): Boolean {
        var cur: CompiledNode = node
        var hops = 0
        var seen: HashSet<CompiledNode>? = null
        while (true) {
            val ref = cur.ref ?: return true
            val next = cur.resolvedRef ?: resolveCompiledRef(ref) ?: return false
            if (next === cur) return true
            if (hops >= 4) {
                val s = seen ?: HashSet<CompiledNode>(8).also {
                    seen = it
                    it.add(node)
                }
                if (!s.add(next)) return true
            }
            cur = next
            hops++
        }
    }

    private fun dropOptionalNullsInUnion(
        value: JsonObject,
        node: CompiledNode,
        branches: List<CompiledNode>?,
        constStrings: Set<String>?,
        tagged: TaggedUnionDispatch?,
        typeBuckets: TypeBucketUnionDispatch?,
        isOneOf: Boolean,
        state: CoercionState?,
        extraRequired: Set<String>,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (branches == null || constStrings != null) return value
        val unionStage = if (isOneOf) CoercionState.STAGE_UNION_ONE else CoercionState.STAGE_UNION_ANY
        if (state != null) {
            state.lookupDropUnion(node, isOneOf, value, extraRequired)?.let { return it }
        }
        val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = true)
        if (taggedCandidates != null) {
            if (taggedCandidates.size == 1) {
                val branch = taggedCandidates[0]
                if (state == null) {
                    return dropOptionalNulls(value, branch, null, extraRequired, sharedMemo, depth + 1)
                }
                if (!state.enterDrop(node, value, unionStage)) return value
                val cutsBefore = state.cuts
                return try {
                    val res = dropOptionalNulls(value, branch, state, extraRequired, sharedMemo, depth + 1)
                    if (state.cuts == cutsBefore) state.storeDropUnion(node, isOneOf, value, extraRequired, res)
                    res
                } finally {
                    state.leaveDrop(node, value, unionStage)
                }
            }
            state?.storeDropUnion(node, isOneOf, value, extraRequired, value)
            return value
        }
        val candidateBranches: List<CompiledNode> = if (typeBuckets != null) {
            val arr = typeBuckets.candidatesFor(value)
            if (arr.isEmpty()) return value
            arr.asList()
        } else {
            branches
        }
        if (state != null && !state.enterDrop(node, value, unionStage)) return value
        val cutsBefore = state?.cuts ?: 0
        return try {
            for (branch in candidateBranches) {
                val candidate = dropOptionalNulls(value, branch, state, extraRequired, sharedMemo, depth + 1)
                if (candidate !== value && passes(branch, candidate, sharedMemo = sharedMemo) && passes(node, candidate, sharedMemo = sharedMemo)) {
                    if (state != null && state.cuts == cutsBefore) state.storeDropUnion(node, isOneOf, value, extraRequired, candidate)
                    return candidate
                }
            }
            if (state != null && state.cuts == cutsBefore) state.storeDropUnion(node, isOneOf, value, extraRequired, value)
            value
        } finally {
            state?.leaveDrop(node, value, unionStage)
        }
    }

    private fun convert(
        initialNode: CompiledNode,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (depth > MAX_SCHEMA_DEPTH) return value
        var node = initialNode
        while (node.boolSchema == null && !node.hasSiblingKeywordsBesidesRef && (state == null || !node.refMayCycle)) {
            val r = node.ref ?: break
            val t = node.resolvedRef ?: resolveCompiledRef(r) ?: return value
            node = t
        }
        if (node.boolSchema != null) return value

        var cur = value
        val ref = node.ref
        if (ref != null && node.hasSiblingKeywordsBesidesRef && state != null) {
            state.lookupConvertRefSib(node, cur)?.let { return it }
            if (!state.enterConvert(node, cur, CoercionState.STAGE_NODE)) return cur
            val origRefVal = cur
            val cutsBefore = state.cuts
            return try {
                val res = convertRefAndBody(node, origRefVal, state, sharedMemo, depth)
                if (state.cuts == cutsBefore) state.storeConvertRefSib(node, origRefVal, res)
                res
            } finally {
                state.leaveConvert(node, origRefVal, CoercionState.STAGE_NODE)
            }
        }
        return convertRefAndBody(node, cur, state, sharedMemo, depth)
    }

    private fun convertRefAndBody(
        node: CompiledNode,
        initialCur: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        var cur = initialCur
        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return cur
            cur = if (state == null) {
                convert(target, cur, null, sharedMemo, depth + 1)
            } else {
                val enterVal = cur
                if (!state.enterConvert(node, enterVal, CoercionState.STAGE_REF)) return cur
                try {
                    convert(target, cur, state, sharedMemo, depth + 1)
                } finally {
                    state.leaveConvert(node, enterVal, CoercionState.STAGE_REF)
                }
            }
            if (!node.hasSiblingKeywordsBesidesRef) return cur
        }

        if (node.hasConst) {
            return convertLiteral(node.constValue!!, cur)
        }
        node.enumValues?.let { values ->
            val enumStrSet = node.enumStringSet
            if (enumStrSet != null) {
                if (cur is JsonPrimitive && cur.isString && cur.content in enumStrSet) return cur
                val candidate = tryToString(cur)
                if (candidate != null && candidate != cur && candidate.content in enumStrSet && passes(node, candidate, sharedMemo = sharedMemo)) {
                    return candidate
                }
                return cur
            }
            if (node.enumUseFastPartition) {
                if (matchesPartitionedEnum(node, cur)) return cur
                val kinds = node.enumPrimitiveKinds
                if (kinds != null) {
                    for (kind in kinds) {
                        val candidate = when (kind) {
                            ENUM_KIND_NULL -> tryToNull(cur)
                            ENUM_KIND_STRING -> tryToString(cur)
                            ENUM_KIND_BOOL -> tryToBoolean(cur)
                            ENUM_KIND_INT -> tryToInteger(cur)
                            ENUM_KIND_NUM -> tryToNumber(cur)
                            else -> null
                        }
                        if (candidate != null && candidate != cur) {
                            if (matchesPartitionedEnum(node, candidate)) {
                                val validForKind = if (kind == ENUM_KIND_INT && node.enumHasFloatIntegral) {
                                    values.any { m ->
                                        m is JsonPrimitive && !m.isString && m !is JsonNull &&
                                            parseLongFast(m.content) != null && jsonDeepEqual(m, candidate)
                                    }
                                } else {
                                    true
                                }
                                if (validForKind && passes(node, candidate, sharedMemo = sharedMemo)) return candidate
                            }
                        }
                    }
                }
                return cur
            }
            if (values.any { jsonDeepEqual(it, cur) }) {
                return cur
            }
            for (member in values) {
                val candidate = convertLiteral(member, cur)
                if (candidate != cur && passes(node, candidate, sharedMemo = sharedMemo)) return candidate
            }
            return cur
        }
        node.anyOf?.let { branches ->
            return convertUnion(node, branches, node.anyOfConstStrings, node.anyOfTagged, node.anyOfTypeBuckets, isOneOf = false, value = cur, state = state, sharedMemo = sharedMemo, depth = depth + 1)
        }
        node.oneOf?.let { branches ->
            return convertUnion(node, branches, node.oneOfConstStrings, node.oneOfTagged, node.oneOfTypeBuckets, isOneOf = true, value = cur, state = state, sharedMemo = sharedMemo, depth = depth + 1)
        }
        node.allOf?.let { members ->
            if (state != null) {
                state.lookupConvertAllOf(node, cur)?.let { return it }
                if (!state.enterConvert(node, cur, CoercionState.STAGE_ALLOF)) return cur
                val cutsBefore = state.cuts
                return try {
                    var next = cur
                    val seenAllOf = if (members.size > 1) HashSet<CompiledNode>(members.size * 2) else null
                    for (member in members) {
                        val dedupKey = if (member.ref != null && !member.hasSiblingKeywordsBesidesRef) {
                            member.resolvedRef ?: member
                        } else {
                            member
                        }
                        if (seenAllOf != null && !seenAllOf.add(dedupKey)) continue
                        next = convert(member, next, state, sharedMemo, depth + 1)
                    }
                    val res = convertObjectMembersIfDeclared(node, next, state, sharedMemo, depth)
                    if (state.cuts == cutsBefore) state.storeConvertAllOf(node, cur, res)
                    res
                } finally {
                    state.leaveConvert(node, cur, CoercionState.STAGE_ALLOF)
                }
            }
            var next = cur
            for (member in members) {
                next = convert(member, next, null, sharedMemo, depth + 1)
            }
            return convertObjectMembersIfDeclared(node, next, null, sharedMemo, depth)
        }

        return when (node.singleTypeName) {
            "string" -> tryToString(cur) ?: cur
            "number" -> tryToNumber(cur) ?: cur
            "integer" -> tryToInteger(cur) ?: cur
            "boolean" -> tryToBoolean(cur) ?: cur
            "null" -> tryToNull(cur) ?: cur
            "array" -> convertArray(node, cur, state, sharedMemo, depth)
            "object" -> convertObject(node, cur, state, sharedMemo, depth)
            null -> convertUntypedOrMultiType(node, cur, state, sharedMemo, depth)
            else -> cur
        }
    }

    private fun convertUntypedOrMultiType(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        val mask = node.typeMask
        if (mask == 0) {
            return if (value is JsonObject && (node.properties != null || node.patternProperties != null || node.additionalPropertiesNode != null)) {
                convertObject(node, value, state, sharedMemo, depth)
            } else if (node.declaresArrayMembers && (value is JsonArray || (node.properties == null && node.patternProperties == null))) {
                convertArray(node, value, state, sharedMemo, depth)
            } else {
                value
            }
        }
        val types = node.typeNames
        if (types.size == 1) {
            return when (types[0]) {
                "string" -> tryToString(value) ?: value
                "number" -> tryToNumber(value) ?: value
                "integer" -> tryToInteger(value) ?: value
                "boolean" -> tryToBoolean(value) ?: value
                "null" -> tryToNull(value) ?: value
                "array" -> convertArray(node, value, state, sharedMemo, depth)
                "object" -> convertObject(node, value, state, sharedMemo, depth)
                else -> value
            }
        }
        if (value is JsonObject && (mask and TYPE_OBJECT) != 0 && node.declaresObjectMembers) {
            return convertObject(node, value, state, sharedMemo, depth)
        }
        if (value is JsonArray && (mask and TYPE_ARRAY) != 0 && node.declaresArrayMembers) {
            return convertArray(node, value, state, sharedMemo, depth)
        }
        if (matchesTypeMask(value, mask, strictInteger = true)) {
            return value
        }
        for (type in types) {
            val candidate = when (type) {
                "string" -> tryToString(value) ?: value
                "number" -> tryToNumber(value) ?: value
                "integer" -> tryToInteger(value) ?: value
                "boolean" -> tryToBoolean(value) ?: value
                "null" -> tryToNull(value) ?: value
                "array" -> convertArray(node, value, state, sharedMemo, depth)
                "object" -> convertObject(node, value, state, sharedMemo, depth)
                else -> value
            }
            if (candidate !== value && candidate != value && passes(node, candidate, sharedMemo = sharedMemo)) {
                return candidate
            }
        }
        return value
    }

    private fun convertUnion(
        node: CompiledNode,
        branches: List<CompiledNode>,
        constStrings: Set<String>?,
        tagged: TaggedUnionDispatch?,
        typeBuckets: TypeBucketUnionDispatch?,
        isOneOf: Boolean,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        // O(1) fast path for large const-string unions
        if (constStrings != null) {
            if (value is JsonPrimitive && value.isString && value.content in constStrings) {
                return convertObjectMembersIfDeclared(node, value, state, sharedMemo, depth)
            }
            val coerced = tryToString(value)
            if (coerced != null && coerced.content in constStrings) {
                if (!node.hasSiblingConstraintsBesidesUnion || passes(node, coerced, sharedMemo = sharedMemo)) {
                    return coerced
                }
            }
            return convertObjectMembersIfDeclared(node, value, state, sharedMemo, depth)
        }
        if (state == null) {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = true)
            val searchBranches = taggedCandidates ?: branches
            val initialPassBranches = if (taggedCandidates == null && typeBuckets != null) {
                typeBuckets.candidatesFor(value).asList()
            } else {
                searchBranches
            }
            for (branch in initialPassBranches) {
                if (passes(branch, value, sharedMemo = sharedMemo)) {
                    return convertObjectMembersIfDeclared(node, value, null, sharedMemo, depth)
                }
            }
            val singleTaggedExact = isOneOf && tagged != null && taggedCandidates != null &&
                taggedCandidates.size == 1 && !node.hasSiblingConstraintsBesidesUnion
            val needFullNodeCheck = (isOneOf && !singleTaggedExact) || node.hasSiblingConstraintsBesidesUnion
            for (branch in searchBranches) {
                val candidate = convertObjectMembersIfDeclared(node, convert(branch, value, null, sharedMemo, depth + 1), null, sharedMemo, depth)
                val matched = if (needFullNodeCheck) {
                    passes(branch, candidate, sharedMemo = sharedMemo) && passes(node, candidate, sharedMemo = sharedMemo)
                } else {
                    passes(branch, candidate, sharedMemo = sharedMemo)
                }
                if (matched) return candidate
            }
            return convertObjectMembersIfDeclared(node, value, null, sharedMemo, depth)
        }
        val unionStage = if (isOneOf) CoercionState.STAGE_UNION_ONE else CoercionState.STAGE_UNION_ANY
        state.lookupConvertUnion(node, isOneOf, value)?.let { return it }
        if (!state.enterConvert(node, value, unionStage)) return value
        val cutsBefore = state.cuts
        return try {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = true)
            val searchBranches = taggedCandidates ?: branches
            val initialPassBranches = if (taggedCandidates == null && typeBuckets != null) {
                typeBuckets.candidatesFor(value).asList()
            } else {
                searchBranches
            }
            for (branch in initialPassBranches) {
                if (passes(branch, value, sharedMemo = sharedMemo)) {
                    val res = convertObjectMembersIfDeclared(node, value, state, sharedMemo, depth)
                    if (state.cuts == cutsBefore) state.storeConvertUnion(node, isOneOf, value, res)
                    return res
                }
            }
            val singleTaggedExact = isOneOf && tagged != null && taggedCandidates != null &&
                taggedCandidates.size == 1 && !node.hasSiblingConstraintsBesidesUnion
            val needFullNodeCheck = (isOneOf && !singleTaggedExact) || node.hasSiblingConstraintsBesidesUnion
            for (branch in searchBranches) {
                val candidate = convertObjectMembersIfDeclared(node, convert(branch, value, state, sharedMemo, depth + 1), state, sharedMemo, depth)
                val matched = if (needFullNodeCheck) {
                    passes(branch, candidate, sharedMemo = sharedMemo) && passes(node, candidate, sharedMemo = sharedMemo)
                } else {
                    passes(branch, candidate, sharedMemo = sharedMemo)
                }
                if (matched) {
                    if (state.cuts == cutsBefore) state.storeConvertUnion(node, isOneOf, value, candidate)
                    return candidate
                }
            }
            val fallback = convertObjectMembersIfDeclared(node, value, state, sharedMemo, depth)
            if (state.cuts == cutsBefore) state.storeConvertUnion(node, isOneOf, value, fallback)
            fallback
        } finally {
            state.leaveConvert(node, value, unionStage)
        }
    }

    private fun selectTaggedCoercionCandidates(
        tagged: TaggedUnionDispatch?,
        value: JsonElement,
        forConvert: Boolean,
    ): List<CompiledNode>? {
        if (tagged == null) return null
        if (value is JsonObject) {
            val rawTag = value[tagged.tagKey]
            val tagStr = when {
                rawTag == null -> null
                rawTag is JsonNull -> if (forConvert) "null" else ""
                rawTag is JsonPrimitive -> rawTag.content
                else -> null
            }
            if (tagStr != null) {
                val bucket = tagged.byTag[tagStr]
                if (bucket != null) return bucket
            }
            return if (tagged.allRequireObject) emptyList() else null
        }
        return if (tagged.allRequireObject) emptyList() else null
    }

    private fun convertObjectMembersIfDeclared(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement =
        if (node.declaresObjectMembers) convertObject(node, value, state, sharedMemo, depth) else value

    private fun convertArray(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        val prefix = node.prefixItems
        if (prefix != null) {
            if (value !is JsonArray) return value
            val rest = node.restItems
            var out: ArrayList<JsonElement>? = null
            for (idx in value.indices) {
                val item = value[idx]
                val sub = if (idx < prefix.size) prefix[idx] else rest
                val next = if (sub != null) convert(sub, item, state, sharedMemo, depth + 1) else item
                if (out != null) {
                    out.add(next)
                } else if (next !== item) {
                    out = ArrayList<JsonElement>(value.size)
                    for (j in 0 until idx) out.add(value[j])
                    out.add(next)
                }
            }
            return if (out != null) JsonArray(out) else value
        }
        val itemNode = node.restItems
        if (value is JsonArray) {
            if (itemNode == null) return value
            var out: ArrayList<JsonElement>? = null
            for (idx in value.indices) {
                val item = value[idx]
                val next = convert(itemNode, item, state, sharedMemo, depth + 1)
                if (out != null) {
                    out.add(next)
                } else if (next !== item) {
                    out = ArrayList<JsonElement>(value.size)
                    for (j in 0 until idx) out.add(value[j])
                    out.add(next)
                }
            }
            return if (out != null) JsonArray(out) else value
        }
        if (state == null) {
            val wrapped = if (itemNode != null) convert(itemNode, value, null, sharedMemo, depth + 1) else value
            return JsonArray(listOf(wrapped))
        }
        if (!state.enterConvert(node, value, CoercionState.STAGE_ARR_WRAP)) return value
        return try {
            val wrapped = if (itemNode != null) convert(itemNode, value, state, sharedMemo, depth + 1) else value
            JsonArray(listOf(wrapped))
        } finally {
            state.leaveConvert(node, value, CoercionState.STAGE_ARR_WRAP)
        }
    }

    private fun convertObject(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (value !is JsonObject) return value
        val props = node.properties
        val patProps = node.patternProperties
        val addl = node.additionalPropertiesNode
        if (props == null && patProps == null && addl == null) return value
        val memoOverlap = state != null && hasPropOverlap(node)
        if (memoOverlap) {
            state.lookupConvertObj(node, value)?.let { return it }
            if (!state.enterConvert(node, value, CoercionState.STAGE_OBJ)) return value
        }
        val cutsBefore = state?.cuts ?: 0
        try {
        val pKeys = node.propKeys
        val pNodes = node.propNodes
        if (pKeys != null && pNodes != null && patProps == null && addl == null &&
            (pKeys.size <= 16 || pKeys.size <= value.size * 2)
        ) {
            var changedIdx = -1
            var changedVal: JsonElement? = null
            for (i in pKeys.indices) {
                val orig = value[pKeys[i]] ?: continue
                val next = convert(pNodes[i], orig, state, sharedMemo, depth + 1)
                if (next !== orig) {
                    changedIdx = i
                    changedVal = next
                    break
                }
            }
            if (changedIdx < 0) return value
            val out = LinkedHashMap<String, JsonElement>(value.size * 2)
            out.putAll(value)
            out[pKeys[changedIdx]] = changedVal!!
            for (i in (changedIdx + 1) until pKeys.size) {
                val k = pKeys[i]
                val orig = out[k] ?: continue
                val next = convert(pNodes[i], orig, state, sharedMemo, depth + 1)
                if (next !== orig) out[k] = next
            }
            return JsonObject(out)
        }

        var out: LinkedHashMap<String, JsonElement>? = null
        var idx = 0
        for ((key, v) in value) {
            var next = v
            var matched = false
            if (props != null) {
                val propNode = props[key]
                if (propNode != null) {
                    matched = true
                    next = convert(propNode, next, state, sharedMemo, depth + 1)
                }
            }
            if (patProps != null) {
                for ((regex, ps) in patProps) {
                    if (regex.containsMatchIn(key)) {
                        matched = true
                        next = convert(ps, next, state, sharedMemo, depth + 1)
                    }
                }
            }
            if (!matched && addl != null) {
                next = convert(addl, next, state, sharedMemo, depth + 1)
            }
            if (out != null) {
                out[key] = next
            } else if (next !== v) {
                out = copyPrefixEntries(value, idx)
                out[key] = next
            }
            idx++
        }
        val res = if (out != null) JsonObject(out) else value
        if (memoOverlap && state.cuts == cutsBefore) state.storeConvertObj(node, value, res)
        return res
        } finally {
            if (memoOverlap) state.leaveConvert(node, value, CoercionState.STAGE_OBJ)
        }
    }

    private fun coerceTypes(
        value: JsonElement,
        initialNode: CompiledNode,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (depth > MAX_SCHEMA_DEPTH) return value
        var node = initialNode
        while (node.boolSchema == null && !node.hasSiblingKeywordsBesidesRef && (state == null || !node.refMayCycle)) {
            val r = node.ref ?: break
            val t = node.resolvedRef ?: resolveCompiledRef(r) ?: return value
            node = t
        }
        if (node.boolSchema != null) return value
        var next = value
        val ref = node.ref
        if (ref != null && node.hasSiblingKeywordsBesidesRef && state != null) {
            state.lookupCoerceRefSib(node, next)?.let { return it }
            if (!state.enterCoerce(node, next, CoercionState.STAGE_NODE)) return next
            val origRefVal = next
            val cutsBefore = state.cuts
            return try {
                val res = coerceTypesRefAndBody(origRefVal, node, state, sharedMemo, depth)
                if (state.cuts == cutsBefore) state.storeCoerceRefSib(node, origRefVal, res)
                res
            } finally {
                state.leaveCoerce(node, origRefVal, CoercionState.STAGE_NODE)
            }
        }
        return coerceTypesRefAndBody(next, node, state, sharedMemo, depth)
    }

    private fun coerceTypesRefAndBody(
        initialNext: JsonElement,
        node: CompiledNode,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        var next = initialNext
        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return next
            next = if (state == null) {
                coerceTypes(next, target, null, sharedMemo, depth + 1)
            } else {
                val enterVal = next
                if (!state.enterCoerce(node, enterVal, CoercionState.STAGE_REF)) return next
                try {
                    coerceTypes(next, target, state, sharedMemo, depth + 1)
                } finally {
                    state.leaveCoerce(node, enterVal, CoercionState.STAGE_REF)
                }
            }
            if (!node.hasSiblingKeywordsBesidesRef) return next
        }
        val allOf = node.allOf
        if (allOf != null) {
            if (state != null) {
                state.lookupCoerceAllOf(node, next)?.let { next = it } ?: run {
                    val enterVal = next
                    if (state.enterCoerce(node, enterVal, CoercionState.STAGE_ALLOF)) {
                        val cutsBefore = state.cuts
                        try {
                            var curNext = enterVal
                            val seenAllOf = if (allOf.size > 1) HashSet<CompiledNode>(allOf.size * 2) else null
                            for (member in allOf) {
                                val dedupKey = if (member.ref != null && !member.hasSiblingKeywordsBesidesRef) {
                                    member.resolvedRef ?: member
                                } else {
                                    member
                                }
                                if (seenAllOf != null && !seenAllOf.add(dedupKey)) continue
                                curNext = coerceTypes(curNext, member, state, sharedMemo, depth + 1)
                            }
                            if (state.cuts == cutsBefore) state.storeCoerceAllOf(node, enterVal, curNext)
                            next = curNext
                        } finally {
                            state.leaveCoerce(node, enterVal, CoercionState.STAGE_ALLOF)
                        }
                    }
                }
            } else {
                for (member in allOf) next = coerceTypes(next, member, null, sharedMemo, depth + 1)
            }
        }
        node.anyOf?.let { branches -> next = coerceUnion(node, next, branches, node.anyOfConstStrings, node.anyOfTagged, node.anyOfTypeBuckets, isOneOf = false, state = state, sharedMemo = sharedMemo, depth = depth + 1) }
        node.oneOf?.let { branches -> next = coerceUnion(node, next, branches, node.oneOfConstStrings, node.oneOfTagged, node.oneOfTypeBuckets, isOneOf = true, state = state, sharedMemo = sharedMemo, depth = depth + 1) }

        val types = node.typeNames
        val matchesUnionMember = types.size > 1 && matchesTypeMask(next, node.typeMask, strictInteger = false)
        if (types.isNotEmpty() && !matchesUnionMember) {
            for (type in types) {
                val candidate = coercePrimitive(next, type)
                if (candidate != next) {
                    next = candidate
                    break
                }
            }
        }
        val isObjSchema = (node.typeMask and TYPE_OBJECT) != 0 || (node.typeMask == 0 && node.declaresObjectMembers)
        if (isObjSchema && next is JsonObject) {
            next = coerceObjectProperties(next, node, state, sharedMemo, depth)
        }
        val isArrSchema = (node.typeMask and TYPE_ARRAY) != 0 || (node.typeMask == 0 && node.declaresArrayMembers)
        if (isArrSchema && next is JsonArray) {
            next = coerceArrayItems(next, node, state, sharedMemo, depth)
        }
        return next
    }

    private fun coerceUnion(
        node: CompiledNode,
        value: JsonElement,
        branches: List<CompiledNode>,
        constStrings: Set<String>?,
        tagged: TaggedUnionDispatch?,
        typeBuckets: TypeBucketUnionDispatch?,
        isOneOf: Boolean,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonElement {
        if (constStrings != null) {
            if (value is JsonPrimitive && value.isString && value.content in constStrings) return value
            val coerced = coercePrimitive(value, "string")
            if (coerced is JsonPrimitive && coerced.isString && coerced.content in constStrings) {
                if (!node.hasSiblingConstraintsBesidesUnion || passes(node, coerced, sharedMemo = sharedMemo)) {
                    return coerced
                }
            }
            return value
        }
        if (state == null) {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = false)
            val searchBranches = taggedCandidates ?: branches
            val initialPassBranches = if (taggedCandidates == null && typeBuckets != null) {
                typeBuckets.candidatesFor(value).asList()
            } else {
                searchBranches
            }
            for (branch in initialPassBranches) {
                if (passes(branch, value, sharedMemo = sharedMemo)) return value
            }
            for (branch in searchBranches) {
                val coerced = coerceTypes(value, branch, null, sharedMemo, depth + 1)
                if (passes(branch, coerced, sharedMemo = sharedMemo)) {
                    if (!isOneOf || branches.size <= 1) return coerced
                    var matchCount = 0
                    for (b in branches) {
                        if (passes(b, coerced, sharedMemo = sharedMemo)) {
                            matchCount++
                            if (matchCount > 1) break
                        }
                    }
                    if (matchCount == 1) return coerced
                }
            }
            return value
        }
        val unionStage = if (isOneOf) CoercionState.STAGE_UNION_ONE else CoercionState.STAGE_UNION_ANY
        state.lookupCoerceUnion(node, isOneOf, value)?.let { return it }
        if (!state.enterCoerce(node, value, unionStage)) return value
        val cutsBefore = state.cuts
        return try {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = false)
            val searchBranches = taggedCandidates ?: branches
            val initialPassBranches = if (taggedCandidates == null && typeBuckets != null) {
                typeBuckets.candidatesFor(value).asList()
            } else {
                searchBranches
            }
            for (branch in initialPassBranches) {
                if (passes(branch, value, sharedMemo = sharedMemo)) {
                    if (state.cuts == cutsBefore) state.storeCoerceUnion(node, isOneOf, value, value)
                    return value
                }
            }
            for (branch in searchBranches) {
                val coerced = coerceTypes(value, branch, state, sharedMemo, depth + 1)
                if (passes(branch, coerced, sharedMemo = sharedMemo)) {
                    val uniqueOk = if (!isOneOf || branches.size <= 1) {
                        true
                    } else {
                        var matchCount = 0
                        for (b in branches) {
                            if (passes(b, coerced, sharedMemo = sharedMemo)) {
                                matchCount++
                                if (matchCount > 1) break
                            }
                        }
                        matchCount == 1
                    }
                    if (uniqueOk) {
                        if (state.cuts == cutsBefore) state.storeCoerceUnion(node, isOneOf, value, coerced)
                        return coerced
                    }
                }
            }
            if (state.cuts == cutsBefore) state.storeCoerceUnion(node, isOneOf, value, value)
            value
        } finally {
            state.leaveCoerce(node, value, unionStage)
        }
    }

    private fun coerceObjectProperties(
        value: JsonObject,
        node: CompiledNode,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonObject {
        val props = node.properties
        val patProps = node.patternProperties
        val addl = node.additionalPropertiesNode
        if (props == null && patProps == null && addl == null) return value
        val memoOverlap = state != null && hasPropOverlap(node)
        if (memoOverlap) {
            (state.lookupCoerceObj(node, value) as? JsonObject)?.let { return it }
            if (!state.enterCoerce(node, value, CoercionState.STAGE_OBJ)) return value
        }
        val cutsBefore = state?.cuts ?: 0
        try {
            val pKeys = node.propKeys
            val pNodes = node.propNodes
            if (pKeys != null && pNodes != null && patProps == null && addl == null &&
                (pKeys.size <= 16 || pKeys.size <= value.size * 2)
            ) {
                var changedIdx = -1
                var changedVal: JsonElement? = null
                for (i in pKeys.indices) {
                    val orig = value[pKeys[i]] ?: continue
                    val next = coerceTypes(orig, pNodes[i], state, sharedMemo, depth + 1)
                    if (next !== orig) {
                        changedIdx = i
                        changedVal = next
                        break
                    }
                }
                if (changedIdx < 0) return value
                val out = LinkedHashMap<String, JsonElement>(value.size * 2)
                out.putAll(value)
                out[pKeys[changedIdx]] = changedVal!!
                for (i in (changedIdx + 1) until pKeys.size) {
                    val k = pKeys[i]
                    val orig = out[k] ?: continue
                    val next = coerceTypes(orig, pNodes[i], state, sharedMemo, depth + 1)
                    if (next !== orig) out[k] = next
                }
                return JsonObject(out)
            }
            var out: LinkedHashMap<String, JsonElement>? = null
            var idx = 0
            for ((key, v) in value) {
                var next = v
                var matched = false
                if (props != null) {
                    val propNode = props[key]
                    if (propNode != null) {
                        matched = true
                        next = coerceTypes(next, propNode, state, sharedMemo, depth + 1)
                    }
                }
                if (patProps != null) {
                    for ((regex, ps) in patProps) {
                        if (regex.containsMatchIn(key)) {
                            matched = true
                            next = coerceTypes(next, ps, state, sharedMemo, depth + 1)
                        }
                    }
                }
                if (!matched && addl != null) {
                    next = coerceTypes(next, addl, state, sharedMemo, depth + 1)
                }
                if (out != null) {
                    out[key] = next
                } else if (next !== v) {
                    out = copyPrefixEntries(value, idx)
                    out[key] = next
                }
                idx++
            }
            val res = if (out != null) JsonObject(out) else value
            if (memoOverlap && state.cuts == cutsBefore) state.storeCoerceObj(node, value, res)
            return res
        } finally {
            if (memoOverlap) state.leaveCoerce(node, value, CoercionState.STAGE_OBJ)
        }
    }

    private fun coerceArrayItems(
        value: JsonArray,
        node: CompiledNode,
        state: CoercionState?,
        sharedMemo: CheckMemo? = null,
        depth: Int = 0,
    ): JsonArray {
        var out: ArrayList<JsonElement>? = null
        for (idx in value.indices) {
            val item = value[idx]
            val itemNode = itemNodeAt(node, idx)
            val next = if (itemNode != null) coerceTypes(item, itemNode, state, sharedMemo, depth + 1) else item
            if (out != null) {
                out.add(next)
            } else if (next !== item) {
                out = ArrayList<JsonElement>(value.size)
                for (j in 0 until idx) out.add(value[j])
                out.add(next)
            }
        }
        return if (out != null) JsonArray(out) else value
    }

    private fun copyPrefixEntries(source: JsonObject, count: Int): LinkedHashMap<String, JsonElement> {
        val map = LinkedHashMap<String, JsonElement>(source.size)
        var i = 0
        for ((k, v) in source) {
            if (i >= count) break
            map[k] = v
            i++
        }
        return map
    }
}

private fun computeTypeMask(types: List<String>): Int {
    var mask = 0
    for (t in types) {
        mask = mask or when (t) {
            "null" -> TYPE_NULL
            "boolean" -> TYPE_BOOLEAN
            "string" -> TYPE_STRING
            "number" -> TYPE_NUMBER
            "integer" -> TYPE_INTEGER
            "array" -> TYPE_ARRAY
            "object" -> TYPE_OBJECT
            else -> 0
        }
    }
    return mask
}

private fun matchesPartitionedEnum(node: CompiledNode, value: JsonElement): Boolean = when (value) {
    is JsonNull -> node.enumHasNull
    is JsonPrimitive -> {
        if (value.isString) {
            node.enumMixedStrings?.contains(value.content) == true
        } else {
            val raw = value.content
            if (isJsonBooleanLiteral(raw)) {
                if (raw.length == 4) node.enumHasTrue else node.enumHasFalse
            } else {
                val lv = parseLongFast(raw)
                if (lv != null) {
                    node.enumLongSet?.contains(lv) == true
                } else {
                    val dv = value.doubleOrNull
                    if (dv == null || !dv.isFinite()) {
                        false
                    } else {
                        val normD = if (dv == 0.0) 0.0 else dv
                        if (floor(normD) == normD && normD >= NEG_TWO_POW_63_DOUBLE && normD < TWO_POW_63_DOUBLE) {
                            node.enumLongSet?.contains(normD.toLong()) == true
                        } else {
                            node.enumDoubleSet?.contains(normD) == true
                        }
                    }
                }
            }
        }
    }
    else -> node.enumNonPrimitiveSet?.contains(CanonicalJsonKey(value)) == true
}

private fun matchesTypeMask(value: JsonElement, mask: Int, strictInteger: Boolean): Boolean = when (value) {
    is JsonNull -> (mask and TYPE_NULL) != 0
    is JsonArray -> (mask and TYPE_ARRAY) != 0
    is JsonObject -> (mask and TYPE_OBJECT) != 0
    is JsonPrimitive -> {
        if (value.isString) {
            (mask and TYPE_STRING) != 0
        } else {
            val raw = value.content
            if (isJsonBooleanLiteral(raw)) {
                (mask and TYPE_BOOLEAN) != 0
            } else {
                val allowNumber = (mask and TYPE_NUMBER) != 0
                val allowInteger = (mask and TYPE_INTEGER) != 0
                if (!allowNumber && !allowInteger) {
                    false
                } else if (parseLongFast(raw) != null) {
                    true
                } else {
                    val d = value.doubleOrNull
                    if (d == null || !d.isFinite()) {
                        false
                    } else if (allowNumber) {
                        true
                    } else {
                        // Integer schema with floating-point literal (e.g. 1.0): valid in check(),
                        // but if strictInteger is set for parse(coerce=true), fall through to normalize 1.0 -> 1.
                        !strictInteger && floor(d) == d
                    }
                }
            }
        }
    }
}

private class CanonicalJsonKey(val element: JsonElement) {
    private val hash: Int = canonicalJsonHash(element)

    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        other is CanonicalJsonKey && jsonDeepEqual(element, other.element)
}

private fun canonicalJsonHash(el: JsonElement): Int = when (el) {
    is JsonNull -> 0
    is JsonPrimitive -> {
        if (el.isString) {
            31 + el.content.hashCode()
        } else {
            val raw = el.content
            if (isJsonBooleanLiteral(raw)) {
                if (raw.length == 4) 1231 else 1237
            } else {
                val l = parseLongFast(raw)
                if (l != null) {
                    if (l > MAX_EXACT_DOUBLE_LONG || l < -MAX_EXACT_DOUBLE_LONG) {
                        l.hashCode()
                    } else {
                        val d = if (l == 0L) 0.0 else l.toDouble()
                        d.toBits().hashCode()
                    }
                } else {
                    val d = el.doubleOrNull
                    if (d != null && d.isFinite()) {
                        val normalized = if (d == 0.0) 0.0 else d
                        if ((normalized > MAX_EXACT_DOUBLE_LONG.toDouble() || normalized < -MAX_EXACT_DOUBLE_LONG.toDouble()) &&
                            normalized >= NEG_TWO_POW_63_DOUBLE && normalized < TWO_POW_63_DOUBLE
                        ) {
                            // Every IEEE 754 Double with |d| > 2^53 is an exact integer; match Long.hashCode()
                            normalized.toLong().hashCode()
                        } else {
                            normalized.toBits().hashCode()
                        }
                    } else {
                        raw.hashCode()
                    }
                }
            }
        }
    }
    is JsonArray -> {
        var h = 1
        for (item in el) h = 31 * h + canonicalJsonHash(item)
        h
    }
    is JsonObject -> {
        // Order-independent hash for object key-value pairs
        var h = 0
        for ((k, v) in el) h += k.hashCode() xor (31 * canonicalJsonHash(v))
        h
    }
}

private fun hasUniqueItems(array: JsonArray): Boolean {
    val size = array.size
    if (size <= 1) return true
    if (size == 2) return !jsonDeepEqual(array[0], array[1])
    if (size <= 4) {
        for (i in 0 until size - 1) {
            val a = array[i]
            for (j in i + 1 until size) {
                if (jsonDeepEqual(a, array[j])) return false
            }
        }
        return true
    }

    // Fast path for homogeneous string arrays (zero CanonicalJsonKey boxing)
    val first = array[0]
    if (first is JsonPrimitive && first.isString) {
        val seenStrings = HashSet<String>(size * 2)
        seenStrings.add(first.content)
        for (i in 1 until size) {
            val item = array[i]
            if (item is JsonPrimitive && item.isString) {
                if (!seenStrings.add(item.content)) return false
            } else {
                // Mixed array: promote seen strings into CanonicalJsonKey set cleanly
                val seen = HashSet<CanonicalJsonKey>(size * 2)
                for (j in 0 until i) seen.add(CanonicalJsonKey(array[j]))
                for (j in i until size) {
                    if (!seen.add(CanonicalJsonKey(array[j]))) return false
                }
                return true
            }
        }
        return true
    }

    // Fast path for homogeneous integer arrays (zero CanonicalJsonKey boxing)
    if (first is JsonPrimitive && !first.isString && first !is JsonNull) {
        val firstLong = parseLongFast(first.content)
        if (firstLong != null) {
            val seenLongs = HashSet<Long>(size * 2)
            seenLongs.add(firstLong)
            for (i in 1 until size) {
                val item = array[i]
                val lv = if (item is JsonPrimitive && !item.isString && item !is JsonNull) {
                    parseLongFast(item.content)
                } else {
                    null
                }
                if (lv != null) {
                    if (!seenLongs.add(lv)) return false
                } else {
                    val seen = HashSet<CanonicalJsonKey>(size * 2)
                    for (j in 0 until i) seen.add(CanonicalJsonKey(array[j]))
                    for (j in i until size) {
                        if (!seen.add(CanonicalJsonKey(array[j]))) return false
                    }
                    return true
                }
            }
            return true
        }
    }

    val seen = HashSet<CanonicalJsonKey>(size * 2)
    for (item in array) {
        if (!seen.add(CanonicalJsonKey(item))) return false
    }
    return true
}

/**
 * Compiles a JSON Schema object or boolean into a [SchemaValidator].
 */
public fun compileSchema(
    schema: JsonElement,
    options: CompileOptions = CompileOptions(),
): SchemaValidator = SchemaValidator(schema, options)

private fun extractTypes(schema: JsonObject): List<String> {
    return when (val t = schema["type"]) {
        is JsonPrimitive -> if (t.isString) listOf(t.content) else emptyList()
        is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        else -> emptyList()
    }
}

private fun describeJsonType(value: JsonElement): String = when {
    value is JsonNull -> "null"
    value is JsonArray -> "array"
    value is JsonObject -> "object"
    value is JsonPrimitive && value.isString -> "string"
    value is JsonPrimitive && value.booleanOrNull != null -> "boolean"
    value is JsonPrimitive && value.longOrNull != null -> "integer"
    value is JsonPrimitive && value.doubleOrNull != null -> "number"
    else -> "unknown"
}

/**
 * O(1) UTF-16 length fast-path before falling back to O(L) surrogate-pair counting.
 * Since each Unicode code point occupies 1 or 2 UTF-16 code units, `((len + 1) shr 1) <= cpCount <= len`.
 */
private fun checkStringLength(text: String, minLen: Long?, maxLen: Long?): Boolean {
    val utf16Len = text.length.toLong()
    val minPossibleCp = (utf16Len + 1L) shr 1
    if (minLen != null && utf16Len < minLen) return false
    if (maxLen != null && minPossibleCp > maxLen) return false
    val needExactMin = minLen != null && minPossibleCp < minLen
    val needExactMax = maxLen != null && utf16Len > maxLen
    if (!needExactMin && !needExactMax) return true
    val cpCount = countCodePoints(text).toLong()
    if (minLen != null && cpCount < minLen) return false
    if (maxLen != null && cpCount > maxLen) return false
    return true
}

private fun extractConstStringUnion(branches: List<CompiledNode>, exactOnce: Boolean): Set<String>? {
    if (branches.size < 3) return null
    val counts = HashMap<String, Int>(branches.size * 2)
    for (b in branches) {
        if (b.boolSchema != null || b.ref != null || !b.hasConst || b.enumValues != null ||
            b.minLength != null || b.maxLength != null || b.patternCompiled != null || b.formatChecker != null ||
            b.hasNumericBounds || b.hasArrayConstraints || b.hasObjectConstraints || b.hasCombinators
        ) {
            return null
        }
        if (b.typeMask != 0 && (b.typeMask and TYPE_STRING) == 0) return null
        val cv = b.constValue as? JsonPrimitive ?: return null
        if (!cv.isString) return null
        counts[cv.content] = (counts[cv.content] ?: 0) + 1
    }
    return if (!exactOnce) {
        counts.keys
    } else {
        HashSet<String>(counts.size * 2).apply {
            for ((k, c) in counts) if (c == 1) add(k)
        }
    }
}

private class BranchTagInfo(
    val requiredKeys: HashSet<String> = HashSet(),
    val propTags: HashMap<String, Set<String>> = HashMap(),
    var effectiveTypeMask: Int = 0,
    var impossible: Boolean = false,
)

private fun extractStringTags(propNode: CompiledNode, visited: MutableSet<CompiledNode>): Set<String>? {
    if (!visited.add(propNode)) return null
    if (propNode.boolSchema != null) return null
    var result: Set<String>? = null
    if (propNode.hasConst) {
        val cv = propNode.constValue as? JsonPrimitive ?: return null
        if (!cv.isString) return null
        result = setOf(cv.content)
    }
    val enumStr = propNode.enumStringSet
    if (enumStr != null && enumStr.isNotEmpty()) {
        result = if (result == null) enumStr else result.intersect(enumStr)
    }
    if (propNode.ref != null) {
        val target = propNode.resolvedRef ?: return null
        val refTags = extractStringTags(target, visited)
        if (refTags != null) {
            result = if (result == null) refTags else result.intersect(refTags)
        }
    }
    propNode.allOf?.forEach { sub ->
        val subTags = extractStringTags(sub, visited)
        if (subTags != null) {
            result = if (result == null) subTags else result.intersect(subTags)
        }
    }
    return result?.takeIf { it.isNotEmpty() }
}

private fun collectBranchTagInfo(
    root: CompiledNode,
    info: BranchTagInfo,
    visited: MutableSet<CompiledNode>,
) {
    val stack = ArrayDeque<CompiledNode>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        if (!visited.add(node)) continue
        val bs = node.boolSchema
        if (bs != null) {
            if (!bs) {
                info.impossible = true
                return
            }
            continue
        }
        if (node.typeMask != 0) {
            info.effectiveTypeMask = if (info.effectiveTypeMask == 0) node.typeMask else (info.effectiveTypeMask and node.typeMask)
            if ((info.effectiveTypeMask and TYPE_OBJECT) == 0) {
                info.impossible = true
                return
            }
        }
        for (req in node.requiredList) {
            info.requiredKeys.add(req)
        }
        node.properties?.forEach { (key, propNode) ->
            val tags = extractStringTags(propNode, HashSet())
            if (tags != null) {
                val prev = info.propTags[key]
                info.propTags[key] = if (prev == null) tags else prev.intersect(tags)
            }
        }
        if (node.ref != null) {
            val target = node.resolvedRef
            if (target == null) {
                info.impossible = true
                return
            }
            stack.addLast(target)
        }
        node.allOf?.let { members ->
            for (i in members.lastIndex downTo 0) stack.addLast(members[i])
        }
    }
}

private fun extractTaggedUnionDispatch(branches: List<CompiledNode>): TaggedUnionDispatch? {
    if (branches.size < 2) return null
    val infos = ArrayList<BranchTagInfo>(branches.size)
    var allRequireObject = true
    for (b in branches) {
        val info = BranchTagInfo()
        collectBranchTagInfo(b, info, HashSet())
        if (info.impossible || info.requiredKeys.isEmpty() || info.propTags.isEmpty()) return null
        if (info.effectiveTypeMask != TYPE_OBJECT) allRequireObject = false
        infos.add(info)
    }

    val firstInfo = infos[0]
    var bestKey: String? = null
    var bestByTag: HashMap<String, MutableList<CompiledNode>>? = null
    for (candidateKey in firstInfo.requiredKeys) {
        if (firstInfo.propTags[candidateKey].isNullOrEmpty()) continue
        val byTag = HashMap<String, MutableList<CompiledNode>>(branches.size * 2)
        var allTagged = true
        for (i in branches.indices) {
            val info = infos[i]
            if (candidateKey !in info.requiredKeys) {
                allTagged = false
                break
            }
            val tags = info.propTags[candidateKey]
            if (tags.isNullOrEmpty()) {
                allTagged = false
                break
            }
            for (tag in tags) {
                byTag.getOrPut(tag) { ArrayList(1) }.add(branches[i])
            }
        }
        if (allTagged && byTag.size >= 2) {
            if (bestByTag == null || byTag.size > bestByTag.size) {
                bestKey = candidateKey
                bestByTag = byTag
            }
        }
    }
    return if (bestKey != null && bestByTag != null) {
        TaggedUnionDispatch(bestKey, bestByTag, allRequireObject)
    } else {
        null
    }
}

private fun jsonElementTypeMask(value: JsonElement): Int = when (value) {
    is JsonNull -> TYPE_NULL
    is JsonArray -> TYPE_ARRAY
    is JsonObject -> TYPE_OBJECT
    is JsonPrimitive -> when {
        value.isString -> TYPE_STRING
        isJsonBooleanLiteral(value.content) -> TYPE_BOOLEAN
        else -> TYPE_NUMBER or TYPE_INTEGER
    }
}

private fun formatNumericBound(longVal: Long?, doubleVal: Double): String =
    if (longVal != null && (longVal > MAX_EXACT_DOUBLE_LONG || longVal < -MAX_EXACT_DOUBLE_LONG)) {
        longVal.toString()
    } else {
        doubleVal.toString()
    }

private fun normalizeNumericSubtypeMask(mask: Int): Int =
    if ((mask and TYPE_NUMBER) != 0) mask or TYPE_INTEGER else mask

private fun localBranchTypeMask(node: CompiledNode): Int {
    node.boolSchema?.let { return if (it) ALL_TYPES_MASK else 0 }
    var mask = if (node.typeMask != 0) normalizeNumericSubtypeMask(node.typeMask) else ALL_TYPES_MASK
    if (node.hasConst) {
        mask = mask and jsonElementTypeMask(node.constValue!!)
        if (mask == 0) return 0
    }
    if (node.enumStringSet != null) {
        mask = mask and TYPE_STRING
        if (mask == 0) return 0
    } else if (node.enumValues != null) {
        var enumMask = 0
        for (v in node.enumValues) enumMask = enumMask or jsonElementTypeMask(v)
        mask = mask and enumMask
        if (mask == 0) return 0
    }
    return mask
}

/**
 * Computes a sound upper-bound JSON type bitmask for [root] in strictly `O(V + E)` time:
 * - Acyclic DAGs (including deep shared `$defs` diamonds) resolve in a single memoized DFS pass.
 * - Cyclic same-value graphs bail immediately to a 7-bit greatest-fixed-point worklist solver
 *   (`<= 7 * (V + E)` total work), eliminating exponential `O(2^D)` blowup on both DAGs and cycles.
 */
private fun effectiveBranchTypeMask(root: CompiledNode, memo: MutableMap<CompiledNode, Int>): Int {
    memo[root]?.let { return it }
    val inStack = HashSet<CompiledNode>()
    var sawCycle = false

    fun dfs(node: CompiledNode): Int {
        memo[node]?.let { return it }
        if (!inStack.add(node)) {
            sawCycle = true
            return ALL_TYPES_MASK
        }
        var mask = localBranchTypeMask(node)
        if (mask != 0) {
            node.resolvedRef?.let { target ->
                mask = mask and dfs(target)
                if (sawCycle) {
                    inStack.remove(node)
                    return ALL_TYPES_MASK
                }
            }
        }
        if (mask != 0) {
            val allOf = node.allOf
            if (allOf != null) {
                for (i in allOf.indices) {
                    mask = mask and dfs(allOf[i])
                    if (sawCycle) {
                        inStack.remove(node)
                        return ALL_TYPES_MASK
                    }
                    if (mask == 0) break
                }
            }
        }
        if (mask != 0) {
            val anyOf = node.anyOf
            if (anyOf != null) {
                var subMask = 0
                for (i in anyOf.indices) {
                    subMask = subMask or dfs(anyOf[i])
                    if (sawCycle) {
                        inStack.remove(node)
                        return ALL_TYPES_MASK
                    }
                    if (subMask == ALL_TYPES_MASK) break
                }
                mask = mask and subMask
            }
        }
        if (mask != 0) {
            val oneOf = node.oneOf
            if (oneOf != null) {
                var subMask = 0
                for (i in oneOf.indices) {
                    subMask = subMask or dfs(oneOf[i])
                    if (sawCycle) {
                        inStack.remove(node)
                        return ALL_TYPES_MASK
                    }
                    if (subMask == ALL_TYPES_MASK) break
                }
                mask = mask and subMask
            }
        }
        inStack.remove(node)
        memo[node] = mask
        return mask
    }

    val result = dfs(root)
    return if (!sawCycle) result else computeCyclicBranchTypeMasksGfp(root, memo)
}

private fun computeCyclicBranchTypeMasksGfp(
    root: CompiledNode,
    memo: MutableMap<CompiledNode, Int>,
): Int {
    val nodes = ArrayList<CompiledNode>()
    val idxByNode = HashMap<CompiledNode, Int>()
    val collectQueue = ArrayDeque<CompiledNode>()

    fun enqueueNode(n: CompiledNode) {
        if (n in memo || n in idxByNode) return
        idxByNode[n] = nodes.size
        nodes.add(n)
        collectQueue.addLast(n)
    }

    enqueueNode(root)
    while (collectQueue.isNotEmpty()) {
        val n = collectQueue.removeFirst()
        n.resolvedRef?.let(::enqueueNode)
        n.allOf?.forEach(::enqueueNode)
        n.anyOf?.forEach(::enqueueNode)
        n.oneOf?.forEach(::enqueueNode)
    }

    val count = nodes.size
    if (count == 0) return memo[root] ?: ALL_TYPES_MASK

    val localMasks = IntArray(count)
    val curMasks = IntArray(count)
    val dependents = Array(count) { ArrayList<Int>(2) }

    fun addEdge(fromIdx: Int, child: CompiledNode) {
        val childIdx = idxByNode[child]
        if (childIdx != null) dependents[childIdx].add(fromIdx)
    }

    for (i in 0 until count) {
        val n = nodes[i]
        val lm = localBranchTypeMask(n)
        localMasks[i] = lm
        curMasks[i] = lm
        n.resolvedRef?.let { addEdge(i, it) }
        n.allOf?.forEach { addEdge(i, it) }
        n.anyOf?.forEach { addEdge(i, it) }
        n.oneOf?.forEach { addEdge(i, it) }
    }

    fun maskOf(child: CompiledNode): Int {
        memo[child]?.let { return it }
        val idx = idxByNode[child] ?: return ALL_TYPES_MASK
        return curMasks[idx]
    }

    val worklist = ArrayDeque<Int>(count)
    val inQueue = BooleanArray(count) { true }
    for (i in 0 until count) worklist.addLast(i)

    while (worklist.isNotEmpty()) {
        val i = worklist.removeFirst()
        inQueue[i] = false
        val n = nodes[i]
        var next = localMasks[i] and curMasks[i]
        if (next != 0) {
            n.resolvedRef?.let { next = next and maskOf(it) }
        }
        if (next != 0) {
            val allOf = n.allOf
            if (allOf != null) {
                for (j in allOf.indices) {
                    next = next and maskOf(allOf[j])
                    if (next == 0) break
                }
            }
        }
        if (next != 0) {
            val anyOf = n.anyOf
            if (anyOf != null) {
                var sub = 0
                for (j in anyOf.indices) {
                    sub = sub or maskOf(anyOf[j])
                    if (sub == ALL_TYPES_MASK) break
                }
                next = next and sub
            }
        }
        if (next != 0) {
            val oneOf = n.oneOf
            if (oneOf != null) {
                var sub = 0
                for (j in oneOf.indices) {
                    sub = sub or maskOf(oneOf[j])
                    if (sub == ALL_TYPES_MASK) break
                }
                next = next and sub
            }
        }
        if (next != curMasks[i]) {
            curMasks[i] = next
            val deps = dependents[i]
            for (d in deps.indices) {
                val depIdx = deps[d]
                if (!inQueue[depIdx]) {
                    inQueue[depIdx] = true
                    worklist.addLast(depIdx)
                }
            }
        }
    }

    for (i in 0 until count) {
        memo[nodes[i]] = curMasks[i]
    }
    return curMasks[0]
}

private fun extractTypeBucketUnionDispatch(
    branches: List<CompiledNode>,
    typeMaskMemo: MutableMap<CompiledNode, Int>,
): TypeBucketUnionDispatch? {
    if (branches.size < 2) return null
    val buckets = Array(6) { ArrayList<CompiledNode>(branches.size) }
    for (b in branches) {
        val m = effectiveBranchTypeMask(b, typeMaskMemo)
        if (m == 0) continue
        if ((m and TYPE_NULL) != 0) buckets[0].add(b)
        if ((m and TYPE_BOOLEAN) != 0) buckets[1].add(b)
        if ((m and TYPE_STRING) != 0) buckets[2].add(b)
        if ((m and (TYPE_NUMBER or TYPE_INTEGER)) != 0) buckets[3].add(b)
        if ((m and TYPE_ARRAY) != 0) buckets[4].add(b)
        if ((m and TYPE_OBJECT) != 0) buckets[5].add(b)
    }
    var reducesWork = false
    for (i in buckets.indices) {
        if (buckets[i].size < branches.size) {
            reducesWork = true
            break
        }
    }
    if (!reducesWork) return null
    return TypeBucketUnionDispatch(Array(6) { i -> buckets[i].toTypedArray() })
}

private fun countCodePoints(text: String): Int {
    var count = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        i += if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return count
}

private fun convertLiteral(literal: JsonElement, value: JsonElement): JsonElement {
    if (jsonDeepEqual(literal, value)) return value
    if (literal !is JsonPrimitive) return value
    val candidate = when {
        literal is JsonNull -> tryToNull(value)
        literal.isString -> tryToString(value)
        literal.booleanOrNull != null -> tryToBoolean(value)
        literal.longOrNull != null -> tryToInteger(value)
        literal.doubleOrNull != null -> tryToNumber(value)
        else -> null
    }
    return if (candidate != null && jsonDeepEqual(candidate, literal)) candidate else value
}

private fun tryToString(value: JsonElement): JsonPrimitive? = when {
    value is JsonNull -> JsonPrimitive("null")
    value is JsonPrimitive && value.isString -> value
    value is JsonPrimitive -> JsonPrimitive(value.content)
    else -> null
}

private fun tryToNumber(value: JsonElement): JsonPrimitive? {
    if (value is JsonNull) return JsonPrimitive(0)
    if (value !is JsonPrimitive) return null
    if (!value.isString) {
        value.booleanOrNull?.let { return JsonPrimitive(if (it) 1 else 0) }
        value.longOrNull?.let { return value }
        value.doubleOrNull?.takeIf { it.isFinite() }?.let { return value }
        return null
    }
    val text = value.content.trim()
    if (text.isEmpty()) return JsonPrimitive(0)
    text.toLongOrNull()?.let { return JsonPrimitive(it) }
    text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return JsonPrimitive(it) }
    return when (text.lowercase()) {
        "true" -> JsonPrimitive(1)
        "false" -> JsonPrimitive(0)
        else -> null
    }
}

private fun doubleFitsLong(d: Double): Boolean =
    d.isFinite() && d >= NEG_TWO_POW_63_DOUBLE && d < TWO_POW_63_DOUBLE

private fun tryToInteger(value: JsonElement): JsonPrimitive? {
    val num = tryToNumber(value) ?: return null
    if (num.longOrNull != null) return num
    val d = num.doubleOrNull ?: return null
    val t = truncate(d)
    if (!doubleFitsLong(t)) return null
    return JsonPrimitive(t.toLong())
}

private fun tryToBoolean(value: JsonElement): JsonPrimitive? {
    if (value is JsonNull) return JsonPrimitive(false)
    if (value !is JsonPrimitive) return null
    if (!value.isString) {
        value.booleanOrNull?.let { return value }
        val d = value.doubleOrNull ?: return null
        return when (d) {
            0.0 -> JsonPrimitive(false)
            1.0 -> JsonPrimitive(true)
            else -> null
        }
    }
    return when (value.content.lowercase()) {
        "true", "1" -> JsonPrimitive(true)
        "false", "0" -> JsonPrimitive(false)
        else -> null
    }
}

private fun tryToNull(value: JsonElement): JsonNull? {
    if (value is JsonNull) return JsonNull
    if (value !is JsonPrimitive) return null
    if (!value.isString) {
        if (value.booleanOrNull == false || value.doubleOrNull == 0.0) return JsonNull
        return null
    }
    return when (value.content.lowercase()) {
        "", "0", "null", "undefined" -> JsonNull
        else -> null
    }
}

private fun coercePrimitive(value: JsonElement, type: String): JsonElement = when (type) {
    "number" -> {
        if (value is JsonNull) JsonPrimitive(0)
        else if (value is JsonPrimitive && value.isString && value.content.trim().isNotEmpty()) {
            val trimmed = value.content.trim()
            trimmed.toLongOrNull()?.let { JsonPrimitive(it) }
                ?: trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
                ?: value
        } else if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) {
            JsonPrimitive(if (value.booleanOrNull == true) 1 else 0)
        } else {
            value
        }
    }
    "integer" -> {
        if (value is JsonNull) JsonPrimitive(0)
        else if (value is JsonPrimitive && value.isString && value.content.trim().isNotEmpty()) {
            val trimmed = value.content.trim()
            trimmed.toLongOrNull()?.let { JsonPrimitive(it) }
                ?: trimmed.toDoubleOrNull()?.takeIf { doubleFitsLong(it) && floor(it) == it }?.let { JsonPrimitive(it.toLong()) }
                ?: value
        } else if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) {
            JsonPrimitive(if (value.booleanOrNull == true) 1 else 0)
        } else {
            value
        }
    }
    "boolean" -> when {
        value is JsonNull -> JsonPrimitive(false)
        value is JsonPrimitive && value.isString && value.content == "true" -> JsonPrimitive(true)
        value is JsonPrimitive && value.isString && value.content == "false" -> JsonPrimitive(false)
        value is JsonPrimitive && !value.isString && value.doubleOrNull == 1.0 -> JsonPrimitive(true)
        value is JsonPrimitive && !value.isString && value.doubleOrNull == 0.0 -> JsonPrimitive(false)
        else -> value
    }
    "string" -> when {
        value is JsonNull -> JsonPrimitive("")
        value is JsonPrimitive && !value.isString -> JsonPrimitive(value.content)
        else -> value
    }
    "null" -> when {
        value is JsonPrimitive && value.isString && value.content.isEmpty() -> JsonNull
        value is JsonPrimitive && !value.isString && (value.booleanOrNull == false || value.doubleOrNull == 0.0) -> JsonNull
        else -> value
    }
    else -> value
}

/**
 * Allocation-free RFC 8259 JSON number grammar check used on the slow path when a finite-precision
 * `Double` overflows to +/-Infinity (e.g. `1e400`), ensuring non-number tokens like `"Infinity"` or
 * `"NaN"` are never treated as JSON numbers.
 */
private fun isJsonNumberLiteral(raw: String): Boolean {
    val len = raw.length
    if (len == 0) return false
    var i = 0
    if (raw[i] == '-') {
        i++
        if (i >= len) return false
    }
    val c0 = raw[i]
    if (c0 == '0') {
        i++
        if (i < len && raw[i] in '0'..'9') return false
    } else if (c0 in '1'..'9') {
        i++
        while (i < len && raw[i] in '0'..'9') i++
    } else {
        return false
    }
    if (i < len && raw[i] == '.') {
        i++
        if (i >= len || raw[i] !in '0'..'9') return false
        while (i < len && raw[i] in '0'..'9') i++
    }
    if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
        i++
        if (i < len && (raw[i] == '+' || raw[i] == '-')) i++
        if (i >= len || raw[i] !in '0'..'9') return false
        while (i < len && raw[i] in '0'..'9') i++
    }
    return i == len
}
