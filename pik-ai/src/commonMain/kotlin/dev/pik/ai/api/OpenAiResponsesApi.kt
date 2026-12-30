package dev.pik.ai.api

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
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
import dev.pik.ai.util.collapseSystemMessages
import dev.pik.ai.util.contentText
import dev.pik.ai.util.getCurrentSystemPrompt
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.withoutInitialSystemMessage
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * OpenAI Responses API streaming adapter (`openai-responses`).
 */
public class OpenAiResponsesApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_RESPONSES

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
        if (apiKey == null && headers.keys.none { it.equals("authorization", ignoreCase = true) }) {
            throw IllegalStateException("No API key for provider: ${model.provider}")
        }

        val normalized = collapseSystemMessages(context)
        val payload = buildRequestPayload(model, normalized, options)
        val url = "${model.baseUrl.trimEnd('/')}/responses"
        consumeOpenAiResponsesSse(
            httpClient = httpClient,
            url = url,
            payload = payload,
            headers = headers,
            model = model,
            options = options,
            stream = stream,
            initial = initial,
        )
    }

    internal fun buildRequestPayload(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): JsonObject = buildOpenAiResponsesPayload(model, context, options, codexMode = false)
}

internal suspend fun consumeOpenAiResponsesSse(
    httpClient: HttpClient,
    url: String,
    payload: JsonObject,
    headers: Map<String, String>,
    model: Model,
    options: SimpleStreamOptions,
    stream: AssistantMessageEventStream,
    initial: AssistantMessage,
) {
    val blocks = mutableListOf<ContentBlock>()
    var output = initial
    var started = false

    data class ToolItemAcc(
        val contentIndex: Int,
        val callId: String,
        val name: String,
        val argsAcc: StreamingToolJsonAccumulator = StreamingToolJsonAccumulator(),
        var finalized: Boolean = false,
    )
    val toolItemsById = LinkedHashMap<String, ToolItemAcc>()
    var activeTextIdx = -1
    var activeTextAcc: StreamingTextAccumulator? = null
    var currentMessageEmitted = false
    var activeThinkingIdx = -1
    var activeThinkingAcc: StreamingTextAccumulator? = null
    var activeReasoningItemOpen = false
    var activeThinkingPartsDone = 0
    var activeThinkingPartHasDeltas = false
    var sawTerminalResponse = false

    suspend fun emitStartIfNeeded() {
        if (!started) {
            started = true
            stream.send(AssistantMessageEvent.Start(output))
        }
    }

    executeSsePost(httpClient, url, payload, headers, model, options) { sse ->
        val data = sse.data.trim()
        if (data.isEmpty() || data == "[DONE]") return@executeSsePost
        val obj = try {
            PikAiJson.parseToJsonElement(data).jsonObject
        } catch (_: Exception) {
            return@executeSsePost
        }
        val eventType = obj["type"]?.jsonPrimitive?.contentOrNull ?: sse.event ?: return@executeSsePost

        when (eventType) {
            "response.created" -> {
                val resp = obj["response"] as? JsonObject
                output = output.copy(
                    responseId = resp?.get("id")?.jsonPrimitive?.contentOrNull ?: output.responseId,
                    responseModel = resp?.get("model")?.jsonPrimitive?.contentOrNull ?: output.responseModel,
                )
                emitStartIfNeeded()
            }
            "response.output_item.added" -> {
                emitStartIfNeeded()
                val item = obj["item"] as? JsonObject ?: return@executeSsePost
                when (item["type"]?.jsonPrimitive?.contentOrNull) {
                    "message" -> {
                        blocks.add(TextContent(""))
                        activeTextIdx = blocks.lastIndex
                        activeTextAcc = StreamingTextAccumulator()
                        currentMessageEmitted = true
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.TextStart(activeTextIdx, output))
                    }
                    "reasoning" -> {
                        blocks.add(ThinkingContent(""))
                        activeThinkingIdx = blocks.lastIndex
                        activeThinkingAcc = StreamingTextAccumulator()
                        activeReasoningItemOpen = true
                        activeThinkingPartsDone = 0
                        activeThinkingPartHasDeltas = false
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                    }
                    "function_call" -> {
                        val itemId = (item["id"] as? JsonPrimitive)?.contentOrNull ?: "fc_${blocks.size}"
                        val callId = (item["call_id"] as? JsonPrimitive)?.contentOrNull ?: itemId
                        val name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: ""
                        blocks.add(ToolCall(id = callId, name = name, arguments = JsonObject(emptyMap())))
                        val idx = blocks.lastIndex
                        val acc = ToolItemAcc(idx, callId, name)
                        val initialArgs = (item["arguments"] as? JsonPrimitive)?.contentOrNull
                        if (!initialArgs.isNullOrEmpty()) {
                            acc.argsAcc.append(initialArgs)
                        }
                        toolItemsById[itemId] = acc
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                    }
                }
            }
            "response.output_text.delta", "response.refusal.delta" -> {
                emitStartIfNeeded()
                val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull ?: return@executeSsePost
                if (activeTextIdx < 0) {
                    blocks.add(TextContent(""))
                    activeTextIdx = blocks.lastIndex
                    activeTextAcc = StreamingTextAccumulator()
                    currentMessageEmitted = true
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextStart(activeTextIdx, output))
                }
                val acc = activeTextAcc ?: StreamingTextAccumulator((blocks[activeTextIdx] as TextContent).text).also { activeTextAcc = it }
                acc.append(delta)
                val (snap, changed) = acc.previewSnapshot()
                if (changed) {
                    val prev = blocks[activeTextIdx] as TextContent
                    blocks[activeTextIdx] = prev.copy(text = snap)
                    output = output.copy(content = blocks.toList())
                }
                stream.send(AssistantMessageEvent.TextDelta(activeTextIdx, delta, output))
            }
            "response.output_text.done", "response.refusal.done" -> {
                if (activeTextIdx in blocks.indices) {
                    val full = (obj["text"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["refusal"] as? JsonPrimitive)?.contentOrNull
                        ?: activeTextAcc?.fullText()
                        ?: (blocks[activeTextIdx] as TextContent).text
                    blocks[activeTextIdx] = TextContent(full)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
                    activeTextIdx = -1
                    activeTextAcc = null
                } else {
                    val full = (obj["text"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["refusal"] as? JsonPrimitive)?.contentOrNull
                    if (!full.isNullOrEmpty()) {
                        emitStartIfNeeded()
                        blocks.add(TextContent(full))
                        val idx = blocks.lastIndex
                        currentMessageEmitted = true
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.TextStart(idx, output))
                        stream.send(AssistantMessageEvent.TextDelta(idx, full, output))
                        stream.send(AssistantMessageEvent.TextEnd(idx, full, output))
                    }
                }
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                emitStartIfNeeded()
                val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull ?: return@executeSsePost
                if (activeThinkingIdx < 0) {
                    blocks.add(ThinkingContent(""))
                    activeThinkingIdx = blocks.lastIndex
                    activeThinkingAcc = StreamingTextAccumulator()
                    activeThinkingPartsDone = 0
                    activeThinkingPartHasDeltas = false
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                }
                val acc = activeThinkingAcc
                    ?: StreamingTextAccumulator((blocks[activeThinkingIdx] as ThinkingContent).thinking).also { activeThinkingAcc = it }
                val effectiveDelta = if (activeThinkingPartsDone > 0 && acc.length > 0) {
                    activeThinkingPartsDone = 0
                    "\n\n$delta"
                } else {
                    delta
                }
                acc.append(effectiveDelta)
                activeThinkingPartHasDeltas = true
                val (snap, changed) = acc.previewSnapshot()
                if (changed) {
                    val prev = blocks[activeThinkingIdx] as ThinkingContent
                    blocks[activeThinkingIdx] = prev.copy(thinking = snap)
                    output = output.copy(content = blocks.toList())
                }
                stream.send(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, effectiveDelta, output))
            }
            "response.reasoning_summary_text.done", "response.reasoning_text.done" -> {
                if (activeThinkingIdx in blocks.indices) {
                    val prev = blocks[activeThinkingIdx] as ThinkingContent
                    val partText = (obj["text"] as? JsonPrimitive)?.contentOrNull
                    if (activeReasoningItemOpen) {
                        // Keep the reasoning block open across multi-part summaries until response.output_item.done.
                        val acc = activeThinkingAcc
                            ?: StreamingTextAccumulator(prev.thinking).also { activeThinkingAcc = it }
                        var emittedDelta: String? = null
                        if (!activeThinkingPartHasDeltas && !partText.isNullOrEmpty()) {
                            val chunk = if (activeThinkingPartsDone > 0 && acc.length > 0) {
                                activeThinkingPartsDone = 0
                                "\n\n$partText"
                            } else {
                                partText
                            }
                            acc.append(chunk)
                            emittedDelta = chunk
                        }
                        val full = acc.fullText()
                        blocks[activeThinkingIdx] = prev.copy(thinking = full)
                        output = output.copy(content = blocks.toList())
                        if (emittedDelta != null) {
                            stream.send(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, emittedDelta, output))
                        }
                        activeThinkingPartsDone++
                        activeThinkingPartHasDeltas = false
                    } else {
                        val full = partText ?: activeThinkingAcc?.fullText() ?: prev.thinking
                        blocks[activeThinkingIdx] = prev.copy(thinking = full)
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                        activeThinkingIdx = -1
                        activeThinkingAcc = null
                        activeThinkingPartHasDeltas = false
                    }
                }
            }
            "response.reasoning_summary_part.done" -> {
                if (activeReasoningItemOpen && activeThinkingIdx in blocks.indices && activeThinkingPartHasDeltas) {
                    activeThinkingPartsDone++
                    activeThinkingPartHasDeltas = false
                }
            }
            "response.output_item.done" -> {
                val item = obj["item"] as? JsonObject ?: return@executeSsePost
                when ((item["type"] as? JsonPrimitive)?.contentOrNull) {
                    "reasoning" -> {
                        val serializedItem = PikAiJson.encodeToString(JsonObject.serializer(), item)
                        val targetIdx = if (activeThinkingIdx in blocks.indices) {
                            activeThinkingIdx
                        } else {
                            blocks.indexOfLast { it is ThinkingContent && it.thinkingSignature == null }
                        }
                        if (targetIdx in blocks.indices) {
                            val prev = blocks[targetIdx] as ThinkingContent
                            val full = if (targetIdx == activeThinkingIdx) {
                                activeThinkingAcc?.fullText() ?: prev.thinking
                            } else {
                                prev.thinking
                            }
                            blocks[targetIdx] = prev.copy(thinking = full, thinkingSignature = serializedItem)
                            output = output.copy(content = blocks.toList())
                            if (targetIdx == activeThinkingIdx) {
                                stream.send(AssistantMessageEvent.ThinkingEnd(targetIdx, full, output))
                                activeThinkingIdx = -1
                                activeThinkingAcc = null
                            }
                        } else {
                            emitStartIfNeeded()
                            val summaryText = (item["summary"] as? JsonArray)?.mapNotNull { elem ->
                                (elem as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                            }?.joinToString("\n\n").orEmpty()
                            blocks.add(ThinkingContent(thinking = summaryText, thinkingSignature = serializedItem))
                            val idx = blocks.lastIndex
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ThinkingStart(idx, output))
                            if (summaryText.isNotEmpty()) {
                                stream.send(AssistantMessageEvent.ThinkingDelta(idx, summaryText, output))
                            }
                            stream.send(AssistantMessageEvent.ThinkingEnd(idx, summaryText, output))
                        }
                        activeReasoningItemOpen = false
                        activeThinkingPartsDone = 0
                        activeThinkingPartHasDeltas = false
                    }
                    "function_call" -> {
                        val itemId = (item["id"] as? JsonPrimitive)?.contentOrNull
                        val callId = (item["call_id"] as? JsonPrimitive)?.contentOrNull ?: itemId ?: "fc_${blocks.size}"
                        val name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: ""
                        val rawArgs = (item["arguments"] as? JsonPrimitive)?.contentOrNull
                        val acc = (itemId?.let { toolItemsById[it] })
                            ?: toolItemsById.values.firstOrNull { it.callId == callId }
                            ?: run {
                                emitStartIfNeeded()
                                blocks.add(ToolCall(id = callId, name = name, arguments = JsonObject(emptyMap())))
                                val idx = blocks.lastIndex
                                output = output.copy(content = blocks.toList())
                                stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                                ToolItemAcc(idx, callId, name).also { toolItemsById[itemId ?: callId] = it }
                            }
                        if (!acc.finalized) {
                            val parsed = acc.argsAcc.finalize(rawArgs)
                            val tc = ToolCall(
                                id = acc.callId,
                                name = acc.name.ifEmpty { name },
                                arguments = parsed.arguments,
                                argumentsError = parsed.argumentsError,
                            )
                            acc.finalized = true
                            blocks[acc.contentIndex] = tc
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, output))
                        }
                    }
                    "message" -> {
                        val doneContent = item["content"] as? JsonArray
                        val itemText = doneContent?.mapNotNull { part ->
                            val po = part as? JsonObject ?: return@mapNotNull null
                            (po["text"] as? JsonPrimitive)?.contentOrNull
                                ?: (po["refusal"] as? JsonPrimitive)?.contentOrNull
                        }?.joinToString("")?.takeIf { it.isNotEmpty() }
                        if (activeTextIdx in blocks.indices) {
                            val full = itemText ?: activeTextAcc?.fullText() ?: (blocks[activeTextIdx] as TextContent).text
                            blocks[activeTextIdx] = TextContent(full)
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
                            activeTextIdx = -1
                            activeTextAcc = null
                        } else if (!currentMessageEmitted && itemText != null) {
                            emitStartIfNeeded()
                            blocks.add(TextContent(itemText))
                            val idx = blocks.lastIndex
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.TextStart(idx, output))
                            stream.send(AssistantMessageEvent.TextDelta(idx, itemText, output))
                            stream.send(AssistantMessageEvent.TextEnd(idx, itemText, output))
                        }
                        currentMessageEmitted = false
                    }
                }
            }
            "response.function_call_arguments.delta" -> {
                val itemId = obj["item_id"]?.jsonPrimitive?.contentOrNull ?: return@executeSsePost
                val delta = obj["delta"]?.jsonPrimitive?.contentOrNull ?: return@executeSsePost
                val acc = toolItemsById[itemId] ?: return@executeSsePost
                val prev = blocks[acc.contentIndex] as ToolCall
                val previewArgs = acc.argsAcc.append(delta)
                if (previewArgs !== prev.arguments) {
                    blocks[acc.contentIndex] = prev.copy(arguments = previewArgs)
                    output = output.copy(content = blocks.toList())
                }
                stream.send(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, delta, output))
            }
            "response.function_call_arguments.done" -> {
                val itemId = obj["item_id"]?.jsonPrimitive?.contentOrNull ?: return@executeSsePost
                val acc = toolItemsById[itemId] ?: return@executeSsePost
                if (acc.finalized) return@executeSsePost
                val parsed = acc.argsAcc.finalize(obj["arguments"]?.jsonPrimitive?.contentOrNull)
                val tc = ToolCall(
                    id = acc.callId,
                    name = acc.name,
                    arguments = parsed.arguments,
                    argumentsError = parsed.argumentsError,
                )
                acc.finalized = true
                blocks[acc.contentIndex] = tc
                output = output.copy(content = blocks.toList())
                stream.send(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, output))
            }
            "response.completed", "response.incomplete", "response.done" -> {
                sawTerminalResponse = true
                val resp = obj["response"] as? JsonObject
                if (resp != null) {
                    output = output.copy(
                        responseId = (resp["id"] as? JsonPrimitive)?.contentOrNull ?: output.responseId,
                        responseModel = (resp["model"] as? JsonPrimitive)?.contentOrNull ?: output.responseModel,
                    )
                }
                val status = (resp?.get("status") as? JsonPrimitive)?.contentOrNull
                val incompleteReason = (resp?.get("incomplete_details") as? JsonObject)
                    ?.get("reason")?.let { it as? JsonPrimitive }?.contentOrNull
                (resp?.get("usage") as? JsonObject)?.let { u ->
                    val inputTok = u["input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                    val outputTok = u["output_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                    val cached = (u["input_tokens_details"] as? JsonObject)
                        ?.get("cached_tokens")?.jsonPrimitive?.longOrNull ?: 0L
                    val reasoning = (u["output_tokens_details"] as? JsonObject)
                        ?.get("reasoning_tokens")?.jsonPrimitive?.longOrNull
                    val total = u["total_tokens"]?.jsonPrimitive?.longOrNull ?: (inputTok + outputTok)
                    val usage = Usage(
                        input = (inputTok - cached).coerceAtLeast(0L),
                        output = outputTok,
                        cacheRead = cached,
                        cacheWrite = 0L,
                        reasoning = reasoning,
                        totalTokens = total,
                    )
                    output = output.copy(usage = usage.copy(cost = calculateCost(model, usage)))
                }
                val reason = when {
                    status == "failed" -> StopReason.ERROR
                    status == "cancelled" -> StopReason.ABORTED
                    eventType == "response.incomplete" || status == "incomplete" -> {
                        if (incompleteReason == null || incompleteReason == "max_output_tokens") {
                            StopReason.LENGTH
                        } else {
                            StopReason.ERROR
                        }
                    }
                    blocks.any { it is ToolCall } -> StopReason.TOOL_USE
                    else -> StopReason.STOP
                }
                val errMsg = if (reason == StopReason.ERROR) {
                    (resp?.get("error") as? JsonObject)?.get("message")?.let { it as? JsonPrimitive }?.contentOrNull
                        ?: incompleteReason?.let { "OpenAI Responses incomplete: $it" }
                        ?: "OpenAI Responses failed"
                } else {
                    output.errorMessage
                }
                output = output.copy(
                    rawStopReason = incompleteReason ?: status,
                    stopReason = reason,
                    errorMessage = errMsg,
                )
            }
            "response.failed", "error" -> {
                val errMsg = ((obj["response"] as? JsonObject)?.get("error") as? JsonObject)
                    ?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: "OpenAI Responses error"
                throw IllegalStateException(errMsg)
            }
        }
    }

    emitStartIfNeeded()
    if (activeTextIdx in blocks.indices && activeTextAcc != null) {
        val full = activeTextAcc!!.fullText()
        blocks[activeTextIdx] = TextContent(full)
        output = output.copy(content = blocks.toList())
        stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
    }
    if (activeThinkingIdx in blocks.indices && activeThinkingAcc != null) {
        val prev = blocks[activeThinkingIdx] as ThinkingContent
        val full = activeThinkingAcc!!.fullText()
        blocks[activeThinkingIdx] = prev.copy(thinking = full)
        output = output.copy(content = blocks.toList())
        stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
    }
    for (acc in toolItemsById.values) {
        if (!acc.finalized) {
            val parsed = acc.argsAcc.finalize()
            val tc = ToolCall(
                id = acc.callId,
                name = acc.name,
                arguments = parsed.arguments,
                argumentsError = parsed.argumentsError,
            )
            blocks[acc.contentIndex] = tc
            output = output.copy(content = blocks.toList())
            stream.send(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, output))
        }
    }
    val prematureEof = !sawTerminalResponse
    val finalReason = when {
        prematureEof -> StopReason.ERROR
        output.stopReason != StopReason.PENDING -> output.stopReason
        blocks.any { it is ToolCall } -> StopReason.TOOL_USE
        else -> StopReason.STOP
    }
    val errMsg = if (prematureEof && output.errorMessage == null) {
        "OpenAI Responses stream ended prematurely before response.completed"
    } else {
        output.errorMessage
    }
    val finalMsg = output.copy(content = blocks.toList(), stopReason = finalReason, errorMessage = errMsg)
    if (finalReason == StopReason.ERROR || finalReason == StopReason.ABORTED) {
        stream.send(AssistantMessageEvent.Error(finalReason, finalMsg))
    } else {
        stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
    }
    stream.end(finalMsg)
}

