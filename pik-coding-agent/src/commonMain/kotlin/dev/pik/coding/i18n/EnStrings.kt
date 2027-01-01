package dev.pik.coding.i18n

import dev.pik.coding.cli.PIK_VERSION

/**
 * Concise, idiomatic English localization bundle for Pik.
 */
public object EnStrings : PikStrings {
    // --- Common ---
    override val confirm: String = "Confirm"
    override val cancel: String = "Cancel"
    override val on: String = "on"
    override val off: String = "off"
    override val yes: String = "yes"
    override val no: String = "no"
    override val none: String = "(none)"
    override val defaultTag: String = "default"
    override val currentTag: String = "(current)"
    override val readyTag: String = "ready"
    override val emptyTag: String = "(empty)"
    override val unnamedTag: String = "(unnamed)"
    override val inMemoryTag: String = "(in-memory)"
    override val noMatches: String = "  (no matches)"
    override fun currentLabel(value: String): String = "current: $value"
    override fun moreLines(count: Int): String = "… (+$count more lines)"
    override fun moreErrorLinesExpand(count: Int): String = "… (+$count more error lines; press Ctrl+O to expand)"
    override fun moreLinesExpand(count: Int): String = "… (+$count more lines; press Ctrl+O to expand)"
    override fun earlierLines(count: Int): String = "… ($count earlier lines)"
    override fun moreWidgetLines(count: Int): String = "… (+$count more widget line${if (count == 1) "" else "s"})"

    // --- Language ---
    override val languageSettingLabel: String = "Language"
    override val languageSettingDesc: String = "Interface language: Auto (system), English, or 简体中文"
    override fun languageAutoValue(resolved: PikLocale): String = "Auto (${resolved.shortName})"
    override fun languageSwitchedToast(displayName: String): String = "✓ Language: $displayName"
    override val languageUsageNotice: String = "Usage: /language [auto|en|zh]"
    override fun languageInvalidNotice(raw: String): String = "Unsupported language '$raw'. Valid: auto, en, zh"
    override fun languageCurrentNotice(setting: String, resolved: PikLocale): String =
        if (setting == LANGUAGE_AUTO) {
            "Language: auto (resolved: ${resolved.nativeName})"
        } else {
            "Language: ${resolved.nativeName} ($setting)"
        }

    // --- Settings modal ---
    override val settingsTitle: String = "Settings"
    override val settingsHint: String = "  ↑↓ navigate · ←→/Enter/Space toggle · Esc close"
    override val settingThemeLabel: String = "Theme & style"
    override val settingThemeDesc: String = "Color palette & layout (Neva dark/light, minimal, classic-boxed, gris-*)"
    override val settingTuiModeLabel: String = "TUI mode"
    override val settingTuiModeDesc: String = "Fullscreen alternate screen or inline terminal scrollback"
    override val settingTuiModeFullscreen: String = "fullscreen"
    override val settingTuiModeRegular: String = "regular"
    override val settingInspectorLabel: String = "Inspector side rail"
    override fun settingInspectorDesc(minCols: Int): String = "Show right-hand Inspector on wide fullscreen terminals (>= $minCols cols, Ctrl+B)"
    override val settingAutoCompactionLabel: String = "Auto compaction"
    override val settingAutoCompactionDesc: String = "Compact context automatically near the model limit"
    override val settingAutoRetryLabel: String = "Auto retry"
    override val settingAutoRetryDesc: String = "Retry transient 429/5xx errors with exponential backoff"
    override val settingSteeringModeLabel: String = "Steering queue mode"
    override val settingSteeringModeDesc: String = "How mid-run steering messages are delivered"
    override val settingFollowUpModeLabel: String = "Follow-up queue mode"
    override val settingFollowUpModeDesc: String = "How Alt+Enter follow-up messages are drained"
    override val settingQueueOneAtATime: String = "one-at-a-time"
    override val settingQueueAll: String = "all"
    override val settingShowThinkingLabel: String = "Show thinking blocks"
    override val settingShowThinkingDesc: String = "Display reasoning blocks inline (Ctrl+T)"
    override val settingExpandToolsLabel: String = "Expand tool outputs"
    override val settingExpandToolsDesc: String = "Show full tool outputs instead of collapsed previews (Ctrl+O)"
    override val settingHardwareCursorLabel: String = "Hardware cursor"
    override val settingHardwareCursorDesc: String = "Use native terminal cursor (helpful for IMEs & screen readers)"
    override val settingInputFeedbackLabel: String = "Input feedback"
    override val settingInputFeedbackDesc: String = "Kinetic cursor & backspace effects (honors REDUCED_MOTION)"
    override val settingInputFeedbackFull: String = "full"
    override val settingInputFeedbackSubtle: String = "subtle"
    override val settingLoopDebugLabel: String = "Loop session debug"
    override val settingLoopDebugDesc: String = "Dump each Loop step's parameters, prompts & tools to <runDir>/debug/"

    // --- Theme descriptions ---
    override fun themeDescription(name: String, fallback: String): String =
        matchThemeDescription(name) ?: matchThemeDescription(name.lowercase()) ?: fallback

    private fun matchThemeDescription(key: String): String? = when (key) {
        "dark" -> "Neva Dark · Obsidian & Vermilion (hairline)"
        "light" -> "Neva Light · Alpine Snow & Vermilion (hairline)"
        "minimal" -> "Minimal · ANSI transparent"
        "classic-boxed" -> "Classic Boxed · GitHub Dark rounded"
        "gris-nocturne" -> "A · Nocturne Ink (Gris hairline split)"
        "gris-watercolor" -> "B · Alabaster Watercolor (Gris borderless paper)"
        "gris-monolith" -> "C · Sacred Monolith (Gris centered corridor)"
        else -> null
    }

    // --- Header, Welcome, Composer, Footer & Key Hints ---
    override val editorPlaceholder: String = "Ask Pi anything, /command, !bash, or Ctrl+V paste..."
    override val welcomeReady: String = "  ready"
    override val welcomeStartCodingPrefix: String = "Start coding with "
    override val userLabel: String = "You"
    override fun userImageBadge(count: Int): String =
        if (count == 1) "[+1 image]" else "[+$count images]"
    override val thinkingHeading: String = "Thinking"
    override val thinkingFoldedLabel: String = "thinking"
    override fun thinkingFoldedWords(words: Int): String = "($words words · Ctrl+T)"
    override fun thinkingFoldedPreview(words: Int, preview: String): String = "($words words · Ctrl+T)  $preview"
    override fun thinkingTruncatedHead(omitted: Int): String = "… ($omitted more thinking lines hidden; Ctrl+T to fold)"
    override val stopAborted: String = "(aborted)"
    override val stopError: String = "Error"
    override val stopOutputTruncated: String = "(output truncated by max_tokens)"
    override val bashExcludedTag: String = " (excluded from context)"
    override val bashRunning: String = "running..."
    override val bashCancelled: String = "(cancelled)"
    override fun bashExitCode(code: Int): String = "exit $code"
    override val shellModeLabel: String = "shell mode"
    override val shellModeRunHint: String = " · Enter run"
    override val escAbortHint: String = "Esc abort"
    override fun headerNewLinesBelow(count: Int): String = "↓ $count new · Ctrl+End"
    override fun headerSkillsPulse(count: Int): String = if (count == 1) "1 skill" else "$count skills"
    override fun headerMcpPulseReady(ok: Int): String = "● $ok mcp"
    override val headerMcpPulseZero: String = "0 mcp"
    override fun headerMcpPulseConnecting(glyph: String): String = "$glyph mcp"
    override fun headerMcpPulseWarn(ok: Int, total: Int): String = if (total == 0) "⚠ mcp" else "⚠ $ok/$total mcp"
    override fun headerMcpPulseConfigured(total: Int): String = "○ $total mcp"
    override val headerMcpPulseCliInherit: String = "cli:inherit"
    override fun footerLinesBelowCompact(count: Int): String = "↓ $count · Ctrl+End"
    override fun footerLinesBelowFull(count: Int): String = "↓ $count lines below"
    override val footerLinesBelowHint: String = " (press Ctrl+End to jump to bottom)"
    override val keyHintAbort: String = "abort"
    override val keyHintPalette: String = "palette"
    override val keyHintInspector: String = "inspector"
    override val keyHintStage: String = "stage"
    override val keyHintThinking: String = "thinking"
    override val keyHintTools: String = "tools"
    override val keyHintFold: String = "fold"

    // --- Inspector Panel ---
    override val inspectorTitle: String = "Inspector"
    override val inspectorSectionSession: String = "SESSION"
    override val inspectorSectionModel: String = "MODEL"
    override val inspectorSectionContext: String = "CONTEXT"
    override val inspectorSectionLoop: String = "LOOP"
    override val inspectorSectionTools: String = "TOOLS"
    override val inspectorSectionMcp: String = "MCP"
    override val inspectorSectionExtensions: String = "EXTENSIONS"
    override val inspectorActiveFallback: String = "active"
    override fun inspectorTurns(count: Int): String = if (count == 1) "1 turn" else "$count turns"
    override fun inspectorQueued(count: Int): String = "$count queued"
    override val inspectorStageLabel: String = "stage   "
    override val inspectorThinkingLabel: String = "thinking: "
    override val inspectorSubscription: String = "subscription"
    override val inspectorLoopDebugOn: String = "debug: on (/loop debug)"
    override val inspectorLoopDebugOff: String = "debug: off (/settings)"
    override val inspectorNoToolsYet: String = "no tool calls yet"
    override val inspectorMcpNone: String = "none configured"
    override fun inspectorToolCount(count: Int): String = "· $count tools"
    override fun inspectorMoreTools(count: Int): String = "+$count more"

