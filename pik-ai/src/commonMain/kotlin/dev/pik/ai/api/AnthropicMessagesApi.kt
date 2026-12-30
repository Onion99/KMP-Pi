package dev.pik.ai.api

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.CacheRetention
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Anthropic Messages streaming API adapter (`anthropic-messages`).
 * Supports prompt caching, extended thinking (including redacted thinking), and tool calling.
 */
public class AnthropicMessagesApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.ANTHROPIC_MESSAGES

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val apiKey = resolveApiKey(model, options)
        val betaFlags = buildList {
            if ((options.cacheRetention ?: CacheRetention.SHORT) != CacheRetention.NONE) {
                add("prompt-caching-2024-07-31")
            }
            if (model.reasoning && options.reasoning != null && options.reasoning != ThinkingLevel.OFF) {
                add("interleaved-thinking-2025-05-14")
            }
        }
        val headers = mergeRequestHeaders(
            defaults = buildMap {
                put("anthropic-version", "2023-06-01")
                if (betaFlags.isNotEmpty()) put("anthropic-beta", betaFlags.joinToString(","))
                if (!apiKey.isNullOrBlank()) put("x-api-key", apiKey)
                options.identity?.let { id ->
                    put("User-Agent", if (id.version != null) "${id.name}/${id.version}" else id.name)
                    putAll(id.headers)
                }
            },
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        if (apiKey == null &&
            headers.keys.none { it.equals("x-api-key", ignoreCase = true) || it.equals("authorization", ignoreCase = true) }
        ) {
            throw IllegalStateException("No API key for provider: ${model.provider}")
        }

        val normalized = collapseSystemMessages(context)
        val payload = buildRequestPayload(model, normalized, options)
        val base = model.baseUrl.trimEnd('/')
        val url = if (base.endsWith("/v1")) "$base/messages" else "$base/v1/messages"

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false

        // Anthropic SSE indices -> local blocks index & O(N) accumulators
        val blockIndexMap = LinkedHashMap<Int, Int>()
        val textAccumulators = LinkedHashMap<Int, StreamingTextAccumulator>()
        val signatureBuffers = LinkedHashMap<Int, StringBuilder>()
        val toolJsonBuffers = LinkedHashMap<Int, StreamingToolJsonAccumulator>()
        val finalizedTools = HashSet<Int>()
        val closedBlocks = HashSet<Int>()
        var sawMessageStop = false
        var sawStopReason = false

        var usageInput = 0L
        var usageOutput = 0L
        var usageCacheRead = 0L
        var usageCacheWrite = 0L
        var usageCacheWrite1h: Long? = null
        var usageReasoning: Long? = null

        fun updateUsage() {
            val raw = Usage(
                input = usageInput,
                output = usageOutput,
                cacheRead = usageCacheRead,
                cacheWrite = usageCacheWrite,
                cacheWrite1h = usageCacheWrite1h?.takeIf { it > 0L },
                reasoning = usageReasoning?.takeIf { it > 0L },
                totalTokens = usageInput + usageOutput + usageCacheRead + usageCacheWrite,
            )
            output = output.copy(usage = raw.copy(cost = calculateCost(model, raw)))
        }

        executeSsePost(httpClient, url, payload, headers, model, options) { sse ->
            val data = sse.data.trim()
            if (data.isEmpty()) return@executeSsePost
            val obj = try {
                PikAiJson.parseToJsonElement(data).jsonObject
            } catch (_: Exception) {
                return@executeSsePost
            }
            val eventType = obj["type"]?.jsonPrimitive?.contentOrNull ?: sse.event ?: return@executeSsePost

            when (eventType) {
                "message_start" -> {
                    val msgObj = obj["message"] as? JsonObject
                    output = output.copy(
                        responseId = msgObj?.get("id")?.jsonPrimitive?.contentOrNull ?: output.responseId,
                        responseModel = msgObj?.get("model")?.jsonPrimitive?.contentOrNull ?: output.responseModel,
                    )
                    (msgObj?.get("usage") as? JsonObject)?.let { u ->
                        usageInput = u["input_tokens"]?.jsonPrimitive?.longOrNull ?: usageInput
                        usageOutput = u["output_tokens"]?.jsonPrimitive?.longOrNull ?: usageOutput
                        usageCacheRead = u["cache_read_input_tokens"]?.jsonPrimitive?.longOrNull ?: usageCacheRead
                        usageCacheWrite = u["cache_creation_input_tokens"]?.jsonPrimitive?.longOrNull ?: usageCacheWrite
                        (u["cache_creation"] as? JsonObject)
                            ?.get("ephemeral_1h_input_tokens")?.jsonPrimitive?.longOrNull
                            ?.let { usageCacheWrite1h = it }
                        (u["output_tokens_details"] as? JsonObject)
                            ?.get("thinking_tokens")?.jsonPrimitive?.longOrNull
                            ?.let { usageReasoning = it }
                        updateUsage()
                    }
                    if (!started) {
                        started = true
                        stream.send(AssistantMessageEvent.Start(output))
                    }
                }
                "content_block_start" -> {
                    if (!started) {
                        started = true
                        stream.send(AssistantMessageEvent.Start(output))
                    }
                    val anthropicIdx = obj["index"]?.jsonPrimitive?.intOrNull ?: blocks.size
                    val cb = obj["content_block"] as? JsonObject ?: return@executeSsePost
                    when (cb["type"]?.jsonPrimitive?.contentOrNull) {
                        "text" -> {
                            val initialText = cb["text"]?.jsonPrimitive?.contentOrNull ?: ""
                            blocks.add(TextContent(initialText))
                            val localIdx = blocks.lastIndex
                            blockIndexMap[anthropicIdx] = localIdx
                            textAccumulators[anthropicIdx] = StreamingTextAccumulator(initialText)
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.TextStart(localIdx, output))
                        }
                        "thinking" -> {
                            val initialThinking = cb["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                            blocks.add(ThinkingContent(initialThinking))
                            val localIdx = blocks.lastIndex
                            blockIndexMap[anthropicIdx] = localIdx
                            textAccumulators[anthropicIdx] = StreamingTextAccumulator(initialThinking)
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ThinkingStart(localIdx, output))
                        }
                        "redacted_thinking" -> {
                            val sig = cb["data"]?.jsonPrimitive?.contentOrNull
                            blocks.add(ThinkingContent(thinking = "[Redacted]", thinkingSignature = sig, redacted = true))
                            val localIdx = blocks.lastIndex
                            blockIndexMap[anthropicIdx] = localIdx
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ThinkingStart(localIdx, output))
                        }
                        "tool_use" -> {
                            val id = cb["id"]?.jsonPrimitive?.contentOrNull ?: "toolu_$anthropicIdx"
                            val name = cb["name"]?.jsonPrimitive?.contentOrNull ?: ""
                            val initialInput = (cb["input"] as? JsonObject) ?: JsonObject(emptyMap())
                            blocks.add(ToolCall(id = id, name = name, arguments = initialInput))
                            val localIdx = blocks.lastIndex
                            blockIndexMap[anthropicIdx] = localIdx
                            toolJsonBuffers[anthropicIdx] = StreamingToolJsonAccumulator()
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ToolCallStart(localIdx, output))
                        }
                    }
                }
                "content_block_delta" -> {
                    val anthropicIdx = obj["index"]?.jsonPrimitive?.intOrNull ?: return@executeSsePost
                    val localIdx = blockIndexMap[anthropicIdx] ?: return@executeSsePost
                    val delta = obj["delta"] as? JsonObject ?: return@executeSsePost
                    when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                        "text_delta" -> {
                            val txt = delta["text"]?.jsonPrimitive?.contentOrNull ?: ""
                            val prev = blocks[localIdx] as? TextContent ?: return@executeSsePost
                            val acc = textAccumulators.getOrPut(anthropicIdx) { StreamingTextAccumulator(prev.text) }
                            acc.append(txt)
                            val (snap, changed) = acc.previewSnapshot()
                            if (changed) {
                                blocks[localIdx] = prev.copy(text = snap)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.TextDelta(localIdx, txt, output))
                        }
                        "thinking_delta" -> {
                            val th = delta["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                            val prev = blocks[localIdx] as? ThinkingContent ?: return@executeSsePost
                            val acc = textAccumulators.getOrPut(anthropicIdx) { StreamingTextAccumulator(prev.thinking) }
                            acc.append(th)
                            val (snap, changed) = acc.previewSnapshot()
                            if (changed) {
                                blocks[localIdx] = prev.copy(thinking = snap)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.ThinkingDelta(localIdx, th, output))
                        }
                        "signature_delta" -> {
                            val sig = delta["signature"]?.jsonPrimitive?.contentOrNull ?: ""
                            if (sig.isNotEmpty() && blocks[localIdx] is ThinkingContent) {
                                signatureBuffers.getOrPut(anthropicIdx) { StringBuilder() }.append(sig)
                            }
                        }
                        "input_json_delta" -> {
                            val partial = delta["partial_json"]?.jsonPrimitive?.contentOrNull ?: ""
                            val acc = toolJsonBuffers.getOrPut(anthropicIdx) { StreamingToolJsonAccumulator() }
                            val prev = blocks[localIdx] as? ToolCall ?: return@executeSsePost
                            val previewArgs = acc.append(partial)
                            if (previewArgs !== prev.arguments) {
                                blocks[localIdx] = prev.copy(arguments = previewArgs)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.ToolCallDelta(localIdx, partial, output))
                        }
                    }
                }
                "content_block_stop" -> {
                    val anthropicIdx = obj["index"]?.jsonPrimitive?.intOrNull ?: return@executeSsePost
                    if (anthropicIdx in closedBlocks) return@executeSsePost
                    val localIdx = blockIndexMap[anthropicIdx] ?: return@executeSsePost
                    when (val b = blocks[localIdx]) {
                        is TextContent -> {
                            val full = textAccumulators[anthropicIdx]?.fullText() ?: b.text
                            blocks[localIdx] = b.copy(text = full)
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.TextEnd(localIdx, full, output))
                            closedBlocks.add(anthropicIdx)
                        }
                        is ThinkingContent -> {
                            val full = textAccumulators[anthropicIdx]?.fullText() ?: b.thinking
                            val sig = signatureBuffers[anthropicIdx]?.toString() ?: b.thinkingSignature
                            blocks[localIdx] = b.copy(thinking = full, thinkingSignature = sig)
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ThinkingEnd(localIdx, full, output))
                            closedBlocks.add(anthropicIdx)
                        }
                        is ToolCall -> {
                            val acc = toolJsonBuffers[anthropicIdx]
                            val finalized = if (acc != null && acc.isNotEmpty) {
                                val parsed = acc.finalize()
                                b.copy(arguments = parsed.arguments, argumentsError = parsed.argumentsError)
                            } else {
                                b
                            }
                            finalizedTools.add(anthropicIdx)
                            closedBlocks.add(anthropicIdx)
                            blocks[localIdx] = finalized
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ToolCallEnd(localIdx, finalized, output))
                        }
                        else -> Unit
                    }
                }
                "message_delta" -> {
                    val delta = obj["delta"] as? JsonObject
                    delta?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let { sr ->
                        sawStopReason = true
                        output = output.copy(rawStopReason = sr, stopReason = mapAnthropicStopReason(sr))
                    }
                    (obj["usage"] as? JsonObject)?.let { u ->
                        u["input_tokens"]?.jsonPrimitive?.longOrNull?.let { usageInput = it }
                        u["output_tokens"]?.jsonPrimitive?.longOrNull?.let { usageOutput = it }
                        u["cache_read_input_tokens"]?.jsonPrimitive?.longOrNull?.let { usageCacheRead = it }
                        u["cache_creation_input_tokens"]?.jsonPrimitive?.longOrNull?.let { usageCacheWrite = it }
                        (u["cache_creation"] as? JsonObject)
                            ?.get("ephemeral_1h_input_tokens")?.jsonPrimitive?.longOrNull
                            ?.let { usageCacheWrite1h = it }
                        (u["output_tokens_details"] as? JsonObject)
                            ?.get("thinking_tokens")?.jsonPrimitive?.longOrNull
                            ?.let { usageReasoning = it }
                        updateUsage()
                    }
                }
                "message_stop" -> {
                    sawMessageStop = true
                }
                "error" -> {
                    val errObj = obj["error"] as? JsonObject
                    val errType = errObj?.get("type")?.jsonPrimitive?.contentOrNull ?: "error"
                    val errMsg = errObj?.get("message")?.jsonPrimitive?.contentOrNull ?: data
                    throw IllegalStateException("Anthropic stream error ($errType): $errMsg")
                }
            }
        }

        // Ensure any unstopped blocks (e.g. stream EOF) materialize complete buffered content and emit *End
        for ((anthropicIdx, localIdx) in blockIndexMap) {
            if (anthropicIdx in closedBlocks) continue
            when (val b = blocks[localIdx]) {
                is TextContent -> {
                    val full = textAccumulators[anthropicIdx]?.fullText() ?: b.text
                    blocks[localIdx] = b.copy(text = full)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextEnd(localIdx, full, output))
                }
                is ThinkingContent -> {
                    val full = textAccumulators[anthropicIdx]?.fullText() ?: b.thinking
                    val sig = signatureBuffers[anthropicIdx]?.toString() ?: b.thinkingSignature
                    blocks[localIdx] = b.copy(thinking = full, thinkingSignature = sig)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingEnd(localIdx, full, output))
                }
                is ToolCall -> if (anthropicIdx !in finalizedTools) {
                    val acc = toolJsonBuffers[anthropicIdx]
                    val finalized = if (acc != null && acc.isNotEmpty) {
                        val parsed = acc.finalize()
                        b.copy(arguments = parsed.arguments, argumentsError = parsed.argumentsError)
                    } else {
                        b
                    }
                    blocks[localIdx] = finalized
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ToolCallEnd(localIdx, finalized, output))
                }
                else -> Unit
            }
        }

        if (!started) {
            stream.send(AssistantMessageEvent.Start(output))
        }
        val prematureEof = !sawMessageStop && !sawStopReason
        val finalReason = when {
            prematureEof -> StopReason.ERROR
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val errMsg = when {
            prematureEof -> "Anthropic stream ended prematurely before message_stop"
            finalReason == StopReason.ERROR && output.errorMessage == null ->
                "Anthropic stream terminated with stop_reason=${output.rawStopReason ?: "error"}"
            else -> output.errorMessage
        }
        val finalMsg = output.copy(content = blocks.toList(), stopReason = finalReason, errorMessage = errMsg)
        if (finalReason == StopReason.ERROR) {
            stream.send(AssistantMessageEvent.Error(finalReason, finalMsg))
        } else {
            stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
        }
        stream.end(finalMsg)
    }

    private fun supportsAdaptiveThinking(model: Model): Boolean {
        if (model.compat?.forceAdaptiveThinking == true) return true
        val id = model.id.lowercase()
        return id.contains("opus-4-6") ||
            id.contains("opus-4.6") ||
            id.contains("sonnet-4-6") ||
            id.contains("sonnet-4.6") ||
            id.contains("opus-4-7") ||
            id.contains("opus-4.7") ||
            id.contains("opus-4-8") ||
            id.contains("opus-4.8") ||
            id.contains("opus-5") ||
            id.contains("opus.5") ||
            id.contains("sonnet-5") ||
            id.contains("sonnet.5") ||
            id.contains("haiku-5") ||
            id.contains("haiku.5") ||
            id.contains("fable-5") ||
            id.contains("mythos-5")
    }

    private fun mapAdaptiveEffort(model: Model, level: ThinkingLevel): String {
        val mapped = model.thinkingLevelMap?.get(level)
        if (!mapped.isNullOrBlank()) return mapped
        return when (level) {
            ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            ThinkingLevel.XHIGH -> "xhigh"
            ThinkingLevel.MAX -> "max"
            ThinkingLevel.OFF -> "low"
        }
    }

    internal fun buildRequestPayload(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): JsonObject {
        val systemPrompt = getCurrentSystemPrompt(context.messages)
        val tools = getCurrentTools(context.messages)
        val cacheControl = if ((options.cacheRetention ?: CacheRetention.SHORT) != CacheRetention.NONE) {
            buildJsonObject {
                put("type", "ephemeral")
                if (options.cacheRetention == CacheRetention.LONG) put("ttl", "1h")
            }
        } else {
            null
        }

        val reasoning = options.reasoning
        val clampedReasoning = if (model.reasoning && reasoning != null) {
            clampThinkingLevel(model, reasoning)
        } else {
            null
        }
        val adaptiveReasoning = if (model.reasoning && clampedReasoning != null && clampedReasoning != ThinkingLevel.OFF &&
            supportsAdaptiveThinking(model)
        ) {
            clampedReasoning
        } else {
            null
        }
        val thinkingBudget = if (adaptiveReasoning == null && model.reasoning && clampedReasoning != null && clampedReasoning != ThinkingLevel.OFF) {
            when (clampedReasoning) {
                ThinkingLevel.MINIMAL -> options.thinkingBudgets?.minimal ?: 1024
                ThinkingLevel.LOW -> options.thinkingBudgets?.low ?: 2048
                ThinkingLevel.MEDIUM -> options.thinkingBudgets?.medium ?: 8192
                ThinkingLevel.HIGH -> options.thinkingBudgets?.high ?: 16384
                ThinkingLevel.XHIGH, ThinkingLevel.MAX -> options.thinkingBudgets?.high ?: 32768
                ThinkingLevel.OFF -> null
            }
        } else {
            null
        }

        val baseMaxTokens = options.maxTokens ?: model.maxTokens.takeIf { it > 0 } ?: 8192
        val effectiveMaxTokens = if (thinkingBudget != null && baseMaxTokens <= thinkingBudget) {
            (thinkingBudget + 4096).coerceAtMost(model.maxTokens.coerceAtLeast(thinkingBudget + 1024))
        } else {
            baseMaxTokens
        }

        return buildJsonObject {
            put("model", model.id)
            put("stream", true)
            put("max_tokens", effectiveMaxTokens)
            if (adaptiveReasoning != null) {
                put("thinking", buildJsonObject {
                    put("type", "adaptive")
                })
                put("output_config", buildJsonObject {
                    put("effort", mapAdaptiveEffort(model, adaptiveReasoning))
                })
            } else if (thinkingBudget != null) {
                put("thinking", buildJsonObject {
                    put("type", "enabled")
                    put("budget_tokens", thinkingBudget)
                })
            } else if (model.compat?.supportsTemperature != false) {
                options.temperature?.let { put("temperature", it) }
            }

            if (systemPrompt.isNotEmpty()) {
                put("system", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", sanitizeSurrogates(systemPrompt))
                        if (cacheControl != null) put("cache_control", cacheControl)
                    })
                })
            }

            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEachIndexed { idx, tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.parameters)
                            if (cacheControl != null && idx == tools.lastIndex) {
                                put("cache_control", cacheControl)
                            }
                        })
                    }
                })
                when (options.toolChoice) {
                    ToolChoice.AUTO -> put("tool_choice", buildJsonObject { put("type", "auto") })
                    ToolChoice.NONE -> put("tool_choice", buildJsonObject { put("type", "none") })
                    null -> Unit
                }
            }

            val transformed = transformMessages(withoutInitialSystemMessage(context.messages), model) { id, _, _ ->
                normalizeSafeToolCallId(id)
            }
            put("messages", JsonArray(convertMessages(transformed, cacheControl)))
        }
    }

    private fun convertMessages(messages: List<Message>, cacheControl: JsonObject?): List<JsonObject> {
        val grouped = ArrayList<Pair<String, ArrayList<JsonElement>>>(messages.size)
        fun appendOrMerge(role: String, content: JsonArray) {
            if (content.isEmpty()) return
            val last = grouped.lastOrNull()
            if (last != null && last.first == role) {
                last.second.addAll(content)
                return
            }
            val list = ArrayList<JsonElement>(content.size)
            list.addAll(content)
            grouped.add(role to list)
        }

        var i = 0
        while (i < messages.size) {
            when (val msg = messages[i]) {
                is UserMessage -> {
                    appendOrMerge("user", convertUserBlocks(msg.content))
                    i++
                }
                is AssistantMessage -> {
                    val blocks = buildJsonArray {
                        for (b in msg.content) {
                            when (b) {
                                is ThinkingContent -> {
                                    if (b.redacted == true && b.thinkingSignature != null) {
                                        add(buildJsonObject {
                                            put("type", "redacted_thinking")
                                            put("data", b.thinkingSignature)
                                        })
                                    } else if (b.thinkingSignature != null) {
                                        add(buildJsonObject {
                                            put("type", "thinking")
                                            put("thinking", sanitizeSurrogates(b.thinking))
                                            put("signature", b.thinkingSignature)
                                        })
                                    }
                                }
                                is TextContent -> {
                                    if (b.text.isNotEmpty()) {
                                        add(buildJsonObject {
                                            put("type", "text")
                                            put("text", sanitizeSurrogates(b.text))
                                        })
                                    }
                                }
                                is ToolCall -> {
                                    add(buildJsonObject {
                                        put("type", "tool_use")
                                        put("id", b.id)
                                        put("name", b.name)
                                        put("input", b.arguments)
                                    })
                                }
                                else -> Unit
                            }
                        }
                    }
                    appendOrMerge("assistant", blocks)
                    i++
                }
                is ToolResultMessage -> {
                    // Anthropic requires consecutive tool results batched into one user message
                    val toolBlocks = buildJsonArray {
                        while (i < messages.size && messages[i] is ToolResultMessage) {
                            val tr = messages[i] as ToolResultMessage
                            add(buildJsonObject {
                                put("type", "tool_result")
                                put("tool_use_id", tr.toolCallId)
                                put("content", convertUserBlocks(tr.content, allowImages = !tr.isError))
                                if (tr.isError) put("is_error", true)
                            })
                            i++
                        }
                    }
                    appendOrMerge("user", toolBlocks)
                }
                else -> i++
            }
        }
        // Apply cache breakpoint on the last user message if enabled
        if (cacheControl != null && grouped.isNotEmpty()) {
            val lastIdx = grouped.indexOfLast { it.first == "user" }
            if (lastIdx >= 0) {
                val blocks = grouped[lastIdx].second
                if (blocks.isNotEmpty()) {
                    val lastBlock = blocks[blocks.lastIndex]
                    if (lastBlock is JsonObject) {
                        blocks[blocks.lastIndex] = JsonObject(lastBlock + ("cache_control" to cacheControl))
                    }
                }
            }
        }
        val out = ArrayList<JsonObject>(grouped.size)
        for ((role, blocks) in grouped) {
            out.add(
                buildJsonObject {
                    put("role", role)
                    put("content", JsonArray(blocks))
                },
            )
        }
        return out
    }

    private fun convertUserBlocks(content: List<ContentBlock>, allowImages: Boolean = true): JsonArray = buildJsonArray {
        val hasText = content.any { it is TextContent && it.text.isNotEmpty() }
        val hasImages = content.any { it is ImageContent }
        if (!hasText && hasImages && allowImages) {
            add(buildJsonObject {
                put("type", "text")
                put("text", "(see attached image)")
            })
        }
        for (block in content) {
            when (block) {
                is TextContent -> if (block.text.isNotEmpty() || !hasImages) {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", sanitizeSurrogates(block.text))
                    })
                }
                is ImageContent -> if (allowImages) {
                    add(buildJsonObject {
                        put("type", "image")
                        put("source", buildJsonObject {
                            put("type", "base64")
                            put("media_type", block.mimeType)
                            put("data", block.data)
                        })
                    })
                } else {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", "[image omitted in error tool result]")
                    })
                }
                else -> Unit
            }
        }
        if (content.isEmpty()) {
            add(buildJsonObject {
                put("type", "text")
                put("text", "(empty)")
            })
        }
    }

    private fun mapAnthropicStopReason(reason: String): StopReason = when (reason) {
        "end_turn", "stop_sequence", "pause_turn" -> StopReason.STOP
        "max_tokens" -> StopReason.LENGTH
        "tool_use" -> StopReason.TOOL_USE
        "refusal", "sensitive" -> StopReason.ERROR
        else -> StopReason.STOP
    }
}
