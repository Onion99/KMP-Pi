package dev.pik.mcp.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

public const val LATEST_PROTOCOL_VERSION: String = "2025-11-25"
public val SUPPORTED_PROTOCOL_VERSIONS: List<String> = listOf(
    "2025-11-25",
    "2025-06-18",
    "2025-03-26",
    "2024-11-05",
)
public const val STATELESS_PROTOCOL_VERSION: String = "2026-07-28"

public enum class McpProtocolMode {
    AUTO,
    STATELESS_2026_07_28,
}

@Serializable
public data class McpImplementation(
    val name: String,
    val version: String,
    val title: String? = null,
)

@Serializable
public data class McpRoot(
    val uri: String,
    val name: String? = null,
)

@Serializable
public enum class McpLoggingLevel {
    @SerialName("debug") DEBUG,
    @SerialName("info") INFO,
    @SerialName("notice") NOTICE,
    @SerialName("warning") WARNING,
    @SerialName("error") ERROR,
    @SerialName("critical") CRITICAL,
    @SerialName("alert") ALERT,
    @SerialName("emergency") EMERGENCY,
}

@Serializable
public data class RootsCapability(
    val listChanged: Boolean? = null,
)

@Serializable
public data class McpClientCapabilities(
    val experimental: Map<String, JsonObject>? = null,
    val extensions: Map<String, JsonObject>? = null,
    val roots: RootsCapability? = null,
    val sampling: JsonObject? = null,
    val elicitation: JsonObject? = null,
)

@Serializable
public data class ListChangedCapability(
    val listChanged: Boolean? = null,
)

@Serializable
public data class ResourcesCapability(
    val subscribe: Boolean? = null,
    val listChanged: Boolean? = null,
)

@Serializable
public data class McpServerCapabilities(
    val experimental: Map<String, JsonObject>? = null,
    val extensions: Map<String, JsonObject>? = null,
    val logging: JsonObject? = null,
    val prompts: ListChangedCapability? = null,
    val resources: ResourcesCapability? = null,
    val tools: ListChangedCapability? = null,
    val completions: JsonObject? = null,
)

@Serializable
public data class InitializeParams(
    val protocolVersion: String,
    val capabilities: McpClientCapabilities = McpClientCapabilities(),
    val clientInfo: McpImplementation,
)

@Serializable
public data class InitializeResult(
    val protocolVersion: String,
    val capabilities: McpServerCapabilities = McpServerCapabilities(),
    val serverInfo: McpImplementation? = null,
    val instructions: String? = null,
)

@Serializable
public data class DiscoverResult(
    val supportedVersions: List<String>,
    val capabilities: McpServerCapabilities = McpServerCapabilities(),
    val instructions: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class McpToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
)

@Serializable
public data class McpToolExecution(
    val taskSupport: String? = null, // "forbidden" | "optional" | "required"
)

