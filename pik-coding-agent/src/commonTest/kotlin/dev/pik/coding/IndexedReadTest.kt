package dev.pik.coding

import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IndexedReadTest {
    @Test
    fun sequentialPagesReadEachRangeOnceAndRandomReadsUseNearbyOffsets() = runTest {
        val files = InMemoryFileSystem("/repo")
        val path = "/repo/file.txt"
        val text = buildString {
            repeat(100_000) { append(it.toString().padEnd(63, '-')).append('\n') }
        }
        files.writeText(path, text)
        var readBytes = 0L
        val source = object : FileSystem by files, PositionedFiles by files.positioned {
            override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
                files.positioned.readChunks(path, offset, buffer) { n ->
                    readBytes += n
                    consume(n)
                }
            }
        }
        val tool = ReadTool("/repo", source)
        suspend fun page(offset: Int): String {
            val result = tool.execute("read", buildJsonObject {
                put("path", path)
                put("offset", offset)
                put("limit", 500)
            })
            return (result.content.first() as TextContent).text.substringBefore("\n\n[")
        }
        for (start in 0 until 100_000 step 500) {
            assertEquals(text.substring(start * 64, (start + 500) * 64 - 1), page(start + 1))
        }
        assertTrue(readBytes in 6_400_000L..6_600_000L, "Read $readBytes bytes")
        readBytes = 0
        assertTrue(page(70_001).startsWith("70000-"))
        assertTrue(readBytes <= 65536)
        files.writeText(path, "x\n" + text.drop(2))
        assertTrue(page(70_001).startsWith("69999-"))
    }

    @Test
    fun indexedAndStreamingPathsAgreeForMixedNewlinesAndOversizedLines() = runTest {
        val files = InMemoryFileSystem("/repo")
        val path = "/repo/file.txt"
        files.writeText(path, "x".repeat(32767) + "\r\n\r\n中文🍀\r" + "a".repeat(65539) +
            "\n\n" + "b".repeat(32767) + "🚀\nend")
        val indexed = ReadTool("/repo", files)
        val plain = ReadTool("/repo", object : FileSystem by files {})
        for (offset in listOf(1, 2, 3, 4, 5, 6, 7, 3, 1)) {
            for (limit in 1..3) {
                val args = buildJsonObject { put("path", path); put("offset", offset); put("limit", limit) }
                assertEquals(plain.execute("r", args), indexed.execute("r", args), "offset=$offset limit=$limit")
            }
        }
    }
}
