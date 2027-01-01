package dev.pik.coding.i18n

import dev.pik.coding.cli.PIK_VERSION

/**
 * 简洁、自然的简体中文文案。面向终端开发者习惯，避免生硬直译，适配窄屏列宽。
 */
public object ZhStrings : PikStrings {
    // --- Common ---
    override val confirm: String = "确认"
    override val cancel: String = "取消"
    override val on: String = "开"
    override val off: String = "关"
    override val yes: String = "是"
    override val no: String = "否"
    override val none: String = "（无）"
    override val defaultTag: String = "默认"
    override val currentTag: String = "（当前）"
    override val readyTag: String = "可用"
    override val emptyTag: String = "（空）"
    override val unnamedTag: String = "（未命名）"
    override val inMemoryTag: String = "（内存）"
    override val noMatches: String = "  （无匹配项）"
    override fun currentLabel(value: String): String = "当前：$value"
    override fun moreLines(count: Int): String = "…（还有 $count 行）"
    override fun moreErrorLinesExpand(count: Int): String = "…（还有 $count 行错误，Ctrl+O 展开）"
    override fun moreLinesExpand(count: Int): String = "…（还有 $count 行，Ctrl+O 展开）"
    override fun earlierLines(count: Int): String = "…（前面还有 $count 行）"
    override fun moreWidgetLines(count: Int): String = "…（还有 $count 行组件内容）"

    // --- Language ---
    override val languageSettingLabel: String = "语言"
    override val languageSettingDesc: String = "界面语言：自动跟随系统、English 或 简体中文"
    override fun languageAutoValue(resolved: PikLocale): String = "自动 (${resolved.shortName})"
    override fun languageSwitchedToast(displayName: String): String = "✓ 语言已切换：$displayName"
    override val languageUsageNotice: String = "用法：/language [auto|en|zh]"
    override fun languageInvalidNotice(raw: String): String = "不支持的语言 '$raw'，可选：auto、en、zh"
    override fun languageCurrentNotice(setting: String, resolved: PikLocale): String =
        if (setting == LANGUAGE_AUTO) {
            "当前语言：自动（实际：${resolved.nativeName}）"
        } else {
            "当前语言：${resolved.nativeName} ($setting)"
        }

    // --- Settings modal ---
    override val settingsTitle: String = "设置"
    override val settingsHint: String = "  ↑↓ 切换 · ←→/Enter/Space 修改 · Esc 关闭"
    override val settingThemeLabel: String = "主题样式"
    override val settingThemeDesc: String = "配色与布局风格（Neva dark/light、minimal、classic-boxed、gris-*）"
    override val settingTuiModeLabel: String = "显示模式"
    override val settingTuiModeDesc: String = "全屏独立视口，或行内跟随终端滚动"
    override val settingTuiModeFullscreen: String = "全屏"
    override val settingTuiModeRegular: String = "行内"
    override val settingInspectorLabel: String = "右侧状态栏"
    override fun settingInspectorDesc(minCols: Int): String = "宽屏全屏下显示右侧状态栏（>= $minCols 列，Ctrl+B）"
    override val settingAutoCompactionLabel: String = "自动压缩"
    override val settingAutoCompactionDesc: String = "上下文接近上限时自动精简历史"
    override val settingAutoRetryLabel: String = "自动重试"
    override val settingAutoRetryDesc: String = "遇到 429/5xx 临时错误时自动退避重试"
    override val settingSteeringModeLabel: String = "插队消息"
    override val settingSteeringModeDesc: String = "运行中追加消息的投递方式"
    override val settingFollowUpModeLabel: String = "后续队列"
    override val settingFollowUpModeDesc: String = "Alt+Enter 排队消息的消费方式"
    override val settingQueueOneAtATime: String = "逐条"
    override val settingQueueAll: String = "全部"
    override val settingShowThinkingLabel: String = "显示思考"
    override val settingShowThinkingDesc: String = "在回复中展示模型推理过程（Ctrl+T）"
    override val settingExpandToolsLabel: String = "展开工具输出"
    override val settingExpandToolsDesc: String = "默认展示完整工具结果而非折叠预览（Ctrl+O）"
    override val settingHardwareCursorLabel: String = "系统光标"
    override val settingHardwareCursorDesc: String = "使用终端原生光标，兼容部分输入法与读屏器"
    override val settingInputFeedbackLabel: String = "输入动效"
    override val settingInputFeedbackDesc: String = "打字与退格动效反馈（自动遵循 REDUCED_MOTION）"
    override val settingInputFeedbackFull: String = "完整"
    override val settingInputFeedbackSubtle: String = "轻柔"
    override val settingLoopDebugLabel: String = "Loop 调试快照"
    override val settingLoopDebugDesc: String = "记录每步会话参数、Prompt 与工具配置到 <runDir>/debug/"

    // --- Theme descriptions ---
    override fun themeDescription(name: String, fallback: String): String =
        matchThemeDescription(name) ?: matchThemeDescription(name.lowercase()) ?: fallback

    private fun matchThemeDescription(key: String): String? = when (key) {
        "dark" -> "Neva 深色 · 墨蚀玄夜（极细线）"
        "light" -> "Neva 浅色 · 冬雪晴岚（极细线）"
        "minimal" -> "极简 · 透明终端原生色"
        "classic-boxed" -> "经典圆角框 · GitHub 深色"
        "gris-nocturne" -> "A · 星穹暗墨（Gris 分栏极细线）"
        "gris-watercolor" -> "B · 水彩宣纸（Gris 无边框纸面）"
        "gris-monolith" -> "C · 圣殿长廊（Gris 居中阅读栏）"
        else -> null
    }

    // --- Header, Welcome, Composer, Footer & Key Hints ---
    override val editorPlaceholder: String = "随便问，或输入 /命令、!终端命令、Ctrl+V 粘贴..."
    override val welcomeReady: String = "  就绪"
    override val welcomeStartCodingPrefix: String = "当前模型："
    override val userLabel: String = "你"
    override fun userImageBadge(count: Int): String = "[+$count 图]"
    override val thinkingHeading: String = "思考"
    override val thinkingFoldedLabel: String = "思考"
    override fun thinkingFoldedWords(words: Int): String = "($words 词 · Ctrl+T)"
    override fun thinkingFoldedPreview(words: Int, preview: String): String = "($words 词 · Ctrl+T)  $preview"
    override fun thinkingTruncatedHead(omitted: Int): String = "…（已省略前 $omitted 行思考，Ctrl+T 折叠）"
    override val stopAborted: String = "（已中断）"
    override val stopError: String = "错误"
    override val stopOutputTruncated: String = "（输出达到 max_tokens 上限）"
    override val bashExcludedTag: String = "（不计入上下文）"
    override val bashRunning: String = "运行中..."
    override val bashCancelled: String = "（已取消）"
    override fun bashExitCode(code: Int): String = "退出码 $code"
    override val shellModeLabel: String = "终端模式"
    override val shellModeRunHint: String = " · Enter 执行"
    override val escAbortHint: String = "Esc 中断"
    override fun headerNewLinesBelow(count: Int): String = "↓ $count 行新内容 · Ctrl+End"
    override fun headerSkillsPulse(count: Int): String = "$count 技能"
    override fun headerMcpPulseReady(ok: Int): String = "● $ok mcp"
    override val headerMcpPulseZero: String = "0 mcp"
    override fun headerMcpPulseConnecting(glyph: String): String = "$glyph mcp"
    override fun headerMcpPulseWarn(ok: Int, total: Int): String = if (total == 0) "⚠ mcp" else "⚠ $ok/$total mcp"
    override fun headerMcpPulseConfigured(total: Int): String = "○ $total mcp"
    override val headerMcpPulseCliInherit: String = "cli:inherit"
    override fun footerLinesBelowCompact(count: Int): String = "↓ $count · Ctrl+End"
    override fun footerLinesBelowFull(count: Int): String = "↓ 下方还有 $count 行"
    override val footerLinesBelowHint: String = "（Ctrl+End 回到底部）"
    override val keyHintAbort: String = "中断"
    override val keyHintPalette: String = "命令"
    override val keyHintInspector: String = "状态栏"
    override val keyHintStage: String = "深度"
    override val keyHintThinking: String = "思考"
    override val keyHintTools: String = "工具"
    override val keyHintFold: String = "折叠"

    // --- Inspector Panel ---
    override val inspectorTitle: String = "状态栏"
    override val inspectorSectionSession: String = "会话"
    override val inspectorSectionModel: String = "模型"
    override val inspectorSectionContext: String = "上下文"
    override val inspectorSectionLoop: String = "循环"
    override val inspectorSectionTools: String = "工具"
    override val inspectorSectionMcp: String = "MCP"
    override val inspectorSectionExtensions: String = "扩展"
    override val inspectorActiveFallback: String = "当前"
    override fun inspectorTurns(count: Int): String = "$count 轮"
    override fun inspectorQueued(count: Int): String = "排队 $count"
    override val inspectorStageLabel: String = "档位    "
    override val inspectorThinkingLabel: String = "思考："
    override val inspectorSubscription: String = "订阅额度"
    override val inspectorLoopDebugOn: String = "调试：开 (/loop debug)"
    override val inspectorLoopDebugOff: String = "调试：关 (/settings)"
    override val inspectorNoToolsYet: String = "暂无工具调用"
    override val inspectorMcpNone: String = "未配置"
    override fun inspectorToolCount(count: Int): String = "· $count 工具"
    override fun inspectorMoreTools(count: Int): String = "+$count 项"

    // --- Tool Renderers ---
    override val toolRunning: String = "运行中"
    override val toolError: String = "失败"
    override fun toolLinesCount(count: Int): String = "$count 行"
    override fun toolMatchesCount(count: Int): String = "$count 处匹配"
    override fun toolFilesCount(count: Int): String = "$count 个文件"
    override fun toolEntriesCount(count: Int): String = "$count 项"
    override fun toolFullOutput(path: String): String = "完整输出：$path"
    override fun toolMoreDiffLines(count: Int): String = "…（还有 $count 行变更，Ctrl+O 展开）"
    override fun toolEarlierLinesExpand(count: Int): String = "…（前面还有 $count 行，Ctrl+O 展开）"
    override fun toolMoreMatchesExpand(count: Int): String = "…（还有 $count 行匹配，Ctrl+O 展开）"
    override fun toolMoreFilesExpand(count: Int): String = "…（还有 $count 个文件，Ctrl+O 展开）"
    override fun toolMoreEntriesExpand(count: Int): String = "…（还有 $count 项，Ctrl+O 展开）"

