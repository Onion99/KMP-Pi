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
import dev.pik.ai.util.IdentityCache
import dev.pik.ai.util.StreamingTextAccumulator
import dev.pik.ai.util.collapseSystemMessages
import dev.pik.ai.util.contentText
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentSystemPrompt
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getEnv
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.rewriteConstAsEnumForGemini
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.withoutInitialSystemMessage
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Google Generative AI (Gemini) streaming API adapter (`google-generative-ai`).
 * Uses `POST {baseUrl}/models/{modelId}:streamGenerateContent?alt=sse`.
 */
public class GoogleGenerativeAiApi(
    private val httpClient: HttpClient,
    private val scope: CoroutineScope,
    override val api: String = KnownApi.GOOGLE_GENERATIVE_AI,
) : ApiStreamProvider {

    private val rewrittenToolSchemaCache: IdentityCache<JsonObject, JsonObject> = IdentityCache(256)

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val apiKey = resolveApiKey(model, options)
        val defaultAuthHeaders = if (!apiKey.isNullOrBlank()) {
            if (api == KnownApi.GOOGLE_VERTEX && apiKey.startsWith("ya29.")) {
                mapOf("Authorization" to "Bearer $apiKey")
            } else {
                mapOf("x-goog-api-key" to apiKey)
            }
        } else {
            emptyMap()
        }
        val headers = mergeRequestHeaders(
            defaults = defaultAuthHeaders,
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        if (apiKey == null && headers.keys.none {
                it.equals("authorization", ignoreCase = true) || it.equals("x-goog-api-key", ignoreCase = true)
            }
        ) {
            throw IllegalStateException("No API key for provider: ${model.provider}")
        }

        val normalized = collapseSystemMessages(context)
        val payload = buildRequestPayload(model, normalized, options)
        val envLookup: (String) -> String? = { key ->
            options.providerEnv?.get(key)?.takeIf { it.isNotBlank() } ?: getEnv(key)
        }
        val url = resolveEndpointUrl(model, envLookup)

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false
        var activeBlockType: String? = null // "text" | "thinking"
        var activeBlockIndex = -1
        var activeAcc: StreamingTextAccumulator? = null
        var callCounter = 0
        var latestUsage: Usage? = null
        var sawFinishReason = false
        val seenToolCallIds = HashSet<String>()

        suspend fun emitStartIfNeeded() {
            if (!started) {
                started = true
                stream.send(AssistantMessageEvent.Start(output))
            }
        }

        suspend fun closeActiveBlock() {
            if (activeBlockType == "text" && activeBlockIndex in blocks.indices) {
                val prev = blocks[activeBlockIndex] as TextContent
                val txt = activeAcc?.fullText() ?: prev.text
                blocks[activeBlockIndex] = prev.copy(text = txt)
                output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                stream.send(AssistantMessageEvent.TextEnd(activeBlockIndex, txt, output))
            } else if (activeBlockType == "thinking" && activeBlockIndex in blocks.indices) {
                val prev = blocks[activeBlockIndex] as ThinkingContent
                val th = activeAcc?.fullText() ?: prev.thinking
                blocks[activeBlockIndex] = prev.copy(thinking = th)
                output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                stream.send(AssistantMessageEvent.ThinkingEnd(activeBlockIndex, th, output))
            }
            activeBlockType = null
            activeBlockIndex = -1
            activeAcc = null
        }

        executeSsePost(httpClient, url, payload, headers, model, options) { sse ->
            val data = sse.data.trim()
            if (data.isEmpty()) return@executeSsePost
            val chunk = try {
                PikAiJson.parseToJsonElement(data).jsonObject
            } catch (_: Exception) {
                return@executeSsePost
            }

            val inBandError = chunk["error"]
            if (inBandError != null && inBandError !is JsonNull) {
                val errObj = inBandError as? JsonObject
                val errCode = (errObj?.get("code") as? JsonPrimitive)?.contentOrNull
                val errStatus = (errObj?.get("status") as? JsonPrimitive)?.contentOrNull
                val errMsg = (errObj?.get("message") as? JsonPrimitive)?.contentOrNull
                    ?: (inBandError as? JsonPrimitive)?.contentOrNull
                    ?: inBandError.toString()
                val label = listOfNotNull(errCode, errStatus).joinToString(" ").ifEmpty { null }
                val prefix = if (label != null) "Google API stream error ($label): " else "Google API stream error: "
                throw IllegalStateException(prefix + errMsg)
            }

            emitStartIfNeeded()

            chunk["responseId"]?.jsonPrimitive?.contentOrNull?.let { rid ->
                if (output.responseId == null) output = output.copy(responseId = rid)
            }

            (chunk["promptFeedback"] as? JsonObject)?.get("blockReason")?.jsonPrimitive?.contentOrNull?.let { reason ->
                throw IllegalStateException("Google prompt blocked: $reason")
            }

            val candidate = (chunk["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
            val parts = ((candidate?.get("content") as? JsonObject)?.get("parts") as? JsonArray)
            if (parts != null) {
                for (partElem in parts) {
                    val part = partElem as? JsonObject ?: continue
                    val text = part["text"]?.jsonPrimitive?.contentOrNull
                    val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
                    val thoughtSig = part["thoughtSignature"]?.jsonPrimitive?.contentOrNull

                    if (text != null) {
                        val targetType = if (isThought) "thinking" else "text"
                        if (activeBlockType != targetType) {
                            closeActiveBlock()
                            if (isThought) {
                                blocks.add(ThinkingContent("", thinkingSignature = thoughtSig))
                                activeBlockIndex = blocks.lastIndex
                                activeBlockType = "thinking"
                                activeAcc = StreamingTextAccumulator()
                                output = output.copy(content = blocks.toList())
                                stream.send(AssistantMessageEvent.ThinkingStart(activeBlockIndex, output))
                            } else {
                                blocks.add(TextContent("", textSignature = thoughtSig))
                                activeBlockIndex = blocks.lastIndex
                                activeBlockType = "text"
                                activeAcc = StreamingTextAccumulator()
                                output = output.copy(content = blocks.toList())
                                stream.send(AssistantMessageEvent.TextStart(activeBlockIndex, output))
                            }
                        }
                        val acc = activeAcc!!
                        acc.append(text)
                        val (snap, changed) = acc.previewSnapshot()
                        if (isThought) {
                            val prev = blocks[activeBlockIndex] as ThinkingContent
                            val nextSig = thoughtSig ?: prev.thinkingSignature
                            if (changed || nextSig != prev.thinkingSignature) {
                                blocks[activeBlockIndex] = prev.copy(
                                    thinking = snap,
                                    thinkingSignature = nextSig,
                                )
                                output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                            }
                            stream.send(AssistantMessageEvent.ThinkingDelta(activeBlockIndex, text, output))
                        } else {
                            val prev = blocks[activeBlockIndex] as TextContent
                            val nextSig = thoughtSig ?: prev.textSignature
                            if (changed || nextSig != prev.textSignature) {
                                blocks[activeBlockIndex] = prev.copy(
                                    text = snap,
                                    textSignature = nextSig,
                                )
                                output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                            }
                            stream.send(AssistantMessageEvent.TextDelta(activeBlockIndex, text, output))
                        }
                    }

                    val fnCall = part["functionCall"] as? JsonObject
                    if (text == null && fnCall == null && !thoughtSig.isNullOrEmpty()) {
                        // Standalone thoughtSignature part without text/functionCall: attach to active/last matching block
                        if (isThought) {
                            if (activeBlockType == "thinking" && activeBlockIndex in blocks.indices) {
                                val prev = blocks[activeBlockIndex] as ThinkingContent
                                blocks[activeBlockIndex] = prev.copy(thinkingSignature = thoughtSig)
                            } else {
                                closeActiveBlock()
                                blocks.add(ThinkingContent(thinking = "", thinkingSignature = thoughtSig))
                            }
                            output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                        } else if (activeBlockType == "text" && activeBlockIndex in blocks.indices) {
                            val prev = blocks[activeBlockIndex] as TextContent
                            blocks[activeBlockIndex] = prev.copy(textSignature = thoughtSig)
                            output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                        } else {
                            closeActiveBlock()
                            blocks.add(ThinkingContent(thinking = "", thinkingSignature = thoughtSig))
                            output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                        }
                    }
                    if (fnCall != null) {
                        closeActiveBlock()
                        val name = fnCall["name"]?.jsonPrimitive?.contentOrNull ?: ""
                        val providedId = fnCall["id"]?.jsonPrimitive?.contentOrNull
                        val duplicate = providedId != null && providedId in seenToolCallIds
                        val id = if (providedId.isNullOrEmpty() || duplicate) {
                            "${name}_${currentTimeMillis()}_${++callCounter}"
                        } else {
                            providedId
                        }
                        seenToolCallIds.add(id)
                        val args = (fnCall["args"] as? JsonObject) ?: JsonObject(emptyMap())
                        val tc = ToolCall(id = id, name = name, arguments = args, thoughtSignature = thoughtSig)
                        blocks.add(tc)
                        val idx = blocks.lastIndex
                        output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                        stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                        stream.send(AssistantMessageEvent.ToolCallDelta(idx, PikAiJson.encodeToString(args), output))
                        stream.send(AssistantMessageEvent.ToolCallEnd(idx, tc, output))
                    }
                }
            }

            candidate?.get("finishReason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { fr ->
                sawFinishReason = true
                var mapped = mapGoogleFinishReason(fr)
                if (mapped == StopReason.STOP && blocks.any { it is ToolCall }) {
                    mapped = StopReason.TOOL_USE
                }
                output = output.copy(rawStopReason = fr, stopReason = mapped, usage = latestUsage ?: output.usage)
            }

            (chunk["usageMetadata"] as? JsonObject)?.let { um ->
                val promptTokens = um["promptTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val cachedTokens = um["cachedContentTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val candTokens = um["candidatesTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val thoughtTokens = um["thoughtsTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val totalTokens = um["totalTokenCount"]?.jsonPrimitive?.longOrNull
                    ?: (promptTokens + candTokens + thoughtTokens)
                val raw = Usage(
                    input = (promptTokens - cachedTokens).coerceAtLeast(0L),
                    output = candTokens + thoughtTokens,
                    cacheRead = cachedTokens,
                    cacheWrite = 0L,
                    reasoning = thoughtTokens.takeIf { it > 0L },
                    totalTokens = totalTokens,
                )
                // Defer attaching usage until output is rebuilt (materialized snapshot / block end / Done)
                // so per-chunk usageMetadata does not defeat O(1) partial reference throttling.
                latestUsage = raw.copy(cost = calculateCost(model, raw))
            }
        }

        emitStartIfNeeded()
        closeActiveBlock()

        val prematureEof = !sawFinishReason && output.stopReason == StopReason.PENDING
        val finalReason = when {
            prematureEof -> StopReason.ERROR
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = output.copy(
            content = blocks.toList(),
            usage = latestUsage ?: output.usage,
            stopReason = finalReason,
            errorMessage = when {
                prematureEof && output.errorMessage == null ->
                    "Google API stream ended prematurely before completion (missing finishReason)"
                finalReason == StopReason.ERROR && output.errorMessage == null ->
                    "Google API terminated with finishReason=${output.rawStopReason ?: "ERROR"}"
                else -> output.errorMessage
            },
        )
        if (finalReason == StopReason.ERROR) {
            stream.send(AssistantMessageEvent.Error(finalReason, finalMsg))
        } else {
            stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
        }
        stream.end(finalMsg)
    }

    internal fun resolveEndpointUrl(
        model: Model,
        envLookup: (String) -> String? = ::getEnv,
    ): String {
        val modelId = model.id.trim()
        require(modelId.isNotEmpty() && ".." !in modelId && SAFE_MODEL_ID_REGEX.matches(modelId)) {
            "Invalid Google model id: ${model.id}"
        }
        val explicitBase = model.baseUrl.trim().trimEnd('/')
        val baseUrl = when {
            explicitBase.isNotEmpty() -> explicitBase
            api == KnownApi.GOOGLE_VERTEX || model.api == KnownApi.GOOGLE_VERTEX -> {
                val project = envLookup("GOOGLE_CLOUD_PROJECT")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: envLookup("GCLOUD_PROJECT")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException(
                        "Google Vertex AI requires model.baseUrl or GOOGLE_CLOUD_PROJECT environment variable",
                    )
                require(project != "." && ".." !in project && SAFE_VERTEX_PROJECT_REGEX.matches(project)) {
                    "Invalid GOOGLE_CLOUD_PROJECT identifier: $project"
                }
                val location = envLookup("GOOGLE_CLOUD_LOCATION")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "us-central1"
                require(SAFE_VERTEX_LOCATION_REGEX.matches(location)) {
                    "Invalid GOOGLE_CLOUD_LOCATION identifier: $location"
                }
                val host = if (location.equals("global", ignoreCase = true)) {
                    "https://aiplatform.googleapis.com"
                } else {
                    "https://$location-aiplatform.googleapis.com"
                }
                "$host/v1/projects/$project/locations/$location/publishers/google"
            }
            else -> "https://generativelanguage.googleapis.com/v1beta"
        }
        return "$baseUrl/models/$modelId:streamGenerateContent?alt=sse"
    }

    internal fun buildRequestPayload(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): JsonObject {
        val systemPrompt = getCurrentSystemPrompt(context.messages)
        val tools = getCurrentTools(context.messages)

        return buildJsonObject {
            if (systemPrompt.isNotEmpty()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", sanitizeSurrogates(systemPrompt)) })
                    })
                })
            }

            val transformed = transformMessages(withoutInitialSystemMessage(context.messages), model) { id, _, _ ->
                normalizeSafeToolCallId(id)
            }
            put("contents", JsonArray(convertContents(transformed, model)))

            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            for (tool in tools) {
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    val rewrittenParams = rewrittenToolSchemaCache.get(tool.parameters)
                                        ?: (rewriteConstAsEnumForGemini(tool.parameters) as JsonObject).also {
                                            rewrittenToolSchemaCache.put(tool.parameters, it)
                                        }
                                    put("parametersJsonSchema", rewrittenParams)
                                })
                            }
                        })
                    })
                })
                val mode = when (options.toolChoice) {
                    ToolChoice.AUTO -> "AUTO"
                    ToolChoice.NONE -> "NONE"
                    null -> null
                }
                if (mode != null) {
                    put("toolConfig", buildJsonObject {
                        put("functionCallingConfig", buildJsonObject { put("mode", mode) })
                    })
                }
            }

            val genConfig = buildJsonObject {
                options.temperature?.let { put("temperature", it) }
                (options.maxTokens ?: model.maxTokens.takeIf { it > 0 })?.let { put("maxOutputTokens", it) }
                val reasoning = options.reasoning
                if (model.reasoning && reasoning != null) {
                    val useLevel = usesGoogleThinkingLevel(model)
                    val isGemini25Pro = model.id.contains("2.5-pro", ignoreCase = true)
                    if (useLevel) {
                        if (reasoning != ThinkingLevel.OFF) {
                            val level = resolveGoogleThinkingLevel(model, reasoning)
                            if (level != null) {
                                put("thinkingConfig", buildJsonObject {
                                    put("includeThoughts", true)
                                    put("thinkingLevel", level)
                                })
                            }
                        }
                    } else if (reasoning != ThinkingLevel.OFF || !isGemini25Pro) {
                        val budget = when (reasoning) {
                            ThinkingLevel.OFF -> 0
                            ThinkingLevel.MINIMAL -> options.thinkingBudgets?.minimal ?: 1024
                            ThinkingLevel.LOW -> options.thinkingBudgets?.low ?: 2048
                            ThinkingLevel.MEDIUM -> options.thinkingBudgets?.medium ?: 8192
                            ThinkingLevel.HIGH -> options.thinkingBudgets?.high ?: 16384
                            ThinkingLevel.XHIGH, ThinkingLevel.MAX -> options.thinkingBudgets?.high ?: 24576
                        }
                        put("thinkingConfig", buildJsonObject {
                            put("includeThoughts", budget > 0)
                            put("thinkingBudget", budget)
                        })
                    }
                }
            }
            if (genConfig.isNotEmpty()) {
                put("generationConfig", genConfig)
            }
        }
    }

    private fun convertContents(messages: List<Message>, model: Model): List<JsonObject> {
        val rawTurns = mutableListOf<Triple<String, MutableList<JsonObject>, Boolean>>()
        fun addTurn(role: String, parts: List<JsonObject>, allowMerge: Boolean = true, mergeable: Boolean = true) {
            if (parts.isEmpty()) return
            val last = rawTurns.lastOrNull()
            if (allowMerge && last != null && last.first == role && last.third) {
                last.second.addAll(parts)
            } else {
                rawTurns.add(Triple(role, parts.toMutableList(), mergeable))
            }
        }

        val multimodalFnResponse = supportsMultimodalFunctionResponse(model.id)
        var i = 0
        while (i < messages.size) {
            when (val msg = messages[i]) {
                is UserMessage -> {
                    val parts = mutableListOf<JsonObject>()
                    for (b in msg.content) {
                        when (b) {
                            is TextContent -> parts.add(buildJsonObject { put("text", sanitizeSurrogates(b.text)) })
                            is ImageContent -> parts.add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", b.mimeType)
                                    put("data", b.data)
                                })
                            })
                            else -> Unit
                        }
                    }
                    if (parts.isEmpty()) {
                        parts.add(buildJsonObject { put("text", "") })
                    }
                    addTurn("user", parts)
                    i++
                }
                is AssistantMessage -> {
                    val parts = mutableListOf<JsonObject>()
                    for (b in msg.content) {
                        when (b) {
                            is TextContent -> if (b.text.isNotEmpty() || !b.textSignature.isNullOrEmpty()) {
                                parts.add(buildJsonObject {
                                    put("text", sanitizeSurrogates(b.text))
                                    b.textSignature?.let { put("thoughtSignature", it) }
                                })
                            }
                            is ThinkingContent -> if (b.thinking.isNotEmpty() || !b.thinkingSignature.isNullOrEmpty()) {
                                parts.add(buildJsonObject {
                                    put("text", sanitizeSurrogates(b.thinking))
                                    put("thought", true)
                                    b.thinkingSignature?.let { put("thoughtSignature", it) }
                                })
                            }
                            is ToolCall -> parts.add(buildJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("id", b.id)
                                    put("name", b.name)
                                    put("args", b.arguments)
                                })
                                b.thoughtSignature?.let { put("thoughtSignature", it) }
                            })
                            else -> Unit
                        }
                    }
                    addTurn("model", parts)
                    i++
                }
                is ToolResultMessage -> {
                    val trailingImages = mutableListOf<ImageContent>()
                    val parts = mutableListOf<JsonObject>()
                    while (i < messages.size && messages[i] is ToolResultMessage) {
                        val tr = messages[i] as ToolResultMessage
                        val images = tr.content.filterIsInstance<ImageContent>()
                        val text = contentText(tr.content).ifEmpty {
                            if (images.isNotEmpty()) "(see attached image)" else "(no output)"
                        }
                        parts.add(buildJsonObject {
                            put("functionResponse", buildJsonObject {
                                put("id", tr.toolCallId)
                                put("name", tr.toolName)
                                put("response", buildJsonObject {
                                    if (tr.isError) put("error", sanitizeSurrogates(text))
                                    else put("output", sanitizeSurrogates(text))
                                })
                                if (images.isNotEmpty() && multimodalFnResponse) {
                                    put("parts", buildJsonArray {
                                        for (img in images) {
                                            add(buildJsonObject {
                                                put("inlineData", buildJsonObject {
                                                    put("mimeType", img.mimeType)
                                                    put("data", img.data)
                                                })
                                            })
                                        }
                                    })
                                }
                            })
                        })
                        if (images.isNotEmpty() && !multimodalFnResponse) {
                            trailingImages += images
                        }
                        i++
                    }
                    addTurn("user", parts, allowMerge = false, mergeable = false)
                    if (trailingImages.isNotEmpty()) {
                        val imageParts = mutableListOf<JsonObject>()
                        imageParts.add(buildJsonObject { put("text", "Tool result image:") })
                        for (img in trailingImages) {
                            imageParts.add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", img.mimeType)
                                    put("data", img.data)
                                })
                            })
                        }
                        addTurn("user", imageParts, allowMerge = false, mergeable = false)
                    }
                }
                else -> i++
            }
        }
        return rawTurns.map { (role, parts, _) ->
            buildJsonObject {
                put("role", role)
                put("parts", JsonArray(parts))
            }
        }
    }

    private fun mapGoogleFinishReason(reason: String): StopReason = when (reason) {
        "STOP" -> StopReason.STOP
        "MAX_TOKENS" -> StopReason.LENGTH
        "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "MALFORMED_FUNCTION_CALL",
        "SPII", "IMAGE_SAFETY", "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS",
        -> StopReason.ERROR
        else -> StopReason.STOP
    }
}