    // --- Tool Renderers ---
    override val toolRunning: String = "running"
    override val toolError: String = "error"
    override fun toolLinesCount(count: Int): String = "$count lines"
    override fun toolMatchesCount(count: Int): String = "$count matches"
    override fun toolFilesCount(count: Int): String = "$count files"
    override fun toolEntriesCount(count: Int): String = "$count entries"
    override fun toolFullOutput(path: String): String = "Full output: $path"
    override fun toolMoreDiffLines(count: Int): String = "… (+$count more diff lines; Ctrl+O to expand)"
    override fun toolEarlierLinesExpand(count: Int): String = "… ($count earlier lines; Ctrl+O to expand)"
    override fun toolMoreMatchesExpand(count: Int): String = "… (+$count more match lines; Ctrl+O to expand)"
    override fun toolMoreFilesExpand(count: Int): String = "… (+$count more files; Ctrl+O to expand)"
    override fun toolMoreEntriesExpand(count: Int): String = "… (+$count more entries; Ctrl+O to expand)"

    // --- Modals ---
    override val filterPlaceholder: String = "Type to filter..."
    override fun filterModalHint(hasQuery: Boolean): String {
        val esc = if (hasQuery) "Esc clear" else "Esc close"
        return "↑↓ navigate · Enter select · Type to filter · $esc"
    }
    override val paletteTitle: String = "Command Palette"
    override val paletteSearchPlaceholder: String = "Search commands, models, themes, sessions..."
    override val paletteAllLabel: String = "All"
    override val paletteNoMatching: String = "  (no matching commands)"
    override fun paletteHint(categoryLabel: String, hasQuery: Boolean): String {
        val esc = if (hasQuery) "Esc clear" else "Esc close"
        return "↑↓ navigate · Enter run · Tab filter ($categoryLabel) · $esc"
    }
    override fun paletteCategoryLabel(category: String): String = category
    override val modelSelectorTitle: String = "Select Model"
    override val modelSelectorSyncingCli: String = "syncing CLI… · "
    override val modelScopeAll: String = "All"
    override fun modelScopeReady(count: Int): String = "Ready:$count"
    override val modelFilterPlaceholderWide: String = "Filter models (e.g. gpt, claude, gemini)..."
    override val modelFilterPlaceholderNarrow: String = "Filter..."
    override val modelEmptyUnauthenticated: String = "  No authenticated models (press Tab for All or run /login)"
    override val modelEmptyNoMatch: String = "  (no matching models)"
    override val modelKindReasoning: String = "reasoning"
    override val modelKindStandard: String = "standard"
    override val modelEffortLabel: String = "Effort"
    override val modelEffortNoneSelected: String = "Effort  No model selected"
    override fun modelEffortFixed(level: String): String = "Fixed ($level)"
    override val modelEffortFixedHint: String = "        Reasoning effort is fixed by this model"
    override val modelEffortUnsupported: String = "Not supported by this model (off)"
    override val modelEffortUnsupportedHint: String = "        Select a reasoning model to adjust effort"
    override fun modelSelectorHint(hasRefresh: Boolean, hasQuery: Boolean, width: Int): String {
        val escAction = if (hasQuery) "Esc clear" else "Esc close"
        return when {
            width < 46 -> "↑↓ model · ←→ effort · Enter · $escAction"
            hasRefresh && width >= 78 -> "↑↓ model · ←→ effort · Tab scope · Ctrl+R refresh · Enter select · $escAction"
            else -> "↑↓ model · ←→ effort · Tab scope · Enter select · $escAction"
        }
    }
    override val confirmModalHint: String = "←→/Tab switch · Enter choose · Y yes · N/Esc cancel"
    override val textInputSecretPlaceholder: String = "Paste or type secret..."
    override val textInputDefaultPlaceholder: String = "Type here..."
    override val textInputModalHint: String = "Enter submit · Ctrl+U clear · Esc cancel"
    override val multilineEditorPlaceholder: String = "Enter text (Enter for newline, Ctrl+S to save)..."
    override val multilineEditorHint: String = "Enter newline · Ctrl+S / Alt+Enter save · Esc cancel"
    override val multilineEditorTitleRight: String = "Ctrl+S save · Esc cancel"
    override val loginProviderPrefix: String = "Provider: "
    override val loginDeviceCodePrefix: String = "Device Code: "
    override val loginOpenPrefix: String = "Open: "
    override val loginAuthorizeInBrowser: String = "Authorize in browser:"
    override val loginApiKeyPlaceholder: String = "Paste or type API key..."
    override val loginTypeValuePlaceholder: String = "Type value..."
    override val loginCopiedDeviceCode: String = "✓ Copied device code"
    override val loginCopiedUrl: String = "✓ Copied URL"
    override val loginClipboardUnavailable: String = "Clipboard unavailable"
    override val loginHintSelect: String = "↑↓ navigate · Enter select · Esc cancel"
    override val loginHintInput: String = "Enter submit · Ctrl+U clear · Esc cancel"
    override val loginHintDeviceCode: String = "C copy code · U copy URL · Esc cancel"
    override val loginHintAuthUrl: String = "C copy URL · Esc cancel"
    override val loginHintCancelOnly: String = "Esc cancel"

    // --- Session Tree Picker ---
    override val treeEmpty: String = "Session tree is empty."
    override val treeEmptyEntries: String = "  (no session entries)"
    override val treeNoMatches: String = "  (no matching entries)"
    override val treeSearchPlaceholder: String = "Filter tree entries..."
    override val treeHintClear: String = "  Type filter  Esc clear"
    override val treeHintNav: String = "  ← parent  → child  Type filter  Esc close"
    override val treeTitle: String = "Session Tree"
    override val treeSummarizeTitle: String = "Session Tree (Summarize Branch)"

