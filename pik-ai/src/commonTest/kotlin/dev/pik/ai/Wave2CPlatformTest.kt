package dev.pik.ai

import dev.pik.ai.auth.startOAuthCallbackServer
import dev.pik.ai.util.createDefaultHttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave2CPlatformTest {

    @Test
    fun oauthLoopbackServerBindsEphemeralPortAndCompletesRealHttpCallback() = runTest {
        withContext(Dispatchers.Default) {
            val handle = startOAuthCallbackServer(
                providerName = "Wave2CTest",
                host = "127.0.0.1",
                port = 0,
                path = "/callback",
                expectedState = "state-2c-ok",
            )
            assertNotNull(handle, "startOAuthCallbackServer must succeed on JVM, Android, JS Node, and Native")
            val client = createDefaultHttpClient()
            try {
                // Verify real bound ephemeral port (specifically catches JS async port=0 bind race)
                val portMatch = Regex("^http://127\\.0\\.0\\.1:(\\d+)/callback$").matchEntire(handle.redirectUri)
                assertNotNull(portMatch, "Unexpected redirectUri: ${handle.redirectUri}")
                val boundPort = portMatch.groupValues[1].toInt()
                assertTrue(boundPort in 1..65535, "Expected real ephemeral port > 0, got $boundPort")

                val callbackDeferred = async { withTimeout(10_000L) { handle.awaitCallback() } }

                // State mismatch must receive 400 and NOT complete the valid login flow
                val badResp = client.get("${handle.redirectUri}?code=wrong&state=bad-state")
                assertEquals(400, badResp.status.value)

                // Valid callback must receive 200 and resolve awaitCallback()
                val okResp = client.get("${handle.redirectUri}?code=abc-2c&state=state-2c-ok")
                assertEquals(200, okResp.status.value)
                assertTrue("Wave2CTest" in okResp.bodyAsText())

                val params = callbackDeferred.await()
                assertEquals("abc-2c", params["code"])
                assertEquals("state-2c-ok", params["state"])
            } finally {
                client.close()
                handle.close()
            }
        }
    }

    @Test
    fun oauthLoopbackServerRejectsNonLoopbackHost() = runTest {
        withContext(Dispatchers.Default) {
            assertFailsWith<IllegalArgumentException> {
                startOAuthCallbackServer(
                    providerName = "Wave2CTest",
                    host = "0.0.0.0",
                    port = 0,
                    path = "/callback",
                    expectedState = "st",
                )
            }
        }
    }
}
