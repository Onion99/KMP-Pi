package dev.pi.coding.loop

/**
 * Result of assembling a step prompt, pairing the bounded prompt text with the exact
 * [deliveredMailIds] that actually fit inside the prompt budget (so overflow messages
 * remain unacked in the mailbox for subsequent iterations instead of being silently lost).
 */
public data class AssembledStepPrompt(
    val text: String,
    val deliveredMailIds: List<String>,
)

/**
 * Assembles bounded, deterministic initial prompts for each loop step while adapting the
 * reporting contract to local models (`loop_handoff` tool), writable external CLIs (handoff file / tag),
 * and read-only external CLIs (`<pi_loop_result>` trailing JSON tag).
 *
 * Strictly preserves `<loop_step>`, `<human_notes>`, and `<loop_contract>` under [MAX_TOTAL_PROMPT_CHARS]
 * by allocating remaining character budget to lower-priority context blocks instead of blind tail truncation.
 */
public object LoopPromptAssembler {
    public const val MAX_TOTAL_PROMPT_CHARS: Int = 16_000
    private const val MAX_GOAL_CHARS: Int = 6_000
    private const val MAX_STEP_TEMPLATE_CHARS: Int = 4_000
    private const val MAX_HUMAN_NOTES_CHARS: Int = 2_000
    private const val BASE_HANDOFF_FLOOR_CHARS: Int = 4_000
    private const val BASE_BLACKBOARD_CHARS: Int = 3_500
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
        retryContext: String? = null,
    ): String = assembleStepPrompt(
        plan = plan,
        step = step,
        role = role,
        trackId = trackId,
        iteration = iteration,
        previousHandoff = previousHandoff,
        blackboard = blackboard,
        peekedMails = peekedMails,
        pendingDirectives = pendingDirectives,
        gitSummary = gitSummary,
        executesToolsExternally = executesToolsExternally,
        isReadOnly = isReadOnly,
        handoffFilePath = handoffFilePath,
        wasInterruptedPreviously = wasInterruptedPreviously,
        retryContext = retryContext,
    ).text

    public fun assembleStepPrompt(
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
        retryContext: String? = null,
    ): AssembledStepPrompt {
        // 1. Always-preserved reserved blocks: <loop_step>, <human_notes>, <loop_contract>
        val stepSection = buildString(512) {
            appendLine("<loop_step track=\"$trackId\" step=\"${step.id}\" role=\"${role.id}\" iteration=\"$iteration\">")
            if (step.promptTemplate.isNotBlank()) {
                appendLine(trimWithEllipsis(step.promptTemplate.trim(), MAX_STEP_TEMPLATE_CHARS))
            } else {
                appendLine("Continue making concrete progress toward <loop_goal> as role '${role.id}'.")
            }
            if (wasInterruptedPreviously) {
                appendLine("NOTE: The previous attempt for this step was interrupted mid-flight. Inspect workspace state first and continue idempotently.")
            }
            val cleanRetry = retryContext?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanRetry != null) {
                appendLine("Previous attempt recovery note:")
                appendLine(trimWithEllipsis(cleanRetry, 1_000))
            }
            append("</loop_step>")
        }

        val humanNotesSection = if (pendingDirectives.isNotEmpty()) {
            buildString(256) {
                appendLine("<human_notes>")
                var used = 0
                for (d in pendingDirectives) {
                    val line = "- ${d.text}"
                    if (used > 0 && used + line.length > MAX_HUMAN_NOTES_CHARS) {
                        appendLine("- ...(additional notes trimmed)")
                        break
                    }
                    val bounded = if (line.length > MAX_HUMAN_NOTES_CHARS) trimWithEllipsis(line, MAX_HUMAN_NOTES_CHARS) else line
                    appendLine(bounded)
                    used += bounded.length + 1
                }
                append("</human_notes>")
            }
        } else {
            null
        }

        val externalJsonExample =
            """<pi_loop_result>{"verdict":"CONTINUE|DONE|APPROVED|REVISE","summary":"...","done":false,"nextFocus":"...","blackboardWrites":{"key":"value"}}</pi_loop_result>"""
        val contractSection = buildString(512) {
            appendLine("<loop_contract>")
            if (!executesToolsExternally && !role.noTools) {
                appendLine("When finished with this iteration, call the `loop_handoff` tool with `verdict`, `summary`, `done`, and optional `next_focus` / `blackboard_writes`.")
            } else if (executesToolsExternally && !isReadOnly && !handoffFilePath.isNullOrBlank()) {
                appendLine("When finished with this iteration, either write JSON to `$handoffFilePath` or end your final message with:")
                appendLine(externalJsonExample)
                appendLine("Note: External CLI sessions do not expose a `loop_handoff` tool; report using the JSON file or `<pi_loop_result>` tag above (optional fields: `nextFocus`, `blackboardWrites`).")
            } else {
                appendLine("When finished with this iteration, end your final message with a single JSON block:")
                appendLine(externalJsonExample)
                if (executesToolsExternally) {
                    appendLine("Note: External CLI sessions do not expose a `loop_handoff` tool; report using the `<pi_loop_result>` tag above (optional fields: `nextFocus`, `blackboardWrites`).")
                }
            }
            if (!step.writeSlot.isNullOrBlank()) {
                appendLine("This step publishes its summary to blackboard slot '${step.writeSlot}' (or set `blackboardWrites` keys explicitly).")
            }
            if (!step.publishToMailbox.isNullOrBlank()) {
                appendLine("To message the downstream track on channel '${step.publishToMailbox}', set `mail_channel`/`mail_message` or summarize clearly.")
            }
            append("</loop_contract>")
        }

        val reservedCost = stepSection.length +
            (humanNotesSection?.let { it.length + 2 } ?: 0) +
            contractSection.length + 16 // separator margin
        var remaining = (MAX_TOTAL_PROMPT_CHARS - reservedCost).coerceAtLeast(512)

        // 2. <loop_goal> (bounded so an oversized goal can never crowd out context or contract)
        val rawGoal = plan.goal.ifBlank { plan.description.ifBlank { plan.name } }
        val goalCap = minOf(MAX_GOAL_CHARS, (remaining - 64).coerceAtLeast(256))
        val goalSection = buildString(minOf(rawGoal.length, goalCap) + 32) {
            appendLine("<loop_goal>")
            appendLine(trimWithEllipsis(rawGoal, goalCap))
            append("</loop_goal>")
        }
        remaining = (remaining - goalSection.length - 2).coerceAtLeast(0)

        // 3. <mailbox_messages> (priority over stale context; records exact deliveredMailIds to prevent silent loss!)
        val deliveredMailIds = mutableListOf<String>()
        val mailboxSection = if (peekedMails.isNotEmpty() && remaining > 96) {
            val mailBudget = minOf(MAX_MAILBOX_CHARS, (remaining - 80).coerceAtLeast(128))
            val sb = StringBuilder(minOf(mailBudget + 128, 4096))
            sb.appendLine("<mailbox_messages channel=\"${step.consumeMailbox.orEmpty()}\">")
            var used = 0
            for (m in peekedMails) {
                val rawLine = "- [seq=${m.seq} from=${m.fromTrackId}/${m.fromRoleId}] ${m.body}"
                if (deliveredMailIds.isEmpty()) {
                    // Always deliver at least 1 message (truncated if oversized) so a huge message never deadlocks the queue
                    val firstLine = if (rawLine.length > mailBudget) trimWithEllipsis(rawLine, mailBudget) else rawLine
                    sb.appendLine(firstLine)
                    used += firstLine.length + 1
                    deliveredMailIds += m.id
                } else {
                    if (used + rawLine.length + 1 > mailBudget) break
                    sb.appendLine(rawLine)
                    used += rawLine.length + 1
                    deliveredMailIds += m.id
                }
            }
            val deferred = peekedMails.size - deliveredMailIds.size
            if (deferred > 0) {
                sb.appendLine("... ($deferred additional queued message(s) deferred to next step)")
            }
            sb.append("</mailbox_messages>")
            val built = sb.toString()
            remaining = (remaining - built.length - 2).coerceAtLeast(0)
            built
        } else {
            null
        }

        // Estimate tail block needs (<loop_blackboard> and <workspace_state>) so <previous_handoff> can dynamically
        // absorb unused prompt slack instead of truncating at a fixed 4k ceiling while >10k chars sit idle.
        val relevantSlots = if (step.readSlots.isNotEmpty()) {
            step.readSlots.mapNotNull { blackboard[it] }
        } else {
            blackboard.values.take(8)
        }
        val blackboardDesired = if (relevantSlots.isNotEmpty()) {
            val rawBbChars = relevantSlots.sumOf { e ->
                e.key.length + e.updatedByTrack.length + e.updatedByRole.length + e.value.length + 16
            } + 40
            minOf(BASE_BLACKBOARD_CHARS + 40, rawBbChars)
        } else {
            0
        }
        val gitDesired = if (!gitSummary.isNullOrBlank()) {
            minOf(MAX_GIT_SUMMARY_CHARS + 40, gitSummary.length + 40)
        } else {
            0
        }

        // 4. <previous_handoff> (expands into available prompt slack, preserves artifact paths, verifier output & nextFocus)
        val handoffSection = if (previousHandoff != null && remaining > 128) {
            val openTag = "<previous_handoff from_step=\"${previousHandoff.stepId}\" role=\"${previousHandoff.roleId}\" verdict=\"${previousHandoff.verdict}\">"
            val closeTag = "</previous_handoff>"
            val wrapperOverhead = openTag.length + closeTag.length + 4

            val metaLines = buildList {
                previousHandoff.reportFile?.takeIf { it.isNotBlank() }?.let {
                    add("Full report file: $it")
                    add("Note: Read the full report file above for complete line-level evidence, invariants, and verification plans.")
                }
                previousHandoff.sessionFile?.takeIf { it.isNotBlank() }?.let {
                    add("Previous session transcript: $it")
                }
            }
            val metaBlock = if (metaLines.isNotEmpty()) metaLines.joinToString("\n") else null
            val metaCost = metaBlock?.let { it.length + 1 } ?: 0

            val tailReserve = blackboardDesired + gitDesired
            val maxAllowedForHandoff = (remaining - 2).coerceAtLeast(128)
            val slackBudget = (remaining - tailReserve - 2).coerceAtLeast(minOf(BASE_HANDOFF_FLOOR_CHARS, maxAllowedForHandoff))
            val handoffTotalBudget = minOf(slackBudget, maxAllowedForHandoff)
            val bodyBudget = (handoffTotalBudget - wrapperOverhead - metaCost).coerceAtLeast(96)

            val verifierRaw = if (previousHandoff.verifierPassed == false && !previousHandoff.verifierOutput.isNullOrBlank()) {
                previousHandoff.verifierOutput
            } else {
                null
            }
            val verifierText = verifierRaw?.let {
                trimWithEllipsis(it, minOf(2_500, bodyBudget / 3 + 256))
            }
            val verifierCost = verifierText?.let { it.length + "Previous verification FAILED:\n".length + 1 } ?: 0

            val rawSummary = previousHandoff.summary
            val rawFocus = previousHandoff.nextFocus?.trim()?.takeIf { it.isNotEmpty() }
            val focusPrefix = "Next focus: "
            val focusOverhead = if (rawFocus != null) focusPrefix.length + 1 else 0
            val textBudget = (bodyBudget - verifierCost - focusOverhead - 2).coerceAtLeast(64)

            val (summaryText, focusText) = if (rawFocus == null) {
                trimWithEllipsis(rawSummary, textBudget) to null
            } else if (rawSummary.length + rawFocus.length <= textBudget) {
                rawSummary to rawFocus
            } else {
                val focusCap = minOf(rawFocus.length, maxOf(1_200, textBudget / 3)).coerceAtMost((textBudget - 64).coerceAtLeast(64))
                val actualFocus = trimWithEllipsis(rawFocus, focusCap)
                val summaryCap = (textBudget - actualFocus.length).coerceAtLeast(64)
                trimWithEllipsis(rawSummary, summaryCap) to actualFocus
            }

            val built = buildString(minOf(handoffTotalBudget + 64, MAX_TOTAL_PROMPT_CHARS)) {
                appendLine(openTag)
                appendLine(summaryText)
                if (focusText != null) {
                    appendLine("$focusPrefix$focusText")
                }
                if (verifierText != null) {
                    appendLine("Previous verification FAILED:")
                    appendLine(verifierText)
                }
                if (metaBlock != null) {
                    appendLine(metaBlock)
                }
                append(closeTag)
            }
            remaining = (remaining - built.length - 2).coerceAtLeast(0)
            built
        } else {
            null
        }

        // 5. <loop_blackboard> (also expands into remaining slack after reserving space for <workspace_state>)
        val blackboardSection = if (relevantSlots.isNotEmpty() && remaining > 96) {
            val bbMax = (remaining - gitDesired - 48).coerceAtLeast(minOf(BASE_BLACKBOARD_CHARS, (remaining - 48).coerceAtLeast(96)))
            val bbBudget = minOf(bbMax, (remaining - 48).coerceAtLeast(96))
            val sb = StringBuilder(minOf(bbBudget + 96, MAX_TOTAL_PROMPT_CHARS))
            sb.appendLine("<loop_blackboard>")
            var used = 0
            var included = 0
            for (entry in relevantSlots) {
                val line = "- ${entry.key} (v${entry.version}, by ${entry.updatedByTrack}/${entry.updatedByRole}): ${entry.value}"
                if (included == 0 && line.length > bbBudget) {
                    sb.appendLine(trimWithEllipsis(line, bbBudget))
                    included++
                    break
                }
                if (used + line.length + 1 > bbBudget) break
                sb.appendLine(line)
                used += line.length + 1
                included++
            }
            if (included > 0) {
                sb.append("</loop_blackboard>")
                val built = sb.toString()
                remaining = (remaining - built.length - 2).coerceAtLeast(0)
                built
            } else {
                null
            }
        } else {
            null
        }

        // 6. <workspace_state>
        val gitSection = if (!gitSummary.isNullOrBlank() && remaining > 96) {
            val gitBudget = minOf(MAX_GIT_SUMMARY_CHARS, (remaining - 48).coerceAtLeast(64))
            val built = buildString(minOf(gitBudget + 64, 2048)) {
                appendLine("<workspace_state>")
                appendLine(trimWithEllipsis(gitSummary, gitBudget))
                append("</workspace_state>")
            }
            remaining = (remaining - built.length - 2).coerceAtLeast(0)
            built
        } else {
            null
        }

        val sections = buildList {
            add(goalSection)
            add(stepSection)
            handoffSection?.let { add(it) }
            blackboardSection?.let { add(it) }
            mailboxSection?.let { add(it) }
            humanNotesSection?.let { add(it) }
            gitSection?.let { add(it) }
            add(contractSection)
        }
        val assembled = sections.joinToString("\n\n") + "\n"
        return AssembledStepPrompt(
            text = assembled,
            deliveredMailIds = deliveredMailIds,
        )
    }

    private fun trimWithEllipsis(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 16) return text.take(maxChars.coerceAtLeast(0))
        return text.take(maxChars - 14) + "...(trimmed)"
    }
}