    // --- Activity, Toasts, Notices, Shortcuts ---
    override val activityWorking: String = "Working..."
    override val activityGenerating: String = "Generating response..."
    override val activityThinking: String = "Thinking..."
    override val activityResponding: String = "Responding..."
    override fun activityPreparingTool(name: String?): String =
        if (!name.isNullOrBlank()) "Preparing $name..." else "Preparing tool call..."
    override fun activityRunningTool(name: String, extraActive: Int): String =
        if (extraActive > 0) "Running $name (+$extraActive active)" else "Running $name"
    override fun activityRunningBash(preview: String): String = "Running bash: $preview"
    override fun activityCompacting(reason: String): String = "Compacting context ($reason)..."
    override fun activityRetrying(attempt: Int, maxAttempts: Int, delaySec: Long): String =
        "Retrying ($attempt/$maxAttempts) in ${delaySec}s..."
    override val activitySummarizingBranch: String = "Summarizing abandoned branch..."
    override val activityConnectingMcp: String = "Connecting MCP servers..."
    override val activityReconnectingMcp: String = "Reconnecting MCP..."
    override val activityProbingCli: String = "Probing local CLI backends..."
    override val ctrlCAgainToExit: String = "Press Ctrl+C again to exit"
    override val ctrlCCancelledFileLoad: String = "Cancelled file load · Press Ctrl+C again to exit"
    override val ctrlCCancelledBash: String = "Cancelled bash · Press Ctrl+C again to exit"
    override val ctrlCCancelledSummary: String = "Cancelled summary · Press Ctrl+C again to exit"
    override val ctrlCAborted: String = "Aborted · Press Ctrl+C again to exit"
    override val toastToolsExpandedKey: String = "✓ Tool outputs expanded (Ctrl+O)"
    override val toastToolsCollapsedKey: String = "✓ Tool outputs collapsed (Ctrl+O)"
    override val toastToolsExpanded: String = "✓ Tool outputs expanded"
    override val toastToolsCollapsed: String = "✓ Tool outputs collapsed"
    override val toastThinkingVisibleKey: String = "✓ Thinking blocks visible (Ctrl+T)"
    override val toastThinkingFoldedKey: String = "✓ Thinking blocks folded (Ctrl+T)"
    override val toastThinkingVisible: String = "✓ Thinking blocks visible"
    override val toastThinkingFolded: String = "✓ Thinking blocks folded"
    override fun toastThinkingLevel(level: String): String = "✓ Thinking level: $level"
    override val toastThinkingUnsupported: String = "Current model does not support thinking levels."
    override val toastInspectorFullscreenOnly: String = "Inspector rail is available in fullscreen TUI mode (/settings)."
    override val toastInspectorHidden: String = "Inspector hidden (Ctrl+B to show)"
    override fun toastInspectorEnabledNarrow(minCols: Int): String = "Inspector enabled (shows at >= $minCols cols)"
    override val toastInspectorVisible: String = "Inspector visible (Ctrl+B to hide)"
    override val toastClipboardEmpty: String = "Clipboard is empty or unavailable."
    override fun toastExternalEditorError(detail: String): String = "External editor error: $detail"
    override val toastExternalEditorCancelled: String = "External editor cancelled or unavailable."
    override val toastBusyCompacting: String = "Busy compacting/summarizing — wait a moment or press Esc to abort."
    override val toastTuiFullscreenSaved: String = "✓ TUI mode: fullscreen (saved)"
    override val toastTuiRegularSaved: String = "✓ TUI mode: regular (saved)"
    override val toastHardwareCursorEnabled: String = "✓ Hardware terminal cursor enabled (saved)"
    override val toastSoftwareCursorEnabled: String = "✓ Styled software cursor enabled (saved)"
    override val toastLoopDebugEnabled: String = "✓ Loop session debug enabled (saved)"
    override val toastLoopDebugDisabled: String = "✓ Loop session debug disabled (saved)"
    override val toastCopiedLastResponse: String = "✓ Copied last assistant response"
    override val toastCopyFailed: String = "Could not copy to clipboard."
    override val toastNothingToCopy: String = "No assistant response to copy yet."
    override val toastReloadBusy: String = "Cannot reload resources while busy; wait or press Esc first."
    override fun toastThemeSwitched(name: String): String = "Theme switched to '$name'"
    override fun toastCliModelsRefreshed(discoveredCount: Int): String =
        if (discoveredCount > 0) "✓ Refreshed CLI models ($discoveredCount discovered)"
        else "✓ CLI models refreshed (using default fallback)"
    override fun toastCliPermissionSet(policy: String): String = "✓ CLI permission policy: $policy"
    override fun toastSessionRenamed(name: String): String = "✓ Session renamed to \"$name\""
    override fun toastNewSession(shortId: String): String = "Started new session ($shortId)."
    override fun toastLoggedOut(providerId: String): String = "✓ Logged out of provider '$providerId'"
    override fun toastModelSwitched(provider: String, modelId: String, effort: String?, saved: Boolean): String {
        val effortPart = effort?.let { " · effort $it" }.orEmpty()
        val suffix = if (saved) "" else " (save failed)"
        return "✓ Model: $provider/$modelId$effortPart$suffix"
    }
    override fun toastModelTextOnlyWarning(provider: String, modelId: String): String =
        "Model $provider/$modelId is text-only; attached image(s) sent as text placeholder."
    override fun toastAttachedSummary(summary: String, textOnlyModelId: String?, warning: String?): String = when {
        textOnlyModelId != null -> "⚠ Text-only model ($textOnlyModelId) · $summary (/model to switch)"
        warning != null -> "$summary ($warning)"
        else -> "✓ $summary"
    }
    override fun toastSettingsSaveFailed(error: String?): String =
        if (error.isNullOrBlank()) "⚠ Failed to save settings.json" else "⚠ Failed to save settings: $error"
    override fun noticeUntrustedMcp(path: String): String =
        "Skipped untrusted project $path (restart with --trust-project to allow)."
    override fun noticeSteered(summary: String): String = "Steered: $summary"
    override fun noticeAttachedPrefix(labels: String): String = "_[Attached: $labels]_"
    override fun noticeImageAttachmentFallback(count: Int): String =
        if (count == 1) "(see attached image)" else "(see $count attached images)"
    override fun noticeMcpConnected(ok: Int, total: Int, toolsCount: Int): String =
        "MCP connected: $ok/$total server(s), $toolsCount tool(s)."
    override fun noticeCompacted(reason: String, tokensBefore: Long): String =
        "Context compacted ($reason; $tokensBefore tokens before)."
    override val noticeNothingToCompact: String = "Nothing to compact."
    override fun noticeRetryExhausted(error: String): String = "Retry exhausted: $error"
    override val noticeCannotNewSessionBusy: String = "Cannot start a new session while running; press Esc to abort first."
    override fun noticeCannotStartSession(msg: String?): String = "Cannot start a session: $msg"
    override fun noticeModelNotFound(arg: String): String = "Model not found: $arg"
    override fun noticeInvalidThinkingLevel(arg: String): String = "Invalid thinking level: $arg"
    override val noticeNoModelsRegistered: String = "No models registered."
    override fun noticeCliToolsExternal(provider: String, policy: String, bindInfo: String): String =
        "Tools are managed externally by $provider (policy=$policy$bindInfo). Use `/cli` to inspect backends or change permission policy."
    override fun noticeActiveTools(count: Int, list: String): String = "Active tools ($count): $list"
    override fun noticeStats(sessionId: String, user: Int, assistant: Int, toolCalls: Int, inputTok: Long, outputTok: Long, totalTok: Long): String =
        "Session $sessionId: $user user, $assistant assistant, $toolCalls tool calls • tokens in=$inputTok out=$outputTok total=$totalTok"
    override fun noticeSessionInfo(id: String, file: String, name: String): String =
        "Session ID: $id • file: $file • name: $name"
    override val noticeUsageName: String = "Usage: /name <session title>"
    override val noticeCannotSwitchBranchBusy: String = "Cannot switch branches while busy; press Esc to abort first."
    override val noticeUsageLabel: String = "Usage: /label <text> | /label <entryId> <text> | /label clear"
    override val noticeNoEntryToLabel: String = "No session entry available to label yet."
    override fun noticeLabelCleared(entryId: String): String = "Cleared label on entry $entryId."
    override fun noticeLabelSet(entryId: String, label: String): String = "Labeled entry $entryId as \"$label\"."
    override fun noticeLabelFailed(msg: String?): String = "Label failed: $msg"
    override val noticeCannotForkBusy: String = "Cannot fork session while busy; press Esc to abort first."
    override fun noticeForked(entryId: String, newSessionId: String): String = "Forked session from $entryId -> new session $newSessionId."
    override fun noticeForkFailed(msg: String?): String = "Fork failed: $msg"
    override val noticeNoUserMessagesToFork: String = "No user messages in current branch to fork from."
    override val noticeCannotResumeBusy: String = "Cannot switch sessions while busy; press Esc to abort first."
    override fun noticeResumed(sessionId: String, path: String?): String =
        if (path != null) "Resumed session $sessionId ($path)." else "Resumed session $sessionId."
    override fun noticeResumeFailed(msg: String?): String = "Resume failed: $msg"
    override fun noticeNoMatchingSessions(dir: String): String = "No matching sessions found in $dir."
    override fun noticeThemeNotFound(name: String, available: String): String =
        "Theme '$name' not found. Available: $available"
    override fun noticeExportedHtml(path: String): String = "Exported HTML to $path"
    override fun noticeExportFailed(msg: String?): String = "Export failed: $msg"
    override fun noticeReloadedResources(skills: Int, templates: Int, contextFiles: Int): String =
        "Reloaded resources: $skills skills, $templates templates, $contextFiles context files."
    override fun noticeReloadedResourcesWithMcp(skills: Int, templates: Int, contextFiles: Int, mcpServers: Int): String =
        "Reloaded resources: $skills skills, $templates templates, $contextFiles context files, $mcpServers MCP server(s)."
    override fun noticeTreeNavCancelled(): String = "Tree navigation cancelled by extension."
    override fun noticeTreeSwitched(entryId: String, summarized: Boolean): String =
        "Switched branch to $entryId${if (summarized) " (branch summarized)" else ""}."
    override fun noticeTreeFailed(msg: String?): String = "Tree navigation failed: $msg"
    override val noticeCliRegistryUnavailable: String = "Local CLI backend registry is not enabled in this session."
    override fun noticeCliCurrentPermission(policy: String): String =
        "Current CLI permission policy: $policy. Usage: /cli permission <ask|accept-edits|auto|plan|yolo>"
    override fun noticeCliInvalidPermission(raw: String): String =
        "Invalid CLI permission policy '$raw'. Valid: ask, accept-edits, auto, plan, yolo"
    override val noticeCliUsage: String = "Usage: /cli [status | models | permission <ask|accept-edits|auto|plan|yolo>]"
    override val noticeMcpDisabled: String = "MCP is disabled or no MCP servers are configured (use `pik mcp add`)."
    override val noticeMcpNoneConfigured: String = "No MCP servers configured."
    override val noticeMcpServersHeader: String = "MCP servers:"
    override val noticeMcpReconnectBusy: String = "Cannot reconnect MCP servers while busy."
    override fun noticeMcpReconnectedOne(target: String, status: String, tools: Int): String =
        "MCP '$target': $status ($tools tools)"
    override fun noticeMcpReconnectFailed(msg: String?): String = "MCP reconnect failed: $msg"
    override fun noticeMcpReconnectedAll(ok: Int, total: Int): String = "Reconnected MCP: $ok/$total connected."
    override val noticeMcpUsage: String = "Usage: /mcp [status|list|paths|reconnect [server]]"
    override val noticeMcpConfigPathsHeader: String = "MCP config paths:"
    override val noticeMcpGlobalPathLabel: String = "global"
    override val noticeMcpProjectPathLabel: String = "project"
    override val noticeMcpAddReloadHint: String =
        "Add servers via `pik mcp add ...` or edit mcp.json (press E in /env), then run `/reload` or `/mcp reconnect`."
    override fun noticeMcpCliInheritHint(provider: String): String =
        "Note: active CLI backend '$provider' uses mcpMode=inherit (managed by external CLI)."
    override fun noticeSkillsHeader(count: Int): String = "Skills ($count loaded):"
    override val noticeSkillsDirectoriesHeader: String = "Scan directories (later overrides earlier):"
    override val noticeSkillsNoneHint: String =
        "No skills loaded yet. Place <name>/SKILL.md in a directory above and run `/reload`."
    override val noticeSkillsUsage: String = "Usage: /skills [list | paths]"
    override val skillsScopeGlobalShared: String = "global-shared"
    override val skillsScopeGlobalAgent: String = "global"
    override val skillsScopeProjectShared: String = "project-shared"
    override val skillsScopeProjectAgent: String = "project"
    override val pathExistsTag: String = "exists"
    override val pathMissingTag: String = "not created"
    override val pathUntrustedTag: String = "untrusted"
    override val pathTrustedTag: String = "trusted"
    override val capabilitiesTitle: String = "Capabilities & Directories"
    override val capabilitiesTabOverview: String = "Overview"
    override val capabilitiesTabSkills: String = "Skills"
    override val capabilitiesTabMcp: String = "MCP"
    override val capabilitiesTabPromptsContext: String = "Prompts & Context"
    override val capabilitiesHintWide: String = "↑↓ select · Tab switch · Enter act · E edit mcp.json · R reload · C copy · Esc close"
    override val capabilitiesHintCompact: String = "↑↓ · Tab · Enter · E edit · R reload · C copy · Esc"
    override val capabilitiesSectionSkillsDirs: String = "SKILLS DIRECTORIES"
    override val capabilitiesSectionMcpConfigs: String = "MCP CONFIG FILES"
    override val capabilitiesSectionPromptsDirs: String = "PROMPT TEMPLATES"
    override val capabilitiesSectionContextFiles: String = "CONTEXT FILES"
    override val capabilitiesEditMcpAction: String = "edit"
    override val capabilitiesCopyPathAction: String = "copy"
    override val capabilitiesInsertSkillAction: String = "insert"
    override val capabilitiesInsertPromptAction: String = "insert"
    override val capabilitiesReconnectAction: String = "reconnect"
    override val capabilitiesEmptySkills: String = "No skills loaded — place <name>/SKILL.md in a skills dir, then press R."
    override val capabilitiesEmptyMcp: String = "No MCP servers configured — press E to edit global mcp.json."
    override val capabilitiesEmptyPrompts: String = "No prompt templates loaded (.md files in global or project prompts dir)."
    override val capabilitiesEmptyContext: String = "No AGENTS.md / CLAUDE.md context files loaded."
    override val capabilitiesMcpDisabledBanner: String = "MCP is disabled for this session (--no-mcp)."
    override fun capabilitiesMcpCliInheritBanner(provider: String): String =
        "Active CLI backend '$provider' uses mcpMode=inherit (managed by external CLI)."
    override val capabilitiesUntrustedProjectBanner: String =
        "Project .pik/mcp.json is untrusted (restart with --trust-project to allow)."
    override fun toastCopiedPath(path: String): String = "✓ Copied path: $path"
    override fun toastMcpConfigSavedReloading(path: String): String = "✓ Saved $path · reloading MCP..."
    override fun toastMcpConfigInvalidJson(msg: String?): String =
        "⚠ Invalid JSON in mcp.json (not saved): ${msg ?: "parse error"}"
    override val toastMcpConfigUnchanged: String = "mcp.json unchanged."
    override fun toastReloadedSheetSummary(skills: Int, mcpOk: Int, mcpTotal: Int): String =
        "✓ Reloaded: $skills skills · $mcpOk/$mcpTotal MCP"
    override val noticeAuthManagerMissing: String = "AuthManager is not configured in this session."
    override fun noticeUnknownProvider(arg: String, supported: String): String =
        "Unknown provider '$arg'. Supported: $supported"
    override fun noticeNoCredentialsForProvider(providerId: String): String =
        "No stored credentials found for provider '$providerId'."
    override val noticeNoCredentialsToLogout: String = "No stored provider credentials to log out from."
    override fun noticeLoginFailed(providerId: String, msg: String): String = "Login failed for $providerId: $msg"
    override fun noticeLoginSavedWarn(baseLabel: String, provider: String, modelId: String, err: String): String =
        "$baseLabel and selected $provider/$modelId, but failed to save settings.json: $err"
    override fun toastLoginSuccess(baseLabel: String, provider: String?, modelId: String?, saveFailed: Boolean): String = when {
        provider != null && modelId != null && saveFailed -> "✓ $baseLabel · $provider/$modelId (save failed)"
        provider != null && modelId != null -> "✓ $baseLabel · default: $provider/$modelId"
        else -> "✓ $baseLabel"
    }
    override val loginSelectRegion: String = "Select Region"
    override val loginSelectGlmPlaceholder: String = "Select GLM endpoint..."
    override val loginFilterProvidersPlaceholder: String = "Filter providers..."
    override val loginProviderStatusReady: String = "● ready"
    override val loginProviderStatusNotLoggedIn: String = "○ not logged in"
    override val loginSelectProviderTitle: String = "Login · Select Provider"
    override val loginModalTitlePrefix: String = "Login · "
    override val logoutTitle: String = "Logout Provider"
    override val logoutPlaceholder: String = "Filter stored providers..."
    override val logoutRemoveDesc: String = "Remove stored credentials"
    override val selectThinkingTitle: String = "Select Thinking Level"
    override val selectThinkingPlaceholder: String = "Filter thinking levels..."
    override val mcpServersTitle: String = "MCP Servers"
    override val mcpServersPlaceholder: String = "Filter MCP servers..."
    override val mcpEnterReconnect: String = "Enter reconnect"
    override val selectThemeTitle: String = "Select Theme"
    override val selectThemePlaceholder: String = "Filter themes (Neva dark/light, Gris A/B/C, classic)..."
    override val forkModalTitle: String = "Fork From User Message"
    override val forkFilterPlaceholder: String = "Filter user messages..."
    override val resumeModalTitle: String = "Resume Session"
    override val resumeFilterPlaceholder: String = "Filter sessions by name or prompt..."
    override fun resumeMessagesDesc(count: Int): String = "$count msgs"
    override val slashHelpText: String = """
        Slash commands & shortcuts:
          Ctrl+K / /palette      Command Palette (search models, actions, themes, sessions)
          Ctrl+B / /inspector    Toggle Inspector side rail (fullscreen >= 108 cols)
          /settings              Configure language, theme, TUI mode, inspector, compaction, retry
          /language [auto|en|zh] Switch UI language (alias: /lang)
          /model [spec]          Switch model & reasoning effort (picker + Effort slider)
          /thinking [level]      Set thinking level (off|minimal|low|medium|high|xhigh|max)
          /tree [--summarize]    Browse & switch session branches
          /label [id] <text>     Bookmark current leaf or entry ID (`clear` to remove)
          /fork [entryId]        Fork session from an earlier user message
          /resume [query]        Resume a recent session
          /theme [name]          Switch UI theme
          /export [file.html]    Export session transcript to HTML
          /copy                  Copy last assistant response
          /login [provider]      Manage provider authentication
          /logout [provider]     Remove stored credentials
          /reload                Reload settings, keybindings, skills, templates, models.json, mcp.json
          /env                   Open Capabilities & Directories sheet (Skills / MCP / Prompts / Context)
          /skills [list|paths]   Open Skills tab or inspect discovery directories
          /mcp [list|paths|reconnect]  Open MCP tab, show config paths, or reconnect
          /cli [status|models|permission]  Inspect local CLI backends & permissions
          /tools                 List active built-in and MCP tools
          /stats                 Show session token & cost stats
          /session               Show current session ID and file
          /name <title>          Rename current session
          /compact [hint]        Compact conversation context
          /new, /clear           Start a fresh session
          /loop [cmd]            Loop Studio & autonomous multi-role loops (Alt+0..9, Alt+P)
          /quit, /exit           Exit interactive mode
          !cmd / !!cmd           Run shell command (Esc cancels; !! excludes from context)
          Ctrl+O / Ctrl+T        Expand/collapse tools · Show/fold thinking
          Ctrl+V / Alt+V         Paste clipboard text, image, or files
          Ctrl+L / Ctrl+P        Open model picker · Cycle model
          Shift+Tab / Ctrl+G     Cycle thinking · Edit in external editor
          Alt+Enter / Alt+Up     Queue follow-up · Restore queued messages
          PgUp/PgDn, Ctrl+Home/End  Scroll transcript in fullscreen mode
    """.trimIndent()
    override val hotkeysText: String get() = slashHelpText

