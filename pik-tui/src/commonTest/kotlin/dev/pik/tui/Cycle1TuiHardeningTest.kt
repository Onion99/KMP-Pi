package dev.pik.tui

import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Editor
import dev.pik.tui.components.EditorTheme
import dev.pik.tui.components.Input
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.SettingsItem
import dev.pik.tui.components.SettingsList
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.parseKey
import dev.pik.tui.input.parseMouseEvent
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_END
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.SyntaxHighlight
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cycle1TuiHardeningTest {

    @Test
    fun boxedEditorPreservesCursorAtExactLineEdge() = runTest {
        val editor = Editor(
            theme = EditorTheme(borderStyle = BorderStyle.ROUNDED, promptPrefix = "› "),
            scope = this,
        ).apply { focused = true }

        val width = 30
        // Prompt is 2 cols, boxed padding+borders are 4 cols, 1 col reserved for EOL cursor -> contentWidth = 23
        for (len in 20..28) {
            editor.setText("a".repeat(len))
            val lines = editor.render(width)
            assertTrue(lines.all { visibleWidth(it) <= width }, "Overflow at len=$len")
            val cursorRows = lines.filter { CURSOR_MARKER in it }
            assertEquals(1, cursorRows.size, "Cursor vanished at len=$len")
            assertTrue(FAKE_CURSOR_START in cursorRows[0] && FAKE_CURSOR_END in cursorRows[0], "Broken fake cursor markers at len=$len")
        }
    }

    @Test
    fun editorVerticalMotionAvoidsWrappedRowTrapSurrogateSplitAndRemembersPreferredCol() = runTest {
        val editor = Editor(
            theme = EditorTheme(borderStyle = BorderStyle.NONE),
            scope = this,
        ).apply { focused = true }

        // Width 15 -> contentWidth = 12. Word wrap creates a shorter sub-row 0 ("ab ") above longer sub-row 1 ("1234567890")
        editor.setText("ab 1234567890")
        editor.render(15)
        // Cursor starts at end of sub-row 1 (visual col 10). Pressing Up MUST move onto sub-row 0 (index < 3), NOT stick at index 3!
        editor.handleInput("\u001B[A") // Up
        editor.handleInput("X")
        val afterUpInsert = editor.getText()
        assertTrue(afterUpInsert.indexOf('X') < 3, "Up arrow got trapped on sub-row 1: '$afterUpInsert'")

        // Emoji surrogate safety on Up/Down across two lines
        editor.setText("a😀bc\n12345")
        editor.render(20)
        // Move to end of line 1 (col 5), then Up -> must not split surrogate pair of 😀
        editor.handleInput("\u001B[A") // Up to line 0
        editor.handleInput("Z")
        val text = editor.getText()
        assertFalse(text.any { it.isHighSurrogate() } && text.count { it.isHighSurrogate() } != text.count { it.isLowSurrogate() })
        assertTrue("😀" in text, "Emoji surrogate corrupted: $text")

        // Preferred visual column memory across a blank middle line
        editor.setText("abcdef\n\n012345")
        editor.render(20)
        // Start at end of line 2 (col 6), move left 2 -> col 4 ("0123|45")
        editor.handleInput("\u001B[D")
        editor.handleInput("\u001B[D")
        editor.handleInput("\u001B[A") // Up to blank line 1 (col 0)
        editor.handleInput("\u001B[A") // Up to line 0 -> should restore col 4 ("abcd|ef")
        editor.handleInput("*")
        assertEquals("abcd*ef\n\n012345", editor.getText())
    }

    @Test
    fun editorAndInputSupportDeleteWordForwardYankPopAndGraphemeBackspace() = runTest {
        val editor = Editor(scope = this).apply { focused = true }
        editor.setText("one two three")
        editor.handleInput("\u0001") // Ctrl+A lineStart
        editor.handleInput("\u001Bd") // Alt+D deleteWordForward -> kills "one"
        assertEquals(" two three", editor.getText())
        editor.handleInput("\u0005") // Ctrl+E lineEnd
        editor.handleInput("\u0017") // Ctrl+W deleteWordBackward -> kills "three"
        assertEquals(" two ", editor.getText())
        editor.handleInput("\u0019") // Ctrl+Y yank -> inserts "three"
        assertEquals(" two three", editor.getText())
        editor.handleInput("\u001By") // Alt+Y yankPop -> rotates to "one"
        assertEquals(" two one", editor.getText())

        val input = Input().apply { focused = true }
        input.setValue("hi🚀ok")
        input.handleInput("\u001B[D") // before 'k'
        input.handleInput("\u001B[D") // before 'o'
        input.handleInput("\u007F") // Backspace deletes whole 🚀 surrogate pair
        assertEquals("hiok", input.getValue())
        input.handleInput("\u0001") // Home
        input.handleInput("\u001Bd") // Alt+D
        assertEquals("", input.getValue())
        input.handleInput("\u0019") // Ctrl+Y
        assertEquals("hiok", input.getValue())
    }

    @Test
    fun nestedVStackHonorsVisibilityPredicatesWithoutDeadGapOrHiddenRenders() {
        var hiddenRenders = 0
        var editorRenders = 0
        val hiddenFooter = object : Component {
            override fun render(width: Int): List<String> {
                hiddenRenders++
                return listOf("FOOTER")
            }
        }
        val editorStub = object : Component {
            override fun render(width: Int): List<String> {
                editorRenders++
                return listOf("TOP", "MID", "BOT")
            }
        }
        val contentStub = object : Component {
            override fun render(width: Int): List<String> = (1..20).map { "line-$it" }
        }
        val dock = VStack().apply {
            add(editorStub)
            add(hiddenFooter, visible = { w, _ -> w < 100 })
        }
        val root = VStack().apply {
            add(ScrollView(contentStub, follow = ScrollFollow.END), basis = 0, grow = 1.0, minSize = 2)
            add(dock, grow = 0.0, shrink = 1.0)
        }

        val frame = renderLayoutFrame(root, width = 120, height = 10)
        assertEquals(0, hiddenRenders, "Hidden child in nested VStack must not be rendered")
        assertEquals(1, editorRenders, "Editor must be rendered once per frame, not twice")
        assertEquals("BOT", frame.lines.last(), "Last row must be editor bottom with zero dead blank gap")
        assertEquals("line-20", frame.lines[6], "Scroll viewport must reclaim full 7 rows")
    }

    @Test
    fun stdinBufferFramesDoubleEscAltArrowAndX10MouseWithoutGarbageLeak() {
        val tokens = mutableListOf<String>()
        val sb = StdinBuffer(onData = { tokens += it })
        sb.process("\u001B\u001B[A")
        sb.process("\u001B\u001BOA")
        sb.process("\u001B[M`!!") // X10 wheel-up (cb=96-32=64, x=1, y=1)
        sb.process("\u001B[<65;12;8M") // SGR wheel-down
        assertEquals(listOf("\u001B\u001B[A", "\u001B\u001BOA", "\u001B[M`!!", "\u001B[<65;12;8M"), tokens)
        assertEquals("alt+up", parseKey(tokens[0]))
        assertEquals("alt+up", parseKey(tokens[1]))
        val x10 = assertNotNull(parseMouseEvent(tokens[2]))
        assertEquals(MouseEventKind.WHEEL_UP, x10.kind)
        val sgr = assertNotNull(parseMouseEvent(tokens[3]))
        assertEquals(MouseEventKind.WHEEL_DOWN, sgr.kind)
        assertEquals(12, sgr.col)
        assertEquals(8, sgr.row)
    }

    @Test
    fun wideEmojiWidthsRustLifetimesHyphenWordsAndMarkdownItalicAreCorrect() {
        for (emoji in listOf("✅", "❌", "⚡", "✨", "⭐", "⏳", "❗")) {
            assertEquals(2, visibleWidth(emoji), "Expected display width 2 for $emoji")
        }

        val rust = SyntaxHighlight.highlightLine("fn borrow<'a, 'static>(x: &'a str, c: 'z') -> &'a str", "rust")
        assertEquals("fn borrow<'a, 'static>(x: &'a str, c: 'z') -> &'a str", stripAnsi(rust))
        // Must not color everything after `'a` as a single unclosed string: `fn` and `str` tokens remain distinct
        assertTrue(rust.count { it == '\u001B' } >= 8, "Rust lifetimes should not eat rest of line as string: $rust")

        val kt = SyntaxHighlight.highlightLine("val delta = x-offset", "kotlin")
        assertEquals("val delta = x-offset", stripAnsi(kt))

        val mathMd = Markdown("Result is 2 * 3 * 4 = 24 and *foo **bar** baz*.").render(80).joinToString(" ")
        val plain = stripAnsi(mathMd)
        assertTrue("2 * 3 * 4 = 24" in plain, "Arithmetic asterisks must stay literal: $plain")
        assertTrue("foo bar baz" in plain, "Nested bold inside italic must render cleanly: $plain")
    }

    @Test
    fun lazyScrollHistoryRendersOnlyViewportOn4kResizeAndThemeSwitch() {
        class CountingRow(val idx: Int) : Component {
            var renders = 0
            override fun render(width: Int): List<String> {
                renders++
                return listOf("item-$idx-w$width")
            }
        }
        var themeVer = 0L
        val rows = List(4_000) { CountingRow(it) }
        val history = ScrollHistory { themeVer }
        rows.forEach(history::addChild)
        val sv = ScrollView(history, follow = ScrollFollow.END, showScrollbar = true)

        val f1 = renderLayoutFrame(sv, 80, 30)
        assertTrue(f1.lines.all { visibleWidth(it) <= 80 })
        assertTrue("item-3999-w79" in stripAnsi(f1.lines.last()))
        assertTrue(rows.sumOf { it.renders } <= 40, "Initial tail render should only render viewport rows, got ${rows.sumOf { it.renders }}")

        // Resize + theme switch at bottom -> still O(viewport)
        themeVer++
        val f2 = renderLayoutFrame(sv, 100, 30)
        assertTrue("item-3999-w99" in stripAnsi(f2.lines.last()))
        assertTrue(rows.sumOf { it.renders } <= 80, "Resize + theme switch must stay O(viewport), got ${rows.sumOf { it.renders }}")
        assertTrue(f2.lines.any { "┃" in stripAnsi(it) }, "Overflowing ScrollView with showScrollbar=true must show thumb")
    }

    @Test
    fun markdownZeroCopyStreamingMatchesFreshRenderBitForBit() {
        val deltas = buildList {
            add("## Code\n\n```kotlin\n")
            for (i in 1..200) add("val v$i = compute($i, \"str-$i\")\n")
            add("```\n\n")
            for (i in 1..100) add("- item $i with **bold** and `code`\n")
        }
        val streamed = Markdown("", paddingX = 0)
        val full = StringBuilder()
        for (d in deltas) {
            full.append(d)
            streamed.appendText(d)
            streamed.render(90)
        }
        val finalStreamed = streamed.render(90)
        val fresh = Markdown(full.toString(), paddingX = 0).render(90)
        assertEquals(fresh, finalStreamed)
    }

    @Test
    fun regularModeOverlayDoesNotCorruptTranscriptAndSettingsListCyclesBothDirections() = runTest {
        val vt = VirtualTerminal(80, 20, isTty = true)
        val tui = TUI(vt, TuiMode.REGULAR, false, this)
        repeat(60) { i -> tui.addChild(Text("hist-row-$i")) }
        tui.start()
        tui.renderNow()
        val beforeOverlay = vt.getRenderedLines().toList()

        val settings = SettingsList(
            items = listOf(SettingsItem("theme", "Theme", "dark", listOf("dark", "light", "minimal"))),
            maxVisibleProvider = { 5 },
            onChange = { _, _ -> },
        )
        val handle = tui.showOverlay(settings)
        tui.renderNow()
        assertTrue("Theme" in vt.plainScreenText())
        assertTrue("dark" in vt.plainScreenText())

        // Right arrow cycles forward dark -> light; Left arrow cycles back light -> dark -> minimal
        vt.sendInput("\u001B[C")
        assertTrue("light" in vt.plainScreenText())
        vt.sendInput("\u001B[D")
        assertTrue("dark" in vt.plainScreenText())
        vt.sendInput("\u001B[D")
        assertTrue("minimal" in vt.plainScreenText())

        handle.hide()
        tui.renderNow()
        assertEquals(beforeOverlay, vt.getRenderedLines(), "Closing regular overlay must restore underlying transcript cleanly")
        tui.stop()
    }

    @Test
    fun markdownStreamingListAndFenceTransitionsMatchFreshRenderBitForBit() {
        // Regression 1: tight list streaming receiving multi-line delta ending in blank line + paragraph must never duplicate items
        val md1 = Markdown("", paddingX = 0)
        val seq1 = listOf(
            "- item 1\n",
            "- item 2\n\nParagraph after list",
            "\n\n- next list 1\n",
            "- next list 2\nnot a list continuation\n",
            "\n```kotlin\nval a = 1\n",
            "val b = 2\n```\n\nDone.",
        )
        val full1 = StringBuilder()
        for ((idx, chunk) in seq1.withIndex()) {
            full1.append(chunk)
            md1.appendText(chunk)
            val got = md1.render(80)
            val expected = Markdown(full1.toString(), paddingX = 0).render(80)
            assertEquals(expected, got, "Streaming divergence at step $idx for '$chunk'")
        }

        // Regression 2: setText transitions across open fence -> empty -> paragraph -> list -> fence -> appendText
        val md2 = Markdown("", paddingX = 0)
        md2.appendText("```kotlin\nval oldCode = 123\n")
        md2.render(80)
        md2.setText("")
        md2.render(80)
        md2.appendText("Plain paragraph text that is longer than the previous code fence.")
        assertEquals(
            Markdown("Plain paragraph text that is longer than the previous code fence.", paddingX = 0).render(80),
            md2.render(80),
            "Stale open fence cache leaked after setText(\"\")",
        )

        md2.setText("- bullet 1\n- bullet 2\n")
        md2.render(80)
        md2.setText("```kotlin\nval fresh = 1\n")
        md2.render(80)
        md2.appendText("val fresh2 = 2\n```\n")
        md2.render(80)
        md2.appendText("\nAfter closed fence")
        assertEquals(
            Markdown("```kotlin\nval fresh = 1\nval fresh2 = 2\n```\n\nAfter closed fence", paddingX = 0).render(80),
            md2.render(80),
            "Stale open list cache leaked across setText to code fence",
        )
    }

    @Test
    fun regularModeOverlayWithGrowingTranscriptLeavesZeroStaleGhostRows() = runTest {
        val vt = VirtualTerminal(80, 16, isTty = true)
        val tui = TUI(vt, TuiMode.REGULAR, false, this)
        repeat(40) { i -> tui.addChild(Text("base-row-$i")) }
        tui.start()
        tui.renderNow()

        val modal = SettingsList(
            items = listOf(SettingsItem("k", "Option", "on", listOf("on", "off"))),
            maxVisibleProvider = { 4 },
        )
        val handle = tui.showOverlay(modal)
        tui.renderNow()
        assertTrue("Option" in vt.plainScreenText())

        // Append 10 rows WHILE overlay is open -> viewport scrolls down past previously overlaid rows
        repeat(10) { i -> tui.addChild(Text("streamed-during-overlay-$i")) }
        tui.renderNow()

        // Every row above the current 16-row viewport (rows 0..33) must be clean base rows with zero modal ghost
        val duringOverlay = vt.getRenderedLines()
        assertEquals(50, duringOverlay.size)
        for (r in 0 until 34) {
            val plain = stripAnsi(duringOverlay[r]).trim()
            assertFalse("Option" in plain, "Row $r retained stale overlay text: $plain")
            assertEquals("base-row-$r", plain)
        }

        // Close overlay AND append 5 more rows simultaneously -> all 55 rows must be clean base/streamed text
        handle.hide()
        repeat(5) { i -> tui.addChild(Text("after-close-$i")) }
        tui.renderNow()
        val finalLines = vt.getRenderedLines()
        assertEquals(55, finalLines.size)
        for (r in 0 until 40) assertEquals("base-row-$r", stripAnsi(finalLines[r]).trim())
        for (r in 0 until 10) assertEquals("streamed-during-overlay-$r", stripAnsi(finalLines[40 + r]).trim())
        for (r in 0 until 5) assertEquals("after-close-$r", stripAnsi(finalLines[50 + r]).trim())
        tui.stop()
    }

    @Test
    fun scrollHistoryNonOverflowDoesNotThrashAndPreLayoutScrollToStartIsHonored() {
        // 1. 40 empty entries + 5 visible entries (entryCount=45 > viewport=20, contentHeight=5 <= 20):
        // after initial frame, subsequent frames must NOT re-render twice per frame oscillating width 79 <-> 80.
        var nonEmptyRenders = 0
        val emptyComp = object : Component {
            override fun render(width: Int): List<String> = emptyList()
        }
        val history = ScrollHistory()
        repeat(40) {
            history.addChild(object : Component {
                override fun render(width: Int): List<String> = emptyComp.render(width)
            })
        }
        repeat(5) { idx ->
            history.addChild(object : Component {
                override fun render(width: Int): List<String> {
                    nonEmptyRenders++
                    return listOf("row-$idx-w$width")
                }
            })
        }
        val sv = ScrollView(history, follow = ScrollFollow.END, showScrollbar = true)
        renderLayoutFrame(sv, 80, 20)
        val afterFirst = nonEmptyRenders
        repeat(5) { renderLayoutFrame(sv, 80, 20) }
        assertEquals(afterFirst, nonEmptyRenders, "Non-overflowing ScrollHistory must stay cached at width 80 without thrashing")

        // 2. scrollToStart() before first layout on a regular Container must start at row 0, not snap to bottom
        val container = dev.pik.tui.core.Container().apply {
            repeat(40) { i -> addChild(Text("line-$i")) }
        }
        val svTop = ScrollView(container, follow = ScrollFollow.END)
        svTop.scrollToStart()
        val f = renderLayoutFrame(svTop, 60, 10)
        assertEquals("line-0", stripAnsi(f.lines.first()).trim())
        assertEquals(0, svTop.getScrollTop())

        // 3. Adversarial deep ESC flood in parseKey must never StackOverflowError
        assertEquals(null, parseKey("\u001B".repeat(20_000) + "[A"))
    }
}
