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
import kotlinx.serialization.json.JsonNull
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

class ReadToolTest {
    @Test
    fun truncateHeadRespectsLineAndByteBudgetsWithoutSplittingLines() {
        val exact = truncateHead("alpha\nbeta\n", maxLines = 2, maxBytes = 11)
        assertFalse(exact.truncated)
        assertNull(exact.truncatedBy)
        assertEquals("alpha\nbeta\n", exact.content)
        assertEquals(2, exact.totalLines)
        assertEquals(2, exact.outputLines)

        val byLines = truncateHead("one\ntwo\nthree\n", maxLines = 2, maxBytes = 100)
        assertTrue(byLines.truncated)
        assertEquals(TruncatedBy.LINES, byLines.truncatedBy)
        assertEquals("one\ntwo", byLines.content)
        assertEquals(3, byLines.totalLines)
        assertEquals(2, byLines.outputLines)

        val byBytes = truncateHead("界界\n第三行\n", maxLines = 10, maxBytes = 7)
        assertTrue(byBytes.truncated)
        assertEquals(TruncatedBy.BYTES, byBytes.truncatedBy)
        assertEquals("界界", byBytes.content)
        assertEquals(6, byBytes.outputBytes)

        val overlongFirstLine = truncateHead("abcdefg\nhi", maxLines = 10, maxBytes = 4)
        assertTrue(overlongFirstLine.truncated)
        assertTrue(overlongFirstLine.firstLineExceedsLimit)
        assertEquals(TruncatedBy.BYTES, overlongFirstLine.truncatedBy)
        assertEquals("", overlongFirstLine.content)
    }

