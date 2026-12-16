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
import kotlin.math.floor
import kotlin.math.truncate

/**
 * Compiled JSON Schema validator (supports Draft 2020-12 and Draft 7 keywords plus optional coercion).
 */
public class SchemaValidator internal constructor(
    private val rootSchema: JsonElement,
    private val options: CompileOptions,
) {
    init {
        validateRefs(rootSchema, mutableSetOf())
    }

    /** Returns true when [value] satisfies the schema without coercion. */
    public fun check(value: JsonElement): Boolean = errors(value).isEmpty()

    /** Returns all validation errors for [value] without coercion. */
    public fun errors(value: JsonElement): List<ValidationError> {
        val out = mutableListOf<ValidationError>()
        validateNode(rootSchema, value, "", out)
        return out
    }

    /** Validates [value] strictly without coercion. */
    public fun validate(value: JsonElement): ParseResult<JsonElement> {
        val errs = errors(value)
        return if (errs.isEmpty()) ParseResult.Ok(value) else ParseResult.Err(errs)
    }

    /** Coerces [value] towards the schema when [CompileOptions.coerce] is enabled. */
    public fun coerce(value: JsonElement): JsonElement {
        if (!options.coerce) return value
        val withoutNulls = dropOptionalNulls(value, rootSchema)
        val converted = convert(rootSchema, withoutNulls, mutableSetOf())
        return coerceTypes(converted, rootSchema)
    }

    /** Coerces [value] (when coercion is enabled) and validates the result. */
    public fun parse(value: JsonElement): ParseResult<JsonElement> {
        val candidate = if (options.coerce) coerce(value) else value
        return validate(candidate)
    }

    private fun validateRefs(schema: JsonElement, visited: MutableSet<String>) {
        if (schema !is JsonObject) return
        val ref = (schema["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ref != null && visited.add(ref)) {
            val target = resolveRef(ref)
            if (target == null && options.unresolvedRefs == UnresolvedRefPolicy.THROW) {
                throw IllegalArgumentException("Unresolved schema \$ref: $ref")
            }
            if (target != null) {
                validateRefs(target, visited)
            }
        }
        val nestedKeys = listOf("properties", "patternProperties", "\$defs", "definitions")
        for (key in nestedKeys) {
            val map = schema[key] as? JsonObject ?: continue
            for (child in map.values) validateRefs(child, visited)
        }
        val singleKeys = listOf("items", "additionalProperties", "not", "if", "then", "else", "contains", "propertyNames")
        for (key in singleKeys) {
            val child = schema[key] ?: continue
            if (child is JsonObject) validateRefs(child, visited)
            else if (child is JsonArray) child.forEach { validateRefs(it, visited) }
        }
        val arrayKeys = listOf("allOf", "anyOf", "oneOf", "prefixItems")
        for (key in arrayKeys) {
            val arr = schema[key] as? JsonArray ?: continue
            for (child in arr) validateRefs(child, visited)
        }
    }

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

    private fun passes(schema: JsonElement, value: JsonElement): Boolean {
        val temp = mutableListOf<ValidationError>()
        validateNode(schema, value, "", temp)
        return temp.isEmpty()
    }

    private fun validateNode(
        schema: JsonElement,
        value: JsonElement,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        if (schema is JsonPrimitive && schema.booleanOrNull != null) {
            if (schema.booleanOrNull == false) {
                errors += ValidationError(path, "false", "value is disallowed by schema")
            }
            return
        }
        if (schema !is JsonObject) return

        // $ref
        val ref = (schema["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ref != null) {
            val target = resolveRef(ref)
            if (target == null) {
                errors += ValidationError(path, "\$ref", "unresolved reference: $ref")
                return
            }
            validateNode(target, value, path, errors)
        }

        // const
        if ("const" in schema) {
            val expected = schema["const"]!!
            if (!jsonDeepEqual(value, expected)) {
                errors += ValidationError(path, "const", "expected $expected")
            }
        }

        // enum
        val enumArr = schema["enum"] as? JsonArray
        if (enumArr != null) {
            if (enumArr.none { jsonDeepEqual(value, it) }) {
                errors += ValidationError(path, "enum", "value must be one of ${enumArr.joinToString(", ")}")
            }
        }

        // type
        val types = extractTypes(schema)
        if (types.isNotEmpty() && types.none { matchesJsonType(value, it) }) {
            val expected = if (types.size == 1) types.first() else types.joinToString(" | ")
            errors += ValidationError(path, "type", "expected $expected, got ${describeJsonType(value)}")
        }

        // string keywords
        if (value is JsonPrimitive && value.isString) {
            val text = value.content
            val cpCount = countCodePoints(text)
            (schema["minLength"] as? JsonPrimitive)?.longOrNull?.let { min ->
                if (cpCount < min) {
                    errors += ValidationError(path, "minLength", "must have at least $min characters")
                }
            }
            (schema["maxLength"] as? JsonPrimitive)?.longOrNull?.let { max ->
                if (cpCount > max) {
                    errors += ValidationError(path, "maxLength", "must have at most $max characters")
                }
            }
            (schema["pattern"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { pat ->
                if (!Regex(pat).containsMatchIn(text)) {
                    errors += ValidationError(path, "pattern", "must match pattern /$pat/")
                }
            }
            (schema["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { fmt ->
                val check = options.formats[fmt]
                if (check != null && !check(text)) {
                    errors += ValidationError(path, "format", "must match format \"$fmt\"")
                }
            }
        }

        // number/integer keywords
        if (value is JsonPrimitive && !value.isString && value !is JsonNull && value.booleanOrNull == null) {
            val num = value.doubleOrNull
            if (num != null && num.isFinite()) {
                (schema["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { min ->
                    if (num < min) errors += ValidationError(path, "minimum", "must be >= $min")
                }
                (schema["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { max ->
                    if (num > max) errors += ValidationError(path, "maximum", "must be <= $max")
                }
                (schema["exclusiveMinimum"] as? JsonPrimitive)?.doubleOrNull?.let { exMin ->
                    if (num <= exMin) errors += ValidationError(path, "exclusiveMinimum", "must be > $exMin")
                }
                (schema["exclusiveMaximum"] as? JsonPrimitive)?.doubleOrNull?.let { exMax ->
                    if (num >= exMax) errors += ValidationError(path, "exclusiveMaximum", "must be < $exMax")
                }
                (schema["multipleOf"] as? JsonPrimitive)?.doubleOrNull?.let { mult ->
                    if (mult > 0.0) {
                        val quotient = num / mult
                        if (abs(quotient - kotlin.math.round(quotient)) > 1e-9) {
                            errors += ValidationError(path, "multipleOf", "must be a multiple of $mult")
                        }
                    }
                }
            }
        }

        // array keywords
        if (value is JsonArray) {
            (schema["minItems"] as? JsonPrimitive)?.longOrNull?.let { min ->
                if (value.size < min) errors += ValidationError(path, "minItems", "must contain at least $min items")
            }
            (schema["maxItems"] as? JsonPrimitive)?.longOrNull?.let { max ->
                if (value.size > max) errors += ValidationError(path, "maxItems", "must contain at most $max items")
            }
            if ((schema["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true) {
                var duplicate = false
                for (i in value.indices) {
                    for (j in i + 1 until value.size) {
                        if (jsonDeepEqual(value[i], value[j])) {
                            duplicate = true
                            break
                        }
                    }
                    if (duplicate) break
                }
                if (duplicate) {
                    errors += ValidationError(path, "uniqueItems", "array items must be unique")
                }
            }

            val prefixItems = (schema["prefixItems"] as? JsonArray) ?: (schema["items"] as? JsonArray)
            val restItems = when (val items = schema["items"]) {
                is JsonObject, is JsonPrimitive -> items
                else -> null
            }

            if (prefixItems != null) {
                for (i in value.indices) {
                    val itemPath = appendPointer(path, i.toString())
                    if (i < prefixItems.size) {
                        validateNode(prefixItems[i], value[i], itemPath, errors)
                    } else if (restItems != null) {
                        validateNode(restItems, value[i], itemPath, errors)
                    }
                }
            } else if (restItems != null) {
                for (i in value.indices) {
                    validateNode(restItems, value[i], appendPointer(path, i.toString()), errors)
                }
            }

            val contains = schema["contains"]
            if (contains != null) {
                val matchCount = value.count { passes(contains, it) }
                val minContains = (schema["minContains"] as? JsonPrimitive)?.longOrNull ?: 1L
                val maxContains = (schema["maxContains"] as? JsonPrimitive)?.longOrNull
                if (matchCount < minContains) {
                    errors += ValidationError(path, "contains", "must contain at least $minContains matching item(s)")
                }
                if (maxContains != null && matchCount > maxContains) {
                    errors += ValidationError(path, "maxContains", "must contain at most $maxContains matching item(s)")
                }
            }
        }

        // object keywords
        if (value is JsonObject) {
            (schema["minProperties"] as? JsonPrimitive)?.longOrNull?.let { min ->
                if (value.size < min) errors += ValidationError(path, "minProperties", "must have at least $min properties")
            }
            (schema["maxProperties"] as? JsonPrimitive)?.longOrNull?.let { max ->
                if (value.size > max) errors += ValidationError(path, "maxProperties", "must have at most $max properties")
            }

            val required = schema["required"] as? JsonArray
            if (required != null) {
                for (reqElem in required) {
                    val key = (reqElem as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                    if (key !in value) {
                        errors += ValidationError(appendPointer(path, key), "required", "missing required property \"$key\"")
                    }
                }
            }

            val properties = schema["properties"] as? JsonObject
            val patternProperties = (schema["patternProperties"] as? JsonObject)?.entries?.map { (pat, sub) ->
                Regex(pat) to sub
            }.orEmpty()
            val additionalProperties = schema["additionalProperties"]
            val propertyNamesSchema = schema["propertyNames"]

            for ((key, propValue) in value) {
                val propPath = appendPointer(path, key)
                if (propertyNamesSchema != null) {
                    validateNode(propertyNamesSchema, JsonPrimitive(key), propPath, errors)
                }
                var matched = false
                if (properties != null && key in properties) {
                    matched = true
                    validateNode(properties[key]!!, propValue, propPath, errors)
                }
                for ((regex, patSchema) in patternProperties) {
                    if (regex.containsMatchIn(key)) {
                        matched = true
                        validateNode(patSchema, propValue, propPath, errors)
                    }
                }
                if (!matched && additionalProperties != null) {
                    if (additionalProperties is JsonPrimitive && additionalProperties.booleanOrNull == false) {
                        errors += ValidationError(propPath, "additionalProperties", "unexpected property \"$key\"")
                    } else if (additionalProperties is JsonObject) {
                        validateNode(additionalProperties, propValue, propPath, errors)
                    }
                }
            }
        }

        // combinators
        (schema["allOf"] as? JsonArray)?.forEach { sub ->
            validateNode(sub, value, path, errors)
        }
        (schema["anyOf"] as? JsonArray)?.let { branches ->
            if (branches.none { passes(it, value) }) {
                errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
            }
        }
        (schema["oneOf"] as? JsonArray)?.let { branches ->
            val matchCount = branches.count { passes(it, value) }
            if (matchCount != 1) {
                errors += ValidationError(
                    path,
                    "oneOf",
                    "must match exactly one schema in oneOf (matched $matchCount)",
                )
            }
        }
        schema["not"]?.let { notSchema ->
            if (passes(notSchema, value)) {
                errors += ValidationError(path, "not", "must not match disallowed schema")
            }
        }
        schema["if"]?.let { ifSchema ->
            if (passes(ifSchema, value)) {
                schema["then"]?.let { validateNode(it, value, path, errors) }
            } else {
                schema["else"]?.let { validateNode(it, value, path, errors) }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Coercion pipeline (mirrors TS pi-schema's 3-pass Coercer)
    // -------------------------------------------------------------------------

    private fun dropOptionalNulls(value: JsonElement, schema: JsonElement): JsonElement {
        if (schema !is JsonObject) return value
        return when (value) {
            is JsonArray -> {
                var changed = false
                val items = value.mapIndexed { idx, item ->
                    val itemSchema = itemSchemaAt(schema, idx)
                    val next = if (itemSchema != null) dropOptionalNulls(item, itemSchema) else item
                    if (next !== item) changed = true
                    next
                }
                if (changed) JsonArray(items) else value
            }
            is JsonObject -> {
                val props = schema["properties"] as? JsonObject
                val patProps = (schema["patternProperties"] as? JsonObject)?.entries?.map { (p, s) ->
                    Regex(p) to s
                }.orEmpty()
                val addl = schema["additionalProperties"] as? JsonObject
                if (props == null && patProps.isEmpty() && addl == null) return value

                val required = (schema["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    ?.toSet()
                    .orEmpty()

                var changed = false
                val out = LinkedHashMap<String, JsonElement>(value.size)
                for ((key, v) in value) {
                    val propSchema = props?.get(key)
                    if (propSchema != null) {
                        val isRef = propSchema is JsonObject && propSchema["\$ref"] != null
                        if (v is JsonNull && key !in required && !isRef && !passes(propSchema, JsonNull)) {
                            changed = true
                            continue
                        }
                        var next = dropOptionalNulls(v, propSchema)
                        for ((rx, ps) in patProps) {
                            if (rx.containsMatchIn(key)) next = dropOptionalNulls(next, ps)
                        }
                        if (next !== v) changed = true
                        out[key] = next
                    } else {
                        var matched = false
                        var next = v
                        for ((rx, ps) in patProps) {
                            if (rx.containsMatchIn(key)) {
                                matched = true
                                next = dropOptionalNulls(next, ps)
                            }
                        }
                        if (!matched && addl != null) {
                            next = dropOptionalNulls(v, addl)
                        }
                        if (next !== v) changed = true
                        out[key] = next
                    }
                }
                if (changed) JsonObject(out) else value
            }
            else -> value
        }
    }

    private fun convert(schema: JsonElement, value: JsonElement, activeRefs: MutableSet<String>): JsonElement {
        if (schema !is JsonObject) return value

        val ref = (schema["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ref != null) {
            if (!activeRefs.add(ref)) return value
            return try {
                val target = resolveRef(ref) ?: return value
                convert(target, value, activeRefs)
            } finally {
                activeRefs.remove(ref)
            }
        }

        if ("const" in schema) {
            return convertLiteral(schema["const"]!!, value)
        }
        (schema["enum"] as? JsonArray)?.let { values ->
            if (values.any { jsonDeepEqual(it, value) }) return value
            for (member in values) {
                val candidate = convertLiteral(member, value)
                if (candidate != value && passes(schema, candidate)) return candidate
            }
            return value
        }
        (schema["anyOf"] as? JsonArray)?.let { branches ->
            return convertUnion(schema, branches, value, activeRefs)
        }
        (schema["oneOf"] as? JsonArray)?.let { branches ->
            return convertUnion(schema, branches, value, activeRefs)
        }
        (schema["allOf"] as? JsonArray)?.let { members ->
            var next = value
            for (member in members) {
                next = convert(member, next, activeRefs)
            }
            return convertObjectMembersIfDeclared(schema, next, activeRefs)
        }

        val typeStr = (schema["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return when (typeStr) {
            "string" -> tryToString(value) ?: value
            "number" -> tryToNumber(value) ?: value
            "integer" -> tryToInteger(value) ?: value
            "boolean" -> tryToBoolean(value) ?: value
            "null" -> tryToNull(value) ?: value
            "array" -> convertArray(schema, value, activeRefs)
            "object" -> convertObject(schema, value, activeRefs)
            null -> {
                if ("properties" in schema || "patternProperties" in schema) {
                    convertObject(schema, value, activeRefs)
                } else if ("items" in schema || "prefixItems" in schema) {
                    convertArray(schema, value, activeRefs)
                } else {
                    value
                }
            }
            else -> value
        }
    }

    private fun convertUnion(
        schema: JsonObject,
        branches: JsonArray,
        value: JsonElement,
        activeRefs: MutableSet<String>,
    ): JsonElement {
        if (branches.any { passes(it, value) }) {
            return convertObjectMembersIfDeclared(schema, value, activeRefs)
        }
        for (branch in branches) {
            val candidate = convertObjectMembersIfDeclared(schema, convert(branch, value, activeRefs), activeRefs)
            if (passes(schema, candidate)) return candidate
        }
        return convertObjectMembersIfDeclared(schema, value, activeRefs)
    }

    private fun convertObjectMembersIfDeclared(
        schema: JsonObject,
        value: JsonElement,
        activeRefs: MutableSet<String>,
    ): JsonElement {
        val declares = "properties" in schema || "patternProperties" in schema || "additionalProperties" in schema
        return if (declares) convertObject(schema, value, activeRefs) else value
    }

    private fun convertArray(
        schema: JsonObject,
        value: JsonElement,
        activeRefs: MutableSet<String>,
    ): JsonElement {
        val prefix = (schema["items"] as? JsonArray) ?: (schema["prefixItems"] as? JsonArray)
        if (prefix != null) {
            if (value !is JsonArray) return value
            val rest = if (schema["items"] is JsonArray) null else schema["items"]
            var changed = false
            val mapped = value.mapIndexed { idx, item ->
                val sub = if (idx < prefix.size) prefix[idx] else rest
                val next = if (sub != null) convert(sub, item, activeRefs) else item
                if (next !== item) changed = true
                next
            }
            return if (changed) JsonArray(mapped) else value
        }
        val itemSchema = schema["items"]
        if (value is JsonArray) {
            if (itemSchema == null) return value
            var changed = false
            val mapped = value.map { item ->
                val next = convert(itemSchema, item, activeRefs)
                if (next !== item) changed = true
                next
            }
            return if (changed) JsonArray(mapped) else value
        }
        // Wrap single non-array value into a 1-element array
        val wrapped = if (itemSchema != null) convert(itemSchema, value, activeRefs) else value
        return JsonArray(listOf(wrapped))
    }

    private fun convertObject(
        schema: JsonObject,
        value: JsonElement,
        activeRefs: MutableSet<String>,
    ): JsonElement {
        if (value !is JsonObject) return value
        val props = schema["properties"] as? JsonObject
        val patProps = (schema["patternProperties"] as? JsonObject)?.entries?.map { (p, s) ->
            Regex(p) to s
        }.orEmpty()
        val addl = schema["additionalProperties"] as? JsonObject

        var changed = false
        val out = LinkedHashMap<String, JsonElement>(value.size)
        for ((key, v) in value) {
            var next = v
            var matched = false
            if (props != null && key in props) {
                matched = true
                next = convert(props[key]!!, next, activeRefs)
            }
            for ((rx, ps) in patProps) {
                if (rx.containsMatchIn(key)) {
                    matched = true
                    next = convert(ps, next, activeRefs)
                }
            }
            if (!matched && addl != null) {
                next = convert(addl, next, activeRefs)
            }
            if (next !== v) changed = true
            out[key] = next
        }
        return if (changed) JsonObject(out) else value
    }

    private fun coerceTypes(value: JsonElement, schema: JsonElement): JsonElement {
        if (schema !is JsonObject) return value
        var next = value
        (schema["allOf"] as? JsonArray)?.forEach { member -> next = coerceTypes(next, member) }
        (schema["anyOf"] as? JsonArray)?.let { branches -> next = coerceUnion(next, branches) }
        (schema["oneOf"] as? JsonArray)?.let { branches -> next = coerceUnion(next, branches) }

        val types = extractTypes(schema)
        val matchesUnionMember = types.size > 1 && types.any { matchesJsonType(next, it) }
        if (types.isNotEmpty() && !matchesUnionMember) {
            for (type in types) {
                val candidate = coercePrimitive(next, type)
                if (candidate != next) {
                    next = candidate
                    break
                }
            }
        }
        if ("object" in types && next is JsonObject) {
            next = coerceObjectProperties(next, schema)
        }
        if ("array" in types && next is JsonArray) {
            next = coerceArrayItems(next, schema)
        }
        return next
    }

    private fun coerceUnion(value: JsonElement, branches: JsonArray): JsonElement {
        for (branch in branches) {
            if (passes(branch, value)) return value
        }
        for (branch in branches) {
            val coerced = coerceTypes(value, branch)
            if (passes(branch, coerced)) return coerced
        }
        return value
    }

    private fun coerceObjectProperties(value: JsonObject, schema: JsonObject): JsonObject {
        val props = schema["properties"] as? JsonObject
        val patProps = (schema["patternProperties"] as? JsonObject)?.entries?.map { (p, s) ->
            Regex(p) to s
        }.orEmpty()
        val addl = schema["additionalProperties"] as? JsonObject
        if (props == null && patProps.isEmpty() && addl == null) return value

        var changed = false
        val out = LinkedHashMap<String, JsonElement>(value.size)
        for ((key, v) in value) {
            var next = v
            var matched = false
            if (props != null && key in props) {
                matched = true
                next = coerceTypes(next, props[key]!!)
            }
            for ((rx, ps) in patProps) {
                if (rx.containsMatchIn(key)) {
                    matched = true
                    next = coerceTypes(next, ps)
                }
            }
            if (!matched && addl != null) {
                next = coerceTypes(next, addl)
            }
            if (next !== v) changed = true
            out[key] = next
        }
        return if (changed) JsonObject(out) else value
    }

    private fun coerceArrayItems(value: JsonArray, schema: JsonObject): JsonArray {
        var changed = false
        val out = value.mapIndexed { idx, item ->
            val itemSchema = itemSchemaAt(schema, idx)
            val next = if (itemSchema != null) coerceTypes(item, itemSchema) else item
            if (next !== item) changed = true
            next
        }
        return if (changed) JsonArray(out) else value
    }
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

private fun itemSchemaAt(schema: JsonObject, index: Int): JsonElement? {
    val items = schema["items"]
    if (items is JsonArray) return items.getOrNull(index)
    val prefix = schema["prefixItems"] as? JsonArray
    if (prefix != null && index < prefix.size) return prefix[index]
    return items
}

private fun matchesJsonType(value: JsonElement, type: String): Boolean = when (type) {
    "null" -> value is JsonNull
    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
    "string" -> value is JsonPrimitive && value.isString
    "number" -> value is JsonPrimitive && !value.isString && value !is JsonNull &&
        value.booleanOrNull == null && value.doubleOrNull?.isFinite() == true
    "integer" -> {
        if (value !is JsonPrimitive || value.isString || value is JsonNull || value.booleanOrNull != null) {
            false
        } else if (value.longOrNull != null) {
            true
        } else {
            val d = value.doubleOrNull
            d != null && d.isFinite() && floor(d) == d
        }
    }
    "array" -> value is JsonArray
    "object" -> value is JsonObject
    else -> false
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

private fun tryToInteger(value: JsonElement): JsonPrimitive? {
    val num = tryToNumber(value) ?: return null
    num.longOrNull?.let { return JsonPrimitive(it) }
    val d = num.doubleOrNull ?: return null
    if (!d.isFinite()) return null
    return JsonPrimitive(truncate(d).toLong())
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
                ?: trimmed.toDoubleOrNull()?.takeIf { it.isFinite() && floor(it) == it }?.let { JsonPrimitive(it.toLong()) }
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
