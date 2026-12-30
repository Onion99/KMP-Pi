package dev.pik.mcp.protocol

import dev.pik.ai.model.PikAiJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

public object JsonRpcErrorCodes {
    public const val PARSE_ERROR: Int = -32700
    public const val INVALID_REQUEST: Int = -32600
    public const val METHOD_NOT_FOUND: Int = -32601
    public const val INVALID_PARAMS: Int = -32602
    public const val INTERNAL_ERROR: Int = -32603
    public const val HEADER_MISMATCH: Int = -32020
    public val STATELESS_ERROR_CODES: Set<Int> = setOf(-32020, -32021, -32022)
}

@Serializable(with = JsonRpcIdSerializer::class)
public sealed interface JsonRpcId {
    public data class NumberId(val value: Long) : JsonRpcId {
        override fun toString(): String = value.toString()
    }

    public data class StringId(val value: String) : JsonRpcId {
        override fun toString(): String = value
    }

    public companion object {
        private val UNSIGNED_INT_REGEX = Regex("^(0|[1-9]\\d*)$")

        /**
         * Coerces numeric-string IDs echoed by some servers back to [NumberId] so client pending
         * request maps match reliably (mirrors TS `normalizeOwnRequestId`).
         */
        public fun normalizeOwnRequestId(id: JsonRpcId): JsonRpcId = when (id) {
            is NumberId -> id
            is StringId -> if (UNSIGNED_INT_REGEX.matches(id.value)) {
                id.value.toLongOrNull()?.let { NumberId(it) } ?: id
            } else {
                id
            }
        }
    }
}

public object JsonRpcIdSerializer : KSerializer<JsonRpcId> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("JsonRpcId", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: JsonRpcId) {
        val jsonEncoder = encoder as? JsonEncoder
        when (value) {
            is JsonRpcId.NumberId -> if (jsonEncoder != null) {
                jsonEncoder.encodeJsonElement(JsonPrimitive(value.value))
            } else {
                encoder.encodeLong(value.value)
            }
            is JsonRpcId.StringId -> if (jsonEncoder != null) {
                jsonEncoder.encodeJsonElement(JsonPrimitive(value.value))
            } else {
                encoder.encodeString(value.value)
            }
        }
    }

    override fun deserialize(decoder: Decoder): JsonRpcId {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return JsonRpcId.StringId(decoder.decodeString())
        val prim = jsonDecoder.decodeJsonElement().jsonPrimitive
        if (prim.isString) return JsonRpcId.StringId(prim.content)
        val num = prim.longOrNull ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Invalid JSON-RPC id: $prim")
        return JsonRpcId.NumberId(num)
    }
}

