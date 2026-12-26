package dev.pi.coding

import dev.pi.agent.AgentEventSink
import dev.pi.agent.AgentMessage
import dev.pi.agent.RuntimeCapabilities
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
import dev.pi.ai.model.Usage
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
import dev.pi.coding.cli.AuthTerminal
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.cli.runAuthCli
import dev.pi.coding.cli.runCliBackendCli
import dev.pi.coding.extensions.ExtensionUiContext
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.runtime.ExtensionUiCliApprovalHandler
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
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

        // Turn 1: Cold start on codex-cli
        session.prompt("First question")
        assertEquals(1, codexDriver.recordedRequests.size)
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
}
