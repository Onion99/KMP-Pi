package dev.pik.coding

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.coding.cli.CliMode
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.compaction.CompactionSettings
import dev.pik.coding.modes.PrintModeOptions
import dev.pik.coding.modes.PrintOutputMode
import dev.pik.coding.modes.runPrintMode
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.PikSettings
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentSessionAndModesTest {
    private val fauxModel = Model(
        id = "faux-coder",
        name = "Faux Coder",
        api = KnownApi.FAUX,
        provider = KnownProvider.FAUX,
        baseUrl = "faux://local",
        reasoning = true,
        contextWindow = 100_000,
    )

    private val noopExec = object : ProcessExecutor {
        override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit): ProcessResult =
            ProcessResult(output = "executed: $command", exitCode = 0)
    }

    @Test
    fun sdkEndToEndCodingSessionWritesEditsReadsAndPersistsJsonl() = runTest {
        val fs = InMemoryFileSystem("/project")
        fs.writeText("/project/AGENTS.md", "Always write clean Kotlin.")
        fs.writeText("/project/.pik/prompts/create.md", "Create file \$1 with greeting")

        var turn = 0
        val provider = FauxProvider(scope = this) { model, _, _ ->
            turn++
            when (turn) {
                1 -> AssistantMessage(
                    content = listOf(
                        ToolCall(
                            id = "tc_write",
                            name = "write",
                            arguments = buildJsonObject {
                                put("path", "hello.kt")
                                put("content", "fun greet() = \"Hi\"\n")
                            },
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 100, output = 30, totalTokens = 130),
                    stopReason = StopReason.TOOL_USE,
                )
                2 -> AssistantMessage(
                    content = listOf(
                        ToolCall(
                            id = "tc_edit",
                            name = "edit",
                            arguments = buildJsonObject {
                                put("path", "hello.kt")
                                put("oldText", "\"Hi\"")
                                put("newText", "\"Hello Pik\"")
                            },
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 150, output = 40, totalTokens = 190),
                    stopReason = StopReason.TOOL_USE,
                )
                else -> AssistantMessage(
                    content = listOf(TextContent("Created and updated hello.kt successfully.")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 200, output = 20, totalTokens = 220),
                    stopReason = StopReason.STOP,
                )
            }
        }

        val sessionMgr = SessionManager.create("/project", "/project/.sessions", fs)
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = sessionMgr,
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )

        // Uses prompt template `/create hello.kt`!
        session.prompt("/create hello.kt")
        assertEquals("fun greet() = \"Hello Pik\"\n", fs.readText("/project/hello.kt"))
        assertEquals("Created and updated hello.kt successfully.", session.getLastAssistantText())

        val stats = session.getSessionStats()
        assertEquals(1, stats.userMessages)
        assertEquals(3, stats.assistantMessages)
        assertEquals(2, stats.toolCalls)
        assertEquals(2, stats.toolResults)
        assertEquals(540L, stats.tokens.total)

        // Verify persisted JSONL can be reopened with full history
        session.dispose()
        val reopened = SessionManager.open(session.sessionFile!!, "/project", fs = fs)
        val restored = reopened.buildSessionContext()
        assertTrue(restored.messages.size >= 6)
    }

    @Test
    fun autoCompactsAndRetriesOnContextOverflow() = runTest {
        val fs = InMemoryFileSystem("/project")
        var callCount = 0
        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            callCount++
            when (callCount) {
                1 -> AssistantMessage(
                    content = emptyList(),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.ERROR,
                    errorMessage = "prompt is too long: 210000 tokens > 200000 maximum",
                )
                2 -> {
                    // Compaction summarization request
                    AssistantMessage(
                        content = listOf(TextContent("## Goal\nCompacted summary")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        stopReason = StopReason.STOP,
                    )
                }
                else -> AssistantMessage(
                    content = listOf(TextContent("Recovered after compaction!")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(
                    PikSettings(compaction = CompactionSettings(enabled = true, keepRecentTokens = 10)),
                    fs = fs,
                ),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )

        val events = mutableListOf<AgentSessionEvent>()
        session.subscribe { events += it }

        session.prompt("Huge task")

        assertEquals(3, callCount)
        assertEquals("Recovered after compaction!", session.getLastAssistantText())
        assertTrue(events.any { it is AgentSessionEvent.CompactionStart && it.reason == "overflow" })
        assertTrue(events.any { it is AgentSessionEvent.CompactionEnd && it.result != null })
        session.dispose()
    }

    @Test
    fun printModeOutputsTextAndCompactJsonEvents() = runTest {
        val fs = InMemoryFileSystem("/project")
        val provider = FauxProvider(scope = this) { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("Hello from print mode")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }

        // Text mode
        val textSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        val stdoutText = StringBuilder()
        val stderrText = StringBuilder()
        val code1 = runPrintMode(
            textSession,
            PrintModeOptions(mode = PrintOutputMode.TEXT, initialMessage = "Say hi"),
            writeStdout = { stdoutText.append(it) },
            writeStderr = { stderrText.append(it) },
        )
        assertEquals(0, code1)
        assertEquals("Hello from print mode\n", stdoutText.toString())
        assertEquals("", stderrText.toString())

        // JSON mode
        val jsonSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        val jsonLines = mutableListOf<String>()
        val code2 = runPrintMode(
            jsonSession,
            PrintModeOptions(mode = PrintOutputMode.JSON, initialMessage = "Say hi"),
            writeStdout = { chunk -> jsonLines += chunk.trim() },
            writeStderr = {},
        )
        assertEquals(0, code2)
        val parsedEvents = jsonLines.map { PikAiJson.parseToJsonElement(it).jsonObject }
        assertEquals("session", parsedEvents.first()["type"]?.jsonPrimitive?.content)
        val updateEvent = parsedEvents.first { it["type"]?.jsonPrimitive?.content == "message_update" }
        // Verify partial snapshot is stripped in wire JSON!
        assertFalse("partial" in updateEvent["assistantMessageEvent"]!!.jsonObject)
    }

    @Test
    fun rpcModeHandlesCommandsAndStreamsResponses() = runTest {
        val fs = InMemoryFileSystem("/project")
        fs.writeText("/project/.pik/prompts/ping.md", "Ping \$1")
        val provider = FauxProvider(scope = this) { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("RPC reply OK")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )

        val commands = ArrayDeque(
            listOf(
                """{"id":"1","type":"get_state"}""",
                """{"id":"2","type":"set_session_name","name":"My KMP Session"}""",
                """{"id":"3","type":"set_thinking_level","level":"medium"}""",
                """{"id":"4","type":"get_commands"}""",
                """{"id":"5","type":"bash","command":"echo hi"}""",
                """{"id":"6","type":"prompt","message":"Hello RPC"}""",
                """{"id":"7","type":"nonexistent_cmd"}""",
            ),
        )
        val outputs = mutableListOf<String>()
        runRpcMode(
            session = session,
            readLine = { if (commands.isEmpty()) null else commands.removeFirst() },
            writeLine = { outputs += it },
        )

        val responses = outputs
            .map { PikAiJson.parseToJsonElement(it).jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "response" }
            .associateBy { it["id"]?.jsonPrimitive?.content }

        assertTrue(responses["1"]!!["success"]!!.jsonPrimitive.boolean)
        assertTrue(responses["2"]!!["success"]!!.jsonPrimitive.boolean)
        assertTrue(responses["3"]!!["success"]!!.jsonPrimitive.boolean)
        assertEquals(ThinkingLevel.MEDIUM, session.thinkingLevel)
        assertEquals("My KMP Session", session.sessionName)
        assertEquals(1, responses["4"]!!["data"]!!.jsonObject["commands"]!!.jsonArray.size)
        assertEquals("executed: echo hi", responses["5"]!!["data"]!!.jsonObject["output"]!!.jsonPrimitive.content)
        assertTrue(responses["6"]!!["success"]!!.jsonPrimitive.boolean)
        assertFalse(responses["7"]!!["success"]!!.jsonPrimitive.boolean)
        assertEquals("RPC reply OK", session.getLastAssistantText())
    }

    @Test
    fun cliArgsParsesFlagsAndValidatesErrors() {
        val ok = parseCliArgs(
            listOf(
                "-p",
                "--mode", "json",
                "--provider", "anthropic",
                "--model", "claude-sonnet-4-5",
                "--thinking", "high",
                "--tools", "read,edit,grep",
                "@README.md",
                "Explain this project",
            ),
        )
        assertTrue(ok.errors.isEmpty())
        assertTrue(ok.print)
        assertEquals(CliMode.JSON, ok.mode)
        assertEquals("anthropic", ok.provider)
        assertEquals("claude-sonnet-4-5", ok.model)
        assertEquals(ThinkingLevel.HIGH, ok.thinking)
        assertEquals(listOf("read", "edit", "grep"), ok.tools)
        assertEquals(listOf("README.md"), ok.fileArgs)
        assertEquals(listOf("Explain this project"), ok.messages)

        val bad = parseCliArgs(listOf("--mode", "invalid", "--tools", "read,bogus"))
        assertEquals(2, bad.errors.size)
    }

    @Test
    fun resumedSwitchedAndForkedSessionsPreserveSystemPromptAndSettingsThinkingLevel() = runTest {
        val fs = InMemoryFileSystem("/project")
        val provider = FauxProvider(scope = this) { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }
        val settingsMgr = SettingsManager.inMemory(
            PikSettings(defaultThinkingLevel = ThinkingLevel.MEDIUM),
            fs = fs,
        )

        val sessionDir = "/project/.sessions"
        val mgr1 = SessionManager.create("/project", sessionDir, fs)
        val session1 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                systemPrompt = "CUSTOM-SYSTEM-PROMPT",
                sessionManager = mgr1,
                settingsManager = settingsMgr,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        // New session honors settingsManager.getDefaultThinkingLevel()
        assertEquals(ThinkingLevel.MEDIUM, session1.thinkingLevel)
        session1.prompt("First prompt")
        val firstUserEntryId = mgr1.getEntries().first {
            it is dev.pik.coding.session.SessionMessageEntry && it.message.role == "user"
        }.id
        session1.prompt("Second prompt")
        val savedPath = session1.sessionFile!!
        session1.dispose()

        // 1. Resuming from disk must prepend the system prompt
        val reopenedMgr = SessionManager.open(savedPath, "/project", fs = fs)
        val resumed = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                systemPrompt = "CUSTOM-SYSTEM-PROMPT",
                sessionManager = reopenedMgr,
                settingsManager = settingsMgr,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        assertEquals("system", resumed.messages.first().role)
        assertTrue("CUSTOM-SYSTEM-PROMPT" in resumed.agent.systemPrompt)

        // 2. switchSession must preserve the system prompt
        resumed.switchSession(savedPath)
        assertEquals("system", resumed.messages.first().role)
        assertTrue("CUSTOM-SYSTEM-PROMPT" in resumed.agent.systemPrompt)

        // 3. fork must preserve the system prompt
        resumed.fork(firstUserEntryId)
        assertEquals("system", resumed.messages.first().role)
        assertTrue("CUSTOM-SYSTEM-PROMPT" in resumed.agent.systemPrompt)
        resumed.dispose()
    }

    @Test
    fun wave0ProjectSettingsTrustGateAndSaveGlobalPreservesUnknownKeys() = runTest {
        val fs = InMemoryFileSystem("/project")
        fs.writeText(
            "/home/.pik/agent/settings.json",
            """{"theme":"tokyo-night","packages":["pkg-a"],"defaultThinkingLevel":"low"}""",
        )
        fs.writeText(
            "/project/.pik/settings.json",
            """{"defaultThinkingLevel":"high","enabledTools":["bash"]}""",
        )

        // 1) Untrusted project must NOT load .pik/settings.json
        val untrustedSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        assertEquals(ThinkingLevel.LOW, untrustedSession.thinkingLevel)
        assertTrue("read" in untrustedSession.tools.map { it.name })
        untrustedSession.dispose()

        // 2) Trusted project loads .pik/settings.json
        val trustedSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/project", fs),
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        assertEquals(ThinkingLevel.HIGH, trustedSession.thinkingLevel)
        assertEquals(listOf("bash"), trustedSession.tools.map { it.name })
        trustedSession.dispose()

        // 3) saveGlobal() must preserve unknown TS Pi settings keys (theme, packages)
        val mgr = SettingsManager.load(cwd = "/project", agentDir = "/home/.pik/agent", fs = fs)
        mgr.setCompactionEnabled(false)
        mgr.saveGlobal()
        val savedJson = PikAiJson.parseToJsonElement(fs.readText("/home/.pik/agent/settings.json")).jsonObject
        assertEquals("tokyo-night", savedJson["theme"]?.jsonPrimitive?.content)
        assertEquals("pkg-a", savedJson["packages"]?.jsonArray?.single()?.jsonPrimitive?.content)
        assertEquals(false, savedJson["compaction"]?.jsonObject?.get("enabled")?.jsonPrimitive?.boolean)
    }

    @Test
    fun wave0PrintModeAcceptsImageOnlyPrompt() = runTest {
        val fs = InMemoryFileSystem("/project")
        var sawImageCount = 0
        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            val user = ctx.messages.last { it is dev.pik.ai.model.UserMessage } as dev.pik.ai.model.UserMessage
            sawImageCount = user.content.count { it is dev.pik.ai.model.ImageContent }
            AssistantMessage(
                content = listOf(TextContent("Image described")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> provider.stream(m, c, o) },
                fs = fs,
                processExecutor = noopExec,
            ),
        )
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val code = runPrintMode(
            session = session,
            options = PrintModeOptions(
                mode = PrintOutputMode.TEXT,
                initialMessage = "",
                initialImages = listOf(dev.pik.ai.model.ImageContent("iVBORw0KGgo=", "image/png")),
            ),
            writeStdout = { stdout.append(it) },
            writeStderr = { stderr.append(it) },
        )
        assertEquals(0, code, stderr.toString())
        assertEquals(1, sawImageCount)
        assertEquals("Image described\n", stdout.toString())
        session.dispose()
    }

    @Test
    fun wave0RpcModeDoesNotBlockGetStateOrAbortDuringLongBash() = runTest {
        val fs = InMemoryFileSystem("/project")
        val bashStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val hangingExec = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult {
                bashStarted.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pik/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(fs = fs),
                streamFn = { m, c, o -> FauxProvider(scope = this) { mm, _, _ -> AssistantMessage(listOf(TextContent("ok")), mm.api, mm.provider, mm.id, stopReason = StopReason.STOP) }.stream(m, c, o) },
                fs = fs,
                processExecutor = hangingExec,
            ),
        )

        val incoming = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val outputs = mutableListOf<String>()
        val getStateReplied = kotlinx.coroutines.CompletableDeferred<Unit>()

        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { incoming.receiveCatching().getOrNull() },
                writeLine = { line ->
                    outputs += line
                    if ("\"id\":\"state1\"" in line) getStateReplied.complete(Unit)
                },
            )
        }

        incoming.send("""{"id":"bash1","type":"bash","command":"sleep 999"}""")
        bashStarted.await()
        // get_state MUST reply immediately while bash1 is still blocked
        incoming.send("""{"id":"state1","type":"get_state"}""")
        getStateReplied.await()
        // abort MUST cancel bash1 cleanly
        incoming.send("""{"id":"abort1","type":"abort"}""")
        incoming.close()
        rpcJob.join()

        val responses = outputs
            .map { PikAiJson.parseToJsonElement(it).jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "response" }
            .associateBy { it["id"]?.jsonPrimitive?.content }

        assertTrue(responses["state1"]!!["success"]!!.jsonPrimitive.boolean)
        assertTrue(responses["abort1"]!!["success"]!!.jsonPrimitive.boolean)
        assertTrue(responses["bash1"]!!["data"]!!.jsonObject["cancelled"]!!.jsonPrimitive.boolean)
        session.dispose()
    }

    @Test
    fun wave0WalkFilesBreaksSymlinkCyclesViaRealPathAndEditWriteShareFileLock() = runTest {
        // 1) Symlink loop: /repo/sub/loop -> /repo (realPath resolves cycle cleanly)
        val baseFs = InMemoryFileSystem("/repo")
        baseFs.writeText("/repo/hello.txt", "target needle")
        baseFs.mkdirs("/repo/sub")
        val symlinkFs = object : dev.pik.coding.platform.FileSystem by baseFs {
            override fun listDir(path: String): List<dev.pik.coding.platform.DirEntry> {
                val norm = baseFs.normalize(path)
                val baseEntries = baseFs.listDir(path)
                return if (norm == "/repo/sub") {
                    baseEntries + dev.pik.coding.platform.DirEntry(
                        name = "loop",
                        path = "/repo/sub/loop",
                        isDirectory = true,
                    )
                } else {
                    baseEntries
                }
            }

            override fun realPath(path: String): String {
                val norm = baseFs.normalize(path)
                return if (norm == "/repo/sub/loop") "/repo" else norm
            }
        }
        val findTool = dev.pik.coding.tools.FindTool("/repo", symlinkFs)
        val findRes = findTool.execute("f1", buildJsonObject { put("pattern", "*.txt") }) {}
        val findText = (findRes.content.single() as TextContent).text
        assertEquals("hello.txt", findText.trim())

        // 2) createAllBuiltInTools shares one FileLockRegistry between EditTool and WriteTool
        baseFs.writeText("/repo/shared.txt", "alpha beta")
        val tools = dev.pik.coding.tools.createAllBuiltInTools("/repo", baseFs, noopExec)
        val editTool = tools["edit"]!!
        val writeTool = tools["write"]!!
        // Both execute cleanly on the same path without corruption
        editTool.execute(
            "e1",
            buildJsonObject {
                put("path", "shared.txt")
                put("edits", buildJsonArray {
                    add(buildJsonObject {
                        put("oldText", "alpha")
                        put("newText", "ALPHA")
                    })
                })
            },
        ) {}
        assertEquals("ALPHA beta", baseFs.readText("/repo/shared.txt"))
        writeTool.execute(
            "w1",
            buildJsonObject {
                put("path", "shared.txt")
                put("content", "overwritten")
            },
        ) {}
        assertEquals("overwritten", baseFs.readText("/repo/shared.txt"))
    }
}
