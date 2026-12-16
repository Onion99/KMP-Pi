package dev.pi.ai.api

import com.openai.client.OpenAIClient
import com.openai.client.okhttp.OpenAIOkHttpClient
import com.openai.core.JsonValue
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
import com.openai.models.responses.ResponseFunctionToolCall
import com.openai.models.responses.ResponseInputContent
import com.openai.models.responses.ResponseInputImage
import com.openai.models.responses.ResponseInputItem
import com.openai.models.responses.ResponseInputText
import com.openai.models.responses.ToolChoiceOptions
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
import dev.pi.ai.util.collapseSystemMessages
import dev.pi.ai.util.contentText
import dev.pi.ai.util.getCurrentSystemPrompt
import dev.pi.ai.util.getCurrentTools
import dev.pi.ai.util.parseStreamingJson
import dev.pi.ai.util.parseToolCallArguments
import dev.pi.ai.util.sanitizeSurrogates
import dev.pi.ai.util.withoutInitialSystemMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Duration

/**
 * Official OpenAI Java SDK (`com.openai:openai-java`) adapter for Chat Completions (`openai-completions`).
 */
public class OpenAiSdkCompletionsApi(
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_COMPLETIONS

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val client = buildOpenAiSdkClient(model, options)
        val normalized = collapseSystemMessages(context)
        val params = buildChatCompletionParams(model, normalized, options)

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false
        var activeBlockType: String? = null
        var activeBlockIndex = -1

        val toolCallsByIndex = LinkedHashMap<Int, ToolCallAccHolder>()

        fun emitStartIfNeeded() {
            if (!started) {
                started = true
                stream.push(AssistantMessageEvent.Start(output))
            }
        }

        fun closeActiveBlock() {
            if (activeBlockType == "text" && activeBlockIndex in blocks.indices) {
                val txt = (blocks[activeBlockIndex] as TextContent).text
                output = output.copy(content = blocks.toList())
                stream.push(AssistantMessageEvent.TextEnd(activeBlockIndex, txt, output))
            } else if (activeBlockType == "thinking" && activeBlockIndex in blocks.indices) {
                val th = (blocks[activeBlockIndex] as ThinkingContent).thinking
                output = output.copy(content = blocks.toList())
                stream.push(AssistantMessageEvent.ThinkingEnd(activeBlockIndex, th, output))
            }
            activeBlockType = null
            activeBlockIndex = -1
        }

        try {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                client.chat().completions().createStreaming(params).use { responseStream ->
                    val cancelHandle = job.invokeOnCompletion { cause ->
                        if (cause != null) runCatching { responseStream.close() }
                    }
                    try {
                        val iter = responseStream.stream().iterator()
                        while (iter.hasNext()) {
                            coroutineContext.ensureActive()
                            val chunk = iter.next()
                            processChunk(
                                chunk = chunk,
                                model = model,
                                blocks = blocks,
                                toolCallsByIndex = toolCallsByIndex,
                                getOutput = { output },
                                setOutput = { output = it },
                                getActiveType = { activeBlockType },
                                setActiveType = { activeBlockType = it },
                                getActiveIdx = { activeBlockIndex },
                                setActiveIdx = { activeBlockIndex = it },
                                emitStartIfNeeded = ::emitStartIfNeeded,
                                closeActiveBlock = ::closeActiveBlock,
                                stream = stream,
                            )
                        }
                    } finally {
                        cancelHandle.dispose()
                    }
                }
            }
        } finally {
            runCatching { client.close() }
        }

        emitStartIfNeeded()
        closeActiveBlock()

        for ((_, acc) in toolCallsByIndex) {
            val parsed = parseToolCallArguments(acc.argsJson.toString())
            val tc = ToolCall(
                id = acc.id,
                name = acc.name,
                arguments = parsed.arguments,
                argumentsError = parsed.argumentsError,
            )
            blocks[acc.contentIndex] = tc
            output = output.copy(content = blocks.toList())
            stream.push(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, output))
        }

        val finalReason = when {
            output.stopReason != StopReason.PENDING -> output.stopReason
            toolCallsByIndex.isNotEmpty() -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = output.copy(content = blocks.toList(), stopReason = finalReason)
        stream.push(AssistantMessageEvent.Done(finalReason, finalMsg))
        stream.end(finalMsg)
    }

    private fun processChunk(
        chunk: ChatCompletionChunk,
        model: Model,
        blocks: MutableList<ContentBlock>,
        toolCallsByIndex: LinkedHashMap<Int, ToolCallAccHolder>,
        getOutput: () -> AssistantMessage,
        setOutput: (AssistantMessage) -> Unit,
        getActiveType: () -> String?,
        setActiveType: (String?) -> Unit,
        getActiveIdx: () -> Int,
        setActiveIdx: (Int) -> Unit,
        emitStartIfNeeded: () -> Unit,
        closeActiveBlock: () -> Unit,
        stream: AssistantMessageEventStream,
    ) {
        var output = getOutput()
        val id = chunk.id().orElse("")
        if (id.isNotEmpty() && output.responseId == null) {
            output = output.copy(responseId = id)
        }
        val respModel = chunk.model().orElse("")
        if (respModel.isNotEmpty() && output.responseModel == null) {
            output = output.copy(responseModel = respModel)
        }
        setOutput(output)

        emitStartIfNeeded()

        chunk.usage().ifPresent { u ->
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
            output = getOutput().copy(usage = usage.copy(cost = calculateCost(model, usage)))
            setOutput(output)
        }

        val choice = chunk.choices().orElse(emptyList()).firstOrNull() ?: return
        val delta = choice.delta().orElse(null) ?: return

        val reasoningDelta = extractReasoningDelta(delta)
        if (!reasoningDelta.isNullOrEmpty()) {
            if (getActiveType() != "thinking") {
                closeActiveBlock()
                blocks.add(ThinkingContent(""))
                setActiveIdx(blocks.lastIndex)
                setActiveType("thinking")
                output = getOutput().copy(content = blocks.toList())
                setOutput(output)
                stream.push(AssistantMessageEvent.ThinkingStart(getActiveIdx(), output))
            }
            val idx = getActiveIdx()
            val prev = blocks[idx] as ThinkingContent
            blocks[idx] = prev.copy(thinking = prev.thinking + reasoningDelta)
            output = getOutput().copy(content = blocks.toList())
            setOutput(output)
            stream.push(AssistantMessageEvent.ThinkingDelta(idx, reasoningDelta, output))
        }

        val textDelta = delta.content().orElse(null)
        if (!textDelta.isNullOrEmpty()) {
            if (getActiveType() != "text") {
                closeActiveBlock()
                blocks.add(TextContent(""))
                setActiveIdx(blocks.lastIndex)
                setActiveType("text")
                output = getOutput().copy(content = blocks.toList())
                setOutput(output)
                stream.push(AssistantMessageEvent.TextStart(getActiveIdx(), output))
            }
            val idx = getActiveIdx()
            val prev = blocks[idx] as TextContent
            blocks[idx] = prev.copy(text = prev.text + textDelta)
            output = getOutput().copy(content = blocks.toList())
            setOutput(output)
            stream.push(AssistantMessageEvent.TextDelta(idx, textDelta, output))
        }

        val tcDeltas = delta.toolCalls().orElse(null)
        if (!tcDeltas.isNullOrEmpty()) {
            closeActiveBlock()
            for (tc in tcDeltas) {
                val tcIdx = tc.index().orElse(0L).toInt()
                val tcId = tc.id().orElse(null)
                val fn = tc.function().orElse(null)
                val fnName = fn?.name()?.orElse(null)
                val fnArgs = fn?.arguments()?.orElse(null)

                val acc = toolCallsByIndex.getOrPut(tcIdx) {
                    val newId = tcId ?: "call_$tcIdx"
                    val newName = fnName ?: ""
                    blocks.add(ToolCall(id = newId, name = newName, arguments = JsonObject(emptyMap())))
                    val blockIdx = blocks.lastIndex
                    output = getOutput().copy(content = blocks.toList())
                    setOutput(output)
                    stream.push(AssistantMessageEvent.ToolCallStart(blockIdx, output))
                    ToolCallAccHolder(blockIdx, newId, newName)
                }
                if (!tcId.isNullOrEmpty()) acc.id = tcId
                if (!fnName.isNullOrEmpty()) acc.name = fnName
                if (!fnArgs.isNullOrEmpty()) {
                    acc.argsJson.append(fnArgs)
                    blocks[acc.contentIndex] = ToolCall(
                        id = acc.id,
                        name = acc.name,
                        arguments = parseStreamingJson(acc.argsJson.toString()),
                    )
                    output = getOutput().copy(content = blocks.toList())
                    setOutput(output)
                    stream.push(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, fnArgs, output))
                }
            }
        }

        choice.finishReason().ifPresent { fr ->
            val raw = fr.asString()
            val mapped = when (raw) {
                "stop" -> StopReason.STOP
                "length" -> StopReason.LENGTH
                "tool_calls", "function_call" -> StopReason.TOOL_USE
                "content_filter" -> StopReason.ERROR
                else -> StopReason.STOP
            }
            output = getOutput().copy(rawStopReason = raw, stopReason = mapped)
            setOutput(output)
        }
    }

    private fun extractReasoningDelta(delta: ChatCompletionChunk.Choice.Delta): String? {
        val props = delta._allProperties()
        for (key in listOf("reasoning_content", "reasoning", "reasoning_text")) {
            val value = props[key]?.asStringOrNull()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    private fun buildChatCompletionParams(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): ChatCompletionCreateParams {
        val builder = ChatCompletionCreateParams.builder()
            .model(model.id)
            .streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build())

        val systemPrompt = getCurrentSystemPrompt(context.messages)
        if (systemPrompt.isNotEmpty()) {
            val cleaned = sanitizeSurrogates(systemPrompt)
            if (model.reasoning) {
                builder.addDeveloperMessage(cleaned)
            } else {
                builder.addSystemMessage(cleaned)
            }
        }

        for (msg in withoutInitialSystemMessage(context.messages)) {
            when (msg) {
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
                }
                is AssistantMessage -> {
                    val assistantBuilder = ChatCompletionAssistantMessageParam.builder()
                    val text = msg.textContent()
                    if (text.isNotEmpty()) {
                        assistantBuilder.content(sanitizeSurrogates(text))
                    }
                    for (tc in msg.toolCalls()) {
                        assistantBuilder.addToolCall(
                            ChatCompletionMessageFunctionToolCall.builder()
                                .id(tc.id)
                                .function(
                                    ChatCompletionMessageFunctionToolCall.Function.builder()
                                        .name(tc.name)
                                        .arguments(PiAiJson.encodeToString(tc.arguments))
                                        .build(),
                                )
                                .build(),
                        )
                    }
                    builder.addMessage(assistantBuilder.build())
                }
                is ToolResultMessage -> {
                    val text = contentText(msg.content).ifEmpty { "(no output)" }
                    builder.addMessage(
                        ChatCompletionToolMessageParam.builder()
                            .toolCallId(msg.toolCallId)
                            .content(sanitizeSurrogates(text))
                            .build(),
                    )
                }
                else -> Unit
            }
        }

        val maxTok = options.maxTokens ?: model.maxTokens.takeIf { it > 0 }
        if (maxTok != null) {
            builder.maxCompletionTokens(maxTok.toLong())
        }
        options.temperature?.let { builder.temperature(it) }

        val tools = getCurrentTools(context.messages)
        if (tools.isNotEmpty()) {
            for (tool in tools) {
                val paramsBuilder = FunctionParameters.builder()
                tool.parameters.forEach { (k, v) ->
                    paramsBuilder.putAdditionalProperty(k, JsonValue.from(jsonElementToAny(v)))
                }
                builder.addTool(
                    ChatCompletionFunctionTool.builder()
                        .function(
                            FunctionDefinition.builder()
                                .name(tool.name)
                                .description(tool.description)
                                .parameters(paramsBuilder.build())
                                .build(),
                        )
                        .build(),
                )
            }
            when (options.toolChoice) {
                ToolChoice.AUTO -> builder.toolChoice(ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.AUTO))
                ToolChoice.NONE -> builder.toolChoice(ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.NONE))
                null -> Unit
            }
        }

        val reasoning = options.reasoning
        if (model.reasoning && reasoning != null && reasoning != ThinkingLevel.OFF) {
            val effort = mapReasoningEffort(clampThinkingLevel(model, reasoning))
            if (effort != null) {
                builder.reasoningEffort(effort)
            }
        }

        options.samplingParams?.forEach { (k, v) ->
            builder.putAdditionalBodyProperty(k, JsonValue.from(jsonElementToAny(v)))
        }

        return builder.build()
    }

    private data class ToolCallAccHolder(
        val contentIndex: Int,
        var id: String,
        var name: String,
        val argsJson: StringBuilder = StringBuilder(),
    )
}

