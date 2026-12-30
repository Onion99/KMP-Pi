package dev.pik.tui

import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.renderLayoutFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScrollHistoryTest {
    private class Row(var text: String) : Component {
        var renders = 0
        override fun render(width: Int): List<String> {
            renders++
            return if (text.isEmpty()) emptyList() else text.chunked(width)
        }
    }

    @Test
    fun changingHeightWidthVersionAndEmptyRowsKeepsOffsetsInSync() {
        var version = 0L
        val history = ScrollHistory { version }
        val a = Row("")
        val b = Row("abcdef")
        val c = Row("last")
        listOf(a, b, c).forEach(history::addChild)
        val scroll = ScrollView(history, follow = ScrollFollow.END)
        fun frame(width: Int) = renderLayoutFrame(scroll, width, 3).lines
        assertEquals(listOf("def", "las", "t"), frame(3))
        scroll.scrollToStart()
        assertEquals(listOf("abc", "def", "las"), frame(3))
        a.text = "top"
        history.changed(a)
        assertEquals(listOf("top", "abc", "def"), frame(3))
        assertEquals(1, c.renders)
        b.text = ""
        history.changed(b)
        assertEquals(listOf("top", "las", "t"), frame(3))
        assertEquals(listOf("top", "last", ""), frame(8))
        c.text = "changed"
        version++
        assertEquals(listOf("top", "changed", ""), frame(8))
        history.clear()
        history.changed(c)
        assertEquals(listOf("", "", ""), frame(8))
        history.addChild(a)
        assertEquals("top", frame(8).first())
    }

    @Test
    fun scrollingAndAppendingDoNotRenderTheEntireTranscript() {
        val rows = List(4000) { Row("row-$it") }
        val history = ScrollHistory()
        rows.forEach(history::addChild)
        val scroll = ScrollView(Container().apply { addChild(history) }, follow = ScrollFollow.END)
        fun frame() = renderLayoutFrame(scroll, 80, 40).lines
        assertEquals("row-3999", frame().last())
        scroll.scrollTo(1987)
        assertEquals(rows.drop(1987).take(40).map { it.text }, frame())
        history.addChild(Row("last"))
        assertEquals("row-1987", frame().first())
        scroll.scrollToEnd()
        assertEquals("last", frame().last())
        assertTrue(rows.sumOf { it.renders } <= 4120, "Unchanged history was rendered again")
    }
}
