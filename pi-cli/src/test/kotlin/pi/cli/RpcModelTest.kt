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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import pi.agent.core.ToolRegistry
import pi.ai.Message
import pi.ai.ModelId
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.provider.http.OpenAiChatModel
import pi.runtime.AgentSession
import pi.session.JvmSessionStorage
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionFile
import pi.session.SessionRecord.Kind
import pi.session.SessionStorage

private const val RPC_MODELS = """[{"id":"alternate","maxOutputTokens":64,"contextWindow":480},{"id":"unbudgeted","maxOutputTokens":128}]"""

class RpcModelTest {
    @Test
    fun rejectsInvalidCatalogsBeforeCreatingTheSession() = withTempDirectory { workspace ->
        val file = workspace.resolve("uncreated.jsonl")
        val invalid = listOf(
            "[]", "{}", "[null]", """[{"id":"fixture-model","maxOutputTokens":1}]""",
            """[{"id":"a","maxOutputTokens":1},{"id":"a","maxOutputTokens":2}]""",
            """[{"id":" ","maxOutputTokens":1}]""", """[{"id":"\uD800","maxOutputTokens":1}]""",
            """[{"id":1,"maxOutputTokens":1}]""", """[{"id":"a"}]""",
            """[{"id":"a","maxOutputTokens":"64"}]""", """[{"id":"a","maxOutputTokens":0}]""",
            """[{"id":"a","maxOutputTokens":2147483648}]""", """[{"id":"a","maxOutputTokens":1.0}]""",
            """[{"id":"a","maxOutputTokens":+1}]""", """[{"id":"a","maxOutputTokens":01}]""",
            """[{"id":"a","maxOutputTokens":1,"contextWindow":1}]""",
            """[{"id":"a","maxOutputTokens":1,"contextWindow":null}]""",
            """[{"id":"a","maxOutputTokens":1,"endpoint":"http://private"}]""",
        )
        for (catalog in invalid) {
            Files.writeString(workspace.resolve("models.json"), catalog)
            val result = runBlocking {
                runCli(arrayOf(
                    "--mode", "rpc", "--endpoint", "http://127.0.0.1:1", "--model", "fixture-model",
                    "--cwd", workspace.toString(), "--new-session", file.toString(), "--rpc-models", "models.json",
                ), apiKey = null)
            }
            assertEquals(2, result.exitCode, catalog)
            assertFalse(Files.exists(file), catalog)
            assertFalse(result.diagnostic.orEmpty().contains("http://private"))
        }
        assertFailsWith<UsageError> {
            parseCommand(arrayOf("-p", "--endpoint", "http://localhost", "--model", "m", "--rpc-models", RPC_MODELS, "Hi"))
        }
        for (badFile in listOf("missing.json", "invalid-utf8.json", ".")) {
            if (badFile == "invalid-utf8.json") Files.write(workspace.resolve(badFile), byteArrayOf(0xff.toByte()))
            val result = runBlocking {
                runCli(arrayOf(
                    "--mode", "rpc", "--endpoint", "http://127.0.0.1:1", "--model", "fixture-model",
                    "--cwd", workspace.toString(), "--new-session", file.toString(), "--rpc-models", badFile,
                ), apiKey = null)
            }
            assertEquals(2, result.exitCode)
            assertFalse(Files.exists(file))
        }
    }

