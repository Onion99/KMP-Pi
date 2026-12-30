package dev.pik.coding.loop

import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.agent.BeforeToolCallResult
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.extensions.PikExtensionApi
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.concurrent.Volatile

private val BLOCKED_READONLY_TOOLS: Set<String> = setOf("write", "edit", "bash", "powershell")

@Serializable
public data class StructuredLoopSignal(
    val verdict: String = "CONTINUE",
    val summary: String = "",
    val done: Boolean = false,
    val nextFocus: String? = null,
    val blackboardWrites: Map<String, String> = emptyMap(),
    val mailChannel: String? = null,
    val mailMessage: String? = null,
)

/**
 * Per-session extension injected into loop child [dev.pik.coding.runtime.AgentSession]s:
 * - Registers `loop_handoff` (returns `AgentToolResult(terminate = true)` for zero-extra-roundtrip early exit)
 * - Registers `loop_read_blackboard` for on-demand read-only blackboard inspection
 * - Enforces runtime write-tool blocking when [readOnly] is true (defense in depth)
 */
public class LoopSessionExtension(
    private val readOnly: Boolean,
    blackboardReader: () -> Map<String, BlackboardEntry>,
) : PikExtension {
    override val name: String = "pik-loop-session"
    override val description: String = "Loop control tools (loop_handoff, loop_read_blackboard) and read-only guard"

    @Volatile
    private var currentStepRunId: String = ""

    @Volatile
    private var currentBlackboardReader: () -> Map<String, BlackboardEntry> = blackboardReader

    @Volatile
    private var capturedSignal: StructuredLoopSignal? = null

    public fun resetForStep(
        stepRunId: String,
        blackboardReader: () -> Map<String, BlackboardEntry>,
    ) {
        currentStepRunId = stepRunId
        currentBlackboardReader = blackboardReader
        capturedSignal = null
    }

    public fun consumeCapturedSignal(): StructuredLoopSignal? = capturedSignal

    override fun register(api: PikExtensionApi) {
        api.registerTool(LoopHandoffTool())
        api.registerTool(LoopReadBlackboardTool())
        if (readOnly) {
            api.onBeforeToolCall { ctx ->
                if (ctx.toolCall.name.lowercase() in BLOCKED_READONLY_TOOLS) {
                    BeforeToolCallResult(
                        block = true,
                        reason = "Tool '${ctx.toolCall.name}' is blocked because this loop role is read-only.",
                    )
                } else {
                    null
                }
            }
        }
    }

    private inner class LoopHandoffTool : AgentTool {
        override val name: String = "loop_handoff"
        override val description: String =
            "Report structured step completion for the current loop iteration and hand off to the next step/session."
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("verdict") {
                    put("type", "string")
                    put("description", "Outcome tag such as CONTINUE, DONE, APPROVED, REVISE, REJECT, READY_FOR_QA, BLOCKED.")
                }
                putJsonObject("summary") {
                    put("type", "string")
                    put("description", "Concise factual summary of work done and current state for the next session.")
                }
                putJsonObject("done") {
                    put("type", "boolean")
                    put("description", "Set true when the step's goal is completely finished.")
                }
                putJsonObject("next_focus") {
                    put("type", "string")
                    put("description", "Optional concrete next action for the following step.")
                }
                putJsonObject("blackboard_writes") {
                    put("type", "object")
                    put("description", "Optional key-value string map to publish to the shared loop blackboard.")
                }
                putJsonObject("mail_channel") {
                    put("type", "string")
                    put("description", "Optional mailbox channel name to publish a message to another track.")
                }
                putJsonObject("mail_message") {
                    put("type", "string")
                    put("description", "Optional message body to post to mail_channel.")
                }
            }
            put("required", buildJsonArray { add(JsonPrimitive("summary")) })
        }

        override suspend fun execute(
            toolCallId: String,
            params: JsonObject,
            onUpdate: suspend (AgentToolResult) -> Unit,
        ): AgentToolResult {
            val done = (params["done"] as? JsonPrimitive)?.booleanOrNull ?: false
            val rawVerdict = (params["verdict"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
            val verdict = rawVerdict ?: if (done) "DONE" else "CONTINUE"
            val summary = (params["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val nextFocus = (params["next_focus"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: (params["nextFocus"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val bbWrites = LinkedHashMap<String, String>()
            val bbObj = (params["blackboard_writes"] ?: params["blackboardWrites"]) as? JsonObject
            if (bbObj != null) {
                for ((k, v) in bbObj) {
                    bbWrites[k] = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                }
            }
            val mailChannel = (params["mail_channel"] ?: params["mailChannel"])
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val mailMessage = (params["mail_message"] ?: params["mailMessage"])
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }

            capturedSignal = StructuredLoopSignal(
                verdict = verdict,
                summary = summary,
                done = done || verdict.equals("DONE", ignoreCase = true) || verdict.equals("APPROVED", ignoreCase = true),
                nextFocus = nextFocus,
                blackboardWrites = bbWrites,
                mailChannel = mailChannel,
                mailMessage = mailMessage,
            )
            return AgentToolResult(
                content = listOf(TextContent("Recorded loop handoff (verdict=$verdict, stepRunId=$currentStepRunId).")),
                terminate = true,
            )
        }
    }

    private inner class LoopReadBlackboardTool : AgentTool {
        override val name: String = "loop_read_blackboard"
        override val description: String = "Read current key-value entries from the shared loop blackboard."
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("keys") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                    put("description", "Optional list of blackboard keys to filter; omit to read all entries.")
                }
            }
        }

        override suspend fun execute(
            toolCallId: String,
            params: JsonObject,
            onUpdate: suspend (AgentToolResult) -> Unit,
        ): AgentToolResult {
            val all = currentBlackboardReader()
            val filterKeys = (params["keys"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.toSet()
            val selected = if (filterKeys.isNullOrEmpty()) all else all.filterKeys { it in filterKeys }
            val text = if (selected.isEmpty()) {
                "(blackboard is empty)"
            } else {
                selected.values.joinToString("\n") { e ->
                    "${e.key} (v${e.version}, by ${e.updatedByTrack}/${e.updatedByRole}): ${e.value}"
                }
            }
            return AgentToolResult(content = listOf(TextContent(text)))
        }
    }
}

