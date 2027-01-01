@file:OptIn(ExperimentalSerializationApi::class)

package dev.pik.ai.model

import dev.pik.ai.util.currentTimeMillis
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Shared JSON codec matching TS Pi wire conventions (omits nulls, tolerates unknown keys). */
public val PikAiJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

public object KnownApi {
    public const val OPENAI_COMPLETIONS: String = "openai-completions"
    public const val OPENAI_RESPONSES: String = "openai-responses"
    public const val OPENAI_CODEX_RESPONSES: String = "openai-codex-responses"
    public const val ANTHROPIC_MESSAGES: String = "anthropic-messages"
    public const val GOOGLE_GENERATIVE_AI: String = "google-generative-ai"
    public const val GOOGLE_VERTEX: String = "google-vertex"
    public const val GOOGLE_INTERACTIONS: String = "google-interactions"
    public const val FAUX: String = "faux"
    public const val CLI_CODEX: String = "cli-codex"
    public const val CLI_CLAUDE: String = "cli-claude"
    public const val CLI_AGY: String = "cli-agy"
    public const val CLI_ACP: String = "cli-acp"
}

public object KnownProvider {
    public const val OPENAI: String = "openai"
    public const val OPENAI_CODEX: String = "openai-codex"
    public const val ANTHROPIC: String = "anthropic"
    public const val GOOGLE: String = "google"
    public const val GOOGLE_AI_ULTRA: String = "google-ai-ultra"
    public const val GOOGLE_VERTEX: String = "google-vertex"
    public const val DEEPSEEK: String = "deepseek"
    public const val GROQ: String = "groq"
    public const val OPENROUTER: String = "openrouter"
    public const val XAI: String = "xai"
    public const val ZAI: String = "zai"
    public const val ZAI_CODING_CN: String = "zai-coding-cn"
    public const val OLLAMA: String = "ollama"
    public const val FAUX: String = "faux"
    public const val CODEX_CLI: String = "codex-cli"
    public const val CLAUDE_CLI: String = "claude-cli"
    public const val AGY_CLI: String = "agy-cli"
    public const val ACP_CLI: String = "acp-cli"
}

public fun isCliApi(api: String): Boolean =
    api == KnownApi.CLI_CODEX ||
        api == KnownApi.CLI_CLAUDE ||
        api == KnownApi.CLI_AGY ||
        api == KnownApi.CLI_ACP

public fun isCliProvider(provider: String): Boolean {
    val norm = provider.lowercase()
    return norm == KnownProvider.CODEX_CLI ||
        norm == KnownProvider.CLAUDE_CLI ||
        norm == KnownProvider.AGY_CLI ||
        norm == KnownProvider.ACP_CLI ||
        norm.startsWith("acp-")
}

public val Model.isCliBackend: Boolean
    get() = isCliApi(api)

@Serializable
public enum class StopReason {
    @SerialName("pending") PENDING,
    @SerialName("stop") STOP,
    @SerialName("length") LENGTH,
    @SerialName("toolUse") TOOL_USE,
    @SerialName("error") ERROR,
    @SerialName("aborted") ABORTED,
    @SerialName("deferred") DEFERRED,
}

@Serializable
public enum class ThinkingLevel {
    @SerialName("off") OFF,
    @SerialName("minimal") MINIMAL,
    @SerialName("low") LOW,
    @SerialName("medium") MEDIUM,
    @SerialName("high") HIGH,
    @SerialName("xhigh") XHIGH,
    @SerialName("max") MAX,
}

@Serializable
public enum class CacheRetention {
    @SerialName("none") NONE,
    @SerialName("short") SHORT,
    @SerialName("long") LONG,
}

@Serializable
public enum class ModelInputModality {
    @SerialName("text") TEXT,
    @SerialName("image") IMAGE,
}

@Serializable
public enum class ToolChoice {
    @SerialName("auto") AUTO,
    @SerialName("none") NONE,
}

@Serializable
@JsonClassDiscriminator("type")
public sealed interface ContentBlock

