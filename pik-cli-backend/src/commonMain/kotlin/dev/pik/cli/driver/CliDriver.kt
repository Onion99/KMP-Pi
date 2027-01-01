package dev.pik.cli.driver

import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.RuntimeCapabilities
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.session.CliSessionBinding
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
public enum class CliAvailabilityState {
    @SerialName("ready") READY,
    @SerialName("not_installed") NOT_INSTALLED,
    @SerialName("not_authenticated") NOT_AUTHENTICATED,
    @SerialName("unsupported_platform") UNSUPPORTED_PLATFORM,
    @SerialName("error") ERROR,
}

@Serializable
public data class CliProbeStatus(
    val providerId: String,
    val state: CliAvailabilityState,
    val executablePath: String? = null,
    val version: String? = null,
    val protocol: String? = null,
    val detail: String? = null,
) {
    public val isReady: Boolean get() = state == CliAvailabilityState.READY
}

@Serializable
public data class CliMcpServerSpec(
    val name: String,
    val transport: String, // "stdio" | "http"
    val command: String? = null,
    val args: List<String> = emptyList(),
    val url: String? = null,
    val env: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
)

public data class CliApprovalRequest(
    val requestId: String,
    val providerId: String,
    val kind: Kind,
    val title: String,
    val detail: String,
    val command: String? = null,
    val filePath: String? = null,
    val rawArguments: JsonObject = JsonObject(emptyMap()),
    val options: List<Option> = emptyList(),
) {
    public enum class Kind { COMMAND, FILE_CHANGE, PERMISSION, USER_INPUT }
    public data class Option(
        val id: String,
        val label: String,
        val effect: Effect,
    )
    public enum class Effect { ALLOW_ONCE, ALLOW_SESSION, DENY_CONTINUE, DENY_ABORT }
}

public sealed interface CliApprovalDecision {
    public data class AllowOnce(
        val optionId: String? = null,
        val updatedInput: JsonObject? = null,
    ) : CliApprovalDecision

    public data class AllowForSession(val optionId: String? = null) : CliApprovalDecision
    public data class Deny(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
    public data class CancelTurn(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
    public data class TextAnswer(val answers: Map<String, String>) : CliApprovalDecision
}

public fun interface CliApprovalHandler {
    public suspend fun requestApproval(request: CliApprovalRequest): CliApprovalDecision
}

public class CliSessionExpiredException(
    public val remoteSessionId: String,
    message: String,
) : IllegalStateException(message)

public data class CliTurnRequest(
    val cwd: String,
    val model: Model,
    val thinkingLevel: ThinkingLevel,
    val initialPrompts: List<AgentMessage>,
    val promptText: String,
    val images: List<ImageContent> = emptyList(),
    val explicitSystemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val contextPrefix: String? = null,
    val existingBinding: CliSessionBinding? = null,
    val forkFromBinding: CliSessionBinding? = null,
    val permissionPolicy: CliPermissionPolicy = CliPermissionPolicy.YOLO,
    val envPolicy: CliEnvPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
    val mcpMode: CliMcpMode = CliMcpMode.INHERIT,
    val forwardedMcpServers: List<CliMcpServerSpec> = emptyList(),
    val projectTrusted: Boolean = true,
    val backendConfig: SingleCliBackendConfig = SingleCliBackendConfig(),
    val approvalHandler: CliApprovalHandler = CliApprovalHandler { CliApprovalDecision.Deny("No interactive UI") },
    val debugLogSink: ((direction: String, line: String) -> Unit)? = null,
    val toolResultGuard: ((toolName: String, result: AgentToolResult) -> AgentToolResult)? = null,
    val onContextUpdate: ((contextTokens: Long?, contextWindow: Int?) -> Unit)? = null,
    val onRemoteCompacted: (() -> Unit)? = null,
)

public data class CliTurnOutcome(
    val messages: List<AgentMessage>,
    val remoteSessionId: String?,
    val protocol: String,
    val lastTurnId: String? = null,
    val resolvedModel: String? = null,
    val resolvedContextWindow: Int? = null,
)

internal const val WARM_MODELS_CACHE_TTL_MS: Long = 300_000L

public interface CliDriver {
    public val providerId: String
    public val api: String
    public val capabilities: RuntimeCapabilities

    public suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus
    public suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> = emptyList()
    public suspend fun discoverModels(
        config: SingleCliBackendConfig,
        forceRefresh: Boolean,
    ): List<Model> = discoverModels(config)
    public suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
    ): CliTurnOutcome

    public suspend fun compactSession(
        binding: CliSessionBinding,
        cwd: String,
        config: SingleCliBackendConfig,
        envPolicy: CliEnvPolicy,
    ): Boolean = false

    public suspend fun prewarm(
        cwd: String,
        config: SingleCliBackendConfig = SingleCliBackendConfig(),
        envPolicy: CliEnvPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
        permissionPolicy: CliPermissionPolicy = CliPermissionPolicy.YOLO,
        projectTrusted: Boolean = true,
        explicitSystemPrompt: String? = null,
        appendSystemPrompt: List<String> = emptyList(),
        mcpMode: CliMcpMode = CliMcpMode.INHERIT,
        forwardedMcpServers: List<CliMcpServerSpec> = emptyList(),
        debugLogSink: ((direction: String, line: String) -> Unit)? = null,
        initialModelId: String? = null,
        initialThinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): Boolean = false

    public fun loginCommand(config: SingleCliBackendConfig): Pair<String, List<String>>

    public suspend fun close() {}
}
