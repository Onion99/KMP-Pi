package pi.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure

class WriteAndEditToolTest {
    @Test
    fun writeToolValidatesArgumentsAndWritesUtf8Content() = runTest {
        val written = mutableMapOf<String, String>()
        val operations = InMemoryWriteOperations(written)
        val tool = WriteTool(operations)

        val params = tool.definition.parameters
        assertEquals(listOf("path", "content"), params.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("false", params.getValue("additionalProperties").jsonPrimitive.content)

        assertNotNull(tool.validate(buildJsonObject {}))
        assertNotNull(tool.validate(buildJsonObject { put("path", "a.txt") }))
        assertNotNull(tool.validate(buildJsonObject { put("path", ""); put("content", "x") }))
        assertNotNull(tool.validate(buildJsonObject { put("path", "a\u0000b"); put("content", "x") }))
        assertNotNull(tool.validate(buildJsonObject { put("path", "a.txt"); put("content", 123) }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("content", "x")
            put("extra", true)
        }))
        assertNull(tool.validate(buildJsonObject { put("path", "empty.txt"); put("content", "") }))

        val created = runSingleTool(
            tool,
            "write",
            buildJsonObject {
                put("path", "dir/hello.txt")
                put("content", "你好世界")
            },
        )
        assertNull(created.failure)
        assertEquals("Created 12 bytes to dir/hello.txt", created.content.single().text)
        val createdDetails = Json.decodeFromJsonElement<WriteToolDetails>(created.details!!)
        assertEquals("dir/hello.txt", createdDetails.path)
        assertEquals(12L, createdDetails.bytesWritten)
        assertEquals(true, createdDetails.created)

        val overwritten = runSingleTool(
            tool,
            "write",
            buildJsonObject {
                put("path", "dir/hello.txt")
                put("content", "ok")
            },
        )
        assertNull(overwritten.failure)
        assertEquals("Successfully wrote 2 bytes to dir/hello.txt", overwritten.content.single().text)
        val overwriteDetails = Json.decodeFromJsonElement<WriteToolDetails>(overwritten.details!!)
        assertEquals(2L, overwriteDetails.bytesWritten)
        assertEquals(false, overwriteDetails.created)
        assertEquals("ok", written["dir/hello.txt"])
    }

