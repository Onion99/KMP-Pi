package dev.pik.tui

import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Editor
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.components.EditorKineticPalette
import dev.pik.tui.components.EditorTheme
import dev.pik.tui.components.Text
import dev.pik.tui.components.patchBorderLineWithKineticCells
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.SlashCommand
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.RgbColor
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.adaptAnsiColorsForSupport
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Cycle8TuiHardeningTest {

    @Test
    fun truncateToWidthPreservesPrefixWhenEllipsisExceedsMaxWidth() {
        assertEquals("ab", truncateToWidth("abcdef", maxWidth = 2, ellipsis = "..."))
        assertEquals("a", truncateToWidth("abcdef", maxWidth = 1, ellipsis = "..."))
        assertEquals("ab", truncateToWidth("abcdef", maxWidth = 2, ellipsis = "...", pad = true))
        assertEquals("你", truncateToWidth("你好世界", maxWidth = 2, ellipsis = "..."))
        assertEquals("ab…", truncateToWidth("abcdef", maxWidth = 3, ellipsis = "…"))
    }

    @Test
    fun adaptAnsiColorsElidesConsecutiveDuplicateDegradedColorsAndHandlesColonForms() {
        // 20 nearly identical truecolor grays that all degrade to the exact same ANSI-256 (239) & ANSI-16 (90) color
        val gradient = buildString {
            for (i in 0 until 20) {
                append(AnsiColors.fgRgb(78 + (i % 2), 78, 78))
                append('─')
            }
            append("\u001B[39m")
        }
        val d256 = adaptAnsiColorsForSupport(gradient, TerminalColorSupport.ANSI_256)
        assertEquals("─".repeat(20), stripAnsi(d256))
        assertFalse("38;2;" in d256)
        // Consecutive identical degraded 256-color SGRs collapse to a single color introducer
        val fg256Count = Regex("""\u001B\[38;5;\d+m""").findAll(d256).count()
        assertEquals(1, fg256Count, "Expected duplicate degraded 256-color codes to elide: $d256")

        val d16 = adaptAnsiColorsForSupport(gradient, TerminalColorSupport.ANSI_16)
        assertEquals("─".repeat(20), stripAnsi(d16))
        assertFalse("38;" in d16)
        val fg16Count = Regex("""\u001B\[(?:3[0-7]|9[0-7])m""").findAll(d16).count()
        assertEquals(1, fg16Count, "Expected duplicate degraded 16-color codes to elide: $d16")

        // Combined SGR & ITU T.416 colon syntax (`38:2:cs:r:g:b`, `38:5:n`)
        val colonLine = "\u001B[1;38:2:0:255:0:0;4mAlert\u001B[0m \u001B[38:5:196mRed\u001B[39m"
        val colon256 = adaptAnsiColorsForSupport(colonLine, TerminalColorSupport.ANSI_256)
        assertEquals("Alert Red", stripAnsi(colon256))
        assertTrue("\u001B[1;38;5;" in colon256 && ";4m" in colon256, "Unexpected colon256: $colon256")
        assertTrue("38;5;196m" in colon256, "Unexpected colon256 256-idx: $colon256")

        val colonNone = adaptAnsiColorsForSupport(colonLine, TerminalColorSupport.NONE)
        assertEquals("Alert Red", stripAnsi(colonNone))
        assertTrue("\u001B[1;4m" in colonNone, "Bold+underline must survive NO_COLOR: $colonNone")
        assertFalse("38;" in colonNone || "38:" in colonNone)
    }

    @Test
    fun patchBorderLineRestoresFgResetBordersAndSupportsSpacePatchedBottomBars() {
        val fgWrapBorder: (String) -> String = { "\u001B[38;2;48;56;72m$it\u001B[39m" }
        val plainRail = fgWrapBorder("──────────")
        val overlay = listOf(
            dev.pik.tui.components.KineticCellOverlay(
                col = 3,
                glyph = "═",
                fg = RgbColor(255, 214, 102),
                bold = true,
            ),
        )
        val patched = patchBorderLineWithKineticCells(plainRail, overlay, fgWrapBorder)
        assertEquals("───═──────", stripAnsi(patched))
        // After the patched cell's `\u001B[39m`, border color `\u001B[38;2;48;56;72m` must be restored
        val afterGlyph = patched.substringAfter("═")
        assertTrue("\u001B[38;2;48;56;72m" in afterGlyph, "Border color lost after kinetic patch: $patched")

        // Rail-less space bar (Watercolor bottom bar) patches spaces only when allowSpaceCells=true
        val spaceBar = "\u001B[48;2;234;228;220m   meta      \u001B[0m"
        val noSpacePatch = patchBorderLineWithKineticCells(spaceBar, overlay, fgWrapBorder, allowSpaceCells = false)
        assertEquals("   meta      ", stripAnsi(noSpacePatch))
        val spaceOverlay = listOf(
            dev.pik.tui.components.KineticCellOverlay(
                col = 9,
                glyph = "━",
                fg = RgbColor(182, 78, 99),
                bold = true,
            ),
        )
        val withSpacePatch = patchBorderLineWithKineticCells(spaceBar, spaceOverlay, fgWrapBorder, allowSpaceCells = true)
        assertTrue("━" in stripAnsi(withSpacePatch), "Expected Watercolor bottom tick on space cell: ${stripAnsi(withSpacePatch)}")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun editorHardwareCursorCacheInvalidationHairlineRecoilAndAutocompleteClick() = runTest {
        var nowMs = 1_000L
        val vt = VirtualTerminal(columns = 60, rows = 14, isTty = true)
        val tui = TUI(vt, TuiMode.FULLSCREEN, showHardwareCursor = false, scope = this)
        val horizonTheme = EditorTheme(
            borderStyle = BorderStyle.HORIZON,
            horizontalInset = 2,
            leftEdgeAccent = "\u001B[38;2;88;166;255m▏\u001B[39m  ",
            promptPrefix = "",
            surfaceBg = { "\u001B[48;2;22;28;39m$it\u001B[0m" },
            autocompleteAbove = true,
            kineticPalette = EditorKineticPalette.DARK.copy(surfaceBg = RgbColor(22, 28, 39)),
        )
        val editor = Editor(
            tui = tui,
            theme = horizonTheme,
            scope = this,
            placeholder = "Ask Pi...",
            inputFeedbackMode = EditorInputFeedbackMode.FULL,
            feedbackClockMs = { nowMs },
        ).apply { focused = true }

        // 1. Hairline left-edge recoil pulses `▏` without introducing banned thick bar `▎` or full `\u001B[0m` reset
        editor.handleInput("a")
        val typedRow = editor.render(60)[1]
        assertTrue("▏" in stripAnsi(typedRow), "Expected hairline left edge intact: ${stripAnsi(typedRow)}")
        assertFalse("▎" in stripAnsi(typedRow), "Banned thick bar must never appear in hairline mode")
        assertTrue("\u001B[1m" in typedRow, "Expected bold luminance pulse on hairline edge during keystrike")
        val beforeText = typedRow.substringBefore("a")
        assertFalse("\u001B[0m" in beforeText, "Hairline recoil must use \\u001B[22m\\u001B[39m instead of resetting outer surfaceBg: $beforeText")

        // 2. Deleting the last char suppresses placeholder during active firework, then restores it on settle
        editor.handleInput("\u007F")
        assertTrue(editor.activeInputFeedbackParticles() > 0)
        val burstRow = stripAnsi(editor.render(60)[1])
        assertFalse("Ask Pi..." in burstRow, "Placeholder should not snap over active final-char firework: $burstRow")
        nowMs += 450L
        assertFalse(editor.stepInputFeedback(nowMs))
        val settledRow = stripAnsi(editor.render(60)[1])
        assertTrue("Ask Pi..." in settledRow, "Placeholder must restore cleanly after firework settles: $settledRow")

        // 3. Toggling tui.showHardwareCursor invalidates Editor render cache automatically
        editor.handleInput("x")
        val softFrame = editor.render(60)[1]
        assertTrue("█" in stripAnsi(softFrame), "Software cursor mode should render kinetic block")
        tui.showHardwareCursor = true
        val hwFrame = editor.render(60)[1]
        assertFalse("█" in stripAnsi(hwFrame), "Hardware cursor toggle must invalidate cached Editor frame: ${stripAnsi(hwFrame)}")

        // 4. Autocomplete mouse click selects & applies the clicked slash command
        editor.setAutocompleteProvider(
            CombinedAutocompleteProvider(
                commandsProvider = {
                    listOf(
                        SlashCommand("model", "Switch model"),
                        SlashCommand("theme", "Switch theme"),
                        SlashCommand("tree", "Browse tree"),
                    )
                },
            ),
        )
        editor.setText("/")
        editor.triggerAutocomplete(force = true)
        advanceUntilIdle()
        assertTrue(editor.isAutocompleteOpen())
        val renderedWithAc = editor.render(60)
        assertTrue(renderedWithAc.size >= 6)
        // Row 1 inside autocompleteAbove corresponds to the 2nd command (`/theme`)
        assertTrue(editor.handleAutocompleteClick(editorLocalRow = 1, screenCol = 6))
        assertEquals("/theme ", editor.getText())
        assertFalse(editor.isAutocompleteOpen())
        tui.stop()
    }

    @Test
    fun boxInvalidatesWhenCustomBorderLambdasChange() {
        val box = Box(bordered = true, borderStyle = BorderStyle.HORIZON, topBorderFn = { w, _, _ -> "A".repeat(w) })
        box.addChild(Text("body"))
        val first = box.render(12)
        assertEquals("AAAAAAAAAAAA", stripAnsi(first[0]))

        box.topBorderFn = { w, _, _ -> "B".repeat(w) }
        val second = box.render(12)
        assertEquals("BBBBBBBBBBBB", stripAnsi(second[0]))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun boxedEditorAutocompleteClickAcceptsCol0AndTuiReportsExactComponentPlacement() = runTest {
        val vt = VirtualTerminal(columns = 60, rows = 12, isTty = true)
        val tui = TUI(vt, TuiMode.FULLSCREEN, scope = this)
        val boxedTheme = EditorTheme(
            borderStyle = BorderStyle.ROUNDED,
            promptPrefix = "› ",
            surfaceBg = { "\u001B[48;2;22;28;39m$it\u001B[0m" },
            autocompleteAbove = true,
            autocompleteBg = { "\u001B[48;2;28;37;54m$it\u001B[0m" },
        )
        val editor = Editor(tui = tui, theme = boxedTheme, scope = this).apply {
            focused = true
            setAutocompleteProvider(
                CombinedAutocompleteProvider(
                    commandsProvider = {
                        listOf(
                            SlashCommand("model", "Switch model"),
                            SlashCommand("theme", "Switch theme"),
                        )
                    },
                ),
            )
        }
        val topSpacer = Text("line1\nline2\nline3\nline4")
        val root = dev.pik.tui.components.VStack().apply {
            add(topSpacer, minSize = 4, shrink = 0.0)
            add(editor, shrink = 1.0)
        }
        tui.setLayoutRoot(root)
        tui.setFocus(editor)
        tui.start()
        editor.setText("/")
        editor.triggerAutocomplete(force = true)
        advanceUntilIdle()
        tui.renderNow()

        val placement = tui.getComponentPlacement(editor)
        assertTrue(placement != null, "Expected exact fullscreen ComponentPlacement for editor")
        assertEquals(4, placement.rect.y, "Editor should start directly below 4-row topSpacer")
        // Click at screenCol = 0 on the 2nd command (`/theme`) inside ROUNDED boxed autocomplete
        assertTrue(editor.handleAutocompleteClick(editorLocalRow = 1, screenCol = 0))
        assertEquals("/theme ", editor.getText())
        tui.stop()
    }
}
