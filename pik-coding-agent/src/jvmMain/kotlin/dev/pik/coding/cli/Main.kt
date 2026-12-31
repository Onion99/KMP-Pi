package dev.pik.coding.cli

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.auth.AuthCheckStatus
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.defaultCredentialStore
import dev.pik.ai.auth.openBrowserUrl
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.model.isCliProvider
import dev.pik.ai.util.contentText
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.resolveEarlyLanguageSetting
import dev.pik.coding.loop.LoopCliRunConfig
import dev.pik.coding.loop.LoopOrchestrator
import dev.pik.coding.loop.LoopPlanLoader
import dev.pik.coding.loop.LoopRuntimeHost
import dev.pik.coding.loop.LoopStartOptions
import dev.pik.coding.loop.formatLoopCliHelp
import dev.pik.coding.loop.runLoopCli
import dev.pik.coding.loop.streamLoopHandleOutput
import dev.pik.coding.mcp.formatMcpCliHelp
import dev.pik.coding.mcp.runMcpCli
import dev.pik.coding.modes.PrintModeOptions
import dev.pik.coding.modes.PrintOutputMode
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.runPrintMode
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.currentWorkingDir
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.DEFAULT_MAX_IMAGE_READ_BYTES
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.ModelsConfigLoader
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.TrustStatus
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.sdk.createCodingAgentAuthManager
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.exportSessionToHtml
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.createSystemTerminal
import dev.pik.tui.core.isJvmInteractiveTty
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.system.exitProcess

private const val MAX_CLI_TEXT_FILE_BYTES: Long = 2L * 1024L * 1024L
private const val MAX_CLI_IMAGE_FILE_BYTES: Long = 10L * 1024L * 1024L
private const val MAX_PIPED_STDIN_BYTES: Int = 2 * 1024 * 1024

public fun main(args: Array<String>) {
    val argList = args.toList()
    val code = runCliFastOrNull(argList) ?: runBlocking { runCli(argList) }
    System.out.flush()
    System.err.flush()
    exitProcess(code)
}

private fun applyEarlyCliLanguage(
    explicitLang: String?,
    agentDir: String?,
) {
    if (!explicitLang.isNullOrBlank()) {
        PikI18n.applySetting(explicitLang)
        return
    }
    val fs = defaultFileSystem()
    val setting = resolveEarlyLanguageSetting(
        explicitLang = null,
        agentDir = agentDir,
        fs = fs,
        fallbackLoader = {
            SettingsManager.load(
                cwd = currentWorkingDir(),
                agentDir = agentDir,
                fs = fs,
                includeProjectSettings = false,
            ).getLanguage()
        },
    )
    PikI18n.applySetting(setting)
}

private fun isSubcommandHelpInvocation(subArgs: List<String>): Boolean {
    val first = subArgs.firstOrNull()?.lowercase()
    return first == null || first == "help" || first == "-h" || first == "--help"
}

/**
 * Synchronous zero-overhead fast path for `--version`, `--help`, and subcommand `help` invocations.
 * Executed directly in [main] before starting `kotlinx.coroutines` (`runBlocking`), and avoids
 * touching `SettingsManager`, `kotlinx.serialization`, `AuthManager`, or `ModelRegistry` unless
 * malformed `settings.json` requires the safe fallback loader.
 */
public fun runCliFastOrNull(args: List<String>): Int? {
    val dispatch = extractSubcommandDispatch(args)
    return tryRunFastCliPath(dispatch, args)
}

private fun tryRunFastCliPath(dispatch: SubcommandDispatch, args: List<String>): Int? {
    val sub = dispatch.subcommand
    if (sub != null) {
        if (dispatch.errors.isNotEmpty()) {
            for (err in dispatch.errors) System.err.println("Error: $err")
            return 1
        }
        if (isSubcommandHelpInvocation(dispatch.subcommandArgs)) {
            applyEarlyCliLanguage(explicitLang = dispatch.language, agentDir = dispatch.agentDir)
            val helpText = when (sub) {
                "auth" -> formatAuthHelp()
                "cli" -> formatCliBackendHelp()
                "mcp" -> formatMcpCliHelp()
                "loop" -> formatLoopCliHelp()
                else -> formatCliHelp()
            }
            println(helpText)
            return 0
        }
        return null
    }

    val parsed = parseCliArgs(args)
    if (parsed.errors.isNotEmpty()) {
        for (err in parsed.errors) System.err.println("Error: $err")
        return 1
    }
    if (parsed.version) {
        println("pik $PIK_VERSION")
        return 0
    }
    if (parsed.help) {
        applyEarlyCliLanguage(explicitLang = parsed.language, agentDir = parsed.agentDir)
        println(formatCliHelp())
        return 0
    }
    return null
}