    // --- Modals ---
    override val filterPlaceholder: String = "输入筛选..."
    override fun filterModalHint(hasQuery: Boolean): String {
        val esc = if (hasQuery) "Esc 清空" else "Esc 关闭"
        return "↑↓ 切换 · Enter 选择 · 输入筛选 · $esc"
    }
    override val paletteTitle: String = "命令面板"
    override val paletteSearchPlaceholder: String = "搜索命令、模型、主题、会话..."
    override val paletteAllLabel: String = "全部"
    override val paletteNoMatching: String = "  （无匹配命令）"
    override fun paletteHint(categoryLabel: String, hasQuery: Boolean): String {
        val esc = if (hasQuery) "Esc 清空" else "Esc 关闭"
        return "↑↓ 切换 · Enter 执行 · Tab 分类 ($categoryLabel) · $esc"
    }
    override fun paletteCategoryLabel(category: String): String = when (category) {
        "MODEL" -> "模型"
        "ACTION" -> "操作"
        "LOOP" -> "循环"
        "THEME" -> "主题"
        "SESSION" -> "会话"
        "CMD" -> "命令"
        else -> category
    }
    override val modelSelectorTitle: String = "选择模型"
    override val modelSelectorSyncingCli: String = "同步 CLI… · "
    override val modelScopeAll: String = "全部"
    override fun modelScopeReady(count: Int): String = "可用:$count"
    override val modelFilterPlaceholderWide: String = "筛选模型（如 gpt、claude、gemini）..."
    override val modelFilterPlaceholderNarrow: String = "筛选..."
    override val modelEmptyUnauthenticated: String = "  暂无可用模型（按 Tab 看全部，或运行 /login）"
    override val modelEmptyNoMatch: String = "  （无匹配模型）"
    override val modelKindReasoning: String = "推理"
    override val modelKindStandard: String = "标准"
    override val modelEffortLabel: String = "思考"
    override val modelEffortNoneSelected: String = "思考  未选择模型"
    override fun modelEffortFixed(level: String): String = "固定 ($level)"
    override val modelEffortFixedHint: String = "      该模型推理深度固定，不可调整"
    override val modelEffortUnsupported: String = "该模型不支持思考模式 (off)"
    override val modelEffortUnsupportedHint: String = "      切换到推理模型可调节思考深度"
    override fun modelSelectorHint(hasRefresh: Boolean, hasQuery: Boolean, width: Int): String {
        val escAction = if (hasQuery) "Esc 清空" else "Esc 关闭"
        return when {
            width < 46 -> "↑↓ 模型 · ←→ 深度 · Enter · $escAction"
            hasRefresh && width >= 70 -> "↑↓ 模型 · ←→ 深度 · Tab 范围 · Ctrl+R 刷新 · Enter 选择 · $escAction"
            else -> "↑↓ 模型 · ←→ 深度 · Tab 范围 · Enter 选择 · $escAction"
        }
    }
    override val confirmModalHint: String = "←→/Tab 切换 · Enter 确认 · Y 是 · N/Esc 取消"
    override val textInputSecretPlaceholder: String = "粘贴或输入密钥..."
    override val textInputDefaultPlaceholder: String = "请输入..."
    override val textInputModalHint: String = "Enter 提交 · Ctrl+U 清空 · Esc 取消"
    override val multilineEditorPlaceholder: String = "输入内容（Enter 换行，Ctrl+S 保存）..."
    override val multilineEditorHint: String = "Enter 换行 · Ctrl+S / Alt+Enter 保存 · Esc 取消"
    override val multilineEditorTitleRight: String = "Ctrl+S 保存 · Esc 取消"
    override val loginProviderPrefix: String = "服务商："
    override val loginDeviceCodePrefix: String = "设备码："
    override val loginOpenPrefix: String = "打开："
    override val loginAuthorizeInBrowser: String = "请在浏览器中完成授权："
    override val loginApiKeyPlaceholder: String = "粘贴或输入 API Key..."
    override val loginTypeValuePlaceholder: String = "请输入..."
    override val loginCopiedDeviceCode: String = "✓ 已复制设备码"
    override val loginCopiedUrl: String = "✓ 已复制链接"
    override val loginClipboardUnavailable: String = "剪贴板不可用"
    override val loginHintSelect: String = "↑↓ 切换 · Enter 选择 · Esc 取消"
    override val loginHintInput: String = "Enter 提交 · Ctrl+U 清空 · Esc 取消"
    override val loginHintDeviceCode: String = "C 复制设备码 · U 复制链接 · Esc 取消"
    override val loginHintAuthUrl: String = "C 复制链接 · Esc 取消"
    override val loginHintCancelOnly: String = "Esc 取消"

    // --- Session Tree Picker ---
    override val treeEmpty: String = "当前会话还没有记录。"
    override val treeEmptyEntries: String = "  （暂无会话记录）"
    override val treeNoMatches: String = "  （无匹配节点）"
    override val treeSearchPlaceholder: String = "筛选分支节点..."
    override val treeHintClear: String = "  输入筛选  Esc 清空"
    override val treeHintNav: String = "  ← 父节点  → 子节点  输入筛选  Esc 关闭"
    override val treeTitle: String = "会话分支"
    override val treeSummarizeTitle: String = "会话分支（切换时总结旧分支）"

