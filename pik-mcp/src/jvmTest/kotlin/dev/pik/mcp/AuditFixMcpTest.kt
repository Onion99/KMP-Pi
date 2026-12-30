package dev.pik.mcp

import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.oauth.UnauthorizedContext
import dev.pik.mcp.transport.JvmStdioTransport
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuditFixMcpTest {

    @Test
    fun streamableHttpTransportCloseCallsAuthProviderSettled() = runBlocking {
        val settledCount = AtomicInteger(0)
        val authProvider = object : McpAuthProvider {
            override suspend fun token(): String? = null
            override suspend fun onUnauthorized(context: UnauthorizedContext) = Unit
            override suspend fun settled() {
                settledCount.incrementAndGet()
            }
        }
        val mockClient = HttpClient(MockEngine { respond("", HttpStatusCode.OK) })
        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "http://127.0.0.1:1/mcp",
                httpClient = mockClient,
                authProvider = authProvider,
            ),
        )
        transport.close()
        mockClient.close()
        assertEquals(1, settledCount.get(), "StreamableHttpTransport.close() must invoke authProvider.settled()")
    }

    @Test
    fun jvmStdioTransportConcurrentStartAndCloseLeavesNoOrphanProcess() = runBlocking(Dispatchers.IO) {
        val javaExe = File(System.getProperty("java.home"), "bin/java").let { base ->
            if (File(base.path + ".exe").exists()) base.path + ".exe" else base.path
        }
        val beforePids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()

        repeat(4) { iter ->
            val transport = JvmStdioTransport(
                StdioTransportOptions(
                    command = javaExe,
                    args = listOf("-version"),
                    closeTimeoutMs = 500L,
                ),
            )
            val startJob = async { runCatching { transport.start() } }
            if (iter % 2 == 1) delay(1L)
            withTimeout(5_000L) {
                transport.close()
                startJob.await()
            }
        }

        // Wait briefly for OS process table cleanup
        delay(200L)
        val leaked = ProcessHandle.current().descendants()
            .filter { it.isAlive && it.pid() !in beforePids }
            .toList()
        assertTrue(leaked.isEmpty(), "Concurrent start()/close() leaked orphan processes: ${leaked.map { it.pid() }}")
    }
}
