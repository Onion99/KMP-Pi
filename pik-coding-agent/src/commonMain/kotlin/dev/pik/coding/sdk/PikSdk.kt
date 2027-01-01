package dev.pik.coding.sdk

import dev.pik.agent.AfterToolCallResult
import dev.pik.agent.Agent
import dev.pik.agent.AgentInitialState
import dev.pik.agent.AgentOptions
import dev.pik.agent.AgentTool
import dev.pik.agent.LocalLoopTurnRunner
import dev.pik.agent.StreamFn
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.ApiRegistry
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.defaultCredentialStore
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.isCliProvider
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.formatIsoUtc
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.resolveCliBackendProviderId
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.cli.session.CliTurnRunner
import dev.pik.cli.session.CliTurnRuntimeContext
import dev.pik.cli.session.RoutingAgentTurnRunner
import dev.pik.coding.extensions.ExtensionRegistry
import dev.pik.coding.extensions.NoOpExtensionUiContext
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.messages.convertCodingMessagesToLlm
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.currentWorkingDir
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.BuildSystemPromptOptions
import dev.pik.coding.resources.LoadedResources
import dev.pik.coding.resources.ModelsConfigLoader
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.buildInitialSystemMessage
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.ExtensionUiCliApprovalHandler
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.OutputGuard
import dev.pik.coding.tools.createBuiltInTools
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.config.McpServerConfig
import dev.pik.mcp.config.McpStdioServerConfig
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.transport.McpTransport

public data class CreateAgentSessionOptions(
    val cwd: String = currentWorkingDir(),
    val agentDir: String? = null,
    val modelsConfigPath: String? = null,
    val model: Model? = null,
    val modelSpec: String? = null,
    val provider: String? = null,
    val cliBackend: String? = null,
    val cliPermission: CliPermissionPolicy? = null,
    val cliProtocol: CliProtocolMode? = null,
    val cliEnvPolicy: CliEnvPolicy? = null,
    val cliDebugLogPath: String? = null,
    val cliDebugLogSinkProvider: (() -> ((direction: String, line: String) -> Unit)?)? = null,
    val cliBackendRegistry: CliBackendRegistry? = null,
    val ownsCliBackendRegistry: Boolean? = null,
    val baseUrl: String? = null,
    val apiKey: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val toolNames: List<String>? = null,
    val noTools: Boolean = false,
    val customTools: List<AgentTool> = emptyList(),
    val extensions: List<PikExtension> = emptyList(),
    val sessionManager: SessionManager? = null,
    val settingsManager: SettingsManager? = null,
    val modelRegistry: ModelRegistry? = null,
    val skipModelRegistryMutation: Boolean = false,
    val authManager: AuthManager? = null,
    val apiRegistry: ApiRegistry? = null,
    val streamFn: StreamFn? = null,
    val includeContextFiles: Boolean = true,
    val includeSkills: Boolean = true,
    val includePromptTemplates: Boolean = true,
    val preloadedResources: LoadedResources? = null,
    val enableMcp: Boolean = true,
    val trustProjectConfig: Boolean? = null,
    val mcpManager: McpManager? = null,
    val ownsMcpManager: Boolean? = null,
    val forwardedMcpServers: List<CliMcpServerSpec>? = null,
    val mcpServers: Map<String, McpServerConfig> = emptyMap(),
    val mcpTransportFactory: ((name: String, config: McpServerConfig, authProvider: McpAuthProvider?) -> McpTransport)? = null,
    val fs: FileSystem = defaultFileSystem(),
    val processExecutor: ProcessExecutor = defaultProcessExecutor(),
)

/**
 * Primary Kotlin SDK factory for creating a configured [AgentSession].
 * Mirrors TS `@earendil-works/pik-coding-agent` `createAgentSession()`.
 */