    // --- Activity, Toasts, Notices, Shortcuts ---
    override val activityWorking: String = "处理中..."
    override val activityGenerating: String = "生成回复中..."
    override val activityThinking: String = "思考中..."
    override val activityResponding: String = "回复中..."
    override fun activityPreparingTool(name: String?): String =
        if (!name.isNullOrBlank()) "准备调用 $name..." else "准备调用工具..."
    override fun activityRunningTool(name: String, extraActive: Int): String =
        if (extraActive > 0) "执行 $name（+$extraActive 并行）" else "执行 $name"
    override fun activityRunningBash(preview: String): String = "运行命令：$preview"
    override fun activityCompacting(reason: String): String = "压缩上下文 ($reason)..."
    override fun activityRetrying(attempt: Int, maxAttempts: Int, delaySec: Long): String =
        "${delaySec}s 后重试 ($attempt/$maxAttempts)..."
    override val activitySummarizingBranch: String = "总结原分支..."
    override val activityConnectingMcp: String = "正在连接 MCP 服务..."
    override val activityReconnectingMcp: String = "重连 MCP..."
    override val activityProbingCli: String = "检测本地 CLI..."
    override val ctrlCAgainToExit: String = "再按一次 Ctrl+C 退出"
    override val ctrlCCancelledFileLoad: String = "已取消文件加载 · 再按 Ctrl+C 退出"
    override val ctrlCCancelledBash: String = "已取消命令 · 再按 Ctrl+C 退出"
    override val ctrlCCancelledSummary: String = "已取消总结 · 再按 Ctrl+C 退出"
    override val ctrlCAborted: String = "已中断 · 再按 Ctrl+C 退出"
    override val toastToolsExpandedKey: String = "✓ 已展开工具输出 (Ctrl+O)"
    override val toastToolsCollapsedKey: String = "✓ 已折叠工具输出 (Ctrl+O)"
    override val toastToolsExpanded: String = "✓ 已展开工具输出"
    override val toastToolsCollapsed: String = "✓ 已折叠工具输出"
    override val toastThinkingVisibleKey: String = "✓ 已显示思考过程 (Ctrl+T)"
    override val toastThinkingFoldedKey: String = "✓ 已折叠思考过程 (Ctrl+T)"
    override val toastThinkingVisible: String = "✓ 已显示思考过程"
    override val toastThinkingFolded: String = "✓ 已折叠思考过程"
    override fun toastThinkingLevel(level: String): String = "✓ 思考深度：$level"
    override val toastThinkingUnsupported: String = "当前模型不支持调节思考深度。"
    override val toastInspectorFullscreenOnly: String = "右侧状态栏仅在全屏模式下可用（/settings 切换）。"
    override val toastInspectorHidden: String = "已隐藏状态栏（Ctrl+B 显示）"
    override fun toastInspectorEnabledNarrow(minCols: Int): String = "已开启状态栏（终端 >= $minCols 列时显示）"
    override val toastInspectorVisible: String = "已显示状态栏（Ctrl+B 隐藏）"
    override val toastClipboardEmpty: String = "剪贴板为空或不可用。"
    override fun toastExternalEditorError(detail: String): String = "外部编辑器错误：$detail"
    override val toastExternalEditorCancelled: String = "已取消外部编辑，或未找到可用编辑器。"
    override val toastBusyCompacting: String = "正在压缩或总结，请稍候或按 Esc 取消。"
    override val toastTuiFullscreenSaved: String = "✓ 显示模式：全屏（已保存）"
    override val toastTuiRegularSaved: String = "✓ 显示模式：行内（已保存）"
    override val toastHardwareCursorEnabled: String = "✓ 已启用系统光标（已保存）"
    override val toastSoftwareCursorEnabled: String = "✓ 已切换为样式光标（已保存）"
    override val toastLoopDebugEnabled: String = "✓ 已开启 Loop 调试快照（已保存）"
    override val toastLoopDebugDisabled: String = "✓ 已关闭 Loop 调试快照（已保存）"
    override val toastCopiedLastResponse: String = "✓ 已复制上一条回复"
    override val toastCopyFailed: String = "复制失败，剪贴板不可用。"
    override val toastNothingToCopy: String = "暂无可复制的回复。"
    override val toastReloadBusy: String = "任务运行中无法重载，请等待完成或按 Esc 中断。"
    override fun toastThemeSwitched(name: String): String = "✓ 主题已切换：$name"
    override fun toastCliModelsRefreshed(discoveredCount: Int): String =
        if (discoveredCount > 0) "✓ 已刷新 CLI 模型（发现 $discoveredCount 个）"
        else "✓ 已刷新 CLI 模型（使用默认回退）"
    override fun toastCliPermissionSet(policy: String): String = "✓ CLI 权限策略：$policy"
    override fun toastSessionRenamed(name: String): String = "✓ 会话已重命名为「$name」"
    override fun toastNewSession(shortId: String): String = "✓ 已新建会话 ($shortId)"
    override fun toastLoggedOut(providerId: String): String = "✓ 已退出 $providerId 登录"
    override fun toastModelSwitched(provider: String, modelId: String, effort: String?, saved: Boolean): String {
        val effortPart = effort?.let { " · 思考 $it" }.orEmpty()
        val suffix = if (saved) "" else "（保存失败）"
        return "✓ 模型：$provider/$modelId$effortPart$suffix"
    }
    override fun toastModelTextOnlyWarning(provider: String, modelId: String): String =
        "模型 $provider/$modelId 仅支持文本，图片已转为占位说明发送。"
    override fun toastAttachedSummary(summary: String, textOnlyModelId: String?, warning: String?): String = when {
        textOnlyModelId != null -> "⚠ 纯文本模型 ($textOnlyModelId) · $summary（/model 切换）"
        warning != null -> "$summary（$warning）"
        else -> "✓ $summary"
    }
    override fun toastSettingsSaveFailed(error: String?): String =
        if (error.isNullOrBlank()) "⚠ 保存 settings.json 失败" else "⚠ 保存设置失败：$error"
    override fun noticeUntrustedMcp(path: String): String =
        "已跳过未信任的项目配置 $path（使用 --trust-project 可允许加载）。"
    override fun noticeSteered(summary: String): String = "已插队引导：$summary"
    override fun noticeAttachedPrefix(labels: String): String = "_[附件：$labels]_"
    override fun noticeImageAttachmentFallback(count: Int): String = "（见附带的 $count 张图片）"
    override fun noticeMcpConnected(ok: Int, total: Int, toolsCount: Int): String =
        "MCP 已连接：$ok/$total 个服务，$toolsCount 个工具。"
    override fun noticeCompacted(reason: String, tokensBefore: Long): String =
        "已压缩上下文（$reason；压缩前 $tokensBefore tokens）。"
    override val noticeNothingToCompact: String = "暂无可压缩内容。"
    override fun noticeRetryExhausted(error: String): String = "重试次数已用尽：$error"
    override val noticeCannotNewSessionBusy: String = "任务运行中，请先按 Esc 中断后再新建会话。"
    override fun noticeCannotStartSession(msg: String?): String = "新建会话失败：$msg"
    override fun noticeModelNotFound(arg: String): String = "未找到模型：$arg"
    override fun noticeInvalidThinkingLevel(arg: String): String = "无效的思考深度：$arg"
    override val noticeNoModelsRegistered: String = "没有可用的已注册模型。"
    override fun noticeCliToolsExternal(provider: String, policy: String, bindInfo: String): String =
        "当前工具由外部 CLI ($provider) 接管（策略=$policy$bindInfo），用 `/cli` 查看后端或修改权限。"
    override fun noticeActiveTools(count: Int, list: String): String = "已启用工具 ($count)：$list"
    override fun noticeStats(sessionId: String, user: Int, assistant: Int, toolCalls: Int, inputTok: Long, outputTok: Long, totalTok: Long): String =
        "会话 $sessionId：用户 $user 条，回复 $assistant 条，工具 $toolCalls 次 • tokens 输入=$inputTok 输出=$outputTok 总计=$totalTok"
    override fun noticeSessionInfo(id: String, file: String, name: String): String =
        "会话 ID：$id • 文件：$file • 名称：$name"
    override val noticeUsageName: String = "用法：/name <会话标题>"
    override val noticeCannotSwitchBranchBusy: String = "任务运行中，请先按 Esc 中断后再切换分支。"
    override val noticeUsageLabel: String = "用法：/label <标签> | /label <节点ID> <标签> | /label clear"
    override val noticeNoEntryToLabel: String = "当前还没有可标记的会话节点。"
    override fun noticeLabelCleared(entryId: String): String = "已清除节点 $entryId 的标签。"
    override fun noticeLabelSet(entryId: String, label: String): String = "已为节点 $entryId 添加标签「$label」。"
    override fun noticeLabelFailed(msg: String?): String = "设置标签失败：$msg"
    override val noticeCannotForkBusy: String = "任务运行中，请先按 Esc 中断后再分叉会话。"
    override fun noticeForked(entryId: String, newSessionId: String): String = "已从 $entryId 分叉 → 新会话 $newSessionId。"
    override fun noticeForkFailed(msg: String?): String = "分叉失败：$msg"
    override val noticeNoUserMessagesToFork: String = "当前分支没有可分叉的用户消息。"
    override val noticeCannotResumeBusy: String = "任务运行中，请先按 Esc 中断后再切换会话。"
    override fun noticeResumed(sessionId: String, path: String?): String =
        if (path != null) "已恢复会话 $sessionId（$path）。" else "已恢复会话 $sessionId。"
    override fun noticeResumeFailed(msg: String?): String = "恢复会话失败：$msg"
    override fun noticeNoMatchingSessions(dir: String): String = "在 $dir 中未找到匹配的会话。"
    override fun noticeThemeNotFound(name: String, available: String): String =
        "未找到主题 '$name'，可选：$available"
    override fun noticeExportedHtml(path: String): String = "已导出 HTML：$path"
    override fun noticeExportFailed(msg: String?): String = "导出失败：$msg"
    override fun noticeReloadedResources(skills: Int, templates: Int, contextFiles: Int): String =
        "已重载资源：$skills 个技能，$templates 个模板，$contextFiles 份上下文文件。"
    override fun noticeReloadedResourcesWithMcp(skills: Int, templates: Int, contextFiles: Int, mcpServers: Int): String =
        "已重载资源：$skills 个技能，$templates 个模板，$contextFiles 份上下文文件，$mcpServers 个 MCP 服务。"
    override fun noticeTreeNavCancelled(): String = "分支切换已被扩展取消。"
    override fun noticeTreeSwitched(entryId: String, summarized: Boolean): String =
        "已切换到分支节点 $entryId${if (summarized) "（已生成分支总结）" else ""}。"
    override fun noticeTreeFailed(msg: String?): String = "切换分支失败：$msg"
    override val noticeCliRegistryUnavailable: String = "当前会话未启用本地 CLI 后端。"
    override fun noticeCliCurrentPermission(policy: String): String =
        "当前 CLI 权限策略：$policy。用法：/cli permission <ask|accept-edits|auto|plan|yolo>"
    override fun noticeCliInvalidPermission(raw: String): String =
        "无效的 CLI 权限策略 '$raw'，可选：ask、accept-edits、auto、plan、yolo"
    override val noticeCliUsage: String = "用法：/cli [status | models | permission <ask|accept-edits|auto|plan|yolo>]"
    override val noticeMcpDisabled: String = "MCP 未启用或尚未配置服务（可用 `pik mcp add` 添加）。"
    override val noticeMcpNoneConfigured: String = "未配置 MCP 服务。"
    override val noticeMcpServersHeader: String = "MCP 服务列表："
    override val noticeMcpReconnectBusy: String = "任务运行中无法重连 MCP。"
    override fun noticeMcpReconnectedOne(target: String, status: String, tools: Int): String =
        "MCP '$target'：$status（$tools 个工具）"
    override fun noticeMcpReconnectFailed(msg: String?): String = "MCP 重连失败：$msg"
    override fun noticeMcpReconnectedAll(ok: Int, total: Int): String = "MCP 重连完成：$ok/$total 已连接。"
    override val noticeMcpUsage: String = "用法：/mcp [status|list|paths|reconnect [服务名]]"
    override val noticeMcpConfigPathsHeader: String = "MCP 配置文件路径："
    override val noticeMcpGlobalPathLabel: String = "全局"
    override val noticeMcpProjectPathLabel: String = "项目"
    override val noticeMcpAddReloadHint: String =
        "可用 `pik mcp add ...` 或在 `/env` 按 E 编辑 mcp.json，保存后执行 `/reload` 或 `/mcp reconnect` 即刻生效。"
    override fun noticeMcpCliInheritHint(provider: String): String =
        "提示：当前 CLI 后端 '$provider' 处于 mcpMode=inherit，由外部 CLI 自行管理 MCP。"
    override fun noticeSkillsHeader(count: Int): String = "技能（已加载 $count 个）："
    override val noticeSkillsDirectoriesHeader: String = "扫描目录（后者覆盖前者）："
    override val noticeSkillsNoneHint: String =
        "暂未加载任何技能。可将 <技能名>/SKILL.md 放入上方目录后执行 `/reload`。"
    override val noticeSkillsUsage: String = "用法：/skills [list | paths]"
    override val skillsScopeGlobalShared: String = "全局通用"
    override val skillsScopeGlobalAgent: String = "全局"
    override val skillsScopeProjectShared: String = "项目通用"
    override val skillsScopeProjectAgent: String = "项目"
    override val pathExistsTag: String = "存在"
    override val pathMissingTag: String = "未创建"
    override val pathUntrustedTag: String = "未信任"
    override val pathTrustedTag: String = "已信任"
    override val capabilitiesTitle: String = "能力与目录"
    override val capabilitiesTabOverview: String = "总览"
    override val capabilitiesTabSkills: String = "技能"
    override val capabilitiesTabMcp: String = "MCP"
    override val capabilitiesTabPromptsContext: String = "模板与上下文"
    override val capabilitiesHintWide: String = "↑↓ 选择 · Tab 切换 · Enter 操作 · E 编辑 mcp.json · R 重载 · C 复制 · Esc 关闭"
    override val capabilitiesHintCompact: String = "↑↓ · Tab · Enter · E 编辑 · R 重载 · C 复制 · Esc"
    override val capabilitiesSectionSkillsDirs: String = "技能目录"
    override val capabilitiesSectionMcpConfigs: String = "MCP 配置文件"
    override val capabilitiesSectionPromptsDirs: String = "提示模板"
    override val capabilitiesSectionContextFiles: String = "上下文文件"
    override val capabilitiesEditMcpAction: String = "编辑"
    override val capabilitiesCopyPathAction: String = "复制"
    override val capabilitiesInsertSkillAction: String = "填入"
    override val capabilitiesInsertPromptAction: String = "填入"
    override val capabilitiesReconnectAction: String = "重连"
    override val capabilitiesEmptySkills: String = "暂未加载技能 — 将 <技能名>/SKILL.md 放入上方目录后按 R 热重载。"
    override val capabilitiesEmptyMcp: String = "暂未配置 MCP 服务 — 按 E 直接编辑全局 mcp.json。"
    override val capabilitiesEmptyPrompts: String = "暂未加载提示模板（在全局或项目 prompts 目录放置 .md 文件）。"
    override val capabilitiesEmptyContext: String = "暂未加载 AGENTS.md / CLAUDE.md 上下文文件。"
    override val capabilitiesMcpDisabledBanner: String = "当前会话已禁用 MCP（--no-mcp）。"
    override fun capabilitiesMcpCliInheritBanner(provider: String): String =
        "当前 CLI 后端 '$provider' 处于 mcpMode=inherit，由外部 CLI 自行管理 MCP。"
    override val capabilitiesUntrustedProjectBanner: String =
        "项目 .pik/mcp.json 尚未信任（重启并加 --trust-project 可启用）。"
    override fun toastCopiedPath(path: String): String = "✓ 已复制路径：$path"
    override fun toastMcpConfigSavedReloading(path: String): String = "✓ 已保存 $path · 正在重载 MCP..."
    override fun toastMcpConfigInvalidJson(msg: String?): String =
        "⚠ mcp.json 不是合法 JSON（未保存）：${msg ?: "解析失败"}"
    override val toastMcpConfigUnchanged: String = "mcp.json 未变更。"
    override fun toastReloadedSheetSummary(skills: Int, mcpOk: Int, mcpTotal: Int): String =
        "✓ 已重载：$skills 技能 · $mcpOk/$mcpTotal MCP"
    override val noticeAuthManagerMissing: String = "当前会话未配置认证管理器。"
    override fun noticeUnknownProvider(arg: String, supported: String): String =
        "未知服务商 '$arg'，支持：$supported"
    override fun noticeNoCredentialsForProvider(providerId: String): String =
        "未找到 '$providerId' 的已保存凭据。"
    override val noticeNoCredentialsToLogout: String = "暂无已保存的登录凭据。"
    override fun noticeLoginFailed(providerId: String, msg: String): String = "$providerId 登录失败：$msg"
    override fun noticeLoginSavedWarn(baseLabel: String, provider: String, modelId: String, err: String): String =
        "$baseLabel，已选用 $provider/$modelId，但写入 settings.json 失败：$err"
    override fun toastLoginSuccess(baseLabel: String, provider: String?, modelId: String?, saveFailed: Boolean): String = when {
        provider != null && modelId != null && saveFailed -> "✓ $baseLabel · $provider/$modelId（保存失败）"
        provider != null && modelId != null -> "✓ $baseLabel · 默认：$provider/$modelId"
        else -> "✓ $baseLabel"
    }
    override val loginSelectRegion: String = "选择区域"
    override val loginSelectGlmPlaceholder: String = "选择 GLM 接入点..."
    override val loginFilterProvidersPlaceholder: String = "筛选服务商..."
    override val loginProviderStatusReady: String = "● 已就绪"
    override val loginProviderStatusNotLoggedIn: String = "○ 未登录"
    override val loginSelectProviderTitle: String = "登录 · 选择服务商"
    override val loginModalTitlePrefix: String = "登录 · "
    override val logoutTitle: String = "退出登录"
    override val logoutPlaceholder: String = "筛选已登录服务商..."
    override val logoutRemoveDesc: String = "清除已保存凭据"
    override val selectThinkingTitle: String = "选择思考深度"
    override val selectThinkingPlaceholder: String = "筛选思考深度..."
    override val mcpServersTitle: String = "MCP 服务"
    override val mcpServersPlaceholder: String = "筛选 MCP 服务..."
    override val mcpEnterReconnect: String = "Enter 重连"
    override val selectThemeTitle: String = "选择主题"
    override val selectThemePlaceholder: String = "筛选主题（Neva 昼夜、Gris A/B/C、经典）..."
    override val forkModalTitle: String = "从历史消息分叉"
    override val forkFilterPlaceholder: String = "筛选用户消息..."
    override val resumeModalTitle: String = "恢复会话"
    override val resumeFilterPlaceholder: String = "按名称或内容筛选会话..."
    override fun resumeMessagesDesc(count: Int): String = "$count 条消息"
    override val slashHelpText: String = """
        常用命令与快捷键：
          Ctrl+K / /palette      命令面板（快速搜索模型、操作、主题、会话）
          Ctrl+B / /inspector    开关右侧状态栏（全屏 >= 108 列）
          /settings              打开设置（语言、主题、显示模式、状态栏、自动压缩等）
          /language [auto|en|zh] 切换界面语言（别名：/lang）
          /model [模型]          切换模型与思考深度
          /thinking [深度]       设置思考深度（off|minimal|low|medium|high|xhigh|max）
          /tree [--summarize]    查看并切换会话分支
          /label [id] <标签>     给节点加书签（clear 清除）
          /fork [entryId]        从历史消息分叉新会话
          /resume [关键词]       恢复历史会话
          /theme [主题]          切换配色主题
          /export [file.html]    导出当前会话为 HTML
          /copy                  复制上一条回复
          /login [服务商]        登录或查看认证状态
          /logout [服务商]       清除已保存凭据
          /reload                重载设置、快捷键、技能、模板、模型与 MCP 配置
          /env                   打开能力与目录面板（技能 / MCP / 模板 / 上下文）
          /skills [list|paths]   打开技能面板或查看扫描目录
          /mcp [list|paths|reconnect]  打开 MCP 面板、查看配置路径或重连
          /cli [status|models|permission]  查看本地 CLI 后端与权限策略
          /tools                 查看已启用工具
          /stats                 查看 Token 与费用统计
          /session               查看会话 ID 与路径
          /name <标题>           重命名当前会话
          /compact [说明]        压缩对话上下文
          /new, /clear           开启新会话并清屏
          /loop [子命令]         打开 Loop Studio 或管理自主循环（Alt+0..9, Alt+P）
          /quit, /exit           退出交互模式
          !命令 / !!命令         执行终端命令（Esc 取消；!! 不记入上下文）
          Ctrl+O / Ctrl+T        展开/折叠工具 · 显示/折叠思考
          Ctrl+V / Alt+V         粘贴剪贴板文本、截图或文件
          Ctrl+L / Ctrl+P        选择模型 · 切换模型
          Shift+Tab / Ctrl+G     切换思考深度 · 调用外部编辑器
          Alt+Enter / Alt+Up     追加后续消息 · 撤回排队消息
          PgUp/PgDn, Ctrl+Home/End  全屏模式下滚动历史
    """.trimIndent()
    override val hotkeysText: String get() = slashHelpText

