package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.Context
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.stream.EventStream
import dev.pik.ai.util.ToolStateChanges
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentTools
import dev.pik.ai.util.getToolStateChanges
import dev.pik.ai.util.normalizeContext
import dev.pik.ai.util.validateToolArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.time.TimeSource

/**
 * Start an agent loop with new prompt message(s), emitting lifecycle events to [emit].
 * Returns all new messages produced during this run (including initial prompt & tool-delta system messages).
 */
public suspend fun runAgentLoop(
    prompts: List<AgentMessage>,
    context: AgentContext,
    config: AgentLoopConfig,
    emit: AgentEventSink,
    streamFn: StreamFn,
): List<AgentMessage> {
    val initialMessages = declareToolChanges(context, prompts)
    val newMessages = MessageHistory(initialMessages)
    val combined = ArrayList<AgentMessage>(context.messages.size + initialMessages.size).apply {
        addAll(context.messages)
        addAll(initialMessages)
    }
    val currentContext = AgentContext(
        messages = combined,
        tools = context.tools,
    )

    if (!currentCoroutineContext().isActive) {
        withContext(NonCancellable) {
            emit(AgentEvent.AgentStart)
            emit(AgentEvent.TurnStart)
            for (m in initialMessages) {
                emit(AgentEvent.MessageStart(m))
                emit(AgentEvent.MessageEnd(m))
            }
            emitPreStreamAbortTurn(currentContext, newMessages, config, emit, "Operation aborted")
            emit(AgentEvent.AgentEnd(newMessages.snapshot))
        }
        return newMessages.snapshot
    }

    var agentStarted = false
    var turnStarted = false
    var emittedPromptCount = 0
    var openPromptMessage: AgentMessage? = null
    try {
        agentStarted = true
        emit(AgentEvent.AgentStart)
        turnStarted = true
        emit(AgentEvent.TurnStart)
        for (msg in initialMessages) {
            currentCoroutineContext().ensureActive()
            openPromptMessage = msg
            emit(AgentEvent.MessageStart(msg))
            openPromptMessage = null
            emittedPromptCount++
            withContext(NonCancellable) {
                emit(AgentEvent.MessageEnd(msg))
            }
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) {
            if (!agentStarted) emit(AgentEvent.AgentStart)
            if (!turnStarted) emit(AgentEvent.TurnStart)
            val openMsg = openPromptMessage
            if (openMsg != null) {
                emit(AgentEvent.MessageEnd(openMsg))
                emittedPromptCount++
            }
            for (i in emittedPromptCount until initialMessages.size) {
                val m = initialMessages[i]
                emit(AgentEvent.MessageStart(m))
                emit(AgentEvent.MessageEnd(m))
            }
            emitPreStreamAbortTurn(currentContext, newMessages, config, emit, e.message ?: "Operation aborted")
            emit(AgentEvent.AgentEnd(newMessages.snapshot))
        }
        return newMessages.snapshot
    }

    runLoop(currentContext, newMessages, config, emit, streamFn, initialDeclaredTools = context.tools)
    return newMessages.snapshot
}

/**
 * Continue an agent loop from existing [context] without adding new prompt messages.
 */
public suspend fun runAgentLoopContinue(
    context: AgentContext,
    config: AgentLoopConfig,
    emit: AgentEventSink,
    streamFn: StreamFn,
): List<AgentMessage> {
    require(context.messages.isNotEmpty()) { "Cannot continue: no messages in context" }
    require(context.messages.last().role != "assistant") { "Cannot continue from message role: assistant" }

    val newMessages = MessageHistory()
    val currentContext = AgentContext(
        messages = context.messages.toMutableList(),
        tools = context.tools,
    )

    if (!currentCoroutineContext().isActive) {
        withContext(NonCancellable) {
            emit(AgentEvent.AgentStart)
            emit(AgentEvent.TurnStart)
            emitPreStreamAbortTurn(currentContext, newMessages, config, emit, "Operation aborted")
            emit(AgentEvent.AgentEnd(newMessages.snapshot))
        }
        return newMessages.snapshot
    }

    var agentStarted = false
    var turnStarted = false
    try {
        agentStarted = true
        emit(AgentEvent.AgentStart)
        turnStarted = true
        emit(AgentEvent.TurnStart)
    } catch (e: CancellationException) {
        withContext(NonCancellable) {
            if (!agentStarted) emit(AgentEvent.AgentStart)
            if (!turnStarted) emit(AgentEvent.TurnStart)
            emitPreStreamAbortTurn(currentContext, newMessages, config, emit, e.message ?: "Operation aborted")
            emit(AgentEvent.AgentEnd(newMessages.snapshot))
        }
        return newMessages.snapshot
    }

    runLoop(currentContext, newMessages, config, emit, streamFn)
    return newMessages.snapshot
}

private suspend fun emitPreStreamAbortTurn(
    currentContext: AgentContext,
    newMessages: MessageHistory,
    config: AgentLoopConfig,
    emit: AgentEventSink,
    reason: String,
) {
    val abortedMsg = AssistantMessage(
        content = emptyList(),
        api = config.model.api,
        provider = config.model.provider,
        model = config.model.id,
        usage = Usage.empty(),
        stopReason = StopReason.ABORTED,
        errorMessage = reason,
        thinkingLevel = config.reasoning ?: ThinkingLevel.OFF,
        timestamp = currentTimeMillis(),
    )
    val aborted = abortedMsg.toAgentMessage()
    currentContext.messages.add(aborted)
    newMessages.add(aborted)
    emit(AgentEvent.MessageStart(aborted))
    emit(AgentEvent.MessageEnd(aborted))
    val turnCtx = AgentTurnContext(
        message = abortedMsg,
        toolResults = emptyList(),
        context = currentContext,
        newMessages = newMessages.snapshot,
    )
    config.finishTurn?.invoke(turnCtx)
    emit(AgentEvent.TurnEnd(aborted, emptyList()))
}

/**
 * Convenience stream wrapper around [runAgentLoop] matching TS `agentLoop()`.
 */