/**
 * 4-tier StepOutcome extraction pipeline supporting both local HTTP/SDK models and external CLI backends
 * (`executesToolsExternally == true`) including read-only PLAN roles.
 */
public object LoopOutcomeExtractor {
    private const val RESULT_OPEN_TAG: String = "<pik_loop_result>"
    private const val RESULT_CLOSE_TAG: String = "</pik_loop_result>"
    private const val MAX_FALLBACK_SUMMARY_CHARS: Int = 4_000
    public const val MAX_HANDOFF_FILE_BYTES: Long = 1L * 1024L * 1024L

    public fun extract(
        step: LoopNode.Step,
        capturedToolSignal: StructuredLoopSignal?,
        lastAssistant: AssistantMessage?,
        handoffFilePath: String?,
        fs: FileSystem,
        stepAssistants: List<AssistantMessage> = listOfNotNull(lastAssistant),
        onWarning: ((String) -> Unit)? = null,
    ): StepOutcome {
        val allAssistants = if (stepAssistants.isNotEmpty()) stepAssistants else listOfNotNull(lastAssistant)
        val finalAssistant = allAssistants.lastOrNull() ?: lastAssistant
        val finalAssistantText = extractRawAssistantText(finalAssistant)

        // Hard error / abort check before fallback
        if (finalAssistant != null && (finalAssistant.stopReason == StopReason.ERROR || finalAssistant.stopReason == StopReason.ABORTED)) {
            if (capturedToolSignal == null) {
                return StepOutcome(
                    verdict = if (finalAssistant.stopReason == StopReason.ABORTED) "ABORTED" else "ERROR",
                    summary = finalAssistant.errorMessage ?: finalAssistantText.takeLast(1000),
                    done = false,
                    source = "stop_reason",
                    failed = true,
                    errorMessage = finalAssistant.errorMessage ?: "Model stopped with ${finalAssistant.stopReason}",
                )
            }
        }

        // Tier 1: Built-in `loop_handoff` tool capture (local models)
        if (capturedToolSignal != null) {
            return signalToOutcome(step, capturedToolSignal, source = "tool:loop_handoff")
        }

        // Tier 2: External CLI contract JSON file `<runDir>/handoffs/<stepRunId>.json`.
        // Read non-destructively first so malformed JSON is preserved for diagnostics rather than destroyed.
        val rawHandoffFile = readBoundedHandoffFile(handoffFilePath, fs, deleteAfterRead = false, onOversized = { path, size ->
            onWarning?.invoke("Handoff file '$path' exceeded ${MAX_HANDOFF_FILE_BYTES}B limit ($size bytes) and was ignored.")
        })
        if (rawHandoffFile != null) {
            val parsed = parseSignalJson(rawHandoffFile)
            if (parsed != null) {
                if (!handoffFilePath.isNullOrBlank()) {
                    runCatching { fs.delete(handoffFilePath) }
                }
                return signalToOutcome(step, parsed, source = "file:handoff")
            } else {
                onWarning?.invoke(
                    "Malformed handoff JSON at '$handoffFilePath'; preserving file for diagnostics and falling back.",
                )
            }
        }

        // Tier 3: Trailing `<pik_loop_result>{...}</pik_loop_result>` block across ALL turns in this step
        // (scanned newest-to-oldest so a tag emitted before a final cleanup tool call is never missed).
        for (i in allAssistants.lastIndex downTo 0) {
            val turnText = extractRawAssistantText(allAssistants[i])
            if (turnText.isEmpty()) continue
            val parsedBlock = extractTrailingResultBlock(turnText)
            if (parsedBlock != null) {
                return signalToOutcome(step, parsedBlock, source = "tag:pik_loop_result")
            }
        }

        // Tier 4: Natural completion fallback across ALL non-empty assistant turns produced in this step
        val aggregatedText = aggregateAssistantText(allAssistants, stripResultBlocks = true)
        val boundedSummary = if (aggregatedText.length > MAX_FALLBACK_SUMMARY_CHARS) {
            "...(truncated)\n" + aggregatedText.takeLast(MAX_FALLBACK_SUMMARY_CHARS)
        } else {
            aggregatedText
        }
        val writes = buildMap {
            if (!step.writeSlot.isNullOrBlank() && boundedSummary.isNotBlank()) {
                put(step.writeSlot, boundedSummary)
            }
        }
        val mails = buildList {
            if (!step.publishToMailbox.isNullOrBlank() && boundedSummary.isNotBlank()) {
                add(OutgoingMail(channel = step.publishToMailbox, body = boundedSummary))
            }
        }
        return StepOutcome(
            verdict = "CONTINUE",
            summary = boundedSummary,
            done = false,
            source = "fallback",
            failed = false,
            blackboardWrites = writes,
            outgoingMails = mails,
        )
    }

