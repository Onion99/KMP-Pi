package pi.cli

import com.sun.net.httpserver.HttpExchange
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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

class JsonModeTest {
    @Test
    fun emitsPiShapedRecordsInOrderAcrossAReadAndFinalResponse() = withTempDirectory { workspace ->
        val text = "数学\u2028段落\u2029🙂\n尾行\r\n"
        Files.writeString(workspace.resolve("note.txt"), text)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(
                    """{"choices":[{"delta":{"reasoning_content":"draft"}}]}""",
                    toolCall("read-1", "read", """{"path":"""),
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"name":"","arguments":"\"note.txt\"}"}}]}}]}""",
                    finish("tool_calls"),
                )
                1 -> exchange.respondSse(
                    delta(text),
                    finish(),
                    """{"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":4,"total_tokens":24,"prompt_tokens_details":{"cached_tokens":8}}}""",
                )
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val result = runCliProcess(
                "--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--cwd",
                workspace.toString(), "Read note.txt", apiKey = "fixture-key",
            )
            assertEquals(0, result.code)
            assertEquals("", result.stderr)
            assertFalse(result.stdout.contains("fixture-key"))
            assertFalse(result.stdout.contains('\r'))
            assertTrue(result.stdout.contains("\u2028"))
            assertTrue(result.stdout.contains("\u2029"))
            val records = records(result.stdout)
            val header = records.first()
            assertEquals(3, header.getValue("version").jsonPrimitive.int)
            assertEquals(workspace.toRealPath().toString(), header.string("cwd"))
            UUID.fromString(header.string("id"))
            Instant.parse(header.string("timestamp"))

            assertEquals(
                listOf(
                    "session", "agent_start", "turn_start", "message_start:user", "message_end:user",
                    "message_start:assistant", "thinking_start", "thinking_delta", "thinking_end",
                    "toolcall_start", "toolcall_end", "message_end:assistant",
                    "tool_execution_start", "tool_execution_end", "message_start:toolResult", "message_end:toolResult",
                    "turn_end", "turn_start", "message_start:assistant", "text_start", "text_delta", "text_end",
                    "message_end:assistant", "turn_end", "agent_end", "agent_settled",
                ),
                records.map { it.eventName() },
            )
            for (update in records.filter { it.string("type") == "message_update" }) {
                assertEquals(setOf("type", "assistantMessageEvent", "usage"), update.keys)
                assertFalse("partial" in update.obj("assistantMessageEvent"))
                assertEquals(0, update.obj("usage").obj("cost").getValue("total").jsonPrimitive.int)
            }

            val firstAssistantStart = records.first { it.eventName() == "message_start:assistant" }.obj("message")
            val firstAssistantEnd = records.first { it.eventName() == "message_end:assistant" }.obj("message")
            assertEquals("pending", firstAssistantStart.string("stopReason"))
            assertEquals("toolUse", firstAssistantEnd.string("stopReason"))
            assertEquals(firstAssistantStart["timestamp"], firstAssistantEnd["timestamp"])
            assertTrue(firstAssistantStart.getValue("timestamp").jsonPrimitive.long > 0)
            assertEquals("openai-completions", firstAssistantEnd.string("api"))
            assertEquals("openai", firstAssistantEnd.string("provider"))
            assertEquals("fixture-model", firstAssistantEnd.string("model"))
            assertEquals("draft", firstAssistantEnd.objects("content")[0].string("thinking"))
            val call = records.first { it.eventName() == "toolcall_start" }.obj("assistantMessageEvent")
            assertEquals("read-1", call.string("id"))
            assertEquals("read", call.string("toolName"))
            assertEquals(1, call.getValue("contentIndex").jsonPrimitive.int)
            val start = records.first { it.eventName() == "tool_execution_start" }
            assertEquals("note.txt", start.obj("args").string("path"))
            val end = records.first { it.eventName() == "tool_execution_end" }
            assertEquals("read-1", end.string("toolCallId"))
            assertFalse(end.getValue("isError").jsonPrimitive.boolean)
            val toolMessage = records.first { it.eventName() == "message_end:toolResult" }.obj("message")
            assertTrue(end.getValue("durationMs").jsonPrimitive.long >= 0)
            assertEquals(end["durationMs"], toolMessage["durationMs"])
            assertEquals(end.obj("result")["details"], toolMessage["details"])
            assertEquals(listOf(toolMessage), records.first { it.eventName() == "turn_end" }.objects("toolResults"))
            assertEquals("read-1", fixture.requests.last().body.messages().last().string("tool_call_id"))
            assertFalse("durationMs" in fixture.requests.last().body.messages().last())
            assertEquals(toolMessage.objects("content").single().string("text"), fixture.requests.last().body.messages().last().string("content"))

            val endedMessages = records.filter { it.string("type") == "message_end" }.map { it.obj("message") }
            val final = endedMessages.last()
            assertEquals(text, final.objects("content").single().string("text"))
            assertEquals("stop", final.string("stopReason"))
            val usage = final.obj("usage")
            assertEquals(12, usage.getValue("input").jsonPrimitive.int)
            assertEquals(4, usage.getValue("output").jsonPrimitive.int)
            assertEquals(8, usage.getValue("cacheRead").jsonPrimitive.int)
            assertEquals(24, usage.getValue("totalTokens").jsonPrimitive.int)
            val agentEnd = records[records.lastIndex - 1]
            assertEquals(endedMessages, agentEnd.objects("messages"))
            assertFalse(agentEnd.getValue("willRetry").jsonPrimitive.boolean)
            assertFalse(records.last().getValue("aborted").jsonPrimitive.boolean)
        }
    }

    @Test
    fun carriesToolProgressWithTheOriginalCallArguments() {
        val isWindows = File.separatorChar == '\\'
        val tool = if (isWindows) "powershell" else "bash"
        val command = if (isWindows) "Write-Output 'progress'" else "printf '%s\\n' 'progress'"
        ChatFixture { index, exchange ->
            if (index == 0) {
                exchange.respondSse(toolCall("progress-1", tool, """{"command":${JsonPrimitive(command)}}"""), finish("tool_calls"))
            } else {
                exchange.respondSse(delta("done"), finish())
            }
        }.use { fixture ->
            val result = runCliProcess(
                "--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--allow-shell", "--tools", tool, "Report progress",
            )
            assertEquals(0, result.code)
            assertEquals("", result.stderr)
            val tools = records(result.stdout).filter { it.string("type").startsWith("tool_execution_") }
            val started = tools.first()
            val ended = tools.last()
            assertEquals("tool_execution_start", started.string("type"))
            assertEquals("tool_execution_end", ended.string("type"))
            assertTrue(tools.all { it.string("toolCallId") == "progress-1" && it.string("toolName") == tool })
            val updates = tools.drop(1).dropLast(1)
            assertTrue(updates.isNotEmpty())
            assertTrue(updates.all { it.string("type") == "tool_execution_update" && it["args"] == started["args"] })
            assertTrue(updates.any { it.obj("partialResult").objects("content").single().string("text").contains("progress") })
            assertFalse(ended.getValue("isError").jsonPrimitive.boolean)
        }
    }

    @Test
    fun modelErrorsAndLengthStopAreReportedInJsonWhileUsageErrorsGoToStderr() = withTempDirectory { workspace ->
        ChatFixture { index, exchange ->
            if (index == 0) {
                exchange.respondSse(delta("partial"), """{"error":{"message":"fixture-private-token"}}""")
            } else {
                exchange.respondSse(
                    delta("truncated"),
                    toolCall("incomplete", "write", """{"path":"created.txt","content":"""),
                    finish("length"),
                )
            }
        }.use { fixture ->
            val args = arrayOf(
                "-p", "--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--cwd", workspace.toString(), "--allow-write", "Send",
            )
            val invalid = runCliProcess("--mode", "invalid", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send")
            assertEquals(2, invalid.code)
            assertEquals("", invalid.stdout)
            assertTrue(invalid.stderr.contains("--mode must be json or rpc."))
            assertTrue(fixture.requests.isEmpty())

            val failure = runCliProcess(*args)
            assertEquals(0, failure.code)
            assertEquals("", failure.stderr)
            assertFalse(failure.stdout.contains("fixture-private-token"))
            val failedMessage = records(failure.stdout).first { it.eventName() == "message_end:assistant" }.obj("message")
            assertEquals("error", failedMessage.string("stopReason"))
            assertTrue(failedMessage.string("errorMessage").isNotBlank())
            assertEquals("partial", failedMessage.objects("content").single().string("text"))

            val length = runCliProcess(*args)
            assertEquals(0, length.code)
            assertEquals("", length.stderr)
            val lengthEvents = records(length.stdout)
            val truncated = lengthEvents.first { it.eventName() == "message_end:assistant" }.obj("message")
            assertEquals("length", truncated.string("stopReason"))
            assertEquals("truncated", truncated.objects("content")[0].string("text"))
            val toolEnd = lengthEvents.first { it.eventName() == "tool_execution_end" }
            assertTrue(toolEnd.getValue("isError").jsonPrimitive.boolean)
            assertEquals("incomplete", toolEnd.string("toolCallId"))
            assertFalse("durationMs" in toolEnd)
            assertFalse("durationMs" in lengthEvents.first { it.eventName() == "message_end:toolResult" }.obj("message"))
            assertFalse(Files.exists(workspace.resolve("created.txt")))
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun slowProcessPipeStreamsBeforeCompletionAndKeepsEveryDelta() = withTempDirectory { directory ->
        val sendBurst = CountDownLatch(1)
        val burstStarted = CountDownLatch(1)
        val deltas = List(320) { "$it ${"x".repeat(1024)}" }
        ChatFixture { _, exchange ->
            exchange.beginSse()
            exchange.responseBody.use { output ->
                output.sendData(delta("first"))
                if (!sendBurst.await(15, TimeUnit.SECONDS)) return@use
                burstStarted.countDown()
                for (fragment in deltas) output.write("data: ${delta(fragment)}\n\n".encodeToByteArray())
                output.sendData(finish())
                output.sendData("[DONE]")
            }
        }.use { fixture ->
            val stderr = directory.resolve("stderr")
            val process = cliProcessBuilder("--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send")
                .redirectError(stderr.toFile())
                .start()
            val readers = Executors.newSingleThreadExecutor { Thread(it, "test-json-pipe").apply { isDaemon = true } }
            try {
                val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
                val prefix = readers.submit<String> {
                    buildString {
                        while (true) {
                            val line = checkNotNull(reader.readLine()) { "The CLI closed stdout before its first delta" }
                            appendLine(line)
                            if (Json.parseToJsonElement(line).jsonObject.eventName() == "text_delta") break
                        }
                    }
                }.get(15, TimeUnit.SECONDS)
                assertEquals("first", records(prefix).last().obj("assistantMessageEvent").string("delta"))

                sendBurst.countDown()
                assertTrue(burstStarted.await(10, TimeUnit.SECONDS))
                assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS), "The CLI should still be streaming into the pipe")
                val remainder = readers.submit<String> { reader.use { it.readText() } }
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Installed CLI did not exit")
                assertEquals(0, process.exitValue(), Files.readString(stderr))
                val events = records(prefix + remainder.get(5, TimeUnit.SECONDS))
                val observed = events.filter { it.eventName() == "text_delta" }.map { it.obj("assistantMessageEvent").string("delta") }
                assertEquals(listOf("first") + deltas, observed)
                val final = events.first { it.eventName() == "message_end:assistant" }.obj("message")
                assertEquals(observed.joinToString(""), final.objects("content").single().string("text"))
                assertEquals(listOf("turn_end", "agent_end", "agent_settled"), events.takeLast(3).map { it.eventName() })
            } finally {
                sendBurst.countDown()
                if (process.isAlive) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
                readers.shutdownNow()
            }
        }
    }

    @Test
    fun cancellingWhileTheWriterIsBlockedClosesSseAndLetsAReaderRecoverTheTail() = runBlocking {
        val bytes = ByteArrayOutputStream()
        val writerBlocked = CompletableDeferred<Unit>()
        val releaseWriter = CountDownLatch(1)
        val stopFixture = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        val stdout = PrintStream(object : OutputStream() {
            override fun write(byte: Int) = bytes.write(byte)

            override fun write(data: ByteArray, offset: Int, length: Int) {
                bytes.write(data, offset, length)
                if (data.decodeToString(offset, offset + length).contains("\"type\":\"text_delta\"") &&
                    writerBlocked.complete(Unit)
                ) {
                    check(releaseWriter.await(20, TimeUnit.SECONDS)) { "The test did not release stdout" }
                }
            }
        }, true)
        ChatFixture { _, exchange -> exchange.streamPartialUntilStopped(stopFixture, disconnected) }.use { fixture ->
            val output = JsonOutput(stdout)
            try {
                withTimeout(15_000) {
                    val run = launch {
                        runCli(arrayOf("--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send"), null, output)
                    }
                    writerBlocked.await()
                    run.cancelAndJoin()
                    assertTrue(run.isCancelled)
                    disconnected.await()
                    releaseWriter.countDown()
                    output.await()
                }
            } finally {
                releaseWriter.countDown()
                stopFixture.countDown()
            }
            val events = records(bytes.toByteArray().decodeToString())
            val cancelled = events.first { it.eventName() == "message_end:assistant" }.obj("message")
            assertEquals("aborted", cancelled.string("stopReason"))
            assertEquals("partial", cancelled.objects("content").single().string("text"))
            assertEquals(listOf("turn_end", "agent_end", "agent_settled"), events.takeLast(3).map { it.eventName() })
            assertTrue(events.last().getValue("aborted").jsonPrimitive.boolean)
        }
    }

    @Test
    fun failedStdoutCancelsTheActiveResponseAndReturnsADiagnostic() = runBlocking {
        val stopFixture = CountDownLatch(1)
        val disconnected = CompletableDeferred<Unit>()
        val stdout = PrintStream(object : OutputStream() {
            override fun write(byte: Int) = Unit

            override fun write(data: ByteArray, offset: Int, length: Int) {
                if (data.decodeToString(offset, offset + length).contains("\"type\":\"text_delta\"")) {
                    throw IOException("test pipe closed")
                }
            }
        }, true)
        ChatFixture { _, exchange -> exchange.streamPartialUntilStopped(stopFixture, disconnected) }.use { fixture ->
            try {
                withTimeout(15_000) {
                    val args = arrayOf("--mode", "json", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send")
                    val result = runCli(args, null, JsonOutput(stdout))
                    assertEquals(CliResult(1, diagnostic = "Could not write to stdout."), result)
                    disconnected.await()
                }
            } finally {
                stopFixture.countDown()
            }
        }
    }
}

private fun OutputStream.sendData(frame: String) {
    write("data: $frame\n\n".encodeToByteArray())
    flush()
}

internal fun HttpExchange.streamPartialUntilStopped(stop: CountDownLatch, disconnected: CompletableDeferred<Unit>) {
    beginSse()
    responseBody.use { output ->
        try {
            output.sendData(delta("partial"))
            val heartbeat = ": heartbeat\n\n".encodeToByteArray()
            while (!stop.await(50, TimeUnit.MILLISECONDS)) {
                output.write(heartbeat)
                output.flush()
            }
        } catch (_: IOException) {
            disconnected.complete(Unit)
        }
    }
}

private fun records(output: String): List<JsonObject> {
    assertTrue(output.endsWith("\n"), "The last JSONL record must end in LF")
    return output.dropLast(1).split('\n').map { Json.parseToJsonElement(it).jsonObject }
}

private fun JsonObject.eventName(): String = when (val type = string("type")) {
    "message_update" -> obj("assistantMessageEvent").string("type")
    "message_start", "message_end" -> "$type:${obj("message").string("role")}"
    else -> type
}

private fun JsonObject.obj(field: String): JsonObject = getValue(field).jsonObject

private fun JsonObject.objects(field: String): List<JsonObject> = getValue(field).jsonArray.map { it.jsonObject }
