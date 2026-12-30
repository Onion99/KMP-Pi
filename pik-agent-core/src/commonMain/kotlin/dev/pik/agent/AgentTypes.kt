@file:OptIn(ExperimentalSerializationApi::class)

package dev.pik.agent

import dev.pik.ai.auth.AuthResult
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.CacheRetention
import dev.pik.ai.model.ClientIdentity
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ProviderResponse
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.ThinkingBudgets
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolChoice
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

public typealias StreamFn = suspend (Model, TranscriptContext, SimpleStreamOptions) -> AssistantMessageEventStream

public typealias AgentEventSink = suspend (AgentEvent) -> Unit

/**
 * Capability flags advertised by an [AgentTurnRunner] for a given [Model].
 */
public data class RuntimeCapabilities(
    val executesToolsExternally: Boolean = false,
    val managesOwnCompaction: Boolean = false,
    val managesOwnRetries: Boolean = false,
    val supportsLiveSteer: Boolean = false,
    val supportsGracefulInterrupt: Boolean = false,
    val supportsSessionResume: Boolean = false,
    val supportsSessionFork: Boolean = false,
    val supportsTurnLevelFork: Boolean = false,
    val supportsNativeCompact: Boolean = false,
    val supportsImages: Boolean = true,
    val supportsMcpPassthrough: Boolean = false,
) {
    public companion object {
        public val LOCAL_DEFAULT: RuntimeCapabilities = RuntimeCapabilities()
    }
}

public sealed interface AgentTurnRequest {
    public val context: AgentContext
    public val config: AgentLoopConfig