    public data class SeparatedAssistantOutput(
        val primaryText: String,
        val intermediateNotes: String,
    )

    /**
     * Aggregates all non-blank assistant text produced across every turn of a single loop step,
     * preserving earlier turns' analysis even when the final turn only called `loop_handoff`
     * or emitted a brief confirmation after writing a handoff file.
     */
    public fun aggregateAssistantText(
        assistants: List<AssistantMessage>,
        stripResultBlocks: Boolean = true,
    ): String {
        if (assistants.isEmpty()) return ""
        val parts = ArrayList<String>(assistants.size)
        for (msg in assistants) {
            val raw = extractRawAssistantText(msg)
            if (raw.isEmpty()) continue
            val cleaned = if (stripResultBlocks) stripTrailingResultBlock(raw) else raw
            if (cleaned.isNotBlank()) {
                parts += cleaned
            }
        }
        return parts.joinToString("\n\n").trim()
    }

    /**
     * Separates substantive delivery text ([SeparatedAssistantOutput.primaryText]) from brief
     * mid-step tool-use progress narration ([SeparatedAssistantOutput.intermediateNotes]), such as
     * `"Running parallel audits... Received 1/6..."`, so persisted reports keep full turn history
     * while `## Full Assistant Output` and inline `Report excerpt:` lead directly with real findings.
     *
     * Conservative by design:
     * - Single-turn steps or steps where only one turn produced text never classify anything as narration.
     * - Earlier turns with substantive length (>= 400 chars) or Markdown structure (headings, fences, tables)
     *   always remain in [SeparatedAssistantOutput.primaryText].
     */
    public fun separatePrimaryAndIntermediateTurns(
        assistants: List<AssistantMessage>,
        stripResultBlocks: Boolean = true,
    ): SeparatedAssistantOutput {
        if (assistants.isEmpty()) return SeparatedAssistantOutput("", "")
        val nonEmpty = ArrayList<Pair<AssistantMessage, String>>(assistants.size)
        for (msg in assistants) {
            val raw = extractRawAssistantText(msg)
            if (raw.isEmpty()) continue
            val cleaned = if (stripResultBlocks) stripTrailingResultBlock(raw) else raw
            if (cleaned.isNotBlank()) {
                nonEmpty += msg to cleaned
            }
        }
        if (nonEmpty.size <= 1) {
            return SeparatedAssistantOutput(
                primaryText = nonEmpty.firstOrNull()?.second.orEmpty(),
                intermediateNotes = "",
            )
        }

        // Locate the last substantive delivery turn (skipping tiny trailing acknowledgements like "Done."
        // only when an earlier substantive turn exists).
        var anchorIdx = nonEmpty.lastIndex
        val lastText = nonEmpty.last().second
        if (lastText.length < 160 && '\n' !in lastText) {
            val earlierSubstantive = (nonEmpty.lastIndex - 1 downTo 0).firstOrNull { idx ->
                val txt = nonEmpty[idx].second
                txt.length >= 200 && txt.length >= lastText.length * 2
            }
            if (earlierSubstantive != null) {
                anchorIdx = earlierSubstantive
            }
        }
        val anchorText = nonEmpty[anchorIdx].second
        val hasSubstantiveAnchor = anchorText.length >= 256 || hasMarkdownStructure(anchorText)
        if (!hasSubstantiveAnchor) {
            return SeparatedAssistantOutput(
                primaryText = nonEmpty.joinToString("\n\n") { it.second }.trim(),
                intermediateNotes = "",
            )
        }

        val primaryParts = ArrayList<String>(nonEmpty.size)
        val noteParts = ArrayList<String>()
        for (idx in nonEmpty.indices) {
            val (msg, cleaned) = nonEmpty[idx]
            if (idx < anchorIdx && isBriefToolUseNarration(msg, cleaned)) {
                noteParts += cleaned
            } else {
                primaryParts += cleaned
            }
        }
        if (primaryParts.isEmpty()) {
            return SeparatedAssistantOutput(
                primaryText = nonEmpty.joinToString("\n\n") { it.second }.trim(),
                intermediateNotes = "",
            )
        }
        return SeparatedAssistantOutput(
            primaryText = primaryParts.joinToString("\n\n").trim(),
            intermediateNotes = noteParts.joinToString("\n\n").trim(),
        )
    }