@OptIn(ExperimentalEncodingApi::class)
public suspend fun runCli(args: List<String>): Int {
    val dispatch = extractSubcommandDispatch(args)
    tryRunFastCliPath(dispatch, args)?.let { return it }

    val firstSub = dispatch.subcommand
    val subcommandAgentDir = dispatch.agentDir
    val subcommandArgs = dispatch.subcommandArgs

    if (firstSub == "cli") {
        val fs = defaultFileSystem()
        val cwd = currentWorkingDir()
        val loadedSettings = SettingsManager.load(
            cwd = cwd,
            agentDir = subcommandAgentDir,
            fs = fs,
            includeProjectSettings = false,
        )
        PikI18n.applySetting(dispatch.language ?: loadedSettings.getLanguage())
        val cliSettings = loadedSettings.getCliBackendsSettings()
        val cliRegistry = CliBackendRegistry(
            discoveryCachePath = fs.resolve(resolveAgentDir(subcommandAgentDir, fs), "cli-discovery-cache.json"),
        )
        return try {
            runCliBackendCli(
                args = subcommandArgs,
                registry = cliRegistry,
                settings = cliSettings,
                terminal = JvmAuthTerminal(),
                cwd = cwd,
            )
        } finally {
            cliRegistry.closeAll()
        }
    }

    if (firstSub == "auth") {
        val authManager = createCodingAgentAuthManager(agentDir = subcommandAgentDir)
        val fs = defaultFileSystem()
        val cwd = currentWorkingDir()
        val loadedSettings = SettingsManager.load(
            cwd = cwd,
            agentDir = subcommandAgentDir,
            fs = fs,
            includeProjectSettings = false,
        )
        PikI18n.applySetting(dispatch.language ?: loadedSettings.getLanguage())
        val reg = ModelRegistry()
        val customLoaded = ModelsConfigLoader.load(
            cwd = cwd,
            agentDir = subcommandAgentDir,
            includeProjectConfig = false,
            fs = fs,
        )
        ModelsConfigLoader.applyTo(reg, customLoaded)
        val cliSettings = loadedSettings.getCliBackendsSettings()
        val cliRegistry = CliBackendRegistry(
            discoveryCachePath = fs.resolve(resolveAgentDir(subcommandAgentDir, fs), "cli-discovery-cache.json"),
        )
        return try {
            runAuthCli(
                args = subcommandArgs,
                authManager = authManager,
                modelRegistry = reg,
                terminal = JvmAuthTerminal(),
                cwd = cwd,
                agentDir = subcommandAgentDir,
                fs = fs,
                cliBackendRegistry = cliRegistry,
                cliSettings = cliSettings,
            )
        } finally {
            cliRegistry.closeAll()
        }
    }
    if (firstSub == "mcp") {
        applyEarlyCliLanguage(explicitLang = dispatch.language, agentDir = subcommandAgentDir)
        val authManager = createCodingAgentAuthManager(agentDir = subcommandAgentDir)
        return runMcpCli(
            args = subcommandArgs,
            cwd = currentWorkingDir(),
            agentDir = subcommandAgentDir,
            fs = defaultFileSystem(),
            authManager = authManager,
            terminal = JvmAuthTerminal(),
        )
    }
    if (firstSub == "loop") {
        applyEarlyCliLanguage(explicitLang = dispatch.language, agentDir = subcommandAgentDir)
        val fs = defaultFileSystem()
        val cwd = currentWorkingDir()
        val stdoutBuf = java.io.BufferedOutputStream(System.out, 32_768)
        var lastFlushNs = System.nanoTime()
        var bufferedBytes = 0
        return try {
            runLoopCli(
                args = subcommandArgs,
                config = LoopCliRunConfig(
                    cwd = cwd,
                    agentDir = subcommandAgentDir,
                    fs = fs,
                    onRegisterShutdown = { onShutdown ->
                        val ran = java.util.concurrent.atomic.AtomicBoolean(false)
                        val hook = Thread({
                            if (ran.compareAndSet(false, true)) {
                                runCatching {
                                    runBlocking {
                                        withTimeoutOrNull(5_000L) { onShutdown() }
                                    }
                                }
                            }
                        }, "pik-loop-shutdown")
                        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
                        val unregister: () -> Unit = {
                            ran.set(true)
                            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
                        }
                        unregister
                    },
                ),
                writeStdout = { s ->
                    val bytes = s.toByteArray(StandardCharsets.UTF_8)
                    stdoutBuf.write(bytes)
                    bufferedBytes += bytes.size
                    val nowNs = System.nanoTime()
                    val isSessionDelta = s.startsWith("{\"type\":\"loop_step_session_event\"")
                    if (!isSessionDelta || bufferedBytes >= 8_192 || (nowNs - lastFlushNs) >= 8_000_000L) {
                        stdoutBuf.flush()
                        bufferedBytes = 0
                        lastFlushNs = nowNs
                    }
                },
                writeStderr = { s ->
                    System.err.print(s)
                    System.err.flush()
                },
            )
        } finally {
            runCatching { stdoutBuf.flush() }
        }
    }

    val parsed = parseCliArgs(args)
    applyEarlyCliLanguage(explicitLang = parsed.language, agentDir = parsed.agentDir)

    val fs = defaultFileSystem()
    val cwd = currentWorkingDir()
    val effectiveAuthManager = createCodingAgentAuthManager(agentDir = parsed.agentDir)

    if (parsed.listModels) {
        val reg = ModelRegistry()
        val customLoaded = ModelsConfigLoader.load(
            cwd = cwd,
            agentDir = parsed.agentDir,
            explicitPath = parsed.modelsPath,
            includeProjectConfig = parsed.trustProject ?: ProjectTrustStore(agentDir = parsed.agentDir, fs = fs).isTrusted(cwd),
            fs = fs,
        )
        ModelsConfigLoader.applyTo(reg, customLoaded)
        val cliSettings = SettingsManager.load(
            cwd = cwd,
            agentDir = parsed.agentDir,
            fs = fs,
            includeProjectSettings = false,
        ).getCliBackendsSettings()
        val cliRegistry = CliBackendRegistry(
            discoveryCachePath = fs.resolve(resolveAgentDir(parsed.agentDir, fs), "cli-discovery-cache.json"),
        )
        try {
            val (cliProbes, discoveredByProvider) = cliRegistry.probeAndDiscoverAll(cliSettings, forceRefresh = false)
            cliRegistry.syncModelsToRegistry(
                registry = reg,
                discoveredByProvider = discoveredByProvider,
                settings = cliSettings,
                preservedModels = customLoaded.models.filter { isCliProvider(it.provider) },
            )
            val statusByProvider = LinkedHashMap<String, dev.pik.ai.auth.AuthCheckResult>()
            for (m in reg.getAll()) {
                if (m.isCliBackend || isCliProvider(m.provider)) {
                    val probe = cliProbes[m.provider.lowercase()]
                    val isReady = probe?.isReady == true
                    val authMark = if (isReady) "*" else " "
                    val stateLabel = if (isReady) " [cli · sub]" else " [cli · ${probe?.state?.name?.lowercase() ?: "unavailable"}]"
                    println("[$authMark] ${m.provider}/${m.id} (${m.api}, ctx=${m.contextWindow})$stateLabel")
                } else {
                    val check = statusByProvider.getOrPut(m.provider) {
                        effectiveAuthManager.checkAuth(m.provider, refresh = false)
                    }
                    val isReady = check.status == AuthCheckStatus.READY || reg.isProviderAvailable(m.provider)
                    val authMark = if (isReady) "*" else " "
                    val authInfo = if (check.status == AuthCheckStatus.READY) " [${check.authType?.name?.lowercase() ?: "ok"}]" else ""
                    println("[$authMark] ${m.provider}/${m.id} (${m.api}, ctx=${m.contextWindow})$authInfo")
                }
            }
        } finally {
            cliRegistry.closeAll()
        }
        return 0
    }

    var sessionManager = try {
        when {
            parsed.noSession || parsed.demo -> SessionManager.inMemory(cwd, fs)
            parsed.session != null -> SessionManager.open(parsed.session, cwd, parsed.sessionDir, fs)
            parsed.resume -> resolveResumedSession(cwd, parsed.resumeQuery, parsed.sessionDir, parsed.agentDir, fs)
            parsed.continueRecent -> SessionManager.continueRecent(cwd, parsed.sessionDir, fs, agentDir = parsed.agentDir)
            else -> SessionManager.create(cwd, parsed.sessionDir, fs, agentDir = parsed.agentDir)
        }
    } catch (e: Exception) {
        System.err.println("Cannot open session: ${e.message}")
        return 1
    }

    if (!parsed.forkEntryId.isNullOrBlank()) {
        sessionManager = try {
            val target = sessionManager.getEntry(parsed.forkEntryId)
                ?: throw IllegalArgumentException("Entry not found: ${parsed.forkEntryId}")
            val parentId = target.parentId
            if (parentId != null) {
                sessionManager.createBranchedSession(parentId)
            } else {
                sessionManager.createEmptyBranchedSession()
            }
        } catch (e: Throwable) {
            System.err.println("Error: Failed to fork from entry '${parsed.forkEntryId}': ${e.message}")
            return 1
        }
    }

    if (!parsed.name.isNullOrBlank()) {
        sessionManager.appendSessionInfo(parsed.name)
    }

    if (!parsed.exportHtmlPath.isNullOrBlank()) {
        val html = exportSessionToHtml(sessionManager)
        val outPath = fs.resolve(cwd, parsed.exportHtmlPath)
        fs.writePrivateText(outPath, html)
        println(PikI18n.strings.cliExportedSession(sessionManager.getSessionId(), outPath))
        return 0
    }

    val demoModel = if (parsed.demo) createDemoModel() else null
    val demoStreamFn = if (parsed.demo) createDemoStreamFn() else null

    val isInteractiveTty = isJvmInteractiveTty()
    val trustStore = ProjectTrustStore(agentDir = parsed.agentDir, fs = fs)
    var trustProjectOverride: Boolean? = parsed.trustProject
    val projectConfigFiles = ProjectTrustStore.detectProjectConfigFiles(cwd, fs)
    if (
        trustProjectOverride == null &&
        trustStore.getStatus(cwd) == TrustStatus.UNDECIDED &&
        projectConfigFiles.isNotEmpty() &&
        (!parsed.noMcp || projectConfigFiles.any { it != ".pik/mcp.json" })
    ) {
        if (isInteractiveTty && parsed.mode != CliMode.RPC && parsed.mode != CliMode.JSON) {
            val fileList = projectConfigFiles.joinToString(", ")
            System.err.println(PikI18n.strings.cliProjectConfigDetected(cwd, fileList))
            System.err.print(PikI18n.strings.cliProjectTrustPrompt(fileList))
            System.err.flush()
            val answer = withContext(Dispatchers.IO) { System.console()?.readLine() }?.trim()?.lowercase().orEmpty()
            when (answer) {
                "a", "always" -> {
                    trustStore.trust(cwd)
                    trustProjectOverride = true
                }
                "y", "yes" -> {
                    trustProjectOverride = true
                }
                else -> {
                    trustProjectOverride = false
                }
            }
        }
    }

    val session = createAgentSession(
        CreateAgentSessionOptions(
            cwd = cwd,
            agentDir = parsed.agentDir,
            modelsConfigPath = parsed.modelsPath,
            model = demoModel,
            provider = parsed.provider,
            modelSpec = parsed.model,
            cliBackend = parsed.cliBackend,
            cliPermission = parsed.cliPermission,
            cliProtocol = parsed.cliProtocol,
            cliEnvPolicy = if (parsed.keepApiEnv) CliEnvPolicy.INHERIT else null,
            cliDebugLogPath = parsed.cliDebugLog,
            baseUrl = parsed.baseUrl,
            apiKey = parsed.apiKey,
            thinkingLevel = parsed.thinking,
            systemPrompt = parsed.systemPrompt,
            appendSystemPrompt = parsed.appendSystemPrompt,
            toolNames = parsed.tools ?: if (parsed.demo) listOf("ls", "read", "bash") else null,
            noTools = parsed.noTools,
            enableMcp = !parsed.noMcp && !parsed.noTools,
            trustProjectConfig = trustProjectOverride,
            sessionManager = sessionManager,
            authManager = effectiveAuthManager,
            streamFn = demoStreamFn,
            includeContextFiles = !parsed.noContextFiles,
            includeSkills = !parsed.noSkills,
            includePromptTemplates = !parsed.noPromptTemplates,
            fs = fs,
        ),
    )

    val activeLoopHandleRef = java.util.concurrent.atomic.AtomicReference<dev.pik.coding.loop.LoopRunHandle?>(null)
    val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    val shutdownHook = Thread({
        if (closed.compareAndSet(false, true)) {
            runCatching {
                runBlocking {
                    try {
                        withTimeoutOrNull(5_000L) {
                            activeLoopHandleRef.get()?.let { h ->
                                runCatching { h.stop("Interrupted by shutdown signal") }
                                runCatching { h.awaitCompletion() }
                            }
                            session.close()
                        }
                    } finally {
                        runCatching { session.dispose() }
                    }
                }
            }
        }
    }, "pik-session-shutdown")
    runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }

    return try {
        if (!parsed.theme.isNullOrBlank()) {
            session.settingsManager.setEphemeralTheme(parsed.theme)
        }
        if (!parsed.language.isNullOrBlank()) {
            session.settingsManager.setEphemeralLanguage(parsed.language)
            PikI18n.applySetting(parsed.language)
        } else {
            PikI18n.applySetting(session.settingsManager.getLanguage())
        }

        if (session.projectTrustBlockedMcp && parsed.mode != CliMode.RPC && parsed.mode != CliMode.JSON) {
            System.err.println(PikI18n.strings.cliUntrustedMcpWarning(cwd))
        }

        val effectiveMode = resolveEffectiveCliMode(parsed, isInteractiveTty = isInteractiveTty)
        if (effectiveMode != CliMode.TUI && effectiveMode != CliMode.RPC && effectiveMode != CliMode.JSON) {
            for (warn in session.settingsLoadWarnings) {
                System.err.println("Warning: $warn")
            }
            session.modelFallbackMessage?.let { msg ->
                System.err.println("Warning: $msg")
            }
        }
        when (effectiveMode) {
            CliMode.TUI -> {
                val (filePrefix, fileImages) = try {
                    loadFileArgs(cwd, parsed.fileArgs, fs)
                } catch (e: Throwable) {
                    System.err.println("Error loading file argument: ${e.message}")
                    return 1
                }
                val initial = buildString {
                    if (filePrefix.isNotEmpty()) append(filePrefix)
                    if (parsed.messages.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(parsed.messages.joinToString("\n"))
                    }
                }.ifBlank { null }
                val effectiveTuiMode = if (
                    resolveEffectiveTuiModeName(parsed, session.settingsManager.getTuiMode()) == "regular"
                ) {
                    TuiMode.REGULAR
                } else {
                    TuiMode.FULLSCREEN
                }
                val interactive = InteractiveMode(
                    session = session,
                    terminal = createSystemTerminal(),
                    options = InteractiveModeOptions(
                        tuiMode = effectiveTuiMode,
                        showThinking = session.settingsManager.getShowThinking(),
                        expandTools = session.settingsManager.getExpandTools(),
                        theme = parsed.theme,
                        language = parsed.language,
                        initialPrompt = initial,
                        initialImages = fileImages,
                        discoverCliModelsOnStart = !parsed.demo,
                        showInspector = session.settingsManager.getShowInspector(),
                        showHardwareCursor = session.settingsManager.getHardwareCursor(),
                        initialLoopSpec = parsed.loopSpec,
                        initialResumeLoopId = parsed.resumeLoopId,
                    ),
                )
                interactive.run()
            }
            CliMode.RPC -> {
                if (session.mcpManager != null) {
                    session.connectMcpServers()
                }
                val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
                val stdoutBuf = java.io.BufferedOutputStream(System.out, 32_768)
                runRpcMode(
                    session = session,
                    readLine = { withContext(Dispatchers.IO) { reader.readLine() } },
                    writeLine = { line ->
                        stdoutBuf.write(line.toByteArray(StandardCharsets.UTF_8))
                        stdoutBuf.write('\n'.code)
                        stdoutBuf.flush()
                    },
                    refreshCliModelsOnStart = true,
                )
                0
            }
            CliMode.TEXT, CliMode.JSON -> {
                val (filePrefix, fileImages) = try {
                    loadFileArgs(cwd, parsed.fileArgs, fs)
                } catch (e: Throwable) {
                    System.err.println("Error loading file argument: ${e.message}")
                    return 1
                }
                val promptList = parsed.messages.toMutableList()
                val shouldReadPipedStdin = !isInteractiveTty
                if (shouldReadPipedStdin) {
                    val stdinText = try {
                        withContext(Dispatchers.IO) {
                            readBoundedStdinText(MAX_PIPED_STDIN_BYTES).trim { it.isWhitespace() || it == '\uFEFF' }
                        }
                    } catch (e: Throwable) {
                        System.err.println("Error reading stdin: ${e.message}")
                        return 1
                    }
                    if (stdinText.isNotEmpty()) {
                        if (promptList.isEmpty()) {
                            promptList += stdinText
                        } else {
                            promptList[0] = "$stdinText\n\n${promptList[0]}"
                        }
                    }
                }
                if (!parsed.loopSpec.isNullOrBlank() || !parsed.resumeLoopId.isNullOrBlank()) {
                    if (session.mcpManager != null) {
                        session.connectMcpServers()
                    }
                    val loopHost = LoopRuntimeHost.fromExistingSession(
                        session = session,
                        supportsPauseControl = false,
                    )
                    val loopScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
                    return try {
                        val handle = if (!parsed.resumeLoopId.isNullOrBlank()) {
                            LoopOrchestrator.resume(
                                host = loopHost,
                                runId = parsed.resumeLoopId,
                                scope = loopScope,
                            )
                        } else {
                            val goal = promptList.joinToString("\n").ifBlank { filePrefix }
                            val loaded = LoopPlanLoader.resolve(
                                spec = parsed.loopSpec!!,
                                goal = goal,
                                cwd = cwd,
                                agentDir = parsed.agentDir,
                                projectTrusted = session.isProjectTrusted,
                                defaultModelSpec = parsed.model,
                                fs = fs,
                            )
                            LoopOrchestrator.start(
                                host = loopHost,
                                plan = loaded.plan,
                                options = LoopStartOptions(fromProjectConfig = loaded.fromProjectConfig),
                                scope = loopScope,
                            )
                        }
                        activeLoopHandleRef.set(handle)
                        val loopOutBuf = java.io.BufferedOutputStream(System.out, 32_768)
                        var loopLastFlushNs = System.nanoTime()
                        var loopBufferedBytes = 0
                        try {
                            streamLoopHandleOutput(
                                handle = handle,
                                jsonMode = effectiveMode == CliMode.JSON,
                                writeStdout = { s ->
                                    val bytes = s.toByteArray(StandardCharsets.UTF_8)
                                    loopOutBuf.write(bytes)
                                    loopBufferedBytes += bytes.size
                                    val nowNs = System.nanoTime()
                                    val isSessionDelta = s.startsWith("{\"type\":\"loop_step_session_event\"")
                                    if (!isSessionDelta || loopBufferedBytes >= 8_192 || (nowNs - loopLastFlushNs) >= 8_000_000L) {
                                        loopOutBuf.flush()
                                        loopBufferedBytes = 0
                                        loopLastFlushNs = nowNs
                                    }
                                },
                                writeStderr = { s ->
                                    System.err.print(s)
                                    System.err.flush()
                                },
                            )
                        } finally {
                            runCatching { loopOutBuf.flush() }
                        }
                    } finally {
                        activeLoopHandleRef.set(null)
                        loopScope.cancel()
                    }
                }
                if (promptList.isEmpty() && filePrefix.isEmpty() && fileImages.isEmpty()) {
                    System.err.println("No prompt provided. Pass a prompt, pipe stdin, use --mode tui, or --mode rpc. Run --help for usage.")
                    return 1
                }
                if (session.mcpManager != null) {
                    session.connectMcpServers()
                }
                val initial = buildString {
                    if (filePrefix.isNotEmpty()) {
                        append(filePrefix)
                        if (promptList.isNotEmpty()) append("\n\n")
                    }
                    if (promptList.isNotEmpty()) append(promptList.removeAt(0))
                }
                val stdoutBuf = java.io.BufferedOutputStream(System.out, 32_768)
                runPrintMode(
                    session = session,
                    options = PrintModeOptions(
                        mode = if (effectiveMode == CliMode.JSON) PrintOutputMode.JSON else PrintOutputMode.TEXT,
                        initialMessage = initial,
                        initialImages = fileImages,
                        messages = promptList,
                    ),
                    writeStdout = { chunk ->
                        stdoutBuf.write(chunk.toByteArray(StandardCharsets.UTF_8))
                        stdoutBuf.flush()
                    },
                    writeStderr = { chunk ->
                        System.err.print(chunk)
                        System.err.flush()
                    },
                )
            }
        }
    } finally {
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        if (closed.compareAndSet(false, true)) {
            withContext(NonCancellable) {
                session.close()
            }
        }
    }
}