    public data class Prompt(
        val prompts: List<AgentMessage>,
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentTurnRequest

    public data class Continue(
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentTurnRequest
}

/**
 * Pluggable turn execution engine used by [Agent].
 * Defaults to [LocalLoopTurnRunner] running in-process [runAgentLoop] / [runAgentLoopContinue].
 */
public interface AgentTurnRunner {
    public fun capabilitiesFor(model: Model): RuntimeCapabilities = RuntimeCapabilities.LOCAL_DEFAULT

    public suspend fun run(
        request: AgentTurnRequest,
        emit: AgentEventSink,
    ): List<AgentMessage>

    /**
     * Non-suspending live steering hook invoked from [Agent.steer] while a run is active.
     * Returns `true` if the runner took ownership of delivering [message] mid-turn;
     * returns `false` so [Agent] retains [message] in its steering queue for the next turn boundary.
     */
    public fun tryDeliverLiveSteer(message: AgentMessage): Boolean = false

    /**
     * Overload with an explicit [onUndelivered] fallback callback so runners that dispatch live
     * steering asynchronously (e.g. Codex `turn/steer`) can return undelivered messages back to
     * [Agent]'s steering queue if the active turn rejects or closes before delivery.
     */
    public fun tryDeliverLiveSteer(
        message: AgentMessage,
        onUndelivered: (AgentMessage) -> Unit,
    ): Boolean = tryDeliverLiveSteer(message)

    public suspend fun close() {}
}

public class LocalLoopTurnRunner(
    private val streamFnProvider: () -> StreamFn,
) : AgentTurnRunner {
    override suspend fun run(
        request: AgentTurnRequest,
        emit: AgentEventSink,
    ): List<AgentMessage> = when (request) {
        is AgentTurnRequest.Prompt -> runAgentLoop(
            prompts = request.prompts,
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
        is AgentTurnRequest.Continue -> runAgentLoopContinue(
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
    }
}

/**
 * Execution mode for multiple tool calls returned in a single assistant message.
 */
@Serializable
public enum class ToolExecutionMode {
    @SerialName("sequential") SEQUENTIAL,
    @SerialName("parallel") PARALLEL,
}

/**
 * Controls how queued steering or follow-up messages are drained at loop drain points.
 */
@Serializable
public enum class QueueMode {
    @SerialName("all") ALL,
    @SerialName("one-at-a-time") ONE_AT_A_TIME,
}

/**
 * Unified message type in agent transcripts: wraps standard LLM [Message] values or custom
 * app-specific messages (e.g. `bashExecution`, `compactionSummary`, `branchSummary`, `custom`).
 * Serializes flat to exact TS Pi JSON wire format using `"role"` as the discriminator.
 */
@Serializable(with = AgentMessageSerializer::class)
public sealed interface AgentMessage {
    public val role: String
    public val timestamp: Long

    public data class Llm(val message: Message) : AgentMessage {
        override val role: String
            get() = when (message) {
                is SystemMessage -> "system"
                is UserMessage -> "user"
                is AssistantMessage -> "assistant"
                is ToolResultMessage -> "toolResult"
            }
        override val timestamp: Long get() = message.timestamp
    }

    public data class Custom(
        override val role: String,
        val payload: JsonObject,
        override val timestamp: Long,
    ) : AgentMessage

    public companion object {
        public fun of(message: Message): AgentMessage = Llm(message)
    }
}

public fun Message.toAgentMessage(): AgentMessage = AgentMessage.Llm(this)
public fun AgentMessage.asLlmOrNull(): Message? = (this as? AgentMessage.Llm)?.message
public fun AgentMessage.asSystemOrNull(): SystemMessage? = (this as? AgentMessage.Llm)?.message as? SystemMessage
public fun AgentMessage.asUserOrNull(): UserMessage? = (this as? AgentMessage.Llm)?.message as? UserMessage
public fun AgentMessage.asAssistantOrNull(): AssistantMessage? = (this as? AgentMessage.Llm)?.message as? AssistantMessage
public fun AgentMessage.asToolResultOrNull(): ToolResultMessage? = (this as? AgentMessage.Llm)?.message as? ToolResultMessage

public object AgentMessageSerializer : KSerializer<AgentMessage> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    private val standardRoles = setOf("system", "user", "assistant", "toolResult")

    override fun serialize(encoder: Encoder, value: AgentMessage) {
        when (value) {
            // Stream directly without constructing an intermediate JsonObject DOM tree;
            // must go through encodeSerializableValue so kotlinx.serialization emits the polymorphic "role" discriminator.
            is AgentMessage.Llm -> encoder.encodeSerializableValue(Message.serializer(), value.message)
            is AgentMessage.Custom -> {
                val jsonEncoder = encoder as? JsonEncoder
                    ?: error("AgentMessageSerializer only supports JSON encoding")
                val merged = LinkedHashMap<String, JsonElement>(value.payload.size + 2)
                merged.putAll(value.payload)
                merged["role"] = JsonPrimitive(value.role)
                merged["timestamp"] = JsonPrimitive(value.timestamp)
                jsonEncoder.encodeJsonElement(JsonObject(merged))
            }
        }
    }

    override fun deserialize(decoder: Decoder): AgentMessage {
        val jsonDecoder = decoder as? JsonDecoder
            ?: error("AgentMessageSerializer only supports JSON decoding")
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val role = obj["role"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("AgentMessage missing 'role' field")
        return if (role in standardRoles) {
            AgentMessage.Llm(jsonDecoder.json.decodeFromJsonElement(Message.serializer(), obj))
        } else {
            val ts = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
            AgentMessage.Custom(role = role, payload = obj, timestamp = ts)
        }
    }
}

/**
 * Result produced by an [AgentTool] execution (final or streaming partial update).
 */
@Serializable
public data class AgentToolResult(
    val content: List<ContentBlock>,
    val details: JsonElement? = null,
    val structuredContent: JsonElement? = null,
    val usage: Usage? = null,
    val isError: Boolean = false,
    val terminate: Boolean = false,
)

/**
 * Executable tool registered with an [Agent] or agent loop.
 */
public interface AgentTool {
    public val name: String
    public val label: String get() = name
    public val description: String
    public val parameters: JsonObject
    public val outputSchema: JsonObject? get() = null
    public val executionMode: ToolExecutionMode? get() = null

    /** Optional compatibility shim transforming raw model args before schema validation. */
    public fun prepareArguments(rawArgs: JsonObject): JsonObject = rawArgs

    /** Optional hook invoked when replaying a recorded tool result (e.g. session restore / durable replay). */
    public fun replay(params: JsonObject, result: AgentToolResult): AgentToolResult = result

    public suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit = {},
    ): AgentToolResult

    public fun toToolDeclaration(): Tool = Tool(
        name = name,
        description = description,
        parameters = parameters,
    )
}

public data class AgentContext(
    val messages: MutableList<AgentMessage>,
    val tools: List<AgentTool> = emptyList(),
)

public data class BeforeToolCallContext(
    val assistantMessage: AssistantMessage,
    val toolCall: ToolCall,
    val args: JsonObject,
    val context: AgentContext,
)

public data class BeforeToolCallResult(
    val block: Boolean = false,
    val reason: String? = null,
    val terminate: Boolean = false,
)

public data class AfterToolCallContext(
    val assistantMessage: AssistantMessage,
    val toolCall: ToolCall,
    val args: JsonObject,
    val result: AgentToolResult,
    val isError: Boolean,
    val context: AgentContext,
)

public data class AfterToolCallResult(
    val content: List<ContentBlock>? = null,
    val details: JsonElement? = null,
    val structuredContent: JsonElement? = null,
    val isError: Boolean? = null,
    val usage: Usage? = null,
    val terminate: Boolean? = null,
)

public data class AgentToolCallOutcome(
    val toolCall: ToolCall,
    val result: AgentToolResult,
    val isError: Boolean,
    val durationMs: Long? = null,
)

public data class AgentTurnContext(
    val message: AssistantMessage,
    val toolResults: List<ToolResultMessage>,
    val context: AgentContext,
    val newMessages: List<AgentMessage>,
)

public enum class AgentTurnDecision {
    CONTINUE,
    END,
}

public data class AgentLoopTurnUpdate(
    val context: AgentContext? = null,
    val messages: List<AgentMessage>? = null,
    val model: Model? = null,
    val thinkingLevel: ThinkingLevel? = null,
)

public data class PrepareRequestContext(
    val context: AgentContext,
    val model: Model,
    val thinkingLevel: ThinkingLevel,
)

public data class AgentRequestUpdate(
    val context: AgentContext? = null,
    val model: Model? = null,
    val thinkingLevel: ThinkingLevel? = null,
)

public data class AgentLoopConfig(
    val model: Model,
    val apiKey: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val headers: Map<String, String?>? = null,
    val cacheRetention: CacheRetention? = null,
    val sessionId: String? = null,
    val timeoutMs: Long? = null,
    val maxRetries: Int? = null,
    val maxRetryDelayMs: Long? = null,
    val toolChoice: ToolChoice? = null,
    val reasoning: ThinkingLevel? = null,
    val thinkingBudgets: ThinkingBudgets? = null,
    val onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = null,
    val onResponse: (suspend (ProviderResponse, Model) -> Unit)? = null,
    val onProviderStreamEvent: (suspend (AssistantMessageEvent) -> Unit)? = null,
    val identity: ClientIdentity? = null,
    val missingToolError: ((ToolCall) -> String)? = null,
    val samplingParams: Map<String, JsonElement>? = null,
    val toolExecution: ToolExecutionMode = ToolExecutionMode.PARALLEL,
    val convertToLlm: suspend (List<AgentMessage>) -> List<Message> = ::defaultConvertToLlm,
    val transformContext: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = null,
    val getApiKey: (suspend (String) -> String?)? = null,
    val resolveAuth: (suspend (String) -> AuthResult?)? = null,
    val beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)? = null,
    val afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)? = null,
    val finishTurn: (suspend (AgentTurnContext) -> AgentTurnDecision?)? = null,
    val prepareRequest: (suspend (PrepareRequestContext) -> AgentRequestUpdate?)? = null,
    val prepareNextTurn: (suspend (AgentTurnContext) -> AgentLoopTurnUpdate?)? = null,
    val getSteeringMessages: (suspend () -> List<AgentMessage>)? = null,
    val getFollowUpMessages: (suspend () -> List<AgentMessage>)? = null,
)

public fun defaultConvertToLlm(messages: List<AgentMessage>): List<Message> =
    messages.mapNotNull { it.asLlmOrNull() }

/**
 * Lifecycle events emitted by the agent loop and [Agent].
 * Mirrors TS `@earendil-works/pik-agent-core` `AgentEvent`.
 */
@Serializable
@JsonClassDiscriminator("type")
public sealed interface AgentEvent {
    @Serializable
    @SerialName("agent_start")
    public data object AgentStart : AgentEvent

