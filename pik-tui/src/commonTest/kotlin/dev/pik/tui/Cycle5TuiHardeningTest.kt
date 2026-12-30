package dev.pik.tui

import dev.pik.tui.components.HStack
import dev.pik.tui.components.Input
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.Text
import dev.pik.tui.core.Component
import dev.pik.tui.core.InputListenerResult
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiCodeTracker
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.SyntaxTheme
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle5TuiHardeningTest {

    @Test
    fun ansiUtilsHandlesColonSgrNfSequencesAndUnicodeWidthEdgeCases() {
        // Colon SGR sub-parameters (curly underline & ITU T.416 RGB)
        val curly = "\u001B[4:3mhello\u001B[4:0m"
        assertEquals("hello", stripAnsi(curly))
        assertEquals(5, visibleWidth(curly))
        val rgbColon = "\u001B[38:2::255:128:0mhi\u001B[39m"
        assertEquals("hi", stripAnsi(rgbColon))
        assertEquals(2, visibleWidth(rgbColon))

        // 3-byte nF sequence `\x1b(B` (tput sgr0)
        assertEquals("clean", stripAnsi("\u001B(Bclean\u001B(0"))
        assertEquals(5, visibleWidth("\u001B(Bclean"))

        // Unicode zero-width & width accuracy
        assertEquals(4, visibleWidth("ab\u00ADcd")) // soft hyphen U+00AD
        assertEquals(4, visibleWidth("ab\u202Ecd")) // bidi override U+202E
        assertEquals(1, visibleWidth("a\u1160"))    // Hangul Jamo medial U+1160
        assertEquals(1, visibleWidth("\u4DC0"))     // Yijing hexagram (narrow = 1)
        assertEquals(1, visibleWidth("a\uFE0F"))    // ASCII + VS16 must stay width 1
        assertEquals(2, visibleWidth("\u2764\uFE0F")) // Heavy heart + VS16 = width 2

        // Coalesced AnsiCodeTracker emits a single SGR sequence
        val tracker = AnsiCodeTracker()
        tracker.process("\u001B[1m\u001B[38;5;196m")
        val active = tracker.getActiveCodes()
        assertEquals(1, active.count { it == '\u001B' }, "Active SGR codes should be coalesced into 1 sequence: $active")
        assertTrue(truncateToWidth("\u001B[1mhello world", 7).endsWith("\u001B[0m") || visibleWidth(truncateToWidth("\u001B[1mhello world", 7)) <= 7)
    }

    @Test
    fun keysAndStdinBufferHandleKittyExtendedKeysCtrlSpaceAndDoubleEscape() {
        assertEquals("ctrl+space", parseKey("\u0000"))
        assertEquals("enter", parseKey("\u001B[57414u")) // Kitty KP_ENTER
        assertEquals("f1", parseKey("\u001BOP"))
        assertEquals("f12", parseKey("\u001B[24~"))
        assertEquals("ctrl+f1", parseKey("\u001B[1;5P"))
        assertEquals("ctrl+c", parseKey("\u001B[1089::99;5u")) // Kitty baseLayoutKey fallback (Cyrillic с -> 'c')
        assertEquals("ctrl+shift+tab", parseKey("\u001B[1;6Z"))

        // Double ESC flush produces two distinct ESC events
        val emitted = mutableListOf<String>()
        val buf = StdinBuffer(onData = { emitted += it })
        buf.process("\u001B\u001B")
        buf.flush()
        assertEquals(listOf("\u001B", "\u001B"), emitted)
    }

    @Test
    fun tuiRegularModeSuppressesBackgroundCursorUnderOverlayBlocksKittyReleaseAndHandlesShrink() {
        val vt = VirtualTerminal(columns = 60, rows = 10)
        val tui = TUI(vt, mode = TuiMode.REGULAR)
        val input = Input(placeholder = "base").apply { setValue("abc") }
        tui.addChild(input)
        tui.setFocus(input)

        var listenerCalls = 0
        tui.addInputListener {
            listenerCalls++
            InputListenerResult(consume = true)
        }
        tui.start()

        // Kitty key release (:3) must NOT fire inputListeners
        vt.sendInput("\u001B[97;1:3u")
        assertEquals(0, listenerCalls, "Kitty key-release event must not trigger inputListeners")
        vt.sendInput("\u001B[97;1:1u")
        assertEquals(1, listenerCalls, "Kitty key-press event must trigger inputListeners")

        // Capturing overlay in REGULAR mode suppresses background fake cursor
        val modal = object : Component {
            override val capturesViewportInput: Boolean = true
            override fun render(width: Int): List<String> = listOf("MODAL")
        }
        val handle = tui.showOverlay(modal, OverlayOptions(width = 20))
        tui.renderNow(force = true)
        val overlayLines = vt.getRenderedLines()
        assertTrue(overlayLines.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it })
        handle.hide()

        // Shrink from 15 -> 7 lines (firstChanged = 7 >= previousViewportTop 5 -> differential erase,
        // keeping previousViewportTop = 5 even though 7 - 10 < 0), then edit row 2 (< 5) -> MUST full redraw!
        val big = object : Component {
            var count = 15
            var tag = "v1"
            override fun render(width: Int): List<String> = List(count) { "$tag-row-$it" }
        }
        tui.clear()
        tui.addChild(big)
        tui.renderNow(force = true)
        big.count = 7
        tui.renderNow()
        vt.clearWrites()
        big.tag = "v2"
        tui.renderNow()
        assertTrue(vt.writes.any { "\u001B[2J" in it }, "Edit above monotonic viewportTop after shrink must trigger full redraw")
        tui.stop()
    }

    @Test
    fun scrollViewNoneScrollToEndLayoutRemainderScrollHistoryCacheAndMarkdownWork() {
        // 1. ScrollView(follow = NONE).scrollToEnd() must not flip into END auto-follow
        var lineCount = 30
        val doc = object : Component {
            override fun render(width: Int): List<String> = List(lineCount) { "line-$it" }
        }
        val sv = ScrollView(doc, follow = ScrollFollow.NONE)
        renderLayoutFrame(sv, width = 40, height = 10)
        sv.scrollToEnd()
        val topAtEnd = sv.getScrollTop()
        assertEquals(20, topAtEnd)
        lineCount = 50
        renderLayoutFrame(sv, width = 40, height = 10)
        assertEquals(20, sv.getScrollTop(), "ScrollFollow.NONE must keep scrollTop fixed when content grows after scrollToEnd()")

        // 2. HStack flex remainder distributes exact budget without float drift
        val row = HStack(gap = 0).apply {
            add(Text("A"), basis = 0, grow = 1.0)
            add(Text("B"), basis = 0, grow = 1.0)
            add(Text("C"), basis = 0, grow = 1.0)
        }
        val frame = renderLayoutFrame(row, width = 100, height = 1)
        assertEquals(100, visibleWidth(frame.lines.single()))

        // 3. ScrollHistory render cache invalidates on addChild / changed / removeLast / clear
        val hist = ScrollHistory()
        val c1 = Text("first")
        val c2 = Text("second")
        hist.addChild(c1)
        hist.addChild(c2)
        assertEquals(2, hist.render(40).size)
        assertEquals(hist.render(40), hist.render(40))
        c2.setText("second-updated")
        hist.changed(c2)
        assertTrue("second-updated" in hist.render(40).last())
        hist.removeLast()
        assertEquals(1, hist.render(40).size)
        hist.clear()
        assertEquals(0, hist.render(40).size)

        // 4. Markdown default theme uses FG_RESET, #hashtag stays in paragraph, escaped table pipe works
        assertTrue(AnsiColors.FG_RESET in MarkdownTheme().codeInline("x"))
        assertTrue(AnsiColors.FG_RESET in SyntaxTheme().keyword("fun"))

        val md = Markdown("Hello #hashtag world\n\n| Col1 | Col2 |\n| --- | --- |\n| `a | b` | c \\| d |")
        val rendered = md.render(80).map(::stripAnsi)
        assertTrue(rendered.any { "Hello #hashtag world" in it }, "#hashtag must not split paragraph: $rendered")
        assertTrue(rendered.any { "a | b" in it && "c | d" in it }, "Table must preserve inline code pipe and escaped pipe: $rendered")
    }

    @Test
    fun auditHardeningScrollOverflowFuzzyKeysSettingsAnsiSyntaxMarkdownAndStdinBuffer() {
        // 1. ScrollView(NONE).scrollToEnd() BEFORE first layout must NOT blank screen & headViewport caches hits
        val hist = ScrollHistory()
        repeat(200) { i -> hist.addChild(Text("row-$i")) }
        val svPre = ScrollView(hist, follow = ScrollFollow.NONE)
        svPre.scrollToEnd()
        val framePre = renderLayoutFrame(svPre, width = 40, height = 10)
        assertTrue(framePre.lines.any { "row-199" in stripAnsi(it) }, "scrollToEnd() before layout must show tail row-199: ${framePre.lines}")
        val head1 = hist.headViewport(40, 0, 10)
        val head2 = hist.headViewport(40, 0, 10)
        kotlin.test.assertSame(head1, head2, "headViewport must hit cache on identical parameters")

        // 2. Two-pass scrollbar preserves pending scrollToEnd() when scrollbar narrows content width
        val wrapDoc = object : Component {
            override fun render(width: Int): List<String> = List(21) { i ->
                if (width >= 80) "x".repeat(80) else "a".repeat(width) + "\n" + "b"
            }.flatMap { it.split('\n') }
        }
        val svBar = ScrollView(wrapDoc, follow = ScrollFollow.NONE, showScrollbar = true)
        svBar.scrollToEnd()
        renderLayoutFrame(svBar, width = 80, height = 20)
        assertEquals(22, svBar.getScrollTop(), "Two-pass scrollbar width narrowing must preserve scrollToEnd()")

        // 3. Fuzzy filter: '/' splits Windows backslash paths, stable tie-breaking, Turkish Unicode, negative limit
        val winPaths = listOf("src\\main\\App.kt", "docs\\readme.md")
        val pathMatches = dev.pik.tui.input.fuzzyFilterIgnoreCase(winPaths, "src/main") { it }
        assertEquals(listOf("src\\main\\App.kt"), pathMatches)

        val tied = listOf("alpha-0", "alpha-1", "alpha-2", "alpha-3")
        val top2 = dev.pik.tui.input.fuzzyFilterIgnoreCase(tied, "alpha", limit = 2) { it }
        assertEquals(listOf("alpha-0", "alpha-1"), top2, "Top-K fuzzy filter must preserve input order on ties")

        val turkish = dev.pik.tui.input.fuzzyFilterIgnoreCase(listOf("İstanbul"), "istanbul") { it }
        assertEquals(listOf("İstanbul"), turkish)
        assertEquals(emptyList(), dev.pik.tui.input.fuzzyFilterIgnoreCase(tied, "   ", limit = -1) { it })

        // 4. Keys overflow & invalid Unicode codepoints
        kotlin.test.assertNull(parseKey("\u001B[2147483648013u"))
        kotlin.test.assertNull(parseKey("\u001B[55296u")) // surrogate
        kotlin.test.assertNull(parseKey("\u001B[128u")) // C1 control
        kotlin.test.assertNull(parseKey("\u001B[1114112u")) // > 0x10FFFF

        // 5. SettingsList cache hits when themeVersionProvider is supplied even with fresh theme factory
        var themeFactoryCalls = 0
        var version = 1L
        val settingsList = dev.pik.tui.components.SettingsList(
            items = listOf(dev.pik.tui.components.SettingsItem("k", "Label", "val")),
            themeProvider = { themeFactoryCalls++; dev.pik.tui.components.SettingsListTheme() },
            themeVersionProvider = { version },
        )
        val s1 = settingsList.render(60)
        val s2 = settingsList.render(60)
        kotlin.test.assertSame(s1, s2, "SettingsList.render must hit cache when themeVersionProvider is unchanged")
        assertEquals(1, themeFactoryCalls, "themeProvider should not be invoked on cache hit")
        version = 2L
        settingsList.render(60)
        assertEquals(2, themeFactoryCalls)

        // 6. AnsiCodeTracker multi-sequence process(), private CSI, 58 underline color, trailing ;m, colon 4:3 wrap reset
        val tracker = AnsiCodeTracker()
        tracker.process("\u001B[1m\u001B[38;5;196m")
        assertEquals("\u001B[1;38;5;196m", tracker.getActiveCodes())
        tracker.process("\u001B[>4;2m") // XTMODKEYS must NOT toggle underline
        assertEquals("\u001B[1;38;5;196m", tracker.getActiveCodes())
        tracker.process("\u001B[58;5;1m") // underline color sub-args must NOT toggle blink/bold
        assertEquals("\u001B[1;38;5;196m", tracker.getActiveCodes())
        tracker.process("\u001B[31;m") // trailing empty param resets
        assertEquals("", tracker.getActiveCodes())

        val wrappedCurly = dev.pik.tui.util.wrapTextWithAnsi("\u001B[4:3mhello", 80)
        assertTrue(wrappedCurly.single().endsWith("\u001B[24m"), "Colon curly underline 4:3 must emit line-end reset: $wrappedCurly")

        // 7. SyntaxHighlight: 5,000 unclosed /* lines (no O(N^2)), transforming theme fallback, Rust '\'' char literal
        val unclosedInput = buildString {
            repeat(5_000) { append("val x = 1 /* unclosed\n") }
        }
        val highlightedUnclosed = dev.pik.tui.util.SyntaxHighlight.highlightCode(unclosedInput, "kotlin")
        assertEquals(5_001, highlightedUnclosed.size)
        val upperTheme = SyntaxTheme(keyword = { it.uppercase() })
        val upperOut = dev.pik.tui.util.SyntaxHighlight.highlightCode("fun main() {}", "kotlin", upperTheme).single()
        assertTrue("FUN" in stripAnsi(upperOut), "Transforming SyntaxTheme must fall back cleanly: $upperOut")
        val rustOut = dev.pik.tui.util.SyntaxHighlight.highlightCode("let q = '\\''; let x = 1;", "rust").single()
        assertTrue("let x = 1;" in stripAnsi(rustOut))

        // 8. Markdown multi-backtick table cell & escaped trailing backslash; StdinBuffer ESC + paste
        val md2 = Markdown("| A | B |\n| --- | --- |\n| ``a | b`` | trail\\\\ |")
        val md2Lines = md2.render(80).map(::stripAnsi)
        assertTrue(md2Lines.any { "a | b" in it && "trail\\" in it }, "Markdown table must handle multi-backtick & \\\\|: $md2Lines")

        val emittedBuf = mutableListOf<String>()
        val pastes = mutableListOf<String>()
        val sbuf = StdinBuffer(onData = { emittedBuf += it }, onPaste = { pastes += it })
        sbuf.process("\u001B\u001B[200~hello\u001B[201~")
        assertEquals(listOf("\u001B"), emittedBuf)
        assertEquals(listOf("hello"), pastes)

        // 9. TUI REGULAR mode with showHardwareCursor = true + capturing overlay
        val vtHw = VirtualTerminal(columns = 50, rows = 10)
        val tuiHw = TUI(vtHw, mode = TuiMode.REGULAR, showHardwareCursor = true)
        val inpHw = Input().apply { setValue("hi") }
        tuiHw.addChild(inpHw)
        tuiHw.setFocus(inpHw)
        tuiHw.start()
        var selectedIdx = 0
        val modalHw = object : Component {
            override val capturesViewportInput: Boolean = true
            override fun render(width: Int): List<String> = listOf("sel=$selectedIdx")
        }
        val hHw = tuiHw.showOverlay(modalHw, OverlayOptions(width = 20))
        tuiHw.renderNow(force = true)
        vtHw.clearWrites()
        selectedIdx = 1
        tuiHw.renderNow()
        assertTrue(vtHw.plainScreenText().contains("sel=1"))
        hHw.hide()
        tuiHw.stop()
    }
}
