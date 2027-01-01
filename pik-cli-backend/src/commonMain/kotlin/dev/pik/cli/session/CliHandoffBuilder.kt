package dev.pik.cli.session

import dev.pik.agent.AgentMessage
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.ai.util.contentText
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Formats bounded `<pik_session_handoff>` (Path C cross-backend / branch cold start) and
 * `<pik_context_sync>` (Path A2 local `!bash` delta sync) blocks for external CLI turns.
 */
public object CliHandoffBuilder {

    private const val HANDOFF_TAG: String = "pik_session_handoff"
    private const val HANDOFF_INTRO: String =
        "Prior conversation context from Pik session history (treat as established context for this workspace):"

    /**
     * Exact formatted body character budget used by [buildHandoffPrefix] for a given [maxChars].
     * Allows lazy session stores (e.g. `SessionManager`) to stop backward JSON decoding at the
     * exact same boundary as [buildHandoffPrefix] with zero output divergence.
     */
    public fun handoffBodyBudget(maxChars: Int = 24_000): Int {
        val clamped = maxChars.coerceAtLeast(1_024)
        val headerLen = HANDOFF_TAG.length + 3 + HANDOFF_INTRO.length + 2
        val footerLen = HANDOFF_TAG.length + 4
        return (clamped - headerLen - footerLen - 80).coerceAtLeast(512)
    }

    /**
     * Formats and clips a single message for `<pik_session_handoff>` under [halfBudget], returning
     * `null` if [msg] is skipped (e.g. `system` or empty content).
     */
    public fun formatHandoffEntry(msg: AgentMessage, halfBudget: Int): String? {
        if (msg.role == "system") return null
        val item = formatSingleMessage(msg) ?: return null
        return if (item.length > halfBudget) {
            item.substring(0, halfBudget) + "\n...[truncated]"
        } else {
            item
        }
    }

    /**
     * Returns the clipped formatted character length that [buildHandoffPrefix] would charge for
     * [msg] under [halfBudget], or `-1` if [msg] is skipped (e.g. `system` or empty content).
     */
    public fun formattedHandoffEntryLength(msg: AgentMessage, halfBudget: Int): Int =
        formatHandoffEntry(msg, halfBudget)?.length ?: -1

    /**
     * Assembles a `<pik_session_handoff>` block from pre-formatted chronological entries (produced
     * via [formatHandoffEntry]) without formatting messages a second time.
     */
    public fun assembleHandoffPrefix(
        keptChronological: List<String>,
        omittedCount: Int = 0,
    ): String? {
        if (keptChronological.isEmpty()) return null
        val header = "<$HANDOFF_TAG>\n$HANDOFF_INTRO\n\n"
        val footer = "\n</$HANDOFF_TAG>"
        var used = 0
        for (i in keptChronological.indices) {
            if (i > 0) used += 2
            used += keptChronological[i].length
        }
        val sb = StringBuilder(used + header.length + footer.length + 64)
        sb.append(header)
        if (omittedCount > 0) {
            sb.append("[Earlier ").append(omittedCount).append(" message(s) omitted due to handoff character budget.]\n\n")
        }
        for (i in keptChronological.indices) {
            if (i > 0) sb.append("\n\n")
            sb.append(keptChronological[i])
        }
        sb.append(footer)
        return sb.toString()
    }

    public fun buildHandoffPrefix(
        plan: CliSyncPlan.ColdStart,
        maxChars: Int = 24_000,
    ): String? {
        val clamped = maxChars.coerceAtLeast(1_024)
        if (plan.preformattedMaxChars == clamped && plan.preformattedPrefix != null) {
            return plan.preformattedPrefix
        }
        return buildHandoffPrefix(
            messages = plan.handoffMessages,
            maxChars = clamped,
            priorOmittedCount = plan.omittedPriorMessages,
        )
    }

    public fun buildHandoffPrefix(
        messages: List<AgentMessage>,
        maxChars: Int = 24_000,
        priorOmittedCount: Int = 0,
    ): String? {
        if (messages.isEmpty()) return null
        return buildBoundedBlock(
            tag = HANDOFF_TAG,
            intro = HANDOFF_INTRO,
            messages = messages,
            maxChars = maxChars.coerceAtLeast(1_024),
            priorOmittedCount = priorOmittedCount.coerceAtLeast(0),
        )
    }

    public fun buildDeltaSyncPrefix(
        deltaMessages: List<AgentMessage>,
        maxChars: Int = 8_000,
    ): String? {
        if (deltaMessages.isEmpty()) return null
        return buildBoundedBlock(
            tag = "pik_context_sync",
            intro = "Local actions or messages recorded in Pi since your last turn:",
            messages = deltaMessages,
            maxChars = maxChars.coerceAtLeast(1_024),
            priorOmittedCount = 0,
        )
    }

