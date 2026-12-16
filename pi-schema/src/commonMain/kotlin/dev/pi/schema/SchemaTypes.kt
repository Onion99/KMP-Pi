package dev.pi.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs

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
    private val emailRegex = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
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
        "email" to { emailRegex.matches(it) },
        "uuid" to { uuidRegex.matches(it) },
        "date" to { dateRegex.matches(it) },
        "date-time" to { dateTimeRegex.matches(it) },
        "uri" to { uriRegex.matches(it) },
        "ipv4" to { ipv4Regex.matches(it) },
        "hostname" to { hostnameRegex.matches(it) },
    )
}

/**
 * JSON Schema structural equality (`const`, `enum`, `uniqueItems`), where `1` equals `1.0`.
 */
public fun jsonDeepEqual(a: JsonElement, b: JsonElement): Boolean {
    if (a === b) return true
    return when {
        a is JsonNull && b is JsonNull -> true
        a is JsonPrimitive && b is JsonPrimitive -> {
            if (a.isString || b.isString) {
                a.isString && b.isString && a.content == b.content
            } else {
                val ab = a.booleanOrNull
                val bb = b.booleanOrNull
                if (ab != null || bb != null) {
                    ab != null && bb != null && ab == bb
                } else {
                    val al = a.longOrNull
                    val bl = b.longOrNull
                    if (al != null && bl != null) {
                        al == bl
                    } else {
                        val ad = a.doubleOrNull
                        val bd = b.doubleOrNull
                        ad != null && bd != null && !ad.isNaN() && !bd.isNaN() && abs(ad - bd) == 0.0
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

internal fun unescapePointerSegment(segment: String): String =
    segment.replace("~1", "/").replace("~0", "~")
