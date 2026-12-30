package dev.pik.tui

import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Editor
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.components.EditorKineticPalette
import dev.pik.tui.components.EditorTheme
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_END
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EditorKineticEffectsTest {

    private fun containsBraille(s: String): Boolean = s.any { it.code in 0x2800..0x28FF }

    private fun boxedTheme(palette: EditorKineticPalette = EditorKineticPalette.DARK): EditorTheme = EditorTheme(
        borderStyle = BorderStyle.ROUNDED,
        promptPrefix = AnsiColors.bold("›") + " ",
        surfaceBg = { row -> AnsiColors.bgHex("#181E29") + row + AnsiColors.RESET },
        kineticPalette = palette,
    )

    @Test
    fun typingProducesBulletJumpCursorMuzzleJetInlineBounceAndCleanSettle() = runTest {
        var nowMs = 1_000L
        val vt = VirtualTerminal(columns = 60, rows = 12, isTty = true)
        val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
        val editor = Editor(
            tui = tui,
            theme = boxedTheme(),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }

        // Programmatic setText must remain calm and idle
        editor.setText("pi")
        assertFalse(editor.isInputFeedbackActive())
        assertEquals(0, editor.activeInputFeedbackParticles())

        val width = 60
        // Type '!' at t=0ms
        editor.handleInput("!")
        assertTrue(editor.isInputFeedbackActive())
        assertTrue(editor.activeInputFeedbackParticles() >= 2, "Expected inline bullet + top casing particles")

        val f0 = editor.render(width)
        assertEquals(3, f0.size, "Boxed single-line editor height must remain strictly 3 rows")
        val f0Top = stripAnsi(f0[0])
        val f0Mid = stripAnsi(f0[1])
        val f0Bot = stripAnsi(f0[2])
        assertTrue("▸" in f0Mid, "Expected prompt recoil and/or muzzle jet at t=0ms: $f0Mid")
        assertTrue("█" in f0Mid, "Expected launch cursor block at t=0ms: $f0Mid")
        assertTrue("▁" in f0Top, "Expected ceiling tap on top border at t=0ms: $f0Top")
        assertTrue("━" in f0Bot, "Expected floor tick on bottom border at t=0ms: $f0Bot")
        // Verify exact CURSOR_MARKER column: "│ " (2) + "▸ " (2) + "pi!" (3) = 7
        val markerIdx = f0[1].indexOf(CURSOR_MARKER)
        assertTrue(markerIdx >= 0)
        assertEquals(7, visibleWidth(f0[1].substring(0, markerIdx)), "CURSOR_MARKER column must stay exact")

        // t=48ms -> airborne upper-half jump cursor '▀'
        nowMs += 48L
        assertTrue(editor.stepInputFeedback(nowMs))
        val f48Mid = stripAnsi(editor.render(width)[1])
        assertTrue("▀" in f48Mid || "▔" in f48Mid, "Expected airborne upper-block cursor at t=48ms: $f48Mid")

        // t=96ms -> landing squash '▃'/'▄' + inline Braille bullet hopping ahead on text row
        nowMs += 48L
        assertTrue(editor.stepInputFeedback(nowMs))
        val f96 = editor.render(width)
        val f96Mid = stripAnsi(f96[1])
        assertTrue("▃" in f96Mid || "▄" in f96Mid, "Expected squashed landing cursor at t=96ms: $f96Mid")
        assertTrue(containsBraille(f96Mid), "Expected inline Braille bouncing bullet ahead of cursor at t=96ms: $f96Mid")

        // t=144ms -> second rebound '▀' + bullet still traveling right
        nowMs += 48L
        assertTrue(editor.stepInputFeedback(nowMs))
        val f144Mid = stripAnsi(editor.render(width)[1])
        assertTrue("▀" in f144Mid || "▇" in f144Mid, "Expected rebound cursor at t=144ms: $f144Mid")

        // t=360ms -> completely settled to 0 particles and matches fresh static editor byte-for-byte
        nowMs += 216L
        assertFalse(editor.stepInputFeedback(nowMs))
        assertEquals(0, editor.activeInputFeedbackParticles())
        val settled = editor.render(width)
        val settledAgain = editor.render(width)
        assertSame(settled, settledAgain, "Settled idle Editor must reuse cached render List reference")

        val fresh = Editor(
            tui = tui,
            theme = boxedTheme(),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.OFF,
        ).apply {
            focused = true
            setText("pi!")
        }
        assertEquals(fresh.render(width), settled, "Settled frames must restore every cell identically to baseline")
        tui.stop()
    }

    @Test
    fun backspaceAndWordKillProduceMultiRowFireworksAndCleanRestore() = runTest {
        var nowMs = 5_000L
        val editor = Editor(
            theme = boxedTheme(),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }

        val width = 60
        editor.setText("hello world")
        editor.handleInput("\u007F") // Backspace deletes 'd'
        assertEquals("hello worl", editor.getText())
        assertTrue(editor.isInputFeedbackActive())
        assertTrue(editor.activeInputFeedbackParticles() >= 10, "Single backspace should spawn radial firework sparks")

        // t=0ms: ignition core '✸' + delete prompt recoil '‹' + border flash '═'
        val f0 = editor.render(width)
        assertTrue("═" in stripAnsi(f0[0]), "Expected top border blast flash at t=0ms: ${stripAnsi(f0[0])}")
        assertTrue("‹" in stripAnsi(f0[1]) && "✸" in stripAnsi(f0[1]), "Expected delete recoil + core flash: ${stripAnsi(f0[1])}")

        // t=48ms: starburst star glyphs '✦'/'✳'/'⋆'
        nowMs += 48L
        assertTrue(editor.stepInputFeedback(nowMs))
        val f48Mid = stripAnsi(editor.render(width)[1])
        assertTrue("✦" in f48Mid || "✳" in f48Mid || "⋆" in f48Mid, "Expected firework starburst glyphs at t=48ms: $f48Mid")

        // t=112ms: cursor blast recoil '▂' + radial Braille sparks spanning top/mid/bottom rows
        nowMs += 64L
        assertTrue(editor.stepInputFeedback(nowMs))
        val f112 = editor.render(width)
        val pTop = stripAnsi(f112[0])
        val pMid = stripAnsi(f112[1])
        val pBot = stripAnsi(f112[2])
        assertTrue("▂" in pMid, "Expected cursor blast recoil '▂' at t=112ms: $pMid")
        assertTrue(containsBraille(pMid), "Expected firework sparks on text row at t=112ms: $pMid")
        assertTrue(containsBraille(pTop) || containsBraille(pBot), "Expected radial sparks on top/bottom borders: top=$pTop bot=$pBot")

        // t=450ms: fully settled and matches fresh idle state
        nowMs += 338L
        assertFalse(editor.stepInputFeedback(nowMs))
        assertEquals(0, editor.activeInputFeedbackParticles())
        val settledSingle = editor.render(width)

        // Ctrl+W word kill barrage ("hello firework" -> "hello ")
        editor.setText("hello firework")
        nowMs += 100L
        editor.handleInput("\u0017") // Ctrl+W
        assertEquals("hello ", editor.getText())
        val burstParticles = editor.activeInputFeedbackParticles()
        assertTrue(burstParticles >= 24, "Ctrl+W word kill should trigger multi-node firework barrage, got $burstParticles")
        assertTrue(burstParticles <= 48, "Particle pool cap must stay bounded <= 48, got $burstParticles")
        val fWord0 = stripAnsi(editor.render(width)[1])
        assertTrue(fWord0.count { it == '✸' } >= 2, "Multi-node word-kill should ignite multiple cores: $fWord0")

        nowMs += 450L
        assertFalse(editor.stepInputFeedback(nowMs))
        assertEquals(0, editor.activeInputFeedbackParticles())
        assertTrue(settledSingle.all { visibleWidth(it) <= width })
    }

    @Test
    fun hardInvariantsHoldAcrossEmptyBackspacePasteCjkStatusToastHardwareCursorAndNoColor() = runTest {
        var nowMs = 10_000L
        val editor = Editor(
            theme = boxedTheme(),
            scope = this,
            placeholder = "Type here...",
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }

        // 1. Empty-editor Backspace MUST NOT spawn fake firework particles
        editor.handleInput("\u007F")
        assertEquals(0, editor.activeInputFeedbackParticles(), "Empty backspace must spawn 0 firework particles")
        val emptyRender = stripAnsi(editor.render(50)[1])
        assertFalse("✸" in emptyRender || "✦" in emptyRender, "Empty backspace must never show firework core: $emptyRender")
        assertTrue("·" in emptyRender, "Empty backspace should emit only subtle muted bump: $emptyRender")

        // 2. Bracketed paste (200 chars) MUST NOT spawn a 200-bullet particle storm
        nowMs += 200L
        editor.handleInput("\u001B[200~" + "a".repeat(200) + "\u001B[201~")
        assertEquals(0, editor.activeInputFeedbackParticles(), "Bracketed paste must not spam per-char bullets")

        // 3. Rapid type + immediate reversal + high combo stays bounded and preserves exact text truth
        editor.setText("")
        for (ch in "fastburst") {
            editor.handleInput(ch.toString())
            nowMs += 32L
            editor.stepInputFeedback(nowMs)
        }
        repeat(4) {
            editor.handleInput("\u007F")
            nowMs += 24L
            editor.stepInputFeedback(nowMs)
        }
        editor.handleInput("!")
        assertEquals("fastb!", editor.getText())
        assertTrue(editor.activeInputFeedbackParticles() <= 48)

        // 4. Embedded top-border status/toast text is NEVER overwritten by kinetic ripples/sparks
        editor.setEmbeddedStatus("ToastInBorder")
        editor.handleInput("x")
        assertTrue("ToastInBorder" in stripAnsi(editor.render(60)[0]), "Embedded status text must stay intact during typing")
        editor.handleInput("\u007F")
        assertTrue("ToastInBorder" in stripAnsi(editor.render(60)[0]), "Embedded status text must stay intact during firework")
        editor.setEmbeddedStatus(null)

        // 5. CJK & Emoji surrogate safety + exact CURSOR_MARKER width + narrow widths 1..10
        editor.setText("奶龙")
        editor.handleInput("🚀")
        assertEquals("奶龙🚀", editor.getText())
        val cjkRow = editor.render(50)[1]
        val cjkMarkerIdx = cjkRow.indexOf(CURSOR_MARKER)
        assertTrue(cjkMarkerIdx >= 0)
        // "│ " (2) + "▸ " (2) + "奶龙🚀" (6) = 10
        assertEquals(10, visibleWidth(cjkRow.substring(0, cjkMarkerIdx)))
        for (w in 1..10) {
            val narrow = editor.render(w)
            assertTrue(narrow.all { visibleWidth(it) <= w }, "Kinetic editor overflowed narrow width $w")
        }
        editor.handleInput("\u007F")
        assertEquals("奶龙", editor.getText(), "Backspace must delete entire emoji surrogate pair cleanly")

        // 6. Hardware cursor mode keeps CURSOR_MARKER clean without forcing kinetic block glyph into fake cursor
        val vtHw = VirtualTerminal(columns = 50, rows = 10, isTty = true)
        val tuiHw = TUI(vtHw, mode = TuiMode.FULLSCREEN, showHardwareCursor = true, scope = this)
        val hwEditor = Editor(
            tui = tuiHw,
            theme = boxedTheme(),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }
        tuiHw.setLayoutRoot(hwEditor)
        tuiHw.setFocus(hwEditor)
        tuiHw.start()
        hwEditor.handleInput("z")
        nowMs += 48L
        hwEditor.stepInputFeedback(nowMs)
        tuiHw.renderNow()
        val hwFrame = vtHw.writes.last()
        assertTrue("\u001B[?25h" in hwFrame, "Hardware cursor must stay visible")
        assertFalse("▀" in stripAnsi(vtHw.getRenderedLines()[1]), "Hardware cursor mode must not inject competing block glyph")
        tuiHw.stop()

        // 7. NO_COLOR terminal strips color codes cleanly while preserving shape/motion glyphs
        val vtNoColor = VirtualTerminal(columns = 50, rows = 10, isTty = true, colorSupport = TerminalColorSupport.NONE)
        val tuiNoColor = TUI(vtNoColor, mode = TuiMode.FULLSCREEN, scope = this)
        val ncEditor = Editor(
            tui = tuiNoColor,
            theme = boxedTheme(),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }
        tuiNoColor.setLayoutRoot(ncEditor)
        tuiNoColor.setFocus(ncEditor)
        tuiNoColor.start()
        ncEditor.handleInput("a")
        nowMs += 48L
        ncEditor.stepInputFeedback(nowMs)
        tuiNoColor.renderNow()
        val ncLines = vtNoColor.getRenderedLines()
        assertTrue(ncLines.none { "\u001B[38;" in it || "\u001B[48;" in it }, "NO_COLOR must strip all RGB/256 color codes")
        assertTrue("▀" in stripAnsi(ncLines[1]) || "▔" in stripAnsi(ncLines[1]), "NO_COLOR must retain shape-based jump cursor")
        tuiNoColor.stop()

        // 8. OFF mode produces zero kinetic state and preserves markers identically
        val offEditor = Editor(
            theme = boxedTheme(EditorKineticPalette.LIGHT),
            scope = this,
            inputFeedbackMode = EditorInputFeedbackMode.OFF,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }
        offEditor.handleInput("k")
        assertFalse(offEditor.isInputFeedbackActive())
        assertEquals(0, offEditor.activeInputFeedbackParticles())
        val offLines = offEditor.render(40)
        assertTrue(FAKE_CURSOR_START in offLines[1] && FAKE_CURSOR_END in offLines[1])
        assertNotEquals("", offLines[1])
    }
}