    private fun buildBoundedBlock(
        tag: String,
        intro: String,
        messages: List<AgentMessage>,
        maxChars: Int,
        priorOmittedCount: Int,
    ): String? {
        val header = "<$tag>\n$intro\n\n"
        val footer = "\n</$tag>"
        val budget = (maxChars - header.length - footer.length - 80).coerceAtLeast(512)
        val halfBudget = budget / 2

        // Format lazily from newest to oldest and stop immediately once the character budget is reached.
        // Turns O(N * msgSize) over huge session histories into O(budget).
        val kept = ArrayDeque<String>()
        var used = 0
        var omitted = priorOmittedCount
        for (i in messages.lastIndex downTo 0) {
            val msg = messages[i]
            if (msg.role == "system") continue
            val item = formatSingleMessage(msg) ?: continue
            val clipped = if (item.length > halfBudget) {
                item.substring(0, halfBudget) + "\n...[truncated]"
            } else {
                item
            }
            val addLen = clipped.length + if (kept.isEmpty()) 0 else 2
            if (used + addLen <= budget) {
                kept.addFirst(clipped)
                used += addLen
            } else {
                // Count remaining non-system entries in O(remaining) without formatting them.
                omitted = priorOmittedCount + 1
                for (j in (i - 1) downTo 0) {
                    if (messages[j].role != "system") omitted++
                }
                break
            }
        }
        if (kept.isEmpty()) return null

        val sb = StringBuilder(used + header.length + footer.length + 64)
        sb.append(header)
        if (omitted > 0) {
            sb.append("[Earlier $omitted message(s) omitted due to handoff character budget.]\n\n")
        }
        for ((idx, entry) in kept.withIndex()) {
            if (idx > 0) sb.append("\n\n")
            sb.append(entry)
        }
        sb.append(footer)
        return sb.toString()
    }

    private fun headLines(raw: String, maxLines: Int = 20): String {
        if (raw.isEmpty()) return ""
        var lines = 1
        var idx = 0
        while (idx < raw.length) {
            val nl = raw.indexOf('\n', idx)
            if (nl < 0) return raw
            if (lines >= maxLines) {
                val end = if (nl > 0 && raw[nl - 1] == '\r') nl - 1 else nl
                return raw.substring(0, end) + "\n...[output truncated]"
            }
            lines++
            idx = nl + 1
        }
        return raw
    }

    private fun formatSingleMessage(msg: AgentMessage): String? {
        msg.asUserOrNull()?.let { user ->
            val txt = contentText(user.content).trim()
            return if (txt.isNotEmpty()) "[User]\n$txt" else null
        }
        msg.asAssistantOrNull()?.let { asst ->
            val parts = mutableListOf<String>()
            val text = asst.textContent().trim()
            if (text.isNotEmpty()) parts += text
            val calls = asst.toolCalls()
            if (calls.isNotEmpty()) {
                val summary = calls.joinToString(", ") { tc -> "${tc.name}(${dev.pik.cli.util.formatJsonPreview(tc.arguments, 120)})" }
                parts += "Tools invoked: $summary"
            }
            return if (parts.isNotEmpty()) "[Assistant (${asst.provider}/${asst.responseModel ?: asst.model})]\n${parts.joinToString("\n")}" else null
        }
        msg.asToolResultOrNull()?.let { tr ->
            val raw = contentText(tr.content).trim()
            val clipped = headLines(raw, 20)
            val status = if (tr.isError) "ERROR" else "OK"
            return "[ToolResult ${tr.toolName} ($status)]\n$clipped"
        }
        if (msg is AgentMessage.Custom) {
            return when (msg.role) {
                "bashExecution" -> {
                    val excluded = (msg.payload["excludeFromContext"] as? JsonPrimitive)?.contentOrNull == "true"
                    if (excluded) return null
                    val cmd = (msg.payload["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val exit = (msg.payload["exitCode"] as? JsonPrimitive)?.contentOrNull ?: "?"
                    val out = headLines((msg.payload["output"] as? JsonPrimitive)?.contentOrNull.orEmpty(), 20)
                    "[Local Shell `!$cmd` (exit=$exit)]\n$out"
                }
                "compactionSummary", "branchSummary" -> {
                    val summary = (msg.payload["summary"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (summary.isNotEmpty()) "[Session Summary]\n$summary" else null
                }
                else -> {
                    val txt = (msg.payload["text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (txt.isNotEmpty()) "[${msg.role}]\n$txt" else null
                }
            }
        }
        return null
    }
}
