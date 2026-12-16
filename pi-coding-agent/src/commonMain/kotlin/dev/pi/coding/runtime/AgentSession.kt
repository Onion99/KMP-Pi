package dev.pi.coding.runtime

import dev.pi.agent.Agent
import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentMessage
import dev.pi.agent.AgentStateSnapshot
import dev.pi.agent.AgentTool
import dev.pi.agent.QueueMode
import dev.pi.agent.StreamFn
import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asSystemOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.agent.toAgentMessage
import dev.pi.ai.auth.AuthManager
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.SystemMessage
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.model.availableThinkingLevels
import dev.pi.ai.model.clampThinkingLevel
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.util.contentText
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.isContextOverflow
import dev.pi.coding.compaction.CompactionResult
import dev.pi.coding.compaction.compactBranch
import dev.pi.coding.compaction.estimateContextTokens
import dev.pi.coding.compaction.shouldCompact
import dev.pi.coding.mcp.McpManager
import dev.pi.coding.mcp.McpServerSnapshot
import dev.pi.coding.messages.BashExecutionMessage
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.LoadedResources
import dev.pi.coding.resources.SettingsManager
import dev.pi.coding.resources.expandPromptTemplate
import dev.pi.coding.session.SessionManager
import dev.pi.coding.tools.truncateTail
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.math.min
import kotlin.math.pow

/**
 * Events emitted by [AgentSession], combining core [AgentEvent]s with session-level lifecycle events.
 */
public sealed interface AgentSessionEvent {
    public data class Agent(val event: AgentEvent) : AgentSessionEvent
    public data class CompactionStart(val reason: String) : AgentSessionEvent
    public data class CompactionEnd(
        val reason: String,
        val result: CompactionResult?,
        val aborted: Boolean = false,
        val errorMessage: String? = null,
    ) : AgentSessionEvent
    public data class AutoRetryStart(
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val errorMessage: String,
    ) : AgentSessionEvent
    public data class AutoRetryEnd(
        val success: Boolean,
        val attempt: Int,
        val finalError: String? = null,
    ) : AgentSessionEvent
    public data object AgentSettled : AgentSessionEvent
}

/**
 * Converts an [AgentSessionEvent] into its compact JSON wire representation for JSON/RPC modes.
 * Strips cumulative `partial` snapshots from `message_update` events to prevent O(N^2) stdout traffic,
 * matching TS `packages/coding-agent/src/modes/json-event.ts`.
 */
public fun AgentSessionEvent.toJsonWireObject(): JsonObject = when (this) {
    is AgentSessionEvent.Agent -> when (val ev = event) {
        is AgentEvent.MessageUpdate -> {
            val asst = ev.message.asAssistantOrNull()
            val ameJson = encodeCompactAssistantMessageEvent(ev.assistantMessageEvent, asst)
            buildJsonObject {
                put("type", "message_update")
                if (asst != null) {
                    put("usage", PiAiJson.encodeToJsonElement(Usage.serializer(), asst.usage))
                }
                put("assistantMessageEvent", ameJson)
            }
        }
        else -> PiAiJson.encodeToJsonElement(AgentEvent.serializer(), ev).jsonObject
    }
    is AgentSessionEvent.CompactionStart -> buildJsonObject {
        put("type", "compaction_start")
        put("reason", reason)
    }
    is AgentSessionEvent.CompactionEnd -> buildJsonObject {
        put("type", "compaction_end")
        put("reason", reason)
        result?.let { put("result", PiAiJson.encodeToJsonElement(CompactionResult.serializer(), it)) }
        put("aborted", aborted)
        errorMessage?.let { put("errorMessage", it) }
    }
    is AgentSessionEvent.AutoRetryStart -> buildJsonObject {
        put("type", "auto_retry_start")
        put("attempt", attempt)
        put("maxAttempts", maxAttempts)
        put("delayMs", delayMs)
        put("errorMessage", errorMessage)
    }
    is AgentSessionEvent.AutoRetryEnd -> buildJsonObject {
        put("type", "auto_retry_end")
        put("success", success)
        put("attempt", attempt)
        finalError?.let { put("finalError", it) }
    }
    AgentSessionEvent.AgentSettled -> buildJsonObject {
        put("type", "agent_settled")
    }
}

