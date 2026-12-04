package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionLogTest {
    @Test
    fun restoresASelectedBranchAndContinuesFromAnEarlierEntryOrNewRoot() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val empty = log.snapshot()
        assertNull(log.activeLeaf())
        val question = log.append(empty.position, "question", 10, Message.User("你好 😀"))
        val answer = log.append(question, "answer", 11, Message.User("first branch"))
        val fork = log.setLeaf(answer, "question")
        val other = log.append(fork, "other", 12, Message.User("second branch"))
        val selected = log.setLeaf(other, "answer")
        assertEquals(SessionPosition(5, "answer"), selected)

        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        val snapshot = reopened.snapshot()
        assertEquals(empty.header, snapshot.header)
        assertEquals(selected, snapshot.position)
        assertEquals(listOf(1L, 2L, 4L), snapshot.entries.map { it.seq })
        assertEquals(listOf("question", "answer"), snapshot.activeBranch.map { it.id })
        assertEquals(snapshot.activeBranch.last(), reopened.activeLeaf())
        assertEquals(Message.User("你好 😀"), snapshot.activeBranch.first().payload)
        assertTrue(empty.entries.isEmpty())

        val branch = reopened.setLeaf(selected, "other")
        val continuation = reopened.append(branch, "follow-up", 13, Message.User("next"))
        assertEquals(listOf("question", "other", "follow-up"), reopened.snapshot().activeBranch.map { it.id })
        val reset = reopened.setLeaf(continuation, null)
        assertNull(reopened.activeLeaf())
        val emptyBranch = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        assertEquals(reset, emptyBranch.position)
        assertTrue(emptyBranch.activeBranch.isEmpty())

        val newRoot = reopened.append(reset, "root2", 14, Message.User("new root"))
        val restarted = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        assertEquals(SessionPosition(9, "root2"), newRoot)
        assertEquals(listOf("root2"), restarted.activeBranch.map { it.id })
        assertNull(restarted.activeBranch.single().parentId)
        assertEquals(5, restarted.entries.size)
    }

    @Test
    fun rejectsStalePositionsDuplicateEntriesAndMissingLeaves() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val original = log.snapshot().position
        val current = log.append(original, "kept", 10, Message.User("kept"))
        val bytes = storage.bytes

        assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
            log.append(original, "stale-seq", 11, Message.User("stale"))
        }.code)
        assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
            log.setLeaf(current.copy(leafId = null), null)
        }.code)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.append(current, "kept", 11, Message.User("duplicate"))
        }.code)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.setLeaf(current, "missing")
        }.code)
        assertContentEquals(bytes, storage.bytes)
        assertEquals(current, log.snapshot().position)
    }

    @Test
    fun repairsUtf8AndValidJsonTailsOnlyWhenThereIsNoLf() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val position = log.append(log.snapshot().position, "kept", 10, Message.User("kept"))
        val complete = storage.bytes
        val tails = listOf(
            recordLine(entry(seq = 2, id = "uncommitted", parentId = "kept")).dropLast(1).encodeToByteArray(),
            """{"payload":"前缀""".encodeToByteArray() + byteArrayOf(0xf0.toByte(), 0x9f.toByte()),
        )

        for (tail in tails) {
            storage.bytes = complete + tail
            val repaired = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
            assertEquals(tail.size.toLong(), repaired.discardedTailBytes)
            assertEquals(position, repaired.log.snapshot().position)
            assertContentEquals(complete, storage.bytes)
        }
        val clean = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(0L, clean.discardedTailBytes)
        assertEquals(SessionPosition(2, "next"), clean.log.append(position, "next", 11, Message.User("next")))
    }

    @Test
    fun returnsReadOnlyPrefixAndPreservesBytesForCorruptCompleteRecords() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val position = log.append(log.snapshot().position, "kept", 10, Message.User("kept"))
        val complete = storage.bytes
        val corruptRecords = listOf(
            "bad-json\n".encodeToByteArray(),
            byteArrayOf(0xc3.toByte(), 10),
            recordLine(entry(2, "kept", "kept")).encodeToByteArray(),
            recordLine(entry(3, "gap", "kept")).encodeToByteArray(),
            recordLine(entry(2, "parent", null)).encodeToByteArray(),
            recordLine(SessionRecord.SetLeaf(2, "missing")).encodeToByteArray(),
            recordLine(log.snapshot().header).encodeToByteArray(),
            recordLine(entry(2, "unknown", "kept")).replace("\"message\"", "\"future\"").encodeToByteArray(),
        )

        for (record in corruptRecords) {
            val damaged = complete + record + recordLine(entry(2, "later", "kept")).encodeToByteArray() + byteArrayOf(42)
            storage.bytes = damaged
            val opened = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(3L, opened.line)
            assertEquals(log.snapshot(), opened.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
        assertEquals(position, log.snapshot().position)
    }

    @Test
    fun rejectsInvalidJsonLiteralsBeforeAppendingStructuredMessages() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
        val position = log.appendToolIntent(log.snapshot().position, "intent", 10, assistant)
        val original = log.snapshot()
        val bytes = storage.bytes
        val invalid = Json.parseToJsonElement("""{"nested":[bare]}""") as JsonObject
        val invalidArray = invalid.getValue("nested") as JsonArray
        val invalidAssistant = assistant.copy(content = listOf(call.copy(arguments = invalid)))
        val invalidResult = Message.ToolResult("call", "read", emptyList(), details = invalid)

        for (message in listOf(
            invalidAssistant,
            invalidResult,
            invalidResult.copy(details = invalidArray),
            invalidResult.copy(details = invalidArray.single()),
        )) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.append(position, "invalid", 11, message)
            }.code)
        }
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolIntent(position, "invalid-intent", 11, invalidAssistant)
        }.code)
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolResult(position, "invalid-result", 11, "intent", invalidResult)
        }.code)
        assertEquals(original, log.snapshot())
        assertContentEquals(bytes, storage.bytes)

        val validDetails = Json.parseToJsonElement("""[null,true,false,-1.25,"bare"]""")
        val validResult = invalidResult.copy(details = validDetails)
        log.appendToolResult(position, "valid-result", 12, "intent", validResult)
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(assistant, validResult), reopened.project().messages)
    }

    @Test
    fun preservesCorruptRecordsAndTailsWhenStructuredJsonContainsInvalidLiterals() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        log.append(log.snapshot().position, "kept", 10, Message.User("kept"))
        val original = log.snapshot()
        val complete = storage.bytes
        val arguments = Json.parseToJsonElement("""{"nested":["bare"]}""") as JsonObject
        val details = arguments.getValue("nested") as JsonArray
        val messages = listOf(
            Message.Assistant(listOf(ContentBlock.ToolCall("call", "read", arguments)), StopReason.ToolUse),
            Message.ToolResult("call", "read", emptyList(), details = details),
            Message.ToolResult("call", "read", emptyList(), details = details.single()),
        )
        for (message in messages) {
            val record = entry(2, "invalid", "kept").copy(payload = message)
            val malformed = recordLine(record).replace("\"bare\"", "bare")
            val damaged = complete + malformed.encodeToByteArray() + "partial".encodeToByteArray()
            storage.bytes = damaged
            val opened = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(3L, opened.line)
            assertEquals(original, opened.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }

    @Test
    fun reportsFutureVersionAndIncompleteHeaderWithoutChangingEitherFile() = runTest {
        val storage = MemorySessionStorage()
        val future = """{"type":"header","schemaVersion":2,"futureMetadata":true}""" + "\npartial"
        storage.bytes = future.encodeToByteArray()
        assertEquals(SessionOpenResult.UnsupportedVersion(2), SessionLog.open(storage))
        assertContentEquals(future.encodeToByteArray(), storage.bytes)

        val partial = """{"type":"header","schemaVersion":1""".encodeToByteArray()
        storage.bytes = partial
        val opened = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
        assertEquals(1L, opened.line)
        assertNull(opened.validPrefix)
        assertContentEquals(partial, storage.bytes)
    }

    @Test
    fun preservesToolMessagesAndDoesNotRetainCallerOwnedListsOrJson() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val values = mutableListOf<JsonElement>(JsonPrimitive("first"))
        val arguments = JsonObject(mutableMapOf("paths" to JsonArray(values)))
        val blocks = mutableListOf<ContentBlock>(ContentBlock.ToolCall("call", "read", arguments))
        val assistant = Message.Assistant(blocks, StopReason.ToolUse)
        val requested = log.append(log.snapshot().position, "assistant", 10, assistant)
        val result = Message.ToolResult("call", "read", listOf(ContentBlock.Text("data")))
        val older = log.append(requested, "older-result", 11, result)
        assertFalse("durationMs" in storage.bytes.decodeToString())
        val latest = result.copy(durationMs = 0)
        log.append(older, "timed-result", 12, latest)
        val written = log.snapshot()

        values += JsonPrimitive("mutated")
        blocks.clear()

        val writtenAssistant = assertIs<Message.Assistant>(written.entries.first().payload)
        val call = assertIs<ContentBlock.ToolCall>(writtenAssistant.content.single())
        assertEquals(JsonArray(listOf(JsonPrimitive("first"))), call.arguments["paths"])
        assertEquals(written, log.snapshot())
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        assertEquals(written, reopened)
        assertEquals(listOf(result, latest), reopened.entries.drop(1).map { it.payload })
    }

    @Test
    fun persistsTypedToolEntriesWithCompleteMessagesAndFrozenPayloads() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val fileArgument = mutableMapOf<String, JsonElement>("path" to JsonPrimitive("原文.txt"))
        val call = ContentBlock.ToolCall("call", "read", JsonObject(fileArgument))
        val blocks = mutableListOf(ContentBlock.Text("Reading the file"), ContentBlock.Thinking("plan"), call)
        val assistant = Message.Assistant(blocks, StopReason.Stop, Usage(outputTokens = 3))
        val intent = log.appendToolIntent(log.snapshot().position, "intent", 10, assistant)
        val stableCall = call.copy(arguments = JsonObject(fileArgument.toMap()))
        val stableAssistant = assistant.copy(content = listOf(blocks[0], blocks[1], stableCall))
        blocks.clear()
        fileArgument["path"] = JsonPrimitive("changed.txt")

        val fragments = mutableListOf(ContentBlock.Text("contents"))
        val counts = mutableListOf<JsonElement>(JsonPrimitive(1))
        val details = JsonObject(mapOf("counts" to JsonArray(counts)))
        val result = Message.ToolResult(call.id, call.name, fragments, details, durationMs = 0)
        val finished = log.appendToolResult(intent, "result", 11, "intent", result)
        fragments.clear()
        counts.clear()

        val bytes = storage.bytes.decodeToString()
        assertTrue("\"kind\":\"tool_intent\"" in bytes)
        assertTrue("\"kind\":\"tool_result\"" in bytes)
        assertTrue("\"intentId\":\"intent\"" in bytes)
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot()
        assertEquals(finished, reopened.position)
        assertEquals(log.snapshot(), reopened)
        assertEquals(listOf(Kind.TOOL_INTENT, Kind.TOOL_RESULT), reopened.activeBranch.map { it.kind })
        assertEquals(stableAssistant, reopened.activeBranch.first().payload)
        assertEquals(
            result.copy(
                content = listOf(ContentBlock.Text("contents")),
                details = JsonObject(mapOf("counts" to JsonArray(listOf(JsonPrimitive(1))))),
            ),
            reopened.activeBranch.last().payload,
        )
    }

    @Test
    fun rejectsInvalidIntentsAndUnmatchedResultsWithoutAdvancingTheLog() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val empty = log.snapshot()
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
        val header = storage.bytes
        for (invalid in listOf(
            assistant.copy(content = emptyList()),
            assistant.copy(content = listOf(call, call)),
            assistant.copy(content = listOf(call.copy(id = " "))),
            assistant.copy(content = listOf(call.copy(name = " "))),
            assistant.copy(stopReason = StopReason.Length),
            assistant.copy(stopReason = StopReason.Aborted),
        )) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendToolIntent(empty.position, "intent", 10, invalid)
            }.code)
        }
        assertContentEquals(header, storage.bytes)
        assertEquals(empty, log.snapshot())

        val intent = log.appendToolIntent(empty.position, "intent", 10, assistant)
        val result = Message.ToolResult(call.id, call.name, listOf(ContentBlock.Text("contents")))
        val saved = storage.bytes
        for ((intentId, invalid) in listOf(
            "other" to result,
            "intent" to result.copy(toolCallId = "other"),
            "intent" to result.copy(toolName = "other"),
        )) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendToolResult(intent, "result", 11, intentId, invalid)
            }.code)
        }
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.append(intent, "legacy-result", 11, result)
        }.code)
        assertContentEquals(saved, storage.bytes)
        assertEquals(intent, log.snapshot().position)

        val finished = log.appendToolResult(intent, "result", 11, "intent", result)
        val confirmed = storage.bytes
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolResult(finished, "duplicate", 12, "intent", result)
        }.code)
        assertContentEquals(confirmed, storage.bytes)

        val fork = log.setLeaf(finished, "intent")
        val nextTurn = log.append(fork, "next-turn", 12, Message.User("continue"))
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            log.appendToolResult(nextTurn, "late-result", 13, "intent", result)
        }.code)
        assertEquals(nextTurn, log.snapshot().position)
    }

    @Test
    fun completeRecordsWithInvalidToolMetadataKeepTheFileAndValidPrefix() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        log.appendToolIntent(log.snapshot().position, "intent", 10, Message.Assistant(listOf(call), StopReason.ToolUse))
        val prefix = log.snapshot()
        val complete = storage.bytes
        val result = Message.ToolResult(call.id, call.name, emptyList())
        val valid = SessionRecord.Entry(2, "result", "intent", 11, Kind.TOOL_RESULT, result, "intent")

        for (invalid in listOf(
            valid.copy(intentId = null),
            valid.copy(intentId = "unknown"),
            valid.copy(payload = Message.User("wrong payload")),
            valid.copy(kind = Kind.MESSAGE, intentId = null),
            valid.copy(kind = Kind.MESSAGE, payload = Message.User("unexpected reference")),
            valid.copy(kind = Kind.TOOL_INTENT, intentId = null),
        )) {
            val damaged = complete + (recordLine(invalid) + "partial").encodeToByteArray()
            storage.bytes = damaged
            val reopened = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(3L, reopened.line)
            assertEquals(prefix, reopened.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }

    @Test
    fun leavesAnUncertainWriteUnpublishedUntilTheFileIsReopened() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val empty = log.snapshot()
        storage.failAfterBytes = 7

        val failure = assertFailsWith<SessionLogException> {
            log.append(empty.position, "failed", 10, Message.User("partial"))
        }
        assertEquals(Code.IO, failure.code)
        assertEquals(empty, log.snapshot())
        assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
            log.append(empty.position, "retry", 11, Message.User("must reopen"))
        }.code)

        val recovered = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage))
        assertEquals(7L, recovered.discardedTailBytes)
        assertEquals(empty, recovered.log.snapshot())
        assertEquals(SessionPosition(1, "retry"), recovered.log.append(empty.position, "retry", 11, Message.User("ok")))
    }

    @Test
    fun competingWriteConflictsAndCancellationKeepsAStartedCommitConsistent() = runTest {
        val storage = MemorySessionStorage()
        val log = newLog(storage)
        val empty = log.snapshot()
        val entering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        storage.beforeAction = {
            entering.complete(Unit)
            release.await()
        }
        val writing = launch { log.append(empty.position, "kept", 10, Message.User("committing")) }
        entering.await()
        try {
            assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
                log.setLeaf(empty.position, null)
            }.code)
            writing.cancel()
        } finally {
            release.complete(Unit)
        }
        writing.join()
        assertTrue(writing.isCancelled)
        val committed = log.snapshot()
        assertEquals(SessionPosition(1, "kept"), committed.position)
        assertEquals(committed, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.snapshot())
    }

    private suspend fun newLog(storage: SessionStorage) = SessionLog.create(storage, "session-1", "工作区", 1)

    private fun entry(seq: Long, id: String, parentId: String?) =
        SessionRecord.Entry(seq, id, parentId, 10, SessionRecord.Kind.MESSAGE, Message.User("entry"))

    private fun recordLine(record: SessionRecord): String = Json.encodeToString<SessionRecord>(record) + "\n"
}

