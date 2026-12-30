package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class Cycle9SchemaHardeningTest {
    private val json = Json

    @Test
    fun deepDiamondAndCyclicUnionSchemasCompileInLinearTimeWithSoundDispatch() {
        // 1. Depth-28 diamond $defs DAG (2^28 = 268M paths without memoization) must compile in milliseconds
        val depth = 28
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"anyOf":[$next,$next]}""")
            }
            append(""","L$depth":{"oneOf":[{"type":"string","minLength":2},{"type":"integer","minimum":10}]}""")
        }
        val dagSchema = json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
        val t0 = TimeSource.Monotonic.markNow()
        val validator = compileSchema(dagSchema)
        assertTrue(validator.check(JsonPrimitive("hello")))
        assertTrue(validator.check(JsonPrimitive(42)))
        assertFalse(validator.check(JsonPrimitive("a")))
        assertFalse(validator.check(JsonPrimitive(5)))
        assertFalse(validator.check(JsonPrimitive(true)))
        assertEquals(1, validator.errors(JsonPrimitive("a")).size)
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 1_000L, "Depth-28 diamond DAG compile + failing check/errors must stay O(V+E), took ${elapsedMs}ms")

        // 2. Cyclic clique of mutual anyOf/allOf refs exercises 7-bit GFP worklist solver cleanly
        val cyclicClique = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "A": { "anyOf": [ { "${'$'}ref": "#/${'$'}defs/B" }, { "${'$'}ref": "#/${'$'}defs/C" } ] },
                "B": { "anyOf": [ { "${'$'}ref": "#/${'$'}defs/A" }, { "type": "string" } ] },
                "C": { "allOf": [ { "${'$'}ref": "#/${'$'}defs/A" }, { "type": "integer", "minimum": 0 } ] }
              },
              "anyOf": [
                { "${'$'}ref": "#/${'$'}defs/C" },
                { "type": "boolean" }
              ]
            }
            """.trimIndent(),
        )
        val cyclicVal = compileSchema(cyclicClique)
        assertTrue(cyclicVal.check(JsonPrimitive(7)))
        assertTrue(cyclicVal.check(JsonPrimitive(true)))
        assertFalse(cyclicVal.check(JsonPrimitive(-3)))
        assertFalse(cyclicVal.check(JsonPrimitive("not-int-or-bool")))
    }

    @Test
    fun multiTypeArrayNullableUnionDoesNotCorruptNullOrOtherAllowedTypesIntoArray() {
        val nullableArraySchema = json.parseToJsonElement(
            """
            {
              "type": "object",
              "properties": {
                "ids": { "type": ["array", "null"], "items": { "type": "integer" } },
                "tags": { "type": ["array", "string"], "items": { "type": "integer" } },
                "count": { "type": ["integer", "null"] },
                "singleArr": { "type": ["array"], "items": { "type": "integer" } },
                "extra": { "type": "integer" }
              }
            }
            """.trimIndent(),
        )
        val v = compileSchema(nullableArraySchema, CompileOptions(coerce = true))

        // Sibling "extra":"5" forces coercion path; valid null/string MUST NOT be corrupted to [0] / [42]!
        val res1 = assertIs<ParseResult.Ok<JsonElement>>(
            v.parse(json.parseToJsonElement("""{"ids":null,"tags":"42","count":null,"singleArr":"7","extra":"5"}""")),
        )
        val obj1 = res1.value.jsonObject
        assertEquals(JsonNull, obj1["ids"], "null in [\"array\",\"null\"] must stay null, NOT [0]")
        assertEquals(JsonPrimitive("42"), obj1["tags"], "string in [\"array\",\"string\"] must stay string, NOT [42]")
        assertEquals(JsonNull, obj1["count"])
        assertEquals(JsonArray(listOf(JsonPrimitive(7))), obj1["singleArr"])
        assertEquals(5, obj1["extra"]!!.jsonPrimitive.int)

        // Direct coerce() call on root ["array", "null"] schema also preserves null and coerces array elements
        val rootNullableArr = compileSchema(
            json.parseToJsonElement("""{"type":["array","null"],"items":{"type":"integer"}}"""),
            CompileOptions(coerce = true),
        )
        assertEquals(JsonNull, rootNullableArr.coerce(JsonNull))
        val coercedArr = assertIs<ParseResult.Ok<JsonElement>>(
            rootNullableArr.parse(json.parseToJsonElement("""["10","20"]""")),
        )
        assertEquals(listOf(10, 20), coercedArr.value.jsonArray.map { it.jsonPrimitive.int })

        // Non-matching value in ["array", "null"] still coerces when valid (e.g. "42" -> [42])
        val wrapped = assertIs<ParseResult.Ok<JsonElement>>(rootNullableArr.parse(JsonPrimitive("42")))
        assertEquals(listOf(42), wrapped.value.jsonArray.map { it.jsonPrimitive.int })

        // Float-integral 1.0 in ["integer", "null"] normalizes to integer 1
        val floatInt = assertIs<ParseResult.Ok<JsonElement>>(
            v.parse(json.parseToJsonElement("""{"count":1.0}""")),
        )
        assertEquals("1", floatInt.value.jsonObject["count"]!!.jsonPrimitive.content)
    }

    @Test
    fun optionalNullCoercionHandlesResolvedRefsAllOfRequiredMergeAndDraft2020Siblings() {
        // 1. Optional $ref to non-nullable object/string drops null; nullable $ref preserves null;
        //    unresolved $ref with REJECT does NOT hide the unresolved-ref error.
        val refSchema = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "User": { "type": "object", "properties": { "name": { "type": "string" } }, "required": ["name"] },
                "NullableNote": { "type": ["string", "null"] },
                "Node": {
                  "type": "object",
                  "properties": {
                    "v": { "type": "integer" },
                    "next": { "${'$'}ref": "#/${'$'}defs/Node" }
                  },
                  "required": ["v"]
                }
              },
              "type": "object",
              "properties": {
                "user": { "${'$'}ref": "#/${'$'}defs/User" },
                "note": { "${'$'}ref": "#/${'$'}defs/NullableNote" },
                "tree": { "${'$'}ref": "#/${'$'}defs/Node" }
              }
            }
            """.trimIndent(),
        )
        val refVal = compileSchema(refSchema, CompileOptions(coerce = true))
        val parsedRef = assertIs<ParseResult.Ok<JsonElement>>(
            refVal.parse(json.parseToJsonElement("""{"user":null,"note":null,"tree":{"v":"1","next":null}}""")),
        )
        val refObj = parsedRef.value.jsonObject
        assertFalse("user" in refObj, "Optional non-nullable \$ref null must be dropped")
        assertEquals(JsonNull, refObj["note"], "Optional nullable \$ref null must be preserved")
        val treeObj = refObj["tree"]!!.jsonObject
        assertEquals(1, treeObj["v"]!!.jsonPrimitive.int)
        assertFalse("next" in treeObj, "Optional recursive \$ref null must be dropped")

        val unresolvedSchema = json.parseToJsonElement(
            """{"type":"object","properties":{"broken":{"${'$'}ref":"#/${'$'}defs/Missing"}}}""",
        )
        val unresolvedVal = compileSchema(
            unresolvedSchema,
            CompileOptions(coerce = true, unresolvedRefs = UnresolvedRefPolicy.REJECT),
        )
        assertIs<ParseResult.Err>(unresolvedVal.parse(json.parseToJsonElement("""{"broken":null}""")))

        // 2. allOf optional null dropping respects merged `required` across sibling allOf branches
        val allOfSchema = json.parseToJsonElement(
            """
            {
              "allOf": [
                {
                  "type": "object",
                  "required": ["id", "reqAcrossAllOf"],
                  "properties": {
                    "id": { "type": "string" },
                    "optA": { "type": "string" }
                  }
                },
                {
                  "type": "object",
                  "properties": {
                    "optB": { "type": "integer" },
                    "reqAcrossAllOf": { "type": "object" }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val allOfVal = compileSchema(allOfSchema, CompileOptions(coerce = true))
        val allOfOk = assertIs<ParseResult.Ok<JsonElement>>(
            allOfVal.parse(json.parseToJsonElement("""{"id":"abc","optA":null,"optB":null,"reqAcrossAllOf":{}}""")),
        )
        assertFalse("optA" in allOfOk.value.jsonObject)
        assertFalse("optB" in allOfOk.value.jsonObject)
        // reqAcrossAllOf is required by allOf[0] and typed object by allOf[1]: null MUST NOT be dropped!
        assertIs<ParseResult.Err>(
            allOfVal.parse(json.parseToJsonElement("""{"id":"abc","reqAcrossAllOf":null}""")),
        )

        // 3. Draft 2020-12 $ref with sibling properties drops optional nulls in both target & sibling
        val siblingRefSchema = json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "Base": { "type": "object", "properties": { "baseOpt": { "type": "integer" } } }
              },
              "${'$'}ref": "#/${'$'}defs/Base",
              "properties": { "extraOpt": { "type": "string" } }
            }
            """.trimIndent(),
        )
        val siblingVal = compileSchema(siblingRefSchema, CompileOptions(coerce = true))
        val siblingOk = assertIs<ParseResult.Ok<JsonElement>>(
            siblingVal.parse(json.parseToJsonElement("""{"baseOpt":null,"extraOpt":null}""")),
        )
        assertTrue(siblingOk.value.jsonObject.isEmpty())
    }

    @Test
    fun numericBoundsEnforceExact64BitIntegerPrecisionAbove2Pow53AndAtLongExtremes() {
        // 2^53 = 9007199254740992, 2^53 + 1 = 9007199254740993 (lost precision in Double!)
        val max2Pow53 = compileSchema(json.parseToJsonElement("""{"type":"integer","maximum":9007199254740992}"""))
        assertTrue(max2Pow53.check(json.parseToJsonElement("9007199254740992")))
        assertFalse(max2Pow53.check(json.parseToJsonElement("9007199254740993")))
        assertEquals(1, max2Pow53.errors(json.parseToJsonElement("9007199254740993")).size)

        val min2Pow53Plus1 = compileSchema(json.parseToJsonElement("""{"type":"number","minimum":9007199254740993}"""))
        assertFalse(min2Pow53Plus1.check(json.parseToJsonElement("9007199254740992")))
        assertFalse(min2Pow53Plus1.check(json.parseToJsonElement("9007199254740992.0")))
        assertTrue(min2Pow53Plus1.check(json.parseToJsonElement("9007199254740993")))
        assertTrue(min2Pow53Plus1.check(json.parseToJsonElement("9007199254740994.0")))
        val minErr = min2Pow53Plus1.errors(json.parseToJsonElement("9007199254740992")).single()
        assertTrue("9007199254740993" in minErr.message, "Expected exact 64-bit bound in message, got: ${minErr.message}")

        val exMin = compileSchema(json.parseToJsonElement("""{"type":"integer","exclusiveMinimum":9007199254740992}"""))
        assertFalse(exMin.check(json.parseToJsonElement("9007199254740992")))
        assertTrue(exMin.check(json.parseToJsonElement("9007199254740993")))
        assertTrue(exMin.errors(json.parseToJsonElement("9007199254740993")).isEmpty())

        // Long.MAX_VALUE / Long.MIN_VALUE extremes
        val exMaxLong = compileSchema(json.parseToJsonElement("""{"type":"integer","exclusiveMaximum":9223372036854775807}"""))
        assertFalse(exMaxLong.check(json.parseToJsonElement("9223372036854775807")))
        assertTrue(exMaxLong.check(json.parseToJsonElement("9223372036854775806")))
        assertEquals(1, exMaxLong.errors(json.parseToJsonElement("9223372036854775807")).size)

        val minNearLongMin = compileSchema(json.parseToJsonElement("""{"type":"integer","minimum":-9223372036854775807}"""))
        assertFalse(minNearLongMin.check(json.parseToJsonElement("-9223372036854775808")))
        assertTrue(minNearLongMin.check(json.parseToJsonElement("-9223372036854775807")))

        // Fractional Double bounds against Long values & 2^63 Double bound against Long.MAX_VALUE
        val fracBounds = compileSchema(json.parseToJsonElement("""{"type":"integer","minimum":-0.5,"maximum":0.5}"""))
        assertTrue(fracBounds.check(json.parseToJsonElement("0")))
        assertFalse(fracBounds.check(json.parseToJsonElement("-1")))
        assertFalse(fracBounds.check(json.parseToJsonElement("1")))

        val twoPow63Bound = compileSchema(json.parseToJsonElement("""{"type":"number","exclusiveMaximum":9223372036854775808.0}"""))
        assertTrue(twoPow63Bound.check(json.parseToJsonElement("9223372036854775807")))
        assertFalse(twoPow63Bound.check(json.parseToJsonElement("9223372036854775808.0")))
    }

    @Test
    fun allOfNotContainsDiamondsAndCoercionDropOptionalNullsStayLinearAndPreserveRefErrors() {
        val depth = 28

        // 1. Depth-28 allOf diamond (2^28 paths on acceptance without CheckMemo)
        val allOfDefs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"allOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"string","minLength":1}""")
        }
        val allOfSchema = json.parseToJsonElement("""{"${'$'}defs":{$allOfDefs},"${'$'}ref":"#/${'$'}defs/L0"}""")
        val t0 = TimeSource.Monotonic.markNow()
        val allOfVal = compileSchema(allOfSchema)
        assertTrue(allOfVal.check(JsonPrimitive("ok")))
        assertFalse(allOfVal.check(JsonPrimitive("")))
        assertTrue(t0.elapsedNow().inWholeMilliseconds < 1_000L, "Depth-28 allOf diamond must stay O(V+E)")

        // 2. Depth-28 anyOf diamond inside `not` and `contains` must activate CheckMemo
        val unionDefs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val next = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(""""L$i":{"anyOf":[$next,$next]}""")
            }
            append(""","L$depth":{"type":"integer","minimum":10}""")
        }
        val notDiamond = compileSchema(json.parseToJsonElement("""{"${'$'}defs":{$unionDefs},"not":{"${'$'}ref":"#/${'$'}defs/L0"}}"""))
        val t1 = TimeSource.Monotonic.markNow()
        assertTrue(notDiamond.check(JsonPrimitive("fail-inner-passes-not")))
        assertFalse(notDiamond.check(JsonPrimitive(42)))
        assertTrue(t1.elapsedNow().inWholeMilliseconds < 1_000L, "Depth-28 diamond inside `not` must stay O(V+E)")

        val containsDiamond = compileSchema(json.parseToJsonElement("""{"${'$'}defs":{$unionDefs},"type":"array","contains":{"${'$'}ref":"#/${'$'}defs/L0"}}"""))
        val t2 = TimeSource.Monotonic.markNow()
        assertFalse(containsDiamond.check(json.parseToJsonElement("""["x","y"]""")))
        assertTrue(containsDiamond.check(json.parseToJsonElement("""["x",25]""")))
        assertTrue(t2.elapsedNow().inWholeMilliseconds < 1_000L, "Depth-28 diamond inside `contains` must stay O(V+E)")

        // 3. Coercion (dropOptionalNullsInUnion) on depth-28 diamond union with failing JsonObject must stay O(V+E)
        val coerceDiamond = compileSchema(
            json.parseToJsonElement("""{"${'$'}defs":{$unionDefs},"${'$'}ref":"#/${'$'}defs/L0"}"""),
            CompileOptions(coerce = true),
        )
        val t3 = TimeSource.Monotonic.markNow()
        assertIs<ParseResult.Err>(coerceDiamond.parse(json.parseToJsonElement("""{"opt":null,"other":1}""")))
        assertTrue(t3.elapsedNow().inWholeMilliseconds < 1_000L, "Coercion dropOptionalNulls on depth-28 diamond must stay O(V+E)")

        // 4. Multi-hop unresolved $ref and `false` property schema must NOT be masked by dropOptionalNulls
        val chainedUnresolved = compileSchema(
            json.parseToJsonElement(
                """
                {
                  "${'$'}defs": { "Alias": { "${'$'}ref": "#/${'$'}defs/Missing" } },
                  "type": "object",
                  "properties": {
                    "chained": { "${'$'}ref": "#/${'$'}defs/Alias" },
                    "forbidden": false
                  }
                }
                """.trimIndent(),
            ),
            CompileOptions(coerce = true, unresolvedRefs = UnresolvedRefPolicy.REJECT),
        )
        assertIs<ParseResult.Err>(chainedUnresolved.parse(json.parseToJsonElement("""{"chained":null}""")))
        assertIs<ParseResult.Err>(chainedUnresolved.parse(json.parseToJsonElement("""{"forbidden":null}""")))
    }
}
