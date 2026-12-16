package dev.pi.coding

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.Usage
import dev.pi.coding.cli.CliMode
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.compaction.CompactionSettings
import dev.pi.coding.modes.PrintModeOptions
import dev.pi.coding.modes.PrintOutputMode
import dev.pi.coding.modes.runPrintMode
import dev.pi.coding.modes.runRpcMode
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.PiSettings
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.runtime.AgentSessionEvent
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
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
        fs.writeText("/project/.pi/prompts/create.md", "Create file \$1 with greeting")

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
                                put("newText", "\"Hello KMP Pi\"")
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
                agentDir = "/home/.pi/agent",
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
        assertEquals("fun greet() = \"Hello KMP Pi\"\n", fs.readText("/project/hello.kt"))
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
                agentDir = "/home/.pi/agent",
                model = fauxModel,
                sessionManager = SessionManager.inMemory("/project", fs),
                settingsManager = SettingsManager.inMemory(
                    PiSettings(compaction = CompactionSettings(enabled = true, keepRecentTokens = 10)),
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
                agentDir = "/home/.pi/agent",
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
                agentDir = "/home/.pi/agent",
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
        val parsedEvents = jsonLines.map { PiAiJson.parseToJsonElement(it).jsonObject }
        assertEquals("session", parsedEvents.first()["type"]?.jsonPrimitive?.content)
        val updateEvent = parsedEvents.first { it["type"]?.jsonPrimitive?.content == "message_update" }
        // Verify partial snapshot is stripped in wire JSON!
        assertFalse("partial" in updateEvent["assistantMessageEvent"]!!.jsonObject)
    }

    @Test
    fun rpcModeHandlesCommandsAndStreamsResponses() = runTest {
        val fs = InMemoryFileSystem("/project")
        fs.writeText("/project/.pi/prompts/ping.md", "Ping \$1")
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
                agentDir = "/home/.pi/agent",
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
            .map { PiAiJson.parseToJsonElement(it).jsonObject }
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
            PiSettings(defaultThinkingLevel = ThinkingLevel.MEDIUM),
            fs = fs,
        )

        val sessionDir = "/project/.sessions"
        val mgr1 = SessionManager.create("/project", sessionDir, fs)
        val session1 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pi/agent",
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
            it is dev.pi.coding.session.SessionMessageEntry && it.message.role == "user"
        }.id
        session1.prompt("Second prompt")
        val savedPath = session1.sessionFile!!
        session1.dispose()

        // 1. Resuming from disk must prepend the system prompt
        val reopenedMgr = SessionManager.open(savedPath, "/project", fs = fs)
        val resumed = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/project",
                agentDir = "/home/.pi/agent",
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
}
