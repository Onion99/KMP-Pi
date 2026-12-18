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

private const val TYPE_NULL: Int = 1 shl 0
private const val TYPE_BOOLEAN: Int = 1 shl 1
private const val TYPE_STRING: Int = 1 shl 2
private const val TYPE_NUMBER: Int = 1 shl 3
private const val TYPE_INTEGER: Int = 1 shl 4
private const val TYPE_ARRAY: Int = 1 shl 5
private const val TYPE_OBJECT: Int = 1 shl 6

private const val MAX_LISTED_ENUM_VALUES: Int = 20
private const val MEMO_RING_CAP: Int = 32

private const val ENUM_KIND_NULL: Int = 0
private const val ENUM_KIND_STRING: Int = 1
private const val ENUM_KIND_BOOL: Int = 2
private const val ENUM_KIND_INT: Int = 3
private const val ENUM_KIND_NUM: Int = 4

private class TaggedUnionDispatch(
    val tagKey: String,
    val byTag: Map<String, List<CompiledNode>>,
    val allRequireObject: Boolean,
)

private class MemoRing {
    private val keys = arrayOfNulls<JsonElement>(MEMO_RING_CAP)
    private val values = arrayOfNulls<JsonElement>(MEMO_RING_CAP)
    private var size: Int = 0
    private var nextSlot: Int = 0

    fun lookup(key: JsonElement): JsonElement? {
        for (i in 0 until size) {
            if (keys[i] === key) return values[i]
        }
        return null
    }

    fun store(key: JsonElement, value: JsonElement) {
        val slot = nextSlot
        keys[slot] = key
        values[slot] = value
        nextSlot = (slot + 1) and (MEMO_RING_CAP - 1)
        if (size < MEMO_RING_CAP) size++
    }
}

private class CoercionState {
    private val activeConvert = HashMap<CompiledNode, ArrayList<JsonElement>>()
    private val activeCoerce = HashMap<CompiledNode, ArrayList<JsonElement>>()
    private val activeDrop = HashMap<CompiledNode, ArrayList<JsonElement>>()
    private val convertUnionMemo = HashMap<CompiledNode, MemoRing>()
    private val coerceUnionMemo = HashMap<CompiledNode, MemoRing>()

    fun enterDrop(node: CompiledNode, value: JsonElement): Boolean = enter(activeDrop, node, value)
    fun leaveDrop(node: CompiledNode) = leave(activeDrop, node)

    fun enterConvert(node: CompiledNode, value: JsonElement): Boolean = enter(activeConvert, node, value)
    fun leaveConvert(node: CompiledNode) = leave(activeConvert, node)

    fun enterCoerce(node: CompiledNode, value: JsonElement): Boolean = enter(activeCoerce, node, value)
    fun leaveCoerce(node: CompiledNode) = leave(activeCoerce, node)

    fun lookupConvertUnion(node: CompiledNode, value: JsonElement): JsonElement? = convertUnionMemo[node]?.lookup(value)
    fun storeConvertUnion(node: CompiledNode, value: JsonElement, result: JsonElement) {
        convertUnionMemo.getOrPut(node) { MemoRing() }.store(value, result)
    }

    fun lookupCoerceUnion(node: CompiledNode, value: JsonElement): JsonElement? = coerceUnionMemo[node]?.lookup(value)
    fun storeCoerceUnion(node: CompiledNode, value: JsonElement, result: JsonElement) {
        coerceUnionMemo.getOrPut(node) { MemoRing() }.store(value, result)
    }

    private fun enter(
        table: HashMap<CompiledNode, ArrayList<JsonElement>>,
        node: CompiledNode,
        value: JsonElement,
    ): Boolean {
        val list = table.getOrPut(node) { ArrayList(2) }
        for (i in list.indices) {
            if (list[i] === value) return false
        }
        list.add(value)
        return true
    }

    private fun leave(table: HashMap<CompiledNode, ArrayList<JsonElement>>, node: CompiledNode) {
        val list = table[node] ?: return
        if (list.isNotEmpty()) list.removeAt(list.lastIndex)
    }
}

