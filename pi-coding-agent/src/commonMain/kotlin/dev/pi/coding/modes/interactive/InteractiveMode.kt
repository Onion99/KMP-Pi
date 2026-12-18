package dev.pi.coding.modes.interactive

import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentMessage
import dev.pi.agent.AgentToolResult
import dev.pi.agent.QueueMode
import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.util.contentText
import dev.pi.coding.mcp.McpConnectionStatus
import dev.pi.coding.messages.BashExecutionMessage
import dev.pi.coding.messages.BranchSummaryMessage
import dev.pi.coding.messages.CompactionSummaryMessage
import dev.pi.coding.messages.CustomAppMessage
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.platform.copyToClipboard
import dev.pi.coding.platform.openExternalEditor
import dev.pi.coding.runtime.AgentSession
import dev.pi.coding.runtime.AgentSessionEvent
import dev.pi.coding.runtime.NavigateTreeOptions
import dev.pi.coding.runtime.PromptOptions
import dev.pi.coding.session.SessionManager
import dev.pi.coding.session.SessionMessageEntry
import dev.pi.coding.session.SessionTreeNode
import dev.pi.coding.session.exportSessionToHtml
import dev.pi.tui.components.Box
import dev.pi.tui.components.Editor
import dev.pi.tui.components.ScrollFollow
import dev.pi.tui.components.ScrollView
import dev.pi.tui.components.SelectItem
import dev.pi.tui.components.SelectList
import dev.pi.tui.components.SettingsItem
import dev.pi.tui.components.SettingsList
import dev.pi.tui.components.Spacer
import dev.pi.tui.components.Text
import dev.pi.tui.components.VStack
import dev.pi.tui.core.Component
import dev.pi.tui.core.Container
import dev.pi.tui.core.InputListenerResult
import dev.pi.tui.core.OverlayAnchor
import dev.pi.tui.core.OverlayHandle
import dev.pi.tui.core.OverlayOptions
import dev.pi.tui.core.TUI
import dev.pi.tui.core.Terminal
import dev.pi.tui.core.TuiMode
import dev.pi.tui.core.VirtualTerminal
import dev.pi.tui.input.AutocompleteItem
import dev.pi.tui.input.CombinedAutocompleteProvider
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.SlashCommand
import dev.pi.tui.input.parseKey
import kotlinx.coroutines.CancellationException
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
    val theme: String? = null,
    val initialPrompt: String? = null,
    val initialImages: List<ImageContent> = emptyList(),
    val connectMcpOnStart: Boolean = true,
    val clipboardCopy: (String) -> Boolean = ::copyToClipboard,
    val externalEditor: suspend (String) -> String? = { current -> openExternalEditor(current) },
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
    private var activeBashJob: Job? = null
    private var pendingCtrlCConfirm: Boolean = false
    private var unsubSession: (() -> Unit)? = null
    private var lastEditorBashMode: Boolean = false
    private var lastEditorThinking: ThinkingLevel = session.thinkingLevel
    private val exitSignal = CompletableDeferred<Int>()
    private var keybindings: KeybindingsManager = KeybindingsLoader.load(session.agentDir, session.fs)

    public val editor: Editor = Editor(
        tui = tui,
        theme = InteractiveTheme.editorTheme(session.thinkingLevel),
        keybindings = keybindings,
        scope = scope,
        placeholder = "Ask Pi anything, /command, or !bash...",
        onSubmit = { text -> handleEditorSubmit(text) },
        onChange = { text -> updateEditorAppearance(text) },
        onExternalEditor = { launchExternalEditor() },
    )

    init {
        val initialThemeName = options.theme ?: session.settingsManager.getTheme()
        if (!initialThemeName.isNullOrBlank()) {
            InteractiveTheme.applyThemeByName(initialThemeName, session.agentDir, session.fs)
            editor.theme = InteractiveTheme.editorTheme(session.thinkingLevel)
        }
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

    private fun rebuildTranscriptFromSession() {
        chatContainer.clear()
        assistantComponents.clear()
        toolComponents.clear()
        activeAssistant = null
        restoreTranscriptFromSession()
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

        val mcpConnectJob: Job? = if (options.connectMcpOnStart && session.mcpManager != null) {
            tui.withRenderLock {
                editor.setEmbeddedStatus(InteractiveTheme.dim("Connecting MCP servers..."))
                renderEventLocked()
            }
            scope.launch {
                val snaps = runCatching { session.connectMcpServers() }.getOrDefault(emptyList())
                tui.withRenderLock {
                    if (!session.isStreaming) editor.setEmbeddedStatus(null)
                    if (snaps.isNotEmpty()) {
                        val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
                        val toolsCount = snaps.sumOf { it.tools.size }
                        addNotice("MCP connected: $ok/${snaps.size} server(s), $toolsCount tool(s).")
                    }
                    renderEventLocked()
                }
            }
        } else {
            null
        }

        if (!options.initialPrompt.isNullOrBlank() || options.initialImages.isNotEmpty()) {
            mcpConnectJob?.join()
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
        activeBashJob?.cancel()
        activePromptJob?.cancel()
        unsubSession?.invoke()
        unsubSession = null
        tui.stop()
        modeJob.cancel()
    }

    private fun launchExternalEditor() {
        if (session.isStreaming) {
            addNotice("Cannot launch external editor while streaming.", InteractiveTheme::warning)
            tui.renderNow()
            return
        }
        val current = editor.getExpandedText()
        scope.launch {
            tui.stop()
            val edited = runCatching { options.externalEditor(current) }.getOrNull()
            tui.start()
            tui.withRenderLock {
                if (edited != null) {
                    editor.setText(edited.trimEnd('\r', '\n'))
                } else {
                    addNotice("External editor closed without saving changes.", InteractiveTheme::dim)
                }
                tui.renderNow()
            }
        }
    }

    private fun installGlobalKeyHandlers() {
        tui.addInputListener { data ->
            val key = parseKey(data)
            // Reset Ctrl+C confirmation on any non-Ctrl+C key
            if (key != "ctrl+c") {
                pendingCtrlCConfirm = false
            }

            when (key) {
                // Alt+Enter while streaming -> queue follow-up
                "alt+enter" -> if (session.isStreaming) {
                    val text = editor.getExpandedText().trim()
                    if (text.isNotEmpty()) {
                        editor.clear()
                        session.followUp(text)
                        addNotice("Queued follow-up: $text")
                        tui.renderNow()
                    }
                    InputListenerResult(consume = true)
                } else {
                    null
                }
                // Esc: close overlay -> close autocomplete -> cancel !bash -> abort streaming
                "escape" -> when {
                    activeOverlay != null -> {
                        closeOverlay()
                        InputListenerResult(consume = true)
                    }
                    editor.isAutocompleteOpen() -> {
                        editor.closeAutocomplete()
                        tui.renderNow()
                        InputListenerResult(consume = true)
                    }
                    activeBashJob?.isActive == true -> {
                        activeBashJob?.cancel(CancellationException("Cancelled by Esc"))
                        editor.setEmbeddedStatus(InteractiveTheme.warning("Cancelling bash command..."))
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
                // Ctrl+C: clear editor or exit on second press / empty editor
                "ctrl+c" -> {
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
                "ctrl+d" -> if (editor.getText().isEmpty() && activeOverlay == null) {
                    requestExit(0)
                    InputListenerResult(consume = true)
                } else {
                    null
                }
                // Ctrl+O -> toggle tool output expansion
                "ctrl+o" -> {
                    expandTools = !expandTools
                    toolComponents.values.forEach { it.setExpanded(expandTools) }
                    addNotice(if (expandTools) "Tool outputs expanded." else "Tool outputs collapsed.")
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                // Ctrl+T -> toggle thinking visibility
                "ctrl+t" -> {
                    showThinking = !showThinking
                    assistantComponents.forEach { it.setShowThinking(showThinking) }
                    addNotice(if (showThinking) "Thinking blocks visible." else "Thinking blocks folded.")
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                // Shift+Tab -> cycle thinking level
                "shift+tab" -> {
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
                "pageup", "shift+pageup", "pagedown", "shift+pagedown", "ctrl+home", "ctrl+end" -> {
                    val sv = scrollView
                    if (sv != null && activeOverlay == null && !editor.isAutocompleteOpen()) {
                        val pageStep = (terminal.rows - 6).coerceAtLeast(4)
                        when (key) {
                            "pageup", "shift+pageup" -> sv.scrollBy(-pageStep)
                            "pagedown", "shift+pagedown" -> sv.scrollBy(pageStep)
                            "ctrl+home" -> sv.scrollToStart()
                            "ctrl+end" -> sv.scrollToEnd()
                        }
                        tui.renderNow()
                        InputListenerResult(consume = true)
                    } else {
                        null
                    }
                }
                else -> null
            }
        }
    }

    private fun updateEditorAppearance(text: String) {
        val isBash = text.startsWith("!")
        val level = session.thinkingLevel
        if (isBash == lastEditorBashMode && level == lastEditorThinking) return
        lastEditorBashMode = isBash
        lastEditorThinking = level
        editor.theme = InteractiveTheme.editorTheme(level, isBashMode = isBash)
    }

    private fun renderEventLocked() {
        if (terminal is VirtualTerminal) {
            tui.renderNow()
        } else {
            tui.requestRender()
        }
    }

    private fun handleEditorSubmit(rawInput: String, images: List<ImageContent> = emptyList()) {
        val text = rawInput.trim()
        if (text.isEmpty() && images.isEmpty()) return
        if (text.isNotEmpty()) {
            editor.addToHistory(text)
        }
        editor.clear()
        updateEditorAppearance("")

        // 1. Direct bash execution (!cmd or !!cmd) with live streaming & Esc cancellation
        if (images.isEmpty() && text.startsWith("!")) {
            val exclude = text.startsWith("!!")
            val cmd = text.removePrefix(if (exclude) "!!" else "!").trim()
            if (cmd.isEmpty()) return
            val comp = BashExecutionComponent(cmd, excludedFromContext = exclude)
            chatContainer.addChild(comp)
            editor.setEmbeddedStatus(InteractiveTheme.bashBorder("Running bash: $cmd (Esc to cancel)"))
            tui.renderNow()
            activeBashJob?.cancel()
            activeBashJob = scope.launch {
                val res = try {
                    session.executeBash(cmd, excludeFromContext = exclude) { chunk ->
                        tui.withRenderLock {
                            comp.appendLiveChunk(chunk)
                            renderEventLocked()
                        }
                    }
                } catch (_: CancellationException) {
                    ProcessResult(output = "", exitCode = null, cancelled = true)
                } catch (e: Throwable) {
                    ProcessResult(output = e.message ?: e.toString(), exitCode = 1)
                }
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
                      /tree [--summarize]  Browse & switch branches (optional branch summary)
                      /label [id] <text>   Bookmark current leaf or entry ID (use `clear` to remove)
                      /fork [entryId]      Fork session from an earlier user message
                      /resume [query]      Resume a recent session (interactive picker or search)
                      /settings            Interactive settings overlay (theme, compaction, retry, queues)
                      /theme [name]        Switch UI theme (dark, light, minimal, or custom JSON)
                      /export [file.html]  Export current session to a standalone HTML transcript
                      /copy                Copy last assistant response to system clipboard
                      /login [provider]    Check or start provider authentication
                      /logout [provider]   Remove stored credentials for a provider
                      /reload              Reload settings, context files, skills, templates, models.json
                      /mcp [list|reconnect] Inspect or reconnect MCP servers
                      /mcp:<srv>:<prompt>  Expand and run an MCP server prompt template
                      /tools               List active built-in and MCP tools
                      /stats               Show session token & cost stats
                      /session             Show current session ID and file
                      /name <title>        Rename current session
                      /compact [hint]      Compact conversation context
                      /new, /clear         Start a fresh session and clear transcript
                      /quit, /exit         Exit interactive mode
                      !cmd / !!cmd         Run shell command (Esc cancels; !! excludes from context)
                      Ctrl+G               Edit prompt in external ${'$'}VISUAL/${'$'}EDITOR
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
            "tree" -> {
                if (session.isStreaming) {
                    addNotice("Cannot switch branches while streaming; press Esc to abort first.", InteractiveTheme::warning)
                } else {
                    val summarize = arg.equals("--summarize", ignoreCase = true) ||
                        arg.equals("summarize", ignoreCase = true) ||
                        arg.equals("-s", ignoreCase = true)
                    openTreeSelector(summarizeOnSwitch = summarize)
                }
            }
            "label" -> {
                if (arg.isBlank()) {
                    addNotice("Usage: /label <text> | /label <entryId> <text> | /label clear", InteractiveTheme::warning)
                } else {
                    val labelParts = arg.split(WHITESPACE_REGEX, limit = 2)
                    val firstExists = session.sessionManager.getEntry(labelParts[0]) != null
                    val targetId = if (firstExists) labelParts[0] else session.sessionManager.getLeafId()
                    val rawLabel = if (firstExists) labelParts.getOrNull(1)?.trim().orEmpty() else arg.trim()
                    if (targetId == null) {
                        addNotice("No session entry available to label yet.", InteractiveTheme::warning)
                    } else {
                        val nextLabel = if (rawLabel.isEmpty() || rawLabel.equals("clear", ignoreCase = true)) null else rawLabel
                        runCatching { session.setEntryLabel(targetId, nextLabel) }
                            .onSuccess {
                                if (nextLabel == null) {
                                    addNotice("Cleared label on entry $targetId.")
                                } else {
                                    addNotice("Labeled entry $targetId as \"$nextLabel\".")
                                }
                            }
                            .onFailure { e -> addNotice("Label failed: ${e.message}", InteractiveTheme::error) }
                    }
                }
            }
            "fork" -> {
                if (session.isStreaming) {
                    addNotice("Cannot fork session while streaming; press Esc to abort first.", InteractiveTheme::warning)
                } else if (arg.isNotBlank()) {
                    val outcome = runCatching { session.fork(arg) }
                    outcome.onSuccess { forkedText ->
                        rebuildTranscriptFromSession()
                        if (!forkedText.isNullOrBlank()) editor.setText(forkedText)
                        addNotice("Forked session from entry $arg -> new session ${session.sessionId}.")
                    }.onFailure { e ->
                        addNotice("Fork failed: ${e.message}", InteractiveTheme::error)
                    }
                } else {
                    openForkSelector()
                }
            }
            "resume" -> {
                if (session.isStreaming) {
                    addNotice("Cannot switch sessions while streaming; press Esc to abort first.", InteractiveTheme::warning)
                } else {
                    openResumeSelector(arg.ifBlank { null })
                }
            }
            "settings" -> openSettingsModal()
            "theme" -> {
                if (arg.isBlank()) {
                    openThemeSelector()
                } else if (applyThemeAndPersist(arg)) {
                    addNotice("Theme switched to '${InteractiveTheme.current.name}'.")
                } else {
                    val avail = ThemeLoader.listAvailableNames(session.agentDir, session.fs).joinToString(", ")
                    addNotice("Unknown theme '$arg'. Available: $avail", InteractiveTheme::error)
                }
            }
            "export" -> {
                val defaultFile = "pi-session-${session.sessionId.take(8).ifEmpty { "export" }}.html"
                val outPath = session.fs.resolve(session.cwd, arg.ifBlank { defaultFile })
                val outcome = runCatching {
                    val html = exportSessionToHtml(session.sessionManager)
                    session.fs.writeText(outPath, html)
                    outPath
                }
                outcome.onSuccess { path ->
                    addNotice("Exported HTML transcript to $path", InteractiveTheme::success)
                }.onFailure { e ->
                    addNotice("Export failed: ${e.message}", InteractiveTheme::error)
                }
            }
            "copy" -> {
                val lastText = session.getLastAssistantText()
                if (lastText.isNullOrBlank()) {
                    addNotice("No assistant message available to copy.", InteractiveTheme::warning)
                } else if (options.clipboardCopy(lastText)) {
                    addNotice("Copied last assistant response (${lastText.length} chars) to clipboard.", InteractiveTheme::success)
                } else {
                    addNotice("Clipboard copy unavailable in this terminal environment.", InteractiveTheme::warning)
                }
            }
            "login" -> handleLoginSlashCommand(arg)
            "logout" -> handleLogoutSlashCommand(arg)
            "reload" -> {
                val res = session.reloadResources()
                keybindings = KeybindingsLoader.load(session.agentDir, session.fs)
                session.settingsManager.getTheme()?.let {
                    InteractiveTheme.applyThemeByName(it, session.agentDir, session.fs)
                }
                editor.theme = InteractiveTheme.editorTheme(session.thinkingLevel, isBashMode = lastEditorBashMode)
                editor.setAutocompleteProvider(createAutocompleteProvider())
                val diagSuffix = if (res.diagnostics.isNotEmpty()) " (${res.diagnostics.size} diagnostic(s))" else ""
                addNotice(
                    "Reloaded resources: ${res.contextFileCount} context file(s), ${res.skillCount} skill(s), " +
                        "${res.promptTemplateCount} template(s), ${res.customModelCount} custom model(s)$diagSuffix.",
                    InteractiveTheme::success,
                )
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
                val extCmd = session.extensionRegistry.getCommand(cmd)
                if (extCmd != null) {
                    scope.launch {
                        val outcome = runCatching { session.executeExtensionCommand(cmd, arg) }
                        tui.withRenderLock {
                            outcome
                                .onSuccess { msg ->
                                    if (!msg.isNullOrBlank()) addNotice(msg)
                                }
                                .onFailure { e ->
                                    addNotice("Extension command /$cmd failed: ${e.message}", InteractiveTheme::error)
                                }
                            tui.renderNow()
                        }
                    }
                    tui.renderNow()
                    return true
                }
                // Allow `/template`, `/skill:<name>`, and `/mcp:<server>:<prompt>` to fall through to AgentSession expansion
                if (session.resources.promptTemplates.any { it.name == cmd }) {
                    return false
                }
                if (cmd.startsWith("skill:")) {
                    val skillName = cmd.removePrefix("skill:")
                    if (session.resources.skills.any { it.name.equals(skillName, ignoreCase = true) }) {
                        return false
                    }
                }
                if (cmd.startsWith("mcp:")) {
                    val mcpTarget = cmd.removePrefix("mcp:")
                    val colon = mcpTarget.indexOf(':')
                    if (colon > 0 && colon < mcpTarget.lastIndex) {
                        val srv = mcpTarget.substring(0, colon)
                        val pr = mcpTarget.substring(colon + 1)
                        if (session.mcpManager?.getAvailablePrompts()?.any { it.first == srv && it.second.name == pr } == true) {
                            return false
                        }
                    }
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

    private fun applyThemeAndPersist(name: String): Boolean {
        if (!InteractiveTheme.applyThemeByName(name, session.agentDir, session.fs)) return false
        session.settingsManager.setTheme(InteractiveTheme.current.name)
        runCatching { session.settingsManager.saveGlobal() }
        editor.theme = InteractiveTheme.editorTheme(session.thinkingLevel, isBashMode = lastEditorBashMode)
        tui.requestRender(force = true)
        return true
    }

    private fun openThemeSelector() {
        val names = ThemeLoader.listAvailableNames(session.agentDir, session.fs)
        val curName = InteractiveTheme.current.name
        val list = SelectList(
            items = names.map { n ->
                val mark = if (n.equals(curName, ignoreCase = true)) " (current)" else ""
                SelectItem(value = n, label = "$n$mark")
            },
            maxVisible = 8,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                applyThemeAndPersist(item.value)
                addNotice("Theme switched to '${InteractiveTheme.current.name}'.")
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Select Theme", list)
    }

    private fun openSettingsModal() {
        val themes = ThemeLoader.listAvailableNames(session.agentDir, session.fs)
        val items = listOf(
            SettingsItem(
                id = "theme",
                label = "Theme",
                currentValue = InteractiveTheme.current.name,
                values = themes,
                description = "Active color theme (dark, light, minimal, or custom JSON)",
            ),
            SettingsItem(
                id = "autoCompaction",
                label = "Auto compaction",
                currentValue = if (session.autoCompactionEnabled) "on" else "off",
                values = listOf("on", "off"),
                description = "Automatically compact context when approaching the model limit",
            ),
            SettingsItem(
                id = "autoRetry",
                label = "Auto retry",
                currentValue = if (session.autoRetryEnabled) "on" else "off",
                values = listOf("on", "off"),
                description = "Retry transient 429/5xx provider errors with exponential backoff",
            ),
            SettingsItem(
                id = "steeringMode",
                label = "Steering queue mode",
                currentValue = if (session.steeringMode == QueueMode.ALL) "all" else "one-at-a-time",
                values = listOf("one-at-a-time", "all"),
                description = "How mid-run steering messages are delivered",
            ),
            SettingsItem(
                id = "followUpMode",
                label = "Follow-up queue mode",
                currentValue = if (session.followUpMode == QueueMode.ALL) "all" else "one-at-a-time",
                values = listOf("one-at-a-time", "all"),
                description = "How Alt+Enter follow-up messages are drained",
            ),
            SettingsItem(
                id = "showThinking",
                label = "Show thinking blocks",
                currentValue = if (showThinking) "on" else "off",
                values = listOf("on", "off"),
                description = "Display reasoning/thinking blocks inline (Ctrl+T)",
            ),
            SettingsItem(
                id = "expandTools",
                label = "Expand tool outputs",
                currentValue = if (expandTools) "on" else "off",
                values = listOf("on", "off"),
                description = "Show full tool outputs instead of collapsed previews (Ctrl+O)",
            ),
        )
        val settingsList = SettingsList(
            items = items,
            maxVisible = 10,
            keybindings = keybindings,
            onChange = { id, newValue ->
                when (id) {
                    "theme" -> applyThemeAndPersist(newValue)
                    "autoCompaction" -> {
                        session.setAutoCompactionEnabled(newValue == "on")
                        runCatching { session.settingsManager.saveGlobal() }
                    }
                    "autoRetry" -> {
                        session.setAutoRetryEnabled(newValue == "on")
                        runCatching { session.settingsManager.saveGlobal() }
                    }
                    "steeringMode" -> {
                        session.setSteeringMode(if (newValue == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME)
                        runCatching { session.settingsManager.saveGlobal() }
                    }
                    "followUpMode" -> {
                        session.setFollowUpMode(if (newValue == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME)
                        runCatching { session.settingsManager.saveGlobal() }
                    }
                    "showThinking" -> {
                        showThinking = newValue == "on"
                        assistantComponents.forEach { it.setShowThinking(showThinking) }
                    }
                    "expandTools" -> {
                        expandTools = newValue == "on"
                        toolComponents.values.forEach { it.setExpanded(expandTools) }
                    }
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModalComponent("Settings", settingsList)
    }

    private fun openTreeSelector(summarizeOnSwitch: Boolean = false) {
        val tree = session.sessionManager.getTree()
        if (tree.isEmpty()) {
            addNotice("Session tree is empty.")
            return
        }
        val currentLeaf = session.sessionManager.getLeafId()
        val flatItems = mutableListOf<SelectItem>()

        fun walk(nodes: List<SessionTreeNode>, prefix: String) {
            nodes.forEachIndexed { idx, node ->
                val isLast = idx == nodes.lastIndex
                val branch = if (prefix.isEmpty()) "" else if (isLast) "└─ " else "├─ "
                val e = node.entry
                val marker = if (e.id == currentLeaf) " (current)" else ""
                val lblTag = node.label?.let { " [$it]" }.orEmpty()
                val summary = when (e) {
                    is SessionMessageEntry -> {
                        val role = e.message.role
                        val preview = when (role) {
                            "user" -> e.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                            "assistant" -> e.message.asAssistantOrNull()?.textContent().orEmpty()
                            else -> role
                        }.replace('\n', ' ').take(48)
                        "$role: $preview"
                    }
                    else -> e::class.simpleName?.removeSuffix("Entry") ?: e.id
                }
                flatItems += SelectItem(
                    value = e.id,
                    label = "$prefix$branch${e.id} $summary$lblTag$marker",
                    description = e.timestamp,
                )
                val nextPrefix = if (prefix.isEmpty()) "  " else prefix + if (isLast) "   " else "│  "
                if (node.children.isNotEmpty()) {
                    walk(node.children, nextPrefix)
                }
            }
        }
        walk(tree, "")

        val list = SelectList(
            items = flatItems,
            maxVisible = 12,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                if (summarizeOnSwitch) {
                    editor.setEmbeddedStatus(InteractiveTheme.accent("Summarizing abandoned branch..."))
                    tui.renderNow()
                    scope.launch {
                        val outcome = runCatching {
                            session.navigateTree(item.value, NavigateTreeOptions(summarize = true))
                        }
                        tui.withRenderLock {
                            editor.setEmbeddedStatus(null)
                            outcome
                                .onSuccess { res ->
                                    if (res.cancelled) {
                                        addNotice("Tree navigation cancelled by extension.", InteractiveTheme::warning)
                                    } else {
                                        rebuildTranscriptFromSession()
                                        val suffix = if (res.summaryText != null) " (branch summarized)" else ""
                                        addNotice("Switched session branch to entry ${item.value}$suffix.")
                                    }
                                }
                                .onFailure { e -> addNotice("Branch switch failed: ${e.message}", InteractiveTheme::error) }
                            tui.renderNow()
                        }
                    }
                } else {
                    scope.launch {
                        val outcome = runCatching { session.navigateTree(item.value) }
                        tui.withRenderLock {
                            outcome
                                .onSuccess { res ->
                                    if (res.cancelled) {
                                        addNotice("Tree navigation cancelled by extension.", InteractiveTheme::warning)
                                    } else {
                                        rebuildTranscriptFromSession()
                                        addNotice("Switched session branch to entry ${item.value}.")
                                    }
                                }
                                .onFailure { e -> addNotice("Branch switch failed: ${e.message}", InteractiveTheme::error) }
                            tui.renderNow()
                        }
                    }
                }
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        val title = if (summarizeOnSwitch) {
            "Session Tree (Enter to switch & summarize abandoned branch)"
        } else {
            "Session Tree (Enter to switch branch)"
        }
        showModal(title, list)
    }

    private fun openForkSelector() {
        val userEntries = session.sessionManager.getBranch()
            .filterIsInstance<SessionMessageEntry>()
            .filter { it.message.role == "user" }
        if (userEntries.isEmpty()) {
            addNotice("No user messages in current branch to fork from.", InteractiveTheme::warning)
            return
        }
        val list = SelectList(
            items = userEntries.reversed().map { e ->
                val text = e.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                    .replace('\n', ' ')
                    .take(64)
                SelectItem(value = e.id, label = "${e.id}: $text", description = e.timestamp)
            },
            maxVisible = 10,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                runCatching { session.fork(item.value) }
                    .onSuccess { forkedText ->
                        rebuildTranscriptFromSession()
                        if (!forkedText.isNullOrBlank()) editor.setText(forkedText)
                        addNotice("Forked session from ${item.value} -> new session ${session.sessionId}.")
                    }
                    .onFailure { e -> addNotice("Fork failed: ${e.message}", InteractiveTheme::error) }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Fork From User Message", list)
    }

    private fun openResumeSelector(query: String?) {
        if (!query.isNullOrBlank()) {
            val pathCand = session.fs.resolve(session.cwd, query)
            if (session.fs.exists(pathCand) && session.fs.isFile(pathCand)) {
                runCatching { session.switchSession(pathCand) }
                    .onSuccess {
                        rebuildTranscriptFromSession()
                        addNotice("Resumed session ${session.sessionId} ($pathCand).")
                    }
                    .onFailure { e -> addNotice("Resume failed: ${e.message}", InteractiveTheme::error) }
                return
            }
        }
        val dir = session.sessionManager.getSessionDir().ifBlank {
            SessionManager.defaultSessionDir(session.cwd, session.fs)
        }
        val all = SessionManager.list(dir, session.fs)
        val filtered = if (query.isNullOrBlank()) {
            all
        } else {
            val needle = query.lowercase()
            all.filter { info ->
                info.id.lowercase().contains(needle) ||
                    info.name?.lowercase()?.contains(needle) == true ||
                    info.firstMessage.lowercase().contains(needle)
            }
        }
        if (filtered.isEmpty()) {
            addNotice("No matching sessions found in $dir.", InteractiveTheme::warning)
            return
        }
        val list = SelectList(
            items = filtered.map { info ->
                val title = info.name?.takeIf { it.isNotBlank() } ?: info.firstMessage.replace('\n', ' ').take(48).ifBlank { "(empty)" }
                val active = if (info.id == session.sessionId) " (current)" else ""
                SelectItem(
                    value = info.path,
                    label = "${info.id.take(8)} — $title$active",
                    description = "${info.messageCount} msgs",
                )
            },
            maxVisible = 10,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                runCatching { session.switchSession(item.value) }
                    .onSuccess {
                        rebuildTranscriptFromSession()
                        addNotice("Resumed session ${session.sessionId}.")
                    }
                    .onFailure { e -> addNotice("Resume failed: ${e.message}", InteractiveTheme::error) }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Resume Session", list)
    }

    private fun handleLoginSlashCommand(arg: String) {
        val am = session.authManager
        if (am == null) {
            addNotice("AuthManager is not configured in this session.", InteractiveTheme::warning)
            return
        }
        val providers = listOf("openai", "openai-codex", "anthropic", "google", "google-vertex", "deepseek", "groq", "openrouter", "xai")
        if (arg.isNotBlank()) {
            val resolved = am.resolveProviderId(arg) ?: arg
            val configured = am.isProviderConfiguredSync(resolved)
            val statusMsg = if (configured) {
                "Provider '$resolved' already has valid credentials configured. To re-authenticate run `pi auth login $resolved`."
            } else {
                "Provider '$resolved' is not logged in yet. Run `pi auth login $resolved` in your terminal (or set its API key env var)."
            }
            addNotice(statusMsg, if (configured) InteractiveTheme::success else InteractiveTheme::warning)
            return
        }
        val list = SelectList(
            items = providers.map { p ->
                val ready = am.isProviderConfiguredSync(p)
                SelectItem(
                    value = p,
                    label = "$p ${if (ready) "[configured]" else "[not logged in]"}",
                    description = if (ready) "Credentials present" else "Run `pi auth login $p`",
                )
            },
            maxVisible = 10,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                handleLoginSlashCommand(item.value)
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Provider Auth Status / Login", list)
    }

    private fun handleLogoutSlashCommand(arg: String) {
        val am = session.authManager
        if (am == null) {
            addNotice("AuthManager is not configured in this session.", InteractiveTheme::warning)
            return
        }
        if (arg.isNotBlank()) {
            val resolved = am.resolveProviderId(arg) ?: arg
            scope.launch {
                val removed = runCatching { am.logout(resolved) }.getOrDefault(false)
                tui.withRenderLock {
                    if (removed) {
                        addNotice("Logged out of provider '$resolved'.", InteractiveTheme::success)
                    } else {
                        addNotice("No stored credentials found for provider '$resolved'.", InteractiveTheme::warning)
                    }
                    tui.renderNow()
                }
            }
            return
        }
        val providers = listOf("openai", "openai-codex", "anthropic", "google", "google-vertex", "deepseek", "groq", "openrouter", "xai")
            .filter { am.isProviderConfiguredSync(it) }
        if (providers.isEmpty()) {
            addNotice("No stored provider credentials to log out from.", InteractiveTheme::dim)
            return
        }
        val list = SelectList(
            items = providers.map { p -> SelectItem(value = p, label = p, description = "Remove stored credentials") },
            maxVisible = 8,
            keybindings = keybindings,
            onSelect = { item ->
                closeOverlay()
                handleLogoutSlashCommand(item.value)
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModal("Logout Provider", list)
    }

    private fun showModal(title: String, selectList: SelectList) {
        showModalComponent(title, selectList)
    }

    private fun showModalComponent(title: String, content: Component) {
        closeOverlay()
        val box = Box(paddingX = 1, paddingY = 0, bordered = true, borderColorFn = InteractiveTheme::accent).apply {
            addChild(Text(InteractiveTheme.accentBold(title)))
            addChild(content)
        }
        // Wrap so input delegates directly to modal content
        val modal = object : Component {
            override val capturesViewportInput: Boolean = true
            override fun render(width: Int): List<String> = box.render(width)
            override fun handleInput(data: String) = content.handleInput(data)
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
                        renderEventLocked()
                    }
                    is AgentEvent.MessageUpdate -> {
                        val asst = ev.message.asAssistantOrNull() ?: return@withRenderLock
                        val existing = activeAssistant
                        if (existing == null) {
                            val created = AssistantMessageComponent(asst, showThinking = showThinking)
                            activeAssistant = created
                            assistantComponents += created
                            chatContainer.addChild(created)
                        } else {
                            when (val ae = ev.assistantMessageEvent) {
                                is AssistantMessageEvent.TextDelta -> existing.appendTextDelta(ae.delta)
                                is AssistantMessageEvent.ThinkingDelta -> existing.appendThinkingDelta(ae.delta)
                                is AssistantMessageEvent.ThinkingStart -> existing.startNextThinkingBlock()
                                is AssistantMessageEvent.TextStart,
                                is AssistantMessageEvent.ToolCallStart,
                                is AssistantMessageEvent.ToolCallDelta,
                                is AssistantMessageEvent.ToolCallEnd,
                                -> Unit
                                else -> existing.update(asst)
                            }
                        }
                        tui.requestRender()
                    }
                    is AgentEvent.MessageEnd -> {
                        val asst = ev.message.asAssistantOrNull()
                        if (asst != null) {
                            activeAssistant?.update(asst)
                            activeAssistant = null
                            renderEventLocked()
                        }
                    }
                    is AgentEvent.ToolExecutionStart -> {
                        val comp = ToolExecutionComponent(ev.toolCallId, ev.toolName, ev.args, expanded = expandTools)
                        toolComponents[ev.toolCallId] = comp
                        chatContainer.addChild(comp)
                        editor.setEmbeddedStatus(InteractiveTheme.warning("Running tool: ${ev.toolName}..."))
                        renderEventLocked()
                    }
                    is AgentEvent.ToolExecutionUpdate -> {
                        toolComponents[ev.toolCallId]?.updatePartial(ev.partialResult)
                        tui.requestRender()
                    }
                    is AgentEvent.ToolExecutionEnd -> {
                        toolComponents[ev.toolCallId]?.complete(ev.result, ev.isError)
                        editor.setEmbeddedStatus(InteractiveTheme.accent("Working... (Esc to abort)"))
                        renderEventLocked()
                    }
                    else -> Unit
                }
                is AgentSessionEvent.CompactionStart -> {
                    editor.setEmbeddedStatus(InteractiveTheme.accent("Compacting context (${event.reason})..."))
                    renderEventLocked()
                }
                is AgentSessionEvent.CompactionEnd -> {
                    editor.setEmbeddedStatus(null)
                    if (event.result != null) {
                        rebuildTranscriptFromSession()
                        addNotice("Context compacted (${event.reason}).")
                    }
                    renderEventLocked()
                }
                is AgentSessionEvent.AutoRetryStart -> {
                    editor.setEmbeddedStatus(
                        InteractiveTheme.warning("Retrying (${event.attempt}/${event.maxAttempts}) in ${event.delayMs / 1000}s..."),
                    )
                    renderEventLocked()
                }
                is AgentSessionEvent.AutoRetryEnd -> {
                    if (!event.success) {
                        addNotice("Retry exhausted: ${event.finalError}", InteractiveTheme::error)
                    }
                    renderEventLocked()
                }
                is AgentSessionEvent.TreeNavigated -> {
                    renderEventLocked()
                }
                AgentSessionEvent.AgentSettled -> {
                    editor.setEmbeddedStatus(null)
                    renderEventLocked()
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
            SlashCommand("tree", "Browse and switch branches in the session tree") { prefix ->
                listOf("--summarize")
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it, "Summarize abandoned branch on switch") }
            },
            SlashCommand("label", "Bookmark current leaf or entry ID with a label"),
            SlashCommand("fork", "Fork session from an earlier user message"),
            SlashCommand("resume", "Resume a recent session"),
            SlashCommand("settings", "Configure theme, compaction, retry, and queue modes"),
            SlashCommand("theme", "Switch active color theme") { prefix ->
                ThemeLoader.listAvailableNames(session.agentDir, session.fs)
                    .filter { prefix.isBlank() || it.lowercase().startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("export", "Export current session to a standalone HTML file"),
            SlashCommand("copy", "Copy last assistant response to clipboard"),
            SlashCommand("login", "Check or manage provider authentication"),
            SlashCommand("logout", "Remove stored credentials for a provider"),
            SlashCommand("reload", "Reload settings, skills, templates, context, and models.json"),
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
                val skills = session.resources.skills.map { SlashCommand("skill:${it.name}", it.description) }
                val mcpPrompts = session.mcpManager?.getAvailablePrompts().orEmpty().map { (srv, p) ->
                    SlashCommand("mcp:$srv:${p.name}", p.description ?: "MCP prompt ($srv)")
                }
                val extCommands = session.extensionCommands.map { c ->
                    SlashCommand(c.name, c.description.ifBlank { "Extension command" })
                }
                commands + extCommands + templates + skills + mcpPrompts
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
