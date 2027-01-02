package dev.pik.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.floor

internal const val MAX_EXACT_DOUBLE_LONG: Long = 1L shl 53
internal const val NEG_TWO_POW_63_DOUBLE: Double = -9223372036854775808.0
internal const val TWO_POW_63_DOUBLE: Double = 9223372036854775808.0

internal fun isJsonBooleanLiteral(raw: String): Boolean =
    (raw.length == 4 && raw == "true") || (raw.length == 5 && raw == "false")

internal fun parseLongFast(s: String): Long? {
    val len = s.length
    if (len == 0 || len > 20) return null
    var i = 0
    val neg = s[0] == '-'
    if (neg) {
        if (len == 1) return null
        i = 1
    }
    val limit = if (neg) Long.MIN_VALUE else -Long.MAX_VALUE
    val multMin = limit / 10L
    var result = 0L
    while (i < len) {
        val d = s[i].code - '0'.code
        if (d !in 0..9) return null
        if (result < multMin) return null
        result *= 10L
        if (result < limit + d) return null
        result -= d
        i++
    }
    return if (neg) result else -result
}

/**
 * Exact mathematical equality between a 64-bit signed [Long] and an IEEE 754 [Double],
 * avoiding precision loss above 2^53 and saturation at 2^63 (`Long.MAX_VALUE`).
 */
internal fun longEqualsDouble(l: Long, d: Double): Boolean {
    if (!d.isFinite()) return false
    if (d < NEG_TWO_POW_63_DOUBLE || d >= TWO_POW_63_DOUBLE) return false
    if (floor(d) != d) return false
    return d.toLong() == l
}

/**
 * Exact mathematical comparison between a 64-bit signed [Long] and a finite IEEE 754 [Double],
 * avoiding precision loss above 2^53 and saturation at 2^63 (`Long.MAX_VALUE`).
 * Returns `< 0` if `l < d`, `0` if `l == d`, `> 0` if `l > d`.
 */
internal fun compareLongToDouble(l: Long, d: Double): Int {
    if (d < NEG_TWO_POW_63_DOUBLE) return 1
    if (d >= TWO_POW_63_DOUBLE) return -1
    val f = floor(d)
    val fl = f.toLong()
    return when {
        l < fl -> -1
        l > fl -> 1
        d == f -> 0
        else -> -1
    }
}

/**
 * Policy for handling unresolved `$ref` pointers during schema compilation/validation.
 */
public enum class UnresolvedRefPolicy {
    /** Throw [IllegalArgumentException] when a `$ref` cannot be resolved. */
    THROW,
    /** Compile unresolved `$ref` as always-failing (`false`), rejecting only values reaching it. */
    REJECT,
}

/**
 * One validation failure with JSON Pointer path ("" for root), failing keyword, and message.
 */
public data class ValidationError(
    val path: String,
    val keyword: String,
    val message: String,
)

/**
 * Result of validating or parsing a JSON value against a schema.
 */
public sealed interface ParseResult<out T> {
    public data class Ok<T>(val value: T) : ParseResult<T>
    public data class Err(val errors: List<ValidationError>) : ParseResult<Nothing>
}

public typealias FormatCheck = (String) -> Boolean

/**
 * Options for [compileSchema].
 */
public data class CompileOptions(
    val coerce: Boolean = false,
    val unresolvedRefs: UnresolvedRefPolicy = UnresolvedRefPolicy.THROW,
    val formats: Map<String, FormatCheck> = emptyMap(),
)

/**
 * Common JSON Schema string format validators.
 */
public object StandardFormats {
    /**
     * Single-pass linear O(N) equivalent of `^[^\s@]+@[^\s@]+\.[^\s@]+$` with zero regex backtracking.
     */
    private fun isValidEmailLinear(value: String): Boolean {
        val len = value.length
        if (len < 5) return false // shortest valid: a@b.c
        var atIndex = -1
        var hasInnerDomainDot = false
        for (i in 0 until len) {
            val ch = value[i]
            if (ch.isWhitespace()) return false
            if (ch == '@') {
                if (atIndex >= 0 || i == 0) return false
                atIndex = i
            } else if (ch == '.' && atIndex >= 0 && i > atIndex + 1 && i < len - 1) {
                hasInnerDomainDot = true
            }
        }
        return atIndex > 0 && hasInnerDomainDot
    }

