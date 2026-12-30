package dev.pik.coding

import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.AppliedEditsResult
import dev.pik.coding.tools.TextEdit
import dev.pik.coding.tools.applyEditsToNormalizedContent
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.core.renderLayoutFrame
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory

/** Run the same test classes with the old or new module jars. Pass --screens for terminal frames. */
object Batch4DEBenchmark {
    private val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @JvmStatic
    fun main(args: Array<String>) {
        val screens = "--screens" in args
        if (!screens) {
            measureLayout()
            measureEdit(large = "--large" in args)
        }
        interactive(screens)
    }

    private inline fun sample(name: String, block: () -> Int) = sample(name, 5, { it }, block)

    private inline fun <T> sample(name: String, warmup: Int, verify: (T) -> Int, block: () -> T) {
        @Suppress("DEPRECATION")
        val tid = Thread.currentThread().id
        repeat(warmup + 1) { round ->
            val bytes = bean.getThreadAllocatedBytes(tid)
            val start = System.nanoTime()
            val result = block()
            val ns = System.nanoTime() - start
            val allocated = bean.getThreadAllocatedBytes(tid) - bytes
            val checksum = verify(result)
            if (round == warmup) println("$name $ns $allocated $checksum")
        }
    }

    private fun measureLayout() {
        var calls = 0
        val rows = List(4000) { i ->
            object : Component {
                val lines = listOf("row-$i")
                override fun render(width: Int): List<String> {
                    calls++
                    return lines
                }
            }
        }
        val hasHistory = runCatching { Class.forName("dev.pik.tui.core.ScrollHistory") }.isSuccess
        val history = if (hasHistory) indexed(rows) else Container().apply { rows.forEach(::addChild) }
        val scroll = ScrollView(Container().apply { addChild(history) }, ScrollFollow.END)
        check(renderLayoutFrame(scroll, 80, 40).lines.last() == "row-3999")
        sample("layout") {
            calls = 0
            repeat(1000) { frame ->
                val offset = frame * 37 % 3961
                scroll.scrollTo(offset)
                val lines = renderLayoutFrame(scroll, 80, 40).lines
                check(lines.first() == "row-$offset" && lines.last() == "row-" + (offset + 39))
            }
            calls
        }
    }

    private fun indexed(rows: List<Component>): Component = ScrollHistory().apply { rows.forEach(::addChild) }

    private fun measureEdit(large: Boolean) {
        fun key(i: Int) = "computedValue[" + i.toString().padStart(6, '0') + "]"
        val text = buildString {
            repeat(100_000) { i ->
                append("val ").append(key(i)).append(" = input + 42 // line-padding-0123456789\n")
            }
        }
        val counts = if (large) listOf(2, 200, 2000) else listOf(2, 200)
        for (count in counts) {
            val edits = List(count) { i -> TextEdit(key(i * 100_000 / count + 5), "replacement-$i") }
            val verify = { result: AppliedEditsResult ->
                check(result.replacements.size == count && result.firstChangedLine == 6)
                check("replacement-0" in result.newContent && edits.last().newText in result.diff)
                result.newContent.hashCode() xor result.diff.hashCode()
            }
            sample("edit$count", if (count == 2) 30 else 5, verify) {
                applyEditsToNormalizedContent(text, edits, "big.kt")
            }
        }
    }

    private fun interactive(screens: Boolean) = runBlocking {
        val fs = InMemoryFileSystem("/repo")
        val history = SessionManager.inMemory("/repo", fs)
        if (screens) {
            val root = history.appendMessage(UserMessage("先检查中文和换行\n第二行").toAgentMessage())
            val branch = history.appendMessage(UserMessage("Inspect branch history").toAgentMessage())
            history.appendLabel(branch, "基线")
            history.branch(root)
            history.appendMessage(UserMessage("Continue the latest branch").toAgentMessage())
        } else {
            repeat(4000) { history.appendMessage(UserMessage("entry-$it").toAgentMessage()) }
        }
        val session = createAgentSession(CreateAgentSessionOptions(
            cwd = "/repo", agentDir = "/agent", fs = fs, enableMcp = false, noTools = true,
            model = BuiltInModels.all.first(), sessionManager = history,
            streamFn = { _, _, _ -> error("unexpected provider call") },
        ))
        val terminal = VirtualTerminal(columns = 100, rows = 40)
        val mode = InteractiveMode(session, terminal, InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN), this)
        val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
        try {
            if (screens) {
                terminal.sendText("/tree\r")
                terminal.sendInput("\u001b[A")
                for (width in listOf(100, 44)) {
                    terminal.resize(width, 20)
                    mode.tui.renderNow()
                    println(terminal.plainScreenText())
                }
            } else {
                mode.tui.renderNow()
                check("entry-3999" in terminal.plainScreenText())
                sample("fullscreen") {
                    repeat(500) { mode.tui.renderNow() }
                    val lines = terminal.getRenderedLines()
                    check(lines.size == 40 && lines.any { "entry-3999" in it })
                    lines.size
                }
            }
        } finally {
            mode.requestExit()
            job.await()
            session.dispose()
        }
    }
}
