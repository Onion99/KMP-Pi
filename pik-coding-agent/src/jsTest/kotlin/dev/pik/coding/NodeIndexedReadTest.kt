package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.currentWorkingDir
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.runNativeSearchBinary
import dev.pik.coding.platform.streamNativeSearchBinary
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeIndexedReadTest {
    @Test
    fun seeksAcrossUnicodeLinesAndAppendsToSessionWithoutFinalNewline() = runTest {
        val fs = defaultFileSystem()
        val path = fs.createTempFile("pik-offsets-", ".jsonl")
        try {
            val reader = ReadTool(fs.parent(path)!!, fs)
            fs.writeText(path, "一\r\n二🚀\n三")
            for ((i, expected) in listOf("一", "二🚀", "三").withIndex()) {
                val result = reader.execute("page", buildJsonObject {
                    put("path", path)
                    put("limit", 1)
                    put("offset", i + 1)
                })
                assertEquals(expected, (result.content.first() as TextContent).text.substringBefore('\n'))
            }
            fs.writeText(path, """{"type":"session","id":"old","timestamp":"2026","cwd":"/repo"}""")
            SessionManager.open(path, fs = fs).appendSessionInfo("new")
            assertEquals("new", SessionManager.open(path, fs = fs).getSessionName())
        } finally {
            val node: dynamic = js("require('fs')")
            node.unlinkSync(path)
        }
    }

    @Test
    fun nodeNativeSearchBinaryExecutesDirectlyStreamsLinesStopsEarlyAndHandlesMissingBinary() = runTest {
        val cwd = currentWorkingDir()
        // 1. Missing binary returns null cleanly (ENOENT) without throwing
        val missing = runNativeSearchBinary("__pi_definitely_missing_binary_xyz__", listOf("--version"), cwd)
        assertNull(missing)
        val missingStream = streamNativeSearchBinary("__pi_definitely_missing_binary_xyz__", listOf("--version"), cwd) { true }
        assertNull(missingStream)

        // 2. Direct argv execution (no shell) via host `node` binary
        val res = runNativeSearchBinary(
            "node",
            listOf("-e", "console.log('line-1'); console.log('line-2-中文'); console.log('line-3');"),
            cwd,
        )
        assertNotNull(res)
        assertEquals(0, res.exitCode)
        assertTrue("line-1" in res.stdout && "line-2-中文" in res.stdout && "line-3" in res.stdout)

        // 3. Streaming line reader with early termination when onLine returns false
        val collected = mutableListOf<String>()
        val exitCode = streamNativeSearchBinary(
            "node",
            listOf("-e", "for (let i = 1; i <= 200; i++) console.log('row-' + i);"),
            cwd,
        ) { line ->
            collected += line
            collected.size < 3
        }
        assertEquals(0, exitCode)
        assertEquals(listOf("row-1", "row-2", "row-3"), collected)

        // 4. Non-zero exit code propagates cleanly (e.g. rg exit code 1 = no matches, 2 = error)
        val nonZero = runNativeSearchBinary("node", listOf("-e", "process.exit(1)"), cwd)
        assertNotNull(nonZero)
        assertEquals(1, nonZero.exitCode)

        // 5. Invalid cwd must return null without poisoning binary availability cache for valid cwd
        val badCwd = runNativeSearchBinary("node", listOf("-e", "console.log('ok')"), "$cwd/__definitely_missing_dir_xyz__")
        assertNull(badCwd)
        val afterBadCwd = runNativeSearchBinary("node", listOf("-e", "console.log('recovered')"), "")
        assertNotNull(afterBadCwd)
        assertEquals(0, afterBadCwd.exitCode)
        assertTrue("recovered" in afterBadCwd.stdout)

        // 6. maxOutputBytes cap stops early with exitCode 0 and preserves UTF-8
        val capped = runNativeSearchBinary(
            "node",
            listOf("-e", "console.log('中文'.repeat(5000));"),
            cwd,
            maxOutputBytes = 256,
        )
        assertNotNull(capped)
        assertEquals(0, capped.exitCode)
        assertTrue(capped.stdout.isNotEmpty())
    }

    @Test
    fun nodeEndToEndGrepAndFindToolsWorkOnRealFileSystem() = runTest {
        val fs = defaultFileSystem()
        val nodeFs: dynamic = js("require('fs')")
        val osMod: dynamic = js("require('os')")
        val pathMod: dynamic = js("require('path')")
        val dir = nodeFs.mkdtempSync(pathMod.join(osMod.tmpdir(), "pik-node-tools-")) as String
        try {
            fs.writeText(fs.resolve(dir, ".gitignore"), "*.ignored\nbuild/\n")
            fs.writeText(fs.resolve(dir, "src/One.kt"), "package demo\nval NODE_GREP_TARGET = \"中文\"\nval after = 1\n")
            fs.writeText(fs.resolve(dir, "src/Two.kt"), "package demo\nval other = 2\n")
            fs.writeText(fs.resolve(dir, "src/skip.ignored"), "NODE_GREP_TARGET\n")
            fs.writeText(fs.resolve(dir, "build/gen.kt"), "NODE_GREP_TARGET\n")

            val grep = GrepTool(dir, fs)
            val grepRes = grep.execute("ng1", buildJsonObject {
                put("pattern", "NODE_GREP_TARGET")
                put("literal", true)
                put("context", 1)
            }) {}
            val grepText = (grepRes.content.first() as TextContent).text
            assertTrue("One.kt:2:" in grepText, "Expected match in One.kt, got:\n$grepText")
            assertTrue("skip.ignored" !in grepText && "gen.kt" !in grepText, "Ignored files leaked:\n$grepText")

            val find = FindTool(dir, fs)
            val findRes = find.execute("nf1", buildJsonObject {
                put("pattern", "*.kt")
            }) {}
            val findText = (findRes.content.first() as TextContent).text
            assertTrue("One.kt" in findText && "Two.kt" in findText, "Expected kt files, got:\n$findText")
            assertTrue("gen.kt" !in findText && "skip.ignored" !in findText, "Ignored files leaked:\n$findText")
        } finally {
            nodeFs.rmSync(dir, js("({ recursive: true, force: true })"))
        }
    }
}