    // --- Autocomplete descriptions ---
    override val cmdDescLoop: String = "打开 Loop Studio 或管理多角色自主循环"
    override val cmdDescPalette: String = "打开命令面板 (Ctrl+K)"
    override val cmdDescInspector: String = "开关右侧状态栏 (Ctrl+B)"
    override val cmdDescHelp: String = "查看命令与快捷键"
    override val cmdDescHotkeys: String = "查看快捷键"
    override val cmdDescModel: String = "切换模型与思考深度"
    override val cmdDescThinking: String = "设置思考深度"
    override val cmdDescMcp: String = "打开 MCP 面板、查看配置路径或重连"
    override val cmdDescSkills: String = "打开技能面板或查看扫描目录"
    override val cmdDescEnv: String = "打开能力与目录面板（技能 / MCP / 模板 / 上下文）"
    override val cmdDescCli: String = "查看本地 CLI 或切换权限策略"
    override val cmdDescTree: String = "浏览并切换会话分支"
    override val cmdDescTreeSummarize: String = "切换时总结原分支"
    override val cmdDescLabel: String = "为当前节点或指定节点添加标签"
    override val cmdDescFork: String = "从历史用户消息分叉会话"
    override val cmdDescResume: String = "恢复历史会话"
    override val cmdDescSettings: String = "设置语言、主题、显示模式与行为"
    override val cmdDescLanguage: String = "切换界面语言（auto / en / zh）"
    override val cmdDescTheme: String = "切换配色主题"
    override val cmdDescExport: String = "导出会话为独立 HTML 文件"
    override val cmdDescCopy: String = "复制上一条回复到剪贴板"
    override val cmdDescLogin: String = "登录服务商或查看认证状态"
    override val cmdDescLogout: String = "清除服务商登录凭据"
    override val cmdDescReload: String = "重载设置、技能、模板与模型配置"
    override val cmdDescTools: String = "查看当前已启用工具"
    override val cmdDescStats: String = "查看 Token 用量与费用"
    override val cmdDescSession: String = "查看会话 ID 与文件路径"
    override val cmdDescName: String = "设置会话名称"
    override val cmdDescCompact: String = "压缩对话上下文"
    override val cmdDescNew: String = "开启新会话"
    override val cmdDescClear: String = "开启新会话并清空记录"
    override val cmdDescQuit: String = "退出交互模式"
    override val cmdDescExit: String = "退出交互模式"
    override val cmdDescExtensionFallback: String = "扩展命令"

    // --- Command Palette entries ---
    override val palTuiToRegular: String = "显示模式：切换为行内滚动"
    override val palTuiToFullscreen: String = "显示模式：切换为全屏"
    override val palHideInspector: String = "隐藏右侧状态栏"
    override val palShowInspector: String = "显示右侧状态栏"
    override val palCollapseTools: String = "折叠工具输出"
    override val palExpandTools: String = "展开工具输出"
    override val palFoldThinking: String = "折叠思考过程"
    override val palShowThinking: String = "显示思考过程"
    override val palCycleThinking: String = "切换思考深度"
    override val palProviderAuth: String = "服务商认证 / 登录"
    override val palUseSoftwareCursor: String = "改用样式光标"
    override val palUseHardwareCursor: String = "改用系统光标（兼容输入法）"
    override val palOpenSettings: String = "打开设置"
    override fun palLanguageSwitch(targetLabel: String): String = "语言：$targetLabel"
    override val palReloadResources: String = "重载资源（技能 / MCP / 模板 / 上下文）"
    override val palOpenCapabilities: String = "能力与目录面板（技能 / MCP / 模板 / 上下文）"
    override val palEditMcpConfig: String = "MCP：用外部编辑器打开全局 mcp.json"
    override val palCompactContext: String = "压缩对话上下文"
    override val palCopyLastResponse: String = "复制上一条回复"
    override val palLoopDebugOn: String = "Loop 调试：开启会话参数快照"
    override val palLoopDebugOff: String = "Loop 调试：关闭会话参数快照"
    override val palLoopPause: String = "Loop：暂停执行"
    override val palLoopResume: String = "Loop：继续执行"
    override val palLoopStep: String = "Loop：单步执行"
    override val palLoopStop: String = "Loop：停止当前任务"
    override val palLoopOpenStudio: String = "Loop：打开 Loop Studio（AI 起草与蓝图编排）"
    override val palLoopAiDraft: String = "Loop：一句话 AI 起草蓝图"
    override fun palLoopStudioPreset(presetName: String): String = "Loop Studio：$presetName"
    override val palBrowseTree: String = "浏览会话分支"
    override val palResumeSession: String = "恢复历史会话"
    override val palForkMessage: String = "从历史消息分叉"
    override val palExportHtml: String = "导出会话为 HTML"
    override val palNewSession: String = "开启新会话"
    override fun palThemeItem(name: String): String = "主题：$name"
    override val palThemeActive: String = "当前"

