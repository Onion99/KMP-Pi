package pi.cli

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
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import pi.ai.Message
import pi.ai.StopReason
import pi.session.SessionRecord.Kind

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
                rpc.send("abort")
                rpc.response(null, "abort")
                rpc.send("get_state", "valid")
                rpc.response("valid", "get_state")
                rpc.finish()
                assertEquals(11, rpc.records.size)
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
                fixture.rpcProcess(workspace, "--new-session", file.fileName.toString()).use { rpc ->
                    rpc.send("prompt", "active", "Save the draft")
                    rpc.response("active", "prompt")
                    rpc.untilDelta()
                    rpc.send("get_state", "during")
                    rpc.send("prompt", "busy", "Concurrent")
                    rpc.send("abort", "cancel")
                    rpc.send("get_state", "after")
                    val during = rpc.response("during", "get_state").getValue("data").jsonObject
                    assertTrue(during.flag("isStreaming"))
                    assertEquals(1L, during.getValue("runId").jsonPrimitive.long)
                    assertEquals(file.toRealPath().toString(), during.string("sessionFile"))
                    assertEquals("The session is busy.", rpc.response("busy", "prompt", success = false).string("error"))
                    val settled = rpc.until("agent_settled")
                    assertTrue(settled.flag("aborted"))
                    assertEquals("agent_end", rpc.records[rpc.records.lastIndex - 1].string("type"))
                    val abort = rpc.response("cancel", "abort")
                    assertEquals(abort, rpc.records[rpc.records.indexOf(settled) + 1])
                    val after = rpc.response("after", "get_state").getValue("data").jsonObject
                    assertFalse(after.flag("isStreaming"))
                    assertFalse("runId" in after)
                    rpc.finish()
                    assertEquals(listOf("active", "during", "busy", "cancel", "after"), rpc.responseIds())
                    runBlocking { withTimeout(10_000) { disconnected.await() } }

                    val saved = readSnapshot(file)
                    assertEquals(during.string("sessionId"), saved.header.sessionId)
                    assertEquals(Message.User("Save the draft"), saved.entries.first().payload)
                    val assistant = assertIs<Message.Assistant>(saved.entries.last().payload)
                    assertEquals(StopReason.Aborted, assistant.stopReason)
                }
                fixture.rpcProcess(workspace, "--session", file.fileName.toString()).use { rpc ->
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
    fun reportsAPersistenceFailureInSettlementAndRejectsFurtherPrompts() = withTempDirectory { workspace ->
        val file = workspace.resolve("failure.jsonl")
        val lock = workspace.resolve("failure.jsonl.lock")
        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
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
                rpc.finish(exitCode = 1, diagnostic = "kmp-pi: $REOPEN_SESSION\n")
                assertContentEquals(header, Files.readAllBytes(file))
                assertEquals(listOf("ready", "first", "second"), rpc.responseIds())
            }
            assertTrue(fixture.requests.isEmpty())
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
                        rpc.send("prompt", "busy", "Another prompt")
                        rpc.response("busy", "prompt", success = false)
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
                        assertEquals(listOf("during", "busy", "preflight", "cancel", "next"), rpc.responseIds())
                    }
                assertEquals(3, fixture.requests.size)
                val resumed = fixture.requests.last().body.messages()
                assertEquals(
                    listOf("Summary of earlier conversation\n\nEarlier decisions", "Recent task", "Continue"),
                    resumed.map { it.string("content") },
                )
                val entries = readSnapshot(file).entries
                assertEquals(before.entries, entries.dropLast(3))
                assertEquals(listOf(Kind.COMPACTION, Kind.MESSAGE, Kind.MESSAGE), entries.takeLast(3).map { it.kind })
            } finally {
                stop.countDown()
            }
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

private fun rpcArgs(workspace: Path, fixture: ChatFixture): Array<String> = arrayOf(
    "--mode", "rpc", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
)

private fun ChatFixture.rpcProcess(workspace: Path, vararg options: String): RpcProcess {
    val stderr = workspace.resolve("rpc.stderr")
    val process = cliProcessBuilder(*rpcArgs(workspace, this), *options).redirectError(stderr.toFile()).start()
    return RpcProcess(process, stderr)
}

private class RpcProcess(private val process: Process, private val stderr: Path) : AutoCloseable {
    private val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "rpc-test-reader").apply { isDaemon = true } }
    val records = mutableListOf<JsonObject>()

    fun send(type: String, id: String? = null, message: String? = null) {
        val record = jsonRecord(type) {
            id?.let { put("id", it) }
            message?.let { put("message", it) }
        }
        writeLine(record.toString())
    }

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
        generateSequence(::read).first(matches)
    }.get(15, SECONDS)

    private fun read(): JsonObject? = reader.readLine()?.let { Json.parseToJsonElement(it).jsonObject.also(records::add) }
}

private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
