package dev.pik.coding.i18n

/**
 * Strongly-typed localization catalog for Pik TUI, Loop Studio, and CLI surfaces.
 * Implementations must keep wording concise, natural, and idiomatic for terminal widths.
 */
public interface PikStrings {
    // --- Common ---
    val confirm: String
    val cancel: String
    val on: String
    val off: String
    val yes: String
    val no: String
    val none: String
    val defaultTag: String
    val currentTag: String
    val readyTag: String
    val emptyTag: String
    val unnamedTag: String
    val inMemoryTag: String
    val noMatches: String
    fun currentLabel(value: String): String
    fun moreLines(count: Int): String
    fun moreErrorLinesExpand(count: Int): String
    fun moreLinesExpand(count: Int): String
    fun earlierLines(count: Int): String
    fun moreWidgetLines(count: Int): String

    // --- Language setting labels ---
    val languageSettingLabel: String
    val languageSettingDesc: String
    fun languageAutoValue(resolved: PikLocale): String
    fun languageSwitchedToast(displayName: String): String
    val languageUsageNotice: String
    fun languageInvalidNotice(raw: String): String
    fun languageCurrentNotice(setting: String, resolved: PikLocale): String

    // --- Settings modal ---
    val settingsTitle: String
    val settingsHint: String
    val settingThemeLabel: String
    val settingThemeDesc: String
    val settingTuiModeLabel: String
    val settingTuiModeDesc: String
    val settingTuiModeFullscreen: String
    val settingTuiModeRegular: String
    val settingInspectorLabel: String
    fun settingInspectorDesc(minCols: Int): String
    val settingAutoCompactionLabel: String
    val settingAutoCompactionDesc: String
    val settingAutoRetryLabel: String
    val settingAutoRetryDesc: String
    val settingSteeringModeLabel: String
    val settingSteeringModeDesc: String
    val settingFollowUpModeLabel: String
    val settingFollowUpModeDesc: String
    val settingQueueOneAtATime: String
    val settingQueueAll: String
    val settingShowThinkingLabel: String
    val settingShowThinkingDesc: String
    val settingExpandToolsLabel: String
    val settingExpandToolsDesc: String
    val settingHardwareCursorLabel: String
    val settingHardwareCursorDesc: String
    val settingInputFeedbackLabel: String
    val settingInputFeedbackDesc: String
    val settingInputFeedbackFull: String
    val settingInputFeedbackSubtle: String
    val settingLoopDebugLabel: String
    val settingLoopDebugDesc: String

    // --- Theme descriptions ---
    fun themeDescription(name: String, fallback: String): String

    // --- Header, Welcome, Composer, Footer & Key Hints ---
    val editorPlaceholder: String
    val welcomeReady: String
    val welcomeStartCodingPrefix: String
    val userLabel: String
    fun userImageBadge(count: Int): String
    val thinkingHeading: String
    val thinkingFoldedLabel: String
    fun thinkingFoldedWords(words: Int): String
    fun thinkingFoldedPreview(words: Int, preview: String): String
    fun thinkingTruncatedHead(omitted: Int): String
    val stopAborted: String
    val stopError: String
    val stopOutputTruncated: String
    val bashExcludedTag: String
    val bashRunning: String
    val bashCancelled: String
    fun bashExitCode(code: Int): String
    val shellModeLabel: String
    val shellModeRunHint: String
    val escAbortHint: String
    fun headerNewLinesBelow(count: Int): String
    fun headerSkillsPulse(count: Int): String
    fun headerMcpPulseReady(ok: Int): String
    val headerMcpPulseZero: String
    fun headerMcpPulseConnecting(glyph: String): String
    fun headerMcpPulseWarn(ok: Int, total: Int): String
    fun headerMcpPulseConfigured(total: Int): String
    val headerMcpPulseCliInherit: String
    fun footerLinesBelowCompact(count: Int): String
    fun footerLinesBelowFull(count: Int): String
    val footerLinesBelowHint: String
    val keyHintAbort: String
    val keyHintPalette: String
    val keyHintInspector: String
    val keyHintStage: String
    val keyHintThinking: String
    val keyHintTools: String
    val keyHintFold: String

