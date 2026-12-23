package dev.pi.ai.api

import com.google.auth.oauth2.GoogleCredentials
import com.google.genai.Client
import com.google.genai.types.Content
import com.google.genai.types.FinishReason
import com.google.genai.types.FunctionCall
import com.google.genai.types.FunctionCallingConfig
import com.google.genai.types.FunctionCallingConfigMode
import com.google.genai.types.FunctionDeclaration
import com.google.genai.types.FunctionResponse
import com.google.genai.types.FunctionResponseBlob
import com.google.genai.types.FunctionResponsePart
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.HttpOptions
import com.google.genai.types.Part
import com.google.genai.types.ThinkingConfig
import com.google.genai.types.ToolConfig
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
import dev.pi.ai.stream.AssistantMessageEvent
import dev.pi.ai.stream.AssistantMessageEventStream
import dev.pi.ai.util.IdentityCache
import dev.pi.ai.util.StreamingTextAccumulator
import dev.pi.ai.util.collapseSystemMessages
import dev.pi.ai.util.contentText
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.getCurrentSystemPrompt
import dev.pi.ai.util.getCurrentTools
import dev.pi.ai.util.getEnv
import dev.pi.ai.util.normalizeSafeToolCallId
import dev.pi.ai.util.rewriteConstAsEnumForGemini
import dev.pi.ai.util.sanitizeSurrogates
import dev.pi.ai.util.transformMessages
import dev.pi.ai.util.withoutInitialSystemMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.io.FileInputStream
import java.util.Base64

/**
 * Official Google GenAI Java SDK (`com.google.genai:google-genai`) streaming adapter.
 * Supports both Gemini Developer API (`google-generative-ai`) and Vertex AI (`google-vertex`).
 */
