package dev.pik.ai.api

import com.openai.client.OpenAIClient
import com.openai.client.okhttp.OpenAIOkHttpClient
import com.openai.core.JsonValue
import com.openai.core.RequestOptions
import com.openai.models.FunctionDefinition
import com.openai.models.FunctionParameters
import com.openai.models.Reasoning
import com.openai.models.ReasoningEffort
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam
import com.openai.models.chat.completions.ChatCompletionChunk
import com.openai.models.chat.completions.ChatCompletionContentPart
import com.openai.models.chat.completions.ChatCompletionContentPartImage
import com.openai.models.chat.completions.ChatCompletionContentPartText
import com.openai.models.chat.completions.ChatCompletionCreateParams
import com.openai.models.chat.completions.ChatCompletionFunctionTool
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall
import com.openai.models.chat.completions.ChatCompletionStreamOptions
import com.openai.models.chat.completions.ChatCompletionToolChoiceOption
import com.openai.models.chat.completions.ChatCompletionToolMessageParam
import com.openai.models.chat.completions.ChatCompletionUserMessageParam
import com.openai.models.responses.EasyInputMessage
import com.openai.models.responses.FunctionTool
import com.openai.models.responses.ResponseCreateParams
import com.openai.models.responses.ResponseFunctionCallOutputItem
import com.openai.models.responses.ResponseFunctionToolCall
import com.openai.models.responses.ResponseIncludable
import com.openai.models.responses.ResponseInputContent
import com.openai.models.responses.ResponseInputImage
import com.openai.models.responses.ResponseInputImageContent
import com.openai.models.responses.ResponseInputItem
import com.openai.models.responses.ResponseInputText
import com.openai.models.responses.ResponseInputTextContent
import com.openai.models.responses.ResponseReasoningItem
import com.openai.models.responses.ToolChoiceOptions
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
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
import dev.pik.ai.util.StreamingToolJsonAccumulator
import dev.pik.ai.util.buildEnvProxySelector
import dev.pik.ai.util.collapseSystemMessages
import dev.pik.ai.util.contentText
import dev.pik.ai.util.getCurrentSystemPrompt
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getSystemMessageText
import dev.pik.ai.util.normalizeSafeToolCallId
import dev.pik.ai.util.parseRetryAfterHeaders
import dev.pik.ai.util.parseShouldRetryHeader
import dev.pik.ai.util.renderSystemMessageUpdate
import dev.pik.ai.util.resolveTranscript
import dev.pik.ai.util.sanitizeSurrogates
import dev.pik.ai.util.transformMessages
import dev.pik.ai.util.withProviderRetry
import dev.pik.ai.util.withoutInitialSystemMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Duration

/**
 * Official OpenAI Java SDK (`com.openai:openai-java`) adapter for Chat Completions (`openai-completions`).
 */
