package pi.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.provider.http.OpenAiChatModel
import pi.runtime.AgentSession
import pi.session.JvmSessionStorage
import pi.session.SessionFile
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage
import pi.session.importPiSessionV3

class RpcBranchTest {
    @Test
    fun queriesEmptySessionsAndRejectsInvalidCommandsWithoutChangingTheLog() = withTempDirectory { workspace ->
        val file = workspace.resolve("empty.jsonl")
        ChatFixture { _, _ -> error("No model request expected") }.use { fixture ->
            fixture.rpcProcess(workspace, "--new-session", file.toString()).use { rpc ->
                val empty = rpc.entries("empty")
                assertEquals(JsonNull, empty.getValue("leafId"))
                assertTrue(empty.getValue("entries").jsonArray.isEmpty())
                val bytes = Files.readAllBytes(file)
                val invalid = listOf(
                    "get_entries" to """{"since":null}""",
                    "get_entries" to """{"since":false}""",
                    "get_entries" to """{"since":" "}""",
                    "get_entries" to """{"since":"\uD800"}""",
                    "get_entries" to """{"since":"missing"}""",
                    "get_entries" to """{"limit":1}""",
                    "set_leaf" to "{}",
                    "set_leaf" to """{"leafId":1}""",
                    "set_leaf" to """{"leafId":" "}""",
                    "set_leaf" to """{"leafId":"\uD800"}""",
                    "set_leaf" to """{"leafId":"missing"}""",
                    "set_leaf" to """{"leafId":null,"summarize":true}""",
                )
                for ((index, command) in invalid.withIndex()) {
                    val (type, fields) = command
                    val record = JsonObject(Json.parseToJsonElement(fields).jsonObject + mapOf(
                        "id" to JsonPrimitive("bad-$index"), "type" to JsonPrimitive(type),
                    ))
                    rpc.writeLine(record.toString())
                    rpc.response("bad-$index", type, success = false)
                }
                assertContentEquals(bytes, Files.readAllBytes(file))
                rpc.select("root", null)
                val selected = rpc.response("root", "set_leaf").data()
                assertEquals(JsonNull, selected.getValue("leafId"))
                assertEquals(1L, selected.getValue("seq").jsonPrimitive.long)
                rpc.finish()
                assertTrue(rpc.records.none { it.string("type") == "session_recovery" })
            }
            fixture.rpcProcess(workspace).use { rpc ->
                rpc.send("get_entries", "memory-entries")
                rpc.response("memory-entries", "get_entries", success = false)
                rpc.select("memory-select", null)
                rpc.response("memory-select", "set_leaf", success = false)
                rpc.send("get_state", "memory-state")
                assertEquals(0, rpc.response("memory-state", "get_state").data().getValue("messageCount").jsonPrimitive.int)
                rpc.finish()
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun queriesRawImportedEntriesAcrossCompactionEditsAndAbandonedBranches() = withTempDirectory { workspace ->
        val source = workspace.resolve("source.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-context-edit.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        runBlocking { importPiSessionV3(source, target, workspace.toRealPath().toString()) }
        val snapshot = readSnapshot(target)
        val bytes = Files.readAllBytes(target)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            fixture.rpcProcess(workspace, "--session", target.toString(), "--allow-write", "--tools", "write").use { rpc ->
                rpc.until("session_recovery")
                val all = rpc.entries("all")
                assertEquals(snapshot.position.leafId, all.string("leafId"))
                assertEquals(snapshot.entries, all.decodeEntries())
                val after = rpc.entries("after", "compact")
                assertEquals(listOf("edit-question", "sibling"), after.decodeEntries().map { it.id })
                assertEquals(snapshot.position.leafId, after.string("leafId"))
                assertTrue(rpc.entries("last", "sibling").decodeEntries().isEmpty())
                assertContentEquals(bytes, Files.readAllBytes(target))
                rpc.select("sibling", "sibling")
                val receipt = rpc.response("sibling", "set_leaf")
                val recovery = rpc.until("session_recovery")
                assertEquals(receipt, rpc.records[rpc.records.lastIndex - 1])
                assertEquals(0L, recovery.getValue("discardedTailBytes").jsonPrimitive.long)
                rpc.send("prompt", "continue", "Continue")
                rpc.response("continue", "prompt")
                rpc.until("agent_settled")
                rpc.select("compacted", "edit-question")
                rpc.response("compacted", "set_leaf")
                rpc.until("session_recovery")
                rpc.send("prompt", "edited", "Use edited summary")
                rpc.response("edited", "prompt")
                rpc.until("agent_settled")
                rpc.finish()
                assertTrue(rpc.records.none { it.string("type").startsWith("tool_execution_") })
            }
            val sibling = fixture.requests.first().body.messages().map { it.string("content") }
            assertEquals(listOf("Parent instructions.", "Other branch question.", "Original hidden context", "Continue"), sibling)
            val compacted = fixture.requests.last().body.messages().map { it.string("content") }
            assertEquals(listOf("Current instructions.", "Summary of earlier conversation\n\nCurrent summary.",
                "Edited question.", "Edited hidden context.\n字🙂", "Use edited summary"), compacted)
            assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
            assertContentEquals(original, Files.readAllBytes(source))
        }
    }

    @Test
    fun selectsKnownAndUnknownToolBranchesPreservesHostModelAndRunIdsAndResumesANewRoot() = withTempDirectory { workspace ->
        val file = workspace.resolve("branches.jsonl")
        val before = runBlocking {
            val log = SessionLog.create(JvmSessionStorage(file), "branches", workspace.toRealPath().toString(), 123)
            val system = log.appendSystemCheckpoint(log.snapshot().position, "system", 124, Message.System("Instructions"))
            val user = log.append(system, "user", 125, Message.User("Original task"))
            val call = ContentBlock.ToolCall("write-1", "write", Json.parseToJsonElement("""{"path":"side-effect.txt","content":"never"}""").jsonObject)
            val intent = log.appendToolIntent(user, "intent", 126, Message.Assistant(listOf(call), StopReason.ToolUse))
            val result = log.appendToolResult(intent, "result", 127, "intent", Message.ToolResult(
                "write-1", "write", listOf(ContentBlock.Text("Recorded write")), durationMs = 17,
            ))
            log.append(result, "original-end", 128, Message.User("Original end"))
            val fork = log.setLeaf(log.snapshot().position, "user")
            log.appendModelChange(fork, "sibling-model", 129, ModelId("other", "recorded"))
            log.snapshot()
        }
        val active = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        Files.writeString(workspace.resolve("models.json"), """[{"id":"alternate","maxOutputTokens":64,"contextWindow":100000}]""")
        ChatFixture { index, exchange ->
            if (index < 2) {
                active[index].countDown()
                check(release[index].await(15, SECONDS))
            }
            exchange.respondSse(delta("Answer $index"), finish())
        }.use { fixture ->
            fixture.rpcProcess(workspace, "--session", file.toString(), "--allow-write", "--tools", "write",
                "--rpc-models", "models.json").use { rpc ->
                fun promptAndCheckRun(id: String, message: String, index: Int) {
                    rpc.send("prompt", id, message)
                    rpc.response(id, "prompt")
                    try {
                        assertTrue(active[index].await(15, SECONDS))
                        rpc.send("get_state", "$id-state")
                        assertEquals(index + 1L, rpc.response("$id-state", "get_state").data().getValue("runId").jsonPrimitive.long)
                    } finally {
                        release[index].countDown()
                    }
                    rpc.until("agent_settled")
                }
                rpc.setModel("model", "alternate")
                rpc.response("model", "set_model")
                rpc.select("unknown", "intent")
                val selected = rpc.response("unknown", "set_leaf")
                assertEquals("intent", selected.data().string("leafId"))
                val recovery = rpc.until("session_recovery")
                assertEquals(selected, rpc.records[rpc.records.lastIndex - 1])
                assertEquals("write-1", recovery.getValue("unconfirmedToolCalls").jsonArray.single().jsonObject.string("toolCallId"))
                assertEquals("intent", readSnapshot(file).position.leafId)
                rpc.send("get_state", "host")
                val state = rpc.response("host", "get_state").data()
                assertEquals("alternate", state.getValue("model").jsonObject.string("id"))
                assertTrue(state.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                promptAndCheckRun("unknown-run", "Continue unknown", 0)
                rpc.select("known", "result")
                rpc.response("known", "set_leaf")
                promptAndCheckRun("known-run", "Continue known", 1)
                val all = rpc.entries("cursor", "sibling-model")
                assertEquals(7, all.decodeEntries().size)
                assertEquals(2, all.decodeEntries().count { it.kind == Kind.RUN_END })
                assertEquals(2, all.decodeEntries().count { it.runStart != null })
                rpc.select("root", null)
                rpc.response("root", "set_leaf")
                rpc.select("root-again", null)
                rpc.response("root-again", "set_leaf")
                val empty = rpc.entries("new-root", all.decodeEntries().last().id)
                assertEquals(JsonNull, empty.getValue("leafId"))
                assertTrue(empty.decodeEntries().isEmpty())
                rpc.finish()
                assertEquals(1, rpc.records.count { it.string("type") == "session_recovery" })
                assertTrue(rpc.records.none { it.string("type").startsWith("tool_execution_") })
            }
            val saved = readSnapshot(file)
            assertEquals(null, saved.position.leafId)
            assertEquals(before.entries, saved.entries.take(before.entries.size))
            fixture.rpcProcess(workspace, "--session", file.toString(), "--no-tools").use { rpc ->
                assertEquals(JsonNull, rpc.entries("reopened").getValue("leafId"))
                rpc.send("prompt", "fresh-run", "Fresh root")
                rpc.response("fresh-run", "prompt")
                rpc.until("agent_settled")
                rpc.finish()
            }
            val requests = fixture.requests.map { it.body }
            assertTrue(requests[0].messages().single { it.string("role") == "tool" }.string("content").contains("The outcome is unknown."))
            assertEquals("Recorded write", requests[1].messages().single { it.string("role") == "tool" }.string("content"))
            assertEquals(listOf("Fresh root"), requests.last().messages().map { it.string("content") })
            assertEquals(listOf("alternate", "alternate", "fixture-model"), requests.map { it.string("model") })
            assertEquals(null, readSnapshot(file).entries[saved.entries.size].parentId)
            assertFalse(Files.exists(workspace.resolve("side-effect.txt")))
        }
    }

    @Test
    fun rejectsBranchSelectionDuringRunsAndBothKindsOfSummaryWhileAllowingCommittedQueries() = withTempDirectory { workspace ->
        for (operation in listOf("prompt", "compact", "automatic")) {
            val file = workspace.resolve("busy-$operation.jsonl")
            val before = seedLongSession(file, workspace)
            val active = CountDownLatch(1)
            val release = CountDownLatch(1)
            ChatFixture { _, exchange ->
                active.countDown()
                check(release.await(15, SECONDS))
                exchange.respondSse(delta("Summary or answer"), finish())
            }.use { fixture ->
                try {
                    val window = if (operation == "prompt") "100000" else "640"
                    fixture.rpcProcess(workspace, "--session", file.toString(), "--no-tools",
                        "--context-window", window, "--max-output-tokens", "64").use { rpc ->
                        rpc.send(if (operation == "compact") "compact" else "prompt", "operation", if (operation == "compact") null else "Continue")
                        if (operation == "prompt") rpc.response("operation", "prompt")
                        assertTrue(active.await(15, SECONDS))
                        rpc.select("busy", "old")
                        assertEquals("The session is busy.", rpc.response("busy", "set_leaf", success = false).string("error"))
                        val entries = rpc.entries("query")
                        val committed = readSnapshot(file)
                        assertEquals(committed.entries, entries.decodeEntries())
                        assertEquals(committed.position.leafId, entries.string("leafId"))
                        assertEquals(before.entries, committed.entries.take(before.entries.size))
                        release.countDown()
                        if (operation == "compact") {
                            rpc.response("operation", "compact")
                        } else {
                            if (operation == "automatic") rpc.response("operation", "prompt")
                            rpc.until("agent_settled")
                        }
                        rpc.select("idle", "old")
                        rpc.response("idle", "set_leaf")
                        rpc.finish()
                    }
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun keepsTheOldBranchAfterAWriteConflictAndAllowsQueriesAndReopenRecovery() = withTempDirectory { workspace ->
        val file = workspace.resolve("conflict.jsonl")
        val before = seedLongSession(file, workspace)
        ChatFixture { _, _ -> error("No model request expected") }.use { fixture ->
            fixture.rpcProcess(workspace, "--session", file.toString()).use { rpc ->
                rpc.entries("ready")
                runBlocking {
                    val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(file))).log
                    log.append(log.snapshot().position, "external", 130, Message.User("External"))
                }
                val bytes = Files.readAllBytes(file)
                rpc.select("conflict", "old")
                assertEquals(REOPEN_SESSION, rpc.response("conflict", "set_leaf", success = false).string("error"))
                assertEquals(before.entries, rpc.entries("stale-snapshot").decodeEntries())
                rpc.select("failed", null)
                assertEquals(REOPEN_SESSION, rpc.response("failed", "set_leaf", success = false).string("error"))
                assertContentEquals(bytes, Files.readAllBytes(file))
                rpc.switchSession("reopen", file.toString())
                rpc.response("reopen", "switch_session")
                assertEquals("external", rpc.entries("refreshed").string("leafId"))
                rpc.select("retry", "old")
                rpc.response("retry", "set_leaf")
                rpc.finish(1, "kmp-pi: $REOPEN_SESSION\n")
            }
            assertEquals("old", readSnapshot(file).position.leafId)
        }
    }

    @Test
    fun finishesSelectionAndRecoveryBeforeQueuedAbortQueryAndEof() = withTempDirectory { workspace ->
        val file = workspace.resolve("gated.jsonl")
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val storage = JvmSessionStorage(file)
        var pause = false
        val gated = object : SessionStorage {
            override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T {
                if (pause) {
                    writing.complete(Unit)
                    release.await()
                }
                return storage.withExclusiveFile(create, action)
            }
        }
        val bytes = ByteArrayOutputStream()
        PipedInputStream().use { stdin ->
            PipedOutputStream(stdin).bufferedWriter(Charsets.UTF_8).use { commands ->
                HttpClient(CIO).use { client ->
                    runBlocking {
                        withTimeout(15_000) {
                            val log = SessionLog.create(gated, "gated", workspace.toRealPath().toString(), 123)
                            val user = log.append(log.snapshot().position, "user", 124, Message.User("Saved"))
                            val intent = log.appendToolIntent(user, "intent", 125, Message.Assistant(
                                listOf(ContentBlock.ToolCall("pending", "write", JsonObject(emptyMap()))), StopReason.ToolUse,
                            ))
                            log.setLeaf(intent, "user")
                            val session = CliSession("gated", Instant.EPOCH, workspace, file, log)
                            val provider = OpenAiChatCompletionsProvider(client, Url("http://127.0.0.1:1"),
                                OpenAiChatModel(ModelId("openai", "host"), 64, 64))
                            val tools = ToolRegistry()
                            val persistent = AgentSession.attach(this, log, provider, provider.model.id, tools)
                            pause = true
                            val run = async { runRpc(session, persistent, provider, tools, null, JsonOutput(PrintStream(bytes)), stdin) }
                            try {
                                commands.appendLine("""{"id":"select","type":"set_leaf","leafId":"intent"}""")
                                commands.flush()
                                writing.await()
                                assertEquals("user", readSnapshot(file).position.leafId)
                                commands.appendLine("""{"id":"abort","type":"abort"}""")
                                commands.appendLine("""{"id":"query","type":"get_entries","since":"intent"}""")
                                commands.close()
                            } finally {
                                release.complete(Unit)
                            }
                            assertEquals(CliResult(0), run.await())
                            assertEquals(provider.model.id, persistent.model)
                        }
                    }
                }
            }
        }
        val records = bytes.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()
        assertEquals(listOf("response", "session_recovery", "response", "response"), records.map { it.string("type") })
        assertEquals(listOf("select", "abort", "query"), records.filter { it.string("type") == "response" }.map { it.string("id") })
        assertTrue(records.filter { it.string("type") == "response" }.all { it.getValue("success").jsonPrimitive.boolean })
        assertEquals("intent", records.last().data().string("leafId"))
        assertTrue(records.last().data().decodeEntries().isEmpty())
        assertEquals("intent", readSnapshot(file).position.leafId)
    }
}

private fun RpcProcess.select(id: String, leafId: String?) = writeLine(jsonRecord("set_leaf") {
    put("id", id)
    put("leafId", leafId?.let(::JsonPrimitive) ?: JsonNull)
}.toString())

private fun RpcProcess.entries(id: String, since: String? = null): JsonObject {
    writeLine(jsonRecord("get_entries") {
        put("id", id)
        since?.let { put("since", it) }
    }.toString())
    return response(id, "get_entries").data()
}

private fun JsonObject.data(): JsonObject = getValue("data").jsonObject

private fun JsonObject.decodeEntries(): List<SessionRecord.Entry> = getValue("entries").jsonArray.map {
    assertIs<SessionRecord.Entry>(Json.decodeFromJsonElement<SessionRecord>(SessionRecord.serializer(), it))
}