    // --- Inspector Panel ---
    val inspectorTitle: String
    val inspectorSectionSession: String
    val inspectorSectionModel: String
    val inspectorSectionContext: String
    val inspectorSectionLoop: String
    val inspectorSectionTools: String
    val inspectorSectionMcp: String
    val inspectorSectionExtensions: String
    val inspectorActiveFallback: String
    fun inspectorTurns(count: Int): String
    fun inspectorQueued(count: Int): String
    val inspectorStageLabel: String
    val inspectorThinkingLabel: String
    val inspectorSubscription: String
    val inspectorLoopDebugOn: String
    val inspectorLoopDebugOff: String
    val inspectorNoToolsYet: String
    val inspectorMcpNone: String
    fun inspectorToolCount(count: Int): String
    fun inspectorMoreTools(count: Int): String

    // --- Tool Renderers ---
    val toolRunning: String
    val toolError: String
    fun toolLinesCount(count: Int): String
    fun toolMatchesCount(count: Int): String
    fun toolFilesCount(count: Int): String
    fun toolEntriesCount(count: Int): String
    fun toolFullOutput(path: String): String
    fun toolMoreDiffLines(count: Int): String
    fun toolEarlierLinesExpand(count: Int): String
    fun toolMoreMatchesExpand(count: Int): String
    fun toolMoreFilesExpand(count: Int): String
    fun toolMoreEntriesExpand(count: Int): String

    // --- Modals ---
    val filterPlaceholder: String
    fun filterModalHint(hasQuery: Boolean): String
    val paletteTitle: String
    val paletteSearchPlaceholder: String
    val paletteAllLabel: String
    val paletteNoMatching: String
    fun paletteHint(categoryLabel: String, hasQuery: Boolean): String
    fun paletteCategoryLabel(category: String): String
    val modelSelectorTitle: String
    val modelSelectorSyncingCli: String
    val modelScopeAll: String
    fun modelScopeReady(count: Int): String
    val modelFilterPlaceholderWide: String
    val modelFilterPlaceholderNarrow: String
    val modelEmptyUnauthenticated: String
    val modelEmptyNoMatch: String
    val modelKindReasoning: String
    val modelKindStandard: String
    val modelEffortLabel: String
    val modelEffortNoneSelected: String
    fun modelEffortFixed(level: String): String
    val modelEffortFixedHint: String
    val modelEffortUnsupported: String
    val modelEffortUnsupportedHint: String
    fun modelSelectorHint(hasRefresh: Boolean, hasQuery: Boolean, width: Int): String
    val confirmModalHint: String
    val textInputSecretPlaceholder: String
    val textInputDefaultPlaceholder: String
    val textInputModalHint: String
    val multilineEditorPlaceholder: String
    val multilineEditorHint: String
    val multilineEditorTitleRight: String
    val loginProviderPrefix: String
    val loginDeviceCodePrefix: String
    val loginOpenPrefix: String
    val loginAuthorizeInBrowser: String
    val loginApiKeyPlaceholder: String
    val loginTypeValuePlaceholder: String
    val loginCopiedDeviceCode: String
    val loginCopiedUrl: String
    val loginClipboardUnavailable: String
    val loginHintSelect: String
    val loginHintInput: String
    val loginHintDeviceCode: String
    val loginHintAuthUrl: String
    val loginHintCancelOnly: String

    // --- Session Tree Picker ---
    val treeEmpty: String
    val treeEmptyEntries: String
    val treeNoMatches: String
    val treeSearchPlaceholder: String
    val treeHintClear: String
    val treeHintNav: String
    val treeTitle: String
    val treeSummarizeTitle: String

