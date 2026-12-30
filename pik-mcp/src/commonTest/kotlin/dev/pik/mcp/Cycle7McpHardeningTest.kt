package dev.pik.mcp

import dev.pik.ai.model.PikAiJson
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.JsonRpcErrorResponse
import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.McpError
import dev.pik.mcp.protocol.parseJsonRpcMessage
import dev.pik.mcp.transport.JsonRpcLineReader
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Cycle7McpHardeningTest {

    @Test
    fun fastJsonRpcParserMatchesPikAiJsonEqualityHashCodeAndOrderAcrossAllObjectSizes() {
        val payloads = listOf(
            // 1-key & 2-key nested objects (SingleJsonObjectMap / TwoJsonObjectMap)
            """{"jsonrpc":"2.0","id":42,"result":{"content":[{"type":"text","text":"hello\n\"世界\"\u0041"}]}}""",
            // 0-key, 3-key, 8-key (CompactJsonObjectMap), and 10-key (>8 LinkedHashMap overflow)
            """{"jsonrpc":"2.0","id":"req-1","method":"tools/call","params":{"empty":{},"arr":[],"three":{"a":1,"b":true,"c":null},"ten":{"k0":0,"k1":1,"k2":2,"k3":3,"k4":4,"k5":5,"k6":6,"k7":7,"k8":8,"k9":9}}}""",
            // Notification without id, negative / large / float / scientific numbers
            """{"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1.5,"total":1e3,"neg":-9007199254740991,"zero":0}}""",
            // Error response with data
            """{"jsonrpc":"2.0","id":-7,"error":{"code":-32602,"message":"Bad params","data":{"field":"path"}}}""",
            // Duplicate nested key (last key wins, matching RFC-8259 / kotlinx.serialization)
            """{"jsonrpc":"2.0","id":9,"result":{"dup":"first","dup":"second","other":1}}""",
            // Duplicate key in 2-key collapse back to 1 key
            """{"jsonrpc":"2.0","id":10,"result":{"x":1,"x":2}}""",
            // Null id on notification
            """{"jsonrpc":"2.0","id":null,"method":"ping"}""",
            // Unknown top-level fields tolerated
            """{"jsonrpc":"2.0","id":11,"extra":[1,2,3],"result":"ok"}""",
        )

        for (raw in payloads) {
            val fast = parseJsonRpcMessage(raw)
            val reference = parseJsonRpcMessage(PikAiJson.parseToJsonElement(raw))
            assertEquals(reference, fast, "Parsed message mismatch for: $raw")
            assertEquals(reference.hashCode(), fast.hashCode(), "hashCode mismatch for: $raw")

            if (fast is JsonRpcSuccessResponse && reference is JsonRpcSuccessResponse &&
                fast.result is JsonObject && reference.result is JsonObject
            ) {
                val fastObj = fast.result
                val refObj = reference.result
                assertEquals(refObj.keys.toList(), fastObj.keys.toList(), "Key order mismatch for: $raw")
                assertEquals(refObj.entries.toList(), fastObj.entries.toList(), "Entries mismatch for: $raw")
            }
        }
    }

    @Test
    fun fastJsonRpcParserRejectsMalformedAndInvalidEnvelopeInputsCleanly() {
        val parseErrors = listOf(
            "",
            "{",
            """{"jsonrpc":"2.0","id":1,"result":[1,]}""",
            """{"jsonrpc":"2.0","id":1,"result":"unterminated""",
            """{"jsonrpc":"2.0","id":1,"result":"\x20"}""",
            """{"jsonrpc":"2.0","id":1,"result":"ok"} trailing""",
        )
        for (bad in parseErrors) {
            val err = assertFailsWith<McpError>("Expected PARSE_ERROR for $bad") {
                parseJsonRpcMessage(bad)
            }
            assertEquals(JsonRpcErrorCodes.PARSE_ERROR, err.code, "Wrong error code for $bad")
        }

        // Lenient fallbacks stay 100% consistent with PikAiJson (isLenient = true)
        for (lenient in listOf(
            """{"jsonrpc":"2.0","id":1,"result":01}""",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"raw\nnewline\"}",
        )) {
            assertEquals(parseJsonRpcMessage(PikAiJson.parseToJsonElement(lenient)), parseJsonRpcMessage(lenient))
        }

        val invalidRequests = listOf(
            """{"jsonrpc":"1.0","id":1,"result":"ok"}""",
            """{"jsonrpc":{},"id":1,"result":"ok"}""",
            """{"jsonrpc":2.0,"id":1,"result":"ok"}""",
            """{"jsonrpc":"2.0","method":[]}""",
            """{"jsonrpc":"2.0","method":123}""",
            """{"jsonrpc":"2.0","id":1,"result":"ok","error":{"code":-1,"message":"both"}}""",
            """{"jsonrpc":"2.0","id":1,"error":"not-an-object"}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":{},"message":"bad"}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":"-32600","message":"bad"}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32600,"message":[]}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32600,"message":123}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32600}}""",
            """{"jsonrpc":"2.0","id":1}""",
            """{"jsonrpc":"2.0","result":"missing-id"}""",
            """{"jsonrpc":"2.0","id":1.5,"result":"float-id"}""",
            """{"jsonrpc":"2.0","id":9223372036854775808,"result":"overflow-pos"}""",
            """{"jsonrpc":"2.0","id":-9223372036854775809,"result":"overflow-neg"}""",
        )
        for (bad in invalidRequests) {
            val err = assertFailsWith<McpError>("Expected INVALID_REQUEST for $bad") {
                parseJsonRpcMessage(bad)
            }
            assertEquals(JsonRpcErrorCodes.INVALID_REQUEST, err.code, "Wrong error code for $bad")
        }
    }

    @Test
    fun fastJsonRpcParserHandlesBoundaryLongIdsSurrogatesDeepNestingAndCompactMapContract() {
        val boundaryPayloads = listOf(
            """{"jsonrpc":"2.0","id":9223372036854775807,"result":"max"}""",
            """{"jsonrpc":"2.0","id":-9223372036854775808,"result":"min"}""",
            """{"jsonrpc":"2.0","id":-0,"result":-0}""",
            """{"jsonrpc":"2.0","id":0,"result":{"surrogatePair":"\uD83D\uDE80","loneHigh":"\uD800","loneLow":"\uDC00"}}""",
            // Duplicate keys across 1, 2, 3..8, and >8 object sizes
            """{"jsonrpc":"2.0","id":5,"result":{"k0":0,"k1":1,"k2":2,"k3":3,"k4":4,"k5":5,"k6":6,"k7":7,"k0":99}}""",
            """{"jsonrpc":"2.0","id":6,"result":{"a":1,"a":2,"a":3}}""",
            // Deep nesting > 64 (falls back cleanly to PikAiJson)
            """{"jsonrpc":"2.0","id":7,"result":${"[".repeat(70)}1${"]".repeat(70)}}""",
            // Escaped top-level key (falls back cleanly)
            """{"jsonrpc":"2.0","\u0069d":8,"result":"escaped-key"}""",
        )
        for (raw in boundaryPayloads) {
            val fast = parseJsonRpcMessage(raw)
            val reference = parseJsonRpcMessage(PikAiJson.parseToJsonElement(raw))
            assertEquals(reference, fast, "Mismatch for: $raw")
            assertEquals(reference.hashCode(), fast.hashCode(), "hashCode mismatch for: $raw")
        }

        // Verify Map contract (containsKey, containsValue, isEmpty, keys, values, entries, equals, hashCode)
        // on 1-key (SingleJsonObjectMap), 2-key (TwoJsonObjectMap), and 5-key (CompactJsonObjectMap)
        for (raw in listOf(
            """{"jsonrpc":"2.0","id":1,"result":{"only":"v0"}}""",
            """{"jsonrpc":"2.0","id":2,"result":{"k0":"v0","k1":42}}""",
            """{"jsonrpc":"2.0","id":3,"result":{"a":1,"b":2,"c":3,"d":4,"e":5}}""",
        )) {
            val fastObj = (parseJsonRpcMessage(raw) as JsonRpcSuccessResponse).result.jsonObject
            val refObj = (parseJsonRpcMessage(PikAiJson.parseToJsonElement(raw)) as JsonRpcSuccessResponse).result.jsonObject
            assertEquals(refObj.size, fastObj.size)
            assertEquals(refObj.isEmpty(), fastObj.isEmpty())
            assertEquals(refObj, fastObj)
            assertEquals(fastObj, refObj)
            assertEquals(refObj.hashCode(), fastObj.hashCode())
            assertEquals(refObj.keys.toList(), fastObj.keys.toList())
            assertEquals(refObj.values.toList(), fastObj.values.toList())
            assertEquals(refObj.entries.toList(), fastObj.entries.toList())
            for ((k, v) in refObj) {
                assertTrue(fastObj.containsKey(k))
                assertTrue(fastObj.containsValue(v))
                assertEquals(v, fastObj[k])
            }
            assertTrue(!fastObj.containsKey("__missing__"))
            assertTrue(!fastObj.containsValue(kotlinx.serialization.json.JsonPrimitive("__missing__")))
            assertEquals(PikAiJson.encodeToString(JsonObject.serializer(), refObj), PikAiJson.encodeToString(JsonObject.serializer(), fastObj))
        }
    }

    @Test
    fun lineReaderZeroSubstringRangePathEnforcesUtf8ByteLimitAndSkipsBlankLines() {
        val messages = mutableListOf<JsonRpcMessage>()
        val errors = mutableListOf<Throwable>()
        val reader = JsonRpcLineReader(
            maxMessageBytes = 80,
            maxStderrBytes = 64,
            onMessage = { messages += it },
            onError = { errors += it },
        )

        val valid = """{"jsonrpc":"2.0","id":1,"result":"ok"}"""
        val oversizedCjk = """{"jsonrpc":"2.0","id":2,"result":"${"中".repeat(25)}"}""" // 25*3=75 + envelope > 80 bytes
        assertTrue(oversizedCjk.length < 80, "Char length < 80 while UTF-8 byte length > 80")
        assertTrue(oversizedCjk.encodeToByteArray().size > 80)

        reader.feedStdout("   \r\n$valid\r\n$oversizedCjk\n\n")
        reader.end()

        assertEquals(1, messages.size)
        val ok = assertIs<JsonRpcSuccessResponse>(messages.single())
        assertEquals(JsonRpcId.NumberId(1), ok.id)
        assertEquals(1, errors.size)
        val mcpErr = assertIs<McpError>(errors.single())
        assertEquals(JsonRpcErrorCodes.INVALID_REQUEST, mcpErr.code)
    }
}
