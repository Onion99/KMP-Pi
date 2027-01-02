package dev.pik.coding.loop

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
 * and read-only external CLIs (`<pik_loop_result>` trailing JSON tag).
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
    private const val MAX_BLACKBOARD_CHARS: Int = 8_500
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
        upstreamHandoffs: List<HandoffPacket> = emptyList(),
        previousReportPreview: String? = null,
        preferInlineContract: Boolean = false,
        upstreamReportPreviews: Map<String, String> = emptyMap(),
        isReusedSession: Boolean = false,
        previousHandoffFromSameSession: Boolean = false,
        seenBlackboardVersions: Map<String, Long> = emptyMap(),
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
        upstreamHandoffs = upstreamHandoffs,
        previousReportPreview = previousReportPreview,
        preferInlineContract = preferInlineContract,
        upstreamReportPreviews = upstreamReportPreviews,
        isReusedSession = isReusedSession,
        previousHandoffFromSameSession = previousHandoffFromSameSession,
        seenBlackboardVersions = seenBlackboardVersions,
    ).text

    /**
     * Selects blackboard entries to inline for [step]:
     * - When [LoopNode.Step.readSlots] is declared, returns those exact keys in declared order.
     * - Otherwise sorts by recency (`updatedAtMs` desc, `version` desc) so newly written slots
     *   are prioritized over stale initial keys, returning `(inlinedCandidates, omittedByCap)`.
     */
    public fun selectRelevantBlackboardEntries(
        step: LoopNode.Step,
        blackboard: Map<String, BlackboardEntry>,
        maxDefaultSlots: Int = 8,
    ): Pair<List<BlackboardEntry>, List<BlackboardEntry>> {
        if (blackboard.isEmpty()) return emptyList<BlackboardEntry>() to emptyList()
        if (step.readSlots.isNotEmpty()) {
            return step.readSlots.mapNotNull { blackboard[it] } to emptyList()
        }
        val sorted = blackboard.values.sortedWith(
            compareByDescending<BlackboardEntry> { it.updatedAtMs }
                .thenByDescending { it.version },
        )
        return if (sorted.size <= maxDefaultSlots) {
            sorted to emptyList()
        } else {
            sorted.take(maxDefaultSlots) to sorted.drop(maxDefaultSlots)
        }
    }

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
        upstreamHandoffs: List<HandoffPacket> = emptyList(),
        previousReportPreview: String? = null,
        preferInlineContract: Boolean = false,
        upstreamReportPreviews: Map<String, String> = emptyMap(),
        isReusedSession: Boolean = false,
        previousHandoffFromSameSession: Boolean = false,
        seenBlackboardVersions: Map<String, Long> = emptyMap(),
    ): AssembledStepPrompt {
        // 1. Always-preserved reserved blocks: <loop_step>, <human_notes>, <loop_contract>
        val stepSection = buildString(512) {
            appendLine("<loop_step track=\"$trackId\" step=\"${step.id}\" role=\"${role.id}\" iteration=\"$iteration\">")
            if (step.promptTemplate.isNotBlank()) {
                appendLine(trimWithEllipsis(step.promptTemplate.trim(), MAX_STEP_TEMPLATE_CHARS))
            } else if (!role.systemPrompt.isNullOrBlank()) {
                appendLine("Execute this step following your role instructions for '${role.id}' to make concrete progress toward <loop_goal>.")
            } else if (role.description.isNotBlank()) {
                appendLine("As role '${role.id}' (${trimWithEllipsis(role.description.trim(), 240)}), make concrete progress toward <loop_goal>.")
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
            """<pik_loop_result>{"verdict":"CONTINUE|DONE|APPROVED|REVISE","summary":"...","done":false,"nextFocus":"...","blackboardWrites":{"key":"value"}}</pik_loop_result>"""
        val contractSection = buildString(512) {
            appendLine("<loop_contract>")
            if (!executesToolsExternally && !role.noTools) {
                appendLine("When finished with this iteration, call the `loop_handoff` tool with `verdict`, `summary`, `done`, and optional `next_focus` / `blackboard_writes`.")
            } else if (executesToolsExternally && !isReadOnly && !handoffFilePath.isNullOrBlank()) {
                if (preferInlineContract) {
                    appendLine("When finished with this iteration, end your final message with a single JSON block (preferred; avoids external sandbox write restrictions):")
                    appendLine(externalJsonExample)
                    appendLine("Alternatively, if your environment allows writing outside the workspace, you may write the same JSON to `$handoffFilePath`.")
                    appendLine("Note: External CLI sessions do not expose a `loop_handoff` tool; report using the `<pik_loop_result>` tag above (optional fields: `nextFocus`, `blackboardWrites`, `mailChannel`, `mailMessage`).")
                } else {
                    appendLine("When finished with this iteration, either write JSON to `$handoffFilePath` or end your final message with:")
                    appendLine(externalJsonExample)
                    appendLine("Note: External CLI sessions do not expose a `loop_handoff` tool; report using the JSON file or `<pik_loop_result>` tag above (optional fields: `nextFocus`, `blackboardWrites`, `mailChannel`, `mailMessage`).")
                }
            } else {
                appendLine("When finished with this iteration, end your final message with a single JSON block:")
                appendLine(externalJsonExample)
                if (executesToolsExternally) {
                    appendLine("Note: External CLI sessions do not expose a `loop_handoff` tool; report using the `<pik_loop_result>` tag above (optional fields: `nextFocus`, `blackboardWrites`, `mailChannel`, `mailMessage`).")
                }
            }
            if (!step.writeSlot.isNullOrBlank()) {
                appendLine("This step publishes its summary to blackboard slot '${step.writeSlot}' (or set `blackboardWrites` keys explicitly).")
            }
            if (!step.publishToMailbox.isNullOrBlank()) {
                val mailFields = if (!executesToolsExternally && !role.noTools) {
                    "`mail_channel`/`mail_message`"
                } else {
                    "`mailChannel`/`mailMessage`"
                }
                appendLine("To message the downstream track on channel '${step.publishToMailbox}', set $mailFields or summarize clearly.")
            }
            append("</loop_contract>")
        }

        val reservedCost = stepSection.length +
            (humanNotesSection?.let { it.length + 2 } ?: 0) +
            contractSection.length + 16 // separator margin
        var remaining = (MAX_TOTAL_PROMPT_CHARS - reservedCost).coerceAtLeast(512)

        // 2. <loop_goal> (bounded; elides redundant multi-KB goal echo on reused sessions where turn 1 already saw it)
        val rawGoal = plan.goal.ifBlank { plan.description.ifBlank { plan.name } }
        val goalSection = if (isReusedSession) {
            "<loop_goal>(unchanged from earlier turn in this session)</loop_goal>"
        } else {
            val goalCap = minOf(MAX_GOAL_CHARS, (remaining - 64).coerceAtLeast(256))
            buildString(minOf(rawGoal.length, goalCap) + 32) {
                appendLine("<loop_goal>")
                appendLine(trimWithEllipsis(rawGoal, goalCap))
                append("</loop_goal>")
            }
        }
        remaining = (remaining - goalSection.length - 2).coerceAtLeast(0)

        // 3. <mailbox_messages> (priority over stale context; includes git commit/file anchors for concurrent auditors)
        val deliveredMailIds = mutableListOf<String>()
        val mailboxSection = if (peekedMails.isNotEmpty() && remaining > 96) {
            val mailBudget = minOf(MAX_MAILBOX_CHARS, (remaining - 80).coerceAtLeast(128))
            val sb = StringBuilder(minOf(mailBudget + 128, 4096))
            sb.appendLine("<mailbox_messages channel=\"${step.consumeMailbox.orEmpty()}\">")
            var used = 0
            for (m in peekedMails) {
                val metaSuffix = buildString {
                    m.verdict?.takeIf { it.isNotBlank() }?.let { append(" verdict=").append(it) }
                    val baseHead = m.gitBaseHead?.trim()?.takeIf { it.isNotEmpty() }
                    val postHead = m.gitHead?.trim()?.takeIf { it.isNotEmpty() }
                    if (baseHead != null && postHead != null && baseHead != postHead) {
                        append(" commits=").append(baseHead.take(10)).append("..").append(postHead.take(10))
                    } else if (postHead != null) {
                        append(" head=").append(postHead.take(10))
                    }
                    if (m.changedFiles.isNotEmpty()) {
                        val shown = m.changedFiles.take(8).joinToString(",")
                        val more = if (m.changedFiles.size > 8) ",+${m.changedFiles.size - 8}" else ""
                        append(" files=").append(shown).append(more)
                    }
                    m.reportFile?.takeIf { it.isNotBlank() }?.let { append(" report=").append(it) }
                }
                val rawLine = "- [seq=${m.seq} from=${m.fromTrackId}/${m.fromRoleId}$metaSuffix] ${m.body}"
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

        // Estimate tail block needs (<loop_blackboard> and <workspace_state>) with deduplicated report
        // pointers so high-signal structured blackboard slots take priority over low-density raw prose
        // (`Report excerpt:`) while still preserving full summary/focus/verifier in <previous_handoff>.
        val effectiveUpstream: List<HandoffPacket> = when {
            upstreamHandoffs.isNotEmpty() -> upstreamHandoffs
            previousHandoff != null -> listOf(previousHandoff)
            else -> emptyList()
        }
        val primaryHandoffReportFile: String? = if (effectiveUpstream.size == 1) {
            effectiveUpstream[0].reportFile?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val (allRelevantSlots, omittedByCapSlots) = selectRelevantBlackboardEntries(step, blackboard)
        val (relevantSlots, unchangedSessionSlots) = if (isReusedSession && seenBlackboardVersions.isNotEmpty()) {
            allRelevantSlots.partition { entry ->
                val seenVer = seenBlackboardVersions[entry.key]
                seenVer == null || entry.version > seenVer
            }
        } else {
            allRelevantSlots to emptyList()
        }
        val bbReportDedupe = buildBlackboardReportDedupe(
            relevantSlots = relevantSlots,
            omittedByCapSlots = omittedByCapSlots,
            primaryHandoffReportFile = primaryHandoffReportFile,
        )
        val gitDesired = if (!gitSummary.isNullOrBlank()) {
            minOf(MAX_GIT_SUMMARY_CHARS + 40, gitSummary.length + 40)
        } else {
            0
        }

        // First compute exact core handoff size (summary + focus + verifier + pointers, EXCLUDING raw
        // report excerpt), then size <loop_blackboard> up to MAX_BLACKBOARD_CHARS so structured keys
        // fit untruncated before any remaining prompt slack is allocated to Report excerpt.
        val compactSelfHandoff = isReusedSession && previousHandoffFromSameSession && effectiveUpstream.size == 1
        val coreHandoffDesired = if (effectiveUpstream.size == 1) {
            estimateCoreSingleHandoffChars(effectiveUpstream[0], compactSelfSummary = compactSelfHandoff)
        } else if (effectiveUpstream.size > 1) {
            effectiveUpstream.sumOf { estimateCoreSingleHandoffChars(it, compactSelfSummary = false) } + 64
        } else {
            0
        }
        val hasAnyBlackboard = relevantSlots.isNotEmpty() || unchangedSessionSlots.isNotEmpty() || omittedByCapSlots.isNotEmpty()
        val rawBbFullChars = if (hasAnyBlackboard) {
            estimateBlackboardFullChars(relevantSlots, omittedByCapSlots, bbReportDedupe) +
                (if (unchangedSessionSlots.isNotEmpty()) 160 else 0)
        } else {
            0
        }
        val blackboardDesired = if (rawBbFullChars > 0) {
            val maxBbAllowance = if (effectiveUpstream.isNotEmpty()) {
                val coreHandoffReserve = minOf(coreHandoffDesired, maxOf(BASE_HANDOFF_FLOOR_CHARS, remaining / 2))
                val availableAfterCore = (remaining - coreHandoffReserve - gitDesired - 48)
                    .coerceAtLeast(minOf(BASE_BLACKBOARD_CHARS, (remaining - 48).coerceAtLeast(96)))
                minOf(MAX_BLACKBOARD_CHARS, availableAfterCore)
            } else {
                minOf(MAX_BLACKBOARD_CHARS, (remaining - gitDesired - 48).coerceAtLeast(96))
            }
            minOf(rawBbFullChars, maxBbAllowance)
        } else {
            0
        }

        // 4. <previous_handoff> or <parallel_handoffs>
        val handoffSection = if (effectiveUpstream.isNotEmpty() && remaining > 128) {
            val tailReserve = blackboardDesired + gitDesired + if (blackboardDesired > 0) 64 else 0
            val maxAllowedForHandoff = (remaining - 2).coerceAtLeast(128)
            val handoffFloor = minOf(
                maxOf(
                    if (compactSelfHandoff) 600 else BASE_HANDOFF_FLOOR_CHARS,
                    minOf(coreHandoffDesired, maxAllowedForHandoff),
                ),
                maxAllowedForHandoff,
            )
            val slackBudget = (remaining - tailReserve - 2).coerceAtLeast(handoffFloor)
            val handoffTotalBudget = minOf(slackBudget, maxAllowedForHandoff)

            val built = if (effectiveUpstream.size == 1) {
                formatSingleHandoffSection(
                    handoff = effectiveUpstream[0],
                    totalBudget = handoffTotalBudget,
                    reportPreview = if (compactSelfHandoff) null else previousReportPreview,
                    compactSelfSummary = compactSelfHandoff,
                    strictBudget = true,
                )
            } else {
                formatParallelHandoffsSection(
                    handoffs = effectiveUpstream,
                    totalBudget = handoffTotalBudget,
                    reportPreviews = upstreamReportPreviews,
                )
            }
            remaining = (remaining - built.length - 2).coerceAtLeast(0)
            built
        } else {
            null
        }

        // 5. <loop_blackboard> (fair budget allocation across slots + deduplicated report refs + bounded omitted manifest)
        val blackboardSection = if (hasAnyBlackboard && remaining > 96) {
            val bbMax = (remaining - gitDesired - 48).coerceAtLeast(minOf(BASE_BLACKBOARD_CHARS, (remaining - 48).coerceAtLeast(96)))
            val bbBudget = minOf(MAX_BLACKBOARD_CHARS, bbMax, (remaining - 48).coerceAtLeast(96))
            val sb = StringBuilder(minOf(bbBudget + 96, MAX_TOTAL_PROMPT_CHARS))
            sb.appendLine("<loop_blackboard>")
            val wrapperOverhead = "<loop_blackboard>\n</loop_blackboard>".length + 2
            val innerBudget = (bbBudget - wrapperOverhead).coerceAtLeast(96)
            var used = 0
            var included = 0
            val deferredByBudget = mutableListOf<BlackboardEntry>()

            // Reserve space for deduplicated report legend, unchanged-session summary, and omitted-keys manifest.
            val legendLines = bbReportDedupe.footerLines
            val legendReserve = if (legendLines.isNotEmpty()) {
                legendLines.sumOf { it.length + 1 }
            } else {
                0
            }
            val unchangedReserve = if (unchangedSessionSlots.isNotEmpty()) 140 else 0
            val manifestReserve = if (omittedByCapSlots.isNotEmpty()) 160 else 0
            val effectiveBudget = (innerBudget - legendReserve - unchangedReserve - manifestReserve).coerceAtLeast(96)

            // Precompute full line sizes so small/medium blackboards never trigger unnecessary trimming.
            val fullLines = relevantSlots.map { entry ->
                val reportTag = bbReportDedupe.inlineTagFor(entry.reportFile)
                val prefix = "- ${entry.key} (v${entry.version}, by ${entry.updatedByTrack}/${entry.updatedByRole}): "
                Triple(entry, prefix, reportTag)
            }
            var remainingFullChars = fullLines.sumOf { (e, p, r) -> p.length + e.value.length + r.length + 1 }

            for (idx in fullLines.indices) {
                val (entry, prefix, reportTag) = fullLines[idx]
                val fullLen = prefix.length + entry.value.length + reportTag.length + 1
                val remBudget = effectiveBudget - used
                val remCount = fullLines.size - idx

                if (remainingFullChars <= remBudget) {
                    sb.append(prefix).append(entry.value).append(reportTag).append('\n')
                    used += fullLen
                    remainingFullChars -= fullLen
                    included++
                    continue
                }

                val fairShare = (remBudget / remCount).coerceAtLeast(160)
                val targetMax = if (fullLen <= fairShare) fullLen else minOf(remBudget, fairShare)
                val valueBudget = targetMax - prefix.length - reportTag.length - 1
                if (valueBudget >= 24) {
                    val clippedVal = trimWithEllipsis(entry.value, valueBudget)
                    val line = "$prefix$clippedVal$reportTag"
                    sb.appendLine(line)
                    used += line.length + 1
                    remainingFullChars -= fullLen
                    included++
                } else if (included == 0 && remBudget > prefix.length + 16) {
                    val clippedLine = trimWithEllipsis("$prefix${entry.value}$reportTag", remBudget)
                    sb.appendLine(clippedLine)
                    used += clippedLine.length + 1
                    remainingFullChars -= fullLen
                    included++
                } else {
                    deferredByBudget += entry
                    remainingFullChars -= fullLen
                }
            }

            if (unchangedSessionSlots.isNotEmpty()) {
                val summaryBody = unchangedSessionSlots.joinToString(", ") { "${it.key}(v${it.version})" }
                val availForUnchanged = (innerBudget - used - legendReserve - manifestReserve - 1).coerceAtLeast(0)
                if (availForUnchanged >= 32) {
                    val line = trimWithEllipsis("- (unchanged in this session: $summaryBody)", availForUnchanged)
                    sb.appendLine(line)
                    used += line.length + 1
                    included++
                }
            }

            val allOmitted = deferredByBudget + omittedByCapSlots
            if (allOmitted.isNotEmpty()) {
                val manifestBody = allOmitted.joinToString(", ") { e ->
                    val rep = bbReportDedupe.manifestTagFor(e.reportFile)
                    "${e.key} (v${e.version}, ${e.value.length}ch$rep)"
                }
                val availForManifest = (innerBudget - used - legendReserve - 1).coerceAtLeast(0)
                if (availForManifest >= 48) {
                    val manifestLine = trimWithEllipsis("- ...(additional blackboard keys omitted: $manifestBody)", availForManifest)
                    sb.appendLine(manifestLine)
                    used += manifestLine.length + 1
                    included++
                }
            }
            if (included > 0) {
                for (legend in legendLines) {
                    val availForLegend = (innerBudget - used - 1).coerceAtLeast(0)
                    if (availForLegend >= legend.length) {
                        sb.appendLine(legend)
                        used += legend.length + 1
                    } else if (availForLegend >= 32) {
                        val clippedLegend = trimWithEllipsis(legend, availForLegend)
                        sb.appendLine(clippedLegend)
                        used += clippedLegend.length + 1
                    }
                }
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

    private fun formatSingleHandoffSection(
        handoff: HandoffPacket,
        totalBudget: Int,
        reportPreview: String?,
        openTagOverride: String? = null,
        closeTagOverride: String? = null,
        compactSelfSummary: Boolean = false,
        strictBudget: Boolean = false,
    ): String {
        val openTag = openTagOverride
            ?: "<previous_handoff from_step=\"${handoff.stepId}\" role=\"${handoff.roleId}\" verdict=\"${handoff.verdict}\">"
        val closeTag = closeTagOverride ?: "</previous_handoff>"
        val wrapperOverhead = openTag.length + closeTag.length + 4

        val metaLines = mutableListOf<String>()
        handoff.worktreeBranch?.takeIf { it.isNotBlank() }?.let {
            metaLines += "Worktree branch: $it"
        }
        val reportFile = handoff.reportFile?.takeIf { it.isNotBlank() }
        val reportNote = "Note: Read the full report file above for complete line-level evidence, invariants, and verification plans."
        if (reportFile != null) {
            metaLines += "Full report file: $reportFile"
            metaLines += reportNote
        }
        val transcriptFile = handoff.sessionFile?.takeIf { it.isNotBlank() }
        if (transcriptFile != null && !compactSelfSummary) {
            metaLines += "Previous session transcript: $transcriptFile"
        }

        // Under strictBudget (e.g. many parallel branches), shed verbose optional metadata lines first
        // so the block never overflows totalBudget and never breaches MAX_TOTAL_PROMPT_CHARS.
        fun currentMetaCost(): Int = if (metaLines.isEmpty()) 0 else metaLines.sumOf { it.length + 1 }
        if (strictBudget && wrapperOverhead + currentMetaCost() + 64 > totalBudget) {
            metaLines.remove(reportNote)
        }
        if (strictBudget && wrapperOverhead + currentMetaCost() + 64 > totalBudget && transcriptFile != null) {
            metaLines.remove("Previous session transcript: $transcriptFile")
        }
        if (strictBudget && wrapperOverhead + currentMetaCost() + 48 > totalBudget && reportFile != null) {
            val reportIdx = metaLines.indexOf("Full report file: $reportFile")
            if (reportIdx >= 0) {
                val maxReportLine = (totalBudget - wrapperOverhead - 48).coerceAtLeast(0)
                if (maxReportLine >= 32) {
                    metaLines[reportIdx] = trimWithEllipsis("Full report file: $reportFile", maxReportLine)
                } else {
                    metaLines.removeAt(reportIdx)
                }
            }
        }

        val metaBlock = if (metaLines.isNotEmpty()) metaLines.joinToString("\n") else null
        val metaCost = metaBlock?.let { it.length + 1 } ?: 0
        val rawBodyBudget = totalBudget - wrapperOverhead - metaCost
        val bodyBudget = if (strictBudget) rawBodyBudget.coerceAtLeast(24) else rawBodyBudget.coerceAtLeast(96)

        val verifierBlock = when (handoff.verifierPassed) {
            false -> handoff.verifierOutput?.takeIf { it.isNotBlank() }?.let { out ->
                val cap = minOf(2_500, if (strictBudget) (bodyBudget / 3).coerceAtLeast(32) else bodyBudget / 3 + 256)
                "Previous verification FAILED:\n" + trimWithEllipsis(out, cap)
            }
            true -> {
                val out = handoff.verifierOutput?.trim()?.takeIf { it.isNotEmpty() }
                if (out != null && (!strictBudget || bodyBudget >= 120)) {
                    val cap = minOf(600, if (strictBudget) (bodyBudget / 5).coerceAtLeast(32) else bodyBudget / 5 + 128)
                    "Previous verification PASSED:\n" + trimWithEllipsis(out, cap)
                } else {
                    "Previous verification PASSED."
                }
            }
            null -> null
        }
        val verifierCost = verifierBlock?.let { it.length + 1 } ?: 0

        val rawSummary = if (compactSelfSummary) {
            val concise = trimWithEllipsis(handoff.summary.replace('\n', ' ').trim(), 240)
            "(same session; previous turn summary: $concise)"
        } else {
            handoff.summary
        }
        val rawFocus = handoff.nextFocus?.trim()?.takeIf { it.isNotEmpty() }
        val focusPrefix = "Next focus: "
        val focusOverhead = if (rawFocus != null) focusPrefix.length + 1 else 0
        val minTextFloor = if (strictBudget) 16 else 64
        val textBudget = (bodyBudget - verifierCost - focusOverhead - 2).coerceAtLeast(minTextFloor)

        val (summaryText, focusText) = if (rawFocus == null) {
            trimWithEllipsis(rawSummary, textBudget) to null
        } else if (rawSummary.length + rawFocus.length <= textBudget) {
            rawSummary to rawFocus
        } else {
            val focusCap = minOf(rawFocus.length, maxOf(if (strictBudget) 64 else 1_200, textBudget / 3))
                .coerceAtMost((textBudget - minTextFloor).coerceAtLeast(minTextFloor))
            val actualFocus = trimWithEllipsis(rawFocus, focusCap)
            val summaryCap = (textBudget - actualFocus.length).coerceAtLeast(minTextFloor)
            trimWithEllipsis(rawSummary, summaryCap) to actualFocus
        }

        // If unused slack remains AFTER fitting full summary/focus/verifier/meta, inline a bounded
        // report excerpt so sandboxed CLIs that cannot open files outside cwd still get rich findings.
        val cleanPreview = if (compactSelfSummary) {
            null
        } else {
            reportPreview?.trim()?.takeIf { it.isNotEmpty() && it != handoff.summary && it !in handoff.summary }
        }
        val usedTextChars = summaryText.length + 1 +
            (focusText?.let { focusPrefix.length + it.length + 1 } ?: 0) +
            verifierCost
        val previewHeader = "Report excerpt:\n"
        val spareForPreview = bodyBudget - usedTextChars - previewHeader.length - 4
        val inlinedPreview = if (cleanPreview != null && spareForPreview >= 256) {
            formatReportExcerpt(cleanPreview, spareForPreview)
        } else {
            null
        }

        val built = buildString(minOf(totalBudget + 64, MAX_TOTAL_PROMPT_CHARS)) {
            appendLine(openTag)
            appendLine(summaryText)
            if (focusText != null) {
                appendLine("$focusPrefix$focusText")
            }
            if (inlinedPreview != null) {
                append(previewHeader)
                appendLine(inlinedPreview)
            }
            if (verifierBlock != null) {
                appendLine(verifierBlock)
            }
            if (metaBlock != null) {
                appendLine(metaBlock)
            }
            append(closeTag)
        }
        if (strictBudget && built.length > totalBudget) {
            val innerMax = (totalBudget - openTag.length - closeTag.length - 2).coerceAtLeast(16)
            return "$openTag\n${trimWithEllipsis(summaryText, innerMax)}\n$closeTag"
        }
        return built
    }

    private data class BlackboardReportDedupe(
        val primaryHandoffReportFile: String?,
        val sharedAliases: Map<String, String>,
        val singleUsePaths: Set<String>,
        val footerLines: List<String>,
    ) {
        fun inlineTagFor(reportFile: String?): String {
            val clean = reportFile?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
            if (clean == primaryHandoffReportFile) return ""
            sharedAliases[clean]?.let { alias -> return " [$alias]" }
            return if (clean in singleUsePaths) " [report: $clean]" else ""
        }

        fun manifestTagFor(reportFile: String?): String {
            val clean = reportFile?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
            if (clean == primaryHandoffReportFile) return ""
            sharedAliases[clean]?.let { alias -> return ", $alias" }
            return if (clean in singleUsePaths) ", report=$clean" else ""
        }
    }

    private fun buildBlackboardReportDedupe(
        relevantSlots: List<BlackboardEntry>,
        omittedByCapSlots: List<BlackboardEntry>,
        primaryHandoffReportFile: String?,
    ): BlackboardReportDedupe {
        val counts = LinkedHashMap<String, Int>()
        var primaryMatches = 0
        for (e in relevantSlots) {
            val clean = e.reportFile?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (clean == primaryHandoffReportFile) {
                primaryMatches++
            } else {
                counts[clean] = (counts[clean] ?: 0) + 1
            }
        }
        for (e in omittedByCapSlots) {
            val clean = e.reportFile?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (clean == primaryHandoffReportFile) {
                primaryMatches++
            } else {
                counts[clean] = (counts[clean] ?: 0) + 1
            }
        }

        val sharedAliases = LinkedHashMap<String, String>()
        val singleUsePaths = LinkedHashSet<String>()
        val footerLines = mutableListOf<String>()
        var nextAlias = 1
        for ((path, count) in counts) {
            if (count >= 2) {
                val alias = "report#${nextAlias++}"
                sharedAliases[path] = alias
                footerLines += "- [$alias] = $path"
            } else {
                singleUsePaths += path
            }
        }
        if (primaryMatches > 0 && primaryHandoffReportFile != null) {
            footerLines += "(entries without [report...] originate from Full report file in <previous_handoff>)"
        }
        return BlackboardReportDedupe(
            primaryHandoffReportFile = primaryHandoffReportFile,
            sharedAliases = sharedAliases,
            singleUsePaths = singleUsePaths,
            footerLines = footerLines,
        )
    }

    private fun estimateCoreSingleHandoffChars(
        handoff: HandoffPacket,
        compactSelfSummary: Boolean = false,
    ): Int {
        val openLen = "<previous_handoff from_step=\"${handoff.stepId}\" role=\"${handoff.roleId}\" verdict=\"${handoff.verdict}\">".length
        val closeLen = "</previous_handoff>".length
        val summaryLen = if (compactSelfSummary) minOf(handoff.summary.length, 240) + 44 else handoff.summary.length + 1
        val focusLen = handoff.nextFocus?.trim()?.takeIf { it.isNotEmpty() }?.let { "Next focus: ".length + it.length + 1 } ?: 0
        val verifierLen = when (handoff.verifierPassed) {
            false -> handoff.verifierOutput?.takeIf { it.isNotBlank() }?.let { minOf(2_500, it.length) + 32 } ?: 0
            true -> handoff.verifierOutput?.trim()?.takeIf { it.isNotEmpty() }?.let { minOf(600, it.length) + 32 } ?: 32
            null -> 0
        }
        val metaLen = (handoff.worktreeBranch?.takeIf { it.isNotBlank() }?.let { it.length + 24 } ?: 0) +
            (handoff.reportFile?.takeIf { it.isNotBlank() }?.let { it.length + 120 } ?: 0) +
            (if (!compactSelfSummary) handoff.sessionFile?.takeIf { it.isNotBlank() }?.let { it.length + 36 } ?: 0 else 0)
        return openLen + closeLen + summaryLen + focusLen + verifierLen + metaLen + 16
    }

    private fun estimateBlackboardFullChars(
        relevantSlots: List<BlackboardEntry>,
        omittedByCapSlots: List<BlackboardEntry>,
        dedupe: BlackboardReportDedupe,
    ): Int {
        var total = "<loop_blackboard>\n</loop_blackboard>".length + 8
        for (e in relevantSlots) {
            val tag = dedupe.inlineTagFor(e.reportFile)
            total += "- ${e.key} (v${e.version}, by ${e.updatedByTrack}/${e.updatedByRole}): ".length +
                e.value.length + tag.length + 1
        }
        if (omittedByCapSlots.isNotEmpty()) {
            total += 160
        }
        for (line in dedupe.footerLines) {
            total += line.length + 1
        }
        return total + 16
    }

    /**
     * Formats an inline report excerpt within [maxChars]:
     * - Returns [preview] verbatim when it fits.
     * - When truncated, preserves a compact Markdown headings outline (so downstream sessions still see
     *   every major section/axis) plus both the head and tail (closing conclusions/recommendations)
     *   instead of blind head-only truncation.
     */
    internal fun formatReportExcerpt(preview: String, maxChars: Int): String {
        if (preview.length <= maxChars) return preview
        if (maxChars < 420) return trimWithEllipsis(preview, maxChars)

        val outlineLine = extractMarkdownOutlineLine(preview, maxOutlineChars = minOf(700, maxChars / 4))
        val outlinePrefix = if (outlineLine != null) "$outlineLine\n\n" else ""
        val bodyBudget = maxChars - outlinePrefix.length
        if (bodyBudget < 320) {
            return trimWithEllipsis(preview, maxChars)
        }

        // Split remaining budget ~62% head / ~38% tail so both opening findings and closing conclusions survive.
        val approxOmitMarkerLen = 64
        val headTarget = ((bodyBudget - approxOmitMarkerLen) * 62) / 100
        val tailTarget = (bodyBudget - approxOmitMarkerLen - headTarget).coerceAtLeast(120)
        val headSlice = sliceHeadOnLineBoundary(preview, headTarget)
        val tailSlice = sliceTailOnLineBoundary(preview, tailTarget, minStart = headSlice.length)
        val omittedChars = (preview.length - headSlice.length - tailSlice.length).coerceAtLeast(1)
        val marker = "\n...(omitted $omittedChars chars; see Full report file)...\n"
        val combined = "$outlinePrefix$headSlice$marker$tailSlice"
        return if (combined.length <= maxChars) {
            combined
        } else {
            val overflow = combined.length - maxChars
            val trimmedHead = headSlice.dropLast(overflow.coerceAtMost((headSlice.length - 64).coerceAtLeast(0))).trimEnd()
            val recomputedOmitted = (preview.length - trimmedHead.length - tailSlice.length).coerceAtLeast(1)
            val finalMarker = "\n...(omitted $recomputedOmitted chars; see Full report file)...\n"
            val adjusted = "$outlinePrefix$trimmedHead$finalMarker$tailSlice"
            if (adjusted.length <= maxChars) adjusted else trimWithEllipsis(adjusted, maxChars)
        }
    }

    private fun extractMarkdownOutlineLine(text: String, maxOutlineChars: Int): String? {
        val headings = mutableListOf<String>()
        var inFence = false
        var i = 0
        val len = text.length
        while (i < len) {
            val nl = text.indexOf('\n', i)
            val end = if (nl < 0) len else nl
            val line = text.substring(i, end).trim()
            if (line.startsWith("```")) {
                inFence = !inFence
            } else if (!inFence && line.startsWith("#")) {
                var hashes = 0
                while (hashes < line.length && hashes < 3 && line[hashes] == '#') hashes++
                if (hashes in 1..3 && hashes < line.length && line[hashes] == ' ') {
                    val title = line.substring(hashes + 1).trim().replace(Regex("\\s+"), " ")
                    if (title.isNotEmpty()) {
                        headings += title
                    }
                }
            }
            if (nl < 0) break
            i = nl + 1
        }
        if (headings.size < 2) return null
        val prefix = "Sections: "
        val sb = StringBuilder(minOf(maxOutlineChars, 720))
        sb.append(prefix)
        var added = 0
        for (idx in headings.indices) {
            val h = if (headings[idx].length > 72) headings[idx].take(69) + "..." else headings[idx]
            val sep = if (added == 0) "" else " | "
            if (sb.length + sep.length + h.length > maxOutlineChars - 18) {
                val rest = headings.size - idx
                if (rest > 0 && sb.length + 16 <= maxOutlineChars) {
                    sb.append(" (+$rest more)")
                }
                break
            }
            sb.append(sep).append(h)
            added++
        }
        return if (added >= 2) sb.toString() else null
    }

    private fun sliceHeadOnLineBoundary(text: String, targetChars: Int): String {
        if (targetChars >= text.length) return text
        val hard = text.substring(0, targetChars.coerceAtLeast(1))
        val lastNl = hard.lastIndexOf('\n')
        return if (lastNl >= (targetChars * 3) / 5) hard.substring(0, lastNl).trimEnd() else hard.trimEnd()
    }

    private fun sliceTailOnLineBoundary(text: String, targetChars: Int, minStart: Int): String {
        val rawStart = (text.length - targetChars).coerceAtLeast(minStart)
        if (rawStart >= text.length) return ""
        val nl = text.indexOf('\n', rawStart)
        val alignedStart = if (nl >= 0 && nl - rawStart <= targetChars / 3 && nl + 1 < text.length) nl + 1 else rawStart
        return text.substring(alignedStart).trimStart()
    }

    private fun formatParallelHandoffsSection(
        handoffs: List<HandoffPacket>,
        totalBudget: Int,
        reportPreviews: Map<String, String> = emptyMap(),
    ): String {
        val openWrapper = "<parallel_handoffs count=\"${handoffs.size}\">"
        val closeWrapper = "</parallel_handoffs>"
        val wrapperCost = openWrapper.length + closeWrapper.length + 3
        var rem = (totalBudget - wrapperCost).coerceAtLeast(0)
        val sb = StringBuilder(minOf(totalBudget + 32, MAX_TOTAL_PROMPT_CHARS))
        sb.appendLine(openWrapper)
        for (idx in handoffs.indices) {
            val h = handoffs[idx]
            val branchesLeft = handoffs.size - idx
            val omitReserve = if (branchesLeft > 1) 80 else 0
            val branchOpen = "<branch_handoff track=\"${h.trackId}\" from_step=\"${h.stepId}\" actor=\"${h.roleId}\" verdict=\"${h.verdict}\">"
            val branchClose = "</branch_handoff>"
            val minCompactLen = branchOpen.length + branchClose.length + 28
            val usableNow = (rem - omitReserve).coerceAtLeast(0)

            if (usableNow < minCompactLen && (branchesLeft > 1 || rem < minCompactLen)) {
                val omittedLine = trimWithEllipsis(
                    "... (+$branchesLeft additional parallel branch handoff(s) omitted; see report files)",
                    (rem - 1).coerceAtLeast(0),
                )
                if (omittedLine.isNotEmpty()) {
                    sb.appendLine(omittedLine)
                }
                break
            }

            val fairBudget = (rem / branchesLeft).coerceAtLeast(minCompactLen).coerceAtMost(
                if (branchesLeft > 1) usableNow else (rem - 1).coerceAtLeast(0),
            )
            val block = if (fairBudget >= 280) {
                formatSingleHandoffSection(
                    handoff = h,
                    totalBudget = fairBudget,
                    reportPreview = reportPreviews[h.stepRunId],
                    openTagOverride = branchOpen,
                    closeTagOverride = branchClose,
                    strictBudget = true,
                )
            } else {
                val innerCap = (fairBudget - branchOpen.length - branchClose.length - 1).coerceAtLeast(16)
                val reportSuffix = h.reportFile?.takeIf { it.isNotBlank() }?.let { " [report: $it]" }.orEmpty()
                val rawBody = h.summary.replace('\n', ' ').trim() + reportSuffix
                "$branchOpen${trimWithEllipsis(rawBody, innerCap)}$branchClose"
            }
            if (block.length + 1 > rem) {
                val omittedLine = trimWithEllipsis(
                    "... (+$branchesLeft additional parallel branch handoff(s) omitted; see report files)",
                    (rem - 1).coerceAtLeast(0),
                )
                if (omittedLine.isNotEmpty()) {
                    sb.appendLine(omittedLine)
                }
                break
            }
            sb.appendLine(block)
            rem = (rem - block.length - 1).coerceAtLeast(0)
        }
        sb.append(closeWrapper)
        return sb.toString()
    }

    private fun trimWithEllipsis(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 16) return text.take(maxChars.coerceAtLeast(0))
        return text.take(maxChars - 14) + "...(trimmed)"
    }
}