    private val uuidRegex = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val uriRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:[^\\s]*$")
    private val ipv4Regex = Regex(
        "^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$",
    )
    private val hostnameRegex = Regex(
        "^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$",
    )

    private fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

    private fun parseDigits(s: String, start: Int, count: Int): Int {
        if (start + count > s.length) return -1
        var v = 0
        for (i in start until start + count) {
            val c = s[i]
            if (c !in '0'..'9') return -1
            v = v * 10 + (c - '0')
        }
        return v
    }

    private fun isValidDate(value: String): Boolean {
        if (value.length != 10 || value[4] != '-' || value[7] != '-') return false
        val y = parseDigits(value, 0, 4)
        val m = parseDigits(value, 5, 2)
        val d = parseDigits(value, 8, 2)
        return y >= 0 && m in 1..12 && d in 1..daysInMonth(y, m)
    }

    private fun isValidTimeSegment(value: String, start: Int): Boolean {
        val len = value.length
        if (start + 8 > len) return false
        if (value[start + 2] != ':' || value[start + 5] != ':') return false
        val hh = parseDigits(value, start, 2)
        val mm = parseDigits(value, start + 3, 2)
        val ss = parseDigits(value, start + 6, 2)
        if (hh !in 0..23 || mm !in 0..59 || ss !in 0..60) return false
        var idx = start + 8
        if (idx < len && value[idx] == '.') {
            idx++
            val fracStart = idx
            while (idx < len && value[idx] in '0'..'9') idx++
            if (idx == fracStart) return false
        }
        if (idx >= len) return false
        val tz = value[idx]
        if (tz == 'Z' || tz == 'z') {
            return idx + 1 == len
        }
        if (tz == '+' || tz == '-') {
            if (idx + 6 != len || value[idx + 3] != ':') return false
            val tzh = parseDigits(value, idx + 1, 2)
            val tzm = parseDigits(value, idx + 4, 2)
            return tzh in 0..23 && tzm in 0..59
        }
        return false
    }

    private fun isValidDateTime(value: String): Boolean {
        if (value.length < 20) return false
        val sep = value[10]
        if (sep != 'T' && sep != 't') return false
        return isValidDate(value.substring(0, 10)) && isValidTimeSegment(value, 11)
    }

    private fun isValidIpv6(value: String): Boolean {
        if (value.isEmpty() || value.length > 45 || ':' !in value) return false
        val parts = value.split("::")
        if (parts.size > 2) return false
        fun validateGroups(seg: String): Int {
            if (seg.isEmpty()) return 0
            val groups = seg.split(':')
            for (g in groups) {
                if (g.isEmpty() || g.length > 4) return -1
                for (c in g) {
                    val hex = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
                    if (!hex) return -1
                }
            }
            return groups.size
        }
        val left = validateGroups(parts[0])
        if (left < 0) return false
        if (parts.size == 1) return left == 8
        val right = validateGroups(parts[1])
        return right >= 0 && (left + right) < 8
    }

    private fun isValidJsonPointer(value: String): Boolean {
        if (value.isEmpty()) return true
        if (value[0] != '/') return false
        var i = 1
        while (i < value.length) {
            if (value[i] == '~') {
                if (i + 1 >= value.length || (value[i + 1] != '0' && value[i + 1] != '1')) return false
                i += 2
            } else {
                i++
            }
        }
        return true
    }