public class OpenAiSdkCompletionsApi(
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_COMPLETIONS
    internal val clientPool: SdkClientPool<OpenAiSdkClientKey, OpenAIClient> =
        SdkClientPool(maxEntries = 16) { it.close() }

    override fun close() {
        clientPool.closeAll()
    }

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val normalized = resolveTranscript(context, model.compat?.supportsMidConvoSystemMessages)
        val params = buildChatCompletionParams(model, normalized, options)
        val state = CompletionsStreamState(initial, stream)

        withContext(Dispatchers.IO) {
            val binding = acquireOpenAiSdkClient(clientPool, model, options)
            try {
                withCancelableOkHttpStream(
                    maxRetries = (options.maxRetries ?: 2).coerceAtLeast(0),
                    maxRetryDelayMs = options.maxRetryDelayMs ?: 60_000L,
                    headerTimeoutMs = options.timeoutMs?.takeIf { it > 0L },
                    translateOpenError = ::translateOpenAiServiceException,
                    open = {
                        binding.client.chat().completions().createStreaming(params, binding.requestOptions)
                    },
                ) { responseStream ->
                    val iter = responseStream.stream().iterator()
                    while (iter.hasNext()) {
                        ensureActive()
                        processChunk(iter.next(), model, state)
                    }
                }
            } finally {
                clientPool.release(binding.lease)
            }
        }

        state.emitStartIfNeeded()
        state.closeActiveBlock()

        for ((_, acc) in state.toolCallsByIndex) {
            val parsed = acc.argsAcc.finalize()
            val tc = ToolCall(
                id = acc.id,
                name = acc.name,
                arguments = parsed.arguments,
                argumentsError = parsed.argumentsError,
            )
            state.blocks[acc.contentIndex] = tc
            state.output = state.output.copy(content = state.blocks.toList())
            stream.send(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, state.output))
        }

        val prematureEof = !state.sawFinishReason && state.output.stopReason == StopReason.PENDING
        val finalReason = when {
            prematureEof -> StopReason.ERROR
            state.output.stopReason != StopReason.PENDING -> state.output.stopReason
            state.toolCallsByIndex.isNotEmpty() -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = state.output.copy(
            content = state.blocks.toList(),
            stopReason = finalReason,
            errorMessage = when {
                prematureEof && state.output.errorMessage == null ->
                    "OpenAI stream ended prematurely before completion (missing finish_reason)"
                finalReason == StopReason.ERROR && state.output.errorMessage == null ->
                    "OpenAI stream terminated with finish_reason=${state.output.rawStopReason ?: "error"}"
                else -> state.output.errorMessage
            },
        )
        if (finalReason == StopReason.ERROR) {
            stream.send(AssistantMessageEvent.Error(finalReason, finalMsg))
        } else {
            stream.send(AssistantMessageEvent.Done(finalReason, finalMsg))
        }
        stream.end(finalMsg)
    }

    private class CompletionsStreamState(
        var output: AssistantMessage,
        val stream: AssistantMessageEventStream,
    ) {
        val blocks: MutableList<ContentBlock> = mutableListOf()
        val toolCallsByIndex: LinkedHashMap<Int, ToolCallAccHolder> = LinkedHashMap()
        var started: Boolean = false
        var sawFinishReason: Boolean = false
        var activeBlockType: String? = null
        var activeBlockIndex: Int = -1
        var activeAcc: StreamingTextAccumulator? = null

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
                output = output.copy(content = blocks.toList())
                stream.send(AssistantMessageEvent.TextEnd(activeBlockIndex, txt, output))
            } else if (activeBlockType == "thinking" && activeBlockIndex in blocks.indices) {
                val prev = blocks[activeBlockIndex] as ThinkingContent
                val th = activeAcc?.fullText() ?: prev.thinking
                blocks[activeBlockIndex] = prev.copy(thinking = th)
                output = output.copy(content = blocks.toList())
                stream.send(AssistantMessageEvent.ThinkingEnd(activeBlockIndex, th, output))
            }
            activeBlockType = null
            activeBlockIndex = -1
            activeAcc = null
        }
    }

    private suspend fun processChunk(
        chunk: ChatCompletionChunk,
        model: Model,
        state: CompletionsStreamState,
    ) {
        val id = chunk.id().orElse("")
        if (id.isNotEmpty() && state.output.responseId == null) {
            state.output = state.output.copy(responseId = id)
        }
        val respModel = chunk.model().orElse("")
        if (respModel.isNotEmpty() && state.output.responseModel == null) {
            state.output = state.output.copy(responseModel = respModel)
        }

        state.emitStartIfNeeded()

        chunk.usage().orElse(null)?.let { u ->
            val promptTokens = u.promptTokens().orElse(0L)
            val completionTokens = u.completionTokens().orElse(0L)
            val cached = u.promptTokensDetails().flatMap { it.cachedTokens() }.orElse(0L)
            val reasoning = u.completionTokensDetails().flatMap { it.reasoningTokens() }.orElse(null)
            val total = u.totalTokens().orElse(promptTokens + completionTokens)
            val usage = Usage(
                input = (promptTokens - cached).coerceAtLeast(0L),
                output = completionTokens,
                cacheRead = cached,
                cacheWrite = 0L,
                reasoning = reasoning,
                totalTokens = total,
            )
            state.output = state.output.copy(usage = usage.copy(cost = calculateCost(model, usage)))
        }

        val choice = chunk.choices().orElse(emptyList()).firstOrNull() ?: return
        val delta = choice.delta().orElse(null) ?: return

        val (reasoningDelta, reasoningField) = extractReasoningDeltaWithField(delta, model)
        if (!reasoningDelta.isNullOrEmpty()) {
            if (state.activeBlockType != "thinking") {
                state.closeActiveBlock()
                state.blocks.add(ThinkingContent("", thinkingSignature = reasoningField))
                state.activeBlockIndex = state.blocks.lastIndex
                state.activeBlockType = "thinking"
                state.activeAcc = StreamingTextAccumulator()
                state.output = state.output.copy(content = state.blocks.toList())
                state.stream.send(AssistantMessageEvent.ThinkingStart(state.activeBlockIndex, state.output))
            }
            val idx = state.activeBlockIndex
            val acc = state.activeAcc!!
            acc.append(reasoningDelta)
            val (snap, changed) = acc.previewSnapshot()
            val prev = state.blocks[idx] as ThinkingContent
            val nextSig = prev.thinkingSignature ?: reasoningField
            if (changed || nextSig != prev.thinkingSignature) {
                state.blocks[idx] = prev.copy(thinking = snap, thinkingSignature = nextSig)
                state.output = state.output.copy(content = state.blocks.toList())
            }
            state.stream.send(AssistantMessageEvent.ThinkingDelta(idx, reasoningDelta, state.output))
        }

        val textDelta = delta.content().orElse(null)
        if (!textDelta.isNullOrEmpty()) {
            if (state.activeBlockType != "text") {
                state.closeActiveBlock()
                state.blocks.add(TextContent(""))
                state.activeBlockIndex = state.blocks.lastIndex
                state.activeBlockType = "text"
                state.activeAcc = StreamingTextAccumulator()
                state.output = state.output.copy(content = state.blocks.toList())
                state.stream.send(AssistantMessageEvent.TextStart(state.activeBlockIndex, state.output))
            }
            val idx = state.activeBlockIndex
            val acc = state.activeAcc!!
            acc.append(textDelta)
            val (snap, changed) = acc.previewSnapshot()
            if (changed) {
                val prev = state.blocks[idx] as TextContent
                state.blocks[idx] = prev.copy(text = snap)
                state.output = state.output.copy(content = state.blocks.toList())
            }
            state.stream.send(AssistantMessageEvent.TextDelta(idx, textDelta, state.output))
        }

        val tcDeltas = delta.toolCalls().orElse(null)
        if (!tcDeltas.isNullOrEmpty()) {
            state.closeActiveBlock()
            for (tc in tcDeltas) {
                val explicitIndex = if (tc.index().isPresent) tc.index().get().toInt() else null
                val tcId = tc.id().orElse(null)
                val tcIdx = when {
                    explicitIndex != null -> explicitIndex
                    !tcId.isNullOrEmpty() -> state.toolCallsByIndex.entries.firstOrNull { it.value.id == tcId }?.key
                        ?: generateSequence(0) { it + 1 }.first { it !in state.toolCallsByIndex }
                    else -> state.toolCallsByIndex.keys.lastOrNull() ?: 0
                }
                val fn = tc.function().orElse(null)
                val fnName = fn?.name()?.orElse(null)
                val fnArgs = fn?.arguments()?.orElse(null)

                val acc = state.toolCallsByIndex.getOrPut(tcIdx) {
                    val newId = tcId ?: "call_$tcIdx"
                    val newName = fnName ?: ""
                    state.blocks.add(ToolCall(id = newId, name = newName, arguments = JsonObject(emptyMap())))
                    val blockIdx = state.blocks.lastIndex
                    state.output = state.output.copy(content = state.blocks.toList())
                    state.stream.send(AssistantMessageEvent.ToolCallStart(blockIdx, state.output))
                    ToolCallAccHolder(blockIdx, newId, newName)
                }
                if (!tcId.isNullOrEmpty()) acc.id = tcId
                if (!fnName.isNullOrEmpty()) acc.name = fnName
                if (!fnArgs.isNullOrEmpty()) {
                    val prev = state.blocks[acc.contentIndex] as ToolCall
                    val previewArgs = acc.argsAcc.append(fnArgs)
                    if (previewArgs !== prev.arguments || prev.id != acc.id || prev.name != acc.name) {
                        state.blocks[acc.contentIndex] = ToolCall(
                            id = acc.id,
                            name = acc.name,
                            arguments = previewArgs,
                        )
                        state.output = state.output.copy(content = state.blocks.toList())
                    }
                    state.stream.send(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, fnArgs, state.output))
                }
            }
        }

        choice.finishReason().orElse(null)?.let { fr ->
            val raw = fr.asString()
            if (raw.isNotBlank()) {
                state.sawFinishReason = true
            }
            val mapped = when (raw) {
                "stop" -> StopReason.STOP
                "length" -> StopReason.LENGTH
                "tool_calls", "function_call" -> StopReason.TOOL_USE
                "content_filter" -> StopReason.ERROR
                else -> StopReason.STOP
            }
            state.output = state.output.copy(rawStopReason = raw, stopReason = mapped)
        }
    }

    private fun extractReasoningDeltaWithField(
        delta: ChatCompletionChunk.Choice.Delta,
        model: Model,
    ): Pair<String?, String?> {
        val customField = model.compat?.reasoningField?.takeIf { it.isNotBlank() }
        // Fast-path: skip allocating delta._allProperties() map on text/tool-only chunks for non-reasoning models
        if (!model.reasoning && customField == null &&
            (delta.content().isPresent || delta.toolCalls().isPresent)
        ) {
            return null to null
        }
        val props = delta._allProperties()
        if (props.isEmpty()) return null to null
        if (customField != null) {
            val customVal = props[customField]?.asStringOrNull()
            if (!customVal.isNullOrEmpty()) return customVal to customField
        }
        for (key in DEFAULT_SDK_REASONING_KEYS) {
            val value = props[key]?.asStringOrNull()
            if (!value.isNullOrEmpty()) return value to key
        }
        return null to null
    }

    internal fun buildChatCompletionParams(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): ChatCompletionCreateParams {
        val builder = ChatCompletionCreateParams.builder()
            .model(model.id)
        if (model.compat?.supportsStreamUsage != false) {
            builder.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build())
        }

        val isOpenAiProvider = model.provider.equals(dev.pik.ai.model.KnownProvider.OPENAI, ignoreCase = true)
        val useDeveloperRole = model.compat?.supportsDeveloperRole ?: (isOpenAiProvider && model.reasoning)
        var seenSystem = false
        var i = 0
        val messages = transformMessages(context.messages, model) { id, _, _ ->
            normalizeSafeToolCallId(id)
        }
        while (i < messages.size) {
            when (val msg = messages[i]) {
                is SystemMessage -> {
                    val text = if (!seenSystem) getSystemMessageText(msg) else renderSystemMessageUpdate(msg)
                    seenSystem = true
                    if (text.isNotEmpty()) {
                        val cleaned = sanitizeSurrogates(text)
                        if (useDeveloperRole) {
                            builder.addDeveloperMessage(cleaned)
                        } else {
                            builder.addSystemMessage(cleaned)
                        }
                    }
                    i++
                }
                is UserMessage -> {
                    val hasImage = msg.content.any { it is ImageContent }
                    if (!hasImage) {
                        val text = msg.content.filterIsInstance<TextContent>()
                            .joinToString("\n") { sanitizeSurrogates(it.text) }
                        builder.addUserMessage(text)
                    } else {
                        val parts = mutableListOf<ChatCompletionContentPart>()
                        for (block in msg.content) {
                            when (block) {
                                is TextContent -> parts += ChatCompletionContentPart.ofText(
                                    ChatCompletionContentPartText.builder()
                                        .text(sanitizeSurrogates(block.text))
                                        .build(),
                                )
                                is ImageContent -> parts += ChatCompletionContentPart.ofImageUrl(
                                    ChatCompletionContentPartImage.builder()
                                        .imageUrl(
                                            ChatCompletionContentPartImage.ImageUrl.builder()
                                                .url("data:${block.mimeType};base64,${block.data}")
                                                .build(),
                                        )
                                        .build(),
                                )
                                else -> Unit
                            }
                        }
                        builder.addMessage(
                            ChatCompletionUserMessageParam.builder()
                                .contentOfArrayOfContentParts(parts)
                                .build(),
                        )
                    }
                    i++
                }
                is AssistantMessage -> {
                    val assistantBuilder = ChatCompletionAssistantMessageParam.builder()
                    val text = msg.textContent()
                    val toolCalls = msg.toolCalls()
                    if (text.isNotEmpty() || toolCalls.isEmpty()) {
                        assistantBuilder.content(sanitizeSurrogates(text))
                    }
                    val thinkingBlocks = msg.content.filterIsInstance<ThinkingContent>().filter { it.thinking.isNotEmpty() }
                    val compatReasoningField = model.compat?.reasoningField?.takeIf { it.isNotBlank() }
                    val requiresReasoningField = model.compat?.requiresReasoningContentOnAssistantMessages == true
                    val replayField = compatReasoningField
                        ?: thinkingBlocks.firstNotNullOfOrNull { it.thinkingSignature?.takeIf { s -> s in DEFAULT_SDK_REASONING_KEYS } }
                        ?: if (requiresReasoningField) "reasoning_content" else null
                    if (thinkingBlocks.isNotEmpty() && replayField != null) {
                        val combined = thinkingBlocks.joinToString("\n\n") { sanitizeSurrogates(it.thinking) }
                        assistantBuilder.putAdditionalProperty(replayField, JsonValue.from(combined))
                    } else if (requiresReasoningField && replayField != null) {
                        assistantBuilder.putAdditionalProperty(replayField, JsonValue.from(""))
                    }
                    for (tc in toolCalls) {
                        assistantBuilder.addToolCall(
                            ChatCompletionMessageFunctionToolCall.builder()
                                .id(tc.id)
                                .function(
                                    ChatCompletionMessageFunctionToolCall.Function.builder()
                                        .name(tc.name)
                                        .arguments(PikAiJson.encodeToString(tc.arguments))
                                        .build(),
                                )
                                .build(),
                        )
                    }
                    builder.addMessage(assistantBuilder.build())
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
                        builder.addMessage(
                            ChatCompletionToolMessageParam.builder()
                                .toolCallId(tr.toolCallId)
                                .content(sanitizeSurrogates(text))
                                .build(),
                        )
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
                        val parts = mutableListOf<ChatCompletionContentPart>()
                        parts += ChatCompletionContentPart.ofText(
                            ChatCompletionContentPartText.builder()
                                .text(label)
                                .build(),
                        )
                        for (img in pendingImages) {
                            parts += ChatCompletionContentPart.ofImageUrl(
                                ChatCompletionContentPartImage.builder()
                                    .imageUrl(
                                        ChatCompletionContentPartImage.ImageUrl.builder()
                                            .url("data:${img.mimeType};base64,${img.data}")
                                            .build(),
                                    )
                                    .build(),
                            )
                        }
                        builder.addMessage(
                            ChatCompletionUserMessageParam.builder()
                                .contentOfArrayOfContentParts(parts)
                                .build(),
                        )
                    }
                }
            }
        }

        val maxTok = options.maxTokens ?: model.maxTokens.takeIf { it > 0 }
        if (maxTok != null) {
            val useMaxTokens = model.compat?.maxTokensField == "max_tokens" ||
                (model.compat?.maxTokensField == null && !isOpenAiProvider)
            if (useMaxTokens) {
                @Suppress("DEPRECATION")
                builder.maxTokens(maxTok.toLong())
            } else {
                builder.maxCompletionTokens(maxTok.toLong())
            }
        }
        options.temperature?.let { builder.temperature(it) }

        val tools = getCurrentTools(context.messages)
        if (tools.isNotEmpty()) {
            for (tool in tools) {
                val cachedParams = completionsToolParamsCache.get(tool.parameters) ?: FunctionParameters.builder().apply {
                    tool.parameters.forEach { (k, v) ->
                        putAdditionalProperty(k, JsonValue.from(jsonElementToAny(v)))
                    }
                }.build().also { completionsToolParamsCache.put(tool.parameters, it) }
                builder.addTool(
                    ChatCompletionFunctionTool.builder()
                        .function(
                            FunctionDefinition.builder()
                                .name(tool.name)
                                .description(tool.description)
                                .parameters(cachedParams)
                                .build(),
                        )
                        .build(),
                )
            }
            if (resolveZaiToolStream(model)) {
                builder.putAdditionalBodyProperty("tool_stream", JsonValue.from(true))
            }
            when (options.toolChoice) {
                ToolChoice.AUTO -> builder.toolChoice(ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.AUTO))
                ToolChoice.NONE -> builder.toolChoice(ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.NONE))
                null -> Unit
            }
        }

        val reasoning = options.reasoning
        val thinkingFormat = resolveCompletionsThinkingFormat(model)
        val supportsReasoningEffort = resolveCompletionsSupportsReasoningEffort(model)
        if (thinkingFormat == "zai" && model.reasoning) {
            if (reasoning != null && reasoning != ThinkingLevel.OFF) {
                builder.putAdditionalBodyProperty(
                    "thinking",
                    JsonValue.from(mapOf("type" to "enabled", "clear_thinking" to false)),
                )
                if (supportsReasoningEffort) {
                    resolveCompletionsReasoningEffort(model, reasoning)?.let { effort ->
                        builder.reasoningEffort(ReasoningEffort.of(effort))
                    }
                }
            } else {
                builder.putAdditionalBodyProperty(
                    "thinking",
                    JsonValue.from(mapOf("type" to "disabled")),
                )
            }
        } else if (thinkingFormat == "deepseek" && model.reasoning) {
            if (reasoning != null && reasoning != ThinkingLevel.OFF) {
                builder.putAdditionalBodyProperty(
                    "thinking",
                    JsonValue.from(mapOf("type" to "enabled")),
                )
                if (supportsReasoningEffort) {
                    resolveCompletionsReasoningEffort(model, reasoning)?.let { effort ->
                        builder.reasoningEffort(ReasoningEffort.of(effort))
                    }
                }
            } else if (allowsCompletionsThinkingOff(model)) {
                builder.putAdditionalBodyProperty(
                    "thinking",
                    JsonValue.from(mapOf("type" to "disabled")),
                )
            }
        } else if (model.reasoning && reasoning != null && supportsReasoningEffort) {
            resolveCompletionsReasoningEffort(model, reasoning)?.let { effort ->
                builder.reasoningEffort(ReasoningEffort.of(effort))
            }
        }

        options.samplingParams?.forEach { (k, v) ->
            builder.putAdditionalBodyProperty(k, JsonValue.from(jsonElementToAny(v)))
        }
        mergeRequestHeaders(emptyMap(), model.headers, options.headers).forEach { (k, v) ->
            if (!k.equals("authorization", ignoreCase = true)) {
                builder.putAdditionalHeader(k, v)
            }
        }

        return builder.build()
    }

    private data class ToolCallAccHolder(
        val contentIndex: Int,
        var id: String,
        var name: String,
        val argsAcc: StreamingToolJsonAccumulator = StreamingToolJsonAccumulator(),
    )
}

