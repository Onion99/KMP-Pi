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
import dev.pi.coding.modes.interactive.ModelSelectorItem
import dev.pi.coding.modes.interactive.ModelSelectorModal
import dev.pi.coding.modes.interactive.ModelSelectorScope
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
            terminal.sendText("sonnet-ultra")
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

    @Test
    fun modelSelectorModalEffortSliderAlignmentPreservesDesiredEffortAndScope() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            val gpt6 = Model(
                id = "gpt-6.2-sol",
                name = "GPT-6.2 Sol",
                api = KnownApi.OPENAI_RESPONSES,
                provider = "openai",
                baseUrl = "https://api.openai.com/v1",
                reasoning = true,
                contextWindow = 272_000,
                maxTokens = 128_000,
            )
            val gpt41 = Model(
                id = "gpt-4.1",
                name = "GPT-4.1",
                api = KnownApi.OPENAI_RESPONSES,
                provider = "openai",
                baseUrl = "https://api.openai.com/v1",
                reasoning = false,
                contextWindow = 1_047_576,
                maxTokens = 32_768,
            )
            val opus46 = Model(
                id = "claude-opus-4-6",
                name = "Claude Opus 4.6",
                api = KnownApi.ANTHROPIC_MESSAGES,
                provider = "anthropic",
                baseUrl = "https://api.anthropic.com",
                reasoning = true,
                contextWindow = 200_000,
                maxTokens = 64_000,
            )
            val gemini = Model(
                id = "gemini-2.5-pro",
                name = "Gemini 2.5 Pro",
                api = KnownApi.GOOGLE_GENERATIVE_AI,
                provider = "google",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                reasoning = true,
                contextWindow = 1_048_576,
                maxTokens = 65_536,
            )

            var applied: Pair<Model, ThinkingLevel>? = null
            var savedDefault: Pair<Model, ThinkingLevel>? = null
            val modal = ModelSelectorModal(
                items = listOf(
                    ModelSelectorItem(gpt41, isCurrent = false, isDefault = false, isAvailable = false),
                    ModelSelectorItem(gemini, isCurrent = false, isDefault = false, isAvailable = true),
                    ModelSelectorItem(opus46, isCurrent = false, isDefault = true, isAvailable = false),
                    ModelSelectorItem(gpt6, isCurrent = true, isDefault = false, isAvailable = true),
                ),
                initialEffort = ThinkingLevel.XHIGH,
                onApply = { m, lvl -> applied = m to lvl },
                onSaveDefault = { m, lvl -> savedDefault = m to lvl },
                onCancel = {},
            )

            // 1. Sort priority: current -> default -> ready -> unauthenticated, pre-selecting current model
            assertEquals("gpt-6.2-sol", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.XHIGH, modal.getEffectiveEffort())

            // 2. Track alignment: active ring '◎' aligns vertically above the active label
            val rendered76 = modal.render(76)
            assertTrue(rendered76.all { visibleWidth(it) <= 76 })
            val plain76 = rendered76.map(::stripAnsi)
            val trackIdx = plain76.indexOfFirst { "Effort" in it && "◎" in it }
            assertTrue(trackIdx >= 0 && trackIdx + 1 < plain76.size, "Effort slider track & labels must render:\n${plain76.joinToString("\n")}")
            val ringCol = plain76[trackIdx].indexOf('◎')
            val labelLine = plain76[trackIdx + 1]
            val xhighStart = labelLine.indexOf("xhigh")
            assertTrue(xhighStart >= 0, "Full label 'xhigh' expected at width 76:\n$labelLine")
            assertTrue(ringCol in xhighStart..(xhighStart + "xhigh".length - 1), "Ring col $ringCol must sit over 'xhigh' [$xhighStart..${xhighStart + 4}]")

            // 3. Stepping ↓ across 6-stop (opus-4-6), 5-stop (gemini), and 1-stop (gpt-4.1) preserves desiredEffort = XHIGH
            val reasoningHeight = modal.render(70).size
            modal.handleInput("\u001B[B") // -> opus46 (default)
            assertEquals("claude-opus-4-6", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.MAX, modal.getEffectiveEffort())
            modal.handleInput("\u001B[B") // -> gemini (ready)
            assertEquals("gemini-2.5-pro", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.HIGH, modal.getEffectiveEffort())
            modal.handleInput("\u001B[B") // -> gpt41 (non-reasoning)
            assertEquals("gpt-4.1", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.OFF, modal.getEffectiveEffort())
            assertEquals(ThinkingLevel.XHIGH, modal.getDesiredEffort())
            val nonReasoningRender = modal.render(70)
            assertEquals(reasoningHeight, nonReasoningRender.size, "Effort section height must stay stable across reasoning/non-reasoning models")
            assertTrue("Not supported" in stripAnsi(nonReasoningRender.joinToString("\n")))

            // Pressing ←/→ on a non-reasoning model must not wipe desiredEffort
            modal.handleInput("\u001B[D")
            modal.handleInput("\u001B[C")
            assertEquals(ThinkingLevel.XHIGH, modal.getDesiredEffort())

            // Returning to gpt6 restores XHIGH cleanly
            modal.handleInput("\u001B[B") // wrap back to gpt6
            assertEquals("gpt-6.2-sol", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.XHIGH, modal.getEffectiveEffort())

            // 4. ←/→ stepping, boundary clamping, rapid sweep, and reversal
            modal.handleInput("\u001B[C") // XHIGH -> MAX
            assertEquals(ThinkingLevel.MAX, modal.getEffectiveEffort())
            modal.handleInput("\u001B[C") // boundary clamp at MAX (no wrap)
            assertEquals(ThinkingLevel.MAX, modal.getEffectiveEffort())
            repeat(8) { modal.handleInput("\u001B[D") } // sweep all the way to OFF and clamp
            assertEquals(ThinkingLevel.OFF, modal.getEffectiveEffort())
            modal.handleInput("\u001B[C") // OFF -> MINIMAL
            modal.handleInput("\u001B[C") // MINIMAL -> LOW
            modal.handleInput("\u001B[C") // LOW -> MEDIUM
            modal.handleInput("\u001B[D") // reversal -> LOW
            assertEquals(ThinkingLevel.LOW, modal.getEffectiveEffort())

            // 5. Tab toggles All <-> Ready scope (keeps only authenticated models)
            assertEquals(ModelSelectorScope.ALL, modal.getScope())
            assertEquals(4, modal.getFilteredCount())
            modal.handleInput("\t")
            assertEquals(ModelSelectorScope.READY, modal.getScope())
            assertEquals(2, modal.getFilteredCount())
            assertEquals("gpt-6.2-sol", modal.getSelectedItem()?.model?.id)
            modal.handleInput("\t")
            assertEquals(ModelSelectorScope.ALL, modal.getScope())

            // 6. Ctrl+S saves default, Enter applies
            modal.handleInput("\u0013") // Ctrl+S
            assertEquals(gpt6 to ThinkingLevel.LOW, savedDefault)
            modal.handleInput("\r")
            assertEquals(gpt6 to ThinkingLevel.LOW, applied)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModelSelectorEffortPersistenceShiftTabIsolationAndThemeMatrix() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/agent/settings.json", """{"customUserFlag":"preserve-me"}""")
            val settingsMgr = SettingsManager.load("/workspace", "/agent", fs)

            val initialModel = Model(
                id = "gpt-6.2-sol",
                name = "GPT-6.2 Sol",
                api = KnownApi.OPENAI_RESPONSES,
                provider = "openai",
                baseUrl = "https://api.openai.com/v1",
                reasoning = true,
                contextWindow = 272_000,
                maxTokens = 128_000,
            )
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = initialModel,
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = settingsMgr,
                    fs = fs,
                ),
            )
            session.modelRegistry.setApiKey("openai", "sk-test-openai")
            session.modelRegistry.setApiKey("anthropic", "sk-test-anthropic")

            val terminal = VirtualTerminal(columns = 100, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // 1. Open /model -> current model pre-selected, Effort slider visible
            terminal.sendText("/model\r")
            advanceUntilIdle()
            var screen = terminal.plainScreenText()
            assertTrue("Select Model" in screen)
            assertTrue("Effort" in screen && "◎" in screen, "Model modal must show inline Effort slider:\n$screen")
            assertTrue("openai/gpt-6.2-sol" in screen && "(current)" in screen)

            // 2. P0-1 regression check: Shift+Tab inside modal cycles modal Effort only; Esc cancels without mutating session
            terminal.sendInput("\u001B[Z") // Shift+Tab: MEDIUM -> HIGH in modal preview
            advanceUntilIdle()
            assertEquals(ThinkingLevel.MEDIUM, session.thinkingLevel, "Shift+Tab inside modal must NOT mutate background session")
            terminal.sendInput("\u001B") // Esc closes modal
            advanceUntilIdle()
            assertEquals(ThinkingLevel.MEDIUM, session.thinkingLevel)
            assertEquals("gpt-6.2-sol", session.model.id)

            // 3. Re-open /model, filter to claude-opus-4-6, adjust Effort with → to HIGH, Enter applies both atomically
            terminal.sendText("/model\r")
            advanceUntilIdle()
            terminal.sendText("opus-4-6")
            advanceUntilIdle()
            assertTrue("anthropic/claude-opus-4-6" in terminal.plainScreenText())
            terminal.sendInput("\u001B[C") // MEDIUM -> HIGH
            advanceUntilIdle()
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals("anthropic", session.model.provider)
            assertEquals("claude-opus-4-6", session.model.id)
            assertEquals(ThinkingLevel.HIGH, session.thinkingLevel)

            // 4. Re-open /model, switch Effort to MAX, press Ctrl+S -> persists to settings.json & preserves custom keys
            terminal.sendText("/model\r")
            advanceUntilIdle()
            terminal.sendInput("\u001B[C") // HIGH -> MAX
            advanceUntilIdle()
            terminal.sendInput("\u0013") // Ctrl+S
            advanceUntilIdle()
            assertEquals(ThinkingLevel.MAX, session.thinkingLevel)
            assertEquals("anthropic", settingsMgr.getDefaultProvider())
            assertEquals("claude-opus-4-6", settingsMgr.getDefaultModel())
            assertEquals(ThinkingLevel.MAX, settingsMgr.getDefaultThinkingLevel())

            val rawSaved = fs.readText("/agent/settings.json")
            assertTrue("preserve-me" in rawSaved, "saveGlobal must preserve existing unknown user settings keys")
            val reloadedSettings = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals("anthropic", reloadedSettings.getDefaultProvider())
            assertEquals("claude-opus-4-6", reloadedSettings.getDefaultModel())
            assertEquals(ThinkingLevel.MAX, reloadedSettings.getDefaultThinkingLevel())

            // 5. Re-open /model -> saved default badge appears & responsive width + theme matrix passes with modal open
            terminal.sendText("/model\r")
            advanceUntilIdle()
            assertTrue("· default" in terminal.plainScreenText(), "Saved default model must display '· default' badge")

            for (palette in listOf(PiThemePalettes.DARK, PiThemePalettes.LIGHT, PiThemePalettes.MINIMAL)) {
                InteractiveTheme.applyTheme(palette)
                for ((cols, rows) in listOf(44 to 14, 80 to 24, 126 to 32)) {
                    terminal.resize(cols, rows)
                    mode.tui.renderNow(force = true)
                    val lines = terminal.getRenderedLines()
                    assertTrue(
                        lines.all { visibleWidth(it) <= cols },
                        "ModelSelectorModal width overflow in ${palette.name} at ${cols}x$rows",
                    )
                    assertTrue(
                        lines.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it },
                        "Leaked cursor marker in ${palette.name} at ${cols}x$rows",
                    )
                    val plain = terminal.plainScreenText()
                    assertTrue(
                        "Effort" in plain,
                        "Effort slider must stay visible in ${palette.name} at ${cols}x$rows:\n$plain",
                    )
                    if (palette === PiThemePalettes.LIGHT) {
                        val joined = lines.joinToString("\n")
                        assertFalse(PiThemePalettes.DARK.bgSurface2 in joined, "Stale DARK bgSurface2 in LIGHT modal")
                        assertFalse(PiThemePalettes.DARK.bgSelected in joined, "Stale DARK bgSelected in LIGHT modal")
                    }
                }
            }

            terminal.sendInput("\u001B") // close modal
            advanceUntilIdle()
            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
