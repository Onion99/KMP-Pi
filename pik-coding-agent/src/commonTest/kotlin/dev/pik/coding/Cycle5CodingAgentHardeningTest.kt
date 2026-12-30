package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.compaction.compactBranch
import dev.pik.coding.mcp.FileMcpOAuthStateStore
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ToolBoxState
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.modes.interactive.expandInteractiveAtFiles
import dev.pik.coding.modes.interactive.spreadLeftRight
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.PromptTemplate
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.expandPromptTemplate
import dev.pik.coding.resources.parseFrontmatter
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.RollingTailBuffer
import dev.pik.coding.tools.TextEdit
import dev.pik.coding.tools.applyEditsToNormalizedContent
import dev.pik.mcp.oauth.McpOAuthState
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle5CodingAgentHardeningTest {

    private fun testModel(id: String = "gpt-5.4", provider: String = "openai"): Model = Model(
        id = id,
        name = id,
        api = KnownApi.FAUX,
        provider = provider,
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    @Test
    fun rollingTailBufferMatchesExactLineAndUtf8BoundsAcrossEdgeCases() {
        // 1. Trailing newline terminates last line cleanly
        val b1 = RollingTailBuffer(maxLines = 2, maxBytes = 100)
        b1.append("line1\nline2\nline3\n")
        assertEquals("line2\nline3", b1.renderTail())

        // 2. Single line > maxBytes trims cleanly without splitting UTF-8 / emoji surrogate pairs
        val b2 = RollingTailBuffer(maxLines = 10, maxBytes = 8)
        b2.append("ab🚀cd🎉") // 'a'(1) 'b'(1) 🚀(4) 'c'(1) 'd'(1) 🎉(4) -> last 8 bytes = "cd🎉"(6)
        val tail2 = b2.renderTail()
        assertEquals("cd🎉", tail2)

        // 3. Multi-wrap stress (>3x window) preserves exact final lines
        val b3 = RollingTailBuffer(maxLines = 3, maxBytes = 200)
        for (i in 1..500) {
            b3.append("row-$i-payload-abcdefghij\n")
        }
        assertEquals(
            "row-498-payload-abcdefghij\nrow-499-payload-abcdefghij\nrow-500-payload-abcdefghij",
            b3.renderTail(),
        )
    }

    @Test
    fun editDiffFirstChangedLineResourceLoaderYamlAndCorruptOAuthStoreProtection() = runTest {
        // 1. EditDiff firstChangedLine points to the exact changed line, not hunk context line 1
        val oldText = (1..10).joinToString("\n") { "line $it" }
        val applied = applyEditsToNormalizedContent(oldText, listOf(TextEdit("line 7", "CHANGED 7")), filePath = "demo.txt")
        assertEquals(7, applied.firstChangedLine)

        // 2. ResourceLoader parses multiline YAML frontmatter (folded > and literal |) and guards huge $9999999999999
        val (meta, body) = parseFrontmatter(
            """
            ---
            name: multi-skill
            description: >
              First line of
              folded description
            ---
            Skill body text
            """.trimIndent(),
        )
        assertEquals("multi-skill", meta["name"])
        assertEquals("First line of folded description", meta["description"])
        assertEquals("Skill body text", body.trim())

        val tpl = PromptTemplate(name = "huge", description = "", content = "Arg=$9999999999999 ok=$1", filePath = "/test.md")
        assertEquals("Arg= ok=hello", expandPromptTemplate("/huge hello", listOf(tpl)))

        // 3. FileMcpOAuthStateStore refuses to overwrite corrupt mcp-auth.json
        val fs = InMemoryFileSystem("/workspace")
        fs.writeText("/agent/mcp-auth.json", "{corrupt json")
        val store = FileMcpOAuthStateStore("/agent/mcp-auth.json", fs)
        assertFailsWith<IllegalStateException> {
            store.save("srv", McpOAuthState(serverUrl = "https://mcp.test"))
        }
        assertFailsWith<IllegalStateException> {
            store.delete("srv")
        }
    }

    @Test
    fun sessionStatsCountsPreCompactionAndExtraUsageAndEmptyCompactionShortCircuits() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val sm = SessionManager.inMemory("/repo", fs)
        sm.appendMessage(UserMessage("u1").toAgentMessage())
        sm.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("a1")),
                api = KnownApi.FAUX,
                provider = "openai",
                model = "gpt-5.4",
                usage = Usage(input = 100, output = 40, cacheRead = 20, totalTokens = 160),
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        sm.appendMessage(
            ToolResultMessage(
                toolCallId = "tc1",
                toolName = "bash",
                content = listOf(TextContent("ok")),
                usage = Usage(input = 10, output = 5, totalTokens = 15),
            ).toAgentMessage(),
        )
        sm.appendUsage(
            kind = "aux",
            provider = "openai",
            model = "gpt-5.4",
            usage = Usage(input = 50, output = 25, totalTokens = 75),
        )
        val leafBefore = sm.getLeafId()!!
        sm.appendCompaction(
            summary = "earlier summary",
            firstKeptEntryId = leafBefore,
            tokensBefore = 160,
            usage = Usage(input = 30, output = 10, totalTokens = 40),
        )

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = sm,
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
            ),
        )
        val stats = session.getSessionStats()
        assertEquals(1, stats.userMessages, "Pre-compaction user message must still be counted in session stats")
        assertEquals(1, stats.assistantMessages)
        assertEquals(1, stats.toolResults)
        assertEquals(190L, stats.tokens.input)
        assertEquals(80L, stats.tokens.output)
        assertEquals(20L, stats.tokens.cacheRead)
        assertEquals(290L, stats.tokens.total)
        session.dispose()

        // Empty session compaction short-circuits without invoking streamFn
        val emptySm = SessionManager.inMemory("/repo", fs)
        var streamCalls = 0
        val (compactRes, _) = compactBranch(
            branchEntries = emptySm.getBranch(),
            model = testModel(),
            apiKey = "k",
            streamFn = { _, _, _ ->
                streamCalls++
                error("should not be called on empty session")
            },
        )
        assertEquals(0, streamCalls)
        assertEquals("", compactRes.summary)
    }

    @Test
    fun uiRenderersShowWriteErrorsWrapLongAssistantErrorsSuppressOrphanHeadersAndExpandAtFiles() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)

            // 1. ToolRenderers renders ERROR output for `write` instead of hiding it behind args["content"]
            val writeErr = ToolRenderers.renderBody(
                toolName = "write",
                args = buildJsonObject {
                    put("path", "/readonly/file.kt")
                    put("content", "should not replace error message")
                },
                outputText = "Permission denied: /readonly/file.kt",
                details = null,
                expanded = false,
                state = ToolBoxState.ERROR,
            )
            assertTrue(writeErr != null && "Permission denied" in stripAnsi(writeErr))
            assertFalse("should not replace error message" in stripAnsi(writeErr))

            // 2. AssistantMessageComponent wraps long error stopLine within width & suppresses orphan tool-call-only header
            val longErr = "Provider 429 rate limit exceeded: " + "retry-after-details ".repeat(6)
            val errAsst = AssistantMessageComponent(
                AssistantMessage(
                    content = emptyList(),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.ERROR,
                    errorMessage = longErr,
                ),
            )
            val errLines = errAsst.render(48)
            assertTrue(errLines.all { visibleWidth(it) <= 48 }, "Wrapped error stopLine must not exceed width")
            assertTrue(errLines.count { "retry-after-details" in stripAnsi(it) } >= 2, "Long error must wrap across lines")

            val toolOnlyAsst = AssistantMessageComponent(
                AssistantMessage(
                    content = listOf(ToolCall("c1", "read", buildJsonObject { put("path", "a.kt") })),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.TOOL_USE,
                ),
            )
            assertTrue(toolOnlyAsst.render(80).isEmpty(), "Tool-call-only assistant turn must not render orphan header")

            // 3. spreadLeftRight preserves both left & right cleanly under narrow widths
            val spread = spreadLeftRight("Very long primary command title here", "metadata-tag-right", 36)
            assertTrue(visibleWidth(spread) <= 36)
            val plainSpread = stripAnsi(spread)
            assertTrue("Very long" in plainSpread && "meta" in plainSpread, "Both sides should stay readable: '$plainSpread'")

            // 4. Interactive @file expansion attaches workspace text & image files while leaving @mentions/emails untouched
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/workspace/src/Main.kt", "fun main() = Unit")
            fs.writeText("/workspace/docs/my notes.txt", "hello notes")
            fs.writeBytes("/workspace/shot.png", byteArrayOf(1, 2, 3, 4))
            val exp = expandInteractiveAtFiles(
                rawText = """Explain @src/Main.kt, @"docs/my notes.txt" and @shot.png for user@example.com @Override""",
                cwd = "/workspace",
                fs = fs,
            )
            assertEquals(listOf("src/Main.kt", "docs/my notes.txt", "shot.png"), exp.attachedFiles)
            assertEquals(1, exp.images.size)
            assertEquals("image/png", exp.images.single().mimeType)
            assertTrue("""<file name="src/Main.kt">""" in exp.expandedPrompt)
            assertTrue("fun main() = Unit" in exp.expandedPrompt)
            assertTrue("hello notes" in exp.expandedPrompt)
            assertTrue("user@example.com @Override" in exp.expandedPrompt)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeGuardsBusyReloadAbortsRetryWithEscPersistsSettingsAndZeroJumpSplitDock() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val sm = SessionManager.inMemory("/workspace", fs)
            repeat(25) { i -> sm.appendMessage(UserMessage("seed-$i").toAgentMessage()) }
            val settingsMgr = SettingsManager.load("/workspace", "/agent", fs, includeProjectSettings = false)

            var calls = 0
            val flaky = FauxProvider(scope = this) { m, _, _ ->
                calls++
                AssistantMessage(
                    content = emptyList(),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
                    stopReason = StopReason.ERROR,
                    errorMessage = "HTTP 429 rate limit exceeded",
                )
            }
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel("gpt-5.4", "openai"),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = sm,
                    settingsManager = settingsMgr,
                    streamFn = { m, c, o -> flaky.stream(m, c, o) },
                    fs = fs,
                ),
            )
            session.modelRegistry.register(testModel("claude-sonnet-4-6", "anthropic"))
            session.modelRegistry.setApiKey("openai", "sk-test-openai")
            session.modelRegistry.setApiKey("anthropic", "sk-test-anthropic")

            val vt = VirtualTerminal(columns = 126, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // 1. Zero-jump split dock even when scrolled up (detached scroll lives in Header, NOT a jumping footer)
            val beforeScrollBottom = stripAnsi(vt.getRenderedLines().last()).trim()
            vt.sendInput("\u001B[5~") // PageUp
            advanceUntilIdle()
            val bottomAfterScroll = stripAnsi(vt.getRenderedLines().last()).trim()
            assertEquals(beforeScrollBottom, bottomAfterScroll, "Detached scroll must NOT cause 1-row dock jump in split mode")
            assertTrue("Ctrl+End" in vt.plainScreenText())
            vt.sendInput("\u001B[1;5F") // Ctrl+End
            advanceUntilIdle()

            // 2. Command Palette puts ACTION entries at the top (ahead of models)
            vt.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            val paletteLines = vt.plainScreenText().lines()
            val firstSelectedPaletteLine = paletteLines.firstOrNull { "› " in it && "ACTION" in it }.orEmpty()
            assertTrue("ACTION" in firstSelectedPaletteLine, "Command Palette must prioritize ACTION items first:\n${vt.plainScreenText()}")
            vt.sendInput("\u001B") // close palette
            advanceUntilIdle()

            // 3. Ctrl+L opens Model Selector; Esc closes; Ctrl+P cycles model on empty editor
            vt.sendInput("\u000C") // Ctrl+L
            advanceUntilIdle()
            assertTrue("Select Model" in vt.plainScreenText(), "Ctrl+L must open Model Selector")
            vt.sendInput("\u001B") // close
            advanceUntilIdle()
            val beforeCycle = session.model.id
            vt.sendInput("\u0010") // Ctrl+P on empty editor
            advanceUntilIdle()
            assertTrue(session.model.id != beforeCycle, "Ctrl+P on empty editor must cycle model")

            // 4. Ctrl+O / Ctrl+T persist expandTools & showThinking into settings.json
            vt.sendInput("\u000F") // Ctrl+O -> expandTools = true
            vt.sendInput("\u0014") // Ctrl+T -> showThinking = false
            advanceUntilIdle()
            val reloadedSettings = SettingsManager.load("/workspace", "/agent", fs, includeProjectSettings = false)
            assertTrue(reloadedSettings.getExpandTools(), "expandTools must persist to settings.json")
            assertFalse(reloadedSettings.getShowThinking(), "showThinking must persist to settings.json")

            // 5. While in auto-retry backoff: /reload is safely blocked, Alt+Up dequeues steered msg, Esc aborts cleanly
            val promptLaunch = launch {
                vt.sendText("trigger retry\r")
            }
            advanceTimeBy(100L)
            assertTrue(session.isBusy, "Session must report isBusy during auto-retry backoff")

            vt.sendText("/reload\r")
            advanceTimeBy(50L)
            assertTrue("Cannot reload resources while busy" in vt.plainScreenText(), "/reload while busy must show safe warning")

            // Steer while busy -> Alt+Up restores queued message into editor
            vt.sendText("steered note\r")
            advanceTimeBy(50L)
            assertEquals(1, session.pendingMessageCount)
            vt.sendInput("\u001B\u001B[A") // Alt+Up (or CSI 1;3A)
            vt.sendInput("\u001B[1;3A")
            advanceTimeBy(50L)
            assertEquals(0, session.pendingMessageCount)
            assertTrue("steered note" in mode.editor.getText(), "Alt+Up must restore queued message to editor")
            mode.editor.clear()

            // Esc aborts auto-retry backoff cleanly without hanging
            vt.sendInput("\u001B")
            advanceUntilIdle()
            promptLaunch.join()
            assertFalse(session.isBusy)
            assertEquals(1, calls, "Esc during auto-retry backoff must prevent retry attempt 2")

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun auditHardeningRpcConcurrentBashPromptYamlNestedEditDiffNoOpSessionIndexAndAllThemeViewportWidths() = runTest {
        val fs = InMemoryFileSystem("/workspace")

        // 1. RpcMode concurrent bash + prompt does NOT block reader loop
        val bashStarted = CompletableDeferred<Unit>()
        val releaseBash = CompletableDeferred<Unit>()
        val slowExec = object : dev.pik.coding.platform.ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): dev.pik.coding.platform.ProcessResult {
                bashStarted.complete(Unit)
                releaseBash.await()
                return dev.pik.coding.platform.ProcessResult("bash-done", 0)
            }
        }
        val rpcProvider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("prompt-ok")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val rpcSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                streamFn = { m, c, o -> rpcProvider.stream(m, c, o) },
                processExecutor = slowExec,
                fs = fs,
            ),
        )
        val rpcOut = mutableListOf<String>()
        var rpcStep = 0
        val promptAck = CompletableDeferred<Unit>()
        val rpcJob = launch {
            dev.pik.coding.modes.runRpcMode(
                session = rpcSession,
                readLine = {
                    when (rpcStep++) {
                        0 -> """{"id":"b1","type":"bash","command":"sleep 10"}"""
                        1 -> {
                            bashStarted.await()
                            """{"id":"p1","type":"prompt","message":"hello while bash runs"}"""
                        }
                        2 -> {
                            promptAck.await()
                            releaseBash.complete(Unit)
                            null
                        }
                        else -> null
                    }
                },
                writeLine = { line ->
                    rpcOut += line
                    if ("\"id\":\"p1\"" in line && "\"success\":true" in line) {
                        promptAck.complete(Unit)
                    }
                },
            )
        }
        rpcJob.join()
        assertTrue(rpcOut.any { "\"id\":\"p1\"" in it && "\"success\":true" in it }, "Prompt during RPC bash must succeed: $rpcOut")
        assertTrue(rpcOut.any { "\"id\":\"b1\"" in it && "\"success\":true" in it }, "Concurrent RPC bash must complete: $rpcOut")
        rpcSession.dispose()

        // 2. ResourceLoader loadSkills multiline YAML (| relative indent), nested metadata non-clobbering, huge slice clamp
        fs.writeText(
            "/workspace/.pik/skills/nested-skill/SKILL.md",
            """
            ---
            name: top-skill
            metadata:
              name: nested-wrong-name
              description: nested-wrong-desc
            description: |
              Line 1
                Indented line 2
            ---
            Body here
            """.trimIndent(),
        )
        val res = dev.pik.coding.resources.ResourceLoader.load("/workspace", "/agent", fs = fs)
        val sk = res.skills.single { it.name == "top-skill" }
        assertEquals("Line 1\n  Indented line 2", sk.description)

        val sliceTpl = PromptTemplate("sl", "", "Args=\${@:1:9999999999999}", "/sl.md")
        assertEquals("Args=a b c", expandPromptTemplate("/sl a b c", listOf(sliceTpl)))

        // 3. EditDiff skips leading no-op cluster so firstChangedLine points to real change
        val lines20 = (1..20).joinToString("\n") { "row-${it.toString().padStart(2, '0')}" }
        val diffRes = applyEditsToNormalizedContent(
            lines20,
            listOf(TextEdit("row-02", "row-02"), TextEdit("row-15", "ROW-15-CHANGED")),
            filePath = "f.txt",
        )
        assertEquals(15, diffRes.firstChangedLine)
        assertTrue("ROW-15-CHANGED" in diffRes.diff)
        assertFalse("row-02" in diffRes.diff, "No-op cluster must not emit bogus hunk")

        // 4. RollingTailBuffer edge guards (maxLines=0, huge maxBytes without OOM)
        val zeroTail = RollingTailBuffer(maxLines = 0, maxBytes = 100)
        zeroTail.append("abc\ndef\n")
        assertEquals("", zeroTail.renderTail())
        val hugeBudgetTail = RollingTailBuffer(maxLines = 5, maxBytes = Int.MAX_VALUE)
        hugeBudgetTail.append("ok1\nok2\n")
        assertEquals("ok1\nok2", hugeBudgetTail.renderTail())

        // 5. SessionManager.list() disk index reflects single-session update cleanly
        val smDir = "/workspace/.sessions-idx"
        val smA = SessionManager.create("/workspace", smDir, fs)
        smA.appendMessage(UserMessage("initial prompt").toAgentMessage())
        smA.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("initial reply")),
                api = KnownApi.FAUX,
                provider = "openai",
                model = "gpt-5.4",
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        val list1 = SessionManager.list(smDir, fs)
        assertEquals(1, list1.size)
        assertEquals("initial prompt", list1.single().firstMessage)
        smA.appendSessionInfo("Renamed Session")
        val list2 = SessionManager.list(smDir, fs)
        assertEquals("Renamed Session", list2.single().name)

        // 6. All 3 themes (DARK/LIGHT/MINIMAL) x 4 widths (16/40/80/126): strict visibleWidth <= width + multi-line ANSI error
        val prevTheme = InteractiveTheme.current
        try {
            val smUi = SessionManager.inMemory("/workspace", fs)
            smUi.appendMessage(UserMessage("Inspect README.md and fix the build").toAgentMessage())
            val uiSession = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = smUi,
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )
            // Verify getSessionStats() updates live on appendUsage
            uiSession.sessionManager.appendUsage("compaction", "openai", "gpt-5.4", Usage(input = 11, output = 7, totalTokens = 18))
            assertEquals(18L, uiSession.getSessionStats().tokens.total)

            val multiErrBody = ToolRenderers.renderBody(
                toolName = "write",
                args = buildJsonObject { put("path", "x.kt"); put("content", "ignored") },
                outputText = "Error line 1\nError line 2\nError line 3",
                details = null,
                expanded = true,
                state = ToolBoxState.ERROR,
            )!!
            val errBodyLines = multiErrBody.split('\n')
            assertEquals(3, errBodyLines.size)
            assertTrue(errBodyLines.all { "\u001B[" in it }, "Every line of expanded multi-line error must carry ANSI styling: $errBodyLines")

            val welcome = dev.pik.coding.modes.interactive.WelcomeBannerComponent(session = uiSession)
            val userComp = dev.pik.coding.modes.interactive.UserMessageComponent("Short hi")
            val asstComp = AssistantMessageComponent(
                AssistantMessage(
                    content = listOf(TextContent("Here is a response with some details.")),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "very-long-model-identifier-for-narrow-width",
                    stopReason = StopReason.STOP,
                ),
            )
            val toolComp = dev.pik.coding.modes.interactive.ToolExecutionComponent(
                toolCallId = "tc-ui-1",
                toolName = "edit",
                args = buildJsonObject { put("path", "src/Main.kt") },
                expanded = true,
            ).apply {
                complete(
                    AgentToolResult(
                        content = listOf(TextContent("ok")),
                        details = buildJsonObject { put("diff", "@@ -1,2 +1,2 @@\n-old line\n+new line") },
                    ),
                    isError = false,
                    elapsedText = "42ms",
                )
            }
            val footer = dev.pik.coding.modes.interactive.FooterComponent(uiSession)
            val inspector = dev.pik.coding.modes.interactive.InspectorPanelComponent(
                session = uiSession,
                showThinkingProvider = { true },
                expandToolsProvider = { true },
                recentToolsProvider = { emptyList() },
            )

            for (theme in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)) {
                InteractiveTheme.applyTheme(theme)
                for (w in listOf(16, 40, 80, 126)) {
                    for (comp in listOf(welcome, userComp, asstComp, toolComp, footer, inspector)) {
                        val lines = comp.render(w)
                        for (line in lines) {
                            assertTrue(
                                visibleWidth(line) <= w,
                                "Overflow in ${comp::class.simpleName} theme=${theme.name} width=$w (got ${visibleWidth(line)}): '${stripAnsi(line)}'",
                            )
                        }
                    }
                }
            }
            uiSession.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
