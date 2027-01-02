package dev.pik.ai.api

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ProviderResponse
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.StreamOptions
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
import dev.pik.ai.util.ProviderHttpException
import dev.pik.ai.util.ServerSentEvent
import dev.pik.ai.util.SseDecoder
import dev.pik.ai.util.StreamingTextAccumulator
import dev.pik.ai.util.StreamingToolJsonAccumulator
import dev.pik.ai.util.collapseSystemMessages
import dev.pik.ai.util.getInitialSystemMessage
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getSystemMessageText
import dev.pik.ai.util.parseRetryAfterHeaders
import dev.pik.ai.util.parseShouldRetryHeader
import dev.pik.ai.util.parseToolCallArguments
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.withProviderRetry
import dev.pik.ai.util.withoutInitialSystemMessage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val SKIP_THOUGHT_SIGNATURE = "skip_thought_signature_validator"
private const val INTERACTIONS_MAX_SSE_EVENT_BYTES = 64 * 1024 * 1024
private const val INTERACTIONS_MAX_ERROR_BODY_BYTES = 64 * 1024

/**
 * Google Interactions API on the Google AI Ultra plan:
 * `POST <baseUrl>/interactions:createPerUserQuota`, authenticated with the OAuth access token in the
 * `Authorization: Bearer <token>` header.
 *
 * Stateless use only: every request sends `store: false` and the full conversation as typed steps
 * (`user_input`, `thought`, `function_call`, `function_result`, `model_output`). The response is an SSE
 * stream of step events (`step.start`, `step.delta`, `step.stop`) closed by `interaction.completed`.
 *
 * Direct port of TS `packages/ai/src/api/google-interactions.ts`.
 */
