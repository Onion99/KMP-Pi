package dev.pik.tui

import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Editor
import dev.pik.tui.components.HStack
import dev.pik.tui.components.Input
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.SelectItem
import dev.pik.tui.components.SelectList
import dev.pik.tui.components.SettingsItem
import dev.pik.tui.components.SettingsList
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.OverlayAnchor
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import dev.pik.tui.input.AutocompleteItem
import dev.pik.tui.input.AutocompleteProvider
import dev.pik.tui.input.AutocompleteSuggestions
import dev.pik.tui.input.AppliedCompletion
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.StdinBuffer
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.compositeTuiLine
import dev.pik.tui.util.normalizeTerminalOutput
import dev.pik.tui.util.prevGraphemeStart
import dev.pik.tui.util.sliceByColumn
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cycle4TuiHardeningTest {

    @Test
    fun tuiStartsTerminalBeforeAltScreenAndIsolatesOverlayFakeCursors() {
        val callOrder = mutableListOf<String>()
        val baseVt = VirtualTerminal(columns = 60, rows = 12)
        val spyTerminal = object : dev.pik.tui.core.Terminal by baseVt {
            override fun start(onInput: (String) -> Unit, onResize: () -> Unit) {
                callOrder += "terminal.start"
                baseVt.start(onInput, onResize)
            }

            override fun write(data: String) {
                if ("\u001B[?1049h" in data) callOrder += "write.altScreen"
                baseVt.write(data)
            }
        }
        val tui = TUI(terminal = spyTerminal, mode = TuiMode.FULLSCREEN)
        val input = Input(placeholder = "base").apply { setValue("hello") }
        tui.setLayoutRoot(input)
        tui.setFocus(input)
        tui.start()
        assertEquals(listOf("terminal.start", "write.altScreen"), callOrder.take(2))

        // Show an overlay with its own Input; base Input's fake cursor must NOT leak as active reverse video or APC marker
        val modalInput = Input(placeholder = "modal").apply { setValue("q") }
        tui.showOverlay(modalInput, OverlayOptions(widthPercent = 50, anchor = OverlayAnchor.CENTER))
        tui.renderNow(force = true)

        val rawLines = baseVt.getRenderedLines()
        assertTrue(rawLines.none { CURSOR_MARKER in it || FAKE_CURSOR_START in it }, "No raw internal cursor markers may leak")
        // Verify zero-diff render skips redundant terminal.write
        val writesBefore = baseVt.writes.size
        tui.renderNow(force = false)
        assertEquals(writesBefore, baseVt.writes.size, "Zero-diff fullscreen frame must skip terminal.write()")
        tui.stop()
    }

    @Test
    fun ansiSanitizationOsc8ClosureAndUnicodeWidths() {
        // 1. Non-SGR CSI / non-OSC-8 OSC / C0 controls stripped while valid SGR & OSC-8 survive
        val hostile = "\u001B[31mok\u001B[0m\u001B[2J\u001B]52;c;ZGF0YQ==\u0007\r\u0007!"
        val cleaned = normalizeTerminalOutput(hostile)
        assertTrue("\u001B[31mok\u001B[0m" in cleaned)
        assertFalse("\u001B[2J" in cleaned, "CSI clear screen must be stripped")
        assertFalse("52;c" in cleaned, "OSC 52 clipboard injection must be stripped")
        assertFalse("\u0007" in cleaned && "52" in cleaned)
        assertFalse("\r" in cleaned)

        // 2. Hyperlink URL sanitization blocks control chars / ST breakout
        val badLink = AnsiColors.hyperlink(text = "click", url = "https://ok.test/\u0007\u001B]52;c;xx\u0007")
        assertFalse("\u001B]52;" in badLink)
        assertEquals("click", stripAnsi(badLink))

        // 3. Parameterized OSC-8 closes properly across wrap, blank line, sliceByColumn, and compositeTuiLine
        val osc8 = "\u001B]8;id=abc;https://example.com\u0007hello world\n\nnext\u001B]8;;\u0007"
        val wrapped = wrapTextWithAnsi(osc8, 8)
        for (line in wrapped) {
            if ("\u001B]8;id=abc" in line) {
                assertTrue("\u001B]8;;\u0007" in line, "Wrapped OSC-8 line must close hyperlink: $line")
            }
        }
        val sliced = sliceByColumn("\u001B]8;id=k;https://a.test\u0007abcdef\u001B]8;;\u0007", 0, 3)
        assertTrue("\u001B]8;;\u0007" in sliced, "sliceByColumn must close active OSC-8 hyperlink")
        val composited = compositeTuiLine(
            baseLine = "\u001B[44m" + " ".repeat(20) + "\u001B[0m",
            overlayLine = "OVR",
            col = 4,
            overlayWidth = 3,
            totalWidth = 20,
        )
        assertEquals(20, visibleWidth(composited))

        // 4. NFD Japanese voiced mark U+3099 (ka + dakuten -> width 2, NOT 4) and VS15 text presentation (width 1)
        assertEquals(2, visibleWidth("\u304B\u3099"))
        assertEquals(1, visibleWidth("\u2764\uFE0E"))
        // O(1) prevGraphemeStart on CJK string
        val cjk = "你好世界"
        assertEquals(3, prevGraphemeStart(cjk, 4))
        assertEquals(2, prevGraphemeStart(cjk, 3))

        // 5. Orphan FAKE_CURSOR_START cleaned on truncation
        val orphan = "ab${FAKE_CURSOR_START}cd"
        val truncated = truncateToWidth(orphan, 3)
        assertFalse(FAKE_CURSOR_START in truncated)
    }

    @Test
    fun stackMultiPassFreezeHStackVisibleAndScrollViewAbsoluteLazyRendering() {
        // 1. Multi-pass flex shrink freeze: child A hits minSize=15, remaining deficit shifts to child B
        val childA = Text("A")
        val childB = Text("B")
        val hstack = HStack().apply {
            add(childA, basis = 20, shrink = 1.0, minSize = 15)
            add(childB, basis = 20, shrink = 1.0, minSize = 5)
            add(Text("HIDDEN"), basis = 10, visible = { _, _ -> false })
        }
        val rendered = renderLayoutFrame(hstack, width = 25, height = 1).lines
        assertEquals(1, rendered.size)
        assertEquals(25, visibleWidth(rendered[0]))
        assertFalse("HIDDEN" in rendered[0], "HStack must honor visible predicate")

        // 2. ScrollView ABSOLUTE mode uses lazy ScrollHistory.headViewport (does NOT render all 4,000 items!)
        var renderCalls = 0
        val history = ScrollHistory()
        repeat(4_000) { idx ->
            history.addChild(
                object : Component {
                    override fun render(width: Int): List<String> {
                        renderCalls++
                        return listOf("item-$idx")
                    }
                },
            )
        }
        val sv = ScrollView(child = history, follow = ScrollFollow.END)
        renderLayoutFrame(sv, width = 40, height = 20) // establish contentHeight = 4000
        sv.scrollToStart()
        sv.scrollBy(20) // switches to ABSOLUTE anchor mode at row 20
        renderCalls = 0
        val frame = renderLayoutFrame(sv, width = 40, height = 20).lines
        assertEquals(20, frame.size)
        assertTrue("item-20" in stripAnsi(frame[0]), "Expected item-20 at top, got '${stripAnsi(frame[0])}'")
        assertTrue(renderCalls < 100, "ABSOLUTE ScrollView on ScrollHistory must render lazily, got $renderCalls calls")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inputNarrowClipEditorAutocompleteMarkdownTableAndFenceAndStdinSurrogate() = runTest {
        // 1. Input narrow width never splits APC marker or exceeds width
        val inp = Input().apply {
            focused = true
            setValue("abcdefghij")
        }
        for (w in listOf(3, 5, 8)) {
            val lines = inp.render(w)
            assertTrue(lines.all { visibleWidth(it) <= w }, "Input overflowed width $w")
        }

        // 2. Editor closes stale autocomplete when deleting `/` trigger, and supports idleStatusLeftProvider
        val vt = VirtualTerminal(columns = 60, rows = 15)
        val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, scope = this)
        val editor = Editor(tui = tui, scope = this)
        tui.setLayoutRoot(editor)
        tui.start()
        editor.idleStatusLeftProvider = { "ToastInBorder" }
        editor.setAutocompleteProvider(
            object : AutocompleteProvider {
                override suspend fun getSuggestions(lines: List<String>, cursorLine: Int, cursorCol: Int, force: Boolean): AutocompleteSuggestions? {
                    val line = lines.getOrNull(cursorLine).orEmpty()
                    return if (line.startsWith("/")) {
                        AutocompleteSuggestions(listOf(AutocompleteItem("/help", "/help")), "/")
                    } else null
                }

                override fun applyCompletion(lines: List<String>, cursorLine: Int, cursorCol: Int, item: AutocompleteItem, prefix: String) =
                    AppliedCompletion(listOf(item.value), 0, item.value.length)
            },
        )
        editor.handleInput("/")
        advanceUntilIdle()
        assertTrue(editor.isAutocompleteOpen())
        editor.handleInput("\u007F") // backspace deletes `/` -> autocomplete must close!
        advanceUntilIdle()
        assertFalse(editor.isAutocompleteOpen(), "Deleting `/` trigger must close stale autocomplete")
        assertTrue("ToastInBorder" in stripAnsi(editor.render(60)[0]))
        tui.stop()

        // 3. Markdown 4-backtick nested code fence, narrow table fitting, and inline bold inside link
        val mdSrc = """
            See [**bold** link](https://example.com)

            ````markdown
            ```kotlin
            val x = 1
            ```
            ````

            | ColumnOneHeader | ColumnTwoHeader | ColumnThreeHeader |
            | --- | --- | --- |
            | longvaluealpha | longvaluebeta | longvaluegamma |
        """.trimIndent()
        val md = Markdown(text = mdSrc, paddingX = 2)
        for (w in listOf(28, 48, 80)) {
            val lines = md.render(w)
            assertTrue(lines.all { visibleWidth(it) <= w }, "Markdown overflowed width $w:\n${lines.joinToString("\n")}")
        }
        val widePlain = md.render(80).joinToString("\n") { stripAnsi(it) }
        assertTrue("```kotlin" in widePlain, "4-backtick fence must not close early on inner 3-backtick fence")
        assertTrue("bold link" in widePlain)

        // 4. StdinBuffer preserves UTF-16 surrogate pair split across chunks
        val emitted = mutableListOf<String>()
        val buf = StdinBuffer(onData = { emitted += it })
        val rocket = "🚀"
        buf.process(rocket.substring(0, 1))
        assertTrue(emitted.isEmpty(), "Trailing lone high surrogate must wait for low surrogate")
        buf.process(rocket.substring(1, 2))
        assertEquals(listOf("🚀"), emitted)

        // 5. Box narrow width + SettingsList Kitty CSI-u space toggle
        val box = Box(bordered = true, borderStyle = BorderStyle.ROUNDED).apply { addChild(Text("hello")) }
        assertTrue(box.render(6).all { visibleWidth(it) <= 6 })
        var toggled = "off"
        val sl = SettingsList(
            items = listOf(SettingsItem("k", "VeryLongSettingLabelName", "off", listOf("off", "on"))),
            onChange = { _, v -> toggled = v },
            onCancel = {},
        )
        sl.handleInput("\u001B[32u") // Kitty CSI-u space
        assertEquals("on", toggled)
        assertTrue(sl.render(24).all { visibleWidth(it) <= 24 })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun auditRegressionsScrollHistoryAbsoluteResizeNonCapturingOverlayAnsiStackMarkdownAndNarrowWidths() = runTest {
        // 1. ScrollHistory ABSOLUTE mode widening terminal past new maxTop must clamp & re-slice (NOT blank!)
        val history = ScrollHistory()
        repeat(200) { idx ->
            history.addChild(
                object : Component {
                    override fun render(width: Int): List<String> =
                        if (width <= 40) listOf("row-$idx-a", "row-$idx-b") else listOf("row-$idx-wide")
                },
            )
        }
        val sv = ScrollView(child = history, follow = ScrollFollow.END)
        renderLayoutFrame(sv, width = 40, height = 20)
        sv.scrollToStart()
        sv.scrollBy(350) // ABSOLUTE scrollTop = 350 (out of 400 rows)
        val widened = renderLayoutFrame(sv, width = 80, height = 20).lines
        val widenedPlain = widened.joinToString("\n") { stripAnsi(it) }
        assertTrue("row-199-wide" in widenedPlain, "Widening in ABSOLUTE mode must re-slice clamped bottom viewport, got:\n$widenedPlain")
        assertTrue(sv.isFollowingEnd(), "Clamping to bottom under ScrollFollow.END must re-attach followingEnd")

        // 2. Non-capturing FULLSCREEN overlay must preserve base hardware cursor & not force reverse video
        val vt = VirtualTerminal(columns = 60, rows = 10)
        val tui = TUI(terminal = vt, mode = TuiMode.FULLSCREEN, showHardwareCursor = true, scope = this)
        val baseInput = Input(placeholder = "base").apply { setValue("abc") }
        tui.setLayoutRoot(baseInput)
        tui.setFocus(baseInput)
        tui.start()
        vt.clearWrites()
        tui.showOverlay(Text("HUD"), OverlayOptions(nonCapturing = true, anchor = OverlayAnchor.TOP_RIGHT))
        tui.renderNow(force = true)
        val allWritten = vt.writes.joinToString("")
        assertTrue("\u001B[?25h" in allWritten, "Non-capturing overlay must preserve base hardware cursor visibility")
        assertFalse("\u001B[7m" in vt.getRenderedLines()[0], "Base input must not be forced into reverse-video cursor under non-capturing overlay")
        tui.stop()

        // 3. Flex-shrink with grow = 0.0 must preserve full budget (not drop N - 1 remainder pixels)
        val fiveShrink = HStack().apply {
            repeat(5) { i -> add(Text("C$i"), basis = 10, grow = 0.0, shrink = 1.0, minSize = 0) }
        }
        val shrinkRow = renderLayoutFrame(fiveShrink, width = 24, height = 1).lines.single()
        assertEquals(24, visibleWidth(shrinkRow))
        assertTrue("C4" in stripAnsi(shrinkRow))

        // 4. normalizeTerminalOutput & hyperlink block APC, private CSI ...m, and C1 8-bit controls
        val hostile = "\u001B_Ga=T,f=32;AAAA\u001B\\\u001B[>4;2m\u001B[?4m\u009B2J\u001B[32mok\u001B[0m"
        val cleaned = normalizeTerminalOutput(hostile)
        assertEquals("2J\u001B[32mok\u001B[0m", cleaned)
        val c1Link = AnsiColors.hyperlink("link", "https://a.test/\u009C\u009D52;c;xx\u0007")
        assertFalse('\u009C' in c1Link || '\u009D' in c1Link)

        // 5. Markdown streaming-vs-fresh parity with non-padding codeBlockLineBg & narrow width no-overflow
        val customTheme = MarkdownTheme(codeBlockLinePrefix = { "│  " }, codeBlockLineBg = { line, w -> " " + truncateToWidth(line, (w - 2).coerceAtLeast(4)) + " " })
        val streamedMd = Markdown(text = "", paddingX = 2, theme = customTheme)
        streamedMd.appendText("```kotlin\nval x = 1\n```\n\nNext")
        val freshMd = Markdown(text = "```kotlin\nval x = 1\n```\n\nNext", paddingX = 2, theme = customTheme)
        assertEquals(freshMd.render(40), streamedMd.render(40), "Streaming and fresh Markdown must match for custom codeBlockLineBg")
        assertTrue(freshMd.render(12).all { visibleWidth(it) <= 12 }, "Narrow Markdown with paddingX=2 and codeBlockLineBg must not overflow")

        // 6. Autocomplete empty prefix preserves `/cd ` and `@` re-anchor ignores email `@`
        val ac = CombinedAutocompleteProvider({ emptyList() })
        val cmdRes = ac.applyCompletion(listOf("/cd "), 0, 4, AutocompleteItem("/usr/local", "/usr/local"), prefix = "")
        assertEquals("/cd /usr/local ", cmdRes.lines.single())
        val emailRes = ac.applyCompletion(listOf("user@example.com hello"), 0, 22, AutocompleteItem("@src/Main.kt", "@src/Main.kt"), prefix = "@src")
        assertTrue(emailRes.lines.single().startsWith("user@example.com "), "Email `@` must not be clobbered: ${emailRes.lines.single()}")

        // 7. Narrow-width Input/Box/Editor (0..4) never overflow and StdinBuffer preserves surrogate at 4096 boundary
        val narrowInput = Input(prompt = "> ").apply { focused = true; setValue("hello") }
        for (w in 0..4) assertTrue(narrowInput.render(w).all { visibleWidth(it) <= w }, "Input overflowed width $w")
        val narrowBox = Box(bordered = true, paddingX = 2).apply { addChild(Text("hello")) }
        for (w in 0..6) assertTrue(narrowBox.render(w).all { visibleWidth(it) <= w }, "Box overflowed width $w")
        val narrowEditor = Editor(tui = tui, scope = this).apply { setText("hello") }
        for (w in 1..4) assertTrue(narrowEditor.render(w).all { visibleWidth(it) <= w }, "Editor overflowed width $w")

        val emitted = mutableListOf<String>()
        val sbuf = StdinBuffer(onData = { emitted += it }, coalescePrintable = true)
        sbuf.process("a".repeat(4095) + "🚀" + "b")
        assertEquals("a".repeat(4095) + "🚀" + "b", emitted.joinToString(""))
        assertTrue(emitted.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() }, "Surrogate pair split across 4096 boundary")
    }
}