private class CompiledNode(
    val raw: JsonElement,
    val boolSchema: Boolean?,
    val ref: String?,
    val hasConst: Boolean,
    val constValue: JsonElement?,
    val enumValues: List<JsonElement>?,
    val enumStringSet: Set<String>?,
    val enumCanonicalSet: Set<CanonicalJsonKey>?,
    val enumPrimitiveKinds: IntArray? = null,
    val enumLongSet: Set<Long>? = null,
    val typeMask: Int,
    val typeNames: List<String>,
    val singleTypeName: String?,
    // String constraints
    val minLength: Long?,
    val maxLength: Long?,
    val patternRaw: String?,
    val patternRegex: Regex?,
    val formatName: String?,
    val formatChecker: ((String) -> Boolean)?,
    // Numeric constraints
    val minimum: Double?,
    val maximum: Double?,
    val exclusiveMinimum: Double?,
    val exclusiveMaximum: Double?,
    val multipleOf: Double?,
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
    val properties: Map<String, CompiledNode>?,
    val patternProperties: List<Pair<Regex, CompiledNode>>?,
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
    val hasSiblingConstraintsBesidesUnion: Boolean = false,
    // Pre-computed coercion flags
    val declaresObjectMembers: Boolean,
    val declaresArrayMembers: Boolean,
    var resolvedRef: CompiledNode? = null,
    var refMayCycle: Boolean = false,
)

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

    init {
        val refs = HashMap<String, CompiledNode?>()
        val regexes = HashMap<String, Regex>()
        val visitedRefs = HashSet<String>()
        rootNode = compileNode(rootSchema, visitedRefs, refs, regexes)
        compiledRefs = refs
        linkResolvedRefs(rootNode, HashSet(), HashMap())
        buildTaggedUnionDispatches(rootNode, HashSet())
    }

    private fun linkResolvedRefs(
        node: CompiledNode,
        seen: MutableSet<CompiledNode>,
        refCycleCache: MutableMap<String, Boolean>,
    ) {
        if (!seen.add(node)) return
        val ref = node.ref
        if (ref != null) {
            val target = resolveCompiledRef(ref)
            node.resolvedRef = target
            if (target != null) {
                // Determine if following $ref edges from `target` can ever reach `ref` again (same-value cycle)
                node.refMayCycle = refCycleCache.getOrPut(ref) {
                    canReachRefOnSameValue(target, ref, HashSet())
                }
                linkResolvedRefs(target, seen, refCycleCache)
            }
        }
        node.prefixItems?.forEach { linkResolvedRefs(it, seen, refCycleCache) }
        node.restItems?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.contains?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.properties?.values?.forEach { linkResolvedRefs(it, seen, refCycleCache) }
        node.patternProperties?.forEach { linkResolvedRefs(it.second, seen, refCycleCache) }
        node.additionalPropertiesNode?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.propertyNames?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.allOf?.forEach { linkResolvedRefs(it, seen, refCycleCache) }
        node.anyOf?.forEach { linkResolvedRefs(it, seen, refCycleCache) }
        node.oneOf?.forEach { linkResolvedRefs(it, seen, refCycleCache) }
        node.not?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.ifNode?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.thenNode?.let { linkResolvedRefs(it, seen, refCycleCache) }
        node.elseNode?.let { linkResolvedRefs(it, seen, refCycleCache) }
    }

    private fun buildTaggedUnionDispatches(node: CompiledNode, seen: MutableSet<CompiledNode>) {
        if (!seen.add(node)) return
        if (node.anyOf != null && node.anyOfConstStrings == null) {
            node.anyOfTagged = extractTaggedUnionDispatch(node.anyOf)
        }
        if (node.oneOf != null && node.oneOfConstStrings == null) {
            node.oneOfTagged = extractTaggedUnionDispatch(node.oneOf)
        }
        node.resolvedRef?.let { buildTaggedUnionDispatches(it, seen) }
        node.prefixItems?.forEach { buildTaggedUnionDispatches(it, seen) }
        node.restItems?.let { buildTaggedUnionDispatches(it, seen) }
        node.contains?.let { buildTaggedUnionDispatches(it, seen) }
        node.properties?.values?.forEach { buildTaggedUnionDispatches(it, seen) }
        node.patternProperties?.forEach { buildTaggedUnionDispatches(it.second, seen) }
        node.additionalPropertiesNode?.let { buildTaggedUnionDispatches(it, seen) }
        node.propertyNames?.let { buildTaggedUnionDispatches(it, seen) }
        node.allOf?.forEach { buildTaggedUnionDispatches(it, seen) }
        node.anyOf?.forEach { buildTaggedUnionDispatches(it, seen) }
        node.oneOf?.forEach { buildTaggedUnionDispatches(it, seen) }
        node.not?.let { buildTaggedUnionDispatches(it, seen) }
        node.ifNode?.let { buildTaggedUnionDispatches(it, seen) }
        node.thenNode?.let { buildTaggedUnionDispatches(it, seen) }
        node.elseNode?.let { buildTaggedUnionDispatches(it, seen) }
    }

    private fun canReachRefOnSameValue(
        node: CompiledNode,
        targetRef: String,
        visited: MutableSet<CompiledNode>,
    ): Boolean {
        if (!visited.add(node)) return false
        val ref = node.ref
        if (ref != null) {
            if (ref == targetRef) return true
            val next = resolveCompiledRef(ref)
            if (next != null && canReachRefOnSameValue(next, targetRef, visited)) return true
        }
        node.allOf?.forEach { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.anyOf?.forEach { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.oneOf?.forEach { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.not?.let { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.ifNode?.let { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.thenNode?.let { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        node.elseNode?.let { if (canReachRefOnSameValue(it, targetRef, visited)) return true }
        return false
    }

    /** Returns true when [value] satisfies the schema without coercion. */
    public fun check(value: JsonElement): Boolean =
        checkCompiled(rootNode, value, emptySet(), strictInteger = false)

    /** Returns all validation errors for [value] without coercion. */
    public fun errors(value: JsonElement): List<ValidationError> {
        val out = mutableListOf<ValidationError>()
        validateCompiled(rootNode, value, "", out, emptySet())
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
        val state = CoercionState()
        val withoutNulls = dropOptionalNulls(value, rootNode, state)
        val converted = convert(rootNode, withoutNulls, state)
        return coerceTypes(converted, rootNode, state)
    }

    /**
     * Coerces [value] (when coercion is enabled) and validates the result.
     * Fast-paths already-valid inputs in a single zero-allocation pass without running coercion.
     */
    public fun parse(value: JsonElement): ParseResult<JsonElement> {
        if (checkCompiled(rootNode, value, emptySet(), strictInteger = options.coerce)) {
            return ParseResult.Ok(value)
        }
        if (!options.coerce) {
            return ParseResult.Err(errors(value))
        }
        val candidate = coerce(value)
        return if (checkCompiled(rootNode, candidate, emptySet(), strictInteger = false)) {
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
        regexes: MutableMap<String, Regex>,
    ): CompiledNode {
        if (schema is JsonPrimitive && schema.booleanOrNull != null) {
            return CompiledNode(
                raw = schema,
                boolSchema = schema.booleanOrNull,
                ref = null,
                hasConst = false,
                constValue = null,
                enumValues = null,
                enumStringSet = null,
                enumCanonicalSet = null,
                typeMask = 0,
                typeNames = emptyList(),
                singleTypeName = null,
                minLength = null,
                maxLength = null,
                patternRaw = null,
                patternRegex = null,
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
                enumCanonicalSet = null,
                typeMask = 0,
                typeNames = emptyList(),
                singleTypeName = null,
                minLength = null,
                maxLength = null,
                patternRaw = null,
                patternRegex = null,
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
                refs[ref] = compileNode(targetRaw, visitedRefs, refs, regexes)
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
        val enumCanonicalSet = if (enumStringSet == null && enumValues != null && enumValues.size >= 4) {
            var kindMask = 0
            val kindsBuf = IntArray(5)
            var kindsCount = 0
            HashSet<CanonicalJsonKey>(enumValues.size * 2).apply {
                for (el in enumValues) {
                    add(CanonicalJsonKey(el))
                    if (el is JsonPrimitive) {
                        val kind = when {
                            el is JsonNull -> ENUM_KIND_NULL
                            el.isString -> ENUM_KIND_STRING
                            el.booleanOrNull != null -> ENUM_KIND_BOOL
                            el.longOrNull != null -> {
                                (enumLongSet ?: HashSet<Long>().also { enumLongSet = it }).add(el.longOrNull!!)
                                ENUM_KIND_INT
                            }
                            el.doubleOrNull != null -> ENUM_KIND_NUM
                            else -> -1
                        }
                        if (kind >= 0 && (kindMask and (1 shl kind)) == 0) {
                            kindMask = kindMask or (1 shl kind)
                            kindsBuf[kindsCount++] = kind
                        }
                    }
                }
                if (kindsCount > 0) {
                    enumPrimitiveKinds = kindsBuf.copyOf(kindsCount)
                }
            }
        } else {
            null
        }

        val typeNames = extractTypes(schema)
        val typeMask = computeTypeMask(typeNames)
        val singleTypeName = (schema["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content

        val minLength = (schema["minLength"] as? JsonPrimitive)?.longOrNull
        val maxLength = (schema["maxLength"] as? JsonPrimitive)?.longOrNull
        val patternRaw = (schema["pattern"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val patternRegex = patternRaw?.let { pat ->
            regexes[pat] ?: runCatching { Regex(pat) }.getOrNull()?.also { regexes[pat] = it }
        }
        val formatName = (schema["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val formatChecker = formatName?.let { options.formats[it] }

        val minimum = (schema["minimum"] as? JsonPrimitive)?.doubleOrNull
        val maximum = (schema["maximum"] as? JsonPrimitive)?.doubleOrNull
        val exclusiveMinimum = (schema["exclusiveMinimum"] as? JsonPrimitive)?.doubleOrNull
        val exclusiveMaximum = (schema["exclusiveMaximum"] as? JsonPrimitive)?.doubleOrNull
        val multipleOf = (schema["multipleOf"] as? JsonPrimitive)?.doubleOrNull
        val hasNumericBounds = minimum != null || maximum != null ||
            exclusiveMinimum != null || exclusiveMaximum != null || multipleOf != null

        val minItems = (schema["minItems"] as? JsonPrimitive)?.longOrNull
        val maxItems = (schema["maxItems"] as? JsonPrimitive)?.longOrNull
        val uniqueItems = (schema["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true
        val rawItems = schema["items"]
        val itemsIsArray = rawItems is JsonArray
        val rawPrefix = (schema["prefixItems"] as? JsonArray) ?: (rawItems as? JsonArray)
        val prefixItems = rawPrefix?.map { compileNode(it, visitedRefs, refs, regexes) }
        val restItems = when (rawItems) {
            is JsonObject, is JsonPrimitive -> compileNode(rawItems, visitedRefs, refs, regexes)
            else -> null
        }
        val contains = schema["contains"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val minContains = (schema["minContains"] as? JsonPrimitive)?.longOrNull ?: 1L
        val maxContains = (schema["maxContains"] as? JsonPrimitive)?.longOrNull
        val hasArrayConstraints = minItems != null || maxItems != null || uniqueItems ||
            prefixItems != null || restItems != null || contains != null

        val minProperties = (schema["minProperties"] as? JsonPrimitive)?.longOrNull
        val maxProperties = (schema["maxProperties"] as? JsonPrimitive)?.longOrNull
        val requiredList = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty()
        val requiredSet = if (requiredList.isEmpty()) emptySet() else requiredList.toHashSet()
        val properties = (schema["properties"] as? JsonObject)?.let { propsObj ->
            HashMap<String, CompiledNode>(propsObj.size * 2).apply {
                for ((k, v) in propsObj) put(k, compileNode(v, visitedRefs, refs, regexes))
            }
        }
        val patternProperties = (schema["patternProperties"] as? JsonObject)?.let { patObj ->
            patObj.entries.mapNotNull { (pat, ps) ->
                val compiled = regexes[pat] ?: runCatching { Regex(pat) }.getOrNull()?.also { regexes[pat] = it }
                    ?: return@mapNotNull null
                compiled to compileNode(ps, visitedRefs, refs, regexes)
            }.takeIf { it.isNotEmpty() }
        }
        val rawAddl = schema["additionalProperties"]
        val additionalPropertiesFalse = rawAddl is JsonPrimitive && rawAddl.booleanOrNull == false
        val additionalPropertiesNode = if (rawAddl is JsonObject) compileNode(rawAddl, visitedRefs, refs, regexes) else null
        val propertyNames = schema["propertyNames"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val hasObjectConstraints = minProperties != null || maxProperties != null ||
            requiredList.isNotEmpty() || properties != null || patternProperties != null ||
            additionalPropertiesFalse || additionalPropertiesNode != null || propertyNames != null

        val allOf = (schema["allOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, regexes) }
        val anyOf = (schema["anyOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, regexes) }
        val oneOf = (schema["oneOf"] as? JsonArray)?.map { compileNode(it, visitedRefs, refs, regexes) }
        val not = schema["not"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val ifNode = schema["if"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val thenNode = schema["then"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val elseNode = schema["else"]?.let { compileNode(it, visitedRefs, refs, regexes) }
        val hasCombinators = allOf != null || anyOf != null || oneOf != null || not != null || ifNode != null
        val anyOfConstStrings = anyOf?.let { extractConstStringUnion(it, exactOnce = false) }
        val oneOfConstStrings = oneOf?.let { extractConstStringUnion(it, exactOnce = true) }
        val hasSiblingConstraintsBesidesUnion = ref != null || hasConst || enumValues != null || typeMask != 0 ||
            minLength != null || maxLength != null || patternRegex != null || formatChecker != null ||
            hasNumericBounds || hasArrayConstraints || hasObjectConstraints ||
            allOf != null || not != null || ifNode != null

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
            enumCanonicalSet = enumCanonicalSet,
            enumPrimitiveKinds = enumPrimitiveKinds,
            enumLongSet = enumLongSet,
            typeMask = typeMask,
            typeNames = typeNames,
            singleTypeName = singleTypeName,
            minLength = minLength,
            maxLength = maxLength,
            patternRaw = patternRaw,
            patternRegex = patternRegex,
            formatName = formatName,
            formatChecker = formatChecker,
            minimum = minimum,
            maximum = maximum,
            exclusiveMinimum = exclusiveMinimum,
            exclusiveMaximum = exclusiveMaximum,
            multipleOf = multipleOf,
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

    private fun passes(node: CompiledNode, value: JsonElement, activeRefsOnValue: Set<String> = emptySet()): Boolean =
        checkCompiled(node, value, activeRefsOnValue, strictInteger = false)

    private fun checkCompiled(
        node: CompiledNode,
        value: JsonElement,
        activeRefsOnValue: Set<String>,
        strictInteger: Boolean,
    ): Boolean {
        node.boolSchema?.let { return it }

        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return false
            if (!node.refMayCycle) {
                if (!checkCompiled(target, value, activeRefsOnValue, strictInteger)) return false
            } else if (ref !in activeRefsOnValue) {
                if (!checkCompiled(target, value, activeRefsOnValue + ref, strictInteger)) return false
            }
        }

        if (node.hasConst) {
            if (!jsonDeepEqual(value, node.constValue!!)) return false
        }

        val enumStrSet = node.enumStringSet
        if (enumStrSet != null) {
            if (value !is JsonPrimitive || !value.isString || value.content !in enumStrSet) return false
        } else {
            val enumSet = node.enumCanonicalSet
            if (enumSet != null) {
                if (CanonicalJsonKey(value) !in enumSet) return false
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
        }

        val mask = node.typeMask
        if (mask != 0 && !matchesTypeMask(value, mask, strictInteger)) return false

        when (value) {
            is JsonPrimitive -> {
                if (value.isString) {
                    val text = value.content
                    val minLen = node.minLength
                    val maxLen = node.maxLength
                    if ((minLen != null || maxLen != null) && !checkStringLength(text, minLen, maxLen)) {
                        return false
                    }
                    val patRegex = node.patternRegex
                    if (patRegex != null && !patRegex.containsMatchIn(text)) return false
                    val fmtCheck = node.formatChecker
                    if (fmtCheck != null && !fmtCheck(text)) return false
                } else if (node.hasNumericBounds && value !is JsonNull && value.booleanOrNull == null) {
                    val num = value.doubleOrNull
                    if (num != null && num.isFinite()) {
                        node.minimum?.let { if (num < it) return false }
                        node.maximum?.let { if (num > it) return false }
                        node.exclusiveMinimum?.let { if (num <= it) return false }
                        node.exclusiveMaximum?.let { if (num >= it) return false }
                        node.multipleOf?.let { mult ->
                            if (mult > 0.0) {
                                val quotient = num / mult
                                if (abs(quotient - kotlin.math.round(quotient)) > 1e-9) return false
                            }
                        }
                    }
                }
            }
            is JsonArray -> {
                if (node.hasArrayConstraints) {
                    node.minItems?.let { if (value.size < it) return false }
                    node.maxItems?.let { if (value.size > it) return false }
                    if (node.uniqueItems && !hasUniqueItems(value)) return false
                    val prefixItems = node.prefixItems
                    val restItems = node.restItems
                    if (prefixItems != null) {
                        for (i in value.indices) {
                            if (i < prefixItems.size) {
                                if (!checkCompiled(prefixItems[i], value[i], emptySet(), strictInteger)) return false
                            } else if (restItems != null) {
                                if (!checkCompiled(restItems, value[i], emptySet(), strictInteger)) return false
                            }
                        }
                    } else if (restItems != null) {
                        for (i in value.indices) {
                            if (!checkCompiled(restItems, value[i], emptySet(), strictInteger)) return false
                        }
                    }
                    val contains = node.contains
                    if (contains != null) {
                        val maxContains = node.maxContains
                        var matchCount = 0L
                        for (item in value) {
                            if (checkCompiled(contains, item, emptySet(), strictInteger)) {
                                matchCount++
                                if (maxContains != null && matchCount > maxContains) return false
                            }
                        }
                        if (matchCount < node.minContains) return false
                    }
                }
            }
            is JsonObject -> {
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
                    if (properties != null || patProps != null || addlFalse || addlNode != null || propNames != null) {
                        for ((key, propValue) in value) {
                            if (propNames != null && !checkCompiled(propNames, JsonPrimitive(key), emptySet(), strictInteger)) {
                                return false
                            }
                            var matched = false
                            if (properties != null) {
                                val propNode = properties[key]
                                if (propNode != null) {
                                    matched = true
                                    if (!checkCompiled(propNode, propValue, emptySet(), strictInteger)) return false
                                }
                            }
                            if (patProps != null) {
                                for (p in patProps) {
                                    if (p.first.containsMatchIn(key)) {
                                        matched = true
                                        if (!checkCompiled(p.second, propValue, emptySet(), strictInteger)) return false
                                    }
                                }
                            }
                            if (!matched) {
                                if (addlFalse) return false
                                if (addlNode != null && !checkCompiled(addlNode, propValue, emptySet(), strictInteger)) {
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
                    if (!checkCompiled(sub, value, activeRefsOnValue, strictInteger)) return false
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
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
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
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
                                ok = true
                                break
                            }
                        }
                        if (!ok) return false
                    }
                } else {
                    node.anyOf?.let { branches ->
                        var ok = false
                        for (branch in branches) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
                                ok = true
                                break
                            }
                        }
                        if (!ok) return false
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
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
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
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
                                matched++
                                if (matched > 1) return false
                            }
                        }
                        if (matched != 1) return false
                    }
                } else {
                    node.oneOf?.let { branches ->
                        var matched = 0
                        for (branch in branches) {
                            if (checkCompiled(branch, value, activeRefsOnValue, strictInteger)) {
                                matched++
                                if (matched > 1) return false
                            }
                        }
                        if (matched != 1) return false
                    }
                }
            }
            node.not?.let { notNode ->
                if (checkCompiled(notNode, value, activeRefsOnValue, false)) return false
            }
            node.ifNode?.let { ifN ->
                if (checkCompiled(ifN, value, activeRefsOnValue, false)) {
                    node.thenNode?.let { if (!checkCompiled(it, value, activeRefsOnValue, strictInteger)) return false }
                } else {
                    node.elseNode?.let { if (!checkCompiled(it, value, activeRefsOnValue, strictInteger)) return false }
                }
            }
        }
        return true
    }

    private fun validateCompiled(
        node: CompiledNode,
        value: JsonElement,
        path: String,
        errors: MutableList<ValidationError>,
        activeRefsOnValue: Set<String>,
    ) {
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
                validateCompiled(target, value, path, errors, activeRefsOnValue)
            } else if (ref !in activeRefsOnValue) {
                validateCompiled(target, value, path, errors, activeRefsOnValue + ref)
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
                node.enumCanonicalSet != null -> CanonicalJsonKey(value) in node.enumCanonicalSet
                else -> enumValues.any { jsonDeepEqual(value, it) }
            }
            if (!ok) {
                val preview = if (enumValues.size <= MAX_LISTED_ENUM_VALUES) {
                    enumValues.joinToString(", ")
                } else {
                    enumValues.take(MAX_LISTED_ENUM_VALUES).joinToString(", ") +
                        ", ... (${enumValues.size - MAX_LISTED_ENUM_VALUES} more)"
                }
                errors += ValidationError(path, "enum", "value must be one of $preview")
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
            val patRegex = node.patternRegex
            if (patRegex != null && !patRegex.containsMatchIn(text)) {
                errors += ValidationError(path, "pattern", "must match pattern /${node.patternRaw}/")
            }
            val fmtCheck = node.formatChecker
            if (fmtCheck != null && !fmtCheck(text)) {
                errors += ValidationError(path, "format", "must match format \"${node.formatName}\"")
            }
        }

        // number/integer keywords
        if (node.hasNumericBounds && value is JsonPrimitive && !value.isString && value !is JsonNull && value.booleanOrNull == null) {
            val num = value.doubleOrNull
            if (num != null && num.isFinite()) {
                node.minimum?.let { min ->
                    if (num < min) errors += ValidationError(path, "minimum", "must be >= $min")
                }
                node.maximum?.let { max ->
                    if (num > max) errors += ValidationError(path, "maximum", "must be <= $max")
                }
                node.exclusiveMinimum?.let { exMin ->
                    if (num <= exMin) errors += ValidationError(path, "exclusiveMinimum", "must be > $exMin")
                }
                node.exclusiveMaximum?.let { exMax ->
                    if (num >= exMax) errors += ValidationError(path, "exclusiveMaximum", "must be < $exMax")
                }
                node.multipleOf?.let { mult ->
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
                        validateCompiled(prefixItems[i], value[i], itemPath, errors, emptySet())
                    } else if (restItems != null) {
                        validateCompiled(restItems, value[i], itemPath, errors, emptySet())
                    }
                }
            } else if (restItems != null) {
                for (i in value.indices) {
                    validateCompiled(restItems, value[i], appendPointer(path, i.toString()), errors, emptySet())
                }
            }

            val contains = node.contains
            if (contains != null) {
                val matchCount = value.count { passes(contains, it) }.toLong()
                if (matchCount < node.minContains) {
                    errors += ValidationError(path, "contains", "must contain at least ${node.minContains} matching item(s)")
                }
                val maxContains = node.maxContains
                if (maxContains != null && matchCount > maxContains) {
                    errors += ValidationError(path, "maxContains", "must contain at most $maxContains matching item(s)")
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
                        validateCompiled(propNames, JsonPrimitive(key), propPath, errors, emptySet())
                    }
                    var matched = false
                    if (properties != null) {
                        val propNode = properties[key]
                        if (propNode != null) {
                            matched = true
                            validateCompiled(propNode, propValue, propPath, errors, emptySet())
                        }
                    }
                    if (patProps != null) {
                        for ((regex, patNode) in patProps) {
                            if (regex.containsMatchIn(key)) {
                                matched = true
                                validateCompiled(patNode, propValue, propPath, errors, emptySet())
                            }
                        }
                    }
                    if (!matched) {
                        if (addlFalse) {
                            errors += ValidationError(propPath, "additionalProperties", "unexpected property \"$key\"")
                        } else if (addlNode != null) {
                            validateCompiled(addlNode, propValue, propPath, errors, emptySet())
                        }
                    }
                }
            }
        }

        // combinators
        if (node.hasCombinators) {
            node.allOf?.forEach { sub ->
                validateCompiled(sub, value, path, errors, activeRefsOnValue)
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
                        candidates != null && candidates.any { passes(it, value, activeRefsOnValue) }
                    } else if (anyOfTag.allRequireObject) {
                        false
                    } else {
                        node.anyOf!!.any { passes(it, value, activeRefsOnValue) }
                    }
                    if (!matchedAny) {
                        errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
                    }
                } else {
                    node.anyOf?.let { branches ->
                        if (branches.none { passes(it, value, activeRefsOnValue) }) {
                            errors += ValidationError(path, "anyOf", "must match at least one schema in anyOf")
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
                                if (passes(b, value, activeRefsOnValue)) {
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
                            if (passes(b, value, activeRefsOnValue)) {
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
                    node.oneOf?.let { branches ->
                        var matchCount = 0
                        for (b in branches) {
                            if (passes(b, value, activeRefsOnValue)) {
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
            node.not?.let { notNode ->
                if (passes(notNode, value, activeRefsOnValue)) {
                    errors += ValidationError(path, "not", "must not match disallowed schema")
                }
            }
            node.ifNode?.let { ifN ->
                if (passes(ifN, value, activeRefsOnValue)) {
                    node.thenNode?.let { validateCompiled(it, value, path, errors, activeRefsOnValue) }
                } else {
                    node.elseNode?.let { validateCompiled(it, value, path, errors, activeRefsOnValue) }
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
        return if (node.itemsIsArray) null else node.restItems
    }

    private fun dropOptionalNulls(
        value: JsonElement,
        node: CompiledNode,
        state: CoercionState,
    ): JsonElement {
        if (node.boolSchema != null) return value
        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return value
            if (!state.enterDrop(node, value)) return value
            return try {
                dropOptionalNulls(value, target, state)
            } finally {
                state.leaveDrop(node)
            }
        }
        return when (value) {
            is JsonArray -> {
                var out: ArrayList<JsonElement>? = null
                for (idx in value.indices) {
                    val item = value[idx]
                    val itemNode = itemNodeAt(node, idx)
                    val next = if (itemNode != null) dropOptionalNulls(item, itemNode, state) else item
                    if (out != null) {
                        out.add(next)
                    } else if (next !== item) {
                        out = ArrayList<JsonElement>(value.size)
                        for (j in 0 until idx) out.add(value[j])
                        out.add(next)
                    }
                }
                if (out != null) JsonArray(out) else value
            }
            is JsonObject -> {
                val props = node.properties
                val patProps = node.patternProperties
                val addl = node.additionalPropertiesNode
                if (props == null && patProps == null && addl == null) return value

                val required = node.requiredSet
                var out: LinkedHashMap<String, JsonElement>? = null
                var idx = 0
                for ((key, v) in value) {
                    val propNode = props?.get(key)
                    if (propNode != null) {
                        if (v is JsonNull && key !in required && propNode.ref == null && !passes(propNode, JsonNull)) {
                            if (out == null) {
                                out = copyPrefixEntries(value, idx)
                            }
                            idx++
                            continue
                        }
                        var next = dropOptionalNulls(v, propNode, state)
                        if (patProps != null) {
                            for ((regex, ps) in patProps) {
                                if (regex.containsMatchIn(key)) next = dropOptionalNulls(next, ps, state)
                            }
                        }
                        if (out != null) {
                            out[key] = next
                        } else if (next !== v) {
                            out = copyPrefixEntries(value, idx)
                            out[key] = next
                        }
                    } else {
                        var matched = false
                        var next = v
                        if (patProps != null) {
                            for ((regex, ps) in patProps) {
                                if (regex.containsMatchIn(key)) {
                                    matched = true
                                    next = dropOptionalNulls(next, ps, state)
                                }
                            }
                        }
                        if (!matched && addl != null) {
                            next = dropOptionalNulls(v, addl, state)
                        }
                        if (out != null) {
                            out[key] = next
                        } else if (next !== v) {
                            out = copyPrefixEntries(value, idx)
                            out[key] = next
                        }
                    }
                    idx++
                }
                if (out != null) JsonObject(out) else value
            }
            else -> value
        }
    }

    private fun convert(node: CompiledNode, value: JsonElement, state: CoercionState): JsonElement {
        if (node.boolSchema != null) return value

        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return value
            if (!state.enterConvert(node, value)) return value
            return try {
                convert(target, value, state)
            } finally {
                state.leaveConvert(node)
            }
        }

        if (node.hasConst) {
            return convertLiteral(node.constValue!!, value)
        }
        node.enumValues?.let { values ->
            val enumStrSet = node.enumStringSet
            if (enumStrSet != null) {
                if (value is JsonPrimitive && value.isString && value.content in enumStrSet) return value
                val candidate = tryToString(value)
                if (candidate != null && candidate != value && candidate.content in enumStrSet && passes(node, candidate)) {
                    return candidate
                }
                return value
            }
            val enumCanonical = node.enumCanonicalSet
            if (enumCanonical != null) {
                if (CanonicalJsonKey(value) in enumCanonical) return value
                val kinds = node.enumPrimitiveKinds
                if (kinds != null) {
                    for (kind in kinds) {
                        val candidate = when (kind) {
                            ENUM_KIND_NULL -> tryToNull(value)
                            ENUM_KIND_STRING -> tryToString(value)
                            ENUM_KIND_BOOL -> tryToBoolean(value)
                            ENUM_KIND_INT -> tryToInteger(value)
                            ENUM_KIND_NUM -> tryToNumber(value)
                            else -> null
                        }
                        if (candidate != null && candidate != value) {
                            val inEnum = if (kind == ENUM_KIND_INT) {
                                val longVal = candidate.longOrNull
                                longVal != null && node.enumLongSet?.contains(longVal) == true
                            } else {
                                CanonicalJsonKey(candidate) in enumCanonical
                            }
                            if (inEnum && passes(node, candidate)) return candidate
                        }
                    }
                }
                return value
            }
            if (values.any { jsonDeepEqual(it, value) }) {
                return value
            }
            for (member in values) {
                val candidate = convertLiteral(member, value)
                if (candidate != value && passes(node, candidate)) return candidate
            }
            return value
        }
        node.anyOf?.let { branches ->
            return convertUnion(node, branches, node.anyOfTagged, isOneOf = false, value = value, state = state)
        }
        node.oneOf?.let { branches ->
            return convertUnion(node, branches, node.oneOfTagged, isOneOf = true, value = value, state = state)
        }
        node.allOf?.let { members ->
            var next = value
            for (member in members) {
                next = convert(member, next, state)
            }
            return convertObjectMembersIfDeclared(node, next, state)
        }

        return when (node.singleTypeName) {
            "string" -> tryToString(value) ?: value
            "number" -> tryToNumber(value) ?: value
            "integer" -> tryToInteger(value) ?: value
            "boolean" -> tryToBoolean(value) ?: value
            "null" -> tryToNull(value) ?: value
            "array" -> convertArray(node, value, state)
            "object" -> convertObject(node, value, state)
            null -> {
                if (node.properties != null || node.patternProperties != null) {
                    convertObject(node, value, state)
                } else if (node.declaresArrayMembers) {
                    convertArray(node, value, state)
                } else {
                    value
                }
            }
            else -> value
        }
    }

    private fun convertUnion(
        node: CompiledNode,
        branches: List<CompiledNode>,
        tagged: TaggedUnionDispatch?,
        isOneOf: Boolean,
        value: JsonElement,
        state: CoercionState,
    ): JsonElement {
        state.lookupConvertUnion(node, value)?.let { return it }
        if (!state.enterConvert(node, value)) return value
        return try {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = true)
            val searchBranches = taggedCandidates ?: branches
            for (branch in searchBranches) {
                if (passes(branch, value)) {
                    val res = convertObjectMembersIfDeclared(node, value, state)
                    state.storeConvertUnion(node, value, res)
                    return res
                }
            }
            val singleTaggedExact = isOneOf && tagged != null && taggedCandidates != null &&
                taggedCandidates.size == 1 && !node.hasSiblingConstraintsBesidesUnion
            val needFullNodeCheck = (isOneOf && !singleTaggedExact) || node.hasSiblingConstraintsBesidesUnion
            for (branch in searchBranches) {
                val candidate = convertObjectMembersIfDeclared(node, convert(branch, value, state), state)
                val matched = if (needFullNodeCheck) {
                    passes(branch, candidate) && passes(node, candidate)
                } else {
                    passes(branch, candidate)
                }
                if (matched) {
                    state.storeConvertUnion(node, value, candidate)
                    return candidate
                }
            }
            val fallback = convertObjectMembersIfDeclared(node, value, state)
            state.storeConvertUnion(node, value, fallback)
            fallback
        } finally {
            state.leaveConvert(node)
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
        state: CoercionState,
    ): JsonElement =
        if (node.declaresObjectMembers) convertObject(node, value, state) else value

    private fun convertArray(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState,
    ): JsonElement {
        val prefix = node.prefixItems
        if (prefix != null) {
            if (value !is JsonArray) return value
            val rest = if (node.itemsIsArray) null else node.restItems
            var out: ArrayList<JsonElement>? = null
            for (idx in value.indices) {
                val item = value[idx]
                val sub = if (idx < prefix.size) prefix[idx] else rest
                val next = if (sub != null) convert(sub, item, state) else item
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
                val next = convert(itemNode, item, state)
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
        // Wrap single non-array value into a 1-element array (guarded against recursive array cycles)
        if (!state.enterConvert(node, value)) return value
        return try {
            val wrapped = if (itemNode != null) convert(itemNode, value, state) else value
            JsonArray(listOf(wrapped))
        } finally {
            state.leaveConvert(node)
        }
    }

    private fun convertObject(
        node: CompiledNode,
        value: JsonElement,
        state: CoercionState,
    ): JsonElement {
        if (value !is JsonObject) return value
        val props = node.properties
        val patProps = node.patternProperties
        val addl = node.additionalPropertiesNode
        if (props == null && patProps == null && addl == null) return value

        var out: LinkedHashMap<String, JsonElement>? = null
        var idx = 0
        for ((key, v) in value) {
            var next = v
            var matched = false
            if (props != null) {
                val propNode = props[key]
                if (propNode != null) {
                    matched = true
                    next = convert(propNode, next, state)
                }
            }
            if (patProps != null) {
                for ((regex, ps) in patProps) {
                    if (regex.containsMatchIn(key)) {
                        matched = true
                        next = convert(ps, next, state)
                    }
                }
            }
            if (!matched && addl != null) {
                next = convert(addl, next, state)
            }
            if (out != null) {
                out[key] = next
            } else if (next !== v) {
                out = copyPrefixEntries(value, idx)
                out[key] = next
            }
            idx++
        }
        return if (out != null) JsonObject(out) else value
    }

    private fun coerceTypes(
        value: JsonElement,
        node: CompiledNode,
        state: CoercionState,
    ): JsonElement {
        if (node.boolSchema != null) return value
        val ref = node.ref
        if (ref != null) {
            val target = node.resolvedRef ?: resolveCompiledRef(ref) ?: return value
            if (!state.enterCoerce(node, value)) return value
            return try {
                coerceTypes(value, target, state)
            } finally {
                state.leaveCoerce(node)
            }
        }
        var next = value
        node.allOf?.forEach { member -> next = coerceTypes(next, member, state) }
        node.anyOf?.let { branches -> next = coerceUnion(node, next, branches, node.anyOfTagged, state) }
        node.oneOf?.let { branches -> next = coerceUnion(node, next, branches, node.oneOfTagged, state) }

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
            next = coerceObjectProperties(next, node, state)
        }
        val isArrSchema = (node.typeMask and TYPE_ARRAY) != 0 || (node.typeMask == 0 && node.declaresArrayMembers)
        if (isArrSchema && next is JsonArray) {
            next = coerceArrayItems(next, node, state)
        }
        return next
    }

    private fun coerceUnion(
        node: CompiledNode,
        value: JsonElement,
        branches: List<CompiledNode>,
        tagged: TaggedUnionDispatch?,
        state: CoercionState,
    ): JsonElement {
        state.lookupCoerceUnion(node, value)?.let { return it }
        if (!state.enterCoerce(node, value)) return value
        return try {
            val taggedCandidates = selectTaggedCoercionCandidates(tagged, value, forConvert = false)
            val searchBranches = taggedCandidates ?: branches
            for (branch in searchBranches) {
                if (passes(branch, value)) {
                    state.storeCoerceUnion(node, value, value)
                    return value
                }
            }
            for (branch in searchBranches) {
                val coerced = coerceTypes(value, branch, state)
                if (passes(branch, coerced)) {
                    state.storeCoerceUnion(node, value, coerced)
                    return coerced
                }
            }
            state.storeCoerceUnion(node, value, value)
            value
        } finally {
            state.leaveCoerce(node)
        }
    }

    private fun coerceObjectProperties(
        value: JsonObject,
        node: CompiledNode,
        state: CoercionState,
    ): JsonObject {
        val props = node.properties
        val patProps = node.patternProperties
        val addl = node.additionalPropertiesNode
        if (props == null && patProps == null && addl == null) return value

        var out: LinkedHashMap<String, JsonElement>? = null
        var idx = 0
        for ((key, v) in value) {
            var next = v
            var matched = false
            if (props != null) {
                val propNode = props[key]
                if (propNode != null) {
                    matched = true
                    next = coerceTypes(next, propNode, state)
                }
            }
            if (patProps != null) {
                for ((regex, ps) in patProps) {
                    if (regex.containsMatchIn(key)) {
                        matched = true
                        next = coerceTypes(next, ps, state)
                    }
                }
            }
            if (!matched && addl != null) {
                next = coerceTypes(next, addl, state)
            }
            if (out != null) {
                out[key] = next
            } else if (next !== v) {
                out = copyPrefixEntries(value, idx)
                out[key] = next
            }
            idx++
        }
        return if (out != null) JsonObject(out) else value
    }

    private fun coerceArrayItems(
        value: JsonArray,
        node: CompiledNode,
        state: CoercionState,
    ): JsonArray {
        var out: ArrayList<JsonElement>? = null
        for (idx in value.indices) {
            val item = value[idx]
            val itemNode = itemNodeAt(node, idx)
            val next = if (itemNode != null) coerceTypes(item, itemNode, state) else item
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

private fun matchesTypeMask(value: JsonElement, mask: Int, strictInteger: Boolean): Boolean = when (value) {
    is JsonNull -> (mask and TYPE_NULL) != 0
    is JsonArray -> (mask and TYPE_ARRAY) != 0
    is JsonObject -> (mask and TYPE_OBJECT) != 0
    is JsonPrimitive -> {
        if (value.isString) {
            (mask and TYPE_STRING) != 0
        } else if (value.booleanOrNull != null) {
            (mask and TYPE_BOOLEAN) != 0
        } else {
            val allowNumber = (mask and TYPE_NUMBER) != 0
            val allowInteger = (mask and TYPE_INTEGER) != 0
            if (!allowNumber && !allowInteger) {
                false
            } else if (value.longOrNull != null) {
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

private class CanonicalJsonKey(val element: JsonElement) {
    private val hash: Int = canonicalJsonHash(element)

    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        other is CanonicalJsonKey && jsonDeepEqual(element, other.element)
}

private const val MAX_EXACT_DOUBLE_LONG: Long = 1L shl 53

private fun canonicalJsonHash(el: JsonElement): Int = when (el) {
    is JsonNull -> 0
    is JsonPrimitive -> {
        if (el.isString) {
            31 + el.content.hashCode()
        } else {
            val b = el.booleanOrNull
            if (b != null) {
                if (b) 1231 else 1237
            } else {
                val l = el.longOrNull
                if (l != null && abs(l) > MAX_EXACT_DOUBLE_LONG) {
                    l.hashCode()
                } else {
                    val d = el.doubleOrNull
                    if (d != null && !d.isNaN()) {
                        val normalized = if (d == 0.0) 0.0 else d
                        normalized.toBits().hashCode()
                    } else {
                        el.content.hashCode()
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
    if (array.size <= 1) return true
    val seen = HashSet<CanonicalJsonKey>(array.size * 2)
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
            b.minLength != null || b.maxLength != null || b.patternRegex != null || b.formatChecker != null ||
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
    node: CompiledNode,
    info: BranchTagInfo,
    visited: MutableSet<CompiledNode>,
) {
    if (!visited.add(node)) return
    val bs = node.boolSchema
    if (bs != null) {
        if (!bs) info.impossible = true
        return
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
        collectBranchTagInfo(target, info, visited)
        if (info.impossible) return
    }
    node.allOf?.forEach { sub ->
        collectBranchTagInfo(sub, info, visited)
        if (info.impossible) return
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