    // --- Loop Studio & Modals ---
    override val loopStudioTitle: String = "Loop Studio · 角色蓝图工作台"
    override val loopLastUsedBadge: String = "(上次使用)"
    override val loopLastUsedShort: String = "上次"
    override fun loopLoadTemplateFailed(spec: String, msg: String?): String = "载入模板 '$spec' 失败：$msg"
    override val loopNewRoleTitle: String = "新建角色"
    override fun loopEditRoleTitle(roleId: String): String = "编辑角色 · @$roleId"
    override val loopInheritModelLabel: String = "（继承会话默认模型）"
    override val loopInheritModelDesc: String = "跟随当前会话模型"
    override fun loopPickModelPlaceholder(current: String): String = "搜索模型（当前：$current）..."
    override val loopPickModelTitle: String = "为角色选择模型"
    override val loopEditRolePromptTitle: String = "编辑角色 System Prompt"
    override val loopEditRolePromptHint: String = "编写角色系统指令（Ctrl+S 保存，Esc 返回）："
    override fun loopSaveGlobalRoleFailed(msg: String?): String = "保存全局角色失败：$msg"
    override fun loopSaveProjectRoleFailed(msg: String?): String = "保存项目角色失败：$msg"
    override val loopExpandAiDraftTitle: String = "✦ 多行展开 · AI 起草需求"
    override val loopExpandAiDraftPrompt: String = "描述角色分工、循环阶段、验证命令或返工规则（Ctrl+S 生成，Esc 返回）："
    override fun loopDeleteRoleFailed(msg: String?): String = "删除角色卡失败：$msg"
    override fun loopBatchSaveGlobalDesc(count: Int): String = "跨项目复用全部 $count 个 AI 角色"
    override fun loopBatchSaveProjectDesc(count: Int): String = "随仓库共享全部 $count 个 AI 角色"
    override val loopBatchSaveGlobalLabel: String = "保存到全局角色库 (~/.pik/agent/agents/*.md)"
    override val loopBatchSaveProjectLabel: String = "保存到本项目角色库 (.pik/agents/*.md)"
    override fun loopBatchSavePlaceholder(count: Int): String = "选择 $count 个 AI 角色的保存位置..."
    override fun loopBatchSaveSuccess(count: Int): String = "✓ 已批量保存 $count 个 AI 角色"
    override fun loopBatchSaveFailed(msg: String?): String = "批量保存失败：$msg"
    override fun loopBatchSaveTitle(count: Int): String = "批量保存 AI 角色 ($count 个)"
    override fun loopEditNodeTitle(nodeId: String): String = "编辑节点 · $nodeId"
    override fun loopEditStepPromptTitle(nodeId: String): String = "编辑步骤 Prompt · $nodeId"
    override val loopEditStepPromptHint: String = "编写该步骤执行指令（Ctrl+S 保存，Esc 返回）："
    override val loopTemplatePickerPlaceholder: String = "选择模板或已保存的蓝图 JSON..."
    override fun loopLoadFailed(msg: String?): String = "载入失败：$msg"
    override val loopTemplatePickerTitle: String = "载入 Loop 模板 / 蓝图"
    override val loopNarrowAiDraftPrompt: String = "✦ 一句话起草 LoopPlan（自动生成角色与蓝图）："
    override val loopNarrowAiDraftPlaceholder: String = "如：先规划再实现，最后审查打回"
    override val loopNarrowAiDraftTitle: String = "✦ 一句话 AI 起草"
    override val loopSavePlanIdPrompt: String = "蓝图 ID（保存到 loops/<id>.json）："
    override val loopSavePlanIdPlaceholder: String = "如 feature-dev-loop"
    override fun loopSavePlanGlobalLabel(id: String): String = "保存到全局蓝图 (~/.pik/agent/loops/$id.json)"
    override val loopSavePlanGlobalDesc: String = "跨项目可用"
    override fun loopSavePlanProjectLabel(id: String): String = "保存到本项目蓝图 (.pik/loops/$id.json)"
    override val loopSavePlanProjectDesc: String = "团队共享"
    override val loopSavePlanScopePlaceholder: String = "选择蓝图保存位置..."
    override fun loopSavePlanSuccess(path: String): String = "✓ 已保存蓝图 → $path"
    override fun loopSavePlanFailed(msg: String?): String = "保存蓝图失败：$msg"
    override val loopSavePlanScopeTitle: String = "选择蓝图保存位置"
    override val loopSavePlanIdTitle: String = "保存 LoopPlan JSON"
    override fun loopRestoredLastTemplate(name: String): String = "✓ 已恢复上次模板「$name」"

    // LoopStudioModal internals
    override val studioUnsavedTag: String = " · 未保存"
    override val studioAiDraftingTag: String = " · 起草中..."
    override fun studioAiRolesBadge(count: Int): String = " · ${count} AI角色"
    override fun studioSavedPlanBanner(path: String): String = "✓ 已保存蓝图 → $path"
    override val studioAiDraftingHint: String = "正在生成角色与蓝图..."
    override fun studioAiDraftDoneBanner(planName: String, repaired: Boolean, mappedRoles: Int, aiRoles: Int, steps: Int, warnings: Int): String {
        val repairTag = if (repaired) " (自动修复)" else ""
        val warnTag = if (warnings > 0) " · ${warnings}项提示" else ""
        val saveTip = if (aiRoles > 0) " · 按 W 保存AI角色" else ""
        return "✓ 已生成「$planName」$repairTag：${mappedRoles}角色(${aiRoles}新增) / ${steps}步骤$warnTag$saveTip"
    }
    override fun studioAiDraftFailedBanner(msg: String): String = "✖ AI 起草失败：$msg"
    override val studioAiDraftCancelledBanner: String = "已取消 AI 起草，保留当前草稿"
    override val studioEscCloseWarnBanner: String = "草稿未保存：再按一次 Esc 放弃关闭，或按 Ctrl+S 保存"
    override val studioEnterPromptFirstBanner: String = "请先输入需求，如：先规划再编码，最后只读审查"
    override fun studioInsertedRoleBanner(roleId: String): String = "已将 @$roleId 插入蓝图"
    override fun studioCreatedRoleBanner(roleId: String): String = "✓ 已创建角色 @$roleId"
    override fun studioUpdatedRoleBanner(roleId: String): String = "✓ 已更新角色 @$roleId"
    override fun studioBuiltinRoleProtectedBanner(roleId: String): String = "内置角色 @$roleId 不可删除（可按 E 编辑另存）"
    override fun studioDeletedRoleBanner(roleId: String): String = "已删除角色 @$roleId"
    override val studioMovedUpBanner: String = "已上移节点"
    override val studioMovedDownBanner: String = "已下移节点"
    override fun studioUpdatedNodeBanner(nodeId: String): String = "✓ 已更新节点 $nodeId"
    override fun studioInsertedStepBanner(roleId: String): String = "已插入 @$roleId 步骤"
    override fun studioReboundStepBanner(nodeId: String, roleId: String): String = "已将步骤 $nodeId 改为 @$roleId"
    override val studioWrappedRepeatBanner: String = "已用 Repeat 嵌套包裹"
    override fun studioAddedParallelBanner(roleId: String): String = "已添加并行轨道 (@$roleId)"
    override fun studioUpdatedBranchBanner(nodeId: String): String = "✓ 已更新条件分支 $nodeId"
    override fun studioWrappedBranchBanner(roleId: String): String = "已包裹为条件路由 (REVISE → @$roleId)"
    override val studioDeletedNodeBanner: String = "已删除/解包节点"
    override val studioNoAiRolesToSaveBanner: String = "当前没有待保存的 AI 新增角色"
    override fun studioBatchSavedBanner(count: Int, dir: String): String = "✓ 已保存 $count 个 AI 角色到 $dir"
    override fun studioLoadedTemplateBanner(planName: String): String = "已载入模板「$planName」"
    override val studioUndoneBanner: String = "已撤销"
    override val studioRedoneBanner: String = "已重做"
    override val studioNothingToUndoBanner: String = "没有可撤销的操作"
    override val studioNothingToRedoBanner: String = "没有可重做的操作"
    override fun studioValidationBlockedBanner(count: Int, firstPath: String, firstMsg: String): String =
        "✖ 校验未通过 ($count)：$firstPath — $firstMsg"
    override val studioNarrowTabRoles: String = "1 Roles"
    override val studioNarrowTabSteps: String = "2 Steps"
    override val studioNarrowTabGoalRun: String = "3 目标与启动"
    override val studioBlueprintLabel: String = "蓝图："
    override val studioMappingLabel: String = "映射："
    override fun studioMappingSummary(roles: Int, steps: Int, aiRoles: Int): String = "$roles 角色 · $steps 步骤 · $aiRoles AI新增"
    override val studioNarrowFooterRoles: String = "Enter插步 · N建 · E编 · W存AI · Tab切页 · Ctrl+Enter启 · Esc关"
    override val studioNarrowFooterSteps: String = "E编 · R角色 · Shift+R循环 · P并行 · B分支 · Ctrl+Enter启 · Esc关"
    override val studioNarrowFooterGoalRun: String = "Alt+G AI起草 · W存AI · Ctrl+S存 · Ctrl+Enter启 · Esc关"
    override fun studioAiPhaseRepairing(attempt: Int): String = "AI 自动修复中 (第${attempt}轮)"
    override val studioAiPhaseValidating: String = "校验蓝图结构中"
    override val studioAiPhaseDrafting: String = "正在定制角色与蓝图"
    override val studioEscCancelPill: String = "[Esc 取消]"
    override val studioRequirementLabel: String = "   需求："
    override val studioAiDraftBadge: String = "✦ 一句话起草 "
    override val studioAiDraftFocusPill: String = "[Enter 生成 · Ctrl+E 展开]"
    override val studioAiDraftIdlePill: String = "[Alt+G 聚焦]"
    override val studioAiDraftPlaceholder: String = "描述目标与分工，如：先写测试再编码，最后审查..."
    override fun studioRolesHeader(mapped: Int, total: Int, aiCount: Int): String {
        val ai = if (aiCount > 0) " · ${aiCount}AI" else ""
        return " (映射$mapped/$total$ai)"
    }
    override val studioRoleFilterPlaceholder: String = "筛选角色..."
    override val studioRoleToolsLabel: String = "工具："
    override val studioRoleAllTools: String = "全部工具"
    override val studioRolePromptEmpty: String = "（未设系统提示词，按 E 编写）"
    override val studioRoleNoMatch: String = "（无匹配角色）"
    override val studioOtherRolesDivider: String = "── 其他可用角色 ──"
    override fun studioSeqItems(count: Int): String = "${count}项"
    override fun studioParallelTracksCount(count: Int): String = "${count}轨"
    override val studioRoleMissingBadge: String = "[缺失!]"
    override fun studioRolesFooter(aiCount: Int): String {
        val w = if (aiCount > 0) " · W存AI($aiCount)" else ""
        return "Enter插步 · N建 · E编$w"
    }
    override fun studioStepsHeader(planName: String, stepCount: Int): String = " ($planName · ${stepCount}步)"
    override val studioStepsFooter: String = "E编 · R换角色 · Shift+R循环 · P并行 · B分支 · Alt↑↓移 · X删"
    override fun studioNodeStepTitle(id: String, roleId: String, reuse: Boolean): String =
        "步骤 $id · @$roleId · ${if (reuse) "复用会话" else "全新会话"}"
    override fun studioNodeRepeatTitle(id: String, maxIter: Int): String = "循环 $id · 最多 $maxIter 轮"
    override val studioNodeRepeatHint: String = "按 E 改轮次/终止条件/触发器 · Shift+R 可再嵌套"
    override fun studioNodeParallelTitle(id: String, join: String): String = "并行 $id · join=$join"
    override fun studioNodeParallelTracks(tracks: String): String = "轨道：$tracks"
    override fun studioNodeBranchTitle(id: String, cases: String): String = "条件路由 $id · cases=[$cases]"
    override val studioNodeBranchHint: String = "按 E 编辑路由依据、增删 Case 或设兜底"
    override fun studioNodeSequenceTitle(id: String, count: Int): String = "顺序组 $id · $count 个子节点"
    override val studioNodeSequenceHint: String = "在左侧按 Enter 可追加角色步骤到本组"
    override val studioGoalLabel: String = "目标 "
    override val studioGoalPlaceholder: String = "输入本轮目标（AI 起草会自动填入）..."
    override val studioGoalEmptyHint: String = "（按 G 编辑目标，AI 起草会自动填充）"
    override fun studioValidationPassed(roles: Int, steps: Int, warnings: Int): String {
        val w = if (warnings > 0) " · ⚠ $warnings 警告" else ""
        return "  ✓ 校验通过 · $roles 角色 · $steps 步骤 · 可启动$w"
    }
    override fun studioValidationFailed(errors: Int, firstPath: String, firstMsg: String): String =
        "  ✖ 校验阻断 ($errors)：$firstPath — $firstMsg"
    override fun studioGlobalFooterWide(aiCount: Int): String {
        val w = if (aiCount > 0) " · W存AI($aiCount)" else ""
        return "Alt+G AI起草 · Tab 切栏$w · T 模板 · U 撤销 · Ctrl+S 保存 · Ctrl+Enter 启动 · Esc 关闭"
    }