    // --- Activity, Toasts, Notices, Shortcuts ---
    val activityWorking: String
    val activityGenerating: String
    val activityThinking: String
    val activityResponding: String
    fun activityPreparingTool(name: String?): String
    fun activityRunningTool(name: String, extraActive: Int): String
    fun activityRunningBash(preview: String): String
    fun activityCompacting(reason: String): String
    fun activityRetrying(attempt: Int, maxAttempts: Int, delaySec: Long): String
    val activitySummarizingBranch: String
    val activityConnectingMcp: String
    val activityReconnectingMcp: String
    val activityProbingCli: String
    val ctrlCAgainToExit: String
    val ctrlCCancelledFileLoad: String
    val ctrlCCancelledBash: String
    val ctrlCCancelledSummary: String
    val ctrlCAborted: String
    val toastToolsExpandedKey: String
    val toastToolsCollapsedKey: String
    val toastToolsExpanded: String
    val toastToolsCollapsed: String
    val toastThinkingVisibleKey: String
    val toastThinkingFoldedKey: String
    val toastThinkingVisible: String
    val toastThinkingFolded: String
    fun toastThinkingLevel(level: String): String
    val toastThinkingUnsupported: String
    val toastInspectorFullscreenOnly: String
    val toastInspectorHidden: String
    fun toastInspectorEnabledNarrow(minCols: Int): String
    val toastInspectorVisible: String
    val toastClipboardEmpty: String
    fun toastExternalEditorError(detail: String): String
    val toastExternalEditorCancelled: String
    val toastBusyCompacting: String
    val toastTuiFullscreenSaved: String
    val toastTuiRegularSaved: String
    val toastHardwareCursorEnabled: String
    val toastSoftwareCursorEnabled: String
    val toastLoopDebugEnabled: String
    val toastLoopDebugDisabled: String
    val toastCopiedLastResponse: String
    val toastCopyFailed: String
    val toastNothingToCopy: String
    val toastReloadBusy: String
    fun toastThemeSwitched(name: String): String
    fun toastCliModelsRefreshed(discoveredCount: Int): String
    fun toastCliPermissionSet(policy: String): String
    fun toastSessionRenamed(name: String): String
    fun toastNewSession(shortId: String): String
    fun toastLoggedOut(providerId: String): String
    fun toastModelSwitched(provider: String, modelId: String, effort: String?, saved: Boolean): String
    fun toastModelTextOnlyWarning(provider: String, modelId: String): String
    fun toastAttachedSummary(summary: String, textOnlyModelId: String?, warning: String?): String
    fun toastSettingsSaveFailed(error: String?): String
    fun noticeUntrustedMcp(path: String): String
    fun noticeSteered(summary: String): String
    fun noticeAttachedPrefix(labels: String): String
    fun noticeImageAttachmentFallback(count: Int): String
    fun noticeMcpConnected(ok: Int, total: Int, toolsCount: Int): String
    fun noticeCompacted(reason: String, tokensBefore: Long): String
    val noticeNothingToCompact: String
    fun noticeRetryExhausted(error: String): String
    val noticeCannotNewSessionBusy: String
    fun noticeCannotStartSession(msg: String?): String
    fun noticeModelNotFound(arg: String): String
    fun noticeInvalidThinkingLevel(arg: String): String
    val noticeNoModelsRegistered: String
    fun noticeCliToolsExternal(provider: String, policy: String, bindInfo: String): String
    fun noticeActiveTools(count: Int, list: String): String
    fun noticeStats(sessionId: String, user: Int, assistant: Int, toolCalls: Int, inputTok: Long, outputTok: Long, totalTok: Long): String
    fun noticeSessionInfo(id: String, file: String, name: String): String
    val noticeUsageName: String
    val noticeCannotSwitchBranchBusy: String
    val noticeUsageLabel: String
    val noticeNoEntryToLabel: String
    fun noticeLabelCleared(entryId: String): String
    fun noticeLabelSet(entryId: String, label: String): String
    fun noticeLabelFailed(msg: String?): String
    val noticeCannotForkBusy: String
    fun noticeForked(entryId: String, newSessionId: String): String
    fun noticeForkFailed(msg: String?): String
    val noticeNoUserMessagesToFork: String
    val noticeCannotResumeBusy: String
    fun noticeResumed(sessionId: String, path: String?): String
    fun noticeResumeFailed(msg: String?): String
    fun noticeNoMatchingSessions(dir: String): String
    fun noticeThemeNotFound(name: String, available: String): String
    fun noticeExportedHtml(path: String): String
    fun noticeExportFailed(msg: String?): String
    fun noticeReloadedResources(skills: Int, templates: Int, contextFiles: Int): String
    fun noticeReloadedResourcesWithMcp(skills: Int, templates: Int, contextFiles: Int, mcpServers: Int): String
    fun noticeTreeNavCancelled(): String
    fun noticeTreeSwitched(entryId: String, summarized: Boolean): String
    fun noticeTreeFailed(msg: String?): String
    val noticeCliRegistryUnavailable: String
    fun noticeCliCurrentPermission(policy: String): String
    fun noticeCliInvalidPermission(raw: String): String
    val noticeCliUsage: String
    val noticeMcpDisabled: String
    val noticeMcpNoneConfigured: String
    val noticeMcpServersHeader: String
    val noticeMcpReconnectBusy: String
    fun noticeMcpReconnectedOne(target: String, status: String, tools: Int): String
    fun noticeMcpReconnectFailed(msg: String?): String
    fun noticeMcpReconnectedAll(ok: Int, total: Int): String
    val noticeMcpUsage: String
    val noticeMcpConfigPathsHeader: String
    val noticeMcpGlobalPathLabel: String
    val noticeMcpProjectPathLabel: String
    val noticeMcpAddReloadHint: String
    fun noticeMcpCliInheritHint(provider: String): String
    fun noticeSkillsHeader(count: Int): String
    val noticeSkillsDirectoriesHeader: String
    val noticeSkillsNoneHint: String
    val noticeSkillsUsage: String
    val skillsScopeGlobalShared: String
    val skillsScopeGlobalAgent: String
    val skillsScopeProjectShared: String
    val skillsScopeProjectAgent: String
    val pathExistsTag: String
    val pathMissingTag: String
    val pathUntrustedTag: String
    val pathTrustedTag: String
    val capabilitiesTitle: String
    val capabilitiesTabOverview: String
    val capabilitiesTabSkills: String
    val capabilitiesTabMcp: String
    val capabilitiesTabPromptsContext: String
    val capabilitiesHintWide: String
    val capabilitiesHintCompact: String
    val capabilitiesSectionSkillsDirs: String
    val capabilitiesSectionMcpConfigs: String
    val capabilitiesSectionPromptsDirs: String
    val capabilitiesSectionContextFiles: String
    val capabilitiesEditMcpAction: String
    val capabilitiesCopyPathAction: String
    val capabilitiesInsertSkillAction: String
    val capabilitiesInsertPromptAction: String
    val capabilitiesReconnectAction: String
    val capabilitiesEmptySkills: String
    val capabilitiesEmptyMcp: String
    val capabilitiesEmptyPrompts: String
    val capabilitiesEmptyContext: String
    val capabilitiesMcpDisabledBanner: String
    fun capabilitiesMcpCliInheritBanner(provider: String): String
    val capabilitiesUntrustedProjectBanner: String
    fun toastCopiedPath(path: String): String
    fun toastMcpConfigSavedReloading(path: String): String
    fun toastMcpConfigInvalidJson(msg: String?): String
    val toastMcpConfigUnchanged: String
    fun toastReloadedSheetSummary(skills: Int, mcpOk: Int, mcpTotal: Int): String
    val noticeAuthManagerMissing: String
    fun noticeUnknownProvider(arg: String, supported: String): String
    fun noticeNoCredentialsForProvider(providerId: String): String
    val noticeNoCredentialsToLogout: String
    fun noticeLoginFailed(providerId: String, msg: String): String
    fun noticeLoginSavedWarn(baseLabel: String, provider: String, modelId: String, err: String): String
    fun toastLoginSuccess(baseLabel: String, provider: String?, modelId: String?, saveFailed: Boolean): String
    val loginSelectRegion: String
    val loginSelectGlmPlaceholder: String
    val loginFilterProvidersPlaceholder: String
    val loginProviderStatusReady: String
    val loginProviderStatusNotLoggedIn: String
    val loginSelectProviderTitle: String
    val loginModalTitlePrefix: String
    val logoutTitle: String
    val logoutPlaceholder: String
    val logoutRemoveDesc: String
    val selectThinkingTitle: String
    val selectThinkingPlaceholder: String
    val mcpServersTitle: String
    val mcpServersPlaceholder: String
    val mcpEnterReconnect: String
    val selectThemeTitle: String
    val selectThemePlaceholder: String
    val forkModalTitle: String
    val forkFilterPlaceholder: String
    val resumeModalTitle: String
    val resumeFilterPlaceholder: String
    fun resumeMessagesDesc(count: Int): String
    val slashHelpText: String
    val hotkeysText: String