private val SAFE_VERTEX_LOCATION_REGEX = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")
private val SAFE_VERTEX_PROJECT_REGEX = Regex("^[a-zA-Z0-9._:-]+$")
private val SAFE_MODEL_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]*$")
private val GEMINI_MAJOR_VERSION_REGEX = Regex("""gemini(?:-live)?-(\d+)""", RegexOption.IGNORE_CASE)
private val GEMINI_3_LEVEL_REGEX = Regex("""gemini-3(?:\.\d+)?-(?:pro|flash)""", RegexOption.IGNORE_CASE)
private val GEMMA_4_REGEX = Regex("""gemma-?4""", RegexOption.IGNORE_CASE)

/**
 * Whether this model uses Gemini's discrete `thinkingLevel` control instead of token-based `thinkingBudget`.
 * Mirrors TS `usesGoogleThinkingLevel`: checks `compat.thinkingConfig`, then explicit `thinkingLevelMap`,
 * then model ID (Gemini 3 Pro/Flash, Gemini 4+, Gemini Helium, Gemma 4, rolling flash aliases).
 */
internal fun usesGoogleThinkingLevel(model: Model): Boolean {
    model.compat?.thinkingConfig?.trim()?.takeIf { it.isNotEmpty() }?.let { fmt ->
        return fmt.equals("level", ignoreCase = true)
    }
    if (model.thinkingLevelMap != null) return true
    val id = model.id.lowercase()
    if (GEMINI_3_LEVEL_REGEX.containsMatchIn(id) || GEMMA_4_REGEX.containsMatchIn(id)) return true
    if (id.contains("gemini-helium") || id == "gemini-flash-latest" || id == "gemini-flash-lite-latest") return true
    val major = GEMINI_MAJOR_VERSION_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    return major >= 4
}

internal fun resolveGoogleThinkingLevel(model: Model, level: ThinkingLevel): String? {
    val clamped = clampThinkingLevel(model, level)
    if (clamped == ThinkingLevel.OFF) return null
    val mapped = model.thinkingLevelMap?.get(clamped)?.trim()?.takeIf { it.isNotEmpty() }
    if (mapped != null) return mapped.uppercase()
    return when (clamped) {
        ThinkingLevel.MINIMAL -> "MINIMAL"
        ThinkingLevel.LOW -> "LOW"
        ThinkingLevel.MEDIUM -> "MEDIUM"
        ThinkingLevel.HIGH -> "HIGH"
        ThinkingLevel.XHIGH -> "XHIGH"
        ThinkingLevel.MAX -> "HIGH"
        ThinkingLevel.OFF -> null
    }
}

/**
 * Gemini 3+ supports multimodal `functionResponse.parts` natively; Gemini 2.x and older require
 * tool-result images to be sent in a follow-up `role: "user"` turn.
 */
internal fun supportsMultimodalFunctionResponse(modelId: String): Boolean {
    val match = GEMINI_MAJOR_VERSION_REGEX.find(modelId) ?: return true
    val major = match.groupValues[1].toIntOrNull() ?: return true
    return major >= 3
}