    // LoopRoleEditorModal
    override val roleErrInvalidId: String = "Role ID 无效：仅支持字母、数字、. _ -（如 sec-reviewer）"
    override val roleIdPlaceholder: String = "如 doc-writer / sec-reviewer"
    override val roleIdFixedTag: String = "（固定）"
    override val roleDescLabel: String = "职责描述"
    override val roleDescPlaceholder: String = "一句话职责，如：审查改动并给出放行结论"
    override val roleModelLabel: String = "模型覆盖"
    override fun roleModelPlaceholder(hasPicker: Boolean): String =
        if (hasPicker) "继承默认模型 (Enter 选模型)" else "继承默认模型"
    override val roleThinkingLabel: String = "思考深度"
    override val roleInheritDefault: String = "默认（继承）"
    override val roleAccessLabel: String = "读写权限"
    override val roleReadOnlyValue: String = "RO 只读（禁止改文件）"
    override val roleReadWriteValue: String = "RW 读写（允许编辑执行）"
    override val roleCliPolicyLabel: String = "CLI 策略"
    override val roleToolsLabel: String = "允许工具"
    override val roleToolsPlaceholder: String = "留空默认全部，或填 read, grep, find, ls"
    override val roleNoToolsLabel: String = "禁用工具"
    override val roleNoToolsTrue: String = "true（纯文本对话）"
    override val roleMcpLabel: String = "MCP 开关"
    override val roleMcpEnabled: String = "true（启用）"
    override val roleMcpDisabled: String = "false（禁用）"
    override fun rolePromptLinesSuffix(lines: Int): String = " [${lines}行 · Ctrl+E]"
    override val rolePromptPlaceholder: String = "写清角色职责、边界与返回状态词..."
    override val rolePromptEmptyPreview: String = "（未设置，按 Ctrl+E 多行编辑）"
    override val roleSaveScopeLabel: String = "保存位置"
    override val roleScopeInline: String = "仅当前蓝图 (Inline)"
    override val roleScopeGlobal: String = "全局角色库 (~/.pik/agent/agents)"
    override val roleScopeProject: String = "项目角色库 (.pik/agents)"
    override val roleProjectUntrusted: String = "（未信任）"
    override val roleEditorHintNarrow: String = "↑↓切项 · ←→改 · Ctrl+E Prompt · Ctrl+S存 · Esc"
    override val roleEditorHintWide: String = "↑↓/Tab 切项 · ←→ 改选项 · Ctrl+E 多行Prompt · Ctrl+S 保存 · Esc 取消"

    // LoopNodeEditorModal
    override val nodeErrEmptyVerdict: String = "请输入状态词（如 REVISE / BLOCKED）"
    override val nodeErrInvalidId: String = "节点 ID 无效：仅允许字母、数字、. _ -"
    override val nodeErrMaxIterPositive: String = "最大轮次必须为正整数"
    override val nodeErrBranchNeedsCase: String = "Branch 至少需要一个 case 或 otherwise 兜底"
    override val nodeStepRoleLabel: String = "绑定角色"
    override val nodeStepPromptLabel: String = "Prompt 模板"
    override val nodeStepPromptPlaceholder: String = "这一步要做什么、产出什么（可选）..."
    override fun nodeStepPromptLines(lines: Int): String = " [${lines}行·Ctrl+E]"
    override val nodeStepSessionLabel: String = "会话策略"
    override val nodeStepSessionReuse: String = "ReuseRole（复用会话）"
    override val nodeStepSessionFresh: String = "Fresh（每轮新会话）"
    override val nodeStepVerifierCmdLabel: String = "验收命令"
    override val nodeStepVerifierCmdPlaceholder: String = "可选，如 npm test / ./gradlew test"
    override val nodeStepVerifierVerdictsLabel: String = "触发验收值"
    override val nodeStepVerifierVerdictsPlaceholder: String = "留空每次都验，或填 DONE, APPROVED"
    override val nodeStepReadSlotsLabel: String = "读取黑板"
    override val nodeStepReadSlotsPlaceholder: String = "黑板键名（逗号分隔），如 plan_notes"
    override val nodeStepWriteSlotLabel: String = "写入黑板"
    override val nodeStepWriteSlotPlaceholder: String = "可选键名，如 plan_notes"
    override val nodeStepConsumeMbLabel: String = "读取邮箱"
    override val nodeStepPublishMbLabel: String = "发送邮箱"
    override val nodeStepChannelPlaceholder: String = "可选频道名"
    override val nodeStepApprovalLabel: String = "人工审批"
    override val nodeStepApprovalTrue: String = "true（执行前暂停确认）"
    override val nodeStepOnErrorLabel: String = "错误策略"
    override val nodeRepeatMaxIterLabel: String = "最大轮次"
    override val nodeRepeatStopKindLabel: String = "终止条件"
    override val nodeRepeatTargetVerdict: String = "目标 Verdict"
    override val nodeRepeatTargetVerdicts: String = "目标 Verdicts"
    override val nodeRepeatCheckCommand: String = "检测命令"
    override val nodeRepeatNoArgs: String = "（无需参数）"
    override val nodeRepeatSourceStep: String = "来源步骤"
    override val nodeRepeatExpectedValue: String = "期望值"
    override val nodeRepeatOptional: String = "（可选）"
    override val nodeRepeatSourceStepPlaceholder: String = "留空看最近一步，或填 step-reviewer"
    override val nodeRepeatTriggerKindLabel: String = "触发方式"
    override val nodeRepeatTriggerArgLabel: String = "触发参数"
    override val nodeRepeatTriggerMsHint: String = "毫秒数，如 3000"
    override val nodeRepeatTriggerMailHint: String = "邮箱频道名，如 review_queue"
    override val nodeRepeatCloseMbLabel: String = "退出关邮箱"
    override val nodeRepeatCloseMbPlaceholder: String = "逗号分隔频道名"
    override val nodeSeqStopVerdictsLabel: String = "提前终止"
    override val nodeSeqStopVerdictsPlaceholder: String = "可选，如 DONE, APPROVED"
    override val nodeParallelJoinLabel: String = "汇合策略"
    override val nodeParallelWsPolicyLabel: String = "工作区隔离"
    override fun nodeParallelTrackLabel(trackId: String): String = "轨道 $trackId"
    override val nodeBranchSelectorLabel: String = "路由方式"
    override val nodeBranchSelectorArgLabel: String = "路由参数"
    override val nodeBranchSelectorBbHint: String = "黑板键名"
    override val nodeBranchSelectorStepHint: String = "可选 stepId（留空取上一步）"
    override val nodeBranchDeleteHint: String = "[D 删除]"
    override val nodeBranchAddKeyLabel: String = "+ 新增 Case"
    override val nodeBranchAddKeyPlaceholder: String = "如 REVISE (Enter 添加)"
    override val nodeBranchAddRoleLabel: String = "+ Case 角色"
    override val nodeBranchEnterToAdd: String = " (Enter 添加)"
    override val nodeBranchOtherwiseLabel: String = "otherwise 兜底"
    override fun nodeBranchOtherwiseEnabled(target: String): String = "启用 → $target"
    override val nodeBranchOtherwiseDisabled: String = "关闭（Space 切换）"
    override val nodeEditorHintBranch: String = "↑↓切项 · ←→改 · Enter加Case · D删 · Ctrl+S存 · Esc"
    override val nodeEditorHintStep: String = "↑↓切项 · ←→改 · Ctrl+E Prompt · Ctrl+S存 · Esc"
    override val nodeEditorHintDefault: String = "↑↓切项 · ←→改 · Ctrl+S存 · Esc"
    override val nodeWsShared: String = "SharedCwd（共享工作区）"
    override val nodeWsReadOnly: String = "ReadOnlyCwd（只读）"
    override val nodeWsWorktree: String = "GitWorktree（独立分支）"

