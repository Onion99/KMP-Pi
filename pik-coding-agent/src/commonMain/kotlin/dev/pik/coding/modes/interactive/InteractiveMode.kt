package dev.pik.coding.modes.interactive

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.QueueMode
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.AuthType
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.ProviderAuthDefinition
import dev.pik.ai.auth.openBrowserUrl
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getEnv
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.extensions.ExtensionUiNotifyLevel
import dev.pik.coding.i18n.LANGUAGE_AUTO
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.i18n.S
import dev.pik.coding.i18n.isValidLanguageInput
import dev.pik.coding.i18n.normalizeLanguageSetting
import dev.pik.coding.i18n.resolveAutoLocale
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.messages.BashExecutionMessage
import dev.pik.coding.messages.BranchSummaryMessage
import dev.pik.coding.messages.CompactionSummaryMessage
import dev.pik.coding.messages.CustomAppMessage
import dev.pik.coding.platform.ClipboardImage
import dev.pik.coding.platform.ClipboardPayload
import dev.pik.coding.platform.ExternalEditorException
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.copyToClipboard
import dev.pik.coding.platform.ioDispatcher
import dev.pik.coding.platform.openExternalEditor
import dev.pik.coding.platform.readClipboard
import dev.pik.coding.resources.CoalescedSettingsPersister
import dev.pik.coding.resources.DEFAULT_MAX_IMAGE_READ_BYTES
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.ResolvedPastedFile
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SkillSourceScope
import dev.pik.coding.resources.extractPastedFilePaths
import dev.pik.coding.resources.formatAttachmentBytes
import dev.pik.coding.resources.loadClipboardImage
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.runtime.NavigateTreeOptions
import dev.pik.coding.runtime.PromptOptions
import dev.pik.coding.loop.LoopAiDraftRequest
import dev.pik.coding.loop.LoopLegacyMigration
import dev.pik.coding.loop.LoopPlanAiDrafter
import dev.pik.coding.loop.LoopPlanLoader
import dev.pik.coding.loop.LoopPresetInfo
import dev.pik.coding.loop.LoopPresets
import dev.pik.coding.loop.LoopPromptDryRunCompiler
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopSecurityException
import dev.pik.coding.loop.LoopStudioDraft
import dev.pik.coding.loop.RoleEntry
import dev.pik.coding.loop.RoleSource
import dev.pik.coding.loop.StepExecutionRecord
import dev.pik.coding.modes.interactive.loop.LoopNodeEditorModal
import dev.pik.coding.modes.interactive.loop.LoopRoleEditorModal
import dev.pik.coding.modes.interactive.loop.LoopStepDryRunModal
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.modes.interactive.loop.LoopTuiController
import dev.pik.coding.modes.interactive.loop.RoleSaveScope
import dev.pik.coding.modes.interactive.loop.StudioFocus
import dev.pik.coding.sdk.selectPostLoginDefaultModel
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.SessionMessageEntry
import dev.pik.coding.session.exportSessionToHtml
import dev.pik.tui.components.BRAILLE_SPINNER_FRAMES
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Editor
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.components.HStack
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.SelectItem
import dev.pik.tui.components.SettingsItem
import dev.pik.tui.components.SettingsList
import dev.pik.tui.components.Spacer
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.Container
import dev.pik.tui.core.InputListenerResult
import dev.pik.tui.core.LayoutRect
import dev.pik.tui.core.OverlayAnchor
import dev.pik.tui.core.OverlayHandle
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.Terminal
import dev.pik.tui.core.TextSelection
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.AutocompleteItem
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.SlashCommand
import dev.pik.tui.input.parseKey
import dev.pik.tui.input.parseMouseEvent
import dev.pik.tui.util.TerminalColorSupport
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs

private suspend fun defaultExternalMarkdownEditor(current: String): String? =
    openExternalEditor(current)

public data class InteractiveModeOptions(
    val tuiMode: TuiMode = TuiMode.FULLSCREEN,
    val showThinking: Boolean = true,
    val expandTools: Boolean = false,
    val theme: String? = null,
    val language: String? = null,
    val systemLocaleProvider: (() -> String?)? = null,
    val asyncSettingsPersist: Boolean? = null,
    val settingsPersistDebounceMs: Long = 15L,
    val initialPrompt: String? = null,
    val initialImages: List<ImageContent> = emptyList(),
    val connectMcpOnStart: Boolean = true,
    val discoverCliModelsOnStart: Boolean = false,
    val showInspector: Boolean = true,
    val showHardwareCursor: Boolean = false,
    val inputFeedback: EditorInputFeedbackMode? = null,
    val clipboardCopy: (String) -> Boolean = ::copyToClipboard,
    val clipboardRead: suspend () -> ClipboardPayload? = ::readClipboard,
    val externalEditor: suspend (String) -> String? = ::defaultExternalMarkdownEditor,
    val nowMs: () -> Long = ::currentTimeMillis,
    val initialLoopSpec: String? = null,
    val initialResumeLoopId: String? = null,
)

internal fun resolveEffectiveInputFeedbackMode(
    configured: String,
    reducedMotionEnv: String? = getEnv("REDUCED_MOTION") ?: getEnv("PIK_REDUCED_MOTION"),
    termEnv: String? = getEnv("TERM"),
    isTty: Boolean = true,
): EditorInputFeedbackMode {
    if (!isTty) return EditorInputFeedbackMode.OFF
    if (termEnv?.trim().equals("dumb", ignoreCase = true)) return EditorInputFeedbackMode.OFF
    val reduced = reducedMotionEnv?.trim()?.lowercase()
    if (reduced in setOf("1", "true", "yes", "reduce", "on")) return EditorInputFeedbackMode.OFF
    return when (configured.trim().lowercase()) {
        "off", "none", "false", "0" -> EditorInputFeedbackMode.OFF
        "subtle", "low", "reduced" -> EditorInputFeedbackMode.SUBTLE
        else -> EditorInputFeedbackMode.FULL
    }
}

private fun EditorInputFeedbackMode.toSettingValue(): String = when (this) {
    EditorInputFeedbackMode.OFF -> "off"
    EditorInputFeedbackMode.SUBTLE -> "subtle"
    EditorInputFeedbackMode.FULL -> "full"
}

/**
 * Interactive terminal UI mode for Pik (`--mode tui` / `--mode interactive`).
 * Implements the **Adaptive Split Workspace** design (Direction C):
 * - Wide `--fullscreen` (`>= 110` cols): 2-pane split with Editorial Rail conversation + collapsible Inspector (`Ctrl+B`)
 * - Compact/narrow or `REGULAR` scrollback mode: seamless single-column Editorial Rail + compact 1-line status bar
 * - Unified `Ctrl+K` Command Palette, live type-to-filter fuzzy modals, animated braille spinner + elapsed timer,
 *   transient toast notifications, and full live theme switching across `dark`, `light`, `minimal`, and custom JSON themes.
 */