    // --- Slash command autocomplete descriptions ---
    val cmdDescLoop: String
    val cmdDescPalette: String
    val cmdDescInspector: String
    val cmdDescHelp: String
    val cmdDescHotkeys: String
    val cmdDescModel: String
    val cmdDescThinking: String
    val cmdDescMcp: String
    val cmdDescSkills: String
    val cmdDescEnv: String
    val cmdDescCli: String
    val cmdDescTree: String
    val cmdDescTreeSummarize: String
    val cmdDescLabel: String
    val cmdDescFork: String
    val cmdDescResume: String
    val cmdDescSettings: String
    val cmdDescLanguage: String
    val cmdDescTheme: String
    val cmdDescExport: String
    val cmdDescCopy: String
    val cmdDescLogin: String
    val cmdDescLogout: String
    val cmdDescReload: String
    val cmdDescTools: String
    val cmdDescStats: String
    val cmdDescSession: String
    val cmdDescName: String
    val cmdDescCompact: String
    val cmdDescNew: String
    val cmdDescClear: String
    val cmdDescQuit: String
    val cmdDescExit: String
    val cmdDescExtensionFallback: String

    // --- Command Palette entries ---
    val palTuiToRegular: String
    val palTuiToFullscreen: String
    val palHideInspector: String
    val palShowInspector: String
    val palCollapseTools: String
    val palExpandTools: String
    val palFoldThinking: String
    val palShowThinking: String
    val palCycleThinking: String
    val palProviderAuth: String
    val palUseSoftwareCursor: String
    val palUseHardwareCursor: String
    val palOpenSettings: String
    fun palLanguageSwitch(targetLabel: String): String
    val palReloadResources: String
    val palOpenCapabilities: String
    val palEditMcpConfig: String
    val palCompactContext: String
    val palCopyLastResponse: String
    val palLoopDebugOn: String
    val palLoopDebugOff: String
    val palLoopPause: String
    val palLoopResume: String
    val palLoopStep: String
    val palLoopStop: String
    val palLoopOpenStudio: String
    val palLoopAiDraft: String
    fun palLoopStudioPreset(presetName: String): String
    val palBrowseTree: String
    val palResumeSession: String
    val palForkMessage: String
    val palExportHtml: String
    val palNewSession: String
    fun palThemeItem(name: String): String
    val palThemeActive: String