    // LoopTuiComponents & LoopTuiController
    override val loopStatusRunning: String = "● 运行中"
    override val loopStatusPaused: String = "‖ 已暂停"
    override val loopStatusDone: String = "✓ 已完成"
    override val loopStatusFail: String = "✗ 失败"
    override val loopOverviewTab: String = "0:总览"
    override fun loopStepsCount(count: Int): String = "$count 步"
    override fun loopOverviewHeading(planName: String, runId: String): String = "Loop 总览 — $planName ($runId)"
    override fun loopOverviewGoal(goal: String): String = "目标：$goal"
    override fun loopOverviewMeta(status: String, steps: Int, tokens: Long, reason: String?): String =
        "状态：$status | 步数：$steps | Tokens：$tokens" + (reason?.let { " | $it" }.orEmpty())
    override val loopOverviewTracks: String = "轨道"
    override fun loopOverviewBlackboard(count: Int): String = "黑板 ($count)"
    override fun loopOverviewTimeline(count: Int): String = "近期时间线 ($count)"
    override fun loopOverviewDebugHeader(state: String, count: Int): String =
        "会话调试 ($state · 已记录 $count 步 · /loop debug)"
    override val loopOverviewWaitingDebug: String = "等待下一步 Loop 会话启动..."
    override fun loopOverviewLatestDump(path: String): String = "最新快照：$path"
    override val loopTrackWaitingOutput: String = "  等待模型输出..."
    override fun loopTrackNoSteps(trackId: String): String = "轨道 '$trackId' 暂无执行记录。"
    override val loopSlashHelp: String = """
        Loop 模式命令：
          /loop                             打开 Loop Studio（AI 起草与蓝图编排）
          /loop draft <需求描述>             一句话 AI 起草角色与蓝图
          /loop studio [模板|plan.json]      载入模板或 JSON 打开 Loop Studio
          /loop roles                       查看可用角色卡（.pik/agents 与 ~/.pik/agent/agents）
          /loop self <目标>                 启动单角色自循环（每轮新会话）
          /loop ring [目标]                 启动多角色接力环（规划 -> 编码 -> 审查）
          /loop phased <目标>               启动嵌套分阶段循环（开发* -> 测试*）
          /loop parallel <目标>             启动双轨并行循环（编码* || 审查* + 邮箱）
          /loop parallel-worktree <目标>    启动 Git Worktree 隔离双轨并行
          /loop fork-join <目标>            启动并行探索后汇总裁决
          /loop run <模板|file.json> [目标]
          /loop resume <runId>              从账本恢复历史 Loop 运行
          /loop status                      查看运行状态、轨道与黑板
          /loop list                        列出内置模板与历史记录
          /loop pause | continue | step     暂停、恢复或单步执行
          /loop steer <文本> | note <文本>  实时引导当前步，或给下一步留言
          /loop focus <0|overview|1..9|id>  切换轨道视口（快捷键：Alt+0..9, Alt+P）
          /loop debug [on|off|list|latest|N|id]  开关或查看会话调试快照
          /loop stop | clear                停止当前循环或清除已结束横幅
    """.trimIndent()
    override fun loopRolesHeader(count: Int): String = "可用 Loop 角色 ($count)："
    override val loopToastResumed: String = "Loop 已继续"
    override val loopToastPaused: String = "Loop 已暂停"
    override val loopToastPausedShortcut: String = "Loop 已暂停（Alt+P 或 /loop continue 继续）"
    override val loopToastPausedEsc: String = "Loop 已暂停 · 再按 Esc 停止，Alt+P 继续"
    override fun loopToastStopping(runId: String): String = "正在停止 Loop $runId..."
    override fun loopToastStopped(runId: String): String = "已停止 Loop $runId"
    override val loopNoActiveRun: String = "当前没有运行中的 Loop。"
    override val loopNoPersistedRuns: String = "没有可恢复的历史 Loop 记录。"
    override fun loopToastSingleStep(target: String): String = "已放行单步执行：$target"
    override val loopAllTracks: String = "全部轨道"
    override val loopActiveTrack: String = "当前轨道"
    override fun loopToastSteered(target: String, preview: String): String = "已引导 $target：$preview"
    override fun loopToastQueuedNote(target: String, preview: String): String = "已留言给 $target：$preview"

    // Loop Presets & Built-in Role/Step Examples
    override fun loopPresetName(id: String, fallback: String): String =
        matchLoopPresetName(id) ?: matchLoopPresetName(id.lowercase()) ?: fallback

    private fun matchLoopPresetName(key: String): String? = when (key) {
        "self" -> "单角色自循环 (Ralph)"
        "ring" -> "多角色接力环 (规划 → 编码 → 审查)"
        "phased" -> "分阶段循环 (开发* → 验收*)*"
        "parallel" -> "双轨并行 (编码* ∥ 巡检*)"
        "fork-join" -> "分叉探索汇合 (A ∥ B → 裁决)"
        else -> null
    }

    override fun loopPresetDesc(id: String, fallback: String): String =
        matchLoopPresetDesc(id) ?: matchLoopPresetDesc(id.lowercase()) ?: fallback

    private fun matchLoopPresetDesc(key: String): String? = when (key) {
        "self" -> "单角色每轮开新会话推进，直到返回 DONE"
        "ring" -> "规划、编码、审查依次接力，未过打回重改"
        "phased" -> "先完成开发自循环再集中验收，未过进入下一轮"
        "parallel" -> "编码推进同时只读巡检，通过邮箱异步反馈"
        "fork-join" -> "两路并行调研写黑板，最后由裁判综合收口"
        else -> null
    }

    override val loopRolePlannerDesc: String = "拆解步骤与验收标准"
    override val loopRolePlannerPrompt: String = "只读分析项目现状与目标，列出分步实现计划和验收标准。"
    override val loopRoleCoderDesc: String = "编写代码并自测验证"
    override val loopRoleCoderPrompt: String = "按计划或返工意见最小化修改代码，运行测试验证并记录结果。"
    override val loopRoleReviewerDesc: String = "审查改动并决定放行"
    override val loopRoleReviewerPrompt: String = "只读检查改动与测试结果。达标返回 APPROVED，需修改返回 REVISE 并附问题清单。"
    override val loopRoleAuditorDesc: String = "后台巡检风险与回归"
    override val loopRoleAuditorPrompt: String = "只读巡检最新改动中的安全隐患、边界缺陷与回归风险，发现问题发到邮箱。"
    override val loopRoleWorkerDesc: String = "单人持续推进至完成"
    override val loopRoleWorkerPrompt: String = "小步推进目标并验证每轮结果，全部完成且验证通过后返回 DONE。"
    override val loopRoleExplorerADesc: String = "探索稳健方案 (A)"
    override val loopRoleExplorerAPrompt: String = "只读调研稳健、低改动量的可行方案，将依据与结论写入黑板。"
    override val loopRoleExplorerBDesc: String = "探索替代方案 (B)"
    override val loopRoleExplorerBPrompt: String = "只读调研替代架构或更优方案，说明利弊与依据并写入黑板。"
    override val loopRoleJudgeDesc: String = "综合方案并落地收敛"
    override val loopRoleJudgePrompt: String = "对比黑板上的候选方案，选出最优路径并完成最终实现或给出结论。"
    override fun loopRoleCustomDesc(roleId: String): String = "负责「$roleId」阶段任务"

    override val loopPresetSelfPlanName: String = "单角色自循环"
    override val loopPresetSelfPlanDesc: String = "单角色每轮开新会话持续推进，直到返回 DONE"
    override val loopPresetSelfStepPrompt: String = "推进当前目标并自测；全部完成后返回 DONE。"
    override fun loopPresetRingPlanName(roles: List<String>): String =
        "多角色接力环 (${roles.joinToString(" → ")})"
    override val loopPresetRingPlanDesc: String = "多角色按序接力，审校通过后结束"
    override val loopPresetRingPlannerStepPrompt: String = "分析目标并拆解实施步骤与验收标准，写明交接要点。"
    override val loopPresetRingCoderStepPrompt: String = "按规划或审校反馈修改代码并自测，汇总本轮改动。"
    override val loopPresetRingReviewerStepPrompt: String = "只读审查改动与测试结果；通过返回 APPROVED，需修改返回 REVISE 并附原因。"
    override fun loopPresetRingStageStepPrompt(roleId: String): String = "完成「$roleId」阶段任务，并向下一角色交接关键结果。"
    override fun loopPresetPhasedPlanName(devRoleId: String, qaRoleId: String): String =
        "分阶段循环 ($devRoleId* → $qaRoleId*)*"
    override val loopPresetPhasedPlanDesc: String = "开发与验收分阶段自循环，验收通过后结束"
    override val loopPresetPhasedDevStepPrompt: String = "实现并打磨改动；自测通过后返回 READY_FOR_QA 移交验收。"
    override val loopPresetPhasedQaStepPrompt: String = "只读验收当前实现；达标返回 APPROVED，不达标返回 REJECT 并说明原因。"
    override fun loopPresetParallelPlanName(writerRoleId: String, auditorRoleId: String): String =
        "双轨并行 ($writerRoleId* ∥ $auditorRoleId*)"
    override val loopPresetParallelPlanDesc: String = "编码轨与只读巡检轨并发协作，通过邮箱同步消息"
    override val loopPresetParallelWriterStepPrompt: String = "推进实现并把本轮改动摘要发到 review_queue；全部完成后返回 DONE。"
    override val loopPresetParallelAuditorStepPrompt: String = "只读检查 review_queue 中的最新改动，把需修复问题发回 fix_queue。"
    override val loopPresetForkJoinPlanName: String = "分叉探索汇合"
    override val loopPresetForkJoinPlanDesc: String = "两路只读并行探索写入黑板，再由裁判综合定案"
    override val loopPresetForkJoinExploreAStepPrompt: String = "调研稳健实现方案 A 并写入黑板 findings_a，完成后返回 DONE。"
    override val loopPresetForkJoinExploreBStepPrompt: String = "调研替代实现方案 B 并写入黑板 findings_b，完成后返回 DONE。"
    override val loopPresetForkJoinJudgeStepPrompt: String = "对比黑板 findings_a 与 findings_b，择优落地或给出最终方案，完成后返回 DONE。"

