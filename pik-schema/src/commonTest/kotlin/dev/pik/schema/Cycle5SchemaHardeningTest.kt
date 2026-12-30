package dev.pik.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class Cycle5SchemaHardeningTest {

    private fun parse(raw: String) = Json.parseToJsonElement(raw)

    @Test
    fun multipleOfHandlesBigMantissaAndExtremeExponentsWithoutOom() {
        val schema = compileSchema(
            buildJsonObject {
                put("type", "number")
                put("multipleOf", JsonUnquotedLiteral("1.0000000000000000001e-305"))
            },
        )
        assertFalse(schema.check(JsonUnquotedLiteral("1e308")))
        assertTrue(schema.check(JsonUnquotedLiteral("10000000000000000001e289")))

        // Very large decimal divisor with >19 significant digits
        val hugeMantissa = compileSchema(
            buildJsonObject {
                put("type", "number")
                put("multipleOf", JsonUnquotedLiteral("0.1234567890123456789012345"))
            },
        )
        assertTrue(hugeMantissa.check(JsonUnquotedLiteral("0.2469135780246913578024690")))
        assertFalse(hugeMantissa.check(JsonUnquotedLiteral("0.2469135780246913578024691")))
    }

    @Test
    fun deepRecursiveUnionCoercionExceeding32NodesCompletesLinearlyWithoutMemoPoisoning() {
        val schema = compileSchema(
            parse(
                """
                {
                  "${'$'}defs": {
                    "node": {
                      "anyOf": [
                        {
                          "type": "object",
                          "properties": {
                            "left": { "${'$'}ref": "#/${'$'}defs/node" },
                            "right": { "${'$'}ref": "#/${'$'}defs/node" },
                            "tag": { "type": "string" }
                          },
                          "required": ["left", "right", "tag"]
                        },
                        {
                          "type": "object",
                          "properties": {
                            "left": { "${'$'}ref": "#/${'$'}defs/node" },
                            "right": { "${'$'}ref": "#/${'$'}defs/node" }
                          },
                          "required": ["left", "right"]
                        },
                        {
                          "type": "object",
                          "properties": {
                            "val": { "type": "integer" }
                          },
                          "required": ["val"]
                        }
                      ]
                    }
                  },
                  "${'$'}ref": "#/${'$'}defs/node"
                }
                """.trimIndent(),
            ),
            CompileOptions(coerce = true),
        )

        fun buildTree(depth: Int): JsonObject = if (depth == 0) {
            buildJsonObject { put("val", "42") }
        } else {
            buildJsonObject {
                put("left", buildTree(depth - 1))
                put("right", buildTree(depth - 1))
            }
        }

        val parsed = schema.parse(buildTree(6)) // 127 nodes (>32)
        val ok = assertIs<ParseResult.Ok<JsonElement>>(parsed)
        var cur = ok.value as JsonObject
        repeat(6) { cur = cur["left"] as JsonObject }
        assertEquals(JsonPrimitive(42L), cur["val"])
    }

    @Test
    fun integerSaturationIsRejectedInsteadOfClampingToLongMax() {
        val schema = compileSchema(
            parse("""{"type":"integer","minimum":-1e19,"maximum":1e19}"""),
            CompileOptions(coerce = true),
        )
        assertFalse(schema.check(JsonUnquotedLiteral("1e30")))
        assertFalse(schema.check(JsonUnquotedLiteral("-1e30")))
        assertIs<ParseResult.Err>(schema.parse(JsonPrimitive("99999999999999999999")))
        assertIs<ParseResult.Err>(schema.parse(JsonPrimitive("1e30")))
        assertIs<ParseResult.Err>(schema.parse(JsonPrimitive("-1e30")))
        assertIs<ParseResult.Ok<JsonElement>>(schema.parse(JsonPrimitive("9007199254740991")))
    }

    @Test
    fun draft7AdditionalItemsAndPercentEncodedJsonPointerRefsWork() {
        // Draft 7 tuple `items` + `additionalItems: false`
        val tupleClosed = compileSchema(
            parse("""{"type":"array","items":[{"type":"string"},{"type":"integer"}],"additionalItems":false}"""),
        )
        assertTrue(tupleClosed.check(parse("""["a", 1]""")))
        assertFalse(tupleClosed.check(parse("""["a", 1, "extra"]""")))

        // Draft 7 tuple `items` + subschema `additionalItems`
        val tupleTypedExtra = compileSchema(
            parse("""{"type":"array","items":[{"type":"string"}],"additionalItems":{"type":"boolean"}}"""),
        )
        assertTrue(tupleTypedExtra.check(parse("""["a", true, false]""")))
        assertFalse(tupleTypedExtra.check(parse("""["a", true, 123]""")))

        // RFC 6901 URI percent-encoded $ref (`%24defs`, `%20`, `%2F`)
        val uriRefSchema = compileSchema(
            parse(
                """
                {
                  "${'$'}defs": {
                    "my type": { "type": "string", "minLength": 2 }
                  },
                  "${'$'}ref": "#/%24defs/my%20type"
                }
                """.trimIndent(),
            ),
        )
        assertTrue(uriRefSchema.check(JsonPrimitive("ok")))
        assertFalse(uriRefSchema.check(JsonPrimitive("x")))
    }

    @Test
    fun mixedTypeUntaggedAnyOfAndOneOfDispatchAccurately() {
        val schema = compileSchema(
            buildJsonObject {
                put(
                    "oneOf",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "string"); put("minLength", 3) })
                        add(buildJsonObject { put("type", "integer"); put("minimum", 10) })
                        add(buildJsonObject { put("type", "boolean") })
                        add(buildJsonObject { put("type", "null") })
                        add(buildJsonObject { put("type", "array"); put("minItems", 1) })
                        add(buildJsonObject { put("type", "object"); put("required", buildJsonArray { add(JsonPrimitive("id")) }) })
                    },
                )
            },
        )
        assertTrue(schema.check(JsonPrimitive("hello")))
        assertFalse(schema.check(JsonPrimitive("hi")))
        assertTrue(schema.check(JsonPrimitive(42)))
        assertFalse(schema.check(JsonPrimitive(3)))
        assertTrue(schema.check(JsonPrimitive(true)))
        assertTrue(schema.check(parse("null")))
        assertTrue(schema.check(parse("[1]")))
        assertFalse(schema.check(parse("[]")))
        assertTrue(schema.check(parse("""{"id":1}""")))
        assertFalse(schema.check(parse("""{}""")))
    }

    @Test
    fun numberIntersectionIntegerUnionDispatchDraft7CoercionDualAnyOfOneOfAndTinyMultipleOf() {
        // 1. TypeBucketUnionDispatch must preserve number ∩ integer branches (TYPE_NUMBER includes TYPE_INTEGER)
        val oneOfNumInt = compileSchema(
            parse(
                """
                {
                  "oneOf": [
                    { "type": "number", "maximum": 10 },
                    { "allOf": [ { "type": "number" }, { "type": "integer", "minimum": 5 } ] }
                  ]
                }
                """.trimIndent(),
            ),
        )
        assertTrue(oneOfNumInt.check(JsonPrimitive(3)))
        assertTrue(oneOfNumInt.check(JsonPrimitive(12)))
        assertFalse(oneOfNumInt.check(JsonPrimitive(7)), "7 matches BOTH branches so oneOf must reject it")

        val anyOfRefInt = compileSchema(
            parse(
                """
                {
                  "${'$'}defs": { "num": { "type": "number" } },
                  "anyOf": [
                    { "${'$'}ref": "#/${'$'}defs/num", "type": "integer", "minimum": 5 },
                    { "type": "string" }
                  ]
                }
                """.trimIndent(),
            ),
        )
        assertTrue(anyOfRefInt.check(JsonPrimitive(42)))
        assertFalse(anyOfRefInt.check(JsonPrimitive(3)))
        assertFalse(anyOfRefInt.check(JsonPrimitive(5.5)))

        // 2. Draft-7 tuple items + additionalItems coercion
        val tupleCoerce = compileSchema(
            parse("""{"type":"array","items":[{"type":"string"}],"additionalItems":{"type":"integer"}}"""),
            CompileOptions(coerce = true),
        )
        val coercedTuple = assertIs<ParseResult.Ok<JsonElement>>(tupleCoerce.parse(parse("""["a", "42", "99"]""")))
        assertEquals(parse("""["a", 42, 99]"""), coercedTuple.value)

        // 3. Node having BOTH anyOf and oneOf must not collide in coercion memo
        val dualUnion = compileSchema(
            parse(
                """
                {
                  "anyOf": [ { "type": "string", "minLength": 5 }, { "type": "integer" } ],
                  "oneOf": [ { "type": "integer", "minimum": 10 }, { "type": "boolean" } ]
                }
                """.trimIndent(),
            ),
            CompileOptions(coerce = true),
        )
        val coercedDual = assertIs<ParseResult.Ok<JsonElement>>(dualUnion.parse(JsonPrimitive("42")))
        assertEquals(JsonPrimitive(42L), coercedDual.value)

        // 4. Tiny subnormal multipleOf (1e-324) & deterministic big-mantissa Knuth Algorithm D stress
        val tinySchema = compileSchema(
            buildJsonObject {
                put("type", "number")
                put("multipleOf", JsonUnquotedLiteral("1e-324"))
            },
        )
        assertTrue(tinySchema.check(JsonUnquotedLiteral("1e-324")))
        assertTrue(tinySchema.check(JsonUnquotedLiteral("7e-324")))
        assertFalse(tinySchema.check(JsonUnquotedLiteral("1.5e-324")))

        val baseDigits = "12345678901234567890123456789"
        val bigDivisorSchema = compileSchema(
            buildJsonObject {
                put("type", "number")
                put("multipleOf", JsonUnquotedLiteral("0.$baseDigits"))
            },
        )
        fun mulDecimal(digits: String, k: Int): String {
            var carry = 0
            val out = CharArray(digits.length)
            for (i in digits.lastIndex downTo 0) {
                val prod = (digits[i] - '0') * k + carry
                out[i] = ('0'.code + (prod % 10)).toChar()
                carry = prod / 10
            }
            return "$carry.${out.concatToString()}"
        }
        for (k in 1..25) {
            val exact = mulDecimal(baseDigits, k)
            assertTrue(bigDivisorSchema.check(JsonUnquotedLiteral(exact)), "Expected $k * divisor ($exact) to pass")
            val lastDigit = exact.last()
            val perturbed = exact.dropLast(1) + if (lastDigit == '9') '8' else (lastDigit + 1)
            assertFalse(bigDivisorSchema.check(JsonUnquotedLiteral(perturbed)), "Expected perturbed $perturbed to fail")
        }
    }
}
