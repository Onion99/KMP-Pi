package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class SchemaValidatorTest {
    private val json = Json

    @Test
    fun validatesObjectWithRequiredAndTypes() {
        val schema = schemaObject {
            required("path", schemaString(minLength = 1))
            optional("offset", schemaInteger(minimum = 1))
            optional("limit", schemaInteger(minimum = 1))
            additionalProperties = false
        }
        val validator = compileSchema(schema)

        val valid = json.parseToJsonElement("""{"path": "README.md", "offset": 10}""")
        assertTrue(validator.check(valid))

        val missingRequired = json.parseToJsonElement("""{"offset": 1}""")
        val errs = validator.errors(missingRequired)
        assertEquals(1, errs.size)
        assertEquals("/path", errs[0].path)
        assertEquals("required", errs[0].keyword)

        val extraProp = json.parseToJsonElement("""{"path": "a.kt", "unknown": true}""")
        val extraErrs = validator.errors(extraProp)
        assertEquals(1, extraErrs.size)
        assertEquals("/unknown", extraErrs[0].path)
        assertEquals("additionalProperties", extraErrs[0].keyword)
    }

    @Test
    fun coercesLlmToolArguments() {
        val schema = schemaObject {
            required("path", schemaString())
            optional("offset", schemaInteger(minimum = 1))
            optional("recursive", schemaBoolean())
            optional("tags", schemaArray(schemaString()))
        }
        val validator = compileSchema(schema, CompileOptions(coerce = true))

        val input = json.parseToJsonElement(
            """{"path": "src/App.kt", "offset": "42", "recursive": "true", "tags": "core", "limit": null}""",
        )
        // Also test optional null dropped for declared optional property
        val withNullOffset = json.parseToJsonElement(
            """{"path": "src/App.kt", "offset": null, "recursive": "false", "tags": "single"}""",
        )

        val res1 = assertIs<ParseResult.Ok<JsonElement>>(validator.parse(input))
        val obj1 = res1.value.jsonObject
        assertEquals(42, obj1["offset"]?.jsonPrimitive?.int)
        assertEquals("true", obj1["recursive"]?.jsonPrimitive?.content)
        assertFalse(obj1["recursive"]!!.jsonPrimitive.isString)
        assertEquals(listOf("core"), obj1["tags"]?.jsonArray?.map { it.jsonPrimitive.content })

        val res2 = assertIs<ParseResult.Ok<JsonElement>>(validator.parse(withNullOffset))
        val obj2 = res2.value.jsonObject
        assertFalse("offset" in obj2)
        assertEquals("false", obj2["recursive"]?.jsonPrimitive?.content)
        assertEquals(listOf("single"), obj2["tags"]?.jsonArray?.map { it.jsonPrimitive.content })
    }

    @Test
    fun supportsLocalRefsAndUnresolvedRefPolicies() {
        val schema = json.parseToJsonElement(
            """
            {
              "type": "object",
              "${'$'}defs": {
                "edit": {
                  "type": "object",
                  "properties": {
                    "oldText": { "type": "string" },
                    "newText": { "type": "string" }
                  },
                  "required": ["oldText", "newText"]
                }
              },
              "properties": {
                "edits": {
                  "type": "array",
                  "items": { "${'$'}ref": "#/${'$'}defs/edit" }
                }
              },
              "required": ["edits"]
            }
            """.trimIndent(),
        )
        val validator = compileSchema(schema)
        assertTrue(validator.check(json.parseToJsonElement("""{"edits": [{"oldText": "a", "newText": "b"}]}""")))
        val errs = validator.errors(json.parseToJsonElement("""{"edits": [{"oldText": "a"}]}"""))
        assertEquals(1, errs.size)
        assertEquals("/edits/0/newText", errs[0].path)

        val brokenSchema = json.parseToJsonElement(
            """{"type": "object", "properties": {"x": {"${'$'}ref": "#/${'$'}defs/missing"}}}""",
        )
        assertFailsWith<IllegalArgumentException> {
            compileSchema(brokenSchema, CompileOptions(unresolvedRefs = UnresolvedRefPolicy.THROW))
        }
        val forgiving = compileSchema(brokenSchema, CompileOptions(unresolvedRefs = UnresolvedRefPolicy.REJECT))
        assertTrue(forgiving.check(JsonObject(emptyMap())))
        val missingErrs = forgiving.errors(buildJsonObject { put("x", 1) })
        assertEquals(1, missingErrs.size)
        assertEquals("\$ref", missingErrs[0].keyword)
    }

    @Test
    fun supportsFormatsAndCombinators() {
        val schema = schemaObject {
            required("id", schemaString(format = "uuid"))
            required("mode", schemaEnum(listOf("text", "json", "rpc")))
            optional("count", schemaAnyOf(schemaInteger(minimum = 0), buildJsonObject { put("type", "null") }))
        }
        val validator = compileSchema(schema, CompileOptions(formats = StandardFormats.all))

        assertTrue(
            validator.check(
                json.parseToJsonElement("""{"id": "123e4567-e89b-12d3-a456-426614174000", "mode": "rpc", "count": null}"""),
            ),
        )
        val bad = validator.errors(
            json.parseToJsonElement("""{"id": "not-a-uuid", "mode": "bad"}"""),
        )
        assertEquals(2, bad.size)
        assertTrue(bad.any { it.path == "/id" && it.keyword == "format" })
        assertTrue(bad.any { it.path == "/mode" && it.keyword == "enum" })
    }

    @Test
    fun supportsDeepEqualNumericEquivalence() {
        assertTrue(jsonDeepEqual(JsonPrimitive(1), JsonPrimitive(1.0)))
        assertFalse(jsonDeepEqual(JsonPrimitive("1"), JsonPrimitive(1)))
        assertTrue(jsonDeepEqual(JsonArray(listOf(JsonNull, JsonPrimitive(true))), JsonArray(listOf(JsonNull, JsonPrimitive(true)))))
    }

    @Test
    fun cyclicRefDoesNotStackOverflowAndRecursiveTreeWorks() {
        val selfCyclic = json.parseToJsonElement("""{"${'$'}ref": "#"}""")
        val cyclicValidator = compileSchema(selfCyclic)
        assertTrue(cyclicValidator.check(JsonObject(emptyMap())))
        assertTrue(cyclicValidator.errors(JsonPrimitive("ok")).isEmpty())

        val treeSchema = json.parseToJsonElement(
            """
            {
              "type": "object",
              "properties": {
                "value": { "type": "integer" },
                "child": { "${'$'}ref": "#" }
              },
              "required": ["value"]
            }
            """.trimIndent(),
        )
        val treeValidator = compileSchema(treeSchema, CompileOptions(coerce = true))
        val validTree = json.parseToJsonElement("""{"value": "1", "child": {"value": "2", "child": {"value": 3}}}""")
        val parsed = assertIs<ParseResult.Ok<JsonElement>>(treeValidator.parse(validTree))
        assertEquals(2, parsed.value.jsonObject["child"]?.jsonObject?.get("value")?.jsonPrimitive?.int)

        val badTree = json.parseToJsonElement("""{"value": 1, "child": {"value": "not-an-int"}}""")
        assertFalse(treeValidator.check(badTree))
    }

    @Test
    fun uniqueItemsHandlesLargeArraysAndSemanticDuplicatesInLinearTime() {
        val schema = json.parseToJsonElement("""{"type": "array", "uniqueItems": true}""")
        val validator = compileSchema(schema)

        val uniqueLarge = JsonArray(List(5_000) { JsonPrimitive(it) })
        assertTrue(validator.check(uniqueLarge))

        val dupNumeric = json.parseToJsonElement("""[1, 2, 1.0]""")
        assertFalse(validator.check(dupNumeric))

        val dupObjectDifferentKeyOrder = json.parseToJsonElement("""[{"a": 1, "b": 2}, {"b": 2, "a": 1.0}]""")
        assertFalse(validator.check(dupObjectDifferentKeyOrder))
    }

    @Test
    fun compiledIrFastPathReturnsIdenticalReferenceForValidInputAndHandlesCoercionEdgeCases() {
        val schema = schemaObject {
            required("path", schemaString(minLength = 1))
            optional("offset", schemaInteger(minimum = 1))
            optional("mode", schemaEnum(listOf("fast", "safe", "strict", "auto", "debug")))
            optional("nested", schemaObject {
                required("count", schemaInteger(minimum = 0))
            })
        }
        val validator = compileSchema(schema, CompileOptions(coerce = true))

        // Already-valid input hits zero-allocation fast path and returns exact same JsonElement instance
        val valid = json.parseToJsonElement("""{"path": "App.kt", "offset": 5, "mode": "fast", "nested": {"count": 3}}""")
        val ok = assertIs<ParseResult.Ok<JsonElement>>(validator.parse(valid))
        assertSame(valid, ok.value)

        // Integer encoded as floating-point literal (5.0) falls through to coercion and normalizes to integer 5
        val floatInt = json.parseToJsonElement("""{"path": "App.kt", "offset": 5.0}""")
        val okFloat = assertIs<ParseResult.Ok<JsonElement>>(validator.parse(floatInt))
        assertEquals("5", okFloat.value.jsonObject["offset"]?.jsonPrimitive?.content)

        // Mutually recursive $defs cycle compiles and validates without stack overflow
        val mutualSchema = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "node": {
                  "type": "object",
                  "properties": {
                    "id": { "type": "integer" },
                    "next": { "${'$'}ref": "#/${'$'}defs/node" }
                  },
                  "required": ["id"]
                }
              },
              "${'$'}ref": "#/${'$'}defs/node"
            }
            """.trimIndent(),
        )
        val mutualValidator = compileSchema(mutualSchema, CompileOptions(coerce = true))
        val validChain = json.parseToJsonElement("""{"id": 1, "next": {"id": 2}}""")
        val okChain = assertIs<ParseResult.Ok<JsonElement>>(mutualValidator.parse(validChain))
        assertSame(validChain, okChain.value)
        val coercedChain = json.parseToJsonElement("""{"id": "1", "next": {"id": "2"}}""")
        val okCoerced = assertIs<ParseResult.Ok<JsonElement>>(mutualValidator.parse(coercedChain))
        assertEquals(2, okCoerced.value.jsonObject["next"]?.jsonObject?.get("id")?.jsonPrimitive?.int)
    }

    @Test
    fun recursiveArrayCoercionAndDeepUnionCoercionTerminateQuickly() {
        // Previously threw StackOverflowError when wrapping a non-array primitive into a recursive array schema
        val recursiveArraySchema = json.parseToJsonElement(
            """{"type": "array", "items": {"${'$'}ref": "#"}}""",
        )
        val recArrValidator = compileSchema(recursiveArraySchema, CompileOptions(coerce = true))
        val recArrRes = recArrValidator.parse(JsonPrimitive("x"))
        assertIs<ParseResult.Err>(recArrRes)

        // Deep recursive union with 4 branches at depth 12 would blow up exponentially without memoization
        val deepUnionSchema = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "expr": {
                  "anyOf": [
                    {"type": "object", "properties": {"a": {"${'$'}ref": "#/${'$'}defs/expr"}}, "required": ["a"], "additionalProperties": false},
                    {"type": "object", "properties": {"b": {"${'$'}ref": "#/${'$'}defs/expr"}}, "required": ["b"], "additionalProperties": false},
                    {"type": "object", "properties": {"c": {"${'$'}ref": "#/${'$'}defs/expr"}}, "required": ["c"], "additionalProperties": false},
                    {"type": "object", "properties": {"v": {"type": "integer"}}, "required": ["v"], "additionalProperties": false}
                  ]
                }
              },
              "${'$'}ref": "#/${'$'}defs/expr"
            }
            """.trimIndent(),
        )
        val deepValidator = compileSchema(deepUnionSchema, CompileOptions(coerce = true))
        var invalidNested: JsonElement = buildJsonObject { put("v", "not-an-int") }
        repeat(12) {
            invalidNested = buildJsonObject { put("c", invalidNested) }
        }
        assertIs<ParseResult.Err>(deepValidator.parse(invalidNested))
    }

    @Test
    fun utf16LengthFastPathHandlesSurrogatesAndLargeStringsCorrectly() {
        val min2 = compileSchema(schemaString(minLength = 2))
        assertFalse(min2.check(JsonPrimitive("😀"))) // 2 UTF-16 code units, 1 code point
        assertTrue(min2.check(JsonPrimitive("ab")))
        assertTrue(min2.check(JsonPrimitive("😀a")))

        val max2 = compileSchema(schemaString(maxLength = 2))
        assertTrue(max2.check(JsonPrimitive("😀😀"))) // 4 UTF-16 code units, 2 code points
        assertFalse(max2.check(JsonPrimitive("😀😀a"))) // 5 UTF-16 code units -> fast reject

        val min1 = compileSchema(schemaString(minLength = 1, maxLength = 2_000_000))
        val big = JsonPrimitive("x".repeat(500_000))
        assertTrue(min1.check(big))
    }

    @Test
    fun taggedUnionAndConstUnionDispatchMatchSpecAndTruncateLargeEnumErrors() {
        val branches = (0 until 50).map { i ->
            """{"type":"object","properties":{"kind":{"const":"k$i"},"n":{"type":"integer"}},"required":["kind","n"]}"""
        }
        val taggedOneOf = json.parseToJsonElement("""{"oneOf":[${branches.joinToString(",")}]}""")
        val taggedValidator = compileSchema(taggedOneOf, CompileOptions(coerce = true))
        assertTrue(taggedValidator.check(json.parseToJsonElement("""{"kind":"k49","n":7}""")))
        assertFalse(taggedValidator.check(json.parseToJsonElement("""{"kind":"unknown","n":7}""")))
        assertFalse(taggedValidator.check(JsonPrimitive("not-an-object")))
        val coerced = assertIs<ParseResult.Ok<JsonElement>>(
            taggedValidator.parse(json.parseToJsonElement("""{"kind":"k35","n":"42"}""")),
        )
        assertEquals(42, coerced.value.jsonObject["n"]?.jsonPrimitive?.int)

        // Duplicate const in oneOf must NOT match
        val dupOneOf = json.parseToJsonElement("""{"oneOf":[{"const":"a"},{"const":"a"},{"const":"b"}]}""")
        val dupValidator = compileSchema(dupOneOf)
        assertFalse(dupValidator.check(JsonPrimitive("a")))
        assertTrue(dupValidator.check(JsonPrimitive("b")))

        // Enum error truncates at 20 listed values
        val hugeEnum = compileSchema(schemaEnum((1..30).map { "v$it" }))
        val errs = hugeEnum.errors(JsonPrimitive("nope"))
        assertEquals(1, errs.size)
        assertTrue("10 more" in errs[0].message, "Expected truncated enum error, got: ${errs[0].message}")
    }

    @Test
    fun refBackedAllOfAndTypelessTaggedUnionsAndLargeEnumsDispatchInLinearTime() {
        // 1. 80-variant oneOf with $ref + allOf composition (real-world OpenAPI/JSON Schema pattern)
        val defs = (0 until 80).joinToString(",") { i ->
            """"V$i":{"allOf":[{"${'$'}ref":"#/${'$'}defs/Base"},{"properties":{"kind":{"const":"k$i"},"n":{"type":"integer"}},"required":["kind","n"]}]}"""
        }
        val refBranches = (0 until 80).joinToString(",") { i -> """{"${'$'}ref":"#/${'$'}defs/V$i"}""" }
        val refUnionSchema = json.parseToJsonElement(
            """{"${'$'}defs":{"Base":{"type":"object","properties":{"id":{"type":"string"}},"required":["id"]},$defs},"oneOf":[$refBranches]}""",
        )
        val refValidator = compileSchema(refUnionSchema, CompileOptions(coerce = true))
        assertTrue(refValidator.check(json.parseToJsonElement("""{"id":"ok","kind":"k79","n":5}""")))
        assertFalse(refValidator.check(json.parseToJsonElement("""{"id":"ok","kind":"unknown","n":5}""")))
        assertFalse(refValidator.check(JsonPrimitive("not-an-object")))

        val coercedRef = assertIs<ParseResult.Ok<JsonElement>>(
            refValidator.parse(json.parseToJsonElement("""{"id":123,"kind":"k42","n":"99"}""")),
        )
        assertEquals("123", coercedRef.value.jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals(99, coercedRef.value.jsonObject["n"]?.jsonPrimitive?.int)

        val unknownTagErrs = refValidator.errors(json.parseToJsonElement("""{"id":"ok","kind":"nope","n":1}"""))
        assertEquals(1, unknownTagErrs.size)
        assertEquals("oneOf", unknownTagErrs[0].keyword)

        // 2. Typeless object tagged union soundness: non-objects STILL match because required/properties only apply to objects
        val typelessUnion = json.parseToJsonElement(
            """{"anyOf":[{"required":["kind"],"properties":{"kind":{"const":"a"}}},{"required":["kind"],"properties":{"kind":{"const":"b"}}}]}""",
        )
        val typelessValidator = compileSchema(typelessUnion)
        assertTrue(typelessValidator.check(json.parseToJsonElement("""{"kind":"a"}""")))
        assertFalse(typelessValidator.check(json.parseToJsonElement("""{"kind":"c"}""")))
        assertTrue(typelessValidator.check(JsonPrimitive("non-object-must-pass")))
        assertTrue(typelessValidator.errors(JsonPrimitive("non-object-must-pass")).isEmpty())

        // 3. Large string & mixed canonical enum coercion executes in O(1) per lookup
        val strEnumValues = (0 until 1_000).map { JsonPrimitive(it.toString()) }
        val strEnumValidator = compileSchema(
            JsonObject(mapOf("enum" to JsonArray(strEnumValues))),
            CompileOptions(coerce = true),
        )
        val mixedEnumValues = buildList<JsonElement>(1_000) {
            for (i in 0 until 500) add(JsonPrimitive(i))
            for (i in 500 until 1_000) add(JsonPrimitive("s$i"))
        }
        val mixedEnumValidator = compileSchema(
            JsonObject(mapOf("enum" to JsonArray(mixedEnumValues))),
            CompileOptions(coerce = true),
        )
        val t0 = TimeSource.Monotonic.markNow()
        repeat(500) { idx ->
            val okStr = assertIs<ParseResult.Ok<JsonElement>>(strEnumValidator.parse(JsonPrimitive(idx)))
            assertEquals(idx.toString(), okStr.value.jsonPrimitive.content)
            assertIs<ParseResult.Err>(strEnumValidator.parse(JsonPrimitive(999_999)))

            val okMix = assertIs<ParseResult.Ok<JsonElement>>(mixedEnumValidator.parse(JsonPrimitive(idx.toString())))
            assertEquals(idx, okMix.value.jsonPrimitive.int)
            assertIs<ParseResult.Err>(mixedEnumValidator.parse(JsonPrimitive("not-in-enum")))
        }
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 2_000L, "1,000-member enum coercions must stay O(1) per check, took ${elapsedMs}ms")

        // 4. Recursive union coercion over >40 distinct nodes stays fast with ring-buffer memoization
        val recSchema = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "Node": {
                  "anyOf": [
                    {"type": "integer"},
                    {"type": "object", "properties": {"v": {"type": "integer"}, "next": {"${'$'}ref": "#/${'$'}defs/Node"}}, "required": ["v"]}
                  ]
                }
              },
              "type": "array",
              "items": {"${'$'}ref": "#/${'$'}defs/Node"}
            }
            """.trimIndent(),
        )
        val recValidator = compileSchema(recSchema, CompileOptions(coerce = true))
        val items = (1..60).joinToString(",") { i -> """{"v":"$i","next":{"v":"${i + 1}","next":"${i + 2}"}}""" }
        val recRes = assertIs<ParseResult.Ok<JsonElement>>(recValidator.parse(json.parseToJsonElement("[$items]")))
        assertEquals(60, recRes.value.jsonArray.size)
        assertEquals(1, recRes.value.jsonArray[0].jsonObject["v"]?.jsonPrimitive?.int)
    }
}
