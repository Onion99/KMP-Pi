package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Cycle7SchemaHardeningTest {

    @Test
    fun asciiCharClassFastPathMatchesPlatformRegexExactly() {
        val patterns = listOf(
            "^[A-Za-z0-9_./-]+$",
            "^[a-z0-9_-]*$",
            "^[0-9]+$",
            "^[^a-z]+$", // negated -> falls back to Regex
            "^(?:abc|def)+$", // non-char-class -> falls back to Regex
            "^[a-z\\-]+$", // escaped hyphen
            "^[a-b--z]+$", // ambiguous double-hyphen range
            "^[--0]+$", // leading hyphen range
            "^[-a-z]+$", // leading literal hyphen
            "^[a-z-]+$", // trailing literal hyphen
        )
        val inputs = listOf(
            "",
            "src/main/kotlin/App.kt",
            "hello_world-123",
            "0123456789",
            "ABC",
            "abc\n",
            "abc\r",
            "abc\r\n",
            "\r\n",
            "abc\u0085",
            "abc\u2028",
            "abc\u2029",
            "has space",
            "中文",
            "c",
            "-",
            "a-b",
            ".",
            "/",
        )
        for (pat in patterns) {
            val regex = Regex(pat)
            val schema = buildJsonObject {
                put("type", "string")
                put("pattern", pat)
            }
            val validator = compileSchema(schema)
            for (input in inputs) {
                val expected = regex.containsMatchIn(input)
                val actual = validator.check(JsonPrimitive(input))
                assertEquals(expected, actual, "Mismatch for pattern=$pat input=${input.replace("\n", "\\n").replace("\r", "\\r")}")
                assertEquals(expected, validator.errors(JsonPrimitive(input)).isEmpty(), "errors() mismatch for pattern=$pat")
            }
        }
    }

    @Test
    fun zeroStateAcyclicTaggedUnionAndCyclicSchemasCoerceIdentically() {
        // 1. Acyclic 80-variant $ref + allOf tagged oneOf (uses zero-CoercionState fast path)
        val defs = (0 until 80).joinToString(",") { i ->
            """"V$i":{"allOf":[{"${'$'}ref":"#/${'$'}defs/Base"},{"properties":{"kind":{"const":"k$i"},"n":{"type":"integer"}},"required":["kind","n"]}]}"""
        }
        val branches = (0 until 80).joinToString(",") { i -> """{"${'$'}ref":"#/${'$'}defs/V$i"}""" }
        val acyclicSchema = Json.parseToJsonElement(
            """{"${'$'}defs":{"Base":{"type":"object","properties":{"id":{"type":"string"}},"required":["id"]},$defs},"oneOf":[$branches]}""",
        )
        val validator = compileSchema(acyclicSchema, CompileOptions(coerce = true))
        assertFalse(validator.usesCoercionState, "Acyclic tagged union sharing non-union Base must use zero-CoercionState fast path")
        for (i in 0 until 80) {
            val payload = Json.parseToJsonElement("""{"id":"req-$i","kind":"k$i","n":"$i"}""")
            val res = assertIs<ParseResult.Ok<JsonElement>>(validator.parse(payload))
            val obj = res.value.jsonObject
            assertEquals(i, obj["n"]!!.jsonPrimitive.int)
            assertEquals("k$i", obj["kind"]!!.jsonPrimitive.content)
        }
        val bad = Json.parseToJsonElement("""{"id":"req-x","kind":"unknown","n":1}""")
        assertIs<ParseResult.Err>(validator.parse(bad))

        // 2. Diamond shared union $ref (must still detect shared union and coerce cleanly)
        val diamondSchema = Json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "Val": { "oneOf": [ { "type": "boolean" }, { "type": "integer" } ] }
              },
              "type": "object",
              "properties": {
                "a": { "${'$'}ref": "#/${'$'}defs/Val" },
                "b": { "${'$'}ref": "#/${'$'}defs/Val" }
              }
            }
            """.trimIndent(),
        )
        val diamondVal = compileSchema(diamondSchema, CompileOptions(coerce = true))
        assertTrue(diamondVal.usesCoercionState, "Shared union ref must enable CoercionState")
        val dRes = assertIs<ParseResult.Ok<JsonElement>>(diamondVal.parse(Json.parseToJsonElement("""{"a":"42","b":"true"}""")))
        assertEquals(42, dRes.value.jsonObject["a"]!!.jsonPrimitive.int)
        assertEquals(true, dRes.value.jsonObject["b"]!!.jsonPrimitive.boolean)

        // 3. Recursive/cyclic schema (must still enable CoercionState cycle protection)
        val cyclicSchema = Json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "Node": {
                  "type": "object",
                  "properties": {
                    "v": { "type": "integer" },
                    "next": { "${'$'}ref": "#/${'$'}defs/Node" }
                  },
                  "required": ["v"]
                }
              },
              "${'$'}ref": "#/${'$'}defs/Node"
            }
            """.trimIndent(),
        )
        val cyclicVal = compileSchema(cyclicSchema, CompileOptions(coerce = true))
        assertTrue(cyclicVal.usesCoercionState, "Cyclic schema must enable CoercionState")
        val cRes = assertIs<ParseResult.Ok<JsonElement>>(
            cyclicVal.parse(Json.parseToJsonElement("""{"v":"1","next":{"v":"2","next":{"v":"3"}}}""")),
        )
        assertEquals(1, cRes.value.jsonObject["v"]!!.jsonPrimitive.int)
        assertEquals(3, cRes.value.jsonObject["next"]!!.jsonObject["next"]!!.jsonObject["v"]!!.jsonPrimitive.int)
    }

    @Test
    fun zeroIteratorPropKeysEnforcesAdditionalPropertiesAndCachedEnumErrors() {
        val objSchema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["a"],
              "additionalProperties": false,
              "properties": {
                "a": { "type": "integer" },
                "b": { "type": "string" }
              }
            }
            """.trimIndent(),
        )
        val v = compileSchema(objSchema)
        assertTrue(v.check(Json.parseToJsonElement("""{"a":1}""")))
        assertTrue(v.check(Json.parseToJsonElement("""{"a":1,"b":"ok"}""")))
        assertFalse(v.check(Json.parseToJsonElement("""{"a":1,"extra":true}""")))
        assertFalse(v.check(Json.parseToJsonElement("""{"b":"ok"}""")))

        // Cached enum error message for > 20 entries and <= 20 entries
        val largeEnum = compileSchema(
            JsonObject(mapOf("enum" to JsonArray((0 until 50).map { JsonPrimitive("v$it") }))),
            CompileOptions(coerce = true),
        )
        val err1 = assertIs<ParseResult.Err>(largeEnum.parse(JsonPrimitive("nope")))
        val err2 = assertIs<ParseResult.Err>(largeEnum.parse(JsonPrimitive(99999)))
        assertEquals(err1.errors.single().message, err2.errors.single().message)
        assertTrue("... (30 more)" in err1.errors.single().message)

        val smallEnum = compileSchema(
            JsonObject(mapOf("enum" to JsonArray(listOf(JsonPrimitive("x"), JsonPrimitive("y"))))),
        )
        val sErr = smallEnum.errors(JsonPrimitive("z"))
        assertEquals("value must be one of \"x\", \"y\"", sErr.single().message)
    }

    @Test
    fun dagSharedWrapperContainingDescendantUnionEnablesMemoizationAndStrictIntCoercionWorks() {
        // 10-layer UNTAGGED diamond DAG where each shared $defs/L{i} is an allOf wrapping a oneOf
        // that references $defs/L{i+1} twice. Without detecting descendant unions under shared
        // wrappers, detectNeedsCoercionState() returns false and coercion loses memoization!
        val depth = 10
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                val nextRef = """{"${'$'}ref":"#/${'$'}defs/L${i + 1}"}"""
                append(
                    """"L$i":{"allOf":[{"oneOf":[{"allOf":[$nextRef,{"properties":{"a":{"type":"integer"}}}]},{"allOf":[$nextRef,{"properties":{"b":{"type":"integer"}}}]}]}]}""",
                )
            }
            append(""","L$depth":{"type":"object","properties":{"v":{"type":"integer"}},"required":["v"]}""")
        }
        val dagSchema = Json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/L0"}""")
        val dagValidator = compileSchema(dagSchema, CompileOptions(coerce = true))
        assertTrue(
            dagValidator.usesCoercionState,
            "DAG-shared wrapper node containing descendant oneOf/anyOf must enable CoercionState memoization",
        )
        val payload = Json.parseToJsonElement("""{"a":"1","b":"2","v":"not-an-int"}""")
        assertIs<ParseResult.Err>(dagValidator.parse(payload))

        // Verify parse() short-circuit after convert() still coerces 1.0 -> 1 for strictInteger=true
        // and drops optional nulls cleanly alongside patternProperties / propertyNames.
        val mixedSchema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["n"],
              "additionalProperties": false,
              "properties": {
                "n": { "type": "integer" },
                "opt": { "type": "string" }
              },
              "patternProperties": {
                "^x_": { "type": "integer" }
              },
              "propertyNames": {
                "pattern": "^[a-z_]+$"
              }
            }
            """.trimIndent(),
        )
        val mixedVal = compileSchema(mixedSchema, CompileOptions(coerce = true))
        val parsed = assertIs<ParseResult.Ok<JsonElement>>(
            mixedVal.parse(Json.parseToJsonElement("""{"n":1.0,"opt":null,"x_a":"7"}""")),
        )
        val obj = parsed.value.jsonObject
        assertEquals("1", obj["n"]!!.jsonPrimitive.content)
        assertFalse("opt" in obj, "Optional null must be dropped")
        assertEquals(7, obj["x_a"]!!.jsonPrimitive.int)
        assertIs<ParseResult.Err>(mixedVal.parse(Json.parseToJsonElement("""{"n":1,"BAD_KEY":1}""")))

        // Sparse object against large schema (64 optional properties) must still validate & coerce accurately
        val largeProps = (0 until 64).joinToString(",") { i -> """"p$i":{"type":"integer"}""" }
        val sparseSchema = Json.parseToJsonElement(
            """{"type":"object","additionalProperties":false,"properties":{$largeProps}}""",
        )
        val sparseVal = compileSchema(sparseSchema, CompileOptions(coerce = true))
        val sparseOk = assertIs<ParseResult.Ok<JsonElement>>(
            sparseVal.parse(Json.parseToJsonElement("""{"p0":"10","p63":"20"}""")),
        )
        assertEquals(10, sparseOk.value.jsonObject["p0"]!!.jsonPrimitive.int)
        assertEquals(20, sparseOk.value.jsonObject["p63"]!!.jsonPrimitive.int)
        assertFalse(sparseVal.check(Json.parseToJsonElement("""{"p0":10,"extra":1}""")))
    }
}
