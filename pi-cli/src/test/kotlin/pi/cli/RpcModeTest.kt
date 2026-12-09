package pi.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.StopReason
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.provider.http.OpenAiChatModel
import pi.runtime.AgentSession
import pi.session.ContextBudget
import pi.session.JvmSessionStorage
import pi.session.SessionFile
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage

class RpcModeTest {
    @Test
    fun streamsMultiplePromptsWithTheSameMemorySessionAndOneResponseEach() = withTempDirectory { workspace ->
        val text = "读取 结果 🙂"
        Files.writeString(workspace.resolve("note.txt"), "工作区内容")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(toolCall("call-1", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                1 -> exchange.respondSse(delta(text), finish())
                2 -> exchange.respondSse(delta("partial"), """{"error":{"message":"private-service-detail"}}""")
                else -> exchange.respondSse(delta("Ready again"), finish())
            }
        }.use { fixture ->
            fixture.rpcProcess(workspace, "--tools", "read").use { rpc ->
                rpc.send("get_state", "initial")
                val initialResponse = rpc.response("initial", "get_state")
                assertEquals(initialResponse, rpc.records.single())
                val initial = initialResponse.getValue("data").jsonObject
                val sessionId = initial.string("sessionId")
                UUID.fromString(sessionId)
                assertFalse("sessionFile" in initial)
                assertFalse(initial.flag("isStreaming"))
                assertFalse(initial.flag("isCompacting"))
                assertEquals(0, initial.getValue("messageCount").jsonPrimitive.int)
                val model = initial.getValue("model").jsonObject
                assertEquals("openai", model.string("provider"))
                assertEquals("fixture-model", model.string("id"))

                val command = """{"id":"first","type":"prompt","message":${JsonPrimitive(text)}}"""
                val bytes = "$command\r\n".encodeToByteArray()
                val split = bytes.indexOfFirst { it < 0 } + 1
                rpc.write(bytes.copyOfRange(0, split))
                rpc.write(bytes.copyOfRange(split, bytes.size))
                val response = rpc.response("first", "prompt")
                assertEquals("started", response.getValue("data").jsonObject.string("disposition"))
                val firstSettled = rpc.until("agent_settled")
                assertFalse(firstSettled.flag("aborted"))
                assertEquals("agent_start", rpc.records[rpc.records.indexOf(response) + 1].string("type"))
                assertEquals("agent_end", rpc.records[rpc.records.lastIndex - 1].string("type"))
                val toolEnd = rpc.records.single { it.string("type") == "tool_execution_end" }
                assertEquals("call-1", toolEnd.string("toolCallId"))
                assertTrue(toolEnd.getValue("durationMs").jsonPrimitive.long >= 0)
                assertEquals(text, rpc.lastAssistant().getValue("content").jsonArray.single().jsonObject.string("text"))

                rpc.send("prompt", "failure", "模型故障")
                rpc.response("failure", "prompt")
                rpc.until("agent_settled")
                assertEquals("error", rpc.lastAssistant().string("stopReason"))
                assertFalse(rpc.lastAssistant().string("errorMessage").contains("private-service-detail"))

                rpc.send("prompt", "retry", "继续")
                rpc.response("retry", "prompt")
                rpc.until("agent_settled")
                rpc.send("get_state", "last")
                val last = rpc.response("last", "get_state").getValue("data").jsonObject
                assertEquals(sessionId, last.string("sessionId"))
                assertFalse(last.flag("isStreaming"))
                assertEquals(8, last.getValue("messageCount").jsonPrimitive.int)
                rpc.finish()
                assertEquals(listOf("initial", "first", "failure", "retry", "last"), rpc.responseIds())
                assertEquals(3, rpc.records.count { it.string("type") == "agent_settled" })
            }
            assertEquals(4, fixture.requests.size)
            assertEquals(text, fixture.requests.first().body.messages().single().string("content"))
            val lastRequest = fixture.requests.last().body.messages()
            assertEquals(listOf("user", "assistant", "tool", "assistant", "user", "user"), lastRequest.map { it.string("role") })
            assertTrue(lastRequest[2].string("content").contains("工作区内容"))
        }
    }

    @Test
    fun createsAPersistentSessionWithFreshHistoryAndResumesItAfterRestart() = withTempDirectory { workspace ->
        val folder = Files.createDirectory(workspace.resolve("会话"))
        val original = folder.resolve("original.jsonl")
        val old = seedLongSession(original, workspace)
        val oldBytes = Files.readAllBytes(original)
        Files.writeString(workspace.resolve("note.txt"), "保留工作区工具")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(toolCall("read-1", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                1 -> exchange.respondSse(delta("New session answer"), finish())
                else -> exchange.respondSse(delta("Resumed new session"), finish())
            }
        }.use { fixture ->
            val created = fixture.rpcProcess(
                workspace, "--session", original.toString(), "--context-window", "480", "--max-output-tokens", "64",
                "--tools", "read",
            ).use { rpc ->
                rpc.send("get_state", "old")
                val initial = rpc.response("old", "get_state").getValue("data").jsonObject
                assertEquals(old.header.sessionId, initial.string("sessionId"))
                assertTrue(initial.getValue("messageCount").jsonPrimitive.int > 0)

                rpc.send("new_session", "create")
                rpc.send("get_state", "fresh")
                assertFalse(rpc.response("create", "new_session").getValue("data").jsonObject.flag("cancelled"))
                val fresh = rpc.response("fresh", "get_state").getValue("data").jsonObject
                val id = fresh.string("sessionId")
                assertNotEquals(old.header.sessionId, id)
                assertEquals(UUID.fromString(id).toString(), id)
                val freshFile = Path.of(fresh.string("sessionFile"))
                assertTrue(Files.isSameFile(folder, freshFile.parent))
                assertEquals("$id.jsonl", freshFile.fileName.toString())
                val empty = readSnapshot(freshFile)
                assertEquals(id, empty.header.sessionId)
                assertEquals(old.header.workspaceId, empty.header.workspaceId)
                assertEquals(0L, empty.position.seq)
                assertTrue(empty.entries.isEmpty())
                assertEquals(initial.getValue("model"), fresh.getValue("model"))
                assertTrue(fresh.flag("autoCompactionEnabled"))
                assertFalse(fresh.flag("isStreaming"))
                assertFalse(fresh.flag("isCompacting"))
                assertEquals(0, fresh.getValue("pendingMessageCount").jsonPrimitive.int)
                assertEquals(0, fresh.getValue("messageCount").jsonPrimitive.int)

                rpc.send("compact", "fresh-compact")
                val compact = rpc.response("fresh-compact", "compact").getValue("data").jsonObject
                assertEquals("skipped", compact.string("status"))
                assertTrue(fixture.requests.isEmpty())
                rpc.send("prompt", "fresh-prompt", "New conversation")
                rpc.expectDisposition("fresh-prompt", "prompt", "started")
                assertFalse(rpc.until("agent_settled").flag("aborted"))
                assertEquals("read-1", rpc.records.single { it.string("type") == "tool_execution_end" }.string("toolCallId"))
                rpc.finish()
                assertEquals(listOf("old", "create", "fresh", "fresh-compact", "fresh-prompt"), rpc.responseIds())
                freshFile
            }

            val saved = readSnapshot(created)
            assertEquals(listOf(Kind.MESSAGE, Kind.TOOL_INTENT, Kind.TOOL_RESULT, Kind.MESSAGE, Kind.RUN_END), saved.entries.map { it.kind })
            fixture.rpcProcess(workspace, "--session", created.toString(), "--tools", "read").use { rpc ->
                rpc.send("get_state", "reopened")
                val state = rpc.response("reopened", "get_state").getValue("data").jsonObject
                assertEquals(saved.header.sessionId, state.string("sessionId"))
                assertEquals(created.toString(), state.string("sessionFile"))
                rpc.send("prompt", "resumed-prompt", "Resume new conversation")
                rpc.expectDisposition("resumed-prompt", "prompt", "started")
                assertFalse(rpc.until("agent_settled").flag("aborted"))
                rpc.finish()
            }
            assertContentEquals(oldBytes, Files.readAllBytes(original))
            assertEquals(3, fixture.requests.size)
            assertEquals("New conversation", fixture.requests.first().body.messages().single().string("content"))
            val resumed = fixture.requests.last().body.messages()
            assertEquals(listOf("user", "assistant", "tool", "assistant", "user"), resumed.map { it.string("role") })
            assertEquals("New conversation", resumed.first().string("content"))
            assertTrue(resumed[2].string("content").contains("保留工作区工具"))
            assertEquals("Resume new conversation", resumed.last().string("content"))
        }
    }

