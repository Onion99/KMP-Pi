package dev.pik.coding

import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.CommandPaletteComponent
import dev.pik.coding.modes.interactive.FilterableSelectModal
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.PaletteCategory
import dev.pik.coding.modes.interactive.PaletteEntry
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ToolExecutionComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.schema.schemaObject
import dev.pik.tui.components.SelectItem
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Cycle1InteractiveHardeningTest {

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun wideSplitHasNoDeadBottomGapCtrlCRequiresDoublePressAndMouseWheelScrolls() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val history = SessionManager.inMemory("/workspace", fs)
            repeat(35) { i ->
                history.appendMessage(UserMessage("history-msg-$i").toAgentMessage())
            }
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = history,
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val terminal = VirtualTerminal(columns = 126, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // 1. SGR mouse tracking enabled on fullscreen start
            assertTrue(terminal.writes.any { "\u001B[?1006h" in it }, "Fullscreen start must enable SGR mouse tracking")

            // 2. P0-3: No permanent 1-row dead blank gap below editor in wide split mode when idle
            val rendered = terminal.getRenderedLines()
            val lastPlain = stripAnsi(rendered.last()).trim()
            assertTrue(lastPlain.isNotEmpty() && "Ctrl+K palette" in lastPlain, "Last screen row must be active composer footer, not blank gap: '$lastPlain'")
            assertTrue(rendered.all { visibleWidth(it) <= 126 })

            // 3. Visual scrollbar thumb appears on overflowing fullscreen transcript
            assertTrue(rendered.any { "┃" in stripAnsi(it) }, "Overflowing transcript must render scrollbar thumb")

            // 4. SGR mouse wheel scrolls transcript up & down smoothly
            val sv = assertNotNull(mode.scrollView)
            val atBottom = sv.getScrollTop()
            assertTrue(atBottom > 0)
            terminal.sendInput("\u001B[<64;20;10M") // Wheel up
            advanceUntilIdle()
            assertTrue(sv.getScrollTop() < atBottom, "Wheel up must scroll transcript upward")
            assertFalse(sv.isFollowingEnd())

            // 5. P0-7: /new resets scrollView back to followingEnd so future messages auto-scroll
            mode.editor.setText("/new")
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertTrue(sv.isFollowingEnd(), "/new must re-attach scrollView to follow end")

            // 6. P0-10: Ctrl+O / Ctrl+T do not fire while modal overlay is open
            terminal.sendInput("\u000B") // Ctrl+K opens Command Palette
            advanceUntilIdle()
            assertTrue(mode.tui.hasOverlay())
            terminal.sendInput("\u000F") // Ctrl+O ignored while overlay open
            advanceUntilIdle()
            assertTrue(mode.tui.hasOverlay())
            terminal.sendInput("\u0003") // Ctrl+C closes overlay immediately
            advanceUntilIdle()
            assertFalse(mode.tui.hasOverlay())

            // 7. P0-5: Single Ctrl+C on empty editor arms confirmation (does NOT exit); typing clears border banner; second Ctrl+C exits
            terminal.sendInput("\u0003")
            advanceUntilIdle()
            assertTrue(job.isActive, "Single Ctrl+C must not exit immediately")
            assertTrue("Press Ctrl+C again to exit" in terminal.plainScreenText())

            terminal.sendText("x")
            advanceUntilIdle()
            assertFalse("Press Ctrl+C again to exit" in terminal.plainScreenText(), "Non-Ctrl+C key must clear stale exit warning")

            // Clear draft with Ctrl+C -> arms confirmation -> 2nd Ctrl+C exits cleanly
            terminal.sendInput("\u0003")
            advanceUntilIdle()
            assertTrue(mode.editor.isEmpty())
            assertTrue(job.isActive)
            terminal.sendInput("\u0003")
            advanceUntilIdle()
            assertEquals(0, job.await())
            assertTrue(terminal.writes.any { "\u001B[?1006l" in it }, "Fullscreen stop must disable SGR mouse tracking")
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun modalsHandleEmojiBackspaceSafelyAndFitSmallTerminals() {
        val selectModal = FilterableSelectModal(
            items = List(20) { SelectItem("v$it", "Item $it") },
            maxVisibleProvider = { 4 },
            onSelect = {},
            onCancel = {},
        )
        selectModal.handleInput("a")
        selectModal.handleInput("🚀")
        assertEquals("a🚀", selectModal.getQuery())
        selectModal.handleInput("\u007F")
        assertEquals("a", selectModal.getQuery(), "Backspace must delete full emoji grapheme")
        assertTrue(selectModal.render(50).size <= 9, "Dynamic maxVisibleProvider must keep modal compact for small terminals")

        val palette = CommandPaletteComponent(
            entries = List(20) { PaletteEntry(PaletteCategory.ACTION, "Action $it") {} },
            maxVisibleProvider = { 4 },
            onClose = {},
        )
        palette.handleInput("🔥")
        palette.handleInput("\u007F")
        assertEquals("", palette.getQuery())
        assertTrue(palette.render(50).size <= 9)

        val modelModal = ModelSelectorModal(
            items = listOf(ModelSelectorItem(testModel(), isCurrent = true, isAvailable = true)),
            initialEffort = dev.pik.ai.model.ThinkingLevel.MEDIUM,
            maxVisibleProvider = { 3 },
            onApply = { _, _ -> },
            onCancel = {},
        )
        modelModal.handleInput("✨")
        modelModal.handleInput("\u007F")
        assertEquals("", modelModal.getQuery())
    }

    @Test
    fun expandedThinkingWrapsLongLinesAndToolSpinnerTickReusesBodyLines() {
        val longThought = "Inspecting " + "architecture-detail ".repeat(10)
        val asst = AssistantMessageComponent(
            AssistantMessage(
                content = listOf(ThinkingContent(longThought), TextContent("Done.")),
                api = KnownApi.FAUX,
                provider = "openai",
                model = "gpt-5.4",
                stopReason = StopReason.STOP,
            ),
            showThinking = true,
        )
        val rendered = asst.render(48)
        val thoughtLines = rendered.filter {
            val plain = stripAnsi(it)
            "Inspecting" in plain || "architecture-detail" in plain
        }
        assertTrue(thoughtLines.size >= 4, "Expanded long thinking line must wrap instead of clipping to 1 line: $thoughtLines")
        assertTrue(rendered.all { visibleWidth(it) <= 48 })

        // Narrow terminal with >20 thinking lines (both expanded & collapsed) must never overflow width 36
        val manyThoughts = (1..30).joinToString("\n") { "Thought line $it with some explanation text" }
        val narrowAsst = AssistantMessageComponent(
            AssistantMessage(
                content = listOf(ThinkingContent(manyThoughts), TextContent("Ok.")),
                api = KnownApi.FAUX,
                provider = "openai",
                model = "gpt-5.4",
                stopReason = StopReason.STOP,
            ),
            showThinking = true,
        )
        assertTrue(narrowAsst.render(36).all { visibleWidth(it) <= 36 }, "Expanded thinking overflowed narrow width 36")
        narrowAsst.setShowThinking(false)
        assertTrue(narrowAsst.render(36).all { visibleWidth(it) <= 36 }, "Collapsed thinking overflowed narrow width 36")

        val tool = ToolExecutionComponent(
            toolCallId = "t-1",
            toolName = "read",
            args = buildJsonObject { put("path", "App.kt") },
            expanded = true,
        )
        tool.updatePartial(AgentToolResult(listOf(TextContent((1..100).joinToString("\n") { "val x$it = $it" }))))
        val r1 = tool.render(80)
        tool.setSpinner("⠙", "0.5s")
        val r2 = tool.render(80)
        assertEquals(r1.size, r2.size)
        assertFalse(r1[0] == r2[0], "Header row must update on spinner tick")
        // All body lines must reuse exact cached String references (zero body re-render / re-wrap!)
        for (i in 1 until r1.size) {
            assertSame(r1[i], r2[i], "Spinner tick must reuse cached body line $i without re-wrapping")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun parallelToolExecutionKeepsRemainingToolActiveWhenFirstFinishes() = runTest {
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val toolA = object : AgentTool {
            override val name = "tool_a"
            override val label = "tool_a"
            override val description = "a"
            override val parameters = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                gateA.await()
                return AgentToolResult(listOf(TextContent("done-a")))
            }
        }
        val toolB = object : AgentTool {
            override val name = "tool_b"
            override val label = "tool_b"
            override val description = "b"
            override val parameters = schemaObject {}
            override suspend fun execute(toolCallId: String, params: JsonObject, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
                gateB.await()
                return AgentToolResult(listOf(TextContent("done-b")))
            }
        }

        var turn = 0
        val faux = FauxProvider(scope = this) { m, _, _ ->
            turn++
            if (turn == 1) {
                AssistantMessage(
                    content = listOf(
                        ToolCall("c1", "tool_a", JsonObject(emptyMap())),
                        ToolCall("c2", "tool_b", JsonObject(emptyMap())),
                    ),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                AssistantMessage(
                    content = listOf(TextContent("All parallel tools finished.")),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
                    stopReason = StopReason.STOP,
                )
            }
        }
        val fs = InMemoryFileSystem("/workspace")
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                customTools = listOf(toolA, toolB),
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                fs = fs,
            ),
        )
        val vt = VirtualTerminal(120, 30)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
            parentScope = this,
        )
        val job = async { mode.run() }
        advanceUntilIdle()

        vt.sendText("run both\r")
        advanceUntilIdle()
        assertTrue("+1 active" in vt.plainScreenText(), "Parallel tools should show active count:\n${vt.plainScreenText()}")

        // Complete tool_a while tool_b is still running -> status must stay "Running tool_b", NOT "Working..."
        gateA.complete(Unit)
        advanceUntilIdle()
        assertTrue("Running tool_b" in vt.plainScreenText(), "Remaining parallel tool must stay active in status:\n${vt.plainScreenText()}")

        gateB.complete(Unit)
        advanceUntilIdle()
        assertTrue("All parallel tools finished." in vt.plainScreenText())

        mode.requestExit(0)
        job.await()
        session.dispose()
    }
}
