package pi.cli

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.runtime.AgentSession
import pi.runtime.CompactionResult
import pi.session.ContextBudget
import pi.session.JvmSessionStorage
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind
import pi.session.SessionSnapshot

class SessionModeTest {
    @Test
    fun continuesAPrintSessionInANewJsonProcessWithTheSameHeaderAndToolHistory() = withTempDirectory { workspace ->
        val file = workspace.resolve("session 笔记.jsonl")
        Files.writeString(workspace.resolve("note.txt"), "持久结果🙂")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(toolCall("read-1", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                1 -> exchange.respondSse(delta("第一轮"), finish())
                2 -> exchange.respondSse(delta("继续"), finish())
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val base = sessionArgs(workspace, fixture)
            val first = runCliProcess("-p", *base, "--new-session", file.fileName.toString(), "读取项目文件")
            assertEquals(ProcessResult(0, "第一轮\n", ""), first)
            val before = readSnapshot(file)
            UUID.fromString(before.header.sessionId)
            assertEquals(listOf(Kind.MESSAGE, Kind.TOOL_INTENT, Kind.TOOL_RESULT, Kind.MESSAGE, Kind.RUN_END), before.entries.map { it.kind })
            assertEquals(before.entries[1].id, before.entries[2].intentId)
            Files.delete(workspace.resolve("note.txt"))

            val next = runCliProcess("--mode", "json", *base, "--session", file.toString(), "接着回答")
            assertEquals(0, next.code, next.stderr)
            assertEquals("", next.stderr)
            val records = next.jsonRecords()
            val header = records.first()
            assertEquals("session", header.string("type"))
            assertEquals(3L, header.getValue("version").jsonPrimitive.long)
            assertEquals(before.header.sessionId, header.string("id"))
            assertEquals(Instant.ofEpochMilli(before.header.createdAtMs), Instant.parse(header.string("timestamp")))
            assertEquals(workspace.toRealPath().toString(), header.string("cwd"))
            assertEquals("agent_start", records[1].string("type"))
            assertEquals(listOf("user", "assistant"), records.first { it.string("type") == "agent_end" }
                .getValue("messages").jsonArray.map { it.jsonObject.string("role") })
            assertEquals("agent_settled", records.last().string("type"))

            assertEquals(3, fixture.requests.size)
            val replay = fixture.requests.last().body.messages()
            assertEquals(listOf("user", "assistant", "tool", "assistant", "user"), replay.map { it.string("role") })
            assertEquals("读取项目文件", replay[0].string("content"))
            assertEquals("read-1", replay[2].string("tool_call_id"))
            assertEquals("持久结果🙂", replay[2].string("content"))
            assertEquals("第一轮", replay[3].string("content"))
            assertEquals("接着回答", replay[4].string("content"))
            val after = readSnapshot(file)
            assertEquals(before.header, after.header)
            assertEquals(before.entries, after.entries.dropLast(3))
            assertEquals(listOf(Message.User("接着回答"), answer("继续")), after.entries.dropLast(1).takeLast(2).map { it.payload })
        }
    }

    @Test
    fun resumesTheSyncedPromptAfterTheCliProcessIsForciblyTerminated() = withTempDirectory { workspace ->
        val file = workspace.resolve("session.jsonl")
        val streaming = CountDownLatch(1)
        val stopFixture = CountDownLatch(1)
        ChatFixture { index, exchange ->
            if (index == 0) {
                exchange.beginSse()
                exchange.responseBody.use { output ->
                    output.write("data: ${delta("partial draft")}\n\n".encodeToByteArray())
                    output.flush()
                    streaming.countDown()
                    stopFixture.await(20, SECONDS)
                }
            } else {
                exchange.respondSse(delta("continued"), finish())
            }
        }.use { fixture ->
            val base = sessionArgs(workspace, fixture)
            val process = cliProcessBuilder("-p", *base, "--new-session", file.toString(), "Commit this prompt")
                .redirectOutput(workspace.resolve("first.stdout").toFile())
                .redirectError(workspace.resolve("first.stderr").toFile())
                .start()
            try {
                assertTrue(streaming.await(15, SECONDS), "The CLI did not start the SSE request")
                assertTrue(process.isAlive)
                process.destroyForcibly()
                assertTrue(process.waitFor(5, SECONDS))
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(5, SECONDS)) { "The interrupted CLI did not exit" }
                }
                stopFixture.countDown()
            }
            val retained = readSnapshot(file)
            assertEquals(Message.User("Commit this prompt"), retained.entries.single().payload)
            val resumed = runCliProcess("-p", *base, "--session", file.toString(), "Continue after interruption")
            assertEquals(0, resumed.code, resumed.stderr)
            assertEquals("continued\n", resumed.stdout)
            assertTrue(resumed.stderr.contains("OUTCOME_UNKNOWN"))
            val recoveredRequest = fixture.requests.last().body.messages()
            assertEquals(listOf("user", "user"), recoveredRequest.map { it.string("role") })
            assertEquals(listOf("Commit this prompt", "Continue after interruption"), recoveredRequest.map { it.string("content") })
            val after = readSnapshot(file)
            assertEquals(retained.header, after.header)
            assertEquals(retained.entries, after.entries.dropLast(3))
            assertEquals(answer("continued"), after.entries.dropLast(1).last().payload)
        }
    }

    @Test
    fun reportsAnUnconfirmedCallAndRepairsTheTailWithoutRepeatingTheTool() = withTempDirectory { workspace ->
        val file = workspace.resolve("session.jsonl")
        val tail = """{"type":"entry","payload":"半""".encodeToByteArray()
        val previousEntries = runBlocking {
            val log = SessionLog.create(JvmSessionStorage(file), UUID.randomUUID().toString(), workspace.toRealPath().toString(), 123)
            val oldRoot = log.append(log.snapshot().position, "inactive-user", 124, Message.User("inactive branch"))
            val empty = log.setLeaf(oldRoot, null)
            val user = log.append(empty, "active-user", 125, Message.User("active branch"))
            val calls = listOf(
                ContentBlock.ToolCall("confirmed", "read", buildJsonObject { put("path", "read.txt") }),
                ContentBlock.ToolCall("interrupted", "write", buildJsonObject {
                    put("path", "should-not-exist.txt")
                    put("content", "fixture side effect")
                }),
            )
            val intent = log.appendToolIntent(user, "intent", 126, Message.Assistant(calls, StopReason.ToolUse))
            val confirmed = Message.ToolResult("confirmed", "read", listOf(ContentBlock.Text("recorded result")))
            log.appendToolResult(intent, "result", 127, "intent", confirmed)
            log.snapshot().entries
        }
        Files.write(file, tail, APPEND)

        ChatFixture { _, exchange -> exchange.respondSse(delta("已恢复"), finish()) }.use { fixture ->
            val base = sessionArgs(workspace, fixture)
            val result = runCliProcess("--mode", "json", *base, "--session", file.fileName.toString(), "恢复")
            assertEquals(0, result.code, result.stderr)
            assertEquals("", result.stderr)
            val records = result.jsonRecords()
            assertEquals(listOf("session", "session_recovery", "agent_start"), records.take(3).map { it.string("type") })
            val recovery = records[1]
            assertEquals(tail.size.toLong(), recovery.getValue("discardedTailBytes").jsonPrimitive.long)
            val unknown = recovery.getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
            assertEquals(setOf("assistantEntryId", "toolCallId", "toolName", "outcome"), unknown.keys)
            assertEquals("intent", unknown.string("assistantEntryId"))
            assertEquals("interrupted", unknown.string("toolCallId"))
            assertEquals("write", unknown.string("toolName"))
            assertEquals("OUTCOME_UNKNOWN", unknown.string("outcome"))
            assertFalse(records.any { it.string("type").startsWith("tool_execution_") })
            val request = fixture.requests.single().body
            assertEquals(listOf("read", "ls", "find", "grep"), request.getValue("tools").jsonArray.map {
                it.jsonObject.getValue("function").jsonObject.string("name")
            })
            val messages = request.messages()
            assertEquals(listOf("user", "assistant", "tool", "tool", "user"), messages.map { it.string("role") })
            assertEquals("active branch", messages.first().string("content"))
            assertEquals(listOf("confirmed", "interrupted"), messages.subList(2, 4).map { it.string("tool_call_id") })
            assertEquals("recorded result", messages[2].string("content"))
            assertEquals("No tool result was recorded. The outcome is unknown.", messages[3].string("content"))
            assertEquals("恢复", messages.last().string("content"))
            assertEquals("agent_settled", records.last().string("type"))

            val saved = readSnapshot(file)
            assertEquals(previousEntries, saved.entries.dropLast(3))
            assertEquals(listOf(Message.User("恢复"), answer("已恢复")), saved.entries.dropLast(1).takeLast(2).map { it.payload })
            val print = runCliProcess("-p", *base, "--session", file.fileName.toString(), "--allow-write", "再继续")
            assertEquals(ProcessResult(
                0,
                "已恢复\n",
                "kmp-pi: The resumed session has 1 unconfirmed tool call(s) (OUTCOME_UNKNOWN).\n",
            ), print)
            assertTrue(fixture.requests.last().body.getValue("tools").jsonArray.any {
                it.jsonObject.getValue("function").jsonObject.string("name") == "write"
            })
            assertFalse(Files.exists(workspace.resolve("should-not-exist.txt")))
        }
    }

    @Test
    fun restoresCompactedHistoryAndReportsUnconfirmedCallsFromBeforeTheCut() = withTempDirectory { workspace ->
        val file = workspace.resolve("compacted.jsonl")
        val confirmed = ContentBlock.ToolCall("retained-result", "read", buildJsonObject { put("path", "retained.txt") })
        val missing = ContentBlock.ToolCall("retained-missing", "read", buildJsonObject { put("path", "missing.txt") })
        val before = runBlocking {
            val log = SessionLog.create(JvmSessionStorage(file), "compacted", workspace.toRealPath().toString(), 123)
            val system = log.append(log.snapshot().position, "system", 124, Message.System("Keep open questions visible"))
            val old = log.append(system, "old", 125, Message.User("archived details ".repeat(100)))
            val oldCall = ContentBlock.ToolCall("archived-missing", "read", buildJsonObject { put("path", "archived.txt") })
            val oldIntent = log.appendToolIntent(old, "archived-intent", 126, Message.Assistant(listOf(oldCall), StopReason.ToolUse))
            val retained = log.append(oldIntent, "retained", 127, Message.User("Recent task"))
            val assistant = Message.Assistant(listOf(confirmed, missing), StopReason.ToolUse)
            val intent = log.appendToolIntent(retained, "retained-intent", 128, assistant)
            val result = Message.ToolResult(confirmed.id, confirmed.name, listOf(ContentBlock.Text("Recorded output")))
            log.appendToolResult(intent, "confirmed", 129, "retained-intent", result)
            val provider = ModelProvider { flowOf(ModelEvent.Finished(answer("Archived decisions summarized"))) }
            val session = AgentSession.attach(this, log, provider, ModelId("fixture", "summary"))
            assertIs<CompactionResult.Applied>(session.compact(ContextBudget(120, 20, 10)))
            session.snapshot()
        }

        ChatFixture { _, exchange -> exchange.respondSse(delta("Resumed"), finish()) }.use { fixture ->
            val args = sessionArgs(workspace, fixture)
            val output = runCliProcess("--mode", "json", *args, "--session", file.toString(), "Continue")
            assertEquals(0, output.code, output.stderr)
            assertEquals("", output.stderr)
            val records = output.jsonRecords()
            assertEquals(before.header.sessionId, records.first().string("id"))
            assertEquals("session_recovery", records[1].string("type"))
            val calls = records[1].getValue("unconfirmedToolCalls").jsonArray.map { it.jsonObject }
            assertEquals(listOf("archived-intent", "retained-intent"), calls.map { it.string("assistantEntryId") })
            assertEquals(listOf("archived-missing", missing.id), calls.map { it.string("toolCallId") })
            assertTrue(calls.all { it.string("outcome") == "OUTCOME_UNKNOWN" })
            assertFalse(records.any { it.string("type").startsWith("tool_execution_") })

            val replay = fixture.requests.single().body.messages()
            assertEquals(listOf("system", "user", "user", "assistant", "tool", "tool", "user"), replay.map { it.string("role") })
            assertEquals("Keep open questions visible", replay[0].string("content"))
            assertEquals("Summary of earlier conversation\n\nArchived decisions summarized", replay[1].string("content"))
            assertEquals("Recent task", replay[2].string("content"))
            assertEquals(listOf(confirmed.id, missing.id), replay.subList(4, 6).map { it.string("tool_call_id") })
            assertEquals("Recorded output", replay[4].string("content"))
            assertEquals("No tool result was recorded. The outcome is unknown.", replay[5].string("content"))
            assertEquals("Continue", replay[6].string("content"))
            assertEquals(before.entries, readSnapshot(file).entries.dropLast(3))
        }
    }

    @Test
    fun compactsBeforeAResumedPromptAndWritesOneSettlementAfterAgentEnd() = withTempDirectory { workspace ->
        val file = workspace.resolve("auto-compact.jsonl")
        val before = seedLongSession(file, workspace)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(delta("Earlier decisions"), finish())
                1 -> exchange.respondSse(delta("Continuing"), finish())
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val output = runCliProcess(
                "--mode", "json", *sessionArgs(workspace, fixture), "--session", file.toString(),
                "--context-window", "480", "--max-output-tokens", "64", "--tools", "read", "Continue",
            )
            assertEquals(0, output.code, output.stderr)
            assertEquals("", output.stderr)
            val records = output.jsonRecords()
            assertEquals(listOf("session", "session_compaction", "agent_start"), records.take(3).map { it.string("type") })
            assertEquals("applied", records[1].string("status"))
            assertEquals(listOf("agent_end", "agent_settled"), records.takeLast(2).map { it.string("type") })
            assertEquals(1, records.count { it.string("type") == "agent_settled" })
            assertFalse(records.last().getValue("aborted").jsonPrimitive.boolean)

            assertEquals(2, fixture.requests.size)
            val (summary, resumed) = fixture.requests.map { it.body }
            assertFalse("tools" in summary)
            assertEquals(listOf("system", "user"), summary.messages().map { it.string("role") })
            val transcript = summary.messages().last().string("content")
            assertTrue("Earlier task" in transcript)
            assertFalse("Recent task" in transcript)
            assertFalse("Continue" in transcript)
            val tool = resumed.getValue("tools").jsonArray.single().jsonObject
            assertEquals("read", tool.getValue("function").jsonObject.string("name"))
            assertEquals(
                listOf("Summary of earlier conversation\n\nEarlier decisions", "Recent task", "Continue"),
                resumed.messages().map { it.string("content") },
            )
            val saved = readSnapshot(file).entries
            assertEquals(before.entries, saved.dropLast(4))
            assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END), saved.takeLast(4).map { it.kind })
            assertEquals(before.entries.last().id, saved[saved.size - 4].compaction?.firstKeptEntryId)
        }
    }

    @Test
    fun continuesAfterATruncatedSummaryAndReportsTheOutcomeInBothModes() = withTempDirectory { workspace ->
        val file = workspace.resolve("summary-failure.jsonl")
        val before = seedLongSession(file, workspace)
        ChatFixture { index, exchange ->
            when (index) {
                0, 2 -> exchange.respondSse(delta("Partial summary"), finish("length"))
                1, 3 -> exchange.respondSse(delta("Continuing"), finish())
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val args = arrayOf(
                *sessionArgs(workspace, fixture), "--session", file.toString(), "--context-window", "480",
                "--max-output-tokens", "64", "--no-tools",
            )
            val json = runCliProcess("--mode", "json", *args, "First prompt")
            assertEquals(0, json.code, json.stderr)
            assertEquals("", json.stderr)
            val records = json.jsonRecords()
            assertEquals(listOf("session", "session_compaction", "agent_start"), records.take(3).map { it.string("type") })
            assertEquals("failed", records[1].string("status"))
            val error = "The summary reached the model's output limit."
            assertEquals(error, records[1].string("errorMessage"))
            assertEquals(listOf("agent_end", "agent_settled"), records.takeLast(2).map { it.string("type") })

            val print = runCliProcess("-p", *args, "Second prompt")
            assertEquals(ProcessResult(0, "Continuing\n", "kmp-pi: Automatic compaction failed. $error\n"), print)
            val requests = fixture.requests.toList()
            assertEquals(4, requests.size)
            for (index in listOf(1, 3)) {
                val ordinaryHistory = requests[index].body.messages()
                assertTrue(ordinaryHistory.first().string("content").startsWith("Earlier task"))
                assertFalse(ordinaryHistory.any { "Partial summary" in it.string("content") })
            }
            val saved = readSnapshot(file).entries
            assertEquals(before.entries, saved.dropLast(6))
            assertEquals(
                listOf(Message.User("First prompt"), answer("Continuing"), Message.User("Second prompt"), answer("Continuing")),
                saved.takeLast(6).filter { it.kind != Kind.RUN_END }.map { it.payload },
            )
        }
    }

    @Test
    fun exitsWhenTheAutomaticSummaryCannotBeSavedBeforePromptAdmission() = withTempDirectory { workspace ->
        val file = workspace.resolve("locked-summary.jsonl")
        val before = seedLongSession(file, workspace)
        FileChannel.open(workspace.resolve("locked-summary.jsonl.lock"), WRITE).use { channel ->
            ChatFixture { index, exchange ->
                if (index == 0) {
                    channel.lock()
                    exchange.respondSse(delta("Uncommitted summary"), finish())
                } else {
                    exchange.sendResponseHeaders(500, -1)
                }
            }.use { fixture ->
                val outcome = runCliProcess(
                    "--mode", "json", *sessionArgs(workspace, fixture), "--session", file.toString(),
                    "--context-window", "480", "--max-output-tokens", "64", "--no-tools", "Send",
                )
                assertEquals(1, outcome.code, outcome.stderr)
                assertEquals("", outcome.stdout)
                assertEquals("kmp-pi: Could not persist the session. Reopen it with --session.\n", outcome.stderr)
                assertEquals(1, fixture.requests.size)
            }
        }
        assertEquals(before, readSnapshot(file))
    }

    @Test
    fun rejectsInvalidSessionSelectionBeforeSendingAnyRequestOrModifyingTheLog() = withTempDirectory { workspace ->
        val file = workspace.resolve("session.jsonl")
        runBlocking {
            SessionLog.create(JvmSessionStorage(file), "foreign-session", workspace.toRealPath().toString(), 1)
        }
        Files.writeString(file, """{"partial":""", APPEND)
        val original = Files.readAllBytes(file)
        val corrupt = Files.writeString(workspace.resolve("corrupt.jsonl"), "null\n")
        val future = Files.writeString(workspace.resolve("future.jsonl"), """{"type":"header","schemaVersion":2}""" + '\n')
        val otherWorkspace = Files.createDirectory(workspace.resolve("other"))
        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
            val base = sessionArgs(workspace, fixture)
            val invalid = listOf(
                listOf("--new-session", file.toString(), "--session", file.toString()) to "Use either --new-session or --session.",
                listOf("--new-session", file.toString()) to "The --new-session file already exists.",
                listOf("--session", "missing.jsonl") to "--session requires an existing regular file.",
                listOf("--session", corrupt.toString()) to "The session file is corrupt at line 1. The first record must be a session header.",
                listOf("--session", future.toString()) to "Unsupported session schema 2.",
                listOf("--context-window", "8192") to "--context-window requires --new-session or --session.",
                listOf("--session", file.toString(), "--context-window", "4096") to
                    "--context-window must be an integer greater than --max-output-tokens.",
            )
            for ((options, diagnostic) in invalid) {
                val result = runCliProcess("--mode", "json", *base, *options.toTypedArray(), "Send")
                assertEquals(2, result.code, result.stderr)
                assertEquals("", result.stdout)
                assertTrue(result.stderr.startsWith("kmp-pi: $diagnostic\n"), result.stderr)
            }
            val mismatch = runCliProcess("--mode", "json", *sessionArgs(otherWorkspace, fixture), "--session", file.toString(), "Send")
            assertEquals(2, mismatch.code, mismatch.stderr)
            assertEquals("", mismatch.stdout)
            assertTrue(mismatch.stderr.startsWith("kmp-pi: The session file belongs to a different workspace.\n"))
            assertTrue(fixture.requests.isEmpty())
            assertContentEquals(original, Files.readAllBytes(file))
            assertFalse(Files.exists(workspace.resolve("missing.jsonl")))
            assertFalse(Files.exists(workspace.resolve("missing.jsonl.lock")))
            assertEquals("null\n", Files.readString(corrupt))
        }
    }

    @Test
    fun reportsAPersistenceFailureAfterDrainingTheJsonStream() = withTempDirectory { workspace ->
        val file = workspace.resolve("session.jsonl")
        runBlocking {
            SessionLog.create(JvmSessionStorage(file), "locked-session", workspace.toRealPath().toString(), 1)
        }
        FileChannel.open(workspace.resolve("session.jsonl.lock"), WRITE).use { channel ->
            // The request follows the user commit. Hold the lock across the ensuing assistant commit.
            ChatFixture { _, exchange ->
                channel.lock()
                exchange.respondSse(delta("uncommitted"), finish())
            }.use { fixture ->
                val outcome = runCliProcess("--mode", "json", *sessionArgs(workspace, fixture), "--session", file.toString(), "Send")
                assertEquals(1, outcome.code, outcome.stderr)
                assertEquals("kmp-pi: Could not persist the session. Reopen it with --session.\n", outcome.stderr)
                assertEquals(listOf("agent_end", "agent_settled"), outcome.jsonRecords().takeLast(2).map { it.string("type") })
                assertEquals(1, fixture.requests.size)
            }
        }
        val retained = readSnapshot(file)
        assertEquals(Message.User("Send"), retained.entries.single().payload)
    }
}

private fun sessionArgs(workspace: Path, fixture: ChatFixture): Array<String> = arrayOf(
    "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
)

internal fun readSnapshot(path: Path): SessionSnapshot = runBlocking {
    val opened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
    assertEquals(0L, opened.discardedTailBytes)
    opened.log.snapshot()
}

internal fun seedLongSession(path: Path, workspace: Path): SessionSnapshot = runBlocking {
    val log = SessionLog.create(JvmSessionStorage(path), "long-session", workspace.toRealPath().toString(), 123)
    val old = log.append(log.snapshot().position, "old", 124, Message.User("Earlier task ".repeat(250)))
    log.append(old, "recent", 125, Message.User("Recent task"))
    log.snapshot()
}

private fun answer(text: String): Message.Assistant = Message.Assistant(listOf(ContentBlock.Text(text)), StopReason.Stop)

internal fun ProcessResult.jsonRecords(): List<JsonObject> {
    assertTrue(stdout.endsWith('\n'))
    return stdout.dropLast(1).split('\n').map { Json.parseToJsonElement(it).jsonObject }
}