    // --- Autocomplete descriptions ---
    override val cmdDescLoop: String = "Open Loop Studio or manage autonomous loops"
    override val cmdDescPalette: String = "Open Command Palette (Ctrl+K)"
    override val cmdDescInspector: String = "Toggle Inspector side rail (Ctrl+B)"
    override val cmdDescHelp: String = "Show commands and shortcuts"
    override val cmdDescHotkeys: String = "Show keyboard shortcuts"
    override val cmdDescModel: String = "Switch model and reasoning effort"
    override val cmdDescThinking: String = "Set thinking level"
    override val cmdDescMcp: String = "Open MCP sheet, inspect config paths, or reconnect"
    override val cmdDescSkills: String = "Open Skills sheet or inspect discovery directories"
    override val cmdDescEnv: String = "Open Capabilities & Directories sheet (Skills / MCP / Prompts / Context)"
    override val cmdDescCli: String = "Inspect CLI backends or switch permission policy"
    override val cmdDescTree: String = "Browse and switch session branches"
    override val cmdDescTreeSummarize: String = "Summarize abandoned branch on switch"
    override val cmdDescLabel: String = "Bookmark current leaf or entry ID"
    override val cmdDescFork: String = "Fork session from an earlier message"
    override val cmdDescResume: String = "Resume a recent session"
    override val cmdDescSettings: String = "Configure language, theme, TUI mode, and behavior"
    override val cmdDescLanguage: String = "Switch UI language (auto / en / zh)"
    override val cmdDescTheme: String = "Switch active color theme"
    override val cmdDescExport: String = "Export current session to HTML"
    override val cmdDescCopy: String = "Copy last assistant response"
    override val cmdDescLogin: String = "Manage provider authentication"
    override val cmdDescLogout: String = "Remove stored credentials"
    override val cmdDescReload: String = "Reload settings, skills, templates, and models"
    override val cmdDescTools: String = "List active built-in and MCP tools"
    override val cmdDescStats: String = "Show token usage and cost"
    override val cmdDescSession: String = "Show session ID and file path"
    override val cmdDescName: String = "Set session display name"
    override val cmdDescCompact: String = "Compact conversation context"
    override val cmdDescNew: String = "Start a new session"
    override val cmdDescClear: String = "Start a new session and clear transcript"
    override val cmdDescQuit: String = "Exit interactive mode"
    override val cmdDescExit: String = "Exit interactive mode"
    override val cmdDescExtensionFallback: String = "Extension command"

    // --- Command Palette entries ---
    override val palTuiToRegular: String = "TUI Mode: Switch to Regular (Inline)"
    override val palTuiToFullscreen: String = "TUI Mode: Switch to Fullscreen"
    override val palHideInspector: String = "Hide Inspector Rail"
    override val palShowInspector: String = "Show Inspector Rail"
    override val palCollapseTools: String = "Collapse Tool Outputs"
    override val palExpandTools: String = "Expand Tool Outputs"
    override val palFoldThinking: String = "Fold Thinking Blocks"
    override val palShowThinking: String = "Show Thinking Blocks"
    override val palCycleThinking: String = "Cycle Thinking Level"
    override val palProviderAuth: String = "Provider Auth / Login"
    override val palUseSoftwareCursor: String = "Use Styled Software Cursor"
    override val palUseHardwareCursor: String = "Use Hardware Terminal Cursor (IME)"
    override val palOpenSettings: String = "Open Settings"
    override fun palLanguageSwitch(targetLabel: String): String = "Language: $targetLabel"
    override val palReloadResources: String = "Reload Resources (Skills / MCP / Templates / Context)"
    override val palOpenCapabilities: String = "Capabilities & Directories (Skills / MCP / Prompts / Context)"
    override val palEditMcpConfig: String = "MCP: Edit Global mcp.json in External Editor"
    override val palCompactContext: String = "Compact Conversation Context"
    override val palCopyLastResponse: String = "Copy Last Assistant Response"
    override val palLoopDebugOn: String = "Loop Session Debug: Enable Parameter Inspection"
    override val palLoopDebugOff: String = "Loop Session Debug: Disable Parameter Inspection"
    override val palLoopPause: String = "Loop: Pause Execution"
    override val palLoopResume: String = "Loop: Resume Execution"
    override val palLoopStep: String = "Loop: Single Step"
    override val palLoopStop: String = "Loop: Stop Active Run"
    override val palLoopOpenStudio: String = "Loop: Open Loop Studio (AI Draft & Blueprints)"
    override val palLoopAiDraft: String = "Loop: One-Line AI Blueprint Draft"
    override fun palLoopStudioPreset(presetName: String): String = "Loop Studio: $presetName"
    override val palBrowseTree: String = "Browse Session Tree"
    override val palResumeSession: String = "Resume Recent Session"
    override val palForkMessage: String = "Fork From Earlier Message"
    override val palExportHtml: String = "Export Session to HTML"
    override val palNewSession: String = "Start Fresh Session"
    override fun palThemeItem(name: String): String = "Theme: $name"
    override val palThemeActive: String = "active"