    @Test
    fun validateRejectsInvalidArgumentsAndAcceptsNullOptionals() {
        val tool = ReadTool(WorkspaceReadOperations { error("unused") })
        val properties = tool.definition.parameters.getValue("properties").jsonObject
        for (parameter in listOf("offset", "limit")) {
            val schema = properties.getValue(parameter).jsonObject
            assertEquals(listOf("integer", "null"), schema.getValue("type").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(Int.MAX_VALUE.toString(), schema.getValue("maximum").jsonPrimitive.content)
        }

        assertNotNull(tool.validate(buildJsonObject {}))
        assertNotNull(tool.validate(buildJsonObject { put("path", "") }))
        assertNotNull(tool.validate(buildJsonObject { put("path", "a\u0000b") }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("unknown", true)
        }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("offset", 0)
        }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("offset", "2")
        }))
        assertNotNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("limit", 0)
        }))
        assertNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("offset", JsonNull)
            put("limit", JsonNull)
        }))
        assertNull(tool.validate(buildJsonObject {
            put("path", "a.txt")
            put("offset", 2)
            put("limit", 10)
        }))
    }

    @Test
    fun readToolDecodesSplitUtf8ChunksAndAppliesLineBudgets() = runTest {
        val text = "第一行😀\n第二行界\n第三行\n"
        val stream = ChunkedByteStream(text.encodeToByteArray(), chunkSize = 2)
        val tool = ReadTool(
            operations = WorkspaceReadOperations { OpenReadResult.Opened("notes.txt", stream) },
            maxLines = 2,
            maxBytes = 1024,
        )

        val result = runSingleRead(tool, buildJsonObject { put("path", "notes.txt") })
        assertNull(result.failure)
        assertEquals(
            "第一行😀\n第二行界\n\n[Showing lines 1-2 of 3. Use offset=3 to continue.]",
            result.content.single().text,
        )
        assertTrue(stream.closed)

        val details = decodeDetails(result)
        assertEquals("notes.txt", details.path)
        assertEquals(3, details.totalLines)
        assertEquals(1, details.startLine)
        assertEquals(2, details.endLine)
        assertEquals(TruncatedBy.LINES, details.truncation?.truncatedBy)
    }

    @Test
    fun readToolEnforcesByteBudgetAndOverlongFirstLineNotice() = runTest {
        val text = "1234567890\nshort\n"
        val tool = ReadTool(
            operations = WorkspaceReadOperations {
                OpenReadResult.Opened("big.txt", ChunkedByteStream(text.encodeToByteArray(), chunkSize = 3))
            },
            maxLines = 10,
            maxBytes = 5,
        )

        val firstLineResult = runSingleRead(tool, buildJsonObject { put("path", "big.txt") })
        assertNull(firstLineResult.failure)
        assertEquals("[Line 1 is 10B, exceeds 5B limit.]", firstLineResult.content.single().text)
        assertTrue(decodeDetails(firstLineResult).truncation?.firstLineExceedsLimit == true)

        val secondLineResult = runSingleRead(
            tool,
            buildJsonObject {
                put("path", "big.txt")
                put("offset", 2)
            },
        )
        assertNull(secondLineResult.failure)
        assertEquals("short", secondLineResult.content.single().text)
    }

    @Test
    fun reportsTrailingNewlineTruncationWithoutSuggestingAnOutOfRangeOffset() = runTest {
        val text = "a\nb\n"
        val expected = truncateHead(text, maxLines = 2, maxBytes = 3)
        assertTrue(expected.truncated)
        assertEquals(TruncatedBy.BYTES, expected.truncatedBy)
        assertEquals(4, expected.totalBytes)
        assertEquals(3, expected.outputBytes)

        val tool = ReadTool(
            operations = WorkspaceReadOperations {
                OpenReadResult.Opened("lines.txt", ChunkedByteStream(text.encodeToByteArray(), chunkSize = 1))
            },
            maxLines = 2,
            maxBytes = 3,
        )
        val result = runSingleRead(tool, buildJsonObject { put("path", "lines.txt") })

        assertNull(result.failure)
        assertEquals("a\nb", result.content.single().text)
        assertEquals(expected, decodeDetails(result).truncation)
    }

    @Test
    fun preservesReadErrorsAndClassifiesCloseFailures() = runTest {
        for (invalidUtf8 in listOf(false, true)) {
            val stream = object : ByteReadStream {
                override suspend fun readChunk(): ByteArray? =
                    if (invalidUtf8) byteArrayOf(0xFF.toByte()) else null

                override suspend fun close() = error("Failed to close fixture")
            }
            val tool = ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("test.txt", stream) })
            val result = runSingleRead(tool, buildJsonObject { put("path", "test.txt") })

            assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(result).errorCode)
            val message = if (invalidUtf8) "File 'test.txt' is not valid UTF-8 text" else "Failed to close fixture"
            assertEquals(message, result.failure?.message)
        }
    }

    @Test
    fun readToolHandlesEmptyFilesUserLimitAndInvalidUtf8AndClosesStreamOnCancel() = runTest {
        val emptyResult = runSingleRead(
            ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("empty.txt", ChunkedByteStream(ByteArray(0), 4)) }),
            buildJsonObject { put("path", "empty.txt") },
        )
        assertNull(emptyResult.failure)
        assertEquals("", emptyResult.content.single().text)
        assertEquals(0, decodeDetails(emptyResult).totalLines)

        val outOfRangeEmpty = runSingleRead(
            ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("empty.txt", ChunkedByteStream(ByteArray(0), 4)) }),
            buildJsonObject {
                put("path", "empty.txt")
                put("offset", 2)
            },
        )
        assertEquals(ToolFailure.Kind.INVALID_ARGUMENTS, outOfRangeEmpty.failure?.kind)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, decodeDetails(outOfRangeEmpty).errorCode)

        val limited = runSingleRead(
            ReadTool(WorkspaceReadOperations {
                OpenReadResult.Opened("lines.txt", ChunkedByteStream("a\nb\nc\nd\n".encodeToByteArray(), 2))
            }),
            buildJsonObject {
                put("path", "lines.txt")
                put("offset", 2)
                put("limit", 2)
            },
        )
        assertNull(limited.failure)
        assertEquals("b\nc\n\n[1 more lines in file. Use offset=4 to continue.]", limited.content.single().text)

        val invalidUtf8Stream = ChunkedByteStream(byteArrayOf(0x61, 0xF0.toByte(), 0x28), chunkSize = 2)
        val invalidUtf8 = runSingleRead(
            ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("bin.dat", invalidUtf8Stream) }),
            buildJsonObject { put("path", "bin.dat") },
        )
        assertEquals(ToolFailure.Kind.EXECUTION, invalidUtf8.failure?.kind)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(invalidUtf8).errorCode)
        assertTrue(invalidUtf8Stream.closed)

        val truncatedUtf8Stream = ChunkedByteStream(byteArrayOf(0xE4.toByte(), 0xB8.toByte()), chunkSize = 1)
        val truncatedUtf8 = runSingleRead(
            ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("eof.dat", truncatedUtf8Stream) }),
            buildJsonObject { put("path", "eof.dat") },
        )
        assertEquals(ToolFailure.Kind.EXECUTION, truncatedUtf8.failure?.kind)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(truncatedUtf8).errorCode)
        assertTrue(truncatedUtf8Stream.closed)

        val started = CompletableDeferred<Unit>()
        var cancelledClosed = false
        val blockingStream = object : ByteReadStream {
            override suspend fun readChunk(): ByteArray? {
                started.complete(Unit)
                awaitCancellation()
            }

            override suspend fun close() {
                cancelledClosed = true
                error("Failed to close cancelled fixture")
            }
        }
        val blockingTool = ReadTool(WorkspaceReadOperations { OpenReadResult.Opened("slow.txt", blockingStream) })
        val provider = ModelProvider {
            flowOf(
                ModelEvent.Finished(
                    Message.Assistant(
                        listOf(ContentBlock.ToolCall("call-slow", "read", buildJsonObject { put("path", "slow.txt") })),
                        StopReason.ToolUse,
                    ),
                ),
            )
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), ToolRegistry(listOf(blockingTool)))
        val run = assertIs<PromptResult.Accepted>(runner.prompt("cancel test")).run
        started.await()
        val aborted = assertNotNull(runner.abortAndJoin(run.id))
        assertEquals(RunStopReason.Cancelled, aborted.reason)
        assertEquals(ToolFailure.Kind.CANCELLED, aborted.messages.filterIsInstance<Message.ToolResult>().single().failure?.kind)
        assertTrue(cancelledClosed)
    }

    @Test
    fun agentRunnerFeedsBackStructuredReadDetailsAndPolicyErrors() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            when (requests.size) {
                1 -> flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(
                                ContentBlock.ToolCall(
                                    id = "call-1",
                                    name = "read",
                                    arguments = buildJsonObject {
                                        put("path", "doc.txt")
                                        put("offset", 1)
                                        put("limit", 1)
                                    },
                                ),
                                ContentBlock.ToolCall(
                                    id = "call-2",
                                    name = "read",
                                    arguments = buildJsonObject { put("path", "../secret.txt") },
                                ),
                            ),
                            StopReason.ToolUse,
                        ),
                    ),
                )
                else -> flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(listOf(ContentBlock.Text("done")), StopReason.Stop),
                    ),
                )
            }
        }

        val operations = WorkspaceReadOperations { path ->
            when (path) {
                "doc.txt" -> OpenReadResult.Opened("doc.txt", ChunkedByteStream("first\nsecond\n".encodeToByteArray(), 3))
                else -> OpenReadResult.Rejected(ToolErrorCode.POLICY_DENIED, "Path '$path' escapes workspace")
            }
        }
        val registry = WorkspaceTools.readOnlyRegistry(operations)
        assertEquals(listOf("read"), registry.definitions.map { it.name })

        val runner = AgentRunner(this, provider, ModelId("test", "model"), registry)
        val run = assertIs<PromptResult.Accepted>(runner.prompt("Read doc")).run
        val result = run.awaitResult()
        assertEquals(RunStopReason.Completed, result.reason)
        assertEquals(2, requests.size)

        val feedback = requests[1].messages.filterIsInstance<Message.ToolResult>()
        assertEquals(listOf("call-1", "call-2"), feedback.map { it.toolCallId })
        assertFalse(feedback[0].isError)
        assertEquals("first\n\n[1 more lines in file. Use offset=2 to continue.]", feedback[0].content.single().text)
        assertEquals(2, Json.decodeFromJsonElement<ReadToolDetails>(feedback[0].details!!).totalLines)

        assertTrue(feedback[1].isError)
        assertEquals(ToolFailure.Kind.EXECUTION, feedback[1].failure?.kind)
        assertEquals(ToolErrorCode.POLICY_DENIED, Json.decodeFromJsonElement<ReadToolDetails>(feedback[1].details!!).errorCode)
    }

    private suspend fun CoroutineScope.runSingleRead(tool: ReadTool, arguments: JsonObject): Message.ToolResult {
        var turn = 0
        val provider = ModelProvider {
            turn++
            if (turn == 1) {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("call-1", "read", arguments)),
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

    private fun decodeDetails(result: Message.ToolResult): ReadToolDetails =
        Json.decodeFromJsonElement(result.details!!)
}

private class ChunkedByteStream(
    private val bytes: ByteArray,
    private val chunkSize: Int,
) : ByteReadStream {
    private var offset = 0
    var closed = false
        private set

    override suspend fun readChunk(): ByteArray? {
        if (offset >= bytes.size) return null
        val end = minOf(offset + chunkSize, bytes.size)
        return bytes.copyOfRange(offset, end).also { offset = end }
    }

    override suspend fun close() {
        closed = true
    }
}