private fun readBoundedStdinText(maxBytes: Int): String {
    val input = System.`in`
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        total += n
        if (total > maxBytes) {
            throw IllegalArgumentException("Piped stdin exceeds ${maxBytes / (1024 * 1024)}MB limit")
        }
        out.write(buf, 0, n)
    }
    return out.toString(StandardCharsets.UTF_8.name())
}

private fun resolveResumedSession(
    cwd: String,
    query: String?,
    sessionDir: String?,
    agentDir: String?,
    fs: dev.pik.coding.platform.FileSystem,
): SessionManager {
    if (!query.isNullOrBlank()) {
        val candidatePath = fs.resolve(cwd, query)
        if (fs.exists(candidatePath) && fs.isFile(candidatePath)) {
            return SessionManager.open(candidatePath, cwd, sessionDir, fs)
        }
        val dir = sessionDir ?: SessionManager.defaultSessionDir(cwd, fs, agentDir = agentDir)
        val needle = query.trim().lowercase()
        val match = SessionManager.list(dir, fs).firstOrNull { info ->
            info.id.lowercase().startsWith(needle) ||
                info.name?.lowercase()?.contains(needle) == true ||
                info.firstMessage.lowercase().contains(needle)
        }
        if (match != null) {
            return SessionManager.open(match.path, cwd, dir, fs)
        }
        throw IllegalArgumentException("No session matching '$query' found in $dir")
    }
    return SessionManager.continueRecent(cwd, sessionDir, fs, agentDir = agentDir)
}

