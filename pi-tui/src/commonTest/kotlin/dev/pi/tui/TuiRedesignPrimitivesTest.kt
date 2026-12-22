package dev.pi.tui

import dev.pi.tui.components.BorderStyle
import dev.pi.tui.components.Box
import dev.pi.tui.components.Editor
import dev.pi.tui.components.EditorTheme
import dev.pi.tui.components.HStack
import dev.pi.tui.components.Markdown
import dev.pi.tui.components.MarkdownTheme
import dev.pi.tui.components.ScrollFollow
import dev.pi.tui.components.ScrollView
import dev.pi.tui.components.SettingsItem
import dev.pi.tui.components.SettingsList
import dev.pi.tui.components.SettingsListTheme
import dev.pi.tui.components.Text
import dev.pi.tui.core.SizedComponent
import dev.pi.tui.core.renderLayoutFrame
import dev.pi.tui.input.AutocompleteItem
import dev.pi.tui.input.CombinedAutocompleteProvider
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.SlashCommand
import dev.pi.tui.input.TUI_DEFAULT_KEYBINDINGS
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TuiRedesignPrimitivesTest {

    @Test
    fun roundedBoxWithEmbeddedTitlesAndResponsiveHStackSizedComponentWork() {
        val box = Box(
            paddingX = 1,
            bordered = true,
            borderStyle = BorderStyle.ROUNDED,
            title = "Model Picker",
            titleRight = "3/10",
        ).apply {
            addChild(Text("Row 1"))
        }
        val lines = box.render(40)
        assertEquals(3, lines.size)
        val plainTop = stripAnsi(lines.first())
        val plainBottom = stripAnsi(lines.last())
        assertTrue(plainTop.startsWith("╭") && plainTop.endsWith("╮"), plainTop)
        assertTrue("Model Picker" in plainTop && "3/10" in plainTop, plainTop)
        assertTrue(plainBottom.startsWith("╰") && plainBottom.endsWith("╯"), plainBottom)
        assertTrue(lines.all { visibleWidth(it) <= 40 })

        var capturedHeight = -1
        val rightPane = object : SizedComponent {
            override fun render(width: Int): List<String> = render(width, 1)
            override fun render(width: Int, height: Int): List<String> {
                capturedHeight = height
                return List(height) { r -> "│ R$r" }
            }
        }
        val split = HStack(gap = 0).apply {
            add(Text("Left"), basis = 0, grow = 1.0)
            add(rightPane, basis = 20, grow = 0.0, shrink = 0.0, visible = { w, _ -> w >= 60 })
        }

        val wide = renderLayoutFrame(split, width = 80, height = 10)
        assertEquals(10, capturedHeight)
        assertTrue(wide.lines.first().contains("│ R0"))

        capturedHeight = -1
        val narrow = renderLayoutFrame(split, width = 50, height = 10)
        assertEquals(-1, capturedHeight, "Right pane must not render below responsive breakpoint")
        assertFalse(narrow.lines.first().contains("│ R0"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun editorShowsFocusedPlaceholderSupportsRoundedAutocompleteAboveAndKeybindingReload() = runTest {
        var submitted: String? = null
        val editor = Editor(
            theme = EditorTheme(
                borderStyle = BorderStyle.ROUNDED,
                promptPrefix = "› ",
                autocompleteAbove = true,
            ),
            scope = this,
            placeholder = "Ask Pi anything...",
            onSubmit = { submitted = it },
        )
        editor.focused = true
        editor.setAutocompleteProvider(
            CombinedAutocompleteProvider(
                commandsProvider = { listOf(SlashCommand("model", "Switch model")) },
            ),
        )

        // Focused empty editor still renders placeholder visibly
        val emptyLines = editor.render(60)
        val plainEmpty = emptyLines.joinToString("\n") { stripAnsi(it) }
        assertTrue("Ask Pi anything..." in plainEmpty, "Focused empty editor must render placeholder:\n$plainEmpty")
        assertTrue(stripAnsi(emptyLines.first()).startsWith("╭"))
        assertTrue(stripAnsi(emptyLines.last()).startsWith("╰"))
        assertTrue(emptyLines.all { visibleWidth(it) <= 60 })

        // Autocomplete renders ABOVE the top rounded border when autocompleteAbove = true
        editor.handleInput("/")
        editor.handleInput("m")
        advanceUntilIdle()
        assertTrue(editor.isAutocompleteOpen())
        val acLines = editor.render(60).map { stripAnsi(it) }
        val modelIdx = acLines.indexOfFirst { "/model" in it }
        val topBorderIdx = acLines.indexOfFirst { it.startsWith("╭") }
        assertTrue(modelIdx in 0 until topBorderIdx, "Expected autocomplete above top border:\n${acLines.joinToString("\n")}")

        // Live keybinding reload via setKeybindings changes submit key
        editor.closeAutocomplete()
        editor.setText("hello")
        val customKb = KeybindingsManager(
            defaults = TUI_DEFAULT_KEYBINDINGS,
            overrides = mapOf("tui.editor.submit" to listOf("ctrl+enter")),
        )
        editor.setKeybindings(customKb)
        editor.handleInput("\r") // default enter should no longer submit
        assertEquals(null, submitted)
        editor.handleInput("\u001B[13;5u") // ctrl+enter submits
        assertEquals("hello", submitted)
    }

    @Test
    fun scrollViewReportsDetachedScrollStateAndMarkdownCustomCodeBlocksStreamIdentically() {
        val sv = ScrollView(Text((1..40).joinToString("\n") { "line $it" }), follow = ScrollFollow.END)
        renderLayoutFrame(sv, width = 40, height = 10)
        assertTrue(sv.isFollowingEnd())
        assertEquals(0, sv.getLinesBelowViewport())

        sv.scrollBy(-12)
        renderLayoutFrame(sv, width = 40, height = 10)
        assertFalse(sv.isFollowingEnd())
        assertEquals(12, sv.getLinesBelowViewport())

        sv.scrollToEnd()
        renderLayoutFrame(sv, width = 40, height = 10)
        assertTrue(sv.isFollowingEnd())
        assertEquals(0, sv.getLinesBelowViewport())

        // Custom framed code block streaming parity (bit-for-bit match with fresh render)
        val theme = MarkdownTheme(
            codeBlockHeader = { lang, w -> "╭─ $lang " + "─".repeat((w - lang.length - 4).coerceAtLeast(1)) },
            codeBlockFooter = { w -> "╰" + "─".repeat((w - 1).coerceAtLeast(1)) },
            codeBlockLinePrefix = { "│" },
            codeBlockLineBg = { line, w -> " $line" },
        )
        val chunks = listOf("```kotlin\n", "val a = 1\n", "val b = ", "2\n", "println(a + b)\n", "```")
        val streamed = Markdown(paddingX = 2, theme = theme)
        for (c in chunks) {
            streamed.appendText(c)
            streamed.render(60)
        }
        val fresh = Markdown(text = chunks.joinToString(""), paddingX = 2, theme = theme)
        assertEquals(fresh.render(60), streamed.render(60))

        // SettingsList respects injected themeProvider instead of hardcoded fg256(39)
        val settings = SettingsList(
            items = listOf(SettingsItem("a", "Alpha", "on", listOf("on", "off"))),
            themeProvider = { SettingsListTheme(selectedPrefix = { AnsiColors.fgHex("#123456") + it + AnsiColors.RESET }) },
        )
        val renderedSettings = settings.render(50).joinToString("\n")
        assertTrue("\u001B[38;2;18;52;86m" in renderedSettings)
        assertFalse("\u001B[38;5;39m" in renderedSettings)
    }
}
