package dev.pi.tui

import dev.pi.tui.components.Box
import dev.pi.tui.components.Editor
import dev.pi.tui.components.HStack
import dev.pi.tui.components.Input
import dev.pi.tui.components.Markdown
import dev.pi.tui.components.ScrollFollow
import dev.pi.tui.components.ScrollView
import dev.pi.tui.components.SelectItem
import dev.pi.tui.components.SelectList
import dev.pi.tui.components.SettingsItem
import dev.pi.tui.components.SettingsList
import dev.pi.tui.components.Text
import dev.pi.tui.components.VStack
import dev.pi.tui.core.OverlayAnchor
import dev.pi.tui.core.OverlayOptions
import dev.pi.tui.core.TUI
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import dev.pi.tui.input.BRACKETED_PASTE_END
import dev.pi.tui.input.BRACKETED_PASTE_START
import dev.pi.tui.input.CombinedAutocompleteProvider
import dev.pi.tui.input.Key
import dev.pi.tui.input.KillRing
import dev.pi.tui.input.SlashCommand
import dev.pi.tui.input.StdinBuffer
import dev.pi.tui.input.UndoStack
import dev.pi.tui.input.decodePrintableKey
import dev.pi.tui.input.findWordBackward
import dev.pi.tui.input.findWordForward
import dev.pi.tui.input.fuzzyFilter
import dev.pi.tui.input.isKeyRelease
import dev.pi.tui.input.matchesKey
import dev.pi.tui.input.parseKey
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.sliceByColumn
import dev.pi.tui.util.stripAnsi
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import dev.pi.tui.util.wrapTextWithAnsi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TuiCoreAndComponentsTest {

    @Test
    fun ansiWidthWrappingSlicingAndTruncationHandleCjkAndColors() {
        val colored = AnsiColors.bold(AnsiColors.fgRgb(255, 100, 0) + "Hello 世界" + AnsiColors.RESET)
        assertEquals("Hello 世界", stripAnsi(colored))
        assertEquals(10, visibleWidth(colored)) // 6 ASCII + 2 * 2 CJK

        val wrapped = wrapTextWithAnsi(AnsiColors.fg256(39) + "alpha beta gamma delta" + AnsiColors.RESET, 10)
        assertTrue(wrapped.size >= 2)
        for (line in wrapped) {
            assertTrue(visibleWidth(line) <= 10, "line too wide: '${stripAnsi(line)}'")
        }
        // Second line carries active ANSI color
        assertTrue("\u001B[38;5;39m" in wrapped[1])

        val trunc = truncateToWidth("你好世界Hello", 6, ellipsis = "…")
        assertTrue(visibleWidth(trunc) <= 6)
        assertTrue(stripAnsi(trunc).endsWith("…"))

        val sliced = sliceByColumn(AnsiColors.bold("abcdef"), 2, 3, strict = true)
        assertEquals("cde", stripAnsi(sliced))
        assertTrue("\u001B[1m" in sliced)
    }

    @Test
    fun keysStdinBufferFuzzyAndEditingPrimitivesWork() {
        assertEquals("ctrl+c", parseKey("\u0003"))
        assertEquals("shift+tab", parseKey("\u001B[Z"))
        assertEquals("alt+enter", parseKey("\u001B\r"))
        assertEquals("shift+enter", parseKey("\u001B[13;2u"))
        assertTrue(matchesKey("\u001B[13;2u", Key.shift("enter")))
        assertTrue(isKeyRelease("\u001B[97;1:3u"))
        assertEquals("A", decodePrintableKey("\u001B[97:65;2u"))
        assertNull(decodePrintableKey("\u0003"))

        val tokens = mutableListOf<String>()
        val pastes = mutableListOf<String>()
        val sb = StdinBuffer(onData = { tokens += it }, onPaste = { pastes += it })
        sb.process("\u001B[")
        assertTrue(tokens.isEmpty())
        sb.process("A")
        assertEquals(listOf("\u001B[A"), tokens)
        sb.process("${BRACKETED_PASTE_START}line1\nline2")
        assertTrue(pastes.isEmpty())
        sb.process("$BRACKETED_PASTE_END")
        assertEquals(listOf("line1\nline2"), pastes)

        val kr = KillRing()
        kr.push("world")
        kr.push("hello ", prepend = true, accumulate = true)
        assertEquals("hello world", kr.peek())

        val undo = UndoStack<String>()
        undo.push("v1")
        undo.push("v2")
        assertEquals("v2", undo.pop())
        assertEquals("v1", undo.pop())

        assertEquals(6, findWordBackward("hello world", 11))
        assertEquals(5, findWordForward("hello world", 0))

        val filtered = fuzzyFilter(listOf("pi-schema", "pi-mcp", "pi-tui", "pi-coding-agent"), "mcp") { it }
        assertEquals(listOf("pi-mcp"), filtered)
    }

    @Test
    fun tuiDifferentialRendererOverlaysAndFullscreenLayout() {
        val term = VirtualTerminal(columns = 40, rows = 12)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        val header = Text("Header Line")
        val body = Text("Body Line 1")
        tui.addChild(header)
        tui.addChild(body)

        tui.start()
        assertTrue("Header Line" in term.plainScreenText())
        assertTrue("Body Line 1" in term.plainScreenText())

        // Differential update should emit synchronized update sequence
        term.clearWrites()
        body.setText("Body Line Updated")
        tui.renderNow()
        assertTrue(term.writes.any { "\u001B[?2026h" in it })
        assertTrue("Body Line Updated" in term.plainScreenText())

        // Overlay compositing
        val modal = Box(bordered = true).apply { addChild(Text("Modal Dialog")) }
        val handle = tui.showOverlay(modal, OverlayOptions(width = 20, anchor = OverlayAnchor.CENTER))
        tui.renderNow()
        assertTrue(tui.hasOverlay())
        assertTrue("Modal Dialog" in term.plainScreenText())
        handle.hide()
        tui.renderNow()
        assertFalse(tui.hasOverlay())
        tui.stop()

        // Fullscreen mode with VStack + ScrollView
        val fsTerm = VirtualTerminal(columns = 50, rows = 10)
        val fsTui = TUI(fsTerm, mode = TuiMode.FULLSCREEN)
        val longContent = Text((1..20).joinToString("\n") { "Line $it" })
        val scroll = ScrollView(longContent, follow = ScrollFollow.END)
        val layout = VStack().apply {
            add(Text("TOP BAR"), basis = 1, grow = 0.0, shrink = 0.0)
            add(scroll, basis = 0, grow = 1.0, minSize = 2)
            add(Text("FOOTER"), basis = 1, grow = 0.0, shrink = 0.0)
        }
        fsTui.setLayoutRoot(layout)
        fsTui.start()
        val screen = fsTerm.plainScreenText()
        assertTrue("TOP BAR" in screen)
        assertTrue("Line 20" in screen)
        assertTrue("FOOTER" in screen)
        fsTui.stop()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun editorInputSelectListSettingsListAndMarkdownComponents() = runTest {
        val term = VirtualTerminal(columns = 60, rows = 20)
        val tui = TUI(term)
        var submitted: String? = null

        val editor = Editor(tui = tui, scope = this, onSubmit = { submitted = it })
        editor.setAutocompleteProvider(
            CombinedAutocompleteProvider(
                commandsProvider = {
                    listOf(
                        SlashCommand("model", "Switch model"),
                        SlashCommand("mcp", "Manage MCP servers"),
                    )
                },
                fileCandidatesProvider = { listOf("README.md", "settings.gradle.kts") },
            ),
        )
        tui.addChild(editor)
        tui.setFocus(editor)
        tui.start()

        // Test slash autocomplete trigger + confirm
        term.sendText("/mo")
        advanceUntilIdle()
        assertTrue(editor.isAutocompleteOpen())
        term.sendInput("\t")
        assertEquals("/model ", editor.getText())
        assertFalse(editor.isAutocompleteOpen())

        // Test large paste collapsing and expansion on submit
        editor.clear()
        val bigPaste = (1..12).joinToString("\n") { "row-$it" }
        term.sendInput("$BRACKETED_PASTE_START$bigPaste$BRACKETED_PASTE_END")
        assertTrue("[paste #1 +12 lines]" in editor.getText())
        term.sendInput("\r")
        assertEquals(bigPaste, submitted)

        // Test prompt history + undo
        editor.addToHistory("first prompt")
        editor.clear()
        term.sendInput("\u001B[A") // Up arrow recalls history
        assertEquals("first prompt", editor.getText())

        // SelectList navigation + selection
        var picked: SelectItem? = null
        val select = SelectList(
            items = listOf(SelectItem("a", "Alpha", "First"), SelectItem("b", "Beta", "Second")),
            onSelect = { picked = it },
        )
        select.handleInput("\u001B[B") // Down
        select.handleInput("\r")       // Enter
        assertEquals("b", picked?.value)
        assertTrue(select.render(60).any { "Beta" in stripAnsi(it) })

        // SettingsList value cycling
        var changedVal: String? = null
        val settings = SettingsList(
            items = listOf(SettingsItem("thinking", "Thinking", "off", listOf("off", "medium", "high"), "Reasoning budget")),
            onChange = { _, v -> changedVal = v },
        )
        settings.handleInput("\r")
        assertEquals("medium", changedVal)

        // Single-line Input
        val input = Input(prompt = "Search: ").apply { focused = true }
        input.handleInput("a")
        input.handleInput("b")
        input.handleInput("\u007F")
        assertEquals("a", input.getValue())

        // Markdown rendering (headings, code, list, quote, table, inline styles)
        val md = Markdown(
            """
            # Title

            Hello **bold** and `code` with [Pi](https://pi.dev).

            > Quoted insight

            - [x] Done task
            - [ ] Next task

            | Col A | Col B |
            | --- | --- |
            | 1 | 2 |

            ```kotlin
            fun hi() = "ok"
            ```
            """.trimIndent(),
        )
        val mdPlain = md.render(60).joinToString("\n") { stripAnsi(it) }
        assertTrue("Title" in mdPlain)
        assertTrue("Quoted insight" in mdPlain)
        assertTrue("☑ Done task" in mdPlain)
        assertTrue("┌" in mdPlain && "┘" in mdPlain)
        assertTrue("fun hi()" in mdPlain)

        // HStack side-by-side layout
        val hstack = HStack().apply {
            add(Text("LEFT"), basis = 10)
            add(Text("RIGHT"), basis = 10)
        }
        val hsPlain = hstack.render(30).joinToString("\n") { stripAnsi(it) }
        assertTrue("LEFT" in hsPlain && "RIGHT" in hsPlain)

        tui.stop()
    }
}
