package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditFixSchemaTest {
    private val json = Json

    @Test
    fun deepLinearRefChainCompilesAndValidatesWithoutStackOverflow() {
        val depth = 4_000
        val defs = buildString {
            for (i in 0 until depth) {
                if (i > 0) append(',')
                append(""""R$i":{"${'$'}ref":"#/${'$'}defs/R${i + 1}"}""")
            }
            append(""","R$depth":{"type":"integer","minimum":10,"maximum":100}""")
        }
        val schema = json.parseToJsonElement("""{"${'$'}defs":{$defs},"${'$'}ref":"#/${'$'}defs/R0"}""")
        val validator = compileSchema(schema)

        assertTrue(validator.check(JsonPrimitive(42)))
        assertFalse(validator.check(JsonPrimitive(5)))
        assertFalse(validator.check(JsonPrimitive(101)))
        assertFalse(validator.check(JsonPrimitive("nope")))
        assertEquals(0, validator.errors(JsonPrimitive(42)).size)
        assertTrue(validator.errors(JsonPrimitive(5)).isNotEmpty())
    }

    @Test
    fun overflowingJsonNumber1e400RespectsNumericBoundsWithoutExplicitType() {
        val hugePos = json.parseToJsonElement("1e400")
        val hugeNeg = json.parseToJsonElement("-1e400")
        val notANumber = JsonPrimitive("Infinity")

        val maxSchema = compileSchema(json.parseToJsonElement("""{"maximum": 100}"""))
        assertFalse(maxSchema.check(hugePos), "1e400 must fail maximum: 100 even without explicit type")
        assertTrue(maxSchema.errors(hugePos).any { it.keyword == "maximum" })
        assertTrue(maxSchema.check(hugeNeg), "-1e400 is <= 100")
        assertTrue(maxSchema.check(notANumber), "String 'Infinity' is not a JSON number")

        val exMaxSchema = compileSchema(json.parseToJsonElement("""{"exclusiveMaximum": 100}"""))
        assertFalse(exMaxSchema.check(hugePos))
        assertTrue(exMaxSchema.errors(hugePos).any { it.keyword == "exclusiveMaximum" })

        val minSchema = compileSchema(json.parseToJsonElement("""{"minimum": -10}"""))
        assertFalse(minSchema.check(hugeNeg), "-1e400 must fail minimum: -10 even without explicit type")
        assertTrue(minSchema.errors(hugeNeg).any { it.keyword == "minimum" })
        assertTrue(minSchema.check(hugePos), "1e400 is >= -10")

        val exMinSchema = compileSchema(json.parseToJsonElement("""{"exclusiveMinimum": -10}"""))
        assertFalse(exMinSchema.check(hugeNeg))
        assertTrue(exMinSchema.errors(hugeNeg).any { it.keyword == "exclusiveMinimum" })

        val mult3Schema = compileSchema(json.parseToJsonElement("""{"multipleOf": 3}"""))
        assertFalse(mult3Schema.check(hugePos), "10^400 is not divisible by 3")
        assertTrue(mult3Schema.errors(hugePos).any { it.keyword == "multipleOf" })

        val mult5Schema = compileSchema(json.parseToJsonElement("""{"multipleOf": 5}"""))
        assertTrue(mult5Schema.check(hugePos), "10^400 is divisible by 5")
        assertEquals(0, mult5Schema.errors(hugePos).size)
    }
}