private fun encodeCompactAssistantMessageEvent(
    ame: AssistantMessageEvent,
    asst: AssistantMessage?,
): JsonObject = buildJsonObject {
    when (ame) {
        is AssistantMessageEvent.Start -> put("type", "start")
        is AssistantMessageEvent.TextStart -> {
            put("type", "text_start")
            put("contentIndex", ame.contentIndex)
        }
        is AssistantMessageEvent.TextDelta -> {
            put("type", "text_delta")
            put("contentIndex", ame.contentIndex)
            put("delta", ame.delta)
        }
        is AssistantMessageEvent.TextEnd -> {
            put("type", "text_end")
            put("contentIndex", ame.contentIndex)
            put("content", ame.content)
        }
        is AssistantMessageEvent.ThinkingStart -> {
            put("type", "thinking_start")
            put("contentIndex", ame.contentIndex)
        }
        is AssistantMessageEvent.ThinkingDelta -> {
            put("type", "thinking_delta")
            put("contentIndex", ame.contentIndex)
            put("delta", ame.delta)
        }
        is AssistantMessageEvent.ThinkingEnd -> {
            put("type", "thinking_end")
            put("contentIndex", ame.contentIndex)
            put("content", ame.content)
        }
        is AssistantMessageEvent.ToolCallStart -> {
            put("type", "toolcall_start")
            put("contentIndex", ame.contentIndex)
            val tc = asst?.content?.getOrNull(ame.contentIndex) as? ToolCall
            if (tc != null) {
                put("id", tc.id)
                put("toolName", tc.name)
            }
        }
        is AssistantMessageEvent.ToolCallDelta -> {
            put("type", "toolcall_delta")
            put("contentIndex", ame.contentIndex)
            put("delta", ame.delta)
        }
        is AssistantMessageEvent.ToolCallEnd -> {
            put("type", "toolcall_end")
            put("contentIndex", ame.contentIndex)
            put("toolCall", PiAiJson.encodeToJsonElement(ToolCall.serializer(), ame.toolCall))
        }
        is AssistantMessageEvent.Done -> {
            put("type", "done")
            put("reason", PiAiJson.encodeToJsonElement(StopReason.serializer(), ame.reason))
            put("message", PiAiJson.encodeToJsonElement(AssistantMessage.serializer(), ame.message))
        }
        is AssistantMessageEvent.Error -> {
            put("type", "error")
            put("reason", PiAiJson.encodeToJsonElement(StopReason.serializer(), ame.reason))
            put("error", PiAiJson.encodeToJsonElement(AssistantMessage.serializer(), ame.error))
        }
    }
}

@Serializable
public data class SessionTokenStats(
    val input: Long = 0L,
    val output: Long = 0L,
    val cacheRead: Long = 0L,
    val cacheWrite: Long = 0L,
    val total: Long = 0L,
)

@Serializable
public data class SessionStats(
    val sessionFile: String? = null,
    val sessionId: String,
    val userMessages: Int = 0,
    val assistantMessages: Int = 0,
    val toolCalls: Int = 0,
    val toolResults: Int = 0,
    val totalMessages: Int = 0,
    val tokens: SessionTokenStats = SessionTokenStats(),
    val cost: Double = 0.0,
)

public data class PromptOptions(
    val images: List<ImageContent> = emptyList(),
    val streamingBehavior: String? = null, // "steer" | "followUp" | null
    val expandTemplates: Boolean = true,
)

/**
 * Core high-level coding agent runtime shared by Print, JSON, RPC modes and Kotlin SDK callers.
 * Coordinates [Agent], [SessionManager], [SettingsManager], [ModelRegistry], auto-compaction, and auto-retry.
 */