/**
 * Official OpenAI Java SDK (`com.openai:openai-java`) adapter for Responses API (`openai-responses`).
 */
public class OpenAiSdkResponsesApi(
    private val scope: CoroutineScope,
) : ApiStreamProvider {
    override val api: String = KnownApi.OPENAI_RESPONSES

    override fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions,
    ): AssistantMessageEventStream = launchProviderStream(scope, model) { stream, initial ->
        val client = buildOpenAiSdkClient(model, options)
        val normalized = collapseSystemMessages(context)
        val params = buildResponseCreateParams(model, normalized, options)

        val blocks = mutableListOf<ContentBlock>()
        var output = initial
        var started = false

        data class ToolItemAcc(
            val contentIndex: Int,
            val callId: String,
            val name: String,
            val argsJson: StringBuilder = StringBuilder(),
        )
        val toolItemsById = LinkedHashMap<String, ToolItemAcc>()
        var activeTextIdx = -1
        var activeThinkingIdx = -1

        fun emitStartIfNeeded() {
            if (!started) {
                started = true
                stream.push(AssistantMessageEvent.Start(output))
            }
        }

        try {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                client.responses().createStreaming(params).use { responseStream ->
                    val cancelHandle = job.invokeOnCompletion { cause ->
                        if (cause != null) runCatching { responseStream.close() }
                    }
                    try {
                        val iter = responseStream.stream().iterator()
                        while (iter.hasNext()) {
                            coroutineContext.ensureActive()
                            val ev = iter.next()

                            ev.created().ifPresent { created ->
                                val resp = created.response().orElse(null)
                                output = output.copy(
                                    responseId = resp?.id()?.orElse(null)?.takeIf { it.isNotEmpty() } ?: output.responseId,
                                    responseModel = resp?.model()?.orElse(null)?.extractModelId()?.takeIf { it.isNotEmpty() }
                                        ?: output.responseModel,
                                )
                                emitStartIfNeeded()
                            }

                            ev.outputItemAdded().ifPresent { added ->
                                emitStartIfNeeded()
                                val item = added.item().orElse(null) ?: return@ifPresent
                                when {
                                    item.isMessage() -> {
                                        blocks.add(TextContent(""))
                                        activeTextIdx = blocks.lastIndex
                                        output = output.copy(content = blocks.toList())
                                        stream.push(AssistantMessageEvent.TextStart(activeTextIdx, output))
                                    }
                                    item.isReasoning() -> {
                                        blocks.add(ThinkingContent(""))
                                        activeThinkingIdx = blocks.lastIndex
                                        output = output.copy(content = blocks.toList())
                                        stream.push(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                                    }
                                    item.isFunctionCall() -> {
                                        val fc = item.asFunctionCall()
                                        val itemId = fc.id().orElse("fc_${blocks.size}")
                                        val callId = fc.callId().orElse("").ifEmpty { itemId }
                                        val name = fc.name().orElse("")
                                        blocks.add(ToolCall(id = callId, name = name, arguments = JsonObject(emptyMap())))
                                        val idx = blocks.lastIndex
                                        toolItemsById[itemId] = ToolItemAcc(idx, callId, name)
                                        output = output.copy(content = blocks.toList())
                                        stream.push(AssistantMessageEvent.ToolCallStart(idx, output))
                                    }
                                }
                            }

                            ev.outputTextDelta().ifPresent { textDelta ->
                                emitStartIfNeeded()
                                val delta = textDelta.delta().orElse("")
                                if (delta.isEmpty()) return@ifPresent
                                if (activeTextIdx < 0) {
                                    blocks.add(TextContent(""))
                                    activeTextIdx = blocks.lastIndex
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.TextStart(activeTextIdx, output))
                                }
                                val prev = blocks[activeTextIdx] as TextContent
                                blocks[activeTextIdx] = prev.copy(text = prev.text + delta)
                                output = output.copy(content = blocks.toList())
                                stream.push(AssistantMessageEvent.TextDelta(activeTextIdx, delta, output))
                            }

                            ev.outputTextDone().ifPresent { textDone ->
                                if (activeTextIdx in blocks.indices) {
                                    val full = textDone.text().orElse("").ifEmpty { (blocks[activeTextIdx] as TextContent).text }
                                    blocks[activeTextIdx] = TextContent(full)
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.TextEnd(activeTextIdx, full, output))
                                    activeTextIdx = -1
                                }
                            }

                            ev.reasoningSummaryTextDelta().ifPresent { rd ->
                                emitStartIfNeeded()
                                val delta = rd.delta().orElse("")
                                if (delta.isEmpty()) return@ifPresent
                                if (activeThinkingIdx < 0) {
                                    blocks.add(ThinkingContent(""))
                                    activeThinkingIdx = blocks.lastIndex
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                                }
                                val prev = blocks[activeThinkingIdx] as ThinkingContent
                                blocks[activeThinkingIdx] = prev.copy(thinking = prev.thinking + delta)
                                output = output.copy(content = blocks.toList())
                                stream.push(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, delta, output))
                            }

                            ev.reasoningSummaryTextDone().ifPresent { rd ->
                                if (activeThinkingIdx in blocks.indices) {
                                    val full = rd.text().orElse("").ifEmpty { (blocks[activeThinkingIdx] as ThinkingContent).thinking }
                                    blocks[activeThinkingIdx] = ThinkingContent(full)
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                                    activeThinkingIdx = -1
                                }
                            }

                            ev.reasoningTextDelta().ifPresent { rd ->
                                emitStartIfNeeded()
                                val delta = rd.delta().orElse("")
                                if (delta.isEmpty()) return@ifPresent
                                if (activeThinkingIdx < 0) {
                                    blocks.add(ThinkingContent(""))
                                    activeThinkingIdx = blocks.lastIndex
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.ThinkingStart(activeThinkingIdx, output))
                                }
                                val prev = blocks[activeThinkingIdx] as ThinkingContent
                                blocks[activeThinkingIdx] = prev.copy(thinking = prev.thinking + delta)
                                output = output.copy(content = blocks.toList())
                                stream.push(AssistantMessageEvent.ThinkingDelta(activeThinkingIdx, delta, output))
                            }

                            ev.reasoningTextDone().ifPresent { rd ->
                                if (activeThinkingIdx in blocks.indices) {
                                    val full = rd.text().orElse("").ifEmpty { (blocks[activeThinkingIdx] as ThinkingContent).thinking }
                                    blocks[activeThinkingIdx] = ThinkingContent(full)
                                    output = output.copy(content = blocks.toList())
                                    stream.push(AssistantMessageEvent.ThinkingEnd(activeThinkingIdx, full, output))
                                    activeThinkingIdx = -1
                                }
                            }

                            ev.functionCallArgumentsDelta().ifPresent { fcd ->
                                val itemId = fcd.itemId().orElse("")
                                val acc = toolItemsById[itemId] ?: return@ifPresent
                                val delta = fcd.delta().orElse("")
                                if (delta.isEmpty()) return@ifPresent
                                acc.argsJson.append(delta)
                                blocks[acc.contentIndex] = ToolCall(
                                    id = acc.callId,
                                    name = acc.name,
                                    arguments = parseStreamingJson(acc.argsJson.toString()),
                                )
                                output = output.copy(content = blocks.toList())
                                stream.push(AssistantMessageEvent.ToolCallDelta(acc.contentIndex, delta, output))
                            }

                            ev.functionCallArgumentsDone().ifPresent { fcd ->
                                val itemId = fcd.itemId().orElse("")
                                val acc = toolItemsById[itemId] ?: return@ifPresent
                                val raw = fcd.arguments().orElse("").ifEmpty { acc.argsJson.toString() }
                                val parsed = parseToolCallArguments(raw)
                                val tc = ToolCall(
                                    id = acc.callId,
                                    name = acc.name,
                                    arguments = parsed.arguments,
                                    argumentsError = parsed.argumentsError,
                                )
                                blocks[acc.contentIndex] = tc
                                output = output.copy(content = blocks.toList())
                                stream.push(AssistantMessageEvent.ToolCallEnd(acc.contentIndex, tc, output))
                            }

                            ev.completed().ifPresent { completed ->
                                val resp = completed.response().orElse(null)
                                if (resp != null) {
                                    applyResponseUsage(resp, model)?.let { output = output.copy(usage = it) }
                                }
                                val status = resp?.status()?.map { it.asString() }?.orElse("completed") ?: "completed"
                                val reason = if (blocks.any { it is ToolCall }) StopReason.TOOL_USE else StopReason.STOP
                                output = output.copy(rawStopReason = status, stopReason = reason)
                            }

                            ev.incomplete().ifPresent { incomplete ->
                                val resp = incomplete.response().orElse(null)
                                if (resp != null) {
                                    applyResponseUsage(resp, model)?.let { output = output.copy(usage = it) }
                                }
                                val status = resp?.status()?.map { it.asString() }?.orElse("incomplete") ?: "incomplete"
                                output = output.copy(rawStopReason = status, stopReason = StopReason.LENGTH)
                            }

                            ev.failed().ifPresent { failed ->
                                val errMsg = failed.response().orElse(null)
                                    ?.error()?.orElse(null)
                                    ?.message()?.orElse(null)
                                    ?: "OpenAI Responses failed"
                                throw IllegalStateException(errMsg)
                            }

                            ev.error().ifPresent { err ->
                                throw IllegalStateException(err.message().orElse("OpenAI Responses error"))
                            }
                        }
                    } finally {
                        cancelHandle.dispose()
                    }
                }
            }
        } finally {
            runCatching { client.close() }
        }

        emitStartIfNeeded()
        val finalReason = when {
            output.stopReason != StopReason.PENDING -> output.stopReason
            blocks.any { it is ToolCall } -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        val finalMsg = output.copy(content = blocks.toList(), stopReason = finalReason)
        stream.push(AssistantMessageEvent.Done(finalReason, finalMsg))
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

        val inputItems = convertInputItems(withoutInitialSystemMessage(context.messages))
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
                val paramsBuilder = FunctionTool.Parameters.builder()
                tool.parameters.forEach { (k, v) ->
                    paramsBuilder.putAdditionalProperty(k, JsonValue.from(jsonElementToAny(v)))
                }
                builder.addTool(
                    FunctionTool.builder()
                        .name(tool.name)
                        .description(tool.description)
                        .parameters(paramsBuilder.build())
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
        if (model.reasoning && reasoning != null && reasoning != ThinkingLevel.OFF) {
            val effort = mapReasoningEffort(clampThinkingLevel(model, reasoning))
            if (effort != null) {
                builder.reasoning(
                    Reasoning.builder()
                        .effort(effort)
                        .summary(Reasoning.Summary.AUTO)
                        .build(),
                )
            }
        }

        options.samplingParams?.forEach { (k, v) ->
            builder.putAdditionalBodyProperty(k, JsonValue.from(jsonElementToAny(v)))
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
                    val text = msg.textContent()
                    if (text.isNotEmpty()) {
                        items += ResponseInputItem.ofEasyInputMessage(
                            EasyInputMessage.builder()
                                .role(EasyInputMessage.Role.ASSISTANT)
                                .content(sanitizeSurrogates(text))
                                .build(),
                        )
                    }
                    for (tc in msg.toolCalls()) {
                        items += ResponseInputItem.ofFunctionCall(
                            ResponseFunctionToolCall.builder()
                                .callId(tc.id)
                                .name(tc.name)
                                .arguments(PiAiJson.encodeToString(tc.arguments))
                                .build(),
                        )
                    }
                }
                is ToolResultMessage -> {
                    items += ResponseInputItem.ofFunctionCallOutput(
                        ResponseInputItem.FunctionCallOutput.builder()
                            .callId(msg.toolCallId)
                            .output(sanitizeSurrogates(contentText(msg.content).ifEmpty { "(no output)" }))
                            .build(),
                    )
                }
                else -> Unit
            }
        }
        return items
    }
}

