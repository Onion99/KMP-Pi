package dev.pik.ai.api

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolChoice
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.calculateCost
import dev.pik.ai.model.clampThinkingLevel
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.StreamingTextAccumulator
import dev.pik.ai.util.StreamingToolJsonAccumulator
import dev.pik.ai.util.contentText
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getSystemMessageText
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.renderSystemMessageUpdate
import dev.pik.ai.util.resolveTranscript
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * OpenAI Chat Completions streaming API adapter (`openai-completions`).
 * Works with OpenAI, DeepSeek, Groq, OpenRouter, xAI, Z.AI (GLM), Ollama, vLLM, and OpenAI-compatible gateways.
 */
public class OpenAiCompletionsApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_COMPLETIONS

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val apiKey = resolveApiKey(model, options)
        val headers = mergeRequestHeaders(
            defaults = buildMap {
                if (!apiKey.isNullOrBlank()) put("Authorization", "Bearer $apiKey")
            },
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        if (apiKey == null && headers.keys.none { it.equals("authorization", ignoreCase = true) } &&
            model.provider != "ollama"
        ) {
            throw IllegalStateException("No API key for provider: ${model.provider}")
        }

        val normalized = resolveTranscript(context, model.compat?.supportsMidConvoSystemMessages)
        val payload = buildRequestPayload(model, normalized, options)
        val url = "${model.baseUrl.trimEnd('/')}/chat/completions"

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false
        var sawFinishReason = false
        var activeBlockType: String? = null // "text" | "thinking"
        var activeBlockIndex = -1
        var activeTextAcc: StreamingTextAccumulator? = null

        data class ToolCallAcc(
            val contentIndex: Int,
            var id: String,
            var name: String,
            val argsAcc: StreamingToolJsonAccumulator = StreamingToolJsonAccumulator(),
        )
        val toolAccs = LinkedHashMap<Int, ToolCallAcc>()

        suspend fun emitStartIfNeeded() {
            if (!started) {
                started = true
                stream.send(AssistantMessageEvent.Start(output))
            }
        }

        suspend fun closeActiveTextOrThinking() {
            if (activeBlockType == "text" && activeBlockIndex in blocks.indices) {
                val prev = blocks[activeBlockIndex] as TextContent
                val txt = activeTextAcc?.fullText() ?: prev.text
                blocks[activeBlockIndex] = prev.copy(text = txt)
                output = output.copy(content = blocks.toList())
                stream.send(AssistantMessageEvent.TextEnd(activeBlockIndex, txt, output))
            } else if (activeBlockType == "thinking" && activeBlockIndex in blocks.indices) {
                val prev = blocks[activeBlockIndex] as ThinkingContent
                val th = activeTextAcc?.fullText() ?: prev.thinking
                blocks[activeBlockIndex] = prev.copy(thinking = th)
                output = output.copy(content = blocks.toList())
                stream.send(AssistantMessageEvent.ThinkingEnd(activeBlockIndex, th, output))
            }
            activeBlockType = null
            activeBlockIndex = -1
            activeTextAcc = null
        }

        executeSsePost(httpClient, url, payload, headers, model, options) { sse ->
            val data = sse.data.trim()
            if (data.isEmpty() || data == "[DONE]") return@executeSsePost

            val chunk = try {
                PikAiJson.parseToJsonElement(data).jsonObject
            } catch (_: Exception) {
                return@executeSsePost
            }

            val inBandError = chunk["error"]
            if (inBandError != null && inBandError !is JsonNull) {
                val errObj = inBandError as? JsonObject
                val errCode = (errObj?.get("code") as? JsonPrimitive)?.contentOrNull
                val errMsg = (errObj?.get("message") as? JsonPrimitive)?.contentOrNull
                    ?: (inBandError as? JsonPrimitive)?.contentOrNull
                    ?: inBandError.toString()
                val prefix = if (!errCode.isNullOrBlank()) "OpenAI stream error ($errCode): " else "OpenAI stream error: "
                throw IllegalStateException(prefix + errMsg)
            }

            emitStartIfNeeded()

            chunk["id"]?.jsonPrimitive?.contentOrNull?.let { id ->
                if (output.responseId == null) output = output.copy(responseId = id)
            }
            chunk["model"]?.jsonPrimitive?.contentOrNull?.let { rm ->
                if (output.responseModel == null) output = output.copy(responseModel = rm)
            }

            // Usage block
            (chunk["usage"] as? JsonObject)?.let { usageObj ->
                val promptTokens = usageObj["prompt_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                val completionTokens = usageObj["completion_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                val cachedTokens = (usageObj["prompt_tokens_details"] as? JsonObject)
                    ?.get("cached_tokens")?.jsonPrimitive?.longOrNull ?: 0L
                val reasoningTokens = (usageObj["completion_tokens_details"] as? JsonObject)
                    ?.get("reasoning_tokens")?.jsonPrimitive?.longOrNull
                val inputTokens = (promptTokens - cachedTokens).coerceAtLeast(0L)
                val totalTokens = usageObj["total_tokens"]?.jsonPrimitive?.longOrNull
                    ?: (promptTokens + completionTokens)
                val rawUsage = Usage(
                    input = inputTokens,
                    output = completionTokens,
                    cacheRead = cachedTokens,
                    cacheWrite = 0L,
                    reasoning = reasoningTokens,
                    totalTokens = totalTokens,
                )
                output = output.copy(usage = rawUsage.copy(cost = calculateCost(model, rawUsage)))
            }

            val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@executeSsePost
            val delta = choice["delta"] as? JsonObject

            if (delta != null) {
                // Reasoning delta (DeepSeek / OpenRouter / vLLM / custom compat reasoningField)
                val (reasoningDelta, reasoningField) = extractReasoningDeltaWithField(delta, model)
                if (!reasoningDelta.isNullOrEmpty()) {
                    if (activeBlockType != "thinking") {
                        closeActiveTextOrThinking()
                        blocks.add(ThinkingContent("", thinkingSignature = reasoningField))
                        activeBlockIndex = blocks.lastIndex
                        activeBlockType = "thinking"
                        activeTextAcc = StreamingTextAccumulator()
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ThinkingStart(activeBlockIndex, output))
                    }
                    val acc = activeTextAcc!!
                    acc.append(reasoningDelta)
                    val (snap, changed) = acc.previewSnapshot()
                    if (changed) {
                        val prev = blocks[activeBlockIndex] as ThinkingContent
                        blocks[activeBlockIndex] = prev.copy(
                            thinking = snap,
                            thinkingSignature = prev.thinkingSignature ?: reasoningField,
                        )
                        output = output.copy(content = blocks.toList())
                    }
                    stream.send(AssistantMessageEvent.ThinkingDelta(activeBlockIndex, reasoningDelta, output))
                }

                // Text content delta
                val textDelta = delta["content"]?.jsonPrimitive?.contentOrNull
                if (!textDelta.isNullOrEmpty()) {
                    if (activeBlockType != "text") {
                        closeActiveTextOrThinking()
                        blocks.add(TextContent(""))
                        activeBlockIndex = blocks.lastIndex
                        activeBlockType = "text"
                        activeTextAcc = StreamingTextAccumulator()
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.TextStart(activeBlockIndex, output))
                    }
                    val acc = activeTextAcc!!
                    acc.append(textDelta)
                    val (snap, changed) = acc.previewSnapshot()
                    if (changed) {
                        val prev = blocks[activeBlockIndex] as TextContent
                        blocks[activeBlockIndex] = prev.copy(text = snap)
                        output = output.copy(content = blocks.toList())
                    }
                    stream.send(AssistantMessageEvent.TextDelta(activeBlockIndex, textDelta, output))
                }

                // Tool calls delta
                val toolCallsDelta = delta["tool_calls"] as? JsonArray
                if (!toolCallsDelta.isNullOrEmpty()) {
                    closeActiveTextOrThinking()
                    for (tcElem in toolCallsDelta) {
                        val tcObj = tcElem as? JsonObject ?: continue
                        val tcId = (tcObj["id"] as? JsonPrimitive)?.contentOrNull
                        val explicitIndex = (tcObj["index"] as? JsonPrimitive)?.intOrNull
                        val tcIndex = when {
                            explicitIndex != null -> explicitIndex
                            !tcId.isNullOrEmpty() -> toolAccs.entries.firstOrNull { it.value.id == tcId }?.key
                                ?: generateSequence(0) { it + 1 }.first { it !in toolAccs }
                            else -> toolAccs.keys.lastOrNull() ?: 0
                        }
                        val fnObj = tcObj["function"] as? JsonObject
                        val fnName = (fnObj?.get("name") as? JsonPrimitive)?.contentOrNull
                        val fnArgsDelta = (fnObj?.get("arguments") as? JsonPrimitive)?.contentOrNull

                        val acc = toolAccs.getOrPut(tcIndex) {
                            val block = ToolCall(
                                id = tcId ?: "call_$tcIndex",
                                name = fnName ?: "",
                                arguments = JsonObject(emptyMap()),
                            )
                            blocks.add(block)
                            val ci = blocks.lastIndex
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ToolCallStart(ci, output))
                            ToolCallAcc(ci, block.id, block.name)
                        }
                        if (!tcId.isNullOrEmpty()) acc.id = tcId
                        if (!fnName.isNullOrEmpty()) acc.name = fnName
                        if (!fnArgsDelta.isNullOrEmpty()) {
                            val prev = blocks[acc.contentIndex] as ToolCall
                            val partialArgs = acc.argsAcc.append(fnArgsDelta)
                            if (partialArgs !== prev.arguments || prev.id != acc.id || prev.name != acc.name) {
                                blocks[acc.contentIndex] = ToolCall(
                                    id = acc.id,
                                    name = acc.name,
                                    arguments = partialArgs,
                                )
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, fnArgsDelta, output))
                        }
                    }
                }
            }

            choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { reason ->
                sawFinishReason = true
                output = output.copy(
                    rawStopReason = reason,
                    stopReason = mapOpenAiFinishReason(reason),
                )
            }
        }

        emitStartIfNeeded()
        closeActiveTextOrThinking()

        // Finalize all streamed tool calls with strict argument parsing
        for (acc in toolAccs.values) {
            val parsed = acc.argsAcc.finalize()
            val finalCall = ToolCall(
                id = acc.id,
                name = acc.name,
                arguments = parsed.arguments,
                argumentsError = parsed.argumentsError,
            )
            blocks[acc.contentIndex] = finalCall
            output = output.copy(content = blocks.toList())
            stream.send(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, finalCall, output))
        }

        val prematureEof = !sawFinishReason && output.stopReason == StopReason.PENDING
        val resolvedStopReason = when {
            prematureEof -> StopReason.ERROR
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = output.copy(
            content = blocks.toList(),
            stopReason = resolvedStopReason,
            errorMessage = when {
                prematureEof && output.errorMessage == null ->
                    "OpenAI stream ended prematurely before completion (missing finish_reason)"
                resolvedStopReason == StopReason.ERROR && output.errorMessage == null ->
                    "OpenAI stream terminated with finish_reason=${output.rawStopReason ?: "error"}"
                else -> output.errorMessage
            },
        )
        if (resolvedStopReason == StopReason.ERROR) {
            stream.send(AssistantMessageEvent.Error(resolvedStopReason, finalMsg))
        } else {
            stream.send(AssistantMessageEvent.Done(resolvedStopReason, finalMsg))
        }
        stream.end(finalMsg)
    }

    internal fun buildRequestPayload(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): JsonObject {
        val isOpenAiProvider = model.provider.equals(KnownProvider.OPENAI, ignoreCase = true)
        val useDeveloperRole = model.compat?.supportsDeveloperRole ?: (isOpenAiProvider && model.reasoning)
        val maxTokensField = model.compat?.maxTokensField
            ?: if (isOpenAiProvider) "max_completion_tokens" else "max_tokens"
        val transformed = transformMessages(context.messages, model) { id, _, _ ->
            normalizeSafeToolCallId(id)
        }
        val messages = convertMessages(transformed, useDeveloperRole, model)
        val tools = getCurrentTools(context.messages)

        return buildJsonObject {
            put("model", model.id)
            put("messages", JsonArray(messages))
            put("stream", true)
            if (model.compat?.supportsStreamUsage != false) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
            val maxTok = options.maxTokens ?: model.maxTokens.takeIf { it > 0 }
            if (maxTok != null) {
                put(maxTokensField, maxTok)
            }
            options.temperature?.let { put("temperature", it) }

            if (tools.isNotEmpty()) {
                put("tools", JsonArray(tools.map(::convertTool)))
                if (resolveZaiToolStream(model)) {
                    put("tool_stream", true)
                }
                when (options.toolChoice) {
                    ToolChoice.AUTO -> put("tool_choice", "auto")
                    ToolChoice.NONE -> put("tool_choice", "none")
                    null -> Unit
                }
            }

            val reasoning = options.reasoning
            val thinkingFormat = resolveCompletionsThinkingFormat(model)
            val supportsReasoningEffort = resolveCompletionsSupportsReasoningEffort(model)
            if (thinkingFormat == "zai" && model.reasoning) {
                if (reasoning != null && reasoning != ThinkingLevel.OFF) {
                    put(
                        "thinking",
                        buildJsonObject {
                            put("type", "enabled")
                            put("clear_thinking", false)
                        },
                    )
                    if (supportsReasoningEffort) {
                        val effort = resolveCompletionsReasoningEffort(model, reasoning)
                        if (effort != null) put("reasoning_effort", effort)
                    }
                } else {
                    put(
                        "thinking",
                        buildJsonObject {
                            put("type", "disabled")
                        },
                    )
                }
            } else if (thinkingFormat == "deepseek" && model.reasoning) {
                if (reasoning != null && reasoning != ThinkingLevel.OFF) {
                    put("thinking", buildJsonObject { put("type", "enabled") })
                    if (supportsReasoningEffort) {
                        val effort = resolveCompletionsReasoningEffort(model, reasoning)
                        if (effort != null) put("reasoning_effort", effort)
                    }
                } else if (allowsCompletionsThinkingOff(model)) {
                    put("thinking", buildJsonObject { put("type", "disabled") })
                }
            } else if (model.reasoning && reasoning != null && supportsReasoningEffort) {
                val effort = resolveCompletionsReasoningEffort(model, reasoning)
                if (effort != null) put("reasoning_effort", effort)
            }

            options.samplingParams?.forEach { (k, v) -> put(k, v) }
        }
    }

    private fun convertTool(tool: Tool): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", tool.parameters)
        })
    }

    private fun convertMessages(messages: List<Message>, useDeveloperRole: Boolean, model: Model): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var seenSystem = false
        var i = 0
        while (i < messages.size) {
            when (val msg = messages[i]) {
                is SystemMessage -> {
                    val text = if (!seenSystem) getSystemMessageText(msg) else renderSystemMessageUpdate(msg)
                    seenSystem = true
                    if (text.isNotEmpty()) {
                        out += buildJsonObject {
                            put("role", if (useDeveloperRole) "developer" else "system")
                            put("content", sanitizeSurrogates(text))
                        }
                    }
                    i++
                }
                is UserMessage -> {
                    val hasImages = msg.content.any { it is ImageContent }
                    if (!hasImages) {
                        out += buildJsonObject {
                            put("role", "user")
                            put("content", sanitizeSurrogates(contentText(msg.content)))
                        }
                    } else {
                        out += buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                for (block in msg.content) {
                                    when (block) {
                                        is TextContent -> add(buildJsonObject {
                                            put("type", "text")
                                            put("text", sanitizeSurrogates(block.text))
                                        })
                                        is ImageContent -> add(buildJsonObject {
                                            put("type", "image_url")
                                            put("image_url", buildJsonObject {
                                                put("url", "data:${block.mimeType};base64,${block.data}")
                                            })
                                        })
                                        else -> Unit
                                    }
                                }
                            })
                        }
                    }
                    i++
                }
                is AssistantMessage -> {
                    val text = msg.textContent()
                    val toolCalls = msg.toolCalls()
                    val thinkingBlocks = msg.content.filterIsInstance<ThinkingContent>().filter { it.thinking.isNotEmpty() }
                    val compatReasoningField = model.compat?.reasoningField?.takeIf { it.isNotBlank() }
                    val requiresReasoningField = model.compat?.requiresReasoningContentOnAssistantMessages == true
                    val replayReasoningField = compatReasoningField
                        ?: thinkingBlocks.firstNotNullOfOrNull { it.thinkingSignature?.takeIf { s -> s in DEFAULT_REASONING_KEYS } }
                        ?: if (requiresReasoningField) "reasoning_content" else null
                    out += buildJsonObject {
                        put("role", "assistant")
                        if (text.isNotEmpty() || toolCalls.isEmpty()) {
                            put("content", sanitizeSurrogates(text))
                        }
                        if (thinkingBlocks.isNotEmpty() && replayReasoningField != null) {
                            val combinedThinking = thinkingBlocks.joinToString("\n\n") { sanitizeSurrogates(it.thinking) }
                            put(replayReasoningField, combinedThinking)
                        } else if (requiresReasoningField && replayReasoningField != null) {
                            put(replayReasoningField, "")
                        }
                        if (toolCalls.isNotEmpty()) {
                            put("tool_calls", buildJsonArray {
                                for (tc in toolCalls) {
                                    add(buildJsonObject {
                                        put("id", tc.id)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", tc.name)
                                            put("arguments", PikAiJson.encodeToString(tc.arguments))
                                        })
                                    })
                                }
                            })
                        }
                    }
                    i++
                }
                is ToolResultMessage -> {
                    // Emit all contiguous tool messages first so parallel tool_calls remain valid,
                    // then append a single follow-up user message carrying any collected images.
                    val pendingImages = mutableListOf<ImageContent>()
                    val imageToolNames = LinkedHashSet<String>()
                    while (i < messages.size && messages[i] is ToolResultMessage) {
                        val tr = messages[i] as ToolResultMessage
                        val trImages = tr.content.filterIsInstance<ImageContent>()
                        val text = contentText(tr.content).ifEmpty {
                            if (trImages.isNotEmpty()) "(see attached image)" else "(no output)"
                        }
                        out += buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", tr.toolCallId)
                            put("content", sanitizeSurrogates(text))
                        }
                        if (trImages.isNotEmpty()) {
                            pendingImages += trImages
                            imageToolNames += tr.toolName
                        }
                        i++
                    }
                    if (pendingImages.isNotEmpty()) {
                        val label = if (imageToolNames.size == 1) {
                            "Attached image(s) from tool result (${imageToolNames.first()}):"
                        } else {
                            "Attached image(s) from tool results (${imageToolNames.joinToString(", ")}):"
                        }
                        out += buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", label)
                                })
                                for (img in pendingImages) {
                                    add(buildJsonObject {
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", "data:${img.mimeType};base64,${img.data}")
                                        })
                                    })
                                }
                            })
                        }
                    }
                }
            }
        }
        return out
    }

    private fun extractReasoningDeltaWithField(delta: JsonObject, model: Model): Pair<String?, String?> {
        val customField = model.compat?.reasoningField?.takeIf { it.isNotBlank() }
        if (customField != null) {
            val customVal = delta[customField]?.jsonPrimitive?.contentOrNull
            if (!customVal.isNullOrEmpty()) return customVal to customField
        }
        for (key in DEFAULT_REASONING_KEYS) {
            val value = delta[key]?.jsonPrimitive?.contentOrNull
            if (!value.isNullOrEmpty()) return value to key
        }
        return null to null
    }

    private fun extractReasoningDelta(delta: JsonObject, model: Model): String? =
        extractReasoningDeltaWithField(delta, model).first

    private fun mapOpenAiFinishReason(reason: String): StopReason = when (reason) {
        "stop" -> StopReason.STOP
        "length" -> StopReason.LENGTH
        "tool_calls", "function_call" -> StopReason.TOOL_USE
        "content_filter" -> StopReason.ERROR
        else -> StopReason.STOP
    }

    private companion object {
        val DEFAULT_REASONING_KEYS = listOf("reasoning_content", "reasoning", "reasoning_text")
    }
}

