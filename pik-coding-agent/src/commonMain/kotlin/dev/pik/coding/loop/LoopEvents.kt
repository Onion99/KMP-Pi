package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.runtime.toJsonWireString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
public sealed interface LoopEvent {
    public val runId: String
    public val timestampMs: Long

    @Serializable
    @SerialName("loop_run_started")
    public data class RunStarted(
        override val runId: String,
        val planId: String,
        val planName: String,
        val goal: String,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_run_status")
    public data class RunStatusChanged(
        override val runId: String,
        val status: LoopRunStatus,
        val reason: String? = null,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_track_status")
    public data class TrackStatusChanged(
        override val runId: String,
        val trackId: String,
        val status: TrackRunStatus,
        val message: String? = null,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_step_started")
    public data class StepStarted(
        override val runId: String,
        val stepRunId: String,
        val trackId: String,
        val nodePath: String,
        val stepId: String,
        val roleId: String,
        val iteration: Int,
        val sessionFile: String? = null,
        val effectiveCwd: String,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_step_session_debug")
    public data class StepSessionDebug(
        override val runId: String,
        val snapshot: LoopStepSessionDebugSnapshot,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_step_completed")
    public data class StepCompleted(
        override val runId: String,
        val stepRunId: String,
        val trackId: String,
        val nodePath: String,
        val stepId: String,
        val roleId: String,
        val iteration: Int,
        val outcome: StepOutcome,
        val deltaTokens: Long,
        val deltaCostUsd: Double,
        val sessionFile: String? = null,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_verifier_finished")
    public data class VerifierFinished(
        override val runId: String,
        val trackId: String,
        val stepId: String,
        val command: String,
        val passed: Boolean,
        val outputTail: String,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_blackboard_updated")
    public data class BlackboardUpdated(
        override val runId: String,
        val entry: BlackboardEntry,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_mailbox_posted")
    public data class MailboxPosted(
        override val runId: String,
        val message: MailboxMessage,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_mailbox_closed")
    public data class MailboxClosed(
        override val runId: String,
        val channel: String,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_directive_injected")
    public data class DirectiveInjected(
        override val runId: String,
        val directive: LoopDirective,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_warning")
    public data class Warning(
        override val runId: String,
        val trackId: String? = null,
        val message: String,
        override val timestampMs: Long,
    ) : LoopEvent

    @Serializable
    @SerialName("loop_run_completed")
    public data class RunCompleted(
        override val runId: String,
        val status: LoopRunStatus,
        val reason: String? = null,
        val totalSteps: Int,
        val totalTokens: Long,
        val totalCostUsd: Double,
        override val timestampMs: Long,
    ) : LoopEvent

    /**
     * In-process forwarded AgentSessionEvent for TUI/NDJSON/RPC streaming without double-escaping JSON.
     */
    public data class StepSessionEvent(
        override val runId: String,
        val trackId: String,
        val stepId: String,
        val roleId: String,
        val sessionEvent: AgentSessionEvent,
        override val timestampMs: Long,
    ) : LoopEvent {
        internal var preEscapedPrefix: String? = null
    }
}

internal fun buildStepSessionWirePrefix(
    runId: String,
    trackId: String,
    stepId: String,
    roleId: String,
): String = buildString(96 + runId.length + trackId.length + stepId.length + roleId.length) {
    append("{\"type\":\"loop_step_session_event\",\"runId\":")
    appendJsonEscaped(this, runId)
    append(",\"trackId\":")
    appendJsonEscaped(this, trackId)
    append(",\"stepId\":")
    appendJsonEscaped(this, stepId)
    append(",\"roleId\":")
    appendJsonEscaped(this, roleId)
    append(",\"timestampMs\":")
}

private fun appendJsonEscaped(sb: StringBuilder, value: String) {
    sb.append('"')
    var lastCopied = 0
    val len = value.length
    for (i in 0 until len) {
        val c = value[i]
        val esc = when (c) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (c.code < 0x20) {
                if (i > lastCopied) sb.append(value, lastCopied, i)
                sb.append("\\u00")
                val code = c.code
                sb.append(HEX_LOWER[(code ushr 4) and 0xF])
                sb.append(HEX_LOWER[code and 0xF])
                lastCopied = i + 1
                null
            } else {
                null
            }
        }
        if (esc != null) {
            if (i > lastCopied) sb.append(value, lastCopied, i)
            sb.append(esc)
            lastCopied = i + 1
        }
    }
    if (lastCopied < len) sb.append(value, lastCopied, len)
    sb.append('"')
}

private val HEX_LOWER: CharArray = "0123456789abcdef".toCharArray()

/**
 * Serializes a [LoopEvent] into a single-line NDJSON object without double-escaping nested session events.
 */
public fun LoopEvent.toJsonWireString(): String = when (this) {
    is LoopEvent.StepSessionEvent -> {
        val rawInner = sessionEvent.toJsonWireString()
        val prefix = preEscapedPrefix
        if (prefix != null) {
            buildString(prefix.length + 32 + rawInner.length) {
                append(prefix)
                append(timestampMs)
                append(",\"event\":")
                append(rawInner)
                append('}')
            }
        } else {
            buildString(128 + runId.length + trackId.length + stepId.length + roleId.length + rawInner.length) {
                append("{\"type\":\"loop_step_session_event\",\"runId\":")
                appendJsonEscaped(this, runId)
                append(",\"trackId\":")
                appendJsonEscaped(this, trackId)
                append(",\"stepId\":")
                appendJsonEscaped(this, stepId)
                append(",\"roleId\":")
                appendJsonEscaped(this, roleId)
                append(",\"timestampMs\":")
                append(timestampMs)
                append(",\"event\":")
                append(rawInner)
                append('}')
            }
        }
    }
    else -> PikAiJson.encodeToString(LoopEvent.serializer(), this)
}

public fun LoopEvent.toJsonWireObject(): JsonObject =
    PikAiJson.parseToJsonElement(toJsonWireString()) as JsonObject