    // --- Loop Studio & Modals ---
    override val loopStudioTitle: String = "Loop Studio · Role-First Workbench"
    override val loopLastUsedBadge: String = "(last used)"
    override val loopLastUsedShort: String = "last"
    override fun loopLoadTemplateFailed(spec: String, msg: String?): String = "Failed to load template '$spec': $msg"
    override val loopNewRoleTitle: String = "New Loop Role"
    override fun loopEditRoleTitle(roleId: String): String = "Edit Loop Role · @$roleId"
    override val loopInheritModelLabel: String = "(Inherit session default)"
    override val loopInheritModelDesc: String = "Follow active session model"
    override fun loopPickModelPlaceholder(current: String): String = "Search models (current: $current)..."
    override val loopPickModelTitle: String = "Select Model for Role"
    override val loopEditRolePromptTitle: String = "Edit Role System Prompt"
    override val loopEditRolePromptHint: String = "Write system prompt for this role (Ctrl+S save, Esc back):"
    override fun loopSaveGlobalRoleFailed(msg: String?): String = "Failed to save global role: $msg"
    override fun loopSaveProjectRoleFailed(msg: String?): String = "Failed to save project role: $msg"
    override val loopExpandAiDraftTitle: String = "✦ Detailed AI Draft Prompt"
    override val loopExpandAiDraftPrompt: String = "Describe roles, loop stages, verification commands, or review rules (Ctrl+S generate, Esc back):"
    override fun loopDeleteRoleFailed(msg: String?): String = "Failed to delete role: $msg"
    override fun loopBatchSaveGlobalDesc(count: Int): String = "Reuse all $count AI role(s) across projects"
    override fun loopBatchSaveProjectDesc(count: Int): String = "Share all $count AI role(s) with this repo"
    override val loopBatchSaveGlobalLabel: String = "Save to global roles (~/.pik/agent/agents/*.md)"
    override val loopBatchSaveProjectLabel: String = "Save to project roles (.pik/agents/*.md)"
    override fun loopBatchSavePlaceholder(count: Int): String = "Choose destination for $count AI role(s)..."
    override fun loopBatchSaveSuccess(count: Int): String = "✓ Saved $count AI role(s)"
    override fun loopBatchSaveFailed(msg: String?): String = "Batch save failed: $msg"
    override fun loopBatchSaveTitle(count: Int): String = "Save AI Roles ($count)"
    override fun loopEditNodeTitle(nodeId: String): String = "Edit Node · $nodeId"
    override fun loopEditStepPromptTitle(nodeId: String): String = "Edit Step Prompt · $nodeId"
    override val loopEditStepPromptHint: String = "Write step prompt template (Ctrl+S save, Esc back):"
    override val loopTemplatePickerPlaceholder: String = "Choose a preset or saved blueprint JSON..."
    override fun loopLoadFailed(msg: String?): String = "Load failed: $msg"
    override val loopTemplatePickerTitle: String = "Load Loop Template / Blueprint"
    override val loopNarrowAiDraftPrompt: String = "✦ One-line AI Draft (generates full roles & blueprint):"
    override val loopNarrowAiDraftPlaceholder: String = "e.g. Plan, implement, and review with rework"
    override val loopNarrowAiDraftTitle: String = "✦ One-Line AI Draft"
    override val loopSavePlanIdPrompt: String = "Blueprint ID (saved to loops/<id>.json):"
    override val loopSavePlanIdPlaceholder: String = "e.g. feature-dev-loop"
    override fun loopSavePlanGlobalLabel(id: String): String = "Save globally (~/.pik/agent/loops/$id.json)"
    override val loopSavePlanGlobalDesc: String = "Available across projects"
    override fun loopSavePlanProjectLabel(id: String): String = "Save to project (.pik/loops/$id.json)"
    override val loopSavePlanProjectDesc: String = "Shared with repo"
    override val loopSavePlanScopePlaceholder: String = "Choose save location..."
    override fun loopSavePlanSuccess(path: String): String = "✓ Saved blueprint → $path"
    override fun loopSavePlanFailed(msg: String?): String = "Failed to save blueprint: $msg"
    override val loopSavePlanScopeTitle: String = "Blueprint Destination"
    override val loopSavePlanIdTitle: String = "Save LoopPlan JSON"
    override fun loopRestoredLastTemplate(name: String): String = "✓ Restored last template \"$name\""

    // LoopStudioModal internals
    override val studioUnsavedTag: String = " · unsaved"
    override val studioAiDraftingTag: String = " · drafting..."
    override fun studioAiRolesBadge(count: Int): String = " · $count AI"
    override fun studioSavedPlanBanner(path: String): String = "✓ Saved blueprint → $path"
    override val studioAiDraftingHint: String = "Generating roles and blueprint..."
    override fun studioAiDraftDoneBanner(planName: String, repaired: Boolean, mappedRoles: Int, aiRoles: Int, steps: Int, warnings: Int): String {
        val repairTag = if (repaired) " (repaired)" else ""
        val warnTag = if (warnings > 0) " · $warnings note(s)" else ""
        val saveTip = if (aiRoles > 0) " · W save AI roles" else ""
        return "✓ Drafted \"$planName\"$repairTag: $mappedRoles roles ($aiRoles new) / $steps steps$warnTag$saveTip"
    }
    override fun studioAiDraftFailedBanner(msg: String): String = "✖ AI draft failed: $msg"
    override val studioAiDraftCancelledBanner: String = "AI draft cancelled; kept current draft"
    override val studioEscCloseWarnBanner: String = "Unsaved draft: press Esc again to discard, or Ctrl+S to save"
    override val studioEnterPromptFirstBanner: String = "Enter a short prompt first, e.g. plan, implement, and review"
    override fun studioInsertedRoleBanner(roleId: String): String = "Inserted @$roleId into blueprint"
    override fun studioCreatedRoleBanner(roleId: String): String = "✓ Created role @$roleId"
    override fun studioUpdatedRoleBanner(roleId: String): String = "✓ Updated role @$roleId"
    override fun studioBuiltinRoleProtectedBanner(roleId: String): String = "Built-in role @$roleId cannot be deleted (press E to edit & save copy)"
    override fun studioDeletedRoleBanner(roleId: String): String = "Deleted role @$roleId"
    override val studioMovedUpBanner: String = "Moved node up"
    override val studioMovedDownBanner: String = "Moved node down"
    override fun studioUpdatedNodeBanner(nodeId: String): String = "✓ Updated node $nodeId"
    override fun studioInsertedStepBanner(roleId: String): String = "Inserted @$roleId step"
    override fun studioReboundStepBanner(nodeId: String, roleId: String): String = "Rebound $nodeId to @$roleId"
    override val studioWrappedRepeatBanner: String = "Wrapped node in Repeat loop"
    override fun studioAddedParallelBanner(roleId: String): String = "Added Parallel lane (@$roleId)"
    override fun studioUpdatedBranchBanner(nodeId: String): String = "✓ Updated Branch $nodeId"
    override fun studioWrappedBranchBanner(roleId: String): String = "Wrapped in Branch (REVISE → @$roleId)"
    override val studioDeletedNodeBanner: String = "Deleted/unwrapped node"
    override val studioNoAiRolesToSaveBanner: String = "No unsaved AI roles"
    override fun studioBatchSavedBanner(count: Int, dir: String): String = "✓ Saved $count AI role(s) to $dir"
    override fun studioLoadedTemplateBanner(planName: String): String = "Loaded template \"$planName\""
    override val studioUndoneBanner: String = "Undone"
    override val studioRedoneBanner: String = "Redone"
    override val studioNothingToUndoBanner: String = "Nothing to undo"
    override val studioNothingToRedoBanner: String = "Nothing to redo"
    override fun studioValidationBlockedBanner(count: Int, firstPath: String, firstMsg: String): String =
        "✖ Blocked ($count error${if (count == 1) "" else "s"}): $firstPath — $firstMsg"
    override val studioNarrowTabRoles: String = "1 Roles"
    override val studioNarrowTabSteps: String = "2 Steps"
    override val studioNarrowTabGoalRun: String = "3 Goal&Run"
    override val studioBlueprintLabel: String = "Plan: "
    override val studioMappingLabel: String = "Map: "
    override fun studioMappingSummary(roles: Int, steps: Int, aiRoles: Int): String = "$roles roles · $steps steps · $aiRoles AI"
    override val studioNarrowFooterRoles: String = "Enter add · N new · E edit · W save AI · Tab view · Ctrl+Enter run · Esc"
    override val studioNarrowFooterSteps: String = "E edit · R role · Shift+R repeat · P parallel · B branch · Ctrl+Enter run · Esc"
    override val studioNarrowFooterGoalRun: String = "Alt+G AI draft · W save AI · Ctrl+S save · Ctrl+Enter run · Esc"
    override fun studioAiPhaseRepairing(attempt: Int): String = "Auto-repairing blueprint (pass $attempt)"
    override val studioAiPhaseValidating: String = "Validating blueprint"
    override val studioAiPhaseDrafting: String = "Drafting roles & blueprint"
    override val studioEscCancelPill: String = "[Esc cancel]"
    override val studioRequirementLabel: String = "   Prompt: "
    override val studioAiDraftBadge: String = "✦ AI Draft "
    override val studioAiDraftFocusPill: String = "[Enter draft · Ctrl+E expand]"
    override val studioAiDraftIdlePill: String = "[Alt+G focus]"
    override val studioAiDraftPlaceholder: String = "Describe roles & flow, e.g. write tests, implement, then review..."
    override fun studioRolesHeader(mapped: Int, total: Int, aiCount: Int): String {
        val ai = if (aiCount > 0) " · ${aiCount}AI" else ""
        return " ($mapped/$total$ai)"
    }
    override val studioRoleFilterPlaceholder: String = "Filter roles..."
    override val studioRoleToolsLabel: String = "Tools: "
    override val studioRoleAllTools: String = "all tools"
    override val studioRolePromptEmpty: String = "(no system prompt yet; press E to edit)"
    override val studioRoleNoMatch: String = "(no matching roles)"
    override val studioOtherRolesDivider: String = "── Other Available Roles ──"
    override fun studioSeqItems(count: Int): String = "$count items"
    override fun studioParallelTracksCount(count: Int): String = "$count tracks"
    override val studioRoleMissingBadge: String = "[missing!]"
    override fun studioRolesFooter(aiCount: Int): String {
        val w = if (aiCount > 0) " · W save AI($aiCount)" else ""
        return "Enter add · N new · E edit$w"
    }
    override fun studioStepsHeader(planName: String, stepCount: Int): String = " ($planName · $stepCount steps)"
    override val studioStepsFooter: String = "E edit · R role · Shift+R repeat · P parallel · B branch · Alt↑↓ move · X del"
    override fun studioNodeStepTitle(id: String, roleId: String, reuse: Boolean): String =
        "Step $id · @$roleId · ${if (reuse) "reuse session" else "fresh session"}"
    override fun studioNodeRepeatTitle(id: String, maxIter: Int): String = "Repeat $id · max $maxIter rounds"
    override val studioNodeRepeatHint: String = "Press E for iterations/stop/trigger · Shift+R to nest"
    override fun studioNodeParallelTitle(id: String, join: String): String = "Parallel $id · join=$join"
    override fun studioNodeParallelTracks(tracks: String): String = "Tracks: $tracks"
    override fun studioNodeBranchTitle(id: String, cases: String): String = "Branch $id · cases=[$cases]"
    override val studioNodeBranchHint: String = "Press E to edit selector, cases, or fallback"
    override fun studioNodeSequenceTitle(id: String, count: Int): String = "Sequence $id · $count child(ren)"
    override val studioNodeSequenceHint: String = "Press Enter in Roles pane to append a step here"
    override val studioGoalLabel: String = "Goal "
    override val studioGoalPlaceholder: String = "Enter loop goal (auto-filled by AI draft)..."
    override val studioGoalEmptyHint: String = "(press G to set goal; auto-filled by AI draft)"
    override fun studioValidationPassed(roles: Int, steps: Int, warnings: Int): String {
        val w = if (warnings > 0) " · ⚠ $warnings warning(s)" else ""
        return "  ✓ Valid · $roles roles · $steps steps · ready$w"
    }
    override fun studioValidationFailed(errors: Int, firstPath: String, firstMsg: String): String =
        "  ✖ Invalid ($errors): $firstPath — $firstMsg"
    override fun studioGlobalFooterWide(aiCount: Int): String {
        val w = if (aiCount > 0) " · W save AI($aiCount)" else ""
        return "Alt+G AI draft · Tab pane$w · T templates · U undo · Ctrl+S save · Ctrl+Enter run · Esc close"
    }

