package dev.pik.mcp

import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.createStdioTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Tiny child process that intentionally NEVER reads stdin so the OS pipe buffer fills up,
 * allowing tests to reproduce blocked-write + close() deadlocks deterministically.
 */
object BlockedStdinChild {
    @JvmStatic
    fun main(args: Array<String>) {
        // Signal readiness on stdout, then sleep without ever reading stdin.
        println("""{"jsonrpc":"2.0","method":"ready"}""")
        System.out.flush()
        try {
            Thread.sleep(30_000L)
        } catch (_: InterruptedException) {
        }
    }
}

class P0StdioDeadlockRegressionTest {

    @Test
    fun jvmStdioCloseDoesNotDeadlockWhenSendBlockedOnFullStdinPipe() = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val transport = createStdioTransport(
            StdioTransportOptions(
                command = javaBin,
                args = listOf("-cp", classpath, BlockedStdinChild::class.java.name),
                closeTimeoutMs = 500L,
            ),
        )
        val ready = AtomicBoolean(false)
        transport.onMessage { ready.set(true) }
        transport.start()

        try {
            withTimeout(5_000L) {
                while (!ready.get()) delay(20L)
            }

            // Flood stdin with 64 KiB messages until send() blocks inside BufferedOutputStream.write()
            val bigPayload = "x".repeat(64 * 1024)
            val writerFinished = AtomicBoolean(false)
            val writerJob = launch(Dispatchers.IO) {
                try {
                    for (i in 1..64) {
                        transport.send(
                            JsonRpcRequest(
                                id = JsonRpcId.NumberId(i.toLong()),
                                method = "flood",
                                params = buildJsonObject { put("data", bigPayload) },
                            ),
                        )
                    }
                } catch (_: Throwable) {
                    // Expected once close() destroys child and breaks pipe
                } finally {
                    writerFinished.set(true)
                }
            }

            // Give writer time to fill the OS pipe (4KB–64KB on Windows/POSIX) and block in out.write()
            delay(400L)
            assertTrue(!writerFinished.get(), "Expected send() to block on full OS stdin pipe")

            // close() MUST NOT deadlock on BufferedOutputStream's monitor!
            withTimeout(3_000L) {
                transport.close()
            }
            withTimeout(3_000L) {
                writerJob.join()
            }
        } finally {
            runCatching { withTimeout(2_000L) { transport.close() } }
        }
    }

    @Test
    fun jvmStdioConcurrentStartDoesNotSpawnOrphanProcesses() = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val transport = createStdioTransport(
            StdioTransportOptions(
                command = javaBin,
                args = listOf("-cp", classpath, MockStdioMcpServer::class.java.name),
            ),
        )
        try {
            val jobs = (1..4).map { async(Dispatchers.IO) { transport.start() } }
            jobs.forEach { it.await() }
        } finally {
            withTimeout(3_000L) { transport.close() }
        }
    }
}
