package dev.pik.coding

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.coding.extensions.BeforeCompactResult
import dev.pik.coding.extensions.BeforeTreeNavigateResult
import dev.pik.coding.extensions.ExtensionCommand
import dev.pik.coding.extensions.InputHookAction
import dev.pik.coding.extensions.InputHookResult
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.extensions.PikExtensionApi
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.MultilineEditorModal
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.TerminalMultiplexer
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Cycle7CodingAgentHardeningTest {

    private fun testModel(id: String = "gpt-5.4", provider: String = "openai"): Model = Model(
        id = id,
        name = id,
        api = KnownApi.FAUX,
        provider = provider,
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    @Test
    fun multilineEditorModalPreservesNewlinesAndRendersAcrossThemesAndWidths() {
        var submitted: String? = null
        var cancelled = false
        val modal = MultilineEditorModal(
            prompt = "Edit commit message:",
            initialValue = "feat: title\n\nbody line 1",
            maxVisibleRowsProvider = { 8 },
            onSubmit = { submitted = it },
            onCancel = { cancelled = true },
        )
        assertEquals(3, modal.getLineCount())
        modal.handleInput("\r")
        modal.handleInput("\t")
        for (ch in "body line 2") modal.handleInput(ch.toString())
        // Multi-line bracketed paste preserves newlines intact
        modal.handleInput("\u001B[200~\npasted-a\npasted-b\u001B[201~")

        val savedTheme = InteractiveTheme.current
        try {
            for (palette in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)) {
                InteractiveTheme.applyTheme(palette)
                for (w in listOf(40, 60, 84)) {
                    val lines = modal.render(w)
                    assertTrue(lines.size >= 5)
                    for (ln in lines) {
                        assertTrue(visibleWidth(ln) <= w, "Line overflow at width=$w theme=${palette.name}: ${stripAnsi(ln)}")
                    }
                }
            }
        } finally {
            InteractiveTheme.applyTheme(savedTheme)
        }

        // Ctrl+S submits exact multi-line content
        modal.handleInput("\u0013")
        assertFalse(cancelled)
        assertEquals("feat: title\n\nbody line 1\n  body line 2\npasted-a\npasted-b", submitted)

        // Esc cancels cleanly
        var cancelled2 = false
        val modal2 = MultilineEditorModal(
            initialValue = "draft",
            onSubmit = { error("should not submit") },
            onCancel = { cancelled2 = true },
        )
        modal2.handleInput("\u001B")
        assertTrue(cancelled2)
    }

    @Test
    fun interactiveModeExtensionEditorWidgetsAndPersistentStatusWorkInSplitAndCompactModes() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val editedOut = mutableListOf<String?>()
        val ext = object : PikExtension {
            override val name: String = "cycle7-ui-ext"
            override fun register(api: PikExtensionApi) {
                api.registerCommand(
                    ExtensionCommand("editnote", "Open multiline editor") { _, ctx ->
                        ctx.ui.setStatus("build", "green")
                        ctx.ui.setWidget("ci", listOf("unit: 100% pass", "lint: 0 issues"))
                        val res = ctx.ui.editor("Release Notes", "Line A\nLine B")
                        editedOut += res
                        "saved=${res?.lines()?.size ?: 0}"
                    },
                )
                api.registerCommand(
                    ExtensionCommand("clearui", "Clear widgets & status") { _, ctx ->
                        ctx.ui.setWidget("ci", null)
                        ctx.ui.setStatus("build", null)
                        "cleared"
                    },
                )
            }
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )

        // 1. Wide split fullscreen (126x30): widgets & statuses render in Inspector rail, editor() opens MultilineEditorModal
        val vt = VirtualTerminal(columns = 126, rows = 30, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        vt.sendText("/editnote\r")
        advanceUntilIdle()
        val modalScreen = vt.plainScreenText()
        assertTrue("Release Notes" in modalScreen, "Expected modal title:\n$modalScreen")
        assertTrue("Line A" in modalScreen && "Line B" in modalScreen, "Expected multi-line prefill:\n$modalScreen")
        assertTrue("EXTENSIONS" in modalScreen && "unit: 100% pass" in modalScreen, "Expected widget in Inspector:\n$modalScreen")
        assertTrue("build: green" in modalScreen, "Expected persistent status in Inspector/composer:\n$modalScreen")

        // Type newline + third line and save with Ctrl+S
        vt.sendInput("\r")
        vt.sendText("Line C")
        vt.sendInput("\u0013")
        advanceUntilIdle()
        assertEquals(listOf<String?>("Line A\nLine B\nLine C"), editedOut)

        // Resize to narrow single-column (80x24): widget must appear in compact HUD above composer & status in footer!
        vt.resize(80, 24)
        advanceUntilIdle()
        val narrowScreen = vt.plainScreenText()
        assertTrue("[ci] unit: 100% pass" in narrowScreen, "Expected widget in compact HUD:\n$narrowScreen")
        assertTrue("build: green" in narrowScreen, "Expected status in narrow footer:\n$narrowScreen")

        // Clear widget & status -> both vanish cleanly
        vt.sendText("/clearui\r")
        advanceUntilIdle()
        val clearedScreen = vt.plainScreenText()
        assertFalse("unit: 100% pass" in clearedScreen, "Cleared widget should disappear:\n$clearedScreen")
        assertFalse("build: green" in clearedScreen, "Cleared status should disappear:\n$clearedScreen")

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @Test
    fun interactiveModeDoubleClickWordAndTripleClickLineSelectionWithTmuxOsc52() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val provider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("prefix TARGET_WORD_42 suffix")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )

        var fakeClock = 1_000L
        val copied = mutableListOf<String>()
        val vt = VirtualTerminal(columns = 126, rows = 28, isTty = true, multiplexer = TerminalMultiplexer.TMUX)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { copied += it; true },
                nowMs = { fakeClock },
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        vt.sendText("hi\r")
        advanceUntilIdle()

        val plainLines = vt.plainScreenText().lines()
        val rowIdx = plainLines.indexOfFirst { "TARGET_WORD_42" in it }
        assertTrue(rowIdx >= 0, "Expected target line on screen:\n${vt.plainScreenText()}")
        val wordCol = plainLines[rowIdx].indexOf("TARGET_WORD_42") + 4
        val r1 = rowIdx + 1
        val c1 = wordCol + 1

        // Click 1 (t=1000)
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<0;${c1};${r1}m")
        advanceUntilIdle()
        assertEquals(0, copied.size)

        // Click 2 within 400ms (t=1150) -> double-click selects & copies word with tmux OSC 52 passthrough
        fakeClock = 1_150L
        vt.clearWrites()
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<0;${c1};${r1}m")
        advanceUntilIdle()
        assertEquals(listOf("TARGET_WORD_42"), copied)
        assertTrue(vt.writes.any { "\u001BPtmux;\u001B\u001B]52;c;" in it }, "Expected tmux DCS OSC 52 passthrough")
        assertNotNull(mode.tui.getSelection())

        // Click 3 within 400ms (t=1300) -> triple-click selects & copies full line (clamped to left pane, no Inspector)
        fakeClock = 1_300L
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<0;${c1};${r1}m")
        advanceUntilIdle()
        assertEquals(2, copied.size)
        assertEquals("prefix TARGET_WORD_42 suffix", copied[1])
        assertFalse("Inspector" in copied[1])

        // Slow click (>400ms later, t=2500) -> resets cadence to single click & clears selection
        fakeClock = 2_500L
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<0;${c1};${r1}m")
        advanceUntilIdle()
        assertEquals(2, copied.size)
        assertNull(mode.tui.getSelection())

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @Test
    fun rpcModeAsyncHooksAndCompactionIdleGuardPreventDeadlocksAndRaces() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val promptGate = CompletableDeferred<Unit>()
        val compactHookEntered = CompletableDeferred<Unit>()
        val compactConfirmDone = CompletableDeferred<Unit>()

        val ext = object : PikExtension {
            override val name: String = "rpc-hook-ext"
            override fun register(api: PikExtensionApi) {
                api.onInput { ctx ->
                    if (ctx.text == "steer-confirm") {
                        val ok = ctx.ui.confirm("Steer?", "Confirm steering?")
                        if (ok) InputHookResult(InputHookAction.TRANSFORM, text = "steered-confirmed")
                        else InputHookResult(InputHookAction.HANDLED)
                    } else {
                        InputHookResult(InputHookAction.CONTINUE)
                    }
                }
                api.onBeforeCompact { ctx ->
                    compactHookEntered.complete(Unit)
                    val ok = ctx.ui.confirm("Compact?", "Approve compaction?")
                    compactConfirmDone.complete(Unit)
                    if (ok) BeforeCompactResult(customSummary = "hook-summary")
                    else BeforeCompactResult(cancel = true)
                }
                api.onBeforeTreeNavigate { ctx ->
                    val ok = ctx.ui.confirm("Nav?", "Approve tree nav?")
                    BeforeTreeNavigateResult(cancel = !ok)
                }
            }
        }

        val provider = FauxProvider(scope = this) { m, _, _ ->
            promptGate.await()
            AssistantMessage(
                content = listOf(TextContent("done")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )

        val stdin = Channel<String>(Channel.UNLIMITED)
        val emitted = mutableListOf<JsonObject>()
        var compactReqId: String? = null
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { stdin.receiveCatching().getOrNull() },
                writeLine = { line ->
                    val obj = PikAiJson.parseToJsonElement(line).jsonObject
                    emitted += obj
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "extension_ui_request") {
                        val reqId = obj["id"]!!.jsonPrimitive.content
                        val title = obj["title"]?.jsonPrimitive?.contentOrNull
                        when (title) {
                            "Steer?" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","confirmed":true}""")
                            "Compact?" -> compactReqId = reqId // hold open while testing requireIdle()
                            "Nav?" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","confirmed":true}""")
                        }
                    }
                },
            )
        }

        // 1. Start busy prompt, then send busy steering prompt whose onInput hook awaits ctx.ui.confirm() -> no deadlock!
        stdin.send("""{"id":"p1","type":"prompt","message":"first"}""")
        advanceUntilIdle()
        stdin.send("""{"id":"p2","type":"prompt","message":"steer-confirm","streamingBehavior":"steer"}""")
        advanceUntilIdle()
        val p2Resp = emitted.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == "p2" && it["type"]?.jsonPrimitive?.contentOrNull == "response" }
        assertNotNull(p2Resp, "Busy prompt with ctx.ui.confirm() in onInput must complete without stdin deadlock")
        assertEquals(true, p2Resp["success"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("steered", p2Resp["data"]?.jsonObject?.get("disposition")?.jsonPrimitive?.contentOrNull)

        promptGate.complete(Unit)
        advanceUntilIdle()

        // 2. Start compact -> hook awaits ctx.ui.confirm(). Concurrent second compact must fail cleanly!
        stdin.send("""{"id":"cmp1","type":"compact"}""")
        advanceUntilIdle()
        compactHookEntered.await()
        assertNotNull(compactReqId)

        stdin.send("""{"id":"cmp_busy","type":"compact"}""")
        advanceUntilIdle()
        val cmpBusyResp = emitted.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == "cmp_busy" }
        assertNotNull(cmpBusyResp)
        assertEquals(false, cmpBusyResp["success"]?.jsonPrimitive?.booleanOrNull, "Concurrent compact must fail while already compacting")

        // Now approve compaction dialog -> compact finishes cleanly
        stdin.send("""{"type":"extension_ui_response","id":"$compactReqId","confirmed":true}""")
        advanceUntilIdle()
        compactConfirmDone.await()
        val cmpResp = emitted.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == "cmp1" && it["type"]?.jsonPrimitive?.contentOrNull == "response" }
        assertNotNull(cmpResp)
        assertEquals(true, cmpResp["success"]?.jsonPrimitive?.booleanOrNull)

        // 3. Navigate tree with onBeforeTreeNavigate calling ctx.ui.confirm() -> succeeds without deadlock
        val leaf = session.sessionManager.getLeafId()
        stdin.send("""{"id":"nav1","type":"navigate_tree","targetId":"$leaf"}""")
        advanceUntilIdle()
        val navResp = emitted.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == "nav1" && it["type"]?.jsonPrimitive?.contentOrNull == "response" }
        assertNotNull(navResp)
        assertEquals(true, navResp["success"]?.jsonPrimitive?.booleanOrNull)

        stdin.close()
        rpcJob.join()
        session.dispose()
    }

    @Test
    fun grepToolRawBytePrefilterAndFindToolHandleUnicodeIgnoreCaseBinaryAndGitignore() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/.gitignore", "*.log\nignored_dir/\n")
        fs.writeText("/repo/src/Alpha.kt", "line1\r\nval HitToken = \"你好世界\"\r\nline3\r\n")
        fs.writeText("/repo/src/Beta.kt", "nothing matches here\njust filler\n")
        fs.writeText("/repo/src/sub/Gamma.kt", "val hitTOKEN = 99\nval extra = \"🚀火箭\"\n")
        fs.writeText("/repo/ignored_dir/Skip.kt", "HitToken\n")
        fs.writeText("/repo/debug.log", "HitToken\n")
        fs.writeBytes("/repo/src/binary.bin", byteArrayOf(0, 1, 2) + "HitToken".encodeToByteArray())

        val grep = GrepTool("/repo", fs)

        // 1. Literal case-sensitive + context
        val r1 = grep.execute("g1", buildJsonObject {
            put("pattern", "HitToken")
            put("literal", true)
            put("context", 1)
        }) {}
        val t1 = (r1.content.single() as TextContent).text
        assertTrue("src/Alpha.kt:2:" in t1 && "src/Alpha.kt-1-" in t1 && "src/Alpha.kt-3-" in t1, t1)
        assertFalse("Gamma.kt" in t1 || "Skip.kt" in t1 || "debug.log" in t1 || "binary.bin" in t1, t1)
        assertEquals(1, r1.details?.jsonObject?.get("matches")?.jsonPrimitive?.intOrNull)

        // 2. Literal ASCII ignoreCase (raw byte prefilter path)
        val r2 = grep.execute("g2", buildJsonObject {
            put("pattern", "hittoken")
            put("literal", true)
            put("ignoreCase", true)
        }) {}
        val t2 = (r2.content.single() as TextContent).text
        assertTrue("src/Alpha.kt:2:" in t2 && "src/sub/Gamma.kt:1:" in t2, t2)
        assertEquals(2, r2.details?.jsonObject?.get("matches")?.jsonPrimitive?.intOrNull)

        // 3. Literal UTF-8 CJK & emoji search
        val r3 = grep.execute("g3", buildJsonObject {
            put("pattern", "🚀火箭")
            put("literal", true)
        }) {}
        assertTrue("src/sub/Gamma.kt:2:" in (r3.content.single() as TextContent).text)

        // 4. FindTool path glob & .gitignore exclusion
        val find = FindTool("/repo", fs)
        val f1 = find.execute("f1", buildJsonObject {
            put("pattern", "**/*.kt")
        }) {}
        val ft1 = (f1.content.single() as TextContent).text
        assertTrue("src/Alpha.kt" in ft1 && "src/Beta.kt" in ft1 && "src/sub/Gamma.kt" in ft1, ft1)
        assertFalse("Skip.kt" in ft1 || "debug.log" in ft1, ft1)
        assertEquals(3, f1.details?.jsonObject?.get("count")?.jsonPrimitive?.intOrNull)

        // 5. Multi-chunk >32KB match straddling 32KB boundary, >256KB streaming fallback, & non-ASCII ignoreCase
        val pad32k = "a".repeat(32_764) + "\n"
        fs.writeText("/repo/src/ChunkStraddle.kt", pad32k + "STRADDLE_HIT_TOKEN\n")
        val big260k = ("filler line 0123456789abcdef\n").repeat(9_500) + "STREAM_FALLBACK_HIT\n"
        assertTrue(big260k.length > 262_144)
        fs.writeText("/repo/src/Huge260k.kt", big260k)
        fs.writeText("/repo/src/NonAsciiCase.kt", "val label = \"über_signal\"\n")

        val straddleRes = grep.execute("g4", buildJsonObject {
            put("pattern", "STRADDLE_HIT_TOKEN")
            put("literal", true)
        }) {}
        assertTrue("src/ChunkStraddle.kt:2:" in (straddleRes.content.single() as TextContent).text)

        val hugeRes = grep.execute("g5", buildJsonObject {
            put("pattern", "STREAM_FALLBACK_HIT")
            put("literal", true)
        }) {}
        assertTrue("src/Huge260k.kt:" in (hugeRes.content.single() as TextContent).text)

        val nonAsciiRes = grep.execute("g6", buildJsonObject {
            put("pattern", "ÜBER_SIGNAL")
            put("literal", true)
            put("ignoreCase", true)
        }) {}
        assertTrue("src/NonAsciiCase.kt:1:" in (nonAsciiRes.content.single() as TextContent).text)
    }

    @Test
    fun dragAndWheelResetMultiClickCadenceAndWidgetStatusSanitizeNewlinesAndNarrowWidths() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val provider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("alpha beta gamma")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )

        var fakeClock = 1_000L
        val copied = mutableListOf<String>()
        val vt = VirtualTerminal(columns = 100, rows = 24, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { copied += it; true },
                nowMs = { fakeClock },
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        vt.sendText("hi\r")
        advanceUntilIdle()
        val plainLines = vt.plainScreenText().lines()
        val rowIdx = plainLines.indexOfFirst { "alpha beta gamma" in it }
        assertTrue(rowIdx >= 0)
        val col = plainLines[rowIdx].indexOf("beta")
        val r1 = rowIdx + 1
        val c1 = col + 1

        // Click + drag + release -> immediately click start cell within 100ms must NOT fire double-click!
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<32;${c1 + 3};${r1}M")
        vt.sendInput("\u001B[<0;${c1 + 3};${r1}m")
        advanceUntilIdle()
        assertEquals(1, copied.size, "Drag should copy once")

        fakeClock = 1_100L
        vt.sendInput("\u001B[<0;${c1};${r1}M")
        vt.sendInput("\u001B[<0;${c1};${r1}m")
        advanceUntilIdle()
        assertEquals(1, copied.size, "Single click immediately after a drag must NOT trigger double-click copy!")

        // Embedded newlines in setStatus and setWidget must be sanitized cleanly
        session.uiContext.setStatus("k", "part1\npart2\r\npart3")
        session.uiContext.setWidget("w", listOf("rowA\nrowB"))
        advanceUntilIdle()
        val screen = vt.plainScreenText()
        assertTrue("rowA" in screen && "rowB" in screen, "Embedded newline in widget should split into rows:\n$screen")
        for (line in vt.getRenderedLines()) {
            assertFalse('\n' in line || '\r' in line, "Rendered terminal line must never contain raw CR/LF")
        }
        // Resize to wide split (126x24) -> Inspector renders flattened persistent status even while toast is visible
        vt.resize(126, 24)
        advanceUntilIdle()
        val wideScreen = vt.plainScreenText()
        assertTrue("k: part1 part2 part3" in wideScreen, "Embedded newline in status should flatten in Inspector:\n$wideScreen")
        for (line in vt.getRenderedLines()) {
            assertFalse('\n' in line || '\r' in line, "Wide rendered line must never contain raw CR/LF")
        }

        // Narrow width <= 12 on MultilineEditorModal and ExtensionWidgetsHudComponent must never overflow
        val hud = dev.pik.coding.modes.interactive.ExtensionWidgetsHudComponent(
            widgetsProvider = { listOf(dev.pik.coding.modes.interactive.ExtensionWidgetSnapshot("ci", listOf("long-widget-line"))) },
        )
        for (w in listOf(0, 6, 8, 12)) {
            for (ln in hud.render(w)) {
                assertTrue(visibleWidth(ln) <= w, "ExtensionWidgetsHudComponent overflowed width=$w: ${stripAnsi(ln)}")
            }
        }
        val narrowModal = MultilineEditorModal(
            prompt = "Edit",
            initialValue = "hello world",
            onSubmit = {},
            onCancel = {},
        )
        // Kitty key release of Esc must be ignored even if passed directly
        var cancelledOnRelease = false
        val relModal = MultilineEditorModal(
            initialValue = "keep",
            onSubmit = {},
            onCancel = { cancelledOnRelease = true },
        )
        relModal.handleInput("\u001B[27;1:3u")
        assertFalse(cancelledOnRelease, "Kitty key release of Esc must not cancel modal")
        for (w in listOf(8, 12)) {
            for (ln in narrowModal.render(w)) {
                assertTrue(visibleWidth(ln) <= w, "MultilineEditorModal overflowed width=$w: ${stripAnsi(ln)}")
            }
        }

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @Test
    fun rpcBusyPromptPendingOnInputUiDialogHandlesAbortAndStdinEofCleanly() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val promptGate = CompletableDeferred<Unit>()
        val hookStarted = CompletableDeferred<Unit>()
        val ext = object : PikExtension {
            override val name: String = "rpc-abort-eof-ext"
            override fun register(api: PikExtensionApi) {
                api.onInput { ctx ->
                    if (ctx.text.startsWith("wait-ui")) {
                        hookStarted.complete(Unit)
                        val ok = ctx.ui.confirm("Wait?", "Confirm?")
                        if (ok) InputHookResult(InputHookAction.CONTINUE)
                        else InputHookResult(InputHookAction.HANDLED)
                    } else {
                        InputHookResult(InputHookAction.CONTINUE)
                    }
                }
            }
        }
        val provider = FauxProvider(scope = this) { m, _, _ ->
            promptGate.await()
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )

        val stdin = Channel<String>(Channel.UNLIMITED)
        val emitted = mutableListOf<JsonObject>()
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { stdin.receiveCatching().getOrNull() },
                writeLine = { line -> emitted += PikAiJson.parseToJsonElement(line).jsonObject },
            )
        }

        // Start turn 1, then send busy prompt whose onInput suspends on ctx.ui.confirm(), then send abort
        stdin.send("""{"id":"p1","type":"prompt","message":"first"}""")
        advanceUntilIdle()
        stdin.send("""{"id":"p2","type":"prompt","message":"wait-ui-abort","streamingBehavior":"steer"}""")
        advanceUntilIdle()
        hookStarted.await()

        stdin.send("""{"id":"ab1","type":"abort"}""")
        advanceUntilIdle()
        val p2Resp = emitted.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == "p2" && it["type"]?.jsonPrimitive?.contentOrNull == "response" }
        assertNotNull(p2Resp, "Aborted busy prompt must emit error response")
        assertEquals(false, p2Resp["success"]?.jsonPrimitive?.booleanOrNull)

        // Now test stdin EOF while another busy prompt's onInput awaits ctx.ui.confirm() -> must exit without hang!
        val gate2 = CompletableDeferred<Unit>()
        val session2 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o ->
                    FauxProvider(scope = this) { mm, _, _ ->
                        gate2.await()
                        AssistantMessage(
                            content = listOf(TextContent("ok2")),
                            api = mm.api,
                            provider = mm.provider,
                            model = mm.id,
                            stopReason = StopReason.STOP,
                        )
                    }.stream(m, c, o)
                },
            ),
        )
        val stdin2 = Channel<String>(Channel.UNLIMITED)
        val rpcJob2 = launch {
            runRpcMode(
                session = session2,
                readLine = { stdin2.receiveCatching().getOrNull() },
                writeLine = {},
            )
        }
        stdin2.send("""{"id":"q1","type":"prompt","message":"first"}""")
        advanceUntilIdle()
        stdin2.send("""{"id":"q2","type":"prompt","message":"wait-ui-eof","streamingBehavior":"steer"}""")
        advanceUntilIdle()
        gate2.complete(Unit)
        stdin2.close() // EOF while q2 dialog is open -> cancelAllPending unblocks cleanly
        advanceUntilIdle()
        rpcJob2.join()

        promptGate.complete(Unit)
        stdin.close()
        rpcJob.join()
        session.dispose()
        session2.dispose()
    }
}