    // LoopRoleEditorModal
    override val roleErrInvalidId: String = "Invalid Role ID: use letters, digits, . _ - (e.g. sec-reviewer)"
    override val roleIdPlaceholder: String = "e.g. doc-writer / sec-reviewer"
    override val roleIdFixedTag: String = "(fixed)"
    override val roleDescLabel: String = "Description"
    override val roleDescPlaceholder: String = "One-line duty, e.g. Review changes and approve"
    override val roleModelLabel: String = "Model"
    override fun roleModelPlaceholder(hasPicker: Boolean): String =
        if (hasPicker) "Inherit default (Enter to pick)" else "Inherit default"
    override val roleThinkingLabel: String = "Thinking"
    override val roleInheritDefault: String = "default (inherit)"
    override val roleAccessLabel: String = "Access"
    override val roleReadOnlyValue: String = "RO (read-only)"
    override val roleReadWriteValue: String = "RW (read/write)"
    override val roleCliPolicyLabel: String = "CLI policy"
    override val roleToolsLabel: String = "Tools"
    override val roleToolsPlaceholder: String = "Blank = all tools, or read, grep, find, ls"
    override val roleNoToolsLabel: String = "Disable tools"
    override val roleNoToolsTrue: String = "true (text only)"
    override val roleMcpLabel: String = "MCP"
    override val roleMcpEnabled: String = "true (on)"
    override val roleMcpDisabled: String = "false (off)"
    override fun rolePromptLinesSuffix(lines: Int): String = " [${lines}L · Ctrl+E]"
    override val rolePromptPlaceholder: String = "Role duties, constraints, and expected verdicts..."
    override val rolePromptEmptyPreview: String = "(not set; Ctrl+E for multiline)"
    override val roleSaveScopeLabel: String = "Save to"
    override val roleScopeInline: String = "Plan only (Inline)"
    override val roleScopeGlobal: String = "Global (~/.pik/agent/agents)"
    override val roleScopeProject: String = "Project (.pik/agents)"
    override val roleProjectUntrusted: String = "(untrusted)"
    override val roleEditorHintNarrow: String = "↑↓ field · ←→ opt · Ctrl+E prompt · Ctrl+S save · Esc"
    override val roleEditorHintWide: String = "↑↓/Tab field · ←→ toggle · Ctrl+E multiline prompt · Ctrl+S save · Esc cancel"

    // LoopNodeEditorModal
    override val nodeErrEmptyVerdict: String = "Enter a verdict key (e.g. REVISE / BLOCKED)"
    override val nodeErrInvalidId: String = "Invalid node ID: use letters, digits, . _ -"
    override val nodeErrMaxIterPositive: String = "maxIterations must be a positive integer"
    override val nodeErrBranchNeedsCase: String = "Branch requires at least one case or otherwise fallback"
    override val nodeStepRoleLabel: String = "Role"
    override val nodeStepPromptLabel: String = "Prompt"
    override val nodeStepPromptPlaceholder: String = "What this step should do and output..."
    override fun nodeStepPromptLines(lines: Int): String = " [${lines}L·Ctrl+E]"
    override val nodeStepSessionLabel: String = "Session"
    override val nodeStepSessionReuse: String = "ReuseRole (keep session)"
    override val nodeStepSessionFresh: String = "Fresh (new each round)"
    override val nodeStepVerifierCmdLabel: String = "Verifier cmd"
    override val nodeStepVerifierCmdPlaceholder: String = "Optional, e.g. npm test / ./gradlew test"
    override val nodeStepVerifierVerdictsLabel: String = "Verify verdicts"
    override val nodeStepVerifierVerdictsPlaceholder: String = "Blank = every run, or DONE, APPROVED"
    override val nodeStepReadSlotsLabel: String = "Read slots"
    override val nodeStepReadSlotsPlaceholder: String = "Blackboard keys, e.g. plan_notes"
    override val nodeStepWriteSlotLabel: String = "Write slot"
    override val nodeStepWriteSlotPlaceholder: String = "Optional key, e.g. plan_notes"
    override val nodeStepConsumeMbLabel: String = "Consume mail"
    override val nodeStepPublishMbLabel: String = "Publish mail"
    override val nodeStepChannelPlaceholder: String = "Optional channel"
    override val nodeStepApprovalLabel: String = "Approval gate"
    override val nodeStepApprovalTrue: String = "true (pause for approval)"
    override val nodeStepOnErrorLabel: String = "On error"
    override val nodeRepeatMaxIterLabel: String = "Max rounds"
    override val nodeRepeatStopKindLabel: String = "Stop when"
    override val nodeRepeatTargetVerdict: String = "Verdict"
    override val nodeRepeatTargetVerdicts: String = "Verdicts"
    override val nodeRepeatCheckCommand: String = "Command"
    override val nodeRepeatNoArgs: String = "(none)"
    override val nodeRepeatSourceStep: String = "From step"
    override val nodeRepeatExpectedValue: String = "Expected"
    override val nodeRepeatOptional: String = "(optional)"
    override val nodeRepeatSourceStepPlaceholder: String = "Blank = last step, or step-reviewer"
    override val nodeRepeatTriggerKindLabel: String = "Trigger"
    override val nodeRepeatTriggerArgLabel: String = "Trigger arg"
    override val nodeRepeatTriggerMsHint: String = "Milliseconds, e.g. 3000"
    override val nodeRepeatTriggerMailHint: String = "Mailbox channel, e.g. review_queue"
    override val nodeRepeatCloseMbLabel: String = "Close channels"
    override val nodeRepeatCloseMbPlaceholder: String = "Comma-separated channels"
    override val nodeSeqStopVerdictsLabel: String = "Early stop"
    override val nodeSeqStopVerdictsPlaceholder: String = "Optional, e.g. DONE, APPROVED"
    override val nodeParallelJoinLabel: String = "Join policy"
    override val nodeParallelWsPolicyLabel: String = "Workspace"
    override fun nodeParallelTrackLabel(trackId: String): String = "Track $trackId"
    override val nodeBranchSelectorLabel: String = "Selector"
    override val nodeBranchSelectorArgLabel: String = "Selector arg"
    override val nodeBranchSelectorBbHint: String = "Blackboard key"
    override val nodeBranchSelectorStepHint: String = "Optional stepId (blank = previous)"
    override val nodeBranchDeleteHint: String = "[D delete]"
    override val nodeBranchAddKeyLabel: String = "+ Add Case"
    override val nodeBranchAddKeyPlaceholder: String = "e.g. REVISE (Enter add)"
    override val nodeBranchAddRoleLabel: String = "+ Case Role"
    override val nodeBranchEnterToAdd: String = " (Enter add)"
    override val nodeBranchOtherwiseLabel: String = "otherwise"
    override fun nodeBranchOtherwiseEnabled(target: String): String = "on → $target"
    override val nodeBranchOtherwiseDisabled: String = "off (Space toggle)"
    override val nodeEditorHintBranch: String = "↑↓ field · ←→ opt · Enter add · D del · Ctrl+S save · Esc"
    override val nodeEditorHintStep: String = "↑↓ field · ←→ opt · Ctrl+E prompt · Ctrl+S save · Esc"
    override val nodeEditorHintDefault: String = "↑↓ field · ←→ opt · Ctrl+S save · Esc"
    override val nodeWsShared: String = "SharedCwd (shared)"
    override val nodeWsReadOnly: String = "ReadOnlyCwd (read-only)"
    override val nodeWsWorktree: String = "GitWorktree (isolated branch)"