    @Test
    fun replacesMemoryHistoryAndDrainsNewSessionResponsesOnEof() = withTempDirectory { workspace ->
        ChatFixture { _, exchange -> exchange.respondSse(delta("Reply"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--no-tools").use { rpc ->
                rpc.send("prompt", "old-prompt", "Old memory")
                rpc.expectDisposition("old-prompt", "prompt", "started")
                rpc.until("agent_settled")
                rpc.send("get_state", "old")
                val initial = rpc.response("old", "get_state").getValue("data").jsonObject
                assertEquals(2, initial.getValue("messageCount").jsonPrimitive.int)

                rpc.writeLine("""{"id":"parent","type":"new_session","parentSession":"original.jsonl"}""")
                rpc.response("parent", "new_session", success = false)
                rpc.send("get_state", "after-error")
                assertEquals(initial, rpc.response("after-error", "get_state").getValue("data").jsonObject)

                rpc.send("new_session", "create")
                assertFalse(rpc.response("create", "new_session").getValue("data").jsonObject.flag("cancelled"))
                rpc.send("get_state", "fresh")
                val fresh = rpc.response("fresh", "get_state").getValue("data").jsonObject
                assertNotEquals(initial.string("sessionId"), fresh.string("sessionId"))
                assertFalse("sessionFile" in fresh)
                assertEquals(0, fresh.getValue("messageCount").jsonPrimitive.int)
                rpc.send("prompt", "fresh-prompt", "Fresh memory")
                rpc.expectDisposition("fresh-prompt", "prompt", "started")
                rpc.until("agent_settled")

                rpc.send("new_session", "at-eof")
                rpc.send("get_state", "state-at-eof")
                rpc.finish()
                val (created, checked) = rpc.records.takeLast(2)
                assertEquals(listOf("at-eof", "state-at-eof"), listOf(created.string("id"), checked.string("id")))
                assertTrue(created.flag("success"))
                assertTrue(checked.flag("success"))
                val finalState = checked.getValue("data").jsonObject
                assertNotEquals(fresh.string("sessionId"), finalState.string("sessionId"))
                assertFalse("sessionFile" in finalState)
            }
            assertEquals(
                listOf("Old memory", "Fresh memory"),
                fixture.requests.map { it.body.messages().single().string("content") },
            )
            Files.list(workspace).use { files -> assertFalse(files.anyMatch { it.fileName.toString().endsWith(".jsonl") }) }
        }
    }

    @Test
    fun keepsTheCurrentSessionWhenTheNewLogCannotBeCreated() = withTempDirectory { workspace ->
        val folder = Files.createDirectory(workspace.resolve("sessions"))
        val moved = workspace.resolve("missing-sessions")
        val old = folder.resolve("current.jsonl")
        ChatFixture { _, exchange -> exchange.respondSse(delta("Still current"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--new-session", old.toString()).use { rpc ->
                rpc.send("get_state", "original")
                val initial = rpc.response("original", "get_state").getValue("data").jsonObject
                Files.move(folder, moved)
                try {
                    rpc.send("new_session", "missing-parent")
                    val failed = rpc.response("missing-parent", "new_session", success = false)
                    assertEquals("Could not create the new session file.", failed.string("error"))
                    rpc.send("get_state", "after-error")
                    assertEquals(initial, rpc.response("after-error", "get_state").getValue("data").jsonObject)
                    assertTrue(fixture.requests.isEmpty())
                } finally {
                    Files.move(moved, folder)
                }

                rpc.send("prompt", "original-prompt", "Continue original session")
                rpc.expectDisposition("original-prompt", "prompt", "started")
                val settled = rpc.until("agent_settled")
                assertFalse("error" in settled)
                val saved = readSnapshot(old)
                assertEquals(initial.string("sessionId"), saved.header.sessionId)
                assertEquals(Message.User("Continue original session"), saved.entries.first().payload)
                rpc.send("new_session", "retry")
                assertTrue(rpc.response("retry", "new_session").flag("success"))
                rpc.finish()
                assertEquals(saved, readSnapshot(old))
            }
        }
    }

    @Test
    fun switchesToTheSavedActiveBranchAndResumesItAfterRestart() = withTempDirectory { workspace ->
        val original = workspace.resolve("original.jsonl")
        val originalSnapshot = seedLongSession(original, workspace)
        val originalBytes = Files.readAllBytes(original)
        val target = Files.createDirectory(workspace.resolve("会话")).resolve("selected.jsonl")
        val before = runBlocking {
            val log = SessionLog.create(JvmSessionStorage(target), "selected", workspace.toRealPath().toString(), 123)
            val user = log.append(log.snapshot().position, "user", 124, Message.User("Active task"))
            val calls = listOf(
                ContentBlock.ToolCall("read-1", "read", buildJsonObject { put("path", "already-read.txt") }),
                ContentBlock.ToolCall("write-1", "write", buildJsonObject {
                    put("path", "should-not-exist.txt")
                    put("content", "historical side effect")
                }),
            )
            val intent = log.appendToolIntent(user, "intent", 125, Message.Assistant(calls, StopReason.ToolUse))
            val result = Message.ToolResult("read-1", "read", listOf(ContentBlock.Text("Recorded result")))
            val active = log.appendToolResult(intent, "result", 126, "intent", result)
            val inactive = log.append(active, "inactive", 127, Message.User("Inactive continuation"))
            log.setLeaf(inactive, active.leafId)
            log.snapshot()
        }
        val cleanTarget = Files.readAllBytes(target)
        val tail = """{"type":"entry","payload":"半""".encodeToByteArray()
        Files.write(target, tail, APPEND)

        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            val tools = arrayOf("--allow-write", "--tools", "read,write")
            fixture.rpcProcess(
                workspace, "--session", original.toString(), "--context-window", "2048", "--max-output-tokens", "64", *tools,
            ).use { rpc ->
                rpc.send("get_state", "original")
                val initial = rpc.response("original", "get_state").getValue("data").jsonObject
                assertEquals(originalSnapshot.header.sessionId, initial.string("sessionId"))

                rpc.switchSession("switch", workspace.relativize(target).toString())
                rpc.send("get_state", "selected")
                val switched = rpc.response("switch", "switch_session")
                assertFalse(switched.getValue("data").jsonObject.flag("cancelled"))
                val recovery = rpc.until("session_recovery")
                assertEquals(switched, rpc.records[rpc.records.lastIndex - 1])
                recovery.assertUnconfirmedWrite(tail.size.toLong())
                val selected = rpc.response("selected", "get_state").getValue("data").jsonObject
                assertEquals(before.header.sessionId, selected.string("sessionId"))
                assertTrue(Files.isSameFile(target, Path.of(selected.string("sessionFile"))))
                assertEquals(initial.getValue("model"), selected.getValue("model"))
                assertTrue(selected.flag("autoCompactionEnabled"))
                assertFalse(selected.flag("isStreaming"))
                assertFalse(selected.flag("isCompacting"))
                assertEquals(4, selected.getValue("messageCount").jsonPrimitive.int)
                assertEquals(0, selected.getValue("pendingMessageCount").jsonPrimitive.int)
                assertContentEquals(cleanTarget, Files.readAllBytes(target))
                assertTrue(fixture.requests.isEmpty())

                rpc.send("prompt", "continue", "Continue selected branch")
                rpc.expectDisposition("continue", "prompt", "started")
                assertFalse(rpc.until("agent_settled").flag("aborted"))
                rpc.finish()
                assertTrue(rpc.records.none { it.string("type").startsWith("tool_execution_") })
                assertEquals(listOf("original", "switch", "selected", "continue"), rpc.responseIds())
            }
            val saved = readSnapshot(target)
            assertEquals(before.entries, saved.entries.dropLast(3))
            assertEquals(before.position.leafId, saved.entries[saved.entries.size - 3].parentId)
            fixture.rpcProcess(workspace, "--session", target.toString(), *tools).use { rpc ->
                rpc.until("session_recovery").assertUnconfirmedWrite(discardedTailBytes = 0)
                rpc.send("get_state", "reopened")
                val state = rpc.response("reopened", "get_state").getValue("data").jsonObject
                assertEquals(before.header.sessionId, state.string("sessionId"))
                assertEquals(6, state.getValue("messageCount").jsonPrimitive.int)
                rpc.send("prompt", "resume", "Continue after restart")
                rpc.expectDisposition("resume", "prompt", "started")
                assertFalse(rpc.until("agent_settled").flag("aborted"))
                rpc.finish()
                assertTrue(rpc.records.none { it.string("type").startsWith("tool_execution_") })
            }
            assertContentEquals(originalBytes, Files.readAllBytes(original))
            assertFalse(Files.exists(workspace.resolve("should-not-exist.txt")))
            assertEquals(2, fixture.requests.size)
            val firstRequest = fixture.requests.first().body
            assertEquals(listOf("read", "write"), firstRequest.getValue("tools").jsonArray.map {
                it.jsonObject.getValue("function").jsonObject.string("name")
            })
            val first = firstRequest.messages()
            assertEquals(listOf("user", "assistant", "tool", "tool", "user"), first.map { it.string("role") })
            assertEquals("Active task", first.first().string("content"))
            assertEquals("read-1", first[2].string("tool_call_id"))
            assertEquals("Recorded result", first[2].string("content"))
            assertEquals("write-1", first[3].string("tool_call_id"))
            assertEquals("No tool result was recorded. The outcome is unknown.", first[3].string("content"))
            assertEquals("Continue selected branch", first.last().string("content"))
            val resumed = fixture.requests.last().body.messages()
            assertEquals(first, resumed.dropLast(2))
            assertEquals("Continued", resumed[resumed.lastIndex - 1].string("content"))
            assertEquals("Continue after restart", resumed.last().string("content"))
        }
    }

    @Test
    fun drainsAnIdleMemorySwitchAndPublishesTheTargetDirectoryOnEof() = withTempDirectory { workspace ->
        val folder = Files.createDirectory(workspace.resolve("sessions"))
        val target = folder.resolve("existing.jsonl")
        val saved = seedLongSession(target, workspace)
        val bytes = Files.readAllBytes(target)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Memory reply"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--no-tools").use { rpc ->
                rpc.send("prompt", "memory", "Memory task")
                rpc.expectDisposition("memory", "prompt", "started")
                rpc.until("agent_settled")

                rpc.switchSession("switch", target.toString())
                rpc.send("get_state", "selected")
                rpc.send("new_session", "new")
                rpc.send("get_state", "fresh")
                rpc.finish()
                val (switched, selected, created, fresh) = rpc.records.takeLast(4)
                assertEquals(listOf("memory", "switch", "selected", "new", "fresh"), rpc.responseIds())
                assertTrue(listOf(switched, selected, created, fresh).all { it.flag("success") })
                assertFalse(switched.getValue("data").jsonObject.flag("cancelled"))
                assertTrue(rpc.records.none { it.string("type") == "session_recovery" })
                val selectedState = selected.getValue("data").jsonObject
                assertEquals(saved.header.sessionId, selectedState.string("sessionId"))
                assertTrue(Files.isSameFile(target, Path.of(selectedState.string("sessionFile"))))
                assertFalse(selectedState.flag("autoCompactionEnabled"))
                val freshState = fresh.getValue("data").jsonObject
                val freshFile = Path.of(freshState.string("sessionFile"))
                assertTrue(Files.isSameFile(folder, freshFile.parent))
                val freshLog = readSnapshot(freshFile)
                assertNotEquals(saved.header.sessionId, freshLog.header.sessionId)
                assertEquals(freshState.string("sessionId"), freshLog.header.sessionId)
                assertTrue(freshLog.entries.isEmpty())
            }
            assertContentEquals(bytes, Files.readAllBytes(target))
            assertEquals("Memory task", fixture.requests.single().body.messages().single().string("content"))
        }
    }

    @Test
    fun keepsTheCurrentSessionWhenSwitchCannotOpenTheTarget() = withTempDirectory { workspace ->
        val original = workspace.resolve("original.jsonl")
        val target = workspace.resolve("target.jsonl")
        val saved = seedLongSession(target, workspace)
        val foreign = workspace.resolve("foreign.jsonl")
        val otherWorkspace = Files.createDirectory(workspace.resolve("other"))
        seedLongSession(foreign, otherWorkspace)
        Files.writeString(foreign, "partial", APPEND)
        val foreignBytes = Files.readAllBytes(foreign)
        val corrupt = Files.writeString(workspace.resolve("corrupt.jsonl"), "null\npartial")
        val future = Files.writeString(workspace.resolve("future.jsonl"), """{"type":"header","schemaVersion":2}""" + '\n')

        ChatFixture { _, exchange -> exchange.respondSse(delta("Still original"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--new-session", original.toString()).use { rpc ->
                rpc.send("get_state", "original")
                val initial = rpc.response("original", "get_state").getValue("data").jsonObject
                rpc.send("switch_session", "missing-field")
                val missingField = rpc.response("missing-field", "switch_session", success = false)
                assertEquals("The sessionPath must be a non-blank string.", missingField.string("error"))
                for ((index, value) in listOf("42", "null", "\"  \"", "\"\\uD800\"").withIndex()) {
                    val id = "invalid-field-$index"
                    rpc.writeLine("""{"id":"$id","type":"switch_session","sessionPath":$value}""")
                    val error = rpc.response(id, "switch_session", success = false).string("error")
                    assertEquals("The sessionPath must be a non-blank string.", error)
                }
                val invalidPaths = listOf(
                    "\u0000" to "sessionPath requires a valid file path.",
                    "missing.jsonl" to "sessionPath requires an existing regular file.",
                    "other" to "sessionPath requires an existing regular file.",
                    "target.jsonl/" to "sessionPath requires a file path relative to --cwd or an absolute file path.",
                    foreign.fileName.toString() to "The session file belongs to a different workspace.",
                    corrupt.fileName.toString() to "The session file is corrupt at line 1. The first record must be a session header.",
                    future.fileName.toString() to "Unsupported session schema 2.",
                )
                for ((index, invalid) in invalidPaths.withIndex()) {
                    val id = "invalid-path-$index"
                    val (path, expected) = invalid
                    rpc.switchSession(id, path)
                    assertEquals(expected, rpc.response(id, "switch_session", success = false).string("error"))
                }
                FileChannel.open(target.resolveSibling("target.jsonl.lock"), WRITE).use { channel ->
                    channel.lock().use {
                        rpc.switchSession("locked", target.toString())
                        val error = rpc.response("locked", "switch_session", success = false).string("error")
                        assertEquals("The session file is in use. Try opening it again.", error)
                    }
                }
                rpc.send("get_state", "unchanged")
                assertEquals(initial, rpc.response("unchanged", "get_state").getValue("data").jsonObject)
                assertTrue(fixture.requests.isEmpty())
                assertContentEquals(foreignBytes, Files.readAllBytes(foreign))
                assertEquals("null\npartial", Files.readString(corrupt))
                assertFalse(Files.exists(workspace.resolve("missing.jsonl")))
                assertFalse(Files.exists(workspace.resolve("missing.jsonl.lock")))

                rpc.send("prompt", "original-prompt", "Continue original")
                rpc.expectDisposition("original-prompt", "prompt", "started")
                assertFalse("error" in rpc.until("agent_settled"))
                assertEquals(Message.User("Continue original"), readSnapshot(original).entries.first().payload)
                rpc.switchSession("retry", target.toString())
                assertFalse(rpc.response("retry", "switch_session").getValue("data").jsonObject.flag("cancelled"))
                rpc.send("get_state", "selected")
                val selected = rpc.response("selected", "get_state").getValue("data").jsonObject
                assertEquals(saved.header.sessionId, selected.string("sessionId"))
                rpc.finish()
                assertTrue(rpc.records.none { it.string("type") == "session_recovery" })
            }
            assertEquals(saved, readSnapshot(target))
            assertEquals("Continue original", fixture.requests.single().body.messages().single().string("content"))
        }
    }

    @Test
    fun deliversSteeringAndFollowUpsInOrderWithinOnePersistentRun() = withTempDirectory { workspace ->
        val file = workspace.resolve("queued.jsonl")
        val initial = "Review the file"
        val steering = listOf("先核对内容", "Also check the tool result")
        val followUps = listOf("Summarize findings", "List the next steps")
        val inputs = listOf(initial) + steering + followUps
        val firstRequest = CountDownLatch(1)
        val firstReply = CountDownLatch(1)
        val continuedAfterTool = CountDownLatch(1)
        val continuedReply = CountDownLatch(1)
        Files.writeString(workspace.resolve("note.txt"), "fixture note")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> {
                    firstRequest.countDown()
                    check(firstReply.await(20, SECONDS))
                    exchange.respondSse(toolCall("first-read", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                }
                2 -> exchange.respondSse(toolCall("second-read", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                3 -> {
                    continuedAfterTool.countDown()
                    check(continuedReply.await(20, SECONDS))
                    exchange.respondSse(delta("Reviewed"), finish())
                }
                else -> exchange.respondSse(delta("Turn $index"), finish())
            }
        }.use { fixture ->
            try {
                fixture.rpcProcess(workspace, "--new-session", file.toString(), "--tools", "read").use { rpc ->
                    rpc.send("prompt", "start", initial, streamingBehavior = "followUp")
                    rpc.expectDisposition("start", "prompt", "started")
                    assertTrue(firstRequest.await(15, SECONDS))
                    rpc.send("follow_up", "follow-1", followUps[0])
                    rpc.expectDisposition("follow-1", "follow_up", "queued")
                    rpc.send("prompt", "follow-2", followUps[1], streamingBehavior = "followUp")
                    rpc.expectDisposition("follow-2", "prompt", "queued")
                    rpc.send("steer", "steer-1", steering[0])
                    rpc.expectDisposition("steer-1", "steer", "queued")
                    rpc.send("prompt", "steer-2", steering[1], streamingBehavior = "steer")
                    rpc.expectDisposition("steer-2", "prompt", "queued")
                    rpc.send("get_state", "queued")
                    val queued = rpc.response("queued", "get_state").getValue("data").jsonObject
                    assertTrue(queued.flag("isStreaming"))
                    assertEquals(4, queued.getValue("pendingMessageCount").jsonPrimitive.int)
                    assertEquals(listOf(Message.User(initial)), readSnapshot(file).entries.map { it.payload })

                    firstReply.countDown()
                    assertTrue(continuedAfterTool.await(15, SECONDS))
                    rpc.send("get_state", "continued")
                    val continued = rpc.response("continued", "get_state").getValue("data").jsonObject
                    assertEquals(queued.getValue("runId"), continued.getValue("runId"))
                    assertEquals(4, continued.getValue("turn").jsonPrimitive.int)
                    assertEquals(2, continued.getValue("pendingMessageCount").jsonPrimitive.int)
                    continuedReply.countDown()

                    val settled = rpc.until("agent_settled")
                    assertFalse(settled.flag("aborted"))
                    assertFalse("pendingInputs" in settled)
                    assertEquals("agent_end", rpc.records[rpc.records.lastIndex - 1].string("type"))
                    rpc.send("get_state", "idle")
                    val idle = rpc.response("idle", "get_state").getValue("data").jsonObject
                    assertFalse(idle.flag("isStreaming"))
                    assertEquals(0, idle.getValue("pendingMessageCount").jsonPrimitive.int)
                    rpc.send("steer", "settled", "Already finished")
                    rpc.response("settled", "steer", success = false)
                    rpc.finish()
                    assertEquals(1, rpc.records.count { it.string("type") == "agent_start" })
                    assertEquals(1, rpc.records.count { it.string("type") == "agent_settled" })
                    assertEquals(
                        listOf("start", "follow-1", "follow-2", "steer-1", "steer-2", "queued", "continued", "idle", "settled"),
                        rpc.responseIds(),
                    )
                }
                val requests = fixture.requests.map { it.body.messages() }
                assertEquals(
                    listOf(1, 2, 3, 3, 4, 5).map { inputs.take(it) },
                    requests.map { messages -> messages.filter { it.string("role") == "user" }.map { it.string("content") } },
                )
                assertEquals(listOf("tool", "user"), requests[1].takeLast(2).map { it.string("role") })
                assertEquals("first-read", requests[1][requests[1].lastIndex - 1].string("tool_call_id"))
                assertEquals("second-read", requests[3].last().string("tool_call_id"))
                assertEquals(inputs, readSnapshot(file).entries.filter { it.kind == Kind.MESSAGE }.mapNotNull { (it.payload as? Message.User)?.text })
            } finally {
                firstReply.countDown()
                continuedReply.countDown()
            }
        }
    }

    @Test
    fun returnsUnconsumedMemoryInputsWhenTheModelFails() = withTempDirectory { workspace ->
        val fail = CountDownLatch(1)
        ChatFixture { index, exchange ->
            if (index == 0) {
                check(fail.await(20, SECONDS))
                exchange.respondSse(delta("partial"), """{"error":{"message":"model failure"}}""")
            } else {
                exchange.respondSse(delta("Recovered"), finish())
            }
        }.use { fixture ->
            try {
                fixture.rpcProcess(workspace).use { rpc ->
                    rpc.send("prompt", "start", "Start")
                    rpc.expectDisposition("start", "prompt", "started")
                    rpc.send("steer", "steer", "Change direction")
                    rpc.expectDisposition("steer", "steer", "queued")
                    rpc.send("follow_up", "follow", "Afterwards")
                    rpc.expectDisposition("follow", "follow_up", "queued")
                    fail.countDown()

                    val settled = rpc.until("agent_settled")
                    assertFalse(settled.flag("aborted"))
                    assertEquals("error", rpc.lastAssistant().string("stopReason"))
                    val pending = settled.getValue("pendingInputs").jsonObject
                    assertEquals(listOf("Change direction"), pending.getValue("steering").jsonArray.map { it.jsonPrimitive.content })
                    assertEquals(listOf("Afterwards"), pending.getValue("followUp").jsonArray.map { it.jsonPrimitive.content })
                    rpc.send("prompt", "next", "Try again")
                    rpc.expectDisposition("next", "prompt", "started")
                    assertFalse("pendingInputs" in rpc.until("agent_settled"))
                    rpc.finish()
                    assertEquals(listOf("start", "steer", "follow", "next"), rpc.responseIds())
                }
                assertEquals(2, fixture.requests.size)
                assertEquals(listOf("Start", "Try again"), fixture.requests.last().body.messages().map { it.string("content") })
            } finally {
                fail.countDown()
            }
        }
    }

    @Test
    fun rejectsInvalidFramesAndCommandsWhileKeepingTheClientConnected() = withTempDirectory { workspace ->
        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
            val args = rpcArgs(workspace, fixture)
            for (extra in listOf(arrayOf("unexpected prompt"), arrayOf("-p"))) {
                val result = runCliProcess(*args, *extra)
                assertEquals(2, result.code)
                assertEquals("", result.stdout)
                assertTrue(result.stderr.contains("--mode rpc reads prompts from stdin."))
            }
            fixture.rpcProcess(workspace).use { rpc ->
                rpc.write("{\n[1]\n".encodeToByteArray())
                rpc.write(byteArrayOf(0xc3.toByte(), '\n'.code.toByte()))
                repeat(3) { rpc.response(null, "parse", success = false) }
                rpc.writeLine("""{"id":"bad-type","type":3}""")
                rpc.response("bad-type", "parse", success = false)
                rpc.writeLine("""{"id":42,"type":"get_state"}""")
                rpc.response(null, "get_state", success = false)
                rpc.send("missing", "unknown")
                val unknown = rpc.response("unknown", "missing", success = false)
                assertEquals("Unknown command: missing", unknown.string("error"))
                rpc.send("prompt", "blank", "  ")
                rpc.response("blank", "prompt", success = false)
                rpc.writeLine("""{"id":"surrogate","type":"prompt","message":"\uD800"}""")
                rpc.response("surrogate", "prompt", success = false)
                rpc.writeLine("""{"id":"images","type":"prompt","message":"Test","images":[]}""")
                rpc.response("images", "prompt", success = false)
                for ((index, value) in listOf("\"follow_up\"", "true", "null").withIndex()) {
                    rpc.writeLine("""{"id":"behavior-$index","type":"prompt","message":"Test","streamingBehavior":$value}""")
                    rpc.response("behavior-$index", "prompt", success = false)
                }
                for (type in listOf("steer", "follow_up")) {
                    rpc.send(type, "$type-idle", "Queue while idle")
                    rpc.response("$type-idle", type, success = false)
                }
                rpc.send("steer", "blank-steer", "  ")
                rpc.response("blank-steer", "steer", success = false)
                rpc.writeLine("""{"id":"follow-images","type":"follow_up","message":"Test","images":[]}""")
                rpc.response("follow-images", "follow_up", success = false)
                rpc.send("follow_up", "direct-behavior", "Test", streamingBehavior = "steer")
                rpc.response("direct-behavior", "follow_up", success = false)
                rpc.send("abort")
                rpc.response(null, "abort")
                rpc.send("get_state", "valid")
                rpc.response("valid", "get_state")
                rpc.finish()
                assertEquals(19, rpc.records.size)
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun abortsAnAcceptedPersistentPromptBeforeReplyingAndCanResumeTheLog() = withTempDirectory { workspace ->
        val file = workspace.resolve("rpc 会话.jsonl")
        val stop = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        ChatFixture { index, exchange ->
            if (index == 0) exchange.streamPartialUntilStopped(stop, disconnected)
            else exchange.respondSse(delta("resumed"), finish())
        }.use { fixture ->
            try {
                fixture.rpcProcess(
                    workspace, "--new-session", file.fileName.toString(), "--context-window", "480", "--max-output-tokens", "64",
                ).use { rpc ->
                    rpc.send("prompt", "active", "Save the draft")
                    rpc.response("active", "prompt")
                    rpc.untilDelta()
                    rpc.send("steer", "queued", "Return this on cancel")
                    rpc.expectDisposition("queued", "steer", "queued")
                    rpc.send("compact", "compact-busy")
                    assertEquals("The session is busy.", rpc.response("compact-busy", "compact", success = false).string("error"))
                    rpc.send("new_session", "new-busy")
                    assertEquals("The session is busy.", rpc.response("new-busy", "new_session", success = false).string("error"))
                    rpc.switchSession("switch-busy", file.toString())
                    val blockedSwitch = rpc.response("switch-busy", "switch_session", success = false)
                    assertEquals("The session is busy.", blockedSwitch.string("error"))
                    rpc.send("get_state", "during")
                    rpc.send("prompt", "busy", "Concurrent")
                    rpc.send("abort", "cancel")
                    rpc.send("get_state", "after")
                    val during = rpc.response("during", "get_state").getValue("data").jsonObject
                    assertTrue(during.flag("isStreaming"))
                    assertEquals(1L, during.getValue("runId").jsonPrimitive.long)
                    assertEquals(1, during.getValue("pendingMessageCount").jsonPrimitive.int)
                    assertEquals(file.toRealPath().toString(), during.string("sessionFile"))
                    assertEquals("The session is busy.", rpc.response("busy", "prompt", success = false).string("error"))
                    val settled = rpc.until("agent_settled")
                    assertTrue(settled.flag("aborted"))
                    val pending = settled.getValue("pendingInputs").jsonObject
                    assertEquals("Return this on cancel", pending.getValue("steering").jsonArray.single().jsonPrimitive.content)
                    assertTrue(pending.getValue("followUp").jsonArray.isEmpty())
                    assertEquals("agent_end", rpc.records[rpc.records.lastIndex - 1].string("type"))
                    val abort = rpc.response("cancel", "abort")
                    assertEquals(abort, rpc.records[rpc.records.indexOf(settled) + 1])
                    val after = rpc.response("after", "get_state").getValue("data").jsonObject
                    assertFalse(after.flag("isStreaming"))
                    assertFalse("runId" in after)
                    rpc.finish()
                    assertEquals(
                        listOf("active", "queued", "compact-busy", "new-busy", "switch-busy", "during", "busy", "cancel", "after"),
                        rpc.responseIds(),
                    )
                    runBlocking { withTimeout(10_000) { disconnected.await() } }

                    val saved = readSnapshot(file)
                    assertEquals(during.string("sessionId"), saved.header.sessionId)
                    assertEquals(Message.User("Save the draft"), saved.entries.first().payload)
                    val assistant = assertIs<Message.Assistant>(saved.entries.dropLast(1).last().payload)
                    assertEquals(StopReason.Aborted, assistant.stopReason)
                }
                fixture.rpcProcess(workspace, "--session", file.fileName.toString()).use { rpc ->
                    val recovery = rpc.until("session_recovery")
                    val diagnostic = recovery.getValue("runs").jsonArray.single().jsonObject
                    assertEquals("CANCELLED", diagnostic.string("outcome"))
                    val end = diagnostic.getValue("termination").jsonObject
                    assertEquals("Return this on cancel", end.getValue("pendingSteering").jsonArray.single().jsonObject.string("text"))
                    assertEquals("cancelled", end.string("outcome"))
                    assertEquals(1, end.getValue("turns").jsonPrimitive.int)
                    assertEquals(readSnapshot(file).entries.first().id, diagnostic.string("startEntryId"))
                    rpc.send("prompt", "resume", "Continue")
                    rpc.response("resume", "prompt")
                    assertFalse(rpc.until("agent_settled").flag("aborted"))
                    rpc.finish()
                }
                assertEquals(listOf("Save the draft", "Continue"), fixture.requests.last().body.messages().map { it.string("content") })
            } finally {
                stop.countDown()
            }
        }
    }

    @Test
    fun reportsAPersistenceFailureAndRetainsTheExitStatusAfterStartingFresh() = withTempDirectory { workspace ->
        val file = workspace.resolve("failure.jsonl")
        val lock = workspace.resolve("failure.jsonl.lock")
        ChatFixture { _, exchange -> exchange.respondSse(delta("Fresh session after the write failure"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--new-session", file.toString()).use { rpc ->
                rpc.send("get_state", "ready")
                rpc.response("ready", "get_state")
                val header = Files.readAllBytes(file)
                FileChannel.open(lock, WRITE).use { channel ->
                    channel.lock().use {
                        rpc.send("prompt", "first", "Save this")
                        rpc.response("first", "prompt")
                        val settled = rpc.until("agent_settled")
                        assertEquals(REOPEN_SESSION, settled.string("error"))
                        assertFalse(settled.flag("aborted"))
                    }
                }
                rpc.send("prompt", "second", "Try again")
                assertEquals(REOPEN_SESSION, rpc.response("second", "prompt", success = false).string("error"))
                assertTrue(fixture.requests.isEmpty())
                rpc.send("new_session", "replace")
                assertFalse(rpc.response("replace", "new_session").getValue("data").jsonObject.flag("cancelled"))
                rpc.send("prompt", "fresh", "Start over")
                rpc.expectDisposition("fresh", "prompt", "started")
                assertFalse("error" in rpc.until("agent_settled"))
                rpc.finish(exitCode = 1, diagnostic = "kmp-pi: $REOPEN_SESSION\n")
                assertContentEquals(header, Files.readAllBytes(file))
                assertEquals(listOf("ready", "first", "second", "replace", "fresh"), rpc.responseIds())
            }
            assertEquals("Start over", fixture.requests.single().body.messages().single().string("content"))
        }
    }

    @Test
    fun reopensTheSameFileAfterAWriteConflictAndRetainsTheExitStatus() = withTempDirectory { workspace ->
        val file = workspace.resolve("conflict.jsonl")
        ChatFixture { _, exchange -> exchange.respondSse(delta("Recovered session"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--new-session", file.toString()).use { rpc ->
                rpc.send("get_state", "ready")
                val ready = rpc.response("ready", "get_state").getValue("data").jsonObject
                runBlocking {
                    val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(file))).log
                    log.append(log.snapshot().position, "external", 123, Message.User("Committed elsewhere"))
                }

                rpc.send("prompt", "stale", "Conflicting write")
                rpc.expectDisposition("stale", "prompt", "started")
                assertEquals(REOPEN_SESSION, rpc.until("agent_settled").string("error"))
                assertTrue(fixture.requests.isEmpty())
                rpc.switchSession("reopen", file.fileName.toString())
                assertFalse(rpc.response("reopen", "switch_session").getValue("data").jsonObject.flag("cancelled"))
                rpc.send("get_state", "reopened")
                val reopened = rpc.response("reopened", "get_state").getValue("data").jsonObject
                assertEquals(ready.string("sessionId"), reopened.string("sessionId"))
                assertEquals(1, reopened.getValue("messageCount").jsonPrimitive.int)
                rpc.send("prompt", "retry", "Retry after reopening")
                rpc.expectDisposition("retry", "prompt", "started")
                assertFalse("error" in rpc.until("agent_settled"))
                rpc.finish(exitCode = 1, diagnostic = "kmp-pi: $REOPEN_SESSION\n")
                assertEquals(listOf("ready", "stale", "reopen", "reopened", "retry"), rpc.responseIds())
            }
            assertEquals(listOf("Committed elsewhere", "Retry after reopening"),
                fixture.requests.single().body.messages().map { it.string("content") })
            assertEquals("external", readSnapshot(file).entries[1].parentId)
        }
    }

    @Test
    fun abortsPreflightCompactionWithoutAdmittingThePromptAndCanContinue() = withTempDirectory { workspace ->
        val file = workspace.resolve("compact.jsonl")
        val before = seedLongSession(file, workspace)
        val savedBytes = Files.readAllBytes(file)
        val tail = "incomplete".encodeToByteArray()
        Files.write(file, tail, APPEND)
        val stop = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        val summarizing = CountDownLatch(1)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> {
                    summarizing.countDown()
                    exchange.streamPartialUntilStopped(stop, disconnected)
                }
                1 -> exchange.respondSse(delta("Earlier decisions"), finish())
                else -> exchange.respondSse(delta("Continuing"), finish())
            }
        }.use { fixture ->
            try {
                fixture.rpcProcess(workspace, "--session", file.toString(), "--context-window", "480", "--max-output-tokens", "64")
                    .use { rpc ->
                        val recovery = rpc.until("session_recovery")
                        assertEquals(recovery, rpc.records.single())
                        assertEquals(tail.size.toLong(), recovery.getValue("discardedTailBytes").jsonPrimitive.long)
                        rpc.send("prompt", "preflight", "Discard this prompt")
                        assertTrue(summarizing.await(15, SECONDS))
                        rpc.send("get_state", "during")
                        val state = rpc.response("during", "get_state").getValue("data").jsonObject
                        assertTrue(state.flag("isCompacting"))
                        assertTrue(state.flag("autoCompactionEnabled"))
                        assertFalse(state.flag("isStreaming"))
                        assertEquals(0, state.getValue("pendingMessageCount").jsonPrimitive.int)
                        rpc.send("prompt", "busy", "Another prompt")
                        rpc.response("busy", "prompt", success = false)
                        rpc.send("compact", "compact-busy")
                        assertEquals("The session is busy.", rpc.response("compact-busy", "compact", success = false).string("error"))
                        rpc.send("new_session", "new-busy")
                        assertEquals("The session is busy.", rpc.response("new-busy", "new_session", success = false).string("error"))
                        rpc.switchSession("switch-busy", file.toString())
                        val blockedSwitch = rpc.response("switch-busy", "switch_session", success = false)
                        assertEquals("The session is busy.", blockedSwitch.string("error"))
                        rpc.send("prompt", "queue-before-run", "Too soon", streamingBehavior = "followUp")
                        rpc.response("queue-before-run", "prompt", success = false)
                        rpc.send("steer", "steer-before-run", "Still too soon")
                        rpc.response("steer-before-run", "steer", success = false)
                        rpc.send("follow_up", "follow-before-run", "Wait")
                        rpc.response("follow-before-run", "follow_up", success = false)
                        rpc.send("abort", "cancel")
                        val rejected = rpc.response("preflight", "prompt", success = false)
                        assertEquals("The prompt was cancelled before acceptance.", rejected.string("error"))
                        rpc.response("cancel", "abort")
                        assertTrue(rpc.records.none { it.string("type") in setOf("agent_start", "agent_settled") })
                        assertContentEquals(savedBytes, Files.readAllBytes(file))
                        runBlocking { withTimeout(10_000) { disconnected.await() } }

                        rpc.send("prompt", "next", "Continue")
                        rpc.response("next", "prompt")
                        assertEquals("applied", rpc.until("session_compaction").string("status"))
                        assertFalse(rpc.until("agent_settled").flag("aborted"))
                        rpc.finish()
                        assertEquals(
                            listOf(
                                "during", "busy", "compact-busy", "new-busy", "switch-busy", "queue-before-run", "steer-before-run",
                                "follow-before-run", "preflight", "cancel", "next",
                            ),
                            rpc.responseIds(),
                        )
                    }
                assertEquals(3, fixture.requests.size)
                val resumed = fixture.requests.last().body.messages()
                assertEquals(
                    listOf("Summary of earlier conversation\n\nEarlier decisions", "Recent task", "Continue"),
                    resumed.map { it.string("content") },
                )
                val entries = readSnapshot(file).entries
                assertEquals(before.entries, entries.dropLast(4))
                assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE, Kind.RUN_END), entries.takeLast(4).map { it.kind })
            } finally {
                stop.countDown()
            }
        }
    }

    @Test
    fun reportsTheCommittedManualSummaryAndSkipsCompactionWithinBudget() = withTempDirectory { workspace ->
        val file = workspace.resolve("manual-compact.jsonl")
        val before = seedLongSession(file, workspace)
        val summary = "先前决策 🙂"
        ChatFixture { index, exchange ->
            exchange.respondSse(delta(if (index == 0) summary else "Continued"), finish())
        }.use { fixture ->
            fixture.rpcProcess(
                workspace, "--session", file.toString(), "--context-window", "480", "--max-output-tokens", "64", "--tools", "read",
            ).use { rpc ->
                rpc.writeLine("""{"id":"custom","type":"compact","customInstructions":"Change the summary"}""")
                rpc.response("custom", "compact", success = false)
                assertTrue(fixture.requests.isEmpty())

                rpc.send("compact", "apply")
                val applied = rpc.response("apply", "compact").getValue("data").jsonObject
                assertEquals("applied", applied.string("status"))
                assertEquals(summary, applied.string("summary"))
                val saved = readSnapshot(file)
                val entry = saved.activeBranch.last()
                assertEquals(before.entries, saved.entries.dropLast(1))
                assertEquals(Kind.COMPACTION, entry.kind)
                assertEquals(Message.User(summary), entry.payload)
                val metadata = checkNotNull(entry.compaction)
                assertEquals(before.activeBranch.last().id, metadata.firstKeptEntryId)
                assertEquals(metadata.firstKeptEntryId, applied.string("firstKeptEntryId"))
                assertEquals(metadata.tokensBefore, applied.getValue("tokensBefore").jsonPrimitive.long)
                assertTrue(applied.getValue("estimatedTokensAfter").jsonPrimitive.long in 1L until metadata.tokensBefore)

                rpc.send("get_state", "idle")
                val idle = rpc.response("idle", "get_state").getValue("data").jsonObject
                assertFalse(idle.flag("isCompacting"))
                assertFalse(idle.flag("isStreaming"))
                rpc.send("compact", "skip")
                assertEquals("skipped", rpc.response("skip", "compact").getValue("data").jsonObject.string("status"))
                rpc.finish()
                assertTrue(rpc.records.all { it.string("type") == "response" })
                assertEquals(listOf("custom", "apply", "idle", "skip"), rpc.responseIds())
                assertEquals(saved, readSnapshot(file))
            }
            val request = fixture.requests.single().body
            assertFalse("tools" in request)
            val transcript = request.messages().last().string("content")
            assertTrue("Earlier task" in transcript)
            assertFalse("Recent task" in transcript)

            fixture.rpcProcess(workspace, "--session", file.toString(), "--tools", "read").use { rpc ->
                rpc.send("prompt", "next", "Next task")
                rpc.response("next", "prompt")
                assertFalse(rpc.until("agent_settled").flag("aborted"))
                rpc.finish()
            }
            val next = fixture.requests.last().body
            assertEquals(
                listOf("Summary of earlier conversation\n\n$summary", "Recent task", "Next task"),
                next.messages().map { it.string("content") },
            )
            assertEquals("read", next.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject.string("name"))
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun requiresAPersistentSessionAndAnExplicitWindowForManualCompaction() = withTempDirectory { workspace ->
        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
            val file = workspace.resolve("no-window.jsonl")
            val before = seedLongSession(file, workspace)
            for (options in listOf(emptyArray(), arrayOf("--session", file.toString()))) {
                fixture.rpcProcess(workspace, *options).use { rpc ->
                    rpc.send("compact", "missing-window")
                    val response = rpc.response("missing-window", "compact", success = false)
                    assertEquals("Compact requires a persistent session and a configured context window.", response.string("error"))
                    rpc.finish()
                    assertEquals(listOf("missing-window"), rpc.responseIds())
                }
            }
            assertEquals(before, readSnapshot(file))
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun cancelsAnExplicitSummaryOnAbortAndEofWhileAllowingStateQueries() = withTempDirectory { workspace ->
        val file = workspace.resolve("cancel-manual.jsonl")
        val before = seedLongSession(file, workspace)
        val bytes = Files.readAllBytes(file)
        for (abort in listOf(true, false)) {
            val summarizing = CountDownLatch(1)
            val stop = CountDownLatch(1)
            val disconnected = CompletableDeferred<Unit>()
            ChatFixture { _, exchange ->
                summarizing.countDown()
                exchange.streamPartialUntilStopped(stop, disconnected)
            }.use { fixture ->
                try {
                    fixture.rpcProcess(
                        workspace, "--session", file.toString(), "--context-window", "480", "--max-output-tokens", "64",
                    ).use { rpc ->
                        rpc.send("compact", "summary")
                        assertTrue(summarizing.await(15, SECONDS))
                        rpc.send("get_state", "during")
                        val during = rpc.response("during", "get_state").getValue("data").jsonObject
                        assertTrue(during.flag("isCompacting"))
                        assertFalse(during.flag("isStreaming"))
                        if (abort) {
                            rpc.send("compact", "duplicate")
                            assertEquals("The session is busy.", rpc.response("duplicate", "compact", success = false).string("error"))
                            rpc.send("new_session", "new-busy")
                            assertEquals("The session is busy.", rpc.response("new-busy", "new_session", success = false).string("error"))
                            rpc.switchSession("switch-busy", file.toString())
                            val blockedSwitch = rpc.response("switch-busy", "switch_session", success = false)
                            assertEquals("The session is busy.", blockedSwitch.string("error"))
                            rpc.send("prompt", "blocked", "Do not admit", streamingBehavior = "steer")
                            val blocked = rpc.response("blocked", "prompt", success = false)
                            assertEquals("Session compaction is in progress.", blocked.string("error"))
                            rpc.send("abort", "abort")
                            assertEquals("Compaction was cancelled.", rpc.response("summary", "compact", success = false).string("error"))
                            rpc.response("abort", "abort")
                            rpc.send("get_state", "after")
                            val after = rpc.response("after", "get_state").getValue("data").jsonObject
                            assertFalse(after.flag("isCompacting"))
                            assertEquals(during.getValue("messageCount"), after.getValue("messageCount"))
                        }
                        rpc.finish()
                        val cancelled = rpc.records.single { it.string("id") == "summary" }
                        assertFalse(cancelled.flag("success"))
                        assertEquals("Compaction was cancelled.", cancelled.string("error"))
                        assertTrue(rpc.records.all { it.string("type") == "response" })
                        assertEquals(
                            if (abort) listOf("during", "duplicate", "new-busy", "switch-busy", "blocked", "summary", "abort", "after")
                            else listOf("during", "summary"),
                            rpc.responseIds(),
                        )
                    }
                    runBlocking { withTimeout(10_000) { disconnected.await() } }
                    assertEquals(1, fixture.requests.size)
                } finally {
                    stop.countDown()
                }
            }
            assertContentEquals(bytes, Files.readAllBytes(file))
            assertEquals(before, readSnapshot(file))
        }
    }

    @Test
    fun reportsAnAppliedSummaryWhenAbortArrivesDuringTheCommit() = withTempDirectory { workspace ->
        val file = workspace.resolve("commit-manual.jsonl")
        val before = seedLongSession(file, workspace)
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val delegate = JvmSessionStorage(file)
        var pauseCommit = false
        val storage = object : SessionStorage {
            override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                if (pauseCommit) {
                    writing.complete(Unit)
                    release.await()
                }
                return delegate.withExclusiveFile(create, action)
            }
        }
        val summary = "Committed summary"
        val model = OpenAiChatModel(ModelId("openai", "fixture-model"), 480, 64)
        val summarizer = ModelProvider {
            flow {
                // Observe cancellation while the log write is still inside its non-cancellable section.
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelling.complete(Unit)
                    }
                }
                emit(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text(summary)), StopReason.Stop)))
            }
        }
        val bytes = ByteArrayOutputStream()
        PipedInputStream().use { stdin ->
            PipedOutputStream(stdin).bufferedWriter(Charsets.UTF_8).use { commands ->
                HttpClient(CIO).use { client ->
                    runBlocking {
                        withTimeout(15_000) {
                            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
                            pauseCommit = true
                            val session = CliSession(log.header.sessionId, Instant.EPOCH, workspace, file, log)
                            val provider = OpenAiChatCompletionsProvider(client, Url("http://127.0.0.1:1/v1/chat/completions"), model)
                            val tools = ToolRegistry()
                            val budget = ContextBudget(480, 64, 0)
                            val persistent = AgentSession.attach(this, log, summarizer, model.id, tools, budget)
                            val run = async { runRpc(session, persistent, provider, tools, budget, JsonOutput(PrintStream(bytes)), stdin) }
                            try {
                                commands.appendLine("""{"id":"summary","type":"compact"}""")
                                commands.flush()
                                writing.await()
                                commands.appendLine("""{"id":"cancel","type":"abort"}""")
                                commands.flush()
                                cancelling.await()
                            } finally {
                                release.complete(Unit)
                                commands.close()
                            }
                            assertEquals(CliResult(0), run.await())
                        }
                    }
                }
            }
        }
        val records = bytes.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()
        val (applied, abort) = records
        assertEquals(listOf("summary", "cancel"), records.map { it.string("id") })
        assertEquals("compact", applied.string("command"))
        assertTrue(applied.flag("success"))
        val data = applied.getValue("data").jsonObject
        assertEquals("applied", data.string("status"))
        assertEquals(summary, data.string("summary"))
        assertEquals("abort", abort.string("command"))
        assertTrue(abort.flag("success"))
        val saved = readSnapshot(file)
        assertEquals(before.entries, saved.entries.dropLast(1))
        assertEquals(Kind.COMPACTION, saved.entries.last().kind)
        assertEquals(Message.User(summary), saved.entries.last().payload)
    }

    @Test
    fun distinguishesAnInvalidManualSummaryFromACommitConflict() = withTempDirectory { workspace ->
        val file = workspace.resolve("manual-failure.jsonl")
        val before = seedLongSession(file, workspace)
        ChatFixture { index, exchange ->
            if (index == 0) exchange.respondSse(delta("Partial summary"), finish("length"))
            else exchange.respondSse(delta("Uncommitted summary"), finish())
        }.use { fixture ->
            fixture.rpcProcess(
                workspace, "--session", file.toString(), "--context-window", "480", "--max-output-tokens", "64",
            ).use { rpc ->
                rpc.send("compact", "truncated")
                val truncated = rpc.response("truncated", "compact", success = false)
                assertEquals("Compaction failed. The summary reached the model's output limit.", truncated.string("error"))
                assertEquals(before, readSnapshot(file))

                FileChannel.open(workspace.resolve("manual-failure.jsonl.lock"), WRITE).use { channel ->
                    channel.lock().use {
                        rpc.send("compact", "conflict")
                        assertEquals(REOPEN_SESSION, rpc.response("conflict", "compact", success = false).string("error"))
                    }
                }
                rpc.send("compact", "reopen")
                assertEquals(REOPEN_SESSION, rpc.response("reopen", "compact", success = false).string("error"))
                rpc.send("get_state", "idle")
                val idle = rpc.response("idle", "get_state").getValue("data").jsonObject
                assertFalse(idle.flag("isCompacting"))
                rpc.finish(exitCode = 1, diagnostic = "kmp-pi: $REOPEN_SESSION\n")
                assertEquals(listOf("truncated", "conflict", "reopen", "idle"), rpc.responseIds())
            }
            assertEquals(2, fixture.requests.size)
            assertEquals(before, readSnapshot(file))
        }
    }

    @Test
    fun eofCancelsTheModelWhileStdoutIsBlockedAndThenDrainsTheTerminalRecords() = withTempDirectory { workspace ->
        val stop = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val stdout = PrintStream(object : OutputStream() {
            override fun write(byte: Int) = bytes.write(byte)

            override fun write(data: ByteArray, offset: Int, length: Int) {
                bytes.write(data, offset, length)
                if (data.decodeToString(offset, offset + length).contains("\"type\":\"text_delta\"") && blocked.complete(Unit)) {
                    check(release.await(20, SECONDS)) { "The test did not release stdout" }
                }
            }
        }, true)
        ChatFixture { _, exchange -> exchange.streamPartialUntilStopped(stop, disconnected) }.use { fixture ->
            PipedInputStream().use { stdin ->
                PipedOutputStream(stdin).use { commands ->
                    runBlocking {
                        withTimeout(15_000) {
                            val run = async { runCli(rpcArgs(workspace, fixture), null, JsonOutput(stdout), stdin) }
                            try {
                                val prompt = """{"id":"run","type":"prompt","message":"Send"}"""
                                commands.write("$prompt\n".encodeToByteArray())
                                blocked.await()
                                commands.write("""{"id":"tail","type":"get_state"}""".encodeToByteArray())
                                commands.close()
                                disconnected.await()
                                assertFalse(run.isCompleted)
                                release.countDown()
                                assertEquals(CliResult(0), run.await())
                            } finally {
                                release.countDown()
                                stop.countDown()
                            }
                        }
                    }
                }
            }
            val output = bytes.toByteArray().decodeToString()
            assertTrue(output.endsWith('\n'))
            val records = output.dropLast(1).split('\n').map { Json.parseToJsonElement(it).jsonObject }
            assertEquals("run", records.single { it.string("type") == "response" }.string("id"))
            assertEquals(listOf("turn_end", "agent_end", "agent_settled"), records.takeLast(3).map { it.string("type") })
            assertTrue(records.last().flag("aborted"))
        }
    }

    @Test
    fun brokenStdoutCancelsTheRunWithoutWaitingForStdinEof() = withTempDirectory { workspace ->
        val stop = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        val stdout = PrintStream(object : OutputStream() {
            override fun write(byte: Int) = Unit

            override fun write(data: ByteArray, offset: Int, length: Int) {
                if (data.decodeToString(offset, offset + length).contains("\"type\":\"text_delta\"")) throw IOException("pipe closed")
            }
        }, true)
        ChatFixture { _, exchange -> exchange.streamPartialUntilStopped(stop, disconnected) }.use { fixture ->
            PipedInputStream().use { stdin ->
                PipedOutputStream(stdin).use { commands ->
                    try {
                        val prompt = """{"type":"prompt","message":"Send"}"""
                        commands.write("$prompt\n".encodeToByteArray())
                        runBlocking {
                            withTimeout(15_000) {
                                val result = runCli(rpcArgs(workspace, fixture), null, JsonOutput(stdout), stdin)
                                assertEquals(CliResult(1, diagnostic = "Could not write to stdout."), result)
                                disconnected.await()
                            }
                        }
                    } finally {
                        stop.countDown()
                    }
                }
            }
        }
    }
}