public class GoogleInteractionsApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.GOOGLE_INTERACTIONS

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val identityHeaders = buildMap {
            options.identity?.let { id ->
                val ua = if (id.version != null) "${id.name}/${id.version}" else id.name
                put("User-Agent", ua)
                putAll(id.headers)
            }
            put("Accept", "text/event-stream")
            put("Content-Type", "application/json")
        }
        val headers = mergeRequestHeaders(
            defaults = identityHeaders,
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        val hasAuthorization = headers.keys.any { it.equals("authorization", ignoreCase = true) }
        if (!hasAuthorization) {
            throw IllegalStateException("No credentials for provider: ${model.provider}")
        }

        val base = model.baseUrl.trim().trimEnd('/').ifEmpty {
            "https://generativelanguage.googleapis.com/v1beta"
        }
        val url = "$base/interactions:createPerUserQuota"

        val payload = buildRequestPayload(model, context, options)
        val finalPayload = options.onPayload?.invoke(payload, model) ?: payload
        val bodyText = PikAiJson.encodeToString(finalPayload)

        val blocks = mutableListOf<ContentBlock>()
        val blockByStepIndex = HashMap<Int, Int>()
        val textAccByStepIndex = HashMap<Int, StreamingTextAccumulator>()
        val sigAccByStepIndex = HashMap<Int, StringBuilder>()
        val toolArgsByStepIndex = HashMap<Int, StreamingToolJsonAccumulator>()
        var output = initial
        var started = false
        var finalStatus: String? = null

        suspend fun emitStartIfNeeded() {
            if (!started) {
                started = true
                stream.send(AssistantMessageEvent.Start(output))
            }
        }

        suspend fun finalizeStep(stepIndex: Int) {
            val contentIdx = blockByStepIndex.remove(stepIndex) ?: return
            val block = blocks.getOrNull(contentIdx) ?: return
            when (block) {
                is TextContent -> {
                    val full = textAccByStepIndex.remove(stepIndex)?.fullText() ?: block.text
                    blocks[contentIdx] = block.copy(text = full)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.TextEnd(contentIdx, full, output))
                }
                is ThinkingContent -> {
                    val full = textAccByStepIndex.remove(stepIndex)?.fullText() ?: block.thinking
                    val fullSig = sigAccByStepIndex.remove(stepIndex)?.toString()?.takeIf { it.isNotEmpty() }
                        ?: block.thinkingSignature
                    blocks[contentIdx] = block.copy(thinking = full, thinkingSignature = fullSig)
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ThinkingEnd(contentIdx, full, output))
                }
                is ToolCall -> {
                    val acc = toolArgsByStepIndex.remove(stepIndex)
                    val updated = if (acc != null && acc.isNotEmpty) {
                        val parsed = acc.finalize()
                        block.copy(arguments = parsed.arguments, argumentsError = parsed.argumentsError)
                    } else if (block.arguments.isNotEmpty()) {
                        block
                    } else {
                        val parsed = parseToolCallArguments(null)
                        block.copy(arguments = parsed.arguments, argumentsError = parsed.argumentsError)
                    }
                    blocks[contentIdx] = updated
                    output = output.copy(content = blocks.toList())
                    stream.send(AssistantMessageEvent.ToolCallEnd(contentIdx, updated, output))
                }
                else -> Unit
            }
        }

        executeInteractionsSsePost(
            httpClient = httpClient,
            url = url,
            bodyText = bodyText,
            requestHeaders = headers,
            model = model,
            options = options,
            onConnected = { emitStartIfNeeded() },
            shouldStop = { finalStatus != null },
        ) { sse ->
            if (finalStatus != null) return@executeInteractionsSsePost
            val data = sse.data.trim()
            if (data.isEmpty() || data == "[DONE]") return@executeInteractionsSsePost
            val sseEventName = sse.event?.trim()?.lowercase()
            if (sseEventName == "ping" || sseEventName == "keepalive") return@executeInteractionsSsePost
            val event = parseSseJsonObjectOrNull(data) ?: return@executeInteractionsSsePost
            val eventType = event["event_type"]?.jsonPrimitive?.contentOrNull
                ?: sseEventName?.takeIf { it.isNotEmpty() }
                ?: return@executeInteractionsSsePost

            when (eventType) {
                "ping", "keepalive" -> return@executeInteractionsSsePost
                "step.start" -> {
                    val stepIndex = event["index"]?.jsonPrimitive?.intOrNull ?: return@executeInteractionsSsePost
                    val step = event["step"] as? JsonObject ?: return@executeInteractionsSsePost
                    val stepType = step["type"]?.jsonPrimitive?.contentOrNull
                    if (stepIndex in blockByStepIndex) {
                        finalizeStep(stepIndex)
                    }
                    when (stepType) {
                        "thought" -> {
                            val sig = step["signature"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                            blocks.add(ThinkingContent(thinking = "", thinkingSignature = sig))
                            val contentIdx = blocks.lastIndex
                            blockByStepIndex[stepIndex] = contentIdx
                            textAccByStepIndex[stepIndex] = StreamingTextAccumulator()
                            if (sig != null) {
                                sigAccByStepIndex[stepIndex] = StringBuilder(sig)
                            }
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ThinkingStart(contentIdx, output))
                        }
                        "model_output" -> {
                            blocks.add(TextContent(text = ""))
                            val contentIdx = blocks.lastIndex
                            blockByStepIndex[stepIndex] = contentIdx
                            textAccByStepIndex[stepIndex] = StreamingTextAccumulator()
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.TextStart(contentIdx, output))
                        }
                        "function_call" -> {
                            val callId = step["id"]?.jsonPrimitive?.contentOrNull ?: ""
                            val callName = step["name"]?.jsonPrimitive?.contentOrNull ?: ""
                            val initialArgs = (step["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
                            blocks.add(ToolCall(id = callId, name = callName, arguments = initialArgs))
                            val contentIdx = blocks.lastIndex
                            blockByStepIndex[stepIndex] = contentIdx
                            toolArgsByStepIndex[stepIndex] = StreamingToolJsonAccumulator()
                            output = output.copy(content = blocks.toList())
                            stream.send(AssistantMessageEvent.ToolCallStart(contentIdx, output))
                        }
                    }
                }
                "step.delta" -> {
                    val stepIndex = event["index"]?.jsonPrimitive?.intOrNull ?: return@executeInteractionsSsePost
                    val contentIdx = blockByStepIndex[stepIndex] ?: return@executeInteractionsSsePost
                    val delta = event["delta"] as? JsonObject ?: return@executeInteractionsSsePost
                    val deltaType = delta["type"]?.jsonPrimitive?.contentOrNull
                    val block = blocks.getOrNull(contentIdx) ?: return@executeInteractionsSsePost

                    when {
                        deltaType == "text" && block is TextContent -> {
                            val text = delta["text"]?.jsonPrimitive?.contentOrNull ?: return@executeInteractionsSsePost
                            val acc = textAccByStepIndex.getOrPut(stepIndex) { StreamingTextAccumulator(block.text) }
                            acc.append(text)
                            val (snap, changed) = acc.previewSnapshot()
                            if (changed) {
                                blocks[contentIdx] = block.copy(text = snap)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.TextDelta(contentIdx, text, output))
                        }
                        deltaType == "thought_summary" && block is ThinkingContent -> {
                            val contentObj = delta["content"] as? JsonObject
                            val isText = contentObj?.get("type")?.jsonPrimitive?.contentOrNull == "text"
                            val text = if (isText) contentObj["text"]?.jsonPrimitive?.contentOrNull.orEmpty() else ""
                            if (text.isEmpty()) return@executeInteractionsSsePost
                            val acc = textAccByStepIndex.getOrPut(stepIndex) { StreamingTextAccumulator(block.thinking) }
                            acc.append(text)
                            val (snap, changed) = acc.previewSnapshot()
                            if (changed) {
                                blocks[contentIdx] = block.copy(thinking = snap)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.ThinkingDelta(contentIdx, text, output))
                        }
                        deltaType == "thought_signature" && block is ThinkingContent -> {
                            val sig = delta["signature"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (sig.isNotEmpty()) {
                                val sb = sigAccByStepIndex.getOrPut(stepIndex) {
                                    StringBuilder(block.thinkingSignature.orEmpty())
                                }
                                sb.append(sig)
                            }
                        }
                        deltaType == "arguments_delta" && block is ToolCall -> {
                            val argDelta = delta["arguments"]?.jsonPrimitive?.contentOrNull
                            if (argDelta.isNullOrEmpty()) return@executeInteractionsSsePost
                            val acc = toolArgsByStepIndex[stepIndex] ?: return@executeInteractionsSsePost
                            val snapArgs = acc.append(argDelta)
                            if (snapArgs !== block.arguments) {
                                blocks[contentIdx] = block.copy(arguments = snapArgs)
                                output = output.copy(content = blocks.toList())
                            }
                            stream.send(AssistantMessageEvent.ToolCallDelta(contentIdx, argDelta, output))
                        }
                    }
                }
                "step.stop" -> {
                    val stepIndex = event["index"]?.jsonPrimitive?.intOrNull ?: return@executeInteractionsSsePost
                    finalizeStep(stepIndex)
                }
                "interaction.completed" -> {
                    val interaction = event["interaction"] as? JsonObject ?: return@executeInteractionsSsePost
                    val id = interaction["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                    val status = interaction["status"]?.jsonPrimitive?.contentOrNull
                    val usageObj = interaction["usage"] as? JsonObject
                    val nextUsage = if (usageObj != null) parseInteractionsUsage(model, usageObj) else output.usage
                    output = output.copy(
                        responseId = output.responseId ?: id,
                        usage = nextUsage,
                    )
                    finalStatus = status
                }
                "error" -> {
                    val errElem = event["error"]
                    val errMsg = (errElem as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: (errElem as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                        ?: "Google stream error"
                    throw IllegalStateException(errMsg)
                }
            }
        }

        val status = finalStatus
            ?: throw IllegalStateException("Google stream ended before interaction.completed")
        val reason = mapInteractionStatus(status)
        if (reason == StopReason.ERROR) {
            throw IllegalStateException("Interaction ended with status $status")
        }
        if (blockByStepIndex.isNotEmpty()) {
            val openStepIndices = blockByStepIndex.entries.sortedBy { it.value }.map { it.key }
            for (stepIndex in openStepIndices) {
                finalizeStep(stepIndex)
            }
        }
        val finalMsg = output.copy(
            content = blocks.toList(),
            rawStopReason = status,
            stopReason = reason,
        )
        stream.send(AssistantMessageEvent.Done(reason, finalMsg))
        stream.end(finalMsg)
    }

    internal fun buildRequestPayload(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): JsonObject {
        val normalized = collapseSystemMessages(context)
        val systemMessage = getInitialSystemMessage(normalized.messages)
        val systemInstruction = systemMessage?.let(::getSystemMessageText).orEmpty()
        val tools = getCurrentTools(normalized.messages)

        val resolvedThinkingLevel = resolveInteractionsThinkingLevel(model, options.reasoning)
        val genConfig = buildJsonObject {
            if (resolvedThinkingLevel != null) {
                put("thinking_level", resolvedThinkingLevel)
                put("thinking_summaries", "auto")
            }
            options.maxTokens?.let { put("max_output_tokens", it) }
            if (tools.isNotEmpty()) {
                when (options.toolChoice) {
                    ToolChoice.AUTO -> put("tool_choice", "auto")
                    ToolChoice.NONE -> put("tool_choice", "none")
                    null -> Unit
                }
            }
        }

        return buildJsonObject {
            put("model", model.id)
            put("store", false)
            put("stream", true)
            if (systemInstruction.isNotEmpty()) {
                put("system_instruction", sanitizeSurrogates(systemInstruction))
            }
            if (tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in tools) {
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.parameters)
                                },
                            )
                        }
                    },
                )
            }
            if (genConfig.isNotEmpty()) {
                put("generation_config", genConfig)
            }
            put("input", JsonArray(convertInteractionsSteps(model, normalized)))
        }
    }
}