    // LoopTuiComponents & LoopTuiController
    override val loopStatusRunning: String = "● LOOP"
    override val loopStatusPaused: String = "‖ PAUSED"
    override val loopStatusDone: String = "✓ DONE"
    override val loopStatusFail: String = "✗ FAIL"
    override val loopOverviewTab: String = "0:Overview"
    override fun loopStepsCount(count: Int): String = "$count steps"
    override fun loopOverviewHeading(planName: String, runId: String): String = "Loop Overview — $planName ($runId)"
    override fun loopOverviewGoal(goal: String): String = "Goal: $goal"
    override fun loopOverviewMeta(status: String, steps: Int, tokens: Long, reason: String?): String =
        "Status: $status | Steps: $steps | Tokens: $tokens" + (reason?.let { " | $it" }.orEmpty())
    override val loopOverviewTracks: String = "Tracks"
    override fun loopOverviewBlackboard(count: Int): String = "Blackboard ($count)"
    override fun loopOverviewTimeline(count: Int): String = "Recent Timeline ($count)"
    override fun loopOverviewDebugHeader(state: String, count: Int): String =
        "Session Debug ($state · $count captured · /loop debug)"
    override val loopOverviewWaitingDebug: String = "Waiting for next Loop step session..."
    override fun loopOverviewLatestDump(path: String): String = "Latest dump: $path"
    override val loopTrackWaitingOutput: String = "  Waiting for model output..."
    override fun loopTrackNoSteps(trackId: String): String = "No steps recorded on track '$trackId' yet."
    override val loopSlashHelp: String = """
        Loop Mode commands:
          /loop                             Open Loop Studio (AI draft + role & blueprint editor)
          /loop draft <prompt>              Open Loop Studio and AI-draft a complete blueprint
          /loop studio [preset|plan.json]   Open Loop Studio with a template or JSON blueprint
          /loop roles                       List reusable Role cards (.pik/agents & ~/.pik/agent/agents)
          /loop self <goal>                 Start fresh-session self-loop (Ralph Loop)
          /loop ring [goal]                 Start multi-role ring (planner -> coder -> reviewer)
          /loop phased <goal>               Start nested phased loop ((dev* -> qa*)*)
          /loop parallel <goal>             Start parallel dual lanes (coder* || auditor* + Mailbox)
          /loop parallel-worktree <goal>    Start parallel dual lanes with Git Worktree + FollowTrack
          /loop fork-join <goal>            Start parallel explorers converging to judge
          /loop run <preset|file.json> [goal]
          /loop resume <runId>              Resume persisted loop run from ledger.jsonl
          /loop status                      Show live loop status, tracks & blackboard
          /loop list                        List presets and persisted loop runs
          /loop pause | continue | step     Pause, resume, or single-step loop execution
          /loop steer <text> | note <text>  Steer active step or queue directive for next session
          /loop focus <0|overview|1..9|id>  Switch viewport focus (shortcuts: Alt+0..9, Alt+P)
          /loop debug [on|off|list|latest|N|id]  Toggle or inspect Loop session debug snapshots
          /loop stop | clear                Stop active loop or clear finished loop banner
    """.trimIndent()
    override fun loopRolesHeader(count: Int): String = "Available Loop Roles ($count):"
    override val loopToastResumed: String = "Loop resumed"
    override val loopToastPaused: String = "Loop paused"
    override val loopToastPausedShortcut: String = "Loop paused (Alt+P or /loop continue to resume)"
    override val loopToastPausedEsc: String = "Loop paused · press Esc again to stop, or Alt+P to resume"
    override fun loopToastStopping(runId: String): String = "Stopping loop $runId..."
    override fun loopToastStopped(runId: String): String = "Stopped loop $runId"
    override val loopNoActiveRun: String = "No active loop running."
    override val loopNoPersistedRuns: String = "No persisted loop runs found to resume."
    override fun loopToastSingleStep(target: String): String = "Granted single step for $target"
    override val loopAllTracks: String = "all tracks"
    override val loopActiveTrack: String = "active track"
    override fun loopToastSteered(target: String, preview: String): String = "Steered $target: $preview"
    override fun loopToastQueuedNote(target: String, preview: String): String = "Queued note for $target: $preview"

    // Loop Presets & Built-in Role/Step Examples
    override fun loopPresetName(id: String, fallback: String): String = fallback
    override fun loopPresetDesc(id: String, fallback: String): String = fallback

    override val loopRolePlannerDesc: String = "Plan steps & criteria"
    override val loopRolePlannerPrompt: String = "Inspect the repo read-only and outline step-by-step tasks and acceptance criteria."
    override val loopRoleCoderDesc: String = "Implement & run checks"
    override val loopRoleCoderPrompt: String = "Make minimal edits for the plan or feedback, run checks, and summarize changes."
    override val loopRoleReviewerDesc: String = "Review diffs & approve"
    override val loopRoleReviewerPrompt: String = "Review diffs and check results read-only. Return APPROVED if ready, or REVISE with concrete fixes."
    override val loopRoleAuditorDesc: String = "Audit bugs & regressions"
    override val loopRoleAuditorPrompt: String = "Audit recent changes read-only for security, edge cases, and regressions; report issues to mailbox."
    override val loopRoleWorkerDesc: String = "Solo end-to-end execution"
    override val loopRoleWorkerPrompt: String = "Advance the goal in verifiable steps. Return DONE once complete and verified."
    override val loopRoleExplorerADesc: String = "Explore safe option (A)"
    override val loopRoleExplorerAPrompt: String = "Research a safe, low-risk approach read-only and write findings to the blackboard."
    override val loopRoleExplorerBDesc: String = "Explore alt option (B)"
    override val loopRoleExplorerBPrompt: String = "Research an alternative approach read-only, note tradeoffs, and write findings to the blackboard."
    override val loopRoleJudgeDesc: String = "Compare options & finalize"
    override val loopRoleJudgePrompt: String = "Compare proposals on the blackboard, choose the best path, and finalize or implement it."
    override fun loopRoleCustomDesc(roleId: String): String = "Handle the '$roleId' stage"

    override val loopPresetSelfPlanName: String = "Self Loop"
    override val loopPresetSelfPlanDesc: String = "Single role iterating in fresh sessions until DONE"
    override val loopPresetSelfStepPrompt: String = "Advance the goal and verify changes; return DONE when finished."
    override fun loopPresetRingPlanName(roles: List<String>): String =
        "Role Ring (${roles.joinToString(" -> ")})"
    override val loopPresetRingPlanDesc: String = "Rotating multi-role pipeline ending on reviewer approval"
    override val loopPresetRingPlannerStepPrompt: String = "Break down the goal into concrete steps and acceptance criteria."
    override val loopPresetRingCoderStepPrompt: String = "Implement the plan or review fixes, run checks, and summarize changes."
    override val loopPresetRingReviewerStepPrompt: String = "Review changes and checks read-only. Return APPROVED if ready, or REVISE with fixes."
    override fun loopPresetRingStageStepPrompt(roleId: String): String = "Complete the '$roleId' stage and pass clear handoff notes to the next step."
    override fun loopPresetPhasedPlanName(devRoleId: String, qaRoleId: String): String =
        "Phased Loop ($devRoleId* -> $qaRoleId*)*"
    override val loopPresetPhasedPlanDesc: String = "Dev self-loop followed by QA self-loop until approved"
    override val loopPresetPhasedDevStepPrompt: String = "Implement and verify changes. Return READY_FOR_QA when ready for QA."
    override val loopPresetPhasedQaStepPrompt: String = "Verify the implementation read-only. Return APPROVED to pass or REJECT with issues."
    override fun loopPresetParallelPlanName(writerRoleId: String, auditorRoleId: String): String =
        "Parallel Lanes ($writerRoleId* || $auditorRoleId*)"
    override val loopPresetParallelPlanDesc: String = "Writer lane paired with mailbox-triggered read-only auditor"
    override val loopPresetParallelWriterStepPrompt: String = "Advance implementation and send a summary to review_queue; return DONE when complete."
    override val loopPresetParallelAuditorStepPrompt: String = "Audit updates from review_queue read-only and send actionable fixes to fix_queue."
    override val loopPresetForkJoinPlanName: String = "Fork-Join Exploration"
    override val loopPresetForkJoinPlanDesc: String = "Parallel read-only explorers converging into a judge step"
    override val loopPresetForkJoinExploreAStepPrompt: String = "Explore conservative option A, write findings to findings_a, and return DONE."
    override val loopPresetForkJoinExploreBStepPrompt: String = "Explore alternative option B, write findings to findings_b, and return DONE."
    override val loopPresetForkJoinJudgeStepPrompt: String = "Compare findings_a and findings_b, finalize or apply the best option, and return DONE."

    override fun loopDefaultReadOnlyStepPrompt(roleId: String): String =
        "Review current state read-only as @$roleId. Return APPROVED if ready, or REVISE with fixes."
    override fun loopDefaultWriterStepPrompt(roleId: String): String =
        "Execute this step as @$roleId, verify changes, and leave clear handoff notes."
    override val loopDefaultBranchFixPrompt: String = "Fix the review or verifier findings and prepare an update."
    override val loopDefaultBranchOtherwisePrompt: String = "Fallback step when no branch case matches."
    override fun loopDefaultBranchCasePrompt(verdict: String, roleId: String): String =
        "Handle verdict '$verdict' as @$roleId."
    override val nodeStepIdPlaceholder: String = "step-coder"
    override val nodeRepeatIdPlaceholder: String = "main-loop"
    override val nodeSeqIdPlaceholder: String = "round-seq"
    override val nodeParallelIdPlaceholder: String = "dual-lanes"
    override val nodeBranchIdPlaceholder: String = "review-route"