private fun loadFileArgs(
    cwd: String,
    fileArgs: List<String>,
    fs: dev.pik.coding.platform.FileSystem,
): Pair<String, List<ImageContent>> {
    if (fileArgs.isEmpty()) return "" to emptyList()
    val textBlocks = mutableListOf<String>()
    val images = mutableListOf<ImageContent>()
    for (raw in fileArgs) {
        when (val loaded = loadMultimodalFile(
            rawPath = raw,
            cwd = cwd,
            fs = fs,
            maxTextBytes = MAX_CLI_TEXT_FILE_BYTES.toInt(),
            maxImageReadBytes = maxOf(MAX_CLI_IMAGE_FILE_BYTES, DEFAULT_MAX_IMAGE_READ_BYTES),
            allowExtensionFallback = true,
        )) {
            is LoadedAttachment.Image -> images += loaded.imageContent
            is LoadedAttachment.TextFile -> {
                textBlocks += """<file name="$raw">${'\n'}${loaded.content}${'\n'}</file>"""
            }
            is LoadedAttachment.Unsupported -> throw IllegalArgumentException(loaded.reason)
        }
    }
    return textBlocks.joinToString("\n\n") to images
}

private class JvmAuthTerminal : AuthTerminal {
    private val reader by lazy { BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)) }

    override val isInteractive: Boolean
        get() = System.console() != null

    override fun stdout(text: String) {
        print(text)
        System.out.flush()
    }

    override fun stderr(text: String) {
        System.err.print(text)
        System.err.flush()
    }

    override suspend fun readLine(prompt: String): String? = withContext(Dispatchers.IO) {
        val console = System.console()
        if (console != null) {
            console.readLine("%s", prompt)
        } else {
            System.err.print(prompt)
            System.err.flush()
            reader.readLine()
        }
    }

    override suspend fun readSecret(prompt: String): String? = withContext(Dispatchers.IO) {
        val console = System.console()
        if (console != null) {
            console.readPassword("%s", prompt)?.concatToString()
        } else {
            System.err.print(prompt)
            System.err.flush()
            reader.readLine()
        }
    }

    override fun openBrowser(url: String): Boolean = openBrowserUrl(url)
}

