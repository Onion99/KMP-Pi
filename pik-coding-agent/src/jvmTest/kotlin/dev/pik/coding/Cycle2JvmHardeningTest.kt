package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.directoryScanner
import dev.pik.coding.platform.isWindowsPlatform
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class Cycle2JvmHardeningTest {

    @Test
    fun sessionManagerPersistentIndexSurvivesColdStartAndDetectsEditsAdditionsDeletions() {
        val dir = Files.createTempDirectory("pik-c2-session-idx")
        val fs = defaultFileSystem()
        try {
            SessionManager.clearSessionInfoCacheForTesting()
            fun writeSession(name: String, id: String, userMsg: String, sessionName: String? = null) {
                val content = buildString {
                    appendLine("""{"type":"session","version":3,"id":"$id","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}""")
                    appendLine("""{"id":"m1","parentId":null,"timestamp":"2026-12-23T00:00:01Z","message":{"content":[{"type":"text","text":"$userMsg"}],"role":"user","timestamp":1},"type":"message"}""")
                    if (sessionName != null) {
                        appendLine("""{"type":"session_info","id":"si1","parentId":"m1","timestamp":"2026-12-23T00:00:02Z","name":"$sessionName"}""")
                    }
                }
                Files.writeString(dir.resolve(name), content)
            }

            for (i in 1..6) {
                writeSession("s$i.jsonl", "id-$i", "prompt-$i", if (i == 3) "Named 3" else null)
            }

            // Verify DirectoryScanner stamp matches PositionedFiles.stamp identically on this JVM/OS
            val scanner = assertNotNull(fs.directoryScanner())
            val positioned = assertNotNull(fs.positionedFiles())
            for (meta in scanner.listDirWithMetadata(dir.toString())) {
                if (!meta.isDirectory) {
                    assertEquals(positioned.stamp(meta.path), meta.stamp, "DirectoryScanner stamp must match PositionedFiles.stamp")
                }
            }

            // 1. First cold scan creates persistent sidecar index
            val initial = SessionManager.list(dir.toString(), fs)
            assertEquals(6, initial.size)
            assertEquals("Named 3", initial.single { it.id == "id-3" }.name)
            val indexPath = dir.resolve(".pik-sessions-index.v1.json")
            assertTrue(Files.exists(indexPath), "Expected persistent sidecar index to be created")

            // 2. Cold restart (in-memory cache cleared) loads cleanly from persistent index
            SessionManager.clearSessionInfoCacheForTesting()
            val reloaded = SessionManager.list(dir.toString(), fs)
            assertEquals(initial.map { it.id to it.firstMessage }.toSet(), reloaded.map { it.id to it.firstMessage }.toSet())

            // 3. Modify s2.jsonl, delete s5.jsonl, add s7.jsonl, then simulate cold restart
            writeSession("s2.jsonl", "id-2-updated", "updated-prompt-2", "Renamed 2")
            Files.setLastModifiedTime(dir.resolve("s2.jsonl"), FileTime.fromMillis(System.currentTimeMillis() + 5000L))
            Files.delete(dir.resolve("s5.jsonl"))
            writeSession("s7.jsonl", "id-7", "prompt-7")

            SessionManager.clearSessionInfoCacheForTesting()
            val afterChanges = SessionManager.list(dir.toString(), fs)
            assertEquals(6, afterChanges.size)
            assertFalse(afterChanges.any { it.id == "id-5" }, "Deleted session must disappear")
            val updated2 = afterChanges.single { it.id == "id-2-updated" }
            assertEquals("updated-prompt-2", updated2.firstMessage)
            assertEquals("Renamed 2", updated2.name)
            assertTrue(afterChanges.any { it.id == "id-7" && it.firstMessage == "prompt-7" })
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun jvmProcessExecutorClosesStdinImmediatelySoStdinReadersExitPromptly() = runBlocking {
        val cmd = if (isWindowsPlatform()) {
            "\$s = [Console]::In.ReadToEnd(); Write-Output ('EOF:' + \$s.Length)"
        } else {
            "cat; echo EOF:0"
        }
        val start = TimeSource.Monotonic.markNow()
        val res = defaultProcessExecutor().execute(
            command = cmd,
            cwd = System.getProperty("java.io.tmpdir"),
            timeoutMs = 10_000L,
        )
        val elapsedMs = start.elapsedNow().inWholeMilliseconds
        assertFalse(res.timedOut, "Command reading stdin should receive EOF immediately instead of timing out")
        assertEquals(0, res.exitCode)
        assertTrue("EOF:0" in res.output, "Unexpected output: ${res.output}")
        assertTrue(elapsedMs < 8_000L, "Expected prompt exit on EOF, took ${elapsedMs}ms")
    }

    @Test
    fun jvmCreateTempFileSanitizesPathTraversalAndAppliesOwnerOnlyPermissionsOnPosix() {
        val fs = defaultFileSystem()
        val tmpPath = fs.createTempFile("../../evil/..\\tool-", "../.log")
        try {
            val p = Paths.get(tmpPath).toAbsolutePath().normalize()
            val expectedTmpDir = Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
            assertEquals(expectedTmpDir, p.parent, "Temp file must stay directly inside java.io.tmpdir, got: $p")
            assertFalse(".." in p.fileName.toString())
            if (!isWindowsPlatform()) {
                val perms = Files.getPosixFilePermissions(p)
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    perms,
                    "POSIX temp file must be 0600 (rw-------)",
                )
            }
        } finally {
            runCatching { Files.deleteIfExists(Paths.get(tmpPath)) }
        }
    }

    @Test
    fun realDiskWalkFilesWithDirectoryScannerMatchesWrappedFallbackExactly() = runBlocking {
        val root = Files.createTempDirectory("pik-c2-walk-parity")
        val fs = defaultFileSystem()
        val wrappedFs = object : FileSystem by fs {}
        try {
            Files.createDirectories(root.resolve("a/b"))
            Files.createDirectories(root.resolve("build"))
            Files.writeString(root.resolve(".gitignore"), "*.skip\n")
            Files.writeString(root.resolve("a/b/Target.kt"), "val x = 1\r\nval y = 2\r\n")
            Files.writeString(root.resolve("a/b/Ignored.skip"), "val x = 1\r\n")
            Files.writeString(root.resolve("build/Gen.kt"), "val x = 1\r\n")

            val findReal = FindTool(root.toString(), fs).execute("f1", buildJsonObject { put("pattern", "**/*.kt") }) {}
            val findWrap = FindTool(root.toString(), wrappedFs).execute("f2", buildJsonObject { put("pattern", "**/*.kt") }) {}
            assertEquals(
                (findWrap.content.single() as TextContent).text,
                (findReal.content.single() as TextContent).text,
            )
            assertEquals("a/b/Target.kt", (findReal.content.single() as TextContent).text.trim())

            val grepReal = GrepTool(root.toString(), fs).execute("g1", buildJsonObject { put("pattern", "val y = 2$") }) {}
            val grepWrap = GrepTool(root.toString(), wrappedFs).execute("g2", buildJsonObject { put("pattern", "val y = 2$") }) {}
            assertEquals(
                (grepWrap.content.single() as TextContent).text,
                (grepReal.content.single() as TextContent).text,
            )
            assertTrue("a/b/Target.kt:2:" in (grepReal.content.single() as TextContent).text)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun sessionManagerPersistentIndexAvoidsRedundantRewritesWithNonIndexableFiles() {
        val dir = Files.createTempDirectory("pik-c2-session-no-rewrite")
        val fs = defaultFileSystem()
        try {
            SessionManager.clearSessionInfoCacheForTesting()
            for (i in 1..5) {
                Files.writeString(
                    dir.resolve("s$i.jsonl"),
                    """{"type":"session","version":3,"id":"id-$i","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}""" + "\n" +
                        """{"type":"message","id":"m1","parentId":null,"timestamp":"2026-12-23T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"prompt-$i"}],"timestamp":1}}""" + "\n",
                )
            }
            // One invalid JSONL + one valid session whose firstMessage exceeds 8KB index cap
            Files.writeString(dir.resolve("corrupt.jsonl"), "not-a-valid-header\n")
            val hugePrompt = "X".repeat(10_000)
            Files.writeString(
                dir.resolve("huge.jsonl"),
                """{"type":"session","version":3,"id":"id-huge","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}""" + "\n" +
                    """{"type":"message","id":"m1","parentId":null,"timestamp":"2026-12-23T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"$hugePrompt"}],"timestamp":1}}""" + "\n",
            )

            // Cold run 1 creates the sidecar index for the 5 indexable sessions
            val first = SessionManager.list(dir.toString(), fs)
            assertEquals(6, first.size)
            val indexPath = dir.resolve(".pik-sessions-index.v1.json")
            assertTrue(Files.exists(indexPath))

            // Backdate index mtime so any rewrite is unmistakably detectable
            val sentinelTime = FileTime.fromMillis(1_700_000_000_000L)
            Files.setLastModifiedTime(indexPath, sentinelTime)

            // Cold run 2 must NOT rewrite the unchanged sidecar index on disk
            SessionManager.clearSessionInfoCacheForTesting()
            val second = SessionManager.list(dir.toString(), fs)
            assertEquals(6, second.size)
            assertEquals(hugePrompt, second.single { it.id == "id-huge" }.firstMessage)
            assertEquals(
                sentinelTime,
                Files.getLastModifiedTime(indexPath),
                "Unchanged sidecar index must not be rewritten on cold restarts when corrupt or >8KB sessions exist",
            )
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            dir.toFile().deleteRecursively()
        }
    }
}