    override fun loopDefaultReadOnlyStepPrompt(roleId: String): String =
        "作为 @$roleId 只读检查当前状态；达标返回 APPROVED，需修改返回 REVISE 并附原因。"
    override fun loopDefaultWriterStepPrompt(roleId: String): String =
        "作为 @$roleId 推进本步任务并自测，写明交接摘要。"
    override val loopDefaultBranchFixPrompt: String = "按评审或校验反馈修复问题并提交更新。"
    override val loopDefaultBranchOtherwisePrompt: String = "未命中任何条件分支时的默认兜底步骤。"
    override fun loopDefaultBranchCasePrompt(verdict: String, roleId: String): String =
        "当上一步返回 '$verdict' 时，交由 @$roleId 处理。"
    override val nodeStepIdPlaceholder: String = "step-coder"
    override val nodeRepeatIdPlaceholder: String = "main-loop"
    override val nodeSeqIdPlaceholder: String = "round-seq"
    override val nodeParallelIdPlaceholder: String = "dual-lanes"
    override val nodeBranchIdPlaceholder: String = "review-route"

    // --- CLI Help ---
    private val cliHelpBody: String = """
        ) - 编码 Agent 命令行工具

        用法：
          pik [选项] [@文件 ...] [提示词 ...]
          pik auth <login|logout|check|status|print-api-key|print-bearer-token|help>
          pik mcp <add|remove|list|login|logout|help>
          pik cli <status|models|login|help>
          pik loop <run|self|ring|phased|parallel|fork-join|resume|status|list|validate|help>

        认证命令：
          pik auth login [服务商]          通过 OAuth 或 API Key 登录（openai/gpt, codex, google/gemini, vertex, zai/glm, zhipu）
          pik auth logout [服务商]         删除 ~/.pik/agent/auth.json 中的凭据
          pik auth status                  查看各服务商登录状态
          pik auth check [--json]          检查认证状态（退出码 0/1/2）

        MCP 命令：
          pik mcp add <名称> ...           添加 HTTP 或 stdio MCP 服务到 mcp.json
          pik mcp remove <名称> [-l]       从 mcp.json 移除 MCP 服务
          pik mcp list [--json]            连接并列出 MCP 服务与工具
          pik mcp login/logout <名称>      管理 HTTP MCP 服务的 OAuth 凭据

        本地 CLI 后端命令：
          pik cli status [--json]          检测本机 codex、claude、agy 及自定义 ACP CLI
          pik cli models [名称]            发现本地 CLI 暴露的模型
          pik cli login <名称>             调用官方 CLI 登录（codex / claude / agy）

        常用选项：
          -p, --print                     非交互打印模式
              --mode <tui|text|json|rpc>  输出/交互模式（交互终端默认 tui，带提示词默认 text）
              --fullscreen                全屏备用缓冲区模式（默认，可在 /settings 或 Ctrl+K 切换）
              --demo                      使用离线模拟流式模型体验（无需 API Key）
              --lang <auto|en|zh>         界面语言（auto、en、zh；别名 --language）
              --provider <名称>           服务商名称或别名（openai/gpt, codex, google/gemini, zai/glm, anthropic, codex-cli 等）
          -m, --model <id>                模型 ID 或 provider/modelId
              --cli <名称>                直接指定本地 CLI 后端（codex、claude、agy 或自定义 ACP）
              --cli-permission <策略>     CLI 权限策略：ask | accept-edits | auto | plan | yolo（默认 yolo）
              --cli-protocol <协议>       CLI 通信协议：auto | primary | fallback | acp | stream-json | exec
              --keep-api-env              订阅制 CLI 模式下保留环境中的 API Key
              --cli-debug-log <路径>      将 CLI 原始双向 JSONL 帧写入调试日志
              --base-url <url>            覆盖接口 Base URL
              --api-key <key>             覆盖 API Key（默认读 ~/.pik/agent/auth.json 或环境变量）
              --thinking <深度>           off | minimal | low | medium | high | xhigh | max
              --system-prompt <文本>      替换默认系统提示词
              --append-system-prompt <t>  追加系统提示词（可重复）
          -t, --tools <列表>              逗号分隔内置工具（read,bash,powershell,edit,write,grep,find,ls）
          -r, --resume [关键词|路径]       恢复匹配的历史会话
              --fork <entryId>            从指定节点分叉会话
              --export <file.html>        导出会话记录为独立 HTML
              --models <路径>             从自定义 models.json 加载模型
              --agent-dir <目录>          覆盖配置目录（默认 ${'$'}PIK_CODING_AGENT_DIR 或 ~/.pik/agent）
              --theme <名称>              界面主题（dark、light、minimal 或自定义 JSON）
          -nt, --no-tools                 禁用所有内置工具
              --no-mcp                    禁用 MCP 服务加载
              --trust-project             本次运行信任项目内 .pik 配置
              --no-trust-project          本次运行禁止加载项目内 .pik 配置
              --session <路径>            打开或创建指定 JSONL 会话文件
              --no-session                仅内存运行，不落盘会话文件
          -c, --continue                  继续当前目录最近一次会话
              --session-dir <目录>        覆盖会话存放目录
          -n, --name <名称>               设置会话显示名称
          -ns, --no-skills                禁用技能发现
          -np, --no-prompt-templates      禁用提示词模板发现
          -nc, --no-context-files         禁用 AGENTS.md / CLAUDE.md 自动加载
              --list-models               列出内置模型与认证状态
              --loop <模板|plan.json>     直接以 Loop 模式启动指定模板或蓝图
              --resume-loop <runId>       按 ID 恢复已持久化的 Loop 运行
          -v, --version                   显示版本号
          -h, --help                      显示帮助信息
    """.trimIndent()

    private val cliHelpDefault: String = "pik ($PIK_VERSION$cliHelpBody"

    override fun cliHelp(version: String): String =
        if (version == PIK_VERSION) cliHelpDefault else "pik ($version$cliHelpBody"

    override val cliBackendHelp: String = """
        pik cli - 管理本地订阅制 CLI 后端（codex、claude、agy、自定义 ACP）

        用法：
          pik cli <子命令> [选项]

        子命令：
          status [--json] [--cached]  检测本地 CLI 安装、版本、协议与登录状态
          models [名称] [--refresh]   列出 CLI 后端动态发现的模型（codex | claude | agy）
          login <名称>                调用官方 CLI 登录（codex login / claude auth login / agy login）
          help                        显示帮助信息
    """.trimIndent()

    override val cliAuthHelp: String = """
        pik auth - 管理服务商认证（GPT / OpenAI、Codex、Gemini、Vertex AI、Z.AI / GLM）

        用法：
          pik auth <子命令> [选项]

        子命令：
          login [服务商] [--api-key] [--no-browser]
              登录服务商并将凭据保存到 ~/.pik/agent/auth.json。
              支持的服务商与别名：
                openai (gpt, chatgpt)        OpenAI ChatGPT OAuth 或 API Key
                openai-codex (codex)         OpenAI Codex OAuth（浏览器或设备码）
                google (gemini)              Google Gemini API Key
                google-ai-ultra (ai-ultra)   Google AI Ultra 订阅 OAuth
                google-vertex (vertex)       Google Vertex AI（API Key、gcloud ADC 或服务账号 JSON）
                zai (glm, z-ai)              Z.AI 国际 GLM API Key (api.z.ai)
                zai-coding-cn (glm-cn, zhipu, bigmodel)  智谱国内 GLM API Key (open.bigmodel.cn)
                anthropic, deepseek, groq, openrouter, xai
                codex-cli, claude-cli, agy-cli           本地订阅制 CLI（委托官方登录）

          logout [服务商]
              删除 ~/.pik/agent/auth.json 中已保存的服务商凭据。

          check [--provider <名称>] [--model <规格>] [--json] [--credentials] [--no-refresh]
              检查认证状态。退出码：0=就绪，1=未就绪，2=参数错误。

          print-api-key [--provider <名称>] [--model <规格>]
              输出解析后的 API Key 或 OAuth 访问令牌。

          print-bearer-token [--provider <名称>] [--model <规格>] [--min-expiry <时长>]
              输出 Bearer 令牌；若 OAuth 令牌将在 <时长> 内过期则自动刷新（如 5m、30s）。

          status
              列出所有已注册服务商的认证摘要。

          help
              显示帮助信息。
    """.trimIndent()

    override val cliMcpHelp: String = """
        pik mcp - 管理 MCP (Model Context Protocol) 服务

        用法：
          pik mcp add <名称> [-l|--local] --url <url> [--header K=V] [--exposure <模式>] [--description <说明>]
          pik mcp add <名称> [-l|--local] [--env K=V] [--cwd <目录>] [--exposure <模式>] -- <命令> [参数...]
          pik mcp remove <名称> [-l|--local]
          pik mcp list [--json] [--no-connect]
          pik mcp login <名称>
          pik mcp logout <名称>
    """.trimIndent()

    override val cliLoopHelp: String = """
        pik loop - 多会话、多角色自主循环编排

        用法：
          pik loop run <模板|plan.json> [目标...] [选项]
          pik loop self [目标...] [选项]
          pik loop ring [目标...] [选项]
          pik loop phased [目标...] [选项]
          pik loop parallel [目标...] [选项]
          pik loop fork-join [目标...] [选项]
          pik loop resume <runId> [--mode text|json] [--trust-project]
          pik loop status <runId> [--json]
          pik loop list [--json]
          pik loop validate <模板|plan.json> [--print-plan] [--json] [--trust-project]

        预设模板：
          self                        单角色自循环（每轮新会话）
          ring[:a,b,c]                多角色接力环（审查打回返工）
          phased[:dev,qa]             嵌套分阶段自循环（(dev* -> qa*)*）
          parallel[:coder,auditor]    双轨并行循环（支持邮箱唤醒）
          parallel-worktree[:a,b]     双轨并行 + Git Worktree 隔离
          fork-join                   并行探索后汇总裁决

        选项：
          -m, --model <规格>          覆盖默认模型（provider/modelId）
              --max-iterations <n>    覆盖最大轮次
              --verifier <命令>       DONE/APPROVED 验收命令
              --mode <text|json>      输出格式（json 输出 NDJSON 事件流）
              --json                  JSON 输出快捷参数
              --print-plan            输出规范化 LoopPlan JSON 后退出
              --run-id <id>           指定运行 ID
              --debug-sessions        保存每步会话调试快照到 <runDir>/debug/
              --trust-project         允许项目内 .pik/loops/*.json 与验收命令
    """.trimIndent()

    override fun cliProjectConfigDetected(cwd: String, fileList: String): String =
        "项目 '$cwd' 包含项目级配置文件：$fileList"

    override fun cliProjectTrustPrompt(fileList: String): String =
        "是否信任此项目并加载 $fileList？[y/N/a(始终信任)]: "

    override fun cliUntrustedMcpWarning(cwd: String): String =
        "提示：已跳过未信任的项目配置 $cwd/.pik/mcp.json（加 --trust-project 可加载）。"

    override fun cliExportedSession(sessionId: String, outPath: String): String =
        "已导出会话 $sessionId 到 $outPath"
}
