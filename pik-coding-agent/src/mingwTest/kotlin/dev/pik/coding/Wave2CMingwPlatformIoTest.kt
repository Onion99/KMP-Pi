package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.shortHexId
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.platform.currentWorkingDir
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.nativeRemove
import dev.pik.coding.platform.nativeTempDir
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.runNativeSearchBinary
import dev.pik.coding.platform.streamNativeSearchBinary
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.tui.core.createSystemTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave2CMingwPlatformIoTest {

    @Test
    fun mingwFileSystemSupportsUnicodeChinesePathsAndAccurate64BitMetadata() {
        val fs = defaultFileSystem()
        val tempRoot = fs.resolve(nativeTempDir(), "pik-w2c-测试目录-${shortHexId(6)}")
        val unicodeFile = fs.resolve(tempRoot, "中文数据🚀.txt")
        val content = "第一行你好世界\n第二行Wave2C🚀\n"
        try {
            fs.mkdirs(tempRoot)
            assertTrue(fs.exists(tempRoot))
            assertTrue(fs.isDirectory(tempRoot))

            fs.writeText(unicodeFile, content)
            assertTrue(fs.exists(unicodeFile))
            assertTrue(fs.isFile(unicodeFile))
            assertEquals(content.encodeToByteArray().size.toLong(), fs.fileSize(unicodeFile))
            assertTrue(fs.lastModifiedMs(unicodeFile) > 1_700_000_000_000L, "Expected valid Unix epoch ms from FILETIME")
            assertEquals(content, fs.readText(unicodeFile))

            val lines = mutableListOf<String>()
            fs.forEachLine(unicodeFile) { line ->
                lines += line
                true
            }
            assertEquals(listOf("第一行你好世界", "第二行Wave2C🚀"), lines)

            val source = assertNotNull(fs.positionedFiles())
            val buffer = ByteArray(64)
            var secondLine = ""
            source.readChunks(unicodeFile, "第一行你好世界\n".encodeToByteArray().size.toLong(), buffer) { n ->
                secondLine = buffer.decodeToString(0, n)
                false
            }
            assertEquals(content.substringAfter('\n'), secondLine)
            val entries = fs.listDir(tempRoot)
            val found = entries.firstOrNull { it.name == "中文数据🚀.txt" }
            assertNotNull(found, "FindFirstFileW must enumerate Unicode filename")
            assertFalse(found.isDirectory)

            // Exercise MoveFileExW atomic private overwrite on Unicode path
            fs.writePrivateText(unicodeFile, "秘密配置-中文")
            assertEquals("秘密配置-中文", fs.readText(unicodeFile))
        } finally {
            nativeRemove(unicodeFile)
        }
    }

    @Test
    fun mingwProcessExecutorSupportsSpillToDiskPowerShellAndTimeout() = runTest {
        withContext(Dispatchers.Default) {
            val fs = defaultFileSystem()
            val exec = defaultProcessExecutor()
            val cwd = currentWorkingDir()

            // 1. Spill-to-disk with PowerShell output > maxTailBytes
            val spillResult = exec.executeWithSpill(
                command = "1..200 | ForEach-Object { \"line-\$_-\" + ('x' * 40) }",
                cwd = cwd,
                timeoutMs = 15_000L,
                maxTailBytes = 1024,
                createSpillFile = { fs.createTempFile("pik-w2c-spill-", ".log") },
                shell = ShellKind.POWERSHELL,
            )
            try {
                assertEquals(0, spillResult.exitCode)
                assertFalse(spillResult.timedOut)
                assertTrue(spillResult.truncated, "Expected spill-to-disk when output exceeds maxTailBytes")
                val spillPath = assertNotNull(spillResult.fullOutputPath)
                assertTrue(spillResult.totalBytes > 4096L)
                assertTrue("line-200-" in spillResult.output)
                val fullText = fs.readText(spillPath)
                assertTrue("line-1-" in fullText)
                assertTrue("line-200-" in fullText)
            } finally {
                spillResult.fullOutputPath?.let { nativeRemove(it) }
            }

            // 2. Timeout enforcement terminates hung process promptly
            val t0 = currentTimeMillis()
            val timeoutResult = exec.executeWithSpill(
                command = "Start-Sleep -Seconds 10",
                cwd = cwd,
                timeoutMs = 400L,
                shell = ShellKind.POWERSHELL,
            )
            val elapsed = currentTimeMillis() - t0
            assertTrue(timeoutResult.timedOut, "Expected timeoutResult.timedOut == true")
            assertNull(timeoutResult.exitCode)
            assertTrue(elapsed < 5_000L, "Process timeout should terminate promptly (took ${elapsed}ms)")
        }
    }

    @Test
    fun mingwSystemTerminalInitializesSafelyInHeadlessRunner() {
        val term = createSystemTerminal(columns = 100, rows = 30)
        assertTrue(term.columns > 0)
        assertTrue(term.rows > 0)
    }

    @Test
    fun mingwNativeSearchBinaryExecutesStreamsStopsEarlyAndHandlesMissingBinary() = runTest {
        withContext(Dispatchers.Default) {
            val cwd = currentWorkingDir()
            // 1. Missing binary returns null cleanly (ERROR_FILE_NOT_FOUND)
            assertNull(runNativeSearchBinary("__pi_definitely_missing_binary_xyz__.exe", listOf("--version"), cwd))
            assertNull(streamNativeSearchBinary("__pi_definitely_missing_binary_xyz__.exe", listOf("--version"), cwd) { true })

            // 2. Real Win32 CreateProcessW direct binary run (where.exe cmd.exe)
            val res = runNativeSearchBinary("where.exe", listOf("cmd.exe"), cwd)
            assertNotNull(res)
            assertEquals(0, res.exitCode)
            assertTrue(res.stdout.lowercase().contains("cmd.exe"))

            // 3. Streaming line reader with early stop on multi-line output
            val lines = mutableListOf<String>()
            val code = streamNativeSearchBinary(
                "cmd.exe",
                listOf("/d", "/c", "for /L %i in (1,1,50) do @echo item-%i"),
                cwd,
            ) { line ->
                lines += line
                lines.size < 4
            }
            assertEquals(0, code)
            assertEquals(listOf("item-1", "item-2", "item-3", "item-4"), lines)

            // 4. Empty cwd inherits current directory instead of failing CreateProcessW(ERROR_INVALID_NAME)
            val emptyCwdRes = runNativeSearchBinary("where.exe", listOf("cmd.exe"), "")
            assertNotNull(emptyCwdRes)
            assertEquals(0, emptyCwdRes.exitCode)

            // 5. Non-zero exit code propagates cleanly (distinguished from missing binary returning null)
            val nonZero = runNativeSearchBinary("cmd.exe", listOf("/d", "/c", "exit /b 1"), cwd)
            assertNotNull(nonZero)
            assertEquals(1, nonZero.exitCode)

            // 6. Invalid cwd does not poison availability cache for subsequent valid runs
            assertNull(runNativeSearchBinary("where.exe", listOf("cmd.exe"), "$cwd\\__definitely_missing_dir_xyz__"))
            val afterBad = runNativeSearchBinary("where.exe", listOf("cmd.exe"), cwd)
            assertNotNull(afterBad)
            assertEquals(0, afterBad.exitCode)
        }
    }

    @Test
    fun mingwEndToEndGrepAndFindToolsWorkOnRealFileSystem() = runTest {
        withContext(Dispatchers.Default) {
            val fs = defaultFileSystem()
            val root = fs.resolve(nativeTempDir(), "pik-mingw-tools-${shortHexId(6)}")
            val fIgnore = fs.resolve(root, ".gitignore")
            val fOne = fs.resolve(root, "src/One.kt")
            val fTwo = fs.resolve(root, "src/Two.kt")
            val fSkip = fs.resolve(root, "src/skip.ignored")
            val fBuild = fs.resolve(root, "build/gen.kt")
            try {
                fs.writeText(fIgnore, "*.ignored\nbuild/\n")
                fs.writeText(fOne, "package demo\r\nval MINGW_GREP_TARGET = \"你好\"\r\nval next = 1\r\n")
                fs.writeText(fTwo, "package demo\nval plain = 2\n")
                fs.writeText(fSkip, "MINGW_GREP_TARGET\n")
                fs.writeText(fBuild, "MINGW_GREP_TARGET\n")

                val grep = GrepTool(root, fs)
                val gRes = grep.execute("mg1", buildJsonObject {
                    put("pattern", "MINGW_GREP_TARGET")
                    put("literal", true)
                    put("context", 1)
                }) {}
                val gText = (gRes.content.first() as TextContent).text
                assertTrue("One.kt:2:" in gText, "Expected match in One.kt, got:\n$gText")
                assertFalse("skip.ignored" in gText || "gen.kt" in gText, "Ignored files leaked:\n$gText")

                val find = FindTool(root, fs)
                val fRes = find.execute("mf1", buildJsonObject {
                    put("pattern", "*.kt")
                }) {}
                val fText = (fRes.content.first() as TextContent).text
                assertTrue("One.kt" in fText && "Two.kt" in fText, "Expected kt files, got:\n$fText")
                assertFalse("gen.kt" in fText || "skip.ignored" in fText, "Ignored files leaked:\n$fText")
            } finally {
                nativeRemove(fOne)
                nativeRemove(fTwo)
                nativeRemove(fSkip)
                nativeRemove(fBuild)
                nativeRemove(fIgnore)
            }
        }
    }
}
