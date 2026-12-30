package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.currentWorkingDir
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.isWindowsPlatform
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

    @Test
    fun jvmProcessExecutorSpillsLargeOutputToDiskWithBoundedTailMemory() = runBlocking {
        val fs = defaultFileSystem()
        val cmd = if (isWindowsPlatform()) {
            "for (\$i=1; \$i -le 3000; \$i++) { [Console]::WriteLine('line-' + \$i + '-0123456789abcdefghijklmnopqrstuvwxyz0123456789') }"
        } else {
            "i=1; while [ \$i -le 3000 ]; do echo \"line-\$i-0123456789abcdefghijklmnopqrstuvwxyz0123456789\"; i=\$((i+1)); done"
        }
        val res = defaultProcessExecutor().executeWithSpill(
            command = cmd,
            cwd = currentWorkingDir(),
            timeoutMs = 15_000L,
            maxTailBytes = 16 * 1024,
            createSpillFile = { fs.createTempFile("pik-spill-test-", ".log") },
        )
        assertEquals(0, res.exitCode)
        assertTrue(res.truncated, "Expected >16KB output to spill to disk")
        val spillPath = assertNotNull(res.fullOutputPath)
        try {
            assertTrue(res.totalBytes > 100_000L, "Expected >100KB total bytes, got ${res.totalBytes}")
            assertTrue(res.output.length < 40_000, "In-memory tail should remain bounded (got ${res.output.length} chars)")
            assertTrue("line-3000-" in res.output, "Tail buffer must retain final lines")
            val firstLineOnDisk = fs.readFirstLine(spillPath)
            assertTrue(firstLineOnDisk?.startsWith("line-1-") == true, "Spill file must begin with line-1, got: $firstLineOnDisk")
            assertTrue(fs.fileSize(spillPath) == res.totalBytes)
        } finally {
            runCatching { Files.deleteIfExists(java.nio.file.Paths.get(spillPath)) }
        }
    }

    @Test
    fun realDiskReadGrepAndFindStreamAndSearchCleanly() = runBlocking {
        val tmpDir = Files.createTempDirectory("pik-p1-disk-test")
        try {
            val fs = defaultFileSystem()
            val bigFile = tmpDir.resolve("large.log")
            // Write ~8MB file (~100,000 lines)
            Files.newBufferedWriter(bigFile).use { w ->
                for (i in 1..100_000) {
                    w.write("entry-")
                    w.write(i.toString())
                    w.write("-0123456789abcdefghijklmnopqrstuvwxyz01234567890123456789\n")
                }
            }
            val needleFile = tmpDir.resolve("hello.kt")
            Files.writeString(needleFile, "package demo\nfun greet() = \"p1-fast-search-marker\"\n")

            // Streaming ReadTool head read on 8MB file
            val read = ReadTool(tmpDir.toString(), fs)
            val readRes = read.execute("r1", buildJsonObject { put("path", "large.log"); put("offset", 1); put("limit", 20) })
            val readTxt = (readRes.content.first() as TextContent).text
            assertTrue("entry-1-" in readTxt)
            assertTrue("entry-20-" in readTxt)
            assertTrue("Use offset=21 to continue." in readTxt)

            // GrepTool & FindTool on real OS disk (uses rg/fd if present, else parallel KMP fallback)
            val grep = GrepTool(tmpDir.toString(), fs)
            val grepRes = grep.execute("g1", buildJsonObject { put("pattern", "p1-fast-search-marker"); put("literal", true) })
            val grepTxt = (grepRes.content.first() as TextContent).text
            assertTrue("hello.kt:2:" in grepTxt, "Unexpected grep output:\n$grepTxt")

            val find = FindTool(tmpDir.toString(), fs)
            val findRes = find.execute("f1", buildJsonObject { put("pattern", "*.kt") })
            val findTxt = (findRes.content.first() as TextContent).text
            assertTrue("hello.kt" in findTxt, "Unexpected find output:\n$findTxt")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun readToolBoundedSingleLine20MbFileAndDeepOffsetPerformFastOnDisk() = runBlocking {
        val tmpDir = Files.createTempDirectory("pik-batch1-read-test")
        try {
            val fs = defaultFileSystem()
            val minified = tmpDir.resolve("huge_minified.js")
            val chunk = ByteArray(1024 * 1024) { 'a'.code.toByte() }
            Files.newOutputStream(minified).use { out ->
                repeat(20) { out.write(chunk) } // 20 MB single line (zero newlines)
            }
            val read = ReadTool(tmpDir.toString(), fs)
            val t0 = TimeSource.Monotonic.markNow()
            val res = read.execute("r-min", buildJsonObject { put("path", "huge_minified.js") })
            val elapsedMs = t0.elapsedNow().inWholeMilliseconds
            val txt = (res.content.first() as TextContent).text
            assertTrue("exceeds" in txt, "Expected single-line limit message, got: $txt")
            assertTrue(elapsedMs < 200L, "Bounded single-line read should stop at 64KB, took ${elapsedMs}ms")

            val deepFile = tmpDir.resolve("deep_100k.log")
            Files.newBufferedWriter(deepFile).use { w ->
                for (i in 1..100_000) {
                    w.write("row-$i-payload-0123456789\n")
                }
            }
            val deepRes = read.execute(
                "r-deep",
                buildJsonObject {
                    put("path", "deep_100k.log")
                    put("offset", 99_995)
                    put("limit", 10)
                },
            )
            val deepTxt = (deepRes.content.first() as TextContent).text
            assertTrue("row-99995-" in deepTxt && "row-100000-" in deepTxt, "Unexpected deep read output:\n$deepTxt")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun sessionManagerLruCacheDoesNotWipeAllEntriesPast512Sessions() {
        val tmpDir = Files.createTempDirectory("pik-batch1-lru-test")
        try {
            SessionManager.clearSessionInfoCacheForTesting()
            for (i in 1..520) {
                val f = tmpDir.resolve("sess-$i.jsonl")
                Files.writeString(
                    f,
                    """{"type":"session","version":3,"id":"s-$i","timestamp":"2026-12-17T00:00:00Z","cwd":"/repo"}""" + "\n",
                )
            }
            val list = SessionManager.list(tmpDir.toString())
            assertEquals(520, list.size)
            assertEquals(
                512,
                SessionManager.sessionInfoCacheSizeForTesting(),
                "LRU cache must evict oldest entries one-by-one and stay at capacity 512 instead of clearing all entries",
            )
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            tmpDir.toFile().deleteRecursively()
        }
    }
}