    // --- Loop Studio & Loop Mode ---
    val loopStudioTitle: String
    val loopLastUsedBadge: String
    val loopLastUsedShort: String
    fun loopLoadTemplateFailed(spec: String, msg: String?): String
    val loopNewRoleTitle: String
    fun loopEditRoleTitle(roleId: String): String
    val loopInheritModelLabel: String
    val loopInheritModelDesc: String
    fun loopPickModelPlaceholder(current: String): String
    val loopPickModelTitle: String
    val loopEditRolePromptTitle: String
    val loopEditRolePromptHint: String
    fun loopSaveGlobalRoleFailed(msg: String?): String
    fun loopSaveProjectRoleFailed(msg: String?): String
    val loopExpandAiDraftTitle: String
    val loopExpandAiDraftPrompt: String
    fun loopDeleteRoleFailed(msg: String?): String
    fun loopBatchSaveGlobalDesc(count: Int): String
    fun loopBatchSaveProjectDesc(count: Int): String
    val loopBatchSaveGlobalLabel: String
    val loopBatchSaveProjectLabel: String
    fun loopBatchSavePlaceholder(count: Int): String
    fun loopBatchSaveSuccess(count: Int): String
    fun loopBatchSaveFailed(msg: String?): String
    fun loopBatchSaveTitle(count: Int): String
    fun loopEditNodeTitle(nodeId: String): String
    fun loopEditStepPromptTitle(nodeId: String): String
    val loopEditStepPromptHint: String
    val loopTemplatePickerPlaceholder: String
    fun loopLoadFailed(msg: String?): String
    val loopTemplatePickerTitle: String
    val loopNarrowAiDraftPrompt: String
    val loopNarrowAiDraftPlaceholder: String
    val loopNarrowAiDraftTitle: String
    val loopSavePlanIdPrompt: String
    val loopSavePlanIdPlaceholder: String
    fun loopSavePlanGlobalLabel(id: String): String
    val loopSavePlanGlobalDesc: String
    fun loopSavePlanProjectLabel(id: String): String
    val loopSavePlanProjectDesc: String
    val loopSavePlanScopePlaceholder: String
    fun loopSavePlanSuccess(path: String): String
    fun loopSavePlanFailed(msg: String?): String
    val loopSavePlanScopeTitle: String
    val loopSavePlanIdTitle: String
    val loopRenamePlanTitle: String
    val loopRenamePlanPrompt: String
    val loopRenamePlanPlaceholder: String
    fun loopRestoredLastTemplate(name: String): String
    fun loopDryRunTitle(stepId: String): String

