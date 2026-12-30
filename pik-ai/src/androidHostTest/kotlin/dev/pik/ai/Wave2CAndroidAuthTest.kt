package dev.pik.ai

import dev.pik.ai.auth.startOAuthCallbackServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave2CAndroidAuthTest {

    @Test
    fun androidLoopbackHandlesSpeculativeIdlePreConnectWithoutBlockingRealCallback() = runTest {
        withContext(Dispatchers.IO) {
            val handle = startOAuthCallbackServer(
                providerName = "AndroidPreConnect",
                host = "127.0.0.1",
                port = 0,
                path = "/callback",
                expectedState = "and-st-1",
            )
            assertNotNull(handle)
            val port = Regex(":(\\d+)/").find(handle.redirectUri)!!.groupValues[1].toInt()
            val idleSocket = Socket("127.0.0.1", port)
            try {
                // Keep idleSocket open without sending any bytes (simulates Chrome speculative TCP pre-connect).
                val callbackDeferred = async { withTimeout(5_000L) { handle.awaitCallback() } }

                // Open a second socket delivering the actual OAuth callback; must succeed immediately.
                val startMs = System.currentTimeMillis()
                Socket("127.0.0.1", port).use { realSocket ->
                    realSocket.soTimeout = 3_000
                    val out = realSocket.getOutputStream()
                    out.write(
                        "GET /callback?code=and-ok&state=and-st-1 HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.flush()
                    val statusLine = BufferedReader(InputStreamReader(realSocket.getInputStream(), StandardCharsets.UTF_8)).readLine()
                    assertTrue(statusLine.orEmpty().contains("200"), "Expected HTTP 200, got: $statusLine")
                }

                val params = callbackDeferred.await()
                val elapsedMs = System.currentTimeMillis() - startMs
                assertEquals("and-ok", params["code"])
                assertEquals("and-st-1", params["state"])
                assertTrue(elapsedMs < 3_500L, "Callback should not be blocked by idle pre-connect (took ${elapsedMs}ms)")
            } finally {
                runCatching { idleSocket.close() }
                handle.close()
            }
        }
    }
}