private fun buildOpenAiSdkClient(model: Model, options: SimpleStreamOptions): OpenAIClient {
    val apiKey = resolveApiKey(model, options)
    val mergedHeaders = mergeRequestHeaders(
        defaults = emptyMap(),
        modelHeaders = model.headers,
        optionHeaders = options.headers,
    )
    if (apiKey.isNullOrBlank() && mergedHeaders.keys.none { it.equals("authorization", ignoreCase = true) }) {
        throw IllegalStateException("No API key for provider: ${model.provider}. Run `pi auth login ${model.provider}` or set OPENAI_API_KEY.")
    }

    val builder = OpenAIOkHttpClient.builder()
        .apiKey(apiKey ?: "placeholder")
        .maxRetries(options.maxRetries ?: 2)
        .timeout(Duration.ofMinutes(10))

    if (model.baseUrl.isNotBlank()) {
        builder.baseUrl(model.baseUrl.trimEnd('/'))
    }
    for ((k, v) in mergedHeaders) {
        builder.putHeader(k, v)
    }
    return builder.build()
}

private fun mapReasoningEffort(level: ThinkingLevel): ReasoningEffort? = when (level) {
    ThinkingLevel.OFF -> null
    ThinkingLevel.MINIMAL -> ReasoningEffort.MINIMAL
    ThinkingLevel.LOW -> ReasoningEffort.LOW
    ThinkingLevel.MEDIUM -> ReasoningEffort.MEDIUM
    ThinkingLevel.HIGH -> ReasoningEffort.HIGH
    ThinkingLevel.XHIGH -> ReasoningEffort.XHIGH
    ThinkingLevel.MAX -> ReasoningEffort.MAX
}

private fun isChatGptDirectSignIn(model: Model, apiKey: String?): Boolean =
    model.provider == dev.pi.ai.model.KnownProvider.OPENAI &&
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
