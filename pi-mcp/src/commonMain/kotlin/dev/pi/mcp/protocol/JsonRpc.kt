package dev.pi.mcp.protocol

import dev.pi.ai.model.PiAiJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
        put("error", PiAiJson.encodeToJsonElement(JsonRpcErrorObject.serializer(), message.error))
    }
}

public fun encodeJsonRpcMessageToString(message: JsonRpcMessage): String =
    PiAiJson.encodeToString(JsonObject.serializer(), encodeJsonRpcMessage(message))

public fun parseJsonRpcMessage(rawText: String): JsonRpcMessage {
    val elem = try {
        PiAiJson.parseToJsonElement(rawText)
    } catch (e: Throwable) {
        throw McpError(JsonRpcErrorCodes.PARSE_ERROR, "Invalid JSON-RPC payload: ${e.message}", cause = e)
    }
    return parseJsonRpcMessage(elem)
}

public fun parseJsonRpcMessage(element: JsonElement): JsonRpcMessage {
    val obj = element as? JsonObject
        ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC message must be an object")
    val version = obj["jsonrpc"]?.jsonPrimitive?.contentOrNull
    if (version != "2.0") {
        throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Unsupported jsonrpc version: $version")
    }

    val hasId = "id" in obj && obj["id"] !is JsonNull
    val id = if (hasId) parseId(obj["id"]!!) else null
    val method = obj["method"]?.jsonPrimitive?.contentOrNull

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
        val code = errObj["code"]?.jsonPrimitive?.intOrNull
            ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "JSON-RPC error missing integer code")
        val message = errObj["message"]?.jsonPrimitive?.contentOrNull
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