internal fun isZaiCompletionsModel(model: Model): Boolean {
    val provider = model.provider.lowercase()
    val baseUrl = model.baseUrl.lowercase()
    return provider == KnownProvider.ZAI ||
        provider == KnownProvider.ZAI_CODING_CN ||
        "api.z.ai" in baseUrl ||
        "open.bigmodel.cn" in baseUrl
}

internal fun resolveCompletionsThinkingFormat(model: Model): String? =
    model.compat?.thinkingFormat?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ?: if (isZaiCompletionsModel(model)) "zai" else null

internal fun resolveCompletionsSupportsReasoningEffort(model: Model): Boolean =
    model.compat?.supportsReasoningEffort ?: model.provider.equals(KnownProvider.OPENAI, ignoreCase = true)

internal fun resolveZaiToolStream(model: Model): Boolean =
    model.compat?.zaiToolStream ?: false

internal fun allowsCompletionsThinkingOff(model: Model): Boolean {
    val explicitMap = model.thinkingLevelMap ?: return true
    return ThinkingLevel.OFF !in explicitMap || explicitMap[ThinkingLevel.OFF] != null
}

internal fun resolveCompletionsReasoningEffort(model: Model, level: ThinkingLevel): String? {
    if (level == ThinkingLevel.OFF) {
        return model.thinkingLevelMap?.get(ThinkingLevel.OFF)?.takeIf { it.isNotBlank() }
    }
    val clamped = clampThinkingLevel(model, level)
    val explicitMap = model.thinkingLevelMap
    if (explicitMap != null && clamped in explicitMap) {
        return explicitMap[clamped]?.takeIf { it.isNotBlank() }
    }
    return when (clamped) {
        ThinkingLevel.OFF -> null
        ThinkingLevel.MINIMAL -> "minimal"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhigh"
        ThinkingLevel.MAX -> "max"
    }
}