@Serializable
public data class JsonRpcErrorObject(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

public sealed interface JsonRpcMessage

public data class JsonRpcRequest(
    val id: JsonRpcId,
    val method: String,
    val params: JsonObject? = null,
) : JsonRpcMessage

public data class JsonRpcNotification(
    val method: String,
    val params: JsonObject? = null,
) : JsonRpcMessage

public sealed interface JsonRpcResponse : JsonRpcMessage {
    public val id: JsonRpcId
}

public data class JsonRpcSuccessResponse(
    override val id: JsonRpcId,
    val result: JsonElement,
) : JsonRpcResponse

public data class JsonRpcErrorResponse(
    override val id: JsonRpcId,
    val error: JsonRpcErrorObject,
) : JsonRpcResponse

public open class McpError(
    public val code: Int,
    message: String,
    public val data: JsonElement? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

public class McpConnectionClosedError(
    message: String = "MCP connection closed",
    cause: Throwable? = null,
) : Exception(message, cause)

public class McpTimeoutError(
    public val timeoutMs: Long,
    message: String = "MCP request timed out after ${timeoutMs}ms",
) : Exception(message)

public class McpAbortError(
    message: String = "MCP request aborted",
) : Exception(message)

public class McpInitializeRejectedError(
    message: String,
    public val rejection: Throwable,
    public val discoverError: Throwable? = null,
) : Exception(message, rejection)

public class McpHttpError(
    public val status: Int,
    message: String,
    public val body: String = "",
) : Exception(message)

public class McpAuthRequiredError(
    public val status: Int = 401,
    public val wwwAuthenticate: String? = null,
    message: String = "MCP server requires authentication (HTTP $status)",
) : Exception(message)

public class McpSessionExpiredError(
    message: String = "MCP session expired (HTTP 404)",
) : Exception(message)

public fun encodeJsonRpcMessage(message: JsonRpcMessage): JsonObject = when (message) {
    is JsonRpcRequest -> buildJsonObject {
        put("jsonrpc", "2.0")
        putJsonRpcId("id", message.id)
        put("method", message.method)
        if (message.params != null) put("params", message.params)
    }
    is JsonRpcNotification -> buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", message.method)
        if (message.params != null) put("params", message.params)
    }
    is JsonRpcSuccessResponse -> buildJsonObject {
        put("jsonrpc", "2.0")
        putJsonRpcId("id", message.id)
        put("result", message.result)
    }
    is JsonRpcErrorResponse -> buildJsonObject {
        put("jsonrpc", "2.0")
        putJsonRpcId("id", message.id)
        put("error", PikAiJson.encodeToJsonElement(JsonRpcErrorObject.serializer(), message.error))
    }
}

public fun encodeJsonRpcMessageToString(message: JsonRpcMessage): String =
    PikAiJson.encodeToString(JsonObject.serializer(), encodeJsonRpcMessage(message))

public fun parseJsonRpcMessage(rawText: String): JsonRpcMessage =
    parseJsonRpcMessageRange(rawText, 0, rawText.length)

internal fun parseJsonRpcMessageRange(rawText: String, start: Int, end: Int): JsonRpcMessage {
    parseJsonRpcMessageFast(rawText, start, end)?.let { return it }
    val slice = if (start == 0 && end == rawText.length) rawText else rawText.substring(start, end)
    val elem = try {
        PikAiJson.parseToJsonElement(slice)
    } catch (e: Throwable) {
        throw McpError(JsonRpcErrorCodes.PARSE_ERROR, "Invalid JSON-RPC payload: ${e.message}", cause = e)
    }
    return parseJsonRpcMessage(elem)
}

private class SlotEntry(
    override val key: String,
    override val value: JsonElement,
) : Map.Entry<String, JsonElement> {
    override fun equals(other: Any?): Boolean =
        other is Map.Entry<*, *> && key == other.key && value == other.value

    override fun hashCode(): Int = key.hashCode() xor value.hashCode()
    override fun toString(): String = "$key=$value"
}

/** Zero-array 1-entry immutable [Map] for common single-key JSON objects (e.g., `{"content":[...]}`). */
private class SingleJsonObjectMap(
    private val k0: String,
    private val v0: JsonElement,
) : AbstractMap<String, JsonElement>() {
    override val size: Int get() = 1
    override fun get(key: String): JsonElement? = if (key == k0) v0 else null
    override fun containsKey(key: String): Boolean = key == k0
    override fun containsValue(value: JsonElement): Boolean = value == v0
    override fun hashCode(): Int = k0.hashCode() xor v0.hashCode()
    override val entries: Set<Map.Entry<String, JsonElement>>
        get() = setOf(SlotEntry(k0, v0))
}

/** Zero-array 2-entry insertion-order immutable [Map] for common 2-key JSON objects (e.g., `{"type":"text","text":"..."}`). */
private class TwoJsonObjectMap(
    private val k0: String,
    private val v0: JsonElement,
    private val k1: String,
    private val v1: JsonElement,
) : AbstractMap<String, JsonElement>() {
    override val size: Int get() = 2
    override fun get(key: String): JsonElement? = when (key) {
        k0 -> v0
        k1 -> v1
        else -> null
    }
    override fun containsKey(key: String): Boolean = key == k0 || key == k1
    override fun containsValue(value: JsonElement): Boolean = value == v0 || value == v1
    override fun hashCode(): Int = (k0.hashCode() xor v0.hashCode()) + (k1.hashCode() xor v1.hashCode())
    override val entries: Set<Map.Entry<String, JsonElement>>
        get() = object : AbstractSet<Map.Entry<String, JsonElement>>() {
            override val size: Int get() = 2
            override fun iterator(): Iterator<Map.Entry<String, JsonElement>> = object : Iterator<Map.Entry<String, JsonElement>> {
                private var idx = 0
                override fun hasNext(): Boolean = idx < 2
                override fun next(): Map.Entry<String, JsonElement> = when (idx++) {
                    0 -> SlotEntry(k0, v0)
                    1 -> SlotEntry(k1, v1)
                    else -> throw NoSuchElementException()
                }
            }
        }
}

/**
 * Compact insertion-order immutable [Map] for small JSON objects (3..8 entries), replacing
 * default-sized `LinkedHashMap(16)` + bucket table + per-entry `Node` allocations while preserving
 * exact `Map.equals`, `Map.hashCode`, and key iteration order.
 */
private class CompactJsonObjectMap(
    private val keysArr: Array<String>,
    private val valuesArr: Array<JsonElement>,
) : AbstractMap<String, JsonElement>() {
    override val size: Int get() = keysArr.size

    override fun get(key: String): JsonElement? {
        for (i in keysArr.indices) {
            if (keysArr[i] == key) return valuesArr[i]
        }
        return null
    }

    override fun containsKey(key: String): Boolean {
        for (i in keysArr.indices) {
            if (keysArr[i] == key) return true
        }
        return false
    }

    override fun containsValue(value: JsonElement): Boolean {
        for (i in valuesArr.indices) {
            if (valuesArr[i] == value) return true
        }
        return false
    }

    override fun hashCode(): Int {
        var h = 0
        for (i in keysArr.indices) {
            h += keysArr[i].hashCode() xor valuesArr[i].hashCode()
        }
        return h
    }

    override val entries: Set<Map.Entry<String, JsonElement>>
        get() = object : AbstractSet<Map.Entry<String, JsonElement>>() {
            override val size: Int get() = keysArr.size

            override fun iterator(): Iterator<Map.Entry<String, JsonElement>> = object : Iterator<Map.Entry<String, JsonElement>> {
                private var idx = 0
                override fun hasNext(): Boolean = idx < keysArr.size
                override fun next(): Map.Entry<String, JsonElement> {
                    val i = idx++
                    return SlotEntry(keysArr[i], valuesArr[i])
                }
            }
        }
}

private const val FAST_JSON_MAX_DEPTH: Int = 64
private const val COMPACT_OBJECT_MAX_KEYS: Int = 8

/**
 * Zero-envelope-allocation RFC-8259 direct parser for valid JSON-RPC 2.0 messages.
 * Returns `null` on any malformed, duplicate-envelope-key, deeply nested, or edge-case input
 * so the caller falls back to `PikAiJson.parseToJsonElement` for exact error diagnostics.
 */
private fun parseJsonRpcMessageFast(src: String, startOffset: Int, endOffset: Int): JsonRpcMessage? {
    val len = endOffset
    var pos = startOffset

    fun skipWs() {
        while (pos < len) {
            when (src[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return
            }
        }
    }

    fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }

    fun parseString(): String? {
        if (pos >= len || src[pos] != '"') return null
        pos++
        val start = pos
        while (pos < len) {
            val ch = src[pos]
            if (ch == '"') {
                val out = src.substring(start, pos)
                pos++
                return out
            }
            if (ch == '\\') break
            if (ch.code < 0x20) return null
            pos++
        }
        if (pos >= len) return null
        val sb = StringBuilder((pos - start) + 32)
        if (pos > start) sb.append(src, start, pos)
        while (pos < len) {
            val ch = src[pos++]
            if (ch == '"') return sb.toString()
            if (ch.code < 0x20) return null
            if (ch == '\\') {
                if (pos >= len) return null
                when (val esc = src[pos++]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (pos + 4 > len) return null
                        val d0 = hexDigit(src[pos])
                        val d1 = hexDigit(src[pos + 1])
                        val d2 = hexDigit(src[pos + 2])
                        val d3 = hexDigit(src[pos + 3])
                        if ((d0 or d1 or d2 or d3) < 0) return null
                        sb.append(((d0 shl 12) or (d1 shl 8) or (d2 shl 4) or d3).toChar())
                        pos += 4
                    }
                    else -> return null
                }
            } else {
                sb.append(ch)
            }
        }
        return null
    }

    fun readSimpleStringRange(): Long {
        // Packs (start shl 32) | end when no escape appears; returns -1L if escapes/invalid
        if (pos >= len || src[pos] != '"') return -1L
        val start = pos + 1
        var i = start
        while (i < len) {
            val ch = src[i]
            if (ch == '"') {
                pos = i + 1
                return (start.toLong() shl 32) or i.toLong()
            }
            if (ch == '\\' || ch.code < 0x20) return -1L
            i++
        }
        return -1L
    }

    fun rangeEquals(range: Long, literal: String): Boolean {
        val s = (range ushr 32).toInt()
        val e = range.toInt()
        if (e - s != literal.length) return false
        return src.regionMatches(s, literal, 0, literal.length)
    }

    fun parseExactLong(): Long? {
        val start = pos
        if (start >= len) return null
        var neg = false
        if (src[pos] == '-') {
            neg = true
            pos++
            if (pos >= len) return null
        }
        val first = src[pos]
        if (first !in '0'..'9') return null
        if (first == '0') {
            pos++
            if (pos < len) {
                val nxt = src[pos]
                if (nxt in '0'..'9' || nxt == '.' || nxt == 'e' || nxt == 'E') return null
            }
            return if (neg) null else 0L // let `-0` fall back for exact literal preservation
        }
        var acc = 0L
        val limit = if (neg) Long.MIN_VALUE else -Long.MAX_VALUE
        val multMin = limit / 10L
        while (pos < len) {
            val ch = src[pos]
            if (ch !in '0'..'9') {
                if (ch == '.' || ch == 'e' || ch == 'E') return null
                break
            }
            val d = ch.code - '0'.code
            if (acc < multMin) return null
            acc *= 10L
            if (acc < limit + d) return null
            acc -= d
            pos++
        }
        return if (neg) acc else -acc
    }

    @Suppress("OPT_IN_USAGE")
    fun parseNumberElement(): JsonPrimitive? {
        val start = pos
        if (pos >= len) return null
        if (src[pos] == '-') {
            pos++
            if (pos >= len) return null
        }
        val first = src[pos]
        if (first !in '0'..'9') return null
        var isInt = true
        if (first == '0') {
            pos++
            if (pos < len && src[pos] in '0'..'9') return null
        } else {
            while (pos < len && src[pos] in '0'..'9') pos++
        }
        if (pos < len && src[pos] == '.') {
            isInt = false
            pos++
            if (pos >= len || src[pos] !in '0'..'9') return null
            while (pos < len && src[pos] in '0'..'9') pos++
        }
        if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
            isInt = false
            pos++
            if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
            if (pos >= len || src[pos] !in '0'..'9') return null
            while (pos < len && src[pos] in '0'..'9') pos++
        }
        val rawNum = src.substring(start, pos)
        if (isInt) {
            if (rawNum != "-0") {
                rawNum.toLongOrNull()?.let { return JsonPrimitive(it) }
            }
        }
        return JsonUnquotedLiteral(rawNum)
    }

    fun parseValue(depth: Int): JsonElement? {
        if (depth > FAST_JSON_MAX_DEPTH) return null
        skipWs()
        if (pos >= len) return null
        return when (src[pos]) {
            '"' -> parseString()?.let(::JsonPrimitive)
            '{' -> {
                pos++
                skipWs()
                if (pos >= len) return null
                if (src[pos] == '}') {
                    pos++
                    return JsonObject(emptyMap())
                }
                // Fast zero-array path for 1-key and 2-key nested objects (most MCP content/tool blocks)
                val k0 = parseString() ?: return null
                skipWs()
                if (pos >= len || src[pos] != ':') return null
                pos++
                val v0 = parseValue(depth + 1) ?: return null
                skipWs()
                if (pos >= len) return null
                val sep0 = src[pos++]
                if (sep0 == '}') {
                    return JsonObject(SingleJsonObjectMap(k0, v0))
                }
                if (sep0 != ',') return null

                skipWs()
                val k1 = parseString() ?: return null
                skipWs()
                if (pos >= len || src[pos] != ':') return null
                pos++
                val v1 = parseValue(depth + 1) ?: return null
                skipWs()
                if (pos >= len) return null
                val sep1 = src[pos++]
                if (sep1 == '}') {
                    return if (k1 == k0) {
                        JsonObject(SingleJsonObjectMap(k0, v1))
                    } else {
                        JsonObject(TwoJsonObjectMap(k0, v0, k1, v1))
                    }
                }
                if (sep1 != ',') return null

                var kBuf: Array<String?>? = arrayOfNulls(COMPACT_OBJECT_MAX_KEYS)
                var vBuf: Array<JsonElement?>? = arrayOfNulls(COMPACT_OBJECT_MAX_KEYS)
                var count = if (k1 == k0) {
                    kBuf!![0] = k0; vBuf!![0] = v1; 1
                } else {
                    kBuf!![0] = k0; vBuf!![0] = v0; kBuf[1] = k1; vBuf[1] = v1; 2
                }
                var overflowMap: LinkedHashMap<String, JsonElement>? = null
                while (true) {
                    skipWs()
                    val key = parseString() ?: return null
                    skipWs()
                    if (pos >= len || src[pos] != ':') return null
                    pos++
                    val value = parseValue(depth + 1) ?: return null
                    if (overflowMap != null) {
                        overflowMap[key] = value
                    } else {
                        var replaced = false
                        val kb = kBuf!!
                        for (idx in 0 until count) {
                            if (kb[idx] == key) {
                                vBuf!![idx] = value
                                replaced = true
                                break
                            }
                        }
                        if (!replaced) {
                            if (count < COMPACT_OBJECT_MAX_KEYS) {
                                kb[count] = key
                                vBuf!![count] = value
                                count++
                            } else {
                                val m = LinkedHashMap<String, JsonElement>(16)
                                for (idx in 0 until count) m[kb[idx]!!] = vBuf!![idx]!!
                                m[key] = value
                                overflowMap = m
                                kBuf = null
                                vBuf = null
                            }
                        }
                    }
                    skipWs()
                    if (pos >= len) return null
                    val sep = src[pos++]
                    if (sep == '}') break
                    if (sep != ',') return null
                }
                if (overflowMap != null) {
                    JsonObject(overflowMap)
                } else if (count == 1) {
                    JsonObject(SingleJsonObjectMap(kBuf!![0]!!, vBuf!![0]!!))
                } else if (count == 2) {
                    JsonObject(TwoJsonObjectMap(kBuf!![0]!!, vBuf!![0]!!, kBuf[1]!!, vBuf[1]!!))
                } else {
                    val finalK = Array(count) { kBuf!![it]!! }
                    val finalV = Array(count) { vBuf!![it]!! }
                    JsonObject(CompactJsonObjectMap(finalK, finalV))
                }
            }
            '[' -> {
                pos++
                skipWs()
                if (pos >= len) return null
                if (src[pos] == ']') {
                    pos++
                    return JsonArray(emptyList())
                }
                val first = parseValue(depth + 1) ?: return null
                skipWs()
                if (pos >= len) return null
                val afterFirst = src[pos++]
                if (afterFirst == ']') {
                    return JsonArray(listOf(first))
                }
                if (afterFirst != ',') return null
                val list = ArrayList<JsonElement>(4)
                list.add(first)
                while (true) {
                    val item = parseValue(depth + 1) ?: return null
                    list.add(item)
                    skipWs()
                    if (pos >= len) return null
                    val sep = src[pos++]
                    if (sep == ']') break
                    if (sep != ',') return null
                }
                JsonArray(list)
            }
            't' -> {
                if (pos + 4 <= len && src.regionMatches(pos, "true", 0, 4)) {
                    pos += 4
                    JsonPrimitive(true)
                } else {
                    null
                }
            }
            'f' -> {
                if (pos + 5 <= len && src.regionMatches(pos, "false", 0, 5)) {
                    pos += 5
                    JsonPrimitive(false)
                } else {
                    null
                }
            }
            'n' -> {
                if (pos + 4 <= len && src.regionMatches(pos, "null", 0, 4)) {
                    pos += 4
                    JsonNull
                } else {
                    null
                }
            }
            '-', in '0'..'9' -> parseNumberElement()
            else -> null
        }
    }

    skipWs()
    if (pos >= len || src[pos] != '{') return null
    pos++
    skipWs()
    if (pos >= len || src[pos] == '}') return null

    var sawVersion = false
    var versionOk = false
    var sawId = false
    var id: JsonRpcId? = null
    var sawMethod = false
    var method: String? = null
    var sawParams = false
    var params: JsonObject? = null
    var sawResult = false
    var result: JsonElement? = null
    var sawError = false
    var errorObj: JsonObject? = null

    while (true) {
        skipWs()
        val keyRange = readSimpleStringRange()
        if (keyRange < 0L) return null
        skipWs()
        if (pos >= len || src[pos] != ':') return null
        pos++
        skipWs()
        if (pos >= len) return null

        when {
            rangeEquals(keyRange, "jsonrpc") -> {
                if (sawVersion) return null
                sawVersion = true
                val vr = readSimpleStringRange()
                if (vr < 0L || !rangeEquals(vr, "2.0")) return null
                versionOk = true
            }
            rangeEquals(keyRange, "id") -> {
                if (sawId) return null
                sawId = true
                when (src[pos]) {
                    '"' -> {
                        val s = parseString() ?: return null
                        id = JsonRpcId.StringId(s)
                    }
                    'n' -> {
                        if (pos + 4 <= len && src.regionMatches(pos, "null", 0, 4)) {
                            pos += 4
                            id = null
                        } else {
                            return null
                        }
                    }
                    '-', in '0'..'9' -> {
                        val num = parseExactLong() ?: return null
                        id = JsonRpcId.NumberId(num)
                    }
                    else -> return null
                }
            }
            rangeEquals(keyRange, "method") -> {
                if (sawMethod) return null
                sawMethod = true
                method = parseString() ?: return null
            }
            rangeEquals(keyRange, "params") -> {
                if (sawParams) return null
                sawParams = true
                val el = parseValue(1) ?: return null
                when (el) {
                    is JsonNull -> params = null
                    is JsonObject -> params = el
                    else -> return null
                }
            }
            rangeEquals(keyRange, "result") -> {
                if (sawResult) return null
                sawResult = true
                result = parseValue(1) ?: return null
            }
            rangeEquals(keyRange, "error") -> {
                if (sawError) return null
                sawError = true
                val el = parseValue(1) ?: return null
                errorObj = el as? JsonObject ?: return null
            }
            else -> {
                // Unknown top-level field: validate its value syntax and ignore (matching JsonRpc envelope rules)
                parseValue(1) ?: return null
            }
        }

        skipWs()
        if (pos >= len) return null
        val sep = src[pos++]
        if (sep == '}') break
        if (sep != ',') return null
    }

    skipWs()
    if (pos != len) return null
    if (!versionOk) return null

    if (method != null) {
        return if (id != null) {
            JsonRpcRequest(id = id, method = method, params = params)
        } else {
            JsonRpcNotification(method = method, params = params)
        }
    }
    val validId = id ?: return null
    if (sawResult && sawError) return null
    if (sawResult) {
        return JsonRpcSuccessResponse(id = validId, result = result ?: JsonNull)
    }
    if (sawError) {
        val eo = errorObj ?: return null
        val code = (eo["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
        val msg = (eo["message"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        return JsonRpcErrorResponse(
            id = validId,
            error = JsonRpcErrorObject(code = code, message = msg, data = eo["data"]),
        )
    }
    return null
}

public fun parseJsonRpcMessage(element: JsonElement): JsonRpcMessage {
    val obj = element as? JsonObject
        ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC message must be an object")
    val versionElem = obj["jsonrpc"]
    val version = (versionElem as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    if (version != "2.0") {
        throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Unsupported jsonrpc version: $versionElem")
    }

    val hasId = "id" in obj && obj["id"] !is JsonNull
    val id = if (hasId) parseId(obj["id"]!!) else null
    val rawMethod = obj["method"]
    val method = when (rawMethod) {
        null -> null
        is JsonPrimitive -> rawMethod.takeIf { it.isString }?.contentOrNull
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC method must be a string")
        else -> throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC method must be a string")
    }

    if (method != null) {
        val rawParams = obj["params"]
        val params = when (rawParams) {
            null, is JsonNull -> null
            is JsonObject -> rawParams
            else -> throw McpError(JsonRpcErrorCodes.INVALID_PARAMS, "JSON-RPC params must be an object")
        }
        return if (id != null) {
            JsonRpcRequest(id = id, method = method, params = params)
        } else {
            JsonRpcNotification(method = method, params = params)
        }
    }

    if (id == null) {
        throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC response missing valid id")
    }
    val hasResult = "result" in obj
    val hasError = "error" in obj
    if (hasResult && hasError) {
        throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC response cannot contain both result and error")
    }
    if (hasResult) {
        return JsonRpcSuccessResponse(id = id, result = obj["result"] ?: JsonNull)
    }
    if (hasError) {
        val errObj = obj["error"] as? JsonObject
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC error must be an object")
        val code = (errObj["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC error missing integer code")
        val message = (errObj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC error missing string message")
        return JsonRpcErrorResponse(
            id = id,
            error = JsonRpcErrorObject(code = code, message = message, data = errObj["data"]),
        )
    }
    throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC message has neither method nor result/error")
}

private fun parseId(elem: JsonElement): JsonRpcId {
    val prim = elem as? JsonPrimitive
        ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC id must be string or number")
    return if (prim.isString) {
        JsonRpcId.StringId(prim.content)
    } else {
        val num = prim.longOrNull
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC numeric id must be an integer")
        JsonRpcId.NumberId(num)
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonRpcId(key: String, id: JsonRpcId) {
    when (id) {
        is JsonRpcId.NumberId -> put(key, id.value)
        is JsonRpcId.StringId -> put(key, id.value)
    }
}
