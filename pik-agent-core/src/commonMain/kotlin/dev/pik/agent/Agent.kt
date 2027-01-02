package dev.pik.agent

import dev.pik.ai.auth.AuthResult
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.CacheRetention
import dev.pik.ai.model.ClientIdentity
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.ProviderResponse
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingBudgets
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createInitialSystemMessage
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.getCurrentSystemMessage
import dev.pik.ai.util.getCurrentSystemPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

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
    val onProviderStreamEvent: (suspend (AssistantMessageEvent) -> Unit)? = null,
    val identity: ClientIdentity? = null,
    val missingToolError: ((ToolCall) -> String)? = null,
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
    val turnRunner: AgentTurnRunner? = null,
)

private class PendingMessageQueue(initialMode: QueueMode, private val lock: PikLock) {
    private val items = ArrayDeque<AgentMessage>()
    private var _mode: QueueMode = initialMode

    var mode: QueueMode
        get() = lock.withLock { _mode }
        set(value) = lock.withLock { _mode = value }

    fun enqueue(message: AgentMessage) = lock.withLock {
        items.addLast(message)
    }

    fun hasItems(): Boolean = lock.withLock { items.isNotEmpty() }

    fun size(): Int = lock.withLock { items.size }

    fun peek(): List<AgentMessage> = lock.withLock {
        when (_mode) {
            QueueMode.ALL -> items.toList()
            QueueMode.ONE_AT_A_TIME -> items.firstOrNull()?.let(::listOf) ?: emptyList()
        }
    }

    fun drain(): List<AgentMessage> = lock.withLock {
        when (_mode) {
            QueueMode.ALL -> {
                if (items.isEmpty()) emptyList()
                else {
                    val all = items.toList()
                    items.clear()
                    all
                }
            }
            QueueMode.ONE_AT_A_TIME -> {
                val first = items.removeFirstOrNull()
                if (first != null) listOf(first) else emptyList()
            }
        }
    }

    fun clear(): List<AgentMessage> = lock.withLock {
        if (items.isEmpty()) return@withLock emptyList()
        val copy = items.toList()
        items.clear()
        copy
    }
}

/**
 * Stateful wrapper around the low-level agent loop.
 * Owns transcript state, reactive [stateFlow], awaited lifecycle listeners, and steering/follow-up queues.
 * Mirrors TS `@earendil-works/pik-agent-core` `Agent`.
 */
public class Agent(options: AgentOptions) {
    private val stateLock: PikLock = createPikLock()
    private val listeners = LinkedHashSet<suspend (AgentEvent) -> Unit>()
    @Volatile
    private var listenersSnapshot: List<suspend (AgentEvent) -> Unit> = emptyList()
    private val steeringQueue = PendingMessageQueue(options.steeringMode, stateLock)
    private val followUpQueue = PendingMessageQueue(options.followUpMode, stateLock)

    public var convertToLlm: suspend (List<AgentMessage>) -> List<Message> = options.convertToLlm
    public var transformContext: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = options.transformContext
    public var streamFn: StreamFn = options.streamFn
    private val effectiveRunner: AgentTurnRunner = options.turnRunner ?: LocalLoopTurnRunner { this.streamFn }
    public var getApiKey: (suspend (String) -> String?)? = options.getApiKey
    public var resolveAuth: (suspend (String) -> AuthResult?)? = options.resolveAuth
    public var onPayload: (suspend (JsonObject, Model) -> JsonObject?)? = options.onPayload
    public var onResponse: (suspend (ProviderResponse, Model) -> Unit)? = options.onResponse
    public var onProviderStreamEvent: (suspend (AssistantMessageEvent) -> Unit)? = options.onProviderStreamEvent
    public var identity: ClientIdentity? = options.identity
    public var missingToolError: ((ToolCall) -> String)? = options.missingToolError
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

