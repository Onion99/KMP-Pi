package dev.pik.mcp.config

import dev.pik.ai.auth.sha256
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

public const val MAX_MCP_TOOL_NAME_LENGTH: Int = 64

private val DISALLOWED_TOOL_NAME_CHARS = Regex("[^A-Za-z0-9_]")

/**
 * Formats an MCP tool name (`mcp__<server>__<tool>`), sanitizing disallowed characters and
 * appending an 8-hex SHA-256 suffix when exceeding 64 chars or colliding with [isTaken].
 * Mirrors TS `@earendil-works/pik-mcp` `naming.ts`.
 */
public fun createMcpToolName(
    server: String,
    tool: String,
    isTaken: (String) -> Boolean = { false },
): String {
    val base = "mcp__${server}__${tool}".replace(DISALLOWED_TOOL_NAME_CHARS, "_")
    if (base.length <= MAX_MCP_TOOL_NAME_LENGTH && !isTaken(base)) {
        return base
    }
    val digest = sha256("$server\u0000$tool".encodeToByteArray())
    val suffix = buildString(8) {
        val hex = "0123456789abcdef"
        for (i in 0 until 4) {
            val v = digest[i].toInt() and 0xFF
            append(hex[v ushr 4])
            append(hex[v and 0x0F])
        }
    }
    val prefixLimit = MAX_MCP_TOOL_NAME_LENGTH - 1 - suffix.length
    val prefix = if (base.length > prefixLimit) base.substring(0, prefixLimit) else base
    return "${prefix}_$suffix"
}

public fun mcpNamespace(server: String): String =
    "mcp__${server.replace('-', '_').replace(DISALLOWED_TOOL_NAME_CHARS, "_")}"

public fun mcpServerSummary(description: String?, instructions: String?): String? {
    val raw = description?.takeIf { it.isNotBlank() } ?: instructions?.takeIf { it.isNotBlank() } ?: return null
    return raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
}

/**
 * Guarantees a tool's `inputSchema` has `type` (default `"object"`) and `properties: {}` when absent.
 */
public fun normalizeMcpInputSchema(schema: JsonObject): JsonObject {
    val hasType = "type" in schema
    val hasProps = "properties" in schema
    if (hasType && hasProps) return schema
    return buildJsonObject {
        if (!hasType) put("type", "object")
        for ((k, v) in schema) put(k, v)
        if (!hasProps) put("properties", JsonObject(emptyMap()))
    }
}

/**
 * Wraps an MCP tool's optional `outputSchema` into a `CallToolResult` JSON Schema,
 * relocating local `#` / `#/...` `$ref` pointers under `#/properties/structuredContent`.
 */
public fun createMcpResultSchema(structuredContentSchema: JsonObject? = null): JsonObject = buildJsonObject {
    put("type", "object")
    put("additionalProperties", true)
    put("required", buildJsonArray { add(JsonPrimitive("content")) })
    put("properties", buildJsonObject {
        put("content", buildJsonObject {
            put("type", "array")
            put("items", buildJsonObject { put("type", "object") })
        })
        if (structuredContentSchema != null) {
            put("structuredContent", relocateLocalRefs(structuredContentSchema, "#/properties/structuredContent"))
        }
        put("isError", buildJsonObject { put("type", "boolean") })
    })
}

private fun relocateLocalRefs(elem: JsonElement, prefix: String): JsonElement = when (elem) {
    is JsonObject -> buildJsonObject {
        for ((k, v) in elem) {
            if (k == "\$ref" && v is JsonPrimitive && v.isString) {
                val ref = v.content
                val relocated = when {
                    ref == "#" -> prefix
                    ref.startsWith("#/") -> "$prefix/${ref.removePrefix("#/")}"
                    else -> ref
                }
                put(k, relocated)
            } else {
                put(k, relocateLocalRefs(v, prefix))
            }
        }
    }
    is JsonArray -> JsonArray(elem.map { relocateLocalRefs(it, prefix) })
    else -> elem
}
