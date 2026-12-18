package dev.pi.coding

import dev.pi.agent.toAgentMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.UserMessage
import dev.pi.coding.extensions.BeforeCompactResult
import dev.pi.coding.extensions.BeforeTreeNavigateResult
import dev.pi.coding.extensions.PiExtension
import dev.pi.coding.extensions.PiExtensionApi
import dev.pi.coding.modes.interactive.InteractiveMode
import dev.pi.coding.modes.interactive.InteractiveModeOptions
import dev.pi.coding.modes.interactive.InteractiveTheme
import dev.pi.coding.modes.interactive.PiThemePalettes
import dev.pi.coding.modes.runRpcMode
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import dev.pi.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Batch4RegressionTest {
    private val path = "/repo/history.jsonl"
    private val fs = InMemoryFileSystem("/repo")

    private fun open(store: FileSystem = fs) = SessionManager.open(path, "/repo", fs = store)

    @Test
    fun appendRecoversUnterminatedAndTornLines() {
        val sm = open()
        sm.appendSessionInfo("one")
        sm.appendSessionInfo("two")
        val original = fs.readText(path)
        for (text in listOf(original.trimEnd(), original + "{\"type\":")) {
            fs.writeText(path, text)
            open().appendSessionInfo("three")
            val restored = open()
            assertEquals(3, restored.getBranch().size)
            assertEquals("three", restored.getSessionName())
            fs.readText(path).lineSequence().filter { it.isNotBlank() }.forEach {
                PiAiJson.parseToJsonElement(it).jsonObject
            }
        }
    }

    @Test
    fun failedAppendCanBeFlushedWithoutOrphaningNextEntry() {
        val flaky = object : FileSystem by fs {
            override fun appendText(path: String, content: String) {
                fs.appendText(path, content.take(10))
                error("simulated short write")
            }
        }
        val sm = open(flaky)
        sm.appendSessionInfo("one")
        sm.appendSessionInfo("two")
        assertFails { sm.appendSessionInfo("three") }
        sm.flush()
        assertEquals("three", open().getSessionName())
        open().appendSessionInfo("four")
        assertEquals(4, open().getBranch().size)
    }

    @Test
    fun invalidFileIsNeverAdoptedAsSession() {
        for (raw in listOf("notes\n", "{}\n", "{\"type\":\"session\"}\n")) {
            fs.writeText(path, raw)
            assertFails { open() }
            assertEquals(raw, fs.readText(path))
        }
    }

    @Test
    fun migrationPreservesUnknownRecordsAndUsesSafeReplacement() {
        val unknown = """{"type":"future","opaque":"preserve me"}"""
        val raw = """{"type":"session","version":1,"id":"old","timestamp":"2026","cwd":"/repo"}""" +
            "\n" + unknown + "\n"
        fs.writeText(path, raw)
        val flaky = object : FileSystem by fs {
            override fun writePrivateText(path: String, content: String) = error("rename failed")
        }
        assertFails { open(flaky).flush() }
        assertEquals(raw, fs.readText(path))
        open().flush()
        assertTrue(unknown in fs.readText(path))
    }

    private val gate = CompletableDeferred<Unit>()
    private val ext = object : PiExtension {
        override val name = "paused"
        override fun register(api: PiExtensionApi) {
            api.onBeforeCompact {
                gate.await()
                BeforeCompactResult(customSummary = "old summary")
            }
            api.onBeforeTreeNavigate {
                gate.await()
                BeforeTreeNavigateResult(customSummary = "old branch")
            }
        }
    }

    private fun session() = createAgentSession(
        CreateAgentSessionOptions(
            cwd = "/repo", agentDir = "/agent", fs = fs, enableMcp = false, noTools = true,
            model = BuiltInModels.all.first(), sessionManager = open(), extensions = listOf(ext),
            streamFn = { _, _, _ -> error("unexpected provider call") },
            processExecutor = object : ProcessExecutor {
                override suspend fun execute(
                    command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit,
                ): ProcessResult {
                    gate.await()
                    return ProcessResult("old result", 0)
                }
            },
        ),
    )

    @Test
    fun bashCannotLeakAcrossSessionSwitch() = runTest {
        val session = session()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { session.executeBash("test") }
        session.switchSession("/repo/b.jsonl")
        val before = session.messages
        gate.complete(Unit)
        assertEquals("old result", pending.await().output)
        assertEquals(before, session.messages)
        assertTrue(session.sessionManager.getEntries().isEmpty())
        session.dispose()
    }

    @Test
    fun compactCannotOverwriteNewSessionEvenWhenManagerIsReused() = runTest {
        val session = session()
        session.sessionManager.appendSessionInfo("first")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.compact() } }
        session.newSession()
        gate.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertFalse(session.isCompacting)
        assertTrue(session.sessionManager.getEntries().isEmpty())
        session.dispose()
    }

    @Test
    fun suspendedTreeNavigationCannotCommitOnNewBranch() = runTest {
        val session = session()
        val first = session.sessionManager.appendSessionInfo("first")
        session.sessionManager.appendSessionInfo("second")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.navigateTree(first) } }
        session.branchToEntry(null)
        gate.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertEquals(null, session.sessionManager.getLeafId())
        session.dispose()
    }

    @Test
    fun rpcSurvivesMalformedEnvelope() = runTest {
        val session = session()
        val input = ArrayDeque(listOf("""{"id":[],"type":"get_state"}""", """{"type":{}}""", """{"type":"get_state"}"""))
        val output = mutableListOf<String>()
        runRpcMode(session, { input.removeFirstOrNull() }, { output.add(it) })
        assertEquals(listOf("false", "false", "true"), output.map { PiAiJson.parseToJsonElement(it).jsonObject["success"].toString() })
        session.dispose()
    }

    @Test
    fun deepTreeCanBeSentOverRpc() = runTest {
        val session = session()
        session.sessionManager = SessionManager.inMemory("/repo", fs)
        repeat(2500) { session.sessionManager.appendCustomEntry("deep") }
        val input = ArrayDeque(listOf("""{"id":"tree","type":"get_tree"}"""))
        var result = ""
        runRpcMode(session, { input.removeFirstOrNull() }, { result = it })
        assertEquals(2500, Regex("\"children\":").findAll(result).count())
        assertTrue("\"success\":true" in result)
        session.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun treePickerReachesDeepLeafAndKeepsItsIdVisible() = runTest {
        val session = session()
        session.sessionManager = SessionManager.inMemory("/repo", fs)
        repeat(2500) { session.sessionManager.appendCustomEntry("deep") }
        val terminal = VirtualTerminal(columns = 100, rows = 30)
        val interactive = InteractiveMode(session, terminal, parentScope = this)
        val ui = async { interactive.run() }
        advanceUntilIdle()
        terminal.sendText("/tree\r")
        advanceUntilIdle()
        terminal.sendInput("\u001b[A")
        advanceUntilIdle()
        val leafFrame = terminal.getRenderedLines()
        assertTrue(leafFrame.any { session.sessionManager.getLeafId()!! in it })
        terminal.sendInput("\u001b")
        advanceUntilIdle()
        terminal.sendInput("\u0004")
        advanceUntilIdle()
        assertEquals(0, ui.await())
        session.dispose()
        assertTrue(leafFrame.any { "(current)" in it }, leafFrame.joinToString("\n"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun fullscreenTreePreservesLabelsAndKeyboardNavigationAcrossResize() = runTest {
        val session = session()
        val sm = SessionManager.inMemory("/repo", fs)
        session.sessionManager = sm
        val root = sm.appendMessage(UserMessage("中文\npreview").toAgentMessage())
        val first = sm.appendMessage(UserMessage("first branch").toAgentMessage())
        sm.appendLabel(first, "\u001B[31m基线\u001B[0m")
        sm.branch(root)
        val leaf = sm.appendMessage(UserMessage("current branch").toAgentMessage())
        val terminal = VirtualTerminal(columns = 100, rows = 22)
        val initial = InteractiveTheme.current
        val mode = InteractiveMode(session, terminal, InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN), this)
        val job = async { mode.run() }
        fun selected(): String = terminal.plainScreenText().lines().first { "→" in it }
        try {
            advanceUntilIdle()
            terminal.sendText("/tree\r")
            advanceUntilIdle()
            assertTrue(root in selected())
            terminal.sendInput("\u001b[C")
            advanceUntilIdle()
            assertTrue(first in selected() && "[基线]" in selected() && "first branch" in selected())
            terminal.sendInput("\u001b[D")
            advanceUntilIdle()
            assertTrue(root in selected() && "中文 preview" in selected())
            terminal.sendInput("\u001b[A")
            advanceUntilIdle()
            assertTrue(leaf in selected())
            for (palette in listOf(PiThemePalettes.DARK, PiThemePalettes.LIGHT, PiThemePalettes.MINIMAL)) {
                InteractiveTheme.applyTheme(palette)
                terminal.resize(44, 12)
                mode.tui.renderNow()
                assertTrue(leaf in selected())
                assertTrue("(current)" in terminal.plainScreenText())
                assertTrue(terminal.getRenderedLines().all { visibleWidth(it) <= 44 })
                assertTrue(terminal.getRenderedLines().none { "\u001b[31m基线" in it })
            }
            terminal.sendInput("\u001b[D")
            terminal.sendInput("\u001b[C")
            advanceUntilIdle()
            assertTrue(first in selected())
            gate.complete(Unit)
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals(first, sm.getBranch().last().parentId)
            assertFalse("Session Tree" in terminal.plainScreenText())
        } finally {
            mode.requestExit()
            job.await()
            session.dispose()
            InteractiveTheme.applyTheme(initial)
        }
    }

    @Test
    fun statsDiscardReplacedMiddleOfHistory() {
        val session = session()
        val a = UserMessage("a").toAgentMessage()
        val b = UserMessage("b").toAgentMessage()
        val sys = session.messages.first()
        session.agent.messages = listOf(a, b, a)
        assertEquals(3, session.getSessionStats().userMessages)
        session.agent.messages = listOf(a, sys, a)
        assertEquals(2, session.getSessionStats().userMessages)
        session.dispose()
    }
}