internal fun rpcArgs(workspace: Path, fixture: ChatFixture): Array<String> = arrayOf(
    "--mode", "rpc", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
)

internal fun ChatFixture.rpcProcess(workspace: Path, vararg options: String): RpcProcess {
    val stderr = workspace.resolve("rpc.stderr")
    val process = cliProcessBuilder(*rpcArgs(workspace, this), *options).redirectError(stderr.toFile()).start()
    return RpcProcess(process, stderr)
}

internal class RpcProcess(private val process: Process, private val stderr: Path) : AutoCloseable {
    private val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "rpc-test-reader").apply { isDaemon = true } }
    val records = mutableListOf<JsonObject>()

    fun send(type: String, id: String? = null, message: String? = null, streamingBehavior: String? = null) {
        val record = jsonRecord(type) {
            id?.let { put("id", it) }
            message?.let { put("message", it) }
            streamingBehavior?.let { put("streamingBehavior", it) }
        }
        writeLine(record.toString())
    }

    fun switchSession(id: String, path: String) = writeLine(jsonRecord("switch_session") {
        put("id", id)
        put("sessionPath", path)
    }.toString())

    fun setModel(id: String, modelId: String, provider: String = "openai") = writeLine(jsonRecord("set_model") {
        put("id", id)
        put("provider", provider)
        put("modelId", modelId)
    }.toString())

    fun writeLine(record: String) = write("$record\n".encodeToByteArray())

    fun write(bytes: ByteArray) {
        process.outputStream.write(bytes)
        process.outputStream.flush()
    }

    fun until(type: String): JsonObject = until { it.string("type") == type }

    fun untilDelta(): JsonObject = until {
        it.string("type") == "message_update" && it.getValue("assistantMessageEvent").jsonObject.string("type") == "text_delta"
    }

    fun response(id: String?, command: String, success: Boolean = true): JsonObject = until("response").also { record ->
        assertEquals(id, record["id"]?.jsonPrimitive?.content)
        assertEquals(command, record.string("command"))
        assertEquals(success, record.flag("success"))
        if (!success) assertTrue(record.string("error").isNotBlank())
    }

    fun responseIds(): List<String> = records.filter { it.string("type") == "response" }.map { it.string("id") }

    fun expectDisposition(id: String, command: String, disposition: String) {
        assertEquals(disposition, response(id, command).getValue("data").jsonObject.string("disposition"))
    }

    fun lastAssistant(): JsonObject = records.asReversed().filter { it.string("type") == "message_end" }
        .map { it.getValue("message").jsonObject }.first { it.string("role") == "assistant" }

    fun finish(exitCode: Int = 0, diagnostic: String = "") {
        process.outputStream.close()
        val drain = executor.submit<Int> { generateSequence(::read).count() }
        assertTrue(process.waitFor(15, SECONDS), "RPC process did not exit after stdin EOF")
        val errors = Files.readString(stderr)
        assertEquals(exitCode, process.exitValue(), errors)
        assertEquals(diagnostic, errors)
        drain.get(5, SECONDS)
    }

    override fun close() {
        if (process.isAlive) {
            process.destroyForcibly()
            process.waitFor(5, SECONDS)
        }
        executor.shutdownNow()
    }

    private fun until(matches: (JsonObject) -> Boolean): JsonObject = executor.submit<JsonObject> {
        generateSequence(::read).firstOrNull(matches) ?: error("RPC stdout closed. ${Files.readString(stderr)}")
    }.get(15, SECONDS)

    private fun read(): JsonObject? = reader.readLine()?.let { Json.parseToJsonElement(it).jsonObject.also(records::add) }
}

private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean

private fun JsonObject.assertUnconfirmedWrite(discardedTailBytes: Long) {
    assertEquals(discardedTailBytes, getValue("discardedTailBytes").jsonPrimitive.long)
    val unknown = getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
    assertEquals("intent", unknown.string("assistantEntryId"))
    assertEquals("write-1", unknown.string("toolCallId"))
    assertEquals("write", unknown.string("toolName"))
    assertEquals("OUTCOME_UNKNOWN", unknown.string("outcome"))
}