internal class MemorySessionStorage : SessionStorage {
    private val mutex = Mutex()
    private var content: ByteArray? = null
    var failAfterBytes: Int? = null
    var beforeAction: suspend () -> Unit = {}
    var bytes: ByteArray
        get() = checkNotNull(content)
        set(value) { content = value }

    override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
        if (!mutex.tryLock()) throw SessionLogException(Code.CONFLICT, "The session file is locked.")
        try {
            if (create) {
                if (content != null) throw SessionLogException(Code.ALREADY_EXISTS, "The file exists.")
                bytes = ByteArray(0)
            } else if (content == null) {
                throw SessionLogException(Code.NOT_FOUND, "The file was not found.")
            }
            beforeAction()
            return action(object : SessionFile {
                private var cursor = 0
                override val size: Long get() = bytes.size.toLong()

                override fun read(buffer: ByteArray): Int {
                    if (cursor == bytes.size) return -1
                    val count = minOf(17, buffer.size, bytes.size - cursor)
                    bytes.copyInto(buffer, 0, cursor, cursor + count)
                    cursor += count
                    return count
                }

                override fun append(bytes: ByteArray) {
                    val limit = failAfterBytes
                    if (limit != null) {
                        failAfterBytes = null
                        this@MemorySessionStorage.bytes += bytes.copyOf(limit)
                        throw SessionLogException(Code.IO, "Simulated partial append.")
                    }
                    this@MemorySessionStorage.bytes += bytes
                }

                override fun truncate(size: Long) {
                    bytes = bytes.copyOf(size.toInt())
                }
            })
        } finally {
            mutex.unlock()
        }
    }
}
