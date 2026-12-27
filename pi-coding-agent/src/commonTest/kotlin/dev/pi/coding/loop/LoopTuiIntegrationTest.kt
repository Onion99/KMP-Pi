package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.coding.modes.interactive.InteractiveMode
import dev.pi.coding.modes.interactive.InteractiveModeOptions
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoopTuiIntegrationTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    @Test
    fun interactiveModeWideSplitRendersLoopLaneBarInspectorHudAndCompletesSlashLoop() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var stepNum = 0
        val faux = FauxProvider { model, _, _ ->
            stepNum++
            val verdict = if (stepNum >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$verdict","summary":"tui step $stepNum"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 45, output = 15, totalTokens = 60),
                stopReason = StopReason.STOP,
                timestamp = stepNum.toLong(),
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )

        val terminal = VirtualTerminal(columns = 128, rows = 36)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                showInspector = true,
                initialLoopSpec = "self",
                initialPrompt = "Polish TUI loop",
            ),
        )

        val uiJob = launch(Dispatchers.Default) {
            interactive.run()
        }

        withContext(Dispatchers.Default) {
            withTimeout(10_000L) {
                while (interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                    delay(25)
                }
            }
            // Allow final frame render
            delay(50)
            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
        }

        val snap = interactive.loopController.currentSnapshot()
        assertEquals(LoopRunStatus.COMPLETED, snap?.status)
        assertEquals(2, snap?.totalSteps)

        val screenText = terminal.plainScreenText()
        assertTrue("LOOP" in screenText, "Wide split screen must render LOOP section/bar:\n$screenText")
        assertTrue("0:Overview" in screenText, "LoopLaneBar must display 0:Overview tab:\n$screenText")
        assertTrue("DONE" in screenText, "Screen must reflect DONE verdict/status:\n$screenText")

        // Verify /loop status and /loop focus commands work cleanly
        interactive.loopController.handleSlashCommand("status")
        interactive.loopController.focusTrack("1")
        assertEquals("main", interactive.loopController.focusedTrack())
        interactive.loopController.focusOverview()
        assertEquals(null, interactive.loopController.focusedTrack())

        interactive.requestExit(0)
        uiJob.join()
        session.close()
    }

    @Test
    fun interactiveModeNarrowRegularModeRendersCompactLoopHudInFooter() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"DONE","summary":"quick finish"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )

        val terminal = VirtualTerminal(columns = 78, rows = 24)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.REGULAR,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                showInspector = false,
                initialLoopSpec = "parallel",
                initialPrompt = "Dual narrow test",
            ),
        )

        val uiJob = launch(Dispatchers.Default) { interactive.run() }

        withContext(Dispatchers.Default) {
            withTimeout(10_000L) {
                while (interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                    delay(25)
                }
            }
            delay(50)
            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
        }

        val snap = interactive.loopController.currentSnapshot()
        assertEquals(LoopRunStatus.COMPLETED, snap?.status)
        assertTrue(interactive.loopController.compactHudLine()?.contains("LOOP[") == true)

        interactive.requestExit(0)
        uiJob.join()
        session.close()
    }
}