private fun resolveInteractionsThinkingLevel(model: Model, requested: ThinkingLevel?): String? {
    // Gemini 4 models cannot turn thinking off; clamping picks the nearest supported level.
    val level = clampThinkingLevel(model, requested ?: ThinkingLevel.OFF)
    if (level == ThinkingLevel.OFF) return null
    val mapped = model.thinkingLevelMap?.get(level)?.lowercase()
    return when (mapped) {
        "minimal", "low", "medium", "high", "xhigh" -> mapped
        null -> when (level) {
            ThinkingLevel.MINIMAL -> "minimal"
            ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            ThinkingLevel.XHIGH -> "xhigh"
            ThinkingLevel.MAX -> "high"
            ThinkingLevel.OFF -> null
        }
        else -> throw IllegalArgumentException(
            "Unsupported Google thinking level mapping for ${model.provider}/${model.id}: $level -> $mapped",
        )
    }
}

private fun convertInteractionsSteps(model: Model, context: TranscriptContext): List<JsonObject> {
    val messages = transformMessages(withoutInitialSystemMessage(context.messages), model)
    val steps = mutableListOf<JsonObject>()
    // Track mutable text parts for the most recent `model_output` step so adjacent text blocks merge cleanly.
    var trailingModelOutputParts: MutableList<JsonObject>? = null

    fun flushTrailingModelOutput() {
        val parts = trailingModelOutputParts ?: return
        trailingModelOutputParts = null
        steps.add(
            buildJsonObject {
                put("type", "model_output")
                put("content", JsonArray(parts))
            },
        )
    }

    for (message in messages) {
        when (message) {
            is UserMessage -> {
                flushTrailingModelOutput()
                val content = message.content.mapNotNull(::convertInteractionContent)
                if (content.isNotEmpty()) {
                    steps.add(
                        buildJsonObject {
                            put("type", "user_input")
                            put("content", JsonArray(content))
                        },
                    )
                }
            }
            is AssistantMessage -> {
                flushTrailingModelOutput()
                // transformMessages already dropped thinking blocks and signatures from other models.
                var signed = false
                for (block in message.content) {
                    when (block) {
                        is ThinkingContent -> {
                            flushTrailingModelOutput()
                            val sig = block.thinkingSignature?.takeIf { it.isNotEmpty() }
                            if (sig != null) signed = true
                            val summaryText = block.thinking.takeIf { it.isNotBlank() }
                            steps.add(
                                buildJsonObject {
                                    put("type", "thought")
                                    if (sig != null) put("signature", sig)
                                    if (summaryText != null) {
                                        put(
                                            "summary",
                                            buildJsonArray {
                                                add(
                                                    buildJsonObject {
                                                        put("type", "text")
                                                        put("text", sanitizeSurrogates(summaryText))
                                                    },
                                                )
                                            },
                                        )
                                    }
                                },
                            )
                        }
                        is TextContent -> {
                            if (block.text.isEmpty()) continue
                            val textPart = buildJsonObject {
                                put("type", "text")
                                put("text", sanitizeSurrogates(block.text))
                            }
                            val existingParts = trailingModelOutputParts
                            if (existingParts != null) {
                                existingParts.add(textPart)
                            } else {
                                trailingModelOutputParts = mutableListOf(textPart)
                            }
                        }
                        is ToolCall -> {
                            flushTrailingModelOutput()
                            // Gemini rejects function calls of the current turn without a signed thought step before them,
                            // e.g. after switching from another model mid tool loop. Google's sentinel skips the check.
                            if (!signed) {
                                steps.add(
                                    buildJsonObject {
                                        put("type", "thought")
                                        put("signature", SKIP_THOUGHT_SIGNATURE)
                                    },
                                )
                                signed = true
                            }
                            steps.add(
                                buildJsonObject {
                                    put("type", "function_call")
                                    put("id", block.id)
                                    put("name", block.name)
                                    put("arguments", block.arguments)
                                },
                            )
                        }
                        else -> Unit
                    }
                }
            }
            is ToolResultMessage -> {
                flushTrailingModelOutput()
                val images = message.content.filterIsInstance<ImageContent>()
                val text = message.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
                steps.add(
                    buildJsonObject {
                        put("type", "function_result")
                        put("call_id", message.toolCallId)
                        put("name", message.toolName)
                        if (images.isNotEmpty()) {
                            put(
                                "result",
                                buildJsonArray {
                                    if (text.isNotEmpty()) {
                                        add(
                                            buildJsonObject {
                                                put("type", "text")
                                                put("text", sanitizeSurrogates(text))
                                            },
                                        )
                                    }
                                    for (img in images) {
                                        convertInteractionContent(img)?.let(::add)
                                    }
                                },
                            )
                        } else {
                            put("result", sanitizeSurrogates(text))
                        }
                        if (message.isError) put("is_error", true)
                    },
                )
            }
            else -> Unit
        }
    }
    flushTrailingModelOutput()
    return steps
}

