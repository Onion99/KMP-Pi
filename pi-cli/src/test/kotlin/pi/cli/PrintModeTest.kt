package pi.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PrintModeTest {
    @Test
    fun printsOnlyTheFinalUtf8AnswerAfterReplayingAWorkspaceRead() = withTempDirectory { workspace ->
        Files.writeString(workspace.resolve("note.txt"), "工作区🙂")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(
                    """{"choices":[{"delta":{"content":"interim","reasoning_content":"private"}}]}""",
                    toolCall("read-1", "read", """{"path":"note.txt"}"""),
                    finish("tool_calls"),
                )
                1 -> exchange.respondSse(
                    delta("完成"),
                    delta("🙂"),
                    finish(),
                    """{"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":4}}""",
                )
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val result = runCliProcess(
                "-p", "--provider", "openai", "--model", "fixture-model", "--endpoint", fixture.endpoint,
                "--cwd", workspace.toString(), "--max-output-tokens", "96", "读取项目文件",
                apiKey = "fixture-key",
            )
            assertEquals(ProcessResult(0, "完成🙂\n", ""), result)
            val requests = fixture.requests.toList()
            assertEquals(listOf("POST", "POST"), requests.map { it.method })
            assertEquals(listOf("Bearer fixture-key", "Bearer fixture-key"), requests.map { it.authorization })
            val first = requests.first().body
            assertEquals("fixture-model", first.string("model"))
            assertEquals("96", first.string("max_completion_tokens"))
            assertEquals(listOf("read", "ls", "find", "grep"), first.toolNames())
            assertEquals("读取项目文件", first.messages().single().string("content"))

            val messages = requests.last().body.messages()
            assertEquals(listOf("user", "assistant", "tool"), messages.map { it.string("role") })
            assertEquals("read-1", messages[1].getValue("tool_calls").jsonArray.single().jsonObject.string("id"))
            assertEquals("read-1", messages[2].string("tool_call_id"))
            assertEquals("工作区🙂", messages[2].string("content"))
            assertFalse(requests.last().body.toString().contains("private"))
        }
    }

    @Test
    fun replaysReadAndEditWithWriteOptInAndAnExactToolSelection() = withTempDirectory { workspace ->
        val note = Files.writeString(workspace.resolve("note.txt"), "old value\n")
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(toolCall("read-1", "read", """{"path":"note.txt"}"""), finish("tool_calls"))
                1 -> exchange.respondSse(
                    toolCall("edit-2", "edit", """{"path":"note.txt","oldText":"old value","newText":"新值"}"""),
                    finish("tool_calls"),
                )
                2 -> exchange.respondSse(delta("更新完成"), finish())
                else -> exchange.sendResponseHeaders(500, -1)
            }
        }.use { fixture ->
            val result = runCliProcess(
                "--print", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--cwd", workspace.toString(),
                "--allow-write", "--tools", "read, edit", "Update note.txt",
            )
            assertEquals(ProcessResult(0, "更新完成\n", ""), result)
            val requests = fixture.requests.toList()
            assertEquals(3, requests.size)
            assertEquals(listOf("read", "edit"), requests.first().body.toolNames())
            val read = requests[1].body.messages().last()
            assertEquals("read-1", read.string("tool_call_id"))
            assertEquals("old value\n", read.string("content"))
            val edit = requests[2].body.messages().last()
            assertEquals("edit-2", edit.string("tool_call_id"))
            assertEquals("Successfully replaced text in note.txt.", edit.string("content"))
            assertEquals("新值\n", Files.readString(note))
        }
    }

    @Test
    fun anUnadvertisedWriteReceivesAnErrorAndLeavesTheWorkspaceUnchanged() = withTempDirectory { workspace ->
        ChatFixture { index, exchange ->
            if (index == 0) {
                exchange.respondSse(
                    toolCall("write-1", "write", """{"path":"created.txt","content":"new"}"""),
                    finish("tool_calls"),
                )
            } else {
                exchange.respondSse(delta("No file was changed."), finish())
            }
        }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--cwd", workspace.toString(),
                "Read only",
            )
            assertEquals(ProcessResult(0, "No file was changed.\n", ""), result)
            val refused = fixture.requests.toList().last().body.messages().last()
            assertEquals("write-1", refused.string("tool_call_id"))
            assertEquals("Unknown tool 'write'", refused.string("content"))
            assertFalse(Files.exists(workspace.resolve("created.txt")))
        }
    }

    @Test
    fun omitsToolsAndBlankCredentialsOnRequest() {
        ChatFixture { _, exchange -> exchange.respondSse(delta("okay"), finish()) }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--no-tools", "--", "-literal prompt",
                apiKey = "   ",
            )
            assertEquals(ProcessResult(0, "okay\n", ""), result)
            val request = fixture.requests.single()
            assertNull(request.authorization)
            assertNull(request.body["tools"])
            assertEquals("-literal prompt", request.body.messages().single().string("content"))
        }
    }

    @Test
    fun advertisesOnlyTheAuthorizedPlatformShellWhenSelected() {
        val shell = if (File.separatorChar == '\\') "powershell" else "bash"
        ChatFixture { _, exchange -> exchange.respondSse(delta("okay"), finish()) }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--allow-shell", "--tools", shell, "Send",
            )
            assertEquals(ProcessResult(0, "okay\n", ""), result)
            assertEquals(listOf(shell), fixture.requests.single().body.toolNames())
        }
    }

    @Test
    fun reportsModelErrorsOnStderrWithoutLeakingPartialTextOrRemoteDetails() {
        ChatFixture { _, exchange ->
            exchange.respondSse(delta("partial"), """{"error":{"message":"remote secret fixture-key"}}""")
        }.use { fixture ->
            val result = runCliProcess("-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send")
            assertEquals(ProcessResult(1, "", "kmp-pi: Chat Completions reported an error\n"), result)
        }
    }

    @Test
    fun printsTruncatedTextAndReturnsFailureWithoutRunningTruncatedToolCalls() = withTempDirectory { workspace ->
        ChatFixture { _, exchange ->
            exchange.respondSse(
                delta("已截断"),
                toolCall("write-1", "write", """{"path":"created.txt","content":"new"}"""),
                finish("length"),
            )
        }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--cwd", workspace.toString(),
                "--allow-write", "Send",
            )
            val diagnostic = "kmp-pi: The response was truncated at the model's output token limit.\n"
            assertEquals(ProcessResult(1, "已截断\n", diagnostic), result)
            assertEquals(1, fixture.requests.size)
            assertFalse(Files.exists(workspace.resolve("created.txt")))
        }
    }

    @Test
    fun helpSucceedsAndInvalidToolSelectionFailsBeforeAnyRequest() {
        val help = runCliProcess("--help")
        assertEquals(0, help.code)
        assertTrue(help.stdout.startsWith("Usage: kmp-pi"))
        assertEquals("", help.stderr)

        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "write", "Send",
            )
            assertEquals(2, result.code)
            assertEquals("", result.stdout)
            assertTrue(result.stderr.startsWith("kmp-pi: --tools requested unavailable tools: write.\n"))
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun invalidEndpointDiagnosticsOmitTheSuppliedUrl() = runBlocking {
        for (url in listOf("/v1/chat/completions", "ftp://example.test", "http://secret@example.test", "http://example.test:65536")) {
            val result = runCli(arrayOf("-p", "--endpoint", url, "--model", "fixture-model", "Send"), null)
            assertEquals(2, result.exitCode)
            assertTrue(result.text.isEmpty())
            assertTrue(result.diagnostic.orEmpty().startsWith("--endpoint must be an absolute HTTP(S) URL"))
            assertFalse(result.diagnostic.orEmpty().contains(url))
        }
    }

    @Test
    fun doesNotFollowEndpointRedirects() {
        ChatFixture { _, exchange ->
            exchange.responseHeaders.set("Location", "/v1/chat/completions/redirect")
            exchange.sendResponseHeaders(307, -1)
        }.use { fixture ->
            val result = runCliProcess(
                "-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send", apiKey = "fixture-key",
            )
            assertEquals(ProcessResult(1, "", "kmp-pi: Chat Completions returned HTTP 307\n"), result)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun cancellationClosesAnActiveResponseWithoutPrintingPartialText() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val stopFixture = CountDownLatch(1)
        ChatFixture { _, exchange ->
            exchange.beginSse()
            exchange.responseBody.use { output ->
                try {
                    output.write("data: ${delta("partial")}\n\n".encodeToByteArray())
                    output.flush()
                    started.complete(Unit)
                    val heartbeat = ": heartbeat\n\n".encodeToByteArray()
                    while (!stopFixture.await(50, TimeUnit.MILLISECONDS)) {
                        output.write(heartbeat)
                        output.flush()
                    }
                } catch (_: IOException) {
                    disconnected.complete(Unit)
                }
            }
        }.use { fixture ->
            var result: CliResult? = null
            try {
                withTimeout(15_000) {
                    val run = launch {
                        result = runCli(arrayOf("-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "Send"), null)
                    }
                    started.await()
                    assertFalse(run.isCompleted)
                    run.cancelAndJoin()
                    assertTrue(run.isCancelled)
                    disconnected.await()
                }
            } finally {
                stopFixture.countDown()
            }
            assertNull(result)
        }
    }
}

internal data class ProcessResult(val code: Int, val stdout: String, val stderr: String)

internal fun cliProcessBuilder(vararg args: String, apiKey: String? = null): ProcessBuilder {
    val javaName = if (File.separatorChar == '\\') "java.exe" else "java"
    val java = Path.of(System.getProperty("java.home"), "bin", javaName).toString()
    val installedLibs = "${System.getProperty("pi.cli.installedLibs")}${File.separator}*"
    return ProcessBuilder(listOf(java, "-Dfile.encoding=US-ASCII", "-cp", installedLibs, "pi.cli.MainKt") + args).apply {
        if (apiKey == null) environment().remove("KMP_PI_API_KEY") else environment()["KMP_PI_API_KEY"] = apiKey
    }
}

internal fun runCliProcess(vararg args: String, apiKey: String? = null): ProcessResult = withTempDirectory { directory ->
    val stdout = directory.resolve("stdout")
    val stderr = directory.resolve("stderr")
    val process = cliProcessBuilder(*args, apiKey = apiKey)
        .redirectOutput(stdout.toFile())
        .redirectError(stderr.toFile())
        .start()
    try {
        assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Installed CLI did not exit")
        ProcessResult(process.exitValue(), Files.readString(stdout), Files.readString(stderr))
    } finally {
        if (process.isAlive) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}

internal fun <T> withTempDirectory(block: (Path) -> T): T {
    val directory = createTempDirectory("kmp-pi-cli-")
    return try {
        block(directory)
    } finally {
        directory.toFile().deleteRecursively()
    }
}

internal data class ChatRequest(val method: String, val authorization: String?, val body: JsonObject)

internal class ChatFixture(respond: (Int, HttpExchange) -> Unit) : AutoCloseable {
    val requests = ConcurrentLinkedQueue<ChatRequest>()
    private val nextRequest = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val endpoint = "http://127.0.0.1:${server.address.port}/v1/chat/completions"

    init {
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                val request = exchange.requestBody.use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
                requests.add(ChatRequest(exchange.requestMethod, exchange.requestHeaders.getFirst("Authorization"), request))
                respond(nextRequest.getAndIncrement(), exchange)
            } finally {
                exchange.close()
            }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}

internal fun HttpExchange.beginSse() {
    responseHeaders.set("Content-Type", "text/event-stream")
    sendResponseHeaders(200, 0)
}

internal fun HttpExchange.respondSse(vararg frames: String) {
    beginSse()
    responseBody.use { output ->
        val stream = (frames.asList() + "[DONE]").joinToString("") { "data: $it\n\n" }.encodeToByteArray()
        val split = stream.indexOfFirst { it < 0 } + 1
        if (split > 0) {
            output.write(stream, 0, split)
            output.flush()
        }
        output.write(stream, split, stream.size - split)
    }
}

internal fun toolCall(id: String, name: String, args: String): String =
    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]}}]}"""

internal fun delta(text: String): String = """{"choices":[{"delta":{"content":${JsonPrimitive(text)}}}]}"""

internal fun finish(reason: String = "stop"): String = """{"choices":[{"finish_reason":"$reason"}]}"""

internal fun JsonObject.string(field: String): String = getValue(field).jsonPrimitive.content

private fun JsonObject.toolNames(): List<String> = getValue("tools").jsonArray.map {
    it.jsonObject.getValue("function").jsonObject.string("name")
}

internal fun JsonObject.messages(): List<JsonObject> = getValue("messages").jsonArray.map { it.jsonObject }