public fun CoroutineScope.agentLoop(
    prompts: List<AgentMessage>,
    context: AgentContext,
    config: AgentLoopConfig,
    streamFn: StreamFn,
): EventStream<AgentEvent, List<AgentMessage>> {
    val stream = EventStream<AgentEvent, List<AgentMessage>>(
        isComplete = { it is AgentEvent.AgentEnd },
        extractResult = { (it as? AgentEvent.AgentEnd)?.messages ?: emptyList() },
    )
    val job = launch {
        try {
            val result = runAgentLoop(prompts, context, config, { stream.send(it) }, streamFn)
            stream.end(result)
        } catch (e: CancellationException) {
            stream.end(null)
            throw e
        } catch (e: Throwable) {
            stream.fail(e)
        }
    }
    stream.attachJob(job)
    return stream
}

/**
 * Convenience stream wrapper around [runAgentLoopContinue] matching TS `agentLoopContinue()`.
 */
public fun CoroutineScope.agentLoopContinue(
    context: AgentContext,
    config: AgentLoopConfig,
    streamFn: StreamFn,
): EventStream<AgentEvent, List<AgentMessage>> {
    require(context.messages.isNotEmpty()) { "Cannot continue: no messages in context" }
    require(context.messages.last().role != "assistant") { "Cannot continue from message role: assistant" }

    val stream = EventStream<AgentEvent, List<AgentMessage>>(
        isComplete = { it is AgentEvent.AgentEnd },
        extractResult = { (it as? AgentEvent.AgentEnd)?.messages ?: emptyList() },
    )
    val job = launch {
        try {
            val result = runAgentLoopContinue(context, config, { stream.send(it) }, streamFn)
            stream.end(result)
        } catch (e: CancellationException) {
            stream.end(null)
            throw e
        } catch (e: Throwable) {
            stream.fail(e)
        }
    }
    stream.attachJob(job)
    return stream
}

/**
 * Run a single tool call through the same pipeline as the agent loop:
 * prepareArguments -> schema validation -> beforeToolCall -> execute -> afterToolCall.
 */
public suspend fun runToolCall(
    toolCall: ToolCall,
    tools: List<AgentTool>,
    assistantMessage: AssistantMessage,
    context: AgentContext,
    beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)? = null,
    afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)? = null,
    onUpdate: suspend (AgentToolResult) -> Unit = {},
): AgentToolCallOutcome {
    val prep = prepareToolCall(context, assistantMessage, toolCall, beforeToolCall, tools)
    return when (prep) {
        is ToolCallPreparation.Immediate -> AgentToolCallOutcome(toolCall, prep.result, prep.isError)
        is ToolCallPreparation.Prepared -> {
            val executed = executePreparedToolCall(prep, onUpdate)
            finalizeExecutedToolCall(context, assistantMessage, prep, executed, afterToolCall)
        }
    }
}

