package dev.pi.mcp

import dev.pi.mcp.protocol.JsonRpcId
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.transport.NativeUtf8StreamDecoder
import dev.pi.mcp.transport.StdioTransportOptions
import dev.pi.mcp.transport.createStdioTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class Wave2CMingwStdioTest {

    @Test
    fun nativeUtf8StreamDecoderHandlesByteByByteSplitCjkAndEmoji() {
        val original = "你好世界🚀KMP-Native-中文测试"
        val raw = original.encodeToByteArray()
        val decoder = NativeUtf8StreamDecoder()
        val out = StringBuilder()
        val single = ByteArray(1)
        for (b in raw) {
            single[0] = b
            out.append(decoder.decode(single, 1))
        }
        out.append(decoder.flush())
        assertEquals(original, out.toString())
    }

    @Test
    fun mingwStdioTransportRoundTripsJsonRpcWithCustomUnicodeEnv() = runTest {
        withContext(Dispatchers.Default) {
            val psCommand =
                "[Console]::InputEncoding=[Text.UTF8Encoding]::new(\$false);" +
                    "[Console]::OutputEncoding=[Text.UTF8Encoding]::new(\$false);" +
                    "\$null=[Console]::In.ReadLine();" +
                    "\$tag=\$env:PI_MINGW_W2C;" +
                    "Write-Output ('{\"jsonrpc\":\"2.0\",\"id\":42,\"result\":{\"tag\":\"' + \$tag + '\",\"msg\":\"你好MinGW\"}}')"

            val transport = createStdioTransport(
                StdioTransportOptions(
                    command = "powershell.exe",
                    args = listOf("-NoProfile", "-NonInteractive", "-Command", psCommand),
                    env = mapOf("PI_MINGW_W2C" to "win32-pipe-ok"),
                ),
            )
            val received = CompletableDeferred<JsonRpcSuccessResponse>()
            transport.onMessage { msg ->
                if (msg is JsonRpcSuccessResponse) received.complete(msg)
            }

            try {
                transport.start()
                transport.send(JsonRpcRequest(id = JsonRpcId.NumberId(42), method = "ping"))

                val resp = withTimeout(15_000L) { received.await() }
                assertEquals(JsonRpcId.NumberId(42), resp.id)
                val obj = assertIs<kotlinx.serialization.json.JsonObject>(resp.result).jsonObject
                assertEquals("win32-pipe-ok", obj["tag"]?.jsonPrimitive?.content)
                assertEquals("你好MinGW", obj["msg"]?.jsonPrimitive?.content)
            } finally {
                transport.close()
            }
        }
    }
}