    // --- CLI Help ---
    private val cliHelpBody: String = """
        ) - Coding agent harness

        Usage:
          pik [options] [@file ...] [prompt ...]
          pik auth <login|logout|check|status|print-api-key|print-bearer-token|help>
          pik mcp <add|remove|list|login|logout|help>
          pik cli <status|models|login|help>
          pik loop <run|self|ring|phased|parallel|fork-join|resume|status|list|validate|help>

        Auth Commands:
          pik auth login [provider]        Log in via OAuth or API key (openai/gpt, codex, google/gemini, vertex, zai/glm, zhipu)
          pik auth logout [provider]       Remove stored credentials from ~/.pik/agent/auth.json
          pik auth status                  Show auth status for all providers
          pik auth check [--json]          Check provider auth status (exit code 0/1/2)

        MCP Commands:
          pik mcp add <name> ...           Add an HTTP or stdio MCP server to mcp.json
          pik mcp remove <name> [-l]       Remove an MCP server from mcp.json
          pik mcp list [--json]            Connect and list MCP servers & tools
          pik mcp login/logout <name>      Manage OAuth credentials for an HTTP MCP server

        CLI Backend Commands:
          pik cli status [--json]          Probe local codex, claude, agy, and custom ACP CLIs
          pik cli models [name]            Discover models exposed by local CLI backends
          pik cli login <name>             Run vendor login command (codex / claude / agy)

        Options:
          -p, --print                     Run in print mode (non-interactive text output)
              --mode <tui|text|json|rpc>  Output/interaction mode (default: tui when interactive, text with prompt)
              --fullscreen                Force alternate-screen fullscreen TUI (default; switch via /settings or Ctrl+K)
              --demo                      Run with offline mock streaming model (no API key required)
              --lang <auto|en|zh>         UI language (auto, en, zh; alias: --language)
              --provider <name>           Provider name or alias (openai/gpt, codex, google/gemini, vertex, zai/glm, anthropic, codex-cli, claude-cli, agy-cli, ...)
          -m, --model <id>                Model ID or provider/modelId
              --cli <name>                Shortcut for local CLI backend (codex, claude, agy, or custom ACP name)
              --cli-permission <policy>   CLI permission policy: ask | accept-edits | auto | plan | yolo (default: yolo)
              --cli-protocol <mode>       CLI wire protocol: auto | primary | fallback | acp | stream-json | exec
              --keep-api-env              Keep ambient API key env vars instead of stripping them for subscription CLIs
              --cli-debug-log <path>      Log raw bidirectional CLI JSONL frames to a file for debugging
              --base-url <url>            Override provider API base URL
              --api-key <key>             Override API key (otherwise uses ~/.pik/agent/auth.json or env var)
              --thinking <level>          off | minimal | low | medium | high | xhigh | max
              --system-prompt <text>      Replace default system prompt
              --append-system-prompt <t>  Append text to system prompt (repeatable)
          -t, --tools <list>              Comma-separated built-in tools (read,bash,powershell,edit,write,grep,find,ls)
          -r, --resume [query|path]       Resume a recent session matching query or file path
              --fork <entryId>            Fork the opened session from a specific entry ID
              --export <file.html>        Export the opened session transcript to a self-contained HTML file
              --models <path>             Load custom providers/models from a models.json file
              --agent-dir <dir>           Override agent config directory (default: ${'$'}PIK_CODING_AGENT_DIR or ~/.pik/agent)
              --theme <name>              UI theme name (dark, light, minimal, or custom JSON theme)
          -nt, --no-tools                 Disable all built-in tools
              --no-mcp                    Disable MCP server loading and tools
              --trust-project             Trust project-local .pik/mcp.json for this run
              --no-trust-project          Disallow project-local .pik/mcp.json for this run
              --session <path>            Open or create a specific JSONL session file
              --no-session                Run in-memory without writing session JSONL
          -c, --continue                  Continue most recent session in current directory
              --session-dir <dir>         Override session directory
          -n, --name <name>               Set session display name
          -ns, --no-skills                Disable skill discovery
          -np, --no-prompt-templates      Disable prompt template discovery
          -nc, --no-context-files         Disable AGENTS.md / CLAUDE.md discovery
              --list-models               List built-in models and auth status
              --loop <preset|plan.json>   Launch directly into Loop Mode with the given preset or JSON plan
              --resume-loop <runId>       Resume a persisted Loop Mode run by ID
          -v, --version                   Print version and exit
          -h, --help                      Show this help message
    """.trimIndent()

    private val cliHelpDefault: String = "pik ($PIK_VERSION$cliHelpBody"

    override fun cliHelp(version: String): String =
        if (version == PIK_VERSION) cliHelpDefault else "pik ($version$cliHelpBody"

    override val cliBackendHelp: String = """
        pik cli - Manage local subscription CLI backends (codex, claude, agy, custom ACP)

        Usage:
          pik cli <command> [options]

        Commands:
          status [--json] [--cached]  Probe installation, version, protocol, and login status of local CLI backends
          models [name] [--refresh]   List dynamically discovered models for a CLI backend (codex | claude | agy)
          login <name>                Delegate login to the official CLI (codex login / claude auth login / agy login)
          help                        Show this help message
    """.trimIndent()

    override val cliAuthHelp: String = """
        pik auth - Manage provider authentication (GPT / OpenAI, Codex, Gemini, Vertex AI, Z.AI / GLM)

        Usage:
          pik auth <command> [options]

        Commands:
          login [provider] [--api-key] [--no-browser]
              Log in to a provider and save credentials to ~/.pik/agent/auth.json.
              Providers & aliases:
                openai (gpt, chatgpt)        OpenAI ChatGPT OAuth (browser) or API key
                openai-codex (codex)         OpenAI Codex OAuth (browser PKCE or headless device code)
                google (gemini)              Google Gemini API key
                google-ai-ultra (ai-ultra)   Google AI Ultra plan OAuth (browser PKCE + DPoP)
                google-vertex (vertex)       Google Vertex AI (API key, gcloud ADC, or service account JSON)
                zai (glm, z-ai)              Z.AI Global GLM Coding Plan API key (api.z.ai)
                zai-coding-cn (glm-cn, zhipu, bigmodel)  Z.AI China GLM Coding Plan API key (open.bigmodel.cn)
                anthropic, deepseek, groq, openrouter, xai
                codex-cli, claude-cli, agy-cli           Local subscription CLI backends (delegates to vendor login)

          logout [provider]
              Remove saved credentials for a provider from ~/.pik/agent/auth.json.

          check [--provider <name>] [--model <spec>] [--json] [--credentials] [--no-refresh]
              Check authentication status. Exit codes: 0=ready, 1=not ready, 2=usage error.

          print-api-key [--provider <name>] [--model <spec>]
              Print the resolved API key or OAuth access token to stdout.

          print-bearer-token [--provider <name>] [--model <spec>] [--min-expiry <dur>]
              Print a bearer token, refreshing OAuth tokens expiring within <dur> (e.g. 5m, 30s).

          status
              Show authentication summary for all registered providers.

          help
              Show this help message.
    """.trimIndent()

    override val cliMcpHelp: String = """
        pik mcp - Manage Model Context Protocol (MCP) servers

        Usage:
          pik mcp add <name> [-l|--local] --url <url> [--header K=V] [--exposure <mode>] [--description <text>]
          pik mcp add <name> [-l|--local] [--env K=V] [--cwd <dir>] [--exposure <mode>] -- <command> [args...]
          pik mcp remove <name> [-l|--local]
          pik mcp list [--json] [--no-connect]
          pik mcp login <name>
          pik mcp logout <name>
    """.trimIndent()

    override val cliLoopHelp: String = """
        pik loop - Multi-session & multi-role autonomous loop orchestration

        Usage:
          pik loop run <preset|plan.json> [goal...] [options]
          pik loop self [goal...] [options]
          pik loop ring [goal...] [options]
          pik loop phased [goal...] [options]
          pik loop parallel [goal...] [options]
          pik loop fork-join [goal...] [options]
          pik loop resume <runId> [--mode text|json] [--trust-project]
          pik loop status <runId> [--json]
          pik loop list [--json]
          pik loop validate <preset|plan.json> [--print-plan] [--json] [--trust-project]

        Presets & Shorthands:
          self                        Fresh-session self-loop (Ralph Loop)
          ring[:a,b,c]                Multi-role rotating pipeline with review approval/rejection
          phased[:dev,qa]             Nested stage self-loops ((dev* -> qa*)*)
          parallel[:coder,auditor]    Parallel dual self-loops with OnMailbox wake-up
          parallel-worktree[:a,b]     Parallel dual self-loops with Git Worktree + FollowTrack
          fork-join                   Parallel explorers converging into a judge step

        Options:
          -m, --model <spec>          Default model override (provider/modelId)
              --max-iterations <n>    Override maximum iterations
              --verifier <cmd>        Shell verification command gating DONE/APPROVED
              --mode <text|json>      Output format (json emits NDJSON LoopEvents)
              --json                  Shortcut for JSON output
              --print-plan            Print resolved canonical LoopPlan JSON and exit
              --run-id <id>           Explicit run identifier
              --debug-sessions        Inspect & dump every new step session's resolved parameters to <runDir>/debug/
              --trust-project         Allow project-local .pik/loops/*.json and shell verifiers
    """.trimIndent()

    override fun cliProjectConfigDetected(cwd: String, fileList: String): String =
        "Project '$cwd' contains project-scoped config file(s): $fileList"

    override fun cliProjectTrustPrompt(fileList: String): String =
        "Trust this project and allow loading $fileList? [y/N/a(lways)]: "

    override fun cliUntrustedMcpWarning(cwd: String): String =
        "Warning: Skipped untrusted project .pik/mcp.json in $cwd (pass --trust-project to allow)."

    override fun cliExportedSession(sessionId: String, outPath: String): String =
        "Exported session $sessionId to $outPath"
}
