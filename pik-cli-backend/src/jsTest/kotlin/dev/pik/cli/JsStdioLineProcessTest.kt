package dev.pik.cli

import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.process.clearJsResolveCaches
import dev.pik.cli.process.flushCliDebugLogs
import dev.pik.cli.process.isCliProcessSupported
import dev.pik.cli.process.quoteWindowsCmdArgsSafe
import dev.pik.cli.process.readCliCacheText
import dev.pik.cli.process.resolveNodeLaunchCommand
import dev.pik.cli.process.runCliCommandCapture
import dev.pik.cli.process.spawnStdioLineProcess
import dev.pik.cli.process.unwrapWindowsNpmCmdShim
import dev.pik.cli.process.writeCliCacheText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JsStdioLineProcessTest {

    private fun requireNode(moduleName: String): dynamic {
        val req: dynamic = js("(typeof require === 'function') ? require : null")
        return if (req != null) req(moduleName) else null
    }

    private fun isWin(): Boolean =
        runCatching { js("process.platform").toString() == "win32" }.getOrDefault(false)

    @Test
    fun quoteWindowsCmdArgsSafeRejectsShellInjectionMetacharacters() {
        assertFailsWith<IllegalArgumentException> {
            quoteWindowsCmdArgsSafe("tool.cmd", listOf("hello\" & calc"))
        }
        assertFailsWith<IllegalArgumentException> {
            quoteWindowsCmdArgsSafe("tool.cmd", listOf("%COMSPEC%"))
        }
        assertFailsWith<IllegalArgumentException> {
            quoteWindowsCmdArgsSafe("tool.cmd", listOf("line1\nline2"))
        }
        val quoted = quoteWindowsCmdArgsSafe("C:\\bin\\tool.cmd", listOf("--flag", "C:\\path\\"))
        assertTrue(quoted.startsWith("\"\"") && quoted.endsWith("\"\""))
        assertTrue("C:\\path\\\\" in quoted)
    }

    @Test
    fun windowsNpmCmdShimUnwrapsDirectlyToNodeExecutableWithoutShell() {
        if (!isCliProcessSupported()) return
        val fs = requireNode("fs") ?: return
        val os = requireNode("os") ?: return
        val path = requireNode("path") ?: return
        val tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "pik-js-shim-")).toString()
        try {
            val jsDir = path.join(tmpDir, "node_modules", "demo", "bin").toString()
            fs.mkdirSync(jsDir, js("{ recursive: true }"))
            val scriptPath = path.join(jsDir, "demo.mjs").toString()
            fs.writeFileSync(scriptPath, "console.log('ok');\n", "utf8")
            val cmdPath = path.join(tmpDir, "demo.cmd").toString()
            fs.writeFileSync(
                cmdPath,
                """
                @ECHO off
                "%_prog%"  "%dp0%\node_modules\demo\bin\demo.mjs" %*
                """.trimIndent(),
                "utf8",
            )
            clearJsResolveCaches()
            val unwrapped = unwrapWindowsNpmCmdShim(cmdPath)
            assertNotNull(unwrapped, "npm .cmd shim must unwrap to node + script")
            assertEquals(listOf(scriptPath), unwrapped.second)

            if (isWin()) {
                val launch = resolveNodeLaunchCommand(cmdPath, listOf("--prompt", "quote \" and %VAR%"), tmpDir)
                assertFalse(launch.windowsVerbatimArguments, "Unwrapped npm shim must bypass cmd.exe completely")
                assertEquals(scriptPath, launch.args.first())
                assertEquals("quote \" and %VAR%", launch.args.last())
            }
        } finally {
            runCatching { fs.rmSync(tmpDir, js("{ recursive: true, force: true }")) }
        }
    }

    @Test
    fun boundedStdoutBackpressureDeliversAllLinesAndAsyncCloseStopsStubbornChild() = runTest {
        if (!isCliProcessSupported()) return@runTest
        withContext(Dispatchers.Default) {
            val nodeExe = js("process.execPath").toString()
            // 1. Emit 2,000 lines (> 512 high-water mark) to exercise pause/resume backpressure without dropping any line
            val proc = spawnStdioLineProcess(
                LineProcessOptions(
                    command = nodeExe,
                    args = listOf("-e", "for (let i = 0; i < 2000; i++) process.stdout.write('{\"seq\":' + i + '}\\n');"),
                ),
            )
            val received = ArrayList<String>(2000)
            while (true) {
                val line = proc.readLine() ?: break
                received.add(line)
            }
            assertEquals(2000, received.size, "Backpressured stdout must deliver every line without loss")
            assertEquals("{\"seq\":0}", received.first())
            assertEquals("{\"seq\":1999}", received.last())
            assertEquals(0, proc.exitCode.await())
            proc.close()

            // 2. Stubborn child that ignores EOF is torn down cleanly via async close()
            val sleeper = spawnStdioLineProcess(
                LineProcessOptions(
                    command = nodeExe,
                    args = listOf("-e", "console.log('ready'); setInterval(() => {}, 10000);"),
                ),
            )
            assertEquals("ready", sleeper.readLine())
            sleeper.close(graceMs = 50L, destroyGraceMs = 1_500L)
            assertFalse(sleeper.isAlive)

            // 3. runCliCommandCapture works cleanly via unwrapped launch command
            val cap = runCliCommandCapture(
                command = nodeExe,
                args = listOf("-e", "process.stdout.write('hello-js-cap')"),
                timeoutMs = 5_000L,
            )
            assertEquals(0, cap.exitCode)
            assertEquals("hello-js-cap", cap.stdout)
            assertFalse(cap.timedOut)
        }
    }

    @Test
    fun atomicCacheWriteAndBufferedDebugLogFlushCleanly() {
        if (!isCliProcessSupported()) return
        val fs = requireNode("fs") ?: return
        val os = requireNode("os") ?: return
        val path = requireNode("path") ?: return
        val tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "pik-js-cache-")).toString()
        try {
            val cacheFile = path.join(tmpDir, "sub", "cli-cache.json").toString()
            writeCliCacheText(cacheFile, """{"v":1}""")
            writeCliCacheText(cacheFile, """{"v":2}""")
            assertEquals("""{"v":2}""", readCliCacheText(cacheFile))
            val filesInSub = (fs.readdirSync(path.join(tmpDir, "sub")) as Array<dynamic>).map { it.toString() }
            assertEquals(listOf("cli-cache.json"), filesInSub, "Atomic cache write must not leave leftover .tmp files")

            val logFile = path.join(tmpDir, "logs", "cli-debug.log").toString()
            for (i in 0 until 300) {
                appendDebugLogLine(logFile, "line-$i")
            }
            flushCliDebugLogs()
            val lines = fs.readFileSync(logFile, "utf8").toString().trim().split('\n')
            assertEquals(300, lines.size)
            assertEquals("line-0", lines.first())
            assertEquals("line-299", lines.last())
        } finally {
            runCatching { fs.rmSync(tmpDir, js("{ recursive: true, force: true }")) }
        }
    }

    @Test
    fun oversizedStdoutLineThrowsCliLineOverflowExceptionOnNode() = runTest {
        if (!isCliProcessSupported()) return@runTest
        val nodeExe = dev.pik.cli.process.resolveCliExecutable("node") ?: return@runTest
        val proc = spawnStdioLineProcess(
            LineProcessOptions(
                command = nodeExe,
                args = listOf("-e", "process.stdout.write('X'.repeat(80000) + '\\n');"),
                maxLineBytes = 131_072,
            ),
        )
        try {
            var caught: Throwable? = null
            try {
                proc.readLine()
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue(caught is dev.pik.cli.process.CliLineOverflowException, "Expected CliLineOverflowException, got $caught")
            assertFalse(proc.isAlive)
        } finally {
            proc.close()
        }
    }
}