private fun convertInteractionContent(content: ContentBlock): JsonObject? = when (content) {
    is TextContent -> buildJsonObject {
        put("type", "text")
        put("text", sanitizeSurrogates(content.text))
    }
    is ImageContent -> buildJsonObject {
        put("type", "image")
        put("mime_type", content.mimeType)
        put("data", content.data)
    }
    else -> null
}

private fun parseInteractionsUsage(model: Model, usageObj: JsonObject): Usage {
    val totalInput = usageObj["total_input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
    val cached = usageObj["total_cached_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
    val totalOutput = usageObj["total_output_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
    val thought = usageObj["total_thought_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
    val totalTokens = usageObj["total_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
    val raw = Usage(
        input = (totalInput - cached).coerceAtLeast(0L),
        output = totalOutput + thought,
        cacheRead = cached,
        cacheWrite = 0L,
        reasoning = thought,
        totalTokens = totalTokens,
    )
    return raw.copy(cost = calculateCost(model, raw))
}

private fun mapInteractionStatus(status: String): StopReason = when (status) {
    "completed" -> StopReason.STOP
    "requires_action" -> StopReason.TOOL_USE
    "incomplete" -> StopReason.LENGTH
    else -> StopReason.ERROR
}

private class HeaderTimeoutState {
    @Volatile
    var headersReceived: Boolean = false

    @Volatile
    var headerTimedOut: Boolean = false
}

private suspend fun executeInteractionsSsePost(
    httpClient: HttpClient,
    url: String,
    bodyText: String,
    requestHeaders: Map<String, String>,
    model: Model,
    options: StreamOptions,
    onConnected: suspend () -> Unit,
    shouldStop: () -> Boolean = { false },
    onEvent: suspend (ServerSentEvent) -> Unit,
) {
    for ((k, v) in requestHeaders) {
        require(isSafeProviderHeaderToken(k) && isSafeProviderHeaderValue(v)) {
            "Invalid HTTP header name or value containing control characters"
        }
    }
    val timeoutMs = options.timeoutMs?.takeIf { it > 0L }
    val wrapNoRedirect = httpClient.pluginOrNull(HttpRedirect) != null
    val safeClient = if (wrapNoRedirect) HttpClient(httpClient.engine) { followRedirects = false } else httpClient
    try {
    withProviderRetry(
        maxRetries = options.maxRetries ?: 2,
        maxRetryDelayMs = options.maxRetryDelayMs ?: 60_000L,
    ) {
        val state = HeaderTimeoutState()
        try {
            coroutineScope {
                var headerTimer: Job? = null
                val requestJob = launch(start = CoroutineStart.LAZY) {
                    safeClient.preparePost(url) {
                        if (requestHeaders.keys.none { it.equals("content-type", ignoreCase = true) }) {
                            contentType(ContentType.Application.Json)
                        }
                        headers {
                            requestHeaders.forEach { (k, v) ->
                                remove(k)
                                append(k, v)
                            }
                        }
                        setBody(bodyText)
                    }.execute { response ->
                        // `timeoutMs` covers only waiting for the response headers, not long-running streams.
                        state.headersReceived = true
                        headerTimer?.cancel()
                        val statusCode = response.status.value
                        val respHeaders = response.headers.entries().associate { (k, v) ->
                            k.lowercase() to v.joinToString(", ")
                        }
                        options.onResponse?.invoke(ProviderResponse(statusCode, respHeaders), model)

                        if (statusCode !in 200..299) {
                            val errBody = readBoundedInteractionsErrorBody(response.bodyAsChannel())
                            val classified = classifyGoogleInteractionsError(
                                status = statusCode,
                                headers = respHeaders,
                                body = errBody,
                                modelId = model.id,
                            )
                            if (classified.final) {
                                throw IllegalStateException(classified.message)
                            }
                            throw ProviderHttpException(
                                statusCode = statusCode,
                                responseBody = errBody,
                                retryAfterMs = parseRetryAfterHeaders(respHeaders),
                                message = classified.message,
                                shouldRetryOverride = parseShouldRetryHeader(respHeaders),
                            )
                        }

                        onConnected()
                        val channel = response.bodyAsChannel()
                        val decoder = SseDecoder(maxEventBytes = INTERACTIONS_MAX_SSE_EVENT_BYTES)
                        val buffer = ByteArray(8192)
                        while (!channel.isClosedForRead && !shouldStop()) {
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read > 0) {
                                for (ev in decoder.push(buffer, read)) {
                                    onEvent(ev)
                                    if (shouldStop()) break
                                }
                            } else if (read < 0) {
                                break
                            }
                        }
                        if (shouldStop()) {
                            // Drain clean EOF briefly so keep-alive sockets return to the pool; cancel if held open.
                            // Never fail or trigger a retry on peer TCP reset after interaction.completed already arrived.
                            if (!channel.isClosedForRead) {
                                val drainedCleanly = try {
                                    withContext(Dispatchers.Default) {
                                        withTimeoutOrNull(50L) {
                                            var extraRead = 0
                                            while (!channel.isClosedForRead && extraRead < 4096) {
                                                val r = channel.readAvailable(buffer, 0, minOf(buffer.size, 4096 - extraRead))
                                                if (r < 0) return@withTimeoutOrNull true
                                                if (r == 0) break
                                                extraRead += r
                                            }
                                            channel.isClosedForRead
                                        }
                                    } == true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    false
                                }
                                if (!drainedCleanly) {
                                    runCatching { channel.cancel() }
                                }
                            }
                        } else {
                            for (ev in decoder.end()) {
                                onEvent(ev)
                                if (shouldStop()) break
                            }
                        }
                    }
                }
                if (timeoutMs != null) {
                    headerTimer = launch(Dispatchers.Default) {
                        delay(timeoutMs)
                        if (!state.headersReceived) {
                            state.headerTimedOut = true
                            requestJob.cancel(CancellationException("Google response headers timed out after ${timeoutMs}ms"))
                        }
                    }
                }
                requestJob.start()
                try {
                    requestJob.join()
                } finally {
                    headerTimer?.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (state.headerTimedOut && timeoutMs != null) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Google response headers timed out after ${timeoutMs}ms", e)
            }
            throw e
        }
        if (state.headerTimedOut && timeoutMs != null) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Google response headers timed out after ${timeoutMs}ms")
        }
    }
    } finally {
        if (wrapNoRedirect) runCatching { safeClient.close() }
    }
}

private suspend fun readBoundedInteractionsErrorBody(
    channel: ByteReadChannel,
    maxBytes: Int = INTERACTIONS_MAX_ERROR_BODY_BYTES,
): String {
    val buf = ByteArray(minOf(8192, maxBytes.coerceAtLeast(1)))
    val chunks = ArrayList<ByteArray>()
    var total = 0
    while (!channel.isClosedForRead) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) continue
        if (total + n > maxBytes) {
            val keep = (maxBytes - total).coerceAtLeast(0)
            if (keep > 0) {
                chunks.add(buf.copyOf(keep))
                total += keep
            }
            runCatching { channel.cancel() }
            break
        }
        chunks.add(buf.copyOf(n))
        total += n
    }
    if (total == 0) return ""
    if (chunks.size == 1) return chunks[0].decodeToString()
    val combined = ByteArray(total)
    var pos = 0
    for (c in chunks) {
        c.copyInto(combined, pos)
        pos += c.size
    }
    return combined.decodeToString()
}