public fun createAgentSession(options: CreateAgentSessionOptions = CreateAgentSessionOptions()): AgentSession {
    val fs = options.fs
    val cwd = fs.normalize(options.cwd)
    val projectTrusted = options.trustProjectConfig
        ?: ProjectTrustStore(agentDir = options.agentDir, fs = fs).isTrusted(cwd)
    val settingsManager = options.settingsManager ?: SettingsManager.load(
        cwd = cwd,
        agentDir = options.agentDir,
        fs = fs,
        includeProjectSettings = projectTrusted,
    )
    val modelRegistry = options.modelRegistry ?: ModelRegistry()
    val mutateModelRegistry = !options.skipModelRegistryMutation
    val loadedModels = if (mutateModelRegistry) {
        ModelsConfigLoader.load(
            cwd = cwd,
            agentDir = options.agentDir,
            explicitPath = options.modelsConfigPath,
            includeProjectConfig = projectTrusted,
            fs = fs,
        ).also { ModelsConfigLoader.applyTo(modelRegistry, it) }
    } else {
        null
    }
    val authManager = options.authManager ?: createCodingAgentAuthManager(agentDir = options.agentDir)
    val cliSettings = settingsManager.getCliBackendsSettings()
    val customCliModels = loadedModels?.models?.filter { isCliProvider(it.provider) } ?: emptyList()
    val cliDiscoveryCachePath = if (fs === defaultFileSystem()) {
        fs.resolve(resolveAgentDir(options.agentDir, fs), "cli-discovery-cache.json")
    } else {
        null
    }
    val ownsCliBackendRegistry = options.ownsCliBackendRegistry ?: true
    val cliRegistry = options.cliBackendRegistry ?: CliBackendRegistry(
        processPool = CliProcessPool(idleTimeoutMs = cliSettings.idleTimeoutMs),
        discoveryCachePath = cliDiscoveryCachePath,
    )
    cliRegistry.syncCustomAcpDrivers(cliSettings)
    if (mutateModelRegistry) {
        for ((rawName, cfg) in cliSettings.customAcp) {
            if (!cfg.enabled) continue
            val acpProvider = if (rawName.startsWith("acp-", ignoreCase = true)) rawName.lowercase() else "acp-${rawName.lowercase()}"
            if (modelRegistry.find(acpProvider, cfg.defaultModel) == null) {
                modelRegistry.register(
                    Model(
                        id = cfg.defaultModel,
                        name = "$rawName (ACP CLI)",
                        api = KnownApi.CLI_ACP,
                        provider = acpProvider,
                        baseUrl = "",
                        reasoning = true,
                        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                        cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                    ),
                )
            }
        }
        val cachedCliModels = cliRegistry.getCachedModelsByProviderSync(cliSettings)
        if (cachedCliModels.isNotEmpty()) {
            cliRegistry.syncModelsToRegistry(
                registry = modelRegistry,
                discoveredByProvider = cachedCliModels,
                settings = cliSettings,
                preservedModels = customCliModels,
            )
        }
        if (!modelRegistry.hasAuthAvailabilityChecker()) {
            modelRegistry.setAuthAvailabilityChecker { prov ->
                if (isCliProvider(prov)) {
                    cliRegistry.isProviderAvailableSync(prov, settingsManager.getCliBackendsSettings())
                } else {
                    authManager.isProviderConfiguredSync(prov)
                }
            }
        }
    }
    val ownedApiRegistryLazy: Lazy<ApiRegistry>? = if (options.apiRegistry == null && options.streamFn == null) {
        lazy { ApiRegistry() }
    } else {
        null
    }

    val sessionManager = options.sessionManager ?: SessionManager.create(cwd = cwd, fs = fs, agentDir = options.agentDir)
    val restored = sessionManager.buildSessionContext()

    val cliShortcutProvider = options.cliBackend?.let { raw ->
        resolveCliBackendProviderId(raw, cliSettings.customAcp) ?: raw
    }
    val normalizedProvider = (cliShortcutProvider ?: options.provider)?.let { authManager.resolveProviderId(it) ?: it }
    val cliApiKey = options.apiKey?.trim()?.takeIf { it.isNotEmpty() }
    val baseUrlOverride = options.baseUrl?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedModelSpec = options.modelSpec?.trim()?.takeIf { it.isNotEmpty() }?.let { spec ->
        val slash = spec.indexOf('/')
        if (slash > 0 && normalizedProvider == null) {
            val rawProv = spec.substring(0, slash)
            "${authManager.resolveProviderId(rawProv) ?: rawProv}/${spec.substring(slash + 1)}"
        } else {
            spec
        }
    }

    val rawSettingsProvider = settingsManager.getDefaultProvider()?.trim()?.takeIf { it.isNotEmpty() }
    val settingsDefaultProvider = rawSettingsProvider?.let { authManager.resolveProviderId(it) ?: it }
    val rawSettingsModel = settingsManager.getDefaultModel()?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedSettingsModelSpec = rawSettingsModel?.let { spec ->
        val slash = spec.indexOf('/')
        if (slash > 0 && settingsDefaultProvider == null) {
            val rawProv = spec.substring(0, slash)
            "${authManager.resolveProviderId(rawProv) ?: rawProv}/${spec.substring(slash + 1)}"
        } else {
            spec
        }
    }

    fun formatModelRef(provider: String?, spec: String): String =
        if (!provider.isNullOrBlank() && !spec.startsWith("$provider/", ignoreCase = true)) {
            "$provider/$spec"
        } else {
            spec
        }

    val fallbackWarnings = mutableListOf<String>()
    val shouldCheckRemoteAuth = options.streamFn == null && cliApiKey == null

    // Resolve model priority: explicit Model > CLI modelSpec > CLI provider > restored session model > settings defaultModel > settings defaultProvider > available model > fallback
    val explicitOrConfiguredModel: Model? = options.model
        ?: normalizedModelSpec?.let { spec ->
            val resolved = modelRegistry.resolve(spec, providerHint = normalizedProvider, baseUrlOverride = baseUrlOverride)
            if (resolved == null) {
                fallbackWarnings += "Requested model '${formatModelRef(normalizedProvider, spec)}' was not found in this catalog."
            }
            resolved
        }
        ?: normalizedProvider?.let { p ->
            val resolved = modelRegistry.findDefaultForProvider(p)?.let { m ->
                if (baseUrlOverride != null) m.copy(baseUrl = baseUrlOverride) else m
            }
            if (resolved == null) {
                fallbackWarnings += "No models registered for provider '$p'."
            }
            resolved
        }
        ?: restored.model?.let { ref ->
            val resolved = modelRegistry.find(ref.provider, ref.modelId)
                ?: if (isCliProvider(ref.provider)) {
                    modelRegistry.resolve(ref.modelId, providerHint = ref.provider, baseUrlOverride = baseUrlOverride)
                } else {
                    null
                }
            if (resolved == null) {
                fallbackWarnings += "Could not restore session model '${ref.provider}/${ref.modelId}'."
            }
            resolved
        }
        ?: normalizedSettingsModelSpec?.let { spec ->
            val candidate = modelRegistry.resolve(spec, providerHint = settingsDefaultProvider, baseUrlOverride = baseUrlOverride)
            when {
                candidate == null -> {
                    fallbackWarnings += "Saved default model '${formatModelRef(settingsDefaultProvider ?: rawSettingsProvider, rawSettingsModel)}' is unavailable in this catalog."
                    null
                }
                shouldCheckRemoteAuth &&
                    !modelRegistry.isProviderAvailable(candidate.provider) &&
                    modelRegistry.hasAuthenticatedRemoteProvider() -> {
                    fallbackWarnings += "Saved default model '${candidate.provider}/${candidate.id}' has no configured auth."
                    null
                }
                else -> candidate
            }
        }
        ?: settingsDefaultProvider?.let { provider ->
            val candidate = modelRegistry.findDefaultForProvider(provider)?.let { m ->
                if (baseUrlOverride != null) m.copy(baseUrl = baseUrlOverride) else m
            }
            when {
                candidate == null -> {
                    fallbackWarnings += "Saved default provider '$provider' has no models in this catalog."
                    null
                }
                shouldCheckRemoteAuth &&
                    !modelRegistry.isProviderAvailable(candidate.provider) &&
                    modelRegistry.hasAuthenticatedRemoteProvider() -> {
                    fallbackWarnings += "Saved default provider '$provider' has no configured auth."
                    null
                }
                else -> candidate
            }
        }

    val rawResolvedModel = explicitOrConfiguredModel
        ?: modelRegistry.getPreferredAvailableModel()
        ?: BuiltInModels.all.first()
    val resolvedModel = if (baseUrlOverride != null && rawResolvedModel.baseUrl != baseUrlOverride) {
        rawResolvedModel.copy(baseUrl = baseUrlOverride)
    } else {
        rawResolvedModel
    }
    val modelFallbackMessage = if (fallbackWarnings.isNotEmpty()) {
        fallbackWarnings.joinToString(" ") + " Using ${resolvedModel.provider}/${resolvedModel.id}."
    } else {
        null
    }

    // Scope --api-key strictly to the single intended target provider so switching models later
    // in the session never leaks one provider's API key to another provider's endpoint.
    if (cliApiKey != null) {
        val apiKeyTargetProvider = normalizedProvider ?: resolvedModel.provider
        modelRegistry.setApiKey(apiKeyTargetProvider, cliApiKey)
    }

    val resolvedThinking = options.thinkingLevel
        ?: if (restored.hasThinkingLevelChange) {
            ThinkingLevel.entries.firstOrNull { it.name.equals(restored.thinkingLevel, ignoreCase = true) }
        } else {
            null
        }
        ?: settingsManager.getDefaultThinkingLevel()

    val resources = options.preloadedResources ?: ResourceLoader.load(
        cwd = cwd,
        agentDir = options.agentDir,
        includeContextFiles = options.includeContextFiles,
        includeSkills = options.includeSkills,
        includePromptTemplates = options.includePromptTemplates,
        fs = fs,
    )

    val extensionRegistry = ExtensionRegistry.fromExtensions(options.extensions)

    val selectedToolNames = if (options.noTools) {
        emptyList()
    } else {
        options.toolNames ?: settingsManager.getSettings().enabledTools ?: listOf("read", "bash", "edit", "write")
    }
    val builtInTools = createBuiltInTools(selectedToolNames, cwd, fs, options.processExecutor)
    val deduplicatedTools = LinkedHashMap<String, AgentTool>()
    for (t in builtInTools) deduplicatedTools[t.name] = t
    for (t in options.customTools) deduplicatedTools[t.name] = t
    for (t in extensionRegistry.tools) deduplicatedTools[t.name] = t
    val allTools = deduplicatedTools.values.toList()

    val projectTrustBlockedMcp = options.enableMcp &&
        options.mcpManager == null &&
        !projectTrusted &&
        ProjectTrustStore.hasProjectMcpConfig(cwd, fs)

    val ownsMcpManager = options.ownsMcpManager ?: true
    val forwardedMcpSpecs = mutableListOf<CliMcpServerSpec>()
    val resolvedMcpManager: McpManager? = when {
        !options.enableMcp -> null
        options.mcpManager != null -> {
            if (options.forwardedMcpServers != null) {
                forwardedMcpSpecs += options.forwardedMcpServers
            }
            options.mcpManager
        }
        else -> {
            val loadedMcp = McpConfigLoader.load(
                cwd = cwd,
                agentDir = options.agentDir,
                fs = fs,
                includeProjectConfig = projectTrusted,
            )
            val mergedServers = LinkedHashMap<String, McpServerConfig>().apply {
                putAll(loadedMcp.servers)
                putAll(options.mcpServers)
            }
            if (options.forwardedMcpServers != null) {
                forwardedMcpSpecs += options.forwardedMcpServers
            } else {
                forwardedMcpSpecs += buildForwardedMcpSpecs(mergedServers)
            }
            if (mergedServers.isEmpty()) null else McpManager(
                cwd = cwd,
                initialServers = mergedServers,
                authManager = authManager,
                oauthStateStore = McpManager.defaultOAuthStore(options.agentDir, fs),
                fs = fs,
                transportFactory = options.mcpTransportFactory,
            )
        }
    }

    val mcpCustomSections = buildMap<String, String> {
        resolvedMcpManager?.formatPromptSummary()?.let { put("mcp_servers", it) }
    }

    val promptOptions = BuildSystemPromptOptions(
        cwd = cwd,
        customPrompt = options.systemPrompt,
        appendSystemPrompt = options.appendSystemPrompt,
        selectedTools = allTools.map { it.name },
        contextFiles = resources.contextFiles,
        skills = resources.skills,
        customSections = mcpCustomSections,
    )
    val leadingSystem = buildInitialSystemMessage(promptOptions, allTools.map { it.toToolDeclaration() })

    val initialMessages = when {
        restored.messages.isEmpty() -> listOf(leadingSystem.toAgentMessage())
        restored.messages.firstOrNull()?.role == "system" -> restored.messages
        else -> listOf(leadingSystem.toAgentMessage()) + restored.messages
    }

    val effectiveStreamFn: StreamFn = options.streamFn ?: { m, ctx, opts ->
        val reg = options.apiRegistry ?: requireNotNull(ownedApiRegistryLazy).value
        reg.streamTranscript(m, ctx, opts)
    }

    var createdSession: AgentSession? = null
    val bindingStore = SessionManagerCliBindingStore { createdSession?.sessionManager ?: sessionManager }
    val approvalHandler = ExtensionUiCliApprovalHandler { createdSession?.uiContext ?: NoOpExtensionUiContext }
    val staticDebugSink: ((String, String) -> Unit)? = options.cliDebugLogPath?.takeIf { it.isNotBlank() }?.let { logPath ->
        { dir, line ->
            val ts = formatIsoUtc(currentTimeMillis())
            appendDebugLogLine(logPath, "[$ts] $dir $line")
        }
    }
    val dynamicDebugSinkProvider: (() -> ((String, String) -> Unit)?)? = options.cliDebugLogSinkProvider?.let { provider ->
        {
            val dynamic = provider()
            when {
                staticDebugSink != null && dynamic != null -> { dir, line ->
                    staticDebugSink(dir, line)
                    dynamic(dir, line)
                }
                dynamic != null -> dynamic
                else -> staticDebugSink
            }
        }
    }
    val cliTurnRunner = CliTurnRunner(
        registry = cliRegistry,
        runtimeContext = CliTurnRuntimeContext(
            cwd = cwd,
            settingsProvider = { settingsManager.getCliBackendsSettings() },
            bindingStore = bindingStore,
            approvalHandlerProvider = { approvalHandler },
            hasUiProvider = { createdSession?.uiContext?.hasUi == true },
            projectTrusted = projectTrusted,
            explicitPermissionOverride = { createdSession?.cliPermissionOverride ?: options.cliPermission },
            explicitProtocolOverride = { createdSession?.cliProtocolOverride ?: options.cliProtocol },
            explicitEnvPolicyOverride = { options.cliEnvPolicy },
            explicitSystemPrompt = options.systemPrompt,
            appendSystemPrompt = options.appendSystemPrompt,
            forwardedMcpServersProvider = { createdSession?.forwardedMcpServers ?: forwardedMcpSpecs },
            debugLogSink = staticDebugSink,
            debugLogSinkProvider = dynamicDebugSinkProvider,
            toolResultGuard = { toolName, result -> OutputGuard.guardResult(toolName, result, fs) },
            onContextUpdate = { providerId, contextTokens, contextWindow ->
                createdSession?.recordLiveCliContext(providerId, contextTokens, contextWindow)
            },
            onRemoteCompacted = { providerId ->
                createdSession?.recordRemoteCliCompacted(providerId)
            },
        ),
        ownsRegistry = ownsCliBackendRegistry,
    )
    val routingRunner = RoutingAgentTurnRunner(
        localRunner = LocalLoopTurnRunner { effectiveStreamFn },
        cliRunner = cliTurnRunner,
    )

    val agent = Agent(
        AgentOptions(
            initialState = AgentInitialState(
                model = resolvedModel,
                thinkingLevel = resolvedThinking,
                tools = allTools,
                messages = initialMessages,
            ),
            streamFn = effectiveStreamFn,
            turnRunner = routingRunner,
            convertToLlm = ::convertCodingMessagesToLlm,
            getApiKey = { providerId ->
                modelRegistry.getApiKeyOverride(providerId)
            },
            resolveAuth = { providerId ->
                if (modelRegistry.getApiKeyOverride(providerId) != null) null
                else authManager.resolveAuth(providerId)
            },
            steeringMode = settingsManager.getSteeringMode(),
            followUpMode = settingsManager.getFollowUpMode(),
            sessionId = sessionManager.getSessionId(),
            transformContext = if (extensionRegistry.hasTransformContext) {
                { msgs -> extensionRegistry.runTransformContext(msgs) }
            } else {
                null
            },
            beforeToolCall = if (extensionRegistry.hasBeforeToolCall) {
                { ctx -> extensionRegistry.runBeforeToolCall(ctx) }
            } else {
                null
            },
            afterToolCall = { ctx ->
                val extOverride = if (extensionRegistry.hasAfterToolCall) {
                    extensionRegistry.runAfterToolCall(ctx)
                } else {
                    null
                }
                val effectiveResult = if (extOverride != null) {
                    ctx.result.copy(
                        content = extOverride.content ?: ctx.result.content,
                        details = extOverride.details ?: ctx.result.details,
                        structuredContent = extOverride.structuredContent ?: ctx.result.structuredContent,
                        isError = extOverride.isError ?: ctx.result.isError,
                        usage = extOverride.usage ?: ctx.result.usage,
                        terminate = extOverride.terminate ?: ctx.result.terminate,
                    )
                } else {
                    ctx.result
                }
                val guarded = OutputGuard.guardResult(ctx.toolCall.name, effectiveResult, fs)
                if (guarded !== ctx.result || extOverride != null) {
                    AfterToolCallResult(
                        content = guarded.content,
                        details = guarded.details,
                        structuredContent = extOverride?.structuredContent ?: guarded.structuredContent,
                        isError = extOverride?.isError ?: guarded.isError,
                        usage = extOverride?.usage ?: guarded.usage,
                        terminate = extOverride?.terminate ?: guarded.terminate,
                    )
                } else {
                    null
                }
            },
        ),
    )

    val session = AgentSession(
        cwd = cwd,
        agent = agent,
        sessionManager = sessionManager,
        settingsManager = settingsManager,
        modelRegistry = modelRegistry,
        resources = resources,
        fs = fs,
        processExecutor = options.processExecutor,
        streamFn = effectiveStreamFn,
        authManager = authManager,
        mcpManager = resolvedMcpManager,
        cliBackendRegistry = cliRegistry,
        cliBindingStore = bindingStore,
        initialCliPermissionOverride = options.cliPermission,
        initialCliProtocolOverride = options.cliProtocol,
        initialCustomCliModels = customCliModels,
        baseTools = allTools,
        defaultSystemMessage = leadingSystem,
        projectTrustBlockedMcp = projectTrustBlockedMcp,
        agentDir = options.agentDir,
        modelsConfigPath = options.modelsConfigPath,
        projectTrusted = projectTrusted,
        includeContextFiles = options.includeContextFiles,
        includeSkills = options.includeSkills,
        includePromptTemplates = options.includePromptTemplates,
        customSystemPrompt = options.systemPrompt,
        appendSystemPrompt = options.appendSystemPrompt,
        forwardedMcpServers = forwardedMcpSpecs,
        cliDebugLogSink = staticDebugSink,
        extensionRegistry = extensionRegistry,
        modelFallbackMessage = modelFallbackMessage,
        ownsMcpManager = ownsMcpManager,
        ownsCliBackendRegistry = ownsCliBackendRegistry,
        enableMcp = options.enableMcp,
        programmaticMcpServers = options.mcpServers,
        mcpTransportFactory = options.mcpTransportFactory,
        hasExplicitForwardedMcpServers = options.forwardedMcpServers != null,
        hasExternalMcpManager = options.mcpManager != null,
        initialMinValidUsageIndex = restored.minValidUsageMessageIndex + (initialMessages.size - restored.messages.size).coerceAtLeast(0),
        onDispose = {
            if (ownedApiRegistryLazy?.isInitialized() == true) {
                ownedApiRegistryLazy.value.close()
            }
        },
    )
    createdSession = session
    return session
}