public class InteractiveMode(
    public val session: AgentSession,
    public val terminal: Terminal,
    private val options: InteractiveModeOptions = InteractiveModeOptions(),
    parentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val modeJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + modeJob)
    @Volatile
    private var isShutdown: Boolean = false
    private val settingsPersister: CoalescedSettingsPersister = CoalescedSettingsPersister(
        settingsManager = session.settingsManager,
        scope = scope,
        dispatcher = ioDispatcher(),
        debounceMs = options.settingsPersistDebounceMs.coerceAtLeast(0L),
        syncMode = when (options.asyncSettingsPersist) {
            true -> false
            false -> true
            null -> session.fs is InMemoryFileSystem
        },
        onError = { err ->
            if (!isShutdown) {
                tui.withRenderLock {
                    showToast(S.toastSettingsSaveFailed(err.message), InteractiveTheme::error)
                }
                tui.requestRender()
            }
        },
    )

    private fun scheduleSettingsSave() {
        settingsPersister.scheduleSave()
    }

    public val tui: TUI = TUI(
        terminal = terminal,
        mode = options.tuiMode,
        showHardwareCursor = options.showHardwareCursor,
        scope = scope,
    )

    private val headerContainer = Container()
    private val chatContainer = Container()
    private val transcriptComponents = mutableListOf<Component>()
    private var scrollHistory: ScrollHistory? = null
    private val footerContainer = Container()
    internal var scrollView: ScrollView? = null
        private set

    public val currentTuiMode: TuiMode
        get() = tui.mode

    private val assistantComponents = mutableListOf<AssistantMessageComponent>()
    private val toolComponents = LinkedHashMap<String, ToolExecutionComponent>()
    private val toolOrder = mutableListOf<ToolExecutionComponent>()
    private var cachedInspectorTools: List<InspectorToolEntry> = emptyList()
    private var inspectorToolsDirty: Boolean = true
    private var activeAssistant: AssistantMessageComponent? = null

    private var showThinking: Boolean = options.showThinking
    private var expandTools: Boolean = options.expandTools
    private var inspectorVisible: Boolean = options.showInspector
    private var inputFeedbackMode: EditorInputFeedbackMode = options.inputFeedback
        ?: resolveEffectiveInputFeedbackMode(
            configured = session.settingsManager.getInputFeedback(),
            isTty = terminal.isTty,
        )
    private var activeOverlay: OverlayHandle? = null
    private var activeOverlayComponent: Component? = null
    private var activeModelSelectorModal: ModelSelectorModal? = null
    private var activeCapabilitiesModal: CapabilitiesModal? = null
    @Volatile
    private var cliModelsDiscoveryJob: Job? = null
    @Volatile
    private var cliModelsDiscoveredOnce: Boolean = false
    private var inspectorDrawerOpen: Boolean = false
    private var activePromptJob: Job? = null
    private var activeBashJob: Job? = null
    private var activeTreeJob: Job? = null
    private var activeLoginJob: Job? = null
    private var activeLoopAiDraftJob: Job? = null
    private var activeMcpJob: Job? = null
    @Volatile
    private var mcpConnecting: Boolean = false
    private var activeUiDialogCancel: (() -> Unit)? = null
    private var activeOverlayDismiss: (() -> Unit)? = null
    private val uiDialogMutex: Mutex = Mutex()
    private var previousSessionUiContext: ExtensionUiContext? = null
    private var installedSessionUiContext: ExtensionUiContext? = null
    private var pendingRenderedUserMessages: Int = 0
    private var pendingCtrlCConfirm: Boolean = false
    private var ctrlCExpiryJob: Job? = null
    private var ctrlCSeq: Long = 0L
    private var toastSeq: Long = 0L
    @Volatile
    private var externalEditorRunning: Boolean = false
    private var unsubSession: (() -> Unit)? = null
    private var lastEditorBashMode: Boolean = false
    private var lastEditorThinking: ThinkingLevel = session.thinkingLevel
    private val exitSignal = CompletableDeferred<Int>()
    private var keybindings: KeybindingsManager = KeybindingsLoader.load(session.agentDir, session.fs)

    // Short-TTL workspace file index for recursive `@file` autocomplete (offloaded to IO, single-flight & cycle-safe)
    private val fileCandidatesLock = createPikLock()
    private var cachedFileCandidates: List<String> = emptyList()
    @Volatile
    private var cachedFileCandidatesAtMs: Long = 0L
    private var fileCandidatesRefreshing: Boolean = false

    // Short-TTL `/theme` autocomplete cache (offloaded to IO so typing `/theme ` never blocks Dispatchers.Default)
    private val themeNamesLock = createPikLock()
    private var cachedThemeNames: List<String> = PikThemePalettes.BUILT_IN.keys.toList()
    @Volatile
    private var cachedThemeNamesAtMs: Long = 0L
    private var themeNamesRefreshing: Boolean = false

    // Live activity spinner + elapsed timer state (supports parallel tool execution cleanly)
    private data class ActiveToolRun(
        val component: ToolExecutionComponent,
        val startedAtMs: Long,
    )

    private var activityLabel: String? = null
    private var activityIsWarning: Boolean = false
    private var activityStartedAtMs: Long = 0L
    private val activeTools = LinkedHashMap<String, ActiveToolRun>()
    private var activityBash: BashExecutionComponent? = null
    private var spinnerFrameIdx: Int = 2 // deterministic '⠹' for VirtualTerminal / non-TTY
    private var spinnerJob: Job? = null

    // Transient toast state (prevents toggle spam from polluting permanent chat transcript)
    private var activeToast: String? = null
    private var toastJob: Job? = null

    // Pending multimodal attachments referenced by atomic `[image #N ...]` / `[file #N ...]` editor markers
    private sealed interface PendingAttachment {
        val id: Int
        val marker: String
        val displayName: String

        data class Image(
            override val id: Int,
            override val marker: String,
            override val displayName: String,
            val imageContent: ImageContent,
            val width: Int?,
            val height: Int?,
            val byteSize: Int,
        ) : PendingAttachment

        data class TextFile(
            override val id: Int,
            override val marker: String,
            override val displayName: String,
            val absPath: String,
            val content: String,
            val byteSize: Int,
            val lineCount: Int,
        ) : PendingAttachment
    }

    private val pendingAttachments = LinkedHashMap<Int, PendingAttachment>()
    private var nextAttachmentId: Int = 0
    private var activePasteJob: Job? = null

    // Fullscreen mouse drag, scrollbar drag & multi-click (double-click word, triple-click line) selection state
    private var scrollbarDragActive: Boolean = false
    private var mouseDragActive: Boolean = false
    private var mouseDragMoved: Boolean = false
    private var mouseDragStartRow: Int = 0
    private var mouseDragStartCol: Int = 0
    private var mouseDragMinCol: Int = 0
    private var mouseDragMaxCol: Int = Int.MAX_VALUE
    private var lastMouseClickMs: Long = 0L
    private var lastMouseClickRow: Int = -1
    private var lastMouseClickCol: Int = -1
    private var mouseClickCount: Int = 0
    private var mouseMultiClickActive: Boolean = false

    // Persistent keyed extension widgets & status entries registered via ExtensionUiContext
    private val extensionWidgets = LinkedHashMap<String, List<String>>()
    private var extensionWidgetsSnap: List<ExtensionWidgetSnapshot> = emptyList()
    private val extensionStatuses = LinkedHashMap<String, String>()
    private var extensionStatusesSnap: List<ExtensionStatusSnapshot> = emptyList()
    private var extensionStatusBarText: String? = null

    public val loopController: LoopTuiController = LoopTuiController(
        hostSession = session,
        scope = scope,
        uiContextProvider = { session.uiContext },
        onNotice = { msg, isWarn, isErr ->
            tui.withRenderLock {
                val style: (String) -> String = when {
                    isErr -> InteractiveTheme::error
                    isWarn -> InteractiveTheme::warning
                    else -> InteractiveTheme::muted
                }
                addNotice(msg, style)
                renderEventLocked()
            }
        },
        onToast = { msg ->
            tui.withRenderLock {
                showToast(msg, InteractiveTheme::accent)
                renderEventLocked()
            }
        },
        onStepComponentAdded = { _, _, _, _, _, _ ->
            tui.withRenderLock {
                welcomeBanner.setVisible(false)
                renderEventLocked()
            }
        },
        onRenderRequested = {
            tui.withRenderLock {
                renderEventLocked()
            }
        },
    )

    private val headerComponent: HeaderComponent = HeaderComponent(
        session = session,
        isSplitActive = { isSplitActive(terminal.columns) },
        toolCountProvider = { toolOrder.size },
        scrollInfoProvider = { scrollStatus() },
        sessionProvider = { loopController.activeSessionForChrome() },
        mcpConnectingProvider = { mcpConnecting },
        spinnerGlyphProvider = { currentSpinnerGlyph() },
    )

    private val welcomeBanner = WelcomeBannerComponent(
        session = session,
        isSplitActive = { isSplitActive(terminal.columns) },
        sessionProvider = { loopController.activeSessionForChrome() },
    )

    private val extensionWidgetsHud = ExtensionWidgetsHudComponent(
        widgetsProvider = { extensionWidgetsSnap },
    )

    private val inspectorPanel = InspectorPanelComponent(
        session = session,
        showThinkingProvider = { showThinking },
        expandToolsProvider = { expandTools },
        recentToolsProvider = { snapshotInspectorTools() },
        extensionWidgetsProvider = { extensionWidgetsSnap },
        extensionStatusesProvider = { extensionStatusesSnap },
        sessionProvider = { loopController.activeSessionForChrome() },
        loopSnapshotProvider = { loopController.currentSnapshot() },
        focusedLoopTrackProvider = { loopController.focusedTrack() },
        loopDebugEnabledProvider = { session.settingsManager.getLoopDebugSessionParams() },
    )

    public val editor: Editor = Editor(
        tui = tui,
        theme = currentEditorTheme(isBash = false),
        keybindings = keybindings,
        scope = scope,
        placeholder = S.editorPlaceholder,
        onSubmit = { text -> handleEditorSubmit(text) },
        onFirstLineChange = { firstLine -> updateEditorAppearance(firstLine) },
        onExternalEditor = { launchExternalEditor() },
        onBracketedPaste = { rawPasted -> handleBracketedPasteInterception(rawPasted) },
        inputFeedbackMode = inputFeedbackMode,
        feedbackClockMs = options.nowMs,
    )

    public fun isMonolithActive(width: Int = terminal.columns): Boolean =
        tui.mode == TuiMode.FULLSCREEN && InteractiveTheme.current.style == PikTuiStyle.MONOLITH && width >= SPLIT_MIN_WIDTH

    public fun isSplitActive(width: Int = terminal.columns): Boolean =
        tui.mode == TuiMode.FULLSCREEN &&
            InteractiveTheme.current.style != PikTuiStyle.MONOLITH &&
            inspectorVisible &&
            width >= SPLIT_MIN_WIDTH

    public fun isInspectorVisible(): Boolean =
        if (InteractiveTheme.current.style == PikTuiStyle.MONOLITH) inspectorDrawerOpen else inspectorVisible

    private fun isBusyUi(): Boolean =
        session.isBusy || activeBashJob?.isActive == true || activeTreeJob?.isActive == true || activeLoginJob?.isActive == true

    private fun renderComposerExternalFooter(width: Int): String? {
        if (InteractiveTheme.current.style == PikTuiStyle.CLASSIC_BOXED) return null
        val split = isSplitActive(width)
        val monolith = isMonolithActive(width)
        if (!split && !monolith) return null
        val pal = InteractiveTheme.current
        val isBusy = activityLabel != null
        val toast = activeToast?.takeIf { it.isNotBlank() && !isBusy }
        val ext = extensionStatusBarText?.takeIf { it.isNotBlank() && !isBusy }
        val isBash = editor.firstLine().trimStart().startsWith("!")

        if (monolith) {
            val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
            val pulsePart = "  " + formatHeaderCapabilityPulse(
                activeSession = loopController.activeSessionForChrome(),
                mcpConnecting = mcpConnecting,
                spinnerGlyph = currentSpinnerGlyph(),
            )
            val left = when {
                toast != null -> "  $toast"
                ext != null -> "  " + InteractiveTheme.secondary(ext)
                isBash -> "  " + InteractiveTheme.warning("shell mode") + InteractiveTheme.muted(" · Enter run")
                else -> pulsePart
            }
            val rightBudget = (colW - visibleWidth(left) - 4).coerceAtLeast(14)
            val right = formatBottomKeyHints(
                maxWidth = rightBudget,
                includeInspector = true,
                isGrisPalette = pal.isGrisPalette,
                isBusy = isBusy,
            ) + "  "
            val row = InteractiveTheme.fillCanvas(spreadLeftRight(left, right, colW), colW)
            return InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
        }

        val left = when {
            toast != null -> "   $toast"
            ext != null -> "   " + InteractiveTheme.secondary(ext)
            isBash -> "   " + InteractiveTheme.warning(S.shellModeLabel) + InteractiveTheme.muted(S.shellModeRunHint)
            else -> ""
        }
        val rightBudget = (width - visibleWidth(left) - 6).coerceAtLeast(14)
        val right = formatBottomKeyHints(
            maxWidth = rightBudget,
            includeInspector = true,
            isGrisPalette = pal.isGrisPalette,
            isBusy = isBusy,
        ) + "   "
        return InteractiveTheme.fillCanvas(spreadLeftRight(left, right, width), width)
    }

    private fun currentEditorTheme(isBash: Boolean, mode: TuiMode = tui.mode): dev.pik.tui.components.EditorTheme =
        InteractiveTheme.editorTheme(
            level = session.thinkingLevel,
            isBashMode = isBash,
            autocompleteAbove = mode == TuiMode.FULLSCREEN,
            externalFooterRenderer = ::renderComposerExternalFooter,
        )

    private fun scrollStatus(): Pair<Boolean, Int> {
        val sv = scrollView ?: return true to 0
        return sv.isFollowingEnd() to sv.getLinesBelowViewport()
    }

    private fun idleComposerRightHint(width: Int = terminal.columns): String =
        if (InteractiveTheme.current.style == PikTuiStyle.CLASSIC_BOXED) {
            formatBottomKeyHints(
                maxWidth = (width - 8).coerceAtLeast(14),
                includeInspector = isSplitActive(width),
                isGrisPalette = false,
            )
        } else {
            ""
        }

    private fun activeComposerRightHint(): String =
        if (InteractiveTheme.current.style != PikTuiStyle.CLASSIC_BOXED &&
            (isSplitActive(terminal.columns) || isMonolithActive(terminal.columns))
        ) {
            ""
        } else {
            InteractiveTheme.muted(S.escAbortHint)
        }

    init {
        val initialLanguage = options.language ?: session.settingsManager.getLanguage()
        PikI18n.applySetting(initialLanguage, systemLocaleProvider = options.systemLocaleProvider)
        editor.placeholder = S.editorPlaceholder

        val initialThemeName = options.theme ?: session.settingsManager.getTheme()
        if (!initialThemeName.isNullOrBlank()) {
            InteractiveTheme.applyThemeByName(initialThemeName, session.agentDir, session.fs)
            editor.theme = currentEditorTheme(isBash = false)
        }

        headerContainer.addChild(headerComponent)
        footerContainer.addChild(
            FooterComponent(
                session = session,
                showThinkingProvider = { showThinking },
                expandToolsProvider = { expandTools },
                toastProvider = { activeToast },
                scrollInfoProvider = { scrollStatus() },
                extensionStatusTextProvider = { extensionStatusBarText },
                sessionProvider = { loopController.activeSessionForChrome() },
                loopHudProvider = { loopController.compactHudLine() },
            ),
        )
        editor.setAutocompleteProvider(createAutocompleteProvider())
        editor.idleStatusLeftProvider = { w ->
            if (InteractiveTheme.current.style == PikTuiStyle.CLASSIC_BOXED && isSplitActive(w)) {
                activeToast?.takeIf { it.isNotBlank() } ?: extensionStatusBarText?.let { InteractiveTheme.secondary(it) }
            } else {
                null
            }
        }
        editor.idleStatusRightProvider = { w ->
            if (InteractiveTheme.current.style == PikTuiStyle.CLASSIC_BOXED) {
                idleComposerRightHint(w).takeIf { it.isNotBlank() }
            } else {
                null
            }
        }
        editor.setEmbeddedStatus(null)

        attachLayoutForMode(options.tuiMode)

        restoreTranscriptFromSession()
        if (session.projectTrustBlockedMcp) {
            addNotice(
                S.noticeUntrustedMcp(".pik/mcp.json"),
                InteractiveTheme::warning,
            )
        }
        for (warn in session.settingsLoadWarnings) {
            addNotice(warn, InteractiveTheme::warning)
        }
        session.modelFallbackMessage?.let { msg ->
            addNotice(msg, InteractiveTheme::warning)
        }

        tui.setFocus(editor)
        installGlobalKeyHandlers()
    }

    private fun attachLayoutForMode(mode: TuiMode) {
        tui.clear()
        chatContainer.clear()
        scrollHistory?.clear()
        if (mode == TuiMode.FULLSCREEN) {
            val history = ScrollHistory { uiRenderVersion() }
            for (comp in transcriptComponents) {
                history.addChild(comp)
            }
            scrollHistory = history
            val doc = Container().apply {
                addChild(welcomeBanner)
                addChild(history)
                addChild(loopController.activeViewportComponent)
            }
            val scroll = ScrollView(
                child = doc,
                follow = ScrollFollow.END,
                showScrollbar = true,
                scrollbarTrackStyle = { cell ->
                    val styled = InteractiveTheme.borderSubtle(cell)
                    val bg = InteractiveTheme.current.bgCanvas
                    if (bg.isEmpty()) styled else InteractiveTheme.applyBg(styled, bg)
                },
                scrollbarThumbStyle = { cell ->
                    val styled = if (scrollView?.isFollowingEnd() == false) {
                        InteractiveTheme.accent(cell)
                    } else {
                        InteractiveTheme.secondary(cell)
                    }
                    val bg = InteractiveTheme.current.bgCanvas
                    if (bg.isEmpty()) styled else InteractiveTheme.applyBg(styled, bg)
                },
                emptyRowStyle = InteractiveTheme::canvasBlank,
            )
            scrollView = scroll
            val leftPane = VStack().apply {
                add(headerContainer, grow = 0.0, shrink = 0.0)
                add(loopController.laneBarComponent, grow = 0.0, shrink = 0.0)
                add(scroll, basis = 0, grow = 1.0, minSize = 3)
            }
            val workspaceRow = HStack(gap = 0).apply {
                add(leftPane, basis = 0, grow = 1.0, minSize = 40)
                add(
                    inspectorPanel,
                    basis = 32,
                    grow = 0.0,
                    shrink = 0.0,
                    minSize = 28,
                    maxSize = 36,
                    visible = { w, _ -> isSplitActive(w) },
                )
            }
            val dock = VStack().apply {
                add(
                    extensionWidgetsHud,
                    shrink = 0.0,
                    visible = { w, _ -> !isSplitActive(w) && extensionWidgetsSnap.isNotEmpty() },
                )
                add(editor)
                add(
                    footerContainer,
                    shrink = 0.0,
                    // Zero-jump split / monolith mode: composer external footer owns status/hints.
                    visible = { w, _ -> !isSplitActive(w) && !isMonolithActive(w) },
                )
            }
            val root = VStack().apply {
                add(workspaceRow, basis = 0, grow = 1.0, minSize = 4)
                add(dock, grow = 0.0, shrink = 1.0)
            }
            tui.setLayoutRoot(root)
        } else {
            scrollHistory = null
            scrollView = null
            tui.setLayoutRoot(null)
            for (comp in transcriptComponents) {
                chatContainer.addChild(comp)
            }
            tui.addChild(headerContainer)
            tui.addChild(loopController.laneBarComponent)
            tui.addChild(welcomeBanner)
            tui.addChild(chatContainer)
            tui.addChild(loopController.activeViewportComponent)
            tui.addChild(Spacer(1))
            tui.addChild(extensionWidgetsHud)
            tui.addChild(editor)
            tui.addChild(footerContainer)
        }
    }

    /**
     * Switches live between [TuiMode.FULLSCREEN] and [TuiMode.REGULAR] (inline scrollback),
     * preserving all existing transcript items and optionally persisting to `settings.json`.
     */
    public fun setTuiMode(nextMode: TuiMode, persist: Boolean = true) {
        if (persist) {
            session.settingsManager.setTuiMode(if (nextMode == TuiMode.FULLSCREEN) "fullscreen" else "regular")
            scheduleSettingsSave()
        }
        tui.withRenderLock {
            if (tui.mode == nextMode) {
                tui.renderNow(force = true)
                return@withRenderLock
            }
            editor.theme = currentEditorTheme(isBash = lastEditorBashMode, mode = nextMode)
            editor.invalidate()
            attachLayoutForMode(nextMode)
            tui.setMode(nextMode)
        }
    }

    private fun snapshotInspectorTools(): List<InspectorToolEntry> {
        if (toolOrder.isEmpty()) {
            cachedInspectorTools = emptyList()
            inspectorToolsDirty = false
            return emptyList()
        }
        if (!inspectorToolsDirty && activeTools.isEmpty()) {
            return cachedInspectorTools
        }
        val glyph = currentSpinnerGlyph()
        val start = (toolOrder.size - 5).coerceAtLeast(0)
        val out = ArrayList<InspectorToolEntry>(toolOrder.size - start)
        for (i in start until toolOrder.size) {
            val comp = toolOrder[i]
            val run = activeTools[comp.toolCallId]
            val elapsed = if (run != null && comp.state == ToolBoxState.PENDING) formatElapsedSince(run.startedAtMs) else null
            out.add(
                InspectorToolEntry(
                    toolName = comp.toolName,
                    target = comp.targetSummary,
                    state = comp.state,
                    spinnerGlyph = glyph,
                    elapsedText = elapsed,
                ),
            )
        }
        cachedInspectorTools = out
        if (activeTools.isEmpty()) inspectorToolsDirty = false
        return out
    }

    private fun addChat(component: Component) {
        welcomeBanner.setVisible(false)
        transcriptComponents += component
        val hist = scrollHistory
        if (hist != null) hist.addChild(component) else chatContainer.addChild(component)
    }

    private fun removeTrailingFailedAssistantLocked() {
        val last = transcriptComponents.lastOrNull() as? AssistantMessageComponent ?: return
        if (!last.isErrorStop()) return
        transcriptComponents.removeAt(transcriptComponents.lastIndex)
        assistantComponents.remove(last)
        if (activeAssistant === last) activeAssistant = null
        val hist = scrollHistory
        if (hist != null) {
            hist.removeLast()
        } else {
            chatContainer.removeChild(last)
        }
    }

    private fun clearTranscript() {
        transcriptComponents.clear()
        scrollHistory?.clear()
        chatContainer.clear()
        assistantComponents.clear()
        toolComponents.clear()
        toolOrder.clear()
        activeTools.clear()
        cachedInspectorTools = emptyList()
        inspectorToolsDirty = true
        activeAssistant = null
        pendingRenderedUserMessages = 0
        welcomeBanner.setVisible(true)
        scrollView?.scrollToEnd()
    }

    private fun rebuildTranscriptFromSession() {
        clearTranscript()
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
                            addChat(UserMessageComponent(text, imageCount = imageCount))
                        }
                    }
                    is AssistantMessage -> {
                        val comp = AssistantMessageComponent(llm, showThinking = showThinking)
                        assistantComponents += comp
                        addChat(comp)
                        for (tc in llm.toolCalls()) {
                            val toolComp = ToolExecutionComponent(tc.id, tc.name, tc.arguments, expanded = expandTools)
                            toolComponents[tc.id] = toolComp
                            toolOrder += toolComp
                            inspectorToolsDirty = true
                            addChat(toolComp)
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
                            toolOrder += it
                            inspectorToolsDirty = true
                            addChat(it)
                        }
                        toolComp.complete(
                            AgentToolResult(content = llm.content, details = llm.details),
                            isError = llm.isError,
                        )
                        inspectorToolsDirty = true
                    }
                    else -> Unit
                }
                is AgentMessage.Custom -> when (msg.role) {
                    "bashExecution" -> {
                        val parsed = runCatching {
                            PikAiJson.decodeFromJsonElement(BashExecutionMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val comp = BashExecutionComponent(parsed.command, excludedFromContext = parsed.excludeFromContext)
                        comp.setResult(
                            ProcessResult(
                                output = parsed.output,
                                exitCode = parsed.exitCode,
                                cancelled = parsed.cancelled,
                            ),
                        )
                        addChat(comp)
                    }
                    "compactionSummary" -> {
                        val parsed = runCatching {
                            PikAiJson.decodeFromJsonElement(CompactionSummaryMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val preview = parsed.summary.trim().lineSequence().firstOrNull().orEmpty()
                        addNotice("Compacted summary (${parsed.tokensBefore} tokens before): $preview")
                    }
                    "branchSummary" -> {
                        val parsed = runCatching {
                            PikAiJson.decodeFromJsonElement(BranchSummaryMessage.serializer(), msg.payload)
                        }.getOrNull() ?: continue
                        val preview = parsed.summary.trim().lineSequence().firstOrNull().orEmpty()
                        addNotice("Branch summary: $preview")
                    }
                    "custom" -> {
                        val parsed = runCatching {
                            PikAiJson.decodeFromJsonElement(CustomAppMessage.serializer(), msg.payload)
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

    private fun currentSpinnerGlyph(): String =
        BRAILLE_SPINNER_FRAMES[spinnerFrameIdx % BRAILLE_SPINNER_FRAMES.size]

    private fun formatElapsedSince(startedAtMs: Long): String? {
        if (startedAtMs <= 0L) return null
        if (terminal is VirtualTerminal) return null
        val elapsedMs = (currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        if (elapsedMs < 200L) return null
        val tenths = (elapsedMs / 100L)
        return "${tenths / 10}.${tenths % 10}s"
    }

    private fun formatElapsedIfRunning(): String? = formatElapsedSince(activityStartedAtMs)

    private fun refreshActivityDisplayLocked() {
        val label = activityLabel
        if (label == null) {
            if (!pendingCtrlCConfirm) {
                editor.setEmbeddedStatus(null)
            }
            return
        }
        val glyph = currentSpinnerGlyph()
        val elapsed = formatElapsedIfRunning()
        val styledGlyph = if (activityIsWarning) InteractiveTheme.warning(glyph) else InteractiveTheme.accent(glyph)
        val elapsedPart = elapsed?.let { InteractiveTheme.muted(" · $it") }.orEmpty()
        val queuedCount = session.pendingMessageCount
        val queuePart = if (queuedCount > 0) InteractiveTheme.accent(" · ${S.inspectorQueued(queuedCount)}") else ""
        if (!pendingCtrlCConfirm) {
            val rightSlot = if (isSplitActive(terminal.columns) && !activeToast.isNullOrBlank()) {
                activeToast
            } else {
                activeComposerRightHint()
            }
            editor.setEmbeddedStatus(
                "$styledGlyph ${InteractiveTheme.primary(label)}$elapsedPart$queuePart",
                rightSlot,
            )
        }
        for (run in activeTools.values) {
            val toolElapsed = formatElapsedSince(run.startedAtMs)
            updateChat(run.component) { setSpinner(glyph, toolElapsed) }
        }
        activityBash?.let { bash ->
            updateChat(bash) { setSpinner(glyph, elapsed) }
        }
        if (mcpConnecting) {
            headerComponent.invalidate()
        }
    }

    private fun startActivityLocked(
        label: String,
        isWarning: Boolean = false,
        bash: BashExecutionComponent? = null,
    ) {
        activityLabel = label
        activityIsWarning = isWarning
        if (bash != null) {
            activityBash = bash
        }
        if (activityStartedAtMs == 0L) {
            activityStartedAtMs = currentTimeMillis()
        }
        refreshActivityDisplayLocked()

        // Animate spinner only on real interactive TTY (never spawn background ticker in VirtualTerminal tests)
        if (terminal.isTty && terminal !is VirtualTerminal && spinnerJob?.isActive != true) {
            spinnerJob = scope.launch {
                while (isActive) {
                    delay(100L)
                    val stillActive = tui.withRenderLock {
                        if (activityLabel == null) {
                            false
                        } else {
                            spinnerFrameIdx = (spinnerFrameIdx + 1) % BRAILLE_SPINNER_FRAMES.size
                            refreshActivityDisplayLocked()
                            tui.requestRender()
                            true
                        }
                    }
                    if (!stillActive) break
                }
            }
        }
    }

    private fun stopActivityLocked() {
        activityLabel = null
        activityIsWarning = false
        activityStartedAtMs = 0L
        activeTools.clear()
        activityBash = null
        spinnerJob?.cancel()
        spinnerJob = null
        if (!pendingCtrlCConfirm) {
            editor.setEmbeddedStatus(null)
        }
    }

    private fun showToast(message: String, style: (String) -> String = InteractiveTheme::secondary) {
        val formatted = style(message)
        activeToast = formatted
        val mySeq = ++toastSeq
        if (activityLabel != null && !pendingCtrlCConfirm) {
            refreshActivityDisplayLocked()
        } else {
            editor.invalidate()
        }
        toastJob?.cancel()
        if (terminal.isTty && terminal !is VirtualTerminal) {
            toastJob = scope.launch {
                delay(2_600L)
                tui.withRenderLock {
                    if (toastSeq == mySeq && activeToast == formatted) {
                        activeToast = null
                        if (activityLabel != null && !pendingCtrlCConfirm) {
                            refreshActivityDisplayLocked()
                        } else {
                            editor.invalidate()
                        }
                        tui.requestRender()
                    }
                }
            }
        }
    }

    private fun armCtrlCConfirm(banner: String) {
        pendingCtrlCConfirm = true
        val mySeq = ++ctrlCSeq
        editor.setEmbeddedStatus(banner, idleComposerRightHint())
        ctrlCExpiryJob?.cancel()
        if (terminal.isTty && terminal !is VirtualTerminal) {
            ctrlCExpiryJob = scope.launch {
                delay(2_500L)
                tui.withRenderLock {
                    if (ctrlCSeq == mySeq && pendingCtrlCConfirm) {
                        pendingCtrlCConfirm = false
                        if (activityLabel == null) {
                            editor.setEmbeddedStatus(null)
                        } else {
                            refreshActivityDisplayLocked()
                        }
                        tui.requestRender()
                    }
                }
            }
        }
    }

    private fun clearCtrlCConfirm() {
        if (!pendingCtrlCConfirm) return
        pendingCtrlCConfirm = false
        ctrlCSeq++
        ctrlCExpiryJob?.cancel()
        ctrlCExpiryJob = null
        if (activityLabel == null) {
            editor.setEmbeddedStatus(null)
        } else {
            refreshActivityDisplayLocked()
        }
    }

    /**
     * Starts the interactive TUI loop and suspends until the user exits (`/quit`, `Ctrl+D`, double `Ctrl+C`).
     */
    public suspend fun run(): Int {
        unsubSession = session.subscribe { ev -> handleSessionEvent(ev) }
        val interactiveUi = InteractiveExtensionUiContext()
        previousSessionUiContext = session.uiContext
        installedSessionUiContext = interactiveUi
        session.uiContext = interactiveUi
        tui.start()

        val mcpConnectJob: Job? = if (options.connectMcpOnStart && session.mcpManager != null) {
            tui.withRenderLock {
                mcpConnecting = true
                headerComponent.invalidate()
                startActivityLocked(S.activityConnectingMcp)
                renderEventLocked()
            }
            scope.launch {
                val snaps = runCatching { session.connectMcpServers() }.getOrDefault(emptyList())
                tui.withRenderLock {
                    mcpConnecting = false
                    headerComponent.invalidate()
                    inspectorPanel.invalidate()
                    footerContainer.invalidate()
                    if (snaps.isNotEmpty()) {
                        editor.setAutocompleteProvider(createAutocompleteProvider())
                    }
                    activeCapabilitiesModal?.refresh()
                    if (!isBusyUi()) stopActivityLocked()
                    renderEventLocked()
                }
            }.also { activeMcpJob = it }
        } else {
            null
        }

        // Background non-blocking CLI model discovery & warm process pre-warm (populates /model and
        // eliminates first-turn local cold-start handshake without stalling TUI startup).
        if (options.discoverCliModelsOnStart && session.cliBackendRegistry != null) {
            val activeIsCli = session.model.isCliBackend
            val activeHasOnlyDefaultFallback = activeIsCli &&
                session.modelRegistry.getAll(session.model.provider).let { it.size == 1 && it[0].id.equals("default", ignoreCase = true) }
            if (activeHasOnlyDefaultFallback) {
                // Active CLI backend cache is cold: pre-warm first so discovery borrows the warm
                // pooled connection instead of spawning two competing subprocesses on startup.
                launchCliModelDiscovery(forceRefresh = false, prewarmActiveFirst = true)
            } else {
                launchCliModelDiscovery(forceRefresh = false)
                if (activeIsCli) {
                    scope.launch {
                        try {
                            session.prewarmActiveCliBackend()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Best-effort warm-up
                        }
                    }
                }
            }
        }

        if (!options.initialResumeLoopId.isNullOrBlank()) {
            mcpConnectJob?.join()
            loopController.resumeRun(options.initialResumeLoopId)
        } else if (!options.initialLoopSpec.isNullOrBlank()) {
            mcpConnectJob?.join()
            loopController.startFromSpec(
                spec = options.initialLoopSpec,
                goal = options.initialPrompt.orEmpty(),
            )
        } else if (!options.initialPrompt.isNullOrBlank() || options.initialImages.isNotEmpty()) {
            mcpConnectJob?.join()
            tui.withRenderLock {
                handleEditorSubmit(options.initialPrompt.orEmpty(), options.initialImages)
            }
        }

        return try {
            exitSignal.await()
        } finally {
            withContext(NonCancellable) {
                loopController.shutdownAndAwait()
                settingsPersister.flushAndClose()
            }
            shutdown()
        }
    }

    public fun requestExit(code: Int = 0) {
        exitSignal.complete(code)
    }

    private fun shutdown() {
        isShutdown = true
        settingsPersister.flushSync()
        editor.resetInputFeedback()
        loopController.shutdown()
        spinnerJob?.cancel()
        spinnerJob = null
        toastJob?.cancel()
        toastJob = null
        ctrlCExpiryJob?.cancel()
        ctrlCExpiryJob = null
        activeBashJob?.cancel()
        activeTreeJob?.cancel()
        activePromptJob?.cancel()
        activePasteJob?.cancel()
        activePasteJob = null
        activeLoginJob?.cancel()
        activeLoginJob = null
        activeMcpJob?.cancel()
        activeMcpJob = null
        mcpConnecting = false
        cliModelsDiscoveryJob?.cancel()
        cliModelsDiscoveryJob = null
        activeModelSelectorModal = null
        activeCapabilitiesModal = null
        activeOverlayComponent = null
        activeUiDialogCancel?.invoke()
        activeUiDialogCancel = null
        val installedUi = installedSessionUiContext
        installedSessionUiContext = null
        if (installedUi != null && session.uiContext === installedUi) {
            previousSessionUiContext?.let { session.uiContext = it }
        }
        previousSessionUiContext = null
        unsubSession?.invoke()
        unsubSession = null
        tui.stop()
        modeJob.cancel()
    }

    private inner class InteractiveExtensionUiContext : ExtensionUiContext {
        override val hasUi: Boolean = true

        override suspend fun confirm(title: String, message: String, timeoutMs: Long?): Boolean =
            uiDialogMutex.withLock {
                val result = CompletableDeferred<Boolean>()
                var handle: OverlayHandle? = null
                tui.withRenderLock {
                    val modal = ConfirmModal(
                        message = message,
                        maxHeightProvider = { (terminal.rows - 4).coerceAtLeast(5) },
                        onResult = { confirmed -> result.complete(confirmed) },
                    )
                    showModalComponent(title, modal, widthPercent = 64, maxWidth = 72)
                    handle = activeOverlay
                    val dismiss: () -> Unit = { result.complete(false) }
                    activeUiDialogCancel = dismiss
                    activeOverlayDismiss = dismiss
                }
                try {
                    val res = if (timeoutMs != null && timeoutMs > 0L) {
                        withTimeoutOrNull(timeoutMs) { result.await() } ?: false
                    } else {
                        result.await()
                    }
                    res
                } finally {
                    tui.withRenderLock {
                        activeUiDialogCancel = null
                        if (handle != null && activeOverlay === handle) {
                            closeOverlay()
                            renderEventLocked()
                        }
                    }
                }
            }

        override suspend fun select(title: String, options: List<String>, timeoutMs: Long?): String? =
            uiDialogMutex.withLock {
                if (options.isEmpty()) return@withLock null
                val result = CompletableDeferred<String?>()
                var handle: OverlayHandle? = null
                tui.withRenderLock {
                    val modal = FilterableSelectModal(
                        items = options.map { SelectItem(value = it, label = it) },
                        maxVisible = 10,
                        keybindings = keybindings,
                        placeholder = "Filter options...",
                        onSelect = { item -> result.complete(item.value) },
                        onCancel = { result.complete(null) },
                        maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
                    )
                    showModalComponent(title, modal)
                    handle = activeOverlay
                    val dismiss: () -> Unit = { result.complete(null) }
                    activeUiDialogCancel = dismiss
                    activeOverlayDismiss = dismiss
                }
                try {
                    if (timeoutMs != null && timeoutMs > 0L) {
                        withTimeoutOrNull(timeoutMs) { result.await() }
                    } else {
                        result.await()
                    }
                } finally {
                    tui.withRenderLock {
                        activeUiDialogCancel = null
                        if (handle != null && activeOverlay === handle) {
                            closeOverlay()
                            renderEventLocked()
                        }
                    }
                }
            }

        override suspend fun input(title: String, placeholder: String?, timeoutMs: Long?): String? =
            uiDialogMutex.withLock {
                val result = CompletableDeferred<String?>()
                var handle: OverlayHandle? = null
                tui.withRenderLock {
                    val modal = TextInputModal(
                        prompt = title,
                        placeholder = placeholder.orEmpty(),
                        keybindings = keybindings,
                        onSubmit = { value -> result.complete(value) },
                        onCancel = { result.complete(null) },
                    )
                    showModalComponent(title, modal, widthPercent = 70, maxWidth = 78)
                    handle = activeOverlay
                    val dismiss: () -> Unit = { result.complete(null) }
                    activeUiDialogCancel = dismiss
                    activeOverlayDismiss = dismiss
                }
                try {
                    if (timeoutMs != null && timeoutMs > 0L) {
                        withTimeoutOrNull(timeoutMs) { result.await() }
                    } else {
                        result.await()
                    }
                } finally {
                    tui.withRenderLock {
                        activeUiDialogCancel = null
                        if (handle != null && activeOverlay === handle) {
                            closeOverlay()
                            renderEventLocked()
                        }
                    }
                }
            }

        override suspend fun editor(title: String, prefill: String?): String? =
            uiDialogMutex.withLock {
                val result = CompletableDeferred<String?>()
                var handle: OverlayHandle? = null
                tui.withRenderLock {
                    val modal = MultilineEditorModal(
                        initialValue = prefill.orEmpty(),
                        maxVisibleRowsProvider = { (terminal.rows - 11).coerceIn(4, 16) },
                        keybindings = keybindings,
                        scope = scope,
                        onSubmit = { value -> result.complete(value) },
                        onCancel = { result.complete(null) },
                    )
                    showModalComponent(
                        title = title,
                        content = modal,
                        titleRightProvider = { InteractiveTheme.muted(S.multilineEditorTitleRight) },
                        widthPercent = 82,
                        maxWidth = 96,
                    )
                    handle = activeOverlay
                    val dismiss: () -> Unit = { result.complete(null) }
                    activeUiDialogCancel = dismiss
                    activeOverlayDismiss = dismiss
                }
                try {
                    result.await()
                } finally {
                    tui.withRenderLock {
                        activeUiDialogCancel = null
                        if (handle != null && activeOverlay === handle) {
                            closeOverlay()
                            renderEventLocked()
                        }
                    }
                }
            }

        override fun notify(message: String, level: ExtensionUiNotifyLevel) {
            tui.withRenderLock {
                val style = when (level) {
                    ExtensionUiNotifyLevel.INFO -> InteractiveTheme::accent
                    ExtensionUiNotifyLevel.WARNING -> InteractiveTheme::warning
                    ExtensionUiNotifyLevel.ERROR -> InteractiveTheme::error
                }
                showToast(message, style)
                renderEventLocked()
            }
        }

        override fun setStatus(key: String, text: String?) {
            val cleanKey = key.replace('\r', ' ').replace('\n', ' ').trim()
            if (cleanKey.isEmpty()) return
            tui.withRenderLock {
                val cleanText = text?.replace("\r\n", " ")?.replace('\r', ' ')?.replace('\n', ' ')?.trim()
                if (cleanText.isNullOrBlank()) {
                    extensionStatuses.remove(cleanKey)
                } else {
                    extensionStatuses[cleanKey] = cleanText
                }
                extensionStatusesSnap = extensionStatuses.entries.map { (k, v) -> ExtensionStatusSnapshot(k, v) }
                extensionStatusBarText = if (extensionStatusesSnap.isEmpty()) {
                    null
                } else {
                    extensionStatusesSnap.joinToString(" · ") { "${it.key}: ${it.text}" }
                }
                if (activityLabel == null) editor.invalidate()
                inspectorPanel.invalidate()
                renderEventLocked()
            }
        }

        override fun setWidget(key: String, lines: List<String>?) {
            val cleanKey = key.replace('\r', ' ').replace('\n', ' ').trim()
            if (cleanKey.isEmpty()) return
            tui.withRenderLock {
                val cleanedLines = lines
                    ?.flatMap { raw ->
                        if ('\n' in raw || '\r' in raw) raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
                        else listOf(raw)
                    }
                    ?.filter { it.isNotEmpty() }
                if (cleanedLines.isNullOrEmpty()) {
                    extensionWidgets.remove(cleanKey)
                } else {
                    extensionWidgets[cleanKey] = cleanedLines
                }
                extensionWidgetsSnap = extensionWidgets.entries.map { (k, v) -> ExtensionWidgetSnapshot(k, v) }
                extensionWidgetsHud.invalidate()
                inspectorPanel.invalidate()
                renderEventLocked()
            }
        }

        override fun setTitle(title: String) {
            runCatching { terminal.setTitle(title) }
        }

        override fun setEditorText(text: String) {
            tui.withRenderLock {
                editor.setText(text)
                updateEditorAppearance(editor.firstLine())
                renderEventLocked()
            }
        }
    }

    private fun launchExternalEditor() {
        if (externalEditorRunning) return
        if (isBusyUi()) {
            showToast("Cannot launch external editor while busy.", InteractiveTheme::warning)
            tui.renderNow()
            return
        }
        externalEditorRunning = true
        val current = editor.getExpandedText()
        scope.launch {
            try {
                tui.stop()
                var launchError: String? = null
                val edited = try {
                    options.externalEditor(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExternalEditorException) {
                    launchError = e.message ?: "External editor failed"
                    null
                } catch (e: Throwable) {
                    launchError = e.message ?: e::class.simpleName ?: "External editor failed"
                    null
                }
                if (!isActive) return@launch
                tui.start()
                tui.withRenderLock {
                    when {
                        edited != null -> editor.setText(edited.trimEnd('\r', '\n'))
                        launchError != null -> showToast(S.toastExternalEditorError(launchError), InteractiveTheme::error)
                        else -> showToast(S.toastExternalEditorCancelled)
                    }
                    tui.renderNow()
                }
            } finally {
                externalEditorRunning = false
            }
        }
    }

    private fun installGlobalKeyHandlers() {
        tui.addInputListener { data ->
            try {
                handleGlobalInputLocked(data)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                addNotice("UI error: ${e.message ?: e}", InteractiveTheme::error)
                tui.renderNow()
                InputListenerResult(consume = true)
            }
        }
    }

    private fun scrollToScrollbarRow(sv: ScrollView, sb: LayoutRect, screenRow: Int) {
        val maxTop = (sv.getContentHeight() - sv.getViewportHeight()).coerceAtLeast(0)
        if (maxTop == 0) return
        val span = (sb.height - 1).coerceAtLeast(1)
        val rel = (screenRow - sb.y).coerceIn(0, span)
        if (rel >= span) {
            sv.scrollToEnd()
        } else {
            val targetTop = ((rel.toLong() * maxTop + span / 2) / span).toInt().coerceIn(0, maxTop)
            sv.scrollTo(targetTop)
        }
    }

    private fun handleGlobalInputLocked(data: String): InputListenerResult? {
        // SGR / X10 mouse handling: smooth wheel scrolling in fullscreen, autocomplete, & modals;
        // scrollbar click/drag; modal click/outside-dismiss; and pane-aware fullscreen drag-select.
        parseMouseEvent(data)?.let { mouse ->
            val cols = terminal.columns.coerceAtLeast(10)
            val rows = terminal.rows.coerceAtLeast(4)
            val r = (mouse.row - 1).coerceIn(0, rows - 1)
            val c = (mouse.col - 1).coerceIn(0, cols - 1)
            val topOverlay = tui.getTopOverlayPlacement()

            when (mouse.kind) {
                MouseEventKind.WHEEL_UP, MouseEventKind.WHEEL_DOWN -> {
                    val up = mouse.kind == MouseEventKind.WHEEL_UP
                    if (topOverlay != null && !topOverlay.nonCapturing) {
                        val localR = r - topOverlay.rect.y
                        val localC = c - topOverlay.rect.x
                        if (!topOverlay.component.handleMouse(mouse, localR, localC)) {
                            tui.getFocusedComponent()?.handleInput(if (up) "\u001B[A" else "\u001B[B")
                        }
                        renderInteractiveLocked()
                    } else if (activeOverlay != null) {
                        tui.getFocusedComponent()?.handleInput(if (up) "\u001B[A" else "\u001B[B")
                        renderInteractiveLocked()
                    } else if (editor.isAutocompleteOpen()) {
                        if (editor.handleAutocompleteMouse(mouse)) {
                            renderInteractiveLocked()
                        }
                    } else if (!tui.isViewportInputCaptured()) {
                        val sv = scrollView
                        if (sv != null) {
                            mouseClickCount = 0
                            lastMouseClickMs = 0L
                            mouseMultiClickActive = false
                            scrollbarDragActive = false
                            if (tui.clearSelection()) {
                                mouseDragActive = false
                            }
                            sv.scrollBy(if (up) -MOUSE_WHEEL_LINES else MOUSE_WHEEL_LINES)
                            renderInteractiveLocked()
                        }
                    }
                }
                MouseEventKind.PRESS -> {
                    if (mouse.button == 0) {
                        if (topOverlay != null && !topOverlay.nonCapturing) {
                            scrollbarDragActive = false
                            mouseDragActive = false
                            if (topOverlay.rect.contains(c, r)) {
                                if (topOverlay.component.handleMouse(mouse, r - topOverlay.rect.y, c - topOverlay.rect.x)) {
                                    renderInteractiveLocked()
                                }
                            } else {
                                val prevOverlay = activeOverlay
                                topOverlay.component.handleInput("\u0003")
                                if (activeOverlay != null && activeOverlay === prevOverlay) {
                                    closeOverlay()
                                }
                                renderInteractiveLocked()
                            }
                        } else if (editor.isAutocompleteOpen()) {
                            val placement = tui.getComponentPlacement(editor)
                            val clicked = if (placement != null) {
                                r in placement.rect.y until (placement.rect.y + placement.rect.height) &&
                                    editor.handleAutocompleteClick(
                                        editorLocalRow = (r - placement.rect.y) + placement.lineOffset,
                                        screenCol = c - placement.rect.x,
                                    )
                            } else {
                                val footerRows = if (tui.mode == TuiMode.FULLSCREEN && !isSplitActive(cols) && !isMonolithActive(cols)) 1 else 0
                                val editorRows = editor.getLastRenderedLineCount()
                                val editorTopRow = (terminal.rows - footerRows - editorRows).coerceAtLeast(0)
                                editor.handleAutocompleteClick(r - editorTopRow, c)
                            }
                            if (!clicked) {
                                editor.closeAutocomplete()
                            }
                            renderInteractiveLocked()
                        } else if (tui.mode == TuiMode.FULLSCREEN && !tui.isViewportInputCaptured()) {
                            val pulseCols = headerComponent.lastPulseColRange
                            if (r == 0 && pulseCols != null && c in pulseCols) {
                                mouseClickCount = 0
                                lastMouseClickMs = 0L
                                mouseMultiClickActive = false
                                mouseDragActive = false
                                scrollbarDragActive = false
                                tui.clearSelection()
                                openCapabilitiesModal(CapabilitiesTab.OVERVIEW)
                                return InputListenerResult(consume = true)
                            }
                            val sv = scrollView
                            val sb = sv?.let { tui.getScrollbarRect(it) }
                            if (sv != null && sb != null && sb.contains(c, r)) {
                                mouseClickCount = 0
                                lastMouseClickMs = 0L
                                mouseMultiClickActive = false
                                mouseDragActive = false
                                scrollbarDragActive = true
                                tui.clearSelection()
                                scrollToScrollbarRow(sv, sb, r)
                                renderInteractiveLocked()
                                return InputListenerResult(consume = true)
                            }
                            scrollbarDragActive = false
                            val (minC, maxC) = if (isSplitActive(cols)) {
                                val splitCol = (cols - INSPECTOR_PANEL_WIDTH).coerceAtLeast(40)
                                val hasScrollbar = sb != null || (
                                    sv != null && sv.showScrollbar && splitCol >= 20 &&
                                        sv.getContentHeight() > sv.getViewportHeight()
                                    )
                                val leftMax = (splitCol - 1 - if (hasScrollbar) 1 else 0).coerceAtLeast(0)
                                if (c < splitCol) 0 to leftMax
                                else (splitCol + 1).coerceAtMost(cols - 1) to (cols - 1)
                            } else {
                                val hasScrollbar = sb != null || (
                                    sv != null && sv.showScrollbar && cols >= 20 &&
                                        sv.getContentHeight() > sv.getViewportHeight()
                                    )
                                0 to (cols - 1 - if (hasScrollbar) 1 else 0).coerceAtLeast(0)
                            }
                            val clampedC = c.coerceIn(minC, maxC)
                            val now = options.nowMs()
                            val withinCadence = lastMouseClickMs > 0L &&
                                (now - lastMouseClickMs) in 0L..MULTI_CLICK_WINDOW_MS &&
                                r == lastMouseClickRow &&
                                abs(clampedC - lastMouseClickCol) <= 1
                            mouseClickCount = if (withinCadence) (mouseClickCount % 3) + 1 else 1
                            lastMouseClickMs = now
                            lastMouseClickRow = r
                            lastMouseClickCol = clampedC

                            when (mouseClickCount) {
                                2 -> {
                                    mouseDragActive = false
                                    mouseDragMoved = false
                                    mouseMultiClickActive = true
                                    val sel = tui.selectWordAt(r, clampedC, minC, maxC)
                                    if (sel != null) {
                                        val selected = tui.extractSelectedText()
                                        if (selected.isNotEmpty()) {
                                            val copied = copyTextToClipboardAndOsc52(selected)
                                            if (copied) {
                                                showToast("✓ Copied word (${selected.length} chars) (Esc to clear)", InteractiveTheme::success)
                                            } else {
                                                showToast("Clipboard copy unavailable in this terminal.", InteractiveTheme::warning)
                                            }
                                        } else {
                                            tui.clearSelection()
                                        }
                                    } else {
                                        tui.clearSelection()
                                    }
                                    renderEventLocked()
                                }
                                3 -> {
                                    mouseDragActive = false
                                    mouseDragMoved = false
                                    mouseMultiClickActive = true
                                    val sel = tui.selectLineAt(r, minC, maxC)
                                    if (sel != null) {
                                        val selected = tui.extractSelectedText()
                                        if (selected.isNotEmpty()) {
                                            val copied = copyTextToClipboardAndOsc52(selected)
                                            if (copied) {
                                                showToast("✓ Copied line (${selected.length} chars) (Esc to clear)", InteractiveTheme::success)
                                            } else {
                                                showToast("Clipboard copy unavailable in this terminal.", InteractiveTheme::warning)
                                            }
                                        } else {
                                            tui.clearSelection()
                                        }
                                    } else {
                                        tui.clearSelection()
                                    }
                                    renderEventLocked()
                                }
                                else -> {
                                    mouseMultiClickActive = false
                                    mouseDragActive = true
                                    mouseDragMoved = false
                                    mouseDragStartRow = r
                                    mouseDragStartCol = clampedC
                                    mouseDragMinCol = minC
                                    mouseDragMaxCol = maxC
                                    if (tui.clearSelection()) {
                                        renderEventLocked()
                                    }
                                }
                            }
                        }
                    } else if (mouse.button == 2) {
                        scrollbarDragActive = false
                        mouseDragActive = false
                        mouseMultiClickActive = false
                        if (tui.clearSelection()) {
                            renderEventLocked()
                        }
                        if (activeOverlay != null) {
                            triggerOverlayClipboardPaste()
                        } else if (tui.mode == TuiMode.FULLSCREEN) {
                            triggerEditorClipboardPaste(preferImage = false)
                        }
                    }
                }
                MouseEventKind.MOVE -> {
                    if (scrollbarDragActive && tui.mode == TuiMode.FULLSCREEN && !tui.isViewportInputCaptured()) {
                        val sv = scrollView
                        val sb = sv?.let { tui.getScrollbarRect(it) }
                        if (sv != null && sb != null) {
                            scrollToScrollbarRow(sv, sb, r)
                            renderInteractiveLocked()
                        }
                    } else if (mouseDragActive && tui.mode == TuiMode.FULLSCREEN && !tui.isViewportInputCaptured()) {
                        val dragC = c.coerceIn(mouseDragMinCol, mouseDragMaxCol.coerceAtMost(cols - 1))
                        mouseDragMoved = true
                        mouseClickCount = 0
                        lastMouseClickMs = 0L
                        tui.setSelection(
                            TextSelection(
                                anchorRow = mouseDragStartRow,
                                anchorCol = mouseDragStartCol,
                                focusRow = r,
                                focusCol = dragC,
                                minCol = mouseDragMinCol,
                                maxCol = mouseDragMaxCol,
                            ),
                        )
                        renderInteractiveLocked()
                    }
                }
                MouseEventKind.RELEASE -> {
                    if (scrollbarDragActive) {
                        scrollbarDragActive = false
                    } else if (mouseMultiClickActive) {
                        mouseMultiClickActive = false
                    } else if (mouseDragActive) {
                        mouseDragActive = false
                        if (tui.mode == TuiMode.FULLSCREEN && !tui.isViewportInputCaptured()) {
                            val dragC = c.coerceIn(mouseDragMinCol, mouseDragMaxCol.coerceAtMost(cols - 1))
                            if (mouseDragMoved || r != mouseDragStartRow || dragC != mouseDragStartCol) {
                                tui.setSelection(
                                    TextSelection(
                                        anchorRow = mouseDragStartRow,
                                        anchorCol = mouseDragStartCol,
                                        focusRow = r,
                                        focusCol = dragC,
                                        minCol = mouseDragMinCol,
                                        maxCol = mouseDragMaxCol,
                                    ),
                                )
                                val selected = tui.extractSelectedText()
                                if (selected.isNotEmpty()) {
                                    val copied = copyTextToClipboardAndOsc52(selected)
                                    if (copied) {
                                        showToast("✓ Copied ${selected.length} chars (Esc to clear)", InteractiveTheme::success)
                                    } else {
                                        showToast("Clipboard copy unavailable in this terminal.", InteractiveTheme::warning)
                                    }
                                } else {
                                    tui.clearSelection()
                                }
                            } else {
                                tui.clearSelection()
                            }
                            renderEventLocked()
                        } else {
                            tui.clearSelection()
                        }
                    }
                }
            }
            return InputListenerResult(consume = true)
        }

        val key = parseKey(data)
        // Clear any active mouse text selection cleanly on the next keystroke (Esc consumes itself to avoid aborting)
        if (tui.getSelection() != null) {
            mouseDragActive = false
            mouseMultiClickActive = false
            mouseClickCount = 0
            lastMouseClickMs = 0L
            tui.clearSelection()
            if (key == "escape") {
                tui.renderNow()
                return InputListenerResult(consume = true)
            }
            tui.requestRender()
        }
        // Reset Ctrl+C confirmation and clear its border banner on any non-Ctrl+C key
        if (key != "ctrl+c" && pendingCtrlCConfirm) {
            clearCtrlCConfirm()
        }

        val isPasteAction = key == "ctrl+v" || key == "ctrl+shift+v" || key == "shift+insert" ||
            keybindings.matchesParsed(key, "app.clipboard.paste")
        val isPasteImageAction = key == "alt+v" || keybindings.matchesParsed(key, "app.clipboard.pasteImage")
        if (isPasteAction || isPasteImageAction) {
            if (activeOverlay != null) {
                if (isPasteAction) {
                    triggerOverlayClipboardPaste()
                    return InputListenerResult(consume = true)
                }
                return null
            }
            triggerEditorClipboardPaste(preferImage = isPasteImageAction)
            return InputListenerResult(consume = true)
        }

        return when (key) {
            // Ctrl+K on empty editor (or Alt+K anytime) -> Unified Command Palette (Direction C)
            "ctrl+k" -> if (activeOverlay == null && editor.isEmpty()) {
                openCommandPalette()
                InputListenerResult(consume = true)
            } else {
                null
            }
            "alt+k" -> if (activeOverlay == null) {
                openCommandPalette()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Ctrl+L -> Open /model selector directly
            "ctrl+l" -> if (activeOverlay == null) {
                openModelSelector()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Ctrl+P on empty editor -> Cycle model (non-empty keeps Ctrl+P for editor history)
            "ctrl+p" -> if (activeOverlay == null && editor.isEmpty()) {
                val next = session.cycleModel(persist = false)
                if (next != null) {
                    val saveErr = session.persistDefaultSettings(next.provider, next.id).exceptionOrNull()
                    updateEditorAppearance(editor.firstLine())
                    reportModelSwitchResult(next, saveErr = saveErr)
                } else {
                    showToast("No additional models available to cycle.", InteractiveTheme::warning)
                }
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Alt+Up -> Dequeue pending steering / follow-up messages back into editor
            "alt+up" -> if (activeOverlay == null && session.pendingMessageCount > 0) {
                val (steered, followUps) = session.clearQueue()
                val restored = (steered + followUps).filter { it.isNotBlank() }
                if (restored.isNotEmpty()) {
                    val cur = editor.getText()
                    val merged = if (cur.isBlank()) restored.joinToString("\n") else restored.joinToString("\n") + "\n" + cur
                    editor.setText(merged)
                    updateEditorAppearance(editor.firstLine())
                    refreshActivityDisplayLocked()
                    showToast("Restored ${restored.size} queued message(s) to editor", InteractiveTheme::accent)
                    tui.renderNow()
                }
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Ctrl+B on empty editor in fullscreen -> Toggle Inspector (or close active Monolith Inspector drawer)
            "ctrl+b" -> if (inspectorDrawerOpen && activeOverlay != null) {
                closeOverlay()
                tui.renderNow()
                InputListenerResult(consume = true)
            } else if (activeOverlay == null && tui.mode == TuiMode.FULLSCREEN && editor.isEmpty()) {
                toggleInspector()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Alt+Enter while streaming/retrying -> queue follow-up (only when no overlay is open)
            "alt+enter" -> if (activeOverlay == null && session.isBusy && !session.isCompacting) {
                val rawText = editor.getExpandedText()
                val draft = resolvePendingAttachments(rawText)
                val trimmed = draft.promptText.trim()
                if (trimmed.isNotEmpty() || draft.images.isNotEmpty() || draft.textBlocks.isNotEmpty()) {
                    editor.clear()
                    pendingAttachments.clear()
                    val atExp = expandInteractiveAtFiles(trimmed, session.cwd, session.fs)
                    val allTextBlocks = draft.textBlocks + atExp.textBlocks
                    val allImages = draft.images + atExp.images
                    val basePrompt = atExp.rawText.trim()
                    val bodyPrompt = when {
                        allTextBlocks.isEmpty() -> basePrompt
                        basePrompt.isEmpty() -> allTextBlocks.joinToString("\n\n")
                        else -> allTextBlocks.joinToString("\n\n") + "\n\n" + basePrompt
                    }
                    val finalPrompt = if (bodyPrompt.isBlank() && allImages.isNotEmpty()) {
                        if (allImages.size == 1) "(see attached image)" else "(see ${allImages.size} attached images)"
                    } else {
                        bodyPrompt
                    }
                    if (allImages.isNotEmpty() && ModelInputModality.IMAGE !in session.model.input) {
                        showToast(
                            "Model ${session.model.provider}/${session.model.id} is text-only; image will be sent as placeholder.",
                            InteractiveTheme::warning,
                        )
                    } else if (atExp.warnings.isNotEmpty()) {
                        showToast(atExp.warnings.first(), InteractiveTheme::warning)
                    }
                    session.followUp(finalPrompt, allImages)
                    refreshActivityDisplayLocked()
                    val summary = draft.displayText.ifBlank {
                        "[+${allImages.size} image${if (allImages.size == 1) "" else "s"}]"
                    }
                    addNotice("Queued follow-up: $summary")
                    tui.renderNow()
                }
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Alt+0..9 / Alt+P: Loop Mode multi-lane focus & pause/resume shortcuts
            "alt+0" -> if (activeOverlay == null && loopController.currentSnapshot() != null) {
                loopController.focusOverview()
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            "alt+1", "alt+2", "alt+3", "alt+4", "alt+5", "alt+6", "alt+7", "alt+8", "alt+9" ->
                if (activeOverlay == null && loopController.currentSnapshot() != null) {
                    val idx = key.removePrefix("alt+").toIntOrNull()
                    if (idx != null && loopController.focusTrackByIndex(idx)) {
                        tui.renderNow()
                        InputListenerResult(consume = true)
                    } else {
                        null
                    }
                } else {
                    null
                }
            "alt+p" -> if (activeOverlay == null && loopController.isLoopRunningOrPaused()) {
                loopController.togglePauseResume()
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Esc: close overlay -> close autocomplete -> cancel !bash / /tree -> graduated loop pause/stop -> abort session
            "escape" -> when {
                activeOverlay != null -> {
                    // Let filterable modals clear non-empty filter query first via their own handler
                    null
                }
                editor.isAutocompleteOpen() -> {
                    editor.closeAutocomplete()
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                activeBashJob?.isActive == true -> {
                    activeBashJob?.cancel(CancellationException("Cancelled by Esc"))
                    startActivityLocked("Cancelling bash command...", isWarning = true)
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                activeTreeJob?.isActive == true -> {
                    activeTreeJob?.cancel(CancellationException("Cancelled by Esc"))
                    startActivityLocked("Cancelling branch summary...", isWarning = true)
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                loopController.isLoopRunningOrPaused() -> {
                    if (loopController.handleEscapeKey()) {
                        tui.renderNow()
                        InputListenerResult(consume = true)
                    } else {
                        null
                    }
                }
                session.isBusy -> {
                    scope.launch { session.abort() }
                    startActivityLocked("Aborting...", isWarning = true)
                    tui.renderNow()
                    InputListenerResult(consume = true)
                }
                else -> null
            }
            // Ctrl+C: close overlay -> clear editor -> cancel bash/tree/session -> double-press exit confirmation
            "ctrl+c" -> {
                if (activeOverlay != null) {
                    val prevOverlay = activeOverlay
                    tui.getFocusedComponent()?.handleInput(data)
                    if (activeOverlay === prevOverlay) {
                        closeOverlay()
                    }
                    tui.renderNow()
                } else if (!editor.isEmpty()) {
                    activePasteJob?.cancel(CancellationException("Cancelled by Ctrl+C"))
                    activePasteJob = null
                    pendingAttachments.clear()
                    editor.clearWithFeedback()
                    armCtrlCConfirm(InteractiveTheme.muted(S.ctrlCAgainToExit))
                    tui.renderNow()
                } else if (activePasteJob?.isActive == true && !pendingCtrlCConfirm) {
                    activePasteJob?.cancel(CancellationException("Cancelled by Ctrl+C"))
                    activePasteJob = null
                    pendingAttachments.clear()
                    armCtrlCConfirm(InteractiveTheme.warning(S.ctrlCCancelledFileLoad))
                    tui.renderNow()
                } else if (activeBashJob?.isActive == true && !pendingCtrlCConfirm) {
                    activeBashJob?.cancel(CancellationException("Cancelled by Ctrl+C"))
                    armCtrlCConfirm(InteractiveTheme.warning(S.ctrlCCancelledBash))
                    tui.renderNow()
                } else if (activeTreeJob?.isActive == true && !pendingCtrlCConfirm) {
                    activeTreeJob?.cancel(CancellationException("Cancelled by Ctrl+C"))
                    armCtrlCConfirm(InteractiveTheme.warning(S.ctrlCCancelledSummary))
                    tui.renderNow()
                } else if (session.isBusy && !pendingCtrlCConfirm) {
                    scope.launch { session.abort() }
                    armCtrlCConfirm(InteractiveTheme.warning(S.ctrlCAborted))
                    tui.renderNow()
                } else if (!pendingCtrlCConfirm) {
                    armCtrlCConfirm(InteractiveTheme.muted(S.ctrlCAgainToExit))
                    tui.renderNow()
                } else {
                    clearCtrlCConfirm()
                    requestExit(0)
                }
                InputListenerResult(consume = true)
            }
            // Ctrl+D on empty editor -> exit cleanly
            "ctrl+d" -> if (editor.isEmpty() && activeOverlay == null) {
                requestExit(0)
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Ctrl+O -> toggle tool output expansion (only when no modal overlay is active)
            "ctrl+o" -> if (activeOverlay == null) {
                expandTools = !expandTools
                session.settingsManager.setExpandTools(expandTools)
                scheduleSettingsSave()
                toolComponents.values.forEach { tool -> updateChat(tool) { setExpanded(expandTools) } }
                showToast(if (expandTools) S.toastToolsExpandedKey else S.toastToolsCollapsedKey, InteractiveTheme::accent)
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Ctrl+T -> toggle thinking visibility (only when no modal overlay is active)
            "ctrl+t" -> if (activeOverlay == null) {
                showThinking = !showThinking
                session.settingsManager.setShowThinking(showThinking)
                scheduleSettingsSave()
                assistantComponents.forEach { assistant -> updateChat(assistant) { setShowThinking(showThinking) } }
                showToast(if (showThinking) S.toastThinkingVisibleKey else S.toastThinkingFoldedKey, InteractiveTheme::accent)
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            // Shift+Tab -> cycle thinking level (only when no modal overlay is active)
            "shift+tab" -> if (activeOverlay == null) {
                val next = session.cycleThinkingLevel()
                if (next != null) {
                    updateEditorAppearance(editor.firstLine())
                    showToast(S.toastThinkingLevel(next.name.lowercase()), InteractiveTheme::accent)
                } else {
                    showToast(S.toastThinkingUnsupported, InteractiveTheme::warning)
                }
                tui.renderNow()
                InputListenerResult(consume = true)
            } else {
                null
            }
            else -> {
                // Fullscreen viewport scroll navigation routed through configured keybindings (with Shift+PgUp/PgDn fallbacks)
                val sv = scrollView
                if (key != null && sv != null && !tui.isViewportInputCaptured()) {
                    val pageStep = (sv.getViewportHeight() - 1).coerceAtLeast(3)
                    when {
                        keybindings.matchesParsed(key, "tui.viewport.pageUp") || key == "shift+pageup" -> {
                            tui.clearSelection()
                            sv.scrollBy(-pageStep)
                            renderInteractiveLocked()
                            InputListenerResult(consume = true)
                        }
                        keybindings.matchesParsed(key, "tui.viewport.pageDown") || key == "shift+pagedown" -> {
                            tui.clearSelection()
                            sv.scrollBy(pageStep)
                            renderInteractiveLocked()
                            InputListenerResult(consume = true)
                        }
                        keybindings.matchesParsed(key, "tui.viewport.scrollTop") -> {
                            tui.clearSelection()
                            sv.scrollToStart()
                            renderInteractiveLocked()
                            InputListenerResult(consume = true)
                        }
                        keybindings.matchesParsed(key, "tui.viewport.scrollBottom") -> {
                            tui.clearSelection()
                            sv.scrollToEnd()
                            renderInteractiveLocked()
                            InputListenerResult(consume = true)
                        }
                        else -> null
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun openMonolithInspectorDrawer() {
        editor.resetInputFeedback()
        closeOverlay()
        inspectorDrawerOpen = true
        val drawer = object : Component {
            override val capturesViewportInput: Boolean = true

            override fun invalidate() {
                inspectorPanel.invalidate()
            }

            override fun render(width: Int): List<String> {
                val targetH = (terminal.rows - 2).coerceIn(4, 44)
                return inspectorPanel.render(width, targetH)
            }

            override fun handleInput(data: String) {
                val parsed = parseKey(data)
                if (parsed == "escape" || parsed == "ctrl+c" || parsed == "ctrl+b" || parsed == "q") {
                    closeOverlay()
                    tui.renderNow()
                }
            }
        }
        activeOverlayDismiss = { inspectorDrawerOpen = false }
        activeOverlay = tui.showOverlay(
            drawer,
            OverlayOptions(
                width = 34,
                maxWidth = 36,
                anchor = OverlayAnchor.RIGHT_CENTER,
                margin = 0,
            ),
            triggerRender = false,
        )
        tui.renderNow()
    }

    private fun toggleInspector() {
        if (InteractiveTheme.current.style == PikTuiStyle.MONOLITH && tui.mode == TuiMode.FULLSCREEN) {
            if (inspectorDrawerOpen) {
                closeOverlay()
                tui.renderNow()
            } else {
                openMonolithInspectorDrawer()
            }
            return
        }
        inspectorVisible = !inspectorVisible
        session.settingsManager.setShowInspector(inspectorVisible)
        scheduleSettingsSave()
        val msg = when {
            !inspectorVisible -> S.toastInspectorHidden
            terminal.columns < SPLIT_MIN_WIDTH -> S.toastInspectorEnabledNarrow(SPLIT_MIN_WIDTH)
            else -> S.toastInspectorVisible
        }
        if (activityLabel == null) {
            editor.invalidate()
        }
        showToast(msg, InteractiveTheme::accent)
        tui.renderNow(force = true)
    }

    private fun updateEditorAppearance(text: String) {
        val isBash = text.startsWith("!")
        val level = session.thinkingLevel
        if (isBash == lastEditorBashMode && level == lastEditorThinking) return
        lastEditorBashMode = isBash
        lastEditorThinking = level
        editor.theme = currentEditorTheme(isBash = isBash)
    }

    private fun renderInteractiveLocked() {
        tui.requestInteractiveRender()
    }

    private fun renderEventLocked() {
        if (terminal is VirtualTerminal) {
            tui.renderNow()
        } else {
            tui.requestRender()
        }
    }

    private data class ResolvedEditorDraft(
        val promptText: String,
        val displayText: String,
        val textBlocks: List<String>,
        val images: List<ImageContent>,
        val attachedLabels: List<String>,
        val hasAttachments: Boolean,
    )

    private fun triggerOverlayClipboardPaste() {
        if (activePasteJob?.isActive == true) return
        activePasteJob = scope.launch {
            val payload = runCatching { options.clipboardRead() }.getOrNull()
            tui.withRenderLock {
                if (activeOverlay == null) return@withRenderLock
                val pasteStr = payload?.text?.takeIf { it.isNotEmpty() }
                    ?: payload?.filePaths?.takeIf { it.isNotEmpty() }?.joinToString(" ")
                if (pasteStr.isNullOrEmpty()) {
                    showToast("Clipboard has no text to paste.", InteractiveTheme::warning)
                    tui.renderNow()
                    return@withRenderLock
                }
                tui.getFocusedComponent()?.handleInput("$BRACKETED_PASTE_START$pasteStr$BRACKETED_PASTE_END")
                tui.renderNow()
            }
        }
    }

    private fun triggerEditorClipboardPaste(preferImage: Boolean) {
        if (activePasteJob?.isActive == true) return
        activePasteJob = scope.launch {
            val payload = runCatching { options.clipboardRead() }.getOrNull()
            if (payload == null || payload.isEmpty) {
                tui.withRenderLock {
                    showToast(S.toastClipboardEmpty, InteractiveTheme::warning)
                    tui.renderNow()
                }
                return@launch
            }

            // Prepare heavy attachment decoding/resizing off the TUI render lock.
            val isBashMode = editor.firstLine().startsWith("!")
            if (preferImage && payload.image != null) {
                val loaded = loadClipboardImage(payload.image)
                tui.withRenderLock {
                    if (activeOverlay != null) return@withRenderLock
                    applyLoadedClipboardImageLocked(loaded)
                    tui.renderNow()
                }
                return@launch
            }

            if (payload.filePaths.isNotEmpty()) {
                val existingFiles = payload.filePaths.mapNotNull { p ->
                    val abs = runCatching { session.fs.resolve(session.cwd, p) }.getOrNull()
                    if (abs != null && session.fs.exists(abs) && session.fs.isFile(abs)) {
                        ResolvedPastedFile(displayPath = p, absPath = abs)
                    } else {
                        null
                    }
                }
                if (existingFiles.isNotEmpty() && !isBashMode) {
                    val loadedList = existingFiles.take(MAX_INTERACTIVE_ATTACHED_FILES).map { rf ->
                        rf to loadMultimodalFile(
                            rawPath = rf.absPath,
                            cwd = session.cwd,
                            fs = session.fs,
                            maxTextBytes = MAX_INTERACTIVE_TEXT_FILE_BYTES,
                            maxImageReadBytes = DEFAULT_MAX_IMAGE_READ_BYTES,
                        )
                    }
                    val skippedExtra = (existingFiles.size - MAX_INTERACTIVE_ATTACHED_FILES).coerceAtLeast(0)
                    tui.withRenderLock {
                        if (activeOverlay != null) return@withRenderLock
                        val fallbackText = payload.filePaths.joinToString(" ") { p ->
                            if (' ' in p) "\"$p\"" else p
                        }
                        if (!applyLoadedFilesLocked(loadedList, skippedExtra)) {
                            editor.pasteText(fallbackText)
                        }
                        tui.renderNow()
                    }
                    return@launch
                }
                val fallbackPaths = payload.filePaths.joinToString(" ") { p ->
                    if (' ' in p) "\"$p\"" else p
                }
                tui.withRenderLock {
                    if (activeOverlay != null) return@withRenderLock
                    editor.pasteText(fallbackPaths)
                    tui.renderNow()
                }
                return@launch
            }

            if (payload.image != null && payload.text.isNullOrBlank()) {
                val loaded = loadClipboardImage(payload.image)
                tui.withRenderLock {
                    if (activeOverlay != null) return@withRenderLock
                    applyLoadedClipboardImageLocked(loaded)
                    tui.renderNow()
                }
                return@launch
            }

            val clipText = payload.text
            if (!clipText.isNullOrEmpty()) {
                val resolvedFiles = if (!isBashMode) {
                    extractPastedFilePaths(clipText, session.cwd, session.fs)
                } else {
                    emptyList()
                }
                if (resolvedFiles.isNotEmpty()) {
                    val loadedList = resolvedFiles.take(MAX_INTERACTIVE_ATTACHED_FILES).map { rf ->
                        rf to loadMultimodalFile(
                            rawPath = rf.absPath,
                            cwd = session.cwd,
                            fs = session.fs,
                            maxTextBytes = MAX_INTERACTIVE_TEXT_FILE_BYTES,
                            maxImageReadBytes = DEFAULT_MAX_IMAGE_READ_BYTES,
                        )
                    }
                    val skippedExtra = (resolvedFiles.size - MAX_INTERACTIVE_ATTACHED_FILES).coerceAtLeast(0)
                    tui.withRenderLock {
                        if (activeOverlay != null) return@withRenderLock
                        if (!applyLoadedFilesLocked(loadedList, skippedExtra)) {
                            editor.pasteText(clipText)
                        }
                        tui.renderNow()
                    }
                    return@launch
                }
                tui.withRenderLock {
                    if (activeOverlay != null) return@withRenderLock
                    editor.pasteText(clipText)
                    tui.renderNow()
                }
                return@launch
            }

            if (payload.image != null) {
                val loaded = loadClipboardImage(payload.image)
                tui.withRenderLock {
                    if (activeOverlay != null) return@withRenderLock
                    applyLoadedClipboardImageLocked(loaded)
                    tui.renderNow()
                }
            }
        }
    }

    private fun handleBracketedPasteInterception(rawPasted: String): Boolean {
        if (editor.firstLine().startsWith("!")) return false
        val resolvedFiles = extractPastedFilePaths(rawPasted, session.cwd, session.fs)
        if (resolvedFiles.isEmpty()) return false
        val capped = resolvedFiles.take(MAX_INTERACTIVE_ATTACHED_FILES)
        val skippedExtra = (resolvedFiles.size - MAX_INTERACTIVE_ATTACHED_FILES).coerceAtLeast(0)
        // Keep VirtualTerminal deterministic for tests/benchmarks; offload heavy disk/image I/O on real TTYs
        // so drag-and-drop 4K images never block tui.renderLock or freeze spinners/Ctrl+C.
        if (terminal is VirtualTerminal) {
            val loadedList = capped.map { rf ->
                rf to loadMultimodalFile(
                    rawPath = rf.absPath,
                    cwd = session.cwd,
                    fs = session.fs,
                    maxTextBytes = MAX_INTERACTIVE_TEXT_FILE_BYTES,
                    maxImageReadBytes = DEFAULT_MAX_IMAGE_READ_BYTES,
                )
            }
            return applyLoadedFilesLocked(loadedList, skippedExtra)
        }
        val prevPasteJob = activePasteJob
        if (prevPasteJob?.isActive == true) {
            showToast("Still loading previous pasted file(s)...", InteractiveTheme::warning)
            return true
        }
        showToast(
            if (capped.size == 1) "Loading ${capped[0].absPath.substringAfterLast('/').substringAfterLast('\\')}..."
            else "Loading ${capped.size} dropped files...",
            InteractiveTheme::muted,
        )
        activePasteJob = scope.launch {
            val loadedList = try {
                capped.map { rf ->
                    rf to loadMultimodalFile(
                        rawPath = rf.absPath,
                        cwd = session.cwd,
                        fs = session.fs,
                        maxTextBytes = MAX_INTERACTIVE_TEXT_FILE_BYTES,
                        maxImageReadBytes = DEFAULT_MAX_IMAGE_READ_BYTES,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                tui.withRenderLock {
                    if (isActive) {
                        showToast("Failed to load dropped file(s): ${t.message ?: t::class.simpleName}", InteractiveTheme::error)
                        tui.renderNow()
                    }
                }
                return@launch
            }
            tui.withRenderLock {
                if (!isActive || activeOverlay != null) return@withRenderLock
                val handled = applyLoadedFilesLocked(loadedList, skippedExtra)
                if (!handled) {
                    editor.pasteText(rawPasted)
                }
                tui.renderNow()
            }
        }
        return true
    }

    private fun sanitizeMarkerLabel(raw: String): String =
        raw.replace(']', '_').replace('[', '_').replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "attachment" }

    private fun registerPendingImageLocked(loaded: LoadedAttachment.Image): PendingAttachment.Image {
        val id = ++nextAttachmentId
        val safeName = sanitizeMarkerLabel(loaded.displayName)
        val dimPart = if (loaded.width != null && loaded.height != null) " ${loaded.width}x${loaded.height}" else ""
        val sizePart = if (loaded.absPath == null) " ${formatAttachmentBytes(loaded.byteSize.toLong())}" else ""
        val marker = "[image #$id $safeName$dimPart$sizePart]"
        val item = PendingAttachment.Image(
            id = id,
            marker = marker,
            displayName = loaded.displayName,
            imageContent = loaded.imageContent,
            width = loaded.width,
            height = loaded.height,
            byteSize = loaded.byteSize,
        )
        pendingAttachments[id] = item
        return item
    }

    private fun registerPendingTextFileLocked(
        displayPath: String,
        loaded: LoadedAttachment.TextFile,
    ): PendingAttachment.TextFile {
        val id = ++nextAttachmentId
        val safeName = sanitizeMarkerLabel(loaded.displayName)
        val metric = if (loaded.lineCount > 0) "${loaded.lineCount}L" else formatAttachmentBytes(loaded.byteSize.toLong())
        val marker = "[file #$id $safeName $metric]"
        val item = PendingAttachment.TextFile(
            id = id,
            marker = marker,
            displayName = displayPath,
            absPath = loaded.absPath,
            content = loaded.content,
            byteSize = loaded.byteSize,
            lineCount = loaded.lineCount,
        )
        pendingAttachments[id] = item
        return item
    }

    private fun applyLoadedClipboardImageLocked(loaded: LoadedAttachment) {
        when (loaded) {
            is LoadedAttachment.Image -> {
                val pending = registerPendingImageLocked(loaded)
                editor.insertTextAtCursor(pending.marker, prependSpaceIfAfterWord = true, appendTrailingSpace = true)
                val dimStr = if (loaded.width != null && loaded.height != null) "${loaded.width}x${loaded.height}" else loaded.imageContent.mimeType
                val resizeNote = if (loaded.wasResized && loaded.originalWidth != null && loaded.originalHeight != null) {
                    ", resized from ${loaded.originalWidth}x${loaded.originalHeight}"
                } else {
                    ""
                }
                if (ModelInputModality.IMAGE !in session.model.input) {
                    showToast(
                        "⚠ Text-only model (${session.model.id}) · pasted image ($dimStr$resizeNote) — /model to switch",
                        InteractiveTheme::warning,
                    )
                } else {
                    showToast(
                        "✓ Pasted image ($dimStr, ${formatAttachmentBytes(loaded.byteSize.toLong())}$resizeNote)",
                        InteractiveTheme::success,
                    )
                }
            }
            is LoadedAttachment.Unsupported -> {
                showToast(loaded.reason, InteractiveTheme::warning)
            }
            is LoadedAttachment.TextFile -> Unit
        }
    }

    private fun applyLoadedFilesLocked(
        loadedFiles: List<Pair<ResolvedPastedFile, LoadedAttachment>>,
        skippedExtra: Int,
    ): Boolean {
        var attachedImages = 0
        var attachedTexts = 0
        var lastAttachedSummary = ""
        val warnings = mutableListOf<String>()
        var anyResizedNote: String? = null

        for ((resolved, loaded) in loadedFiles) {
            when (loaded) {
                is LoadedAttachment.Image -> {
                    val pending = registerPendingImageLocked(loaded)
                    editor.insertTextAtCursor(pending.marker, prependSpaceIfAfterWord = true, appendTrailingSpace = true)
                    attachedImages++
                    val dimStr = if (loaded.width != null && loaded.height != null) " (${loaded.width}x${loaded.height})" else ""
                    lastAttachedSummary = "${loaded.displayName}$dimStr"
                    if (loaded.wasResized && loaded.originalWidth != null && loaded.originalHeight != null) {
                        anyResizedNote = "resized from ${loaded.originalWidth}x${loaded.originalHeight}"
                    }
                }
                is LoadedAttachment.TextFile -> {
                    val pending = registerPendingTextFileLocked(resolved.displayPath, loaded)
                    editor.insertTextAtCursor(pending.marker, prependSpaceIfAfterWord = true, appendTrailingSpace = true)
                    attachedTexts++
                    lastAttachedSummary = "${loaded.displayName} (${loaded.lineCount} lines)"
                }
                is LoadedAttachment.Unsupported -> {
                    warnings += loaded.reason
                }
            }
        }

        if (skippedExtra > 0) {
            warnings += "Skipped $skippedExtra extra file(s) (limit $MAX_INTERACTIVE_ATTACHED_FILES per paste)"
        }

        val totalAttached = attachedImages + attachedTexts
        if (totalAttached == 0) {
            if (warnings.isNotEmpty()) {
                showToast(warnings.first(), InteractiveTheme::warning)
            }
            return false
        }

        val noVisionModel = attachedImages > 0 && ModelInputModality.IMAGE !in session.model.input
        val summary = if (totalAttached == 1) {
            val resizeSuffix = anyResizedNote?.let { ", $it" }.orEmpty()
            "Attached $lastAttachedSummary$resizeSuffix"
        } else {
            val parts = buildList {
                if (attachedImages > 0) add("$attachedImages image${if (attachedImages == 1) "" else "s"}")
                if (attachedTexts > 0) add("$attachedTexts file${if (attachedTexts == 1) "" else "s"}")
            }
            "Attached ${parts.joinToString(" + ")}"
        }
        when {
            noVisionModel -> showToast(
                S.toastAttachedSummary(summary, session.model.id, null),
                InteractiveTheme::warning,
            )
            warnings.isNotEmpty() -> showToast(S.toastAttachedSummary(summary, null, warnings.first()), InteractiveTheme::warning)
            else -> showToast(S.toastAttachedSummary(summary, null, null), InteractiveTheme::success)
        }
        return true
    }

    private fun resolvePendingAttachments(rawText: String): ResolvedEditorDraft {
        if (pendingAttachments.isEmpty() || ("[image #" !in rawText && "[file #" !in rawText)) {
            return ResolvedEditorDraft(
                promptText = rawText,
                displayText = rawText.trim(),
                textBlocks = emptyList(),
                images = emptyList(),
                attachedLabels = emptyList(),
                hasAttachments = false,
            )
        }
        val textBlocks = ArrayList<String>()
        val images = ArrayList<ImageContent>()
        val labels = ArrayList<String>()
        val seenIds = HashSet<Int>()

        val sb = StringBuilder(rawText.length)
        var lastIndex = 0
        var hasPrecedingText = false
        for (m in ATTACHMENT_MARKER_REGEX.findAll(rawText)) {
            val chunk = rawText.substring(lastIndex, m.range.first)
            sb.append(chunk)
            if (!hasPrecedingText && chunk.any { !it.isWhitespace() }) {
                hasPrecedingText = true
            }
            val id = m.groupValues[2].toIntOrNull()
            val att = if (id != null) pendingAttachments[id] else null
            if (att == null) {
                sb.append(m.value)
                hasPrecedingText = true
            } else {
                when (att) {
                    is PendingAttachment.Image -> {
                        if (seenIds.add(id!!)) {
                            images += att.imageContent
                            val dim = if (att.width != null && att.height != null) " (${att.width}x${att.height})" else ""
                            labels += "${att.displayName}$dim"
                        }
                        if (hasPrecedingText) {
                            sb.append(att.displayName)
                        }
                    }
                    is PendingAttachment.TextFile -> {
                        if (seenIds.add(id!!)) {
                            textBlocks += """<file name="${att.displayName}">${'\n'}${att.content}${'\n'}</file>"""
                            labels += att.displayName
                        }
                        sb.append(att.displayName)
                        hasPrecedingText = true
                    }
                }
            }
            lastIndex = m.range.last + 1
        }
        if (lastIndex < rawText.length) {
            sb.append(rawText, lastIndex, rawText.length)
        }
        val cleanedText = sb.toString().trim()
        return ResolvedEditorDraft(
            promptText = cleanedText,
            displayText = cleanedText,
            textBlocks = textBlocks,
            images = images,
            attachedLabels = labels,
            hasAttachments = seenIds.isNotEmpty(),
        )
    }

    private fun handleEditorSubmit(rawInput: String, images: List<ImageContent> = emptyList()) {
        val draft = resolvePendingAttachments(rawInput)
        val rawTrimmed = rawInput.trim()
        val text = draft.promptText.trim()
        if (!draft.hasAttachments && text.isEmpty() && images.isEmpty()) return
        if (activeToast != null) {
            activeToast = null
            editor.invalidate()
        }
        toastJob?.cancel()
        toastJob = null
        if (draft.displayText.isNotEmpty()) {
            editor.addToHistory(draft.displayText)
        }
        editor.clear()
        updateEditorAppearance("")

        // 1. Direct bash execution (!cmd or !!cmd) with live streaming & Esc cancellation
        if (!draft.hasAttachments && images.isEmpty() && rawTrimmed.startsWith("!")) {
            val exclude = rawTrimmed.startsWith("!!")
            val cmd = rawTrimmed.removePrefix(if (exclude) "!!" else "!").trim()
            if (cmd.isEmpty()) return
            val comp = BashExecutionComponent(cmd, excludedFromContext = exclude)
            addChat(comp)
            startActivityLocked(S.activityRunningBash(cmd.take(36)), isWarning = true, bash = comp)
            tui.renderNow()
            activeBashJob?.cancel()
            activeBashJob = scope.launch {
                val res = try {
                    session.executeBash(cmd, excludeFromContext = exclude) { chunk ->
                        tui.withRenderLock {
                            updateChat(comp) { appendLiveChunk(chunk) }
                            renderEventLocked()
                        }
                    }
                } catch (_: CancellationException) {
                    ProcessResult(output = "", exitCode = null, cancelled = true)
                } catch (e: Throwable) {
                    ProcessResult(output = e.message ?: e.toString(), exitCode = 1)
                }
                tui.withRenderLock {
                    updateChat(comp) { setResult(res) }
                    if (activityBash === comp) {
                        activeBashJob = null
                        activityBash = null
                        if (!session.isBusy && activeTools.isEmpty()) {
                            stopActivityLocked()
                        } else if (session.isBusy) {
                            startActivityLocked(S.activityWorking)
                        }
                    }
                    tui.renderNow()
                }
            }
            return
        }

        // 2. Slash commands
        if (!draft.hasAttachments && images.isEmpty() && rawTrimmed.startsWith("/")) {
            if (handleSlashCommand(rawTrimmed)) return
        }

        // 2.5 Route plain text into active Loop Mode (steer while running, queued note while paused)
        if (!draft.hasAttachments && images.isEmpty() && loopController.isLoopRunningOrPaused()) {
            if (loopController.routeEditorInput(text)) return
        }

        // 3. Block gracefully while compacting or summarizing a branch (restore draft & pending attachments)
        if (session.isCompacting || activeTreeJob?.isActive == true) {
            editor.setText(rawInput)
            updateEditorAppearance(editor.firstLine())
            showToast(S.toastBusyCompacting, InteractiveTheme::warning)
            tui.renderNow()
            return
        }

        // Draft is accepted for submission — release pending attachment map cleanly
        pendingAttachments.clear()

        // 4. Expand workspace `@file` references (text files & images) matching CLI `@file` behavior
        val atExp = expandInteractiveAtFiles(text, session.cwd, session.fs)
        val allTextBlocks = draft.textBlocks + atExp.textBlocks
        val allImages = buildList {
            addAll(images)
            addAll(draft.images)
            addAll(atExp.images)
        }
        val allAttachedLabels = (draft.attachedLabels + atExp.attachedFiles).distinct()
        val combinedBody = when {
            allTextBlocks.isEmpty() -> atExp.rawText
            atExp.rawText.isEmpty() -> allTextBlocks.joinToString("\n\n")
            else -> allTextBlocks.joinToString("\n\n") + "\n\n" + atExp.rawText
        }
        val expandedText = if (combinedBody.isBlank() && allImages.isNotEmpty()) {
            S.noticeImageAttachmentFallback(allImages.size)
        } else {
            combinedBody
        }

        if (allImages.isNotEmpty() && ModelInputModality.IMAGE !in session.model.input) {
            showToast(
                S.toastModelTextOnlyWarning(session.model.provider, session.model.id),
                InteractiveTheme::warning,
            )
        } else if (atExp.warnings.isNotEmpty()) {
            showToast(atExp.warnings.first(), InteractiveTheme::warning)
        }

        // 5. While streaming or auto-retrying -> steer current run
        if (session.isBusy) {
            session.steer(expandedText, allImages)
            refreshActivityDisplayLocked()
            val steerSummary = draft.displayText.ifBlank {
                S.userImageBadge(allImages.size)
            }
            addNotice(S.noticeSteered(steerSummary))
            tui.renderNow()
            return
        }

        // 6. Normal user prompt
        val displayPrompt = when {
            allAttachedLabels.isEmpty() -> draft.displayText
            draft.displayText.isEmpty() -> S.noticeAttachedPrefix(allAttachedLabels.joinToString(", "))
            else -> "${draft.displayText}\n\n${S.noticeAttachedPrefix(allAttachedLabels.joinToString(", "))}"
        }
        pendingRenderedUserMessages++
        addChat(UserMessageComponent(displayPrompt, imageCount = allImages.size))
        startActivityLocked(S.activityWorking)
        tui.renderNow()

        activePromptJob = scope.launch {
            try {
                session.prompt(expandedText, PromptOptions(images = allImages))
            } catch (e: Throwable) {
                tui.withRenderLock {
                    if (pendingRenderedUserMessages > 0) pendingRenderedUserMessages--
                    addNotice("Error: ${e.message ?: e}", InteractiveTheme::error)
                }
            } finally {
                tui.withRenderLock {
                    if (!session.isBusy && activeBashJob?.isActive != true && activeTreeJob?.isActive != true) {
                        stopActivityLocked()
                    }
                    tui.renderNow()
                }
            }
        }
    }

    private fun handleSlashCommand(raw: String): Boolean {
        val hadOverlayBefore = activeOverlay != null
        val trimmed = raw.removePrefix("/").trim()
        val parts = trimmed.split(WHITESPACE_REGEX, limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()

        when (cmd) {
            "help", "hotkeys" -> {
                addNotice(S.slashHelpText)
            }
            "palette", "p" -> openCommandPalette()
            "loop" -> {
                val trimmedArg = arg.trim()
                val argParts = trimmedArg.split(Regex("\\s+"), limit = 2)
                val subCmd = argParts.firstOrNull().orEmpty().lowercase()
                val subRest = argParts.getOrNull(1)?.trim().orEmpty()
                when {
                    trimmedArg.isEmpty() && !loopController.isLoopRunningOrPaused() -> openLoopStudioModal()
                    subCmd == "studio" -> {
                        val spec = subRest.takeIf { it.isNotBlank() }
                        openLoopStudioModal(initialSpec = spec)
                    }
                    subCmd == "draft" -> {
                        openLoopStudioModal(initialAiDraftPrompt = subRest.ifBlank { null })
                    }
                    else -> loopController.handleSlashCommand(arg)
                }
            }
            "inspector" -> {
                if (tui.mode != TuiMode.FULLSCREEN) {
                    showToast(S.toastInspectorFullscreenOnly, InteractiveTheme::warning)
                } else {
                    toggleInspector()
                }
            }
            "quit", "exit" -> {
                requestExit(0)
            }
            "new", "clear" -> {
                if (isBusyUi()) {
                    addNotice(S.noticeCannotNewSessionBusy, InteractiveTheme::warning)
                } else {
                    try {
                        session.newSession()
                    } catch (e: Exception) {
                        addNotice(S.noticeCannotStartSession(e.message), InteractiveTheme::error)
                        tui.renderNow()
                        return true
                    }
                    clearTranscript()
                    pendingAttachments.clear()
                    updateEditorAppearance(editor.firstLine())
                    showToast(S.toastNewSession(session.sessionId.take(8)), InteractiveTheme::success)
                }
            }
            "model" -> {
                if (arg.isEmpty()) {
                    openModelSelector()
                } else {
                    val found = session.modelRegistry.resolve(arg)
                    if (found != null) {
                        applyModelSelectionAndPersist(found)
                    } else {
                        addNotice(S.noticeModelNotFound(arg), InteractiveTheme::error)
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
                        showToast(S.toastThinkingLevel(session.thinkingLevel.name.lowercase()), InteractiveTheme::accent)
                    } else {
                        addNotice(S.noticeInvalidThinkingLevel(arg), InteractiveTheme::error)
                    }
                }
            }
            "env", "capabilities", "resources" -> openCapabilitiesModal(CapabilitiesTab.OVERVIEW)
            "skills" -> handleSkillsSlashCommand(arg)
            "mcp" -> handleMcpSlashCommand(arg)
            "cli" -> handleCliSlashCommand(arg)
            "tools" -> {
                if (session.model.isCliBackend) {
                    val policy = session.effectiveCliPermissionPolicy().name.lowercase().replace('_', '-')
                    val binding = session.currentCliBinding()
                    val bindInfo = binding?.let { " • session=${it.remoteSessionId} (${it.protocol})" }.orEmpty()
                    addNotice(S.noticeCliToolsExternal(session.model.provider, policy, bindInfo))
                } else {
                    val names = session.tools.map { it.name }
                    addNotice(S.noticeActiveTools(names.size, if (names.isEmpty()) S.none else names.joinToString(", ")))
                }
            }
            "stats" -> {
                val s = session.getSessionStats()
                addNotice(S.noticeStats(s.sessionId, s.userMessages, s.assistantMessages, s.toolCalls, s.tokens.input, s.tokens.output, s.tokens.total))
            }
            "session" -> {
                addNotice(S.noticeSessionInfo(session.sessionId, session.sessionFile ?: S.inMemoryTag, session.sessionName ?: S.unnamedTag))
            }
            "name" -> {
                if (arg.isBlank()) {
                    addNotice(S.noticeUsageName, InteractiveTheme::warning)
                } else {
                    session.setSessionName(arg)
                    showToast(S.toastSessionRenamed(arg), InteractiveTheme::success)
                }
            }
            "tree" -> {
                if (isBusyUi()) {
                    addNotice(S.noticeCannotSwitchBranchBusy, InteractiveTheme::warning)
                } else {
                    val summarize = arg.equals("--summarize", ignoreCase = true) ||
                        arg.equals("summarize", ignoreCase = true) ||
                        arg.equals("-s", ignoreCase = true)
                    openTreeSelector(summarizeOnSwitch = summarize)
                }
            }
            "label" -> {
                if (arg.isBlank()) {
                    addNotice(S.noticeUsageLabel, InteractiveTheme::warning)
                } else {
                    val labelParts = arg.split(WHITESPACE_REGEX, limit = 2)
                    val firstExists = session.sessionManager.getEntry(labelParts[0]) != null
                    val targetId = if (firstExists) labelParts[0] else session.sessionManager.getLeafId()
                    val rawLabel = if (firstExists) labelParts.getOrNull(1)?.trim().orEmpty() else arg.trim()
                    if (targetId == null) {
                        addNotice(S.noticeNoEntryToLabel, InteractiveTheme::warning)
                    } else {
                        val nextLabel = if (rawLabel.isEmpty() || rawLabel.equals("clear", ignoreCase = true)) null else rawLabel
                        runCatching { session.setEntryLabel(targetId, nextLabel) }
                            .onSuccess {
                                if (nextLabel == null) {
                                    addNotice(S.noticeLabelCleared(targetId))
                                } else {
                                    addNotice(S.noticeLabelSet(targetId, nextLabel))
                                }
                            }
                            .onFailure { e -> addNotice(S.noticeLabelFailed(e.message), InteractiveTheme::error) }
                    }
                }
            }
            "fork" -> {
                if (isBusyUi()) {
                    addNotice(S.noticeCannotForkBusy, InteractiveTheme::warning)
                } else if (arg.isNotBlank()) {
                    val outcome = runCatching { session.fork(arg) }
                    outcome.onSuccess { forkedText ->
                        rebuildTranscriptFromSession()
                        if (!forkedText.isNullOrBlank()) editor.setText(forkedText)
                        updateEditorAppearance(editor.firstLine())
                        addNotice(S.noticeForked(arg, session.sessionId))
                    }.onFailure { e ->
                        addNotice(S.noticeForkFailed(e.message), InteractiveTheme::error)
                    }
                } else {
                    openForkSelector()
                }
            }
            "resume" -> {
                if (isBusyUi()) {
                    addNotice(S.noticeCannotResumeBusy, InteractiveTheme::warning)
                } else {
                    openResumeSelector(arg.ifBlank { null })
                }
            }
            "settings" -> openSettingsModal()
            "language", "lang" -> {
                val trimmedArg = arg.trim()
                when {
                    trimmedArg.isEmpty() -> openLanguageSelector()
                    trimmedArg.equals("status", ignoreCase = true) -> {
                        val setting = session.settingsManager.getLanguage()
                        addNotice(S.languageCurrentNotice(setting, PikI18n.locale))
                    }
                    isValidLanguageInput(trimmedArg) -> {
                        val label = applyLanguageAndPersist(trimmedArg)
                        showToast(S.languageSwitchedToast(label), InteractiveTheme::success)
                    }
                    else -> addNotice(S.languageInvalidNotice(trimmedArg), InteractiveTheme::error)
                }
            }
            "theme" -> {
                if (arg.isBlank()) {
                    openThemeSelector()
                } else if (applyThemeAndPersist(arg)) {
                    showToast(S.toastThemeSwitched(InteractiveTheme.current.name), InteractiveTheme::success)
                } else {
                    val avail = ThemeLoader.listAvailableNames(session.agentDir, session.fs).joinToString(", ")
                    addNotice(S.noticeThemeNotFound(arg, avail), InteractiveTheme::error)
                }
            }
            "export" -> {
                val defaultFile = "pik-session-${session.sessionId.take(8).ifEmpty { "export" }}.html"
                val outPath = session.fs.resolve(session.cwd, arg.ifBlank { defaultFile })
                val outcome = runCatching {
                    val html = exportSessionToHtml(session.sessionManager)
                    session.fs.writeText(outPath, html)
                    outPath
                }
                outcome.onSuccess { path ->
                    addNotice(S.noticeExportedHtml(path), InteractiveTheme::success)
                }.onFailure { e ->
                    addNotice(S.noticeExportFailed(e.message), InteractiveTheme::error)
                }
            }
            "copy" -> {
                val lastText = session.getLastAssistantText()
                if (lastText.isNullOrBlank()) {
                    showToast(S.toastNothingToCopy, InteractiveTheme::warning)
                } else if (copyTextToClipboardAndOsc52(lastText)) {
                    showToast("${S.toastCopiedLastResponse} (${lastText.length} chars)", InteractiveTheme::success)
                } else {
                    showToast(S.toastCopyFailed, InteractiveTheme::warning)
                }
            }
            "login" -> handleLoginSlashCommand(arg)
            "logout" -> handleLogoutSlashCommand(arg)
            "reload" -> {
                performHotReload(fromCapabilitiesModal = false)
            }
            "compact" -> {
                if (isBusyUi()) {
                    showToast(S.toastBusyCompacting, InteractiveTheme::warning)
                } else {
                    startActivityLocked(S.activityCompacting("manual"))
                    tui.renderNow()
                    scope.launch {
                        val outcome = runCatching { session.compact(customInstructions = arg.ifBlank { null }) }
                        tui.withRenderLock {
                            outcome.onFailure { e ->
                                if (e !is CancellationException) {
                                    addNotice("Compaction failed: ${e.message}", InteractiveTheme::error)
                                }
                            }
                            if (!session.isBusy) stopActivityLocked()
                            tui.renderNow()
                        }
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
                addNotice("Unknown command: /$cmd (type /help or press Ctrl+K)", InteractiveTheme::warning)
            }
        }
        if (activeOverlay == null || hadOverlayBefore) {
            tui.renderNow()
        }
        return true
    }

    private fun handleCliSlashCommand(arg: String) {
        val reg = session.cliBackendRegistry
        if (reg == null) {
            addNotice(S.noticeCliRegistryUnavailable)
            return
        }
        val parts = arg.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        when (parts.firstOrNull()?.lowercase()) {
            null, "status" -> {
                val policy = session.effectiveCliPermissionPolicy().name.lowercase().replace('_', '-')
                val binding = if (session.model.isCliBackend) session.currentCliBinding() else null
                val header = buildString {
                    append("CLI Backends (active policy: $policy)")
                    if (binding != null) {
                        append(" • bound: ${binding.providerId} [${binding.protocol}] id=${binding.remoteSessionId}")
                    }
                }
                addNotice(header)
                scope.launch {
                    val statuses = runCatching {
                        reg.probeAll(session.settingsManager.getCliBackendsSettings(), forceRefresh = true)
                    }.getOrDefault(emptyList())
                    tui.withRenderLock {
                        if (statuses.isEmpty()) {
                            addNotice("  (no CLI backends registered)")
                        } else {
                            val lines = statuses.joinToString("\n") { st ->
                                val mark = if (st.isReady) "[OK]" else "[  ]"
                                val ver = st.version?.let { " ($it)" }.orEmpty()
                                val detail = st.detail?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                                "  $mark ${st.providerId.padEnd(12)} ${st.state.name.lowercase()}$ver$detail"
                            }
                            addNotice(lines)
                        }
                        renderEventLocked()
                    }
                }
            }
            "permission", "approval" -> {
                val raw = parts.getOrNull(1)
                if (raw == null) {
                    val cur = session.effectiveCliPermissionPolicy().name.lowercase().replace('_', '-')
                    addNotice(S.noticeCliCurrentPermission(cur))
                    return
                }
                val parsed = CliPermissionPolicy.parseOrNull(raw)
                if (parsed == null) {
                    addNotice(S.noticeCliInvalidPermission(raw), InteractiveTheme::error)
                } else {
                    session.cliPermissionOverride = parsed
                    footerContainer.invalidate()
                    showToast(S.toastCliPermissionSet(parsed.name.lowercase().replace('_', '-')), InteractiveTheme::accent)
                }
            }
            "models", "refresh" -> {
                launchCliModelDiscovery(forceRefresh = true, showToastOnDone = true)
            }
            else -> {
                addNotice(S.noticeCliUsage, InteractiveTheme::warning)
            }
        }
    }

    private fun performHotReload(fromCapabilitiesModal: Boolean) {
        if (isBusyUi()) {
            if (fromCapabilitiesModal) {
                activeCapabilitiesModal?.setStatusBanner(S.toastReloadBusy, isError = true)
                tui.renderNow()
            } else {
                addNotice(S.toastReloadBusy, InteractiveTheme::warning)
            }
            return
        }
        runCatching { session.reloadResources() }
            .onSuccess { res ->
                cachedFileCandidatesAtMs = 0L
                keybindings = KeybindingsLoader.load(session.agentDir, session.fs)
                editor.setKeybindings(keybindings)
                session.settingsManager.getTheme()?.let {
                    InteractiveTheme.applyThemeByName(it, session.agentDir, session.fs)
                }
                if (options.language == null) {
                    PikI18n.applySetting(
                        session.settingsManager.getLanguage(),
                        systemLocaleProvider = options.systemLocaleProvider,
                    )
                    editor.placeholder = S.editorPlaceholder
                }
                if (options.inputFeedback == null) {
                    inputFeedbackMode = resolveEffectiveInputFeedbackMode(
                        configured = session.settingsManager.getInputFeedback(),
                        isTty = terminal.isTty,
                    )
                    editor.inputFeedbackMode = inputFeedbackMode
                }
                editor.theme = currentEditorTheme(isBash = lastEditorBashMode)
                loopController.onDebugSettingChanged()
                headerComponent.invalidate()
                welcomeBanner.invalidate()
                inspectorPanel.invalidate()
                footerContainer.invalidate()
                if (activityLabel == null) editor.invalidate()
                editor.setAutocompleteProvider(createAutocompleteProvider())
                val shouldConnectMcp = session.mcpManager != null && (
                    res.mcpConfigChanged ||
                        session.mcpManager!!.getSnapshots().any { snap ->
                            snap.config.enabled && snap.status != McpConnectionStatus.CONNECTED
                        }
                    )
                if (fromCapabilitiesModal) {
                    val snaps = session.mcpManager?.getSnapshots().orEmpty()
                    val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
                    val banner = if (shouldConnectMcp) {
                        S.activityReconnectingMcp
                    } else if (res.diagnostics.isNotEmpty()) {
                        res.diagnostics.first()
                    } else {
                        S.toastReloadedSheetSummary(res.skillCount, ok, snaps.size)
                    }
                    activeCapabilitiesModal?.refresh(banner = banner, isError = res.diagnostics.isNotEmpty() && !shouldConnectMcp)
                } else {
                    addNotice(
                        S.noticeReloadedResourcesWithMcp(
                            res.skillCount,
                            res.promptTemplateCount,
                            res.contextFileCount,
                            res.mcpServerCount,
                        ),
                        InteractiveTheme::success,
                    )
                    for (warn in session.settingsLoadWarnings) {
                        addNotice(warn, InteractiveTheme::warning)
                    }
                    for (diag in res.diagnostics) {
                        addNotice(diag, InteractiveTheme::warning)
                    }
                }
                if (res.mcpConfigChanged || shouldConnectMcp) {
                    launchMcpPostReloadConnect(
                        connectActive = shouldConnectMcp,
                        fromCapabilitiesModal = fromCapabilitiesModal,
                    )
                }
                if (session.cliBackendRegistry != null) {
                    launchCliModelDiscovery(forceRefresh = true)
                }
            }
            .onFailure { e ->
                if (fromCapabilitiesModal) {
                    activeCapabilitiesModal?.setStatusBanner("Reload failed: ${e.message}", isError = true)
                } else {
                    addNotice("Reload failed: ${e.message}", InteractiveTheme::error)
                }
            }
    }

    private fun launchMcpPostReloadConnect(
        connectActive: Boolean,
        fromCapabilitiesModal: Boolean,
    ) {
        activeMcpJob?.cancel()
        if (connectActive) {
            mcpConnecting = true
            headerComponent.invalidate()
            startActivityLocked(S.activityReconnectingMcp)
        }
        activeMcpJob = scope.launch {
            runCatching { session.closeRetiredMcpManagers() }
            val outcome = if (connectActive) {
                runCatching { session.connectMcpServers() }
            } else {
                Result.success(emptyList())
            }
            tui.withRenderLock {
                mcpConnecting = false
                headerComponent.invalidate()
                inspectorPanel.invalidate()
                footerContainer.invalidate()
                editor.setAutocompleteProvider(createAutocompleteProvider())
                if (!isBusyUi()) stopActivityLocked()
                outcome
                    .onSuccess { snaps ->
                        val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
                        val toolsCount = snaps.sumOf { if (it.status == McpConnectionStatus.CONNECTED) it.tools.size else 0 }
                        if (activeCapabilitiesModal != null) {
                            activeCapabilitiesModal?.refresh(
                                banner = S.toastReloadedSheetSummary(session.resources.skills.size, ok, snaps.size),
                                isError = snaps.isNotEmpty() && ok < snaps.size,
                            )
                        } else if (!fromCapabilitiesModal && snaps.isNotEmpty()) {
                            addNotice(S.noticeMcpConnected(ok, snaps.size, toolsCount))
                        }
                    }
                    .onFailure { e ->
                        if (e !is CancellationException) {
                            val msg = S.noticeMcpReconnectFailed(e.message)
                            if (activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.refresh(banner = msg, isError = true)
                            } else {
                                addNotice(msg, InteractiveTheme::error)
                            }
                        }
                    }
                renderEventLocked()
            }
        }
    }

    private fun formatSkillScopeTag(scope: SkillSourceScope): String = when (scope) {
        SkillSourceScope.GLOBAL_SHARED -> S.skillsScopeGlobalShared
        SkillSourceScope.GLOBAL_AGENT -> S.skillsScopeGlobalAgent
        SkillSourceScope.PROJECT_SHARED -> S.skillsScopeProjectShared
        SkillSourceScope.PROJECT_AGENT -> S.skillsScopeProjectAgent
    }

    private fun formatSkillsSummary(includeSkillsList: Boolean): String {
        val dirs = ResourceLoader.skillSearchDirs(session.cwd, session.agentDir, session.fs)
        val skills = session.resources.skills
        val countsByScope = HashMap<SkillSourceScope, Int>()
        val scopeBySkillName = HashMap<String, SkillSourceScope>(skills.size)
        for (sk in skills) {
            val sc = ResourceLoader.resolveSkillScope(sk, session.cwd, session.agentDir, session.fs)
            scopeBySkillName[sk.name] = sc
            countsByScope[sc] = (countsByScope[sc] ?: 0) + 1
        }
        return buildString {
            appendLine(S.noticeSkillsHeader(skills.size))
            appendLine(S.noticeSkillsDirectoriesHeader)
            for (dir in dirs) {
                val scopeTag = formatSkillScopeTag(dir.scope)
                val displayPath = when (dir.scope) {
                    SkillSourceScope.PROJECT_AGENT -> ".pik/skills"
                    SkillSourceScope.PROJECT_SHARED -> ".agents/skills"
                    else -> compactWorkspacePath(dir.path)
                }
                val existsTag = if (dir.exists) S.pathExistsTag else S.pathMissingTag
                val count = countsByScope[dir.scope] ?: 0
                val countPart = if (count > 0) " · $count" else ""
                appendLine("  [$scopeTag] $displayPath ($existsTag$countPart)")
            }
            if (includeSkillsList) {
                if (skills.isEmpty()) {
                    append(S.noticeSkillsNoneHint)
                } else {
                    for (sk in skills) {
                        val sc = scopeBySkillName[sk.name] ?: SkillSourceScope.GLOBAL_AGENT
                        appendLine("  /skill:${sk.name} [${formatSkillScopeTag(sc)}] — ${sk.description}")
                    }
                }
            }
        }.trimEnd()
    }

    private fun handleSkillsSlashCommand(arg: String) {
        val parts = arg.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        when (parts.firstOrNull()?.lowercase()) {
            null -> openCapabilitiesModal(CapabilitiesTab.SKILLS)
            "list", "status" -> addNotice(formatSkillsSummary(includeSkillsList = true))
            "paths", "dirs" -> addNotice(formatSkillsSummary(includeSkillsList = false))
            else -> addNotice(S.noticeSkillsUsage, InteractiveTheme::warning)
        }
    }

    private fun formatMcpPathsSummary(): String {
        val globalRaw = McpConfigLoader.globalConfigPath(session.agentDir, session.fs)
        val projectRaw = McpConfigLoader.projectConfigPath(session.cwd, session.fs)
        val globalExists = runCatching { session.fs.exists(globalRaw) && session.fs.isFile(globalRaw) }.getOrDefault(false)
        val projectExists = runCatching { session.fs.exists(projectRaw) && session.fs.isFile(projectRaw) }.getOrDefault(false)
        val globalTag = if (globalExists) S.pathExistsTag else S.pathMissingTag
        val projectTag = buildString {
            append(if (projectExists) S.pathExistsTag else S.pathMissingTag)
            if (projectExists) {
                append(" · ")
                append(if (session.isProjectTrusted) S.pathTrustedTag else S.pathUntrustedTag)
            }
        }
        return buildString {
            appendLine(S.noticeMcpConfigPathsHeader)
            appendLine("  [${S.noticeMcpGlobalPathLabel}] ${compactWorkspacePath(globalRaw)} ($globalTag)")
            append("  [${S.noticeMcpProjectPathLabel}] .pik/mcp.json ($projectTag)")
            if (session.model.isCliBackend && session.effectiveCliMcpMode() == CliMcpMode.INHERIT) {
                appendLine()
                append("  ${S.noticeMcpCliInheritHint(session.model.provider)}")
            }
        }
    }

    private fun buildCapabilitiesSheetData(): CapabilitiesSheetData {
        val s = S
        val skills = session.resources.skills
        val templates = session.resources.promptTemplates
        val contextFiles = session.resources.contextFiles
        val skillDirs = ResourceLoader.skillSearchDirs(session.cwd, session.agentDir, session.fs)
        val countsByScope = HashMap<SkillSourceScope, Int>()
        val scopeBySkillName = HashMap<String, SkillSourceScope>(skills.size)
        for (sk in skills) {
            val sc = ResourceLoader.resolveSkillScope(sk, session.cwd, session.agentDir, session.fs)
            scopeBySkillName[sk.name] = sc
            countsByScope[sc] = (countsByScope[sc] ?: 0) + 1
        }

        val globalMcpRaw = McpConfigLoader.globalConfigPath(session.agentDir, session.fs)
        val projectMcpRaw = McpConfigLoader.projectConfigPath(session.cwd, session.fs)
        val globalMcpExists = runCatching { session.fs.exists(globalMcpRaw) && session.fs.isFile(globalMcpRaw) }.getOrDefault(false)
        val projectMcpExists = runCatching { session.fs.exists(projectMcpRaw) && session.fs.isFile(projectMcpRaw) }.getOrDefault(false)
        val mcpSnaps = session.mcpManager?.getSnapshots().orEmpty()
        val mcpConnected = mcpSnaps.count { it.status == McpConnectionStatus.CONNECTED }
        val isCliInherit = session.model.isCliBackend && session.effectiveCliMcpMode() == CliMcpMode.INHERIT

        val promptDirs = ResourceLoader.promptTemplateSearchDirs(session.cwd, session.agentDir, session.fs)

        // 1. Overview rows
        val overviewRows = buildList {
            add(CapabilityRow(primary = s.capabilitiesSectionSkillsDirs, secondary = "${skills.size}", isHeader = true))
            val orderedDirs = skillDirs.sortedBy {
                when (it.scope) {
                    SkillSourceScope.GLOBAL_SHARED -> 0
                    SkillSourceScope.GLOBAL_AGENT -> 1
                    SkillSourceScope.PROJECT_SHARED -> 2
                    SkillSourceScope.PROJECT_AGENT -> 3
                }
            }
            for (dir in orderedDirs) {
                val displayPath = when (dir.scope) {
                    SkillSourceScope.PROJECT_AGENT -> ".pik/skills"
                    SkillSourceScope.PROJECT_SHARED -> ".agents/skills"
                    else -> compactWorkspacePath(dir.path)
                }
                val cnt = countsByScope[dir.scope] ?: 0
                val status = buildString {
                    append(if (dir.exists) s.pathExistsTag else s.pathMissingTag)
                    if (cnt > 0) append(" · $cnt")
                }
                add(
                    CapabilityRow(
                        primary = displayPath,
                        secondary = status,
                        badge = "[${formatSkillScopeTag(dir.scope)}]",
                        badgeTone = if (dir.scope == SkillSourceScope.GLOBAL_SHARED) CapabilityTone.ACCENT else CapabilityTone.MUTED,
                        copyPath = dir.path,
                        action = CapabilityRowAction.CopyPath(dir.path),
                        actionHint = s.capabilitiesCopyPathAction,
                    ),
                )
            }

            add(
                CapabilityRow(
                    primary = s.capabilitiesSectionMcpConfigs,
                    secondary = when {
                        isCliInherit -> s.headerMcpPulseCliInherit
                        !session.enableMcp -> "off"
                        else -> "$mcpConnected/${mcpSnaps.size}"
                    },
                    isHeader = true,
                ),
            )
            if (isCliInherit) {
                add(
                    CapabilityRow(
                        primary = s.capabilitiesMcpCliInheritBanner(session.model.provider),
                        badgeTone = CapabilityTone.WARNING,
                        isNotice = true,
                    ),
                )
            } else if (!session.enableMcp) {
                add(
                    CapabilityRow(
                        primary = s.capabilitiesMcpDisabledBanner,
                        badgeTone = CapabilityTone.MUTED,
                        isNotice = true,
                    ),
                )
            }
            add(
                CapabilityRow(
                    primary = compactWorkspacePath(globalMcpRaw),
                    secondary = if (globalMcpExists) s.pathExistsTag else s.pathMissingTag,
                    badge = "[${s.noticeMcpGlobalPathLabel}]",
                    badgeTone = CapabilityTone.ACCENT,
                    copyPath = globalMcpRaw,
                    action = CapabilityRowAction.EditMcpConfig(globalMcpRaw),
                    actionHint = s.capabilitiesEditMcpAction,
                ),
            )
            val projMcpStatus = buildString {
                append(if (projectMcpExists) s.pathExistsTag else s.pathMissingTag)
                if (projectMcpExists) {
                    append(" · ")
                    append(if (session.isProjectTrusted) s.pathTrustedTag else s.pathUntrustedTag)
                }
            }
            add(
                CapabilityRow(
                    primary = ".pik/mcp.json",
                    secondary = projMcpStatus,
                    badge = "[${s.noticeMcpProjectPathLabel}]",
                    badgeTone = if (session.projectTrustBlockedMcp) CapabilityTone.WARNING else CapabilityTone.MUTED,
                    copyPath = projectMcpRaw,
                    action = CapabilityRowAction.CopyPath(projectMcpRaw),
                    actionHint = s.capabilitiesCopyPathAction,
                ),
            )

            add(
                CapabilityRow(
                    primary = s.capabilitiesSectionPromptsDirs,
                    secondary = "${templates.size}",
                    isHeader = true,
                ),
            )
            for ((idx, pair) in promptDirs.withIndex()) {
                val (p, exists) = pair
                val isGlobal = idx == 0
                add(
                    CapabilityRow(
                        primary = if (isGlobal) compactWorkspacePath(p) else ".pik/prompts",
                        secondary = if (exists) s.pathExistsTag else s.pathMissingTag,
                        badge = "[${if (isGlobal) s.noticeMcpGlobalPathLabel else s.noticeMcpProjectPathLabel}]",
                        badgeTone = CapabilityTone.MUTED,
                        copyPath = p,
                        action = CapabilityRowAction.CopyPath(p),
                        actionHint = s.capabilitiesCopyPathAction,
                    ),
                )
            }

            add(
                CapabilityRow(
                    primary = s.capabilitiesSectionContextFiles,
                    secondary = "${contextFiles.size}",
                    isHeader = true,
                ),
            )
            if (contextFiles.isEmpty()) {
                add(CapabilityRow(primary = s.capabilitiesEmptyContext, badgeTone = CapabilityTone.MUTED, isNotice = true))
            } else {
                for (cf in contextFiles) {
                    add(
                        CapabilityRow(
                            primary = compactWorkspacePath(cf.path),
                            copyPath = cf.path,
                            action = CapabilityRowAction.CopyPath(cf.path),
                            actionHint = s.capabilitiesCopyPathAction,
                        ),
                    )
                }
            }
        }

        // 2. Skills tab rows
        val skillsRows = buildList {
            if (skills.isEmpty()) {
                add(CapabilityRow(primary = s.capabilitiesEmptySkills, badgeTone = CapabilityTone.MUTED, isNotice = true))
                for (dir in skillDirs) {
                    val displayPath = when (dir.scope) {
                        SkillSourceScope.PROJECT_AGENT -> ".pik/skills"
                        SkillSourceScope.PROJECT_SHARED -> ".agents/skills"
                        else -> compactWorkspacePath(dir.path)
                    }
                    add(
                        CapabilityRow(
                            primary = displayPath,
                            secondary = if (dir.exists) s.pathExistsTag else s.pathMissingTag,
                            badge = "[${formatSkillScopeTag(dir.scope)}]",
                            badgeTone = if (dir.scope == SkillSourceScope.GLOBAL_SHARED) CapabilityTone.ACCENT else CapabilityTone.MUTED,
                            copyPath = dir.path,
                            action = CapabilityRowAction.CopyPath(dir.path),
                            actionHint = s.capabilitiesCopyPathAction,
                        ),
                    )
                }
            } else {
                for (sk in skills) {
                    val sc = scopeBySkillName[sk.name] ?: SkillSourceScope.GLOBAL_AGENT
                    add(
                        CapabilityRow(
                            primary = sk.name,
                            secondary = sk.description,
                            badge = "[${formatSkillScopeTag(sc)}]",
                            badgeTone = if (sc == SkillSourceScope.GLOBAL_SHARED) CapabilityTone.ACCENT else CapabilityTone.MUTED,
                            copyPath = sk.baseDir,
                            action = CapabilityRowAction.InsertSkill(sk.name),
                            actionHint = s.capabilitiesInsertSkillAction,
                        ),
                    )
                }
            }
        }

        // 3. MCP tab rows
        val mcpRows = buildList {
            if (isCliInherit) {
                add(
                    CapabilityRow(
                        primary = s.capabilitiesMcpCliInheritBanner(session.model.provider),
                        badgeTone = CapabilityTone.WARNING,
                        isNotice = true,
                    ),
                )
            } else if (!session.enableMcp) {
                add(
                    CapabilityRow(
                        primary = s.capabilitiesMcpDisabledBanner,
                        badgeTone = CapabilityTone.MUTED,
                        isNotice = true,
                    ),
                )
            }
            if (session.projectTrustBlockedMcp) {
                add(
                    CapabilityRow(
                        primary = s.capabilitiesUntrustedProjectBanner,
                        badgeTone = CapabilityTone.WARNING,
                        isNotice = true,
                    ),
                )
            }
            if (mcpSnaps.isEmpty()) {
                add(CapabilityRow(primary = s.capabilitiesEmptyMcp, badgeTone = CapabilityTone.MUTED, isNotice = true))
            } else {
                for (snap in mcpSnaps) {
                    val (badge, tone) = when (snap.status) {
                        McpConnectionStatus.CONNECTED -> "●" to CapabilityTone.SUCCESS
                        McpConnectionStatus.CONNECTING -> currentSpinnerGlyph() to CapabilityTone.WARNING
                        McpConnectionStatus.DISCONNECTED -> "○" to CapabilityTone.MUTED
                        else -> "✗" to CapabilityTone.ERROR
                    }
                    val detail = snap.errorMessage ?: "${snap.status.name.lowercase()} · ${S.inspectorToolCount(snap.tools.size).removePrefix("· ")}"
                    add(
                        CapabilityRow(
                            primary = snap.name,
                            secondary = detail,
                            badge = badge,
                            badgeTone = tone,
                            copyPath = globalMcpRaw,
                            action = CapabilityRowAction.ReconnectMcp(snap.name),
                            actionHint = s.capabilitiesReconnectAction,
                        ),
                    )
                }
            }
            add(CapabilityRow(primary = s.capabilitiesSectionMcpConfigs, isHeader = true))
            add(
                CapabilityRow(
                    primary = compactWorkspacePath(globalMcpRaw),
                    secondary = if (globalMcpExists) s.pathExistsTag else s.pathMissingTag,
                    badge = "[${s.noticeMcpGlobalPathLabel}]",
                    badgeTone = CapabilityTone.ACCENT,
                    copyPath = globalMcpRaw,
                    action = CapabilityRowAction.EditMcpConfig(globalMcpRaw),
                    actionHint = s.capabilitiesEditMcpAction,
                ),
            )
            add(
                CapabilityRow(
                    primary = ".pik/mcp.json",
                    secondary = if (projectMcpExists) {
                        "${s.pathExistsTag} · ${if (session.isProjectTrusted) s.pathTrustedTag else s.pathUntrustedTag}"
                    } else {
                        s.pathMissingTag
                    },
                    badge = "[${s.noticeMcpProjectPathLabel}]",
                    badgeTone = if (session.projectTrustBlockedMcp) CapabilityTone.WARNING else CapabilityTone.MUTED,
                    copyPath = projectMcpRaw,
                    action = CapabilityRowAction.CopyPath(projectMcpRaw),
                    actionHint = s.capabilitiesCopyPathAction,
                ),
            )
        }

        // 4. Prompts & Context tab rows
        val promptsContextRows = buildList {
            add(CapabilityRow(primary = s.capabilitiesSectionPromptsDirs, secondary = "${templates.size}", isHeader = true))
            if (templates.isEmpty()) {
                add(CapabilityRow(primary = s.capabilitiesEmptyPrompts, badgeTone = CapabilityTone.MUTED, isNotice = true))
            } else {
                for (tpl in templates) {
                    add(
                        CapabilityRow(
                            primary = "/${tpl.name}",
                            secondary = tpl.description,
                            copyPath = tpl.filePath,
                            action = CapabilityRowAction.InsertPrompt(tpl.name),
                            actionHint = s.capabilitiesInsertPromptAction,
                        ),
                    )
                }
            }
            add(CapabilityRow(primary = s.capabilitiesSectionContextFiles, secondary = "${contextFiles.size}", isHeader = true))
            if (contextFiles.isEmpty()) {
                add(CapabilityRow(primary = s.capabilitiesEmptyContext, badgeTone = CapabilityTone.MUTED, isNotice = true))
            } else {
                for (cf in contextFiles) {
                    add(
                        CapabilityRow(
                            primary = compactWorkspacePath(cf.path),
                            copyPath = cf.path,
                            action = CapabilityRowAction.CopyPath(cf.path),
                            actionHint = s.capabilitiesCopyPathAction,
                        ),
                    )
                }
            }
        }

        return CapabilitiesSheetData(
            skillsCount = skills.size,
            mcpConnected = mcpConnected,
            mcpTotal = mcpSnaps.size,
            promptsCount = templates.size,
            contextCount = contextFiles.size,
            globalMcpPath = globalMcpRaw,
            overviewRows = overviewRows,
            skillsRows = skillsRows,
            mcpRows = mcpRows,
            promptsContextRows = promptsContextRows,
        )
    }

    private fun openCapabilitiesModal(initialTab: CapabilitiesTab = CapabilitiesTab.OVERVIEW) {
        val modal = CapabilitiesModal(
            initialTab = initialTab,
            dataProvider = ::buildCapabilitiesSheetData,
            keybindings = keybindings,
            maxVisibleRowsProvider = { (terminal.rows - 11).coerceIn(5, 16) },
            onAction = { act ->
                when (act) {
                    is CapabilityRowAction.CopyPath -> copyPathWithFeedback(act.path, inCapabilitiesModal = true)
                    is CapabilityRowAction.EditMcpConfig -> launchExternalEditorForMcpConfig(act.path)
                    is CapabilityRowAction.InsertSkill -> {
                        closeOverlay()
                        editor.setText("/skill:${act.name} ")
                        tui.renderNow()
                    }
                    is CapabilityRowAction.InsertPrompt -> {
                        closeOverlay()
                        editor.setText("/${act.name} ")
                        tui.renderNow()
                    }
                    is CapabilityRowAction.ReconnectMcp -> {
                        reconnectMcpServerAsync(act.serverName, fromCapabilitiesModal = true)
                    }
                }
            },
            onEditGlobalMcp = {
                val globalPath = McpConfigLoader.globalConfigPath(session.agentDir, session.fs)
                launchExternalEditorForMcpConfig(globalPath)
            },
            onReload = {
                performHotReload(fromCapabilitiesModal = true)
                tui.renderNow()
            },
            onCopyPath = { path -> copyPathWithFeedback(path, inCapabilitiesModal = true) },
            onClose = {
                closeOverlay()
                tui.renderNow()
            },
        )
        showModalComponent(
            title = S.capabilitiesTitle,
            content = modal,
            titleRightProvider = { InteractiveTheme.muted("/env") },
            widthPercent = if (isSplitActive(terminal.columns)) 76 else 88,
            maxWidth = 96,
        )
        activeCapabilitiesModal = modal
    }

    private fun copyPathWithFeedback(path: String, inCapabilitiesModal: Boolean) {
        val compact = compactWorkspacePath(path)
        val ok = copyTextToClipboardAndOsc52(path)
        val msg = if (ok) S.toastCopiedPath(compact) else S.toastCopyFailed
        if (inCapabilitiesModal && activeCapabilitiesModal != null) {
            activeCapabilitiesModal?.setStatusBanner(msg, isError = !ok)
            tui.renderNow()
        } else {
            showToast(msg, if (ok) InteractiveTheme::success else InteractiveTheme::warning)
            tui.renderNow()
        }
    }

    private fun launchExternalEditorForMcpConfig(configPath: String) {
        if (externalEditorRunning) return
        if (isBusyUi()) {
            val msg = "Cannot launch external editor while busy."
            if (activeCapabilitiesModal != null) {
                activeCapabilitiesModal?.setStatusBanner(msg, isError = true)
            } else {
                showToast(msg, InteractiveTheme::warning)
            }
            tui.renderNow()
            return
        }
        externalEditorRunning = true
        val existedBefore = runCatching { session.fs.exists(configPath) && session.fs.isFile(configPath) }.getOrDefault(false)
        val existingRaw = if (existedBefore) {
            runCatching { session.fs.readText(configPath) }.getOrDefault("")
        } else {
            ""
        }
        val initialContent = existingRaw.ifBlank { "{\n  \"mcpServers\": {\n  }\n}\n" }
        val useDefaultJsonEditor = options.externalEditor === ::defaultExternalMarkdownEditor
        scope.launch {
            try {
                tui.stop()
                var launchError: String? = null
                val edited = try {
                    if (useDefaultJsonEditor) {
                        openExternalEditor(initialContent, extension = ".json")
                    } else {
                        options.externalEditor(initialContent)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExternalEditorException) {
                    launchError = e.message ?: "External editor failed"
                    null
                } catch (e: Throwable) {
                    launchError = e.message ?: e::class.simpleName ?: "External editor failed"
                    null
                }
                if (!isActive) return@launch
                tui.start()
                tui.withRenderLock {
                    when {
                        launchError != null -> {
                            val errMsg = S.toastExternalEditorError(launchError)
                            if (activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.setStatusBanner(errMsg, isError = true)
                            } else {
                                showToast(errMsg, InteractiveTheme::error)
                            }
                        }
                        edited == null -> {
                            if (activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.setStatusBanner(S.toastExternalEditorCancelled, isError = false)
                            } else {
                                showToast(S.toastExternalEditorCancelled)
                            }
                        }
                        existedBefore && edited.trim() == existingRaw.trim() -> {
                            if (activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.setStatusBanner(S.toastMcpConfigUnchanged, isError = false)
                            } else {
                                showToast(S.toastMcpConfigUnchanged)
                            }
                        }
                        else -> {
                            val cleaned = edited.removePrefix("\uFEFF").trim()
                            val parsedObj = runCatching {
                                PikAiJson.parseToJsonElement(cleaned) as? JsonObject
                            }
                            val jsonObj = parsedObj.getOrNull()
                            if (parsedObj.isFailure || jsonObj == null) {
                                val errMsg = S.toastMcpConfigInvalidJson(parsedObj.exceptionOrNull()?.message)
                                if (activeCapabilitiesModal != null) {
                                    activeCapabilitiesModal?.setStatusBanner(errMsg, isError = true)
                                } else {
                                    showToast(errMsg, InteractiveTheme::error)
                                }
                            } else {
                                val saveOutcome = runCatching {
                                    session.fs.writePrivateText(configPath, edited.trimEnd('\r', '\n') + "\n")
                                }
                                saveOutcome
                                    .onSuccess {
                                        val savedMsg = S.toastMcpConfigSavedReloading(compactWorkspacePath(configPath))
                                        if (activeCapabilitiesModal != null) {
                                            activeCapabilitiesModal?.refresh(banner = savedMsg, isError = false)
                                        } else {
                                            showToast(savedMsg, InteractiveTheme::success)
                                        }
                                        performHotReload(fromCapabilitiesModal = activeCapabilitiesModal != null)
                                    }
                                    .onFailure { err ->
                                        val errMsg = "Failed to save mcp.json: ${err.message}"
                                        if (activeCapabilitiesModal != null) {
                                            activeCapabilitiesModal?.setStatusBanner(errMsg, isError = true)
                                        } else {
                                            showToast(errMsg, InteractiveTheme::error)
                                        }
                                    }
                            }
                        }
                    }
                    tui.renderNow(force = true)
                }
            } finally {
                externalEditorRunning = false
            }
        }
    }

    private fun reconnectMcpServerAsync(target: String?, fromCapabilitiesModal: Boolean) {
        if (!session.enableMcp) {
            if (fromCapabilitiesModal) {
                activeCapabilitiesModal?.setStatusBanner(S.capabilitiesMcpDisabledBanner, isError = true)
                tui.renderNow()
            } else {
                addNotice("${S.noticeMcpDisabled}\n${formatMcpPathsSummary()}")
            }
            return
        }
        if (isBusyUi()) {
            if (fromCapabilitiesModal) {
                activeCapabilitiesModal?.setStatusBanner(S.noticeMcpReconnectBusy, isError = true)
                tui.renderNow()
            } else {
                showToast(S.noticeMcpReconnectBusy, InteractiveTheme::warning)
            }
            return
        }
        activeMcpJob?.cancel()
        mcpConnecting = true
        headerComponent.invalidate()
        startActivityLocked(S.activityReconnectingMcp)
        activeCapabilitiesModal?.setStatusBanner(S.activityReconnectingMcp, isError = false)
        tui.renderNow()
        activeMcpJob = scope.launch {
            if (target != null) {
                val reloadDiag = mutableListOf<String>()
                val currentMgr = session.mcpManager
                if (currentMgr == null || target !in currentMgr.getConfiguredServers()) {
                    runCatching { session.reloadMcpServers(connect = false) }
                        .onSuccess { reloadDiag += it.diagnostics }
                }
                val mgrAfter = session.mcpManager
                val outcome = if (mgrAfter == null) {
                    Result.failure(IllegalStateException(S.noticeMcpNoneConfigured))
                } else {
                    runCatching { mgrAfter.connectServer(target) }
                }
                tui.withRenderLock {
                    mcpConnecting = false
                    headerComponent.invalidate()
                    inspectorPanel.invalidate()
                    footerContainer.invalidate()
                    editor.setAutocompleteProvider(createAutocompleteProvider())
                    outcome
                        .onSuccess { snap ->
                            session.refreshMcpTools()
                            val msg = S.noticeMcpReconnectedOne(target, snap.status.name.lowercase(), snap.tools.size)
                            if (fromCapabilitiesModal && activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.refresh(
                                    banner = msg,
                                    isError = snap.status != McpConnectionStatus.CONNECTED,
                                )
                            } else {
                                for (d in reloadDiag) addNotice(d, InteractiveTheme::warning)
                                addNotice(msg)
                            }
                        }
                        .onFailure { e ->
                            val msg = S.noticeMcpReconnectFailed(e.message)
                            if (fromCapabilitiesModal && activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.refresh(banner = msg, isError = true)
                            } else {
                                for (d in reloadDiag) addNotice(d, InteractiveTheme::warning)
                                addNotice(msg, InteractiveTheme::error)
                            }
                        }
                    if (!isBusyUi()) stopActivityLocked()
                    tui.renderNow()
                }
            } else {
                val outcome = runCatching { session.reloadMcpServers(connect = true, forceReconnect = true) }
                tui.withRenderLock {
                    mcpConnecting = false
                    headerComponent.invalidate()
                    inspectorPanel.invalidate()
                    footerContainer.invalidate()
                    editor.setAutocompleteProvider(createAutocompleteProvider())
                    outcome
                        .onSuccess { res ->
                            if (fromCapabilitiesModal && activeCapabilitiesModal != null) {
                                val ok = res.snapshots.count { it.status == McpConnectionStatus.CONNECTED }
                                activeCapabilitiesModal?.refresh(
                                    banner = S.noticeMcpReconnectedAll(ok, res.snapshots.size),
                                    isError = res.snapshots.isNotEmpty() && ok < res.snapshots.size,
                                )
                            } else {
                                for (d in res.diagnostics) addNotice(d, InteractiveTheme::warning)
                                if (res.snapshots.isEmpty()) {
                                    addNotice("${S.noticeMcpNoneConfigured}\n${formatMcpPathsSummary()}\n${S.noticeMcpAddReloadHint}")
                                } else {
                                    val ok = res.snapshots.count { it.status == McpConnectionStatus.CONNECTED }
                                    addNotice(S.noticeMcpReconnectedAll(ok, res.snapshots.size))
                                }
                            }
                        }
                        .onFailure { e ->
                            val msg = S.noticeMcpReconnectFailed(e.message)
                            if (fromCapabilitiesModal && activeCapabilitiesModal != null) {
                                activeCapabilitiesModal?.refresh(banner = msg, isError = true)
                            } else {
                                addNotice(msg, InteractiveTheme::error)
                            }
                        }
                    if (!isBusyUi()) stopActivityLocked()
                    tui.renderNow()
                }
            }
        }
    }

    private fun handleMcpSlashCommand(arg: String) {
        val parts = arg.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        when (parts.firstOrNull()?.lowercase()) {
            null -> openCapabilitiesModal(CapabilitiesTab.MCP)
            "paths" -> addNotice("${formatMcpPathsSummary()}\n${S.noticeMcpAddReloadHint}")
            "status", "list" -> {
                if (!session.enableMcp) {
                    addNotice("${S.noticeMcpDisabled}\n${formatMcpPathsSummary()}")
                    return
                }
                val snaps = session.mcpManager?.getSnapshots().orEmpty()
                if (snaps.isEmpty()) {
                    addNotice("${S.noticeMcpNoneConfigured}\n${formatMcpPathsSummary()}\n${S.noticeMcpAddReloadHint}")
                } else {
                    val summary = snaps.joinToString("\n") { s ->
                        val err = s.errorMessage?.let { " — $it" }.orEmpty()
                        "  ${s.name} [${s.status.name.lowercase()}] (${S.inspectorToolCount(s.tools.size).removePrefix("· ")})$err"
                    }
                    addNotice("${S.noticeMcpServersHeader}\n$summary\n${formatMcpPathsSummary()}")
                }
            }
            "reconnect" -> reconnectMcpServerAsync(parts.getOrNull(1), fromCapabilitiesModal = false)
            else -> addNotice(S.noticeMcpUsage, InteractiveTheme::warning)
        }
    }

    private fun recordLastLoopTemplate(spec: String?) {
        val clean = spec?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (session.settingsManager.setLoopLastTemplate(clean)) {
            scheduleSettingsSave()
        }
    }

    private fun markdownRoleMap(discoveredRoles: List<RoleEntry>): Map<String, dev.pik.coding.loop.RoleSpec> {
        val out = LinkedHashMap<String, dev.pik.coding.loop.RoleSpec>(discoveredRoles.size)
        for (entry in discoveredRoles) {
            if (entry.source == RoleSource.GLOBAL || entry.source == RoleSource.PROJECT) {
                out[entry.spec.id] = entry.spec
            }
        }
        return out
    }

    private fun isTemplateResolvableForPicker(spec: String): Boolean = runCatching {
        val loaded = LoopPlanLoader.resolve(
            spec = spec,
            goal = "",
            cwd = session.cwd,
            agentDir = session.agentDir,
            projectTrusted = session.isProjectTrusted,
            defaultModelSpec = "${session.model.provider}/${session.model.id}",
            fs = session.fs,
            preloadedRoles = emptyMap(),
        )
        !loaded.fromProjectConfig || session.isProjectTrusted
    }.getOrDefault(false)

    private fun buildLoopTemplatePickerItems(
        templates: List<LoopPresetInfo>,
        lastTemplate: String?,
    ): List<SelectItem> {
        val cleanLast = lastTemplate?.trim()?.takeIf { it.isNotEmpty() }
        val lastLooksLikePath = cleanLast != null && (
            '/' in cleanLast || '\\' in cleanLast || cleanLast.endsWith(".json", ignoreCase = true)
            )
        val tagged = templates.map { t ->
            val isLast = cleanLast != null && (
                t.id.equals(cleanLast, ignoreCase = true) ||
                    (lastLooksLikePath && LoopPlanLoader.sameNormalizedPath(t.description, cleanLast, session.fs))
                )
            val displayName = S.loopPresetName(t.id, t.name)
            SelectItem(
                value = t.id,
                label = if (isLast) "$displayName ${S.loopLastUsedBadge}" else displayName,
                description = S.loopPresetDesc(t.id, t.description),
            ) to isLast
        }
        val out = ArrayList<SelectItem>(tagged.size + 1)
        val matched = tagged.firstOrNull { it.second }
        if (matched != null) {
            out += matched.first
            for ((item, isLast) in tagged) {
                if (!isLast) out += item
            }
        } else {
            if (cleanLast != null && isTemplateResolvableForPicker(cleanLast)) {
                val displayName = cleanLast
                    .replace('\\', '/')
                    .substringAfterLast('/')
                    .removeSuffix(".json")
                    .ifBlank { cleanLast }
                out += SelectItem(
                    value = cleanLast,
                    label = "$displayName ${S.loopLastUsedBadge}",
                    description = cleanLast,
                )
            }
            for ((item, _) in tagged) {
                out += item
            }
        }
        return out
    }

    private fun openLoopStudioModal(
        initialSpec: String? = null,
        initialGoal: String = "",
        initialAiDraftPrompt: String? = null,
    ) {
        val discoveredRoles = LoopRoleStore.discoverAll(
            cwd = session.cwd,
            agentDir = session.agentDir,
            projectTrusted = session.isProjectTrusted,
            fs = session.fs,
        )
        val preloadedMarkdownRoles = markdownRoleMap(discoveredRoles)
        val defaultModelSpec = "${session.model.provider}/${session.model.id}"
        var restoredFromLastTemplateName: String? = null
        val initialDraft = if (!initialSpec.isNullOrBlank()) {
            runCatching {
                val loaded = LoopPlanLoader.resolve(
                    spec = initialSpec,
                    goal = initialGoal,
                    cwd = session.cwd,
                    agentDir = session.agentDir,
                    projectTrusted = session.isProjectTrusted,
                    defaultModelSpec = defaultModelSpec,
                    fs = session.fs,
                    preloadedRoles = preloadedMarkdownRoles,
                )
                val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                    spec = initialSpec,
                    loaded = loaded,
                    cwd = session.cwd,
                    agentDir = session.agentDir,
                    fs = session.fs,
                )
                if (!loaded.fromProjectConfig || session.isProjectTrusted) {
                    recordLastLoopTemplate(canonicalSpec)
                }
                LoopStudioDraft.fromPlan(
                    plan = loaded.plan,
                    discoveredRoles = discoveredRoles,
                    fromProjectConfig = loaded.fromProjectConfig,
                    templateSpec = canonicalSpec,
                )
            }.getOrElse { err ->
                showToast(S.loopLoadTemplateFailed(initialSpec, err.message), InteractiveTheme::warning)
                LoopStudioDraft.defaultStarter(discoveredRoles, initialGoal)
            }
        } else {
            val rememberedSpec = session.settingsManager.getLoopLastTemplate()
            if (!rememberedSpec.isNullOrBlank()) {
                runCatching {
                    val loaded = LoopPlanLoader.resolve(
                        spec = rememberedSpec,
                        goal = initialGoal,
                        cwd = session.cwd,
                        agentDir = session.agentDir,
                        projectTrusted = session.isProjectTrusted,
                        defaultModelSpec = defaultModelSpec,
                        fs = session.fs,
                        preloadedRoles = preloadedMarkdownRoles,
                    )
                    if (loaded.fromProjectConfig && !session.isProjectTrusted) {
                        throw LoopSecurityException(
                            "Refusing to auto-load untrusted project loop plan '$rememberedSpec'",
                        )
                    }
                    val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                        spec = rememberedSpec,
                        loaded = loaded,
                        cwd = session.cwd,
                        agentDir = session.agentDir,
                        fs = session.fs,
                    )
                    val restoredDraft = LoopStudioDraft.fromPlan(
                        plan = loaded.plan,
                        discoveredRoles = discoveredRoles,
                        fromProjectConfig = loaded.fromProjectConfig,
                        templateSpec = canonicalSpec,
                    )
                    restoredFromLastTemplateName = restoredDraft.effectiveDisplayName()
                    restoredDraft
                }.getOrElse {
                    if (LoopLegacyMigration.isRemovedLegacyPresetSpec(rememberedSpec)) {
                        if (session.settingsManager.setLoopLastTemplate(null)) {
                            scheduleSettingsSave()
                        }
                    }
                    LoopStudioDraft.defaultStarter(discoveredRoles, initialGoal)
                }
            } else {
                LoopStudioDraft.defaultStarter(discoveredRoles, initialGoal)
            }
        }

        lateinit var studioModal: LoopStudioModal

        fun showStudio() {
            showModalComponent(
                title = S.loopStudioTitle,
                content = studioModal,
                widthPercent = 94,
                maxWidth = 128,
                titleRightProvider = { studioModal.titleRightText() },
            )
            tui.renderNow()
        }

        fun cancelAiDraftJob(notifyModal: Boolean) {
            val job = activeLoopAiDraftJob
            activeLoopAiDraftJob = null
            job?.cancel()
            if (notifyModal && studioModal.isAiDrafting()) {
                studioModal.onAiDraftCancelled()
                tui.renderNow()
            }
        }

        fun launchAiDraft(prompt: String, currentDraft: LoopStudioDraft) {
            cancelAiDraftJob(notifyModal = false)
            val workspaceEntries = LoopPlanAiDrafter.collectWorkspaceEntries(session.cwd, session.fs)
            val availableModels = LoopPlanAiDrafter.collectAvailableModelSpecs(session)
            val defaultModelSpec = "${session.model.provider}/${session.model.id}"
            val completer = LoopPlanAiDrafter.completerForSession(session)

            var lastRenderAt = 0L
            val job = scope.launch {
                try {
                    val outcome = LoopPlanAiDrafter.draft(
                        request = LoopAiDraftRequest(
                            prompt = prompt,
                            availableRoles = currentDraft.orderedRolesForDisplay(),
                            availableModels = availableModels,
                            defaultModelSpec = defaultModelSpec,
                            workspaceEntries = workspaceEntries,
                            currentPlan = currentDraft.toLoopPlan(pruneUnusedRoles = true),
                            cwd = session.cwd,
                            projectTrusted = session.isProjectTrusted,
                            fs = session.fs,
                            onProgress = { progress ->
                                tui.withRenderLock {
                                    studioModal.updateAiDraftProgress(progress)
                                }
                                val now = currentTimeMillis()
                                if (now - lastRenderAt >= 80L) {
                                    lastRenderAt = now
                                    tui.renderNow()
                                }
                            },
                        ),
                        completer = completer,
                    )
                    tui.withRenderLock {
                        studioModal.onAiDraftCompleted(
                            plan = outcome.plan,
                            prompt = prompt,
                            aiGeneratedRoleIds = outcome.aiGeneratedRoleIds,
                            repaired = outcome.repaired,
                            warnings = outcome.warnings,
                        )
                    }
                    tui.renderNow()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    tui.withRenderLock {
                        studioModal.onAiDraftFailed(e.message ?: e::class.simpleName.orEmpty())
                    }
                    tui.renderNow()
                } finally {
                    activeLoopAiDraftJob = null
                }
            }
            activeLoopAiDraftJob = job
        }

        fun openMultilineEditor(
            title: String,
            prompt: String,
            initial: String,
            onDone: (String) -> Unit,
            onReturnTo: () -> Unit,
        ) {
            val modal = MultilineEditorModal(
                prompt = prompt,
                initialValue = initial,
                maxVisibleRowsProvider = { (terminal.rows - 10).coerceIn(6, 18) },
                keybindings = keybindings,
                scope = scope,
                onSubmit = { text ->
                    closeOverlay()
                    onDone(text)
                    onReturnTo()
                },
                onCancel = {
                    closeOverlay()
                    onReturnTo()
                },
            )
            showModalComponent(title, modal, widthPercent = 86, maxWidth = 104)
            tui.renderNow()
        }

        fun openRoleEditor(entry: RoleEntry?, isNew: Boolean, onDone: (RoleEntry) -> Unit) {
            lateinit var roleModal: LoopRoleEditorModal
            fun showRoleModal() {
                val title = if (isNew) S.loopNewRoleTitle else S.loopEditRoleTitle(entry?.spec?.id.orEmpty())
                showModalComponent(title, roleModal, widthPercent = 80, maxWidth = 96)
                tui.renderNow()
            }
            roleModal = LoopRoleEditorModal(
                initialEntry = entry,
                isNew = isNew,
                projectTrusted = session.isProjectTrusted,
                keybindings = keybindings,
                onPickModel = { currentModel, apply ->
                    val allModels = session.modelRegistry.getAll()
                    val items = buildList {
                        add(SelectItem("", S.loopInheritModelLabel, S.loopInheritModelDesc))
                        for (m in allModels) {
                            val spec = "${m.provider}/${m.id}"
                            add(SelectItem(spec, spec, m.name))
                        }
                    }
                    val picker = FilterableSelectModal(
                        items = items,
                        maxVisible = 10,
                        keybindings = keybindings,
                        placeholder = S.loopPickModelPlaceholder(currentModel ?: S.defaultTag),
                        onSelect = { item ->
                            closeOverlay()
                            apply(item.value.takeIf { it.isNotBlank() })
                            showRoleModal()
                        },
                        onCancel = {
                            closeOverlay()
                            showRoleModal()
                        },
                        maxVisibleProvider = { (terminal.rows - 10).coerceIn(3, 12) },
                    )
                    closeOverlay()
                    showModalComponent(S.loopPickModelTitle, picker, widthPercent = 76, maxWidth = 90)
                    tui.renderNow()
                },
                onEditSystemPrompt = { currentPrompt, apply ->
                    closeOverlay()
                    openMultilineEditor(
                        title = S.loopEditRolePromptTitle,
                        prompt = S.loopEditRolePromptHint,
                        initial = currentPrompt,
                        onDone = apply,
                        onReturnTo = ::showRoleModal,
                    )
                },
                onSave = { res ->
                    closeOverlay()
                    val persistedEntry = when (res.saveScope) {
                        RoleSaveScope.INLINE -> RoleEntry(spec = res.spec, source = RoleSource.PLAN_INLINE)
                        RoleSaveScope.GLOBAL -> runCatching {
                            val path = LoopRoleStore.saveRole(
                                spec = res.spec,
                                toProject = false,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                fs = session.fs,
                            )
                            RoleEntry(spec = res.spec, source = RoleSource.GLOBAL, sourcePath = path)
                        }.getOrElse { err ->
                            showToast(S.loopSaveGlobalRoleFailed(err.message), InteractiveTheme::error)
                            RoleEntry(spec = res.spec, source = RoleSource.PLAN_INLINE)
                        }
                        RoleSaveScope.PROJECT -> runCatching {
                            val path = LoopRoleStore.saveRole(
                                spec = res.spec,
                                toProject = true,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                fs = session.fs,
                            )
                            RoleEntry(spec = res.spec, source = RoleSource.PROJECT, sourcePath = path)
                        }.getOrElse { err ->
                            showToast(S.loopSaveProjectRoleFailed(err.message), InteractiveTheme::error)
                            RoleEntry(spec = res.spec, source = RoleSource.PLAN_INLINE)
                        }
                    }
                    onDone(persistedEntry)
                    showStudio()
                },
                onCancel = {
                    closeOverlay()
                    showStudio()
                },
            )
            closeOverlay()
            showRoleModal()
        }

        studioModal = LoopStudioModal(
            initialDraft = initialDraft,
            cwd = session.cwd,
            projectTrusted = session.isProjectTrusted,
            fs = session.fs,
            keybindings = keybindings,
            viewportHeightProvider = { (terminal.rows - 4).coerceIn(16, 40) },
            onRequestAiDraft = { prompt, currentDraft ->
                launchAiDraft(prompt, currentDraft)
            },
            onCancelAiDraft = {
                cancelAiDraftJob(notifyModal = true)
            },
            onExpandAiDraftPrompt = { current, apply ->
                closeOverlay()
                openMultilineEditor(
                    title = S.loopExpandAiDraftTitle,
                    prompt = S.loopExpandAiDraftPrompt,
                    initial = current,
                    onDone = apply,
                    onReturnTo = ::showStudio,
                )
            },
            onCreateRole = { onDone ->
                openRoleEditor(entry = null, isNew = true, onDone = onDone)
            },
            onEditRole = { entry, onDone ->
                openRoleEditor(entry = entry, isNew = false, onDone = onDone)
            },
            onDeleteRole = { entry, onDone ->
                if (entry.source == RoleSource.PROJECT || entry.source == RoleSource.GLOBAL) {
                    runCatching {
                        LoopRoleStore.deleteRole(
                            roleId = entry.spec.id,
                            fromProject = entry.source == RoleSource.PROJECT,
                            cwd = session.cwd,
                            agentDir = session.agentDir,
                            projectTrusted = session.isProjectTrusted,
                            fs = session.fs,
                        )
                    }.onFailure { err ->
                        showToast(S.loopDeleteRoleFailed(err.message), InteractiveTheme::warning)
                    }
                }
                onDone(true)
            },
            onBatchSaveAiRoles = { aiRoles, onDone ->
                val scopeItems = buildList {
                    add(SelectItem("global", S.loopBatchSaveGlobalLabel, S.loopBatchSaveGlobalDesc(aiRoles.size)))
                    if (session.isProjectTrusted) {
                        add(SelectItem("project", S.loopBatchSaveProjectLabel, S.loopBatchSaveProjectDesc(aiRoles.size)))
                    }
                }
                val picker = FilterableSelectModal(
                    items = scopeItems,
                    maxVisible = 5,
                    keybindings = keybindings,
                    placeholder = S.loopBatchSavePlaceholder(aiRoles.size),
                    onSelect = { item ->
                        closeOverlay()
                        val toProject = item.value == "project"
                        runCatching {
                            val specs = aiRoles.map { it.spec }
                            val paths = LoopRoleStore.saveRolesBatch(
                                specs = specs,
                                toProject = toProject,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                fs = session.fs,
                            )
                            val pathMap = specs.mapIndexed { idx, s -> s.id to (paths.getOrNull(idx) ?: "") }.toMap()
                            val src = if (toProject) RoleSource.PROJECT else RoleSource.GLOBAL
                            onDone(src, pathMap)
                            showToast(S.loopBatchSaveSuccess(paths.size), InteractiveTheme::success)
                        }.onFailure { err ->
                            showToast(S.loopBatchSaveFailed(err.message), InteractiveTheme::error)
                        }
                        showStudio()
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showModalComponent(S.loopBatchSaveTitle(aiRoles.size), picker, widthPercent = 72, maxWidth = 88)
                tui.renderNow()
            },
            onEditNode = { node, roles, onDone ->
                lateinit var nodeModal: LoopNodeEditorModal
                fun showNodeModal() {
                    showModalComponent(S.loopEditNodeTitle(node.id), nodeModal, widthPercent = 82, maxWidth = 98)
                    tui.renderNow()
                }
                nodeModal = LoopNodeEditorModal(
                    initialNode = node,
                    availableRoles = roles,
                    keybindings = keybindings,
                    onEditPromptMultiline = { currentPrompt, apply ->
                        closeOverlay()
                        openMultilineEditor(
                            title = S.loopEditStepPromptTitle(node.id),
                            prompt = S.loopEditStepPromptHint,
                            initial = currentPrompt,
                            onDone = apply,
                            onReturnTo = ::showNodeModal,
                        )
                    },
                    onSave = { updated ->
                        closeOverlay()
                        onDone(updated)
                        showStudio()
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showNodeModal()
            },
            onOpenTemplatePicker = { onLoaded ->
                val templates = LoopPlanLoader.listAvailableTemplates(
                    cwd = session.cwd,
                    agentDir = session.agentDir,
                    projectTrusted = session.isProjectTrusted,
                    fs = session.fs,
                )
                val items = buildLoopTemplatePickerItems(
                    templates = templates,
                    lastTemplate = session.settingsManager.getLoopLastTemplate(),
                )
                val picker = FilterableSelectModal(
                    items = items,
                    maxVisible = 10,
                    keybindings = keybindings,
                    placeholder = S.loopTemplatePickerPlaceholder,
                    onSelect = { item ->
                        closeOverlay()
                        runCatching {
                            val latestRoles = LoopRoleStore.discoverAll(
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                fs = session.fs,
                            )
                            val loaded = LoopPlanLoader.resolve(
                                spec = item.value,
                                goal = studioModal.currentDraft().goal,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                defaultModelSpec = "${session.model.provider}/${session.model.id}",
                                fs = session.fs,
                                preloadedRoles = markdownRoleMap(latestRoles),
                            )
                            val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                                spec = item.value,
                                loaded = loaded,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                fs = session.fs,
                            )
                            if (!loaded.fromProjectConfig || session.isProjectTrusted) {
                                recordLastLoopTemplate(canonicalSpec)
                            }
                            onLoaded(
                                LoopStudioDraft.fromPlan(
                                    plan = loaded.plan,
                                    discoveredRoles = latestRoles,
                                    fromProjectConfig = loaded.fromProjectConfig,
                                    templateSpec = canonicalSpec,
                                ),
                            )
                        }.onFailure { err ->
                            showToast(S.loopLoadFailed(err.message), InteractiveTheme::error)
                        }
                        showStudio()
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                    maxVisibleProvider = { (terminal.rows - 10).coerceIn(3, 12) },
                )
                closeOverlay()
                showModalComponent(S.loopTemplatePickerTitle, picker, widthPercent = 76, maxWidth = 92)
                tui.renderNow()
            },
            onOpenNarrowAiDraftInput = { initPrompt, onSubmit ->
                val inputModal = TextInputModal(
                    prompt = S.loopNarrowAiDraftPrompt,
                    placeholder = S.loopNarrowAiDraftPlaceholder,
                    initialValue = initPrompt,
                    keybindings = keybindings,
                    onSubmit = { text ->
                        closeOverlay()
                        showStudio()
                        onSubmit(text)
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showModalComponent(S.loopNarrowAiDraftTitle, inputModal, widthPercent = 82, maxWidth = 90)
                tui.renderNow()
            },
            onSavePlan = { currentDraft, _ ->
                val idModal = TextInputModal(
                    prompt = S.loopSavePlanIdPrompt,
                    placeholder = S.loopSavePlanIdPlaceholder,
                    initialValue = currentDraft.planId,
                    keybindings = keybindings,
                    onSubmit = { rawId ->
                        val cleanId = LoopStudioDraft.sanitizeIdSegment(rawId, currentDraft.planId)
                        closeOverlay()
                        val scopeItems = buildList {
                            add(SelectItem("global", S.loopSavePlanGlobalLabel(cleanId), S.loopSavePlanGlobalDesc))
                            if (session.isProjectTrusted) {
                                add(SelectItem("project", S.loopSavePlanProjectLabel(cleanId), S.loopSavePlanProjectDesc))
                            }
                        }
                        val scopePicker = FilterableSelectModal(
                            items = scopeItems,
                            maxVisible = 4,
                            keybindings = keybindings,
                            placeholder = S.loopSavePlanScopePlaceholder,
                            onSelect = { item ->
                                closeOverlay()
                                val toProject = item.value == "project"
                                val preparedDraft = currentDraft.prepareForSave(cleanId)
                                val planToSave = preparedDraft.toLoopPlan(pruneUnusedRoles = true)
                                runCatching {
                                    val path = LoopRoleStore.savePlanJson(
                                        plan = planToSave,
                                        toProject = toProject,
                                        cwd = session.cwd,
                                        agentDir = session.agentDir,
                                        projectTrusted = session.isProjectTrusted,
                                        fs = session.fs,
                                    )
                                    val savedSpec = LoopPlanLoader.canonicalSavedPlanSpec(
                                        planId = cleanId,
                                        savedPath = path,
                                        toProject = toProject,
                                        cwd = session.cwd,
                                        fs = session.fs,
                                    )
                                    recordLastLoopTemplate(savedSpec)
                                    studioModal.markPlanSaved(
                                        savedPath = path,
                                        planId = preparedDraft.planId,
                                        planName = preparedDraft.planName,
                                        description = preparedDraft.description,
                                        fromProjectConfig = toProject,
                                        templateSpec = savedSpec,
                                    )
                                    showToast(S.loopSavePlanSuccess(path), InteractiveTheme::success)
                                }.onFailure { err ->
                                    showToast(S.loopSavePlanFailed(err.message), InteractiveTheme::error)
                                }
                                showStudio()
                            },
                            onCancel = {
                                closeOverlay()
                                showStudio()
                            },
                        )
                        showModalComponent(S.loopSavePlanScopeTitle, scopePicker, widthPercent = 72, maxWidth = 86)
                        tui.renderNow()
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showModalComponent(S.loopSavePlanIdTitle, idModal, widthPercent = 70, maxWidth = 84)
                tui.renderNow()
            },
            onQuickSaveInPlace = { currentDraft, _ ->
                val targetPath = currentDraft.sourcePath?.trim()?.takeIf { it.isNotEmpty() }
                if (targetPath == null) {
                    false
                } else if (currentDraft.fromProjectConfig && !session.isProjectTrusted) {
                    showToast(S.loopSavePlanFailed("Untrusted project workspace"), InteractiveTheme::error)
                    true
                } else {
                    val preparedDraft = currentDraft.prepareForSave(currentDraft.planId)
                    val planToSave = preparedDraft.toLoopPlan(pruneUnusedRoles = true).copy(sourcePath = null)
                    runCatching {
                        val toProject = currentDraft.fromProjectConfig
                        val savedPath = if (
                            targetPath.replace('\\', '/').endsWith("/.pik/loops/${preparedDraft.planId}.json", ignoreCase = true) ||
                            targetPath.replace('\\', '/').endsWith("/loops/${preparedDraft.planId}.json", ignoreCase = true)
                        ) {
                            LoopRoleStore.savePlanJson(
                                plan = planToSave,
                                toProject = toProject,
                                cwd = session.cwd,
                                agentDir = session.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                fs = session.fs,
                            )
                        } else {
                            val json = dev.pik.ai.model.PikAiJson.encodeToString(
                                dev.pik.coding.loop.LoopPlan.serializer(),
                                planToSave,
                            )
                            session.fs.writeAtomicText(targetPath, json + "\n")
                            targetPath
                        }
                        val savedSpec = LoopPlanLoader.canonicalSavedPlanSpec(
                            planId = preparedDraft.planId,
                            savedPath = savedPath,
                            toProject = toProject,
                            cwd = session.cwd,
                            fs = session.fs,
                        )
                        recordLastLoopTemplate(savedSpec)
                        studioModal.markPlanSaved(
                            savedPath = savedPath,
                            planId = preparedDraft.planId,
                            planName = preparedDraft.planName,
                            description = preparedDraft.description,
                            fromProjectConfig = toProject,
                            templateSpec = savedSpec,
                        )
                        showToast(S.loopSavePlanSuccess(savedPath), InteractiveTheme::success)
                        tui.renderNow()
                    }.onFailure { err ->
                        showToast(S.loopSavePlanFailed(err.message), InteractiveTheme::error)
                        tui.renderNow()
                    }
                    true
                }
            },
            onRenamePlan = { currentName, apply ->
                val renameModal = TextInputModal(
                    prompt = S.loopRenamePlanPrompt,
                    placeholder = S.loopRenamePlanPlaceholder,
                    initialValue = currentName,
                    keybindings = keybindings,
                    onSubmit = { submitted ->
                        closeOverlay()
                        apply(submitted)
                        showStudio()
                    },
                    onCancel = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showModalComponent(S.loopRenamePlanTitle, renameModal, widthPercent = 72, maxWidth = 86)
                tui.renderNow()
            },
            onQuickEditRolePrompt = { entry, apply ->
                closeOverlay()
                openMultilineEditor(
                    title = S.loopEditRolePromptTitle,
                    prompt = S.loopEditRolePromptHint,
                    initial = entry.spec.systemPrompt.orEmpty(),
                    onDone = apply,
                    onReturnTo = ::showStudio,
                )
            },
            onQuickEditStepPrompt = { step, apply ->
                closeOverlay()
                openMultilineEditor(
                    title = S.loopEditStepPromptTitle(step.id),
                    prompt = S.loopEditStepPromptHint,
                    initial = step.promptTemplate,
                    onDone = apply,
                    onReturnTo = ::showStudio,
                )
            },
            onPreviewStepDryRun = { step, role, plan ->
                val preview = LoopPromptDryRunCompiler.compile(
                    plan = plan,
                    step = step,
                    role = role,
                    modelRegistry = session.modelRegistry,
                    defaultModel = session.model,
                    cliSettings = session.settingsManager.getCliBackendsSettings(),
                    projectTrusted = session.isProjectTrusted,
                    hasMcpManager = session.mcpManager != null,
                )
                val dryModal = LoopStepDryRunModal(
                    preview = preview,
                    keybindings = keybindings,
                    viewportHeightProvider = { (terminal.rows - 6).coerceIn(12, 36) },
                    onClose = {
                        closeOverlay()
                        showStudio()
                    },
                )
                closeOverlay()
                showModalComponent(S.loopDryRunTitle(step.id), dryModal, widthPercent = 90, maxWidth = 116)
                tui.renderNow()
            },
            onLaunch = { plan ->
                cancelAiDraftJob(notifyModal = false)
                closeOverlay()
                val launchedDraft = studioModal.currentDraft()
                val started = loopController.startPlan(plan, fromProjectConfig = launchedDraft.fromProjectConfig)
                if (started) {
                    val spec = launchedDraft.templateSpec?.trim()?.takeIf { it.isNotEmpty() }
                    if (spec != null && (!launchedDraft.fromProjectConfig || session.isProjectTrusted)) {
                        recordLastLoopTemplate(spec)
                    }
                }
                tui.renderNow()
            },
            onClose = {
                cancelAiDraftJob(notifyModal = false)
                closeOverlay()
                tui.renderNow()
            },
            initialStatusBanner = restoredFromLastTemplateName?.let { S.loopRestoredLastTemplate(it) },
        )

        showStudio()

        // If invoked via `/loop draft <sentence>`, trigger AI drafting immediately!
        val autoPrompt = initialAiDraftPrompt?.trim()?.takeIf { it.isNotEmpty() }
        if (autoPrompt != null) {
            studioModal.setAiDraftingStarted(autoPrompt)
            tui.renderNow()
            launchAiDraft(autoPrompt, studioModal.currentDraft())
        } else if (initialSpec != null) {
            studioModal.setFocusForTest(StudioFocus.STEPS)
            tui.renderNow()
        }
    }

    private fun openCommandPalette() {
        val entries = ArrayList<PaletteEntry>(64)

        // 1. Core UI & Workspace Actions first so high-frequency commands aren't buried under 25+ models
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = if (tui.mode == TuiMode.FULLSCREEN) S.palTuiToRegular else S.palTuiToFullscreen,
            meta = "/settings · tuiMode",
            keywords = "tuiMode fullscreen regular inline scrollback viewport mode layout 显示模式 全屏 行内",
            onExecute = {
                val next = if (tui.mode == TuiMode.FULLSCREEN) TuiMode.REGULAR else TuiMode.FULLSCREEN
                showToast(
                    if (next == TuiMode.FULLSCREEN) S.toastTuiFullscreenSaved else S.toastTuiRegularSaved,
                    InteractiveTheme::success,
                )
                setTuiMode(next, persist = true)
            },
        )
        if (tui.mode == TuiMode.FULLSCREEN) {
            entries += PaletteEntry(
                category = PaletteCategory.ACTION,
                label = if (inspectorVisible) S.palHideInspector else S.palShowInspector,
                meta = "Ctrl+B",
                keywords = "sidebar panel split layout inspector 状态栏 侧边栏",
                onExecute = { toggleInspector() },
            )
        }
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = if (expandTools) S.palCollapseTools else S.palExpandTools,
            meta = "Ctrl+O",
            keywords = "tools diff output expand collapse 工具 展开 折叠",
            onExecute = {
                expandTools = !expandTools
                session.settingsManager.setExpandTools(expandTools)
                scheduleSettingsSave()
                toolComponents.values.forEach { tool -> updateChat(tool) { setExpanded(expandTools) } }
                showToast(if (expandTools) S.toastToolsExpanded else S.toastToolsCollapsed, InteractiveTheme::accent)
                tui.renderNow()
            },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = if (showThinking) S.palFoldThinking else S.palShowThinking,
            meta = "Ctrl+T",
            keywords = "reasoning thinking fold hide show 思考 折叠 显示",
            onExecute = {
                showThinking = !showThinking
                session.settingsManager.setShowThinking(showThinking)
                scheduleSettingsSave()
                assistantComponents.forEach { a -> updateChat(a) { setShowThinking(showThinking) } }
                showToast(if (showThinking) S.toastThinkingVisible else S.toastThinkingFolded, InteractiveTheme::accent)
                tui.renderNow()
            },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palCycleThinking,
            meta = "Shift+Tab (${session.thinkingLevel.name.lowercase()})",
            keywords = "thinking reasoning budget 思考深度",
            onExecute = {
                val next = session.cycleThinkingLevel()
                if (next != null) {
                    updateEditorAppearance(editor.firstLine())
                    showToast(S.toastThinkingLevel(next.name.lowercase()), InteractiveTheme::accent)
                } else {
                    showToast(S.toastThinkingUnsupported, InteractiveTheme::warning)
                }
                tui.renderNow()
            },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palProviderAuth,
            meta = "/login",
            keywords = "auth login oauth api key credentials token 登录 认证",
            onExecute = { handleLoginSlashCommand("") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = if (tui.showHardwareCursor) S.palUseSoftwareCursor else S.palUseHardwareCursor,
            meta = "/settings · hardwareCursor",
            keywords = "cursor hardware software ime accessibility Hardware Terminal Cursor 光标 输入法",
            onExecute = {
                val next = !tui.showHardwareCursor
                tui.showHardwareCursor = next
                editor.invalidate()
                session.settingsManager.setHardwareCursor(next)
                scheduleSettingsSave()
                showToast(
                    if (next) S.toastHardwareCursorEnabled else S.toastSoftwareCursorEnabled,
                    InteractiveTheme::success,
                )
                tui.renderNow(force = true)
            },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palOpenSettings,
            meta = "/settings",
            keywords = "preferences config compaction retry queue language settings 设置 语言",
            onExecute = { openSettingsModal() },
        )
        val curLangSetting = session.settingsManager.getLanguage()
        val autoResolvedLang = resolveAutoLocale(systemLocaleProvider = options.systemLocaleProvider)
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palLanguageSwitch(formatLanguageDisplayValue(curLangSetting, autoResolvedLang)),
            meta = "/language",
            keywords = "language lang locale i18n english chinese zh en 语言 中文 英文 国际化",
            onExecute = { openLanguageSelector() },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palCopyLastResponse,
            meta = "/copy",
            keywords = "clipboard copy 复制",
            onExecute = { handleSlashCommand("/copy") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palOpenCapabilities,
            meta = "/env",
            keywords = "env capabilities resources skills mcp prompts context directory path 能力 目录 技能 配置",
            onExecute = { openCapabilitiesModal(CapabilitiesTab.OVERVIEW) },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palEditMcpConfig,
            meta = "mcp.json",
            keywords = "mcp edit config json global editor 编辑 配置",
            onExecute = {
                val globalPath = McpConfigLoader.globalConfigPath(session.agentDir, session.fs)
                launchExternalEditorForMcpConfig(globalPath)
            },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palReloadResources,
            meta = "/reload",
            keywords = "reload refresh skills mcp models keybindings 重载 刷新",
            onExecute = { handleSlashCommand("/reload") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.ACTION,
            label = S.palCompactContext,
            meta = "/compact",
            keywords = "summarize compact tokens 压缩 上下文",
            onExecute = { handleSlashCommand("/compact") },
        )

        // 1.5 Loop Mode Operations
        val loopDebugEnabled = session.settingsManager.getLoopDebugSessionParams()
        entries += PaletteEntry(
            category = PaletteCategory.LOOP,
            label = if (loopDebugEnabled) S.palLoopDebugOff else S.palLoopDebugOn,
            meta = "/settings · loopDebugSessionParams",
            keywords = "loop debug session params prompt trace dump inspect 调试",
            onExecute = {
                val next = !session.settingsManager.getLoopDebugSessionParams()
                session.settingsManager.setLoopDebugSessionParams(next)
                scheduleSettingsSave()
                loopController.onDebugSettingChanged()
                inspectorPanel.invalidate()
                showToast(
                    if (next) S.toastLoopDebugEnabled else S.toastLoopDebugDisabled,
                    InteractiveTheme::success,
                )
                tui.renderNow()
            },
        )
        if (loopController.isLoopRunningOrPaused()) {
            entries += PaletteEntry(
                category = PaletteCategory.LOOP,
                label = "${S.palLoopPause} / ${S.palLoopResume}",
                meta = "Alt+P",
                keywords = "loop pause resume continue 暂停 继续",
                onExecute = { loopController.togglePauseResume() },
            )
            entries += PaletteEntry(
                category = PaletteCategory.LOOP,
                label = S.palLoopStep,
                meta = "/loop step",
                keywords = "loop step once debug 单步",
                onExecute = { loopController.handleSlashCommand("step") },
            )
            entries += PaletteEntry(
                category = PaletteCategory.LOOP,
                label = S.palLoopStop,
                meta = "/loop stop",
                keywords = "loop stop abort cancel 停止",
                onExecute = { loopController.handleSlashCommand("stop") },
            )
        } else {
            val rawLastLoopTemplate = session.settingsManager.getLoopLastTemplate()
            val lastLoopTemplate = rawLastLoopTemplate?.takeIf {
                !LoopLegacyMigration.isRemovedLegacyPresetSpec(it) || isTemplateResolvableForPicker(it)
            }
            entries += PaletteEntry(
                category = PaletteCategory.LOOP,
                label = S.palLoopOpenStudio,
                meta = if (lastLoopTemplate != null) "/loop · ${S.loopLastUsedShort}: $lastLoopTemplate" else "/loop",
                keywords = "loop studio role step blueprint ai draft orchestrate 蓝图 角色 工作台",
                onExecute = { openLoopStudioModal() },
            )
            entries += PaletteEntry(
                category = PaletteCategory.LOOP,
                label = S.palLoopAiDraft,
                meta = "/loop draft",
                keywords = "loop ai draft generate blueprint godot roles 一句话 起草",
                onExecute = { openLoopStudioModal() },
            )
            for (preset in LoopPresets.catalog) {
                val isLast = lastLoopTemplate != null && lastLoopTemplate.equals(preset.id, ignoreCase = true)
                val presetName = S.loopPresetName(preset.id, preset.name)
                entries += PaletteEntry(
                    category = PaletteCategory.LOOP,
                    label = S.palLoopStudioPreset(presetName),
                    meta = if (isLast) "/loop studio ${preset.id} · ${S.loopLastUsedShort}" else "/loop studio ${preset.id}",
                    keywords = "Loop Studio: ${preset.name} loop studio ${preset.id} ${preset.description}",
                    onExecute = {
                        openLoopStudioModal(initialSpec = preset.id)
                    },
                )
            }
        }

        // 2. Session Operations
        entries += PaletteEntry(
            category = PaletteCategory.SESSION,
            label = S.palBrowseTree,
            meta = "/tree",
            keywords = "branches tree navigate 分支 会话树",
            onExecute = { handleSlashCommand("/tree") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.SESSION,
            label = S.palResumeSession,
            meta = "/resume",
            keywords = "history open session switch 恢复 历史会话",
            onExecute = { handleSlashCommand("/resume") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.SESSION,
            label = S.palForkMessage,
            meta = "/fork",
            keywords = "branch fork 分叉",
            onExecute = { handleSlashCommand("/fork") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.SESSION,
            label = S.palExportHtml,
            meta = "/export",
            keywords = "html transcript save 导出",
            onExecute = { handleSlashCommand("/export") },
        )
        entries += PaletteEntry(
            category = PaletteCategory.SESSION,
            label = S.palNewSession,
            meta = "/new",
            keywords = "clear reset new 新建 清空",
            onExecute = { handleSlashCommand("/new") },
        )

        // 3. Current & Available Models (with ready/unauthenticated grouping)
        val availabilityByProvider = HashMap<String, Boolean>()
        val readyModels = ArrayList<Model>()
        val otherModels = ArrayList<Model>()
        for (m in session.modelRegistry.getAll()) {
            val isCur = m.provider == session.model.provider && m.id == session.model.id
            val available = availabilityByProvider.getOrPut(m.provider.lowercase()) {
                session.modelRegistry.isProviderAvailable(m.provider)
            }
            if (isCur) {
                readyModels.add(0, m)
            } else if (available) {
                readyModels.add(m)
            } else {
                otherModels.add(m)
            }
        }
        fun addModelEntry(m: Model, available: Boolean) {
            val isCur = m.provider == session.model.provider && m.id == session.model.id
            val curTag = if (isCur) "current · " else if (available) "ready · " else ""
            entries += PaletteEntry(
                category = PaletteCategory.MODEL,
                label = "${m.provider}/${m.id}",
                meta = "${curTag}${m.contextWindow / 1000}k · ${m.api}",
                keywords = "model switch llm ${m.name} ${if (available) "ready" else ""}",
                onExecute = {
                    applyModelSelectionAndPersist(m)
                    tui.renderNow()
                },
            )
        }
        for (m in readyModels) addModelEntry(m, availabilityByProvider[m.provider.lowercase()] == true)

        // 4. Themes (includes rebuilt dark/light/minimal + Gris A/B/C style presets)
        val curTheme = InteractiveTheme.current.name
        for (name in ThemeLoader.listAvailableNames(session.agentDir, session.fs)) {
            val desc = PikThemePalettes.descriptionFor(name)
            val mark = if (name.equals(curTheme, ignoreCase = true)) S.palThemeActive else desc
            entries += PaletteEntry(
                category = PaletteCategory.THEME,
                label = S.palThemeItem(name),
                meta = mark,
                keywords = "color palette style gris nocturne watercolor monolith hairline alabaster classic boxed rounded dark light minimal appearance 主题 $desc",
                onExecute = {
                    if (applyThemeAndPersist(name)) {
                        showToast(S.toastThemeSwitched(InteractiveTheme.current.name), InteractiveTheme::success)
                        tui.renderNow()
                    }
                },
            )
        }

        // 5. Remaining (Unauthenticated) Models
        for (m in otherModels) addModelEntry(m, available = false)

        // 6. Extension Commands
        for (ext in session.extensionCommands) {
            entries += PaletteEntry(
                category = PaletteCategory.COMMAND,
                label = "/${ext.name}",
                meta = ext.description.ifBlank { S.cmdDescExtensionFallback },
                keywords = "extension command 扩展",
                onExecute = { handleSlashCommand("/${ext.name}") },
            )
        }

        val palette = CommandPaletteComponent(
            entries = entries,
            maxVisible = 10,
            keybindings = keybindings,
            onClose = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 9).coerceIn(1, 12) },
        )
        showModalComponent(
            title = S.paletteTitle,
            content = palette,
            titleRightProvider = { InteractiveTheme.muted("Ctrl+K") },
            widthPercent = if (isSplitActive(terminal.columns)) 64 else 82,
            maxWidth = 88,
        )
    }

    private fun applyModelSelectionAndPersist(
        chosenModel: Model,
        chosenEffort: ThinkingLevel? = null,
        showEffortInToast: Boolean = false,
    ) {
        val saveErr = if (chosenEffort != null) {
            session.setModelAndThinkingLevel(chosenModel, chosenEffort, persist = false)
            session.persistDefaultSettings(chosenModel.provider, chosenModel.id, session.thinkingLevel).exceptionOrNull()
        } else {
            session.setModel(chosenModel, persist = false)
            session.persistDefaultSettings(chosenModel.provider, chosenModel.id).exceptionOrNull()
        }
        updateEditorAppearance(editor.firstLine())
        reportModelSwitchResult(chosenModel, showEffortInToast = showEffortInToast, saveErr = saveErr)
    }

    private fun reportModelSwitchResult(
        chosenModel: Model,
        showEffortInToast: Boolean = false,
        saveErr: Throwable? = null,
    ) {
        if (saveErr != null) {
            addNotice(
                S.noticeLoginSavedWarn(
                    "${chosenModel.provider}/${chosenModel.id}",
                    chosenModel.provider,
                    chosenModel.id,
                    saveErr.message ?: saveErr.toString(),
                ),
                InteractiveTheme::warning,
            )
            showToast(
                S.toastModelSwitched(
                    chosenModel.provider,
                    chosenModel.id,
                    effort = if (showEffortInToast && chosenModel.reasoning) session.thinkingLevel.name.lowercase() else null,
                    saved = false,
                ),
                InteractiveTheme::warning,
            )
            return
        }
        val toast = S.toastModelSwitched(
            chosenModel.provider,
            chosenModel.id,
            effort = if (showEffortInToast && chosenModel.reasoning) session.thinkingLevel.name.lowercase() else null,
            saved = true,
        )
        showToast(toast, InteractiveTheme::success)
    }

    private fun launchCliModelDiscovery(
        forceRefresh: Boolean = false,
        showToastOnDone: Boolean = false,
        prewarmActiveFirst: Boolean = false,
    ) {
        if (session.cliBackendRegistry == null) return
        if (!forceRefresh && cliModelsDiscoveryJob?.isActive == true) return
        if (forceRefresh) {
            cliModelsDiscoveryJob?.cancel()
        }
        var launchedJob: Job? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (prewarmActiveFirst) {
                    try {
                        session.prewarmActiveCliBackend()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort warm-up before discovery
                    }
                }
                val result = try {
                    session.refreshCliModelsDetailed(forceRefresh = forceRefresh)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    AgentSession.CliModelRefreshResult(0, changed = false)
                }
                cliModelsDiscoveredOnce = true
                tui.withRenderLock {
                    if (cliModelsDiscoveryJob === launchedJob) {
                        cliModelsDiscoveryJob = null
                    }
                    val modalOpen = activeModelSelectorModal != null
                    if (result.changed) {
                        activeModelSelectorModal?.updateItems(buildModelSelectorItems())
                        headerContainer.invalidate()
                        inspectorPanel.invalidate()
                        footerContainer.invalidate()
                    }
                    if (modalOpen) {
                        // Always refresh overlay frame title so `"syncing CLI… · "` clears immediately.
                        activeOverlayComponent?.invalidate()
                    }
                    if (showToastOnDone) {
                        showToast(S.toastCliModelsRefreshed(result.discoveredCount), InteractiveTheme::success)
                    }
                    if (result.changed || modalOpen || showToastOnDone) {
                        renderEventLocked()
                    }
                }
            } finally {
                if (cliModelsDiscoveryJob === launchedJob) {
                    cliModelsDiscoveryJob = null
                }
            }
        }
        launchedJob = job
        cliModelsDiscoveryJob = job
        job.start()
    }

    private fun buildModelSelectorItems(): List<ModelSelectorItem> {
        val registered = session.modelRegistry.getAll()
        val activeModel = session.model
        val models = buildList {
            if (activeModel.id != "unknown" &&
                registered.none { it.provider == activeModel.provider && it.id == activeModel.id }
            ) {
                add(activeModel)
            }
            addAll(registered)
        }
        val defaultProvider = session.settingsManager.getDefaultProvider()?.let { raw ->
            session.authManager?.resolveProviderId(raw) ?: raw
        }
        val defaultModelSpec = session.settingsManager.getDefaultModel()
        val availabilityByProvider = HashMap<String, Boolean>()
        return models.map { m ->
            val available = availabilityByProvider.getOrPut(m.provider.lowercase()) {
                session.modelRegistry.isProviderAvailable(m.provider)
            }
            val isDefault = !defaultModelSpec.isNullOrBlank() && (
                (defaultProvider != null &&
                    m.provider.equals(defaultProvider, ignoreCase = true) &&
                    m.id.equals(defaultModelSpec, ignoreCase = true)) ||
                    defaultModelSpec.equals("${m.provider}/${m.id}", ignoreCase = true) ||
                    (defaultProvider == null && m.id.equals(defaultModelSpec, ignoreCase = true))
                )
            ModelSelectorItem(
                model = m,
                isCurrent = m.provider == activeModel.provider && m.id == activeModel.id,
                isDefault = isDefault,
                isAvailable = available,
            )
        }
    }

    private fun openModelSelector() {
        val items = buildModelSelectorItems()
        if (items.isEmpty()) {
            addNotice(S.noticeNoModelsRegistered)
            return
        }
        val modal = ModelSelectorModal(
            items = items,
            initialEffort = session.thinkingLevel,
            maxVisibleProvider = { (terminal.rows - 12).coerceIn(1, 8) },
            keybindings = keybindings,
            onApply = { chosenModel, chosenEffort ->
                closeOverlay()
                applyModelSelectionAndPersist(chosenModel, chosenEffort, showEffortInToast = true)
                tui.renderNow()
            },
            onSaveDefault = { chosenModel, chosenEffort ->
                closeOverlay()
                applyModelSelectionAndPersist(chosenModel, chosenEffort, showEffortInToast = true)
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            onRefresh = if (session.cliBackendRegistry != null) {
                {
                    launchCliModelDiscovery(forceRefresh = true, showToastOnDone = true)
                    activeOverlayComponent?.invalidate()
                    tui.renderNow()
                }
            } else {
                null
            },
        )
        showModalComponent(
            title = S.modelSelectorTitle,
            content = modal,
            titleRightProvider = {
                val syncing = if (cliModelsDiscoveryJob?.isActive == true) S.modelSelectorSyncingCli else ""
                InteractiveTheme.muted("$syncing${S.currentLabel("${session.model.id} · ${session.thinkingLevel.name.lowercase()}")}")
            },
            widthPercent = if (terminal.columns >= 110) 74 else 86,
            maxWidth = 92,
        )
        activeModelSelectorModal = modal
        if (options.discoverCliModelsOnStart && session.cliBackendRegistry != null && !cliModelsDiscoveredOnce) {
            launchCliModelDiscovery(forceRefresh = false)
            activeOverlayComponent?.invalidate()
            tui.renderNow()
        }
    }

    private fun openThinkingSelector() {
        val levels = session.getAvailableThinkingLevels()
        val modal = FilterableSelectModal(
            items = levels.map { lvl ->
                val active = if (lvl == session.thinkingLevel) " ${S.currentTag}" else ""
                SelectItem(lvl.name.lowercase(), "${lvl.name.lowercase()}$active")
            },
            maxVisible = 8,
            keybindings = keybindings,
            placeholder = S.selectThinkingPlaceholder,
            onSelect = { item ->
                closeOverlay()
                ThinkingLevel.entries.firstOrNull { it.name.equals(item.value, ignoreCase = true) }?.let { lvl ->
                    session.setThinkingLevel(lvl)
                    updateEditorAppearance(editor.firstLine())
                    showToast(S.toastThinkingLevel(session.thinkingLevel.name.lowercase()), InteractiveTheme::accent)
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
        )
        showModalComponent(S.selectThinkingTitle, modal)
    }

    private fun formatLanguageDisplayValue(setting: String, resolvedAuto: PikLocale): String = when (normalizeLanguageSetting(setting)) {
        PikLocale.EN.tag -> PikLocale.EN.nativeName
        PikLocale.ZH.tag -> PikLocale.ZH.nativeName
        else -> S.languageAutoValue(resolvedAuto)
    }

    private fun applyLanguageAndPersist(rawSetting: String): String {
        val norm = normalizeLanguageSetting(rawSetting)
        val prevLocale = PikI18n.state.locale
        val prevSetting = PikI18n.state.setting
        val resolved = PikI18n.applySetting(norm, systemLocaleProvider = options.systemLocaleProvider)
        session.settingsManager.setLanguage(norm)
        scheduleSettingsSave()
        if (resolved == prevLocale && norm == prevSetting) {
            return formatLanguageDisplayValue(norm, resolved)
        }
        editor.placeholder = S.editorPlaceholder
        headerContainer.invalidate()
        welcomeBanner.invalidate()
        inspectorPanel.invalidate()
        footerContainer.invalidate()
        loopController.laneBarComponent.invalidate()
        loopController.overviewComponent.invalidate()
        loopController.trackViewportComponent.invalidate()
        if (activityLabel == null) {
            editor.invalidate()
        } else {
            refreshActivityDisplayLocked()
        }
        tui.requestRender(force = true)
        return formatLanguageDisplayValue(norm, resolved)
    }

    private fun openLanguageSelector() {
        val cur = session.settingsManager.getLanguage()
        val autoResolved = resolveAutoLocale(systemLocaleProvider = options.systemLocaleProvider)
        val optionsList = listOf(
            LANGUAGE_AUTO to S.languageAutoValue(autoResolved),
            PikLocale.EN.tag to PikLocale.EN.nativeName,
            PikLocale.ZH.tag to PikLocale.ZH.nativeName,
        )
        val modal = FilterableSelectModal(
            items = optionsList.map { (code, label) ->
                val mark = if (code == cur) " ${S.currentTag}" else ""
                SelectItem(
                    value = code,
                    label = "$label$mark",
                    description = code,
                )
            },
            maxVisible = 5,
            keybindings = keybindings,
            placeholder = S.filterPlaceholder,
            onSelect = { item ->
                closeOverlay()
                val label = applyLanguageAndPersist(item.value)
                showToast(S.languageSwitchedToast(label), InteractiveTheme::success)
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 6) },
        )
        showModalComponent(
            title = S.languageSettingLabel,
            content = modal,
            titleRightProvider = { InteractiveTheme.muted(S.currentLabel(formatLanguageDisplayValue(cur, autoResolved))) },
        )
    }

    private fun applyThemeAndPersist(name: String): Boolean {
        if (!InteractiveTheme.applyThemeByName(name, session.agentDir, session.fs)) return false
        if (inspectorDrawerOpen) {
            closeOverlay()
        }
        session.settingsManager.setTheme(InteractiveTheme.current.name)
        scheduleSettingsSave()
        editor.theme = currentEditorTheme(isBash = lastEditorBashMode)
        headerContainer.invalidate()
        inspectorPanel.invalidate()
        footerContainer.invalidate()
        if (activityLabel == null) {
            editor.invalidate()
        } else {
            refreshActivityDisplayLocked()
        }
        tui.requestRender(force = true)
        return true
    }

    private fun openThemeSelector() {
        val names = ThemeLoader.listAvailableNames(session.agentDir, session.fs)
        val curName = InteractiveTheme.current.name
        val modal = FilterableSelectModal(
            items = names.map { n ->
                val mark = if (n.equals(curName, ignoreCase = true)) " ${S.currentTag}" else ""
                SelectItem(
                    value = n,
                    label = "$n$mark",
                    description = PikThemePalettes.descriptionFor(n),
                )
            },
            maxVisible = 8,
            keybindings = keybindings,
            placeholder = S.selectThemePlaceholder,
            onSelect = { item ->
                closeOverlay()
                applyThemeAndPersist(item.value)
                showToast(S.toastThemeSwitched(InteractiveTheme.current.name), InteractiveTheme::success)
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
        )
        showModalComponent(
            title = S.selectThemeTitle,
            content = modal,
            titleRightProvider = { InteractiveTheme.muted(S.currentLabel(InteractiveTheme.current.name)) },
        )
    }

    private fun openSettingsModal() {
        val themes = ThemeLoader.listAvailableNames(session.agentDir, session.fs)
        fun buildSettingsItems(): List<SettingsItem> {
            val s = S
            val onOffLabels = mapOf("on" to s.on, "off" to s.off)
            val queueLabels = mapOf("one-at-a-time" to s.settingQueueOneAtATime, "all" to s.settingQueueAll)
            val autoResolved = resolveAutoLocale(systemLocaleProvider = options.systemLocaleProvider)
            val langLabels = mapOf(
                LANGUAGE_AUTO to s.languageAutoValue(autoResolved),
                PikLocale.EN.tag to PikLocale.EN.nativeName,
                PikLocale.ZH.tag to PikLocale.ZH.nativeName,
            )
            return buildList {
                add(
                    SettingsItem(
                        id = "theme",
                        label = s.settingThemeLabel,
                        currentValue = InteractiveTheme.current.name,
                        values = themes,
                        description = s.settingThemeDesc,
                    ),
                )
                add(
                    SettingsItem(
                        id = "tuiMode",
                        label = s.settingTuiModeLabel,
                        currentValue = if (tui.mode == TuiMode.FULLSCREEN) "fullscreen" else "regular",
                        values = listOf("fullscreen", "regular"),
                        description = s.settingTuiModeDesc,
                        valueLabels = mapOf("fullscreen" to s.settingTuiModeFullscreen, "regular" to s.settingTuiModeRegular),
                    ),
                )
                add(
                    SettingsItem(
                        id = "language",
                        label = s.languageSettingLabel,
                        currentValue = session.settingsManager.getLanguage(),
                        values = PikI18n.supportedSettings,
                        description = s.languageSettingDesc,
                        valueLabels = langLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "inspector",
                        label = s.settingInspectorLabel,
                        currentValue = if (inspectorVisible) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingInspectorDesc(SPLIT_MIN_WIDTH),
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "autoCompaction",
                        label = s.settingAutoCompactionLabel,
                        currentValue = if (session.autoCompactionEnabled) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingAutoCompactionDesc,
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "autoRetry",
                        label = s.settingAutoRetryLabel,
                        currentValue = if (session.autoRetryEnabled) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingAutoRetryDesc,
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "steeringMode",
                        label = s.settingSteeringModeLabel,
                        currentValue = if (session.steeringMode == QueueMode.ALL) "all" else "one-at-a-time",
                        values = listOf("one-at-a-time", "all"),
                        description = s.settingSteeringModeDesc,
                        valueLabels = queueLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "followUpMode",
                        label = s.settingFollowUpModeLabel,
                        currentValue = if (session.followUpMode == QueueMode.ALL) "all" else "one-at-a-time",
                        values = listOf("one-at-a-time", "all"),
                        description = s.settingFollowUpModeDesc,
                        valueLabels = queueLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "showThinking",
                        label = s.settingShowThinkingLabel,
                        currentValue = if (showThinking) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingShowThinkingDesc,
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "expandTools",
                        label = s.settingExpandToolsLabel,
                        currentValue = if (expandTools) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingExpandToolsDesc,
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "hardwareCursor",
                        label = s.settingHardwareCursorLabel,
                        currentValue = if (tui.showHardwareCursor) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingHardwareCursorDesc,
                        valueLabels = onOffLabels,
                    ),
                )
                add(
                    SettingsItem(
                        id = "inputFeedback",
                        label = s.settingInputFeedbackLabel,
                        currentValue = inputFeedbackMode.toSettingValue(),
                        values = listOf("full", "subtle", "off"),
                        description = s.settingInputFeedbackDesc,
                        valueLabels = mapOf(
                            "full" to s.settingInputFeedbackFull,
                            "subtle" to s.settingInputFeedbackSubtle,
                            "off" to s.off,
                        ),
                    ),
                )
                add(
                    SettingsItem(
                        id = "loopDebugSessionParams",
                        label = s.settingLoopDebugLabel,
                        currentValue = if (session.settingsManager.getLoopDebugSessionParams()) "on" else "off",
                        values = listOf("on", "off"),
                        description = s.settingLoopDebugDesc,
                        valueLabels = onOffLabels,
                    ),
                )
            }
        }
        lateinit var settingsList: SettingsList
        settingsList = SettingsList(
            items = buildSettingsItems(),
            maxVisible = 13,
            keybindings = keybindings,
            themeProvider = InteractiveTheme::settingsListTheme,
            onChange = { id, newValue ->
                when (id) {
                    "language" -> {
                        applyLanguageAndPersist(newValue)
                        settingsList.replaceItems(buildSettingsItems())
                        activeOverlayComponent?.invalidate()
                    }
                    "theme" -> applyThemeAndPersist(newValue)
                    "tuiMode" -> {
                        val next = if (newValue == "regular") TuiMode.REGULAR else TuiMode.FULLSCREEN
                        setTuiMode(next, persist = true)
                    }
                    "inspector" -> {
                        inspectorVisible = newValue == "on"
                        session.settingsManager.setShowInspector(inspectorVisible)
                        scheduleSettingsSave()
                        if (activityLabel == null) editor.invalidate()
                    }
                    "autoCompaction" -> {
                        session.setAutoCompactionEnabled(newValue == "on")
                        scheduleSettingsSave()
                    }
                    "autoRetry" -> {
                        session.setAutoRetryEnabled(newValue == "on")
                        scheduleSettingsSave()
                    }
                    "steeringMode" -> {
                        session.setSteeringMode(if (newValue == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME)
                        scheduleSettingsSave()
                    }
                    "followUpMode" -> {
                        session.setFollowUpMode(if (newValue == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME)
                        scheduleSettingsSave()
                    }
                    "showThinking" -> {
                        showThinking = newValue == "on"
                        session.settingsManager.setShowThinking(showThinking)
                        scheduleSettingsSave()
                        assistantComponents.forEach { assistant -> updateChat(assistant) { setShowThinking(showThinking) } }
                    }
                    "expandTools" -> {
                        expandTools = newValue == "on"
                        session.settingsManager.setExpandTools(expandTools)
                        scheduleSettingsSave()
                        toolComponents.values.forEach { tool -> updateChat(tool) { setExpanded(expandTools) } }
                    }
                    "hardwareCursor" -> {
                        val enabled = newValue == "on"
                        tui.showHardwareCursor = enabled
                        editor.invalidate()
                        session.settingsManager.setHardwareCursor(enabled)
                        scheduleSettingsSave()
                    }
                    "inputFeedback" -> {
                        val next = when (newValue) {
                            "off" -> EditorInputFeedbackMode.OFF
                            "subtle" -> EditorInputFeedbackMode.SUBTLE
                            else -> EditorInputFeedbackMode.FULL
                        }
                        inputFeedbackMode = next
                        editor.inputFeedbackMode = next
                        session.settingsManager.setInputFeedback(newValue)
                        scheduleSettingsSave()
                    }
                    "loopDebugSessionParams" -> {
                        val enabled = newValue == "on"
                        session.settingsManager.setLoopDebugSessionParams(enabled)
                        scheduleSettingsSave()
                        loopController.onDebugSettingChanged()
                        inspectorPanel.invalidate()
                    }
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 14) },
            themeVersionProvider = { uiRenderVersion() },
            hintProvider = { S.settingsHint },
        )
        showModalComponent(
            title = S.settingsTitle,
            content = settingsList,
            titleProvider = { S.settingsTitle },
        )
    }

    private fun openTreeSelector(summarizeOnSwitch: Boolean = false) {
        val tree = session.sessionManager.getTreeSummaries()
        if (tree.isEmpty()) {
            addNotice(S.treeEmpty)
            return
        }
        val list = SessionTreePicker.fromSummaries(
            roots = tree,
            currentLeaf = session.sessionManager.getLeafId(),
            terminalRows = { terminal.rows },
            keybindings = keybindings,
            onSelect = { id ->
                closeOverlay()
                if (summarizeOnSwitch) {
                    startActivityLocked(S.activitySummarizingBranch)
                    tui.renderNow()
                    activeTreeJob?.cancel()
                    activeTreeJob = scope.launch {
                        val outcome = runCatching {
                            session.navigateTree(id, NavigateTreeOptions(summarize = true))
                        }
                        tui.withRenderLock {
                            activeTreeJob = null
                            stopActivityLocked()
                            outcome
                                .onSuccess { res ->
                                    if (res.cancelled) {
                                        addNotice(S.noticeTreeNavCancelled(), InteractiveTheme::warning)
                                    } else {
                                        rebuildTranscriptFromSession()
                                        if (!res.editorText.isNullOrBlank()) editor.setText(res.editorText)
                                        updateEditorAppearance(editor.firstLine())
                                        addNotice(S.noticeTreeSwitched(id, summarized = res.summaryText != null))
                                    }
                                }
                                .onFailure { e ->
                                    if (e is CancellationException) {
                                        addNotice(S.noticeTreeNavCancelled(), InteractiveTheme::warning)
                                    } else {
                                        addNotice(S.noticeTreeFailed(e.message), InteractiveTheme::error)
                                    }
                                }
                            tui.renderNow()
                        }
                    }
                } else {
                    activeTreeJob?.cancel()
                    activeTreeJob = scope.launch {
                        val outcome = runCatching { session.navigateTree(id) }
                        tui.withRenderLock {
                            activeTreeJob = null
                            outcome
                                .onSuccess { res ->
                                    if (res.cancelled) {
                                        addNotice(S.noticeTreeNavCancelled(), InteractiveTheme::warning)
                                    } else {
                                        rebuildTranscriptFromSession()
                                        if (!res.editorText.isNullOrBlank()) editor.setText(res.editorText)
                                        updateEditorAppearance(editor.firstLine())
                                        addNotice(S.noticeTreeSwitched(id, summarized = false))
                                    }
                                }
                                .onFailure { e -> addNotice(S.noticeTreeFailed(e.message), InteractiveTheme::error) }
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
        val title = if (summarizeOnSwitch) S.treeSummarizeTitle else S.treeTitle
        showModalComponent(title, list, maxWidth = 96)
    }

    private fun openForkSelector() {
        val userEntries = session.sessionManager.getUserEntriesOnBranch()
        if (userEntries.isEmpty()) {
            addNotice(S.noticeNoUserMessagesToFork, InteractiveTheme::warning)
            return
        }
        val modal = FilterableSelectModal(
            items = userEntries.reversed().map { e ->
                val text = e.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                    .replace('\n', ' ')
                    .take(64)
                SelectItem(value = e.id, label = "${e.id}: $text", description = e.timestamp)
            },
            maxVisible = 10,
            keybindings = keybindings,
            placeholder = S.forkFilterPlaceholder,
            onSelect = { item ->
                closeOverlay()
                runCatching { session.fork(item.value) }
                    .onSuccess { forkedText ->
                        rebuildTranscriptFromSession()
                        if (!forkedText.isNullOrBlank()) editor.setText(forkedText)
                        updateEditorAppearance(editor.firstLine())
                        addNotice(S.noticeForked(item.value, session.sessionId))
                    }
                    .onFailure { e -> addNotice(S.noticeForkFailed(e.message), InteractiveTheme::error) }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
        )
        showModalComponent(S.forkModalTitle, modal)
    }

    private fun openResumeSelector(query: String?) {
        if (!query.isNullOrBlank()) {
            val pathCand = session.fs.resolve(session.cwd, query)
            if (session.fs.exists(pathCand) && session.fs.isFile(pathCand)) {
                runCatching { session.switchSession(pathCand) }
                    .onSuccess {
                        rebuildTranscriptFromSession()
                        updateEditorAppearance(editor.firstLine())
                        addNotice(S.noticeResumed(session.sessionId, pathCand))
                    }
                    .onFailure { e -> addNotice(S.noticeResumeFailed(e.message), InteractiveTheme::error) }
                return
            }
        }
        val dir = session.sessionManager.getSessionDir().ifBlank {
            SessionManager.defaultSessionDir(session.cwd, session.fs, agentDir = session.agentDir)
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
            addNotice(S.noticeNoMatchingSessions(dir), InteractiveTheme::warning)
            return
        }
        val modal = FilterableSelectModal(
            items = filtered.map { info ->
                val title = info.name?.takeIf { it.isNotBlank() } ?: info.firstMessage.replace('\n', ' ').take(48).ifBlank { S.emptyTag }
                val active = if (info.id == session.sessionId) " ${S.currentTag}" else ""
                SelectItem(
                    value = info.path,
                    label = "${info.id.take(8)} — $title$active",
                    description = S.resumeMessagesDesc(info.messageCount),
                )
            },
            maxVisible = 10,
            keybindings = keybindings,
            placeholder = S.resumeFilterPlaceholder,
            onSelect = { item ->
                closeOverlay()
                runCatching { session.switchSession(item.value) }
                    .onSuccess {
                        rebuildTranscriptFromSession()
                        updateEditorAppearance(editor.firstLine())
                        addNotice(S.noticeResumed(session.sessionId, null))
                    }
                    .onFailure { e -> addNotice(S.noticeResumeFailed(e.message), InteractiveTheme::error) }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
        )
        showModalComponent(S.resumeModalTitle, modal)
    }

    private fun handleLoginSlashCommand(arg: String) {
        val am = session.authManager
        if (am == null) {
            addNotice(S.noticeAuthManagerMissing, InteractiveTheme::warning)
            return
        }
        val tokens = arg.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        var providerArg: String? = null
        var forceApiKey = false
        var noBrowser = false
        for (tok in tokens) {
            when (tok) {
                "--api-key" -> forceApiKey = true
                "--no-browser" -> noBrowser = true
                else -> if (!tok.startsWith("-") && providerArg == null) providerArg = tok
            }
        }
        if (providerArg != null) {
            if (providerArg.equals("glm", ignoreCase = true)) {
                val zaiDef = am.getProvider(KnownProvider.ZAI)
                val zaiCnDef = am.getProvider(KnownProvider.ZAI_CODING_CN)
                if (zaiDef != null && zaiCnDef != null) {
                    val glmProviders = listOf(zaiDef, zaiCnDef)
                    val modal = FilterableSelectModal(
                        items = glmProviders.map { def ->
                            val ready = am.isProviderConfiguredSync(def.id)
                            val badge = if (ready) S.loginProviderStatusReady else S.loginProviderStatusNotLoggedIn
                            val endpoint = if (def.id == KnownProvider.ZAI_CODING_CN) {
                                "open.bigmodel.cn"
                            } else {
                                "api.z.ai"
                            }
                            SelectItem(
                                value = def.id,
                                label = "${def.id} — ${def.name}",
                                description = "$endpoint · $badge",
                            )
                        },
                        maxVisible = 4,
                        keybindings = keybindings,
                        placeholder = S.loginSelectGlmPlaceholder,
                        onSelect = { item ->
                            closeOverlay()
                            val chosen = am.getProvider(item.value)
                            if (chosen != null) {
                                launchProviderLoginFlow(chosen, preferApiKey = forceApiKey, noBrowser = noBrowser)
                            }
                            tui.renderNow()
                        },
                        onCancel = {
                            closeOverlay()
                            tui.renderNow()
                        },
                        maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 6) },
                    )
                    showModalComponent(
                        title = "${S.loginModalTitlePrefix}GLM (Z.AI)",
                        content = modal,
                        titleRightProvider = { InteractiveTheme.muted(S.loginSelectRegion) },
                        widthPercent = 68,
                        maxWidth = 78,
                    )
                    return
                }
            }
            val resolved = am.resolveProviderId(providerArg)
            val def = resolved?.let { am.getProvider(it) }
            if (def == null) {
                val supported = am.getProviders().joinToString(", ") { it.id }
                addNotice(S.noticeUnknownProvider(providerArg, supported), InteractiveTheme::warning)
                return
            }
            launchProviderLoginFlow(def, preferApiKey = forceApiKey, noBrowser = noBrowser)
            return
        }
        val providers = am.getProviders()
        val modal = FilterableSelectModal(
            items = providers.map { def ->
                val ready = am.isProviderConfiguredSync(def.id)
                val modes = buildList {
                    if (def.oauth != null) add("OAuth")
                    if (def.apiKey != null) add("API key")
                }.joinToString(" / ")
                val badge = if (ready) S.loginProviderStatusReady else S.loginProviderStatusNotLoggedIn
                SelectItem(
                    value = def.id,
                    label = "${def.id} — ${def.name}",
                    description = "${modes.ifEmpty { "auth" }} · $badge",
                )
            },
            maxVisible = 10,
            keybindings = keybindings,
            placeholder = S.loginFilterProvidersPlaceholder,
            onSelect = { item ->
                closeOverlay()
                val def = am.getProvider(item.value)
                if (def != null) {
                    launchProviderLoginFlow(def, preferApiKey = forceApiKey, noBrowser = noBrowser)
                }
                tui.renderNow()
            },
            onCancel = {
                closeOverlay()
                tui.renderNow()
            },
            maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
        )
        showModalComponent(
            title = S.loginSelectProviderTitle,
            content = modal,
        )
    }

    private fun launchProviderLoginFlow(
        def: ProviderAuthDefinition,
        preferApiKey: Boolean,
        noBrowser: Boolean,
    ) {
        if (!preferApiKey && def.oauth != null && def.apiKey != null) {
            val modal = FilterableSelectModal(
                items = listOf(
                    SelectItem("oauth", "OAuth (Browser / Device Code)", def.oauth!!.loginLabel ?: def.oauth!!.name),
                    SelectItem("api-key", "API Key", def.apiKey!!.name),
                ),
                maxVisible = 4,
                keybindings = keybindings,
                placeholder = S.filterPlaceholder,
                onSelect = { item ->
                    closeOverlay()
                    startInteractiveLoginModal(def, preferApiKey = item.value == "api-key", noBrowser = noBrowser)
                    tui.renderNow()
                },
                onCancel = {
                    closeOverlay()
                    tui.renderNow()
                },
                maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 6) },
            )
            showModalComponent("${S.loginModalTitlePrefix}${def.name}", modal, widthPercent = 68, maxWidth = 76)
            return
        }
        startInteractiveLoginModal(def, preferApiKey = preferApiKey, noBrowser = noBrowser)
    }

    private fun startInteractiveLoginModal(
        def: ProviderAuthDefinition,
        preferApiKey: Boolean,
        noBrowser: Boolean,
    ) {
        val am = session.authManager ?: return
        activeLoginJob?.cancel()

        lateinit var loginModal: InteractiveLoginModal
        var modalOverlayHandle: OverlayHandle? = null

        loginModal = InteractiveLoginModal(
            providerId = def.id,
            providerName = def.name,
            spinnerGlyphProvider = { currentSpinnerGlyph() },
            onCopyText = { text -> copyTextToClipboardAndOsc52(text) },
            onCancel = {
                activeLoginJob?.cancel(CancellationException("Login cancelled by user"))
                activeLoginJob = null
                if (modalOverlayHandle != null && activeOverlay === modalOverlayHandle) {
                    closeOverlay()
                }
                showToast("Login cancelled.", InteractiveTheme::warning)
                renderEventLocked()
            },
            maxHeightProvider = { (terminal.rows - 4).coerceAtLeast(8) },
        )
        val isApiKeyFlow = preferApiKey || def.oauth == null
        val modalTitle = if (!isApiKeyFlow && !def.oauth?.loginLabel.isNullOrBlank()) {
            def.oauth!!.loginLabel!!
        } else {
            "${S.loginModalTitlePrefix}${def.name}"
        }
        showModalComponent(
            title = modalTitle,
            content = loginModal,
            titleRightProvider = { InteractiveTheme.muted(if (isApiKeyFlow) "API Key" else "OAuth") },
            widthPercent = 76,
            maxWidth = 86,
        )
        modalOverlayHandle = activeOverlay
        activeOverlayDismiss = {
            loginModal.cancelActivePrompt()
            activeLoginJob?.cancel(CancellationException("Login modal dismissed"))
            activeLoginJob = null
        }

        val allowAutoBrowser = !noBrowser && terminal !is VirtualTerminal
        val interaction = object : AuthInteraction {
            override suspend fun prompt(prompt: AuthPrompt): String {
                val deferred = CompletableDeferred<String>()
                tui.withRenderLock {
                    loginModal.beginPrompt(prompt, deferred)
                    renderEventLocked()
                }
                return try {
                    deferred.await()
                } finally {
                    tui.withRenderLock {
                        if (!deferred.isCompleted) {
                            loginModal.cancelActivePrompt()
                        }
                    }
                }
            }

            override fun notify(event: AuthEvent) {
                tui.withRenderLock {
                    loginModal.onAuthEvent(event)
                    renderEventLocked()
                }
                if (allowAutoBrowser) {
                    when (event) {
                        is AuthEvent.AuthUrl -> runCatching { openBrowserUrl(event.url) }
                        is AuthEvent.DeviceCode -> runCatching { openBrowserUrl(event.verificationUri) }
                        else -> Unit
                    }
                }
            }
        }

        val loginSpinnerJob: Job? = if (terminal.isTty && terminal !is VirtualTerminal) {
            scope.launch {
                while (isActive) {
                    delay(100L)
                    val keepSpinning = tui.withRenderLock {
                        if (modalOverlayHandle == null || activeOverlay !== modalOverlayHandle) {
                            false
                        } else {
                            if (!loginModal.hasActivePrompt()) {
                                spinnerFrameIdx = (spinnerFrameIdx + 1) % BRAILLE_SPINNER_FRAMES.size
                                tui.requestRender()
                            }
                            true
                        }
                    }
                    if (!keepSpinning) break
                }
            }
        } else {
            null
        }

        val job = scope.launch {
            val outcome = try {
                runCatching {
                    am.login(
                        providerRef = def.id,
                        interaction = interaction,
                        preferApiKey = preferApiKey,
                        preferBrowser = !noBrowser,
                    )
                }
            } finally {
                loginSpinnerJob?.cancel()
            }
            tui.withRenderLock {
                if (modalOverlayHandle != null && activeOverlay === modalOverlayHandle) {
                    activeOverlayDismiss = null
                    closeOverlay()
                }
                outcome.onSuccess { (loggedDef, cred) ->
                    val signedInLabel = if (cred is OAuthCredential) {
                        loggedDef.oauth?.signedInLabel?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    val baseLabel = signedInLabel ?: run {
                        val kind = when (cred) {
                            is OAuthCredential -> "OAuth"
                            is ApiKeyCredential -> if (cred.key.isNullOrBlank()) "Environment/ADC" else "API key"
                        }
                        "Logged in to ${loggedDef.id} ($kind)"
                    }
                    val selected = selectPostLoginDefaultModel(
                        loggedProviderId = loggedDef.id,
                        currentModel = session.model,
                        savedDefaultProvider = session.settingsManager.getDefaultProvider(),
                        savedDefaultModel = session.settingsManager.getDefaultModel(),
                        modelRegistry = session.modelRegistry,
                        authManager = am,
                    )
                    if (selected != null) {
                        session.setModel(selected, persist = false)
                        val saveErr = session.persistDefaultSettings(selected.provider, selected.id).exceptionOrNull()
                        updateEditorAppearance(editor.firstLine())
                        if (saveErr != null) {
                            addNotice(
                                S.noticeLoginSavedWarn(baseLabel, selected.provider, selected.id, saveErr.message ?: saveErr.toString()),
                                InteractiveTheme::warning,
                            )
                            showToast(
                                S.toastLoginSuccess(baseLabel, selected.provider, selected.id, saveFailed = true),
                                InteractiveTheme::warning,
                            )
                        } else {
                            showToast(
                                S.toastLoginSuccess(baseLabel, selected.provider, selected.id, saveFailed = false),
                                InteractiveTheme::success,
                            )
                        }
                    } else {
                        showToast(S.toastLoginSuccess(baseLabel, null, null, saveFailed = false), InteractiveTheme::success)
                    }
                }.onFailure { err ->
                    if (err !is CancellationException) {
                        addNotice(S.noticeLoginFailed(def.id, err.message ?: err.toString()), InteractiveTheme::error)
                    }
                }
                renderEventLocked()
            }
        }
        activeLoginJob = job
        job.invokeOnCompletion {
            loginSpinnerJob?.cancel()
            tui.withRenderLock {
                if (activeLoginJob === job) activeLoginJob = null
            }
        }
    }

    private fun handleLogoutSlashCommand(arg: String) {
        val am = session.authManager
        if (am == null) {
            addNotice(S.noticeAuthManagerMissing, InteractiveTheme::warning)
            return
        }
        if (arg.isNotBlank()) {
            val resolved = am.resolveProviderId(arg) ?: arg
            scope.launch {
                val removed = runCatching { am.logout(resolved) }.getOrDefault(false)
                tui.withRenderLock {
                    if (removed) {
                        showToast(S.toastLoggedOut(resolved), InteractiveTheme::success)
                    } else {
                        addNotice(S.noticeNoCredentialsForProvider(resolved), InteractiveTheme::warning)
                    }
                    renderEventLocked()
                }
            }
            return
        }
        scope.launch {
            val stored = runCatching { am.credentialStore.list() }.getOrDefault(emptyList())
                .sortedBy { it.providerId }
            tui.withRenderLock {
                if (stored.isEmpty()) {
                    addNotice(S.noticeNoCredentialsToLogout, InteractiveTheme::dim)
                    renderEventLocked()
                    return@withRenderLock
                }
                val modal = FilterableSelectModal(
                    items = stored.map { info ->
                        val kind = if (info.type == AuthType.OAUTH) "OAuth" else "API key"
                        SelectItem(
                            value = info.providerId,
                            label = "${info.providerId} ($kind)",
                            description = S.logoutRemoveDesc,
                        )
                    },
                    maxVisible = 8,
                    keybindings = keybindings,
                    placeholder = S.logoutPlaceholder,
                    onSelect = { item ->
                        closeOverlay()
                        handleLogoutSlashCommand(item.value)
                        renderEventLocked()
                    },
                    onCancel = {
                        closeOverlay()
                        renderEventLocked()
                    },
                    maxVisibleProvider = { (terminal.rows - 10).coerceIn(1, 10) },
                )
                showModalComponent(S.logoutTitle, modal)
            }
        }
    }

    private fun showModalComponent(
        title: String,
        content: Component,
        titleRight: String? = null,
        titleRightProvider: (() -> String?)? = null,
        widthPercent: Int = 80,
        maxWidth: Int? = 82,
        titleProvider: (() -> String)? = null,
    ) {
        editor.resetInputFeedback()
        closeOverlay()
        val modal = object : Component {
            override val capturesViewportInput: Boolean = true
            private var cachedThemeVersion: Long = -1L

            private val horizonTopFn: (Int, String?, String?) -> String = { w, tL, tR ->
                val pal = InteractiveTheme.current
                val bg = pal.bgModal
                fun paintFrag(s: String): String = if (bg.isEmpty()) s else InteractiveTheme.applyBg(s, bg)
                val lPart = if (!tL.isNullOrBlank()) " $tL " else ""
                val rPart = if (!tR.isNullOrBlank()) " $tR " else ""
                val lW = dev.pik.tui.util.visibleWidth(lPart)
                val rW = dev.pik.tui.util.visibleWidth(rPart)
                val strength = if (pal.isGrisPalette) 0.65 else 0.55
                when {
                    lW + rW + 4 <= w -> {
                        val mid = (w - 4 - lW - rW).coerceAtLeast(0)
                        InteractiveTheme.featheredRule(2, pal.ruleAccentRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 1.0, bgCode = bg, peakStrength = strength) +
                            paintFrag(lPart) +
                            InteractiveTheme.featheredRule(mid, pal.ruleSoftRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 0.0, bgCode = bg, peakStrength = 0.45) +
                            paintFrag(rPart) +
                            InteractiveTheme.featheredRule(2, pal.ruleMidRgb, pal.ruleMidRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bg, peakStrength = 0.25)
                    }
                    lPart.isNotEmpty() && w >= 6 -> {
                        val clipped = dev.pik.tui.util.truncateToWidth(lPart, (w - 3).coerceAtLeast(1))
                        val rem = (w - 2 - dev.pik.tui.util.visibleWidth(clipped)).coerceAtLeast(0)
                        InteractiveTheme.featheredRule(2, pal.ruleAccentRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 1.0, bgCode = bg, peakStrength = strength) +
                            paintFrag(clipped) +
                            InteractiveTheme.featheredRule(rem, pal.ruleMidRgb, pal.ruleMidRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bg, peakStrength = 0.25)
                    }
                    else -> InteractiveTheme.featheredRule(w, pal.ruleAccentRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 0.5, bgCode = bg, peakStrength = strength)
                }
            }

            private val horizonBottomFn: (Int) -> String = { w ->
                val pal = InteractiveTheme.current
                InteractiveTheme.featheredRule(w, pal.ruleSoftRgb, pal.ruleMidRgb, pal.ruleMidRgb, peakRatio = 0.5, bgCode = pal.bgModal, peakStrength = 0.35)
            }

            private val roundedTopFn: (Int, String?, String?) -> String = { w, tL, tR ->
                InteractiveTheme.roundedModalTopBorder(w, tL, tR)
            }

            private val roundedBottomFn: (Int) -> String = { w ->
                InteractiveTheme.roundedModalBottomBorder(w)
            }

            private val roundedWallFn: (String) -> String = { s ->
                InteractiveTheme.canvasBorderWall(s, InteractiveTheme.elevatedBorderFg())
            }

            private val box = Box(
                paddingX = 2,
                paddingY = 0,
                bordered = true,
                borderStyle = BorderStyle.ROUNDED,
                borderColorFn = roundedWallFn,
                bgFn = InteractiveTheme::modalBg,
                title = InteractiveTheme.accentBold(titleProvider?.invoke() ?: title),
                titleRight = titleRightProvider?.invoke() ?: titleRight,
                topBorderFn = roundedTopFn,
                bottomBorderFn = roundedBottomFn,
            ).apply {
                addChild(content)
            }

            private fun syncBoxStyleForTheme() {
                val pal = InteractiveTheme.current
                val noColor = terminal.colorSupport == TerminalColorSupport.NONE
                val isRounded = pal.cornerStyle != PikCornerStyle.SHARP
                when {
                    pal.style == PikTuiStyle.CLASSIC_BOXED -> {
                        box.borderStyle = BorderStyle.ROUNDED
                        box.borderColorFn = InteractiveTheme::accentSoft
                        box.topBorderFn = null
                        box.bottomBorderFn = null
                    }
                    pal.bgModal.isEmpty() || noColor -> {
                        // Transparent (`minimal`) or `NO_COLOR`: explicit walls separate modal over text
                        box.borderStyle = if (isRounded) BorderStyle.ROUNDED else BorderStyle.SQUARE
                        box.borderColorFn = InteractiveTheme::borderSubtle
                        box.topBorderFn = null
                        box.bottomBorderFn = null
                    }
                    isRounded -> {
                        box.borderStyle = BorderStyle.ROUNDED
                        box.borderColorFn = roundedWallFn
                        box.topBorderFn = roundedTopFn
                        box.bottomBorderFn = roundedBottomFn
                    }
                    else -> {
                        box.borderStyle = BorderStyle.HORIZON
                        box.borderColorFn = InteractiveTheme::borderFocus
                        box.topBorderFn = horizonTopFn
                        box.bottomBorderFn = horizonBottomFn
                    }
                }
                box.title = InteractiveTheme.accentBold(titleProvider?.invoke() ?: title)
                if (titleRightProvider != null) {
                    box.titleRight = titleRightProvider.invoke()
                }
            }

            override fun invalidate() {
                cachedThemeVersion = -1L
                box.invalidate()
            }

            override fun render(width: Int): List<String> {
                val themeVer = uiRenderVersion()
                if (cachedThemeVersion != themeVer) {
                    syncBoxStyleForTheme()
                    box.invalidate()
                    cachedThemeVersion = themeVer
                } else {
                    if (titleProvider != null) {
                        val latestTitle = InteractiveTheme.accentBold(titleProvider.invoke())
                        if (latestTitle != box.title) {
                            box.title = latestTitle
                            box.invalidate()
                        }
                    }
                    if (titleRightProvider != null) {
                        val latestRight = titleRightProvider.invoke()
                        if (latestRight != box.titleRight) {
                            box.titleRight = latestRight
                            box.invalidate()
                        }
                    }
                }
                return box.render(width)
            }

            override fun handleInput(data: String) = content.handleInput(data)
            override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean =
                box.handleMouse(event, localRow, localCol)
        }
        activeOverlayComponent = modal
        activeOverlay = tui.showOverlay(
            modal,
            OverlayOptions(widthPercent = widthPercent, maxWidth = maxWidth, anchor = OverlayAnchor.CENTER),
            triggerRender = false,
        )
        tui.renderNow()
    }

    private fun closeOverlay() {
        scrollbarDragActive = false
        mouseClickCount = 0
        lastMouseClickMs = 0L
        mouseMultiClickActive = false
        val dismiss = activeOverlayDismiss
        activeOverlayDismiss = null
        activeModelSelectorModal = null
        activeCapabilitiesModal = null
        activeOverlayComponent = null
        activeOverlay?.hide(triggerRender = false)
        activeOverlay = null
        tui.setFocus(editor)
        dismiss?.invoke()
    }

    private inline fun <T : Component> updateChat(component: T, change: T.() -> Unit) {
        component.change()
        scrollHistory?.changed(component)
    }

    private fun handleSessionEvent(event: AgentSessionEvent) {
        tui.withRenderLock {
            when (event) {
                is AgentSessionEvent.Agent -> when (val ev = event.event) {
                    is AgentEvent.MessageStart -> {
                        val user = ev.message.asUserOrNull()
                        if (user != null) {
                            if (pendingRenderedUserMessages > 0) {
                                pendingRenderedUserMessages--
                            } else {
                                val uText = contentText(user.content)
                                val imgCount = user.content.count { it is ImageContent }
                                if (uText.isNotBlank() || imgCount > 0) {
                                    addChat(UserMessageComponent(uText, imageCount = imgCount))
                                    refreshActivityDisplayLocked()
                                    renderEventLocked()
                                }
                            }
                            return@withRenderLock
                        }
                        val asst = ev.message.asAssistantOrNull() ?: return@withRenderLock
                        val comp = AssistantMessageComponent(asst, showThinking = showThinking)
                        activeAssistant = comp
                        assistantComponents += comp
                        addChat(comp)
                        startActivityLocked(S.activityGenerating)
                        renderEventLocked()
                    }
                    is AgentEvent.MessageUpdate -> {
                        val asst = ev.message.asAssistantOrNull() ?: return@withRenderLock
                        val existing = activeAssistant
                        if (existing == null) {
                            val created = AssistantMessageComponent(asst, showThinking = showThinking)
                            activeAssistant = created
                            assistantComponents += created
                            addChat(created)
                            tui.requestRender()
                        } else {
                            var visibleChanged = true
                            when (val ae = ev.assistantMessageEvent) {
                                is AssistantMessageEvent.TextDelta -> existing.appendTextDelta(ae.delta)
                                is AssistantMessageEvent.ThinkingDelta -> {
                                    visibleChanged = existing.appendThinkingDelta(ae.delta)
                                }
                                is AssistantMessageEvent.ThinkingStart -> {
                                    existing.startNextThinkingBlock()
                                    if (activityLabel != S.activityThinking) {
                                        startActivityLocked(S.activityThinking)
                                    }
                                }
                                is AssistantMessageEvent.TextStart -> {
                                    if (activityLabel == S.activityThinking || activityLabel == S.activityGenerating || activityLabel != S.activityResponding) {
                                        startActivityLocked(S.activityResponding)
                                    }
                                }
                                is AssistantMessageEvent.ToolCallStart -> {
                                    val tc = asst.content.getOrNull(ae.contentIndex) as? ToolCall
                                    val nextLabel = S.activityPreparingTool(tc?.name)
                                    if (activityLabel != nextLabel) {
                                        startActivityLocked(nextLabel)
                                        tui.requestRender()
                                    }
                                    visibleChanged = false
                                }
                                is AssistantMessageEvent.ToolCallDelta,
                                is AssistantMessageEvent.ToolCallEnd,
                                -> visibleChanged = false
                                else -> existing.update(asst)
                            }
                            if (visibleChanged) {
                                scrollHistory?.changed(existing)
                                tui.requestRender()
                            }
                        }
                    }
                    is AgentEvent.MessageEnd -> {
                        val asst = ev.message.asAssistantOrNull()
                        if (asst != null) {
                            activeAssistant?.let { updateChat(it) { update(asst) } }
                            activeAssistant = null
                            renderEventLocked()
                        }
                    }
                    is AgentEvent.ToolExecutionStart -> {
                        val comp = ToolExecutionComponent(ev.toolCallId, ev.toolName, ev.args, expanded = expandTools)
                        toolComponents[ev.toolCallId] = comp
                        toolOrder += comp
                        inspectorToolsDirty = true
                        activeTools[ev.toolCallId] = ActiveToolRun(comp, currentTimeMillis())
                        addChat(comp)
                        val label = S.activityRunningTool(ev.toolName, (activeTools.size - 1).coerceAtLeast(0))
                        startActivityLocked(label, isWarning = true)
                        renderEventLocked()
                    }
                    is AgentEvent.ToolExecutionUpdate -> {
                        toolComponents[ev.toolCallId]?.let { updateChat(it) { updatePartial(ev.partialResult) } }
                        tui.requestRender()
                    }
                    is AgentEvent.ToolExecutionEnd -> {
                        if (ev.toolName in MUTATING_TOOLS) {
                            cachedFileCandidatesAtMs = 0L
                        }
                        val run = activeTools.remove(ev.toolCallId)
                        val elapsed = run?.let { formatElapsedSince(it.startedAtMs) }
                        toolComponents[ev.toolCallId]?.let { updateChat(it) { complete(ev.result, ev.isError, elapsed) } }
                        inspectorToolsDirty = true
                        val remaining = activeTools.values.lastOrNull()
                        if (remaining != null) {
                            val label = S.activityRunningTool(remaining.component.toolName, (activeTools.size - 1).coerceAtLeast(0))
                            startActivityLocked(label, isWarning = true)
                        } else {
                            startActivityLocked(S.activityWorking)
                        }
                        renderEventLocked()
                    }
                    else -> Unit
                }
                is AgentSessionEvent.CompactionStart -> {
                    startActivityLocked(S.activityCompacting(event.reason))
                    renderEventLocked()
                }
                is AgentSessionEvent.CompactionEnd -> {
                    stopActivityLocked()
                    if (event.result != null) {
                        if (event.result.summary.isNotBlank()) {
                            rebuildTranscriptFromSession()
                            addNotice(S.noticeCompacted(event.reason, event.result.tokensBefore))
                        } else {
                            addNotice(S.noticeNothingToCompact)
                        }
                    }
                    renderEventLocked()
                }
                is AgentSessionEvent.AutoRetryStart -> {
                    removeTrailingFailedAssistantLocked()
                    startActivityLocked(
                        S.activityRetrying(event.attempt, event.maxAttempts, event.delayMs / 1000),
                        isWarning = true,
                    )
                    renderEventLocked()
                }
                is AgentSessionEvent.AutoRetryEnd -> {
                    if (!event.success) {
                        addNotice(S.noticeRetryExhausted(event.finalError.orEmpty()), InteractiveTheme::error)
                    }
                    renderEventLocked()
                }
                is AgentSessionEvent.TreeNavigated -> {
                    renderEventLocked()
                }
                AgentSessionEvent.AgentSettled -> {
                    stopActivityLocked()
                    renderEventLocked()
                }
            }
        }
    }

    private fun copyTextToClipboardAndOsc52(text: String): Boolean {
        val nativeOk = runCatching { options.clipboardCopy(text) }.getOrDefault(false)
        val oscOk = runCatching { terminal.writeOsc52Clipboard(text) }.getOrDefault(false)
        return nativeOk || oscOk
    }

    private fun addNotice(text: String, style: (String) -> String = InteractiveTheme::dim) {
        addChat(SystemNoticeComponent(text, style))
    }

    private fun createAutocompleteProvider(): CombinedAutocompleteProvider {
        val commands = listOf(
            SlashCommand("loop", descriptionProvider = { S.cmdDescLoop }) { prefix ->
                listOf(
                    "studio",
                    "draft",
                    "roles",
                    "ring",
                    "run",
                    "resume",
                    "status",
                    "list",
                    "pause",
                    "continue",
                    "step",
                    "steer",
                    "note",
                    "focus",
                    "stop",
                    "clear",
                    "help",
                ).filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("palette", descriptionProvider = { S.cmdDescPalette }),
            SlashCommand("inspector", descriptionProvider = { S.cmdDescInspector }),
            SlashCommand("help", descriptionProvider = { S.cmdDescHelp }),
            SlashCommand("hotkeys", descriptionProvider = { S.cmdDescHotkeys }),
            SlashCommand("model", descriptionProvider = { S.cmdDescModel }) { prefix ->
                session.modelRegistry.getAll()
                    .map { m: Model -> AutocompleteItem("${m.provider}/${m.id}", "${m.provider}/${m.id}", m.api) }
                    .filter { prefix.isBlank() || prefix.lowercase() in it.label.lowercase() }
            },
            SlashCommand("thinking", descriptionProvider = { S.cmdDescThinking }) { prefix ->
                session.getAvailableThinkingLevels()
                    .map { AutocompleteItem(it.name.lowercase(), it.name.lowercase()) }
                    .filter { prefix.isBlank() || it.label.startsWith(prefix.lowercase()) }
            },
            SlashCommand("env", descriptionProvider = { S.cmdDescEnv }),
            SlashCommand("capabilities", descriptionProvider = { S.cmdDescEnv }),
            SlashCommand("resources", descriptionProvider = { S.cmdDescEnv }),
            SlashCommand("skills", descriptionProvider = { S.cmdDescSkills }) { prefix ->
                listOf("list", "paths")
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("mcp", descriptionProvider = { S.cmdDescMcp }) { prefix ->
                listOf("status", "list", "paths", "reconnect")
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("cli", descriptionProvider = { S.cmdDescCli }) { prefix ->
                listOf(
                    "status",
                    "models",
                    "permission ask",
                    "permission accept-edits",
                    "permission auto",
                    "permission plan",
                    "permission yolo",
                ).filter { prefix.isBlank() || prefix.lowercase() in it }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("tree", descriptionProvider = { S.cmdDescTree }) { prefix ->
                listOf("--summarize")
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it, S.cmdDescTreeSummarize) }
            },
            SlashCommand("label", descriptionProvider = { S.cmdDescLabel }),
            SlashCommand("fork", descriptionProvider = { S.cmdDescFork }),
            SlashCommand("resume", descriptionProvider = { S.cmdDescResume }),
            SlashCommand("settings", descriptionProvider = { S.cmdDescSettings }),
            SlashCommand("language", descriptionProvider = { S.cmdDescLanguage }) { prefix ->
                PikI18n.supportedSettings
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { code ->
                        val label = when (code) {
                            PikLocale.EN.tag -> PikLocale.EN.nativeName
                            PikLocale.ZH.tag -> PikLocale.ZH.nativeName
                            else -> S.languageAutoValue(resolveAutoLocale(systemLocaleProvider = options.systemLocaleProvider))
                        }
                        AutocompleteItem(code, code, label)
                    }
            },
            SlashCommand("lang", descriptionProvider = { S.cmdDescLanguage }) { prefix ->
                PikI18n.supportedSettings
                    .filter { prefix.isBlank() || it.startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("theme", descriptionProvider = { S.cmdDescTheme }) { prefix ->
                getAvailableThemeNamesForAutocomplete()
                    .filter { prefix.isBlank() || it.lowercase().startsWith(prefix.lowercase()) }
                    .map { AutocompleteItem(it, it) }
            },
            SlashCommand("export", descriptionProvider = { S.cmdDescExport }),
            SlashCommand("copy", descriptionProvider = { S.cmdDescCopy }),
            SlashCommand("login", descriptionProvider = { S.cmdDescLogin }),
            SlashCommand("logout", descriptionProvider = { S.cmdDescLogout }),
            SlashCommand("reload", descriptionProvider = { S.cmdDescReload }),
            SlashCommand("tools", descriptionProvider = { S.cmdDescTools }),
            SlashCommand("stats", descriptionProvider = { S.cmdDescStats }),
            SlashCommand("session", descriptionProvider = { S.cmdDescSession }),
            SlashCommand("name", descriptionProvider = { S.cmdDescName }),
            SlashCommand("compact", descriptionProvider = { S.cmdDescCompact }),
            SlashCommand("new", descriptionProvider = { S.cmdDescNew }),
            SlashCommand("clear", descriptionProvider = { S.cmdDescClear }),
            SlashCommand("quit", descriptionProvider = { S.cmdDescQuit }),
            SlashCommand("exit", descriptionProvider = { S.cmdDescExit }),
        )
        return CombinedAutocompleteProvider(
            commandsProvider = {
                val templates = session.resources.promptTemplates.map { SlashCommand(it.name, it.description) }
                val skills = session.resources.skills.map { SlashCommand("skill:${it.name}", it.description) }
                val mcpPrompts = session.mcpManager?.getAvailablePrompts().orEmpty().map { (srv, p) ->
                    SlashCommand("mcp:$srv:${p.name}", p.description ?: "MCP prompt ($srv)")
                }
                val extCommands = session.extensionCommands.map { c ->
                    SlashCommand(c.name, c.description.ifBlank { S.cmdDescExtensionFallback })
                }
                commands + extCommands + templates + skills + mcpPrompts
            },
            fileCandidatesProvider = { _ ->
                getWorkspaceFileCandidates()
            },
        )
    }

    private fun getAvailableThemeNamesForAutocomplete(): List<String> {
        val now = currentTimeMillis()
        if (session.fs is dev.pik.coding.platform.InMemoryFileSystem) {
            return ThemeLoader.listAvailableNames(session.agentDir, session.fs)
        }
        val (snapshot, shouldRefresh) = themeNamesLock.withLock {
            val fresh = cachedThemeNamesAtMs > 0L && now - cachedThemeNamesAtMs < FILE_CANDIDATES_TTL_MS
            val start = !fresh && !themeNamesRefreshing && modeJob.isActive
            if (start) themeNamesRefreshing = true
            cachedThemeNames to start
        }
        if (shouldRefresh) {
            scope.launch(dev.pik.coding.platform.ioDispatcher()) {
                val loaded = try {
                    runCatching { ThemeLoader.listAvailableNames(session.agentDir, session.fs) }.getOrNull()
                } finally {
                    themeNamesLock.withLock { themeNamesRefreshing = false }
                }
                if (loaded != null && modeJob.isActive) {
                    themeNamesLock.withLock {
                        cachedThemeNames = loaded
                        cachedThemeNamesAtMs = currentTimeMillis()
                    }
                    val beforeCursor = editor.getCurrentLineTextBeforeCursor()
                    if (editor.isAutocompleteOpen() || beforeCursor.trimStart().startsWith("/theme ")) {
                        editor.triggerAutocomplete(force = false)
                        tui.requestRender()
                    }
                }
            }
        }
        return snapshot
    }

    private fun getWorkspaceFileCandidates(): List<String> {
        val now = currentTimeMillis()
        if (session.fs is dev.pik.coding.platform.InMemoryFileSystem) {
            return fileCandidatesLock.withLock {
                if (cachedFileCandidatesAtMs > 0L && now - cachedFileCandidatesAtMs < FILE_CANDIDATES_TTL_MS) {
                    return@withLock cachedFileCandidates
                }
                val scanned = scanWorkspaceFileCandidates()
                cachedFileCandidates = scanned
                cachedFileCandidatesAtMs = now
                scanned
            }
        }
        val (snapshot, shouldRefresh) = fileCandidatesLock.withLock {
            val fresh = cachedFileCandidatesAtMs > 0L && now - cachedFileCandidatesAtMs < FILE_CANDIDATES_TTL_MS
            val start = !fresh && !fileCandidatesRefreshing && modeJob.isActive
            if (start) fileCandidatesRefreshing = true
            cachedFileCandidates to start
        }
        if (shouldRefresh) {
            scope.launch(dev.pik.coding.platform.ioDispatcher()) {
                val activeJob = coroutineContext[Job]
                val scanned = try {
                    scanWorkspaceFileCandidates(checkCoroutineActive = {
                        if (activeJob?.isActive == false) throw CancellationException()
                    })
                } catch (_: CancellationException) {
                    null
                } finally {
                    fileCandidatesLock.withLock { fileCandidatesRefreshing = false }
                }
                if (scanned != null && modeJob.isActive) {
                    fileCandidatesLock.withLock {
                        cachedFileCandidates = scanned
                        cachedFileCandidatesAtMs = currentTimeMillis()
                    }
                    val beforeCursor = editor.getCurrentLineTextBeforeCursor()
                    val activeToken = beforeCursor.substringAfterLast(' ').substringAfterLast('\t')
                    if (editor.isAutocompleteOpen() || activeToken.startsWith("@")) {
                        editor.triggerAutocomplete(force = false)
                        tui.requestRender()
                    }
                }
            }
        }
        return snapshot
    }

    private class WalkDirEntry(
        val path: String,
        val canonicalPath: String,
        val prefix: String,
        val depth: Int,
    )

    private fun scanWorkspaceFileCandidates(checkCoroutineActive: (() -> Unit)? = null): List<String> {
        val out = ArrayList<String>(128)
        val visitedDirs = HashSet<String>(64)
        val rootReal = runCatching { session.fs.realPath(session.cwd) }.getOrDefault(session.cwd)
        visitedDirs.add(rootReal)
        val scanner = session.fs.let { fs ->
            when (fs) {
                is dev.pik.coding.platform.DirectoryScanner -> fs
                is dev.pik.coding.platform.InMemoryFileSystem -> fs.scanner
                else -> null
            }
        }
        val queue = ArrayDeque<WalkDirEntry>()
        queue.addLast(WalkDirEntry(session.cwd, rootReal, "", 0))
        while (queue.isNotEmpty() && out.size < MAX_FILE_CANDIDATES && modeJob.isActive) {
            checkCoroutineActive?.invoke()
            val curDir = queue.removeFirst()
            val dirPath = curDir.path
            val canonicalDir = curDir.canonicalPath
            val prefix = curDir.prefix
            val depth = curDir.depth
            if (scanner != null) {
                val entries = runCatching { scanner.listDirForWalk(dirPath) }.getOrDefault(emptyList())
                for (entry in entries) {
                    if (out.size >= MAX_FILE_CANDIDATES) break
                    val name = entry.name
                    if (entry.isDirectory) {
                        if (name in AUTOCOMPLETE_IGNORED_DIRS) continue
                        val relDir = if (prefix.isEmpty()) "$name/" else "$prefix$name/"
                        out.add(relDir)
                        if (depth + 1 < MAX_FILE_CANDIDATE_DEPTH) {
                            val dirKey = if (entry.isSymbolicLink) {
                                runCatching { session.fs.realPath(entry.path) }.getOrDefault(entry.path)
                            } else {
                                session.fs.resolve(canonicalDir, name)
                            }
                            if (visitedDirs.add(dirKey)) {
                                queue.addLast(WalkDirEntry(entry.path, dirKey, relDir, depth + 1))
                            }
                        }
                    } else {
                        out.add(if (prefix.isEmpty()) name else "$prefix$name")
                    }
                }
            } else {
                val entries = runCatching { session.fs.listDir(dirPath) }.getOrDefault(emptyList())
                for (entry in entries) {
                    if (out.size >= MAX_FILE_CANDIDATES) break
                    val name = entry.name
                    if (entry.isDirectory) {
                        if (name in AUTOCOMPLETE_IGNORED_DIRS) continue
                        val relDir = if (prefix.isEmpty()) "$name/" else "$prefix$name/"
                        out.add(relDir)
                        if (depth + 1 < MAX_FILE_CANDIDATE_DEPTH) {
                            val realSub = runCatching { session.fs.realPath(entry.path) }.getOrDefault(entry.path)
                            if (visitedDirs.add(realSub)) {
                                queue.addLast(WalkDirEntry(entry.path, realSub, relDir, depth + 1))
                            }
                        }
                    } else {
                        out.add(if (prefix.isEmpty()) name else "$prefix$name")
                    }
                }
            }
        }
        return out
    }

    public companion object {
        public const val SPLIT_MIN_WIDTH: Int = 110
        private const val INSPECTOR_PANEL_WIDTH: Int = 32
        private const val MOUSE_WHEEL_LINES: Int = 3
        private const val MULTI_CLICK_WINDOW_MS: Long = 400L
        private const val FILE_CANDIDATES_TTL_MS: Long = 5_000L
        private const val MAX_FILE_CANDIDATES: Int = 2500
        private const val MAX_FILE_CANDIDATE_DEPTH: Int = 12
        private val MUTATING_TOOLS = setOf("write", "edit", "bash", "powershell")
        private val AUTOCOMPLETE_IGNORED_DIRS = setOf(
            ".git",
            "node_modules",
            ".gradle",
            ".kotlin",
            "build",
            "target",
            "out",
            ".idea",
            ".next",
            "dist",
            ".venv",
            "venv",
            "__pycache__",
            ".cache",
        )
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val ATTACHMENT_MARKER_REGEX = Regex("\\[(image|file) #(\\d+) [^\\]]+\\]")
    }
}

private const val MAX_INTERACTIVE_TEXT_FILE_BYTES: Int = 64 * 1024
private const val MAX_INTERACTIVE_IMAGE_FILE_BYTES: Int = 20 * 1024 * 1024
private const val MAX_INTERACTIVE_ATTACHED_FILES: Int = 8

internal data class InteractiveAtFileExpansion(
    val expandedPrompt: String,
    val images: List<ImageContent>,
    val attachedFiles: List<String>,
    val textBlocks: List<String> = emptyList(),
    val rawText: String = expandedPrompt,
    val warnings: List<String> = emptyList(),
)

/**
 * Expands `@path/to/file` and `@"path with spaces"` references typed in interactive mode
 * when they resolve to existing regular workspace files (leaving unknown `@mentions` and emails untouched).
 * Uses magic-byte sniffing, BMP->PNG conversion, and oversized image normalization via [loadMultimodalFile].
 */
internal fun expandInteractiveAtFiles(
    rawText: String,
    cwd: String,
    fs: FileSystem,
): InteractiveAtFileExpansion {
    if ('@' !in rawText) {
        return InteractiveAtFileExpansion(
            expandedPrompt = rawText,
            images = emptyList(),
            attachedFiles = emptyList(),
            textBlocks = emptyList(),
            rawText = rawText,
            warnings = emptyList(),
        )
    }

    val textBlocks = ArrayList<String>()
    val images = ArrayList<ImageContent>()
    val attached = ArrayList<String>()
    val warnings = ArrayList<String>()
    val seen = HashSet<String>()
    val len = rawText.length
    var i = 0

    while (i < len && attached.size < MAX_INTERACTIVE_ATTACHED_FILES) {
        if (rawText[i] != '@' || (i > 0 && !rawText[i - 1].isWhitespace())) {
            i++
            continue
        }
        val tokenStart = i + 1
        if (tokenStart >= len) break
        val rawPath: String
        if (rawText[tokenStart] == '"') {
            val closeQuote = rawText.indexOf('"', tokenStart + 1)
            if (closeQuote <= tokenStart + 1) {
                i = tokenStart + 1
                continue
            }
            rawPath = rawText.substring(tokenStart + 1, closeQuote)
            i = closeQuote + 1
        } else {
            var end = tokenStart
            while (end < len && !rawText[end].isWhitespace()) end++
            rawPath = rawText.substring(tokenStart, end)
            i = end
        }

        val candidate = resolveExistingAtFile(rawPath, cwd, fs) ?: continue
        val (displayPath, absPath) = candidate
        if (!seen.add(absPath)) continue

        when (val loaded = loadMultimodalFile(
            rawPath = absPath,
            cwd = cwd,
            fs = fs,
            maxTextBytes = MAX_INTERACTIVE_TEXT_FILE_BYTES,
            maxImageReadBytes = MAX_INTERACTIVE_IMAGE_FILE_BYTES.toLong(),
            allowExtensionFallback = true,
        )) {
            is LoadedAttachment.Image -> {
                images += loaded.imageContent
                attached += displayPath
            }
            is LoadedAttachment.TextFile -> {
                textBlocks += """<file name="$displayPath">${'\n'}${loaded.content}${'\n'}</file>"""
                attached += displayPath
            }
            is LoadedAttachment.Unsupported -> {
                warnings += loaded.reason
            }
        }
    }

    val expanded = if (textBlocks.isEmpty()) {
        rawText
    } else {
        textBlocks.joinToString("\n\n") + "\n\n" + rawText
    }
    return InteractiveAtFileExpansion(
        expandedPrompt = expanded,
        images = images,
        attachedFiles = attached,
        textBlocks = textBlocks,
        rawText = rawText,
        warnings = warnings,
    )
}

private fun resolveExistingAtFile(rawPath: String, cwd: String, fs: FileSystem): Pair<String, String>? {
    if (rawPath.isBlank()) return null
    var trimmed = rawPath
    while (trimmed.isNotEmpty()) {
        val abs = runCatching { fs.resolve(cwd, trimmed) }.getOrNull()
        if (abs != null && fs.exists(abs) && fs.isFile(abs)) {
            return trimmed to abs
        }
        val last = trimmed.last()
        if (last in ",.;:)!?]}'\"") {
            trimmed = trimmed.dropLast(1)
        } else {
            break
        }
    }
    return null
}
