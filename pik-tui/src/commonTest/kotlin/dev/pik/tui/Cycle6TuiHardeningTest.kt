package dev.pik.tui

import dev.pik.tui.components.Markdown
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.Text
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TextSelection
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.KITTY_DA1_QUERY_SEQUENCE
import dev.pik.tui.input.KITTY_POP_SEQUENCE
import dev.pik.tui.input.KITTY_PUSH_DISAMBIGUATE
import dev.pik.tui.input.KITTY_QUERY_SEQUENCE
import dev.pik.tui.input.KittyProtocolNegotiator
import dev.pik.tui.input.encodeOsc52Clipboard
import dev.pik.tui.input.isPrimaryDeviceAttributesResponse
import dev.pik.tui.input.parseKey
import dev.pik.tui.input.parseKittyQueryResponse
import dev.pik.tui.input.shouldProbeKittyProtocol
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.extractPlainColumnRange
import dev.pik.tui.util.highlightColumnRangeWithAnsi
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Cycle6TuiHardeningTest {

    @Test
    fun kittyProtocolNegotiatorProbesActivatesConsumesDa1AndRestoresCleanly() {
        assertEquals(0, parseKittyQueryResponse("\u001B[?0u"))
        assertEquals(3, parseKittyQueryResponse("\u001B[?3u"))
        assertNull(parseKittyQueryResponse("\u001B[97u"))
        assertNull(parseKittyQueryResponse("\u001B[?u"))
        assertTrue(isPrimaryDeviceAttributesResponse("\u001B[?62;1;2;6;22c"))
        assertFalse(isPrimaryDeviceAttributesResponse("\u001B[c"))
        assertFalse(shouldProbeKittyProtocol("dumb", null))
        assertFalse(shouldProbeKittyProtocol("xterm-256color", "1"))
        assertTrue(shouldProbeKittyProtocol("xterm-256color", null))

        // 1. Kitty-capable terminal lifecycle on VirtualTerminal
        val vt = VirtualTerminal(columns = 80, rows = 24, isTty = true, negotiateKittyProtocol = true)
        val received = mutableListOf<String>()
        vt.start(onInput = { received += it }, onResize = {})
        assertTrue(vt.writes.any { it == KITTY_QUERY_SEQUENCE + KITTY_DA1_QUERY_SEQUENCE })
        assertFalse(vt.kittyProtocolActive)

        // Terminal responds with Kitty query reply -> pushes CSI > 1 u and consumes reply
        vt.sendInput("\u001B[?0u")
        assertTrue(vt.kittyProtocolActive)
        assertTrue(vt.writes.contains(KITTY_PUSH_DISAMBIGUATE))
        assertTrue(received.isEmpty(), "Kitty query response must not leak to app input")

        // Trailing DA1 sentinel is also consumed silently
        vt.sendInput("\u001B[?62;22c")
        assertTrue(received.isEmpty(), "Trailing DA1 sentinel must not leak to app input")

        // Real Kitty CSI-u keystroke (Shift+Enter) passes through cleanly
        vt.sendInput("\u001B[13;2u")
        assertEquals(listOf("\u001B[13;2u"), received)
        assertEquals("shift+enter", parseKey(received.single()))

        // Stop pops Kitty mode idempotently
        vt.stop()
        assertFalse(vt.kittyProtocolActive)
        assertEquals(1, vt.writes.count { it == KITTY_POP_SEQUENCE })
        vt.stop()
        assertEquals(1, vt.writes.count { it == KITTY_POP_SEQUENCE })

        // 2. Legacy non-Kitty terminal (DA1 arrives without Kitty reply)
        val legacyVt = VirtualTerminal(columns = 80, rows = 24, isTty = true, negotiateKittyProtocol = true)
        val legacyInput = mutableListOf<String>()
        legacyVt.start(onInput = { legacyInput += it }, onResize = {})
        legacyVt.sendInput("\u001B[?1;2c")
        assertFalse(legacyVt.kittyProtocolActive)
        assertTrue(legacyInput.isEmpty(), "DA1 response on legacy terminal must be consumed")
        assertFalse(legacyVt.writes.contains(KITTY_PUSH_DISAMBIGUATE))
        legacyVt.stop()
        assertFalse(legacyVt.writes.contains(KITTY_POP_SEQUENCE))

        // 3. Terminal that never answers probe: user's first keystroke settles probe without dropping input
        val silentNeg = KittyProtocolNegotiator()
        val silentWrites = mutableListOf<String>()
        silentNeg.beginProbe { silentWrites += it }
        assertTrue(silentNeg.isProbing)
        assertFalse(silentNeg.handleInput("a") { silentWrites += it })
        assertFalse(silentNeg.isProbing)
        assertFalse(silentNeg.isActive)
    }

    @Test
    fun osc52ClipboardEncodingAndTerminalWriteRespectBoundsAndTty() {
        val ascii = encodeOsc52Clipboard("hello")
        assertEquals("\u001B]52;c;aGVsbG8=\u0007", ascii)
        val unicode = encodeOsc52Clipboard("你好🚀")
        assertNotNull(unicode)
        assertTrue(unicode.startsWith("\u001B]52;c;") && unicode.endsWith("\u0007"))
        assertNull(encodeOsc52Clipboard(""))
        assertNull(encodeOsc52Clipboard("a".repeat(200), maxBytes = 100))

        val ttyVt = VirtualTerminal(isTty = true)
        assertTrue(ttyVt.writeOsc52Clipboard("copied"))
        assertTrue(ttyVt.writes.last().startsWith("\u001B]52;c;"))

        val pipeVt = VirtualTerminal(isTty = false)
        assertFalse(pipeVt.writeOsc52Clipboard("copied"))
        assertTrue(pipeVt.writes.isEmpty())
    }

    @Test
    fun fullscreenMouseDragSelectionHighlightsAndExtractsCleanlyWithWideCharsAndPaneBounds() {
        // 1. ANSI column-range highlight preserves width and survives mid-selection SGR reset
        val colored = "${AnsiColors.fg256(39)}Hello${AnsiColors.RESET} 世界!"
        val highlighted = highlightColumnRangeWithAnsi(colored, startCol = 2, endColExclusive = 10)
        assertEquals(visibleWidth(colored), visibleWidth(highlighted))
        assertEquals("Hello 世界!", stripAnsi(highlighted))
        assertTrue("\u001B[7m" in highlighted && "\u001B[27m" in highlighted)
        // Must re-assert reverse video after RESET inside selection
        assertTrue("${AnsiColors.RESET}\u001B[7m" in highlighted)
        assertEquals("llo 世", extractPlainColumnRange(colored, startCol = 2, endColExclusive = 8))

        // 2. TUI fullscreen button-event mouse tracking (?1002h) + multi-row selection + reverse drag + pane clamp
        val vt = VirtualTerminal(columns = 40, rows = 8, isTty = true)
        val tui = TUI(vt, mode = TuiMode.FULLSCREEN)
        tui.setLayoutRoot(
            Text(
                "LEFT-ROW-0   | RIGHT-0\n" +
                    "LEFT-ROW-1   | RIGHT-1\n" +
                    "LEFT-ROW-2   | RIGHT-2",
            ),
        )
        tui.start()
        assertTrue(vt.writes.any { "\u001B[?1002h" in it && "\u001B[?1006h" in it })

        // Reverse drag from row 2 col 7 up to row 0 col 5 clamped to left pane [0..12]
        tui.setSelection(TextSelection(anchorRow = 2, anchorCol = 7, focusRow = 0, focusCol = 5, minCol = 0, maxCol = 12))
        tui.renderNow()
        val extracted = tui.extractSelectedText()
        assertEquals("ROW-0\nLEFT-ROW-1\nLEFT-ROW", extracted)
        assertFalse("RIGHT" in extracted, "Pane-clamped selection must never capture right pane text")
        assertTrue(vt.getRenderedLines()[1].contains("\u001B[7m"))

        assertTrue(tui.clearSelection())
        tui.renderNow()
        assertEquals("", tui.extractSelectedText())

        tui.stop()
        assertTrue(vt.writes.any { "\u001B[?1002l" in it && "\u001B[?1000l" in it })
    }

    @Test
    fun markdownIncrementalParagraphStreamingMatchesFullRenderBitForBit() {
        val theme = MarkdownTheme()
        val scenarios = listOf(
            // Long mixed paragraph with bold/code/italic/links/CJK/emoji + fence + list + exact-width trailing spaces
            buildString {
                append("## Heading One — 架构分析\n\n")
                repeat(12) { i ->
                    append("Token $i explains incremental **bold $i** caching with `code($i)`, *italic*, [link](https://pi.dev/$i) and 中文说明🚀. ")
                    if (i % 3 == 2) append("\n")
                }
                append("\n```kotlin\nfun demo(x: Int) = x + 1\n```\n\n")
                append("Paragraph ending right before bullet without blank line\n- item alpha\n- item beta\n\n")
                append("Before table\n| ColA | ColB |\n|---|---|\n| 1 | 2 |\n")
            },
            // Unclosed inline syntax spanning multiple chunks before closing
            "Start with **unclosed bold that wraps across multiple long lines and only closes much later in the paragraph** followed by `inline code spanning chunks` and [a delayed link label](https://example.com/ok) done.",
            // CRLF line endings split across chunk boundaries
            "First CRLF paragraph line one\r\nSecond CRLF line two with **bold**\r\n\r\nThird block after blank CRLF\r\n",
        )

        for (doc in scenarios) {
            for (chunkSize in listOf(3, 11, 37)) {
                for (width in listOf(42, 80, 100)) {
                    val inc = Markdown("", paddingX = 1, paddingY = 1, theme = theme)
                    val acc = StringBuilder(doc.length)
                    var pos = 0
                    while (pos < doc.length) {
                        val end = minOf(doc.length, pos + chunkSize)
                        val delta = doc.substring(pos, end)
                        acc.append(delta)
                        inc.appendText(delta)
                        val got = inc.render(width)
                        val expected = Markdown(acc.toString(), paddingX = 1, paddingY = 1, theme = theme).render(width)
                        assertEquals(
                            expected,
                            got,
                            "Incremental Markdown mismatch at pos=$end chunkSize=$chunkSize width=$width",
                        )
                        pos = end
                    }
                }
            }
        }
    }

    @Test
    fun markdownIncrementalParagraphHandlesPipeTableConversionSetTextTruncationAndPathologicalFuzz() {
        val theme = MarkdownTheme()

        // 1. Committed wrapped paragraph line turning into a pipe table header mid-stream
        run {
            val doc1 = "First paragraph line\nHeader A Header B Header C | Col2\n|---|---|\n| x | y |"
            val inc = Markdown("", paddingX = 0, paddingY = 0, theme = theme)
            val chunks = listOf("First paragraph line\nHeader A Header B Header C", " | Col2\n|---|---|\n| x | y |")
            val acc = StringBuilder()
            for (c in chunks) {
                acc.append(c)
                inc.appendText(c)
                assertEquals(
                    Markdown(acc.toString(), paddingX = 0, paddingY = 0, theme = theme).render(20),
                    inc.render(20),
                    "Pipe table conversion on line 1 after paragraph commit failed",
                )
            }

            // Same when line 0 itself commits before ` | Col2\n|---|---|` arrives
            val inc0 = Markdown("", paddingX = 0, paddingY = 0, theme = theme)
            val c0a = "Header Alpha Beta Gamma Delta"
            val c0b = " | Col2\n|---|---|\n| 1 | 2 |"
            inc0.appendText(c0a)
            assertEquals(Markdown(c0a, 0, 0, theme).render(16), inc0.render(16))
            inc0.appendText(c0b)
            assertEquals(
                Markdown(c0a + c0b, 0, 0, theme).render(16),
                inc0.render(16),
                "Pipe table conversion on line 0 after paragraph commit failed",
            )
        }

        // 2. setText truncation back to Block 1 must invalidate stale trailing para/fence/list caches
        run {
            val mdPara = Markdown("", 0, 0, theme)
            mdPara.appendText("Block One\n\nWord1 word2 word3 word4 word5 word6")
            mdPara.render(16)
            mdPara.setText("Block One")
            assertEquals(Markdown("Block One", 0, 0, theme).render(16), mdPara.render(16))
            mdPara.appendText(" extended suffix text")
            assertEquals(
                Markdown("Block One extended suffix text", 0, 0, theme).render(16),
                mdPara.render(16),
                "Stale paragraph cache leaked after setText truncation",
            )

            val mdFence = Markdown("", 0, 0, theme)
            mdFence.appendText("Block One\n\n```kotlin\nval x = 1\nval y = 2\n")
            mdFence.render(24)
            mdFence.setText("Block One")
            assertEquals(Markdown("Block One", 0, 0, theme).render(24), mdFence.render(24))
            mdFence.appendText(" more text")
            assertEquals(
                Markdown("Block One more text", 0, 0, theme).render(24),
                mdFence.render(24),
                "Stale fence cache leaked after setText truncation",
            )

            val mdList = Markdown("", 0, 0, theme)
            mdList.appendText("Block One\n\n- item 1\n- item 2\n")
            mdList.render(24)
            mdList.setText("Block One")
            assertEquals(Markdown("Block One", 0, 0, theme).render(24), mdList.render(24))
            mdList.appendText(" more text")
            assertEquals(
                Markdown("Block One more text", 0, 0, theme).render(24),
                mdList.render(24),
                "Stale list cache leaked after setText truncation",
            )
        }

        // 3. Pathological differential fuzzing (CJK/ZWJ/combining, unclosed markers, trailing spaces,
        //    blank-with-spaces, mid-stream width/bgFn flips, and direct block transitions)
        val fuzzDocs = listOf(
            "   Indented line0 with trailing   \n   line1 continuation   \n   \nNext after spaces-blank",
            "你好世界测试换行边界👨‍👩‍👧‍👦与e\u0301组合字符**加粗跨行测试**以及`行内代码`和普通文本继续输出。",
            "Prefix ***bold-italic*** and [cite 1] then [real *link*](https://pi.dev/x) plus ~~strike across many words here~~ end.",
            "Long paragraph alpha beta gamma delta epsilon\n# Direct Heading\nMore para alpha beta gamma delta\n> Direct quote\nMore para alpha beta gamma delta\n1. Direct ordered\nMore para alpha beta gamma delta\n---",
            "Word1 word2 word3 word4 *still unclosed italic across several wrapped lines without ever closing",
            "Lone CR line1\rLone CR line2\r\rAfter double CR",
        )
        val bg: (String) -> String = { "\u001B[48;5;236m$it\u001B[0m" }
        for ((docIdx, doc) in fuzzDocs.withIndex()) {
            for (chunkSize in listOf(1, 5, 13)) {
                for (width in listOf(15, 24, 48)) {
                    val inc = Markdown("", paddingX = 1, paddingY = 0, theme = theme)
                    val acc = StringBuilder()
                    var pos = 0
                    var step = 0
                    while (pos < doc.length) {
                        val end = minOf(doc.length, pos + chunkSize)
                        val delta = doc.substring(pos, end)
                        acc.append(delta)
                        inc.appendText(delta)
                        val curW = if (step % 17 == 11) width + 7 else width
                        inc.bgFn = if (step % 19 == 13) bg else null
                        val expected = Markdown(acc.toString(), paddingX = 1, paddingY = 0, theme = theme, bgFn = inc.bgFn).render(curW)
                        assertEquals(
                            expected,
                            inc.render(curW),
                            "Fuzz mismatch doc=$docIdx pos=$end chunk=$chunkSize w=$curW bg=${inc.bgFn != null}",
                        )
                        pos = end
                        step++
                    }
                }
            }
        }
    }

    @Test
    fun highlightColumnRangePreservesTrailingReverseBadgeAndColonSgrReset() {
        // Selecting "abc" right before a reverse-video badge must close \x1b[27m BEFORE badge's \x1b[7m
        val lineWithBadge = "abc\u001B[7mBADGE\u001B[27m"
        val hiBadge = highlightColumnRangeWithAnsi(lineWithBadge, startCol = 0, endColExclusive = 3)
        assertEquals("\u001B[7mabc\u001B[27m\u001B[7mBADGE\u001B[27m", hiBadge)

        // Selecting "abc" right before \x1b[0m must not emit spurious \x1b[7m\x1b[27m after \x1b[0m
        val lineWithReset = "abc\u001B[0mdef"
        val hiReset = highlightColumnRangeWithAnsi(lineWithReset, startCol = 0, endColExclusive = 3)
        assertEquals("\u001B[7mabc\u001B[27m\u001B[0mdef", hiReset)

        // Colon-separated truecolor followed by ;0m inside selection must re-assert reverse video
        val colonReset = "ab\u001B[38:2:255:0:0;0mcd"
        val hiColon = highlightColumnRangeWithAnsi(colonReset, startCol = 0, endColExclusive = 4)
        assertTrue("\u001B[38:2:255:0:0;0m\u001B[7m" in hiColon)
        assertEquals(visibleWidth(colonReset), visibleWidth(hiColon))

        // Half-wide CJK boundary does not shift width or tear characters
        val cjk = "A你好B"
        val hiCjk = highlightColumnRangeWithAnsi(cjk, startCol = 2, endColExclusive = 4)
        assertEquals(visibleWidth(cjk), visibleWidth(hiCjk))
        assertEquals("A你好B", stripAnsi(hiCjk))
        assertEquals("你好", extractPlainColumnRange(cjk, startCol = 2, endColExclusive = 4))
    }

    @Test
    fun kittyProtocolNegotiatorConsumesDelayedDa1AfterEarlyTypeahead() {
        val neg = KittyProtocolNegotiator()
        val writes = mutableListOf<String>()
        neg.beginProbe { writes += it }
        assertTrue(neg.isProbing)
        // Early user typeahead arrives before terminal responds to CSI ? u / CSI c
        assertFalse(neg.handleInput("a") { writes += it })
        assertFalse(neg.isProbing)
        // Delayed DA1 reply arriving over SSH must STILL be consumed instead of leaking to TUI
        assertTrue(neg.handleInput("\u001B[?62;1;2;6c") { writes += it }, "Delayed DA1 reply must be consumed")
        // Normal subsequent keystrokes pass through
        assertFalse(neg.handleInput("b") { writes += it })
    }
}
