package dev.pik.tui

import dev.pik.tui.components.Box
import dev.pik.tui.components.Editor
import dev.pik.tui.components.HStack
import dev.pik.tui.components.Input
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.SelectItem
import dev.pik.tui.components.SelectList
import dev.pik.tui.components.SettingsItem
import dev.pik.tui.components.SettingsList
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.OverlayAnchor
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.tui.input.AppliedCompletion
import dev.pik.tui.input.AutocompleteItem
import dev.pik.tui.input.AutocompleteProvider
import dev.pik.tui.input.AutocompleteSuggestions
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.Key
import dev.pik.tui.input.KillRing
import dev.pik.tui.input.SlashCommand
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.UndoStack
import dev.pik.tui.input.decodePrintableKey
import dev.pik.tui.input.findWordBackward
import dev.pik.tui.input.findWordForward
import dev.pik.tui.input.fuzzyFilter
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.matchesKey
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.compositeTuiLine
import dev.pik.tui.util.extractSegments
import dev.pik.tui.util.sliceByColumn
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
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

        val filtered = fuzzyFilter(listOf("pik-schema", "pik-mcp", "pik-tui", "pik-coding-agent"), "mcp") { it }
        assertEquals(listOf("pik-mcp"), filtered)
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

    @Test
    fun incrementalMarkdownReusesUnchangedBlocksAndMatchesFreshRender() {
        val block1 = """
            # Architecture

            ```kotlin
            fun first() = 1

            fun second() = 2
            ```

            Paragraph one with **bold** text.
        """.trimIndent()
        val md = Markdown(text = block1, paddingX = 2)
        val firstLines = md.render(60)

        val fullText = "$block1\n\nStreaming paragraph two grows incrementally."
        md.setText(fullText)
        val updatedLines = md.render(60)

        val freshLines = Markdown(text = fullText, paddingX = 2).render(60)
        assertEquals(freshLines, updatedLines)
        for (i in firstLines.indices) {
            assertSame(firstLines[i], updatedLines[i], "Expected completed prefix line #$i to reuse exact String reference")
        }

        // Unclosed inline markers inside a paragraph should stay linear and preserve content
        val manyStars = "prefix " + "`".repeat(1) + "a" + " *b".repeat(100)
        val starMd = Markdown(manyStars).render(80)
        assertTrue(starMd.joinToString("") { stripAnsi(it).trim() }.contains("prefix"))
    }

    @Test
    fun tuiRegularDiffPureBottomShrinkClearsExactDeletedRowsAndCachesPrefix() {
        val term = VirtualTerminal(columns = 40, rows = 12)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        val top = Text("Row 0\nRow 1\nRow 2\nRow 3")
        val bottom = Text("Row 4\nRow 5")
        tui.addChild(top)
        tui.addChild(bottom)

        tui.start()
        val initialLines = term.getRenderedLines()
        assertEquals(6, initialLines.size)

        // Pure bottom shrink from 6 lines down to 4 lines (rows 4 and 5 removed)
        term.clearWrites()
        bottom.setText("")
        tui.renderNow()
        val afterShrink = term.getRenderedLines()
        assertEquals(4, afterShrink.size)
        for (i in 0 until 4) {
            assertSame(initialLines[i], afterShrink[i], "Unchanged prefix line #$i should reuse finalized cache")
        }

        val diffWrite = term.writes.joinToString("")
        // Starting at hardwareCursorRow=5: move UP 1 to row 4 (\x1b[1A), clear row 4 (\r\x1b[2K),
        // move down to row 5 and clear (\r\n\x1b[2K), then move UP 2 back to row 3 (\x1b[2A).
        assertTrue("\u001B[1A\r\u001B[2K\r\n\u001B[2K\u001B[2A" in diffWrite, "Unexpected shrink ANSI sequence: ${diffWrite.replace("\u001B", "<ESC>")}")
        tui.stop()
    }

    @Test
    fun layoutVStackRendersAutoSizedChildOnlyOncePerFrame() {
        var renderCount = 0
        val probe = object : Component {
            override fun render(width: Int): List<String> {
                renderCount++
                return listOf("line-1", "line-2")
            }
        }
        val layout = VStack().apply {
            add(probe, basis = null, grow = 0.0)
            add(Text("fill"), basis = 0, grow = 1.0)
        }
        val frame = renderLayoutFrame(layout, width = 40, height = 10)
        assertEquals(1, renderCount, "VStack must not render auto-sized children twice per frame")
        assertTrue(stripAnsi(frame.lines[0]).startsWith("line-1"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun stdinBufferLargeInputEditorSurrogatesAndStaleAutocompleteProtection() = runTest {
        // 1. StdinBuffer large input with cursor-based O(N) consumption
        var tokenCount = 0
        val stdinBuf = StdinBuffer(onData = { tokenCount++ })
        stdinBuf.process("a".repeat(20_000))
        assertEquals(20_000, tokenCount)

        // 2. Single-pass extractSegments & compositeTuiLine with wide CJK + ANSI
        val base = AnsiColors.fg256(39) + "你好世界ABCD" + AnsiColors.RESET
        val segs = extractSegments(base, beforeEnd = 4, afterStart = 8, afterLen = 4)
        assertEquals("你好", stripAnsi(segs.before))
        assertEquals("ABCD", stripAnsi(segs.after))
        assertTrue("\u001B[38;5;39m" in segs.after)
        val comp = compositeTuiLine(base, "XX", col = 3, overlayWidth = 2, totalWidth = 12)
        assertEquals(12, visibleWidth(comp))

        // 3. Editor surrogate-pair backspace & stale async autocomplete race guard
        val gate = CompletableDeferred<Unit>()
        val slowProvider = object : AutocompleteProvider {
            override suspend fun getSuggestions(lines: List<String>, cursorLine: Int, cursorCol: Int, force: Boolean): AutocompleteSuggestions {
                gate.await()
                return AutocompleteSuggestions(listOf(AutocompleteItem("/help", "/help")), prefix = "/h")
            }

            override fun applyCompletion(lines: List<String>, cursorLine: Int, cursorCol: Int, item: AutocompleteItem, prefix: String): AppliedCompletion =
                AppliedCompletion(lines, cursorLine, cursorCol)
        }
        val editor = Editor(scope = this).apply { focused = true }
        editor.setAutocompleteProvider(slowProvider)

        // Emoji surrogate pair insertion + single backspace must delete full code point
        editor.handleInput("h")
        editor.handleInput("i")
        editor.handleInput("😀")
        assertEquals("hi😀", editor.getText())
        editor.handleInput("\u007F")
        assertEquals("hi", editor.getText())

        // Trigger slow autocomplete, then close/clear BEFORE provider resolves
        editor.clear()
        editor.handleInput("/")
        editor.handleInput("h")
        editor.closeAutocomplete()
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(editor.isAutocompleteOpen(), "Stale async autocomplete result must not reopen closed dropdown")
    }

    @Test
    fun markdownStreamingFencedCodeBlockMatchesFreshRenderAndEditorCachesFrames() {
        // 1. Stream a long markdown doc with prose + 150-line fenced code block + trailing prose incrementally
        val md = Markdown(paddingX = 1)
        val sb = StringBuilder()
        sb.append("# Summary\n\nHere is a long implementation:\n\n```kotlin\n")
        md.setText(sb.toString())
        md.render(72)

        for (i in 1..150) {
            sb.append("val item$i = ")
            md.setText(sb.toString())
            md.render(72)
            sb.append("\"value-$i\"\n")
            md.setText(sb.toString())
            md.render(72)
        }
        sb.append("```\n\nDone streaming **all** lines.")
        md.setText(sb.toString())
        val streamedResult = md.render(72)

        val freshResult = Markdown(text = sb.toString(), paddingX = 1).render(72)
        assertEquals(freshResult, streamedResult, "Incremental streaming Markdown must match fresh render exactly")

        // 2. Editor render(width) returns cached reference when idle and invalidates on state change
        val editor = Editor().apply { focused = true }
        val r1 = editor.render(80)
        val r2 = editor.render(80)
        assertSame(r1, r2, "Idle Editor.render must reuse cached line list reference")
        editor.handleInput("a")
        val r3 = editor.render(80)
        assertNotSame(r1, r3)
        editor.setEmbeddedStatus("Working...")
        val r4 = editor.render(80)
        assertNotSame(r3, r4)
        editor.focused = false
        val r5 = editor.render(80)
        assertNotSame(r4, r5)

        // 3. ScrollView over large Container renders exact visible viewport slice
        val bigContainer = Container()
        repeat(500) { idx ->
            bigContainer.addChild(Text("row-$idx"))
        }
        val scroll = ScrollView(bigContainer, follow = ScrollFollow.END)
        val layout = VStack().apply { add(scroll, basis = 0, grow = 1.0) }
        val bottomFrame = renderLayoutFrame(layout, width = 40, height = 10)
        assertEquals("row-499", stripAnsi(bottomFrame.lines.last()).trim())
        scroll.scrollToStart()
        val topFrame = renderLayoutFrame(layout, width = 40, height = 10)
        assertEquals("row-0", stripAnsi(topFrame.lines.first()).trim())
    }

    @Test
    fun wave1MarkdownListAppendUnclosedBracketsBoxCacheAndEditorPastesWork() {
        // 1. Streaming trailing tight list via appendText matches fresh render & reuses line refs
        val md = Markdown(paddingX = 1)
        val fullList = StringBuilder("# Plan\n\n")
        md.appendText("# Plan\n\n")
        md.render(72)
        for (i in 1..120) {
            val item = "- Item $i with **bold** and `code$i`\n"
            fullList.append(item)
            md.appendText(item.substring(0, 8))
            md.render(72)
            md.appendText(item.substring(8))
            md.render(72)
        }
        val streamedList = md.render(72)
        val freshList = Markdown(text = fullList.toString(), paddingX = 1).render(72)
        assertEquals(freshList, streamedList)

        // 2. Thousands of unclosed '[' and '[x](' stay linear and preserve literal text
        val manyBrackets = "[ok](https://pi.dev) " + "[x](unclosed ".repeat(500) + "[".repeat(4000)
        val bracketRendered = Markdown(manyBrackets).render(80).joinToString("") { stripAnsi(it) }
        assertTrue("ok" in bracketRendered)
        assertTrue("[x](unclosed" in bracketRendered)
        assertTrue("[[[[" in bracketRendered)

        // 3. Box caches rendered output when children are unchanged; HStack composites styled columns in single pass
        val inner = Text("Cached box text")
        val box = Box(bordered = true).apply { addChild(inner) }
        val b1 = box.render(40)
        val b2 = box.render(40)
        assertSame(b1, b2, "Box should return cached lines when child references are unchanged")
        inner.setText("Changed box text")
        val b3 = box.render(40)
        assertNotSame(b1, b3)

        val hs = HStack(gap = 2).apply {
            add(Text(AnsiColors.fgRgb(255, 128, 0) + "Alpha" + AnsiColors.RESET), basis = 10)
            add(Text(AnsiColors.bold("Beta")), basis = 10)
            add(Text("Gamma"), basis = 10)
        }
        val hsLines = hs.render(34)
        assertEquals(1, hsLines.size)
        assertEquals(34, visibleWidth(hsLines[0]))
        val hsPlain = stripAnsi(hsLines[0])
        assertTrue("Alpha" in hsPlain && "Beta" in hsPlain && "Gamma" in hsPlain)

        // 4. Editor single-pass paste expansion does not re-expand paste markers inside pasted content
        val editor = Editor().apply { focused = true }
        val p1 = (1..12).joinToString("\n") { "p1-line-$it [paste #2 +12 lines]" }
        val p2 = (1..12).joinToString("\n") { "p2-line-$it" }
        editor.handleInput("$BRACKETED_PASTE_START$p1$BRACKETED_PASTE_END")
        editor.handleInput(" ")
        editor.handleInput("$BRACKETED_PASTE_START$p2$BRACKETED_PASTE_END")
        assertEquals("$p1 $p2", editor.getExpandedText())

        // 5. Key parsing fast paths match all legacy & modern sequences
        assertEquals("a", parseKey("a"))
        assertEquals("a", parseKey("A"))
        assertEquals("space", parseKey(" "))
        assertEquals("enter", parseKey("\r"))
        assertEquals("backspace", parseKey("\u007F"))
        assertEquals("escape", parseKey("\u001B"))
        assertEquals("ctrl+a", parseKey("\u0001"))
        assertEquals("alt+b", parseKey("\u001Bb"))
        assertEquals("ctrl+alt+a", parseKey("\u001B\u0001"))
        assertEquals("pageup", parseKey("\u001B[5~"))
        assertEquals("ctrl+home", parseKey("\u001B[1;5H"))
        assertEquals("shift+enter", parseKey("\u001B[27;2;13~"))
        assertEquals("ctrl+_", parseKey("\u001F"))
    }

    @Test
    fun wave0StdinAltUnwedgeRegularOverlayViewportBottomAppendRestartAndSettingsScroll() {
        // 1) StdinBuffer Alt+]/Alt+P/Alt+_ flush cleanly without wedging input or breaking active paste
        val received = mutableListOf<String>()
        val pasted = mutableListOf<String>()
        val sb = StdinBuffer(onData = { received += it }, onPaste = { pasted += it })
        for (seq in listOf("\u001B]", "\u001BP", "\u001B_")) {
            sb.process(seq)
            assertTrue(sb.hasPendingInput)
            sb.flushIncompleteSequence()
            sb.process("x")
        }
        assertEquals(listOf("\u001B]", "x", "\u001BP", "x", "\u001B_", "x"), received)

        // flushIncompleteSequence must NOT abort an active bracketed paste
        sb.process("$BRACKETED_PASTE_START" + "hello ")
        assertTrue(sb.isInPaste)
        assertTrue(sb.flushIncompleteSequence().isEmpty())
        sb.process("world$BRACKETED_PASTE_END")
        assertEquals(listOf("hello world"), pasted)

        // 2) TUI Regular mode overlay composites inside the visible bottom viewport (not scrollback row 0)
        val term = VirtualTerminal(columns = 40, rows = 8)
        val tui = TUI(term, mode = TuiMode.REGULAR)
        val lines = (0 until 20).map { "row-$it" }.toMutableList()
        tui.addChild(object : Component {
            override fun render(width: Int): List<String> = lines.toList()
        })
        tui.start()
        tui.showOverlay(Text("DIALOG-VISIBLE"), OverlayOptions(width = 20, anchor = OverlayAnchor.CENTER))
        tui.renderNow()
        val screenWithOverlay = term.plainScreenText()
        assertTrue("DIALOG-VISIBLE" in screenWithOverlay, "Overlay must appear in visible bottom viewport:\n$screenWithOverlay")

        // 3) TUI Regular mode pure bottom append uses \r\n (scrolls) instead of clamping CUD \x1b[nB
        tui.hideOverlay()
        tui.renderNow()
        val beforeWrites = term.writes.size
        lines += "row-20-appended"
        tui.renderNow()
        val appendWrite = term.writes.drop(beforeWrites).joinToString("")
        assertTrue("\r\n" in appendWrite, "Bottom append must emit \\r\\n to scroll viewport: ${appendWrite.replace("\u001B", "<ESC>")}")
        assertFalse("\u001B[1B" in appendWrite, "Bottom append must not use CUD below last rendered row")
        assertTrue("row-20-appended" in term.plainScreenText())

        // 4) TUI is restartable after stop()
        tui.stop()
        lines += "row-21-after-restart"
        tui.start()
        assertTrue("row-21-after-restart" in term.plainScreenText())
        tui.stop()

        // 5) SettingsList scrolls viewport when item count > maxVisible
        val settingsItems = (1..12).map { i ->
            SettingsItem(id = "s$i", label = "Setting $i", currentValue = "v$i", values = listOf("v$i", "alt$i"))
        }
        val settingsList = SettingsList(items = settingsItems, maxVisible = 4)
        repeat(10) { settingsList.handleInput("\u001B[B") } // down 10 times -> index 10 ("Setting 11")
        val renderedSettings = settingsList.render(60).joinToString("\n") { stripAnsi(it) }
        assertTrue("Setting 11" in renderedSettings, "Scrolled settings item missing:\n$renderedSettings")
        assertTrue("(11/12)" in renderedSettings, "Scroll indicator missing:\n$renderedSettings")
    }
}