    @Test
    fun switchesMemoryRequestsWithoutLosingHistoryOrRunIdsAndInheritsSelectionOnNewSession() = withTempDirectory { workspace ->
        Files.writeString(workspace.resolve("note.txt"), "工具反馈")
        val active = CountDownLatch(1)
        val release = CountDownLatch(1)
        ChatFixture { index, exchange ->
            when (index) {
                1 -> {
                    active.countDown()
                    check(release.await(15, SECONDS))
                    exchange.respondSse(toolCall("read-1", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                }
                else -> exchange.respondSse(delta("Answer $index"), finish())
            }
        }.use { fixture ->
            fixture.modelProcess(workspace, "--tools", "read").use { rpc ->
                rpc.send("get_available_models", "models")
                val models = rpc.response("models", "get_available_models").data().getValue("models").jsonArray
                assertEquals(listOf("fixture-model", "alternate", "unbudgeted"), models.map { it.jsonObject.string("id") })
                assertFalse(models.any { "endpoint" in it.jsonObject || "apiKey" in it.jsonObject })
                rpc.send("prompt", "first", "First task")
                rpc.response("first", "prompt")
                rpc.until("agent_settled")
                rpc.setModel("select", "alternate")
                val selected = rpc.response("select", "set_model").data()
                assertEquals(64, selected.getValue("maxTokens").jsonPrimitive.int)
                rpc.send("prompt", "second", "Read the note")
                rpc.response("second", "prompt")
                try {
                    assertTrue(active.await(15, SECONDS))
                    rpc.send("get_state", "active")
                    assertEquals(2L, rpc.response("active", "get_state").data().getValue("runId").jsonPrimitive.long)
                    rpc.setModel("busy", "unbudgeted")
                    assertEquals("The session is busy.", rpc.response("busy", "set_model", success = false).string("error"))
                } finally {
                    release.countDown()
                }
                rpc.until("agent_settled")
                assertEquals("alternate", rpc.lastAssistant().string("model"))
                rpc.send("get_state", "state")
                val state = rpc.response("state", "get_state").data()
                assertFalse(state.flag("autoCompactionEnabled"))
                assertEquals(6, state.getValue("messageCount").jsonPrimitive.int)
                rpc.send("new_session", "fresh")
                rpc.response("fresh", "new_session")
                rpc.send("get_state", "fresh-state")
                val fresh = rpc.response("fresh-state", "get_state").data()
                assertEquals("alternate", fresh.getValue("model").jsonObject.string("id"))
                assertEquals(0, fresh.getValue("messageCount").jsonPrimitive.int)
                rpc.send("prompt", "fresh-prompt", "Fresh")
                rpc.response("fresh-prompt", "prompt")
                rpc.until("agent_settled")
                rpc.finish()
            }
            val requests = fixture.requests.map { it.body }
            assertEquals(listOf("fixture-model", "alternate", "alternate", "alternate"), requests.map { it.string("model") })
            assertEquals(listOf(4096, 64, 64, 64), requests.map { it.getValue("max_completion_tokens").jsonPrimitive.int })
            assertEquals(listOf("First task", "Answer 0", "Read the note"), requests[1].messages().map { it.string("content") })
            assertTrue(requests[2].messages().last().string("content").contains("工具反馈"))
            assertEquals(listOf("Fresh"), requests.last().messages().map { it.string("content") })
        }
    }

    @Test
    fun persistsSelectionChangesBudgetsAndUsesTheSelectedModelForBothKindsOfSummary() = withTempDirectory { workspace ->
        val file = workspace.resolve("models.jsonl")
        seedLongSession(file, workspace)
        ChatFixture { index, exchange -> exchange.respondSse(delta("Reply $index"), finish()) }.use { fixture ->
            fixture.modelProcess(workspace, "--session", file.toString(), "--no-tools").use { rpc ->
                rpc.setModel("manual-model", "alternate")
                rpc.response("manual-model", "set_model")
                assertEquals(ModelId("openai", "alternate"), readSnapshot(file).entries.last().modelChange)
                rpc.send("get_state", "budget")
                assertTrue(rpc.response("budget", "get_state").data().flag("autoCompactionEnabled"))
                rpc.send("compact", "manual")
                assertEquals("applied", rpc.response("manual", "compact").data().string("status"))
                rpc.setModel("disable", "unbudgeted")
                rpc.response("disable", "set_model")
                rpc.send("get_state", "disabled")
                val disabled = rpc.response("disabled", "get_state").data()
                assertFalse(disabled.flag("autoCompactionEnabled"))
                assertFalse("contextWindow" in disabled.getValue("model").jsonObject)
                rpc.send("compact", "unconfigured")
                rpc.response("unconfigured", "compact", success = false)
                rpc.send("prompt", "large", "More history ".repeat(250))
                rpc.response("large", "prompt")
                rpc.until("agent_settled")
                rpc.setModel("auto-model", "alternate")
                rpc.response("auto-model", "set_model")
                rpc.send("prompt", "auto", "Continue")
                rpc.response("auto", "prompt")
                assertEquals("applied", rpc.until("session_compaction").string("status"))
                rpc.until("agent_settled")
                rpc.finish()
            }
            assertEquals(listOf("alternate", "unbudgeted", "alternate", "alternate"), fixture.requests.map { it.body.string("model") })
            assertEquals(listOf(64, 128, 64, 64), fixture.requests.map { it.body.getValue("max_completion_tokens").jsonPrimitive.int })
            val saved = readSnapshot(file)
            assertEquals(3, saved.entries.count { it.kind == Kind.MODEL_CHANGE })
            assertEquals(2, saved.entries.count { it.kind == Kind.COMPACTION })
            fixture.rpcProcess(workspace, "--session", file.toString(), "--no-tools").use { rpc ->
                rpc.send("get_state", "restarted")
                assertEquals("fixture-model", rpc.response("restarted", "get_state").data().getValue("model").jsonObject.string("id"))
                rpc.send("prompt", "resume", "Use the host startup model")
                rpc.response("resume", "prompt")
                rpc.until("agent_settled")
                rpc.finish()
            }
            assertEquals("fixture-model", fixture.requests.last().body.string("model"))
            assertTrue(fixture.requests.last().body.messages().first().string("content").contains("Reply 2"))
        }
    }

    @Test
    fun rejectsInvalidSelectionsWithoutChangingTheSessionAndDrainsSelectionOnEof() = withTempDirectory { workspace ->
        val file = workspace.resolve("validation.jsonl")
        ChatFixture { _, exchange -> exchange.respondSse(delta("unused"), finish()) }.use { fixture ->
            fixture.modelProcess(workspace, "--new-session", file.toString()).use { rpc ->
                rpc.send("get_state", "ready")
                val before = rpc.response("ready", "get_state").data()
                val bytes = Files.readAllBytes(file)
                val invalid = listOf(
                    """{"provider":"openai"}""", """{"provider":false,"modelId":"alternate"}""",
                    """{"provider":"openai","modelId":"\uD800"}""",
                    """{"provider":"other","modelId":"alternate"}""",
                    """{"provider":"openai","modelId":"unknown"}""",
                    """{"provider":"openai","modelId":"alternate","endpoint":"http://private"}""",
                )
                for ((index, fields) in invalid.withIndex()) {
                    rpc.writeLine("""{"id":"invalid-$index","type":"set_model",${fields.drop(1)}""")
                    rpc.response("invalid-$index", "set_model", success = false)
                }
                rpc.send("get_state", "unchanged")
                assertEquals(before, rpc.response("unchanged", "get_state").data())
                assertContentEquals(bytes, Files.readAllBytes(file))
                rpc.setModel("select-at-eof", "alternate")
                rpc.finish()
                val response = rpc.records.last()
                assertEquals("select-at-eof", response.string("id"))
                assertTrue(response.flag("success"))
                assertEquals(ModelId("openai", "alternate"), readSnapshot(file).entries.single().modelChange)
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun keepsTheOldConfigurationAfterAWriteConflictAndRetainsTheExitFailureAfterReopening() = withTempDirectory { workspace ->
        val file = workspace.resolve("conflict.jsonl")
        ChatFixture { _, exchange -> exchange.respondSse(delta("Recovered"), finish()) }.use { fixture ->
            fixture.modelProcess(workspace, "--new-session", file.toString()).use { rpc ->
                rpc.send("get_state", "ready")
                rpc.response("ready", "get_state")
                runBlocking {
                    val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(file))).log
                    log.append(log.snapshot().position, "external", 123, Message.User("External history"))
                }
                val bytes = Files.readAllBytes(file)
                rpc.setModel("conflict", "alternate")
                assertEquals(REOPEN_SESSION, rpc.response("conflict", "set_model", success = false).string("error"))
                rpc.send("get_state", "old-model")
                assertEquals("fixture-model", rpc.response("old-model", "get_state").data().getValue("model").jsonObject.string("id"))
                rpc.setModel("still-failed", "alternate")
                rpc.response("still-failed", "set_model", success = false)
                assertContentEquals(bytes, Files.readAllBytes(file))
                rpc.switchSession("reopen", file.toString())
                rpc.response("reopen", "switch_session")
                rpc.setModel("retry", "unbudgeted")
                rpc.response("retry", "set_model")
                rpc.send("prompt", "continue", "Recovered prompt")
                rpc.response("continue", "prompt")
                rpc.until("agent_settled")
                rpc.finish(1, "kmp-pi: $REOPEN_SESSION\n")
            }
            assertEquals("unbudgeted", fixture.requests.single().body.string("model"))
            assertEquals(listOf("External history", "Recovered prompt"), fixture.requests.single().body.messages().map { it.string("content") })
            assertEquals(1, readSnapshot(file).entries.count { it.kind == Kind.MODEL_CHANGE })
        }
    }

    @Test
    fun rejectsModelChangesDuringExplicitAndAutomaticSummaries() = withTempDirectory { workspace ->
        for (automatic in listOf(false, true)) {
            val file = workspace.resolve("busy-$automatic.jsonl")
            val before = seedLongSession(file, workspace)
            val summarizing = CountDownLatch(1)
            val release = CountDownLatch(1)
            ChatFixture { index, exchange ->
                if (index == 0) {
                    summarizing.countDown()
                    check(release.await(15, SECONDS))
                }
                exchange.respondSse(delta("Summary or answer $index"), finish())
            }.use { fixture ->
                try {
                    fixture.modelProcess(
                        workspace, "--session", file.toString(),
                        "--context-window", "480", "--max-output-tokens", "64", "--no-tools",
                    ).use { rpc ->
                        if (automatic) rpc.send("prompt", "operation", "Continue") else rpc.send("compact", "operation")
                        assertTrue(summarizing.await(15, SECONDS))
                        rpc.setModel("busy", "unbudgeted")
                        assertEquals("The session is busy.", rpc.response("busy", "set_model", success = false).string("error"))
                        rpc.send("get_available_models", "models")
                        assertEquals(3, rpc.response("models", "get_available_models").data().getValue("models").jsonArray.size)
                        assertEquals(before, readSnapshot(file))
                        release.countDown()
                        if (automatic) {
                            rpc.response("operation", "prompt")
                            rpc.until("agent_settled")
                        } else {
                            assertEquals("applied", rpc.response("operation", "compact").data().string("status"))
                        }
                        rpc.setModel("idle", "unbudgeted")
                        rpc.response("idle", "set_model")
                        rpc.finish()
                    }
                    assertTrue(fixture.requests.all { it.body.string("model") == "fixture-model" })
                    assertEquals(ModelId("openai", "unbudgeted"), readSnapshot(file).entries.last().modelChange)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun carriesTheSelectedConfigurationAcrossLogReplacementAndPersistsRepeatedSelections() = withTempDirectory { workspace ->
        val file = workspace.resolve("target.jsonl")
        runBlocking {
            val log = SessionLog.create(JvmSessionStorage(file), "target", workspace.toRealPath().toString(), 123)
            val position = log.append(log.snapshot().position, "user", 124, Message.User("Saved history"))
            log.appendModelChange(position, "recorded-model", 125, ModelId("other", "recorded"))
        }
        val bytes = Files.readAllBytes(file)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Continue"), finish()) }.use { fixture ->
            fixture.modelProcess(workspace, "--no-tools").use { rpc ->
                rpc.setModel("select", "alternate")
                rpc.response("select", "set_model")
                rpc.switchSession("attach", file.toString())
                rpc.response("attach", "switch_session")
                rpc.send("get_state", "attached")
                val state = rpc.response("attached", "get_state").data()
                assertEquals("alternate", state.getValue("model").jsonObject.string("id"))
                assertTrue(state.flag("autoCompactionEnabled"))
                assertContentEquals(bytes, Files.readAllBytes(file))
                rpc.send("prompt", "continue", "Attached prompt")
                rpc.response("continue", "prompt")
                rpc.until("agent_settled")
                rpc.send("new_session", "fresh")
                rpc.response("fresh", "new_session")
                rpc.send("get_state", "fresh-state")
                val fresh = rpc.response("fresh-state", "get_state").data()
                assertEquals("alternate", fresh.getValue("model").jsonObject.string("id"))
                assertTrue(fresh.flag("autoCompactionEnabled"))
                val freshFile = Path.of(fresh.string("sessionFile"))
                assertTrue(readSnapshot(freshFile).entries.isEmpty())
                for (id in listOf("same-1", "same-2")) {
                    rpc.setModel(id, "alternate")
                    rpc.response(id, "set_model")
                }
                assertEquals(2, readSnapshot(freshFile).entries.count { it.kind == Kind.MODEL_CHANGE })
                rpc.finish()
            }
            assertEquals("alternate", fixture.requests.single().body.string("model"))
            assertEquals(listOf("Saved history", "Attached prompt"), fixture.requests.single().body.messages().map { it.string("content") })
        }
    }

    @Test
    fun finishesAnAdmittedModelWriteBeforeQueuedAbortStateAndEof() = withTempDirectory { workspace ->
        val file = workspace.resolve("commit.jsonl")
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val storage = JvmSessionStorage(file)
        var pause = false
        val gatedStorage = object : SessionStorage {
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
                            val log = SessionLog.create(gatedStorage, "commit", workspace.toRealPath().toString(), 123)
                            val session = CliSession("commit", Instant.EPOCH, workspace, file, log)
                            val endpoint = Url("http://127.0.0.1:1")
                            val initial = OpenAiChatCompletionsProvider(client, endpoint, OpenAiChatModel(ModelId("openai", "first"), 64, 64))
                            val alternate = OpenAiChatCompletionsProvider(client, endpoint, OpenAiChatModel(ModelId("openai", "alternate"), 128, 128))
                            val tools = ToolRegistry()
                            val persistent = AgentSession.attach(this, log, initial, initial.model.id, tools)
                            pause = true
                            val run = async {
                                runRpc(session, persistent, initial, tools, null, JsonOutput(PrintStream(bytes)), stdin,
                                    listOf(RpcModelConfiguration(initial, null), RpcModelConfiguration(alternate, null)))
                            }
                            try {
                                commands.appendLine("""{"id":"select","type":"set_model","provider":"openai","modelId":"alternate"}""")
                                commands.flush()
                                writing.await()
                                assertEquals(initial.model.id, persistent.model)
                                assertEquals(1, Files.readAllLines(file).size)
                                commands.appendLine("""{"id":"abort","type":"abort"}""")
                                commands.appendLine("""{"id":"state","type":"get_state"}""")
                                commands.close()
                            } finally {
                                release.complete(Unit)
                            }
                            assertEquals(CliResult(0), run.await())
                            assertEquals(alternate.model.id, persistent.model)
                        }
                    }
                }
            }
        }
        val records = bytes.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()
        assertEquals(listOf("select", "abort", "state"), records.map { it.string("id") })
        assertTrue(records.all { it.flag("success") })
        assertEquals("alternate", records.last().data().getValue("model").jsonObject.string("id"))
        assertEquals(ModelId("openai", "alternate"), readSnapshot(file).entries.single().modelChange)
    }
}

private fun JsonObject.data(): JsonObject = getValue("data").jsonObject

private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean

private fun ChatFixture.modelProcess(workspace: Path, vararg options: String): RpcProcess {
    Files.writeString(workspace.resolve("models.json"), RPC_MODELS)
    return rpcProcess(workspace, "--rpc-models", "models.json", *options)
}
