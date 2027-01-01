package dev.pik.cli.session

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.AgentTurnRequest
import dev.pik.agent.AgentTurnRunner
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asUserOrNull
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.util.contentText
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.resolveEffectivePermissionPolicy
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.driver.CliSessionExpiredException
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.normalize.CliEventAssembler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

public data class CliTurnRuntimeContext(
    val cwd: String,
    val settingsProvider: () -> CliBackendsSettings,
    val bindingStore: CliSessionBindingStore,
    val approvalHandlerProvider: () -> CliApprovalHandler,
    val hasUiProvider: () -> Boolean,
    val projectTrusted: Boolean,
    val explicitPermissionOverride: () -> CliPermissionPolicy?,
    val explicitProtocolOverride: () -> CliProtocolMode?,
    val explicitEnvPolicyOverride: () -> CliEnvPolicy?,
    val explicitSystemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val forwardedMcpServersProvider: () -> List<CliMcpServerSpec> = { emptyList() },
    val debugLogSink: ((direction: String, line: String) -> Unit)? = null,
    val debugLogSinkProvider: (() -> ((direction: String, line: String) -> Unit)?)? = null,
    val toolResultGuard: ((toolName: String, result: AgentToolResult) -> AgentToolResult)? = null,
    val onContextUpdate: ((providerId: String, contextTokens: Long?, contextWindow: Int?) -> Unit)? = null,
    val onRemoteCompacted: ((providerId: String) -> Unit)? = null,
)

/**
 * [AgentTurnRunner] implementation that orchestrates external CLI backends via [CliBackendRegistry],
 * executing the 5-path tree synchronization state machine (A / A2 / B / C / D) and supporting
 * non-blocking live steering when the active driver exposes a live steer sink.
 */