public class GoogleGenAiSdkApi(
    override val api: String,
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    private val isVertex: Boolean = api == KnownApi.GOOGLE_VERTEX
    private val googleToolSchemaCache: IdentityCache<JsonObject, Any> = IdentityCache(256)
    internal val clientPool: SdkClientPool<GoogleClientKey, Client> =
        SdkClientPool(maxEntries = 16) { it.close() }

    override fun close() {
        clientPool.closeAll()
    }

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val normalized = collapseSystemMessages(context)
        val transformed = transformMessages(withoutInitialSystemMessage(normalized.messages), model) { id, _, _ ->
            normalizeSafeToolCallId(id)
        }
        val contents = convertContents(transformed, model)
        val config = buildGenerateContentConfig(model, normalized, options)

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false
        var activeBlockType: String? = null
        var activeBlockIndex = -1
        var activeAcc: StreamingTextAccumulator? = null
        var callCounter = 0
        var latestUsage: Usage? = null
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

        withContext(Dispatchers.IO) {
            val lease = acquireGoogleGenAiClient(model, options)
            try {
                withCloseOnCancel(lease.client.models.generateContentStream(model.id, contents, config)) { responseStream ->
                    for (chunk in responseStream) {
                        ensureActive()
                        emitStartIfNeeded()

                            chunk.responseId().ifPresent { rid ->
                                if (output.responseId == null && rid.isNotEmpty()) {
                                    output = output.copy(responseId = rid)
                                }
                            }
                            chunk.modelVersion().ifPresent { mv ->
                                if (output.responseModel == null && mv.isNotEmpty()) {
                                    output = output.copy(responseModel = mv)
                                }
                            }

                            chunk.promptFeedback().ifPresent { fb ->
                                fb.blockReason().ifPresent { reason ->
                                    throw IllegalStateException("Google prompt blocked: ${reason.toString()}")
                                }
                            }

                            val candidate = chunk.candidates().orElse(null)?.firstOrNull()
                            val parts = candidate?.content()?.flatMap { it.parts() }?.orElse(null)
                            if (parts != null) {
                                for (part in parts) {
                                    val text = part.text().orElse(null)
                                    val isThought = part.thought().orElse(false)
                                    val thoughtSig = part.thoughtSignature()
                                        .map { Base64.getEncoder().encodeToString(it) }
                                        .orElse(null)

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

                                    val fnCall = part.functionCall().orElse(null)
                                    if (fnCall != null) {
                                        closeActiveBlock()
                                        val name = fnCall.name().orElse("")
                                        val providedId = fnCall.id().orElse(null)
                                        val duplicate = providedId != null && providedId in seenToolCallIds
                                        val id = if (providedId.isNullOrEmpty() || duplicate) {
                                            "${name}_${currentTimeMillis()}_${++callCounter}"
                                        } else {
                                            providedId
                                        }
                                        seenToolCallIds.add(id)
                                        val argsMap = fnCall.args().orElse(emptyMap())
                                        val argsJson = anyToJsonElement(argsMap) as? JsonObject ?: JsonObject(emptyMap())
                                        val tc = ToolCall(
                                            id = id,
                                            name = name,
                                            arguments = argsJson,
                                            thoughtSignature = thoughtSig,
                                        )
                                        blocks.add(tc)
                                        val idx = blocks.lastIndex
                                        output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                                        stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                                        stream.send(AssistantMessageEvent.ToolCallDelta(idx, PiAiJson.encodeToString(argsJson), output))
                                        stream.send(AssistantMessageEvent.ToolCallEnd(idx, tc, output))
                                    }
                                }
                            }

                            candidate?.finishReason()?.ifPresent { fr ->
                                var mapped = mapFinishReason(fr)
                                if (mapped == StopReason.STOP && blocks.any { it is ToolCall }) {
                                    mapped = StopReason.TOOL_USE
                                }
                                output = output.copy(rawStopReason = fr.toString(), stopReason = mapped, usage = latestUsage ?: output.usage)
                            }

                            chunk.usageMetadata().ifPresent { um ->
                                val promptTokens = um.promptTokenCount().orElse(0).toLong()
                                val cachedTokens = um.cachedContentTokenCount().orElse(0).toLong()
                                val candTokens = um.candidatesTokenCount().orElse(0).toLong()
                                val thoughtTokens = um.thoughtsTokenCount().orElse(0).toLong()
                                val totalTokens = um.totalTokenCount().orElse(0).toLong()
                                    .takeIf { it > 0L } ?: (promptTokens + candTokens + thoughtTokens)
                                val raw = Usage(
                                    input = (promptTokens - cachedTokens).coerceAtLeast(0L),
                                    output = candTokens + thoughtTokens,
                                    cacheRead = cachedTokens,
                                    cacheWrite = 0L,
                                    reasoning = thoughtTokens.takeIf { it > 0L },
                                    totalTokens = totalTokens,
                                )
                                latestUsage = raw.copy(cost = calculateCost(model, raw))
                            }
                    }
                }
            } finally {
                clientPool.release(lease)
            }
        }

        emitStartIfNeeded()
        closeActiveBlock()

        val finalReason = when {
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = output.copy(
            content = blocks.toList(),
            usage = latestUsage ?: output.usage,
            stopReason = finalReason,
        )
        stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
        stream.end(finalMsg)
    }

    internal data class GoogleClientKey(
        val isVertex: Boolean,
        val baseUrl: String?,
        val apiVersion: String?,
        val apiKey: String?,
        val project: String?,
        val location: String?,
        val credsPath: String?,
    )

    private fun acquireGoogleGenAiClient(model: Model, options: SimpleStreamOptions): SdkClientPool.Lease<Client> {
        val apiKey = resolveApiKey(model, options)
        val (rootBase, version) = if (model.baseUrl.isNotBlank()) {
            splitBaseUrlAndVersion(model.baseUrl)
        } else {
            null to null
        }

        val env = options.providerEnv.orEmpty()
        var effectiveKey: String? = null
        var project: String? = null
        var location: String? = null
        var credsPath: String? = null

        if (isVertex) {
            val vertexApiKey = apiKey
                ?: env["GOOGLE_CLOUD_API_KEY"]?.takeIf { it.isNotBlank() }
                ?: getEnv("GOOGLE_CLOUD_API_KEY")?.takeIf { it.isNotBlank() }
            if (vertexApiKey != null) {
                effectiveKey = vertexApiKey
            } else {
                project = env["GOOGLE_CLOUD_PROJECT"]?.takeIf { it.isNotBlank() }
                    ?: env["GCLOUD_PROJECT"]?.takeIf { it.isNotBlank() }
                    ?: getEnv("GOOGLE_CLOUD_PROJECT")?.takeIf { it.isNotBlank() }
                    ?: getEnv("GCLOUD_PROJECT")?.takeIf { it.isNotBlank() }
                location = env["GOOGLE_CLOUD_LOCATION"]?.takeIf { it.isNotBlank() }
                    ?: getEnv("GOOGLE_CLOUD_LOCATION")?.takeIf { it.isNotBlank() }
                if (project == null || location == null) {
                    throw IllegalStateException(
                        "Vertex AI requires GOOGLE_CLOUD_API_KEY or GOOGLE_CLOUD_PROJECT + GOOGLE_CLOUD_LOCATION. Run `pi auth login google-vertex`.",
                    )
                }
                credsPath = env["GOOGLE_APPLICATION_CREDENTIALS"]?.takeIf { it.isNotBlank() }
                    ?: getEnv("GOOGLE_APPLICATION_CREDENTIALS")?.takeIf { it.isNotBlank() }
            }
        } else {
            if (apiKey.isNullOrBlank()) {
                throw IllegalStateException("No API key for provider: ${model.provider}. Run `pi auth login google` or set GEMINI_API_KEY.")
            }
            effectiveKey = apiKey
        }

        val key = GoogleClientKey(
            isVertex = isVertex,
            baseUrl = rootBase,
            apiVersion = version,
            apiKey = effectiveKey,
            project = project,
            location = location,
            credsPath = credsPath,
        )

        return clientPool.acquire(key) {
            val builder = Client.builder()
            if (rootBase != null) {
                val httpOptionsBuilder = HttpOptions.builder().baseUrl(rootBase)
                if (version != null) httpOptionsBuilder.apiVersion(version)
                builder.httpOptions(httpOptionsBuilder.build())
            }
            if (isVertex) {
                builder.vertexAI(true)
                if (effectiveKey != null) {
                    builder.apiKey(effectiveKey)
                } else {
                    builder.project(project!!).location(location!!)
                    if (credsPath != null) {
                        val creds = FileInputStream(credsPath).use { GoogleCredentials.fromStream(it) }
                            .createScoped(listOf("https://www.googleapis.com/auth/cloud-platform"))
                        builder.credentials(creds)
                    }
                }
            } else {
                builder.apiKey(effectiveKey!!)
            }
            builder.build()
        }
    }

    private fun buildGenerateContentConfig(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): GenerateContentConfig {
        val builder = GenerateContentConfig.builder()

        val systemPrompt = getCurrentSystemPrompt(context.messages)
        if (systemPrompt.isNotEmpty()) {
            builder.systemInstruction(
                Content.builder()
                    .parts(listOf(Part.fromText(sanitizeSurrogates(systemPrompt))))
                    .build(),
            )
        }

        options.temperature?.let { builder.temperature(it.toFloat()) }
        (options.maxTokens ?: model.maxTokens.takeIf { it > 0 })?.let { builder.maxOutputTokens(it) }

        val tools = getCurrentTools(context.messages)
        if (tools.isNotEmpty()) {
            val declarations = tools.map { tool ->
                val schemaMap = googleToolSchemaCache.get(tool.parameters)
                    ?: (jsonElementToAny(rewriteConstAsEnumForGemini(tool.parameters)) ?: emptyMap<String, Any?>()).also {
                        googleToolSchemaCache.put(tool.parameters, it)
                    }
                FunctionDeclaration.builder()
                    .name(tool.name)
                    .description(tool.description)
                    .parametersJsonSchema(schemaMap)
                    .build()
            }
            builder.tools(
                listOf(
                    com.google.genai.types.Tool.builder()
                        .functionDeclarations(declarations)
                        .build(),
                ),
            )
            when (options.toolChoice) {
                ToolChoice.AUTO -> builder.toolConfig(
                    ToolConfig.builder()
                        .functionCallingConfig(
                            FunctionCallingConfig.builder()
                                .mode(FunctionCallingConfigMode.Known.AUTO)
                                .build(),
                        )
                        .build(),
                )
                ToolChoice.NONE -> builder.toolConfig(
                    ToolConfig.builder()
                        .functionCallingConfig(
                            FunctionCallingConfig.builder()
                                .mode(FunctionCallingConfigMode.Known.NONE)
                                .build(),
                        )
                        .build(),
                )
                null -> Unit
            }
        }

        val reasoning = options.reasoning
        if (model.reasoning && reasoning != null) {
            val isGemini25Pro = model.id.contains("2.5-pro", ignoreCase = true)
            if (reasoning != ThinkingLevel.OFF || !isGemini25Pro) {
                val budget = when (reasoning) {
                    ThinkingLevel.OFF -> 0
                    ThinkingLevel.MINIMAL -> options.thinkingBudgets?.minimal ?: 1024
                    ThinkingLevel.LOW -> options.thinkingBudgets?.low ?: 2048
                    ThinkingLevel.MEDIUM -> options.thinkingBudgets?.medium ?: 8192
                    ThinkingLevel.HIGH -> options.thinkingBudgets?.high ?: 16384
                    ThinkingLevel.XHIGH, ThinkingLevel.MAX -> options.thinkingBudgets?.high ?: 24576
                }
                builder.thinkingConfig(
                    ThinkingConfig.builder()
                        .includeThoughts(budget > 0)
                        .thinkingBudget(budget)
                        .build(),
                )
            }
        }

        // Apply per-request headers and timeout on GenerateContentConfig so varying headers/timeouts
        // never thrash the pooled SDK Client or its OkHttp connection pool.
        val mergedHeaders = mergeRequestHeaders(
            defaults = emptyMap(),
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        val timeoutMs = options.timeoutMs?.takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
        if (mergedHeaders.isNotEmpty() || timeoutMs != null) {
            val reqHttp = HttpOptions.builder()
            if (mergedHeaders.isNotEmpty()) reqHttp.headers(mergedHeaders)
            if (timeoutMs != null) reqHttp.timeout(timeoutMs)
            builder.httpOptions(reqHttp.build())
        }

        return builder.build()
    }

    internal fun convertContents(messages: List<Message>, model: Model): List<Content> {
        val out = mutableListOf<Content>()
        val multimodalFnResponse = supportsMultimodalFunctionResponse(model.id)
        var i = 0
        while (i < messages.size) {
            when (val msg = messages[i]) {
                is UserMessage -> {
                    val parts = mutableListOf<Part>()
                    for (b in msg.content) {
                        when (b) {
                            is TextContent -> parts += Part.fromText(sanitizeSurrogates(b.text))
                            is ImageContent -> parts += Part.fromBytes(
                                Base64.getDecoder().decode(b.data),
                                b.mimeType,
                            )
                            else -> Unit
                        }
                    }
                    out += Content.builder().role("user").parts(parts).build()
                    i++
                }
                is AssistantMessage -> {
                    val parts = mutableListOf<Part>()
                    for (b in msg.content) {
                        when (b) {
                            is TextContent -> if (b.text.isNotEmpty()) {
                                val pb = Part.builder().text(sanitizeSurrogates(b.text))
                                decodeSignatureBytes(b.textSignature)?.let { pb.thoughtSignature(it) }
                                parts += pb.build()
                            }
                            is ThinkingContent -> if (b.thinking.isNotEmpty()) {
                                val pb = Part.builder()
                                    .text(sanitizeSurrogates(b.thinking))
                                    .thought(true)
                                decodeSignatureBytes(b.thinkingSignature)?.let { pb.thoughtSignature(it) }
                                parts += pb.build()
                            }
                            is ToolCall -> {
                                @Suppress("UNCHECKED_CAST")
                                val argsMap = (jsonElementToAny(b.arguments) as? Map<String, Any>) ?: emptyMap()
                                val pb = Part.builder().functionCall(
                                    FunctionCall.builder()
                                        .id(b.id)
                                        .name(b.name)
                                        .args(argsMap)
                                        .build(),
                                )
                                decodeSignatureBytes(b.thoughtSignature)?.let { pb.thoughtSignature(it) }
                                parts += pb.build()
                            }
                            else -> Unit
                        }
                    }
                    if (parts.isNotEmpty()) {
                        out += Content.builder().role("model").parts(parts).build()
                    }
                    i++
                }
                is ToolResultMessage -> {
                    val parts = mutableListOf<Part>()
                    val trailingImages = mutableListOf<ImageContent>()
                    while (i < messages.size && messages[i] is ToolResultMessage) {
                        val tr = messages[i] as ToolResultMessage
                        val images = tr.content.filterIsInstance<ImageContent>()
                        val text = contentText(tr.content).ifEmpty {
                            if (images.isNotEmpty()) "(see attached image)" else "(no output)"
                        }
                        val respMap: Map<String, Any> = if (tr.isError) {
                            mapOf("error" to sanitizeSurrogates(text))
                        } else {
                            mapOf("output" to sanitizeSurrogates(text))
                        }
                        val fnRespBuilder = FunctionResponse.builder()
                            .id(tr.toolCallId)
                            .name(tr.toolName)
                            .response(respMap)
                        if (images.isNotEmpty() && multimodalFnResponse) {
                            val fnParts = images.map { img ->
                                FunctionResponsePart.builder()
                                    .inlineData(
                                        FunctionResponseBlob.builder()
                                            .mimeType(img.mimeType)
                                            .data(Base64.getDecoder().decode(img.data))
                                            .build(),
                                    )
                                    .build()
                            }
                            fnRespBuilder.parts(fnParts)
                        } else if (images.isNotEmpty()) {
                            trailingImages += images
                        }
                        parts += Part.builder()
                            .functionResponse(fnRespBuilder.build())
                            .build()
                        i++
                    }
                    out += Content.builder().role("user").parts(parts).build()
                    if (trailingImages.isNotEmpty()) {
                        val imageParts = mutableListOf<Part>()
                        imageParts += Part.fromText("Tool result image:")
                        for (img in trailingImages) {
                            imageParts += Part.fromBytes(
                                Base64.getDecoder().decode(img.data),
                                img.mimeType,
                            )
                        }
                        out += Content.builder().role("user").parts(imageParts).build()
                    }
                }
                else -> i++
            }
        }
        return out
    }

    private fun decodeSignatureBytes(signature: String?): ByteArray? {
        if (signature.isNullOrBlank()) return null
        return runCatching { Base64.getDecoder().decode(signature) }.getOrNull()
    }

    private fun mapFinishReason(reason: FinishReason): StopReason = when (reason.knownEnum()) {
        FinishReason.Known.STOP -> StopReason.STOP
        FinishReason.Known.MAX_TOKENS -> StopReason.LENGTH
        FinishReason.Known.SAFETY,
        FinishReason.Known.RECITATION,
        FinishReason.Known.BLOCKLIST,
        FinishReason.Known.PROHIBITED_CONTENT,
        FinishReason.Known.MALFORMED_FUNCTION_CALL,
        FinishReason.Known.SPII,
        FinishReason.Known.UNEXPECTED_TOOL_CALL,
        FinishReason.Known.TOO_MANY_TOOL_CALLS,
        FinishReason.Known.MISSING_THOUGHT_SIGNATURE,
        FinishReason.Known.MALFORMED_RESPONSE,
        -> StopReason.ERROR
        else -> StopReason.STOP
    }

    internal companion object {
        private val VERSION_REGEX = Regex("^(.*)/(v1beta1|v1beta|v1alpha|v1)$")

        internal fun splitBaseUrlAndVersion(baseUrl: String): Pair<String, String?> {
            val trimmed = baseUrl.trimEnd('/')
            val match = VERSION_REGEX.matchEntire(trimmed)
            return if (match != null) {
                match.groupValues[1] to match.groupValues[2]
            } else {
                trimmed to null
            }
        }
    }
}