@Serializable
@SerialName("text")
public data class TextContent(
    val text: String,
    val textSignature: String? = null,
) : ContentBlock

@Serializable
@SerialName("thinking")
public data class ThinkingContent(
    val thinking: String,
    val thinkingSignature: String? = null,
    val redacted: Boolean? = null,
) : ContentBlock

@Serializable
@SerialName("image")
public data class ImageContent(
    val data: String,
    val mimeType: String,
) : ContentBlock

@Serializable
@SerialName("toolCall")
public data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val thoughtSignature: String? = null,
    val namespace: String? = null,
    val argumentsError: String? = null,
) : ContentBlock

@Serializable
public data class UsageCost(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val total: Double = 0.0,
    val totalFromProvider: Boolean? = null,
)

@Serializable
public data class Usage(
    val input: Long = 0L,
    val output: Long = 0L,
    val cacheRead: Long = 0L,
    val cacheWrite: Long = 0L,
    val cacheWrite1h: Long? = null,
    val reasoning: Long? = null,
    val imageOutput: Long? = null,
    val totalTokens: Long = 0L,
    val cost: UsageCost = UsageCost(),
    /**
     * Authoritative point-in-time context window occupancy (tokens) when distinct from cumulative
     * [totalTokens] (e.g. external CLI turns with multiple internal tool-loop LLM calls).
     */
    val contextTokens: Long? = null,
    /**
     * Authoritative context window capacity (tokens) reported at runtime by the provider or CLI
     * (e.g. ACP `usage_update.size`, Codex `modelContextWindow`, Claude `modelUsage.*.contextWindow`).
     */
    val contextWindow: Int? = null,
) {
    public companion object {
        public fun empty(): Usage = Usage()
    }
}

@Serializable
public data class Tool(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
public data class ToolReference(
    val name: String,
)

/**
 * Accepts either a plain JSON string (`"hello"`) or an array of [ContentBlock] on deserialization,
 * matching TS Pi's `string | (TextContent | ImageContent)[]` wire representation.
 */
public object FlexibleContentListSerializer : KSerializer<List<ContentBlock>> {
    private val listSerializer = ListSerializer(ContentBlock.serializer())
    override val descriptor: SerialDescriptor = listSerializer.descriptor

    override fun deserialize(decoder: Decoder): List<ContentBlock> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return listSerializer.deserialize(decoder)
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            is JsonPrimitive -> {
                if (element.isString) listOf(TextContent(element.content))
                else emptyList()
            }
            is JsonArray -> jsonDecoder.json.decodeFromJsonElement(listSerializer, element)
            else -> emptyList()
        }
    }

    override fun serialize(encoder: Encoder, value: List<ContentBlock>) {
        val jsonEncoder = encoder as? JsonEncoder
        if (jsonEncoder == null) {
            listSerializer.serialize(encoder, value)
            return
        }
        listSerializer.serialize(encoder, value)
    }
}

public object FlexibleTextContentListSerializer : KSerializer<List<TextContent>> {
    private val listSerializer = ListSerializer(TextContent.serializer())
    override val descriptor: SerialDescriptor = listSerializer.descriptor

    override fun deserialize(decoder: Decoder): List<TextContent> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return listSerializer.deserialize(decoder)
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            is JsonPrimitive -> if (element.isString) listOf(TextContent(element.content)) else emptyList()
            is JsonArray -> jsonDecoder.json.decodeFromJsonElement(listSerializer, element)
            else -> emptyList()
        }
    }

    override fun serialize(encoder: Encoder, value: List<TextContent>) {
        val jsonEncoder = encoder as? JsonEncoder
        if (jsonEncoder != null && value.size == 1 && value[0].textSignature == null) {
            jsonEncoder.encodeString(value[0].text)
        } else if (jsonEncoder != null && value.isEmpty()) {
            jsonEncoder.encodeString("")
        } else {
            listSerializer.serialize(encoder, value)
        }
    }
}

@Serializable
@JsonClassDiscriminator("role")
public sealed interface Message {
    public val timestamp: Long
}