    @Serializable
    @SerialName("agent_end")
    public data class AgentEnd(val messages: List<AgentMessage>) : AgentEvent

    @Serializable
    @SerialName("turn_start")
    public data object TurnStart : AgentEvent

    @Serializable
    @SerialName("turn_end")
    public data class TurnEnd(
        val message: AgentMessage,
        val toolResults: List<ToolResultMessage>,
    ) : AgentEvent

    @Serializable
    @SerialName("message_start")
    public data class MessageStart(val message: AgentMessage) : AgentEvent

    @Serializable
    @SerialName("message_update")
    public data class MessageUpdate(
        val message: AgentMessage,
        val assistantMessageEvent: AssistantMessageEvent,
    ) : AgentEvent

    @Serializable
    @SerialName("message_end")
    public data class MessageEnd(val message: AgentMessage) : AgentEvent

    @Serializable
    @SerialName("tool_execution_start")
    public data class ToolExecutionStart(
        val toolCallId: String,
        val toolName: String,
        val args: JsonObject,
    ) : AgentEvent

    @Serializable
    @SerialName("tool_execution_update")
    public data class ToolExecutionUpdate(
        val toolCallId: String,
        val toolName: String,
        val args: JsonObject,
        val partialResult: AgentToolResult,
    ) : AgentEvent

    @Serializable
    @SerialName("tool_execution_end")
    public data class ToolExecutionEnd(
        val toolCallId: String,
        val toolName: String,
        val result: AgentToolResult,
        val isError: Boolean,
        val durationMs: Long? = null,
    ) : AgentEvent
}