    @Test
    fun editToolValidatesArgumentsAndRequiresUniqueOldTextMatch() = runTest {
        val files = mutableMapOf(
            "sample.txt" to "alpha\nbeta\nbeta\naaa\n",
            "crlf.txt" to "\uFEFFline 1\r\nline 2\r\nline 3\r\n",
        )
        val tool = EditTool(InMemoryWriteOperations(files))

        val properties = tool.definition.parameters.getValue("properties").jsonObject
        assertEquals("1", properties.getValue("oldText").jsonObject.getValue("minLength").jsonPrimitive.content)

        assertNotNull(tool.validate(buildJsonObject {}))
        assertNotNull(tool.validate(buildJsonObject { put("path", "sample.txt"); put("oldText", ""); put("newText", "x") }))
        assertNotNull(tool.validate(buildJsonObject { put("path", "sample.txt"); put("oldText", "a"); put("newText", 1) }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "sample.txt")
            put("oldText", "a")
            put("newText", "b")
            put("extra", 1)
        }))
        assertNull(tool.validate(buildJsonObject {
            put("path", "sample.txt")
            put("oldText", "alpha\n")
            put("newText", "")
        }))

        val missingFile = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "none.txt"); put("oldText", "a"); put("newText", "b") },
        )
        assertEquals(ToolErrorCode.NOT_FOUND, decodeEditDetails(missingFile).errorCode)

        val notFoundMatch = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "sample.txt"); put("oldText", "gamma"); put("newText", "delta") },
        )
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeEditDetails(notFoundMatch).errorCode)
        assertTrue(notFoundMatch.failure!!.message.contains("Could not find the exact text"))

        val duplicateMatch = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "sample.txt"); put("oldText", "beta"); put("newText", "BETA") },
        )
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeEditDetails(duplicateMatch).errorCode)
        assertTrue(duplicateMatch.failure!!.message.contains("Found 2 occurrences"))

        val overlappingMatch = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "sample.txt"); put("oldText", "aa"); put("newText", "zz") },
        )
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeEditDetails(overlappingMatch).errorCode)
        assertTrue(overlappingMatch.failure!!.message.contains("Found 2 occurrences"))

        val noOpCrlf = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "crlf.txt"); put("oldText", "line 2\r\n"); put("newText", "line 2\n") },
        )
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeEditDetails(noOpCrlf).errorCode)
        assertTrue(noOpCrlf.failure!!.message.contains("No changes made"))

        val crlfEdit = runSingleTool(
            tool,
            "edit",
            buildJsonObject { put("path", "crlf.txt"); put("oldText", "line 2"); put("newText", "LINE TWO") },
        )
        assertNull(crlfEdit.failure)
        assertEquals("\uFEFFline 1\r\nLINE TWO\r\nline 3\r\n", files["crlf.txt"])
        val crlfDetails = decodeEditDetails(crlfEdit)
        assertEquals(2, crlfDetails.firstChangedLine)
        assertTrue(crlfDetails.diff!!.contains("-line 2\n+LINE TWO"))
    }

    @Test
    fun editPreservesUntouchedMixedLineEndingsAndUsesTheMatchedLinesEnding() = runTest {
        val files = mutableMapOf("mixed.txt" to "\uFEFFfirst\r\nsecond\nold\r\nvalue\nlast")
        val result = runSingleTool(
            EditTool(InMemoryWriteOperations(files)),
            "edit",
            buildJsonObject {
                put("path", "mixed.txt")
                put("oldText", "old\nvalue")
                put("newText", "NEW\nVALUE")
            },
        )
        assertNull(result.failure)
        assertEquals("\uFEFFfirst\r\nsecond\nNEW\r\nVALUE\nlast", files["mixed.txt"])
        assertEquals(3, decodeEditDetails(result).firstChangedLine)
    }

    @Test
    fun editToolComputesUnifiedDiffContextAndTrailingNewlineChanges() = runTest {
        val longLines = (1..12).joinToString("\n", postfix = "\n") { "item-$it" }
        val files = mutableMapOf(
            "long.txt" to longLines,
            "no-nl.txt" to "first\nsecond",
        )
        val tool = EditTool(InMemoryWriteOperations(files))

        val midEdit = runSingleTool(
            tool,
            "edit",
            buildJsonObject {
                put("path", "long.txt")
                put("oldText", "item-6\nitem-7\nitem-8")
                put("newText", "item-6\nITEM-SEVEN\nitem-8")
            },
        )
        assertNull(midEdit.failure)
        val midDetails = decodeEditDetails(midEdit)
        assertEquals(7, midDetails.firstChangedLine)
        assertEquals(
            """
            --- a/long.txt
            +++ b/long.txt
            @@ -3,9 +3,9 @@
             item-3
             item-4
             item-5
             item-6
            -item-7
            +ITEM-SEVEN
             item-8
             item-9
             item-10
             item-11
            """.trimIndent(),
            midDetails.diff,
        )

        val addTrailingNewline = runSingleTool(
            tool,
            "edit",
            buildJsonObject {
                put("path", "no-nl.txt")
                put("oldText", "second")
                put("newText", "second\n")
            },
        )
        assertNull(addTrailingNewline.failure)
        assertEquals("first\nsecond\n", files["no-nl.txt"])
        val nlDetails = decodeEditDetails(addTrailingNewline)
        assertEquals(2, nlDetails.firstChangedLine)
        assertTrue(nlDetails.diff!!.contains("-second\n\\ No newline at end of file\n+second"))

        val appendAfterNoNl = runSingleTool(
            tool,
            "edit",
            buildJsonObject {
                put("path", "no-nl.txt")
                put("oldText", "second\n")
                put("newText", "second\nthird")
            },
        )
        assertNull(appendAfterNoNl.failure)
        assertEquals("first\nsecond\nthird", files["no-nl.txt"])
        val appendDetails = decodeEditDetails(appendAfterNoNl)
        assertEquals(3, appendDetails.firstChangedLine)
        assertTrue(appendDetails.diff!!.contains("+third\n\\ No newline at end of file"))

        val zeroContextNoNlFiles = mutableMapOf("tail.txt" to "alpha\nbeta\ngamma")
        val zeroContextTool = EditTool(InMemoryWriteOperations(zeroContextNoNlFiles), contextLines = 0)
        val zeroContextResult = runSingleTool(
            zeroContextTool,
            "edit",
            buildJsonObject {
                put("path", "tail.txt")
                put("oldText", "alpha\nbeta\ngamma")
                put("newText", "ALPHA\nbeta\ngamma")
            },
        )
        assertNull(zeroContextResult.failure)
        val zeroContextDiff = decodeEditDetails(zeroContextResult).diff!!
        assertFalse(zeroContextDiff.contains("\\ No newline at end of file"))
        assertEquals("--- a/tail.txt\n+++ b/tail.txt\n@@ -1,1 +1,1 @@\n-alpha\n+ALPHA", zeroContextDiff)

        val noTrailingToAppendedFiles = mutableMapOf("no-eof-append.txt" to "first\nsecond")
        val noTrailingToAppended = runSingleTool(
            EditTool(InMemoryWriteOperations(noTrailingToAppendedFiles)),
            "edit",
            buildJsonObject {
                put("path", "no-eof-append.txt")
                put("oldText", "second")
                put("newText", "second\nthird\n")
            },
        )
        assertNull(noTrailingToAppended.failure)
        assertEquals(
            "--- a/no-eof-append.txt\n+++ b/no-eof-append.txt\n@@ -1,2 +1,3 @@\n first\n-second\n\\ No newline at end of file\n+second\n+third",
            decodeEditDetails(noTrailingToAppended).diff,
        )

        val removedTrailingNlFiles = mutableMapOf("drop-tail.txt" to "first\nsecond\nthird\n")
        val removedTrailingNl = runSingleTool(
            EditTool(InMemoryWriteOperations(removedTrailingNlFiles)),
            "edit",
            buildJsonObject {
                put("path", "drop-tail.txt")
                put("oldText", "second\nthird\n")
                put("newText", "second")
            },
        )
        assertNull(removedTrailingNl.failure)
        assertEquals(
            "--- a/drop-tail.txt\n+++ b/drop-tail.txt\n@@ -1,3 +1,2 @@\n first\n-second\n-third\n+second\n\\ No newline at end of file",
            decodeEditDetails(removedTrailingNl).diff,
        )
    }

    @Test
    fun editToolTruncatesOversizedDiffsAndPropagatesConflictsAndCancellation() = runTest {
        val files = mutableMapOf("big.txt" to "a\nb\n")
        val smallDiffTool = EditTool(InMemoryWriteOperations(files), maxDiffBytes = 48)
        val bigEdit = runSingleTool(
            smallDiffTool,
            "edit",
            buildJsonObject {
                put("path", "big.txt")
                put("oldText", "b")
                put("newText", "x".repeat(200))
            },
        )
        assertNull(bigEdit.failure)
        val truncatedDiff = decodeEditDetails(bigEdit).diff!!
        assertTrue(truncatedDiff.utf8ByteLength() <= 48)
        assertTrue(truncatedDiff.endsWith("... [diff truncated]"))

        val exactBoundaryDiff = computeEditDiff(
            displayPath = "tiny.txt",
            oldContent = "a\n",
            newContent = "b\n",
            matchStart = 0,
            oldMatchLength = 2,
            newMatchLength = 2,
            maxDiffBytes = 21,
        ).diff
        assertTrue(exactBoundaryDiff.utf8ByteLength() <= 21)
        val tinyBudgetDiff = computeEditDiff(
            displayPath = "tiny.txt",
            oldContent = "a\n",
            newContent = "b\n",
            matchStart = 0,
            oldMatchLength = 2,
            newMatchLength = 2,
            maxDiffBytes = 10,
        ).diff
        assertTrue(tinyBudgetDiff.utf8ByteLength() <= 10)

        val conflictOps = object : WorkspaceWriteOperations {
            override suspend fun writeFile(path: String, content: String): WriteFileResult =
                WriteFileResult.Rejected(ToolErrorCode.FILE_CONFLICT, "Concurrent write conflict", path)

            override suspend fun editFile(
                path: String,
                transform: suspend (String, String) -> EditTransformResult,
            ): EditFileResult = EditFileResult.Rejected(ToolErrorCode.FILE_CONFLICT, "Concurrent edit conflict", path)
        }
        val writeConflict = runSingleTool(
            WriteTool(conflictOps),
            "write",
            buildJsonObject { put("path", "x.txt"); put("content", "hi") },
        )
        assertEquals(ToolErrorCode.FILE_CONFLICT, Json.decodeFromJsonElement<WriteToolDetails>(writeConflict.details!!).errorCode)
        assertEquals(ToolFailure.Kind.EXECUTION, writeConflict.failure?.kind)

        val started = CompletableDeferred<Unit>()
        val blockingOps = object : WorkspaceWriteOperations {
            override suspend fun writeFile(path: String, content: String): WriteFileResult {
                started.complete(Unit)
                awaitCancellation()
            }

            override suspend fun editFile(
                path: String,
                transform: suspend (String, String) -> EditTransformResult,
            ): EditFileResult {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val provider = ModelProvider {
            flowOf(
                ModelEvent.Finished(
                    Message.Assistant(
                        listOf(
                            ContentBlock.ToolCall(
                                "call-cancel",
                                "write",
                                buildJsonObject { put("path", "x.txt"); put("content", "data") },
                            ),
                        ),
                        StopReason.ToolUse,
                    ),
                ),
            )
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), ToolRegistry(listOf(WriteTool(blockingOps))))
        val run = assertIs<PromptResult.Accepted>(runner.prompt("cancel write")).run
        started.await()
        val aborted = assertNotNull(runner.abortAndJoin(run.id))
        assertEquals(RunStopReason.Cancelled, aborted.reason)
        assertEquals(ToolFailure.Kind.CANCELLED, aborted.messages.filterIsInstance<Message.ToolResult>().single().failure?.kind)
    }

    @Test
    fun workspaceToolsExposeReadOnlyOrWriteEnabledRegistriesInAgentRunner() = runTest {
        val files = mutableMapOf("note.txt" to "before\n")
        val readOps = WorkspaceReadOperations { path ->
            val text = files[path] ?: return@WorkspaceReadOperations OpenReadResult.Rejected(ToolErrorCode.NOT_FOUND, "Missing", path)
            OpenReadResult.Opened(path, SimpleByteStream(text.encodeToByteArray()))
        }
        val writeOps = InMemoryWriteOperations(files)

        assertEquals(listOf("read"), WorkspaceTools.readOnlyRegistry(readOps).definitions.map { it.name })
        assertEquals(listOf("read"), WorkspaceTools.registry(readOps, writeOperations = null).definitions.map { it.name })
        val fullRegistry = WorkspaceTools.registry(readOps, writeOps)
        assertEquals(listOf("read", "write", "edit"), fullRegistry.definitions.map { it.name })

        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            when (requests.size) {
                1 -> flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(
                                ContentBlock.ToolCall("call-edit", "edit", buildJsonObject {
                                    put("path", "note.txt")
                                    put("oldText", "before")
                                    put("newText", "after")
                                }),
                                ContentBlock.ToolCall("call-write", "write", buildJsonObject {
                                    put("path", "summary.txt")
                                    put("content", "updated note\n")
                                }),
                            ),
                            StopReason.ToolUse,
                        ),
                    ),
                )
                else -> flowOf(
                    ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("all done")), StopReason.Stop)),
                )
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), fullRegistry)
        val result = assertIs<PromptResult.Accepted>(runner.prompt("Update note")).run.awaitResult()
        assertEquals(RunStopReason.Completed, result.reason)
        assertEquals("after\n", files["note.txt"])
        assertEquals("updated note\n", files["summary.txt"])

        val feedback = requests[1].messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf("call-edit", "call-write"), feedback.map { it.toolCallId })
        assertFalse(feedback[0].isError)
        assertTrue(decodeEditDetails(feedback[0]).diff!!.contains("-before\n+after"))
        assertFalse(feedback[1].isError)
        assertEquals(true, Json.decodeFromJsonElement<WriteToolDetails>(feedback[1].details!!).created)
    }

    private suspend fun CoroutineScope.runSingleTool(
        tool: pi.agent.core.AgentTool,
        toolName: String,
        arguments: JsonObject,
    ): Message.ToolResult {
        var turn = 0
        val provider = ModelProvider {
            turn++
            if (turn == 1) {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("call-1", toolName, arguments)),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            } else {
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("ok")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), ToolRegistry(listOf(tool)))
        val run = assertIs<PromptResult.Accepted>(runner.prompt("run")).run
        return run.awaitResult().messages.filterIsInstance<Message.ToolResult>().single()
    }

    private fun decodeEditDetails(result: Message.ToolResult): EditToolDetails =
        Json.decodeFromJsonElement(result.details!!)
}

