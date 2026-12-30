package dev.pik.coding

import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.resolveEffectiveInputFeedbackMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InputFeedbackInteractiveTest {

    private val testModel = Model(
        id = "test-model",
        name = "Test Model",
        api = KnownApi.FAUX,
        provider = "test",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 64_000,
        maxTokens = 4096,
    )

    @Test
    fun settingsManagerPersistsAndSanitizesInputFeedbackAndHonorsReducedMotion() {
        val fs = InMemoryFileSystem("/work")
        val sm = SettingsManager.load("/work", "/agent", fs)
        assertEquals("full", sm.getInputFeedback())

        sm.setInputFeedback("subtle")
        sm.saveGlobal()
        val reloaded = SettingsManager.load("/work", "/agent", fs)
        assertEquals("subtle", reloaded.getInputFeedback())

        reloaded.setInputFeedback("off")
        reloaded.saveGlobal()
        assertEquals("off", SettingsManager.load("/work", "/agent", fs).getInputFeedback())

        // Invalid values sanitize gracefully back to "full"
        reloaded.setInputFeedback("garbage")
        assertEquals("full", reloaded.getInputFeedback())

        // Reduced-motion, dumb TERM, and non-TTY overrides force OFF
        assertEquals(EditorInputFeedbackMode.OFF, resolveEffectiveInputFeedbackMode("full", reducedMotionEnv = "1", termEnv = "xterm-256color", isTty = true))
        assertEquals(EditorInputFeedbackMode.OFF, resolveEffectiveInputFeedbackMode("full", reducedMotionEnv = "true", termEnv = "xterm-256color", isTty = true))
        assertEquals(EditorInputFeedbackMode.OFF, resolveEffectiveInputFeedbackMode("full", reducedMotionEnv = null, termEnv = "dumb", isTty = true))
        assertEquals(EditorInputFeedbackMode.OFF, resolveEffectiveInputFeedbackMode("full", reducedMotionEnv = null, termEnv = "xterm-256color", isTty = false))
        assertEquals(EditorInputFeedbackMode.SUBTLE, resolveEffectiveInputFeedbackMode("subtle", reducedMotionEnv = null, termEnv = "xterm-256color", isTty = true))
        assertEquals(EditorInputFeedbackMode.FULL, resolveEffectiveInputFeedbackMode("full", reducedMotionEnv = null, termEnv = "xterm-256color", isTty = true))
    }

    @Test
    fun interactiveModeWiresKineticFeedbackSettingsThemeAndCtrlCClear() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val darkPal = InteractiveTheme.editorKineticPalette(isBashMode = false)
            val bashPal = InteractiveTheme.editorKineticPalette(isBashMode = true)
            assertNotEquals(darkPal.accent, bashPal.accent, "!bash mode should shift ballistic accent palette")

            InteractiveTheme.applyTheme(PikThemePalettes.LIGHT)
            val lightPal = InteractiveTheme.editorKineticPalette(isBashMode = false)
            assertNotEquals(darkPal.hot, lightPal.hot, "Light theme must use high-contrast kinetic palette")

            InteractiveTheme.applyTheme(PikThemePalettes.DARK)

            var fakeNow = 2_000L
            val fs = InMemoryFileSystem("/work")
            val sm = SettingsManager.load("/work", "/agent", fs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/work",
                    agentDir = "/agent",
                    model = testModel,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/work", fs),
                    settingsManager = sm,
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val vt = VirtualTerminal(columns = 120, rows = 28, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    inputFeedback = EditorInputFeedbackMode.FULL,
                    nowMs = { fakeNow },
                ),
                parentScope = this,
            )
            val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }

            // Typing triggers kinetic feedback + bullet jump cursor without changing layout height
            vt.sendInput("h")
            assertTrue(mode.editor.isInputFeedbackActive())
            assertTrue(mode.editor.activeInputFeedbackParticles() > 0)
            assertTrue("h" in vt.plainScreenText())

            // Ctrl+C clear on non-empty editor triggers firework barrage cleanly
            vt.sendInput("i")
            fakeNow += 32L
            vt.sendInput("\u0003") // Ctrl+C clears editor with firework feedback
            assertTrue(mode.editor.isEmpty())
            assertTrue(mode.editor.activeInputFeedbackParticles() > 0, "Ctrl+C clear should fire celebratory firework")

            // Opening a modal (Ctrl+K on empty editor) immediately resets transient editor particles
            vt.sendInput("\u000B") // Ctrl+K Command Palette
            assertFalse(mode.editor.isInputFeedbackActive(), "Opening modal must clear transient editor sparks immediately")
            vt.sendInput("\u001B") // Close Command Palette

            // Open /settings and verify "Input feedback" item is present and interactive
            mode.editor.setText("/settings")
            vt.sendInput("\r")
            assertTrue("Input feedback" in vt.plainScreenText(), "Settings modal must expose Input feedback toggle:\n${vt.plainScreenText()}")
            vt.sendInput("\u001B") // Close settings

            // Settle cleanly with 0 ghost particles
            fakeNow += 600L
            assertFalse(mode.editor.stepInputFeedback(fakeNow))
            mode.tui.renderNow()
            assertEquals(0, mode.editor.activeInputFeedbackParticles())
            val plain = vt.getRenderedLines().joinToString("\n") { stripAnsi(it) }
            assertFalse("✸" in plain || "✦" in plain)

            mode.requestExit(0)
            assertEquals(0, job.await())
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
