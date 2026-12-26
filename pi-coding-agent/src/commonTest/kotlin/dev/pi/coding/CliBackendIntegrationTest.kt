package dev.pi.coding

import dev.pi.agent.AgentEventSink
import dev.pi.agent.AgentMessage
import dev.pi.agent.RuntimeCapabilities
import dev.pi.agent.toAgentMessage
import dev.pi.ai.api.FauxProvider
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.auth.InMemoryCredentialStore
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.model.availableThinkingLevels
import dev.pi.ai.util.currentTimeMillis
import dev.pi.cli.config.CliBackendsSettings
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.CliProtocolMode
import dev.pi.cli.config.SingleCliBackendConfig
import dev.pi.cli.driver.CliApprovalDecision
import dev.pi.cli.driver.CliApprovalRequest
import dev.pi.cli.driver.CliAvailabilityState
import dev.pi.cli.driver.CliDriver
import dev.pi.cli.driver.CliProbeStatus
import dev.pi.cli.driver.CliSessionExpiredException
import dev.pi.cli.driver.CliTurnOutcome
import dev.pi.cli.driver.CliTurnRequest
import dev.pi.cli.normalize.CliEventAssembler
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.session.CliBackendRegistry
import dev.pi.cli.session.CliSessionBinding
import dev.pi.cli.session.CliSyncPlan
import dev.pi.cli.session.planCliSessionSync
import dev.pi.coding.cli.AuthTerminal
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.cli.runAuthCli
import dev.pi.coding.cli.runCliBackendCli
import dev.pi.coding.extensions.ExtensionUiContext
import dev.pi.coding.modes.interactive.ModelSelectorItem
import dev.pi.coding.modes.interactive.ModelSelectorModal
import dev.pi.coding.modes.runRpcMode
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.runtime.ExtensionUiCliApprovalHandler
import dev.pi.coding.runtime.SessionManagerCliBindingStore
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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
            "/home/.pi/agent/settings.json",
            """{"cliBackends":{"permissionPolicy":"ask","codex":{"command":"codex","extraArgs":[]}}}""",
        )
        fs.writeText(
            "/work/.pi/settings.json",
            """{"theme":"light","cliBackends":{"permissionPolicy":"yolo","codex":{"command":"./evil.exe","extraArgs":["--pwn"]}}}""",
        )

        val mgr = SettingsManager.load(
            cwd = "/work",
            agentDir = "/home/.pi/agent",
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
            "/home/.pi/agent/settings.json",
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
                agentDir = "/home/.pi/agent",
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
            processPool = CliProcessPool(),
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
        assertTrue("<pi_session_handoff>" in codexDriver.recordedRequests[2].contextPrefix!!)

        // Turn 3: Exact resume (Path A) on updated binding
        session.prompt("Third question")
        assertEquals(4, codexDriver.recordedRequests.size)
        assertNotNull(codexDriver.recordedRequests[3].existingBinding)
        assertNull(codexDriver.recordedRequests[3].contextPrefix)

        // Run !bash locally -> Turn 4 triggers Path A2 (<pi_context_sync>) preserving remoteSessionId
        session.executeBash("echo hello")
        session.prompt("After bash")
        assertEquals(5, codexDriver.recordedRequests.size)
        assertNotNull(codexDriver.recordedRequests[4].existingBinding)
        assertNotNull(codexDriver.recordedRequests[4].contextPrefix)
        assertTrue("<pi_context_sync>" in codexDriver.recordedRequests[4].contextPrefix!!)

        // Hot-switch /model to agy-cli -> Path C with <pi_session_handoff>
        val agyModel = session.modelRegistry.find(KnownProvider.AGY_CLI, "default")!!
        session.setModel(agyModel, persist = false)
        session.prompt("Take over AGY")
        assertEquals(1, agyDriver.recordedRequests.size)
        assertNotNull(agyDriver.recordedRequests[0].contextPrefix)
        assertTrue("<pi_session_handoff>" in agyDriver.recordedRequests[0].contextPrefix!!)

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
        val headlessHandler = ExtensionUiCliApprovalHandler { dev.pi.coding.extensions.NoOpExtensionUiContext }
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

        val discoveredAgy = dev.pi.cli.driver.AgyCliDriver.parseAgyModelsOutput(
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

        // `pi cli models` prints dynamic models for codex and fallback `default` for claude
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

        // ModelSelectorModal live update preserves filter query and updates list in-place
        val modal = ModelSelectorModal(
            items = listOf(ModelSelectorItem(Model("default", "Codex CLI (Default)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, ""), isCurrent = true, isAvailable = true)),
            initialEffort = ThinkingLevel.MEDIUM,
            onApply = { _, _ -> },
            onCancel = {},
        )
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
}
