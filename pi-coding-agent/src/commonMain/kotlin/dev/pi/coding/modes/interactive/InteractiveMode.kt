package dev.pi.coding.modes.interactive

import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentMessage
import dev.pi.agent.AgentToolResult
import dev.pi.agent.asAssistantOrNull
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.contentText
import dev.pi.coding.mcp.McpConnectionStatus
import dev.pi.coding.messages.BashExecutionMessage
import dev.pi.coding.messages.BranchSummaryMessage
import dev.pi.coding.messages.CompactionSummaryMessage
import dev.pi.coding.messages.CustomAppMessage
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.runtime.AgentSession
import dev.pi.coding.runtime.AgentSessionEvent
import dev.pi.coding.runtime.PromptOptions
import dev.pi.tui.components.Box
import dev.pi.tui.components.Editor
import dev.pi.tui.components.ScrollFollow
import dev.pi.tui.components.ScrollView
import dev.pi.tui.components.SelectItem
import dev.pi.tui.components.SelectList
import dev.pi.tui.components.Spacer
import dev.pi.tui.components.Text
import dev.pi.tui.components.VStack
import dev.pi.tui.core.Container
import dev.pi.tui.core.InputListenerResult
import dev.pi.tui.core.OverlayAnchor
import dev.pi.tui.core.OverlayHandle
import dev.pi.tui.core.OverlayOptions
import dev.pi.tui.core.TUI
import dev.pi.tui.core.Terminal
import dev.pi.tui.core.TuiMode
import dev.pi.tui.input.AutocompleteItem
import dev.pi.tui.input.CombinedAutocompleteProvider
import dev.pi.tui.input.Key
import dev.pi.tui.input.SlashCommand
import dev.pi.tui.input.matchesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

public data class InteractiveModeOptions(
    val tuiMode: TuiMode = TuiMode.REGULAR,
    val showThinking: Boolean = true,
    val expandTools: Boolean = false,
    val initialPrompt: String? = null,
    val initialImages: List<ImageContent> = emptyList(),
    val connectMcpOnStart: Boolean = true,
)

/**
 * Interactive terminal UI mode for Pi KMP (`--mode tui` / `--mode interactive`).
 * Connects [AgentSession] events to `:pi-tui` differential rendering, slash commands,
 * `!bash`, interactive model/thinking/MCP pickers, steering/follow-up, and abort handling.
 */