public class CliTurnRunner(
    public val registry: CliBackendRegistry,
    private val runtimeContext: CliTurnRuntimeContext,
    private val ownsRegistry: Boolean = true,
) : AgentTurnRunner {

    private data class QueuedLiveSteer(
        val message: AgentMessage,
        val onUndelivered: ((AgentMessage) -> Unit)?,
    )

    @Volatile
    private var activeLiveSteerChannel: Channel<QueuedLiveSteer>? = null

    @Volatile
    private var activeModelSupportsSteer: Boolean = false

    override fun capabilitiesFor(model: Model): RuntimeCapabilities {
        val driver = registry.getDriverForModel(model) ?: return RuntimeCapabilities.LOCAL_DEFAULT
        return driver.capabilities
    }

    override fun tryDeliverLiveSteer(message: AgentMessage): Boolean =
        tryDeliverLiveSteer(message) { }

    override fun tryDeliverLiveSteer(
        message: AgentMessage,
        onUndelivered: (AgentMessage) -> Unit,
    ): Boolean {
        val ch = activeLiveSteerChannel ?: return false
        if (!activeModelSupportsSteer) return false
        return ch.trySend(QueuedLiveSteer(message, onUndelivered)).isSuccess
    }

    override suspend fun run(
        request: AgentTurnRequest,
        emit: AgentEventSink,
    ): List<AgentMessage> {
        val model = request.config.model
        val settings = runtimeContext.settingsProvider().sanitized()
        registry.syncCustomAcpDrivers(settings)
        val driver = registry.getDriverForModel(model)
            ?: throw IllegalStateException("No CLI backend driver registered for ${model.provider}/${model.id} (api=${model.api})")

        val (initialPrompts, promptText, images) = extractPromptInputs(request)
        val effectivePermission = resolveEffectivePermissionPolicy(
            explicitOverride = runtimeContext.explicitPermissionOverride(),
            settingsPolicy = settings.permissionPolicy,
            hasUi = runtimeContext.hasUiProvider(),
            projectTrusted = runtimeContext.projectTrusted,
        )
        val effectiveEnvPolicy = runtimeContext.explicitEnvPolicyOverride() ?: settings.envPolicy
        val baseCfg = settings.configForProvider(model.provider)
        val effectiveCfg = runtimeContext.explicitProtocolOverride()?.let { baseCfg.copy(protocol = it) } ?: baseCfg

        val syncPlan = planCliSessionSync(
            providerId = model.provider,
            cwd = runtimeContext.cwd,
            store = runtimeContext.bindingStore,
            capabilities = driver.capabilities,
            maxHandoffChars = settings.handoffMaxChars,
        )

        val baseTurnReq = CliTurnRequest(
            cwd = runtimeContext.cwd,
            model = model,
            thinkingLevel = request.config.reasoning ?: ThinkingLevel.OFF,
            initialPrompts = initialPrompts,
            promptText = promptText,
            images = images,
            explicitSystemPrompt = runtimeContext.explicitSystemPrompt,
            appendSystemPrompt = runtimeContext.appendSystemPrompt,
            permissionPolicy = effectivePermission,
            envPolicy = effectiveEnvPolicy,
            mcpMode = settings.mcpMode,
            forwardedMcpServers = if (settings.mcpMode == CliMcpMode.MERGE_PI) {
                runtimeContext.forwardedMcpServersProvider()
            } else {
                emptyList()
            },
            projectTrusted = runtimeContext.projectTrusted,
            backendConfig = effectiveCfg,
            approvalHandler = runtimeContext.approvalHandlerProvider(),
            debugLogSink = runtimeContext.debugLogSinkProvider?.invoke() ?: runtimeContext.debugLogSink,
            toolResultGuard = runtimeContext.toolResultGuard,
            onContextUpdate = runtimeContext.onContextUpdate?.let { cb -> { tok, win -> cb(model.provider, tok, win) } },
            onRemoteCompacted = runtimeContext.onRemoteCompacted?.let { cb -> { cb(model.provider) } },
        )

        val firstRequest = applySyncPlan(baseTurnReq, syncPlan, settings.handoffMaxChars)

        val outcome = try {
            executeWithLiveSteer(driver, firstRequest, emit)
        } catch (expired: CliSessionExpiredException) {
            // Path D: remote session expired or not found; fall back once to Path C cold start + handoff.
            val (handoffMsgs, omitted) = runtimeContext.bindingStore.getBranchContextMessagesForHandoff(settings.handoffMaxChars)
            val coldPlan = CliSyncPlan.ColdStart(handoffMsgs, omittedPriorMessages = omitted)
            val coldReq = applySyncPlan(baseTurnReq, coldPlan, settings.handoffMaxChars)
            executeWithLiveSteer(driver, coldReq, emit)
        }

        // Persist updated binding anchored to the newly written leaf entry in Pi SessionManager.
        val remoteId = outcome.remoteSessionId
        val leafId = runtimeContext.bindingStore.currentLeafId()
        if (!remoteId.isNullOrBlank() && !leafId.isNullOrBlank()) {
            runtimeContext.bindingStore.appendBinding(
                CliSessionBinding(
                    providerId = model.provider,
                    protocol = outcome.protocol,
                    remoteSessionId = remoteId,
                    lastTurnId = outcome.lastTurnId,
                    syncedLeafEntryId = leafId,
                    cwd = runtimeContext.cwd,
                    modelId = outcome.resolvedModel ?: model.id,
                ),
            )
        }

        return outcome.messages
    }

    private class LiveSteerSinkHolder {
        @Volatile
        var sink: (suspend (AgentMessage) -> Boolean)? = null
    }

    private suspend fun executeWithLiveSteer(
        driver: dev.pik.cli.driver.CliDriver,
        turnReq: CliTurnRequest,
        emit: AgentEventSink,
    ) = coroutineScope {
        val steerCh = if (driver.capabilities.supportsLiveSteer) Channel<QueuedLiveSteer>(Channel.UNLIMITED) else null
        val sinkHolder = LiveSteerSinkHolder()

        val steerJob = if (steerCh != null) {
            activeLiveSteerChannel = steerCh
            activeModelSupportsSteer = true
            launch {
                for (queued in steerCh) {
                    val sink = sinkHolder.sink
                    val delivered = if (sink != null) {
                        runCatching { sink(queued.message) }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (!delivered) {
                        queued.onUndelivered?.invoke(queued.message)
                    }
                }
            }
        } else {
            null
        }

        try {
            driver.executeTurn(
                request = turnReq,
                emit = emit,
                onLiveSteerSink = { sink -> sinkHolder.sink = sink },
            )
        } finally {
            activeModelSupportsSteer = false
            activeLiveSteerChannel = null
            steerCh?.close()
            steerJob?.cancel()
            // Re-enqueue any buffered steer messages that were not yet consumed before turn exit.
            if (steerCh != null) {
                while (true) {
                    val rem = steerCh.tryReceive().getOrNull() ?: break
                    rem.onUndelivered?.invoke(rem.message)
                }
            }
        }
    }

    override suspend fun close() {
        if (ownsRegistry) {
            registry.closeAll()
        }
    }

    private fun applySyncPlan(
        base: CliTurnRequest,
        plan: CliSyncPlan,
        handoffMaxChars: Int,
    ): CliTurnRequest = when (plan) {
        is CliSyncPlan.ExactResume -> base.copy(
            existingBinding = plan.binding,
            forkFromBinding = null,
            contextPrefix = null,
        )
        is CliSyncPlan.DeltaResume -> base.copy(
            existingBinding = plan.binding,
            forkFromBinding = null,
            contextPrefix = CliHandoffBuilder.buildDeltaSyncPrefix(plan.deltaMessages),
        )
        is CliSyncPlan.NativeFork -> base.copy(
            existingBinding = null,
            forkFromBinding = plan.binding,
            contextPrefix = null,
        )
        is CliSyncPlan.ColdStart -> base.copy(
            existingBinding = null,
            forkFromBinding = null,
            contextPrefix = CliHandoffBuilder.buildHandoffPrefix(plan, maxChars = handoffMaxChars),
        )
    }

    private fun extractPromptInputs(request: AgentTurnRequest): Triple<List<AgentMessage>, String, List<ImageContent>> {
        val prompts = when (request) {
            is AgentTurnRequest.Prompt -> request.prompts
            is AgentTurnRequest.Continue -> {
                val last = request.context.messages.lastOrNull()
                if (last != null) listOf(last) else emptyList()
            }
        }
        val emitPrompts = if (request is AgentTurnRequest.Prompt) prompts else emptyList()
        val texts = mutableListOf<String>()
        val images = mutableListOf<ImageContent>()
        for (p in prompts) {
            val u = p.asUserOrNull()
            if (u != null) {
                val t = contentText(u.content).trim()
                if (t.isNotEmpty()) texts += t
                for (b in u.content) {
                    if (b is ImageContent) images += b
                }
            }
        }
        val combinedText = texts.joinToString("\n\n").ifBlank { "Continue." }
        return Triple(emitPrompts, combinedText, images)
    }
}

/**
 * Routes each turn by [Model.isCliBackend] between the local HTTP/SDK loop runner and [CliTurnRunner],
 * allowing seamless hot-switching across API, OAuth, and CLI backends on a single [dev.pik.agent.Agent].
 */
public class RoutingAgentTurnRunner(
    private val localRunner: AgentTurnRunner,
    private val cliRunner: AgentTurnRunner,
) : AgentTurnRunner {

    @Volatile
    private var activeRunner: AgentTurnRunner? = null

    override fun capabilitiesFor(model: Model): RuntimeCapabilities =
        if (model.isCliBackend) cliRunner.capabilitiesFor(model) else localRunner.capabilitiesFor(model)

    override fun tryDeliverLiveSteer(message: AgentMessage): Boolean =
        activeRunner?.tryDeliverLiveSteer(message) == true

    override fun tryDeliverLiveSteer(
        message: AgentMessage,
        onUndelivered: (AgentMessage) -> Unit,
    ): Boolean = activeRunner?.tryDeliverLiveSteer(message, onUndelivered) == true

    override suspend fun run(
        request: AgentTurnRequest,
        emit: AgentEventSink,
    ): List<AgentMessage> {
        val target = if (request.config.model.isCliBackend) cliRunner else localRunner
        activeRunner = target
        return try {
            target.run(request, emit)
        } finally {
            activeRunner = null
        }
    }

    override suspend fun close() {
        runCatching { cliRunner.close() }
        runCatching { localRunner.close() }
    }
}