    @Volatile
    private var _model: Model = options.initialState.model
    @Volatile
    private var _thinkingLevel: ThinkingLevel = options.initialState.thinkingLevel
    private var _tools: MutableList<AgentTool> = options.initialState.tools.toMutableList()
    @Volatile
    private var history = MessageHistory(buildInitialMessages(options.initialState))
    private var _isStreaming: Boolean = false
    @Volatile
    private var _streamingMessage: AgentMessage? = null
    private var _pendingToolCalls: MutableSet<String> = LinkedHashSet()
    private var _errorMessage: String? = null
    private var currentRunMessages: MutableList<AgentMessage>? = null
    private var runAgentStarted: Boolean = false
    private var runTurnOpen: Boolean = false
    private var runMessageOpen: Boolean = false
    private var runAgentEnded: Boolean = false

    // Cached immutable snapshot components so streaming MessageUpdate stays O(1) with reference equality
    @Volatile
    private var cachedTools: List<AgentTool> = _tools.toList()
    @Volatile
    private var cachedSystemPrompt: String = computeSystemPrompt(history.snapshot)
    private var cachedPendingToolCalls: Set<String> = emptySet()

    @Volatile
    private var runActive: Boolean = false

    @Volatile
    private var abortRequested: Boolean = false

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var idleSignal: CompletableDeferred<Unit>? = null

    private val _stateFlow = MutableStateFlow(snapshot())
    public val stateFlow: StateFlow<AgentStateSnapshot> = _stateFlow.asStateFlow()

    public val state: AgentStateSnapshot get() = _stateFlow.value

    public val activeCapabilities: RuntimeCapabilities
        get() = effectiveRunner.capabilitiesFor(_model)

    public val systemPrompt: String
        get() = cachedSystemPrompt

    public var model: Model
        get() = _model
        set(value) = stateLock.withLock {
            _model = value
            publishSnapshot()
        }

    public var thinkingLevel: ThinkingLevel
        get() = _thinkingLevel
        set(value) = stateLock.withLock {
            _thinkingLevel = value
            publishSnapshot()
        }

    public var tools: List<AgentTool>
        get() = cachedTools
        set(value) = stateLock.withLock {
            _tools = value.toMutableList()
            cachedTools = _tools.toList()
            publishSnapshot()
        }

    public var messages: List<AgentMessage>
        get() = history.snapshot
        set(value) = stateLock.withLock {
            history = MessageHistory(value)
            cachedSystemPrompt = computeSystemPrompt(history.snapshot)
            publishSnapshot()
        }

    /** Append a locally produced message without replacing the history shared by existing snapshots. */
    public fun appendMessage(message: AgentMessage) = stateLock.withLock {
        recordMessage(message)
        publishSnapshot()
    }

    private fun recordMessage(message: AgentMessage) {
        history.add(message)
        if (message.role == "system") cachedSystemPrompt = computeSystemPrompt(history.snapshot)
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
        stateLock.withLock {
            listeners.add(listener)
            listenersSnapshot = listeners.toList()
        }
        return {
            stateLock.withLock {
                if (listeners.remove(listener)) {
                    listenersSnapshot = listeners.toList()
                }
            }
        }
    }

    public fun steer(message: AgentMessage) {
        if (runActive && effectiveRunner.tryDeliverLiveSteer(message) { undelivered -> steeringQueue.enqueue(undelivered) }) {
            return
        }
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
        val jobToCancel = stateLock.withLock {
            abortRequested = true
            activeJob
        }
        jobToCancel?.cancel(CancellationException("Aborted"))
    }

    public suspend fun waitForIdle() {
        stateLock.withLock { idleSignal }?.await()
    }

    public suspend fun close() {
        effectiveRunner.close()
    }