internal fun buildOpenAiResponsesPayload(
    model: Model,
    context: TranscriptContext,
    options: SimpleStreamOptions,
    codexMode: Boolean,
): JsonObject {
    val systemPrompt = getCurrentSystemPrompt(context.messages)
    val tools = getCurrentTools(context.messages)
    val transformed = transformMessages(withoutInitialSystemMessage(context.messages), model) { id, _, _ ->
        normalizeSafeToolCallId(id)
    }
    val inputItems = convertResponsesInputItems(transformed)

    val apiKey = resolveApiKey(model, options)
    val isChatGptSignIn = model.provider == dev.pik.ai.model.KnownProvider.OPENAI &&
        model.baseUrl.trimEnd('/') == "https://api.openai.com/v1" &&
        !apiKey.isNullOrBlank() &&
        !apiKey.startsWith("sk-")

    return buildJsonObject {
        put("model", model.id)
        put("stream", true)
        put("store", false)
        val reasoningActive = model.reasoning && options.reasoning != null && options.reasoning != ThinkingLevel.OFF
        if (codexMode) {
            put("parallel_tool_calls", true)
        }
        if (codexMode || reasoningActive) {
            put("include", buildJsonArray { add(JsonPrimitive("reasoning.encrypted_content")) })
        }
        if (systemPrompt.isNotEmpty()) {
            put("instructions", sanitizeSurrogates(systemPrompt))
        } else if (codexMode) {
            put("instructions", "You are a helpful coding assistant.")
        }
        put("input", JsonArray(inputItems))
        if (!codexMode && !isChatGptSignIn) {
            (options.maxTokens ?: model.maxTokens.takeIf { it > 0 })?.let { put("max_output_tokens", it.coerceAtLeast(16)) }
            options.temperature?.let { put("temperature", it) }
        }
        if (tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                for (t in tools) {
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", t.parameters)
                    })
                }
            })
            when (options.toolChoice) {
                ToolChoice.AUTO -> put("tool_choice", "auto")
                ToolChoice.NONE -> put("tool_choice", "none")
                null -> if (codexMode) put("tool_choice", "auto")
            }
        }
        val reasoning = options.reasoning
        if (model.reasoning && reasoning != null) {
            val effort = resolveResponsesReasoningEffort(model, reasoning, codexMode)
            if (effort != null) {
                put("reasoning", buildJsonObject {
                    put("effort", effort)
                    put("summary", "auto")
                })
            }
        }
        options.samplingParams?.forEach { (k, v) -> put(k, v) }
    }
}