@Serializable
public data class McpTool(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val inputSchema: JsonObject = buildJsonObject { put("type", "object") },
    val outputSchema: JsonObject? = null,
    val annotations: McpToolAnnotations? = null,
    val execution: McpToolExecution? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ListToolsResult(
    val tools: List<McpTool> = emptyList(),
    val nextCursor: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class McpResource(
    val uri: String,
    val name: String = "",
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val size: Long? = null,
    val annotations: McpContentAnnotations? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class McpResourceTemplate(
    val uriTemplate: String,
    val name: String = "",
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val annotations: McpContentAnnotations? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ListResourcesResult(
    val resources: List<McpResource> = emptyList(),
    val nextCursor: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ListResourceTemplatesResult(
    val resourceTemplates: List<McpResourceTemplate> = emptyList(),
    val nextCursor: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ReadResourceResult(
    val contents: List<McpResourceContents> = emptyList(),
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class McpPromptArgument(
    val name: String,
    val description: String? = null,
    val required: Boolean? = null,
)

@Serializable
public data class McpPrompt(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val arguments: List<McpPromptArgument>? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ListPromptsResult(
    val prompts: List<McpPrompt> = emptyList(),
    val nextCursor: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class McpPromptMessage(
    val role: String,
    val content: McpContentBlock,
)

@Serializable
public data class GetPromptResult(
    val description: String? = null,
    val messages: List<McpPromptMessage> = emptyList(),
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public data class ProgressNotification(
    val progressToken: JsonRpcId,
    val progress: Double,
    val total: Double? = null,
    val message: String? = null,
)

@Serializable
public data class CancelledNotification(
    val requestId: JsonRpcId,
    val reason: String? = null,
)

@Serializable
public data class SubscriptionFilter(
    val toolsListChanged: Boolean? = null,
    val promptsListChanged: Boolean? = null,
    val resourcesListChanged: Boolean? = null,
    val resourceSubscriptions: List<String>? = null,
)

public data class InputRequest(
    val method: String,
    val params: JsonObject? = null,
)

public sealed interface StatelessResult {
    public data class Complete(val result: JsonElement) : StatelessResult
    public data class InputRequired(
        val inputRequests: Map<String, InputRequest>,
        val requestState: JsonElement?,
    ) : StatelessResult
    public data class Extension(
        val resultType: String,
        val result: JsonElement,
    ) : StatelessResult
}

public data class ToolHeaderBinding(
    val path: List<String>,
    val headerName: String,
)

public sealed interface ToolHeaderBindingsResult {
    public data class Valid(val bindings: List<ToolHeaderBinding>) : ToolHeaderBindingsResult
    public data class Invalid(val reason: String) : ToolHeaderBindingsResult
}

private val RFC_9110_TOKEN_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
private val BASE64_SENTINEL_REGEX = Regex("^=\\?base64\\?.*\\?=$")
private const val MAX_SCHEMA_HEADER_DEPTH = 64

/**
 * Encodes an MCP `2026-07-28` HTTP header value per RFC 9110 + base64 sentinel rules.
 */
@OptIn(ExperimentalEncodingApi::class)
public fun encodeHeaderValue(value: String): String {
    val isPlainAscii = value.isEmpty() || (
        !value.first().isWhitespace() &&
            !value.last().isWhitespace() &&
            !BASE64_SENTINEL_REGEX.matches(value) &&
            value.all { ch -> ch.code in 0x20..0x7E }
        )
    if (isPlainAscii) return value
    return "=?base64?${Base64.encode(value.encodeToByteArray())}?="
}

public fun standardRequestHeaders(method: String, params: JsonObject?): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    out["Mcp-Method"] = encodeHeaderValue(method)
    val nameVal = when (method) {
        "tools/call", "prompts/get" -> params?.get("name")?.jsonPrimitive?.contentOrNull
        "resources/read" -> params?.get("uri")?.jsonPrimitive?.contentOrNull
        else -> null
    }
    if (nameVal != null) {
        out["Mcp-Name"] = encodeHeaderValue(nameVal)
    }
    return out
}

public fun toolHeaderBindings(inputSchema: JsonObject): ToolHeaderBindingsResult {
    val bindings = mutableListOf<ToolHeaderBinding>()
    val seenLower = HashSet<String>()

    fun walk(node: JsonObject, path: List<String>, depth: Int): String? {
        if (depth > MAX_SCHEMA_HEADER_DEPTH) return "Schema nesting exceeds $MAX_SCHEMA_HEADER_DEPTH"
        val header = node["x-mcp-header"]
        if (header != null) {
            val headerName = (header as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return "x-mcp-header must be a string"
            if (!RFC_9110_TOKEN_REGEX.matches(headerName)) {
                return "Invalid x-mcp-header token: '$headerName'"
            }
            if (path.isEmpty()) {
                return "x-mcp-header cannot appear on root schema"
            }
            val typeStr = (node["type"] as? JsonPrimitive)?.contentOrNull
            if (typeStr !in setOf("string", "integer", "boolean")) {
                return "x-mcp-header '$headerName' only allowed on string, integer, or boolean properties"
            }
            val lower = headerName.lowercase()
            if (!seenLower.add(lower)) {
                return "Duplicate x-mcp-header '$headerName'"
            }
            bindings += ToolHeaderBinding(path = path, headerName = headerName)
        }
        val props = node["properties"] as? JsonObject ?: return null
        for ((k, v) in props) {
            val child = v as? JsonObject ?: continue
            val err = walk(child, path + k, depth + 1)
            if (err != null) return err
        }
        return null
    }

    val err = walk(inputSchema, emptyList(), 0)
    return if (err != null) ToolHeaderBindingsResult.Invalid(err) else ToolHeaderBindingsResult.Valid(bindings)
}

public fun toolParamHeaders(bindings: List<ToolHeaderBinding>, args: JsonObject?): Map<String, String> {
    if (bindings.isEmpty() || args == null) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (binding in bindings) {
        var cur: JsonElement? = args
        for (seg in binding.path) {
            cur = (cur as? JsonObject)?.get(seg)
            if (cur == null) break
        }
        if (cur is JsonNull) continue
        val prim = cur as? JsonPrimitive ?: continue
        val encoded = if (prim.isString) encodeHeaderValue(prim.content) else prim.content
        out["Mcp-Param-${binding.headerName}"] = encoded
    }
    return out
}

public fun withStatelessMeta(
    params: JsonObject?,
    protocolVersion: String,
    clientInfo: McpImplementation,
    clientCapabilities: McpClientCapabilities,
    logLevel: McpLoggingLevel? = null,
): JsonObject = withStatelessMetaPreEncoded(
    params = params,
    protocolVersion = protocolVersion,
    clientInfoJson = dev.pik.ai.model.PikAiJson.encodeToJsonElement(McpImplementation.serializer(), clientInfo),
    clientCapabilitiesJson = dev.pik.ai.model.PikAiJson.encodeToJsonElement(McpClientCapabilities.serializer(), clientCapabilities),
    logLevelName = logLevel?.name?.lowercase(),
)

internal fun withStatelessMetaPreEncoded(
    params: JsonObject?,
    protocolVersion: String,
    clientInfoJson: JsonElement,
    clientCapabilitiesJson: JsonElement,
    logLevelName: String? = null,
): JsonObject {
    val existingMeta = params?.get("_meta") as? JsonObject
    val mergedMeta = buildJsonObject {
        existingMeta?.forEach { (k, v) -> put(k, v) }
        put("io.modelcontextprotocol/protocolVersion", protocolVersion)
        put("io.modelcontextprotocol/clientInfo", clientInfoJson)
        put("io.modelcontextprotocol/clientCapabilities", clientCapabilitiesJson)
        if (logLevelName != null) {
            put("io.modelcontextprotocol/logLevel", logLevelName)
        }
    }
    return buildJsonObject {
        params?.forEach { (k, v) ->
            if (k != "_meta") put(k, v)
        }
        put("_meta", mergedMeta)
    }
}

public fun readStatelessResult(value: JsonElement): StatelessResult {
    val obj = value as? JsonObject ?: return StatelessResult.Complete(value)
    val resultType = obj["resultType"]?.jsonPrimitive?.contentOrNull
        ?: return StatelessResult.Complete(value)
    return when (resultType) {
        "complete" -> StatelessResult.Complete(value)
        "input_required" -> {
            val rawReqs = obj["inputRequests"]
            val reqs = if (rawReqs == null || rawReqs is JsonNull) {
                emptyMap()
            } else {
                val reqObj = rawReqs as? JsonObject
                    ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "input_required inputRequests must be a JSON object")
                val parsed = LinkedHashMap<String, InputRequest>(reqObj.size)
                for ((key, item) in reqObj) {
                    val o = item as? JsonObject
                        ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Invalid input request entry '$key'")
                    val m = (o["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Input request '$key' missing string method")
                    val rawParams = o["params"]
                    if (rawParams != null && rawParams !is JsonNull && rawParams !is JsonObject) {
                        throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "Input request '$key' params must be an object")
                    }
                    parsed[key] = InputRequest(method = m, params = rawParams as? JsonObject)
                }
                parsed
            }
            val state = obj["requestState"]?.takeUnless { it is JsonNull }
            if (state != null && (state !is JsonPrimitive || !state.isString)) {
                throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "input_required requestState must be a string")
            }
            if (reqs.isEmpty() && state == null) {
                throw McpError(JsonRpcErrorCodes.INVALID_REQUEST, "input_required missing inputRequests and requestState")
            }
            StatelessResult.InputRequired(inputRequests = reqs, requestState = state)
        }
        else -> StatelessResult.Extension(resultType = resultType, result = value)
    }
}