public class AgentSession(
    public val cwd: String,
    public val agent: Agent,
    public var sessionManager: SessionManager,
    public val settingsManager: SettingsManager,
    public val modelRegistry: ModelRegistry,
    public val resources: LoadedResources,
    public val fs: FileSystem,
    public val processExecutor: ProcessExecutor,
    private val streamFn: StreamFn,
    public val authManager: AuthManager? = null,
    public val mcpManager: McpManager? = null,
    private val baseTools: List<AgentTool> = agent.tools,
    private val defaultSystemMessage: SystemMessage? = agent.messages.firstOrNull()?.asSystemOrNull(),
    public val projectTrustBlockedMcp: Boolean = false,
    private val onDispose: () -> Unit = {},
) {
    private val listeners = LinkedHashSet<suspend (AgentSessionEvent) -> Unit>()
    private var unsubscribeAgent: (() -> Unit)? = null
    private var unsubscribeMcp: (() -> Unit)? = null
    private var _isCompacting: Boolean = false
    private var lastAssistantMessage: AssistantMessage? = null

    init {
        bindAgentPersistence()
        unsubscribeMcp = mcpManager?.onToolsChanged { refreshMcpTools() }
    }

    public val stateFlow: StateFlow<AgentStateSnapshot> get() = agent.stateFlow
    public val state: AgentStateSnapshot get() = agent.state
    public val model: Model get() = agent.model
    public val thinkingLevel: ThinkingLevel get() = agent.thinkingLevel
    public val isStreaming: Boolean get() = agent.state.isStreaming
    public val isCompacting: Boolean get() = _isCompacting
    public val messages: List<AgentMessage> get() = agent.messages
    public val tools: List<AgentTool> get() = agent.tools
    public val sessionFile: String? get() = sessionManager.getSessionFile()
    public val sessionId: String get() = sessionManager.getSessionId()
    public val sessionName: String? get() = sessionManager.getSessionName()
    public val autoCompactionEnabled: Boolean get() = settingsManager.getCompactionSettings().enabled
    public val autoRetryEnabled: Boolean get() = settingsManager.getRetrySettings().enabled
    public val steeringMode: QueueMode get() = agent.steeringMode
    public val followUpMode: QueueMode get() = agent.followUpMode
    public val pendingMessageCount: Int get() = agent.pendingQueueCount()

    public fun subscribe(listener: suspend (AgentSessionEvent) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private suspend fun emit(event: AgentSessionEvent) {
        for (listener in listeners.toList()) {
            listener(event)
        }
    }

    private fun bindAgentPersistence() {
        unsubscribeAgent?.invoke()
        unsubscribeAgent = agent.subscribe { ev ->
            if (ev is AgentEvent.MessageEnd) {
                sessionManager.appendMessage(ev.message)
                ev.message.asAssistantOrNull()?.let { lastAssistantMessage = it }
            }
            emit(AgentSessionEvent.Agent(ev))
        }
    }

    /**
     * Send a prompt to the agent, expanding prompt templates if enabled, and handling
     * automatic context-overflow compaction and transient-error retries.
     */
    public suspend fun prompt(text: String, options: PromptOptions = PromptOptions()): String {
        val expanded = if (options.expandTemplates) {
            expandPromptTemplate(text, resources.promptTemplates)
        } else {
            text
        }

        if (isStreaming) {
            return when (options.streamingBehavior) {
                "steer" -> {
                    steer(expanded, options.images)
                    "steered"
                }
                "followUp" -> {
                    followUp(expanded, options.images)
                    "followed_up"
                }
                else -> throw IllegalStateException(
                    "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') or wait for idle.",
                )
            }
        }

        lastAssistantMessage = null
        agent.prompt(expanded, options.images)
        handlePostRunRecovery()
        emit(AgentSessionEvent.AgentSettled)
        return "started"
    }

    public fun steer(text: String, images: List<ImageContent> = emptyList()) {
        val expanded = expandPromptTemplate(text, resources.promptTemplates)
        agent.steer(UserMessage(text = expanded, images = images, timestamp = currentTimeMillis()).toAgentMessage())
    }

    public fun followUp(text: String, images: List<ImageContent> = emptyList()) {
        val expanded = expandPromptTemplate(text, resources.promptTemplates)
        agent.followUp(UserMessage(text = expanded, images = images, timestamp = currentTimeMillis()).toAgentMessage())
    }

    public fun clearQueue(): Pair<List<String>, List<String>> {
        val steering = agent.clearSteeringQueue().mapNotNull { it.asUserOrNull()?.let { u -> contentText(u.content) } }
        val followUps = agent.clearFollowUpQueue().mapNotNull { it.asUserOrNull()?.let { u -> contentText(u.content) } }
        return steering to followUps
    }

    public suspend fun abort() {
        agent.abort()
        agent.waitForIdle()
    }

    public suspend fun waitForIdle() {
        agent.waitForIdle()
    }

    public fun setModel(newModel: Model) {
        agent.model = newModel
        val clamped = clampThinkingLevel(newModel, agent.thinkingLevel)
        if (clamped != agent.thinkingLevel) {
            agent.thinkingLevel = clamped
            sessionManager.appendThinkingLevelChange(clamped.name.lowercase())
        }
        sessionManager.appendModelChange(newModel.provider, newModel.id)
    }

    public fun cycleModel(): Model? {
        val available = modelRegistry.getAvailable()
        if (available.isEmpty()) return null
        val curIdx = available.indexOfFirst { it.provider == model.provider && it.id == model.id }
        val next = available[(curIdx + 1) % available.size]
        setModel(next)
        return next
    }

    public fun getAvailableThinkingLevels(): List<ThinkingLevel> = availableThinkingLevels(model)

    public fun setThinkingLevel(level: ThinkingLevel) {
        val clamped = clampThinkingLevel(model, level)
        agent.thinkingLevel = clamped
        sessionManager.appendThinkingLevelChange(clamped.name.lowercase())
    }

    public fun cycleThinkingLevel(): ThinkingLevel? {
        val levels = getAvailableThinkingLevels()
        if (levels.size <= 1) return null
        val idx = levels.indexOf(thinkingLevel)
        val next = levels[(idx + 1) % levels.size]
        setThinkingLevel(next)
        return next
    }

    public fun setSteeringMode(mode: QueueMode) {
        agent.steeringMode = mode
        settingsManager.setSteeringMode(mode)
    }

    public fun setFollowUpMode(mode: QueueMode) {
        agent.followUpMode = mode
        settingsManager.setFollowUpMode(mode)
    }

    public fun setAutoCompactionEnabled(enabled: Boolean) {
        settingsManager.setCompactionEnabled(enabled)
    }

    public fun setAutoRetryEnabled(enabled: Boolean) {
        settingsManager.setRetryEnabled(enabled)
    }

    public fun setSessionName(name: String) {
        sessionManager.appendSessionInfo(name)
    }

    public fun getLastAssistantText(): String? {
        val last = agent.messages.lastOrNull { it.role == "assistant" }?.asAssistantOrNull() ?: return null
        return last.textContent()
    }

    /**
     * Manually compact the current session branch and reload compacted context into [agent].
     */
    public suspend fun compact(customInstructions: String? = null, reason: String = "manual"): CompactionResult {
        _isCompacting = true
        emit(AgentSessionEvent.CompactionStart(reason))
        try {
            val explicitKey = modelRegistry.getApiKeyOverride(model.provider)
            val authRes = if (explicitKey == null) authManager?.resolveAuth(model.provider) else null
            val apiKey = explicitKey ?: authRes?.auth?.apiKey ?: modelRegistry.resolveApiKey(model.provider)
            val (result, boundarySys) = compactBranch(
                branchEntries = sessionManager.getBranch(),
                model = model,
                streamFn = streamFn,
                apiKey = apiKey,
                headers = authRes?.auth?.headers,
                providerEnv = authRes?.env,
                settings = settingsManager.getCompactionSettings(),
                customInstructions = customInstructions,
            )
            sessionManager.appendCompaction(
                summary = result.summary,
                firstKeptEntryId = result.firstKeptEntryId,
                tokensBefore = result.tokensBefore,
                details = result.details,
                usage = result.usage,
                systemMessage = boundarySys,
            )
            val rebuilt = sessionManager.buildSessionContext()
            agent.messages = ensureSystemMessage(rebuilt.messages)
            emit(AgentSessionEvent.CompactionEnd(reason = reason, result = result))
            return result
        } catch (e: Throwable) {
            emit(AgentSessionEvent.CompactionEnd(reason = reason, result = null, errorMessage = e.message))
            throw e
        } finally {
            _isCompacting = false
        }
    }

    /**
     * Run a shell command directly in session context (like `!cmd` in Pi).
     */
    public suspend fun executeBash(command: String, excludeFromContext: Boolean = false): ProcessResult {
        val res = processExecutor.execute(command, cwd)
        val trunc = truncateTail(res.output)
        var fullOutputPath: String? = null
        if (trunc.truncated) {
            fullOutputPath = fs.createTempFile("pi-bash-", ".log")
            fs.writeText(fullOutputPath, res.output)
        }
        val bashMsg = BashExecutionMessage(
            command = command,
            output = trunc.content,
            exitCode = res.exitCode,
            cancelled = res.cancelled,
            truncated = trunc.truncated,
            fullOutputPath = fullOutputPath,
            excludeFromContext = excludeFromContext,
            timestamp = currentTimeMillis(),
        ).toAgentMessage()
        agent.messages = agent.messages + bashMsg
        sessionManager.appendMessage(bashMsg)
        return res
    }

    public fun newSession(parentSession: String? = null) {
        check(!isStreaming) { "Cannot start new session while streaming" }
        sessionManager.newSession(parentSession = parentSession)
        agent.reset()
        agent.messages = ensureSystemMessage(agent.messages)
        agent.sessionId = sessionManager.getSessionId()
    }

    public fun switchSession(sessionPath: String) {
        check(!isStreaming) { "Cannot switch session while streaming" }
        sessionManager = SessionManager.open(sessionPath, cwd, fs = fs)
        restoreFromSessionManager()
    }

    public fun fork(entryId: String): String? {
        check(!isStreaming) { "Cannot fork session while streaming" }
        val target = sessionManager.getEntry(entryId)
            ?: throw IllegalArgumentException("Entry not found: $entryId")
        val parentId = target.parentId
        val branched = if (parentId != null) {
            sessionManager.createBranchedSession(parentId)
        } else {
            SessionManager.create(cwd, sessionManager.getSessionDir(), fs)
        }
        sessionManager = branched
        restoreFromSessionManager()
        return (target as? dev.pi.coding.session.SessionMessageEntry)
            ?.message?.asUserOrNull()?.let { contentText(it.content) }
    }

    public fun getSessionStats(): SessionStats {
        var userCount = 0
        var assistantCount = 0
        var toolCallCount = 0
        var toolResultCount = 0
        var inTok = 0L
        var outTok = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var totalCost = 0.0

        for (msg in agent.messages) {
            when (msg.role) {
                "user" -> userCount++
                "assistant" -> {
                    assistantCount++
                    val asst = msg.asAssistantOrNull()
                    if (asst != null) {
                        toolCallCount += asst.toolCalls().size
                        inTok += asst.usage.input
                        outTok += asst.usage.output
                        cacheRead += asst.usage.cacheRead
                        cacheWrite += asst.usage.cacheWrite
                        totalCost += asst.usage.cost.total
                    }
                }
                "toolResult" -> toolResultCount++
            }
        }
        return SessionStats(
            sessionFile = sessionFile,
            sessionId = sessionId,
            userMessages = userCount,
            assistantMessages = assistantCount,
            toolCalls = toolCallCount,
            toolResults = toolResultCount,
            totalMessages = agent.messages.size,
            tokens = SessionTokenStats(
                input = inTok,
                output = outTok,
                cacheRead = cacheRead,
                cacheWrite = cacheWrite,
                total = inTok + outTok + cacheRead + cacheWrite,
            ),
            cost = totalCost,
        )
    }

    /**
     * Connects all enabled MCP servers configured in [mcpManager] and attaches their tools
     * and resource tools onto [agent].
     */
    public suspend fun connectMcpServers(): List<McpServerSnapshot> {
        val mgr = mcpManager ?: return emptyList()
        val snapshots = mgr.connectAll()
        refreshMcpTools()
        return snapshots
    }

    /**
     * Refreshes [agent.tools] by combining [baseTools] with all currently active MCP tools.
     */
    public fun refreshMcpTools() {
        val mgr = mcpManager ?: return
        val mcpTools = mgr.buildAgentTools()
        val combined = LinkedHashMap<String, AgentTool>()
        for (t in baseTools) combined[t.name] = t
        for (t in mcpTools) combined[t.name] = t
        agent.tools = combined.values.toList()
    }

    public suspend fun close() {
        runCatching { mcpManager?.closeAll() }
        dispose()
    }

    public fun dispose() {
        unsubscribeMcp?.invoke()
        unsubscribeMcp = null
        unsubscribeAgent?.invoke()
        unsubscribeAgent = null
        sessionManager.flush()
        onDispose()
    }

    private fun ensureSystemMessage(messages: List<AgentMessage>): List<AgentMessage> {
        val sys = defaultSystemMessage ?: return messages
        return if (messages.firstOrNull()?.role == "system") messages else listOf(sys.toAgentMessage()) + messages
    }

    private fun restoreFromSessionManager() {
        val ctx = sessionManager.buildSessionContext()
        agent.messages = ensureSystemMessage(ctx.messages)
        agent.sessionId = sessionManager.getSessionId()
        ctx.model?.let { ref ->
            modelRegistry.find(ref.provider, ref.modelId)?.let { agent.model = it }
        }
        if (sessionManager.getBranch().any { it is dev.pi.coding.session.ThinkingLevelChangeEntry }) {
            ThinkingLevel.entries.firstOrNull { it.name.equals(ctx.thinkingLevel, ignoreCase = true) }?.let {
                agent.thinkingLevel = it
            }
        }
    }

    private fun rewindTrailingErrorEntry(failedAssistant: AssistantMessage) {
        val leafId = sessionManager.getLeafId()
        val leafEntry = leafId?.let { sessionManager.getEntry(it) }
        if (leafEntry is dev.pi.coding.session.SessionMessageEntry &&
            leafEntry.message.asAssistantOrNull() == failedAssistant
        ) {
            sessionManager.branch(leafEntry.parentId)
        }
        if (agent.messages.lastOrNull()?.asAssistantOrNull() == failedAssistant) {
            agent.messages = agent.messages.dropLast(1)
        }
    }

    private suspend fun handlePostRunRecovery() {
        val last = lastAssistantMessage ?: return

        // 1. Overflow auto-compaction + retry
        if (autoCompactionEnabled && isContextOverflow(last, model.contextWindow)) {
            if (last.stopReason == StopReason.ERROR) {
                rewindTrailingErrorEntry(last)
            }
            compact(reason = "overflow")
            lastAssistantMessage = null
            agent.continueRun()
            return
        }

        // 2. Transient provider error auto-retry
        val retrySettings = settingsManager.getRetrySettings()
        if (retrySettings.enabled && last.stopReason == StopReason.ERROR && isTransientRetryableError(last.errorMessage)) {
            var attempt = 1
            var latestErr = last.errorMessage ?: "Transient error"
            var failedMsg: AssistantMessage = last
            while (attempt <= retrySettings.maxRetries) {
                val delayMs = min(
                    (retrySettings.baseDelayMs * 2.0.pow(attempt - 1)).toLong(),
                    retrySettings.maxDelayMs,
                )
                emit(AgentSessionEvent.AutoRetryStart(attempt, retrySettings.maxRetries, delayMs, latestErr))
                delay(delayMs)
                rewindTrailingErrorEntry(failedMsg)
                lastAssistantMessage = null
                agent.continueRun()
                val retried = lastAssistantMessage
                if (retried == null || retried.stopReason != StopReason.ERROR) {
                    emit(AgentSessionEvent.AutoRetryEnd(success = true, attempt = attempt))
                    break
                }
                failedMsg = retried
                latestErr = retried.errorMessage ?: "Transient error"
                if (!isTransientRetryableError(latestErr) || attempt == retrySettings.maxRetries) {
                    emit(AgentSessionEvent.AutoRetryEnd(success = false, attempt = attempt, finalError = latestErr))
                    break
                }
                attempt++
            }
        }

        // 3. Proactive threshold auto-compaction after successful turn
        val after = lastAssistantMessage
        if (autoCompactionEnabled && after != null && after.stopReason != StopReason.ERROR && after.stopReason != StopReason.ABORTED) {
            val tokens = estimateContextTokens(agent.messages)
            if (shouldCompact(tokens, model.contextWindow, settingsManager.getCompactionSettings())) {
                runCatching { compact(reason = "threshold") }
            }
        }
    }

    private fun isTransientRetryableError(errorMessage: String?): Boolean {
        if (errorMessage.isNullOrBlank()) return false
        val lower = errorMessage.lowercase()
        return listOf("429", "rate limit", "overloaded", "500", "502", "503", "504", "timeout", "connection reset", "temporarily unavailable")
            .any { it in lower }
    }
}
