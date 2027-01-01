package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.cli.resolveEffectiveTuiModeName
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.BashExecutionComponent
import dev.pik.coding.modes.interactive.FooterComponent
import dev.pik.coding.modes.interactive.HeaderComponent
import dev.pik.coding.modes.interactive.InspectorPanelComponent
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.ModelSelectorScope
import dev.pik.coding.modes.interactive.PikCornerStyle
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.PikTuiStyle
import dev.pik.coding.modes.interactive.SystemNoticeComponent
import dev.pik.coding.modes.interactive.ThemeLoader
import dev.pik.coding.modes.interactive.ToolExecutionComponent
import dev.pik.coding.modes.interactive.UserMessageComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.pow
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
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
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

            assertTrue(PikThemePalettes.DARK.bgSurface1 in darkUser.joinToString("\n"))
            assertTrue(PikThemePalettes.DARK.accentFg in darkNotice.joinToString("\n"))

            // Switch live to LIGHT theme WITHOUT calling manual invalidate() on any component
            InteractiveTheme.applyTheme(PikThemePalettes.LIGHT)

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
            assertFalse(PikThemePalettes.DARK.bgSurface1 in lightAll, "Stale DARK bgSurface1 leaked into LIGHT theme")
            assertFalse(PikThemePalettes.DARK.bgSurface2 in lightAll, "Stale DARK bgSurface2 leaked into LIGHT theme")
            assertFalse(PikThemePalettes.DARK.accentFg in lightAll, "Stale DARK accentFg leaked into LIGHT theme")
            assertFalse("\u001B[38;5;250m" in lightAll, "Low-contrast fg256(250) code color must not appear in LIGHT theme")
            assertFalse("\u001B[38;5;220m" in InteractiveTheme.thinkingBorder(ThinkingLevel.MAX)("─"), "Bright yellow fg256(220) must not appear in LIGHT theme")
            assertTrue(PikThemePalettes.LIGHT.accentFg in lightAll)
            assertTrue(PikThemePalettes.LIGHT.bgSurface1 in lightUser.joinToString("\n"))
            assertTrue(PikThemePalettes.LIGHT.codeInlineFg in lightAsst.joinToString("\n"))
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
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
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
            for (palette in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)) {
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
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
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
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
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
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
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

            // 3. Re-open /model, filter to claude-opus-5-6, adjust Effort with → to HIGH, Enter applies both atomically
            terminal.sendText("/model\r")
            advanceUntilIdle()
            terminal.sendText("opus-5-6")
            advanceUntilIdle()
            assertTrue("anthropic/claude-opus-5-6" in terminal.plainScreenText())
            terminal.sendInput("\u001B[C") // MEDIUM -> HIGH
            advanceUntilIdle()
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals("anthropic", session.model.provider)
            assertEquals("claude-opus-5-6", session.model.id)
            assertEquals(ThinkingLevel.HIGH, session.thinkingLevel)

            // 4. Re-open /model, switch Effort to MAX (HIGH -> XHIGH -> MAX), press Ctrl+S -> persists to settings.json & preserves custom keys
            terminal.sendText("/model\r")
            advanceUntilIdle()
            terminal.sendInput("\u001B[C") // HIGH -> XHIGH
            advanceUntilIdle()
            terminal.sendInput("\u001B[C") // XHIGH -> MAX
            advanceUntilIdle()
            terminal.sendInput("\u0013") // Ctrl+S
            advanceUntilIdle()
            assertEquals(ThinkingLevel.MAX, session.thinkingLevel)
            assertEquals("anthropic", settingsMgr.getDefaultProvider())
            assertEquals("claude-opus-5-6", settingsMgr.getDefaultModel())
            assertEquals(ThinkingLevel.MAX, settingsMgr.getDefaultThinkingLevel())

            val rawSaved = fs.readText("/agent/settings.json")
            assertTrue("preserve-me" in rawSaved, "saveGlobal must preserve existing unknown user settings keys")
            val reloadedSettings = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals("anthropic", reloadedSettings.getDefaultProvider())
            assertEquals("claude-opus-5-6", reloadedSettings.getDefaultModel())
            assertEquals(ThinkingLevel.MAX, reloadedSettings.getDefaultThinkingLevel())

            // 5. Re-open /model -> saved default badge appears & responsive width + theme matrix passes with modal open
            terminal.sendText("/model\r")
            advanceUntilIdle()
            assertTrue("· default" in terminal.plainScreenText(), "Saved default model must display '· default' badge")

            for (palette in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)) {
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
                    if (palette === PikThemePalettes.LIGHT) {
                        val joined = lines.joinToString("\n")
                        assertFalse(PikThemePalettes.DARK.bgSurface2 in joined, "Stale DARK bgSurface2 in LIGHT modal")
                        assertFalse(PikThemePalettes.DARK.bgSelected in joined, "Stale DARK bgSelected in LIGHT modal")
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun grisV2ThemesExposeAllThreeDirectionsWithZeroDecorativeSymbolsAndMonolithDrawer() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            val fs = InMemoryFileSystem("/workspace")
            val available = ThemeLoader.listAvailableNames("/agent", fs)
            assertTrue("dark" in available && "light" in available && "minimal" in available)
            assertTrue("classic-boxed" in available, "Classic rounded-box preset must be selectable: $available")
            assertTrue("gris-nocturne" in available, "Direction A preset must be selectable: $available")
            assertTrue("gris-watercolor" in available, "Direction B preset must be selectable: $available")
            assertTrue("gris-monolith" in available, "Direction C preset must be selectable: $available")

            assertEquals(PikTuiStyle.HAIRLINE, PikThemePalettes.DARK.style)
            assertEquals(PikTuiStyle.HAIRLINE, PikThemePalettes.LIGHT.style)
            assertEquals(PikTuiStyle.HAIRLINE, PikThemePalettes.MINIMAL.style)
            assertEquals(PikTuiStyle.CLASSIC_BOXED, PikThemePalettes.CLASSIC_BOXED.style)
            assertEquals(PikTuiStyle.HAIRLINE, PikThemePalettes.GRIS_NOCTURNE.style)
            assertEquals(PikTuiStyle.WATERCOLOR, PikThemePalettes.GRIS_WATERCOLOR.style)
            assertEquals(PikTuiStyle.MONOLITH, PikThemePalettes.GRIS_MONOLITH.style)

            // Built-in dark/light use Direction A Neva palettes (distinct from Gris A/B/C);
            // classic-boxed stays decoupled on the original GitHub Dark rounded palette.
            assertFalse(PikThemePalettes.DARK.isGrisPalette)
            assertFalse(PikThemePalettes.LIGHT.isGrisPalette)
            assertFalse(PikThemePalettes.MINIMAL.isGrisPalette)
            assertFalse(PikThemePalettes.CLASSIC_BOXED.isGrisPalette)
            assertTrue(PikThemePalettes.DARK.isNevaPalette)
            assertTrue(PikThemePalettes.LIGHT.isNevaPalette)
            assertFalse(PikThemePalettes.MINIMAL.isNevaPalette)
            assertFalse(PikThemePalettes.CLASSIC_BOXED.isNevaPalette)
            assertTrue(PikThemePalettes.GRIS_NOCTURNE.isGrisPalette)
            assertTrue(PikThemePalettes.GRIS_WATERCOLOR.isGrisPalette)
            assertTrue(PikThemePalettes.GRIS_MONOLITH.isGrisPalette)
            assertEquals(dev.pik.tui.util.AnsiColors.fgHex("#E86A58"), PikThemePalettes.DARK.accentFg)
            assertEquals(dev.pik.tui.util.AnsiColors.fgHex("#B63729"), PikThemePalettes.LIGHT.accentFg)
            assertEquals(dev.pik.tui.util.AnsiColors.fgHex("#58A6FF"), PikThemePalettes.CLASSIC_BOXED.accentFg)
            assertTrue(PikThemePalettes.DARK.bgCanvas.isNotEmpty(), "Neva DARK must paint explicit bgCanvas")
            assertTrue(PikThemePalettes.LIGHT.bgCanvas.isNotEmpty(), "Neva LIGHT must paint explicit bgCanvas")
            assertFalse(PikThemePalettes.DARK.accentFg == PikThemePalettes.DARK.errorFg, "Neva DARK Alba focus must decouple from error")
            assertFalse(PikThemePalettes.LIGHT.accentFg == PikThemePalettes.LIGHT.errorFg, "Neva LIGHT Alba focus must decouple from error")
            assertFalse(PikThemePalettes.DARK.accentFg == PikThemePalettes.GRIS_NOCTURNE.accentFg)
            assertFalse(PikThemePalettes.LIGHT.accentFg == PikThemePalettes.GRIS_WATERCOLOR.accentFg)

            val model = demoModel("claude-sonnet-4-5", "anthropic")
            val faux = FauxProvider(scope = this) { m, _, _ ->
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("Checking orthogonal border geometry."),
                        TextContent("Updated theme tokens:\n\n- Pure horizontal hairlines\n\n```kotlin\nval accent = \"#DE7E91\"\n```"),
                    ),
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
                    thinkingLevel = ThinkingLevel.HIGH,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    fs = fs,
                ),
            )
            val vt = VirtualTerminal(columns = 128, rows = 32)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // Classic DARK welcome banner uses clean thinking label (no duplicate "high (high)" or Gris chapter tag)
            val welcomeScreen = vt.plainScreenText()
            assertTrue("thinking: high" in welcomeScreen, "Classic dark welcome banner should show clean thinking label:\n$welcomeScreen")
            assertFalse("high (high)" in welcomeScreen, "Duplicate thinking label leaked:\n$welcomeScreen")

            // Verify /theme picker lists classic-boxed + all A/B/C style options
            vt.sendText("/theme\r")
            advanceUntilIdle()
            val pickerScreen = vt.plainScreenText()
            assertTrue(
                "classic-boxed" in pickerScreen &&
                    "gris-nocturne" in pickerScreen &&
                    "gris-watercolor" in pickerScreen &&
                    "gris-monolith" in pickerScreen,
                "Theme picker must expose classic-boxed + A/B/C presets:\n$pickerScreen",
            )
            vt.sendInput("\u001B") // close picker
            advanceUntilIdle()

            // Seed a real conversation turn
            vt.sendText("Refactor theme tokens\r")
            advanceUntilIdle()

            // Verify all 6 built-in themes render cleanly at 44x14, 80x24, 128x32 with first-class rounded corners and zero ugly ornamental glyphs
            val bannedOrnaments = listOf("◆", "◇", "◈", "✧", "✦", "◦", "▎", "┆")
            for (themeName in listOf("dark", "light", "minimal", "gris-nocturne", "gris-watercolor", "gris-monolith")) {
                vt.sendText("/theme $themeName\r")
                advanceUntilIdle()
                assertEquals(themeName, InteractiveTheme.current.name)
                assertEquals(PikCornerStyle.OPEN_ARC, InteractiveTheme.current.cornerStyle)
                for ((cols, rows) in listOf(44 to 14, 80 to 24, 128 to 32)) {
                    vt.resize(cols, rows)
                    mode.tui.renderNow(force = true)
                    val rendered = vt.getRenderedLines()
                    assertTrue(rendered.all { visibleWidth(it) <= cols }, "Overflow in $themeName at ${cols}x$rows")
                    assertTrue(rendered.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it }, "Leaked cursor marker in $themeName at ${cols}x$rows")
                    val plain = vt.plainScreenText()
                    assertTrue("╭" in plain && "╰" in plain, "Rounded corner arcs expected in $themeName at ${cols}x$rows:\n$plain")
                    for (sym in bannedOrnaments) {
                        assertFalse(sym in plain, "Banned ornamental glyph '$sym' appeared in $themeName at ${cols}x$rows:\n$plain")
                    }
                }
            }

            // Verify classic-boxed restores original rounded-box borders & user rail cleanly across viewport sizes
            vt.sendText("/theme classic-boxed\r")
            advanceUntilIdle()
            assertEquals("classic-boxed", InteractiveTheme.current.name)
            for ((cols, rows) in listOf(44 to 14, 80 to 24, 128 to 32)) {
                vt.resize(cols, rows)
                mode.tui.renderNow(force = true)
                val rendered = vt.getRenderedLines()
                assertTrue(rendered.all { visibleWidth(it) <= cols }, "Overflow in classic-boxed at ${cols}x$rows")
                assertTrue(rendered.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it }, "Leaked cursor marker in classic-boxed at ${cols}x$rows")
            }
            val boxedPlain = vt.plainScreenText()
            assertTrue("╭" in boxedPlain && "╰" in boxedPlain, "classic-boxed must render rounded borders:\n$boxedPlain")
            assertTrue("▎" in boxedPlain, "classic-boxed must render classic thick user rail:\n$boxedPlain")

            // Direction C (gris-monolith) at 128x32: centered layout hides permanent split, Ctrl+B toggles floating Inspector drawer
            vt.sendText("/theme gris-monolith\r")
            advanceUntilIdle()
            vt.resize(128, 32)
            mode.tui.renderNow(force = true)
            assertTrue(mode.isMonolithActive(128))
            assertFalse(mode.isSplitActive(128))
            assertFalse("Inspector" in vt.plainScreenText(), "Monolith default view must keep permanent sidebar hidden")

            vt.sendInput("\u0002") // Ctrl+B opens Monolith Inspector drawer
            advanceUntilIdle()
            assertTrue(mode.isInspectorVisible())
            assertTrue("Inspector" in vt.plainScreenText(), "Ctrl+B must open Inspector drawer in Monolith mode")

            vt.sendInput("\u0002") // Ctrl+B closes Monolith Inspector drawer
            advanceUntilIdle()
            assertFalse(mode.isInspectorVisible())
            assertFalse("Inspector" in vt.plainScreenText(), "Second Ctrl+B must close Inspector drawer")

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun allBuiltInTrueColorThemesMeetContrastAndElevationInvariants() {
        fun parseAnsiRgb(sgr: String): Triple<Int, Int, Int>? {
            val idx = sgr.indexOf(";2;")
            if (idx < 0) return null
            val end = sgr.indexOf('m', idx)
            if (end < 0) return null
            val parts = sgr.substring(idx + 3, end).split(';')
            if (parts.size != 3) return null
            val r = parts[0].toIntOrNull() ?: return null
            val g = parts[1].toIntOrNull() ?: return null
            val b = parts[2].toIntOrNull() ?: return null
            return Triple(r, g, b)
        }

        fun relativeLuminance(rgb: Triple<Int, Int, Int>): Double {
            fun chan(v: Int): Double {
                val c = v / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * chan(rgb.first) + 0.7152 * chan(rgb.second) + 0.0722 * chan(rgb.third)
        }

        fun contrastRatio(fg: Triple<Int, Int, Int>, bg: Triple<Int, Int, Int>): Double {
            val l1 = relativeLuminance(fg)
            val l2 = relativeLuminance(bg)
            return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
        }

        val themesWithCanvas = listOf(
            PikThemePalettes.DARK to Triple(15, 17, 21),
            PikThemePalettes.CLASSIC_BOXED to Triple(13, 17, 23),
            PikThemePalettes.LIGHT to Triple(243, 245, 247),
            PikThemePalettes.GRIS_NOCTURNE to Triple(17, 19, 26),
            PikThemePalettes.GRIS_WATERCOLOR to Triple(245, 241, 235),
            PikThemePalettes.GRIS_MONOLITH to Triple(13, 15, 20),
        )

        for ((pal, fallbackCanvas) in themesWithCanvas) {
            val canvas = parseAnsiRgb(pal.bgCanvas) ?: fallbackCanvas
            val s1 = requireNotNull(parseAnsiRgb(pal.bgSurface1)) { "${pal.name} missing bgSurface1 RGB" }
            val s2 = requireNotNull(parseAnsiRgb(pal.bgSurface2)) { "${pal.name} missing bgSurface2 RGB" }
            val modal = requireNotNull(parseAnsiRgb(pal.bgModal)) { "${pal.name} missing bgModal RGB" }
            val sel = requireNotNull(parseAnsiRgb(pal.bgSelected)) { "${pal.name} missing bgSelected RGB" }
            val fg1 = requireNotNull(parseAnsiRgb(pal.fgPrimary)) { "${pal.name} missing fgPrimary RGB" }
            val fg2 = requireNotNull(parseAnsiRgb(pal.fgSecondary)) { "${pal.name} missing fgSecondary RGB" }
            val muted = requireNotNull(parseAnsiRgb(pal.fgMuted)) { "${pal.name} missing fgMuted RGB" }
            val acc = requireNotNull(parseAnsiRgb(pal.accentFg)) { "${pal.name} missing accentFg RGB" }
            val err = requireNotNull(parseAnsiRgb(pal.errorFg)) { "${pal.name} missing errorFg RGB" }
            val user = requireNotNull(parseAnsiRgb(pal.userLabelFg)) { "${pal.name} missing userLabelFg RGB" }
            val track = requireNotNull(parseAnsiRgb(pal.trackMutedFg)) { "${pal.name} missing trackMutedFg RGB" }
            val dAddBg = requireNotNull(parseAnsiRgb(pal.diffAddBg))
            val dAddHi = requireNotNull(parseAnsiRgb(pal.diffAddHighlightBg))
            val dAddFg = requireNotNull(parseAnsiRgb(pal.diffAddFg))
            val dRemBg = requireNotNull(parseAnsiRgb(pal.diffRemoveBg))
            val dRemHi = requireNotNull(parseAnsiRgb(pal.diffRemoveHighlightBg))
            val dRemFg = requireNotNull(parseAnsiRgb(pal.diffRemoveFg))

            fun assertMinContrast(label: String, fg: Triple<Int, Int, Int>, bg: Triple<Int, Int, Int>, minRatio: Double) {
                val actual = contrastRatio(fg, bg)
                assertTrue(actual >= minRatio, "${pal.name} $label contrast $actual < $minRatio ($fg on $bg)")
            }

            assertFalse(modal == canvas, "${pal.name} modal surface must visually separate from canvas")
            assertFalse(modal == s2, "${pal.name} modal surface must elevate distinctly above inspector/surface2")
            assertFalse(sel == modal, "${pal.name} selected row must visually separate from modal surface")
            assertMinContrast("fgPrimary/canvas", fg1, canvas, 7.0)
            assertMinContrast("fgPrimary/s1", fg1, s1, 7.0)
            assertMinContrast("fgPrimary/s2", fg1, s2, 7.0)
            assertMinContrast("fgPrimary/modal", fg1, modal, 7.0)
            assertMinContrast("fgPrimary/selected", fg1, sel, 5.5)
            assertMinContrast("fgSecondary/canvas", fg2, canvas, 4.5)
            assertMinContrast("fgMuted/canvas", muted, canvas, 3.8)
            assertMinContrast("fgMuted/modal", muted, modal, 3.5)
            assertMinContrast("accent/canvas", acc, canvas, 4.5)
            assertMinContrast("accent/selected", acc, sel, 3.5)
            assertMinContrast("error/canvas", err, canvas, 4.5)
            assertMinContrast("userLabel/s1", user, s1, 4.5)
            assertMinContrast("diffAddFg/diffAddBg", dAddFg, dAddBg, 4.5)
            assertMinContrast("diffAddFg/diffAddHighlightBg", dAddFg, dAddHi, 4.5)
            assertMinContrast("diffRemoveFg/diffRemoveBg", dRemFg, dRemBg, 4.5)
            assertMinContrast("diffRemoveFg/diffRemoveHighlightBg", dRemFg, dRemHi, 4.5)
            assertMinContrast("trackMuted/modal", track, modal, 1.8)
            for ((lvlName, sgr) in listOf(
                "low" to pal.thinkingLowFg,
                "medium" to pal.thinkingMediumFg,
                "high" to pal.thinkingHighFg,
                "max" to pal.thinkingMaxFg,
            )) {
                val rgb = requireNotNull(parseAnsiRgb(sgr)) { "${pal.name} missing thinking $lvlName RGB" }
                assertMinContrast("thinking-$lvlName/modal", rgb, modal, 4.0)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun paintedThemesPreserveExplicitForegroundAcrossEditorMarkdownAndCodeBlocks() = runTest {
        fun assertEveryVisibleCharHasExplicitFg(themeName: String, label: String, lines: List<String>) {
            for ((rowIdx, line) in lines.withIndex()) {
                var hasExplicitFg = false
                var i = 0
                val len = line.length
                while (i < len) {
                    val ch = line[i]
                    if (ch == '\u001B' && i + 1 < len) {
                        val next = line[i + 1]
                        if (next == '[') {
                            var j = i + 2
                            while (j < len && line[j].code !in 0x40..0x7E) j++
                            if (j < len && line[j] == 'm') {
                                val params = line.substring(i + 2, j)
                                val codes = if (params.isEmpty()) listOf(0) else params.split(';').mapNotNull { it.toIntOrNull() }
                                var k = 0
                                while (k < codes.size) {
                                    when (codes[k]) {
                                        0, 39 -> hasExplicitFg = false
                                        in 30..37, in 90..97 -> hasExplicitFg = true
                                        38 -> {
                                            hasExplicitFg = true
                                            k += if (k + 1 < codes.size && codes[k + 1] == 2) 4 else 2
                                        }
                                        48 -> k += if (k + 1 < codes.size && codes[k + 1] == 2) 4 else 2
                                    }
                                    k++
                                }
                            }
                            i = (j + 1).coerceAtMost(len)
                            continue
                        } else if (next == ']' || next == '_' || next == 'P') {
                            var j = i + 2
                            while (j < len) {
                                if (line[j] == '\u0007') { j++; break }
                                if (line[j] == '\u001B' && j + 1 < len && line[j + 1] == '\\') { j += 2; break }
                                j++
                            }
                            i = j
                            continue
                        }
                    }
                    if (!ch.isWhitespace() && ch != '\u0000') {
                        assertTrue(
                            hasExplicitFg,
                            "$themeName ($label) row $rowIdx char '$ch' fell back to host terminal default fg:\n${stripAnsi(line)}",
                        )
                    }
                    i++
                }
            }
        }

        val prevTheme = InteractiveTheme.current
        try {
            val fs = InMemoryFileSystem("/workspace")
            val model = demoModel("claude-opus-4-6", "anthropic")
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = model,
                    thinkingLevel = ThinkingLevel.HIGH,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )

            for (pal in listOf(PikThemePalettes.LIGHT, PikThemePalettes.DARK, PikThemePalettes.GRIS_WATERCOLOR)) {
                InteractiveTheme.applyTheme(pal)
                val asst = AssistantMessageComponent(
                    AssistantMessage(
                        content = listOf(
                            TextContent(
                                "Updated `cloakAttenuation` and trailing prose stays legible:\n\n" +
                                    "```kotlin\nfun blend(edge: Float): Int { return (edge * 2).toInt() }\n```",
                            ),
                        ),
                        api = KnownApi.FAUX,
                        provider = "anthropic",
                        model = "claude-opus-4-6",
                        stopReason = StopReason.STOP,
                    ),
                )
                assertEveryVisibleCharHasExplicitFg(pal.name, "assistant-markdown-and-code", asst.render(88))

                val readTool = ToolExecutionComponent(
                    "t-read",
                    "read",
                    buildJsonObject { put("path", "Cloak.kt") },
                    expanded = true,
                ).apply {
                    complete(AgentToolResult(listOf(TextContent("fun blend(edge: Float) = edge * 2f"))), isError = false)
                }
                assertEveryVisibleCharHasExplicitFg(pal.name, "read-tool-code", readTool.render(88))

                val vt = VirtualTerminal(columns = 90, rows = 24)
                val mode = InteractiveMode(
                    session = session,
                    terminal = vt,
                    options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                    parentScope = this,
                )
                val job = async { mode.run() }
                advanceUntilIdle()
                mode.editor.setText("Typed text stays crisp on any terminal polarity")
                mode.tui.renderNow(force = true)
                assertEveryVisibleCharHasExplicitFg(pal.name, "fullscreen-with-editor", vt.getRenderedLines())
                mode.requestExit(0)
                job.await()
            }
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun chromeDeduplicatesThinkingWorkspaceAndFocusesKeyHintsAtBottom() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val projectDir = "/workspace/my-kmp-project"
            val fs = InMemoryFileSystem(projectDir)
            val model = demoModel("gpt-5.4", "openai")
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = projectDir,
                    agentDir = "/agent",
                    model = model,
                    thinkingLevel = ThinkingLevel.HIGH,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory(projectDir, fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )
            val vt = VirtualTerminal(columns = 128, rows = 32)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            val plainLines = vt.getRenderedLines().map(::stripAnsi)
            val fullScreen = plainLines.joinToString("\n")
            val topLine = plainLines.first()
            val bottomLine = plainLines.last()

            // 1. Top-left shows current project directory, not duplicated "pik" or "thinking:"
            assertTrue(projectDir in topLine, "Top-left header must show current project directory:\n$topLine")
            assertFalse("thinking:" in topLine, "Top header in split mode must not repeat thinking label:\n$topLine")

            // 2. Project directory and thinking level appear exactly once across the entire screen
            val projectDirCount = Regex(Regex.escape(projectDir)).findAll(fullScreen).count()
            assertEquals(1, projectDirCount, "Project directory must appear once (top-left), found $projectDirCount:\n$fullScreen")

            val thinkingCount = Regex(Regex.escape("thinking: high")).findAll(fullScreen).count()
            assertEquals(1, thinkingCount, "'thinking: high' must appear exactly once (Inspector MODEL), found $thinkingCount:\n$fullScreen")

            // 3. Key hints are focused exclusively at the bottom bar (removed from Welcome card and Inspector)
            assertFalse("Command palette" in fullScreen, "Welcome banner must not render duplicate key shortcut grid:\n$fullScreen")
            assertFalse("Toggle inspector" in fullScreen, "Welcome banner must not render duplicate inspector hint:\n$fullScreen")
            assertFalse("KEYS" in fullScreen, "Inspector must not render duplicate KEYS section:\n$fullScreen")
            assertFalse("expand tools" in fullScreen, "Inspector must not render duplicate tool key hint:\n$fullScreen")
            assertFalse("fold thinking" in fullScreen, "Inspector must not render duplicate fold key hint:\n$fullScreen")
            assertFalse("Ctrl+B" in topLine, "Inspector title must not repeat Ctrl+B key hint:\n$topLine")

            assertTrue("Ctrl+K palette" in bottomLine, "Bottom bar must host palette hint:\n$bottomLine")
            assertTrue("Ctrl+B inspector" in bottomLine, "Bottom bar must host inspector hint:\n$bottomLine")
            assertTrue("Shift+Tab thinking" in bottomLine, "Bottom bar must host thinking hint:\n$bottomLine")
            assertTrue("Ctrl+O tools" in bottomLine, "Bottom bar must host tools hint:\n$bottomLine")
            assertTrue("Ctrl+T fold" in bottomLine, "Bottom bar must host fold hint:\n$bottomLine")
            assertFalse("thinking: high" in bottomLine, "Bottom bar must not repeat thinking level:\n$bottomLine")
            assertFalse(projectDir in bottomLine, "Bottom bar must not repeat project dir:\n$bottomLine")

            // 4. Hiding Inspector (Ctrl+B) keeps project dir in top-left and focuses hints + status at bottom
            vt.sendInput("\u0002")
            advanceUntilIdle()
            val nonSplitLines = vt.getRenderedLines().map(::stripAnsi)
            val nonSplitFull = nonSplitLines.joinToString("\n")
            assertTrue(projectDir in nonSplitLines.first(), "Non-split top-left must keep project dir:\n${nonSplitLines.first()}")
            assertEquals(1, Regex(Regex.escape(projectDir)).findAll(nonSplitFull).count(), "Non-split must not repeat project dir:\n$nonSplitFull")
            assertTrue("Ctrl+K palette" in nonSplitLines.last() && "Ctrl+B inspector" in nonSplitLines.last(), "Non-split bottom bar must keep key hints:\n${nonSplitLines.last()}")

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cornerStylePropertySupportsAllVariantsJsonConfigAndZeroOuterCornerBleed() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            // 1. JSON theme loader parses `corners` / `cornerStyle` cleanly across all 4 variants
            assertEquals(PikCornerStyle.OPEN_ARC, ThemeLoader.parseThemeJson("t1", """{"extends":"dark","corners":"open-arc"}""")?.cornerStyle)
            assertEquals(PikCornerStyle.SOFT_ROUNDED, ThemeLoader.parseThemeJson("t2", """{"extends":"dark","corners":"soft-rounded"}""")?.cornerStyle)
            assertEquals(PikCornerStyle.MATTE_PILL, ThemeLoader.parseThemeJson("t3", """{"extends":"light","corners":"matte-pill"}""")?.cornerStyle)
            assertEquals(PikCornerStyle.SHARP, ThemeLoader.parseThemeJson("t4", """{"extends":"dark","cornerStyle":"sharp"}""")?.cornerStyle)

            val fs = InMemoryFileSystem("/workspace")
            val model = demoModel("claude-opus-4-6", "anthropic")
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = model,
                    thinkingLevel = ThinkingLevel.HIGH,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )

            // 2. All 4 corner styles render cleanly across every interactive component with zero width overflow
            val user = UserMessageComponent("Check rounded cards and open arcs")
            val asst = AssistantMessageComponent(
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("Tracing rounded arc alignment"),
                        TextContent("Updated `cornerStyle`:\n\n```kotlin\nval radius = 1\n```"),
                    ),
                    api = KnownApi.FAUX,
                    provider = "anthropic",
                    model = "claude-opus-4-6",
                    stopReason = StopReason.STOP,
                ),
                showThinking = true,
            )
            val editTool = ToolExecutionComponent("t1", "edit", buildJsonObject { put("path", "Theme.kt") }).apply {
                complete(
                    AgentToolResult(
                        listOf(TextContent("ok")),
                        details = buildJsonObject { put("diff", "@@ -1,2 +1,2 @@\n-val x = 1\n+val x = 2") },
                    ),
                    isError = false,
                )
            }
            val bash = BashExecutionComponent("echo rounded", excludedFromContext = false).apply {
                setResult(ProcessResult("line1\nline2\n", exitCode = 0))
            }
            val inspector = InspectorPanelComponent(session, { true }, { false }, { emptyList() })

            for (corner in PikCornerStyle.entries) {
                for (base in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT)) {
                    val pal = base.copy(cornerStyle = corner)
                    InteractiveTheme.applyTheme(pal)
                    for (w in listOf(44, 80, 110)) {
                        for (lines in listOf(user.render(w), asst.render(w), editTool.render(w), bash.render(w))) {
                            assertTrue(lines.all { visibleWidth(it) <= w }, "Overflow in ${pal.name}/$corner at width $w")
                        }
                    }
                    val inspLines = inspector.render(34, 24)
                    assertTrue(inspLines.all { visibleWidth(it) <= 34 }, "Inspector overflow in ${pal.name}/$corner")
                    val allPlain = (user.render(84) + asst.render(84) + editTool.render(84) + bash.render(84) + inspLines)
                        .joinToString("\n") { stripAnsi(it) }
                    when (corner) {
                        PikCornerStyle.OPEN_ARC -> {
                            assertTrue("╭" in allPlain && "╰" in allPlain, "OPEN_ARC must render curved arcs:\n$allPlain")
                            assertFalse("╮" in allPlain, "OPEN_ARC content cards must stay open on right:\n$allPlain")
                        }
                        PikCornerStyle.SOFT_ROUNDED -> {
                            assertTrue("╭" in allPlain && "╮" in allPlain && "╰" in allPlain && "╯" in allPlain)
                        }
                        PikCornerStyle.MATTE_PILL -> {
                            assertTrue("▗" in allPlain && "▄" in allPlain && "▝" in allPlain && "▀" in allPlain)
                        }
                        PikCornerStyle.SHARP -> {
                            assertFalse("╭" in allPlain && "╰" in allPlain)
                        }
                    }
                }
            }

            // 3. Zero outer corner background bleed: rounded corner glyphs (`╭╮╰╯`) sit strictly on bgCanvas
            fun assertRoundedCornersUseCanvasBg(pal: dev.pik.coding.modes.interactive.PikThemePalette, lines: List<String>) {
                val expectedBg = pal.bgCanvas
                val forbiddenBgs = setOf(pal.bgSurface1, pal.bgSurface2, pal.bgComposer, pal.bgModal).filter { it.isNotEmpty() }.toSet()
                for (line in lines) {
                    var activeBg = ""
                    var i = 0
                    while (i < line.length) {
                        val ch = line[i]
                        if (ch == '\u001B' && i + 1 < line.length && line[i + 1] == '[') {
                            var j = i + 2
                            while (j < line.length && line[j].code !in 0x40..0x7E) j++
                            if (j < line.length && line[j] == 'm') {
                                val seq = line.substring(i, j + 1)
                                when {
                                    seq == "\u001B[0m" || seq == "\u001B[m" || seq == "\u001B[49m" -> activeBg = ""
                                    seq.startsWith("\u001B[48;") -> activeBg = seq
                                }
                            }
                            i = (j + 1).coerceAtMost(line.length)
                            continue
                        }
                        if (ch == '╭' || ch == '╮' || ch == '╰' || ch == '╯') {
                            assertFalse(
                                activeBg in forbiddenBgs,
                                "${pal.name}: corner '$ch' leaked inner surface bg '$activeBg' instead of canvas '$expectedBg'",
                            )
                        }
                        i++
                    }
                }
            }

            for (pal in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT)) {
                InteractiveTheme.applyTheme(pal)
                val vt = VirtualTerminal(columns = 120, rows = 30)
                val mode = InteractiveMode(
                    session = session,
                    terminal = vt,
                    options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                    parentScope = this,
                )
                val job = async { mode.run() }
                advanceUntilIdle()
                assertRoundedCornersUseCanvasBg(pal, vt.getRenderedLines())
                // Open floating rounded modal and verify its corners sit on bgCanvas too
                vt.sendInput("\u000B")
                advanceUntilIdle()
                assertRoundedCornersUseCanvasBg(pal, vt.getRenderedLines())
                mode.requestExit(0)
                job.await()
            }
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
