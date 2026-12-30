package dev.pik.coding

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.ExternalEditorException
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.prepareExternalEditorCommand
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.Text
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TuiCompletenessInteractiveTest {
    private fun testModel(id: String = "claude-sonnet-4-5", reasoning: Boolean = true) = Model(
        id = id,
        name = "Test $id",
        api = KnownApi.ANTHROPIC_MESSAGES,
        provider = "anthropic",
        baseUrl = "https://api.anthropic.com",
        reasoning = reasoning,
        contextWindow = 200_000,
        maxTokens = 8192,
    )

    private fun seedLongSession(fs: InMemoryFileSystem, turns: Int = 30): SessionManager {
        val sm = SessionManager.inMemory("/ws", fs)
        for (i in 1..turns) {
            sm.appendMessage(dev.pik.agent.AgentMessage.Llm(UserMessage("Turn #$i prompt", timestamp = i.toLong())))
            sm.appendMessage(
                dev.pik.agent.AgentMessage.Llm(
                    AssistantMessage(
                        content = listOf(TextContent("Reply #$i line one\nReply #$i line two")),
                        api = KnownApi.ANTHROPIC_MESSAGES,
                        provider = "anthropic",
                        model = "claude-sonnet-4-5",
                        usage = Usage(),
                        stopReason = StopReason.STOP,
                        timestamp = i.toLong(),
                    ),
                ),
            )
        }
        return sm
    }

    @Test
    fun scrollbarClickAndDragControlsFullscreenViewportAndSyncsMouseTracking() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem()
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = seedLongSession(fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val terminal = VirtualTerminal(columns = 126, rows = 26)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            assertTrue(terminal.mouseTrackingEnabled, "Fullscreen mode must enable terminal mouse tracking")
            val sv = assertNotNull(mode.scrollView)
            val sb = assertNotNull(mode.tui.getScrollbarRect(sv), "Overflowing transcript must expose scrollbar hit rect")
            val bottomTop = sv.getScrollTop()
            assertTrue(bottomTop > 10)

            // 1. Click top of scrollbar -> jumps directly to top (scrollTop = 0)
            val sbCol1 = sb.x + 1
            val sbTopRow1 = sb.y + 1
            terminal.sendInput("\u001B[<0;$sbCol1;${sbTopRow1}M")
            advanceUntilIdle()
            assertEquals(0, sv.getScrollTop(), "Clicking top of scrollbar must scroll to top")
            assertFalse(sv.isFollowingEnd())

            // 2. Drag to middle of scrollbar -> scrubs to middle
            val sbMidRow1 = sb.y + sb.height / 2 + 1
            terminal.sendInput("\u001B[<32;$sbCol1;${sbMidRow1}M")
            advanceUntilIdle()
            assertTrue(sv.getScrollTop() in 1 until bottomTop, "Dragging scrollbar must scrub proportionally (got ${sv.getScrollTop()})")

            // 3. Drag to bottom of scrollbar + release -> snaps to bottom and re-attaches follow-end
            val sbBotRow1 = sb.y + sb.height
            terminal.sendInput("\u001B[<32;$sbCol1;${sbBotRow1}M")
            terminal.sendInput("\u001B[<0;$sbCol1;${sbBotRow1}m")
            advanceUntilIdle()
            assertTrue(sv.isFollowingEnd(), "Dragging scrollbar to bottom must re-attach tail-follow")

            mode.requestExit(0)
            assertEquals(0, job.await())
            assertFalse(terminal.mouseTrackingEnabled)
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun modalsSupportBracketedPasteInlineEditingMouseClicksAndOutsideDismiss() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem()
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = seedLongSession(fs, turns = 6),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val terminal = VirtualTerminal(columns = 120, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // 1. Command Palette: bracketed paste filters cleanly, outside click dismisses
            terminal.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            assertTrue(mode.tui.hasOverlay())
            terminal.sendInput("${BRACKETED_PASTE_START}Theme: light${BRACKETED_PASTE_END}")
            advanceUntilIdle()
            assertTrue("Theme: light" in terminal.plainScreenText(), "Palette filter must accept bracketed paste")

            // Click outside overlay top-left corner (col=1, row=1) -> closes overlay cleanly
            val placement = assertNotNull(mode.tui.getTopOverlayPlacement())
            assertTrue(placement.rect.x > 0 && placement.rect.y > 0)
            terminal.sendInput("\u001B[<0;1;1M")
            advanceUntilIdle()
            assertFalse(mode.tui.hasOverlay(), "Clicking outside capturing overlay must close it")

            // 2. ConfirmModal: clicking [ Cancel ] resolves false without keyboard
            val confirmJob = async { session.uiContext.confirm("Proceed?", "Confirm action?") }
            advanceUntilIdle()
            val confirmPlace = assertNotNull(mode.tui.getTopOverlayPlacement())
            val screenLines = terminal.getRenderedLines().map { dev.pik.tui.util.stripAnsi(it) }
            val btnRowIdx = screenLines.indexOfFirst { "[ Cancel ]" in it }
            assertTrue(btnRowIdx >= 0)
            val cancelColIdx = screenLines[btnRowIdx].indexOf("[ Cancel ]") + 2
            terminal.sendInput("\u001B[<0;${cancelColIdx + 1};${btnRowIdx + 1}M")
            advanceUntilIdle()
            assertFalse(confirmJob.await(), "Clicking [ Cancel ] button must resolve confirm(false)")
            assertFalse(mode.tui.hasOverlay())
            assertTrue(confirmPlace.rect.width > 0)

            // 3. ModelSelectorModal: bracketed paste + Effort slider still works with Left/Right
            terminal.sendInput("\u000C") // Ctrl+L opens /model
            advanceUntilIdle()
            assertTrue(mode.tui.hasOverlay())
            terminal.sendInput("${BRACKETED_PASTE_START}claude${BRACKETED_PASTE_END}")
            advanceUntilIdle()
            assertTrue("claude" in terminal.plainScreenText())
            terminal.sendInput("\u001B[C") // Right arrow steps effort
            advanceUntilIdle()
            terminal.sendInput("\u001B[<0;1;1M") // Click outside closes model selector
            advanceUntilIdle()
            assertFalse(mode.tui.hasOverlay())

            // 4. Autocomplete wheel navigates without scrolling underlying transcript; click closes autocomplete
            val sv = assertNotNull(mode.scrollView)
            terminal.sendText("/he")
            advanceUntilIdle()
            assertTrue(mode.editor.isAutocompleteOpen())
            val scrollWhileAcOpen = sv.getScrollTop()
            terminal.sendInput("\u001B[<64;20;10M") // Wheel up while autocomplete open
            advanceUntilIdle()
            assertEquals(scrollWhileAcOpen, sv.getScrollTop(), "Wheel while autocomplete is open must not scroll transcript")
            assertTrue(sv.isFollowingEnd(), "Wheel while autocomplete is open must not detach transcript tail-follow")
            terminal.sendInput("\u001B[<0;20;5M") // Click outside closes autocomplete
            advanceUntilIdle()
            assertFalse(mode.editor.isAutocompleteOpen())

            // 5. Third-party overlay using tui.showOverlay directly blocks PgUp via capturesViewportInput
            mode.editor.clear()
            val scrollBeforeOverlay = sv.getScrollTop()
            val customOverlay = mode.tui.showOverlay(Text("Third-party modal"), OverlayOptions(nonCapturing = false))
            advanceUntilIdle()
            assertTrue(mode.tui.isViewportInputCaptured())
            terminal.sendInput("\u001B[5~") // PgUp must be blocked while capturing overlay is open
            advanceUntilIdle()
            assertEquals(scrollBeforeOverlay, sv.getScrollTop(), "Capturing overlay must prevent PgUp from scrolling transcript")
            customOverlay.hide()
            advanceUntilIdle()

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun hardwareCursorSettingPersistsAndExternalEditorDiagnosticsWork() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem()
            val settings = SettingsManager.inMemory(fs = fs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/ws", fs),
                    settingsManager = settings,
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val terminal = VirtualTerminal(columns = 100, rows = 26)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    showHardwareCursor = settings.getHardwareCursor(),
                    externalEditor = { throw ExternalEditorException("Could not start 'bad-ed'") },
                ),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            assertFalse(mode.tui.showHardwareCursor)

            // 1. Toggle hardwareCursor via Command Palette -> persists & updates TUI live
            terminal.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            terminal.sendText("Hardware Terminal Cursor")
            advanceUntilIdle()
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertTrue(mode.tui.showHardwareCursor, "Toggling hardware cursor must update TUI live")
            assertTrue(settings.getHardwareCursor(), "Toggling hardware cursor must persist in SettingsManager")

            // 2. External editor launch failure shows actionable error toast instead of generic cancel text
            terminal.sendInput("\u0007") // Ctrl+G
            advanceUntilIdle()
            val screen = terminal.plainScreenText()
            assertTrue("External editor error: Could not start 'bad-ed'" in screen, "External editor failure must surface diagnostic toast:\n$screen")

            // 3. prepareExternalEditorCommand auto-appends --wait for GUI editors & preserves quotes
            assertEquals(
                listOf("code", "--wait", "/tmp/a.md"),
                prepareExternalEditorCommand("code", "/tmp/a.md"),
            )
            assertEquals(
                listOf("code", "-w", "/tmp/a.md"),
                prepareExternalEditorCommand("code -w", "/tmp/a.md"),
            )
            assertEquals(
                listOf("C:\\Program Files\\Cursor\\cursor.exe", "--wait", "C:\\tmp\\a.md"),
                prepareExternalEditorCommand("\"C:\\Program Files\\Cursor\\cursor.exe\"", "C:\\tmp\\a.md"),
            )
            assertEquals(
                listOf("nvim", "-u", "NONE", "/tmp/a.md"),
                prepareExternalEditorCommand("nvim -u NONE", "/tmp/a.md"),
            )

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
