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
    private val dateRegex = Regex("^\\d{4}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])$")
    private val dateTimeRegex = Regex(
        "^\\d{4}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])[Tt]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:[Zz]|[+-]\\d{2}:\\d{2})$",
    )
    private val uriRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:[^\\s]*$")
    private val ipv4Regex = Regex(
        "^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$",
    )
    private val hostnameRegex = Regex(
        "^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$",
    )

    public val all: Map<String, FormatCheck> = mapOf(
        "email" to ::isValidEmailLinear,
        "uuid" to { uuidRegex.matches(it) },
        "date" to { dateRegex.matches(it) },
        "date-time" to { dateTimeRegex.matches(it) },
        "uri" to { uriRegex.matches(it) },
        "ipv4" to { ipv4Regex.matches(it) },
        "hostname" to { hostnameRegex.matches(it) },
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
                            ad != null && bd != null && ad.isFinite() && bd.isFinite() && ad == bd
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
    val escaped = segment.replace("~", "~0").replace("/", "~1")
    return "$base/$escaped"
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