    private fun isBriefToolUseNarration(msg: AssistantMessage, cleaned: String): Boolean {
        if (msg.stopReason != StopReason.TOOL_USE) return false
        if (cleaned.length >= 400) return false
        return !hasMarkdownStructure(cleaned)
    }

    private fun hasMarkdownStructure(text: String): Boolean {
        if ("```" in text) return true
        var i = 0
        val len = text.length
        while (i < len) {
            var lineStart = i
            while (lineStart < len && (text[lineStart] == ' ' || text[lineStart] == '\t')) lineStart++
            if (lineStart < len) {
                val ch = text[lineStart]
                if (ch == '#') {
                    var h = lineStart
                    while (h < len && h - lineStart < 6 && text[h] == '#') h++
                    if (h < len && text[h] == ' ') return true
                } else if (ch == '|' && lineStart + 1 < len && text[lineStart + 1] == ' ') {
                    return true
                }
            }
            val nl = text.indexOf('\n', i)
            if (nl < 0) break
            i = nl + 1
        }
        return false
    }

    private fun extractRawAssistantText(msg: AssistantMessage?): String =
        msg?.content
            ?.filterIsInstance<TextContent>()
            ?.joinToString("\n") { it.text }
            .orEmpty()
            .trim()

    public suspend fun runVerifier(
        verifier: StepVerifierSpec,
        effectiveCwd: String,
        outcome: StepOutcome,
        processExecutor: ProcessExecutor,
    ): StepOutcome {
        if (outcome.failed) return outcome
        if (verifier.runOnlyOnVerdicts.isNotEmpty() &&
            verifier.runOnlyOnVerdicts.none { it.equals(outcome.verdict, ignoreCase = true) }
        ) {
            return outcome
        }
        val res = try {
            processExecutor.executeWithSpill(
                command = verifier.command,
                cwd = effectiveCwd,
                timeoutMs = verifier.timeoutMs,
                maxTailBytes = verifier.maxOutputChars.coerceAtLeast(1024),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return outcome.copy(
                verdict = if (outcome.verdict.equals("DONE", true) || outcome.verdict.equals("APPROVED", true)) "REVISE" else outcome.verdict,
                done = false,
                verifierPassed = false,
                verifierOutput = "Verifier execution error: ${t.message ?: t}",
            )
        }
        val passed = !res.timedOut && !res.cancelled && res.exitCode == 0
        val tail = res.output.trim().let { out ->
            if (out.length > verifier.maxOutputChars) out.takeLast(verifier.maxOutputChars) else out
        }
        return if (passed) {
            outcome.copy(verifierPassed = true, verifierOutput = tail)
        } else {
            // Verifier failure vetoes DONE / APPROVED claims so the loop fixes the failure first
            val downgradedVerdict = if (outcome.verdict.equals("DONE", true) || outcome.verdict.equals("APPROVED", true)) {
                "REVISE"
            } else {
                outcome.verdict
            }
            outcome.copy(
                verdict = downgradedVerdict,
                done = false,
                verifierPassed = false,
                verifierOutput = buildString {
                    if (res.timedOut) appendLine("[VERIFIER TIMED OUT after ${verifier.timeoutMs}ms]")
                    else appendLine("[VERIFIER FAILED exit=${res.exitCode}]")
                    if (tail.isNotEmpty()) append(tail)
                }.trim(),
            )
        }
    }

    internal fun readBoundedHandoffFile(
        handoffFilePath: String?,
        fs: FileSystem,
        deleteAfterRead: Boolean = true,
        onOversized: ((path: String, size: Long) -> Unit)? = null,
    ): String? {
        if (handoffFilePath.isNullOrBlank() || !fs.exists(handoffFilePath) || !fs.isFile(handoffFilePath)) return null
        val size = runCatching { fs.fileSize(handoffFilePath) }.getOrDefault(-1L)
        if (size > MAX_HANDOFF_FILE_BYTES) {
            onOversized?.invoke(handoffFilePath, size)
            // Always clean up oversized untrusted files to prevent disk/OOM retention.
            runCatching { fs.delete(handoffFilePath) }
            return null
        }
        val raw = runCatching { fs.readText(handoffFilePath).removePrefix("\uFEFF").trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
        if (deleteAfterRead) {
            runCatching { fs.delete(handoffFilePath) }
        }
        return raw
    }

    /**
     * Strips `<pik_loop_result>...</pik_loop_result>` envelopes (and an unclosed trailing
     * `<pik_loop_result>{...}` envelope) from an assistant message so persisted step reports
     * contain clean human/agent-readable Markdown.
     */
    public fun stripTrailingResultBlock(text: String): String {
        if (text.isEmpty()) return ""
        var cur = text
        while (true) {
            val closeIdx = cur.lastIndexOf(RESULT_CLOSE_TAG)
            if (closeIdx < 0) break
            val openIdx = cur.lastIndexOf(RESULT_OPEN_TAG, startIndex = closeIdx)
            if (openIdx < 0) break
            val before = cur.substring(0, openIdx).trimEnd()
            val after = cur.substring(closeIdx + RESULT_CLOSE_TAG.length).trimStart()
            cur = when {
                before.isEmpty() -> after.trim()
                after.isEmpty() -> before.trim()
                else -> "$before\n\n$after".trim()
            }
        }
        val danglingOpen = cur.lastIndexOf(RESULT_OPEN_TAG)
        if (danglingOpen >= 0) {
            val tail = cur.substring(danglingOpen + RESULT_OPEN_TAG.length).trim()
            if (parseSignalJson(tail) != null) {
                cur = cur.substring(0, danglingOpen).trim()
            }
        }
        return cur.trim()
    }

    public fun shouldPersistStepReport(
        outcome: StepOutcome,
        cleanAssistantText: String,
        intermediateTurnNotes: String = "",
    ): Boolean {
        if (cleanAssistantText.isNotBlank() && cleanAssistantText != outcome.summary) return true
        if (intermediateTurnNotes.isNotBlank()) return true
        if (outcome.summary.length > 500) return true
        if (!outcome.nextFocus.isNullOrBlank()) return true
        if (outcome.blackboardWrites.isNotEmpty()) return true
        if (!outcome.verifierOutput.isNullOrBlank()) return true
        return false
    }

    public fun buildStepReportMarkdown(
        stepRunId: String,
        trackId: String,
        stepId: String,
        roleId: String,
        iteration: Int,
        outcome: StepOutcome,
        cleanAssistantText: String,
        sessionFile: String?,
        partialAttemptNote: String? = null,
        intermediateTurnNotes: String = "",
    ): String = buildString(
        maxOf(1024, outcome.summary.length + cleanAssistantText.length + intermediateTurnNotes.length + 512),
    ) {
        appendLine("# Loop Step Report: `$stepId` (#$iteration)")
        appendLine()
        appendLine("- stepRunId: `$stepRunId`")
        appendLine("- trackId: `$trackId`")
        appendLine("- roleId: `$roleId`")
        appendLine("- verdict: `${outcome.verdict}` (done=${outcome.done}, failed=${outcome.failed}, source=${outcome.source})")
        if (!sessionFile.isNullOrBlank()) {
            appendLine("- sessionFile: `$sessionFile`")
        }
        if (!partialAttemptNote.isNullOrBlank()) {
            appendLine("- statusNote: $partialAttemptNote")
        }
        if (outcome.summary.isNotBlank()) {
            appendLine()
            appendLine("## Summary")
            appendLine()
            appendLine(outcome.summary)
        }
        if (!outcome.nextFocus.isNullOrBlank()) {
            appendLine()
            appendLine("## Next Focus")
            appendLine()
            appendLine(outcome.nextFocus)
        }
        if (outcome.blackboardWrites.isNotEmpty()) {
            appendLine()
            appendLine("## Blackboard Writes")
            appendLine()
            for ((k, v) in outcome.blackboardWrites) {
                appendLine("### `$k`")
                appendLine()
                appendLine(v)
                appendLine()
            }
        }
        if (!outcome.verifierOutput.isNullOrBlank()) {
            appendLine()
            appendLine("## Verifier Output (passed=${outcome.verifierPassed})")
            appendLine()
            appendLine("```text")
            appendLine(outcome.verifierOutput)
            appendLine("```")
        }
        if (cleanAssistantText.isNotBlank() && cleanAssistantText != outcome.summary) {
            appendLine()
            appendLine("## Full Assistant Output")
            appendLine()
            appendLine(cleanAssistantText)
        }
        if (intermediateTurnNotes.isNotBlank()) {
            appendLine()
            appendLine("## Intermediate Turn Notes")
            appendLine()
            appendLine(intermediateTurnNotes)
        }
    }

    internal fun extractTrailingResultBlock(text: String): StructuredLoopSignal? {
        if (text.isEmpty()) return null
        // Scan all closed `<pik_loop_result>...</pik_loop_result>` blocks from last to first
        // so an echoed/malformed trailing mention never shadows the actual valid payload.
        var searchEnd = text.length
        while (searchEnd > 0) {
            val closeIdx = text.lastIndexOf(RESULT_CLOSE_TAG, startIndex = searchEnd - 1)
            if (closeIdx < 0) break
            val openIdx = text.lastIndexOf(RESULT_OPEN_TAG, startIndex = closeIdx)
            if (openIdx < 0) break
            val inner = text.substring(openIdx + RESULT_OPEN_TAG.length, closeIdx).trim()
            parseSignalJson(inner)?.let { return it }
            searchEnd = openIdx
        }
        // Recover from EOF truncation right before the closing `</pik_loop_result>` tag if the JSON object is complete.
        val lastOpen = text.lastIndexOf(RESULT_OPEN_TAG)
        if (lastOpen >= 0) {
            val afterOpen = text.substring(lastOpen + RESULT_OPEN_TAG.length).trim()
            if (RESULT_CLOSE_TAG !in afterOpen) {
                parseSignalJson(afterOpen)?.let { return it }
            }
        }
        return null
    }

    internal fun parseSignalJson(raw: String): StructuredLoopSignal? {
        val cleaned = raw.removePrefix("\uFEFF")
            .replace(THINK_BLOCK_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return null

        val candidates = LinkedHashSet<String>()
        candidates += cleaned
        for (m in CODE_FENCE_REGEX.findAll(cleaned)) {
            val body = m.groupValues[1].trim()
            if (body.isNotEmpty()) candidates += body
        }
        for (base in candidates.toList()) {
            extractBalancedJsonObject(base)?.let { candidates += it }
        }

        for (candidate in candidates) {
            parseSignalJsonCandidate(candidate)?.let { return it }
        }
        return null
    }

    private val RECOGNIZED_SIGNAL_KEYS: Set<String> = setOf(
        "verdict",
        "summary",
        "done",
        "nextFocus",
        "next_focus",
        "blackboardWrites",
        "blackboard_writes",
        "mailChannel",
        "mail_channel",
        "mailMessage",
        "mail_message",
    )

    private fun parseSignalJsonCandidate(raw: String): StructuredLoopSignal? {
        if (raw.isBlank() || !raw.trimStart().startsWith("{")) return null
        val obj = runCatching { PikAiJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        if (obj.keys.none { it in RECOGNIZED_SIGNAL_KEYS }) return null
        val donePrim = obj["done"] as? JsonPrimitive
        val done = donePrim?.booleanOrNull
            ?: donePrim?.contentOrNull?.trim()?.let {
                when {
                    it.equals("true", ignoreCase = true) -> true
                    it.equals("false", ignoreCase = true) -> false
                    else -> null
                }
            }
            ?: false
        val verdict = (obj["verdict"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (done) "DONE" else "CONTINUE"
        val summary = (obj["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val nextFocus = ((obj["nextFocus"] ?: obj["next_focus"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val bbWrites = LinkedHashMap<String, String>()
        val bbObj = (obj["blackboardWrites"] ?: obj["blackboard_writes"]) as? JsonObject
        if (bbObj != null) {
            for ((k, v) in bbObj) {
                bbWrites[k] = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            }
        }
        val mailChannel = ((obj["mailChannel"] ?: obj["mail_channel"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val mailMessage = ((obj["mailMessage"] ?: obj["mail_message"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return StructuredLoopSignal(
            verdict = verdict,
            summary = summary,
            done = done || verdict.equals("DONE", true) || verdict.equals("APPROVED", true),
            nextFocus = nextFocus,
            blackboardWrites = bbWrites,
            mailChannel = mailChannel,
            mailMessage = mailMessage,
        )
    }

    private fun extractBalancedJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private val THINK_BLOCK_REGEX: Regex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val CODE_FENCE_REGEX: Regex = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```", RegexOption.IGNORE_CASE)

    private fun signalToOutcome(
        step: LoopNode.Step,
        signal: StructuredLoopSignal,
        source: String,
    ): StepOutcome {
        val writes = LinkedHashMap<String, String>(signal.blackboardWrites)
        if (!step.writeSlot.isNullOrBlank() && step.writeSlot !in writes && signal.summary.isNotBlank()) {
            writes[step.writeSlot] = signal.summary
        }
        val mails = mutableListOf<OutgoingMail>()
        val explicitMsg = signal.mailMessage?.trim()?.takeIf { it.isNotEmpty() }
        val explicitCh = signal.mailChannel?.trim()?.takeIf { it.isNotEmpty() }
        val defaultCh = step.publishToMailbox?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitMsg != null) {
            val targetCh = explicitCh ?: defaultCh
            if (targetCh != null) {
                mails += OutgoingMail(channel = targetCh, body = explicitMsg)
            }
        } else if (explicitCh != null && signal.summary.isNotBlank()) {
            mails += OutgoingMail(channel = explicitCh, body = signal.summary)
        }
        if (defaultCh != null && mails.none { it.channel == defaultCh }) {
            val defaultBody = signal.summary.ifBlank { explicitMsg.orEmpty() }
            if (defaultBody.isNotBlank()) {
                mails += OutgoingMail(channel = defaultCh, body = defaultBody)
            }
        }
        return StepOutcome(
            verdict = signal.verdict,
            summary = signal.summary,
            done = signal.done,
            nextFocus = signal.nextFocus,
            source = source,
            failed = false,
            blackboardWrites = writes,
            outgoingMails = mails,
        )
    }
}
