package dev.pi.coding

import dev.pi.agent.AgentToolResult
import dev.pi.agent.toAgentMessage
import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.cli.resolveEffectiveTuiModeName
import dev.pi.coding.modes.interactive.AssistantMessageComponent
import dev.pi.coding.modes.interactive.BashExecutionComponent
import dev.pi.coding.modes.interactive.FooterComponent
import dev.pi.coding.modes.interactive.HeaderComponent
import dev.pi.coding.modes.interactive.InspectorPanelComponent
import dev.pi.coding.modes.interactive.InteractiveMode
import dev.pi.coding.modes.interactive.InteractiveModeOptions
import dev.pi.coding.modes.interactive.InteractiveTheme
import dev.pi.coding.modes.interactive.PiThemePalettes
import dev.pi.coding.modes.interactive.SystemNoticeComponent
import dev.pi.coding.modes.interactive.ToolExecutionComponent
import dev.pi.coding.modes.interactive.UserMessageComponent
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import dev.pi.tui.util.CURSOR_MARKER
import dev.pi.tui.util.FAKE_CURSOR_START
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class TuiRedesignTest {

    private fun demoModel(id: String = "gpt-5.4", provider: String = "openai"): Model = Model(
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
    fun p0LiveThemeSwitchInvalidatesAllComponentsWithZeroStaleDarkAnsiAndHighLightContrast() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val model = demoModel()
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = model,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )

            val user = UserMessageComponent("Check `inlineCode` and **bold**")
            val asst = AssistantMessageComponent(
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("Analyzing cache"),
                        TextContent("# Title\n\nUse `foo`:\n\n```kotlin\nval x = 1\n```"),
                    ),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.STOP,
                ),
                showThinking = true,
            )
            val tool = ToolExecutionComponent("t1", "edit", buildJsonObject { put("path", "App.kt") }).apply {
                complete(
                    AgentToolResult(
                        listOf(TextContent("ok")),
                        details = buildJsonObject { put("diff", "-val a = 1\n+val a = 2") },
                    ),
                    isError = false,
                )
            }
            val bash = BashExecutionComponent("echo hi", excludedFromContext = false).apply {
                setResult(ProcessResult("hi\n", exitCode = 0))
            }
            val notice = SystemNoticeComponent("Notice text", InteractiveTheme::accent)
            val header = HeaderComponent(session)
            val footer = FooterComponent(session)
            val inspector = InspectorPanelComponent(session, { true }, { false }, { emptyList() })

            val darkUser = user.render(80)
            val darkAsst = asst.render(80)
            val darkTool = tool.render(80)
            val darkBash = bash.render(80)
            val darkNotice = notice.render(80)
            val darkHeader = header.render(80)
            val darkFooter = footer.render(80)
            val darkInspector = inspector.render(34, 24)

            assertTrue(PiThemePalettes.DARK.bgSurface1 in darkUser.joinToString("\n"))
            assertTrue(PiThemePalettes.DARK.accentFg in darkNotice.joinToString("\n"))

            // Switch live to LIGHT theme WITHOUT calling manual invalidate() on any component
            InteractiveTheme.applyTheme(PiThemePalettes.LIGHT)

            val lightUser = user.render(80)
            val lightAsst = asst.render(80)
            val lightTool = tool.render(80)
            val lightBash = bash.render(80)
            val lightNotice = notice.render(80)
            val lightHeader = header.render(80)
            val lightFooter = footer.render(80)
            val lightInspector = inspector.render(34, 24)

            assertNotSame(darkUser, lightUser)
            assertNotSame(darkAsst, lightAsst)
            assertNotSame(darkTool, lightTool)
            assertNotSame(darkBash, lightBash)
            assertNotSame(darkNotice, lightNotice)
            assertNotSame(darkHeader, lightHeader)
            assertNotSame(darkFooter, lightFooter)
            assertNotSame(darkInspector, lightInspector)

            val lightAll = (lightUser + lightAsst + lightTool + lightBash + lightNotice + lightHeader + lightFooter + lightInspector)
                .joinToString("\n")
            assertFalse(PiThemePalettes.DARK.bgSurface1 in lightAll, "Stale DARK bgSurface1 leaked into LIGHT theme")
            assertFalse(PiThemePalettes.DARK.bgSurface2 in lightAll, "Stale DARK bgSurface2 leaked into LIGHT theme")
            assertFalse(PiThemePalettes.DARK.accentFg in lightAll, "Stale DARK accentFg leaked into LIGHT theme")
            assertFalse("\u001B[38;5;250m" in lightAll, "Low-contrast fg256(250) code color must not appear in LIGHT theme")
            assertFalse("\u001B[38;5;220m" in InteractiveTheme.thinkingBorder(ThinkingLevel.MAX)("─"), "Bright yellow fg256(220) must not appear in LIGHT theme")
            assertTrue(PiThemePalettes.LIGHT.accentFg in lightAll)
            assertTrue(PiThemePalettes.LIGHT.bgSurface1 in lightUser.joinToString("\n"))
            assertTrue(PiThemePalettes.LIGHT.codeInlineFg in lightAsst.joinToString("\n"))
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun directionCSplitWorkspaceInspectorCommandPaletteFuzzyModalsAndReloadWork() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val primaryModel = demoModel("gpt-5.4", "openai")
            val faux = FauxProvider(scope = this) { m, _, _ ->
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("Thinking step 1\nThinking step 2"),
                        TextContent("Here is code:\n\n```kotlin\nval answer = 42\n```\n\n" + (1..30).joinToString("\n") { "- Reply line $it" }),
                    ),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
                    usage = Usage(input = 1000, output = 400, totalTokens = 1400),
                    stopReason = StopReason.STOP,
                )
            }
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = primaryModel,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    fs = fs,
                ),
            )
            // Register extra distinctive models to test fuzzy filtering
            session.modelRegistry.register(demoModel("custom-sonnet-ultra", "anthropic"))
            session.modelRegistry.register(demoModel("gemini-2.5-pro", "google"))

            val terminal = VirtualTerminal(columns = 126, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // 1. P0 #3a: Focused empty editor shows placeholder AND wide fullscreen renders Direction C Inspector split
            var screen = terminal.plainScreenText()
            assertTrue("Ask Pi anything" in screen, "Focused empty editor must display placeholder:\n$screen")
            assertTrue(mode.isSplitActive(126))
            assertTrue("Inspector" in screen && "SESSION" in screen && "CONTEXT" in screen, "Wide fullscreen must render Inspector:\n$screen")
            assertTrue(terminal.getRenderedLines().all { visibleWidth(it) <= 126 })

            // 2. Ctrl+B toggles Inspector rail off & back on (only when editor is empty)
            terminal.sendInput("\u0002") // Ctrl+B
            advanceUntilIdle()
            assertFalse(mode.isInspectorVisible())
            assertFalse("SESSION" in terminal.plainScreenText())
            terminal.sendInput("\u0002") // Ctrl+B back on
            advanceUntilIdle()
            assertTrue(mode.isInspectorVisible())
            assertTrue("SESSION" in terminal.plainScreenText())

            // 3. Emacs Ctrl+B / Ctrl+K preserved when editor has text (does NOT toggle inspector or open palette)
            terminal.sendText("abc")
            terminal.sendInput("\u0002") // cursor left -> before 'c'
            terminal.sendInput("\u000B") // Ctrl+K -> kill to line end ('c')
            advanceUntilIdle()
            assertEquals("ab", mode.editor.getText())
            assertTrue(mode.isInspectorVisible())
            assertFalse("Command Palette" in terminal.plainScreenText())
            mode.editor.clear()

            // 4. Ctrl+K on empty editor opens unified Command Palette; Tab cycles category; fuzzy typing executes
            terminal.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            screen = terminal.plainScreenText()
            assertTrue("Command Palette" in screen, "Ctrl+K must open Command Palette:\n$screen")
            terminal.sendInput("\t") // filter -> MODEL
            terminal.sendText("gemini-2.5")
            advanceUntilIdle()
            assertTrue("google/gemini-2.5-pro" in terminal.plainScreenText())
            terminal.sendInput("\r") // confirm switch
            advanceUntilIdle()
            assertEquals("gemini-2.5-pro", session.model.id)
            assertFalse("Command Palette" in terminal.plainScreenText())

            // 5. /model opens FilterableSelectModal; typing filters immediately; Esc clears filter then closes
            terminal.sendText("/model\r")
            advanceUntilIdle()
            assertTrue("Select Model" in terminal.plainScreenText())
            terminal.sendText("nomatchxyz")
            advanceUntilIdle()
            assertTrue("(0/" in terminal.plainScreenText())
            terminal.sendInput("\u001B") // first Esc clears filter query without closing modal
            advanceUntilIdle()
            assertTrue("Select Model" in terminal.plainScreenText())
            terminal.sendText("ultra")
            advanceUntilIdle()
            assertTrue("anthropic/custom-sonnet-ultra" in terminal.plainScreenText())
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals("custom-sonnet-ultra", session.model.id)

            // 6. Send prompt -> long reply -> PageUp triggers detached scroll indicator, Ctrl+End clears it
            terminal.sendText("Explain scroll history\r")
            advanceUntilIdle()
            terminal.sendInput("\u001B[5~") // PageUp
            advanceUntilIdle()
            assertTrue("Ctrl+End" in terminal.plainScreenText(), "Scrolled-up viewport must display scroll-detached indicator:\n${terminal.plainScreenText()}")
            terminal.sendInput("\u001B[1;5F") // Ctrl+End
            advanceUntilIdle()
            assertFalse("lines below" in terminal.plainScreenText())

            // 7. Responsive width + theme matrix check (44x14, 80x24, 126x32 x DARK/LIGHT/MINIMAL)
            for (palette in listOf(PiThemePalettes.DARK, PiThemePalettes.LIGHT, PiThemePalettes.MINIMAL)) {
                InteractiveTheme.applyTheme(palette)
                for ((cols, rows) in listOf(44 to 14, 80 to 24, 126 to 32)) {
                    terminal.resize(cols, rows)
                    mode.tui.renderNow(force = true)
                    val rawLines = terminal.getRenderedLines()
                    assertTrue(
                        rawLines.all { visibleWidth(it) <= cols },
                        "Width overflow in ${palette.name} at ${cols}x$rows",
                    )
                    assertTrue(
                        rawLines.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it },
                        "Leaked internal cursor marker in ${palette.name} at ${cols}x$rows",
                    )
                    if (cols < InteractiveMode.SPLIT_MIN_WIDTH) {
                        assertFalse(mode.isSplitActive(cols))
                    } else {
                        assertTrue(mode.isSplitActive(cols))
                        assertTrue("Inspector" in terminal.plainScreenText())
                    }
                }
            }

            // 8. P0 #3b: /reload refreshes editor keybindings live
            fs.writeText("/agent/keybindings.json", """{"tui.editor.submit":["ctrl+enter"]}""")
            terminal.resize(100, 28)
            terminal.sendText("/reload\r")
            advanceUntilIdle()
            assertTrue("Reloaded resources:" in terminal.plainScreenText())
            mode.editor.setText("not-submitted-by-plain-enter")
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals("not-submitted-by-plain-enter", mode.editor.getText(), "Reloaded keybindings must take effect in Editor")

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tuiModeDefaultsToFullscreenAndSwitchesViaSettingsAndCommandPalette() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            // 1. CLI keeps only original flags (no --no-fullscreen / --inline crowding external options)
            assertEquals("fullscreen", resolveEffectiveTuiModeName(parseCliArgs(emptyList()), settingsTuiMode = "fullscreen"))
            assertEquals("regular", resolveEffectiveTuiModeName(parseCliArgs(emptyList()), settingsTuiMode = "regular"))
            assertEquals("fullscreen", resolveEffectiveTuiModeName(parseCliArgs(listOf("--fullscreen")), settingsTuiMode = "regular"))
            assertTrue(parseCliArgs(listOf("--no-fullscreen")).errors.isNotEmpty())
            assertTrue(parseCliArgs(listOf("--inline")).errors.isNotEmpty())

            val fs = InMemoryFileSystem("/workspace")
            val settingsMgr = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals("fullscreen", settingsMgr.getTuiMode(), "Default settings must use fullscreen tuiMode")
            assertTrue(settingsMgr.getShowInspector(), "Default settings must enable inspector")

            val model = demoModel("gpt-5.4", "openai")
            val faux = FauxProvider(scope = this) { m, _, _ ->
                AssistantMessage(
                    content = listOf(TextContent("Persisted reply across mode switch.")),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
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
                    settingsManager = settingsMgr,
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    fs = fs,
                ),
            )

            // 2. Default InteractiveModeOptions launches in TuiMode.FULLSCREEN with Direction C split rail
            val terminal = VirtualTerminal(columns = 126, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(connectMcpOnStart = false),
                parentScope = this,
            )
            assertEquals(TuiMode.FULLSCREEN, mode.currentTuiMode)
            val uiJob = async { mode.run() }
            advanceUntilIdle()
            assertTrue(mode.isSplitActive(126))
            assertTrue("Inspector" in terminal.plainScreenText())

            // Seed a real turn so we prove live mode switching preserves transcript content
            terminal.sendText("Keep my history\r")
            advanceUntilIdle()
            assertTrue("Persisted reply across mode switch." in terminal.plainScreenText())

            // 3. /settings -> TUI mode toggles live to regular (exits alt-screen, persists tuiMode in settings.json, keeps transcript)
            terminal.clearWrites()
            terminal.sendText("/settings\r")
            advanceUntilIdle()
            assertTrue("TUI mode" in terminal.plainScreenText())
            terminal.sendInput("\u001B[B") // Theme -> TUI mode
            terminal.sendInput("\r")       // fullscreen -> regular
            advanceUntilIdle()
            assertEquals(TuiMode.REGULAR, mode.currentTuiMode)
            assertEquals("regular", settingsMgr.getTuiMode())
            assertTrue(terminal.writes.any { "\u001B[?1049l" in it }, "Switching to regular must exit alt-screen")
            terminal.sendInput("\u001B") // close settings
            advanceUntilIdle()
            assertTrue("Persisted reply across mode switch." in terminal.plainScreenText())
            assertFalse("Inspector" in terminal.plainScreenText())

            // Reloading settings from disk reflects persisted tuiMode = "regular"
            val reloaded = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals("regular", reloaded.getTuiMode())

            // 4. Ctrl+K Command Palette switches live back to fullscreen and persists tuiMode = "fullscreen"
            terminal.clearWrites()
            terminal.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            terminal.sendText("tuiMode")
            advanceUntilIdle()
            assertTrue("TUI Mode: Switch to Fullscreen" in terminal.plainScreenText())
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals(TuiMode.FULLSCREEN, mode.currentTuiMode)
            assertEquals("fullscreen", settingsMgr.getTuiMode())
            assertTrue(terminal.writes.any { "\u001B[?1049h" in it }, "Switching back to fullscreen must re-enter alt-screen")
            assertTrue("Inspector" in terminal.plainScreenText())
            assertTrue("Persisted reply across mode switch." in terminal.plainScreenText())

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
