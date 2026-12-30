package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wave2BSchemaRegressionTest {
    @Test
    fun `allOf plus overlapping properties and patternProperties coerces without stage collision`() {
        val schema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "allOf": [
                { "properties": { "a": { "type": "integer" } } }
              ],
              "properties": { "b": { "type": "integer" } },
              "patternProperties": { "^b$": { "type": "integer" } }
            }
            """.trimIndent(),
        )
        val v = compileSchema(schema, CompileOptions(coerce = true))
        val out = v.coerce(Json.parseToJsonElement("""{"a":"10","b":"20"}""")).jsonObject
        assertEquals(10, out["a"]!!.jsonPrimitive.int)
        assertEquals(20, out["b"]!!.jsonPrimitive.int)
        assertTrue(v.check(out))
    }

    @Test
    fun `ref with sibling allOf and properties coerces both ref target and siblings`() {
        val schema = Json.parseToJsonElement(
            """
            {
              "${'$'}defs": {
                "Base": { "type": "object", "properties": { "x": { "type": "integer" } } }
              },
              "${'$'}ref": "#/${'$'}defs/Base",
              "properties": { "y": { "type": "boolean" } }
            }
            """.trimIndent(),
        )
        val v = compileSchema(schema, CompileOptions(coerce = true))
        val out = v.coerce(Json.parseToJsonElement("""{"x":"7","y":"true"}""")).jsonObject
        assertEquals(7, out["x"]!!.jsonPrimitive.int)
        assertEquals("true", out["y"]!!.jsonPrimitive.content)
        assertFalse(out["y"]!!.jsonPrimitive.isString)
        assertTrue(v.check(out))
    }

    @Test
    fun `node with both anyOf and oneOf coerces both union stages independently`() {
        val schema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "anyOf": [
                { "properties": { "a": { "type": "integer" } }, "required": ["a"] }
              ],
              "oneOf": [
                { "properties": { "b": { "type": "integer" } }, "required": ["b"] }
              ]
            }
            """.trimIndent(),
        )
        val v = compileSchema(schema, CompileOptions(coerce = true))
        val out = v.coerce(Json.parseToJsonElement("""{"a":"1","b":"2"}""")).jsonObject
        assertEquals(1, out["a"]!!.jsonPrimitive.int)
        assertEquals(2, out["b"]!!.jsonPrimitive.int)
        assertTrue(v.check(out))
    }

    @Test
    fun `dropOptionalNullsInUnion preserves extraRequired keys while dropping optional nulls`() {
        val schema = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "required": ["keep"],
              "anyOf": [
                { "properties": { "keep": { "type": ["string", "null"] }, "opt": { "type": "integer" } } }
              ]
            }
            """.trimIndent(),
        )
        val v = compileSchema(schema, CompileOptions(coerce = true))
        val out = v.coerce(Json.parseToJsonElement("""{"keep":null,"opt":null}""")) as JsonObject
        assertTrue("keep" in out, "Outer required key 'keep' must not be dropped")
        assertFalse("opt" in out, "Optional null key 'opt' should be dropped")
        assertTrue(v.check(out))
    }
}
