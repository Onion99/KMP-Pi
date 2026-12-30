package dev.pik.mcp

import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.client.McpClientState
import dev.pik.mcp.client.McpRequestOptions
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpValidatedConfig
import dev.pik.mcp.config.createMcpResultSchema
import dev.pik.mcp.config.createMcpToolName
import dev.pik.mcp.config.isMcpServerOverride
import dev.pik.mcp.config.mcpNamespace
import dev.pik.mcp.config.normalizeMcpInputSchema
import dev.pik.mcp.config.validateMcpServerConfig
import dev.pik.mcp.protocol.CallToolResult
import dev.pik.mcp.protocol.JsonRpcErrorCodes
import dev.pik.mcp.protocol.JsonRpcErrorObject
import dev.pik.mcp.protocol.JsonRpcErrorResponse
import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcNotification
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.protocol.McpError
import dev.pik.mcp.protocol.McpResourceContents
import dev.pik.mcp.protocol.McpRoot
import dev.pik.mcp.protocol.McpTimeoutError
import dev.pik.mcp.protocol.ProgressNotification
import dev.pik.mcp.protocol.STATELESS_PROTOCOL_VERSION
import dev.pik.mcp.protocol.ToolHeaderBinding
import dev.pik.mcp.protocol.ToolHeaderBindingsResult
import dev.pik.mcp.protocol.encodeHeaderValue
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
import dev.pik.mcp.protocol.limitMcpContent
import dev.pik.mcp.protocol.parseJsonRpcMessage
import dev.pik.mcp.protocol.readStatelessResult
import dev.pik.mcp.protocol.toLlmContent
import dev.pik.mcp.protocol.toMcpModelContent
import dev.pik.mcp.protocol.toolHeaderBindings
import dev.pik.mcp.protocol.toolParamHeaders
import dev.pik.mcp.transport.JsonRpcLineReader
import dev.pik.mcp.transport.McpSendOptions
import dev.pik.mcp.transport.McpTransport
import dev.pik.mcp.transport.createInMemoryTransportPair
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class McpClientAndProtocolTest {

    @Test
    fun jsonRpcRoundTripAndLineFraming() {
        val req = JsonRpcRequest(JsonRpcId.NumberId(42), "tools/list", buildJsonObject { put("cursor", "p2") })
        val wire = encodeJsonRpcMessageToString(req)
        val parsed = assertIs<JsonRpcRequest>(parseJsonRpcMessage(wire))
        assertEquals(JsonRpcId.NumberId(42), parsed.id)
        assertEquals("tools/list", parsed.method)

        assertEquals(JsonRpcId.NumberId(7), JsonRpcId.normalizeOwnRequestId(JsonRpcId.StringId("7")))
        assertEquals(JsonRpcId.StringId("abc"), JsonRpcId.normalizeOwnRequestId(JsonRpcId.StringId("abc")))

        val received = mutableListOf<Any>()
        val errors = mutableListOf<Throwable>()
        val reader = JsonRpcLineReader(
            maxMessageBytes = 200,
            maxStderrBytes = 10,
            onMessage = { received += it },
            onError = { errors += it },
        )
        reader.feedStdout(wire.substring(0, 12))
        reader.feedStdout(wire.substring(12) + "\r\n")
        reader.feedStdout("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"pad\":\"${"x".repeat(300)}\"}}\n")
        reader.feedStderr("0123456789abcdef")
        reader.end()

        assertEquals(1, received.size)
        assertEquals(1, errors.size)
        assertEquals("6789abcdef", reader.getStderrTail())
    }

    @Test
    fun statefulClientLifecyclePaginationProgressResourcesAndRoots() = runTest {
        val (clientTransport, serverTransport) = createInMemoryTransportPair(this)
        val notificationsSeen = mutableListOf<String>()
        var cancelledId: JsonRpcId? = null

        serverTransport.onMessage { msg ->
            when (msg) {
                is JsonRpcNotification -> {
                    notificationsSeen += msg.method
                    if (msg.method == "notifications/cancelled") {
                        val raw = msg.params?.get("requestId")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                        if (raw != null) cancelledId = JsonRpcId.NumberId(raw)
                    }
                }
                is JsonRpcRequest -> launch {
                    when (msg.method) {
                        "initialize" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                id = msg.id,
                                result = buildJsonObject {
                                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                    put("capabilities", buildJsonObject {
                                        put("tools", buildJsonObject { put("listChanged", true) })
                                        put("resources", buildJsonObject { put("subscribe", false) })
                                        put("prompts", buildJsonObject {})
                                    })
                                    put("serverInfo", buildJsonObject {
                                        put("name", "mock-mcp")
                                        put("version", "1.0.0")
                                    })
                                    put("instructions", "Use math tools for arithmetic.\nSecond line.")
                                },
                            ),
                        )
                        "ping" -> serverTransport.send(JsonRpcSuccessResponse(msg.id, JsonObject(emptyMap())))
                        "tools/list" -> {
                            val cursor = msg.params?.get("cursor")?.jsonPrimitive?.contentOrNull
                            val resp = if (cursor == null) {
                                buildJsonObject {
                                    put("tools", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "add")
                                            put("description", "Add two numbers")
                                            put("inputSchema", buildJsonObject {
                                                put("type", "object")
                                                put("properties", buildJsonObject {
                                                    put("a", buildJsonObject { put("type", "number") })
                                                    put("b", buildJsonObject { put("type", "number") })
                                                })
                                            })
                                        })
                                    })
                                    put("nextCursor", "page2")
                                }
                            } else {
                                buildJsonObject {
                                    put("tools", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "slow")
                                            put("description", "Slow operation")
                                            put("inputSchema", buildJsonObject { put("type", "object") })
                                        })
                                    })
                                }
                            }
                            serverTransport.send(JsonRpcSuccessResponse(msg.id, resp))
                        }
                        "tools/call" -> {
                            val name = msg.params?.get("name")?.jsonPrimitive?.contentOrNull
                            if (name == "add") {
                                val meta = msg.params["_meta"]?.jsonObject
                                val token = meta?.get("progressToken")
                                if (token != null) {
                                    serverTransport.send(
                                        JsonRpcNotification(
                                            method = "notifications/progress",
                                            params = buildJsonObject {
                                                put("progressToken", token)
                                                put("progress", 50.0)
                                                put("total", 100.0)
                                                put("message", "computing")
                                            },
                                        ),
                                    )
                                }
                                val args = msg.params["arguments"]?.jsonObject
                                val sum = (args?.get("a")?.jsonPrimitive?.content?.toInt() ?: 0) +
                                    (args?.get("b")?.jsonPrimitive?.content?.toInt() ?: 0)
                                serverTransport.send(
                                    JsonRpcSuccessResponse(
                                        id = msg.id,
                                        result = buildJsonObject {
                                            put("content", buildJsonArray {
                                                add(buildJsonObject {
                                                    put("type", "text")
                                                    put("text", "sum=$sum")
                                                })
                                            })
                                            put("structuredContent", buildJsonObject { put("sum", sum) })
                                        },
                                    ),
                                )
                            }
                            // For "slow", intentionally do not respond to test timeout + cancellation
                        }
                        "resources/list" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("resources", buildJsonArray {
                                        add(buildJsonObject {
                                            put("uri", "file:///readme.md")
                                            put("mimeType", "text/markdown")
                                        })
                                    })
                                },
                            ),
                        )
                        "resources/read" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("contents", buildJsonArray {
                                        add(buildJsonObject {
                                            put("uri", "file:///readme.md")
                                            put("mimeType", "text/markdown")
                                            put("text", "# Hello MCP")
                                        })
                                    })
                                },
                            ),
                        )
                        "prompts/list" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("prompts", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "review")
                                            put("description", "Code review prompt")
                                        })
                                    })
                                },
                            ),
                        )
                        "prompts/get" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("description", "Review prompt")
                                    put("messages", buildJsonArray {
                                        add(buildJsonObject {
                                            put("role", "user")
                                            put("content", buildJsonObject {
                                                put("type", "text")
                                                put("text", "Please review carefully")
                                            })
                                        })
                                    })
                                },
                            ),
                        )
                    }
                }
                else -> Unit
            }
        }
        serverTransport.start()

        val client = McpClient(
            McpClientOptions(
                name = "pik-test",
                version = "0.1.0",
                roots = listOf(McpRoot("file:///workspace", "workspace")),
                scope = this,
            ),
        )
        client.connect(clientTransport)
        assertEquals(McpClientState.CONNECTED, client.state)
        assertEquals(LATEST_PROTOCOL_VERSION, client.protocolVersion)
        assertEquals("mock-mcp", client.serverInfo?.name)
        assertTrue(client.serverCapabilities.tools?.listChanged == true)

        client.ping()
        val tools = client.listTools()
        assertEquals(listOf("add", "slow"), tools.map { it.name })

        val progressEvents = mutableListOf<ProgressNotification>()
        val callRes = client.callTool(
            "add",
            buildJsonObject { put("a", 19); put("b", 23) },
            McpRequestOptions(onProgress = { progressEvents += it }),
        )
        assertEquals("sum=42", (callRes.content.first() as McpContentBlock.Text).text)
        assertEquals(42, callRes.structuredContent?.jsonObject?.get("sum")?.jsonPrimitive?.content?.toInt())
        assertEquals(1, progressEvents.size)
        assertEquals("computing", progressEvents.first().message)

        val resources = client.listResources()
        assertEquals(1, resources.size)
        assertEquals("file:///readme.md", resources.first().name) // defaulted to uri
        val readRes = client.readResource("file:///readme.md")
        assertEquals("# Hello MCP", readRes.contents.first().text)

        val prompts = client.listPrompts()
        assertEquals(listOf("review"), prompts.map { it.name })
        val promptRes = client.getPrompt("review")
        assertEquals(1, promptRes.messages.size)

        // Verify server -> client roots/list request works
        val rootsReply = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        val unsubReply = serverTransport.onMessage { m ->
            if (m is JsonRpcSuccessResponse && m.id == JsonRpcId.StringId("srv-roots")) {
                rootsReply.complete(m.result.jsonObject)
            }
        }
        serverTransport.send(JsonRpcRequest(JsonRpcId.StringId("srv-roots"), "roots/list"))
        val rootsObj = rootsReply.await()
        unsubReply()
        assertEquals("file:///workspace", rootsObj["roots"]!!.jsonArray[0].jsonObject["uri"]!!.jsonPrimitive.content)

        // Verify timeout + cancellation notification
        assertFailsWith<McpTimeoutError> {
            client.callTool("slow", requestOptions = McpRequestOptions(timeoutMs = 50L))
        }
        kotlinx.coroutines.yield()
        client.close()
        assertEquals(McpClientState.CLOSED, client.state)
        assertTrue("notifications/initialized" in notificationsSeen)
        assertTrue(cancelledId != null || "notifications/cancelled" in notificationsSeen)
    }

    @Test
    fun statelessProtocolFallbackAndInputRequiredRound() = runTest {
        val (clientTransport, serverTransport) = createInMemoryTransportPair(this)
        var rounds = 0

        serverTransport.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                launch {
                    when (msg.method) {
                        "initialize" -> serverTransport.send(
                            JsonRpcErrorResponse(
                                msg.id,
                                JsonRpcErrorObject(JsonRpcErrorCodes.METHOD_NOT_FOUND, "initialize unsupported"),
                            ),
                        )
                        "server/discover" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("supportedVersions", buildJsonArray { add(JsonPrimitive(STATELESS_PROTOCOL_VERSION)) })
                                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                    put("_meta", buildJsonObject {
                                        put("io.modelcontextprotocol/serverInfo", buildJsonObject {
                                            put("name", "stateless-srv")
                                            put("version", "2.0")
                                        })
                                    })
                                },
                            ),
                        )
                        "tools/call" -> {
                            rounds++
                            if (rounds == 1) {
                                serverTransport.send(
                                    JsonRpcSuccessResponse(
                                        msg.id,
                                        buildJsonObject {
                                            put("resultType", "input_required")
                                            put("requestState", "tok-1")
                                            put("inputRequests", buildJsonObject {
                                                put("roots-1", buildJsonObject { put("method", "roots/list") })
                                            })
                                        },
                                    ),
                                )
                            } else {
                                assertEquals("tok-1", msg.params?.get("requestState")?.jsonPrimitive?.contentOrNull)
                                val inputRes = msg.params?.get("inputResponses") as? JsonObject
                                assertTrue(inputRes != null && inputRes.containsKey("roots-1"))
                                val rootsEntry = inputRes["roots-1"] as? JsonObject
                                assertTrue(rootsEntry != null && rootsEntry["roots"] is JsonArray)
                                serverTransport.send(
                                    JsonRpcSuccessResponse(
                                        msg.id,
                                        buildJsonObject {
                                            put("resultType", "complete")
                                            put("content", buildJsonArray {
                                                add(buildJsonObject {
                                                    put("type", "text")
                                                    put("text", "round-2-done")
                                                })
                                            })
                                        },
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        serverTransport.start()

        val client = McpClient(
            McpClientOptions(
                roots = listOf(McpRoot("file:///repo", "repo")),
                scope = this,
            ),
        )
        client.connect(clientTransport)
        assertTrue(client.isStateless)
        assertEquals(STATELESS_PROTOCOL_VERSION, client.protocolVersion)
        assertEquals("stateless-srv", client.serverInfo?.name)

        val res = client.callTool("needs_roots")
        assertEquals("round-2-done", (res.content.first() as McpContentBlock.Text).text)
        assertEquals(2, rounds)
        client.close()
    }

    @Test
    fun configValidationNamingSchemasAndContentLimits() = runTest {
        // Naming & collision hash
        assertEquals("mcp__github__list_prs", createMcpToolName("github", "list_prs"))
        assertEquals("mcp__my_server", mcpNamespace("my-server"))
        val longName = createMcpToolName("very_long_server_name_1234567890", "extremely_long_tool_name_1234567890_extra")
        assertTrue(longName.length <= 64, "got length ${longName.length}: $longName")
        val disambiguated = createMcpToolName("a", "b") { it == "mcp__a__b" }
        assertTrue(disambiguated.startsWith("mcp__a__b_") && disambiguated.length == "mcp__a__b_".length + 8)

        // Schema normalization & result schema ref relocation
        val norm = normalizeMcpInputSchema(JsonObject(emptyMap()))
        assertEquals("object", norm["type"]?.jsonPrimitive?.contentOrNull)
        assertTrue("properties" in norm)

        val resSchema = createMcpResultSchema(
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("self", buildJsonObject { put("\$ref", "#") })
                    put("child", buildJsonObject { put("\$ref", "#/\$defs/Item") })
                })
            },
        )
        val scProps = resSchema["properties"]!!.jsonObject["structuredContent"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals("#/properties/structuredContent", scProps["self"]!!.jsonObject["\$ref"]!!.jsonPrimitive.content)
        assertEquals("#/properties/structuredContent/\$defs/Item", scProps["child"]!!.jsonObject["\$ref"]!!.jsonPrimitive.content)

        // Header encoding & bindings
        assertEquals("plain-value", encodeHeaderValue("plain-value"))
        assertTrue(encodeHeaderValue("你好世界").startsWith("=?base64?"))
        val bindRes = assertIs<ToolHeaderBindingsResult.Valid>(
            toolHeaderBindings(
                buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("tenant", buildJsonObject {
                            put("type", "string")
                            put("x-mcp-header", "Tenant")
                        })
                    })
                },
            ),
        )
        val paramHdrs = toolParamHeaders(bindRes.bindings, buildJsonObject { put("tenant", "acme") })
        assertEquals(mapOf("Mcp-Param-Tenant" to "acme"), paramHdrs)

        // Config validation
        assertTrue(isMcpServerOverride(buildJsonObject { put("enabled", false) }))
        assertIs<McpValidatedConfig.Stdio>(
            validateMcpServerConfig(
                "local-fs",
                buildJsonObject {
                    put("command", "npx")
                    put("args", buildJsonArray { add(JsonPrimitive("-y")); add(JsonPrimitive("server")) })
                    put("exposure", "direct")
                },
            ),
        )
        val httpCfg = assertIs<McpValidatedConfig.Http>(
            validateMcpServerConfig(
                "remote_api",
                buildJsonObject {
                    put("url", "https://mcp.example.com/v1")
                    put("exposure", "codemode")
                },
            ),
        )
        assertEquals(McpExposure.CODEMODE, httpCfg.config.exposure)
        assertIs<McpValidatedConfig.Invalid>(
            validateMcpServerConfig("bad name!", buildJsonObject { put("url", "https://example.com") }),
        )
        assertIs<McpValidatedConfig.Invalid>(
            validateMcpServerConfig("legacy", buildJsonObject { put("type", "sse"); put("url", "https://example.com") }),
        )

        // Content conversion & 20 KiB middle truncation
        val rawResult = CallToolResult(
            content = listOf(
                McpContentBlock.Text("hello"),
                McpContentBlock.Image("AAAA", "image/png"),
                McpContentBlock.ResourceLink(uri = "doc://1", name = "spec", mimeType = "text/plain"),
                McpContentBlock.EmbeddedResource(McpResourceContents(uri = "file:///a.txt", text = "inline")),
            ),
        )
        val llmBlocks = toLlmContent(rawResult)
        assertEquals(4, llmBlocks.size)
        assertIs<ImageContent>(llmBlocks[1])

        val modelBlocks = toMcpModelContent("docs", rawResult)
        assertTrue((modelBlocks[2] as TextContent).text.contains("read_mcp_resource"))

        val huge = "A".repeat(15_000) + "\n" + "Z".repeat(15_000)
        var savedFull: String? = null
        val limited = limitMcpContent(
            listOf(TextContent(huge), ImageContent("IMG", "image/png")),
            maxBytes = 2048,
            saveOutput = { text, ext ->
                savedFull = text
                "/tmp/out$ext"
            },
        )
        assertEquals(2, limited.size)
        val limitedText = (limited[0] as TextContent).text
        assertTrue(limitedText.contains("Warning: truncated output"))
        assertTrue(limitedText.contains("chars truncated"))
        assertTrue(limitedText.contains("/tmp/out.txt"))
        assertEquals(huge, savedFull)
    }

    @Test
    fun closeImmediatelyFailsPendingRequestsWithoutDeadlock() = runTest {
        val (clientTransport, serverTransport) = createInMemoryTransportPair(this)
        val slowReceived = CompletableDeferred<Unit>()
        serverTransport.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                launch {
                    when (msg.method) {
                        "initialize" -> serverTransport.send(
                            JsonRpcSuccessResponse(
                                id = msg.id,
                                result = buildJsonObject {
                                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                    put("serverInfo", buildJsonObject { put("name", "hang"); put("version", "1") })
                                },
                            ),
                        )
                        "tools/call" -> slowReceived.complete(Unit) // never replies
                    }
                }
            }
        }
        serverTransport.start()

        val client = McpClient(McpClientOptions(scope = this, requestTimeoutMs = 60_000L))
        client.connect(clientTransport)

        val pendingCall = async {
            assertFailsWith<McpConnectionClosedError> {
                client.callTool("never_replies", JsonObject(emptyMap()))
            }
        }
        slowReceived.await()
        client.close()
        pendingCall.await()
        assertEquals(McpClientState.CLOSED, client.state)
    }

    @Test
    fun limitMcpContentSmallMaxBytesAndStderrTailRingAccuracy() = runTest {
        val text = "0123456789abcdefghijklmnopqrstuvwxyz"
        val limited = limitMcpContent(listOf(TextContent(text)), maxBytes = 20)
        val out = (limited.single() as TextContent).text
        assertTrue(out.contains("0123456789\n…16 chars truncated…\nqrstuvwxyz"), "Unexpected small-budget output: $out")

        val reader = JsonRpcLineReader(maxStderrBytes = 32, onMessage = {}, onError = {})
        val expected = StringBuilder()
        for (i in 0 until 200) {
            val piece = "chunk-$i|"
            reader.feedStderr(piece)
            expected.append(piece)
        }
        assertEquals(expected.toString().takeLast(32), reader.getStderrTail())
    }

    @Test
    fun wave0SseKeepAliveSendDoesNotDeadlockAndNullHeadersAndLoopbackValidationWork() = runTest {
        // 1) Transport whose send() delivers JSON-RPC response and then holds SSE stream open indefinitely
        val keepAliveTransport = object : McpTransport {
            private val msgHandlers = mutableListOf<(JsonRpcMessage) -> Unit>()
            override suspend fun start() = Unit
            override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
                if (message is JsonRpcRequest) {
                    val result = when (message.method) {
                        "initialize" -> buildJsonObject {
                            put("protocolVersion", LATEST_PROTOCOL_VERSION)
                            put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                            put("serverInfo", buildJsonObject { put("name", "sse-keepalive"); put("version", "1.0") })
                        }
                        else -> buildJsonObject {
                            put("content", buildJsonArray {
                                add(buildJsonObject { put("type", "text"); put("text", "sse-ok") })
                            })
                        }
                    }
                    msgHandlers.forEach { it(JsonRpcSuccessResponse(message.id, result)) }
                    // Simulate keep-alive SSE POST response stream that does not close after response
                    kotlinx.coroutines.awaitCancellation()
                }
            }
            override suspend fun close() = Unit
            override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit {
                msgHandlers += listener
                return { msgHandlers.remove(listener) }
            }
            override fun onError(listener: (Throwable) -> Unit): () -> Unit = {}
            override fun onClose(listener: () -> Unit): () -> Unit = {}
        }

        val client = McpClient(McpClientOptions(scope = this, requestTimeoutMs = 5_000L))
        client.connect(keepAliveTransport)
        val res = client.callTool("ping", JsonObject(emptyMap()))
        assertEquals("sse-ok", (res.content.single() as McpContentBlock.Text).text)
        client.close()

        // 2) toolParamHeaders must omit JsonNull instead of serializing "null"
        val bindings = listOf(
            ToolHeaderBinding(path = listOf("a"), headerName = "Alpha"),
            ToolHeaderBinding(path = listOf("b"), headerName = "Beta"),
        )
        val hdrs = toolParamHeaders(
            bindings,
            buildJsonObject {
                put("a", kotlinx.serialization.json.JsonNull)
                put("b", "real")
            },
        )
        assertEquals(mapOf("Mcp-Param-Beta" to "real"), hdrs)

        // 3) Loopback callbackUrl validation rejects lookalike hostnames & userinfo tricks
        val evilUrls = listOf(
            "http://localhost.evil.com/cb",
            "http://localhost@evil.com/cb",
            "http://127.0.0.1.evil.com/cb",
            "http://localhost:99999/cb",
            "http://[::1].evil.com/cb",
        )
        for (bad in evilUrls) {
            val resCfg = validateMcpServerConfig(
                "srv",
                buildJsonObject {
                    put("type", "http")
                    put("url", "https://mcp.example.com")
                    put("oauth", buildJsonObject { put("callbackUrl", bad) })
                },
            )
            assertIs<McpValidatedConfig.Invalid>(resCfg, "Expected rejection for callbackUrl=$bad")
        }
        val goodUrls = listOf("http://localhost:8080/cb", "http://127.0.0.1/cb", "http://[::1]:1455/cb")
        for (good in goodUrls) {
            val resCfg = validateMcpServerConfig(
                "srv",
                buildJsonObject {
                    put("type", "http")
                    put("url", "https://mcp.example.com")
                    put("oauth", buildJsonObject { put("callbackUrl", good) })
                },
            )
            assertIs<McpValidatedConfig.Http>(resCfg, "Expected acceptance for callbackUrl=$good")
        }

        // 4) Stateless input_required rejects legacy array inputRequests & non-string requestState
        assertFailsWith<McpError> {
            readStatelessResult(
                buildJsonObject {
                    put("resultType", "input_required")
                    put("inputRequests", buildJsonArray { add(buildJsonObject { put("method", "roots/list") }) })
                },
            )
        }
        assertFailsWith<McpError> {
            readStatelessResult(
                buildJsonObject {
                    put("resultType", "input_required")
                    put("requestState", 12345)
                },
            )
        }
    }
}
