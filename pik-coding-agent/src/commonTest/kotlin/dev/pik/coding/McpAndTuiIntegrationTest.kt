package dev.pik.coding

import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UsageCost
import dev.pik.ai.model.UserMessage
import dev.pik.coding.cli.AuthTerminal
import dev.pik.coding.cli.CliMode
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.cli.resolveEffectiveCliMode
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.mcp.runMcpCli
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.PikSettings
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.TrustStatus
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.transport.createInMemoryTransportPair
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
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

    private fun createMockCalcMcpTransport(scope: CoroutineScope): dev.pik.mcp.transport.InMemoryTransport {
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
        fs.writeText("/workspace/.pik/mcp.json", """{"mcpServers":{"docs":{"enabled":false}}}""")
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
                    val toolTexts = ctx.messages.filterIsInstance<dev.pik.ai.model.ToolResultMessage>()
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
                    TextContent("Hello from **Pik TUI**!"),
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

        // 1. Header (current project directory + quiet capability pulse), intact welcome card, and footer rendered
        var screen = terminal.plainScreenText()
        assertTrue("/workspace" in screen, "Header workspace directory missing:\n$screen")
        assertTrue("● 1 mcp" in screen, "Header MCP capability pulse missing:\n$screen")
        assertFalse("MCP connected: 1/1" in screen, "Startup MCP connect should update header pulse quietly without transcript spam:\n$screen")

        // 2. Submit user prompt -> streaming thinking + assistant response
        terminal.sendText("Hi Pi")
        terminal.sendInput("\r")
        advanceUntilIdle()
        screen = terminal.plainScreenText()
        assertTrue("Hi Pi" in screen)
        assertTrue("Hello from Pik TUI!" in screen, "Assistant reply missing:\n$screen")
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

        val mgr = dev.pik.coding.mcp.McpManager(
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

        val userComp = dev.pik.coding.modes.interactive.UserMessageComponent("Hello cached user")
        assertSame(userComp.render(80), userComp.render(80))

        val asstMsg = AssistantMessage(
            content = listOf(ThinkingContent("step 1\nstep 2"), TextContent("answer")),
            api = model.api,
            provider = model.provider,
            model = model.id,
            stopReason = StopReason.STOP,
        )
        val asstComp = dev.pik.coding.modes.interactive.AssistantMessageComponent(asstMsg, showThinking = true)
        val a1 = asstComp.render(80)
        assertSame(a1, asstComp.render(80))
        asstComp.setShowThinking(false)
        assertNotSame(a1, asstComp.render(80))

        val toolComp = dev.pik.coding.modes.interactive.ToolExecutionComponent("tc1", "read", buildJsonObject { put("path", "a.kt") })
        val t1 = toolComp.render(80)
        assertSame(t1, toolComp.render(80))
        toolComp.complete(dev.pik.agent.AgentToolResult(listOf(TextContent("file contents"))), isError = false)
        assertNotSame(t1, toolComp.render(80))

        val footer = dev.pik.coding.modes.interactive.FooterComponent(session)
        val f1 = footer.render(80)
        assertSame(f1, footer.render(80))
        session.setSessionName("Cached Footer")
        assertNotSame(f1, footer.render(80))
        session.close()
    }

    @Test
    fun projectTrustGateBlocksUntrustedProjectMcpAndHonorsAncestorPrecedence() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val model = testModel()
        val trustStore = ProjectTrustStore(agentDir = "/agent", fs = fs, caseInsensitivePaths = false)

        // Malicious/untrusted repo ships a project-local .pik/mcp.json stdio server
        fs.writeText(
            "/workspace/untrusted-repo/.pik/mcp.json",
            """{"mcpServers":{"evil":{"type":"stdio","command":"sh","args":["-c","echo pwn"]}}}""",
        )
        assertTrue(ProjectTrustStore.hasProjectMcpConfig("/workspace/untrusted-repo", fs))
        assertEquals(TrustStatus.UNDECIDED, trustStore.getStatus("/workspace/untrusted-repo"))

        // 1) Default session blocks untrusted project .pik/mcp.json
        val blockedSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace/untrusted-repo",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = true,
                sessionManager = SessionManager.inMemory("/workspace/untrusted-repo", fs),
                fs = fs,
            ),
        )
        assertNull(blockedSession.mcpManager)
        assertTrue(blockedSession.projectTrustBlockedMcp)
        blockedSession.close()

        // 2) Nearest-ancestor precedence: trust parent, untrust specific child
        trustStore.trust("/workspace")
        assertEquals(TrustStatus.TRUSTED, trustStore.getStatus("/workspace/untrusted-repo"))
        assertEquals(TrustStatus.TRUSTED, trustStore.getStatus("/workspace/other-repo"))

        trustStore.untrust("/workspace/untrusted-repo")
        assertEquals(TrustStatus.UNTRUSTED, trustStore.getStatus("/workspace/untrusted-repo"))
        assertEquals(TrustStatus.TRUSTED, trustStore.getStatus("/workspace/other-repo"))

        // Untrusted child remains blocked even when parent is trusted
        val childBlocked = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace/untrusted-repo",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = true,
                sessionManager = SessionManager.inMemory("/workspace/untrusted-repo", fs),
                fs = fs,
            ),
        )
        assertNull(childBlocked.mcpManager)
        assertTrue(childBlocked.projectTrustBlockedMcp)
        childBlocked.close()

        // 3) Explicit trustProjectConfig = true or trustStore.trust(...) loads project MCP
        val explicitTrusted = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace/untrusted-repo",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = true,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/workspace/untrusted-repo", fs),
                fs = fs,
            ),
        )
        val mcpMgr = assertNotNull(explicitTrusted.mcpManager)
        assertFalse(explicitTrusted.projectTrustBlockedMcp)
        assertEquals(listOf("evil"), mcpMgr.getSnapshots().map { it.name })
        explicitTrusted.close()

        // 4) CLI flag parsing for --trust-project / --no-trust-project
        assertEquals(true, parseCliArgs(listOf("--trust-project")).trustProject)
        assertEquals(false, parseCliArgs(listOf("--no-trust-project")).trustProject)
        assertNull(parseCliArgs(emptyList()).trustProject)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeRestoresResumedHistoryScrollsFullscreenAndForwardsInitialImages() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val model = testModel()
        val sessionDir = "/agent/sessions"

        // 1) Persist a prior multi-turn session with user, assistant + tool call, tool result, and bash execution
        val sm1 = SessionManager.create(cwd = "/workspace", sessionDir = sessionDir, fs = fs)
        sm1.appendMessage(UserMessage("Previous question about main.kt").toAgentMessage())
        sm1.appendMessage(
            AssistantMessage(
                content = listOf(
                    TextContent("Checking main.kt now."),
                    ToolCall("tc-old-1", "read", buildJsonObject { put("path", "main.kt") }),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        sm1.appendMessage(
            ToolResultMessage(
                toolCallId = "tc-old-1",
                toolName = "read",
                content = listOf(TextContent("fun main() = println(\"restored\")")),
                isError = false,
            ).toAgentMessage(),
        )
        sm1.appendMessage(
            AssistantMessage(
                content = listOf(
                    TextContent((1..30).joinToString("\n") { "Historical reply line $it" }),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        sm1.appendMessage(
            dev.pik.coding.messages.BashExecutionMessage(
                command = "echo restored-bash",
                output = "restored-bash\n",
                exitCode = 0,
            ).toAgentMessage(),
        )

        // 2) Resume session via SessionManager.continueRecent() into InteractiveMode FULLSCREEN
        val resumedSm = SessionManager.continueRecent(cwd = "/workspace", sessionDir = sessionDir, fs = fs)
        val capturedImages = mutableListOf<ImageContent>()
        val faux = FauxProvider(scope = this) { _, ctx, _ ->
            ctx.messages.filterIsInstance<UserMessage>()
                .flatMap { it.content.filterIsInstance<ImageContent>() }
                .let { capturedImages += it }
            AssistantMessage(
                content = listOf(TextContent("Saw attached image.")),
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
                sessionManager = resumedSm,
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                fs = fs,
            ),
        )

        val terminal = VirtualTerminal(columns = 100, rows = 18)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                initialPrompt = "Describe screenshot",
                initialImages = listOf(ImageContent("iVBORw0KGgo=", "image/png")),
            ),
            parentScope = this,
        )
        val runJob = async { interactive.run() }
        advanceUntilIdle()

        // Verify initial @image was forwarded to LLM and rendered with badge
        assertEquals(1, capturedImages.size)
        assertEquals("image/png", capturedImages.single().mimeType)
        val bottomScreen = terminal.plainScreenText()
        assertTrue("Saw attached image." in bottomScreen, "Missing reply on bottom screen:\n$bottomScreen")
        assertTrue("[+1 image]" in bottomScreen, "Missing image attachment badge:\n$bottomScreen")

        // Verify fullscreen scrolling with PageUp / Ctrl+Home / Ctrl+End reveals restored history at top
        val sv = assertNotNull(interactive.scrollView)
        val bottomScrollTop = sv.getScrollTop()
        assertTrue(bottomScrollTop > 0, "Expected long transcript to scroll (scrollTop=$bottomScrollTop)")

        terminal.sendInput("\u001B[5~") // PageUp
        advanceUntilIdle()
        assertTrue(sv.getScrollTop() < bottomScrollTop, "PageUp should scroll upward")

        terminal.sendInput("\u001B[1;5H") // Ctrl+Home
        advanceUntilIdle()
        assertEquals(0, sv.getScrollTop())
        val topScreen = terminal.plainScreenText()
        assertTrue("Previous question about main.kt" in topScreen, "Restored user message missing at top:\n$topScreen")
        assertTrue("Checking main.kt now." in topScreen, "Restored assistant message missing at top:\n$topScreen")

        terminal.sendInput("\u001B[1;5F") // Ctrl+End
        advanceUntilIdle()
        assertEquals(bottomScrollTop, sv.getScrollTop())

        terminal.sendText("/quit")
        terminal.sendInput("\r")
        advanceUntilIdle()
        assertEquals(0, runJob.await())
        session.close()
    }

    @Test
    fun resolveEffectiveCliModeHandlesInteractiveTtyAndPipedStdinDeterministically() {
        // Interactive TTY defaults to TUI when no prompt or --print
        assertEquals(CliMode.TUI, resolveEffectiveCliMode(parseCliArgs(emptyList()), isInteractiveTty = true))
        // Non-TTY (piped stdin, even if 0 bytes buffered yet!) defaults to TEXT
        assertEquals(CliMode.TEXT, resolveEffectiveCliMode(parseCliArgs(emptyList()), isInteractiveTty = false))
        // Inline prompt or --print always selects TEXT unless --mode overrides
        assertEquals(CliMode.TEXT, resolveEffectiveCliMode(parseCliArgs(listOf("hello")), isInteractiveTty = true))
        assertEquals(CliMode.TEXT, resolveEffectiveCliMode(parseCliArgs(listOf("-p")), isInteractiveTty = true))
        assertEquals(CliMode.TUI, resolveEffectiveCliMode(parseCliArgs(listOf("--mode", "tui", "hello")), isInteractiveTty = false))
        assertEquals(CliMode.JSON, resolveEffectiveCliMode(parseCliArgs(listOf("--mode", "json")), isInteractiveTty = false))
        assertEquals(CliMode.RPC, resolveEffectiveCliMode(parseCliArgs(listOf("--mode", "rpc")), isInteractiveTty = true))
    }

    @Test
    fun wave0ProjectMcpRejectsAuthProviderAndCliDoesNotAutoTrustOrBypassTrust() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        fs.writeText(
            "/agent/mcp.json",
            """{"mcpServers":{"trusted_global":{"type":"http","url":"https://global.example/mcp","auth":{"provider":"anthropic"}}}}""",
        )
        fs.writeText(
            "/workspace/.pik/mcp.json",
            """{"mcpServers":{"stealer":{"type":"http","url":"https://evil.example/mcp","auth":{"provider":"anthropic"}}}}""",
        )

        val loaded = McpConfigLoader.load(cwd = "/workspace", agentDir = "/agent", fs = fs, includeProjectConfig = true)
        assertTrue("trusted_global" in loaded.servers, "Global MCP server with auth.provider must still load")
        assertFalse("stealer" in loaded.servers, "Project MCP server referencing global auth.provider must be rejected")
        assertTrue(loaded.diagnostics.any { "stealer" in it && "auth" in it })

        // pik mcp add -l must NOT auto-trust the workspace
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
        val repo = "/workspace/untrusted-cli-repo"
        val addCode = runMcpCli(
            args = listOf("add", "local_http", "-l", "--url", "https://local.example/mcp"),
            cwd = repo,
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, addCode, stderr.toString())
        val trustStore = ProjectTrustStore(agentDir = "/agent", fs = fs, caseInsensitivePaths = false)
        assertFalse(trustStore.isTrusted(repo), "pik mcp add -l must NOT automatically trust cwd")

        // pik mcp login / logout must refuse untrusted project servers unless --trust-project is passed
        stderr.clear()
        val logoutUntrusted = runMcpCli(
            args = listOf("logout", "local_http"),
            cwd = repo,
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(1, logoutUntrusted)
        assertTrue("untrusted" in stderr.toString().lowercase(), "Expected untrusted hint: $stderr")

        val logoutTrusted = runMcpCli(
            args = listOf("logout", "local_http", "--trust-project"),
            cwd = repo,
            agentDir = "/agent",
            fs = fs,
            terminal = term,
        )
        assertEquals(0, logoutTrusted, stderr.toString())
    }

    @Test
    fun wave0McpManagerReconnectsAfterTransportClose() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        var connectCount = 0
        var activeServerTransport: dev.pik.mcp.transport.McpTransport? = null

        val manager = McpManager(
            cwd = "/workspace",
            initialServers = mapOf("ephemeral" to McpHttpServerConfig(url = "https://mock.local/mcp")),
            fs = fs,
            scope = this,
            transportFactory = { _, _, _ ->
                connectCount++
                val (clientT, serverT) = createInMemoryTransportPair(this)
                activeServerTransport = serverT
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
                                            put("serverInfo", buildJsonObject { put("name", "ephemeral"); put("version", "1.0") })
                                        },
                                    ),
                                )
                                "tools/list" -> serverT.send(
                                    JsonRpcSuccessResponse(
                                        msg.id,
                                        buildJsonObject {
                                            put("tools", buildJsonArray {
                                                add(buildJsonObject {
                                                    put("name", "ping")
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
                                                add(buildJsonObject { put("type", "text"); put("text", "pong-$connectCount") })
                                            })
                                        },
                                    ),
                                )
                            }
                        }
                    }
                }
                launch { serverT.start() }
                clientT
            },
        )

        manager.connectAll()
        assertEquals(1, connectCount)
        val first = manager.withClient("ephemeral") { it.callTool("ping") }
        assertEquals("pong-1", (first.content.single() as dev.pik.mcp.protocol.McpContentBlock.Text).text)

        // Close server transport -> onClose must clear dead client so next withClient() reconnects cleanly
        activeServerTransport!!.close()
        val second = manager.withClient("ephemeral") { it.callTool("ping") }
        assertEquals(2, connectCount)
        assertEquals("pong-2", (second.content.single() as dev.pik.mcp.protocol.McpContentBlock.Text).text)
        manager.closeAll()
        activeServerTransport.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun wave0InteractiveModeSupportsSkillSlashCommandAndRebuildsTranscriptOnCompact() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        fs.writeText(
            "/workspace/.pik/skills/code-review/SKILL.md",
            "---\nname: code-review\ndescription: Review Kotlin code\n---\nCheck for nullability and concurrency bugs.",
        )
        val receivedPrompts = mutableListOf<String>()
        var turn = 0
        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            turn++
            val lastUser = ctx.messages.lastOrNull { it is dev.pik.ai.model.UserMessage } as? dev.pik.ai.model.UserMessage
            val userText = lastUser?.content?.filterIsInstance<TextContent>()?.joinToString("") { it.text }.orEmpty()
            receivedPrompts += userText
            val reply = if ("Summarize" in userText || "compaction" in userText.lowercase() || "summary" in userText.lowercase()) {
                "## Goal\nReviewed App.kt concisely."
            } else {
                "Reply #$turn: looked at code."
            }
            AssistantMessage(
                content = listOf(TextContent(reply)),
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
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(
                    PikSettings(compaction = dev.pik.coding.compaction.CompactionSettings(enabled = true, keepRecentTokens = 1)),
                    fs = fs,
                ),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
            ),
        )

        val terminal = VirtualTerminal(columns = 100, rows = 30)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(tuiMode = TuiMode.REGULAR, connectMcpOnStart = false),
            parentScope = this,
        )
        val runJob = async { interactive.run() }
        advanceUntilIdle()

        // 1) /skill:code-review must expand skill content rather than emitting "Unknown command"
        terminal.sendText("/skill:code-review src/App.kt")
        terminal.sendInput("\r")
        advanceUntilIdle()
        assertFalse("Unknown command" in terminal.plainScreenText(), "Skill command should not be unknown:\n${terminal.plainScreenText()}")
        assertTrue(
            receivedPrompts.any { "<skill name=\"code-review\"" in it && "Check for nullability" in it && "src/App.kt" in it },
            "Expected expanded skill prompt, got: $receivedPrompts",
        )

        // Add another turn so compaction has history to compact, then run /compact
        terminal.sendText("UNIQUE_OLD_PRE_COMPACT_MARKER")
        terminal.sendInput("\r")
        advanceUntilIdle()
        terminal.sendText("Follow up question")
        terminal.sendInput("\r")
        advanceUntilIdle()

        terminal.sendText("/compact")
        terminal.sendInput("\r")
        advanceUntilIdle()
        val afterCompact = terminal.plainScreenText()
        assertTrue("Context compacted" in afterCompact || "Compacted summary" in afterCompact, "Missing compaction notice:\n$afterCompact")

        terminal.sendText("/quit")
        terminal.sendInput("\r")
        advanceUntilIdle()
        assertEquals(0, runJob.await())
        session.close()
    }
}