@Serializable
@SerialName("system")
public data class SystemMessage(
    @Serializable(with = FlexibleTextContentListSerializer::class)
    val content: List<TextContent> = emptyList(),
    val sections: Map<String, String?>? = null,
    val toolsAdded: List<Tool>? = null,
    val toolsRemoved: List<ToolReference>? = null,
    override val timestamp: Long = 0L,
) : Message {
    public constructor(
        text: String,
        sections: Map<String, String?>? = null,
        toolsAdded: List<Tool>? = null,
        toolsRemoved: List<ToolReference>? = null,
        timestamp: Long = 0L,
    ) : this(
        content = if (text.isEmpty()) emptyList() else listOf(TextContent(text)),
        sections = sections,
        toolsAdded = toolsAdded,
        toolsRemoved = toolsRemoved,
        timestamp = timestamp,
    )
}

@Serializable
@SerialName("user")
public data class UserMessage(
    @Serializable(with = FlexibleContentListSerializer::class)
    val content: List<ContentBlock>,
    override val timestamp: Long = currentTimeMillis(),
) : Message {
    public constructor(
        text: String,
        images: List<ImageContent> = emptyList(),
        timestamp: Long = currentTimeMillis(),
    ) : this(
        content = buildList {
            add(TextContent(text))
            addAll(images)
        },
        timestamp = timestamp,
    )
}

@Serializable
@SerialName("assistant")
public data class AssistantMessage(
    val content: List<ContentBlock> = emptyList(),
    val api: String,
    val provider: String,
    val model: String,
    val responseModel: String? = null,
    val responseId: String? = null,
    val providerThinkingLevel: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val usage: Usage = Usage.empty(),
    val stopReason: StopReason = StopReason.PENDING,
    val errorMessage: String? = null,
    val rawStopReason: String? = null,
    val endTurn: Boolean? = null,
    override val timestamp: Long = currentTimeMillis(),
    val durationMs: Long? = null,
) : Message {
    public fun textContent(): String {
        var first: String? = null
        var sb: StringBuilder? = null
        for (i in content.indices) {
            val block = content[i] as? TextContent ?: continue
            if (first == null) {
                first = block.text
            } else {
                if (sb == null) {
                    sb = StringBuilder(first.length + block.text.length)
                    sb.append(first)
                }
                sb.append(block.text)
            }
        }
        return sb?.toString() ?: first ?: ""
    }

    public fun thinkingContent(): String {
        var first: String? = null
        var sb: StringBuilder? = null
        for (i in content.indices) {
            val block = content[i] as? ThinkingContent ?: continue
            if (first == null) {
                first = block.thinking
            } else {
                if (sb == null) {
                    sb = StringBuilder(first.length + block.thinking.length)
                    sb.append(first)
                }
                sb.append(block.thinking)
            }
        }
        return sb?.toString() ?: first ?: ""
    }

    public fun toolCalls(): List<ToolCall> = content.filterIsInstance<ToolCall>()
}

@Serializable
@SerialName("toolResult")
public data class ToolResultMessage(
    val toolCallId: String,
    val toolName: String,
    val content: List<ContentBlock>,
    val details: JsonElement? = null,
    val usage: Usage? = null,
    val isError: Boolean = false,
    override val timestamp: Long = currentTimeMillis(),
    val durationMs: Long? = null,
) : Message

@Serializable
public data class ModelCost(
    /** USD per 1M input tokens */
    val input: Double = 0.0,
    /** USD per 1M output tokens */
    val output: Double = 0.0,
    /** USD per 1M cache read tokens */
    val cacheRead: Double = 0.0,
    /** USD per 1M cache write tokens */
    val cacheWrite: Double = 0.0,
)

@Serializable
public data class ModelCompat(
    val supportsDeveloperRole: Boolean? = null,
    val maxTokensField: String? = null,
    val supportsStreamUsage: Boolean? = null,
    val supportsMidConvoSystemMessages: Boolean? = null,
    val supportsReasoningEffort: Boolean? = null,
    val reasoningField: String? = null,
    val thinkingFormat: String? = null,
    val zaiToolStream: Boolean? = null,
    val forceAdaptiveThinking: Boolean? = null,
    val supportsTemperature: Boolean? = null,
    val thinkingConfig: String? = null,
    val supportsStore: Boolean? = null,
    val requiresReasoningContentOnAssistantMessages: Boolean? = null,
)

