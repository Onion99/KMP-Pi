package dev.pi.coding.loop

/**
 * Assembles bounded, deterministic initial prompts for each loop step while adapting the
 * reporting contract to local models (`loop_handoff` tool), writable external CLIs (handoff file / tag),
 * and read-only external CLIs (`<pi_loop_result>` trailing JSON tag).
 */
public object LoopPromptAssembler {
    private const val MAX_TOTAL_PROMPT_CHARS: Int = 16_000
    private const val MAX_HANDOFF_CHARS: Int = 4_000
    private const val MAX_BLACKBOARD_CHARS: Int = 3_500
    private const val MAX_MAILBOX_CHARS: Int = 3_500
    private const val MAX_GIT_SUMMARY_CHARS: Int = 2_000

    public fun buildStepPrompt(
        plan: LoopPlan,
        step: LoopNode.Step,
        role: RoleSpec,
        trackId: String,
        iteration: Int,
        previousHandoff: HandoffPacket?,
        blackboard: Map<String, BlackboardEntry>,
        peekedMails: List<MailboxMessage>,
        pendingDirectives: List<LoopDirective>,
        gitSummary: String?,
        executesToolsExternally: Boolean,
        isReadOnly: Boolean,
        handoffFilePath: String?,
        wasInterruptedPreviously: Boolean = false,
    ): String {
        val sb = StringBuilder(2048)

        sb.appendLine("<loop_goal>")
        sb.appendLine(plan.goal.ifBlank { plan.description.ifBlank { plan.name } })
        sb.appendLine("</loop_goal>")
        sb.appendLine()

        sb.appendLine("<loop_step track=\"$trackId\" step=\"${step.id}\" role=\"${role.id}\" iteration=\"$iteration\">")
        if (step.promptTemplate.isNotBlank()) {
            sb.appendLine(step.promptTemplate.trim())
        } else {
            sb.appendLine("Continue making concrete progress toward <loop_goal> as role '${role.id}'.")
        }
        if (wasInterruptedPreviously) {
            sb.appendLine("NOTE: The previous attempt for this step was interrupted mid-flight. Inspect workspace state first and continue idempotently.")
        }
        sb.appendLine("</loop_step>")

        if (previousHandoff != null) {
            sb.appendLine()
            sb.appendLine("<previous_handoff from_step=\"${previousHandoff.stepId}\" role=\"${previousHandoff.roleId}\" verdict=\"${previousHandoff.verdict}\">")
            sb.appendLine(previousHandoff.summary.take(MAX_HANDOFF_CHARS))
            if (!previousHandoff.nextFocus.isNullOrBlank()) {
                sb.appendLine("Next focus: ${previousHandoff.nextFocus}")
            }
            if (previousHandoff.verifierPassed == false && !previousHandoff.verifierOutput.isNullOrBlank()) {
                sb.appendLine("Previous verification FAILED:")
                sb.appendLine(previousHandoff.verifierOutput.take(2_000))
            }
            sb.appendLine("</previous_handoff>")
        }

        val relevantSlots = if (step.readSlots.isNotEmpty()) {
            step.readSlots.mapNotNull { blackboard[it] }
        } else {
            blackboard.values.take(8)
        }
        if (relevantSlots.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("<loop_blackboard>")
            var used = 0
            for (entry in relevantSlots) {
                val line = "- ${entry.key} (v${entry.version}, by ${entry.updatedByTrack}/${entry.updatedByRole}): ${entry.value}"
                if (used + line.length > MAX_BLACKBOARD_CHARS) break
                sb.appendLine(line)
                used += line.length + 1
            }
            sb.appendLine("</loop_blackboard>")
        }

        if (peekedMails.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("<mailbox_messages channel=\"${step.consumeMailbox.orEmpty()}\">")
            var used = 0
            for (m in peekedMails) {
                val line = "- [seq=${m.seq} from=${m.fromTrackId}/${m.fromRoleId}] ${m.body}"
                if (used + line.length > MAX_MAILBOX_CHARS) break
                sb.appendLine(line)
                used += line.length + 1
            }
            sb.appendLine("</mailbox_messages>")
        }

        if (pendingDirectives.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("<human_notes>")
            for (d in pendingDirectives) {
                sb.appendLine("- ${d.text}")
            }
            sb.appendLine("</human_notes>")
        }

        if (!gitSummary.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("<workspace_state>")
            sb.appendLine(gitSummary.take(MAX_GIT_SUMMARY_CHARS))
            sb.appendLine("</workspace_state>")
        }

        sb.appendLine()
        sb.appendLine("<loop_contract>")
        if (!executesToolsExternally && !role.noTools) {
            sb.appendLine("When finished with this iteration, call the `loop_handoff` tool with `verdict`, `summary`, and `done`.")
        } else if (executesToolsExternally && !isReadOnly && !handoffFilePath.isNullOrBlank()) {
            sb.appendLine("When finished with this iteration, either write JSON to `$handoffFilePath` or end your final message with:")
            sb.appendLine("""<pi_loop_result>{"verdict":"CONTINUE|DONE|APPROVED|REVISE","summary":"...","done":false}</pi_loop_result>""")
        } else {
            sb.appendLine("When finished with this iteration, end your final message with a single JSON block:")
            sb.appendLine("""<pi_loop_result>{"verdict":"CONTINUE|DONE|APPROVED|REVISE","summary":"...","done":false}</pi_loop_result>""")
        }
        if (!step.publishToMailbox.isNullOrBlank()) {
            sb.appendLine("To message the downstream track on channel '${step.publishToMailbox}', set `mail_channel`/`mail_message` or summarize clearly.")
        }
        sb.appendLine("</loop_contract>")

        val assembled = sb.toString()
        return if (assembled.length > MAX_TOTAL_PROMPT_CHARS) {
            assembled.take(MAX_TOTAL_PROMPT_CHARS - 32) + "\n...(prompt budget trimmed)"
        } else {
            assembled
        }
    }
}
