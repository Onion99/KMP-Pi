package dev.pi.mcp

import dev.pi.mcp.protocol.JsonRpcId
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.transport.NativeUtf8StreamDecoder
import dev.pi.mcp.transport.StdioTransportOptions
import dev.pi.mcp.transport.buildWin32StdioCommandLine
import dev.pi.mcp.transport.createStdioTransport
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.remove
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Wave2CMingwStdioTest {

    @Test
    fun win32BatchCommandLineBlocksCve202427980InjectionAndQuotesMetacharacters() {
        // Every argument to .cmd/.bat (including trailing-dot .cmd.) must be quoted inside cmd.exe /d /v:off /s /c "..."
        val cmdLine = buildWin32StdioCommandLine(
            command = "C:\\tools\\server.cmd",
            args = listOf("foo&calc.exe", "a|b", "path\\"),
        )
        assertEquals(
            "cmd.exe /d /v:off /s /c \"\"C:\\tools\\server.cmd\" \"foo&calc.exe\" \"a|b\" \"path\\\\\"\"",
            cmdLine,
        )

        // Trailing dot/space bypass (`server.cmd.`) must STILL take the hardened batch path
        val trailingDot = buildWin32StdioCommandLine("C:\\tools\\server.cmd.", listOf("x&y"))
        assertTrue(trailingDot.startsWith("cmd.exe /d /v:off /s /c \""))

        // Double quotes, percent expansion, CR/LF, and NUL must be rejected for .cmd/.bat
        for (badArg in listOf("a\"&calc", "%COMSPEC%", "line1\nline2", "line1\rline2", "nul\u0000byte")) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for batch arg: $badArg") {
                buildWin32StdioCommandLine("C:\\tools\\server.cmd", listOf(badArg))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            buildWin32StdioCommandLine("C:\\tools\\server.bat", listOf("ok%PATH%"))
        }
        // NUL rejected for direct .exe too
        assertFailsWith<IllegalArgumentException> {
            buildWin32StdioCommandLine("node.exe", listOf("bad\u0000arg"))
        }
    }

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

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun mingwStdioPrefersCmdOverExtensionlessShimAndExecutesCmdSafelyWithoutInjection() = runTest {
        withContext(Dispatchers.Default) {
            val tempDir = getenv("TEMP")?.toKString()?.trimEnd('\\', '/') ?: "C:\\Windows\\Temp"
            val base = "$tempDir\\pi_mcp_b2_shim_test"
            val shimPath = base
            val cmdPath = "$base.cmd"
            val markerPath = "$tempDir\\pi_mcp_b2_pwned.txt"
            val markerArgPath = markerPath.replace('\\', '/')
            remove(markerPath)

            // Create BOTH an extensionless POSIX shim and a .cmd batch wrapper (like npm's npx + npx.cmd)
            val fShim = fopen(shimPath, "wb")
            if (fShim != null) {
                fputs("#!/bin/sh\necho posix\n", fShim)
                fclose(fShim)
            }
            val fCmd = fopen(cmdPath, "wb")
            if (fCmd != null) {
                fputs("@echo off\r\nset /p _line=\r\necho {\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"arg\":\"%~1\"}}\r\n", fCmd)
                fclose(fCmd)
            }

            try {
                // 1. Extensionless path must resolve to `.cmd` rather than the POSIX bash shim
                val cmdLine = buildWin32StdioCommandLine(base, listOf("safe&echo pwned>$markerArgPath"))
                assertTrue(cmdLine.startsWith("cmd.exe /d /v:off /s /c \""), "Expected .cmd resolution, got: $cmdLine")
                assertTrue(cmdPath in cmdLine, "Expected $cmdPath in $cmdLine")

                // 2. Real execution via cmd.exe /d /v:off /s /c must NOT execute injected `&` or expand `!TEMP!`
                val testArg = "ok&echo pwned>$markerArgPath|!TEMP!"
                val transport = createStdioTransport(
                    StdioTransportOptions(
                        command = base,
                        args = listOf(testArg),
                    ),
                )
                val received = CompletableDeferred<JsonRpcSuccessResponse>()
                transport.onMessage { msg ->
                    if (msg is JsonRpcSuccessResponse) received.complete(msg)
                }
                try {
                    transport.start()
                    transport.send(JsonRpcRequest(id = JsonRpcId.NumberId(7), method = "ping"))
                    val resp = withTimeout(15_000L) { received.await() }
                    val argVal = assertIs<kotlinx.serialization.json.JsonObject>(resp.result).jsonObject["arg"]?.jsonPrimitive?.content
                    assertEquals(testArg, argVal)
                } finally {
                    transport.close()
                }
                val pwned = fopen(markerPath, "rb")
                if (pwned != null) fclose(pwned)
                assertTrue(pwned == null, "Command injection marker file must NOT have been created!")
            } finally {
                remove(shimPath)
                remove(cmdPath)
                remove(markerPath)
            }
        }
    }
}