private suspend fun runLoop(
    initialContext: AgentContext,
    newMessages: MessageHistory,
    initialConfig: AgentLoopConfig,
    emit: AgentEventSink,
    streamFn: StreamFn,
    initialDeclaredTools: List<AgentTool>? = null,
) {
    var currentContext = initialContext
    var config = initialConfig
    var lastCompletedTurn: AgentTurnContext? = null
    var explicitContinuation = false
    var pendingMessages: List<AgentMessage> = emptyList()
    var initialSteeringPolled = false
    var lastDeclaredTools: List<AgentTool>? = initialDeclaredTools

    while (true) {
        var hasMoreToolCalls = true

        while (hasMoreToolCalls || pendingMessages.isNotEmpty()) {
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    if (lastCompletedTurn == null) {
                        emitPreStreamAbortTurn(currentContext, newMessages, config, emit, "Operation aborted")
                    }
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                return
            }

            var turnStarted = lastCompletedTurn == null
            var openInjectedMessage: AgentMessage? = null
            try {
                if (!initialSteeringPolled) {
                    initialSteeringPolled = true
                    pendingMessages = config.getSteeringMessages?.invoke().orEmpty()
                }
                var preparedMessages: List<AgentMessage> = emptyList()
                if (lastCompletedTurn != null) {
                    val nextUpdate = config.prepareNextTurn?.invoke(lastCompletedTurn)
                    if (nextUpdate != null) {
                        if (nextUpdate.context != null) {
                            currentContext = nextUpdate.context
                            lastDeclaredTools = null
                        }
                        preparedMessages = nextUpdate.messages.orEmpty()
                        config = config.copy(
                            model = nextUpdate.model ?: config.model,
                            reasoning = when (nextUpdate.thinkingLevel) {
                                null -> config.reasoning
                                ThinkingLevel.OFF -> null
                                else -> nextUpdate.thinkingLevel
                            },
                        )
                    }
                    if (pendingMessages.isEmpty()) {
                        pendingMessages = config.getSteeringMessages?.invoke().orEmpty()
                    }
                    currentCoroutineContext().ensureActive()
                    turnStarted = true
                    emit(AgentEvent.TurnStart)
                }

                val incomingMessages = if (preparedMessages.isEmpty()) pendingMessages else preparedMessages + pendingMessages
                val needsToolDiff = lastDeclaredTools !== currentContext.tools ||
                    incomingMessages.any { it.role == "system" }
                val toInject = if (needsToolDiff) {
                    lastDeclaredTools = currentContext.tools
                    declareToolChanges(currentContext, incomingMessages)
                } else {
                    incomingMessages
                }
                for (msg in toInject) {
                    currentCoroutineContext().ensureActive()
                    openInjectedMessage = msg
                    emit(AgentEvent.MessageStart(msg))
                    openInjectedMessage = null
                    currentContext.messages.add(msg)
                    newMessages.add(msg)
                    withContext(NonCancellable) {
                        emit(AgentEvent.MessageEnd(msg))
                    }
                }
                pendingMessages = emptyList()

                val requestUpdate = config.prepareRequest?.invoke(
                    PrepareRequestContext(
                        context = currentContext,
                        model = config.model,
                        thinkingLevel = config.reasoning ?: ThinkingLevel.OFF,
                    ),
                )
                if (requestUpdate != null) {
                    if (requestUpdate.context != null) {
                        currentContext = requestUpdate.context
                        lastDeclaredTools = null
                    }
                    config = config.copy(
                        model = requestUpdate.model ?: config.model,
                        reasoning = when (requestUpdate.thinkingLevel) {
                            null -> config.reasoning
                            ThinkingLevel.OFF -> null
                            else -> requestUpdate.thinkingLevel
                        },
                    )
                    // If prepareRequest replaced context/tools, emit tool-change delta BEFORE this turn's LLM call
                    if (lastDeclaredTools !== currentContext.tools) {
                        lastDeclaredTools = currentContext.tools
                        val extraToolUpdates = declareToolChanges(currentContext, emptyList())
                        for (msg in extraToolUpdates) {
                            currentCoroutineContext().ensureActive()
                            openInjectedMessage = msg
                            emit(AgentEvent.MessageStart(msg))
                            openInjectedMessage = null
                            currentContext.messages.add(msg)
                            newMessages.add(msg)
                            withContext(NonCancellable) {
                                emit(AgentEvent.MessageEnd(msg))
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val openMsg = openInjectedMessage
                    if (openMsg != null) {
                        emit(AgentEvent.MessageEnd(openMsg))
                        currentContext.messages.add(openMsg)
                        newMessages.add(openMsg)
                    }
                    if (turnStarted) {
                        emitPreStreamAbortTurn(
                            currentContext,
                            newMessages,
                            config,
                            emit,
                            e.message ?: "Operation aborted",
                        )
                    }
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                return
            }

            val assistantMsg = streamAssistantResponse(currentContext, config, emit, streamFn)
            val assistantAgentMsg = assistantMsg.toAgentMessage()
            newMessages.add(assistantAgentMsg)

            if (assistantMsg.stopReason == StopReason.ERROR || assistantMsg.stopReason == StopReason.ABORTED) {
                val turnCtx = AgentTurnContext(
                    message = assistantMsg,
                    toolResults = emptyList(),
                    context = currentContext,
                    newMessages = newMessages.snapshot,
                )
                lastCompletedTurn = turnCtx
                withContext(NonCancellable) {
                    config.finishTurn?.invoke(turnCtx)
                    emit(AgentEvent.TurnEnd(assistantAgentMsg, emptyList()))
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                return
            }

            val toolCalls = assistantMsg.toolCalls()
            val toolResults = mutableListOf<ToolResultMessage>()
            hasMoreToolCalls = false
            var cancelledDuringTools = false
            var localCancelDuringTools: CancellationException? = null
            if (toolCalls.isNotEmpty()) {
                val batch = if (assistantMsg.stopReason == StopReason.LENGTH) {
                    failToolCallsFromTruncatedMessage(toolCalls, emit)
                } else {
                    executeToolCalls(currentContext, assistantMsg, toolCalls, config, emit)
                }
                toolResults.addAll(batch.messages)
                cancelledDuringTools = batch.cancelled
                localCancelDuringTools = batch.localCancelException
                hasMoreToolCalls = !batch.terminate && !batch.cancelled
                for (tr in batch.messages) {
                    val agentTr = tr.toAgentMessage()
                    currentContext.messages.add(agentTr)
                    newMessages.add(agentTr)
                }
            }

            val turnCtx = AgentTurnContext(
                message = assistantMsg,
                toolResults = toolResults.toList(),
                context = currentContext,
                newMessages = newMessages.snapshot,
            )
            lastCompletedTurn = turnCtx
            if (cancelledDuringTools || !currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    config.finishTurn?.invoke(turnCtx)
                    emit(AgentEvent.TurnEnd(assistantAgentMsg, toolResults.toList()))
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                localCancelDuringTools?.let { throw it }
                return
            }

            val decision = try {
                config.finishTurn?.invoke(turnCtx)
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    emit(AgentEvent.TurnEnd(assistantAgentMsg, toolResults.toList()))
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                return
            }
            emit(AgentEvent.TurnEnd(assistantAgentMsg, toolResults.toList()))

            if (decision == AgentTurnDecision.END) {
                emit(AgentEvent.AgentEnd(newMessages.snapshot))
                return
            }

            explicitContinuation = decision == AgentTurnDecision.CONTINUE
            pendingMessages = try {
                config.getSteeringMessages?.invoke().orEmpty()
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    emit(AgentEvent.AgentEnd(newMessages.snapshot))
                }
                return
            }
            if (hasMoreToolCalls || pendingMessages.isNotEmpty()) {
                explicitContinuation = false
            }
        }

        val followUps = try {
            config.getFollowUpMessages?.invoke().orEmpty()
        } catch (_: CancellationException) {
            withContext(NonCancellable) {
                emit(AgentEvent.AgentEnd(newMessages.snapshot))
            }
            return
        }
        if (followUps.isNotEmpty()) {
            explicitContinuation = false
            pendingMessages = followUps
            continue
        }

        if (explicitContinuation) {
            explicitContinuation = false
            continue
        }

        break
    }

    emit(AgentEvent.AgentEnd(newMessages.snapshot))
}

internal fun declareToolChanges(
    context: AgentContext,
    pendingMessages: List<AgentMessage>,
): List<AgentMessage> {
    val systemIndex = pendingMessages.indexOfLast { it.role == "system" }
    val pendingSys = if (systemIndex >= 0) pendingMessages[systemIndex].asSystemOrNull() else null

    val baseline = if (pendingSys != null) {
        pendingMessages.mapIndexed { idx, msg ->
            if (idx == systemIndex) withToolChanges(pendingSys, ToolStateChanges()).toAgentMessage() else msg
        }
    } else {
        pendingMessages
    }

    val combinedLlm = ArrayList<dev.pik.ai.model.Message>(context.messages.size + baseline.size)
    for (msg in context.messages) {
        msg.asLlmOrNull()?.let { combinedLlm.add(it) }
    }
    for (msg in baseline) {
        msg.asLlmOrNull()?.let { combinedLlm.add(it) }
    }
    val changes = getToolStateChanges(
        previous = getCurrentTools(combinedLlm),
        current = context.tools.map { it.toToolDeclaration() },
    )

    if (pendingSys != null) {
        if (changes.isEmpty && pendingSys.toolsAdded.isNullOrEmpty() && pendingSys.toolsRemoved.isNullOrEmpty()) {
            return pendingMessages
        }
        return baseline.mapIndexed { idx, msg ->
            if (idx == systemIndex) withToolChanges(pendingSys, changes).toAgentMessage() else msg
        }
    }
    if (changes.isEmpty) return pendingMessages

    val update = withToolChanges(SystemMessage(content = emptyList(), timestamp = currentTimeMillis()), changes).toAgentMessage()
    val insertIdx = pendingMessages.indexOfFirst { it.role != "system" }.let { if (it == -1) pendingMessages.size else it }
    return pendingMessages.subList(0, insertIdx) + update + pendingMessages.subList(insertIdx, pendingMessages.size)
}

private fun withToolChanges(message: SystemMessage, changes: ToolStateChanges): SystemMessage =
    message.copy(
        toolsAdded = changes.toolsAdded.takeIf { it.isNotEmpty() },
        toolsRemoved = changes.toolsRemoved.takeIf { it.isNotEmpty() },
    )

private suspend fun streamAssistantResponse(
    context: AgentContext,
    config: AgentLoopConfig,
    emit: AgentEventSink,
    streamFn: StreamFn,
): AssistantMessage {
    val requestedThinkingLevel = config.reasoning ?: ThinkingLevel.OFF
    var response: AssistantMessageEventStream? = null
    var partialMessage: AssistantMessage? = null
    var lastWrappedPartial: AgentMessage? = null
    var addedPartial = false
    var terminalMessage: AssistantMessage? = null

    try {
        val transformed = if (config.transformContext != null) {
            config.transformContext.invoke(context.messages.toList())
        } else {
            context.messages.toList()
        }
        val llmMessages = config.convertToLlm(transformed)
        val llmContext = normalizeContext(Context(messages = llmMessages))
        val resolvedAuth = config.resolveAuth?.invoke(config.model.provider)
        val resolvedApiKey = config.getApiKey?.invoke(config.model.provider)
            ?: resolvedAuth?.auth?.apiKey
            ?: config.apiKey
        val authHeaders = resolvedAuth?.auth?.headers
        val mergedHeaders: Map<String, String?>? = when {
            authHeaders == null -> config.headers
            config.headers == null -> authHeaders
            else -> LinkedHashMap<String, String?>().apply {
                putAll(authHeaders)
                putAll(config.headers)
            }
        }

        val options = SimpleStreamOptions(
            apiKey = resolvedApiKey,
            temperature = config.temperature,
            maxTokens = config.maxTokens,
            headers = mergedHeaders,
            providerEnv = resolvedAuth?.env,
            cacheRetention = config.cacheRetention,
            sessionId = config.sessionId,
            timeoutMs = config.timeoutMs,
            maxRetries = config.maxRetries,
            maxRetryDelayMs = config.maxRetryDelayMs,
            onPayload = config.onPayload,
            onResponse = config.onResponse,
            samplingParams = config.samplingParams,
            identity = config.identity,
            toolChoice = config.toolChoice,
            reasoning = config.reasoning,
            thinkingBudgets = config.thinkingBudgets,
        )

        val activeStream = streamFn(config.model, llmContext, options)
        response = activeStream
        activeStream.collect { event ->
            config.onProviderStreamEvent?.invoke(event)
            when (event) {
                is AssistantMessageEvent.Start -> {
                    partialMessage = event.partial
                    val wrapped = event.partial.toAgentMessage()
                    lastWrappedPartial = wrapped
                    context.messages.add(wrapped)
                    addedPartial = true
                    emit(AgentEvent.MessageStart(wrapped))
                }
                is AssistantMessageEvent.TextStart,
                is AssistantMessageEvent.TextDelta,
                is AssistantMessageEvent.TextEnd,
                is AssistantMessageEvent.ThinkingStart,
                is AssistantMessageEvent.ThinkingDelta,
                is AssistantMessageEvent.ThinkingEnd,
                is AssistantMessageEvent.ToolCallStart,
                is AssistantMessageEvent.ToolCallDelta,
                is AssistantMessageEvent.ToolCallEnd -> {
                    val partial = extractPartial(event)
                    if (partialMessage != null && partial != null) {
                        val wrapped = if (partial === partialMessage && lastWrappedPartial != null) {
                            lastWrappedPartial!!
                        } else {
                            partialMessage = partial
                            partial.toAgentMessage().also {
                                lastWrappedPartial = it
                                context.messages[context.messages.lastIndex] = it
                            }
                        }
                        emit(AgentEvent.MessageUpdate(wrapped, event))
                    }
                }
                is AssistantMessageEvent.Done,
                is AssistantMessageEvent.Error -> {
                    val resolved = activeStream.result().copy(thinkingLevel = requestedThinkingLevel)
                    terminalMessage = resolved
                }
            }
        }
        val resolvedFinal = terminalMessage ?: activeStream.result().copy(thinkingLevel = requestedThinkingLevel)
        terminalMessage = resolvedFinal
    } catch (e: CancellationException) {
        response?.cancel()
        val alreadyDone = terminalMessage
        if (alreadyDone != null) {
            val doneWrapped = alreadyDone.toAgentMessage()
            withContext(NonCancellable) {
                if (addedPartial) {
                    context.messages[context.messages.lastIndex] = doneWrapped
                } else {
                    context.messages.add(doneWrapped)
                    emit(AgentEvent.MessageStart(doneWrapped))
                }
                emit(AgentEvent.MessageEnd(doneWrapped))
            }
            return alreadyDone
        }
        // Pull latestPartial() from the stream so throttled text/thinking deltas are never dropped on abort.
        val latest = response?.latestPartial() ?: partialMessage
        val aborted = (latest ?: AssistantMessage(
            content = emptyList(),
            api = config.model.api,
            provider = config.model.provider,
            model = config.model.id,
            usage = Usage.empty(),
            stopReason = StopReason.ABORTED,
            timestamp = currentTimeMillis(),
        )).copy(
            stopReason = StopReason.ABORTED,
            errorMessage = e.message ?: "Operation aborted",
            thinkingLevel = requestedThinkingLevel,
        )
        val abortedWrapped = aborted.toAgentMessage()
        withContext(NonCancellable) {
            if (addedPartial) {
                context.messages[context.messages.lastIndex] = abortedWrapped
            } else {
                context.messages.add(abortedWrapped)
                emit(AgentEvent.MessageStart(abortedWrapped))
            }
            emit(AgentEvent.MessageEnd(abortedWrapped))
        }
        return aborted
    } finally {
        response?.cancel()
    }

    val finalMsg = requireNotNull(terminalMessage)
    val finalWrapped = finalMsg.toAgentMessage()
    withContext(NonCancellable) {
        if (addedPartial) {
            context.messages[context.messages.lastIndex] = finalWrapped
        } else {
            context.messages.add(finalWrapped)
            emit(AgentEvent.MessageStart(finalWrapped))
        }
        emit(AgentEvent.MessageEnd(finalWrapped))
    }
    return finalMsg
}

private fun extractPartial(event: AssistantMessageEvent): AssistantMessage? = when (event) {
    is AssistantMessageEvent.Start -> event.partial
    is AssistantMessageEvent.TextStart -> event.partial
    is AssistantMessageEvent.TextDelta -> event.partial
    is AssistantMessageEvent.TextEnd -> event.partial
    is AssistantMessageEvent.ThinkingStart -> event.partial
    is AssistantMessageEvent.ThinkingDelta -> event.partial
    is AssistantMessageEvent.ThinkingEnd -> event.partial
    is AssistantMessageEvent.ToolCallStart -> event.partial
    is AssistantMessageEvent.ToolCallDelta -> event.partial
    is AssistantMessageEvent.ToolCallEnd -> event.partial
    is AssistantMessageEvent.Done -> event.message
    is AssistantMessageEvent.Error -> event.error
}

private data class ExecutedToolCallBatch(
    val messages: List<ToolResultMessage>,
    val terminate: Boolean,
    val cancelled: Boolean = false,
    val localCancelException: CancellationException? = null,
)

private suspend fun failToolCallsFromTruncatedMessage(
    toolCalls: List<ToolCall>,
    emit: AgentEventSink,
): ExecutedToolCallBatch {
    val messages = mutableListOf<ToolResultMessage>()
    for (tc in toolCalls) {
        emit(AgentEvent.ToolExecutionStart(tc.id, tc.name, tc.arguments))
        val outcome = AgentToolCallOutcome(
            toolCall = tc,
            result = createErrorToolResult(
                """Tool call "${tc.name}" was not executed: the response hit the output token limit, so its arguments may be truncated. Re-issue the tool call with complete arguments.""",
            ),
            isError = true,
        )
        emitToolExecutionEnd(outcome, emit)
        val tr = createToolResultMessage(outcome)
        emitToolResultMessage(tr, emit)
        messages += tr
    }
    return ExecutedToolCallBatch(messages, terminate = false)
}

private suspend fun executeToolCalls(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCalls: List<ToolCall>,
    config: AgentLoopConfig,
    emit: AgentEventSink,
): ExecutedToolCallBatch {
    val toolsByName = LinkedHashMap<String, AgentTool>(currentContext.tools.size * 2)
    for (t in currentContext.tools) {
        if (t.name !in toolsByName) toolsByName[t.name] = t
    }
    if (config.toolExecution == ToolExecutionMode.SEQUENTIAL) {
        return executeToolCallsSequential(currentContext, assistantMessage, toolCalls, toolsByName, config, emit)
    }

    // Partition into contiguous parallel runs separated by sequential-barrier tools
    val allOutcomes = mutableListOf<AgentToolCallOutcome>()
    val allMessages = mutableListOf<ToolResultMessage>()
    var anyCancelled = false
    var firstLocalCancel: CancellationException? = null

    var i = 0
    while (i < toolCalls.size) {
        val tc = toolCalls[i]
        if (anyCancelled) {
            withContext(NonCancellable) { emit(AgentEvent.ToolExecutionStart(tc.id, tc.name, tc.arguments)) }
            val outcome = AgentToolCallOutcome(tc, createErrorToolResult("Operation aborted"), isError = true)
            withContext(NonCancellable) {
                emitToolExecutionEnd(outcome, emit)
                val tr = createToolResultMessage(outcome)
                emitToolResultMessage(tr, emit)
                allMessages += tr
            }
            allOutcomes += outcome
            i++
            continue
        }
        val isSeq = toolsByName[tc.name]?.executionMode == ToolExecutionMode.SEQUENTIAL
        if (isSeq) {
            val batch = executeToolCallsSequential(currentContext, assistantMessage, listOf(tc), toolsByName, config, emit)
            allMessages.addAll(batch.messages)
            if (batch.cancelled) anyCancelled = true
            if (firstLocalCancel == null && batch.localCancelException != null) firstLocalCancel = batch.localCancelException
            if (batch.terminate) {
                allOutcomes += batch.messages.map { tr ->
                    AgentToolCallOutcome(tc, AgentToolResult(tr.content, tr.details, isError = tr.isError, terminate = true), tr.isError)
                }
            } else {
                allOutcomes += batch.messages.map { tr ->
                    AgentToolCallOutcome(tc, AgentToolResult(tr.content, tr.details, isError = tr.isError), tr.isError)
                }
            }
            i++
        } else {
            val start = i
            while (i < toolCalls.size && toolsByName[toolCalls[i].name]?.executionMode != ToolExecutionMode.SEQUENTIAL) {
                i++
            }
            val slice = toolCalls.subList(start, i)
            val batch = if (slice.size == 1) {
                executeToolCallsSequential(currentContext, assistantMessage, slice, toolsByName, config, emit)
            } else {
                executeToolCallsParallel(currentContext, assistantMessage, slice, toolsByName, config, emit)
            }
            allMessages.addAll(batch.messages)
            if (batch.cancelled) anyCancelled = true
            if (firstLocalCancel == null && batch.localCancelException != null) firstLocalCancel = batch.localCancelException
            for (idx in slice.indices) {
                val tr = batch.messages[idx]
                allOutcomes += AgentToolCallOutcome(
                    slice[idx],
                    AgentToolResult(tr.content, tr.details, isError = tr.isError, terminate = batch.terminate),
                    tr.isError,
                )
            }
        }
    }

    return ExecutedToolCallBatch(
        messages = allMessages,
        terminate = shouldTerminateToolBatch(allOutcomes),
        cancelled = anyCancelled || !currentCoroutineContext().isActive,
        localCancelException = firstLocalCancel,
    )
}

private suspend fun executeToolCallsSequential(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCalls: List<ToolCall>,
    toolsByName: Map<String, AgentTool>,
    config: AgentLoopConfig,
    emit: AgentEventSink,
): ExecutedToolCallBatch {
    val finalizedCalls = mutableListOf<AgentToolCallOutcome>()
    val messages = mutableListOf<ToolResultMessage>()
    var cancelled = false
    var localCancel: CancellationException? = null

    for (tc in toolCalls) {
        withContext(NonCancellable) { emit(AgentEvent.ToolExecutionStart(tc.id, tc.name, tc.arguments)) }
        if (cancelled || !currentCoroutineContext().isActive) {
            cancelled = true
            val outcome = AgentToolCallOutcome(tc, createErrorToolResult("Operation aborted"), isError = true)
            withContext(NonCancellable) {
                emitToolExecutionEnd(outcome, emit)
                val tr = createToolResultMessage(outcome)
                emitToolResultMessage(tr, emit)
                messages += tr
            }
            finalizedCalls += outcome
            continue
        }
        val prep = prepareToolCall(currentContext, assistantMessage, tc, config.beforeToolCall, toolsByName, config.missingToolError)
        val finalized = when (prep) {
            is ToolCallPreparation.Immediate -> {
                if (prep.cancelled) cancelled = true
                AgentToolCallOutcome(tc, prep.result, prep.isError)
            }
            is ToolCallPreparation.Prepared -> {
                val executed = executePreparedToolCall(prep) { partial ->
                    emit(AgentEvent.ToolExecutionUpdate(tc.id, tc.name, tc.arguments, partial))
                }
                if (executed.cancelled) {
                    cancelled = true
                    AgentToolCallOutcome(tc, executed.result, executed.isError, executed.durationMs)
                } else {
                    try {
                        finalizeExecutedToolCall(currentContext, assistantMessage, prep, executed, config.afterToolCall)
                    } catch (ce: CancellationException) {
                        cancelled = true
                        if (localCancel == null && currentCoroutineContext().isActive) {
                            localCancel = ce
                        }
                        AgentToolCallOutcome(
                            toolCall = tc,
                            result = AgentToolResult(content = listOf(TextContent("Tool execution aborted")), isError = true),
                            isError = true,
                            durationMs = executed.durationMs,
                        )
                    }
                }
            }
        }
        withContext(NonCancellable) {
            emitToolExecutionEnd(finalized, emit)
            val tr = createToolResultMessage(finalized)
            emitToolResultMessage(tr, emit)
            messages += tr
        }
        finalizedCalls += finalized
    }

    return ExecutedToolCallBatch(
        messages = messages,
        terminate = shouldTerminateToolBatch(finalizedCalls),
        cancelled = cancelled || !currentCoroutineContext().isActive,
        localCancelException = localCancel,
    )
}

private sealed interface ParallelToolEntry {
    data class Done(val outcome: AgentToolCallOutcome) : ParallelToolEntry
    data class Ready(val prep: ToolCallPreparation.Prepared) : ParallelToolEntry
}

private suspend fun executeToolCallsParallel(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCalls: List<ToolCall>,
    toolsByName: Map<String, AgentTool>,
    config: AgentLoopConfig,
    emit: AgentEventSink,
): ExecutedToolCallBatch {
    val emitMutex = Mutex()
    suspend fun safeEmit(event: AgentEvent) = withContext(NonCancellable) {
        emitMutex.withLock { emit(event) }
    }

    var cancelled = false
    var localCancel: CancellationException? = null
    val entries = mutableListOf<ParallelToolEntry>()
    for (tc in toolCalls) {
        safeEmit(AgentEvent.ToolExecutionStart(tc.id, tc.name, tc.arguments))
        if (cancelled || !currentCoroutineContext().isActive) {
            cancelled = true
            val outcome = AgentToolCallOutcome(tc, createErrorToolResult("Operation aborted"), isError = true)
            emitToolExecutionEnd(outcome, ::safeEmit)
            entries += ParallelToolEntry.Done(outcome)
            continue
        }
        val prep = prepareToolCall(currentContext, assistantMessage, tc, config.beforeToolCall, toolsByName, config.missingToolError)
        when (prep) {
            is ToolCallPreparation.Immediate -> {
                if (prep.cancelled) cancelled = true
                val outcome = AgentToolCallOutcome(tc, prep.result, prep.isError)
                emitToolExecutionEnd(outcome, ::safeEmit)
                entries += ParallelToolEntry.Done(outcome)
            }
            is ToolCallPreparation.Prepared -> {
                entries += ParallelToolEntry.Ready(prep)
            }
        }
    }

    val outcomesByIndex = arrayOfNulls<AgentToolCallOutcome>(entries.size)
    val endedByIndex = BooleanArray(entries.size)
    val cancelledByIndex = BooleanArray(entries.size)
    val localCancelLock = dev.pik.ai.util.createPikLock()
    for (idx in entries.indices) {
        val entry = entries[idx]
        if (entry is ParallelToolEntry.Done) {
            outcomesByIndex[idx] = entry.outcome
            endedByIndex[idx] = true
        }
    }

    if (entries.any { it is ParallelToolEntry.Ready }) {
        try {
            coroutineScope {
                entries.mapIndexedNotNull { idx, entry ->
                    if (entry !is ParallelToolEntry.Ready) return@mapIndexedNotNull null
                    async {
                        if (!currentCoroutineContext().isActive) {
                            val outcome = AgentToolCallOutcome(
                                toolCall = entry.prep.toolCall,
                                result = createErrorToolResult("Operation aborted"),
                                isError = true,
                            )
                            outcomesByIndex[idx] = outcome
                            endedByIndex[idx] = true
                            cancelledByIndex[idx] = true
                            emitToolExecutionEnd(outcome, ::safeEmit)
                            return@async
                        }
                        val executed = executePreparedToolCall(entry.prep) { partial ->
                            safeEmit(
                                AgentEvent.ToolExecutionUpdate(
                                    entry.prep.toolCall.id,
                                    entry.prep.toolCall.name,
                                    entry.prep.toolCall.arguments,
                                    partial,
                                ),
                            )
                        }
                        val finalized = if (executed.cancelled) {
                            cancelledByIndex[idx] = true
                            AgentToolCallOutcome(
                                toolCall = entry.prep.toolCall,
                                result = executed.result,
                                isError = executed.isError,
                                durationMs = executed.durationMs,
                            )
                        } else {
                            try {
                                finalizeExecutedToolCall(
                                    currentContext,
                                    assistantMessage,
                                    entry.prep,
                                    executed,
                                    config.afterToolCall,
                                )
                            } catch (ce: CancellationException) {
                                cancelledByIndex[idx] = true
                                if (currentCoroutineContext().isActive) {
                                    localCancelLock.withLock {
                                        if (localCancel == null) localCancel = ce
                                    }
                                }
                                val abortedOutcome = AgentToolCallOutcome(
                                    toolCall = entry.prep.toolCall,
                                    result = AgentToolResult(content = listOf(TextContent("Tool execution aborted")), isError = true),
                                    isError = true,
                                    durationMs = executed.durationMs,
                                )
                                outcomesByIndex[idx] = abortedOutcome
                                endedByIndex[idx] = true
                                emitToolExecutionEnd(abortedOutcome, ::safeEmit)
                                throw ce
                            }
                        }
                        outcomesByIndex[idx] = finalized
                        endedByIndex[idx] = true
                        emitToolExecutionEnd(finalized, ::safeEmit)
                    }
                }.awaitAll()
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
    }

    for (idx in cancelledByIndex.indices) {
        if (cancelledByIndex[idx]) {
            cancelled = true
            break
        }
    }

    val outcomes = ArrayList<AgentToolCallOutcome>(entries.size)
    val messages = ArrayList<ToolResultMessage>(entries.size)
    withContext(NonCancellable) {
        for (idx in entries.indices) {
            val existing = outcomesByIndex[idx]
            val finalized = if (existing != null) {
                existing
            } else {
                cancelled = true
                val aborted = AgentToolCallOutcome(
                    toolCall = toolCalls[idx],
                    result = createErrorToolResult("Operation aborted"),
                    isError = true,
                )
                if (!endedByIndex[idx]) {
                    endedByIndex[idx] = true
                    emitToolExecutionEnd(aborted, ::safeEmit)
                }
                aborted
            }
            outcomes += finalized
            val tr = createToolResultMessage(finalized)
            emitToolResultMessage(tr, emit)
            messages += tr
        }
    }

    return ExecutedToolCallBatch(
        messages = messages,
        terminate = shouldTerminateToolBatch(outcomes),
        cancelled = cancelled || !currentCoroutineContext().isActive,
        localCancelException = localCancel,
    )
}

private sealed interface ToolCallPreparation {
    data class Prepared(
        val toolCall: ToolCall,
        val tool: AgentTool,
        val args: JsonObject,
    ) : ToolCallPreparation

    data class Immediate(
        val result: AgentToolResult,
        val isError: Boolean,
        val cancelled: Boolean = false,
    ) : ToolCallPreparation
}

private data class ExecutedToolCallOutcome(
    val result: AgentToolResult,
    val isError: Boolean,
    val durationMs: Long,
    val cancelled: Boolean = false,
)

private suspend fun prepareToolCall(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCall: ToolCall,
    beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)?,
    tools: List<AgentTool>,
    missingToolError: ((ToolCall) -> String)? = null,
): ToolCallPreparation {
    val tool = tools.firstOrNull { it.name == toolCall.name }
    return prepareToolCallWithResolvedTool(currentContext, assistantMessage, toolCall, beforeToolCall, tool, missingToolError)
}

private suspend fun prepareToolCall(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCall: ToolCall,
    beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)?,
    toolsByName: Map<String, AgentTool>,
    missingToolError: ((ToolCall) -> String)? = null,
): ToolCallPreparation =
    prepareToolCallWithResolvedTool(currentContext, assistantMessage, toolCall, beforeToolCall, toolsByName[toolCall.name], missingToolError)

private suspend fun prepareToolCallWithResolvedTool(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    toolCall: ToolCall,
    beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)?,
    tool: AgentTool?,
    missingToolError: ((ToolCall) -> String)? = null,
): ToolCallPreparation {
    if (!currentCoroutineContext().isActive) {
        return ToolCallPreparation.Immediate(createErrorToolResult("Operation aborted"), isError = true, cancelled = true)
    }
    if (tool == null) {
        val msg = missingToolError?.invoke(toolCall) ?: "Tool ${toolCall.name} not found"
        return ToolCallPreparation.Immediate(createErrorToolResult(msg), isError = true)
    }

    return try {
        val preparedArgs = tool.prepareArguments(toolCall.arguments)
        val preparedCall = if (preparedArgs === toolCall.arguments) toolCall else toolCall.copy(arguments = preparedArgs)
        val validatedArgs = validateToolArguments(tool.toToolDeclaration(), preparedCall)
        if (beforeToolCall != null) {
            val beforeResult = beforeToolCall(
                BeforeToolCallContext(
                    assistantMessage = assistantMessage,
                    toolCall = toolCall,
                    args = validatedArgs,
                    context = currentContext,
                ),
            )
            if (!currentCoroutineContext().isActive) {
                return ToolCallPreparation.Immediate(createErrorToolResult("Operation aborted"), isError = true, cancelled = true)
            }
            if (beforeResult?.block == true) {
                val res = createErrorToolResult(beforeResult.reason ?: "Tool execution was blocked")
                    .copy(terminate = beforeResult.terminate)
                return ToolCallPreparation.Immediate(res, isError = true)
            }
        }
        ToolCallPreparation.Prepared(toolCall, tool, validatedArgs)
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        // Local tool/hook timeout while parent run is still active is a normal tool error, not run abort.
        if (!currentCoroutineContext().isActive) {
            ToolCallPreparation.Immediate(createErrorToolResult("Operation aborted"), isError = true, cancelled = true)
        } else {
            ToolCallPreparation.Immediate(createErrorToolResult(e.message ?: "Tool preparation timed out"), isError = true)
        }
    } catch (_: CancellationException) {
        ToolCallPreparation.Immediate(createErrorToolResult("Operation aborted"), isError = true, cancelled = true)
    } catch (e: Throwable) {
        ToolCallPreparation.Immediate(createErrorToolResult(e.message ?: e.toString()), isError = true)
    }
}

private suspend fun executePreparedToolCall(
    prepared: ToolCallPreparation.Prepared,
    onUpdate: suspend (AgentToolResult) -> Unit,
): ExecutedToolCallOutcome {
    var acceptingUpdates = true
    val mark = TimeSource.Monotonic.markNow()
    return try {
        val res = prepared.tool.execute(prepared.toolCall.id, prepared.args) { partial ->
            if (acceptingUpdates) onUpdate(partial)
        }
        acceptingUpdates = false
        ExecutedToolCallOutcome(res, isError = res.isError, durationMs = mark.elapsedNow().inWholeMilliseconds)
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        acceptingUpdates = false
        if (!currentCoroutineContext().isActive) {
            ExecutedToolCallOutcome(
                result = createErrorToolResult("Operation aborted"),
                isError = true,
                durationMs = mark.elapsedNow().inWholeMilliseconds,
                cancelled = true,
            )
        } else {
            ExecutedToolCallOutcome(
                result = createErrorToolResult(e.message ?: "Tool execution timed out"),
                isError = true,
                durationMs = mark.elapsedNow().inWholeMilliseconds,
                cancelled = false,
            )
        }
    } catch (_: CancellationException) {
        acceptingUpdates = false
        ExecutedToolCallOutcome(
            result = createErrorToolResult("Operation aborted"),
            isError = true,
            durationMs = mark.elapsedNow().inWholeMilliseconds,
            cancelled = true,
        )
    } catch (e: Throwable) {
        acceptingUpdates = false
        ExecutedToolCallOutcome(
            result = createErrorToolResult(e.message ?: e.toString()),
            isError = true,
            durationMs = mark.elapsedNow().inWholeMilliseconds,
        )
    } finally {
        acceptingUpdates = false
    }
}

private suspend fun finalizeExecutedToolCall(
    currentContext: AgentContext,
    assistantMessage: AssistantMessage,
    prepared: ToolCallPreparation.Prepared,
    executed: ExecutedToolCallOutcome,
    afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)?,
): AgentToolCallOutcome {
    var result = executed.result
    var isError = executed.isError
    if (afterToolCall != null) {
        try {
            val override = afterToolCall(
                AfterToolCallContext(
                    assistantMessage = assistantMessage,
                    toolCall = prepared.toolCall,
                    args = prepared.args,
                    result = result,
                    isError = isError,
                    context = currentContext,
                ),
            )
            if (override != null) {
                val structured = override.structuredContent
                    ?: if (override.content != null) null else result.structuredContent
                val effectiveIsError = override.isError ?: isError
                result = result.copy(
                    content = override.content ?: result.content,
                    details = override.details ?: result.details,
                    structuredContent = structured,
                    usage = override.usage ?: result.usage,
                    isError = effectiveIsError,
                    terminate = override.terminate ?: result.terminate,
                )
                isError = effectiveIsError
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            result = createErrorToolResult(e.message ?: e.toString())
            isError = true
        }
    }
    return AgentToolCallOutcome(
        toolCall = prepared.toolCall,
        result = result,
        isError = isError,
        durationMs = executed.durationMs,
    )
}

private fun shouldTerminateToolBatch(finalizedCalls: List<AgentToolCallOutcome>): Boolean =
    finalizedCalls.isNotEmpty() && finalizedCalls.all { it.result.terminate }

private fun createErrorToolResult(message: String): AgentToolResult = AgentToolResult(
    content = listOf(TextContent(message)),
    details = JsonObject(emptyMap()),
    isError = true,
)

private suspend fun emitToolExecutionEnd(outcome: AgentToolCallOutcome, emit: AgentEventSink) {
    emit(
        AgentEvent.ToolExecutionEnd(
            toolCallId = outcome.toolCall.id,
            toolName = outcome.toolCall.name,
            result = outcome.result,
            isError = outcome.isError,
            durationMs = outcome.durationMs,
        ),
    )
}

private fun createToolResultMessage(outcome: AgentToolCallOutcome): ToolResultMessage = ToolResultMessage(
    toolCallId = outcome.toolCall.id,
    toolName = outcome.toolCall.name,
    content = outcome.result.content,
    details = outcome.result.details,
    usage = outcome.result.usage,
    isError = outcome.isError,
    timestamp = currentTimeMillis(),
    durationMs = outcome.durationMs,
)

private suspend fun emitToolResultMessage(tr: ToolResultMessage, emit: AgentEventSink) {
    val msg = tr.toAgentMessage()
    emit(AgentEvent.MessageStart(msg))
    emit(AgentEvent.MessageEnd(msg))
}