    public fun reset() {
        stateLock.withLock {
            check(!runActive && activeJob == null) { "Agent is already processing. Wait for completion before resetting." }
            val sysOnly = collectSystemMessages(history.snapshot)
            val baseline = if (sysOnly.isEmpty()) null else getCurrentSystemMessage(sysOnly)
            history = MessageHistory(listOfNotNull(baseline?.toAgentMessage()))
            cachedSystemPrompt = computeSystemPrompt(history.snapshot)
            _isStreaming = false
            _streamingMessage = null
            _pendingToolCalls.clear()
            cachedPendingToolCalls = emptySet()
            _errorMessage = null
            clearAllQueues()
            publishSnapshot()
        }
    }

    public suspend fun prompt(input: String, images: List<ImageContent> = emptyList()) {
        val msg = UserMessage(text = input, images = images, timestamp = currentTimeMillis()).toAgentMessage()
        prompt(listOf(msg))
    }

    public suspend fun prompt(message: AgentMessage) {
        prompt(listOf(message))
    }

    public suspend fun prompt(messages: List<AgentMessage>) {
        currentCoroutineContext().ensureActive()
        val (done, ctx, cfg) = stateLock.withLock {
            check(!runActive && activeJob == null) {
                "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or wait for completion."
            }
            val d = acquireRunLocked()
            Triple(d, createContextSnapshotLocked(), createLoopConfigLocked(skipInitialSteeringPoll = false))
        }
        executeAcquiredLifecycle(done, initialPrompts = messages) {
            effectiveRunner.run(
                request = AgentTurnRequest.Prompt(
                    prompts = messages,
                    context = ctx,
                    config = cfg,
                ),
                emit = ::processEvent,
            )
        }
    }

    public suspend fun continueRun() {
        currentCoroutineContext().ensureActive()
        var promptsToRun: List<AgentMessage>? = null
        var skipInitialSteering = false
        val (done, ctx, cfg) = stateLock.withLock {
            check(!runActive && activeJob == null) { "Agent is already processing. Wait for completion before continuing." }
            val snap = history.snapshot
            val last = snap.lastOrNull()
            require(last != null && snap.any { it.role != "system" }) { "No messages to continue from" }

            if (last.role == "assistant") {
                val queuedSteering = steeringQueue.drain()
                if (queuedSteering.isNotEmpty()) {
                    promptsToRun = queuedSteering
                    skipInitialSteering = true
                } else {
                    val queuedFollowUps = followUpQueue.drain()
                    if (queuedFollowUps.isNotEmpty()) {
                        promptsToRun = queuedFollowUps
                        skipInitialSteering = false
                    } else {
                        throw IllegalStateException("Cannot continue from message role: assistant")
                    }
                }
            }
            val d = acquireRunLocked()
            Triple(d, createContextSnapshotLocked(), createLoopConfigLocked(skipInitialSteeringPoll = skipInitialSteering))
        }

        val prompts = promptsToRun
        executeAcquiredLifecycle(done, initialPrompts = prompts) {
            val request = if (prompts != null) {
                AgentTurnRequest.Prompt(
                    prompts = prompts,
                    context = ctx,
                    config = cfg,
                )
            } else {
                AgentTurnRequest.Continue(
                    context = ctx,
                    config = cfg,
                )
            }
            effectiveRunner.run(
                request = request,
                emit = ::processEvent,
            )
        }
    }

