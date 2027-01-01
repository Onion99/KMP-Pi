package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.loop.LoopTuiController
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"tui step $stepNum"}</pik_loop_result>""")),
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
                initialLoopSpec = "ring",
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
        val dualPlan = LoopTestFixtures.parallelDual("Dual narrow test").copy(id = "dual-narrow")
        LoopRoleStore.savePlanJson(dualPlan, toProject = false, cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"quick finish"}</pik_loop_result>""")),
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
                initialLoopSpec = "dual-narrow",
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

    @Test
    fun focusedTrackViewportRendersLiveStreamingDeltasAndBoundsCompletedStepHistory() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val producerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val releaseStep1 = CompletableDeferred<Unit>()
        var stepNum = 0

        val streamFn: dev.pik.agent.StreamFn = { model, _, _ ->
            stepNum++
            val curStep = stepNum
            val verdict = if (curStep >= 6) "DONE" else "CONTINUE"
            val finalText = if (curStep == 1) {
                "LIVE_STREAM_TOKEN_ALPHA <pik_loop_result>{\"verdict\":\"$verdict\",\"summary\":\"step $curStep\"}</pik_loop_result>"
            } else {
                "<pik_loop_result>{\"verdict\":\"$verdict\",\"summary\":\"step $curStep\"}</pik_loop_result>"
            }
            val msg = AssistantMessage(
                content = listOf(TextContent(finalText)),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = curStep.toLong(),
            )
            val stream = AssistantMessageEventStream()
            val job = producerScope.launch {
                stream.send(AssistantMessageEvent.Start(msg))
                stream.send(AssistantMessageEvent.TextStart(0, msg))
                if (curStep == 1) {
                    stream.send(AssistantMessageEvent.TextDelta(0, "LIVE_STREAM_TOKEN_ALPHA ", msg))
                    releaseStep1.await()
                } else {
                    stream.send(AssistantMessageEvent.TextDelta(0, "step-$curStep ", msg))
                }
                stream.send(AssistantMessageEvent.TextEnd(0, finalText, msg))
                stream.send(AssistantMessageEvent.Done(StopReason.STOP, msg))
            }
            stream.attachJob(job)
            stream
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = streamFn,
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
                initialLoopSpec = "ring:coder",
                initialPrompt = "Verify live track streaming viewport",
            ),
        )

        val uiJob = launch(Dispatchers.Default) { interactive.run() }

        try {
            withContext(Dispatchers.Default) {
                // Wait until step 1's live streaming delta arrives in TrackViewBuffer
                withTimeout(10_000L) {
                    while (interactive.loopController.trackViewSnapshot("main")?.liveText?.contains("LIVE_STREAM_TOKEN_ALPHA") != true) {
                        delay(15)
                    }
                }
                // Switch focus to Track 1 and verify live streaming text appears on the real rendered screen!
                assertTrue(interactive.loopController.focusTrackByIndex(1))
                interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                val liveScreen = terminal.plainScreenText()
                assertTrue(
                    "LIVE_STREAM_TOKEN_ALPHA" in liveScreen,
                    "Focused track viewport must render live streaming StepSessionEvent deltas:\n$liveScreen",
                )

                // Release step 1 and let all 6 steps complete
                releaseStep1.complete(Unit)
                withTimeout(10_000L) {
                    while (interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                        delay(20)
                    }
                }
                delay(50)

                // Verify TrackViewBuffer strictly bounds expanded steps to K=3 and folds earlier steps cleanly
                val finalView = interactive.loopController.trackViewSnapshot("main")
                assertTrue(finalView != null, "Expected track view snapshot for main")
                assertEquals(LoopTuiController.MAX_EXPANDED_STEPS, finalView.expandedSteps.size)
                assertEquals(3, finalView.foldedSteps.size)

                // Switch back to Overview (0) and verify live Overview renders in-place
                interactive.loopController.focusOverview()
                interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                val overviewScreen = terminal.plainScreenText()
                assertTrue("Loop Overview" in overviewScreen, "Overview viewport must render live:\n$overviewScreen")
            }
        } finally {
            releaseStep1.complete(Unit)
            interactive.requestExit(0)
            uiJob.join()
            session.close()
            producerScope.cancel()
        }
    }
}
