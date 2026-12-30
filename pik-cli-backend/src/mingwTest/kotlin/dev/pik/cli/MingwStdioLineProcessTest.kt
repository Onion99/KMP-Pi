package dev.pik.cli

import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.process.buildMingwCliCommandLine
import dev.pik.cli.process.clearMingwResolveCaches
import dev.pik.cli.process.cliCurrentWorkingDir
import dev.pik.cli.process.cliFileFingerprint
import dev.pik.cli.process.cliPathEnvFingerprint
import dev.pik.cli.process.createPrivateTempFile
import dev.pik.cli.process.deleteTempFileQuietly
import dev.pik.cli.process.flushCliDebugLogs
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.readCliCacheText
import dev.pik.cli.process.resolveCliExecutable
import dev.pik.cli.process.runCliCommandCapture
import dev.pik.cli.process.spawnStdioLineProcess
import dev.pik.cli.process.unwrapMingwNpmCmdShim
import dev.pik.cli.process.writeCliCacheText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MingwStdioLineProcessTest {

    @Test
    fun mingwSupportsCliProcessesAndResolvesSystemBinariesAndMetadata() {
        assertTrue(isCliProcessSupported(), "mingwX64 must enable native CLI subprocesses")
        clearMingwResolveCaches()
        val cmdExe = resolveCliExecutable("cmd")
        assertNotNull(cmdExe, "cmd.exe must resolve on Windows PATH")
        assertTrue(cmdExe.endsWith(".exe", ignoreCase = true))
        assertNotNull(cliFileFingerprint(cmdExe), "File fingerprint must succeed for cmd.exe")
        assertTrue(cliPathEnvFingerprint().isNotBlank())
        assertTrue(cliCurrentWorkingDir().isNotBlank())

        // Non-shim .cmd quoting must reject CVE-2024-27980 injection chars
        assertFailsWith<IllegalArgumentException> {
            buildMingwCliCommandLine("C:\\fake\\tool.cmd", listOf("bad\"arg"), null)
        }
        assertFailsWith<IllegalArgumentException> {
            buildMingwCliCommandLine("C:\\fake\\tool.cmd", listOf("%COMSPEC%"), null)
        }
    }

    @Test
    fun mingwAtomicCacheTempFileAndBufferedDebugLogWorkEndToEnd() {
        val tempFile = createPrivateTempFile("pik-mingw-test-", ".txt", "hello-mingw".encodeToByteArray())
        try {
            assertEquals("hello-mingw", readCliCacheText(tempFile))
            assertNotNull(cliFileFingerprint(tempFile))
            writeCliCacheText(tempFile, "updated-atomically")
            assertEquals("updated-atomically", readCliCacheText(tempFile))

            val logPath = "$tempFile.debug.log"
            try {
                for (i in 0 until 200) {
                    appendDebugLogLine(logPath, "entry-$i")
                }
                flushCliDebugLogs()
                val text = readCliCacheText(logPath)
                assertNotNull(text)
                val lines = text.trim().split('\n')
                assertEquals(200, lines.size)
                assertEquals("entry-0", lines.first())
                assertEquals("entry-199", lines.last())
            } finally {
                deleteTempFileQuietly(logPath)
            }
        } finally {
            deleteTempFileQuietly(tempFile)
            assertNull(cliFileFingerprint(tempFile))
        }
    }

    @Test
    fun mingwSpawnsRealProcessWithBackpressureCaptureAndJobObjectCleanup() = runTest {
        withContext(Dispatchers.Default) {
            // 1. One-shot command capture
            val cap = runCliCommandCapture(
                command = "cmd.exe",
                args = listOf("/d", "/c", "echo", "native-win32-ok"),
                timeoutMs = 5_000L,
            )
            assertEquals(0, cap.exitCode)
            assertFalse(cap.timedOut)
            assertTrue("native-win32-ok" in cap.stdout)

            // 2. If node is available on PATH, verify 2,000-line backpressure + bidirectional echo + stubborn child kill + npm .cmd unwrap
            val nodeExe = resolveCliExecutable("node")
            if (nodeExe != null) {
                val proc = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = nodeExe,
                        args = listOf("-e", "for (let i = 0; i < 2000; i++) process.stdout.write('{\"seq\":' + i + '}\\n');"),
                    ),
                )
                val lines = ArrayList<String>(2000)
                while (true) {
                    val ln = proc.readLine() ?: break
                    lines.add(ln)
                }
                assertEquals(2000, lines.size)
                assertEquals("{\"seq\":0}", lines.first())
                assertEquals("{\"seq\":1999}", lines.last())
                assertEquals(0, proc.exitCode.await())
                proc.close()

                // Bidirectional stdin -> stdout echo + UTF-8 CJK/emoji
                val echo = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = nodeExe,
                        args = listOf(
                            "-e",
                            "const rl=require('readline').createInterface({input:process.stdin});rl.on('line',l=>process.stdout.write('ECHO:'+l+'\\n'));",
                        ),
                    ),
                )
                echo.writeLine("你好世界🚀native")
                assertEquals("ECHO:你好世界🚀native", echo.readLine())
                echo.close(graceMs = 200L, destroyGraceMs = 1_000L)
                assertFalse(echo.isAlive)

                // Stubborn process terminated via JobObject
                val sleeper = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = nodeExe,
                        args = listOf("-e", "console.log('ready'); setInterval(() => {}, 10000);"),
                    ),
                )
                assertEquals("ready", sleeper.readLine())
                sleeper.close(graceMs = 50L, destroyGraceMs = 1_000L)
                assertFalse(sleeper.isAlive)

                // Real npm .cmd shim unwrap check (if codex.cmd is installed)
                val codexExe = resolveCliExecutable("codex")
                if (codexExe != null && codexExe.endsWith(".cmd", ignoreCase = true)) {
                    val unwrapped = unwrapMingwNpmCmdShim(codexExe)
                    assertNotNull(unwrapped, "Real npm codex.cmd must unwrap to node.exe + script")
                    assertTrue(unwrapped[0].endsWith("node.exe", ignoreCase = true))
                }

                // Oversized line fail-fast check on real Win32 pipe
                val overflowProc = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = nodeExe,
                        args = listOf("-e", "process.stdout.write('X'.repeat(80000) + '\\n');"),
                        maxLineBytes = 131_072,
                    ),
                )
                try {
                    var caught: Throwable? = null
                    try {
                        overflowProc.readLine()
                    } catch (t: Throwable) {
                        caught = t
                    }
                    assertTrue(caught is dev.pik.cli.process.CliLineOverflowException, "Expected CliLineOverflowException, got $caught")
                    assertFalse(overflowProc.isAlive)
                } finally {
                    overflowProc.close()
                }
            }
        }
    }
}
