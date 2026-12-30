package dev.pik.coding.loop

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentEventSink
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.PikSettings
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LoopSessionDebugTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    @Test
    fun settingsManagerPersistsAndToleratesLoopDebugSessionParams() {
        val fs = InMemoryFileSystem("/work")
        val sm = SettingsManager.load("/work", "/agent", fs)
        assertFalse(sm.getLoopDebugSessionParams())

        sm.setLoopDebugSessionParams(true)
        sm.saveGlobal()
        val reloadedOn = SettingsManager.load("/work", "/agent", fs)
        assertTrue(reloadedOn.getLoopDebugSessionParams())

        reloadedOn.setLoopDebugSessionParams(false)
        reloadedOn.saveGlobal()
        val reloadedOff = SettingsManager.load("/work", "/agent", fs)
        assertFalse(reloadedOff.getLoopDebugSessionParams())

        // Invalid JSON value degrades gracefully to false without discarding other fields
        fs.writeText(
            "/agent/settings.json",
            """{"loopDebugSessionParams":"invalid-bool","expandTools":true}""",
        )
        val tolerant = SettingsManager.load("/work", "/agent", fs)
        assertFalse(tolerant.getLoopDebugSessionParams())
        assertTrue(tolerant.getExpandTools())
        assertTrue(tolerant.loadWarnings.any { "loopDebugSessionParams" in it })
    }

    @Test
    fun redactExtraArgsMasksSensitiveTokensAndValues() {
        val raw = listOf(
            "--model", "claude-sonnet",
            "--api-key", "sk-super-secret",
            "--auth-token=tok-abc-123",
            "--password=my-pass",
            "--verbose",
        )
        val redacted = LoopSessionDebugFormatter.redactExtraArgs(raw)
        assertEquals(
            listOf(
                "--model", "claude-sonnet",
                "--api-key", "<redacted>",
                "--auth-token=<redacted>",
                "--password=<redacted>",
                "--verbose",
            ),
            redacted,
        )
    }

    @Test
    fun orchestratorZeroArtifactsWhenDisabledAndCapturesFullFreshSessionParamsWhenEnabled() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/AGENTS.md", "# Repo Rules\nAlways write clean Kotlin.\n")

        val testModel = BuiltInModels.all.first()
        val plan = LoopPlan(
            id = "debug-fresh-plan",
            name = "Debug Fresh Plan",
            goal = "Verify step session debug capture",
            roles = mapOf(
                "worker" to RoleSpec(
                    id = "worker",
                    description = "Coder role",
                    systemPrompt = "You are a specialized loop worker.",
                    appendSystemPrompt = listOf("Keep responses concise."),
                    thinkingLevel = ThinkingLevel.LOW,
                    toolNames = listOf("read", "edit"),
                ),
            ),
            root = LoopNode.Repeat(
                id = "loop",
                stopWhen = StopCondition.VerdictEquals("DONE"),
                guardrails = LoopGuardrails(maxIterations = 4, noProgressLimit = 0),
                body = LoopNode.Step(
                    id = "work",
                    roleId = "worker",
                    promptTemplate = "Execute iteration task.",
                    sessionPolicy = SessionPolicy.Fresh,
                    readSlots = listOf("spec"),
                ),
            ),
            initialBlackboard = mapOf("spec" to "v1 design"),
            guardrails = LoopGuardrails(maxIterations = 4, maxTotalSteps = 4, noProgressLimit = 0),
        )

        // 1) Disabled: zero debug events, zero debug files/directories created
        var offStep = 0
        val offFaux = FauxProvider { model, _, _ ->
            offStep++
            val verdict = if (offStep >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"off-$offStep"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = offStep.toLong(),
            )
        }
        val offHost = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions-off",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = SettingsManager.inMemory(PikSettings(loopDebugSessionParams = false), fs),
            defaultModel = testModel,
            streamFn = { m, c, o -> offFaux.stream(m, c, o) },
            trustProjectConfig = true,
            enableMcp = false,
        )
        val offHandle = LoopOrchestrator.start(
            host = offHost,
            plan = plan,
            options = LoopStartOptions(runId = "run-off"),
            scope = this,
        )
        val offEvents = offHandle.eventFlow(replayLifecycle = true, includeSessionEvents = false).toList()
        val offFinal = offHandle.awaitCompletion()
        assertEquals(LoopRunStatus.COMPLETED, offFinal.status)
        assertTrue(offEvents.none { it is LoopEvent.StepSessionDebug })
        assertFalse(fs.exists(offHandle.store.debugDirPath), "Debug directory must not be created when disabled")
        offHost.close()

        // 2) Enabled: captures full params, fresh warm-shell reset mode, prompts, context files, and dumps .json/.md/.jsonl
        var onStep = 0
        val onFaux = FauxProvider { model, _, _ ->
            onStep++
            val verdict = if (onStep >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"on-$onStep"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 20, output = 10, totalTokens = 30),
                stopReason = StopReason.STOP,
                timestamp = onStep.toLong(),
            )
        }
        val onHost = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions-on",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = SettingsManager.inMemory(PikSettings(loopDebugSessionParams = true), fs),
            defaultModel = testModel,
            streamFn = { m, c, o -> onFaux.stream(m, c, o) },
            trustProjectConfig = true,
            enableMcp = false,
        )
        val onHandle = LoopOrchestrator.start(
            host = onHost,
            plan = plan,
            options = LoopStartOptions(runId = "run-on"),
            scope = this,
        )
        val onEvents = onHandle.eventFlow(replayLifecycle = true, includeSessionEvents = false).toList()
        val onFinal = onHandle.awaitCompletion()
        assertEquals(LoopRunStatus.COMPLETED, onFinal.status)

        val debugEvents = onEvents.filterIsInstance<LoopEvent.StepSessionDebug>()
        assertEquals(2, debugEvents.size, "Expected 2 StepSessionDebug events for 2 steps")

        val first = debugEvents[0].snapshot
        val second = debugEvents[1].snapshot
        assertEquals(SessionAcquisitionMode.CREATED_NEW, first.acquisitionMode)
        assertEquals(SessionAcquisitionMode.FRESH_WARM_SHELL_RESET, second.acquisitionMode)
        assertNotEquals(first.sessionId, second.sessionId)
        assertEquals(first.sessionFile, second.parentSessionFile)
        assertEquals("fresh", first.sessionPolicy)
        assertEquals(testModel.provider, first.resolvedProvider)
        assertEquals(testModel.id, first.resolvedModelId)
        assertEquals(ThinkingLevel.LOW, first.requestedThinkingLevel)
        assertTrue("read" in first.effectiveToolNames && "edit" in first.effectiveToolNames)
        assertTrue("loop_handoff" in first.effectiveToolNames, "Extension tool loop_handoff must appear in effective tools")
        assertTrue(first.contextFiles.any { it.endsWith("AGENTS.md") })
        assertTrue("You are a specialized loop worker." in first.systemPrompt)
        assertTrue("Keep responses concise." in first.systemPrompt)
        assertTrue("Always write clean Kotlin." in first.systemPrompt)
        assertEquals(first.systemPrompt.length, first.systemPromptChars)
        assertTrue("<loop_goal>" in first.assembledPrompt)
        assertTrue("Execute iteration task." in first.assembledPrompt)
        assertEquals(first.assembledPrompt.length, first.stepPromptChars)
        assertEquals(listOf("spec"), first.blackboardKeys)
        assertFalse(first.hasPreviousHandoff)
        assertTrue(second.hasPreviousHandoff)
        assertEquals("work(CONTINUE)", second.previousHandoffFrom)

        // Verify persisted files (.json, .md, sessions.jsonl)
        val dumpJsonPath = assertNotNull(first.dumpFile)
        val dumpMdPath = assertNotNull(first.readableDumpFile)
        assertTrue(fs.exists(dumpJsonPath), "Pretty JSON dump must exist: $dumpJsonPath")
        assertTrue(fs.exists(dumpMdPath), "Readable Markdown dump must exist: $dumpMdPath")
        val decodedJson = PikAiJson.decodeFromString(LoopStepSessionDebugSnapshot.serializer(), fs.readText(dumpJsonPath))
        assertEquals(first, decodedJson)
        val mdText = fs.readText(dumpMdPath)
        assertTrue("## System Prompt" in mdText)
        assertTrue("## Assembled Step Prompt" in mdText)
        assertTrue("You are a specialized loop worker." in mdText)

        val storedList = onHandle.store.readStepSessionDebugSnapshots()
        assertEquals(2, storedList.size)
        assertEquals(first.stepRunId, storedList[0].stepRunId)
        assertEquals(second.stepRunId, storedList[1].stepRunId)
        onHost.close()
    }

    @Test
    fun orchestratorTracksReuseRoleRolloverAndSupportsDynamicMidRunToggle() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val settings = SettingsManager.inMemory(PikSettings(loopDebugSessionParams = true), fs)
        val testModel = BuiltInModels.all.first()

        // Part A: ReuseRole(maxStepsPerSession = 2) over 3 steps -> CREATED_NEW, REUSED_ROLE, REUSED_ROLE_ROLLED_OVER_MAX_STEPS
        var stepIdx = 0
        val faux = FauxProvider { model, _, _ ->
            stepIdx++
            val verdict = if (stepIdx >= 3) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"reuse-$stepIdx"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 15, output = 5, totalTokens = 20),
                stopReason = StopReason.STOP,
                timestamp = stepIdx.toLong(),
            )
        }
        val reusePlan = LoopPlan(
            id = "reuse-debug-plan",
            name = "Reuse Debug Plan",
            goal = "Test ReuseRole debug tracking",
            roles = mapOf("coder" to RoleSpec(id = "coder", noTools = true)),
            root = LoopNode.Repeat(
                id = "loop",
                stopWhen = StopCondition.VerdictEquals("DONE"),
                guardrails = LoopGuardrails(maxIterations = 5, noProgressLimit = 0),
                body = LoopNode.Step(
                    id = "code",
                    roleId = "coder",
                    sessionPolicy = SessionPolicy.ReuseRole(maxStepsPerSession = 2, maxContextRatio = 0.9),
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = 5, maxTotalSteps = 5, noProgressLimit = 0),
        )
        val host = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions-reuse",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = settings,
            defaultModel = testModel,
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            trustProjectConfig = true,
            enableMcp = false,
        )
        val handle = LoopOrchestrator.start(host, reusePlan, LoopStartOptions(runId = "run-reuse"), scope = this)
        val debugSnaps = handle.eventFlow(replayLifecycle = true, includeSessionEvents = false)
            .toList()
            .filterIsInstance<LoopEvent.StepSessionDebug>()
            .map { it.snapshot }
        assertEquals(LoopRunStatus.COMPLETED, handle.awaitCompletion().status)
        assertEquals(3, debugSnaps.size)
        assertEquals(SessionAcquisitionMode.CREATED_NEW, debugSnaps[0].acquisitionMode)
        assertEquals(1, debugSnaps[0].stepsOnCurrentSession)
        assertEquals(SessionAcquisitionMode.REUSED_ROLE, debugSnaps[1].acquisitionMode)
        assertEquals(2, debugSnaps[1].stepsOnCurrentSession)
        assertEquals(debugSnaps[0].sessionId, debugSnaps[1].sessionId)
        assertEquals(SessionAcquisitionMode.REUSED_ROLE_ROLLED_OVER_MAX_STEPS, debugSnaps[2].acquisitionMode)
        assertEquals(1, debugSnaps[2].stepsOnCurrentSession)
        assertNotEquals(debugSnaps[1].sessionId, debugSnaps[2].sessionId)
        assertEquals(debugSnaps[1].sessionFile, debugSnaps[2].parentSessionFile)
        host.close()

        // Part B: Dynamic hot-toggle mid-run (starts OFF, enabled during step 1 -> step 2 captures snapshot)
        settings.setLoopDebugSessionParams(false)
        var dynStep = 0
        val dynFaux = FauxProvider { model, _, _ ->
            dynStep++
            if (dynStep == 1) {
                settings.setLoopDebugSessionParams(true)
            }
            val verdict = if (dynStep >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"dyn-$dynStep"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = dynStep.toLong(),
            )
        }
        val dynHost = LoopRuntimeHost.create(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions-dyn",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = settings,
            defaultModel = testModel,
            streamFn = { m, c, o -> dynFaux.stream(m, c, o) },
            trustProjectConfig = true,
            enableMcp = false,
        )
        val dynHandle = LoopOrchestrator.start(dynHost, reusePlan, LoopStartOptions(runId = "run-dyn"), scope = this)
        val dynDebug = dynHandle.eventFlow(replayLifecycle = true, includeSessionEvents = false)
            .toList()
            .filterIsInstance<LoopEvent.StepSessionDebug>()
            .map { it.snapshot }
        assertEquals(LoopRunStatus.COMPLETED, dynHandle.awaitCompletion().status)
        assertEquals(1, dynDebug.size, "Hot-enabling setting during step 1 should capture step 2 only")
        assertEquals(2, dynDebug.single().iteration)
        dynHost.close()
    }

    @Test
    fun cliDebugSessionsFlagEmitsTextAndJsonDebugOutput() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val testModel = BuiltInModels.all.first()
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"cli done"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val config = LoopCliRunConfig(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            hostFactory = { trusted, _ ->
                LoopRuntimeHost.create(
                    cwd = "/repo",
                    agentDir = "/agent",
                    sessionDir = "/sessions",
                    fs = fs,
                    processExecutor = noopProc,
                    settingsManager = SettingsManager.inMemory(PikSettings(loopDebugSessionParams = false), fs),
                    defaultModel = testModel,
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    trustProjectConfig = trusted,
                    enableMcp = false,
                )
            },
        )

        val textOut = StringBuilder()
        val textErr = StringBuilder()
        val textCode = runLoopCli(
            args = listOf("self", "Test CLI debug", "--debug-sessions", "--run-id", "cli-dbg-text"),
            config = config,
            writeStdout = { textOut.append(it) },
            writeStderr = { textErr.append(it) },
        )
        assertEquals(0, textCode, "stderr: $textErr")
        assertTrue("[loop:debug:main]" in textOut.toString(), "Text CLI must print [loop:debug:main]:\n$textOut")
        assertTrue("dump=" in textOut.toString(), "Text CLI must include dump path:\n$textOut")

        val jsonOut = StringBuilder()
        val jsonErr = StringBuilder()
        val jsonCode = runLoopCli(
            args = listOf("self", "Test CLI JSON debug", "--debug-sessions", "--json", "--run-id", "cli-dbg-json"),
            config = config,
            writeStdout = { jsonOut.append(it) },
            writeStderr = { jsonErr.append(it) },
        )
        assertEquals(0, jsonCode, "stderr: $jsonErr")
        assertTrue(""""type":"loop_step_session_debug"""" in jsonOut.toString(), "JSON CLI must emit loop_step_session_debug:\n$jsonOut")
    }

    @Test
    fun interactiveModeSettingsToggleAndLoopDebugCommandsAndViewportsWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val sm = SettingsManager.load("/repo", "/agent", fs)
        assertFalse(sm.getLoopDebugSessionParams())

        var stepNum = 0
        val faux = FauxProvider { model, _, _ ->
            stepNum++
            val verdict = if (stepNum >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"tui dbg $stepNum"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 30, output = 10, totalTokens = 40),
                stopReason = StopReason.STOP,
                timestamp = stepNum.toLong(),
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                settingsManager = sm,
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )

        val terminal = VirtualTerminal(columns = 128, rows = 36)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                showInspector = true,
            ),
        )
        val uiJob = launch(Dispatchers.Default) { interactive.run() }

        withContext(Dispatchers.Default) {
            // Wait briefly for initial frame
            delay(60)
            // 1) Open /settings, verify "Loop session debug" is exposed, and toggle it ON directly via keyboard
            interactive.tui.withRenderLock {
                interactive.editor.setText("/settings")
            }
            terminal.sendInput("\r")
            delay(40)
            val settingsScreen = terminal.plainScreenText()
            assertTrue("Loop session debug" in settingsScreen, "/settings modal must expose 'Loop session debug':\n$settingsScreen")
            // Index 0 wraps to last item ("Loop session debug") on Up arrow, Enter cycles "off" -> "on"
            terminal.sendInput("\u001B[A")
            delay(20)
            terminal.sendInput("\r")
            delay(30)
            assertTrue(session.settingsManager.getLoopDebugSessionParams(), "Toggling in /settings must enable loopDebugSessionParams")
            assertTrue(SettingsManager.load("/repo", "/agent", fs).getLoopDebugSessionParams(), "Toggling in /settings must persist to settings.json")
            terminal.sendInput("\u001B") // Close settings modal
            delay(30)

            // 3) Run `/loop self` with debug enabled and wait for completion
            assertTrue(interactive.loopController.startFromSpec("self", "Debug TUI loop params"))
            withTimeout(10_000L) {
                while (interactive.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                    delay(25)
                }
            }
            delay(60)
            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }

            val captured = interactive.loopController.recentDebugSnapshots()
            assertEquals(2, captured.size, "TUI controller must capture both step debug snapshots")

            val overviewScreen = terminal.plainScreenText()
            assertTrue("[DBG]" in overviewScreen, "Lane bar must show [DBG] badge:\n$overviewScreen")
            assertTrue("Session Debug (ON" in overviewScreen, "Overview must render Session Debug section:\n$overviewScreen")
            assertTrue("debug: on" in overviewScreen, "Inspector panel must show debug: on:\n$overviewScreen")

            // 4) Switch to track #1 and verify compact debug lines appear in LoopTrackViewportComponent
            assertTrue(interactive.loopController.focusTrack("1"))
            delay(40)
            interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
            val trackScreen = terminal.plainScreenText()
            assertTrue("[debug] acq=" in trackScreen, "Track viewport must render [debug] lines:\n$trackScreen")
            assertTrue("prompt: sys=" in trackScreen, "Track viewport must render prompt metrics:\n$trackScreen")

            // 5) Inspect via `/loop debug list`, `/loop debug 1`, `/loop debug latest`, and turn OFF
            interactive.loopController.handleSlashCommand("debug list")
            interactive.loopController.handleSlashCommand("debug 1")
            interactive.loopController.handleSlashCommand("debug latest")
            interactive.loopController.handleSlashCommand("debug off")
            assertFalse(session.settingsManager.getLoopDebugSessionParams())
            assertFalse(SettingsManager.load("/repo", "/agent", fs).getLoopDebugSessionParams())
        }

        interactive.requestExit(0)
        uiJob.join()
        session.close()
    }

    @Test
    fun cliBackendSessionDebugCapturesEffectiveCliParamsRedactsSecretsAndWritesWireLog() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val cliModel = Model(
            id = "claude-sonnet-4-6",
            name = "Claude CLI Sonnet",
            api = KnownApi.CLI_CLAUDE,
            provider = KnownProvider.CLAUDE_CLI,
            baseUrl = "",
            reasoning = true,
            contextWindow = 200_000,
            maxTokens = 8_192,
        )
        val modelRegistry = ModelRegistry().apply { register(cliModel) }
        val settings = SettingsManager.inMemory(
            PikSettings(
                loopDebugSessionParams = true,
                cliBackends = CliBackendsSettings(
                    permissionPolicy = CliPermissionPolicy.YOLO,
                    envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                    mcpMode = CliMcpMode.MERGE_PI,
                    claude = SingleCliBackendConfig(
                        command = "claude",
                        protocol = CliProtocolMode.STREAM_JSON,
                        extraArgs = listOf("--api-key", "super-secret-value", "--verbose"),
                        extraEnv = mapOf("ANTHROPIC_PRIVATE_KEY" to "never-leak-env-secret"),
                        disallowedTools = listOf("WebFetch"),
                        sandbox = true,
                    ),
                ),
            ),
            fs,
        )

        var sawDebugSinkOnTurn = false
        val fakeDriver = object : CliDriver {
            override val providerId: String = KnownProvider.CLAUDE_CLI
            override val api: String = KnownApi.CLI_CLAUDE
            override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
                executesToolsExternally = true,
                managesOwnCompaction = true,
            )

            override suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus =
                CliProbeStatus(providerId = providerId, state = CliAvailabilityState.READY)

            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: AgentEventSink,
                onLiveSteerSink: ((suspend (dev.pik.agent.AgentMessage) -> Boolean)?) -> Unit,
            ): CliTurnOutcome {
                sawDebugSinkOnTurn = request.debugLogSink != null
                request.debugLogSink?.invoke("->", """{"type":"user","text":"hello"}""")
                request.debugLogSink?.invoke("<-", """{"type":"result","ok":true}""")
                val assistant = AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"cli audited"}</pik_loop_result>""")),
                    api = request.model.api,
                    provider = request.model.provider,
                    model = request.model.id,
                    usage = Usage(input = 10, output = 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                ).toAgentMessage()
                emit(AgentEvent.MessageEnd(assistant))
                return CliTurnOutcome(
                    messages = listOf(assistant),
                    remoteSessionId = "remote-sess-99",
                    protocol = "stream-json",
                )
            }

            override fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>> = "claude" to listOf("login")
        }

        val cliReg = CliBackendRegistry(initialDrivers = listOf(fakeDriver), discoveryCachePath = null)
        val host = LoopRuntimeHost(
            baseCwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            settingsManager = settings,
            modelRegistry = modelRegistry,
            authManager = null,
            apiRegistry = null,
            streamFn = null,
            mcpManager = null,
            forwardedMcpServers = emptyList(),
            cliBackendRegistry = cliReg,
            defaultModel = cliModel,
            projectTrusted = true,
            persistSessions = true,
        )
        val store = LoopLedgerStore.forRun(
            runId = "cli-debug-run",
            cwd = "/repo",
            fs = fs,
            agentDir = "/agent",
            sessionDir = "/sessions",
        )
        val trackMgr = TrackSessionManager(
            trackId = "auditor",
            host = host,
            trackCliRegistry = cliReg,
            trackSessionsDir = fs.resolve(store.runDir, "sessions/auditor"),
        )
        val role = RoleSpec(
            id = "auditor",
            description = "Read-only CLI auditor",
            systemPrompt = "Audit performance hotspots",
            cliBackend = KnownProvider.CLAUDE_CLI,
            modelSpec = "${KnownProvider.CLAUDE_CLI}/${cliModel.id}",
            readOnly = true,
            thinkingLevel = ThinkingLevel.MEDIUM,
        )
        val step = LoopNode.Step(id = "audit", roleId = "auditor")
        val acquired = trackMgr.acquireForStep(
            runId = "cli-debug-run",
            stepRunId = "sr-cli-1",
            step = step,
            role = role,
            effectiveCwd = "/repo",
            forceReadOnly = false,
            previousTrackSessionFile = null,
            cliWireLogFile = store.debugCliWireLogPath,
        ) { emptyMap() }

        val assembled = AssembledStepPrompt(text = "Audit repository", deliveredMailIds = emptyList())
        val rawSnap = LoopSessionDebugFormatter.buildSnapshot(
            runId = "cli-debug-run",
            stepRunId = "sr-cli-1",
            trackId = "auditor",
            nodePath = "root/audit",
            step = step,
            role = role,
            iteration = 1,
            attempt = 1,
            maxAttempts = 1,
            timestampMs = 1_000L,
            workspace = AllocatedWorkspace("auditor", "/repo", readOnly = false),
            serializedWorkspaceLock = false,
            projectTrusted = true,
            stepTimeoutMs = 60_000L,
            wasInterruptedPreviously = false,
            acquired = acquired,
            cliSettings = settings.getCliBackendsSettings(),
            assembledPrompt = assembled,
            handoffFilePath = null,
            previousHandoff = null,
            blackboard = emptyMap(),
            peekedMailCount = 0,
            pendingDirectivesCount = 0,
            gitSummary = null,
        )
        val persisted = store.saveStepSessionDebug(rawSnap)

        acquired.session.prompt(assembled.text)
        trackMgr.releaseAfterStep(acquired, step, role, "/repo", forceReadOnly = false)

        assertTrue(sawDebugSinkOnTurn, "CliTurnRunner must receive active debugLogSink when debug is enabled")
        assertTrue(persisted.isCliBackend)
        assertTrue(persisted.executesToolsExternally)
        assertEquals("claude", persisted.cliCommand)
        assertEquals(CliProtocolMode.STREAM_JSON, persisted.cliProtocol)
        assertEquals(CliPermissionPolicy.PLAN, persisted.cliEffectivePermission, "readOnly role must clamp CLI permission to PLAN")
        assertEquals(CliEnvPolicy.SUBSCRIPTION_ONLY, persisted.cliEnvPolicy)
        assertEquals(CliMcpMode.MERGE_PI, persisted.cliMcpMode)
        assertEquals(true, persisted.cliSandbox)
        assertEquals(listOf("--api-key", "<redacted>", "--verbose"), persisted.cliExtraArgs)
        assertEquals(listOf("ANTHROPIC_PRIVATE_KEY"), persisted.cliExtraEnvKeys)
        assertEquals(listOf("WebFetch"), persisted.cliDisallowedTools)
        assertEquals(store.debugCliWireLogPath, persisted.cliWireLogFile)
        assertEquals("Audit performance hotspots", persisted.systemPrompt, "CLI debug snapshot must report actual CLI wire systemPrompt, not Pi local AGENTS.md prompt")
        assertEquals("Audit performance hotspots".length, persisted.systemPromptChars)

        // Ensure secrets never appear in JSON or Markdown dumps
        val jsonDump = fs.readText(assertNotNull(persisted.dumpFile))
        val mdDump = fs.readText(assertNotNull(persisted.readableDumpFile))
        assertFalse("super-secret-value" in jsonDump || "super-secret-value" in mdDump)
        assertFalse("never-leak-env-secret" in jsonDump || "never-leak-env-secret" in mdDump)

        // Ensure CLI wire log received timestamped + step-tagged frames
        assertTrue(fs.exists(store.debugCliWireLogPath), "CLI wire log must be written to ${store.debugCliWireLogPath}")
        val wireText = fs.readText(store.debugCliWireLogPath)
        assertTrue("[auditor/audit#sr-cli-1]" in wireText, "Wire log must include step tag:\n$wireText")
        assertTrue("""-> {"type":"user","text":"hello"}""" in wireText)
        assertTrue("""<- {"type":"result","ok":true}""" in wireText)

        // After releaseAfterStep(), sink must be deactivated (no debugLogSink leaked on subsequent disabled step)
        sawDebugSinkOnTurn = false
        val secondAcquired = trackMgr.acquireForStep(
            runId = "cli-debug-run",
            stepRunId = "sr-cli-2",
            step = step,
            role = role,
            effectiveCwd = "/repo",
            forceReadOnly = false,
            previousTrackSessionFile = null,
            cliWireLogFile = null,
        ) { emptyMap() }
        secondAcquired.session.prompt("Second turn with debug off")
        trackMgr.releaseAfterStep(secondAcquired, step, role, "/repo", forceReadOnly = false)
        assertFalse(sawDebugSinkOnTurn, "Disabled step must pass null debugLogSink to CliTurnRunner (zero overhead)")

        trackMgr.closeAll()
        host.close()
    }
}
