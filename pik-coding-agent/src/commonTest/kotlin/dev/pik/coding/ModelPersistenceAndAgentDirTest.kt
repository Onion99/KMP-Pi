package dev.pik.coding

import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.EnvApiKeyAuthHandler
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.ProviderAuthDefinition
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.currentTimeMillis
import dev.pik.coding.cli.AuthTerminal
import dev.pik.coding.cli.runAuthCli
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.KeybindingsLoader
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PIK_CODING_AGENT_DIR_ENV
import dev.pik.coding.platform.PIK_CODING_AGENT_SESSION_DIR_ENV
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.platform.userHomeDir
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.sdk.createCodingAgentAuthManager
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelPersistenceAndAgentDirTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun modelSelectionViaEnterSlashModelCommandPaletteAndCtrlPAllPersistAcrossRestarts() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/agent/settings.json", """{"customKeep":true}""")

            val m1 = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI && it.id == "gpt-6.2-sol" }
            val m2 = BuiltInModels.all.first { it.provider == KnownProvider.ANTHROPIC && it.id == "claude-opus-5-6" }
            val m3 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.4" }
            val m4 = BuiltInModels.all.first { it.provider == KnownProvider.GOOGLE_AI_ULTRA && it.id == "gemini-helium" }

            val store = InMemoryCredentialStore(
                mapOf(
                    KnownProvider.OPENAI to ApiKeyCredential(key = "sk-openai"),
                    KnownProvider.ANTHROPIC to ApiKeyCredential(key = "sk-anthropic"),
                    KnownProvider.ZAI to ApiKeyCredential(key = "sk-zai"),
                    KnownProvider.GOOGLE_AI_ULTRA to OAuthCredential(
                        access = "ultra-access",
                        refresh = "ultra-refresh",
                        expires = currentTimeMillis() + 3_600_000L,
                    ),
                ),
            )
            val auth = createCodingAgentAuthManager(credentialStore = store)
            val registry = ModelRegistry(
                initialModels = listOf(m1, m2, m3, m4),
                authAvailabilityChecker = auth::isProviderConfiguredSync,
            )

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = m1,
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    noTools = true,
                    enableMcp = false,
                    modelRegistry = registry,
                    authManager = auth,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                    fs = fs,
                ),
            )
            val terminal = VirtualTerminal(columns = 100, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // 1. /model modal + Enter persists defaultProvider, defaultModel, and defaultThinkingLevel
            terminal.sendText("/model\r")
            advanceUntilIdle()
            terminal.sendText("opus-5-6")
            advanceUntilIdle()
            terminal.sendInput("\u001B[C") // MEDIUM -> HIGH
            advanceUntilIdle()
            terminal.sendInput("\r")
            advanceUntilIdle()

            assertEquals(KnownProvider.ANTHROPIC, session.model.provider)
            assertEquals("claude-opus-5-6", session.model.id)
            assertEquals(ThinkingLevel.HIGH, session.thinkingLevel)

            val afterEnter = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals(KnownProvider.ANTHROPIC, afterEnter.getDefaultProvider())
            assertEquals("claude-opus-5-6", afterEnter.getDefaultModel())
            assertEquals(ThinkingLevel.HIGH, afterEnter.getDefaultThinkingLevel())
            assertTrue("customKeep" in fs.readText("/agent/settings.json"))

            // Verify a fresh session startup immediately loads anthropic/claude-opus-5-6 without re-selecting
            val restarted1 = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    noTools = true,
                    enableMcp = false,
                    modelRegistry = ModelRegistry(
                        initialModels = listOf(m1, m2, m3, m4),
                        authAvailabilityChecker = auth::isProviderConfiguredSync,
                    ),
                    authManager = auth,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                    fs = fs,
                ),
            )
            assertEquals(KnownProvider.ANTHROPIC, restarted1.model.provider)
            assertEquals("claude-opus-5-6", restarted1.model.id)
            assertNull(restarted1.modelFallbackMessage)
            restarted1.dispose()

            // 2. /model <spec> persists default model
            terminal.sendText("/model zai/glm-5.4\r")
            advanceUntilIdle()
            val afterSlashArg = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals(KnownProvider.ZAI, afterSlashArg.getDefaultProvider())
            assertEquals("glm-5.4", afterSlashArg.getDefaultModel())

            // 3. Ctrl+K Command Palette model selection persists default model
            terminal.sendInput("\u000B") // Ctrl+K
            advanceUntilIdle()
            terminal.sendText("gemini-helium")
            advanceUntilIdle()
            terminal.sendInput("\r")
            advanceUntilIdle()
            val afterPalette = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals(KnownProvider.GOOGLE_AI_ULTRA, afterPalette.getDefaultProvider())
            assertEquals("gemini-helium", afterPalette.getDefaultModel())

            // 4. Ctrl+P cycleModel persists default model
            terminal.sendInput("\u0010") // Ctrl+P -> wraps from m4 to m1 (openai/gpt-6.2-sol)
            advanceUntilIdle()
            val afterCycle = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals(KnownProvider.OPENAI, afterCycle.getDefaultProvider())
            assertEquals("gpt-6.2-sol", afterCycle.getDefaultModel())

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun customAppModelsSaveKeybindingTriggersOnSaveDefaultInModelSelectorModal() {
        val m1 = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI && it.id == "gpt-6.2-sol" }
        val kb = KeybindingsLoader.parseKeybindingsJson("""{"app.models.save":"ctrl+r"}""")
        var saved: Pair<Model, ThinkingLevel>? = null
        val modal = ModelSelectorModal(
            items = listOf(ModelSelectorItem(m1, isCurrent = true, isAvailable = true)),
            initialEffort = ThinkingLevel.MEDIUM,
            keybindings = kb,
            onApply = { _, _ -> },
            onSaveDefault = { m, e -> saved = m to e },
            onCancel = {},
        )
        modal.handleInput("\u0012") // Ctrl+R
        assertEquals(m1 to ThinkingLevel.MEDIUM, saved)
    }

    @Test
    fun tolerantSettingsDecodePreservesDefaultModelWhenOtherFieldsAreInvalid() {
        val fs = InMemoryFileSystem("/workspace")
        fs.writeText(
            "/agent/settings.json",
            """
            {
              "defaultProvider": "zai",
              "defaultModel": "glm-5.4",
              "defaultThinkingLevel": "turbo-unknown",
              "theme": { "dark": "night" },
              "retry": { "enabled": false, "maxRetries": "not-an-int" },
              "compaction": { "enabled": false, "reserveTokens": "bad" },
              "modelThinkingLevels": { "zai/glm-5.4": "high" }
            }
            """.trimIndent(),
        )

        val mgr = SettingsManager.load("/workspace", "/agent", fs)
        assertEquals("zai", mgr.getDefaultProvider())
        assertEquals("glm-5.4", mgr.getDefaultModel())
        assertEquals(ThinkingLevel.OFF, mgr.getDefaultThinkingLevel())
        assertEquals(false, mgr.getRetrySettings().enabled)
        assertEquals(false, mgr.getCompactionSettings().enabled)
        assertTrue(mgr.loadWarnings.isNotEmpty(), "Invalid settings fields must produce explicit load warnings")
        assertTrue(mgr.loadWarnings.any { "defaultThinkingLevel" in it })
        assertTrue(mgr.loadWarnings.any { "theme" in it })

        // Saving back preserves valid defaultModel & unknown TS Pi keys without losing them
        mgr.setDefaultModel("zai", "glm-5.3")
        mgr.saveGlobal()
        val raw = fs.readText("/agent/settings.json")
        assertTrue("modelThinkingLevels" in raw)
        val reloaded = SettingsManager.load("/workspace", "/agent", fs)
        assertEquals("zai", reloaded.getDefaultProvider())
        assertEquals("glm-5.3", reloaded.getDefaultModel())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun malformedSettingsJsonSurfacesStartupWarningAndSaveFailureWarning() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/agent/settings.json", "{ broken-json")

            val m1 = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI && it.id == "gpt-6.2-sol" }
            val m2 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.4" }
            val auth = createCodingAgentAuthManager(
                credentialStore = InMemoryCredentialStore(
                    mapOf(
                        KnownProvider.OPENAI to ApiKeyCredential(key = "sk-openai"),
                        KnownProvider.ZAI to ApiKeyCredential(key = "sk-zai"),
                    ),
                ),
            )
            val registry = ModelRegistry(
                initialModels = listOf(m1, m2),
                authAvailabilityChecker = auth::isProviderConfiguredSync,
            )

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = m1,
                    noTools = true,
                    enableMcp = false,
                    modelRegistry = registry,
                    authManager = auth,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                    fs = fs,
                ),
            )
            assertTrue(session.settingsLoadWarnings.any { "Failed to parse settings file" in it })

            val terminal = VirtualTerminal(columns = 100, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // Startup must show settings parse warning instead of failing silently
            assertTrue("Failed to parse settings file" in terminal.plainScreenText())

            // Switching model must surface failure to save settings.json rather than showing fake success
            terminal.sendText("/model zai/glm-5.4\r")
            advanceUntilIdle()
            val screen = terminal.plainScreenText()
            assertEquals("glm-5.4", session.model.id)
            assertTrue("failed to save" in screen.lowercase(), "Must warn when settings.json save fails:\n$screen")
            assertEquals("{ broken-json", fs.readText("/agent/settings.json"), "Malformed settings file must not be overwritten")

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun startupResolvesAliasesHonorsDefaultProviderWithoutModelAndWarnsOnFallbacks() {
        val fs = InMemoryFileSystem("/workspace")
        val ultra = BuiltInModels.all.first { it.provider == KnownProvider.GOOGLE_AI_ULTRA && it.id == "gemini-helium" }
        val zai54 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.4" }
        val zai53 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.3" }
        val anthropicOpus = BuiltInModels.all.first { it.provider == KnownProvider.ANTHROPIC && it.id == "claude-opus-5-6" }
        val ollama = Model(
            id = "llama3",
            name = "Llama 3",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OLLAMA,
            baseUrl = "http://localhost:11434/v1",
        )

        val store = InMemoryCredentialStore(
            mapOf(
                KnownProvider.ZAI to ApiKeyCredential(key = "sk-zai"),
                KnownProvider.GOOGLE_AI_ULTRA to OAuthCredential(
                    access = "ultra-token",
                    refresh = "ultra-refresh",
                    expires = currentTimeMillis() + 3_600_000L,
                ),
            ),
        )
        val auth = createCodingAgentAuthManager(credentialStore = store)

        fun makeRegistry(): ModelRegistry = ModelRegistry(
            initialModels = listOf(ollama, anthropicOpus, zai53, zai54, ultra),
            authAvailabilityChecker = auth::isProviderConfiguredSync,
        )

        // 1. Provider alias "glm" in settings.json resolves to zai/glm-5.4 with no fallback warning
        fs.writeText("/agent1/settings.json", """{"defaultProvider":"glm","defaultModel":"glm-5.4"}""")
        val s1 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent1",
                noTools = true,
                enableMcp = false,
                modelRegistry = makeRegistry(),
                authManager = auth,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        assertEquals(KnownProvider.ZAI, s1.model.provider)
        assertEquals("glm-5.4", s1.model.id)
        assertNull(s1.modelFallbackMessage)
        s1.dispose()

        // 2. defaultProvider WITHOUT defaultModel (and WITHOUT --api-key) resolves curated default zai/glm-5.4
        fs.writeText("/agent2/settings.json", """{"defaultProvider":"glm"}""")
        val s2 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent2",
                noTools = true,
                enableMcp = false,
                modelRegistry = makeRegistry(),
                authManager = auth,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        assertEquals(KnownProvider.ZAI, s2.model.provider)
        assertEquals("glm-5.4", s2.model.id)
        assertNull(s2.modelFallbackMessage)
        s2.dispose()

        // 3. Unsupported TS-only provider in settings.json warns explicitly and falls back to authenticated remote (not ollama)
        fs.writeText("/agent3/settings.json", """{"defaultProvider":"github-copilot","defaultModel":"gpt-6.1-sol"}""")
        val s3 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent3",
                noTools = true,
                enableMcp = false,
                modelRegistry = makeRegistry(),
                authManager = auth,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        assertEquals(KnownProvider.ZAI, s3.model.provider)
        assertEquals("glm-5.4", s3.model.id)
        val fallback3 = assertNotNull(s3.modelFallbackMessage)
        assertTrue("github-copilot/gpt-6.1-sol" in fallback3)
        assertTrue("zai/glm-5.4" in fallback3)
        s3.dispose()

        // 4. Saved default model with NO auth when another remote provider IS authenticated warns and falls back
        fs.writeText("/agent4/settings.json", """{"defaultProvider":"anthropic","defaultModel":"claude-opus-5-6"}""")
        val s4 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent4",
                noTools = true,
                enableMcp = false,
                modelRegistry = makeRegistry(),
                authManager = auth,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = fs,
            ),
        )
        assertEquals(KnownProvider.ZAI, s4.model.provider)
        assertEquals("glm-5.4", s4.model.id)
        val fallback4 = assertNotNull(s4.modelFallbackMessage)
        assertTrue("anthropic/claude-opus-5-6" in fallback4)
        assertTrue("no configured auth" in fallback4)
        s4.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveLoginAndCliLoginAutoSelectAndPersistDefaultModel() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            val store = InMemoryCredentialStore()
            val zaiDef = ProviderAuthDefinition(
                id = KnownProvider.ZAI,
                name = "Z.AI (GLM Global)",
                apiKey = EnvApiKeyAuthHandler("Z.AI API Key", listOf("PIK_TEST_NONEXISTENT_ZAI_KEY")),
            )
            val auth = AuthManager(credentialStore = store, providers = listOf(zaiDef))
            val unauthModel = BuiltInModels.all.first { it.provider == KnownProvider.ANTHROPIC && it.id == "claude-sonnet-5-6" }
            val zai54 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.4" }
            val zai53 = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.3" }
            val registry = ModelRegistry(
                initialModels = listOf(unauthModel, zai53, zai54),
                authAvailabilityChecker = auth::isProviderConfiguredSync,
            )

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = unauthModel,
                    noTools = true,
                    enableMcp = false,
                    modelRegistry = registry,
                    authManager = auth,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                    fs = fs,
                ),
            )
            val terminal = VirtualTerminal(columns = 100, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
                parentScope = this,
            )
            val uiJob = async { mode.run() }
            advanceUntilIdle()

            // 1. /login zai -> submits API key -> auto-switches to curated zai/glm-5.4 and saves settings.json
            terminal.sendText("/login zai --api-key\r")
            advanceUntilIdle()
            terminal.sendText("sk-zai-secret-123\r")
            advanceUntilIdle()

            assertEquals(KnownProvider.ZAI, session.model.provider)
            assertEquals("glm-5.4", session.model.id)
            val savedAfterLogin = SettingsManager.load("/workspace", "/agent", fs)
            assertEquals(KnownProvider.ZAI, savedAfterLogin.getDefaultProvider())
            assertEquals("glm-5.4", savedAfterLogin.getDefaultModel())

            // 2. Re-authenticating the SAME provider while on zai/glm-5.3 preserves zai/glm-5.3
            terminal.sendText("/model zai/glm-5.3\r")
            advanceUntilIdle()
            assertEquals("glm-5.3", session.model.id)
            terminal.sendText("/login zai --api-key\r")
            advanceUntilIdle()
            terminal.sendText("sk-zai-secret-456\r")
            advanceUntilIdle()
            assertEquals("glm-5.3", session.model.id)
            assertEquals("glm-5.3", SettingsManager.load("/workspace", "/agent", fs).getDefaultModel())

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()

            // 3. CLI `pik auth login zai` persists default model into settings.json as well
            val cliStore = InMemoryCredentialStore()
            val cliAuth = AuthManager(credentialStore = cliStore, providers = listOf(zaiDef))
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val fakeCliTerminal = object : AuthTerminal {
                override val isInteractive: Boolean = true
                override fun stdout(text: String) { outBuf.append(text) }
                override fun stderr(text: String) { errBuf.append(text) }
                override suspend fun readLine(prompt: String): String = ""
                override suspend fun readSecret(prompt: String): String = "sk-zai-cli-789"
                override fun openBrowser(url: String): Boolean = false
            }
            val exitCode = runAuthCli(
                args = listOf("login", "zai", "--api-key"),
                authManager = cliAuth,
                modelRegistry = ModelRegistry(initialModels = listOf(zai53, zai54)),
                terminal = fakeCliTerminal,
                cwd = "/workspace",
                agentDir = "/cli-agent",
                fs = fs,
            )
            assertEquals(0, exitCode, "stderr: $errBuf")
            assertTrue("Default model set to zai/glm-5.4" in outBuf.toString(), "stdout: $outBuf")
            val cliSettings = SettingsManager.load("/workspace", "/cli-agent", fs)
            assertEquals(KnownProvider.ZAI, cliSettings.getDefaultProvider())
            assertEquals("glm-5.4", cliSettings.getDefaultModel())
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun pikCodingAgentDirAndSessionDirEnvCompatibility() {
        val fs = InMemoryFileSystem("/workspace")
        val envMap = mapOf(
            PIK_CODING_AGENT_DIR_ENV to "/env-agent-dir",
        )
        assertEquals(
            "/env-agent-dir",
            resolveAgentDir(agentDir = null, fs = fs, envLookup = { envMap[it] }),
        )
        assertEquals(
            "/explicit-agent-dir",
            resolveAgentDir(agentDir = "/explicit-agent-dir", fs = fs, envLookup = { envMap[it] }),
        )

        val tildeResolved = resolveAgentDir(
            agentDir = null,
            fs = fs,
            envLookup = { if (it == PIK_CODING_AGENT_DIR_ENV) "~/custom-pik-agent" else null },
        )
        assertEquals(fs.resolve(userHomeDir(), "custom-pik-agent"), tildeResolved)

        // SettingsManager.load honors PIK_CODING_AGENT_DIR when agentDir is omitted
        fs.writeText("/env-agent-dir/settings.json", """{"defaultProvider":"zai","defaultModel":"glm-5.4"}""")
        val settings = SettingsManager.load(
            cwd = "/workspace",
            agentDir = null,
            fs = fs,
            envLookup = { envMap[it] },
        )
        assertEquals("/env-agent-dir/settings.json", settings.globalSettingsPath)
        assertEquals("zai", settings.getDefaultProvider())
        assertEquals("glm-5.4", settings.getDefaultModel())

        // SessionManager.defaultSessionDir honors PIK_CODING_AGENT_DIR and PIK_CODING_AGENT_SESSION_DIR
        val sessionDirFromAgent = SessionManager.defaultSessionDir(
            cwd = "/workspace",
            fs = fs,
            agentDir = null,
            envLookup = { envMap[it] },
        )
        assertTrue(sessionDirFromAgent.startsWith("/env-agent-dir/sessions/"), "Got: $sessionDirFromAgent")

        val explicitEnvSessionDir = SessionManager.defaultSessionDir(
            cwd = "/workspace",
            fs = fs,
            agentDir = null,
            envLookup = {
                when (it) {
                    PIK_CODING_AGENT_DIR_ENV -> "/env-agent-dir"
                    PIK_CODING_AGENT_SESSION_DIR_ENV -> "/env-sessions-override"
                    else -> null
                }
            },
        )
        assertEquals("/env-sessions-override", explicitEnvSessionDir)
        assertFalse(explicitEnvSessionDir.startsWith("/env-agent-dir"))
    }
}
