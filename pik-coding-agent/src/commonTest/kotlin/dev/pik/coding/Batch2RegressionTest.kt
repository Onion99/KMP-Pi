package dev.pik.coding

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.Usage
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class Batch2RegressionTest {

    @Test
    fun assistantMessageComponentStreamsDirectDeltasMatchingFinalUpdate() {
        val emptyMsg = AssistantMessage(
            content = emptyList(),
            api = KnownApi.FAUX,
            provider = "faux",
            model = "faux-stream",
        )
        val comp = AssistantMessageComponent(emptyMsg, showThinking = true)

        val thinkFull = StringBuilder()
        val textFull = StringBuilder()
        val t0 = TimeSource.Monotonic.markNow()

        comp.startNextThinkingBlock()
        for (i in 1..500) {
            val line = "thought line $i\n"
            thinkFull.append(line)
            comp.appendThinkingDelta(line)
            if (i % 50 == 0) comp.render(90)
        }
        for (i in 1..500) {
            val delta = "- bullet $i: alpha | beta\n"
            textFull.append(delta)
            comp.appendTextDelta(delta)
            if (i % 25 == 0) comp.render(90)
        }
        val finalMsg = emptyMsg.copy(
            content = listOf(
                ThinkingContent(thinkFull.toString()),
                TextContent(textFull.toString()),
            ),
            stopReason = StopReason.STOP,
        )
        comp.update(finalMsg)
        val streamedRender = comp.render(90)
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds

        val freshRender = AssistantMessageComponent(finalMsg, showThinking = true).render(90)
        assertEquals(freshRender, streamedRender, "Direct delta streaming must render identically to final full render")
        assertTrue(
            streamedRender.any { "480 more thinking lines" in stripAnsi(it) },
            "Expected exact 480 hidden thinking lines count",
        )
        assertTrue(elapsedMs < 3_000L, "Streaming 1,000 deltas in AssistantMessageComponent must stay O(N), took ${elapsedMs}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeStreamsTextAndThinkingDeltasThroughVirtualTerminal() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val model = Model(
            id = "faux-stream",
            name = "Faux Stream",
            api = KnownApi.FAUX,
            provider = "faux",
            baseUrl = "https://faux.local",
            reasoning = true,
            contextWindow = 128_000,
            maxTokens = 8192,
        )
        val provider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(
                    ThinkingContent("Step 1: analyze\nStep 2: respond"),
                    TextContent("# Result\n\n- item 1 | ok\n- item 2 | done"),
                ),
                api = m.api,
                provider = m.provider,
                model = m.id,
                usage = Usage(input = 20, output = 30, totalTokens = 50),
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                noTools = true,
                enableMcp = false,
                settingsManager = SettingsManager.inMemory(),
                sessionManager = SessionManager.inMemory("/repo", fs),
                model = model,
                streamFn = provider::stream,
            ),
        )

        val terminal = VirtualTerminal(columns = 100, rows = 30)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.REGULAR,
                connectMcpOnStart = false,
                initialPrompt = "Test streaming",
            ),
            parentScope = this,
        )
        val runJob = async { interactive.run() }
        advanceUntilIdle()
        // Exit cleanly with Ctrl+D on empty editor
        terminal.sendInput("\u0004")
        advanceUntilIdle()
        val exitCode = runJob.await()
        assertEquals(0, exitCode)

        val rendered = terminal.getRenderedLines().joinToString("\n") { stripAnsi(it) }
        assertTrue("Step 1: analyze" in rendered, "Expected streamed thinking preview in terminal:\n$rendered")
        assertTrue("item 2 | done" in rendered, "Expected streamed markdown list in terminal:\n$rendered")
    }
}