/**
 * Official OpenAI Java SDK (`com.openai:openai-java`) adapter for Responses API (`openai-responses`).
 */
public class OpenAiSdkResponsesApi(
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_RESPONSES
    internal val clientPool: SdkClientPool<OpenAiSdkClientKey, OpenAIClient> =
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
        val params = buildResponseCreateParams(model, normalized, options)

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

        withContext(Dispatchers.IO) {
            val binding = acquireOpenAiSdkClient(clientPool, model, options)
            try {
                withCancelableOkHttpStream(
                    maxRetries = (options.maxRetries ?: 2).coerceAtLeast(0),
                    maxRetryDelayMs = options.maxRetryDelayMs ?: 60_000L,
                    headerTimeoutMs = options.timeoutMs?.takeIf { it > 0L },
                    translateOpenError = ::translateOpenAiServiceException,
                    open = {
                        binding.client.responses().createStreaming(params, binding.requestOptions)
                    },
                ) { responseStream ->
                    val iter = responseStream.stream().iterator()
                    while (iter.hasNext()) {
                        ensureActive()
                        val ev = iter.next()

                            ev.created().orElse(null)?.let { created ->
                                val resp = created.response().orElse(null)
                                output = output.copy(
                                    responseId = resp?.id()?.orElse(null)?.takeIf { it.isNotEmpty() } ?: output.responseId,
                                    responseModel = resp?.model()?.orElse(null)?.extractModelId()?.takeIf { it.isNotEmpty() }
                                        ?: output.responseModel,
                                )
                                emitStartIfNeeded()
                            }

                            ev.outputItemAdded().orElse(null)?.let { added ->
                                emitStartIfNeeded()
                                val item = added.item().orElse(null) ?: return@let
                                when {
                                    item.isMessage() -> {
                                        blocks.add(TextContent(""))
                                        activeTextIdx = blocks.lastIndex
                                        activeTextAcc = StreamingTextAccumulator()
                                        currentMessageEmitted = true
                                        output = output.copy(content = blocks.toList())
                                        stream.send(AssistantMessageEvent.TextStart(activeTextIdx, output))
                                    }
                                    item.isReasoning() -> {
                                        blocks.add(ThinkingContent(""))
                                        activeThinkingIdx = blocks.lastIndex
                                        activeThinkingAcc = StreamingTextAccumulator()
                                        activeReasoningItemOpen = true
                                        activeThinkingPartsDone = 0
                                        activeThinkingPartHasDeltas = false
                                        output = output.copy(content = blocks.toList())
                                        stream.send(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                                    }
                                    item.isFunctionCall() -> {
                                        val fc = item.asFunctionCall()
                                        val itemId = fc.id().orElse("").ifEmpty { "fc_${blocks.size}" }
                                        val callId = fc.callId().orElse("").ifEmpty { itemId }
                                        val name = fc.name().orElse("")
                                        val initialArgs = fc.arguments().orElse("")
                                        val argsAcc = StreamingToolJsonAccumulator()
                                        val previewArgs = if (initialArgs.isNotEmpty()) argsAcc.append(initialArgs) else JsonObject(emptyMap())
                                        blocks.add(ToolCall(id = callId, name = name, arguments = previewArgs))
                                        val idx = blocks.lastIndex
                                        toolItemsById[itemId] = ToolItemAcc(idx, callId, name, argsAcc)
                                        output = output.copy(content = blocks.toList())
                                        stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                                    }
                                }
                            }

                            ev.outputTextDelta().orElse(null)?.let { textDelta ->
                                emitStartIfNeeded()
                                val delta = textDelta.delta().orElse("")
                                if (delta.isEmpty()) return@let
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

                            ev.outputTextDone().orElse(null)?.let { textDone ->
                                val full = textDone.text().orElse("")
                                if (activeTextIdx in blocks.indices) {
                                    val resolved = full.ifEmpty {
                                        activeTextAcc?.fullText() ?: (blocks[activeTextIdx] as TextContent).text
                                    }
                                    blocks[activeTextIdx] = TextContent(resolved)
                                    output = output.copy(content = blocks.toList())
                                    stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, resolved, output))
                                    activeTextIdx = -1
                                    activeTextAcc = null
                                } else if (full.isNotEmpty()) {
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

                            ev.refusalDelta().orElse(null)?.let { refusalDelta ->
                                emitStartIfNeeded()
                                val delta = refusalDelta.delta().orElse("")
                                if (delta.isEmpty()) return@let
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

                            ev.refusalDone().orElse(null)?.let { refusalDone ->
                                val full = refusalDone.refusal().orElse("")
                                if (activeTextIdx in blocks.indices) {
                                    val resolved = full.ifEmpty {
                                        activeTextAcc?.fullText() ?: (blocks[activeTextIdx] as TextContent).text
                                    }
                                    blocks[activeTextIdx] = TextContent(resolved)
                                    output = output.copy(content = blocks.toList())
                                    stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, resolved, output))
                                    activeTextIdx = -1
                                    activeTextAcc = null
                                } else if (full.isNotEmpty()) {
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

                            ev.reasoningSummaryTextDelta().orElse(null)?.let { rd ->
                                emitStartIfNeeded()
                                val delta = rd.delta().orElse("")
                                if (delta.isEmpty()) return@let
                                if (activeThinkingIdx < 0) {
                                    blocks.add(ThinkingContent(""))
                                    activeThinkingIdx = blocks.lastIndex
                                    activeThinkingAcc = StreamingTextAccumulator()
                                    activeThinkingPartsDone = 0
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

                            ev.reasoningSummaryTextDone().orElse(null)?.let { rd ->
                                if (activeThinkingIdx in blocks.indices) {
                                    if (activeReasoningItemOpen) {
                                        if (!activeThinkingPartHasDeltas) {
                                            val fallback = rd.text().orElse("")
                                            if (fallback.isNotEmpty()) {
                                                val targetAcc = activeThinkingAcc ?: StreamingTextAccumulator().also { activeThinkingAcc = it }
                                                val effectiveFallback = if (activeThinkingPartsDone > 0 && targetAcc.length > 0) {
                                                    activeThinkingPartsDone = 0
                                                    "\n\n$fallback"
                                                } else {
                                                    fallback
                                                }
                                                targetAcc.append(effectiveFallback)
                                                val prev = blocks[activeThinkingIdx] as ThinkingContent
                                                blocks[activeThinkingIdx] = prev.copy(thinking = targetAcc.fullText())
                                                output = output.copy(content = blocks.toList())
                                                stream.send(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, effectiveFallback, output))
                                            }
                                        }
                                        activeThinkingPartsDone++
                                        activeThinkingPartHasDeltas = false
                                    } else {
                                        val full = rd.text().orElse("").ifEmpty {
                                            activeThinkingAcc?.fullText() ?: (blocks[activeThinkingIdx] as ThinkingContent).thinking
                                        }
                                        blocks[activeThinkingIdx] = ThinkingContent(full)
                                        output = output.copy(content = blocks.toList())
                                        stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                                        activeThinkingIdx = -1
                                        activeThinkingAcc = null
                                        activeThinkingPartHasDeltas = false
                                    }
                                }
                            }

                            ev.reasoningTextDelta().orElse(null)?.let { rd ->
                                emitStartIfNeeded()
                                val delta = rd.delta().orElse("")
                                if (delta.isEmpty()) return@let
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

                            ev.reasoningTextDone().orElse(null)?.let { rd ->
                                if (activeThinkingIdx in blocks.indices) {
                                    if (activeReasoningItemOpen) {
                                        if (!activeThinkingPartHasDeltas) {
                                            val fallback = rd.text().orElse("")
                                            if (fallback.isNotEmpty()) {
                                                val targetAcc = activeThinkingAcc ?: StreamingTextAccumulator().also { activeThinkingAcc = it }
                                                val effectiveFallback = if (activeThinkingPartsDone > 0 && targetAcc.length > 0) {
                                                    activeThinkingPartsDone = 0
                                                    "\n\n$fallback"
                                                } else {
                                                    fallback
                                                }
                                                targetAcc.append(effectiveFallback)
                                                val prev = blocks[activeThinkingIdx] as ThinkingContent
                                                blocks[activeThinkingIdx] = prev.copy(thinking = targetAcc.fullText())
                                                output = output.copy(content = blocks.toList())
                                                stream.send(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, effectiveFallback, output))
                                            }
                                        }
                                        activeThinkingPartsDone++
                                        activeThinkingPartHasDeltas = false
                                    } else {
                                        val full = rd.text().orElse("").ifEmpty {
                                            activeThinkingAcc?.fullText() ?: (blocks[activeThinkingIdx] as ThinkingContent).thinking
                                        }
                                        blocks[activeThinkingIdx] = ThinkingContent(full)
                                        output = output.copy(content = blocks.toList())
                                        stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                                        activeThinkingIdx = -1
                                        activeThinkingAcc = null
                                        activeThinkingPartHasDeltas = false
                                    }
                                }
                            }

                            ev.functionCallArgumentsDelta().orElse(null)?.let { fcd ->
                                val itemId = fcd.itemId().orElse("")
                                val acc = toolItemsById[itemId] ?: return@let
                                val delta = fcd.delta().orElse("")
                                if (delta.isEmpty()) return@let
                                val prev = blocks[acc.contentIndex] as ToolCall
                                val previewArgs = acc.argsAcc.append(delta)
                                if (previewArgs !== prev.arguments) {
                                    blocks[acc.contentIndex] = prev.copy(arguments = previewArgs)
                                    output = output.copy(content = blocks.toList())
                                }
                                stream.send(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, delta, output))
                            }

                            ev.functionCallArgumentsDone().orElse(null)?.let { fcd ->
                                val itemId = fcd.itemId().orElse("")
                                val acc = toolItemsById[itemId] ?: return@let
                                if (acc.finalized) return@let
                                val rawOverride = fcd.arguments().orElse("").ifEmpty { null }
                                val parsed = acc.argsAcc.finalize(rawOverride)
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

                            ev.outputItemDone().orElse(null)?.let { doneEvt ->
                                val item = doneEvt.item().orElse(null) ?: return@let
                                when {
                                    item.isReasoning() -> {
                                        val r = item.asReasoning()
                                        val summaryTexts = r.summary().orElse(emptyList())
                                            .mapNotNull { it.text().orElse(null)?.takeIf { t -> t.isNotEmpty() } }
                                        val encrypted = r.encryptedContent().orElse(null)?.takeIf { it.isNotEmpty() }
                                        val rId = r.id().orElse(null)?.takeIf { it.isNotEmpty() }
                                        val sigJson = if (encrypted != null || rId != null) {
                                            PikAiJson.encodeToString(
                                                buildJsonObject {
                                                    put("type", "reasoning")
                                                    if (rId != null) put("id", rId)
                                                    if (encrypted != null) put("encrypted_content", encrypted)
                                                    put("summary", buildJsonArray {
                                                        for (s in summaryTexts) {
                                                            add(buildJsonObject {
                                                                put("type", "summary_text")
                                                                put("text", s)
                                                            })
                                                        }
                                                    })
                                                },
                                            )
                                        } else {
                                            null
                                        }
                                        val full = activeThinkingAcc?.fullText()?.takeIf { it.isNotEmpty() }
                                            ?: summaryTexts.joinToString("\n\n")
                                        if (activeThinkingIdx in blocks.indices) {
                                            blocks[activeThinkingIdx] = ThinkingContent(
                                                thinking = full,
                                                thinkingSignature = sigJson,
                                            )
                                            output = output.copy(content = blocks.toList())
                                            stream.send(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                                            activeThinkingIdx = -1
                                            activeThinkingAcc = null
                                        } else if (full.isNotEmpty() || sigJson != null) {
                                            emitStartIfNeeded()
                                            blocks.add(ThinkingContent(thinking = full, thinkingSignature = sigJson))
                                            val idx = blocks.lastIndex
                                            output = output.copy(content = blocks.toList())
                                            stream.send(AssistantMessageEvent.ThinkingStart(idx, output))
                                            if (full.isNotEmpty()) {
                                                stream.send(AssistantMessageEvent.ThinkingDelta(idx, full, output))
                                            }
                                            stream.send(AssistantMessageEvent.ThinkingEnd(idx, full, output))
                                        }
                                        activeReasoningItemOpen = false
                                        activeThinkingPartsDone = 0
                                        activeThinkingPartHasDeltas = false
                                    }
                                    item.isMessage() -> {
                                        val msgItem = item.asMessage()
                                        val extracted = msgItem.content().orElse(emptyList()).joinToString("") { part ->
                                            when {
                                                part.isOutputText() -> part.asOutputText().text().orElse("")
                                                part.isRefusal() -> part.asRefusal().refusal().orElse("")
                                                else -> ""
                                            }
                                        }
                                        if (activeTextIdx in blocks.indices) {
                                            val full = activeTextAcc?.fullText()?.takeIf { it.isNotEmpty() } ?: extracted
                                            blocks[activeTextIdx] = TextContent(full)
                                            output = output.copy(content = blocks.toList())
                                            stream.send(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
                                            activeTextIdx = -1
                                            activeTextAcc = null
                                        } else if (!currentMessageEmitted && extracted.isNotEmpty()) {
                                            emitStartIfNeeded()
                                            blocks.add(TextContent(extracted))
                                            val idx = blocks.lastIndex
                                            output = output.copy(content = blocks.toList())
                                            stream.send(AssistantMessageEvent.TextStart(idx, output))
                                            stream.send(AssistantMessageEvent.TextDelta(idx, extracted, output))
                                            stream.send(AssistantMessageEvent.TextEnd(idx, extracted, output))
                                        }
                                        currentMessageEmitted = false
                                    }
                                    item.isFunctionCall() -> {
                                        val fc = item.asFunctionCall()
                                        val itemId = fc.id().orElse("")
                                        val fcCallId = fc.callId().orElse("")
                                        val acc = (itemId.takeIf { it.isNotEmpty() }?.let { toolItemsById[it] })
                                            ?: fcCallId.takeIf { it.isNotEmpty() }?.let { cid ->
                                                toolItemsById.values.firstOrNull { it.callId == cid }
                                            }
                                        if (acc != null && !acc.finalized) {
                                            val rawOverride = fc.arguments().orElse("").ifEmpty { null }
                                            val parsed = acc.argsAcc.finalize(rawOverride)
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
                                        } else if (acc == null) {
                                            emitStartIfNeeded()
                                            val callId = fc.callId().orElse("").ifEmpty { itemId.ifEmpty { "fc_${blocks.size}" } }
                                            val name = fc.name().orElse("")
                                            val rawArgs = fc.arguments().orElse("")
                                            val parsed = StreamingToolJsonAccumulator().finalize(rawArgs.ifEmpty { null })
                                            val tc = ToolCall(
                                                id = callId,
                                                name = name,
                                                arguments = parsed.arguments,
                                                argumentsError = parsed.argumentsError,
                                            )
                                            blocks.add(tc)
                                            val idx = blocks.lastIndex
                                            output = output.copy(content = blocks.toList())
                                            stream.send(AssistantMessageEvent.ToolCallStart(idx, output))
                                            stream.send(AssistantMessageEvent.ToolCallEnd(idx, tc, output))
                                        }
                                    }
                                }
                            }

                            ev.completed().orElse(null)?.let { completed ->
                                sawTerminalResponse = true
                                val resp = completed.response().orElse(null)
                                if (resp != null) {
                                    applyResponseUsage(resp, model)?.let { output = output.copy(usage = it) }
                                }
                                val status = resp?.status()?.map { it.asString() }?.orElse("completed") ?: "completed"
                                val incompleteReason = resp?.incompleteDetails()?.orElse(null)
                                    ?.reason()?.map { it.asString() }?.orElse(null)
                                val reason = when (status) {
                                    "failed" -> StopReason.ERROR
                                    "cancelled" -> StopReason.ABORTED
                                    "incomplete" -> if (incompleteReason == null || incompleteReason == "max_output_tokens") {
                                        StopReason.LENGTH
                                    } else {
                                        StopReason.ERROR
                                    }
                                    else -> if (blocks.any { it is ToolCall }) StopReason.TOOL_USE else StopReason.STOP
                                }
                                val errMsg = if (reason == StopReason.ERROR) {
                                    resp?.error()?.orElse(null)?.message()?.orElse(null)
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

                            ev.incomplete().orElse(null)?.let { incomplete ->
                                sawTerminalResponse = true
                                val resp = incomplete.response().orElse(null)
                                if (resp != null) {
                                    applyResponseUsage(resp, model)?.let { output = output.copy(usage = it) }
                                }
                                val incompleteReason = resp?.incompleteDetails()?.orElse(null)
                                    ?.reason()?.map { it.asString() }?.orElse(null)
                                val reason = if (incompleteReason == null || incompleteReason == "max_output_tokens") {
                                    StopReason.LENGTH
                                } else {
                                    StopReason.ERROR
                                }
                                val errMsg = if (reason == StopReason.ERROR) {
                                    "OpenAI Responses incomplete: $incompleteReason"
                                } else {
                                    output.errorMessage
                                }
                                output = output.copy(
                                    rawStopReason = incompleteReason ?: "incomplete",
                                    stopReason = reason,
                                    errorMessage = errMsg,
                                )
                            }

                            ev.failed().orElse(null)?.let { failed ->
                                val errMsg = failed.response().orElse(null)
                                    ?.error()?.orElse(null)
                                    ?.message()?.orElse(null)
                                    ?: "OpenAI Responses failed"
                                throw IllegalStateException(errMsg)
                            }

                            ev.error().orElse(null)?.let { err ->
                                throw IllegalStateException(err.message().orElse("OpenAI Responses error"))
                            }
                    }
                }
            } finally {
                clientPool.release(binding.lease)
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

    private fun applyResponseUsage(resp: com.openai.models.responses.Response, model: Model): Usage? {
        val u = resp.usage().orElse(null) ?: return null
        val inputTok = u.inputTokens().orElse(0L)
        val outputTok = u.outputTokens().orElse(0L)
        val cached = u.inputTokensDetails().flatMap { it.cachedTokens() }.orElse(0L)
        val reasoning = u.outputTokensDetails().flatMap { it.reasoningTokens() }.orElse(0L)
        val total = u.totalTokens().orElse(inputTok + outputTok)
        val usage = Usage(
            input = (inputTok - cached).coerceAtLeast(0L),
            output = outputTok,
            cacheRead = cached,
            cacheWrite = 0L,
            reasoning = reasoning.takeIf { it > 0L },
            totalTokens = total,
        )
        return usage.copy(cost = calculateCost(model, usage))
    }

    private fun buildResponseCreateParams(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): ResponseCreateParams {
        val builder = ResponseCreateParams.builder()
            .model(model.id)
            .store(false)

        val systemPrompt = getCurrentSystemPrompt(context.messages)
        if (systemPrompt.isNotEmpty()) {
            builder.instructions(sanitizeSurrogates(systemPrompt))
        }

        val transformed = transformMessages(withoutInitialSystemMessage(context.messages), model) { id, _, _ ->
            normalizeSafeToolCallId(id)
        }
        val inputItems = convertInputItems(transformed)
        builder.inputOfResponse(inputItems)

        // Sign in with ChatGPT OAuth tokens (non-`sk-`) sent to api.openai.com reject max_output_tokens & temperature.
        val apiKey = resolveApiKey(model, options)
        val isChatGptSignIn = isChatGptDirectSignIn(model, apiKey)
        if (!isChatGptSignIn) {
            val maxTok = options.maxTokens ?: model.maxTokens.takeIf { it > 0 }
            if (maxTok != null) {
                builder.maxOutputTokens(maxTok.toLong().coerceAtLeast(16L))
            }
            options.temperature?.let { builder.temperature(it) }
        }

        val tools = getCurrentTools(context.messages)
        if (tools.isNotEmpty()) {
            for (tool in tools) {
                val cachedParams = responsesToolParamsCache.get(tool.parameters) ?: FunctionTool.Parameters.builder().apply {
                    tool.parameters.forEach { (k, v) ->
                        putAdditionalProperty(k, JsonValue.from(jsonElementToAny(v)))
                    }
                }.build().also { responsesToolParamsCache.put(tool.parameters, it) }
                builder.addTool(
                    FunctionTool.builder()
                        .name(tool.name)
                        .description(tool.description)
                        .parameters(cachedParams)
                        .strict(false)
                        .build(),
                )
            }
            when (options.toolChoice) {
                ToolChoice.AUTO -> builder.toolChoice(ToolChoiceOptions.AUTO)
                ToolChoice.NONE -> builder.toolChoice(ToolChoiceOptions.NONE)
                null -> Unit
            }
        }

        val reasoning = options.reasoning
        if (model.reasoning) {
            builder.addInclude(ResponseIncludable.REASONING_ENCRYPTED_CONTENT)
            if (reasoning != null) {
                val effortStr = resolveResponsesReasoningEffort(model, reasoning, codexMode = false)
                if (effortStr != null) {
                    builder.reasoning(
                        Reasoning.builder()
                            .effort(ReasoningEffort.of(effortStr))
                            .summary(Reasoning.Summary.AUTO)
                            .build(),
                    )
                }
            }
        }

        options.samplingParams?.forEach { (k, v) ->
            builder.putAdditionalBodyProperty(k, JsonValue.from(jsonElementToAny(v)))
        }
        mergeRequestHeaders(emptyMap(), model.headers, options.headers).forEach { (k, v) ->
            if (!k.equals("authorization", ignoreCase = true)) {
                builder.putAdditionalHeader(k, v)
            }
        }

        return builder.build()
    }

    private fun convertInputItems(messages: List<Message>): List<ResponseInputItem> {
        val items = mutableListOf<ResponseInputItem>()
        for (msg in messages) {
            when (msg) {
                is UserMessage -> {
                    val contentParts = mutableListOf<ResponseInputContent>()
                    for (block in msg.content) {
                        when (block) {
                            is TextContent -> contentParts += ResponseInputContent.ofInputText(
                                ResponseInputText.builder()
                                    .text(sanitizeSurrogates(block.text))
                                    .build(),
                            )
                            is ImageContent -> contentParts += ResponseInputContent.ofInputImage(
                                ResponseInputImage.builder()
                                    .detail(ResponseInputImage.Detail.AUTO)
                                    .imageUrl("data:${block.mimeType};base64,${block.data}")
                                    .build(),
                            )
                            else -> Unit
                        }
                    }
                    items += ResponseInputItem.ofEasyInputMessage(
                        EasyInputMessage.builder()
                            .role(EasyInputMessage.Role.USER)
                            .contentOfResponseInputMessageContentList(contentParts)
                            .build(),
                    )
                }
                is AssistantMessage -> {
                    // Preserve exact interleaved ordering of reasoning, text, and function_call items,
                    // and only replay reasoning items with both non-blank `id` and `encrypted_content`
                    // (required by OpenAI Responses under `store=false` and openai-java's builder).
                    val textBuf = StringBuilder()
                    fun flushPendingText() {
                        if (textBuf.isNotEmpty()) {
                            items += ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                    .role(EasyInputMessage.Role.ASSISTANT)
                                    .content(sanitizeSurrogates(textBuf.toString()))
                                    .build(),
                            )
                            textBuf.setLength(0)
                        }
                    }
                    for (block in msg.content) {
                        when (block) {
                            is ThinkingContent -> {
                                if (!block.thinkingSignature.isNullOrBlank()) {
                                    val parsedSig = runCatching {
                                        PikAiJson.parseToJsonElement(block.thinkingSignature) as? JsonObject
                                    }.getOrNull()
                                    val sigType = (parsedSig?.get("type") as? JsonPrimitive)?.contentOrNull
                                    val sigId = (parsedSig?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                    val enc = (parsedSig?.get("encrypted_content") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                    if (parsedSig != null && sigType == "reasoning" && sigId != null && enc != null) {
                                        val built = runCatching {
                                            val rb = ResponseReasoningItem.builder()
                                                .id(sigId)
                                                .encryptedContent(enc)
                                            val summaries = (parsedSig["summary"] as? JsonArray)?.mapNotNull { elem ->
                                                val txt = ((elem as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
                                                if (txt != null) ResponseReasoningItem.Summary.builder().text(txt).build() else null
                                            }.orEmpty()
                                            rb.summary(summaries)
                                            rb.build()
                                        }.getOrNull()
                                        if (built != null) {
                                            flushPendingText()
                                            items += ResponseInputItem.ofReasoning(built)
                                        }
                                    }
                                }
                            }
                            is TextContent -> {
                                if (block.text.isNotEmpty()) textBuf.append(block.text)
                            }
                            is ToolCall -> {
                                flushPendingText()
                                items += ResponseInputItem.ofFunctionCall(
                                    ResponseFunctionToolCall.builder()
                                        .callId(block.id)
                                        .name(block.name)
                                        .arguments(PikAiJson.encodeToString(block.arguments))
                                        .build(),
                                )
                            }
                            else -> Unit
                        }
                    }
                    flushPendingText()
                }
                is ToolResultMessage -> {
                    val images = msg.content.filterIsInstance<ImageContent>()
                    val text = sanitizeSurrogates(
                        contentText(msg.content).ifEmpty {
                            if (images.isNotEmpty()) "(see attached image)" else "(no output)"
                        },
                    )
                    val outBuilder = ResponseInputItem.FunctionCallOutput.builder()
                        .callId(msg.toolCallId)
                    if (images.isEmpty()) {
                        outBuilder.output(text)
                    } else {
                        val outputItems = mutableListOf<ResponseFunctionCallOutputItem>()
                        outputItems += ResponseFunctionCallOutputItem.ofInputText(
                            ResponseInputTextContent.builder().text(text).build(),
                        )
                        for (img in images) {
                            outputItems += ResponseFunctionCallOutputItem.ofInputImage(
                                ResponseInputImageContent.builder()
                                    .detail(ResponseInputImageContent.Detail.AUTO)
                                    .imageUrl("data:${img.mimeType};base64,${img.data}")
                                    .build(),
                            )
                        }
                        outBuilder.outputOfResponseFunctionCallOutputItemList(outputItems)
                    }
                    items += ResponseInputItem.ofFunctionCallOutput(outBuilder.build())
                }
                else -> Unit
            }
        }
        return items
    }
}

private val DEFAULT_SDK_REASONING_KEYS = listOf("reasoning_content", "reasoning", "reasoning_text")

internal class InFlightOkHttpCanceller {
    private val lock = Any()
    private var cancelled = false
    private var currentCall: okhttp3.Call? = null
    private var openResource: AutoCloseable? = null
    @Volatile
    var lastErrorResponseHeaders: Map<String, String> = emptyMap()
        private set

    fun attachCall(call: okhttp3.Call) {
        val shouldCancel = synchronized(lock) {
            currentCall = call
            cancelled
        }
        if (shouldCancel) {
            runCatching { call.cancel() }
        }
    }

    fun recordErrorResponseHeaders(headers: okhttp3.Headers) {
        val map = LinkedHashMap<String, String>()
        for (i in 0 until headers.size) {
            val k = headers.name(i).lowercase()
            if (k == "retry-after" || k == "retry-after-ms" || k == "x-should-retry") {
                map[k] = headers.value(i)
            }
        }
        lastErrorResponseHeaders = map
    }

    fun clearErrorResponseHeaders() {
        lastErrorResponseHeaders = emptyMap()
    }

    fun attachResource(resource: AutoCloseable): Boolean {
        val shouldClose = synchronized(lock) {
            if (cancelled) {
                true
            } else {
                openResource = resource
                false
            }
        }
        if (shouldClose) {
            runCatching { resource.close() }
            return false
        }
        return true
    }

    fun cancelCurrentCallOnly() {
        val callToCancel = synchronized(lock) { currentCall }
        callToCancel?.let { runCatching { it.cancel() } }
    }

    fun cancel() {
        val callToCancel: okhttp3.Call?
        val resToClose: AutoCloseable?
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            callToCancel = currentCall
            resToClose = openResource
        }
        callToCancel?.let { runCatching { it.cancel() } }
        resToClose?.let { runCatching { it.close() } }
    }
}

internal val activeOkHttpCanceller: ThreadLocal<InFlightOkHttpCanceller> = ThreadLocal()

internal val okHttpCancellationInterceptor: okhttp3.Interceptor = okhttp3.Interceptor { chain ->
    val call = chain.call()
    val canceller = activeOkHttpCanceller.get()
    canceller?.attachCall(call)
    val resp = chain.proceed(chain.request())
    if (!resp.isSuccessful && canceller != null) {
        canceller.recordErrorResponseHeaders(resp.headers)
    }
    resp
}

internal fun translateOpenAiServiceException(t: Throwable): Throwable {
    val svc = t as? com.openai.errors.OpenAIServiceException ?: return t
    val status = svc.statusCode()
    val hdrs = LinkedHashMap<String, String>()
    svc.headers().ifPresent { h ->
        for (name in h.names()) {
            val values = h.values(name)
            if (values.isNotEmpty()) {
                hdrs[name.lowercase()] = values.joinToString(", ")
            }
        }
    }
    val retryAfterMs = parseRetryAfterHeaders(hdrs)
    val shouldRetry = parseShouldRetryHeader(hdrs)
    return ProviderHttpException(
        statusCode = status,
        responseBody = svc.message ?: "",
        retryAfterMs = retryAfterMs,
        message = svc.message ?: "OpenAI API error ($status)",
        shouldRetryOverride = shouldRetry,
    )
}

/**
 * Opens an OkHttp-backed SDK stream inside a coroutine-cancellable retry & abort guard so
 * cancellation interrupts TCP connect, TLS handshake, TTFB wait, retry backoff, and mid-stream
 * reads within milliseconds instead of hanging on synchronous SDK I/O or `Thread.sleep`.
 */
internal suspend fun <T : AutoCloseable, R> withCancelableOkHttpStream(
    maxRetries: Int = 0,
    maxRetryDelayMs: Long = 60_000L,
    headerTimeoutMs: Long? = null,
    translateOpenError: (Throwable) -> Throwable = { it },
    open: () -> T,
    block: suspend CoroutineScope.(T) -> R,
): R = coroutineScope {
    val canceller = InFlightOkHttpCanceller()
    val done = java.util.concurrent.atomic.AtomicBoolean(false)
    val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (done.compareAndSet(false, true)) {
                canceller.cancel()
            }
        }
    }
    val effectiveHeaderTimeout = headerTimeoutMs?.takeIf { it > 0L }
    val resource: T = try {
        withProviderRetry(maxRetries = maxRetries, maxRetryDelayMs = maxRetryDelayMs) {
            ensureActive()
            canceller.clearErrorResponseHeaders()
            val attemptHeadersReceived = java.util.concurrent.atomic.AtomicBoolean(false)
            val attemptTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val headerTimer: Job? = if (effectiveHeaderTimeout != null) {
                launch(Dispatchers.Default) {
                    delay(effectiveHeaderTimeout)
                    if (!attemptHeadersReceived.get()) {
                        attemptTimedOut.set(true)
                        canceller.cancelCurrentCallOnly()
                    }
                }
            } else {
                null
            }
            val prev = activeOkHttpCanceller.get()
            activeOkHttpCanceller.set(canceller)
            try {
                val opened = open()
                attemptHeadersReceived.set(true)
                headerTimer?.cancel()
                opened
            } catch (t: Throwable) {
                headerTimer?.cancel()
                currentCoroutineContext().ensureActive()
                if (attemptTimedOut.get()) {
                    throw IllegalStateException("Request timed out after ${effectiveHeaderTimeout}ms")
                }
                throw translateOpenError(t)
            } finally {
                headerTimer?.cancel()
                if (prev == null) activeOkHttpCanceller.remove() else activeOkHttpCanceller.set(prev)
            }
        }
    } catch (t: Throwable) {
        done.set(true)
        cancelWatcher.cancel()
        currentCoroutineContext().ensureActive()
        throw t
    }
    if (!canceller.attachResource(resource)) {
        done.set(true)
        cancelWatcher.cancel()
        currentCoroutineContext().ensureActive()
        throw CancellationException("SDK stream cancelled")
    }
    try {
        resource.use { block(it) }
    } catch (t: Throwable) {
        currentCoroutineContext().ensureActive()
        throw t
    } finally {
        done.set(true)
        cancelWatcher.cancel()
    }
}

/**
 * Runs [block] while ensuring [closeable] is closed immediately when the coroutine enters
 * the Cancelling state, unblocking blocking SDK stream iterators promptly on abort.
 */
internal suspend fun <T : AutoCloseable, R> withCloseOnCancel(
    closeable: T,
    block: suspend CoroutineScope.(T) -> R,
): R = coroutineScope {
    val done = java.util.concurrent.atomic.AtomicBoolean(false)
    val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (done.compareAndSet(false, true)) {
                runCatching { closeable.close() }
            }
        }
    }
    try {
        closeable.use { block(it) }
    } finally {
        done.set(true)
        cancelWatcher.cancel()
    }
}

/**
 * Thread-safe bounded LRU SDK client pool with in-flight reference counting so HTTP/2 & TLS
 * keep-alive connections are reused across turns without ever closing a client mid-stream.
 */
internal class SdkClientPool<K : Any, C : Any>(
    private val maxEntries: Int = 16,
    private val closeClient: (C) -> Unit,
) {
    internal class Lease<C : Any>(
        val client: C,
        var refCount: Int = 0,
        var evicted: Boolean = false,
    )

    private var closeEpoch: Long = 0L
    private val entries = object : LinkedHashMap<K, Lease<C>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Lease<C>>): Boolean = false
    }

    fun acquire(key: K, factory: () -> C): Lease<C> {
        val observedEpoch: Long
        synchronized(this) {
            observedEpoch = closeEpoch
            val existing = entries[key]
            if (existing != null) {
                existing.refCount++
                return existing
            }
        }
        // Construct heavy HTTP/TLS SDK clients outside the monitor lock so concurrent requests never convoy
        val newClient = factory()
        var duplicateToClose: C? = null
        val toClose = mutableListOf<C>()
        val result: Lease<C> = synchronized(this) {
            if (closeEpoch != observedEpoch) {
                // closeAll() ran while factory() was constructing this client; hand back a detached
                // lease so release() closes it cleanly without re-inserting into a closed pool.
                return@synchronized Lease(newClient, refCount = 1, evicted = true)
            }
            val existing = entries[key]
            if (existing != null) {
                existing.refCount++
                duplicateToClose = newClient
                existing
            } else {
                val created = Lease(newClient, refCount = 1)
                entries[key] = created
                while (entries.size > maxEntries) {
                    val it = entries.entries.iterator()
                    if (!it.hasNext()) break
                    val oldest = it.next().value
                    if (oldest === created) break
                    it.remove()
                    oldest.evicted = true
                    if (oldest.refCount == 0) {
                        toClose += oldest.client
                    }
                }
                created
            }
        }
        duplicateToClose?.let { runCatching { closeClient(it) } }
        for (c in toClose) runCatching { closeClient(c) }
        return result
    }

    fun release(lease: Lease<C>) {
        val shouldClose = synchronized(this) {
            lease.refCount = (lease.refCount - 1).coerceAtLeast(0)
            lease.evicted && lease.refCount == 0
        }
        if (shouldClose) {
            runCatching { closeClient(lease.client) }
        }
    }

    @Synchronized
    fun size(): Int = entries.size

    fun closeAll() {
        val toClose = synchronized(this) {
            closeEpoch++
            val ready = mutableListOf<C>()
            for (lease in entries.values) {
                lease.evicted = true
                if (lease.refCount == 0) ready += lease.client
            }
            entries.clear()
            ready
        }
        for (c in toClose) runCatching { closeClient(c) }
    }
}

private val completionsToolParamsCache: IdentityCache<JsonObject, FunctionParameters> = IdentityCache(256)
private val responsesToolParamsCache: IdentityCache<JsonObject, FunctionTool.Parameters> = IdentityCache(256)

internal data class OpenAiSdkClientKey(
    val baseUrl: String,
)

internal data class OpenAiSdkRequestBinding(
    val lease: SdkClientPool.Lease<OpenAIClient>,
    val client: OpenAIClient,
    val requestOptions: RequestOptions,
)

private val DEFAULT_OPENAI_SDK_TIMEOUT: Duration = Duration.ofMinutes(10)

internal fun acquireOpenAiSdkClient(
    pool: SdkClientPool<OpenAiSdkClientKey, OpenAIClient>,
    model: Model,
    options: SimpleStreamOptions,
): OpenAiSdkRequestBinding {
    val apiKey = resolveApiKey(model, options)
    val mergedHeaders = mergeRequestHeaders(
        defaults = emptyMap(),
        modelHeaders = model.headers,
        optionHeaders = options.headers,
    )
    val authHeader = mergedHeaders.entries.firstOrNull { it.key.equals("authorization", ignoreCase = true) }?.value
    if (apiKey.isNullOrBlank() && authHeader == null && model.provider != "ollama") {
        val envHint = when (model.provider.lowercase()) {
            dev.pik.ai.model.KnownProvider.ZAI -> "ZAI_API_KEY"
            dev.pik.ai.model.KnownProvider.ZAI_CODING_CN -> "ZAI_CODING_CN_API_KEY"
            dev.pik.ai.model.KnownProvider.DEEPSEEK -> "DEEPSEEK_API_KEY"
            dev.pik.ai.model.KnownProvider.GROQ -> "GROQ_API_KEY"
            dev.pik.ai.model.KnownProvider.OPENROUTER -> "OPENROUTER_API_KEY"
            dev.pik.ai.model.KnownProvider.XAI -> "XAI_API_KEY"
            else -> "OPENAI_API_KEY"
        }
        throw IllegalStateException("No API key for provider: ${model.provider}. Run `pik auth login ${model.provider}` or set $envHint.")
    }
    val effectiveBaseUrl = model.baseUrl.trimEnd('/')
    val effectiveKey = apiKey ?: "placeholder"
    val bearerToken = if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
        authHeader.substring(7).trim()
    } else if (authHeader == null) {
        effectiveKey
    } else {
        null
    }
    val cacheKey = OpenAiSdkClientKey(
        baseUrl = effectiveBaseUrl,
    )
    val lease = pool.acquire(cacheKey) {
        val okHttpBuilder = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(Duration.ofSeconds(30))
            .readTimeout(Duration.ZERO)
            .writeTimeout(Duration.ZERO)
            .callTimeout(Duration.ZERO)
            .addInterceptor(okHttpCancellationInterceptor)
        buildEnvProxySelector()?.let { okHttpBuilder.proxySelector(it) }
        val builder = OpenAIOkHttpClient.builder()
            .okHttpClient(okHttpBuilder.build())
            .maxRetries(0)
            .timeout(Duration.ZERO)
            .apiKey("placeholder")
        if (effectiveBaseUrl.isNotBlank()) {
            builder.baseUrl(effectiveBaseUrl)
        }
        builder.build()
    }
    try {
        val perRequestClient = lease.client.withOptions { b ->
            // Disable SDK's synchronous Thread.sleep retry loop; retries run via cancellable withProviderRetry.
            b.maxRetries(0)
            if (bearerToken != null) {
                b.apiKey(bearerToken)
            } else {
                // Non-Bearer Authorization scheme: keep placeholder apiKey so SDK credential validation
                // succeeds, suppress the default Bearer header via removeHeaders, and attach the custom value.
                b.removeHeaders("Authorization")
                b.putHeader("Authorization", authHeader!!)
            }
        }
        // Header-only timeouts are enforced by withCancelableOkHttpStream so healthy long streams
        // are never aborted by OkHttp's total-request callTimeout.
        val requestOptions = RequestOptions.builder()
            .timeout(Duration.ZERO)
            .build()
        return OpenAiSdkRequestBinding(
            lease = lease,
            client = perRequestClient,
            requestOptions = requestOptions,
        )
    } catch (t: Throwable) {
        pool.release(lease)
        throw t
    }
}

private fun isChatGptDirectSignIn(model: Model, apiKey: String?): Boolean =
    model.provider == dev.pik.ai.model.KnownProvider.OPENAI &&
        model.baseUrl.trimEnd('/') == "https://api.openai.com/v1" &&
        !apiKey.isNullOrBlank() &&
        !apiKey.startsWith("sk-")

private fun com.openai.models.ResponsesModel.extractModelId(): String? = when {
    isString() -> asString()
    isChat() -> asChat().asString()
    isOnly() -> asOnly().asString()
    else -> _json().flatMap { it.asString() }.orElse(null)
}

private fun JsonValue.asStringOrNull(): String? = asString().orElse(null)

internal fun jsonElementToAny(el: JsonElement): Any? = when (el) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        el.isString -> el.content
        el.booleanOrNull != null -> el.booleanOrNull
        el.longOrNull != null -> el.longOrNull
        el.doubleOrNull != null -> el.doubleOrNull
        else -> el.content
    }
    is JsonArray -> el.map { jsonElementToAny(it) }
    is JsonObject -> LinkedHashMap<String, Any?>().apply {
        for ((k, v) in el) {
            put(k, jsonElementToAny(v))
        }
    }
}

internal fun anyToJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(
        value.entries.mapNotNull { (k, v) ->
            k?.toString()?.let { key -> key to anyToJsonElement(v) }
        }.toMap(),
    )
    is Iterable<*> -> JsonArray(value.map { anyToJsonElement(it) })
    is Array<*> -> JsonArray(value.map { anyToJsonElement(it) })
    else -> JsonPrimitive(value.toString())
}