private fun createDemoModel(): Model = Model(
    id = "demo-local",
    name = "Pik Offline Demo",
    api = KnownApi.FAUX,
    provider = "faux",
    baseUrl = "https://faux.local",
    reasoning = true,
    contextWindow = 128_000,
    maxTokens = 8192,
)

private fun createDemoStreamFn(): dev.pik.agent.StreamFn {
    val provider = FauxProvider { model, ctx, _ ->
        val lastMsg = ctx.messages.lastOrNull()
        if (lastMsg is ToolResultMessage) {
            val toolOut = lastMsg.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
            val lineCount = toolOut.lines().size
            AssistantMessage(
                content = listOf(
                    ThinkingContent("Summarising real workspace tool output ($lineCount lines)."),
                    TextContent(
                        "### Tool Result Summary\n\n" +
                            "Tool `${lastMsg.toolName}` completed (**$lineCount** lines).\n\n" +
                            "Try `/tools`, `/stats`, `Ctrl+O` (toggle tool output), `Ctrl+T` (fold thinking), or `/quit`.",
                    ),
                ),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 120, output = 48, totalTokens = 168),
                stopReason = StopReason.STOP,
                timestamp = currentTimeMillis(),
            )
        } else {
            val promptText = (lastMsg as? UserMessage)?.let { contentText(it.content) }.orEmpty()
            val wantsTool = "ls" in promptText.lowercase() || "tool" in promptText.lowercase() || "文件" in promptText
            if (wantsTool) {
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("User asked to inspect files; calling built-in `ls` tool."),
                        ToolCall(id = "demo-ls-1", name = "ls", arguments = buildJsonObject {}),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 80, output = 24, totalTokens = 104),
                    stopReason = StopReason.TOOL_USE,
                    timestamp = currentTimeMillis(),
                )
            } else {
                AssistantMessage(
                    content = listOf(
                        ThinkingContent("Offline demo mode active — echoing user prompt with formatted Markdown."),
                        TextContent(
                            """
                            ### Pik Offline Demo

                            Received: **$promptText**

                            | Feature | Shortcut / Command |
                            | --- | --- |
                            | Trigger real `ls` tool box | Ask `list files` or `tool` |
                            | Run local shell | `!echo hello` |
                            | Switch model / thinking | `/model`, `/thinking`, `Shift+Tab` |
                            | Fold thinking / expand tools | `Ctrl+T`, `Ctrl+O` |
                            """.trimIndent(),
                        ),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 90, output = 65, totalTokens = 155),
                    stopReason = StopReason.STOP,
                    timestamp = currentTimeMillis(),
                )
            }
        }
    }
    return { m, c, o -> provider.stream(m, c, o) }
}
