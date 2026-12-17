package dev.pi.mcp

import dev.pi.mcp.protocol.JsonRpcId
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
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

class Wave2CJsStdioTest {

    @Test
    fun jsStdioTransportDecodesByteSplitMultiByteUtf8Cleanly() = runTest {
        withContext(Dispatchers.Default) {
            val nodeExe = js("process.execPath").toString()
            // Child reads one JSON-RPC line from stdin, then emits a response with CJK + 4-byte emoji
            // written 1 byte at a time so multi-byte UTF-8 code points are split across stdout data events.
            val script = """
                const readline = require('readline');
                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', () => {
                  const payload = Buffer.from(JSON.stringify({
                    jsonrpc: '2.0',
                    id: 7,
                    result: { greeting: '你好世界🚀KMP', envTag: process.env.PI_W2C_TAG || '' }
                  }) + '\n', 'utf8');
                  let i = 0;
                  function pump() {
                    if (i >= payload.length) { process.exit(0); return; }
                    process.stdout.write(payload.subarray(i, i + 1));
                    i++;
                    setImmediate(pump);
                  }
                  pump();
                });
            """.trimIndent()

            val transport = createStdioTransport(
                StdioTransportOptions(
                    command = nodeExe,
                    args = listOf("-e", script),
                    env = mapOf("PI_W2C_TAG" to "js-ok"),
                ),
            )
            val received = CompletableDeferred<JsonRpcSuccessResponse>()
            val closed = CompletableDeferred<Unit>()
            transport.onMessage { msg ->
                if (msg is JsonRpcSuccessResponse) received.complete(msg)
            }
            transport.onClose { closed.complete(Unit) }

            try {
                transport.start()
                transport.send(JsonRpcRequest(id = JsonRpcId.NumberId(7), method = "ping"))

                val resp = withTimeout(10_000L) { received.await() }
                assertEquals(JsonRpcId.NumberId(7), resp.id)
                val obj = assertIs<kotlinx.serialization.json.JsonObject>(resp.result).jsonObject
                assertEquals("你好世界🚀KMP", obj["greeting"]?.jsonPrimitive?.content)
                assertEquals("js-ok", obj["envTag"]?.jsonPrimitive?.content)
                withTimeout(5_000L) { closed.await() }
            } finally {
                transport.close()
            }
        }
    }
}
