package pi.provider.http

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.Url
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentEvent
import pi.agent.core.AgentRunner
import pi.agent.core.AgentTool
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolContext
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelFailure
import pi.ai.ModelId
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolDefinition
import pi.ai.Usage

class OpenAiChatCompletionsProviderTest {
    @Test
    fun agentReplaysToolResultsAndCollectsUsageAfterFinish() = runBlocking {
        val executedCalls = mutableListOf<String>()
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("value") { put("type", "string") } }
        }
        val echo = object : AgentTool {
            override val definition = ToolDefinition("echo", "Echo a value", schema)
            override fun validate(arguments: JsonObject): String? = null

            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                executedCalls.add(context.toolCallId)
                val text = arguments.getValue("value").jsonPrimitive.content
                return ToolResult(listOf(ContentBlock.Text(text)), details = buildJsonObject { put("private", true) })
            }
        }
        ChatFixture { index, exchange ->
            if (index == 0) {
                val toolStream = (
                    ": heartbeat\n\n" +
                        """data: {"choices":[{"delta":
                          |data: {"reasoning_content":"准备","content":"调用","tool_calls":[{"index":1,"id":"call-b","type":"function","function":{"name":"echo","arguments":"{\"value\":"}},{"index":0,"id":"call-a","function":{"name":"echo","arguments":"{\"value\":\"界"}}]}}]}
                        """.trimMargin() + "\n\n" +
                        frame("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"面\"}"}},{"index":1,"function":{"arguments":"\"第二\"}"}}]}}]}""") +
                        finish("tool_calls") +
                        frame("""{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":0,"total_tokens":10,"prompt_tokens_details":{"cached_tokens":2,"cache_write_tokens":1}}}""") +
                        frame("[DONE]")
                    ).replace("\n", "\r\n").encodeToByteArray()
                val split = toolStream.indexOfFirst { it < 0 } + 1
                val output = exchange.startSse()
                output.write(toolStream, 0, split)
                output.flush()
                output.write(toolStream, split, toolStream.size - split)
            } else {
                exchange.respondSse(text("完成") + finish())
            }
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                withTimeout(10_000) {
                    val provider = fixture.provider(client)
                    val runner = AgentRunner(
                        this,
                        provider,
                        provider.model.id,
                        ToolRegistry(listOf(echo)),
                        initialMessages = listOf(Message.System("Use the echo tool")),
                    )
                    val run = assertIs<PromptResult.Accepted>(runner.prompt("检查输出")).run
                    val events = run.events.toList()
                    val result = run.awaitResult()
                    assertEquals(RunStopReason.Completed, result.reason)
                    assertEquals(listOf("call-a", "call-b"), executedCalls)
                    assertEquals(
                        listOf(ModelEvent.ThinkingDelta(0, "准备"), ModelEvent.TextDelta(1, "调用"), ModelEvent.TextDelta(0, "完成")),
                        events.filterIsInstance<AgentEvent.MessageUpdated>().map { it.delta },
                    )
                    val assistant = result.messages.filterIsInstance<Message.Assistant>()
                    assertEquals(Usage(7, 0, 2, 1, 10), assistant.first().usage)
                    assertEquals(listOf(ContentBlock.Text("完成")), assistant.last().content)

                    val requests = fixture.requests.toList()
                    assertEquals(2, requests.size)
                    assertEquals("POST", requests.first().method)
                    assertEquals("Bearer fixture-key", requests.first().authorization)
                    assertEquals("text/event-stream", requests.first().accept)
                    val first = requests.first().body
                    assertEquals("fixture-model", first.getValue("model").jsonPrimitive.content)
                    assertEquals("true", first.getValue("stream").jsonPrimitive.content)
                    assertEquals("64", first.getValue("max_completion_tokens").jsonPrimitive.content)
                    assertEquals("true", first.getValue("stream_options").jsonObject.getValue("include_usage").jsonPrimitive.content)
                    val function = first.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject
                    assertEquals(schema, function["parameters"])
                    val history = requests.last().body.getValue("messages").jsonArray.map { it.jsonObject }
                    assertEquals(listOf("system", "user", "assistant", "tool", "tool"), history.map { it.string("role") })
                    assertEquals("检查输出", history[1].string("content"))
                    val callIds = history[2].getValue("tool_calls").jsonArray.map { it.jsonObject.string("id") }
                    assertEquals(executedCalls, callIds)
                    assertEquals(executedCalls, history.takeLast(2).map { it.string("tool_call_id") })
                    assertEquals(listOf("界面", "第二"), history.takeLast(2).map { it.string("content") })
                    assertFalse(requests.last().body.toString().contains("准备"))
                    assertFalse(requests.last().body.toString().contains("private"))
                }
            }
        }
    }

    @Test
    fun newPromptSkipsIncompleteAssistantHistory() = runBlocking {
        val abortedCall = ContentBlock.ToolCall("aborted-call", "echo", buildJsonObject {})
        val previousAbort = listOf(
            Message.User("first"),
            Message.Assistant(listOf(ContentBlock.Text("aborted"), abortedCall), StopReason.Aborted),
            Message.ToolResult(abortedCall.id, abortedCall.name, listOf(ContentBlock.Text("cancelled"))),
        )
        ChatFixture { index, exchange ->
            val response = if (index == 0) {
                text("partial") + frame("""{"error":{"code":"server_error"}}""")
            } else {
                text("complete") + finish()
            }
            exchange.respondSse(response)
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                withTimeout(10_000) {
                    val provider = fixture.provider(client)
                    val runner = AgentRunner(this, provider, modelId, initialMessages = previousAbort)

                    val failed = assertIs<PromptResult.Accepted>(runner.prompt("second")).run.awaitResult()
                    assertIs<RunStopReason.ModelError>(failed.reason)
                    val partial = assertIs<Message.Assistant>(failed.messages.last())
                    assertEquals(listOf(ContentBlock.Text("partial")), partial.content)
                    val next = assertIs<PromptResult.Accepted>(runner.prompt("third")).run.awaitResult()
                    assertEquals(RunStopReason.Completed, next.reason)

                    val history = fixture.requests.last().body.getValue("messages").jsonArray.map { it.jsonObject }
                    assertEquals(listOf("user", "user", "user"), history.map { it.string("role") })
                    assertEquals(listOf("first", "second", "third"), history.map { it.string("content") })
                    assertTrue(partial in runner.snapshot().messages)
                }
            }
        }
    }

    @Test
    fun closesIncompleteToolHistoryBeforeReplayingTheNextMessage() = runBlocking {
        val answered = ContentBlock.ToolCall("answered", "echo", buildJsonObject {})
        val missing = answered.copy(id = "missing")
        val dangling = answered.copy(id = "dangling")
        val answer = Message.ToolResult(answered.id, answered.name, listOf(ContentBlock.Text("")))
        val history = listOf(
            Message.User("first"),
            Message.Assistant(listOf(answered, missing), StopReason.ToolUse),
            Message.System("remember this"),
            answer,
            answer.copy(content = listOf(ContentBlock.Text("duplicate"))),
            Message.Assistant(listOf(ContentBlock.Thinking("private")), StopReason.Stop),
            Message.User("second"),
            Message.Assistant(listOf(dangling), StopReason.ToolUse),
        )
        ChatFixture { _, exchange -> exchange.respondSse(text("complete") + finish()) }.use { fixture ->
            HttpClient(CIO).use { client ->
                withTimeout(10_000) {
                    fixture.provider(client).stream(ModelRequest(modelId, history)).toList()
                    val replay = fixture.requests.single().body.getValue("messages").jsonArray.map { it.jsonObject }
                    assertEquals(
                        listOf("user", "assistant", "tool", "tool", "system", "user", "assistant", "tool"),
                        replay.map { it.string("role") },
                    )
                    val results = replay.filter { it.string("role") == "tool" }
                    assertEquals(listOf("answered", "missing", "dangling"), results.map { it.string("tool_call_id") })
                    assertEquals(
                        listOf("(no tool output)", "No result provided", "No result provided"),
                        results.map { it.string("content") },
                    )
                    assertEquals("remember this", replay[4].string("content"))
                }
            }
        }
    }

    @Test
    fun retriesRecoverableResponsesBeforeProgress() = runBlocking {
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondError(429, "rate_limit_exceeded", retryAfter = "0")
                1 -> exchange.respondError(503, "server_error", retryAfter = "0")
                else -> exchange.respondSse(text("ok") + finish() + frame("[DONE]"))
            }
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val events = withTimeout(10_000) { fixture.provider(client, maxRetries = 2).stream(request).toList() }
                assertEquals(listOf(ModelEvent.TextDelta(0, "ok")), events.filterIsInstance<ModelEvent.Delta>())
                assertEquals(StopReason.Stop, events.terminal().stopReason)
                assertEquals(3, fixture.requests.size)
                assertTrue(fixture.requests.none { "tools" in it.body })
            }
        }
    }

    @Test
    fun reportsRedactedHttpFailuresAndLeavesPermanentFailuresUnretried() = runBlocking {
        val statuses = listOf(401, 400, 429, 408, 429)
        val codes = listOf("invalid_api_key", "context_length_exceeded", "insufficient_quota", "timeout", "rate_limit_exceeded")
        ChatFixture { index, exchange ->
            val retryAfter = if (index < 3) "0" else "600"
            exchange.respondError(statuses[index], codes[index], retryAfter)
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val provider = fixture.provider(client, maxRetries = 1)
                val failures = withTimeout(10_000) {
                    statuses.map { assertIs<ModelFailure.Provider>(provider.stream(request).toList().terminal().failure()) }
                }
                assertEquals(listOf("authentication", "context_length_exceeded", "insufficient_quota", "timeout", "rate_limit"), failures.map { it.code })
                assertTrue(failures.none { "fixture-key" in it.message })
                assertEquals(statuses.size, fixture.requests.size)
            }
        }
    }

    @Test
    fun doesNotRetryAfterTextOrToolFragments() = runBlocking {
        ChatFixture { index, exchange ->
            val progress = if (index == 0) {
                text("partial")
            } else {
                frame("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"pending"}]}}]}""")
            }
            exchange.respondSse(progress + frame("""{"error":{"code":"rate_limit_exceeded","message":"fixture-key"}}"""))
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val provider = fixture.provider(client, maxRetries = 2)
                val (withText, withTool) = withTimeout(10_000) {
                    List(2) { provider.stream(request).toList().terminal() }
                }
                assertEquals(listOf(ContentBlock.Text("partial")), withText.content)
                assertTrue(withTool.content.isEmpty())
                assertEquals("rate_limit", assertIs<ModelFailure.Provider>(withText.failure()).code)
                assertEquals(withText.failure(), withTool.failure())
                assertEquals(2, fixture.requests.size)
            }
        }
    }

    @Test
    fun cancellationStopsTheActiveStreamWithoutATerminalEvent() = runBlocking {
        val releaseServer = CountDownLatch(1)
        ChatFixture { _, exchange ->
            val output = exchange.startSse()
            output.write(text("waiting").encodeToByteArray())
            output.flush()
            releaseServer.await(10, TimeUnit.SECONDS)
        }.use { fixture ->
            try {
                HttpClient(CIO).use { client ->
                    withTimeout(10_000) {
                        val received = CompletableDeferred<Unit>()
                        val events = mutableListOf<ModelEvent>()
                        val collection = launch {
                            fixture.provider(client, maxRetries = 1).stream(request).collect {
                                events.add(it)
                                received.complete(Unit)
                            }
                        }
                        received.await()
                        collection.cancelAndJoin()
                        assertEquals(listOf<ModelEvent>(ModelEvent.TextDelta(0, "waiting")), events)
                        assertEquals(1, fixture.requests.size)
                    }
                }
            } finally {
                releaseServer.countDown()
            }
        }
    }

    @Test
    fun rejectsTransportDisconnectEvenAfterFinishReason(): Unit = runBlocking {
        ChatFixture { _, exchange ->
            val data = (text("partial") + finish()).encodeToByteArray()
            val output = exchange.startSse(contentLength = data.size + 128L)
            output.write(data)
            output.flush()
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val assistant = withTimeout(10_000) { fixture.provider(client).stream(request).toList().terminal() }
                assertEquals(listOf(ContentBlock.Text("partial")), assistant.content)
                assertIs<ModelFailure.Stream>(assistant.failure())
            }
        }
    }

    @Test
    fun distinguishesEngineTimeoutFromCallerCancellation() = runBlocking {
        val releaseServer = CountDownLatch(1)
        ChatFixture { _, exchange ->
            val output = exchange.startSse()
            output.write(text("waiting").encodeToByteArray())
            output.flush()
            releaseServer.await(10, TimeUnit.SECONDS)
        }.use { fixture ->
            try {
                HttpClient(CIO) { install(HttpTimeout) { socketTimeoutMillis = 500 } }.use { client ->
                    val assistant = withTimeout(10_000) { fixture.provider(client).stream(request).toList().terminal() }
                    assertEquals("timeout", assertIs<ModelFailure.Provider>(assistant.failure()).code)
                }
            } finally {
                releaseServer.countDown()
            }
        }
    }

    @Test
    fun propagatesCollectorExceptionsWithoutRetry() = runBlocking {
        val collectorError = IOException("collector stopped")
        ChatFixture { _, exchange -> exchange.respondSse(text("ok") + finish()) }.use { fixture ->
            HttpClient(CIO).use { client ->
                withTimeout(10_000) {
                    val failure = assertFailsWith<IOException> {
                        fixture.provider(client, maxRetries = 1).stream(request).collect { throw collectorError }
                    }
                    assertSame(collectorError, failure)
                    assertEquals(1, fixture.requests.size)
                }
            }
        }
    }

    @Test
    fun omitsAuthorizationForBlankApiKeyAndRetriesAfterEmptyDeltaChunk() = runBlocking {
        ChatFixture { index, exchange ->
            if (index == 0) {
                exchange.respondSse(
                    frame("""{"choices":[{"delta":{"content":""}}]}""") +
                        frame("""{"error":{"code":"server_error"}}"""),
                )
            } else {
                exchange.respondSse(text("ok") + finish())
            }
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val events = withTimeout(10_000) {
                    fixture.provider(client, maxRetries = 1, apiKey = "   ").stream(request).toList()
                }
                assertEquals(StopReason.Stop, events.terminal().stopReason)
                assertEquals(2, fixture.requests.size)
                assertTrue(fixture.requests.all { it.authorization == null })
            }
        }
    }

    @Test
    fun classifiesContextOverflowMessagesWithoutCodesAndPreservesRedaction() = runBlocking {
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondJsonError(
                    400,
                    """{"error":{"type":"invalid_request_error","message":"This model's maximum context length is 4096 tokens (secret-marker)"}}""",
                )
                1 -> exchange.respondSse(
                    frame("""{"error":{"message":"prompt is too long: 9000 > 8192 (secret-marker)"}}"""),
                )
                else -> exchange.respondJsonError(
                    429,
                    """{"error":{"message":"Rate limit reached: too many tokens per minute"}}""",
                    retryAfter = "600",
                )
            }
        }.use { fixture ->
            HttpClient(CIO).use { client ->
                val provider = fixture.provider(client, maxRetries = 1)
                val failures = withTimeout(10_000) {
                    List(3) { assertIs<ModelFailure.Provider>(provider.stream(request).toList().terminal().failure()) }
                }
                assertEquals(listOf("context_length_exceeded", "context_length_exceeded", "rate_limit"), failures.map { it.code })
                assertTrue(failures.none { "secret-marker" in it.message })
                assertEquals(3, fixture.requests.size)
            }
        }
    }

    private class ChatFixture(respond: (Int, HttpExchange) -> Unit) : AutoCloseable {
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            var index = 0
            server.createContext("/v1/chat/completions") { exchange ->
                try {
                    val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    requests.add(RecordedRequest(
                        exchange.requestMethod,
                        exchange.requestHeaders.getFirst("Authorization"),
                        exchange.requestHeaders.getFirst("Accept"),
                        Json.parseToJsonElement(body).jsonObject,
                    ))
                    respond(index++, exchange)
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        fun provider(client: HttpClient, maxRetries: Int = 0, apiKey: String? = "fixture-key") = OpenAiChatCompletionsProvider(
            client,
            Url("http://127.0.0.1:${server.address.port}/v1/chat/completions"),
            OpenAiChatModel(modelId, contextWindow = 4096, maxOutputTokens = 64),
            apiKey = apiKey,
            maxRetries = maxRetries,
        )

        override fun close() = server.stop(0)
    }

    private data class RecordedRequest(val method: String, val authorization: String?, val accept: String?, val body: JsonObject)

    private companion object {
        val modelId = ModelId("fixture", "fixture-model")
        val request = ModelRequest(modelId, listOf(Message.User("hello")))

        fun HttpExchange.startSse(contentLength: Long = 0): OutputStream {
            responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
            sendResponseHeaders(200, contentLength)
            return responseBody
        }

        fun HttpExchange.respondSse(data: String) = startSse().write(data.encodeToByteArray())

        fun HttpExchange.respondError(status: Int, code: String, retryAfter: String) =
            respondJsonError(status, """{"error":{"code":"$code","message":"fixture-key"}}""", retryAfter)

        fun HttpExchange.respondJsonError(status: Int, jsonBody: String, retryAfter: String? = null) {
            val body = jsonBody.encodeToByteArray()
            responseHeaders.set("Content-Type", "application/json")
            retryAfter?.let { responseHeaders.set("Retry-After", it) }
            sendResponseHeaders(status, body.size.toLong())
            responseBody.write(body)
        }

        fun frame(data: String) = "data: $data\n\n"
        fun text(value: String) = frame("""{"choices":[{"delta":{"content":"$value"}}]}""")
        fun finish(reason: String = "stop") = frame("""{"choices":[{"delta":{},"finish_reason":"$reason"}]}""")
        fun List<ModelEvent>.terminal() = filterIsInstance<ModelEvent.Finished>().single().message
        fun Message.Assistant.failure() = assertIs<StopReason.Error>(stopReason).failure
        fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    }
}