public class InteractiveMode(
    public val session: AgentSession,
    public val terminal: Terminal,
    private val options: InteractiveModeOptions = InteractiveModeOptions(),
    parentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val modeJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + modeJob)

    public val tui: TUI = TUI(terminal = terminal, mode = options.tuiMode, scope = scope)

    private val headerContainer = Container()
    private val chatContainer = Container()
    private val footerContainer = Container()
    internal var scrollView: ScrollView? = null
        private set

    private val assistantComponents = mutableListOf<AssistantMessageComponent>()
    private val toolComponents = LinkedHashMap<String, ToolExecutionComponent>()
    private var activeAssistant: AssistantMessageComponent? = null

    private var showThinking: Boolean = options.showThinking
    private var expandTools: Boolean = options.expandTools
    private var activeOverlay: OverlayHandle? = null
    private var activePromptJob: Job? = null
    private var pendingCtrlCConfirm: Boolean = false
    private var unsubSession: (() -> Unit)? = null
    private val exitSignal = CompletableDeferred<Int>()

    public val editor: Editor = Editor(
        tui = tui,
        theme = InteractiveTheme.editorTheme(session.thinkingLevel),
        scope = scope,
        placeholder = "Ask Pi anything, /command, or !bash...",
        onSubmit = { text -> handleEditorSubmit(text) },
        onChange = { text -> updateEditorAppearance(text) },
    )

    init {
        headerContainer.addChild(HeaderComponent(session))
        footerContainer.addChild(FooterComponent(session))
        editor.setAutocompleteProvider(createAutocompleteProvider())

        if (options.tuiMode == TuiMode.FULLSCREEN) {
            val doc = Container().apply {
                addChild(headerContainer)
                addChild(chatContainer)
            }
            val scroll = ScrollView(doc, follow = ScrollFollow.END)
            scrollView = scroll
            val dock = VStack().apply {
                add(editor)
                add(footerContainer)
            }
            val root = VStack().apply {
                add(scroll, basis = 0, grow = 1.0, minSize = 3)
                add(dock, grow = 0.0, shrink = 1.0)
            }
            tui.setLayoutRoot(root)
        } else {
            tui.addChild(headerContainer)
            tui.addChild(chatContainer)
            tui.addChild(Spacer(1))
            tui.addChild(editor)
            tui.addChild(footerContainer)
        }

        restoreTranscriptFromSession()
        if (session.projectTrustBlockedMcp) {
            addNotice(
                "Skipped untrusted project .pi/mcp.json (restart with --trust-project to allow).",
                InteractiveTheme::warning,
            )
        }

        tui.setFocus(editor)
        installGlobalKeyHandlers()
    }

    private fun restoreTranscriptFromSession() {
        val existing = session.messages
        if (existing.isEmpty()) return
        for (msg in existing) {
            when (msg) {
                is AgentMessage.Llm -> when (val llm = msg.message) {
                    is UserMessage -> {
                        val text = contentText(llm.content)
                        val imageCount = llm.content.count { it is ImageContent }
                        if (text.isNotBlank() || imageCount > 0) {
                            chatContainer.addChild(UserMessageComponent(text, imageCount = imageCount))
                        }
                    }
                    is AssistantMessage -> {
                        val comp = AssistantMessageComponent(llm, showThinking = showThinking)
                        assistantComponents += comp
                        chatContainer.addChild(comp)
                        for (tc in llm.toolCalls()) {
                            val toolComp = ToolExecutionComponent(tc.id, tc.name, tc.arguments, expanded = expandTools)
                            toolComponents[tc.id] = toolComp
                            chatContainer.addChild(toolComp)
                        }
                    }
                    is ToolResultMessage -> {
                        val toolComp = toolComponents[llm.toolCallId] ?: ToolExecutionComponent(
                            toolCallId = llm.toolCallId,
                            toolName = llm.toolName,
                            args = JsonObject(emptyMap()),
                            expanded = expandTools,
                        ).also {
                            toolComponents[llm.toolCallId] = it
                            chatContainer.addChild(it)
                        }
                        toolComp.complete(
                            AgentToolResult(content = llm.content, details = llm.details),
                            isError = llm.isError,
                        )
                    }
                    else -> Unit
                }
                is AgentMessage.Custom -> when (msg.role) {
                    "bashExecution" -> {
                        val parsed = runCatching {
                            PiAiJson.decodeFromJsonElement(BashExecutionMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val comp = BashExecutionComponent(parsed.command, excludedFromContext = parsed.excludeFromContext)
                        comp.setResult(
                            ProcessResult(
                                output = parsed.output,
                                exitCode = parsed.exitCode,
                                cancelled = parsed.cancelled,
                            ),
                        )
                        chatContainer.addChild(comp)
                    }
                    "compactionSummary" -> {
                        val parsed = runCatching {
                            PiAiJson.decodeFromJsonElement(CompactionSummaryMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val preview = parsed.summary.trim().lineSequence().firstOrNull().orEmpty()
                        addNotice("Compacted summary (${parsed.tokensBefore} tokens before): $preview")
                    }
                    "branchSummary" -> {
                        val parsed = runCatching {
                            PiAiJson.decodeFromJsonElement(BranchSummaryMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val preview = parsed.summary.trim().lineSequence().firstOrNull().orEmpty()
                        addNotice("Branch summary: $preview")
                    }
                    "custom" -> {
                        val parsed = runCatching {
                            PiAiJson.decodeFromJsonElement(CustomAppMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        if (parsed.display) {
                            val text = contentText(parsed.content)
                            if (text.isNotBlank()) addNotice(text)
                        }
                    }
                }
            }
        }
    }

    /**
     * Starts the interactive TUI loop and suspends until the user exits (`/quit`, `Ctrl+D`, double `Ctrl+C`).
     */
    public suspend fun run(): Int {
        unsubSession = session.subscribe { ev -> handleSessionEvent(ev) }
        tui.start()

        if (options.connectMcpOnStart && session.mcpManager != null) {
            tui.withRenderLock {
                editor.setEmbeddedStatus(InteractiveTheme.dim("Connecting MCP servers..."))
                tui.renderNow()
            }
            val snaps = runCatching { session.connectMcpServers() }.getOrDefault(emptyList())
            tui.withRenderLock {
                editor.setEmbeddedStatus(null)
                if (snaps.isNotEmpty()) {
                    val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
                    val toolsCount = snaps.sumOf { it.tools.size }
                    addNotice("MCP connected: $ok/${snaps.size} server(s), $toolsCount tool(s).")
                }
                tui.renderNow()
            }
        }

        if (!options.initialPrompt.isNullOrBlank() || options.initialImages.isNotEmpty()) {
            tui.withRenderLock {
                handleEditorSubmit(options.initialPrompt.orEmpty(), options.initialImages)
            }
        }

        return try {
            exitSignal.await()
        } finally {
            shutdown()
        }
    }

    public fun requestExit(code: Int = 0) {
        exitSignal.complete(code)
    }

    private fun shutdown() {
        activePromptJob?.cancel()
        unsubSession?.invoke()
        unsubSession = null
        tui.stop()
        modeJob.cancel()
    }

    private fun installGlobalKeyHandlers() {
        tui.addInputListener { data ->
            // Reset Ctrl+C confirmation on any non-Ctrl+C key
            if (!matchesKey(data, Key.ctrl("c"))) {
                pendingCtrlCConfirm = false
            }

            when {
                // Alt+Enter while streaming -> queue follow-up
                matchesKey(data, Key.alt("enter")) && session.isStreaming -> {
                    val text = editor.getExpandedText().trim()
                    if (text.isNotEmpty()) {
                        editor.clear()
                        session.followUp(text)
                        addNotice("Queued follow-up: $text")
                        tui.renderNow()
                    }
                    InputListenerResult(consume = true)
                }
                // Esc: close overlay -> close autocomplete -> abort streaming
                matchesKey(data, "escape") -> {
                    when {
                        activeOverlay != null -> {
                            closeOverlay()
                            InputListenerResult(consume = true)
                        }
                        editor.isAutocompleteOpen() -> {
                            editor.closeAutocomplete()
                            tui.renderNow()
                            InputListenerResult(consume = true)
                        }
                        session.isStreaming -> {
                            scope.launch { session.abort() }
                            editor.setEmbeddedStatus(InteractiveTheme.warning("Aborting..."))
                            tui.renderNow()
                            InputListenerResult(consume = true)
                        }
                        else -> null
                    }
                }
                // Ctrl+C: clear editor or exit on second press / empty editor
                matchesKey(data, Key.ctrl("c")) -> {
                    if (activeOverlay != null) {
                        closeOverlay()
                    } else if (editor.getText().isNotEmpty()) {
                        editor.clear()
                        pendingCtrlCConfirm = true
                        editor.setEmbeddedStatus(InteractiveTheme.dim("Press Ctrl+C again to exit"))
                        tui.renderNow()
                    } else if (session.isStreaming) {
                        scope.launch { session.abort() }
                        pendingCtrlCConfirm = true
                        editor.setEmbeddedStatus(InteractiveTheme.warning("Aborted. Press Ctrl+C again to exit"))
                        tui.renderNow()
                    } else {
                        requestExit(0)
                    }
                    InputListenerResult(consume = true)
                }
                // Ctrl+D on empty editor -> exit cleanly
                matchesKey(data, Key.ctrl("d")) && editor.getText().isEmpty() && activeOverlay == null -> {
                    requestExit(0)
                    InputListenerResult(consume = true)
                }
                // Ctrl+O -> toggle tool output expansion
                matchesKey(data, Key.ctrl("o")) -> {
                    expandTools = !expandTools
                    toolComponents.values.forEach { it.setExpanded(expandTools) }
                    addNotice(if (expandTools) "Tool outputs expanded." else "Tool outputs collapsed.")
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                // Ctrl+T -> toggle thinking visibility
                matchesKey(data, Key.ctrl("t")) -> {
                    showThinking = !showThinking
                    assistantComponents.forEach { it.setShowThinking(showThinking) }
                    addNotice(if (showThinking) "Thinking blocks visible." else "Thinking blocks folded.")
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                // Shift+Tab -> cycle thinking level
                matchesKey(data, Key.shift("tab")) -> {
                    val next = session.cycleThinkingLevel()
                    if (next != null) {
                        updateEditorAppearance(editor.getText())
                        addNotice("Thinking level: ${next.name.lowercase()}")
                    } else {
                        addNotice("Current model does not support thinking level cycling.")
                    }
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                // Fullscreen viewport scroll navigation (when no overlay or autocomplete dropdown is active)
                scrollView != null && activeOverlay == null && !editor.isAutocompleteOpen() && (
                    matchesKey(data, "pageup") ||
                        matchesKey(data, Key.shift("pageup")) ||
                        matchesKey(data, "pagedown") ||
                        matchesKey(data, Key.shift("pagedown")) ||
                        matchesKey(data, Key.ctrl("home")) ||
                        matchesKey(data, Key.ctrl("end"))
                    ) -> {
                    val sv = scrollView!!
                    val pageStep = (terminal.rows - 6).coerceAtLeast(4)
                    when {
                        matchesKey(data, "pageup") || matchesKey(data, Key.shift("pageup")) -> sv.scrollBy(-pageStep)
                        matchesKey(data, "pagedown") || matchesKey(data, Key.shift("pagedown")) -> sv.scrollBy(pageStep)
                        matchesKey(data, Key.ctrl("home")) -> sv.scrollToStart()
                        matchesKey(data, Key.ctrl("end")) -> sv.scrollToEnd()
                    }
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                else -> null
            }
        }
    }

    private fun updateEditorAppearance(text: String) {
        val isBash = text.startsWith("!")
        editor.theme = InteractiveTheme.editorTheme(session.thinkingLevel, isBashMode = isBash)
    }

    private fun handleEditorSubmit(rawInput: String, images: List<ImageContent> = emptyList()) {
        val text = rawInput.trim()
        if (text.isEmpty() && images.isEmpty()) return
        if (text.isNotEmpty()) {
            editor.addToHistory(text)
        }
        editor.clear()
        updateEditorAppearance("")

        // 1. Direct bash execution (!cmd or !!cmd)
        if (images.isEmpty() && text.startsWith("!")) {
            val exclude = text.startsWith("!!")
            val cmd = text.removePrefix(if (exclude) "!!" else "!").trim()
            if (cmd.isEmpty()) return
            val comp = BashExecutionComponent(cmd, excludedFromContext = exclude)
            chatContainer.addChild(comp)
            editor.setEmbeddedStatus(InteractiveTheme.bashBorder("Running bash: $cmd"))
            tui.renderNow()
            scope.launch {
                val res = runCatching { session.executeBash(cmd, excludeFromContext = exclude) }
                    .getOrElse { e -> dev.pi.coding.platform.ProcessResult(e.message ?: e.toString(), 1) }
                tui.withRenderLock {
                    comp.setResult(res)
                    editor.setEmbeddedStatus(null)
                    tui.renderNow()
                }
            }
            return
        }

        // 2. Slash commands
        if (images.isEmpty() && text.startsWith("/")) {
            if (handleSlashCommand(text)) return
        }

        // 3. While streaming -> steer current run
        if (session.isStreaming) {
            session.steer(text)
            addNotice("Steered: $text")
            tui.renderNow()
            return
        }

        // 4. Normal user prompt
        chatContainer.addChild(UserMessageComponent(text, imageCount = images.size))
        editor.setEmbeddedStatus(InteractiveTheme.accent("Working... (Esc to abort)"))
        tui.renderNow()

        activePromptJob = scope.launch {
            try {
                session.prompt(text, PromptOptions(images = images))
            } catch (e: Throwable) {
                tui.withRenderLock {
                    addNotice("Error: ${e.message ?: e}", InteractiveTheme::error)
                }
            } finally {
                tui.withRenderLock {
                    editor.setEmbeddedStatus(null)
                    tui.renderNow()
                }
            }
        }
    }

    private fun handleSlashCommand(raw: String): Boolean {
        val trimmed = raw.removePrefix("/").trim()
        val parts = trimmed.split(WHITESPACE_REGEX, limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()

        when (cmd) {
            "help", "hotkeys" -> {
                addNotice(
                    """
                    Slash commands:
                      /model [spec]        Switch model (or open interactive model picker)
                      /thinking [level]    Set thinking level (off|minimal|low|medium|high|xhigh|max)
                      /mcp [list|reconnect] Inspect or reconnect MCP servers
                      /tools               List active built-in and MCP tools
                      /stats               Show session token & cost stats
                      /session             Show current session ID and file
                      /name <title>        Rename current session
                      /compact [hint]      Compact conversation context
                      /new, /clear         Start a fresh session and clear transcript
                      /quit, /exit         Exit interactive mode
                      !cmd / !!cmd         Run shell command (!! excludes output from LLM context)
                      PgUp/PgDn, Ctrl+Home/End  Scroll transcript in --fullscreen mode
                    """.trimIndent(),
                )
            }
            "quit", "exit" -> {
                requestExit(0)
            }
            "new", "clear" -> {
                if (session.isStreaming) {
                    addNotice("Cannot start a new session while streaming; press Esc to abort first.", InteractiveTheme::warning)
                } else {
                    session.newSession()
                    chatContainer.clear()
                    assistantComponents.clear()
                    toolComponents.clear()
                    activeAssistant = null
                    addNotice("Started new session (${session.sessionId}).")
                }
            }
            "model" -> {
                if (arg.isEmpty()) {
                    openModelSelector()
                } else {
                    val found = session.modelRegistry.resolve(arg)
                    if (found != null) {
                        session.setModel(found)
                        updateEditorAppearance(editor.getText())
                        addNotice("Switched model to ${found.provider}/${found.id}")
                    } else {
                        addNotice("Model not found: $arg", InteractiveTheme::error)
                    }
                }
            }
            "thinking" -> {
                if (arg.isEmpty()) {
                    openThinkingSelector()
                } else {
                    val level = ThinkingLevel.entries.firstOrNull { it.name.equals(arg, ignoreCase = true) }
                    if (level != null) {
                        session.setThinkingLevel(level)
                        updateEditorAppearance(editor.getText())
                        addNotice("Thinking level set to ${session.thinkingLevel.name.lowercase()}")
                    } else {
                        addNotice("Invalid thinking level: $arg", InteractiveTheme::error)
                    }
                }
            }
            "mcp" -> handleMcpSlashCommand(arg)
            "tools" -> {
                val names = session.tools.map { it.name }
                addNotice("Active tools (${names.size}): ${if (names.isEmpty()) "(none)" else names.joinToString(", ")}")
            }
            "stats" -> {
                val s = session.getSessionStats()
                addNotice(
                    "Session ${s.sessionId}: ${s.userMessages} user, ${s.assistantMessages} assistant, " +
                        "${s.toolCalls} tool calls • tokens in=${s.tokens.input} out=${s.tokens.output} total=${s.tokens.total}",
                )
            }
            "session" -> {
                addNotice("Session ID: ${session.sessionId} • file: ${session.sessionFile ?: "(in-memory)"} • name: ${session.sessionName ?: "(unnamed)"}")
            }
            "name" -> {
                if (arg.isBlank()) {
                    addNotice("Usage: /name <session title>", InteractiveTheme::warning)
                } else {
                    session.setSessionName(arg)
                    addNotice("Session renamed to \"$arg\".")
                }
            }
            "compact" -> {
                editor.setEmbeddedStatus(InteractiveTheme.accent("Compacting context..."))
                tui.renderNow()
                scope.launch {
                    val outcome = runCatching { session.compact(customInstructions = arg.ifBlank { null }) }
                    tui.withRenderLock {
                        outcome
                            .onSuccess { res -> addNotice("Compacted session (tokens before: ${res.tokensBefore}).") }
                            .onFailure { e -> addNotice("Compaction failed: ${e.message}", InteractiveTheme::error) }
                        editor.setEmbeddedStatus(null)
                        tui.renderNow()
                    }
                }
            }
            else -> {
                // Allow unknown `/template` prompts to fall through to AgentSession prompt template expansion
                if (session.resources.promptTemplates.any { it.name == cmd }) {
                    return false
                }
                addNotice("Unknown command: /$cmd (type /help for available commands)", InteractiveTheme::warning)
            }
        }
        tui.renderNow()
        return true
    }

    private fun handleMcpSlashCommand(arg: String) {
        val mgr = session.mcpManager
        if (mgr == null) {
            addNotice("MCP is disabled or no MCP servers are configured (use `pi mcp add`).")
            return
        }
        val parts = arg.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        when (parts.firstOrNull()?.lowercase()) {
            null, "status", "list" -> {
                val snaps = mgr.getSnapshots()
                if (snaps.isEmpty()) {
                    addNotice("No MCP servers configured.")
                } else if (parts.isEmpty()) {
                    openMcpSelector(snaps)
                } else {
                    val summary = snaps.joinToString("\n") { s ->
                        val err = s.errorMessage?.let { " — $it" }.orEmpty()
                        "  ${s.name} [${s.status.name.lowercase()}] (${s.tools.size} tools)$err"
                    }
                    addNotice("MCP servers:\n$summary")
                }
            }
            "reconnect" -> {
                val target = parts.getOrNull(1)
                editor.setEmbeddedStatus(InteractiveTheme.accent("Reconnecting MCP..."))
                tui.renderNow()
                scope.launch {
                    if (target != null) {
                        val outcome = runCatching { mgr.connectServer(target) }
                        tui.withRenderLock {
                            outcome
                                .onSuccess { snap ->
                                    session.refreshMcpTools()
                                    addNotice("MCP '$target': ${snap.status.name.lowercase()} (${snap.tools.size} tools)")
                                }
                                .onFailure { e -> addNotice("MCP reconnect failed: ${e.message}", InteractiveTheme::error) }
                            editor.setEmbeddedStatus(null)
                            tui.renderNow()
                        }
                    } else {
                        val snaps = session.connectMcpServers()
                        tui.withRenderLock {
                            val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
                            addNotice("Reconnected MCP: $ok/${snaps.size} connected.")
                            editor.setEmbeddedStatus(null)
                            tui.renderNow()
                        }
                    }
                }
            }
            else -> addNotice("Usage: /mcp [status|list|reconnect [server]]", InteractiveTheme::warning)
        }
    }

    private fun openModelSelector() {
        val models = session.modelRegistry.getAll()
        if (models.isEmpty()) {
            addNotice("No models registered.")
            return
        }
        val list = SelectList(
            items = models.map { m ->
                val marker = if (m.provider == session.model.provider && m.id == session.model.id) " (current)" else ""
                SelectItem(
                    value = "${m.provider}/${m.id}",
                    label = "${m.provider}/${m.id}$marker",
                    description = "${m.api} • ${m.contextWindow / 1000}k ctx",
                )
            },
            maxVisible = 10,
            onSelect = { item ->
                closeOverlay()
                session.modelRegistry.resolve(item.value)?.let { m ->
                    session.setModel(m)
                    updateEditorAppearance(editor.getText())
                    addNotice("Switched model to ${m.provider}/${m.id}")
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Select Model", list)
    }

    private fun openThinkingSelector() {
        val levels = session.getAvailableThinkingLevels()
        val list = SelectList(
            items = levels.map { lvl ->
                val active = if (lvl == session.thinkingLevel) " (current)" else ""
                SelectItem(lvl.name.lowercase(), "${lvl.name.lowercase()}$active")
            },
            maxVisible = 8,
            onSelect = { item ->
                closeOverlay()
                ThinkingLevel.entries.firstOrNull { it.name.equals(item.value, ignoreCase = true) }?.let { lvl ->
                    session.setThinkingLevel(lvl)
                    updateEditorAppearance(editor.getText())
                    addNotice("Thinking level set to ${session.thinkingLevel.name.lowercase()}")
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Select Thinking Level", list)
    }

    private fun openMcpSelector(snaps: List<dev.pi.coding.mcp.McpServerSnapshot>) {
        val list = SelectList(
            items = snaps.map { s ->
                SelectItem(
                    value = s.name,
                    label = "${s.name} [${s.status.name.lowercase()}]",
                    description = s.errorMessage ?: "${s.tools.size} tool(s)",
                )
            },
            maxVisible = 8,
            onSelect = { item ->
                closeOverlay()
                handleMcpSlashCommand("reconnect ${item.value}")
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("MCP Servers (Enter to reconnect, Esc to close)", list)
    }

    private fun showModal(title: String, selectList: SelectList) {
        closeOverlay()
        val box = Box(paddingX = 1, paddingY = 0, bordered = true, borderColorFn = InteractiveTheme::accent).apply {
            addChild(Text(InteractiveTheme.accentBold(title)))
            addChild(selectList)
        }
        // Wrap so input delegates directly to selectList
        val modal = object : dev.pi.tui.core.Component {
            override val capturesViewportInput: Boolean = true
            override fun render(width: Int): List<String> = box.render(width)
            override fun handleInput(data: String) = selectList.handleInput(data)
        }
        activeOverlay = tui.showOverlay(modal, OverlayOptions(widthPercent = 80, anchor = OverlayAnchor.CENTER))
        tui.renderNow()
    }

    private fun closeOverlay() {
        activeOverlay?.hide()
        activeOverlay = null
        tui.setFocus(editor)
    }

    private fun handleSessionEvent(event: AgentSessionEvent) {
        tui.withRenderLock {
            when (event) {
                is AgentSessionEvent.Agent -> when (val ev = event.event) {
                    is AgentEvent.MessageStart -> {
                        val asst = ev.message.asAssistantOrNull() ?: return@withRenderLock
                        val comp = AssistantMessageComponent(asst, showThinking = showThinking)
                        activeAssistant = comp
                        assistantComponents += comp
                        chatContainer.addChild(comp)
                        tui.renderNow()
                    }
                    is AgentEvent.MessageUpdate -> {
                        val asst = ev.message.asAssistantOrNull() ?: return@withRenderLock
                        val comp = activeAssistant ?: AssistantMessageComponent(asst, showThinking = showThinking).also {
                            activeAssistant = it
                            assistantComponents += it
                            chatContainer.addChild(it)
                        }
                        comp.update(asst)
                        tui.requestRender()
                    }
                    is AgentEvent.MessageEnd -> {
                        val asst = ev.message.asAssistantOrNull()
                        if (asst != null) {
                            activeAssistant?.update(asst)
                            activeAssistant = null
                            tui.renderNow()
                        }
                    }
                    is AgentEvent.ToolExecutionStart -> {
                        val comp = ToolExecutionComponent(ev.toolCallId, ev.toolName, ev.args, expanded = expandTools)
                        toolComponents[ev.toolCallId] = comp
                        chatContainer.addChild(comp)
                        editor.setEmbeddedStatus(InteractiveTheme.warning("Running tool: ${ev.toolName}..."))
                        tui.renderNow()
                    }
                    is AgentEvent.ToolExecutionUpdate -> {
                        toolComponents[ev.toolCallId]?.updatePartial(ev.partialResult)
                        tui.requestRender()
                    }
                    is AgentEvent.ToolExecutionEnd -> {
                        toolComponents[ev.toolCallId]?.complete(ev.result, ev.isError)
                        editor.setEmbeddedStatus(InteractiveTheme.accent("Working... (Esc to abort)"))
                        tui.renderNow()
                    }
                    else -> Unit
                }
                is AgentSessionEvent.CompactionStart -> {
                    editor.setEmbeddedStatus(InteractiveTheme.accent("Compacting context (${event.reason})..."))
                    tui.renderNow()
                }
                is AgentSessionEvent.CompactionEnd -> {
                    editor.setEmbeddedStatus(null)
                    if (event.result != null) {
                        addNotice("Context compacted (${event.reason}).")
                    }
                    tui.renderNow()
                }
                is AgentSessionEvent.AutoRetryStart -> {
                    editor.setEmbeddedStatus(
                        InteractiveTheme.warning("Retrying (${event.attempt}/${event.maxAttempts}) in ${event.delayMs / 1000}s..."),
                    )
                    tui.renderNow()
                }
                is AgentSessionEvent.AutoRetryEnd -> {
                    if (!event.success) {
                        addNotice("Retry exhausted: ${event.finalError}", InteractiveTheme::error)
                    }
                    tui.renderNow()
                }
                AgentSessionEvent.AgentSettled -> {
                    editor.setEmbeddedStatus(null)
                    tui.renderNow()
                }
            }
        }
    }

    private fun addNotice(text: String, style: (String) -> String = InteractiveTheme::dim) {
        chatContainer.addChild(SystemNoticeComponent(text, style))
    }

    private fun createAutocompleteProvider(): CombinedAutocompleteProvider {
        val commands = listOf(
            SlashCommand("help", "Show available commands and shortcuts"),
            SlashCommand("hotkeys", "Show keyboard shortcuts"),
            SlashCommand("model", "Switch active LLM model") { prefix ->
                session.modelRegistry.getAll()
                    .map { m: Model -> AutocompleteItem("${m.provider}/${m.id}", "${m.provider}/${m.id}", m.api) }
                    .filter { prefix.isBlank() || prefix.lowercase() in it.label.lowercase() }
            },
            SlashCommand("thinking", "Set reasoning/thinking level") { prefix ->
                session.getAvailableThinkingLevels()
                    .map { AutocompleteItem(it.name.lowercase(), it.name.lowercase()) }
                    .filter { prefix.isBlank() || it.label.startsWith(prefix.lowercase()) }
            },
            SlashCommand("mcp", "Inspect or reconnect MCP servers") { prefix ->
                listOf("status", "list", "reconnect")
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("tools", "List active built-in and MCP tools"),
            SlashCommand("stats", "Show token usage and cost"),
            SlashCommand("session", "Show session ID and file path"),
            SlashCommand("name", "Set session display name"),
            SlashCommand("compact", "Compact conversation context"),
            SlashCommand("new", "Start a new session"),
            SlashCommand("clear", "Start a new session and clear transcript"),
            SlashCommand("quit", "Exit interactive mode"),
            SlashCommand("exit", "Exit interactive mode"),
        )
        return CombinedAutocompleteProvider(
            commandsProvider = {
                val templates = session.resources.promptTemplates.map { SlashCommand(it.name, it.description) }
                commands + templates
            },
            fileCandidatesProvider = { _ ->
                runCatching {
                    session.fs.listDir(session.cwd).map { entry ->
                        if (entry.isDirectory) "${entry.name}/" else entry.name
                    }
                }.getOrDefault(emptyList())
            },
        )
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
