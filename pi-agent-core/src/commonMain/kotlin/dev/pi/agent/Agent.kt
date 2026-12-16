package dev.pi.agent

import dev.pi.ai.auth.AuthResult
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.CacheRetention
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.Message
import dev.pi.ai.model.Model
import dev.pi.ai.model.ProviderResponse
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingBudgets
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.createInitialSystemMessage
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.getCurrentSystemMessage
import dev.pi.ai.util.getCurrentSystemPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Immutable snapshot of public [Agent] state suitable for reactive UIs (Compose, TUI, RPC).
 */
public data class AgentStateSnapshot(
    val systemPrompt: String,
    val model: Model,
    val thinkingLevel: ThinkingLevel,
    val tools: List<AgentTool>,
    val messages: List<AgentMessage>,
    val isStreaming: Boolean,
    val streamingMessage: AgentMessage?,
    val pendingToolCalls: Set<String>,
    val errorMessage: String?,
)

public data class AgentInitialState(
    val systemPrompt: String? = null,
    val model: Model = BuiltInModels.unknownModel,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val tools: List<AgentTool> = emptyList(),
    val messages: List<AgentMessage> = emptyList(),
)

public data class AgentOptions(
    val initialState: AgentInitialState = AgentInitialState(),
    val streamFn: StreamFn,
    val convertToLlm: suspend (List<AgentMessage>) -> List<Message> = ::defaultConvertToLlm,
    val transformContext: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = null,
    val getApiKey: (suspend (String) -> String?)? = null,
    val resolveAuth: (suspend (String) -> AuthResult?)? = null,
    val onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = null,
    val onResponse: (suspend (ProviderResponse, Model) -> Unit)? = null,
    val beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)? = null,
    val afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)? = null,
    val finishTurn: (suspend (AgentTurnContext) -> AgentTurnDecision?)? = null,
    val prepareRequest: (suspend (PrepareRequestContext) -> AgentRequestUpdate?)? = null,
    val prepareNextTurn: (suspend (AgentTurnContext) -> AgentLoopTurnUpdate?)? = null,
    val steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    val sessionId: String? = null,
    val thinkingBudgets: ThinkingBudgets? = null,
    val cacheRetention: CacheRetention? = null,
    val maxRetries: Int? = null,
    val maxRetryDelayMs: Long? = null,
    val toolExecution: ToolExecutionMode = ToolExecutionMode.PARALLEL,
    val samplingParams: Map<String, JsonElement>? = null,
)

private class PendingMessageQueue(var mode: QueueMode) {
    private val items = mutableListOf<AgentMessage>()

    fun enqueue(message: AgentMessage) {
        items.add(message)
    }

    fun hasItems(): Boolean = items.isNotEmpty()

    fun size(): Int = items.size

    fun peek(): List<AgentMessage> = when (mode) {
        QueueMode.ALL -> items.toList()
        QueueMode.ONE_AT_A_TIME -> items.firstOrNull()?.let(::listOf) ?: emptyList()
    }

    fun drain(): List<AgentMessage> {
        val drained = peek()
        repeat(drained.size) { items.removeAt(0) }
        return drained
    }

    fun clear(): List<AgentMessage> {
        val copy = items.toList()
        items.clear()
        return copy
    }
}

/**
 * Stateful wrapper around the low-level agent loop.
 * Owns transcript state, reactive [stateFlow], awaited lifecycle listeners, and steering/follow-up queues.
 * Mirrors TS `@earendil-works/pi-agent-core` `Agent`.
 */
public class Agent(options: AgentOptions) {
    private val listeners = LinkedHashSet<suspend (AgentEvent) -> Unit>()
    private val steeringQueue = PendingMessageQueue(options.steeringMode)
    private val followUpQueue = PendingMessageQueue(options.followUpMode)