internal fun resolveResponsesReasoningEffort(
    model: Model,
    level: ThinkingLevel,
    codexMode: Boolean,
): String? {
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
        ThinkingLevel.MINIMAL -> if (codexMode) "low" else "minimal"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhigh"
        ThinkingLevel.MAX -> "max"
    }
}

private fun convertResponsesInputItems(messages: List<Message>): List<JsonObject> {
    val items = mutableListOf<JsonObject>()
    for (msg in messages) {
        when (msg) {
            is UserMessage -> {
                items += buildJsonObject {
                    put("type", "message")
                    put("role", "user")
                    put("content", buildJsonArray {
                        for (block in msg.content) {
                            when (block) {
                                is TextContent -> add(buildJsonObject {
                                    put("type", "input_text")
                                    put("text", sanitizeSurrogates(block.text))
                                })
                                is ImageContent -> add(buildJsonObject {
                                    put("type", "input_image")
                                    put("image_url", "data:${block.mimeType};base64,${block.data}")
                                })
                                else -> Unit
                            }
                        }
                    })
                }
            }
            is AssistantMessage -> {
                // Preserve original block ordering when replaying reasoning, text, and function_call items.
                // With store=false, only replay reasoning items that carry encrypted_content.
                val textBuf = StringBuilder()
                fun flushText() {
                    if (textBuf.isNotEmpty()) {
                        items += buildJsonObject {
                            put("type", "message")
                            put("role", "assistant")
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "output_text")
                                    put("text", sanitizeSurrogates(textBuf.toString()))
                                })
                            })
                        }
                        textBuf.setLength(0)
                    }
                }
                for (block in msg.content) {
                    when (block) {
                        is ThinkingContent -> {
                            if (!block.thinkingSignature.isNullOrBlank()) {
                                val parsed = runCatching {
                                    PikAiJson.parseToJsonElement(block.thinkingSignature) as? JsonObject
                                }.getOrNull()
                                val hasEncrypted = (parsed?.get("encrypted_content") as? JsonPrimitive)
                                    ?.contentOrNull?.isNotBlank() == true
                                if (parsed != null &&
                                    (parsed["type"] as? JsonPrimitive)?.contentOrNull == "reasoning" &&
                                    hasEncrypted
                                ) {
                                    flushText()
                                    items += parsed
                                }
                            }
                        }
                        is TextContent -> {
                            if (block.text.isNotEmpty()) {
                                textBuf.append(block.text)
                            }
                        }
                        is ToolCall -> {
                            flushText()
                            items += buildJsonObject {
                                put("type", "function_call")
                                put("call_id", block.id)
                                put("name", block.name)
                                put("arguments", PikAiJson.encodeToString(block.arguments))
                            }
                        }
                        else -> Unit
                    }
                }
                flushText()
            }
            is ToolResultMessage -> {
                val images = msg.content.filterIsInstance<ImageContent>()
                val text = sanitizeSurrogates(
                    contentText(msg.content).ifEmpty {
                        if (images.isNotEmpty()) "(see attached image)" else "(no output)"
                    },
                )
                items += buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", msg.toolCallId)
                    if (images.isEmpty()) {
                        put("output", text)
                    } else {
                        put("output", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "input_text")
                                put("text", text)
                            })
                            for (img in images) {
                                add(buildJsonObject {
                                    put("type", "input_image")
                                    put("detail", "auto")
                                    put("image_url", "data:${img.mimeType};base64,${img.data}")
                                })
                            }
                        })
                    }
                }
            }
            else -> Unit
        }
    }
    return items
}
