package dev.pik.coding

import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.agent.StreamFn
import dev.pik.agent.toAgentMessage
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.KeybindingsLoader
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ThemeLoader
import dev.pik.coding.modes.interactive.ToolBoxState
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.resources.ModelsConfigLoader
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.CURRENT_SESSION_VERSION
import dev.pik.coding.session.ContextEditReplacement
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.exportSessionToHtml
import dev.pik.coding.tools.OutputGuard
import dev.pik.coding.tools.PowerShellTool
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.transport.McpTransport
import dev.pik.mcp.transport.createInMemoryTransportPair
import dev.pik.schema.schemaObject
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave2CodingAgentTest {
    private val testModel = Model(
        id = "wave2-mock",
        name = "Wave2 Mock",
        api = KnownApi.OPENAI_RESPONSES,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://mock.local",
    )

    private fun simpleStreamFn(reply: (String) -> String = { "Echo: $it" }): StreamFn = { model, ctx, _ ->
        val lastUser = ctx.messages.lastOrNull { it is UserMessage } as? UserMessage
        val promptText = lastUser?.content?.filterIsInstance<TextContent>()?.joinToString("\n") { it.text }.orEmpty()
        AssistantMessageEventStream().apply {
            val msg = AssistantMessage(
                content = listOf(TextContent(reply(promptText))),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
            push(AssistantMessageEvent.Start(msg))
            push(AssistantMessageEvent.Done(StopReason.STOP, msg))
            end(msg)
        }
    }

    private fun createMockMcpTransport(
        scope: CoroutineScope,
        tools: List<Pair<String, String>>,
        prompts: List<Pair<String, String>> = emptyList(),
        resourceText: String = "resource body",
    ): McpTransport {
        val (clientT, serverT) = createInMemoryTransportPair(scope)
        serverT.onMessage { msg ->
            val req = msg as? JsonRpcRequest ?: return@onMessage
            scope.launch {
                val result: JsonObject = when (req.method) {
                    "initialize" -> buildJsonObject {
                        put("protocolVersion", "2025-11-25")
                        put("capabilities", buildJsonObject {
                            put("tools", buildJsonObject { put("listChanged", true) })
                            put("resources", buildJsonObject { put("listChanged", false) })
                            if (prompts.isNotEmpty()) {
                                put("prompts", buildJsonObject { put("listChanged", true) })
                            }
                        })
                        put("serverInfo", buildJsonObject {
                            put("name", "mock-mcp")
                            put("version", "1.0")
                        })
                    }
                    "tools/list" -> buildJsonObject {
                        put("tools", buildJsonArray {
                            for ((name, desc) in tools) {
                                add(buildJsonObject {
                                    put("name", name)
                                    put("description", desc)
                                    put("inputSchema", buildJsonObject { put("type", "object") })
                                })
                            }
                        })
                    }
                    "tools/call" -> buildJsonObject {
                        val toolName = req.params?.get("name")?.jsonPrimitive?.contentOrNull ?: ""
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "called:$toolName")
                            })
                        })
                    }
                    "resources/read" -> buildJsonObject {
                        put("contents", buildJsonArray {
                            add(buildJsonObject {
                                put("uri", req.params?.get("uri")?.jsonPrimitive?.contentOrNull ?: "res://a")
                                put("mimeType", "text/plain")
                                put("text", resourceText)
                            })
                        })
                    }
                    "prompts/list" -> buildJsonObject {
                        put("prompts", buildJsonArray {
                            for ((name, desc) in prompts) {
                                add(buildJsonObject {
                                    put("name", name)
                                    put("description", desc)
                                    put("arguments", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "topic")
                                            put("required", true)
                                        })
                                    })
                                })
                            }
                        })
                    }
                    "prompts/get" -> {
                        val topic = req.params?.get("arguments")?.jsonObject?.get("topic")?.jsonPrimitive?.contentOrNull ?: "default"
                        buildJsonObject {
                            put("description", "Expanded prompt")
                            put("messages", buildJsonArray {
                                add(buildJsonObject {
                                    put("role", "user")
                                    put("content", buildJsonObject {
                                        put("type", "text")
                                        put("text", "Please review $topic thoroughly.")
                                    })
                                })
                            })
                        }
                    }
                    else -> buildJsonObject {}
                }
                serverT.send(JsonRpcSuccessResponse(id = req.id, result = result))
            }
        }
        scope.launch { serverT.start() }
        return clientT
    }

    @Test
    fun mcpDeferredToolsPromptsAnd20kbResourceTruncationWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val bigResource = "X".repeat(35 * 1024)
        var lastPromptSeenByModel = ""

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = testModel,
                authManager = AuthManager(credentialStore = InMemoryCredentialStore()),
                noTools = true,
                enableMcp = true,
                mcpServers = mapOf(
                    "docs" to McpStdioServerConfig(
                        command = "mock-mcp",
                        exposure = McpExposure.DEFERRED,
                    ),
                ),
                mcpTransportFactory = { _, _, _ ->
                    createMockMcpTransport(
                        scope = backgroundScope,
                        tools = listOf("search_docs" to "Search API documentation", "get_page" to "Fetch doc page"),
                        prompts = listOf("review" to "Review code changes"),
                        resourceText = bigResource,
                    )
                },
                sessionManager = SessionManager.inMemory("/repo", fs),
                streamFn = simpleStreamFn { prompt ->
                    lastPromptSeenByModel = prompt
                    "Got it"
                },
                fs = fs,
            ),
        )

        try {
            session.connectMcpServers()

            // 1. Deferred tools are NOT registered directly yet; mcp_load_tools + get_mcp_prompt + resource tools ARE
            val initialToolNames = session.tools.map { it.name }
            assertFalse("mcp__docs__search_docs" in initialToolNames, "Deferred tool should not be registered initially")
            assertTrue("mcp_load_tools" in initialToolNames, "mcp_load_tools should be exposed for deferred tools")
            assertTrue("get_mcp_prompt" in initialToolNames, "get_mcp_prompt should be exposed when server advertises prompts")
            assertTrue("read_mcp_resource" in initialToolNames)

            // 2. Activate deferred tool via mcp_load_tools
            val loader = session.tools.first { it.name == "mcp_load_tools" }
            val loadRes = loader.execute(
                "load-1",
                buildJsonObject {
                    put("query", "search")
                    put("tools", JsonArray(listOf(JsonPrimitive("mcp__docs__search_docs"))))
                },
            )
            assertTrue((loadRes.content.first() as TextContent).text.contains("Activated 1 MCP tool"))
            assertTrue(session.tools.any { it.name == "mcp__docs__search_docs" }, "Activated deferred tool must appear in session.tools")

            // 3. Large MCP resource (>20KB) gets truncated with spill file
            val readResTool = session.tools.first { it.name == "read_mcp_resource" }
            val resOut = readResTool.execute(
                "res-1",
                buildJsonObject {
                    put("server", "docs")
                    put("uri", "docs://huge")
                },
            )
            val resTxt = (resOut.content.first() as TextContent).text
            assertTrue("Warning: truncated output" in resTxt, "Resources >20KB must be truncated")
            assertTrue("Full output:" in resTxt, "Truncated resource should reference spill file")

            // 4. /mcp:<server>:<prompt> expands cleanly through AgentSession.prompt()
            session.prompt("/mcp:docs:review topic=coroutines")
            assertTrue("Please review coroutines thoroughly." in lastPromptSeenByModel)

            // 5. RPC get_commands lists the MCP prompt
            val cmds = Channel<String>(2)
            cmds.trySend("""{"id":"c1","type":"get_commands"}""")
            cmds.close()
            val rpcOut = mutableListOf<String>()
            runRpcMode(
                session = session,
                readLine = { cmds.receiveCatching().getOrNull() },
                writeLine = { rpcOut += it },
            )
            assertTrue(rpcOut.any { "\"mcp:docs:review\"" in it })
        } finally {
            session.close()
        }
    }

    @Test
    fun customModelsConfigLoaderExpandsEnvAndRegistersInModelRegistry() {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText(
            "/agent/models.json",
            """
            {
              "providers": {
                "my-vllm": {
                  "baseUrl": "${'$'}{VLLM_BASE}/v1",
                  "apiKey": "${'$'}VLLM_KEY",
                  "api": "openai-completions",
                  "headers": { "X-Env": "${'$'}{VLLM_TAG}" },
                  "models": [
                    { "id": "qwen-coder", "name": "Qwen Coder", "reasoning": true, "input": ["text", "image"], "contextWindow": 131072 }
                  ]
                }
              },
              "models": [
                { "id": "local-llama", "provider": "local", "api": "openai-completions", "baseUrl": "http://localhost:8080/v1" }
              ]
            }
            """.trimIndent(),
        )
        val env = mapOf("VLLM_BASE" to "https://vllm.internal", "VLLM_KEY" to "sk-secret", "VLLM_TAG" to "prod")
        val loaded = ModelsConfigLoader.load(cwd = "/repo", agentDir = "/agent", fs = fs, envLookup = env::get)
        assertEquals(2, loaded.models.size)
        assertEquals("sk-secret", loaded.providerApiKeys["my-vllm"])

        val registry = ModelRegistry()
        ModelsConfigLoader.applyTo(registry, loaded)
        val qwen = registry.find("my-vllm", "qwen-coder")
        assertNotNull(qwen)
        assertEquals("https://vllm.internal/v1", qwen.baseUrl)
        assertEquals("prod", qwen.headers?.get("X-Env"))
        assertEquals("sk-secret", registry.resolveApiKey("my-vllm"))
        assertNotNull(registry.find("local", "local-llama"))
    }

    @Test
    fun sessionV1MigrationContextEditAndHtmlExportWorkCorrectly() {
        val fs = InMemoryFileSystem("/repo")
        val legacyPath = "/repo/legacy.jsonl"
        fs.writeText(
            legacyPath,
            listOf(
                """{"type":"session","version":1,"id":"legacy-1","timestamp":"2025-01-01T00:00:00Z","cwd":"/repo"}""",
                """{"type":"message","timestamp":"2025-01-01T00:00:01Z","message":{"role":"user","content":"Hello <script>alert(1)</script>","timestamp":1}}""",
                """{"type":"hookMessage","hookType":"notice","content":"Legacy hook text"}""",
            ).joinToString("\n") + "\n",
        )

        val sm = SessionManager.open(legacyPath, cwd = "/repo", fs = fs)
        assertEquals(CURRENT_SESSION_VERSION, sm.getHeader()?.version)
        val entries = sm.getEntries()
        assertEquals(2, entries.size)
        assertEquals(entries[0].id, entries[1].parentId, "Legacy linear entries must chain parentId cleanly")

        // Append assistant turn with thinking + tool call, then test appendContextEdit
        val asstId = sm.appendMessage(
            AssistantMessage(
                content = listOf(
                    ThinkingContent("Internal reasoning"),
                    TextContent("Answer body"),
                    ToolCall("tc-1", "read", buildJsonObject { put("path", "Main.kt") }),
                ),
                api = testModel.api,
                provider = testModel.provider,
                model = testModel.id,
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        sm.appendContextEdit(entries[0].id, ContextEditReplacement(listOf(TextContent("Redacted prompt"))))
        val ctx = sm.buildSessionContext()
        val firstUser = ctx.messages.first()
        assertTrue(firstUser.toString().contains("Redacted prompt"))

        // HTML export escapes unsafe tags and includes assistant/thinking/tool call content
        val html = exportSessionToHtml(sm, title = "Review <Demo>")
        assertTrue("<title>Review &lt;Demo&gt;</title>" in html)
        assertFalse("<script>alert(1)</script>" in html, "HTML export must escape raw script tags")
        assertTrue("&lt;script&gt;alert(1)&lt;/script&gt;" in html)
        assertTrue("Internal reasoning" in html)
        assertTrue("Answer body" in html)
        assertTrue("Tool Call:" in html)
        assertNotNull(asstId)
    }

    @Test
    fun powerShellToolOutputGuardCliFlagsAndReloadResourcesWork() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var observedShell: ShellKind? = null
        val exec = object : ProcessExecutor {
            override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit) =
                ProcessResult("ok", 0)

            override suspend fun executeWithSpill(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                maxTailBytes: Int,
                createSpillFile: (() -> String)?,
                shell: ShellKind,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult {
                observedShell = shell
                onOutputChunk("PS output\n")
                return ProcessResult("PS output\n", 0)
            }
        }
        val psTool = PowerShellTool("/repo", fs, exec)
        val psRes = psTool.execute("ps1", buildJsonObject { put("command", "Get-Location") })
        assertEquals(ShellKind.POWERSHELL, observedShell)
        assertFalse(psRes.isError)
        assertTrue((psRes.content.first() as TextContent).text.contains("PS output"))

        // OutputGuard spills oversized tool results
        val hugeTool = object : AgentTool {
            override val name = "huge_tool"
            override val label = "huge_tool"
            override val description = "returns huge payload"
            override val parameters: JsonObject = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit) =
                AgentToolResult(content = listOf(TextContent("A".repeat(250 * 1024))))
        }
        val guarded = OutputGuard.guardResult("huge_tool", hugeTool.execute("h1", buildJsonObject {}), fs, maxBytes = 8 * 1024)
        val guardedTxt = (guarded.content.first() as TextContent).text
        assertTrue("OutputGuard: huge_tool output exceeded" in guardedTxt)
        assertTrue("Full output saved to:" in guardedTxt)
        assertTrue((guarded.details as JsonObject)["outputGuarded"]?.jsonPrimitive?.contentOrNull == "true")

        // New CLI flags
        val cli = parseCliArgs(
            listOf(
                "-r", "my-session",
                "--fork", "abc12345",
                "--export", "out.html",
                "--models", "custom-models.json",
                "--agent-dir", "/custom-agent",
                "--theme", "light",
                "--tools", "read,bash,powershell",
            ),
        )
        assertTrue(cli.errors.isEmpty(), "Unexpected CLI parse errors: ${cli.errors}")
        assertTrue(cli.resume)
        assertEquals("my-session", cli.resumeQuery)
        assertEquals("abc12345", cli.forkEntryId)
        assertEquals("out.html", cli.exportHtmlPath)
        assertEquals("custom-models.json", cli.modelsPath)
        assertEquals("/custom-agent", cli.agentDir)
        assertEquals("light", cli.theme)
        assertEquals(listOf("read", "bash", "powershell"), cli.tools)

        // AgentSession.reloadResources() picks up newly added prompt template & models.json
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = testModel,
                sessionManager = SessionManager.inMemory("/repo", fs),
                streamFn = simpleStreamFn(),
                fs = fs,
            ),
        )
        assertEquals(0, session.resources.promptTemplates.size)
        fs.writeText("/agent/prompts/deploy.md", "---\ndescription: Deploy app\n---\nDeploy now.")
        fs.writeText(
            "/agent/models.json",
            """{"models":[{"id":"reloaded-m","provider":"custom","api":"openai-completions","baseUrl":"http://localhost:9999/v1"}]}""",
        )
        val reloaded = session.reloadResources()
        assertEquals(1, reloaded.promptTemplateCount)
        assertEquals(1, reloaded.customModelCount)
        assertNotNull(session.modelRegistry.find("custom", "reloaded-m"))
        session.close()
    }

    @Test
    fun themesKeybindingsWordDiffAndEightToolRenderersWork() {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText(
            "/agent/themes/ocean.json",
            """{"name":"ocean","extends":"dark","colors":{"accent":"#00bfff","error":"red"}}""",
        )
        fs.writeText(
            "/agent/keybindings.json",
            """{"tui.editor.submit":["ctrl+enter"],"tui.editor.externalEditor":"ctrl+g"}""",
        )

        val names = ThemeLoader.listAvailableNames("/agent", fs)
        assertTrue(listOf("dark", "light", "minimal", "ocean").all { it in names })
        val ocean = ThemeLoader.load("ocean", "/agent", fs)
        assertNotNull(ocean)
        assertEquals("ocean", ocean.name)
        assertTrue("\u001B[38;2;0;191;255m" in ocean.accentFg)

        val kb = KeybindingsLoader.load("/agent", fs)
        assertTrue("tui.editor.submit" in kb.actionsForParsedKey("ctrl+enter"))
        assertTrue("tui.editor.externalEditor" in kb.actionsForParsedKey("ctrl+g"))

        // Word-level inline diff highlights changed word distinctly from unchanged prefix
        val diff = "--- a/App.kt\n+++ b/App.kt\n@@ -1,1 +1,1 @@\n-val count = 10\n+val count = 20"
        val coloredDiff = ToolRenderers.renderInlineColoredDiff(diff)
        assertEquals(diff, stripAnsi(coloredDiff))
        assertTrue(InteractiveTheme.current.diffAddHighlightBg in coloredDiff)
        assertTrue(InteractiveTheme.current.diffRemoveHighlightBg in coloredDiff)

        // All 8 built-in tool renderers + MCP renderer produce tailored headers and bodies
        val toolsToCheck = listOf(
            Triple("read", buildJsonObject { put("path", "src/Main.kt"); put("offset", 10) }, "fun main() = 1"),
            Triple("edit", buildJsonObject { put("path", "src/Main.kt") }, diff),
            Triple("write", buildJsonObject { put("path", "src/New.kt"); put("content", "val x = 1\nval y = 2") }, "Wrote"),
            Triple("bash", buildJsonObject { put("command", "echo hello") }, "hello"),
            Triple("powershell", buildJsonObject { put("command", "Get-Date") }, "2026"),
            Triple("grep", buildJsonObject { put("pattern", "main"); put("glob", "*.kt") }, "src/Main.kt:1:fun main()"),
            Triple("find", buildJsonObject { put("pattern", "*.kt") }, "src/Main.kt\nsrc/sub/"),
            Triple("ls", buildJsonObject { put("path", "src") }, "Main.kt\nsub/"),
            Triple("mcp__github__list_issues", buildJsonObject { put("repo", "pi") }, "issue #1"),
        )
        for ((name, args, out) in toolsToCheck) {
            val header = stripAnsi(ToolRenderers.renderHeader(name, args, ToolBoxState.SUCCESS, null))
            val body = ToolRenderers.renderBody(name, args, out, null, expanded = false)
            assertTrue(header.isNotBlank(), "Header for $name must be non-blank")
            assertNotNull(body, "Body for $name must be non-null")
        }
    }

    @Test
    fun interactiveModeSlashCommandsClipboardExternalEditorAndLiveBashCancelWork() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            val fs = InMemoryFileSystem("/repo")
            val credStore = InMemoryCredentialStore(mapOf("openai" to ApiKeyCredential("sk-test")))
            val authManager = AuthManager(credentialStore = credStore)

            val bashStarted = CompletableDeferred<Unit>()
            val bashExec = object : ProcessExecutor {
                override suspend fun execute(
                    command: String,
                    cwd: String,
                    timeoutMs: Long?,
                    onOutputChunk: suspend (String) -> Unit,
                ): ProcessResult {
                    onOutputChunk("chunk-1\n")
                    bashStarted.complete(Unit)
                    try {
                        delay(30_000L)
                        return ProcessResult("chunk-1\n", 0)
                    } catch (e: CancellationException) {
                        throw e
                    }
                }
            }

            val sessionDir = "/sessions"
            val sm = SessionManager.create("/repo", sessionDir, fs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    agentDir = "/agent",
                    model = testModel,
                    sessionManager = sm,
                    authManager = authManager,
                    processExecutor = bashExec,
                    streamFn = simpleStreamFn { "Assistant reply to: $it" },
                    fs = fs,
                ),
            )
            // Seed a completed turn so /copy, /export, /tree, /fork all have real content
            session.prompt("First question")
            session.sessionManager.flush()

            val copiedTexts = mutableListOf<String>()
            val terminal = VirtualTerminal(columns = 100, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    connectMcpOnStart = false,
                    clipboardCopy = { txt -> copiedTexts += txt; true },
                    externalEditor = { current -> "$current [edited]" },
                ),
                parentScope = backgroundScope,
            )

            val runJob = launch { mode.run() }
            delay(20)

            fun submitLine(line: String) {
                mode.editor.setText(line)
                terminal.sendInput("\r")
            }

            // 1. /theme light switches active theme
            submitLine("/theme light")
            delay(20)
            assertEquals("light", InteractiveTheme.current.name)

            // 2. /copy copies last assistant text
            submitLine("/copy")
            delay(20)
            assertEquals(listOf("Assistant reply to: First question"), copiedTexts)

            // 3. /export writes standalone HTML file
            submitLine("/export report.html")
            delay(20)
            assertTrue(fs.exists("/repo/report.html"))
            assertTrue("Assistant reply to: First question" in fs.readText("/repo/report.html"))

            // 4. /reload reloads resources cleanly
            submitLine("/reload")
            delay(20)
            assertTrue("Reloaded resources:" in terminal.plainScreenText())

            // 5. /settings opens settings overlay and Esc closes it
            submitLine("/settings")
            delay(20)
            assertTrue("Auto compaction" in terminal.plainScreenText())
            terminal.sendInput("\u001B") // Esc closes modal
            delay(20)

            // 6. /tree opens tree modal and Esc closes it
            submitLine("/tree")
            delay(20)
            assertTrue("Session Tree" in terminal.plainScreenText())
            terminal.sendInput("\u001B")
            delay(20)

            // 7. /resume lists sessions and Esc closes it
            submitLine("/resume")
            delay(20)
            assertTrue("Resume Session" in terminal.plainScreenText())
            terminal.sendInput("\u001B")
            delay(20)

            // 8. /logout openai removes credential
            submitLine("/logout openai")
            delay(30)
            assertFalse(authManager.isProviderConfiguredSync("openai"))

            // 9. Ctrl+G invokes external editor and populates editor text
            mode.editor.setText("draft")
            terminal.sendInput("\u0007")
            delay(30)
            assertEquals("draft [edited]", mode.editor.getText())
            mode.editor.clear()

            // 10. !cmd streams live chunks and Esc cancels it
            submitLine("!sleep 30")
            bashStarted.await()
            delay(20)
            assertTrue("chunk-1" in terminal.plainScreenText(), "Live !bash chunk should render before exit")
            terminal.sendInput("\u001B") // Esc cancels active bash job
            delay(40)
            assertTrue("(cancelled)" in terminal.plainScreenText(), "Esc should cancel active !bash command")

            // 11. /fork forks from user entry and puts text back into editor
            val userEntryId = session.sessionManager.getBranch()
                .filterIsInstance<dev.pik.coding.session.SessionMessageEntry>()
                .first { it.message.role == "user" }.id
            submitLine("/fork $userEntryId")
            delay(20)
            assertEquals("First question", mode.editor.getText())

            mode.requestExit(0)
            runJob.join()
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
