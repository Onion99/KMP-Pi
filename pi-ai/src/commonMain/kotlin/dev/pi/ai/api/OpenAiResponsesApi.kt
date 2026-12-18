package dev.pi.ai.api

import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.ContentBlock
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.Message
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.SimpleStreamOptions
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.ToolChoice
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.TranscriptContext
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.model.calculateCost
import dev.pi.ai.model.clampThinkingLevel
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.stream.AssistantMessageEventStream
import dev.pi.ai.util.StreamingTextAccumulator
import dev.pi.ai.util.StreamingToolJsonAccumulator
import dev.pi.ai.util.collapseSystemMessages
import dev.pi.ai.util.contentText
import dev.pi.ai.util.getCurrentSystemPrompt
import dev.pi.ai.util.getCurrentTools
import dev.pi.ai.util.normalizeSafeToolCallId
import dev.pi.ai.util.sanitizeSurrogates
import dev.pi.ai.util.transformMessages
import dev.pi.ai.util.withoutInitialSystemMessage
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
    var activeThinkingIdx = -1
    var activeThinkingAcc: StreamingTextAccumulator? = null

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
            PiAiJson.parseToJsonElement(data).jsonObject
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
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.TextStart(activeTextIdx, output))
                    }
                    "reasoning" -> {
                        blocks.add(ThinkingContent(""))
                        activeThinkingIdx = blocks.lastIndex
                        activeThinkingAcc = StreamingTextAccumulator()
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                    }
                    "function_call" -> {
                        val itemId = item["id"]?.jsonPrimitive?.contentOrNull ?: "fc_${blocks.size}"
                        val callId = item["call_id"]?.jsonPrimitive?.contentOrNull ?: itemId
                        val name = item["name"]?.jsonPrimitive?.contentOrNull ?: ""
                        blocks.add(ToolCall(id = callId, name = name, arguments = JsonObject(emptyMap())))
                        val idx = blocks.lastIndex
                        toolItemsById[itemId] = ToolItemAcc(idx, callId, name)
                        output = output.copy(content = blocks.toList())
                        stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                    }
                }
            }
            "response.output_text.delta" -> {
                emitStartIfNeeded()
                val delta = obj["delta"]?.jsonPrimitive?.contentOrNull ?: return@executeSsePost
                if (activeTextIdx < 0) {
                    blocks.add(TextContent(""))
                    activeTextIdx = blocks.lastIndex
                    activeTextAcc = StreamingTextAccumulator()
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
            "response.output_text.done" -> {
                if (activeTextIdx in blocks.indices) {
                    val full = obj["text"]?.jsonPrimitive?.contentOrNull
                        ?: activeTextAcc?.fullText()
                        ?: (blocks[activeTextIdx] as TextContent).text
                    blocks[activeTextIdx] = TextContent(full)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
                    activeTextIdx = -1
                    activeTextAcc = null
                }
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                emitStartIfNeeded()
                val delta = obj["delta"]?.jsonPrimitive?.contentOrNull ?: return@executeSsePost
                if (activeThinkingIdx < 0) {
                    blocks.add(ThinkingContent(""))
                    activeThinkingIdx = blocks.lastIndex
                    activeThinkingAcc = StreamingTextAccumulator()
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                }
                val acc = activeThinkingAcc
                    ?: StreamingTextAccumulator((blocks[activeThinkingIdx] as ThinkingContent).thinking).also { activeThinkingAcc = it }
                acc.append(delta)
                val (snap, changed) = acc.previewSnapshot()
                if (changed) {
                    val prev = blocks[activeThinkingIdx] as ThinkingContent
                    blocks[activeThinkingIdx] = prev.copy(thinking = snap)
                    output = output.copy(content = blocks.toList())
                }
                stream.send(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, delta, output))
            }
            "response.reasoning_summary_text.done", "response.reasoning_text.done" -> {
                if (activeThinkingIdx in blocks.indices) {
                    val prev = blocks[activeThinkingIdx] as ThinkingContent
                    val full = obj["text"]?.jsonPrimitive?.contentOrNull
                        ?: activeThinkingAcc?.fullText()
                        ?: prev.thinking
                    blocks[activeThinkingIdx] = prev.copy(thinking = full)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                    activeThinkingIdx = -1
                    activeThinkingAcc = null
                }
            }
            "response.output_item.done" -> {
                val item = obj["item"] as? JsonObject ?: return@executeSsePost
                if (item["type"]?.jsonPrimitive?.contentOrNull == "reasoning") {
                    val serializedItem = PiAiJson.encodeToString(JsonObject.serializer(), item)
                    val targetIdx = if (activeThinkingIdx in blocks.indices) {
                        activeThinkingIdx
                    } else {
                        blocks.indexOfLast { it is ThinkingContent }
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
                        blocks.add(ThinkingContent(thinking = "", thinkingSignature = serializedItem))
                        output = output.copy(content = blocks.toList())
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
                val resp = obj["response"] as? JsonObject
                val status = resp?.get("status")?.jsonPrimitive?.contentOrNull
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
                    eventType == "response.incomplete" || status == "incomplete" -> StopReason.LENGTH
                    blocks.any { it is ToolCall } -> StopReason.TOOL_USE
                    else -> StopReason.STOP
                }
                output = output.copy(rawStopReason = status, stopReason = reason)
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
        val full = activeThinkingAcc!!.fullText()
        blocks[activeThinkingIdx] = ThinkingContent(full)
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
    val finalReason = when {
        output.stopReason != StopReason.PENDING -> output.stopReason
        blocks.any { it is ToolCall } -> StopReason.TOOL_USE
        else -> StopReason.STOP
    }
    val finalMsg = output.copy(content = blocks.toList(), stopReason = finalReason)
    stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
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
    val isChatGptSignIn = model.provider == dev.pi.ai.model.KnownProvider.OPENAI &&
        model.baseUrl.trimEnd('/') == "https://api.openai.com/v1" &&
        !apiKey.isNullOrBlank() &&
        !apiKey.startsWith("sk-")

    return buildJsonObject {
        put("model", model.id)
        put("stream", true)
        put("store", false)
        if (codexMode) {
            put("parallel_tool_calls", true)
            put("include", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("reasoning.encrypted_content")) })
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
        if (model.reasoning && reasoning != null && reasoning != ThinkingLevel.OFF) {
            val effort = when (clampThinkingLevel(model, reasoning)) {
                ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "low"
                ThinkingLevel.MEDIUM -> "medium"
                ThinkingLevel.HIGH -> "high"
                ThinkingLevel.XHIGH, ThinkingLevel.MAX -> "xhigh"
                ThinkingLevel.OFF -> null
            }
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
                for (block in msg.content) {
                    if (block is ThinkingContent && !block.thinkingSignature.isNullOrBlank()) {
                        val parsed = runCatching {
                            PiAiJson.parseToJsonElement(block.thinkingSignature) as? JsonObject
                        }.getOrNull()
                        if (parsed != null && parsed["type"]?.jsonPrimitive?.contentOrNull == "reasoning") {
                            items += parsed
                        }
                    }
                }
                val text = msg.textContent()
                if (text.isNotEmpty()) {
                    items += buildJsonObject {
                        put("type", "message")
                        put("role", "assistant")
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "output_text")
                                put("text", sanitizeSurrogates(text))
                            })
                        })
                    }
                }
                for (tc in msg.toolCalls()) {
                    items += buildJsonObject {
                        put("type", "function_call")
                        put("call_id", tc.id)
                        put("name", tc.name)
                        put("arguments", PiAiJson.encodeToString(tc.arguments))
                    }
                }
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