    public val all: Map<String, FormatCheck> = mapOf(
        "email" to ::isValidEmailLinear,
        "uuid" to { uuidRegex.matches(it) },
        "date" to ::isValidDate,
        "time" to { isValidTimeSegment(it, 0) },
        "date-time" to ::isValidDateTime,
        "uri" to { uriRegex.matches(it) },
        "ipv4" to { ipv4Regex.matches(it) },
        "ipv6" to ::isValidIpv6,
        "hostname" to { hostnameRegex.matches(it) },
        "json-pointer" to ::isValidJsonPointer,
    )
}

/**
 * JSON Schema structural equality (`const`, `enum`, `uniqueItems`), where `1` equals `1.0`
 * and 64-bit integers above 2^53 are compared exactly without lossy Double rounding.
 */
public fun jsonDeepEqual(a: JsonElement, b: JsonElement): Boolean {
    if (a === b) return true
    return when {
        a is JsonNull && b is JsonNull -> true
        a is JsonPrimitive && b is JsonPrimitive -> {
            if (a is JsonNull || b is JsonNull) return false
            if (a.isString || b.isString) {
                a.isString && b.isString && a.content == b.content
            } else {
                val ac = a.content
                val bc = b.content
                val aBool = isJsonBooleanLiteral(ac)
                val bBool = isJsonBooleanLiteral(bc)
                if (aBool || bBool) {
                    aBool && bBool && ac.length == bc.length
                } else {
                    val al = parseLongFast(ac)
                    val bl = parseLongFast(bc)
                    when {
                        al != null && bl != null -> al == bl
                        al != null -> {
                            val bd = b.doubleOrNull
                            bd != null && longEqualsDouble(al, bd)
                        }
                        bl != null -> {
                            val ad = a.doubleOrNull
                            ad != null && longEqualsDouble(bl, ad)
                        }
                        else -> {
                            val ad = a.doubleOrNull
                            val bd = b.doubleOrNull
                            if (ad != null && bd != null && ad.isFinite() && bd.isFinite()) {
                                // Only compare via Double when both values are exact IEEE-754 finite numbers;
                                // for >64-bit integer literals without exponent/dot, compare exact digits.
                                val aInt = isPureIntegerLiteral(ac)
                                val bInt = isPureIntegerLiteral(bc)
                                if (aInt && bInt) canonicalIntegerEqual(ac, bc) else ad == bd
                            } else {
                                // Huge overflowing JSON numbers (e.g. 1e400 == 1e400)
                                isCanonicalOverflowNumberEqual(ac, bc)
                            }
                        }
                    }
                }
            }
        }
        a is JsonArray && b is JsonArray -> {
            a.size == b.size && a.indices.all { idx -> jsonDeepEqual(a[idx], b[idx]) }
        }
        a is JsonObject && b is JsonObject -> {
            a.size == b.size && a.all { (k, v) ->
                val other = b[k]
                other != null && jsonDeepEqual(v, other)
            }
        }
        else -> false
    }
}

internal fun appendPointer(base: String, segment: String): String {
    if ('~' !in segment && '/' !in segment) return "$base/$segment"
    val escaped = segment.replace("~", "~0").replace("/", "~1")
    return "$base/$escaped"
}

private fun isPureIntegerLiteral(raw: String): Boolean {
    if (raw.isEmpty()) return false
    var i = if (raw[0] == '-') 1 else 0
    if (i >= raw.length) return false
    while (i < raw.length) {
        if (raw[i] !in '0'..'9') return false
        i++
    }
    return true
}

private fun canonicalIntegerEqual(a: String, b: String): Boolean {
    val aNeg = a[0] == '-'
    val bNeg = b[0] == '-'
    var ai = if (aNeg) 1 else 0
    var bi = if (bNeg) 1 else 0
    while (ai < a.length - 1 && a[ai] == '0') ai++
    while (bi < b.length - 1 && b[bi] == '0') bi++
    val aZero = ai == a.length - 1 && a[ai] == '0'
    val bZero = bi == b.length - 1 && b[bi] == '0'
    if (aZero && bZero) return true
    if (aNeg != bNeg) return false
    val aLen = a.length - ai
    val bLen = b.length - bi
    if (aLen != bLen) return false
    for (k in 0 until aLen) {
        if (a[ai + k] != b[bi + k]) return false
    }
    return true
}

