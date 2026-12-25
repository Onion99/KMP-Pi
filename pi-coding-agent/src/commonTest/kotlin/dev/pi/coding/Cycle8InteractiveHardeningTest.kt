package dev.pi.coding

import dev.pi.agent.AgentToolResult
import dev.pi.ai.auth.AuthEvent
import dev.pi.ai.auth.AuthPrompt
import dev.pi.ai.auth.AuthSelectOption
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.coding.modes.interactive.AssistantMessageComponent
import dev.pi.coding.modes.interactive.ConfirmModal
import dev.pi.coding.modes.interactive.HeaderComponent
import dev.pi.coding.modes.interactive.InteractiveLoginModal
import dev.pi.coding.modes.interactive.InteractiveMode
import dev.pi.coding.modes.interactive.InteractiveModeOptions
import dev.pi.coding.modes.interactive.InteractiveTheme
import dev.pi.coding.modes.interactive.PiThemePalettes
import dev.pi.coding.modes.interactive.SessionTreePicker
import dev.pi.coding.modes.interactive.ThemeLoader
import dev.pi.coding.modes.interactive.ToolExecutionComponent
import dev.pi.coding.modes.interactive.ToolRenderers
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.RgbColor
import dev.pi.tui.util.TerminalColorSupport
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Cycle8InteractiveHardeningTest {

    private fun testModel(): Model = Model(
        id = "gpt-5.4",
        name = "gpt-5.4",
        api = KnownApi.FAUX,
        provider = "openai",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    @Test
    fun orderedListsAndTaskCheckboxesRenderIntactAcrossAllBuiltInThemes() {
        val prevTheme = InteractiveTheme.current
        try {
            val mdText = """
                1. First numbered step
                2. Second numbered step
                10. Tenth numbered step

                - [x] Completed task
                - [ ] Pending task
                - Plain bullet item
            """.trimIndent()

            for (palette in listOf(
                PiThemePalettes.DARK,
                PiThemePalettes.LIGHT,
                PiThemePalettes.MINIMAL,
                PiThemePalettes.CLASSIC_BOXED,
                PiThemePalettes.GRIS_NOCTURNE,
                PiThemePalettes.GRIS_WATERCOLOR,
                PiThemePalettes.GRIS_MONOLITH,
            )) {
                InteractiveTheme.applyTheme(palette)
                val comp = AssistantMessageComponent(
                    AssistantMessage(
                        content = listOf(TextContent(mdText)),
                        api = KnownApi.FAUX,
                        provider = "openai",
                        model = "gpt-5.4",
                        stopReason = StopReason.STOP,
                    ),
                )
                val plain = comp.render(88).joinToString("\n") { stripAnsi(it) }
                assertTrue("1. First numbered step" in plain, "${palette.name} lost '1.':\n$plain")
                assertTrue("2. Second numbered step" in plain, "${palette.name} lost '2.':\n$plain")
                assertTrue("10. Tenth numbered step" in plain, "${palette.name} lost '10.':\n$plain")
                assertTrue("☑ Completed task" in plain, "${palette.name} lost checked checkbox:\n$plain")
                assertTrue("☐ Pending task" in plain, "${palette.name} lost unchecked checkbox:\n$plain")
                if (palette === PiThemePalettes.CLASSIC_BOXED) {
                    assertTrue("• Plain bullet item" in plain, "classic-boxed should keep '•':\n$plain")
                } else {
                    assertTrue("– Plain bullet item" in plain, "${palette.name} should render '–' for unordered bullets:\n$plain")
                }
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun assistantStreamingAndThemeCachesPreserveReferenceIdentity() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.GRIS_NOCTURNE)

            // 1. canvasBlank / canvasSpaces / featheredRule return identical references and reset on theme switch
            val b1 = InteractiveTheme.canvasBlank(80)
            val b2 = InteractiveTheme.canvasBlank(80)
            assertSame(b1, b2, "canvasBlank must return memoized === reference")

            val s1 = InteractiveTheme.canvasSpaces(4)
            val s2 = InteractiveTheme.canvasSpaces(4)
            assertSame(s1, s2, "canvasSpaces must return memoized === reference")

            val r1 = InteractiveTheme.featheredRule(100)
            val r2 = InteractiveTheme.featheredRule(100)
            assertSame(r1, r2, "featheredRule must return memoized === reference")
            assertEquals(100, visibleWidth(r1))

            // 2. AssistantMessageComponent preserves exact === String references for finalized leading lines & header across deltas
            //    and older TUI diff snapshots never clobber the live generation's memoized tail line
            val asst = AssistantMessageComponent(
                AssistantMessage(
                    content = emptyList(),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.STOP,
                ),
            )
            asst.appendTextDelta("## Title\n\n- Line 1\n- Line 2\n")
            val frame1 = asst.render(90)
            val header1 = frame1[1]
            val line2Before = frame1[2]
            val line3Before = frame1[3]
            val tail1Before = frame1[frame1.lastIndex]

            asst.appendTextDelta("- Line 3\n- Line 4\n")
            val frame2 = asst.render(90)
            assertSame(header1, frame2[1], "Header line must keep === identity across streaming deltas")
            assertSame(line2Before, frame2[2], "Finalized markdown line 0 must keep === identity across deltas")
            assertSame(line3Before, frame2[3], "Finalized markdown line 1 must keep === identity across deltas")
            // Simulate TUI.renderRegularDirect checking newSeg[i] === oldSeg[i] then re-reading newSeg[i]
            val probeIdx = frame1.lastIndex
            val newTailFirstRead = frame2[probeIdx]
            val oldTailRead = frame1[probeIdx]
            val newTailSecondRead = frame2[probeIdx]
            assertSame(newTailFirstRead, newTailSecondRead, "Reading older snapshot must not clobber live MemoizedMarginLines cache")
            assertEquals(stripAnsi(tail1Before), stripAnsi(oldTailRead))

            // 3. Theme switch invalidates all memoized caches immediately
            InteractiveTheme.applyTheme(PiThemePalettes.LIGHT)
            val bLight = InteractiveTheme.canvasBlank(80)
            assertNotSame(b1, bLight)
            val frameLight = asst.render(90)
            assertNotSame(header1, frameLight[1])
            assertNotSame(line2Before, frameLight[2])
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun kineticSurfaceBgMatchesComposerBgAcrossThemes() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)
            assertEquals(RgbColor(22, 28, 39), InteractiveTheme.editorKineticPalette().surfaceBg)

            InteractiveTheme.applyTheme(PiThemePalettes.LIGHT)
            assertEquals(RgbColor(238, 243, 248), InteractiveTheme.editorKineticPalette().surfaceBg)

            InteractiveTheme.applyTheme(PiThemePalettes.MINIMAL)
            assertEquals(null, InteractiveTheme.editorKineticPalette().surfaceBg)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun noColorModalsUseSquareWallsAndAutocompleteClickAppliesCommand() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.GRIS_NOCTURNE)
            val fs = InMemoryFileSystem("/workspace")
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )
            val vt = VirtualTerminal(columns = 100, rows = 28, isTty = true, colorSupport = TerminalColorSupport.NONE)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // Under NO_COLOR, floating modals must render explicit SQUARE vertical walls (`│`)
            vt.sendInput("\u000B") // Ctrl+K Command Palette
            advanceUntilIdle()
            val palettePlain = vt.plainScreenText()
            assertTrue("┌" in palettePlain && "│" in palettePlain && "└" in palettePlain, "NO_COLOR modal must use SQUARE borders:\n$palettePlain")
            vt.sendInput("\u001B") // close palette
            advanceUntilIdle()

            // Type `/th` -> autocomplete pops up -> click suggestion row with SGR mouse press -> applies `/theme `
            vt.sendText("/th")
            advanceUntilIdle()
            assertTrue(mode.editor.isAutocompleteOpen())
            val acScreen = vt.getRenderedLines()
            val themeRowIdx = acScreen.indexOfLast { "/theme" in stripAnsi(it) }
            assertTrue(themeRowIdx >= 0, "Expected /theme in autocomplete popup:\n${vt.plainScreenText()}")
            // SGR left button press at (col=10, row=themeRowIdx+1)
            vt.sendInput("\u001B[<0;10;${themeRowIdx + 1}M")
            advanceUntilIdle()
            assertTrue(mode.editor.getText().startsWith("/theme"), "Clicking autocomplete item must apply completion, got: '${mode.editor.getText()}'")
            assertFalse(mode.editor.isAutocompleteOpen())

            mode.requestExit(0)
            job.await()
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun modalsClampShortTerminalsLoginManualCodeVisibleAndDiffReadEdgeCasesFixed() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PiThemePalettes.DARK)

            // 1. ConfirmModal clamps long messages so buttons always stay visible within maxHeight=8
            val longMsg = (1..25).joinToString("\n") { "Confirmation detail line $it" }
            val confirm = ConfirmModal(
                message = longMsg,
                maxHeightProvider = { 8 },
                onResult = {},
            )
            val confirmLines = confirm.render(50)
            assertTrue(confirmLines.size <= 8, "ConfirmModal exceeded maxHeight=8: ${confirmLines.size}")
            val confirmPlain = confirmLines.joinToString("\n") { stripAnsi(it) }
            assertTrue("[ Confirm ]" in confirmPlain && "[ Cancel ]" in confirmPlain, "Buttons chopped off:\n$confirmPlain")

            // 2. InteractiveLoginModal keeps ManualCode visible (unmasked) & windows long Select options
            val loginModal = InteractiveLoginModal(
                providerId = "openai",
                providerName = "OpenAI",
                spinnerGlyphProvider = { "⠹" },
                onCopyText = { true },
                onCancel = {},
                maxHeightProvider = { 10 },
            )
            val manualDeferred = CompletableDeferred<String>()
            loginModal.beginPrompt(AuthPrompt.ManualCode("Paste redirect URL"), manualDeferred)
            loginModal.handleInput("h"); loginModal.handleInput("t"); loginModal.handleInput("t"); loginModal.handleInput("p")
            val manualPlain = loginModal.render(60).joinToString("\n") { stripAnsi(it) }
            assertTrue("http" in manualPlain, "ManualCode must stay visible instead of masked:\n$manualPlain")

            val selectDeferred = CompletableDeferred<String>()
            val manyOpts = (1..20).map { AuthSelectOption("opt-$it", "Region Option $it") }
            loginModal.onAuthEvent(AuthEvent.AuthUrl("https://auth.example.com/oauth/authorize?client_id=test&state=xyz"))
            loginModal.onAuthEvent(AuthEvent.DeviceCode("ABCD-1234", "https://auth.example.com/device"))
            loginModal.beginPrompt(AuthPrompt.Select("Pick region", manyOpts), selectDeferred)
            val selectLines = loginModal.render(60)
            assertTrue(selectLines.size <= 10, "Select modal must strictly respect maxHeight=10 even with authUrl+deviceCode: ${selectLines.size}")
            val selectPlain = selectLines.joinToString("\n") { stripAnsi(it) }
            assertTrue("(1/20)" in selectPlain, "Expected scroll indicator for windowed login options:\n$selectPlain")

            // 3. SessionTreePicker empty state renders friendly message instead of emptyList()
            val emptyPicker = SessionTreePicker(
                roots = emptyList(),
                currentLeaf = null,
                terminalRows = { 24 },
                keybindings = KeybindingsManager(),
                onSelect = {},
                onCancel = {},
            )
            val emptyLines = emptyPicker.render(50)
            assertTrue(emptyLines.isNotEmpty() && "no session entries" in stripAnsi(emptyLines.first()))

            // 4. ToolRenderers.renderReadBody does not increment line numbers across `[Showing lines ...]` notices
            val readBody = ToolRenderers.renderBody(
                toolName = "read",
                args = buildJsonObject { put("path", "App.kt"); put("offset", 10) },
                outputText = "[Showing lines 10-12 of 50]\nval a = 1\nval b = 2",
                details = null,
                expanded = true,
            )!!
            val readPlain = stripAnsi(readBody)
            assertTrue("10  val a = 1" in readPlain, "First code line after notice should be line 10:\n$readPlain")
            assertTrue("11  val b = 2" in readPlain, "Second code line should be line 11:\n$readPlain")

            // 5. Context diff lines starting with ` +1` are NOT misclassified as added lines,
            //    and wrapped inline-highlighted diffs close highlight bg before trailing padding
            val diffTool = ToolExecutionComponent("t1", "edit", buildJsonObject { put("path", "Math.kt") }, expanded = true)
            diffTool.complete(
                AgentToolResult(
                    listOf(TextContent("ok")),
                    details = buildJsonObject {
                        put(
                            "diff",
                            "@@ -1,3 +1,3 @@\n" +
                                " +context_leading_plus\n" +
                                " @@context_leading_at_at\n" +
                                "-val oldName = \"abcdefghijklmnopqrstuvwxyz_0123456789_changed_suffix_old\"\n" +
                                "+val newName = \"abcdefghijklmnopqrstuvwxyz_0123456789_changed_suffix_new\"",
                        )
                    },
                ),
                isError = false,
            )
            val diffRows = diffTool.render(52)
            val ctxRow = diffRows.first { "context_leading_plus" in stripAnsi(it) }
            assertFalse(PiThemePalettes.DARK.diffAddBg in ctxRow, "Context line starting with ' +' must not receive diffAddBg")
            val ctxAtRow = diffRows.first { "context_leading_at_at" in stripAnsi(it) }
            assertFalse(PiThemePalettes.DARK.bgSurface2 in ctxAtRow, "Context line starting with ' @@' must not receive hunk bgSurface2")
            // Check wrapped added lines don't leak diffAddHighlightBg across trailing padding spaces
            val addHi = PiThemePalettes.DARK.diffAddHighlightBg
            for (row in diffRows) {
                val hiIdx = row.lastIndexOf(addHi)
                if (hiIdx >= 0) {
                    val resetAfter = row.indexOf(AnsiColors.RESET, hiIdx)
                    assertTrue(resetAfter > hiIdx, "Wrapped diff highlight bg must close with RESET before trailing pad")
                }
            }

            // 6. HeaderComponent in MONOLITH at 96 cols does not duplicate wide 3-part context bar
            InteractiveTheme.applyTheme(PiThemePalettes.GRIS_MONOLITH)
            val fs = InMemoryFileSystem("/ws")
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/ws", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                ),
            )
            val header96 = HeaderComponent(session).render(96).joinToString("\n") { stripAnsi(it) }
            assertFalse("%  ·  " in header96, "MONOLITH <110 cols must not duplicate Footer context meter:\n$header96")
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun autocompleteClickWorksAcrossRegularSplitMonolithBoxedAndShortClampedTerminals() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            data class Case(
                val label: String,
                val palette: dev.pi.coding.modes.interactive.PiThemePalette,
                val tuiMode: TuiMode,
                val cols: Int,
                val rows: Int,
                val clickCol1Based: Int,
            )
            val cases = listOf(
                Case("fullscreen-split", PiThemePalettes.GRIS_NOCTURNE, TuiMode.FULLSCREEN, 126, 30, 10),
                Case("fullscreen-monolith", PiThemePalettes.GRIS_MONOLITH, TuiMode.FULLSCREEN, 126, 30, 30),
                Case("fullscreen-classic-boxed-col0", PiThemePalettes.CLASSIC_BOXED, TuiMode.FULLSCREEN, 100, 24, 1),
                Case("fullscreen-short-clamped", PiThemePalettes.DARK, TuiMode.FULLSCREEN, 80, 11, 8),
                Case("regular-short-transcript", PiThemePalettes.DARK, TuiMode.REGULAR, 100, 28, 8),
            )
            for (c in cases) {
                InteractiveTheme.applyTheme(c.palette)
                val fs = InMemoryFileSystem("/workspace")
                val session = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/workspace",
                        agentDir = "/agent",
                        model = testModel(),
                        noTools = true,
                        enableMcp = false,
                        sessionManager = SessionManager.inMemory("/workspace", fs),
                        settingsManager = SettingsManager.inMemory(),
                        fs = fs,
                    ),
                )
                val vt = VirtualTerminal(columns = c.cols, rows = c.rows, isTty = true)
                val mode = InteractiveMode(
                    session = session,
                    terminal = vt,
                    options = InteractiveModeOptions(tuiMode = c.tuiMode, connectMcpOnStart = false),
                    parentScope = this,
                )
                val job = async { mode.run() }
                advanceUntilIdle()

                vt.sendText("/th")
                advanceUntilIdle()
                assertTrue(mode.editor.isAutocompleteOpen(), "${c.label}: autocomplete should open for /th")
                val lines = vt.getRenderedLines()
                val vpStart = if (c.tuiMode == TuiMode.REGULAR) (lines.size - c.rows).coerceAtLeast(0) else 0
                val visibleLines = lines.subList(vpStart, lines.size)
                val rowInVp = visibleLines.indexOfLast { "/theme" in stripAnsi(it) }
                assertTrue(rowInVp >= 0, "${c.label}: /theme row must be visible in viewport:\n${visibleLines.joinToString("\n") { stripAnsi(it) }}")

                vt.sendInput("\u001B[<0;${c.clickCol1Based};${rowInVp + 1}M")
                advanceUntilIdle()
                assertTrue(
                    mode.editor.getText().startsWith("/theme"),
                    "${c.label}: clicking autocomplete row $rowInVp col ${c.clickCol1Based} should apply /theme, got '${mode.editor.getText()}'",
                )
                assertFalse(mode.editor.isAutocompleteOpen(), "${c.label}: autocomplete should close after click apply")

                mode.requestExit(0)
                job.await()
                session.close()
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun custom256ColorThemeAlignsKineticSurfaceBgAndFeatheredRuleRemainsSmooth() {
        val prevTheme = InteractiveTheme.current
        try {
            val custom = ThemeLoader.parseThemeJson(
                "custom-256",
                """{"extends":"dark","colors":{"composerBg":"236"}}""",
            )
            assertTrue(custom != null)
            InteractiveTheme.applyTheme(custom)
            // xterm 256 index 236 = grayscale 8 + (236 - 232) * 10 = 48
            assertEquals(RgbColor(48, 48, 48), InteractiveTheme.editorKineticPalette().surfaceBg)

            // Verify subtle Watercolor & Nocturne feathered rules keep smooth >= 4 RGB transitions (no coarse 1-step jump)
            InteractiveTheme.applyTheme(PiThemePalettes.GRIS_WATERCOLOR)
            val wcRule = InteractiveTheme.featheredRule(
                width = 100,
                peakRgb = PiThemePalettes.GRIS_WATERCOLOR.ruleSoftRgb,
                edgeRgb = PiThemePalettes.GRIS_WATERCOLOR.ruleEdgeRgb,
                midRgb = PiThemePalettes.GRIS_WATERCOLOR.ruleMidRgb,
                peakStrength = 0.45,
            )
            val wcDistinct = Regex("""\u001B\[38;2;\d+;\d+;\d+m""").findAll(wcRule).map { it.value }.toSet()
            assertTrue(wcDistinct.size >= 4, "Watercolor feathered rule should stay smooth (>=4 RGB stops), got ${wcDistinct.size}")
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
