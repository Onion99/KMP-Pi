package dev.pik.coding

import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.coding.cli.extractSubcommandDispatch
import dev.pik.coding.cli.formatAuthHelp
import dev.pik.coding.cli.formatCliBackendHelp
import dev.pik.coding.cli.formatCliHelp
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.i18n.EnStrings
import dev.pik.coding.i18n.JsonLanguageScanResult
import dev.pik.coding.i18n.LANGUAGE_AUTO
import dev.pik.coding.i18n.PIK_LANG_ENV
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.i18n.ZhStrings
import dev.pik.coding.i18n.isValidLanguageInput
import dev.pik.coding.i18n.normalizeLanguageSetting
import dev.pik.coding.i18n.parseLocaleTagOrNull
import dev.pik.coding.i18n.resolveEarlyLanguageSetting
import dev.pik.coding.i18n.resolveLocaleFromSetting
import dev.pik.coding.i18n.scanTopLevelJsonLanguage
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopStudioDraft
import dev.pik.coding.loop.formatLoopCliHelp
import dev.pik.coding.mcp.formatMcpCliHelp
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.uiRenderVersion
import dev.pik.coding.modes.interactive.loop.LoopRoleEditorModal
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.CoalescedSettingsPersister
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PikI18nTest {

    private val testModel = Model(
        id = "claude-sonnet-4-5",
        name = "Claude Sonnet 4.5",
        api = KnownApi.ANTHROPIC_MESSAGES,
        provider = "anthropic",
        baseUrl = "https://api.anthropic.com",
        reasoning = true,
        contextWindow = 200_000,
        maxTokens = 8192,
    )

    @Test
    fun languageNormalizationParsingAndAutoResolutionWorkAcrossLocales() {
        assertEquals(LANGUAGE_AUTO, normalizeLanguageSetting(null))
        assertEquals(LANGUAGE_AUTO, normalizeLanguageSetting(""))
        assertEquals(LANGUAGE_AUTO, normalizeLanguageSetting("system"))
        assertEquals(LANGUAGE_AUTO, normalizeLanguageSetting("跟随系统"))
        assertEquals(LANGUAGE_AUTO, normalizeLanguageSetting("unknown-xx"))
        assertEquals("en", normalizeLanguageSetting("EN-US"))
        assertEquals("en", normalizeLanguageSetting("english"))
        assertEquals("zh", normalizeLanguageSetting("zh_CN"))
        assertEquals("zh", normalizeLanguageSetting("zh-Hans"))
        assertEquals("zh", normalizeLanguageSetting("中文"))

        assertEquals(PikLocale.ZH, parseLocaleTagOrNull("zh_CN.UTF-8"))
        assertEquals(PikLocale.ZH, parseLocaleTagOrNull("zh-Hans-CN"))
        assertEquals(PikLocale.EN, parseLocaleTagOrNull("en_US.UTF-8"))
        assertNull(parseLocaleTagOrNull("C"))
        assertNull(parseLocaleTagOrNull("POSIX"))

        // Explicit setting overrides env & OS locale
        assertEquals(
            PikLocale.EN,
            resolveLocaleFromSetting("en", envLookup = { "zh_CN.UTF-8" }, systemLocaleProvider = { "zh-CN" }),
        )
        assertEquals(
            PikLocale.ZH,
            resolveLocaleFromSetting("zh", envLookup = { "en_US.UTF-8" }, systemLocaleProvider = { "en-US" }),
        )

        // Auto resolves PIK_LANG -> POSIX env -> OS locale -> EN fallback
        assertEquals(
            PikLocale.ZH,
            resolveLocaleFromSetting(
                LANGUAGE_AUTO,
                envLookup = { if (it == PIK_LANG_ENV) "zh" else "en_US.UTF-8" },
                systemLocaleProvider = { "en-US" },
            ),
        )
        assertEquals(
            PikLocale.ZH,
            resolveLocaleFromSetting(
                LANGUAGE_AUTO,
                envLookup = { if (it == "LANG") "zh_CN.UTF-8" else null },
                systemLocaleProvider = { "en-US" },
            ),
        )
        assertEquals(
            PikLocale.ZH,
            resolveLocaleFromSetting(
                LANGUAGE_AUTO,
                envLookup = { null },
                systemLocaleProvider = { "zh-CN" },
            ),
        )
        assertEquals(
            PikLocale.EN,
            resolveLocaleFromSetting(
                LANGUAGE_AUTO,
                envLookup = { null },
                systemLocaleProvider = { "en-US" },
            ),
        )
        assertEquals(
            PikLocale.EN,
            resolveLocaleFromSetting(
                LANGUAGE_AUTO,
                envLookup = { null },
                systemLocaleProvider = { null },
            ),
        )
    }

    @Test
    fun settingsManagerPersistsSanitizesAndIsolatesEphemeralLanguage() {
        val fs = InMemoryFileSystem("/work")
        fs.mkdirs("/agent")
        fs.writeText("/agent/settings.json", """{"customKeep":true}""")

        val sm = SettingsManager.load("/work", "/agent", fs, includeProjectSettings = false)
        assertEquals(LANGUAGE_AUTO, sm.getLanguage())

        sm.setLanguage("zh-CN")
        assertEquals("zh", sm.getLanguage())
        sm.saveGlobal()

        val rawSaved = fs.readText("/agent/settings.json")
        assertTrue("\"language\":\"zh\"" in rawSaved, "Expected persisted language in settings.json:\n$rawSaved")
        assertTrue("\"customKeep\":true" in rawSaved, "Unknown keys must be preserved")

        val reloaded = SettingsManager.load("/work", "/agent", fs, includeProjectSettings = false)
        assertEquals("zh", reloaded.getLanguage())

        // Ephemeral override (--lang) must not overwrite persisted globalSettings
        reloaded.setEphemeralLanguage("en")
        assertEquals("en", reloaded.getLanguage())
        reloaded.saveGlobal()
        assertEquals("zh", SettingsManager.load("/work", "/agent", fs, includeProjectSettings = false).getLanguage())

        // Invalid values sanitize gracefully
        reloaded.setLanguage("klingon")
        assertEquals(LANGUAGE_AUTO, reloaded.getLanguage())
    }

    @Test
    fun cliArgsAndHelpRespectLanguageSetting() {
        val parsed = parseCliArgs(listOf("--lang", "zh", "--help"))
        assertEquals("zh", parsed.language)
        assertTrue(parsed.help)
        assertTrue(parsed.errors.isEmpty())

        val parsedLong = parseCliArgs(listOf("--language", "en"))
        assertEquals("en", parsedLong.language)

        PikI18n.withLocale(PikLocale.EN) {
            assertTrue("--lang <auto|en|zh>" in formatCliHelp())
            assertTrue("Manage provider authentication" in formatAuthHelp())
            assertTrue("Manage local subscription CLI backends" in formatCliBackendHelp())
            assertTrue("Manage Model Context Protocol" in formatMcpCliHelp())
            assertTrue("autonomous loop orchestration" in formatLoopCliHelp())
        }
        PikI18n.withLocale(PikLocale.ZH) {
            assertTrue("界面语言" in formatCliHelp())
            assertTrue("管理服务商认证" in formatAuthHelp())
            assertTrue("管理本地订阅制 CLI 后端" in formatCliBackendHelp())
            assertTrue("管理 MCP" in formatMcpCliHelp())
            assertTrue("自主循环编排" in formatLoopCliHelp())
        }
    }

    @Test
    fun settingsModalLiveSwitchesLanguagePersistsAndUpdatesEntireTui() = runTest {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/work")
            val sm = SettingsManager.load("/work", "/agent", fs, includeProjectSettings = false)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/work",
                    agentDir = "/agent",
                    model = testModel,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/work", fs),
                    settingsManager = sm,
                    fs = fs,
                    streamFn = { _, _, _ -> error("unexpected") },
                ),
            )
            val vt = VirtualTerminal(columns = 120, rows = 28, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    language = "en",
                    systemLocaleProvider = { "en-US" },
                ),
                parentScope = this,
            )
            val job = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            advanceUntilIdle()

            // Initial English UI
            var screen = vt.plainScreenText()
            assertTrue("Inspector" in screen, "Expected English Inspector:\n$screen")
            assertTrue("Ask Pi anything" in screen, "Expected English placeholder:\n$screen")

            // Open /settings -> Language is at index 2 (after Theme and TUI mode) and all 13 items fit on screen
            mode.editor.setText("/settings")
            vt.sendInput("\r")
            advanceUntilIdle()
            screen = vt.plainScreenText()
            assertTrue("Settings" in screen, "Expected English Settings title:\n$screen")
            assertTrue("Language" in screen, "Expected Language option in Settings:\n$screen")
            assertTrue("Auto (EN)" in screen, "Expected Auto (EN) value:\n$screen")
            assertTrue("Loop session debug" in screen, "Expected last Settings item visible without scrolling:\n$screen")

            // Move down twice to highlight Language (index 2: Theme -> TUI mode -> Language)
            vt.sendInput("\u001B[B")
            vt.sendInput("\u001B[B")
            advanceUntilIdle()

            // Toggle Language right once: auto -> en
            vt.sendInput("\u001B[C") // Right arrow
            advanceUntilIdle()
            assertEquals("en", sm.getLanguage())
            assertTrue("English" in vt.plainScreenText())

            // Toggle Language right again: en -> zh -> ENTIRE Settings modal & TUI switch to Chinese live!
            vt.sendInput("\u001B[C") // Right arrow
            advanceUntilIdle()
            assertEquals("zh", sm.getLanguage())
            assertEquals(PikLocale.ZH, PikI18n.locale)
            screen = vt.plainScreenText()
            assertTrue("设置" in screen, "Settings modal title must live-switch to Chinese:\n$screen")
            assertTrue("语言" in screen, "Language label must live-switch to Chinese:\n$screen")
            assertTrue("简体中文" in screen, "Language value must show 简体中文:\n$screen")
            assertTrue("主题样式" in screen, "Theme label must live-switch to Chinese:\n$screen")
            assertTrue("显示模式" in screen, "TUI mode label must live-switch to Chinese:\n$screen")
            assertTrue("Loop 调试快照" in screen, "Last Settings item must live-switch to Chinese:\n$screen")
            assertTrue("状态栏" in screen, "Background Inspector panel must live-switch to Chinese:\n$screen")

            // Close settings and verify editor placeholder switched live too
            vt.sendInput("\u001B")
            advanceUntilIdle()
            assertTrue("随便问" in vt.plainScreenText(), "Editor placeholder must live-switch to Chinese:\n${vt.plainScreenText()}")

            // Persisted in settings.json!
            val reloaded = SettingsManager.load("/work", "/agent", fs, includeProjectSettings = false)
            assertEquals("zh", reloaded.getLanguage())

            // `/language en` slash command switches back to English live
            mode.editor.setText("/language en")
            vt.sendInput("\r")
            advanceUntilIdle()
            assertEquals("en", sm.getLanguage())
            assertEquals(PikLocale.EN, PikI18n.locale)
            assertTrue("Inspector" in vt.plainScreenText(), "Expected live switch back to English:\n${vt.plainScreenText()}")

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    @Test
    fun loopStudioAndModelSelectorRespectWidthBoundsInBothEnglishAndChinese() {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        try {
            val fs = InMemoryFileSystem("/repo")
            val roles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
            val draft = LoopStudioDraft.defaultStarter(roles, "Verify bilingual studio")
            val studio = LoopStudioModal(draft, "/repo", true, fs)
            val roleEditor = LoopRoleEditorModal(
                initialEntry = roles.first(),
                isNew = false,
                projectTrusted = true,
                onSave = {},
                onCancel = {},
            )
            val modelModal = ModelSelectorModal(
                items = listOf(ModelSelectorItem(testModel, isCurrent = true, isAvailable = true)),
                initialEffort = ThinkingLevel.MEDIUM,
                onApply = { _, _ -> },
                onCancel = {},
            )

            for (loc in listOf(PikLocale.EN, PikLocale.ZH)) {
                PikI18n.setLocale(loc)
                for (theme in listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)) {
                    InteractiveTheme.applyTheme(theme)
                    for (w in listOf(44, 80, 118)) {
                        for (comp in listOf(studio, roleEditor, modelModal)) {
                            val lines = comp.render(w)
                            assertTrue(lines.isNotEmpty())
                            for (ln in lines) {
                                assertTrue(
                                    visibleWidth(ln) <= w,
                                    "Overflow in ${comp::class.simpleName} locale=$loc theme=${theme.name} width=$w (got ${visibleWidth(ln)}): '${stripAnsi(ln)}'",
                                )
                            }
                        }
                    }
                }
            }

            PikI18n.setLocale(PikLocale.EN)
            val enLines = studio.render(118).joinToString("\n") { stripAnsi(it) }
            assertTrue("AI Draft" in enLines, "Expected English AI Draft strip:\n$enLines")
            assertTrue("✓ Valid" in enLines, "Expected English validation badge:\n$enLines")

            PikI18n.setLocale(PikLocale.ZH)
            val zhLines = studio.render(118).joinToString("\n") { stripAnsi(it) }
            assertTrue("一句话起草" in zhLines, "Expected Chinese AI Draft strip:\n$zhLines")
            assertTrue("✓ 校验通过" in zhLines, "Expected Chinese validation badge:\n$zhLines")
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    @Test
    fun fastTopLevelJsonScannerHandlesNestingEscapesDuplicatesAndMalformedFallback() {
        assertEquals(JsonLanguageScanResult.Found("zh"), scanTopLevelJsonLanguage("""{"language":"zh"}"""))
        assertEquals(JsonLanguageScanResult.Found("zh"), scanTopLevelJsonLanguage("\uFEFF  { \"language\" : \"\\u007a\\u0068\" } "))
        assertEquals(JsonLanguageScanResult.Found(null), scanTopLevelJsonLanguage("""{"language":null}"""))
        assertEquals(JsonLanguageScanResult.NotFound, scanTopLevelJsonLanguage("""{"theme":"dark","nested":{"language":"zh"},"arr":[{"language":"en"}]}"""))
        assertEquals(
            JsonLanguageScanResult.Found("en"),
            scanTopLevelJsonLanguage("""{"nested":{"language":"zh","quote":"}\"language\":\"zh\""},"language":"zh","other":[1,2,-3.5e+2,true,false,null],"language":"en"}"""),
        )
        assertEquals(JsonLanguageScanResult.NotFound, scanTopLevelJsonLanguage("   "))
        assertEquals(JsonLanguageScanResult.Malformed, scanTopLevelJsonLanguage("""{"language":123}"""))
        assertEquals(JsonLanguageScanResult.Malformed, scanTopLevelJsonLanguage("""{"language":"zh",}"""))
        assertEquals(JsonLanguageScanResult.Malformed, scanTopLevelJsonLanguage("""{"language":"zh"} trailing"""))
        assertEquals(JsonLanguageScanResult.Malformed, scanTopLevelJsonLanguage("""[1,2,3]"""))
        assertEquals(JsonLanguageScanResult.Malformed, scanTopLevelJsonLanguage("""{"language":"unterminated"""))

        val fs = InMemoryFileSystem("/work")
        fs.writeText("/custom/settings.json", """{"language":"zh"}""")
        fs.writeText("/broken/settings.json", """{ broken""")
        var fallbackCalls = 0
        assertEquals(
            "en",
            resolveEarlyLanguageSetting("en", "/custom", fs) { fallbackCalls++; "zh" },
        )
        assertEquals(0, fallbackCalls, "Explicit --lang must skip disk and fallback")

        assertEquals(
            "zh",
            resolveEarlyLanguageSetting(null, "/custom", fs) { fallbackCalls++; "en" },
        )
        assertEquals(0, fallbackCalls, "Valid settings.json must not invoke fallback")

        assertEquals(
            "fallback-zh",
            resolveEarlyLanguageSetting(null, "/broken", fs) { fallbackCalls++; "fallback-zh" },
        )
        assertEquals(1, fallbackCalls, "Malformed JSON must invoke fallbackLoader")
    }

    @Test
    fun subcommandDispatchExtractsLangAndAgentDirBeforeAndAfterSubcommand() {
        val d1 = extractSubcommandDispatch(listOf("auth", "--lang", "zh", "help"))
        assertEquals("auth", d1.subcommand)
        assertEquals("zh", d1.language)
        assertEquals(listOf("help"), d1.subcommandArgs)
        assertTrue(d1.errors.isEmpty())

        val d2 = extractSubcommandDispatch(listOf("--agent-dir", "/a", "--lang=en", "mcp", "list"))
        assertEquals("mcp", d2.subcommand)
        assertEquals("/a", d2.agentDir)
        assertEquals("en", d2.language)
        assertEquals(listOf("list"), d2.subcommandArgs)

        val d3 = extractSubcommandDispatch(listOf("loop", "run", "--lang", "zh", "--", "--lang", "literal"))
        assertEquals("loop", d3.subcommand)
        assertEquals("zh", d3.language)
        assertEquals(listOf("run", "--", "--lang", "literal"), d3.subcommandArgs)

        val d4 = extractSubcommandDispatch(listOf("auth", "--lang"))
        assertEquals("auth", d4.subcommand)
        assertTrue(d4.errors.isNotEmpty())

        val mainParsed = parseCliArgs(listOf("--lang=zh", "--agent-dir=/cfg", "--help"))
        assertEquals("zh", mainParsed.language)
        assertEquals("/cfg", mainParsed.agentDir)
        assertTrue(mainParsed.help)
        assertTrue(mainParsed.errors.isEmpty())
    }

    @Test
    fun atomicSnapshotUiRenderClockAndZeroAllocLanguageValidation() {
        val prev = PikI18n.state
        val prevTheme = InteractiveTheme.current
        try {
            val themeVerBefore = InteractiveTheme.version
            val uiVerBefore = uiRenderVersion()

            PikI18n.setLocale(PikLocale.ZH)
            val snapZh = PikI18n.state
            assertEquals(PikLocale.ZH, snapZh.locale)
            assertEquals("zh", snapZh.setting)
            assertSame(ZhStrings, snapZh.strings)
            assertEquals(themeVerBefore, InteractiveTheme.version, "Locale switch must NOT mutate InteractiveTheme.version")
            assertTrue(uiRenderVersion() > uiVerBefore, "Locale switch must bump unified uiRenderVersion")

            val uiVerAfterZh = uiRenderVersion()
            PikI18n.setLocale(PikLocale.EN)
            val snapEn = PikI18n.state
            assertEquals(PikLocale.EN, snapEn.locale)
            assertEquals("en", snapEn.setting)
            assertSame(EnStrings, snapEn.strings)
            assertTrue(snapEn.version > snapZh.version)
            assertTrue(uiRenderVersion() > uiVerAfterZh)

            assertTrue(isValidLanguageInput("auto"))
            assertTrue(isValidLanguageInput("zh-CN"))
            assertTrue(isValidLanguageInput("简体中文"))
            assertFalse(isValidLanguageInput("klingon"))
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.restoreState(prev.locale, prev.setting)
        }
    }

    @Test
    fun coalescedSettingsPersisterBatchesBurstsFlushesOnCloseAndReportsErrors() = runTest {
        val baseFs = InMemoryFileSystem("/work")
        baseFs.writeText("/agent/settings.json", """{"customKeep":true,"language":"auto"}""")
        var writeCount = 0
        var failWrites = false
        val spyFs = object : FileSystem by baseFs {
            override fun writePrivateText(path: String, content: String) {
                writeCount++
                if (failWrites) throw IllegalStateException("disk full")
                baseFs.writePrivateText(path, content)
            }
        }
        val sm = SettingsManager.load("/work", "/agent", spyFs, includeProjectSettings = false)
        val errors = mutableListOf<Throwable>()
        val persister = CoalescedSettingsPersister(
            settingsManager = sm,
            scope = this,
            dispatcher = coroutineContext,
            debounceMs = 20L,
            syncMode = false,
            onError = { errors += it },
        )

        // Rapid burst of 5 mutations -> 0 sync writes, coalesces into 1 write after debounce!
        sm.setLanguage("en"); persister.scheduleSave()
        sm.setLanguage("zh"); persister.scheduleSave()
        sm.setTheme("light"); persister.scheduleSave()
        sm.setShowThinking(false); persister.scheduleSave()
        sm.setLanguage("en"); persister.scheduleSave()
        assertEquals(0, writeCount, "scheduleSave must not block caller with synchronous disk write")

        advanceTimeBy(25L)
        advanceUntilIdle()
        assertEquals(1, writeCount, "Rapid 5-mutation burst must coalesce into exactly 1 disk write")
        assertTrue(errors.isEmpty())
        val reloaded = SettingsManager.load("/work", "/agent", baseFs, includeProjectSettings = false)
        assertEquals("en", reloaded.getLanguage())
        assertEquals("light", reloaded.getTheme())
        assertFalse(reloaded.getShowThinking())
        assertTrue("\"customKeep\":true" in baseFs.readText("/agent/settings.json"))

        // Repeated identical mutation skips disk write completely
        sm.setLanguage("en")
        persister.scheduleSave()
        advanceTimeBy(30L)
        advanceUntilIdle()
        assertEquals(1, writeCount, "No-op repeat setting must not trigger disk I/O")

        // Write failure surfaces through onError instead of silent swallow
        failWrites = true
        sm.setLanguage("zh")
        persister.scheduleSave()
        advanceTimeBy(25L)
        advanceUntilIdle()
        assertEquals(1, errors.size, "Persistence failure must invoke onError")
        assertTrue(sm.hasPendingGlobalChanges(), "Failed write must remain dirty")

        // Recover and verify flushAndClose persists immediately before debounce expires
        failWrites = false
        sm.setLanguage("zh")
        persister.scheduleSave()
        persister.flushAndClose()
        assertEquals("zh", SettingsManager.load("/work", "/agent", baseFs, includeProjectSettings = false).getLanguage())
    }
}