private fun canonicalDecimalKey(raw: String): Triple<Boolean, String, Long>? {
    if (raw.isEmpty()) return null
    var i = 0
    val neg = raw[0] == '-'
    if (neg) i++
    if (i >= raw.length) return null
    val digits = StringBuilder(raw.length)
    var fracDigits = 0L
    var sawDot = false
    var sawDigit = false
    while (i < raw.length) {
        val c = raw[i]
        when {
            c in '0'..'9' -> {
                sawDigit = true
                digits.append(c)
                if (sawDot) fracDigits++
                i++
            }
            c == '.' && !sawDot -> {
                sawDot = true
                i++
            }
            c == 'e' || c == 'E' -> break
            else -> return null
        }
    }
    if (!sawDigit) return null
    var exp = 0L
    if (i < raw.length && (raw[i] == 'e' || raw[i] == 'E')) {
        i++
        var expNeg = false
        if (i < raw.length && (raw[i] == '+' || raw[i] == '-')) {
            expNeg = raw[i] == '-'
            i++
        }
        if (i >= raw.length || raw[i] !in '0'..'9') return null
        while (i < raw.length && raw[i] in '0'..'9') {
            val d = (raw[i] - '0').toLong()
            if (exp < 1_000_000_000_000L) exp = exp * 10L + d
            i++
        }
        if (expNeg) exp = -exp
    }
    if (i != raw.length) return null
    var start = 0
    while (start < digits.length && digits[start] == '0') start++
    if (start == digits.length) return Triple(false, "0", 0L)
    var end = digits.length
    var trailingZeros = 0L
    while (end > start && digits[end - 1] == '0') {
        end--
        trailingZeros++
    }
    val sig = digits.substring(start, end)
    return Triple(neg, sig, exp - fracDigits + trailingZeros)
}

private fun isCanonicalOverflowNumberEqual(a: String, b: String): Boolean {
    val ka = canonicalDecimalKey(a) ?: return false
    val kb = canonicalDecimalKey(b) ?: return false
    return ka == kb
}

internal fun unescapePointerSegment(segment: String): String {
    val decoded = if ('%' in segment) percentDecodeUtf8(segment) else segment
    return decoded.replace("~1", "/").replace("~0", "~")
}

private fun percentDecodeUtf8(input: String): String {
    val len = input.length
    val bytes = ByteArray(len)
    var bLen = 0
    var i = 0
    while (i < len) {
        val c = input[i]
        if (c == '%' && i + 2 < len) {
            val hi = hexDigit(input[i + 1])
            val lo = hexDigit(input[i + 2])
            if (hi >= 0 && lo >= 0) {
                bytes[bLen++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        // Flush accumulated UTF-8 bytes before appending non-percent Unicode characters directly
        if (c.code < 0x80) {
            bytes[bLen++] = c.code.toByte()
            i++
        } else {
            val sb = StringBuilder(len)
            if (bLen > 0) {
                sb.append(bytes.decodeToString(0, bLen))
                bLen = 0
            }
            while (i < len) {
                val ch = input[i]
                if (ch == '%' && i + 2 < len) {
                    val hi = hexDigit(input[i + 1])
                    val lo = hexDigit(input[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        var runLen = 0
                        while (i + 2 < len && input[i] == '%') {
                            val h = hexDigit(input[i + 1])
                            val l = hexDigit(input[i + 2])
                            if (h < 0 || l < 0) break
                            bytes[runLen++] = ((h shl 4) or l).toByte()
                            i += 3
                        }
                        sb.append(bytes.decodeToString(0, runLen))
                        continue
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }
    }
    return bytes.decodeToString(0, bLen)
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c.code - '0'.code
    in 'a'..'f' -> c.code - 'a'.code + 10
    in 'A'..'F' -> c.code - 'A'.code + 10
    else -> -1
}