internal fun buildForwardedMcpSpecs(servers: Map<String, McpServerConfig>): List<CliMcpServerSpec> {
    if (servers.isEmpty()) return emptyList()
    val out = ArrayList<CliMcpServerSpec>(servers.size)
    for ((name, cfg) in servers) {
        if (!cfg.enabled) continue
        when (cfg) {
            is McpStdioServerConfig -> out += CliMcpServerSpec(
                name = name,
                transport = "stdio",
                command = cfg.command,
                args = cfg.args,
                env = cfg.env,
            )
            is McpHttpServerConfig -> out += CliMcpServerSpec(
                name = name,
                transport = "http",
                url = cfg.url,
                headers = cfg.headers,
            )
        }
    }
    return out
}

/**
 * Chooses the model to activate and persist as default after a provider login succeeds.
 * Preserves the current or previously saved model if it already belongs to [loggedProviderId],
 * otherwise selects the provider's curated default model from [modelRegistry].
 */
public fun selectPostLoginDefaultModel(
    loggedProviderId: String,
    currentModel: Model? = null,
    savedDefaultProvider: String? = null,
    savedDefaultModel: String? = null,
    modelRegistry: ModelRegistry,
    authManager: AuthManager? = null,
): Model? {
    val canonicalProvider = authManager?.resolveProviderId(loggedProviderId) ?: loggedProviderId
    if (
        currentModel != null &&
        currentModel.id != "unknown" &&
        currentModel.provider.equals(canonicalProvider, ignoreCase = true)
    ) {
        return currentModel
    }
    val normalizedSavedProvider = savedDefaultProvider?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { authManager?.resolveProviderId(it) ?: it }
    val trimmedSavedModel = savedDefaultModel?.trim()?.takeIf { it.isNotEmpty() }
    if (trimmedSavedModel != null) {
        val resolvedSaved = modelRegistry.resolve(trimmedSavedModel, providerHint = normalizedSavedProvider)
        if (resolvedSaved != null && resolvedSaved.provider.equals(canonicalProvider, ignoreCase = true)) {
            return resolvedSaved
        }
    }
    return modelRegistry.findDefaultForProvider(canonicalProvider)
}
