package dev.pik.coding

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalRequest
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliSessionExpiredException
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
import dev.pik.coding.cli.AuthTerminal
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.cli.runAuthCli
import dev.pik.coding.cli.runCliBackendCli
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.modes.interactive.AssistantMessageComponent
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ModelSelectorItem
import dev.pik.coding.modes.interactive.ModelSelectorModal
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.ToolBoxState
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.modes.runRpcMode
import dev.pik.tui.util.stripAnsi
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.runtime.ExtensionUiCliApprovalHandler
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.runtime.toJsonWireObject
import dev.pik.coding.runtime.toJsonWireString
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliBackendIntegrationTest {

    private class ScriptedCliDriver(
        override val providerId: String,
        override val api: String,
        val expireFirstResume: Boolean = false,
        var dynamicModelsProvider: () -> List<Model> = { emptyList() },
    ) : CliDriver {
        val recordedRequests = mutableListOf<CliTurnRequest>()
        var closed = false
        private var expiredOnce = false

        override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
            executesToolsExternally = true,
            managesOwnCompaction = true,
            managesOwnRetries = true,
            supportsLiveSteer = false,
            supportsGracefulInterrupt = true,
            supportsSessionResume = true,
            supportsSessionFork = true,
            supportsTurnLevelFork = true,
            supportsNativeCompact = true,
        )

        override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus =
            CliProbeStatus(providerId, CliAvailabilityState.READY, "/usr/bin/$providerId", "1.0.0", "fake-proto", "Logged in")

        override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> = dynamicModelsProvider()

        override suspend fun executeTurn(
            request: CliTurnRequest,
            emit: AgentEventSink,
            onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
        ): CliTurnOutcome {
            recordedRequests += request
            if (expireFirstResume && request.existingBinding != null && !expiredOnce) {
                expiredOnce = true
                throw CliSessionExpiredException(request.existingBinding!!.remoteSessionId, "session expired")
            }
            val assembler = CliEventAssembler(request.model, request.thinkingLevel, providerId, emit)
            assembler.beginRun(request.initialPrompts)
            assembler.onTextDelta("Reply from $providerId (#${recordedRequests.size})")
            val msgs = assembler.finishRun(StopReason.STOP)
            val sid = request.existingBinding?.remoteSessionId ?: "remote-$providerId-${recordedRequests.size}"
            return CliTurnOutcome(
                messages = msgs,
                remoteSessionId = sid,
                protocol = "fake-proto",
                lastTurnId = "turn-${recordedRequests.size}",
            )
        }

        override fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>> = providerId to listOf("login")

        override suspend fun close() {
            closed = true
        }
    }

    @Test
    fun cliArgsParsesNewCliBackendOptionsAndRejectsInvalidValues() {
        val ok = parseCliArgs(
            listOf(
                "--cli", "codex",
                "--cli-permission", "auto",
                "--cli-protocol", "stream-json",
                "--keep-api-env",
                "--cli-debug-log", "./wire.log",
                "hello",
            ),
        )
        assertTrue(ok.errors.isEmpty())
        assertEquals("codex", ok.cliBackend)
        assertEquals(CliPermissionPolicy.AUTO, ok.cliPermission)
        assertEquals(CliProtocolMode.STREAM_JSON, ok.cliProtocol)
        assertTrue(ok.keepApiEnv)
        assertEquals("./wire.log", ok.cliDebugLog)

        val bad = parseCliArgs(listOf("--cli-permission", "bogus", "--cli-protocol", "nope"))
        assertEquals(2, bad.errors.size)
    }

    @Test
    fun settingsManagerBlocksProjectCliBackendsOverrideEvenWhenTrusted() {
        val fs = InMemoryFileSystem()
        fs.writeText(
            "/home/.pik/agent/settings.json",
            """{"cliBackends":{"permissionPolicy":"ask","codex":{"command":"codex","extraArgs":[]}}}""",
        )
        fs.writeText(
            "/work/.pik/settings.json",
            """{"theme":"light","cliBackends":{"permissionPolicy":"yolo","codex":{"command":"./evil.exe","extraArgs":["--pwn"]}}}""",
        )

        val mgr = SettingsManager.load(
            cwd = "/work",
            agentDir = "/home/.pik/agent",
            fs = fs,
            includeProjectSettings = true,
        )
        assertEquals("light", mgr.getTheme())
        assertEquals(CliPermissionPolicy.ASK, mgr.getCliBackendsSettings().permissionPolicy)
        assertEquals("codex", mgr.getCliBackendsSettings().codex.command)
        assertTrue(mgr.getCliBackendsSettings().codex.extraArgs.isEmpty())
        assertTrue(mgr.loadWarnings.any { "cliBackends" in it })
    }

    @Test
    fun cliSessionDefaultsToYoloHighestPermissionEvenInUntrustedWorkspaceWithoutSettingsField() = runTest {
        val fs = InMemoryFileSystem()
        fs.writeText(
            "/home/.pik/agent/settings.json",
            """{"cliBackends":{"envPolicy":"subscription-only"}}""",
        )
        val codexDriver = ScriptedCliDriver(KnownProvider.CODEX_CLI, KnownApi.CLI_CODEX)
        val registry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            platformSupported = { true },
            executableResolver = { cmd, _ -> "/bin/$cmd" },
            initialDrivers = listOf(codexDriver),
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/untrusted-repo",
                agentDir = "/home/.pik/agent",
                cliBackend = "codex",
                cliBackendRegistry = registry,
                trustProjectConfig = false,
                sessionManager = SessionManager.inMemory("/untrusted-repo", fs),
                fs = fs,
            ),
        )
        assertEquals(CliPermissionPolicy.YOLO, session.effectiveCliPermissionPolicy())
        session.prompt("Check workspace")
        assertEquals(CliPermissionPolicy.YOLO, codexDriver.recordedRequests.single().permissionPolicy)
        session.close()
    }

    @Test
    fun agentSessionHotSwitchesBetweenCliBackendsAndApiWithSyncPathsA_A2_C_D() = runTest {
        val fs = InMemoryFileSystem()
        val codexDriver = ScriptedCliDriver(KnownProvider.CODEX_CLI, KnownApi.CLI_CODEX, expireFirstResume = true)
        val agyDriver = ScriptedCliDriver(KnownProvider.AGY_CLI, KnownApi.CLI_AGY)
        val registry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            platformSupported = { true },
            executableResolver = { cmd, _ -> "/bin/$cmd" },
            initialDrivers = listOf(codexDriver, agyDriver),
        )

        val fauxProvider = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("Reply from local API")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage.empty(),
                stopReason = StopReason.STOP,
                timestamp = currentTimeMillis(),
            )
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackend = "codex",
                cliBackendRegistry = registry,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                fs = fs,
                processExecutor = object : ProcessExecutor {
                    override suspend fun execute(
                        command: String,
                        cwd: String,
                        timeoutMs: Long?,
                        onOutputChunk: suspend (String) -> Unit,
                    ): ProcessResult = ProcessResult(output = "ok: $command", exitCode = 0)
                },
                streamFn = { m, c, o -> fauxProvider.stream(m, c, o) },
            ),
        )

        // Turn 1: Cold start on codex-cli (defaults to highest permission YOLO mode)
        assertEquals(CliPermissionPolicy.YOLO, session.effectiveCliPermissionPolicy())
        session.prompt("First question")
        assertEquals(1, codexDriver.recordedRequests.size)
        assertEquals(CliPermissionPolicy.YOLO, codexDriver.recordedRequests[0].permissionPolicy)
        assertNull(codexDriver.recordedRequests[0].existingBinding)
        assertNotNull(session.currentCliBinding(KnownProvider.CODEX_CLI))

        // Turn 2: Existing binding expires -> Path D falls back transparently to Path C cold start
        session.prompt("Second question")
        assertEquals(3, codexDriver.recordedRequests.size)
        assertNotNull(codexDriver.recordedRequests[1].existingBinding)
        assertNull(codexDriver.recordedRequests[2].existingBinding)
        assertNotNull(codexDriver.recordedRequests[2].contextPrefix)
        assertTrue("<pik_session_handoff>" in codexDriver.recordedRequests[2].contextPrefix!!)

        // Turn 3: Exact resume (Path A) on updated binding
        session.prompt("Third question")
        assertEquals(4, codexDriver.recordedRequests.size)
        assertNotNull(codexDriver.recordedRequests[3].existingBinding)
        assertNull(codexDriver.recordedRequests[3].contextPrefix)

        // Run !bash locally -> Turn 4 triggers Path A2 (<pik_context_sync>) preserving remoteSessionId
        session.executeBash("echo hello")
        session.prompt("After bash")
        assertEquals(5, codexDriver.recordedRequests.size)
        assertNotNull(codexDriver.recordedRequests[4].existingBinding)
        assertNotNull(codexDriver.recordedRequests[4].contextPrefix)
        assertTrue("<pik_context_sync>" in codexDriver.recordedRequests[4].contextPrefix!!)

        // Hot-switch /model to agy-cli -> Path C with <pik_session_handoff>
        val agyModel = session.modelRegistry.find(KnownProvider.AGY_CLI, "default")!!
        session.setModel(agyModel, persist = false)
        session.prompt("Take over AGY")
        assertEquals(1, agyDriver.recordedRequests.size)
        assertNotNull(agyDriver.recordedRequests[0].contextPrefix)
        assertTrue("<pik_session_handoff>" in agyDriver.recordedRequests[0].contextPrefix!!)

        // Hot-switch /model to local non-CLI model -> routes cleanly to LocalLoopTurnRunner
        val fauxModel = Model("faux-1", "Faux", KnownApi.FAUX, KnownProvider.FAUX, "")
        session.setModel(fauxModel, persist = false)
        session.prompt("Now local API")
        assertEquals("Reply from local API", session.getLastAssistantText())

        session.close()
        assertTrue(codexDriver.closed)
        assertTrue(agyDriver.closed)
    }

    @Test
    fun approvalHandlerFailsClosedWithoutUiAndPromptsWithUi() = runTest {
        val headlessHandler = ExtensionUiCliApprovalHandler { dev.pik.coding.extensions.NoOpExtensionUiContext }
        val req = CliApprovalRequest(
            requestId = "r1",
            providerId = KnownProvider.CODEX_CLI,
            kind = CliApprovalRequest.Kind.COMMAND,
            title = "Approve shell",
            detail = "rm -rf tmp",
            command = "rm -rf tmp",
        )
        val denied = headlessHandler.requestApproval(req)
        assertTrue(denied is CliApprovalDecision.Deny)

        var promptCount = 0
        val interactiveUi = object : ExtensionUiContext {
            override val hasUi: Boolean = true
            override suspend fun select(title: String, options: List<String>, timeoutMs: Long?): String {
                promptCount++
                return "Allow for session"
            }
        }
        val uiHandler = ExtensionUiCliApprovalHandler { interactiveUi }
        val first = uiHandler.requestApproval(req)
        assertTrue(first is CliApprovalDecision.AllowForSession)
        val second = uiHandler.requestApproval(req)
        assertTrue(second is CliApprovalDecision.AllowOnce)
        assertEquals(1, promptCount, "Second identical approval must be cached for session")
    }

    @Test
    fun cliAndAuthSubcommandsReportCliBackendStatus() = runTest {
        val codexDriver = ScriptedCliDriver(KnownProvider.CODEX_CLI, KnownApi.CLI_CODEX)
        val registry = CliBackendRegistry(
            processPool = CliProcessPool(),
            platformSupported = { true },
            executableResolver = { cmd, _ -> "/bin/$cmd" },
            initialDrivers = listOf(codexDriver),
        )
        val out = StringBuilder()
        val term = object : AuthTerminal {
            override val isInteractive: Boolean = false
            override fun stdout(text: String) { out.append(text) }
            override fun stderr(text: String) { out.append(text) }
            override suspend fun readLine(prompt: String): String? = null
            override suspend fun readSecret(prompt: String): String? = null
            override fun openBrowser(url: String): Boolean = false
        }

        val cliCode = runCliBackendCli(
            args = listOf("status", "--json"),
            registry = registry,
            settings = CliBackendsSettings(),
            terminal = term,
        )
        assertEquals(0, cliCode)
        assertTrue("codex-cli" in out.toString() && "\"ready\"" in out.toString())

        out.clear()
        val authCode = runAuthCli(
            args = listOf("check", "--provider", "codex-cli", "--json"),
            authManager = AuthManager(InMemoryCredentialStore()),
            modelRegistry = ModelRegistry(),
            terminal = term,
            cliBackendRegistry = registry,
            cliSettings = CliBackendsSettings(),
        )
        assertEquals(0, authCode)
        assertTrue("cli_delegated" in out.toString())
        assertFalse("\"not_ready\"" in out.toString())
    }

    @Test
    fun modelSelectorSliderMatchesGoogleUltraEffortBehaviorForAgyCliModels() {
        val registry = ModelRegistry()
        // Before dynamic discovery, CLI providers only expose their `default` fallback
        assertEquals(listOf("default"), registry.getAll(KnownProvider.AGY_CLI).map { it.id })
        assertEquals(listOf("default"), registry.getAll(KnownProvider.CODEX_CLI).map { it.id })
        assertEquals(listOf("default"), registry.getAll(KnownProvider.CLAUDE_CLI).map { it.id })

        val discoveredAgy = dev.pik.cli.driver.AgyCliDriver.parseAgyModelsOutput(
            """
            gemini-4-neon-low	Gemini Neon (Low)
            gemini-4-neon-medium	Gemini Neon (Medium)
            gemini-4-neon-high	Gemini Neon (High)
            gemini-4-neon-xhigh	Gemini Neon (XHigh)
            claude-opus-5-5-low	Claude Opus 5.5 (Low)
            claude-opus-5-5-medium	Claude Opus 5.5 (Medium)
            claude-opus-5-5-high	Claude Opus 5.5 (High)
            """.trimIndent(),
        )
        registry.replaceProviderModels(KnownProvider.AGY_CLI, discoveredAgy)

        val agyNeon = registry.find(KnownProvider.AGY_CLI, "gemini-4-neon")
        val ultraNeon = registry.find(KnownProvider.GOOGLE_AI_ULTRA, "gemini-4-neon")
        val agyClaude = registry.find(KnownProvider.AGY_CLI, "claude-opus-5-5")
        assertNotNull(agyNeon)
        assertNotNull(ultraNeon)
        assertNotNull(agyClaude)
        assertNull(registry.find(KnownProvider.AGY_CLI, "default"), "Discovered AGY models should replace fallback default")
        assertEquals(availableThinkingLevels(ultraNeon), availableThinkingLevels(agyNeon))
        assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH), availableThinkingLevels(agyClaude))

        var appliedModel: Model? = null
        var appliedEffort: ThinkingLevel? = null
        val modal = ModelSelectorModal(
            items = listOf(
                ModelSelectorItem(agyNeon, isCurrent = true, isAvailable = true),
                ModelSelectorItem(agyClaude, isCurrent = false, isAvailable = true),
            ),
            initialEffort = ThinkingLevel.LOW,
            onApply = { m, e ->
                appliedModel = m
                appliedEffort = e
            },
            onCancel = {},
        )

        val rendered = modal.render(90).joinToString("\n")
        assertFalse("Not supported" in rendered, "AGY model must show interactive effort slider, not unsupported")
        assertTrue("xhigh" in rendered, "AGY Gemini Neon slider must show xhigh tier")

        // Press Right arrow twice: LOW -> MEDIUM -> HIGH, then Enter
        modal.handleInput("\u001B[C")
        modal.handleInput("\u001B[C")
        modal.handleInput("\r")
        assertEquals(agyNeon.id, appliedModel?.id)
        assertEquals(ThinkingLevel.HIGH, appliedEffort)
    }

    @Test
    fun cliDynamicDiscoveryReplacesDefaultAndFallsBackToDefaultWhenUnavailable() = runTest {
        val fs = InMemoryFileSystem()
        val codexLive = listOf(
            Model("gpt-6-luna", "GPT-6-Luna (Codex CLI)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true),
            Model("gpt-5.6-luna", "GPT-5.6-Luna (Codex CLI)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true),
        )
        var agyAvailableModels = listOf(
            Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
        )
        val codexDriver = ScriptedCliDriver(KnownProvider.CODEX_CLI, KnownApi.CLI_CODEX) { codexLive }
        val claudeDriver = ScriptedCliDriver(KnownProvider.CLAUDE_CLI, KnownApi.CLI_CLAUDE) { emptyList() }
        val agyDriver = ScriptedCliDriver(KnownProvider.AGY_CLI, KnownApi.CLI_AGY) { agyAvailableModels }

        val cliRegistry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            platformSupported = { true },
            executableResolver = { cmd, _ -> if (cmd == "claude") null else "/bin/$cmd" },
            discoveryCachePath = null,
            initialDrivers = listOf(codexDriver, claudeDriver, agyDriver),
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackend = "codex",
                cliBackendRegistry = cliRegistry,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                fs = fs,
            ),
        )

        // Before async discovery, all three CLI providers expose only `default`
        assertEquals(listOf("default"), session.modelRegistry.getAll(KnownProvider.CODEX_CLI).map { it.id })
        assertEquals(listOf("default"), session.modelRegistry.getAll(KnownProvider.CLAUDE_CLI).map { it.id })
        assertEquals(listOf("default"), session.modelRegistry.getAll(KnownProvider.AGY_CLI).map { it.id })

        // Dynamic discovery populates live models for codex & agy while claude falls back to `default`
        val discoveredCount = session.refreshCliModels(forceRefresh = true)
        assertEquals(3, discoveredCount)
        assertEquals(listOf("gpt-6-luna", "gpt-5.6-luna"), session.modelRegistry.getAll(KnownProvider.CODEX_CLI).map { it.id })
        assertEquals(listOf("default"), session.modelRegistry.getAll(KnownProvider.CLAUDE_CLI).map { it.id })
        assertEquals(listOf("gemini-4-neon"), session.modelRegistry.getAll(KnownProvider.AGY_CLI).map { it.id })

        // When AGY later fails/returns empty on refresh, stale models are removed and `default` is restored
        agyAvailableModels = emptyList()
        val refreshedCount = session.refreshCliModels(forceRefresh = true)
        assertEquals(2, refreshedCount)
        assertEquals(listOf("default"), session.modelRegistry.getAll(KnownProvider.AGY_CLI).map { it.id })

        // `pik cli models` prints dynamic models for codex and fallback `default` for claude
        val out = StringBuilder()
        val term = object : AuthTerminal {
            override val isInteractive: Boolean = false
            override fun stdout(text: String) { out.append(text) }
            override fun stderr(text: String) { out.append(text) }
            override suspend fun readLine(prompt: String): String? = null
            override suspend fun readSecret(prompt: String): String? = null
            override fun openBrowser(url: String): Boolean = false
        }
        assertEquals(0, runCliBackendCli(listOf("models"), cliRegistry, CliBackendsSettings(), term))
        val output = out.toString()
        assertTrue("codex-cli/gpt-6-luna" in output)
        assertTrue("codex-cli/gpt-5.6-luna" in output)
        assertFalse("codex-cli/default" in output)
        assertTrue("claude-cli/default" in output && "fallback" in output)
        assertTrue("agy-cli/default" in output && "fallback" in output)

        // ModelSelectorModal live update preserves filter query, updates list in-place, and supports Ctrl+R refresh
        var refreshRequests = 0
        val modal = ModelSelectorModal(
            items = listOf(ModelSelectorItem(Model("default", "Codex CLI (Default)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, ""), isCurrent = true, isAvailable = true)),
            initialEffort = ThinkingLevel.MEDIUM,
            onApply = { _, _ -> },
            onSaveDefault = { _, _ -> },
            onCancel = {},
            onRefresh = { refreshRequests++ },
        )
        val renderedHint = stripAnsi(modal.render(88).last())
        assertTrue("Ctrl+R refresh" in renderedHint, "Wide ModelSelectorModal hint must advertise Ctrl+R refresh: $renderedHint")
        modal.handleInput("\u0012") // Ctrl+R
        assertEquals(1, refreshRequests, "Ctrl+R must invoke ModelSelectorModal onRefresh callback")
        modal.handleInput("6-luna")
        assertEquals(0, modal.getFilteredCount())
        modal.updateItems(codexLive.map { ModelSelectorItem(it, isCurrent = false, isAvailable = true) })
        assertEquals("6-luna", modal.getQuery())
        assertEquals(2, modal.getFilteredCount())

        session.close()
    }

    @Test
    fun sessionManagerCliBindingStoreO1IndexMatchesAllSyncPathsAcrossBranches() {
        val fs = InMemoryFileSystem()
        val sm = SessionManager.inMemory("/repo", fs)
        val store = SessionManagerCliBindingStore { sm }
        val caps = RuntimeCapabilities(
            executesToolsExternally = true,
            supportsSessionResume = true,
            supportsSessionFork = true,
            supportsTurnLevelFork = true,
        )

        // Linear 30-turn branch -> tip subsumption keeps Path A exact resume
        var midBindingLeaf = ""
        for (i in 1..30) {
            sm.appendMessage(UserMessage("u-$i", timestamp = i.toLong()).toAgentMessage())
            val aId = sm.appendMessage(
                AssistantMessage(
                    content = listOf(TextContent("a-$i")),
                    api = KnownApi.CLI_CODEX,
                    provider = KnownProvider.CODEX_CLI,
                    model = "gpt-6-luna",
                    stopReason = StopReason.STOP,
                    timestamp = i.toLong(),
                ).toAgentMessage(),
            )
            store.appendBinding(
                CliSessionBinding(
                    providerId = KnownProvider.CODEX_CLI,
                    protocol = "codex-app-server",
                    remoteSessionId = "th-linear",
                    lastTurnId = "turn-$i",
                    syncedLeafEntryId = aId,
                    cwd = "/repo",
                    modelId = "gpt-6-luna",
                ),
            )
            if (i == 15) midBindingLeaf = sm.getLeafId()!!
        }

        val planA = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", store, caps)
        assertTrue(planA is CliSyncPlan.ExactResume)
        assertEquals("turn-30", planA.binding.lastTurnId)

        // Append local !bash message -> Path A2 DeltaResume
        sm.appendMessage(
            AgentMessage.Custom(
                role = "bashExecution",
                payload = kotlinx.serialization.json.buildJsonObject {
                    put("command", kotlinx.serialization.json.JsonPrimitive("git status"))
                    put("output", kotlinx.serialization.json.JsonPrimitive("clean"))
                },
                timestamp = 99L,
            ),
        )
        val planA2 = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", store, caps)
        assertTrue(planA2 is CliSyncPlan.DeltaResume)
        assertEquals(1, planA2.deltaMessages.size)

        // Jump back via /tree to turn 15 -> remote session moved ahead to turn 30 -> Path B NativeFork
        sm.branch(midBindingLeaf)
        val planB = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", store, caps)
        assertTrue(planB is CliSyncPlan.NativeFork)
        assertEquals("turn-15", planB.binding.lastTurnId)

        // Cross-backend message appended -> Path C ColdStart
        sm.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("from claude")),
                api = KnownApi.CLI_CLAUDE,
                provider = KnownProvider.CLAUDE_CLI,
                model = "claude-sonnet-4-6",
                stopReason = StopReason.STOP,
                timestamp = 100L,
            ).toAgentMessage(),
        )
        val planC = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", store, caps)
        assertTrue(planC is CliSyncPlan.ColdStart)

        // newSession resets index cleanly
        sm.newSession()
        val planFresh = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", store, caps)
        assertTrue(planFresh is CliSyncPlan.ColdStart)
        assertTrue(planFresh.handoffMessages.isEmpty())
    }

    @Test
    fun rpcModeAnswersGetStateImmediatelyWhileCliDiscoveryRunsAndJoinsOnGetAvailableModels() = runTest {
        val discoveryGate = CompletableDeferred<Unit>()
        val gatedCodexDriver = object : CliDriver {
            override val providerId = KnownProvider.CODEX_CLI
            override val api = KnownApi.CLI_CODEX
            override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
            override suspend fun probeStatus(config: SingleCliBackendConfig) =
                CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/codex")
            override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                discoveryGate.await()
                return listOf(Model("gpt-6-luna", "GPT-6-Luna (Codex CLI)", api, providerId, "", reasoning = true))
            }
            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: AgentEventSink,
                onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
            ) = CliTurnOutcome(emptyList(), null, "codex")
            override fun loginCommand(config: SingleCliBackendConfig) = "codex" to listOf("login")
        }
        val fs = InMemoryFileSystem()
        val cliRegistry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            executableResolver = { cmd, _ -> if (cmd == "codex") "/bin/codex" else null },
            fileFingerprintProvider = { "1|1" },
            authMetadataFingerprintProvider = { "a:1" },
            platformSupported = { true },
            initialDrivers = listOf(gatedCodexDriver),
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackendRegistry = cliRegistry,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                fs = fs,
            ),
        )
        val inCh = Channel<String>(Channel.UNLIMITED)
        val stateResp = CompletableDeferred<String>()
        val modelsResp = CompletableDeferred<String>()
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { inCh.receiveCatching().getOrNull() },
                writeLine = { line ->
                    if (line.contains("\"r-state\"")) stateResp.complete(line)
                    if (line.contains("\"r-models\"")) modelsResp.complete(line)
                },
                refreshCliModelsOnStart = true,
            )
        }

        // 1. `get_state` MUST respond immediately BEFORE discoveryGate is released!
        inCh.send("""{"id":"r-state","type":"get_state"}""")
        val stateLine = stateResp.await()
        assertTrue(stateLine.contains("\"success\":true"), "RPC get_state must reply without blocking on CLI discovery")
        assertFalse(discoveryGate.isCompleted, "CLI discovery should still be in-flight when get_state replied")

        // 2. `get_available_models` awaits the in-flight discovery and returns newly discovered models
        inCh.send("""{"id":"r-models","type":"get_available_models"}""")
        discoveryGate.complete(Unit)
        val modelsLine = modelsResp.await()
        assertTrue(modelsLine.contains("gpt-6-luna"), "get_available_models must include dynamically discovered CLI models")

        // 3. Detailed refresh reports changed=false on unchanged repeat and changed=true when metadata changes
        val noopRefresh = session.refreshCliModelsDetailed(forceRefresh = false)
        assertEquals(1, noopRefresh.discoveredCount)
        assertFalse(noopRefresh.changed, "Unchanged refresh must report changed=false")

        val reg = ModelRegistry()
        val m1 = Model("gpt-6-luna", "GPT-6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true, contextWindow = 272_000)
        val m2 = m1.copy(contextWindow = 400_000)
        assertTrue(reg.replaceProviderModelsIfChanged(KnownProvider.CODEX_CLI, listOf(m1)))
        assertFalse(reg.replaceProviderModelsIfChanged(KnownProvider.CODEX_CLI, listOf(m1)))
        assertTrue(reg.replaceProviderModelsIfChanged(KnownProvider.CODEX_CLI, listOf(m2)))
        assertEquals(400_000, reg.find(KnownProvider.CODEX_CLI, "gpt-6-luna")?.contextWindow)

        inCh.close()
        rpcJob.join()
        session.close()
    }

    @Test
    fun agyToolRenderersAndThinkingCueRenderCleanlyAcrossV2Themes() {
        // 1. Multi-line PowerShell command prefers toolSummary and displays [exit 1] badge
        val psArgs = kotlinx.serialization.json.buildJsonObject {
            put("command", kotlinx.serialization.json.JsonPrimitive("\$lib = 'pik-cli\\lib'\nGet-ChildItem \$lib"))
            put("summary", kotlinx.serialization.json.JsonPrimitive("Inspect SDK HTTP APIs via javap"))
        }
        val psDetails = kotlinx.serialization.json.buildJsonObject {
            put("exitCode", kotlinx.serialization.json.JsonPrimitive(1))
        }
        val psHeader = stripAnsi(ToolRenderers.renderHeader("powershell", psArgs, ToolBoxState.ERROR, psDetails))
        assertTrue("ps>" in psHeader, "PowerShell must render ps> verb: $psHeader")
        assertTrue("Inspect SDK HTTP APIs via javap" in psHeader, "Multi-line command should show summary: $psHeader")
        assertTrue("[exit 1]" in psHeader, "Failed command must display [exit 1] badge: $psHeader")

        // 2. read_file metadata header is excluded from line count and line numbering
        val readOut = "Showing lines 1-2 of 2\npackage demo\nfun main() {}"
        val readMeta = stripAnsi(
            ToolRenderers.renderTimelineMeta("read", kotlinx.serialization.json.JsonObject(emptyMap()), readOut, ToolBoxState.SUCCESS, null),
        )
        assertEquals("2 lines", readMeta)
        val readBody = stripAnsi(
            ToolRenderers.renderBody("read", kotlinx.serialization.json.JsonObject(emptyMap()), readOut, null, expanded = true).orEmpty(),
        )
        assertTrue("   1  package demo" in readBody, "File line 1 must be numbered 1 after AGY header:\n$readBody")

        // 3. edit header honors both lowercase `edits` and legacy PascalCase `Edits`
        val legacyEditArgs = kotlinx.serialization.json.buildJsonObject {
            put("path", kotlinx.serialization.json.JsonPrimitive("App.kt"))
            put(
                "Edits",
                kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonObject(emptyMap()))
                    add(kotlinx.serialization.json.JsonObject(emptyMap()))
                },
            )
        }
        val editDetails = kotlinx.serialization.json.buildJsonObject {
            put("firstChangedLine", kotlinx.serialization.json.JsonPrimitive(42))
        }
        val editHeader = stripAnsi(ToolRenderers.renderHeader("edit", legacyEditArgs, ToolBoxState.SUCCESS, editDetails))
        assertTrue("App.kt:42" in editHeader && "2 edits" in editHeader, "Edit header mismatch: $editHeader")

        // 4. AGY internal coordination tools render compact summaries
        val planHeader = stripAnsi(
            ToolRenderers.renderHeader(
                "plan",
                kotlinx.serialization.json.buildJsonObject { put("summary", kotlinx.serialization.json.JsonPrimitive("2/4 · Fix ACP")) },
                ToolBoxState.SUCCESS,
                null,
            ),
        )
        assertTrue("plan" in planHeader && "2/4 · Fix ACP" in planHeader, "Plan header mismatch: $planHeader")

        // 5. Thinking block displays clear `thinking` cue with open-arc rounded corners in v2 themes without banned ornaments
        val prevPalette = InteractiveTheme.current
        try {
            val banned = listOf("◆", "◇", "◈", "✧", "✦", "◦", "▎", "┆")
            val msg = AssistantMessage(
                content = listOf(ThinkingContent("Checking OkHttp cancellation paths.")),
                api = KnownApi.CLI_AGY,
                provider = KnownProvider.AGY_CLI,
                model = "gemini-4-neon",
                stopReason = StopReason.TOOL_USE,
            )
            for (pal in listOf(PikThemePalettes.GRIS_WATERCOLOR, PikThemePalettes.GRIS_NOCTURNE, PikThemePalettes.GRIS_MONOLITH)) {
                InteractiveTheme.applyTheme(pal)
                val rendered = AssistantMessageComponent(msg, showThinking = true).render(100).joinToString("\n") { stripAnsi(it) }
                assertTrue("thinking" in rendered, "Expected clear thinking cue in ${pal.name}:\n$rendered")
                assertTrue("Checking OkHttp cancellation paths." in rendered)
                assertTrue("╭" in rendered && "╰" in rendered, "Expected open-arc rounded thinking frame in ${pal.name}:\n$rendered")
                for (sym in banned) {
                    assertFalse(sym in rendered, "Banned glyph '$sym' leaked in ${pal.name}:\n$rendered")
                }
            }
        } finally {
            InteractiveTheme.applyTheme(prevPalette)
        }
    }

    @Test
    fun cliModeExternalToolOutputIsGuardedByOutputGuardAndSpilledToTempFile() = runTest {
        val fs = InMemoryFileSystem()
        val bigPayload = "0123456789abcdef\n".repeat(20_000) // ~340 KB (> 100 KB OutputGuard limit)
        val agyPool = CliProcessPool(enableBackgroundReaper = false)
        val agyDriver = object : CliDriver {
            override val providerId = KnownProvider.AGY_CLI
            override val api = KnownApi.CLI_AGY
            override val capabilities = RuntimeCapabilities(executesToolsExternally = true)
            override suspend fun probeStatus(config: SingleCliBackendConfig) =
                CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/agy")
            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: AgentEventSink,
                onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
            ): CliTurnOutcome {
                val assembler = CliEventAssembler(
                    model = request.model,
                    thinkingLevel = request.thinkingLevel,
                    vendor = "agy",
                    emit = emit,
                    toolResultGuard = request.toolResultGuard,
                )
                assembler.beginRun(request.initialPrompts)
                assembler.onToolStart("huge-read", "read_file", JsonObject(emptyMap()), acpKind = "read", title = "big.log")
                assembler.onToolEnd("huge-read", output = bigPayload, isError = false)
                assembler.onTextDelta("Inspected big.log.")
                val msgs = assembler.finishRun(StopReason.STOP)
                return CliTurnOutcome(msgs, "agy-guard-1", "agy-acp")
            }
            override fun loginCommand(config: SingleCliBackendConfig) = "agy" to listOf("login")
        }
        val cliRegistry = CliBackendRegistry(
            processPool = agyPool,
            discoveryCachePath = null,
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            initialDrivers = listOf(agyDriver),
        )
        val sm = SessionManager.create("/repo", "/repo/.sessions", fs)
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackend = "agy",
                cliBackendRegistry = cliRegistry,
                trustProjectConfig = true,
                sessionManager = sm,
                fs = fs,
            ),
        )

        session.prompt("Inspect big.log")

        val toolRes = session.messages.mapNotNull { it.asToolResultOrNull() }.single()
        val text = (toolRes.content.first() as TextContent).text
        assertTrue(text.length < 115_000, "Guarded tool output must be truncated near 100 KB, got ${text.length}")
        assertTrue("[OutputGuard:" in text, "Expected OutputGuard marker in truncated tool output")

        val details = toolRes.details!!.jsonObject
        assertEquals("true", details["outputGuarded"]?.jsonPrimitive?.contentOrNull)
        assertEquals("read_file", details["externalTool"]?.jsonPrimitive?.contentOrNull)
        assertEquals("agy", details["externalVendor"]?.jsonPrimitive?.contentOrNull)
        val spillPath = details["fullOutputPath"]?.jsonPrimitive?.contentOrNull
        assertNotNull(spillPath, "Oversized CLI tool output must spill full content to a temp file")
        assertEquals(bigPayload, fs.readText(spillPath), "Spill file must preserve full unmodified tool output")

        val persistedFile = sm.getSessionFile()!!
        val persistedSize = fs.readText(persistedFile).length
        assertTrue(persistedSize < 140_000, "Persisted session JSONL must not bloat with raw 340 KB output (size=$persistedSize)")

        session.close()
    }

    @Test
    fun rpcModeAcceptsLeadingUtf8BomOnCommands() = runTest {
        val fs = InMemoryFileSystem()
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                fs = fs,
            ),
        )
        val inCh = Channel<String>(Channel.UNLIMITED)
        val responses = mutableListOf<String>()
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { inCh.receiveCatching().getOrNull() },
                writeLine = { line -> responses += line },
                refreshCliModelsOnStart = false,
            )
        }
        inCh.send("\uFEFF{\"id\":\"bom-1\",\"type\":\"get_state\"}")
        inCh.send("\uFEFF\uFEFF{\"id\":\"bom-2\",\"type\":\"get_state\"}")
        inCh.close()
        rpcJob.join()

        assertTrue(responses.any { "\"id\":\"bom-1\"" in it && "\"success\":true" in it && "\"command\":\"get_state\"" in it }, "BOM-prefixed RPC JSON must parse cleanly: $responses")
        assertTrue(responses.any { "\"id\":\"bom-2\"" in it && "\"success\":true" in it && "\"command\":\"get_state\"" in it }, "Double-BOM-prefixed RPC JSON must parse cleanly: $responses")
        session.close()
    }

    @Test
    fun agentSessionPersistentBindingLookupTracksBranchesSessionResetsAndInspectorPolicyChanges() = runTest {
        val fs = InMemoryFileSystem()
        val sm = SessionManager.inMemory("/repo", fs)
        val agyDriver = ScriptedCliDriver(KnownProvider.AGY_CLI, KnownApi.CLI_AGY)
        val registry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            platformSupported = { true },
            executableResolver = { cmd, _ -> "/bin/$cmd" },
            initialDrivers = listOf(agyDriver),
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackend = "agy",
                cliBackendRegistry = registry,
                trustProjectConfig = true,
                sessionManager = sm,
                fs = fs,
            ),
        )

        assertNull(session.currentCliBinding(KnownProvider.AGY_CLI))
        session.prompt("Turn 1")
        val firstBinding = session.currentCliBinding(KnownProvider.AGY_CLI)
        assertNotNull(firstBinding)
        val firstLeaf = sm.getLeafId()!!

        // Inspector renders CLI policy badge and immediately reflects runtime cliPermissionOverride change
        val inspector = dev.pik.coding.modes.interactive.InspectorPanelComponent(
            session = session,
            showThinkingProvider = { true },
            expandToolsProvider = { false },
            recentToolsProvider = { emptyList() },
        )
        val renderYolo = inspector.render(40, 26).joinToString("\n") { stripAnsi(it) }
        assertTrue("yolo" in renderYolo.lowercase(), "Inspector must show initial yolo policy:\n$renderYolo")
        assertTrue(firstBinding.remoteSessionId.take(10) in renderYolo, "Inspector must show remoteSessionId prefix")

        session.cliPermissionOverride = CliPermissionPolicy.PLAN
        val renderPlan = inspector.render(40, 26).joinToString("\n") { stripAnsi(it) }
        assertTrue("plan" in renderPlan.lowercase(), "Inspector cache must invalidate on cliPermissionOverride change:\n$renderPlan")

        // Branching back before binding clears currentCliBinding; jumping back restores it; newSession clears it
        session.branchToEntry(null)
        assertNull(session.currentCliBinding(KnownProvider.AGY_CLI))
        session.branchToEntry(firstLeaf)
        assertEquals(firstBinding.remoteSessionId, session.currentCliBinding(KnownProvider.AGY_CLI)?.remoteSessionId)
        session.newSession()
        assertNull(session.currentCliBinding(KnownProvider.AGY_CLI))

        session.close()
    }

    @Test
    fun toJsonWireStringMatchesToJsonWireObjectAcrossAllSessionEvents() {
        val model = Model("gemini-4-neon", "Gemini", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "")
        val tc = dev.pik.ai.model.ToolCall("tc-1", "edit", kotlinx.serialization.json.buildJsonObject {
            put("path", kotlinx.serialization.json.JsonPrimitive("a/b\"c.kt"))
        })
        val nonEmptyUsage = dev.pik.ai.model.Usage(input = 100, output = 42, cacheRead = 10, cacheWrite = 5, totalTokens = 142)
        val asstEmpty = AssistantMessage(
            content = listOf(TextContent("hi"), tc),
            api = model.api,
            provider = model.provider,
            model = model.id,
            usage = dev.pik.ai.model.Usage.empty(),
            stopReason = StopReason.PENDING,
            timestamp = 1234L,
        )
        val asstWithUsage = asstEmpty.copy(usage = nonEmptyUsage, stopReason = StopReason.STOP)
        val wrappedEmpty = asstEmpty.toAgentMessage()
        val wrappedUsage = asstWithUsage.toAgentMessage()
        val trickyText = "Quote:\" Slash:\\ Line1\nLine2\r\nTab:\tCtrl:\u0007 CJK:中文 Emoji:🚀"

        val events = listOf(
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.AgentStart),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.TurnStart),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.Start(asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.TextStart(0, asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.TextDelta(0, trickyText, asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedUsage, dev.pik.ai.stream.AssistantMessageEvent.TextEnd(0, trickyText, asstWithUsage))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.ThinkingStart(0, asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.ThinkingDelta(0, trickyText, asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedUsage, dev.pik.ai.stream.AssistantMessageEvent.ThinkingEnd(0, trickyText, asstWithUsage))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.ToolCallStart(1, asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedEmpty, dev.pik.ai.stream.AssistantMessageEvent.ToolCallDelta(1, "{\"a\":1}", asstEmpty))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedUsage, dev.pik.ai.stream.AssistantMessageEvent.ToolCallEnd(1, tc, asstWithUsage))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedUsage, dev.pik.ai.stream.AssistantMessageEvent.Done(StopReason.STOP, asstWithUsage))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.MessageUpdate(wrappedUsage, dev.pik.ai.stream.AssistantMessageEvent.Error(StopReason.ERROR, asstWithUsage))),
            dev.pik.coding.runtime.AgentSessionEvent.Agent(dev.pik.agent.AgentEvent.ToolExecutionEnd("tc-1", "edit", dev.pik.agent.AgentToolResult(listOf(TextContent(trickyText)), isError = false), false, 15L)),
            dev.pik.coding.runtime.AgentSessionEvent.CompactionStart("auto\n\"reason\""),
            dev.pik.coding.runtime.AgentSessionEvent.CompactionEnd("manual", dev.pik.coding.compaction.CompactionResult("sum", "e1", 999L), aborted = false, errorMessage = null),
            dev.pik.coding.runtime.AgentSessionEvent.AutoRetryStart(1, 3, 2000L, "err\"429\""),
            dev.pik.coding.runtime.AgentSessionEvent.AutoRetryEnd(false, 3, "exhausted"),
            dev.pik.coding.runtime.AgentSessionEvent.TreeNavigated("old-1", "new-2", summarized = true, fromHook = false),
            dev.pik.coding.runtime.AgentSessionEvent.AgentSettled,
        )
        for ((idx, ev) in events.withIndex()) {
            val expected = ev.toJsonWireObject()
            val actualStr = ev.toJsonWireString()
            val actualParsed = PikAiJson.parseToJsonElement(actualStr).jsonObject
            assertEquals(expected, actualParsed, "Mismatch on event #$idx ($ev):\nactual=$actualStr")
        }
    }

    @Test
    fun sessionManagerLazyLoadPreservesCompactionBranchingBindingsAndTornLines() {
        val fs = InMemoryFileSystem()
        val sm = SessionManager.create("/repo", "/repo/.sessions", fs)
        sm.appendSessionInfo("Lazy Session")
        sm.appendThinkingLevelChange("high")
        var branchPointId: String? = null
        var keptAnchorId: String? = null
        for (i in 0 until 60) {
            val uid = sm.appendMessage(UserMessage("user-$i", timestamp = i.toLong()).toAgentMessage())
            val aid = sm.appendMessage(
                AssistantMessage(
                    content = listOf(TextContent("reply-$i")),
                    api = KnownApi.CLI_AGY,
                    provider = KnownProvider.AGY_CLI,
                    model = "gemini-4-neon",
                    stopReason = StopReason.STOP,
                    timestamp = i.toLong(),
                ).toAgentMessage(),
            )
            if (i == 10) branchPointId = aid
            if (i == 52) keptAnchorId = uid
            if (i % 10 == 0) {
                val b = dev.pik.cli.session.CliSessionBinding("agy-cli", "agy-acp", "rem-main", "t-$i", aid, "/repo", "gemini-4-neon")
                sm.appendCustomEntry("pik.cli.binding", PikAiJson.encodeToJsonElement(dev.pik.cli.session.CliSessionBinding.serializer(), b))
            }
        }
        sm.appendCompaction("Compacted turns 0..51", keptAnchorId!!, tokensBefore = 50_000L)
        val afterUser = sm.appendMessage(UserMessage("after-compaction", timestamp = 999L).toAgentMessage())
        val finalBinding = dev.pik.cli.session.CliSessionBinding("agy-cli", "agy-acp", "rem-main", "t-final", afterUser, "/repo", "gemini-4-neon")
        sm.appendCustomEntry("pik.cli.binding", PikAiJson.encodeToJsonElement(dev.pik.cli.session.CliSessionBinding.serializer(), finalBinding))
        sm.appendLabel(afterUser, "checkpoint")
        sm.flush()

        val path = sm.getSessionFile()!!
        // Append a torn line to verify lazy scanner falls back cleanly and isolates it without losing prior entries
        fs.appendText(path, "{\"type\":\"message\",\"id\":\"torn\",\"parentId\":null,\"message\":{\"role\":\"user\",\"content\":truncated\n")

        val reopened = SessionManager.open(path, "/repo", "/repo/.sessions", fs)
        assertEquals("Lazy Session", reopened.getSessionName())
        assertEquals("checkpoint", reopened.getLabel(afterUser))

        val ctx = reopened.buildSessionContext()
        assertTrue(ctx.hasThinkingLevelChange)
        assertEquals("high", ctx.thinkingLevel)
        assertEquals("agy-cli", ctx.model?.provider)
        assertEquals("gemini-4-neon", ctx.model?.modelId)
        // Compaction summary + kept entries (52..59 = 16 messages) + after-compaction user message = 18 messages
        assertEquals(18, ctx.messages.size)

        val store = dev.pik.coding.runtime.SessionManagerCliBindingStore { reopened }
        assertEquals("t-final", store.findLatestBindingOnBranch("agy-cli")?.lastTurnId)
        assertNotNull(reopened.getEntry(branchPointId!!))
        assertEquals(reopened.getEntries().size, sm.getEntries().size)
        assertTrue(reopened.getTree().isNotEmpty())

        // Flush rewrites torn line cleanly as opaque JSON and preserves all lazy entries verbatim
        reopened.flush()
        val reopened2 = SessionManager.open(path, "/repo", "/repo/.sessions", fs)
        assertEquals(reopened.getEntries().size, reopened2.getEntries().size)
        assertEquals(ctx.messages.size, reopened2.buildSessionContext().messages.size)
    }

    @Test
    fun editDiffSimdAndToolRenderersZeroStringWordDiffPreserveExactOutputs() {
        // 1. EditDiff.generateUnifiedDiff edge cases
        val base = (1..200).joinToString("\n") { "val item_$it = $it" } + "\n"
        val edited = base.replace("val item_100 = 100", "val item_100 = 999")
        val diff = dev.pik.coding.tools.generateUnifiedDiff("App.kt", base, edited, contextLines = 3)
        assertTrue("--- a/App.kt" in diff && "+++ b/App.kt" in diff)
        assertTrue("@@ -97,7 +97,7 @@" in diff, "Unexpected hunk header:\n$diff")
        assertTrue("-val item_100 = 100" in diff && "+val item_100 = 999" in diff)

        val sameDiff = dev.pik.coding.tools.generateUnifiedDiff("App.kt", "a\nb\nc", "a\nb\nc", contextLines = 2)
        assertTrue("@@ -2,2 +2,2 @@" in sameDiff && " b" in sameDiff && " c" in sameDiff)

        // 2. ToolRenderers zero-String word-level inline diff matches expected visible content and highlights changes
        val colored = ToolRenderers.renderInlineColoredDiff(diff, maxLines = null)
        val plain = stripAnsi(colored)
        assertTrue("-val item_100 = 100" in plain && "+val item_100 = 999" in plain)
        assertTrue("\u001B[" in colored, "Expected ANSI inline highlight sequences")
    }

    @Test
    fun rpcModePrewarmsActiveAgyBackendWithModelAndThinkingBeforeRefreshingModels() = runTest {
        val eventsOrder = mutableListOf<String>()
        var prewarmedModelId: String? = null
        var prewarmedThinking: ThinkingLevel? = null
        val doneSignal = CompletableDeferred<Unit>()

        val agyDriver = object : CliDriver {
            override val providerId: String = KnownProvider.AGY_CLI
            override val api: String = KnownApi.CLI_AGY
            override val capabilities: RuntimeCapabilities = RuntimeCapabilities.LOCAL_DEFAULT
            override suspend fun probeStatus(config: SingleCliBackendConfig) =
                CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/agy", "1.6.4", "agy-acp")
            override suspend fun prewarm(
                cwd: String,
                config: SingleCliBackendConfig,
                envPolicy: dev.pik.cli.config.CliEnvPolicy,
                permissionPolicy: dev.pik.cli.config.CliPermissionPolicy,
                projectTrusted: Boolean,
                explicitSystemPrompt: String?,
                appendSystemPrompt: List<String>,
                mcpMode: dev.pik.cli.config.CliMcpMode,
                forwardedMcpServers: List<dev.pik.cli.driver.CliMcpServerSpec>,
                debugLogSink: ((direction: String, line: String) -> Unit)?,
                initialModelId: String?,
                initialThinkingLevel: ThinkingLevel,
            ): Boolean {
                eventsOrder += "prewarm"
                prewarmedModelId = initialModelId
                prewarmedThinking = initialThinkingLevel
                return true
            }
            override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                eventsOrder += "discover"
                doneSignal.complete(Unit)
                return listOf(
                    Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
                )
            }
            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: AgentEventSink,
                onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
            ) = CliTurnOutcome(emptyList(), null, "agy-acp")
            override fun loginCommand(config: SingleCliBackendConfig) = "agy" to listOf("login")
        }

        val fs = InMemoryFileSystem()
        val cliRegistry = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            executableResolver = { cmd, _ -> if (cmd == "agy") "/bin/agy" else null },
            fileFingerprintProvider = { "1|1" },
            authMetadataFingerprintProvider = { "a:1" },
            platformSupported = { true },
            initialDrivers = listOf(agyDriver),
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                cliBackend = "agy",
                thinkingLevel = ThinkingLevel.HIGH,
                cliBackendRegistry = cliRegistry,
                trustProjectConfig = true,
                sessionManager = SessionManager.inMemory("/repo", fs),
                fs = fs,
            ),
        )
        val inCh = Channel<String>(Channel.UNLIMITED)
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { inCh.receiveCatching().getOrNull() },
                writeLine = {},
                refreshCliModelsOnStart = true,
            )
        }
        doneSignal.await()
        assertEquals(listOf("prewarm", "discover"), eventsOrder, "RpcMode must prewarm active CLI backend before refreshing models")
        assertEquals("default", prewarmedModelId)
        assertEquals(ThinkingLevel.HIGH, prewarmedThinking)

        inCh.close()
        rpcJob.join()
        session.close()
    }
}