    private fun acquireRunLocked(): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        runActive = true
        abortRequested = false
        idleSignal = done
        _isStreaming = true
        _streamingMessage = null
        _errorMessage = null
        currentRunMessages = ArrayList(4)
        runAgentStarted = false
        runTurnOpen = false
        runMessageOpen = false
        runAgentEnded = false
        publishSnapshot()
        return done
    }

    private fun createContextSnapshotLocked(): AgentContext = AgentContext(
        messages = history.snapshot.toMutableList(),
        tools = cachedTools.toList(),
    )

    private fun createLoopConfigLocked(skipInitialSteeringPoll: Boolean): AgentLoopConfig {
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
            onProviderStreamEvent = onProviderStreamEvent,
            identity = identity,
            missingToolError = missingToolError,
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

    private suspend fun executeAcquiredLifecycle(
        done: CompletableDeferred<Unit>,
        initialPrompts: List<AgentMessage>? = null,
        executor: suspend () -> Unit,
    ) {
        var executorEntered = false
        try {
            coroutineScope {
                // Start lazily so activeJob & abortRequested are checked atomically BEFORE executor()
                // can begin executing or issuing a billable streamFn call.
                val job = launch(start = CoroutineStart.LAZY) {
                    stateLock.withLock { executorEntered = true }
                    try {
                        executor()
                    } catch (e: CancellationException) {
                        withContext(NonCancellable) {
                            handleRunFailure(e, aborted = true)
                        }
                    } catch (e: Throwable) {
                        withContext(NonCancellable) {
                            handleRunFailure(e, aborted = false)
                        }
                    }
                }
                val alreadyAborted = stateLock.withLock {
                    activeJob = job
                    abortRequested
                }
                if (alreadyAborted) {
                    job.cancel(CancellationException("Aborted"))
                } else {
                    job.start()
                }
                job.join()
            }
        } finally {
            try {
                val (entered, needsRecovery) = stateLock.withLock {
                    executorEntered to (!executorEntered || !runAgentEnded)
                }
                if (needsRecovery) {
                    withContext(NonCancellable) {
                        if (!entered) {
                            processEvent(AgentEvent.AgentStart)
                            processEvent(AgentEvent.TurnStart)
                            if (initialPrompts != null) {
                                for (p in initialPrompts) {
                                    processEvent(AgentEvent.MessageStart(p))
                                    processEvent(AgentEvent.MessageEnd(p))
                                }
                            }
                        }
                        handleRunFailure(CancellationException("Aborted"), aborted = true)
                    }
                }
            } finally {
                stateLock.withLock {
                    _isStreaming = false
                    _streamingMessage = null
                    _pendingToolCalls.clear()
                    cachedPendingToolCalls = emptySet()
                    activeJob = null
                    runActive = false
                    abortRequested = false
                    currentRunMessages = null
                    runAgentStarted = false
                    runTurnOpen = false
                    runMessageOpen = false
                    runAgentEnded = false
                    publishSnapshot()
                    idleSignal = null
                }
                done.complete(Unit)
            }
        }
    }

    private suspend fun handleRunFailure(error: Throwable, aborted: Boolean) {
        val (alreadyEnded, started, turnOpen, msgOpen, openPartial) = stateLock.withLock {
            LifecycleFlags(
                ended = runAgentEnded,
                started = runAgentStarted,
                turnOpen = runTurnOpen,
                msgOpen = runMessageOpen,
                streamingMessage = _streamingMessage,
            )
        }
        if (alreadyEnded) return
        if (!started) processEvent(AgentEvent.AgentStart)
        if (!turnOpen) processEvent(AgentEvent.TurnStart)

        val partialAssistant = if (msgOpen) openPartial?.asAssistantOrNull() else null
        if (msgOpen && partialAssistant == null && openPartial != null) {
            // An open non-assistant message (e.g. UserMessage or ToolResultMessage) was interrupted by a
            // listener failure; close it before starting the assistant failure message so MessageStart/End stay paired.
            processEvent(AgentEvent.MessageEnd(openPartial))
        }
        val failureMessage = if (partialAssistant != null) {
            partialAssistant.copy(
                stopReason = if (aborted) StopReason.ABORTED else StopReason.ERROR,
                errorMessage = error.message ?: error.toString(),
                thinkingLevel = _thinkingLevel,
            ).toAgentMessage()
        } else {
            AssistantMessage(
                content = listOf(TextContent("")),
                api = _model.api,
                provider = _model.provider,
                model = _model.id,
                usage = Usage.empty(),
                stopReason = if (aborted) StopReason.ABORTED else StopReason.ERROR,
                errorMessage = error.message ?: error.toString(),
                thinkingLevel = _thinkingLevel,
                timestamp = currentTimeMillis(),
            ).toAgentMessage()
        }
        if (partialAssistant == null) {
            processEvent(AgentEvent.MessageStart(failureMessage))
        }
        processEvent(AgentEvent.MessageEnd(failureMessage))
        processEvent(AgentEvent.TurnEnd(failureMessage, emptyList()))
        val runMsgs = stateLock.withLock { currentRunMessages?.toList() } ?: listOf(failureMessage)
        processEvent(AgentEvent.AgentEnd(runMsgs))
    }

    private data class LifecycleFlags(
        val ended: Boolean,
        val started: Boolean,
        val turnOpen: Boolean,
        val msgOpen: Boolean,
        val streamingMessage: AgentMessage?,
    )

    private suspend fun processEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.MessageUpdate -> {
                // O(1) lock-free fast path when throttled preview snapshot reference is unchanged
                if (_streamingMessage !== event.message) {
                    stateLock.withLock {
                        if (_streamingMessage !== event.message) {
                            _streamingMessage = event.message
                            _stateFlow.value = _stateFlow.value.copy(streamingMessage = event.message)
                        }
                    }
                }
                val snap = listenersSnapshot
                for (i in snap.indices) {
                    snap[i](event)
                }
                return
            }
            is AgentEvent.AgentStart -> stateLock.withLock {
                runAgentStarted = true
                publishSnapshot()
            }
            is AgentEvent.TurnStart -> stateLock.withLock {
                runTurnOpen = true
                publishSnapshot()
            }
            is AgentEvent.MessageStart -> stateLock.withLock {
                runMessageOpen = true
                _streamingMessage = event.message
                publishSnapshot()
            }
            is AgentEvent.MessageEnd -> stateLock.withLock {
                runMessageOpen = false
                _streamingMessage = null
                recordMessage(event.message)
                currentRunMessages?.add(event.message)
                publishSnapshot()
            }
            is AgentEvent.ToolExecutionStart -> stateLock.withLock {
                _pendingToolCalls.add(event.toolCallId)
                cachedPendingToolCalls = _pendingToolCalls.toSet()
                publishSnapshot()
            }
            is AgentEvent.ToolExecutionEnd -> stateLock.withLock {
                _pendingToolCalls.remove(event.toolCallId)
                cachedPendingToolCalls = _pendingToolCalls.toSet()
                publishSnapshot()
            }
            is AgentEvent.TurnEnd -> stateLock.withLock {
                runTurnOpen = false
                val err = event.message.asAssistantOrNull()?.errorMessage
                if (err != null) _errorMessage = err
                publishSnapshot()
            }
            is AgentEvent.AgentEnd -> stateLock.withLock {
                runAgentEnded = true
                runTurnOpen = false
                runMessageOpen = false
                _streamingMessage = null
                publishSnapshot()
            }
            else -> stateLock.withLock {
                publishSnapshot()
            }
        }

        val snap = listenersSnapshot
        for (i in snap.indices) {
            snap[i](event)
        }
    }

    private fun snapshot(): AgentStateSnapshot = AgentStateSnapshot(
        systemPrompt = cachedSystemPrompt,
        model = _model,
        thinkingLevel = _thinkingLevel,
        tools = cachedTools,
        messages = history.snapshot,
        isStreaming = _isStreaming,
        streamingMessage = _streamingMessage,
        pendingToolCalls = cachedPendingToolCalls,
        errorMessage = _errorMessage,
    )

    private fun publishSnapshot() {
        _stateFlow.value = snapshot()
    }

    private companion object {
        fun collectSystemMessages(messages: List<AgentMessage>): List<Message> {
            var out: ArrayList<Message>? = null
            for (msg in messages) {
                val sys = msg.asSystemOrNull() ?: continue
                if (out == null) out = ArrayList(2)
                out.add(sys)
            }
            return out ?: emptyList()
        }

        fun computeSystemPrompt(messages: List<AgentMessage>): String {
            val sysOnly = collectSystemMessages(messages)
            return if (sysOnly.isEmpty()) "" else getCurrentSystemPrompt(sysOnly)
        }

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
