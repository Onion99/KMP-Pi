package dev.pi.coding

import dev.pi.ai.model.TextContent
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.session.SessionManager
import dev.pi.coding.tools.ReadTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class NodeIndexedReadTest {
    @Test
    fun seeksAcrossUnicodeLinesAndAppendsToSessionWithoutFinalNewline() = runTest {
        val fs = defaultFileSystem()
        val path = fs.createTempFile("pi-offsets-", ".jsonl")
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
}
