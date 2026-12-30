package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.CommandPaletteComponent
import dev.pik.coding.modes.interactive.FilterableSelectModal
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.ModelSelectorScope
import dev.pik.coding.modes.interactive.PaletteCategory
import dev.pik.coding.modes.interactive.PaletteEntry
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ToolExecutionComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.SelectItem
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.CURSOR_MARKER
import dev.pik.tui.util.FAKE_CURSOR_START
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TuiRedesignStressTest {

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
    fun wideSplit4000MessagesAndResizeStormNeverOverflowsOrLeaksCursor() = runBlocking {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val history = SessionManager.inMemory("/workspace", fs)
            repeat(3_990) { i ->
                history.appendMessage(UserMessage("message-$i: inspecting layout & scrollback stability 中文 $i").toAgentMessage())
            }
            // Add rich assistant replies at the tail so visible viewport exercises Markdown, code cards, and thinking rails
            repeat(10) { i ->
                history.appendMessage(
                    AssistantMessage(
                        content = listOf(
                            ThinkingContent("Step $i: inspecting cache invariants and terminal width clamping"),
                            TextContent(
                                "## Reply $i\n\nSummary with `inlineCode($i)` and **emphasis**:\n\n```kotlin\nfun work$i(x: Int) = x * $i\n```\n\n- Item A$i\n- Item B$i",
                            ),
                        ),
                        api = KnownApi.FAUX,
                        provider = "openai",
                        model = "gpt-5.4",
                        usage = Usage(input = 4000L + i * 50L, output = 600L, totalTokens = 4600L + i * 50L),
                        stopReason = StopReason.STOP,
                    ).toAgentMessage(),
                )
            }

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = history,
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected provider call") },
                ),
            )

            val terminal = VirtualTerminal(columns = 126, rows = 40)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            try {
                val sizes = listOf(
                    126 to 40,
                    80 to 24,
                    44 to 20,
                    109 to 28,
                    110 to 28,
                    160 to 44,
                    64 to 22,
                    126 to 36,
                )
                val themes = listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)

                repeat(200) { step ->
                    val (cols, rows) = sizes[step % sizes.size]
                    if (step % 11 == 0) InteractiveTheme.applyTheme(themes[(step / 11) % themes.size])
                    if (step % 13 == 0) terminal.sendInput("\u0002") // Ctrl+B toggle inspector
                    if (step % 17 == 0) terminal.sendInput("\u001B[5~") // PageUp scroll detach
                    if (step % 17 == 3) terminal.sendInput("\u001B[1;5F") // Ctrl+End snap back
                    terminal.resize(cols, rows)
                    mode.tui.renderNow()

                    val rendered = terminal.getRenderedLines()
                    assertTrue(rendered.size <= rows, "Step $step ($cols x $rows): rendered ${rendered.size} > $rows")
                    for ((idx, line) in rendered.withIndex()) {
                        val w = visibleWidth(line)
                        assertTrue(w <= cols, "Step $step ($cols x $rows) row $idx overflowed: visibleWidth=$w > $cols")
                        assertFalse(CURSOR_MARKER in line, "Step $step ($cols x $rows) row $idx leaked CURSOR_MARKER")
                    }
                    val expectSplit = mode.isSplitActive(cols)
                    val screen = terminal.plainScreenText()
                    if (expectSplit) {
                        assertTrue("Inspector" in screen, "Step $step ($cols x $rows): expected Inspector in split mode")
                    }
                }
            } finally {
                mode.requestExit()
                job.await()
                session.dispose()
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun concurrentThemeInspectorModeSwitchPaletteAndStreamingStormHasNoDeadlockOrCrash() = runBlocking {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val history = SessionManager.inMemory("/workspace", fs)
            repeat(60) { i ->
                history.appendMessage(UserMessage("seed-turn-$i").toAgentMessage())
            }
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel(),
                    noTools = true,
                    enableMcp = false,
                    sessionManager = history,
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected provider call") },
                ),
            )
            session.modelRegistry.register(testModel("claude-sonnet-4-5", "anthropic"))
            session.modelRegistry.register(testModel("gemini-2.5-pro", "google"))

            val terminal = VirtualTerminal(columns = 126, rows = 34)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }

            val threads = 6
            val opsPerThread = 120
            val pool = Executors.newFixedThreadPool(threads)
            val latch = CountDownLatch(threads)
            val failure = AtomicReference<Throwable?>(null)
            val completedOps = AtomicInteger(0)
            val themes = listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)
            val widths = intArrayOf(48, 80, 110, 126, 150)

            try {
                for (tid in 0 until threads) {
                    pool.submit {
                        try {
                            val localAssistant = AssistantMessageComponent(
                                AssistantMessage(
                                    content = emptyList(),
                                    api = KnownApi.FAUX,
                                    provider = "openai",
                                    model = "gpt-5.4",
                                ),
                                showThinking = true,
                            )
                            val localTool = ToolExecutionComponent(
                                "tc-$tid",
                                "edit",
                                buildJsonObject { put("path", "src/File$tid.kt") },
                            )
                            for (op in 0 until opsPerThread) {
                                when (tid) {
                                    0 -> {
                                        InteractiveTheme.applyTheme(themes[op % themes.size])
                                        mode.tui.requestRender()
                                    }
                                    1 -> {
                                        terminal.resize(widths[op % widths.size], 28 + (op % 12))
                                        mode.tui.renderNow()
                                    }
                                    2 -> {
                                        when (op % 3) {
                                            0 -> terminal.sendInput("\u0002") // Ctrl+B
                                            1 -> terminal.sendInput("\u0014") // Ctrl+T
                                            else -> terminal.sendInput("\u000F") // Ctrl+O
                                        }
                                    }
                                    3 -> {
                                        // Open Command Palette, filter, switch category, dismiss cleanly
                                        terminal.sendInput("\u000B") // Ctrl+K
                                        terminal.sendText("dark")
                                        terminal.sendInput("\t")
                                        terminal.sendInput("\u001B") // clear query
                                        terminal.sendInput("\u001B") // close palette
                                    }
                                    4 -> {
                                        if (op % 6 == 0) {
                                            val target = if ((op / 6) % 2 == 0) TuiMode.REGULAR else TuiMode.FULLSCREEN
                                            mode.setTuiMode(target, persist = false)
                                        } else {
                                            mode.tui.renderNow()
                                        }
                                    }
                                    else -> {
                                        localAssistant.appendThinkingDelta("thought $op\n")
                                        localAssistant.appendTextDelta("- item $op with `code($op)`\n")
                                        localAssistant.render(92)
                                        localTool.complete(
                                            AgentToolResult(
                                                listOf(TextContent("ok $op")),
                                                details = buildJsonObject { put("diff", "-old $op\n+new $op") },
                                            ),
                                            isError = false,
                                        )
                                        localTool.render(92)
                                    }
                                }
                                completedOps.incrementAndGet()
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(25, TimeUnit.SECONDS), "Concurrent TUI redesign storm timed out (possible deadlock)")
                assertNull(failure.get(), "Concurrent TUI redesign storm threw:\n${failure.get()?.stackTraceToString()}")
                assertEquals(threads * opsPerThread, completedOps.get())
            } finally {
                pool.shutdownNow()
                mode.requestExit()
                job.await()
                session.dispose()
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun filterableModalAndCommandPalette500ItemsFuzzyStress() {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val selectItems = List(500) { i ->
                SelectItem(
                    value = "provider-${i % 10}/model-variant-$i",
                    label = "provider-${i % 10}/model-variant-$i",
                    description = "ctx ${(64 + (i % 4) * 64)}k · tier-${i % 5}",
                )
            }
            var selected: SelectItem? = null
            var cancelled = 0
            val modal = FilterableSelectModal(
                items = selectItems,
                maxVisible = 10,
                onSelect = { selected = it },
                onCancel = { cancelled++ },
            )
            assertEquals(500, modal.getFilteredCount())

            val paletteEntries = List(500) { i ->
                val cat = PaletteCategory.entries[i % PaletteCategory.entries.size]
                PaletteEntry(
                    category = cat,
                    label = "${cat.label.lowercase()}-action-$i",
                    meta = "shortcut-$i",
                    keywords = "tag-${i % 20} group-${i % 7}",
                    onExecute = {},
                )
            }
            var paletteClosed = 0
            val palette = CommandPaletteComponent(
                entries = paletteEntries,
                maxVisible = 10,
                onClose = { paletteClosed++ },
            )

            val queries = listOf("variant-42", "provider-7", "tier-3", "model-variant-499", "zzz-none")
            for (q in queries) {
                for (ch in q) {
                    modal.handleInput(ch.toString())
                    val lines = modal.render(96)
                    assertTrue(lines.all { visibleWidth(it) <= 96 })
                }
                modal.handleInput("\u001B[B") // Down
                modal.handleInput("\u001B[A") // Up
                modal.handleInput("\u001B") // Esc clears query without closing
                assertEquals(0, cancelled)
                assertEquals(500, modal.getFilteredCount())
            }
            // Exact targeted selection: fuzzy filter ranks exact contiguous match #1
            "model-variant-499".forEach { modal.handleInput(it.toString()) }
            assertTrue(modal.getFilteredCount() >= 1)
            modal.handleInput("\r")
            assertEquals("provider-9/model-variant-499", selected?.value)

            // Palette: cycle all categories + filter + render 120 keystrokes
            repeat(120) { step ->
                when (step % 6) {
                    0 -> palette.handleInput("\t")
                    1 -> palette.handleInput("a")
                    2 -> palette.handleInput("c")
                    3 -> palette.handleInput("\u001B[B")
                    4 -> palette.handleInput("\u007F")
                    else -> palette.handleInput("\u0015") // Ctrl+U
                }
                val lines = palette.render(108)
                assertTrue(lines.all { visibleWidth(it) <= 108 }, "Palette row exceeded width 108 at step $step")
            }
            palette.handleInput("\u001B") // clear or close
            if (paletteClosed == 0) palette.handleInput("\u001B")
            assertEquals(1, paletteClosed)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun streamingModernMarkdownAndEditorialRail1000DeltasExactParityUnderLoad() {
        val prevTheme = InteractiveTheme.current
        try {
            for (theme in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT)) {
                InteractiveTheme.applyTheme(theme)
                val streaming = AssistantMessageComponent(
                    AssistantMessage(
                        content = emptyList(),
                        api = KnownApi.FAUX,
                        provider = "openai",
                        model = "gpt-5.4",
                    ),
                    showThinking = true,
                )
                val thinkingBuf = StringBuilder()
                val textBuf = StringBuilder()

                repeat(200) { i ->
                    val sep = if (i < 199) "\n" else ""
                    val d = "Reasoning line $i: evaluating layout invariants & cache hits$sep"
                    thinkingBuf.append(d)
                    streaming.appendThinkingDelta(d)
                    if (i % 20 == 0) streaming.render(96)
                }
                val header = "## Streaming Parity Verification\n\n```kotlin\n"
                textBuf.append(header)
                streaming.appendTextDelta(header)
                streaming.render(96)

                repeat(400) { i ->
                    val d = "fun computeStep$i(input: Int): Int = input * $i + ${i % 7}\n"
                    textBuf.append(d)
                    streaming.appendTextDelta(d)
                    streaming.render(96)
                }
                val mid = "```\n\n"
                textBuf.append(mid)
                streaming.appendTextDelta(mid)
                streaming.render(96)

                repeat(400) { i ->
                    val sep = if (i < 399) "\n" else ""
                    val d = "- Item $i: **styled** `inline_$i` with 中文输出 and pipe a | b$sep"
                    textBuf.append(d)
                    streaming.appendTextDelta(d)
                    streaming.render(96)
                }

                val finalMsg = AssistantMessage(
                    content = listOf(
                        ThinkingContent(thinkingBuf.toString()),
                        TextContent(textBuf.toString()),
                    ),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.STOP,
                )
                val fresh = AssistantMessageComponent(finalMsg, showThinking = true)

                for (width in listOf(96, 60)) {
                    val streamBeforeEnd = streaming.render(width)
                    val freshOut = fresh.render(width)
                    assertEquals(freshOut, streamBeforeEnd, "Direct streaming vs fresh diverged for theme=${theme.name} width=$width")
                    assertTrue(streamBeforeEnd.all { visibleWidth(it) <= width }, "Line overflowed width=$width for theme=${theme.name}")
                }
                // Also verify post-message_end reconciliation parity
                streaming.update(finalMsg)
                assertEquals(fresh.render(96), streaming.render(96))
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun modelSelector500ModelsEffortSliderResizeAndThemeStorm() {
        val prevTheme = InteractiveTheme.current
        try {
            val items = List(500) { i ->
                val (provider, id, api, reasoning) = when (i % 4) {
                    0 -> listOf("openai", "gpt-6.2-sol-$i", KnownApi.OPENAI_RESPONSES, true) // 7 stops
                    1 -> listOf("anthropic", "claude-opus-4-6-$i", KnownApi.ANTHROPIC_MESSAGES, true) // 6 stops
                    2 -> listOf("google", "gemini-2.5-pro-$i", KnownApi.GOOGLE_GENERATIVE_AI, true) // 5 stops
                    else -> listOf("openai", "gpt-4.1-std-$i", KnownApi.OPENAI_RESPONSES, false) // 1 stop (non-reasoning)
                }
                val model = Model(
                    id = id as String,
                    name = "Model $id",
                    api = api as String,
                    provider = provider as String,
                    baseUrl = "https://mock.local",
                    reasoning = reasoning as Boolean,
                    contextWindow = 200_000,
                    maxTokens = 64_000,
                )
                ModelSelectorItem(
                    model = model,
                    isCurrent = i == 40,
                    isDefault = i == 81,
                    isAvailable = i % 2 == 0,
                )
            }

            var applied: Pair<Model, ThinkingLevel>? = null
            var savedDefault: Pair<Model, ThinkingLevel>? = null
            var cancelled = 0
            val modal = ModelSelectorModal(
                items = items,
                initialEffort = ThinkingLevel.XHIGH,
                maxVisibleProvider = { 8 },
                onApply = { m, e -> applied = m to e },
                onSaveDefault = { m, e -> savedDefault = m to e },
                onCancel = { cancelled++ },
            )

            assertEquals("gpt-6.2-sol-40", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.XHIGH, modal.getEffectiveEffort())

            val widths = intArrayOf(31, 44, 54, 60, 76, 96, 128, 160)
            val themes = listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)
            val queries = listOf("opus", "gpt-4.1", "gpt-6.2", "gemini", "zzz-missing", "sol-40")

            // 1. Storm 240 navigation + effort sweep + scope + resize + theme cycles
            repeat(240) { step ->
                if (step % 9 == 0) InteractiveTheme.applyTheme(themes[(step / 9) % themes.size])
                when (step % 10) {
                    0 -> modal.handleInput("\u001B[B") // Down
                    1 -> modal.handleInput("\u001B[A") // Up
                    2 -> modal.handleInput("\u001B[C") // Right
                    3 -> modal.handleInput("\u001B[D") // Left
                    4 -> modal.handleInput("\u001B[Z") // Shift+Tab cycle effort
                    5 -> modal.handleInput("\t") // Scope All <-> Ready
                    6 -> modal.handleInput("\u001B[6~") // PageDown
                    7 -> modal.handleInput("\u001B[5~") // PageUp
                    8 -> {
                        val q = queries[(step / 10) % queries.size]
                        for (ch in q) modal.handleInput(ch.toString())
                    }
                    else -> modal.handleInput("\u001B") // Clear filter (or noop if empty)
                }
                if (cancelled > 0) {
                    // Only happens if query was already empty; reset counter for stress tracking
                    cancelled = 0
                }
                val w = widths[step % widths.size]
                val lines = modal.render(w)
                for ((rowIdx, ln) in lines.withIndex()) {
                    val vis = visibleWidth(ln)
                    assertTrue(vis <= w, "Step $step width=$w row $rowIdx overflowed: visibleWidth=$vis > $w")
                    assertTrue(ln.isNotEmpty() || rowIdx > 0)
                }
                val plainAll = stripAnsi(lines.joinToString("\n"))
                assertTrue("Effort" in plainAll, "Step $step width=$w missing Effort footer:\n$plainAll")
                val sel = modal.getSelectedItem()?.model
                if (sel != null) {
                    val avail = availableThinkingLevels(sel)
                    assertTrue(
                        modal.getEffectiveEffort() in avail,
                        "Step $step effective effort ${modal.getEffectiveEffort()} not in $avail for ${sel.id}",
                    )
                }
            }

            // 2. Deterministic reset -> sweep onto gpt-4.1 (non-reasoning) -> back to gpt-6.2-sol -> apply & saveDefault
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            if (modal.getQuery().isNotEmpty()) modal.handleInput("\u0015") // Ctrl+U
            if (modal.getScope() != ModelSelectorScope.ALL) modal.handleInput("\t")
            "gpt-6.2-sol-40".forEach { modal.handleInput(it.toString()) }
            repeat(7) { modal.handleInput("\u001B[C") } // clamp to MAX
            assertEquals(ThinkingLevel.MAX, modal.getDesiredEffort())
            modal.handleInput("\u0015")
            "gpt-4.1-std-3".forEach { modal.handleInput(it.toString()) }
            assertEquals(ThinkingLevel.OFF, modal.getEffectiveEffort())
            assertEquals(ThinkingLevel.MAX, modal.getDesiredEffort(), "Passing non-reasoning model must preserve desiredEffort")
            modal.handleInput("\u0015")
            "claude-opus-4-6-81".forEach { modal.handleInput(it.toString()) }
            assertEquals("claude-opus-4-6-81", modal.getSelectedItem()?.model?.id)
            assertEquals(ThinkingLevel.MAX, modal.getEffectiveEffort())
            modal.handleInput("\u001B[D") // MAX -> HIGH
            modal.handleInput("\u0013") // Ctrl+S
            assertEquals("claude-opus-4-6-81", savedDefault?.first?.id)
            assertEquals(ThinkingLevel.HIGH, savedDefault?.second)
            modal.handleInput("\r") // Enter
            assertEquals("claude-opus-4-6-81", applied?.first?.id)
            assertEquals(ThinkingLevel.HIGH, applied?.second)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun concurrentInteractiveModelSelectorEffortAndPersistenceStorm() = runBlocking {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/agent/settings.json", """{"customKeep":"still-here"}""")
            val settingsMgr = SettingsManager.load("/workspace", "/agent", fs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = testModel("gpt-6.2-sol", "openai"),
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = settingsMgr,
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected provider call") },
                ),
            )
            session.modelRegistry.setApiKey("openai", "sk-test")
            session.modelRegistry.setApiKey("anthropic", "sk-test")

            val terminal = VirtualTerminal(columns = 126, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }

            val threads = 5
            val opsPerThread = 80
            val pool = Executors.newFixedThreadPool(threads)
            val latch = CountDownLatch(threads)
            val failure = AtomicReference<Throwable?>(null)
            val completed = AtomicInteger(0)
            val themes = listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)
            val sizes = listOf(44 to 14, 80 to 24, 110 to 28, 126 to 32)

            try {
                for (tid in 0 until threads) {
                    pool.submit {
                        try {
                            for (op in 0 until opsPerThread) {
                                when (tid) {
                                    0 -> {
                                        terminal.sendText("/model\r")
                                        terminal.sendInput("\u001B[B") // Down
                                        terminal.sendInput("\u001B[C") // Effort right
                                        terminal.sendInput("\u001B[Z") // Shift+Tab inside modal
                                        if (op % 3 == 0) {
                                            terminal.sendInput("\u0013") // Ctrl+S save default
                                        } else if (op % 3 == 1) {
                                            terminal.sendInput("\r") // Enter apply
                                        } else {
                                            terminal.sendInput("\u001B") // Esc cancel
                                        }
                                    }
                                    1 -> {
                                        val (c, r) = sizes[op % sizes.size]
                                        terminal.resize(c, r)
                                        mode.tui.renderNow()
                                        val lines = terminal.getRenderedLines()
                                        for (ln in lines) {
                                            assertFalse(CURSOR_MARKER in ln, "Leaked CURSOR_MARKER during model modal storm")
                                            assertFalse(FAKE_CURSOR_START in ln, "Leaked FAKE_CURSOR_START during model modal storm")
                                        }
                                    }
                                    2 -> {
                                        InteractiveTheme.applyTheme(themes[op % themes.size])
                                        mode.tui.requestRender()
                                    }
                                    3 -> {
                                        terminal.sendInput("\t")
                                        terminal.sendInput("\u001B[D")
                                        mode.tui.renderNow()
                                    }
                                    else -> {
                                        // Background reader verifying session & settings snapshots remain coherent
                                        val snap = session.state
                                        assertTrue(snap.model.id.isNotBlank())
                                        settingsMgr.getDefaultThinkingLevel()
                                    }
                                }
                                completed.incrementAndGet()
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(25, TimeUnit.SECONDS), "Concurrent model modal storm timed out")
                assertNull(failure.get(), "Concurrent model modal storm failed:\n${failure.get()?.stackTraceToString()}")
                assertEquals(threads * opsPerThread, completed.get())

                // Verify settings.json remained valid JSON with preserved user keys
                val reloaded = SettingsManager.load("/workspace", "/agent", fs)
                assertTrue(reloaded.getDefaultModel() != null || fs.readText("/agent/settings.json").contains("still-here"))
                assertTrue("still-here" in fs.readText("/agent/settings.json"))
            } finally {
                pool.shutdownNow()
                mode.requestExit()
                job.await()
                session.dispose()
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun concurrentApplyThemeDuringFeatheredRuleCanvasBlankAndAssistantRenderStorm() {
        val prevTheme = InteractiveTheme.current
        try {
            val palettes = listOf(
                PikThemePalettes.DARK,
                PikThemePalettes.LIGHT,
                PikThemePalettes.MINIMAL,
                PikThemePalettes.CLASSIC_BOXED,
                PikThemePalettes.GRIS_NOCTURNE,
                PikThemePalettes.GRIS_WATERCOLOR,
                PikThemePalettes.GRIS_MONOLITH,
            )
            val threads = 6
            val iters = 500
            val pool = Executors.newFixedThreadPool(threads)
            val latch = CountDownLatch(threads)
            val failure = AtomicReference<Throwable?>(null)
            val startVersion = InteractiveTheme.version

            try {
                for (tid in 0 until threads) {
                    pool.submit {
                        try {
                            val localAsst = AssistantMessageComponent(
                                AssistantMessage(
                                    content = listOf(TextContent("## Heading\n\n1. First\n2. Second\n- [x] Done\n- Bullet")),
                                    api = KnownApi.FAUX,
                                    provider = "openai",
                                    model = "gpt-5.4",
                                    stopReason = StopReason.STOP,
                                ),
                            )
                            var prevVer = startVersion
                            for (i in 0 until iters) {
                                when (tid) {
                                    0, 1 -> InteractiveTheme.applyTheme(palettes[(i + tid) % palettes.size])
                                    2 -> {
                                        val v = InteractiveTheme.version
                                        assertTrue(v >= prevVer, "InteractiveTheme.version regressed: $v < $prevVer")
                                        prevVer = v
                                        val w = 24 + (i % 100)
                                        val rule = InteractiveTheme.featheredRule(w)
                                        assertEquals(w, visibleWidth(rule), "featheredRule width mismatch under concurrent theme switch")
                                    }
                                    3 -> {
                                        val w = 10 + (i % 120)
                                        val blank = InteractiveTheme.canvasBlank(w)
                                        if (blank.isNotEmpty()) {
                                            assertEquals(w, visibleWidth(blank))
                                        }
                                        val sp = InteractiveTheme.canvasSpaces(1 + (i % 12))
                                        assertEquals(1 + (i % 12), visibleWidth(sp))
                                    }
                                    4 -> {
                                        val pal = InteractiveTheme.editorKineticPalette(isBashMode = i % 2 == 0)
                                        assertTrue(pal.hot.r in 0..255)
                                    }
                                    else -> {
                                        val lines = localAsst.render(60 + (i % 40))
                                        assertTrue(lines.size >= 4)
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(20, TimeUnit.SECONDS), "Concurrent InteractiveTheme cache storm timed out")
                assertNull(failure.get(), "Concurrent InteractiveTheme cache storm threw:\n${failure.get()?.stackTraceToString()}")
                assertEquals(startVersion + 2L * iters, InteractiveTheme.version, "Atomic applyTheme version counter lost updates")
            } finally {
                pool.shutdownNow()
            }
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