    // LoopStudioModal internals
    val studioUnsavedTag: String
    val studioAiDraftingTag: String
    fun studioAiRolesBadge(count: Int): String
    fun studioSavedPlanBanner(path: String): String
    fun studioRenamedPlanBanner(planName: String): String
    val studioAiDraftingHint: String
    fun studioAiDraftDoneBanner(planName: String, repaired: Boolean, mappedRoles: Int, aiRoles: Int, steps: Int, warnings: Int): String
    fun studioAiDraftFailedBanner(msg: String): String
    val studioAiDraftCancelledBanner: String
    val studioEscCloseWarnBanner: String
    val studioEnterPromptFirstBanner: String
    fun studioInsertedRoleBanner(roleId: String): String
    fun studioCreatedRoleBanner(roleId: String): String
    fun studioUpdatedRoleBanner(roleId: String): String
    fun studioBuiltinRoleProtectedBanner(roleId: String): String
    fun studioDeletedRoleBanner(roleId: String): String
    val studioMovedUpBanner: String
    val studioMovedDownBanner: String
    fun studioUpdatedNodeBanner(nodeId: String): String
    fun studioInsertedStepBanner(roleId: String): String
    fun studioReboundStepBanner(nodeId: String, roleId: String): String
    val studioWrappedRepeatBanner: String
    fun studioAddedParallelBanner(roleId: String): String
    fun studioUpdatedBranchBanner(nodeId: String): String
    fun studioWrappedBranchBanner(roleId: String): String
    val studioDeletedNodeBanner: String
    val studioNoAiRolesToSaveBanner: String
    fun studioBatchSavedBanner(count: Int, dir: String): String
    fun studioLoadedTemplateBanner(planName: String): String
    val studioUndoneBanner: String
    val studioRedoneBanner: String
    val studioNothingToUndoBanner: String
    val studioNothingToRedoBanner: String
    fun studioValidationBlockedBanner(count: Int, firstPath: String, firstMsg: String): String
    val studioNarrowTabRoles: String
    val studioNarrowTabSteps: String
    val studioNarrowTabGoalRun: String
    val studioBlueprintLabel: String
    val studioMappingLabel: String
    fun studioMappingSummary(roles: Int, steps: Int, aiRoles: Int): String
    val studioNarrowFooterRoles: String
    val studioNarrowFooterSteps: String
    val studioNarrowFooterGoalRun: String
    fun studioAiPhaseRepairing(attempt: Int): String
    val studioAiPhaseValidating: String
    val studioAiPhaseDrafting: String
    val studioEscCancelPill: String
    val studioRequirementLabel: String
    val studioAiDraftBadge: String
    val studioAiDraftFocusPill: String
    val studioAiDraftIdlePill: String
    val studioAiDraftPlaceholder: String
    fun studioRolesHeader(mapped: Int, total: Int, aiCount: Int): String
    val studioRoleFilterPlaceholder: String
    val studioRoleToolsLabel: String
    val studioRoleAllTools: String
    val studioRoleSystemPromptLabel: String
    val studioRolePromptEmpty: String
    val studioRoleNoMatch: String
    val studioOtherRolesDivider: String
    fun studioSeqItems(count: Int): String
    fun studioParallelTracksCount(count: Int): String
    val studioRoleMissingBadge: String
    fun studioRolesFooter(aiCount: Int): String
    fun studioStepsHeader(planName: String, stepCount: Int): String
    val studioStepsFooter: String
    fun studioNodeStepTitle(id: String, roleId: String, reuse: Boolean): String
    val studioStepTaskLabel: String
    val studioStepTaskInheritHint: String
    fun studioNodeRepeatTitle(id: String, maxIter: Int): String
    val studioNodeRepeatHint: String
    fun studioNodeParallelTitle(id: String, join: String): String
    fun studioNodeParallelTracks(tracks: String): String
    fun studioNodeBranchTitle(id: String, cases: String): String
    val studioNodeBranchHint: String
    fun studioNodeSequenceTitle(id: String, count: Int): String
    val studioNodeSequenceHint: String
    val studioGoalLabel: String
    val studioGoalPlaceholder: String
    val studioGoalEmptyHint: String
    fun studioValidationPassed(roles: Int, steps: Int, warnings: Int): String
    fun studioValidationFailed(errors: Int, firstPath: String, firstMsg: String): String
    fun studioGlobalFooterWide(aiCount: Int): String
    fun studioAutoFixedBanner(count: Int): String
    val studioNoFixableIssuesBanner: String
    fun studioJumpedToIssueBanner(path: String, message: String): String
    val studioNoIssuesBanner: String
    val studioRoleDriftedBadge: String
    fun studioSyncedRoleBanner(roleId: String): String
    fun studioSyncedAllRolesBanner(count: Int): String
    val studioNoDriftedRolesBanner: String
    fun studioStepTaskUpdatedBanner(stepId: String): String
    fun studioRolePromptUpdatedBanner(roleId: String): String
    val studioDryRunEmpty: String
    val studioDryRunModeCli: String
    val studioDryRunModeApi: String
    fun studioDryRunRuntimeLine(tools: String, perm: String, mcp: String, sessionPolicy: String): String
    fun studioDryRunMetricsLine(sysChars: Int, userChars: Int, estTokens: Int): String
    val studioDryRunDuplicateWarn: String
    fun studioDryRunPlaceholders(note: String): String
    fun studioDryRunSystemHeading(chars: Int): String
    fun studioDryRunUserHeading(chars: Int): String
    fun studioDryRunFooter(posTag: String): String