    public var convertToLlm: suspend (List<AgentMessage>) -> List<Message> = options.convertToLlm
    public var transformContext: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = options.transformContext
    public var streamFn: StreamFn = options.streamFn
    public var getApiKey: (suspend (String) -> String?)? = options.getApiKey
    public var resolveAuth: (suspend (String) -> AuthResult?)? = options.resolveAuth
    public var onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = options.onPayload
    public var onResponse: (suspend (ProviderResponse, Model) -> Unit)? = options.onResponse
    public var beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)? = options.beforeToolCall
    public var afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)? = options.afterToolCall
    public var finishTurn: (suspend (AgentTurnContext) -> AgentTurnDecision?)? = options.finishTurn
    public var prepareRequest: (suspend (PrepareRequestContext) -> AgentRequestUpdate?)? = options.prepareRequest
    public var prepareNextTurn: (suspend (AgentTurnContext) -> AgentLoopTurnUpdate?)? = options.prepareNextTurn
    public var sessionId: String? = options.sessionId
    public var thinkingBudgets: ThinkingBudgets? = options.thinkingBudgets
    public var cacheRetention: CacheRetention? = options.cacheRetention
    public var maxRetries: Int? = options.maxRetries
    public var maxRetryDelayMs: Long? = options.maxRetryDelayMs
    public var toolExecution: ToolExecutionMode = options.toolExecution
    public var samplingParams: Map<String, JsonElement>? = options.samplingParams

    private var _model: Model = options.initialState.model
    private var _thinkingLevel: ThinkingLevel = options.initialState.thinkingLevel
    private var _tools: MutableList<AgentTool> = options.initialState.tools.toMutableList()
    private var _messages: MutableList<AgentMessage> = buildInitialMessages(options.initialState)
    private var _isStreaming: Boolean = false
    private var _streamingMessage: AgentMessage? = null
    private var _pendingToolCalls: MutableSet<String> = LinkedHashSet()
    private var _errorMessage: String? = null

    private var activeJob: Job? = null
    private var idleSignal: CompletableDeferred<Unit>? = null

    private val _stateFlow = MutableStateFlow(snapshot())
    public val stateFlow: StateFlow<AgentStateSnapshot> = _stateFlow.asStateFlow()

    public val state: AgentStateSnapshot get() = _stateFlow.value

    public val systemPrompt: String
        get() = getCurrentSystemPrompt(_messages.mapNotNull { it.asLlmOrNull() })

    public var model: Model
        get() = _model
        set(value) {
            _model = value
            publishSnapshot()
        }

    public var thinkingLevel: ThinkingLevel
        get() = _thinkingLevel
        set(value) {
            _thinkingLevel = value
            publishSnapshot()
        }

    public var tools: List<AgentTool>
        get() = _tools.toList()
        set(value) {
            _tools = value.toMutableList()
            publishSnapshot()
        }

    public var messages: List<AgentMessage>
        get() = _messages.toList()
        set(value) {
            _messages = value.toMutableList()
            publishSnapshot()
        }

    public var steeringMode: QueueMode
        get() = steeringQueue.mode
        set(value) {
            steeringQueue.mode = value
        }

    public var followUpMode: QueueMode
        get() = followUpQueue.mode
        set(value) {
            followUpQueue.mode = value
        }

    public fun subscribe(listener: suspend (AgentEvent) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    public fun steer(message: AgentMessage) {
        steeringQueue.enqueue(message)
    }

    public fun followUp(message: AgentMessage) {
        followUpQueue.enqueue(message)
    }

    public fun clearSteeringQueue(): List<AgentMessage> = steeringQueue.clear()
    public fun clearFollowUpQueue(): List<AgentMessage> = followUpQueue.clear()
    public fun clearAllQueues() {
        steeringQueue.clear()
        followUpQueue.clear()
    }

    public fun hasQueuedMessages(): Boolean = steeringQueue.hasItems() || followUpQueue.hasItems()
    public fun pendingQueueCount(): Int = steeringQueue.size() + followUpQueue.size()

    public fun peekQueuedMessages(): List<AgentMessage> {
        val steering = steeringQueue.peek()
        return if (steering.isNotEmpty()) steering else followUpQueue.peek()
    }

    public fun abort() {
        activeJob?.cancel(CancellationException("Aborted"))
    }

    public suspend fun waitForIdle() {
        idleSignal?.await()
    }

    public fun reset() {
        check(activeJob == null) { "Agent is already processing. Wait for completion before resetting." }
        val baseline = getCurrentSystemMessage(_messages.mapNotNull { it.asLlmOrNull() })
        _messages = if (baseline != null) mutableListOf(baseline.toAgentMessage()) else mutableListOf()
        _isStreaming = false
        _streamingMessage = null
        _pendingToolCalls.clear()
        _errorMessage = null
        clearAllQueues()
        publishSnapshot()
    }

    public suspend fun prompt(input: String, images: List<ImageContent> = emptyList()) {
        val msg = UserMessage(text = input, images = images, timestamp = currentTimeMillis()).toAgentMessage()
        prompt(listOf(msg))
    }

    public suspend fun prompt(message: AgentMessage) {
        prompt(listOf(message))
    }

    public suspend fun prompt(messages: List<AgentMessage>) {
        check(activeJob == null) {
            "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or wait for completion."
        }
        runPromptMessages(messages, skipInitialSteeringPoll = false)
    }

    public suspend fun continueRun() {
        check(activeJob == null) { "Agent is already processing. Wait for completion before continuing." }
        val last = _messages.lastOrNull()
        require(last != null && _messages.any { it.role != "system" }) { "No messages to continue from" }

        if (last.role == "assistant") {
            val queuedSteering = steeringQueue.drain()
            if (queuedSteering.isNotEmpty()) {
                runPromptMessages(queuedSteering, skipInitialSteeringPoll = true)
                return
            }
            val queuedFollowUps = followUpQueue.drain()
            if (queuedFollowUps.isNotEmpty()) {
                runPromptMessages(queuedFollowUps, skipInitialSteeringPoll = false)
                return
            }
            throw IllegalStateException("Cannot continue from message role: assistant")
        }

        runWithLifecycle {
            runAgentLoopContinue(
                context = createContextSnapshot(),
                config = createLoopConfig(skipInitialSteeringPoll = false),
                emit = ::processEvent,
                streamFn = streamFn,
            )
        }
    }

    private suspend fun runPromptMessages(messages: List<AgentMessage>, skipInitialSteeringPoll: Boolean) {
        runWithLifecycle {
            runAgentLoop(
                prompts = messages,
                context = createContextSnapshot(),
                config = createLoopConfig(skipInitialSteeringPoll),
                emit = ::processEvent,
                streamFn = streamFn,
            )
        }
    }

    private fun createContextSnapshot(): AgentContext = AgentContext(
        messages = _messages.toMutableList(),
        tools = _tools.toList(),
    )

    private fun createLoopConfig(skipInitialSteeringPoll: Boolean): AgentLoopConfig {
        var skipFirstSteering = skipInitialSteeringPoll
        return AgentLoopConfig(
            model = _model,
            reasoning = _thinkingLevel.takeIf { it != ThinkingLevel.OFF },
            sessionId = sessionId,
            cacheRetention = cacheRetention,
            thinkingBudgets = thinkingBudgets,
            maxRetries = maxRetries,
            maxRetryDelayMs = maxRetryDelayMs,
            toolExecution = toolExecution,
            samplingParams = samplingParams,
            onPayload = onPayload,
            onResponse = onResponse,
            beforeToolCall = beforeToolCall,
            afterToolCall = afterToolCall,
            finishTurn = finishTurn,
            prepareRequest = prepareRequest,
            prepareNextTurn = prepareNextTurn,
            convertToLlm = convertToLlm,
            transformContext = transformContext,
            getApiKey = getApiKey,
            resolveAuth = resolveAuth,
            getSteeringMessages = {
                if (skipFirstSteering) {
                    skipFirstSteering = false
                    emptyList()
                } else {
                    steeringQueue.drain()
                }
            },
            getFollowUpMessages = { followUpQueue.drain() },
        )
    }

    private suspend fun runWithLifecycle(executor: suspend () -> Unit) {
        check(activeJob == null) { "Agent is already processing." }
        val done = CompletableDeferred<Unit>()
        idleSignal = done
        _isStreaming = true
        _streamingMessage = null
        _errorMessage = null
        publishSnapshot()

        try {
            coroutineScope {
                val job = launch {
                    try {
                        executor()
                    } catch (e: CancellationException) {
                        handleRunFailure(e, aborted = true)
                    } catch (e: Throwable) {
                        handleRunFailure(e, aborted = false)
                    }
                }
                activeJob = job
                job.join()
            }
        } finally {
            _isStreaming = false
            _streamingMessage = null
            _pendingToolCalls.clear()
            activeJob = null
            publishSnapshot()
            done.complete(Unit)
            idleSignal = null
        }
    }

    private suspend fun handleRunFailure(error: Throwable, aborted: Boolean) {
        val failureMessage = AssistantMessage(
            content = listOf(TextContent("")),
            api = _model.api,
            provider = _model.provider,
            model = _model.id,
            usage = Usage.empty(),
            stopReason = if (aborted) StopReason.ABORTED else StopReason.ERROR,
            errorMessage = error.message ?: error.toString(),
            timestamp = currentTimeMillis(),
        ).toAgentMessage()
        processEvent(AgentEvent.MessageStart(failureMessage))
        processEvent(AgentEvent.MessageEnd(failureMessage))
        processEvent(AgentEvent.TurnEnd(failureMessage, emptyList()))
        processEvent(AgentEvent.AgentEnd(listOf(failureMessage)))
    }

    private suspend fun processEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.MessageStart -> _streamingMessage = event.message
            is AgentEvent.MessageUpdate -> _streamingMessage = event.message
            is AgentEvent.MessageEnd -> {
                _streamingMessage = null
                _messages.add(event.message)
            }
            is AgentEvent.ToolExecutionStart -> _pendingToolCalls.add(event.toolCallId)
            is AgentEvent.ToolExecutionEnd -> _pendingToolCalls.remove(event.toolCallId)
            is AgentEvent.TurnEnd -> {
                val err = event.message.asAssistantOrNull()?.errorMessage
                if (err != null) _errorMessage = err
            }
            is AgentEvent.AgentEnd -> _streamingMessage = null
            else -> Unit
        }
        publishSnapshot()

        for (listener in listeners.toList()) {
            listener(event)
        }
    }

    private fun snapshot(): AgentStateSnapshot = AgentStateSnapshot(
        systemPrompt = systemPrompt,
        model = _model,
        thinkingLevel = _thinkingLevel,
        tools = _tools.toList(),
        messages = _messages.toList(),
        isStreaming = _isStreaming,
        streamingMessage = _streamingMessage,
        pendingToolCalls = _pendingToolCalls.toSet(),
        errorMessage = _errorMessage,
    )

    private fun publishSnapshot() {
        _stateFlow.value = snapshot()
    }

    private companion object {
        fun buildInitialMessages(init: AgentInitialState): MutableList<AgentMessage> {
            val msgs = init.messages.toMutableList()
            val sysMsg = createInitialSystemMessage(
                systemPrompt = init.systemPrompt,
                tools = init.tools.map { it.toToolDeclaration() },
            )
            if (msgs.firstOrNull()?.role != "system" && sysMsg != null) {
                msgs.add(0, sysMsg.toAgentMessage())
            }
            return msgs
        }
    }
}
