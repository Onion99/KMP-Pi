package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Batch4FilesystemTest {
    @Test
    fun warmDirectoryReusesEveryUnchangedRecordPastLruCapacity() {
        val dir = Files.createTempDirectory("pik-metadata")
        try {
            fun write(index: Int, id: String) {
                val path = dir.resolve("$index.jsonl")
                Files.writeString(path, """{"type":"session","id":"$id","timestamp":"2026","cwd":"/repo"}""" + "\n")
            }
            repeat(1024) { write(it, "s$it") }
            val initial = SessionManager.list(dir.toString()).associateBy { it.path }
            assertEquals(1024, initial.size)
            write(99, "x99")
            Files.setLastModifiedTime(dir.resolve("99.jsonl"), FileTime.fromMillis(10000L))
            val next = SessionManager.list(dir.toString())
            assertEquals(1023, next.count { initial[it.path] === it })
            assertTrue(next.any { it.id == "x99" })
            Files.move(dir.resolve("99.jsonl"), dir.resolve("renamed.jsonl"))
            Files.delete(dir.resolve("42.jsonl"))
            val changed = SessionManager.list(dir.toString())
            assertEquals(1023, changed.size)
            assertTrue(changed.single { it.id == "x99" }.path.endsWith("renamed.jsonl"))
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun paginationInvalidatesOffsetsOnReplacementAndPreservesBoundaries() = runBlocking {
        val dir = Files.createTempDirectory("pik-pages")
        try {
            val file = dir.resolve("file.txt")
            val tool = ReadTool(dir.toString(), defaultFileSystem())
            suspend fun read(offset: Int): String {
                val result = tool.execute("read", buildJsonObject {
                    put("path", "file.txt")
                    put("offset", offset)
                    put("limit", 1)
                })
                return (result.content.first() as TextContent).text.substringBefore('\n')
            }
            val lines = listOf("A".repeat(32767), "中文🍀", "b", "c")
            Files.writeString(file, lines.joinToString("\r\n"))
            for (line in listOf(1, 2, 3, 4, 2)) assertEquals(lines[line - 1], read(line))
            Files.writeString(file, listOf("a", lines[0], "中文🍀", "c").joinToString("\r\n"))
            Files.setLastModifiedTime(file, FileTime.fromMillis(10000L))
            assertEquals(lines[0], read(2))
            assertEquals("中文🍀", read(3))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
