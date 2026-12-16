package dev.pi.coding

import dev.pi.coding.platform.currentWorkingDir
import dev.pi.coding.platform.defaultProcessExecutor
import dev.pi.coding.platform.isWindowsPlatform
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class JvmProcessExecutorTest {

    @Test
    fun jvmProcessExecutorInterruptsBlockingSleepCommandPromptlyOnTimeout() = runBlocking {
        val cmd = if (isWindowsPlatform()) "Start-Sleep -Seconds 30" else "sleep 30"
        val start = TimeSource.Monotonic.markNow()
        val result = defaultProcessExecutor().execute(
            command = cmd,
            cwd = currentWorkingDir(),
            timeoutMs = 400L,
        )
        val elapsedMs = start.elapsedNow().inWholeMilliseconds

        assertTrue(result.timedOut, "Expected timedOut=true for blocking sleep command")
        assertNull(result.exitCode)
        assertTrue(elapsedMs < 10_000L, "Expected prompt timeout abort (<10s), got ${elapsedMs}ms")
    }

    @Test
    fun jvmProcessExecutorUnblocksPromptlyWhenCoroutineCancelled() = runBlocking {
        val cmd = if (isWindowsPlatform()) "Start-Sleep -Seconds 30" else "sleep 30"
        val start = TimeSource.Monotonic.markNow()
        val job = launch {
            defaultProcessExecutor().execute(
                command = cmd,
                cwd = currentWorkingDir(),
                timeoutMs = 30_000L,
            )
        }
        delay(300L)
        job.cancel()
        withTimeout(10_000L) {
            job.join()
        }
        val elapsedMs = start.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 10_000L, "Expected prompt cancellation (<10s), got ${elapsedMs}ms")
    }
}