    // LoopRoleEditorModal
    val roleErrInvalidId: String
    val roleIdPlaceholder: String
    val roleIdFixedTag: String
    val roleDescLabel: String
    val roleDescPlaceholder: String
    val roleModelLabel: String
    fun roleModelPlaceholder(hasPicker: Boolean): String
    val roleThinkingLabel: String
    val roleInheritDefault: String
    val roleAccessLabel: String
    val roleReadOnlyValue: String
    val roleReadWriteValue: String
    val roleCliPolicyLabel: String
    val roleToolsLabel: String
    val roleToolsPlaceholder: String
    val roleNoToolsLabel: String
    val roleNoToolsTrue: String
    val roleMcpLabel: String
    val roleMcpEnabled: String
    val roleMcpDisabled: String
    val roleSystemPromptLabel: String
    fun rolePromptLinesSuffix(lines: Int): String
    val rolePromptPlaceholder: String
    val rolePromptEmptyPreview: String
    val roleSaveScopeLabel: String
    val roleScopeInline: String
    val roleScopeGlobal: String
    val roleScopeProject: String
    val roleProjectUntrusted: String
    val roleEditorHintNarrow: String
    val roleEditorHintWide: String

    // LoopNodeEditorModal
    val nodeErrEmptyVerdict: String
    val nodeErrInvalidId: String
    val nodeErrMaxIterPositive: String
    val nodeErrBranchNeedsCase: String
    val nodeStepRoleLabel: String
    val nodeStepPromptLabel: String
    val nodeStepPromptPlaceholder: String
    val nodeStepPromptInheritPreview: String
    fun nodeStepPromptLines(lines: Int): String
    val nodeStepSessionLabel: String
    val nodeStepSessionReuse: String
    val nodeStepSessionFresh: String
    val nodeStepVerifierCmdLabel: String
    val nodeStepVerifierCmdPlaceholder: String
    val nodeStepVerifierVerdictsLabel: String
    val nodeStepVerifierVerdictsPlaceholder: String
    val nodeStepReadSlotsLabel: String
    val nodeStepReadSlotsPlaceholder: String
    val nodeStepWriteSlotLabel: String
    val nodeStepWriteSlotPlaceholder: String
    val nodeStepConsumeMbLabel: String
    val nodeStepPublishMbLabel: String
    val nodeStepChannelPlaceholder: String
    val nodeStepApprovalLabel: String
    val nodeStepApprovalTrue: String
    val nodeStepOnErrorLabel: String
    val nodeRepeatMaxIterLabel: String
    val nodeRepeatStopKindLabel: String
    val nodeRepeatTargetVerdict: String
    val nodeRepeatTargetVerdicts: String
    val nodeRepeatCheckCommand: String
    val nodeRepeatNoArgs: String
    val nodeRepeatSourceStep: String
    val nodeRepeatExpectedValue: String
    val nodeRepeatOptional: String
    val nodeRepeatSourceStepPlaceholder: String
    val nodeRepeatTriggerKindLabel: String
    val nodeRepeatTriggerArgLabel: String
    val nodeRepeatTriggerMsHint: String
    val nodeRepeatTriggerMailHint: String
    val nodeRepeatCloseMbLabel: String
    val nodeRepeatCloseMbPlaceholder: String
    val nodeSeqStopVerdictsLabel: String
    val nodeSeqStopVerdictsPlaceholder: String
    val nodeParallelJoinLabel: String
    val nodeParallelWsPolicyLabel: String
    fun nodeParallelTrackLabel(trackId: String): String
    val nodeBranchSelectorLabel: String
    val nodeBranchSelectorArgLabel: String
    val nodeBranchSelectorBbHint: String
    val nodeBranchSelectorStepHint: String
    val nodeBranchDeleteHint: String
    val nodeBranchAddKeyLabel: String
    val nodeBranchAddKeyPlaceholder: String
    val nodeBranchAddRoleLabel: String
    val nodeBranchEnterToAdd: String
    val nodeBranchOtherwiseLabel: String
    fun nodeBranchOtherwiseEnabled(target: String): String
    val nodeBranchOtherwiseDisabled: String
    val nodeEditorHintBranch: String
    val nodeEditorHintStep: String
    val nodeEditorHintDefault: String
    val nodeWsShared: String
    val nodeWsReadOnly: String
    val nodeWsWorktree: String

