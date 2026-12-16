package dev.pi.coding

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UsageCost
import dev.pi.coding.cli.AuthTerminal
import dev.pi.coding.cli.CliMode
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.mcp.McpConfigLoader
import dev.pi.coding.mcp.McpConnectionStatus
import dev.pi.coding.mcp.runMcpCli
import dev.pi.coding.modes.interactive.InteractiveMode
import dev.pi.coding.modes.interactive.InteractiveModeOptions
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.mcp.config.McpHttpServerConfig
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pi.mcp.transport.createInMemoryTransportPair
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class McpAndTuiIntegrationTest {

    private fun testModel(): Model = Model(
        id = "faux-model",
        name = "Faux Model",
        api = KnownApi.FAUX,
        provider = "faux",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    private fun createMockCalcMcpTransport(scope: CoroutineScope): dev.pi.mcp.transport.InMemoryTransport {
        val (clientT, serverT) = createInMemoryTransportPair(scope)
        serverT.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                scope.launch {
                    when (msg.method) {
                        "initialize" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                    put("capabilities", buildJsonObject {
                                        put("tools", buildJsonObject { put("listChanged", true) })
                                        put("resources", buildJsonObject {})
                                    })
                                    put("serverInfo", buildJsonObject { put("name", "calc-mcp"); put("version", "1.0") })
                                    put("instructions", "Calculator MCP server")
                                },
                            ),
                        )
                        "tools/list" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("tools", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "multiply")
                                            put("description", "Multiply two integers")
                                            put("inputSchema", buildJsonObject {
                                                put("type", "object")
                                                put("properties", buildJsonObject {
                                                    put("a", buildJsonObject { put("type", "integer") })
                                                    put("b", buildJsonObject { put("type", "integer") })
                                                })
                                                put("required", buildJsonArray {
                                                    add(kotlinx.serialization.json.JsonPrimitive("a"))
                                                    add(kotlinx.serialization.json.JsonPrimitive("b"))
                                                })
                                            })
                                        })
                                    })
                                },
                            ),
                        )
                        "tools/call" -> {
                            val args = msg.params?.get("arguments")?.jsonObject
                            val a = args?.get("a")?.jsonPrimitive?.int ?: 0
                            val b = args?.get("b")?.jsonPrimitive?.int ?: 0
                            serverT.send(
                                JsonRpcSuccessResponse(
                                    msg.id,
                                    buildJsonObject {
                                        put("content", buildJsonArray {
                                            add(buildJsonObject {
                                                put("type", "text")
                                                put("text", "${a * b}")
                                            })
                                        })
                                    },
                                ),
                            )
                        }
                        "resources/list" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("resources", buildJsonArray {
                                        add(buildJsonObject {
                                            put("uri", "calc://const/pi")
                                            put("name", "pi")
                                            put("mimeType", "text/plain")
                                        })
                                    })
                                },
                            ),
                        )
                        "resources/read" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("contents", buildJsonArray {
                                        add(buildJsonObject {
                                            put("uri", "calc://const/pi")
                                            put("mimeType", "text/plain")
                                            put("text", "3.14159")
                                        })
                                    })
                                },
                            ),
                        )
                        else -> serverT.send(JsonRpcSuccessResponse(msg.id, buildJsonObject {}))
                    }
                }
            }
        }
        scope.launch { serverT.start() }
        return clientT
    }

    @Test
    fun mcpCliAddListRemoveAndConfigOverridesWork() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val term = object : AuthTerminal {
            override val isInteractive: Boolean = false
            override fun stdout(text: String) { stdout.append(text) }
            override fun stderr(text: String) { stderr.append(text) }
            override suspend fun readLine(prompt: String): String? = null
            override suspend fun readSecret(prompt: String): String? = null
            override fun openBrowser(url: String): Boolean = false
        }

        // Add global HTTP server with env header placeholder
        val addHttp = runMcpCli(
            args = listOf("add", "docs", "--url", "https://docs.example.com/mcp", "--header", "Authorization=Bearer \${DOCS_TOKEN}", "--description", "Docs MCP"),
            cwd = "/workspace",
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, addHttp, stderr.toString())

        // Add local project override disabling docs + a local stdio server
        fs.writeText("/workspace/.pi/mcp.json", """{"mcpServers":{"docs":{"enabled":false}}}""")
        val addStdio = runMcpCli(
            args = listOf("add", "local_tool", "-l", "--env", "MODE=\${APP_MODE}", "--", "node", "server.js"),
            cwd = "/workspace",
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, addStdio, stderr.toString())

        val loaded = McpConfigLoader.load(
            cwd = "/workspace",
            agentDir = "/agent",
            fs = fs,
            envLookup = { key -> mapOf("DOCS_TOKEN" to "secret-xyz", "APP_MODE" to "prod")[key] },
        )
        assertEquals(2, loaded.servers.size)
        val docsCfg = loaded.servers["docs"] as McpHttpServerConfig
        assertEquals(false, docsCfg.enabled) // overridden by project mcp.json
        assertEquals("Bearer secret-xyz", docsCfg.headers["Authorization"])

        // List --no-connect --json
        stdout.clear()
        val listCode = runMcpCli(
            args = listOf("list", "--no-connect", "--json"),
            cwd = "/workspace",
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, listCode)
        assertTrue("\"docs\"" in stdout.toString())
        assertTrue("\"local_tool\"" in stdout.toString())

        // Remove local server
        val rmCode = runMcpCli(
            args = listOf("remove", "local_tool", "-l"),
            cwd = "/workspace",
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, rmCode)
        val afterRm = McpConfigLoader.load(cwd = "/workspace", agentDir = "/agent", fs = fs)
        assertEquals(listOf("docs"), afterRm.servers.keys.toList())

        // CLI args support --mode tui and --no-mcp
        val parsed = parseCliArgs(listOf("--mode", "tui", "--no-mcp"))
        assertEquals(CliMode.TUI, parsed.mode)
        assertTrue(parsed.noMcp)
        assertTrue(parsed.errors.isEmpty())
    }

    @Test
    fun agentSessionExecutesMcpToolsAndResourcesEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val model = testModel()
        var turn = 0

        val faux = FauxProvider(scope = this) { _, ctx, _ ->
            turn++
            when (turn) {
                1 -> AssistantMessage(
                    content = listOf(
                        ToolCall("tc-1", "mcp__calc__multiply", buildJsonObject { put("a", 6); put("b", 7) }),
                        ToolCall("tc-2", "read_mcp_resource", buildJsonObject { put("server", "calc"); put("uri", "calc://const/pi") }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 100, output = 30, totalTokens = 130, cost = UsageCost(total = 0.001)),
                    stopReason = StopReason.TOOL_USE,
                    timestamp = 1L,
                )
                else -> {
                    val toolTexts = ctx.messages.filterIsInstance<dev.pi.ai.model.ToolResultMessage>()
                        .map { (it.content.first() as TextContent).text }
                    AssistantMessage(
                        content = listOf(TextContent("Result: ${toolTexts.joinToString(" & ")}")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(input = 120, output = 20, totalTokens = 140, cost = UsageCost(total = 0.001)),
                        stopReason = StopReason.STOP,
                        timestamp = 2L,
                    )
                }
            }
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = model,
                noTools = true,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                mcpServers = mapOf("calc" to McpHttpServerConfig(url = "https://calc.local/mcp", description = "Calc MCP")),
                mcpTransportFactory = { _, _, _ -> createMockCalcMcpTransport(this) },
                fs = fs,
            ),
        )

        val snaps = session.connectMcpServers()
        assertEquals(1, snaps.size)
        assertEquals(McpConnectionStatus.CONNECTED, snaps.first().status)
        val toolNames = session.tools.map { it.name }
        assertTrue("mcp__calc__multiply" in toolNames)
        assertTrue("list_mcp_resources" in toolNames)
        assertTrue("read_mcp_resource" in toolNames)

        session.prompt("Compute 6*7 and read pi")
        assertEquals("Result: 42 & 3.14159", session.getLastAssistantText())
        session.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveTuiModeDrivesStreamingToolsBashSlashCommandsAndExit() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val model = testModel()
        val fakeExec = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult = ProcessResult(output = "shell-ran:$command\n", exitCode = 0)
        }

        val faux = FauxProvider(scope = this) { _, _, _ ->
            AssistantMessage(
                content = listOf(
                    ThinkingContent("Let me reason step by step."),
                    TextContent("Hello from **Pi KMP TUI**!"),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 50, output = 25, totalTokens = 75, cost = UsageCost(total = 0.0005)),
                stopReason = StopReason.STOP,
                timestamp = 10L,
            )
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = true,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                mcpServers = mapOf("calc" to McpHttpServerConfig(url = "https://calc.local/mcp", description = "Calc")),
                mcpTransportFactory = { _, _, _ -> createMockCalcMcpTransport(this) },
                fs = fs,
                processExecutor = fakeExec,
            ),
        )

        val terminal = VirtualTerminal(columns = 100, rows = 30)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(tuiMode = TuiMode.REGULAR),
            parentScope = this,
        )

        val runJob = async { interactive.run() }
        advanceUntilIdle()

        // 1. Header, MCP connected notice, and footer rendered
        var screen = terminal.plainScreenText()
        assertTrue("pi-kmp" in screen, "Header missing:\n$screen")
        assertTrue("MCP connected: 1/1" in screen, "MCP startup notice missing:\n$screen")

        // 2. Submit user prompt -> streaming thinking + assistant response
        terminal.sendText("Hi Pi")
        terminal.sendInput("\r")
        advanceUntilIdle()
        screen = terminal.plainScreenText()
        assertTrue("Hi Pi" in screen)
        assertTrue("Hello from Pi KMP TUI!" in screen, "Assistant reply missing:\n$screen")
        assertTrue("Let me reason step by step." in screen)

        // 3. Toggle thinking fold (Ctrl+T) and cycle thinking level (Shift+Tab)
        terminal.sendInput("\u0014") // Ctrl+T
        terminal.sendInput("\u001B[Z") // Shift+Tab
        advanceUntilIdle()
        assertTrue(session.thinkingLevel != ThinkingLevel.OFF)

        // 4. Direct !bash command
        terminal.sendText("!echo ok")
        terminal.sendInput("\r")
        advanceUntilIdle()
        assertTrue("shell-ran:echo ok" in terminal.plainScreenText())

        // 5. Slash commands: /name, /tools, /mcp list, /stats, /quit
        terminal.sendText("/name TUI Integration")
        terminal.sendInput("\r")
        assertEquals("TUI Integration", session.sessionName)

        terminal.sendText("/tools")
        terminal.sendInput("\r")
        assertTrue("mcp__calc__multiply" in terminal.plainScreenText())

        terminal.sendText("/mcp list")
        terminal.sendInput("\r")
        assertTrue("calc [connected]" in terminal.plainScreenText())

        terminal.sendText("/quit")
        terminal.sendInput("\r")
        advanceUntilIdle()

        val exitCode = runJob.await()
        assertEquals(0, exitCode)
        assertNotNull(session.getLastAssistantText())
        session.close()
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun mcpBinaryEmbeddedResourceSavesExactBytesWithoutUtf8Corruption() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val rawBinary = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0xFF.toByte(),
            0xFE.toByte(),
            0x00,
            0x80.toByte(),
            0xC3.toByte(),
            0x28,
        )
        val rawB64 = Base64.encode(rawBinary)

        val (clientT, serverT) = createInMemoryTransportPair(this)
        serverT.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                launch {
                    when (msg.method) {
                        "initialize" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                    put("serverInfo", buildJsonObject { put("name", "bin-mcp"); put("version", "1.0") })
                                },
                            ),
                        )
                        "tools/list" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("tools", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "get_blob")
                                            put("description", "Returns binary blob")
                                            put("inputSchema", buildJsonObject { put("type", "object") })
                                        })
                                    })
                                },
                            ),
                        )
                        "tools/call" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("content", buildJsonArray {
                                        add(buildJsonObject {
                                            put("type", "resource")
                                            put("resource", buildJsonObject {
                                                put("uri", "file:///artifact/data.bin")
                                                put("mimeType", "application/octet-stream")
                                                put("blob", rawB64)
                                            })
                                        })
                                    })
                                },
                            ),
                        )
                        else -> serverT.send(JsonRpcSuccessResponse(msg.id, buildJsonObject {}))
                    }
                }
            }
        }
        serverT.start()

        val mgr = dev.pi.coding.mcp.McpManager(
            cwd = "/workspace",
            initialServers = mapOf("bin" to McpHttpServerConfig(url = "https://bin.local/mcp")),
            fs = fs,
            transportFactory = { _, _, _ -> clientT },
            scope = this,
        )
        mgr.connectAll()
        val tool = mgr.buildAgentTools().first { it.name == "mcp__bin__get_blob" }
        val result = tool.execute("tc-bin", buildJsonObject {})
        val text = (result.content.first() as TextContent).text
        val savedPath = Regex("saved to ([^\\]]+)").find(text)?.groupValues?.get(1)
        assertNotNull(savedPath, "Expected saved binary path in: $text")
        assertContentEquals(rawBinary, fs.readBytes(savedPath))
        mgr.closeAll()
    }

    @Test
    fun interactiveComponentsCacheRenderedLinesAndInvalidateOnMutations() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val model = testModel()
        val faux = FauxProvider(scope = this) { _, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("cached reply")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                fs = fs,
            ),
        )

        val userComp = dev.pi.coding.modes.interactive.UserMessageComponent("Hello cached user")
        assertSame(userComp.render(80), userComp.render(80))

        val asstMsg = AssistantMessage(
            content = listOf(ThinkingContent("step 1\nstep 2"), TextContent("answer")),
            api = model.api,
            provider = model.provider,
            model = model.id,
            stopReason = StopReason.STOP,
        )
        val asstComp = dev.pi.coding.modes.interactive.AssistantMessageComponent(asstMsg, showThinking = true)
        val a1 = asstComp.render(80)
        assertSame(a1, asstComp.render(80))
        asstComp.setShowThinking(false)
        assertNotSame(a1, asstComp.render(80))

        val toolComp = dev.pi.coding.modes.interactive.ToolExecutionComponent("tc1", "read", buildJsonObject { put("path", "a.kt") })
        val t1 = toolComp.render(80)
        assertSame(t1, toolComp.render(80))
        toolComp.complete(dev.pi.agent.AgentToolResult(listOf(TextContent("file contents"))), isError = false)
        assertNotSame(t1, toolComp.render(80))

        val footer = dev.pi.coding.modes.interactive.FooterComponent(session)
        val f1 = footer.render(80)
        assertSame(f1, footer.render(80))
        session.setSessionName("Cached Footer")
        assertNotSame(f1, footer.render(80))
        session.close()
    }
}
