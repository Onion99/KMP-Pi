package dev.pik.ai.api

import com.google.auth.oauth2.GoogleCredentials
import com.google.genai.Client
import com.google.genai.errors.ApiException
import com.google.genai.types.ClientOptions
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
import com.google.genai.types.HttpRetryOptions
import com.google.genai.types.Part
import com.google.genai.types.ThinkingConfig
import com.google.genai.types.ToolConfig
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
import dev.pik.ai.util.ProviderHttpException
import dev.pik.ai.util.StreamingTextAccumulator
import dev.pik.ai.util.buildEnvProxySelector
import dev.pik.ai.util.collapseSystemMessages
import dev.pik.ai.util.contentText
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentSystemPrompt
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getEnv
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.parseRetryAfterHeaders
import dev.pik.ai.util.parseShouldRetryHeader
import dev.pik.ai.util.rewriteConstAsEnumForGemini
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.withoutInitialSystemMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import okhttp3.ConnectionPool
import java.io.FileInputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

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
    private val sharedConnectionPool: ConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)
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

        withContext(Dispatchers.IO) {
            val lease = acquireGoogleGenAiClient(model, options)
            try {
                withCancelableOkHttpStream(
                    maxRetries = (options.maxRetries ?: 2).coerceAtLeast(0),
                    maxRetryDelayMs = options.maxRetryDelayMs ?: 60_000L,
                    headerTimeoutMs = options.timeoutMs?.takeIf { it > 0L },
                    translateOpenError = ::translateGoogleGenAiException,
                    open = { lease.client.models.generateContentStream(model.id, contents, config) },
                ) { responseStream ->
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
                                    if (text == null && fnCall == null && thoughtSig != null) {
                                        val expectedType = if (isThought) "thinking" else "text"
                                        if (activeBlockIndex in blocks.indices && activeBlockType == expectedType) {
                                            when (val cur = blocks[activeBlockIndex]) {
                                                is ThinkingContent -> {
                                                    blocks[activeBlockIndex] = cur.copy(thinkingSignature = thoughtSig)
                                                    output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                                                }
                                                is TextContent -> {
                                                    blocks[activeBlockIndex] = cur.copy(textSignature = thoughtSig)
                                                    output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                                                }
                                                else -> Unit
                                            }
                                        } else {
                                            closeActiveBlock()
                                            val block: ContentBlock = if (isThought) {
                                                ThinkingContent("", thinkingSignature = thoughtSig)
                                            } else {
                                                TextContent("", textSignature = thoughtSig)
                                            }
                                            blocks.add(block)
                                            val idx = blocks.lastIndex
                                            output = output.copy(content = blocks.toList(), usage = latestUsage ?: output.usage)
                                            if (isThought) {
                                                stream.send(AssistantMessageEvent.ThinkingStart(idx, output))
                                                stream.send(AssistantMessageEvent.ThinkingEnd(idx, "", output))
                                            } else {
                                                stream.send(AssistantMessageEvent.TextStart(idx, output))
                                                stream.send(AssistantMessageEvent.TextEnd(idx, "", output))
                                            }
                                        }
                                    }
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
                                        stream.send(AssistantMessageEvent.ToolCallDelta(idx, PikAiJson.encodeToString(argsJson), output))
                                        stream.send(AssistantMessageEvent.ToolCallEnd(idx, tc, output))
                                    }
                                }
                            }

                            candidate?.finishReason()?.ifPresent { fr ->
                                val rawFr = fr.toString()
                                if (rawFr.isNotBlank()) {
                                    sawFinishReason = true
                                }
                                var mapped = mapFinishReason(fr)
                                if (mapped == StopReason.STOP && blocks.any { it is ToolCall }) {
                                    mapped = StopReason.TOOL_USE
                                }
                                output = output.copy(rawStopReason = rawFr, stopReason = mapped, usage = latestUsage ?: output.usage)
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

        val prematureEof = !sawFinishReason && output.stopReason == StopReason.PENDING
        val finalReason = when {
            prematureEof -> StopReason.ERROR
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val errMsg = when {
            prematureEof && output.errorMessage == null ->
                "Google GenAI stream ended prematurely before completion (missing finishReason)"
            finalReason == StopReason.ERROR && output.errorMessage == null ->
                "Google GenAI stream terminated with finishReason=${output.rawStopReason ?: "ERROR"}"
            else -> output.errorMessage
        }
        val finalMsg = output.copy(
            content = blocks.toList(),
            usage = latestUsage ?: output.usage,
            stopReason = finalReason,
            errorMessage = errMsg,
        )
        if (finalReason == StopReason.ERROR) {
            stream.send(AssistantMessageEvent.Error(finalReason, finalMsg))
        } else {
            stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
        }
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
                        "Vertex AI requires GOOGLE_CLOUD_API_KEY or GOOGLE_CLOUD_PROJECT + GOOGLE_CLOUD_LOCATION. Run `pik auth login google-vertex`.",
                    )
                }
                credsPath = (
                    env["GOOGLE_APPLICATION_CREDENTIALS"]?.takeIf { it.isNotBlank() }
                        ?: getEnv("GOOGLE_APPLICATION_CREDENTIALS")?.takeIf { it.isNotBlank() }
                    )?.let(::expandGoogleCredsHomePath)
            }
        } else {
            val effectiveHeaders = mergeRequestHeaders(
                defaults = emptyMap(),
                modelHeaders = model.headers,
                optionHeaders = options.headers,
            )
            val headerApiKey = effectiveHeaders.entries
                .firstOrNull { it.key.equals("x-goog-api-key", ignoreCase = true) }
                ?.value?.takeIf { it.isNotBlank() }
            val hasBearerHeader = effectiveHeaders.entries
                .any { it.key.equals("authorization", ignoreCase = true) && it.value.isNotBlank() }
            effectiveKey = apiKey?.takeIf { it.isNotBlank() } ?: headerApiKey
            if (effectiveKey == null && !hasBearerHeader) {
                throw IllegalStateException("No API key for provider: ${model.provider}. Run `pik auth login google` or set GEMINI_API_KEY.")
            }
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
            val httpBuilder = okhttp3.OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(java.time.Duration.ofSeconds(30))
                .readTimeout(java.time.Duration.ZERO)
                .writeTimeout(java.time.Duration.ZERO)
                .callTimeout(java.time.Duration.ZERO)
                .connectionPool(sharedConnectionPool)
                .addInterceptor(okHttpCancellationInterceptor)
            buildEnvProxySelector()?.let { httpBuilder.proxySelector(it) }
            val cancelableHttpClient = httpBuilder.build()
            val builder = Client.builder()
                .clientOptions(
                    ClientOptions.builder()
                        .customHttpClient(cancelableHttpClient)
                        .build(),
                )
            // Disable the SDK's hardcoded 5-attempt synchronous Thread.sleep retry interceptor so
            // retries respect options.maxRetries/maxRetryDelayMs/Retry-After via cancellable withProviderRetry.
            val httpOptionsBuilder = HttpOptions.builder()
                .retryOptions(HttpRetryOptions.builder().attempts(1).build())
            if (rootBase != null) {
                httpOptionsBuilder.baseUrl(rootBase)
                if (version != null) httpOptionsBuilder.apiVersion(version)
            }
            builder.httpOptions(httpOptionsBuilder.build())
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
                if (effectiveKey != null) {
                    builder.apiKey(effectiveKey)
                } else {
                    // Bearer-only custom gateway auth without x-goog-api-key: avoid sending bogus key value
                    builder.apiKey("")
                }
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
            val useLevel = usesGoogleThinkingLevel(model)
            val isGemini25Pro = model.id.contains("2.5-pro", ignoreCase = true)
            if (useLevel) {
                if (reasoning != ThinkingLevel.OFF) {
                    val level = resolveGoogleThinkingLevel(model, reasoning)
                    if (level != null) {
                        builder.thinkingConfig(
                            ThinkingConfig.builder()
                                .includeThoughts(true)
                                .thinkingLevel(level)
                                .build(),
                        )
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
                builder.thinkingConfig(
                    ThinkingConfig.builder()
                        .includeThoughts(budget > 0)
                        .thinkingBudget(budget)
                        .build(),
                )
            }
        }

        // Apply per-request headers on GenerateContentConfig so varying headers never thrash the
        // pooled SDK Client. Header-only timeouts are enforced by withCancelableOkHttpStream rather
        // than HttpOptions.timeout() (which sets a full-stream readTimeout + X-Server-Timeout header).
        val mergedHeaders = mergeRequestHeaders(
            defaults = emptyMap(),
            modelHeaders = model.headers,
            optionHeaders = options.headers,
        )
        if (mergedHeaders.isNotEmpty()) {
            builder.httpOptions(HttpOptions.builder().headers(mergedHeaders).build())
        }

        return builder.build()
    }

    private val decodedImageCache = dev.pik.ai.util.IdentityCache<String, ByteArray>(maxEntries = 32)

    private fun decodeBase64Safe(data: String): ByteArray {
        decodedImageCache.get(data)?.let { return it }
        val bytes = try {
            Base64.getMimeDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            ByteArray(0)
        }
        // Only cache reasonably sized images (<= 8 MB) so weak entries stay bounded
        if (bytes.isNotEmpty() && bytes.size <= 8 * 1024 * 1024) {
            decodedImageCache.put(data, bytes)
        }
        return bytes
    }

    internal fun convertContents(messages: List<Message>, model: Model): List<Content> {
        // Track (role, isFunctionResponseTurn, parts) so plain consecutive same-role turns merge cleanly
        // without mixing functionResponse parts with trailing user text/image turns (which Gemini 2.5 rejects).
        val grouped = mutableListOf<Triple<String, Boolean, MutableList<Part>>>()
        fun appendRoleParts(role: String, parts: List<Part>, isFnResponse: Boolean = false) {
            if (parts.isEmpty()) return
            val last = grouped.lastOrNull()
            if (last != null && last.first == role && last.second == isFnResponse) {
                last.third.addAll(parts)
            } else {
                grouped.add(Triple(role, isFnResponse, parts.toMutableList()))
            }
        }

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
                                decodeBase64Safe(b.data),
                                b.mimeType,
                            )
                            else -> Unit
                        }
                    }
                    if (parts.isEmpty()) parts += Part.fromText("")
                    appendRoleParts("user", parts, isFnResponse = false)
                    i++
                }
                is AssistantMessage -> {
                    val parts = mutableListOf<Part>()
                    for (b in msg.content) {
                        when (b) {
                            is TextContent -> {
                                val sig = decodeSignatureBytes(b.textSignature)
                                if (b.text.isNotEmpty() || sig != null) {
                                    val pb = Part.builder()
                                    if (b.text.isNotEmpty()) pb.text(sanitizeSurrogates(b.text))
                                    if (sig != null) pb.thoughtSignature(sig)
                                    parts += pb.build()
                                }
                            }
                            is ThinkingContent -> {
                                val sig = decodeSignatureBytes(b.thinkingSignature)
                                if (b.thinking.isNotEmpty() || sig != null) {
                                    val pb = Part.builder().thought(true)
                                    if (b.thinking.isNotEmpty()) pb.text(sanitizeSurrogates(b.thinking))
                                    if (sig != null) pb.thoughtSignature(sig)
                                    parts += pb.build()
                                }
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
                    appendRoleParts("model", parts)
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
                                            .data(decodeBase64Safe(img.data))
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
                    appendRoleParts("user", parts, isFnResponse = true)
                    if (trailingImages.isNotEmpty()) {
                        val imageParts = mutableListOf<Part>()
                        imageParts += Part.fromText("Tool result image:")
                        for (img in trailingImages) {
                            imageParts += Part.fromBytes(
                                decodeBase64Safe(img.data),
                                img.mimeType,
                            )
                        }
                        appendRoleParts("user", imageParts)
                    }
                }
                else -> i++
            }
        }
        return grouped.map { (role, _, parts) -> Content.builder().role(role).parts(parts).build() }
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

internal fun expandGoogleCredsHomePath(path: String): String {
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return path
    val sep = java.io.File.separator
    return when {
        path == "~" -> home
        path.startsWith("~/") || path.startsWith("~\\") -> home.trimEnd('/', '\\') + sep + path.substring(2)
        else -> path
    }
}

private fun translateGoogleGenAiException(t: Throwable): Throwable {
    val apiEx = t as? ApiException ?: return t
    val status = apiEx.code()
    if (status <= 0) return t
    val hdrs = activeOkHttpCanceller.get()?.lastErrorResponseHeaders.orEmpty()
    val retryAfterMs = parseRetryAfterHeaders(hdrs)
    val shouldRetry = parseShouldRetryHeader(hdrs)
    return ProviderHttpException(
        statusCode = status,
        responseBody = apiEx.message ?: "",
        retryAfterMs = retryAfterMs,
        message = apiEx.message ?: "Google GenAI API error ($status)",
        shouldRetryOverride = shouldRetry,
    )
}
