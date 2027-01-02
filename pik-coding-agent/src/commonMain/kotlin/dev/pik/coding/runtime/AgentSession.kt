package dev.pik.coding.runtime

import dev.pik.agent.Agent
import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentStateSnapshot
import dev.pik.agent.AgentTool
import dev.pik.agent.QueueMode
import dev.pik.agent.StreamFn
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asLlmOrNull
import dev.pik.agent.asSystemOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.agent.isMessageHistoryExtension
import dev.pik.agent.toAgentMessage
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.ai.model.clampThinkingLevel
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.model.isCliProvider
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.resolveEffectivePermissionPolicy
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.cli.session.CliSessionBinding
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentSystemMessage
import dev.pik.ai.util.isContextOverflow
import dev.pik.ai.util.isRetryableProviderErrorMessage
import dev.pik.coding.compaction.CompactionResult
import dev.pik.coding.compaction.ContextEstimateSource
import dev.pik.coding.compaction.ContextUsageSnapshot
import dev.pik.coding.compaction.calculateContextTokens
import dev.pik.coding.compaction.collectEntriesForBranchSummary
import dev.pik.coding.compaction.compactBranch
import dev.pik.coding.compaction.estimateContextTokens
import dev.pik.coding.compaction.estimateMessageTokens
import dev.pik.coding.compaction.findActiveCompactionStartIndex
import dev.pik.coding.compaction.findCutPointIndex
import dev.pik.coding.compaction.generateBranchSummary
import dev.pik.coding.compaction.shouldCompact
import dev.pik.coding.extensions.BeforeCompactContext
import dev.pik.coding.extensions.BeforeTreeNavigateContext
import dev.pik.coding.extensions.ExtensionCommand
import dev.pik.coding.extensions.ExtensionContext
import dev.pik.coding.extensions.ExtensionRegistry
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.extensions.InputHookAction
import dev.pik.coding.extensions.InputHookContext
import dev.pik.coding.extensions.LoadedExtensionInfo
import dev.pik.coding.extensions.NoOpExtensionUiContext
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.mcp.McpServerSnapshot
import dev.pik.coding.mcp.formatMcpPromptResult
import dev.pik.coding.messages.BashExecutionMessage
import dev.pik.coding.messages.CustomAppMessage
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.resources.BuildSystemPromptOptions
import dev.pik.coding.resources.LoadedResources
import dev.pik.coding.resources.ModelsConfigLoader
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.buildInitialSystemMessage
import dev.pik.coding.resources.expandPromptTemplate
import dev.pik.coding.resources.parseFrontmatter
import dev.pik.coding.sdk.buildForwardedMcpSpecs
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.DEFAULT_MAX_BYTES
import dev.pik.coding.tools.truncateTail
import dev.pik.mcp.config.McpServerConfig
import dev.pik.mcp.oauth.McpAuthProvider
import dev.pik.mcp.transport.McpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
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
    public data class TreeNavigated(
        val oldLeafId: String?,
        val newLeafId: String?,
        val summarized: Boolean = false,
        val fromHook: Boolean = false,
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
                    put("usage", PikAiJson.encodeToJsonElement(Usage.serializer(), asst.usage))
                }
                put("assistantMessageEvent", ameJson)
            }
        }
        else -> PikAiJson.encodeToJsonElement(AgentEvent.serializer(), ev).jsonObject
    }
    is AgentSessionEvent.CompactionStart -> buildJsonObject {
        put("type", "compaction_start")
        put("reason", reason)
    }
    is AgentSessionEvent.CompactionEnd -> buildJsonObject {
        put("type", "compaction_end")
        put("reason", reason)
        result?.let { put("result", PikAiJson.encodeToJsonElement(CompactionResult.serializer(), it)) }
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
    is AgentSessionEvent.TreeNavigated -> buildJsonObject {
        put("type", "tree_navigated")
        oldLeafId?.let { put("oldLeafId", it) }
        newLeafId?.let { put("newLeafId", it) }
        put("summarized", summarized)
        put("fromHook", fromHook)
    }
    AgentSessionEvent.AgentSettled -> buildJsonObject {
        put("type", "agent_settled")
    }
}

private val EMPTY_USAGE: Usage = Usage.empty()
private val EMPTY_USAGE_JSON: String = PikAiJson.encodeToString(Usage.serializer(), EMPTY_USAGE)

private fun isZeroUsage(u: Usage): Boolean =
    u === EMPTY_USAGE || (
        u.input == 0L &&
            u.output == 0L &&
            u.cacheRead == 0L &&
            u.cacheWrite == 0L &&
            u.totalTokens == 0L &&
            u.contextTokens == null &&
            u.contextWindow == null &&
            u.cost.input == 0.0 &&
            u.cost.output == 0.0 &&
            u.cost.cacheRead == 0.0 &&
            u.cost.cacheWrite == 0.0 &&
            u.cost.total == 0.0
        )

/**
 * Direct zero-DOM wire serializer for [AgentSessionEvent] used by JSON/RPC modes.
 * Produces output semantically and structurally identical to `PikAiJson.encodeToString(toJsonWireObject())`
 * while eliminating intermediate `JsonObject`/`LinkedHashMap` DOM allocations and redundant `Usage` encoding.
 */
public fun AgentSessionEvent.toJsonWireString(): String = when (this) {
    is AgentSessionEvent.Agent -> when (val ev = event) {
        is AgentEvent.MessageUpdate -> encodeCompactMessageUpdateString(ev)
        else -> PikAiJson.encodeToString(AgentEvent.serializer(), ev)
    }
    is AgentSessionEvent.CompactionStart -> buildString(48 + reason.length) {
        append("{\"type\":\"compaction_start\",\"reason\":")
        appendJsonEscapedString(this, reason)
        append('}')
    }
    is AgentSessionEvent.CompactionEnd -> buildString(96 + reason.length) {
        append("{\"type\":\"compaction_end\",\"reason\":")
        appendJsonEscapedString(this, reason)
        if (result != null) {
            append(",\"result\":")
            append(PikAiJson.encodeToString(CompactionResult.serializer(), result))
        }
        append(",\"aborted\":").append(aborted)
        if (errorMessage != null) {
            append(",\"errorMessage\":")
            appendJsonEscapedString(this, errorMessage)
        }
        append('}')
    }
    is AgentSessionEvent.AutoRetryStart -> buildString(96 + errorMessage.length) {
        append("{\"type\":\"auto_retry_start\",\"attempt\":").append(attempt)
        append(",\"maxAttempts\":").append(maxAttempts)
        append(",\"delayMs\":").append(delayMs)
        append(",\"errorMessage\":")
        appendJsonEscapedString(this, errorMessage)
        append('}')
    }
    is AgentSessionEvent.AutoRetryEnd -> buildString(64 + (finalError?.length ?: 0)) {
        append("{\"type\":\"auto_retry_end\",\"success\":").append(success)
        append(",\"attempt\":").append(attempt)
        if (finalError != null) {
            append(",\"finalError\":")
            appendJsonEscapedString(this, finalError)
        }
        append('}')
    }
    is AgentSessionEvent.TreeNavigated -> buildString(96) {
        append("{\"type\":\"tree_navigated\"")
        if (oldLeafId != null) {
            append(",\"oldLeafId\":")
            appendJsonEscapedString(this, oldLeafId)
        }
        if (newLeafId != null) {
            append(",\"newLeafId\":")
            appendJsonEscapedString(this, newLeafId)
        }
        append(",\"summarized\":").append(summarized)
        append(",\"fromHook\":").append(fromHook)
        append('}')
    }
    AgentSessionEvent.AgentSettled -> "{\"type\":\"agent_settled\"}"
}

private fun encodeCompactMessageUpdateString(ev: AgentEvent.MessageUpdate): String {
    val asst = ev.message.asAssistantOrNull()
    val ame = ev.assistantMessageEvent
    val usageJson = when {
        asst == null -> null
        isZeroUsage(asst.usage) -> EMPTY_USAGE_JSON
        else -> PikAiJson.encodeToString(Usage.serializer(), asst.usage)
    }
    val baseCap = 144 + (usageJson?.length ?: 0)
    val estCap = when (ame) {
        is AssistantMessageEvent.TextDelta -> baseCap + ame.delta.length
        is AssistantMessageEvent.ThinkingDelta -> baseCap + ame.delta.length
        is AssistantMessageEvent.ToolCallDelta -> baseCap + ame.delta.length
        is AssistantMessageEvent.TextEnd -> baseCap + ame.content.length
        is AssistantMessageEvent.ThinkingEnd -> baseCap + ame.content.length
        else -> baseCap + 128
    }
    return buildString(estCap) {
        append("{\"type\":\"message_update\"")
        if (usageJson != null) {
            append(",\"usage\":")
            append(usageJson)
        }
        append(",\"assistantMessageEvent\":{")
        when (ame) {
            is AssistantMessageEvent.Start -> append("\"type\":\"start\"")
            is AssistantMessageEvent.TextStart -> {
                append("\"type\":\"text_start\",\"contentIndex\":").append(ame.contentIndex)
            }
            is AssistantMessageEvent.TextDelta -> {
                append("\"type\":\"text_delta\",\"contentIndex\":").append(ame.contentIndex).append(",\"delta\":")
                appendJsonEscapedString(this, ame.delta)
            }
            is AssistantMessageEvent.TextEnd -> {
                append("\"type\":\"text_end\",\"contentIndex\":").append(ame.contentIndex).append(",\"content\":")
                appendJsonEscapedString(this, ame.content)
            }
            is AssistantMessageEvent.ThinkingStart -> {
                append("\"type\":\"thinking_start\",\"contentIndex\":").append(ame.contentIndex)
            }
            is AssistantMessageEvent.ThinkingDelta -> {
                append("\"type\":\"thinking_delta\",\"contentIndex\":").append(ame.contentIndex).append(",\"delta\":")
                appendJsonEscapedString(this, ame.delta)
            }
            is AssistantMessageEvent.ThinkingEnd -> {
                append("\"type\":\"thinking_end\",\"contentIndex\":").append(ame.contentIndex).append(",\"content\":")
                appendJsonEscapedString(this, ame.content)
            }
            is AssistantMessageEvent.ToolCallStart -> {
                append("\"type\":\"toolcall_start\",\"contentIndex\":").append(ame.contentIndex)
                val tc = asst?.content?.getOrNull(ame.contentIndex) as? ToolCall
                if (tc != null) {
                    append(",\"id\":")
                    appendJsonEscapedString(this, tc.id)
                    append(",\"toolName\":")
                    appendJsonEscapedString(this, tc.name)
                }
            }
            is AssistantMessageEvent.ToolCallDelta -> {
                append("\"type\":\"toolcall_delta\",\"contentIndex\":").append(ame.contentIndex).append(",\"delta\":")
                appendJsonEscapedString(this, ame.delta)
            }
            is AssistantMessageEvent.ToolCallEnd -> {
                append("\"type\":\"toolcall_end\",\"contentIndex\":").append(ame.contentIndex).append(",\"toolCall\":")
                append(PikAiJson.encodeToString(ToolCall.serializer(), ame.toolCall))
            }
            is AssistantMessageEvent.Done -> {
                append("\"type\":\"done\",\"reason\":")
                append(PikAiJson.encodeToString(StopReason.serializer(), ame.reason))
                append(",\"message\":")
                append(PikAiJson.encodeToString(AssistantMessage.serializer(), ame.message))
            }
            is AssistantMessageEvent.Error -> {
                append("\"type\":\"error\",\"reason\":")
                append(PikAiJson.encodeToString(StopReason.serializer(), ame.reason))
                append(",\"error\":")
                append(PikAiJson.encodeToString(AssistantMessage.serializer(), ame.error))
            }
        }
        append("}}")
    }
}

