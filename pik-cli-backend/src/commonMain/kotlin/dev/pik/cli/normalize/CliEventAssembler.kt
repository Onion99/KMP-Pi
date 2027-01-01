package dev.pik.cli.normalize

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentEventSink
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.currentTimeMillis
import kotlinx.serialization.json.JsonObject

/**
 * Stateful per-run assembler that converts discrete external CLI streaming events into strictly
 * paired [AgentEvent] and [AssistantMessageEvent] sequences identical to `runAgentLoop`.
 *
 * Invariants enforced:
 * - Every `AgentStart` is matched by `AgentEnd`.
 * - Every `TurnStart` is matched by `TurnEnd`.
 * - Every `MessageStart` is matched by `MessageEnd` before any subsequent message opens.
 * - Multi-step tool interactions close the assistant message carrying `ToolCall` blocks before
 *   emitting `ToolResultMessage`, then open a fresh turn/assistant message for follow-up output.
 */
public class CliEventAssembler(
    private val model: Model,
    private val thinkingLevel: ThinkingLevel,
    private val vendor: String,
    private val emit: AgentEventSink,
    private val toolUpdateThrottleMs: Long = 16L,
    private val clockMs: () -> Long = ::currentTimeMillis,
    private val toolResultGuard: ((toolName: String, result: AgentToolResult) -> AgentToolResult)? = null,
    private val maxToolOutputChars: Int = DEFAULT_MAX_TOOL_OUTPUT_CHARS,
    private val onContextUpdate: ((contextTokens: Long?, contextWindow: Int?) -> Unit)? = null,
    private val onRemoteCompacted: (() -> Unit)? = null,
) {
    private class CopyCreditTextAcc(
        private val immediateThresholdChars: Int = 256,
        private val creditPerChar: Long = 4L,
        private val maxRetainedChars: Int = 4 * 1024 * 1024,
    ) {
        private var buffer = StringBuilder()
        private var headOffset: Int = 0
        private var cachedSnapshot: String = ""
        private var dirty: Boolean = false
        private var hasMaterializedOnce: Boolean = false
        private var copyCredit: Long = 0L
        private var truncatedChars: Long = 0L

        private val activeLen: Int get() = buffer.length - headOffset

        val isNotEmpty: Boolean get() = activeLen > 0 || truncatedChars > 0L

        fun clear() {
            if (buffer.length > 256 * 1024) {
                buffer = StringBuilder()
            } else {
                buffer.clear()
            }
            headOffset = 0
            cachedSnapshot = ""
            dirty = false
            hasMaterializedOnce = false
            copyCredit = 0L
            truncatedChars = 0L
        }

        fun append(delta: String) {
            if (delta.isEmpty()) return
            if (maxRetainedChars > 0 && activeLen + delta.length > maxRetainedChars) {
                val overflow = (activeLen + delta.length) - maxRetainedChars
                if (overflow >= activeLen) {
                    truncatedChars += activeLen.toLong()
                    buffer.clear()
                    headOffset = 0
                    val takeStart = (delta.length - maxRetainedChars).coerceAtLeast(0)
                    truncatedChars += takeStart.toLong()
                    buffer.append(delta, takeStart, delta.length)
                } else {
                    truncatedChars += overflow.toLong()
                    headOffset += overflow
                    buffer.append(delta)
                    // 2x amortized compaction: shift once per maxRetainedChars instead of on every delta.
                    if (headOffset >= maxRetainedChars) {
                        buffer.deleteRange(0, headOffset)
                        headOffset = 0
                    }
                }
                dirty = true
                copyCredit += delta.length.toLong() * creditPerChar
                return
            }
            buffer.append(delta)
            dirty = true
            copyCredit += delta.length.toLong() * creditPerChar
        }

        private fun materializeNow(): String {
            val tail = if (headOffset == 0) buffer.toString() else buffer.substring(headOffset, buffer.length)
            return if (truncatedChars > 0L) {
                "[...earlier $truncatedChars chars truncated...]\n$tail"
            } else {
                tail
            }
        }

        /** Amortized O(N) preview snapshot (`<= ~4x` total char copies regardless of delta count). */
        fun previewSnapshot(): Pair<String, Boolean> {
            if (!dirty) return cachedSnapshot to false
            val len = activeLen
            val shouldMaterialize = !hasMaterializedOnce ||
                len <= immediateThresholdChars ||
                copyCredit >= len.toLong()
            if (shouldMaterialize) {
                cachedSnapshot = materializeNow()
                hasMaterializedOnce = true
                dirty = false
                copyCredit = 0L
                return cachedSnapshot to true
            }
            return cachedSnapshot to false
        }

        fun fullText(): String {
            if (dirty) {
                cachedSnapshot = materializeNow()
                hasMaterializedOnce = true
                dirty = false
                copyCredit = 0L
            }
            return cachedSnapshot
        }
    }

    private data class ActiveToolState(
        val callId: String,
        val normalizedName: String,
        val rawName: String,
        val args: JsonObject,
        val startMs: Long,
        val outputAcc: CopyCreditTextAcc = CopyCreditTextAcc(),
        var lastDiff: String? = null,
        var firstChangedLine: Int? = null,
        var lastUpdateEmitMs: Long = Long.MIN_VALUE,
        var updateEmitCount: Int = 0,
    )

    private val runStartMs = currentTimeMillis()
    private val producedMessages = mutableListOf<AgentMessage>()

    private var agentStarted = false
    private var turnOpen = false
    private var assistantOpen = false
    private var finished = false

    private var activeBlocks = mutableListOf<ContentBlock>()
    private var openBlockType: String? = null // "thinking" | "text"
    private var openBlockIndex: Int = -1
    private val openBlockAcc = CopyCreditTextAcc()
    private var cachedPartialAsst: AssistantMessage? = null
    private var cachedPartialWrapped: AgentMessage? = null

    private var lastClosedAssistant: AgentMessage? = null
    private var stepToolResults = mutableListOf<ToolResultMessage>()
    private val activeTools = LinkedHashMap<String, ActiveToolState>()

    private var currentUsage: Usage = Usage.empty()
    private var currentContextTokens: Long? = null
    private var currentContextWindow: Int? = null
    private var usageReportedThisRun: Boolean = false
    private var usageAttachedToEmittedMessage: Boolean = false
    private var responseModel: String? = null
    private var stepStartMs: Long = runStartMs

    /** Latest authoritative runtime context window size reported during this turn, if any. */
    public val resolvedContextWindow: Int?
        get() = currentContextWindow

    /** Latest authoritative point-in-time context token occupancy reported during this turn, if any. */
    public val resolvedContextTokens: Long?
        get() = currentContextTokens

    /** True once any external tool call has begun executing in this run (forbids blind crash replay). */
    public var hasStartedAnyTool: Boolean = false
        private set

    /** True once any assistant thinking, text, or tool output has been emitted to subscribers. */
    public var hasEmittedAssistantOutput: Boolean = false
        private set

    public val hasStarted: Boolean
        get() = agentStarted

    public val isFinished: Boolean
        get() = finished

    public fun isShellTool(callId: String): Boolean {
        val name = activeTools[callId]?.normalizedName ?: return false
        return name == "bash" || name == "powershell"
    }

    public suspend fun beginRun(initialPrompts: List<AgentMessage>) {
        if (agentStarted) return
        agentStarted = true
        emit(AgentEvent.AgentStart)
        turnOpen = true
        emit(AgentEvent.TurnStart)
        for (prompt in initialPrompts) {
            emit(AgentEvent.MessageStart(prompt))
            emit(AgentEvent.MessageEnd(prompt))
            producedMessages += prompt
        }
    }

    public fun setResponseModel(modelId: String?) {
        val clean = modelId?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && clean != responseModel) {
            responseModel = clean
            invalidatePartialCache()
        }
    }

    /**
     * Records cumulative turn billing [Usage]. Any explicit point-in-time [currentContextTokens]
     * or [currentContextWindow] already recorded via [updateContextOccupancy] is preserved unless
     * [usage] carries newer positive values for those fields.
     */
    public fun updateUsage(usage: Usage) {
        val nextCtxTokens = usage.contextTokens?.takeIf { it > 0L }
        val nextCtxWindow = usage.contextWindow?.takeIf { it > 0 }
        val hasAny = usage != Usage.empty() || nextCtxTokens != null || nextCtxWindow != null
        if (hasAny) {
            usageReportedThisRun = true
        }
        var changed = false
        if (usage != currentUsage) {
            currentUsage = usage
            changed = true
        }
        if (nextCtxTokens != null && nextCtxTokens != currentContextTokens) {
            currentContextTokens = nextCtxTokens
            changed = true
        }
        if (nextCtxWindow != null && nextCtxWindow != currentContextWindow) {
            currentContextWindow = nextCtxWindow
            changed = true
        }
        if (changed) {
            invalidatePartialCache()
            val liveTokens = currentContextTokens ?: usage.totalTokens.takeIf { it > 0L }
            if (liveTokens != null || currentContextWindow != null) {
                onContextUpdate?.invoke(liveTokens, currentContextWindow)
            }
        }
    }

    /**
     * Records an authoritative point-in-time context window occupancy and/or runtime context window
     * size (e.g. Claude per-step `assistant.message.usage`, Codex `thread/tokenUsage/updated.last`
     * + `modelContextWindow`, ACP `usage_update.{used, size}`). Never overwritten by later
     * cumulative turn billing summaries.
     */
    public fun updateContextOccupancy(
        contextTokens: Long? = null,
        contextWindow: Int? = null,
    ) {
        val validTok = contextTokens?.takeIf { it > 0L }
        val validWin = contextWindow?.takeIf { it > 0 }
        if (validTok == null && validWin == null) return
        usageReportedThisRun = true
        var changed = false
        if (validTok != null && validTok != currentContextTokens) {
            currentContextTokens = validTok
            changed = true
        }
        if (validWin != null && validWin != currentContextWindow) {
            currentContextWindow = validWin
            changed = true
        }
        if (changed) {
            invalidatePartialCache()
            onContextUpdate?.invoke(currentContextTokens, currentContextWindow)
        }
    }

    /**
     * Signals that the external CLI compacted its remote session mid-turn (e.g. Codex
     * `thread/compacted`), invalidating any pre-compaction context occupancy snapshot.
     */
    public fun notifyRemoteCompacted() {
        currentContextTokens = null
        invalidatePartialCache()
        onRemoteCompacted?.invoke()
    }

    public suspend fun onThinkingDelta(delta: String) {
        if (delta.isEmpty() || finished) return
        hasEmittedAssistantOutput = true
        ensureStepReadyForAssistant()
        ensureAssistantOpen()
        if (openBlockType != "thinking") {
            closeOpenContentBlock()
            openBlockType = "thinking"
            openBlockIndex = activeBlocks.size
            openBlockAcc.clear()
            activeBlocks += ThinkingContent("")
            val (partial, wrapped) = refreshPartialCache()
            emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.ThinkingStart(openBlockIndex, partial)))
        }
        openBlockAcc.append(delta)
        val (snap, changed) = openBlockAcc.previewSnapshot()
        val (partial, wrapped) = if (changed || cachedPartialAsst == null) {
            activeBlocks[openBlockIndex] = ThinkingContent(snap)
            refreshPartialCache()
        } else {
            cachedPartialAsst!! to cachedPartialWrapped!!
        }
        emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.ThinkingDelta(openBlockIndex, delta, partial)))
    }

    public suspend fun onTextDelta(delta: String) {
        if (delta.isEmpty() || finished) return
        hasEmittedAssistantOutput = true
        ensureStepReadyForAssistant()
        ensureAssistantOpen()
        if (openBlockType != "text") {
            closeOpenContentBlock()
            openBlockType = "text"
            openBlockIndex = activeBlocks.size
            openBlockAcc.clear()
            activeBlocks += TextContent("")
            val (partial, wrapped) = refreshPartialCache()
            emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.TextStart(openBlockIndex, partial)))
        }
        openBlockAcc.append(delta)
        val (snap, changed) = openBlockAcc.previewSnapshot()
        val (partial, wrapped) = if (changed || cachedPartialAsst == null) {
            activeBlocks[openBlockIndex] = TextContent(snap)
            refreshPartialCache()
        } else {
            cachedPartialAsst!! to cachedPartialWrapped!!
        }
        emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.TextDelta(openBlockIndex, delta, partial)))
    }

    public suspend fun onToolStart(
        callId: String,
        rawName: String,
        rawArgs: JsonObject = JsonObject(emptyMap()),
        acpKind: String? = null,
        title: String? = null,
    ) {
        if (finished) return
        if (callId in activeTools) return
        hasStartedAnyTool = true
        hasEmittedAssistantOutput = true
        ensureStepReadyForAssistant()
        ensureAssistantOpen()
        closeOpenContentBlock()

        val norm = CliToolNormalizer.normalizeToolCall(
            vendor = vendor,
            rawName = rawName,
            rawArgs = rawArgs,
            acpKind = acpKind,
            title = title,
        )
        val tc = ToolCall(
            id = callId,
            name = norm.toolName,
            arguments = norm.args,
        )
        val idx = activeBlocks.size
        activeBlocks += tc
        val (partial, wrapped) = refreshPartialCache()
        emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.ToolCallStart(idx, partial)))
        emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.ToolCallEnd(idx, tc, partial)))

        activeTools[callId] = ActiveToolState(
            callId = callId,
            normalizedName = norm.toolName,
            rawName = norm.rawToolName,
            args = norm.args,
            startMs = currentTimeMillis(),
            outputAcc = CopyCreditTextAcc(maxRetainedChars = maxToolOutputChars),
            lastDiff = CliToolNormalizer.extractUnifiedDiff(rawArgs),
        )
        emit(AgentEvent.ToolExecutionStart(toolCallId = callId, toolName = norm.toolName, args = norm.args))
    }

    public suspend fun onToolUpdate(
        callId: String,
        outputDelta: String? = null,
        diff: String? = null,
        firstChangedLine: Int? = null,
        replaceOutput: Boolean = false,
    ) {
        if (finished) return
        val state = activeTools[callId] ?: return
        if (replaceOutput) {
            state.outputAcc.clear()
        }
        if (!outputDelta.isNullOrEmpty()) state.outputAcc.append(outputDelta)
        val diffChanged = !diff.isNullOrBlank() && diff != state.lastDiff
        if (diffChanged) state.lastDiff = diff
        if (firstChangedLine != null) state.firstChangedLine = firstChangedLine

        val now = clockMs()
        val shouldEmit = state.updateEmitCount == 0 ||
            diffChanged ||
            toolUpdateThrottleMs <= 0L ||
            (now - state.lastUpdateEmitMs) >= toolUpdateThrottleMs
        if (!shouldEmit) return

        state.lastUpdateEmitMs = now
        state.updateEmitCount++
        val (previewText, _) = state.outputAcc.previewSnapshot()
        val details = CliToolNormalizer.buildResultDetails(
            rawToolName = state.rawName,
            vendor = vendor,
            diff = state.lastDiff,
            firstChangedLine = state.firstChangedLine,
        )
        val partial = AgentToolResult(
            content = listOf(TextContent(previewText)),
            details = details,
            isError = false,
        )
        emit(
            AgentEvent.ToolExecutionUpdate(
                toolCallId = callId,
                toolName = state.normalizedName,
                args = state.args,
                partialResult = partial,
            ),
        )
    }

    public suspend fun onToolEnd(
        callId: String,
        output: String? = null,
        isError: Boolean = false,
        exitCode: Int? = null,
        diff: String? = null,
        firstChangedLine: Int? = null,
        extraDetails: JsonObject? = null,
    ) {
        if (finished) return
        val state = activeTools.remove(callId) ?: return
        // Close the open assistant message carrying this toolCall before emitting ToolResultMessage.
        if (assistantOpen) {
            closeAssistantMessage(stopReason = StopReason.TOOL_USE, errorMessage = null, includeUsage = false)
        }
        val finalOutput = when {
            !output.isNullOrEmpty() -> output
            state.outputAcc.isNotEmpty -> state.outputAcc.fullText()
            else -> ""
        }
        val finalDiff = diff?.takeIf { it.isNotBlank() } ?: state.lastDiff
        val finalFirstLine = firstChangedLine ?: state.firstChangedLine
        val details = CliToolNormalizer.buildResultDetails(
            rawToolName = state.rawName,
            vendor = vendor,
            diff = finalDiff,
            firstChangedLine = finalFirstLine,
            exitCode = exitCode,
            extra = extraDetails,
        )
        val result = guardFinalToolResult(
            toolName = state.normalizedName,
            rawOutput = finalOutput,
            details = details,
            isError = isError,
        )
        val duration = (currentTimeMillis() - state.startMs).coerceAtLeast(0L)
        emit(
            AgentEvent.ToolExecutionEnd(
                toolCallId = callId,
                toolName = state.normalizedName,
                result = result,
                isError = isError,
                durationMs = duration,
            ),
        )
        val toolResultMsg = ToolResultMessage(
            toolCallId = callId,
            toolName = state.normalizedName,
            content = result.content,
            details = result.details,
            isError = isError,
            timestamp = currentTimeMillis(),
            durationMs = duration,
        )
        val wrapped = toolResultMsg.toAgentMessage()
        emit(AgentEvent.MessageStart(wrapped))
        emit(AgentEvent.MessageEnd(wrapped))
        producedMessages += wrapped
        stepToolResults += toolResultMsg
    }

    public suspend fun finishRun(
        stopReason: StopReason,
        errorMessage: String? = null,
    ): List<AgentMessage> {
        if (finished) return producedMessages.toList()
        finished = true
        if (!agentStarted) {
            agentStarted = true
            emit(AgentEvent.AgentStart)
        }
        if (!turnOpen) {
            turnOpen = true
            emit(AgentEvent.TurnStart)
        }

        // Preserve a completed final response before draining any stale dangling tools from earlier
        // steps so the real final AssistantMessage never gets mislabeled TOOL_USE or stripped of usage.
        var preservedFinalAssistant: AgentMessage? = null
        if (activeTools.isNotEmpty()) {
            val openOwnsDanglingTool = assistantOpen && activeBlocks.any { it is ToolCall && it.id in activeTools }
            if (assistantOpen && !openOwnsDanglingTool) {
                preservedFinalAssistant = closeAssistantMessage(
                    stopReason = stopReason,
                    errorMessage = errorMessage,
                    includeUsage = true,
                )
            }
            val dangling = activeTools.keys.toList()
            for (id in dangling) {
                val st = activeTools.remove(id) ?: continue
                if (assistantOpen) {
                    closeAssistantMessage(
                        stopReason = StopReason.TOOL_USE,
                        errorMessage = null,
                        includeUsage = (stopReason == StopReason.STOP),
                    )
                }
                val errText = errorMessage ?: if (stopReason == StopReason.ABORTED) "Aborted" else "Interrupted"
                val res = guardFinalToolResult(
                    toolName = st.normalizedName,
                    rawOutput = stateTextOr(st, errText),
                    details = CliToolNormalizer.buildResultDetails(
                        st.rawName,
                        vendor,
                        diff = st.lastDiff,
                        firstChangedLine = st.firstChangedLine,
                    ),
                    isError = true,
                )
                emit(AgentEvent.ToolExecutionEnd(id, st.normalizedName, res, isError = true))
                val tr = ToolResultMessage(
                    toolCallId = id,
                    toolName = st.normalizedName,
                    content = res.content,
                    details = res.details,
                    isError = true,
                    timestamp = currentTimeMillis(),
                )
                val wrapped = tr.toAgentMessage()
                emit(AgentEvent.MessageStart(wrapped))
                emit(AgentEvent.MessageEnd(wrapped))
                producedMessages += wrapped
                stepToolResults += tr
            }
        }

        val finalAssistant: AgentMessage = when {
            preservedFinalAssistant != null -> preservedFinalAssistant
            assistantOpen -> closeAssistantMessage(stopReason = stopReason, errorMessage = errorMessage, includeUsage = true)
            lastClosedAssistant != null && stepToolResults.isNotEmpty() && stopReason == StopReason.STOP -> {
                if (usageReportedThisRun && !usageAttachedToEmittedMessage) {
                    // Close the completed tool step and emit a minimal final stop message carrying
                    // the turn's authoritative usage & context snapshot so it is never dropped.
                    emit(AgentEvent.TurnEnd(lastClosedAssistant!!, stepToolResults.toList()))
                    stepToolResults.clear()
                    lastClosedAssistant = null
                    emit(AgentEvent.TurnStart)
                    ensureAssistantOpen()
                    if (activeBlocks.isEmpty()) {
                        activeBlocks += TextContent("")
                    }
                    closeAssistantMessage(stopReason = stopReason, errorMessage = errorMessage, includeUsage = true)
                } else {
                    // Close the completed tool step without an extra empty assistant message.
                    lastClosedAssistant!!
                }
            }
            else -> {
                if (lastClosedAssistant != null && stepToolResults.isNotEmpty()) {
                    emit(AgentEvent.TurnEnd(lastClosedAssistant!!, stepToolResults.toList()))
                    stepToolResults.clear()
                    lastClosedAssistant = null
                    emit(AgentEvent.TurnStart)
                }
                ensureAssistantOpen()
                if (activeBlocks.isEmpty()) {
                    activeBlocks += TextContent("")
                }
                closeAssistantMessage(stopReason = stopReason, errorMessage = errorMessage, includeUsage = true)
            }
        }

        emit(AgentEvent.TurnEnd(finalAssistant, stepToolResults.toList()))
        turnOpen = false
        stepToolResults.clear()
        lastClosedAssistant = null

        val snapshot = producedMessages.toList()
        emit(AgentEvent.AgentEnd(snapshot))
        return snapshot
    }

    private suspend fun ensureStepReadyForAssistant() {
        if (!agentStarted) {
            agentStarted = true
            emit(AgentEvent.AgentStart)
        }
        if (!turnOpen) {
            turnOpen = true
            emit(AgentEvent.TurnStart)
        }
        // If a previous assistant message was closed and produced tool results, end that turn and start the next step.
        if (!assistantOpen && lastClosedAssistant != null && stepToolResults.isNotEmpty()) {
            emit(AgentEvent.TurnEnd(lastClosedAssistant!!, stepToolResults.toList()))
            stepToolResults.clear()
            lastClosedAssistant = null
            emit(AgentEvent.TurnStart)
        }
    }

    private fun stateTextOr(st: ActiveToolState, fallback: String): String =
        st.outputAcc.fullText().ifBlank { fallback }

    private fun guardFinalToolResult(
        toolName: String,
        rawOutput: String,
        details: JsonObject,
        isError: Boolean,
    ): AgentToolResult {
        val guard = toolResultGuard
        if (guard != null) {
            return guard(
                toolName,
                AgentToolResult(
                    content = listOf(TextContent(rawOutput)),
                    details = details,
                    isError = isError,
                ),
            )
        }
        val bounded = boundDirectOutput(rawOutput, maxToolOutputChars)
        return AgentToolResult(
            content = listOf(TextContent(bounded)),
            details = details,
            isError = isError,
        )
    }

    private fun boundDirectOutput(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        val headLen = (maxChars / 2).coerceAtLeast(1024).coerceAtMost(text.length)
        val tailLen = (maxChars - headLen).coerceAtLeast(0).coerceAtMost(text.length - headLen)
        val omitted = (text.length - headLen - tailLen).coerceAtLeast(0)
        return buildString(headLen + tailLen + 96) {
            append(text, 0, headLen)
            append("\n\n[CliEventAssembler: omitted ").append(omitted).append(" chars (exceeded ")
                .append(maxChars).append(" char retention limit)]\n\n")
            if (tailLen > 0) {
                append(text, text.length - tailLen, text.length)
            }
        }
    }

    public companion object {
        public const val DEFAULT_MAX_TOOL_OUTPUT_CHARS: Int = 4 * 1024 * 1024
    }

    private fun invalidatePartialCache() {
        cachedPartialAsst = null
        cachedPartialWrapped = null
    }

    private fun refreshPartialCache(): Pair<AssistantMessage, AgentMessage> {
        val partial = buildPartialAssistant(StopReason.PENDING)
        val wrapped = partial.toAgentMessage()
        cachedPartialAsst = partial
        cachedPartialWrapped = wrapped
        return partial to wrapped
    }

    private suspend fun ensureAssistantOpen() {
        if (assistantOpen) return
        assistantOpen = true
        activeBlocks = mutableListOf()
        openBlockType = null
        openBlockIndex = -1
        openBlockAcc.clear()
        invalidatePartialCache()
        stepStartMs = currentTimeMillis()
        val (initial, wrapped) = refreshPartialCache()
        emit(AgentEvent.MessageStart(wrapped))
        emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.Start(initial)))
    }

    private suspend fun closeOpenContentBlock() {
        val kind = openBlockType ?: return
        val idx = openBlockIndex
        val text = openBlockAcc.fullText()
        openBlockType = null
        openBlockIndex = -1
        openBlockAcc.clear()
        when (kind) {
            "thinking" -> {
                activeBlocks[idx] = ThinkingContent(text)
                val (partial, wrapped) = refreshPartialCache()
                emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.ThinkingEnd(idx, text, partial)))
            }
            "text" -> {
                activeBlocks[idx] = TextContent(text)
                val (partial, wrapped) = refreshPartialCache()
                emit(AgentEvent.MessageUpdate(wrapped, AssistantMessageEvent.TextEnd(idx, text, partial)))
            }
        }
    }

    private fun effectiveUsage(): Usage {
        val base = currentUsage
        val ctxTok = currentContextTokens ?: base.contextTokens
        val ctxWin = currentContextWindow ?: base.contextWindow
        return if (ctxTok == base.contextTokens && ctxWin == base.contextWindow) {
            base
        } else {
            base.copy(contextTokens = ctxTok, contextWindow = ctxWin)
        }
    }

    private suspend fun closeAssistantMessage(
        stopReason: StopReason,
        errorMessage: String?,
        includeUsage: Boolean,
    ): AgentMessage {
        closeOpenContentBlock()
        if (includeUsage && usageReportedThisRun) {
            usageAttachedToEmittedMessage = true
        }
        val finalAsst = buildPartialAssistant(
            stopReason = stopReason,
            errorMessage = errorMessage,
            includeUsage = includeUsage,
            durationMs = (currentTimeMillis() - stepStartMs).coerceAtLeast(0L),
        )
        val wrapped = finalAsst.toAgentMessage()
        val ame = if (stopReason == StopReason.ERROR || stopReason == StopReason.ABORTED) {
            AssistantMessageEvent.Error(stopReason, finalAsst)
        } else {
            AssistantMessageEvent.Done(stopReason, finalAsst)
        }
        emit(AgentEvent.MessageUpdate(wrapped, ame))
        emit(AgentEvent.MessageEnd(wrapped))
        assistantOpen = false
        activeBlocks = mutableListOf()
        producedMessages += wrapped
        lastClosedAssistant = wrapped
        return wrapped
    }

    private fun buildPartialAssistant(
        stopReason: StopReason,
        errorMessage: String? = null,
        includeUsage: Boolean = true,
        durationMs: Long? = null,
    ): AssistantMessage = AssistantMessage(
        content = activeBlocks.toList(),
        api = model.api,
        provider = model.provider,
        model = model.id,
        responseModel = responseModel,
        thinkingLevel = thinkingLevel,
        usage = if (includeUsage) effectiveUsage() else Usage.empty(),
        stopReason = stopReason,
        errorMessage = errorMessage,
        timestamp = currentTimeMillis(),
        durationMs = durationMs,
    )
}
