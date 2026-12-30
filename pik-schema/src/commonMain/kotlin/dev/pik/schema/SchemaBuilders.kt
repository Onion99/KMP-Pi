package dev.pik.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Ergonomic builders producing standard JSON Schema [JsonObject] definitions.
 */
public class ObjectSchemaBuilder internal constructor() {
    private val properties = LinkedHashMap<String, JsonObject>()
    private val requiredKeys = mutableListOf<String>()
    public var description: String? = null
    public var additionalProperties: Boolean? = null

    public fun required(name: String, schema: JsonObject) {
        properties[name] = schema
        requiredKeys += name
    }

    public fun optional(name: String, schema: JsonObject) {
        properties[name] = schema
    }

    internal fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        description?.let { put("description", it) }
        put("properties", JsonObject(properties))
        if (requiredKeys.isNotEmpty()) {
            put("required", JsonArray(requiredKeys.map(::JsonPrimitive)))
        }
        additionalProperties?.let { put("additionalProperties", it) }
    }
}

public fun schemaObject(block: ObjectSchemaBuilder.() -> Unit): JsonObject =
    ObjectSchemaBuilder().apply(block).build()

public fun schemaString(
    description: String? = null,
    minLength: Int? = null,
    maxLength: Int? = null,
    pattern: String? = null,
    format: String? = null,
): JsonObject = buildJsonObject {
    put("type", "string")
    description?.let { put("description", it) }
    minLength?.let { put("minLength", it) }
    maxLength?.let { put("maxLength", it) }
    pattern?.let { put("pattern", it) }
    format?.let { put("format", it) }
}

public fun schemaInteger(
    description: String? = null,
    minimum: Long? = null,
    maximum: Long? = null,
): JsonObject = buildJsonObject {
    put("type", "integer")
    description?.let { put("description", it) }
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
}

public fun schemaNumber(
    description: String? = null,
    minimum: Double? = null,
    maximum: Double? = null,
): JsonObject = buildJsonObject {
    put("type", "number")
    description?.let { put("description", it) }
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
}

public fun schemaBoolean(description: String? = null): JsonObject = buildJsonObject {
    put("type", "boolean")
    description?.let { put("description", it) }
}

public fun schemaArray(
    items: JsonObject,
    description: String? = null,
    minItems: Int? = null,
    maxItems: Int? = null,
): JsonObject = buildJsonObject {
    put("type", "array")
    put("items", items)
    description?.let { put("description", it) }
    minItems?.let { put("minItems", it) }
    maxItems?.let { put("maxItems", it) }
}

public fun schemaEnum(
    values: List<String>,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "string")
    put("enum", JsonArray(values.map(::JsonPrimitive)))
    description?.let { put("description", it) }
}

public fun schemaConst(value: JsonElement, description: String? = null): JsonObject = buildJsonObject {
    put("const", value)
    description?.let { put("description", it) }
}

public fun schemaAnyOf(vararg branches: JsonObject, description: String? = null): JsonObject = buildJsonObject {
    put("anyOf", JsonArray(branches.toList()))
    description?.let { put("description", it) }
}

public fun schemaOneOf(vararg branches: JsonObject, description: String? = null): JsonObject = buildJsonObject {
    put("oneOf", JsonArray(branches.toList()))
    description?.let { put("description", it) }
}

public fun schemaNullable(inner: JsonObject, description: String? = null): JsonObject =
    schemaAnyOf(inner, buildJsonObject { put("type", "null") }, description = description)