private val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()

internal fun appendJsonEscapedString(sb: StringBuilder, value: String) {
    sb.append('"')
    val len = value.length
    var runStart = 0
    var i = 0
    while (i < len) {
        val c = value[i]
        val esc: String? = when (c) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (c.code < 0x20) "" else null
        }
        if (esc != null) {
            if (i > runStart) sb.append(value, runStart, i)
            if (esc.isNotEmpty()) {
                sb.append(esc)
            } else {
                val code = c.code
                sb.append("\\u00")
                sb.append(HEX_DIGITS[(code ushr 4) and 0xF])
                sb.append(HEX_DIGITS[code and 0xF])
            }
            runStart = i + 1
        }
        i++
    }
    if (runStart < len) sb.append(value, runStart, len)
    sb.append('"')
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
            put("toolCall", PikAiJson.encodeToJsonElement(ToolCall.serializer(), ame.toolCall))
        }
        is AssistantMessageEvent.Done -> {
            put("type", "done")
            put("reason", PikAiJson.encodeToJsonElement(StopReason.serializer(), ame.reason))
            put("message", PikAiJson.encodeToJsonElement(AssistantMessage.serializer(), ame.message))
        }
        is AssistantMessageEvent.Error -> {
            put("type", "error")
            put("reason", PikAiJson.encodeToJsonElement(StopReason.serializer(), ame.reason))
            put("error", PikAiJson.encodeToJsonElement(AssistantMessage.serializer(), ame.error))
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

public data class ReloadResourcesResult(
    val contextFileCount: Int,
    val skillCount: Int,
    val promptTemplateCount: Int,
    val customModelCount: Int,
    val diagnostics: List<String> = emptyList(),
    val mcpServerCount: Int = 0,
    val mcpConfigChanged: Boolean = false,
)

public data class ReloadMcpResult(
    val snapshots: List<McpServerSnapshot>,
    val configChanged: Boolean,
    val diagnostics: List<String> = emptyList(),
)

public data class NavigateTreeOptions(
    val summarize: Boolean = false,
    val customInstructions: String? = null,
    val replaceInstructions: Boolean = false,
    val label: String? = null,
)

@Serializable
public data class NavigateTreeResult(
    val cancelled: Boolean = false,
    val newLeafId: String? = null,
    val summaryText: String? = null,
    val editorText: String? = null,
    val fromHook: Boolean = false,
)

/**
 * Core high-level coding agent runtime shared by Print, JSON, RPC modes and Kotlin SDK callers.
 * Coordinates [Agent], [SessionManager], [SettingsManager], [ModelRegistry], auto-compaction, and auto-retry.
 */
public class AgentSession(
    public val cwd: String,
    public val agent: Agent,
    sessionManager: SessionManager,
    public val settingsManager: SettingsManager,
    public val modelRegistry: ModelRegistry,
    resources: LoadedResources,
    public val fs: FileSystem,
    public val processExecutor: ProcessExecutor,
    private val streamFn: StreamFn,
    public val authManager: AuthManager? = null,
    mcpManager: McpManager? = null,
    public val cliBackendRegistry: CliBackendRegistry? = null,
    cliBindingStore: SessionManagerCliBindingStore? = null,
    initialCliPermissionOverride: CliPermissionPolicy? = null,
    initialCliProtocolOverride: CliProtocolMode? = null,
    initialCustomCliModels: List<Model> = emptyList(),
    private val baseTools: List<AgentTool> = agent.tools,
    private var defaultSystemMessage: SystemMessage? = agent.messages.firstOrNull()?.asSystemOrNull(),
    projectTrustBlockedMcp: Boolean = false,
    public val agentDir: String? = null,
    private val modelsConfigPath: String? = null,
    private val projectTrusted: Boolean = false,
    private val includeContextFiles: Boolean = true,
    private val includeSkills: Boolean = true,
    private val includePromptTemplates: Boolean = true,
    private val customSystemPrompt: String? = null,
    private val appendSystemPrompt: List<String> = emptyList(),
    forwardedMcpServers: List<CliMcpServerSpec> = emptyList(),
    private val cliDebugLogSink: ((direction: String, line: String) -> Unit)? = null,
    public val extensionRegistry: ExtensionRegistry = ExtensionRegistry.EMPTY,
    public val modelFallbackMessage: String? = null,
    private val ownsMcpManager: Boolean = true,
    private val ownsCliBackendRegistry: Boolean = true,
    public val enableMcp: Boolean = true,
    private val programmaticMcpServers: Map<String, McpServerConfig> = emptyMap(),
    private val mcpTransportFactory: ((name: String, config: McpServerConfig, authProvider: McpAuthProvider?) -> McpTransport)? = null,
    private val hasExplicitForwardedMcpServers: Boolean = false,
    private val hasExternalMcpManager: Boolean = !ownsMcpManager,
    initialMinValidUsageIndex: Int = 0,
    private val onDispose: () -> Unit = {},
) {
    internal val turnStreamFn: StreamFn get() = streamFn
    public val isProjectTrusted: Boolean get() = projectTrusted
    public val settingsLoadWarnings: List<String> get() = settingsManager.loadWarnings
    public var resources: LoadedResources = resources
        private set

    @Volatile
    public var mcpManager: McpManager? = mcpManager
        private set

    @Volatile
    public var projectTrustBlockedMcp: Boolean = projectTrustBlockedMcp
        private set

    @Volatile
    public var forwardedMcpServers: List<CliMcpServerSpec> = forwardedMcpServers
        private set

    private val retiredMcpManagers = mutableListOf<McpManager>()

    public fun effectiveCliMcpMode(): CliMcpMode = settingsManager.getCliBackendsSettings().mcpMode

    /**
     * Active UI context for extensions (`InteractiveMode` modals, `RpcMode` JSONL bridge, or no-op).
     */
    @Volatile
    public var uiContext: ExtensionUiContext = NoOpExtensionUiContext

    @Volatile
    public var cliPermissionOverride: CliPermissionPolicy? = initialCliPermissionOverride

    @Volatile
    public var cliProtocolOverride: CliProtocolMode? = initialCliProtocolOverride

    public fun effectiveCliPermissionPolicy(): CliPermissionPolicy = resolveEffectivePermissionPolicy(
        explicitOverride = cliPermissionOverride,
        settingsPolicy = settingsManager.getCliBackendsSettings().permissionPolicy,
        hasUi = uiContext.hasUi,
        projectTrusted = projectTrusted,
    )

    private val persistentCliBindingStore: SessionManagerCliBindingStore =
        cliBindingStore ?: SessionManagerCliBindingStore { sessionManager }

    public fun currentCliBinding(providerId: String = model.provider): CliSessionBinding? =
        persistentCliBindingStore.findLatestBindingOnBranch(providerId)

    @Volatile
    private var customCliModels: List<Model> = initialCustomCliModels

    public data class CliModelRefreshResult(
        val discoveredCount: Int,
        val changed: Boolean,
    )

    /**
     * Asynchronously discovers models exposed by enabled local CLI backends, reconciles them into
     * [modelRegistry], and reports both total discovered models and whether registry or active model
     * metadata actually changed.
     */
    public suspend fun refreshCliModelsDetailed(forceRefresh: Boolean = false): CliModelRefreshResult {
        val reg = cliBackendRegistry ?: return CliModelRefreshResult(0, changed = false)
        val cliSettings = settingsManager.getCliBackendsSettings()
        val discoveredByProvider = reg.discoverModelsByProvider(cliSettings, forceRefresh = forceRefresh)
        val syncResult = reg.syncModelsToRegistryWithStatus(
            registry = modelRegistry,
            discoveredByProvider = discoveredByProvider,
            settings = cliSettings,
            preservedModels = customCliModels,
        )
        var changed = syncResult.registryChanged
        // Upgrade active CLI model metadata in-place (e.g. cold-start placeholder gains thinkingLevelMap/contextWindow).
        val cur = agent.model
        if (cur.isCliBackend) {
            val refreshed = modelRegistry.find(cur.provider, cur.id)
            if (refreshed != null && refreshed != cur) {
                agent.model = refreshed
                changed = true
                val clamped = clampThinkingLevel(refreshed, agent.thinkingLevel)
                if (clamped != agent.thinkingLevel) {
                    agent.thinkingLevel = clamped
                }
            }
        }
        return CliModelRefreshResult(discoveredCount = syncResult.discoveredCount, changed = changed)
    }

    /**
     * Asynchronously discovers models exposed by enabled local CLI backends and reconciles them into [modelRegistry].
     * Providers with discovered models replace their fallback `default` entry; providers whose discovery returns
     * empty retain/restore their `default` fallback.
     */
    public suspend fun refreshCliModels(forceRefresh: Boolean = false): Int =
        refreshCliModelsDetailed(forceRefresh = forceRefresh).discoveredCount

    /**
     * Background pre-warms the currently selected CLI backend's warm process connection
     * so the user's first prompt incurs minimal local cold-start latency.
     */
    public suspend fun prewarmActiveCliBackend(): Boolean {
        val reg = cliBackendRegistry ?: return false
        val current = model
        if (!current.isCliBackend) return false
        val cliSettings = settingsManager.getCliBackendsSettings()
        return reg.prewarm(
            providerId = current.provider,
            cwd = sessionManager.getCwd(),
            settings = cliSettings,
            permissionPolicy = effectiveCliPermissionPolicy(),
            projectTrusted = projectTrusted,
            explicitSystemPrompt = customSystemPrompt,
            appendSystemPrompt = appendSystemPrompt,
            mcpMode = cliSettings.mcpMode,
            forwardedMcpServers = if (cliSettings.mcpMode == CliMcpMode.MERGE_PI) forwardedMcpServers else emptyList(),
            debugLogSink = cliDebugLogSink,
            initialModelId = current.id,
            initialThinkingLevel = thinkingLevel,
        )
    }

    private val listenerLock: PikLock = createPikLock()
    private val listeners = LinkedHashSet<suspend (AgentSessionEvent) -> Unit>()
    @Volatile
    private var listenersSnapshot: List<suspend (AgentSessionEvent) -> Unit> = emptyList()
    private var unsubscribeAgent: (() -> Unit)? = null
    private var unsubscribeMcp: (() -> Unit)? = null
    // Never hold the lock across a suspension. A manager can be reused by newSession,
    // and a branch can be revisited, so identity or leaf ID alone is insufficient.
    private val sessionLock = createPikLock()
    @Volatile
    private var revision = 0L
    private var activePrompts = 0
    private var promptRunning = false
    private var abortRequested = false
    private var compactionAbortRequested = false
    private var systemPromptDirty = false
    private var activeRecoveryJob: Job? = null
    private var activeCompactionJob: Job? = null
    private var compacting: Operation? = null
    private data class Operation(val manager: SessionManager, val id: String, val revision: Long)

    @Volatile
    public var sessionManager: SessionManager = sessionManager
        set(value) = sessionLock.withLock {
            requireIdle()
            if (field !== value) {
                field.flushPending()
                field = value
                revision++
            }
        }

    private fun requireIdle() {
        check(!isStreaming && !promptRunning && activePrompts == 0) {
            "Cannot switch session during a prompt or retry"
        }
    }

    private fun operation() = Operation(sessionManager, sessionId, revision)
    private fun isCurrent(op: Operation) =
        op.revision == revision && op.manager === sessionManager && op.id == sessionId

    private fun checkCurrent(op: Operation) {
        check(isCurrent(op)) { "Session or branch changed during operation" }
    }

    @Volatile
    private var lastAssistantMessage: AssistantMessage? = null
    @Volatile
    private var overflowRecoveryAttempted: Boolean = false

    public val isBusy: Boolean
        get() = sessionLock.withLock {
            isStreaming || promptRunning || activePrompts > 0 || compacting?.let(::isCurrent) == true || activeRecoveryJob?.isActive == true
        }

    // Incremental SessionStats accumulator so repeated footer renders and stats queries stay O(1) amortized
    private var statsRef: List<AgentMessage>? = null
    private var statsEntryCount: Int = -1
    private var statsLastEntryId: String? = null
    private var statsSessionRev: Long = -1L
    private var statsMsgCount: Int = -1
    private var statsUserCount: Int = 0
    private var statsAssistantCount: Int = 0
    private var statsToolCallCount: Int = 0
    private var statsToolResultCount: Int = 0
    private var statsInTok: Long = 0L
    private var statsOutTok: Long = 0L
    private var statsCacheRead: Long = 0L
    private var statsCacheWrite: Long = 0L
    private var statsTotalCost: Double = 0.0
    private var statsCachedResult: SessionStats? = null

    // Incremental O(1) ContextUsage tracker (lock-free fast path on warm reads; O(1) per message append)
    private class FastContextCache(
        val msgsRef: List<AgentMessage>,
        val modelRef: Model,
        val sessionRev: Long,
        val liveVersion: Long,
        val snapshot: ContextUsageSnapshot,
    )

    @Volatile
    private var ctxLiveVersion: Long = 0L
    @Volatile
    private var ctxFastCache: FastContextCache? = null
    private var ctxMsgsRef: List<AgentMessage>? = null
    private var ctxModelRef: Model? = null
    private var ctxSessionRev: Long = -1L
    private var ctxMinValidUsageIdx: Int = initialMinValidUsageIndex.coerceAtLeast(0)
    private var ctxHasAnchor: Boolean = false
    private var ctxAnchorTokens: Long = 0L
    private var ctxAnchorWindow: Int? = null
    private var ctxTrailingTokens: Long = 0L
    private var ctxSawForeignAssistant: Boolean = false
    private var ctxLiveProvider: String? = null
    private var ctxLiveTokens: Long? = null
    private var ctxLiveWindow: Int? = null
    private var ctxLiveCompacted: Boolean = false
    private var ctxPostCliCompactionUnknown: Boolean = false

    init {
        bindAgentPersistence()
        unsubscribeMcp = mcpManager?.onToolsChanged { refreshMcpTools() }
        for (handler in extensionRegistry.sessionEventHandlers) {
            subscribe { ev ->
                try {
                    handler(ev)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Isolate buggy extension event handlers so they cannot disrupt persistence, UI, or RPC.
                }
            }
        }
    }

    public val loadedExtensions: List<LoadedExtensionInfo> get() = extensionRegistry.loadedExtensions
    public val extensionCommands: List<ExtensionCommand> get() = extensionRegistry.commands

    public val stateFlow: StateFlow<AgentStateSnapshot> get() = agent.stateFlow
    public val state: AgentStateSnapshot get() = agent.state
    public val model: Model get() = agent.model
    public val thinkingLevel: ThinkingLevel get() = agent.thinkingLevel
    public val isStreaming: Boolean get() = agent.state.isStreaming
    public val isCompacting: Boolean get() = sessionLock.withLock { compacting?.let(::isCurrent) == true }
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
        listenerLock.withLock {
            listeners.add(listener)
            listenersSnapshot = listeners.toList()
        }
        return {
            listenerLock.withLock {
                if (listeners.remove(listener)) {
                    listenersSnapshot = listeners.toList()
                }
            }
        }
    }

    private suspend fun emit(event: AgentSessionEvent) {
        val snap = listenersSnapshot
        var firstError: Throwable? = null
        for (i in snap.indices) {
            try {
                snap[i](event)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                if (firstError == null) firstError = e
            }
        }
        if (firstError != null) throw firstError
    }

    private fun bindAgentPersistence() {
        unsubscribeAgent?.invoke()
        unsubscribeAgent = agent.subscribe { ev ->
            when (ev) {
                is AgentEvent.MessageEnd -> {
                    sessionManager.appendMessage(ev.message)
                    val asst = ev.message.asAssistantOrNull()
                    if (asst != null) {
                        lastAssistantMessage = asst
                        if (asst.stopReason != StopReason.ERROR &&
                            asst.stopReason != StopReason.ABORTED &&
                            calculateContextTokens(asst.usage) > 0L
                        ) {
                            sessionLock.withLock {
                                ctxPostCliCompactionUnknown = false
                                ctxLiveCompacted = false
                                ctxLiveVersion++
                            }
                        }
                    }
                }
                is AgentEvent.AgentEnd -> {
                    sessionLock.withLock {
                        if (ctxLiveTokens != null) {
                            ctxLiveTokens = null
                            ctxLiveVersion++
                        }
                    }
                }
                else -> Unit
            }
            emit(AgentSessionEvent.Agent(ev))
        }
    }

    /**
     * Send a prompt to the agent, expanding prompt templates if enabled, and handling
     * automatic context-overflow compaction and transient-error retries.
     */
    public suspend fun prompt(text: String, options: PromptOptions = PromptOptions()): String {
        sessionLock.withLock { activePrompts++ }
        try {
            return runPrompt(text, options)
        } finally {
            sessionLock.withLock { activePrompts-- }
        }
    }

    private suspend fun runPrompt(text: String, options: PromptOptions): String {
        var effectiveText = text
        var effectiveImages = options.images
        if (extensionRegistry.hasInputHooks) {
            val hookRes = extensionRegistry.runInputHooks(
                InputHookContext(text = effectiveText, images = effectiveImages, source = "prompt", ui = uiContext),
            )
            when (hookRes.action) {
                InputHookAction.HANDLED -> return "handled"
                InputHookAction.TRANSFORM -> {
                    if (hookRes.text != null) effectiveText = hookRes.text
                    if (hookRes.images != null) effectiveImages = hookRes.images
                }
                InputHookAction.CONTINUE -> Unit
            }
        }
        val expanded = if (options.expandTemplates) {
            expandUserInput(effectiveText)
        } else {
            effectiveText
        }

        val busyAction = sessionLock.withLock {
            if (isStreaming || promptRunning) {
                options.streamingBehavior ?: "__BUSY__"
            } else if (compacting?.let(::isCurrent) == true) {
                "__COMPACTING__"
            } else {
                promptRunning = true
                abortRequested = false
                null
            }
        }

        when (busyAction) {
            "steer" -> {
                enqueueSteer(expanded, effectiveImages)
                return "steered"
            }
            "followUp" -> {
                enqueueFollowUp(expanded, effectiveImages)
                return "followed_up"
            }
            "__COMPACTING__" -> throw IllegalStateException("Cannot send prompt while compacting.")
            "__BUSY__" -> throw IllegalStateException(
                "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') or wait for idle.",
            )
            null -> Unit
            else -> throw IllegalStateException(
                "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') or wait for idle.",
            )
        }

        try {
            sessionLock.withLock {
                if (systemPromptDirty) {
                    rebuildActiveSystemPromptLocked()
                    systemPromptDirty = false
                }
            }
            lastAssistantMessage = null
            overflowRecoveryAttempted = false
            agent.prompt(expanded, effectiveImages)
            handlePostRunRecovery()
            // Drain any steer/followUp messages queued while handlePostRunRecovery() ran (e.g. during auto-compaction/retry).
            while (!sessionLock.withLock { abortRequested } && agent.pendingQueueCount() > 0) {
                lastAssistantMessage = null
                overflowRecoveryAttempted = false
                agent.continueRun()
                handlePostRunRecovery()
            }
            emit(AgentSessionEvent.AgentSettled)
            return "started"
        } finally {
            sessionLock.withLock {
                promptRunning = false
                if (systemPromptDirty && !isStreaming && compacting?.let(::isCurrent) != true) {
                    rebuildActiveSystemPromptLocked()
                    systemPromptDirty = false
                }
            }
        }
    }

    public fun steer(text: String, images: List<ImageContent> = emptyList()) {
        val expanded = expandPromptTemplate(expandSkillCommand(text), resources.promptTemplates)
        enqueueSteer(expanded, images)
    }

    private fun enqueueSteer(expandedText: String, images: List<ImageContent>) {
        agent.steer(UserMessage(text = expandedText, images = images, timestamp = currentTimeMillis()).toAgentMessage())
    }

    private suspend fun expandUserInput(text: String): String {
        val trimmed = text.trim()
        if (trimmed.startsWith("/mcp:")) {
            val expandedMcp = expandMcpPromptCommand(trimmed)
            if (expandedMcp != null) return expandedMcp
        }
        return expandPromptTemplate(expandSkillCommand(text), resources.promptTemplates)
    }

    private suspend fun expandMcpPromptCommand(text: String): String? {
        val mgr = mcpManager ?: return null
        val rest = text.removePrefix("/mcp:")
        val spaceIdx = rest.indexOfFirst { it.isWhitespace() }
        val target = if (spaceIdx < 0) rest else rest.substring(0, spaceIdx)
        val rawArgs = if (spaceIdx < 0) "" else rest.substring(spaceIdx + 1).trim()
        val colonIdx = target.indexOf(':')
        if (colonIdx <= 0 || colonIdx >= target.lastIndex) return null
        val serverName = target.substring(0, colonIdx)
        val promptName = target.substring(colonIdx + 1)

        val promptMeta = mgr.getAvailablePrompts()
            .firstOrNull { (srv, p) -> srv == serverName && p.name == promptName }
            ?.second
        val parsedArgs = parseMcpPromptArguments(rawArgs, promptMeta?.arguments?.map { it.name }.orEmpty())
        val result = mgr.getPrompt(serverName, promptName, parsedArgs.ifEmpty { null })
        return formatMcpPromptResult(result)
    }

    private fun parseMcpPromptArguments(raw: String, declaredNames: List<String>): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                quote != null -> {
                    if (ch == '\\' && i + 1 < raw.length) {
                        cur.append(raw[i + 1])
                        i += 2
                        continue
                    }
                    if (ch == quote) quote = null else cur.append(ch)
                }
                ch == '"' || ch == '\'' -> quote = ch
                ch.isWhitespace() -> if (cur.isNotEmpty()) {
                    tokens += cur.toString()
                    cur.clear()
                }
                else -> cur.append(ch)
            }
            i++
        }
        if (cur.isNotEmpty()) tokens += cur.toString()

        val named = LinkedHashMap<String, String>()
        val positional = mutableListOf<String>()
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq > 0 && tok.substring(0, eq).all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                named[tok.substring(0, eq)] = tok.substring(eq + 1)
            } else {
                positional += tok
            }
        }
        val remainingNames = declaredNames.filterNot { it in named }
        for (idx in positional.indices) {
            val key = remainingNames.getOrNull(idx) ?: break
            named[key] = positional[idx]
        }
        return named
    }

    private fun expandSkillCommand(text: String): String {
        if (!text.startsWith("/skill:")) return text
        val spaceIdx = text.indexOfFirst { it.isWhitespace() }
        val skillName = if (spaceIdx < 0) text.substring(7) else text.substring(7, spaceIdx)
        val args = if (spaceIdx < 0) "" else text.substring(spaceIdx + 1).trim()
        val skill = resources.skills.firstOrNull { it.name.equals(skillName, ignoreCase = true) }
            ?: return text
        val content = runCatching { fs.readText(skill.filePath) }.getOrNull() ?: return text
        val (_, body) = parseFrontmatter(content)
        val trimmedBody = body.trim()
        val block = "<skill name=\"${skill.name}\" location=\"${skill.filePath}\">\n" +
            "References are relative to ${skill.baseDir}.\n\n" +
            "$trimmedBody\n</skill>"
        return if (args.isNotEmpty()) "$block\n\n$args" else block
    }

    public fun followUp(text: String, images: List<ImageContent> = emptyList()) {
        val expanded = expandPromptTemplate(expandSkillCommand(text), resources.promptTemplates)
        enqueueFollowUp(expanded, images)
    }

    private fun enqueueFollowUp(expandedText: String, images: List<ImageContent>) {
        agent.followUp(UserMessage(text = expandedText, images = images, timestamp = currentTimeMillis()).toAgentMessage())
    }

    public fun clearQueue(): Pair<List<String>, List<String>> {
        val steering = agent.clearSteeringQueue().mapNotNull { it.asUserOrNull()?.let { u -> contentText(u.content) } }
        val followUps = agent.clearFollowUpQueue().mapNotNull { it.asUserOrNull()?.let { u -> contentText(u.content) } }
        return steering to followUps
    }

    public suspend fun abort() {
        val jobsToCancel = sessionLock.withLock {
            abortRequested = true
            if (compacting != null) compactionAbortRequested = true
            listOfNotNull(activeRecoveryJob, activeCompactionJob)
        }
        for (job in jobsToCancel) {
            job.cancel(CancellationException("Aborted"))
        }
        agent.abort()
        agent.waitForIdle()
    }

    public suspend fun waitForIdle() {
        agent.waitForIdle()
    }

    /**
     * Persists [provider] / [modelId] (and optional [thinkingLevel]) as global defaults in `settings.json`.
     * Returns a [Result] so interactive callers can surface disk/JSON errors rather than swallowing them.
     */
    public fun persistDefaultSettings(
        provider: String,
        modelId: String,
        thinkingLevel: ThinkingLevel? = null,
    ): Result<Unit> {
        settingsManager.setDefaultModel(provider, modelId)
        if (thinkingLevel != null) {
            settingsManager.setDefaultThinkingLevel(thinkingLevel)
        }
        return runCatching { settingsManager.saveGlobal() }
    }

    public fun setModel(newModel: Model, persist: Boolean = true) {
        agent.model = newModel
        val clamped = clampThinkingLevel(newModel, agent.thinkingLevel)
        if (clamped != agent.thinkingLevel) {
            agent.thinkingLevel = clamped
            sessionManager.appendThinkingLevelChange(clamped.name.lowercase())
        }
        sessionManager.appendModelChange(newModel.provider, newModel.id)
        if (persist) {
            persistDefaultSettings(newModel.provider, newModel.id)
        }
    }

    /**
     * Atomically updates both active model and thinking level without writing a spurious
     * intermediate thinking-level clamp entry when switching between models with different caps.
     */
    public fun setModelAndThinkingLevel(
        newModel: Model,
        level: ThinkingLevel,
        persist: Boolean = true,
        persistThinkingLevel: Boolean = persist,
    ) {
        val modelChanged = agent.model.provider != newModel.provider || agent.model.id != newModel.id
        agent.model = newModel
        if (modelChanged) {
            sessionManager.appendModelChange(newModel.provider, newModel.id)
        }
        val clamped = clampThinkingLevel(newModel, level)
        if (clamped != agent.thinkingLevel) {
            agent.thinkingLevel = clamped
            sessionManager.appendThinkingLevelChange(clamped.name.lowercase())
        }
        if (persist) {
            persistDefaultSettings(
                provider = newModel.provider,
                modelId = newModel.id,
                thinkingLevel = if (persistThinkingLevel) agent.thinkingLevel else null,
            )
        }
    }

    public fun cycleModel(persist: Boolean = true): Model? {
        val available = modelRegistry.getAvailable()
        if (available.isEmpty()) return null
        val curIdx = available.indexOfFirst { it.provider == model.provider && it.id == model.id }
        val next = available[(curIdx + 1) % available.size]
        setModel(next, persist = persist)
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
    public suspend fun compact(customInstructions: String? = null, reason: String = "manual"): CompactionResult =
        compactInternal(customInstructions = customInstructions, reason = reason, allowWhilePromptRunning = false)

    private suspend fun compactInternal(
        customInstructions: String? = null,
        reason: String = "manual",
        allowWhilePromptRunning: Boolean,
    ): CompactionResult {
        val op = sessionLock.withLock {
            check(compacting?.let(::isCurrent) != true) { "Already compacting this session" }
            check(!isStreaming && (allowWhilePromptRunning || !promptRunning)) {
                "Cannot compact while streaming or recovering"
            }
            compactionAbortRequested = false
            operation().also { compacting = it }
        }
        fun checkNotAbortedLocked() {
            if (compactionAbortRequested || (allowWhilePromptRunning && abortRequested)) {
                throw CancellationException("Aborted")
            }
        }
        try {
            emit(AgentSessionEvent.CompactionStart(reason))
            val branchEntries = sessionLock.withLock {
                checkCurrent(op)
                checkNotAbortedLocked()
                op.manager.getBranch()
            }
            var effectiveInstructions = customInstructions
            val hookRes = if (extensionRegistry.hasBeforeCompactHooks) {
                extensionRegistry.runBeforeCompact(
                    BeforeCompactContext(
                        branchEntries = branchEntries,
                        customInstructions = customInstructions,
                        reason = reason,
                        ui = uiContext,
                    ),
                )
            } else {
                null
            }
            if (hookRes?.cancel == true) {
                emit(
                    AgentSessionEvent.CompactionEnd(
                        reason = reason,
                        result = null,
                        aborted = true,
                        errorMessage = "Compaction cancelled by extension",
                    ),
                )
                throw IllegalStateException("Compaction cancelled by extension")
            }
            if (hookRes?.customInstructions != null) {
                effectiveInstructions = hookRes.customInstructions
            }

            sessionLock.withLock {
                checkCurrent(op)
                checkNotAbortedLocked()
            }
            val customSummary = hookRes?.customSummary
            val (result, boundarySys, fromHook) = if (customSummary != null) {
                val settings = settingsManager.getCompactionSettings()
                val startIdx = findActiveCompactionStartIndex(branchEntries)
                val cutIdx = findCutPointIndex(branchEntries, startIdx, settings.keepRecentTokens)
                val firstKeptId = branchEntries.getOrNull(cutIdx)?.id
                    ?: branchEntries.lastOrNull()?.id
                    ?: ""
                val tokensBefore = currentContextTokenEstimate()
                val customRes = CompactionResult(
                    summary = customSummary,
                    firstKeptEntryId = firstKeptId,
                    tokensBefore = tokensBefore,
                    details = hookRes.details,
                )
                val currentSys = getCurrentSystemMessage(
                    branchEntries.filterIsInstance<dev.pik.coding.session.SessionMessageEntry>()
                        .mapNotNull { it.message.asLlmOrNull() },
                ) ?: defaultSystemMessage
                Triple(customRes, currentSys, true)
            } else if (model.isCliBackend) {
                val reg = cliBackendRegistry
                val binding = currentCliBinding(model.provider)
                val cliSettings = settingsManager.getCliBackendsSettings()
                val nativeCompacted = if (reg != null && binding != null && agent.activeCapabilities.supportsNativeCompact) {
                    val drv = reg.getDriverForModel(model)
                    drv?.compactSession(binding, cwd, cliSettings.configForProvider(model.provider), cliSettings.envPolicy) == true
                } else {
                    false
                }
                // Pick a valid cut point (never a ToolResultMessage or SystemMessage) so switching
                // back to an API model later never replays an orphaned ToolResultMessage.
                var lastValidId = ""
                for (i in branchEntries.lastIndex downTo 0) {
                    val e = branchEntries[i]
                    if (e !is dev.pik.coding.session.SessionMessageEntry ||
                        (e.message.role != "toolResult" && e.message.role != "system")
                    ) {
                        lastValidId = e.id
                        break
                    }
                }
                val tokensBefore = currentContextTokenEstimate()
                val summaryNote = if (nativeCompacted) {
                    "Compacted external ${model.provider} session (${binding?.remoteSessionId})."
                } else {
                    "Reset external ${model.provider} session boundary; next turn will continue with a fresh bounded handoff."
                }
                val cliRes = CompactionResult(
                    summary = summaryNote,
                    firstKeptEntryId = lastValidId,
                    tokensBefore = tokensBefore,
                )
                Triple(cliRes, defaultSystemMessage, false)
            } else {
                val explicitKey = modelRegistry.getApiKeyOverride(model.provider)
                val authRes = if (explicitKey == null) authManager?.resolveAuth(model.provider) else null
                val apiKey = explicitKey ?: authRes?.auth?.apiKey ?: modelRegistry.resolveApiKey(model.provider)
                sessionLock.withLock {
                    checkCurrent(op)
                    checkNotAbortedLocked()
                }
                val (compacted, sys) = coroutineScope {
                    val job = async {
                        compactBranch(
                            branchEntries = branchEntries,
                            model = model,
                            streamFn = streamFn,
                            apiKey = apiKey,
                            headers = authRes?.auth?.headers,
                            providerEnv = authRes?.env,
                            settings = settingsManager.getCompactionSettings(),
                            customInstructions = effectiveInstructions,
                        )
                    }
                    val alreadyAborted = sessionLock.withLock {
                        if (compactionAbortRequested || (allowWhilePromptRunning && abortRequested)) {
                            true
                        } else {
                            activeCompactionJob = job
                            false
                        }
                    }
                    if (alreadyAborted) {
                        job.cancel(CancellationException("Aborted"))
                        throw CancellationException("Aborted")
                    }
                    try {
                        job.await()
                    } finally {
                        sessionLock.withLock { if (activeCompactionJob === job) activeCompactionJob = null }
                    }
                }
                Triple(compacted, sys, false)
            }

            sessionLock.withLock {
                checkCurrent(op)
                checkNotAbortedLocked()
                check(!isStreaming && sessionManager.getLeafId() == branchEntries.lastOrNull()?.id) {
                    "Session changed during compaction"
                }
                if (result.summary.isNotBlank() || fromHook) {
                    sessionManager.appendCompaction(
                        summary = result.summary,
                        firstKeptEntryId = result.firstKeptEntryId,
                        tokensBefore = result.tokensBefore,
                        details = result.details,
                        usage = result.usage,
                        fromHook = if (fromHook) true else null,
                        systemMessage = boundarySys,
                    )
                    val rebuilt = sessionManager.buildSessionContext()
                    val finalMsgs = ensureSystemMessage(rebuilt.messages)
                    val addedLeadingSys = finalMsgs.size - rebuilt.messages.size
                    agent.messages = finalMsgs
                    ctxMinValidUsageIdx = (rebuilt.minValidUsageMessageIndex + addedLeadingSys).coerceAtLeast(0)
                    ctxPostCliCompactionUnknown = model.isCliBackend
                    ctxLiveTokens = null
                    ctxLiveCompacted = false
                    ctxHasAnchor = false
                    ctxAnchorTokens = 0L
                    ctxTrailingTokens = 0L
                    ctxMsgsRef = null
                    ctxFastCache = null
                    ctxLiveVersion++
                }
            }
            emit(AgentSessionEvent.CompactionEnd(reason = reason, result = result))
            return result
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                emit(
                    AgentSessionEvent.CompactionEnd(
                        reason = reason,
                        result = null,
                        aborted = true,
                        errorMessage = ce.message ?: "Compaction aborted",
                    ),
                )
            }
            throw ce
        } catch (e: Throwable) {
            if (e.message != "Compaction cancelled by extension") {
                emit(AgentSessionEvent.CompactionEnd(reason = reason, result = null, errorMessage = e.message))
            }
            throw e
        } finally {
            sessionLock.withLock { if (compacting === op) compacting = null }
        }
    }

    /**
     * Run a shell command directly in session context (like `!cmd` in Pi).
     */
    public suspend fun executeBash(
        command: String,
        excludeFromContext: Boolean = false,
        onOutputChunk: suspend (String) -> Unit = {},
    ): ProcessResult {
        val op = sessionLock.withLock {
            if (!excludeFromContext) {
                check(!isStreaming && !promptRunning && activePrompts == 0) {
                    "Cannot execute context-included bash while a prompt is active; wait for idle or set excludeFromContext=true"
                }
            }
            operation()
        }
        val res = processExecutor.executeWithSpill(
            command = command,
            cwd = cwd,
            maxTailBytes = DEFAULT_MAX_BYTES,
            createSpillFile = { fs.createTempFile("pik-bash-", ".log") },
            shell = ShellKind.AUTO,
            onOutputChunk = onOutputChunk,
        )
        val trunc = truncateTail(res.output)
        var fullOutputPath: String? = res.fullOutputPath
        val wasTruncated = trunc.truncated || fullOutputPath != null
        if (trunc.truncated && fullOutputPath == null) {
            fullOutputPath = fs.createTempFile("pik-bash-", ".log")
            fs.writePrivateText(fullOutputPath, res.output)
        }
        val bashMsg = BashExecutionMessage(
            command = command,
            output = trunc.content,
            exitCode = res.exitCode,
            cancelled = res.cancelled,
            truncated = wasTruncated,
            fullOutputPath = fullOutputPath,
            excludeFromContext = excludeFromContext,
            timestamp = currentTimeMillis(),
        ).toAgentMessage()
        // Never interleave a BashExecutionMessage into sessionManager/agent.history while a prompt
        // turn is streaming (would split AssistantMessage(toolCalls) from its ToolResultMessage).
        while (true) {
            val needWaitIdle = sessionLock.withLock {
                if (!isCurrent(op)) {
                    false
                } else if (isStreaming || promptRunning || activePrompts > 0) {
                    true
                } else {
                    sessionManager.appendMessage(bashMsg)
                    agent.appendMessage(bashMsg)
                    false
                }
            }
            if (!needWaitIdle) break
            agent.waitForIdle()
            val stillRunningPrompt = sessionLock.withLock {
                isCurrent(op) && (isStreaming || promptRunning || activePrompts > 0)
            }
            if (stillRunningPrompt) {
                delay(10L)
            }
        }
        return res.copy(
            truncated = wasTruncated,
            fullOutputPath = fullOutputPath,
        )
    }

    /**
     * Reloads settings, context files, skills, prompt templates, custom `models.json`,
     * and `mcp.json` configuration, then updates the active system prompt.
     */
    public fun reloadResources(): ReloadResourcesResult = sessionLock.withLock {
        requireIdle()
        settingsManager.reload()
        val nextResources = ResourceLoader.load(
            cwd = cwd,
            agentDir = agentDir,
            includeContextFiles = includeContextFiles,
            includeSkills = includeSkills,
            includePromptTemplates = includePromptTemplates,
            fs = fs,
        )
        resources = nextResources

        val loadedModels = ModelsConfigLoader.load(
            cwd = cwd,
            agentDir = agentDir,
            explicitPath = modelsConfigPath,
            includeProjectConfig = projectTrusted,
            fs = fs,
        )
        ModelsConfigLoader.applyTo(modelRegistry, loadedModels)
        customCliModels = loadedModels.models.filter { isCliProvider(it.provider) }
        cliBackendRegistry?.invalidateCaches()
        cliBackendRegistry?.syncCustomAcpDrivers(settingsManager.getCliBackendsSettings())

        val (mcpCount, mcpChanged, mcpDiagnostics) = reloadMcpConfigLocked()
        if (mcpChanged) {
            applyToolsFromActiveMcpLocked()
        }

        rebuildActiveSystemPromptLocked()
        ReloadResourcesResult(
            contextFileCount = nextResources.contextFiles.size,
            skillCount = nextResources.skills.size,
            promptTemplateCount = nextResources.promptTemplates.size,
            customModelCount = loadedModels.models.size,
            diagnostics = loadedModels.diagnostics + mcpDiagnostics,
            mcpServerCount = mcpCount,
            mcpConfigChanged = mcpChanged,
        )
    }

    /**
     * Re-reads global and trusted project `mcp.json`, closes any superseded owned [McpManager]s,
     * optionally connects enabled servers, and refreshes agent tools & system prompt.
     */
    public suspend fun reloadMcpServers(
        connect: Boolean = true,
        forceReconnect: Boolean = false,
    ): ReloadMcpResult {
        val (changed, diagnostics, toClose) = sessionLock.withLock {
            requireIdle()
            val (_, mcpChanged, mcpDiagnostics) = reloadMcpConfigLocked()
            if (mcpChanged) {
                applyToolsFromActiveMcpLocked()
                rebuildActiveSystemPromptLocked()
            }
            val drained = drainRetiredMcpManagersLocked()
            Triple(mcpChanged, mcpDiagnostics, drained)
        }
        closeMcpManagersQuietly(toClose)

        val activeMgr = mcpManager
        if (activeMgr == null) {
            return ReloadMcpResult(
                snapshots = emptyList(),
                configChanged = changed,
                diagnostics = diagnostics,
            )
        }
        val shouldConnect = connect && (
            forceReconnect ||
                changed ||
                activeMgr.getSnapshots().any { snap ->
                    snap.config.enabled && snap.status != McpConnectionStatus.CONNECTED
                }
            )
        val snaps = if (shouldConnect) {
            connectMcpServers()
        } else {
            refreshMcpTools()
            activeMgr.getSnapshots()
        }
        return ReloadMcpResult(
            snapshots = snaps,
            configChanged = changed,
            diagnostics = diagnostics,
        )
    }

    /**
     * Closes any owned [McpManager]s retired by a previous synchronous [reloadResources] call.
     */
    public suspend fun closeRetiredMcpManagers() {
        val toClose = sessionLock.withLock { drainRetiredMcpManagersLocked() }
        closeMcpManagersQuietly(toClose)
    }

    private fun drainRetiredMcpManagersLocked(): List<McpManager> {
        if (retiredMcpManagers.isEmpty()) return emptyList()
        val copy = retiredMcpManagers.toList()
        retiredMcpManagers.clear()
        return copy
    }

    private suspend fun closeMcpManagersQuietly(managers: List<McpManager>) {
        if (managers.isEmpty()) return
        withContext(NonCancellable) {
            for (mgr in managers) {
                runCatching { mgr.closeAll() }
            }
        }
    }

    private fun reloadMcpConfigLocked(): Triple<Int, Boolean, List<String>> {
        if (!enableMcp) {
            projectTrustBlockedMcp = false
            return Triple(mcpManager?.getConfiguredServers()?.size ?: 0, false, emptyList())
        }
        if (hasExternalMcpManager) {
            return Triple(mcpManager?.getConfiguredServers()?.size ?: 0, false, emptyList())
        }
        projectTrustBlockedMcp = !projectTrusted && ProjectTrustStore.hasProjectMcpConfig(cwd, fs)
        val loaded = McpConfigLoader.load(
            cwd = cwd,
            agentDir = agentDir,
            fs = fs,
            includeProjectConfig = projectTrusted,
        )
        val mergedServers = LinkedHashMap<String, McpServerConfig>().apply {
            putAll(loaded.servers)
            putAll(programmaticMcpServers)
        }
        if (!hasExplicitForwardedMcpServers) {
            forwardedMcpServers = buildForwardedMcpSpecs(mergedServers)
        }
        val prevMgr = mcpManager
        val prevConfigs = prevMgr?.getConfiguredServers() ?: emptyMap()
        if (mergedServers == prevConfigs) {
            return Triple(mergedServers.size, false, loaded.diagnostics)
        }
        unsubscribeMcp?.invoke()
        unsubscribeMcp = null
        if (prevMgr != null && ownsMcpManager) {
            retiredMcpManagers += prevMgr
        }
        if (mergedServers.isEmpty()) {
            mcpManager = null
        } else {
            val nextMgr = McpManager(
                cwd = cwd,
                initialServers = mergedServers,
                authManager = authManager,
                oauthStateStore = McpManager.defaultOAuthStore(agentDir, fs),
                fs = fs,
                transportFactory = mcpTransportFactory,
            )
            mcpManager = nextMgr
            unsubscribeMcp = nextMgr.onToolsChanged { refreshMcpTools() }
        }
        return Triple(mergedServers.size, true, loaded.diagnostics)
    }

    private fun applyToolsFromActiveMcpLocked() {
        val mcpTools = mcpManager?.buildAgentTools().orEmpty()
        val combined = LinkedHashMap<String, AgentTool>()
        for (t in baseTools) combined[t.name] = t
        for (t in mcpTools) combined[t.name] = t
        agent.tools = combined.values.toList()
    }

    private fun rebuildActiveSystemPromptLocked() {
        val mcpCustomSections = buildMap<String, String> {
            mcpManager?.formatPromptSummary()?.let { put("mcp_servers", it) }
        }
        val rebuiltSystem = buildInitialSystemMessage(
            options = BuildSystemPromptOptions(
                cwd = cwd,
                customPrompt = customSystemPrompt,
                appendSystemPrompt = appendSystemPrompt,
                selectedTools = agent.tools.map { it.name },
                contextFiles = resources.contextFiles,
                skills = resources.skills,
                customSections = mcpCustomSections,
            ),
            tools = agent.tools.map { it.toToolDeclaration() },
        )
        defaultSystemMessage = rebuiltSystem
        val curMsgs = agent.messages
        if (curMsgs.isNotEmpty() && curMsgs[0].role == "system") {
            agent.messages = listOf(rebuiltSystem.toAgentMessage()) + curMsgs.drop(1)
        } else {
            agent.messages = listOf(rebuiltSystem.toAgentMessage()) + curMsgs
        }
    }

    /**
     * Switches the active session tree branch to [entryId] and restores agent context.
     */
    public fun branchToEntry(entryId: String?) = sessionLock.withLock {
        requireIdle()
        sessionManager.branch(entryId)
        revision++
        restoreFromSessionManager()
    }

    /**
     * Navigates the session tree to [targetId] (or `null` for tree root), optionally generating and
     * attaching a branch summary of the abandoned branch (matching TS `AgentSession.navigateTree`).
     * Summarization runs before mutating the leaf pointer so failures leave the session untouched.
     */
    public suspend fun navigateTree(
        targetId: String?,
        options: NavigateTreeOptions = NavigateTreeOptions(),
    ): NavigateTreeResult {
        val (op, oldLeafId) = sessionLock.withLock {
            requireIdle()
            require(targetId == null || sessionManager.getEntry(targetId) != null) { "Entry not found: $targetId" }
            operation() to sessionManager.getLeafId()
        }

        val hookRes = if (extensionRegistry.hasBeforeTreeNavigateHooks) {
            extensionRegistry.runBeforeTreeNavigate(
                BeforeTreeNavigateContext(
                    oldLeafId = oldLeafId,
                    targetId = targetId,
                    summarize = options.summarize,
                    customInstructions = options.customInstructions,
                    ui = uiContext,
                ),
            )
        } else {
            null
        }
        if (hookRes?.cancel == true) {
            return NavigateTreeResult(cancelled = true, newLeafId = oldLeafId)
        }

        val effectiveSummarize = hookRes?.summarize ?: options.summarize
        val effectiveInstructions = hookRes?.customInstructions ?: options.customInstructions
        val hookSummary = hookRes?.customSummary

        val collected = if (hookSummary == null && effectiveSummarize) {
            sessionLock.withLock {
                checkCurrent(op)
                collectEntriesForBranchSummary(op.manager, oldLeafId, targetId)
            }
        } else {
            dev.pik.coding.compaction.CollectBranchEntriesResult(entries = emptyList(), commonAncestorId = null)
        }

        var summaryText: String? = null
        var summaryDetails: JsonElement? = null
        var summaryUsage: Usage? = null
        var fromHook = false

        if (hookSummary != null) {
            summaryText = hookSummary
            summaryDetails = hookRes.details
            fromHook = true
        } else if (effectiveSummarize && collected.entries.isNotEmpty()) {
            val explicitKey = modelRegistry.getApiKeyOverride(model.provider)
            val authRes = if (explicitKey == null) authManager?.resolveAuth(model.provider) else null
            val apiKey = explicitKey ?: authRes?.auth?.apiKey ?: modelRegistry.resolveApiKey(model.provider)
            val generated = generateBranchSummary(
                entries = collected.entries,
                model = model,
                streamFn = streamFn,
                apiKey = apiKey,
                headers = authRes?.auth?.headers,
                providerEnv = authRes?.env,
                reserveTokens = settingsManager.getCompactionSettings().reserveTokens,
                customInstructions = effectiveInstructions,
                replaceInstructions = options.replaceInstructions,
            )
            summaryText = generated.summary
            summaryDetails = generated.details
            summaryUsage = generated.usage
        }

        val (editorText, newLeafId) = sessionLock.withLock {
            checkCurrent(op)
            requireIdle()
            check(sessionManager.getLeafId() == oldLeafId) { "Branch changed during navigation" }
            val targetEntry = targetId?.let { sessionManager.getEntry(it) }
            val text = (targetEntry as? dev.pik.coding.session.SessionMessageEntry)
                ?.message?.asUserOrNull()?.let { contentText(it.content) }
            sessionManager.branch(targetId)
            revision++
            if (summaryText != null) {
                sessionManager.appendBranchSummary(
                    fromId = oldLeafId ?: "",
                    summary = summaryText,
                    details = summaryDetails,
                    usage = summaryUsage,
                    fromHook = if (fromHook) true else null,
                )
            }
            if (options.label != null && targetId != null) sessionManager.appendLabel(targetId, options.label)
            restoreFromSessionManager()
            text to sessionManager.getLeafId()
        }
        emit(
            AgentSessionEvent.TreeNavigated(
                oldLeafId = oldLeafId,
                newLeafId = newLeafId,
                summarized = summaryText != null,
                fromHook = fromHook,
            ),
        )
        return NavigateTreeResult(
            cancelled = false,
            newLeafId = newLeafId,
            summaryText = summaryText,
            editorText = editorText,
            fromHook = fromHook,
        )
    }

    /**
     * Attaches or clears (`label = null`) a bookmark label on session entry [targetId].
     */
    public fun setEntryLabel(targetId: String, label: String?): String =
        sessionManager.appendLabel(targetId, label)

    /**
     * Appends an opaque extension state entry to the session log.
     */
    public fun appendCustomEntry(customType: String, data: JsonElement? = null): String =
        sessionManager.appendCustomEntry(customType, data)

    /**
     * Appends a custom message entry to both the session log and active agent transcript.
     */
    public fun sendCustomMessage(
        customType: String,
        content: List<ContentBlock>,
        display: Boolean = true,
        details: JsonElement? = null,
    ): String = sessionLock.withLock {
        val entryId = sessionManager.appendCustomMessageEntry(
            customType = customType,
            content = content,
            display = display,
            details = details,
        )
        val msg = CustomAppMessage(
            customType = customType,
            content = content,
            display = display,
            details = details,
            timestamp = currentTimeMillis(),
        ).toAgentMessage()
        agent.appendMessage(msg)
        entryId
    }

    /**
     * Executes a registered extension slash command by [name] with raw [args].
     * Returns the optional notice string from the command, or throws if no such command exists.
     */
    public suspend fun executeExtensionCommand(name: String, args: String = ""): String? {
        val cmd = extensionRegistry.getCommand(name)
            ?: throw IllegalArgumentException("Unknown extension command: $name")
        return cmd.handler(args, ExtensionContext(this, cwd))
    }

    public fun newSession(parentSession: String? = null) = sessionLock.withLock {
        requireIdle()
        sessionManager.newSession(parentSession = parentSession)
        revision++
        agent.reset()
        agent.messages = ensureSystemMessage(agent.messages)
        agent.sessionId = sessionManager.getSessionId()
        resetContextTrackerLocked(minValidIdx = 0)
    }

    public fun switchSession(sessionPath: String) = sessionLock.withLock {
        requireIdle()
        sessionManager.flushPending()
        sessionManager = SessionManager.open(sessionPath, cwd, sessionDir = sessionManager.getSessionDir(), fs = fs)
        restoreFromSessionManager()
    }

    public fun fork(entryId: String): String? = sessionLock.withLock {
        requireIdle()
        val target = sessionManager.getEntry(entryId)
            ?: throw IllegalArgumentException("Entry not found: $entryId")
        val parentId = target.parentId
        val branched = if (parentId != null) {
            sessionManager.createBranchedSession(parentId)
        } else {
            sessionManager.createEmptyBranchedSession()
        }
        sessionManager = branched
        restoreFromSessionManager()
        (target as? dev.pik.coding.session.SessionMessageEntry)
            ?.message?.asUserOrNull()?.let { contentText(it.content) }
    }

    public fun getSessionStats(): SessionStats = sessionLock.withLock {
        val (entryCount, lastId) = sessionManager.getEntryCountAndLastId()
        val msgs = agent.messages
        val curFile = sessionFile
        val curId = sessionId
        val curRev = revision
        val cached = statsCachedResult

        if (entryCount > 0) {
            if (cached != null &&
                statsSessionRev == curRev &&
                statsEntryCount == entryCount &&
                statsLastEntryId == lastId &&
                statsMsgCount == msgs.size &&
                cached.sessionFile == curFile &&
                cached.sessionId == curId
            ) {
                return@withLock cached
            }
            sessionManager.accumulateStatsSlice(
                fromIndex = if (statsSessionRev == curRev) statsEntryCount else 0,
                expectedPrevId = if (statsSessionRev == curRev) statsLastEntryId else null,
                onReset = {
                    statsUserCount = 0
                    statsAssistantCount = 0
                    statsToolCallCount = 0
                    statsToolResultCount = 0
                    statsInTok = 0L
                    statsOutTok = 0L
                    statsCacheRead = 0L
                    statsCacheWrite = 0L
                    statsTotalCost = 0.0
                },
                onUser = { statsUserCount++ },
                onToolResultNoUsage = { statsToolResultCount++ },
                onDecodedEntry = { entry ->
                    when (entry) {
                        is dev.pik.coding.session.SessionMessageEntry -> {
                            val msg = entry.message
                            when (msg.role) {
                                "user" -> statsUserCount++
                                "assistant" -> {
                                    statsAssistantCount++
                                    val asst = msg.asAssistantOrNull()
                                    if (asst != null) {
                                        for (b in asst.content) {
                                            if (b is ToolCall) statsToolCallCount++
                                        }
                                        statsInTok += asst.usage.input
                                        statsOutTok += asst.usage.output
                                        statsCacheRead += asst.usage.cacheRead
                                        statsCacheWrite += asst.usage.cacheWrite
                                        statsTotalCost += asst.usage.cost.total
                                    }
                                }
                                "toolResult" -> {
                                    statsToolResultCount++
                                    val trUsage = msg.asToolResultOrNull()?.usage
                                    if (trUsage != null) {
                                        statsInTok += trUsage.input
                                        statsOutTok += trUsage.output
                                        statsCacheRead += trUsage.cacheRead
                                        statsCacheWrite += trUsage.cacheWrite
                                        statsTotalCost += trUsage.cost.total
                                    }
                                }
                            }
                        }
                        is dev.pik.coding.session.UsageEntry -> {
                            val u = entry.usage
                            statsInTok += u.input
                            statsOutTok += u.output
                            statsCacheRead += u.cacheRead
                            statsCacheWrite += u.cacheWrite
                            statsTotalCost += u.cost.total
                        }
                        is dev.pik.coding.session.CompactionEntry -> {
                            val u = entry.usage
                            if (u != null) {
                                statsInTok += u.input
                                statsOutTok += u.output
                                statsCacheRead += u.cacheRead
                                statsCacheWrite += u.cacheWrite
                                statsTotalCost += u.cost.total
                            }
                        }
                        is dev.pik.coding.session.BranchSummaryEntry -> {
                            val u = entry.usage
                            if (u != null) {
                                statsInTok += u.input
                                statsOutTok += u.output
                                statsCacheRead += u.cacheRead
                                statsCacheWrite += u.cacheWrite
                                statsTotalCost += u.cost.total
                            }
                        }
                        else -> Unit
                    }
                },
            )
            statsEntryCount = entryCount
            statsLastEntryId = lastId
            statsSessionRev = curRev
            statsMsgCount = msgs.size
            statsRef = null

            val totalMsgCount = statsUserCount + statsAssistantCount + statsToolResultCount
            val result = SessionStats(
                sessionFile = curFile,
                sessionId = curId,
                userMessages = statsUserCount,
                assistantMessages = statsAssistantCount,
                toolCalls = statsToolCallCount,
                toolResults = statsToolResultCount,
                totalMessages = maxOf(totalMsgCount, msgs.size),
                tokens = SessionTokenStats(
                    input = statsInTok,
                    output = statsOutTok,
                    cacheRead = statsCacheRead,
                    cacheWrite = statsCacheWrite,
                    total = statsInTok + statsOutTok + statsCacheRead + statsCacheWrite,
                ),
                cost = statsTotalCost,
            )
            statsCachedResult = result
            return@withLock result
        }

        if (cached != null && msgs === statsRef && cached.sessionFile == curFile && cached.sessionId == curId) {
            return@withLock cached
        }

        val previous = statsRef
        val startIdx = if (previous != null && isMessageHistoryExtension(previous, msgs)) {
            previous.size
        } else {
            statsUserCount = 0
            statsAssistantCount = 0
            statsToolCallCount = 0
            statsToolResultCount = 0
            statsInTok = 0L
            statsOutTok = 0L
            statsCacheRead = 0L
            statsCacheWrite = 0L
            statsTotalCost = 0.0
            0
        }

        for (i in startIdx until msgs.size) {
            val msg = msgs[i]
            when (msg.role) {
                "user" -> statsUserCount++
                "assistant" -> {
                    statsAssistantCount++
                    val asst = msg.asAssistantOrNull()
                    if (asst != null) {
                        for (b in asst.content) {
                            if (b is ToolCall) statsToolCallCount++
                        }
                        statsInTok += asst.usage.input
                        statsOutTok += asst.usage.output
                        statsCacheRead += asst.usage.cacheRead
                        statsCacheWrite += asst.usage.cacheWrite
                        statsTotalCost += asst.usage.cost.total
                    }
                }
                "toolResult" -> {
                    statsToolResultCount++
                    val trUsage = msg.asToolResultOrNull()?.usage
                    if (trUsage != null) {
                        statsInTok += trUsage.input
                        statsOutTok += trUsage.output
                        statsCacheRead += trUsage.cacheRead
                        statsCacheWrite += trUsage.cacheWrite
                        statsTotalCost += trUsage.cost.total
                    }
                }
            }
        }

        statsRef = msgs
        statsEntryCount = -1
        statsLastEntryId = null
        statsSessionRev = curRev
        statsMsgCount = msgs.size

        val result = SessionStats(
            sessionFile = curFile,
            sessionId = curId,
            userMessages = statsUserCount,
            assistantMessages = statsAssistantCount,
            toolCalls = statsToolCallCount,
            toolResults = statsToolResultCount,
            totalMessages = msgs.size,
            tokens = SessionTokenStats(
                input = statsInTok,
                output = statsOutTok,
                cacheRead = statsCacheRead,
                cacheWrite = statsCacheWrite,
                total = statsInTok + statsOutTok + statsCacheRead + statsCacheWrite,
            ),
            cost = statsTotalCost,
        )
        statsCachedResult = result
        result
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
        val mcpTools = mcpManager?.buildAgentTools().orEmpty()
        val combined = LinkedHashMap<String, AgentTool>()
        for (t in baseTools) combined[t.name] = t
        for (t in mcpTools) combined[t.name] = t
        agent.tools = combined.values.toList()
        sessionLock.withLock {
            if (!isStreaming && !promptRunning && compacting?.let(::isCurrent) != true) {
                rebuildActiveSystemPromptLocked()
                systemPromptDirty = false
            } else {
                systemPromptDirty = true
            }
        }
    }

    /**
     * Records a live mid-turn context window occupancy and/or runtime window size update reported
     * by an external CLI backend (Claude per-step usage, Codex `thread/tokenUsage/updated`, ACP
     * `usage_update`). Safe to invoke from driver streaming coroutines.
     */
    public fun recordLiveCliContext(
        providerId: String,
        contextTokens: Long? = null,
        contextWindow: Int? = null,
    ) {
        val validTok = contextTokens?.takeIf { it > 0L }
        val validWin = contextWindow?.takeIf { it > 0 }
        if (validTok == null && validWin == null) return
        sessionLock.withLock {
            val activeProv = agent.model.provider
            if (!activeProv.equals(providerId, ignoreCase = true)) return@withLock
            var changed = false
            if (ctxLiveProvider == null || !ctxLiveProvider.equals(providerId, ignoreCase = true)) {
                ctxLiveProvider = providerId
                ctxLiveTokens = null
                ctxLiveWindow = null
                changed = true
            }
            if (validTok != null && validTok != ctxLiveTokens) {
                ctxLiveTokens = validTok
                ctxLiveCompacted = false
                ctxPostCliCompactionUnknown = false
                changed = true
            }
            if (validWin != null && validWin != ctxLiveWindow) {
                ctxLiveWindow = validWin
                changed = true
            }
            if (changed) {
                ctxLiveVersion++
            }
        }
    }

    /**
     * Signals that the active external CLI backend compacted its remote session (e.g. Codex
     * `thread/compacted`), invalidating pre-compaction context occupancy until the next update.
     */
    public fun recordRemoteCliCompacted(providerId: String) {
        sessionLock.withLock {
            if (!agent.model.provider.equals(providerId, ignoreCase = true)) return@withLock
            ctxLiveProvider = providerId
            ctxLiveTokens = null
            ctxLiveCompacted = true
            ctxHasAnchor = false
            ctxAnchorTokens = 0L
            ctxTrailingTokens = 0L
            ctxMinValidUsageIdx = agent.messages.size
            ctxMsgsRef = null
            ctxFastCache = null
            ctxLiveVersion++
        }
    }

    private fun resetContextTrackerLocked(minValidIdx: Int) {
        ctxMsgsRef = null
        ctxModelRef = null
        ctxMinValidUsageIdx = minValidIdx.coerceAtLeast(0)
        ctxHasAnchor = false
        ctxAnchorTokens = 0L
        ctxAnchorWindow = null
        ctxTrailingTokens = 0L
        ctxSawForeignAssistant = false
        ctxLiveProvider = null
        ctxLiveTokens = null
        ctxLiveWindow = null
        ctxLiveCompacted = false
        ctxPostCliCompactionUnknown = false
        ctxFastCache = null
        ctxLiveVersion++
    }

    /**
     * Returns the current [ContextUsageSnapshot] in strictly O(1) lock-free time on warm reads
     * and O(1) amortized incremental work per appended message, respecting authoritative runtime
     * CLI context occupancy/window sizes, compaction boundaries, and cross-backend switches.
     */
    public fun getContextUsage(): ContextUsageSnapshot {
        val msgs = agent.messages
        val curModel = agent.model
        val fast = ctxFastCache
        if (
            fast != null &&
            fast.msgsRef === msgs &&
            fast.modelRef === curModel &&
            fast.sessionRev == revision &&
            fast.liveVersion == ctxLiveVersion
        ) {
            return fast.snapshot
        }
        return computeContextUsageLocked(msgs, curModel)
    }

    private fun computeContextUsageLocked(
        initialMsgs: List<AgentMessage>,
        initialModel: Model,
    ): ContextUsageSnapshot = sessionLock.withLock {
        val msgs = agent.messages
        val curModel = agent.model
        val curRev = revision
        val curLiveVer = ctxLiveVersion
        val fast = ctxFastCache
        if (
            fast != null &&
            fast.msgsRef === msgs &&
            fast.modelRef === curModel &&
            fast.sessionRev == curRev &&
            fast.liveVersion == curLiveVer
        ) {
            return@withLock fast.snapshot
        }

        val isCli = curModel.isCliBackend
        val prevModel = ctxModelRef
        if (prevModel != null && !prevModel.provider.equals(curModel.provider, ignoreCase = true)) {
            // Provider switched: discard previous provider's live CLI window/occupancy state.
            if (ctxLiveProvider != null && !ctxLiveProvider.equals(curModel.provider, ignoreCase = true)) {
                ctxLiveProvider = null
                ctxLiveTokens = null
                ctxLiveWindow = null
                ctxLiveCompacted = false
            }
            ctxPostCliCompactionUnknown = false
            ctxAnchorWindow = null
        }

        val canExtend = ctxMsgsRef != null &&
            prevModel == curModel &&
            ctxSessionRev == curRev &&
            isMessageHistoryExtension(ctxMsgsRef, msgs)

        var needFullRebuild = !canExtend
        if (canExtend) {
            val prevSize = ctxMsgsRef!!.size
            if (msgs.size > prevSize) {
                val iter = msgs.listIterator(prevSize)
                var idx = prevSize
                while (iter.hasNext()) {
                    val msg = iter.next()
                    val asst = msg.asAssistantOrNull()
                    if (asst != null) {
                        val isForeignForCli = isCli && !asst.provider.equals(curModel.provider, ignoreCase = true)
                        if (isForeignForCli) {
                            if (ctxHasAnchor) {
                                needFullRebuild = true
                                break
                            }
                            ctxSawForeignAssistant = true
                            ctxTrailingTokens += estimateMessageTokens(msg)
                            idx++
                            continue
                        }
                        if (!ctxSawForeignAssistant &&
                            idx >= ctxMinValidUsageIdx &&
                            asst.stopReason != StopReason.ERROR &&
                            asst.stopReason != StopReason.ABORTED
                        ) {
                            val base = calculateContextTokens(asst.usage)
                            if (base > 0L) {
                                ctxHasAnchor = true
                                ctxAnchorTokens = base
                                asst.usage.contextWindow?.takeIf { it > 0 }?.let { ctxAnchorWindow = it }
                                ctxTrailingTokens = 0L
                                ctxPostCliCompactionUnknown = false
                                ctxLiveCompacted = false
                                idx++
                                continue
                            }
                        }
                    }
                    if (!(isCli && msg.role == "system")) {
                        ctxTrailingTokens += estimateMessageTokens(msg)
                    }
                    idx++
                }
            }
        }

        if (needFullRebuild) {
            rebuildContextAccumulatorLocked(msgs, curModel)
        }

        ctxMsgsRef = msgs
        ctxModelRef = curModel
        ctxSessionRev = curRev

        val liveMatches = ctxLiveProvider != null && ctxLiveProvider.equals(curModel.provider, ignoreCase = true)
        val liveTok = if (liveMatches) ctxLiveTokens else null
        val liveWin = if (liveMatches) ctxLiveWindow else null
        val liveComp = if (liveMatches) ctxLiveCompacted else false
        val effectiveWindow = (liveWin ?: ctxAnchorWindow ?: curModel.contextWindow).coerceAtLeast(0)

        val snapshot = when {
            liveTok != null -> ContextUsageSnapshot(
                tokens = liveTok,
                contextWindow = effectiveWindow,
                source = ContextEstimateSource.EXACT,
            )
            liveComp || (isCli && ctxPostCliCompactionUnknown) -> ContextUsageSnapshot(
                tokens = null,
                contextWindow = effectiveWindow,
                source = ContextEstimateSource.UNKNOWN,
            )
            ctxHasAnchor -> ContextUsageSnapshot(
                tokens = ctxAnchorTokens + ctxTrailingTokens,
                contextWindow = effectiveWindow,
                source = if (ctxTrailingTokens == 0L) ContextEstimateSource.EXACT else ContextEstimateSource.HYBRID,
            )
            else -> {
                val bounded = if (isCli && ctxSawForeignAssistant) {
                    val maxChars = settingsManager.getCliBackendsSettings().handoffMaxChars
                    if (maxChars > 0) minOf(ctxTrailingTokens, (maxChars.toLong() + 3L) / 4L) else ctxTrailingTokens
                } else {
                    ctxTrailingTokens
                }
                ContextUsageSnapshot(
                    tokens = bounded,
                    contextWindow = effectiveWindow,
                    source = ContextEstimateSource.ESTIMATED,
                )
            }
        }

        ctxFastCache = FastContextCache(
            msgsRef = msgs,
            modelRef = curModel,
            sessionRev = curRev,
            liveVersion = curLiveVer,
            snapshot = snapshot,
        )
        snapshot
    }

    private fun rebuildContextAccumulatorLocked(
        msgs: List<AgentMessage>,
        curModel: Model,
    ) {
        val isCli = curModel.isCliBackend
        val safeMinIdx = ctxMinValidUsageIdx.coerceIn(0, msgs.size)
        var trailing = 0L
        var sawForeign = false
        var foundAnchor = false
        var anchorTok = 0L
        var anchorWin: Int? = null

        val iter = msgs.listIterator(msgs.size)
        var idx = msgs.size
        while (iter.hasPrevious()) {
            idx--
            val msg = iter.previous()
            val asst = msg.asAssistantOrNull()
            if (asst != null) {
                val isForeignForCli = isCli && !asst.provider.equals(curModel.provider, ignoreCase = true)
                if (isForeignForCli) {
                    sawForeign = true
                } else if (
                    !sawForeign &&
                    idx >= safeMinIdx &&
                    asst.stopReason != StopReason.ERROR &&
                    asst.stopReason != StopReason.ABORTED
                ) {
                    val base = calculateContextTokens(asst.usage)
                    if (base > 0L) {
                        foundAnchor = true
                        anchorTok = base
                        anchorWin = asst.usage.contextWindow?.takeIf { it > 0 }
                        break
                    }
                }
            }
            if (!(isCli && msg.role == "system")) {
                trailing += estimateMessageTokens(msg)
            }
        }

        ctxHasAnchor = foundAnchor
        ctxAnchorTokens = anchorTok
        ctxAnchorWindow = anchorWin
        ctxTrailingTokens = trailing
        ctxSawForeignAssistant = sawForeign
    }

    /**
     * Read-only O(1) amortized estimate of total context tokens currently held in [agent.messages]
     * (or live external CLI context occupancy when streaming).
     */
    public fun currentContextTokenEstimate(): Long = getContextUsage().effectiveTokens

    public suspend fun close() {
        try {
            withContext(NonCancellable) {
                runCatching { agent.close() }
                val retired = sessionLock.withLock { drainRetiredMcpManagersLocked() }
                for (mgr in retired) {
                    runCatching { mgr.closeAll() }
                }
                if (ownsMcpManager) {
                    runCatching { mcpManager?.closeAll() }
                }
            }
        } finally {
            dispose()
        }
    }

    public fun dispose() {
        sessionLock.withLock { revision++ }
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
        agent.clearAllQueues()
        val finalMsgs = ensureSystemMessage(ctx.messages)
        val addedLeadingSys = finalMsgs.size - ctx.messages.size
        agent.messages = finalMsgs
        agent.sessionId = sessionManager.getSessionId()
        ctx.model?.let { ref ->
            val found = modelRegistry.find(ref.provider, ref.modelId)
                ?: if (isCliProvider(ref.provider)) modelRegistry.resolve(ref.modelId, providerHint = ref.provider) else null
            found?.let { agent.model = it }
        }
        if (sessionManager.hasEntryTypeOnBranch("thinking_level_change")) {
            ThinkingLevel.entries.firstOrNull { it.name.equals(ctx.thinkingLevel, ignoreCase = true) }?.let {
                agent.thinkingLevel = clampThinkingLevel(agent.model, it)
            }
        } else {
            agent.thinkingLevel = clampThinkingLevel(agent.model, agent.thinkingLevel)
        }
        sessionLock.withLock {
            resetContextTrackerLocked(minValidIdx = ctx.minValidUsageMessageIndex + addedLeadingSys)
        }
    }

    private fun rewindTrailingErrorEntry(failedAssistant: AssistantMessage) {
        sessionLock.withLock {
            val leafId = sessionManager.getLeafId()
            val leafEntry = leafId?.let { sessionManager.getEntry(it) }
            if (leafEntry is dev.pik.coding.session.SessionMessageEntry &&
                leafEntry.message.asAssistantOrNull() == failedAssistant
            ) {
                sessionManager.branch(leafEntry.parentId)
                revision++
            }
            if (agent.messages.lastOrNull()?.asAssistantOrNull() == failedAssistant) {
                agent.messages = agent.messages.dropLast(1)
            }
        }
    }

    private suspend fun handlePostRunRecovery() {
        if (sessionLock.withLock { abortRequested }) return
        val last = lastAssistantMessage ?: return
        val caps = agent.activeCapabilities

        // 1. Overflow auto-compaction + retry (skipped when external CLI manages its own compaction)
        if (!caps.managesOwnCompaction && autoCompactionEnabled && isContextOverflow(last, model.contextWindow)) {
            // Silent overflow on a completed response (StopReason.STOP): compact context for the next turn,
            // but do NOT call agent.continueRun() (cannot continue from a completed assistant response).
            if (last.stopReason == StopReason.STOP) {
                try {
                    compactInternal(reason = "overflow", allowWhilePromptRunning = true)
                } catch (ce: CancellationException) {
                    if (sessionLock.withLock { abortRequested }) return
                    throw ce
                }
                lastAssistantMessage = null
                return
            }
            // Recoverable overflow (StopReason.ERROR or zero-output StopReason.LENGTH):
            // rewind trailing failed/truncated assistant message, compact once, and retry.
            // If compaction fails, restore the previous branch pointer so history is not silently altered.
            if (!overflowRecoveryAttempted) {
                overflowRecoveryAttempted = true
                val prevLeafId = sessionLock.withLock { sessionManager.getLeafId() }
                val prevMessages = agent.messages
                rewindTrailingErrorEntry(last)
                try {
                    compactInternal(reason = "overflow", allowWhilePromptRunning = true)
                } catch (e: Throwable) {
                    sessionLock.withLock {
                        if (prevLeafId != null && sessionManager.getEntry(prevLeafId) != null) {
                            sessionManager.branch(prevLeafId)
                            revision++
                        }
                        agent.messages = prevMessages
                    }
                    if (e is CancellationException && sessionLock.withLock { abortRequested }) return
                    throw e
                }
                lastAssistantMessage = null
                if (!sessionLock.withLock { abortRequested }) {
                    agent.continueRun()
                }
            }
            return
        }

        // 2. Transient provider error auto-retry (skipped when external CLI manages its own retries/side effects)
        val retrySettings = settingsManager.getRetrySettings()
        if (!caps.managesOwnRetries && retrySettings.enabled && last.stopReason == StopReason.ERROR && isTransientRetryableError(last.errorMessage)) {
            var attempt = 1
            var latestErr = last.errorMessage ?: "Transient error"
            var failedMsg: AssistantMessage = last
            while (attempt <= retrySettings.maxRetries) {
                if (sessionLock.withLock { abortRequested }) {
                    emit(AgentSessionEvent.AutoRetryEnd(success = false, attempt = attempt, finalError = "Aborted"))
                    return
                }
                val delayMs = min(
                    (retrySettings.baseDelayMs * 2.0.pow(attempt - 1)).toLong(),
                    retrySettings.maxDelayMs,
                )
                emit(AgentSessionEvent.AutoRetryStart(attempt, retrySettings.maxRetries, delayMs, latestErr))
                val abortedDuringDelay = try {
                    coroutineScope {
                        val delayJob = launch { delay(delayMs) }
                        val alreadyAborted = sessionLock.withLock {
                            if (abortRequested) {
                                true
                            } else {
                                activeRecoveryJob = delayJob
                                false
                            }
                        }
                        if (alreadyAborted) {
                            delayJob.cancel(CancellationException("Aborted"))
                        }
                        try {
                            delayJob.join()
                            sessionLock.withLock { abortRequested }
                        } finally {
                            sessionLock.withLock { if (activeRecoveryJob === delayJob) activeRecoveryJob = null }
                        }
                    }
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        emit(AgentSessionEvent.AutoRetryEnd(success = false, attempt = attempt, finalError = "Aborted"))
                    }
                    if (sessionLock.withLock { abortRequested }) return
                    throw ce
                }
                if (abortedDuringDelay) {
                    emit(AgentSessionEvent.AutoRetryEnd(success = false, attempt = attempt, finalError = "Aborted"))
                    return
                }
                rewindTrailingErrorEntry(failedMsg)
                lastAssistantMessage = null
                agent.continueRun()
                val retried = lastAssistantMessage
                if (retried?.stopReason == StopReason.ABORTED || sessionLock.withLock { abortRequested }) {
                    emit(AgentSessionEvent.AutoRetryEnd(success = false, attempt = attempt, finalError = "Aborted"))
                    return
                }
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
        if (!caps.managesOwnCompaction && autoCompactionEnabled && after != null && after.stopReason != StopReason.ERROR && after.stopReason != StopReason.ABORTED) {
            val ctxUsage = getContextUsage()
            if (shouldCompact(ctxUsage.effectiveTokens, ctxUsage.contextWindow, settingsManager.getCompactionSettings())) {
                try {
                    compactInternal(reason = "threshold", allowWhilePromptRunning = true)
                } catch (ce: CancellationException) {
                    if (!sessionLock.withLock { abortRequested }) throw ce
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun isTransientRetryableError(errorMessage: String?): Boolean =
        isRetryableProviderErrorMessage(errorMessage)
}