private class InMemoryWriteOperations(
    private val files: MutableMap<String, String>,
) : WorkspaceWriteOperations {
    override suspend fun writeFile(path: String, content: String): WriteFileResult {
        val created = path !in files
        files[path] = content
        return WriteFileResult.Committed(path, content.utf8ByteLength().toLong(), created)
    }

    override suspend fun editFile(
        path: String,
        transform: suspend (currentContent: String, displayPath: String) -> EditTransformResult,
    ): EditFileResult {
        val current = files[path] ?: return EditFileResult.Rejected(ToolErrorCode.NOT_FOUND, "File not found: $path", path)
        return when (val outcome = transform(current, path)) {
            is EditTransformResult.Rejected -> EditFileResult.Rejected(outcome.code, outcome.message, path)
            is EditTransformResult.Updated -> {
                files[path] = outcome.newContent
                EditFileResult.Committed(
                    displayPath = path,
                    bytesWritten = outcome.newContent.utf8ByteLength().toLong(),
                    diff = outcome.diff,
                    firstChangedLine = outcome.firstChangedLine,
                )
            }
        }
    }
}

private class SimpleByteStream(private val bytes: ByteArray) : ByteReadStream {
    private var read = false
    override suspend fun readChunk(): ByteArray? = if (read) null else {
        read = true
        bytes
    }
    override suspend fun close() = Unit
}