    // LoopTuiComponents & LoopTuiController
    val loopStatusRunning: String
    val loopStatusPaused: String
    val loopStatusDone: String
    val loopStatusFail: String
    val loopOverviewTab: String
    fun loopStepsCount(count: Int): String
    fun loopOverviewHeading(planName: String, runId: String): String
    fun loopOverviewGoal(goal: String): String
    fun loopOverviewMeta(status: String, steps: Int, tokens: Long, reason: String?): String
    val loopOverviewTracks: String
    fun loopOverviewBlackboard(count: Int): String
    fun loopOverviewTimeline(count: Int): String
    fun loopOverviewDebugHeader(state: String, count: Int): String
    val loopOverviewWaitingDebug: String
    fun loopOverviewLatestDump(path: String): String
    val loopTrackWaitingOutput: String
    fun loopTrackNoSteps(trackId: String): String
    val loopSlashHelp: String
    fun loopRolesHeader(count: Int): String
    val loopToastResumed: String
    val loopToastPaused: String
    val loopToastPausedShortcut: String
    val loopToastPausedEsc: String
    fun loopToastStopping(runId: String): String
    fun loopToastStopped(runId: String): String
    val loopNoActiveRun: String
    val loopNoPersistedRuns: String
    fun loopToastSingleStep(target: String): String
    val loopAllTracks: String
    val loopActiveTrack: String
    fun loopToastSteered(target: String, preview: String): String
    fun loopToastQueuedNote(target: String, preview: String): String

    // Loop Presets & Built-in Role/Step Examples
    fun loopPresetName(id: String, fallback: String): String
    fun loopPresetDesc(id: String, fallback: String): String
    val loopRolePlannerDesc: String
    val loopRolePlannerPrompt: String
    val loopRoleCoderDesc: String
    val loopRoleCoderPrompt: String
    fun loopRoleCustomDesc(roleId: String): String
    fun loopPresetRingPlanName(roles: List<String>): String
    val loopPresetRingPlanDesc: String
    fun loopPresetRingStageStepPrompt(roleId: String): String
    fun loopDefaultReadOnlyStepPrompt(roleId: String): String
    fun loopDefaultWriterStepPrompt(roleId: String): String
    val loopDefaultBranchFixPrompt: String
    val loopDefaultBranchOtherwisePrompt: String
    fun loopDefaultBranchCasePrompt(verdict: String, roleId: String): String
    val nodeStepIdPlaceholder: String
    val nodeRepeatIdPlaceholder: String
    val nodeSeqIdPlaceholder: String
    val nodeParallelIdPlaceholder: String
    val nodeBranchIdPlaceholder: String

    // --- CLI Help & Entry ---
    fun cliHelp(version: String): String
    val cliBackendHelp: String
    val cliAuthHelp: String
    val cliMcpHelp: String
    val cliLoopHelp: String
    fun cliProjectConfigDetected(cwd: String, fileList: String): String
    fun cliProjectTrustPrompt(fileList: String): String
    fun cliUntrustedMcpWarning(cwd: String): String
    fun cliExportedSession(sessionId: String, outPath: String): String
}