@Serializable
public data class Model(
    val id: String,
    val name: String,
    val api: String,
    val provider: String,
    val baseUrl: String,
    val reasoning: Boolean = false,
    val thinkingLevelMap: Map<ThinkingLevel, String?>? = null,
    val input: List<ModelInputModality> = listOf(ModelInputModality.TEXT),
    val cost: ModelCost = ModelCost(),
    val contextWindow: Int = 128_000,
    val maxTokens: Int = 8_192,
    val headers: Map<String, String>? = null,
    val compat: ModelCompat? = null,
)

/**
 * Request input accepted by high-level stream entry points.
 * [normalizeContext] folds [systemPrompt] and [tools] into a leading [SystemMessage].
 */
public data class Context(
    val systemPrompt: String? = null,
    val messages: List<Message>,
    val tools: List<Tool>? = null,
)

/**
 * Normalized transcript passed to provider adapters. Only [dev.pik.ai.util.normalizeContext]
 * and transcript helpers can construct it, ensuring system prompt & tools always live in system messages.
 */
public class TranscriptContext internal constructor(
    public val messages: List<Message>,
) {
    override fun equals(other: Any?): Boolean = other is TranscriptContext && messages == other.messages
    override fun hashCode(): Int = messages.hashCode()
    override fun toString(): String = "TranscriptContext(messages=${messages.size})"
}

@Serializable
public data class ThinkingBudgets(
    val minimal: Int? = null,
    val low: Int? = null,
    val medium: Int? = null,
    val high: Int? = null,
)

public data class ProviderResponse(
    val status: Int,
    val headers: Map<String, String>,
)

/**
 * Optional client identity metadata propagated to provider adapters (e.g. `User-Agent`, app attribution headers).
 */
public data class ClientIdentity(
    val name: String,
    val version: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

public open class StreamOptions(
    public val apiKey: String? = null,
    public val providerEnv: Map<String, String>? = null,
    public val temperature: Double? = null,
    public val maxTokens: Int? = null,
    public val headers: Map<String, String?>? = null,
    public val cacheRetention: CacheRetention? = null,
    public val sessionId: String? = null,
    public val timeoutMs: Long? = null,
    public val maxRetries: Int? = null,
    public val maxRetryDelayMs: Long? = null,
    public val onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = null,
    public val onResponse: (suspend (ProviderResponse, Model) -> Unit)? = null,
    public val samplingParams: Map<String, JsonElement>? = null,
    public val identity: ClientIdentity? = null,
)

public class SimpleStreamOptions(
    apiKey: String? = null,
    providerEnv: Map<String, String>? = null,
    temperature: Double? = null,
    maxTokens: Int? = null,
    headers: Map<String, String?>? = null,
    cacheRetention: CacheRetention? = null,
    sessionId: String? = null,
    timeoutMs: Long? = null,
    maxRetries: Int? = null,
    maxRetryDelayMs: Long? = null,
    onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = null,
    onResponse: (suspend (ProviderResponse, Model) -> Unit)? = null,
    samplingParams: Map<String, JsonElement>? = null,
    identity: ClientIdentity? = null,
    public val toolChoice: ToolChoice? = null,
    public val reasoning: ThinkingLevel? = null,
    public val thinkingBudgets: ThinkingBudgets? = null,
) : StreamOptions(
    apiKey = apiKey,
    providerEnv = providerEnv,
    temperature = temperature,
    maxTokens = maxTokens,
    headers = headers,
    cacheRetention = cacheRetention,
    sessionId = sessionId,
    timeoutMs = timeoutMs,
    maxRetries = maxRetries,
    maxRetryDelayMs = maxRetryDelayMs,
    onPayload = onPayload,
    onResponse = onResponse,
    samplingParams = samplingParams,
    identity = identity,
)
