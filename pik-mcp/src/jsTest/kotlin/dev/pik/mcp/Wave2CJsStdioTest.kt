package dev.pik.mcp

import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.createStdioTransport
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
                    result: { greeting: '你好世界🚀KMP', envTag: process.env.PIK_W2C_TAG || '' }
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
                    env = mapOf("PIK_W2C_TAG" to "js-ok"),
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

    @Test
    fun jsStdioTransportWindowsBatchSafeQuotingAndInjectionRejection() = runTest {
        val isWin = js("process.platform === 'win32'") as Boolean
        if (!isWin) return@runTest
        withContext(Dispatchers.Default) {
            val fs = js("require('fs')")
            val os = js("require('os')")
            val path = js("require('path')")
            val tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "pik-mcp-bat-")) as String
            val cmdFile = path.join(tmpDir, "echo-mcp.cmd") as String
            val nodeExe = js("process.execPath").toString()
            val helperJs = path.join(tmpDir, "server.js") as String
            fs.writeFileSync(
                helperJs,
                """
                const readline = require('readline');
                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', () => {
                  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: 1, result: { argv: process.argv.slice(2) } }) + '\n');
                  process.exit(0);
                });
                """.trimIndent(),
                "utf8",
            )
            fs.writeFileSync(cmdFile, "@echo off\r\n\"$nodeExe\" \"$helperJs\" %*\r\n", "utf8")

            try {
                // 1. Safe metacharacters (spaces, &, parentheses) pass verbatim via windowsVerbatimArguments=true
                val tOk = createStdioTransport(
                    StdioTransportOptions(
                        command = cmdFile,
                        args = listOf("hello world", "a&b"),
                    ),
                )
                val got = CompletableDeferred<JsonRpcSuccessResponse>()
                tOk.onMessage { msg -> if (msg is JsonRpcSuccessResponse) got.complete(msg) }
                try {
                    tOk.start()
                    tOk.send(JsonRpcRequest(id = JsonRpcId.NumberId(1), method = "ping"))
                    val resp = withTimeout(10_000L) { got.await() }
                    val argv = resp.result.jsonObject["argv"].toString()
                    kotlin.test.assertTrue("hello world" in argv && "a&b" in argv, "Expected verbatim args, got: $argv")
                } finally {
                    tOk.close()
                }

                // 2. Unsafe batch chars (", %, \n) must be rejected before spawning cmd.exe (CVE-2024-27980)
                for (bad in listOf("bad\"arg", "%COMSPEC%", "line1\nline2")) {
                    val tBad = createStdioTransport(StdioTransportOptions(command = cmdFile, args = listOf(bad)))
                    kotlin.test.assertFailsWith<IllegalArgumentException> {
                        tBad.start()
                    }
                    tBad.close()
                }
            } finally {
                runCatching { fs.rmSync(tmpDir, js("({ recursive: true, force: true })")) }
            }
        }
    }
}
