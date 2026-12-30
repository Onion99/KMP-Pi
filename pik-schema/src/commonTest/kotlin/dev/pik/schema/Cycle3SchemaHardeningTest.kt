package dev.pik.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle3SchemaHardeningTest {

    private fun parse(raw: String) = Json.parseToJsonElement(raw)

    @Test
    fun jsonDeepEqualAndCanonicalKeyRespectExactLongVsDoublePrecisionAcross2Pow53And2Pow63() {
        // 2^53 + 1 (9007199254740993) != 2^53 (9007199254740992.0)
        assertFalse(jsonDeepEqual(parse("9007199254740993"), parse("9007199254740992.0")))
        assertFalse(jsonDeepEqual(parse("9007199254740993"), parse("9007199254740993.0"))) // 9007199254740993.0 rounds to 9007199254740992.0 in IEEE 754

        // 2^53 + 2 (9007199254740994) IS exactly representable in IEEE 754 Double -> equal!
        assertTrue(jsonDeepEqual(parse("9007199254740994"), parse("9007199254740994.0")))

        // Long.MAX_VALUE (2^63 - 1) != 2^63 (9223372036854775808.0)
        assertFalse(jsonDeepEqual(parse("9223372036854775807"), parse("9223372036854775808.0")))

        // Long.MIN_VALUE (-2^63) IS exactly representable as Double (-9223372036854775808.0) -> equal!
        assertTrue(jsonDeepEqual(parse("-9223372036854775808"), parse("-9223372036854775808.0")))

        // -0.0 == 0
        assertTrue(jsonDeepEqual(parse("-0.0"), parse("0")))

        // uniqueItems must use consistent hashCode + equals for all the above pairs
        val uniqueSchema = compileSchema(parse("""{"type":"array","uniqueItems":true}"""))
        assertTrue(uniqueSchema.check(parse("[9007199254740993, 9007199254740992.0]")))
        assertTrue(uniqueSchema.check(parse("[9223372036854775807, 9223372036854775808.0]")))
        assertFalse(uniqueSchema.check(parse("[9007199254740994, 9007199254740994.0]")))
        assertFalse(uniqueSchema.check(parse("[-9223372036854775808, -9223372036854775808.0]")))
        assertFalse(uniqueSchema.check(parse("[0, -0.0]")))

        // Large mixed array (>4 items) exercises hash-based uniqueItems path
        assertTrue(uniqueSchema.check(parse("[1, 2, 3, 4, 5, 9007199254740993, 9007199254740992.0]")))
        assertFalse(uniqueSchema.check(parse("[1, 2, 3, 4, 5, 9007199254740994, 9007199254740994.0]")))
    }

    @Test
    fun exactDecimalMultipleOfEliminatesFloatingPointDriftAndHandlesExtremes() {
        val centSchema = compileSchema(parse("""{"type":"number","multipleOf":0.01}"""))
        assertTrue(centSchema.check(parse("0")))
        assertTrue(centSchema.check(parse("-0.0")))
        assertTrue(centSchema.check(parse("0.03")))
        assertTrue(centSchema.check(parse("10000000.01")))
        assertTrue(centSchema.check(parse("9999999999.99")))
        assertFalse(centSchema.check(parse("0.010000000005")))
        assertFalse(centSchema.check(parse("10000000.015")))

        val bpsSchema = compileSchema(parse("""{"type":"number","multipleOf":0.0001}"""))
        assertTrue(bpsSchema.check(parse("123456.7891")))
        assertFalse(bpsSchema.check(parse("123456.78915")))

        val kSchema = compileSchema(parse("""{"type":"number","multipleOf":1000}"""))
        assertTrue(kSchema.check(parse("5000")))
        assertFalse(kSchema.check(parse("1000.0000005")))

        val threeSchema = compileSchema(parse("""{"type":"number","multipleOf":3}"""))
        assertFalse(threeSchema.check(parse("9007199254740995"))) // 9007199254740995 % 3 == 2
        assertTrue(threeSchema.check(parse("9007199254740993"))) // 9007199254740993 = 3 * 3002399751580331
        assertFalse(threeSchema.check(parse("1e308"))) // 10^308 % 3 == 1

        val hugeCentSchema = compileSchema(parse("""{"type":"number","multipleOf":0.01}"""))
        assertTrue(hugeCentSchema.check(parse("1e308")))

        val tinyDivSchema = compileSchema(parse("""{"type":"number","multipleOf":1e-308}"""))
        assertTrue(tinyDivSchema.check(parse("1e308")))

        val quarterSchema = compileSchema(parse("""{"type":"number","multipleOf":0.25}"""))
        assertTrue(quarterSchema.check(parse("0.5")))
        assertFalse(quarterSchema.check(parse("0.125")))

        val halfSchema = compileSchema(parse("""{"type":"number","multipleOf":0.5}"""))
        assertFalse(halfSchema.check(parse("0.25")))

        // >18-digit dividend streaming modulo with small divisor mantissa (m < 10)
        val pointThreeSchema = compileSchema(parse("""{"type":"number","multipleOf":0.3}"""))
        assertTrue(pointThreeSchema.check(parse("300000000000000000.9"))) // 3000000000000000009 = 3 * 1000000000000000003
        assertFalse(pointThreeSchema.check(parse("300000000000000000.8")))
        assertFalse(pointThreeSchema.check(parse("-9223372036854775808"))) // Long.MIN_VALUE % 3 != 0
        assertTrue(pointThreeSchema.check(parse("-9223372036854775806"))) // divisible by 3

        val pointTwoSchema = compileSchema(parse("""{"type":"number","multipleOf":0.2}"""))
        assertTrue(pointTwoSchema.check(parse("100000000000000000.8")))

        // >18-digit exact decimal divisor fallback (exercises base-10^9 bigMantissa division)
        val ultraFine = compileSchema(parse("""{"type":"number","multipleOf":0.0000000000000000001}"""))
        assertTrue(ultraFine.check(parse("0.0000000000000000005")))
        assertFalse(ultraFine.check(parse("0.00000000000000000005")))

        val bigMantissaSchema = compileSchema(parse("""{"type":"number","multipleOf":1.0000000000000000001}"""))
        assertTrue(bigMantissaSchema.check(parse("2.0000000000000000002")))
        assertFalse(bigMantissaSchema.check(parse("2.0000000000000000003")))
    }

    @Test
    fun partitionedMixedEnumAndUniqueItemsFastPathsMatchSemantics() {
        val mixedEnum = compileSchema(
            parse("""{"enum":["auto","none",null,true,0,1,42,9007199254740994,{"k":1}]}"""),
        )
        assertTrue(mixedEnum.check(JsonPrimitive("auto")))
        assertTrue(mixedEnum.check(JsonNull))
        assertTrue(mixedEnum.check(JsonPrimitive(true)))
        assertFalse(mixedEnum.check(JsonPrimitive(false)))
        assertTrue(mixedEnum.check(JsonPrimitive(0)))
        assertTrue(mixedEnum.check(parse("-0.0")))
        assertTrue(mixedEnum.check(parse("9007199254740994.0")))
        assertFalse(mixedEnum.check(parse("9007199254740993")))
        assertTrue(mixedEnum.check(buildJsonObject { put("k", 1) }))
        assertFalse(mixedEnum.check(buildJsonObject { put("k", 2) }))

        // Coercion through partitioned mixed enum
        val coercingEnum = compileSchema(
            parse("""{"enum":["auto","none",null,true,0,1,42,9007199254740994,{"k":1}]}"""),
            CompileOptions(coerce = true),
        )
        val coerced = coercingEnum.parse(JsonPrimitive("42"))
        assertTrue(coerced is ParseResult.Ok)
        assertEquals(JsonPrimitive(42L), coerced.value)

        // Partitioned enum (>=4 items) with float-integral member must match unpartitioned coercion semantics
        val floatIntegralEnum = compileSchema(parse("""{"enum":[10,20,30,1.0]}"""), CompileOptions(coerce = true))
        val unpartitionedFloatEnum = compileSchema(parse("""{"enum":[10,20,1.0]}"""), CompileOptions(coerce = true))
        assertTrue(unpartitionedFloatEnum.parse(JsonPrimitive("1.5")) is ParseResult.Err)
        assertTrue(floatIntegralEnum.parse(JsonPrimitive("1.5")) is ParseResult.Err)

        // uniqueItems homogeneous string & integer fast paths
        val uniqueArr = compileSchema(parse("""{"type":"array","uniqueItems":true}"""))
        val bigUniqueStrings = JsonArray((0 until 100).map { JsonPrimitive("s-$it") })
        val bigDupStrings = JsonArray((0 until 100).map { JsonPrimitive(if (it == 99) "s-0" else "s-$it") })
        assertTrue(uniqueArr.check(bigUniqueStrings))
        assertFalse(uniqueArr.check(bigDupStrings))

        val bigUniqueInts = JsonArray((0 until 100).map { JsonPrimitive(it) })
        val bigDupInts = JsonArray((0 until 100).map { JsonPrimitive(if (it == 99) 5 else it) })
        assertTrue(uniqueArr.check(bigUniqueInts))
        assertFalse(uniqueArr.check(bigDupInts))
    }
}
