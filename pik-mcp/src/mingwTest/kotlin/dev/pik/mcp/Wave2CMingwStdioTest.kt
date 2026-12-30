package dev.pik.mcp

import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.transport.MingwStdioTransport
import dev.pik.mcp.transport.NativeUtf8StreamDecoder
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.buildWin32StdioCommandLine
import dev.pik.mcp.transport.createStdioTransport
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
                    "\$tag=\$env:PIK_MINGW_W2C;" +
                    "Write-Output ('{\"jsonrpc\":\"2.0\",\"id\":42,\"result\":{\"tag\":\"' + \$tag + '\",\"msg\":\"你好MinGW\"}}')"

            val transport = createStdioTransport(
                StdioTransportOptions(
                    command = "powershell.exe",
                    args = listOf("-NoProfile", "-NonInteractive", "-Command", psCommand),
                    env = mapOf("PIK_MINGW_W2C" to "win32-pipe-ok"),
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
            val base = "$tempDir\\pik_mcp_b2_shim_test"
            val shimPath = base
            val cmdPath = "$base.cmd"
            val markerPath = "$tempDir\\pik_mcp_b2_pwned.txt"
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

    @Test
    fun mingwStdioReleasesAllHandlesOnNaturalChildExit() = runTest {
        withContext(Dispatchers.Default) {
            val transport = MingwStdioTransport(
                StdioTransportOptions(
                    command = "powershell.exe",
                    args = listOf(
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        "Write-Output '{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}'",
                    ),
                ),
            )
            val gotMsg = CompletableDeferred<Unit>()
            val gotClose = CompletableDeferred<Unit>()
            transport.onMessage { gotMsg.complete(Unit) }
            transport.onClose { gotClose.complete(Unit) }

            transport.start()
            withTimeout(10_000L) {
                gotMsg.await()
                gotClose.await()
            }
            // Allow readerJob finally to finish releasing all 6 Win32 handles + scope without explicit close()
            withTimeout(2_000L) {
                while (transport.hasOpenResources()) delay(20L)
            }
            assertTrue(!transport.hasOpenResources(), "Natural child exit leaked Win32 HANDLEs or scope!")
        }
    }

    @Test
    fun mingwStdioCloseUnblocksBlockedWriteFileWithoutDeadlockOrLeak() = runTest {
        withContext(Dispatchers.Default) {
            val transport = MingwStdioTransport(
                StdioTransportOptions(
                    command = "powershell.exe",
                    args = listOf(
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        "Write-Output '{\"jsonrpc\":\"2.0\",\"method\":\"ready\"}'; Start-Sleep -Seconds 30",
                    ),
                    closeTimeoutMs = 500L,
                ),
            )
            val ready = CompletableDeferred<Unit>()
            transport.onMessage { ready.complete(Unit) }

            transport.start()
            try {
                withTimeout(15_000L) { ready.await() }
                val bigPayload = "x".repeat(64 * 1024)
                val writerJob = launch(Dispatchers.Default) {
                    try {
                        for (i in 1..32) {
                            transport.send(
                                JsonRpcRequest(
                                    id = JsonRpcId.NumberId(i.toLong()),
                                    method = "flood",
                                    params = buildJsonObject { put("data", bigPayload) },
                                ),
                            )
                        }
                    } catch (_: Throwable) {
                        // Expected once close() terminates child and breaks pipe
                    }
                }
                delay(350L)
                withTimeout(5_000L) {
                    transport.close()
                    writerJob.join()
                }
                assertTrue(!transport.hasOpenResources(), "close() leaked Win32 handles or scope!")
            } finally {
                runCatching { withTimeout(3_000L) { transport.close() } }
            }
        }
    }

    @Test
    fun mingwStdioParallelStartDoesNotLeakPipeHandlesAcrossChildren() = runTest {
        withContext(Dispatchers.Default) {
            val transports = (1..4).map { idx ->
                MingwStdioTransport(
                    StdioTransportOptions(
                        command = "cmd.exe",
                        args = listOf("/d", "/c", "set /p _l= & echo {\"jsonrpc\":\"2.0\",\"id\":$idx,\"result\":{\"ok\":true}}"),
                    ),
                )
            }
            val closedSignals = transports.map { t ->
                val d = CompletableDeferred<Unit>()
                t.onClose { d.complete(Unit) }
                d
            }
            try {
                val startJobs = transports.map { t -> async(Dispatchers.Default) { t.start() } }
                startJobs.forEach { it.await() }

                // Send to transport[0] so child[0] exits while children 1..3 remain alive.
                // If child 1..3 inherited child[0]'s stdout write handle, closedSignals[0] would hang forever!
                transports[0].send(JsonRpcRequest(id = JsonRpcId.NumberId(1), method = "ping"))
                withTimeout(5_000L) { closedSignals[0].await() }
            } finally {
                for (t in transports) {
                    runCatching { withTimeout(3_000L) { t.close() } }
                }
            }
        }
    }
}
